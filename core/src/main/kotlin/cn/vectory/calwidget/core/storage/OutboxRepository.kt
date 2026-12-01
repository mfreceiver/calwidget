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

    /** 保存可能已提交的 PUT，供响应丢失、进程重启及并发删除时按原文/路径对账。 */
    internal fun beginPut(entry: OutboxEntry, event: Event, href: String): PutSubmission? = db.transaction { tx ->
        if (tx.selectOutbox(entry.eventId) != entry || tx.selectEventById(entry.eventId) != event) return@transaction null
        tx.exec(
            "INSERT OR IGNORE INTO sync_put_submissions (event_id, href, icalendar_data, event_version) VALUES (?, ?, ?, ?)",
            event.id, href, event.icalendarData, event.updatedAtMs,
        )
        tx.selectPutSubmission(event.id)
    }

    internal fun putSubmission(eventId: String): PutSubmission? = db.transaction { it.selectPutSubmission(eventId) }

    fun listAll(): List<OutboxEntry> = db.transaction { tx ->
        tx.query("$SELECT_OUTBOX ORDER BY created_at_ms, id") { it.toOutboxEntry() }
    }

    fun get(eventId: String): OutboxEntry? = db.transaction { tx -> tx.selectOutbox(eventId) }

    fun delete(eventId: String) {
        db.transaction { tx -> tx.exec("DELETE FROM sync_outbox WHERE event_id = ?", eventId) }
    }

    /** 推送失败：记录原因、次数与下次尝试时间。 */
    fun recordFailure(eventId: String, errorMessage: String, attemptCount: Int, nextAttemptAtMs: Long) {
        db.transaction { tx ->
            tx.exec(
                "UPDATE sync_outbox SET last_error = ?, attempt_count = ?, next_attempt_at_ms = ? WHERE event_id = ?",
                errorMessage, attemptCount, nextAttemptAtMs, eventId,
            )
        }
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
     * | MOVE | UPDATE | 换回 old_calendar_id → 退化 UPDATE(target_href=old_remote_href, old_* 清空)；否则保持 MOVE 并更新 target_*、保留原始 old_* |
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
                    // 清理态（步骤 1 已完成）不能再 PUT 目标：保持 target_href = NULL，编辑内容待步骤 2 完成后由 acknowledgePushed 塑形为 UPDATE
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

internal data class PutSubmission(val href: String, val ics: String, val eventVersion: Long)

internal fun SqlTx.selectPutSubmission(eventId: String): PutSubmission? =
    query("SELECT href, icalendar_data, event_version FROM sync_put_submissions WHERE event_id = ?", eventId) {
        PutSubmission(it.string(0), it.string(1), it.long(2))
    }.singleOrNull()

internal fun SqlTx.clearPutSubmission(eventId: String) {
    exec("DELETE FROM sync_put_submissions WHERE event_id = ?", eventId)
}
