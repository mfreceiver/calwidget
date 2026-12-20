package cn.vectory.calwidget.core.sync

import cn.vectory.calwidget.core.caldav.CalDavClient
import cn.vectory.calwidget.core.caldav.CalDavCredentials
import cn.vectory.calwidget.core.caldav.CalDavException
import cn.vectory.calwidget.core.caldav.DavResponse
import cn.vectory.calwidget.core.caldav.DiscoveryFailure
import cn.vectory.calwidget.core.caldav.EtagNormalizer
import cn.vectory.calwidget.core.caldav.HrefNormalizer
import cn.vectory.calwidget.core.carddav.AddressBookDiscoveryOutcome
import cn.vectory.calwidget.core.carddav.CardDavItem
import cn.vectory.calwidget.core.carddav.CardDavReport
import cn.vectory.calwidget.core.carddav.CardDavXml
import cn.vectory.calwidget.core.carddav.DiscoveredAddressBook
import cn.vectory.calwidget.core.carddav.discoverAddressBooks
import cn.vectory.calwidget.core.model.Account
import cn.vectory.calwidget.core.storage.AccountRepository
import cn.vectory.calwidget.core.storage.AddressBookRecord
import cn.vectory.calwidget.core.storage.AddressBookRepository
import cn.vectory.calwidget.core.storage.BaselineKind
import cn.vectory.calwidget.core.storage.ContactFields
import cn.vectory.calwidget.core.storage.ContactOutboxRecord
import cn.vectory.calwidget.core.storage.ContactOutboxRepository
import cn.vectory.calwidget.core.storage.ContactRecord
import cn.vectory.calwidget.core.storage.ContactRepository
import cn.vectory.calwidget.core.storage.ContactUpsertResult
import cn.vectory.calwidget.core.storage.PutAttemptCond
import cn.vectory.calwidget.core.storage.ResourceEvidenceDecision
import cn.vectory.calwidget.core.storage.ResourceOpKind
import cn.vectory.calwidget.core.storage.ResourcePutAttempt
import cn.vectory.calwidget.core.storage.ResourcePutResult
import cn.vectory.calwidget.core.storage.ResourceSafetyStore
import cn.vectory.calwidget.core.storage.ResourceSyncStatus
import cn.vectory.calwidget.core.storage.ResourceTableSet
import cn.vectory.calwidget.core.storage.SqlDatabase
import cn.vectory.calwidget.core.storage.TagPairSource
import cn.vectory.calwidget.core.storage.evaluateDeletePermission
import cn.vectory.calwidget.core.storage.evaluateOverwritePermission
import cn.vectory.calwidget.core.vcard.ParsedVcard
import cn.vectory.calwidget.core.vcard.VcardEditor
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** 单轮 CardDAV 通讯录同步结果摘要。 */
data class ContactSyncReport(
    val addressBooksDiscovered: Int = 0,
    val addressBooksAdded: Int = 0,
    val pushed: Int = 0,
    val pushRetrying: Int = 0,
    val pushConflicts: Int = 0,
    val pushErrors: Int = 0,
    val pulledAddressBooks: Int = 0,
    val skippedByCtag: Int = 0,
    val pulledInserted: Int = 0,
    val pulledUpdated: Int = 0,
    val pulledDeleted: Int = 0,
    val pulledQuarantined: Int = 0,
    val pulledConflicts: Int = 0,
    val errors: List<String> = emptyList(),
    val issues: List<SyncIssue> = emptyList(),
)

/**
 * 直连 Radicale CardDAV 的单轮双向同步引擎（docs/DESIGN.md §13.3）。
 *
 * - 阶段 A：发现通讯录集合（仅更新显示名与远端只读标记，绝不覆盖既有拉取游标）；
 * - 阶段 B：推送 `contact_outbox`（发包前落 `UNKNOWN` 尝试、强 ETag 配对守卫、`412` 语义自愈/冲突、
 *   跨通讯录两阶段 `MOVE` 原子持久化 `confirmed_target_*` 后清理源副本）；
 * - 阶段 C：逐通讯录拉取（`ctag` + `sync-token` 快速跳过；`sync-collection` 失效 CAS 降级；
 *   `addressbook-multiget` 固定 `Depth: 0` + 分批 + 失败二分拆分 + 单条 `GET` 兜底；
 *   vCard 4.0 / 无 UID / 解析失败只读隔离，绝不覆盖本地修改）。
 */
class ContactSyncEngine(
    private val client: CalDavClient,
    private val db: SqlDatabase,
    private val accounts: AccountRepository = AccountRepository(db),
    private val addressBooks: AddressBookRepository = AddressBookRepository(db),
    private val contacts: ContactRepository = ContactRepository(db),
    private val outbox: ContactOutboxRepository = ContactOutboxRepository(db),
    private val safety: ResourceSafetyStore = ResourceSafetyStore(db, ResourceTableSet.CONTACT),
    private val clock: () -> Long = System::currentTimeMillis,
    private val ids: () -> String = { UUID.randomUUID().toString() },
    private val multigetMaxItems: Int = DEFAULT_MULTIGET_MAX_ITEMS,
    private val multigetMaxBytes: Int = DEFAULT_MULTIGET_MAX_BYTES,
) {
    private class Progress {
        var addressBooksDiscovered = 0
        var addressBooksAdded = 0
        var pushed = 0
        var pushRetrying = 0
        var pushConflicts = 0
        var pushErrors = 0
        var pulledAddressBooks = 0
        var skippedByCtag = 0
        var pulledInserted = 0
        var pulledUpdated = 0
        var pulledDeleted = 0
        var pulledQuarantined = 0
        var pulledConflicts = 0
        val errors = mutableListOf<String>()
        val issues = mutableListOf<SyncIssue>()

        fun addIssue(issue: SyncIssue, label: String? = null) {
            issues += issue
            errors += if (label.isNullOrBlank()) issue.message else "$label: ${issue.message}"
        }

        fun toReport() = ContactSyncReport(
            addressBooksDiscovered = addressBooksDiscovered,
            addressBooksAdded = addressBooksAdded,
            pushed = pushed,
            pushRetrying = pushRetrying,
            pushConflicts = pushConflicts,
            pushErrors = pushErrors,
            pulledAddressBooks = pulledAddressBooks,
            skippedByCtag = skippedByCtag,
            pulledInserted = pulledInserted,
            pulledUpdated = pulledUpdated,
            pulledDeleted = pulledDeleted,
            pulledQuarantined = pulledQuarantined,
            pulledConflicts = pulledConflicts,
            errors = errors.toList(),
            issues = issues.toList(),
        )
    }

    suspend fun sync(
        credentials: CalDavCredentials,
        forceFullPull: Boolean = false,
        blockedContactIds: Set<String> = emptySet(),
    ): ContactSyncReport {
        val p = Progress()
        val account = accounts.get()
        if (account == null) {
            // 确保单账户记录存在（通常已在登录/日历同步阶段写入）
            val now = clock()
            val created = Account(
                id = Account.SINGLE_ACCOUNT_ID,
                serverUrl = credentials.serverUrl,
                username = credentials.username,
                displayName = credentials.username,
                principalUrl = null,
                homeSetUrl = null,
                createdAtMs = now,
                updatedAtMs = now,
            )
            accounts.upsert(created)
        }
        val activeAccountId = Account.SINGLE_ACCOUNT_ID

        // 阶段 A：发现通讯录集合
        val discoveryOutcome = discoverAddressBooks(client, credentials.serverUrl)
        when (discoveryOutcome) {
            is AddressBookDiscoveryOutcome.Success -> {
                val found = discoveryOutcome.result.addressBooks
                p.addressBooksDiscovered = found.size
                for (remote in found) {
                    if (upsertDiscoveredAddressBook(activeAccountId, remote)) p.addressBooksAdded++
                }
            }
            is AddressBookDiscoveryOutcome.Failure -> {
                val existing = addressBooks.list()
                val fatal = discoveryOutcome.failure == DiscoveryFailure.AUTH ||
                    discoveryOutcome.failure == DiscoveryFailure.TLS ||
                    discoveryOutcome.unsafeRedirect
                val issue = SyncIssue(
                    phase = SyncPhase.DISCOVERY,
                    kind = if (discoveryOutcome.unsafeRedirect) SyncIssueKind.UNSAFE_REDIRECT else mapDiscoveryFailure(discoveryOutcome.failure),
                    severity = if (!fatal && existing.isNotEmpty()) SyncSeverity.NOTICE else SyncSeverity.PROBLEM,
                    httpStatus = discoveryOutcome.httpStatus,
                )
                p.addIssue(issue)
                if (fatal || existing.isEmpty()) return p.toReport()
            }
        }

        // 阶段 B：推送本地 outbox（跳过存在未结算 ACK_DIRTY / ACK_DELETE pending 的联系人，防止推送过期数据）
        pushDue(p, blockedContactIds)

        // 阶段 C：逐通讯录拉取
        for (ab in addressBooks.list()) {
            try {
                pullAddressBook(ab, forceFullPull, p)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                p.addIssue(syncIssue(SyncPhase.PULL, e), ab.displayName)
            }
        }

        return p.toReport()
    }

    // ---------------------------------------------------------------- Phase A

    private fun upsertDiscoveredAddressBook(accountId: String, remote: DiscoveredAddressBook): Boolean {
        val displayName = remote.displayName?.takeIf { it.isNotBlank() } ?: defaultDisplayName(remote.href)
        val existing = addressBooks.getByRemoteUrl(remote.href)
        if (existing != null) {
            // 仅刷新展示名与远端只读标志，绝不触碰 ctag / sync_token / initialized
            addressBooks.updateDiscoveredMeta(existing.id, displayName, remoteReadonly = !remote.remoteWritable)
            return false
        }
        val nextSort = (addressBooks.list().maxOfOrNull { it.sortOrder } ?: -1) + 1
        addressBooks.upsert(
            AddressBookRecord(
                id = ids(),
                accountId = accountId,
                remoteUrl = remote.href,
                displayName = displayName,
                isLocalReadonly = false,
                remoteReadonly = !remote.remoteWritable,
                supportsSyncToken = true,
                ctag = null,
                syncToken = null,
                initialized = false,
                sortOrder = nextSort,
                updatedAtMs = clock(),
            ),
        )
        return true
    }

    private fun defaultDisplayName(href: String): String =
        href.trimEnd('/').substringAfterLast('/').takeIf { it.isNotBlank() }?.let(HrefNormalizer::decoded) ?: "通讯录"

    // ---------------------------------------------------------------- Phase B: Push

    private suspend fun pushDue(p: Progress, blockedContactIds: Set<String>) {
        val due = outbox.listDue(clock())
        for (op in due) {
            if (op.contactId in blockedContactIds) continue
            val contact = contacts.get(op.contactId)
            if (contact == null) {
                outbox.complete(op.contactId, op.generation)
                continue
            }
            if (contact.isQuarantined && op.opKind != ResourceOpKind.DELETE) {
                failPermanent(op, p, "隔离联系人只读，禁止推送：${contact.quarantineReason}", SyncIssueKind.INVALID_TARGET)
                continue
            }
            if (contact.syncStatus == ResourceSyncStatus.CONFLICT || contact.syncStatus == ResourceSyncStatus.ERROR) {
                continue
            }
            try {
                when (op.opKind) {
                    ResourceOpKind.CREATE -> pushCreate(op, contact, p)
                    ResourceOpKind.UPDATE -> pushUpdate(op, contact, p)
                    ResourceOpKind.MOVE -> pushMove(op, contact, p)
                    ResourceOpKind.DELETE -> pushDelete(op, contact, p)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                backoff(op, p, syncIssue(SyncPhase.PUSH, e), contact.displayName)
            }
        }
    }

    private suspend fun pushCreate(op: ContactOutboxRecord, contact: ContactRecord, p: Progress) {
        val ab = addressBooks.get(op.targetAddressbookId)
        if (ab == null || ab.isReadonly) {
            failPermanent(op, p, "目标通讯录不存在或只读", SyncIssueKind.PERMISSION)
            return
        }
        val targetHref = resolveTargetHref(ab, op.targetHref, contact.uid)
        if (targetHref == null) {
            failPermanent(op, p, "无法生成合法通讯录资源路径", SyncIssueKind.INVALID_TARGET)
            return
        }
        val targetUrl = absolute(targetHref)
        if (targetUrl == null) {
            failPermanent(op, p, "无法拼接合法通讯录 URL", SyncIssueKind.INVALID_TARGET)
            return
        }

        // 检查是否存在同路径的未决 UNKNOWN 尝试，先 GET 复核避免盲目覆盖/误报冲突
        val pendingUnknown = safety.listPutAttempts(contact.id, targetHref).lastOrNull { it.isUnknown }
        if (pendingUnknown != null) {
            if (recoverUnknownCreate(op, contact, ab.id, targetHref, targetUrl, pendingUnknown, p)) return
        }

        val body = contact.vcardData
        val attemptNo = safety.recordPutAttempt(
            entityId = contact.id,
            generation = op.generation,
            opKind = ResourceOpKind.CREATE,
            containerId = ab.id,
            href = targetHref,
            body = body,
            entityVersion = contact.version,
            condKind = PutAttemptCond.IF_NONE_MATCH_ANY,
        )
        val response = try {
            client.put(
                url = targetUrl,
                body = body,
                contentType = VCARD_CONTENT_TYPE,
                ifNoneMatchAny = true,
            )
        } catch (e: CalDavException) {
            // 响应丢失/网络失败：保持 UNKNOWN，下轮先 GET 核实
            backoff(op, p, syncIssue(SyncPhase.PUSH, e), contact.displayName)
            return
        }

        when {
            response.code in 200..299 && response.code != HTTP_ACCEPTED -> {
                val (etag, fp, source) = resolveConfirmedEtagAndFp(response, targetUrl, body)
                safety.settlePutAttempt(attemptNo, ResourcePutResult.CONFIRMED, etag)
                if (contacts.settlePushSuccess(contact.id, op.generation, contact.version, ab.id, targetHref, etag, fp, source)) {
                    p.pushed++
                }
            }
            response.code == HTTP_ACCEPTED -> {
                // 202 Accepted：请求已接收但尚未处理，结果未知，保持 UNKNOWN
                backoff(op, p, SyncIssue(SyncPhase.PUSH, SyncIssueKind.ACCEPTED_PENDING, httpStatus = HTTP_ACCEPTED), contact.displayName)
            }
            response.code == HTTP_PRECONDITION_FAILED -> {
                handlePut412(op, contact, ab.id, targetHref, targetUrl, body, attemptNo, p)
            }
            response.code == HTTP_REQUEST_TIMEOUT || response.code == HTTP_TOO_MANY_REQUESTS || response.code in 500..599 -> {
                if (response.code == HTTP_REQUEST_TIMEOUT || response.code == HTTP_TOO_MANY_REQUESTS) {
                    safety.settlePutAttempt(attemptNo, ResourcePutResult.REJECTED)
                }
                backoff(op, p, SyncIssue(SyncPhase.PUSH, SyncIssueKind.SERVER, httpStatus = response.code), contact.displayName)
            }
            else -> {
                safety.settlePutAttempt(attemptNo, ResourcePutResult.REJECTED)
                failPermanent(op, p, "HTTP ${response.code}", mapHttpFailure(response.code), response.code)
            }
        }
    }

    /** 恢复先前的 `UNKNOWN` CREATE 尝试：返回 true 表示本轮已处理完毕（成功结算/冲突/退避）。 */
    private suspend fun recoverUnknownCreate(
        op: ContactOutboxRecord,
        contact: ContactRecord,
        targetAbId: String,
        targetHref: String,
        targetUrl: String,
        attempt: ResourcePutAttempt,
        p: Progress,
    ): Boolean {
        val get = client.get(targetUrl)
        return when {
            get.code in 200..299 -> {
                val remoteBody = get.body
                val remoteEtag = EtagNormalizer.forStorage(get.header("ETag"))
                val remoteFp = VcardEditor.contentFingerprint(remoteBody)
                if (VcardEditor.semanticEqual(remoteBody, attempt.body, ignoreRev = true)) {
                    safety.settlePutAttempt(attempt.attemptNo, ResourcePutResult.CONFIRMED, remoteEtag)
                    val matchesCurrent = VcardEditor.semanticEqual(remoteBody, contact.vcardData, ignoreRev = true)
                    val expectedVer = if (matchesCurrent) contact.version else attempt.entityVersion
                    contacts.settlePushSuccess(
                        id = contact.id,
                        expectedGeneration = op.generation,
                        expectedVersion = expectedVer,
                        addressbookId = targetAbId,
                        remoteHref = targetHref,
                        etag = remoteEtag,
                        contentFp = if (EtagNormalizer.strongToken(remoteEtag) != null) remoteFp else null,
                        source = TagPairSource.GET,
                    )
                    p.pushed++
                } else {
                    safety.settlePutAttempt(attempt.attemptNo, ResourcePutResult.REJECTED)
                    contacts.settlePushConflict(
                        id = contact.id,
                        expectedGeneration = op.generation,
                        remoteHref = targetHref,
                        remoteEtag = remoteEtag,
                        remoteVcard = remoteBody,
                        remoteDeleted = false,
                        contentFp = if (EtagNormalizer.strongToken(remoteEtag) != null) remoteFp else null,
                        error = "创建请求结果未知，复核发现远端已存在不同版本",
                    )
                    p.pushConflicts++
                    p.addIssue(SyncIssue(SyncPhase.PUSH, SyncIssueKind.CONFLICT), contact.displayName)
                }
                true
            }
            get.code == HTTP_NOT_FOUND || get.code == HTTP_GONE -> {
                // 资源尚不存在：若先前是 If-None-Match: * 则允许重新安全创建
                if (attempt.condKind == PutAttemptCond.IF_NONE_MATCH_ANY) {
                    safety.settlePutAttempt(attempt.attemptNo, ResourcePutResult.REJECTED)
                    false
                } else {
                    backoff(op, p, SyncIssue(SyncPhase.PUSH, SyncIssueKind.SERVER, httpStatus = get.code), contact.displayName)
                    true
                }
            }
            else -> {
                backoff(op, p, SyncIssue(SyncPhase.PUSH, SyncIssueKind.SERVER, httpStatus = get.code), contact.displayName)
                true
            }
        }
    }

    private suspend fun pushUpdate(op: ContactOutboxRecord, contact: ContactRecord, p: Progress) {
        val ab = addressBooks.get(op.targetAddressbookId)
        if (ab == null || ab.isReadonly) {
            failPermanent(op, p, "目标通讯录不存在或只读", SyncIssueKind.PERMISSION)
            return
        }
        val targetHref = op.targetHref ?: contact.remoteHref
        if (targetHref.isNullOrBlank()) {
            // 退化为 CREATE
            pushCreate(op.copy(opKind = ResourceOpKind.CREATE), contact, p)
            return
        }
        val targetUrl = absolute(targetHref)
        if (targetUrl == null) {
            failPermanent(op, p, "无法拼接合法通讯录 URL", SyncIssueKind.INVALID_TARGET)
            return
        }

        val attempts = safety.listPutAttempts(contact.id, targetHref)
        val latestAttempt = attempts.lastOrNull()
        val hasPaired = hasVerifiedTagPair(contact, targetHref, contact.etag, op.generation, allowCurrentBody = false)
        var verifiedEtag: String? = EtagNormalizer.strongToken(contact.etag)

        val decision = evaluateOverwritePermission(
            etag = contact.etag,
            hasPairedStrongTag = hasPaired,
            latestAttemptResult = latestAttempt?.result,
            baselineKind = safety.listRecreateBaselines(contact.id).lastOrNull { it.href == targetHref }?.kind,
        )
        if (decision == ResourceEvidenceDecision.CLAIM_ONLY_IF_MATCH && latestAttempt?.isUnknown == true) {
            val recovered = recoverUnknownUpdate(op, contact, ab.id, targetHref, targetUrl, latestAttempt, p)
            if (recovered != null) {
                if (recovered.isBlank()) return
                verifiedEtag = recovered
            }
        } else if (decision != ResourceEvidenceDecision.ALLOW || verifiedEtag == null) {
            val reverify = reverifyForUpdate(op, contact, targetHref, targetUrl, p) ?: return
            verifiedEtag = reverify
        }

        val strongEtag = verifiedEtag ?: return
        val body = contact.vcardData
        val attemptNo = safety.recordPutAttempt(
            entityId = contact.id,
            generation = op.generation,
            opKind = ResourceOpKind.UPDATE,
            containerId = ab.id,
            href = targetHref,
            body = body,
            entityVersion = contact.version,
            condKind = PutAttemptCond.IF_MATCH,
            condEtag = strongEtag,
        )
        val response = try {
            client.put(
                url = targetUrl,
                body = body,
                contentType = VCARD_CONTENT_TYPE,
                ifMatchEtag = strongEtag,
            )
        } catch (e: CalDavException) {
            backoff(op, p, syncIssue(SyncPhase.PUSH, e), contact.displayName)
            return
        }

        when {
            response.code in 200..299 && response.code != HTTP_ACCEPTED -> {
                val (etag, fp, source) = resolveConfirmedEtagAndFp(response, targetUrl, body)
                safety.settlePutAttempt(attemptNo, ResourcePutResult.CONFIRMED, etag)
                if (contacts.settlePushSuccess(contact.id, op.generation, contact.version, ab.id, targetHref, etag, fp, source)) {
                    p.pushed++
                }
            }
            response.code == HTTP_ACCEPTED -> {
                backoff(op, p, SyncIssue(SyncPhase.PUSH, SyncIssueKind.ACCEPTED_PENDING, httpStatus = HTTP_ACCEPTED), contact.displayName)
            }
            response.code == HTTP_PRECONDITION_FAILED -> {
                safety.invalidateTagPairsAt(contact.id, targetHref, contact.etag)
                handlePut412(op, contact, ab.id, targetHref, targetUrl, body, attemptNo, p)
            }
            response.code == HTTP_NOT_FOUND || response.code == HTTP_GONE -> {
                safety.settlePutAttempt(attemptNo, ResourcePutResult.REJECTED)
                contacts.settlePushConflict(
                    id = contact.id,
                    expectedGeneration = op.generation,
                    remoteHref = targetHref,
                    remoteEtag = null,
                    remoteVcard = null,
                    remoteDeleted = true,
                    contentFp = null,
                    error = "远端联系人已被删除",
                )
                p.pushConflicts++
                p.addIssue(SyncIssue(SyncPhase.PUSH, SyncIssueKind.CONFLICT, httpStatus = response.code), contact.displayName)
            }
            response.code == HTTP_REQUEST_TIMEOUT || response.code == HTTP_TOO_MANY_REQUESTS || response.code in 500..599 -> {
                if (response.code == HTTP_REQUEST_TIMEOUT || response.code == HTTP_TOO_MANY_REQUESTS) {
                    safety.settlePutAttempt(attemptNo, ResourcePutResult.REJECTED)
                }
                backoff(op, p, SyncIssue(SyncPhase.PUSH, SyncIssueKind.SERVER, httpStatus = response.code), contact.displayName)
            }
            else -> {
                safety.settlePutAttempt(attemptNo, ResourcePutResult.REJECTED)
                failPermanent(op, p, "HTTP ${response.code}", mapHttpFailure(response.code), response.code)
            }
        }
    }

    /** 复核 UPDATE 前的 UNKNOWN 尝试：返回 "" 表示本轮已完成，非空字符串表示可用于 If-Match 的强 ETag。 */
    private suspend fun recoverUnknownUpdate(
        op: ContactOutboxRecord,
        contact: ContactRecord,
        targetAbId: String,
        targetHref: String,
        targetUrl: String,
        attempt: ResourcePutAttempt,
        p: Progress,
    ): String? {
        val get = client.get(targetUrl)
        return when {
            get.code in 200..299 -> {
                val remoteBody = get.body
                val remoteEtag = EtagNormalizer.forStorage(get.header("ETag"))
                val remoteStrong = EtagNormalizer.strongToken(remoteEtag)
                val remoteFp = VcardEditor.contentFingerprint(remoteBody)
                when {
                    VcardEditor.semanticEqual(remoteBody, attempt.body, ignoreRev = true) -> {
                        safety.settlePutAttempt(attempt.attemptNo, ResourcePutResult.CONFIRMED, remoteEtag)
                        val sameAsCurrent = VcardEditor.semanticEqual(remoteBody, contact.vcardData, ignoreRev = true)
                        if (sameAsCurrent) {
                            contacts.settlePushSuccess(
                                id = contact.id,
                                expectedGeneration = op.generation,
                                expectedVersion = contact.version,
                                addressbookId = targetAbId,
                                remoteHref = targetHref,
                                etag = remoteEtag,
                                contentFp = if (remoteStrong != null) remoteFp else null,
                                source = TagPairSource.GET,
                            )
                            p.pushed++
                            ""
                        } else if (remoteStrong != null) {
                            contacts.refreshVerifiedEtag(contact.id, targetHref, remoteStrong, remoteFp, TagPairSource.GET, op.generation)
                            remoteStrong
                        } else {
                            backoff(op, p, SyncIssue(SyncPhase.PUSH, SyncIssueKind.PROTOCOL), contact.displayName)
                            ""
                        }
                    }
                    matchesConfirmedBaseline(contact.id, targetHref, remoteBody) && remoteStrong != null -> {
                        // 远端仍是修改前基线，证明上次 PUT 未落盘，可安全按新强 ETag 重试
                        safety.settlePutAttempt(attempt.attemptNo, ResourcePutResult.REJECTED)
                        contacts.refreshVerifiedEtag(contact.id, targetHref, remoteStrong, remoteFp, TagPairSource.GET, op.generation)
                        remoteStrong
                    }
                    else -> {
                        safety.settlePutAttempt(attempt.attemptNo, ResourcePutResult.REJECTED)
                        contacts.settlePushConflict(
                            id = contact.id,
                            expectedGeneration = op.generation,
                            remoteHref = targetHref,
                            remoteEtag = remoteEtag,
                            remoteVcard = remoteBody,
                            remoteDeleted = false,
                            contentFp = if (remoteStrong != null) remoteFp else null,
                            error = "更新请求结果未知，复核发现远端已变更",
                        )
                        p.pushConflicts++
                        p.addIssue(SyncIssue(SyncPhase.PUSH, SyncIssueKind.CONFLICT), contact.displayName)
                        ""
                    }
                }
            }
            get.code == HTTP_NOT_FOUND || get.code == HTTP_GONE -> {
                safety.settlePutAttempt(attempt.attemptNo, ResourcePutResult.REJECTED)
                contacts.settlePushConflict(
                    id = contact.id,
                    expectedGeneration = op.generation,
                    remoteHref = targetHref,
                    remoteEtag = null,
                    remoteVcard = null,
                    remoteDeleted = true,
                    contentFp = null,
                    error = "远端联系人已被删除",
                )
                p.pushConflicts++
                p.addIssue(SyncIssue(SyncPhase.PUSH, SyncIssueKind.CONFLICT, httpStatus = get.code), contact.displayName)
                ""
            }
            else -> {
                backoff(op, p, SyncIssue(SyncPhase.PUSH, SyncIssueKind.SERVER, httpStatus = get.code), contact.displayName)
                ""
            }
        }
    }

    /** 弱/缺失/未配对 ETag 时 GET 复核：若远端匹配本地或 `CONFIRMED` 基线则重新配对并返回强 ETag，否则标记冲突。 */
    private suspend fun reverifyForUpdate(
        op: ContactOutboxRecord,
        contact: ContactRecord,
        targetHref: String,
        targetUrl: String,
        p: Progress,
    ): String? {
        val get = client.get(targetUrl)
        when {
            get.code in 200..299 -> {
                val remoteBody = get.body
                val remoteEtag = EtagNormalizer.forStorage(get.header("ETag"))
                val remoteStrong = EtagNormalizer.strongToken(remoteEtag)
                val remoteFp = VcardEditor.contentFingerprint(remoteBody)
                if (remoteStrong == null) {
                    backoff(op, p, SyncIssue(SyncPhase.PUSH, SyncIssueKind.PROTOCOL), contact.displayName)
                    return null
                }
                if (VcardEditor.semanticEqual(remoteBody, contact.vcardData, ignoreRev = true)) {
                    contacts.settlePushSuccess(
                        id = contact.id,
                        expectedGeneration = op.generation,
                        expectedVersion = contact.version,
                        addressbookId = op.targetAddressbookId,
                        remoteHref = targetHref,
                        etag = remoteStrong,
                        contentFp = remoteFp,
                        source = TagPairSource.GET,
                    )
                    p.pushed++
                    return null
                }
                if (matchesConfirmedBaseline(contact.id, targetHref, remoteBody)) {
                    contacts.refreshVerifiedEtag(contact.id, targetHref, remoteStrong, remoteFp, TagPairSource.GET, op.generation)
                    return remoteStrong
                }
                contacts.settlePushConflict(
                    id = contact.id,
                    expectedGeneration = op.generation,
                    remoteHref = targetHref,
                    remoteEtag = remoteStrong,
                    remoteVcard = remoteBody,
                    remoteDeleted = false,
                    contentFp = remoteFp,
                    error = "缺少可用强 ETag，复核发现远端版本已变化",
                )
                p.pushConflicts++
                p.addIssue(SyncIssue(SyncPhase.PUSH, SyncIssueKind.CONFLICT), contact.displayName)
                return null
            }
            get.code == HTTP_NOT_FOUND || get.code == HTTP_GONE -> {
                contacts.settlePushConflict(
                    id = contact.id,
                    expectedGeneration = op.generation,
                    remoteHref = targetHref,
                    remoteEtag = null,
                    remoteVcard = null,
                    remoteDeleted = true,
                    contentFp = null,
                    error = "远端联系人已被删除",
                )
                p.pushConflicts++
                p.addIssue(SyncIssue(SyncPhase.PUSH, SyncIssueKind.CONFLICT, httpStatus = get.code), contact.displayName)
                return null
            }
            else -> {
                backoff(op, p, SyncIssue(SyncPhase.PUSH, SyncIssueKind.SERVER, httpStatus = get.code), contact.displayName)
                return null
            }
        }
    }

    /** `PUT 412` 处理：拉取远端最新内容；语义等价则自愈成功，否则标记冲突并保存远端快照。 */
    private suspend fun handlePut412(
        op: ContactOutboxRecord,
        contact: ContactRecord,
        targetAbId: String,
        targetHref: String,
        targetUrl: String,
        localBody: String,
        attemptNo: Long,
        p: Progress,
    ) {
        safety.settlePutAttempt(attemptNo, ResourcePutResult.REJECTED)
        val get = client.get(targetUrl)
        when {
            get.code in 200..299 -> {
                val remoteBody = get.body
                val remoteEtag = EtagNormalizer.forStorage(get.header("ETag"))
                val remoteStrong = EtagNormalizer.strongToken(remoteEtag)
                val remoteFp = VcardEditor.contentFingerprint(remoteBody)
                if (VcardEditor.semanticEqual(remoteBody, localBody, ignoreRev = true)) {
                    // 语义自愈：远端内容与本次本地提交等价，直接结算成功
                    if (contacts.settlePushSuccess(
                            id = contact.id,
                            expectedGeneration = op.generation,
                            expectedVersion = contact.version,
                            addressbookId = targetAbId,
                            remoteHref = targetHref,
                            etag = remoteEtag,
                            contentFp = if (remoteStrong != null) remoteFp else null,
                            source = TagPairSource.GET,
                        )
                    ) {
                        p.pushed++
                    }
                } else {
                    contacts.settlePushConflict(
                        id = contact.id,
                        expectedGeneration = op.generation,
                        remoteHref = targetHref,
                        remoteEtag = remoteEtag,
                        remoteVcard = remoteBody,
                        remoteDeleted = false,
                        contentFp = if (remoteStrong != null) remoteFp else null,
                        error = "HTTP 412：远端存在不同版本",
                    )
                    p.pushConflicts++
                    p.addIssue(SyncIssue(SyncPhase.PUSH, SyncIssueKind.CONFLICT, httpStatus = HTTP_PRECONDITION_FAILED), contact.displayName)
                }
            }
            get.code == HTTP_NOT_FOUND || get.code == HTTP_GONE -> {
                contacts.settlePushConflict(
                    id = contact.id,
                    expectedGeneration = op.generation,
                    remoteHref = targetHref,
                    remoteEtag = null,
                    remoteVcard = null,
                    remoteDeleted = true,
                    contentFp = null,
                    error = "HTTP 412：远端联系人已被删除",
                )
                p.pushConflicts++
                p.addIssue(SyncIssue(SyncPhase.PUSH, SyncIssueKind.CONFLICT, httpStatus = HTTP_PRECONDITION_FAILED), contact.displayName)
            }
            else -> {
                backoff(op, p, SyncIssue(SyncPhase.PUSH, SyncIssueKind.SERVER, httpStatus = get.code), contact.displayName)
            }
        }
    }

    /** 跨通讯录两阶段 `MOVE`：先确认目标副本落盘并原子记入 `confirmed_target_*`，再条件删除源副本。 */
    private suspend fun pushMove(op: ContactOutboxRecord, contact: ContactRecord, p: Progress) {
        val targetAb = addressBooks.get(op.targetAddressbookId)
        if (targetAb == null || targetAb.isReadonly) {
            failPermanent(op, p, "目标通讯录不存在或只读", SyncIssueKind.PERMISSION)
            return
        }

        var confirmedHref = op.confirmedTargetHref
        var confirmedVcard = op.confirmedTargetVcard
        var confirmedEtag = op.confirmedTargetEtag

        // 步骤 1：目标副本尚未确认
        if (!op.isMoveCleanupOnly || confirmedHref == null) {
            val targetHref = resolveTargetHref(targetAb, op.targetHref, contact.uid)
            val targetUrl = targetHref?.let(::absolute)
            if (targetHref == null || targetUrl == null) {
                failPermanent(op, p, "无法生成合法目标通讯录资源路径", SyncIssueKind.INVALID_TARGET)
                return
            }

            // 恢复未决 UNKNOWN 创建尝试
            val pendingUnknown = safety.listPutAttempts(contact.id, targetHref).lastOrNull { it.isUnknown }
            var alreadyConfirmed = false
            if (pendingUnknown != null) {
                val get = client.get(targetUrl)
                if (get.code in 200..299 && VcardEditor.semanticEqual(get.body, pendingUnknown.body, ignoreRev = true)) {
                    val etag = EtagNormalizer.forStorage(get.header("ETag"))
                    safety.settlePutAttempt(pendingUnknown.attemptNo, ResourcePutResult.CONFIRMED, etag)
                    outbox.markConfirmedTarget(contact.id, op.generation, targetHref, pendingUnknown.body, etag)
                    confirmedHref = targetHref
                    confirmedVcard = pendingUnknown.body
                    confirmedEtag = etag
                    alreadyConfirmed = true
                } else if (get.code in 200..299) {
                    safety.settlePutAttempt(pendingUnknown.attemptNo, ResourcePutResult.REJECTED)
                    contacts.settlePushConflict(
                        id = contact.id,
                        expectedGeneration = op.generation,
                        remoteHref = targetHref,
                        remoteEtag = EtagNormalizer.forStorage(get.header("ETag")),
                        remoteVcard = get.body,
                        remoteDeleted = false,
                        contentFp = null,
                        error = "移动目标已存在不同版本",
                    )
                    p.pushConflicts++
                    p.addIssue(SyncIssue(SyncPhase.PUSH, SyncIssueKind.CONFLICT), contact.displayName)
                    return
                } else if (get.code == HTTP_NOT_FOUND || get.code == HTTP_GONE) {
                    safety.settlePutAttempt(pendingUnknown.attemptNo, ResourcePutResult.REJECTED)
                } else {
                    backoff(op, p, SyncIssue(SyncPhase.PUSH, SyncIssueKind.SERVER, httpStatus = get.code), contact.displayName)
                    return
                }
            }

            if (!alreadyConfirmed) {
                val body = contact.vcardData
                val attemptNo = safety.recordPutAttempt(
                    entityId = contact.id,
                    generation = op.generation,
                    opKind = ResourceOpKind.MOVE,
                    containerId = targetAb.id,
                    href = targetHref,
                    body = body,
                    entityVersion = contact.version,
                    condKind = PutAttemptCond.IF_NONE_MATCH_ANY,
                )
                val response = try {
                    client.put(targetUrl, body, contentType = VCARD_CONTENT_TYPE, ifNoneMatchAny = true)
                } catch (e: CalDavException) {
                    backoff(op, p, syncIssue(SyncPhase.PUSH, e), contact.displayName)
                    return
                }
                when {
                    response.code in 200..299 && response.code != HTTP_ACCEPTED -> {
                        val (etag, _, _) = resolveConfirmedEtagAndFp(response, targetUrl, body)
                        safety.settlePutAttempt(attemptNo, ResourcePutResult.CONFIRMED, etag)
                        outbox.markConfirmedTarget(contact.id, op.generation, targetHref, body, etag)
                        confirmedHref = targetHref
                        confirmedVcard = body
                        confirmedEtag = etag
                    }
                    response.code == HTTP_ACCEPTED -> {
                        backoff(op, p, SyncIssue(SyncPhase.PUSH, SyncIssueKind.ACCEPTED_PENDING, httpStatus = HTTP_ACCEPTED), contact.displayName)
                        return
                    }
                    response.code == HTTP_PRECONDITION_FAILED -> {
                        safety.settlePutAttempt(attemptNo, ResourcePutResult.REJECTED)
                        val get = client.get(targetUrl)
                        if (get.code in 200..299 && VcardEditor.semanticEqual(get.body, body, ignoreRev = true)) {
                            val etag = EtagNormalizer.forStorage(get.header("ETag"))
                            outbox.markConfirmedTarget(contact.id, op.generation, targetHref, body, etag)
                            confirmedHref = targetHref
                            confirmedVcard = body
                            confirmedEtag = etag
                        } else if (get.code in 200..299) {
                            contacts.settlePushConflict(
                                id = contact.id,
                                expectedGeneration = op.generation,
                                remoteHref = targetHref,
                                remoteEtag = EtagNormalizer.forStorage(get.header("ETag")),
                                remoteVcard = get.body,
                                remoteDeleted = false,
                                contentFp = null,
                                error = "HTTP 412：移动目标已存在不同版本",
                            )
                            p.pushConflicts++
                            p.addIssue(SyncIssue(SyncPhase.PUSH, SyncIssueKind.CONFLICT, httpStatus = HTTP_PRECONDITION_FAILED), contact.displayName)
                            return
                        } else {
                            backoff(op, p, SyncIssue(SyncPhase.PUSH, SyncIssueKind.SERVER, httpStatus = get.code), contact.displayName)
                            return
                        }
                    }
                    else -> {
                        if (response.code !in 500..599) safety.settlePutAttempt(attemptNo, ResourcePutResult.REJECTED)
                        if (response.code in 500..599 || response.code == HTTP_REQUEST_TIMEOUT || response.code == HTTP_TOO_MANY_REQUESTS) {
                            backoff(op, p, SyncIssue(SyncPhase.PUSH, SyncIssueKind.SERVER, httpStatus = response.code), contact.displayName)
                        } else {
                            failPermanent(op, p, "HTTP ${response.code}", mapHttpFailure(response.code), response.code)
                        }
                        return
                    }
                }
            }
        }

        // 步骤 2：目标已确认，清理源副本
        val sourceHref = op.oldRemoteHref
        if (!op.sourceDeleted && !sourceHref.isNullOrBlank()) {
            val sourceUrl = absolute(sourceHref)
            if (sourceUrl == null) {
                backoff(op, p, SyncIssue(SyncPhase.PUSH, SyncIssueKind.UNCONFIRMED_RESIDUE), contact.displayName)
                return
            }
            val strongSourceEtag = resolveStrongEtagForSourceDelete(op, contact, sourceHref, sourceUrl)
            if (strongSourceEtag == SOURCE_ALREADY_GONE) {
                outbox.markSourceDeleted(contact.id, op.generation)
            } else if (strongSourceEtag == null) {
                backoff(op, p, SyncIssue(SyncPhase.PUSH, SyncIssueKind.UNCONFIRMED_RESIDUE), contact.displayName)
                return
            } else {
                if (!outbox.recordSourceDeleteRequest(contact.id, op.generation, strongSourceEtag)) return
                val del = try {
                    client.delete(sourceUrl, ifMatchEtag = strongSourceEtag)
                } catch (e: CalDavException) {
                    backoff(op, p, syncIssue(SyncPhase.PUSH, e), contact.displayName)
                    return
                }
                when {
                    del.code == HTTP_ACCEPTED -> {
                        backoff(op, p, SyncIssue(SyncPhase.PUSH, SyncIssueKind.ACCEPTED_PENDING, httpStatus = HTTP_ACCEPTED), contact.displayName)
                        return
                    }
                    del.code in 200..299 || del.code == HTTP_NOT_FOUND || del.code == HTTP_GONE -> {
                        outbox.markSourceDeleted(contact.id, op.generation)
                    }
                    del.code == HTTP_PRECONDITION_FAILED -> {
                        val check = client.get(sourceUrl)
                        if (check.code == HTTP_NOT_FOUND || check.code == HTTP_GONE) {
                            outbox.markSourceDeleted(contact.id, op.generation)
                        } else {
                            p.addIssue(SyncIssue(SyncPhase.PUSH, SyncIssueKind.UNCONFIRMED_RESIDUE, httpStatus = HTTP_PRECONDITION_FAILED), contact.displayName)
                            p.pushRetrying++
                            outbox.recordBackoff(contact.id, op.generation, clock() + nextBackoffMs(op.attemptCount), "源副本已被修改，保留目标副本待核实")
                            return
                        }
                    }
                    else -> {
                        backoff(op, p, SyncIssue(SyncPhase.PUSH, SyncIssueKind.SERVER, httpStatus = del.code), contact.displayName)
                        return
                    }
                }
            }
        }

        val finalHref = confirmedHref ?: return
        val finalFp = if (EtagNormalizer.strongToken(confirmedEtag) != null && confirmedVcard != null) {
            VcardEditor.contentFingerprint(confirmedVcard)
        } else {
            null
        }
        // P1-2：若步骤 1 确认后用户在源清理退避期间继续编辑了联系人，传 -1 强制保留 MODIFIED_LOCAL 并转 UPDATE，
        // 绝不把尚未上传的编辑结算为 CLEAN。
        val matchesConfirmedBody = confirmedVcard != null &&
            VcardEditor.semanticEqual(contact.vcardData, confirmedVcard, ignoreRev = false)
        val expectedVer = if (matchesConfirmedBody) contact.version else -1
        if (contacts.settlePushSuccess(
                id = contact.id,
                expectedGeneration = op.generation,
                expectedVersion = expectedVer,
                addressbookId = targetAb.id,
                remoteHref = finalHref,
                etag = confirmedEtag,
                contentFp = finalFp,
                source = TagPairSource.PUT,
            )
        ) {
            p.pushed++
        }
    }

    private suspend fun pushDelete(op: ContactOutboxRecord, contact: ContactRecord, p: Progress) {
        val targetHref = op.oldRemoteHref ?: contact.remoteHref
        if (targetHref.isNullOrBlank() || op.sourceDeleted) {
            if (contacts.settlePushDeleteSuccess(contact.id, op.generation)) p.pushed++
            return
        }
        val targetUrl = absolute(targetHref)
        if (targetUrl == null) {
            failPermanent(op, p, "无法拼接合法删除 URL", SyncIssueKind.INVALID_TARGET)
            return
        }

        val latestAttempt = safety.listPutAttempts(contact.id, targetHref).lastOrNull()
        val hasPaired = hasVerifiedTagPair(contact, targetHref, op.oldEtag ?: contact.etag, op.generation, allowCurrentBody = true)
        val decision = evaluateDeletePermission(
            etag = op.oldEtag ?: contact.etag,
            hasPairedStrongTag = hasPaired,
            latestAttemptResult = latestAttempt?.result,
            baselineKind = safety.listRecreateBaselines(contact.id).lastOrNull { it.href == targetHref }?.kind,
        )

        var strongEtag: String? = EtagNormalizer.strongToken(op.oldEtag ?: contact.etag)
        if (decision != ResourceEvidenceDecision.ALLOW || strongEtag == null) {
            // §13.3 墓碑授权矩阵：存在 UNKNOWN 尝试时禁止删除，绝不凭正文相等确认尝试并发出 DELETE
            if (decision == ResourceEvidenceDecision.DENY_DELETE) {
                backoff(op, p, SyncIssue(SyncPhase.PUSH, SyncIssueKind.UNCONFIRMED_RESIDUE), contact.displayName)
                return
            }
            val verified = client.get(targetUrl)
            when {
                verified.code == HTTP_NOT_FOUND || verified.code == HTTP_GONE -> {
                    if (contacts.settlePushDeleteSuccess(contact.id, op.generation)) p.pushed++
                    return
                }
                verified.code in 200..299 -> {
                    val remoteEtag = EtagNormalizer.forStorage(verified.header("ETag"))
                    val remoteStrong = EtagNormalizer.strongToken(remoteEtag)
                    val remoteBody = verified.body
                    val matchesKnown = VcardEditor.semanticEqual(remoteBody, contact.vcardData, ignoreRev = true) ||
                        matchesConfirmedBaseline(contact.id, targetHref, remoteBody)
                    if (!matchesKnown || remoteStrong == null) {
                        contacts.settlePushConflict(
                            id = contact.id,
                            expectedGeneration = op.generation,
                            remoteHref = targetHref,
                            remoteEtag = remoteEtag,
                            remoteVcard = remoteBody,
                            remoteDeleted = false,
                            contentFp = if (remoteStrong != null) VcardEditor.contentFingerprint(remoteBody) else null,
                            error = "删除前复核发现远端已变更",
                        )
                        p.pushConflicts++
                        p.addIssue(SyncIssue(SyncPhase.PUSH, SyncIssueKind.CONFLICT), contact.displayName)
                        return
                    }
                    safety.recordTagPair(
                        entityId = contact.id,
                        href = targetHref,
                        etag = remoteStrong,
                        contentFp = VcardEditor.contentFingerprint(remoteBody),
                        source = TagPairSource.GET,
                        generation = op.generation,
                    )
                    strongEtag = remoteStrong
                }
                else -> {
                    backoff(op, p, SyncIssue(SyncPhase.PUSH, SyncIssueKind.SERVER, httpStatus = verified.code), contact.displayName)
                    return
                }
            }
        }

        val etagToUse = strongEtag
        if (!outbox.recordSourceDeleteRequest(contact.id, op.generation, etagToUse)) return
        val del = try {
            client.delete(targetUrl, ifMatchEtag = etagToUse)
        } catch (e: CalDavException) {
            backoff(op, p, syncIssue(SyncPhase.PUSH, e), contact.displayName)
            return
        }
        when {
            del.code == HTTP_ACCEPTED -> {
                backoff(op, p, SyncIssue(SyncPhase.PUSH, SyncIssueKind.ACCEPTED_PENDING, httpStatus = HTTP_ACCEPTED), contact.displayName)
            }
            del.code in 200..299 || del.code == HTTP_NOT_FOUND || del.code == HTTP_GONE -> {
                outbox.markSourceDeleted(contact.id, op.generation)
                if (contacts.settlePushDeleteSuccess(contact.id, op.generation)) p.pushed++
            }
            del.code == HTTP_PRECONDITION_FAILED -> {
                safety.invalidateTagPairsAt(contact.id, targetHref, op.oldEtag ?: contact.etag)
                val check = client.get(targetUrl)
                if (check.code == HTTP_NOT_FOUND || check.code == HTTP_GONE) {
                    outbox.markSourceDeleted(contact.id, op.generation)
                    if (contacts.settlePushDeleteSuccess(contact.id, op.generation)) p.pushed++
                } else if (check.code in 200..299) {
                    val remoteEtag = EtagNormalizer.forStorage(check.header("ETag"))
                    val remoteStrong = EtagNormalizer.strongToken(remoteEtag)
                    contacts.settlePushConflict(
                        id = contact.id,
                        expectedGeneration = op.generation,
                        remoteHref = targetHref,
                        remoteEtag = remoteEtag,
                        remoteVcard = check.body,
                        remoteDeleted = false,
                        contentFp = if (remoteStrong != null) VcardEditor.contentFingerprint(check.body) else null,
                        error = "HTTP 412：远端联系人已更新，取消删除",
                    )
                    p.pushConflicts++
                    p.addIssue(SyncIssue(SyncPhase.PUSH, SyncIssueKind.CONFLICT, httpStatus = HTTP_PRECONDITION_FAILED), contact.displayName)
                } else {
                    backoff(op, p, SyncIssue(SyncPhase.PUSH, SyncIssueKind.SERVER, httpStatus = check.code), contact.displayName)
                }
            }
            else -> {
                backoff(op, p, SyncIssue(SyncPhase.PUSH, SyncIssueKind.SERVER, httpStatus = del.code), contact.displayName)
            }
        }
    }

    private suspend fun resolveStrongEtagForSourceDelete(
        op: ContactOutboxRecord,
        contact: ContactRecord,
        sourceHref: String,
        sourceUrl: String,
    ): String? {
        val candidate = EtagNormalizer.strongToken(op.sourceDeleteEtag ?: op.oldEtag)
        if (candidate != null &&
            hasVerifiedTagPair(
                contact = contact,
                href = sourceHref,
                etag = candidate,
                maxGeneration = op.generation,
                allowCurrentBody = true,
                extraCandidateBody = op.confirmedTargetVcard,
            )
        ) {
            return candidate
        }
        val check = client.get(sourceUrl)
        if (check.code == HTTP_NOT_FOUND || check.code == HTTP_GONE) return SOURCE_ALREADY_GONE
        if (check.code !in 200..299) return null
        val remoteStrong = EtagNormalizer.strongToken(check.header("ETag")) ?: return null
        val remoteBody = check.body
        val safe = matchesConfirmedBaseline(contact.id, sourceHref, remoteBody) ||
            VcardEditor.semanticEqual(remoteBody, op.confirmedTargetVcard ?: contact.vcardData, ignoreRev = true)
        return if (safe) remoteStrong else null
    }

    /** 校验强 ETag 配对时必须同时核对期望正文指纹（CONFIRMED 基线或允许的当前/目标正文）与世代上限。 */
    private fun hasVerifiedTagPair(
        contact: ContactRecord,
        href: String,
        etag: String?,
        maxGeneration: Long,
        allowCurrentBody: Boolean,
        extraCandidateBody: String? = null,
    ): Boolean {
        val strong = EtagNormalizer.strongToken(etag) ?: return false
        val candidates = buildList {
            for (baseline in safety.listRecreateBaselines(contact.id)) {
                if (baseline.isConfirmed && baseline.href == href) {
                    add(VcardEditor.contentFingerprint(baseline.body))
                }
            }
            if (allowCurrentBody) add(VcardEditor.contentFingerprint(contact.vcardData))
            if (extraCandidateBody != null) add(VcardEditor.contentFingerprint(extraCandidateBody))
        }.distinct()
        return candidates.any { fp ->
            safety.isPairedStrongTag(contact.id, href, strong, expectedContentFp = fp, maxGeneration = maxGeneration)
        }
    }

    /** PUT 2xx 成功后提取强 ETag；若响应缺少强 ETag，补发一次 GET 核实配对（绝不把弱/空标签配成强证据）。 */
    private suspend fun resolveConfirmedEtagAndFp(
        putResponse: DavResponse,
        targetUrl: String,
        localBody: String,
    ): Triple<String?, String?, TagPairSource> {
        val directRaw = putResponse.header("ETag")
        val directStrong = EtagNormalizer.strongToken(directRaw)
        if (directStrong != null) {
            return Triple(directStrong, VcardEditor.contentFingerprint(localBody), TagPairSource.PUT)
        }
        val get = try {
            client.get(targetUrl)
        } catch (_: CalDavException) {
            return Triple(EtagNormalizer.forStorage(directRaw), null, TagPairSource.PUT)
        }
        if (get.code in 200..299) {
            val remoteRaw = get.header("ETag")
            val remoteStrong = EtagNormalizer.strongToken(remoteRaw)
            if (remoteStrong != null && VcardEditor.semanticEqual(get.body, localBody, ignoreRev = true)) {
                return Triple(remoteStrong, VcardEditor.contentFingerprint(get.body), TagPairSource.GET)
            }
            return Triple(EtagNormalizer.forStorage(remoteRaw), null, TagPairSource.GET)
        }
        return Triple(EtagNormalizer.forStorage(directRaw), null, TagPairSource.PUT)
    }

    private fun matchesConfirmedBaseline(contactId: String, href: String, remoteBody: String): Boolean =
        safety.listRecreateBaselines(contactId).any {
            it.isConfirmed && it.href == href && VcardEditor.semanticEqual(remoteBody, it.body, ignoreRev = true)
        }

    private fun resolveTargetHref(ab: AddressBookRecord, requestedHref: String?, uid: String?): String? {
        if (!requestedHref.isNullOrBlank()) {
            return HrefNormalizer.canonicalize(requestedHref, client.serverUrl)
        }
        val safeUid = uid?.takeIf { it.isNotBlank() } ?: ids()
        return HrefNormalizer.canonicalizeSegmentPath(client.serverUrl, ab.remoteUrl, "$safeUid.vcf")
    }

    private fun backoff(op: ContactOutboxRecord, p: Progress, issue: SyncIssue, label: String) {
        outbox.recordBackoff(op.contactId, op.generation, clock() + nextBackoffMs(op.attemptCount), issue.message)
        p.pushRetrying++
        p.addIssue(issue, label)
    }

    private fun failPermanent(
        op: ContactOutboxRecord,
        p: Progress,
        reason: String,
        kind: SyncIssueKind,
        httpStatus: Int? = null,
    ) {
        contacts.settlePushError(op.contactId, op.generation, reason)
        p.pushErrors++
        p.addIssue(SyncIssue(SyncPhase.PUSH, kind, httpStatus = httpStatus), reason)
    }

    // ---------------------------------------------------------------- Phase C: Pull

    private suspend fun pullAddressBook(ab: AddressBookRecord, forceFullPull: Boolean, p: Progress) {
        val collectionUrl = absolute(ab.remoteUrl) ?: run {
            p.addIssue(SyncIssue(SyncPhase.PULL, SyncIssueKind.DISCOVERY_PATH), ab.displayName)
            return
        }

        // Depth 0 探测 ctag + sync-token
        val metaResponse = client.propfind(collectionUrl, depth = 0, body = COLLECTION_META_PROPFIND)
        if (metaResponse.code !in 200..299) {
            p.addIssue(SyncIssue(SyncPhase.PULL, mapHttpFailure(metaResponse.code), httpStatus = metaResponse.code), ab.displayName)
            return
        }
        val meta = SyncDavReader.readMeta(metaResponse.body, metaResponse.finalUrl ?: collectionUrl, ab.remoteUrl)
        val remoteCtag = meta.ctag
        val remoteToken = meta.token

        val unchanged = !forceFullPull &&
            ab.initialized &&
            remoteCtag != null &&
            ab.ctag == remoteCtag &&
            (!ab.supportsSyncToken || (remoteToken != null && ab.syncToken == remoteToken))
        if (unchanged) {
            p.skippedByCtag++
            return
        }

        p.pulledAddressBooks++
        var expectedToken = ab.syncToken
        var invalidatedToken: String? = null
        var tokenClearedInDb = false
        var supportsSyncToken = ab.supportsSyncToken

        // 优先尝试增量 sync-collection
        val canIncremental = !forceFullPull && ab.initialized && supportsSyncToken && !expectedToken.isNullOrBlank()
        var report: CardDavReport? = null
        var isFullPull = false

        if (canIncremental) {
            val incResponse = client.report(collectionUrl, CardDavXml.syncCollectionBody(expectedToken), depth = 1)
            when {
                incResponse.code in 200..299 -> {
                    val parsed = CardDavXml.parseReport(incResponse.body)
                    if (parsed.valid) {
                        report = parsed
                    } else {
                        // 残缺 multistatus，回退全量拉取
                        isFullPull = true
                    }
                }
                incResponse.code in INVALID_SYNC_TOKEN_CODES -> {
                    if (!addressBooks.clearSyncTokenIfMatches(ab.id, expectedToken, ab.ctag)) {
                        // 并发修改了游标，放弃旧拉取提交
                        return
                    }
                    invalidatedToken = expectedToken
                    expectedToken = null
                    tokenClearedInDb = true
                    isFullPull = true
                }
                incResponse.code == HTTP_METHOD_NOT_ALLOWED || incResponse.code == HTTP_NOT_IMPLEMENTED -> {
                    supportsSyncToken = false
                    isFullPull = true
                }
                else -> {
                    p.addIssue(SyncIssue(SyncPhase.PULL, mapHttpFailure(incResponse.code), httpStatus = incResponse.code), ab.displayName)
                    return
                }
            }
        } else {
            isFullPull = true
        }

        var holdCursor = false
        val seenHrefs = linkedSetOf<String>()
        val deletedHrefs = linkedSetOf<String>()

        if (isFullPull) {
            val queryResp = client.report(collectionUrl, CardDavXml.addressBookQueryHrefEtagBody(), depth = 1)
            if (queryResp.code !in 200..299) {
                p.addIssue(SyncIssue(SyncPhase.PULL, mapHttpFailure(queryResp.code), httpStatus = queryResp.code), ab.displayName)
                return
            }
            val queryReport = CardDavXml.parseReport(queryResp.body)
            if (!queryReport.valid) {
                p.addIssue(SyncIssue(SyncPhase.PULL, SyncIssueKind.PROTOCOL), ab.displayName)
                return
            }

            // 检测同规范路径不同字面拼写的共享路径
            val rawByCanon = mutableMapOf<String, MutableSet<String>>()
            val members = mutableListOf<Pair<String, CardDavItem>>()
            for (item in queryReport.items) {
                if (item.statusCode == HTTP_NOT_FOUND || item.statusCode == HTTP_GONE) continue
                if (item.propsFailed || item.statusMalformed) {
                    holdCursor = true
                    continue
                }
                val canon = HrefNormalizer.canonicalize(item.href, queryResp.finalUrl ?: collectionUrl)
                if (canon == null || isSameCollection(canon, ab.remoteUrl)) continue
                rawByCanon.getOrPut(canon) { linkedSetOf() } += item.href.trim()
                seenHrefs += canon
                members += canon to item
            }
            val sharedKeys = rawByCanon.filterValues { it.size > 1 }.keys
            if (sharedKeys.isNotEmpty()) safety.markSharedPaths(ab.id, sharedKeys)

            // 筛选需拉取正文的目标
            val toFetch = mutableListOf<String>()
            val expectedEtagByHref = mutableMapOf<String, String?>()
            for ((canon, item) in members) {
                val etag = EtagNormalizer.forStorage(item.etag)
                expectedEtagByHref[canon] = etag
                val existing = contacts.getByHref(ab.id, canon)
                val unchangedLocal = existing != null &&
                    !etag.isNullOrBlank() &&
                    existing.etag == etag &&
                    existing.vcardData.isNotBlank() &&
                    existing.syncStatus == ResourceSyncStatus.CLEAN
                if (!unchangedLocal) {
                    toFetch += canon
                }
            }

            if (toFetch.isNotEmpty()) {
                val batches = CardDavXml.splitMultigetBatches(toFetch, multigetMaxItems, multigetMaxBytes)
                for (batch in batches) {
                    val fetchOk = fetchMultigetWithFallback(ab, collectionUrl, batch, p)
                    if (!fetchOk) holdCursor = true
                }
            }

            // 完整枚举且无成员错误时才做删除对账
            if (!holdCursor) {
                for (local in contacts.listByAddressBook(ab.id, includeDeleted = false)) {
                    val localHref = local.remoteHref ?: continue
                    if (localHref !in seenHrefs) {
                        val result = contacts.markDeletedRemote(ab.id, localHref)
                        if (result == null) {
                            p.pulledDeleted++
                        } else if (result.syncStatus == ResourceSyncStatus.CONFLICT) {
                            p.pulledConflicts++
                        }
                    }
                }
            }
        } else if (report != null) {
            val missingBodies = mutableListOf<String>()
            for (item in report.items) {
                if (item.propsFailed || item.statusMalformed) {
                    holdCursor = true
                    continue
                }
                val canon = HrefNormalizer.canonicalize(item.href, collectionUrl)
                if (canon == null || isSameCollection(canon, ab.remoteUrl)) continue
                if (item.statusCode == HTTP_NOT_FOUND || item.statusCode == HTTP_GONE) {
                    deletedHrefs += canon
                    continue
                }
                if (item.rawAddressData != null) {
                    applyRemoteCard(ab, canon, item.etag, item.rawAddressData, p)
                } else {
                    missingBodies += canon
                }
            }
            for (href in deletedHrefs) {
                val result = contacts.markDeletedRemote(ab.id, href)
                if (result == null) {
                    p.pulledDeleted++
                } else if (result.syncStatus == ResourceSyncStatus.CONFLICT) {
                    p.pulledConflicts++
                }
            }
            if (missingBodies.isNotEmpty()) {
                for (batch in CardDavXml.splitMultigetBatches(missingBodies, multigetMaxItems, multigetMaxBytes)) {
                    if (!fetchMultigetWithFallback(ab, collectionUrl, batch, p)) holdCursor = true
                }
            }
        }

        // 游标 CAS 提交：若存在成员错误 / 解析失败 / 未完成对账，绝不推进共享游标
        if (holdCursor) return

        val safeRemoteToken = remoteToken?.takeUnless { tokenClearedInDb && it == invalidatedToken }
        val nextToken = when {
            !supportsSyncToken -> null
            !isFullPull && report?.syncToken != null -> report.syncToken
            safeRemoteToken != null -> safeRemoteToken
            tokenClearedInDb -> null
            else -> expectedToken
        }
        addressBooks.commitPullCursorCas(
            id = ab.id,
            expectedSyncToken = expectedToken,
            expectedCtag = ab.ctag,
            expectedInitialized = ab.initialized,
            newSupportsSyncToken = supportsSyncToken,
            newCtag = remoteCtag,
            newSyncToken = nextToken,
            newInitialized = true,
        )
    }

    /**
     * `addressbook-multiget`（固定 `Depth: 0`）：失败/缺失成员时二分拆分批次，缩到单条仍失败则回退单条 `GET`。
     * 返回 `true` 表示批次内所有成员均已妥善处理。
     */
    private suspend fun fetchMultigetWithFallback(
        ab: AddressBookRecord,
        collectionUrl: String,
        batch: List<String>,
        p: Progress,
    ): Boolean {
        if (batch.isEmpty()) return true
        val response = try {
            client.report(
                url = collectionUrl,
                body = CardDavXml.addressBookMultigetBody(batch, includeAddressData = true),
                depth = 0,
            )
        } catch (e: CalDavException) {
            return splitOrGetFallback(ab, collectionUrl, batch, p, syncIssue(SyncPhase.PULL, e))
        }

        if (response.code !in 200..299) {
            return splitOrGetFallback(
                ab = ab,
                collectionUrl = collectionUrl,
                batch = batch,
                p = p,
                issue = SyncIssue(SyncPhase.PULL, mapHttpFailure(response.code), httpStatus = response.code),
            )
        }

        val parsed = CardDavXml.parseReport(response.body)
        if (!parsed.valid) {
            return splitOrGetFallback(ab, collectionUrl, batch, p, SyncIssue(SyncPhase.PULL, SyncIssueKind.PROTOCOL))
        }

        val requestedSet = batch.toSet()
        val handled = linkedSetOf<String>()
        var allOk = true
        for (item in parsed.items) {
            val canon = HrefNormalizer.canonicalize(item.href, response.finalUrl ?: collectionUrl)
            // P1-5：严禁应用不在本次 multiget batch 内的越界成员（防止额外 404 误删或额外正文串写），并扣住游标
            if (canon == null || canon !in requestedSet) {
                allOk = false
                continue
            }
            if (item.statusCode == HTTP_NOT_FOUND || item.statusCode == HTTP_GONE) {
                val res = contacts.markDeletedRemote(ab.id, canon)
                if (res == null) p.pulledDeleted++ else if (res.syncStatus == ResourceSyncStatus.CONFLICT) p.pulledConflicts++
                handled += canon
                continue
            }
            if (item.propsFailed || item.statusMalformed || item.rawAddressData == null) {
                // 单条缺失正文：回退单条 GET 复核
                if (!fetchSingleCardByGet(ab, canon, p)) allOk = false
                handled += canon
                continue
            }
            applyRemoteCard(ab, canon, item.etag, item.rawAddressData, p)
            handled += canon
        }

        val remaining = batch.filterNot { it in handled }
        for (missingHref in remaining) {
            if (!fetchSingleCardByGet(ab, missingHref, p)) allOk = false
        }
        return allOk
    }

    private suspend fun splitOrGetFallback(
        ab: AddressBookRecord,
        collectionUrl: String,
        batch: List<String>,
        p: Progress,
        issue: SyncIssue,
    ): Boolean {
        if (batch.size == 1) {
            return fetchSingleCardByGet(ab, batch.single(), p, fallbackIssue = issue)
        }
        val mid = batch.size / 2
        val leftOk = fetchMultigetWithFallback(ab, collectionUrl, batch.subList(0, mid), p)
        val rightOk = fetchMultigetWithFallback(ab, collectionUrl, batch.subList(mid, batch.size), p)
        return leftOk && rightOk
    }

    private suspend fun fetchSingleCardByGet(
        ab: AddressBookRecord,
        href: String,
        p: Progress,
        fallbackIssue: SyncIssue? = null,
    ): Boolean {
        val url = absolute(href) ?: run {
            p.addIssue(fallbackIssue ?: SyncIssue(SyncPhase.PULL, SyncIssueKind.DISCOVERY_PATH), href)
            return false
        }
        val get = try {
            client.get(url)
        } catch (e: CalDavException) {
            p.addIssue(syncIssue(SyncPhase.PULL, e), href)
            return false
        }
        return when {
            get.code in 200..299 -> {
                applyRemoteCard(ab, href, get.header("ETag"), get.body, p)
                true
            }
            get.code == HTTP_NOT_FOUND || get.code == HTTP_GONE -> {
                val res = contacts.markDeletedRemote(ab.id, href)
                if (res == null) p.pulledDeleted++ else if (res.syncStatus == ResourceSyncStatus.CONFLICT) p.pulledConflicts++
                true
            }
            else -> {
                p.addIssue(SyncIssue(SyncPhase.PULL, mapHttpFailure(get.code), httpStatus = get.code), href)
                false
            }
        }
    }

    private fun applyRemoteCard(
        ab: AddressBookRecord,
        canonicalHref: String,
        rawEtag: String?,
        rawVcard: String,
        p: Progress,
    ) {
        val etag = EtagNormalizer.forStorage(rawEtag)
        val parsed = VcardEditor.parse(rawVcard)
        val reason = parsed.quarantineReason ?: if (parsed.uid.isNullOrBlank()) "MISSING_UID" else null
        if (reason != null) {
            contacts.quarantineFromRemote(
                addressbookId = ab.id,
                remoteHref = canonicalHref,
                etag = etag,
                vcardData = rawVcard,
                reason = reason,
                uid = parsed.uid,
                vcardVersion = parsed.version.ifBlank { "unknown" },
                displayName = parsed.displayName,
                contentFp = if (EtagNormalizer.strongToken(etag) != null) VcardEditor.contentFingerprint(rawVcard) else null,
            )
            p.pulledQuarantined++
            return
        }

        val uid = parsed.uid ?: return
        val contentFp = if (EtagNormalizer.strongToken(etag) != null) VcardEditor.contentFingerprint(rawVcard) else ""
        when (
            contacts.upsertFromRemote(
                addressbookId = ab.id,
                uid = uid,
                remoteHref = canonicalHref,
                etag = etag,
                vcardData = rawVcard,
                contentFp = contentFp,
                fields = parsed.toContactFields(),
                vcardVersion = parsed.version.ifBlank { "3.0" },
                source = TagPairSource.PULL,
            )
        ) {
            is ContactUpsertResult.Inserted -> p.pulledInserted++
            is ContactUpsertResult.UpdatedClean -> p.pulledUpdated++
            is ContactUpsertResult.MarkedConflict -> p.pulledConflicts++
            is ContactUpsertResult.Unchanged,
            is ContactUpsertResult.SkippedDirty,
            -> Unit
        }
    }

    // ---------------------------------------------------------------- Helpers

    private fun absolute(path: String): String? = HrefNormalizer.toUrl(client.serverUrl, path)

    private fun isSameCollection(a: String, b: String): Boolean = a.trimEnd('/') == b.trimEnd('/')

    private fun mapDiscoveryFailure(failure: DiscoveryFailure): SyncIssueKind = when (failure) {
        DiscoveryFailure.PATH -> SyncIssueKind.DISCOVERY_PATH
        DiscoveryFailure.NOT_FOUND -> SyncIssueKind.DISCOVERY_PATH
        DiscoveryFailure.NO_CALENDARS -> SyncIssueKind.NO_CALENDARS
        DiscoveryFailure.AUTH -> SyncIssueKind.AUTH
        DiscoveryFailure.TLS -> SyncIssueKind.CERTIFICATE
        DiscoveryFailure.NETWORK -> SyncIssueKind.NETWORK
        DiscoveryFailure.PARSE -> SyncIssueKind.PROTOCOL
    }

    private fun mapHttpFailure(code: Int): SyncIssueKind = when {
        code == HTTP_UNAUTHORIZED || code == HTTP_PROXY_AUTH_REQUIRED -> SyncIssueKind.AUTH
        code == HTTP_FORBIDDEN -> SyncIssueKind.PERMISSION
        code == HTTP_PRECONDITION_FAILED -> SyncIssueKind.CONFLICT
        code in 500..599 || code == HTTP_REQUEST_TIMEOUT || code == HTTP_TOO_MANY_REQUESTS -> SyncIssueKind.SERVER
        else -> SyncIssueKind.PROTOCOL
    }

    private fun nextBackoffMs(attemptCount: Int): Long {
        val shift = attemptCount.coerceIn(0, 6)
        return (BASE_BACKOFF_MS shl shift).coerceAtMost(MAX_BACKOFF_MS)
    }

    companion object {
        const val VCARD_CONTENT_TYPE = "text/vcard; charset=utf-8"
        private const val DEFAULT_MULTIGET_MAX_ITEMS = 60
        private const val DEFAULT_MULTIGET_MAX_BYTES = 512 * 1024
        private const val BASE_BACKOFF_MS = 15_000L
        private const val MAX_BACKOFF_MS = 30 * 60_000L
        private const val SOURCE_ALREADY_GONE = "__SOURCE_GONE__"

        private const val HTTP_ACCEPTED = 202
        private const val HTTP_UNAUTHORIZED = 401
        private const val HTTP_FORBIDDEN = 403
        private const val HTTP_NOT_FOUND = 404
        private const val HTTP_METHOD_NOT_ALLOWED = 405
        private const val HTTP_PROXY_AUTH_REQUIRED = 407
        private const val HTTP_REQUEST_TIMEOUT = 408
        private const val HTTP_CONFLICT = 409
        private const val HTTP_GONE = 410
        private const val HTTP_PRECONDITION_FAILED = 412
        private const val HTTP_TOO_MANY_REQUESTS = 429
        private const val HTTP_NOT_IMPLEMENTED = 501

        private val INVALID_SYNC_TOKEN_CODES = setOf(HTTP_FORBIDDEN, HTTP_CONFLICT, HTTP_PRECONDITION_FAILED)

        private const val COLLECTION_META_PROPFIND =
            """<?xml version="1.0" encoding="utf-8"?><d:propfind xmlns:d="DAV:" xmlns:cs="http://calendarserver.org/ns/"><d:prop><cs:getctag/><d:sync-token/></d:prop></d:propfind>"""
    }
}

private fun ParsedVcard.toContactFields(): ContactFields {
    val structuredJson = structuredName?.let {
        buildJsonObject {
            put("family", it.family)
            put("given", it.given)
            put("additional", it.additional)
            put("prefix", it.prefix)
            put("suffix", it.suffix)
        }.toString()
    }
    val phonesJson = phones.takeIf { it.isNotEmpty() }?.let { list ->
        Json.encodeToString(
            list.map {
                buildJsonObject {
                    put("value", it.value)
                    put("types", it.types.joinToString(","))
                    it.label?.let { lbl -> put("label", lbl) }
                    put("pref", it.isPref)
                }
            },
        )
    }
    val emailsJson = emails.takeIf { it.isNotEmpty() }?.let { list ->
        Json.encodeToString(
            list.map {
                buildJsonObject {
                    put("value", it.value)
                    put("types", it.types.joinToString(","))
                    it.label?.let { lbl -> put("label", lbl) }
                    put("pref", it.isPref)
                }
            },
        )
    }
    return ContactFields(
        displayName = displayName,
        structuredName = structuredJson,
        phonesJson = phonesJson,
        emailsJson = emailsJson,
        org = org,
        title = title,
        bday = bday,
        note = note,
    )
}
