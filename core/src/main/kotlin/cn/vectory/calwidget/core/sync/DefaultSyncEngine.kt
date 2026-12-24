package cn.vectory.calwidget.core.sync

import cn.vectory.calwidget.core.caldav.CalDavClient
import cn.vectory.calwidget.core.caldav.DiscoveryFailure
import cn.vectory.calwidget.core.caldav.DiscoveryOutcome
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
import cn.vectory.calwidget.core.model.Event
import cn.vectory.calwidget.core.model.OutboxEntry
import cn.vectory.calwidget.core.model.OutboxOpKind
import cn.vectory.calwidget.core.model.SyncStatus
import cn.vectory.calwidget.core.storage.CalendarRepository
import cn.vectory.calwidget.core.storage.EventRepository
import cn.vectory.calwidget.core.storage.OutboxRepository
import cn.vectory.calwidget.core.storage.PutSubmission
import cn.vectory.calwidget.core.storage.PushReadiness
import cn.vectory.calwidget.core.storage.PutCondition
import cn.vectory.calwidget.core.storage.SeriesRemovalBlock
import cn.vectory.calwidget.core.storage.SeriesRemovalBlockReason
import kotlinx.coroutines.CancellationException
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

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
 * 待办（可选 [todoSync]）与通讯录（可选 [contactSync]，仅无系统接管态）按请求类别参与，不请求的类别标为 `skipped`。
 * 所有落库 href 均为 [HrefNormalizer] 规范化后的 origin-relative 路径；发请求前再转成绝对 URL。
 */
class DefaultSyncEngine(
    private val client: CalDavClient,
    private val calendars: CalendarRepository,
    private val events: EventRepository,
    private val outbox: OutboxRepository,
    private val icsEditor: IcsEditor = DefaultIcsEditor(),
    private val clock: () -> Long = System::currentTimeMillis,
    private val backoffMillis: (attempt: Int) -> Long = { defaultBackoff(it) },
    private val zoneProvider: () -> ZoneId = ZoneId::systemDefault,
    private val todoSync: TodoSyncEngine? = null,
    private val contactSync: ContactSyncEngine? = null,
    /** 待决清单创建的只读恢复（持锁时调用；由组合根延迟注入以避免协调器与引擎的构造环）。 */
    private val pendingCreateRecovery: (suspend () -> ListResult?)? = null,
    /** 当前待决创建的 href（持锁时读取）：恢复后仍未决的路径在普通发现 / 导入中暂停，不得被普通发现吞掉意图。 */
    private val pendingCreateHref: (suspend () -> String?)? = null,
) : SyncEngine {

    /** 账户服务器根 URL（相对 href 的解析基准）。 */
    private val origin: String get() = client.serverUrl
    private val discoveryMerger = CalendarDiscoveryMerger(calendars) { origin }

    override suspend fun sync(request: SyncRequest): SyncReport {
        val startedAt = clock()
        val wantsEvents = SyncCategory.EVENTS in request.categories
        val wantsTodos = SyncCategory.TODOS in request.categories && todoSync != null
        val wantsContacts = SyncCategory.CONTACTS in request.categories && contactSync != null
        if (!wantsEvents && !wantsTodos && !wantsContacts) {
            val finishedAt = clock()
            return SyncReport(
                startedAtMs = startedAt,
                finishedAtMs = finishedAt,
                categoryResults = request.categories.associateWith { SyncCategoryResult(skipped = true) } +
                    (SyncCategory.EVENTS to SyncCategoryResult(skipped = true)),
            )
        }
        val forceFullPull = request.forceFullPull || request.reset
        // 待决清单创建的只读恢复（持锁）先于一切普通同步动作执行；之后仍未决的 href 进入本轮排除集，
        // 待办推送、拉取与导入按同源规范路径统一过滤（已登记行同样过滤）。仅请求通讯录时不恢复（不联网）。
        val recovery = if (wantsEvents || wantsTodos) recoverPendingCreate(allowTodos = wantsTodos) else RecoveryOutcome()
        // 删除屏障（docs/DESIGN.md §14.5）：todo_outbox 条目已按冻结清单过滤（TodoOutboxRepository.listDue），
        // 引用冻结清单或未决创建路径的重复推进日志由 TodoSyncEngine 按清单跳过，其他清单照常推送。
        val todoPushReport = if (wantsTodos) {
            todoSync?.pushPending(zoneProvider(), skipCalendarIds = recovery.excludedCalendarIds)
        } else {
            null
        }
        // 仅请求通讯录时不触碰日历发现与拉取（日历服务器同步可独立关闭）
        val base = if (wantsEvents || wantsTodos) {
            syncInternal(
                credentials = request.credentials,
                forceFullPull = forceFullPull,
                allowEvents = wantsEvents,
                allowTodos = wantsTodos,
                suiteCategories = request.suiteCategories,
                pendingHref = recovery.excludedHrefs.singleOrNull(),
                excludedCalendarIds = recovery.excludedCalendarIds,
                preflightIssues = recovery.issues,
            )
        } else {
            SyncReport(startedAtMs = startedAt, finishedAtMs = clock())
        }
        val contactReport = if (wantsContacts) syncContacts(request.credentials, forceFullPull) else null
        val categories = buildMap {
            put(
                SyncCategory.EVENTS,
                if (wantsEvents) SyncCategoryResult(attempted = true, pulled = base.pulledCalendars, issues = base.issues)
                else SyncCategoryResult(skipped = true),
            )
            if (SyncCategory.TODOS in request.categories) {
                put(
                    SyncCategory.TODOS,
                    if (wantsTodos) {
                        SyncCategoryResult(
                            attempted = true,
                            pulled = base.pulledCalendars,
                            issues = base.issues + todoPushReport?.issues.orEmpty(),
                        )
                    } else {
                        SyncCategoryResult(skipped = true)
                    },
                )
            }
            if (SyncCategory.CONTACTS in request.categories) {
                put(
                    SyncCategory.CONTACTS,
                    if (contactReport != null) {
                        SyncCategoryResult(attempted = true, pulled = contactReport.pulledAddressBooks, issues = contactReport.issues)
                    } else {
                        SyncCategoryResult(skipped = true)
                    },
                )
            }
        }
        val withTodos = if (todoPushReport != null && todoPushReport.issues.isNotEmpty()) {
            base.copy(errors = base.errors + todoPushReport.errors, issues = base.issues + todoPushReport.issues)
        } else {
            base
        }
        val withContacts = if (contactReport != null) {
            withTodos.copy(
                pushed = withTodos.pushed + contactReport.pushed,
                pushRetrying = withTodos.pushRetrying + contactReport.pushRetrying,
                pushConflicts = withTodos.pushConflicts + contactReport.pushConflicts,
                pushErrors = withTodos.pushErrors + contactReport.pushErrors,
                pulledInserted = withTodos.pulledInserted + contactReport.pulledInserted,
                pulledUpdated = withTodos.pulledUpdated + contactReport.pulledUpdated,
                pulledDeleted = withTodos.pulledDeleted + contactReport.pulledDeleted,
                pulledConflicts = withTodos.pulledConflicts + contactReport.pulledConflicts,
                errors = withTodos.errors + contactReport.errors,
                issues = withTodos.issues + contactReport.issues,
            )
        } else {
            withTodos
        }
        return withContacts.copy(categoryResults = categories)
    }

    /**
     * 通讯录无系统接管态：复用 [ContactSyncEngine] 的发现 / 推送 / 拉取（不经过系统 `RawContacts` 桥接）。
     * 通讯录系统接管开启时由 `ContactsSyncAdapterService` 独占通讯录同步，调用方不应请求 [SyncCategory.CONTACTS]。
     * 未捕获异常按类别隔离为问题项，不影响日历与待办结果。
     */
    private suspend fun syncContacts(credentials: CalDavCredentials, forceFullPull: Boolean): ContactSyncReport =
        try {
            checkNotNull(contactSync).sync(credentials, forceFullPull)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val issue = syncIssue(SyncPhase.SYNC, e)
            ContactSyncReport(errors = listOf(issue.message), issues = listOf(issue))
        }

    override suspend fun sync(credentials: CalDavCredentials, forceFullPull: Boolean): SyncReport {
        // 两参便捷入口视为「本引擎支持的全部类别均已启用」，并复用完整同步入口以执行待决创建的只读恢复等前置步骤。
        val categories = buildSet {
            add(SyncCategory.EVENTS)
            if (todoSync != null) add(SyncCategory.TODOS)
        }
        return sync(SyncRequest(credentials, forceFullPull, categories = categories, suiteCategories = categories))
    }

    /** 本轮的排除集：仍未决的创建 href（同源规范路径）与引用它的本地清单 id，推送 / 拉取 / 导入统一过滤。 */
    private class RecoveryOutcome(
        val excludedHrefs: Set<String> = emptySet(),
        val excludedCalendarIds: Set<String> = emptySet(),
        val issues: List<SyncIssue> = emptyList(),
    )

    /**
     * 待决清单创建的只读恢复（持锁）先于待办推送、普通发现与拉取执行：[pendingCreateRecovery] 只做只读核验，绝不发写请求；
     * 随后重新读取剩余待决 href（恢复可能已结算），连同引用该 href 的本地清单 id 一起构成排除集。
     * 恢复或读取失败的按「无排除」继续，但问题项记入诊断，不吞掉本轮同步。
     */
    private suspend fun recoverPendingCreate(allowTodos: Boolean): RecoveryOutcome {
        val issues = mutableListOf<SyncIssue>()
        if (allowTodos && pendingCreateRecovery != null) {
            try {
                pendingCreateRecovery.invoke()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                issues += syncIssue(SyncPhase.DISCOVERY, e)
            }
        }
        val pendingHref = try {
            pendingCreateHref?.invoke()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            issues += syncIssue(SyncPhase.DISCOVERY, e)
            null
        }?.trimEnd('/')
        if (pendingHref == null) return RecoveryOutcome(issues = issues)
        val excludedCalendarIds = try {
            calendars.list()
                .filter { canonical(it.remoteUrl)?.trimEnd('/') == pendingHref }
                .map { it.id }
                .toSet()
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            issues += syncIssue(SyncPhase.DISCOVERY, e)
            emptySet()
        }
        return RecoveryOutcome(excludedHrefs = setOf(pendingHref), excludedCalendarIds = excludedCalendarIds, issues = issues)
    }

    private suspend fun syncInternal(
        credentials: CalDavCredentials,
        forceFullPull: Boolean,
        allowEvents: Boolean,
        allowTodos: Boolean,
        suiteCategories: Set<SyncCategory>,
        pendingHref: String?,
        excludedCalendarIds: Set<String>,
        preflightIssues: List<SyncIssue>,
    ): SyncReport {
        val progress = Progress(
            zoneProvider(),
            allowEvents = allowEvents,
            allowTodos = allowTodos,
            suiteEvents = SyncCategory.EVENTS in suiteCategories,
            suiteTodos = SyncCategory.TODOS in suiteCategories,
        )
        progress.issues += preflightIssues
        val startedAt = clock()
        // 仍有未决创建 href 时，普通发现 / 导入对该路径暂停（不得被普通发现吞掉意图；已登记同路径的本地行同样不拉取、不导入）
        val discovery = discoverCalendars(client, credentials.serverUrl)
        if (discovery is DiscoveryOutcome.Success) {
            discovery.result.calendars.forEachIndexed { index, collection ->
                try {
                    when (discoveryMerger.merge(collection, index, startedAt, progress.suiteEvents, progress.suiteTodos, pendingHref)) {
                        is CalendarDiscoveryMerger.Outcome.Added -> {
                            progress.calendarsAdded++
                            progress.calendarsDiscovered++
                        }
                        is CalendarDiscoveryMerger.Outcome.Updated -> progress.calendarsDiscovered++
                        is CalendarDiscoveryMerger.Outcome.SkippedPending -> Unit
                    }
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
            // 只重新核对「本轮开始前」就已被挡住的还原入口：本轮推送中刚读到、刚落下的快照不在这份名单里，
            // 它与目标路径上的占位谁新谁旧要到下一次同步（或用户再次打开面板）才重新核对，不在同一次同步里连续读取并改动
            val blockedSnapshots = try {
                events.snapshotsBlockedByCleanOccupant()
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                progress.issues += syncIssue(SyncPhase.PULL, e)
                emptyList()
            }
            // 本轮开始时的快照基线：拉取明确读到的新版本只换进此后没被写过的快照（推送阶段刚读到的快照不被同一轮的 REPORT 覆盖）
            val snapshotBaseline = try {
                events.snapshotVersions()
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                progress.issues += syncIssue(SyncPhase.PULL, e)
                emptyMap()
            }
            if (allowEvents) pushOutbox(progress, excludedCalendarIds)
            pullCalendars(forceFullPull, progress, excludedCalendarIds)
            if (allowEvents) {
                refreshObservedSnapshots(progress, snapshotBaseline)
                recheckBlockedRestoreSnapshots(blockedSnapshots, progress)
            }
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
            } else if (discovery is DiscoveryOutcome.Connected) {
                // 已连接但家目录没有任何清单（不是失败）：以 NOTICE 保留「未发现日历」诊断，不计入问题、不重试
                progress.issues += SyncIssue(SyncPhase.DISCOVERY, SyncIssueKind.NO_CALENDARS, severity = SyncSeverity.NOTICE, retryable = false)
            }
        }
        return progress.report(startedAt, clock())
    }

    /**
     * 还原入口被「不同正文的 CLEAN 占位」挡住的快照：对快照来源的准确路径重新 GET 一次（面板与仓储都不再在读的时候改写快照）。
     * 只接受没有被重定向的成功响应；404 / 410、离线、异物、或核对期间行与占位已变动，都不会销毁唯一快照或另一份正文
     * （[EventRepository.resolveBlockedSnapshot] 零写），留到下一次同步再核对。通常这里没有行需要处理，不发任何请求。
     */
    /** 拉取结束：把本轮明确读到、且对应快照自本轮开始以来没被写过的版本整对换入（同一路径以最后一次读到的为准）。 */
    private fun refreshObservedSnapshots(p: Progress, baseline: Map<String, EventRepository.SnapshotVersion>) {
        if (p.observedSnapshotVersions.isEmpty()) return
        try {
            events.refreshSnapshotsObservedAt(p.observedSnapshotVersions.values, baseline)
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            p.issues += syncIssue(SyncPhase.PULL, e)
        }
    }

    private suspend fun recheckBlockedRestoreSnapshots(blocked: List<EventRepository.BlockedSnapshot>, p: Progress) {
        for (item in blocked) {
            val url = absolute(item.row.conflictRemoteHref) ?: continue
            val resp = try {
                client.get(url)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                p.issues += syncIssue(SyncPhase.PULL, e)
                continue
            }
            if (!resp.isSuccess || !resp.landedOn(url)) continue
            events.resolveBlockedSnapshot(item, resp.body, EtagNormalizer.forStorage(resp.header("ETag")))
        }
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

    // ---------------------------------------------------------------------------------------------
    // Phase B：推送 outbox
    // ---------------------------------------------------------------------------------------------

    private suspend fun pushOutbox(p: Progress, excludedCalendarIds: Set<String> = emptySet()) {
        val due = try {
            outbox.pushOrder(outbox.listDue(clock()))
        } catch (e: Exception) {
            p.issues += syncIssue(SyncPhase.PUSH, e)
            return
        }
        // 步骤 2 被暂缓的 MOVE（兄弟行目标写入尚未获确认）：主循环结束后再试，兄弟行在同一轮稍后获确认时即可就地完成清理
        val deferredMoveCleanups = mutableListOf<String>()
        // 删除屏障：事件所属清单处于 remote_missing 冻结，或清单路径仍有未决创建意图时，不推送、不清理、不改退避，
        // 条目原样留到解冻 / 意图结算或清理之后
        val frozenCalendarIds = try {
            (calendars.list().filter { it.remoteMissing }.map { it.id } + excludedCalendarIds).toSet()
        } catch (e: Exception) {
            p.issues += syncIssue(SyncPhase.PUSH, e)
            return
        }
        for (op in due) {
            try {
                val event = events.get(op.eventId)
                if (event != null && event.calendarId in frozenCalendarIds) continue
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
        val remote = getMember(url)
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
    private fun sameResourcePath(calendarId: String, a: String?, b: String?): Boolean {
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
            .firstOrNull {
                it.isConfirmed && sameResourcePath(calendarId, it.href, href) &&
                    sameResource(remoteBody, it.ics, event.uid, p.zone)
            }
            ?: return null
        return OwnVersion.Baseline(baseline.ics)
    }

    /** 远端读回的正文与本行在**这个字面路径**上已获确认的写入逐字相同时，这次读回与那次确认的关系。 */
    private enum class OwnBinding {
        /** 读回自带同一个强 ETag：就是本行确认的那一版。 */
        Matched,

        /** 本行的确认记录带着强 ETag，而这次读回的强 ETag 是另一个（或读回没有强标签）：同正文的资源已不是本行确认的那一版。 */
        StandIn,

        /** 这个路径上没有与本行已确认写入逐字相同的记录，或确认记录本身没有标签可比（只余正文证据）。 */
        None,
    }

    /**
     * 远端正文是否为本行在 [href] 上**已获确认**的写入（2xx 已持久化，`PutResult.CONFIRMED`，按尝试号可定位），且整份一致——
     * 并且读回的强 ETag 就是那次确认记下的强 ETag。
     * 新目标（首次创建 / MOVE 新路径 / 备用路径 / 失源重建）能否认领只看它：结果不明或已被拒绝的尝试、别处的同正文副本都不是归属证据。
     * 正文相同不等于同一版：他端可以把本行确认过的正文原样重新写一遍（新 ETag），服务器也可以在不改内容时换标签；
     * 确认记录带强 ETag 时，读回必须是同一个强 ETag，否则这份资源只是「同正文的替身」，不能凭它认领、覆盖或删除源副本。
     * 确认时没有拿到强 ETag 的记录（2xx 不带 ETag 且未能核验出强标签）没有标签可比，退回仅按正文判断；
     * 但多条同文确认里只要有一条带强标签，读回就必须是其中之一——无标签的其余各条不能替它放行。
     * [scope]：（操作世代，目标日历）：给了就只认这两项界定的操作在这条路径上的确认——MOVE 新目标 / 清理阶段的归属证据
     * 只属于发出那次写入的那一代操作，改派后（同一路径上换了一代 MOVE）旧世代的确认对它没有授权；null 表示不限。
     */
    private fun ownConfirmedBinding(
        remote: DavResponse,
        event: Event,
        p: Progress,
        href: String,
        scope: Pair<Long, String>? = null,
    ): OwnBinding {
        val attempts = outbox.putAttemptsAt(event.id, href).filter {
            it.confirmed && it.attemptNo != null && sameResource(remote.body, it.ics, event.uid, p.zone) &&
                (scope == null || (it.generation == scope.first && it.calendarId == scope.second))
        }
        if (attempts.isEmpty()) return OwnBinding.None
        val tagged = attempts.mapNotNull { it.directEtag?.let(EtagNormalizer::strongToken) }
        // 没有任何一条确认记录带可比的强 ETag：无标签可比，按正文认领（与确认时未拿到标签的语义一致）
        if (tagged.isEmpty()) return OwnBinding.Matched
        val remoteStrong = directStrongEtag(remote) ?: return OwnBinding.StandIn
        return if (tagged.any { EtagNormalizer.sameStrong(it, remoteStrong) }) OwnBinding.Matched else OwnBinding.StandIn
    }

    /**
     * 远端正文是否为本行在已绑定路径 [href] 上、**当前操作世代**中结果仍不明的那次提交（`PutResult.UNKNOWN`），且整份一致。
     * 只用于绑定路径上的按值恢复（以这次 GET 自带的强标签条件重推一次）；它不授权认领新目标，也不授权任何删除。
     */
    private suspend fun pendingOwnVersionAt(remoteBody: String, event: Event, p: Progress, calendarId: String, href: String): Boolean {
        val op = outbox.get(event.id) ?: return false
        val pending = outbox.pendingPutSubmission(event.id, op.generation) ?: return false
        return sameResourcePath(calendarId, pending.href, href) && sameResource(remoteBody, pending.ics, event.uid, p.zone)
    }

    /**
     * 绑定路径上可用于按值恢复的证据：已确认的写入 / 已确认基线，或当前世代结果不明的提交。
     * 远端是本行确认过的正文但已换了标签（[OwnBinding.StandIn]）时不算：它是同正文的替身，不以读回的标签覆盖它。
     */
    private suspend fun ownVersionRecoverable(remote: DavResponse, event: Event, p: Progress, calendarId: String, href: String): Boolean {
        if (ownConfirmedBinding(remote, event, p, href) == OwnBinding.StandIn) return false
        return ownVersionAt(remote.body, event, p, calendarId, href) != null || pendingOwnVersionAt(remote.body, event, p, calendarId, href)
    }

    private fun directStrongEtag(resp: DavResponse): String? =
        resp.header("ETag")?.takeIf { !EtagNormalizer.isWeak(it) }?.let(EtagNormalizer::normalize)

    /**
     * 已绑定路径 UPDATE 的预检（行上没有可用的强标签，或只有弱 / 未配对过的标签）时这次 GET 没有带强标签：用一次完整的配对读取补上校验值。
     * `PROPFIND Depth 0` 必须落在请求成员上（[propfindEtagWithBody]：命名空间 / 唯一性 / 显式成功状态严格核实），且——
     * - 配对到的正文与这次 GET 读到的整份资源一致（两次读取之间资源没有变，标签才属于 GET 看到的那一版）；
     * - 读到的是本行在这个路径上的已知版本（本地改动之前已同步的基线、本行已确认的写入；同正文的替身 [OwnBinding.StandIn] 不算，见 [ownVersionRecoverable]）。
     * 任一不满足就不提供校验值，调用方按常规 412 分叉处理；绝不退化为无条件 PUT，也不把孤立标签与另一份正文拼接。
     */
    private suspend fun pairedStrongEtag(
        op: OutboxEntry, event: Event, path: String, url: String, remote: DavResponse, p: Progress,
    ): String? {
        // GET 自带强标签时标签与正文已由这次响应配对，不借另一次读取
        if (directStrongEtag(remote) != null) return null
        val pair = propfindEtagWithBody(url) ?: return null
        val etag = EtagNormalizer.strongToken(pair.first) ?: return null
        val body = pair.second ?: return null
        if (!sameResource(body, remote.body, event.uid, p.zone)) return null
        val paired = DavResponse(HTTP_OK, mapOf("ETag" to etag), body, url)
        if (!ownVersionRecoverable(paired, event, p, op.targetCalendarId, path)) return null
        return etag
    }

    /**
     * 一次写请求的响应在「这次写入是否已被服务器确定处理」意义上的归类。
     * @property confirmed 服务器已确定处理这次写入（2xx 且不是 202，207 时本成员自己的状态是 2xx）
     * @property code 归类所依据的状态：确认时为 [response] 的状态（207 取成员状态），否则为外层 / 成员状态
     * @property response 可用于后续取证的响应（已去掉 207 外层不属于任何成员的 ETag / Location）
     */
    private data class WriteOutcome(val confirmed: Boolean, val code: Int, val response: DavResponse)

    /**
     * 写方法（PUT / DELETE）的响应只有下面几种可以确认：
     *  - 200 / 201 / 204：直接确认；
     *  - 207：解析 multistatus 里 href 与本次请求的最终 URI（含 query）相同的那个唯一 response，取它的资源级状态；
     *    解析不出（格式损坏 / 没有本成员 / 成员重复 / 状态缺失或不可识别）时一律按「结果未知」处理；
     *  - 202（已接受、尚未处理）、206 等其它 2xx：结果未知，这次尝试保持未决。
     * 207 的外层 ETag / Location 不属于任何成员，取证只认之后按原请求 URI 读回的标签。
     */
    private fun writeOutcome(resp: DavResponse, requestUrl: String): WriteOutcome {
        if (resp.code != HTTP_MULTI_STATUS) {
            val confirmed = resp.code in WRITE_CONFIRMED_CODES
            return WriteOutcome(confirmed, resp.code, if (confirmed) resp else DavResponse(resp.code, emptyMap(), resp.body, resp.finalUrl))
        }
        val memberStatus = resp.memberStatus(requestUrl)
            ?: return WriteOutcome(false, HTTP_MULTI_STATUS, DavResponse(HTTP_MULTI_STATUS, emptyMap(), resp.body, resp.finalUrl))
        val confirmed = memberStatus in WRITE_CONFIRMED_CODES
        val member = if (confirmed) resp.withoutMemberHeaders().copy(code = memberStatus) else DavResponse(memberStatus, emptyMap(), resp.body, resp.finalUrl)
        return WriteOutcome(confirmed, memberStatus, member)
    }

    /** 写请求结果未知（202 / 其它非标准 2xx / 解析不出成员状态的 207 / 5xx）时挂到进度上的问题：可重试，退避后按读取结算。 */
    /**
     * 写入结果未知时的议题：202（已接受未处理）是明确的未决类型，可重试且必须退避；
     * 其余落在「未知」分支的 2xx（206 等非标准 2xx、解析不出成员状态的 207）同样是「服务器可能已处理、尚未定论」，一律可重试、须退避，
     * 不能按永久性协议错误冻结——否则墓碑 / 清理任务停在一个结果不明的请求上再也不会被读取结算；
     * 5xx 沿用 [httpIssue] 的既有分类。
     */
    private fun writeOutcomeUnknown(code: Int): SyncIssue = when {
        code == HTTP_ACCEPTED -> httpIssue(SyncPhase.PUSH, code).copy(retryable = true)
        code in 200..299 -> SyncIssue(SyncPhase.PUSH, SyncIssueKind.PROTOCOL, retryable = true, httpStatus = code)
        else -> httpIssue(SyncPhase.PUSH, code)
    }

    /**
     * 2xx 没带强 ETag 的确认：把随后按整份正文核验出的强标签 [verified] 补到这次尝试上（[OutboxRepository.bindConfirmedEtag]）。
     * 确认记录只有带上强标签，之后「读回的标签必须仍是本行确认的那一个」（[ownConfirmedBinding]）才核对得出来；核验不出强标签的确认只能按正文作证据。
     */
    private fun bindVerifiedEtag(event: Event, submitted: PutSubmission, verified: String?) {
        val strong = EtagNormalizer.strongToken(verified) ?: return
        outbox.bindConfirmedEtag(event.id, submitted, strong)
    }

    private suspend fun pushCreate(op: OutboxEntry, event: Event, p: Progress) {
        val path = targetPath(op, event) ?: return permanentError(event, "无法确定目标路径", p, expectedGeneration = op.generation)
        val url = absolute(path) ?: return permanentError(event, "目标路径不在服务器源内", p, expectedGeneration = op.generation)
        val submitted = outbox.beginPut(op, event, path, PutCondition.IF_NONE_MATCH_ANY) ?: return
        val resp = client.put(url, event.icalendarData, ifNoneMatchAny = true)
        val onUploaded: (String?, String?, Long) -> Unit = { etag, directEtag, version ->
            if (events.acknowledgePushed(
                    event.id, etag, path, version,
                    expectedTargetCalendarId = op.targetCalendarId, directResponseEtag = directEtag, expectedGeneration = op.generation,
                    clearEtagOnConfirm = true,
                ) || outbox.get(event.id)?.targetCalendarId == op.targetCalendarId
            ) {
                p.pushed++
            }
        }
        val outcome = writeOutcome(resp, url)
        when {
            outcome.confirmed -> {
                // 200 / 201 / 204（或 207 里本成员 2xx）一到先持久化「这次写入已被服务器确定处理」，再做任何可能失败的后续读取：
                // 标签核对、补 GET 都不改变这一事实。确认后的取证一律按原请求的准确 URI 读取，不假设响应带 Location；
                // 207 的外层 ETag 不属于任何成员，[WriteOutcome.response] 已把它去掉，只认之后配对读到的标签
                val confirmed = outcome.response
                outbox.confirmPutSubmission(event.id, submitted, directStrongEtag(confirmed))
                when (val resolved = resolveVerifiedEtag(confirmed, url, event.icalendarData, event, p.zone)) {
                    is VerifiedEtag.Matched -> {
                        bindVerifiedEtag(event, submitted, resolved.etag)
                        onUploaded(resolved.etag, directStrongEtag(confirmed), event.updatedAtMs)
                    }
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
                            adoptSubmitted(event, path, url, submitted, p, expectedTargetCalendarId = op.targetCalendarId, expectedGeneration = op.generation) { etag, directEtag, version, _ ->
                                onUploaded(etag, directEtag, version)
                            }
                        }
                    }
                }
            }
            outcome.code == HTTP_PRECONDITION_FAILED -> {
                // 这次 PUT 被明确拒绝、没有落盘：它的正文不能当作「目标路径上的资源是本行写的」的证据
                // （同一正文若有更早一次结果不明的提交，那条记录不受影响，仍是证据）
                outbox.rejectPutSubmission(event.id, submitted)
                // 认领未接管时复用它已取得的那次 GET 响应做常规确认，不为同一路径再发一次请求
                val probed = claimOwnFallbackResource(op, event, path, url, submitted, p) ?: return
                adoptSubmitted(event, path, url, submitted, p, expectedTargetCalendarId = op.targetCalendarId, expectedGeneration = op.generation, preloaded = probed) { etag, directEtag, version, _ ->
                    onUploaded(etag, directEtag, version)
                }
            }
            outcome.code == HTTP_NOT_FOUND || outcome.code == HTTP_GONE -> {
                outbox.rejectPutSubmission(event.id, submitted)
                permanentError(event, "远端日历不存在（HTTP ${outcome.code}）", p, expectedTargetCalendarId = op.targetCalendarId, expectedGeneration = op.generation)
            }
            outcome.code in PERMANENT_CODES || isExplicitRejection(outcome.code) -> {
                outbox.rejectPutSubmission(event.id, submitted)
                permanentError(
                    event, httpIssue(SyncPhase.PUSH, outcome.code).message, p, httpIssue(SyncPhase.PUSH, outcome.code),
                    expectedTargetCalendarId = op.targetCalendarId, expectedGeneration = op.generation
                )
            }
            // 202（已接受未处理）/ 其它非标准 2xx / 解析不出成员状态的 207 / 5xx：结果未知，这次尝试保持未决、退避后按读取结算
            else -> retry(op, writeOutcomeUnknown(outcome.code), p, expectedTargetCalendarId = op.targetCalendarId)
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
        val remote = getMember(url)
        if (!remote.isSuccess || !matchesEventIdentity(remote.body, event, p.zone)) return remote
        // 与 MOVE 新目标同一道否决（[ownConfirmedBinding]）：读回的是本行在这个路径上确认过的正文、但读回的强 ETag 已不是确认时
        // 记下的那一个——同正文的替身（他端把本行确认过的正文原样重写、或服务器换了标签）。不凭正文认领、不以读回的标签转 UPDATE
        // 覆盖、不把远端正文写回本地：保留双方正文交用户处理（ERROR + 远端快照；行仍无远端路径）
        // 范围限定在这次 CREATE 的世代与目标日历：换日历重派后同一路径上旧世代的确认对新操作没有授权，也不能替它否决
        if (ownConfirmedBinding(remote, event, p, path, op.generation to op.targetCalendarId) == OwnBinding.StandIn) {
            calendars.clearCalendarCursor(op.targetCalendarId)
            permanentError(
                event, "目标路径上的资源与本行确认过的版本正文相同，但已不是本行确认的那一版（ETag 已变）：未覆盖，请核对后处理", p,
                SyncIssue(SyncPhase.PUSH, SyncIssueKind.PROTOCOL),
                remote, expectedTargetCalendarId = op.targetCalendarId, remoteHref = path, expectedGeneration = op.generation
            )
            return null
        }
        when (ownVersionAt(remote.body, event, p, op.targetCalendarId, path)) {
            // 远端就是这次发出的正文（更早一次同样内容的提交结果不明、其实已落盘）：交给 adoptSubmitted 按仍有效的提交记录常规确认
            is OwnVersion.Submitted -> {
                // 远端就是本行在这个路径上已确认的写入，且与本次发出的正文相同：交给 adoptSubmitted 按已确认版本常规确认；
                // 已确认的是更早一份正文（本地此后又有编辑）时与基线同样处理：先以这次 GET 自带的强标签采纳为本行远端副本，
                // 再由 UPDATE 条件重推本地最新内容（这条路径上资源属于本行已经确认，重推再撞 412 按常规 UPDATE 分叉处理）
                if (sameResource(remote.body, submitted.ics, event.uid, p.zone)) return remote
            }
            null -> {
                // 目标路径上是本事件的一份版本，但本行在这个路径上对它没有任何证据（独立写入的副本、他端修改）：
                // 不能以 If-Match 覆盖，也不能把远端正文写回本地——哪怕它恰好等于当前本地正文或本次提交
                permanentError(
                    event, "目标路径上已有本事件的其它版本", p,
                    SyncIssue(SyncPhase.PUSH, SyncIssueKind.PROTOCOL), remote, expectedTargetCalendarId = op.targetCalendarId,
                    remoteHref = path, expectedGeneration = op.generation
                )
                return null
            }
            // 远端是本行在这个路径上的已确认基线：采纳后重推
            is OwnVersion.Baseline -> Unit
        }
        // 只有这次 GET 自带强 ETag 才能以 If-Match 重推；没有强 ETag 时只做常规确认（不会覆盖任何远端正文）
        val etag = directStrongEtag(remote) ?: return remote
        val adopted = events.adoptOwnFallbackResource(event.id, op.targetCalendarId, path, etag, remote.body, expectedGeneration = op.generation) ?: return remote
        outbox.get(adopted.id)?.let { next -> pushUpdate(next, adopted, p) }
        return null
    }

    private suspend fun pushUpdate(op: OutboxEntry, event: Event, p: Progress) {
        // 规则 1：同日历更新必须使用已保存的远端 href，绝不重新拼 <uid>.ics
        val path = canonical(event.remoteHref) ?: canonical(op.targetHref) ?: defaultPath(event)
            ?: return permanentError(event, "无法确定远端路径", p, expectedGeneration = op.generation)
        val url = absolute(path) ?: return permanentError(event, "远端路径不在服务器源内", p, expectedGeneration = op.generation)
        // 行上的 ETag 是弱校验（`W/"…"`）：它只声称「语义等价」，拉取到的正文可能是缓存里的旧表示，其不透明值不能当强标签去条件写入——
        // 按 412 后的分叉处理：先 GET 当前版本，服务器已是本地这份正文才直接确认；远端仍是本行在这个路径上写过 / 同步过的已知版本时，
        // 才以这次 GET 自带的强 ETag 重推本地正文；否则落冲突（CONFLICT + 快照）交用户确认。
        // 行上的强 ETag 还必须是引擎亲自配对过的（`EventRepository.isPairedTag`：这份正文 + 这个标签在**这个字面路径**上被一起读到 / 确认过）。
        // 升级前留下的、来源无法追溯的强标签（可能只是 PROPFIND 报回的标签，正文却是另一次请求的缓存）同样只按弱证据处理：先 GET 同字面路径重新配对
        if (event.etag != null && (EtagNormalizer.isWeak(event.etag) || !events.isPairedTag(event.id, path, event.etag))) {
            return onUpdateRejected(op, event, path, url, p, retryOnOwnVersion = true)
        }
        // 条件 PUT 结果未知之后：当前操作世代在这条绑定路径上仍有结果不明的尝试时，先 GET 同字面路径再决定，不把上一次的标签原样再发一遍
        if (replayPendingOwnVersion(op, event, path, url, p)) return
        val etag = event.etag ?: run {
            val remote = getMember(url)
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
                        remote = remote, remoteHref = path, expectedTargetCalendarId = op.targetCalendarId, expectedGeneration = op.generation
                    )
                }
                !matchesEventIdentity(remote.body, event, p.zone) -> {
                    if (rescueRehomedSource(event, path, sourceOccupied = true, p)) return
                    calendars.clearCalendarCursor(op.targetCalendarId)
                    return permanentError(
                        event, "远端同路径资源 UID 不一致/不可读", p,
                        SyncIssue(SyncPhase.PUSH, SyncIssueKind.PROTOCOL),
                        expectedTargetCalendarId = op.targetCalendarId, expectedGeneration = op.generation
                    )
                }
                else -> {
                    // 条件写入的校验值只能来自这次 GET 响应本身，且 GET 到的必须是本行已知的版本（本地正文，或本行在这个路径上写过 / 同步过的正文）：
                    // 报告里的强标签不能与另一次 GET 的正文拼接，GET 没带标签时也不借 PROPFIND 的标签去覆盖一份来源不明的正文；
                    // GET 没带强标签时只在完整配对成立的情况下用配对标签（[pairedStrongEtag]：同一资源、同一正文、本行的已知版本）；
                    // 拿不到就按分叉处理，绝不退化为无条件 PUT
                    val strong = directStrongEtag(remote).takeIf {
                        sameResource(remote.body, event.icalendarData, event.uid, p.zone) ||
                            ownVersionRecoverable(remote, event, p, op.targetCalendarId, path)
                    } ?: pairedStrongEtag(op, event, path, url, remote, p)
                    strong ?: return onUpdateRejected(op, event, path, url, p, retryOnOwnVersion = false, preloaded = remote)
                    strong
                }
            }
        }
        val normalizedIfMatch = EtagNormalizer.normalize(etag)
            ?: return retry(op, SyncIssue(SyncPhase.PUSH, SyncIssueKind.PROTOCOL), p, expectedTargetCalendarId = op.targetCalendarId)
        // 与 CREATE / MOVE 一样先持久化本次实际发出的正文：PUT 响应丢失 / 503 之后本地又有编辑时，下一轮 412 才认得出
        // 远端是本行自己的上一次写入（见 [onUpdateRejected]），而不是把它当成他端修改报冲突
        val submitted = outbox.beginPut(op, event, path, PutCondition.IF_MATCH, normalizedIfMatch) ?: return
        val resp = client.put(url, event.icalendarData, ifMatchEtag = normalizedIfMatch)
        handleUpdateResponse(op, event, path, url, resp, p, retryOnOwnVersion = true, submission = submitted, rejectedEtag = normalizedIfMatch)
    }

    /**
     * 绑定路径 UPDATE 的结果未知之后（上一轮条件 PUT 超时 / 503，当前操作世代在[path]上仍有结果不明的尝试）：
     * 按「条件 PUT 结果未知后，GET 同字面路径」先读再决定——这次 GET 之后**不再**把上一次的标签原样拿来再发一次条件 PUT。
     * 读回的结论只有四种，每种都终结本轮的写入尝试：
     * - 失踪（404 / 410）：绑定路径已失，按 UPDATE 失源处理（救援 / CONFLICT + 远端已删除），不发 PUT；
     * - 读不到（网络 / 5xx）或身份 / 实例无法确认：退避待下一轮，或以读回的资源落 ERROR，不发 PUT；
     * - 远端已是当前本地稿（丢失的那次提交实际已落盘、之后没有再编辑）：**按这次读取结算**（强标签确认 / 配对 / 分叉），
     *   不再发 PUT——常规条件 PUT 只会带着改动前的旧标签把同一份正文再写一次，或在 412 之后才按整份正文自愈；
     * - 同正文但不是本行确认的那一版（[OwnBinding.StandIn]）、他端版本：按常规 412 分叉处理（CONFLICT + 快照），不发 PUT；
     * - 本行在这个路径上的已知版本（这一世代未决的那次提交、改动之前已同步的冻结基线）且这次 GET 自带强标签、本地稿又有更新：
     *   以它为条件把当前本地稿重推恰好一次（这次重推也是一次真实 PUT：先记账为新尝试，响应按该尝试号结算；再被拒按常规 412 分叉处理）。
     * 结果不明的提交只用于这一次按值恢复：它不授权认领新目标，也不授权任何删除。
     * 返回 true 表示本轮写入尝试已由这里终结（结算 / 重推 / 退避 / 冲突 / 失源）；false 表示继续常规条件 PUT。
     */
    private suspend fun replayPendingOwnVersion(op: OutboxEntry, event: Event, path: String, url: String, p: Progress): Boolean {
        val pending = outbox.pendingPutSubmission(event.id, op.generation)
        if (pending == null) return false
        if (!sameResourcePath(op.targetCalendarId, pending.href, path)) return false
        val remote = getMember(url)
        when {
            remote.code == HTTP_NOT_FOUND || remote.code == HTTP_GONE -> sourceLost(event, op, path, p)
            !remote.isSuccess -> retry(op, httpIssue(SyncPhase.PUSH, remote.code), p, expectedTargetCalendarId = op.targetCalendarId)
            // 实例身份无法确认（时区无法严格解释）：可能是他端顶替，也可能是本行的副本——不重推、不落冲突快照、不确认，以读回的资源落 ERROR
            slotUncertain(remote.body, event, p.zone) -> {
                calendars.clearCalendarCursor(op.targetCalendarId)
                permanentError(
                    event, "远端同路径资源的实例身份无法确认（时区无法解析）", p,
                    SyncIssue(SyncPhase.PUSH, SyncIssueKind.PROTOCOL),
                    remote = remote, remoteHref = path, expectedTargetCalendarId = op.targetCalendarId, expectedGeneration = op.generation
                )
            }
            // 读回的已不是本行：按常规 412 分叉处理（失源救援 / CONFLICT + 快照），不重推
            !matchesEventIdentity(remote.body, event, p.zone) ->
                onUpdateRejected(op, event, path, url, p, retryOnOwnVersion = false, preloaded = remote)
            sameResource(remote.body, event.icalendarData, event.uid, p.zone) -> {
                // 丢失的那次提交实际已落盘、之后没有再编辑：按这次读取结算这次未决提交
                settlePendingOwnVersion(op, event, path, url, pending, remote, p)
            }
            else -> {
                // 可按值恢复的证据：这一世代未决的提交 / 改动前已同步的冻结基线（[ownVersionRecoverable]），同正文的替身（[OwnBinding.StandIn]）不算
                val strong = directStrongEtag(remote)
                val recoverable = strong != null && ownVersionRecoverable(remote, event, p, op.targetCalendarId, path)
                if (!recoverable) {
                    // 不同正文 / 同正文的替身 / 没有强标签：不重推，以这次 GET 按常规 412 分叉处理（禁用按值重推，直接落冲突）
                    onUpdateRejected(op, event, path, url, p, retryOnOwnVersion = false, rejectedEtag = strong, preloaded = remote)
                    return true
                }
                // 条件补发也是一次真实 PUT：先记账（新尝试，条件 = 这次 GET 自带的强标签），响应按该尝试号结算
                val resubmitted = outbox.beginPut(op, event, path, PutCondition.IF_MATCH, strong) ?: return true
                val r2 = client.put(url, event.icalendarData, ifMatchEtag = strong)
                handleUpdateResponse(
                    op, event, path, url, r2, p, retryOnOwnVersion = false,
                    submission = resubmitted, rejectedEtag = strong,
                )
            }
        }
        return true
    }

    /**
     * 结果未知的条件 PUT 之后读回的正是当前本地稿：那次提交实际已被服务器落盘。按这次读取结算 [pending] 这次尝试，不发 PUT：
     * - GET 自带强标签 ⇒ 直接确认并把标签绑到这次尝试与行上；
     * - 没有强标签 ⇒ 再按 [resolveVerifiedEtag] 核对一次（配对成功才绑定标签；读不到退避；之后读到的是别的正文 ⇒ 分叉处理）。
     * 把这次尝试标为 `CONFIRMED`、把标签绑到它上面，只凭「读回的正文与那次结果不明的提交 [pending] 整份一致」；读回的正文与当前本地稿一致、
     * 却与 [pending] 不同（他端或更早一次提交恰好等于本地稿）时，读到的标签不属于 [pending]——不把它记成 [pending] 的确认，
     * 只按当前稿结算这一行（行自愈为 CLEAN，[pending] 仍停在未知、不会被套上别人的标签）。
     * 结算只对仍是「未知」的这次尝试号、仍是这一世代的行生效；行已被更新一代的操作替换时不改行（那一轮由新操作自己结算）。
     */
    private suspend fun settlePendingOwnVersion(
        op: OutboxEntry, event: Event, path: String, url: String, pending: PutSubmission, read: DavResponse, p: Progress,
    ) {
        when (val verified = resolveVerifiedEtag(read, url, event.icalendarData, event, p.zone)) {
            is VerifiedEtag.Matched -> {
                val resolvedEtag = verified.etag
                if (sameRepresentation(read.body, pending.ics)) {
                    outbox.confirmPutSubmission(event.id, pending, resolvedEtag?.let(EtagNormalizer::strongToken))
                    resolvedEtag?.let { bindVerifiedEtag(event, pending, it) }
                }
                if (events.acknowledgeUpdateInFlight(event.id, op.targetCalendarId, resolvedEtag, path, event.updatedAtMs, expectedGeneration = op.generation) ||
                    outbox.get(event.id)?.targetCalendarId == op.targetCalendarId
                ) {
                    p.pushed++
                }
            }
            is VerifiedEtag.Mismatched -> {
                // 这次读取明确读到了别的正文：不能按「那次提交已落盘」确认；以读到的远端版本按常规分叉 / 失源处理
                if (verified.remote == null) {
                    sourceLost(event, op, path, p)
                } else {
                    handleUpdateFork(op, event, path, verified.remote, p)
                }
            }
            is VerifiedEtag.Unreachable -> retry(op, httpIssue(SyncPhase.PUSH, verified.code), p, expectedTargetCalendarId = op.targetCalendarId)
        }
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
        val outcome = writeOutcome(resp, url)
        when {
            outcome.confirmed -> {
                // 200 / 201 / 204（或 207 里本成员 2xx）一到先持久化「这次写入已被服务器确定处理」；取证按原请求的准确 URI 读取，
                // 207 的外层 ETag 不属于任何成员（[WriteOutcome.response] 已去掉），只认之后配对读到的标签
                val confirmed = outcome.response
                submission?.let { outbox.confirmPutSubmission(event.id, it, directStrongEtag(confirmed)) }
                when (val verified = resolveVerifiedEtag(confirmed, url, event.icalendarData, event, p.zone)) {
                    is VerifiedEtag.Matched -> {
                        val resolvedEtag = verified.etag.also { submission?.let { sub -> bindVerifiedEtag(event, sub, it) } }
                        if (events.acknowledgeUpdateInFlight(event.id, op.targetCalendarId, resolvedEtag, path, event.updatedAtMs, expectedGeneration = op.generation) ||
                            outbox.get(event.id)?.targetCalendarId == op.targetCalendarId
                        ) {
                            p.pushed++
                        }
                    }
                    is VerifiedEtag.Mismatched -> {
                        // PUT 已获 2xx，但随后按准确路径读到的正文与提交的正文不同：目标已被他端顶替 / 分叉，不能按「空标签确认」结算为 CLEAN
                        if (verified.remote == null) {
                            sourceLost(event, op, path, p)
                        } else {
                            handleUpdateFork(op, event, path, verified.remote, p)
                        }
                    }
                    is VerifiedEtag.Unreachable -> {
                        if (events.acknowledgeUpdateInFlight(event.id, op.targetCalendarId, null, path, event.updatedAtMs, expectedGeneration = op.generation) ||
                            outbox.get(event.id)?.targetCalendarId == op.targetCalendarId
                        ) {
                            p.pushed++
                        }
                    }
                }
            }
            outcome.code == HTTP_PRECONDITION_FAILED -> {
                // 这次条件 PUT 被明确拒绝、没有落盘：它的正文不构成新证据；此前结果不明的提交记录不受影响
                submission?.let { outbox.rejectPutSubmission(event.id, it) }
                onUpdateRejected(op, event, path, url, p, retryOnOwnVersion, rejectedEtag)
            }
            // 条件 PUT 直接报 404 / 410（有的服务器对已不存在的资源不回 412）：与「412 后 GET 确认失源」走同一入口——
            // 失源救援（备份墓碑门禁）或行转 CONFLICT，而不是按普通可重试错误退避
            outcome.code == HTTP_NOT_FOUND || outcome.code == HTTP_GONE -> {
                submission?.let { outbox.rejectPutSubmission(event.id, it) }
                sourceLost(event, op, path, p)
            }
            outcome.code in PERMANENT_CODES || isExplicitRejection(outcome.code) -> {
                submission?.let { outbox.rejectPutSubmission(event.id, it) }
                // 永久拒绝（如 403）：本地正文仍是用户手中未经确认的最新版本，行将落 ERROR。先把当前绑定路径上的远端正文（含来源 href）
                // 读成可还原快照——只采信与本行同身份的整份资源；读不到（5xx / 超时 / 异物顶替）才交给 Phase C 按游标失效补存
                val current = try {
                    getMember(url)
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    null
                }
                val snapshot = current?.takeIf { it.isSuccess && matchesEventIdentity(it.body, event, p.zone) }
                permanentError(
                    event, httpIssue(SyncPhase.PUSH, outcome.code).message, p, httpIssue(SyncPhase.PUSH, outcome.code),
                    remote = snapshot, expectedTargetCalendarId = op.targetCalendarId, remoteHref = if (snapshot != null) path else null,
                    expectedOpKind = OutboxOpKind.UPDATE, expectedGeneration = op.generation
                )
            }
            // 202（已接受未处理）/ 其它非标准 2xx / 解析不出成员状态的 207 / 5xx：结果未知，这次尝试保持未决、退避后按读取结算
            else -> retry(op, writeOutcomeUnknown(outcome.code), p, expectedTargetCalendarId = op.targetCalendarId)
        }
    }

    private suspend fun onUpdateRejected(
        op: OutboxEntry, event: Event, path: String, url: String, p: Progress, retryOnOwnVersion: Boolean, rejectedEtag: String? = null,
        preloaded: DavResponse? = null,
    ) {
        // [preloaded]：调用方刚对同一路径做过的 GET 响应，直接复用，不再发第二次请求（结论只基于那一次读回）
        val remote = preloaded ?: getMember(url)
        when {
            remote.isSuccess -> {
                if (sameResource(remote.body, event.icalendarData, event.uid, p.zone)) {
                    // 上次超时实际已写入 / 两端正文已相同：按核验结果确认，不因缺标签而退化条件
                    when (val verified = resolveVerifiedEtag(remote, url, event.icalendarData, event, p.zone)) {
                        is VerifiedEtag.Matched -> {
                            if (events.acknowledgeUpdateInFlight(event.id, op.targetCalendarId, verified.etag, path, event.updatedAtMs, expectedGeneration = op.generation) ||
                                outbox.get(event.id)?.targetCalendarId == op.targetCalendarId
                            ) {
                                p.pushed++
                            }
                        }
                        is VerifiedEtag.Mismatched -> {
                            if (verified.remote == null) {
                                sourceLost(event, op, path, p)
                            } else {
                                handleUpdateFork(op, event, path, verified.remote, p)
                            }
                        }
                        is VerifiedEtag.Unreachable -> {
                            if (events.acknowledgeUpdateInFlight(event.id, op.targetCalendarId, null, path, event.updatedAtMs, expectedGeneration = op.generation) ||
                                outbox.get(event.id)?.targetCalendarId == op.targetCalendarId
                            ) {
                                p.pushed++
                            }
                        }
                    }
                } else {
                    // 远端正是本行在这个路径上写过 / 同步过的已知版本（PUT 响应丢失 / 503 之后本地又有编辑；或改动前已同步的正文）：不是他端修改，没有丢失任何未知内容，
                    // 以它此刻的强 ETag 重推一次本地最新正文；重推仍被拒 ⇒ 按常规 412 分叉处理（CONFLICT + 快照）。
                    // 回读到的强 ETag 与刚被拒绝的是同一个 ⇒ 同一个条件重推只会再被拒一次：不重推，直接按常规 412 分叉处理。
                    // GET 没带强标签时校验值只能来自完整配对（[pairedStrongEtag]）；配对到的标签同样不与刚被拒绝的相同
                    val ownVersionEtag = directStrongEtag(remote)?.takeIf {
                        retryOnOwnVersion && it != rejectedEtag && ownVersionRecoverable(remote, event, p, op.targetCalendarId, path)
                    } ?: pairedStrongEtag(op, event, path, url, remote, p)?.takeIf { retryOnOwnVersion && !EtagNormalizer.sameStrong(it, rejectedEtag) }
                    if (ownVersionEtag != null) {
                        // 条件补发也是一次真实 PUT：先记账（新尝试，条件 = 这次 GET 自带的强标签），响应按该尝试号结算
                        val resubmitted = outbox.beginPut(op, event, path, PutCondition.IF_MATCH, ownVersionEtag) ?: return
                        handleUpdateResponse(
                            op, event, path, url, client.put(url, event.icalendarData, ifMatchEtag = ownVersionEtag), p, retryOnOwnVersion = false,
                            submission = resubmitted, rejectedEtag = ownVersionEtag,
                        )
                        return
                    }
                    handleUpdateFork(op, event, path, remote, p)
                }
            }
            remote.code == HTTP_NOT_FOUND || remote.code == HTTP_GONE -> sourceLost(event, op, path, p)
            else -> {
                retry(op, httpIssue(SyncPhase.PUSH, remote.code), p, expectedTargetCalendarId = op.targetCalendarId)
            }
        }
    }

    /** UPDATE 后读到的远端正文与本行提交 / 本地正文分叉：保留双方，按实例身份决定是落快照冲突还是失源救援，绝不覆盖或空标签确认。 */
    private suspend fun handleUpdateFork(op: OutboxEntry, event: Event, path: String, remote: DavResponse, p: Progress) {
        if (slotUncertain(remote.body, event, p.zone)) {
            // 绑定路径上的资源实例身份无法确认（时区无法严格解释）：可能是他端顶替，也可能是本行的副本——
            // 不触发失源回迁（那会在服务器上留下重复副本）、不覆盖，以它作快照落 ERROR
            calendars.clearCalendarCursor(op.targetCalendarId)
            permanentError(
                event, "远端同路径资源的实例身份无法确认（时区无法解析）", p,
                SyncIssue(SyncPhase.PUSH, SyncIssueKind.PROTOCOL),
                remote = remote, remoteHref = path, expectedTargetCalendarId = op.targetCalendarId, expectedGeneration = op.generation
            )
            return
        }
        if (!matchesEventIdentity(remote.body, event, p.zone) && rescueRehomedSource(event, path, sourceOccupied = true, p)) return
        if (events.markUpdateConflictIfUnchanged(
                event.id, op.targetCalendarId, path, mainUid(remote.body, path, p.zone), EtagNormalizer.forStorage(remote.header("ETag")), remote.body, false, p.zone,
            )
        ) {
            p.pushConflicts++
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
    ): DavResponse? {
        val remote = getMember(url)
        if (!remote.isSuccess) return remote
        if (slotUncertain(remote.body, event, p.zone)) {
            // 迁入路径上的资源实例身份无法确认：既可能是本行的槽位，也可能是另一个实例——不认领、不覆盖、不删源，
            // 以它作快照落 ERROR（来源 = 迁入路径），源副本原样保留
            calendars.clearCalendarCursor(op.targetCalendarId)
            permanentError(
                event, "迁入路径上资源的实例身份无法确认（时区无法解析）", p,
                SyncIssue(SyncPhase.PUSH, SyncIssueKind.PROTOCOL),
                remote, expectedTargetCalendarId = op.targetCalendarId, remoteHref = path, expectedOpKind = OutboxOpKind.MOVE, expectedGeneration = op.generation
            )
            return null
        }
        if (!matchesEventIdentity(remote.body, event, p.zone)) return remote
        // 迁入路径是新目标：只有本行在这个字面路径上「已确认」的写入（2xx 已持久化，且读回的强 ETag 仍是那次确认记下的那一个）才是归属证据。
        // 结果不明的提交、同正文的独立副本、同一路径上的历史基线都不是——新目标上读到逐字相同的正文不能按值认领
        // （它对客户端与「他端恰好同正文」不可区分）；确认过的正文换了标签也只是「同正文的替身」：不认领、不发 If-Match、不删源，
        // 源与目标各自保留，行落 ERROR 交用户处理
        // 只认当前这代 MOVE（操作世代 + 目标日历）在这个路径上的确认：改派后旧世代的确认记录对它没有授权
        when (ownConfirmedBinding(remote, event, p, path, op.generation to op.targetCalendarId)) {
            OwnBinding.Matched -> {
                // 远端是本行在这个路径上已确认的写入（同一个强标签），本地此后又有编辑：以这次 GET 自带的强标签先把本地最新正文条件写上去，
                // 成功后才确认步骤 1；其间远端又被改动（再次 412）只退避重试，不删源、不落冲突。
                // 远端就是当前本地稿时不重推，交常规确认按整份正文采纳
                val strong = directStrongEtag(remote)
                if (strong != null && !sameResource(remote.body, event.icalendarData, event.uid, p.zone)) {
                    return repushConfirmedTarget(op, event, path, url, strong, p) { etag, directEtag, version, confirmedIcs ->
                        events.acknowledgeMoveStep1(
                            event.id, etag, path, version,
                            expectedTargetCalendarId = op.targetCalendarId, directResponseEtag = directEtag, confirmedIcs = confirmedIcs,
                            expectedGeneration = op.generation,
                        )
                    }
                }
                return remote
            }
            OwnBinding.StandIn -> {
                calendars.clearCalendarCursor(op.targetCalendarId)
                permanentError(
                    event, "迁入路径上的资源与本行确认过的版本正文相同，但已不是本行确认的那一版（ETag 已变）：未覆盖、未删除源副本，请核对两个日历中的副本", p,
                    SyncIssue(SyncPhase.PUSH, SyncIssueKind.PROTOCOL),
                    remote, expectedTargetCalendarId = op.targetCalendarId, remoteHref = path, expectedOpKind = OutboxOpKind.MOVE, expectedGeneration = op.generation
                )
                return null
            }
            OwnBinding.None -> Unit
        }
        run {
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
                        expectedOpKind = OutboxOpKind.MOVE, expectedGeneration = op.generation
                    )
                    return null
                }
            }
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
    /**
     * 新目标（首次创建 / MOVE 新路径 / 备用路径）上读到的资源是本行**已确认**的写入，而本地此后又有编辑：
     * 以这次 GET 自带的强 ETag 把本地最新正文条件写上去。不先持久化采纳：成功后才把这份已验证的正文交给 [onAdopted] 确认
     * （CREATE ⇒ 行绑定目标路径；MOVE ⇒ 步骤 1 确认，之后才进入步骤 2）；其间远端又被改动（再次 412）只退避重试——
     * 不删源、不落冲突、不持久化任何采纳。这次重推也是一次真实 PUT：先记账为新尝试，响应按该尝试号结算。
     * 返回 null 表示已处理（已采纳 / 已退避 / 已落错误）；返回非 null 表示未接管，调用方按常规确认继续。
     */
    private suspend fun repushConfirmedTarget(
        op: OutboxEntry,
        event: Event,
        path: String,
        url: String,
        strong: String,
        p: Progress,
        onAdopted: (String?, String?, Long, String) -> Unit,
    ): DavResponse? {
        // 核验期间用户可能已改派 / 取消：目标日历已变就不按旧目标写，交常规确认
        val currentOp = outbox.get(event.id)
        if (currentOp == null || currentOp.targetCalendarId != op.targetCalendarId) return null
        val resubmitted = outbox.beginPut(op, event, path, PutCondition.IF_MATCH, strong) ?: return null
        val resp = client.put(url, event.icalendarData, ifMatchEtag = strong)
        val outcome = writeOutcome(resp, url)
        when {
            outcome.confirmed -> {
                val confirmed = outcome.response
                outbox.confirmPutSubmission(event.id, resubmitted, directStrongEtag(confirmed))
                adoptSubmitted(event, path, url, resubmitted, p, expectedTargetCalendarId = op.targetCalendarId, expectedGeneration = op.generation) { etag, directEtag, version, confirmedIcs ->
                    onAdopted(etag, directEtag, version, confirmedIcs)
                }
            }
            outcome.code == HTTP_PRECONDITION_FAILED || outcome.code == HTTP_NOT_FOUND || outcome.code == HTTP_GONE -> {
                // 对账所依据的远端版本在 GET 与 PUT 之间又被改动（或目标已不在）：保留本次操作按退避重试
                outbox.rejectPutSubmission(event.id, resubmitted)
                retry(op, httpIssue(SyncPhase.PUSH, outcome.code).copy(retryable = true), p, expectedTargetCalendarId = op.targetCalendarId)
            }
            outcome.code in PERMANENT_CODES || isExplicitRejection(outcome.code) -> {
                outbox.rejectPutSubmission(event.id, resubmitted)
                permanentError(
                    event, httpIssue(SyncPhase.PUSH, outcome.code).message, p, httpIssue(SyncPhase.PUSH, outcome.code),
                    expectedTargetCalendarId = op.targetCalendarId, expectedGeneration = op.generation
                )
            }
            // 202 / 其它非标准 2xx / 解析不出成员状态的 207 / 5xx：结果未知，这次尝试保持未决
            else -> retry(op, writeOutcomeUnknown(outcome.code), p, expectedTargetCalendarId = op.targetCalendarId)
        }
        return null
    }

    private suspend fun sourceCheck(op: OutboxEntry, targetBody: String, event: Event, path: String, p: Progress): SourceCheck {
        val sourceHref = canonical(op.oldRemoteHref)?.takeIf { it != path }
        val sourceUrl = sourceHref?.let(::absolute) ?: return SourceCheck.Diverged(null, null)
        val source = getMember(sourceUrl)
        if (source.code == HTTP_NOT_FOUND || source.code == HTTP_GONE) return SourceCheck.Diverged(null, sourceHref)
        if (!source.isSuccess) {
            if (source.code in PERMANENT_CODES && source.code < 500) {
                permanentError(
                    event, httpIssue(SyncPhase.PUSH, source.code).message, p, httpIssue(SyncPhase.PUSH, source.code),
                    expectedTargetCalendarId = op.targetCalendarId, expectedGeneration = op.generation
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
                ?: return permanentError(event, "无法确定目标路径", p, expectedGeneration = op.generation)
            val url = absolute(path) ?: return permanentError(event, "目标路径不在服务器源内", p, expectedGeneration = op.generation)
            val submitted = outbox.beginPut(op, event, path, PutCondition.IF_NONE_MATCH_ANY) ?: return
            val resp = client.put(url, event.icalendarData, ifNoneMatchAny = true)
            val outcome = writeOutcome(resp, url)
            // [confirmedIcs]：步骤 1 实际获确认的服务器正文（直接 PUT 即本次发出的正文；对账采纳时由 adoptSubmitted 给出），随确认写入提交记录
            fun handleStep1Ack(etag: String?, directEtag: String?, version: Long, confirmedIcs: String = event.icalendarData) {
                events.acknowledgeMoveStep1(
                    event.id, etag, path, version,
                    expectedTargetCalendarId = op.targetCalendarId, directResponseEtag = directEtag, confirmedIcs = confirmedIcs,
                    expectedGeneration = op.generation,
                )
            }
            when {
                outcome.confirmed -> {
                    // 2xx 一到先持久化「这次写入已被服务器接受」，再做任何可能失败的后续读取
                    val confirmed = outcome.response
                    outbox.confirmPutSubmission(event.id, submitted, directStrongEtag(confirmed))
                    when (val resolved = resolveVerifiedEtag(confirmed, url, event.icalendarData, event, p.zone)) {
                        is VerifiedEtag.Matched -> {
                            bindVerifiedEtag(event, submitted, resolved.etag)
                            handleStep1Ack(resolved.etag, directStrongEtag(confirmed), event.updatedAtMs)
                        }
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
                                val adopted = adoptSubmitted(event, path, url, submitted, p, expectedTargetCalendarId = op.targetCalendarId, expectedGeneration = op.generation) { etag, directEtag, version, confirmedIcs ->
                                    handleStep1Ack(etag, directEtag, version, confirmedIcs)
                                }
                                if (!adopted) return
                            }
                        }
                    }
                }
                outcome.code == HTTP_PRECONDITION_FAILED -> {
                    // 这次 PUT 被明确拒绝、没有落盘：它的正文不能当作「迁入路径上的资源是本行写的」的证据
                    // （同一正文若有更早一次结果不明的提交，那条记录不受影响，仍是证据）
                    outbox.rejectPutSubmission(event.id, submitted)
                    // 整份资源对账已确认目标正文（或已按错误 / 退避处理）⇒ 不再走常规提交对账；是否继续步骤 2 由下方重读后的行与 outbox 状态决定。
                    // 未接管时复用对账已取得的那次 GET 响应做常规确认，不为同一路径再发一次请求
                    reconcileMoveTarget(op, event, path, url, submitted, p)?.let { probed ->
                        val adopted = adoptSubmitted(event, path, url, submitted, p, expectedTargetCalendarId = op.targetCalendarId, expectedGeneration = op.generation, preloaded = probed) { etag, directEtag, version, confirmedIcs ->
                            handleStep1Ack(etag, directEtag, version, confirmedIcs)
                        }
                        if (!adopted) return
                    }
                }
                outcome.code == HTTP_NOT_FOUND || outcome.code == HTTP_GONE -> {
                    // 目标日历已不存在：这是服务器对这次迁移的明确拒绝，和永久错误一样到此为止——
                    // 记录按拒绝处理（不再是证据），行落 ERROR 等用户处理，不进入退避重试
                    outbox.rejectPutSubmission(event.id, submitted)
                    return permanentError(
                        event, "远端日历不存在（HTTP ${outcome.code}）", p, httpIssue(SyncPhase.PUSH, outcome.code),
                        expectedTargetCalendarId = op.targetCalendarId, expectedGeneration = op.generation
                    )
                }
                outcome.code in PERMANENT_CODES || isExplicitRejection(outcome.code) -> {
                    outbox.rejectPutSubmission(event.id, submitted)
                    return permanentError(
                        event, httpIssue(SyncPhase.PUSH, outcome.code).message, p, httpIssue(SyncPhase.PUSH, outcome.code),
                        expectedTargetCalendarId = op.targetCalendarId, expectedGeneration = op.generation
                    )
                }
                // 202 / 其它非标准 2xx / 解析不出成员状态的 207 / 5xx：结果未知，这次尝试保持未决
                else -> return retry(op, writeOutcomeUnknown(outcome.code), p, expectedTargetCalendarId = op.targetCalendarId)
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
        // 确认迁移时只认目标行自己的 ETag：步骤 1 之后目标行若还没有标签，宁可留空，也不拿源副本的旧标签顶替
        val newEtag = current.etag
        val oldPath = canonical(currentOp.oldRemoteHref)
        val uploadedVersion = outbox.putSubmission(current.id)?.eventVersion ?: current.updatedAtMs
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
                getMember(oldUrl)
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
        suspend fun refuseCleanupAfterTargetChanged(preloaded: DavResponse? = null) =
            refuseCleanupTargetChanged(current, newPath, p, preloaded, expectedGeneration = op.generation)
        /**
         * 源 `DELETE` 已获成功确认（或源本就不在）之后复核目标：只有目标仍是获确认的那一版才完成步骤 2；落库的是这次核验读到的目标标签。
         * [cleanupOp] 是复核所依据的 outbox 行（置位 [OutboxEntry.sourceDeleted] 后重读的那一份）。
         */
        suspend fun finishAfterSourceDelete(cleanupOp: OutboxEntry) {
            val source = oldPath ?: return
            // DELETE 在途期间本地操作或行已被替换（并发「还原远端版本」/ 改派 / 再编辑 / 删除）：确认事实属于被替换的那一代操作，
            // 不按它复核目标，也不在被替换的行上落错误；交给步骤 2 确认里的对应分支处理（被还原抢占 ⇒ 撤回墓碑、以目标副本为源重新入队）。
            // 行上已是别的世代的 outbox 时，这次确认对本代之外的一切都不生效：新一代操作的状态与 outbox 原样保留，由它自己的流程收尾
            val latest = outbox.get(current.id)
            if (latest != cleanupOp || events.get(current.id) != current) {
                // 仅当清理已被并发「还原远端版本」抢占时，才进入步骤 2 确认里的抢占恢复分支（撤回墓碑、以目标副本为源重新入队）；
                // 只是被新世代替换（再编辑 / 改派 / 删除）则直接返回：迟到的确认不结算新世代，新一代操作的状态与 outbox 原样保留
                if (events.wasMoveStep2Preempted(current.id, source) &&
                    events.acknowledgeMoveStep2(current.id, newEtag, newPath, uploadedVersion, source)
                ) {
                    p.pushed++
                }
                return
            }
            when (val after = verifyConfirmedTarget(current, cleanupOp, newPath, p, afterDelete = true)) {
                is TargetCheck.Confirmed -> {
                    // 复核在途期间行被改派成新一代操作时同样不落本代确认（源 DELETE 确已成事实，但新一代的行与 outbox 不被改写）
                    val settled = outbox.get(current.id)
                    if (settled == null || settled.generation == cleanupOp.generation) {
                        events.acknowledgeMoveStep2(current.id, after.observedEtag, newPath, uploadedVersion, source, expectedGeneration = cleanupOp.generation)
                    }
                    p.pushed++
                }
                is TargetCheck.Changed -> {
                    // 源副本已删而目标已不是获确认的那一版：不静默 CLEAN、不回写旧正文，以目标此刻的正文作快照落可恢复错误。
                    // 复核在途期间行已是新一代操作时整笔放弃（不冻结新一代的状态与快照）
                    events.markError(
                        current.id, "源副本删除后目标副本已被改动，请核对目标日历中的副本", after.remote.body,
                        EtagNormalizer.forStorage(after.remote.header("ETag")), replaceSnapshot = true, remoteHref = newPath,
                        expectedGeneration = cleanupOp.generation,
                    )
                    p.pushConflicts++
                }
                is TargetCheck.Absent -> {
                    p.pushed++
                    rescueTargetLostAfterSourceDeleted(current, newPath, source, pathOccupied = after.occupied, p)
                }
                is TargetCheck.Unknown -> {
                    // 目标副本读到了但实例身份无法确认：不确认迁移，也不重建（它可能就是本行的槽位，重建会在服务器上留下重复副本），
                    // 以它作可还原快照落 ERROR，由用户确认
                    calendars.clearCalendarCursor(cleanupOp.targetCalendarId)
                    permanentError(
                        current, "目标副本的实例身份无法确认，未确认迁移", p,
                        SyncIssue(SyncPhase.PUSH, SyncIssueKind.PROTOCOL),
                        remote = after.remote, expectedTargetCalendarId = cleanupOp.targetCalendarId, remoteHref = newPath, expectedGeneration = op.generation
                    )
                }
                is TargetCheck.Retry -> retry(cleanupOp, after.issue, p, expectedTargetCalendarId = cleanupOp.targetCalendarId)
            }
        }
        if (oldPath != null && oldPath != newPath && currentOp.sourceDeleted && !events.wasMoveStep2Preempted(current.id, oldPath)) {
            // 源 DELETE 上一轮已获成功确认并落库：续跑只复核目标副本，不再对源路径发出任何 DELETE（无条件或条件都不行）——
            // 他端可能在原路径重建了资源（新标签、甚至同文），它不是本行的清理对象
            finishAfterSourceDelete(currentOp)
            return
        }
        if (oldPath != null && oldPath != newPath && !events.wasMoveStep2Preempted(current.id, oldPath)) {
            // 普通 MOVE 的源删除统一入口（首轮、退避重试、弱 / 缺源标签、延后清理都走这里）：
            // 整组预检 → 源 GET 预检 → 目标 GET 最后复核 → 复查本地同一世代 → DELETE(If-Match) → 事后目标复核
            val gate = try {
                cleanupGate(current, currentOp, newPath, oldPath, p, deferredMoveCleanups)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                retry(op, syncIssue(SyncPhase.PUSH, e), p, expectedTargetCalendarId = op.targetCalendarId)
                return
            }
            if (gate == null) return
            if (gate.sourceIfMatch != null) {
                val oldUrl = absolute(oldPath) ?: return permanentError(current, "原路径不在服务器源内", p, expectedGeneration = op.generation)
                val step2 = try {
                    deleteMovedSourceChecked(oldUrl, gate.sourceIfMatch, current, gate.confirmed, currentOp, p, gateSource = gate.source)
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    retry(op, syncIssue(SyncPhase.PUSH, e), p, expectedTargetCalendarId = op.targetCalendarId)
                    return
                }
                when (step2) {
                    is Step2.Done -> {
                        // 源 DELETE 已获成功确认：先把这一阶段落库，再复核目标。其间目标读取失败只退避；续跑（上面的 sourceDeleted 分支）
                        // 只复核目标，不再对源路径发 DELETE——他端可能已在原路径重建资源
                        outbox.markSourceDeleted(current.id, currentOp.oldRemoteHref ?: oldPath, expectedGeneration = currentOp.generation)
                        finishAfterSourceDelete(outbox.get(current.id) ?: currentOp)
                        return
                    }
                    is Step2.Conflict -> {
                        // 同身份的正文，或身份无法确认的正文（可能就是本行的槽位），都作为可还原快照保存；确定是异物的才不保存
                        val matchedRemote = step2.remoteIcs?.takeIf {
                            matchesEventIdentity(it, current, p.zone) || slotUncertain(it, current, p.zone)
                        }
                        events.markError(
                            current.id, step2.message, matchedRemote,
                            if (matchedRemote != null) step2.remoteEtag else null,
                            replaceSnapshot = true, remoteHref = step2.remoteHref ?: oldPath, expectedGeneration = currentOp.generation,
                        )
                        if (step2.permanent) {
                            p.pushErrors++
                            p.issues += httpIssue(SyncPhase.PUSH, checkNotNull(step2.status)).copy(retryable = false)
                        } else {
                            // 仅清理态 MOVE 保留在 outbox：`pushOutbox` 跳过 ERROR 行，不会在用户处理前盲目重推；
                            // 源资源仍由本引擎负责，`ownedHrefs(源日历)` 不会把尚未清理的源端资源当作新事件重复拉回
                            p.pushConflicts++
                        }
                        return
                    }
                    is Step2.Abort -> {
                        if (step2.retreated) return
                        // DELETE 在途被并发「还原远端版本」抢占且源副本已不在（响应丢失 / 迟到）：由被抢占分支收尾（个人备份救回为主行）
                        if (recoverPreemptedDelete(oldUrl)) return
                        // 请求阶段落库失败：行仍是这一代但已被别的操作改写，只按这一世代退避（不走 412 补发）
                        retry(op, supersededCleanupIssue, p, expectedTargetCalendarId = op.targetCalendarId)
                        return
                    }
                    is Step2.Retry -> {
                        // DELETE 在途被并发「还原远端版本」抢占且源副本已不在（响应丢失 / 迟到）：由被抢占分支收尾（个人备份救回为主行）
                        if (recoverPreemptedDelete(oldUrl)) return
                        // 行已切换到新日历，outbox 为清理态：下轮只重做步骤 2
                        retry(op, step2.issue, p, expectedTargetCalendarId = op.targetCalendarId)
                        return
                    }
                }
            }
            // 源 DELETE 已发出、或源本就不在（门禁里已当场落库 source_deleted）之后复核目标；传入刷新后的待办
            finishAfterSourceDelete(outbox.get(current.id) ?: currentOp)
            return
        }
        if (oldPath != null && oldPath != newPath && events.wasMoveStep2Preempted(current.id, oldPath)) {
            // 被抢占的清理（行上已换到新日历、outbox 不再是清理态 MOVE）：与普通路径同一道门禁——目标副本须仍是获确认的那一版
            // （整份正文 + 标签），源副本只带独立确认的强标签、或经 GET 核验后带条件删除；同批兄弟成员的目标同样须在。
            // 没有任何获确认的目标版本时不删源，保留源副本并落冲突
            val confirmed = confirmedTarget(current, currentOp, newPath)
            if (op.targetHref == null) {
                // 仅清理态 MOVE 在重推/恢复前先核验目标副本仍存在于服务器：若他端已把 B 删掉或替换为异物，绝不删掉 A 上唯一副本
                val newUrl = absolute(newPath) ?: return permanentError(current, "目标路径不在服务器源内", p, expectedGeneration = op.generation)
                val checkTarget = getMember(newUrl)
                when {
                    checkTarget.isSuccess && matchesEventIdentity(checkTarget.body, current, p.zone) -> {
                        // 目标副本仍在，但可能已不是本次清理所依据的那一份（步骤 1 之后、退避重试期间被他端改动）：
                        // 目标已换版（正文或标签）时不删源、落冲突，见 [holdsConfirmed]
                        if (confirmed == null || !holdsConfirmed(checkTarget, confirmed)) {
                            refuseCleanupAfterTargetChanged(checkTarget)
                            return
                        }
                    }
                    checkTarget.isSuccess && slotUncertain(checkTarget.body, current, p.zone) ->
                        // 目标副本读到了但实例身份无法确认：不删源副本（它可能是本行唯一的另一份副本），也不退回重建，退避待定论
                        return retry(op, slotUnresolvedIssue, p, expectedTargetCalendarId = op.targetCalendarId)
                    checkTarget.code == HTTP_NOT_FOUND || checkTarget.code == HTTP_GONE || checkTarget.isSuccess -> {
                        // 目标副本已失：源副本仍在则整行退回源日历；源副本也已被他端删掉/顶替则两端皆无，直接在目标日历重建
                        val sourceUrl = absolute(oldPath) ?: return permanentError(current, "原路径不在服务器源内", p, expectedGeneration = op.generation)
                        val source = getMember(sourceUrl)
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
            val oldUrl = absolute(oldPath) ?: return permanentError(current, "原路径不在服务器源内", p, expectedGeneration = op.generation)
            if (!currentOp.sourceDeleted) {
                // 源 DELETE 尚未获确认：带独立确认的源强标签删除；源只有弱 / 缺标签时由门禁 GET 核验后带条件删除
                val authorized = confirmed ?: return refuseCleanupAfterTargetChanged()
                val step2 = try {
                    deleteMovedSourceChecked(
                        oldUrl,
                        EtagNormalizer.strongToken(currentOp.oldEtag)?.takeIf { events.isPairedTag(current.id, oldPath, currentOp.oldEtag) },
                        current, authorized, currentOp, p,
                    )
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    if (recoverPreemptedDelete(oldUrl)) return
                    throw e
                }
                when (step2) {
                    is Step2.Done -> outbox.markSourceDeleted(current.id, currentOp.oldRemoteHref ?: oldPath, expectedGeneration = currentOp.generation)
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
                            replaceSnapshot = true, remoteHref = step2.remoteHref ?: oldPath, expectedGeneration = currentOp.generation,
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
                    is Step2.Abort -> {
                        if (step2.retreated) return
                        if (recoverPreemptedDelete(oldUrl)) return
                        retry(op, supersededCleanupIssue, p, expectedTargetCalendarId = op.targetCalendarId)
                        return
                    }
                    is Step2.Retry -> {
                        if (recoverPreemptedDelete(oldUrl)) return
                        // 行已切换到新日历，outbox 为清理态：下轮只重做步骤 2
                        retry(op, step2.issue, p, expectedTargetCalendarId = op.targetCalendarId)
                        return
                    }
                }
            }
            // 源副本已不在（DELETE 已获确认并落库，或他端已删）：与普通路径一样做事后目标复核再确认步骤 2，
            // 不再对源路径发任何 DELETE——他端可能已在原路径重建资源
        }
        if (oldPath != null && oldPath != newPath) {
            // 源副本已删除：确认前复核目标副本仍是获确认的那一版（整份正文 + 标签，与普通路径的事后复核同一道核验），
            // 防「预检 200 → 源 DELETE 发出」之间目标被他端删去 / 顶替而双端丢光。完成时落库的是这次核验读到的目标标签，
            // 不以「身份相同」放行、也不落步骤 1 的旧标签
            when (val after = verifyConfirmedTarget(current, currentOp, newPath, p, afterDelete = true)) {
                is TargetCheck.Confirmed -> events.acknowledgeMoveStep2(current.id, after.observedEtag, newPath, uploadedVersion, oldPath)
                is TargetCheck.Changed -> {
                    // 源副本已删而目标已不是获确认的那一版：不确认步骤 2，以这次读到的目标副本作快照落可恢复错误
                    events.markError(
                        current.id, "源副本删除后目标副本已被改动，请核对目标日历中的副本", after.remote.body,
                        EtagNormalizer.forStorage(after.remote.header("ETag")), replaceSnapshot = true, remoteHref = newPath,
                        expectedGeneration = currentOp.generation,
                    )
                    p.pushConflicts++
                    return
                }
                is TargetCheck.Unknown -> {
                    // 目标副本读到了但实例身份无法确认：不确认迁移，也不重建（它可能就是本行的槽位，重建会在服务器上留下重复副本）；
                    // 以它作可还原快照落 ERROR，由用户确认
                    calendars.clearCalendarCursor(currentOp.targetCalendarId)
                    permanentError(
                        current, "目标副本的实例身份无法确认，未确认迁移", p,
                        SyncIssue(SyncPhase.PUSH, SyncIssueKind.PROTOCOL),
                        remote = after.remote, expectedTargetCalendarId = currentOp.targetCalendarId, remoteHref = newPath
                    )
                    return
                }
                is TargetCheck.Absent -> {
                    p.pushed++
                    rescueTargetLostAfterSourceDeleted(current, newPath, oldPath, pathOccupied = after.occupied, p)
                    return
                }
                is TargetCheck.Retry -> {
                    retry(op, after.issue, p, expectedTargetCalendarId = op.targetCalendarId)
                    return
                }
            }
        } else {
            events.acknowledgePushed(current.id, newEtag, newPath, uploadedVersion, expectedGeneration = currentOp.generation)
        }
        p.pushed++
    }

    /**
     * 目标副本在源副本删除前已被改动：不删源（它可能是这一版本在服务器上唯一的副本），以目标副本（同身份或身份无法确认时）作快照落错误；
     * 仅清理态 MOVE 保留在 outbox，交用户处理；确定是异物的目标不发布成「可还原的远端版本」。
     */
    private suspend fun refuseCleanupTargetChanged(
        current: Event, newPath: String, p: Progress, preloaded: DavResponse? = null, expectedGeneration: Long? = null,
    ) {
        val target = preloaded ?: newPath.let(::absolute)?.let { targetUrl ->
            try {
                getMember(targetUrl)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                null
            }
        }
        val matched = target?.takeIf { it.isSuccess && (matchesEventIdentity(it.body, current, p.zone) || slotUncertain(it.body, current, p.zone)) }
        events.markError(
            current.id, "目标副本在源副本删除前已被改动，源副本未删除", matched?.body,
            matched?.header("ETag")?.let(EtagNormalizer::forStorage),
            replaceSnapshot = true, remoteHref = newPath, expectedGeneration = expectedGeneration,
        )
        p.pushConflicts++
    }

    /**
     * 步骤 2 的删除授权所依据的目标获确认版本：正文与其强标签（目标一路没有强标签时为 null）；
     * [weakTag] 是确认时只拿到弱标签的那一枚（原样保存）——它不能升级成 `If-Match`，但之后的复核里弱标签换了就不是获确认的那一版。
     */
    private class ConfirmedTarget(val href: String, val ics: String, val etag: String?, val weakTag: String? = null)

    /** 目标副本此刻的复核结果。 */
    private sealed interface TargetCheck {
        /** 目标仍是获确认的那一版；[observedEtag] 为这次 GET 读到的标签（原样保存，可为空或弱）。 */
        class Confirmed(val observedEtag: String?) : TargetCheck

        /** 同身份但已不是获确认的那一版（正文不同，或确认过的强标签变了）。 */
        class Changed(val remote: DavResponse) : TargetCheck

        /** 读到了但实例身份无法确认。 */
        class Unknown(val remote: DavResponse) : TargetCheck

        /** 目标已不在（404 / 410，[occupied] = false）或被异物顶替（200 但身份不符，[occupied] = true）。 */
        class Absent(val occupied: Boolean) : TargetCheck

        /** 目标暂不可读：退避。 */
        class Retry(val issue: SyncIssue, val code: Int) : TargetCheck
    }

    /** [cleanupGate] 放行：[sourceIfMatch] 为源 DELETE 所用的强标签（源已不在时为 null，直接做事后目标复核）。 */
    private class CleanupGate(val sourceIfMatch: String?, val confirmed: ConfirmedTarget, val source: DavResponse)

    /**
     * 步骤 2 的删除授权所依据的目标版本：只认目标字面路径上**已获确认**的写入——步骤 1 的确认事实
     * （`acknowledgeMoveStep1` 补记的 `PutResult.CONFIRMED` 尝试，及其后同一目标路径上已确认的 UPDATE），取最新一次；
     * 没有尝试记录的遗留清理态只有该待办仍是清理态 MOVE、且该行仍绑定目标路径时才取行正文与行上的强标签。
     * 步骤 1 之后才产生的本地编辑从未到过目标副本，不能作为授权正文。
     * 尝试记录只认当前操作世代、同一目标日历的那一些：同一路径上改派后（新的一代 MOVE），旧世代的确认对它没有授权。
     */
    private suspend fun confirmedTarget(current: Event, op: OutboxEntry, newPath: String): ConfirmedTarget? {
        val opTag = op.confirmedTargetEtag?.let(EtagNormalizer::forStorage)
        val opEtag = opTag?.let(EtagNormalizer::strongToken)
        val opWeak = opTag?.takeIf(EtagNormalizer::isWeak)
        // 只认当前这代操作（世代 + 目标日历）在目标字面路径上的确认：改派后旧世代的确认记录对它没有授权
        val latest = outbox.putAttemptsAt(current.id, newPath)
            .filter { it.confirmed && it.generation == op.generation && it.calendarId == op.targetCalendarId }
            .maxByOrNull { it.attemptNo ?: 0L }
        if (latest != null) {
            val sameAsStep1 = op.confirmedTargetIcs != null && op.confirmedTargetIcs == latest.ics
            val strong = EtagNormalizer.strongToken(latest.directEtag) ?: if (sameAsStep1) opEtag else null
            // 强标签已随尝试记录落库时不再看步骤 1 的弱标签；只有步骤 1 仅拿到弱标签的情况才把它带到复核里
            val weak = (if (sameAsStep1) opWeak else null) ?: latest.directEtag?.takeIf(EtagNormalizer::isWeak)
            return ConfirmedTarget(newPath, latest.ics, strong, if (strong != null) null else weak)
        }
        val confirmedIcs = op.confirmedTargetIcs?.takeIf { ics ->
            op.confirmedTargetHref != null && sameResourcePath(current.calendarId, op.confirmedTargetHref, newPath)
        }
        if (confirmedIcs != null) return ConfirmedTarget(newPath, confirmedIcs, opEtag, opWeak)
        val bound = op.isMoveCleanupOnly && sameResourcePath(current.calendarId, current.remoteHref, newPath)
        if (!bound) return null
        // 升级前遗留的清理态（没有步骤 1 的确认记录）：只有行上仍持有强标签、且这枚标签是引擎在目标字面路径上
        // 与行正文配对登记过的（`sync_tag_pairs` 指纹）时才取行正文；弱 / 缺标签、或来源不明的未配对强标签证明不了
        // 目标仍是那一版，保留源并落可处理的错误（[cleanupGate]）
        val boundStrong = EtagNormalizer.strongToken(current.etag) ?: return null
        if (!events.isPairedTag(current.id, newPath, current.etag, current.icalendarData)) return null
        return ConfirmedTarget(newPath, current.icalendarData, boundStrong)
    }

    /**
     * 目标这次响应是否仍是获确认的那一版：整份表示一致（[sameRepresentation]，不是语义相等——同标签下重排过的正文同样不算）；
     * 有确认过的强标签时还要求这次 GET 自带同一个强标签；
     * 确认时只拿到弱标签的，这次 GET 带了另一枚弱标签（同文异标）同样不放行——弱标签换了就证明不了它仍是获确认的那一版，
     * 更不能升级成删除源副本的依据（目标一路没有标签时才允许只按完整正文核验）。
     */
    private fun holdsConfirmed(remote: DavResponse, confirmed: ConfirmedTarget): Boolean {
        if (!sameRepresentation(remote.body, confirmed.ics)) return false
        val observedStrong = directStrongEtag(remote)
        if (confirmed.etag != null) return EtagNormalizer.sameStrong(confirmed.etag, observedStrong)
        val observedTag = EtagNormalizer.forStorage(remote.header("ETag"))
        return confirmed.weakTag == null || observedTag == null || EtagNormalizer.same(confirmed.weakTag, observedTag)
    }

    /**
     * 目标副本复核（步骤 2 的最后复核与事后复核共用）：必须命中确认的字面目标、槽位 Same、整份表示与获确认版本一致；
     * 有确认强标签时还要求这次 GET 自带相同的强标签（缺失、转弱、换标签、同标签异正文均不放行）；
     * 目标一路没有提供标签时允许以完整正文 + 确定槽位核验。
     */
    private suspend fun verifyConfirmedTarget(
        current: Event,
        op: OutboxEntry,
        newPath: String,
        p: Progress,
        afterDelete: Boolean,
    ): TargetCheck {
        val confirmed = confirmedTarget(current, op, newPath)
        val url = absolute(newPath) ?: return TargetCheck.Absent(occupied = false)
        val remote = try {
            getMember(url)
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            return TargetCheck.Retry(syncIssue(SyncPhase.PUSH, e), -1)
        }
        return when {
            remote.isSuccess -> when {
                slotUncertain(remote.body, current, p.zone) -> TargetCheck.Unknown(remote)
                !matchesEventIdentity(remote.body, current, p.zone) -> TargetCheck.Absent(occupied = true)
                confirmed == null || !holdsConfirmed(remote, confirmed) -> TargetCheck.Changed(remote)
                else -> TargetCheck.Confirmed(EtagNormalizer.forStorage(remote.header("ETag")))
            }
            remote.code == HTTP_NOT_FOUND || remote.code == HTTP_GONE -> TargetCheck.Absent(occupied = false)
            else -> TargetCheck.Retry(httpIssue(SyncPhase.PUSH, remote.code), remote.code)
        }
    }

    /**
     * 普通 MOVE 步骤 2 的统一门禁（首轮、退避重试、弱 / 缺源标签、延后清理、DELETE 412 后再试都走这里），每次都执行
     * 「整组预检 → 源 GET 预检 → 目标 GET 最后复核 → 复查本地同一世代」：
     * - 整组：同批共迁的兄弟成员（同 UID、同一目标日历、仅清理态）的目标必须仍是获确认的那一版，任一成员分叉即停止本组余下清理；
     * - 源预检：先核对源仍是本行的槽位——身份无法确认退避，确定是异物时留冲突（不论旧强标签是否配对过）；
     *   仍有独立确认的源强标签（`oldEtag`）时用它保护原版本；强标签已变或原来没有时，只有源整份正文 == 获确认的目标版本、
     *   且这次 GET 自带有效强标签才可试删；源已是不同正文且没有原版本依据 ⇒ 留冲突；
     *   上一次 DELETE 结果未知后源副本换过标签 ⇒ 不再删（无法排除是重建的副本）；源 404 / 410 ⇒ 直接做事后目标复核；
     *   源端读取失败（网络 / 5xx）不定论：不带旧标签盲删，退避；
     * - 目标最后复核：[verifyConfirmedTarget]；目标换版 ⇒ 不删源、落错误；目标已失 ⇒ 失源 / 回迁救援；
     * - 任何分支都不发无条件 DELETE；每次网络读取之后、发送之前复查本地仍是同一世代的清理任务。
     * 返回 null 表示本轮已退避 / 已落错误 / 已救援 / 已暂缓（[deferred]），不再推进。
     */
    private suspend fun cleanupGate(
        current: Event,
        op: OutboxEntry,
        newPath: String,
        oldPath: String,
        p: Progress,
        deferred: MutableList<String>,
    ): CleanupGate? {
        fun retryGate(issue: SyncIssue): CleanupGate? {
            retry(op, issue, p, expectedTargetCalendarId = op.targetCalendarId)
            return null
        }
        val protocol = SyncIssue(SyncPhase.PUSH, SyncIssueKind.PROTOCOL)
        val targetCalendarId = op.targetCalendarId ?: return retryGate(protocol)
        val confirmed = confirmedTarget(current, op, newPath)
        if (confirmed == null) {
            // 未保存获确认正文的遗留清理态：没有独立可信的目标绑定就不能重建删除门禁——保留源副本，落错误提示核对
            val remote = try {
                getMember(absolute(newPath) ?: return retryGate(protocol))
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                return retryGate(syncIssue(SyncPhase.PUSH, e))
            }
            val matched = remote.body.takeIf { remote.isSuccess && matchesEventIdentity(it, current, p.zone) }
            events.markError(
                current.id, "迁移清理缺少获确认的目标版本，源副本未删除，请核对两个日历中的副本", matched,
                matched?.let { EtagNormalizer.forStorage(remote.header("ETag")) }, replaceSnapshot = true, remoteHref = newPath,
                expectedGeneration = op.generation,
            )
            p.pushConflicts++
            return null
        }
        when (val sibling = siblingsHoldConfirmed(current, targetCalendarId, p)) {
            null -> Unit
            else -> when (val check = sibling.check) {
                is TargetCheck.Retry -> return retryGate(check.issue)
                else -> if (sibling.settledMember) {
                    // 出问题的成员已结算（源已删、outbox 已清）：没有别的行会为它报错，由本行落下这条错误让用户看到整组冻结的原因；
                    // 本行的源副本保留，以它作可还原快照
                    markCohortFrozen(current, oldPath, p, expectedGeneration = op.generation)
                    return null
                } else {
                    // 兄弟成员的目标已换版 / 已失 / 身份不明：整组停止清理，等它结清（落错误、用户处理）后再继续
                    deferred += current.id
                    return null
                }
            }
        }
        val source = try {
            getMember(absolute(oldPath) ?: return retryGate(protocol))
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            return retryGate(syncIssue(SyncPhase.PUSH, e))
        }
        val sourceGone = source.code == HTTP_NOT_FOUND || source.code == HTTP_GONE
        if (sourceGone) {
            // 源已不在（他端删除，或结果未知的那次 DELETE 实际已生效）：当场把「源已删」落库，同时清掉悬而未决的 source_delete_etag。
            // 不等事后目标复核通过才记：复核这一步失败（网络 / 5xx）后源路径若被重建，重建的副本不能被当成待删的源副本——
            // 落库之后续跑只复核目标副本，不再对源路径发任何 DELETE
            outbox.markSourceDeleted(current.id, op.oldRemoteHref ?: oldPath, expectedGeneration = op.generation)
        }
        // 源强标签同样必须是引擎在这个字面路径上配对过的（P1.5）：升级前遗留的或来源不明的强标签只当弱证据，走下面的 GET 核验分支。
        // 配对过的强标签作 If-Match 条件交给服务器裁决——迁移可以带着编辑，源副本正文不必等于目标副本，源副本已换版时 DELETE 被 412 拒绝、
        // 复核读到的新版本进冲突面板。但配对标签只在这次预检也证实「仍是那一版」时才用（见下）：预检已读到换版却还把已知过期的条件
        // 发出去，等于明知会 412 还多打一轮，所以这种情况直接回落到无旧强标签的分支（零 DELETE 落冲突，或按整份正文核验）
        val pairedStrong = EtagNormalizer.strongToken(op.oldEtag)?.takeIf { events.isPairedTag(current.id, oldPath, op.oldEtag) }
        val sourceIfMatch = if (sourceGone) {
            null
        } else if (!source.isSuccess) {
            // 源端这次没读到（网络失败 / 5xx）：源副本的现状没有被这次读取核实——不带旧标签盲删（标签可能已被他端复用到别的资源上），
            // 也不据此放弃；退避后下一轮重新读取
            return retryGate(httpIssue(SyncPhase.PUSH, source.code))
        } else {
            // 源 GET 成功时无论有无可用的旧强标签，都先判槽位：身份无法确认（Unknown）一律退避；
            // 确定是异物（UID 不同）时即便旧强标签配对过也不删——标签值可能被服务器复用到另一个资源上
            if (slotUncertain(source.body, current, p.zone)) return retryGate(slotUnresolvedIssue)
            if (!matchesEventIdentity(source.body, current, p.zone)) {
                events.markError(
                    current.id, "原日历资源已被修改，请在冲突面板处理", null, null,
                    replaceSnapshot = true, remoteHref = oldPath, expectedGeneration = op.generation,
                )
                p.pushConflicts++
                return null
            }
            // 上一次 DELETE 的结果未知之后源副本仍然存在（续跑）：只有强标签仍是请求条件里的那一枚、且这次 GET 读到的远端正文仍是原授权的
            // 完整表示，才沿用原强标签续发条件 DELETE（202 / 503 之后退避重试的 DELETE 靠它完成，见 WorkCalendarFidelityTest 场景 9 系列）；
            // 强标签已换 / 缺失，或同标签异正文 ⇒ 保留源副本（以这次 GET 的正文与标签作可还原快照），零 DELETE、落冲突，
            // 不进入下面按目标版本比对的兜底。与发包前复读、MOVE→DELETE 合并分支同一口径（[sourceDeleteContinuationHolds]）
            if (op.sourceDeleteEtag != null && !sourceDeleteContinuationHolds(current, op, oldPath, source) {
                    sameRepresentation(source.body, confirmed.ics) || ownLostWriteAt(source, current, oldPath, op.generation)
                }
            ) {
                events.markError(
                    current.id, SOURCE_RECREATED_MESSAGE, source.body,
                    EtagNormalizer.forStorage(source.header("ETag")),
                    replaceSnapshot = true, remoteHref = oldPath, expectedGeneration = op.generation,
                )
                p.pushConflicts++
                return null
            }
            // 配对强标签的可用条件（终审裁决 §3）：正文仍是配对登记的那一版（完整表示的指纹），且这次 GET 自带的强标签与配对标签相同
            //（GET 漏头时只按正文，条件由服务器执行）。预检读到不同的强标签（源已换版）或标签未变而正文已不是登记的那一版
            //（同一路径上标签被复用到另一份正文）时，禁止发送已知过期的 If-Match
            val observedStrong = directStrongEtag(source)
            // 原强标签随改期丢失（op.oldEtag 为空，例如清理途中再次迁移）时，这次 GET 自带的强标签若仍是引擎在这条源路径上
            // 配对过的那一枚（正文指纹相符），同样是「独立确认的源强标签」（r30-spec Q3.2），可作 If-Match 条件；
            // 同标签下重排过的正文指纹不符，不算配对，仍走下面的整份正文核验
            val recoveredStrong = if (op.oldEtag == null) {
                observedStrong?.takeIf { events.isPairedTag(current.id, oldPath, it, source.body) }
            } else {
                null
            }
            val usablePaired = pairedStrong ?: recoveredStrong
            val pairedHolds = usablePaired != null && events.isPairedTag(current.id, oldPath, usablePaired, source.body) &&
                (observedStrong == null || EtagNormalizer.sameStrong(usablePaired, observedStrong))
            usablePaired?.takeIf { pairedHolds } ?: run {
                // 没有可用的原强标签：只有源整份正文（不是语义相等——同标签下重排过的正文同样不算）等于获确认的目标版本、
                // 或等于本行在这条源路径上自己发出、结果未知的那次提交（[ownLostWriteAt]：换版来自本行丢失回执的写入，
                // 它已被获确认的目标副本取代），且这次 GET 自带有效强标签才可试删；
                // 源已是不同正文且没有原版本依据 ⇒ 留冲突、不删源
                val verified = directStrongEtag(source)?.takeIf {
                    sameRepresentation(source.body, confirmed.ics) || ownLostWriteAt(source, current, oldPath, op.generation)
                }
                verified ?: run {
                    // 授权判定已经否决（整份表示不同），下面只决定怎样向用户说明，不再参与任何删除授权：
                    // 两份副本语义相同（仅 DTSTAMP / 序号之类不影响内容的差异）时并不是他端改了内容——
                    // 这次 GET 没有自带强标签、也没有原强标签可作条件 ⇒ 持续缺少条件的协议问题（RFC 4791 §5.3.4 / Q5），
                    // 按协议缺失报错（pushErrors + PROTOCOL），不归入内容冲突；GET 自带强标签、但不是同一份完整表示 ⇒
                    // 同样没有原版本依据、不能删，按冲突说明原因；其余才是真正的他端修改
                    val matched = source.body
                    val observed = directStrongEtag(source)
                    val sameContent = sameResource(matched, confirmed.ics, current.uid, p.zone)
                    if (sameContent && observed == null) {
                        // 保留两份副本与本地稿、冻结自动清理。可完成的路径：用户核对后手动删除源副本，再「清除错误并重试」；
                        // 服务器恢复强 ETag 后仍需整份表示一致才会自动清理
                        events.markError(
                            current.id,
                            "原日历资源未提供强 ETag（协议缺失），无法带条件删除源副本；两个日历中的副本内容相同。" +
                                "手动删除源副本后，可点「清除错误并重试」完成清理；服务器提供强 ETag 后，仍需整份表示一致才会自动清理",
                            matched,
                            EtagNormalizer.forStorage(source.header("ETag")),
                            replaceSnapshot = true, remoteHref = oldPath, expectedGeneration = op.generation,
                        )
                        p.pushErrors++
                        p.issues += SyncIssue(SyncPhase.PUSH, SyncIssueKind.PROTOCOL).copy(retryable = false)
                    } else {
                        events.markError(
                            current.id,
                            if (sameContent) {
                                // 内容相同、但不是同一份完整表示（只有 DTSTAMP / 序号之类的差异）：没有原版本标签可以证明
                                // 它就是迁移前的那一版，保留源副本
                                "原日历资源与目标副本内容相同，但不是同一份完整表示，没有可用的原版本标签，" +
                                    "无法证明它是迁移前的那一版；源副本未删除，请核对两个日历中的副本"
                            } else {
                                // 源正文已不是获确认的那一版且没有可用的原版本依据：真正的他端修改，留冲突、不删源
                                "原日历资源已被修改，请在冲突面板处理"
                            },
                            matched,
                            EtagNormalizer.forStorage(source.header("ETag")),
                            replaceSnapshot = true, remoteHref = oldPath, expectedGeneration = op.generation,
                        )
                        p.pushConflicts++
                    }
                    return null
                }
            }
        }
        when (val check = verifyConfirmedTarget(current, op, newPath, p, afterDelete = false)) {
            is TargetCheck.Confirmed -> Unit
            is TargetCheck.Changed -> {
                // 目标已换版：以这次读到的目标副本（行绑定的远端路径上的那一版）作快照落错误，不删源
                events.markError(
                    current.id, "目标副本在源副本删除前已被改动，源副本未删除", check.remote.body,
                    EtagNormalizer.forStorage(check.remote.header("ETag")), replaceSnapshot = true, remoteHref = newPath,
                    expectedGeneration = op.generation,
                )
                p.pushConflicts++
                return null
            }
            is TargetCheck.Unknown -> {
                // 目标副本读到了但实例身份无法确认：不删源副本（它可能是本行唯一的另一份副本），也不退回重建，退避
                return retryGate(slotUnresolvedIssue)
            }
            is TargetCheck.Absent -> {
                // 目标副本已失：源副本仍在则整行退回源日历；源副本也已被他端删掉 / 顶替则两端皆无，在目标日历重建
                // （异物占位时走备用路径）；源副本身份无法确认时不能据此把行退回源日历，退避
                when {
                    source.isSuccess && matchesEventIdentity(source.body, current, p.zone) ->
                        events.recoverMissingCleanupTarget(current.id, oldPath, p.zone)
                    source.isSuccess && slotUncertain(source.body, current, p.zone) ->
                        retry(op, slotUnresolvedIssue, p, expectedTargetCalendarId = targetCalendarId)
                    else ->
                        rescueTargetLostAfterSourceDeleted(current, newPath, oldPath, pathOccupied = check.occupied, p)
                }
                return null
            }
            is TargetCheck.Retry -> return retryGate(check.issue)
        }
        val latest = outbox.get(current.id) ?: return null
        if (latest.opKind != OutboxOpKind.MOVE || !latest.isMoveCleanupOnly || latest.generation != op.generation ||
            latest.oldRemoteHref != op.oldRemoteHref || latest.targetCalendarId != targetCalendarId
        ) {
            return null
        }
        return CleanupGate(sourceIfMatch, confirmed, source)
    }

    /** 同批共迁组复核不通过：[check] 为第一个不通过成员的复核结果；[settledMember] = 该成员已结算（源已删、outbox 已清，没有别的行会为它报错）。 */
    private class CohortFailure(val check: TargetCheck, val settledMember: Boolean)

    /**
     * 本行所属同批共迁组的成员（含本行）及其获确认的目标副本（存储层 `MoveCohortMember`，这里不点名类型：
     * `core.sync -> core.storage` 的引用计数已到基线上限，成员字段经类型推断使用）。
     * 组在首次复核时按仍在清理态的成员建立并持久化（[OutboxRepository.recordMoveCohort]），之后每次复核先按现状修剪
     * （[OutboxRepository.recordedMoveCohort]）：已结算的成员留在组里直到全组结清，操作已被替换的成员退出。
     * 没有需要保护的同批兄弟（单成员，或成员没有获确认的目标版本）时为空。
     */
    private suspend fun moveCohort(current: Event, targetCalendarId: String) = run {
        val recorded = outbox.recordedMoveCohort(current.id, targetCalendarId).toMutableList()
        if (recorded.isEmpty()) {
            val live = outbox.cleanupMoveGroup(current.id, targetCalendarId)
            if (live.size < 2) return@run emptyList()
            val members = live.mapNotNull { (op, row) -> cohortMember(row, op) }
            if (members.size < 2) return@run emptyList()
            outbox.recordMoveCohort(current.id, targetCalendarId, members)
            return@run members
        }
        if (recorded.none { it.eventId == current.id }) {
            // 组建立之后才迁入同一目标日历的清理态成员（如稍后单独迁入的例外）：补进组，同样受整组复核保护
            val op = outbox.get(current.id) ?: return@run recorded
            if (!op.isMoveCleanupOnly || op.targetCalendarId != targetCalendarId) return@run recorded
            val member = cohortMember(current, op) ?: return@run recorded
            outbox.recordMoveCohort(current.id, targetCalendarId, listOf(member))
            recorded += member
        }
        recorded
    }

    private suspend fun cohortMember(row: Event, op: OutboxEntry) =
        (canonical(row.remoteHref) ?: canonical(op.confirmedTargetHref))?.let { path ->
            confirmedTarget(row, op, path)?.let { confirmed -> outbox.cohortMember(row.id, confirmed.href, confirmed.ics, confirmed.etag) }
        }

    /**
     * 同批共迁组（[moveCohort]，含已结算的成员）在目标日历的副本是否仍是获确认的那一版：null = 全部通过，
     * 否则为第一个不通过的成员的复核结果。仍在清理态的成员按 [verifyConfirmedTarget]（同世代、同目标日历的确认）；
     * 已结算的成员按 [verifySettledMember]。
     */
    private suspend fun siblingsHoldConfirmed(current: Event, targetCalendarId: String?, p: Progress): CohortFailure? {
        targetCalendarId ?: return CohortFailure(TargetCheck.Retry(SyncIssue(SyncPhase.PUSH, SyncIssueKind.PROTOCOL), -1), settledMember = false)
        for (member in moveCohort(current, targetCalendarId)) {
            if (member.eventId == current.id) continue
            val row = events.get(member.eventId)
            val liveOp = row?.let { outbox.get(it.id) }?.takeIf { it.isMoveCleanupOnly && it.targetCalendarId == targetCalendarId }
            val check = if (row != null && liveOp != null) {
                val path = canonical(row.remoteHref) ?: canonical(liveOp.confirmedTargetHref) ?: continue
                verifyConfirmedTarget(row, liveOp, path, p, afterDelete = false)
            } else {
                verifySettledMember(member.eventId, member.confirmedHref, member.confirmedIcs, member.confirmedEtag, row, p)
            }
            if (check !is TargetCheck.Confirmed) return CohortFailure(check, settledMember = liveOp == null)
        }
        return null
    }

    /**
     * 已结算成员（源副本已删、outbox 已清）的目标副本复核：确认内容取组里登记的那一版（[href] / [ics] / [etag]）；
     * 行仍在时，它其后在同一路径、同一日历上获确认的写入（如结算后又做的 UPDATE）取代建组时的版本。
     * 行已不在时只按登记的完整表示与标签核对。
     */
    private suspend fun verifySettledMember(
        eventId: String, href: String, ics: String, etag: String?, row: Event?, p: Progress,
    ): TargetCheck {
        val path = canonical(href) ?: return TargetCheck.Retry(SyncIssue(SyncPhase.PUSH, SyncIssueKind.PROTOCOL), -1)
        val url = absolute(path) ?: return TargetCheck.Absent(occupied = false)
        val recorded = ConfirmedTarget(path, ics, EtagNormalizer.strongToken(etag), etag?.takeIf(EtagNormalizer::isWeak))
        val confirmed = row?.let { r ->
            outbox.putAttemptsAt(eventId, path).filter { it.confirmed && it.calendarId == r.calendarId }.maxByOrNull { it.attemptNo ?: 0L }
                ?.let { latest -> ConfirmedTarget(path, latest.ics, EtagNormalizer.strongToken(latest.directEtag), latest.directEtag?.takeIf(EtagNormalizer::isWeak)) }
        } ?: recorded
        val remote = try {
            getMember(url)
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            return TargetCheck.Retry(syncIssue(SyncPhase.PUSH, e), -1)
        }
        return when {
            remote.isSuccess -> when {
                row != null && slotUncertain(remote.body, row, p.zone) -> TargetCheck.Unknown(remote)
                row != null && !matchesEventIdentity(remote.body, row, p.zone) -> TargetCheck.Absent(occupied = true)
                !holdsConfirmed(remote, confirmed) -> TargetCheck.Changed(remote)
                else -> TargetCheck.Confirmed(EtagNormalizer.forStorage(remote.header("ETag")))
            }
            remote.code == HTTP_NOT_FOUND || remote.code == HTTP_GONE -> TargetCheck.Absent(occupied = false)
            else -> TargetCheck.Retry(httpIssue(SyncPhase.PUSH, remote.code), remote.code)
        }
    }

    /**
     * 整组冻结落在本行上（出问题的成员已结算、无法自己报错）：本行保留源副本并以它作可还原快照，落错误供用户核对两个日历。
     */
    private suspend fun markCohortFrozen(current: Event, oldPath: String, p: Progress, expectedGeneration: Long? = null) {
        val remote = try {
            getMember(absolute(oldPath) ?: return)
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            null
        }
        val matched = remote?.takeIf { it.isSuccess && matchesEventIdentity(it.body, current, p.zone) }
        events.markError(
            current.id, COHORT_FROZEN_MESSAGE, matched?.body, matched?.header("ETag")?.let(EtagNormalizer::forStorage),
            replaceSnapshot = true, remoteHref = oldPath, expectedGeneration = expectedGeneration,
        )
        p.pushConflicts++
    }

    /**
     * 普通 MOVE 步骤 2 的源 DELETE（被抢占的清理也走这里）：条件恒为强标签，绝不无条件；
     * [ifMatch] 为 null（源只有弱 / 缺标签）时先 GET 核验源整份正文 == 获确认的目标版本且自带强标签，再带条件删除。
     * DELETE 返回 412 之后重新做源读取，最多再试一次——源整份正文须等于获确认的目标版本且这次 GET 自带强标签，
     * 本地仍是同一世代的清理任务（发包前在事务里再核一次，见 [SourceDelete.stillEligible]），目标仍持有获确认的版本，
     * 同批兄弟成员的目标也都还在，才用重新取得的强标签再发一次；任一不满足即保留源副本、落冲突（[Step2.Conflict]），不发裸 DELETE。
     * 每次 DELETE 发包前先把请求条件落库（[OutboxRepository.recordSourceDeleteRequest]）；上一次 DELETE 结果未知时
     * （请求阶段仍在），这次先重读源副本：只有强标签仍是当时条件里的那一枚、且这次读到的远端正文仍是原授权的完整表示
     * （[sourceDeleteContinuationHolds]）才沿用原强标签续删；标签已换或同标签异正文都保留源、落冲突。
     */
    private suspend fun deleteMovedSourceChecked(
        oldUrl: String,
        ifMatch: String?,
        moved: Event,
        confirmed: ConfirmedTarget,
        gateOp: OutboxEntry,
        p: Progress,
        oldPath: String = canonical(oldUrl) ?: oldUrl,
        gateSource: DavResponse? = null,
    ): Step2 {
        val attempt = SourceDelete(oldUrl, oldPath, moved, confirmed, gateOp, p)
        // 上一次 DELETE 结果未知（请求阶段仍落库）时，不论门禁给了什么旧标签，都先重读源副本：只有它仍是请求条件里的那一版才会再删
        if (ifMatch == null || gateOp.sourceDeleteEtag != null) {
            val source = getMember(oldUrl)
            return attempt.recheckedDelete(source, checkPriorRequest = true, gateTag = ifMatch)
        }
        // 门禁没有读过源（被抢占的清理只在目标复核后带独立确认的源强标签）：标签值可能已被服务器复用到另一个资源上，
        // 发包前先重读源副本——仍是本行的槽位且这次 GET 自带同一强标签才带条件删除
        if (gateSource == null) {
            val source = getMember(oldUrl)
            return attempt.recheckedDelete(source, checkPriorRequest = false, gateTag = ifMatch)
        }
        return attempt.sendDelete(ifMatch)
    }

    /** 一次源副本 DELETE 尝试的上下文：门禁依据（获确认的目标版本、发起门禁时的 outbox 行）与两条路径共用的判定。 */
    private inner class SourceDelete(
        val oldUrl: String,
        /** 源副本的规范路径（outbox 行 `old_remote_href` 所用的写法），请求阶段记录按它定位行。 */
        val oldPath: String,
        val moved: Event,
        val confirmed: ConfirmedTarget,
        val gateOp: OutboxEntry,
        val p: Progress,
    ) {
        /**
         * 以 [remote]（这次读取到的副本）为快照落冲突；[remoteHref] 是快照读自的路径，缺省即源副本自己的路径。
         * @param remoteHref 缺省 null：调用方按源路径 [oldPath] 归档
         */
        fun conflict(remote: DavResponse?, message: String, remoteHref: String? = null): Step2 = Step2.Conflict(
            message = message,
            remoteIcs = remote?.body?.takeIf { remote.isSuccess },
            remoteEtag = remote?.header("ETag")?.let(EtagNormalizer::forStorage),
            permanent = false,
            remoteHref = remoteHref,
        )

        /**
         * 本地仍是发起这道门禁时的那一世代清理任务（行未被还原 / 改派 / 再编辑抢先切换）。
         * 判定与「这次 DELETE 归属这一代」的事实同在一次本地读里完成：outbox 行与事件行都须与门禁时一致（世代、清理态、源 / 目标、行版本），
         * 行在途被替换时返回 false，调用方据此放弃本轮、不把结果落到被替换的行上。
         */
        fun stillEligible(): Boolean {
            val op = outbox.get(moved.id) ?: return false
            if (op.generation != gateOp.generation || !op.isMoveCleanupOnly || op.oldRemoteHref != gateOp.oldRemoteHref ||
                op.targetCalendarId != gateOp.targetCalendarId
            ) {
                return false
            }
            val row = events.get(moved.id) ?: return false
            return row.updatedAtMs == moved.updatedAtMs && row.calendarId == moved.calendarId && row.syncStatus == moved.syncStatus
        }

        /**
         * 上一次对源副本的 DELETE 结果未知（请求阶段已落库）：此后源副本只有仍是当时条件里的那一版才能再删。
         * 标签已变时，即便正文与目标副本完全相同，也无法与「他端删除后另存 / 重建的副本」区分——保留源副本，交用户核对。
         */
        fun supersededRequest(currentTag: String?): Boolean =
            gateOp.sourceDeleteEtag != null && currentTag != null &&
                EtagNormalizer.normalize(currentTag) != EtagNormalizer.normalize(gateOp.sourceDeleteEtag)

        /**
         * 发出条件 DELETE。发包前先把这次请求的条件（If-Match 标签）落库：结果未知时重试只有在该标签仍是源副本当前标签时才会重发。
         * 202 / 其它非标准 2xx / 解析不出成员状态的 207 / 5xx 都是「结果未知」：请求阶段保留，退避后按读取结算。
         * @param allowRetryOn412 这次 DELETE 被 412 明确拒绝后是否允许按重读到的源副本再过一遍门禁并补发；
         * 补发的那一次（false）再遇 412 只读回源副本、以最新一次读取落冲突——单轮最多两次 DELETE
         */
        suspend fun sendDelete(etag: String, allowRetryOn412: Boolean = true): Step2 {
            // 请求阶段落库失败：本地已不是这一代的清理任务（行被还原 / 改派抢先切换）。没有记下这次请求的条件就不能发包——
            // 结果未知时下一轮无从核对；调用方只做退避，不触发 412 补发
            if (!outbox.recordSourceDeleteRequest(moved.id, gateOp.generation, gateOp.oldRemoteHref ?: oldPath, etag)) return Step2.Abort(retreated = false)
            val outcome = writeOutcome(client.delete(oldUrl, ifMatchEtag = etag), oldUrl)
            when {
                outcome.confirmed || outcome.code == HTTP_NOT_FOUND || outcome.code == HTTP_GONE -> return Step2.Done
                outcome.code == HTTP_PRECONDITION_FAILED -> {
                    // 明确拒绝、没有删：这次请求不再悬而未决
                    outbox.clearSourceDeleteRequest(moved.id, gateOp.generation)
                    val source = getMember(oldUrl)
                    if (!allowRetryOn412) {
                        // 补发的那一次又被拒：不再有第三次 DELETE，读回源副本以这次读取落冲突（源已不在则本就无事可做）
                        return when {
                            source.code == HTTP_NOT_FOUND || source.code == HTTP_GONE -> Step2.Done
                            source.isSuccess -> conflict(source, "原日历资源已被修改，请在冲突面板处理")
                            else -> Step2.Retry(source.code)
                        }
                    }
                    // 按重读到的源副本重新过完整门禁，放行才补发一次。这次 DELETE 的条件正是门禁放行时认可的那个强标签：
                    // 源副本仍带这个标签且配对指纹对得上，说明它仍是门禁读到的那一版（迁移可以带着编辑，源正文不必等于目标副本）
                    return recheckedDelete(source, checkPriorRequest = false, gateTag = etag, allowRetryOn412 = false)
                }
                outcome.code in PERMANENT_CODES -> {
                    outbox.clearSourceDeleteRequest(moved.id, gateOp.generation)
                    return Step2.Conflict("原日历资源无法删除（HTTP ${outcome.code}）", null, null, permanent = true, status = outcome.code)
                }
                else -> return Step2.Retry(outcome.code)
            }
        }

        /** [gateTag] 须仍是门禁放行的那个，且配对记录与这次读到的正文对得上（同一路径上标签被复用到另一份正文时旧配对不作保）。 */
        private fun gateTagMatches(source: DavResponse, observed: String, gateTag: String): Boolean =
            EtagNormalizer.sameStrong(observed, gateTag) && events.isPairedTag(moved.id, oldPath, gateTag, source.body)

        /**
         * 按这次读到的源副本重新过完整门禁，放行则带这次取得的强标签发条件 DELETE。
         * [checkPriorRequest] 为真表示上一次 DELETE 结果未知（[gateOp] 的请求阶段仍在）：源副本只有仍是原授权的那一版——强标签仍是请求条件里的
         * 那一枚、且这次读到的远端正文仍匹配原授权的完整表示（[sourceDeleteContinuationHolds]）——才沿用原强标签，不再走下面的分支。
         * [gateTag] 非空表示门禁已凭独立确认的源强标签放行（迁移可以带着编辑：源副本正文不必等于目标副本）：这次 GET 仍带这个标签、
         * 且配对记录与这次读到的正文对得上，即仍是门禁读到的那一版，原强标签继续保护原版本；标签已变、配对指纹不对、或 [gateTag] 为空
         *（源只有弱 / 缺标签）时回落到无旧强标签分支：要求源整份正文与获确认的目标版本是同一表示（[sameRepresentation]：语义相等而
         * 字面不同的表示不算；或是本行在这条源路径上丢失回执的那次提交，[ownLostWriteAt]）且这次 GET 自带强标签。两者都不成立以这次源读取落冲突，不发 DELETE。
         *
         * 读取顺序：先整组兄弟成员的目标，自有目标最后复核——发包前最后一次网络读取落在自有目标上。
         * 目标已换版 / 身份无法确认时以这次目标读取（路径、正文、标签）落冲突；目标已失而源副本仍在则整行退回源日历（不发 DELETE）。
         * [allowRetryOn412] 原样交给补发的那次 DELETE：补发再被拒不再有第三次。
         */
        suspend fun recheckedDelete(
            source: DavResponse,
            checkPriorRequest: Boolean,
            gateTag: String? = null,
            allowRetryOn412: Boolean = true,
        ): Step2 {
            if (source.code == HTTP_NOT_FOUND || source.code == HTTP_GONE) return Step2.Done
            if (!source.isSuccess) return Step2.Retry(source.code)
            if (slotUncertain(source.body, moved, p.zone)) return conflict(source, "原日历资源的实例身份无法确认，源副本未删除")
            if (!matchesEventIdentity(source.body, moved, p.zone)) {
                // 读到的已不是本行的槽位：标签值可能被服务器复用到另一个资源上，原强标签同样不能授权删除
                return conflict(source, "原日历资源已被修改，请在冲突面板处理")
            }
            // 上一次 DELETE 结果未知的续跑（[checkPriorRequest]）：源副本必须仍是原授权的那一版——强标签仍是请求条件里的那一枚，
            // 且这次读到的远端正文仍匹配原授权的完整表示（[sourceDeleteContinuationHolds]，与门禁、MOVE→DELETE 合并分支同一口径），
            // 才沿用原强标签；标签已换、同标签异正文都以这次源读取落冲突，不发 DELETE
            val priorRequest = gateOp.sourceDeleteEtag?.takeIf { checkPriorRequest }
            // 源核验：[gateTag] 非空且仍是门禁放行的那个、配对记录与这次读到的正文对得上 ⇒ 源仍是门禁读到的那一版，原强标签继续保护原版本
            //（同一路径上标签被复用到另一份正文时旧配对不作保）；标签已变或原来没有 [gateTag] ⇒ 回落到无旧强标签分支：只有源整份正文
            // 等于获确认的目标版本（[sameRepresentation]）、或等于本行在这条源路径上丢失回执的那次提交（[ownLostWriteAt]），
            // 才可用这次 GET 自带的新强标签试删。两者都不成立 ⇒ 以这次源读取落冲突，不发 DELETE
            val etag = directStrongEtag(source)?.takeIf { observed ->
                if (priorRequest != null) {
                    sourceDeleteContinuationHolds(moved, gateOp, oldPath, source) {
                        sameRepresentation(source.body, confirmed.ics) || ownLostWriteAt(source, moved, oldPath, gateOp.generation)
                    }
                } else {
                    (gateTag != null && gateTagMatches(source, observed, gateTag)) ||
                        sameRepresentation(source.body, confirmed.ics) || ownLostWriteAt(source, moved, oldPath, gateOp.generation)
                }
            } ?: return conflict(
                source, if (priorRequest != null && supersededRequest(directStrongEtag(source))) SOURCE_RECREATED_MESSAGE else "原日历资源已被修改，请在冲突面板处理",
            )
            if (checkPriorRequest && supersededRequest(etag)) return conflict(source, SOURCE_RECREATED_MESSAGE)
            // 读到源之后、再发之前：本地仍是同一世代的清理任务（行未被还原 / 改派抢先切换）
            if (!stillEligible()) return Step2.Retry(HTTP_PRECONDITION_FAILED)
            // 整组兄弟成员的目标先复核：任一成员的目标已不在 / 已换版，本行的源副本同样不删
            when (val sibling = siblingsHoldConfirmed(moved, gateOp.targetCalendarId, p)) {
                null -> Unit
                else -> when (val check = sibling.check) {
                    is TargetCheck.Retry -> return Step2.Retry(check.code, check.issue)
                    else -> return conflict(source, COHORT_SIBLING_CHANGED_MESSAGE)
                }
            }
            // 自有目标最后复核（DELETE 前的最后一次网络读取）
            when (val check = verifyConfirmedTarget(moved, gateOp, confirmed.href, p, afterDelete = false)) {
                is TargetCheck.Confirmed -> Unit
                is TargetCheck.Retry -> return Step2.Retry(check.code, check.issue)
                is TargetCheck.Unknown -> return conflict(check.remote, "目标副本的实例身份无法确认，源副本未删除", remoteHref = confirmed.href)
                is TargetCheck.Absent -> {
                    // 目标副本已失而源副本仍在：整行退回源日历（同系列未阻塞兄弟一并迁回），源副本不删
                    events.recoverMissingCleanupTarget(moved.id, oldPath, p.zone)
                    return Step2.Abort(retreated = true)
                }
                is TargetCheck.Changed -> return conflict(check.remote, "目标副本在源副本删除前已被改动，源副本未删除", remoteHref = confirmed.href)
            }
            // 最后一次网络读取（兄弟成员 / 自有目标复核）之后、发包之前再核一次本地资格：读取期间行可能已被新世代的操作替换，
            // 这次 DELETE 的确认只属于发起门禁的那一代，不能落在被替换的行上
            if (!stillEligible()) return Step2.Retry(HTTP_PRECONDITION_FAILED)
            return sendDelete(etag, allowRetryOn412)
        }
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
        /**
         * 这次 DELETE 没有发出、本轮到此为止。[retreated] 为 true：目标副本已失、行已退回源日历（无事可做）；
         * 为 false：请求阶段落库没有落到这一代的清理任务上（行已被新操作替换），调用方只做退避——不触发 412 补发、不计入 `pushed`。
         */
        class Abort(val retreated: Boolean) : Step2
        /**
         * @property remoteHref 快照 [remoteIcs] 是从哪条路径读到的（默认是源副本自己的路径）；按目标的最新读取落冲突时是目标路径，
         * 冲突面板据此把快照归到目标日历名下，而不是错记成源副本
         */
        class Conflict(
            val message: String,
            val remoteIcs: String?,
            val remoteEtag: String?,
            val permanent: Boolean,
            val status: Int? = null,
            val remoteHref: String? = null,
        ) : Step2
        class Retry(val status: Int, val issue: SyncIssue = httpIssue(SyncPhase.PUSH, status)) : Step2
    }

    /** 源 DELETE 发包前的请求阶段落库失败（本地已不是这一代的清理任务）：可重试、须退避，不是服务器的 412 拒绝。 */
    private val supersededCleanupIssue = SyncIssue(SyncPhase.PUSH, SyncIssueKind.STORAGE, severity = SyncSeverity.NOTICE, retryable = true)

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
                val probe = getMember(probeUrl)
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
        // 结果未知的新目标写入（只读探测）：那些路径也在核对之列，墓碑才能探测到它并 eventual 结算
        for (pending in outbox.pendingPutSubmissions(event.id)) pending.href.let(::canonical)?.let { if (it !in targets) targets[it] = null }
        if (targets.isEmpty()) return permanentError(event, "无法确定要删除的远端路径", p, expectedGeneration = op.generation)
        var unconfirmedResidue = 0
        for ((path, etag) in targets) {
            val url = absolute(path) ?: continue
            // 本次迭代里的源路径若是结果未知的 DELETE 续跑且核验通过，这里记下沿用的原强标签
            var continuationEtag: String? = null
            if (path == canonical(op.oldRemoteHref) && op.sourceDeleted) {
                // MOVE 步骤 2 已确认删掉源副本后本行才被删除（MOVE→DELETE 合并带来的墓碑），或合并分支自己读到源已不在后记下了这一阶段：
                // 墓碑只负责目标副本。
                // 源路径上此刻即便住着同身份、同标签的资源，也是他端此后重建的，与本行无关——不对源路径发任何 DELETE
                continue
            }
            if (path == canonical(op.oldRemoteHref) && op.sourceDeleteEtag != null) {
                // 源 DELETE 结果未知的请求随合并带了过来：与 MOVE 步骤 2 的门禁、发包前复读同一口径（[sourceDeleteContinuationHolds]）。先读源：
                // 已不在（404 / 410）⇒ 与 MOVE 步骤 2 同样当场记下「源已删」并清掉请求阶段，只处理其余目标路径（此后不再碰源路径，
                // 哪怕目标这一轮没推完、他端又已在源路径放回同正文）；读失败 ⇒ 退避；仍在 ⇒ 槽位无法确认退避、异物落冲突，
                // 且只有强标签仍是请求条件里的那一枚、这次 GET 读到的远端正文仍是原授权的完整表示（有带指纹的配对记录按配对指纹核对远端正文；
                // 无配对记录与获确认的目标版本、缺省为行正文整份一致）才沿用原强标签续发条件 DELETE；
                // 强标签已换 / 缺失或同标签异正文 ⇒ 以这次读到的源作快照落冲突，零 DELETE，不落到下面按本地行正文的常规核验
                val remote = getMember(url)
                when {
                    remote.code == HTTP_NOT_FOUND || remote.code == HTTP_GONE -> {
                        // 读源期间行已被新世代的操作替换：这条阶段标记对它没有意义，本轮不再按旧操作发包（新操作有它自己的门禁）
                        if (!outbox.markSourceDeleted(event.id, path, op.generation)) return
                        continue
                    }
                    !remote.isSuccess -> return retry(op, httpIssue(SyncPhase.PUSH, remote.code), p, expectedTargetCalendarId = op.targetCalendarId)
                    slotUncertain(remote.body, event, p.zone) -> return retry(op, slotUnresolvedIssue, p, expectedTargetCalendarId = op.targetCalendarId)
                    !matchesEventIdentity(remote.body, event, p.zone) ||
                        !sourceDeleteContinuationHolds(event, op, path, remote) {
                            sameRepresentation(remote.body, op.confirmedTargetIcs ?: event.icalendarData)
                        } -> {
                        deleteConflict(event, path, remote, p, hasOtherTarget = targets.size > 1)
                        return
                    }
                    // 续跑核验通过：沿用请求条件里的原强标签，不再按本地行正文另取条件
                    else -> continuationEtag = EtagNormalizer.strongToken(op.sourceDeleteEtag)
                }
            }
            if (unconfirmedNewTargetAt(op, event, path, etag)) {
                // Round 30：结果未知、从未获确认的新目标写入（首次创建 / 迁入的新路径）被用户删除后，墓碑只读探测——
                // 目标缺席或已被其它资源占用 ⇒ 结算；仍是本事件的资源（哪怕与发出的正文逐字相同）⇒ 无法证明归属，不删除，保持待探测
                when (probeUnconfirmedNewTarget(op, event, url, path, p)) {
                    ProbeOutcome.RETRY -> return
                    ProbeOutcome.PENDING -> unconfirmedResidue++
                    ProbeOutcome.SETTLED -> Unit
                }
                continue
            }
            fun skipForeignSpeculativeTarget(remote: DavResponse): Boolean {
                if (etag != null || submitted?.href != path || matchesEventIdentity(remote.body, event, p.zone)) return false
                val ownerCal = calendars.list().firstOrNull { ownsHref(it, path) }?.id ?: event.calendarId
                calendars.clearCalendarCursor(ownerCal)
                return true
            }
            // 行 / 操作记录上的强 ETag 还必须是引擎在这个字面路径上配对过的（P1.5，见 EventRepository.isPairedTag）；
            // 缺失、弱校验或未配对的强标签都不能直接带 If-Match，先 GET 核验（只认同一次 GET 响应自带的强 ETag）。
            // 配对按「路径 + 标签 + 登记时的那份正文」核实：行正文就是登记正文（普通墓碑：用户删除前最后拉到的远端正文）时不必再读；
            // 登记的是另一份正文（冲突快照——用户看到并选择强制删除的那份远端版本、墓碑自己获确认的提交）时按读到的远端正文核实，
            // 读到的强标签与正文指纹都必须仍是登记的那一版。
            // 源 DELETE 结果未知的续跑已在上面按远端正文核验通过：沿用原强标签，不再按本地行正文另取条件
            val pairedStrong = continuationEtag
                ?: etag?.takeIf { !EtagNormalizer.isWeak(it) && events.isPairedTag(event.id, path, it, event.icalendarData) }
            val expected = if (pairedStrong == null) {
                var verifiedEtag: String? = null
                var skipTarget = false
                var pairedRemote = false
                if (etag != null && !EtagNormalizer.isWeak(etag) && events.isPairedTag(event.id, path, etag)) {
                    val remote = getMember(url)
                    when {
                        remote.code == HTTP_NOT_FOUND || remote.code == HTTP_GONE -> skipTarget = true
                        !remote.isSuccess -> return retry(op, httpIssue(SyncPhase.PUSH, remote.code), p, expectedTargetCalendarId = op.targetCalendarId)
                        EtagNormalizer.sameStrong(etag, directStrongEtag(remote)) && events.isPairedTag(event.id, path, etag, remote.body) -> {
                            verifiedEtag = EtagNormalizer.strongToken(etag)
                            pairedRemote = true
                        }
                    }
                }
                if (!pairedRemote && !skipTarget) for (attempt in 0..1) {
                    val remote = getMember(url)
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
            } else pairedStrong
            // 普通 / 备份 DELETE 的响应按写请求严格归类（[writeOutcome]）：只有明确的 2xx（207 须解析出本成员自己的 2xx 状态）
            // 或 404 / 410 算已删；202 / 206 / 定论不了的 207 / 5xx 都是结果未知——墓碑保留、退避后按读取结算
            val outcome = writeOutcome(
                client.delete(url, ifMatchEtag = EtagNormalizer.strongToken(expected) ?: return retry(op, SyncIssue(SyncPhase.PUSH, SyncIssueKind.PROTOCOL), p, expectedTargetCalendarId = op.targetCalendarId)),
                url,
            )
            if (outcome.confirmed || outcome.code == HTTP_NOT_FOUND || outcome.code == HTTP_GONE) continue
            when {
                outcome.code == HTTP_PRECONDITION_FAILED -> {
                    val remote = getMember(url)
                    when {
                        remote.isSuccess -> {
                            if (skipForeignSpeculativeTarget(remote)) continue
                            return deleteConflict(event, path, remote, p, targets.size > 1)
                        }
                        remote.code == HTTP_NOT_FOUND || remote.code == HTTP_GONE -> Unit
                        remote.code in PERMANENT_CODES -> return permanentError(
                            event, httpIssue(SyncPhase.PUSH, remote.code).message, p, httpIssue(SyncPhase.PUSH, remote.code),
                            expectedTargetCalendarId = op.targetCalendarId, expectedGeneration = op.generation
                        )
                        else -> return retry(op, httpIssue(SyncPhase.PUSH, remote.code), p, expectedTargetCalendarId = op.targetCalendarId)
                    }
                }
                outcome.code in PERMANENT_CODES || isExplicitRejection(outcome.code) -> {
                    val latest = outbox.get(event.id)
                    if (latest != null && latest.targetCalendarId != op.targetCalendarId) return
                    return permanentError(
                        event, httpIssue(SyncPhase.PUSH, outcome.code).message, p, httpIssue(SyncPhase.PUSH, outcome.code),
                        expectedTargetCalendarId = op.targetCalendarId, expectedGeneration = op.generation
                    )
                }
                else -> {
                    val latest = outbox.get(event.id)
                    if (latest != null && latest.targetCalendarId != op.targetCalendarId) return
                    return retry(op, writeOutcomeUnknown(outcome.code), p, expectedTargetCalendarId = op.targetCalendarId)
                }
            }
        }
        if (unconfirmedResidue > 0) {
            // 不结算墓碑：行与删除操作都保留，拉取不会把这份未确认的副本复活；留一条需人工核对的问题提示
            return retry(op, unconfirmedResidueIssue, p, expectedTargetCalendarId = op.targetCalendarId)
        }
        if (probeGateOwner != null && probeGateHref != null && probeGateUrl != null) {
            // 备份 DELETE 成功或 404 后立即复核源端：防在「DELETE 前探测 200 → 备份 DELETE 发出」之间源端被他端删去而双端丢光
            val postProbe = getMember(probeGateUrl)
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
        events.acknowledgePushed(event.id, null, event.remoteHref, event.updatedAtMs, expectedGeneration = op.generation)
        p.pushed++
    }

    /**
     * [path] 上是否有本行从未获确认的新目标写入（首次创建 / 迁入新路径的那次 PUT，含升级前结果不明的记录）：只有它生成只读探测墓碑。
     *
     * 行在这条路径上没有任何**独立**的已确认绑定时（这条路径上没有已确认的尝试；行自身也没有绑在任何远端路径上、
     * 行上的强标签更不是本行在这条路径上配对过的——如升级前留下的试探性 CREATE 墓碑，删除意图的路径只记在 outbox 里），
     * 墓碑正文只是本地稿（用户删除前最后一次尝试写出的内容），不是这条路径上任何一次获确认的远端状态：
     * 不能凭「远端正文与我发出的一模一样」建立删除许可——那可能是他端独立创建的同文资源（P1.7）。
     * 这类路径同样只做只读探测：仍是本事件的资源 ⇒ 保留待人工核对，不删除；缺席或已被异物占用 ⇒ 结算。
     * 行自身绑在这条路径上的墓碑（普通删除、还原后留给备份副本的墓碑）不走这里：它们按常规核验删除，
     * 并保留备份 DELETE 的失源救援流程。
     */
    private fun unconfirmedNewTargetAt(op: OutboxEntry, event: Event, path: String, etag: String?): Boolean {
        val attempts = outbox.putAttemptsAt(event.id, path)
        if (attempts.any { it.confirmed }) return false
        if (attempts.any { it.unknown && it.opKind != OutboxOpKind.UPDATE && it.opKind != OutboxOpKind.DELETE }) return true
        if (op.opKind != OutboxOpKind.DELETE) return false
        if (!event.remoteHref.isNullOrBlank()) return false
        val boundHere = etag != null && !EtagNormalizer.isWeak(etag) && events.isPairedTag(event.id, path, etag, event.icalendarData)
        return !boundHere
    }

    /** 只读探测结果未知的新目标：不发任何 DELETE。 */
    private enum class ProbeOutcome { RETRY, PENDING, SETTLED }

    private suspend fun probeUnconfirmedNewTarget(
        op: OutboxEntry,
        event: Event,
        url: String,
        path: String,
        p: Progress,
    ): ProbeOutcome {
        val remote = getMember(url)
        return when {
            remote.code == HTTP_NOT_FOUND || remote.code == HTTP_GONE -> ProbeOutcome.SETTLED
            !remote.isSuccess -> {
                retry(op, httpIssue(SyncPhase.PUSH, remote.code), p, expectedTargetCalendarId = op.targetCalendarId)
                ProbeOutcome.RETRY
            }
            slotUncertain(remote.body, event, p.zone) -> {
                retry(op, slotUnresolvedIssue, p, expectedTargetCalendarId = op.targetCalendarId)
                ProbeOutcome.RETRY
            }
            matchesEventIdentity(remote.body, event, p.zone) -> ProbeOutcome.PENDING
            else -> {
                // 目标路径上住着其它 UID 或其它槽位的组件：本行的那次创建没有留下副本，结束探测并清空所属日历游标
                val ownerCal = calendars.list().firstOrNull { ownsHref(it, path) }?.id ?: event.calendarId
                calendars.clearCalendarCursor(ownerCal)
                ProbeOutcome.SETTLED
            }
        }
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
        val backup = backupHref?.let(::absolute)?.let { getMember(it) }
        if (backup != null && backup.isSuccess && matchesEventIdentity(backup.body, owner, p.zone)) {
            // 「B 未变」只能对照墓碑登记的**已提交**正文（sync_put_submissions 里 B 路径上的提交记录，见 applyCleanupRestore）：
            // 墓碑的行正文可能夹着从未上传过的本地编辑——另一客户端恰好把 B 改成同样内容时，它不是「没有他端修改」的证据，
            // 不能换来一个授权删除 B 的新 ETag。缺少提交记录 ⇒ 一律按「已变」处理：只沿用墓碑记录的已知 ETag，
            // 步骤 2 的 DELETE 将 412 并进入冲突面板，B 与它的分叉快照都得以保留
            val submitted = outbox.putSubmission(tombstone.id)?.takeIf { submittedHref ->
                submittedHref.href.let(::canonical) == backupHref?.let(::canonical)
            }
            val backupUnchanged = submitted != null && sameResource(backup.body, submitted.ics, owner.uid, p.zone)
            val adoptedTag = directStrongEtag(backup)?.takeIf { backupUnchanged } ?: tombstone.etag
            events.acknowledgeMoveStep2(
                owner.id, adoptedTag,
                backupHref, owner.updatedAtMs, probeHref, targetPathOccupied = sourceOccupied,
                // 采纳的是这次 GET 自己的强标签时，把同一响应里的备份正文一并带去登记凭据（标签与正文必须来自同一次读取）
                observedBody = backup.body.takeIf { backupUnchanged && adoptedTag?.let { EtagNormalizer.sameStrong(it, directStrongEtag(backup)) } == true },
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

    private suspend fun adoptSubmitted(
        event: Event,
        path: String,
        url: String,
        submitted: PutSubmission,
        p: Progress,
        expectedTargetCalendarId: String? = null,
        preloaded: DavResponse? = null,
        expectedGeneration: Long? = null,
        onAdopt: (String?, String?, Long, String) -> Unit,
    ): Boolean {
        // [preloaded]：调用方（412 认领 / 对账）刚对同一路径做过的 GET 响应，直接复用，不再发第二次请求
        val remote = preloaded ?: getMember(url)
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
                remoteHref = path, expectedGeneration = expectedGeneration
            )
            return false
        }
        // 获确认（被采纳）的服务器正文：远端就是本次提交时为那份提交，否则为当前本地正文；MOVE 步骤 1 把它随 href / 版本写进提交记录
        val confirmedIcs = if (version == submitted.eventVersion) submitted.ics else event.icalendarData
        val resolvedEtag = directStrongEtag(remote) ?: when (val verified = resolveVerifiedEtag(remote, url, confirmedIcs, event, p.zone)) {
            is VerifiedEtag.Matched -> verified.etag
            is VerifiedEtag.Unreachable -> {
                val currentOp = outbox.get(event.id)
                // 补读失败不是这次提交的答案：行仍是发起这次推送的那一代、仍在同一目标日历时才退避重推；
                // 已被新一代操作替换（或 outbox 已清）时什么都不落，由新操作的下一轮推送处理
                if (currentOp == null || !sameGenerationAndTarget(currentOp, expectedGeneration, expectedTargetCalendarId)) {
                    onAdopt(null, null, version, confirmedIcs)
                    return true
                }
                retry(currentOp, httpIssue(SyncPhase.PUSH, verified.code), p, expectedTargetCalendarId = expectedTargetCalendarId)
                return false
            }
            is VerifiedEtag.Mismatched -> {
                val currentOp = outbox.get(event.id)
                if (currentOp == null || !sameGenerationAndTarget(currentOp, expectedGeneration, expectedTargetCalendarId)) {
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
                    remoteHref = path, expectedGeneration = expectedGeneration
                )
                return false
            }
        }
        // 只将同一份已验证正文的 GET 响应自身的强 ETag 作为 directResponseEtag（不采信额外 PROPFIND 的结果）
        bindVerifiedEtag(event, submitted, resolvedEtag)
        onAdopt(resolvedEtag, if (remote.isSuccess) directStrongEtag(remote) else null, version, confirmedIcs)
        return true
    }

    /**
     * 永久错误：同一事务内条件校验行、目标与操作世代都未被替换后置 ERROR 并移除 outbox。
     * [expectedGeneration] 是发起这次推送的 outbox 世代：迟到 / 被拒的响应只属于那一代操作，行已被新世代（再编辑、改派、
     * 还原）替换时什么都不落，由新操作的下一轮推送处理。
     */
    private fun permanentError(
        event: Event,
        message: String,
        p: Progress,
        issue: SyncIssue = SyncIssue(SyncPhase.PUSH, SyncIssueKind.INVALID_TARGET),
        remote: DavResponse? = null,
        expectedTargetCalendarId: String? = null,
        remoteHref: String? = null,
        expectedOpKind: OutboxOpKind? = null,
        expectedGeneration: Long? = null,
    ) {
        val applied = events.markPermanentPushError(
            event.id, message, remote?.takeIf { it.isSuccess }?.body, remote?.header("ETag")?.let(EtagNormalizer::forStorage),
            expectedTargetCalendarId, remoteHref, expectedOpKind,
            expectedEvent = event, expectedGeneration = expectedGeneration,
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

    /** 退避 / 未决：只落在发起这次推送的那一代 outbox 上（世代或目标已被替换时不改行、不计重试）。 */
    private fun retry(op: OutboxEntry, issue: SyncIssue, p: Progress, expectedTargetCalendarId: String? = null) {
        p.issues += issue
        try {
            val next = if (issue.retryable) clock() + backoffMillis(op.attemptCount) else clock()
            val updated = outbox.recordFailure(op.eventId, issue.message, op.attemptCount + 1, next, expectedTargetCalendarId, op.generation)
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

    private suspend fun pullCalendars(forceFullPull: Boolean, p: Progress, excludedCalendarIds: Set<String> = emptySet()) {
        val list = try {
            calendars.list()
        } catch (e: Exception) {
            p.issues += syncIssue(SyncPhase.PULL, e)
            return
        }
        for (cal in list) {
            // 删除屏障（docs/DESIGN.md §14.5）：远端删除结果不明的清单保持 remote_missing 冻结，普通同步不得对它拉取、
            // 普通发现和拉取不得解冻。已记录删除成功的清单由清单管理器另行双核验并清理。
            // 路径仍有未决创建意图的清单（已登记行同样）本轮也不拉取、不导入。
            if (cal.remoteMissing || cal.id in excludedCalendarIds) continue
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

        p.unknownDeleteInCurrentCalendar = false
        val sweepSnapshot = calendars.capturePullSweepSnapshot(cal) ?: return PullResult.FAILED
        // Depth 0 读取 ctag + sync-token：全部启用通道都已完成初始化，且 ctag 与（支持 sync-token 时）token 都未变，才允许跳过；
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
        val allEnabledInitialized = (!cal.eventsEnabled || cal.eventsInitialized) && (!cal.todosEnabled || cal.todosInitialized)
        if (!forceFullPull && allEnabledInitialized && ctagUnchanged && tokenUnchanged) {
            p.skippedByCtag++
            return PullResult.VERIFIED_UNCHANGED
        }

        var syncSupported = cal.supportsSyncToken
        var outcome: PullOutcome? = null
        val owned = ownedHrefs(cal.id) + (todoSync?.ownedHrefs(cal.id) ?: emptySet())
        val previousIssues = p.issues.size
        // P1-2：任一已启用通道尚未初始化时，必须以空 token 全量拉取（不得走增量）
        val needsFullForEvents = cal.eventsEnabled && !cal.eventsInitialized
        val todosPendingInit = cal.todosEnabled && !cal.todosInitialized
        val effectiveForceFull = forceFullPull || needsFullForEvents || todosPendingInit
        val pullState = PullState()
        if (cal.supportsSyncToken) {
            try {
                outcome = pullViaSyncCollection(cal, collectionPath, url, effectiveForceFull, owned, p, pullState, sweepSnapshot)
                syncSupported = true
            } catch (e: SyncCollectionUnsupported) {
                syncSupported = false // 405/501：退回 calendar-query 时间窗
            } catch (e: StaleCursorCasException) {
                return PullResult.FAILED
            }
        }
        if (outcome == null) outcome = pullViaCalendarQuery(cal, collectionPath, url, owned, p, sweepSnapshot,
            if (pullState.tokenClearedInDb) null else cal.syncToken)
        val expectedToken = if (pullState.tokenClearedInDb) null else cal.syncToken
        val expectedCtag = cal.ctag
        // P1-5：混合集合遇到未知无正文删除时，先持久化重置游标并置 events_initialized=0（不得被同轮其他成员错误挡住）
        if (p.unknownDeleteInCurrentCalendar) {
            calendars.markNeedsFullReconcileIfMatches(cal.id, expectedToken, expectedCtag, cal.channelRevision)
            return PullResult.FAILED
        }
        if (p.issues.size != previousIssues) return PullResult.FAILED
        if (outcome.holdCursor) {
            p.issues += SyncIssue(SyncPhase.PULL, SyncIssueKind.SERVER)
            return PullResult.FAILED
        }
        // P1-2 / P1-5：任一已启用通道在本轮被跳过（无论是否已初始化）或未接入 todoSync 时，严禁提前推进共享物理集合游标
        val skippedEnabledTodos = cal.todosEnabled && (!p.allowTodos || todoSync == null)
        val skippedEnabledEvents = cal.eventsEnabled && !p.allowEvents
        val holdCursor = outcome.holdCursor || skippedEnabledTodos || skippedEnabledEvents
        val nextCtag = if (holdCursor) expectedCtag else remoteCtag ?: cal.ctag
        val nextToken = when {
            holdCursor -> expectedToken
            !syncSupported -> null // 时间窗退回：不保留 sync-token，避免下次误以为可增量续传
            else -> outcome.token ?: remoteToken ?: expectedToken // 失效 token 被清后无新 token 时保持 null，严禁回退写入失效 cal.syncToken
        }
        // 在单一 SqlTx 锁内以 CAS 原子校验原游标、启用开关、初始化状态与单调 channel_revision（彻底挡住完整 ABA）
        val committed = calendars.commitPullCursorCas(
            id = cal.id,
            expectedSyncToken = expectedToken,
            expectedCtag = expectedCtag,
            expectedEventsEnabled = cal.eventsEnabled,
            expectedTodosEnabled = cal.todosEnabled,
            expectedEventsInitialized = cal.eventsInitialized,
            expectedTodosInitialized = cal.todosInitialized,
            newSupportsSyncToken = syncSupported,
            newCtag = nextCtag,
            newSyncToken = nextToken,
            newEventsInitialized = if (!outcome.holdCursor && p.allowEvents && cal.eventsEnabled) true else cal.eventsInitialized,
            newTodosInitialized = if (!outcome.holdCursor && p.allowTodos && cal.todosEnabled && todoSync != null) true else cal.todosInitialized,
            expectedChannelRevision = cal.channelRevision,
            expectedSweepSnapshot = sweepSnapshot,
            keepCursorResetIf = {
                val releasedOwned = (owned - (ownedHrefs(cal.id) + (todoSync?.ownedHrefs(cal.id) ?: emptySet()))).isNotEmpty()
                releasedOwned || hasPendingDeleteProbe(cal)
            },
        )
        if (!committed) return PullResult.FAILED
        p.pulledCalendars++
        return PullResult.PULLED
    }

    private class PullState(var tokenClearedInDb: Boolean = false)

    private class StaleCursorCasException : Exception("并发游标或通道已变更")

    /**
     * 一轮拉取的游标结论。[holdCursor] 为 true 时本轮有成员无法判断：[token] 为 null，调用方既不采用报告的 sync-token、
     * 也不退回集合元数据里的新值，保持原游标（并保留原 ctag，让下一轮在服务器内容再变之前仍会重读）。
     */
    private class PullOutcome(
        val token: String?,
        val tokenCleared: Boolean = false,
        val holdCursor: Boolean = false,
    )

    private class SyncCollectionUnsupported(val code: Int) : Exception("HTTP $code")

    /** `REPORT sync-collection` 分页拉取；token 失效（403/409/412）⇒ CAS 清 token 立即全量重拉。 */
    private suspend fun pullViaSyncCollection(
        cal: Calendar,
        collectionPath: String,
        url: String,
        forceFullPull: Boolean,
        owned: Set<String>,
        p: Progress,
        state: PullState,
        sweepSnapshot: CalendarRepository.PullSweepSnapshot,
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
                val cleared = calendars.clearSyncTokenIfMatches(cal.id, cal.syncToken, cal.ctag, cal.channelRevision)
                if (!cleared) throw StaleCursorCasException()
                state.tokenClearedInDb = true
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
            // 集合级 507 与前进的 token 表示分页。后续页失败会整轮退出，成员错误仍须保留。
            val (landing, items) = batches.last()
            batches[batches.lastIndex] = landing to items.filterNot { item ->
                item.statusCode == 507 && !item.statusMalformed && !item.propsFailed &&
                    memberKey(item.href, landing)?.first?.let { isCollectionHref(it, collectionPath) } == true
            }
            token = pageToken
        }
        // 全部页面读完再落库：路径身份要先看完整结果——同一规范路径上出现多种写法时，这些路径只按字面匹配（见 [sharedPathKeysOf]）
        val outcome = finishReport(cal, collectionPath, batches, full, lastToken, owned, seen, p, previousIssues,
            sweepSnapshot = sweepSnapshot, expectedSweepToken = if (state.tokenClearedInDb) null else cal.syncToken)
        return PullOutcome(outcome.token, tokenCleared, outcome.holdCursor)
    }

    /** 一轮 REPORT 的落库结果：[holdCursor] = 存在无法判断的成员，游标保持原值（[token] 为 null）。 */
    private class ReportOutcome(val token: String?, val holdCursor: Boolean, val more: Boolean = false, val shared: Set<String> = emptySet(), val liveHrefs: Set<String> = emptySet())

    /**
     * 全部页面读完再落库：先收集整轮每个字面成员的观测（只有标签的成员在此补 GET，见 [observeMembers]），
     * 再登记共享键（同一规范路径上出现多种写法的现存资源时，这些路径只按字面匹配，见 [sharedPathKeysOf]），然后处理整轮。
     * 有成员属性全部失败或补读失败时游标不前进、也不做全量对账：推进游标会让这次没读全的成员从此丢失，
     * 按不完整的名单对账会把没读到的行当成已删——下一轮从原游标重读。
     */
    private suspend fun finishReport(
        cal: Calendar,
        collectionPath: String,
        batches: List<Pair<String, List<SyncDavItem>>>,
        full: Boolean,
        lastToken: String?,
        owned: Set<String>,
        seen: MutableSet<String>,
        p: Progress,
        previousIssues: Int,
        reconcileRange: LongRange? = null,
        reconcileFullOnly: Boolean = true,
        eventScope: Boolean = p.allowEvents,
        todoScope: Boolean = p.allowTodos,
        doReconcile: Boolean = true,
        preobserved: List<MemberObservation>? = null,
        completeRound: Boolean = true,
        sweepSnapshot: CalendarRepository.PullSweepSnapshot,
        expectedSweepToken: String?,
    ): ReportOutcome {
        val observations = preobserved ?: observeMembers(cal, collectionPath, batches, owned, p)
        val shared = events.markSharedPaths(cal.id,
            sharedPathKeysOf(observations, collectionPath) + (todoSync?.sharedPaths(cal.id) ?: emptySet()))
        val liveHrefs = observations.mapNotNull { obs ->
            if (!isLiveItem(obs.item) || obs.ics.isNullOrBlank()) return@mapNotNull null
            val href = memberKey(obs.item.href, obs.landingUrl)?.first ?: return@mapNotNull null
            href.takeIf { isDirectMember(it, collectionPath) }
        }.toSet()
        val complete = completeRound && observations.all { obs ->
            val href = memberKey(obs.item.href, obs.landingUrl)?.first
            href != null && ((isCollectionHref(href, collectionPath) && isLiveItem(obs.item)) ||
                (isDirectMember(href, collectionPath) && !obs.item.propsFailed && !obs.item.statusMalformed &&
                    ((obs.item.statusCode == HTTP_NOT_FOUND || obs.item.statusCode == HTTP_GONE) ||
                        (isLiveItem(obs.item) && !obs.ics.isNullOrBlank() && obs.failure == null))))
        }
        if (todoScope && cal.todosEnabled && todoSync != null &&
            !todoSync.preparePull(cal.id, liveHrefs, full && complete)) {
            p.unknownDeleteInCurrentCalendar = true
            return ReportOutcome(null, true)
        }
        val fullLiveHrefs = liveHrefs.takeIf { full && complete && todoScope && cal.todosEnabled }
        if (fullLiveHrefs != null && todoSync != null) {
            for (obs in observations) {
                if (!isLiveItem(obs.item) || obs.ics.isNullOrBlank()) continue
                val href = memberKey(obs.item.href, obs.landingUrl)?.first ?: continue
                if (isDirectMember(href, collectionPath)) todoSync.releaseFullPullPlaceholder(cal.id, href, obs.ics, fullLiveHrefs)
            }
        }
        val page = processItems(cal, collectionPath, observations, seen, owned, p, shared, full, liveHrefs, eventScope, todoScope, fullLiveHrefs, complete)
        if (doReconcile && (if (reconcileFullOnly) full else true) && p.issues.size == previousIssues && complete && !page.uncertain) {
            val guarded = calendars.withPullSweepSnapshot(sweepSnapshot, expectedSweepToken) {
                if (owned != ownedHrefs(cal.id) + (todoSync?.ownedHrefs(cal.id) ?: emptySet())) throw StaleCursorCasException()
                reconcile(cal, seen + owned, reconcileRange, p, shared, eventScope, todoScope, liveHrefs)
            }
            if (!guarded) throw StaleCursorCasException()
        }
        return ReportOutcome(if (page.uncertain || !complete) null else lastToken, page.uncertain || !complete, page.more, shared, liveHrefs)
    }


    /** 退回路径：`REPORT calendar-query` 时间窗（过去 180 天 ~ 未来 365 天），结果按窗口对账。 */
    private suspend fun pullViaCalendarQuery(cal: Calendar, collectionPath: String, url: String, owned: Set<String>, p: Progress,
        sweepSnapshot: CalendarRepository.PullSweepSnapshot, expectedSweepToken: String?): PullOutcome {
        val now = clock()
        val windowStart = now - RANGE_PAST_DAYS * DAY_MS
        val windowEnd = now + RANGE_FUTURE_DAYS * DAY_MS
        // Collect every requested channel before applying either result; a failed query cannot authorize a sweep.
        val queries = mutableListOf<Triple<Boolean, Boolean, Pair<String, List<SyncDavItem>>>>()
        if (p.allowEvents && cal.eventsEnabled) {
            val resp = client.report(url, calendarQueryBody(windowStart, windowEnd), 1)
            if (!resp.isSuccess) throw SyncHttpException(resp.code)
            queries += Triple(true, false, (resp.finalUrl ?: url) to SyncDavReader.readReport(resp.body).items)
        }
        if (p.allowTodos && cal.todosEnabled && todoSync != null) {
            val resp = client.report(url, todoQueryBody(), 1)
            if (!resp.isSuccess) throw SyncHttpException(resp.code)
            queries += Triple(false, true, (resp.finalUrl ?: url) to SyncDavReader.readReport(resp.body).items)
        }
        if (queries.any { hasUnreachableCollection(it.third.second, it.third.first, collectionPath) }) throw SyncProtocolException()
        val previousIssues = p.issues.size
        val observedQueries = queries.map { (eventScope, todoScope, batch) ->
            Triple(eventScope, todoScope, observeMembers(cal, collectionPath, listOf(batch), owned, p))
        }
        events.markSharedPaths(cal.id, sharedPathKeysOf(observedQueries.flatMap { it.third }, collectionPath))
        val allComplete = observedQueries.all { (_, _, observations) -> observations.all { obs ->
            val href = memberKey(obs.item.href, obs.landingUrl)?.first
            href != null && ((isCollectionHref(href, collectionPath) && isLiveItem(obs.item)) ||
                (isDirectMember(href, collectionPath) && !obs.item.propsFailed && !obs.item.statusMalformed &&
                    ((obs.item.statusCode == HTTP_NOT_FOUND || obs.item.statusCode == HTTP_GONE) ||
                        (isLiveItem(obs.item) && !obs.ics.isNullOrBlank() && obs.failure == null))))
        } }
        var hold = false
        val completed = mutableListOf<Triple<Boolean, Set<String>, ReportOutcome>>()
        for ((index, query) in queries.withIndex()) {
            val (eventScope, todoScope, batch) = query
            val seen = mutableSetOf<String>()
            val outcome = finishReport(
                cal, collectionPath, listOf(batch), full = true, lastToken = null, owned,
                seen, p, previousIssues,
                reconcileRange = if (eventScope) windowStart..windowEnd else null,
                reconcileFullOnly = false, eventScope = eventScope, todoScope = todoScope, doReconcile = false,
                preobserved = observedQueries[index].third, completeRound = allComplete,
                sweepSnapshot = sweepSnapshot, expectedSweepToken = expectedSweepToken,
            )
            if (outcome.more) throw SyncProtocolException()
            hold = hold || outcome.holdCursor
            completed += Triple(eventScope, seen.toSet(), outcome)
        }
        if (!hold && p.issues.size == previousIssues) {
            val guarded = calendars.withPullSweepSnapshot(sweepSnapshot, expectedSweepToken) {
                if (owned != ownedHrefs(cal.id) + (todoSync?.ownedHrefs(cal.id) ?: emptySet())) throw StaleCursorCasException()
                for ((eventScope, seen, outcome) in completed) {
                    reconcile(cal, seen + owned, if (eventScope) windowStart..windowEnd else null,
                        p, outcome.shared, eventScope, !eventScope, outcome.liveHrefs)
                }
            }
            if (!guarded) throw StaleCursorCasException()
        }
        return PullOutcome(null, holdCursor = hold)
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
     * 整轮 REPORT 里一个字面成员的观测：内联正文，或只有标签时补 GET 读到的正文（`ics == null` 表示补读失败，[failure] 是原因）。
     * [ownedProbe]：这是对疑似共存组里归本引擎负责的只有标签的条目补做的 GET（见 [observeMembers]）——它失败时处理阶段据此区分
     * 「这条写法上确实没有资源」（404 / 410）与「读不到、存在与否无法判断」（网络 / 5xx 等）。
     */
    private class MemberObservation(
        val landingUrl: String,
        val item: SyncDavItem,
        val ics: String?,
        val etag: String?,
        val failure: Exception? = null,
        val ownedProbe: Boolean = false,
    )

    /**
     * 全部页面读完后、登记共享键之前，先收集整轮每个**现存**字面成员的观测：
     * - 带正文的成功条目直接采用；只有标签的成功条目在这里补 GET（正文与校验值都只认这次 GET 自己的）；
     * - 补读失败（404 / 5xx / 重定向、异物、解析）不证明这条写法上有另一份资源：记下原因，处理时如实报错；
     * - 属性全部失败、404 / 410、非 2xx、集合自身、本引擎负责且本轮只以一种写法出现的资源不补读（处理时按原规则跳过）。
     * 共享键（[sharedPathKeysOf]）要以这些观测为准：只有标签的等价拼写各自 GET 成功就是两份独立资源，不能合并成一行。
     *
     * 疑似共存组（同一规范路径本轮报回了多种字面写法）里归本引擎负责、只有标签的条目也要补 GET：报告里的孤立标签不说明这条写法上
     * 真有一份独立资源——它可能只是已删除资源的残影（标签还在、资源已不在）。不读一次就按标签把它计作存活证据，会让这条路径被登记成
     * 共享键，此后行只按字面匹配、按规范键落进归属过滤的资源被整条跳过。
     */
    private suspend fun observeMembers(
        cal: Calendar,
        collectionPath: String,
        batches: List<Pair<String, List<SyncDavItem>>>,
        owned: Set<String>,
        p: Progress,
    ): List<MemberObservation> {
        // 每个规范路径上本轮报回的现存写法数：可能有多份资源（多种写法）的路径，非本引擎负责的写法必须读出来
        val spellingsPerKey = batches.flatMap { (landingUrl, items) -> items.filter(::isLiveItem).map { memberKey(it.href, landingUrl) } }
            .filterNotNull()
            // 按规范路径（比较键）归组，数的是这条路径上本轮报回的不同字面写法数
            .groupBy({ it.second }, { it.first })
            .mapValues { (_, hrefs) -> hrefs.distinct().size }
        val observations = mutableListOf<MemberObservation>()
        for ((landingUrl, items) in batches) {
            for (item in items) {
                val (href, key) = memberKey(item.href, landingUrl) ?: (null to null)
                val collection = href?.let { isCollectionHref(it, collectionPath) } == true
                val live = isLiveItem(item)
                val ownedProbe = live && key != null && href in owned && spellingsPerKey[key].let { it != null && it > 1 }
                val skipRead = !live || collection
                if (!item.calendarData.isNullOrBlank() || skipRead) {
                    observations += MemberObservation(landingUrl, item, item.calendarData, item.etag)
                    continue
                }
                observations += if (href == null) {
                    MemberObservation(landingUrl, item, null, item.etag, SyncProtocolException())
                } else {
                    readMember(href, landingUrl, item, p, ownedProbe)
                }
            }
        }
        return observations
    }

    /** 成员 href（按落地地址解析的规范路径）与比较键；href 无法解析时为 null。 */
    private fun memberKey(rawHref: String, landingUrl: String): Pair<String, String>? {
        val href = try {
            HrefNormalizer.canonicalize(rawHref, landingUrl)
        } catch (e: Exception) {
            null
        } ?: return null
        return href to (EventRepository.canonicalPathForCompare(href) ?: href)
    }

    /** 条目本身报告为现存：属性没有全部失败，资源级状态（如有）可解析且为 2xx。 */
    private fun isLiveItem(item: SyncDavItem): Boolean = !item.propsFailed && !item.statusMalformed && (item.statusCode == null || item.statusCode in 200..299)

    /** 只有标签的成员补 GET：正文与校验值都只认这次 GET 自己的 ETag。报告里的标签只属于报告那一刻的资源，不与另一次响应的正文拼接——
     *  否则本地编辑后会拿着它条件覆盖一份从未读到的版本；GET 没带标签就留空，推送时按无标签路径重新取证 */
    private suspend fun readMember(href: String, landingUrl: String, item: SyncDavItem, p: Progress, ownedProbe: Boolean = false): MemberObservation {
        val url = absolute(href) ?: return MemberObservation(landingUrl, item, null, item.etag, SyncProtocolException(), ownedProbe)
        return try {
            val resp = getMember(url)
            if (!resp.isSuccess) MemberObservation(landingUrl, item, null, item.etag, SyncHttpException(resp.code), ownedProbe)
            else if (resp.body.isBlank()) MemberObservation(landingUrl, item, null, item.etag, SyncProtocolException(), ownedProbe)
            else MemberObservation(landingUrl, item, resp.body, EtagNormalizer.forStorage(resp.header("ETag")), ownedProbe = ownedProbe)
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            MemberObservation(landingUrl, item, null, item.etag, e, ownedProbe)
        }
    }

    /**
     * 同一次拉取里服务器用多种等价写法报回同一规范路径上的多个**现存**资源（如 `custom.ics` 与 `%63ustom.ics` 各一份）的规范路径：
     * 它把等价路径当成不同资源，这些路径上的行各自成行、互不覆盖，不按等价路径合并。
     * 以整轮的成员观测（[observeMembers]）为准，且在归属过滤**之前**取齐同一规范路径上全部写法的现存证据：
     * - 带内联正文或补读成功（读到了正文）的条目是一份现存资源——只有标签的条目一律以补 GET 的结果为准，报告里的孤立标签本身不是证据；
     * - 补读失败（404 / 5xx / 重定向、异物、解析）与属性全部失败、404 / 410 的条目不说明那条路径上另有一份资源，不算证据。
     */
    private fun sharedPathKeysOf(observations: List<MemberObservation>, collectionPath: String): Set<String> {
        val hrefsPerKey = HashMap<String, MutableSet<String>>()
        for (obs in observations) {
            if (!isLiveItem(obs.item) || obs.ics.isNullOrBlank()) continue
            val href = HrefNormalizer.canonicalize(obs.item.href, obs.landingUrl) ?: obs.item.href
            if (!isDirectMember(href, collectionPath)) continue
            hrefsPerKey.getOrPut(EventRepository.canonicalPathForCompare(href) ?: href) { mutableSetOf() } += href
        }
        return hrefsPerKey.filterValues { it.size > 1 }.keys
    }

    /** 一轮多状态响应的处理结果：[more] = 集合自身 5xx（还有更多结果）；[uncertain] = 有成员存在与否或内容无法判断。 */
    private class PageOutcome(val more: Boolean, val uncertain: Boolean)

    /**
     * 处理一轮多状态响应里的成员观测。属性全部失败的成员（[SyncDavItem.propsFailed]）既不证明存在也不是成员级 404：
     * 不登记共享路径、不按缺席删除本地行（计入 [seen]），并让调用方不推进游标、不把这一轮当作完整对账的依据。
     */
    private suspend fun processItems(
        cal: Calendar,
        collectionPath: String,
        observations: List<MemberObservation>,
        seen: MutableSet<String>,
        owned: Set<String>,
        p: Progress,
        // 服务器已证明区分多种等价写法的规范路径（[sharedPathKeysOf]）：这些路径上的行只按字面路径匹配
        shared: Set<String>,
        full: Boolean,
        liveHrefs: Set<String>,
        eventScope: Boolean,
        todoScope: Boolean,
        fullLiveHrefs: Set<String>?,
        completeRound: Boolean,
    ): PageOutcome {
        var more = false
        // Never apply a tombstone while another member observation might be its live spelling.
        var uncertain = !completeRound || observations.any { obs ->
            val href = memberKey(obs.item.href, obs.landingUrl)?.first
            href == null || (!isCollectionHref(href, collectionPath) &&
                (obs.item.propsFailed || obs.item.statusMalformed || obs.failure != null ||
                    (obs.item.statusCode != null && obs.item.statusCode !in 200..299 &&
                        obs.item.statusCode != HTTP_NOT_FOUND && obs.item.statusCode != HTTP_GONE)))
        }
        // 路径身份按等价写法归一（未保留字符的百分号编码等）：服务器换一种拼写报回在途操作涉及的资源时仍是同一条资源；
        // 服务器区分多种写法的路径例外（[shared]）：那里的另一种写法是另一份资源，在途资源也只按字面拼写认
        val ownedKeys = owned.mapNotNull(EventRepository::canonicalPathForCompare).toSet()
        for (obs in observations) {
            val item = obs.item
            try {
                val href = HrefNormalizer.canonicalize(item.href, obs.landingUrl) ?: throw SyncProtocolException()
                if (isCollectionHref(href, collectionPath)) {
                    if ((item.statusCode ?: HTTP_OK) >= 500) more = true
                    else item.statusCode?.takeUnless { it in 200..299 }?.let { throw SyncHttpException(it) }
                    continue
                }
                if (!isDirectMember(href, collectionPath)) throw SyncProtocolException()
                val key = EventRepository.canonicalPathForCompare(href) ?: href
                if (item.propsFailed || item.statusMalformed) {
                    seen += key
                    uncertain = true
                    continue
                }
                // A canonical match alone cannot establish which literal member was deleted.
                // In an incremental report the other spelling may still exist remotely.
                if (!uncertain && !full && key !in shared && (item.statusCode == HTTP_NOT_FOUND || item.statusCode == HTTP_GONE)) {
                    val known = events.listByCalendar(cal.id, includeDeleted = true).mapNotNull { it.remoteHref } +
                        calendars.listIndexedResourceHrefs(cal.id) + owned
                    val otherLiteral = known.any { it != href && EventRepository.canonicalPathForCompare(it) == key } ||
                        (todoSync?.hasOtherLiteralRemoteHref(cal.id, href) == true)
                    if (otherLiteral) {
                        p.unknownDeleteInCurrentCalendar = true
                        continue
                    }
                }
                if (if (key in shared) href in owned else key in ownedKeys) {
                    seen += if (key in shared) href else key
                    if (!uncertain && (item.statusCode == HTTP_NOT_FOUND || item.statusCode == HTTP_GONE) &&
                        todoScope && cal.todosEnabled && todoSync != null &&
                        todoSync.ownedHrefs(cal.id).any { candidate ->
                            if (key in shared) candidate == href else EventRepository.canonicalPathForCompare(candidate) == key
                        } &&
                        liveHrefs.none { if (key in shared) it == href else EventRepository.canonicalPathForCompare(it) == key }) {
                        countTodoOutcome(todoSync.applyRemoteDelete(cal.id, href), p)
                    }
                    // 疑似共存组里对归本引擎负责的只有标签条目补读失败：404 / 410 说明这条写法上确实没有资源（不算存活证据，照旧跳过）；
                    // 网络 / 5xx 等读不到时它存在与否无法判断——不推进游标、不做全量对账，下一轮从原游标重读
                    if (obs.failure != null) uncertain = true
                    continue
                }
                if (item.statusCode == HTTP_NOT_FOUND || item.statusCode == HTTP_GONE) {
                    // Full reports may contain historical tombstones before or after a live spelling.
                    val live = liveHrefs.any { candidate ->
                        if (key in shared) candidate == href else EventRepository.canonicalPathForCompare(candidate) == key
                    }
                    if (!live && !uncertain) removeRemoteDeleted(cal, href, p, shared, full, eventScope, todoScope)
                    continue
                }
                item.statusCode?.takeUnless { it in 200..299 }?.let { throw SyncHttpException(it) }
                // 区分多种写法的路径按字面记入 seen（成员对账只认字面拼写）；其余按等价写法归一
                seen += if (key in shared) href else key
                obs.failure?.let { throw it }
                upsertRemoteItem(cal, href, obs.ics, obs.etag, p, eventScope, todoScope, fullLiveHrefs)
            } catch (e: Exception) {
                p.issues += syncIssue(SyncPhase.PULL, e)
            }
        }
        return PageOutcome(more, uncertain)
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
            // 只读探测墓碑（结果未知的新目标写入被删除后留下）占着的路径不算「归本引擎负责」：拉取把那条路径上的资源作为独立资源
            // 交给用户（它单独成行），用户确认后可以按普通删除处理它——这是这份残留可完成的出口；在此之前引擎不删它
            val probeTombstone = entry.opKind == OutboxOpKind.DELETE && event.deletedAtMs != null
            fun claim(href: String?) {
                val claimed = canonical(href) ?: return
                if (probeTombstone && unconfirmedNewTargetAt(entry, event, claimed, entry.oldEtag ?: event.etag)) result -= claimed else result += claimed
            }
            if (probeTombstone && entry.targetHref != null) {
                canonical(entry.targetHref)?.let { if (targetCal != null && ownsHref(targetCal, it)) claim(it) }
            }
            if (entry.targetCalendarId == calendarId) {
                // CREATE：预期的新资源路径；DELETE：MOVE 中途被删除时旧日历资源（旧资源在 old_remote_href）
                claim(
                    when {
                        entry.opKind == OutboxOpKind.DELETE -> entry.oldRemoteHref
                        entry.targetHref != null -> entry.targetHref
                        entry.opKind == OutboxOpKind.CREATE -> defaultPath(event, targetCal)
                        else -> null
                    },
                )
            }
            if (entry.oldCalendarId == calendarId) claim(entry.oldRemoteHref)
            if (event.calendarId == calendarId) {
                claim(event.remoteHref)
                claim(outbox.putSubmissionRecord(entry.eventId)?.href)
            }
        }
        return result
    }

    private fun isDirectMember(href: String, collectionPath: String): Boolean =
        href.startsWith(collectionPath) && href.removePrefix(collectionPath).let { it.isNotEmpty() && '/' !in it }

    private fun isCollectionHref(href: String, collectionPath: String): Boolean =
        HrefNormalizer.same(href, collectionPath) || HrefNormalizer.same("$href/", collectionPath)

    private fun removeRemoteDeleted(cal: Calendar, href: String, p: Progress, shared: Set<String>, full: Boolean, eventScope: Boolean, todoScope: Boolean) {
        val canonicalKey = EventRepository.canonicalPathForCompare(href) ?: href
        val literalOnly = canonicalKey in shared
        val existingEvent = if (literalOnly) {
            events.listByCalendar(cal.id, includeDeleted = true).firstOrNull { it.remoteHref == href }
        } else {
            events.getByHref(cal.id, href)
        }
        val knownTodo = todoSync?.hasRemoteHref(cal.id, href, shared) == true
        if (existingEvent == null) {
            if (todoScope && cal.todosEnabled && todoSync != null) {
                countTodoOutcome(todoSync.applyRemoteDelete(cal.id, href), p)
            }
            val matchedIndexHrefs = if (literalOnly) {
                listOfNotNull(href.takeIf { calendars.getIndexedResourceKind(cal.id, it) != null })
            } else {
                calendars.listIndexedResourceHrefs(cal.id).filter {
                    it == href || EventRepository.canonicalPathForCompare(it) == canonicalKey
                }
            }
            if (matchedIndexHrefs.isNotEmpty()) {
                for (indexedHref in matchedIndexHrefs) {
                    val kind = calendars.getIndexedResourceKind(cal.id, indexedHref)
                    val participates = when (kind) {
                        "VEVENT" -> eventScope && cal.eventsEnabled
                        "VTODO" -> todoScope && cal.todosEnabled
                        else -> eventScope && todoScope && cal.eventsEnabled && cal.todosEnabled
                    }
                    if (participates) calendars.deleteIndexedResource(cal.id, indexedHref)
                }
            } else if (!knownTodo && !full && cal.todosEnabled && cal.eventsEnabled) {
                // 混合集合启用期间遇到索引/表均未知的无正文删除：本轮结束后持久化重置游标并置 events_initialized=0
                p.unknownDeleteInCurrentCalendar = true
            }
            return
        }
        if (knownTodo && todoScope && cal.todosEnabled && todoSync != null) {
            countTodoOutcome(todoSync.applyRemoteDelete(cal.id, href), p)
        }
        if (!eventScope || !cal.eventsEnabled) return
        if (events.markDeletedRemote(cal.id, href)) p.pulledConflicts++ else p.pulledDeleted++
        calendars.deleteIndexedResource(cal.id, href)
        if (!literalOnly) {
            existingEvent.remoteHref?.takeIf { it != href }?.let { calendars.deleteIndexedResource(cal.id, it) }
        }
    }

    private fun countTodoOutcome(outcome: TodoSyncEngine.RemoteTodoOutcome, p: Progress) {
        when (outcome) {
            TodoSyncEngine.RemoteTodoOutcome.INSERTED -> p.pulledInserted++
            TodoSyncEngine.RemoteTodoOutcome.UPDATED -> p.pulledUpdated++
            TodoSyncEngine.RemoteTodoOutcome.DELETED -> p.pulledDeleted++
            TodoSyncEngine.RemoteTodoOutcome.CONFLICT -> p.pulledConflicts++
            else -> Unit
        }
    }

    /** 落库一个成员观测：[ics] / [etag] 来自内联正文或补 GET（见 [observeMembers] / [readMember]）。 */
    private suspend fun upsertRemoteItem(cal: Calendar, href: String, inlineIcs: String?, inlineEtag: String?, p: Progress, eventScope: Boolean, todoScope: Boolean, fullLiveHrefs: Set<String>?) {
        val ics = inlineIcs?.takeIf { it.isNotBlank() } ?: throw SyncProtocolException()
        val etag = EtagNormalizer.forStorage(inlineEtag)
        val kind = classifyIcsComponentKind(ics)
        val participates = when (kind) {
            "VEVENT" -> eventScope && cal.eventsEnabled
            "VTODO" -> todoScope && cal.todosEnabled
            else -> (eventScope && cal.eventsEnabled) || (todoScope && cal.todosEnabled)
        }
        if (!participates) {
            // An observed skipped-channel member may establish a previously absent index entry;
            // existing entries remain untouched until that channel participates.
            if (calendars.getIndexedResourceKind(cal.id, href) == null) {
                calendars.upsertIndexedResource(cal.id, href, kind, etag)
            }
            return
        }
        calendars.upsertIndexedResource(cal.id, href, kind, etag)
        // P1-4：MIXED_UNSUPPORTED 除登记索引外，还须在启用待办通道时落入待办只读隔离（保留原文与 MIXED_COMPONENTS）
        if (kind == "MIXED_UNSUPPORTED") {
            if (todoScope && cal.todosEnabled && todoSync != null) {
                countTodoOutcome(todoSync.applyRemoteTodo(cal, href, etag, ics, p.zone, fullLiveHrefs = fullLiveHrefs), p)
            }
            return
        }
        if (kind == "VTODO") {
            if (todoScope && cal.todosEnabled && todoSync != null) {
                countTodoOutcome(todoSync.applyRemoteTodo(cal, href, etag, ics, p.zone, fullLiveHrefs = fullLiveHrefs), p)
            }
            return
        }
        if (!eventScope || !cal.eventsEnabled) return
        val uid = mainUid(ics, href, p.zone) ?: return
        // 明确读到这条路径上的版本：留到拉取结束统一换进以它为来源的快照（[refreshObservedSnapshots]）
        EventRepository.canonicalPathForCompare(href)?.let { key -> p.observedSnapshotVersions[key] = EventRepository.SnapshotObservation(href, etag, ics) }
        when (events.upsertFromRemote(cal.id, uid, href, etag, ics, p.zone, refreshSnapshots = false)) {
            is EventRepository.RemoteUpsertResult.Inserted -> p.pulledInserted++
            is EventRepository.RemoteUpsertResult.UpdatedClean -> p.pulledUpdated++
            is EventRepository.RemoteUpsertResult.MarkedConflict -> p.pulledConflicts++
            is EventRepository.RemoteUpsertResult.SkippedDirty, is EventRepository.RemoteUpsertResult.Unchanged -> Unit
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
        eventScope: Boolean = p.allowEvents,
        todoScope: Boolean = p.allowTodos,
        todoLiveHrefs: Set<String>,
    ) {
        // [seen] 含本次报回的资源与在途操作涉及的资源（owned），一律按等价路径写法归一后比较
        val seenKeys = seen.mapNotNull(EventRepository::canonicalPathForCompare).toSet()
        val eventRows = if (eventScope && cal.eventsEnabled) events.listByCalendar(cal.id, includeDeleted = true) else emptyList()
        for (row in eventRows) {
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
            calendars.deleteIndexedResource(cal.id, href)
            row.remoteHref.takeIf { it != href }?.let { calendars.deleteIndexedResource(cal.id, it) }
        }
        // 全量对账同时清扫已缺席的纯索引条目（如 VTODO / MIXED_UNSUPPORTED / UNKNOWN）
        if (window == null) {
            if (todoScope && cal.todosEnabled && todoSync != null) {
                todoSync.reconcileMissing(
                    calendarId = cal.id,
                    seen = todoLiveHrefs,
                    seenKeys = todoLiveHrefs.mapNotNull(EventRepository::canonicalPathForCompare).toSet(),
                    shared = shared,
                    canonicalize = ::canonical,
                    compareKey = EventRepository::canonicalPathForCompare,
                )
            }
            for (indexedHref in calendars.listIndexedResourceHrefs(cal.id)) {
                val canonicalHref = canonical(indexedHref) ?: indexedHref
                val key = EventRepository.canonicalPathForCompare(canonicalHref) ?: canonicalHref
                if (if (key in shared) canonicalHref in seen else key in seenKeys) continue
                val kind = calendars.getIndexedResourceKind(cal.id, indexedHref)
                if ((kind == "VEVENT" && !eventScope) || (kind != "VEVENT" && !todoScope)) continue
                calendars.deleteIndexedResource(cal.id, indexedHref)
            }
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

    /**
     * 结果未知的新目标上仍留有本事件的资源：不删除、保持待探测（墓碑与行都保留）。这是一条提示而非失败——
     * 同步本身没有出错，是有一份副本的归属要人工核对（拉取会把它作为独立资源交给用户，见 [ownedHrefs]）。
     */
    private val unconfirmedResidueIssue = SyncIssue(SyncPhase.PUSH, SyncIssueKind.UNCONFIRMED_RESIDUE, severity = SyncSeverity.NOTICE)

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
     * 标签与正文同属这一条 response 且正文相符才保存；PROPFIND 只有标签、不带正文时这一次响应证明不了标签属于哪份正文——不再补 GET 拼接，标签留空。
     * 绝不把一次响应里的标签与未经核对的正文拼接，也不在正文对不上时返回任何标签；
     * 最后一次读取必须是读到了正文并核对过的那一次：之后（或之间）目标被顶替时按分叉处理，不带着「已确认」的结论进入下一步。
     * 较晚的配对 PROPFIND 读到了另一份正文时再 GET 一次作为最后一次读取：目标确实换版（最后一次读取仍是另一份正文）是一次确实观测到的
     * 换版，不当作「标签留空、两端相同」收敛为 CLEAN，而是把读到的远端版本原样交给分叉处理（冲突 + 快照），由用户决定去留；
     * 目标已回到已核对的正文（A→B→A 的换版窗口）时中间标签作废、标签留空。
     */
    private suspend fun resolveVerifiedEtag(
        resp: DavResponse,
        url: String,
        expectedIcs: String,
        event: Event,
        zone: ZoneId,
    ): VerifiedEtag {
        EtagNormalizer.forStorage(resp.header("ETag"))?.let { return VerifiedEtag.Matched(it) }
        val remote = getMember(url)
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
        // 只接受与请求成员同一资源的那条成功 response 里成对出现的正文与标签：孤立标签不能与前面 GET 的正文拼接成「已确认」的条件，
        // 标签留空（持续没有强标签的服务器仍能收敛为「两端相同」）
        if (listedBody == null) return VerifiedEtag.Matched(null)
        // 较晚的配对 PROPFIND 读到的正文与已核对过的 GET 正文不同。两种情形必须分开：目标确实换成了另一份（他端修改 / 顶替），
        // 或只是 A→B→A 的换版窗口里读到了中间版（最后一次 GET 时目标又回到了已核对的正文）。以再一次 GET 作为最后一次读取：
        // 仍是已核对的正文 ⇒ 中间标签作废（这对标签绝不能落到本行上），标签留空、持续没有强标签的服务器仍能收敛为「两端相同」；
        // 否则这次读取确实看到了另一份正文——按分叉处理（冲突 + 这次读到的远端版本），不保存中间版标签、不收敛为 CLEAN
        if (!sameResource(listedBody, expectedIcs, event.uid, zone)) {
            val settled = getMember(url)
            if (!settled.isSuccess) {
                return if (settled.code == HTTP_NOT_FOUND || settled.code == HTTP_GONE) {
                    VerifiedEtag.Mismatched(null)
                } else {
                    VerifiedEtag.Unreachable(settled.code)
                }
            }
            if (sameResource(settled.body, expectedIcs, event.uid, zone)) {
                return VerifiedEtag.Matched(EtagNormalizer.forStorage(settled.header("ETag")))
            }
            // 分叉快照只取最后一次 GET 自己读到的那份（正文与标签出自同一次读取）：早先 PROPFIND 成对读到的正文 / 标签只是中间观测，
            // 最后一次 GET 既已读到另一份正文，就不能再回退用 PROPFIND 的标签去描述一个此刻已不在的版本——那是把过期的标签落进冲突快照
            return VerifiedEtag.Mismatched(settled)
        }
        return VerifiedEtag.Matched(EtagNormalizer.forStorage(listedTag))
    }

    /**
     * `PROPFIND Depth 0` 与请求成员同一资源的那条成功 response 里的原始 `getetag` 与 `calendar-data`（标签与正文出自同一条 response 才算一对，
     * 命名空间 / 唯一性 / 显式成功状态均按 [SyncDavReader.readEtagWithBody] 严格核实）。
     * 成员取证不跨路径：请求被重定向到别的 URI 时，落地资源不一定是请求成员，这对标签与正文不采用。
     * 正文恢复为 iCalendar 的传输形态（行尾 `\r\n`，折行原样保留）：XML 解析按 XML 1.0 §2.11 把元素文本里的行尾统一成 `\n`，
     * 直接使用会让「读到的远端版本」与 GET 读到的同一份资源在原文层面不等。
     */
    private suspend fun propfindEtagWithBody(url: String): Pair<String?, String?>? {
        val resp = client.propfind(url, 0, PROPFIND_ETAG_BODY)
        if (!resp.isSuccess || !resp.landedOn(url)) return null
        val pair = SyncDavReader.readEtagWithBody(resp.body, resp.finalUrl ?: url) ?: return null
        return pair.first to pair.second?.let(::restoreTransportLineEndings)
    }

    private fun restoreTransportLineEndings(body: String): String = IcsDocument.parse(body).serialize(preserveFolding = true)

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

    /**
     * 两份正文是否是同一份**完整表示**：解析（合并续行）后的内容行逐条、按原顺序相等。只容忍折行形态与行尾差异；
     * 行序重排、参数顺序变化、增删任何属性行都算不同版本——删除授权、标签配对核实只认这个口径，不退到语义相等。
     */
    private fun sameRepresentation(a: String, b: String): Boolean = try {
        IcsDocument.parse(a).lines.map { it.raw } == IcsDocument.parse(b).lines.map { it.raw }
    } catch (e: Exception) {
        if (e is CancellationException) throw e
        false
    }

    /**
     * 源副本这次读到的整份正文，是否就是本行在这条源路径上自己发出过的一次 PUT（结果未知 [PutResult.UNKNOWN]：回执丢失、写入其实已落盘；
     * 或在绑定路径上按值结算成 [PutResult.CONFIRMED]）：迁移清理源预检里「可接受版本」的第二种——源换版不是他端修改，而是本行自己的写入，
     * 它已被获确认的目标副本（本行更新的版本）取代，可以用这次 GET 自带的强标签试删。被拒的尝试不在 [OutboxRepository.putAttemptsAt] 的结果里。
     *
     * 它只回答「这次换版是谁写的」，不是归属证据：路径必须是本行已绑定的源路径 [oldPath]（不据此认领任何新目标），
     * 正文必须与本行留痕的提交整份表示一致（不是语义相等），且仅在源预检 / 412 复查的删除授权里使用。
     * 只认发起门禁那一世代的操作之前留下的尝试（[beforeGeneration]，调用方传入当前 outbox 行的世代）：续跑时请求阶段随行保留，
     * 同世代或更晚世代的留痕不算「更早的写入」。
     */
    private fun ownLostWriteAt(source: DavResponse, event: Event, oldPath: String, beforeGeneration: Long): Boolean =
        outbox.putAttemptsAt(event.id, oldPath).any { it.generation < beforeGeneration && sameRepresentation(source.body, it.ics) }

    /**
     * 源 DELETE 结果未知（[OutboxEntry.sourceDeleteEtag] 非空）后的续跑核验：源副本仍在时，只有强标签仍是请求条件里的那一枚
     * （缺标签、弱标签、换标签都不算），且这次 GET 读到的远端正文仍是原授权的完整表示，才沿用原强标签续发一次条件 DELETE
     *（MOVE 步骤 2 的门禁、发包前复读、MOVE→DELETE 合并分支三处同一口径）。
     * 完整表示按原强标签有没有带指纹的配对记录分两种：有配对记录（[EventRepository.isPairedTag] 三参）必须按这次读到的远端正文核对配对指纹，
     * 不得回退到与获确认的目标版本比对；无配对记录（此前由无旧强标签分支发出）由调用方的 [representationMatches] 判定。
     * 调用前须已确认这次读取成功、且槽位是本行的。
     */
    private fun sourceDeleteContinuationHolds(
        event: Event,
        op: OutboxEntry,
        oldPath: String,
        source: DavResponse,
        representationMatches: () -> Boolean,
    ): Boolean {
        val prior = op.sourceDeleteEtag ?: return false
        return mayResumeSourceDelete(prior, directStrongEtag(source),
            hasPair = { events.isPairedTag(event.id, oldPath, prior) },
            matchesPair = { events.isPairedTag(event.id, oldPath, prior, source.body) },
            matchesTarget = representationMatches,
        )
    }

    private fun canonical(href: String?): String? = HrefNormalizer.canonicalize(href, origin)

    private fun absolute(href: String?): String? = canonical(href)?.let { HrefNormalizer.toUrl(origin, it) }

    /**
     * 读取单个成员资源。响应若被重定向到别的字面路径（同源的其它成员或集合），读到的 ETag 与正文就不属于请求的那个资源：
     * 不能拿来核对目标、配对标签、认领副本或充当条件写入的依据。此处直接抛出 [SyncMemberRedirectException]，
     * 让各调用点按「目标状态未知」处理（与网络中断同级：本轮终止、稍后重试），不返回任何可被误用的响应。
     */
    private suspend fun getMember(url: String): DavResponse {
        val resp = client.get(url)
        if (resp.landedOn(url)) return resp
        throw SyncMemberRedirectException(url, resp.finalUrl)
    }

    /** 同步过程中的计数与错误累积。 */
    private class Progress(
        val zone: ZoneId,
        val allowEvents: Boolean = true,
        val allowTodos: Boolean = false,
        /** 全局「本应用 ↔ 服务器」类别开关：决定未分类集合的默认通道，与本次请求的类别无关。 */
        val suiteEvents: Boolean = true,
        val suiteTodos: Boolean = true,
    ) {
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
        val observedSnapshotVersions = LinkedHashMap<String, EventRepository.SnapshotObservation>()
        var unknownDeleteInCurrentCalendar = false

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

        /** 4xx 里重试可能成功、不能当作服务器对这次写入的明确拒绝的状态：认证 / 代理认证 / 超时 / 限流 / 锁定 / 依赖未满足（207 成员状态）。 */
        private val RETRYABLE_4XX = setOf(401, 407, 408, 423, 424, 429)

        /**
         * 服务器明确拒绝了这次写入（没有落盘）：4xx 且不属于 [RETRYABLE_4XX]，也没有被 412 / 404 / 410 的专门分支处理。
         * 这样的提交记录必须按拒绝落库——它既不能继续挂着当作结果不明，更不能成为「目标路径上的资源是本行写的」的证据。
         */
        private fun isExplicitRejection(code: Int): Boolean = code in 400..499 && code !in RETRYABLE_4XX

        /** sync-token 失效时服务器可能返回的状态码（`valid-sync-token` 错误）。 */
        private val SYNC_TOKEN_INVALID = setOf(403, 409, 412)

        private const val HTTP_OK = 200
        private const val HTTP_ACCEPTED = 202
        private const val HTTP_MULTI_STATUS = 207
        private const val HTTP_NOT_FOUND = 404
        private const val HTTP_METHOD_NOT_ALLOWED = 405
        private const val HTTP_PRECONDITION_FAILED = 412
        private const val HTTP_GONE = 410
        private const val HTTP_NOT_IMPLEMENTED = 501

        /** 源 `DELETE` 结果未知之后源副本已换标签：无法排除是他端删除后重建的副本，保留源、不再删。 */
        private const val SOURCE_RECREATED_MESSAGE =
            "上次删除源副本的结果未能确认，此后源副本已被重建（ETag 已变）：为避免误删重建的副本，源副本未删除，请核对两个日历中的副本"

        /** 同批共迁的兄弟成员（仍在清理）在目标日历的副本已变化：整组停止清理，本行源副本不删。 */
        private const val COHORT_SIBLING_CHANGED_MESSAGE = "同批迁移的兄弟成员的目标副本已变化，源副本未删除"

        /** 同批共迁的成员已先结算（源已删、outbox 已清）后目标副本发生变化：没有别的行会为它报错，由本行落下这条错误。 */
        private const val COHORT_FROZEN_MESSAGE = "同批迁移的成员在目标日历的副本已变化，本组源副本未删除，请核对两个日历中的副本"

        /** 写请求（PUT / DELETE）可以从中得出「服务器已确定处理这次写入」的响应：207 须解析出本成员自己的状态。 */
        private val WRITE_CONFIRMED_CODES = setOf(200, 201, 204)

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

        private fun todoQueryBody(): String = """<?xml version="1.0" encoding="utf-8"?>
<c:calendar-query xmlns:c="$NS_C" xmlns:d="DAV:"><d:prop><d:getetag/><c:calendar-data/></d:prop><c:filter>
<c:comp-filter name="VCALENDAR"><c:comp-filter name="VTODO"/></c:comp-filter>
</c:filter></c:calendar-query>"""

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
