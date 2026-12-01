package cn.vectory.calwidget.core.storage

import cn.vectory.calwidget.core.ical.EventIndex
import cn.vectory.calwidget.core.ical.IcsEditor
import cn.vectory.calwidget.core.model.Calendar
import cn.vectory.calwidget.core.model.Event
import cn.vectory.calwidget.core.model.EventDraft
import cn.vectory.calwidget.core.model.OutboxEntry
import cn.vectory.calwidget.core.model.OutboxOpKind
import cn.vectory.calwidget.core.model.SyncStatus
import java.time.Instant
import java.time.ZoneId
import java.util.UUID

/**
 * `events` 表仓储：本地写入（同事务内经 [IcsEditor] 重写 icalendar_data 并派生索引列 + outbox 合并）与同步引擎所需的远端侧写入
 * （docs/DESIGN.md §1 规则 6、§4.2、§6.2 阶段 B/C）。所有公开方法均为单个事务；不包含任何网络操作。
 *
 * 事件行的 `calendar_id` 在跨日历移动时立即切换为目标日历（UI 立刻看到新位置），`remote_href/etag` 始终表示服务器上真实存在的对象。
 */
class EventRepository(
    private val db: SqlDatabase,
    private val icsEditor: IcsEditor,
    systemZone: ZoneId? = null,
    private val clock: () -> Long = System::currentTimeMillis,
    private val ids: () -> String = { UUID.randomUUID().toString() },
    outbox: OutboxRepository = OutboxRepository(db, clock),
    private val zoneProvider: () -> ZoneId = { systemZone ?: ZoneId.systemDefault() },
) {
    private val outbox: OutboxRepository = outbox

    // ---------------------------------------------------------------------------------------------
    // 读取
    // ---------------------------------------------------------------------------------------------

    fun get(eventId: String): Event? = db.transaction { tx -> tx.selectEventById(eventId) }

    fun getByHref(calendarId: String, href: String): Event? =
        db.transaction { tx -> tx.selectEvent("calendar_id = ? AND remote_href = ?", calendarId, href) }

    fun listDirty(): List<Event> = db.transaction { tx -> tx.selectEvents("sync_status != 'CLEAN'", orderBy = "updated_at_ms") }

    /** 指定同步状态的全部事件（UI 用：冲突列表、待上传计数等）。 */
    fun listByStatus(status: SyncStatus): List<Event> = db.transaction { tx ->
        tx.selectEvents("sync_status = ?", arrayOf(status.storageKey), orderBy = "updated_at_ms")
    }

    /** 处于 CONFLICT 状态的事件（冲突面板 / 顶栏红点）。 */
    fun listConflicts(): List<Event> = listByStatus(SyncStatus.CONFLICT)

    fun listByCalendar(calendarId: String, includeDeleted: Boolean = false): List<Event> = db.transaction { tx ->
        tx.selectEvents(if (includeDeleted) "calendar_id = ?" else "calendar_id = ? AND sync_status != 'DELETED_LOCAL'", arrayOf(calendarId))
    }

    /**
     * 与 `[windowStartMs, windowEndMs)` 可能相交的事件（走 `idx_events_range`）：
     * 非重复事件 `start < windowEnd AND end >= windowStart`；重复主事件只要 `start < windowEnd`（实例可能延伸进窗口，由调用方展开）。
     * 不含 DELETED_LOCAL 行。全天事件的毫秒按落库时的时区 的本地 00:00 换算。
     */
    fun listInRange(
        windowStartMs: Long,
        windowEndMs: Long,
        calendarIds: Collection<String>? = null,
        /** 粗筛额外放宽的毫秒数：调用方按当前时区精确投影时，索引时区可能已过期。 */
        padMs: Long = 0L,
    ): List<Event> = db.transaction { tx ->
        val lo = windowStartMs - padMs
        val hi = windowEndMs + padMs
        val where = StringBuilder("sync_status != 'DELETED_LOCAL' AND ((start_epoch_ms < ? AND end_epoch_ms >= ?) " +
            "OR (rrule IS NOT NULL AND recurrence_id IS NULL AND start_epoch_ms < ?))")
        val args = mutableListOf<Any?>(hi, lo, hi)
        if (!calendarIds.isNullOrEmpty()) {
            val ids = calendarIds.toList()
            where.append(" AND calendar_id IN (").append(ids.joinToString(",") { "?" }).append(")")
            args.addAll(ids)
        }
        tx.selectEvents(where.toString(), args.toTypedArray())
    }

    fun listRecurringMasters(): List<Event> = db.transaction { tx ->
        tx.selectEvents("rrule IS NOT NULL AND recurrence_id IS NULL AND sync_status != 'DELETED_LOCAL'")
    }

    // ---------------------------------------------------------------------------------------------
    // 本地写入
    // ---------------------------------------------------------------------------------------------

    /** 本地新建：`uid = ids() + "@calwidget"`，NEW_LOCAL + outbox CREATE（target_href = `<calPath><uid>.ics`）。 */
    fun create(calendarId: String, draft: EventDraft): Event = db.transaction { tx ->
        val systemZone = zoneProvider()
        val calendar = tx.selectCalendarById(calendarId) ?: throw IllegalArgumentException("日历不存在")
        if (calendar.isReadonly) throw IllegalStateException("日历为只读")
        val now = clock()
        val id = ids()
        val uid = ids() + UID_SUFFIX
        val ics = icsEditor.create(draft, uid, Instant.ofEpochMilli(now), systemZone)
        val row = eventOf(id, calendarId, uid, ics, icsEditor.index(ics, uid, systemZone), SyncStatus.NEW_LOCAL, now)
        tx.insertEvent(row)
        tx.applyOutbox(tx.selectOutbox(id), row, NewOp.Create(calendarId, calendarPath(calendar) + uid + ".ics"), now)
        tx.selectEventById(id) ?: row
    }

    /**
     * 本地修改。状态迁移：NEW_LOCAL 不变（outbox CREATE 不变）；CLEAN→MODIFIED_LOCAL；MODIFIED_LOCAL/ERROR→MODIFIED_LOCAL 并重置退避；
     * CONFLICT→保持 CONFLICT（更新本地 ical，保留 conflict_* 供对比，不动 outbox）；DELETED_LOCAL→抛出。
     */
    fun update(eventId: String, draft: EventDraft): Event = db.transaction { tx ->
        val systemZone = zoneProvider()
        val old = tx.selectEventById(eventId) ?: throw IllegalArgumentException("事件不存在")
        tx.requireEditableCalendar(old.calendarId)
        val now = clock()
        val newIcs = icsEditor.update(old.icalendarData, old.uid, draft, Instant.ofEpochMilli(now), systemZone)
        tx.applyLocalEdit(old, newIcs, now, systemZone, tx.editOp(old, old.calendarId)) ?: throw IllegalStateException("事件不存在")
    }

    /** 跨日历移动：以当前 ical 重建草稿（[draftOf]）后按 [update] 语义重写，outbox 按 §4.2 合并（UPDATE→MOVE 等）。 */
    fun move(eventId: String, targetCalendarId: String): Event = db.transaction { tx ->
        val systemZone = zoneProvider()
        val old = tx.selectEventById(eventId) ?: throw IllegalArgumentException("事件不存在")
        tx.requireEditableCalendar(old.calendarId)
        val target = tx.selectCalendarById(targetCalendarId) ?: throw IllegalArgumentException("日历不存在")
        if (target.isReadonly) throw IllegalStateException("日历为只读")
        val now = clock()
        val draft = draftOf(old, icsEditor, systemZone)
        val newIcs = icsEditor.update(old.icalendarData, old.uid, draft, Instant.ofEpochMilli(now), systemZone)
        tx.applyLocalEdit(old, newIcs, now, systemZone, tx.editOp(old, targetCalendarId), newCalendarId = targetCalendarId)
            ?: throw IllegalStateException("事件不存在")
    }

    /**
     * 本地删除。从未上传（`remote_href == null` 且非冲突态）⇒ 物理删除（级联删除 outbox）；
     * 否则 DELETED_LOCAL + outbox 合并：无→DELETE，UPDATE→DELETE（old_* = 事件当前 href/etag），MOVE→DELETE（old_* = MOVE 的 old_*），CREATE→行清除。
     * 重复主事件的删除即整组删除。
     */
    fun delete(eventId: String) {
        db.transaction { tx ->
            val old = tx.selectEventById(eventId) ?: throw IllegalArgumentException("事件不存在")
            if (old.syncStatus == SyncStatus.DELETED_LOCAL) return@transaction
            tx.requireEditableCalendar(old.calendarId)
            val existing = tx.selectOutbox(eventId)
            if (old.remoteHref == null && old.syncStatus != SyncStatus.CONFLICT) {
                tx.exec("DELETE FROM events WHERE id = ?", eventId)
                return@transaction
            }
            val now = clock()
            tx.exec(
                "UPDATE events SET sync_status = 'DELETED_LOCAL', deleted_at_ms = ?, last_error = NULL, updated_at_ms = ? WHERE id = ?",
                now, now, eventId,
            )
            val marked = tx.selectEventById(eventId) ?: return@transaction
            tx.applyOutbox(existing, marked, NewOp.Delete(marked.remoteHref, marked.etag), now)
        }
    }

    /**
     * 以远端版本覆盖本地（ERROR / CONFLICT 行）：CONFLICT 用 `conflict_remote_ics`；`conflict_remote_deleted = 1` ⇒ 物理删除（返回 null）；
     * 之后 CLEAN、清空 conflict_* 与 last_error、移除 outbox。
     */
    fun restoreRemoteVersion(eventId: String): Event? = db.transaction { tx ->
        val old = tx.selectEventById(eventId) ?: throw IllegalArgumentException("事件不存在")
        if (old.syncStatus != SyncStatus.CONFLICT && old.syncStatus != SyncStatus.ERROR) {
            throw IllegalStateException("事件不处于冲突或错误状态")
        }
        tx.restoreRemote(old, clock(), zoneProvider())
    }

    /** 冲突「保留本地」：etag 置为远端最新（若已知），MODIFIED_LOCAL + outbox UPDATE（下次 PUT 带 If-Match）；远端已删 ⇒ NEW_LOCAL + outbox CREATE。 */
    fun resolveConflictKeepLocal(eventId: String): Event = db.transaction { tx ->
        val old = tx.selectEventById(eventId) ?: throw IllegalArgumentException("事件不存在")
        if (old.syncStatus != SyncStatus.CONFLICT && old.syncStatus != SyncStatus.DELETED_LOCAL && old.syncStatus != SyncStatus.ERROR) {
            throw IllegalStateException("事件不处于冲突状态")
        }
        val now = clock()
        val queued = tx.selectOutbox(eventId)
        val failedDeletePath = queued?.takeIf { it.opKind == OutboxOpKind.DELETE }?.targetHref
        val conflictAtOldPath = failedDeletePath != null && failedDeletePath == queued.oldRemoteHref
        val remoteDeleted = old.syncStatus == SyncStatus.CONFLICT && old.conflictRemoteDeleted
        val targetStatus = when {
            remoteDeleted -> SyncStatus.NEW_LOCAL
            old.syncStatus == SyncStatus.ERROR && old.deletedAtMs != null -> SyncStatus.DELETED_LOCAL
            old.syncStatus == SyncStatus.ERROR && old.remoteHref == null -> SyncStatus.NEW_LOCAL
            else -> SyncStatus.MODIFIED_LOCAL
        }
        tx.exec(
            """UPDATE events SET
                   sync_status = ?,
                   etag = ?,
                   remote_href = ?,
                   conflict_remote_ics = NULL, conflict_remote_etag = NULL, conflict_remote_deleted = 0,
                   last_error = NULL, updated_at_ms = ?
               WHERE id = ?""",
            targetStatus.storageKey,
            when {
                remoteDeleted -> null
                conflictAtOldPath && old.remoteHref != failedDeletePath -> old.etag
                else -> old.conflictRemoteEtag ?: old.etag
            },
            when {
                remoteDeleted -> null
                conflictAtOldPath -> old.remoteHref
                else -> failedDeletePath ?: old.remoteHref
            },
            now, eventId,
        )
        val kept = tx.selectEventById(eventId) ?: throw IllegalStateException("事件不存在")
        if (failedDeletePath != null && kept.syncStatus == SyncStatus.DELETED_LOCAL) {
            tx.writeOutbox(queued.copy(
                targetHref = null,
                oldEtag = if (conflictAtOldPath) old.conflictRemoteEtag else queued.oldEtag,
                attemptCount = 0, lastError = null, nextAttemptAtMs = now,
            ))
            return@transaction kept
        }
        val newOp = if (kept.syncStatus == SyncStatus.DELETED_LOCAL) {
            NewOp.Delete(kept.remoteHref, kept.etag)
        } else {
            tx.editOp(kept, kept.calendarId)
        }
        // 远端已删 ⇒ 旧 outbox（UPDATE/MOVE）失效，以 CREATE 语义重新入队
        tx.applyOutbox(if (remoteDeleted) null else tx.selectOutbox(eventId), kept, newOp, now)
        tx.selectEventById(eventId) ?: kept
    }

    /** 冲突「使用远端」：同 [restoreRemoteVersion]，并移除 outbox。 */
    fun resolveConflictTakeRemote(eventId: String): Event? = db.transaction { tx ->
        val old = tx.selectEventById(eventId) ?: throw IllegalArgumentException("事件不存在")
        if (old.syncStatus != SyncStatus.CONFLICT) throw IllegalStateException("事件不处于冲突状态")
        tx.restoreRemote(old, clock(), zoneProvider())
    }

    /**
     * 冲突「另存为副本」：本地版本以新 id/新 uid 另存为新事件（NEW_LOCAL + outbox CREATE）；原事件回到远端版本（CLEAN；远端已删 ⇒ 物理删除）。
     * 返回新副本。
     */
    fun resolveConflictSaveAsCopy(eventId: String): Event = db.transaction { tx ->
        val systemZone = zoneProvider()
        val old = tx.selectEventById(eventId) ?: throw IllegalArgumentException("事件不存在")
        if (old.syncStatus != SyncStatus.CONFLICT) throw IllegalStateException("事件不处于冲突状态")
        val calendar = tx.selectCalendarById(old.calendarId) ?: throw IllegalArgumentException("日历不存在")
        val now = clock()
        val newId = ids()
        val newUid = ids() + UID_SUFFIX
        val newIcs = icsEditor.create(draftOf(old, icsEditor, systemZone), newUid, Instant.ofEpochMilli(now), systemZone)
        val copy = eventOf(newId, old.calendarId, newUid, newIcs, icsEditor.index(newIcs, newUid, systemZone), SyncStatus.NEW_LOCAL, now)
        tx.insertEvent(copy)
        tx.applyOutbox(null, copy, NewOp.Create(old.calendarId, calendarPath(calendar) + newUid + ".ics"), now)
        tx.restoreRemote(old, now, systemZone)
        tx.selectEventById(newId) ?: copy
    }

    // ---------------------------------------------------------------------------------------------
    // 远端侧写入（同步引擎）
    // ---------------------------------------------------------------------------------------------

    /** [upsertFromRemote] 的结果。 */
    sealed interface RemoteUpsertResult {
        val event: Event

        /** 本地不存在同 (calendar, href)/(calendar, uid) 的行，新插入 CLEAN 行。 */
        data class Inserted(override val event: Event) : RemoteUpsertResult

        /** 本地行为 CLEAN（或 ERROR 且远端已变化）⇒ 直接覆盖并重建索引。 */
        data class UpdatedClean(override val event: Event) : RemoteUpsertResult

        /** 本地行有未推送修改且远端 etag 与本地已知一致 ⇒ 不动。 */
        data class SkippedDirty(override val event: Event) : RemoteUpsertResult

        /** 本地行有未推送修改且远端已变化 ⇒ 标记 CONFLICT，保存 conflict_remote_*，本地内容不动。 */
        data class MarkedConflict(override val event: Event) : RemoteUpsertResult

        /** etag 相同，无需改写。 */
        data class Unchanged(override val event: Event, val etagSame: Boolean = true) : RemoteUpsertResult
    }

    /**
     * 远端上行/下行的落库入口（含 RECURRENCE-ID 独立例外：按索引的 recurrence_id 空值匹配同类行）。
     * 查找顺序：同日历 href → 待推送 MOVE 的原路径 → 唯一未绑定且 UID/RID 一致的本地行。
     * 保护规则（§6.2 阶段 C）：CLEAN 覆盖；脏行 etag 变化→CONFLICT，相同→SkippedDirty；ERROR 远端变化→覆盖并清错；CONFLICT→刷新 conflict_remote_*。
     */
    fun upsertFromRemote(
        calendarId: String, uid: String, href: String, etag: String?, ics: String, systemZone: ZoneId = zoneProvider(),
    ): RemoteUpsertResult = db.transaction { tx ->
        val index = icsEditor.index(ics, uid, systemZone)
        val row = tx.selectEvent("calendar_id = ? AND remote_href = ?", calendarId, href)
            ?: tx.selectEvent(
                """remote_href = ? AND id IN (
                    SELECT event_id FROM sync_outbox WHERE op_kind = 'MOVE' AND old_calendar_id = ? AND old_remote_href = ?
                )""", href, calendarId, href,
            )
            ?: tx.selectEvents("calendar_id = ? AND uid = ? AND remote_href IS NULL", arrayOf(calendarId, uid))
                .singleOrNull { it.recurrenceId == index.recurrenceId }
        if (row == null) {
            val now = clock()
            val inserted = eventOf(ids(), calendarId, uid, ics, index, SyncStatus.CLEAN, now).copy(remoteHref = href, etag = etag)
            tx.insertEvent(inserted)
            return@transaction RemoteUpsertResult.Inserted(inserted)
        }
        val now = clock()
        when (row.syncStatus) {
            SyncStatus.CLEAN, SyncStatus.ERROR -> {
                // 出错的「本地删除」必须保留用户的删除意图，直到用户在冲突面板明确选择恢复；否则拉取会静默复活该事件
                if (row.syncStatus == SyncStatus.ERROR && row.deletedAtMs != null) return@transaction RemoteUpsertResult.SkippedDirty(row)
                if (etag != null && row.etag == etag && row.remoteHref == href) {
                    return@transaction RemoteUpsertResult.Unchanged(row, etagSame = true)
                }
                val updated = tx.overwriteFromRemote(row, calendarId, uid, href, etag, ics, index, now)
                RemoteUpsertResult.UpdatedClean(updated)
            }
            SyncStatus.CONFLICT -> {
                tx.exec(
                    "UPDATE events SET conflict_remote_ics = ?, conflict_remote_etag = ?, conflict_remote_deleted = 0 WHERE id = ?",
                    ics, etag, row.id,
                )
                RemoteUpsertResult.MarkedConflict(tx.selectEventById(row.id) ?: row)
            }
            SyncStatus.NEW_LOCAL, SyncStatus.MODIFIED_LOCAL, SyncStatus.DELETED_LOCAL -> {
                if (row.etag != null && row.etag == etag && row.remoteHref == href) {
                    return@transaction RemoteUpsertResult.SkippedDirty(row)
                }
                tx.exec(
                    """UPDATE events SET sync_status = 'CONFLICT', conflict_remote_ics = ?, conflict_remote_etag = ?,
                            conflict_remote_deleted = 0, remote_href = COALESCE(remote_href, ?), updated_at_ms = ?
                       WHERE id = ?""",
                    ics, etag, href, now, row.id,
                )
                RemoteUpsertResult.MarkedConflict(tx.selectEventById(row.id) ?: row)
            }
        }
    }

    /**
     * 远端已删除该资源：本地 CLEAN（或本地也在删除）⇒ 物理删除，返回 false；
     * 否则 CONFLICT + `conflict_remote_deleted = 1`（本地内容与 outbox 均保留，由引擎决定），返回 true。
     */
    fun markDeletedRemote(calendarId: String, href: String, uid: String? = null): Boolean = db.transaction { tx ->
        val row = tx.selectEvent("calendar_id = ? AND remote_href = ?", calendarId, href)
            ?: uid?.let { tx.selectEvent("calendar_id = ? AND uid = ? AND remote_href IS NULL", calendarId, it) }
            ?: return@transaction false
        if (row.syncStatus == SyncStatus.CLEAN || row.syncStatus == SyncStatus.DELETED_LOCAL) {
            tx.exec("DELETE FROM events WHERE id = ?", row.id)
            return@transaction false
        }
        val now = clock()
        tx.exec(
            "UPDATE events SET sync_status = 'CONFLICT', conflict_remote_deleted = 1, conflict_remote_ics = NULL, conflict_remote_etag = NULL, updated_at_ms = ? WHERE id = ?",
            now, row.id,
        )
        true
    }

    /**
     * PUT/DELETE 成功后的确认。仅当 `events.updated_at_ms == expectedUpdatedAtMs`（PUT 期间用户未再编辑）才置 CLEAN 并删除 outbox，返回 true；
     * 否则保持脏状态但更新 `remote_href/etag`，并按新远端位置重塑 outbox（CREATE→UPDATE/MOVE；DELETE→old_* 更新；清理态 MOVE→UPDATE），返回 false。
     * MOVE 请在步骤 1 后调用 [acknowledgeMoveStep1]，步骤 2 成功后再调用本方法。
     */
    fun acknowledgePushed(eventId: String, newEtag: String?, newHref: String?, expectedUpdatedAtMs: Long): Boolean = db.transaction { tx ->
        val event = tx.selectEventById(eventId) ?: return@transaction true
        val existing = tx.selectOutbox(eventId)
        val now = clock()
        tx.exec("UPDATE events SET remote_href = ?, etag = ? WHERE id = ?", newHref ?: event.remoteHref, newEtag ?: event.etag, eventId)
        if (event.updatedAtMs == expectedUpdatedAtMs) {
            if (event.deletedAtMs != null || existing?.opKind == OutboxOpKind.DELETE) {
                // 远端 DELETE 成功（含 404/410）：本地行与 outbox 一起物理删除
                tx.exec("DELETE FROM events WHERE id = ?", eventId)
                return@transaction true
            }
            tx.exec("UPDATE events SET sync_status = 'CLEAN', last_error = NULL WHERE id = ?", eventId)
            tx.clearSeriesRemovalGuards(eventId)
            tx.clearPutSubmission(eventId)
            if (existing != null) tx.exec("DELETE FROM sync_outbox WHERE event_id = ?", eventId)
            return@transaction true
        }
        var status = event.syncStatus
        if (status == SyncStatus.NEW_LOCAL) status = SyncStatus.MODIFIED_LOCAL
        if (status == SyncStatus.CONFLICT || status == SyncStatus.ERROR) return@transaction false
        tx.exec("UPDATE events SET sync_status = ? WHERE id = ?", status.storageKey, eventId)
        val updated = tx.selectEventById(eventId) ?: return@transaction false
        val reshaped: OutboxEntry? = when {
            existing == null -> outbox.merge(null, updated, tx.editOp(updated, updated.calendarId), now)
            existing.opKind == OutboxOpKind.CREATE || existing.opKind == OutboxOpKind.MOVE ->
                outbox.merge(null, updated, NewOp.Update(updated.calendarId, updated.remoteHref), now)
            existing.opKind == OutboxOpKind.DELETE ->
                existing.copy(
                    oldRemoteHref = existing.oldRemoteHref ?: updated.remoteHref,
                    oldEtag = if (existing.oldRemoteHref == null || existing.oldRemoteHref == updated.remoteHref) newEtag ?: existing.oldEtag else existing.oldEtag,
                    attemptCount = 0, lastError = null, nextAttemptAtMs = now,
                )
            else -> existing.copy(attemptCount = 0, lastError = null, nextAttemptAtMs = now)
        }
        if (reshaped != null) {
            tx.writeOutbox(reshaped)
            if (reshaped.opKind != OutboxOpKind.DELETE) tx.clearPutSubmission(eventId)
        }
        false
    }

    /**
     * MOVE 步骤 1（目标日历 PUT）成功：事件行的 `remote_href/etag` 切换到目标对象，outbox 降级为仅清理态 MOVE（`target_href = NULL`，只待 DELETE old_*）。
     */
    fun acknowledgeMoveStep1(
        eventId: String, newEtag: String?, newHref: String?, uploadedVersion: Long? = null,
    ): Event = db.transaction { tx ->
        val event = tx.selectEventById(eventId) ?: throw IllegalArgumentException("事件不存在")
        val existing = tx.selectOutbox(eventId) ?: throw IllegalStateException("MOVE 不在待推送队列中")
        if (existing.opKind != OutboxOpKind.MOVE) throw IllegalStateException("outbox 当前不是 MOVE")
        tx.exec("UPDATE events SET remote_href = ?, etag = ? WHERE id = ?", newHref ?: event.remoteHref, newEtag ?: event.etag, eventId)
        tx.writeOutbox(existing.copy(targetHref = null, attemptCount = 0, lastError = null, nextAttemptAtMs = clock()))
        if (uploadedVersion != null) {
            tx.exec("UPDATE sync_put_submissions SET event_version = ? WHERE event_id = ?", uploadedVersion, eventId)
        }
        tx.selectEventById(eventId) ?: event
    }

    /** 推送失败且不可自动恢复（4xx）：ERROR + last_error；可附带远端版本供「还原远端」。 */
    fun markError(eventId: String, message: String, remoteIcs: String? = null, remoteEtag: String? = null) {
        db.transaction { tx ->
            val event = tx.selectEventById(eventId) ?: throw IllegalArgumentException("事件不存在")
            if (event.syncStatus == SyncStatus.CLEAN) throw IllegalStateException("CLEAN 事件不能标记为错误")
            tx.exec(
                """UPDATE events SET sync_status = 'ERROR', last_error = ?, conflict_remote_ics = COALESCE(?, conflict_remote_ics),
                        conflict_remote_etag = COALESCE(?, conflict_remote_etag), updated_at_ms = ?
                   WHERE id = ?""",
                message, remoteIcs, remoteEtag, clock(), eventId,
            )
        }
    }

    internal fun markDeleteConflict(event: Event, path: String, remoteIcs: String, remoteEtag: String?, retainEntry: Boolean) {
        db.transaction { tx ->
            if (tx.selectEventById(event.id) != event) return@transaction
            markError(event.id, "远端已被修改，请选择强制删除或恢复", remoteIcs, remoteEtag)
            val queued = tx.selectOutbox(event.id) ?: return@transaction
            if (retainEntry) {
                // 两步 MOVE 的两个对象可独立冲突。记录发生冲突的路径供显式恢复。
                tx.writeOutbox(queued.copy(targetHref = path))
            } else {
                tx.exec("DELETE FROM sync_outbox WHERE event_id = ?", event.id)
            }
        }
    }

    /** 清除错误：回到 MODIFIED_LOCAL（`remote_href == null` 时 NEW_LOCAL；`deleted_at_ms` 非空时 DELETED_LOCAL），缺失的 outbox 重新入队。 */
    fun clearError(eventId: String): Event = db.transaction { tx ->
        val event = tx.selectEventById(eventId) ?: throw IllegalArgumentException("事件不存在")
        if (event.syncStatus != SyncStatus.ERROR) throw IllegalStateException("事件不处于错误状态")
        val now = clock()
        val status = when {
            event.deletedAtMs != null -> SyncStatus.DELETED_LOCAL
            event.remoteHref == null -> SyncStatus.NEW_LOCAL
            else -> SyncStatus.MODIFIED_LOCAL
        }
        tx.exec("UPDATE events SET sync_status = ?, last_error = NULL, updated_at_ms = ? WHERE id = ?", status.storageKey, now, eventId)
        val cleared = tx.selectEventById(eventId) ?: event
        if (tx.selectOutbox(eventId) == null) {
            val newOp = if (status == SyncStatus.DELETED_LOCAL) NewOp.Delete(cleared.remoteHref, cleared.etag) else tx.editOp(cleared, cleared.calendarId)
            tx.applyOutbox(null, cleared, newOp, now)
        }
        cleared
    }

    // ---------------------------------------------------------------------------------------------
    // 内部
    // ---------------------------------------------------------------------------------------------

    private fun SqlTx.requireEditableCalendar(calendarId: String) {
        val calendar = selectCalendarById(calendarId) ?: throw IllegalArgumentException("日历不存在")
        if (calendar.isReadonly) throw IllegalStateException("日历为只读")
    }

    /** 从未上传的事件（或远端已删后重建）→ CREATE；同日历 → UPDATE(remote_href)；跨日历 → UPDATE(target href)。 */
    private fun SqlTx.editOp(old: Event, targetCalendarId: String): NewOp {
        if (old.remoteHref == null || targetCalendarId != old.calendarId) {
            val calendar = selectCalendarById(targetCalendarId) ?: throw IllegalArgumentException("日历不存在")
            val href = calendarPath(calendar) + old.uid + ".ics"
            return if (old.remoteHref == null && targetCalendarId == old.calendarId) NewOp.Create(targetCalendarId, href) else NewOp.Update(targetCalendarId, href)
        }
        return NewOp.Update(targetCalendarId, old.remoteHref)
    }

    /** 本地编辑落库：重写 ical + 索引列、状态迁移、outbox 合并。返回更新后的行（可能因合并清行而为 null）。 */
    private fun SqlTx.applyLocalEdit(
        old: Event, newIcs: String, now: Long, systemZone: ZoneId, newOp: NewOp, newCalendarId: String = old.calendarId,
    ): Event? {
        if (old.syncStatus == SyncStatus.DELETED_LOCAL) throw IllegalStateException("事件已删除")
        val conflict = old.syncStatus == SyncStatus.CONFLICT
        val status = when {
            conflict -> SyncStatus.CONFLICT
            old.syncStatus == SyncStatus.NEW_LOCAL -> SyncStatus.NEW_LOCAL
            old.remoteHref == null && newOp is NewOp.Create -> SyncStatus.NEW_LOCAL
            else -> SyncStatus.MODIFIED_LOCAL
        }
        val errorClause = if (conflict) "" else ", last_error = NULL"
        applyIndex(old.id, newIcs, old.uid, now, systemZone, extraSet = ", calendar_id = ?, sync_status = ?$errorClause", extraArgs = arrayOf(newCalendarId, status.storageKey))
        if (!conflict) {
            applyOutbox(selectOutbox(old.id), old, newOp, now)
        }
        return selectEventById(old.id)
    }

    /** 合并 outbox 并回写副作用：退化回 UPDATE 时恢复 `remote_href/etag` 为 MOVE 的 old_*；CREATE+DELETE 抵消时事件行一并删除。 */
    private fun SqlTx.applyOutbox(existing: OutboxEntry?, old: Event, newOp: NewOp, now: Long) {
        val previousMove = existing?.takeIf { it.opKind == OutboxOpKind.MOVE }
        val merged = outbox.merge(existing, old, newOp, now)
        if (merged == null) {
            exec("DELETE FROM sync_outbox WHERE event_id = ?", old.id)
            exec("DELETE FROM events WHERE id = ?", old.id)
            return
        }
        if (previousMove != null && merged.opKind == OutboxOpKind.UPDATE) {
            exec("UPDATE events SET remote_href = ?, etag = ? WHERE id = ?", previousMove.oldRemoteHref, previousMove.oldEtag, old.id)
        }
        writeOutbox(merged)
    }

    private fun SqlTx.restoreRemote(old: Event, now: Long, systemZone: ZoneId): Event? {
        if (old.syncStatus == SyncStatus.CONFLICT && old.conflictRemoteDeleted) {
            exec("DELETE FROM events WHERE id = ?", old.id)
            return null
        }
        val remoteIcs = old.conflictRemoteIcs
            ?: throw IllegalStateException("没有可还原的远端版本")
        val parsed = icsEditor.parse(remoteIcs, systemZone)
        val uid = parsed.mainEvent(old.uid)?.uid ?: parsed.mainEvent(null)?.uid ?: old.uid
        val queued = selectOutbox(old.id)?.takeIf { it.opKind == OutboxOpKind.DELETE }
        val remoteHref = queued?.targetHref ?: old.remoteHref
        val calendarId = if (queued?.targetHref != null && remoteHref == queued.oldRemoteHref) {
            queued.targetCalendarId
        } else old.calendarId
        applyIndex(
            old.id, remoteIcs, uid, now, systemZone,
            extraSet = ", uid = ?, etag = ?, remote_href = ?, calendar_id = ?, sync_status = 'CLEAN', " +
                "conflict_remote_ics = NULL, conflict_remote_etag = NULL, conflict_remote_deleted = 0, last_error = NULL, deleted_at_ms = NULL",
            uid, old.conflictRemoteEtag, remoteHref, calendarId,
        )
        clearSeriesRemovalGuards(old.id)
        clearPutSubmission(old.id)
        exec("DELETE FROM sync_outbox WHERE event_id = ?", old.id)
        return selectEventById(old.id)
    }

    private fun SqlTx.overwriteFromRemote(
        row: Event, calendarId: String, uid: String, href: String, etag: String?, ics: String, index: EventIndex, now: Long,
    ): Event {
        exec(
            """UPDATE events SET calendar_id = ?, uid = ?, remote_href = ?, etag = ?, icalendar_data = ?,
                   summary = ?, description = ?, location = ?, is_all_day = ?, start_epoch_ms = ?, end_epoch_ms = ?,
                   all_day_start_date = ?, all_day_end_date_excl = ?, timezone_id = ?, is_floating = ?, rrule = ?,
                   recurrence_id = ?, reminder_minutes = ?, has_rdate = ?,
                   sync_status = 'CLEAN', conflict_remote_ics = NULL, conflict_remote_etag = NULL, conflict_remote_deleted = 0,
                   last_error = NULL, deleted_at_ms = NULL, updated_at_ms = ?
               WHERE id = ?""",
            calendarId, uid, href, etag, ics, index.summary, index.description, index.location, index.isAllDay, index.startEpochMs, index.endEpochMs,
            index.allDayStartDate?.toString(), index.allDayEndDateExcl?.toString(), index.timezoneId, index.isFloating, index.rrule,
            index.recurrenceId, index.reminderMinutes, index.hasRdate || resourceHasRdate(ics), now, row.id,
        )
        clearSeriesRemovalGuards(row.id)
        clearPutSubmission(row.id)
        exec("DELETE FROM sync_outbox WHERE event_id = ?", row.id)
        return selectEventById(row.id) ?: row
    }

    private fun SqlTx.applyIndex(
        eventId: String, ics: String, uid: String, updatedAtMs: Long, systemZone: ZoneId,
        extraSet: String = "", vararg extraArgs: Any?,
    ) {
        val ix = icsEditor.index(ics, uid, systemZone)
        writeEventIndex(eventId, ics, ix, updatedAtMs, extraSet, *extraArgs)
    }

    private fun SqlTx.insertEvent(row: Event) {
        exec(
            """INSERT INTO events (id, calendar_id, uid, remote_href, etag, icalendar_data, summary, description, location, is_all_day,
                   start_epoch_ms, end_epoch_ms, all_day_start_date, all_day_end_date_excl, timezone_id, is_floating, rrule, recurrence_id,
                   reminder_minutes, sync_status, conflict_remote_ics, conflict_remote_etag, conflict_remote_deleted, last_error, deleted_at_ms,
                   created_at_ms, updated_at_ms, has_rdate)
               VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""",
            row.id, row.calendarId, row.uid, row.remoteHref, row.etag, row.icalendarData, row.summary, row.description, row.location, row.isAllDay,
            row.startEpochMs, row.endEpochMs, row.allDayStartDate?.toString(), row.allDayEndDateExcl?.toString(), row.timezoneId, row.isFloating,
            row.rrule, row.recurrenceId, row.reminderMinutes, row.syncStatus.storageKey, row.conflictRemoteIcs, row.conflictRemoteEtag,
            row.conflictRemoteDeleted, row.lastError, row.deletedAtMs, row.createdAtMs, row.updatedAtMs, row.hasRdate,
        )
    }

    private fun eventOf(id: String, calendarId: String, uid: String, ics: String, ix: EventIndex, status: SyncStatus, now: Long): Event = Event(
        id = id, calendarId = calendarId, uid = uid, remoteHref = null, etag = null, icalendarData = ics,
        summary = ix.summary, description = ix.description, location = ix.location, isAllDay = ix.isAllDay,
        startEpochMs = ix.startEpochMs, endEpochMs = ix.endEpochMs, allDayStartDate = ix.allDayStartDate, allDayEndDateExcl = ix.allDayEndDateExcl,
        timezoneId = ix.timezoneId, isFloating = ix.isFloating, rrule = ix.rrule, recurrenceId = ix.recurrenceId, reminderMinutes = ix.reminderMinutes,
        syncStatus = status, conflictRemoteIcs = null, conflictRemoteEtag = null, conflictRemoteDeleted = false, lastError = null,
        deletedAtMs = null, createdAtMs = now, updatedAtMs = now, hasRdate = ix.hasRdate || resourceHasRdate(ics),
    )

    companion object {
        /** 本地生成的 UID 后缀。 */
        const val UID_SUFFIX = "@calwidget"

        internal fun calendarPath(calendar: Calendar): String = calendar.remoteUrl.trimEnd('/') + "/"
    }
}

internal fun SqlTx.selectEventById(eventId: String): Event? = selectEvent("id = ?", eventId)

internal fun SqlTx.selectEvent(where: String, vararg args: Any?): Event? =
    query("$SELECT_EVENT WHERE $where LIMIT 1", *args) { it.toEvent() }.firstOrNull()

internal fun SqlTx.selectEvents(where: String, args: Array<out Any?> = emptyArray(), orderBy: String = "start_epoch_ms"): List<Event> =
    query("$SELECT_EVENT WHERE $where ORDER BY $orderBy", *args) { it.toEvent() }

internal fun SqlTx.selectCalendarById(calendarId: String): Calendar? =
    query("$SELECT_CALENDAR WHERE id = ? LIMIT 1", calendarId) { it.toCalendar() }.firstOrNull()


internal fun SqlTx.writeEventIndex(
    eventId: String, ics: String, ix: EventIndex, updatedAtMs: Long,
    extraSet: String = "", vararg extraArgs: Any?,
) {
    exec(
        """UPDATE events SET icalendar_data = ?, summary = ?, description = ?, location = ?, is_all_day = ?, start_epoch_ms = ?,
               end_epoch_ms = ?, all_day_start_date = ?, all_day_end_date_excl = ?, timezone_id = ?, is_floating = ?, rrule = ?,
               recurrence_id = ?, reminder_minutes = ?, has_rdate = ?, updated_at_ms = ?$extraSet
           WHERE id = ?""",
        ics, ix.summary, ix.description, ix.location, ix.isAllDay, ix.startEpochMs, ix.endEpochMs, ix.allDayStartDate?.toString(),
        ix.allDayEndDateExcl?.toString(), ix.timezoneId, ix.isFloating, ix.rrule, ix.recurrenceId, ix.reminderMinutes, ix.hasRdate || resourceHasRdate(ics), updatedAtMs,
        *extraArgs, eventId,
    )
}
