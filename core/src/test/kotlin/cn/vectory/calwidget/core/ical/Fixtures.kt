package cn.vectory.calwidget.core.ical

import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId

/** 展开器单测共用的夹具：便捷构造 [ParsedVEvent] 与窗口。 */
internal object Fixtures {
    val UTC: ZoneId = ZoneId.of("UTC")
    val NY: ZoneId = ZoneId.of("America/New_York")
    val SH: ZoneId = ZoneId.of("Asia/Shanghai")

    val NO_TZID: (String) -> ZoneId? = { null }
    val WELL_KNOWN: (String) -> ZoneId? = { tz -> runCatching { ZoneId.of(tz) }.getOrNull() }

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

    fun expand(
        master: ParsedVEvent,
        start: LocalDate,
        days: Long,
        zone: ZoneId = UTC,
        exceptions: List<ParsedVEvent> = emptyList(),
        expander: DefaultRecurrenceExpander = DefaultRecurrenceExpander(),
        systemZone: ZoneId = zone,
        zoneOfTzid: (String) -> ZoneId? = WELL_KNOWN,
    ): List<Occurrence> {
        val (s, e) = dayWindow(start, days, zone)
        return expander.expand(master, exceptions, s, e, systemZone, zoneOfTzid)
    }

    /** 起始日期列表（全天实例）。 */
    fun List<Occurrence>.dates(): List<LocalDate> = map { it.allDayStart!! }

    /** 起始 `HH:mm` 列表（定时实例，按指定时区）。 */
    fun List<Occurrence>.times(zone: ZoneId): List<String> = map { o ->
        val t = o.start.atZone(zone)
        "%04d-%02d-%02d %02d:%02d".format(t.year, t.monthValue, t.dayOfMonth, t.hour, t.minute)
    }

    fun LocalDate.toText(): String = "$year-$monthValue-$dayOfMonth"
}
