package cn.vectory.calwidget.core.sync

import cn.vectory.calwidget.core.caldav.CalDavClient
import cn.vectory.calwidget.core.caldav.CalDavException
import cn.vectory.calwidget.core.caldav.DavResponse
import cn.vectory.calwidget.core.caldav.EtagNormalizer
import cn.vectory.calwidget.core.caldav.HrefNormalizer
import cn.vectory.calwidget.core.ical.VTodoEditor
import cn.vectory.calwidget.core.ical.VTodoSemantic
import cn.vectory.calwidget.core.model.Calendar
import cn.vectory.calwidget.core.storage.CalendarRepository
import cn.vectory.calwidget.core.storage.EventRepository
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
import cn.vectory.calwidget.core.storage.TodoOutboxRecord
import cn.vectory.calwidget.core.storage.TodoOutboxRepository
import cn.vectory.calwidget.core.storage.TodoRecurrenceOpRepository
import cn.vectory.calwidget.core.storage.TodoRecord
import cn.vectory.calwidget.core.storage.TodoRepository
import cn.vectory.calwidget.core.storage.TodoUpsertResult
import cn.vectory.calwidget.core.storage.evaluateDeletePermission
import cn.vectory.calwidget.core.storage.evaluateOverwritePermission
import java.time.ZoneId
import java.util.UUID
import kotlinx.coroutines.CancellationException

/** 单轮 `VTODO` 推送与重复收敛摘要。 */
data class TodoSyncReport(
    val recurrenceConverged: Int = 0,
    val recurrenceConflicts: Int = 0,
    val pushed: Int = 0,
    val pushRetrying: Int = 0,
    val pushConflicts: Int = 0,
    val pushErrors: Int = 0,
    val pulledInserted: Int = 0,
    val pulledUpdated: Int = 0,
    val pulledDeleted: Int = 0,
    val pulledQuarantined: Int = 0,
    val pulledConflicts: Int = 0,
    val errors: List<String> = emptyList(),
    val issues: List<SyncIssue> = emptyList(),
)

/**
 * CalDAV `VTODO` 推送、重复待办两步收敛与远端成员落库协调器（docs/DESIGN.md §13.4–§13.5）。
 *
 * 拉取与集合游标（`ctag`/`sync_token`/CAS/`todos_initialized`）仍由物理集合级 [DefaultSyncEngine]
 * 统一编排；本类负责：
 * - 先收敛活跃 `todo_recurrence_ops`（归档 + 推进两步幂等）；
 * - 推送 `todo_outbox`（与 S1 `ContactSyncEngine` 同等的强 ETag 指纹+世代校验、`UNKNOWN` 恢复、202 退避、412 语义自愈/冲突、两阶段 `MOVE`）；
 * - 处理从 `sync-collection` / `calendar-query` 分发过来的 `VTODO` 成员与删除（含资源分类与只读隔离）。
 */
class TodoSyncEngine(
    private val client: CalDavClient,
    private val db: SqlDatabase,
    private val calendars: CalendarRepository = CalendarRepository(db),
    private val todos: TodoRepository = TodoRepository(db),
    private val outbox: TodoOutboxRepository = TodoOutboxRepository(db),
    private val recurrenceOps: TodoRecurrenceOpRepository = TodoRecurrenceOpRepository(db),
    private val safety: ResourceSafetyStore = ResourceSafetyStore(db, ResourceTableSet.TODO),
    private val advancer: VTodoRecurrenceAdvancer = VTodoRecurrenceAdvancer(db, calendars, todos, outbox, recurrenceOps),
    private val clock: () -> Long = System::currentTimeMillis,
    private val ids: () -> String = { UUID.randomUUID().toString() },
    private val editor: VTodoEditor = VTodoEditor(),
) {
    /**
     * 推送所有活跃重复推进日志与到期 `todo_outbox`。
     *
     * 删除屏障（docs/DESIGN.md §14.5）：[skipCalendarIds] 内的清单（远端缺失冻结、或仍有未决创建意图的同源路径）上，
     * 其 `todo_outbox` 已由 [TodoOutboxRepository.listDue] 按清单过滤，这里再按清单暂停**引用这些清单的**重复推进日志
     * （原集合、归档集合任一命中即跳过，不做远端读写）；其他清单的推送照常进行。
     */
    suspend fun pushPending(
        systemZone: ZoneId = ZoneId.systemDefault(),
        skipCalendarIds: Set<String> = emptySet(),
    ): TodoSyncReport {
        val state = MutableReport()
        todos.repairEmptyUpdates(skipCalendarIds)

        // 1. 先收敛活跃重复待办两步日志（互斥保护：相关主任务与归档由 advancer 接管）
        val protectedMasterIds = mutableSetOf<String>()
        val protectedArchiveIds = mutableSetOf<String>()
        for (op in recurrenceOps.listActive()) {
            protectedMasterIds += op.masterTodoId
            op.archiveTodoId?.let { protectedArchiveIds += it }
            if (op.originCalendarId in skipCalendarIds) continue
            val archiveCalendarId = op.archiveTodoId?.let { todos.get(it)?.calendarId }
            if (archiveCalendarId != null && archiveCalendarId in skipCalendarIds) continue
            when (advancer.reconcileRemoteOp(client, op, systemZone) { calendarId -> calendarId !in skipCalendarIds }) {
                RecurrenceConvergenceResult.CONVERGED_DONE -> {
                    state.recurrenceConverged++
                    protectedMasterIds -= op.masterTodoId
                    op.archiveTodoId?.let { protectedArchiveIds -= it }
                }
                RecurrenceConvergenceResult.CONFLICT -> {
                    state.recurrenceConflicts++
                    state.addIssue(SyncIssue(SyncPhase.PUSH, SyncIssueKind.CONFLICT), op.masterUid)
                }
                RecurrenceConvergenceResult.ARCHIVE_CONFIRMED_WAITING_MASTER,
                RecurrenceConvergenceResult.RETRY_LATER,
                -> Unit
            }
        }

        // 2. 推送其余到期 todo_outbox 条目
        for (op in outbox.listDue(clock())) {
            if (op.todoId in protectedMasterIds || op.todoId in protectedArchiveIds) continue
            val todo = todos.get(op.todoId)
            if (todo == null) {
                outbox.complete(op.todoId, op.generation)
                continue
            }
            // 源清单与目标清单（移动）任一属于本轮排除的清单：不推送、不改退避，条目原样留到解冻 / 清理之后
            if (todo.calendarId in skipCalendarIds || op.targetCalendarId in skipCalendarIds || op.oldCalendarId in skipCalendarIds) continue
            if (todo.isQuarantined && op.opKind != ResourceOpKind.DELETE) {
                failPermanent(op, state, "隔离待办只读，禁止推送：${todo.quarantineReason}", SyncIssueKind.INVALID_TARGET)
                continue
            }
            if (todo.syncStatus == ResourceSyncStatus.CONFLICT || todo.syncStatus == ResourceSyncStatus.ERROR) continue
            // 同一成员已有其他行时先安排完整复查；不能在推送前抢占唯一键。
            val target = if (op.opKind == ResourceOpKind.CREATE || op.opKind == ResourceOpKind.MOVE) {
                calendars.get(op.targetCalendarId)?.let { resolveTargetHref(it, op.confirmedTargetHref ?: op.targetHref, todo.uid) }
            } else op.targetHref ?: todo.remoteHref
            val targetCalendarId = if (op.opKind == ResourceOpKind.DELETE) op.oldCalendarId ?: todo.calendarId else op.targetCalendarId
            val actualTarget = if (op.opKind == ResourceOpKind.DELETE) op.oldRemoteHref ?: todo.remoteHref else target
            if (actualTarget != null && !todos.isDirectTodoMember(targetCalendarId, actualTarget)) {
                failPermanent(op, state, "待办路径不属于实际清单", SyncIssueKind.INVALID_TARGET)
                continue
            }
            if (target != null && !verifyOlderAttemptsAtOtherPaths(op, todo, target, state)) continue
            val occupied = target != null && todos.listByCalendar(op.targetCalendarId, includeDeleted = true).any {
                it.id != todo.id && sameHref(op.targetCalendarId, it.remoteHref, target)
            }
            if (occupied) {
                db.transaction { tx ->
                    tx.exec("UPDATE calendars SET todos_initialized = 0 WHERE id = ? AND todos_enabled = 1", op.targetCalendarId)
                }
                try {
                    if (target != null) verifyOccupied(op, todo, target, state)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    backoff(op, state, syncIssue(SyncPhase.PUSH, e), todo.summary)
                }
                continue
            }
            try {
                when (op.opKind) {
                    ResourceOpKind.CREATE -> pushCreate(op, todo, systemZone, state)
                    ResourceOpKind.UPDATE -> pushUpdate(op, todo, systemZone, state)
                    ResourceOpKind.MOVE -> pushMove(op, todo, systemZone, state)
                    ResourceOpKind.DELETE -> pushDelete(op, todo, systemZone, state)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                backoff(op, state, syncIssue(SyncPhase.PUSH, e), todo.summary)
            }
        }

        return state.toReport()
    }

    fun sharedPaths(calendarId: String): Set<String> = todos.sharedPaths(calendarId)

    fun hasRemoteHref(calendarId: String, href: String, shared: Set<String>): Boolean {
        val rows = todos.listByCalendar(calendarId, includeDeleted = true)
        if (rows.any { it.remoteHref == href }) return true
        val key = EventRepository.canonicalPathForCompare(href) ?: return false
        return key !in shared && rows.any { EventRepository.canonicalPathForCompare(it.remoteHref) == key }
    }

    fun hasOtherLiteralRemoteHref(calendarId: String, href: String): Boolean {
        val key = EventRepository.canonicalPathForCompare(href) ?: return false
        return todos.listByCalendar(calendarId, includeDeleted = true).any {
            it.remoteHref != null && it.remoteHref != href && EventRepository.canonicalPathForCompare(it.remoteHref) == key
        }
    }

    /** 完整枚举的本地预处理；false 要求调用方安排全量复查。 */
    fun preparePull(calendarId: String, liveHrefs: Set<String>, full: Boolean): Boolean =
        todos.preparePull(calendarId, liveHrefs, full)

    fun releaseFullPullPlaceholder(calendarId: String, href: String, body: String, liveHrefs: Set<String>): Boolean =
        todos.releaseFullPullPlaceholder(calendarId, href, body, liveHrefs)

    /** 包含退避操作的路径快照；每轮推送和拉取后都应重新读取。 */
    fun ownedHrefs(calendarId: String): Set<String> = buildSet {
        fun claim(href: String?) {
            href?.let { HrefNormalizer.canonicalize(it, client.serverUrl) }?.let(::add)
        }
        for (op in outbox.listAll()) {
            val row = todos.get(op.todoId)
            if (op.targetCalendarId == calendarId) {
                claim(op.targetHref)
                claim(op.confirmedTargetHref)
                if (op.opKind == ResourceOpKind.DELETE && op.oldCalendarId == null) claim(op.oldRemoteHref)
                if (op.opKind == ResourceOpKind.CREATE && op.targetHref == null && row != null) {
                    calendars.get(calendarId)?.let { claim(resolveTargetHref(it, null, row.uid)) }
                }
            }
            if (op.oldCalendarId == calendarId) claim(op.oldRemoteHref)
            if (row?.calendarId == calendarId && op.opKind != ResourceOpKind.MOVE) claim(row.remoteHref)
            for (attempt in safety.listPutAttempts(op.todoId)) {
                if (attempt.containerId == calendarId && attempt.isUnknown) claim(attempt.href)
            }
        }
        for (op in recurrenceOps.listActive()) {
            if (op.originCalendarId == calendarId) {
                claim(op.masterHref)
                claim(op.archiveHref)
            }
            todos.get(op.masterTodoId)?.takeIf { it.calendarId == calendarId }?.let { claim(it.remoteHref) }
            op.archiveTodoId?.let(todos::get)?.takeIf { it.calendarId == calendarId }?.let { claim(it.remoteHref) }
        }
    }

    /** 将混合或独立集合拉取到的单个 `VTODO` ICS 落库（异常资源只读隔离）。 */
    fun applyRemoteTodo(
        calendar: Calendar,
        canonicalHref: String,
        rawEtag: String?,
        rawIcs: String,
        systemZone: ZoneId = ZoneId.systemDefault(),
        fullLiveHrefs: Set<String>? = null,
    ): RemoteTodoOutcome {
        if (isProtectedPull(calendar.id, canonicalHref)) return RemoteTodoOutcome.UNCHANGED
        val etag = EtagNormalizer.forStorage(rawEtag)
        val index = editor.index(rawIcs, uid = null, systemZone = systemZone)
        val fp = if (EtagNormalizer.strongToken(etag) != null) editor.representationFingerprint(rawIcs).orEmpty() else ""

        if (index.isQuarantined || index.uid.isNullOrBlank()) {
            val reason = index.quarantineReason ?: "MISSING_UID"
            todos.quarantineFromRemote(
                calendarId = calendar.id,
                remoteHref = canonicalHref,
                etag = etag,
                icalendarData = rawIcs,
                reason = reason,
                uid = index.uid,
                summary = index.summary,
                contentFp = fp.ifBlank { null },
                fullLiveHrefs = fullLiveHrefs,
            )
            return RemoteTodoOutcome.QUARANTINED
        }
        return when (
            todos.upsertFromRemote(
                calendarId = calendar.id,
                uid = index.uid,
                remoteHref = canonicalHref,
                etag = etag,
                icalendarData = rawIcs,
                contentFp = fp,
                fields = index.toTodoFields(),
                source = TagPairSource.PULL,
                fullLiveHrefs = fullLiveHrefs,
            )
        ) {
            is TodoUpsertResult.Inserted -> RemoteTodoOutcome.INSERTED
            is TodoUpsertResult.UpdatedClean -> RemoteTodoOutcome.UPDATED
            is TodoUpsertResult.MarkedConflict -> RemoteTodoOutcome.CONFLICT
            is TodoUpsertResult.Unchanged,
            is TodoUpsertResult.SkippedDirty,
            -> RemoteTodoOutcome.UNCHANGED
        }
    }

    /** 处理远端删除某个 `VTODO` 路径（保留脏行冲突与活跃重复日志核对证据）。 */
    fun applyRemoteDelete(calendarId: String, canonicalHref: String): RemoteTodoOutcome {
        val rows = todos.listByCalendar(calendarId, includeDeleted = true).filter { sameHref(calendarId, it.remoteHref, canonicalHref) }
        if (rows.isEmpty()) return RemoteTodoOutcome.UNCHANGED
        val affected = todos.reconcileMissingGroup(calendarId, canonicalHref, rows)
        if (affected == 0) return RemoteTodoOutcome.UNCHANGED
        return if (rows.any { todos.get(it.id)?.syncStatus == ResourceSyncStatus.CONFLICT && it.syncStatus != ResourceSyncStatus.CONFLICT }) {
            RemoteTodoOutcome.CONFLICT
        } else RemoteTodoOutcome.DELETED
    }

    /** 全量拉取对账完成后，把不在本轮枚举集合内的本地远端待办标记为远端删除。 */
    fun reconcileMissing(
        calendarId: String,
        seen: Set<String>,
        seenKeys: Set<String>,
        shared: Set<String>,
        canonicalize: (String) -> String?,
        compareKey: (String) -> String?,
    ): Int {
        var affected = 0
        val groups = todos.listByCalendar(calendarId, includeDeleted = true)
            .filter { it.remoteHref != null }
            .groupBy { row ->
                val canon = canonicalize(row.remoteHref!!) ?: row.remoteHref
                val key = compareKey(canon) ?: canon
                if (key in shared) canon else key
            }
        for ((identity, rows) in groups) {
            val firstHref = canonicalize(rows.first().remoteHref!!) ?: rows.first().remoteHref!!
            val key = compareKey(firstHref) ?: firstHref
            if (if (key in shared) identity in seen else identity in seenKeys) continue
            affected += todos.reconcileMissingGroup(calendarId, rows.first().remoteHref!!, rows)
        }
        return affected
    }

    private fun sameHref(calendarId: String, a: String?, b: String): Boolean {
        if (a == null) return false
        val left = HrefNormalizer.canonicalize(a, client.serverUrl) ?: return false
        val right = HrefNormalizer.canonicalize(b, client.serverUrl) ?: return false
        if (left == right) return true
        val key = EventRepository.canonicalPathForCompare(left) ?: return false
        return key !in sharedPaths(calendarId) && key == EventRepository.canonicalPathForCompare(right)
    }

    private fun isProtectedPull(calendarId: String, href: String): Boolean =
        ownedHrefs(calendarId).any { sameHref(calendarId, it, href) }

    private suspend fun verifyOlderAttemptsAtOtherPaths(op: TodoOutboxRecord, todo: TodoRecord, target: String, p: MutableReport): Boolean {
        for (attempt in safety.listPutAttempts(todo.id).filter { it.isUnknown && it.href != target }) {
            if (!todos.isDirectTodoMember(attempt.containerId, attempt.href)) {
                backoff(op, p, SyncIssue(SyncPhase.PUSH, SyncIssueKind.PROTOCOL), todo.summary)
                return false
            }
            val url = absolute(attempt.href) ?: run {
                backoff(op, p, SyncIssue(SyncPhase.PUSH, SyncIssueKind.PROTOCOL), todo.summary)
                return false
            }
            val response = try { getExact(url) } catch (e: CalDavException) {
                backoff(op, p, syncIssue(SyncPhase.PUSH, e), todo.summary)
                return false
            }
            when {
                response.code == HTTP_NOT_FOUND || response.code == HTTP_GONE -> safety.settlePutAttempt(attempt.attemptNo, ResourcePutResult.REJECTED)
                response.code in 200..299 -> {
                    val etag = EtagNormalizer.forStorage(response.header("ETag"))
                    if (attempt.containerId != op.targetCalendarId) {
                        todos.requestFullTodoPull(attempt.containerId)
                        if (sameRepresentation(response.body, attempt.body)) {
                            safety.settlePutAttempt(attempt.attemptNo, ResourcePutResult.CONFIRMED, etag)
                            continue
                        }
                        backoff(op, p, SyncIssue(SyncPhase.PUSH, SyncIssueKind.CONFLICT), todo.summary)
                        return false
                    }
                    val fp = if (EtagNormalizer.strongToken(etag) != null) editor.representationFingerprint(response.body) else null
                    todos.settlePushConflict(todo.id, op.generation, attempt.href, etag, response.body, false, fp, "先前路径的未决写入仍存在，需确认后继续")
                    p.pushConflicts++
                    p.addIssue(SyncIssue(SyncPhase.PUSH, SyncIssueKind.CONFLICT), todo.summary)
                    return false
                }
                else -> {
                    backoff(op, p, SyncIssue(SyncPhase.PUSH, SyncIssueKind.SERVER, httpStatus = response.code), todo.summary)
                    return false
                }
            }
        }
        return true
    }

    /** 占位时只读核对曾经提交的同世代正文；没有证据绝不发写请求。 */
    private suspend fun verifyOccupied(op: TodoOutboxRecord, todo: TodoRecord, href: String, p: MutableReport) {
        val url = absolute(href) ?: return
        val unknown = safety.listPutAttempts(todo.id, href).lastOrNull {
            it.isUnknown && (it.generation == op.generation || op.opKind == ResourceOpKind.CREATE) && it.opKind == op.opKind
        }
        val expected = unknown?.body ?: if (op.opKind == ResourceOpKind.MOVE && op.confirmedTargetHref == href) op.confirmedTargetIcs else null
        val check = getExact(url)
        if (check.code !in 200..299) {
            if (check.code == HTTP_NOT_FOUND || check.code == HTTP_GONE) {
                if (op.opKind == ResourceOpKind.UPDATE || (op.opKind == ResourceOpKind.MOVE && op.isMoveCleanupOnly)) {
                    todos.settlePushConflict(todo.id, op.generation, href, null, null, true, null, "占位目标已在远端删除")
                    p.pushConflicts++
                    p.addIssue(SyncIssue(SyncPhase.PUSH, SyncIssueKind.CONFLICT), todo.summary)
                }
            } else {
                backoff(op, p, SyncIssue(SyncPhase.PUSH, SyncIssueKind.SERVER, httpStatus = check.code), todo.summary)
            }
            return
        }
        val etag = EtagNormalizer.forStorage(check.header("ETag"))
        val fp = if (EtagNormalizer.strongToken(etag) != null) editor.representationFingerprint(check.body) else null
        // A GET proves one literal spelling only. Alias removal requires a complete
        // collection listing, so leave UPDATE/DELETE for full-pull reconciliation.
        if (op.opKind == ResourceOpKind.UPDATE || op.opKind == ResourceOpKind.DELETE) {
            val baseline = safety.listRecreateBaselines(todo.id).lastOrNull { it.isConfirmed && it.href == href }
            if (baseline == null || !sameRepresentation(check.body, baseline.body)) {
                todos.settlePushConflict(todo.id, op.generation, href, etag, check.body, false, fp, "占位目标与已确认基线不一致")
                p.pushConflicts++
                p.addIssue(SyncIssue(SyncPhase.PUSH, SyncIssueKind.CONFLICT), todo.summary)
            }
            return
        }
        if (expected == null || !sameRepresentation(check.body, expected)) {
            todos.settlePushConflict(todo.id, op.generation, href, etag, check.body, false, fp, "占位目标与已提交内容不一致")
            p.pushConflicts++
            p.addIssue(SyncIssue(SyncPhase.PUSH, SyncIssueKind.CONFLICT), todo.summary)
            return
        }
        if (op.opKind == ResourceOpKind.MOVE) {
            if (todos.confirmMoveTarget(todo.id, op.generation, href, check.body, etag)) {
                unknown?.let { safety.settlePutAttempt(it.attemptNo, ResourcePutResult.CONFIRMED, etag) }
            }
        } else if (unknown != null && op.opKind == ResourceOpKind.CREATE) {
            if (todos.settlePushSuccess(todo.id, op.generation, unknown.entityVersion, op.targetCalendarId, href, etag, fp, TagPairSource.GET, unknown.body)) {
                safety.settlePutAttempt(unknown.attemptNo, ResourcePutResult.CONFIRMED, etag)
                p.pushed++
            }
        }
    }

    // A redirected response is never evidence about the requested literal member,
    // including a 404 reached through a redirect.
    private suspend fun getExact(url: String): DavResponse {
        val response = client.get(url)
        return if (response.landedOn(url)) response else response.copy(code = 599, headers = emptyMap(), body = "")
    }

    private fun sameRepresentation(left: String, right: String): Boolean {
        val fingerprint = editor.representationFingerprint(left) ?: return false
        return fingerprint == editor.representationFingerprint(right)
    }

    enum class RemoteTodoOutcome { INSERTED, UPDATED, DELETED, QUARANTINED, CONFLICT, UNCHANGED }

    // ---------------------------------------------------------------- Push internals

    private suspend fun pushCreate(op: TodoOutboxRecord, todo: TodoRecord, zone: ZoneId, p: MutableReport) {
        val cal = calendars.get(op.targetCalendarId)
        if (cal == null || !cal.isTodoEditable) {
            failPermanent(op, p, "目标待办集合不存在或不可写", SyncIssueKind.PERMISSION)
            return
        }
        val targetHref = resolveTargetHref(cal, op.targetHref, todo.uid)
        val targetUrl = targetHref?.let(::absolute)
        if (targetHref == null || targetUrl == null) {
            failPermanent(op, p, "无法生成合法待办资源路径", SyncIssueKind.INVALID_TARGET)
            return
        }

        val pendingUnknown = safety.listPutAttempts(todo.id, targetHref).lastOrNull { it.isUnknown && it.opKind == ResourceOpKind.CREATE }
        if (pendingUnknown != null) {
            if (recoverUnknownCreate(op, todo, cal.id, targetHref, targetUrl, pendingUnknown, zone, p)) return
        }

        val body = todo.icalendarData
        val attemptNo = safety.recordPutAttempt(
            entityId = todo.id,
            generation = op.generation,
            opKind = ResourceOpKind.CREATE,
            containerId = cal.id,
            href = targetHref,
            body = body,
            entityVersion = todo.version,
            condKind = PutAttemptCond.IF_NONE_MATCH_ANY,
        )
        val response = try {
            client.put(targetUrl, body, contentType = ICAL_CONTENT_TYPE, ifNoneMatchAny = true)
        } catch (e: CalDavException) {
            backoff(op, p, syncIssue(SyncPhase.PUSH, e), todo.summary)
            return
        }

        when {
            response.code in 200..299 && response.code != HTTP_ACCEPTED -> {
                val confirmed = resolveConfirmedEtagAndFp(response, targetUrl, todo.uid, body, zone)
                if (confirmed.bodyDiverged) {
                    safety.settlePutAttempt(attemptNo, ResourcePutResult.CONFIRMED, confirmed.etag)
                    todos.settlePushConflict(todo.id, op.generation, targetHref, confirmed.etag, confirmed.verifiedBody, false, null, "写入后回读发现远端已被其他端修改")
                    p.pushConflicts++
                    p.addIssue(SyncIssue(SyncPhase.PUSH, SyncIssueKind.CONFLICT), todo.summary)
                    return
                }
                safety.settlePutAttempt(attemptNo, ResourcePutResult.CONFIRMED, confirmed.etag)
                if (todos.settlePushSuccess(todo.id, op.generation, todo.version, cal.id, targetHref, confirmed.etag, confirmed.contentFp, confirmed.source)) p.pushed++
            }
            response.code == HTTP_ACCEPTED -> {
                backoff(op, p, SyncIssue(SyncPhase.PUSH, SyncIssueKind.ACCEPTED_PENDING, httpStatus = HTTP_ACCEPTED), todo.summary)
            }
            response.code == HTTP_PRECONDITION_FAILED -> {
                handlePut412(op, todo, cal.id, targetHref, targetUrl, body, attemptNo, zone, p)
            }
            response.code == HTTP_REQUEST_TIMEOUT || response.code == HTTP_TOO_MANY_REQUESTS || response.code in 500..599 -> {
                if (response.code == HTTP_TOO_MANY_REQUESTS) {
                    safety.settlePutAttempt(attemptNo, ResourcePutResult.REJECTED)
                }
                backoff(op, p, SyncIssue(SyncPhase.PUSH, SyncIssueKind.SERVER, httpStatus = response.code), todo.summary)
            }
            else -> {
                safety.settlePutAttempt(attemptNo, ResourcePutResult.REJECTED)
                failPermanent(op, p, "HTTP ${response.code}", mapHttpFailure(response.code), response.code)
            }
        }
    }

    private suspend fun recoverUnknownCreate(
        op: TodoOutboxRecord,
        todo: TodoRecord,
        calId: String,
        targetHref: String,
        targetUrl: String,
        attempt: ResourcePutAttempt,
        zone: ZoneId,
        p: MutableReport,
    ): Boolean {
        val get = getExact(targetUrl)
        return when {
            get.code in 200..299 -> {
                val remoteBody = get.body
                val remoteEtag = EtagNormalizer.forStorage(get.header("ETag"))
                val remoteStrong = EtagNormalizer.strongToken(remoteEtag)
                val remoteFp = editor.representationFingerprint(remoteBody)
                val uid = todo.uid.orEmpty()
                if (sameRepresentation(remoteBody, attempt.body)) {
                    val sameAsCurrent = sameRepresentation(remoteBody, todo.icalendarData)
                    val expectedVer = if (sameAsCurrent) todo.version else attempt.entityVersion
                    if (todos.settlePushSuccess(todo.id, op.generation, expectedVer, calId, targetHref, remoteEtag, if (remoteStrong != null) remoteFp else null, TagPairSource.GET, attempt.body)) {
                        safety.settlePutAttempt(attempt.attemptNo, ResourcePutResult.CONFIRMED, remoteEtag)
                        p.pushed++
                    }
                } else {
                    todos.settlePushConflict(todo.id, op.generation, targetHref, remoteEtag, remoteBody, false, if (remoteStrong != null) remoteFp else null, "创建结果未知，复核发现远端存在不同版本")
                    p.pushConflicts++
                    p.addIssue(SyncIssue(SyncPhase.PUSH, SyncIssueKind.CONFLICT), todo.summary)
                }
                true
            }
            get.code == HTTP_NOT_FOUND || get.code == HTTP_GONE -> {
                if (attempt.condKind == PutAttemptCond.IF_NONE_MATCH_ANY) {
                    safety.settlePutAttempt(attempt.attemptNo, ResourcePutResult.REJECTED)
                    false
                } else {
                    backoff(op, p, SyncIssue(SyncPhase.PUSH, SyncIssueKind.SERVER, httpStatus = get.code), todo.summary)
                    true
                }
            }
            else -> {
                backoff(op, p, SyncIssue(SyncPhase.PUSH, SyncIssueKind.SERVER, httpStatus = get.code), todo.summary)
                true
            }
        }
    }

    private suspend fun pushUpdate(op: TodoOutboxRecord, todo: TodoRecord, zone: ZoneId, p: MutableReport) {
        val cal = calendars.get(op.targetCalendarId)
        if (cal == null || !cal.isTodoEditable) {
            failPermanent(op, p, "目标待办集合不存在或不可写", SyncIssueKind.PERMISSION)
            return
        }
        val targetHref = op.targetHref ?: todo.remoteHref
        if (targetHref.isNullOrBlank()) {
            pushCreate(op.copy(opKind = ResourceOpKind.CREATE), todo, zone, p)
            return
        }
        val targetUrl = absolute(targetHref) ?: run {
            failPermanent(op, p, "无法拼接合法待办 URL", SyncIssueKind.INVALID_TARGET)
            return
        }

        val latestAttempt = safety.listPutAttempts(todo.id, targetHref).lastOrNull { it.isUnknown || it.generation == op.generation }
        val hasPaired = hasVerifiedTagPair(todo, targetHref, todo.etag, op.generation, allowCurrentBody = false) ||
            hasUserApprovedOverride(todo, targetHref, op.generation)
        var verifiedEtag = EtagNormalizer.strongToken(todo.etag)
        val decision = evaluateOverwritePermission(
            etag = todo.etag,
            hasPairedStrongTag = hasPaired,
            latestAttemptResult = latestAttempt?.result,
            baselineKind = safety.listRecreateBaselines(todo.id).lastOrNull { it.href == targetHref }?.kind,
        )
        if (latestAttempt?.isUnknown == true) {
            val recovered = recoverUnknownUpdate(op, todo, cal.id, targetHref, targetUrl, latestAttempt, zone, p)
            if (recovered != null) {
                if (recovered.isBlank()) return
                verifiedEtag = recovered
            }
        } else if (decision != ResourceEvidenceDecision.ALLOW || verifiedEtag == null) {
            verifiedEtag = reverifyForUpdate(op, todo, targetHref, targetUrl, zone, p) ?: return
        }

        val strongEtag = verifiedEtag ?: return
        val body = todo.icalendarData
        val attemptNo = safety.recordPutAttempt(
            entityId = todo.id,
            generation = op.generation,
            opKind = ResourceOpKind.UPDATE,
            containerId = cal.id,
            href = targetHref,
            body = body,
            entityVersion = todo.version,
            condKind = PutAttemptCond.IF_MATCH,
            condEtag = strongEtag,
        )
        val response = try {
            client.put(targetUrl, body, contentType = ICAL_CONTENT_TYPE, ifMatchEtag = strongEtag)
        } catch (e: CalDavException) {
            backoff(op, p, syncIssue(SyncPhase.PUSH, e), todo.summary)
            return
        }

        when {
            response.code in 200..299 && response.code != HTTP_ACCEPTED -> {
                val confirmed = resolveConfirmedEtagAndFp(response, targetUrl, todo.uid, body, zone)
                if (confirmed.bodyDiverged) {
                    safety.settlePutAttempt(attemptNo, ResourcePutResult.CONFIRMED, confirmed.etag)
                    todos.settlePushConflict(todo.id, op.generation, targetHref, confirmed.etag, confirmed.verifiedBody, false, null, "写入后回读发现远端已被其他端修改")
                    p.pushConflicts++
                    p.addIssue(SyncIssue(SyncPhase.PUSH, SyncIssueKind.CONFLICT), todo.summary)
                    return
                }
                safety.settlePutAttempt(attemptNo, ResourcePutResult.CONFIRMED, confirmed.etag)
                if (todos.settlePushSuccess(todo.id, op.generation, todo.version, cal.id, targetHref, confirmed.etag, confirmed.contentFp, confirmed.source)) p.pushed++
            }
            response.code == HTTP_ACCEPTED -> {
                backoff(op, p, SyncIssue(SyncPhase.PUSH, SyncIssueKind.ACCEPTED_PENDING, httpStatus = HTTP_ACCEPTED), todo.summary)
            }
            response.code == HTTP_PRECONDITION_FAILED -> {
                safety.invalidateTagPairsAt(todo.id, targetHref, todo.etag)
                handlePut412(op, todo, cal.id, targetHref, targetUrl, body, attemptNo, zone, p)
            }
            response.code == HTTP_NOT_FOUND || response.code == HTTP_GONE -> {
                safety.settlePutAttempt(attemptNo, ResourcePutResult.REJECTED)
                todos.settlePushConflict(todo.id, op.generation, targetHref, null, null, true, null, "远端待办已被删除")
                p.pushConflicts++
                p.addIssue(SyncIssue(SyncPhase.PUSH, SyncIssueKind.CONFLICT, httpStatus = response.code), todo.summary)
            }
            response.code == HTTP_REQUEST_TIMEOUT || response.code == HTTP_TOO_MANY_REQUESTS || response.code in 500..599 -> {
                if (response.code == HTTP_TOO_MANY_REQUESTS) {
                    safety.settlePutAttempt(attemptNo, ResourcePutResult.REJECTED)
                }
                backoff(op, p, SyncIssue(SyncPhase.PUSH, SyncIssueKind.SERVER, httpStatus = response.code), todo.summary)
            }
            else -> {
                safety.settlePutAttempt(attemptNo, ResourcePutResult.REJECTED)
                failPermanent(op, p, "HTTP ${response.code}", mapHttpFailure(response.code), response.code)
            }
        }
    }

    private suspend fun recoverUnknownUpdate(
        op: TodoOutboxRecord,
        todo: TodoRecord,
        calId: String,
        targetHref: String,
        targetUrl: String,
        attempt: ResourcePutAttempt,
        zone: ZoneId,
        p: MutableReport,
    ): String? {
        val get = getExact(targetUrl)
        val uid = todo.uid.orEmpty()
        return when {
            get.code in 200..299 -> {
                val remoteBody = get.body
                val remoteEtag = EtagNormalizer.forStorage(get.header("ETag"))
                val remoteStrong = EtagNormalizer.strongToken(remoteEtag)
                val remoteFp = editor.representationFingerprint(remoteBody)
                when {
                    sameRepresentation(remoteBody, attempt.body) -> {
                        safety.settlePutAttempt(attempt.attemptNo, ResourcePutResult.CONFIRMED, remoteEtag)
                        if (sameRepresentation(remoteBody, todo.icalendarData)) {
                            todos.settlePushSuccess(todo.id, op.generation, todo.version, calId, targetHref, remoteEtag, if (remoteStrong != null) remoteFp else null, TagPairSource.GET)
                            p.pushed++
                            ""
                        } else if (remoteStrong != null && remoteFp != null) {
                            todos.refreshVerifiedEtag(todo.id, targetHref, remoteStrong, remoteFp, TagPairSource.GET, op.generation)
                            remoteStrong
                        } else {
                            backoff(op, p, SyncIssue(SyncPhase.PUSH, SyncIssueKind.PROTOCOL), todo.summary)
                            ""
                        }
                    }
                    matchesConfirmedBaseline(todo.id, targetHref, uid, remoteBody, zone) && remoteStrong != null && remoteFp != null -> {
                        safety.settlePutAttempt(attempt.attemptNo, ResourcePutResult.REJECTED)
                        todos.refreshVerifiedEtag(todo.id, targetHref, remoteStrong, remoteFp, TagPairSource.GET, op.generation)
                        remoteStrong
                    }
                    else -> {
                        todos.settlePushConflict(todo.id, op.generation, targetHref, remoteEtag, remoteBody, false, if (remoteStrong != null) remoteFp else null, "更新结果未知，复核发现远端已变更")
                        p.pushConflicts++
                        p.addIssue(SyncIssue(SyncPhase.PUSH, SyncIssueKind.CONFLICT), todo.summary)
                        ""
                    }
                }
            }
            get.code == HTTP_NOT_FOUND || get.code == HTTP_GONE -> {
                todos.settlePushConflict(todo.id, op.generation, targetHref, null, null, true, null, "远端待办已被删除")
                p.pushConflicts++
                p.addIssue(SyncIssue(SyncPhase.PUSH, SyncIssueKind.CONFLICT, httpStatus = get.code), todo.summary)
                ""
            }
            else -> {
                backoff(op, p, SyncIssue(SyncPhase.PUSH, SyncIssueKind.SERVER, httpStatus = get.code), todo.summary)
                ""
            }
        }
    }

    private suspend fun reverifyForUpdate(
        op: TodoOutboxRecord,
        todo: TodoRecord,
        targetHref: String,
        targetUrl: String,
        zone: ZoneId,
        p: MutableReport,
    ): String? {
        val get = getExact(targetUrl)
        val uid = todo.uid.orEmpty()
        when {
            get.code in 200..299 -> {
                val remoteBody = get.body
                val remoteStrong = EtagNormalizer.strongToken(get.header("ETag"))
                val remoteFp = editor.representationFingerprint(remoteBody)
                if (remoteStrong == null || remoteFp == null) {
                    backoff(op, p, SyncIssue(SyncPhase.PUSH, SyncIssueKind.PROTOCOL), todo.summary)
                    return null
                }
                if (VTodoSemantic.equal(remoteBody, todo.icalendarData, uid, zone, ignoreVolatile = true)) {
                    todos.settlePushSuccess(todo.id, op.generation, todo.version, op.targetCalendarId, targetHref, remoteStrong, remoteFp, TagPairSource.GET)
                    p.pushed++
                    return null
                }
                if (matchesConfirmedBaseline(todo.id, targetHref, uid, remoteBody, zone)) {
                    todos.refreshVerifiedEtag(todo.id, targetHref, remoteStrong, remoteFp, TagPairSource.GET, op.generation)
                    return remoteStrong
                }
                todos.settlePushConflict(todo.id, op.generation, targetHref, remoteStrong, remoteBody, false, remoteFp, "缺少可用强 ETag，复核发现远端已变化")
                p.pushConflicts++
                p.addIssue(SyncIssue(SyncPhase.PUSH, SyncIssueKind.CONFLICT), todo.summary)
                return null
            }
            get.code == HTTP_NOT_FOUND || get.code == HTTP_GONE -> {
                todos.settlePushConflict(todo.id, op.generation, targetHref, null, null, true, null, "远端待办已被删除")
                p.pushConflicts++
                p.addIssue(SyncIssue(SyncPhase.PUSH, SyncIssueKind.CONFLICT, httpStatus = get.code), todo.summary)
                return null
            }
            else -> {
                backoff(op, p, SyncIssue(SyncPhase.PUSH, SyncIssueKind.SERVER, httpStatus = get.code), todo.summary)
                return null
            }
        }
    }

    private suspend fun handlePut412(
        op: TodoOutboxRecord,
        todo: TodoRecord,
        calId: String,
        targetHref: String,
        targetUrl: String,
        localBody: String,
        attemptNo: Long,
        zone: ZoneId,
        p: MutableReport,
    ) {
        safety.settlePutAttempt(attemptNo, ResourcePutResult.REJECTED)
        val get = getExact(targetUrl)
        val uid = todo.uid.orEmpty()
        when {
            get.code in 200..299 -> {
                val remoteBody = get.body
                val remoteEtag = EtagNormalizer.forStorage(get.header("ETag"))
                val remoteStrong = EtagNormalizer.strongToken(remoteEtag)
                val remoteFp = editor.representationFingerprint(remoteBody)
                if (op.opKind != ResourceOpKind.CREATE && VTodoSemantic.equal(remoteBody, localBody, uid, zone, ignoreVolatile = true)) {
                    if (todos.settlePushSuccess(todo.id, op.generation, todo.version, calId, targetHref, remoteEtag, if (remoteStrong != null) remoteFp else null, TagPairSource.GET)) {
                        p.pushed++
                    }
                } else {
                    todos.settlePushConflict(todo.id, op.generation, targetHref, remoteEtag, remoteBody, false, if (remoteStrong != null) remoteFp else null, "HTTP 412：远端存在不同版本")
                    p.pushConflicts++
                    p.addIssue(SyncIssue(SyncPhase.PUSH, SyncIssueKind.CONFLICT, httpStatus = HTTP_PRECONDITION_FAILED), todo.summary)
                }
            }
            get.code == HTTP_NOT_FOUND || get.code == HTTP_GONE -> {
                todos.settlePushConflict(todo.id, op.generation, targetHref, null, null, true, null, "HTTP 412：远端待办已被删除")
                p.pushConflicts++
                p.addIssue(SyncIssue(SyncPhase.PUSH, SyncIssueKind.CONFLICT, httpStatus = HTTP_PRECONDITION_FAILED), todo.summary)
            }
            else -> backoff(op, p, SyncIssue(SyncPhase.PUSH, SyncIssueKind.SERVER, httpStatus = get.code), todo.summary)
        }
    }

    private suspend fun pushMove(op: TodoOutboxRecord, todo: TodoRecord, zone: ZoneId, p: MutableReport) {
        val targetCal = calendars.get(op.targetCalendarId)
        if (targetCal == null || !targetCal.isTodoEditable) {
            failPermanent(op, p, "目标待办集合不存在或不可写", SyncIssueKind.PERMISSION)
            return
        }
        val uid = todo.uid.orEmpty()
        var confirmedHref = op.confirmedTargetHref
        var confirmedIcs = op.confirmedTargetIcs
        var confirmedEtag = op.confirmedTargetEtag
        var confirmedFp: String? = null
        var confirmedSource = TagPairSource.PUT

        if (!op.isMoveCleanupOnly || confirmedHref == null) {
            val targetHref = resolveTargetHref(targetCal, op.targetHref, todo.uid)
            val targetUrl = targetHref?.let(::absolute)
            if (targetHref == null || targetUrl == null) {
                failPermanent(op, p, "无法生成合法目标待办路径", SyncIssueKind.INVALID_TARGET)
                return
            }
            val body = todo.icalendarData
            val unknown = safety.listPutAttempts(todo.id, targetHref).lastOrNull {
                it.isUnknown && it.opKind == ResourceOpKind.MOVE
            }
            if (unknown != null) {
                val check = getExact(targetUrl)
                when {
                    check.code in 200..299 -> {
                        val etag = EtagNormalizer.forStorage(check.header("ETag"))
                        if (!sameRepresentation(check.body, unknown.body)) {
                            todos.settlePushConflict(todo.id, op.generation, targetHref, etag, check.body, false, null, "移动结果未知，目标内容已变化")
                            p.pushConflicts++
                            p.addIssue(SyncIssue(SyncPhase.PUSH, SyncIssueKind.CONFLICT), todo.summary)
                            return
                        }
                        if (!todos.confirmMoveTarget(todo.id, op.generation, targetHref, check.body, etag)) return
                        safety.settlePutAttempt(unknown.attemptNo, ResourcePutResult.CONFIRMED, etag)
                        // 下轮复核目标再清理源，避免持久化失败或并发编辑时继续执行。
                        return
                    }
                    check.code == HTTP_NOT_FOUND || check.code == HTTP_GONE ->
                        safety.settlePutAttempt(unknown.attemptNo, ResourcePutResult.REJECTED)
                    else -> {
                        backoff(op, p, SyncIssue(SyncPhase.PUSH, SyncIssueKind.SERVER, httpStatus = check.code), todo.summary)
                        return
                    }
                }
            }
            val attemptNo = safety.recordPutAttempt(todo.id, op.generation, ResourceOpKind.MOVE, targetCal.id, targetHref, body, todo.version, PutAttemptCond.IF_NONE_MATCH_ANY)
            val response = try {
                client.put(targetUrl, body, contentType = ICAL_CONTENT_TYPE, ifNoneMatchAny = true)
            } catch (e: CalDavException) {
                backoff(op, p, syncIssue(SyncPhase.PUSH, e), todo.summary)
                return
            }
            when {
                response.code in 200..299 && response.code != HTTP_ACCEPTED -> {
                    val confirmed = resolveConfirmedEtagAndFp(response, targetUrl, todo.uid, body, zone, requireSameRepresentation = true)
                    if (confirmed.bodyDiverged) {
                        safety.settlePutAttempt(attemptNo, ResourcePutResult.CONFIRMED, confirmed.etag)
                        todos.settlePushConflict(todo.id, op.generation, targetHref, confirmed.etag, confirmed.verifiedBody, false, null, "移动目标写入后回读发现正文分歧，取消删源")
                        p.pushConflicts++
                        p.addIssue(SyncIssue(SyncPhase.PUSH, SyncIssueKind.CONFLICT), todo.summary)
                        return
                    }
                    val storedBody = confirmed.verifiedBody ?: body
                    if (!todos.confirmMoveTarget(todo.id, op.generation, targetHref, storedBody, confirmed.etag)) return
                    safety.settlePutAttempt(attemptNo, ResourcePutResult.CONFIRMED, confirmed.etag)
                    confirmedHref = targetHref
                    confirmedIcs = storedBody
                    confirmedEtag = confirmed.etag
                    confirmedFp = confirmed.contentFp
                    confirmedSource = confirmed.source
                }
                response.code == HTTP_ACCEPTED -> {
                    backoff(op, p, SyncIssue(SyncPhase.PUSH, SyncIssueKind.ACCEPTED_PENDING, httpStatus = HTTP_ACCEPTED), todo.summary)
                    return
                }
                response.code == HTTP_PRECONDITION_FAILED -> {
                    safety.settlePutAttempt(attemptNo, ResourcePutResult.REJECTED)
                    val get = getExact(targetUrl)
                    if (get.code in 200..299) {
                        todos.settlePushConflict(todo.id, op.generation, targetHref, EtagNormalizer.forStorage(get.header("ETag")), get.body, false, null, "移动目标已存在，无法确认归属")
                        p.pushConflicts++
                        p.addIssue(SyncIssue(SyncPhase.PUSH, SyncIssueKind.CONFLICT, httpStatus = HTTP_PRECONDITION_FAILED), todo.summary)
                        return
                    } else {
                        backoff(op, p, SyncIssue(SyncPhase.PUSH, SyncIssueKind.SERVER, httpStatus = get.code), todo.summary)
                        return
                    }
                }
                else -> {
                    if (response.code !in 500..599 && response.code != HTTP_REQUEST_TIMEOUT) safety.settlePutAttempt(attemptNo, ResourcePutResult.REJECTED)
                    if (response.code in 500..599 || response.code == HTTP_REQUEST_TIMEOUT || response.code == HTTP_TOO_MANY_REQUESTS) {
                        backoff(op, p, SyncIssue(SyncPhase.PUSH, SyncIssueKind.SERVER, httpStatus = response.code), todo.summary)
                    } else {
                        failPermanent(op, p, "HTTP ${response.code}", mapHttpFailure(response.code), response.code)
                    }
                    return
                }
            }
        }

        val sourceHref = op.oldRemoteHref
        if (!op.sourceDeleted && !sourceHref.isNullOrBlank()) {
            // P1-3：清理源副本前（尤其续跑态）必须先复核目标副本仍存在且未被他端替换
            val verifyTargetHref = confirmedHref
            val verifyTargetUrl = verifyTargetHref.let(::absolute)
            if (verifyTargetUrl == null) {
                backoff(op, p, SyncIssue(SyncPhase.PUSH, SyncIssueKind.UNCONFIRMED_RESIDUE), todo.summary)
                return
            }
            run {
                val targetCheck = try {
                    getExact(verifyTargetUrl)
                } catch (e: CalDavException) {
                    backoff(op, p, syncIssue(SyncPhase.PUSH, e), todo.summary)
                    return
                }
                val expectedTargetBody = confirmedIcs ?: todo.icalendarData
                if (targetCheck.code == HTTP_NOT_FOUND || targetCheck.code == HTTP_GONE) {
                    todos.settlePushConflict(todo.id, op.generation, verifyTargetHref, null, null, true, null, "移动目标已在远端删除，取消删源以保留源副本")
                    p.pushConflicts++
                    p.addIssue(SyncIssue(SyncPhase.PUSH, SyncIssueKind.CONFLICT, httpStatus = targetCheck.code), todo.summary)
                    return
                }
                if (targetCheck.code !in 200..299) {
                    backoff(op, p, SyncIssue(SyncPhase.PUSH, SyncIssueKind.UNCONFIRMED_RESIDUE, httpStatus = targetCheck.code), todo.summary)
                    return
                }
                val targetStillMatches = sameRepresentation(targetCheck.body, expectedTargetBody)
                if (!targetStillMatches) {
                    val remoteEtag = EtagNormalizer.forStorage(targetCheck.header("ETag"))
                    val remoteFp = if (EtagNormalizer.strongToken(remoteEtag) != null) editor.representationFingerprint(targetCheck.body) else null
                    todos.settlePushConflict(todo.id, op.generation, verifyTargetHref, remoteEtag, targetCheck.body, false, remoteFp, "移动目标已被他端修改，取消删源以保留源副本")
                    p.pushConflicts++
                    p.addIssue(SyncIssue(SyncPhase.PUSH, SyncIssueKind.CONFLICT), todo.summary)
                    return
                }
                val remoteEtag = EtagNormalizer.forStorage(targetCheck.header("ETag"))
                if (!todos.confirmMoveTarget(todo.id, op.generation, verifyTargetHref, targetCheck.body, remoteEtag)) return
                if (remoteEtag != null) {
                    confirmedEtag = remoteEtag
                    confirmedIcs = targetCheck.body
                    confirmedFp = if (EtagNormalizer.strongToken(remoteEtag) != null) editor.representationFingerprint(targetCheck.body) else null
                    confirmedSource = TagPairSource.GET
                }
            }

            val sourceUrl = absolute(sourceHref) ?: run {
                backoff(op, p, SyncIssue(SyncPhase.PUSH, SyncIssueKind.UNCONFIRMED_RESIDUE), todo.summary)
                return
            }
            val candidate = EtagNormalizer.strongToken(op.sourceDeleteEtag ?: op.oldEtag)
            val strongSourceEtag = if (candidate != null && hasVerifiedTagPair(todo, sourceHref, candidate, op.generation, allowCurrentBody = true, extraCandidateBody = confirmedIcs)) {
                candidate
            } else {
                val check = getExact(sourceUrl)
                when {
                    check.code == HTTP_NOT_FOUND || check.code == HTTP_GONE -> SOURCE_ALREADY_GONE
                    check.code in 200..299 -> {
                        val remoteStrong = EtagNormalizer.strongToken(check.header("ETag"))
                        val safe = safety.listRecreateBaselines(todo.id).any {
                            it.isConfirmed && it.href == sourceHref && sameRepresentation(it.body, check.body)
                        }
                        val fp = editor.representationFingerprint(check.body)
                        if (safe && remoteStrong != null && fp != null) {
                            safety.recordTagPair(todo.id, sourceHref, remoteStrong, fp, TagPairSource.GET, op.generation)
                            remoteStrong
                        } else null
                    }
                    else -> null
                }
            }
            if (strongSourceEtag == SOURCE_ALREADY_GONE) {
                outbox.markSourceDeleted(todo.id, op.generation)
            } else if (strongSourceEtag == null) {
                backoff(op, p, SyncIssue(SyncPhase.PUSH, SyncIssueKind.UNCONFIRMED_RESIDUE), todo.summary)
                return
            } else {
                if (!outbox.recordSourceDeleteRequest(todo.id, op.generation, strongSourceEtag)) return
                val del = try {
                    client.delete(sourceUrl, ifMatchEtag = strongSourceEtag)
                } catch (e: CalDavException) {
                    backoff(op, p, syncIssue(SyncPhase.PUSH, e), todo.summary)
                    return
                }
                when {
                    del.code == HTTP_ACCEPTED -> {
                        backoff(op, p, SyncIssue(SyncPhase.PUSH, SyncIssueKind.ACCEPTED_PENDING, httpStatus = HTTP_ACCEPTED), todo.summary)
                        return
                    }
                    del.code in 200..299 && del.code != 207 || del.code == HTTP_NOT_FOUND || del.code == HTTP_GONE -> {
                        outbox.markSourceDeleted(todo.id, op.generation)
                    }
                    else -> {
                        backoff(op, p, SyncIssue(SyncPhase.PUSH, SyncIssueKind.UNCONFIRMED_RESIDUE, httpStatus = del.code), todo.summary)
                        return
                    }
                }
            }
        }

        val finalHref = confirmedHref
        val finalFp = confirmedFp ?: if (EtagNormalizer.strongToken(confirmedEtag) != null && confirmedIcs != null) {
            editor.representationFingerprint(confirmedIcs)
        } else null
        val matchesConfirmedBody = confirmedIcs != null && VTodoSemantic.equal(todo.icalendarData, confirmedIcs, uid, zone, ignoreVolatile = false)
        val expectedVer = if (matchesConfirmedBody) todo.version else -1
        if (todos.settlePushSuccess(todo.id, op.generation, expectedVer, targetCal.id, finalHref, confirmedEtag, finalFp, confirmedSource, verifiedBody = confirmedIcs)) {
            p.pushed++
        }
    }

    private suspend fun pushDelete(op: TodoOutboxRecord, todo: TodoRecord, zone: ZoneId, p: MutableReport) {
        val targetHref = op.oldRemoteHref ?: todo.remoteHref
        if (targetHref.isNullOrBlank() || op.sourceDeleted) {
            if (todos.settlePushDeleteSuccess(todo.id, op.generation)) p.pushed++
            return
        }
        val sourceCal = calendars.get(op.oldCalendarId ?: todo.calendarId)
        if (sourceCal == null || !sourceCal.isTodoEditable) {
            failPermanent(op, p, "待删除待办所属清单不存在或不可写", SyncIssueKind.PERMISSION)
            return
        }
        val targetUrl = absolute(targetHref) ?: run {
            failPermanent(op, p, "无法拼接合法删除 URL", SyncIssueKind.INVALID_TARGET)
            return
        }
        val attempts = safety.listPutAttempts(todo.id, targetHref)
        val unresolved = attempts.filter { it.isUnknown }
        val latestAttempt = attempts.lastOrNull { it.isUnknown || it.generation == op.generation }
        val hasPaired = hasVerifiedTagPair(todo, targetHref, op.oldEtag ?: todo.etag, op.generation, allowCurrentBody = true)
        val decision = evaluateDeletePermission(
            etag = op.oldEtag ?: todo.etag,
            hasPairedStrongTag = hasPaired,
            latestAttemptResult = latestAttempt?.result,
            baselineKind = safety.listRecreateBaselines(todo.id).lastOrNull { it.href == targetHref }?.kind,
        )

        var strongEtag = EtagNormalizer.strongToken(op.oldEtag ?: todo.etag)
        if (unresolved.isNotEmpty()) {
            // An earlier generation may still land after a newer local delete. Only
            // its own complete representation can establish the result of that PUT.
            if (unresolved.size != 1) {
                backoff(op, p, SyncIssue(SyncPhase.PUSH, SyncIssueKind.UNCONFIRMED_RESIDUE), todo.summary)
                return
            }
            val verified = getExact(targetUrl)
            if (verified.code !in 200..299) {
                backoff(op, p, SyncIssue(SyncPhase.PUSH, SyncIssueKind.UNCONFIRMED_RESIDUE), todo.summary)
                return
            }
            val remoteEtag = EtagNormalizer.forStorage(verified.header("ETag"))
            val remoteStrong = EtagNormalizer.strongToken(remoteEtag)
            val remoteFp = editor.representationFingerprint(verified.body)
            if (!sameRepresentation(verified.body, unresolved.single().body) || remoteStrong == null || remoteFp == null) {
                todos.settlePushConflict(todo.id, op.generation, targetHref, remoteEtag, verified.body, false, if (remoteStrong != null) remoteFp else null, "未决写入的远端内容无法确认，取消删除")
                p.pushConflicts++
                p.addIssue(SyncIssue(SyncPhase.PUSH, SyncIssueKind.CONFLICT), todo.summary)
                return
            }
            safety.settlePutAttempt(unresolved.single().attemptNo, ResourcePutResult.CONFIRMED, remoteEtag)
            safety.recordTagPair(todo.id, targetHref, remoteStrong, remoteFp, TagPairSource.GET, op.generation)
            strongEtag = remoteStrong
        } else if (decision != ResourceEvidenceDecision.ALLOW || strongEtag == null) {
            if (decision == ResourceEvidenceDecision.DENY_DELETE) {
                backoff(op, p, SyncIssue(SyncPhase.PUSH, SyncIssueKind.UNCONFIRMED_RESIDUE), todo.summary)
                return
            }
            val verified = getExact(targetUrl)
            when {
                verified.code == HTTP_NOT_FOUND || verified.code == HTTP_GONE -> {
                    if (todos.settlePushDeleteSuccess(todo.id, op.generation)) p.pushed++
                    return
                }
                verified.code in 200..299 -> {
                    val remoteEtag = EtagNormalizer.forStorage(verified.header("ETag"))
                    val remoteStrong = EtagNormalizer.strongToken(remoteEtag)
                    val remoteFp = editor.representationFingerprint(verified.body)
                    val matchesKnown = safety.listRecreateBaselines(todo.id).any {
                        it.isConfirmed && it.href == targetHref && sameRepresentation(verified.body, it.body)
                    } || attempts.any { it.isConfirmed && sameRepresentation(verified.body, it.body) }
                    if (!matchesKnown || remoteStrong == null || remoteFp == null) {
                        todos.settlePushConflict(todo.id, op.generation, targetHref, remoteEtag, verified.body, false, if (remoteStrong != null) remoteFp else null, "删除前复核发现远端已变更")
                        p.pushConflicts++
                        p.addIssue(SyncIssue(SyncPhase.PUSH, SyncIssueKind.CONFLICT), todo.summary)
                        return
                    }
                    safety.recordTagPair(todo.id, targetHref, remoteStrong, remoteFp, TagPairSource.GET, op.generation)
                    strongEtag = remoteStrong
                }
                else -> {
                    backoff(op, p, SyncIssue(SyncPhase.PUSH, SyncIssueKind.SERVER, httpStatus = verified.code), todo.summary)
                    return
                }
            }
        }

        if (!outbox.recordSourceDeleteRequest(todo.id, op.generation, strongEtag)) return
        val del = try {
            client.delete(targetUrl, ifMatchEtag = strongEtag)
        } catch (e: CalDavException) {
            backoff(op, p, syncIssue(SyncPhase.PUSH, e), todo.summary)
            return
        }
        when {
            del.code == HTTP_ACCEPTED -> {
                backoff(op, p, SyncIssue(SyncPhase.PUSH, SyncIssueKind.ACCEPTED_PENDING, httpStatus = HTTP_ACCEPTED), todo.summary)
            }
            del.code in 200..299 && del.code != 207 || del.code == HTTP_NOT_FOUND || del.code == HTTP_GONE -> {
                outbox.markSourceDeleted(todo.id, op.generation)
                if (todos.settlePushDeleteSuccess(todo.id, op.generation)) p.pushed++
            }
            del.code == HTTP_PRECONDITION_FAILED -> {
                safety.invalidateTagPairsAt(todo.id, targetHref, op.oldEtag ?: todo.etag)
                val check = getExact(targetUrl)
                if (check.code == HTTP_NOT_FOUND || check.code == HTTP_GONE) {
                    outbox.markSourceDeleted(todo.id, op.generation)
                    if (todos.settlePushDeleteSuccess(todo.id, op.generation)) p.pushed++
                } else if (check.code in 200..299) {
                    val remoteEtag = EtagNormalizer.forStorage(check.header("ETag"))
                    val remoteStrong = EtagNormalizer.strongToken(remoteEtag)
                    val remoteFp = editor.representationFingerprint(check.body)
                    todos.settlePushConflict(todo.id, op.generation, targetHref, remoteEtag, check.body, false, if (remoteStrong != null) remoteFp else null, "HTTP 412：远端待办已更新，取消删除")
                    p.pushConflicts++
                    p.addIssue(SyncIssue(SyncPhase.PUSH, SyncIssueKind.CONFLICT, httpStatus = HTTP_PRECONDITION_FAILED), todo.summary)
                } else {
                    backoff(op, p, SyncIssue(SyncPhase.PUSH, SyncIssueKind.SERVER, httpStatus = check.code), todo.summary)
                }
            }
            else -> backoff(op, p, SyncIssue(SyncPhase.PUSH, SyncIssueKind.SERVER, httpStatus = del.code), todo.summary)
        }
    }

    // ---------------------------------------------------------------- Helpers

    private data class ConfirmedPut(
        val etag: String?,
        val contentFp: String?,
        val source: TagPairSource,
        val verifiedBody: String? = null,
        val bodyDiverged: Boolean = false,
    )

    private suspend fun resolveConfirmedEtagAndFp(
        putResponse: DavResponse,
        targetUrl: String,
        uid: String?,
        localBody: String,
        zone: ZoneId,
        requireSameRepresentation: Boolean = false,
    ): ConfirmedPut {
        val directRaw = putResponse.header("ETag")
        val directStrong = EtagNormalizer.strongToken(directRaw)
        if (directStrong != null) {
            return ConfirmedPut(directStrong, editor.representationFingerprint(localBody), TagPairSource.PUT, localBody)
        }
        val get = try {
            getExact(targetUrl)
        } catch (_: CalDavException) {
            return ConfirmedPut(EtagNormalizer.forStorage(directRaw), null, TagPairSource.PUT, null)
        }
        if (get.code in 200..299) {
            val remoteRaw = get.header("ETag")
            val remoteStrong = EtagNormalizer.strongToken(remoteRaw)
            val matches = if (requireSameRepresentation) {
                sameRepresentation(get.body, localBody)
            } else {
                uid != null && VTodoSemantic.equal(get.body, localBody, uid, zone, ignoreVolatile = true)
            }
            if (matches) {
                return ConfirmedPut(
                    etag = remoteStrong ?: EtagNormalizer.forStorage(remoteRaw),
                    contentFp = if (remoteStrong != null) editor.representationFingerprint(get.body) else null,
                    source = TagPairSource.GET,
                    verifiedBody = get.body,
                    bodyDiverged = false,
                )
            }
            return ConfirmedPut(EtagNormalizer.forStorage(remoteRaw), null, TagPairSource.GET, get.body, bodyDiverged = true)
        }
        return ConfirmedPut(EtagNormalizer.forStorage(directRaw), null, TagPairSource.PUT, null)
    }

    /**
     * 与 [ContactSyncEngine] 一致：用户在冲突中心选择「保留本地，覆盖服务器」时登记的 `USER_OVERRIDE` 配对，
     * 只授权以用户看过的那个远端强 ETag 作 `If-Match` 覆盖；远端此后再变则 412 重新落冲突。
     */
    private fun hasUserApprovedOverride(todo: TodoRecord, href: String, maxGeneration: Long): Boolean {
        val strong = EtagNormalizer.strongToken(todo.etag) ?: return false
        return safety.listTagPairs(todo.id, href).any {
            it.etag == strong && it.source == TagPairSource.USER_OVERRIDE && it.generation <= maxGeneration
        }
    }

    private fun hasVerifiedTagPair(
        todo: TodoRecord,
        href: String,
        etag: String?,
        maxGeneration: Long,
        allowCurrentBody: Boolean,
        extraCandidateBody: String? = null,
    ): Boolean {
        val strong = EtagNormalizer.strongToken(etag) ?: return false
        val candidates = buildList {
            for (baseline in safety.listRecreateBaselines(todo.id)) {
                if (baseline.isConfirmed && baseline.href == href) {
                    editor.representationFingerprint(baseline.body)?.let(::add)
                }
            }
            if (allowCurrentBody) editor.representationFingerprint(todo.icalendarData)?.let(::add)
            if (extraCandidateBody != null) editor.representationFingerprint(extraCandidateBody)?.let(::add)
        }.distinct()
        return candidates.any { fp ->
            safety.isPairedStrongTag(todo.id, href, strong, expectedContentFp = fp, maxGeneration = maxGeneration)
        }
    }

    private fun matchesConfirmedBaseline(todoId: String, href: String, uid: String, remoteBody: String, zone: ZoneId): Boolean =
        safety.listRecreateBaselines(todoId).any {
            it.isConfirmed && it.href == href && VTodoSemantic.equal(remoteBody, it.body, uid, zone, ignoreVolatile = true)
        }

    private fun resolveTargetHref(cal: Calendar, requestedHref: String?, uid: String?): String? {
        if (!requestedHref.isNullOrBlank()) return HrefNormalizer.canonicalize(requestedHref, client.serverUrl)
        val safeUid = uid?.takeIf { it.isNotBlank() } ?: ids()
        return HrefNormalizer.canonicalizeSegmentPath(client.serverUrl, cal.remoteUrl, "$safeUid.ics")
    }

    private fun absolute(path: String): String? = HrefNormalizer.toUrl(client.serverUrl, path)

    private fun backoff(op: TodoOutboxRecord, p: MutableReport, issue: SyncIssue, label: String) {
        outbox.recordBackoff(op.todoId, op.generation, clock() + nextBackoffMs(op.attemptCount), issue.message)
        p.pushRetrying++
        p.addIssue(issue, label)
    }

    private fun failPermanent(op: TodoOutboxRecord, p: MutableReport, reason: String, kind: SyncIssueKind, httpStatus: Int? = null) {
        todos.settlePushError(op.todoId, op.generation, reason)
        p.pushErrors++
        p.addIssue(SyncIssue(SyncPhase.PUSH, kind, httpStatus = httpStatus), reason)
    }

    private fun mapHttpFailure(code: Int): SyncIssueKind = when {
        code == HTTP_UNAUTHORIZED || code == HTTP_PROXY_AUTH_REQUIRED -> SyncIssueKind.AUTH
        code == HTTP_FORBIDDEN -> SyncIssueKind.PERMISSION
        code == HTTP_PRECONDITION_FAILED -> SyncIssueKind.CONFLICT
        code in 500..599 || code == HTTP_REQUEST_TIMEOUT || code == HTTP_TOO_MANY_REQUESTS -> SyncIssueKind.SERVER
        else -> SyncIssueKind.PROTOCOL
    }

    private fun nextBackoffMs(attemptCount: Int): Long =
        (BASE_BACKOFF_MS shl attemptCount.coerceIn(0, 6)).coerceAtMost(MAX_BACKOFF_MS)

    private class MutableReport {
        var recurrenceConverged = 0
        var recurrenceConflicts = 0
        var pushed = 0
        var pushRetrying = 0
        var pushConflicts = 0
        var pushErrors = 0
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

        fun toReport() = TodoSyncReport(
            recurrenceConverged = recurrenceConverged,
            recurrenceConflicts = recurrenceConflicts,
            pushed = pushed,
            pushRetrying = pushRetrying,
            pushConflicts = pushConflicts,
            pushErrors = pushErrors,
            pulledInserted = pulledInserted,
            pulledUpdated = pulledUpdated,
            pulledDeleted = pulledDeleted,
            pulledQuarantined = pulledQuarantined,
            pulledConflicts = pulledConflicts,
            errors = errors.toList(),
            issues = issues.toList(),
        )
    }

    companion object {
        private const val ICAL_CONTENT_TYPE = "text/calendar; charset=utf-8"
        private const val BASE_BACKOFF_MS = 15_000L
        private const val MAX_BACKOFF_MS = 30 * 60_000L
        private const val SOURCE_ALREADY_GONE = "__SOURCE_GONE__"

        private const val HTTP_ACCEPTED = 202
        private const val HTTP_UNAUTHORIZED = 401
        private const val HTTP_FORBIDDEN = 403
        private const val HTTP_NOT_FOUND = 404
        private const val HTTP_PROXY_AUTH_REQUIRED = 407
        private const val HTTP_REQUEST_TIMEOUT = 408
        private const val HTTP_GONE = 410
        private const val HTTP_PRECONDITION_FAILED = 412
        private const val HTTP_TOO_MANY_REQUESTS = 429
    }
}
