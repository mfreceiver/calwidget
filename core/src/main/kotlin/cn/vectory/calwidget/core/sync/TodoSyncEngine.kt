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

        // 1. 先收敛活跃重复待办两步日志（互斥保护：相关主任务与归档由 advancer 接管）
        val protectedMasterIds = mutableSetOf<String>()
        val protectedArchiveIds = mutableSetOf<String>()
        for (op in recurrenceOps.listActive()) {
            if (op.originCalendarId in skipCalendarIds) continue
            val archiveCalendarId = op.archiveTodoId?.let { todos.get(it)?.calendarId }
            if (archiveCalendarId != null && archiveCalendarId in skipCalendarIds) continue
            protectedMasterIds += op.masterTodoId
            op.archiveTodoId?.let { protectedArchiveIds += it }
            when (advancer.reconcileRemoteOp(client, op, systemZone)) {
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

    /** 将混合或独立集合拉取到的单个 `VTODO` ICS 落库（异常资源只读隔离）。 */
    fun applyRemoteTodo(
        calendar: Calendar,
        canonicalHref: String,
        rawEtag: String?,
        rawIcs: String,
        systemZone: ZoneId = ZoneId.systemDefault(),
    ): RemoteTodoOutcome {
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
        val existing = todos.getByHref(calendarId, canonicalHref) ?: return RemoteTodoOutcome.UNCHANGED
        val after = todos.markDeletedRemote(calendarId, canonicalHref)
        return when {
            after == null -> RemoteTodoOutcome.DELETED
            after.syncStatus == ResourceSyncStatus.CONFLICT && existing.syncStatus != ResourceSyncStatus.CONFLICT -> RemoteTodoOutcome.CONFLICT
            else -> RemoteTodoOutcome.UNCHANGED
        }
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
        for (local in todos.listByCalendar(calendarId, includeDeleted = false)) {
            val rawHref = local.remoteHref ?: continue
            val canon = canonicalize(rawHref) ?: rawHref
            val key = compareKey(canon) ?: canon
            if (if (key in shared) canon in seen else key in seenKeys) continue
            val outcome = applyRemoteDelete(calendarId, rawHref)
            if (outcome == RemoteTodoOutcome.DELETED || outcome == RemoteTodoOutcome.CONFLICT) affected++
        }
        return affected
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

        val pendingUnknown = safety.listPutAttempts(todo.id, targetHref).lastOrNull { it.isUnknown }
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
                if (response.code == HTTP_REQUEST_TIMEOUT || response.code == HTTP_TOO_MANY_REQUESTS) {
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
        val get = client.get(targetUrl)
        return when {
            get.code in 200..299 -> {
                val remoteBody = get.body
                val remoteEtag = EtagNormalizer.forStorage(get.header("ETag"))
                val remoteStrong = EtagNormalizer.strongToken(remoteEtag)
                val remoteFp = editor.representationFingerprint(remoteBody)
                val uid = todo.uid.orEmpty()
                if (VTodoSemantic.equal(remoteBody, attempt.body, uid, zone, ignoreVolatile = true)) {
                    safety.settlePutAttempt(attempt.attemptNo, ResourcePutResult.CONFIRMED, remoteEtag)
                    val sameAsCurrent = VTodoSemantic.equal(remoteBody, todo.icalendarData, uid, zone, ignoreVolatile = true)
                    val expectedVer = if (sameAsCurrent) todo.version else attempt.entityVersion
                    todos.settlePushSuccess(todo.id, op.generation, expectedVer, calId, targetHref, remoteEtag, if (remoteStrong != null) remoteFp else null, TagPairSource.GET)
                    p.pushed++
                } else {
                    safety.settlePutAttempt(attempt.attemptNo, ResourcePutResult.REJECTED)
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

        val latestAttempt = safety.listPutAttempts(todo.id, targetHref).lastOrNull()
        val hasPaired = hasVerifiedTagPair(todo, targetHref, todo.etag, op.generation, allowCurrentBody = false) ||
            hasUserApprovedOverride(todo, targetHref, op.generation)
        var verifiedEtag = EtagNormalizer.strongToken(todo.etag)
        val decision = evaluateOverwritePermission(
            etag = todo.etag,
            hasPairedStrongTag = hasPaired,
            latestAttemptResult = latestAttempt?.result,
            baselineKind = safety.listRecreateBaselines(todo.id).lastOrNull { it.href == targetHref }?.kind,
        )
        if (decision == ResourceEvidenceDecision.CLAIM_ONLY_IF_MATCH && latestAttempt?.isUnknown == true) {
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
                if (response.code == HTTP_REQUEST_TIMEOUT || response.code == HTTP_TOO_MANY_REQUESTS) {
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
        val get = client.get(targetUrl)
        val uid = todo.uid.orEmpty()
        return when {
            get.code in 200..299 -> {
                val remoteBody = get.body
                val remoteEtag = EtagNormalizer.forStorage(get.header("ETag"))
                val remoteStrong = EtagNormalizer.strongToken(remoteEtag)
                val remoteFp = editor.representationFingerprint(remoteBody)
                when {
                    VTodoSemantic.equal(remoteBody, attempt.body, uid, zone, ignoreVolatile = true) -> {
                        safety.settlePutAttempt(attempt.attemptNo, ResourcePutResult.CONFIRMED, remoteEtag)
                        if (VTodoSemantic.equal(remoteBody, todo.icalendarData, uid, zone, ignoreVolatile = true)) {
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
                        safety.settlePutAttempt(attempt.attemptNo, ResourcePutResult.REJECTED)
                        todos.settlePushConflict(todo.id, op.generation, targetHref, remoteEtag, remoteBody, false, if (remoteStrong != null) remoteFp else null, "更新结果未知，复核发现远端已变更")
                        p.pushConflicts++
                        p.addIssue(SyncIssue(SyncPhase.PUSH, SyncIssueKind.CONFLICT), todo.summary)
                        ""
                    }
                }
            }
            get.code == HTTP_NOT_FOUND || get.code == HTTP_GONE -> {
                safety.settlePutAttempt(attempt.attemptNo, ResourcePutResult.REJECTED)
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
        val get = client.get(targetUrl)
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
        val get = client.get(targetUrl)
        val uid = todo.uid.orEmpty()
        when {
            get.code in 200..299 -> {
                val remoteBody = get.body
                val remoteEtag = EtagNormalizer.forStorage(get.header("ETag"))
                val remoteStrong = EtagNormalizer.strongToken(remoteEtag)
                val remoteFp = editor.representationFingerprint(remoteBody)
                if (VTodoSemantic.equal(remoteBody, localBody, uid, zone, ignoreVolatile = true)) {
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
            val attemptNo = safety.recordPutAttempt(todo.id, op.generation, ResourceOpKind.MOVE, targetCal.id, targetHref, body, todo.version, PutAttemptCond.IF_NONE_MATCH_ANY)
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
                        todos.settlePushConflict(todo.id, op.generation, targetHref, confirmed.etag, confirmed.verifiedBody, false, null, "移动目标写入后回读发现正文分歧，取消删源")
                        p.pushConflicts++
                        p.addIssue(SyncIssue(SyncPhase.PUSH, SyncIssueKind.CONFLICT), todo.summary)
                        return
                    }
                    val storedBody = confirmed.verifiedBody ?: body
                    safety.settlePutAttempt(attemptNo, ResourcePutResult.CONFIRMED, confirmed.etag)
                    outbox.markConfirmedTarget(todo.id, op.generation, targetHref, storedBody, confirmed.etag)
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
                    val get = client.get(targetUrl)
                    if (get.code in 200..299 && VTodoSemantic.equal(get.body, body, uid, zone, ignoreVolatile = true)) {
                        val etag = EtagNormalizer.forStorage(get.header("ETag"))
                        val remoteFp = if (EtagNormalizer.strongToken(etag) != null) editor.representationFingerprint(get.body) else null
                        // P1-3：保留补读获得的远端正文及其指纹，绝不把远端标签与本地提交正文错配
                        outbox.markConfirmedTarget(todo.id, op.generation, targetHref, get.body, etag)
                        confirmedHref = targetHref
                        confirmedIcs = get.body
                        confirmedEtag = etag
                        confirmedFp = remoteFp
                        confirmedSource = TagPairSource.GET
                    } else if (get.code in 200..299) {
                        todos.settlePushConflict(todo.id, op.generation, targetHref, EtagNormalizer.forStorage(get.header("ETag")), get.body, false, null, "移动目标已存在不同版本")
                        p.pushConflicts++
                        p.addIssue(SyncIssue(SyncPhase.PUSH, SyncIssueKind.CONFLICT, httpStatus = HTTP_PRECONDITION_FAILED), todo.summary)
                        return
                    } else {
                        backoff(op, p, SyncIssue(SyncPhase.PUSH, SyncIssueKind.SERVER, httpStatus = get.code), todo.summary)
                        return
                    }
                }
                else -> {
                    if (response.code !in 500..599) safety.settlePutAttempt(attemptNo, ResourcePutResult.REJECTED)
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
            if (op.isMoveCleanupOnly && verifyTargetUrl != null) {
                val targetCheck = try {
                    client.get(verifyTargetUrl)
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
                val targetStillMatches = VTodoSemantic.equal(targetCheck.body, expectedTargetBody, uid, zone, ignoreVolatile = true)
                if (!targetStillMatches) {
                    val remoteEtag = EtagNormalizer.forStorage(targetCheck.header("ETag"))
                    val remoteFp = if (EtagNormalizer.strongToken(remoteEtag) != null) editor.representationFingerprint(targetCheck.body) else null
                    todos.settlePushConflict(todo.id, op.generation, verifyTargetHref, remoteEtag, targetCheck.body, false, remoteFp, "移动目标已被他端修改，取消删源以保留源副本")
                    p.pushConflicts++
                    p.addIssue(SyncIssue(SyncPhase.PUSH, SyncIssueKind.CONFLICT), todo.summary)
                    return
                }
                val remoteEtag = EtagNormalizer.forStorage(targetCheck.header("ETag"))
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
                val check = client.get(sourceUrl)
                when {
                    check.code == HTTP_NOT_FOUND || check.code == HTTP_GONE -> SOURCE_ALREADY_GONE
                    check.code in 200..299 -> {
                        val remoteStrong = EtagNormalizer.strongToken(check.header("ETag"))
                        val safe = matchesConfirmedBaseline(todo.id, sourceHref, uid, check.body, zone) ||
                            VTodoSemantic.equal(check.body, confirmedIcs ?: todo.icalendarData, uid, zone, ignoreVolatile = true)
                        if (safe) remoteStrong else null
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
                    del.code in 200..299 || del.code == HTTP_NOT_FOUND || del.code == HTTP_GONE -> {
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
        if (todos.settlePushSuccess(todo.id, op.generation, expectedVer, targetCal.id, finalHref, confirmedEtag, finalFp, confirmedSource)) {
            p.pushed++
        }
    }

    private suspend fun pushDelete(op: TodoOutboxRecord, todo: TodoRecord, zone: ZoneId, p: MutableReport) {
        val targetHref = op.oldRemoteHref ?: todo.remoteHref
        if (targetHref.isNullOrBlank() || op.sourceDeleted) {
            if (todos.settlePushDeleteSuccess(todo.id, op.generation)) p.pushed++
            return
        }
        val targetUrl = absolute(targetHref) ?: run {
            failPermanent(op, p, "无法拼接合法删除 URL", SyncIssueKind.INVALID_TARGET)
            return
        }
        val uid = todo.uid.orEmpty()
        val latestAttempt = safety.listPutAttempts(todo.id, targetHref).lastOrNull()
        val hasPaired = hasVerifiedTagPair(todo, targetHref, op.oldEtag ?: todo.etag, op.generation, allowCurrentBody = true)
        val decision = evaluateDeletePermission(
            etag = op.oldEtag ?: todo.etag,
            hasPairedStrongTag = hasPaired,
            latestAttemptResult = latestAttempt?.result,
            baselineKind = safety.listRecreateBaselines(todo.id).lastOrNull { it.href == targetHref }?.kind,
        )

        var strongEtag = EtagNormalizer.strongToken(op.oldEtag ?: todo.etag)
        if (decision != ResourceEvidenceDecision.ALLOW || strongEtag == null) {
            if (decision == ResourceEvidenceDecision.DENY_DELETE) {
                backoff(op, p, SyncIssue(SyncPhase.PUSH, SyncIssueKind.UNCONFIRMED_RESIDUE), todo.summary)
                return
            }
            val verified = client.get(targetUrl)
            when {
                verified.code == HTTP_NOT_FOUND || verified.code == HTTP_GONE -> {
                    if (todos.settlePushDeleteSuccess(todo.id, op.generation)) p.pushed++
                    return
                }
                verified.code in 200..299 -> {
                    val remoteEtag = EtagNormalizer.forStorage(verified.header("ETag"))
                    val remoteStrong = EtagNormalizer.strongToken(remoteEtag)
                    val remoteFp = editor.representationFingerprint(verified.body)
                    val matchesKnown = VTodoSemantic.equal(verified.body, todo.icalendarData, uid, zone, ignoreVolatile = true) ||
                        matchesConfirmedBaseline(todo.id, targetHref, uid, verified.body, zone)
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
            del.code in 200..299 || del.code == HTTP_NOT_FOUND || del.code == HTTP_GONE -> {
                outbox.markSourceDeleted(todo.id, op.generation)
                if (todos.settlePushDeleteSuccess(todo.id, op.generation)) p.pushed++
            }
            del.code == HTTP_PRECONDITION_FAILED -> {
                safety.invalidateTagPairsAt(todo.id, targetHref, op.oldEtag ?: todo.etag)
                val check = client.get(targetUrl)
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
    ): ConfirmedPut {
        val directRaw = putResponse.header("ETag")
        val directStrong = EtagNormalizer.strongToken(directRaw)
        if (directStrong != null) {
            return ConfirmedPut(directStrong, editor.representationFingerprint(localBody), TagPairSource.PUT, localBody)
        }
        val get = try {
            client.get(targetUrl)
        } catch (_: CalDavException) {
            return ConfirmedPut(EtagNormalizer.forStorage(directRaw), null, TagPairSource.PUT, null)
        }
        if (get.code in 200..299) {
            val remoteRaw = get.header("ETag")
            val remoteStrong = EtagNormalizer.strongToken(remoteRaw)
            val matches = uid != null && VTodoSemantic.equal(get.body, localBody, uid, zone, ignoreVolatile = true)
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
