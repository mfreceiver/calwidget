package cn.vectory.calwidget.core.domain

import cn.vectory.calwidget.core.model.Event
import cn.vectory.calwidget.core.series.AlarmSpec
import cn.vectory.calwidget.core.series.Completeness
import cn.vectory.calwidget.core.series.DateRange
import cn.vectory.calwidget.core.series.DefaultSeriesExpander
import cn.vectory.calwidget.core.series.ExpansionResult
import cn.vectory.calwidget.core.series.InstantRange
import cn.vectory.calwidget.core.series.OccurrenceId
import cn.vectory.calwidget.core.series.QueryWindow
import cn.vectory.calwidget.core.series.RecurrenceSlot
import cn.vectory.calwidget.core.series.ResolvedOccurrence
import cn.vectory.calwidget.core.series.SeriesAssembler
import cn.vectory.calwidget.core.series.SeriesAssembly
import cn.vectory.calwidget.core.series.fixtureEvent
import cn.vectory.calwidget.core.storage.AgendaRead
import cn.vectory.calwidget.core.storage.CAL_A
import cn.vectory.calwidget.core.storage.DefaultSeriesRepository
import cn.vectory.calwidget.core.storage.calendar
import cn.vectory.calwidget.core.storage.openInMemorySchema
import cn.vectory.calwidget.core.storage.seedSnapshotCalendars
import cn.vectory.calwidget.core.storage.snapshotBudget
import cn.vectory.calwidget.core.storage.snapshotEvents
import cn.vectory.calwidget.core.storage.snapshotWindow
import cn.vectory.calwidget.core.storage.utc
import cn.vectory.calwidget.core.storage.vc
import cn.vectory.calwidget.core.storage.ve
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId

private val shanghai = ZoneId.of("Asia/Shanghai")

private fun resource(id: String, uid: String, ics: String) = fixtureEvent(id, ics).copy(calendarId = CAL_A, uid = uid)

private fun expand(events: List<Event>, window: QueryWindow, zone: ZoneId): List<ResolvedOccurrence> {
    val expander = DefaultSeriesExpander()
    return SeriesAssembler().assemble(events, zone).values.flatMap { assembly ->
        val result = expander.expand((assembly as SeriesAssembly.Ready).series, window, snapshotBudget)
        assertEquals(Completeness.Complete, result.completeness)
        result.items
    }
}

private fun expandDates(events: List<Event>, from: String, to: String, zone: ZoneId) =
    expand(events, snapshotWindow(from, to, zone), zone)

private fun expandTimed(events: List<Event>, from: Instant, to: Instant, zone: ZoneId) =
    expand(events, QueryWindow(DateRange(LocalDate.EPOCH, LocalDate.EPOCH), InstantRange(from, to)), zone)

class WidgetAgendaProjectorTest {
    private val today = LocalDate.parse("2026-11-27")
    private val now = today.atTime(10, 0).atZone(shanghai).toInstant()

    @Test
    fun `widget clips the week filters ended events and sorts ongoing with upcoming rows`() {
        fun event(uid: String, start: String, vararg fields: String) = resource(uid, uid, vc(ve(uid, start, *fields)))
        val events = listOf(
            event("outside", ":20261203T160000Z", "DURATION:PT1H"),
            event("late", ":20261203T150000Z", "DURATION:PT1H"),
            event("tomorrow-timed", ":20261128T013000Z"),
            event("tomorrow-date", ";VALUE=DATE:20261128"),
            event("today-later", ":20261127T063000Z"),
            event("ongoing-today", ":20261127T013000Z", "DURATION:PT90M"),
            event("ongoing-timed", ":20261126T140000Z", "DURATION:PT14H"),
            event("ongoing-date", ";VALUE=DATE:20261126", "DURATION:P3D"),
            event("ended", ":20261127T010000Z", "DURATION:PT1H"),
            event("yesterday", ";VALUE=DATE:20261126"),
        )
        val window = QueryWindow.forDates(DateRange(today.minusDays(1), today.plusDays(8)), shanghai)
        val input = AgendaRead(
            mapOf(CAL_A to calendar(CAL_A, "https://example.test/")),
            ExpansionResult(expand(events, window, shanghai), Completeness.Complete),
        )
        val all = WidgetAgendaProjector.projectAll(now, shanghai, input)
        assertEquals(listOf("ongoing-date", "ongoing-timed", "ongoing-today", "today-later", "tomorrow-date", "tomorrow-timed", "late"),
            all.rows.map { it.occurrence.id.seriesKey.uid })
        assertEquals(listOf(0L, 0L, 0L, 0L, 1L, 1L, 6L), all.rows.map { it.day.toEpochDay() - today.toEpochDay() })
        assertEquals(0, all.overflowCount)

        val capped = WidgetAgendaProjector.project(now, shanghai, input, 3)
        assertEquals(all.rows.take(3), capped.rows)
        assertEquals(4, capped.overflowCount)
        assertFalse(capped.isEmpty)
        assertTrue(WidgetAgendaProjector.projectAll(now, shanghai, input.copy(
            occurrences = ExpansionResult(emptyList(), Completeness.Complete),
        )).isEmpty)
    }

    @Test
    fun `真实 RRULE 每 30 分钟重复的日程经展开后全部进入挂件投影（300+ 行）`() {
        openInMemorySchema().use { db ->
            seedSnapshotCalendars(db)
            snapshotEvents(db).upsertFromRemote(CAL_A, "recur", "/recur.ics", "1",
                vc(ve("recur", ":20261127T020000Z", "DURATION:PT10M", "RRULE:FREQ=MINUTELY;INTERVAL=30", "SUMMARY:站会")))
            val window = QueryWindow.forDates(DateRange(today, today.plusDays(7)), shanghai)
            val read = DefaultSeriesRepository(db).query(window, shanghai, snapshotBudget)
            val expected = (0L until 316L).map { now.plusSeconds(it * 1800) }
            assertEquals(Completeness.Complete, read.occurrences.completeness)
            assertEquals(expected, read.occurrences.items.map { (it.span as InstantRange).start })
            val result = WidgetAgendaProjector.projectAll(now, shanghai, read)
            assertEquals(expected, result.rows.map { (it.occurrence.span as InstantRange).start })
            assertEquals(0, result.overflowCount)
        }
    }

    @Test
    fun `跳日里的七天窗口保留最后一个民用日`() {
        val apia = ZoneId.of("Pacific/Apia")
        val today = LocalDate.parse("2011-12-24")
        val now = today.atTime(12, 0).atZone(apia).toInstant()
        openInMemorySchema().use { db ->
            seedSnapshotCalendars(db)
            snapshotEvents(db).upsertFromRemote(CAL_A, "apia", "/apia.ics", "1",
                vc(ve("apia", ";VALUE=DATE:20111229", "RRULE:FREQ=DAILY;COUNT=3")))
            val read = DefaultSeriesRepository(db).query(
                QueryWindow.forDates(DateRange(today, today.plusDays(7)), apia), apia, snapshotBudget,
            )
            assertEquals(Completeness.Complete, read.occurrences.completeness)
            val rows = WidgetAgendaProjector.projectAll(now, apia, read).rows
            assertEquals(listOf(today.plusDays(5), today.plusDays(6)), rows.map { it.day })
            assertEquals(listOf("12月29日", "12月30日"), rows.map {
                WidgetAgendaProjector.wideDateLabel((it.day.toEpochDay() - today.toEpochDay()).toInt(), it.day)
            })
        }
    }

    @Test
    fun `4x2宽卡完整日期标签覆盖今天明天与跨月跨年具体日期`() {
        assertEquals("今天", WidgetAgendaProjector.wideDateLabel(0, LocalDate.of(2026, 12, 31)))
        assertEquals("明天", WidgetAgendaProjector.wideDateLabel(1, LocalDate.of(2027, 1, 1)))
        assertEquals("1月2日", WidgetAgendaProjector.wideDateLabel(2, LocalDate.of(2027, 1, 2)))
        assertEquals("1月6日", WidgetAgendaProjector.wideDateLabel(6, LocalDate.of(2027, 1, 6)))
    }
}

class ReminderPlannerTest {
    private val now = Instant.parse("2026-11-27T02:00:00Z")

    private fun alarm(trigger: String) = "BEGIN:VALARM\r\nACTION:DISPLAY\r\nTRIGGER$trigger\r\nEND:VALARM"

    private fun read(vararg events: Event, zone: ZoneId = shanghai, from: String = "2026-11-26", to: String = "2026-12-24") =
        AgendaRead(mapOf(CAL_A to calendar(CAL_A, "https://example.test/")),
            ExpansionResult(expandDates(events.toList(), from, to, zone), Completeness.Complete))

    @Test
    fun `relative and absolute alarms sort by trigger time and filter fired alarms`() {
        val work = resource("work", "work", vc(ve("work", ":20261127T060000Z", "DURATION:PT1H",
            alarm(":-PT15M"), alarm(";VALUE=DATE-TIME:20261127T030000Z"), alarm(":PT9H"))))
        val holiday = resource("date", "date", vc(ve("date", ";VALUE=DATE:20261128", alarm(":PT9H"), alarm(":-PT3H"))))
        val input = read(work, holiday)
        val plan = ReminderPlanner.plan(now, shanghai, input)
        assertEquals(listOf("2026-11-27T03:00:00Z", "2026-11-27T05:45:00Z", "2026-11-27T13:00:00Z", "2026-11-28T01:00:00Z")
            .map(Instant::parse), plan.map { it.triggerAt })
        assertTrue(plan.first().id.trigger is AlarmSpec.Absolute)
        assertEquals(AlarmSpec.Relative(Duration.ofMinutes(-15)), plan[1].id.trigger)
        val fired = FiredKeyCodec.encode(plan[1].id, plan[1].triggerAt)
        assertEquals(plan[1].id to plan[1].triggerAt, FiredKeyCodec.decode(fired))
        assertEquals(listOf(plan[0], plan[2], plan[3]),
            ReminderPlanner.plan(now, shanghai, input.copy(firedAtMs = mapOf(fired to 1L))))
    }

    @Test
    fun `ended late and far relative alarms are filtered`() {
        fun event(uid: String, start: String, trigger: String) =
            resource(uid, uid, vc(ve(uid, start, "DURATION:PT1H", alarm(":$trigger"))))
        val input = read(
            event("ended", ":20261127T010000Z", "-PT5M"),
            event("grace", ":20261127T030000Z", "-PT30M"),
            event("late", ":20261127T023000Z", "-PT2H"),
            event("far", ":20261220T010000Z", "-PT10M"),
        )
        assertEquals("grace", ReminderPlanner.plan(now, shanghai, input).single().id.occurrenceId.seriesKey.uid)
    }

    @Test
    fun `skipped and following civil days use separate alarm keys at the same instant`() {
        val apia = ZoneId.of("Pacific/Apia")
        val event = resource("apia", "apia", vc(ve("apia", ";VALUE=DATE:20111230", "RRULE:FREQ=DAILY;COUNT=2", alarm(":PT9H"))))
        val input = read(event, zone = apia, from = "2011-12-30", to = "2012-01-01")
        val plan = ReminderPlanner.plan(Instant.parse("2011-12-29T10:00:00Z"), apia, input)
        val dates = listOf("2011-12-30", "2011-12-31").map(LocalDate::parse)
        assertEquals(dates.map { RecurrenceSlot.CivilDate(it) }, plan.map { (it.id.occurrenceId as OccurrenceId.Recurring).originalSlot })
        assertEquals(1, plan.map { it.triggerAt }.distinct().size)
        assertNotEquals(FiredKeyCodec.encode(plan[0].id, plan[0].triggerAt), FiredKeyCodec.encode(plan[1].id, plan[1].triggerAt))
    }

    @Test
    fun `同一最终起点但原始身份不同的定时实例使用不同提醒键`() {
        val event = resource("move", "move", vc(
            ve("move", ":20261201T100000Z", "RRULE:FREQ=DAILY;COUNT=1", "RDATE:20261201T110000Z", alarm(":-PT15M")),
            ve("move", ":20261201T110000Z", "RECURRENCE-ID:20261201T100000Z", alarm(":-PT15M")),
        ))
        val plan = ReminderPlanner.plan(now, shanghai, read(event))
        assertEquals(listOf("2026-12-01T10:00:00Z", "2026-12-01T11:00:00Z").map {
            RecurrenceSlot.ExactInstant(Instant.parse(it))
        }.toSet(), plan.map { (it.id.occurrenceId as OccurrenceId.Recurring).originalSlot }.toSet())
        assertTrue(plan.all { (it.occurrence.span as InstantRange).start == Instant.parse("2026-12-01T11:00:00Z") })
        assertEquals(2, plan.map { FiredKeyCodec.encode(it.id, it.triggerAt) }.distinct().size)
    }
}

class SeriesProjectionIcsTest {
    @Test
    fun `vendor prefixed tzid resolves the same instant in schedule`() {
        val zone = ZoneId.of("Asia/Taipei")
        val ics = listOf(
            "BEGIN:VCALENDAR", "VERSION:2.0", "PRODID:-//test//CN",
            "BEGIN:VEVENT", "UID:prefixed@test", "DTSTAMP:20261101T000000Z",
            "DTSTART;TZID=/apple.com/America/New_York:20261201T090000",
            "DTEND;TZID=/apple.com/America/New_York:20261201T100000",
            "SUMMARY:前缀时区", "END:VEVENT", "END:VCALENDAR",
        ).joinToString("\r\n", "", "\r\n")
        val start = Instant.parse("2026-12-01T14:00:00Z")
        val master = resource("prefix", "prefixed@test", ics)
        val out = expandTimed(listOf(master), start, start.plusSeconds(3600), zone)
        assertEquals(listOf(start), out.map { (it.span as InstantRange).start })
    }

    @Test
    fun `内嵌的 recurrence id 例外会抑制原始实例`() {
        val ics = listOf(
            "BEGIN:VCALENDAR", "VERSION:2.0", "PRODID:-//test//CN",
            "BEGIN:VEVENT", "UID:embed@test", "DTSTAMP:20260101T000000Z",
            "DTSTART:20260101T100000Z", "DTEND:20260101T110000Z", "RRULE:FREQ=DAILY;COUNT=3",
            "SUMMARY:主事件", "END:VEVENT",
            "BEGIN:VEVENT", "UID:embed@test", "DTSTAMP:20260101T000000Z",
            "RECURRENCE-ID:20260102T100000Z", "DTSTART:20260102T110000Z", "DTEND:20260102T120000Z",
            "SUMMARY:改期", "END:VEVENT", "END:VCALENDAR",
        ).joinToString("\r\n", "", "\r\n")
        val master = resource("m", "embed@test", ics)
        val out = expandTimed(listOf(master), Instant.parse("2026-01-01T00:00:00Z"), Instant.parse("2026-01-04T00:00:00Z"), utc)
        assertEquals(
            listOf("2026-01-01T10:00:00Z", "2026-01-02T11:00:00Z", "2026-01-03T10:00:00Z"),
            out.map { (it.span as InstantRange).start.toString() },
        )
    }

    @Test
    fun `无主分离例外输入重复时仍只出现一次并保留原始身份`() {
        val ics = listOf(
            "BEGIN:VCALENDAR", "VERSION:2.0", "PRODID:-//test//CN",
            "BEGIN:VEVENT", "UID:orphan@test", "DTSTAMP:20260101T000000Z",
            "RECURRENCE-ID:20260102T100000Z", "DTSTART:20260108T100000Z", "DTEND:20260108T110000Z",
            "SUMMARY:孤儿例外", "END:VEVENT", "END:VCALENDAR",
        ).joinToString("\r\n", "", "\r\n")
        val row = resource("orphan", "orphan@test", ics)
        val out = expandTimed(listOf(row, row), Instant.parse("2026-01-08T00:00:00Z"), Instant.parse("2026-01-09T00:00:00Z"), utc)
        assertEquals(1, out.size)
        assertEquals(RecurrenceSlot.ExactInstant(Instant.parse("2026-01-02T10:00:00Z")), (out[0].id as OccurrenceId.Recurring).originalSlot)
        assertEquals("orphan", out.single().owner.event.id)
        assertNull(out.single().master)
    }

    @Test
    fun `内嵌高 sequence 例外优先于分离的低 sequence 例外并归主行`() {
        val ics = listOf(
            "BEGIN:VCALENDAR", "VERSION:2.0", "PRODID:-//test//CN",
            "BEGIN:VEVENT", "UID:seq@test", "DTSTAMP:20260101T000000Z",
            "DTSTART:20260101T100000Z", "DTEND:20260101T110000Z", "RRULE:FREQ=DAILY;COUNT=3",
            "SUMMARY:主事件", "END:VEVENT",
            "BEGIN:VEVENT", "UID:seq@test", "DTSTAMP:20260101T000000Z",
            "RECURRENCE-ID:20260102T100000Z", "DTSTART:20260102T120000Z", "DTEND:20260102T130000Z",
            "SEQUENCE:2", "SUMMARY:内嵌新版", "END:VEVENT", "END:VCALENDAR",
        ).joinToString("\r\n", "", "\r\n")
        val detached = listOf(
            "BEGIN:VCALENDAR", "VERSION:2.0", "PRODID:-//test//CN",
            "BEGIN:VEVENT", "UID:seq@test", "DTSTAMP:20260101T000000Z",
            "RECURRENCE-ID:20260102T100000Z", "DTSTART:20260102T110000Z", "DTEND:20260102T120000Z",
            "SEQUENCE:1", "SUMMARY:分离旧版", "END:VEVENT", "END:VCALENDAR",
        ).joinToString("\r\n", "", "\r\n")
        val master = resource("m", "seq@test", ics)
        val ex = resource("ex", "seq@test", detached)
        val out = expandTimed(listOf(master, ex), Instant.parse("2026-01-01T00:00:00Z"), Instant.parse("2026-01-04T00:00:00Z"), utc)
        assertEquals(
            listOf("2026-01-01T10:00:00Z", "2026-01-02T12:00:00Z", "2026-01-03T10:00:00Z"),
            out.map { (it.span as InstantRange).start.toString() },
        )
        assertEquals("m", out[1].owner.event.id)
        assertEquals(1, out[1].owner.index)
        assertEquals(0, out[1].master?.index)
        assertEquals("内嵌新版", out[1].effective.summary)
    }

    @Test
    fun `分离例外自己的 vtimezone 也参与解析`() {
        val ics = listOf(
            "BEGIN:VCALENDAR", "VERSION:2.0", "PRODID:-//test//CN",
            "BEGIN:VEVENT", "UID:tz-ex@test", "DTSTAMP:20260101T000000Z",
            "DTSTART:20260101T010000Z", "DTEND:20260101T020000Z", "RRULE:FREQ=DAILY;COUNT=3",
            "SUMMARY:主事件", "END:VEVENT", "END:VCALENDAR",
        ).joinToString("\r\n", "", "\r\n")
        val detached = listOf(
            "BEGIN:VCALENDAR", "VERSION:2.0", "PRODID:-//test//CN",
            "BEGIN:VTIMEZONE", "TZID:Audit/Fixed",
            "BEGIN:STANDARD", "DTSTART:19700101T000000", "TZOFFSETFROM:+0800", "TZOFFSETTO:+0800",
            "TZNAME:+08", "END:STANDARD", "END:VTIMEZONE",
            "BEGIN:VEVENT", "UID:tz-ex@test", "DTSTAMP:20260101T000000Z",
            "RECURRENCE-ID:20260102T010000Z",
            "DTSTART;TZID=Audit/Fixed:20260104T100000", "DTEND;TZID=Audit/Fixed:20260104T110000",
            "SEQUENCE:2", "SUMMARY:自定义时区例外", "END:VEVENT", "END:VCALENDAR",
        ).joinToString("\r\n", "", "\r\n")
        val master = resource("m", "tz-ex@test", ics)
        val ex = resource("ex", "tz-ex@test", detached)
        val out = expandTimed(listOf(master, ex), Instant.parse("2026-01-04T00:00:00Z"), Instant.parse("2026-01-05T00:00:00Z"), utc)
        assertEquals(listOf("2026-01-04T02:00:00Z"), out.map { (it.span as InstantRange).start.toString() })
        assertEquals("ex", out[0].owner.event.id)
    }

    @Test
    fun `同 RID 同 sequence 同 DTSTAMP 时优先分离例外并保留归属`() {
        val ics = listOf(
            "BEGIN:VCALENDAR", "VERSION:2.0", "PRODID:-//test//CN",
            "BEGIN:VEVENT", "UID:tie@test", "DTSTAMP:20260101T000000Z",
            "DTSTART:20260101T100000Z", "DTEND:20260101T110000Z", "RRULE:FREQ=DAILY;COUNT=3",
            "SUMMARY:主事件", "END:VEVENT",
            "BEGIN:VEVENT", "UID:tie@test", "DTSTAMP:20260101T000000Z",
            "RECURRENCE-ID:20260102T100000Z", "DTSTART:20260102T090000Z", "DTEND:20260102T100000Z",
            "SEQUENCE:2", "SUMMARY:内嵌", "END:VEVENT", "END:VCALENDAR",
        ).joinToString("\r\n", "", "\r\n")
        val detached = listOf(
            "BEGIN:VCALENDAR", "VERSION:2.0", "PRODID:-//test//CN",
            "BEGIN:VEVENT", "UID:tie@test", "DTSTAMP:20260101T000000Z",
            "RECURRENCE-ID:20260102T100000Z", "DTSTART:20260102T100000Z", "DTEND:20260102T110000Z",
            "SEQUENCE:2", "SUMMARY:分离", "END:VEVENT", "END:VCALENDAR",
        ).joinToString("\r\n", "", "\r\n")
        val master = resource("m", "tie@test", ics)
        val ex = resource("ex", "tie@test", detached)
        val out = expandTimed(listOf(master, ex), Instant.parse("2026-01-01T00:00:00Z"), Instant.parse("2026-01-04T00:00:00Z"), utc)
        assertEquals(
            listOf("2026-01-01T10:00:00Z", "2026-01-02T10:00:00Z", "2026-01-03T10:00:00Z"),
            out.map { (it.span as InstantRange).start.toString() },
        )
        assertEquals("ex", out[1].owner.event.id)
    }

    @Test
    fun `无主分离例外的等价 RID 只保留最高 sequence`() {
        fun orphan(id: String, rid: String, seq: Int): Event {
            val ics = listOf(
                "BEGIN:VCALENDAR", "VERSION:2.0", "PRODID:-//test//CN",
                "BEGIN:VEVENT", "UID:orphan-eq@test", "DTSTAMP:20260101T000000Z",
                (if (rid.startsWith(";")) "RECURRENCE-ID$rid" else "RECURRENCE-ID:$rid"), "SEQUENCE:$seq", "DTSTART:20260108T100000Z", "DTEND:20260108T110000Z",
                "SUMMARY:$id", "END:VEVENT", "END:VCALENDAR",
            ).joinToString("\r\n", "", "\r\n")
            return resource(id, "orphan-eq@test", ics)
        }
        val older = orphan("old", "20260102T140000Z", 1)
        val newer = orphan("new", ";TZID=America/New_York:20260102T090000", 2)
        val out = expandTimed(listOf(older, newer), Instant.parse("2026-01-08T00:00:00Z"), Instant.parse("2026-01-09T00:00:00Z"), utc)
        assertEquals(1, out.size)
        assertEquals("new", out[0].owner.event.id)
    }

    @Test
    fun `分离的全天例外归到例外行`() {
        val zone = ZoneId.of("Pacific/Apia")
        val masterIcs = listOf(
            "BEGIN:VCALENDAR", "VERSION:2.0", "PRODID:-//test//CN",
            "BEGIN:VEVENT", "UID:apia-ex@test", "DTSTAMP:20111201T000000Z",
            "DTSTART;VALUE=DATE:20111229", "DTEND;VALUE=DATE:20111230", "RRULE:FREQ=DAILY;COUNT=3",
            "SUMMARY:主事件", "END:VEVENT", "END:VCALENDAR",
        ).joinToString("\r\n", "", "\r\n")
        val exIcs = listOf(
            "BEGIN:VCALENDAR", "VERSION:2.0", "PRODID:-//test//CN",
            "BEGIN:VEVENT", "UID:apia-ex@test", "DTSTAMP:20111201T000000Z",
            "RECURRENCE-ID;VALUE=DATE:20111229", "DTSTART;VALUE=DATE:20111231", "DTEND;VALUE=DATE:20120101",
            "SUMMARY:挪到跳日之后", "END:VEVENT", "END:VCALENDAR",
        ).joinToString("\r\n", "", "\r\n")
        val master = resource("m", "apia-ex@test", masterIcs)
        val ex = resource("ex", "apia-ex@test", exIcs)
        val out = expandDates(listOf(master, ex), "2011-12-29", "2012-01-02", zone)
        assertTrue(out.any { it.owner.event.id == "ex" && it.span == DateRange(LocalDate.of(2011, 12, 31), LocalDate.of(2012, 1, 1)) })
    }

    @Test
    fun `跳日的两个全天例外分别归到各自例外行`() {
        val zone = ZoneId.of("Pacific/Apia")
        fun ics(rid: String, moved: String) = listOf(
            "BEGIN:VCALENDAR", "VERSION:2.0", "PRODID:-//test//CN",
            "BEGIN:VEVENT", "UID:apia-two@test", "DTSTAMP:20111201T000000Z",
            "RECURRENCE-ID;VALUE=DATE:$rid", "DTSTART;VALUE=DATE:$moved", "DTEND;VALUE=DATE:${moved.toInt() + 1}",
            "SUMMARY:$moved", "END:VEVENT", "END:VCALENDAR",
        ).joinToString("\r\n", "", "\r\n")
        val masterIcs = listOf(
            "BEGIN:VCALENDAR", "VERSION:2.0", "PRODID:-//test//CN",
            "BEGIN:VEVENT", "UID:apia-two@test", "DTSTAMP:20111201T000000Z",
            "DTSTART;VALUE=DATE:20111230", "DTEND;VALUE=DATE:20120101", "RRULE:FREQ=DAILY;COUNT=2",
            "SUMMARY:主事件", "END:VEVENT", "END:VCALENDAR",
        ).joinToString("\r\n", "", "\r\n")
        val master = resource("m", "apia-two@test", masterIcs)
        val ex30 = resource("ex30", "apia-two@test", ics("20111230", "20120102"))
        val ex31 = resource("ex31", "apia-two@test", ics("20111231", "20120103"))
        val out = expandDates(listOf(master, ex30, ex31), "2012-01-01", "2012-01-05", zone)
        assertEquals(mapOf(
            "ex30" to RecurrenceSlot.CivilDate(LocalDate.parse("2011-12-30")),
            "ex31" to RecurrenceSlot.CivilDate(LocalDate.parse("2011-12-31")),
        ), out.associate { it.owner.event.id to (it.id as OccurrenceId.Recurring).originalSlot })
    }

    @Test
    fun `内嵌例外改到全天时保留原始系列身份并出现在新日期`() {
        val ics = listOf(
            "BEGIN:VCALENDAR", "VERSION:2.0", "PRODID:-//test//CN",
            "BEGIN:VEVENT", "UID:cross@test", "DTSTAMP:20260101T000000Z",
            "DTSTART:20260301T100000Z", "DTEND:20260301T110000Z", "RRULE:FREQ=DAILY;COUNT=2",
            "SUMMARY:主事件", "END:VEVENT",
            "BEGIN:VEVENT", "UID:cross@test", "DTSTAMP:20260101T000000Z",
            "RECURRENCE-ID:20260302T100000Z", "DTSTART;VALUE=DATE:20260304", "DTEND;VALUE=DATE:20260305",
            "SUMMARY:改全天", "END:VEVENT", "END:VCALENDAR",
        ).joinToString("\r\n", "", "\r\n")
        val master = resource("m", "cross@test", ics)
        val out = expandDates(listOf(master), "2026-03-04", "2026-03-05", utc)
        assertEquals(1, out.size)
        assertEquals(DateRange(LocalDate.parse("2026-03-04"), LocalDate.parse("2026-03-05")), out.single().span)
        assertEquals(RecurrenceSlot.ExactInstant(Instant.parse("2026-03-02T10:00:00Z")),
            (out.single().id as OccurrenceId.Recurring).originalSlot)
    }

    @Test
    fun `浮动主的浮动和 UTC RID 按不同槽位保留`() {
        val ics = listOf(
            "BEGIN:VCALENDAR", "VERSION:2.0", "PRODID:-//test//CN",
            "BEGIN:VEVENT", "UID:eq@test", "DTSTAMP:20260101T000000Z",
            "DTSTART:20260301T100000", "DTEND:20260301T110000", "RRULE:FREQ=DAILY;COUNT=2",
            "SUMMARY:主事件", "END:VEVENT",
            "BEGIN:VEVENT", "UID:eq@test", "DTSTAMP:20260101T000000Z",
            "RECURRENCE-ID:20260302T100000", "DTSTART:20260304T120000", "DTEND:20260304T130000",
            "SEQUENCE:1", "SUMMARY:浮动例外", "END:VEVENT",
            "BEGIN:VEVENT", "UID:eq@test", "DTSTAMP:20260101T000000Z",
            "RECURRENCE-ID:20260302T100000Z", "DTSTART:20260304T130000Z", "DTEND:20260304T140000Z",
            "SEQUENCE:2", "SUMMARY:UTC 例外", "END:VEVENT", "END:VCALENDAR",
        ).joinToString("\r\n", "", "\r\n")
        val master = resource("m", "eq@test", ics)
        val out = expandTimed(listOf(master), Instant.parse("2026-03-04T00:00:00Z"), Instant.parse("2026-03-05T00:00:00Z"), utc)
        assertEquals(listOf("2026-03-04T13:00:00Z", "2026-03-04T12:00:00Z"), out.map { (it.span as InstantRange).start.toString() })
        assertEquals(listOf(
            RecurrenceSlot.ExactInstant(Instant.parse("2026-03-02T10:00:00Z")),
            RecurrenceSlot.FloatingWall(LocalDateTime.parse("2026-03-02T10:00:00")),
        ), out.map { (it.id as OccurrenceId.Recurring).originalSlot })
    }

    @Test
    fun `UTC EXDATE 只排除其绝对槽并保留同字面浮动例外`() {
        val ics = listOf(
            "BEGIN:VCALENDAR", "VERSION:2.0", "PRODID:-//test//CN",
            "BEGIN:VEVENT", "UID:ex@test", "DTSTAMP:20260101T000000Z",
            "DTSTART:20260301T100000", "DTEND:20260301T110000", "RRULE:FREQ=DAILY;COUNT=2",
            "EXDATE:20260302T100000Z", "SUMMARY:主事件", "END:VEVENT",
            "BEGIN:VEVENT", "UID:ex@test", "DTSTAMP:20260101T000000Z",
            "RECURRENCE-ID:20260302T100000", "DTSTART:20260304T120000", "DTEND:20260304T130000",
            "SEQUENCE:1", "SUMMARY:浮动例外", "END:VEVENT",
            "BEGIN:VEVENT", "UID:ex@test", "DTSTAMP:20260101T000000Z",
            "RECURRENCE-ID:20260302T100000Z", "DTSTART:20260304T130000Z", "DTEND:20260304T140000Z",
            "SEQUENCE:2", "SUMMARY:UTC 例外", "END:VEVENT", "END:VCALENDAR",
        ).joinToString("\r\n", "", "\r\n")
        val master = resource("m", "ex@test", ics)
        val out = expandTimed(listOf(master), Instant.parse("2026-03-04T00:00:00Z"), Instant.parse("2026-03-05T00:00:00Z"), utc)
        assertEquals(Instant.parse("2026-03-04T12:00:00Z"), (out.single().span as InstantRange).start)
        assertEquals(RecurrenceSlot.FloatingWall(LocalDateTime.parse("2026-03-02T10:00:00")),
            (out.single().id as OccurrenceId.Recurring).originalSlot)
    }
}
