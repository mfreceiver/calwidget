package cn.vectory.calwidget.fixtures

import cn.vectory.calwidget.core.ical.DefaultIcsEditor
import cn.vectory.calwidget.core.model.Account
import cn.vectory.calwidget.core.model.Calendar
import cn.vectory.calwidget.core.model.Event
import cn.vectory.calwidget.core.model.SyncStatus
import cn.vectory.calwidget.core.series.Completeness
import cn.vectory.calwidget.core.series.ComponentRef
import cn.vectory.calwidget.core.series.DateRange
import cn.vectory.calwidget.core.series.DisplayAlarm
import cn.vectory.calwidget.core.series.EffectiveEvent
import cn.vectory.calwidget.core.series.ExpansionResult
import cn.vectory.calwidget.core.series.InstantRange
import cn.vectory.calwidget.core.series.OccurrenceId
import cn.vectory.calwidget.core.series.ResolvedOccurrence
import cn.vectory.calwidget.core.series.SeriesKey
import cn.vectory.calwidget.core.series.TimeSpan
import cn.vectory.calwidget.core.storage.AccountRepository
import cn.vectory.calwidget.core.storage.AgendaRead
import cn.vectory.calwidget.core.storage.CalendarRepository
import cn.vectory.calwidget.core.storage.DefaultSeriesRepository
import cn.vectory.calwidget.core.storage.DefaultSnoozeRepository
import cn.vectory.calwidget.core.storage.EventRepository
import cn.vectory.calwidget.core.storage.FiredReminderRepository
import cn.vectory.calwidget.core.storage.SchemaMigrator
import cn.vectory.calwidget.core.storage.SqlDatabase
import cn.vectory.calwidget.core.storage.SqlRow
import cn.vectory.calwidget.core.storage.SqlTx
import java.sql.DriverManager
import java.sql.ResultSet
import java.time.ZoneOffset

internal fun calendar(id: String = "cal") =
    Calendar(id, Account.SINGLE_ACCOUNT_ID, "https://example.test/$id/", "工作", "#E8552F", null,
        true, false, false, false, null, null, 0, 0L)

internal fun agenda(
    rows: List<ResolvedOccurrence> = emptyList(),
    completeness: Completeness = Completeness.Complete,
): AgendaRead = AgendaRead(
    rows.associate { it.id.seriesKey.calendarId to calendar(it.id.seriesKey.calendarId) }, ExpansionResult(rows, completeness),
)

internal fun occurrence(
    row: String,
    span: TimeSpan,
    title: String = row,
    alarms: List<DisplayAlarm> = emptyList(),
    id: OccurrenceId = OccurrenceId.Single(SeriesKey("cal", "uid-$row")),
): ResolvedOccurrence {
    val dates = span as? DateRange
    val times = span as? InstantRange
    val start = times?.start ?: dates!!.start.atStartOfDay(ZoneOffset.UTC).toInstant()
    val end = times?.endExcl ?: dates!!.endExcl.atStartOfDay(ZoneOffset.UTC).toInstant()
    val owner = ComponentRef(Event(
        id = row, calendarId = id.seriesKey.calendarId, uid = id.seriesKey.uid, remoteHref = null, etag = null,
        icalendarData = "", summary = row, description = null, location = null, isAllDay = dates != null,
        startEpochMs = start.toEpochMilli(), endEpochMs = end.toEpochMilli(),
        allDayStartDate = dates?.start, allDayEndDateExcl = dates?.endExcl, timezoneId = null, isFloating = false,
        rrule = null, recurrenceId = null, reminderMinutes = null, syncStatus = SyncStatus.CLEAN,
        conflictRemoteIcs = null, conflictRemoteEtag = null, conflictRemoteDeleted = false, lastError = null,
        deletedAtMs = null, createdAtMs = 0, updatedAtMs = 0,
    ), 0)
    return ResolvedOccurrence(id, span, EffectiveEvent(title, null, null, alarms), owner, owner)
}

internal class OccurrenceStore : AutoCloseable {
    private val db = MemorySqlDatabase().also { SchemaMigrator.migrate(it) }
    val series = DefaultSeriesRepository(db)
    val calendars = CalendarRepository(db)
    val snoozes = DefaultSnoozeRepository(db)
    val fired = FiredReminderRepository(db)
    private var nextId = 0
    private var nextEtag = 0
    val events = EventRepository(db, DefaultIcsEditor(), ZoneOffset.UTC, ids = { "row-${++nextId}" })

    init {
        AccountRepository(db).upsert(Account(Account.SINGLE_ACCOUNT_ID, "https://example.test", "user", null, null, null, 0L, 0L))
        calendars.upsert(calendar())
    }

    fun insert(uid: String, vararg components: String, calendarId: String = "cal", variant: String = uid): Event =
        events.upsertFromRemote(calendarId, uid, "/$calendarId/$variant.ics", "etag-${++nextEtag}",
            (listOf("BEGIN:VCALENDAR", "VERSION:2.0") + components + "END:VCALENDAR").joinToString("\r\n", postfix = "\r\n")).event

    /** 固定窗口外的历史资源，批量装载避免把夹具写入耗时计入读取。 */
    fun seedHistory(count: Int) {
        db.transaction { tx ->
            tx.exec(
                """WITH RECURSIVE seq(n) AS (SELECT 1 UNION ALL SELECT n+1 FROM seq WHERE n < ?)
                   INSERT INTO events(id, calendar_id, uid, icalendar_data, start_epoch_ms, end_epoch_ms, created_at_ms, updated_at_ms)
                   SELECT 'history-' || n, 'cal', 'history-' || n, ? || n || ?, 946684800000, 946688400000, 0, 0 FROM seq""",
                count, "BEGIN:VCALENDAR\r\nVERSION:2.0\r\nBEGIN:VEVENT\r\nUID:history-",
                "\r\nDTSTART:20000101T000000Z\r\nDTEND:20000101T010000Z\r\nEND:VEVENT\r\nEND:VCALENDAR\r\n",
            )
        }
    }

    override fun close() = db.close()
}

internal fun vevent(uid: String, start: String, vararg properties: String): String =
    (listOf("BEGIN:VEVENT", "UID:$uid", "DTSTART$start") + properties + "END:VEVENT").joinToString("\r\n")

/** 单线程用例用的临时 SQLite。每次仓储调用保留真实 SQL 和事务边界。 */
private class MemorySqlDatabase : SqlDatabase, SqlTx {
    private val connection = DriverManager.getConnection("jdbc:sqlite::memory:")
    private var affected = 0L

    init { exec("PRAGMA foreign_keys=ON") }
    override fun userVersion() = query("PRAGMA user_version") { it.long(0).toInt() }.single()
    override fun close() = connection.close()
    override fun changes() = affected

    override fun <T> transaction(block: (SqlTx) -> T): T {
        check(connection.autoCommit)
        connection.autoCommit = false
        try {
            return block(this).also { connection.commit() }
        } catch (e: Throwable) {
            connection.rollback()
            throw e
        } finally {
            connection.autoCommit = true
        }
    }

    override fun exec(sql: String, vararg args: Any?) {
        connection.prepareStatement(sql).use { stmt ->
            for ((index, arg) in args.withIndex()) stmt.setObject(index + 1, if (arg is Boolean) if (arg) 1 else 0 else arg)
            stmt.execute()
            affected = stmt.updateCount.toLong().coerceAtLeast(0L)
        }
    }

    override fun execInsert(sql: String, vararg args: Any?): Long {
        exec(sql, *args)
        return query("SELECT last_insert_rowid()") { it.long(0) }.single()
    }

    override fun <T> query(sql: String, vararg args: Any?, map: (SqlRow) -> T): List<T> =
        connection.prepareStatement(sql).use { stmt ->
            for ((index, arg) in args.withIndex()) stmt.setObject(index + 1, if (arg is Boolean) if (arg) 1 else 0 else arg)
            stmt.executeQuery().use { result -> buildList { while (result.next()) add(map(Row(result))) } }
        }

    private class Row(private val result: ResultSet) : SqlRow {
        override fun long(i: Int) = result.getLong(i + 1)
        override fun string(i: Int): String = result.getString(i + 1)
        override fun isNull(i: Int) = result.getObject(i + 1) == null
        override fun double(i: Int) = result.getDouble(i + 1)
    }
}
