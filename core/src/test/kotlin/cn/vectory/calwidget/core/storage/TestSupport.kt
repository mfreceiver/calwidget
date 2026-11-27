package cn.vectory.calwidget.core.storage

import cn.vectory.calwidget.core.model.Account
import cn.vectory.calwidget.core.model.Account.Companion.SINGLE_ACCOUNT_ID
import cn.vectory.calwidget.core.model.Calendar
import cn.vectory.calwidget.core.model.Event
import cn.vectory.calwidget.core.model.EventDraft
import cn.vectory.calwidget.core.model.EventTiming
import cn.vectory.calwidget.core.model.OutboxEntry
import cn.vectory.calwidget.core.model.OutboxOpKind
import cn.vectory.calwidget.core.model.ReminderSpec
import cn.vectory.calwidget.core.model.RruleEdit
import cn.vectory.calwidget.core.model.SyncStatus
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

internal val ZONE: ZoneId = ZoneId.of("Asia/Shanghai")
internal const val CAL_A = "A"
internal const val CAL_B = "B"
internal const val CAL_R = "R"
internal const val URL_A = "https://dav.example.com/cal/a/"
internal const val URL_B = "https://dav.example.com/cal/b"
internal const val URL_R = "https://dav.example.com/cal/r/"

internal fun account(): Account = Account(SINGLE_ACCOUNT_ID, "https://dav.example.com/", "mar", "Mar", null, null, 0L, 0L)

internal fun calendar(id: String, url: String, readonly: Boolean = false): Calendar =
    Calendar(id, SINGLE_ACCOUNT_ID, url, "日历 $id", "#11223344", null, true, readonly, false, true, null, null, 0, 0L)

internal fun timed(
    summary: String,
    start: Instant,
    hours: Long = 1,
    reminders: List<ReminderSpec> = emptyList(),
    recurrence: RruleEdit = RruleEdit.None,
    description: String? = null,
    location: String? = null,
): EventDraft = EventDraft(summary, EventTiming.Timed(start, start.plusSeconds(hours * 3600)), description, location, recurrence, reminders)

internal fun allDay(summary: String, start: LocalDate, days: Long = 1, reminders: List<ReminderSpec> = emptyList()): EventDraft =
    EventDraft(summary, EventTiming.AllDay(start, start.plusDays(days)), reminders = reminders)

internal fun instant(iso: String): Instant = Instant.parse(iso)

/** 一个已迁移的内存库 + 固定时区 + 可控时钟/ID 的仓储集合。 */
class TestDb {
    var now: Long = instant("2026-01-01T00:00:00Z").toEpochMilli()
        private set
    private var counter = 0

    val db: SqlDatabase = openInMemorySchema()
    val ics = FakeIcsEditor()
    val outbox = OutboxRepository(db) { now }
    val events = EventRepository(db, ics, ZONE, clock = { now }, ids = { "id${++counter}" }, outbox = outbox)
    val calendars = CalendarRepository(db) { now }
    val accounts = AccountRepository(db) { now }
    val fired = FiredReminderRepository(db) { now }

    init {
        accounts.upsert(account())
        calendars.upsert(calendar(CAL_A, URL_A))
        calendars.upsert(calendar(CAL_B, URL_B))
        calendars.upsert(calendar(CAL_R, URL_R, readonly = true))
    }

    fun tick(ms: Long) { now += ms }

    fun <T> tx(block: (SqlTx) -> T): T = db.transaction(block)

    fun <T> query(sql: String, vararg args: Any?, map: (SqlRow) -> T): List<T> = db.query(sql, *args, map = map)

    fun strings(sql: String, vararg args: Any?): List<String> = query(sql, *args) { it.string(0) }

    fun remoteIcs(draft: EventDraft, uid: String): String = ics.create(draft, uid, instant("2025-12-01T00:00:00Z"))

    fun outboxOf(eventId: String): OutboxEntry? = outbox.get(eventId)

    fun opOf(eventId: String): OutboxOpKind? = outboxOf(eventId)?.opKind

    /** 直接写入一个 CLEAN 的远端事件（模拟已完成首次同步）。 */
    fun remoteEvent(calendarId: String = CAL_A, uid: String = "remote-1", href: String? = null, etag: String = "e1", draft: EventDraft = timed("远端事件", instant("2026-01-05T02:00:00Z"))): Event {
        val result = events.upsertFromRemote(calendarId, uid, href ?: "$calendarId/$uid.ics", etag, remoteIcs(draft, uid))
        return result.event
    }
}

internal fun event(id: String, calendarId: String, remoteHref: String?, etag: String?, status: SyncStatus = SyncStatus.MODIFIED_LOCAL): Event = Event(
    id = id, calendarId = calendarId, uid = "$id@calwidget", remoteHref = remoteHref, etag = etag, icalendarData = "ICS", summary = "s",
    description = null, location = null, isAllDay = false, startEpochMs = 0L, endEpochMs = 1L, allDayStartDate = null, allDayEndDateExcl = null,
    timezoneId = null, isFloating = false, rrule = null, recurrenceId = null, reminderMinutes = null, syncStatus = status,
    conflictRemoteIcs = null, conflictRemoteEtag = null, conflictRemoteDeleted = false, lastError = null, deletedAtMs = null,
    createdAtMs = 0L, updatedAtMs = 0L,
)

internal fun entry(
    eventId: String, op: OutboxOpKind, targetCalendarId: String, targetHref: String?, oldCalendarId: String? = null,
    oldRemoteHref: String? = null, oldEtag: String? = null, attemptCount: Int = 0, lastError: String? = null, nextAttemptAtMs: Long? = 0L,
): OutboxEntry = OutboxEntry(
    id = 1L, eventId = eventId, opKind = op, targetCalendarId = targetCalendarId, targetHref = targetHref, oldCalendarId = oldCalendarId,
    oldRemoteHref = oldRemoteHref, oldEtag = oldEtag, attemptCount = attemptCount, lastError = lastError, nextAttemptAtMs = nextAttemptAtMs, createdAtMs = 0L,
)
