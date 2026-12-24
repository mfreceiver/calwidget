package cn.vectory.calwidget.core.storage


/** Runs entirely in one transaction, including the evidence and all dependent checks. */
internal fun repairTodoEmptyUpdates(db: SqlDatabase, skipCalendarIds: Set<String> = emptySet()): Int = db.transaction { tx ->
    data class Candidate(val id: String, val calendar: String, val uid: String, val href: String, val body: String, val status: String, val deleted: Boolean, val conflictHref: String?)
    val candidates = tx.query("""SELECT t.id, t.calendar_id, t.uid, t.remote_href, t.icalendar_data,
        t.sync_status, t.conflict_remote_deleted, t.conflict_remote_href
        FROM todos t JOIN calendars c ON c.id = t.calendar_id
        JOIN todo_outbox o ON o.todo_id = t.id
        WHERE c.remote_missing = 0 AND c.todos_enabled = 1 AND t.quarantine_reason IS NULL
          AND t.deleted_at_ms IS NULL AND t.uid IS NOT NULL AND t.remote_href IS NOT NULL
          AND t.conflict_remote_ics IS NULL AND t.conflict_remote_etag IS NULL
          AND ((t.sync_status = 'MODIFIED_LOCAL' AND t.conflict_remote_deleted = 0 AND t.conflict_remote_href IS NULL)
            OR (t.sync_status = 'CONFLICT' AND t.conflict_remote_deleted = 1))
          AND o.op_kind = 'UPDATE' AND o.target_calendar_id = t.calendar_id
          AND (o.attempt_count = 0 OR EXISTS (SELECT 1 FROM todo_put_attempts a
              WHERE a.todo_id = t.id AND a.generation = o.generation AND a.op_kind = 'UPDATE'
                AND a.calendar_id = t.calendar_id AND a.href = t.remote_href AND a.result = 'REJECTED'))
          AND (o.target_href IS NULL OR o.target_href = t.remote_href)
          AND o.old_calendar_id IS NULL AND o.old_remote_href IS NULL AND o.old_etag IS NULL
          AND o.confirmed_target_href IS NULL AND o.confirmed_target_ics IS NULL
          AND o.confirmed_target_etag IS NULL AND o.source_deleted = 0 AND o.source_delete_etag IS NULL""") {
        Candidate(it.string(0), it.string(1), it.string(2), it.string(3), it.string(4), it.string(5), it.long(6) != 0L, if (it.isNull(7)) null else it.string(7))
    }
    fun SqlTx.exists(sql: String, vararg args: Any?): Boolean = query(sql, *args) { it.long(0) }.isNotEmpty()
    var repaired = 0
    for (c in candidates) {
        if (c.calendar in skipCalendarIds) continue
        if (c.uid.isBlank() || c.href.isBlank() || (c.deleted && c.conflictHref != c.href)) continue
        val baselines = tx.query("SELECT href, icalendar_data, kind FROM todo_recreate_baselines WHERE todo_id = ?", c.id) {
            Triple(it.string(0), it.string(1), it.string(2))
        }
        if (baselines.size != 1 || baselines[0].first != c.href || baselines[0].third != "CONFIRMED" ||
            !sameTodoExceptRevision(c.body, baselines[0].second, c.uid)) continue
        if (tx.exists("""SELECT 1 FROM todo_put_attempts a JOIN todos t ON t.id = a.todo_id
            JOIN todo_outbox o ON o.todo_id = a.todo_id WHERE a.todo_id = ? AND NOT (
              a.calendar_id = ? AND a.href = ? AND (
                (a.result = 'REJECTED' AND a.op_kind = 'UPDATE') OR
                (a.result = 'CONFIRMED' AND a.op_kind IN ('CREATE', 'UPDATE')
                  AND a.generation < o.generation AND a.entity_version < t.version))) LIMIT 1""", c.id, c.calendar, c.href) ||
            tx.exists("SELECT 1 FROM todo_recurrence_ops WHERE master_todo_id = ? OR archive_todo_id = ? LIMIT 1", c.id, c.id) ||
            tx.exists("SELECT 1 FROM todo_tag_pairs WHERE todo_id = ? AND source = 'USER_OVERRIDE' LIMIT 1", c.id)) continue
        val key = EventRepository.canonicalPathForCompare(c.href) ?: continue
        val others = tx.query("SELECT remote_href FROM todos WHERE calendar_id = ? AND id != ? AND remote_href IS NOT NULL", c.calendar, c.id) { it.string(0) }
        if (others.any { EventRepository.canonicalPathForCompare(it) == key }) continue
        val otherIntents = tx.query("""SELECT target_href, old_remote_href, confirmed_target_href FROM todo_outbox
            WHERE todo_id != ? AND (target_calendar_id = ? OR old_calendar_id = ?)""", c.id, c.calendar, c.calendar) {
            (0..2).map { n -> if (it.isNull(n)) null else it.string(n) }
        }.flatten()
        if (otherIntents.filterNotNull().any { EventRepository.canonicalPathForCompare(it) == key }) continue
        val otherAttempts = tx.query("SELECT href FROM todo_put_attempts WHERE todo_id != ? AND calendar_id = ?", c.id, c.calendar) { it.string(0) }
        if (otherAttempts.any { EventRepository.canonicalPathForCompare(it) == key }) continue
        if (c.deleted) {
            // Remove only reminders belonging to this deleted task.
            val keys = tx.query("SELECT alarm_key FROM snoozes WHERE calendar_id = ?", c.calendar) { it.string(0) }
            for (alarm in keys) {
                if (snoozeTodoId(alarm) == c.id) tx.exec("DELETE FROM snoozes WHERE alarm_key = ?", alarm)
            }
            val firedKeys = tx.query("SELECT reminder_key FROM fired_reminders") { it.string(0) }
            for (fired in firedKeys) {
                if (firedTodoId(fired) == c.id) tx.exec("DELETE FROM fired_reminders WHERE reminder_key = ?", fired)
            }
            tx.exec("DELETE FROM collection_resource_index WHERE calendar_id = ? AND remote_href = ?", c.calendar, c.href)
            tx.exec("DELETE FROM todo_outbox WHERE todo_id = ?", c.id)
            tx.exec("DELETE FROM todos WHERE id = ?", c.id)
        } else {
            tx.exec("DELETE FROM todo_outbox WHERE todo_id = ?", c.id)
            tx.exec("DELETE FROM todo_recreate_baselines WHERE todo_id = ?", c.id)
            tx.exec("UPDATE todos SET icalendar_data = ?, sync_status = 'CLEAN', last_error = NULL WHERE id = ?", baselines[0].second, c.id)
        }
        // A baseline is not a current remote snapshot; force a complete read before relying on it.
        tx.exec("UPDATE calendars SET todos_initialized = 0, channel_revision = channel_revision + 1 WHERE id = ?", c.calendar)
        repaired++
    }
    repaired
}
