package cn.vectory.calwidget.core.storage

/** Durable intent for a collection write whose outcome may need read-only verification. */
data class TodoListOperation(
    val calendarId: String,
    val accountId: String,
    val generation: Long,
    val remoteUrl: String,
    val displayName: String,
    val desiredName: String,
    val kind: String,
    val createdAtMs: Long,
)

class TodoListOperationStore(private val db: SqlDatabase) {
    /** Never overwrite another in-flight operation, including a deletion. */
    fun insert(op: TodoListOperation): Boolean = db.transaction { tx ->
        require(op.kind == "CREATE" || op.kind == "RENAME")
        tx.exec("""INSERT OR IGNORE INTO todo_list_ops
            (calendar_id, account_id, generation, remote_url, display_name, phase, kind, desired_name, created_at_ms)
            VALUES (?, ?, ?, ?, ?, 'VERIFY', ?, ?, ?)""",
            op.calendarId, op.accountId, op.generation, op.remoteUrl, op.displayName,
            op.kind, op.desiredName, op.createdAtMs)
        tx.changes() == 1L
    }

    fun pending(accountId: String, generation: Long): List<TodoListOperation> = db.query(
        """SELECT calendar_id, account_id, generation, remote_url, display_name, desired_name, kind, created_at_ms
           FROM todo_list_ops WHERE account_id = ? AND generation = ? AND kind IN ('CREATE', 'RENAME')""",
        accountId, generation,
    ) { row ->
        TodoListOperation(row.string(0), row.string(1), row.long(2), row.string(3), row.string(4),
            if (row.isNull(5)) "" else row.string(5), row.string(6), row.long(7))
    }

    fun remove(op: TodoListOperation): Boolean = db.transaction { tx ->
        tx.exec("""DELETE FROM todo_list_ops WHERE calendar_id = ? AND account_id = ? AND generation = ?
            AND remote_url = ? AND display_name = ? AND desired_name = ? AND kind = ? AND created_at_ms = ?""",
            op.calendarId, op.accountId, op.generation, op.remoteUrl, op.displayName,
            op.desiredName, op.kind, op.createdAtMs)
        tx.changes() == 1L
    }
}
