package cn.vectory.calwidget.core.storage

/** 重复待办「归档 + 推进」两步幂等操作状态（docs/DESIGN.md §13.3–§13.4）。 */
enum class TodoRecurrenceOpState(val storageKey: String) {
    PENDING("PENDING"),
    ARCHIVE_CONFIRMED("ARCHIVE_CONFIRMED"),
    MASTER_CONFIRMED("MASTER_CONFIRMED"),
    DONE("DONE"),
    CONFLICT("CONFLICT"),
    ;

    companion object {
        fun fromStorageKey(key: String): TodoRecurrenceOpState =
            entries.firstOrNull { it.storageKey == key }
                ?: throw IllegalArgumentException("未知的 TodoRecurrenceOpState：$key")
    }
}

/** `todo_recurrence_ops` 行记录（完整映射全部 19 列；该表无外键级联）。 */
data class TodoRecurrenceOpRecord(
    val masterTodoId: String,
    val slotKey: String,
    val originCalendarId: String,
    val masterUid: String,
    val masterHref: String?,
    val masterEtag: String?,
    val masterGeneration: Long,
    val originRrule: String,
    val expectedNextDue: String?,
    val expectedNextRrule: String?,
    val archiveUid: String,
    val archiveHref: String,
    val archiveTodoId: String?,
    val archiveEtag: String?,
    val archiveContentFp: String?,
    val state: TodoRecurrenceOpState,
    val lastError: String?,
    val createdAtMs: Long,
    val updatedAtMs: Long,
) {
    val isActive: Boolean get() = state != TodoRecurrenceOpState.DONE
}

/**
 * `todo_recurrence_ops` 仓储：持久化重复待办「归档 + 推进」两步幂等操作日志。
 *
 * - 表本身**不设外键级联**，主任务被删除或远端移除时仍保留恢复与核对证据；
 * - 主任务存在任意 `state != DONE` 的活跃日志时，[TodoRepository] 禁止对其硬删、跨集合 `MOVE`、
 *   改写 `RRULE`/`COUNT` 或再次完成（普通字段编辑允许并递增 `todos.version`，但冻结原 `master_generation`）。
 */
class TodoRecurrenceOpRepository(
    private val db: SqlDatabase,
    private val clock: () -> Long = System::currentTimeMillis,
) : TodoListRecurrences {

    /**
     * 创建一条 `PENDING` 状态的两步操作日志（冻结原 `master_generation` / `origin_rrule` / 预期推进值）。
     */
    fun createPending(
        masterTodoId: String,
        slotKey: String,
        originCalendarId: String,
        masterUid: String,
        masterHref: String?,
        masterEtag: String?,
        masterGeneration: Long,
        originRrule: String,
        expectedNextDue: String?,
        expectedNextRrule: String?,
        archiveUid: String,
        archiveHref: String,
        archiveTodoId: String? = null,
        archiveEtag: String? = null,
        archiveContentFp: String? = null,
    ): TodoRecurrenceOpRecord {
        require(masterTodoId.isNotBlank()) { "masterTodoId 不能为空" }
        require(slotKey.isNotBlank()) { "slotKey 不能为空" }
        require(originCalendarId.isNotBlank()) { "originCalendarId 不能为空" }
        require(masterUid.isNotBlank()) { "masterUid 不能为空" }
        require(originRrule.isNotBlank()) { "originRrule 不能为空" }
        require(archiveUid.isNotBlank()) { "archiveUid 不能为空" }
        require(archiveHref.isNotBlank()) { "archiveHref 不能为空" }
        val now = clock()
        return db.transaction { tx ->
            tx.exec(
                """INSERT INTO todo_recurrence_ops
                   (master_todo_id, slot_key, origin_calendar_id, master_uid, master_href, master_etag,
                    master_generation, origin_rrule, expected_next_due, expected_next_rrule,
                    archive_uid, archive_href, archive_todo_id, archive_etag, archive_content_fp,
                    state, last_error, created_at_ms, updated_at_ms)
                   VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, NULL, ?, ?)""",
                masterTodoId,
                slotKey,
                originCalendarId,
                masterUid,
                masterHref,
                masterEtag,
                masterGeneration,
                originRrule,
                expectedNextDue,
                expectedNextRrule,
                archiveUid,
                archiveHref,
                archiveTodoId,
                archiveEtag,
                archiveContentFp,
                TodoRecurrenceOpState.PENDING.storageKey,
                now,
                now,
            )
            tx.selectRecurrenceOp(masterTodoId, slotKey)
                ?: throw IllegalStateException("写入 todo_recurrence_ops 后读取失败：$masterTodoId / $slotKey")
        }
    }

    fun get(masterTodoId: String, slotKey: String): TodoRecurrenceOpRecord? = db.transaction { tx ->
        tx.selectRecurrenceOp(masterTodoId, slotKey)
    }

    /** 列出指定主任务全部活跃（`state != DONE`）的操作日志。 */
    fun listActiveForMaster(masterTodoId: String): List<TodoRecurrenceOpRecord> = db.transaction { tx ->
        tx.query(
            "$SELECT_RECURRENCE_OP WHERE master_todo_id = ? AND state != ? ORDER BY created_at_ms, slot_key",
            masterTodoId,
            TodoRecurrenceOpState.DONE.storageKey,
        ) { it.toRecurrenceOpRecord() }
    }

    /** 列出全部活跃（`state != DONE`）的操作日志。 */
    fun listActive(): List<TodoRecurrenceOpRecord> = db.transaction { tx ->
        tx.query(
            "$SELECT_RECURRENCE_OP WHERE state != ? ORDER BY created_at_ms, master_todo_id, slot_key",
            TodoRecurrenceOpState.DONE.storageKey,
        ) { it.toRecurrenceOpRecord() }
    }

    /** 标记归档副本已确认（仅从 `PENDING` / `ARCHIVE_CONFIRMED` / `CONFLICT` 推进，防止从 `MASTER_CONFIRMED`/`DONE` 回退）。 */
    fun markArchiveConfirmed(
        masterTodoId: String,
        slotKey: String,
        archiveTodoId: String?,
        archiveEtag: String?,
        archiveContentFp: String?,
    ): Boolean {
        val now = clock()
        return db.transaction { tx ->
            tx.exec(
                """UPDATE todo_recurrence_ops
                   SET state = ?,
                       archive_todo_id = COALESCE(?, archive_todo_id),
                       archive_etag = COALESCE(?, archive_etag),
                       archive_content_fp = COALESCE(?, archive_content_fp),
                       last_error = NULL,
                       updated_at_ms = ?
                   WHERE master_todo_id = ? AND slot_key = ?
                     AND state IN (?, ?, ?)""",
                TodoRecurrenceOpState.ARCHIVE_CONFIRMED.storageKey,
                archiveTodoId,
                archiveEtag,
                archiveContentFp,
                now,
                masterTodoId,
                slotKey,
                TodoRecurrenceOpState.PENDING.storageKey,
                TodoRecurrenceOpState.ARCHIVE_CONFIRMED.storageKey,
                TodoRecurrenceOpState.CONFLICT.storageKey,
            )
            tx.changes() > 0
        }
    }

    /** 标记主任务推进已确认（要求已处于 `ARCHIVE_CONFIRMED` 或幂等 `MASTER_CONFIRMED`）。 */
    fun markMasterConfirmed(masterTodoId: String, slotKey: String): Boolean {
        val now = clock()
        return db.transaction { tx ->
            tx.exec(
                """UPDATE todo_recurrence_ops
                   SET state = ?, last_error = NULL, updated_at_ms = ?
                   WHERE master_todo_id = ? AND slot_key = ?
                     AND state IN (?, ?)""",
                TodoRecurrenceOpState.MASTER_CONFIRMED.storageKey,
                now,
                masterTodoId,
                slotKey,
                TodoRecurrenceOpState.ARCHIVE_CONFIRMED.storageKey,
                TodoRecurrenceOpState.MASTER_CONFIRMED.storageKey,
            )
            tx.changes() > 0
        }
    }

    /** 标记操作日志已完全收敛为 `DONE`（幂等拒绝重复结算）。 */
    fun markDone(masterTodoId: String, slotKey: String): Boolean {
        val now = clock()
        return db.transaction { tx ->
            tx.exec(
                """UPDATE todo_recurrence_ops
                   SET state = ?, last_error = NULL, updated_at_ms = ?
                   WHERE master_todo_id = ? AND slot_key = ? AND state != ?""",
                TodoRecurrenceOpState.DONE.storageKey,
                now,
                masterTodoId,
                slotKey,
                TodoRecurrenceOpState.DONE.storageKey,
            )
            tx.changes() > 0
        }
    }

    /** 标记操作日志为 `CONFLICT`（不会覆盖已 `DONE` 的记录）。 */
    fun markConflict(masterTodoId: String, slotKey: String, error: String): Boolean {
        val now = clock()
        return db.transaction { tx ->
            tx.exec(
                """UPDATE todo_recurrence_ops
                   SET state = ?, last_error = ?, updated_at_ms = ?
                   WHERE master_todo_id = ? AND slot_key = ? AND state != ?""",
                TodoRecurrenceOpState.CONFLICT.storageKey,
                error,
                now,
                masterTodoId,
                slotKey,
                TodoRecurrenceOpState.DONE.storageKey,
            )
            tx.changes() > 0
        }
    }

    /**
     * 主任务被移除时将关联的活跃日志标为 `CONFLICT`（保留归档核对证据，绝不静默删除）。
     * 返回实际更新的行数。
     */
    fun cancelByMasterDeleted(
        masterTodoId: String,
        reason: String = DEFAULT_MASTER_DELETED_REASON,
    ): Int = db.transaction { tx ->
        tx.markActiveRecurrenceOpsConflictInTx(masterTodoId, reason, clock())
    }

    /** 主任务是否存在任意 `state != DONE` 的活跃操作日志。 */
    fun hasActiveOp(masterTodoId: String): Boolean = db.transaction { tx ->
        tx.hasActiveRecurrenceOp(masterTodoId)
    }

    /**
     * 该清单是否存在重复待办操作日志（docs/DESIGN.md §14.5「依赖」：含主任务、归档与原集合）：
     * 按原集合（`origin_calendar_id`）、主任务与归档副本的任务归属（`master_todo_id` / `archive_todo_id → todos.calendar_id`）
     * 以及主任务 / 归档路径落在该集合路径之下（`remote_url` 前缀，含绝对 URL 退化为路径部分）全部引用判断。
     */
    /** 同 [hasOperationsForCalendar]，在自开的短事务内执行（供同步引擎的删除屏障在事务外调用）。 */
    fun hasOperationsForCalendar(calendarId: String): Boolean = db.transaction { tx -> hasOperationsForCalendar(tx, calendarId) }

    override fun hasOperationsForCalendar(tx: SqlTx, calendarId: String): Boolean {
        val remoteUrl = tx.query("SELECT remote_url FROM calendars WHERE id = ? LIMIT 1", calendarId) {
            it.stringOrNull(0)
        }.firstOrNull()
        val prefixes = remoteUrl?.let { listOfNotNull(it, it.pathOnlyIfAbsolute()) }.orEmpty()
        val hrefClauses = prefixes.joinToString(" OR ") { "(master_href LIKE ? || '%' OR archive_href LIKE ? || '%')" }
        val hrefArgs = prefixes.flatMap { listOf(it, it) }.toTypedArray()
        val rows = tx.query(
            """SELECT 1 FROM todo_recurrence_ops o
               WHERE o.origin_calendar_id = ?
                  OR EXISTS (SELECT 1 FROM todos t WHERE t.id = o.master_todo_id AND t.calendar_id = ?)
                  OR EXISTS (SELECT 1 FROM todos t WHERE t.id = o.archive_todo_id AND t.calendar_id = ?)
                  ${if (hrefClauses.isNotEmpty()) "OR $hrefClauses" else ""}
               LIMIT 1""",
            calendarId, calendarId, calendarId, *hrefArgs,
        ) { it.long(0) }
        return rows.firstOrNull() != null
    }

    private fun String.pathOnlyIfAbsolute(): String? {
        val scheme = indexOf("://")
        if (scheme <= 0) return null
        val pathStart = indexOf('/', scheme + 3)
        return if (pathStart >= 0) substring(pathStart) else "/"
    }

    companion object {
        const val DEFAULT_MASTER_DELETED_REASON = "主任务已被删除，请人工核对归档副本"
    }
}

/** 清单管理（docs/DESIGN.md §14.5「依赖」）对重复待办操作日志的只读窄接口；由 [TodoRecurrenceOpRepository] 实现。 */
interface TodoListRecurrences {
    fun hasOperationsForCalendar(tx: SqlTx, calendarId: String): Boolean
}

private const val RECURRENCE_OP_COLUMNS =
    "master_todo_id, slot_key, origin_calendar_id, master_uid, master_href, master_etag, " +
        "master_generation, origin_rrule, expected_next_due, expected_next_rrule, " +
        "archive_uid, archive_href, archive_todo_id, archive_etag, archive_content_fp, " +
        "state, last_error, created_at_ms, updated_at_ms"

private const val SELECT_RECURRENCE_OP = "SELECT $RECURRENCE_OP_COLUMNS FROM todo_recurrence_ops"

internal fun SqlTx.selectRecurrenceOp(masterTodoId: String, slotKey: String): TodoRecurrenceOpRecord? =
    query(
        "$SELECT_RECURRENCE_OP WHERE master_todo_id = ? AND slot_key = ? LIMIT 1",
        masterTodoId,
        slotKey,
    ) { it.toRecurrenceOpRecord() }.firstOrNull()

internal fun SqlTx.hasActiveRecurrenceOp(masterTodoId: String): Boolean =
    query(
        "SELECT 1 FROM todo_recurrence_ops WHERE master_todo_id = ? AND state != ? LIMIT 1",
        masterTodoId,
        TodoRecurrenceOpState.DONE.storageKey,
    ) { it.long(0) }.isNotEmpty()

internal fun SqlTx.markActiveRecurrenceOpsConflictInTx(
    masterTodoId: String,
    reason: String,
    nowMs: Long,
): Int {
    exec(
        """UPDATE todo_recurrence_ops
           SET state = ?, last_error = ?, updated_at_ms = ?
           WHERE master_todo_id = ? AND state != ?""",
        TodoRecurrenceOpState.CONFLICT.storageKey,
        reason,
        nowMs,
        masterTodoId,
        TodoRecurrenceOpState.DONE.storageKey,
    )
    return changes().toInt()
}

private fun SqlRow.toRecurrenceOpRecord(): TodoRecurrenceOpRecord = TodoRecurrenceOpRecord(
    masterTodoId = string(0),
    slotKey = string(1),
    originCalendarId = string(2),
    masterUid = string(3),
    masterHref = stringOrNull(4),
    masterEtag = stringOrNull(5),
    masterGeneration = long(6),
    originRrule = string(7),
    expectedNextDue = stringOrNull(8),
    expectedNextRrule = stringOrNull(9),
    archiveUid = string(10),
    archiveHref = string(11),
    archiveTodoId = stringOrNull(12),
    archiveEtag = stringOrNull(13),
    archiveContentFp = stringOrNull(14),
    state = TodoRecurrenceOpState.fromStorageKey(string(15)),
    lastError = stringOrNull(16),
    createdAtMs = long(17),
    updatedAtMs = long(18),
)
