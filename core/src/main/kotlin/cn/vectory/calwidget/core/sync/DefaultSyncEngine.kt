package cn.vectory.calwidget.core.sync

import cn.vectory.calwidget.core.caldav.CalDavClient
import cn.vectory.calwidget.core.caldav.DiscoveredCalendar
import cn.vectory.calwidget.core.caldav.DiscoveryFailure
import cn.vectory.calwidget.core.caldav.DiscoveryOutcome
import cn.vectory.calwidget.core.caldav.RemoteCalendarPermission
import cn.vectory.calwidget.core.caldav.discoverCalendars
import cn.vectory.calwidget.core.caldav.DavResponse
import cn.vectory.calwidget.core.caldav.EtagNormalizer
import cn.vectory.calwidget.core.caldav.HrefNormalizer
import cn.vectory.calwidget.core.ical.DefaultIcsEditor
import cn.vectory.calwidget.core.ical.IcsEditor
import cn.vectory.calwidget.core.ical.IcsDocument
import cn.vectory.calwidget.core.ical.IcsSemantic
import cn.vectory.calwidget.core.model.Account
import cn.vectory.calwidget.core.model.Calendar
import cn.vectory.calwidget.core.model.CalendarColor
import cn.vectory.calwidget.core.model.Event
import cn.vectory.calwidget.core.model.OutboxEntry
import cn.vectory.calwidget.core.model.OutboxOpKind
import cn.vectory.calwidget.core.model.SyncStatus
import cn.vectory.calwidget.core.storage.CalendarRepository
import cn.vectory.calwidget.core.storage.EventRepository
import cn.vectory.calwidget.core.storage.OutboxRepository
import cn.vectory.calwidget.core.storage.PutSubmission
import cn.vectory.calwidget.core.storage.PushReadiness
import cn.vectory.calwidget.core.storage.EventRepository.RemoteUpsertResult
import kotlinx.coroutines.CancellationException
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.UUID

/**
 * 默认同步引擎，严格按 DESIGN §6.2 的顺序执行：
 *
 * - **Phase A 日历发现**：`PROPFIND /.well-known/caldav`（Depth 0，同源重定向跟随）→ `current-user-principal` →
 *   `calendar-home-set` → Depth 1 列举日历集合；新集合入库，已知集合仅刷新远端元数据
 *   （**绝不在本阶段覆盖 sync-token**，本地可见 / 只读 / 颜色标志不动；远端消失的日历不删除）。
 * - **Phase B 推送**：逐条处理到期 outbox（CREATE / UPDATE / MOVE / DELETE），每条相互隔离；
 *   412 按 DESIGN §1 规则 3 自愈或落冲突，瞬时错误保留队列并按 [backoffMillis] 退避，永久 4xx 置 ERROR。
 * - **Phase C 拉取**：逐日历（相互隔离）：ctag + sync-token 都未变化则跳过；优先 `REPORT sync-collection`
 *   （token 失效 403/409/412 ⇒ 清 token 立即全量），405/501 ⇒ 退回 `calendar-query` 时间窗
 *   （过去 180 天 ~ 未来 365 天，仅在该窗口内对账删除）。
 *
 * 凭据由 [client] 持有（[cn.vectory.calwidget.core.sync.CalDavCredentials] 仅作流程参数）。
 * 所有落库 href 均为 [HrefNormalizer] 规范化后的 origin-relative 路径；发请求前再转成绝对 URL。
 */
class DefaultSyncEngine(
    private val client: CalDavClient,
    private val calendars: CalendarRepository,
    private val events: EventRepository,
    private val outbox: OutboxRepository,
    private val icsEditor: IcsEditor = DefaultIcsEditor(),
    private val clock: () -> Long = System::currentTimeMillis,
    private val backoffMillis: (attempt: Int) -> Long = { DefaultSyncEngine.defaultBackoff(it) },
    private val zoneProvider: () -> ZoneId = ZoneId::systemDefault,
) : SyncEngine {

    /** 账户服务器根 URL（相对 href 的解析基准）。 */
    private val origin: String get() = client.serverUrl

    override suspend fun sync(credentials: CalDavCredentials, forceFullPull: Boolean): SyncReport {
        val progress = Progress(zoneProvider())
        val startedAt = clock()
        val discovery = discoverCalendars(client, credentials.serverUrl)
        if (discovery is DiscoveryOutcome.Success) {
            discovery.result.calendars.forEachIndexed { index, collection ->
                try {
                    upsertDiscoveredCalendar(collection, index, startedAt, progress)
                } catch (e: Exception) {
                    progress.issues += syncIssue(SyncPhase.DISCOVERY, e)
                }
            }
        }
        if (discovery is DiscoveryOutcome.Failure &&
            (discovery.failure == DiscoveryFailure.AUTH || discovery.failure == DiscoveryFailure.TLS || discovery.unsafeRedirect)
        ) {
            progress.issues += discoveryIssue(discovery)
        } else {
            pushOutbox(progress)
            pullCalendars(forceFullPull, progress)
            if (discovery is DiscoveryOutcome.Failure) {
                val issue = discoveryIssue(discovery)
                val existingVerified = progress.pulls.isNotEmpty() && progress.pulls.all {
                    it == PullResult.PULLED || it == PullResult.VERIFIED_UNCHANGED
                }
                val pathLimited = discovery.failure in setOf(DiscoveryFailure.PATH, DiscoveryFailure.NOT_FOUND, DiscoveryFailure.NO_CALENDARS)
                if (existingVerified && pathLimited && progress.issues.isEmpty() &&
                    progress.pushConflicts + progress.pulledConflicts + progress.pushErrors == 0
                ) {
                    progress.issues += issue.copy(severity = SyncSeverity.NOTICE, retryable = false)
                } else if (progress.pulls.none { it != PullResult.INVALID_TARGET }) {
                    // 发现路径耗尽 ⇒ 未发现日历；网络 / 解析失败时如实报告原因，不能误报成「没有日历」
                    progress.issues += if (pathLimited) SyncIssue(SyncPhase.DISCOVERY, SyncIssueKind.NO_CALENDARS) else issue
                } else {
                    progress.issues += issue
                }
            }
        }
        return progress.report(startedAt, clock())
    }

    private fun discoveryIssue(failure: DiscoveryOutcome.Failure): SyncIssue {
        val phase = SyncPhase.DISCOVERY
        if (failure.unsafeRedirect) return SyncIssue(phase, SyncIssueKind.UNSAFE_REDIRECT)
        return when (failure.failure) {
            DiscoveryFailure.AUTH -> SyncIssue(phase, SyncIssueKind.AUTH, httpStatus = failure.httpStatus)
            DiscoveryFailure.TLS -> SyncIssue(phase, SyncIssueKind.CERTIFICATE)
            DiscoveryFailure.NETWORK -> failure.httpStatus?.let { httpIssue(phase, it) } ?: SyncIssue(phase, SyncIssueKind.NETWORK)
            DiscoveryFailure.PARSE -> SyncIssue(phase, SyncIssueKind.PROTOCOL, httpStatus = failure.httpStatus)
            DiscoveryFailure.NO_CALENDARS -> SyncIssue(phase, SyncIssueKind.NO_CALENDARS)
            DiscoveryFailure.NOT_FOUND, DiscoveryFailure.PATH ->
                if (failure.httpStatus == 403) httpIssue(phase, 403)
                else SyncIssue(phase, SyncIssueKind.DISCOVERY_PATH, httpStatus = failure.httpStatus)
        }
    }

    private fun upsertDiscoveredCalendar(collection: DiscoveredCalendar, index: Int, now: Long, p: Progress) {
        val existing = calendars.getByRemoteUrl(collection.href)
            ?: calendars.list().firstOrNull { canonical(it.remoteUrl)?.trimEnd('/') == collection.href.trimEnd('/') }
        if (existing == null) {
            calendars.upsert(
                Calendar(
                    id = "cal-" + UUID.randomUUID(),
                    accountId = Account.SINGLE_ACCOUNT_ID,
                    remoteUrl = collection.href,
                    displayName = collection.displayName ?: defaultName(collection.href),
                    remoteColor = CalendarColor.fromCalDav(collection.color),
                    localColor = null,
                    isVisible = true,
                    isLocalReadonly = collection.permission == RemoteCalendarPermission.READ_ONLY,
                    remoteReadonly = !collection.remoteWritable,
                    supportsSyncToken = collection.syncToken != null,
                    ctag = null,
                    syncToken = null,
                    sortOrder = index,
                    updatedAtMs = now,
                ),
            )
            p.calendarsAdded++
        } else {
            // 仅刷新远端展示元数据；sync-token / ctag 与本地标志一律不触碰，避免覆盖并发还原刚重置的游标
            calendars.updateDiscoveredMeta(
                id = existing.id,
                displayName = collection.displayName ?: existing.displayName,
                // 远端给出颜色时按存储约定转换；缺失或无法解析时保留已有颜色。
                remoteColor = collection.color?.let(CalendarColor::fromCalDav) ?: existing.remoteColor,
                remoteReadonly = when (collection.permission) {
                    RemoteCalendarPermission.UNKNOWN -> existing.remoteReadonly
                    RemoteCalendarPermission.READ_ONLY -> true
                    RemoteCalendarPermission.WRITABLE -> false
                },
            )
        }
        p.calendarsDiscovered++
    }

    private fun defaultName(href: String): String =
        href.trimEnd('/').substringAfterLast('/').takeIf { it.isNotBlank() } ?: "日历"

    // ---------------------------------------------------------------------------------------------
    // Phase B：推送 outbox
    // ---------------------------------------------------------------------------------------------

    private suspend fun pushOutbox(p: Progress) {
        val due = try {
            outbox.pushOrder(outbox.listDue(clock()))
        } catch (e: Exception) {
            p.issues += syncIssue(SyncPhase.PUSH, e)
            return
        }
        // 步骤 2 被暂缓的 MOVE（兄弟行目标写入尚未获确认）：主循环结束后再试，兄弟行在同一轮稍后获确认时即可就地完成清理
        val deferredMoveCleanups = mutableListOf<String>()
        for (op in due) {
            try {
                val event = events.get(op.eventId)
                when (event?.syncStatus) {
                    null, SyncStatus.CLEAN -> outbox.delete(op.eventId)
                    SyncStatus.ERROR, SyncStatus.CONFLICT -> Unit
                    else -> pushEntry(op, event, p, deferredMoveCleanups)
                }
            } catch (e: Exception) {
                p.issues += syncIssue(SyncPhase.PUSH, e)
            }
        }
        while (deferredMoveCleanups.isNotEmpty()) {
            val waiting = deferredMoveCleanups.toList()
            deferredMoveCleanups.clear()
            var cleaned = false
            for (eventId in waiting) {
                val op = outbox.get(eventId)
                val event = events.get(eventId)
                if (op == null || event == null) continue
                try {
                    if (op.opKind == OutboxOpKind.MOVE && op.isMoveCleanupOnly) {
                        if (outbox.siblingTargetPutPending(eventId)) {
                            deferredMoveCleanups += eventId
                            continue
                        }
                        val deferredBefore = deferredMoveCleanups.size
                        pushMove(op, event, p, deferredMoveCleanups)
                        if (deferredMoveCleanups.size == deferredBefore) cleaned = true
                    } else if (op.opKind == OutboxOpKind.DELETE) {
                        if (outbox.siblingTargetPutPending(eventId)) {
                            deferredMoveCleanups += eventId
                            continue
                        }
                        val deferredBefore = deferredMoveCleanups.size
                        pushDelete(op, event, p, deferredMoveCleanups)
                        if (deferredMoveCleanups.size == deferredBefore) cleaned = true
                    }
                } catch (e: Exception) {
                    // 与 pushEntry 一致：只退避本条，不中断其余暂缓项
                    retry(op, syncIssue(SyncPhase.PUSH, e), p)
                }
            }
            // 没有任何一项完成清理（兄弟仍在 503 退避或 412 落 ERROR）⇒ 源资源整体保留，等待下一轮
            if (!cleaned) break
        }
    }

    private suspend fun pushEntry(op: OutboxEntry, event: Event, p: Progress, deferredMoveCleanups: MutableList<String>) {
        try {
            when (val readiness = outbox.pushReadiness(op, event, p.zone)) {
                PushReadiness.Stale -> return
                is PushReadiness.Blocked -> return blockSplitRemoval(op, p, readiness.detail)
                is PushReadiness.Ready -> if (readiness.remoteMasters.isNotEmpty()) {
                    for ((master, intent) in readiness.remoteMasters) {
                        val reason = checkRemoteMaster(master, p.zone) ?: continue
                        return blockSplitRemoval(op, p, SeriesRemovalBlock(intent.seriesKey, intent, reason))
                    }
                    if (outbox.pushReadiness(op, event, p.zone) != readiness) return
                }
            }
            when (op.opKind) {
                OutboxOpKind.CREATE -> pushCreate(op, event, p)
                OutboxOpKind.UPDATE -> pushUpdate(op, event, p)
                OutboxOpKind.MOVE -> pushMove(op, event, p, deferredMoveCleanups)
                OutboxOpKind.DELETE -> pushDelete(op, event, p, deferredMoveCleanups)
            }
        } catch (e: Exception) {
            // 每条 outbox 相互隔离：网络异常等只退避本条，不中断队列（若在途 PUT/UPDATE 已改往其它目标，不再错记给新目标）
            retry(op, syncIssue(SyncPhase.PUSH, e), p, expectedTargetCalendarId = op.targetCalendarId)
        }
    }

    private suspend fun checkRemoteMaster(master: Event, zone: ZoneId): SeriesRemovalBlockReason? {
        val url = absolute(master.remoteHref) ?: return SeriesRemovalBlockReason.MASTER_PATH_UNAVAILABLE
        val remote = client.get(url)
        if (remote.code == HTTP_NOT_FOUND || remote.code == HTTP_GONE) return SeriesRemovalBlockReason.MASTER_GONE
        if (!remote.isSuccess) throw SyncHttpException(remote.code)
        val matches = EtagNormalizer.sameStrong(master.etag, remote.etag) ||
            sameResource(remote.body, master.icalendarData, master.uid, zone)
        return if (matches) null else SeriesRemovalBlockReason.MASTER_CHANGED_REMOTELY
    }

    private fun blockSplitRemoval(op: OutboxEntry, p: Progress, detail: SeriesRemovalBlock) {
        outbox.recordBlocked(op, detail.storedError())
        p.issues += SyncIssue(SyncPhase.PUSH, SyncIssueKind.SERIES_REMOVAL_BLOCKED, detail = detail)
    }

    /** 远端正文相对本行在**这个路径上**持有的证据；绝不凭 UID 身份、文件名或正文恰好相同。 */
    private sealed interface OwnVersion {
        /** [ics] 是本行在这个路径上发出、结果尚未明确的那次提交（PUT 在途 / 响应丢失 / 5xx）：它可能已经在服务器上。 */
        class Submitted(val ics: String) : OwnVersion

        /** [ics] 是本行在这个路径上已知写过 / 同步过的另一份正文（基线，见 `OutboxRepository.recordRecreateBaseline`）。 */
        class Baseline(val ics: String) : OwnVersion
    }

    /** 两个路径是否指向同一份资源：字面相同，或规范化后相同且服务器没有把这两种拼写分别报告为两份资源（`sync_shared_paths`）。 */
    private suspend fun sameResourcePath(calendarId: String, a: String?, b: String?): Boolean {
        if (a == null || b == null) return false
        if (a == b) return true
        val key = EventRepository.canonicalPathForCompare(a) ?: return false
        return key == EventRepository.canonicalPathForCompare(b) && !events.isSharedPath(calendarId, key)
    }

    /**
     * 远端正文是否为本行在 [href] 上持有证据的版本，以及证据的种类。证据只来自本行在这个路径上自己的写入：
     * 尚未获确认的提交（`OutboxRepository.selectPutSubmission`；被服务器明确拒绝的不算）或同路径的基线
     * （救回重建 / 从备份迁回时所依据的已知远端正文、被更新一轮提交替换掉的既往提交、本地改动之前已同步的正文）。
     * 已被服务器分别报告的等价拼写各有各的证据，只比较字面拼写（[sameResourcePath]）。
     * 同一行写到别的日历 / 路径的正文，对当前路径上的资源没有任何授权——改派到 C 之后，A 上那次尝试的正文恰好等于 C 上的独立资源时，
     * 不能凭它认领并以 If-Match 覆盖 C。
     */
    private suspend fun ownVersionAt(remoteBody: String, event: Event, p: Progress, calendarId: String, href: String): OwnVersion? {
        val submitted = outbox.putSubmission(event.id)
        if (submitted != null && sameResourcePath(calendarId, submitted.href, href) &&
            sameResource(remoteBody, submitted.ics, event.uid, p.zone)
        ) {
            return OwnVersion.Submitted(submitted.ics)
        }
        val baseline = events.recreateBaselines(event.id)
            .firstOrNull { sameResourcePath(calendarId, it.href, href) && sameResource(remoteBody, it.ics, event.uid, p.zone) }
            ?: return null
        return OwnVersion.Baseline(baseline.ics)
    }

    private fun directStrongEtag(resp: DavResponse): String? =
        resp.header("ETag")?.takeIf { !EtagNormalizer.isWeak(it) }?.let(EtagNormalizer::normalize)

    private suspend fun pushCreate(op: OutboxEntry, event: Event, p: Progress) {
        val path = targetPath(op, event) ?: return permanentError(event, "无法确定目标路径", p)
        val url = absolute(path) ?: return permanentError(event, "目标路径不在服务器源内", p)
        val submitted = outbox.beginPut(op, event, path) ?: return
        val resp = client.put(url, event.icalendarData, ifNoneMatchAny = true)
        fun onUploaded(etag: String?, directEtag: String?, version: Long) {
            if (events.acknowledgePushed(
                    event.id, etag, path, version,
                    expectedTargetCalendarId = op.targetCalendarId, directResponseEtag = directEtag,
                ) || outbox.get(event.id)?.targetCalendarId == op.targetCalendarId
            ) {
                p.pushed++
            }
        }
        when {
            resp.isSuccess -> {
                when (val resolved = resolveVerifiedEtag(resp, url, event.icalendarData, event, p.zone)) {
                    is VerifiedEtag.Matched -> onUploaded(resolved.etag, directStrongEtag(resp), event.updatedAtMs)
                    is VerifiedEtag.Unreachable -> {
                        val currentOp = outbox.get(event.id)
                        if (currentOp == null || currentOp.opKind == OutboxOpKind.DELETE || currentOp.targetCalendarId != op.targetCalendarId) {
                            onUploaded(null, null, event.updatedAtMs)
                        } else {
                            retry(op, httpIssue(SyncPhase.PUSH, resolved.code), p, expectedTargetCalendarId = op.targetCalendarId)
                        }
                    }
                    is VerifiedEtag.Mismatched -> {
                        val currentOp = outbox.get(event.id)
                        if (currentOp == null || currentOp.opKind == OutboxOpKind.DELETE || currentOp.targetCalendarId != op.targetCalendarId) {
                            onUploaded(null, null, event.updatedAtMs)
                        } else {
                            adoptSubmitted(event, path, url, submitted, p, expectedTargetCalendarId = op.targetCalendarId) { etag, directEtag, version, _ ->
                                onUploaded(etag, directEtag, version)
                            }
                        }
                    }
                }
            }
            resp.code == HTTP_PRECONDITION_FAILED -> {
                // 这次 PUT 被明确拒绝、没有落盘：它的正文不能当作「目标路径上的资源是本行写的」的证据
                // （同一正文若有更早一次结果不明的提交，那条记录不受影响，仍是证据）
                outbox.rejectPutSubmission(event.id, submitted)
                // 认领未接管时复用它已取得的那次 GET 响应做常规确认，不为同一路径再发一次请求
                val probed = claimOwnFallbackResource(op, event, path, url, submitted, p) ?: return
                adoptSubmitted(event, path, url, submitted, p, expectedTargetCalendarId = op.targetCalendarId, preloaded = probed) { etag, directEtag, version, _ ->
                    onUploaded(etag, directEtag, version)
                }
            }
            resp.code == HTTP_NOT_FOUND -> {
                outbox.rejectPutSubmission(event.id, submitted)
                permanentError(event, "远端日历不存在（HTTP 404）", p, expectedTargetCalendarId = op.targetCalendarId)
            }
            resp.code in PERMANENT_CODES -> {
                outbox.rejectPutSubmission(event.id, submitted)
                permanentError(
                    event, httpIssue(SyncPhase.PUSH, resp.code).message, p, httpIssue(SyncPhase.PUSH, resp.code),
                    expectedTargetCalendarId = op.targetCalendarId,
                )
            }
            else -> retry(op, httpIssue(SyncPhase.PUSH, resp.code), p, expectedTargetCalendarId = op.targetCalendarId)
        }
    }

    /**
     * `CREATE` 撞 412 时，若目标路径（典型为本行专用备用路径 `<uid>-<id>.ics`）上住着本事件（同 UID、同槽位）的一份**已知**正文
     * （本行在这个路径上的基线，或更早一次结果不明的提交），则采纳它为本行远端副本并当场以这次 GET 自带的强 `If-Match` 重推本地最新内容。
     * 自动采纳只凭本行在这个路径上的证据（[ownVersionAt]）：远端是本行自己的提交时交给 [adoptSubmitted] 常规确认，是基线时见 `EventRepository.adoptOwnFallbackResource`；
     * 绝不凭 UID 身份或「正文恰好相同」：目标路径上是本行没有任何证据的一份副本时（他端写入、他端修改，哪怕恰好等于当前本地正文），
     * 以 `If-Match` 整份覆盖会静默丢数据，此时保留双方正文交用户处理（ERROR + 远端快照；行仍无远端路径，Phase C 不会覆盖本地编辑）。
     * 不走 [adoptSubmitted]：那条路径在「PUT 在途期间本地又有编辑」时无版本可采纳，会把行打成 ERROR 并丢弃 outbox。
     * 返回 null 表示已接管（含已转入 UPDATE 推送 / 已落 ERROR）；否则返回对目标路径的那次 GET 响应，交 [adoptSubmitted] 复用它做常规 412 确认。
     */
    private suspend fun claimOwnFallbackResource(
        op: OutboxEntry,
        event: Event,
        path: String,
        url: String,
        submitted: PutSubmission,
        p: Progress,
    ): DavResponse? {
        val remote = client.get(url)
        if (!remote.isSuccess || !matchesEventIdentity(remote.body, event, p.zone)) return remote
        when (ownVersionAt(remote.body, event, p, op.targetCalendarId, path)) {
            // 远端就是这次发出的正文（更早一次同样内容的提交结果不明、其实已落盘）：交给 adoptSubmitted 按仍有效的提交记录常规确认
            is OwnVersion.Submitted -> {
                if (sameResource(remote.body, submitted.ics, event.uid, p.zone)) return remote
            }
            null -> {
                // 目标路径上是本事件的一份版本，但本行在这个路径上对它没有任何证据（独立写入的副本、他端修改）：
                // 不能以 If-Match 覆盖，也不能把远端正文写回本地——哪怕它恰好等于当前本地正文或本次提交
                permanentError(
                    event, "目标路径上已有本事件的其它版本", p,
                    SyncIssue(SyncPhase.PUSH, SyncIssueKind.PROTOCOL), remote, expectedTargetCalendarId = op.targetCalendarId,
                    remoteHref = path,
                )
                return null
            }
            // 远端是本行在这个路径上的基线（或更早一次内容不同的提交）：采纳后重推
            is OwnVersion.Baseline -> Unit
        }
        // 只有这次 GET 自带强 ETag 才能以 If-Match 重推；没有强 ETag 时只做常规确认（不会覆盖任何远端正文）
        val etag = directStrongEtag(remote) ?: return remote
        val adopted = events.adoptOwnFallbackResource(event.id, op.targetCalendarId, path, etag) ?: return remote
        outbox.get(adopted.id)?.let { next -> pushUpdate(next, adopted, p) }
        return null
    }

    private suspend fun pushUpdate(op: OutboxEntry, event: Event, p: Progress) {
        // 规则 1：同日历更新必须使用已保存的远端 href，绝不重新拼 <uid>.ics
        val path = canonical(event.remoteHref) ?: canonical(op.targetHref) ?: defaultPath(event)
            ?: return permanentError(event, "无法确定远端路径", p)
        val url = absolute(path) ?: return permanentError(event, "远端路径不在服务器源内", p)
        // 行上的 ETag 是弱校验（`W/"…"`）：它只声称「语义等价」，拉取到的正文可能是缓存里的旧表示，其不透明值不能当强标签去条件写入——
        // 按 412 后的分叉处理：先 GET 当前版本，服务器已是本地这份正文才直接确认；远端仍是本行在这个路径上写过 / 同步过的已知版本时，
        // 才以这次 GET 自带的强 ETag 重推本地正文；否则落冲突（CONFLICT + 快照）交用户确认
        if (event.etag != null && EtagNormalizer.isWeak(event.etag)) return onUpdateRejected(op, event, path, url, p, retryOnOwnVersion = true)
        val etag = event.etag ?: run {
            val remote = client.get(url)
            when {
                remote.code == HTTP_NOT_FOUND || remote.code == HTTP_GONE -> {
                    if (rescueRehomedSource(event, path, sourceOccupied = false, p)) return
                    if (events.markUpdateConflictIfUnchanged(event.id, op.targetCalendarId, path, event.uid, null, null, true, p.zone)) {
                        p.pushConflicts++
                    }
                    return
                }
                !remote.isSuccess -> return retry(op, httpIssue(SyncPhase.PUSH, remote.code), p, expectedTargetCalendarId = op.targetCalendarId)
                slotUncertain(remote.body, event, p.zone) -> {
                    // 绑定路径上的资源实例身份无法确认（时区无法严格解释）：它可能是本行的副本，不救援、不覆盖，以它作快照落 ERROR
                    calendars.clearCalendarCursor(op.targetCalendarId)
                    return permanentError(
                        event, "远端同路径资源的实例身份无法确认（时区无法解析）", p,
                        SyncIssue(SyncPhase.PUSH, SyncIssueKind.PROTOCOL),
                        remote = remote, remoteHref = path, expectedTargetCalendarId = op.targetCalendarId,
                    )
                }
                !matchesEventIdentity(remote.body, event, p.zone) -> {
                    if (rescueRehomedSource(event, path, sourceOccupied = true, p)) return
                    calendars.clearCalendarCursor(op.targetCalendarId)
                    return permanentError(
                        event, "远端同路径资源 UID 不一致/不可读", p,
                        SyncIssue(SyncPhase.PUSH, SyncIssueKind.PROTOCOL),
                        expectedTargetCalendarId = op.targetCalendarId,
                    )
                }
                else -> {
                    // 条件写入的校验值只能来自这次 GET 响应本身，且 GET 到的必须是本行已知的版本（本地正文，或本行在这个路径上写过 / 同步过的正文）：
                    // 报告里的强标签不能与另一次 GET 的正文拼接，GET 没带标签时也不借 PROPFIND 的标签去覆盖一份来源不明的正文；
                    // 拿不到就按分叉处理，绝不退化为无条件 PUT
                    val strong = directStrongEtag(remote).takeIf {
                        sameResource(remote.body, event.icalendarData, event.uid, p.zone) ||
                            ownVersionAt(remote.body, event, p, op.targetCalendarId, path) != null
                    }
                    strong ?: return onUpdateRejected(op, event, path, url, p, retryOnOwnVersion = false)
                    strong
                }
            }
        }
        val normalizedIfMatch = EtagNormalizer.normalize(etag)
            ?: return retry(op, SyncIssue(SyncPhase.PUSH, SyncIssueKind.PROTOCOL), p, expectedTargetCalendarId = op.targetCalendarId)
        // 与 CREATE / MOVE 一样先持久化本次实际发出的正文：PUT 响应丢失 / 503 之后本地又有编辑时，下一轮 412 才认得出
        // 远端是本行自己的上一次写入（见 [onUpdateRejected]），而不是把它当成他端修改报冲突
        val submitted = outbox.beginPut(op, event, path) ?: return
        val resp = client.put(url, event.icalendarData, ifMatchEtag = normalizedIfMatch)
        handleUpdateResponse(op, event, path, url, resp, p, retryOnOwnVersion = true, submission = submitted, rejectedEtag = normalizedIfMatch)
    }

    private suspend fun handleUpdateResponse(
        op: OutboxEntry,
        event: Event,
        path: String,
        url: String,
        resp: DavResponse,
        p: Progress,
        retryOnOwnVersion: Boolean,
        submission: PutSubmission? = null,
        rejectedEtag: String? = null,
    ) {
        when {
            resp.isSuccess -> {
                val resolvedEtag = when (val verified = resolveVerifiedEtag(resp, url, event.icalendarData, event, p.zone)) {
                    is VerifiedEtag.Matched -> verified.etag
                    is VerifiedEtag.Unreachable, is VerifiedEtag.Mismatched -> null
                }
                if (events.acknowledgeUpdateInFlight(event.id, op.targetCalendarId, resolvedEtag, path, event.updatedAtMs) ||
                    outbox.get(event.id)?.targetCalendarId == op.targetCalendarId
                ) {
                    p.pushed++
                }
            }
            resp.code == HTTP_PRECONDITION_FAILED -> {
                // 这次条件 PUT 被明确拒绝、没有落盘：它的正文不构成新证据；此前结果不明的提交记录不受影响
                submission?.let { outbox.rejectPutSubmission(event.id, it) }
                onUpdateRejected(op, event, path, url, p, retryOnOwnVersion, rejectedEtag)
            }
            // 条件 PUT 直接报 404 / 410（有的服务器对已不存在的资源不回 412）：与「412 后 GET 确认失源」走同一入口——
            // 失源救援（备份墓碑门禁）或行转 CONFLICT，而不是按普通可重试错误退避
            resp.code == HTTP_NOT_FOUND || resp.code == HTTP_GONE -> {
                submission?.let { outbox.rejectPutSubmission(event.id, it) }
                sourceLost(event, op, path, p)
            }
            resp.code in PERMANENT_CODES -> {
                submission?.let { outbox.rejectPutSubmission(event.id, it) }
                // 永久拒绝（如 403）：本地正文仍是用户手中未经确认的最新版本，行将落 ERROR。先把当前绑定路径上的远端正文（含来源 href）
                // 读成可还原快照——只采信与本行同身份的整份资源；读不到（5xx / 超时 / 异物顶替）才交给 Phase C 按游标失效补存
                val current = try {
                    client.get(url)
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    null
                }
                val snapshot = current?.takeIf { it.isSuccess && matchesEventIdentity(it.body, event, p.zone) }
                permanentError(
                    event, httpIssue(SyncPhase.PUSH, resp.code).message, p, httpIssue(SyncPhase.PUSH, resp.code),
                    remote = snapshot, expectedTargetCalendarId = op.targetCalendarId, remoteHref = if (snapshot != null) path else null,
                    expectedOpKind = OutboxOpKind.UPDATE,
                )
            }
            else -> retry(op, httpIssue(SyncPhase.PUSH, resp.code), p, expectedTargetCalendarId = op.targetCalendarId)
        }
    }

    private suspend fun onUpdateRejected(
        op: OutboxEntry, event: Event, path: String, url: String, p: Progress, retryOnOwnVersion: Boolean, rejectedEtag: String? = null,
    ) {
        val remote = client.get(url)
        when {
            remote.isSuccess -> {
                if (sameResource(remote.body, event.icalendarData, event.uid, p.zone)) {
                    // 上次超时实际已写入：采纳远端 ETag 自愈
                    val verifiedEtag = when (val verified = resolveVerifiedEtag(remote, url, event.icalendarData, event, p.zone)) {
                        is VerifiedEtag.Matched -> verified.etag
                        is VerifiedEtag.Unreachable, is VerifiedEtag.Mismatched -> null
                    }
                    if (events.acknowledgeUpdateInFlight(event.id, op.targetCalendarId, verifiedEtag, path, event.updatedAtMs) ||
                        outbox.get(event.id)?.targetCalendarId == op.targetCalendarId
                    ) {
                        p.pushed++
                    }
                } else {
                    // 远端正是本行在这个路径上写过 / 同步过的已知版本（PUT 响应丢失 / 503 之后本地又有编辑；或改动前已同步的正文）：不是他端修改，没有丢失任何未知内容，
                    // 以它此刻的强 ETag 重推一次本地最新正文；重推仍被拒 ⇒ 按常规 412 分叉处理（CONFLICT + 快照）。
                    // 回读到的强 ETag 与刚被拒绝的是同一个 ⇒ 同一个条件重推只会再被拒一次：不重推，直接按常规 412 分叉处理
                    val ownVersionEtag = directStrongEtag(remote)?.takeIf {
                        retryOnOwnVersion && it != rejectedEtag && ownVersionAt(remote.body, event, p, op.targetCalendarId, path) != null
                    }
                    if (ownVersionEtag != null) {
                        handleUpdateResponse(
                            op, event, path, url, client.put(url, event.icalendarData, ifMatchEtag = ownVersionEtag), p, retryOnOwnVersion = false,
                        )
                        return
                    }
                    if (slotUncertain(remote.body, event, p.zone)) {
                        // 绑定路径上的资源实例身份无法确认（时区无法严格解释）：可能是他端顶替，也可能是本行的副本——
                        // 不触发失源回迁（那会在服务器上留下重复副本）、不覆盖，以它作快照落 ERROR
                        calendars.clearCalendarCursor(op.targetCalendarId)
                        return permanentError(
                            event, "远端同路径资源的实例身份无法确认（时区无法解析）", p,
                            SyncIssue(SyncPhase.PUSH, SyncIssueKind.PROTOCOL),
                            remote = remote, remoteHref = path, expectedTargetCalendarId = op.targetCalendarId,
                        )
                    }
                    if (!matchesEventIdentity(remote.body, event, p.zone) && rescueRehomedSource(event, path, sourceOccupied = true, p)) return
                    if (events.markUpdateConflictIfUnchanged(
                            event.id, op.targetCalendarId, path, mainUid(remote.body, path, p.zone), EtagNormalizer.forStorage(remote.header("ETag")), remote.body, false, p.zone,
                        )
                    ) {
                        p.pushConflicts++
                    }
                }
            }
            remote.code == HTTP_NOT_FOUND || remote.code == HTTP_GONE -> sourceLost(event, op, path, p)
            else -> {
                retry(op, httpIssue(SyncPhase.PUSH, remote.code), p, expectedTargetCalendarId = op.targetCalendarId)
            }
        }
    }

    /**
     * UPDATE 的绑定路径已失（条件 PUT 直接 404 / 410，或 412 后 GET 确认 404 / 410）：
     * 先尝试失源救援（[rescueRehomedSource]），否则 `MODIFIED_LOCAL` 行转 CONFLICT + `conflict_remote_deleted = 1` 交用户处理。
     */
    private suspend fun sourceLost(event: Event, op: OutboxEntry, path: String, p: Progress) {
        if (rescueRehomedSource(event, path, sourceOccupied = false, p)) return
        // 远端已删除：MODIFIED_LOCAL 行 ⇒ CONFLICT + conflict_remote_deleted = 1
        if (events.markUpdateConflictIfUnchanged(event.id, op.targetCalendarId, path, event.uid, null, null, true, p.zone)) {
            p.pushConflicts++
        }
    }

    /**
     * UPDATE 发现源路径已失（404/410，或 200 但已是其它 UID 的资源，[sourceOccupied]）时的失源救援：
     * 仅当本行是被还原 / 重建的源行（`isMoveStep2Preempted`）且服务器上仍有指向该路径的待探测备份墓碑时接管，
     * 复用备份墓碑的核验与占位避让（[rescueWhenSourceLostBeforeBackupDelete]）：备份 B 仍在 ⇒ 撤回墓碑并把本行转为从 B 迁回
     * （源路径被占则目标改用备用路径）；B 已删 ⇒ 以本地最新正文当场重建；B 暂不可读 ⇒ 墓碑保持门禁退避。
     * 绝不绕过备份核验直接把 UPDATE 改指原路径（原路径已被占 / 将撞 412，而 B 可能也已不在）。
     * 返回 true 表示已接管，false 表示按常规 UPDATE 失源处理。
     */
    private suspend fun rescueRehomedSource(event: Event, sourceHref: String, sourceOccupied: Boolean, p: Progress): Boolean {
        val tombstone = events.preemptedBackupTombstone(event.id, sourceHref) ?: return false
        val tombstoneOp = outbox.get(tombstone.id) ?: return false
        rescueWhenSourceLostBeforeBackupDelete(tombstoneOp, event, tombstone, sourceHref, sourceOccupied, p)
        return true
    }

    /**
     * MOVE 步骤 1 的 `PUT If-None-Match: *` 撞 412：迁入路径上已有资源。这次 412 的 PUT 没有落盘，它发出的正文不是证据
     * （调用方已把本次新发出的提交标记为被拒）；迁入路径上这份正文能不能由本行覆盖，只看本行在这条路径上自己的写入（[ownVersionAt]）：
     * - 远端就是本行在这个路径上一次结果不明的提交（更早一次同样内容的 PUT 响应丢失、其实已落盘）：把这次 GET 响应交回 [adoptSubmitted]，
     *   按仍有效的提交记录常规确认；
     * - 远端是本行在这个路径上的基线（重建 / 迁回所依据的已知正文，或被更新一轮提交替换掉的既往提交）：迁入路径的 GET 带强 ETag 时以 `If-Match`
     *   把本地最新正文写上去，确认后才进入步骤 2 删除源资源；其间远端又被改动（再次 412）只退避重试，不持久化任何采纳。
     *   源副本 B 若已被远端改动，步骤 2 的条件 DELETE 会 412 并落 ERROR；
     * - 本行在这个路径上没有任何证据（同 UID、同文件名、正文恰好等于本地正文或本次提交都不算）：先读源副本决定怎样保全源端，
     *   行落 ERROR，迁入路径与源副本都原样保留；源端读取失败只退避。
     * 没有强 ETag 就无法证明「读到 → 写入」之间资源未被改动：此时连同这份同身份的正文一起落 ERROR（快照来源 = 迁入路径），不做任何条件写入。
     * 身份不符的 GET 响应交回 [adoptSubmitted]（常规确认 / ERROR + 快照），绝不覆盖。
     * 返回 null 表示步骤 1 已由对账接管（已确认 / 已退避 / 已落 ERROR）；否则返回对迁入路径的那次 GET 响应供 [adoptSubmitted] 复用。
     */
    private suspend fun reconcileMoveTarget(
        op: OutboxEntry,
        event: Event,
        path: String,
        url: String,
        submitted: PutSubmission,
        p: Progress,
        onAcknowledged: (String?, String?, Long, String) -> Unit,
    ): DavResponse? {
        val remote = client.get(url)
        if (!remote.isSuccess) return remote
        if (!matchesEventIdentity(remote.body, event, p.zone)) return remote
        when (ownVersionAt(remote.body, event, p, op.targetCalendarId, path)) {
            // 远端就是本行在这个路径上一次结果不明的提交：交给 adoptSubmitted 按仍有效的提交记录常规确认
            is OwnVersion.Submitted -> return remote
            // 远端是本行在这个路径上的基线：有强 ETag 才以 If-Match 重推
            is OwnVersion.Baseline -> Unit
            null -> {
                // 核验源副本之前先确认用户没有改派 / 取消本次 MOVE：目标日历已变就不按旧目标处理
                val currentOp = outbox.get(event.id)
                if (currentOp == null || currentOp.opKind != OutboxOpKind.MOVE || currentOp.targetCalendarId != op.targetCalendarId) return remote
                when (val check = sourceCheck(op, remote.body, event, path, p)) {
                    // 源端读取暂时失败 / 永久失败已各自计入重试或错误
                    SourceCheck.Handled -> return null
                    // 源副本仍是已知版本（Known）：它与迁入路径上的正文整份相同，但这只是「源端没变」的证明，不是迁入路径属于本行的证明——
                    // 迁入路径上那份同身份资源可能是他端恰好同正文的独立资源，源端的状态不能替它签发覆盖许可；与分叉同样处理，快照取已核验的源副本
                    is SourceCheck.Known, is SourceCheck.Diverged -> {
                        // 同身份但正文分叉：迁入路径上是本事件的另一份版本（远端新增的组件 / 他端修改），不能以 If-Match 覆盖；
                        // 行落 ERROR 交用户处理。可还原快照取刚核验过的源副本 B 的正文（来源 href = B）——它是本行真正的远端副本；
                        // 快照只取与本行同身份的整份源资源：源路径上已是异物（UID 不同）时不把它发布成「可还原的远端版本」。
                        // 源副本已不在（404 / 410）或已被异物顶替时，迁入路径上这份同身份的正文就是本事件在服务器上仅存的版本：
                        // 以它作快照（来源 href = 迁入路径），不让唯一的远端版本在错误面板里无迹可寻
                        val source = when (check) {
                            is SourceCheck.Known -> check.source
                            is SourceCheck.Diverged -> check.source
                            SourceCheck.Handled -> null
                        }?.takeIf { it.isSuccess && matchesEventIdentity(it.body, event, p.zone) }
                        val sourceHref = when (check) {
                            is SourceCheck.Known -> check.sourceHref
                            is SourceCheck.Diverged -> check.sourceHref
                            SourceCheck.Handled -> null
                        }
                        permanentError(
                            event, "迁入路径上已有本事件的其它版本",
                            p,
                            SyncIssue(SyncPhase.PUSH, SyncIssueKind.PROTOCOL),
                            remote = source ?: remote, expectedTargetCalendarId = op.targetCalendarId,
                            remoteHref = if (source != null) sourceHref else path,
                            expectedOpKind = OutboxOpKind.MOVE,
                        )
                        return null
                    }
                }
            }
        }
        val etag = directStrongEtag(remote)
        if (etag == null) {
            // 条件写入的门槛：服务器没有在 GET 响应里给出强 ETag，不做 If-Match 覆盖；
            // 迁入路径上这份同身份的正文作为快照落 ERROR（来源 href = 迁入路径），源副本 B 原样保留，由用户决定保留哪一份
            permanentError(
                event, "迁入路径上已有本事件的其它版本（服务器未返回强 ETag，无法安全对账）", p,
                SyncIssue(SyncPhase.PUSH, SyncIssueKind.PROTOCOL),
                remote = remote, expectedTargetCalendarId = op.targetCalendarId, remoteHref = path,
                expectedOpKind = OutboxOpKind.MOVE,
            )
            return null
        }
        // 核验源副本期间（含 503 退避后的续推）用户可能已改派 / 取消本次 MOVE：目标日历或路径已变就不按旧目标写
        val stillCurrent = outbox.get(event.id)
        if (stillCurrent == null || stillCurrent.opKind != OutboxOpKind.MOVE || stillCurrent.targetCalendarId != op.targetCalendarId) return remote
        val resp = client.put(url, event.icalendarData, ifMatchEtag = etag)
        when {
            resp.isSuccess -> adoptSubmitted(event, path, url, submitted, p, expectedTargetCalendarId = op.targetCalendarId) { etag, directEtag, version, confirmedIcs ->
                onAcknowledged(etag, directEtag, version, confirmedIcs)
            }
            // 对账所依据的远端版本在 GET 与 PUT 之间又被改动：保留 MOVE 按退避重试，绝不转去删除源资源
            resp.code == HTTP_PRECONDITION_FAILED -> retry(op, httpIssue(SyncPhase.PUSH, resp.code).copy(retryable = true), p, expectedTargetCalendarId = op.targetCalendarId)
            // 条件写入被永久拒绝：行落 ERROR；此时未读取源副本，快照由清掉日历游标后的阶段 C 从绑定路径补齐
            resp.code in PERMANENT_CODES -> permanentError(
                event, httpIssue(SyncPhase.PUSH, resp.code).message, p, httpIssue(SyncPhase.PUSH, resp.code),
                expectedTargetCalendarId = op.targetCalendarId, expectedOpKind = OutboxOpKind.MOVE,
            )
            else -> retry(op, httpIssue(SyncPhase.PUSH, resp.code), p, expectedTargetCalendarId = op.targetCalendarId)
        }
        return null
    }

    private sealed interface SourceCheck {
        /** 源副本仍是已知版本（同身份、读取成功、强 ETag 等于 `oldEtag`、正文与迁入路径整份相同）。 */
        class Known(val source: DavResponse, val sourceHref: String) : SourceCheck

        /** 源副本不是已知版本（或已不在）：[source] 为本次已读到的源 GET 响应（404 / 410 时为 null），作为行落 ERROR 时的可还原快照。 */
        class Diverged(val source: DavResponse?, val sourceHref: String?) : SourceCheck
        object Handled : SourceCheck
    }

    /**
     * MOVE 步骤 1 对账前的源端核验：迁入路径上的副本是否只是「本 MOVE 迟早要删掉的源副本」的重复。
     * 只有源资源此刻仍是已知的那个版本（正文与迁入路径整份相同，且响应自带的强 ETag 等于 MOVE 记录的 `oldEtag`）才算重复：
     * 源已被他端改动（典型为新增分离例外）时，迁入路径上的副本可能承载着尚未迁入本地的新内容，不能以本地正文覆盖；
     * 源已不在（404 / 410）同样不能假定它只是重复。源端读取失败（含 5xx）只退避重试，不把暂时性读失败判成正文分叉或永久错误。
     * 版本核验要求 MOVE 记录的 `oldEtag` 与本次源响应自带的强 ETag 都存在且一致：缺任何一侧都无法证明源仍是已知版本（行没有已知 ETag、
     * 或服务器未在 GET 响应里给强 ETag），一律按分叉处理，绝不凭「两份远端正文相同」就授权覆盖。
     */
    private suspend fun sourceCheck(op: OutboxEntry, targetBody: String, event: Event, path: String, p: Progress): SourceCheck {
        val sourceHref = canonical(op.oldRemoteHref)?.takeIf { it != path }
        val sourceUrl = sourceHref?.let(::absolute) ?: return SourceCheck.Diverged(null, null)
        val source = client.get(sourceUrl)
        if (source.code == HTTP_NOT_FOUND || source.code == HTTP_GONE) return SourceCheck.Diverged(null, sourceHref)
        if (!source.isSuccess) {
            if (source.code in PERMANENT_CODES && source.code < 500) {
                permanentError(
                    event, httpIssue(SyncPhase.PUSH, source.code).message, p, httpIssue(SyncPhase.PUSH, source.code),
                    expectedTargetCalendarId = op.targetCalendarId,
                )
            } else {
                retry(op, httpIssue(SyncPhase.PUSH, source.code), p, expectedTargetCalendarId = op.targetCalendarId)
            }
            return SourceCheck.Handled
        }
        val knownVersion = op.oldEtag?.let { known -> directStrongEtag(source)?.let { it == EtagNormalizer.normalize(known) } } == true
        return if (knownVersion && sameResource(targetBody, source.body, event.uid, p.zone)) {
            SourceCheck.Known(source, sourceHref)
        } else {
            SourceCheck.Diverged(source, sourceHref)
        }
    }

    private suspend fun pushMove(op: OutboxEntry, event: Event, p: Progress, deferredMoveCleanups: MutableList<String>) {
        // 清理态（targetHref == null）：步骤 1 已完成，只做步骤 2 的旧资源删除
        if (op.targetHref != null) {
            val path = canonical(op.targetHref) ?: defaultPath(event, calendars.get(op.targetCalendarId))
                ?: return permanentError(event, "无法确定目标路径", p)
            val url = absolute(path) ?: return permanentError(event, "目标路径不在服务器源内", p)
            val submitted = outbox.beginPut(op, event, path) ?: return
            val resp = client.put(url, event.icalendarData, ifNoneMatchAny = true)
            // [confirmedIcs]：步骤 1 实际获确认的服务器正文（直接 PUT 即本次发出的正文；对账采纳时由 adoptSubmitted 给出），随确认写入提交记录
            fun handleStep1Ack(etag: String?, directEtag: String?, version: Long, confirmedIcs: String = event.icalendarData) {
                events.acknowledgeMoveStep1(
                    event.id, etag, path, version,
                    expectedTargetCalendarId = op.targetCalendarId, directResponseEtag = directEtag, confirmedIcs = confirmedIcs,
                )
            }
            when {
                resp.isSuccess -> {
                    when (val resolved = resolveVerifiedEtag(resp, url, event.icalendarData, event, p.zone)) {
                        is VerifiedEtag.Matched -> handleStep1Ack(resolved.etag, directStrongEtag(resp), event.updatedAtMs)
                        is VerifiedEtag.Unreachable -> {
                            val currentOp = outbox.get(event.id)
                            if (currentOp == null || currentOp.opKind != OutboxOpKind.MOVE || currentOp.targetCalendarId != op.targetCalendarId) {
                                handleStep1Ack(null, null, event.updatedAtMs)
                            } else {
                                return retry(op, httpIssue(SyncPhase.PUSH, resolved.code), p, expectedTargetCalendarId = op.targetCalendarId)
                            }
                        }
                        is VerifiedEtag.Mismatched -> {
                            val currentOp = outbox.get(event.id)
                            if (currentOp == null || currentOp.opKind != OutboxOpKind.MOVE || currentOp.targetCalendarId != op.targetCalendarId) {
                                handleStep1Ack(null, null, event.updatedAtMs)
                            } else {
                                val adopted = adoptSubmitted(event, path, url, submitted, p, expectedTargetCalendarId = op.targetCalendarId) { etag, directEtag, version, confirmedIcs ->
                                    handleStep1Ack(etag, directEtag, version, confirmedIcs)
                                }
                                if (!adopted) return
                            }
                        }
                    }
                }
                resp.code == HTTP_PRECONDITION_FAILED -> {
                    // 这次 PUT 被明确拒绝、没有落盘：它的正文不能当作「迁入路径上的资源是本行写的」的证据
                    // （同一正文若有更早一次结果不明的提交，那条记录不受影响，仍是证据）
                    outbox.rejectPutSubmission(event.id, submitted)
                    // 整份资源对账已确认目标正文（或已按错误 / 退避处理）⇒ 不再走常规提交对账；是否继续步骤 2 由下方重读后的行与 outbox 状态决定。
                    // 未接管时复用对账已取得的那次 GET 响应做常规确认，不为同一路径再发一次请求
                    reconcileMoveTarget(op, event, path, url, submitted, p) { etag, directEtag, version, confirmedIcs ->
                        handleStep1Ack(etag, directEtag, version, confirmedIcs)
                    }?.let { probed ->
                        val adopted = adoptSubmitted(event, path, url, submitted, p, expectedTargetCalendarId = op.targetCalendarId, preloaded = probed) { etag, directEtag, version, confirmedIcs ->
                            handleStep1Ack(etag, directEtag, version, confirmedIcs)
                        }
                        if (!adopted) return
                    }
                }
                resp.code in PERMANENT_CODES -> {
                    outbox.rejectPutSubmission(event.id, submitted)
                    return permanentError(
                        event, httpIssue(SyncPhase.PUSH, resp.code).message, p, httpIssue(SyncPhase.PUSH, resp.code),
                        expectedTargetCalendarId = op.targetCalendarId,
                    )
                }
                else -> return retry(op, httpIssue(SyncPhase.PUSH, resp.code), p, expectedTargetCalendarId = op.targetCalendarId)
            }
        }
        // 步骤 1 后重新读取：只有仍处于同一目标的仅清理态 MOVE（target_href == null）才进入步骤 2 删除源资源；
        // 若在途期间已转向其它日历（C），这里必须立刻退出，等下一轮向 C 推送
        val current = events.get(event.id) ?: return
        val currentOp = outbox.get(current.id) ?: return
        if (currentOp.opKind != OutboxOpKind.MOVE || !currentOp.isMoveCleanupOnly) return
        if (outbox.siblingTargetPutPending(current.id)) {
            // 分离例外共迁：同 UID 兄弟行在目标日历的写入尚未获确认（仍在排队 / 503 重试 / 412 落 ERROR）。
            // 暂缓步骤 2：不删源资源、不确认、不计退避；兄弟行获确认后（本轮稍后或下一轮）再清理，避免远端系列被撕裂到两个日历
            deferredMoveCleanups += current.id
            return
        }
        val newPath = canonical(current.remoteHref) ?: canonical(event.remoteHref) ?: return
        val newEtag = current.etag ?: event.etag
        val oldPath = canonical(currentOp.oldRemoteHref)
        val uploadedVersion = outbox.putSubmissionRecord(current.id)?.eventVersion ?: current.updatedAtMs
        suspend fun recoverPreemptedDelete(oldUrl: String): Boolean {
            if (oldPath == null || !events.wasMoveStep2Preempted(current.id, oldPath)) return false
            fun markInconclusive(issue: SyncIssue) {
                p.issues += issue
                val deferred = events.markPreemptedProbePending(
                    current.id, oldPath, newPath, issue.message, op.attemptCount + 1, clock() + backoffMillis(op.attemptCount),
                )
                if (deferred) p.pushRetrying++
            }
            val probe = try {
                client.get(oldUrl)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                markInconclusive(syncIssue(SyncPhase.PUSH, e))
                return true
            }
            if (probe.isSuccess && matchesEventIdentity(probe.body, current, p.zone)) {
                return true
            }
            if (probe.isSuccess && slotUncertain(probe.body, current, p.zone)) {
                // 源副本读到了但实例身份无法确认：它可能就是本行的槽位，不能确认步骤 2（否则阶段 C 会把这行当作已删除）；只退避，待下次探测
                markInconclusive(slotUnresolvedIssue)
                return true
            }
            if (probe.code == HTTP_NOT_FOUND || probe.code == HTTP_GONE || probe.isSuccess) {
                events.acknowledgeMoveStep2(current.id, newEtag, newPath, uploadedVersion, oldPath)
                return true
            }
            markInconclusive(httpIssue(SyncPhase.PUSH, probe.code))
            return true
        }
        suspend fun refuseCleanupAfterTargetChanged() {
            // 目标副本在源副本删除前已被改动：不删源（它可能是这一版本在服务器上唯一的副本），以源副本（同身份或身份无法确认时）作快照落 ERROR，
            // 仅清理态 MOVE 保留在 outbox，交用户处理；不给他端改动发布成「可还原的远端版本」的异物除外
            val source = oldPath.let(::absolute)?.let { sourceUrl ->
                try {
                    client.get(sourceUrl)
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    null
                }
            }
            val matched = source?.takeIf { it.isSuccess && (matchesEventIdentity(it.body, current, p.zone) || slotUncertain(it.body, current, p.zone)) }
            events.markError(
                current.id, "目标副本在源副本删除前已被改动，源副本未删除", matched?.body,
                matched?.header("ETag")?.let(EtagNormalizer::forStorage),
                replaceSnapshot = true, remoteHref = oldPath,
            )
            p.pushConflicts++
        }
        if (oldPath != null && oldPath != newPath) {
            if (op.targetHref == null) {
                // 仅清理态 MOVE 在重推/恢复前先核验目标副本仍存在于服务器：若他端已把 B 删掉或替换为异物，绝不删掉 A 上唯一副本
                val newUrl = absolute(newPath) ?: return permanentError(current, "目标路径不在服务器源内", p)
                val checkTarget = client.get(newUrl)
                when {
                    checkTarget.isSuccess && matchesEventIdentity(checkTarget.body, current, p.zone) -> {
                        // 目标副本仍在，但可能已不是本次清理所依据的那一份（步骤 1 之后、退避重试期间被他端改动）：
                        // 目标已换版时源副本的 412 回查授权不了删除（见 [targetHoldsAuthorizedVersion]），不删源、落冲突
                        if (!targetHoldsAuthorizedVersion(current, newPath, checkTarget, p)) {
                            refuseCleanupAfterTargetChanged()
                            return
                        }
                    }
                    checkTarget.isSuccess && slotUncertain(checkTarget.body, current, p.zone) ->
                        // 目标副本读到了但实例身份无法确认：不删源副本（它可能是本行唯一的另一份副本），也不退回重建，退避待定论
                        return retry(op, slotUnresolvedIssue, p, expectedTargetCalendarId = op.targetCalendarId)
                    checkTarget.code == HTTP_NOT_FOUND || checkTarget.code == HTTP_GONE || checkTarget.isSuccess -> {
                        // 目标副本已失：源副本仍在则整行退回源日历；源副本也已被他端删掉/顶替则两端皆无，直接在目标日历重建
                        val sourceUrl = absolute(oldPath) ?: return permanentError(current, "原路径不在服务器源内", p)
                        val source = client.get(sourceUrl)
                        when {
                            source.isSuccess && matchesEventIdentity(source.body, current, p.zone) -> {
                                events.recoverMissingCleanupTarget(current.id, oldPath, p.zone)
                                return
                            }
                            source.isSuccess && slotUncertain(source.body, current, p.zone) ->
                                // 源副本的身份无法确认：不能据此把行退回源日历，也不能在目标日历重建（源可能就是本行），退避待定论
                                return retry(op, slotUnresolvedIssue, p, expectedTargetCalendarId = op.targetCalendarId)
                            source.code == HTTP_NOT_FOUND || source.code == HTTP_GONE || source.isSuccess -> {
                                rescueTargetLostAfterSourceDeleted(current, newPath, oldPath, pathOccupied = checkTarget.isSuccess, p)
                                return
                            }
                            else -> return retry(op, httpIssue(SyncPhase.PUSH, source.code), p, expectedTargetCalendarId = op.targetCalendarId)
                        }
                    }
                    else -> return retry(op, httpIssue(SyncPhase.PUSH, checkTarget.code), p, expectedTargetCalendarId = op.targetCalendarId)
                }
            }
            val oldUrl = absolute(oldPath) ?: return permanentError(current, "原路径不在服务器源内", p)
            val step2 = try {
                deleteMovedSource(oldUrl, currentOp.oldEtag, current, authorizedTargetIcs(current, newPath), p.zone)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                if (recoverPreemptedDelete(oldUrl)) return
                throw e
            }
            when (step2) {
                is Step2.Done -> Unit
                is Step2.Conflict -> {
                    if (events.wasMoveStep2Preempted(current.id, oldPath)) {
                        // 身份无法确认的正文可能是本行的槽位：不确认步骤 2，按普通冲突落 ERROR
                        val missingOurSlot = step2.remoteIcs?.let {
                            !matchesEventIdentity(it, current, p.zone) && !slotUncertain(it, current, p.zone)
                        } ?: false
                        if (missingOurSlot) {
                            events.acknowledgeMoveStep2(current.id, newEtag, newPath, uploadedVersion, oldPath)
                        }
                        return
                    }
                    // 同身份的正文，或身份无法确认的正文（可能就是本行的槽位），都作为可还原快照保存；确定是异物的才不保存
                    val matchedRemote = step2.remoteIcs?.takeIf {
                        matchesEventIdentity(it, current, p.zone) || slotUncertain(it, current, p.zone)
                    }
                    events.markError(
                        current.id, step2.message, matchedRemote,
                        if (matchedRemote != null) step2.remoteEtag else null,
                        replaceSnapshot = true, remoteHref = oldPath,
                    )
                    if (step2.permanent) {
                        p.pushErrors++
                        p.issues += httpIssue(SyncPhase.PUSH, checkNotNull(step2.status)).copy(retryable = false)
                    } else {
                        // 仅清理态 MOVE 保留在 outbox：`pushOutbox` 跳过 ERROR 行，不会在用户处理前盲目重推；`ownedHrefs(源日历)`
                        // 仍把源资源计入，`pullCalendar` 不会把尚未清理的源端资源当作新事件重复拉回。用户「编辑后重试」时
                        // 同日历编辑经 `OutboxRepository.merge` 继续保持仅清理态 MOVE（换日历被 `SOURCE_CLEANUP_PENDING` 拒绝）。
                        p.pushConflicts++
                    }
                    return
                }
                is Step2.Retry -> {
                    if (recoverPreemptedDelete(oldUrl)) return
                    // 行已切换到新日历，outbox 为清理态：下轮只重做步骤 2
                    retry(op, httpIssue(SyncPhase.PUSH, step2.status), p, expectedTargetCalendarId = op.targetCalendarId)
                    return
                }
            }
        }
        if (oldPath != null && oldPath != newPath) {
            // 源副本已删除：确认前复核目标副本仍在，防「预检 200 → 源 DELETE 发出」之间目标被他端删去/顶替而双端丢光
            val targetUrl = absolute(newPath)
            if (targetUrl == null) {
                permanentError(current, "目标路径不在服务器源内", p, expectedTargetCalendarId = op.targetCalendarId)
                return
            }
            val verifyTarget = client.get(targetUrl)
            when {
                verifyTarget.isSuccess && matchesEventIdentity(verifyTarget.body, current, p.zone) -> Unit
                verifyTarget.isSuccess && slotUncertain(verifyTarget.body, current, p.zone) -> {
                    // 目标副本读到了但实例身份无法确认：不确认迁移，也不重建（它可能就是本行的槽位，重建会在服务器上留下重复副本）；
                    // 以它作可还原快照落 ERROR，由用户确认
                    permanentError(
                        current, "目标副本的实例身份无法确认，未确认迁移", p,
                        SyncIssue(SyncPhase.PUSH, SyncIssueKind.PROTOCOL),
                        remote = verifyTarget, expectedTargetCalendarId = op.targetCalendarId, remoteHref = newPath,
                    )
                    return
                }
                verifyTarget.code == HTTP_NOT_FOUND || verifyTarget.code == HTTP_GONE || verifyTarget.isSuccess -> {
                    p.pushed++
                    rescueTargetLostAfterSourceDeleted(current, newPath, oldPath, pathOccupied = verifyTarget.isSuccess, p)
                    return
                }
                else -> {
                    retry(op, httpIssue(SyncPhase.PUSH, verifyTarget.code), p, expectedTargetCalendarId = op.targetCalendarId)
                    return
                }
            }
            events.acknowledgeMoveStep2(current.id, newEtag, newPath, uploadedVersion, oldPath)
        } else {
            events.acknowledgePushed(current.id, newEtag, newPath, uploadedVersion)
        }
        p.pushed++
    }

    /**
     * MOVE 源副本已删除后目标副本已失（两端皆无，或目标路径已被异物顶替）：行退回 `NEW_LOCAL + CREATE(目标日历)`，
     * [pathOccupied] 为 true 时改用 `<uid>-<id>.ics` 避让；入队成功且仍为同一目标的 CREATE 则当场重推，不让「两端皆无」
     * 状态拖到下一轮。守卫不满足（行已被还原 / 改派等抢先切换）时什么都不做，交给下一轮按新状态处理。
     */
    private suspend fun rescueTargetLostAfterSourceDeleted(
        current: Event,
        newPath: String,
        oldPath: String,
        pathOccupied: Boolean,
        p: Progress,
    ) {
        if (!events.rescueTargetLostAfterSourceDeleted(current.id, oldPath, newPath, pathOccupied)) return
        val recreatedOp = outbox.get(current.id)
        val recreatedEvent = events.get(current.id)
        if (recreatedOp?.opKind == OutboxOpKind.CREATE && recreatedEvent != null) {
            pushCreate(recreatedOp, recreatedEvent, p)
        }
    }

    private sealed interface Step2 {
        object Done : Step2
        class Conflict(val message: String, val remoteIcs: String?, val remoteEtag: String?, val permanent: Boolean, val status: Int? = null) : Step2
        class Retry(val status: Int) : Step2
    }

    /**
     * MOVE 步骤 2 的删除授权所依据的目标副本正文：只认目标路径上**已获确认**的正文——步骤 1 的提交记录（PUT 实际发出并获服务器确认的正文，
     * 含对账采纳的 [DefaultSyncEngine.adoptSubmitted] 确认正文）；没有提交记录的旧状态只在该行本身 `CLEAN` 且仍绑定目标路径时取行正文。
     * 步骤 1 之后才产生的本地编辑从未到过目标副本：他端恰好把备份副本改成同样正文时，用这份未上传正文判定「备份与目标一致」会删掉
     * 他端改动在服务器上的唯一副本（目标副本仍是步骤 1 发出的旧正文）。缺证据时不授权，由调用方保留备份副本并落冲突。
     */
    private suspend fun authorizedTargetIcs(current: Event, newPath: String): String? =
        outbox.putSubmission(current.id)
            ?.takeIf { sameResourcePath(current.calendarId, it.href, newPath) }
            ?.ics
            ?: current.icalendarData.takeIf {
                current.syncStatus == SyncStatus.CLEAN && sameResourcePath(current.calendarId, current.remoteHref, newPath)
            }

    /**
     * 目标副本此刻是否仍持有本次源清理所依据的版本（[authorizedTargetIcs]）：有已获确认的目标正文时要求整份相同；
     * 没有已知正文时要求行上绑定的强 ETag 与目标这次响应自带的强 ETag 相同。
     * 步骤 1 之后、清理退避重试期间目标副本可能已被他端改成另一份正文：此时 [deleteMovedSource] 的 412 回查拿「步骤 1 提交的正文」与源副本比对，
     * 他端恰好把源副本也改成同一份正文时，这次删除会删掉该版本在服务器上的唯一副本。
     */
    private suspend fun targetHoldsAuthorizedVersion(current: Event, newPath: String, target: DavResponse, p: Progress): Boolean {
        if (!target.isSuccess) return false
        val authorized = authorizedTargetIcs(current, newPath)
        return if (authorized != null) {
            sameResource(target.body, authorized, current.uid, p.zone)
        } else {
            EtagNormalizer.sameStrong(current.etag, directStrongEtag(target))
        }
    }

    /**
     * MOVE 步骤 2：无 oldEtag 时先 GET 核验内容并取得强 ETag；412 时仅在资源内容与 [authorizedIcs]（目标路径上已获确认的正文，见 [authorizedTargetIcs]）
     * 相同时用重新取得的 ETag 重试一次，绝不发无 If-Match 裸 DELETE；没有授权正文时源资源的任何当前内容都不放行删除。
     */
    private suspend fun deleteMovedSource(oldUrl: String, oldEtag: String?, moved: Event, authorizedIcs: String?, zone: ZoneId): Step2 {
        suspend fun deleteAfterVerifiedGet(): Step2 {
            val remote = client.get(oldUrl)
            if (remote.isSuccess && authorizedIcs != null && sameResource(remote.body, authorizedIcs, moved.uid, zone)) {
                val etag = directStrongEtag(remote) ?: return Step2.Retry(HTTP_PRECONDITION_FAILED)
                val forced = client.delete(oldUrl, ifMatchEtag = etag)
                if (forced.isSuccess || forced.code == HTTP_NOT_FOUND || forced.code == HTTP_GONE) return Step2.Done
                if (forced.code in PERMANENT_CODES) {
                    return Step2.Conflict("原日历资源无法删除（HTTP ${forced.code}）", null, null, permanent = true, status = forced.code)
                }
                return Step2.Retry(forced.code)
            }
            if (remote.code == HTTP_NOT_FOUND || remote.code == HTTP_GONE) return Step2.Done
            if (!remote.isSuccess) return Step2.Retry(remote.code)
            return Step2.Conflict(
                message = "原日历资源已被修改，请在冲突面板处理",
                remoteIcs = remote.body.takeIf { remote.isSuccess },
                remoteEtag = remote.header("ETag")?.let(EtagNormalizer::forStorage),
                permanent = false,
            )
        }
        // 弱 ETag 不能升级成强 If-Match：先 GET 核验正文，与目标路径上已获确认的正文整份相同才用刚取得的强 ETag 删除
        val normalized = EtagNormalizer.strongToken(oldEtag) ?: return deleteAfterVerifiedGet()
        val del = client.delete(oldUrl, ifMatchEtag = normalized)
        if (del.isSuccess || del.code == HTTP_NOT_FOUND || del.code == HTTP_GONE) return Step2.Done
        if (del.code == HTTP_PRECONDITION_FAILED) return deleteAfterVerifiedGet()
        if (del.code in PERMANENT_CODES) {
            return Step2.Conflict("原日历资源无法删除（HTTP ${del.code}）", null, null, permanent = true, status = del.code)
        }
        return Step2.Retry(del.code)
    }

    private suspend fun pushDelete(op: OutboxEntry, event: Event, p: Progress, deferredMoveCleanups: MutableList<String>) {
        var probeGateOwner: Event? = null
        var probeGateHref: String? = null
        var probeGateUrl: String? = null
        var probeGateBody: String? = null
        if (event.deletedAtMs != null && event.syncStatus == SyncStatus.DELETED_LOCAL && op.targetHref != null) {
            val probeHref = canonical(op.targetHref)
            val owner = probeHref?.let { events.preemptedSourceOwner(event.uid, it) }
            val probeUrl = probeHref?.let(::absolute)
            if (owner == null || probeUrl == null) {
                events.clearDeleteProbeGate(event.id)
            } else {
                val probe = client.get(probeUrl)
                when {
                    probe.isSuccess && slotUncertain(probe.body, owner, p.zone) ->
                        // 源端探测读到了资源但实例身份无法确认：它可能就是还原行的槽位——不删备份墓碑、不救援、不定论，退避待下次探测
                        return retry(op, slotUnresolvedIssue, p, expectedTargetCalendarId = op.targetCalendarId)
                    probe.isSuccess && matchesEventIdentity(probe.body, owner, p.zone) -> {
                        probeGateOwner = owner
                        probeGateHref = probeHref
                        probeGateUrl = probeUrl
                        probeGateBody = probe.body
                    }
                    probe.code == HTTP_NOT_FOUND || probe.code == HTTP_GONE || probe.isSuccess -> {
                        // 源端已失（404/410）或被异物顶替（200 但非本事件）：删备份 B 之前先核验 B 是否仍是本事件的唯一副本，
                        // 绝不先 DELETE B 再依赖事后救回（其间任何网络抖动都会让事件在服务器上再无落脚点）
                        rescueWhenSourceLostBeforeBackupDelete(op, owner, event, probeHref, probe.isSuccess, p)
                        return
                    }
                    else -> return retry(op, httpIssue(SyncPhase.PUSH, probe.code), p, expectedTargetCalendarId = op.targetCalendarId)
                }
            }
        }
        if (outbox.siblingTargetPutPending(event.id)) {
            deferredMoveCleanups += event.id
            return
        }
        // MOVE 期间被删除：merge 已转为 DELETE，old_* 为原日历资源；需同时删除当前 href
        val targets = linkedMapOf<String, String?>()
        canonical(op.oldRemoteHref)?.let { targets[it] = op.oldEtag }
        canonical(event.remoteHref)?.let { if (it !in targets) targets[it] = event.etag }
        val submitted = outbox.putSubmission(event.id)
        submitted?.href?.let(::canonical)?.let { if (it !in targets) targets[it] = null }
        if (targets.isEmpty()) return permanentError(event, "无法确定要删除的远端路径", p)
        for ((path, etag) in targets) {
            val url = absolute(path) ?: continue
            fun skipForeignSpeculativeTarget(remote: DavResponse): Boolean {
                if (etag != null || submitted?.href != path || matchesEventIdentity(remote.body, event, p.zone)) return false
                val ownerCal = calendars.list().firstOrNull { ownsHref(it, path) }?.id ?: event.calendarId
                calendars.clearCalendarCursor(ownerCal)
                return true
            }
            // 行 / 操作记录上的 ETag 缺失或是弱校验：都不能带 If-Match，先 GET 核验（只认同一次 GET 响应自带的强 ETag）
            val expected = if (etag == null || EtagNormalizer.isWeak(etag)) {
                var verifiedEtag: String? = null
                var skipTarget = false
                for (attempt in 0..1) {
                    val remote = client.get(url)
                    if (remote.code == HTTP_NOT_FOUND || remote.code == HTTP_GONE) {
                        skipTarget = true
                        break
                    }
                    if (!remote.isSuccess) return retry(op, httpIssue(SyncPhase.PUSH, remote.code), p, expectedTargetCalendarId = op.targetCalendarId)
                    val matchesSubmitted = submitted?.href == path && sameResource(remote.body, submitted.ics, event.uid, p.zone)
                    // 备份墓碑（还原 / 回迁时为目标副本生成的 DELETE B）：行正文可能夹着从未上传的本地编辑，不能证明远端「没有他端修改」；
                    // 只有墓碑登记的已提交正文才授权删除。普通删除墓碑（行正文 = 用户删除前最后拉到的远端正文）仍可按正文比对
                    val mayCompareLocalText = probeGateOwner == null
                    if (!matchesSubmitted && !(mayCompareLocalText && sameResource(remote.body, event.icalendarData, event.uid, p.zone))) {
                        // 未获确认的试探性 PUT 墓碑若远端本就住着其它 UID 或其它槽位组件，跳过误删并清空所属日历游标
                        if (skipForeignSpeculativeTarget(remote)) {
                            skipTarget = true
                            break
                        }
                        return deleteConflict(event, path, remote, p, targets.size > 1)
                    }
                    // 仅采信与本次正文比对同一次 GET 响应自身携带的强 ETag，绝不额外发无正文的 PROPFIND getetag 避免两请求间隙异物顶替误删
                    verifiedEtag = directStrongEtag(remote)
                    if (verifiedEtag != null) break
                }
                if (skipTarget) continue
                verifiedEtag ?: return retry(op, SyncIssue(SyncPhase.PUSH, SyncIssueKind.PROTOCOL), p, expectedTargetCalendarId = op.targetCalendarId)
            } else etag
            val resp = client.delete(url, ifMatchEtag = EtagNormalizer.strongToken(expected) ?: return retry(op, SyncIssue(SyncPhase.PUSH, SyncIssueKind.PROTOCOL), p, expectedTargetCalendarId = op.targetCalendarId))
            if (resp.isSuccess || resp.code == HTTP_NOT_FOUND || resp.code == HTTP_GONE) continue
            when {
                resp.code == HTTP_PRECONDITION_FAILED -> {
                    val remote = client.get(url)
                    when {
                        remote.isSuccess -> {
                            if (skipForeignSpeculativeTarget(remote)) continue
                            return deleteConflict(event, path, remote, p, targets.size > 1)
                        }
                        remote.code == HTTP_NOT_FOUND || remote.code == HTTP_GONE -> Unit
                        remote.code in PERMANENT_CODES -> return permanentError(
                            event, httpIssue(SyncPhase.PUSH, remote.code).message, p, httpIssue(SyncPhase.PUSH, remote.code),
                            expectedTargetCalendarId = op.targetCalendarId,
                        )
                        else -> return retry(op, httpIssue(SyncPhase.PUSH, remote.code), p, expectedTargetCalendarId = op.targetCalendarId)
                    }
                }
                resp.code in PERMANENT_CODES -> {
                    val latest = outbox.get(event.id)
                    if (latest != null && latest.targetCalendarId != op.targetCalendarId) return
                    return permanentError(
                        event, httpIssue(SyncPhase.PUSH, resp.code).message, p, httpIssue(SyncPhase.PUSH, resp.code),
                        expectedTargetCalendarId = op.targetCalendarId,
                    )
                }
                else -> {
                    val latest = outbox.get(event.id)
                    if (latest != null && latest.targetCalendarId != op.targetCalendarId) return
                    return retry(op, httpIssue(SyncPhase.PUSH, resp.code), p, expectedTargetCalendarId = op.targetCalendarId)
                }
            }
        }
        if (probeGateOwner != null && probeGateHref != null && probeGateUrl != null) {
            // 备份 DELETE 成功或 404 后立即复核源端：防在「DELETE 前探测 200 → 备份 DELETE 发出」之间源端被他端删去而双端丢光
            val postProbe = client.get(probeGateUrl)
            when {
                postProbe.isSuccess && slotUncertain(postProbe.body, probeGateOwner, p.zone) ->
                    // 源端仍在但实例身份无法确认：可能就是还原行的槽位，不按「被异物顶替」救援重建（会在服务器上留下重复副本），退避待定论
                    return retry(op, slotUnresolvedIssue, p, expectedTargetCalendarId = op.targetCalendarId)
                postProbe.isSuccess && matchesEventIdentity(postProbe.body, probeGateOwner, p.zone) -> Unit
                postProbe.code == HTTP_NOT_FOUND || postProbe.code == HTTP_GONE || postProbe.isSuccess -> {
                    p.pushed++
                    // postProbe 200 且未通过上面的身份匹配 ⇒ 源路径已被异物顶替：重建时避让到 <uid>-<id>.ics
                    if (events.rescueRestoredAfterBackupDeleted(
                            probeGateOwner.id, event.id, probeGateHref, probeGateBody, p.zone, pathOccupied = postProbe.isSuccess,
                        )
                    ) {
                        val recreatedOp = outbox.get(probeGateOwner.id)
                        val recreatedEvent = events.get(probeGateOwner.id)
                        if (recreatedOp?.opKind == OutboxOpKind.CREATE && recreatedEvent != null) {
                            pushCreate(recreatedOp, recreatedEvent, p)
                        }
                    }
                    return
                }
                else -> return retry(op, httpIssue(SyncPhase.PUSH, postProbe.code), p, expectedTargetCalendarId = op.targetCalendarId)
            }
        }
        events.acknowledgePushed(event.id, null, event.remoteHref, event.updatedAtMs)
        p.pushed++
    }

    /**
     * 备份墓碑（DELETE B）首次探测发现源端 A 已失：404/410，或 200 但已被异物顶替（[sourceOccupied]）。
     * 删备份前先核验备份 B 是否仍是本事件：
     * - B 仍是本事件 ⇒ 撤回墓碑，改由还原行从 B 迁回 A（A 被占则目标改用本行专用备用路径），不删任何远端资源；
     *   其中只有 B 的正文与墓碑登记的**已提交**正文一致（没有他端未迁移的修改）才把本次 GET 的强 ETag 带给迁回状态作删除前置，
     *   否则沿用墓碑记录的已知 ETag（步骤 2 的 `DELETE` 将 412 并进入冲突面板，B 上远端新增的修改得以保留）；
     * - B 已不在（404/410，或 200 但是异物）⇒ 服务器上再无副本：删除已成事实的墓碑，把还原行转 `NEW_LOCAL + CREATE` 并当场重建
     *   （A 被占则走备用路径）；
     * - B 暂时不可读（503/断线等）⇒ 墓碑保持探测门禁并退避，下轮重探，不删任何远端资源。
     * [op] 为墓碑的 `DELETE` outbox（仅用于退避）；备份墓碑 `DELETE` 的首次探测与 UPDATE 失源救援（[rescueRehomedSource]）共用本流程。
     */
    private suspend fun rescueWhenSourceLostBeforeBackupDelete(
        op: OutboxEntry,
        owner: Event,
        tombstone: Event,
        probeHref: String,
        sourceOccupied: Boolean,
        p: Progress,
    ) {
        val backupHref = canonical(tombstone.remoteHref) ?: canonical(owner.remoteHref)
        val backup = backupHref?.let(::absolute)?.let { client.get(it) }
        if (backup != null && backup.isSuccess && matchesEventIdentity(backup.body, owner, p.zone)) {
            // 「B 未变」只能对照墓碑登记的**已提交**正文（sync_put_submissions 里 B 路径上的提交记录，见 applyCleanupRestore）：
            // 墓碑的行正文可能夹着从未上传过的本地编辑——另一客户端恰好把 B 改成同样内容时，它不是「没有他端修改」的证据，
            // 不能换来一个授权删除 B 的新 ETag。缺少提交记录 ⇒ 一律按「已变」处理：只沿用墓碑记录的已知 ETag，
            // 步骤 2 的 DELETE 将 412 并进入冲突面板，B 与它的分叉快照都得以保留
            val submitted = outbox.putSubmission(tombstone.id)?.takeIf { submittedHref ->
                submittedHref.href.let(::canonical) == backupHref?.let(::canonical)
            }
            val backupUnchanged = submitted != null && sameResource(backup.body, submitted.ics, owner.uid, p.zone)
            events.acknowledgeMoveStep2(
                owner.id, if (backupUnchanged) directStrongEtag(backup) ?: tombstone.etag else tombstone.etag,
                backupHref, owner.updatedAtMs, probeHref, targetPathOccupied = sourceOccupied,
            )
            return
        }
        if (backup != null && backup.isSuccess && slotUncertain(backup.body, owner, p.zone)) {
            // 备份读到了但实例身份无法确认：不能断定「B 已不在」而撤掉墓碑去重建（会在服务器上留下重复副本），墓碑保持门禁并退避
            retry(op, slotUnresolvedIssue, p, expectedTargetCalendarId = op.targetCalendarId)
            return
        }
        if (backup == null || backup.code == HTTP_NOT_FOUND || backup.code == HTTP_GONE || backup.isSuccess) {
            if (events.rescueRestoredAfterBackupDeleted(owner.id, tombstone.id, probeHref, null, p.zone, pathOccupied = sourceOccupied)) {
                val recreatedOp = outbox.get(owner.id)
                val recreatedEvent = events.get(owner.id)
                if (recreatedOp?.opKind == OutboxOpKind.CREATE && recreatedEvent != null) {
                    pushCreate(recreatedOp, recreatedEvent, p)
                }
            }
            return
        }
        retry(op, httpIssue(SyncPhase.PUSH, backup.code), p, expectedTargetCalendarId = op.targetCalendarId)
    }

    private fun deleteConflict(event: Event, path: String, remote: DavResponse, p: Progress, hasOtherTarget: Boolean) {
        events.markDeleteConflict(event, path, remote.body, EtagNormalizer.forStorage(remote.header("ETag")), hasOtherTarget)
        p.pushConflicts++
    }

    /** 仅采纳已提交的整个资源，避免同 UID 的旧内容被当作本次写入成功。 */
    private suspend fun adoptSubmitted(
        event: Event,
        path: String,
        url: String,
        submitted: PutSubmission,
        p: Progress,
        expectedTargetCalendarId: String? = null,
        preloaded: DavResponse? = null,
        onAdopt: (String?, String?, Long, String) -> Unit,
    ): Boolean {
        // [preloaded]：调用方（412 认领 / 对账）刚对同一路径做过的 GET 响应，直接复用，不再发第二次请求
        val remote = preloaded ?: client.get(url)
        if (!remote.isSuccess && remote.code !in setOf(HTTP_NOT_FOUND, HTTP_GONE)) throw SyncHttpException(remote.code)
        val version = when {
            remote.isSuccess && sameResource(remote.body, event.icalendarData, event.uid, p.zone) -> event.updatedAtMs
            remote.isSuccess && submitted.href == path && sameResource(remote.body, submitted.ics, event.uid, p.zone) -> submitted.eventVersion
            else -> null
        }
        if (version == null) {
            val currentOp = outbox.get(event.id)
            if (expectedTargetCalendarId != null && currentOp != null && currentOp.targetCalendarId != expectedTargetCalendarId) {
                return false
            }
            // 只把「非 MOVE 且主 UID 一致」的远端资源留作可还原版本：MOVE 的目标路径上可能是他人占用同路径的异物（UID 不一致），
            // 写入 conflict_remote_* 会在详情页误放开「还原远端版本」并以异物的 UID 改写本地行
            val restorable = remote.takeIf {
                it.isSuccess && currentOp?.opKind != OutboxOpKind.MOVE && mainUidOrNull(it.body, path, p.zone) == event.uid
            }
            if (remote.isSuccess && mainUidOrNull(remote.body, path, p.zone) != event.uid) {
                calendars.clearCalendarCursor(expectedTargetCalendarId ?: currentOp?.targetCalendarId ?: event.calendarId)
            }
            permanentError(
                event, "远端同路径资源 UID 不一致/不可读", p,
                SyncIssue(SyncPhase.PUSH, SyncIssueKind.PROTOCOL),
                restorable,
                expectedTargetCalendarId = expectedTargetCalendarId,
                remoteHref = path,
            )
            return false
        }
        // 获确认（被采纳）的服务器正文：远端就是本次提交时为那份提交，否则为当前本地正文；MOVE 步骤 1 把它随 href / 版本写进提交记录
        val confirmedIcs = if (version == submitted.eventVersion) submitted.ics else event.icalendarData
        val resolvedEtag = directStrongEtag(remote) ?: when (val verified = resolveVerifiedEtag(remote, url, confirmedIcs, event, p.zone)) {
            is VerifiedEtag.Matched -> verified.etag
            is VerifiedEtag.Unreachable -> {
                val currentOp = outbox.get(event.id)
                if (currentOp == null || (expectedTargetCalendarId != null && currentOp.targetCalendarId != expectedTargetCalendarId)) {
                    onAdopt(null, null, version, confirmedIcs)
                    return true
                }
                retry(currentOp, httpIssue(SyncPhase.PUSH, verified.code), p, expectedTargetCalendarId = expectedTargetCalendarId)
                return false
            }
            is VerifiedEtag.Mismatched -> {
                val currentOp = outbox.get(event.id)
                if (currentOp == null || (expectedTargetCalendarId != null && currentOp.targetCalendarId != expectedTargetCalendarId)) {
                    onAdopt(null, null, version, confirmedIcs)
                    return true
                }
                val mismatched = verified.remote
                val restorable = mismatched?.takeIf {
                    it.isSuccess && currentOp.opKind != OutboxOpKind.MOVE && matchesEventIdentity(it.body, event, p.zone)
                }
                if (mismatched != null && mismatched.isSuccess && !matchesEventIdentity(mismatched.body, event, p.zone)) {
                    calendars.clearCalendarCursor(expectedTargetCalendarId ?: currentOp.targetCalendarId)
                }
                permanentError(
                    event, "远端同路径资源 UID 不一致/不可读", p,
                    SyncIssue(SyncPhase.PUSH, SyncIssueKind.PROTOCOL),
                    restorable,
                    expectedTargetCalendarId = expectedTargetCalendarId,
                    remoteHref = path,
                )
                return false
            }
        }
        // 只将同一份已验证正文的 GET 响应自身的强 ETag 作为 directResponseEtag（不采信额外 PROPFIND 的结果）
        onAdopt(resolvedEtag, if (remote.isSuccess) directStrongEtag(remote) else null, version, confirmedIcs)
        return true
    }

    /** 永久错误：同一事务内条件校验目标仍未改派后置 ERROR 并移除 outbox。 */
    private fun permanentError(
        event: Event,
        message: String,
        p: Progress,
        issue: SyncIssue = SyncIssue(SyncPhase.PUSH, SyncIssueKind.INVALID_TARGET),
        remote: DavResponse? = null,
        expectedTargetCalendarId: String? = null,
        remoteHref: String? = null,
        expectedOpKind: OutboxOpKind? = null,
    ) {
        val applied = events.markPermanentPushError(
            event.id, message, remote?.takeIf { it.isSuccess }?.body, remote?.header("ETag")?.let(EtagNormalizer::forStorage),
            expectedTargetCalendarId, remoteHref, expectedOpKind,
            expectedEvent = event,
        )
        if (!applied) return
        p.pushErrors++
        p.issues += issue.copy(retryable = false)
        // 未带远端正文落 ERROR（如 MOVE 对账读取源端失败后仍未取得快照、其它无快照的永久错误）：行此刻在服务器上的正文还没存成可还原快照，
        // 而远端 ETag 未变时常规拉取会按 ctag 跳过。清掉相关日历游标，让同轮阶段 C 全量拉取，
        // 由 `upsertFromRemote` 按「出错行远端正文不同 ⇒ 只存快照、相同 ⇒ 清错」补齐（本地正文不会被覆盖）。
        // UPDATE 被永久拒绝与 MOVE 对账判分叉这两条路径已在落 ERROR 前直接存入已读到的正文（分别是绑定路径与源副本），不走此补救
        if (remote == null) calendars.clearCalendarCursor(expectedTargetCalendarId ?: event.calendarId)
    }

    private fun retry(op: OutboxEntry, issue: SyncIssue, p: Progress, expectedTargetCalendarId: String? = null) {
        p.issues += issue
        try {
            val next = if (issue.retryable) clock() + backoffMillis(op.attemptCount) else clock()
            val updated = outbox.recordFailure(op.eventId, issue.message, op.attemptCount + 1, next, expectedTargetCalendarId)
            if (updated && issue.retryable) p.pushRetrying++
        } catch (e: Exception) {
            p.issues += syncIssue(SyncPhase.PUSH, e)
        }
    }

    /** outbox 目标路径（规范化）；CREATE 缺省回退 `<日历路径>/<uid>.ics`。 */
    private fun targetPath(op: OutboxEntry, event: Event): String? =
        canonical(op.targetHref) ?: defaultPath(event, calendars.get(op.targetCalendarId))

    private fun defaultPath(event: Event, calendar: Calendar? = calendars.get(event.calendarId)): String? {
        val base = canonical(calendar?.remoteUrl) ?: return null
        return HrefNormalizer.canonicalizeSegmentPath(origin, base, "${event.uid}.ics")
    }

    // ---------------------------------------------------------------------------------------------
    // Phase C：拉取
    // ---------------------------------------------------------------------------------------------

    private suspend fun pullCalendars(forceFullPull: Boolean, p: Progress) {
        val list = try {
            calendars.list()
        } catch (e: Exception) {
            p.issues += syncIssue(SyncPhase.PULL, e)
            return
        }
        for (cal in list) {
            p.pulls += try {
                pullCalendar(cal, forceFullPull, p)
            } catch (e: Exception) {
                p.issues += syncIssue(SyncPhase.PULL, e)
                PullResult.FAILED
            }
        }
    }

    private enum class PullResult { PULLED, VERIFIED_UNCHANGED, FAILED, INVALID_TARGET }

    private suspend fun pullCalendar(cal: Calendar, forceFullPull: Boolean, p: Progress): PullResult {
        val collectionPath = canonical(cal.remoteUrl)?.let { it.trimEnd('/') + "/" }
        val url = collectionPath?.let { HrefNormalizer.toUrl(origin, it) }
        if (collectionPath == null || url == null) {
            p.issues += SyncIssue(SyncPhase.PULL, SyncIssueKind.INVALID_TARGET)
            return PullResult.INVALID_TARGET
        }

        // Depth 0 读取 ctag + sync-token：ctag 未变，且（支持 sync-token 时）token 也未变，才允许跳过；
        // 时间窗退回路径没有 token，只能依赖 ctag。
        val meta = client.propfind(url, 0, PROPFIND_CTAG)
        if (meta.code == 401 || meta.code == 407) throw SyncHttpException(meta.code)
        val remote = meta.takeIf { it.isSuccess }?.let {
            SyncDavReader.readMeta(it.body, it.finalUrl ?: url, collectionPath)
        }
        val remoteCtag = remote?.ctag
        val remoteToken = remote?.token
        val ctagUnchanged = remoteCtag != null && remoteCtag == cal.ctag
        val tokenUnchanged = !cal.supportsSyncToken || (remoteToken != null && remoteToken == cal.syncToken)
        if (!forceFullPull && ctagUnchanged && tokenUnchanged) {
            p.skippedByCtag++
            return PullResult.VERIFIED_UNCHANGED
        }

        var syncSupported = cal.supportsSyncToken
        var outcome: PullOutcome? = null
        val owned = ownedHrefs(cal.id)
        val previousIssues = p.issues.size
        if (cal.supportsSyncToken || forceFullPull) {
            try {
                outcome = pullViaSyncCollection(cal, collectionPath, url, forceFullPull, owned, p)
                syncSupported = true
            } catch (e: SyncCollectionUnsupported) {
                syncSupported = false // 405/501：退回 calendar-query 时间窗
            }
        }
        if (outcome == null) outcome = pullViaCalendarQuery(cal, collectionPath, url, owned, p)
        if (p.issues.size != previousIssues) return PullResult.FAILED

        val fresh = calendars.get(cal.id) ?: return PullResult.FAILED
        // 在单一 SqlTx 锁内原子复查并写入游标：绝不在判定 cursorInvalidated / releasedOwned 之后、写入之前被并发还原插入覆盖。
        calendars.updateRemoteMeta(
            id = fresh.id,
            displayName = fresh.displayName,
            remoteColor = fresh.remoteColor,
            remoteReadonly = fresh.remoteReadonly,
            supportsSyncToken = syncSupported,
            ctag = remoteCtag ?: fresh.ctag,
            // 时间窗退回：不保留任何 sync-token，避免下次误以为可增量续传
            syncToken = if (syncSupported) outcome.token ?: remoteToken ?: fresh.syncToken else null,
            keepCursorResetIf = {
                val lockedCal = calendars.get(cal.id)
                val cursorInvalidated = lockedCal == null || lockedCal.ctag != cal.ctag || (!outcome.tokenCleared && lockedCal.syncToken != cal.syncToken)
                val releasedOwned = (owned - ownedHrefs(cal.id)).isNotEmpty()
                cursorInvalidated || releasedOwned || hasPendingDeleteProbe(cal)
            },
        )
        p.pulledCalendars++
        return PullResult.PULLED
    }

    private class PullOutcome(val token: String?, val tokenCleared: Boolean = false)

    private class SyncCollectionUnsupported(val code: Int) : Exception("HTTP $code")

    /** `REPORT sync-collection` 分页拉取；token 失效（403/409/412）⇒ 清 token 立即全量重拉。 */
    private suspend fun pullViaSyncCollection(
        cal: Calendar,
        collectionPath: String,
        url: String,
        forceFullPull: Boolean,
        owned: Set<String>,
        p: Progress,
    ): PullOutcome {
        var token = if (forceFullPull) null else cal.syncToken
        var tokenCleared = forceFullPull && cal.syncToken != null
        var full = token == null
        val seen = mutableSetOf<String>()
        var lastToken: String? = null
        var pages = 0
        val previousIssues = p.issues.size
        val batches = mutableListOf<Pair<String, List<SyncDavItem>>>()
        while (true) {
            var resp = client.report(url, syncCollectionBody(token), 1)
            if (token != null && resp.code in SYNC_TOKEN_INVALID) {
                calendars.clearSyncToken(cal.id)
                tokenCleared = true
                token = null
                full = true
                seen.clear()
                batches.clear()
                resp = client.report(url, syncCollectionBody(null), 1)
            }
            if (resp.code == HTTP_METHOD_NOT_ALLOWED || resp.code == HTTP_NOT_IMPLEMENTED) throw SyncCollectionUnsupported(resp.code)
            if (!resp.isSuccess) throw SyncHttpException(resp.code)
            val page = SyncDavReader.readReport(resp.body)
            batches += (resp.finalUrl ?: url) to page.items
            val pageToken = page.token
            if (pageToken != null) lastToken = pageToken
            if (!hasUnreachableCollection(page.items, resp.finalUrl ?: url, collectionPath)) break
            if (pageToken == null || pageToken == token || ++pages >= MAX_PAGES) throw SyncProtocolException()
            token = pageToken
        }
        // 全部页面读完再落库：路径身份要先看完整结果——同一规范路径上出现多种写法时，这些路径只按字面匹配（见 [sharedPathKeysOf]）
        val shared = events.markSharedPaths(cal.id, sharedPathKeysOf(batches))
        for ((landingUrl, items) in batches) processItems(cal, collectionPath, landingUrl, items, seen, owned, p, shared)
        if (full && p.issues.size == previousIssues) reconcile(cal, seen + owned, null, p, shared)
        return PullOutcome(lastToken, tokenCleared)
    }

    /** 退回路径：`REPORT calendar-query` 时间窗（过去 180 天 ~ 未来 365 天），结果按窗口对账。 */
    private suspend fun pullViaCalendarQuery(cal: Calendar, collectionPath: String, url: String, owned: Set<String>, p: Progress): PullOutcome {
        val now = clock()
        val windowStart = now - RANGE_PAST_DAYS * DAY_MS
        val windowEnd = now + RANGE_FUTURE_DAYS * DAY_MS
        val resp = client.report(url, calendarQueryBody(windowStart, windowEnd), 1)
        if (!resp.isSuccess) throw SyncHttpException(resp.code)
        val seen = mutableSetOf<String>()
        val previousIssues = p.issues.size
        val landingUrl = resp.finalUrl ?: url
        val items = SyncDavReader.readReport(resp.body).items
        val shared = events.markSharedPaths(cal.id, sharedPathKeysOf(listOf(landingUrl to items)))
        if (processItems(cal, collectionPath, landingUrl, items, seen, owned, p, shared)) {
            throw SyncProtocolException()
        }
        if (p.issues.size == previousIssues) reconcile(cal, seen + owned, windowStart..windowEnd, p, shared)
        return PullOutcome(null)
    }

    /** 集合自身报了 5xx（分页未完 / 截断）：本页之后还有结果。 */
    private fun hasUnreachableCollection(items: List<SyncDavItem>, landingUrl: String, collectionPath: String): Boolean = items.any { item ->
        val href = try {
            HrefNormalizer.canonicalize(item.href, landingUrl)
        } catch (e: Exception) {
            null
        } ?: return@any false
        isCollectionHref(href, collectionPath) && (item.statusCode ?: HTTP_OK) >= 500
    }

    /**
     * 同一次拉取里服务器用多种等价写法报回同一规范路径上的多个**现存**资源（如 `custom.ics` 与 `%63ustom.ics` 各一份）的规范路径：
     * 它把等价路径当成不同资源，这些路径上的行各自成行、互不覆盖，不按等价路径合并。
     * 只统计带正文的成功条目（2xx / 未给状态）：一条写法报 404 / 410（已删）或 5xx（失败）不说明那条路径上另有一份资源。
     */
    private fun sharedPathKeysOf(batches: List<Pair<String, List<SyncDavItem>>>): Set<String> = batches
        .flatMap { (landingUrl, items) ->
            items
                .filter { it.statusCode == null || it.statusCode in 200..299 }
                .map { HrefNormalizer.canonicalize(it.href, landingUrl) ?: it.href }
        }
        .groupBy { EventRepository.canonicalPathForCompare(it) ?: it }
        .filterValues { hrefs -> hrefs.distinct().size > 1 }
        .keys

    /** 处理一页多状态响应；返回服务器是否还有更多结果（集合自身 5xx 状态）。 */
    private suspend fun processItems(
        cal: Calendar,
        collectionPath: String,
        landingUrl: String,
        items: List<SyncDavItem>,
        seen: MutableSet<String>,
        owned: Set<String>,
        p: Progress,
        // 服务器已证明区分多种等价写法的规范路径（[sharedPathKeysOf]）：这些路径上的行只按字面路径匹配
        shared: Set<String>,
    ): Boolean {
        var more = false
        // 路径身份按等价写法归一（未保留字符的百分号编码等）：服务器换一种拼写报回在途操作涉及的资源时仍是同一条资源；
        // 服务器区分多种写法的路径例外（[shared]）：那里的另一种写法是另一份资源，在途资源也只按字面拼写认
        val ownedKeys = owned.mapNotNull(EventRepository::canonicalPathForCompare).toSet()
        for (item in items) {
            try {
                val href = HrefNormalizer.canonicalize(item.href, landingUrl) ?: throw SyncProtocolException()
                if (isCollectionHref(href, collectionPath)) {
                    if ((item.statusCode ?: HTTP_OK) >= 500) more = true
                    else item.statusCode?.takeUnless { it in 200..299 }?.let { throw SyncHttpException(it) }
                    continue
                }
                val key = EventRepository.canonicalPathForCompare(href) ?: href
                if (if (key in shared) href in owned else key in ownedKeys) {
                    seen += if (key in shared) href else key
                    continue
                }
                if (item.statusCode == HTTP_NOT_FOUND || item.statusCode == HTTP_GONE) {
                    removeRemoteDeleted(cal, href, p)
                    continue
                }
                item.statusCode?.takeUnless { it in 200..299 }?.let { throw SyncHttpException(it) }
                // 区分多种写法的路径按字面记入 seen（成员对账只认字面拼写）；其余按等价写法归一
                seen += if (key in shared) href else key
                upsertRemoteItem(cal, href, item, p)
            } catch (e: Exception) {
                p.issues += syncIssue(SyncPhase.PULL, e)
            }
        }
        return more
    }

    /**
     * 待推送操作涉及的资源 href（CREATE / MOVE 的目标、UPDATE / DELETE 的对象）：拉取阶段跳过这些资源，
     * 让 Phase B 通过 412 回查自愈，避免把「PUT 已成功但响应丢失」误判为冲突。
     * 步骤 1 失败（412 / 403 等）落为 ERROR 的跨日历 MOVE 残留（outbox 已移除）不再计入：其 `remote_href` 仍是源日历的旧资源，
     * 全量拉取时该资源由落库入口匹配回这条出错行、只作快照（不插成源日历的新行，也不把出错行清成 CLEAN、丢掉待处理的移动意图）。
     */
    private fun ownsHref(cal: Calendar, href: String): Boolean {
        val collectionPath = canonical(cal.remoteUrl)?.let { it.trimEnd('/') + "/" } ?: return false
        return href.startsWith(collectionPath)
    }

    private fun hasPendingDeleteProbe(cal: Calendar): Boolean =
        outbox.listAll().any { entry ->
            if (entry.opKind != OutboxOpKind.DELETE || entry.targetHref == null) return@any false
            val row = events.get(entry.eventId) ?: return@any false
            row.deletedAtMs != null && (row.syncStatus == SyncStatus.DELETED_LOCAL || row.syncStatus == SyncStatus.ERROR) &&
                canonical(entry.targetHref)?.let { ownsHref(cal, it) } == true
        }

    private fun ownedHrefs(calendarId: String): Set<String> {
        val result = mutableSetOf<String>()
        val targetCal = calendars.get(calendarId)
        for (entry in outbox.listAll()) {
            val event = events.get(entry.eventId) ?: continue
            if (entry.opKind == OutboxOpKind.DELETE && event.deletedAtMs != null && entry.targetHref != null) {
                canonical(entry.targetHref)?.let { probeHref ->
                    if (targetCal != null && ownsHref(targetCal, probeHref)) result += probeHref
                }
            }
            if (entry.targetCalendarId == calendarId) {
                // CREATE：预期的新资源路径；DELETE：MOVE 中途被删除时旧日历资源（旧资源在 old_remote_href）
                val expected = when {
                    entry.opKind == OutboxOpKind.DELETE -> entry.oldRemoteHref
                    entry.targetHref != null -> entry.targetHref
                    entry.opKind == OutboxOpKind.CREATE -> defaultPath(event, targetCal)
                    else -> null
                }
                canonical(expected)?.let(result::add)
            }
            if (entry.oldCalendarId == calendarId) canonical(entry.oldRemoteHref)?.let(result::add)
            if (event.calendarId == calendarId) {
                canonical(event.remoteHref)?.let(result::add)
                canonical(outbox.putSubmissionRecord(entry.eventId)?.href)?.let(result::add)
            }
        }
        return result
    }

    private fun isCollectionHref(href: String, collectionPath: String): Boolean =
        HrefNormalizer.same(href, collectionPath) || HrefNormalizer.same("$href/", collectionPath)

    private fun removeRemoteDeleted(cal: Calendar, href: String, p: Progress) {
        if (events.getByHref(cal.id, href) == null) return
        if (events.markDeletedRemote(cal.id, href)) p.pulledConflicts++ else p.pulledDeleted++
    }

    private suspend fun upsertRemoteItem(cal: Calendar, href: String, item: SyncDavItem, p: Progress) {
        var ics = item.calendarData?.takeIf { it.isNotBlank() }
        var etag = EtagNormalizer.forStorage(item.etag)
        if (ics == null) {
            // 服务器未内联 calendar-data：逐条 GET
            val url = absolute(href) ?: return
            val resp = client.get(url)
            if (!resp.isSuccess) throw SyncHttpException(resp.code)
            ics = resp.body
            // 正文取自这次 GET：校验值也只认这次 GET 自己带的 ETag。报告里的标签只属于报告那一刻的资源，不与另一次响应的正文拼接——
            // 否则本地编辑后会拿着它条件覆盖一份从未读到的版本；GET 没带标签就留空，推送时按无标签路径重新取证
            etag = EtagNormalizer.forStorage(resp.header("ETag"))
        }
        val uid = mainUid(ics, href, p.zone) ?: return
        when (events.upsertFromRemote(cal.id, uid, href, etag, ics, p.zone)) {
            is RemoteUpsertResult.Inserted -> p.pulledInserted++
            is RemoteUpsertResult.UpdatedClean -> p.pulledUpdated++
            is RemoteUpsertResult.MarkedConflict -> p.pulledConflicts++
            is RemoteUpsertResult.SkippedDirty, is RemoteUpsertResult.Unchanged -> Unit
        }
    }

    /** 主 VEVENT（无 RECURRENCE-ID）的 UID；解析失败记错误并返回 null，无 UID 时退回 href 末段。 */
    private fun mainUid(ics: String, href: String, zone: ZoneId): String? {
        val parsed = try {
            icsEditor.parse(ics, zone)
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            throw SyncProtocolException()
        }
        if (parsed.events.isEmpty()) return null // 非 VEVENT 资源（如 VTODO）
        return parsed.events.firstOrNull { it.recurrenceId == null }?.uid?.takeIf { it.isNotBlank() }
            ?: parsed.events.firstOrNull()?.uid?.takeIf { it.isNotBlank() }
            ?: href.trimEnd('/').substringAfterLast('/').removeSuffix(".ics")
    }

    /** 同 [mainUid]，但解析失败按「无法确认 UID」返回 null，不抛出。 */
    private fun mainUidOrNull(ics: String, href: String, zone: ZoneId): String? =
        try {
            mainUid(ics, href, zone)
        } catch (e: SyncProtocolException) {
            null
        }

    /**
     * 全量对账：CLEAN 且远端已不存在的行删除。[window] 非空（时间窗退回路径）时只处理与窗口重叠的行，
     * 且不动重复事件（其首次发生的结束时间可能早于窗口）。
     */
    private fun reconcile(
        cal: Calendar,
        seen: Set<String>,
        window: LongRange?,
        p: Progress,
        // 服务器区分多种等价写法的规范路径（[sharedPathKeysOf]）：那里的行只有字面拼写出现在 [seen] 里才算仍然存在
        shared: Set<String> = emptySet(),
    ) {
        // [seen] 含本次报回的资源与在途操作涉及的资源（owned），一律按等价路径写法归一后比较
        val seenKeys = seen.mapNotNull(EventRepository::canonicalPathForCompare).toSet()
        for (row in events.listByCalendar(cal.id, includeDeleted = true)) {
            if (row.syncStatus != SyncStatus.CLEAN || row.remoteHref == null) continue
            val href = canonical(row.remoteHref) ?: continue
            val key = EventRepository.canonicalPathForCompare(href) ?: href
            if (if (key in shared) href in seen else key in seenKeys) continue
            if (window != null) {
                if (row.rrule != null || row.hasRdate) continue
                val currentIndex = if (row.isFloating || row.isAllDay) {
                    // 本地索引可能来自换区前。无法重建时保留该资源。
                    try {
                        icsEditor.index(row.icalendarData, row.uid, p.zone)
                    } catch (e: Exception) {
                        if (e is CancellationException) throw e
                        continue
                    }
                } else null
                val start = currentIndex?.startEpochMs ?: row.startEpochMs
                val end = currentIndex?.endEpochMs ?: row.endEpochMs
                if (end < window.first || start > window.last) continue
            }
            if (events.markDeletedRemote(cal.id, href, row.uid)) p.pulledConflicts++ else p.pulledDeleted++
        }
    }

    // ---------------------------------------------------------------------------------------------
    // 工具
    // ---------------------------------------------------------------------------------------------

    private sealed interface VerifiedEtag {
        data class Matched(val etag: String?) : VerifiedEtag
        data class Unreachable(val code: Int) : VerifiedEtag
        data class Mismatched(val remote: DavResponse?) : VerifiedEtag
    }

    /**
     * 校验某段 ICS 中是否真实存在与 [event] 同 `(uid, recurrenceId)` 的 VEVENT 槽位（不回退分离例外或 href 猜 UID）。
     * 分离例外按解析后的实际槽位比较（`IcsEditor.sameRecurrenceSlot`）：`RECURRENCE-ID` 字面相同而 `TZID` 不同的是另一个实例，
     * 它的正文不是本行在远端的副本，不能用来做对账快照 / 备份核验 / 失源探测的依据。
     */
    /**
     * 远端正文与本行的槽位身份**无法确认**（[IcsEditor.slotUncertain]）：典型为 `RECURRENCE-ID` / `DTSTART` 带一个无法严格解释的 `TZID`
     * （未知的区名没有声明，或资源内的声明是季节性的）。此时它既可能是本行的副本，也可能是另一个实例：
     * 各调用点一律不放行覆盖 / 删除 / 确认 / 重建，也不把它当异物去救援——退避重试，或以它作可还原快照落 ERROR（还原入口接受无法确认的快照）。
     */
    private fun slotUncertain(remoteIcs: String, event: Event, zone: ZoneId): Boolean =
        event.recurrenceId != null && icsEditor.slotUncertain(event.icalendarData, remoteIcs, event.uid, event.recurrenceId, zone)

    /** 槽位身份无法确认时的退避：稍后重新探测，不计为永久错误。 */
    private val slotUnresolvedIssue = SyncIssue(SyncPhase.PUSH, SyncIssueKind.SERVER)

    private fun matchesEventIdentity(ics: String, event: Event, zone: ZoneId): Boolean =
        try {
            if (event.recurrenceId == null) {
                icsEditor.containsEventSlot(ics, event.uid, null, zone)
            } else {
                icsEditor.sameRecurrenceSlot(event.icalendarData, ics, event.uid, event.recurrenceId, zone)
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            false
        }

    /**
     * PUT 2xx 的校验值只认同一次响应内部的绑定（强弱皆按原样保存，`EtagNormalizer.forStorage`）：
     * 响应自带 ETag 时直接保存；没有时 GET 一次，正文仍是 [expectedIcs] 才保存 GET 自带的 ETag；GET 也没带时再 PROPFIND 一次，
     * 标签与正文同属这一份响应且正文相符才保存；PROPFIND 不带正文时再 GET 一次，前后两次 GET 的正文都是 [expectedIcs] 才采信 PROPFIND 的标签。
     * 绝不把一次响应里的标签与未经核对的正文拼接，也不在正文对不上时返回任何标签；
     * 最后一次读取必须是读到了正文并核对过的那一次：之后（或之间）目标被顶替时按分叉处理，不带着「已确认」的结论进入下一步。
     */
    private suspend fun resolveVerifiedEtag(
        resp: DavResponse,
        url: String,
        expectedIcs: String,
        event: Event,
        zone: ZoneId,
    ): VerifiedEtag {
        EtagNormalizer.forStorage(resp.header("ETag"))?.let { return VerifiedEtag.Matched(it) }
        val remote = client.get(url)
        if (!remote.isSuccess) {
            return if (remote.code == HTTP_NOT_FOUND || remote.code == HTTP_GONE) {
                VerifiedEtag.Mismatched(null)
            } else {
                VerifiedEtag.Unreachable(remote.code)
            }
        }
        if (!sameResource(remote.body, expectedIcs, event.uid, zone)) {
            return VerifiedEtag.Mismatched(remote)
        }
        EtagNormalizer.forStorage(remote.header("ETag"))?.let { return VerifiedEtag.Matched(it) }
        val listed = propfindEtagWithBody(url) ?: return VerifiedEtag.Matched(null)
        val (listedTag, listedBody) = listed
        if (listedBody != null) {
            // 标签与正文同属这一份 PROPFIND 响应：正文相符才连同标签一起采信，是别的正文说明 GET 之后目标已被顶替
            return if (sameResource(listedBody, expectedIcs, event.uid, zone)) {
                VerifiedEtag.Matched(EtagNormalizer.forStorage(listedTag))
            } else {
                VerifiedEtag.Mismatched(null)
            }
        }
        // 服务器在 PROPFIND 里只给标签、不带正文：只凭这一次响应无法确认标签属于哪份正文，更不能带着「已确认」的结论去删源资源。
        // PROPFIND 之后再 GET 一次并以这次读到的正文为准：前后两次 GET 的正文都是提交的那份 ⇒ 这期间目标没有被替换，
        // PROPFIND 的标签属于这份正文；读到的已是别的正文 / 目标已不在 ⇒ 按「GET 之后目标又被顶替」处理
        val again = client.get(url)
        if (!again.isSuccess) {
            return if (again.code == HTTP_NOT_FOUND || again.code == HTTP_GONE) VerifiedEtag.Mismatched(null) else VerifiedEtag.Unreachable(again.code)
        }
        if (!sameResource(again.body, expectedIcs, event.uid, zone)) return VerifiedEtag.Mismatched(null)
        return VerifiedEtag.Matched(directStrongEtag(again) ?: EtagNormalizer.forStorage(listedTag))
    }

    /** `PROPFIND Depth 0` 同一条成功响应里的原始 `getetag` 与 `calendar-data`（标签与正文出自同一次响应才算一对）。 */
    private suspend fun propfindEtagWithBody(url: String): Pair<String?, String?>? {
        val resp = client.propfind(url, 0, PROPFIND_ETAG_BODY)
        if (!resp.isSuccess) return null
        return SyncDavReader.readEtagWithBody(resp.body)
    }

    // 焦点是整个资源；单个 UID 的相等无法确认同资源的其他 VEVENT 已写入。
    private fun sameResource(a: String, b: String, uid: String, zone: ZoneId): Boolean {
        val first = IcsDocument.parse(a)
        val second = IcsDocument.parse(b)
        if (first.lines.map { it.raw } == second.lines.map { it.raw }) return true
        val firstEvent = first.findComponents("VEVENT").singleOrNull() ?: return false
        val secondEvent = second.findComponents("VEVENT").singleOrNull() ?: return false
        val firstEnvelope = first.lines.filterIndexed { i, _ -> i !in firstEvent.begin..firstEvent.end }.map { it.raw }
        val secondEnvelope = second.lines.filterIndexed { i, _ -> i !in secondEvent.begin..secondEvent.end }.map { it.raw }
        return firstEnvelope == secondEnvelope && IcsSemantic.equal(a, b, uid, zone)
    }

    private fun canonical(href: String?): String? = HrefNormalizer.canonicalize(href, origin)

    private fun absolute(href: String?): String? = canonical(href)?.let { HrefNormalizer.toUrl(origin, it) }

    /** 同步过程中的计数与错误累积。 */
    private class Progress(val zone: ZoneId) {
        var calendarsDiscovered = 0
        var calendarsAdded = 0
        var pushed = 0
        var pushRetrying = 0
        var pushConflicts = 0
        var pushErrors = 0
        var pulledCalendars = 0
        var skippedByCtag = 0
        var pulledInserted = 0
        var pulledUpdated = 0
        var pulledDeleted = 0
        var pulledConflicts = 0
        val issues = mutableListOf<SyncIssue>()
        val pulls = mutableListOf<PullResult>()

        fun report(startedAt: Long, finishedAt: Long): SyncReport {
            if (pushConflicts > 0) issues += SyncIssue(SyncPhase.PUSH, SyncIssueKind.CONFLICT, count = pushConflicts)
            if (pulledConflicts > 0) issues += SyncIssue(SyncPhase.PULL, SyncIssueKind.CONFLICT, count = pulledConflicts)
            return SyncReport(
                calendarsDiscovered = calendarsDiscovered,
                calendarsAdded = calendarsAdded,
                pushed = pushed,
                pushRetrying = pushRetrying,
                pushConflicts = pushConflicts,
                pushErrors = pushErrors,
                pulledCalendars = pulledCalendars,
                skippedByCtag = skippedByCtag,
                pulledInserted = pulledInserted,
                pulledUpdated = pulledUpdated,
                pulledDeleted = pulledDeleted,
                pulledConflicts = pulledConflicts,
                errors = issues.filter { it.severity == SyncSeverity.PROBLEM }.map { it.message },
                startedAtMs = startedAt,
                finishedAtMs = finishedAt,
                issues = issues.toList(),
            )
        }
    }

    companion object {
        /** 永久性 HTTP 4xx（重试也不会成功）。 */
        private val PERMANENT_CODES = setOf(400, 403, 405, 415, 422, 501)

        /** sync-token 失效时服务器可能返回的状态码（`valid-sync-token` 错误）。 */
        private val SYNC_TOKEN_INVALID = setOf(403, 409, 412)

        private const val HTTP_OK = 200
        private const val HTTP_NOT_FOUND = 404
        private const val HTTP_METHOD_NOT_ALLOWED = 405
        private const val HTTP_PRECONDITION_FAILED = 412
        private const val HTTP_GONE = 410
        private const val HTTP_NOT_IMPLEMENTED = 501

        private const val MAX_PAGES = 50
        private const val DAY_MS = 86_400_000L
        private const val RANGE_PAST_DAYS = 180L
        private const val RANGE_FUTURE_DAYS = 365L

        private val PROPFIND_CTAG = """<?xml version="1.0" encoding="utf-8"?>
<d:propfind xmlns:d="DAV:" xmlns:cs="http://calendarserver.org/ns/">
<d:prop><d:getctag/><cs:getctag/><d:sync-token/></d:prop></d:propfind>"""

        private val PROPFIND_ETAG_BODY = """<?xml version="1.0" encoding="utf-8"?>
<d:propfind xmlns:d="DAV:" xmlns:c="urn:ietf:params:xml:ns:caldav"><d:prop><d:getetag/><c:calendar-data/></d:prop></d:propfind>"""

        private const val NS_C = "urn:ietf:params:xml:ns:caldav"

        private val UTC_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC)

        /** 默认退避：第 0 次 30 秒、第 1 次 2 分钟、第 2 次 5 分钟，之后 15 分钟。 */
        fun defaultBackoff(attempt: Int): Long = when {
            attempt <= 0 -> 30_000L
            attempt == 1 -> 120_000L
            attempt == 2 -> 300_000L
            else -> 900_000L
        }

        private fun syncCollectionBody(token: String?): String = """<?xml version="1.0" encoding="utf-8"?>
<d:sync-collection xmlns:d="DAV:">${token?.let { "<d:sync-token>${it.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")}</d:sync-token>" } ?: ""}<d:sync-level>1</d:sync-level>
<d:prop><d:getetag/><d:getlastmodified/><c:calendar-data xmlns:c="$NS_C"/></d:prop></d:sync-collection>"""

        private fun calendarQueryBody(windowStartMs: Long, windowEndMs: Long): String {
            val start = UTC_FORMAT.format(Instant.ofEpochMilli(windowStartMs))
            val end = UTC_FORMAT.format(Instant.ofEpochMilli(windowEndMs))
            return """<?xml version="1.0" encoding="utf-8"?>
<c:calendar-query xmlns:c="$NS_C" xmlns:d="DAV:"><d:prop><d:getetag/><c:calendar-data/></d:prop><c:filter>
<c:comp-filter name="VCALENDAR"><c:comp-filter name="VEVENT"><c:time-range start="$start" end="$end"/></c:comp-filter></c:comp-filter>
</c:filter></c:calendar-query>"""
        }
    }
}
