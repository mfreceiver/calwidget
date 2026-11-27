package cn.vectory.calwidget.core.ical

import cn.vectory.calwidget.core.ical.Fixtures.NY
import cn.vectory.calwidget.core.ical.Fixtures.SH
import cn.vectory.calwidget.core.ical.Fixtures.UTC
import cn.vectory.calwidget.core.ical.Fixtures.allDay
import cn.vectory.calwidget.core.ical.Fixtures.at
import cn.vectory.calwidget.core.ical.Fixtures.date
import cn.vectory.calwidget.core.ical.Fixtures.dates
import cn.vectory.calwidget.core.ical.Fixtures.dayWindow
import cn.vectory.calwidget.core.ical.Fixtures.event
import cn.vectory.calwidget.core.ical.Fixtures.expand
import cn.vectory.calwidget.core.ical.Fixtures.floating
import cn.vectory.calwidget.core.ical.Fixtures.times
import cn.vectory.calwidget.core.ical.Fixtures.utc
import cn.vectory.calwidget.core.ical.Fixtures.utcEvent
import cn.vectory.calwidget.core.ical.Fixtures.zoned
import cn.vectory.calwidget.core.ical.Fixtures.zonedEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId

class DefaultRecurrenceExpanderTest {
    private val expander = DefaultRecurrenceExpander()

    private fun day(m: Int, d: Int, year: Int = 2026) = LocalDate.of(year, m, d)
    private fun dt(m: Int, d: Int, h: Int, min: Int = 0, sec: Int = 0, year: Int = 2026) = LocalDateTime.of(year, m, d, h, min, sec)

    /** 定时实例起始的 `MM-dd` 列表（UTC）。 */
    private fun List<Occurrence>.md(): List<String> = map { o ->
        val t = o.start.atZone(UTC)
        "%02d-%02d".format(t.monthValue, t.dayOfMonth)
    }

    private fun List<Occurrence>.mdDay(): List<Int> = map { it.start.atZone(UTC).dayOfMonth }

    /** 带例外组件的窗口展开。 */
    private fun expandIn(master: ParsedVEvent, exceptions: List<ParsedVEvent>, start: LocalDate, days: Long, zone: ZoneId = UTC): List<Occurrence> {
        val (s, e) = dayWindow(start, days, zone)
        return expander.expand(master, exceptions, s, e, zone, Fixtures.WELL_KNOWN)
    }

    // ------------------------------------------------------------------ DAILY

    @Test
    fun `daily interval 1 yields one instance per day with masterStart set`() {
        val occ = expand(utcEvent(dt(3, 1, 9), rrule = "FREQ=DAILY"), day(3, 1), 14)
        assertEquals(14, occ.size)
        assertEquals(14, occ.map { it.start }.distinct().size)
        assertEquals(at(day(3, 1), "09:00"), occ.first().start)
        assertEquals(at(day(3, 14), "09:00"), occ.last().start)
        assertTrue(occ.all { it.end == it.start.plus(Duration.ofHours(1)) })
        assertTrue(occ.all { it.masterStart == it.start })
        assertTrue(occ.none { it.allDay })
        assertTrue(occ.all { it.allDayStart == null && it.allDayEndExcl == null })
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

    @Test
    fun `until date-time on all-day rule compares at end of day in day zone`() {
        val master = allDay(day(3, 1), "FREQ=DAILY;UNTIL=20260331T235959Z")
        val occ = expand(master, day(3, 1), 62, SH) // systemZone/dayZone = Asia/Shanghai
        assertEquals(31, occ.size)
        assertEquals(day(3, 31), occ.last().allDayStart)
        assertEquals(day(4, 1), occ.last().allDayEndExcl)
        // 在上海时区，3 月 31 日 23:59:59+08 之前（= 15:59:59Z）的实例都算；若 UNTIL 为 3 月 30 日 23:59:59Z 则 3 月 31 日被排除
        val cut = expand(allDay(day(3, 1), "FREQ=DAILY;UNTIL=20260330T235959Z"), day(3, 1), 31, SH)
        assertEquals(30, cut.size)
    }

    @Test
    fun `all-day occurrences use the day zone for instants`() {
        val occ = expand(allDay(day(3, 1), "FREQ=DAILY;COUNT=2"), day(3, 1), 5, SH)
        assertEquals(Instant.parse("2026-02-28T16:00:00Z"), occ[0].start)
        assertEquals(Instant.parse("2026-03-01T16:00:00Z"), occ[0].end)
        assertEquals(Instant.parse("2026-03-01T16:00:00Z"), occ[1].start)
        assertTrue(occ.all { it.allDay && it.zone == SH })
        assertEquals(at(day(3, 1), "00:00", SH), occ[0].masterStart)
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
        assertTrue(occ.all { it.allDayEndExcl == it.allDayStart!!.plusDays(1) })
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
    fun `yearly byday without ordinal is every such weekday`() {
        val occ = expand(allDay(day(2, 13), "FREQ=YEARLY;BYDAY=FR;BYMONTHDAY=13"), day(1, 1), 365)
        assertEquals(listOf(day(2, 13), day(3, 13), day(11, 13)), occ.dates())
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
        assertTrue(occ.all { it.allDayEndExcl == it.allDayStart!!.plusDays(3) })
        assertEquals(Duration.ofDays(3), Duration.between(occ[0].start, occ[0].end))
    }

    @Test
    fun `empty window yields nothing`() {
        val master = utcEvent(dt(3, 1, 9))
        val (s, _) = dayWindow(day(3, 1), 0)
        assertTrue(expander.expand(master, emptyList(), s, s, UTC).isEmpty())
        assertTrue(expander.expand(master, emptyList(), s, s.minusSeconds(1), UTC).isEmpty())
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
        // COUNT 规则不快进（必须从 DTSTART 计数）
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
        assertTrue(occ.all { it.zone == NY })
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
        assertTrue(occ.all { it.zone == NY })
        // 同一浮动规则在 UTC 系统时区下无夏令时
        val utcOcc = expand(master, day(3, 7), 3, UTC)
        assertEquals("2026-03-09T09:00:00Z", utcOcc.last().start.toString())
    }

    @Test
    fun `utc dtstart expands in utc wall time`() {
        val master = utcEvent(dt(3, 7, 9), rrule = "FREQ=DAILY")
        val occ = expand(master, day(3, 7), 3, NY)
        assertEquals(listOf("2026-03-07T09:00:00Z", "2026-03-08T09:00:00Z", "2026-03-09T09:00:00Z"), occ.map { it.start.toString() })
        assertTrue(occ.all { it.zone == UTC })
    }

    @Test
    fun `wall time inside dst gap resolves like java time`() {
        val master = zonedEvent(dt(3, 8, 2, 30), NY, hours = 2, rrule = "FREQ=DAILY")
        val occ = expand(master, day(3, 8), 1, NY)
        // 02:30 不存在 → java.time 前移为 03:30 EDT；DTEND 04:30 EDT = 08:30Z，时长 1h
        assertEquals(Instant.parse("2026-03-08T07:30:00Z"), occ.single().start)
        assertEquals(Instant.parse("2026-03-08T08:30:00Z"), occ.single().end)
        assertEquals(Duration.ofHours(1), Duration.between(occ.single().start, occ.single().end))
    }

    @Test
    fun `unknown tzid falls back to system zone`() {
        val master = event(dtStart = IcsDateTime("20260307T090000", tzid = "Fake/Zone"), dtEnd = IcsDateTime("20260307T100000", tzid = "Fake/Zone"), rrule = "FREQ=DAILY")
        val occ = expander.expand(master, emptyList(), dayWindow(day(3, 7), 2, NY).first, dayWindow(day(3, 7), 2, NY).second, NY) { null }
        assertEquals("2026-03-08T13:00:00Z", occ[1].start.toString())
        assertEquals(NY, occ[1].zone)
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
        assertTrue(occ.all { it.masterStart == it.start })
        assertTrue(occ.all { Duration.between(it.start, it.end) == Duration.ofHours(1) })
    }

    @Test
    fun `rdate only event expands and single returns null`() {
        val master = utcEvent(dt(3, 1, 9), rdates = listOf(utc(dt(3, 5, 9)), utc(dt(3, 9, 9))))
        assertEquals(listOf("03-01", "03-05", "03-09"), expand(master, day(3, 1), 31).md())
        assertNull(expander.single(master, UTC))
        assertNull(expander.countInstances(master, UTC))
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
    fun `floating exdate compares wall time in system zone`() {
        // 事件时区纽约、系统时区 UTC：浮动 EXDATE 09:00 ≠ 09:00Z，但墙上时间相同
        val master = zonedEvent(dt(3, 1, 9), NY, rrule = "FREQ=DAILY;COUNT=3", exdates = listOf(floating(dt(3, 2, 9))))
        assertEquals(listOf("03-01", "03-03"), expand(master, day(3, 1), 10, NY, systemZone = UTC).md())
        // 不匹配的浮动时间（既非同一时刻也非同一墙上时间）不移除；14:00 浮动 = 14:00Z = 09:00 EST 会命中
        val keep = zonedEvent(dt(3, 1, 9), NY, rrule = "FREQ=DAILY;COUNT=3", exdates = listOf(floating(dt(3, 2, 10))))
        assertEquals(listOf("03-01", "03-02", "03-03"), expand(keep, day(3, 1), 10, NY, systemZone = UTC).md())
        val hitByInstant = zonedEvent(dt(3, 1, 9), NY, rrule = "FREQ=DAILY;COUNT=3", exdates = listOf(floating(dt(3, 2, 14))))
        assertEquals(listOf("03-01", "03-03"), expand(hitByInstant, day(3, 1), 10, NY, systemZone = UTC).md())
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
        val (s, e) = dayWindow(day(3, 1), 10)
        val occ = expander.expand(master, listOf(ex), s, e, UTC)
        assertEquals(listOf("03-01", "03-02", "03-03", "03-04", "03-05"), occ.md())
        val moved = occ[2]
        assertEquals(at(day(3, 3), "15:00"), moved.start)
        assertEquals(at(day(3, 3), "16:00"), moved.end)
        assertEquals(at(day(3, 3), "09:00"), moved.masterStart)
        assertEquals("改期", ex.summary)
    }

    @Test
    fun `exception on non-recurring master is still emitted`() {
        val master = utcEvent(dt(3, 1, 9))
        val ex = event(dtStart = utc(dt(3, 3, 15)), dtEnd = utc(dt(3, 3, 16)), recurrenceId = utc(dt(3, 3, 9)))
        val occ = expandIn(master, listOf(ex), day(3, 1), 10)
        assertEquals(listOf("03-01", "03-03"), occ.md())
        assertEquals(at(day(3, 3), "15:00"), occ[1].start)
        assertEquals(at(day(3, 3), "09:00"), occ[1].masterStart)
        assertNull(occ[0].masterStart)
    }

    @Test
    fun `exception on all-day master matched by date`() {
        val master = allDay(day(3, 1), "FREQ=DAILY;COUNT=3")
        val ex = event(dtStart = date(day(3, 10)), dtEnd = date(day(3, 11)), recurrenceId = date(day(3, 2)), summary = "挪动")
        val occ = expandIn(master, listOf(ex), day(3, 1), 20)
        assertEquals(listOf(day(3, 1), day(3, 3), day(3, 10)), occ.dates())
        assertEquals(at(day(3, 2), "00:00"), occ[2].masterStart)
        assertTrue(occ[2].allDay)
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
        assertEquals("2026-03-02T14:00:00Z", occ[1].masterStart.toString())
    }

    @Test
    fun `exception without recurrence-id is ignored`() {
        val master = utcEvent(dt(3, 1, 9), rrule = "FREQ=DAILY;COUNT=2")
        val ex = utcEvent(dt(3, 2, 12))
        val occ = expandIn(master, listOf(ex), day(3, 1), 5)
        assertEquals(listOf("03-01", "03-02"), occ.md())
    }

    // ------------------------------------------------------------------ single / countInstances

    @Test
    fun `single returns non-recurring occurrence or null`() {
        val occ = expander.single(utcEvent(dt(3, 1, 9)), UTC)!!
        assertEquals(at(day(3, 1), "09:00"), occ.start)
        assertEquals(at(day(3, 1), "10:00"), occ.end)
        assertNull(occ.masterStart)
        assertFalse(occ.allDay)

        val allday = expander.single(allDay(day(3, 1)), SH)!!
        assertTrue(allday.allDay)
        assertEquals(day(3, 1), allday.allDayStart)
        assertEquals(day(3, 2), allday.allDayEndExcl)
        assertEquals(Instant.parse("2026-02-28T16:00:00Z"), allday.start)
        assertEquals(SH, allday.zone)

        assertNull(expander.single(utcEvent(dt(3, 1, 9), rrule = "FREQ=DAILY"), UTC))
        assertNull(expander.single(utcEvent(dt(3, 1, 9), rrule = "garbage"), UTC))
    }

    @Test
    fun `countInstances for bounded unbounded and non-recurring`() {
        assertEquals(10, expander.countInstances(utcEvent(dt(3, 1, 9), rrule = "FREQ=DAILY;COUNT=10"), UTC))
        assertEquals(1, expander.countInstances(utcEvent(dt(3, 1, 9), rrule = "FREQ=DAILY;COUNT=1"), UTC))
        assertEquals(5, expander.countInstances(utcEvent(dt(3, 1, 9), rrule = "FREQ=DAILY;UNTIL=20260305"), UTC))
        assertNull(expander.countInstances(utcEvent(dt(3, 1, 9), rrule = "FREQ=DAILY"), UTC))
        assertNull(expander.countInstances(utcEvent(dt(3, 1, 9)), UTC))
    }

    @Test
    fun `countInstances applies exdate exceptions and cap`() {
        val master = utcEvent(dt(3, 1, 9), rrule = "FREQ=DAILY;COUNT=10", exdates = listOf(utc(dt(3, 2, 9)), utc(dt(3, 4, 9))))
        assertEquals(8, expander.countInstances(master, UTC))
        assertNull(expander.countInstances(master, UTC, cap = 7))
        assertEquals(8, expander.countInstances(master, UTC, cap = 8))
    }

    @Test
    fun `countInstances counts dtstart when not matching`() {
        val master = utcEvent(dt(3, 3, 9), rrule = "FREQ=WEEKLY;BYDAY=WE;COUNT=3")
        assertEquals(3, expander.countInstances(master, UTC))
        assertEquals(listOf("03-03", "03-04", "03-11"), expand(master, day(3, 1), 31).md())
    }

    // ------------------------------------------------------------------ 上限与健壮性

    @Test
    fun `secondly without count terminates within tiny window`() {
        val master = event(dtStart = utc(dt(3, 1, 9)), rrule = "FREQ=SECONDLY")
        val s = at(day(3, 1), "09:00:00")
        val occ = expander.expand(master, emptyList(), s, s.plusSeconds(5), UTC)
        assertEquals(5, occ.size)
        assertEquals((0..4).map { s.plusSeconds(it.toLong()) }, occ.map { it.start })
        assertTrue(occ.all { Duration.between(it.start, it.end) == Duration.ofSeconds(1) })
        // 带 COUNT 的 SECONDLY
        val counted = utcEvent(dt(3, 1, 9), rrule = "FREQ=SECONDLY;COUNT=3")
        assertEquals(3, expander.expand(counted, emptyList(), s, s.plusSeconds(3600), UTC).size)
        assertEquals(3, expander.countInstances(counted, UTC))
    }

    @Test
    fun `minutely and hourly ignore unsupported sub-daily parts`() {
        val minutely = utcEvent(dt(3, 1, 9), rrule = "FREQ=MINUTELY;BYSECOND=30")
        val s = at(day(3, 1), "09:00:00")
        assertEquals(listOf("09:00", "09:01", "09:02"), expander.expand(minutely, emptyList(), s, s.plusSeconds(180), UTC).times(UTC).map { it.substring(11) })
        val hourly = utcEvent(dt(3, 1, 9), rrule = "FREQ=HOURLY;INTERVAL=6;BYHOUR=9")
        // BYHOUR 不受支持（被忽略）：每 6 小时从 DTSTART 起算 → 03/09/15/21 点
        assertEquals(listOf("2026-03-01 09:00", "2026-03-01 15:00", "2026-03-01 21:00"), expand(hourly, day(3, 1), 1).times(UTC))
        // 每小时规则在窗口远后仍可快进
        assertEquals(listOf("2026-03-05 03:00", "2026-03-05 09:00", "2026-03-05 15:00", "2026-03-05 21:00"), expand(hourly, day(3, 5), 1).times(UTC))
    }

    @Test
    fun `all-day event with sub-daily rule is treated as daily`() {
        val master = allDay(day(3, 1), "FREQ=HOURLY")
        assertEquals((1..5).map { day(3, it) }, expand(master, day(3, 1), 5).dates())
    }

    @Test
    fun `never matching rule stops after empty period cap`() {
        val master = allDay(day(1, 1), "FREQ=DAILY;BYMONTH=2;BYMONTHDAY=30")
        val start = System.nanoTime()
        val occ = expand(master, day(1, 1), 365 * 30)
        val elapsedMs = (System.nanoTime() - start) / 1_000_000
        assertEquals(listOf(day(1, 1)), occ.dates())
        assertTrue("took $elapsedMs ms", elapsedMs < 5_000)
    }

    @Test
    fun `max periods cap truncates silently`() {
        val small = DefaultRecurrenceExpander(maxPeriods = 5)
        assertEquals(5, expand(utcEvent(dt(3, 1, 9), rrule = "FREQ=DAILY"), day(3, 1), 30, expander = small).size)
        assertNull(small.countInstances(utcEvent(dt(3, 1, 9), rrule = "FREQ=DAILY;COUNT=100"), UTC))
        assertEquals(4, small.countInstances(utcEvent(dt(3, 1, 9), rrule = "FREQ=DAILY;COUNT=4"), UTC))
    }

    @Test
    fun `garbage rrule throws from expand and countInstances`() {
        val master = utcEvent(dt(3, 1, 9), rrule = "FREQ=MONTHLY;BYMONTHDAY=32")
        // single 对任何带 RRULE 的事件返回 null（不解析）
        assertNull(expander.single(master, UTC))
        assertThrows(IllegalArgumentException::class.java) { expand(master, day(3, 1), 7) }
        assertThrows(IllegalArgumentException::class.java) { expander.countInstances(master, UTC) }
        try {
            expand(master, day(3, 1), 7)
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.startsWith("非法 RRULE: "))
        }
    }

    // ------------------------------------------------------------------ 时长与默认值

    @Test
    fun `duration property is parsed`() {
        fun occ(dur: String) = expander.single(event(dtStart = utc(dt(3, 1, 9)), duration = dur), UTC)!!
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
        assertEquals(day(3, 4), expander.single(event(dtStart = date(day(3, 1)), duration = "P3D"), UTC)!!.allDayEndExcl)
        assertEquals(day(3, 2), expander.single(event(dtStart = date(day(3, 1)), duration = "PT1H"), UTC)!!.allDayEndExcl)
        assertEquals(day(3, 8), expander.single(event(dtStart = date(day(3, 1)), duration = "P1W"), UTC)!!.allDayEndExcl)
    }

    @Test
    fun `missing end falls back to one second for timed and one day for all-day`() {
        val timed = expander.single(event(dtStart = utc(dt(3, 1, 9))), UTC)!!
        assertEquals(Duration.ofSeconds(1), Duration.between(timed.start, timed.end))
        val allday = expander.single(event(dtStart = date(day(3, 1))), UTC)!!
        assertEquals(day(3, 2), allday.allDayEndExcl)
    }

    @Test
    fun `mismatched dtstart and dtend types fall back`() {
        val allDayWithTimeEnd = event(dtStart = date(day(3, 1)), dtEnd = utc(dt(3, 5, 9)))
        assertEquals(day(3, 2), expander.single(allDayWithTimeEnd, UTC)!!.allDayEndExcl)
        val timedWithDateEnd = expander.single(event(dtStart = utc(dt(3, 1, 9)), dtEnd = date(day(3, 5))), UTC)!!
        assertEquals(Duration.ofSeconds(1), Duration.between(timedWithDateEnd.start, timedWithDateEnd.end))
    }

    @Test
    fun `dtend before dtstart falls back to default duration`() {
        val occ = expander.single(utcEvent(dt(3, 1, 9), hours = -1), UTC)!!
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
    fun `output is sorted by start`() {
        val master = utcEvent(dt(3, 3, 9), rrule = "FREQ=DAILY;COUNT=3", rdates = listOf(utc(dt(3, 1, 9)), utc(dt(3, 2, 9))))
        val occ = expand(master, day(3, 1), 31)
        assertEquals(listOf("03-01", "03-02", "03-03", "03-04", "03-05"), occ.md())
        assertEquals(occ.map { it.start }, occ.map { it.start }.sorted())
    }
}
