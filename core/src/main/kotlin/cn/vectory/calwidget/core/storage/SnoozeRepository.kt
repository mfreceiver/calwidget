package cn.vectory.calwidget.core.storage

import cn.vectory.calwidget.core.domain.encodeKeyPart

data class Snooze(val calendarId: String, val alarmKey: String, val expectedAtS: Long, val dueAtMs: Long)

interface SnoozeRepository {
    /** 原子替换并返回旧值。旧版动作的迁移凭证在同一事务写入。 */
    fun replace(row: Snooze, legacyAction: Boolean = false): Snooze?
    fun get(alarmKey: String): Snooze?

    /** 仅当当前预约与完整 [row] 相等时删除。 */
    fun removeIfCurrent(row: Snooze): Boolean
    fun list(): List<Snooze>

    /** 原子取出并删除该日历的全部预约。 */
    fun removeCalendar(calendarId: String): List<Snooze>
}

class DefaultSnoozeRepository(private val db: SqlDatabase) : SnoozeRepository {
    override fun replace(row: Snooze, legacyAction: Boolean): Snooze? = db.transaction { tx ->
        val old = tx.getSnooze(row.alarmKey)
        tx.exec(
            """INSERT INTO snoozes (alarm_key, calendar_id, expected_at_s, due_at_ms) VALUES (?, ?, ?, ?)
               ON CONFLICT(alarm_key) DO UPDATE SET calendar_id = excluded.calendar_id,
                   expected_at_s = excluded.expected_at_s, due_at_ms = excluded.due_at_ms""",
            row.alarmKey, row.calendarId, row.expectedAtS, row.dueAtMs,
        )
        if (legacyAction) {
            tx.exec(
                "INSERT OR REPLACE INTO fired_reminders (reminder_key, fired_at_ms) VALUES (?, ?)",
                legacySnoozeKey(row), row.dueAtMs,
            )
        }
        old
    }

    override fun get(alarmKey: String): Snooze? = db.transaction { it.getSnooze(alarmKey) }

    override fun removeIfCurrent(row: Snooze): Boolean = db.transaction { tx ->
        tx.exec(
            "DELETE FROM snoozes WHERE alarm_key = ? AND calendar_id = ? AND expected_at_s = ? AND due_at_ms = ?",
            row.alarmKey, row.calendarId, row.expectedAtS, row.dueAtMs,
        )
        tx.changes() != 0L
    }

    override fun list(): List<Snooze> = db.query("$SELECT_SNOOZE ORDER BY due_at_ms, alarm_key") { it.toSnooze() }

    override fun removeCalendar(calendarId: String): List<Snooze> = db.transaction { tx ->
        val removed = tx.query("$SELECT_SNOOZE WHERE calendar_id = ? ORDER BY due_at_ms, alarm_key", calendarId) { it.toSnooze() }
        tx.exec("DELETE FROM snoozes WHERE calendar_id = ?", calendarId)
        removed
    }
}

fun legacySnoozeKey(row: Snooze): String =
    "legacy-snooze.${encodeKeyPart(row.alarmKey)}.${row.expectedAtS}.${row.dueAtMs}"

private const val SELECT_SNOOZE = "SELECT calendar_id, alarm_key, expected_at_s, due_at_ms FROM snoozes"

private fun SqlTx.getSnooze(key: String): Snooze? =
    query("$SELECT_SNOOZE WHERE alarm_key = ?", key) { it.toSnooze() }.singleOrNull()

private fun SqlRow.toSnooze() = Snooze(string(0), string(1), long(2), long(3))
