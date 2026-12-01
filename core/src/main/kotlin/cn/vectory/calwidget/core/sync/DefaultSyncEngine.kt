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
            // 仅刷新远端元数据；sync-token / ctag 与本地标志一律保留（Phase C 负责推进 token）
            calendars.updateRemoteMeta(
                id = existing.id,
                displayName = collection.displayName ?: existing.displayName,
                // 远端给出颜色时按存储约定转换；缺失或无法解析时保留已有颜色。
                remoteColor = collection.color?.let(CalendarColor::fromCalDav) ?: existing.remoteColor,
                remoteReadonly = when (collection.permission) {
                    RemoteCalendarPermission.UNKNOWN -> existing.remoteReadonly
                    RemoteCalendarPermission.READ_ONLY -> true
                    RemoteCalendarPermission.WRITABLE -> false
                },
                supportsSyncToken = existing.supportsSyncToken,
                ctag = existing.ctag,
                syncToken = existing.syncToken,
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
        for (op in due) {
            try {
                val event = events.get(op.eventId)
                when (event?.syncStatus) {
                    null, SyncStatus.CLEAN -> outbox.delete(op.eventId)
                    SyncStatus.ERROR, SyncStatus.CONFLICT -> Unit
                    else -> pushEntry(op, event, p)
                }
            } catch (e: Exception) {
                p.issues += syncIssue(SyncPhase.PUSH, e)
            }
        }
    }

    private suspend fun pushEntry(op: OutboxEntry, event: Event, p: Progress) {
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
                OutboxOpKind.MOVE -> pushMove(op, event, p)
                OutboxOpKind.DELETE -> pushDelete(op, event, p)
            }
        } catch (e: Exception) {
            // 每条 outbox 相互隔离：网络异常等只退避本条，不中断队列
            retry(op, syncIssue(SyncPhase.PUSH, e), p)
        }
    }

    private suspend fun checkRemoteMaster(master: Event, zone: ZoneId): SeriesRemovalBlockReason? {
        val url = absolute(master.remoteHref) ?: return SeriesRemovalBlockReason.MASTER_PATH_UNAVAILABLE
        val remote = client.get(url)
        if (remote.code == HTTP_NOT_FOUND || remote.code == HTTP_GONE) return SeriesRemovalBlockReason.MASTER_GONE
        if (!remote.isSuccess) throw SyncHttpException(remote.code)
        val matches = EtagNormalizer.same(master.etag, remote.etag) ||
            sameResource(remote.body, master.icalendarData, master.uid, zone)
        return if (matches) null else SeriesRemovalBlockReason.MASTER_CHANGED_REMOTELY
    }

    private fun blockSplitRemoval(op: OutboxEntry, p: Progress, detail: SeriesRemovalBlock) {
        outbox.recordBlocked(op, detail.storedError())
        p.issues += SyncIssue(SyncPhase.PUSH, SyncIssueKind.SERIES_REMOVAL_BLOCKED, detail = detail)
    }

    private suspend fun pushCreate(op: OutboxEntry, event: Event, p: Progress) {
        val path = targetPath(op, event) ?: return permanentError(event, "无法确定目标路径", p)
        val url = absolute(path) ?: return permanentError(event, "目标路径不在服务器源内", p)
        val submitted = outbox.beginPut(op, event, path) ?: return
        val resp = client.put(url, event.icalendarData, ifNoneMatchAny = true)
        when {
            resp.isSuccess -> {
                events.acknowledgePushed(event.id, resolveEtag(resp, url), path, event.updatedAtMs)
                p.pushed++
            }
            resp.code == HTTP_PRECONDITION_FAILED ->
                if (adoptSubmitted(event, path, url, submitted, p) { etag, version ->
                        events.acknowledgePushed(event.id, etag, path, version)
                    }) {
                    p.pushed++
                }
            resp.code == HTTP_NOT_FOUND -> permanentError(event, "远端日历不存在（HTTP 404）", p)
            resp.code in PERMANENT_CODES -> permanentError(event, httpIssue(SyncPhase.PUSH, resp.code).message, p, httpIssue(SyncPhase.PUSH, resp.code))
            else -> retry(op, httpIssue(SyncPhase.PUSH, resp.code), p)
        }
    }

    private suspend fun pushUpdate(op: OutboxEntry, event: Event, p: Progress) {
        // 规则 1：同日历更新必须使用已保存的远端 href，绝不重新拼 <uid>.ics
        val path = canonical(event.remoteHref) ?: canonical(op.targetHref) ?: defaultPath(event)
            ?: return permanentError(event, "无法确定远端路径", p)
        val url = absolute(path) ?: return permanentError(event, "远端路径不在服务器源内", p)
        val etag = event.etag ?: propfindEtag(url)
        val resp = client.put(url, event.icalendarData, ifMatchEtag = EtagNormalizer.normalize(etag))
        when {
            resp.isSuccess -> {
                events.acknowledgePushed(event.id, resolveEtag(resp, url), path, event.updatedAtMs)
                p.pushed++
            }
            resp.code == HTTP_PRECONDITION_FAILED -> onUpdateRejected(op, event, path, url, p)
            resp.code in PERMANENT_CODES -> permanentError(event, httpIssue(SyncPhase.PUSH, resp.code).message, p, httpIssue(SyncPhase.PUSH, resp.code))
            else -> retry(op, httpIssue(SyncPhase.PUSH, resp.code), p)
        }
    }

    private suspend fun onUpdateRejected(op: OutboxEntry, event: Event, path: String, url: String, p: Progress) {
        val remote = client.get(url)
        when {
            remote.isSuccess -> {
                if (sameResource(remote.body, event.icalendarData, event.uid, p.zone)) {
                    // 上次超时实际已写入：采纳远端 ETag 自愈
                    events.acknowledgePushed(event.id, resolveEtag(remote, url), path, event.updatedAtMs)
                    p.pushed++
                } else {
                    val result = events.upsertFromRemote(
                        event.calendarId, mainUid(remote.body, path, p.zone) ?: event.uid, path, remote.etag, remote.body, p.zone,
                    )
                    outbox.delete(event.id)
                    if (result !is RemoteUpsertResult.MarkedConflict) {
                        p.issues += SyncIssue(SyncPhase.PUSH, SyncIssueKind.STORAGE)
                    }
                    p.pushConflicts++
                }
            }
            remote.code == HTTP_NOT_FOUND || remote.code == HTTP_GONE -> {
                // 远端已删除：MODIFIED_LOCAL 行 ⇒ CONFLICT + conflict_remote_deleted = 1
                events.markDeletedRemote(event.calendarId, path, event.uid)
                outbox.delete(event.id)
                p.pushConflicts++
            }
            else -> {
                retry(op, httpIssue(SyncPhase.PUSH, remote.code), p)
            }
        }
    }

    private suspend fun pushMove(op: OutboxEntry, event: Event, p: Progress) {
        // 清理态（targetHref == null）：步骤 1 已完成，只做步骤 2 的旧资源删除
        if (op.targetHref != null) {
            val path = canonical(op.targetHref) ?: defaultPath(event, calendars.get(op.targetCalendarId))
                ?: return permanentError(event, "无法确定目标路径", p)
            val url = absolute(path) ?: return permanentError(event, "目标路径不在服务器源内", p)
            val submitted = outbox.beginPut(op, event, path) ?: return
            val resp = client.put(url, event.icalendarData, ifNoneMatchAny = true)
            when {
                resp.isSuccess -> {
                    val etag = resolveEtag(resp, url)
                    if (outbox.get(event.id)?.opKind != OutboxOpKind.MOVE) {
                        // 本地删除接管了目标与原路径的清理。
                        events.acknowledgePushed(event.id, etag, path, event.updatedAtMs)
                        return
                    }
                    events.acknowledgeMoveStep1(event.id, etag, path, event.updatedAtMs)
                }
                resp.code == HTTP_PRECONDITION_FAILED -> {
                    val adopted = adoptSubmitted(event, path, url, submitted, p) { etag, version ->
                        if (outbox.get(event.id)?.opKind == OutboxOpKind.MOVE) {
                            events.acknowledgeMoveStep1(event.id, etag, path, version)
                        } else {
                            events.acknowledgePushed(event.id, etag, path, version)
                        }
                    }
                    if (!adopted || outbox.get(event.id)?.opKind != OutboxOpKind.MOVE) return
                }
                resp.code in PERMANENT_CODES -> return permanentError(event, httpIssue(SyncPhase.PUSH, resp.code).message, p, httpIssue(SyncPhase.PUSH, resp.code))
                else -> return retry(op, httpIssue(SyncPhase.PUSH, resp.code), p)
            }
        }
        val current = events.get(event.id) ?: return
        val newPath = canonical(current.remoteHref) ?: canonical(event.remoteHref) ?: return
        val newEtag = current.etag ?: event.etag
        val oldPath = canonical(op.oldRemoteHref)
        if (oldPath != null && oldPath != newPath) {
            val oldUrl = absolute(oldPath) ?: return permanentError(current, "原路径不在服务器源内", p)
            when (val step2 = deleteMovedSource(oldUrl, op.oldEtag, current, p.zone)) {
                is Step2.Done -> Unit
                is Step2.Conflict -> {
                    events.markError(current.id, step2.message, step2.remoteIcs, step2.remoteEtag)
                    if (step2.permanent) {
                        p.pushErrors++
                        p.issues += httpIssue(SyncPhase.PUSH, checkNotNull(step2.status)).copy(retryable = false)
                    } else {
                        outbox.delete(current.id)
                        p.pushConflicts++
                    }
                    return
                }
                is Step2.Retry -> {
                    // 行已切换到新日历，outbox 为清理态：下轮只重做步骤 2
                    retry(op, httpIssue(SyncPhase.PUSH, step2.status), p)
                    return
                }
            }
        }
        val uploadedVersion = outbox.putSubmission(current.id)?.eventVersion ?: current.updatedAtMs
        events.acknowledgePushed(current.id, newEtag, newPath, uploadedVersion)
        p.pushed++
    }

    private sealed interface Step2 {
        object Done : Step2
        class Conflict(val message: String, val remoteIcs: String?, val remoteEtag: String?, val permanent: Boolean, val status: Int? = null) : Step2
        class Retry(val status: Int) : Step2
    }

    /** MOVE 步骤 2：412 时仅在资源内容相同时，用重新取得的 ETag 重试一次。 */
    private suspend fun deleteMovedSource(oldUrl: String, oldEtag: String?, moved: Event, zone: ZoneId): Step2 {
        val del = client.delete(oldUrl, ifMatchEtag = EtagNormalizer.normalize(oldEtag))
        if (del.isSuccess || del.code == HTTP_NOT_FOUND || del.code == HTTP_GONE) return Step2.Done
        if (del.code == HTTP_PRECONDITION_FAILED) {
            val remote = client.get(oldUrl)
            if (remote.isSuccess && sameResource(remote.body, moved.icalendarData, moved.uid, zone)) {
                val etag = remote.etag ?: return Step2.Retry(HTTP_PRECONDITION_FAILED)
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
                remoteEtag = remote.etag.takeIf { remote.isSuccess },
                permanent = false,
            )
        }
        if (del.code in PERMANENT_CODES) {
            return Step2.Conflict("原日历资源无法删除（HTTP ${del.code}）", null, null, permanent = true, status = del.code)
        }
        return Step2.Retry(del.code)
    }

    private suspend fun pushDelete(op: OutboxEntry, event: Event, p: Progress) {
        // MOVE 期间被删除：merge 已转为 DELETE，old_* 为原日历资源；需同时删除当前 href
        val targets = linkedMapOf<String, String?>()
        canonical(op.oldRemoteHref)?.let { targets[it] = op.oldEtag }
        canonical(event.remoteHref)?.let { if (it !in targets) targets[it] = event.etag }
        val submitted = outbox.putSubmission(event.id)
        submitted?.href?.let(::canonical)?.let { if (it !in targets) targets[it] = null }
        if (targets.isEmpty()) return permanentError(event, "无法确定要删除的远端路径", p)
        for ((path, etag) in targets) {
            val url = absolute(path) ?: continue
            val expected = if (etag == null && submitted?.href == path) {
                val remote = client.get(url)
                if (remote.code == HTTP_NOT_FOUND || remote.code == HTTP_GONE) continue
                if (!remote.isSuccess) return retry(op, httpIssue(SyncPhase.PUSH, remote.code), p)
                if (!sameResource(remote.body, submitted.ics, event.uid, p.zone) && !sameResource(remote.body, event.icalendarData, event.uid, p.zone)) {
                    return deleteConflict(event, path, remote, p, targets.size > 1)
                }
                resolveEtag(remote, url) ?: return permanentError(event, "无法确定远端版本", p)
            } else etag
            val resp = client.delete(url, ifMatchEtag = EtagNormalizer.normalize(expected))
            if (resp.isSuccess || resp.code == HTTP_NOT_FOUND || resp.code == HTTP_GONE) continue
            when {
                resp.code == HTTP_PRECONDITION_FAILED -> {
                    val remote = client.get(url)
                    when {
                        remote.isSuccess -> {
                            return deleteConflict(event, path, remote, p, targets.size > 1)
                        }
                        remote.code == HTTP_NOT_FOUND || remote.code == HTTP_GONE -> Unit
                        remote.code in PERMANENT_CODES -> return permanentError(event, httpIssue(SyncPhase.PUSH, remote.code).message, p, httpIssue(SyncPhase.PUSH, remote.code))
                        else -> return retry(op, httpIssue(SyncPhase.PUSH, remote.code), p)
                    }
                }
                resp.code in PERMANENT_CODES -> return permanentError(event, httpIssue(SyncPhase.PUSH, resp.code).message, p, httpIssue(SyncPhase.PUSH, resp.code))
                else -> return retry(op, httpIssue(SyncPhase.PUSH, resp.code), p)
            }
        }
        events.acknowledgePushed(event.id, null, event.remoteHref, event.updatedAtMs)
        p.pushed++
    }

    private fun deleteConflict(event: Event, path: String, remote: DavResponse, p: Progress, hasOtherTarget: Boolean) {
        events.markDeleteConflict(event, path, remote.body, remote.etag, hasOtherTarget)
        p.pushConflicts++
    }

    /** 仅采纳已提交的整个资源，避免同 UID 的旧内容被当作本次写入成功。 */
    private suspend fun adoptSubmitted(
        event: Event,
        path: String,
        url: String,
        submitted: PutSubmission,
        p: Progress,
        onAdopt: (String?, Long) -> Unit,
    ): Boolean {
        val remote = client.get(url)
        if (!remote.isSuccess && remote.code !in setOf(HTTP_NOT_FOUND, HTTP_GONE)) throw SyncHttpException(remote.code)
        val version = when {
            remote.isSuccess && sameResource(remote.body, event.icalendarData, event.uid, p.zone) -> event.updatedAtMs
            remote.isSuccess && submitted.href == path && sameResource(remote.body, submitted.ics, event.uid, p.zone) -> submitted.eventVersion
            else -> null
        }
        if (version == null) {
            permanentError(
                event, "远端同路径资源 UID 不一致/不可读", p,
                SyncIssue(SyncPhase.PUSH, SyncIssueKind.PROTOCOL),
                remote,
            )
            return false
        }
        onAdopt(resolveEtag(remote, url), version)
        return true
    }

    /** 永久错误：置 ERROR（可读、可「编辑重试 / 放弃并恢复远端」）并移除 outbox。 */
    private fun permanentError(
        event: Event,
        message: String,
        p: Progress,
        issue: SyncIssue = SyncIssue(SyncPhase.PUSH, SyncIssueKind.INVALID_TARGET),
        remote: DavResponse? = null,
    ) {
        events.markError(event.id, message, remote?.takeIf { it.isSuccess }?.body, remote?.etag)
        val queued = outbox.get(event.id)
        if (queued?.opKind != OutboxOpKind.DELETE ||
            (queued.oldRemoteHref == event.remoteHref && outbox.putSubmission(event.id) == null)
        ) outbox.delete(event.id)
        p.pushErrors++
        p.issues += issue.copy(retryable = false)
    }

    private fun retry(op: OutboxEntry, issue: SyncIssue, p: Progress) {
        p.issues += issue
        if (issue.retryable) p.pushRetrying++
        try {
            val next = if (issue.retryable) clock() + backoffMillis(op.attemptCount) else clock()
            outbox.recordFailure(op.eventId, issue.message, op.attemptCount + 1, next)
        } catch (e: Exception) {
            p.issues += syncIssue(SyncPhase.PUSH, e)
        }
    }

    /** outbox 目标路径（规范化）；CREATE 缺省回退 `<日历路径>/<uid>.ics`。 */
    private fun targetPath(op: OutboxEntry, event: Event): String? =
        canonical(op.targetHref) ?: defaultPath(event, calendars.get(op.targetCalendarId))

    private fun defaultPath(event: Event, calendar: Calendar? = calendars.get(event.calendarId)): String? {
        val base = canonical(calendar?.remoteUrl) ?: return null
        val folder = if (base.endsWith("/")) base else "$base/"
        return canonical("$folder${event.uid}.ics")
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
        calendars.updateRemoteMeta(
            id = fresh.id,
            displayName = fresh.displayName,
            remoteColor = fresh.remoteColor,
            remoteReadonly = fresh.remoteReadonly,
            supportsSyncToken = syncSupported,
            ctag = remoteCtag ?: fresh.ctag,
            // 时间窗退回：不保留任何 sync-token，避免下次误以为可增量续传
            syncToken = if (syncSupported) outcome.token ?: remoteToken ?: fresh.syncToken else null,
        )
        p.pulledCalendars++
        return PullResult.PULLED
    }

    private class PullOutcome(val token: String?)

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
        var full = token == null
        val seen = mutableSetOf<String>()
        var lastToken: String? = null
        var pages = 0
        val previousIssues = p.issues.size
        while (true) {
            var resp = client.report(url, syncCollectionBody(token), 1)
            if (token != null && resp.code in SYNC_TOKEN_INVALID) {
                calendars.clearSyncToken(cal.id)
                token = null
                full = true
                seen.clear()
                resp = client.report(url, syncCollectionBody(null), 1)
            }
            if (resp.code == HTTP_METHOD_NOT_ALLOWED || resp.code == HTTP_NOT_IMPLEMENTED) throw SyncCollectionUnsupported(resp.code)
            if (!resp.isSuccess) throw SyncHttpException(resp.code)
            val page = SyncDavReader.readReport(resp.body)
            val more = processItems(cal, collectionPath, resp.finalUrl ?: url, page.items, seen, owned, p)
            val pageToken = page.token
            if (pageToken != null) lastToken = pageToken
            if (!more) break
            if (pageToken == null || pageToken == token || ++pages >= MAX_PAGES) throw SyncProtocolException()
            token = pageToken
        }
        if (full && p.issues.size == previousIssues) reconcile(cal, seen + owned, null, p)
        return PullOutcome(lastToken)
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
        if (processItems(cal, collectionPath, resp.finalUrl ?: url, SyncDavReader.readReport(resp.body).items, seen, owned, p)) {
            throw SyncProtocolException()
        }
        if (p.issues.size == previousIssues) reconcile(cal, seen + owned, windowStart..windowEnd, p)
        return PullOutcome(null)
    }

    /** 处理一页多状态响应；返回服务器是否还有更多结果（集合自身 5xx 状态）。 */
    private suspend fun processItems(
        cal: Calendar,
        collectionPath: String,
        landingUrl: String,
        items: List<SyncDavItem>,
        seen: MutableSet<String>,
        owned: Set<String>,
        p: Progress,
    ): Boolean {
        var more = false
        for (item in items) {
            try {
                val href = HrefNormalizer.canonicalize(item.href, landingUrl) ?: throw SyncProtocolException()
                if (isCollectionHref(href, collectionPath)) {
                    if ((item.statusCode ?: HTTP_OK) >= 500) more = true
                    else item.statusCode?.takeUnless { it in 200..299 }?.let { throw SyncHttpException(it) }
                    continue
                }
                if (href in owned) {
                    seen += href
                    continue
                }
                if (item.statusCode == HTTP_NOT_FOUND || item.statusCode == HTTP_GONE) {
                    removeRemoteDeleted(cal, href, p)
                    continue
                }
                item.statusCode?.takeUnless { it in 200..299 }?.let { throw SyncHttpException(it) }
                seen += href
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
     */
    private fun ownedHrefs(calendarId: String): Set<String> {
        val result = mutableSetOf<String>()
        for (entry in outbox.listAll()) {
            val event = events.get(entry.eventId) ?: continue
            if (entry.targetCalendarId == calendarId) {
                // CREATE：预期的新资源路径；DELETE：MOVE 中途被删除时旧日历资源（target_href 为空，旧资源在 old_remote_href）
                val expected = when {
                    entry.targetHref != null -> entry.targetHref
                    entry.opKind == OutboxOpKind.CREATE -> defaultPath(event, calendars.get(calendarId))
                    entry.opKind == OutboxOpKind.DELETE -> entry.oldRemoteHref
                    else -> null
                }
                canonical(expected)?.let(result::add)
            }
            if (entry.oldCalendarId == calendarId) canonical(entry.oldRemoteHref)?.let(result::add)
            if (event.calendarId == calendarId) {
                canonical(event.remoteHref)?.let(result::add)
                canonical(outbox.putSubmission(entry.eventId)?.href)?.let(result::add)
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
        var etag = EtagNormalizer.normalize(item.etag)
        if (ics == null) {
            // 服务器未内联 calendar-data：逐条 GET
            val url = absolute(href) ?: return
            val resp = client.get(url)
            if (!resp.isSuccess) throw SyncHttpException(resp.code)
            ics = resp.body
            etag = resp.etag ?: etag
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

    /**
     * 全量对账：CLEAN 且远端已不存在的行删除。[window] 非空（时间窗退回路径）时只处理与窗口重叠的行，
     * 且不动重复事件（其首次发生的结束时间可能早于窗口）。
     */
    private fun reconcile(cal: Calendar, seen: Set<String>, window: LongRange?, p: Progress) {
        for (row in events.listByCalendar(cal.id, includeDeleted = true)) {
            if (row.syncStatus != SyncStatus.CLEAN || row.remoteHref == null) continue
            val href = canonical(row.remoteHref) ?: continue
            if (href in seen) continue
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

    /** PUT 2xx 缺少（强）ETag 时回查：PROPFIND Depth 0 getetag，再退回 GET。 */
    private suspend fun resolveEtag(resp: DavResponse, url: String): String? {
        resp.header("ETag")?.let { if (!EtagNormalizer.isWeak(it)) EtagNormalizer.normalize(it)?.let { t -> return t } }
        return propfindEtag(url) ?: client.get(url).takeIf { it.isSuccess }?.etag
    }

    private suspend fun propfindEtag(url: String): String? {
        val resp = client.propfind(url, 0, PROPFIND_ETAG)
        if (!resp.isSuccess) return null
        return EtagNormalizer.normalize(SyncDavReader.readEtag(resp.body))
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

        private val PROPFIND_ETAG = """<?xml version="1.0" encoding="utf-8"?>
<d:propfind xmlns:d="DAV:"><d:prop><d:getetag/></d:prop></d:propfind>"""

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
