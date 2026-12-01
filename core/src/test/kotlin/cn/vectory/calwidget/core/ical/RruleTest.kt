package cn.vectory.calwidget.core.ical

import cn.vectory.calwidget.core.series.StopReason
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneOffset

class RruleTest {
    private fun day(m: Int, d: Int) = LocalDate.of(2026, m, d)

    @Test
    fun `parses every supported part`() {
        val r = Rrule.parse("FREQ=MONTHLY;INTERVAL=2;BYDAY=MO,-1FR,+2WE;BYMONTHDAY=1,-1;BYYEARDAY=2;BYWEEKNO=3;BYMONTH=11;BYSETPOS=1,-1;WKST=SU;COUNT=10")
        assertEquals(RruleFreq.MONTHLY, r.freq)
        assertEquals(2, r.interval)
        assertEquals(10, r.count)
        assertNull(r.until)
        assertEquals(listOf(WeekDayNum(0, DayOfWeek.MONDAY), WeekDayNum(-1, DayOfWeek.FRIDAY), WeekDayNum(2, DayOfWeek.WEDNESDAY)), r.byDay)
        assertEquals(listOf(1, -1), r.byMonthDay)
        assertEquals(listOf(2), r.byYearDay)
        assertEquals(listOf(3), r.byWeekNo)
        assertEquals(listOf(11), r.byMonth)
        assertEquals(listOf(1, -1), r.bySetPos)
        assertEquals(DayOfWeek.SUNDAY, r.wkst)
        assertTrue(r.isBounded)
    }

    @Test
    fun `case insensitive whitespace tolerant and defaults`() {
        val r = Rrule.parse("  freq = weekly ; byday = mo , we ; wkst = mo  ")
        assertEquals(RruleFreq.WEEKLY, r.freq)
        assertEquals(1, r.interval)
        assertNull(r.count)
        assertNull(r.until)
        assertEquals(listOf(DayOfWeek.MONDAY, DayOfWeek.WEDNESDAY), r.byDay.map { it.day })
        assertEquals(DayOfWeek.MONDAY, r.wkst)
        assertFalse(r.isBounded)
    }

    @Test
    fun `unknown parts are kept raw without failing`() {
        val r = Rrule.parse("FREQ=DAILY;BYHOUR=9,18;X-CUSTOM=abc;BYMINUTE=30")
        assertEquals(RruleFreq.DAILY, r.freq)
        assertEquals(mapOf("FREQ" to "DAILY", "BYHOUR" to "9,18", "X-CUSTOM" to "abc", "BYMINUTE" to "30"), r.raw)
    }

    @Test
    fun `repeated parts are merged`() {
        val r = Rrule.parse("FREQ=WEEKLY;BYDAY=MO;BYDAY=TU,WE;BYMONTH=1;BYMONTH=3")
        assertEquals(listOf(DayOfWeek.MONDAY, DayOfWeek.TUESDAY, DayOfWeek.WEDNESDAY), r.byDay.map { it.day })
        assertEquals(listOf(1, 3), r.byMonth)
        assertEquals("1,3", r.raw["BYMONTH"])
    }

    @Test
    fun `until forms`() {
        assertEquals(RruleUntil.OnDate(day(12, 31)), Rrule.parse("FREQ=DAILY;UNTIL=20261231").until)
        val z = Rrule.parse("FREQ=DAILY;UNTIL=20261231T235959Z").until as RruleUntil.AtTime
        assertEquals(LocalDateTime.of(2026, 12, 31, 23, 59, 59), z.localDateTime)
        assertEquals(ZoneOffset.UTC, z.zone)
        val f = Rrule.parse("FREQ=DAILY;UNTIL=20261231T2359").until as RruleUntil.AtTime
        assertEquals(LocalDateTime.of(2026, 12, 31, 23, 59, 0), f.localDateTime)
        assertNull(f.zone)
        // 浮动 UNTIL 按事件时区解释
        assertEquals(LocalDateTime.of(2026, 12, 31, 23, 59).atZone(ZoneOffset.UTC).toInstant(), f.toInstant(ZoneOffset.UTC))
        assertTrue(Rrule.parse("FREQ=DAILY;UNTIL=20261231").isBounded)
    }

    @Test
    fun `quoted and empty segments tolerated`() {
        val r = Rrule.parse("\"FREQ=YEARLY;;BYMONTH=2;\"")
        assertEquals(RruleFreq.YEARLY, r.freq)
        assertEquals(listOf(2), r.byMonth)
    }

    @Test
    fun `garbage throws illegal argument`() {
        val bad = listOf(
            "",
            "   ",
            "FREQ=",
            "FREQ=MONTHL",
            "BYDAY=MO",
            "=DAILY",
            "FREQ",
            "FREQ=DAILY;INTERVAL=0",
            "FREQ=DAILY;INTERVAL=x",
            "FREQ=DAILY;COUNT=0",
            "FREQ=DAILY;COUNT=-3",
            "FREQ=DAILY;UNTIL=20261301",
            "FREQ=DAILY;UNTIL=20261231T250000Z",
            "FREQ=DAILY;UNTIL=tomorrow",
            "FREQ=YEARLY;BYMONTHDAY=32",
            "FREQ=YEARLY;BYYEARDAY=367",
            "FREQ=YEARLY;BYWEEKNO=54",
            "FREQ=YEARLY;BYMONTH=13",
            "FREQ=YEARLY;BYMONTH=0",
            "FREQ=DAILY;BYDAY=XXX",
            "FREQ=DAILY;BYDAY=0MO",
            "FREQ=DAILY;BYDAY=2",
            "FREQ=DAILY;WKST=XX",
            "FREQ=DAILY;BYSETPOS=0",
            "FREQ=SECONDLY;BYMONTHDAY=1.5",
        )
        for (text in bad) {
            val e = assertThrows(text.ifBlank { "<blank>" }, IllegalArgumentException::class.java) { Rrule.parse(text) }
            assertTrue("message prefix for $text: ${e.message}", e.message!!.startsWith("非法 RRULE: "))
        }
    }

    @Test
    fun `weekday num parse`() {
        assertEquals(WeekDayNum(0, DayOfWeek.MONDAY), WeekDayNum.parse("MO"))
        assertEquals(WeekDayNum(2, DayOfWeek.TUESDAY), WeekDayNum.parse("2TU"))
        assertEquals(WeekDayNum(-1, DayOfWeek.FRIDAY), WeekDayNum.parse("-1FR"))
        assertEquals(WeekDayNum(3, DayOfWeek.WEDNESDAY), WeekDayNum.parse("+3WE"))
        assertEquals(WeekDayNum(0, DayOfWeek.SATURDAY), WeekDayNum.parse(" sa "))
        assertEquals("MO", WeekDayNum(0, DayOfWeek.MONDAY).toString())
        assertEquals("-1FR", WeekDayNum(-1, DayOfWeek.FRIDAY).toString())
        assertThrows(IllegalArgumentException::class.java) { WeekDayNum.parse("TU2") }
        assertThrows(IllegalArgumentException::class.java) { WeekDayNum.parse("") }
    }

    @Test
    fun `series whitelist classifies unsupported rules without changing tolerant parsing`() {
        val unsupported = listOf(
            "FREQ=DAILY;BYHOUR=10",
            "FREQ=DAILY;BYMINUTE=30",
            "FREQ=DAILY;BYSECOND=45",
            "FREQ=DAILY;X-SAMPLE=10",
            "FREQ=DAILY;freq=WEEKLY",
            "FREQ=MONTHLY;BYDAY=MO;BYDAY=TU",
            "FREQ=FORTNIGHTLY",
            "FREQ=DAILY;COUNT=3;UNTIL=20261231",
            "FREQ=MONTHLY;BYWEEKNO=1",
            "FREQ=DAILY;BYYEARDAY=1",
            "FREQ=WEEKLY;BYYEARDAY=1",
            "FREQ=MONTHLY;BYYEARDAY=1",
            "FREQ=WEEKLY;BYMONTHDAY=1",
            "FREQ=DAILY;BYDAY=-1MO",
            "FREQ=WEEKLY;BYDAY=-1MO",
            "FREQ=HOURLY;BYDAY=-1MO",
            "FREQ=MINUTELY;BYDAY=-1MO",
            "FREQ=SECONDLY;BYDAY=-1MO",
            "FREQ=YEARLY;BYWEEKNO=1;BYDAY=1MO",
            "FREQ=DAILY;BYSETPOS=1",
        )
        for (text in unsupported) {
            val ex = assertThrows(text, RruleValidationException::class.java) { Rrule.parseForSeries(text, allDay = false) }
            assertEquals(text, StopReason.UNSUPPORTED, ex.reason)
        }
        for (freq in listOf(RruleFreq.HOURLY, RruleFreq.MINUTELY, RruleFreq.SECONDLY)) {
            val text = "FREQ=${freq.keyword}"
            val ex = assertThrows(text, RruleValidationException::class.java) { Rrule.parseForSeries(text, allDay = true) }
            assertEquals(text, StopReason.UNSUPPORTED, ex.reason)
            assertEquals(freq, Rrule.parseForSeries(text, allDay = false).freq)
        }
    }

    @Test
    fun `series rejects malformed ordinals and invalid years`() {
        val invalid = listOf(
            "BYDAY=MO", "FREQ=", "FREQ=DAILY;BYMONTH=", "FREQ=MONTHLY;BYDAY=MO,",
            "FREQ=MONTHLY;BYDAY=0MO", "FREQ=MONTHLY;BYDAY=-54MO", "FREQ=MONTHLY;BYDAY=54MO",
            "FREQ=DAILY;UNTIL=00001231", "FREQ=DAILY;UNTIL=100000101",
            "FREQ=YEARLY;BYMONTH=1;BYSETPOS=0",
            "FREQ=YEARLY;BYMONTH=1;BYSETPOS=-367",
            "FREQ=YEARLY;BYMONTH=1;BYSETPOS=367",
        )
        for (text in invalid) {
            val ex = assertThrows(text, RruleValidationException::class.java) { Rrule.parseForSeries(text, allDay = false) }
            assertEquals(text, StopReason.INVALID_DATA, ex.reason)
        }
        assertEquals(listOf(-53, 53), Rrule.parseForSeries("FREQ=YEARLY;BYDAY=-53MO,+53FR", allDay = true).byDay.map { it.ordinal })
        assertEquals(RruleUntil.OnDate(LocalDate.of(1, 1, 1)), Rrule.parseForSeries("FREQ=DAILY;UNTIL=00010101", allDay = true).until)
        assertEquals(RruleUntil.AtTime(LocalDateTime.of(9999, 12, 31, 23, 59, 59), ZoneOffset.UTC),
            Rrule.parseForSeries("FREQ=DAILY;UNTIL=99991231T235960Z", allDay = false).until)
    }

    @Test
    fun `frequency units`() {
        assertEquals(java.time.temporal.ChronoUnit.SECONDS, RruleFreq.SECONDLY.unit)
        assertEquals(java.time.temporal.ChronoUnit.MINUTES, RruleFreq.MINUTELY.unit)
        assertEquals(java.time.temporal.ChronoUnit.HOURS, RruleFreq.HOURLY.unit)
        assertEquals(java.time.temporal.ChronoUnit.DAYS, RruleFreq.DAILY.unit)
        assertEquals(java.time.temporal.ChronoUnit.WEEKS, RruleFreq.WEEKLY.unit)
        assertEquals(java.time.temporal.ChronoUnit.MONTHS, RruleFreq.MONTHLY.unit)
        assertEquals(java.time.temporal.ChronoUnit.YEARS, RruleFreq.YEARLY.unit)
        assertTrue(RruleFreq.HOURLY.isSubDaily)
        assertFalse(RruleFreq.DAILY.isSubDaily)
        assertEquals("DAILY", RruleFreq.DAILY.toString())
    }
}
