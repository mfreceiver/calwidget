package cn.vectory.calwidget.syncadapter

import android.content.ContentProviderOperation
import android.content.ContentResolver
import android.content.ContentUris
import android.content.ContentValues
import android.content.OperationApplicationException
import android.net.Uri
import android.os.RemoteException
import android.provider.ContactsContract
import android.provider.ContactsContract.CommonDataKinds.Email
import android.provider.ContactsContract.CommonDataKinds.Note
import android.provider.ContactsContract.CommonDataKinds.Organization
import android.provider.ContactsContract.CommonDataKinds.Phone
import android.provider.ContactsContract.CommonDataKinds.StructuredName
import android.provider.ContactsContract.CommonDataKinds.StructuredPostal
import android.provider.ContactsContract.Data
import android.provider.ContactsContract.RawContacts
import android.provider.ContactsContract.Settings
import cn.vectory.calwidget.core.caldav.HrefNormalizer
import cn.vectory.calwidget.core.domain.ContactMergeOutcome
import cn.vectory.calwidget.core.domain.ContactThreeWayMerger
import cn.vectory.calwidget.core.domain.SnapshotAddressItem
import cn.vectory.calwidget.core.domain.SnapshotLabeledItem
import cn.vectory.calwidget.core.domain.SystemContactSnapshot
import cn.vectory.calwidget.core.model.Account
import cn.vectory.calwidget.core.storage.AccountRepository
import cn.vectory.calwidget.core.storage.AddressBookRepository
import cn.vectory.calwidget.core.storage.ContactFields
import cn.vectory.calwidget.core.storage.ContactOutboxRecord
import cn.vectory.calwidget.core.storage.ContactOutboxRepository
import cn.vectory.calwidget.core.storage.ContactPendingSystemOpRecord
import cn.vectory.calwidget.core.storage.ContactPendingSystemOpRepository
import cn.vectory.calwidget.core.storage.ContactRecord
import cn.vectory.calwidget.core.storage.ContactRepository
import cn.vectory.calwidget.core.storage.PendingSystemOpKind
import cn.vectory.calwidget.core.storage.ResourceOpKind
import cn.vectory.calwidget.core.storage.ResourceSyncStatus
import cn.vectory.calwidget.core.storage.SqlDatabase
import cn.vectory.calwidget.core.storage.SystemContactLinkRecord
import cn.vectory.calwidget.core.storage.SystemContactLinkRepository
import cn.vectory.calwidget.core.storage.toContactFields
import cn.vectory.calwidget.core.vcard.VcardAddress
import cn.vectory.calwidget.core.vcard.VcardEditor
import cn.vectory.calwidget.core.vcard.VcardLabeledValue
import cn.vectory.calwidget.core.vcard.VcardStructuredName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.UUID

/** 系统端 `RawContacts` + `Data` 只读投影。 */
data class SystemRawContact(
    val rawContactId: Long,
    val sourceId: String?,
    val version: Int,
    val dirty: Boolean,
    val deleted: Boolean,
    val snapshot: SystemContactSnapshot,
)

/** 联系人冲突的人工消解选择：保留本地版本，或采用服务器 / 系统联系人版本。 */
enum class ContactConflictChoice { KEEP_LOCAL, KEEP_REMOTE }

/** 人工消解冲突结果。 */
sealed interface ContactConflictResolveResult {
    data object Resolved : ContactConflictResolveResult
    data class Failed(val reason: String) : ContactConflictResolveResult
}

/** 单次条件批写入结果。 */
sealed interface SystemBatchResult {
    data class Success(val rawContactId: Long, val newVersion: Int) : SystemBatchResult
    /** 断言失败（VERSION 不符、SOURCE_ID 已存在、行数 != 1）。 */
    data class AssertionFailed(val reason: String) : SystemBatchResult
    /** Provider 通信异常（结果未知，保留 pending 待下轮恢复核实）。 */
    data class UnknownFailure(val reason: String) : SystemBatchResult
}

/** 抽象系统通讯录存储（生产走 [AndroidContactsProviderStore]，单测走内存假实现）。 */
interface SystemContactsStore {
    fun listRawContacts(accountType: String, accountName: String): List<SystemRawContact>

    /**
     * 确保账户在系统通讯录 `Settings` 中标记 `UNGROUPED_VISIBLE = 1`。
     *
     * 同步适配器账户下的 RawContacts 不会自动加入任何可见分组；若不写入该设置，镜像联系人
     * 在系统联系人应用中 `IN_VISIBLE_GROUP = 0` 而完全不可见，用户将无法在系统端编辑。
     * 默认实现不做任何事（测试替身），返回是否已确认可见。
     */
    fun ensureUngroupedVisible(accountType: String, accountName: String): Boolean = true
    fun getRawContactById(accountType: String, accountName: String, rawContactId: Long): SystemRawContact?
    fun getRawContactBySourceId(accountType: String, accountName: String, sourceId: String): SystemRawContact?

    /** 原子条件清除 DIRTY 并写入 SOURCE_ID（断言 account/id/旧 sourceId/version 精确匹配且行数 == 1）。 */
    fun ackDirtyWithVersionAssert(
        accountType: String,
        accountName: String,
        rawContactId: Long,
        expectedSourceId: String?,
        sourceId: String,
        expectedVersion: Int,
    ): SystemBatchResult

    /** 原子条件清除墓碑（断言 account/id/sourceId/version 精确匹配且行数 == 1）。 */
    fun ackDeleteWithVersionAssert(
        accountType: String,
        accountName: String,
        rawContactId: Long,
        sourceId: String,
        expectedVersion: Int,
    ): SystemBatchResult

    /** 原子条件创建系统行（断言账户范围内 `SOURCE_ID` 不存在！）。 */
    fun mirrorCreateIfSourceIdAbsent(
        accountType: String,
        accountName: String,
        sourceId: String,
        snapshot: SystemContactSnapshot,
    ): SystemBatchResult

    /** 原子条件更新系统行 `Data`（断言 account/id/sourceId/version 精确匹配且行数 == 1）。 */
    fun mirrorUpdateWithVersionAssert(
        accountType: String,
        accountName: String,
        rawContactId: Long,
        sourceId: String,
        expectedVersion: Int,
        snapshot: SystemContactSnapshot,
    ): SystemBatchResult

    /**
     * 人工消解冲突时强制覆盖系统行：先以调用方观测到的 [expectedVersion] 断言镜像，成功后以新版本清除 `DIRTY`。
     *
     * 与常规 [mirrorUpdateWithVersionAssert] 的区别：常规镜像只对「未被系统端编辑」的行推进，而消解时用户已明确
     * 选择以 SQLite / 服务器版本为准，系统端未摄入的编辑应被丢弃。两步之间若系统端再次编辑，第二步断言失败
     * 仅表示 `DIRTY` 残留，下轮 intake 会把该编辑重新摄入（视为用户的新改动，不会丢失）。
     */
    fun forceMirrorOverwrite(
        accountType: String,
        accountName: String,
        rawContactId: Long,
        sourceId: String,
        expectedVersion: Int,
        snapshot: SystemContactSnapshot,
    ): SystemBatchResult {
        val mirrored = mirrorUpdateWithVersionAssert(accountType, accountName, rawContactId, sourceId, expectedVersion, snapshot)
        if (mirrored !is SystemBatchResult.Success) return mirrored
        return when (val acked = ackDirtyWithVersionAssert(accountType, accountName, rawContactId, sourceId, sourceId, mirrored.newVersion)) {
            is SystemBatchResult.Success -> acked
            else -> mirrored
        }
    }

    /** 原子条件删除系统行（断言 account/id/sourceId/version 精确匹配且行数 == 1）。 */
    fun mirrorDeleteWithVersionAssert(
        accountType: String,
        accountName: String,
        rawContactId: Long,
        sourceId: String,
        expectedVersion: Int,
    ): SystemBatchResult
}

/** 四阶段通讯录系统桥接统计结果。 */
data class SystemBridgeReport(
    val recoveredPending: Int = 0,
    val intakedCreated: Int = 0,
    val intakedUpdated: Int = 0,
    val intakedDeleted: Int = 0,
    val adoptedOrphans: Int = 0,
    val mirroredCreated: Int = 0,
    val mirroredUpdated: Int = 0,
    val mirroredDeleted: Int = 0,
    val conflicts: Int = 0,
    val deferredPushIds: Set<String> = emptySet(),
    val errors: List<String> = emptyList(),
)

/**
 * 通讯录 `ContactsContract` 四阶段排他桥接协调器（docs/DESIGN.md §13.6）。
 *
 * 严格遵循跨库确认纪律：
 * - 先恢复挂起的 `contact_pending_system_ops`；
 * - 绝不提前覆盖 `system_contact_links.last_aligned_*`，只在条件 `applyBatch` 断言成功后才调用 `promoteAndClear`；
 * - 存在未结算 `ACK_DIRTY`/`ACK_DELETE` pending 的联系人会加入 `deferredPushIds`，阻断过期 Outbox 推送；
 * - `MIRROR_CREATE` 断言账户范围内 `SOURCE_ID` 不存在；墓碑结算（`ACK_DELETE`/`MIRROR_DELETE`）绝不晋升空基线；
 * - 账户被移除/权限撤销/开关关闭绝不生成远端 `DELETE`；重绑递增 `accounts.account_generation`。
 */
class SystemContactsBridge(
    private val db: SqlDatabase,
    private val store: SystemContactsStore,
    private val accounts: AccountRepository,
    private val addressBooks: AddressBookRepository,
    private val contacts: ContactRepository,
    private val outbox: ContactOutboxRepository,
    private val links: SystemContactLinkRepository,
    private val pendingOps: ContactPendingSystemOpRepository,
    private val clock: () -> Long = System::currentTimeMillis,
    private val ids: () -> String = { UUID.randomUUID().toString() },
) {
    /** 阶段 0 + 1：恢复挂起操作并摄入系统端 `DIRTY`/`DELETED` 变更，返回需暂缓推送的联系人 ID 集合。 */
    fun recoverAndIntake(accountType: String, accountName: String): SystemBridgeReport {
        val account = accounts.get() ?: return SystemBridgeReport()
        val generation = account.accountGeneration
        val nowMs = clock()
        val isoRev = formatIsoUtcRev(nowMs)
        var recovered = 0
        var intakedCreated = 0
        var intakedUpdated = 0
        var intakedDeleted = 0
        var adopted = 0
        var conflicts = 0
        val errors = mutableListOf<String>()

        // 阶段 0：恢复上轮未决的 contact_pending_system_ops
        for (pending in pendingOps.listByGeneration(generation)) {
            when (recoverPending(accountType, accountName, pending)) {
                RecoverOutcome.PROMOTED -> recovered++
                RecoverOutcome.CLEARED_STALE -> Unit
                RecoverOutcome.KEEP_WAITING -> Unit
            }
        }

        // 阶段 1：摄入系统端变更（先识别同账户内重复 SOURCE_ID 防克隆串绑）
        val rawRows = store.listRawContacts(accountType, accountName)
        val duplicateSourceIds = rawRows
            .mapNotNull { it.sourceId?.takeIf(String::isNotBlank) }
            .groupingBy { it }
            .eachCount()
            .filterValues { it > 1 }
            .keys

        val defaultAb = addressBooks.list().firstOrNull { !it.isReadonly }
        // 孤儿镜像上的系统端编辑：SOURCE_ID 命中现存联系人 UID 时绝不能当作「系统新增」重复建档（会在服务器制造重复联系人）
        val contactsByUid = addressBooks.list()
            .flatMap { ab -> contacts.listByAddressBook(ab.id, includeDeleted = true) }
            .filter { !it.isDeleted && !it.uid.isNullOrBlank() }
            .associateBy { it.uid!! }
        for (row in rawRows) {
            if (!row.dirty && !row.deleted) continue
            if (!row.sourceId.isNullOrBlank() && row.sourceId in duplicateSourceIds) {
                conflicts++
                errors += "检测到重复 SOURCE_ID（${row.sourceId}），已隔离待核对"
                continue
            }

            val existingLink = links.getByRawContactId(generation, row.rawContactId)
                ?: row.sourceId?.let { links.getBySourceId(generation, it) }

            // 存在尚未结算的 pending 时，跳过本轮摄入（留给下一轮确认或丢弃）
            if (existingLink != null && pendingOps.get(existingLink.contactId) != null) continue

            if (row.deleted) {
                if (existingLink == null) continue
                val contact = contacts.get(existingLink.contactId) ?: continue
                when (contact.syncStatus) {
                    ResourceSyncStatus.CLEAN -> {
                        // P1-2：同一 SQLite 事务内原子提交本地墓碑与 ACK_DELETE pending，消除崩溃窗口
                        db.transaction {
                            val tombstone = contacts.markDeletedLocal(contact.id, source = cn.vectory.calwidget.core.storage.ContactWriteSource.SYSTEM)
                            val gen = tombstone?.let { outbox.get(contact.id)?.generation }
                            val pending = ContactPendingSystemOpRecord(
                                contactId = contact.id,
                                accountGeneration = generation,
                                opKind = PendingSystemOpKind.ACK_DELETE,
                                targetRawContactId = row.rawContactId,
                                targetSourceId = existingLink.systemSourceId,
                                expectedVersion = row.version,
                                localGeneration = gen,
                                inputSystemSnapshotJson = row.snapshot.toJson(),
                                candidateSystemSnapshotJson = null,
                                candidateVcardData = null,
                                candidateEtag = null,
                                createdAtMs = nowMs,
                                updatedAtMs = nowMs,
                            )
                            pendingOps.upsert(pending)
                        }
                        when (store.ackDeleteWithVersionAssert(accountType, accountName, row.rawContactId, existingLink.systemSourceId, row.version)) {
                            is SystemBatchResult.Success -> {
                                pendingOps.promoteAndClear(
                                    contactId = contact.id,
                                    expectedOpKind = PendingSystemOpKind.ACK_DELETE,
                                    accountGeneration = generation,
                                )
                                intakedDeleted++
                            }
                            is SystemBatchResult.AssertionFailed -> {
                                pendingOps.delete(contact.id)
                                conflicts++
                            }
                            is SystemBatchResult.UnknownFailure -> conflicts++
                        }
                    }
                    ResourceSyncStatus.DELETED_LOCAL -> {
                        val pending = ContactPendingSystemOpRecord(
                            contactId = contact.id,
                            accountGeneration = generation,
                            opKind = PendingSystemOpKind.ACK_DELETE,
                            targetRawContactId = row.rawContactId,
                            targetSourceId = existingLink.systemSourceId,
                            expectedVersion = row.version,
                            localGeneration = null,
                            inputSystemSnapshotJson = row.snapshot.toJson(),
                            candidateSystemSnapshotJson = null,
                            candidateVcardData = null,
                            candidateEtag = null,
                            createdAtMs = nowMs,
                            updatedAtMs = nowMs,
                        )
                        pendingOps.upsert(pending)
                        if (store.ackDeleteWithVersionAssert(accountType, accountName, row.rawContactId, existingLink.systemSourceId, row.version) is SystemBatchResult.Success) {
                            pendingOps.promoteAndClear(contact.id, PendingSystemOpKind.ACK_DELETE, generation)
                            intakedDeleted++
                        }
                    }
                    ResourceSyncStatus.NEW_LOCAL,
                    ResourceSyncStatus.MODIFIED_LOCAL,
                    ResourceSyncStatus.CONFLICT,
                    ResourceSyncStatus.ERROR,
                    -> {
                        // 绝不静默删掉本地修改或冲突
                        contacts.recordSystemConflict(contact.id, row.snapshot.toJson(), row.version)
                        conflicts++
                    }
                }
                continue
            }

            // 系统新增（尚无映射）
            if (existingLink == null) {
                val orphanContact = row.sourceId?.takeIf(String::isNotBlank)?.let { contactsByUid[it] }
                if (orphanContact != null) {
                    // 映射已丢失的孤儿镜像被系统端编辑：缺少三方合并基线，绝不猜测合并
                    val localSnap = ContactThreeWayMerger.snapshotFromVcard(orphanContact.vcardData)
                    if (
                        localSnap != null &&
                        localSnap == row.snapshot &&
                        !orphanContact.isQuarantined &&
                        orphanContact.syncStatus == ResourceSyncStatus.CLEAN
                    ) {
                        // 内容已一致（如用户已在本地采用系统版本）：确认脏标并以系统真实快照建立基线，避免反复冲突
                        pendingOps.upsert(
                            ContactPendingSystemOpRecord(
                                contactId = orphanContact.id,
                                accountGeneration = generation,
                                opKind = PendingSystemOpKind.ACK_DIRTY,
                                targetRawContactId = row.rawContactId,
                                targetSourceId = row.sourceId,
                                expectedVersion = row.version,
                                localGeneration = null,
                                inputSystemSnapshotJson = row.snapshot.toJson(),
                                candidateSystemSnapshotJson = row.snapshot.toJson(),
                                candidateVcardData = orphanContact.vcardData,
                                candidateEtag = orphanContact.etag,
                                createdAtMs = nowMs,
                                updatedAtMs = nowMs,
                            ),
                        )
                        when (val res = store.ackDirtyWithVersionAssert(accountType, accountName, row.rawContactId, row.sourceId, row.sourceId, row.version)) {
                            is SystemBatchResult.Success -> {
                                pendingOps.promoteAndClear(
                                    contactId = orphanContact.id,
                                    expectedOpKind = PendingSystemOpKind.ACK_DIRTY,
                                    accountGeneration = generation,
                                    confirmedRawContactId = res.rawContactId,
                                    confirmedSourceId = row.sourceId,
                                    newSystemVersion = res.newVersion,
                                )
                                adopted++
                            }
                            is SystemBatchResult.AssertionFailed -> pendingOps.delete(orphanContact.id)
                            is SystemBatchResult.UnknownFailure -> Unit
                        }
                        continue
                    }
                    contacts.recordSystemConflict(orphanContact.id, row.snapshot.toJson(), row.version)
                    conflicts++
                    errors += "系统端修改了映射已丢失的联系人（${row.sourceId}），已记录冲突待核对"
                    continue
                }
                if (defaultAb == null) {
                    errors += "无可用可写通讯录集合，跳过系统新增摄入"
                    continue
                }
                val newUid = ids()
                val newSourceId = row.sourceId?.takeIf(String::isNotBlank) ?: newUid
                val targetHref = HrefNormalizer.canonicalizeSegmentPath(account.serverUrl, defaultAb.remoteUrl, "$newUid.vcf")
                    ?: "${defaultAb.remoteUrl.trimEnd('/')}/$newUid.vcf"
                val vcard = buildVcardFromSnapshot(newUid, row.snapshot, isoRev)
                val inserted = db.transaction {
                    val created = contacts.insertLocal(
                        addressbookId = defaultAb.id,
                        uid = newUid,
                        targetHref = targetHref,
                        vcardData = vcard,
                        fields = row.snapshot.toContactFields(),
                        source = cn.vectory.calwidget.core.storage.ContactWriteSource.SYSTEM,
                    )
                    val gen = outbox.get(created.id)?.generation
                    pendingOps.upsert(
                        ContactPendingSystemOpRecord(
                            contactId = created.id,
                            accountGeneration = generation,
                            opKind = PendingSystemOpKind.ACK_DIRTY,
                            targetRawContactId = row.rawContactId,
                            targetSourceId = newSourceId,
                            expectedVersion = row.version,
                            localGeneration = gen,
                            inputSystemSnapshotJson = row.snapshot.toJson(),
                            candidateSystemSnapshotJson = row.snapshot.toJson(),
                            candidateVcardData = vcard,
                            candidateEtag = null,
                            createdAtMs = nowMs,
                            updatedAtMs = nowMs,
                        ),
                    )
                    created to gen
                }
                when (val res = store.ackDirtyWithVersionAssert(accountType, accountName, row.rawContactId, row.sourceId, newSourceId, row.version)) {
                    is SystemBatchResult.Success -> {
                        pendingOps.promoteAndClear(
                            contactId = inserted.first.id,
                            expectedOpKind = PendingSystemOpKind.ACK_DIRTY,
                            accountGeneration = generation,
                            confirmedRawContactId = res.rawContactId,
                            confirmedSourceId = newSourceId,
                            newSystemVersion = res.newVersion,
                        )
                        intakedCreated++
                    }
                    is SystemBatchResult.AssertionFailed -> {
                        // P1-3：断言明确失败 → 回滚尚未确认的 NEW_LOCAL 摄入并清除 pending，防重复建档或误推
                        inserted.second?.let { contacts.rollbackUnconfirmedSystemCreate(inserted.first.id, it) }
                        pendingOps.delete(inserted.first.id)
                        conflicts++
                    }
                    is SystemBatchResult.UnknownFailure -> conflicts++
                }
                continue
            }

            // 已映射系统行修改：执行三方属性级合并
            val contact = contacts.get(existingLink.contactId) ?: continue
            if (contact.isQuarantined) {
                conflicts++
                continue
            }
            if (contact.syncStatus == ResourceSyncStatus.CONFLICT || contact.syncStatus == ResourceSyncStatus.ERROR) {
                contacts.recordSystemConflict(contact.id, row.snapshot.toJson(), row.version)
                conflicts++
                continue
            }
            val baseSnapshot = SystemContactSnapshot.fromJson(existingLink.lastAlignedSystemSnapshotJson)
            if (baseSnapshot == null) {
                contacts.recordSystemConflict(contact.id, row.snapshot.toJson(), row.version)
                conflicts++
                continue
            }
            when (val outcome = ContactThreeWayMerger.merge(baseSnapshot, existingLink.lastAlignedVcardData, row.snapshot, contact.vcardData, isoRev)) {
                is ContactMergeOutcome.NoChange -> {
                    pendingOps.upsert(
                        ContactPendingSystemOpRecord(
                            contactId = contact.id,
                            accountGeneration = generation,
                            opKind = PendingSystemOpKind.ACK_DIRTY,
                            targetRawContactId = row.rawContactId,
                            targetSourceId = existingLink.systemSourceId,
                            expectedVersion = row.version,
                            localGeneration = null,
                            inputSystemSnapshotJson = row.snapshot.toJson(),
                            candidateSystemSnapshotJson = outcome.snapshot.toJson(),
                            candidateVcardData = outcome.vcard,
                            candidateEtag = contact.etag,
                            createdAtMs = nowMs,
                            updatedAtMs = nowMs,
                        ),
                    )
                    if (store.ackDirtyWithVersionAssert(accountType, accountName, row.rawContactId, row.sourceId, existingLink.systemSourceId, row.version) is SystemBatchResult.Success) {
                        val latestVer = store.getRawContactById(accountType, accountName, row.rawContactId)?.version ?: (row.version + 1)
                        pendingOps.promoteAndClear(
                            contactId = contact.id,
                            expectedOpKind = PendingSystemOpKind.ACK_DIRTY,
                            accountGeneration = generation,
                            confirmedRawContactId = row.rawContactId,
                            confirmedSourceId = existingLink.systemSourceId,
                            newSystemVersion = latestVer,
                        )
                    }
                }
                is ContactMergeOutcome.Merged -> {
                    // P1-4：ACK_DIRTY 仅清脏标并不修改 ContactsContract 内容，故 candidate_* 必须记录系统端真实快照（row.snapshot）
                    // 及其对应 vCard，绝不能提前晋升含远端新增字段 C 的合并快照，确保阶段 4 会把 C 镜像回系统！
                    val systemAlignedVcard = ContactThreeWayMerger.applySnapshotToVcard(
                        baseVcard = existingLink.lastAlignedVcardData,
                        targetSnapshot = row.snapshot,
                        isoUtcRev = isoRev,
                    )
                    // P1-2：同一 SQLite 事务内原子提交本地合并 + ACK_DIRTY pending（绝不提前覆盖 last_aligned_*）
                    // P1-3：仅当合并真正改动本地 vCard 时才调用 updateLocal 并持久化合并前信封；
                    // 若仅远端有新增（outcome.mergedVcard == contact.vcardData），只清系统脏标而不制造虚假本地 UPDATE Outbox！
                    val localMutated = outcome.mergedVcard != contact.vcardData
                    db.transaction {
                        val gen: Long?
                        val inputJson: String
                        val candidateEtag: String?
                        if (localMutated) {
                            val preMergeOutbox = outbox.get(contact.id)
                            val u = contacts.updateLocal(
                                id = contact.id,
                                vcardData = outcome.mergedVcard,
                                fields = outcome.mergedSnapshot.toContactFields(),
                                vcardVersion = contact.vcardVersion,
                                source = cn.vectory.calwidget.core.storage.ContactWriteSource.SYSTEM,
                            )
                            gen = outbox.get(contact.id)?.generation
                            inputJson = PreMergeContactEnvelope.capture(
                                systemSnapshot = row.snapshot,
                                preMergeContact = contact,
                                preMergeOutbox = preMergeOutbox,
                                postMergeVersion = u.version,
                            ).toJson()
                            candidateEtag = existingLink.lastAlignedEtag ?: u.etag
                        } else {
                            gen = null
                            inputJson = row.snapshot.toJson()
                            candidateEtag = existingLink.lastAlignedEtag ?: contact.etag
                        }
                        pendingOps.upsert(
                            ContactPendingSystemOpRecord(
                                contactId = contact.id,
                                accountGeneration = generation,
                                opKind = PendingSystemOpKind.ACK_DIRTY,
                                targetRawContactId = row.rawContactId,
                                targetSourceId = existingLink.systemSourceId,
                                expectedVersion = row.version,
                                localGeneration = gen,
                                inputSystemSnapshotJson = inputJson,
                                candidateSystemSnapshotJson = row.snapshot.toJson(),
                                candidateVcardData = systemAlignedVcard,
                                candidateEtag = candidateEtag,
                                createdAtMs = nowMs,
                                updatedAtMs = nowMs,
                            ),
                        )
                    }
                    when (val res = store.ackDirtyWithVersionAssert(accountType, accountName, row.rawContactId, row.sourceId, existingLink.systemSourceId, row.version)) {
                        is SystemBatchResult.Success -> {
                            pendingOps.promoteAndClear(
                                contactId = contact.id,
                                expectedOpKind = PendingSystemOpKind.ACK_DIRTY,
                                accountGeneration = generation,
                                confirmedRawContactId = res.rawContactId,
                                confirmedSourceId = existingLink.systemSourceId,
                                newSystemVersion = res.newVersion,
                            )
                            intakedUpdated++
                        }
                        is SystemBatchResult.AssertionFailed -> conflicts++
                        is SystemBatchResult.UnknownFailure -> conflicts++
                    }
                }
                is ContactMergeOutcome.Conflict -> {
                    contacts.recordSystemConflict(contact.id, row.snapshot.toJson(), row.version)
                    conflicts++
                }
            }
        }

        return SystemBridgeReport(
            recoveredPending = recovered,
            intakedCreated = intakedCreated,
            intakedUpdated = intakedUpdated,
            intakedDeleted = intakedDeleted,
            adoptedOrphans = adopted,
            conflicts = conflicts,
            deferredPushIds = pendingOps.listBlockingPushContactIds(),
            errors = errors,
        )
    }

    /** 人工消解冲突时的用户选择。 */


    /**
     * 人工消解联系人冲突（设置 → 同步 → 冲突中心与联系人详情入口；docs/REQUIREMENTS.md §9.3）。
     *
     * 冲突可能同时来自两个方向：服务器（`sync_status = CONFLICT`，本地与服务器各自修改）与
     * 系统通讯录（`system_conflict_snapshot_json`，系统端编辑与本地修改无法自动三方合并）。
     * - [ContactConflictChoice.KEEP_LOCAL]：本地 vCard 胜出——服务器侧按远端最新 ETag 重推（远端已删则重建），
     *   系统侧丢弃未摄入的系统编辑并以本地 vCard 强制覆盖系统行。
     * - [ContactConflictChoice.KEEP_REMOTE]：服务器 vCard 胜出——丢弃本地修改与待上传 Outbox，并以服务器版本覆盖系统行；
     *   若仅存在系统冲突（没有服务器冲突），则以系统联系人的编辑为准更新本地并入队上传。
     *
     * 必须在同步排他锁内调用（与 intake / mirror 串行）；入队的上传项随下一次同步发出。
     * [touchSystem] 为 `false` 时跳过系统侧覆盖（通讯录系统接管关闭或无权限）。
     */
    fun resolveConflict(
        accountType: String,
        accountName: String,
        contactId: String,
        choice: ContactConflictChoice,
        touchSystem: Boolean = true,
    ): ContactConflictResolveResult {
        val account = accounts.get() ?: return ContactConflictResolveResult.Failed("未配置同步账户")
        val before = contacts.get(contactId) ?: return ContactConflictResolveResult.Failed("联系人已不存在")
        if (before.isDeleted) return ContactConflictResolveResult.Failed("联系人已删除")
        if (pendingOps.get(contactId) != null) {
            return ContactConflictResolveResult.Failed("该联系人存在未确认的系统写入，请先完成一次同步")
        }
        val generation = account.accountGeneration
        val nowMs = clock()
        val isoRev = formatIsoUtcRev(nowMs)
        val serverConflict =
            before.syncStatus == ResourceSyncStatus.CONFLICT || before.syncStatus == ResourceSyncStatus.ERROR
        val remoteAdoptable = serverConflict && (before.conflictRemoteDeleted || !before.conflictRemoteVcard.isNullOrBlank())
        val systemConflict = before.systemConflictSnapshotJson?.let(SystemContactSnapshot::fromJson)
        val link = links.getByContactId(contactId)?.takeIf { it.accountGeneration == generation }

        // 1) SQLite 侧：确定消解后的本地真相
        val resolved: ContactRecord? = when {
            choice == ContactConflictChoice.KEEP_LOCAL && serverConflict -> contacts.resolveConflictKeepLocal(
                contactId,
                approvedRemoteContentFp = before.conflictRemoteVcard?.let(VcardEditor::contentFingerprint),
                source = cn.vectory.calwidget.core.storage.ContactWriteSource.CONFLICT,
            )
            choice == ContactConflictChoice.KEEP_REMOTE && remoteAdoptable -> {
                val remoteVcard = before.conflictRemoteVcard
                if (before.conflictRemoteDeleted || remoteVcard == null) {
                    contacts.resolveConflictKeepRemote(contactId, source = cn.vectory.calwidget.core.storage.ContactWriteSource.CONFLICT)
                } else {
                    contacts.resolveConflictKeepRemote(
                        id = contactId,
                        fields = VcardEditor.parse(remoteVcard).toContactFields(),
                        contentFp = VcardEditor.contentFingerprint(remoteVcard),
                        source = cn.vectory.calwidget.core.storage.ContactWriteSource.CONFLICT,
                    )
                }
            }
            // 仅系统冲突且采用系统联系人版本：基线 vCard + 系统编辑 作为本地修改入队上传
            choice == ContactConflictChoice.KEEP_REMOTE && systemConflict != null && link != null -> {
                val systemVcard = ContactThreeWayMerger.applySnapshotToVcard(link.lastAlignedVcardData, systemConflict, isoRev)
                contacts.updateLocal(
                    id = contactId,
                    vcardData = systemVcard,
                    fields = VcardEditor.parse(systemVcard).toContactFields(),
                    vcardVersion = before.vcardVersion,
                    expectedVersion = before.version,
                    source = cn.vectory.calwidget.core.storage.ContactWriteSource.CONFLICT,
                )
            }
            else -> before
        }

        if (resolved == null) {
            // 远端已删除且用户采用远端：本地行已物理删除，系统镜像行由下一轮 mirror 阶段清理
            return ContactConflictResolveResult.Resolved
        }
        if (resolved.systemConflictSnapshotJson != null) contacts.clearSystemConflict(contactId)

        // 2) 系统侧：丢弃未摄入的系统编辑，以消解后的本地真相强制覆盖系统行
        //（通讯录系统接管已关闭或权限被收回时 [touchSystem] 为 false：仅消解 SQLite 侧，系统行留待重新开启后处理）
        if (link != null && touchSystem) {
            val row = store.getRawContactById(accountType, accountName, link.systemRawContactId)
            when {
                row == null || row.deleted -> links.deleteByContactId(contactId) // 下轮镜像按 SOURCE_ID 重新认领/重建
                choice == ContactConflictChoice.KEEP_LOCAL || remoteAdoptable -> {
                    val snapshot = ContactThreeWayMerger.snapshotFromVcard(resolved.vcardData)
                    if (snapshot != null && (row.dirty || row.snapshot != snapshot || link.lastAlignedVcardData != resolved.vcardData)) {
                        pendingOps.upsert(
                            ContactPendingSystemOpRecord(
                                contactId = contactId,
                                accountGeneration = generation,
                                opKind = PendingSystemOpKind.MIRROR_UPDATE,
                                targetRawContactId = row.rawContactId,
                                targetSourceId = link.systemSourceId,
                                expectedVersion = row.version,
                                localGeneration = null,
                                inputSystemSnapshotJson = row.snapshot.toJson(),
                                candidateSystemSnapshotJson = snapshot.toJson(),
                                candidateVcardData = resolved.vcardData,
                                candidateEtag = resolved.etag,
                                createdAtMs = nowMs,
                                updatedAtMs = nowMs,
                            ),
                        )
                        when (
                            val res = store.forceMirrorOverwrite(
                                accountType,
                                accountName,
                                row.rawContactId,
                                link.systemSourceId,
                                row.version,
                                snapshot,
                            )
                        ) {
                            is SystemBatchResult.Success -> pendingOps.promoteAndClear(
                                contactId = contactId,
                                expectedOpKind = PendingSystemOpKind.MIRROR_UPDATE,
                                accountGeneration = generation,
                                confirmedRawContactId = res.rawContactId,
                                confirmedSourceId = link.systemSourceId,
                                newSystemVersion = res.newVersion,
                            )

                            is SystemBatchResult.AssertionFailed -> {
                                pendingOps.delete(contactId)
                                return ContactConflictResolveResult.Failed("系统联系人刚刚被修改，请刷新后重试")
                            }

                            is SystemBatchResult.UnknownFailure -> {
                                // 结果未知：保留 pending 交 recoverPending 核实后再推进
                                return ContactConflictResolveResult.Failed("系统通讯录写入结果未知，请完成一次同步后重试")
                            }
                        }
                    }
                }
                // 仅系统冲突且采用系统版本：系统行已是最新真相，下一轮 intake 以 NoChange 确认并清除脏标
            }
        }
        return ContactConflictResolveResult.Resolved
    }

    /** 阶段 4：将 SQLite 干净联系人镜像到 `ContactsContract`（跳过冲突、隔离及存在未决 pending 的实体）。 */
    fun mirrorToSystem(accountType: String, accountName: String): SystemBridgeReport {
        val account = accounts.get() ?: return SystemBridgeReport()
        // 镜像联系人必须在系统联系人应用中可见（否则系统接管开启后用户无处编辑）。
        store.ensureUngroupedVisible(accountType, accountName)
        val generation = account.accountGeneration
        val nowMs = clock()
        var created = 0
        var updated = 0
        var deleted = 0
        var adopted = 0
        var conflicts = 0
        val existingLinks = links.listByGeneration(generation).associateBy { it.contactId }
        val activeContactIds = mutableSetOf<String>()
        // 本地全部联系人的 SOURCE_ID 键（含墓碑与隔离行）：陈旧镜像清理绝不能误删本地仍存在的联系人
        val knownSourceIds = mutableSetOf<String>()
        // 孤儿镜像识别：系统行仍在但本地映射已丢失（如应用数据被清除而账户行残留），按 SOURCE_ID 分组用于认领与克隆判别
        val rowsBySourceId = store
            .listRawContacts(accountType, accountName)
            .filter { !it.sourceId.isNullOrBlank() }
            .groupBy { it.sourceId!! }

        for (ab in addressBooks.list()) {
            for (contact in contacts.listByAddressBook(ab.id, includeDeleted = true)) {
                knownSourceIds += contact.uid?.takeIf(String::isNotBlank) ?: contact.id
                if (contact.isDeleted) continue
                activeContactIds += contact.id
                if (contact.isQuarantined) continue
                if (contact.syncStatus == ResourceSyncStatus.CONFLICT || contact.syncStatus == ResourceSyncStatus.ERROR) continue
                if (pendingOps.get(contact.id) != null) continue
                if (contact.syncStatus != ResourceSyncStatus.CLEAN) continue

                val snapshot = ContactThreeWayMerger.snapshotFromVcard(contact.vcardData) ?: continue
                val link = existingLinks[contact.id]
                if (link == null) {
                    val sourceId = contact.uid?.takeIf(String::isNotBlank) ?: contact.id
                    val orphans = rowsBySourceId[sourceId].orEmpty()
                    val orphan = orphans.singleOrNull()
                    if (orphans.isNotEmpty()) {
                        if (orphan == null || orphan.dirty || orphan.deleted) {
                            // 脏行承载系统端未同步编辑、已删除行或重复 SOURCE_ID：没有安全基线，既不认领也不盲目 MIRROR_CREATE（断言必然失败）
                            conflicts++
                            continue
                        }
                        // 孤儿镜像认领：同账户内唯一的同 SOURCE_ID 干净行只能是本应用此前写入的镜像。
                        // 若仍走 MIRROR_CREATE，断言必然失败且联系人永久失去映射（系统端后续编辑会被当作新增重复建档）。
                        if (orphan.snapshot == snapshot) {
                            // 内容一致：无需任何系统写入，以当前系统版本与本地 vCard 直接建立基线
                            links.upsert(
                                SystemContactLinkRecord(
                                    contactId = contact.id,
                                    accountGeneration = generation,
                                    systemRawContactId = orphan.rawContactId,
                                    systemSourceId = sourceId,
                                    lastSystemVersion = orphan.version,
                                    lastAlignedSystemSnapshotJson = snapshot.toJson(),
                                    lastAlignedVcardData = contact.vcardData,
                                    lastAlignedEtag = contact.etag,
                                    syncedAtMs = nowMs,
                                ),
                            )
                            adopted++
                        } else {
                            // 系统镜像落后于服务器：以版本断言的 MIRROR_UPDATE 对齐到本地（服务器真相），确认后再晋升基线
                            pendingOps.upsert(
                                ContactPendingSystemOpRecord(
                                    contactId = contact.id,
                                    accountGeneration = generation,
                                    opKind = PendingSystemOpKind.MIRROR_UPDATE,
                                    targetRawContactId = orphan.rawContactId,
                                    targetSourceId = sourceId,
                                    expectedVersion = orphan.version,
                                    localGeneration = null,
                                    inputSystemSnapshotJson = orphan.snapshot.toJson(),
                                    candidateSystemSnapshotJson = snapshot.toJson(),
                                    candidateVcardData = contact.vcardData,
                                    candidateEtag = contact.etag,
                                    createdAtMs = nowMs,
                                    updatedAtMs = nowMs,
                                ),
                            )
                            when (val res = store.mirrorUpdateWithVersionAssert(accountType, accountName, orphan.rawContactId, sourceId, orphan.version, snapshot)) {
                                is SystemBatchResult.Success -> {
                                    pendingOps.promoteAndClear(
                                        contactId = contact.id,
                                        expectedOpKind = PendingSystemOpKind.MIRROR_UPDATE,
                                        accountGeneration = generation,
                                        confirmedRawContactId = res.rawContactId,
                                        confirmedSourceId = sourceId,
                                        newSystemVersion = res.newVersion,
                                    )
                                    updated++
                                }
                                is SystemBatchResult.AssertionFailed -> {
                                    // 版本断言失败立即清除 pending，保留下轮重新认领的机会
                                    pendingOps.delete(contact.id)
                                    conflicts++
                                }
                                is SystemBatchResult.UnknownFailure -> conflicts++
                            }
                        }
                        continue
                    }
                    pendingOps.upsert(
                        ContactPendingSystemOpRecord(
                            contactId = contact.id,
                            accountGeneration = generation,
                            opKind = PendingSystemOpKind.MIRROR_CREATE,
                            targetRawContactId = null,
                            targetSourceId = sourceId,
                            expectedVersion = null,
                            localGeneration = null,
                            inputSystemSnapshotJson = null,
                            candidateSystemSnapshotJson = snapshot.toJson(),
                            candidateVcardData = contact.vcardData,
                            candidateEtag = contact.etag,
                            createdAtMs = nowMs,
                            updatedAtMs = nowMs,
                        ),
                    )
                    when (val res = store.mirrorCreateIfSourceIdAbsent(accountType, accountName, sourceId, snapshot)) {
                        is SystemBatchResult.Success -> {
                            pendingOps.promoteAndClear(
                                contactId = contact.id,
                                expectedOpKind = PendingSystemOpKind.MIRROR_CREATE,
                                accountGeneration = generation,
                                confirmedRawContactId = res.rawContactId,
                                confirmedSourceId = sourceId,
                                newSystemVersion = res.newVersion,
                            )
                            created++
                        }
                        is SystemBatchResult.AssertionFailed -> {
                            // P1-5：MIRROR_CREATE 断言失败（同 SOURCE_ID 已存在）立即清除 pending，防下轮误认克隆行
                            pendingOps.delete(contact.id)
                            conflicts++
                        }
                        is SystemBatchResult.UnknownFailure -> conflicts++
                    }
                } else if (link.lastAlignedVcardData != contact.vcardData) {
                    val expectedVer = link.lastSystemVersion
                        ?: store.getRawContactById(accountType, accountName, link.systemRawContactId)?.version
                        ?: continue
                    pendingOps.upsert(
                        ContactPendingSystemOpRecord(
                            contactId = contact.id,
                            accountGeneration = generation,
                            opKind = PendingSystemOpKind.MIRROR_UPDATE,
                            targetRawContactId = link.systemRawContactId,
                            targetSourceId = link.systemSourceId,
                            expectedVersion = expectedVer,
                            localGeneration = null,
                            inputSystemSnapshotJson = link.lastAlignedSystemSnapshotJson,
                            candidateSystemSnapshotJson = snapshot.toJson(),
                            candidateVcardData = contact.vcardData,
                            candidateEtag = contact.etag,
                            createdAtMs = nowMs,
                            updatedAtMs = nowMs,
                        ),
                    )
                    when (val res = store.mirrorUpdateWithVersionAssert(accountType, accountName, link.systemRawContactId, link.systemSourceId, expectedVer, snapshot)) {
                        is SystemBatchResult.Success -> {
                            pendingOps.promoteAndClear(
                                contactId = contact.id,
                                expectedOpKind = PendingSystemOpKind.MIRROR_UPDATE,
                                accountGeneration = generation,
                                confirmedRawContactId = res.rawContactId,
                                confirmedSourceId = link.systemSourceId,
                                newSystemVersion = res.newVersion,
                            )
                            updated++
                        }
                        is SystemBatchResult.AssertionFailed -> {
                            // MIRROR_UPDATE 断言失败（VERSION 已变）立即清除 pending，保留旧基线待下轮重合并
                            pendingOps.delete(contact.id)
                            conflicts++
                        }
                        is SystemBatchResult.UnknownFailure -> conflicts++
                    }
                }
            }
        }

        // 清理远端已删除但系统端仍存在的旧映射行（绝不对未确认/冲突联系人删系统行）
        for ((contactId, link) in existingLinks) {
            if (contactId in activeContactIds) continue
            if (pendingOps.get(contactId) != null) continue
            val row = store.getRawContactById(accountType, accountName, link.systemRawContactId)
            if (row == null) {
                links.deleteByContactId(contactId)
                deleted++
                continue
            }
            if (row.dirty) {
                conflicts++
                continue
            }
            pendingOps.upsert(
                ContactPendingSystemOpRecord(
                    contactId = contactId,
                    accountGeneration = generation,
                    opKind = PendingSystemOpKind.MIRROR_DELETE,
                    targetRawContactId = link.systemRawContactId,
                    targetSourceId = link.systemSourceId,
                    expectedVersion = row.version,
                    localGeneration = null,
                    inputSystemSnapshotJson = link.lastAlignedSystemSnapshotJson,
                    candidateSystemSnapshotJson = null,
                    candidateVcardData = null,
                    candidateEtag = null,
                    createdAtMs = nowMs,
                    updatedAtMs = nowMs,
                ),
            )
            when (store.mirrorDeleteWithVersionAssert(accountType, accountName, link.systemRawContactId, link.systemSourceId, row.version)) {
                is SystemBatchResult.Success -> {
                    pendingOps.promoteAndClear(contactId, PendingSystemOpKind.MIRROR_DELETE, generation)
                    deleted++
                }
                is SystemBatchResult.AssertionFailed,
                is SystemBatchResult.UnknownFailure,
                -> conflicts++
            }
        }

        // 清理无映射的陈旧镜像：接管关闭期间服务器联系人被删除后本地行与映射一并消失，重新开启接管时系统行仍在且
        // 没有任何映射可供上面的清理循环识别。仅当本地已有通讯录（发现与拉取已落地）时，才删除本应用写入
        // （有 SOURCE_ID）、干净、未删除、且 SOURCE_ID 在本地（含墓碑）完全不存在的行；脏行承载系统端未同步编辑，留给用户处理
        if (addressBooks.list().isNotEmpty()) {
            val linkedRawIds = existingLinks.values.map { it.systemRawContactId }.toSet()
            for (row in store.listRawContacts(accountType, accountName)) {
                val sourceId = row.sourceId?.takeIf(String::isNotBlank) ?: continue
                if (row.rawContactId in linkedRawIds || sourceId in knownSourceIds) continue
                if (row.dirty || row.deleted) continue
                when (store.mirrorDeleteWithVersionAssert(accountType, accountName, row.rawContactId, sourceId, row.version)) {
                    is SystemBatchResult.Success -> deleted++
                    is SystemBatchResult.AssertionFailed,
                    is SystemBatchResult.UnknownFailure,
                    -> conflicts++
                }
            }
        }

        return SystemBridgeReport(
            adoptedOrphans = adopted,
            mirroredCreated = created,
            mirroredUpdated = updated,
            mirroredDeleted = deleted,
            conflicts = conflicts,
        )
    }

    /** 账户被移除或重绑时递增账户代次并清理旧代次本地映射（绝不生成远端 DELETE！）。 */
    fun handleAccountRebound(): Int {
        val newGen = accounts.incrementAccountGeneration()
        pendingOps.deleteStaleGenerations(newGen)
        links.deleteStaleGenerations(newGen)
        return newGen
    }

    private enum class RecoverOutcome { PROMOTED, CLEARED_STALE, KEEP_WAITING }

    private fun recoverPending(accountType: String, accountName: String, pending: ContactPendingSystemOpRecord): RecoverOutcome {
        val row = pending.targetRawContactId?.let { store.getRawContactById(accountType, accountName, it) }
            ?: pending.targetSourceId?.let { store.getRawContactBySourceId(accountType, accountName, it) }
        return when (pending.opKind) {
            PendingSystemOpKind.ACK_DIRTY -> {
                val cand = pending.candidateSystemSnapshotJson?.let(SystemContactSnapshot::fromJson)
                when {
                    row != null && !row.dirty && cand != null && row.snapshot == cand -> {
                        pendingOps.promoteAndClear(
                            contactId = pending.contactId,
                            expectedOpKind = PendingSystemOpKind.ACK_DIRTY,
                            accountGeneration = pending.accountGeneration,
                            confirmedRawContactId = row.rawContactId,
                            confirmedSourceId = pending.targetSourceId ?: row.sourceId,
                            newSystemVersion = row.version,
                        )
                        RecoverOutcome.PROMOTED
                    }
                    row == null || (pending.expectedVersion != null && row.version != pending.expectedVersion) -> {
                        // P1-3：恢复发现系统版本已变化 → 先按冻结 localGeneration 回滚未获确认的合并/新建，防止用户撤销后误推旧 Outbox！
                        rollbackStaleAckDirty(pending)
                        pendingOps.delete(pending.contactId)
                        RecoverOutcome.CLEARED_STALE
                    }
                    else -> RecoverOutcome.KEEP_WAITING
                }
            }
            PendingSystemOpKind.ACK_DELETE,
            PendingSystemOpKind.MIRROR_DELETE,
            -> {
                when {
                    row == null -> {
                        pendingOps.promoteAndClear(pending.contactId, pending.opKind, pending.accountGeneration)
                        RecoverOutcome.PROMOTED
                    }
                    pending.expectedVersion != null && row.version != pending.expectedVersion -> {
                        pendingOps.delete(pending.contactId)
                        RecoverOutcome.CLEARED_STALE
                    }
                    else -> RecoverOutcome.KEEP_WAITING
                }
            }
            PendingSystemOpKind.MIRROR_CREATE -> {
                val cand = pending.candidateSystemSnapshotJson?.let(SystemContactSnapshot::fromJson)
                val sameSourceCount = pending.targetSourceId?.let { sid ->
                    store.listRawContacts(accountType, accountName).count { it.sourceId == sid }
                } ?: 0
                when {
                    // P1-5：恢复 MIRROR_CREATE 必须同时满足：唯一 SOURCE_ID、未脏、快照严格匹配候选快照（防误认克隆行）
                    row != null && row.sourceId == pending.targetSourceId && sameSourceCount == 1 && !row.dirty && cand != null && row.snapshot == cand -> {
                        pendingOps.promoteAndClear(
                            contactId = pending.contactId,
                            expectedOpKind = PendingSystemOpKind.MIRROR_CREATE,
                            accountGeneration = pending.accountGeneration,
                            confirmedRawContactId = row.rawContactId,
                            confirmedSourceId = row.sourceId,
                            newSystemVersion = row.version,
                        )
                        RecoverOutcome.PROMOTED
                    }
                    row == null || sameSourceCount > 1 || (cand != null && row.snapshot != cand) -> {
                        pendingOps.delete(pending.contactId)
                        RecoverOutcome.CLEARED_STALE
                    }
                    else -> RecoverOutcome.KEEP_WAITING
                }
            }
            PendingSystemOpKind.MIRROR_UPDATE -> {
                val cand = pending.candidateSystemSnapshotJson?.let(SystemContactSnapshot::fromJson)
                when {
                    row != null && !row.dirty && cand != null && row.snapshot == cand -> {
                        pendingOps.promoteAndClear(
                            contactId = pending.contactId,
                            expectedOpKind = PendingSystemOpKind.MIRROR_UPDATE,
                            accountGeneration = pending.accountGeneration,
                            confirmedRawContactId = row.rawContactId,
                            confirmedSourceId = pending.targetSourceId ?: row.sourceId,
                            newSystemVersion = row.version,
                        )
                        RecoverOutcome.PROMOTED
                    }
                    row == null || (pending.expectedVersion != null && row.version != pending.expectedVersion) -> {
                        pendingOps.delete(pending.contactId)
                        RecoverOutcome.CLEARED_STALE
                    }
                    else -> RecoverOutcome.KEEP_WAITING
                }
            }
        }
    }

    private fun rollbackStaleAckDirty(pending: ContactPendingSystemOpRecord) {
        val gen = pending.localGeneration ?: return
        val existingLink = links.getByContactId(pending.contactId)
        if (existingLink == null) {
            contacts.rollbackUnconfirmedSystemCreate(pending.contactId, gen)
            return
        }
        val envelope = pending.inputSystemSnapshotJson?.let(PreMergeContactEnvelope::fromJson)
        if (envelope != null) {
            contacts.rollbackUnconfirmedSystemEdit(
                id = pending.contactId,
                expectedGeneration = gen,
                restoredVcard = envelope.preMergeVcard,
                restoredFields = envelope.preMergeFields.toContactFields(),
                restoredEtag = envelope.preMergeEtag,
                restoredStatus = ResourceSyncStatus.fromStorageKey(envelope.preMergeStatus),
                restoredOutbox = envelope.preMergeOutbox?.toOutboxRecord(pending.contactId, gen),
                expectedVersion = envelope.postMergeVersion,
                restoredVcardVersion = envelope.preMergeVcardVersion,
            )
            return
        }
        // 兼容旧格式 raw JSON：仅在缺乏信封时保守回退到已确认基线
        val baseSnap = SystemContactSnapshot.fromJson(existingLink.lastAlignedSystemSnapshotJson) ?: return
        contacts.rollbackUnconfirmedSystemEdit(
            id = pending.contactId,
            expectedGeneration = gen,
            restoredVcard = existingLink.lastAlignedVcardData,
            restoredFields = baseSnap.toContactFields(),
            restoredEtag = existingLink.lastAlignedEtag,
        )
    }

    private fun buildVcardFromSnapshot(uid: String, s: SystemContactSnapshot, isoRev: String): String {
        val structured = if (listOf(s.familyName, s.givenName, s.additionalName, s.prefix, s.suffix).any { !it.isNullOrBlank() }) {
            VcardStructuredName(
                family = s.familyName.orEmpty(),
                given = s.givenName.orEmpty(),
                additional = s.additionalName.orEmpty(),
                prefix = s.prefix.orEmpty(),
                suffix = s.suffix.orEmpty(),
            )
        } else null
        return VcardEditor.create(
            uid = uid,
            displayName = s.displayName,
            structuredName = structured,
            phones = s.phones.mapIndexed { idx, p -> VcardLabeledValue(idx, p.group, p.label, p.types, p.isPref, p.value) },
            emails = s.emails.mapIndexed { idx, e -> VcardLabeledValue(idx, e.group, e.label, e.types, e.isPref, e.value) },
            org = s.org,
            title = s.title,
            nickname = s.nickname,
            bday = s.bday,
            addresses = s.addresses.mapIndexed { idx, a ->
                VcardAddress(idx, a.group, a.label, a.types, a.poBox, a.extended, a.street, a.locality, a.region, a.postalCode, a.country)
            },
            note = s.note,
            rev = isoRev,
        )
    }

    private fun SystemContactSnapshot.toContactFields(): ContactFields = ContactFields(
        displayName = displayName,
        structuredName = listOfNotNull(familyName, givenName).joinToString(" ").ifBlank { null },
        org = org,
        title = title,
        bday = bday,
        note = note,
    )

    companion object {
        private val ISO_REV_FMT: DateTimeFormatter =
            DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC)

        fun formatIsoUtcRev(epochMs: Long): String = ISO_REV_FMT.format(Instant.ofEpochMilli(epochMs))
    }
}

@Serializable
private data class PreMergeFieldsSnapshot(
    val displayName: String = "",
    val structuredName: String? = null,
    val phonesJson: String? = null,
    val emailsJson: String? = null,
    val org: String? = null,
    val title: String? = null,
    val bday: String? = null,
    val note: String? = null,
) {
    fun toContactFields(): ContactFields = ContactFields(
        displayName = displayName,
        structuredName = structuredName,
        phonesJson = phonesJson,
        emailsJson = emailsJson,
        org = org,
        title = title,
        bday = bday,
        note = note,
    )
}

@Serializable
private data class PreMergeOutboxSnapshot(
    val opKind: String,
    val targetAddressbookId: String,
    val targetHref: String? = null,
    val oldAddressbookId: String? = null,
    val oldRemoteHref: String? = null,
    val oldEtag: String? = null,
    val confirmedTargetHref: String? = null,
    val confirmedTargetVcard: String? = null,
    val confirmedTargetEtag: String? = null,
    val sourceDeleted: Boolean = false,
    val sourceDeleteEtag: String? = null,
    val attemptCount: Int = 0,
    val lastError: String? = null,
    val nextAttemptAtMs: Long? = null,
    val createdAtMs: Long = 0L,
) {
    fun toOutboxRecord(contactId: String, generation: Long): ContactOutboxRecord = ContactOutboxRecord(
        id = 0L,
        contactId = contactId,
        generation = generation,
        opKind = ResourceOpKind.fromStorageKey(opKind),
        targetAddressbookId = targetAddressbookId,
        targetHref = targetHref,
        oldAddressbookId = oldAddressbookId,
        oldRemoteHref = oldRemoteHref,
        oldEtag = oldEtag,
        confirmedTargetHref = confirmedTargetHref,
        confirmedTargetVcard = confirmedTargetVcard,
        confirmedTargetEtag = confirmedTargetEtag,
        sourceDeleted = sourceDeleted,
        sourceDeleteEtag = sourceDeleteEtag,
        attemptCount = attemptCount,
        lastError = lastError,
        nextAttemptAtMs = nextAttemptAtMs,
        createdAtMs = createdAtMs,
    )

    companion object {
        fun from(record: ContactOutboxRecord): PreMergeOutboxSnapshot = PreMergeOutboxSnapshot(
            opKind = record.opKind.storageKey,
            targetAddressbookId = record.targetAddressbookId,
            targetHref = record.targetHref,
            oldAddressbookId = record.oldAddressbookId,
            oldRemoteHref = record.oldRemoteHref,
            oldEtag = record.oldEtag,
            confirmedTargetHref = record.confirmedTargetHref,
            confirmedTargetVcard = record.confirmedTargetVcard,
            confirmedTargetEtag = record.confirmedTargetEtag,
            sourceDeleted = record.sourceDeleted,
            sourceDeleteEtag = record.sourceDeleteEtag,
            attemptCount = record.attemptCount,
            lastError = record.lastError,
            nextAttemptAtMs = record.nextAttemptAtMs,
            createdAtMs = record.createdAtMs,
        )
    }
}

/** 存放在 `contact_pending_system_ops.input_system_snapshot_json` 中的无损合并前状态信封（免迁移扩展）。 */
@Serializable
private data class PreMergeContactEnvelope(
    val systemSnapshot: SystemContactSnapshot,
    val preMergeVcard: String,
    val preMergeVcardVersion: String = "3.0",
    val preMergeEtag: String? = null,
    val preMergeStatus: String,
    val preMergeFields: PreMergeFieldsSnapshot,
    val preMergeOutbox: PreMergeOutboxSnapshot? = null,
    val postMergeVersion: Int? = null,
) {
    fun toJson(): String = codec.encodeToString(this)

    companion object {
        private val codec = Json { ignoreUnknownKeys = true }

        fun capture(
            systemSnapshot: SystemContactSnapshot,
            preMergeContact: ContactRecord,
            preMergeOutbox: ContactOutboxRecord?,
            postMergeVersion: Int,
        ): PreMergeContactEnvelope = PreMergeContactEnvelope(
            systemSnapshot = systemSnapshot,
            preMergeVcard = preMergeContact.vcardData,
            preMergeVcardVersion = preMergeContact.vcardVersion,
            preMergeEtag = preMergeContact.etag,
            preMergeStatus = preMergeContact.syncStatus.storageKey,
            preMergeFields = PreMergeFieldsSnapshot(
                displayName = preMergeContact.displayName,
                structuredName = preMergeContact.structuredName,
                phonesJson = preMergeContact.phonesJson,
                emailsJson = preMergeContact.emailsJson,
                org = preMergeContact.org,
                title = preMergeContact.title,
                bday = preMergeContact.bday,
                note = preMergeContact.note,
            ),
            preMergeOutbox = preMergeOutbox?.let(PreMergeOutboxSnapshot::from),
            postMergeVersion = postMergeVersion,
        )

        fun fromJson(raw: String): PreMergeContactEnvelope? = try {
            codec.decodeFromString<PreMergeContactEnvelope>(raw)
        } catch (_: SerializationException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        }
    }
}

/** Android `ContactsContract` 生产实现：所有写操作均为带 `CALLER_IS_SYNCADAPTER=true` 的无 yield 条件 `applyBatch`。 */
class AndroidContactsProviderStore(
    private val resolver: ContentResolver,
) : SystemContactsStore {

    private fun syncAdapterUri(base: Uri, accountType: String, accountName: String): Uri =
        base.buildUpon()
            .appendQueryParameter(ContactsContract.CALLER_IS_SYNCADAPTER, "true")
            .appendQueryParameter(RawContacts.ACCOUNT_TYPE, accountType)
            .appendQueryParameter(RawContacts.ACCOUNT_NAME, accountName)
            .build()

    /**
     * 写入系统通讯录 `Settings.UNGROUPED_VISIBLE = 1`（幂等）。
     *
     * 仅能由账户自己的同步适配器写入；`Settings` 以 (account_name, account_type) 为键，不存在则插入，
     * 存在但未开启则更新。任何失败都不应中断同步（仅影响系统端可见性），返回 false 交由调用方忽略。
     */
    override fun ensureUngroupedVisible(accountType: String, accountName: String): Boolean {
        val settingsUri = syncAdapterUri(Settings.CONTENT_URI, accountType, accountName)
        val selection = "${Settings.ACCOUNT_NAME} = ? AND ${Settings.ACCOUNT_TYPE} = ?"
        val selectionArgs = arrayOf(accountName, accountType)
        return try {
            val visible = resolver.query(settingsUri, arrayOf(Settings.UNGROUPED_VISIBLE), selection, selectionArgs, null)?.use { c ->
                c.moveToFirst() && !c.isNull(0) && c.getInt(0) == 1
            } ?: false
            if (visible) return true
            val values = ContentValues().apply {
                put(Settings.UNGROUPED_VISIBLE, 1)
                put(Settings.SHOULD_SYNC, 1)
            }
            // Settings 以 (account_name, account_type) 为键且该 URI 不暴露 _id：先按账户条件更新，无行则插入。
            if (resolver.update(settingsUri, values, selection, selectionArgs) > 0) {
                true
            } else {
                values.put(Settings.ACCOUNT_NAME, accountName)
                values.put(Settings.ACCOUNT_TYPE, accountType)
                resolver.insert(settingsUri, values) != null
            }
        } catch (e: RemoteException) {
            false
        } catch (e: IllegalArgumentException) {
            false
        }
    }

    override fun listRawContacts(accountType: String, accountName: String): List<SystemRawContact> {
        val out = mutableListOf<SystemRawContact>()
        val uri = RawContacts.CONTENT_URI
        val projection = arrayOf(RawContacts._ID, RawContacts.SOURCE_ID, RawContacts.VERSION, RawContacts.DIRTY, RawContacts.DELETED)
        resolver.query(
            uri,
            projection,
            "${RawContacts.ACCOUNT_TYPE} = ? AND ${RawContacts.ACCOUNT_NAME} = ?",
            arrayOf(accountType, accountName),
            null,
        )?.use { cursor ->
            while (cursor.moveToNext()) {
                val id = cursor.getLong(0)
                val sourceId = cursor.getString(1)
                val version = cursor.getInt(2)
                val dirty = cursor.getInt(3) != 0
                val deleted = cursor.getInt(4) != 0
                out += SystemRawContact(id, sourceId, version, dirty, deleted, loadSnapshot(id))
            }
        }
        return out
    }

    override fun getRawContactById(accountType: String, accountName: String, rawContactId: Long): SystemRawContact? {
        val projection = arrayOf(RawContacts._ID, RawContacts.SOURCE_ID, RawContacts.VERSION, RawContacts.DIRTY, RawContacts.DELETED)
        return resolver.query(
            RawContacts.CONTENT_URI,
            projection,
            "${RawContacts._ID} = ? AND ${RawContacts.ACCOUNT_TYPE} = ? AND ${RawContacts.ACCOUNT_NAME} = ?",
            arrayOf(rawContactId.toString(), accountType, accountName),
            null,
        )?.use { cursor ->
            if (!cursor.moveToFirst()) null
            else SystemRawContact(
                rawContactId = cursor.getLong(0),
                sourceId = cursor.getString(1),
                version = cursor.getInt(2),
                dirty = cursor.getInt(3) != 0,
                deleted = cursor.getInt(4) != 0,
                snapshot = loadSnapshot(cursor.getLong(0)),
            )
        }
    }

    override fun getRawContactBySourceId(accountType: String, accountName: String, sourceId: String): SystemRawContact? {
        val projection = arrayOf(RawContacts._ID, RawContacts.SOURCE_ID, RawContacts.VERSION, RawContacts.DIRTY, RawContacts.DELETED)
        return resolver.query(
            RawContacts.CONTENT_URI,
            projection,
            "${RawContacts.SOURCE_ID} = ? AND ${RawContacts.ACCOUNT_TYPE} = ? AND ${RawContacts.ACCOUNT_NAME} = ?",
            arrayOf(sourceId, accountType, accountName),
            null,
        )?.use { cursor ->
            if (!cursor.moveToFirst()) null
            else SystemRawContact(
                rawContactId = cursor.getLong(0),
                sourceId = cursor.getString(1),
                version = cursor.getInt(2),
                dirty = cursor.getInt(3) != 0,
                deleted = cursor.getInt(4) != 0,
                snapshot = loadSnapshot(cursor.getLong(0)),
            )
        }
    }

    override fun ackDirtyWithVersionAssert(
        accountType: String,
        accountName: String,
        rawContactId: Long,
        expectedSourceId: String?,
        sourceId: String,
        expectedVersion: Int,
    ): SystemBatchResult {
        val rawUri = syncAdapterUri(RawContacts.CONTENT_URI, accountType, accountName)
        // P2：断言同时校验摄入时观测到的旧 SOURCE_ID（区分原值为 NULL 与已绑定值）
        val (sourcePred, sourceArgs) = if (expectedSourceId == null) {
            "${RawContacts.SOURCE_ID} IS NULL" to emptyArray()
        } else {
            "${RawContacts.SOURCE_ID} = ?" to arrayOf(expectedSourceId)
        }
        val ops = arrayListOf(
            ContentProviderOperation.newAssertQuery(rawUri)
                .withSelection(
                    "${RawContacts._ID} = ? AND ${RawContacts.ACCOUNT_TYPE} = ? AND ${RawContacts.ACCOUNT_NAME} = ? AND ${RawContacts.VERSION} = ? AND $sourcePred",
                    arrayOf(rawContactId.toString(), accountType, accountName, expectedVersion.toString(), *sourceArgs),
                )
                .withExpectedCount(1)
                .build(),
            ContentProviderOperation.newUpdate(rawUri)
                .withSelection("${RawContacts._ID} = ?", arrayOf(rawContactId.toString()))
                .withValue(RawContacts.SOURCE_ID, sourceId)
                .withValue(RawContacts.DIRTY, 0)
                .build(),
        )
        return executeAssertBatch(ops, accountType, accountName, rawContactId, expectedVersion)
    }

    override fun ackDeleteWithVersionAssert(
        accountType: String,
        accountName: String,
        rawContactId: Long,
        sourceId: String,
        expectedVersion: Int,
    ): SystemBatchResult = mirrorDeleteWithVersionAssert(accountType, accountName, rawContactId, sourceId, expectedVersion)

    override fun mirrorCreateIfSourceIdAbsent(
        accountType: String,
        accountName: String,
        sourceId: String,
        snapshot: SystemContactSnapshot,
    ): SystemBatchResult {
        val rawUri = syncAdapterUri(RawContacts.CONTENT_URI, accountType, accountName)
        val dataUri = syncAdapterUri(Data.CONTENT_URI, accountType, accountName)
        val ops = ArrayList<ContentProviderOperation>()
        ops += ContentProviderOperation.newAssertQuery(rawUri)
            .withSelection(
                "${RawContacts.ACCOUNT_TYPE} = ? AND ${RawContacts.ACCOUNT_NAME} = ? AND ${RawContacts.SOURCE_ID} = ?",
                arrayOf(accountType, accountName, sourceId),
            )
            .withExpectedCount(0)
            .build()
        val rawInsertIndex = ops.size
        ops += ContentProviderOperation.newInsert(rawUri)
            .withValue(RawContacts.ACCOUNT_TYPE, accountType)
            .withValue(RawContacts.ACCOUNT_NAME, accountName)
            .withValue(RawContacts.SOURCE_ID, sourceId)
            .withValue(RawContacts.DIRTY, 0)
            .build()
        appendSnapshotDataInserts(ops, dataUri, rawInsertIndex, rawContactId = null, snapshot = snapshot)
        return try {
            val results = resolver.applyBatch(ContactsContract.AUTHORITY, ops)
            val insertedUri = results.getOrNull(rawInsertIndex)?.uri ?: return SystemBatchResult.UnknownFailure("缺少插入 URI")
            val newId = ContentUris.parseId(insertedUri)
            val newVer = getRawContactById(accountType, accountName, newId)?.version ?: 1
            SystemBatchResult.Success(newId, newVer)
        } catch (e: OperationApplicationException) {
            SystemBatchResult.AssertionFailed(e.message ?: "SOURCE_ID 已存在")
        } catch (e: RemoteException) {
            SystemBatchResult.UnknownFailure(e.message ?: "ContactsProvider 异常")
        }
    }

    override fun mirrorUpdateWithVersionAssert(
        accountType: String,
        accountName: String,
        rawContactId: Long,
        sourceId: String,
        expectedVersion: Int,
        snapshot: SystemContactSnapshot,
    ): SystemBatchResult {
        val rawUri = syncAdapterUri(RawContacts.CONTENT_URI, accountType, accountName)
        val dataUri = syncAdapterUri(Data.CONTENT_URI, accountType, accountName)
        val ops = ArrayList<ContentProviderOperation>()
        ops += ContentProviderOperation.newAssertQuery(rawUri)
            .withSelection(
                "${RawContacts._ID} = ? AND ${RawContacts.ACCOUNT_TYPE} = ? AND ${RawContacts.ACCOUNT_NAME} = ? AND ${RawContacts.SOURCE_ID} = ? AND ${RawContacts.VERSION} = ?",
                arrayOf(rawContactId.toString(), accountType, accountName, sourceId, expectedVersion.toString()),
            )
            .withExpectedCount(1)
            .build()
        ops += ContentProviderOperation.newDelete(dataUri)
            .withSelection(
                "${Data.RAW_CONTACT_ID} = ? AND ${Data.MIMETYPE} IN (?, ?, ?, ?, ?, ?)",
                arrayOf(
                    rawContactId.toString(),
                    StructuredName.CONTENT_ITEM_TYPE,
                    Phone.CONTENT_ITEM_TYPE,
                    Email.CONTENT_ITEM_TYPE,
                    Organization.CONTENT_ITEM_TYPE,
                    StructuredPostal.CONTENT_ITEM_TYPE,
                    Note.CONTENT_ITEM_TYPE,
                ),
            )
            .build()
        appendSnapshotDataInserts(ops, dataUri, rawInsertIndex = null, rawContactId = rawContactId, snapshot = snapshot)
        return executeAssertBatch(ops, accountType, accountName, rawContactId, expectedVersion)
    }

    override fun mirrorDeleteWithVersionAssert(
        accountType: String,
        accountName: String,
        rawContactId: Long,
        sourceId: String,
        expectedVersion: Int,
    ): SystemBatchResult {
        val rawUri = syncAdapterUri(RawContacts.CONTENT_URI, accountType, accountName)
        val ops = arrayListOf(
            ContentProviderOperation.newAssertQuery(rawUri)
                .withSelection(
                    "${RawContacts._ID} = ? AND ${RawContacts.ACCOUNT_TYPE} = ? AND ${RawContacts.ACCOUNT_NAME} = ? AND ${RawContacts.SOURCE_ID} = ? AND ${RawContacts.VERSION} = ?",
                    arrayOf(rawContactId.toString(), accountType, accountName, sourceId, expectedVersion.toString()),
                )
                .withExpectedCount(1)
                .build(),
            ContentProviderOperation.newDelete(rawUri)
                .withSelection("${RawContacts._ID} = ?", arrayOf(rawContactId.toString()))
                .build(),
        )
        return try {
            resolver.applyBatch(ContactsContract.AUTHORITY, ops)
            SystemBatchResult.Success(rawContactId, expectedVersion + 1)
        } catch (e: OperationApplicationException) {
            SystemBatchResult.AssertionFailed(e.message ?: "删除版本断言失败")
        } catch (e: RemoteException) {
            SystemBatchResult.UnknownFailure(e.message ?: "ContactsProvider 异常")
        }
    }

    private fun executeAssertBatch(
        ops: ArrayList<ContentProviderOperation>,
        accountType: String,
        accountName: String,
        rawContactId: Long,
        expectedVersion: Int,
    ): SystemBatchResult = try {
        resolver.applyBatch(ContactsContract.AUTHORITY, ops)
        val newVer = getRawContactById(accountType, accountName, rawContactId)?.version ?: (expectedVersion + 1)
        SystemBatchResult.Success(rawContactId, newVer)
    } catch (e: OperationApplicationException) {
        SystemBatchResult.AssertionFailed(e.message ?: "VERSION 断言失败")
    } catch (e: RemoteException) {
        SystemBatchResult.UnknownFailure(e.message ?: "ContactsProvider 异常")
    }

    private fun appendSnapshotDataInserts(
        ops: ArrayList<ContentProviderOperation>,
        dataUri: Uri,
        rawInsertIndex: Int?,
        rawContactId: Long?,
        snapshot: SystemContactSnapshot,
    ) {
        fun newDataInsert(mime: String): ContentProviderOperation.Builder {
            val builder = ContentProviderOperation.newInsert(dataUri).withValue(Data.MIMETYPE, mime)
            return if (rawInsertIndex != null) {
                builder.withValueBackReference(Data.RAW_CONTACT_ID, rawInsertIndex)
            } else {
                builder.withValue(Data.RAW_CONTACT_ID, rawContactId)
            }
        }
        ops += newDataInsert(StructuredName.CONTENT_ITEM_TYPE)
            .withValue(StructuredName.DISPLAY_NAME, snapshot.displayName)
            .withValue(StructuredName.FAMILY_NAME, snapshot.familyName)
            .withValue(StructuredName.GIVEN_NAME, snapshot.givenName)
            .withValue(StructuredName.MIDDLE_NAME, snapshot.additionalName)
            .withValue(StructuredName.PREFIX, snapshot.prefix)
            .withValue(StructuredName.SUFFIX, snapshot.suffix)
            .build()
        for (phone in snapshot.phones) {
            ops += newDataInsert(Phone.CONTENT_ITEM_TYPE)
                .withValue(Phone.NUMBER, phone.value)
                .withValue(Phone.TYPE, phoneTypeToAndroid(phone.types))
                .withValue(Phone.LABEL, phone.label)
                .build()
        }
        for (email in snapshot.emails) {
            ops += newDataInsert(Email.CONTENT_ITEM_TYPE)
                .withValue(Email.ADDRESS, email.value)
                .withValue(Email.TYPE, emailTypeToAndroid(email.types))
                .withValue(Email.LABEL, email.label)
                .build()
        }
        if (!snapshot.org.isNullOrBlank() || !snapshot.title.isNullOrBlank()) {
            ops += newDataInsert(Organization.CONTENT_ITEM_TYPE)
                .withValue(Organization.COMPANY, snapshot.org)
                .withValue(Organization.TITLE, snapshot.title)
                .build()
        }
        for (addr in snapshot.addresses) {
            ops += newDataInsert(StructuredPostal.CONTENT_ITEM_TYPE)
                .withValue(StructuredPostal.POBOX, addr.poBox)
                .withValue(StructuredPostal.STREET, addr.street)
                .withValue(StructuredPostal.CITY, addr.locality)
                .withValue(StructuredPostal.REGION, addr.region)
                .withValue(StructuredPostal.POSTCODE, addr.postalCode)
                .withValue(StructuredPostal.COUNTRY, addr.country)
                .build()
        }
        if (!snapshot.note.isNullOrBlank()) {
            ops += newDataInsert(Note.CONTENT_ITEM_TYPE)
                .withValue(Note.NOTE, snapshot.note)
                .build()
        }
    }

    private fun loadSnapshot(rawContactId: Long): SystemContactSnapshot {
        var displayName = ""
        var family: String? = null
        var given: String? = null
        var additional: String? = null
        var prefix: String? = null
        var suffix: String? = null
        val phones = mutableListOf<SnapshotLabeledItem>()
        val emails = mutableListOf<SnapshotLabeledItem>()
        val addresses = mutableListOf<SnapshotAddressItem>()
        var org: String? = null
        var title: String? = null
        var note: String? = null

        resolver.query(
            Data.CONTENT_URI,
            arrayOf(Data.MIMETYPE, Data.DATA1, Data.DATA2, Data.DATA3, Data.DATA4, Data.DATA5, Data.DATA6, Data.DATA7, Data.DATA8, Data.DATA9, Data.DATA10),
            "${Data.RAW_CONTACT_ID} = ?",
            arrayOf(rawContactId.toString()),
            Data._ID,
        )?.use { c ->
            while (c.moveToNext()) {
                when (c.getString(0)) {
                    StructuredName.CONTENT_ITEM_TYPE -> {
                        displayName = c.getString(1).orEmpty()
                        given = c.getString(2)
                        family = c.getString(3)
                        prefix = c.getString(4)
                        additional = c.getString(5)
                        suffix = c.getString(6)
                    }
                    Phone.CONTENT_ITEM_TYPE -> {
                        val number = c.getString(1).orEmpty()
                        if (number.isNotBlank()) {
                            phones += SnapshotLabeledItem(
                                types = androidPhoneTypeToVcard(c.getInt(2)),
                                label = c.getString(3),
                                value = number,
                            )
                        }
                    }
                    Email.CONTENT_ITEM_TYPE -> {
                        val addr = c.getString(1).orEmpty()
                        if (addr.isNotBlank()) {
                            emails += SnapshotLabeledItem(
                                types = androidEmailTypeToVcard(c.getInt(2)),
                                label = c.getString(3),
                                value = addr,
                            )
                        }
                    }
                    Organization.CONTENT_ITEM_TYPE -> {
                        org = c.getString(1)
                        title = c.getString(4)
                    }
                    StructuredPostal.CONTENT_ITEM_TYPE -> {
                        addresses += SnapshotAddressItem(
                            street = c.getString(4).orEmpty(),
                            poBox = c.getString(5).orEmpty(),
                            locality = c.getString(7).orEmpty(),
                            region = c.getString(8).orEmpty(),
                            postalCode = c.getString(9).orEmpty(),
                            country = c.getString(10).orEmpty(),
                        )
                    }
                    Note.CONTENT_ITEM_TYPE -> note = c.getString(1)
                }
            }
        }
        return SystemContactSnapshot(
            displayName = displayName,
            familyName = family,
            givenName = given,
            additionalName = additional,
            prefix = prefix,
            suffix = suffix,
            phones = phones,
            emails = emails,
            addresses = addresses,
            org = org,
            title = title,
            note = note,
        )
    }

    private fun phoneTypeToAndroid(types: List<String>): Int {
        val upper = types.map { it.uppercase() }.toSet()
        return when {
            "CELL" in upper -> Phone.TYPE_MOBILE
            "WORK" in upper -> Phone.TYPE_WORK
            "HOME" in upper -> Phone.TYPE_HOME
            "FAX" in upper -> Phone.TYPE_FAX_WORK
            else -> Phone.TYPE_OTHER
        }
    }

    private fun androidPhoneTypeToVcard(type: Int): List<String> = when (type) {
        Phone.TYPE_MOBILE -> listOf("CELL")
        Phone.TYPE_WORK -> listOf("WORK")
        Phone.TYPE_HOME -> listOf("HOME")
        Phone.TYPE_FAX_WORK -> listOf("WORK", "FAX")
        else -> emptyList()
    }

    private fun emailTypeToAndroid(types: List<String>): Int {
        val upper = types.map { it.uppercase() }.toSet()
        return when {
            "WORK" in upper -> Email.TYPE_WORK
            "HOME" in upper -> Email.TYPE_HOME
            else -> Email.TYPE_OTHER
        }
    }

    private fun androidEmailTypeToVcard(type: Int): List<String> = when (type) {
        Email.TYPE_WORK -> listOf("WORK")
        Email.TYPE_HOME -> listOf("HOME")
        else -> emptyList()
    }
}
