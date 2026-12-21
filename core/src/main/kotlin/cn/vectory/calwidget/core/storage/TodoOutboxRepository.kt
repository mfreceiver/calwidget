package cn.vectory.calwidget.core.storage

/** `todo_outbox` 行记录（完整映射全部列）。 */
data class TodoOutboxRecord(
    val id: Long,
    val todoId: String,
    val generation: Long,
    val opKind: ResourceOpKind,
    val targetCalendarId: String,
    val targetHref: String?,
    val oldCalendarId: String?,
    val oldRemoteHref: String?,
    val oldEtag: String?,
    val confirmedTargetHref: String?,
    val confirmedTargetIcs: String?,
    val confirmedTargetEtag: String?,
    val sourceDeleted: Boolean,
    val sourceDeleteEtag: String?,
    val attemptCount: Int,
    val lastError: String?,
    val nextAttemptAtMs: Long?,
    val createdAtMs: Long,
) {
    /** MOVE 步骤 1 已获确认、仅剩源资源清理阶段。 */
    val isMoveCleanupOnly: Boolean
        get() = opKind == ResourceOpKind.MOVE && targetHref == null && confirmedTargetHref != null
}

/** 待办新本地操作意图（尚未与既有 `todo_outbox` 合并）。 */
internal sealed interface NewTodoOp {
    data class Create(val calendarId: String, val href: String) : NewTodoOp
    data class Update(val targetCalendarId: String, val href: String? = null) : NewTodoOp
    data class Delete(val remoteHref: String? = null, val etag: String? = null) : NewTodoOp
}

/**
 * `todo_outbox` 仓储：实现与 `docs/DESIGN.md §4.2` / `§13.3` 完全等价的合并状态机与操作世代护栏。
 *
 * - `CREATE + UPDATE(含换集合)` → 保持 `CREATE`，更新目标与路径，清零退避
 * - `CREATE + DELETE` → 删除 outbox 并物理删除 `todos` 行（若已有未拒 PUT 尝试则转为清理墓碑 `DELETE`）
 * - `UPDATE + MOVE` → 升级 `MOVE`，保留最初 `old_*`
 * - `MOVE + UPDATE(换回原集合)` → 退化回 `UPDATE`，恢复 `old_remote_href`
 * - `UPDATE/MOVE + DELETE` → 转为 `DELETE`（`MOVE` 态保留源 `old_*`、`source_deleted`、`source_delete_etag`）
 */
class TodoOutboxRepository(
    private val db: SqlDatabase,
    private val clock: () -> Long = System::currentTimeMillis,
) : TodoListOutbox {

    fun get(todoId: String): TodoOutboxRecord? = db.transaction { tx -> tx.selectTodoOutbox(todoId) }

    fun listAll(): List<TodoOutboxRecord> = db.transaction { tx ->
        tx.query("$SELECT_TODO_OUTBOX ORDER BY created_at_ms, id") { it.toTodoOutboxRecord() }
    }

    /**
     * 该清单是否仍有待决待办操作（docs/DESIGN.md §14.5「依赖」）：按任务归属（`todo_id → todos.calendar_id`）、
     * 移入 / 移出目标（`target_calendar_id`、`old_calendar_id`）与已落盘的 PUT 尝试记录（`todo_put_attempts.calendar_id`）
     * 全部引用判断，任一命中即为有待决。
     */
    override fun hasPendingForCalendar(tx: SqlTx, calendarId: String): Boolean =
        tx.query(
            """SELECT 1 FROM todo_outbox o
               WHERE EXISTS (SELECT 1 FROM todos t WHERE t.id = o.todo_id AND t.calendar_id = ?)
                  OR o.target_calendar_id = ?
                  OR o.old_calendar_id = ?
                  OR EXISTS (SELECT 1 FROM todo_put_attempts a WHERE a.todo_id = o.todo_id AND a.calendar_id = ?)
               LIMIT 1""",
            calendarId, calendarId, calendarId, calendarId,
        ) { it.long(0) }.firstOrNull() != null

    /**
     * 到期待推送条目：写入优先，同级按入队时间与自增 ID 排序。
     *
     * 删除屏障（docs/DESIGN.md §14.5）：任一引用（待办所属、源 / 目标清单、已尝试路径）指向 `remote_missing = 1`
     * 冻结清单的条目不出现在待推送列表里——冻结期间不发任何写请求，条目原样保留到解冻或清理之后。
     * 与 [hasPendingForCalendar] 的引用判断保持一致。
     */
    fun listDue(nowMs: Long): List<TodoOutboxRecord> = db.transaction { tx ->
        tx.query(
            "$SELECT_TODO_OUTBOX WHERE (next_attempt_at_ms IS NULL OR next_attempt_at_ms <= ?) AND NOT EXISTS (" +
                "SELECT 1 FROM calendars c WHERE c.remote_missing = 1 AND (" +
                "c.id = todo_outbox.target_calendar_id OR c.id = todo_outbox.old_calendar_id" +
                " OR EXISTS (SELECT 1 FROM todos t WHERE t.id = todo_outbox.todo_id AND t.calendar_id = c.id)" +
                " OR EXISTS (SELECT 1 FROM todo_put_attempts a WHERE a.todo_id = todo_outbox.todo_id AND a.calendar_id = c.id))) " +
                "ORDER BY op_kind = 'DELETE', created_at_ms, id",
            nowMs,
        ) { it.toTodoOutboxRecord() }
    }

    fun enqueueCreate(todoId: String, targetCalendarId: String, targetHref: String): TodoOutboxRecord =
        db.transaction { tx ->
            val snapshot = tx.requireTodoMeta(todoId)
            val existing = tx.selectTodoOutbox(todoId)
            val merged = checkNotNull(
                merge(
                    existing = existing,
                    currentCalendarId = snapshot.calendarId,
                    currentRemoteHref = snapshot.remoteHref,
                    currentEtag = snapshot.etag,
                    newOp = NewTodoOp.Create(targetCalendarId, targetHref),
                    nowMs = clock(),
                    todoId = todoId,
                ),
            )
            tx.writeTodoOutbox(merged)
        }

    fun enqueueUpdate(
        todoId: String,
        targetCalendarId: String,
        targetHref: String? = null,
        currentCalendarId: String? = null,
        currentRemoteHref: String? = null,
        currentEtag: String? = null,
    ): TodoOutboxRecord = db.transaction { tx ->
        val snapshot = tx.requireTodoMeta(todoId)
        val existing = tx.selectTodoOutbox(todoId)
        val merged = checkNotNull(
            merge(
                existing = existing,
                currentCalendarId = currentCalendarId ?: snapshot.calendarId,
                currentRemoteHref = currentRemoteHref ?: snapshot.remoteHref,
                currentEtag = currentEtag ?: snapshot.etag,
                newOp = NewTodoOp.Update(targetCalendarId, targetHref),
                nowMs = clock(),
                todoId = todoId,
            ),
        )
        tx.writeTodoOutbox(merged)
    }

    fun enqueueMove(
        todoId: String,
        targetCalendarId: String,
        targetHref: String? = null,
        oldCalendarId: String? = null,
        oldRemoteHref: String? = null,
        oldEtag: String? = null,
    ): TodoOutboxRecord = db.transaction { tx ->
        val snapshot = tx.requireTodoMeta(todoId)
        val existing = tx.selectTodoOutbox(todoId)
        val merged = checkNotNull(
            merge(
                existing = existing,
                currentCalendarId = oldCalendarId ?: snapshot.calendarId,
                currentRemoteHref = oldRemoteHref ?: snapshot.remoteHref,
                currentEtag = oldEtag ?: snapshot.etag,
                newOp = NewTodoOp.Update(targetCalendarId, targetHref),
                nowMs = clock(),
                todoId = todoId,
            ),
        )
        tx.writeTodoOutbox(merged)
    }

    /**
     * 入队删除并执行合并。
     * - `CREATE + DELETE` 且无可能落盘的未拒尝试时：删除 `todo_outbox` 与 `todos` 行并返回 `null`；
     * - 否则写入合并后的 `DELETE` 记录并返回。
     */
    fun enqueueDelete(
        todoId: String,
        remoteHref: String? = null,
        etag: String? = null,
        unconfirmedCreateLanded: Boolean? = null,
    ): TodoOutboxRecord? = db.transaction { tx ->
        val snapshot = tx.requireTodoMeta(todoId)
        val existing = tx.selectTodoOutbox(todoId)
        val landed = unconfirmedCreateLanded ?: tx.hasUnrejectedTodoPutAttempt(todoId)
        val merged = merge(
            existing = existing,
            currentCalendarId = snapshot.calendarId,
            currentRemoteHref = snapshot.remoteHref,
            currentEtag = snapshot.etag,
            newOp = NewTodoOp.Delete(remoteHref, etag),
            nowMs = clock(),
            unconfirmedCreateLanded = landed,
            todoId = todoId,
        )
        if (merged == null) {
            tx.exec("DELETE FROM todo_outbox WHERE todo_id = ?", todoId)
            tx.exec("DELETE FROM todos WHERE id = ?", todoId)
            null
        } else {
            tx.writeTodoOutbox(merged)
        }
    }

    /** 记录一次推送退避（世代护栏：只更新仍是 [generation] 的待办）。 */
    fun recordBackoff(todoId: String, generation: Long, nextAttemptAtMs: Long, error: String): Boolean =
        db.transaction { tx ->
            tx.exec(
                """UPDATE todo_outbox
                   SET attempt_count = attempt_count + 1, next_attempt_at_ms = ?, last_error = ?
                   WHERE todo_id = ? AND generation = ?""",
                nextAttemptAtMs, error, todoId, generation,
            )
            tx.changes() > 0
        }

    /**
     * 记录步骤 1 已获确认的目标副本（世代护栏）。
     * 对 `MOVE` 操作同时将 `target_href` 置空，进入仅清理源副本阶段。
     */
    fun markConfirmedTarget(
        todoId: String,
        generation: Long,
        targetHref: String,
        targetIcs: String,
        targetEtag: String?,
    ): Boolean = db.transaction { tx ->
        tx.exec(
            """UPDATE todo_outbox
               SET confirmed_target_href = ?,
                   confirmed_target_ics = ?,
                   confirmed_target_etag = ?,
                   target_href = CASE WHEN op_kind = 'MOVE' THEN NULL ELSE target_href END
               WHERE todo_id = ? AND generation = ?""",
            targetHref, targetIcs, targetEtag, todoId, generation,
        )
        tx.changes() > 0
    }

    /** 源 `DELETE` 发包前落库 `If-Match` 强标签（世代护栏且要求源尚未标记已删）。 */
    fun recordSourceDeleteRequest(todoId: String, generation: Long, expectedEtag: String): Boolean {
        require(isStrongEtag(expectedEtag)) { "源 DELETE If-Match 标签必须为强 ETag：$expectedEtag" }
        return db.transaction { tx ->
            tx.exec(
                """UPDATE todo_outbox
                   SET source_delete_etag = ?
                   WHERE todo_id = ? AND generation = ? AND op_kind IN ('MOVE', 'DELETE') AND source_deleted = 0""",
                expectedEtag, todoId, generation,
            )
            tx.changes() > 0
        }
    }

    /** 源 `DELETE` 已获成功确认（世代护栏），清除悬而未决的 `source_delete_etag`。 */
    fun markSourceDeleted(todoId: String, generation: Long): Boolean = db.transaction { tx ->
        tx.exec(
            """UPDATE todo_outbox
               SET source_deleted = 1, source_delete_etag = NULL
               WHERE todo_id = ? AND generation = ? AND op_kind IN ('MOVE', 'DELETE')""",
            todoId, generation,
        )
        tx.changes() > 0
    }

    /** 仅当 outbox 仍属于 [generation] 时移除该条目。 */
    fun complete(todoId: String, generation: Long): Boolean = db.transaction { tx ->
        tx.exec("DELETE FROM todo_outbox WHERE todo_id = ? AND generation = ?", todoId, generation)
        tx.changes() > 0
    }

    /** 纯合并函数（`docs/DESIGN.md §4.2` 状态机）。返回 `null` 表示 `CREATE + DELETE` 抵消。 */
    internal fun merge(
        existing: TodoOutboxRecord?,
        currentCalendarId: String,
        currentRemoteHref: String?,
        currentEtag: String?,
        newOp: NewTodoOp,
        nowMs: Long = clock(),
        unconfirmedCreateLanded: Boolean = false,
        todoId: String? = existing?.todoId,
    ): TodoOutboxRecord? {
        val id = todoId ?: throw IllegalArgumentException("todoId 不能为空")
        val merged = merge0(existing, id, currentCalendarId, currentRemoteHref, currentEtag, newOp, nowMs, unconfirmedCreateLanded)
            ?: return null
        if (existing == null) return merged
        val retargeted = merged.opKind != existing.opKind ||
            merged.targetCalendarId != existing.targetCalendarId ||
            merged.targetHref != existing.targetHref
        return merged.copy(generation = if (retargeted) existing.generation + 1 else existing.generation)
    }

    internal fun enqueueInTx(
        tx: SqlTx,
        todoId: String,
        currentCalendarId: String,
        currentRemoteHref: String?,
        currentEtag: String?,
        newOp: NewTodoOp,
        nowMs: Long = clock(),
        unconfirmedCreateLanded: Boolean? = null,
    ): TodoOutboxRecord? {
        val existing = tx.selectTodoOutbox(todoId)
        val landed = unconfirmedCreateLanded ?: if (newOp is NewTodoOp.Delete) tx.hasUnrejectedTodoPutAttempt(todoId) else false
        val merged = merge(
            existing = existing,
            currentCalendarId = currentCalendarId,
            currentRemoteHref = currentRemoteHref,
            currentEtag = currentEtag,
            newOp = newOp,
            nowMs = nowMs,
            unconfirmedCreateLanded = landed,
            todoId = todoId,
        )
        if (merged == null) {
            tx.exec("DELETE FROM todo_outbox WHERE todo_id = ?", todoId)
            tx.exec("DELETE FROM todos WHERE id = ?", todoId)
            return null
        }
        return tx.writeTodoOutbox(merged)
    }

    private fun merge0(
        existing: TodoOutboxRecord?,
        todoId: String,
        currentCalendarId: String,
        currentRemoteHref: String?,
        currentEtag: String?,
        newOp: NewTodoOp,
        nowMs: Long,
        unconfirmedCreateLanded: Boolean,
    ): TodoOutboxRecord? = when (newOp) {
        is NewTodoOp.Create -> when (existing?.opKind) {
            null -> buildRecord(todoId, ResourceOpKind.CREATE, newOp.calendarId, newOp.href, null, null, null, nowMs)
            ResourceOpKind.CREATE -> existing.copy(
                targetCalendarId = newOp.calendarId,
                targetHref = newOp.href,
                attemptCount = 0,
                lastError = null,
                nextAttemptAtMs = nowMs,
            )
            ResourceOpKind.UPDATE, ResourceOpKind.MOVE, ResourceOpKind.DELETE ->
                throw IllegalStateException("todo_outbox 状态不一致：待办 $todoId 已有 ${existing.opKind}，不能再 CREATE")
        }

        is NewTodoOp.Update -> when (existing?.opKind) {
            null -> {
                val href = newOp.href ?: currentRemoteHref
                if (newOp.targetCalendarId == currentCalendarId) {
                    buildRecord(todoId, ResourceOpKind.UPDATE, currentCalendarId, href, null, null, null, nowMs)
                } else {
                    buildRecord(
                        todoId = todoId,
                        opKind = ResourceOpKind.MOVE,
                        targetCalendarId = newOp.targetCalendarId,
                        targetHref = href,
                        oldCalendarId = currentCalendarId,
                        oldRemoteHref = currentRemoteHref,
                        oldEtag = currentEtag,
                        nowMs = nowMs,
                    )
                }
            }
            ResourceOpKind.CREATE -> existing.copy(
                targetCalendarId = newOp.targetCalendarId,
                targetHref = newOp.href ?: existing.targetHref,
                attemptCount = 0,
                lastError = null,
                nextAttemptAtMs = nowMs,
            )
            ResourceOpKind.UPDATE -> {
                if (newOp.targetCalendarId == existing.targetCalendarId) {
                    existing.copy(
                        targetHref = newOp.href ?: existing.targetHref,
                        attemptCount = 0,
                        lastError = null,
                        nextAttemptAtMs = nowMs,
                    )
                } else {
                    buildRecord(
                        todoId = todoId,
                        opKind = ResourceOpKind.MOVE,
                        targetCalendarId = newOp.targetCalendarId,
                        targetHref = newOp.href ?: existing.targetHref,
                        oldCalendarId = existing.targetCalendarId,
                        oldRemoteHref = currentRemoteHref ?: existing.targetHref,
                        oldEtag = currentEtag,
                        nowMs = nowMs,
                    )
                }
            }
            ResourceOpKind.MOVE -> {
                if (existing.isMoveCleanupOnly && newOp.targetCalendarId != existing.targetCalendarId) {
                    throw IllegalStateException(SOURCE_CLEANUP_PENDING)
                }
                val href = if (existing.isMoveCleanupOnly) null else newOp.href ?: existing.targetHref ?: currentRemoteHref
                if (newOp.targetCalendarId == existing.oldCalendarId) {
                    buildRecord(
                        todoId = todoId,
                        opKind = ResourceOpKind.UPDATE,
                        targetCalendarId = newOp.targetCalendarId,
                        targetHref = existing.oldRemoteHref ?: currentRemoteHref ?: href,
                        oldCalendarId = null,
                        oldRemoteHref = null,
                        oldEtag = null,
                        nowMs = nowMs,
                    )
                } else {
                    existing.copy(
                        targetCalendarId = newOp.targetCalendarId,
                        targetHref = href,
                        attemptCount = 0,
                        lastError = null,
                        nextAttemptAtMs = nowMs,
                    )
                }
            }
            ResourceOpKind.DELETE ->
                throw IllegalStateException("todo_outbox 状态不一致：待办 $todoId 已删除，不能再修改")
        }

        is NewTodoOp.Delete -> when (existing?.opKind) {
            null -> buildRecord(
                todoId = todoId,
                opKind = ResourceOpKind.DELETE,
                targetCalendarId = currentCalendarId,
                targetHref = null,
                oldCalendarId = null,
                oldRemoteHref = newOp.remoteHref ?: currentRemoteHref,
                oldEtag = newOp.etag ?: currentEtag,
                nowMs = nowMs,
            )
            ResourceOpKind.CREATE -> if (unconfirmedCreateLanded && existing.targetHref != null) {
                buildRecord(
                    todoId = todoId,
                    opKind = ResourceOpKind.DELETE,
                    targetCalendarId = existing.targetCalendarId,
                    targetHref = null,
                    oldCalendarId = null,
                    oldRemoteHref = existing.targetHref,
                    oldEtag = null,
                    nowMs = nowMs,
                )
            } else {
                null
            }
            ResourceOpKind.UPDATE -> buildRecord(
                todoId = todoId,
                opKind = ResourceOpKind.DELETE,
                targetCalendarId = existing.targetCalendarId,
                targetHref = null,
                oldCalendarId = null,
                oldRemoteHref = newOp.remoteHref ?: currentRemoteHref ?: existing.targetHref,
                oldEtag = newOp.etag ?: currentEtag,
                nowMs = nowMs,
            )
            ResourceOpKind.MOVE -> buildRecord(
                todoId = todoId,
                opKind = ResourceOpKind.DELETE,
                targetCalendarId = existing.oldCalendarId ?: currentCalendarId,
                targetHref = null,
                oldCalendarId = existing.oldCalendarId,
                oldRemoteHref = existing.oldRemoteHref ?: newOp.remoteHref ?: currentRemoteHref,
                oldEtag = existing.oldEtag ?: newOp.etag ?: currentEtag,
                nowMs = nowMs,
            ).copy(
                sourceDeleted = existing.sourceDeleted,
                sourceDeleteEtag = existing.sourceDeleteEtag,
            )
            ResourceOpKind.DELETE -> existing
        }
    }

    private fun buildRecord(
        todoId: String,
        opKind: ResourceOpKind,
        targetCalendarId: String,
        targetHref: String?,
        oldCalendarId: String?,
        oldRemoteHref: String?,
        oldEtag: String?,
        nowMs: Long,
    ): TodoOutboxRecord = TodoOutboxRecord(
        id = 0L,
        todoId = todoId,
        generation = 0L,
        opKind = opKind,
        targetCalendarId = targetCalendarId,
        targetHref = targetHref,
        oldCalendarId = oldCalendarId,
        oldRemoteHref = oldRemoteHref,
        oldEtag = oldEtag,
        confirmedTargetHref = null,
        confirmedTargetIcs = null,
        confirmedTargetEtag = null,
        sourceDeleted = false,
        sourceDeleteEtag = null,
        attemptCount = 0,
        lastError = null,
        nextAttemptAtMs = nowMs,
        createdAtMs = nowMs,
    )

    companion object {
        internal const val SOURCE_CLEANUP_PENDING = "原集合旧资源尚未清理完成，请先同步后再更换集合"
    }
}

private data class TodoMeta(
    val calendarId: String,
    val remoteHref: String?,
    val etag: String?,
)

private const val TODO_OUTBOX_COLUMNS =
    "id, todo_id, generation, op_kind, target_calendar_id, target_href, " +
        "old_calendar_id, old_remote_href, old_etag, " +
        "confirmed_target_href, confirmed_target_ics, confirmed_target_etag, " +
        "source_deleted, source_delete_etag, attempt_count, last_error, next_attempt_at_ms, created_at_ms"

private const val SELECT_TODO_OUTBOX = "SELECT $TODO_OUTBOX_COLUMNS FROM todo_outbox"

private fun SqlTx.requireTodoMeta(todoId: String): TodoMeta =
    query(
        "SELECT calendar_id, remote_href, etag FROM todos WHERE id = ? LIMIT 1",
        todoId,
    ) { TodoMeta(it.string(0), it.stringOrNull(1), it.stringOrNull(2)) }.firstOrNull()
        ?: throw NoSuchElementException("待办不存在：$todoId")

private fun SqlTx.hasUnrejectedTodoPutAttempt(todoId: String): Boolean =
    query(
        "SELECT 1 FROM todo_put_attempts WHERE todo_id = ? AND result != ? LIMIT 1",
        todoId, ResourcePutResult.REJECTED.name,
    ) { it.long(0) }.isNotEmpty()

internal fun SqlTx.selectTodoOutbox(todoId: String): TodoOutboxRecord? =
    query("$SELECT_TODO_OUTBOX WHERE todo_id = ? LIMIT 1", todoId) { it.toTodoOutboxRecord() }.firstOrNull()

internal fun SqlTx.writeTodoOutbox(entry: TodoOutboxRecord): TodoOutboxRecord {
    val stored = selectTodoOutbox(entry.todoId)
    val history = query(
        "SELECT IFNULL(MAX(generation), 0) FROM todo_put_attempts WHERE todo_id = ?",
        entry.todoId,
    ) { it.long(0) }.first()
    val generation = when {
        stored == null -> maxOf(history + 1L, 1L)
        entry.generation > stored.generation -> maxOf(entry.generation, history + 1L)
        stored.generation == 0L -> maxOf(history, 1L)
        else -> stored.generation
    }
    val resolved = entry.copy(generation = generation)
    exec(
        """INSERT INTO todo_outbox
           (todo_id, generation, op_kind, target_calendar_id, target_href,
            old_calendar_id, old_remote_href, old_etag,
            confirmed_target_href, confirmed_target_ics, confirmed_target_etag,
            source_deleted, source_delete_etag, attempt_count, last_error, next_attempt_at_ms, created_at_ms)
           VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
           ON CONFLICT(todo_id) DO UPDATE SET
               generation = excluded.generation,
               op_kind = excluded.op_kind,
               target_calendar_id = excluded.target_calendar_id,
               target_href = excluded.target_href,
               old_calendar_id = excluded.old_calendar_id,
               old_remote_href = excluded.old_remote_href,
               old_etag = excluded.old_etag,
               confirmed_target_href = excluded.confirmed_target_href,
               confirmed_target_ics = excluded.confirmed_target_ics,
               confirmed_target_etag = excluded.confirmed_target_etag,
               source_deleted = excluded.source_deleted,
               source_delete_etag = excluded.source_delete_etag,
               attempt_count = excluded.attempt_count,
               last_error = excluded.last_error,
               next_attempt_at_ms = excluded.next_attempt_at_ms""",
        resolved.todoId,
        resolved.generation,
        resolved.opKind.storageKey,
        resolved.targetCalendarId,
        resolved.targetHref,
        resolved.oldCalendarId,
        resolved.oldRemoteHref,
        resolved.oldEtag,
        resolved.confirmedTargetHref,
        resolved.confirmedTargetIcs,
        resolved.confirmedTargetEtag,
        if (resolved.sourceDeleted) 1 else 0,
        resolved.sourceDeleteEtag,
        resolved.attemptCount,
        resolved.lastError,
        resolved.nextAttemptAtMs,
        resolved.createdAtMs,
    )
    return selectTodoOutbox(resolved.todoId) ?: resolved
}

private fun SqlRow.toTodoOutboxRecord(): TodoOutboxRecord = TodoOutboxRecord(
    id = long(0),
    todoId = string(1),
    generation = long(2),
    opKind = ResourceOpKind.fromStorageKey(string(3)),
    targetCalendarId = string(4),
    targetHref = stringOrNull(5),
    oldCalendarId = stringOrNull(6),
    oldRemoteHref = stringOrNull(7),
    oldEtag = stringOrNull(8),
    confirmedTargetHref = stringOrNull(9),
    confirmedTargetIcs = stringOrNull(10),
    confirmedTargetEtag = stringOrNull(11),
    sourceDeleted = bool(12),
    sourceDeleteEtag = stringOrNull(13),
    attemptCount = long(14).toInt(),
    lastError = stringOrNull(15),
    nextAttemptAtMs = longOrNull(16),
    createdAtMs = long(17),
)

/** 清单管理（docs/DESIGN.md §14.5「依赖」）对待办 outbox 的只读窄接口；由 [TodoOutboxRepository] 实现。 */
interface TodoListOutbox {
    fun hasPendingForCalendar(tx: SqlTx, calendarId: String): Boolean
}
