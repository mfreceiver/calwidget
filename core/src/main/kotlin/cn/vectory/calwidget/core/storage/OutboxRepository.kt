package cn.vectory.calwidget.core.storage

import cn.vectory.calwidget.core.model.Event
import cn.vectory.calwidget.core.model.OutboxEntry
import cn.vectory.calwidget.core.model.OutboxOpKind
import cn.vectory.calwidget.core.model.SyncStatus
import cn.vectory.calwidget.core.sync.SeriesRemovalBlock
import java.time.ZoneId
import java.util.PriorityQueue

/** 一次新的本地操作意图（尚未与 outbox 既有条目合并）。 */
sealed interface NewOp {
    /** 尚未上传的新事件（或冲突后以新资源重新创建）：PUT 到 [calendarId]/[href]，`If-None-Match: *`。 */
    data class Create(val calendarId: String, val href: String) : NewOp

    /**
     * 修改已存在的远端事件：PUT 到 [targetCalendarId]；[href] 为 null 表示「沿用事件行当前的 remote_href」。
     * [targetCalendarId] 与事件当前日历不同 ⇒ 跨日历移动。
     */
    data class Update(val targetCalendarId: String, val href: String? = null) : NewOp

    /** 删除远端事件：以 [remoteHref]/[etag]（null 时取事件行当前值）执行 DELETE。 */
    data class Delete(val remoteHref: String? = null, val etag: String? = null) : NewOp
}

/**
 * `sync_outbox` 仓储。合并语义（[merge]）逐行实现 docs/DESIGN.md §4.2 的状态机；[event] 必须传入「本次操作发生之前」的事件行，
 * 因为 MOVE 的 old_* 与 DELETE 的 old_* 都取自该状态。
 */
class OutboxRepository(
    private val db: SqlDatabase,
    private val clock: () -> Long = System::currentTimeMillis,
) {

    private val removalGuards = SeriesRemovalGuards()

    /** 到期待推送条目。写入优先；同级按原入队时间。 */
    fun listDue(nowMs: Long): List<OutboxEntry> = db.transaction { tx ->
        tx.query("$SELECT_OUTBOX WHERE next_attempt_at_ms IS NULL OR next_attempt_at_ms <= ? ORDER BY op_kind = 'DELETE', created_at_ms, id", nowMs) { it.toOutboxEntry() }
    }

    internal fun pushOrder(entries: List<OutboxEntry>): List<OutboxEntry> = db.transaction { tx ->
        if (entries.isEmpty()) return@transaction entries
        val weights = entries.associate { entry ->
            entry.eventId to when {
                entry.opKind != OutboxOpKind.DELETE -> 0
                tx.selectEventById(entry.eventId)?.let(removalGuards::isMasterResource) == true -> 1
                else -> 2
            }
        }
        val priority = compareBy<OutboxEntry>({ weights.getValue(it.eventId) }, { it.createdAtMs }, { it.id })
        val byEvent = entries.associateBy { it.eventId }
        val dependents = mutableMapOf<String, MutableList<OutboxEntry>>()
        val remaining = mutableMapOf<String, Int>()
        val edges = tx.query("SELECT DISTINCT event_id, master_event_id FROM series_removal_guards") {
            it.string(0) to it.string(1)
        }
        for ((eventId, masterId) in edges) {
            val entry = byEvent[eventId] ?: continue
            if (masterId == eventId || masterId !in byEvent) continue
            dependents.getOrPut(masterId) { mutableListOf() } += entry
            remaining[eventId] = (remaining[eventId] ?: 0) + 1
        }
        val ready = PriorityQueue(priority)
        ready.addAll(entries.filter { it.eventId !in remaining })
        val ordered = mutableListOf<OutboxEntry>()
        while (ready.isNotEmpty()) {
            val entry = ready.remove()
            ordered += entry
            for (dependent in dependents[entry.eventId].orEmpty()) {
                val count = remaining.getValue(dependent.eventId) - 1
                remaining[dependent.eventId] = count
                if (count == 0) ready += dependent
            }
        }
        // 循环依赖仍交给发送前的重验记录阻塞原因。
        ordered + entries.filter { (remaining[it.eventId] ?: 0) > 0 }.sortedWith(priority)
    }

    internal fun pushReadiness(entry: OutboxEntry, event: Event, zone: ZoneId): PushReadiness = db.transaction { tx ->
        if (tx.selectOutbox(entry.eventId) != entry || tx.selectEventById(entry.eventId) != event) {
            return@transaction PushReadiness.Stale
        }
        removalGuards.readiness(tx, entry, event, zone)
    }

    internal fun recordBlocked(entry: OutboxEntry, reason: String) {
        db.transaction { tx ->
            if (tx.selectOutbox(entry.eventId) == entry) {
                tx.exec("UPDATE sync_outbox SET last_error = ? WHERE event_id = ?", reason, entry.eventId)
            }
        }
    }

    /**
     * 保存本次实际发出的 PUT（供响应丢失、进程重启及并发删除时按原文/路径对账）。提交记录永远是「最近一次实际发出 / 获确认的正文」；
     * 被它替换掉的上一份提交（上一轮 PUT 响应丢失 / 503 之后本地又有编辑，或改往了别的路径）同样是本行已知写过的正文，
     * 转存为重建基线 [recordRecreateBaseline]：下轮若因它仍在服务器上而 412，对账才能认出「远端就是本行某一次的提交」并继续推送，而不是落 ERROR。
     *
     * 被服务器明确拒绝过的提交（[rejected]，412 / 404 / 永久 4xx）不是证据：它既不转存为基线，也不再约束这次重发——
     * 返回的 [PutSubmission.freshAttempt] 为 true，表示这是新的一次尝试，被拒时须再调 [rejectPutSubmission]。
     * 结果不明（5xx / 超时）的旧提交仍是证据；同一 href + 正文的再次发送沿用同一条记录，不算新的一次尝试。
     */
    internal fun beginPut(entry: OutboxEntry, event: Event, href: String): PutSubmission? = db.transaction { tx ->
        if (tx.selectOutbox(entry.eventId) != entry || tx.selectEventById(entry.eventId) != event) return@transaction null
        val previous = tx.selectPutSubmissionRecord(event.id)
        val superseding = previous != null && (previous.href != href || previous.ics != event.icalendarData)
        if (previous != null && !previous.rejected && superseding) tx.recordRecreateBaseline(event.id, previous.href, previous.ics)
        val freshAttempt = previous == null || previous.rejected || superseding
        tx.exec(
            """INSERT INTO sync_put_submissions (event_id, href, icalendar_data, event_version, rejected) VALUES (?, ?, ?, ?, 0)
               ON CONFLICT(event_id) DO UPDATE SET
                   href = excluded.href, icalendar_data = excluded.icalendar_data, event_version = excluded.event_version,
                   rejected = 0""",
            event.id, href, event.icalendarData, event.updatedAtMs,
        )
        tx.selectPutSubmissionRecord(event.id)?.also { it.freshAttempt = freshAttempt }
    }

    /** 本行仍是证据的提交（未被明确拒绝）。 */
    internal fun putSubmission(eventId: String): PutSubmission? = db.transaction { it.selectPutSubmission(eventId) }

    /** 任意状态的提交记录（含已被拒绝的）：只用于识别「步骤 1 失败残留」，不是对账证据。 */
    internal fun putSubmissionRecord(eventId: String): PutSubmission? = db.transaction { it.selectPutSubmissionRecord(eventId) }

    /**
     * 本次新发出的提交被服务器明确拒绝（PUT 返回 412 / 404 / 永久 4xx）：标记为非证据。
     * 只标记 [PutSubmission.freshAttempt] 的提交——沿用旧记录的再次发送被拒，说明旧提交（可能是响应丢失的那一次）仍然有效，保留为证据。
     */
    internal fun rejectPutSubmission(eventId: String, submitted: PutSubmission) {
        if (!submitted.freshAttempt) return
        db.transaction { tx ->
            tx.exec(
                "UPDATE sync_put_submissions SET rejected = 1 WHERE event_id = ? AND href = ? AND icalendar_data = ? AND event_version = ?",
                eventId, submitted.href, submitted.ics, submitted.eventVersion,
            )
        }
    }

    /**
     * 同 UID 的兄弟行（主事件与同事务共迁的分离 `RECURRENCE-ID` 例外）在目标日历的写入是否尚未获确认。
     * - 本行是 `MOVE`：兄弟有未确认 `MOVE`（`target_href` 非空且源日历相同）或步骤 1 `ERROR`（`calendarId == targetCalendarId` 且 `remote_href != sub.href`）；
     * - 本行是 `DELETE`（如系列还原生成在中间日历的副本墓碑）：同 UID 兄弟仍有待确认迁移离开该日历（`oldCalendarId == targetCalendarId` 或源 `remote_href` 归属于该源日历且目标写入未确认 / 步骤 1 `ERROR`）。
     *
     * 为 true 时本行的源清理或副本墓碑删除必须暂缓，避免远端系列撕裂在两个日历。事务只读。
     */
    internal fun siblingTargetPutPending(eventId: String): Boolean = db.transaction { tx ->
        val me = tx.selectEventById(eventId) ?: return@transaction false
        val mine = tx.selectOutbox(eventId) ?: return@transaction false
        val expectedSourceCal = when (mine.opKind) {
            OutboxOpKind.MOVE -> mine.oldCalendarId
            OutboxOpKind.DELETE -> mine.targetCalendarId
            else -> return@transaction false
        }
        val expectedSource = expectedSourceCal?.let(tx::selectCalendarById)
        tx.selectEvents("uid = ? AND id != ? AND deleted_at_ms IS NULL", arrayOf(me.uid, me.id)).any { sib ->
            val queued = tx.selectOutbox(sib.id)
            val movePending = queued?.opKind == OutboxOpKind.MOVE && queued.targetHref != null && queued.oldCalendarId == expectedSourceCal
            val failedStep1 = sib.syncStatus == SyncStatus.ERROR &&
                when (mine.opKind) {
                    OutboxOpKind.DELETE -> sib.calendarId != expectedSourceCal &&
                        expectedSource != null && sib.remoteHref != null && calendarOwnsHref(expectedSource.remoteUrl, sib.remoteHref)
                    OutboxOpKind.MOVE -> sib.calendarId == mine.targetCalendarId
                    OutboxOpKind.CREATE, OutboxOpKind.UPDATE -> false
                } &&
                tx.selectPutSubmissionRecord(sib.id)?.let { sub -> sib.remoteHref != null && sib.remoteHref != sub.href } == true
            movePending || failedStep1
        }
    }

    /**
     * 步骤 1 失败（412 / 永久 4xx）落为 ERROR 的跨日历 MOVE 残留行：outbox 已移除，`remote_href` 仍指向源日历的旧资源，
     * 而 `sync_put_submissions` 记录着从未获确认的目标写入。源资源仍由本引擎负责（重试后继续 MOVE），拉取时不能当作新事件拉回。
     */
    internal fun failedMoveResidues(): List<Event> = db.transaction { tx ->
        tx.selectEvents(
            """sync_status = 'ERROR' AND remote_href IS NOT NULL AND EXISTS (
                SELECT 1 FROM sync_put_submissions s WHERE s.event_id = events.id AND s.href != events.remote_href
            )""",
        )
    }

    fun listAll(): List<OutboxEntry> = db.transaction { tx ->
        tx.query("$SELECT_OUTBOX ORDER BY created_at_ms, id") { it.toOutboxEntry() }
    }

    fun get(eventId: String): OutboxEntry? = db.transaction { tx -> tx.selectOutbox(eventId) }

    fun delete(eventId: String) {
        db.transaction { tx -> tx.exec("DELETE FROM sync_outbox WHERE event_id = ?", eventId) }
    }

    /** 推送失败：记录原因、次数与下次尝试时间；传入 [expectedTargetCalendarId] 时在同一事务条件内校验当前目标仍未改派。 */
    fun recordFailure(
        eventId: String,
        errorMessage: String,
        attemptCount: Int,
        nextAttemptAtMs: Long,
        expectedTargetCalendarId: String? = null,
    ): Boolean = db.transaction { tx ->
        tx.exec(
            """UPDATE sync_outbox SET last_error = ?, attempt_count = ?, next_attempt_at_ms = ?
               WHERE event_id = ? AND (? IS NULL OR target_calendar_id = ?)""",
            errorMessage, attemptCount, nextAttemptAtMs, eventId, expectedTargetCalendarId, expectedTargetCalendarId,
        )
        tx.changes() > 0
    }

    /**
     * 入队并合并（docs/DESIGN.md §4.2）。返回 null 表示 CREATE 与 DELETE 抵消：事件行与 outbox 一起物理删除。
     * 调用方需在写完事件行之后调用，以便合并结果（如退化回 UPDATE 时恢复 remote_href）能回写到事件行。
     */
    fun enqueue(existing: OutboxEntry?, event: Event, newOp: NewOp) {
        val merged = merge(existing, event, newOp)
        if (merged == null) {
            db.transaction { tx ->
                tx.exec("DELETE FROM sync_outbox WHERE event_id = ?", event.id)
                tx.exec("DELETE FROM events WHERE id = ?", event.id)
            }
            return
        }
        replace(merged)
    }

    /** 以合并结果覆盖该事件的 outbox 行（event_id 唯一；保留最初 created_at_ms 以稳定推送顺序）。 */
    fun replace(entry: OutboxEntry) {
        db.transaction { tx -> tx.writeOutbox(entry) }
    }

    /**
     * 纯合并函数（docs/DESIGN.md §4.2 表逐行实现）。
     *
     * | 既有 | 新操作 | 结果 |
     * |---|---|---|
     * | — | CREATE | CREATE(target=new) |
     * | — | UPDATE | 同日历 → UPDATE(target_href=事件 remote_href)；跨日历 → MOVE(old_*=事件当前日历/href/etag) |
     * | — | DELETE | DELETE(old_*=事件当前 href/etag) |
     * | CREATE | UPDATE | 保持 CREATE，更新 target_calendar_id/target_href，重置退避 |
     * | CREATE | DELETE | 抵消 → null（调用方物理删除事件行） |
     * | UPDATE | UPDATE | 保持 UPDATE，更新 target_*，重置退避 |
     * | UPDATE | DELETE | DELETE(old_*=事件当前 href/etag) |
     * | MOVE | UPDATE | 换回 old_calendar_id → 退化 UPDATE(target_href=old_remote_href, old_* 清空)；否则保持 MOVE 并更新 target_*、保留原始 old_*；清理态再换日历 → 抛出 |
     * | MOVE | DELETE | DELETE(old_*=MOVE 的 old_remote_href/old_etag) |
     * | UPDATE/MOVE | CREATE | 不一致（事件从未上传却又在队列中）→ 抛出 |
     * | DELETE | CREATE/UPDATE | 不一致 → 抛出；DELETE+DELETE 幂等 |
     */
    fun merge(existing: OutboxEntry?, event: Event, newOp: NewOp, nowMs: Long = clock()): OutboxEntry? {
        return when (newOp) {
            is NewOp.Create -> when (existing?.opKind) {
                null -> build(event.id, OutboxOpKind.CREATE, newOp.calendarId, newOp.href, null, null, null, nowMs)
                OutboxOpKind.CREATE -> existing.copy(
                    targetCalendarId = newOp.calendarId,
                    targetHref = newOp.href,
                    attemptCount = 0,
                    lastError = null,
                    nextAttemptAtMs = nowMs,
                )
                OutboxOpKind.UPDATE, OutboxOpKind.MOVE, OutboxOpKind.DELETE ->
                    throw IllegalStateException("outbox 状态不一致：事件 ${event.id} 已有 ${existing.opKind}，不能再 CREATE")
            }

            is NewOp.Update -> when (existing?.opKind) {
                null -> {
                    val href = newOp.href ?: event.remoteHref
                    if (newOp.targetCalendarId == event.calendarId) {
                        build(event.id, OutboxOpKind.UPDATE, event.calendarId, href, null, null, null, nowMs)
                    } else {
                        // 远端对象仍在事件当前日历；本地可能处于 MOVE 中间态，优先取队列里的原始 old_*
                        val oldCal = event.calendarId
                        val oldHref = event.remoteHref
                        val oldEtag = event.etag
                        build(event.id, OutboxOpKind.MOVE, newOp.targetCalendarId, href, oldCal, oldHref, oldEtag, nowMs)
                    }
                }
                OutboxOpKind.CREATE -> existing.copy(
                    targetCalendarId = newOp.targetCalendarId,
                    targetHref = newOp.href ?: existing.targetHref,
                    attemptCount = 0,
                    lastError = null,
                    nextAttemptAtMs = nowMs,
                )
                OutboxOpKind.UPDATE -> {
                    if (newOp.targetCalendarId == existing.targetCalendarId) {
                        existing.copy(targetHref = newOp.href ?: existing.targetHref, attemptCount = 0, lastError = null, nextAttemptAtMs = nowMs)
                    } else {
                        build(
                            event.id, OutboxOpKind.MOVE, newOp.targetCalendarId, newOp.href ?: existing.targetHref,
                            oldCalendarId = existing.targetCalendarId,
                            oldRemoteHref = event.remoteHref ?: existing.targetHref,
                            oldEtag = event.etag,
                            nowMs = nowMs,
                        )
                    }
                }
                OutboxOpKind.MOVE -> {
                    // 清理态（步骤 1 已完成）不能再 PUT 目标：保持 target_href = NULL，编辑内容待步骤 2 完成后由 acknowledgePushed 塑形为 UPDATE。
                    // 此时换日历也不会对新目标 PUT、只会删旧资源，目标内容会遗留在中间日历 ⇒ 必须先同步完成清理（与 EventRepository 换日历前置校验同文案）
                    if (existing.isMoveCleanupOnly && newOp.targetCalendarId != existing.targetCalendarId) {
                        throw IllegalStateException(SOURCE_CLEANUP_PENDING)
                    }
                    val href = if (existing.isMoveCleanupOnly) null else newOp.href ?: existing.targetHref ?: event.remoteHref
                    if (newOp.targetCalendarId == existing.oldCalendarId) {
                        // 换回原日历：远端对象从未被移动过（或已被本引擎删掉，见 acknowledgeMoveStep1 后的 remote_href），退化为 UPDATE
                        build(event.id, OutboxOpKind.UPDATE, newOp.targetCalendarId, existing.oldRemoteHref ?: event.remoteHref ?: href, null, null, null, nowMs)
                    } else {
                        existing.copy(targetCalendarId = newOp.targetCalendarId, targetHref = href, attemptCount = 0, lastError = null, nextAttemptAtMs = nowMs)
                    }
                }
                OutboxOpKind.DELETE -> throw IllegalStateException("outbox 状态不一致：事件 ${event.id} 已删除，不能再修改")
            }

            is NewOp.Delete -> when (existing?.opKind) {
                null -> build(event.id, OutboxOpKind.DELETE, event.calendarId, null, null, newOp.remoteHref ?: event.remoteHref, newOp.etag ?: event.etag, nowMs)
                OutboxOpKind.CREATE -> null
                OutboxOpKind.UPDATE -> build(
                    event.id, OutboxOpKind.DELETE, existing.targetCalendarId, null, null,
                    oldRemoteHref = newOp.remoteHref ?: event.remoteHref ?: existing.targetHref,
                    oldEtag = newOp.etag ?: event.etag,
                    nowMs = nowMs,
                )
                OutboxOpKind.MOVE -> build(
                    event.id, OutboxOpKind.DELETE, existing.oldCalendarId ?: event.calendarId, null, null,
                    oldRemoteHref = existing.oldRemoteHref ?: newOp.remoteHref ?: event.remoteHref,
                    oldEtag = existing.oldEtag ?: newOp.etag ?: event.etag,
                    nowMs = nowMs,
                )
                OutboxOpKind.DELETE -> existing
            }
        }
    }

    private fun build(
        eventId: String,
        opKind: OutboxOpKind,
        targetCalendarId: String,
        targetHref: String?,
        oldCalendarId: String?,
        oldRemoteHref: String?,
        oldEtag: String?,
        nowMs: Long,
    ): OutboxEntry = OutboxEntry(
        id = 0L,
        eventId = eventId,
        opKind = opKind,
        targetCalendarId = targetCalendarId,
        targetHref = targetHref,
        oldCalendarId = oldCalendarId,
        oldRemoteHref = oldRemoteHref,
        oldEtag = oldEtag,
        attemptCount = 0,
        lastError = null,
        nextAttemptAtMs = nowMs,
        createdAtMs = nowMs,
    )

    companion object {
        /** 清理态 MOVE（目标已写入、源资源待删）期间拒绝再换日历的统一文案。 */
        internal const val SOURCE_CLEANUP_PENDING = "原日历旧资源尚未清理完成，请先同步后再更换日历"
    }
}

internal fun SqlTx.selectOutbox(eventId: String): OutboxEntry? =
    query("$SELECT_OUTBOX WHERE event_id = ? LIMIT 1", eventId) { it.toOutboxEntry() }.firstOrNull()

/** 事件行是否需要 outbox 条目（CLEAN/CONFLICT 由显式冲突处理管理，不在此判断内）。 */
internal fun SyncStatus.wantsOutbox(): Boolean = this == SyncStatus.NEW_LOCAL || this == SyncStatus.MODIFIED_LOCAL || this == SyncStatus.DELETED_LOCAL

/** 以 [entry] 覆盖该事件的 outbox 行（event_id 唯一；ON CONFLICT 时保留最初 created_at_ms 以稳定推送顺序）。 */
internal fun SqlTx.writeOutbox(entry: OutboxEntry) {
    exec(
        """INSERT INTO sync_outbox
           (event_id, op_kind, target_calendar_id, target_href, old_calendar_id, old_remote_href, old_etag,
            attempt_count, last_error, next_attempt_at_ms, created_at_ms)
           VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
           ON CONFLICT(event_id) DO UPDATE SET
               op_kind = excluded.op_kind,
               target_calendar_id = excluded.target_calendar_id,
               target_href = excluded.target_href,
               old_calendar_id = excluded.old_calendar_id,
               old_remote_href = excluded.old_remote_href,
               old_etag = excluded.old_etag,
               attempt_count = excluded.attempt_count,
               last_error = excluded.last_error,
               next_attempt_at_ms = excluded.next_attempt_at_ms""",
        entry.eventId, entry.opKind.storageKey, entry.targetCalendarId, entry.targetHref, entry.oldCalendarId,
        entry.oldRemoteHref, entry.oldEtag, entry.attemptCount, entry.lastError, entry.nextAttemptAtMs, entry.createdAtMs,
    )
}


internal sealed interface PushReadiness {
    data object Stale : PushReadiness
    data class Blocked(val detail: SeriesRemovalBlock) : PushReadiness
    data class Ready(val remoteMasters: List<RemoteMasterCheck>) : PushReadiness
}

/**
 * 本行的一次 PUT 提交。[freshAttempt]：由 [OutboxRepository.beginPut] 返回时表示这是新的一次尝试（首次发出、
 * 被拒后的重发、或改往别的 href / 正文），被服务器明确拒绝时须调 [OutboxRepository.rejectPutSubmission]；
 * 从库里读出的记录一律为 false。[rejected]：仅 [selectPutSubmissionRecord] 会读到，表示这次提交已被明确拒绝、不是证据。
 */
internal data class PutSubmission(
    val href: String,
    val ics: String,
    val eventVersion: Long,
    val rejected: Boolean = false,
) {
    /**
     * 不参与相等比较：它描述的是「这一次返回」而不是这条记录——同一份记录，[OutboxRepository.beginPut] 返回的那一份为 true，
     * 从库里读出的一律为 false。
     */
    var freshAttempt: Boolean = false
}

/** 仍是证据的提交记录（未被明确拒绝）：认领、对账、删除授权都只认它。 */
internal fun SqlTx.selectPutSubmission(eventId: String): PutSubmission? =
    query("SELECT href, icalendar_data, event_version FROM sync_put_submissions WHERE event_id = ? AND rejected = 0", eventId) {
        PutSubmission(it.string(0), it.string(1), it.long(2))
    }.singleOrNull()

/** 任意状态的提交记录（含已被拒绝的）：只用于识别「步骤 1 失败残留」，不是对账证据。 */
internal fun SqlTx.selectPutSubmissionRecord(eventId: String): PutSubmission? =
    query("SELECT href, icalendar_data, event_version, rejected FROM sync_put_submissions WHERE event_id = ?", eventId) {
        PutSubmission(it.string(0), it.string(1), it.long(2), rejected = it.long(3) != 0L)
    }.singleOrNull()

/** [href] 是否位于集合 [collectionUrl] 之下（仅去协议与主机后按大小写敏感路径匹配，区分 `/user/Work/` 与 `/user/work/`，兼容绝对 URL 与 origin-relative 路径）。 */
internal fun calendarOwnsHref(collectionUrl: String, href: String): Boolean {
    fun pathOf(value: String): String {
        val path = if ("://" in value) value.substringAfter("://").substringAfter('/', "") else value
        return path.trim('/')
    }
    val folder = pathOf(collectionUrl)
    return folder.isNotEmpty() && pathOf(href).startsWith("$folder/")
}

internal fun SqlTx.clearPutSubmission(eventId: String) {
    exec("DELETE FROM sync_put_submissions WHERE event_id = ?", eventId)
}

/**
 * 救回重建 / 迁回前转存本行现存的提交记录：提交是本行确实在它那个 href 上实际发出过的正文，清除前转存为重建基线
 * [recordRecreateBaseline]，下轮若它仍在服务器上而 412，对账才能认出「远端就是本行某一次的提交」并继续推送。
 * 只转存确实发出过的提交，绝不把当前本地正文登记到重建路径上（本地正文可能从未上传过，对那条路径上的资源没有授权）。
 */
internal fun SqlTx.rolloverSubmissionToBaseline(eventId: String) {
    selectPutSubmission(eventId)?.let { recordRecreateBaseline(eventId, it.href, it.ics) }
    clearPutSubmission(eventId)
}

/**
 * 基线：本行在某个路径上已知写过 / 同步过的远端正文及其 href——救回重建 / 从备份迁回时所依据的已知远端正文、
 * 被更新一轮提交替换掉的既往提交（响应丢失 / 503 的 PUT 其实已在服务器上）、刚获确认的那次提交，以及本地改动之前已同步的正文（编辑基线）。
 * 同一行可有多份（按 href + 正文去重）。它是对账证据，不是授权本身：
 * 备用路径 / 迁入路径上的 412 只在远端整份资源等于本行在这个路径上的基线或仍有效的提交时才自动采纳并继续推送；
 * 绝不凭 UID 身份或「正文恰好相同」就 `If-Match` 覆盖远端的新内容（见 `DefaultSyncEngine.ownVersionAt`）。
 * 基线只在产生它的那条路径上有效，服务器已分别报告的等价拼写之间互不通用。
 */
internal data class RecreateBaseline(val href: String, val ics: String)

internal fun SqlTx.recordRecreateBaseline(eventId: String, href: String?, ics: String) {
    if (href.isNullOrBlank()) return
    exec(
        "INSERT OR IGNORE INTO sync_recreate_baselines (event_id, href, icalendar_data) VALUES (?, ?, ?)",
        eventId, href, ics,
    )
}

internal fun SqlTx.selectRecreateBaselines(eventId: String): List<RecreateBaseline> =
    query("SELECT href, icalendar_data FROM sync_recreate_baselines WHERE event_id = ? ORDER BY rowid", eventId) {
        RecreateBaseline(it.string(0), it.string(1))
    }.toList()

internal fun SqlTx.clearRecreateBaseline(eventId: String) {
    exec("DELETE FROM sync_recreate_baselines WHERE event_id = ?", eventId)
}
