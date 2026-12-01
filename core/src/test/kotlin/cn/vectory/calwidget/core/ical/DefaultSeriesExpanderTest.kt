package cn.vectory.calwidget.core.ical

import cn.vectory.calwidget.core.ical.Fixtures.NY
import cn.vectory.calwidget.core.ical.Fixtures.SH
import cn.vectory.calwidget.core.ical.Fixtures.UTC
import cn.vectory.calwidget.core.ical.Fixtures.allDay
import cn.vectory.calwidget.core.ical.Fixtures.at
import cn.vectory.calwidget.core.ical.Fixtures.date
import cn.vectory.calwidget.core.ical.Fixtures.dayWindow
import cn.vectory.calwidget.core.ical.Fixtures.event
import cn.vectory.calwidget.core.ical.Fixtures.floating
import cn.vectory.calwidget.core.ical.Fixtures.utc
import cn.vectory.calwidget.core.ical.Fixtures.utcEvent
import cn.vectory.calwidget.core.ical.Fixtures.zoned
import cn.vectory.calwidget.core.ical.Fixtures.zonedEvent
import cn.vectory.calwidget.core.series.Completeness
import cn.vectory.calwidget.core.series.CountResult
import cn.vectory.calwidget.core.series.DateRange
import cn.vectory.calwidget.core.series.DefaultSeriesExpander
import cn.vectory.calwidget.core.series.ExpansionBudget
import cn.vectory.calwidget.core.series.ExpansionResult
import cn.vectory.calwidget.core.series.InstantRange
import cn.vectory.calwidget.core.series.OccurrenceId
import cn.vectory.calwidget.core.series.QueryWindow
import cn.vectory.calwidget.core.series.RecurrenceSlot
import cn.vectory.calwidget.core.series.ResolvedOccurrence
import cn.vectory.calwidget.core.series.ResolveResult
import cn.vectory.calwidget.core.series.SeriesAssembler
import cn.vectory.calwidget.core.series.SeriesAssembly
import cn.vectory.calwidget.core.series.SeriesAssemblyFixtures.row
import cn.vectory.calwidget.core.series.StopReason
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter

class DefaultSeriesExpanderTest {
    private val expander = DefaultSeriesExpander()
    private val budget = ExpansionBudget(1_000_000, 5_000)

    private fun day(month: Int, day: Int, year: Int = 2026) = LocalDate.of(year, month, day)

    private fun dt(month: Int, day: Int, hour: Int, minute: Int = 0, second: Int = 0, year: Int = 2026) =
        LocalDateTime.of(year, month, day, hour, minute, second)

    private val ResolvedOccurrence.start: Instant get() = (span as InstantRange).start
    private val ResolvedOccurrence.end: Instant get() = (span as InstantRange).endExcl
    private val ResolvedOccurrence.allDayStart: LocalDate get() = (span as DateRange).start
    private val ResolvedOccurrence.allDayEndExcl: LocalDate get() = (span as DateRange).endExcl
    private val ResolvedOccurrence.slot: RecurrenceSlot get() = (id as OccurrenceId.Recurring).originalSlot
    private fun instantSlot(at: Instant) = RecurrenceSlot.ExactInstant(at)
    private fun List<ResolvedOccurrence>.dates() = map { it.allDayStart }
    private fun List<ResolvedOccurrence>.md() = times(UTC).map { it.substring(5, 10) }
    private fun List<ResolvedOccurrence>.mdDay() = map { it.start.atZone(UTC).dayOfMonth }

    private fun List<ResolvedOccurrence>.times(zone: ZoneId): List<String> {
        val format = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm").withZone(zone)
        return map { format.format(it.start) }
    }

    private fun assembly(master: ParsedVEvent, zone: ZoneId, exceptions: List<ParsedVEvent> = emptyList()): SeriesAssembly {
        val rows = listOf(master).plus(exceptions).mapIndexed { index, event ->
            row("resource-$index", Fixtures.component(event), uid = event.uid)
        }
        return SeriesAssembler().assemble(rows, zone).values.single()
    }

    private fun series(master: ParsedVEvent, zone: ZoneId, exceptions: List<ParsedVEvent> = emptyList()) =
        (assembly(master, zone, exceptions) as SeriesAssembly.Ready).series

    private fun completeItems(result: ExpansionResult<ResolvedOccurrence>): List<ResolvedOccurrence> {
        assertEquals(Completeness.Complete, result.completeness)
        return result.items
    }

    private fun expand(
        master: ParsedVEvent, start: LocalDate, days: Long, zone: ZoneId = UTC, systemZone: ZoneId = zone,
    ) = expandIn(master, emptyList(), start, days, zone, systemZone)

    private fun expandIn(
        master: ParsedVEvent, exceptions: List<ParsedVEvent>, start: LocalDate, days: Long,
        zone: ZoneId = UTC, systemZone: ZoneId = zone,
    ) = completeItems(expander.expand(
        series(master, systemZone, exceptions), QueryWindow.forDates(DateRange(start, start.plusDays(days)), zone), budget,
    ))

    private fun expandTimed(
        master: ParsedVEvent, exceptions: List<ParsedVEvent>, start: Instant, end: Instant, zone: ZoneId,
        budget: ExpansionBudget = this.budget,
    ): List<ResolvedOccurrence> {
        val emptyDates = DateRange(LocalDate.EPOCH, LocalDate.EPOCH)
        return completeItems(expander.expand(series(master, zone, exceptions), QueryWindow(emptyDates, InstantRange(start, end)), budget))
    }

    private fun count(master: ParsedVEvent, zone: ZoneId, cap: Long = 1_000_000) =
        expander.count(series(master, zone), cap, budget)

    private fun single(master: ParsedVEvent, zone: ZoneId): ResolvedOccurrence {
        val series = series(master, zone)
        return (expander.resolve(series, OccurrenceId.Single(series.key), budget) as ResolveResult.Found).occurrence
    }

    // ------------------------------------------------------------------ DAILY

    @Test
    fun `never matching daily rule keeps dtstart across expansion budgets`() {
        val start = day(1, 1)
        val series = series(allDay(start, "FREQ=DAILY;BYMONTH=2;BYMONTHDAY=30"), UTC)
        val window = QueryWindow.forDates(DateRange(start, start.plusYears(30)), UTC)
        val expander = DefaultSeriesExpander { 0L }

        val complete = expander.expand(series, window, budget)
        assertEquals(Completeness.Complete, complete.completeness)
        assertEquals(listOf(OccurrenceId.Recurring(series.key, RecurrenceSlot.CivilDate(start))), complete.items.map { it.id })
        assertEquals(listOf(DateRange(start, start.plusDays(1))), complete.items.map { it.span })

        val partial = expander.expand(series, window, budget.copy(maxSteps = 128))
        assertEquals(ExpansionResult(complete.items, Completeness.Partial(setOf(StopReason.STEPS))), partial)
    }

    @Test
    fun `daily interval 1 yields one instance per day with exact original slots`() {
        val occ = expand(utcEvent(dt(3, 1, 9), rrule = "FREQ=DAILY"), day(3, 1), 14)
        assertEquals(14, occ.size)
        assertEquals(14, occ.map { it.start }.distinct().size)
        assertEquals(at(day(3, 1), "09:00"), occ.first().start)
        assertEquals(at(day(3, 14), "09:00"), occ.last().start)
        assertTrue(occ.all { it.end == it.start.plus(Duration.ofHours(1)) })
        assertTrue(occ.all { it.slot == instantSlot(it.start) })
        assertTrue(occ.all { it.span is InstantRange })
        assertTrue(occ.zipWithNext().all { (a, b) -> Duration.between(a.start, b.start) == Duration.ofDays(1) })
        assertEquals((1..14).toList(), occ.mdDay())
    }

    @Test
    fun `daily interval 2 keeps dtstart parity`() {
        val occ = expand(utcEvent(dt(3, 1, 9), rrule = "FREQ=DAILY;INTERVAL=2"), day(3, 1), 14)
        assertEquals(listOf("03-01", "03-03", "03-05", "03-07", "03-09", "03-11", "03-13"), occ.md())
        // 窗口起点不在步进相位上时仍按相位展开（03-02 起的窗口首个实例是 03-03）
        val shifted = expand(utcEvent(dt(3, 1, 9), rrule = "FREQ=DAILY;INTERVAL=2"), day(3, 2), 4)
        assertEquals(listOf("03-03", "03-05"), shifted.md())
    }

    @Test
    fun `count includes dtstart and ends expansion`() {
        val occ = expand(utcEvent(dt(3, 1, 9), rrule = "FREQ=DAILY;COUNT=3"), day(3, 1), 14)
        assertEquals(listOf("03-01", "03-02", "03-03"), occ.md())
        assertTrue(expand(utcEvent(dt(3, 1, 9), rrule = "FREQ=DAILY;COUNT=3"), day(3, 5), 7).isEmpty())
        // COUNT=1 → 仅 DTSTART
        assertEquals(listOf("03-01"), expand(utcEvent(dt(3, 1, 9), rrule = "FREQ=DAILY;COUNT=1"), day(3, 1), 14).md())
    }

    @Test
    fun `dtstart not matching the rule is still the first instance and counts`() {
        // 2026-03-03 是周二；规则为周三/周五
        val occ = expand(utcEvent(dt(3, 3, 9), rrule = "FREQ=WEEKLY;BYDAY=WE,FR;WKST=MO"), day(3, 1), 14)
        assertEquals(listOf("03-03", "03-04", "03-06", "03-11", "03-13"), occ.md())
        assertEquals(listOf("03-03", "03-04"), expand(utcEvent(dt(3, 3, 9), rrule = "FREQ=WEEKLY;BYDAY=WE,FR;WKST=MO;COUNT=2"), day(3, 1), 14).md())
    }

    @Test
    fun `until date on timed rule includes whole date`() {
        val occ = expand(utcEvent(dt(3, 1, 9), rrule = "FREQ=DAILY;UNTIL=20260303"), day(3, 1), 14)
        assertEquals(listOf("03-01", "03-02", "03-03"), occ.md())
    }

    @Test
    fun `until date-time is inclusive to the second`() {
        val master = utcEvent(dt(3, 30, 23, 59, 59), rrule = "FREQ=DAILY;UNTIL=20260331T235959Z")
        assertEquals(listOf("03-30", "03-31"), expand(master, day(3, 30), 3).md())
        val earlier = utcEvent(dt(3, 30, 23, 59, 59), rrule = "FREQ=DAILY;UNTIL=20260331T235958Z")
        assertEquals(listOf("03-30"), expand(earlier, day(3, 30), 3).md())
    }

    @Test
    fun `until date on all-day rule includes that date`() {
        val occ = expand(allDay(day(3, 1), "FREQ=DAILY;UNTIL=20260305"), day(3, 1), 14, UTC)
        assertEquals((1..5).map { day(3, it) }, occ.dates())
    }

    // ------------------------------------------------------------------ WEEKLY

    @Test
    fun `weekly byday mo we fr over march`() {
        val occ = expand(utcEvent(dt(3, 2, 10), rrule = "FREQ=WEEKLY;BYDAY=MO,WE,FR;WKST=MO"), day(3, 1), 31)
        assertEquals(listOf(2, 4, 6, 9, 11, 13, 16, 18, 20, 23, 25, 27, 30), occ.mdDay())
        assertTrue(occ.all { it.start.atZone(UTC).hour == 10 })
        // 全月每天 10:00，共 13 个
        assertEquals(13, occ.size)
    }

    @Test
    fun `weekly without byday uses dtstart weekday`() {
        val occ = expand(utcEvent(dt(3, 4, 10), rrule = "FREQ=WEEKLY"), day(3, 1), 31)
        assertEquals(listOf("03-04", "03-11", "03-18", "03-25"), occ.md())
    }

    @Test
    fun `weekly interval 2 respects wkst`() {
        // DTSTART 2026-03-01 是周日；WKST=MO 时 DTSTART 所在周为 02-23~03-01，之后每隔一周（03-09~03-15、03-23~03-29）
        val master = utcEvent(dt(3, 1, 10), rrule = "FREQ=WEEKLY;INTERVAL=2;BYDAY=SU,MO;WKST=MO")
        assertEquals(listOf("03-01", "03-09", "03-15", "03-23", "03-29"), expand(master, day(3, 1), 31).md())
        val wkstSu = master.copy(rrule = "FREQ=WEEKLY;INTERVAL=2;BYDAY=SU,MO;WKST=SU")
        assertEquals(listOf("03-01", "03-02", "03-15", "03-16", "03-29", "03-30"), expand(wkstSu, day(3, 1), 31).md())
    }

    @Test
    fun `weekly with bymonth limit`() {
        val occ = expand(utcEvent(dt(2, 4, 10), rrule = "FREQ=WEEKLY;BYDAY=WE;BYMONTH=2"), day(2, 1), 120)
        assertEquals(listOf("02-04", "02-11", "02-18", "02-25"), occ.md())
        // 2027 年 2 月的周三
        val nextYear = expand(utcEvent(dt(2, 25, 10), rrule = "FREQ=WEEKLY;BYDAY=WE;BYMONTH=2"), LocalDate.of(2027, 1, 1), 59)
        assertEquals(listOf("02-03", "02-10", "02-17", "02-24"), nextYear.md())
    }

    // ------------------------------------------------------------------ MONTHLY

    @Test
    fun `monthly plain keeps dtstart day and skips shorter months`() {
        val occ = expand(allDay(day(1, 31), "FREQ=MONTHLY"), day(1, 1), 212)
        assertEquals(listOf(day(1, 31), day(3, 31), day(5, 31), day(7, 31)), occ.dates())
        assertTrue(occ.all { it.allDayEndExcl == it.allDayStart.plusDays(1) })
    }

    @Test
    fun `monthly second tuesday`() {
        val occ = expand(utcEvent(dt(1, 13, 9), rrule = "FREQ=MONTHLY;BYDAY=2TU"), day(1, 1), 120)
        assertEquals(listOf("01-13", "02-10", "03-10", "04-14"), occ.md())
    }

    @Test
    fun `monthly last friday`() {
        val occ = expand(utcEvent(dt(1, 30, 9), rrule = "FREQ=MONTHLY;BYDAY=-1FR"), day(1, 1), 120)
        assertEquals(listOf("01-30", "02-27", "03-27", "04-24"), occ.md())
    }

    @Test
    fun `monthly bymonthday minus 1`() {
        val occ = expand(allDay(day(1, 31), "FREQ=MONTHLY;BYMONTHDAY=-1"), day(1, 1), 120)
        assertEquals(listOf("01-31", "02-28", "03-31", "04-30"), occ.dates().map { "%02d-%02d".format(it.monthValue, it.dayOfMonth) })
        // 一个月内多个日号 + 跳过不存在的日号（2 月没有 30/31 日）
        val multi = expand(allDay(day(1, 1), "FREQ=MONTHLY;BYMONTHDAY=1,30,31"), day(1, 1), 120)
        assertEquals(listOf(day(1, 1), day(1, 30), day(1, 31), day(2, 1), day(3, 1), day(3, 30), day(3, 31), day(4, 1), day(4, 30)), multi.dates())
    }

    @Test
    fun `monthly bysetpos first weekday`() {
        val occ = expand(utcEvent(dt(1, 1, 9), rrule = "FREQ=MONTHLY;BYDAY=MO,TU,WE,TH,FR;BYSETPOS=1"), day(1, 1), 120)
        assertEquals(listOf("01-01", "02-02", "03-02", "04-01"), occ.md())
    }

    @Test
    fun `monthly bysetpos last weekday`() {
        val occ = expand(utcEvent(dt(1, 30, 9), rrule = "FREQ=MONTHLY;BYDAY=MO,TU,WE,TH,FR;BYSETPOS=-1"), day(1, 1), 120)
        assertEquals(listOf("01-30", "02-27", "03-31", "04-30"), occ.md())
    }

    @Test
    fun `monthly bysetpos picks multiple positions`() {
        // 每月第 1 与最后 1 天
        val occ = expand(allDay(day(1, 1), "FREQ=MONTHLY;BYMONTHDAY=1,2,3;BYSETPOS=1,-1"), day(1, 1), 90)
        assertEquals(listOf(day(1, 1), day(1, 3), day(2, 1), day(2, 3), day(3, 1), day(3, 3)), occ.dates())
    }

    @Test
    fun `monthly bymonthday and byday intersection is friday the 13th`() {
        val occ = expand(allDay(day(2, 13), "FREQ=MONTHLY;BYMONTHDAY=13;BYDAY=FR"), day(1, 1), 365)
        assertEquals(listOf(day(2, 13), day(3, 13), day(11, 13)), occ.dates())
    }

    @Test
    fun `monthly interval 3 from dtstart month`() {
        val occ = expand(allDay(day(2, 10), "FREQ=MONTHLY;INTERVAL=3"), day(1, 1), 365)
        assertEquals(listOf(day(2, 10), day(5, 10), day(8, 10), day(11, 10)), occ.dates())
    }

    // ------------------------------------------------------------------ YEARLY

    @Test
    fun `yearly plain on feb 29 only happens in leap years`() {
        val occ = expand(allDay(day(2, 29, year = 2024), "FREQ=YEARLY"), day(1, 1, year = 2024), 2192)
        assertEquals(listOf(day(2, 29, year = 2024), day(2, 29, year = 2028)), occ.dates())
    }

    @Test
    fun `yearly bymonth 11 byday 1th`() {
        val occ = expand(allDay(day(11, 6, year = 2025), "FREQ=YEARLY;BYMONTH=11;BYDAY=1TH"), day(1, 1, year = 2025), 730)
        assertEquals(listOf(day(11, 6, year = 2025), day(11, 5)), occ.dates())
    }

    @Test
    fun `yearly bymonth 11 byday 4th is thanksgiving`() {
        val occ = expand(allDay(day(11, 27, year = 2025), "FREQ=YEARLY;BYMONTH=11;BYDAY=4TH"), day(1, 1, year = 2025), 730)
        assertEquals(listOf(day(11, 27, year = 2025), day(11, 26)), occ.dates())
    }

    @Test
    fun `yearly byyearday first and last`() {
        val occ = expand(allDay(day(1, 1), "FREQ=YEARLY;BYYEARDAY=1,-1"), day(1, 1), 730)
        assertEquals(listOf(day(1, 1), day(12, 31), day(1, 1, year = 2027), day(12, 31, year = 2027)), occ.dates())
    }

    @Test
    fun `yearly byweekno and byday`() {
        val occ = expand(allDay(day(5, 11), "FREQ=YEARLY;BYWEEKNO=20;BYDAY=MO"), day(1, 1), 730)
        assertEquals(listOf(day(5, 11), day(5, 17, year = 2027)), occ.dates())
        // 第 1 周可跨年：2026 年第 1 周从 2025-12-29（周一）开始；早于 DTSTART 的候选不生成
        val w1 = expand(allDay(day(1, 1), "FREQ=YEARLY;BYWEEKNO=1;BYDAY=MO"), LocalDate.of(2025, 12, 1), 60)
        assertEquals(listOf(day(1, 1)), w1.dates())
        // DTSTART 本身就是 2026 年第 1 周的周一时，规则再次生成 DTSTART 也不得重复
        val crossYear = expand(allDay(day(12, 29, year = 2025), "FREQ=YEARLY;BYWEEKNO=1;BYDAY=MO"), LocalDate.of(2025, 12, 1), 60)
        assertEquals(listOf(day(12, 29, year = 2025)), crossYear.dates())
        // 2027 年第 1 周从 2027-01-04（周一）开始
        val y2027 = expand(allDay(day(12, 29, year = 2025), "FREQ=YEARLY;BYWEEKNO=1;BYDAY=MO"), LocalDate.of(2026, 12, 1), 60)
        assertEquals(listOf(day(1, 4, year = 2027)), y2027.dates())
    }

    @Test
    fun `yearly byday with ordinal counts from january`() {
        val occ = expand(allDay(day(5, 18), "FREQ=YEARLY;BYDAY=20MO"), day(1, 1), 365)
        assertEquals(listOf(day(5, 18)), occ.dates())
        val last = expand(allDay(day(12, 28), "FREQ=YEARLY;BYDAY=-1MO"), day(1, 1), 365)
        assertEquals(listOf(day(12, 28)), last.dates())
    }

    @Test
    fun `yearly BYDAY and BYMONTHDAY intersect in the inherited or explicit months`() {
        val rule = "FREQ=YEARLY;BYDAY=FR;BYMONTHDAY=13"
        val implicit = expand(allDay(day(2, 13), rule), day(1, 1), 365)
        val explicit = expand(allDay(day(2, 13), "$rule;BYMONTH=2,3,11"), day(1, 1), 365)
        assertEquals(listOf(day(2, 13)), implicit.dates())
        assertEquals(listOf(day(2, 13), day(3, 13), day(11, 13)), explicit.dates())
    }

    @Test
    fun `yearly bymonth bymonthday`() {
        val occ = expand(allDay(day(6, 15), "FREQ=YEARLY;BYMONTH=6;BYMONTHDAY=15"), day(1, 1), 730)
        assertEquals(listOf(day(6, 15), day(6, 15, year = 2027)), occ.dates())
    }

    // ------------------------------------------------------------------ 窗口

    @Test
    fun `instance overlapping window start is included and earlier one excluded`() {
        val master = utcEvent(dt(3, 8, 23), hours = 2, rrule = "FREQ=DAILY")
        val occ = expand(master, day(3, 10), 1)
        assertEquals(listOf("2026-03-09 23:00", "2026-03-10 23:00"), occ.times(UTC))
    }

    @Test
    fun `single event before window excluded and overlapping included`() {
        val master = utcEvent(dt(3, 9, 23), hours = 2)
        assertEquals(1, expand(master, day(3, 10), 1).size)
        assertTrue(expand(master, day(3, 11), 1).isEmpty())
        assertTrue(expand(master, day(3, 1), 1).isEmpty())
    }

    @Test
    fun `all-day multi-day instances intersect window`() {
        val master = event(dtStart = date(day(1, 1)), dtEnd = date(day(1, 4)), rrule = "FREQ=DAILY")
        val occ = expand(master, day(1, 5), 1)
        // 01-02~01-04 实例结束于 01-05 00:00（不包含），与窗口无交集
        assertEquals((3..5).map { day(1, it) }, occ.dates())
        assertTrue(occ.all { it.allDayEndExcl == it.allDayStart.plusDays(3) })
    }


    @Test
    fun `empty window yields nothing`() {
        val master = utcEvent(dt(3, 1, 9))
        val at = at(dt(3, 1, 9))
        assertTrue(expandTimed(master, emptyList(), at, at, UTC).isEmpty())
    }

    @Test
    fun `fast forward over long-running rule is exact`() {
        val master = utcEvent(dt(1, 1, 9), hours = 2, rrule = "FREQ=DAILY")
        assertEquals(listOf("2026-03-10 09:00"), expand(master, day(3, 10), 1).times(UTC))
        // 多日全天事件快进时保留足够余量
        val multi = event(dtStart = date(day(1, 1)), dtEnd = date(day(1, 4)), rrule = "FREQ=DAILY")
        assertEquals((3..5).map { day(1, it) }, expand(multi, day(1, 5), 1).dates())
        // 定时事件快进跨夏令时切换仍保持墙上时间
        val ny = zonedEvent(dt(1, 1, 9), NY, rrule = "FREQ=DAILY")
        val occ = expand(ny, day(3, 7), 3, NY)
        assertEquals(listOf("2026-03-07T14:00:00Z", "2026-03-08T13:00:00Z", "2026-03-09T13:00:00Z"), occ.map { it.start.toString() })
        // 快进仍需遵守从 DTSTART 开始计算的 COUNT。
        val counted = expand(utcEvent(dt(1, 1, 9), rrule = "FREQ=DAILY;COUNT=5"), day(3, 1), 5)
        assertTrue(counted.isEmpty())
    }

    // ------------------------------------------------------------------ DST

    @Test
    fun `daily keeps wall time across dst start`() {
        val master = zonedEvent(dt(3, 7, 9), NY, rrule = "FREQ=DAILY")
        val occ = expand(master, day(3, 7), 3, NY)
        assertEquals(listOf("2026-03-07T14:00:00Z", "2026-03-08T13:00:00Z", "2026-03-09T13:00:00Z"), occ.map { it.start.toString() })
        assertEquals(listOf(9, 9, 9), occ.map { it.start.atZone(NY).hour })
        assertEquals(Duration.ofHours(23), Duration.between(occ[0].start, occ[1].start))
        assertEquals(Duration.ofHours(24), Duration.between(occ[1].start, occ[2].start))
        assertTrue(occ.all { Duration.between(it.start, it.end) == Duration.ofHours(1) })
    }

    @Test
    fun `daily keeps wall time across dst end`() {
        val master = zonedEvent(dt(10, 31, 9), NY, rrule = "FREQ=DAILY")
        val occ = expand(master, day(10, 31), 2, NY)
        assertEquals(listOf("2026-10-31T13:00:00Z", "2026-11-01T14:00:00Z"), occ.map { it.start.toString() })
        assertEquals(Duration.ofHours(25), Duration.between(occ[0].start, occ[1].start))
        assertEquals(listOf(9, 9), occ.map { it.start.atZone(NY).hour })
    }

    @Test
    fun `floating daily uses system zone and dst`() {
        val master = event(dtStart = floating(dt(3, 7, 9)), dtEnd = floating(dt(3, 7, 10)), rrule = "FREQ=DAILY")
        val occ = expand(master, day(3, 7), 3, NY)
        assertEquals(listOf("2026-03-07T14:00:00Z", "2026-03-08T13:00:00Z", "2026-03-09T13:00:00Z"), occ.map { it.start.toString() })
        // 同一浮动规则在 UTC 系统时区下无夏令时
        val utcOcc = expand(master, day(3, 7), 3, UTC)
        assertEquals("2026-03-09T09:00:00Z", utcOcc.last().start.toString())
    }

    @Test
    fun `utc dtstart expands in utc wall time`() {
        val master = utcEvent(dt(3, 7, 9), rrule = "FREQ=DAILY")
        val occ = expand(master, day(3, 7), 3, NY)
        assertEquals(listOf("2026-03-07T09:00:00Z", "2026-03-08T09:00:00Z", "2026-03-09T09:00:00Z"), occ.map { it.start.toString() })
    }

    @Test
    fun `wall time inside dst gap resolves like java time`() {
        // 直接用原始 TZID 值：若先经 ZonedDateTime 构造，02:30 已被 java.time 归一化为 03:30，测不到解析路径
        val master = event(
            dtStart = IcsDateTime("20260308T023000", tzid = "America/New_York"),
            dtEnd = IcsDateTime("20260308T043000", tzid = "America/New_York"),
            rrule = "FREQ=DAILY",
        )
        val occ = expand(master, day(3, 8), 1, NY)
        // 02:30 不存在 → java.time 前移为 03:30 EDT；DTEND 04:30 EDT = 08:30Z，时长 1h
        assertEquals(Instant.parse("2026-03-08T07:30:00Z"), occ.single().start)
        assertEquals(Instant.parse("2026-03-08T08:30:00Z"), occ.single().end)
        assertEquals(Duration.ofHours(1), Duration.between(occ.single().start, occ.single().end))
    }

    @Test
    fun `rule candidate inside dst gap is skipped and does not count`() {
        // RFC 5545 §3.3.10：跳时里不存在的 02:30 不生成实例、不计入 COUNT；否则它会与 03:30 解析成同一时刻（07:30Z）
        val master = zonedEvent(dt(3, 8, 1, 30), NY, rrule = "FREQ=HOURLY;COUNT=4")
        val occ = expand(master, day(3, 8), 1, NY)
        assertEquals(
            listOf("2026-03-08T06:30:00Z", "2026-03-08T07:30:00Z", "2026-03-08T08:30:00Z", "2026-03-08T09:30:00Z"),
            occ.map { it.start.toString() },
        )
        assertEquals(occ.size, occ.map { it.start }.distinct().size)
        assertEquals(CountResult.Exact(4), count(master, NY))
    }

    @Test
    fun `dst gap skipped candidate does not trigger early exit on a narrow window`() {
        // 01:59 起每分钟一次、共 3 次（时长 1 分钟）：01:59 → 06:59Z；02:00–02:59 都在跳时里被跳过；真实实例是 03:00、03:01
        val start = dt(3, 8, 1, 59)
        val master = event(dtStart = zoned(start, NY), dtEnd = zoned(start.plusMinutes(1), NY), rrule = "FREQ=MINUTELY;INTERVAL=1;COUNT=3")
        val wide = expandTimed(master, emptyList(), dayWindow(day(3, 8), 1, NY).first, dayWindow(day(3, 8), 1, NY).second, NY)
        assertEquals(listOf("2026-03-08T06:59:00Z", "2026-03-08T07:00:00Z", "2026-03-08T07:01:00Z"), wide.map { it.start.toString() })
        // 窄窗口 [07:00Z, 07:02Z)：不存在候选 02:02 前移后的 07:02Z 不能让循环提前退出
        val narrow = expandTimed(master, emptyList(), Instant.parse("2026-03-08T07:00:00Z"), Instant.parse("2026-03-08T07:02:00Z"), NY)
        assertEquals(listOf("2026-03-08T07:00:00Z", "2026-03-08T07:01:00Z"), narrow.map { it.start.toString() })
    }

    @Test
    fun `dst gap period start does not end a narrow window scan with interval rules`() {
        // 01:45 起每 40 分钟一次、共 3 次：02:25 不存在；周期起点 02:25 前移后的 07:25Z 不能让 [.., 07:10Z) 的查询提前退出
        val start = dt(3, 8, 1, 45)
        val master = event(dtStart = zoned(start, NY), dtEnd = zoned(start.plusMinutes(15), NY), rrule = "FREQ=MINUTELY;INTERVAL=40;COUNT=3")
        val narrow = expandTimed(master, emptyList(), Instant.parse("2026-03-08T06:00:00Z"), Instant.parse("2026-03-08T07:10:00Z"), NY)
        assertEquals(listOf("2026-03-08T06:45:00Z", "2026-03-08T07:05:00Z"), narrow.map { it.start.toString() })
        // 每分钟、COUNT=100 时 [07:00Z, 07:03Z) 应得到 03:00–03:02 三个真实实例
        val s2 = dt(3, 8, 1, 59)
        val minutely = event(dtStart = zoned(s2, NY), dtEnd = zoned(s2.plusMinutes(1), NY), rrule = "FREQ=MINUTELY;COUNT=100")
        val three = expandTimed(minutely, emptyList(), Instant.parse("2026-03-08T07:00:00Z"), Instant.parse("2026-03-08T07:03:00Z"), NY)
        assertEquals(listOf("2026-03-08T07:00:00Z", "2026-03-08T07:01:00Z", "2026-03-08T07:02:00Z"), three.map { it.start.toString() })
    }

    @Test
    fun `weekly bysetpos picks the first existing candidate in a dst gap week`() {
        // 周日 02:30 起、每周日/周一取第 1 个：3 月 8 日周日 02:30 不存在，当周应选 3 月 9 日周一
        val master = zonedEvent(dt(3, 1, 2, 30), NY, rrule = "FREQ=WEEKLY;WKST=SU;BYDAY=SU,MO;BYSETPOS=1;COUNT=3")
        val occ = expand(master, day(3, 1), 31, NY)
        assertEquals(listOf("2026-03-01T02:30", "2026-03-09T02:30", "2026-03-15T02:30"), occ.map { it.start.atZone(NY).toLocalDateTime().toString() })
    }

    @Test
    fun `forced dtstart exhausting count suppresses the rest of the first period`() {
        // 周一开始、FREQ=WEEKLY;BYDAY=TU;COUNT=1：DTSTART 计入 COUNT，只应返回周一
        val master = utcEvent(dt(3, 2, 9), rrule = "FREQ=WEEKLY;BYDAY=TU;COUNT=1") // 2026-03-02 是周一
        val occ = expandTimed(master, emptyList(), Instant.parse("2026-03-01T00:00:00Z"), Instant.parse("2026-03-20T00:00:00Z"), UTC)
        assertEquals(listOf("2026-03-02T09:00:00Z"), occ.map { it.start.toString() })
    }

    @Test
    fun `secondly rules retain COUNT across the Casey and Apia gaps`() {
        // Casey 跳过 10,800 个墙钟秒，Apia 跳过 86,400 个。
        val casey = ZoneId.of("Antarctica/Casey")
        val a = LocalDateTime.of(2018, 10, 7, 3, 59, 59)
        val caseyMaster = event(dtStart = zoned(a, casey), dtEnd = zoned(a.plusSeconds(1), casey), rrule = "FREQ=SECONDLY;COUNT=2")
        val caseyOcc = expandTimed(caseyMaster, emptyList(), a.atZone(casey).toInstant().minusSeconds(60), a.atZone(casey).toInstant().plusSeconds(4 * 3600), casey)
        assertEquals(listOf(a, LocalDateTime.of(2018, 10, 7, 7, 0, 0)).map { it.atZone(casey).toInstant() }, caseyOcc.map { it.start })
        assertEquals(CountResult.Exact(2), count(caseyMaster, casey))

        val b = LocalDateTime.of(2020, 10, 4, 0, 0, 58)
        val casey2020 = event(dtStart = zoned(b, casey), dtEnd = zoned(b.plusSeconds(1), casey), rrule = "FREQ=SECONDLY;COUNT=3")
        val third = LocalDateTime.of(2020, 10, 4, 3, 1, 0).atZone(casey).toInstant()
        // 窗口 [16:01:00Z, 16:01:02Z)：只剩跳时之后的第三个实例（前两个在 16:00:58Z / 16:00:59Z，已结束）
        val narrow = expandTimed(casey2020, emptyList(), third, third.plusSeconds(2), casey)
        assertEquals(listOf(third), narrow.map { it.start })
        assertEquals(CountResult.Exact(3), count(casey2020, casey))

        // Apia 2011-12-30 整天不存在：跨过它之后的下一秒仍是有效实例
        val apia = ZoneId.of("Pacific/Apia")
        val c = LocalDateTime.of(2011, 12, 29, 23, 59, 59)
        val apiaMaster = event(dtStart = zoned(c, apia), dtEnd = zoned(c.plusSeconds(1), apia), rrule = "FREQ=SECONDLY;COUNT=3")
        val afterSkip = LocalDateTime.of(2011, 12, 31, 0, 0, 0).atZone(apia).toInstant()
        val apiaOcc = expandTimed(apiaMaster, emptyList(), c.atZone(apia).toInstant().minusSeconds(60), afterSkip.plusSeconds(60), apia)
        assertEquals(listOf(c.atZone(apia).toInstant(), afterSkip, afterSkip.plusSeconds(1)), apiaOcc.map { it.start })
        assertEquals(CountResult.Exact(3), count(apiaMaster, apia))
    }

    @Test
    fun `apia skipped day preserves the rank of the first seconds after the gap`() {
        // Apia 2011-12-30 整天不存在：从 12-29 20:00 起每秒一次、共 14,402 个实例，
        // 跳时后的前两秒分别是第 14,401 和 14,402 个实例。
        val apia = ZoneId.of("Pacific/Apia")
        val start = LocalDateTime.of(2011, 12, 29, 20, 0, 0)
        val master = event(dtStart = zoned(start, apia), dtEnd = zoned(start.plusSeconds(1), apia), rrule = "FREQ=SECONDLY;COUNT=14402")
        val first = LocalDateTime.of(2011, 12, 31, 0, 0, 0).atZone(apia).toInstant()
        val occ = expandTimed(master, emptyList(), first, first.plusSeconds(2), apia)
        assertEquals(listOf(first, first.plusSeconds(1)), occ.map { it.start })
        assertEquals(CountResult.Exact(14402), count(master, apia))
    }

    @Test
    fun `window ending exactly at a gap start does not scan the whole gap`() {
        // 窗口终点恰为跳时起点：最后一个有效周期之后应立即跨过整段跳时并退出窗口判断。
        // 500 步足以求值 60 个有效秒槽，无法逐秒扫描跳过的 86,400 个墙钟值。
        val apia = ZoneId.of("Pacific/Apia")
        val start = LocalDateTime.of(2011, 12, 29, 23, 59, 0)
        val master = event(dtStart = zoned(start, apia), dtEnd = zoned(start.plusSeconds(1), apia), rrule = "FREQ=SECONDLY")
        val occ = expandTimed(master, emptyList(), start.atZone(apia).toInstant(),
            Instant.parse("2011-12-30T10:00:00Z"), apia, ExpansionBudget(500, 5_000))
        assertEquals(60, occ.size)
    }

    @Test
    fun `window spanning a long gap includes the seconds after it`() {
        // 无 COUNT 时窗口跨越整段跳时（Apia 24 小时 = 86,400 个不存在的秒）：跳时之后的 2 秒仍必须返回
        val apia = ZoneId.of("Pacific/Apia")
        val start = LocalDateTime.of(2011, 12, 29, 23, 59, 58)
        val master = event(dtStart = zoned(start, apia), dtEnd = zoned(start.plusSeconds(1), apia), rrule = "FREQ=SECONDLY")
        val after = Instant.parse("2011-12-30T10:00:00Z")
        val occ = expandTimed(master, emptyList(), start.atZone(apia).toInstant(), after.plusSeconds(2), apia)
        assertEquals(
            listOf(start.atZone(apia).toInstant(), start.plusSeconds(1).atZone(apia).toInstant(), after, after.plusSeconds(1)),
            occ.map { it.start },
        )
    }

    @Test
    fun `hourly grid keeps a valid candidate after a Casey gap`() {
        // Casey 2020-10-04 00:01→03:01 跳过 3 小时：FREQ=HOURLY;INTERVAL=2 的周期 03:00 仍在跳时里，
        // 但规则仍包含该周期的 03:10。
        val casey = ZoneId.of("Antarctica/Casey")
        val start = LocalDateTime.of(2020, 10, 3, 23, 10)
        val master = event(dtStart = zoned(start, casey), dtEnd = zoned(start.plusHours(1), casey), rrule = "FREQ=HOURLY;INTERVAL=2;COUNT=2")
        val second = LocalDateTime.of(2020, 10, 4, 3, 10).atZone(casey).toInstant()
        val occ = expandTimed(master, emptyList(), start.atZone(casey).toInstant(), second.plusSeconds(1), casey)
        assertEquals(listOf(start.atZone(casey).toInstant(), second), occ.map { it.start })
        assertEquals(CountResult.Exact(2), count(master, casey))
    }

    @Test
    fun `window ending after a backward transition keeps the yearly week one instance`() {
        // 墨西哥 Monterrey 1921 年末从 LMT(-6:41:16) 回拨到 -7:00：周期 1922 的 BYWEEKNO=1 候选落在 1921-12-29，
        // 窗口终点余量必须先按墙上时间相减再换算，否则下界偏晚 ~18 分钟，一秒宽的窗口会漏掉该实例
        val mty = ZoneId.of("America/Monterrey")
        val start = LocalDateTime.of(1920, 12, 30, 0, 0)
        val master = event(
            dtStart = zoned(start, mty),
            dtEnd = zoned(start.plusDays(1), mty),
            rrule = "FREQ=YEARLY;BYWEEKNO=1;BYDAY=TH;WKST=TH",
        )
        val hit = Instant.parse("1921-12-29T06:41:16Z")
        val occ = expandTimed(master, emptyList(), hit, hit.plusSeconds(1), mty)
        assertEquals(listOf(hit), occ.map { it.start })
    }

    @Test
    fun `count instances stops at until when every candidate falls into a gap`() {
        // 哈瓦那每年 3 月第二个周日 00:00 拨快一小时：00:30 的规则候选每年都被剔除，
        // 循环里没有候选可触发 UNTIL 判断，必须由周期起点越过 UNTIL 停止（否则返回 null）
        val havana = ZoneId.of("America/Havana")
        val start = LocalDateTime.of(2012, 3, 11, 0, 30)
        val master = event(dtStart = zoned(start, havana), dtEnd = zoned(start.plusHours(1), havana), rrule = "FREQ=YEARLY;BYMONTH=3;BYDAY=2SU;UNTIL=20130310T045959Z")
        assertEquals(CountResult.Exact(1), count(master, havana))
    }

    @Test
    fun `until inside a gap does not stop before the next existing period`() {
        // 2026-03-08 纽约 02:00–03:00 不存在：02:25 的周期起点被 atZone 前移到 07:25Z，
        // 若直接比较会误判已越过 UNTIL(07:05Z)，把 03:05（=07:05Z，含边界）的有效实例丢掉
        val ny = ZoneId.of("America/New_York")
        val start = LocalDateTime.of(2026, 3, 8, 1, 45)
        val master = event(dtStart = zoned(start, ny), dtEnd = zoned(start.plusMinutes(40), ny), rrule = "FREQ=MINUTELY;INTERVAL=40;UNTIL=20260308T070500Z")
        val expected = listOf(start, LocalDateTime.of(2026, 3, 8, 3, 5)).map { it.atZone(ny).toInstant() }
        val occ = expandTimed(master, emptyList(), expected.first().minusSeconds(60), expected.last().plusSeconds(60), ny)
        assertEquals(expected, occ.map { it.start })
        assertEquals(CountResult.Exact(2), count(master, ny))
    }

    @Test
    fun `until at the end of a skipped day keeps the instance at the gap end`() {
        // Apia 跳过 2011-12-30 整天：00:05 的周期起点被前移到 10:05Z，
        // 但跳时结束处的 2011-12-31 00:00（=10:00Z，含边界）仍是有效周期，不能被 UNTIL 提前终止
        val apia = ZoneId.of("Pacific/Apia")
        val start = LocalDateTime.of(2011, 12, 29, 23, 58)
        val master = event(dtStart = zoned(start, apia), dtEnd = zoned(start.plusMinutes(7), apia), rrule = "FREQ=MINUTELY;INTERVAL=7;UNTIL=20111230T100000Z")
        val expected = listOf(start, LocalDateTime.of(2011, 12, 31, 0, 0)).map { it.atZone(apia).toInstant() }
        val occ = expandTimed(master, emptyList(), expected.first().minusSeconds(60), expected.last().plusSeconds(60), apia)
        assertEquals(expected, occ.map { it.start })
        assertEquals(CountResult.Exact(2), count(master, apia))
    }

    @Test
    fun `until at the end of a half hour dst gap keeps the instance at the gap end`() {
        // Lord Howe 2026-10-04 02:00→02:30 只跳 30 分钟：02:06:30 的周期起点被前移为 02:36:30，
        // 但 02:34:30（=15:34:30Z，恰等于 UNTIL）是有效周期，不能被提前终止
        val lh = ZoneId.of("Australia/Lord_Howe")
        val start = LocalDateTime.of(2026, 10, 4, 1, 59, 30)
        val master = event(dtStart = zoned(start, lh), dtEnd = zoned(start.plusMinutes(7), lh), rrule = "FREQ=MINUTELY;INTERVAL=7;UNTIL=20261003T153430Z")
        val expected = listOf(start, LocalDateTime.of(2026, 10, 4, 2, 34, 30)).map { it.atZone(lh).toInstant() }
        val occ = expandTimed(master, emptyList(), expected.first().minusSeconds(60), expected.last().plusSeconds(60), lh)
        assertEquals(expected, occ.map { it.start })
        assertEquals(CountResult.Exact(2), count(master, lh))
    }

    @Test
    fun `skipped day keeps the exact count and the hundred thousandth slot`() {
        // 从 23:59:59 起每秒一次、共 100,000 个实例，整日跳时不占 COUNT 名额。
        val apia = ZoneId.of("Pacific/Apia")
        val start = LocalDateTime.of(2011, 12, 29, 23, 59, 59)
        val master = event(dtStart = zoned(start, apia), dtEnd = zoned(start.plusSeconds(1), apia), rrule = "FREQ=SECONDLY;COUNT=100000")
        assertEquals(CountResult.Exact(100000), count(master, apia))
        // 第 100,000 个实例：跳时后从 2011-12-31 00:00:00 起再走 99,998 秒
        val last = Instant.parse("2011-12-31T13:46:38Z")
        assertEquals(listOf(last), expandTimed(master, emptyList(), last, last.plusSeconds(1), apia).map { it.start })
    }

    @Test
    fun `minutely grid lands on the first valid minute after a historical gap`() {
        // 蒙罗维亚 1972-01-07 00:00→00:44:30 跳时：MINUTELY 的整单位截断落到仍不存在的 00:44，
        // 00:45 才是下一条有效规则候选。
        val monrovia = ZoneId.of("Africa/Monrovia")
        val start = LocalDateTime.of(1972, 1, 6, 23, 59)
        val master = event(dtStart = zoned(start, monrovia), dtEnd = zoned(start.plusSeconds(1), monrovia), rrule = "FREQ=MINUTELY;COUNT=2")
        val second = LocalDateTime.of(1972, 1, 7, 0, 45).atZone(monrovia).toInstant()
        val occ = expandTimed(master, emptyList(), start.atZone(monrovia).toInstant(), second.plusSeconds(1), monrovia)
        assertEquals(listOf(start.atZone(monrovia).toInstant(), second), occ.map { it.start })
        assertEquals(CountResult.Exact(2), count(master, monrovia))
    }

    @Test
    fun `separate DST gaps preserve the hourly rank and share the count budget`() {
        val cases = listOf(
            "FREQ=HOURLY;INTERVAL=4368;COUNT=4" to listOf(
                "2009-03-15T06:30:00Z", "2009-09-13T06:30:00Z", "2010-09-12T06:30:00Z", "2011-09-11T06:30:00Z",
            ),
            "FREQ=HOURLY;INTERVAL=8736;COUNT=2" to listOf("2009-03-15T06:30:00Z", "2016-03-06T07:30:00Z"),
        )
        for ((rule, expected) in cases) {
            val master = event(
                dtStart = IcsDateTime("20090315T023000", tzid = NY.id),
                dtEnd = IcsDateTime("20090315T033000", tzid = NY.id),
                rrule = rule,
            )
            val series = series(master, NY)
            val starts = expected.map(Instant::parse)
            val occ = expandTimed(master, emptyList(), starts.first(), starts.last().plusSeconds(1), NY)
            assertEquals(starts.map(::instantSlot), occ.map { it.slot })
            assertEquals(CountResult.Exact(starts.size.toLong()), expander.count(series, 10, budget))
            assertEquals(CountResult.Unknown(StopReason.STEPS),
                expander.count(series, 10, ExpansionBudget(rule.length + 10L, 5_000)))
        }
    }

    @Test
    fun `until inclusive boundary yields an exact count of one hundred thousand`() {
        // 2026-01-01T00:00:00Z 起每秒一次、UNTIL 2026-01-02T03:46:39Z 恰有 100,000 个实例：
        // 最后一个实例恰好等于 UNTIL。
        val start = LocalDateTime.of(2026, 1, 1, 0, 0)
        val master = utcEvent(start, rrule = "FREQ=SECONDLY;UNTIL=20260102T034639Z")
        assertEquals(CountResult.Exact(100000), count(master, UTC))
    }

    @Test
    fun `until proves termination when later periods have no candidates`() {
        // 每年 2 月 30 日都没有候选，只有 2026-01-01 的显式 DTSTART。
        val start = LocalDateTime.of(2026, 1, 1, 0, 0)
        val master = utcEvent(start, rrule = "FREQ=YEARLY;BYMONTH=2;BYMONTHDAY=30;UNTIL=20280101T000000Z")
        assertEquals(CountResult.Exact(1), count(master, UTC))
    }

    @Test
    fun `huge interval beyond the local date range is truncated instead of throwing`() {
        // 下一次 YEARLY 槽超出 ICS 年域，在完成 COUNT 证明前明确报告 INVALID_DATA。
        val master = utcEvent(LocalDateTime.of(2000, 1, 1, 0, 0), rrule = "FREQ=YEARLY;INTERVAL=10000;COUNT=100001")
        assertEquals(CountResult.Unknown(StopReason.INVALID_DATA), count(master, UTC))
    }

    @Test
    fun `dst gap candidate does not take a bysetpos slot`() {
        // 每月 8、9 日取第 1 个：3 月 8 日 02:30 不存在，应选该期的下一个有效实例 3 月 9 日，而不是整期缺失
        val master = zonedEvent(dt(2, 8, 2, 30), NY, rrule = "FREQ=MONTHLY;BYMONTHDAY=8,9;BYSETPOS=1;COUNT=3")
        val occ = expand(master, day(2, 1), 120, NY)
        assertEquals(listOf("2026-02-08T02:30", "2026-03-09T02:30", "2026-04-08T02:30"), occ.map { it.start.atZone(NY).toLocalDateTime().toString() })
        assertEquals(CountResult.Exact(3), count(master, NY))
    }

    @Test
    fun `unknown tzid falls back to utc instead of the device zone`() {
        // 无法识别的 TZID 不能静默按设备时区解释（台北设备曾把纽约 09:00 解释成 01:00Z）；按 UTC 确定性兜底。
        val master = event(dtStart = IcsDateTime("20260307T090000", tzid = "Fake/Zone"), dtEnd = IcsDateTime("20260307T100000", tzid = "Fake/Zone"), rrule = "FREQ=DAILY")
        val occ = expandTimed(master, emptyList(), dayWindow(day(3, 7), 2, NY).first, dayWindow(day(3, 7), 2, NY).second, NY)
        assertEquals("2026-03-08T09:00:00Z", occ[1].start.toString())
    }

    // ------------------------------------------------------------------ RDATE / EXDATE / 例外

    @Test
    fun `rdate adds instances and duplicates are merged`() {
        val master = utcEvent(
            dt(3, 1, 9), rrule = "FREQ=DAILY;COUNT=3",
            rdates = listOf(utc(dt(3, 10, 9)), utc(dt(3, 2, 9)), IcsDateTime("20260320T090000Z/20260320T100000Z", isUtc = true)),
        )
        val occ = expand(master, day(3, 1), 31)
        assertEquals(listOf("03-01", "03-02", "03-03", "03-10", "03-20"), occ.md())
        assertTrue(occ.all { it.slot == instantSlot(it.start) })
        assertTrue(occ.all { Duration.between(it.start, it.end) == Duration.ofHours(1) })
    }

    @Test
    fun `rdate only event uses recurring identity and exact count`() {
        val master = utcEvent(dt(3, 1, 9), rdates = listOf(utc(dt(3, 5, 9)), utc(dt(3, 9, 9))))
        assertEquals(listOf("03-01", "03-05", "03-09"), expand(master, day(3, 1), 31).md())
        assertTrue(expand(master, day(3, 1), 31).all { it.id is OccurrenceId.Recurring })
        assertEquals(CountResult.Exact(3), count(master, UTC))
    }

    @Test
    fun `rdate type mismatch is tolerated`() {
        // 定时事件 + DATE 形态 RDATE → 取 DTSTART 时刻；全天事件 + DATE-TIME RDATE → 取事件时区日期
        val timed = utcEvent(dt(3, 1, 9), rdates = listOf(date(day(3, 5))))
        assertEquals(listOf("03-01", "03-05"), expand(timed, day(3, 1), 7).md())
        val allday = allDay(day(3, 1), rdates = listOf(utc(dt(3, 5, 23))))
        assertEquals(listOf(day(3, 1), day(3, 5)), expand(allday, day(3, 1), 7).dates())
    }

    @Test
    fun `exdate date on all-day removes those dates`() {
        val master = allDay(day(3, 1), "FREQ=DAILY;COUNT=5", exdates = listOf(date(day(3, 3)), date(day(3, 5))))
        assertEquals(listOf(day(3, 1), day(3, 2), day(3, 4)), expand(master, day(3, 1), 10).dates())
    }

    @Test
    fun `exdate can remove dtstart`() {
        val master = allDay(day(3, 1), "FREQ=DAILY;COUNT=2", exdates = listOf(date(day(3, 1))))
        assertEquals(listOf(day(3, 2)), expand(master, day(3, 1), 10).dates())
    }

    @Test
    fun `exdate date-time on timed compares instants`() {
        val master = zonedEvent(
            dt(3, 1, 9), NY, rrule = "FREQ=DAILY;COUNT=6",
            exdates = listOf(zoned(dt(3, 2, 9), NY), utc(dt(3, 3, 14)), IcsDateTime("20260305T140000Z", isUtc = true)),
        )
        // 3/2 09:00 EST=14:00Z 被移除；3/3 14:00Z = 09:00 EST 被移除；3/5 14:00Z = 09:00 EST 被移除
        assertEquals(listOf("03-01", "03-04", "03-06"), expand(master, day(3, 1), 10, NY).md())
    }

    @Test
    fun `floating exdate compares wall time in master zone`() {
        // 事件时区纽约、系统时区 UTC：浮动 EXDATE 09:00 ≠ 09:00Z，但墙上时间相同
        val master = zonedEvent(dt(3, 1, 9), NY, rrule = "FREQ=DAILY;COUNT=3", exdates = listOf(floating(dt(3, 2, 9))))
        assertEquals(listOf("03-01", "03-03"), expand(master, day(3, 1), 10, NY, systemZone = UTC).md())
        // 浮动引用按主时区解释。设备 UTC 的 14:00 不匹配纽约主槽的墙钟 09:00。
        val keep = zonedEvent(dt(3, 1, 9), NY, rrule = "FREQ=DAILY;COUNT=3", exdates = listOf(floating(dt(3, 2, 10))))
        assertEquals(listOf("03-01", "03-02", "03-03"), expand(keep, day(3, 1), 10, NY, systemZone = UTC).md())
        val sameDeviceInstant = zonedEvent(dt(3, 1, 9), NY, rrule = "FREQ=DAILY;COUNT=3", exdates = listOf(floating(dt(3, 2, 14))))
        assertEquals(listOf("03-01", "03-02", "03-03"), expand(sameDeviceInstant, day(3, 1), 10, NY, systemZone = UTC).md())
    }

    @Test
    fun `exdate date on timed event removes that whole date`() {
        val master = zonedEvent(dt(3, 1, 9), NY, rrule = "FREQ=DAILY;COUNT=5", exdates = listOf(date(day(3, 3))))
        assertEquals(listOf("03-01", "03-02", "03-04", "03-05"), expand(master, day(3, 1), 10, NY).md())
    }

    @Test
    fun `detached exception replaces instance and contributes its own`() {
        val master = utcEvent(dt(3, 1, 9), rrule = "FREQ=DAILY;COUNT=5")
        val ex = event(dtStart = utc(dt(3, 3, 15)), dtEnd = utc(dt(3, 3, 16)), recurrenceId = utc(dt(3, 3, 9)), summary = "改期")
        val occ = expandIn(master, listOf(ex), day(3, 1), 10)
        assertEquals(listOf("03-01", "03-02", "03-03", "03-04", "03-05"), occ.md())
        val moved = occ[2]
        assertEquals(at(day(3, 3), "15:00"), moved.start)
        assertEquals(at(day(3, 3), "16:00"), moved.end)
        assertEquals(instantSlot(at(day(3, 3), "09:00")), moved.slot)
        assertEquals("改期", moved.effective.summary)
    }


    @Test
    fun `an override makes the group recurring and preserves both slots`() {
        val master = utcEvent(dt(3, 1, 9))
        val ex = event(dtStart = utc(dt(3, 3, 15)), dtEnd = utc(dt(3, 3, 16)), recurrenceId = utc(dt(3, 3, 9)))
        val occ = expandIn(master, listOf(ex), day(3, 1), 10)
        assertEquals(listOf("03-01", "03-03"), occ.md())
        assertEquals(at(day(3, 3), "15:00"), occ[1].start)
        assertEquals(listOf(instantSlot(at(day(3, 1), "09:00")), instantSlot(at(day(3, 3), "09:00"))),
            occ.map { it.slot })
    }

    @Test
    fun `exception on all-day master matched by date`() {
        val master = allDay(day(3, 1), "FREQ=DAILY;COUNT=3")
        val ex = event(dtStart = date(day(3, 10)), dtEnd = date(day(3, 11)), recurrenceId = date(day(3, 2)), summary = "挪动")
        val occ = expandIn(master, listOf(ex), day(3, 1), 20)
        assertEquals(listOf(day(3, 1), day(3, 10), day(3, 3)), occ.dates())
        assertEquals(RecurrenceSlot.CivilDate(day(3, 2)), occ[1].slot)
        assertEquals(DateRange(day(3, 10), day(3, 11)), occ[1].span)
    }

    @Test
    fun `swapped exceptions keep both replacements`() {
        val master = utcEvent(dt(3, 1, 9), rrule = "FREQ=DAILY;COUNT=2")
        val ex1 = event(dtStart = utc(dt(3, 2, 10)), dtEnd = utc(dt(3, 2, 11)), recurrenceId = utc(dt(3, 1, 9)))
        val ex2 = event(dtStart = utc(dt(3, 1, 10)), dtEnd = utc(dt(3, 1, 11)), recurrenceId = utc(dt(3, 2, 9)))
        val occ = expandIn(master, listOf(ex1, ex2), day(3, 1), 5)
        // 两条例外互换起点时，后处理的例外不能把前一条刚追加的实例删掉。
        assertEquals(2, occ.size)
        assertEquals(listOf("10:00", "10:00"), occ.map { it.start.atZone(UTC).toLocalTime().toString() })
        assertEquals(setOf(at(day(3, 1), "09:00"), at(day(3, 2), "09:00")).map(::instantSlot).toSet(), occ.map { it.slot }.toSet())
    }

    @Test
    fun `exdate of the original removes a timed exception changed to all day`() {
        val master = utcEvent(dt(3, 1, 9), rrule = "FREQ=DAILY;COUNT=2")
        val ex = event(dtStart = date(day(3, 2)), dtEnd = date(day(3, 3)), recurrenceId = utc(dt(3, 2, 9)))
        val withExdate = master.copy(exdates = listOf(utc(dt(3, 2, 9))))
        val occ = expandIn(withExdate, listOf(ex), day(3, 1), 5)
        // EXDATE 指向被替换的原始时刻；改型为全天的例外也必须被移除。
        assertEquals(listOf("2026-03-01T09:00:00Z"), occ.map { it.start.toString() })
    }

    @Test
    fun `exdate at the original start removes a moved exception`() {
        val master = utcEvent(dt(3, 1, 9), rrule = "FREQ=DAILY;COUNT=3")
        val ex = event(dtStart = utc(dt(3, 2, 11)), dtEnd = utc(dt(3, 2, 12)), recurrenceId = utc(dt(3, 2, 9)))
        val moved = master.copy(exdates = listOf(utc(dt(3, 2, 9))))
        val occ = expandIn(moved, listOf(ex), day(3, 1), 5)
        assertEquals(listOf("03-01", "03-03"), occ.md())
    }

    @Test
    fun `exdate at a moved exception's new start does not swallow it`() {
        val master = utcEvent(dt(3, 1, 9), rrule = "FREQ=DAILY;COUNT=3")
        val ex = event(dtStart = utc(dt(3, 2, 11)), dtEnd = utc(dt(3, 2, 12)), recurrenceId = utc(dt(3, 2, 9)))
        val moved = master.copy(exdates = listOf(utc(dt(3, 2, 11))))
        val occ = expandIn(moved, listOf(ex), day(3, 1), 5)
        assertEquals(listOf("03-01", "03-02", "03-03"), occ.md())
        assertEquals(at(day(3, 2), "11:00"), occ[1].start)
    }

    @Test
    fun `rdate on the second pass of a backward transition survives exdate of the first`() {
        val master = event(
            dtStart = zoned(dt(11, 1, 1, 30), NY),
            dtEnd = zoned(dt(11, 1, 2, 30), NY),
            rdates = listOf(utc(dt(11, 1, 6, 30))),
            exdates = listOf(utc(dt(11, 1, 5, 30))),
        )
        val occ = expandIn(master, emptyList(), day(11, 1), 2, NY)
        assertEquals(listOf("2026-11-01T06:30:00Z"), occ.map { it.start.toString() })
    }

    @Test
    fun `highest sequence wins among exceptions for the same instance`() {
        val master = utcEvent(dt(3, 1, 9), rrule = "FREQ=DAILY;COUNT=3")
        val ex1 = event(dtStart = utc(dt(3, 2, 12)), dtEnd = utc(dt(3, 2, 13)), recurrenceId = utc(dt(3, 2, 9)), sequence = 1, summary = "v1")
        val ex2 = event(dtStart = utc(dt(3, 2, 18)), dtEnd = utc(dt(3, 2, 19)), recurrenceId = utc(dt(3, 2, 9)), sequence = 2, summary = "v2")
        val occ = expandIn(master, listOf(ex1, ex2), day(3, 1), 5)
        assertEquals(listOf("09:00", "18:00", "09:00"), occ.map { it.start.atZone(UTC).toLocalTime().toString() })
    }

    @Test
    fun `exception outside window removes master instance without appearing`() {
        val master = utcEvent(dt(3, 1, 9), rrule = "FREQ=DAILY;COUNT=5")
        val ex = event(dtStart = utc(dt(4, 1, 9)), dtEnd = utc(dt(4, 1, 10)), recurrenceId = utc(dt(3, 3, 9)))
        val occ = expandIn(master, listOf(ex), day(3, 1), 10)
        assertEquals(listOf("03-01", "03-02", "03-04", "03-05"), occ.md())
    }

    @Test
    fun `exception with tzid recurrence-id on zoned master`() {
        val master = zonedEvent(dt(3, 1, 9), NY, rrule = "FREQ=DAILY;COUNT=4")
        val ex = zonedEvent(dt(3, 2, 12), NY, recurrenceId = zoned(dt(3, 2, 9), NY), summary = "改")
        val occ = expandIn(master, listOf(ex), day(3, 1), 10, NY)
        assertEquals(listOf("2026-03-01T14:00:00Z", "2026-03-02T17:00:00Z", "2026-03-03T14:00:00Z", "2026-03-04T14:00:00Z"), occ.map { it.start.toString() })
        assertEquals(instantSlot(Instant.parse("2026-03-02T14:00:00Z")), occ[1].slot)
    }

    // ------------------------------------------------------------------ single / countInstances


    @Test
    fun `single lookup distinguishes date and instant spans`() {
        val timed = single(utcEvent(dt(3, 1, 9)), UTC)
        assertEquals(InstantRange(at(day(3, 1), "09:00"), at(day(3, 1), "10:00")), timed.span)
        assertTrue(timed.id is OccurrenceId.Single)
        val allDay = single(allDay(day(3, 1)), SH)
        assertEquals(DateRange(day(3, 1), day(3, 2)), allDay.span)
        assertTrue(allDay.id is OccurrenceId.Single)
        val recurring = series(utcEvent(dt(3, 1, 9), rrule = "FREQ=DAILY"), UTC)
        assertEquals(ResolveResult.Absent, expander.resolve(recurring, OccurrenceId.Single(recurring.key), budget))
    }

    @Test
    fun `count distinguishes bounded unbounded and single`() {
        assertEquals(CountResult.Exact(10), count(utcEvent(dt(3, 1, 9), rrule = "FREQ=DAILY;COUNT=10"), UTC))
        assertEquals(CountResult.Exact(1), count(utcEvent(dt(3, 1, 9), rrule = "FREQ=DAILY;COUNT=1"), UTC))
        assertEquals(CountResult.Exact(5), count(utcEvent(dt(3, 1, 9), rrule = "FREQ=DAILY;UNTIL=20260305"), UTC))
        assertEquals(CountResult.Unbounded, count(utcEvent(dt(3, 1, 9), rrule = "FREQ=DAILY"), UTC))
        assertEquals(CountResult.Exact(1), count(utcEvent(dt(3, 1, 9)), UTC))
    }

    @Test
    fun `count applies exdates and distinguishes exact from cap`() {
        val master = utcEvent(dt(3, 1, 9), rrule = "FREQ=DAILY;COUNT=10", exdates = listOf(utc(dt(3, 2, 9)), utc(dt(3, 4, 9))))
        assertEquals(CountResult.Exact(8), count(master, UTC))
        assertEquals(CountResult.AtLeast(7), count(master, UTC, cap = 7))
        assertEquals(CountResult.Exact(8), count(master, UTC, cap = 8))
    }

    @Test
    fun `countInstances counts dtstart when not matching`() {
        val master = utcEvent(dt(3, 3, 9), rrule = "FREQ=WEEKLY;BYDAY=WE;COUNT=3")
        assertEquals(CountResult.Exact(3), count(master, UTC))
        assertEquals(listOf("03-03", "03-04", "03-11"), expand(master, day(3, 1), 31).md())
    }

    // ------------------------------------------------------------------ 上限与健壮性

    @Test
    fun `secondly without count terminates within tiny window`() {
        val master = event(dtStart = utc(dt(3, 1, 9)), rrule = "FREQ=SECONDLY")
        val s = at(day(3, 1), "09:00:00")
        val occ = expandTimed(master, emptyList(), s, s.plusSeconds(5), UTC)
        assertEquals(5, occ.size)
        assertEquals((0..4).map { s.plusSeconds(it.toLong()) }, occ.map { it.start })
        assertTrue(occ.all { Duration.between(it.start, it.end) == Duration.ofSeconds(1) })
        // 带 COUNT 的 SECONDLY
        val counted = utcEvent(dt(3, 1, 9), rrule = "FREQ=SECONDLY;COUNT=3")
        assertEquals(3, expandTimed(counted, emptyList(), s, s.plusSeconds(3600), UTC).size)
        assertEquals(CountResult.Exact(3), count(counted, UTC))
    }

    @Test
    fun `until between the next period and its candidate is not reported as truncation`() {
        val master = utcEvent(
            dt(1, 1, 1, 10, year = 2026),
            rrule = "FREQ=HOURLY;UNTIL=20260101T020500Z",
        )
        assertEquals(CountResult.Exact(1), count(master, UTC))
    }


    @Test
    fun `unsupported rules are partial across expansion and count`() {
        val start = dt(3, 1, 9)
        val cases = listOf(
            utcEvent(start, rrule = "FREQ=MINUTELY;BYSECOND=30") to StopReason.UNSUPPORTED,
            utcEvent(start, rrule = "FREQ=HOURLY;INTERVAL=6;BYHOUR=9") to StopReason.UNSUPPORTED,
            allDay(day(3, 1), "FREQ=HOURLY") to StopReason.UNSUPPORTED,
            utcEvent(start, rrule = "FREQ=MONTHLY;BYMONTHDAY=32") to StopReason.INVALID_DATA,
        )
        val window = QueryWindow.forDates(DateRange(day(3, 1), day(3, 6)), UTC)
        for ((master, reason) in cases) {
            assertEquals(SeriesAssembly.Unavailable(reason), assembly(master, UTC))
            val invalid = series(master.copy(rrule = null), UTC)
            val source = invalid.master!!.let { it.copy(parsed = master) }
            val unchecked = invalid.copy(master = source, recurring = true)
            assertEquals(ExpansionResult<ResolvedOccurrence>(emptyList(), Completeness.Partial(setOf(reason))),
                expander.expand(unchecked, window, budget))
            assertEquals(CountResult.Unknown(reason), expander.count(unchecked, 10, budget))
        }
        val hourly = utcEvent(start, rrule = "FREQ=HOURLY;INTERVAL=6")
        assertEquals(listOf("2026-03-05 03:00", "2026-03-05 09:00", "2026-03-05 15:00", "2026-03-05 21:00"),
            expand(hourly, day(3, 5), 1).times(UTC))
    }

    @Test
    fun `recurring detail resolves the original slot without a window scan`() {
        val target = Instant.parse("2026-01-04T10:00:00Z")
        for (rule in listOf("FREQ=SECONDLY", "FREQ=SECONDLY;COUNT=300000")) {
            val master = event(dtStart = utc(dt(1, 1, 0)), duration = "P2D", rrule = rule)
            val series = series(master, UTC)
            val id = OccurrenceId.Recurring(series.key, instantSlot(target))
            val found = expander.resolve(series, id, ExpansionBudget(1_000, 5_000)) as ResolveResult.Found
            assertEquals(id, found.occurrence.id)
            assertEquals(InstantRange(target, target.plus(Duration.ofDays(2))), found.occurrence.span)
        }
    }

    // ------------------------------------------------------------------ 时长与默认值

    @Test
    fun `duration property is parsed`() {
        fun occ(dur: String) = single(event(dtStart = utc(dt(3, 1, 9)), duration = dur), UTC)
        assertEquals(at(dt(3, 1, 10, 30)), occ("PT1H30M").end)
        assertEquals(at(dt(3, 2, 9)), occ("P1D").end)
        assertEquals(at(dt(3, 8, 9)), occ("P1W").end)
        assertEquals(at(dt(3, 1, 9, 0, 30)), occ("PT30S").end)
        assertEquals(at(dt(3, 2, 10, 1)), occ("P1DT1H1M").end)
        assertEquals(at(dt(3, 1, 9, 0, 1)), occ("-PT1H").end)
        assertEquals(at(dt(3, 1, 9, 0, 1)), occ("P1M").end)
        assertEquals(at(dt(3, 1, 9, 0, 1)), occ("garbage").end)
    }

    @Test
    fun `all-day duration rounds up to whole days`() {
        assertEquals(day(3, 4), single(event(dtStart = date(day(3, 1)), duration = "P3D"), UTC).allDayEndExcl)
        assertEquals(day(3, 2), single(event(dtStart = date(day(3, 1)), duration = "PT1H"), UTC).allDayEndExcl)
        assertEquals(day(3, 8), single(event(dtStart = date(day(3, 1)), duration = "P1W"), UTC).allDayEndExcl)
    }

    @Test
    fun `missing end falls back to one second for timed and one day for all-day`() {
        val timed = single(event(dtStart = utc(dt(3, 1, 9))), UTC)
        assertEquals(Duration.ofSeconds(1), Duration.between(timed.start, timed.end))
        val allday = single(event(dtStart = date(day(3, 1))), UTC)
        assertEquals(day(3, 2), allday.allDayEndExcl)
    }

    @Test
    fun `mismatched dtstart and dtend types fall back`() {
        val allDayWithTimeEnd = event(dtStart = date(day(3, 1)), dtEnd = utc(dt(3, 5, 9)))
        assertEquals(day(3, 2), single(allDayWithTimeEnd, UTC).allDayEndExcl)
        val timedWithDateEnd = single(event(dtStart = utc(dt(3, 1, 9)), dtEnd = date(day(3, 5))), UTC)
        assertEquals(Duration.ofSeconds(1), Duration.between(timedWithDateEnd.start, timedWithDateEnd.end))
    }

    @Test
    fun `dtend before dtstart falls back to default duration`() {
        val occ = single(utcEvent(dt(3, 1, 9), hours = -1), UTC)
        assertEquals(Duration.ofSeconds(1), Duration.between(occ.start, occ.end))
    }

    @Test
    fun `all-day multi-day exception keeps its own span`() {
        val master = allDay(day(3, 1), "FREQ=WEEKLY;COUNT=2")
        val ex = event(dtStart = date(day(3, 2)), dtEnd = date(day(3, 5)), recurrenceId = date(day(3, 1)))
        val occ = expandIn(master, listOf(ex), day(3, 1), 14)
        assertEquals(listOf(day(3, 2), day(3, 8)), occ.dates())
        assertEquals(day(3, 5), occ[0].allDayEndExcl)
        assertEquals(day(3, 8), occ[1].allDayStart)
        assertEquals(day(3, 9), occ[1].allDayEndExcl)
    }

    @Test
    fun `moved exception and rdate sharing final start keep distinct series identities`() {
        val master = event(
            dtStart = utc(dt(3, 1, 10)),
            rrule = "FREQ=DAILY;COUNT=1",
            rdates = listOf(utc(dt(3, 1, 11))),
        )
        val moved = event(
            dtStart = utc(dt(3, 1, 11)),
            recurrenceId = utc(dt(3, 1, 10)),
        )
        val occ = expandIn(master, listOf(moved), day(3, 1), 1)
        assertEquals(listOf(at(day(3, 1), "11:00"), at(day(3, 1), "11:00")), occ.map { it.start })
        assertEquals(setOf(at(day(3, 1), "10:00"), at(day(3, 1), "11:00")).map(::instantSlot).toSet(), occ.map { it.slot }.toSet())
    }

    @Test
    fun `existing exdate does not swallow an exception moved into that instant`() {
        val master = event(
            dtStart = utc(dt(3, 1, 10)),
            rrule = "FREQ=DAILY;COUNT=3",
            exdates = listOf(utc(dt(3, 1, 10))),
        )
        val moved = event(
            dtStart = utc(dt(3, 1, 10)),
            recurrenceId = utc(dt(3, 2, 10)),
        )
        val occ = expandIn(master, listOf(moved), day(3, 1), 4)
        assertEquals(listOf(at(day(3, 1), "10:00"), at(day(3, 3), "10:00")), occ.map { it.start })
        assertEquals(setOf(at(day(3, 2), "10:00"), at(day(3, 3), "10:00")).map(::instantSlot).toSet(), occ.map { it.slot }.toSet())
    }


    @Test
    fun `monthly count does not fast forward across missing day 31`() {
        val master = utcEvent(dt(1, 31, 10), rrule = "FREQ=MONTHLY;COUNT=3")
        val target = Instant.parse("2026-05-31T10:00:00Z")
        val occ = expandTimed(master, emptyList(), target, target.plusSeconds(1), UTC)
        assertEquals(listOf(target), occ.map { it.start })
    }

    @Test
    fun `dtstart in a dst gap keeps its wall time for later occurrences`() {
        val master = event(
            dtStart = IcsDateTime("20260308T023000", tzid = "America/New_York"),
            dtEnd = IcsDateTime("20260308T033000", tzid = "America/New_York"),
            rrule = "FREQ=DAILY;COUNT=2",
        )
        val occ = expandIn(master, emptyList(), day(3, 8), 2, NY)
        assertEquals(
            listOf(Instant.parse("2026-03-08T07:30:00Z"), Instant.parse("2026-03-09T06:30:00Z")),
            occ.map { it.start },
        )
    }

    @Test
    fun `floating and UTC recurrence ids keep separate slots on a floating master`() {
        val master = event(
            dtStart = floating(dt(11, 1, 1, 30)),
            dtEnd = floating(dt(11, 1, 2, 30)),
            rrule = "FREQ=DAILY;COUNT=1",
            rdates = listOf(utc(dt(11, 1, 6, 30))),
        )
        val old = event(
            dtStart = utc(dt(11, 1, 9)),
            dtEnd = utc(dt(11, 1, 10)),
            recurrenceId = floating(dt(11, 1, 1, 30)),
            sequence = 1,
        )
        val new = event(
            dtStart = utc(dt(11, 1, 9)),
            dtEnd = utc(dt(11, 1, 10)),
            recurrenceId = utc(dt(11, 1, 5, 30)),
            sequence = 2,
        )
        val occ = expandIn(master, listOf(old, new), day(11, 1), 1, NY)
        assertEquals(
            listOf("2026-11-01T09:00:00Z", "2026-11-01T06:30:00Z", "2026-11-01T09:00:00Z").map(Instant::parse),
            occ.map { it.start },
        )
    }

    @Test
    fun `floating exdate on a backward transition removes only the first instant`() {
        val master = event(
            dtStart = floating(dt(11, 1, 1, 30)),
            dtEnd = floating(dt(11, 1, 2, 30)),
            rrule = "FREQ=DAILY;COUNT=1",
            rdates = listOf(utc(dt(11, 1, 6, 30))),
            exdates = listOf(floating(dt(11, 1, 1, 30))),
        )
        val occ = expandIn(master, emptyList(), day(11, 1), 1, NY)
        assertEquals(listOf(Instant.parse("2026-11-01T06:30:00Z")), occ.map { it.start })
    }

    @Test
    fun `date exdate also excludes a timed instance moved to an all day exception`() {
        val master = utcEvent(
            dt(3, 1, 9),
            rrule = "FREQ=DAILY;COUNT=3",
            exdates = listOf(date(day(3, 2))),
        )
        val moved = event(
            dtStart = date(day(3, 4)),
            dtEnd = date(day(3, 5)),
            recurrenceId = utc(dt(3, 2, 9)),
        )
        val occ = expandIn(master, listOf(moved), day(3, 1), 5)
        assertEquals(listOf(Instant.parse("2026-03-01T09:00:00Z"), Instant.parse("2026-03-03T09:00:00Z")), occ.map { it.start })
    }

    @Test
    fun `huge yearly interval with until still counts the first instance`() {
        val master = utcEvent(dt(1, 1, 9), rrule = "FREQ=YEARLY;INTERVAL=2147483647;UNTIL=20270101T090000Z")
        val occ = expandIn(master, emptyList(), day(1, 1), 366)
        assertEquals(1, occ.size)
        assertEquals(CountResult.Exact(1), count(master, UTC))
    }

    @Test
    fun `ordinary midnight gap does not pull a previous all day event into the next day`() {
        val zone = ZoneId.of("America/Sao_Paulo")
        val master = allDay(day(11, 3, 2018), endExclusive = day(11, 4, 2018))
        val occ = expand(master, day(11, 4, 2018), 1, zone)
        assertTrue(occ.isEmpty())
    }

    @Test
    fun `yearly negative weekday uses the last occurrence in a leap year`() {
        val master = utcEvent(dt(12, 26, 9, year = 2023), rrule = "FREQ=YEARLY;BYDAY=-1TU;COUNT=3")
        val occ = expand(master, day(12, 26, 2023), 800)
        assertEquals(
            listOf(
                Instant.parse("2023-12-26T09:00:00Z"),
                Instant.parse("2024-12-31T09:00:00Z"),
                Instant.parse("2025-12-30T09:00:00Z"),
            ),
            occ.map { it.start },
        )
    }

    @Test
    fun `floating and UTC overrides also preserve the other RDATE in reverse version order`() {
        val master = event(
            dtStart = floating(dt(11, 1, 1, 30)),
            dtEnd = floating(dt(11, 1, 2, 30)),
            rrule = "FREQ=DAILY;COUNT=1",
            rdates = listOf(utc(dt(11, 1, 6, 30))),
        )
        val older = event(
            dtStart = utc(dt(11, 1, 9)),
            dtEnd = utc(dt(11, 1, 10)),
            recurrenceId = utc(dt(11, 1, 5, 30)),
            sequence = 1,
        )
        val newer = event(
            dtStart = utc(dt(11, 1, 9)),
            dtEnd = utc(dt(11, 1, 10)),
            recurrenceId = floating(dt(11, 1, 1, 30)),
            sequence = 2,
        )
        val occ = expandIn(master, listOf(older, newer), day(11, 1), 1, NY)
        assertEquals(listOf("2026-11-01T09:00:00Z", "2026-11-01T06:30:00Z", "2026-11-01T09:00:00Z").map(Instant::parse), occ.map { it.start })
        assertEquals(listOf(
            instantSlot(Instant.parse("2026-11-01T05:30:00Z")),
            instantSlot(Instant.parse("2026-11-01T06:30:00Z")),
            RecurrenceSlot.FloatingWall(dt(11, 1, 1, 30)),
        ), occ.map { it.slot })
    }


    @Test
    fun `floating exdate keeps the second pass when only it is in the window`() {
        val master = event(
            dtStart = floating(dt(11, 1, 1, 30)),
            dtEnd = floating(dt(11, 1, 2, 30)),
            rrule = "FREQ=DAILY;COUNT=1",
            rdates = listOf(utc(dt(11, 1, 6, 30))),
            exdates = listOf(floating(dt(11, 1, 1, 30))),
        )
        val target = Instant.parse("2026-11-01T06:30:00Z")
        for (zone in listOf(UTC, NY)) {
            val occ = expandTimed(master, emptyList(), target, target.plusSeconds(1), zone).single()
            assertEquals(instantSlot(target), occ.slot)
            assertEquals(target, occ.start)
        }
    }

    @Test
    fun `a dtstart moved out of a dst gap is not emitted twice`() {
        val master = event(
            dtStart = IcsDateTime("20260308T023000", tzid = "America/New_York"),
            dtEnd = IcsDateTime("20260308T023001", tzid = "America/New_York"),
            rrule = "FREQ=HOURLY;COUNT=3",
        )
        val occ = expandIn(master, emptyList(), day(3, 8), 1, NY)
        assertEquals(
            listOf(
                Instant.parse("2026-03-08T07:30:00Z"),
                Instant.parse("2026-03-08T08:30:00Z"),
                Instant.parse("2026-03-08T09:30:00Z"),
            ),
            occ.map { it.start },
        )
    }


    @Test
    fun `sparse secondly byday count survives a week of empty periods`() {
        val master = utcEvent(dt(1, 5, 23, 59, 50), rrule = "FREQ=SECONDLY;INTERVAL=50;BYDAY=MO;COUNT=2")
        val target = Instant.parse("2026-01-12T00:00:40Z")
        val budget = ExpansionBudget(1_000, 5_000)
        val occ = expandTimed(master, emptyList(), target, target.plusSeconds(1), UTC, budget).single()
        assertEquals(target, occ.start)
        val series = series(master, UTC)
        assertEquals(ResolveResult.Found(occ), expander.resolve(series, occ.id, budget))
    }

    @Test
    fun `date exdate that removes every instance is not reported as truncation`() {
        val master = utcEvent(
            dt(3, 1, 9),
            rrule = "FREQ=HOURLY;COUNT=4",
            exdates = listOf(date(day(3, 1))),
        )
        assertEquals(CountResult.Exact(0), count(master, UTC, cap = 1))
    }

    @Test
    fun `leap second dtstart does not throw while rebuilding wall time`() {
        val master = event(
            dtStart = IcsDateTime("20161231T235960Z", isUtc = true),
            dtEnd = IcsDateTime("20170101T000000Z", isUtc = true),
            rrule = "FREQ=DAILY;COUNT=1",
        )
        val occ = expandIn(master, emptyList(), LocalDate.of(2016, 12, 31), 2, UTC)
        assertEquals(listOf(Instant.parse("2016-12-31T23:59:59Z")), occ.map { it.start })
    }

    @Test
    fun `output is sorted by start`() {
        val master = utcEvent(dt(3, 3, 9), rrule = "FREQ=DAILY;COUNT=3", rdates = listOf(utc(dt(3, 1, 9)), utc(dt(3, 2, 9))))
        val occ = expand(master, day(3, 1), 31)
        assertEquals(listOf("03-01", "03-02", "03-03", "03-04", "03-05"), occ.md())
        assertEquals(occ.map { it.start }, occ.map { it.start }.sorted())
    }
}
