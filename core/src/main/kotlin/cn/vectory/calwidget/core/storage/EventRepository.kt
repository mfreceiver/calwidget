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
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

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

    /**
     * 按远端路径取行：先按字面路径，再按等价路径写法（未保留字符的百分号编码等）在同一日历内匹配。
     * 服务器已证明它在该路径上区分多种写法（[sharedPathKeys]）时只按字面路径取——另一种写法上是它眼里另一份独立资源。
     */
    fun getByHref(calendarId: String, href: String): Event? = db.transaction { tx ->
        tx.selectEvent("calendar_id = ? AND remote_href = ?", calendarId, href)
            ?: tx.selectEquivalentByHref(calendarId, href)?.takeIf { !tx.isSharedPath(calendarId, href) }
    }

    /**
     * 记录并返回 [calendarId] 上「服务器用多种等价写法各报一份资源」的规范路径（见 [markSharedPaths]）。
     * 服务器在同一次拉取里这样报回，说明它把等价路径当成不同资源：此后这些路径上的行各自成行、互不覆盖，只按字面路径匹配。
     */
    fun sharedPathKeys(calendarId: String): Set<String> = db.transaction { tx -> tx.sharedPathKeys(calendarId) }

    /** 服务器是否已把 [path] 的规范路径上的多种等价写法分别报告为不同的资源（各写法各有各的证据，只比较字面拼写）。 */
    fun isSharedPath(calendarId: String, path: String): Boolean = db.transaction { tx -> tx.isSharedPath(calendarId, path) }

    /**
     * [a] 与 [b] 是否指向同一份远端资源：字面相同；或规范化后相同且服务器没有把这两种拼写分别报告为两份资源（[isSharedPath]）。
     * 基线、提交记录、快照来源与占位行的路径比较都走这一条规则。
     */
    private fun SqlTx.sameResourcePath(calendarId: String, a: String?, b: String?): Boolean {
        if (a == null || b == null) return false
        if (a == b) return true
        val key = canonicalPathForCompare(a) ?: return false
        return key == canonicalPathForCompare(b) && !isSharedPath(calendarId, key)
    }

    /** 把 [keys] 并入 [calendarId] 的「区分多种写法的路径」记录，返回并入后的全集（见 [sharedPathKeys]）。 */
    fun markSharedPaths(calendarId: String, keys: Collection<String>): Set<String> = db.transaction { tx ->
        for (key in keys) tx.exec("INSERT OR IGNORE INTO sync_shared_paths (calendar_id, path_key) VALUES (?, ?)", calendarId, key)
        tx.sharedPathKeys(calendarId)
    }

    /**
     * 同一日历内绑在等价路径写法上的行（路径比较见 [canonicalPathForCompare]；字面路径相同的行由调用方先行命中）。
     * 等价路径指向的是同一条远端资源：服务器换一种拼写报回时（含 ETag 已变化的新版本、资源已删除）必须落在既有的行上，
     * 不能插成第二条行，也不能因为拼写不同就把未改动的本地编辑误判成冲突
     */
    /** 服务器已证明在 [href] 的规范路径上区分多种等价写法（[sharedPathKeys]）：各写法是它眼里不同的资源。 */
    private fun SqlTx.isSharedPath(calendarId: String, href: String): Boolean {
        val key = canonicalPathForCompare(href) ?: return false
        return query("SELECT path_key FROM sync_shared_paths WHERE calendar_id = ? AND path_key = ?", calendarId, key) { it.string(0) }.isNotEmpty()
    }

    private fun SqlTx.sharedPathKeys(calendarId: String): Set<String> =
        query("SELECT path_key FROM sync_shared_paths WHERE calendar_id = ?", calendarId) { it.string(0) }.toSet()

    /**
     * 绑在 [href] 的等价写法上的行。同一日历里只有一条行占着这个规范路径时它就是这条远端资源；
     * 已有多条行各占一种写法（服务器把等价路径上的多份资源当成不同资源，见 [sharedPathKeys]）时不做合并。
     */
    private fun SqlTx.selectEquivalentByHref(calendarId: String, href: String): Event? {
        val key = canonicalPathForCompare(href) ?: return null
        // 两种写法都要能找到对方：服务器改回规范拼写（`review.ics`）时，行可能就绑在编码拼写（`%72eview.ics`）上；字面命中已由调用方先行尝试
        if (isSharedPath(calendarId, href)) return null
        return selectEvents("calendar_id = ? AND remote_href IS NOT NULL", arrayOf(calendarId))
            .filter { canonicalPathForCompare(it.remoteHref) == key }
            .singleOrNull()
    }

    fun listDirty(): List<Event> = db.transaction { tx -> tx.selectEvents("sync_status != 'CLEAN'", orderBy = "updated_at_ms") }

    /** 指定同步状态的全部事件（UI 用：冲突列表、待上传计数等）。 */
    fun listByStatus(status: SyncStatus): List<Event> = db.transaction { tx ->
        tx.selectEvents("sync_status = ?", arrayOf(status.storageKey), orderBy = "updated_at_ms")
    }

    /** 处于 CONFLICT 状态的事件（冲突面板 / 顶栏红点）。 */
    fun listConflicts(): List<Event> = listByStatus(SyncStatus.CONFLICT)

    /** 需要人工恢复处理的全部事件（CONFLICT 与 ERROR），优先排列可交互日历上可立即解决的冲突/带快照条目，隐藏或只读日历延后。 */
    fun listRecoveryItems(): List<Event> = db.transaction { tx ->
        val cols = EVENT_COLUMNS.split(", ").joinToString(", ") { "e.$it" }
        tx.query(
            """SELECT $cols FROM events e LEFT JOIN calendars c ON c.id = e.calendar_id
               WHERE e.sync_status IN ('CONFLICT', 'ERROR')
               ORDER BY CASE WHEN COALESCE(c.is_visible, 0) = 1 AND COALESCE(c.is_local_readonly, 1) = 0 AND COALESCE(c.remote_readonly, 1) = 0 THEN 0 ELSE 1 END,
                        CASE WHEN e.sync_status = 'CONFLICT' THEN 0 WHEN e.conflict_remote_ics IS NOT NULL THEN 1 WHEN e.deleted_at_ms IS NULL THEN 2 ELSE 3 END,
                        e.updated_at_ms""",
        ) { it.toEvent() }
    }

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

    /** 两参形式（源码/字节码兼容）：等价于 [update] 不换日历。 */
    fun update(eventId: String, draft: EventDraft): Event = update(eventId, draft, null)

    /**
     * 本地修改，可选在**同一事务**内换日历（编辑 + 换日历只重写一次 ical、只合并一次 outbox，不存在「改了一半」的中间态）。
     * 状态迁移：NEW_LOCAL 不变（outbox CREATE 不变）；CLEAN→MODIFIED_LOCAL；MODIFIED_LOCAL/ERROR→MODIFIED_LOCAL 并重置退避；
     * CONFLICT→保持 CONFLICT（更新本地 ical，保留 conflict_* 供对比，不动 outbox）；DELETED_LOCAL→抛出。
     *
     * 同日历编辑落在步骤 1 失败的跨日历 MOVE 残留上（见 [failedMoveRetry]）时 outbox 已被引擎出队，这里按 [failedMoveRetryOp] 以 MOVE
     * 语义重新入队而不是退化成指向源资源的 UPDATE：移动意图不丢失，等待中的兄弟行也不会被放行去删除源日历端而拆散系列。
     *
     * [targetCalendarId] 为 null 或等于源日历 ⇒ 不换日历（隐藏日历内的同日历编辑照旧允许）；否则在写入任何内容之前先执行
     * [SqlTx.requireMovableTarget]（目标只读 / 隐藏、主行或随行例外行存在未解决冲突或同步错误均抛出 [IllegalStateException]，
     * 整笔事务回滚，事件的标题 / ical / 日历归属 / outbox 均不变），成功后主行与同源分离 `RECURRENCE-ID` 例外行在同一事务内一起迁入目标日历，
     * outbox 按 §4.2 合并（UPDATE→MOVE 等）。
     */
    fun update(eventId: String, draft: EventDraft, targetCalendarId: String? = null): Event = db.transaction { tx ->
        val systemZone = zoneProvider()
        val old = tx.selectEventById(eventId) ?: throw IllegalArgumentException("事件不存在")
        tx.requireEditableCalendar(old.calendarId)
        val destCalendarId = targetCalendarId ?: old.calendarId
        val movable = if (destCalendarId != old.calendarId) tx.requireMovableTarget(old, destCalendarId) else null
        val now = clock()
        val newIcs = icsEditor.update(old.icalendarData, old.uid, draft, Instant.ofEpochMilli(now), systemZone)
        val op = tx.editOp(old, destCalendarId)
        val updated = tx.applyLocalEdit(old, newIcs, now, systemZone, op, newCalendarId = destCalendarId)
            ?: throw IllegalStateException("事件不存在")
        if (movable != null) {
            tx.moveDetachedExceptions(old, movable.second, movable.first, destCalendarId, now, systemZone, reservedHrefs = op.claimedHrefs())
        }
        updated
    }

    /**
     * 跨日历移动：以当前 ical 重建草稿（[draftOf]，`preserveOriginalAlarms = true`，纯移动不改变任何内容，
     * 双同刻提醒与 VALARM 内的未知属性不被捏平/丢弃）后按 [update] 语义重写，outbox 按 §4.2 合并（UPDATE→MOVE 等）。
     * 换日历时的目标校验与分离 `RECURRENCE-ID` 例外行随行迁移同 [update]；目标等于当前日历时不做换日历校验，只重写内容。
     */
    fun move(eventId: String, targetCalendarId: String): Event = db.transaction { tx ->
        val systemZone = zoneProvider()
        val old = tx.selectEventById(eventId) ?: throw IllegalArgumentException("事件不存在")
        tx.requireEditableCalendar(old.calendarId)
        val movable = if (targetCalendarId != old.calendarId) tx.requireMovableTarget(old, targetCalendarId) else null
        val now = clock()
        val draft = draftOf(old, icsEditor, systemZone, preserveOriginalAlarms = true)
        val newIcs = icsEditor.update(old.icalendarData, old.uid, draft, Instant.ofEpochMilli(now), systemZone)
        val op = tx.editOp(old, targetCalendarId)
        val moved = tx.applyLocalEdit(old, newIcs, now, systemZone, op, newCalendarId = targetCalendarId)
            ?: throw IllegalStateException("事件不存在")
        if (movable != null) {
            tx.moveDetachedExceptions(old, movable.second, movable.first, targetCalendarId, now, systemZone, reservedHrefs = op.claimedHrefs())
        }
        moved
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
            if (old.remoteHref == null && old.syncStatus != SyncStatus.CONFLICT && tx.selectPutSubmission(eventId) == null) {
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

    /** 是否允许在详情恢复面板执行「还原远端版本」：仅当有合法可还原远端版本且槽位与 `(uid, recurrenceId)` 匹配、非未确认 Step-1 残留或遗留升级无源记录时返回 true。 */
    fun canRestoreRemoteVersion(event: Event): Boolean {
        if (event.syncStatus != SyncStatus.CONFLICT && event.syncStatus != SyncStatus.ERROR) return false
        if (event.syncStatus == SyncStatus.CONFLICT && event.conflictRemoteDeleted) return true
        val remoteIcs = event.conflictRemoteIcs ?: return false
        // 与 [restoreRemoteVersion] 共用占位核对（等价路径）：目标路径上有待处理行，或占位行已是更新版本（此时快照已被刷新，确认后再点）
        if (occupantBlocksRestore(event.id)) return false
        return db.transaction { tx ->
            if (!restorableSlot(event, remoteIcs, zoneProvider())) return@transaction false
            // 快照确属行此刻绑定的资源（来源 href = remote_href）时不按「步骤 1 失败的 MOVE 残留」拒绝：行虽已改派到目标日历，
            // remote_href 仍指源日历上那份资源，快照就是它的正文——还原即是把这行放回该资源所在的日历
            if (tx.failedMoveRetry(event) != null && !tx.snapshotIsBoundResource(event) && !tx.snapshotIsFailedMoveTarget(event)) {
                return@transaction false
            }
            val existingOutbox = tx.selectOutbox(event.id)
            // outbox 已空、行已绑定、提交记录仍停在绑定路径：快照可能不是这个路径上的版本（旧版引擎步骤 2 失败后留下的源端版本）。
            // 新版引擎写快照时记下来源 href：快照确属绑定路径（UPDATE / 认领后的条件写入被拒等）才允许还原，来源不明或属其它路径一律拒绝
            val unconfirmedAtBoundHref = existingOutbox == null && event.deletedAtMs == null && event.remoteHref != null &&
                tx.selectPutSubmission(event.id)?.href == event.remoteHref
            !(unconfirmedAtBoundHref && event.conflictRemoteHref != event.remoteHref)
        }
    }

    /** 快照来源 href 与行的绑定路径（规范化后）相同：快照就是行此刻绑定的那份资源的正文。 */
    private fun SqlTx.snapshotIsBoundResource(event: Event): Boolean =
        event.conflictRemoteHref != null && canonicalPathForCompare(event.conflictRemoteHref) == canonicalPathForCompare(event.remoteHref)

    /**
     * 步骤 1 失败的 MOVE 残留，快照取自**迁入路径**上的同身份分叉（源已 404/410 或被异物顶替时 [DefaultSyncEngine] 记下的目标快照）：
     * 行已没有 outbox、提交记录仍指向迁入路径、快照来源正是这条路径、行仍绑在源日历的资源上，且快照带强 ETag——
     * 强 ETag 是之后对这条路径做条件写入的门槛。源消失后服务器上只剩这一份副本，「还原」= 行接管迁入路径上的这份资源（见 [restoreRemote]）。
     */
    private fun SqlTx.snapshotIsFailedMoveTarget(event: Event): Boolean {
        if (event.syncStatus != SyncStatus.ERROR || event.deletedAtMs != null || selectOutbox(event.id) != null) return false
        val targetHref = selectPutSubmissionRecord(event.id)?.href ?: return false
        val etag = event.conflictRemoteEtag?.trim()?.takeIf { it.isNotEmpty() } ?: return false
        // 强弱由统一的解析判定：合法的强不透明值可能以 `W/` 开头（如 `"W/W/"`），只有 `W/"…"` 才是弱校验
        val strong = !storedEtagIsWeak(etag)
        return strong &&
            canonicalPathForCompare(event.conflictRemoteHref) == canonicalPathForCompare(targetHref) &&
            canonicalPathForCompare(event.remoteHref) != canonicalPathForCompare(targetHref)
    }

    /**
     * 远端资源与行是否为同一个实例：主事件按 UID；分离例外按解析后的**实际槽位**比较（`IcsEditor.sameRecurrenceSlot`）——
     * `RECURRENCE-ID` 字面相同而 `TZID` 不同、或日期 / 浮动 / 绝对时刻类型不同的是另一个实例，不能作为本行的快照或被还原的版本。
     * 任一方无法解析 ⇒ 不匹配（无法确认是同一实例时不采信）。
     */
    private fun matchesRestorableSlot(row: Event, remoteIcs: String, systemZone: ZoneId): Boolean =
        if (row.recurrenceId == null) {
            icsEditor.containsEventSlot(remoteIcs, row.uid, null, systemZone)
        } else {
            try {
                icsEditor.sameRecurrenceSlot(row.icalendarData, remoteIcs, row.uid, row.recurrenceId, systemZone)
            } catch (e: Exception) {
                false
            }
        }

    /**
     * 快照可以作为「还原远端版本」的候选：与行是同一实例，或实例身份无法确认（[IcsEditor.slotUncertain]：`TZID` 无法严格解释时，
     * 快照既可能是本行的副本也可能是另一个实例）。无法确认的快照不因解析不了就被判成不可还原——还原由用户在面板上看过内容后决定，
     * [restoreRemoteVersion] 的占位核对与同系列校验照常生效；只有确定是另一个实例的才拒绝。
     */
    private fun restorableSlot(row: Event, remoteIcs: String, systemZone: ZoneId): Boolean =
        matchesRestorableSlot(row, remoteIcs, systemZone) ||
            row.recurrenceId != null && try {
                icsEditor.slotUncertain(row.icalendarData, remoteIcs, row.uid, row.recurrenceId, systemZone)
            } catch (e: Exception) {
                false
            }

    /** 不核对快照的还原（维护入口与测试）；详情页的「还原远端版本」用带 [RemoteSnapshot] 的重载。 */
    internal fun restoreRemoteVersion(eventId: String): Event? = restoreChecked(eventId, null)

    /**
     * 以远端版本覆盖本地（ERROR / CONFLICT 行）：CONFLICT 用 `conflict_remote_ics`；`conflict_remote_deleted = 1` ⇒ 物理删除（返回 null）；
     * 之后 CLEAN、清空 conflict_* 与 last_error、移除 outbox。
     *
     * [expectedSnapshot] 是详情页实际看到的快照（[RemoteSnapshot.of]）。用户点下按钮到事务执行之间，后台同步可能已把行内的 S1 换成 S2
     * （甚至换了来源路径或变成「远端已删」）：事务内重读后核对行内快照仍是这一份，否则抛 [RestoreRejectedException] 且不改动任何数据，
     * 由用户看过新版本后再决定。
     */
    fun restoreRemoteVersion(eventId: String, expectedSnapshot: RemoteSnapshot): Event? = restoreChecked(eventId, expectedSnapshot)

    private fun restoreChecked(eventId: String, expectedSnapshot: RemoteSnapshot?): Event? {
        val old = get(eventId) ?: throw IllegalArgumentException("事件不存在")
        if (old.syncStatus != SyncStatus.CONFLICT && old.syncStatus != SyncStatus.ERROR) {
            throw IllegalStateException("事件不处于冲突或错误状态")
        }
        // 快照核对与占位核对都在还原事务内、对着同一份行状态完成：用户点下按钮到事务执行之间，后台同步或用户的编辑可能已经换了行内快照，
        // 或把目标路径上的占位行从 CLEAN 改成带待办（ETag 不变，只比版本发现不了）。核对不通过时不改动任何数据；
        // 唯一例外是快照过期时的刷新（面板应展示更新的已知版本），它随本事务提交，随后在事务外拒绝本次还原，用户确认新版本后再点一次
        val outcome = db.transaction { tx ->
            val current = tx.selectEventById(eventId) ?: throw IllegalArgumentException("事件不存在")
            if (current.syncStatus != SyncStatus.CONFLICT && current.syncStatus != SyncStatus.ERROR) {
                throw IllegalStateException("事件不处于冲突或错误状态")
            }
            if (expectedSnapshot != null && expectedSnapshot != RemoteSnapshot.of(current)) {
                return@transaction RestoreOutcome.Rejected("远端快照已变化，请确认后再次还原")
            }
            if (tx.occupantBlocksRestore(current, zoneProvider())) {
                return@transaction RestoreOutcome.Rejected(OCCUPANT_BLOCKS_RESTORE_MESSAGE)
            }
            RestoreOutcome.Done(tx.restoreRemote(current, clock(), zoneProvider()))
        }
        return when (outcome) {
            is RestoreOutcome.Done -> outcome.event
            is RestoreOutcome.Rejected -> throw RestoreRejectedException(outcome.message)
        }
    }

    private sealed interface RestoreOutcome {
        class Done(val event: Event?) : RestoreOutcome
        class Rejected(val message: String) : RestoreOutcome
    }

    /** 冲突「保留本地」：etag 置为远端最新（若已知），MODIFIED_LOCAL + outbox UPDATE（下次 PUT 带 If-Match）；远端已删 ⇒ NEW_LOCAL + outbox CREATE。 */
    fun resolveConflictKeepLocal(eventId: String): Event = db.transaction { tx ->
        val old = tx.selectEventById(eventId) ?: throw IllegalArgumentException("事件不存在")
        if (old.syncStatus != SyncStatus.CONFLICT && old.syncStatus != SyncStatus.DELETED_LOCAL && old.syncStatus != SyncStatus.ERROR) {
            throw IllegalStateException("事件不处于冲突状态")
        }
        val now = clock()
        val queued = tx.selectOutbox(eventId)
        val probeGatePath = if (tx.isRestoreProbeGate(old, queued)) queued?.targetHref else null
        val cleanupMoveConflict = queued?.takeIf { it.opKind == OutboxOpKind.MOVE && it.isMoveCleanupOnly }
        val failedDeletePath = if (probeGatePath == null) queued?.takeIf { it.opKind == OutboxOpKind.DELETE }?.targetHref else null
        val conflictPath = cleanupMoveConflict?.oldRemoteHref ?: failedDeletePath
        val conflictAtOldPath = cleanupMoveConflict != null ||
            (failedDeletePath != null && canonicalPathForCompare(failedDeletePath) == canonicalPathForCompare(queued?.oldRemoteHref))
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
                   conflict_remote_ics = NULL, conflict_remote_etag = NULL, conflict_remote_href = NULL, conflict_remote_deleted = 0,
                   last_error = NULL, updated_at_ms = ?
               WHERE id = ?""",
            targetStatus.storageKey,
            when {
                remoteDeleted -> null
                conflictAtOldPath && old.remoteHref != conflictPath -> old.etag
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
        if ((failedDeletePath != null || probeGatePath != null) && queued != null && kept.syncStatus == SyncStatus.DELETED_LOCAL) {
            tx.writeOutbox(queued.copy(
                targetHref = probeGatePath,
                oldEtag = if (conflictAtOldPath || probeGatePath != null) (old.conflictRemoteEtag ?: queued.oldEtag) else queued.oldEtag,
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

    /** 不核对快照的「使用远端」（维护入口与测试）；详情页用带 [RemoteSnapshot] 的重载。 */
    internal fun resolveConflictTakeRemote(eventId: String): Event? = takeRemoteChecked(eventId, null)

    /**
     * 冲突「使用远端」：同 [restoreRemoteVersion]（含占位核对与快照核对），并移除 outbox。
     * [expectedSnapshot] 是用户在冲突面板上看到并据此选择「使用远端」的那份快照；其间被后台同步换掉时抛 [RestoreRejectedException]。
     */
    fun resolveConflictTakeRemote(eventId: String, expectedSnapshot: RemoteSnapshot): Event? = takeRemoteChecked(eventId, expectedSnapshot)

    private fun takeRemoteChecked(eventId: String, expectedSnapshot: RemoteSnapshot?): Event? {
        val old = get(eventId) ?: throw IllegalArgumentException("事件不存在")
        if (old.syncStatus != SyncStatus.CONFLICT) throw IllegalStateException("事件不处于冲突状态")
        // 与 [restoreRemoteVersion] 相同的占位核对（等价路径；快照过期时先提交刷新再拒绝）
        if (occupantBlocksRestore(eventId)) {
            throw RestoreRejectedException("目标路径上已有待处理或更新的日程，不能直接使用远端版本，请确认后再次操作")
        }
        return db.transaction { tx ->
            val current = tx.selectEventById(eventId) ?: throw IllegalArgumentException("事件不存在")
            if (expectedSnapshot != null && expectedSnapshot != RemoteSnapshot.of(current)) {
                throw RestoreRejectedException("远端版本已变化，请确认后再次操作")
            }
            tx.restoreRemote(current, clock(), zoneProvider())
        }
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
     * 查找顺序：同日历 href（含等价路径写法）→ 待推送 MOVE 的原路径 → 绑定在同一条资源上的出错行（跨日历 MOVE 残留）→
     * 唯一未绑定且 UID/RID 一致的本地行 / 仍挂着指向该路径的未确认提交的出错行。
     * 保护规则（§6.2 阶段 C）：CLEAN 覆盖；脏行 etag 变化→CONFLICT，相同→SkippedDirty；ERROR 远端变化→覆盖并清错，
     * 但出错的本地删除 / 仍挂着 MOVE / 从未获确认远端路径的行除外；远端正文与本地不同的出错行同样只存快照（本地是未确认的最新版本，
     * 快照未变时不重复计数）；CONFLICT→刷新 conflict_remote_*。
     * 出错行只在「绑定的路径（本日历）上远端正文正是本行正文」时才被认领清错；经未确认路径匹配到的出错行既不认领也不改写快照。
     */
    fun upsertFromRemote(
        calendarId: String, uid: String, href: String, etag: String?, ics: String, systemZone: ZoneId = zoneProvider(),
    ): RemoteUpsertResult = db.transaction { tx ->
        val index = icsEditor.index(ics, uid, systemZone)
        val hrefKey = canonicalPathForCompare(href)
        val row = tx.selectEvent("calendar_id = ? AND remote_href = ?", calendarId, href)
            ?: tx.selectEvent(
                """remote_href = ? AND id IN (
                    SELECT event_id FROM sync_outbox WHERE op_kind = 'MOVE' AND old_calendar_id = ? AND old_remote_href = ?
                )""", href, calendarId, href,
            )
            // 同一日历内绑在等价路径写法上的行就是同一条远端资源：无论 ETag / 正文是否变化都落在既有的行上（新版本按 CLEAN 行覆盖，
            // 未改动的本地编辑仍按同 ETag 短路），不插成第二条行，也不因拼写不同误判成冲突。
            // 唯一例外是服务器曾用多种写法报回这个路径上的多份资源（[sharedPathKeys]）：那是它眼中的不同资源，各自成行
            ?: tx.selectEquivalentByHref(calendarId, href)
            // 绑在等价路径上的出错行（任一日历）：典型为「步骤 1 失败的跨日历 MOVE 残留」——行已切到目标日历、`remote_href` 仍是源日历的资源、
            // outbox 已移除：源日历上那条资源就是本行绑定的资源，它的快照落回这条出错行，不在源日历插成第二条行。
            // （同一日历内的行已在上面按等价路径命中；其余情形下服务器以两种等价拼写报回的两份资源各自成行，不互相覆盖，请求始终沿用服务器给出的原始拼写）
            // 服务器已证明区分多种写法的路径上，另一种写法是另一份资源：跨行兜底只认字面拼写（否则第二种写法会落到第一种写法的行上）
            ?: hrefKey?.let { key ->
                val literalOnly = tx.isSharedPath(calendarId, href)
                tx.selectEvents("uid = ? AND remote_href IS NOT NULL", arrayOf(uid)).firstOrNull { bound ->
                    canonicalPathForCompare(bound.remoteHref) == key && (!literalOnly || bound.remoteHref == href) && (
                        (bound.syncStatus == SyncStatus.ERROR && bound.recurrenceId == index.recurrenceId) ||
                            (bound.calendarId == calendarId && ((etag != null && bound.etag == etag) || sameSnapshotText(ics, bound.icalendarData)))
                        )
                }
            }
            // 从未获确认远端路径的本地行，或「步骤 1 失败的跨日历 MOVE 残留」（行停在 ERROR、outbox 已移除、仍挂着指向尝试过的迁入路径的提交）：
            // 迁入路径上后来出现的同 UID 资源属于这条残留行，不能再插成第二条行
            ?: tx.selectEvents(
                """calendar_id = ? AND uid = ? AND (remote_href IS NULL OR (sync_status = 'ERROR' AND EXISTS (
                        SELECT 1 FROM sync_put_submissions s WHERE s.event_id = events.id AND s.href = ?)))""",
                arrayOf(calendarId, uid, href),
            ).singleOrNull { it.recurrenceId == index.recurrenceId }
            ?: hrefKey?.let { key ->
                val literalOnly = tx.isSharedPath(calendarId, href)
                tx.selectEvents("calendar_id = ? AND uid = ? AND sync_status = 'ERROR'", arrayOf(calendarId, uid)).firstOrNull { failed ->
                    failed.recurrenceId == index.recurrenceId &&
                        tx.selectPutSubmissionRecord(failed.id)?.let { canonicalPathForCompare(it.href) == key && (!literalOnly || it.href == href) } == true
                }
            }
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
                // 出错且仍挂着 MOVE（典型为步骤 2 的源 DELETE 遇 412、源资源被远端修改后行停在 ERROR、outbox 保留仅清理态 MOVE）：
                // 目标副本已写入、源资源待用户处理，远端版本不能静默覆盖本地行（否则 conflict_* / outbox 与行内容脱节）
                if (row.syncStatus == SyncStatus.ERROR && tx.selectOutbox(row.id)?.opKind == OutboxOpKind.MOVE) {
                    return@transaction RemoteUpsertResult.SkippedDirty(row)
                }
                // 出错且 outbox 已移除的行（典型为 UPDATE / 认领后的 If-Match UPDATE 被永久拒绝，如 403；或步骤 1 失败的 MOVE 残留）：
                // 本地正文是用户手中未经确认的最新版本，远端此刻的正文不是它的前代，不能按「ERROR 远端变化即覆盖」静默吞掉本地编辑。
                // 只有远端确实是本行正文时才采纳并清错：整份原文与本地相同（提交其实已生效，无论它落在哪条路径上），或（行就绑在
                // 这条路径上时）内容语义相同（仅 DTSTAMP 等元数据不同）。仅封套 / 例外不同的同 UID 资源不算本行正文。
                // ERROR 行不走下面的同 ETag 短路：远端未再改动（ETag 相同）时分叉照样需要快照
                if (row.syncStatus == SyncStatus.ERROR) {
                    val boundHere = canonicalPathForCompare(row.remoteHref) == canonicalPathForCompare(href)
                    if (!boundHere) {
                        // 出错行只是经由「未获确认的路径」被匹配（行仍绑在别的资源上，或从未获确认远端路径）：这条路径上的资源不是本行已确认的资源——
                        // 步骤 1 被拒的 MOVE 所指向的迁入路径、UPDATE 失源后尝试过的路径、CREATE 被拒的目标路径。推送已被拒绝（403 / 412 等），
                        // 之后出现在这条路径上的同 UID 资源，正文与本行相同也只是一份相同的副本（他端独立写入，或本行早先未获确认的写入），
                        // 不代表这次推送获确认：认领它会清掉仍在生效的意图（待清理源副本的 MOVE、用户手中最新的 CREATE），或把他端的资源当成自己的。
                        // 出错行由推送阶段带核验的认领（412 回查）或用户在错误面板处理；这条路径上的资源：
                        // 行绑在别的资源上 ⇒ 它单独成行（「还原远端版本」时淘汰这条路径上的 CLEAN 行后绑定）；行从未获确认路径 ⇒ 不动
                        if (row.remoteHref == null) return@transaction RemoteUpsertResult.SkippedDirty(row)
                        val inserted = eventOf(ids(), calendarId, uid, ics, index, SyncStatus.CLEAN, now).copy(remoteHref = href, etag = etag)
                        tx.insertEvent(inserted)
                        return@transaction RemoteUpsertResult.Inserted(inserted)
                    }
                    // 本行就绑在这条路径上（已确认过的远端资源）
                    val isOwnBody = sameSnapshotText(ics, row.icalendarData) || icsEditor.sameContent(ics, row.icalendarData, uid, systemZone)
                    // 绑定路径上的远端正文正是本行正文（如被代理回成 403 的写入其实已生效）：采纳并清错。
                    // 仅限本日历的行：跨日历残留行（步骤 1 失败的 MOVE）绑定的源副本本来就可能与行正文相同，那不是目标写入获确认，
                    // 不能借此清掉出错态、丢掉移动意图
                    if (!(row.calendarId == calendarId && isOwnBody)) {
                        // 快照必须是本事件槽位的资源：路径上住着他端写入的异物（UID 不同）时，不把它发布成本行「可还原的远端版本」
                        if (!matchesRestorableSlot(row, ics, systemZone)) return@transaction RemoteUpsertResult.Unchanged(row, etagSame = false)
                        // 快照自上次以来未再变化：静默跳过，不让每次全量拉取都把同一条待处理错误重复报成新冲突。
                        // 先核对来源 href（规范化后）：来源明确的快照只与同一路径上的资源去重——同一 ETag 值 / 同一正文出现在别的路径上是另一份资源；
                        // 旧版引擎写下的快照没有来源 href（未知来源），与任何资源都不算同一份，由本次到达的条目把正文、ETag、href 作为一组补齐。
                        // 再比版本：远端给了 ETag 按 ETag；没给 ETag 按整份资源原文（含 VCALENDAR 封套上的属性，只吸收 CRLF/LF 与首尾空白）比对
                        val sameSource = row.conflictRemoteHref != null &&
                            canonicalPathForCompare(row.conflictRemoteHref) == canonicalPathForCompare(href)
                        if (row.conflictRemoteIcs != null && sameSource && (
                                (etag != null && row.conflictRemoteEtag == etag) ||
                                    (etag == null && sameSnapshotText(ics, row.conflictRemoteIcs))
                                )
                        ) {
                            if (etag == null && row.conflictRemoteEtag != null) {
                                // 远端这次没有 ETag：旧的快照 ETag 已不能代表这份资源，随快照一起撤掉
                                tx.exec("UPDATE events SET conflict_remote_etag = NULL WHERE id = ?", row.id)
                            }
                            return@transaction RemoteUpsertResult.Unchanged(tx.selectEventById(row.id) ?: row, etagSame = false)
                        }
                        tx.exec(
                            "UPDATE events SET conflict_remote_ics = ?, conflict_remote_etag = ?, conflict_remote_href = ?, conflict_remote_deleted = 0 WHERE id = ?",
                            ics, etag, href, row.id,
                        )
                        // 远端正文正是本行正文（跨日历残留行绑定的源副本与行正文本来就相同）：快照只是多一个「还原到这份远端副本」的入口，
                        // 不是他端的修改，保持出错态且不记冲突
                        if (isOwnBody) return@transaction RemoteUpsertResult.Unchanged(tx.selectEventById(row.id) ?: row, etagSame = false)
                        return@transaction RemoteUpsertResult.MarkedConflict(tx.selectEventById(row.id) ?: row)
                    }
                }
                if (row.syncStatus != SyncStatus.ERROR && etag != null && row.etag == etag &&
                    canonicalPathForCompare(row.remoteHref) == hrefKey
                ) {
                    return@transaction RemoteUpsertResult.Unchanged(row, etagSame = true)
                }
                val updated = tx.overwriteFromRemote(row, calendarId, uid, href, etag, ics, index, now)
                RemoteUpsertResult.UpdatedClean(updated)
            }
            SyncStatus.CONFLICT -> {
                tx.exec(
                    "UPDATE events SET conflict_remote_ics = ?, conflict_remote_etag = ?, conflict_remote_href = ?, conflict_remote_deleted = 0 WHERE id = ?",
                    ics, etag, href, row.id,
                )
                RemoteUpsertResult.MarkedConflict(tx.selectEventById(row.id) ?: row)
            }
            SyncStatus.NEW_LOCAL, SyncStatus.MODIFIED_LOCAL, SyncStatus.DELETED_LOCAL -> {
                // 路径按等价写法比较：服务器换一种拼写报回同一份未改动的资源，不是远端修改
                if (row.etag != null && row.etag == etag && canonicalPathForCompare(row.remoteHref) == hrefKey) {
                    return@transaction RemoteUpsertResult.SkippedDirty(row)
                }
                tx.exec(
                    """UPDATE events SET sync_status = 'CONFLICT', conflict_remote_ics = ?, conflict_remote_etag = ?, conflict_remote_href = ?,
                            conflict_remote_deleted = 0, remote_href = COALESCE(remote_href, ?), updated_at_ms = ?
                       WHERE id = ?""",
                    ics, etag, href, href, now, row.id,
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
            ?: tx.selectEquivalentByHref(calendarId, href)
            ?: uid?.let { tx.selectEvent("calendar_id = ? AND uid = ? AND remote_href IS NULL", calendarId, it) }
            ?: return@transaction false
        if (row.syncStatus == SyncStatus.CLEAN || row.syncStatus == SyncStatus.DELETED_LOCAL) {
            tx.exec("DELETE FROM events WHERE id = ?", row.id)
            return@transaction false
        }
        val now = clock()
        tx.exec(
            "UPDATE events SET sync_status = 'CONFLICT', conflict_remote_deleted = 1, conflict_remote_ics = NULL, conflict_remote_etag = NULL, conflict_remote_href = NULL, updated_at_ms = ? WHERE id = ?",
            now, row.id,
        )
        true
    }

    /** 判断仅清理态 MOVE 的源删除是否已在途被并发「还原远端版本」抢占（含还原后未改、同日历再改、继续改往第三日历，或期间发现源端已删的 CONFLICT）。 */
    private fun SqlTx.isMoveStep2Preempted(event: Event, existing: OutboxEntry?, expectedOldHref: String): Boolean {
        if (event.deletedAtMs != null) return false
        val isCleanupMoveSameSource = existing?.opKind == OutboxOpKind.MOVE && existing.isMoveCleanupOnly &&
            existing.oldRemoteHref == expectedOldHref
        if (isCleanupMoveSameSource) return false
        return (existing == null &&
            (event.syncStatus == SyncStatus.CLEAN || event.syncStatus == SyncStatus.CONFLICT || event.syncStatus == SyncStatus.ERROR) &&
            event.remoteHref == expectedOldHref) ||
            (existing?.opKind == OutboxOpKind.UPDATE && existing.targetCalendarId == event.calendarId &&
                (existing.targetHref == expectedOldHref || event.remoteHref == expectedOldHref)) ||
            (existing?.opKind == OutboxOpKind.MOVE && !existing.isMoveCleanupOnly && existing.oldRemoteHref == expectedOldHref)
    }

    /**
     * 清理态 MOVE 重试步骤 2 前核验目标日历副本时发现副本已被他端删掉/顶替：绝不再去删除源日历的最后唯一副本，
     * 在单事务内把事件退回源日历 [oldRemoteHref] 并转为 `UPDATE(源日历, oldRemoteHref)`，同系列未阻塞兄弟一并迁回。
     */
    internal fun recoverMissingCleanupTarget(eventId: String, expectedOldHref: String, systemZone: ZoneId): Boolean = db.transaction { tx ->
        val event = tx.selectEventById(eventId) ?: return@transaction false
        if (event.deletedAtMs != null) return@transaction false
        val existing = tx.selectOutbox(eventId) ?: return@transaction false
        if (existing.opKind != OutboxOpKind.MOVE || !existing.isMoveCleanupOnly || existing.oldRemoteHref != expectedOldHref) {
            return@transaction false
        }
        val sourceCalId = existing.oldCalendarId ?: return@transaction false
        val sourceCal = tx.selectCalendarById(sourceCalId) ?: return@transaction false
        val now = clock()
        tx.exec(
            """UPDATE events SET calendar_id = ?, remote_href = ?, etag = ?, sync_status = 'MODIFIED_LOCAL',
                   conflict_remote_ics = NULL, conflict_remote_etag = NULL, conflict_remote_href = NULL, conflict_remote_deleted = 0,
                   last_error = NULL, updated_at_ms = ?
               WHERE id = ?""",
            sourceCalId, expectedOldHref, existing.oldEtag, now, eventId,
        )
        tx.clearPutSubmission(eventId)
        tx.writeOutbox(
            existing.copy(
                opKind = OutboxOpKind.UPDATE,
                targetCalendarId = sourceCalId,
                targetHref = expectedOldHref,
                oldCalendarId = null,
                oldRemoteHref = null,
                oldEtag = null,
                attemptCount = 0,
                lastError = null,
                nextAttemptAtMs = now,
            ),
        )
        tx.exec("UPDATE calendars SET ctag = NULL, sync_token = NULL WHERE id IN (?, ?)", sourceCalId, event.calendarId)
        val allPeers = tx.selectEvents(
            "calendar_id = ? AND uid = ? AND id != ? AND deleted_at_ms IS NULL",
            arrayOf(event.calendarId, event.uid, event.id), orderBy = "id",
        )
        val reserved = mutableSetOf(expectedOldHref)
        val moveBackPeers = mutableListOf<Event>()
        for (peer in allPeers) {
            val peerOutbox = tx.selectOutbox(peer.id)
            val peerCleanup = peerOutbox?.takeIf {
                it.opKind == OutboxOpKind.MOVE && it.isMoveCleanupOnly && it.oldCalendarId == sourceCalId && it.oldRemoteHref != null
            }
            if (peerCleanup != null) {
                val peerOldHref = checkNotNull(peerCleanup.oldRemoteHref)
                tx.exec(
                    """UPDATE events SET calendar_id = ?, remote_href = ?, etag = ?, sync_status = 'MODIFIED_LOCAL',
                           conflict_remote_ics = NULL, conflict_remote_etag = NULL, conflict_remote_href = NULL, conflict_remote_deleted = 0,
                           last_error = NULL, updated_at_ms = ?
                       WHERE id = ?""",
                    sourceCalId, peerOldHref, peerCleanup.oldEtag, now, peer.id,
                )
                tx.clearPutSubmission(peer.id)
                tx.writeOutbox(
                    peerCleanup.copy(
                        opKind = OutboxOpKind.UPDATE,
                        targetCalendarId = sourceCalId,
                        targetHref = peerOldHref,
                        oldCalendarId = null,
                        oldRemoteHref = null,
                        oldEtag = null,
                        attemptCount = 0,
                        lastError = null,
                        nextAttemptAtMs = now,
                    ),
                )
                if (peer.remoteHref != null && peer.remoteHref != peerOldHref) {
                    val tomb = peer.copy(
                        id = ids(), syncStatus = SyncStatus.DELETED_LOCAL, conflictRemoteIcs = null, conflictRemoteEtag = null,
                        conflictRemoteDeleted = false, lastError = null, deletedAtMs = now, createdAtMs = now, updatedAtMs = now,
                    )
                    tx.insertEvent(tomb)
                    val baseDelete = checkNotNull(outbox.merge(null, tomb, NewOp.Delete(tomb.remoteHref, tomb.etag), now))
                    tx.writeOutbox(baseDelete.copy(targetHref = peerOldHref))
                }
                reserved += peerOldHref
            } else if (peer.syncStatus != SyncStatus.CONFLICT && peer.syncStatus != SyncStatus.ERROR &&
                peerOutbox?.isMoveCleanupOnly != true
            ) {
                moveBackPeers += peer
            }
        }
        if (moveBackPeers.isNotEmpty()) {
            tx.moveDetachedExceptions(event, moveBackPeers, sourceCal, sourceCalId, now, systemZone, reservedHrefs = reserved)
        }
        true
    }

    /**
     * MOVE 步骤 2 已删掉源日历副本后复核发现目标副本已不在（他端删掉 / 顶替为异物）：两端皆无该事件，绝不能确认清理
     * （否则行会以指向空路径的 CLEAN 态留下、下一轮拉取时被当作远端删除而丢失）。在单事务内把行退回 `NEW_LOCAL`
     * （remote_href/etag 清空）并以 `CREATE(目标日历, [targetHref])` 入队；[pathOccupied] 为 true 表示目标路径已被异物占去，
     * 改用 `<uid>-<id>.ics` 避让。守卫与 [recoverMissingCleanupTarget] 相同：仅清理态 MOVE 且源路径未变才生效。
     */
    internal fun rescueTargetLostAfterSourceDeleted(
        eventId: String,
        expectedOldHref: String,
        targetHref: String,
        pathOccupied: Boolean,
    ): Boolean = db.transaction { tx ->
        val event = tx.selectEventById(eventId) ?: return@transaction false
        if (event.deletedAtMs != null) return@transaction false
        val existing = tx.selectOutbox(eventId) ?: return@transaction false
        if (existing.opKind != OutboxOpKind.MOVE || !existing.isMoveCleanupOnly || existing.oldRemoteHref != expectedOldHref) {
            return@transaction false
        }
        val href = if (pathOccupied) {
            fallbackPath(tx.selectCalendarById(event.calendarId) ?: return@transaction false, event)
        } else {
            targetHref
        }
        val now = clock()
        tx.exec(
            """UPDATE events SET remote_href = NULL, etag = NULL, sync_status = 'NEW_LOCAL',
                   conflict_remote_ics = NULL, conflict_remote_etag = NULL, conflict_remote_href = NULL, conflict_remote_deleted = 0,
                   last_error = NULL, updated_at_ms = ?
               WHERE id = ?""",
            now, eventId,
        )
        // 只转存确实发出过的提交（步骤 1 写在 targetHref 上的正文）作为重建基线；本地正文可能含未上传的编辑，对重建路径没有授权
        tx.rolloverSubmissionToBaseline(eventId)
        tx.exec("DELETE FROM sync_outbox WHERE event_id = ?", eventId)
        tx.exec("UPDATE calendars SET ctag = NULL, sync_token = NULL WHERE id = ?", event.calendarId)
        val refreshed = tx.selectEventById(eventId) ?: return@transaction false
        tx.applyOutbox(null, refreshed, NewOp.Create(event.calendarId, href), now)
        true
    }

    /** 检查仅清理态 MOVE 的源删除是否已在途被并发「还原远端版本」抢先切换回源日历 [expectedOldHref]（含还原后再改或移往新日历）。 */
    internal fun wasMoveStep2Preempted(eventId: String, expectedOldHref: String): Boolean = db.transaction { tx ->
        val event = tx.selectEventById(eventId) ?: return@transaction false
        tx.isMoveStep2Preempted(event, tx.selectOutbox(eventId), expectedOldHref)
    }

    /** 查询仍在等待源路径 [expectedOldHref] 的同 UID 还原后事件（尚未完成迁走或删掉，用于滞后墓碑二次探测前校对身份）。 */
    internal fun preemptedSourceOwner(uid: String, expectedOldHref: String): Event? = db.transaction { tx ->
        tx.selectEvents("uid = ? AND deleted_at_ms IS NULL", arrayOf(uid))
            .firstOrNull { row -> tx.isMoveStep2Preempted(row, tx.selectOutbox(row.id), expectedOldHref) }
    }

    /**
     * 本行处于「源端确认已被抢先」态（[isMoveStep2Preempted]）且服务器上仍有指向 [sourceHref] 的待探测备份墓碑
     * （已删除的备份行 + `DELETE` outbox，目标即 [sourceHref]）时返回该墓碑。
     * 推送阶段任何路径（`DELETE` 首次探测 / UPDATE / MOVE 失源）发现源路径已失，都必须先经本函数找到备份，
     * 再由引擎做备份核验与占位避让（`rescueWhenSourceLostBeforeBackupDelete`），绝不绕过核验直接回迁原路径。
     */
    internal fun preemptedBackupTombstone(eventId: String, sourceHref: String): Event? = db.transaction { tx ->
        val event = tx.selectEventById(eventId) ?: return@transaction null
        if (!tx.isMoveStep2Preempted(event, tx.selectOutbox(eventId), sourceHref)) return@transaction null
        tx.selectEvents("uid = ? AND deleted_at_ms IS NOT NULL", arrayOf(event.uid)).firstOrNull { cand ->
            val outboxEntry = tx.selectOutbox(cand.id)
            outboxEntry?.opKind == OutboxOpKind.DELETE && outboxEntry.targetHref == sourceHref
        }
    }

    /** 本行的全部重建基线（本行已知写过的其它远端正文），见 `recordRecreateBaseline`。 */
    internal fun recreateBaselines(eventId: String): List<RecreateBaseline> = db.transaction { tx -> tx.selectRecreateBaselines(eventId) }

    /** 当并发还原后的源端探测（GET）返回 503/断线无法定论时，给备份墓碑挂载探测门禁并记退避，避免提前删备份或丢弃原端清理义务。 */
    internal fun markPreemptedProbePending(
        eventId: String,
        expectedOldHref: String,
        backupHref: String,
        errorMessage: String,
        attemptCount: Int,
        nextAttemptAtMs: Long,
    ): Boolean = db.transaction { tx ->
        val owner = tx.selectEventById(eventId) ?: return@transaction false
        if (!tx.isMoveStep2Preempted(owner, tx.selectOutbox(eventId), expectedOldHref)) return@transaction false
        val tombstone = tx.selectEvents(
            "uid = ? AND remote_href = ? AND deleted_at_ms IS NOT NULL",
            arrayOf(owner.uid, backupHref),
        ).singleOrNull() ?: return@transaction false
        val tombOutbox = tx.selectOutbox(tombstone.id) ?: return@transaction false
        if (tombOutbox.opKind != OutboxOpKind.DELETE) return@transaction false
        tx.writeOutbox(
            tombOutbox.copy(
                targetHref = expectedOldHref,
                lastError = errorMessage,
                attemptCount = attemptCount,
                nextAttemptAtMs = nextAttemptAtMs,
            ),
        )
        true
    }

    /** 探测确认源资源仍健在或已被其它迁移处理完毕后，清除备份墓碑的探测门禁使其正常执行 DELETE。 */
    internal fun clearDeleteProbeGate(tombstoneId: String) = db.transaction { tx ->
        val event = tx.selectEventById(tombstoneId) ?: return@transaction
        if (event.deletedAtMs == null || event.syncStatus != SyncStatus.DELETED_LOCAL) return@transaction
        val tombOutbox = tx.selectOutbox(tombstoneId) ?: return@transaction
        if (tombOutbox.opKind == OutboxOpKind.DELETE && tombOutbox.targetHref != null) {
            tx.writeOutbox(tombOutbox.copy(targetHref = null))
        }
    }

    /**
     * 备份 DELETE 已删掉目标端副本，但 DELETE 后复查源端探测发现源资源已在其间被他人删去或顶替：
     * 绝不可直接确认清理（否则 Phase C 拉取会把本地唯一还原行删光）：删除已成事实的墓碑，并把源还原行立即转为
     * `NEW_LOCAL + CREATE`，让当前或下轮同步把事件重新上传到源路径；[pathOccupied] 为 true 表示源路径已被异物占去
     * （复查 200 但非本事件槽位），改用 `<uid>-<id>.ics` 避让重建，不再撞 412 落冲突。
     */
    internal fun rescueRestoredAfterBackupDeleted(
        ownerId: String,
        tombstoneId: String,
        probeHref: String,
        probeBody: String?,
        systemZone: ZoneId,
        pathOccupied: Boolean = false,
    ): Boolean = db.transaction { tx ->
        val tombstone = tx.selectEventById(tombstoneId)
        // 墓碑自己登记的提交正文须在删除墓碑行之前读取（只认这份已获确认的正文，见 [confirmedTombstoneBody]）
        val confirmedBackupBody = confirmedTombstoneBody(tx, tombstone)
        tx.exec("DELETE FROM events WHERE id = ?", tombstoneId)
        val owner = tx.selectEventById(ownerId) ?: return@transaction false
        if (owner.deletedAtMs != null) return@transaction false
        val now = clock()
        val ownerOutbox = tx.selectOutbox(ownerId)
        val inFlightMove = ownerOutbox?.takeIf { it.opKind == OutboxOpKind.MOVE && !it.isMoveCleanupOnly }
        val targetCalId = inFlightMove?.targetCalendarId ?: owner.calendarId
        val targetCalendar = tx.selectCalendarById(targetCalId) ?: return@transaction false
        // 占位避让只对实际被探测过的路径（[probeHref]）生效：在途已改往其它日历时保持其显式目标或默认路径（默认路径尚未探测，
        // 不能被源路径的占位结果套用而替用户改道）；行仍在源日历时目标即被探测的源路径
        val recreateHref: String = when {
            inFlightMove == null ->
                if (pathOccupied) fallbackPath(targetCalendar, owner) else probeHref
            inFlightMove.targetHref == null -> defaultPath(targetCalendar, owner)
            canonicalPathForCompare(inFlightMove.targetHref) == canonicalPathForCompare(probeHref) ->
                if (pathOccupied) fallbackPath(targetCalendar, owner) else inFlightMove.targetHref
            else -> inFlightMove.targetHref
        }
        // 只转存确实发出过的提交作为重建基线，不把可能含在途编辑的本地正文登记到重建路径上
        tx.rolloverSubmissionToBaseline(ownerId)
        tx.exec("DELETE FROM sync_outbox WHERE event_id = ?", ownerId)
        val keepDirty = owner.syncStatus == SyncStatus.MODIFIED_LOCAL || owner.syncStatus == SyncStatus.NEW_LOCAL
        val bodyToKeep = if (!keepDirty && probeBody != null && matchesRestorableSlot(owner, probeBody, systemZone)) {
            probeBody
        } else {
            owner.icalendarData
        }
        // 基线 = 本行最后已知的远端正文（源资源被删前的探测正文，或备份墓碑的正文），只登记在取得它的那条路径上（见 [recordKnownRemoteBaselines]）；
        // 重建路径（含本行专用备用路径）上有没有本行的旧写入，只看那条路径自己的提交记录，A / B 上的旧正文对它没有任何授权
        val knownRemote = probeBody?.takeIf { matchesRestorableSlot(owner, it, systemZone) }
            ?.let { body -> Pair(body, probeHref) }
            // 墓碑来源的已知正文只认墓碑自己登记的提交记录（[confirmedTombstoneBody]）：行正文可能夹着从未上传的编辑，缺记录时不登记任何基线
            ?: confirmedBackupBody?.let { body -> Pair(body, tombstone?.remoteHref) }
        if (knownRemote != null) {
            tx.recordKnownRemoteBaselines(ownerId, knownRemote.first, knownRemote.second)
        }
        if (bodyToKeep != owner.icalendarData) {
            tx.applyIndex(
                ownerId, bodyToKeep, owner.uid, now, systemZone,
                extraSet = ", remote_href = NULL, etag = NULL, sync_status = 'NEW_LOCAL', " +
                    "conflict_remote_ics = NULL, conflict_remote_etag = NULL, conflict_remote_href = NULL, conflict_remote_deleted = 0, last_error = NULL",
            )
        } else {
            tx.exec(
                """UPDATE events SET remote_href = NULL, etag = NULL, sync_status = 'NEW_LOCAL',
                       conflict_remote_ics = NULL, conflict_remote_etag = NULL, conflict_remote_href = NULL, conflict_remote_deleted = 0,
                       last_error = NULL, updated_at_ms = ?
                   WHERE id = ?""",
                now, ownerId,
            )
        }
        tx.exec("UPDATE calendars SET ctag = NULL, sync_token = NULL WHERE id = ?", targetCalId)
        val refreshed = tx.selectEventById(ownerId) ?: return@transaction false
        tx.applyOutbox(null, refreshed, NewOp.Create(targetCalId, recreateHref), now)
        true
    }

    /**
     * `CREATE` 的目标路径上若已住着本次提交的资源本体（前一轮 `PUT` 实际生效但响应丢失 / 被误判 412），则把它采纳为本行的远端副本：
     * 同一事务内把行绑到 [href]（`MODIFIED_LOCAL`，保留最新本地正文）并以 `UPDATE(目标日历, href)` 重新入队，由调用方当场用 `If-Match` 把本地最新内容覆盖上去。
     * 绝不把远端旧正文写回本地（那会吞掉 `PUT` 在途期间的并发本地编辑），也不走 `adoptSubmitted` 的 ERROR 路径。
     *
     * 守卫：行未删除、尚无远端 href、outbox 仍是同一目标日历的 `CREATE` 且目标路径就是 [href]（规范化比较），否则返回 null 表示放弃采纳、交回常规处理。
     * 调用方必须先按本行在这条路径上的证据确认远端是本行自己的版本（结果不明的提交或基线，`DefaultSyncEngine.ownVersionAt`）：
     * 仅凭 UID 身份、文件名或「正文恰好等于当前本地正文 / 本次提交」不得采纳（`DefaultSyncEngine.claimOwnFallbackResource`）。
     */
    internal fun adoptOwnFallbackResource(eventId: String, expectedTargetCalendarId: String, href: String, etag: String): Event? =
        db.transaction { tx ->
            val event = tx.selectEventById(eventId) ?: return@transaction null
            if (event.deletedAtMs != null || event.remoteHref != null) return@transaction null
            val existing = tx.selectOutbox(eventId) ?: return@transaction null
            if (existing.opKind != OutboxOpKind.CREATE || existing.targetCalendarId != expectedTargetCalendarId) return@transaction null
            if (!tx.sameResourcePath(expectedTargetCalendarId, existing.targetHref, href)) return@transaction null
            tx.evictStaleCleanAtHref(expectedTargetCalendarId, href, eventId)
            val now = clock()
            tx.exec(
                "UPDATE events SET remote_href = ?, etag = ?, sync_status = 'MODIFIED_LOCAL', last_error = NULL WHERE id = ?",
                href, etag, eventId,
            )
            tx.clearPutSubmission(eventId)
            tx.clearRecreateBaseline(eventId)
            tx.exec("DELETE FROM sync_outbox WHERE event_id = ?", eventId)
            tx.exec("UPDATE calendars SET ctag = NULL, sync_token = NULL WHERE id = ?", expectedTargetCalendarId)
            val refreshed = tx.selectEventById(eventId) ?: return@transaction null
            tx.applyOutbox(null, refreshed, NewOp.Update(expectedTargetCalendarId, href), now)
            refreshed
        }

    /**
     * MOVE 步骤 2（源日历 DELETE）成功后的原子确认：
     * 若在途 `DELETE` 期间用户已并发触发「还原远端版本」将事件还原回源日历 [expectedOldHref]（或在此基础上又改标题入队 UPDATE / 再移往第三日历 MOVE，且目标日历仍留有待删墓碑 [newHref]），
     * 则说明远端源资源已被本轮删除而目标副本 [newHref] 仍在：在同一事务内撤回该墓碑，改将本行以 `MOVE(目标副本 → 目标路径)` 重新入队（保留最新本地内容），
     * 下轮从目标日历备份迁往当前日历（源日历或第三日历），绝不把旧目标路径写回当前行或丢失唯一副本；否则走常规推送确认。
     *
     * [targetPathOccupied] 为 true 表示调用方已探测到源路径 [expectedOldHref] 被其它 UID 的资源占用：此时迁回 / 重建的目标改用本行专用备用路径
     * `<uid>-<id>.ics`，否则下轮步骤 1 的 `PUT If-None-Match: *` 必然 412 落 ERROR，而备份墓碑已被撤回，事件在服务器上再无落脚点。
     * 占位避让只对被探测的那条路径生效：在途已改往其它日历 / 其它路径（请求目标并非 [expectedOldHref]）时保持请求目标不变，不替用户改道。
     */
    internal fun acknowledgeMoveStep2(
        eventId: String,
        newEtag: String?,
        newHref: String?,
        expectedUpdatedAtMs: Long,
        expectedOldHref: String,
        targetPathOccupied: Boolean = false,
    ): Boolean = db.transaction { tx ->
        val event = tx.selectEventById(eventId) ?: return@transaction true
        val existing = tx.selectOutbox(eventId)
        if (tx.isMoveStep2Preempted(event, existing, expectedOldHref)) {
            val tombstone = if (newHref != null) {
                tx.selectEvents(
                    "uid = ? AND remote_href = ? AND deleted_at_ms IS NOT NULL",
                    arrayOf(event.uid, newHref),
                ).singleOrNull()
            } else null
            val now = clock()
            val targetCal = event.calendarId
            // 请求目标：行上已挂着的目标日历 MOVE 的显式路径；在途改往其它日历但尚无显式路径的 MOVE 保持其默认路径（`<uid>.ics`，尚未探测，
            // 不能被源路径的占位结果改写）；没有在途 MOVE（行仍在源日历）时即被探测的源路径 [expectedOldHref]
            val existingMove = existing?.takeIf { it.opKind == OutboxOpKind.MOVE && it.targetCalendarId == targetCal }
            val requestedHref: String = when {
                existingMove == null -> expectedOldHref
                existingMove.targetHref != null -> existingMove.targetHref
                else -> defaultPath(tx.selectCalendarById(targetCal) ?: return@transaction false, event)
            }
            val targetHref = if (targetPathOccupied && canonicalPathForCompare(requestedHref) == canonicalPathForCompare(expectedOldHref)) {
                tx.selectCalendarById(targetCal)?.let { fallbackPath(it, event) } ?: requestedHref
            } else {
                requestedHref
            }
            // 只转存确实发出过的提交作为重建基线，不把可能含在途编辑的本地正文登记到重建路径上
            tx.rolloverSubmissionToBaseline(eventId)
            if (tombstone != null && newHref != null) {
                val backupCal = tombstone.calendarId
                // 备份副本的已知正文记为基线（只登记在它住过的备份路径上）：迁回原路径时若已住着这份正文，步骤 1 的 412 才允许按整份资源对账后继续；
                // 在途改往第三日历的默认路径、以及本行专用备用路径对它没有授权——那些路径只认自己路径上的提交记录。
                // 已知正文同样只取墓碑自己登记的提交记录（[confirmedTombstoneBody]）：墓碑行正文可能夹着从未上传的编辑，缺记录时不登记
                val confirmedBackup = confirmedTombstoneBody(tx, tombstone)
                tx.selectCalendarById(targetCal)?.let { cal ->
                    if (confirmedBackup != null) {
                        tx.recordKnownRemoteBaselines(eventId, confirmedBackup, tombstone.remoteHref)
                    }
                }
                tx.exec("DELETE FROM events WHERE id = ?", tombstone.id)
                tx.exec(
                    "UPDATE events SET calendar_id = ?, remote_href = ?, etag = ?, sync_status = 'MODIFIED_LOCAL', conflict_remote_ics = NULL, conflict_remote_etag = NULL, conflict_remote_href = NULL, conflict_remote_deleted = 0, last_error = NULL, updated_at_ms = ? WHERE id = ?",
                    backupCal, newHref, newEtag ?: tombstone.etag, now, eventId,
                )
                val movedBack = tx.selectEventById(eventId) ?: return@transaction false
                tx.exec("UPDATE events SET calendar_id = ? WHERE id = ?", targetCal, eventId)
                tx.applyOutbox(null, movedBack, NewOp.Update(targetCal, targetHref), now)
            } else {
                tx.exec(
                    "UPDATE events SET remote_href = NULL, etag = NULL, sync_status = 'NEW_LOCAL', conflict_remote_ics = NULL, conflict_remote_etag = NULL, conflict_remote_href = NULL, conflict_remote_deleted = 0, last_error = NULL, updated_at_ms = ? WHERE id = ?",
                    now, eventId,
                )
                val recreated = tx.selectEventById(eventId) ?: return@transaction false
                tx.applyOutbox(null, recreated, NewOp.Create(targetCal, targetHref), now)
            }
            return@transaction false
        }
        tx.finishAcknowledgePushed(eventId, newEtag, newHref, expectedUpdatedAtMs)
    }

    /** 同日历 UPDATE 推送确认或 412 冲突落库前的原子目标校验：若已改派成跨日历 MOVE（如 A→C），绝不覆盖或清空新 MOVE。 */
    internal fun acknowledgeUpdateInFlight(
        eventId: String,
        expectedTargetCalendarId: String,
        newEtag: String?,
        newHref: String?,
        expectedUpdatedAtMs: Long,
    ): Boolean = db.transaction { tx ->
        val event = tx.selectEventById(eventId) ?: return@transaction true
        val existing = tx.selectOutbox(eventId)
        if (existing?.opKind == OutboxOpKind.MOVE && !existing.isMoveCleanupOnly) {
            if (newEtag != null && newHref != null && existing.oldRemoteHref == newHref) {
                tx.exec("UPDATE events SET etag = ? WHERE id = ?", newEtag, eventId)
                tx.writeOutbox(existing.copy(oldEtag = newEtag))
            }
            return@transaction false
        }
        if (existing?.opKind == OutboxOpKind.DELETE || existing?.targetCalendarId != expectedTargetCalendarId) {
            return@transaction false
        }
        tx.finishAcknowledgePushed(eventId, newEtag, newHref, expectedUpdatedAtMs)
    }

    /** 同日历 UPDATE 遇 412（远端分叉 / 远端已删）原子落 CONFLICT：若队列已在途切换为跨日历 MOVE，绝不覆写冲突并删掉新 MOVE。 */
    internal fun markUpdateConflictIfUnchanged(
        eventId: String,
        expectedTargetCalendarId: String,
        path: String,
        remoteUid: String?,
        remoteEtag: String?,
        remoteIcs: String?,
        deletedRemote: Boolean,
        systemZone: ZoneId,
    ): Boolean = db.transaction { tx ->
        val existing = tx.selectOutbox(eventId)
        if (existing == null || existing.opKind != OutboxOpKind.UPDATE || existing.targetCalendarId != expectedTargetCalendarId) {
            return@transaction false
        }
        val row = tx.selectEventById(eventId) ?: return@transaction false
        val now = clock()
        if (deletedRemote) {
            if (row.syncStatus == SyncStatus.CLEAN || row.syncStatus == SyncStatus.DELETED_LOCAL) {
                tx.exec("DELETE FROM events WHERE id = ?", row.id)
            } else {
                tx.exec(
                    "UPDATE events SET sync_status = 'CONFLICT', conflict_remote_deleted = 1, conflict_remote_ics = NULL, conflict_remote_etag = NULL, conflict_remote_href = NULL, updated_at_ms = ? WHERE id = ?",
                    now, row.id,
                )
            }
            tx.exec("DELETE FROM sync_outbox WHERE event_id = ?", eventId)
            return@transaction true
        }
        val ics = remoteIcs ?: return@transaction false
        val uid = remoteUid ?: row.uid
        tx.exec(
            """UPDATE events SET sync_status = 'CONFLICT', conflict_remote_ics = ?, conflict_remote_etag = ?, conflict_remote_href = ?,
                    conflict_remote_deleted = 0, remote_href = COALESCE(remote_href, ?), updated_at_ms = ?
               WHERE id = ?""",
            ics, remoteEtag, path, path, now, row.id,
        )
        tx.exec("DELETE FROM sync_outbox WHERE event_id = ?", eventId)
        // 若传入 UID 供日志/调用方核对
        icsEditor.index(ics, uid, systemZone)
        true
    }

    /**
     * PUT/DELETE 成功后的确认。仅当 `events.updated_at_ms == expectedUpdatedAtMs`（PUT 期间用户未再编辑）才置 CLEAN 并删除 outbox，返回 true；
     * 否则保持脏状态但更新 `remote_href/etag`，并按新远端位置重塑 outbox（CREATE→UPDATE/MOVE；DELETE→old_* 更新；清理态 MOVE→UPDATE），返回 false。
     * 传入 [expectedTargetCalendarId] 时在同一事务内校验目标未在途改派：改派时仅按 [directResponseEtag] 为旧路径落清理墓碑，不覆盖新日历行。
     * MOVE 请在步骤 1 后调用 [acknowledgeMoveStep1]，步骤 2 成功后再调用本方法或 [acknowledgeMoveStep2]。
     */
    fun acknowledgePushed(
        eventId: String,
        newEtag: String?,
        newHref: String?,
        expectedUpdatedAtMs: Long,
        expectedTargetCalendarId: String? = null,
        directResponseEtag: String? = newEtag,
    ): Boolean = db.transaction { tx ->
        tx.finishAcknowledgePushed(eventId, newEtag, newHref, expectedUpdatedAtMs, expectedTargetCalendarId, directResponseEtag)
    }

    private fun SqlTx.finishAcknowledgePushed(
        eventId: String,
        newEtag: String?,
        newHref: String?,
        expectedUpdatedAtMs: Long,
        expectedTargetCalendarId: String? = null,
        directResponseEtag: String? = newEtag,
    ): Boolean {
        val now = clock()
        val event = selectEventById(eventId)
        if (event == null) {
            if (expectedTargetCalendarId != null && newHref != null && directResponseEtag != null) {
                selectEvent("calendar_id = ? AND remote_href = ? AND deleted_at_ms IS NOT NULL", expectedTargetCalendarId, newHref)
                    ?.let { attachEtagToTombstone(it, directResponseEtag) }
            }
            return true
        }
        val existing = selectOutbox(eventId)
        if (expectedTargetCalendarId != null && existing?.opKind == OutboxOpKind.DELETE) {
            if (existing.targetCalendarId != expectedTargetCalendarId ||
                (newHref != null && existing.oldRemoteHref != null && newHref != existing.oldRemoteHref)
            ) {
                if (newHref != null) {
                    retireStaleUploadedTarget(event, expectedTargetCalendarId, newHref, directResponseEtag, now)
                }
                return false
            }
            val resolvedHref = newHref ?: event.remoteHref
            evictStaleCleanAtHref(event.calendarId, resolvedHref, eventId)
            exec("UPDATE events SET remote_href = ?, etag = ? WHERE id = ?", resolvedHref, directResponseEtag, eventId)
            writeOutbox(
                existing.copy(
                    oldRemoteHref = resolvedHref ?: existing.oldRemoteHref,
                    oldEtag = directResponseEtag,
                    attemptCount = 0, lastError = null, nextAttemptAtMs = now,
                ),
            )
            return false
        }
        if (expectedTargetCalendarId != null && (existing == null || existing.targetCalendarId != expectedTargetCalendarId)) {
            if (newHref != null) {
                retireStaleUploadedTarget(event, expectedTargetCalendarId, newHref, directResponseEtag, now)
            }
            return false
        }
        val resolvedHref = newHref ?: event.remoteHref
        // 写入目标 href 前淘汰该位置上过期的本地 CLEAN 行（如目标曾被其它已删占位资源占用且尚未拉取对账），避免撞 UNIQUE(calendar_id, remote_href)
        evictStaleCleanAtHref(event.calendarId, resolvedHref, eventId)
        // 校验值只跟着它所绑定的那份资源走：绑定路径不变时才允许沿用行上已有的 ETag；路径变了就必须用这次确认拿到的证据，没有就留空
        // （绝不把源路径 / 旧绑定的标签带到新路径上）
        exec(
            "UPDATE events SET remote_href = ?, etag = ? WHERE id = ?",
            resolvedHref, if (resolvedHref == null || resolvedHref == event.remoteHref) newEtag ?: event.etag else newEtag, eventId,
        )
        if (event.updatedAtMs == expectedUpdatedAtMs) {
            if (event.deletedAtMs != null || existing?.opKind == OutboxOpKind.DELETE) {
                // 远端 DELETE 成功（含 404/410）：本地行与 outbox 一起物理删除
                exec("DELETE FROM events WHERE id = ?", eventId)
                return true
            }
            exec("UPDATE events SET sync_status = 'CLEAN', last_error = NULL WHERE id = ?", eventId)
            clearSeriesRemovalGuards(eventId)
            clearPutSubmission(eventId)
            clearRecreateBaseline(eventId)
            if (existing != null) exec("DELETE FROM sync_outbox WHERE event_id = ?", eventId)
            return true
        }
        var status = event.syncStatus
        if (status == SyncStatus.NEW_LOCAL) status = SyncStatus.MODIFIED_LOCAL
        if (status == SyncStatus.CONFLICT || status == SyncStatus.ERROR) return false
        exec("UPDATE events SET sync_status = ? WHERE id = ?", status.storageKey, eventId)
        val updated = selectEventById(eventId) ?: return false
        val reshaped: OutboxEntry? = when {
            existing == null -> outbox.merge(null, updated, editOp(updated, updated.calendarId), now)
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
            writeOutbox(reshaped)
            // 获确认的那次提交此刻确实在服务器上：转存为它所在路径上的基线，下一轮条件 PUT 若因它而 412，才能认出是本行自己的写入并继续推送
            if (reshaped.opKind != OutboxOpKind.DELETE) rolloverSubmissionToBaseline(eventId) else clearPutSubmission(eventId)
        }
        return false
    }

    /**
     * MOVE 步骤 1（目标日历 PUT）成功：事件行的 `remote_href/etag` 切换到目标对象，outbox 降级为仅清理态 MOVE（`target_href = NULL`，只待 DELETE old_*）。
     * 若在途 PUT 期间用户已把事件删掉，转入 DELETE 确认；若改往其它日历（或回退到原日历），绝不把 B 路径写到 C 的行上，而是为已落盘的 `newHref` 记录待删墓碑，
     * 注意改往其它日历时只信任 [directResponseEtag]（PUT 201 自身响应头），不信任事后 PROPFIND 得到的 [newEtag]，以免误删其间覆盖同路径的异物。
     * [confirmedIcs] 为步骤 1 实际获确认的服务器正文（直接 PUT 时即发出的正文；经对账采纳时为被采纳的那份提交）：
     * 与 href / 版本一起写入提交记录，后续生成清理墓碑（[applyCleanupRestore]）与 412 对账都读这份确认记录，
     * 而不是第一次 PUT 的正文——第一次 PUT 503 后本地又有编辑时，两者并不相同。
     */
    fun acknowledgeMoveStep1(
        eventId: String,
        newEtag: String?,
        newHref: String?,
        uploadedVersion: Long? = null,
        expectedTargetCalendarId: String? = null,
        directResponseEtag: String? = newEtag,
        confirmedIcs: String? = null,
    ): Event = db.transaction { tx ->
        val event = tx.selectEventById(eventId) ?: throw IllegalArgumentException("事件不存在")
        val existing = tx.selectOutbox(eventId)
        // 步骤 1 实际获确认的正文：改往其它日历 / 在途删除时，为已落盘副本生成的墓碑也以它为准（而非可能在途编辑过的行正文）
        val confirmed = confirmedIcs?.let { PutSubmission(checkNotNull(newHref), it, uploadedVersion ?: event.updatedAtMs) }
        if (expectedTargetCalendarId != null && existing?.opKind == OutboxOpKind.DELETE) {
            if (newHref != null && existing.targetCalendarId != expectedTargetCalendarId) {
                tx.retireStaleUploadedTarget(event, expectedTargetCalendarId, newHref, directResponseEtag, clock(), confirmed)
            } else {
                tx.finishAcknowledgePushed(
                    eventId, directResponseEtag, newHref, uploadedVersion ?: event.updatedAtMs,
                    expectedTargetCalendarId = expectedTargetCalendarId, directResponseEtag = directResponseEtag,
                )
            }
            return@transaction tx.selectEventById(eventId) ?: event
        }
        if (expectedTargetCalendarId != null &&
            (existing == null || existing.opKind != OutboxOpKind.MOVE || existing.targetCalendarId != expectedTargetCalendarId)
        ) {
            if (newHref != null) {
                tx.retireStaleUploadedTarget(event, expectedTargetCalendarId, newHref, directResponseEtag, clock(), confirmed)
            }
            return@transaction tx.selectEventById(eventId) ?: event
        }
        val activeMove = existing ?: throw IllegalStateException("MOVE 不在待推送队列中")
        if (activeMove.opKind != OutboxOpKind.MOVE) throw IllegalStateException("outbox 当前不是 MOVE")
        val resolvedHref = newHref ?: event.remoteHref
        // 目标 href 上可能还留着此前拉取到的占位资源行（远端已删、其间未再拉取）：写入前淘汰，避免撞 UNIQUE(calendar_id, remote_href)
        tx.evictStaleCleanAtHref(event.calendarId, resolvedHref, eventId)
        // 校验值只跟着它所绑定的那份资源走：绑定路径不变时才允许沿用行上已有的 ETag；路径变了就必须用这次确认拿到的证据，没有就留空
        // （绝不把源路径 / 旧绑定的标签带到迁入路径上）
        tx.exec(
            "UPDATE events SET remote_href = ?, etag = ? WHERE id = ?",
            resolvedHref, if (resolvedHref == null || resolvedHref == event.remoteHref) newEtag ?: event.etag else newEtag, eventId,
        )
        tx.writeOutbox(activeMove.copy(targetHref = null, attemptCount = 0, lastError = null, nextAttemptAtMs = clock()))
        val confirmedVersion = uploadedVersion ?: event.updatedAtMs
        if (confirmedIcs != null) {
            // 步骤 1 获确认的正文与 href / 版本一起落为提交记录：这是服务器上此刻确实存在的那份，之后生成清理墓碑 / 对账只认它
            tx.exec(
                """INSERT INTO sync_put_submissions (event_id, href, icalendar_data, event_version) VALUES (?, ?, ?, ?)
                   ON CONFLICT(event_id) DO UPDATE SET
                       href = excluded.href, icalendar_data = excluded.icalendar_data, event_version = excluded.event_version, rejected = 0""",
                eventId, resolvedHref, confirmedIcs, confirmedVersion,
            )
        } else if (uploadedVersion != null) {
            tx.exec("UPDATE sync_put_submissions SET event_version = ? WHERE event_id = ?", uploadedVersion, eventId)
        }
        tx.selectEventById(eventId) ?: event
    }

    /** 在途 CREATE / MOVE PUT 返回成功后发现本地已转向其它日历：清理旧提交凭证，并为意外落盘的远端副本生成 `DELETED_LOCAL` 墓碑。 */
    internal fun retireInFlightUpload(
        eventId: String, uploadedCalendarId: String, uploadedHref: String, uploadedEtag: String?,
    ) = db.transaction { tx ->
        val event = tx.selectEventById(eventId) ?: return@transaction
        tx.retireStaleUploadedTarget(event, uploadedCalendarId, uploadedHref, uploadedEtag, clock())
    }

    private fun SqlTx.attachEtagToTombstone(tombstone: Event, uploadedEtag: String) {
        if (tombstone.etag != null) return
        exec("UPDATE events SET etag = ? WHERE id = ?", uploadedEtag, tombstone.id)
        selectOutbox(tombstone.id)?.let { existingDel ->
            writeOutbox(existingDel.copy(oldEtag = uploadedEtag))
        }
        clearPutSubmission(tombstone.id)
    }

    private fun SqlTx.retireStaleUploadedTarget(
        event: Event,
        uploadedCalendarId: String,
        uploadedHref: String,
        uploadedEtag: String?,
        now: Long,
        submission: PutSubmission? = null,
    ) {
        val effectiveSubmission = submission ?: selectPutSubmission(event.id)
        if (selectPutSubmission(event.id)?.href == uploadedHref) clearPutSubmission(event.id)
        if (event.calendarId == uploadedCalendarId && event.remoteHref == uploadedHref) return
        val alreadyQueued = selectEvent("calendar_id = ? AND remote_href = ? AND deleted_at_ms IS NOT NULL", uploadedCalendarId, uploadedHref)
        if (alreadyQueued != null) {
            if (uploadedEtag != null) attachEtagToTombstone(alreadyQueued, uploadedEtag)
            return
        }
        evictStaleCleanAtHref(uploadedCalendarId, uploadedHref, event.id)
        // 墓碑正文 = 该路径上实际落盘的那份（提交记录），而不是可能在 PUT 在途期间又被编辑过的行正文：无 ETag 的清理要靠它与服务器正文比对
        val tombstone = event.copy(
            id = ids(), calendarId = uploadedCalendarId, remoteHref = uploadedHref, etag = uploadedEtag,
            icalendarData = effectiveSubmission?.takeIf { it.href == uploadedHref }?.ics ?: event.icalendarData,
            syncStatus = SyncStatus.DELETED_LOCAL, conflictRemoteIcs = null, conflictRemoteEtag = null,
            conflictRemoteDeleted = false, lastError = null, deletedAtMs = now, createdAtMs = now, updatedAtMs = now,
        )
        insertEvent(tombstone)
        writeOutbox(checkNotNull(outbox.merge(null, tombstone, NewOp.Delete(uploadedHref, uploadedEtag), now)))
        if (uploadedEtag == null && effectiveSubmission != null) {
            exec(
                "INSERT OR IGNORE INTO sync_put_submissions (event_id, href, icalendar_data, event_version) VALUES (?, ?, ?, ?)",
                tombstone.id, uploadedHref, effectiveSubmission.ics, effectiveSubmission.eventVersion,
            )
        }
    }

    /**
     * 原子标记永久推送失败（可选条件校验当前 outbox 目标日历仍等于 [expectedTargetCalendarId]、操作类型仍等于 [expectedOpKind]）：
     * 若在途 PUT / GET 期间目标已改派到其它日历，或用户已把这次编辑改成删除 / 移动，同一事务内整笔放弃，
     * 绝不把旧目标的 403 错记到新日历、吃掉新入队的 DELETE，或删除新 MOVE 的 outbox。
     * [expectedEvent]（发起推送时读到的那一版行）不为 null 时还要求行此刻仍是这一版（`updated_at_ms` 与正文都相同）：
     * PUT 在途 / 补 GET 期间用户又保存了新版 ⇒ 旧响应作废，行保持 MODIFIED_LOCAL、较新的队列项原样保留，下一轮按新正文重推。
     * 带 [remoteIcs] 时快照三元组（正文 / ETag / 来源 href）整组替换，不与更早的快照拼接（新正文配旧 ETag 是假的「可还原版本」）。
     */
    internal fun markPermanentPushError(
        eventId: String,
        message: String,
        remoteIcs: String? = null,
        remoteEtag: String? = null,
        expectedTargetCalendarId: String? = null,
        remoteHref: String? = null,
        expectedOpKind: OutboxOpKind? = null,
        expectedEvent: Event? = null,
    ): Boolean = db.transaction { tx ->
        val event = tx.selectEventById(eventId) ?: return@transaction false
        if (expectedEvent != null &&
            (event.updatedAtMs != expectedEvent.updatedAtMs || event.icalendarData != expectedEvent.icalendarData)
        ) {
            return@transaction false
        }
        val queued = tx.selectOutbox(eventId)
        if (expectedTargetCalendarId != null && queued != null && queued.targetCalendarId != expectedTargetCalendarId) {
            return@transaction false
        }
        if (expectedOpKind != null && queued != null && queued.opKind != expectedOpKind) return@transaction false
        if (event.syncStatus == SyncStatus.CLEAN) throw IllegalStateException("CLEAN 事件不能标记为错误")
        // 出错后基线不再有采纳意义（行不再处于重建 / 回迁推送中），随错误一并清除
        tx.clearRecreateBaseline(eventId)
        if (remoteIcs != null) {
            tx.exec(
                """UPDATE events SET sync_status = 'ERROR', last_error = ?, conflict_remote_ics = ?,
                        conflict_remote_etag = ?, conflict_remote_href = ?, conflict_remote_deleted = 0, updated_at_ms = ?
                   WHERE id = ?""",
                message, remoteIcs, remoteEtag, remoteHref, clock(), eventId,
            )
        } else {
            tx.exec(
                """UPDATE events SET sync_status = 'ERROR', last_error = ?,
                        updated_at_ms = ?
                   WHERE id = ?""",
                message, clock(), eventId,
            )
        }
        if (queued?.opKind != OutboxOpKind.DELETE ||
            (queued.oldRemoteHref == event.remoteHref && queued.targetHref == null && tx.selectPutSubmission(event.id) == null)
        ) {
            tx.exec("DELETE FROM sync_outbox WHERE event_id = ?", eventId)
        }
        true
    }

    /** 推送失败且不可自动恢复（4xx）：ERROR + last_error；可附带远端版本供「还原远端」。[replaceSnapshot] 为 true 时即使传入 null 也覆盖清除旧快照。 */
    fun markError(
        eventId: String,
        message: String,
        remoteIcs: String? = null,
        remoteEtag: String? = null,
        replaceSnapshot: Boolean = false,
        remoteHref: String? = null,
    ) {
        db.transaction { tx ->
            val event = tx.selectEventById(eventId) ?: throw IllegalArgumentException("事件不存在")
            if (event.syncStatus == SyncStatus.CLEAN) throw IllegalStateException("CLEAN 事件不能标记为错误")
            if (replaceSnapshot || remoteIcs != null) {
                // 带新正文时快照三元组（正文 / ETag / 来源 href）整组写入，不与更早的快照拼接：新正文配旧 ETag 是假的「可还原版本」
                tx.exec(
                    """UPDATE events SET sync_status = 'ERROR', last_error = ?, conflict_remote_ics = ?,
                            conflict_remote_etag = ?, conflict_remote_href = ?, conflict_remote_deleted = 0, updated_at_ms = ?
                       WHERE id = ?""",
                    message, remoteIcs, remoteEtag, remoteHref, clock(), eventId,
                )
            } else {
                tx.exec(
                    """UPDATE events SET sync_status = 'ERROR', last_error = ?, updated_at_ms = ?
                       WHERE id = ?""",
                    message, clock(), eventId,
                )
            }
        }
    }

    internal fun markDeleteConflict(event: Event, path: String, remoteIcs: String, remoteEtag: String?, retainEntry: Boolean) {
        db.transaction { tx ->
            if (tx.selectEventById(event.id) != event) return@transaction
            markError(event.id, "远端已被修改，请选择强制删除或恢复", remoteIcs, remoteEtag, remoteHref = path)
            val queued = tx.selectOutbox(event.id) ?: return@transaction
            when {
                // 还原/退回生成的多副本备份墓碑：targetHref 存的是源端探测门禁路径，412 后绝不覆写或删掉该门禁
                tx.isRestoreProbeGate(event, queued) -> Unit
                retainEntry -> {
                    // 两步 MOVE 的两个对象可独立冲突。记录发生冲突的路径供显式恢复。
                    tx.writeOutbox(queued.copy(targetHref = path))
                }
                else -> tx.exec("DELETE FROM sync_outbox WHERE event_id = ?", event.id)
            }
        }
    }

    /**
     * 清除错误：回到 MODIFIED_LOCAL（`remote_href == null` 时 NEW_LOCAL；`deleted_at_ms` 非空时 DELETED_LOCAL），缺失的 outbox 重新入队
     * （步骤 1 失败的跨日历 MOVE 残留按 [failedMoveRetry] 以 MOVE 语义重新入队，见该方法说明）。
     */
    fun clearError(eventId: String): Event = db.transaction { tx ->
        val event = tx.selectEventById(eventId) ?: throw IllegalArgumentException("事件不存在")
        if (event.syncStatus != SyncStatus.ERROR) throw IllegalStateException("事件不处于错误状态")
        val now = clock()
        val status = when {
            event.deletedAtMs != null -> SyncStatus.DELETED_LOCAL
            event.remoteHref == null -> SyncStatus.NEW_LOCAL
            else -> SyncStatus.MODIFIED_LOCAL
        }
        tx.exec(
            """UPDATE events SET sync_status = ?, last_error = NULL,
                   conflict_remote_ics = NULL, conflict_remote_etag = NULL, conflict_remote_href = NULL, conflict_remote_deleted = 0,
                   updated_at_ms = ?
               WHERE id = ?""",
            status.storageKey, now, eventId,
        )
        val cleared = tx.selectEventById(eventId) ?: event
        val retainedOutbox = tx.selectOutbox(eventId)
        if (retainedOutbox == null) {
            tx.reenqueueCleared(cleared, status, now)
        } else {
            tx.writeOutbox(retainedOutbox.copy(attemptCount = 0, lastError = null, nextAttemptAtMs = now))
        }
        cleared
    }

    /** ERROR 行缺失的 outbox 重新入队：本地删除 → DELETE；步骤 1 失败的跨日历 MOVE 残留 → MOVE；其余 → 普通编辑 op（CREATE / UPDATE）。 */
    private fun SqlTx.reenqueueCleared(event: Event, status: SyncStatus, now: Long) {
        val retryMove = if (status == SyncStatus.DELETED_LOCAL) null else failedMoveRetry(event)
        if (retryMove != null) {
            applyOutbox(null, retryMove.first, retryMove.second, now)
            return
        }
        val newOp = if (status == SyncStatus.DELETED_LOCAL) NewOp.Delete(event.remoteHref, event.etag) else editOp(event, event.calendarId)
        applyOutbox(null, event, newOp, now)
    }

    /**
     * 步骤 1 失败（412 等）的跨日历 MOVE 残留：行已切到目标日历、`remote_href` 仍是源日历的资源，而 [sync_put_submissions] 记录着
     * 从未获确认的目标写入。障碍消除后重试必须重做步骤 1 而不是当作普通 UPDATE（那会以源资源的 etag 去 PUT 目标路径）：
     * 以「移动前」的事件视图（日历 = 源日历）合并 `Update(目标日历, 已提交路径)`，得到 MOVE(target = 行所在日历 / 已提交路径，
     * old_* = 源日历 / 源资源 / 源 etag)，步骤 1 成功后由引擎与等待中的兄弟行一起清理源资源。
     * 不满足残留特征（无提交记录 / 远端 href 已是目标 / 找不到源日历 / 本地删除）返回 null。
     */
    private fun SqlTx.failedMoveRetry(event: Event): Pair<Event, NewOp.Update>? {
        val submission = selectPutSubmissionRecord(event.id) ?: return null
        val sourceHref = event.remoteHref ?: return null
        if (sourceHref == submission.href) return null
        val source = selectCalendars().firstOrNull { calendarOwnsHref(it.remoteUrl, sourceHref) } ?: return null
        return event.copy(calendarId = source.id) to NewOp.Update(event.calendarId, submission.href)
    }

    /**
     * [applyLocalEdit] 的同日历编辑落在步骤 1 失败的跨日历 MOVE 残留上时的重试意图（与 [clearError] → [reenqueueCleared] 共用
     * [failedMoveRetry]）：行不换日历且 outbox 已空（引擎出队了失败的 MOVE）时，按 [failedMoveRetry] 复现同一 MOVE——返回「移动前」
     * 视图与指向已提交目标路径的 [NewOp.Update]，调用方以 `applyOutbox(null, …)` 合并即得
     * MOVE(target = 行所在日历 / 已提交路径，old_* = 源日历 / 源资源 / 源 etag)。
     * 换日历（ERROR 行已由 [requireMovableTarget] 拒绝）、outbox 仍在（排队 / 退避中的 MOVE 由 [editOp] 沿用目标路径）
     * 或不满足残留特征时返回 null。
     */
    private fun SqlTx.failedMoveRetryOp(old: Event, destCalendarId: String): Pair<Event, NewOp.Update>? {
        if (destCalendarId != old.calendarId || selectOutbox(old.id) != null) return null
        val (before, submitted) = failedMoveRetry(old) ?: return null
        return before to NewOp.Update(destCalendarId, submitted.href)
    }

    // ---------------------------------------------------------------------------------------------
    // 内部
    // ---------------------------------------------------------------------------------------------

    private fun SqlTx.requireEditableCalendar(calendarId: String) {
        val calendar = selectCalendarById(calendarId) ?: throw IllegalArgumentException("日历不存在")
        if (calendar.isReadonly) throw IllegalStateException("日历为只读")
    }

    /**
     * 换日历前置校验（任一失败即抛出，整笔事务回滚，主行 / 例外行 / outbox 均不变）：目标日历存在、非只读且未隐藏；
     * 以 [old] 为入口的同系列全家——[old] 本身与同日历、同 UID 的其余存活行（主行与分离 `RECURRENCE-ID` 例外行，不再只从主行单向
     * 查例外行）——任一行处于 CONFLICT / ERROR / 清理态 MOVE 均拒绝：从例外行入口换日历同样不得把出错 / 待清理的主行或兄弟留在原日历。
     * 清理态 MOVE（目标已写入、源资源待删）时拒绝：此时换日历不会对新目标 PUT、只会删旧资源，内容会遗留在中间日历；须先同步完成清理。
     * ERROR（典型为 MOVE 步骤 2 的源 `DELETE` 遇 412 且源资源已被远端修改：目标已写入、源资源仍在远端）时同样拒绝：行搬到新日历后
     * 不会再对源日历端做任何 PUT / DELETE，源端旧资源无人清理；须先在错误面板处理（清除错误重试、或放弃本地改动恢复远端）后再移动。
     * 目标日历存在同 UID 的待删墓碑行（如还原步骤 2 冲突时为目标端副本生成的 `DELETE` 尚未同步完成）时拒绝：此时搬回去会与待删副本
     * 撞路径，须等清理完成。同日历编辑不受影响（[update] / [move] 仅在目标 ≠ 当前日历时调用本方法）。
     * 返回目标日历与需随行迁移的同系列行（按 id 排序；[old] 为例外行时其中可含主行，主行保有 `<uid>.ics`）。
     */
    private fun SqlTx.requireMovableTarget(old: Event, destCalendarId: String): Pair<Calendar, List<Event>> {
        val target = selectCalendarById(destCalendarId) ?: throw IllegalArgumentException("日历不存在")
        if (target.isReadonly) throw IllegalStateException("日历为只读")
        if (!target.isVisible) throw IllegalStateException("日历已隐藏")
        val familyPeers = selectEvents(
            "calendar_id = ? AND uid = ? AND id != ? AND deleted_at_ms IS NULL",
            arrayOf(old.calendarId, old.uid, old.id), orderBy = "id",
        )
        val family = listOf(old) + familyPeers
        if (family.any { it.syncStatus == SyncStatus.CONFLICT }) throw IllegalStateException("事件存在未解决的冲突，不能更换日历")
        if (family.any { it.syncStatus == SyncStatus.ERROR }) throw IllegalStateException("事件存在未解决的同步错误，不能更换日历")
        if (family.any { selectOutbox(it.id)?.isMoveCleanupOnly == true }) {
            throw IllegalStateException(OutboxRepository.SOURCE_CLEANUP_PENDING)
        }
        val pendingTombstone = selectEvents("calendar_id = ? AND uid = ? AND deleted_at_ms IS NOT NULL", arrayOf(destCalendarId, old.uid))
        if (pendingTombstone.isNotEmpty()) throw IllegalStateException("目标日历有待删除的同名日程，请先同步完成清理")
        return target to familyPeers
    }

    /**
     * 同一事务内把同系列的其余行（分离 `RECURRENCE-ID` 例外行；从例外行入口换日历时还含主行）一并迁到目标日历：各行 ical 原文
     * （含其 VALARM）不变，只切换 `calendar_id`、做状态迁移并入队 outbox（从未上传 → CREATE；已上传 → MOVE，old_* 取自该行自身）。
     * 主行永远占用 `<uid>.ics`（[old] 为主行时由 [editOp] 预定、经 [reservedHrefs] 传入，[old] 为例外行时随行的主行在此放到该路径），
     * 例外行的目标 href 不与主行、入口行本次选定的路径、目标日历已有的同 UID 行或其他例外撞名：优先沿用该例外已排队（未清理态）
     * 且指向目标日历的 MOVE 目标路径；其次沿用其独立远端文件名（不等于 `<uid>.ics` 且未被占用）；否则用 `<uid>-<id>.ics`。
     */
    private fun SqlTx.moveDetachedExceptions(
        old: Event, detached: List<Event>, target: Calendar, destCalendarId: String, now: Long, systemZone: ZoneId,
        reservedHrefs: Set<String> = emptySet(),
    ) {
        if (detached.isEmpty()) return
        val prefix = calendarPath(target)
        val masterFileName = encodeFileName("${old.uid}.ics")
        val masterHref = prefix + masterFileName
        val masterNorm = canonicalPathForCompare(masterHref)
        // 已占用：入口行本次 editOp 选定的目标路径（含 [reservedHrefs] 调用方额外预留）、目标日历中已存活的同 UID 行、
        // 其它同 UID 行已排队且指向目标日历的 MOVE 目标；随行的 [detached] 行自身不算占用（其路径在此重新分配）
        val occupied = (reservedHrefs + familyOccupiedHrefs(old.uid, destCalendarId, excludeIds = (detached.map { it.id } + old.id).toSet()))
        val reservedNorm = occupied.mapNotNull(::canonicalPathForCompare).toSet()
        val reserveMasterSlot = (old.recurrenceId == null || detached.any { it.recurrenceId == null }) && masterNorm !in reservedNorm
        val usedNorm = ((if (reserveMasterSlot && masterNorm != null) setOf(masterNorm) else emptySet()) + reservedNorm).toMutableSet()
        for (d in detached) {
            val queuedTarget = selectOutbox(d.id)
                ?.takeIf { it.opKind == OutboxOpKind.MOVE && !it.isMoveCleanupOnly && it.targetCalendarId == destCalendarId }
                ?.targetHref
            val queuedNorm = canonicalPathForCompare(queuedTarget)
            val dMasterFile = encodeFileName("${d.uid}.ics")
            val ownFile = canonicalPathForCompare(d.remoteHref)?.substringAfterLast('/')
            val ownCandidate = ownFile?.let { prefix + it }
            val ownNorm = canonicalPathForCompare(ownCandidate)
            val href = when {
                // 从例外行入口共迁：只要 <uid>.ics 未被源端既有个例占用，随行主行保有 <uid>.ics；否则分配独立文件名避免撞 412
                d.recurrenceId == null && old.recurrenceId != null && masterNorm !in reservedNorm -> masterHref
                queuedTarget != null && queuedNorm !in usedNorm -> queuedTarget
                !ownFile.isNullOrBlank() && ownFile != dMasterFile && ownNorm !in usedNorm -> checkNotNull(ownCandidate)
                else -> prefix + encodeFileName("${d.uid}-${d.id}.ics")
            }
            canonicalPathForCompare(href)?.let(usedNorm::add)
            val op = if (d.remoteHref == null) NewOp.Create(destCalendarId, href) else NewOp.Update(destCalendarId, href)
            applyLocalEdit(d, d.icalendarData, now, systemZone, op, newCalendarId = destCalendarId)
        }
    }

    /**
     * 跨日历 / 从未上传时的目标路径：主行永远占用 `<uid>.ics`；分离例外行在同日历仍有存活主行时不得抢占主行文件名
     * （主行随后共迁或单独迁入时会与之撞路径），改用自身的独立远端文件名（非 `<uid>.ics`）或 `<uid>-<id>.ics`；
     * 自身文件名已被目标日历中的同 UID 存活行占用时同样退到 `<uid>-<id>.ics`。
     */
    private fun SqlTx.targetHrefForSeriesMember(old: Event, target: Calendar): String {
        val prefix = calendarPath(target)
        val masterFile = encodeFileName("${old.uid}.ics")
        val masterHref = prefix + masterFile
        if (old.recurrenceId == null) return masterHref
        val masterPresent = selectEvents(
            "calendar_id = ? AND uid = ? AND id != ? AND recurrence_id IS NULL AND deleted_at_ms IS NULL",
            arrayOf(old.calendarId, old.uid, old.id),
        ).isNotEmpty()
        if (!masterPresent) return masterHref
        val fallback = prefix + encodeFileName("${old.uid}-${old.id}.ics")
        val filename = canonicalPathForCompare(old.remoteHref)?.substringAfterLast('/')
        if (filename.isNullOrBlank() || filename == masterFile) return fallback
        val candidate = prefix + filename
        val candidateNorm = canonicalPathForCompare(candidate)
        val occupiedNorm = familyOccupiedHrefs(old.uid, target.id, excludeIds = setOf(old.id)).mapNotNull(::canonicalPathForCompare)
        return if (candidateNorm == null || candidateNorm !in occupiedNorm) candidate else fallback
    }

    /** 入口行本次编辑 / 移动已占用的目标路径（随行兄弟行不得再选同一文件名）。 */
    private fun NewOp.claimedHrefs(): Set<String> = when (this) {
        is NewOp.Update -> href
        is NewOp.Create -> href
        is NewOp.Delete -> null
    }?.let(::setOf) ?: emptySet()

    /**
     * 目标日历 [destCalendarId] 内已被同 UID 家族占用的目标路径：目标日历中存活同 UID 行的远端路径，以及其它同 UID 行
     * outbox 指向该日历的目标路径（已排队未完成的 MOVE / CREATE / UPDATE）；[excludeIds] 为本次正在共迁、路径即将重新分配的行。
     */
    private fun SqlTx.familyOccupiedHrefs(uid: String, destCalendarId: String, excludeIds: Set<String>): Set<String> {
        val family = selectEvents("uid = ? AND deleted_at_ms IS NULL", arrayOf(uid), orderBy = "id").filter { it.id !in excludeIds }
        val live = family.filter { it.calendarId == destCalendarId }.mapNotNull { it.remoteHref }
        val queued = family.mapNotNull { peer -> selectOutbox(peer.id)?.takeIf { it.targetCalendarId == destCalendarId }?.targetHref }
        return (live + queued).toSet()
    }

    /**
     * 从未上传的事件（或远端已删后重建）→ CREATE；同日历 → UPDATE(remote_href)；跨日历 → UPDATE(target href)。
     * 目标路径按系列成员分配（[targetHrefForSeriesMember]）：主行占用 `<uid>.ics`，仍有存活主行的分离例外行用独立文件名。
     *
     * 已排队跨日历 MOVE（尚未完成步骤 1）时事件行的 `calendar_id` 已切到目标日历，而 `remote_href` 仍是源日历的旧路径：
     * 此时同日历再编辑必须沿用 MOVE 的目标路径（[OutboxEntry.targetHref]），否则 [OutboxRepository.merge] 会把 `target_href`
     * 覆盖回源路径。清理态 MOVE（步骤 1 已完成）由 merge 保持 `target_href = NULL`，传入的 href 不参与。
     *
     * 步骤 1 失败的跨日历 MOVE 残留（outbox 已被引擎出队，见 [failedMoveRetry]）不能按这里的普通 UPDATE 入队：
     * [applyLocalEdit] 以 [failedMoveRetryOp] 的结果替代本方法的返回值。
     */
    private fun SqlTx.editOp(old: Event, targetCalendarId: String, existingOutbox: OutboxEntry? = selectOutbox(old.id)): NewOp {
        if (old.remoteHref == null || targetCalendarId != old.calendarId) {
            val calendar = selectCalendarById(targetCalendarId) ?: throw IllegalArgumentException("日历不存在")
            // 在途 CREATE（目标日历不变）沿用已排队的目标路径：引擎可能已为它改派备用路径（原路径被占时的救回重建 / 认领），
            // 同日历编辑若按默认规则重算回 `<uid>.ics`，不仅会撞回被占路径，还会给「服务器可能已持有唯一副本」的旧目标生成 DELETE 墓碑
            val queuedCreate = existingOutbox?.takeIf {
                it.opKind == OutboxOpKind.CREATE && it.targetCalendarId == targetCalendarId && it.targetHref != null
            }
            val href = queuedCreate?.targetHref ?: targetHrefForSeriesMember(old, calendar)
            return if (old.remoteHref == null && targetCalendarId == old.calendarId) NewOp.Create(targetCalendarId, href) else NewOp.Update(targetCalendarId, href)
        }
        val pendingMove = existingOutbox?.takeIf { it.opKind == OutboxOpKind.MOVE && !it.isMoveCleanupOnly }
        if (pendingMove != null) {
            val href = pendingMove.targetHref
                ?: calendarPath(selectCalendarById(targetCalendarId) ?: throw IllegalArgumentException("日历不存在")) + old.uid + ".ics"
            return NewOp.Update(targetCalendarId, href)
        }
        return NewOp.Update(targetCalendarId, old.remoteHref)
    }

    /**
     * 本地编辑落库：重写 ical + 索引列、状态迁移、outbox 合并。返回更新后的行（可能因合并清行而为 null）。
     *
     * 同日历编辑落在步骤 1 失败的跨日历 MOVE 残留上时（[failedMoveRetryOp] 非空），按残留行算出的 [newOp] 是指向源资源的普通 UPDATE，
     * 不能直接入队（会丢失移动意图，还会放行等待中的兄弟行去删除源日历端而拆散系列）：先清掉过期的 `sync_put_submissions`
     * （[OutboxRepository.beginPut] 是 INSERT OR IGNORE，留着会让下次同步继续对账失败那次的内容与时间戳），再以与 [clearError]
     * 重新入队完全一致的 MOVE 意图重建 outbox：MOVE(target = 行所在日历 / 已提交路径，old_* = 源日历 / 源资源 / 源 etag)。
     */
    private fun SqlTx.applyLocalEdit(
        old: Event, newIcs: String, now: Long, systemZone: ZoneId, newOp: NewOp, newCalendarId: String = old.calendarId,
    ): Event? {
        if (old.syncStatus == SyncStatus.DELETED_LOCAL) throw IllegalStateException("事件已删除")
        val conflict = old.syncStatus == SyncStatus.CONFLICT
        val retryMove = if (conflict) null else failedMoveRetryOp(old, newCalendarId)
        if (retryMove != null) clearPutSubmission(old.id)
        val status = when {
            conflict -> SyncStatus.CONFLICT
            old.syncStatus == SyncStatus.NEW_LOCAL -> SyncStatus.NEW_LOCAL
            old.remoteHref == null && newOp is NewOp.Create -> SyncStatus.NEW_LOCAL
            else -> SyncStatus.MODIFIED_LOCAL
        }
        val errorClause = if (conflict) "" else ", last_error = NULL, conflict_remote_ics = NULL, conflict_remote_etag = NULL, conflict_remote_href = NULL, conflict_remote_deleted = 0"
        applyIndex(old.id, newIcs, old.uid, now, systemZone, extraSet = ", calendar_id = ?, sync_status = ?$errorClause", extraArgs = arrayOf(newCalendarId, status.storageKey))
        if (!conflict) {
            if (retryMove != null) {
                applyOutbox(null, retryMove.first, retryMove.second, now)
            } else {
                applyOutbox(selectOutbox(old.id), old, newOp, now)
            }
        }
        return selectEventById(old.id)
    }

    /** 合并 outbox 并回写副作用：退化回 UPDATE 时恢复 `remote_href/etag` 为 MOVE 的 old_*；CREATE+DELETE 抵消时事件行一并删除；改目标时接管未确认的旧提交。 */
    private fun SqlTx.applyOutbox(existing: OutboxEntry?, old: Event, newOp: NewOp, now: Long) {
        if (existing == null && old.syncStatus == SyncStatus.CLEAN && old.remoteHref != null) {
            // 编辑基线：已同步的行第一次产生本地改动时，记下它在这个路径上确认过的远端正文——行上没有强 ETag 可作条件时，
            // 只有远端仍是这份已知正文（其间没有他端改动）才允许用 GET 自带的强 ETag 条件写入
            recordRecreateBaseline(old.id, old.remoteHref, old.icalendarData)
        }
        val previousMove = existing?.takeIf { it.opKind == OutboxOpKind.MOVE }
        val priorPut = if (existing != null && !existing.isMoveCleanupOnly &&
            (existing.opKind == OutboxOpKind.CREATE || existing.opKind == OutboxOpKind.MOVE)
        ) selectPutSubmissionRecord(old.id) else null
        val merged = outbox.merge(existing, old, newOp, now)
        if (existing != null && !existing.isMoveCleanupOnly && existing.targetHref != null &&
            (merged == null || merged.targetCalendarId != existing.targetCalendarId)
        ) {
            exec("UPDATE calendars SET ctag = NULL, sync_token = NULL WHERE id = ?", existing.targetCalendarId)
        }
        if (priorPut != null && existing != null &&
            (merged == null || (merged.opKind != OutboxOpKind.DELETE &&
                (merged.targetCalendarId != existing.targetCalendarId || merged.targetHref != existing.targetHref)))
        ) {
            retireStaleUploadedTarget(old, existing.targetCalendarId, priorPut.href, uploadedEtag = null, now = now, submission = priorPut)
        }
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

    /** 还原后行的绑定（路径与日历）及沿用的 outbox；不可还原的状态按 [restoreRemote] 的规则抛 [IllegalStateException]。 */
    private class RestoreTarget(
        val remoteHref: String?,
        val calendarId: String,
        val cleanupMove: OutboxEntry?,
        val queued: OutboxEntry?,
        val failedDeletePath: String?,
        val failedMoveTarget: Boolean,
    )

    private fun SqlTx.restoreTarget(old: Event, systemZone: ZoneId): RestoreTarget {
        if (old.syncStatus == SyncStatus.CONFLICT && old.conflictRemoteDeleted) {
            // 「远端已删除」的还原是物理删除本行，不绑定任何路径
            return RestoreTarget(null, old.calendarId, null, null, null, false)
        }
        val remoteIcs = old.conflictRemoteIcs ?: throw IllegalStateException("没有可还原的远端版本")
        if (failedMoveRetry(old) != null && !snapshotIsBoundResource(old) && !snapshotIsFailedMoveTarget(old)) {
            throw IllegalStateException("迁移尚未完成目标写入，不能直接还原远端版本")
        }
        val existingOutbox = selectOutbox(old.id)
        // 同 [canRestoreRemoteVersion]：outbox 已空 + 行已绑定 + 提交记录停在绑定路径时，只有来源 href 确属绑定路径的快照才可还原
        val failedMoveTarget = snapshotIsFailedMoveTarget(old)
        val unconfirmedAtBoundHref = existingOutbox == null && old.deletedAtMs == null && old.remoteHref != null &&
            selectPutSubmission(old.id)?.href == old.remoteHref && !failedMoveTarget
        if (unconfirmedAtBoundHref && canonicalPathForCompare(old.conflictRemoteHref) != canonicalPathForCompare(old.remoteHref)) {
            throw IllegalStateException("原日历清理记录已丢失，不能直接将原日历版本还原到当前日历")
        }
        if (!restorableSlot(old, remoteIcs, systemZone)) {
            throw IllegalStateException("没有可还原的远端版本")
        }

        val cleanupMove = existingOutbox?.takeIf { it.opKind == OutboxOpKind.MOVE && it.isMoveCleanupOnly }
        val queued = existingOutbox?.takeIf { it.opKind == OutboxOpKind.DELETE }
        val failedDeletePath = if (isRestoreProbeGate(old, queued)) null else queued?.targetHref
        // 从未获确认远端路径的 ERROR 行（备用路径上的 CREATE 认领 / 认领后的 UPDATE 被 412 / 403 拒绝）：可还原快照取自本行最后一次
        // 提交的路径，还原后必须把行绑回这条路径；否则落成 remote_href = NULL 的 CLEAN，下一次编辑会被当作从未上传的 CREATE
        // 重新指向早已被异物占住的默认路径
        val unconfirmedHref = if (old.syncStatus == SyncStatus.ERROR && old.remoteHref == null) selectPutSubmissionRecord(old.id)?.href else null
        val remoteHref = cleanupMove?.oldRemoteHref ?: failedDeletePath ?: (if (failedMoveTarget) old.conflictRemoteHref else null) ?: old.remoteHref ?: unconfirmedHref
        val calendarId = when {
            cleanupMove != null -> cleanupMove.oldCalendarId ?: old.calendarId
            failedDeletePath != null && canonicalPathForCompare(remoteHref) == canonicalPathForCompare(queued?.oldRemoteHref) -> queued!!.targetCalendarId
            // 步骤 1 被拒的 MOVE 残留（行已改派到目标日历、remote_href 与快照来源都仍是源日历上的资源）：还原后行回到该资源所在的日历，
            // 不能把源日历资源的正文安到目标日历头上（目标日历上住着的是分叉的另一份资源）
            old.syncStatus == SyncStatus.ERROR && snapshotIsBoundResource(old) ->
                selectCalendars().firstOrNull { calendarOwnsHref(it.remoteUrl, old.remoteHref ?: "") }?.id ?: old.calendarId
            else -> old.calendarId
        }
        return RestoreTarget(remoteHref, calendarId, cleanupMove, queued, failedDeletePath, failedMoveTarget)
    }

    /**
     * [calendarId] 内绑定在 [href] 上的占位行（不属于 [ownerId]）；[href] 为空时没有占位。
     * 先找字面路径上的行；没有时，同一日历里只有一条行绑在等价路径上（含百分号编码不同的别名）才算同一条远端资源的占位——
     * 多条行各占一种写法时它们是服务器眼里不同的资源，互不为对方的占位（见 [SqlTx.selectEquivalentByHref]）。
     */
    private fun SqlTx.occupantAt(calendarId: String, href: String?, ownerId: String): Event? {
        if (href == null) return null
        val sharing = selectEvents("calendar_id = ? AND id != ?", arrayOf(calendarId, ownerId))
            .filter { canonicalPathForCompare(it.remoteHref) == canonicalPathForCompare(href) }
        val literal = sharing.firstOrNull { it.remoteHref == href }
        // 服务器已证明在这条路径上区分多种等价写法（[isSharedPath]）：另一种写法上是它眼里另一份独立资源，不是这条路径的占位
        return if (literal != null || isSharedPath(calendarId, href)) literal else sharing.singleOrNull()
    }

    /** 还原落库前的事务内复核：目标路径上的占位行只能是 `CLEAN` 且与快照同一版本的过期重复，否则原地保留并拒绝还原。 */
    private fun SqlTx.requireRestorableOccupant(occupant: Event?, remoteIcs: String, remoteEtag: String?) {
        if (occupant == null) return
        if (occupant.syncStatus == SyncStatus.CLEAN && sameRestoredVersion(occupant, remoteIcs, remoteEtag)) return
        throw IllegalStateException(
            if (occupant.syncStatus == SyncStatus.CLEAN) "目标路径上的日程已有更新的版本，不能直接还原过期的远端版本" else "目标路径上已有待处理的日程，不能直接还原远端版本",
        )
    }

    /**
     * 占位行与快照是否同一版本：两边都是**强** ETag 且令牌相同（忽略引号），或整份正文（规范化行尾后）相同。
     * 正文相同就是同一份表示：强标签可能因服务器重新保存 / 换了标签算法而不同，不构成版本差异，不能据此把同一版本的 CLEAN 占位行
     * 当成「更新的版本」挡住还原入口。任一边缺 ETag 或是弱校验（`W/"…"` 只声称语义等价，弱标签的不透明值与强标签相同不代表是同一份正文）
     * 时只能比整份正文。
     */
    private fun sameRestoredVersion(occupant: Event, remoteIcs: String, remoteEtag: String?): Boolean {
        val a = storedStrongToken(occupant.etag)
        val b = storedStrongToken(remoteEtag)
        if (a != null && b != null && a == b) return true
        return normalizedBody(occupant.icalendarData) == normalizedBody(remoteIcs)
    }

    // 缺 ETag 时按正文比对：GET 与 REPORT 返回的行尾（CRLF / LF）可能不同，不构成版本差异
    private fun normalizedBody(ics: String): String = ics.replace("\r\n", "\n").trim()

    /**
     * 落库 ETag 的强弱判定：弱校验落库后保留原文 `W/"…"`，强校验落库后是裸令牌——令牌本身可能以 `W/` 开头（如 `"W/W/"`），只有 `W/"…"` 才是弱校验。
     * 结论须与 `EtagNormalizer.isWeak` 对同一书写形式一致（`EventRepositoryTest` 做对照）；这里不引用 caldav 包，storage 是比它更低的层。
     */
    private fun storedEtagIsWeak(raw: String): Boolean {
        val t = raw.trim()
        if (!t.startsWith("W/") && !t.startsWith("w/")) return false
        val rest = t.substring(2).trim()
        return rest.length >= 2 && rest.startsWith("\"") && rest.endsWith("\"")
    }

    /** 落库 ETag 的强令牌（去引号）；弱校验或空值返回 null。 */
    private fun storedStrongToken(raw: String?): String? {
        val t = raw?.trim() ?: return null
        if (t.isEmpty() || storedEtagIsWeak(t)) return null
        return t.removeSurrounding("\"").ifEmpty { null }
    }

    /**
     * 还原的占位核对（[canRestoreRemoteVersion] 与 [restoreRemoteVersion] 共用）：目标路径上已有带待办 / 冲突 / 错误的行 ⇒ 拒绝还原并原地保留；
     * 已有 CLEAN 但与快照不同版本的行 ⇒ 快照已过期，先把它刷新成占位行版本（本事务立即提交，面板随后展示的就是最新已知版本）再拒绝，
     * 用户确认后再点一次即可还原这份新版本。无法确定还原目标的状态交由 [restoreRemote] 的原规则处理，这里不拦截。
     */
    private fun occupantBlocksRestore(eventId: String): Boolean = db.transaction { tx ->
        val old = tx.selectEventById(eventId) ?: return@transaction false
        tx.occupantBlocksRestore(old, zoneProvider())
    }

    /**
     * 事务内的占位核对（[occupantBlocksRestore] 与 [restoreChecked] 共用）：对事务内读到的行 [old] 判断。
     * 快照过期时在本事务内刷新快照并返回 true（调用方若在事务外拒绝还原，刷新随本事务提交）。
     */
    private fun SqlTx.occupantBlocksRestore(old: Event, systemZone: ZoneId): Boolean {
        val remoteIcs = old.conflictRemoteIcs ?: return false
        // 还原目标无法确定的状态（[restoreTarget] 抛 [IllegalStateException]）交由 [restoreRemote] 自己报错，这里不拦截
        val target = try {
            restoreTarget(old, systemZone)
        } catch (e: IllegalStateException) {
            return false
        }
        val occupant = occupantAt(target.calendarId, target.remoteHref, old.id) ?: return false
        // 与快照同一版本的 CLEAN 占位行是过期重复（还原事务会淘汰它），不拦截
        if (occupant.syncStatus != SyncStatus.CLEAN) return true
        if (sameRestoredVersion(occupant, remoteIcs, old.conflictRemoteEtag)) return false
        exec(
            "UPDATE events SET conflict_remote_ics = ?, conflict_remote_etag = ?, conflict_remote_href = ?, conflict_remote_deleted = 0 WHERE id = ?",
            occupant.icalendarData, occupant.etag, occupant.remoteHref, old.id,
        )
        return true
    }

    /**
     * 以远端版本覆盖本地（ERROR / CONFLICT 行），之后 CLEAN、清空 conflict_* 与 last_error、移除 outbox：
     * - `CONFLICT && conflict_remote_deleted` ⇒ 物理删除（返回 null）。
     * - 步骤 1 失败的跨日历 MOVE 残留（[failedMoveRetry] 非空：目标写入从未获确认）⇒ 拒绝还原：此时 `conflict_remote_*` 来自目标路径上的
     *   异物或旧内容，行仍代表源日历资源，不能据此改写。
     * - 只接受与本地行同 UID 的远端资源，绝不降级取其它 UID（防止目标路径上的异物劫持本地行身份）。
     * - outbox 为仅清理态 MOVE（步骤 2 的源 `DELETE` 遇 412：`conflict_remote_*` 来自源日历，`remote_href` 是步骤 1 已写入目标日历的副本）⇒
     *   行还原回源日历 / `old_remote_href` / 远端 ETag / 远端 ICS，并为目标日历上的副本插入 `DELETED_LOCAL` 墓碑 + `DELETE` outbox
     *   （本地立刻不可见，下次同步删除远端副本；墓碑清理完成前 [requireMovableTarget] 拒绝再搬回目标日历）。
     * - 其余：按既有 DELETE outbox 的目标路径或行当前 href 还原。
     * - 还原目标路径（按等价路径比对）上已有别的占位行（[occupantAt]）：带待办 / 冲突 / 错误的行，或 CLEAN 但与快照不是同一版本
     *   （[sameRestoredVersion]）⇒ 拒绝并原地保留；只有同一版本的 CLEAN 行是过期重复，由后续写入淘汰（[evictStaleCleanAtHref]）。
     */
    private fun SqlTx.restoreRemote(old: Event, now: Long, systemZone: ZoneId): Event? {
        if (old.syncStatus == SyncStatus.CONFLICT && old.conflictRemoteDeleted) {
            exec("DELETE FROM events WHERE id = ?", old.id)
            exec("UPDATE calendars SET ctag = NULL, sync_token = NULL WHERE id = ?", old.calendarId)
            return null
        }
        val remoteIcs = old.conflictRemoteIcs
            ?: throw IllegalStateException("没有可还原的远端版本")
        if (failedMoveRetry(old) != null && !snapshotIsBoundResource(old) && !snapshotIsFailedMoveTarget(old)) {
            throw IllegalStateException("迁移尚未完成目标写入，不能直接还原远端版本")
        }
        val target = restoreTarget(old, systemZone)
        // 还原目标路径（按等价路径比对，含百分号编码不同的别名）上已有占位行时：带待办 / 冲突 / 错误的行原地保留（否则撞 UNIQUE 或吞掉别行的
        // 未决修改）；CLEAN 但已是另一版本（阶段 C 在快照之后又拉到同一路径上的新版）时，过期的快照不能淘汰本地唯一的新版——服务器随后删掉它
        // 时新版彻底丢失。过期快照的刷新由 [occupantBlocksRestore] 在独立事务里完成，这里只拒绝
        // 预检（[occupantBlocksRestore]）之后、本事务之前，占位行可能又被编辑：这里按同一口径复核
        requireRestorableOccupant(occupantAt(target.calendarId, target.remoteHref, old.id), remoteIcs, old.conflictRemoteEtag)
        val cleanupMove = target.cleanupMove
        val queued = target.queued
        val failedDeletePath = target.failedDeletePath
        val failedMoveTarget = target.failedMoveTarget
        val remoteHref = target.remoteHref
        val calendarId = target.calendarId
        val cleanupPeers = mutableListOf<Pair<Event, OutboxEntry>>()
        val moveBackPeers = mutableListOf<Event>()
        if ((cleanupMove != null || failedDeletePath != null) && calendarId != old.calendarId) {
            val peers = selectEvents(
                "calendar_id = ? AND uid = ? AND id != ? AND deleted_at_ms IS NULL",
                arrayOf(old.calendarId, old.uid, old.id), orderBy = "id",
            )
            for (peer in peers) {
                val peerOutbox = selectOutbox(peer.id)
                val sameSourceCleanup = peerOutbox?.takeIf {
                    it.opKind == OutboxOpKind.MOVE && it.isMoveCleanupOnly && it.oldCalendarId == calendarId && it.oldRemoteHref != null
                }
                if (sameSourceCleanup != null) {
                    val peerValid = when (peer.syncStatus) {
                        SyncStatus.ERROR -> peer.conflictRemoteIcs?.let { ics ->
                            matchesRestorableSlot(peer, ics, systemZone)
                        } == true
                        SyncStatus.MODIFIED_LOCAL -> true
                        else -> false
                    }
                    if (!peerValid) throw IllegalStateException("同系列其他日程存在未解决的冲突、错误或待清理状态，不能直接还原")
                    cleanupPeers += peer to sameSourceCleanup
                } else {
                    if (peer.syncStatus == SyncStatus.CONFLICT || peer.syncStatus == SyncStatus.ERROR || peerOutbox?.isMoveCleanupOnly == true) {
                        throw IllegalStateException("同系列其他日程存在未解决的冲突、错误或待清理状态，不能直接还原")
                    }
                    moveBackPeers += peer
                }
            }
        }
        val sourceCal = if (moveBackPeers.isNotEmpty()) selectCalendarById(calendarId) else null
        fun applyCleanupRestore(row: Event, rowIcs: String, rowEtag: String?, rowHref: String?, rowCalId: String, createBackupTombstone: Boolean) {
            // 只淘汰这里核验过的那一行占位（CLEAN 且与快照同一版本的过期重复）：等价路径上的其它行可能是服务器眼里另一份独立资源，
            // 路径身份一经多行共存即不得互认；预检之后占位行若又被编辑（不再 CLEAN）同样拒绝
            occupantAt(rowCalId, rowHref, row.id)?.let { occupant ->
                requireRestorableOccupant(occupant, rowIcs, rowEtag)
                exec("DELETE FROM events WHERE id = ?", occupant.id)
            }
            applyIndex(
                row.id, rowIcs, row.uid, now, systemZone,
                extraSet = ", uid = ?, etag = ?, remote_href = ?, calendar_id = ?, sync_status = 'CLEAN', " +
                    "conflict_remote_ics = NULL, conflict_remote_etag = NULL, conflict_remote_href = NULL, conflict_remote_deleted = 0, last_error = NULL, deleted_at_ms = NULL",
                row.uid, rowEtag, rowHref, rowCalId,
            )
            clearSeriesRemovalGuards(row.id)
            // 行接受了远端版本并转 CLEAN：恢复基线只对「产生它的那次未决推送」有意义，此后远端再回到某份旧基线也不是本行该自动重推的版本
            clearRecreateBaseline(row.id)
            // 墓碑代表「备份副本上最后一次获确认的远端正文」：行上若还挂着步骤 1 之后、源 DELETE 在途期间的本地编辑，行正文从未到过备份副本，
            // 不能充当它的已知正文——否则他端恰好把备份副本改成同样正文时，下轮核验会误判「备份未变」、采纳新 ETag 删掉尚未迁移的远端修改。
            // 已知正文只取该行在备份副本上最后一次提交（须在清空提交记录之前读取）；缺提交记录时墓碑行正文仅为展示用途，
            // 不构成任何删除授权（[DefaultSyncEngine.pushDelete] 与源端失联救援都只认墓碑自己登记的提交记录）
            val knownBackup = selectPutSubmission(row.id)
                ?.takeIf { canonicalPathForCompare(it.href) == canonicalPathForCompare(row.remoteHref) }
            val knownBackupIcs = knownBackup?.ics
            clearPutSubmission(row.id)
            exec("DELETE FROM sync_outbox WHERE event_id = ?", row.id)
            if (createBackupTombstone && row.remoteHref != null && rowHref != null &&
                canonicalPathForCompare(row.remoteHref) != canonicalPathForCompare(rowHref)
            ) {
                val tombstone = row.copy(
                    id = ids(), icalendarData = knownBackupIcs ?: row.icalendarData,
                    syncStatus = SyncStatus.DELETED_LOCAL, conflictRemoteIcs = null, conflictRemoteEtag = null,
                    conflictRemoteDeleted = false, lastError = null, deletedAtMs = now, createdAtMs = now, updatedAtMs = now,
                )
                insertEvent(tombstone)
                if (knownBackupIcs != null && knownBackupIcs != row.icalendarData) applyIndex(tombstone.id, knownBackupIcs, row.uid, now, systemZone)
                // 备份副本上最后一次获确认的正文登记为墓碑自己的提交记录：删备份前的核验只认它，行正文（可能夹着从未上传的编辑）不再参与授权
                if (knownBackup != null) {
                    exec(
                        "INSERT INTO sync_put_submissions (event_id, href, icalendar_data, event_version) VALUES (?, ?, ?, ?)",
                        tombstone.id, tombstone.remoteHref, knownBackup.ics, knownBackup.eventVersion,
                    )
                }
                val baseDelete = checkNotNull(outbox.merge(null, tombstone, NewOp.Delete(tombstone.remoteHref, tombstone.etag), now))
                // 所有从清理态还原并在原目标日历生成的备份墓碑都挂载源端探测门禁：
                // 缓存快照只能证明冲突发生时源端还在，下轮删备份前仍必须 GET 核验源端未在其间被他人删掉。
                writeOutbox(baseDelete.copy(targetHref = rowHref))
            }
        }
        applyCleanupRestore(old, remoteIcs, old.conflictRemoteEtag, remoteHref, calendarId, cleanupMove != null || failedDeletePath != null)
        // 清空目标日历的增量标记：避免还原缓存快照后，下次普通同步因先前拉取推进过 CTag/sync-token 而长期显示过期或已删源资源
        exec("UPDATE calendars SET ctag = NULL, sync_token = NULL WHERE id = ?", calendarId)
        val reserved = mutableSetOf<String>()
        remoteHref?.let(reserved::add)
        for ((peer, peerCleanup) in cleanupPeers) {
            val peerIcs = peer.conflictRemoteIcs ?: peer.icalendarData
            // 无远端快照的清理态兄弟（MODIFIED_LOCAL 在途改过标题但尚未写回 A）：etag 必须置 NULL（且已清空源日历游标），
            // 绝不把 B 改过的内容与 A 旧 ETag 拼成 CLEAN 短路后续拉取，下轮同步会按无 ETag 覆盖回 A 端真本
            val peerEtag = if (peer.conflictRemoteIcs != null) peer.conflictRemoteEtag else null
            val peerHref = peerCleanup.oldRemoteHref ?: peer.remoteHref
            applyCleanupRestore(peer, peerIcs, peerEtag, peerHref, calendarId, true)
            peerHref?.let(reserved::add)
        }
        if (sourceCal != null && moveBackPeers.isNotEmpty()) {
            // 主行或同系列成员已退回源日历，留在中间日历的其余兄弟同步回迁至源日历，避免系列撕裂在两个日历
            moveDetachedExceptions(old, moveBackPeers, sourceCal, calendarId, now, systemZone, reservedHrefs = reserved)
        }
        return selectEventById(old.id)
    }

    /**
     * 写入目标 href 前淘汰该位置上过期的本地 `CLEAN` 行：目标路径曾被拉取到的其它资源占用（MOVE 步骤 1 / CREATE 因此 412 落 ERROR），
     * 远端随后已删除该资源但其间没有再拉取，本地仍留着它的 CLEAN 行；不清掉的话确认写入会撞 `UNIQUE(calendar_id, remote_href)`。
     * 只淘汰同日历、字面路径就是 [href]、非 [ownerId] 且 `CLEAN`（无本地修改）的行；服务器没有在这条路径上区分多种等价写法时，
     * 百分号编码不同的别名是同一条远端资源的旧拼写，同样淘汰（同一资源只允许一行持有）。
     * 服务器已证明它区分多种写法（[isSharedPath]）时，另一种写法上是它眼里另一份独立资源：写入 [href] 不需要让出那条路径，
     * 未经对账不得淘汰——它可能是那份资源在本地的最后一个副本。
     */
    private fun SqlTx.evictStaleCleanAtHref(calendarId: String, href: String?, ownerId: String) {
        val literal = href ?: return
        val key = canonicalPathForCompare(literal) ?: return
        val sameResource = !isSharedPath(calendarId, literal)
        val stale = selectEvents("calendar_id = ? AND id != ? AND sync_status = 'CLEAN'", arrayOf(calendarId, ownerId))
            .filter { it.remoteHref == literal || (sameResource && canonicalPathForCompare(it.remoteHref) == key) }
        for (row in stale) exec("DELETE FROM events WHERE id = ?", row.id)
    }

    /**
     * 备份墓碑在备份副本上最后一次获确认的正文：只认墓碑自己登记的提交记录（[selectPutSubmission]），且提交路径须等价于墓碑绑定的备份路径。
     * 墓碑行正文可能夹着从未上传的本地编辑（旧版引擎留下的在盘状态），只供展示：登记成重建 / 备用路径的基线，会让步骤 1 的 412
     * 以 `If-Match` 覆盖备用路径上他端恰好同正文的独立资源。缺提交记录返回 null，调用方不登记任何基线。
     */
    private fun confirmedTombstoneBody(tx: SqlTx, tombstone: Event?): String? {
        val backup = tombstone?.remoteHref ?: return null
        return tx.selectPutSubmission(tombstone.id)?.takeIf { canonicalPathForCompare(it.href) == canonicalPathForCompare(backup) }?.ics
    }

    /**
     * 已知远端正文（源资源被删前的探测正文 / 备份墓碑自己登记的提交正文）登记为重建基线：只在取得这份证据的 [sourceHref] 上有效。
     * 不顺带登记到重建路径——哪怕它是本行专用备用路径 `<uid>-<id>.ics`：备用文件名只用于避让，对一条路径的覆盖授权须来自这条路径
     * 自己的写入记录（[rolloverSubmissionToBaseline]，响应丢失 / 503 的 PUT 其实已落盘）或对该路径的核验。这条路径上住着恰好同正文的
     * 独立资源时，凭别处取得的证据认领并以 `If-Match` 覆盖，会删掉它在服务器上的唯一副本。
     */
    private fun SqlTx.recordKnownRemoteBaselines(ownerId: String, body: String, sourceHref: String?) {
        if (!sourceHref.isNullOrBlank()) recordRecreateBaseline(ownerId, sourceHref, body)
    }

    private fun SqlTx.overwriteFromRemote(
        row: Event, calendarId: String, uid: String, href: String, etag: String?, ics: String, index: EventIndex, now: Long,
    ): Event {
        exec(
            """UPDATE events SET calendar_id = ?, uid = ?, remote_href = ?, etag = ?, icalendar_data = ?,
                   summary = ?, description = ?, location = ?, is_all_day = ?, start_epoch_ms = ?, end_epoch_ms = ?,
                   all_day_start_date = ?, all_day_end_date_excl = ?, timezone_id = ?, is_floating = ?, rrule = ?,
                   recurrence_id = ?, reminder_minutes = ?, has_rdate = ?,
                   sync_status = 'CLEAN', conflict_remote_ics = NULL, conflict_remote_etag = NULL, conflict_remote_href = NULL, conflict_remote_deleted = 0,
                   last_error = NULL, deleted_at_ms = NULL, updated_at_ms = ?
               WHERE id = ?""",
            calendarId, uid, href, etag, ics, index.summary, index.description, index.location, index.isAllDay, index.startEpochMs, index.endEpochMs,
            index.allDayStartDate?.toString(), index.allDayEndDateExcl?.toString(), index.timezoneId, index.isFloating, index.rrule,
            index.recurrenceId, index.reminderMinutes, index.hasRdate || resourceHasRdate(ics), now, row.id,
        )
        clearSeriesRemovalGuards(row.id)
        clearPutSubmission(row.id)
        // 行以远端版本转 CLEAN（拉取清错 / 覆盖）：恢复基线随产生它的未决推送一并失效，否则他端删掉某组件后远端恰好回到旧基线会被自动重推复活
        clearRecreateBaseline(row.id)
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

    private fun SqlTx.isRestoreProbeGate(event: Event, entry: OutboxEntry?): Boolean {
        val gate = entry?.takeIf { it.opKind == OutboxOpKind.DELETE }?.targetHref ?: return false
        val gateNorm = canonicalPathForCompare(gate)
        val submission = selectPutSubmissionRecord(event.id)?.href
        return gateNorm != canonicalPathForCompare(event.remoteHref) &&
            gateNorm != canonicalPathForCompare(entry.oldRemoteHref) &&
            gateNorm != canonicalPathForCompare(submission)
    }

    companion object {
        /** 本地生成的 UID 后缀。 */
        const val UID_SUFFIX = "@calwidget"

        internal fun calendarPath(calendar: Calendar): String = calendar.remoteUrl.trimEnd('/') + "/"

        /** 行专用备用路径 `<日历路径>/<uid>-<id>.ics`：同一 UID 的主行与各分离例外行 id 不同，互不冲突；与常规 `<uid>.ics` / `<uid>-<槽位>.ics` 亦不同。 */
        private fun fallbackPath(calendar: Calendar, event: Event): String =
            calendarPath(calendar) + encodeFileName("${event.uid}-${event.id}.ics")

        /** 日历内的默认资源路径 `<日历路径>/<uid>.ics`（与推送阶段 CREATE 缺省目标一致）。 */
        private fun defaultPath(calendar: Calendar, event: Event): String =
            calendarPath(calendar) + encodeFileName("${event.uid}.ics")

        /** 快照去重用的整份原文比较：只吸收 CRLF/LF 与首尾空白差异，VCALENDAR 封套属性与所有组件都参与。 */
        private fun sameSnapshotText(a: String, b: String): Boolean = a.replace("\r\n", "\n").trim() == b.replace("\r\n", "\n").trim()

        internal fun canonicalPathForCompare(rawHref: String?): String? {
            if (rawHref.isNullOrBlank()) return null
            val trimmed = rawHref.trim()
            val base = "http://localhost".toHttpUrlOrNull() ?: return trimmed
            val resolved = base.resolve(trimmed) ?: return trimmed
            val builder = base.newBuilder()
            for (segment in resolved.pathSegments) {
                builder.addPathSegment(segment)
            }
            return builder.build().encodedPath
        }

        private fun encodeFileName(fileName: String): String =
            "http://localhost".toHttpUrlOrNull()?.newBuilder()?.addPathSegment(fileName)?.build()?.encodedPath?.removePrefix("/") ?: fileName
    }
}

internal fun SqlTx.selectEventById(eventId: String): Event? = selectEvent("id = ?", eventId)

internal fun SqlTx.selectEvent(where: String, vararg args: Any?): Event? =
    query("$SELECT_EVENT WHERE $where LIMIT 1", *args) { it.toEvent() }.firstOrNull()

internal fun SqlTx.selectEvents(where: String, args: Array<out Any?> = emptyArray(), orderBy: String = "start_epoch_ms"): List<Event> =
    query("$SELECT_EVENT WHERE $where ORDER BY $orderBy", *args) { it.toEvent() }

internal fun SqlTx.selectCalendarById(calendarId: String): Calendar? =
    query("$SELECT_CALENDAR WHERE id = ? LIMIT 1", calendarId) { it.toCalendar() }.firstOrNull()

internal fun SqlTx.selectCalendars(): List<Calendar> = query(SELECT_CALENDAR) { it.toCalendar() }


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


/** 「还原远端版本 / 使用远端」因目标路径上有待处理或更新的日程而被拒时直接面向用户的文案。 */
private const val OCCUPANT_BLOCKS_RESTORE_MESSAGE = "目标路径上已有待处理或更新的日程，不能直接还原远端版本，请确认后再次还原"

/**
 * 详情页看到的远端快照：来源字面路径、落库的标签（强弱标记原样）、远端已删标志、正文。
 * 「还原远端版本」「使用远端」的事务据此核对行内快照仍是用户看过的那一份（[EventRepository.restoreRemoteVersion]）。
 */
data class RemoteSnapshot(val href: String?, val etag: String?, val deleted: Boolean, val ics: String?) {
    companion object {
        fun of(event: Event): RemoteSnapshot =
            RemoteSnapshot(event.conflictRemoteHref, event.conflictRemoteEtag, event.conflictRemoteDeleted, event.conflictRemoteIcs)
    }
}

/**
 * 「还原远端版本 / 使用远端」被拒绝且没有改动任何数据：目标路径上有待处理或更新的日程，或行内快照已不是用户看到的那一份。
 * 文案直接面向用户（详情页原样显示）。
 */
class RestoreRejectedException(message: String) : IllegalStateException(message)
