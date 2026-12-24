package cn.vectory.calwidget.core.storage

import java.util.UUID

/** `todos` 表派生索引字段快照。 */
data class TodoFields(
    val summary: String = "",
    val description: String? = null,
    val status: String = "NEEDS-ACTION",
    val percentComplete: Int? = null,
    val priority: Int = 0,
    val dtstartIsAllDay: Boolean = false,
    val dtstartEpochMs: Long? = null,
    val dtstartDate: String? = null,
    val durationSpec: String? = null,
    val dueIsAllDay: Boolean = false,
    val dueEpochMs: Long? = null,
    val dueDate: String? = null,
    val effectiveDueEpochMs: Long? = null,
    val timezoneId: String? = null,
    val isFloating: Boolean = false,
    val completedAtMs: Long? = null,
    val parentUid: String? = null,
    val rrule: String? = null,
    val reminderMinutes: Int? = null,
)

/** `todos` 行记录（完整映射全部 36 列）。 */
data class TodoRecord(
    val id: String,
    val calendarId: String,
    val uid: String?,
    val remoteHref: String?,
    val etag: String?,
    val version: Int,
    val icalendarData: String,
    val summary: String,
    val description: String?,
    val status: String,
    val percentComplete: Int?,
    val priority: Int,
    val dtstartIsAllDay: Boolean,
    val dtstartEpochMs: Long?,
    val dtstartDate: String?,
    val durationSpec: String?,
    val dueIsAllDay: Boolean,
    val dueEpochMs: Long?,
    val dueDate: String?,
    val effectiveDueEpochMs: Long?,
    val timezoneId: String?,
    val isFloating: Boolean,
    val completedAtMs: Long?,
    val parentUid: String?,
    val rrule: String?,
    val reminderMinutes: Int?,
    val quarantineReason: String?,
    val syncStatus: ResourceSyncStatus,
    val conflictRemoteIcs: String?,
    val conflictRemoteEtag: String?,
    val conflictRemoteHref: String?,
    val conflictRemoteDeleted: Boolean,
    val lastError: String?,
    val deletedAtMs: Long?,
    val createdAtMs: Long,
    val updatedAtMs: Long,
) {
    val isQuarantined: Boolean get() = !quarantineReason.isNullOrBlank()
    val isDeleted: Boolean get() = deletedAtMs != null || syncStatus == ResourceSyncStatus.DELETED_LOCAL
}

/** 远端拉取待办落库结果分类。 */
sealed interface TodoUpsertResult {
    val todo: TodoRecord

    data class Inserted(override val todo: TodoRecord) : TodoUpsertResult
    data class UpdatedClean(override val todo: TodoRecord) : TodoUpsertResult
    data class Unchanged(override val todo: TodoRecord) : TodoUpsertResult
    data class SkippedDirty(override val todo: TodoRecord) : TodoUpsertResult
    data class MarkedConflict(override val todo: TodoRecord) : TodoUpsertResult
}

/** 冲突「另存副本」消解结果。 */
data class TodoCopyResult(
    val resolvedOriginal: TodoRecord,
    val copy: TodoRecord,
)

/**
 * `todos` 表仓储：零外部解析器与 `core.model` 耦合（直接接受 `icalendarData` / `contentFp` 基础类型）。
 *
 * - 远端更新绝不静默覆盖脏行，分叉时标记 `CONFLICT` 并保留独立远端快照；
 * - 异常资源（无 UID、混合组件、非法 `COUNT=0`、解析失败）通过 [quarantineFromRemote] 只读隔离，绝不覆盖脏行；
 * - 子任务防环（自环与多跳环）、活跃父子关系禁止单个跨集合 `MOVE`、支持孤儿父 UID 查询；
 * - 主任务存在活跃 `todo_recurrence_ops` 时禁止硬删、本地删除、跨集合 `MOVE` 与改写 `RRULE`/`COUNT`，
 *   但允许普通字段编辑并正常递增 `version`（不篡改冻结的 `master_generation`）。
 */
class TodoRepository(
    private val db: SqlDatabase,
    private val clock: () -> Long = System::currentTimeMillis,
    private val ids: () -> String = { UUID.randomUUID().toString() },
    private val safety: ResourceSafetyStore = ResourceSafetyStore(db, ResourceTableSet.TODO, clock),
    private val outbox: TodoOutboxRepository = TodoOutboxRepository(db, clock),
    private val recurrenceOps: TodoRecurrenceOpRepository = TodoRecurrenceOpRepository(db, clock),
) : TodoListContents {

    fun repairEmptyUpdates(skipCalendarIds: Set<String> = emptySet()): Int = repairTodoEmptyUpdates(db, skipCalendarIds)

    /** Record coexistence from complete live bodies before any member is applied. */
    fun preparePull(calendarId: String, liveHrefs: Set<String>, full: Boolean): Boolean = db.transaction { tx ->
        val groups = liveHrefs.groupBy { EventRepository.canonicalPathForCompare(it) }
        groups.forEach { (key, hrefs) ->
            if (key != null && hrefs.distinct().size > 1) {
                tx.exec("INSERT OR IGNORE INTO todo_shared_paths (calendar_id, path_key) VALUES (?, ?)", calendarId, key)
            }
        }
        val rows = tx.query("$SELECT_TODO WHERE calendar_id = ? AND remote_href IS NOT NULL", calendarId) { it.toTodoRecord() }
        val ambiguous = rows.groupBy { EventRepository.canonicalPathForCompare(it.remoteHref) }.any { (key, candidates) ->
            val dirty = candidates.filter { it.syncStatus != ResourceSyncStatus.CLEAN }
            val protectedOverlap = dirty.size == 1 && tx.selectTodoOutbox(dirty.single().id) != null && candidates.filter { it.id != dirty.single().id }.all { tx.canDiscardDuplicate(it) }
            key != null && candidates.size > 1 && !tx.todoPathShared(calendarId, key) && !protectedOverlap && !(full && groups[key].isNullOrEmpty()) &&
                (!full || groups[key]?.size != 1 || candidates.count { !tx.canDiscardDuplicate(it, allowReminders = true) } > 1 || candidates.any { !tx.canDiscardDuplicate(it, allowReminders = true) && !tx.canKeepConfirmedDuplicate(it) } || candidates.map { it.uid }.distinct().size != 1)
        }
        if (ambiguous) tx.requestTodoReconcile(calendarId)
        !ambiguous || full
    }

    fun isDirectTodoMember(calendarId: String, href: String): Boolean = db.transaction { tx ->
        tx.isDirectTodoMember(calendarId, href)
    }

    private fun SqlTx.isDirectTodoMember(calendarId: String, href: String): Boolean {
        val context = query("SELECT c.remote_url, a.server_url FROM calendars c JOIN accounts a ON a.id = c.account_id WHERE c.id = ?", calendarId) { it.string(0) to it.string(1) }.singleOrNull() ?: return false
        val folder = storedMemberPath(context.first, context.second)?.trimEnd('/')?.plus('/') ?: return false
        val member = storedMemberPath(href, context.second) ?: return false
        return member.startsWith(folder) && member.removePrefix(folder).let { it.isNotEmpty() && '/' !in it }
    }

    fun requestFullTodoPull(calendarId: String) = db.transaction { it.requestTodoReconcile(calendarId) }

    fun sharedPaths(calendarId: String): Set<String> = db.transaction { tx ->
        tx.query("SELECT path_key FROM todo_shared_paths WHERE calendar_id = ? UNION SELECT path_key FROM sync_shared_paths WHERE calendar_id = ?", calendarId, calendarId) { it.string(0) }.toSet()
    }

    private fun SqlTx.requestTodoReconcile(calendarId: String) {
        exec("UPDATE calendars SET todos_initialized = 0, channel_revision = channel_revision + 1 WHERE id = ? AND todos_enabled = 1", calendarId)
    }

    private fun SqlTx.todoPathShared(calendarId: String, key: String): Boolean =
        query("SELECT 1 FROM todo_shared_paths WHERE calendar_id = ? AND path_key = ? UNION ALL SELECT 1 FROM sync_shared_paths WHERE calendar_id = ? AND path_key = ? LIMIT 1", calendarId, key, calendarId, key) { it.long(0) }.isNotEmpty()

    private fun SqlTx.todoCandidates(calendarId: String, href: String): List<TodoRecord> {
        val key = EventRepository.canonicalPathForCompare(href) ?: return emptyList()
        if (todoPathShared(calendarId, key)) return emptyList()
        return query("$SELECT_TODO WHERE calendar_id = ? AND remote_href IS NOT NULL", calendarId) { it.toTodoRecord() }
            .filter { EventRepository.canonicalPathForCompare(it.remoteHref) == key }
    }

    // A complete listing can distinguish a missing literal member from a different
    // member whose spelling happens to share the same comparison key.
    private fun SqlTx.discardAbsentAlias(row: TodoRecord, incomingHref: String, live: Set<String>?): Boolean {
        val key = EventRepository.canonicalPathForCompare(incomingHref) ?: return false
        if (live == null || incomingHref !in live || row.remoteHref == null || row.remoteHref == incomingHref || row.remoteHref in live ||
            live.count { EventRepository.canonicalPathForCompare(it) == key } != 1 ||
            row.syncStatus != ResourceSyncStatus.CLEAN || row.isDeleted) return false
        if (query("SELECT 1 FROM todo_outbox WHERE todo_id = ? UNION ALL SELECT 1 FROM todo_put_attempts WHERE todo_id = ? AND result NOT IN ('CONFIRMED', 'REJECTED') UNION ALL SELECT 1 FROM todo_recreate_baselines WHERE todo_id = ? UNION ALL SELECT 1 FROM todo_recurrence_ops WHERE master_todo_id = ? OR archive_todo_id = ? UNION ALL SELECT 1 FROM todo_tag_pairs WHERE todo_id = ? AND source = 'USER_OVERRIDE' LIMIT 1", row.id, row.id, row.id, row.id, row.id, row.id) { it.long(0) }.isNotEmpty()) return false
        removeTodoRemindersAndIndex(row)
        exec("DELETE FROM todos WHERE id = ?", row.id)
        return true
    }

    // Refuse automatic removal if any independent recovery, recurrence or reminder state exists.
    private fun SqlTx.canDiscardDuplicate(row: TodoRecord, allowReminders: Boolean = false): Boolean {
        if (row.syncStatus != ResourceSyncStatus.CLEAN || row.isQuarantined || row.isDeleted) return false
        if (query("SELECT 1 FROM todo_outbox WHERE todo_id = ? UNION ALL SELECT 1 FROM todo_put_attempts WHERE todo_id = ? UNION ALL SELECT 1 FROM todo_recreate_baselines WHERE todo_id = ? UNION ALL SELECT 1 FROM todo_recurrence_ops WHERE master_todo_id = ? OR archive_todo_id = ? LIMIT 1", row.id, row.id, row.id, row.id, row.id) { it.long(0) }.isNotEmpty()) return false
        if (allowReminders) return true
        if (query("SELECT alarm_key FROM snoozes") { it.string(0) }.any { snoozeTodoId(it) == row.id }) return false
        if (query("SELECT reminder_key FROM fired_reminders") { it.string(0) }.any { firedTodoId(it) == row.id }) return false
        return true
    }

    // Preserve the row that owns settled evidence; never transfer its attempt history.
    private fun SqlTx.canKeepConfirmedDuplicate(row: TodoRecord): Boolean {
        if (row.syncStatus != ResourceSyncStatus.CLEAN || row.isQuarantined || row.isDeleted || row.remoteHref == null) return false
        if (query("SELECT 1 FROM todo_outbox WHERE todo_id = ? UNION ALL SELECT 1 FROM todo_recreate_baselines WHERE todo_id = ? UNION ALL SELECT 1 FROM todo_recurrence_ops WHERE master_todo_id = ? OR archive_todo_id = ? LIMIT 1", row.id, row.id, row.id, row.id) { it.long(0) }.isNotEmpty()) return false
        val attempts = query("SELECT op_kind, calendar_id, href, result FROM todo_put_attempts WHERE todo_id = ?", row.id) {
            listOf(it.string(0), it.string(1), it.string(2), it.string(3))
        }
        return attempts.isNotEmpty() && attempts.all {
            it[0] in setOf("CREATE", "UPDATE") && it[1] == row.calendarId &&
                it[2] == row.remoteHref && it[3] == "CONFIRMED"
        }
    }

    private fun SqlTx.removeTodoRemindersAndIndex(row: TodoRecord) {
        query("SELECT alarm_key FROM snoozes") { it.string(0) }.filter { snoozeTodoId(it) == row.id }
            .forEach { exec("DELETE FROM snoozes WHERE alarm_key = ?", it) }
        query("SELECT reminder_key FROM fired_reminders") { it.string(0) }.filter { firedTodoId(it) == row.id }
            .forEach { exec("DELETE FROM fired_reminders WHERE reminder_key = ?", it) }
        if (row.remoteHref != null) exec("DELETE FROM collection_resource_index WHERE calendar_id = ? AND remote_href = ? AND component_kind = 'VTODO'", row.calendarId, row.remoteHref)
    }

    private fun SqlTx.hasTodoReminders(todoId: String): Boolean =
        query("SELECT alarm_key FROM snoozes") { it.string(0) }.any { snoozeTodoId(it) == todoId } ||
            query("SELECT reminder_key FROM fired_reminders") { it.string(0) }.any { firedTodoId(it) == todoId }

    private fun SqlTx.moveTodoReminders(fromId: String, toId: String) {
        val snoozes = query("SELECT alarm_key, calendar_id, expected_at_s, due_at_ms FROM snoozes") {
            listOf(it.string(0), it.string(1), it.long(2), it.long(3))
        }
        for (record in snoozes) {
            val old = record[0] as String
            val key = moveSnoozeTodoKey(old, fromId, toId) ?: continue
            exec("""INSERT INTO snoozes (alarm_key, calendar_id, expected_at_s, due_at_ms) VALUES (?, ?, ?, ?)
                ON CONFLICT(alarm_key) DO UPDATE SET calendar_id = excluded.calendar_id, expected_at_s = excluded.expected_at_s, due_at_ms = excluded.due_at_ms
                WHERE excluded.due_at_ms > snoozes.due_at_ms""", key, record[1], record[2], record[3])
            exec("DELETE FROM snoozes WHERE alarm_key = ?", old)
        }
        val fired = query("SELECT reminder_key, fired_at_ms FROM fired_reminders") { it.string(0) to it.long(1) }
        for ((old, at) in fired) {
            val key = moveFiredTodoKey(old, fromId, toId) ?: continue
            exec("""INSERT INTO fired_reminders (reminder_key, fired_at_ms) VALUES (?, ?)
                ON CONFLICT(reminder_key) DO UPDATE SET fired_at_ms = MAX(fired_at_ms, excluded.fired_at_ms)""", key, at)
            exec("DELETE FROM fired_reminders WHERE reminder_key = ?", old)
        }
    }

    fun get(id: String): TodoRecord? = db.transaction { tx -> tx.selectTodoById(id) }

    fun getByHref(calendarId: String, href: String): TodoRecord? = db.transaction { tx ->
        tx.selectTodoByHref(calendarId, href) ?: tx.todoCandidates(calendarId, href).singleOrNull()
    }

    fun listByCalendar(calendarId: String, includeDeleted: Boolean = false): List<TodoRecord> =
        db.transaction { tx ->
            if (includeDeleted) {
                tx.query(
                    "$SELECT_TODO WHERE calendar_id = ? ORDER BY effective_due_epoch_ms IS NULL, effective_due_epoch_ms, priority DESC, id",
                    calendarId,
                ) { it.toTodoRecord() }
            } else {
                tx.query(
                    """$SELECT_TODO
                       WHERE calendar_id = ? AND deleted_at_ms IS NULL AND sync_status != ?
                       ORDER BY effective_due_epoch_ms IS NULL, effective_due_epoch_ms, priority DESC, id""",
                    calendarId,
                    ResourceSyncStatus.DELETED_LOCAL.storageKey,
                ) { it.toTodoRecord() }
            }
        }

    /** 冲突入口单独包含墓碑；普通列表和提醒仍只读取未删除待办。 */
    fun listConflictsByCalendar(calendarId: String): List<TodoRecord> = db.transaction { tx ->
        tx.query(
            "$SELECT_TODO WHERE calendar_id = ? AND sync_status IN (?, ?) ORDER BY updated_at_ms DESC, id",
            calendarId, ResourceSyncStatus.CONFLICT.storageKey, ResourceSyncStatus.ERROR.storageKey,
        ) { it.toTodoRecord() }
    }

    /** 供提醒与桌面挂件查询：所有可见且启用了待办通道集合中未完成、未隔离、具备有效截止时间的待办。 */
    fun listVisibleDueTodos(): List<TodoRecord> = db.transaction { tx ->
        val cols = TODO_COLUMNS.split(", ").joinToString(", ") { "t.$it" }
        tx.query(
            """SELECT $cols
               FROM todos t
               INNER JOIN calendars c ON c.id = t.calendar_id
               WHERE c.is_visible = 1
                 AND c.todos_enabled = 1
                 AND t.deleted_at_ms IS NULL
                 AND t.sync_status != ?
                 AND t.quarantine_reason IS NULL
                 AND t.effective_due_epoch_ms IS NOT NULL
                 AND t.status NOT IN ('COMPLETED', 'CANCELLED')
               ORDER BY t.effective_due_epoch_ms ASC, t.priority DESC, t.id ASC""",
            ResourceSyncStatus.DELETED_LOCAL.storageKey,
        ) { it.toTodoRecord() }
    }

    /** 查询指定集合内 `parent_uid` 指向不存在或已删除父任务的孤儿待办（供 UI 根级展示与核对）。 */
    fun listOrphanTodos(calendarId: String): List<TodoRecord> = db.transaction { tx ->
        tx.query(
            """$SELECT_TODO
               WHERE calendar_id = ?
                 AND deleted_at_ms IS NULL
                 AND sync_status != ?
                 AND parent_uid IS NOT NULL
                 AND NOT EXISTS (
                     SELECT 1 FROM todos p
                     WHERE p.calendar_id = todos.calendar_id
                       AND p.uid = todos.parent_uid
                       AND p.deleted_at_ms IS NULL
                       AND p.sync_status != ?
                 )
               ORDER BY effective_due_epoch_ms IS NULL, effective_due_epoch_ms, priority DESC, id""",
            calendarId,
            ResourceSyncStatus.DELETED_LOCAL.storageKey,
            ResourceSyncStatus.DELETED_LOCAL.storageKey,
        ) { it.toTodoRecord() }
    }

    /**
     * 判断将 [todoUid] 的父任务设为 [candidateParentUid] 是否会在 [calendarId] 内形成自环或多跳环。
     */
    fun wouldCreateParentCycle(
        calendarId: String,
        todoUid: String,
        candidateParentUid: String,
    ): Boolean = db.transaction { tx ->
        tx.wouldCreateParentCycleInTx(calendarId, todoUid, candidateParentUid)
    }

    /**
     * 判断 [calendarId] 内给定 `(uid, parentUid)` 是否存在活跃（未删除）的父任务或子任务。
     */
    fun hasActiveParentOrChild(
        calendarId: String,
        uid: String?,
        parentUid: String?,
    ): Boolean = db.transaction { tx ->
        tx.hasActiveParentOrChildInTx(calendarId, uid, parentUid)
    }

    /** 主任务被远端移除时将关联的活跃 `todo_recurrence_ops` 标为 `CONFLICT`（防止静默丢失归档核对）。 */
    fun cancelActiveOpsOnRemoteDelete(
        masterTodoId: String,
        reason: String = DEFAULT_REMOTE_MASTER_DELETED_REASON,
    ): Int = recurrenceOps.cancelByMasterDeleted(masterTodoId, reason)

    fun insertLocal(
        calendarId: String,
        uid: String,
        targetHref: String,
        icalendarData: String,
        fields: TodoFields = TodoFields(),
        id: String = ids(),
    ): TodoRecord {
        require(uid.isNotBlank()) { "本地新建待办 UID 不能为空" }
        require(targetHref.isNotBlank()) { "本地新建待办 targetHref 不能为空" }
        val now = clock()
        return db.transaction { tx ->
            tx.requireUserTodoWritable(calendarId, newTask = true)
            if (!fields.parentUid.isNullOrBlank() && tx.wouldCreateParentCycleInTx(calendarId, uid, fields.parentUid)) {
                throw IllegalStateException("子任务关系成环：uid=$uid, parentUid=${fields.parentUid}")
            }
            val record = TodoRecord(
                id = id,
                calendarId = calendarId,
                uid = uid,
                remoteHref = null,
                etag = null,
                version = 1,
                icalendarData = icalendarData,
                summary = fields.summary,
                description = fields.description,
                status = fields.status,
                percentComplete = fields.percentComplete,
                priority = fields.priority,
                dtstartIsAllDay = fields.dtstartIsAllDay,
                dtstartEpochMs = fields.dtstartEpochMs,
                dtstartDate = fields.dtstartDate,
                durationSpec = fields.durationSpec,
                dueIsAllDay = fields.dueIsAllDay,
                dueEpochMs = fields.dueEpochMs,
                dueDate = fields.dueDate,
                effectiveDueEpochMs = fields.effectiveDueEpochMs,
                timezoneId = fields.timezoneId,
                isFloating = fields.isFloating,
                completedAtMs = fields.completedAtMs,
                parentUid = fields.parentUid,
                rrule = fields.rrule,
                reminderMinutes = fields.reminderMinutes,
                quarantineReason = null,
                syncStatus = ResourceSyncStatus.NEW_LOCAL,
                conflictRemoteIcs = null,
                conflictRemoteEtag = null,
                conflictRemoteHref = null,
                conflictRemoteDeleted = false,
                lastError = null,
                deletedAtMs = null,
                createdAtMs = now,
                updatedAtMs = now,
            )
            tx.insertTodo(record)
            outbox.enqueueInTx(
                tx = tx,
                todoId = record.id,
                currentCalendarId = calendarId,
                currentRemoteHref = null,
                currentEtag = null,
                newOp = NewTodoOp.Create(calendarId, targetHref),
                nowMs = now,
            )
            tx.selectTodoById(record.id) ?: record
        }
    }

    fun updateLocal(
        id: String,
        icalendarData: String,
        fields: TodoFields,
        targetCalendarId: String? = null,
        targetHref: String? = null,
        rruleChanged: Boolean = false,
        expectedIcalendarData: String? = null,
        expectedCalendarId: String? = null,
    ): TodoRecord {
        val now = clock()
        return db.transaction { tx ->
            val existing = tx.selectTodoById(id) ?: throw NoSuchElementException("待办不存在：$id")
            check(expectedCalendarId == null || existing.calendarId == expectedCalendarId) { "所属清单已变化，请重新打开" }
            check(expectedIcalendarData == null || existing.icalendarData == expectedIcalendarData) { "待办已发生变化，请刷新后重试" }
            check(!existing.isQuarantined) { "隔离待办只读，禁止修改：${existing.quarantineReason}" }
            check(!existing.isDeleted) { "已删除待办禁止修改：$id" }
            val nextCalendarId = targetCalendarId ?: existing.calendarId
            // 冻结屏障（docs/DESIGN.md §14.5）：源清单与移动目标清单任一处于远端缺失冻结即拒绝，事务回滚、不产生 outbox
            tx.requireUserTodoWritable(existing.calendarId)
            if (nextCalendarId != existing.calendarId) tx.requireUserTodoWritable(nextCalendarId, newTask = true)
            val isMoving = nextCalendarId != existing.calendarId
            val isRruleModified = rruleChanged || fields.rrule != existing.rrule

            if (isMoving && tx.hasActiveParentOrChildInTx(existing.calendarId, existing.uid, existing.parentUid)) {
                throw IllegalStateException("存在活跃父子关系的待办禁止单个跨集合移动：$id")
            }
            if (tx.hasActiveRecurrenceOp(existing.id)) {
                check(!isMoving) { "主任务存在活跃重复推进操作，禁止跨集合移动：$id" }
                check(!isRruleModified) { "主任务存在活跃重复推进操作，禁止改写 RRULE/COUNT：$id" }
            }
            if (!fields.parentUid.isNullOrBlank() &&
                !existing.uid.isNullOrBlank() &&
                fields.parentUid != existing.parentUid &&
                tx.wouldCreateParentCycleInTx(nextCalendarId, existing.uid, fields.parentUid)
            ) {
                throw IllegalStateException("子任务关系成环：uid=${existing.uid}, parentUid=${fields.parentUid}")
            }

            // 仅在原文和所有持久化索引均相同时视为无操作；不能用宽松语义比较丢弃正文改动。
            if (!isMoving && !rruleChanged && icalendarData == existing.icalendarData && fields == existing.fields()) {
                return@transaction existing
            }

            if (existing.syncStatus == ResourceSyncStatus.CLEAN && !existing.remoteHref.isNullOrBlank()) {
                safety.recordRecreateBaselineInTx(
                    tx = tx,
                    entityId = existing.id,
                    href = existing.remoteHref,
                    body = existing.icalendarData,
                    kind = BaselineKind.CONFIRMED,
                )
            }
            val mergedOutbox = checkNotNull(
                outbox.enqueueInTx(
                    tx = tx,
                    todoId = existing.id,
                    currentCalendarId = existing.calendarId,
                    currentRemoteHref = existing.remoteHref,
                    currentEtag = existing.etag,
                    newOp = NewTodoOp.Update(nextCalendarId, targetHref),
                    nowMs = now,
                ),
            )
            val nextStatus = when (existing.syncStatus) {
                ResourceSyncStatus.NEW_LOCAL -> ResourceSyncStatus.NEW_LOCAL
                else -> ResourceSyncStatus.MODIFIED_LOCAL
            }
            val nextRemoteHref = when {
                mergedOutbox.opKind == ResourceOpKind.UPDATE &&
                    mergedOutbox.targetCalendarId == nextCalendarId &&
                    existing.calendarId != nextCalendarId -> mergedOutbox.targetHref ?: existing.remoteHref
                else -> existing.remoteHref
            }
            val nextVersion = existing.version + 1
            tx.exec(
                """UPDATE todos
                   SET calendar_id = ?, remote_href = ?, version = ?, icalendar_data = ?,
                       summary = ?, description = ?, status = ?, percent_complete = ?, priority = ?,
                       dtstart_is_all_day = ?, dtstart_epoch_ms = ?, dtstart_date = ?, duration_spec = ?,
                       due_is_all_day = ?, due_epoch_ms = ?, due_date = ?, effective_due_epoch_ms = ?,
                       timezone_id = ?, is_floating = ?, completed_at_ms = ?, parent_uid = ?,
                       rrule = ?, reminder_minutes = ?, sync_status = ?, updated_at_ms = ?
                   WHERE id = ?""",
                nextCalendarId,
                nextRemoteHref,
                nextVersion,
                icalendarData,
                fields.summary,
                fields.description,
                fields.status,
                fields.percentComplete,
                fields.priority,
                if (fields.dtstartIsAllDay) 1 else 0,
                fields.dtstartEpochMs,
                fields.dtstartDate,
                fields.durationSpec,
                if (fields.dueIsAllDay) 1 else 0,
                fields.dueEpochMs,
                fields.dueDate,
                fields.effectiveDueEpochMs,
                fields.timezoneId,
                if (fields.isFloating) 1 else 0,
                fields.completedAtMs,
                fields.parentUid,
                fields.rrule,
                fields.reminderMinutes,
                nextStatus.storageKey,
                now,
                id,
            )
            tx.selectTodoById(id) ?: throw IllegalStateException("更新后读取待办失败：$id")
        }
    }

    /**
     * 本地标记删除（递增 `version`）。
     * 主任务存在活跃 `todo_recurrence_ops` 时禁止删除并抛出 `IllegalStateException`。
     * 若与尚未上云的 `CREATE` 抵消且无未拒 PUT 尝试，则物理删除 outbox 与待办行并返回 `null`。
     */
    fun markDeletedLocal(id: String, expected: TodoRecord? = null): TodoRecord? {
        val now = clock()
        return db.transaction { tx ->
            val existing = tx.selectTodoById(id) ?: return@transaction null
            tx.requireUserTodoWritable(existing.calendarId)
            check(expected == null || existing == expected) { "待办已变化，请重新打开" }
            check(!tx.hasActiveRecurrenceOp(existing.id)) { "主任务存在活跃重复推进操作，禁止删除：$id" }
            if (existing.syncStatus == ResourceSyncStatus.CLEAN && !existing.isQuarantined && !existing.remoteHref.isNullOrBlank()) {
                safety.recordRecreateBaselineInTx(tx, existing.id, existing.remoteHref, existing.icalendarData, BaselineKind.CONFIRMED)
            }
            val merged = outbox.enqueueInTx(
                tx = tx,
                todoId = existing.id,
                currentCalendarId = existing.calendarId,
                currentRemoteHref = existing.remoteHref,
                currentEtag = existing.etag,
                newOp = NewTodoOp.Delete(existing.remoteHref, existing.etag),
                nowMs = now,
            ) ?: return@transaction null
            tx.exec(
                """UPDATE todos
                   SET version = version + 1, sync_status = ?, deleted_at_ms = ?, updated_at_ms = ?
                   WHERE id = ?""",
                ResourceSyncStatus.DELETED_LOCAL.storageKey,
                now,
                now,
                id,
            )
            tx.selectTodoById(id)?.also {
                check(merged.opKind == ResourceOpKind.DELETE)
            }
        }
    }

    /** 远端拉取待办落库：区分新增、干净更新、未变更、跳过脏行、标记冲突，并登记 `todo_tag_pairs` 指纹。 */
    fun upsertFromRemote(
        calendarId: String,
        uid: String,
        remoteHref: String,
        etag: String?,
        icalendarData: String,
        contentFp: String,
        fields: TodoFields = TodoFields(),
        source: TagPairSource = TagPairSource.PULL,
        markConflictWhenDirty: Boolean = true,
        fullLiveHrefs: Set<String>? = null,
    ): TodoUpsertResult {
        require(uid.isNotBlank()) { "正常远端待办 UID 不能为空；无 UID 资源请使用 quarantineFromRemote" }
        require(remoteHref.isNotBlank()) { "remoteHref 不能为空" }
        val now = clock()
        return db.transaction { tx ->
            var candidates = tx.todoCandidates(calendarId, remoteHref)
            val literal = tx.selectTodoByHref(calendarId, remoteHref)
            val incomingValid = validTodoWithUid(icalendarData, uid)
            if (literal == null && incomingValid && candidates.size == 1 &&
                (candidates[0].uid != uid || candidates[0].isQuarantined) &&
                tx.discardAbsentAlias(candidates[0], remoteHref, fullLiveHrefs)) candidates = emptyList()
            if (candidates.size > 1) {
                val key = EventRepository.canonicalPathForCompare(remoteHref)
                val remoteFingerprint = resourceFingerprint(icalendarData)
                val remindersSafe = candidates.none { tx.hasTodoReminders(it.id) } ||
                    (remoteFingerprint != null && candidates.all { resourceFingerprint(it.icalendarData) == remoteFingerprint })
                val evidenceRows = candidates.filter { !tx.canDiscardDuplicate(it, allowReminders = true) }
                val valid = key != null && fullLiveHrefs != null && fullLiveHrefs.count { EventRepository.canonicalPathForCompare(it) == key } == 1 && incomingValid && remindersSafe && candidates.all { it.uid == uid && todoHasUid(it.icalendarData, uid) } && evidenceRows.size <= 1 && evidenceRows.all { tx.canKeepConfirmedDuplicate(it) }
                if (!valid) {
                    tx.requestTodoReconcile(calendarId)
                    return@transaction TodoUpsertResult.SkippedDirty(literal ?: candidates.first())
                }
                val keep = evidenceRows.singleOrNull() ?: literal ?: candidates.minWith(compareBy<TodoRecord> { it.createdAtMs }.thenBy { it.id })
                for (duplicate in candidates.filter { it.id != keep.id }) {
                    tx.moveTodoReminders(duplicate.id, keep.id)
                    tx.exec("DELETE FROM collection_resource_index WHERE calendar_id = ? AND remote_href = ? AND component_kind = 'VTODO'", calendarId, duplicate.remoteHref)
                    tx.exec("DELETE FROM todos WHERE id = ?", duplicate.id)
                }
            }
            val equivalent = candidates.singleOrNull()?.takeIf { it.uid == uid && !it.isQuarantined && incomingValid }
            if (literal == null && candidates.isNotEmpty() && equivalent == null && candidates.size == 1) {
                tx.requestTodoReconcile(calendarId)
                return@transaction TodoUpsertResult.SkippedDirty(candidates.first())
            }
            val existing = if (candidates.size > 1) tx.todoCandidates(calendarId, remoteHref).singleOrNull() else literal ?: equivalent
            if (existing == null) {
                val created = TodoRecord(
                    id = ids(),
                    calendarId = calendarId,
                    uid = uid,
                    remoteHref = remoteHref,
                    etag = etag,
                    version = 1,
                    icalendarData = icalendarData,
                    summary = fields.summary,
                    description = fields.description,
                    status = fields.status,
                    percentComplete = fields.percentComplete,
                    priority = fields.priority,
                    dtstartIsAllDay = fields.dtstartIsAllDay,
                    dtstartEpochMs = fields.dtstartEpochMs,
                    dtstartDate = fields.dtstartDate,
                    durationSpec = fields.durationSpec,
                    dueIsAllDay = fields.dueIsAllDay,
                    dueEpochMs = fields.dueEpochMs,
                    dueDate = fields.dueDate,
                    effectiveDueEpochMs = fields.effectiveDueEpochMs,
                    timezoneId = fields.timezoneId,
                    isFloating = fields.isFloating,
                    completedAtMs = fields.completedAtMs,
                    parentUid = fields.parentUid,
                    rrule = fields.rrule,
                    reminderMinutes = fields.reminderMinutes,
                    quarantineReason = null,
                    syncStatus = ResourceSyncStatus.CLEAN,
                    conflictRemoteIcs = null,
                    conflictRemoteEtag = null,
                    conflictRemoteHref = null,
                    conflictRemoteDeleted = false,
                    lastError = null,
                    deletedAtMs = null,
                    createdAtMs = now,
                    updatedAtMs = now,
                )
                tx.insertTodo(created)
                if (!etag.isNullOrBlank() && contentFp.isNotBlank()) {
                    safety.recordTagPairInTx(tx, created.id, remoteHref, etag, contentFp, source, 0L)
                }
                return@transaction TodoUpsertResult.Inserted(created)
            }

            if (existing.syncStatus == ResourceSyncStatus.CLEAN) {
                if (existing.remoteHref == remoteHref && existing.etag == etag && existing.icalendarData == icalendarData && existing.quarantineReason == null) {
                    if (!etag.isNullOrBlank() && contentFp.isNotBlank()) {
                        safety.recordTagPairInTx(tx, existing.id, remoteHref, etag, contentFp, source, 0L)
                    }
                    return@transaction TodoUpsertResult.Unchanged(existing)
                }
                if (existing.remoteHref != remoteHref) {
                    tx.exec("DELETE FROM todo_tag_pairs WHERE todo_id = ?", existing.id)
                    tx.exec("DELETE FROM collection_resource_index WHERE calendar_id = ? AND remote_href = ? AND component_kind = 'VTODO'", calendarId, existing.remoteHref)
                }
                if (etag != existing.etag) {
                    safety.reclaimOtherTagPairsInTx(tx, existing.id, remoteHref, etag)
                }
                tx.exec(
                    """UPDATE todos
                       SET uid = ?, remote_href = ?, etag = ?, icalendar_data = ?, quarantine_reason = NULL,
                           summary = ?, description = ?, status = ?, percent_complete = ?, priority = ?,
                           dtstart_is_all_day = ?, dtstart_epoch_ms = ?, dtstart_date = ?, duration_spec = ?,
                           due_is_all_day = ?, due_epoch_ms = ?, due_date = ?, effective_due_epoch_ms = ?,
                           timezone_id = ?, is_floating = ?, completed_at_ms = ?, parent_uid = ?,
                           rrule = ?, reminder_minutes = ?,
                           sync_status = ?, conflict_remote_ics = NULL, conflict_remote_etag = NULL,
                           conflict_remote_href = NULL, conflict_remote_deleted = 0,
                           last_error = NULL, deleted_at_ms = NULL, updated_at_ms = ?
                       WHERE id = ?""",
                    uid,
                    remoteHref,
                    etag,
                    icalendarData,
                    fields.summary,
                    fields.description,
                    fields.status,
                    fields.percentComplete,
                    fields.priority,
                    if (fields.dtstartIsAllDay) 1 else 0,
                    fields.dtstartEpochMs,
                    fields.dtstartDate,
                    fields.durationSpec,
                    if (fields.dueIsAllDay) 1 else 0,
                    fields.dueEpochMs,
                    fields.dueDate,
                    fields.effectiveDueEpochMs,
                    fields.timezoneId,
                    if (fields.isFloating) 1 else 0,
                    fields.completedAtMs,
                    fields.parentUid,
                    fields.rrule,
                    fields.reminderMinutes,
                    ResourceSyncStatus.CLEAN.storageKey,
                    now,
                    existing.id,
                )
                if (!etag.isNullOrBlank() && contentFp.isNotBlank()) {
                    safety.recordTagPairInTx(tx, existing.id, remoteHref, etag, contentFp, source, 0L)
                }
                safety.clearRecreateBaselinesInTx(tx, existing.id)
                val updated = tx.selectTodoById(existing.id) ?: existing
                return@transaction TodoUpsertResult.UpdatedClean(updated)
            }

            val unchangedRemote = existing.etag != null && etag != null && existing.etag == etag && existing.icalendarData == icalendarData
            val sameConflictSnapshot = existing.syncStatus == ResourceSyncStatus.CONFLICT &&
                !existing.conflictRemoteDeleted &&
                existing.conflictRemoteHref == remoteHref &&
                existing.conflictRemoteEtag == etag &&
                existing.conflictRemoteIcs == icalendarData
            if (!markConflictWhenDirty || unchangedRemote || sameConflictSnapshot) {
                return@transaction TodoUpsertResult.SkippedDirty(existing)
            }

            tx.exec(
                """UPDATE todos
                   SET sync_status = ?, conflict_remote_ics = ?, conflict_remote_etag = ?,
                       conflict_remote_href = ?, conflict_remote_deleted = 0, updated_at_ms = ?
                   WHERE id = ?""",
                ResourceSyncStatus.CONFLICT.storageKey,
                icalendarData,
                etag,
                remoteHref,
                now,
                existing.id,
            )
            if (!etag.isNullOrBlank() && contentFp.isNotBlank()) {
                safety.recordTagPairInTx(tx, existing.id, remoteHref, etag, contentFp, source, 0L)
            }
            val conflicted = tx.selectTodoById(existing.id) ?: existing
            TodoUpsertResult.MarkedConflict(conflicted)
        }
    }

    /**
     * 只读隔离异常远端资源（无 `UID` / 混合组件 / 非法 `COUNT=0` / 解析失败）。
     * 若该路径已存在脏本地行，绝不覆盖本地修改。
     */
    fun quarantineFromRemote(
        calendarId: String,
        remoteHref: String,
        etag: String?,
        icalendarData: String,
        reason: String,
        uid: String? = null,
        summary: String = "",
        contentFp: String? = null,
        fullLiveHrefs: Set<String>? = null,
    ): TodoRecord {
        require(remoteHref.isNotBlank()) { "remoteHref 不能为空" }
        require(reason.isNotBlank()) { "quarantineReason 不能为空" }
        val now = clock()
        return db.transaction { tx ->
            val literal = tx.selectTodoByHref(calendarId, remoteHref)
            var candidates = tx.todoCandidates(calendarId, remoteHref)
            if (literal == null && candidates.size == 1 &&
                !(candidates[0].isQuarantined && uid != null && candidates[0].uid == uid) &&
                tx.discardAbsentAlias(candidates[0], remoteHref, fullLiveHrefs)) candidates = emptyList()
            val equivalent = candidates.singleOrNull()?.takeIf { it.isQuarantined && uid != null && it.uid == uid }
            if (literal == null && candidates.isNotEmpty() && equivalent == null) {
                tx.requestTodoReconcile(calendarId)
                return@transaction candidates.first()
            }
            val existing = literal ?: equivalent
            if (existing != null && existing.syncStatus != ResourceSyncStatus.CLEAN && !existing.isQuarantined) {
                return@transaction existing
            }
            if (existing == null) {
                val created = TodoRecord(
                    id = ids(),
                    calendarId = calendarId,
                    uid = uid,
                    remoteHref = remoteHref,
                    etag = etag,
                    version = 1,
                    icalendarData = icalendarData,
                    summary = summary,
                    description = null,
                    status = "NEEDS-ACTION",
                    percentComplete = null,
                    priority = 0,
                    dtstartIsAllDay = false,
                    dtstartEpochMs = null,
                    dtstartDate = null,
                    durationSpec = null,
                    dueIsAllDay = false,
                    dueEpochMs = null,
                    dueDate = null,
                    effectiveDueEpochMs = null,
                    timezoneId = null,
                    isFloating = false,
                    completedAtMs = null,
                    parentUid = null,
                    rrule = null,
                    reminderMinutes = null,
                    quarantineReason = reason,
                    syncStatus = ResourceSyncStatus.CLEAN,
                    conflictRemoteIcs = null,
                    conflictRemoteEtag = null,
                    conflictRemoteHref = null,
                    conflictRemoteDeleted = false,
                    lastError = null,
                    deletedAtMs = null,
                    createdAtMs = now,
                    updatedAtMs = now,
                )
                tx.insertTodo(created)
                if (!etag.isNullOrBlank() && !contentFp.isNullOrBlank()) {
                    safety.recordTagPairInTx(tx, created.id, remoteHref, etag, contentFp, TagPairSource.PULL, 0L)
                }
                created
            } else {
                if (existing.remoteHref != remoteHref) {
                    tx.exec("DELETE FROM todo_tag_pairs WHERE todo_id = ?", existing.id)
                    tx.exec("DELETE FROM collection_resource_index WHERE calendar_id = ? AND remote_href = ? AND component_kind = 'VTODO'", calendarId, existing.remoteHref)
                }
                tx.exec(
                    """UPDATE todos
                       SET uid = ?, remote_href = ?, etag = ?, icalendar_data = ?, quarantine_reason = ?,
                           summary = ?, sync_status = ?, last_error = NULL, updated_at_ms = ?
                       WHERE id = ?""",
                    uid,
                    remoteHref,
                    etag,
                    icalendarData,
                    reason,
                    summary,
                    ResourceSyncStatus.CLEAN.storageKey,
                    now,
                    existing.id,
                )
                if (!etag.isNullOrBlank() && !contentFp.isNullOrBlank()) {
                    safety.recordTagPairInTx(tx, existing.id, remoteHref, etag, contentFp, TagPairSource.PULL, 0L)
                }
                tx.selectTodoById(existing.id) ?: existing
            }
        }
    }

    /**
     * 远端已删除该路径资源：
     * - `CLEAN` / `DELETED_LOCAL` 行在删除前将关联的活跃 `todo_recurrence_ops` 标为 `CONFLICT`（防止无外键时静默丢失归档核对）；
     * - 脏行标记 `CONFLICT(remoteDeleted = true)`。
     */
    /** 全量枚举确认缺席后，按路径组在一个事务里重新检查并处理。 */
    fun reconcileMissingGroup(calendarId: String, href: String, expected: List<TodoRecord>): Int = db.transaction { tx ->
        val key = EventRepository.canonicalPathForCompare(href) ?: return@transaction 0
        val shared = tx.todoPathShared(calendarId, key)
        val rows = tx.query("$SELECT_TODO WHERE calendar_id = ? AND remote_href IS NOT NULL", calendarId) { it.toTodoRecord() }
            .filter { if (shared) it.remoteHref == href else EventRepository.canonicalPathForCompare(it.remoteHref) == key }
        if (rows.toSet() != expected.toSet()) { tx.requestTodoReconcile(calendarId); return@transaction 0 }
        fun matches(path: String?): Boolean = path != null && if (shared) path == href else EventRepository.canonicalPathForCompare(path) == key
        val moveSources = tx.query("SELECT old_remote_href FROM todo_outbox WHERE old_calendar_id = ? AND op_kind = ?", calendarId, ResourceOpKind.MOVE.storageKey) { it.stringOrNull(0) }
        val activePaths = tx.query("SELECT master_href, archive_href FROM todo_recurrence_ops WHERE origin_calendar_id = ? AND state != ?", calendarId, TodoRecurrenceOpState.DONE.storageKey) { it.stringOrNull(0) to it.stringOrNull(1) }
        if (moveSources.any(::matches) || activePaths.any { matches(it.first) || matches(it.second) }) return@transaction 0
        var affected = 0
        for (row in rows) {
            val op = tx.selectTodoOutbox(row.id)
            if (tx.query("SELECT 1 FROM todo_recurrence_ops WHERE state != ? AND (master_todo_id = ? OR archive_todo_id = ?) LIMIT 1", TodoRecurrenceOpState.DONE.storageKey, row.id, row.id) { it.long(0) }.isNotEmpty()) continue
            when (row.syncStatus) {
                ResourceSyncStatus.CLEAN -> {
                    if (op != null || tx.query("SELECT 1 FROM todo_put_attempts WHERE todo_id = ? AND result NOT IN ('CONFIRMED', 'REJECTED') UNION ALL SELECT 1 FROM todo_recreate_baselines WHERE todo_id = ? UNION ALL SELECT 1 FROM todo_tag_pairs WHERE todo_id = ? AND source = 'USER_OVERRIDE' LIMIT 1", row.id, row.id, row.id) { it.long(0) }.isNotEmpty()) continue
                    tx.removeTodoRemindersAndIndex(row)
                    tx.exec("DELETE FROM todos WHERE id = ?", row.id)
                    affected++
                }
                ResourceSyncStatus.DELETED_LOCAL -> {
                    if (op != null && (op.opKind != ResourceOpKind.DELETE || (op.oldCalendarId != null && op.oldCalendarId != calendarId))) continue
                    if (tx.query("SELECT 1 FROM todo_put_attempts WHERE todo_id = ? AND result = ? LIMIT 1", row.id, ResourcePutResult.UNKNOWN.name) { it.long(0) }.isNotEmpty()) continue
                    tx.exec("DELETE FROM todos WHERE id = ?", row.id)
                    affected++
                }
                ResourceSyncStatus.MODIFIED_LOCAL, ResourceSyncStatus.CONFLICT, ResourceSyncStatus.ERROR -> {
                    if (op != null && op.opKind != ResourceOpKind.UPDATE && op.opKind != ResourceOpKind.DELETE) continue
                    if (row.syncStatus != ResourceSyncStatus.CONFLICT || !row.conflictRemoteDeleted) {
                        tx.exec("UPDATE todos SET sync_status = ?, conflict_remote_ics = NULL, conflict_remote_etag = NULL, conflict_remote_href = ?, conflict_remote_deleted = 1, updated_at_ms = ? WHERE id = ?", ResourceSyncStatus.CONFLICT.storageKey, row.remoteHref, clock(), row.id)
                        affected++
                    }
                }
                ResourceSyncStatus.NEW_LOCAL -> Unit
            }
        }
        affected
    }

    fun markDeletedRemote(
        calendarId: String,
        remoteHref: String,
        markConflictWhenDirty: Boolean = true,
    ): TodoRecord? {
        val now = clock()
        return db.transaction { tx ->
            val candidates = tx.todoCandidates(calendarId, remoteHref)
            if (candidates.size > 1) { tx.requestTodoReconcile(calendarId); return@transaction null }
            val existing = tx.selectTodoByHref(calendarId, remoteHref) ?: candidates.singleOrNull() ?: return@transaction null
            when (existing.syncStatus) {
                ResourceSyncStatus.CLEAN -> {
                    tx.markActiveRecurrenceOpsConflictInTx(existing.id, DEFAULT_REMOTE_MASTER_DELETED_REASON, now)
                    tx.exec("DELETE FROM todos WHERE id = ?", existing.id)
                    null
                }
                ResourceSyncStatus.DELETED_LOCAL -> {
                    tx.markActiveRecurrenceOpsConflictInTx(existing.id, DEFAULT_REMOTE_MASTER_DELETED_REASON, now)
                    tx.exec("DELETE FROM todo_outbox WHERE todo_id = ?", existing.id)
                    tx.exec("DELETE FROM todos WHERE id = ?", existing.id)
                    null
                }
                ResourceSyncStatus.NEW_LOCAL -> existing
                ResourceSyncStatus.MODIFIED_LOCAL,
                ResourceSyncStatus.CONFLICT,
                ResourceSyncStatus.ERROR,
                -> {
                    if (!markConflictWhenDirty) return@transaction existing
                    tx.exec(
                        """UPDATE todos
                           SET sync_status = ?, conflict_remote_ics = NULL, conflict_remote_etag = NULL,
                               conflict_remote_href = ?, conflict_remote_deleted = 1, updated_at_ms = ?
                           WHERE id = ?""",
                        ResourceSyncStatus.CONFLICT.storageKey,
                        remoteHref,
                        now,
                        existing.id,
                    )
                    tx.selectTodoById(existing.id)
                }
            }
        }
    }

    /** 冲突消解：保留本地版本（远端已删则转 `NEW_LOCAL` 重建，否则按远端最新 ETag 重推）。 */
    fun resolveConflictKeepLocal(
        id: String,
        newTargetHrefForRecreate: String? = null,
        approvedRemoteContentFp: String? = null,
        expected: TodoRecord? = null,
    ): TodoRecord {
        val now = clock()
        return db.transaction { tx ->
            if (expected != null) {
                check(tx.selectTodoById(id) == expected && !tx.hasActiveRecurrenceOp(id)) {
                    "版本或重复推进状态已变化，请重新比较"
                }
            }
            val existing = tx.selectTodoById(id) ?: throw NoSuchElementException("待办不存在：$id")
            check(existing.syncStatus == ResourceSyncStatus.CONFLICT || existing.syncStatus == ResourceSyncStatus.ERROR) {
                "待办当前不是冲突/错误状态：${existing.syncStatus}"
            }
            tx.requireUserTodoWritable(existing.calendarId)
            if (existing.conflictRemoteDeleted) {
                check(existing.deletedAtMs == null) { "本地和远端均已删除，请接受删除" }
                val recreateHref = newTargetHrefForRecreate ?: existing.remoteHref
                    ?: throw IllegalStateException("远端已删重建时必须提供目标 href")
                check(tx.isDirectTodoMember(existing.calendarId, recreateHref)) { "冲突路径不属于当前清单" }
                tx.exec(
                    """UPDATE todos
                       SET remote_href = NULL, etag = NULL, version = version + 1,
                           sync_status = ?, conflict_remote_ics = NULL, conflict_remote_etag = NULL,
                           conflict_remote_href = NULL, conflict_remote_deleted = 0, last_error = NULL,
                           deleted_at_ms = NULL, updated_at_ms = ?
                       WHERE id = ?""",
                    ResourceSyncStatus.NEW_LOCAL.storageKey,
                    now,
                    id,
                )
                tx.exec("DELETE FROM todo_outbox WHERE todo_id = ?", id)
                outbox.enqueueInTx(
                    tx = tx,
                    todoId = id,
                    currentCalendarId = existing.calendarId,
                    currentRemoteHref = null,
                    currentEtag = null,
                    newOp = NewTodoOp.Create(existing.calendarId, recreateHref),
                    nowMs = now,
                )
            } else {
                val nextEtag = existing.conflictRemoteEtag ?: existing.etag
                val nextHref = existing.conflictRemoteHref ?: existing.remoteHref
                check(nextHref == null || tx.isDirectTodoMember(existing.calendarId, nextHref)) { "冲突路径不属于当前清单" }
                val isTombstone = existing.deletedAtMs != null
                val nextStatus = if (isTombstone) ResourceSyncStatus.DELETED_LOCAL else ResourceSyncStatus.MODIFIED_LOCAL
                tx.exec(
                    """UPDATE todos
                       SET remote_href = ?, etag = ?, version = version + 1,
                           sync_status = ?, conflict_remote_ics = NULL, conflict_remote_etag = NULL,
                           conflict_remote_href = NULL, conflict_remote_deleted = 0, last_error = NULL, updated_at_ms = ?
                       WHERE id = ?""",
                    nextHref,
                    nextEtag,
                    nextStatus.storageKey,
                    now,
                    id,
                )
                val op = if (isTombstone) {
                    // 新授权必须替换旧 DELETE 的条件与退避状态，不能沿用旧 ETag。
                    tx.exec("""UPDATE todo_outbox SET old_remote_href = ?, old_etag = ?,
                        source_deleted = 0, source_delete_etag = NULL, generation = generation + 1,
                        attempt_count = 0, last_error = NULL, next_attempt_at_ms = ? WHERE todo_id = ?""",
                        nextHref, nextEtag, now, id)
                    NewTodoOp.Delete(nextHref, nextEtag)
                } else {
                    NewTodoOp.Update(existing.calendarId, nextHref)
                }
                val enqueued = outbox.enqueueInTx(
                    tx = tx,
                    todoId = id,
                    currentCalendarId = existing.calendarId,
                    currentRemoteHref = nextHref,
                    currentEtag = nextEtag,
                    newOp = op,
                    nowMs = now,
                )
                // 与 ContactRepository 一致：用户明确选择覆盖其看到的远端版本时登记授权配对，推送只凭该强 ETag 作 If-Match。
                if (nextHref != null && existing.conflictRemoteIcs != null && (isTombstone || approvedRemoteContentFp != null)) {
                    safety.recordRecreateBaselineInTx(tx, id, nextHref, existing.conflictRemoteIcs, BaselineKind.CONFIRMED)
                }
                if (nextHref != null && nextEtag != null && isStrongEtag(nextEtag) &&
                    !approvedRemoteContentFp.isNullOrBlank()
                ) {
                    safety.recordTagPairInTx(
                        tx, id, nextHref, nextEtag, approvedRemoteContentFp, TagPairSource.USER_OVERRIDE, enqueued?.generation ?: 0L,
                    )
                }
            }
            tx.selectTodoById(id) ?: throw IllegalStateException("冲突消解后读取待办失败：$id")
        }
    }

    /** 冲突消解：采用远端快照（若远端已删则先标活跃重复日志 `CONFLICT`，再物理删除本地行并返回 `null`）。 */
    fun resolveConflictKeepRemote(
        id: String,
        fields: TodoFields = TodoFields(),
        contentFp: String? = null,
        expected: TodoRecord? = null,
    ): TodoRecord? {
        val now = clock()
        return db.transaction { tx ->
            if (expected != null) {
                check(tx.selectTodoById(id) == expected && !tx.hasActiveRecurrenceOp(id)) {
                    "版本或重复推进状态已变化，请重新比较"
                }
            }
            tx.applyKeepRemote(id, fields, contentFp, now)
        }
    }

    /** 冲突消解：原行恢复为远端版本，本地内容作为新待办另存副本并入队 `CREATE`。 */
    fun resolveConflictSaveAsCopy(
        id: String,
        newUid: String,
        newTargetHref: String,
        copyIcalendarData: String,
        copyFields: TodoFields = TodoFields(),
        remoteFields: TodoFields = TodoFields(),
        remoteContentFp: String? = null,
        copyId: String = ids(),
        expected: TodoRecord? = null,
    ): TodoCopyResult {
        require(newUid.isNotBlank()) { "副本 UID 不能为空" }
        require(newTargetHref.isNotBlank()) { "副本 targetHref 不能为空" }
        val now = clock()
        return db.transaction { tx ->
            if (expected != null) {
                check(tx.selectTodoById(id) == expected && !tx.hasActiveRecurrenceOp(id)) {
                    "版本或重复推进状态已变化，请重新比较"
                }
            }
            val existing = tx.selectTodoById(id) ?: throw NoSuchElementException("待办不存在：$id")
            check(existing.deletedAtMs == null) { "已删除待办不能另存副本" }
            tx.requireUserTodoWritable(existing.calendarId, newTask = true)
            check(tx.isDirectTodoMember(existing.calendarId, newTargetHref)) { "副本路径不属于当前清单" }
            val resolved = tx.applyKeepRemote(id, remoteFields, remoteContentFp, now)
                ?: throw IllegalStateException("远端已删除，无法在恢复原行的同时另存副本：$id")
            val copy = TodoRecord(
                id = copyId,
                calendarId = existing.calendarId,
                uid = newUid,
                remoteHref = null,
                etag = null,
                version = 1,
                icalendarData = copyIcalendarData,
                summary = copyFields.summary,
                description = copyFields.description,
                status = copyFields.status,
                percentComplete = copyFields.percentComplete,
                priority = copyFields.priority,
                dtstartIsAllDay = copyFields.dtstartIsAllDay,
                dtstartEpochMs = copyFields.dtstartEpochMs,
                dtstartDate = copyFields.dtstartDate,
                durationSpec = copyFields.durationSpec,
                dueIsAllDay = copyFields.dueIsAllDay,
                dueEpochMs = copyFields.dueEpochMs,
                dueDate = copyFields.dueDate,
                effectiveDueEpochMs = copyFields.effectiveDueEpochMs,
                timezoneId = copyFields.timezoneId,
                isFloating = copyFields.isFloating,
                completedAtMs = copyFields.completedAtMs,
                parentUid = copyFields.parentUid,
                rrule = copyFields.rrule,
                reminderMinutes = copyFields.reminderMinutes,
                quarantineReason = null,
                syncStatus = ResourceSyncStatus.NEW_LOCAL,
                conflictRemoteIcs = null,
                conflictRemoteEtag = null,
                conflictRemoteHref = null,
                conflictRemoteDeleted = false,
                lastError = null,
                deletedAtMs = null,
                createdAtMs = now,
                updatedAtMs = now,
            )
            tx.insertTodo(copy)
            outbox.enqueueInTx(
                tx = tx,
                todoId = copy.id,
                currentCalendarId = copy.calendarId,
                currentRemoteHref = null,
                currentEtag = null,
                newOp = NewTodoOp.Create(copy.calendarId, newTargetHref),
                nowMs = now,
            )
            TodoCopyResult(resolved, tx.selectTodoById(copy.id) ?: copy)
        }
    }

    /** 物理删除待办行；若存在活跃 `todo_recurrence_ops` 或所属清单处于冻结，禁止硬删并抛出 `IllegalStateException`。 */
    fun deleteHard(id: String): Boolean = db.transaction { tx ->
        check(!tx.hasActiveRecurrenceOp(id)) { "主任务存在活跃重复推进操作，禁止硬删：$id" }
        tx.selectTodoById(id)?.let { tx.requireListWritable(it.calendarId) }
        tx.exec("DELETE FROM todos WHERE id = ?", id)
        tx.changes() > 0
    }

    /**
     * 推送成功后原子结算（世代 + 版本双护栏）：
     * - 若 `todo_outbox.generation` 已变化，则不覆盖并发新意图，返回 `false`；
     * - 若 `version` 未变（无并发本地编辑）：写入 `remoteHref`/`etag`、置 `CLEAN`、清冲突与错误、登记标签配对、清基线并删除 outbox；
     * - 若 `version` 已变（飞行期间发生本地编辑）：仅推进 `calendarId`/`remoteHref`/`etag` 与标签配对，保持 `MODIFIED_LOCAL` 并确保 outbox 转为 `UPDATE`。
     */
    /** Atomically release a verified target placeholder and record MOVE target confirmation. */
    fun confirmMoveTarget(todoId: String, generation: Long, targetHref: String, targetIcs: String, targetEtag: String?): Boolean = db.transaction { tx ->
        val op = tx.selectTodoOutbox(todoId) ?: return@transaction false
        val row = tx.selectTodoById(todoId) ?: return@transaction false
        if (op.generation != generation || op.opKind != ResourceOpKind.MOVE) return@transaction false
        if ((op.confirmedTargetHref ?: op.targetHref) != targetHref) return@transaction false
        val fp = resourceFingerprint(targetIcs) ?: return@transaction false
        if (!validTodoWithUid(targetIcs, row.uid)) return@transaction false
        if (op.confirmedTargetIcs != null && resourceFingerprint(op.confirmedTargetIcs) != fp) return@transaction false
        val occupied = (tx.todoCandidates(op.targetCalendarId, targetHref) + listOfNotNull(tx.selectTodoByHref(op.targetCalendarId, targetHref))).distinctBy { it.id }.filter { it.id != todoId }
        if (occupied.size > 1) return@transaction false
        val occupant = occupied.singleOrNull()
        if (occupant != null) {
            if (!tx.canDiscardDuplicate(occupant) || occupant.uid != row.uid || !validTodoWithUid(occupant.icalendarData, row.uid) || resourceFingerprint(occupant.icalendarData) != fp) return@transaction false
            if (occupant.remoteHref != targetHref) tx.exec("DELETE FROM collection_resource_index WHERE calendar_id = ? AND remote_href = ? AND component_kind = 'VTODO'", op.targetCalendarId, occupant.remoteHref)
            tx.exec("DELETE FROM todos WHERE id = ?", occupant.id)
        }
        tx.exec("""UPDATE todo_outbox SET confirmed_target_href = ?, confirmed_target_ics = ?,
            confirmed_target_etag = ?, target_href = NULL WHERE todo_id = ? AND generation = ? AND op_kind = 'MOVE'""",
            targetHref, targetIcs, targetEtag, todoId, generation)
        tx.changes() > 0
    }

    fun settlePushSuccess(
        id: String,
        expectedGeneration: Long,
        expectedVersion: Int,
        calendarId: String,
        remoteHref: String,
        etag: String?,
        contentFp: String?,
        source: TagPairSource = TagPairSource.PUT,
        verifiedBody: String? = null,
    ): Boolean {
        val now = clock()
        return db.transaction { tx ->
            val currentOutbox = tx.selectTodoOutbox(id) ?: return@transaction false
            if (currentOutbox.generation != expectedGeneration) return@transaction false
            val existing = tx.selectTodoById(id) ?: return@transaction false
            val occupied = (tx.todoCandidates(calendarId, remoteHref) + listOfNotNull(tx.selectTodoByHref(calendarId, remoteHref))).distinctBy { it.id }.filter { it.id != id }
            if (occupied.size > 1) { tx.requestTodoReconcile(calendarId); return@transaction false }
            val occupant = occupied.singleOrNull()
            if (occupant != null) {
                val provenBody = verifiedBody ?: existing.icalendarData.takeIf { existing.version == expectedVersion }
                val provenFp = provenBody?.let(::resourceFingerprint)
                val matches = tx.canDiscardDuplicate(occupant) && occupant.uid == existing.uid &&
                    provenBody != null && provenFp != null && resourceFingerprint(occupant.icalendarData) == provenFp &&
                    validTodoWithUid(provenBody, existing.uid) && validTodoWithUid(occupant.icalendarData, existing.uid)
                if (!matches) { tx.requestTodoReconcile(calendarId); return@transaction false }
                if (occupant.remoteHref != remoteHref) tx.exec("DELETE FROM collection_resource_index WHERE calendar_id = ? AND remote_href = ? AND component_kind = 'VTODO'", calendarId, occupant.remoteHref)
                tx.exec("DELETE FROM todos WHERE id = ?", occupant.id)
            }
            if (!etag.isNullOrBlank() && !contentFp.isNullOrBlank()) {
                safety.reclaimOtherTagPairsInTx(tx, id, remoteHref, etag)
                safety.recordTagPairInTx(tx, id, remoteHref, etag, contentFp, source, expectedGeneration)
            }
            if (existing.version == expectedVersion) {
                tx.exec(
                    """UPDATE todos
                       SET calendar_id = ?, remote_href = ?, etag = ?, sync_status = ?,
                           conflict_remote_ics = NULL, conflict_remote_etag = NULL,
                           conflict_remote_href = NULL, conflict_remote_deleted = 0,
                           last_error = NULL, updated_at_ms = ?
                       WHERE id = ?""",
                    calendarId,
                    remoteHref,
                    etag,
                    ResourceSyncStatus.CLEAN.storageKey,
                    now,
                    id,
                )
                safety.clearRecreateBaselinesInTx(tx, id)
                tx.exec("DELETE FROM todo_outbox WHERE todo_id = ? AND generation = ?", id, expectedGeneration)
            } else {
                if (verifiedBody != null && validTodoWithUid(verifiedBody, existing.uid)) {
                    safety.recordRecreateBaselineInTx(tx, id, remoteHref, verifiedBody, BaselineKind.CONFIRMED)
                }
                tx.exec(
                    """UPDATE todos
                       SET calendar_id = ?, remote_href = ?, etag = ?,
                           sync_status = CASE WHEN sync_status = ? THEN ? ELSE sync_status END,
                           last_error = NULL, updated_at_ms = ?
                       WHERE id = ?""",
                    calendarId,
                    remoteHref,
                    etag,
                    ResourceSyncStatus.NEW_LOCAL.storageKey,
                    ResourceSyncStatus.MODIFIED_LOCAL.storageKey,
                    now,
                    id,
                )
                if (currentOutbox.opKind == ResourceOpKind.CREATE || currentOutbox.opKind == ResourceOpKind.MOVE) {
                    tx.exec(
                        """UPDATE todo_outbox
                           SET op_kind = ?, target_calendar_id = ?, target_href = ?,
                               old_calendar_id = NULL, old_remote_href = NULL, old_etag = NULL,
                               confirmed_target_href = NULL, confirmed_target_ics = NULL, confirmed_target_etag = NULL,
                               source_deleted = 0, source_delete_etag = NULL,
                               attempt_count = 0, last_error = NULL, next_attempt_at_ms = ?
                           WHERE todo_id = ? AND generation = ?""",
                        ResourceOpKind.UPDATE.storageKey,
                        calendarId,
                        remoteHref,
                        now,
                        id,
                        expectedGeneration,
                    )
                }
            }
            true
        }
    }

    /** Release an obsolete clean alias only after a complete listing proves one live spelling. */
    fun releaseFullPullPlaceholder(calendarId: String, href: String, body: String, liveHrefs: Set<String>): Boolean = db.transaction { tx ->
        val key = EventRepository.canonicalPathForCompare(href) ?: return@transaction false
        if (!tx.isDirectTodoMember(calendarId, href) || tx.todoPathShared(calendarId, key) ||
            liveHrefs.count { EventRepository.canonicalPathForCompare(it) == key } != 1) return@transaction false
        val rows = tx.todoCandidates(calendarId, href)
        if (rows.size != 2) return@transaction false
        val row = rows.singleOrNull { it.syncStatus == ResourceSyncStatus.MODIFIED_LOCAL || it.syncStatus == ResourceSyncStatus.DELETED_LOCAL } ?: return@transaction false
        val op = tx.selectTodoOutbox(row.id) ?: return@transaction false
        if (op.opKind != ResourceOpKind.UPDATE && op.opKind != ResourceOpKind.DELETE) return@transaction false
        val actualHref = if (op.opKind == ResourceOpKind.DELETE) op.oldRemoteHref ?: row.remoteHref else op.targetHref ?: row.remoteHref
        if (row.calendarId != calendarId || actualHref != href || row.remoteHref != href) return@transaction false
        val fp = resourceFingerprint(body) ?: return@transaction false
        if (!validTodoWithUid(body, row.uid)) return@transaction false
        if (tx.query("SELECT icalendar_data FROM todo_recreate_baselines WHERE todo_id = ? AND href = ? AND kind = 'CONFIRMED'", row.id, href) { it.string(0) }.none { resourceFingerprint(it) == fp }) return@transaction false
        val occupant = rows.single { it.id != row.id }
        if (!tx.canDiscardDuplicate(occupant) || occupant.uid != row.uid || !validTodoWithUid(occupant.icalendarData, row.uid)) return@transaction false
        tx.exec("DELETE FROM collection_resource_index WHERE calendar_id = ? AND remote_href = ? AND component_kind = 'VTODO'", calendarId, occupant.remoteHref)
        tx.exec("DELETE FROM todos WHERE id = ?", occupant.id)
        tx.exec("UPDATE todo_outbox SET next_attempt_at_ms = 0 WHERE todo_id = ? AND generation = ?", row.id, op.generation)
        true
    }

    /** 推送遇远端冲突（412 / 远端已删 / 语义分叉）：受 outbox generation 护栏保护。 */
    fun settlePushConflict(
        id: String,
        expectedGeneration: Long,
        remoteHref: String?,
        remoteEtag: String?,
        remoteIcs: String?,
        remoteDeleted: Boolean,
        contentFp: String?,
        error: String,
        source: TagPairSource = TagPairSource.GET,
    ): Boolean {
        val now = clock()
        return db.transaction { tx ->
            val currentOutbox = tx.selectTodoOutbox(id) ?: return@transaction false
            if (currentOutbox.generation != expectedGeneration) return@transaction false
            tx.exec(
                """UPDATE todos
                   SET sync_status = ?, conflict_remote_ics = ?, conflict_remote_etag = ?,
                       conflict_remote_href = ?, conflict_remote_deleted = ?, last_error = ?, updated_at_ms = ?
                   WHERE id = ?""",
                ResourceSyncStatus.CONFLICT.storageKey,
                if (remoteDeleted) null else remoteIcs,
                if (remoteDeleted) null else remoteEtag,
                remoteHref,
                if (remoteDeleted) 1 else 0,
                error,
                now,
                id,
            )
            if (!remoteDeleted && !remoteHref.isNullOrBlank() && !remoteEtag.isNullOrBlank() && !contentFp.isNullOrBlank()) {
                safety.recordTagPairInTx(tx, id, remoteHref, remoteEtag, contentFp, source, expectedGeneration)
            }
            tx.changes() > 0
        }
    }

    /** 推送遇不可重试 4xx 错误：受 outbox generation 护栏保护。 */
    fun settlePushError(id: String, expectedGeneration: Long, error: String): Boolean {
        val now = clock()
        return db.transaction { tx ->
            val currentOutbox = tx.selectTodoOutbox(id) ?: return@transaction false
            if (currentOutbox.generation != expectedGeneration) return@transaction false
            tx.exec(
                "UPDATE todos SET sync_status = ?, last_error = ?, updated_at_ms = ? WHERE id = ?",
                ResourceSyncStatus.ERROR.storageKey,
                error,
                now,
                id,
            )
            tx.changes() > 0
        }
    }

    /** `DELETE` 推送确认（或远端已不存在）后原子删除墓碑与 outbox（世代护栏保护）。 */
    fun settlePushDeleteSuccess(id: String, expectedGeneration: Long): Boolean {
        val now = clock()
        return db.transaction { tx ->
            val currentOutbox = tx.selectTodoOutbox(id) ?: return@transaction false
            if (currentOutbox.generation != expectedGeneration || currentOutbox.opKind != ResourceOpKind.DELETE) {
                return@transaction false
            }
            tx.markActiveRecurrenceOpsConflictInTx(id, DEFAULT_REMOTE_MASTER_DELETED_REASON, now)
            tx.exec("DELETE FROM todo_outbox WHERE todo_id = ? AND generation = ?", id, expectedGeneration)
            tx.exec("DELETE FROM todos WHERE id = ?", id)
            true
        }
    }

    /**
     * 在单一 SQLite 事务内原子提交重复待办推进的 3 项本地写入：
     * 1) 插入确定性归档副本（及 CREATE outbox）；
     * 2) 推进主任务正文与索引（及 UPDATE outbox）；
     * 3) 登记 `PENDING` 状态 `todo_recurrence_ops`（冻结真实 `master_generation`）。
     * 消除分次提交导致进程崩溃时普通 outbox 绕过两阶段日志的窗口。
     */
    fun commitRecurringAdvanceAtomically(
        masterId: String,
        archiveUid: String,
        archiveHref: String,
        archiveIcs: String,
        archiveFields: TodoFields,
        archiveFp: String?,
        masterIcs: String,
        masterFields: TodoFields,
        slotKey: String,
        originCalendarId: String,
        masterUid: String,
        masterHref: String?,
        masterEtag: String?,
        originRrule: String,
        expectedNextDue: String?,
        expectedNextRrule: String?,
        archiveId: String = ids(),
        expectedMasterIcalendarData: String? = null,
        expectedCalendarId: String? = null,
    ): Triple<TodoRecord, TodoRecord, TodoRecurrenceOpRecord> {
        val now = clock()
        return db.transaction { tx ->
            val master = tx.selectTodoById(masterId) ?: throw NoSuchElementException("待办不存在：$masterId")
            check(expectedCalendarId == null || master.calendarId == expectedCalendarId) { "所属清单已变化，请重新打开" }
            check(expectedMasterIcalendarData == null || master.icalendarData == expectedMasterIcalendarData) { "待办已发生变化，请刷新后重试" }
            check(!master.isQuarantined) { "隔离待办只读，禁止完成推进：${master.quarantineReason}" }
            check(!master.isDeleted) { "已删除待办禁止完成推进：$masterId" }
            check(!tx.hasActiveRecurrenceOp(masterId)) { "主任务存在活跃重复推进操作，禁止再次完成：$masterId" }
            // 冻结屏障（docs/DESIGN.md §14.5）：主任务与归档副本所属清单任一处于远端缺失冻结即拒绝，事务回滚
            tx.requireUserTodoWritable(master.calendarId)
            tx.requireUserTodoWritable(originCalendarId)

            // 1) 插入归档副本及 CREATE outbox
            val archive = TodoRecord(
                id = archiveId,
                calendarId = originCalendarId,
                uid = archiveUid,
                remoteHref = null,
                etag = null,
                version = 1,
                icalendarData = archiveIcs,
                summary = archiveFields.summary,
                description = archiveFields.description,
                status = archiveFields.status,
                percentComplete = archiveFields.percentComplete,
                priority = archiveFields.priority,
                dtstartIsAllDay = archiveFields.dtstartIsAllDay,
                dtstartEpochMs = archiveFields.dtstartEpochMs,
                dtstartDate = archiveFields.dtstartDate,
                durationSpec = archiveFields.durationSpec,
                dueIsAllDay = archiveFields.dueIsAllDay,
                dueEpochMs = archiveFields.dueEpochMs,
                dueDate = archiveFields.dueDate,
                effectiveDueEpochMs = archiveFields.effectiveDueEpochMs,
                timezoneId = archiveFields.timezoneId,
                isFloating = archiveFields.isFloating,
                completedAtMs = archiveFields.completedAtMs,
                parentUid = archiveFields.parentUid,
                rrule = archiveFields.rrule,
                reminderMinutes = archiveFields.reminderMinutes,
                quarantineReason = null,
                syncStatus = ResourceSyncStatus.NEW_LOCAL,
                conflictRemoteIcs = null,
                conflictRemoteEtag = null,
                conflictRemoteHref = null,
                conflictRemoteDeleted = false,
                lastError = null,
                deletedAtMs = null,
                createdAtMs = now,
                updatedAtMs = now,
            )
            tx.insertTodo(archive)
            outbox.enqueueInTx(
                tx = tx,
                todoId = archive.id,
                currentCalendarId = originCalendarId,
                currentRemoteHref = null,
                currentEtag = null,
                newOp = NewTodoOp.Create(originCalendarId, archiveHref),
                nowMs = now,
            )

            // 2) 记录推进前基线并更新主任务 + UPDATE outbox
            if (master.syncStatus == ResourceSyncStatus.CLEAN && !master.remoteHref.isNullOrBlank()) {
                safety.recordRecreateBaselineInTx(
                    tx = tx,
                    entityId = master.id,
                    href = master.remoteHref,
                    body = master.icalendarData,
                    kind = BaselineKind.CONFIRMED,
                )
            }
            val masterOutbox = checkNotNull(
                outbox.enqueueInTx(
                    tx = tx,
                    todoId = master.id,
                    currentCalendarId = master.calendarId,
                    currentRemoteHref = master.remoteHref,
                    currentEtag = master.etag,
                    newOp = NewTodoOp.Update(master.calendarId, null),
                    nowMs = now,
                ),
            )
            val nextStatus = if (master.syncStatus == ResourceSyncStatus.NEW_LOCAL) {
                ResourceSyncStatus.NEW_LOCAL
            } else {
                ResourceSyncStatus.MODIFIED_LOCAL
            }
            tx.exec(
                """UPDATE todos
                   SET version = ?, icalendar_data = ?,
                       summary = ?, description = ?, status = ?, percent_complete = ?, priority = ?,
                       dtstart_is_all_day = ?, dtstart_epoch_ms = ?, dtstart_date = ?, duration_spec = ?,
                       due_is_all_day = ?, due_epoch_ms = ?, due_date = ?, effective_due_epoch_ms = ?,
                       timezone_id = ?, is_floating = ?, completed_at_ms = ?,
                       parent_uid = ?, rrule = ?, reminder_minutes = ?,
                       sync_status = ?, updated_at_ms = ?
                   WHERE id = ?""",
                master.version + 1,
                masterIcs,
                masterFields.summary,
                masterFields.description,
                masterFields.status,
                masterFields.percentComplete,
                masterFields.priority,
                if (masterFields.dtstartIsAllDay) 1 else 0,
                masterFields.dtstartEpochMs,
                masterFields.dtstartDate,
                masterFields.durationSpec,
                if (masterFields.dueIsAllDay) 1 else 0,
                masterFields.dueEpochMs,
                masterFields.dueDate,
                masterFields.effectiveDueEpochMs,
                masterFields.timezoneId,
                if (masterFields.isFloating) 1 else 0,
                masterFields.completedAtMs,
                masterFields.parentUid,
                masterFields.rrule,
                masterFields.reminderMinutes,
                nextStatus.storageKey,
                now,
                master.id,
            )

            // 3) 登记 PENDING 日志（冻结实际 master_generation）
            tx.exec(
                """INSERT INTO todo_recurrence_ops
                   (master_todo_id, slot_key, origin_calendar_id, master_uid, master_href, master_etag,
                    master_generation, origin_rrule, expected_next_due, expected_next_rrule,
                    archive_uid, archive_href, archive_todo_id, archive_etag, archive_content_fp,
                    state, last_error, created_at_ms, updated_at_ms)
                   VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, NULL, ?, ?, NULL, ?, ?)""",
                master.id,
                slotKey,
                originCalendarId,
                masterUid,
                masterHref,
                masterEtag,
                masterOutbox.generation,
                originRrule,
                expectedNextDue,
                expectedNextRrule,
                archiveUid,
                archiveHref,
                archive.id,
                archiveFp,
                TodoRecurrenceOpState.PENDING.storageKey,
                now,
                now,
            )
            val savedArchive = tx.selectTodoById(archive.id) ?: archive
            val savedMaster = tx.selectTodoById(master.id) ?: master
            val savedOp = tx.query(
                "SELECT master_todo_id, slot_key, origin_calendar_id, master_uid, master_href, master_etag, " +
                    "master_generation, origin_rrule, expected_next_due, expected_next_rrule, " +
                    "archive_uid, archive_href, archive_todo_id, archive_etag, archive_content_fp, " +
                    "state, last_error, created_at_ms, updated_at_ms " +
                    "FROM todo_recurrence_ops WHERE master_todo_id = ? AND slot_key = ? LIMIT 1",
                master.id,
                slotKey,
            ) {
                TodoRecurrenceOpRecord(
                    masterTodoId = it.string(0),
                    slotKey = it.string(1),
                    originCalendarId = it.string(2),
                    masterUid = it.string(3),
                    masterHref = it.stringOrNull(4),
                    masterEtag = it.stringOrNull(5),
                    masterGeneration = it.long(6),
                    originRrule = it.string(7),
                    expectedNextDue = it.stringOrNull(8),
                    expectedNextRrule = it.stringOrNull(9),
                    archiveUid = it.string(10),
                    archiveHref = it.string(11),
                    archiveTodoId = it.stringOrNull(12),
                    archiveEtag = it.stringOrNull(13),
                    archiveContentFp = it.stringOrNull(14),
                    state = TodoRecurrenceOpState.fromStorageKey(it.string(15)),
                    lastError = it.stringOrNull(16),
                    createdAtMs = it.long(17),
                    updatedAtMs = it.long(18),
                )
            }.first()
            Triple(savedArchive, savedMaster, savedOp)
        }
    }

    /** 仅更新 `etag` 与标签配对（如 GET 复核补强弱标签或旧配对缺失）。 */
    fun refreshVerifiedEtag(
        id: String,
        remoteHref: String,
        etag: String,
        contentFp: String,
        source: TagPairSource = TagPairSource.GET,
        generation: Long = 0L,
    ) {
        val now = clock()
        db.transaction { tx ->
            tx.exec(
                "UPDATE todos SET etag = ?, updated_at_ms = ? WHERE id = ? AND remote_href = ?",
                etag,
                now,
                id,
                remoteHref,
            )
            if (contentFp.isNotBlank()) {
                safety.reclaimOtherTagPairsInTx(tx, id, remoteHref, etag)
                safety.recordTagPairInTx(tx, id, remoteHref, etag, contentFp, source, generation)
            }
        }
    }

    private fun SqlTx.applyKeepRemote(
        id: String,
        fields: TodoFields,
        contentFp: String?,
        now: Long,
    ): TodoRecord? {
        val existing = selectTodoById(id) ?: throw NoSuchElementException("待办不存在：$id")
        check(existing.syncStatus == ResourceSyncStatus.CONFLICT || existing.syncStatus == ResourceSyncStatus.ERROR) {
            "待办当前不是冲突/错误状态：${existing.syncStatus}"
        }
        requireUserTodoWritable(existing.calendarId)
        val conflictHref = existing.conflictRemoteHref ?: existing.remoteHref
        check(conflictHref == null || isDirectTodoMember(existing.calendarId, conflictHref)) { "冲突路径不属于当前清单" }
        // 释放在途路径后重读曾被过滤的成员，即使服务器的 ctag 没有变化。
        requestTodoReconcile(existing.calendarId)
        exec("DELETE FROM todo_outbox WHERE todo_id = ?", id)
        safety.clearPutAttemptsInTx(this, id)
        safety.clearRecreateBaselinesInTx(this, id)
        if (existing.conflictRemoteDeleted) {
            markActiveRecurrenceOpsConflictInTx(id, DEFAULT_REMOTE_MASTER_DELETED_REASON, now)
            exec("DELETE FROM todos WHERE id = ?", id)
            return null
        }
        val remoteIcs = existing.conflictRemoteIcs
            ?: throw IllegalStateException("缺少远端冲突快照，无法执行保留远端：$id")
        val nextHref = existing.conflictRemoteHref ?: existing.remoteHref
        val nextEtag = existing.conflictRemoteEtag
        exec(
            """UPDATE todos
               SET remote_href = ?, etag = ?, version = version + 1, icalendar_data = ?,
                   summary = ?, description = ?, status = ?, percent_complete = ?, priority = ?,
                   dtstart_is_all_day = ?, dtstart_epoch_ms = ?, dtstart_date = ?, duration_spec = ?,
                   due_is_all_day = ?, due_epoch_ms = ?, due_date = ?, effective_due_epoch_ms = ?,
                   timezone_id = ?, is_floating = ?, completed_at_ms = ?, parent_uid = ?,
                   rrule = ?, reminder_minutes = ?,
                   sync_status = ?, conflict_remote_ics = NULL, conflict_remote_etag = NULL,
                   conflict_remote_href = NULL, conflict_remote_deleted = 0,
                   last_error = NULL, deleted_at_ms = NULL, updated_at_ms = ?
               WHERE id = ?""",
            nextHref,
            nextEtag,
            remoteIcs,
            fields.summary,
            fields.description,
            fields.status,
            fields.percentComplete,
            fields.priority,
            if (fields.dtstartIsAllDay) 1 else 0,
            fields.dtstartEpochMs,
            fields.dtstartDate,
            fields.durationSpec,
            if (fields.dueIsAllDay) 1 else 0,
            fields.dueEpochMs,
            fields.dueDate,
            fields.effectiveDueEpochMs,
            fields.timezoneId,
            if (fields.isFloating) 1 else 0,
            fields.completedAtMs,
            fields.parentUid,
            fields.rrule,
            fields.reminderMinutes,
            ResourceSyncStatus.CLEAN.storageKey,
            now,
            id,
        )
        if (!nextHref.isNullOrBlank() && !nextEtag.isNullOrBlank() && !contentFp.isNullOrBlank()) {
            safety.recordTagPairInTx(this, id, nextHref, nextEtag, contentFp, TagPairSource.RESTORE, 0L)
        }
        return selectTodoById(id)
    }

    private fun SqlTx.wouldCreateParentCycleInTx(
        calendarId: String,
        todoUid: String,
        candidateParentUid: String,
    ): Boolean {
        if (todoUid.isBlank() || candidateParentUid.isBlank()) return false
        if (candidateParentUid == todoUid) return true
        val visited = mutableSetOf<String>()
        var current: String? = candidateParentUid
        while (current != null && visited.add(current)) {
            if (current == todoUid) return true
            current = query(
                """SELECT parent_uid FROM todos
                   WHERE calendar_id = ? AND uid = ?
                     AND deleted_at_ms IS NULL AND sync_status != ?
                   LIMIT 1""",
                calendarId,
                current,
                ResourceSyncStatus.DELETED_LOCAL.storageKey,
            ) { it.stringOrNull(0) }.firstOrNull()
        }
        return false
    }

    private fun SqlTx.hasActiveParentOrChildInTx(
        calendarId: String,
        uid: String?,
        parentUid: String?,
    ): Boolean {
        if (!parentUid.isNullOrBlank()) {
            val hasParent = query(
                """SELECT 1 FROM todos
                   WHERE calendar_id = ? AND uid = ?
                     AND deleted_at_ms IS NULL AND sync_status != ?
                   LIMIT 1""",
                calendarId,
                parentUid,
                ResourceSyncStatus.DELETED_LOCAL.storageKey,
            ) { it.long(0) }.isNotEmpty()
            if (hasParent) return true
        }
        if (!uid.isNullOrBlank()) {
            val hasChild = query(
                """SELECT 1 FROM todos
                   WHERE calendar_id = ? AND parent_uid = ?
                     AND deleted_at_ms IS NULL AND sync_status != ?
                   LIMIT 1""",
                calendarId,
                uid,
                ResourceSyncStatus.DELETED_LOCAL.storageKey,
            ) { it.long(0) }.isNotEmpty()
            if (hasChild) return true
        }
        return false
    }

    /** 清单删除判空：`COUNT(*) WHERE calendar_id = ?`，不筛状态（含已完成、已取消、归档与隔离行）。 */
    override fun countByCalendar(calendarId: String): Long = db.transaction { tx -> countByCalendar(tx, calendarId) }

    /** 同 [countByCalendar]，在调用方事务内执行。 */
    override fun countByCalendar(tx: SqlTx, calendarId: String): Long =
        tx.query("SELECT COUNT(*) FROM todos WHERE calendar_id = ?", calendarId) { it.long(0) }.firstOrNull() ?: 0L

    /** 该清单是否存在处于 CONFLICT 状态的任务（含已完成/归档行，不筛状态）。 */
    override fun hasConflicts(tx: SqlTx, calendarId: String): Boolean =
        tx.query("SELECT 1 FROM todos WHERE calendar_id = ? AND sync_status = ? LIMIT 1", calendarId, ResourceSyncStatus.CONFLICT.storageKey) {
            it.long(0)
        }.firstOrNull() != null

    companion object {
        const val DEFAULT_REMOTE_MASTER_DELETED_REASON = "主任务已被远端删除，请人工核对归档副本"
    }
}

/** 清单管理（docs/DESIGN.md §14.5 判空与依赖复核）对 `todos` 的只读窄接口；由 [TodoRepository] 实现。 */
interface TodoListContents {
    fun countByCalendar(calendarId: String): Long
    fun countByCalendar(tx: SqlTx, calendarId: String): Long
    fun hasConflicts(tx: SqlTx, calendarId: String): Boolean
}

private fun TodoRecord.fields() = TodoFields(
    summary = summary, description = description, status = status, percentComplete = percentComplete,
    priority = priority, dtstartIsAllDay = dtstartIsAllDay, dtstartEpochMs = dtstartEpochMs,
    dtstartDate = dtstartDate, durationSpec = durationSpec, dueIsAllDay = dueIsAllDay,
    dueEpochMs = dueEpochMs, dueDate = dueDate, effectiveDueEpochMs = effectiveDueEpochMs,
    timezoneId = timezoneId, isFloating = isFloating, completedAtMs = completedAtMs,
    parentUid = parentUid, rrule = rrule, reminderMinutes = reminderMinutes,
)

private const val TODO_COLUMNS =
    "id, calendar_id, uid, remote_href, etag, version, icalendar_data, " +
        "summary, description, status, percent_complete, priority, " +
        "dtstart_is_all_day, dtstart_epoch_ms, dtstart_date, duration_spec, " +
        "due_is_all_day, due_epoch_ms, due_date, effective_due_epoch_ms, " +
        "timezone_id, is_floating, completed_at_ms, parent_uid, rrule, reminder_minutes, " +
        "quarantine_reason, sync_status, conflict_remote_ics, conflict_remote_etag, " +
        "conflict_remote_href, conflict_remote_deleted, last_error, deleted_at_ms, created_at_ms, updated_at_ms"

private const val SELECT_TODO = "SELECT $TODO_COLUMNS FROM todos"

private fun SqlTx.selectTodoById(id: String): TodoRecord? =
    query("$SELECT_TODO WHERE id = ? LIMIT 1", id) { it.toTodoRecord() }.firstOrNull()

/**
 * 冻结屏障（docs/DESIGN.md §14.5「写保护」）：清单处于远端缺失冻结（`remote_missing = 1`，删除结果不明待核对）时，
 * 任何本地待办写入（新建、编辑、移动、删除、冲突消解、重复推进、硬删）都在写事务内拒绝并抛 [IllegalStateException]，
 * 使事务整体回滚且不产生 outbox / recurrence 记录。不存在的清单 ID 不受此守卫约束（由外键或后续读取处理）。
 */
internal fun SqlTx.requireListWritable(calendarId: String) {
    val frozen = query(
        "SELECT 1 FROM calendars WHERE id = ? AND remote_missing = 1 LIMIT 1", calendarId,
    ) { it.long(0) }.firstOrNull() != null
    check(!frozen) { "清单处于删除待核对状态（远端缺失冻结），禁止写入待办：$calendarId" }
}

internal fun SqlTx.requireUserTodoWritable(calendarId: String, newTask: Boolean = false) {
    val calendar = selectCalendarById(calendarId) ?: throw IllegalStateException("清单不存在：$calendarId")
    check(calendar.canWriteTodo(newTask)) {
        "清单当前不可写入待办：$calendarId"
    }
}

private fun SqlTx.selectTodoByHref(calendarId: String, href: String): TodoRecord? =
    query(
        "$SELECT_TODO WHERE calendar_id = ? AND remote_href = ? LIMIT 1",
        calendarId,
        href,
    ) { it.toTodoRecord() }.firstOrNull()

private fun SqlTx.insertTodo(t: TodoRecord) {
    exec(
        """INSERT INTO todos
           (id, calendar_id, uid, remote_href, etag, version, icalendar_data,
            summary, description, status, percent_complete, priority,
            dtstart_is_all_day, dtstart_epoch_ms, dtstart_date, duration_spec,
            due_is_all_day, due_epoch_ms, due_date, effective_due_epoch_ms,
            timezone_id, is_floating, completed_at_ms, parent_uid, rrule, reminder_minutes,
            quarantine_reason, sync_status, conflict_remote_ics, conflict_remote_etag,
            conflict_remote_href, conflict_remote_deleted, last_error, deleted_at_ms, created_at_ms, updated_at_ms)
           VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""",
        t.id,
        t.calendarId,
        t.uid,
        t.remoteHref,
        t.etag,
        t.version,
        t.icalendarData,
        t.summary,
        t.description,
        t.status,
        t.percentComplete,
        t.priority,
        if (t.dtstartIsAllDay) 1 else 0,
        t.dtstartEpochMs,
        t.dtstartDate,
        t.durationSpec,
        if (t.dueIsAllDay) 1 else 0,
        t.dueEpochMs,
        t.dueDate,
        t.effectiveDueEpochMs,
        t.timezoneId,
        if (t.isFloating) 1 else 0,
        t.completedAtMs,
        t.parentUid,
        t.rrule,
        t.reminderMinutes,
        t.quarantineReason,
        t.syncStatus.storageKey,
        t.conflictRemoteIcs,
        t.conflictRemoteEtag,
        t.conflictRemoteHref,
        if (t.conflictRemoteDeleted) 1 else 0,
        t.lastError,
        t.deletedAtMs,
        t.createdAtMs,
        t.updatedAtMs,
    )
}

private fun SqlRow.toTodoRecord(): TodoRecord = TodoRecord(
    id = string(0),
    calendarId = string(1),
    uid = stringOrNull(2),
    remoteHref = stringOrNull(3),
    etag = stringOrNull(4),
    version = long(5).toInt(),
    icalendarData = string(6),
    summary = string(7),
    description = stringOrNull(8),
    status = string(9),
    percentComplete = intOrNull(10),
    priority = long(11).toInt(),
    dtstartIsAllDay = bool(12),
    dtstartEpochMs = longOrNull(13),
    dtstartDate = stringOrNull(14),
    durationSpec = stringOrNull(15),
    dueIsAllDay = bool(16),
    dueEpochMs = longOrNull(17),
    dueDate = stringOrNull(18),
    effectiveDueEpochMs = longOrNull(19),
    timezoneId = stringOrNull(20),
    isFloating = bool(21),
    completedAtMs = longOrNull(22),
    parentUid = stringOrNull(23),
    rrule = stringOrNull(24),
    reminderMinutes = intOrNull(25),
    quarantineReason = stringOrNull(26),
    syncStatus = ResourceSyncStatus.fromStorageKey(string(27)),
    conflictRemoteIcs = stringOrNull(28),
    conflictRemoteEtag = stringOrNull(29),
    conflictRemoteHref = stringOrNull(30),
    conflictRemoteDeleted = bool(31),
    lastError = stringOrNull(32),
    deletedAtMs = longOrNull(33),
    createdAtMs = long(34),
    updatedAtMs = long(35),
)
