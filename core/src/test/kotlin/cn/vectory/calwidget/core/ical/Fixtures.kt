package cn.vectory.calwidget.core.ical

import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId

/** iCalendar 测试数据与时区。 */
internal object Fixtures {
    val UTC: ZoneId = ZoneId.of("UTC")
    val NY: ZoneId = ZoneId.of("America/New_York")
    val SH: ZoneId = ZoneId.of("Asia/Shanghai")

    fun date(d: LocalDate): IcsDateTime = IcsDateTime.ofDate(d)

    fun utc(dt: LocalDateTime): IcsDateTime = IcsDateTime.ofInstantUtc(dt.atZone(UTC).toInstant())

    fun floating(dt: LocalDateTime): IcsDateTime = IcsDateTime.ofFloating(dt)

    fun zoned(dt: LocalDateTime, zone: ZoneId, tzid: String = zone.id): IcsDateTime = IcsDateTime.ofZoned(dt.atZone(zone), tzid)

    fun event(
        dtStart: IcsDateTime,
        dtEnd: IcsDateTime? = null,
        duration: String? = null,
        rrule: String? = null,
        rdates: List<IcsDateTime> = emptyList(),
        exdates: List<IcsDateTime> = emptyList(),
        recurrenceId: IcsDateTime? = null,
        sequence: Int? = null,
        summary: String = "测试事件",
    ) = ParsedVEvent(
        uid = "uid-1",
        summary = summary,
        description = null,
        location = null,
        dtStart = dtStart,
        dtEnd = dtEnd,
        duration = duration,
        rrule = rrule,
        rdates = rdates,
        exdates = exdates,
        recurrenceId = recurrenceId,
        alarms = emptyList(),
        sequence = sequence,
        status = null,
    )

    /** 全天单日事件（DTEND = 次日，RFC 5545 非包含）。 */
    fun allDay(date: LocalDate, rrule: String? = null, exdates: List<IcsDateTime> = emptyList(), rdates: List<IcsDateTime> = emptyList()): ParsedVEvent =
        event(dtStart = date(date), dtEnd = date(date.plusDays(1)), rrule = rrule, exdates = exdates, rdates = rdates)

    /** 全天多日事件。 */
    fun allDay(start: LocalDate, endExclusive: LocalDate, rrule: String? = null): ParsedVEvent =
        event(dtStart = date(start), dtEnd = date(endExclusive), rrule = rrule)

    /** UTC 定时事件，默认 1 小时。 */
    fun utcEvent(start: LocalDateTime, hours: Long = 1, rrule: String? = null, exdates: List<IcsDateTime> = emptyList(), rdates: List<IcsDateTime> = emptyList()): ParsedVEvent =
        event(dtStart = utc(start), dtEnd = utc(start.plusHours(hours)), rrule = rrule, exdates = exdates, rdates = rdates)

    /** 带 TZID 的定时事件，默认 1 小时。 */
    fun zonedEvent(
        start: LocalDateTime,
        zone: ZoneId,
        hours: Long = 1,
        rrule: String? = null,
        exdates: List<IcsDateTime> = emptyList(),
        recurrenceId: IcsDateTime? = null,
        sequence: Int? = null,
        summary: String = "测试事件",
    ): ParsedVEvent = event(
        dtStart = zoned(start, zone),
        dtEnd = zoned(start.plusHours(hours), zone),
        rrule = rrule,
        exdates = exdates,
        recurrenceId = recurrenceId,
        sequence = sequence,
        summary = summary,
    )

    fun at(d: LocalDate, time: String, zone: ZoneId = UTC): Instant {
        val t = LocalTime.parse(time)
        return d.atTime(t).atZone(zone).toInstant()
    }

    /** UTC 定时时刻。 */
    fun at(dt: LocalDateTime): Instant = dt.atZone(UTC).toInstant()

    fun dayWindow(start: LocalDate, days: Long, zone: ZoneId = UTC): Pair<Instant, Instant> =
        start.atStartOfDay(zone).toInstant() to start.plusDays(days).atStartOfDay(zone).toInstant()

    fun component(event: ParsedVEvent): String = buildList {
        fun appendProperty(name: String, dateTime: IcsDateTime?) {
            if (dateTime != null) add("$name${dateTime.paramSuffix}:${dateTime.raw}")
        }
        add("BEGIN:VEVENT")
        add("UID:${event.uid}")
        add("SUMMARY:${event.summary}")
        appendProperty("DTSTART", event.dtStart)
        appendProperty("DTEND", event.dtEnd)
        appendProperty("RECURRENCE-ID", event.recurrenceId)
        event.rrule?.let { add("RRULE:$it") }
        event.duration?.let { add("DURATION:$it") }
        event.sequence?.let { add("SEQUENCE:$it") }
        event.rdates.forEach {
            if ('/' in it.raw) add("RDATE;VALUE=PERIOD:${it.raw}") else appendProperty("RDATE", it)
        }
        event.exdates.forEach { appendProperty("EXDATE", it) }
        add("END:VEVENT")
    }.joinToString("\r\n")
}
