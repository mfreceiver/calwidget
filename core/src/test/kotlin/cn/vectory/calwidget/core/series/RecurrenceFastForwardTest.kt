package cn.vectory.calwidget.core.series

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RecurrenceFastForwardTest {
    private val expander = DefaultSeriesExpander()

    @Test
    fun minutelyMondayCountSkipsSixDaysAtATimeWithoutChangingRank() {
        val series = recurrenceFixture("DTSTART:20240102T000000Z", "RRULE:FREQ=MINUTELY;BYDAY=MO;COUNT=20000")
        assertLastInstant(series, Instant.parse("2024-04-08T21:18:00Z"), 60L)
        assertEquals(CountResult.Exact(20_000), expander.count(series, 30_000, EXPANDER_FIXTURE_BUDGET))
    }

    @Test
    fun secondlyCountSubtractsOnlyMissingGridTicksInTheGap() {
        val series = recurrenceFixture(
            "DTSTART;TZID=America/New_York:20260307T000000",
            "RRULE:FREQ=SECONDLY;INTERVAL=7;COUNT=200000",
        )
        // 514 multiples of seven land in the gap at local 02:00–03:00 on March 8.
        val expected = Instant.parse("2026-03-07T04:00:00Z").plusSeconds(200_513 * 7L)
        assertLastInstant(series, expected, 7L)
    }

    @Test
    fun sparseCalendarCountsPreserveOrdinalThroughMissingMonthsAndYears() {
        val monthly = recurrenceFixture("DTSTART;VALUE=DATE:20260131", "RRULE:FREQ=MONTHLY;COUNT=3")
        val leap = recurrenceFixture("DTSTART;VALUE=DATE:20960229", "RRULE:FREQ=YEARLY;COUNT=2")
        for ((series, last, next) in listOf(
            Triple(monthly, "2026-05-31", "2026-07-31"),
            Triple(leap, "2104-02-29", "2108-02-29"),
        )) {
            val date = LocalDate.parse(last)
            val window = QueryWindow.forDates(DateRange(date, date.plusDays(1)), ZoneOffset.UTC)
            val expansion = expander.expand(series, window, testGuard(20_000))
            assertTrue(expansion.complete)
            assertEquals(listOf(series.id(dateSlot(last))), expansion.items.map { it.id })
            assertEquals(ResolveResult.Found(expansion.items.single()), expander.resolve(series, series.id(dateSlot(last)), testGuard(20_000)))
            assertEquals(ResolveResult.Absent, expander.resolve(series, series.id(dateSlot(next)), testGuard(20_000)))
        }
    }

    @Test
    fun yearlyRulesInheritStartWeekdayOrMonthWhenSelectorsLeaveThemImplicit() {
        val dates = DateRange(LocalDate.parse("2024-01-01"), LocalDate.parse("2026-01-01"))
        val window = QueryWindow.forDates(dates, ZoneOffset.UTC)
        val week = recurrenceFixture("DTSTART;VALUE=DATE:20240103", "RRULE:FREQ=YEARLY;BYWEEKNO=1;COUNT=2")
        val day = recurrenceFixture("DTSTART;VALUE=DATE:20240315", "RRULE:FREQ=YEARLY;BYMONTHDAY=15;COUNT=2")
        val explicitWeekday = recurrenceFixture("DTSTART;VALUE=DATE:20240103", "RRULE:FREQ=YEARLY;BYWEEKNO=1;BYDAY=TH;COUNT=2")
        val explicitMonths = recurrenceFixture("DTSTART;VALUE=DATE:20240315", "RRULE:FREQ=YEARLY;BYMONTH=3,4;BYMONTHDAY=15;COUNT=2")
        for ((series, first, last) in listOf(
            Triple(week, "2024-01-03", "2025-01-01"),
            Triple(day, "2024-03-15", "2025-03-15"),
            Triple(explicitWeekday, "2024-01-03", "2024-01-04"),
            Triple(explicitMonths, "2024-03-15", "2024-04-15"),
        )) {
            val result = expander.expand(series, window, testGuard())
            assertTrue(result.complete)
            assertEquals(listOf(first, last).map { series.id(dateSlot(it)) }, result.items.map { it.id })
            assertEquals(ResolveResult.Found(result.items.last()), expander.resolve(series, series.id(dateSlot(last)), testGuard()))
            assertEquals(CountResult.Exact(2), expander.count(series, 2, testGuard()))
        }
        assertEquals(ResolveResult.Absent, expander.resolve(week, week.id(dateSlot("2024-01-04")), testGuard()))
        assertEquals(ResolveResult.Absent, expander.resolve(day, day.id(dateSlot("2024-04-15")), testGuard()))
    }

    @Test
    fun explicitGapStartConsumesOneOrdinalEvenWhenRuleReachesItsShiftedInstant() {
        val series = recurrenceFixture(
            "DTSTART;TZID=America/New_York:20260308T023000",
            "RRULE:FREQ=MINUTELY;INTERVAL=30;COUNT=3",
        )
        val expected = listOf("2026-03-08T07:00:00Z", "2026-03-08T07:30:00Z", "2026-03-08T08:00:00Z")
        val window = instantWindow("2026-03-08T06:00:00Z", "2026-03-08T09:00:00Z")
        val actual = expander.expand(series, window, EXPANDER_FIXTURE_BUDGET)
        assertTrue(actual.complete)
        assertEquals(expected.map { series.id(instantSlot(it)) }, actual.items.map { it.id })
        assertEquals(CountResult.Exact(3), expander.count(series, 10, EXPANDER_FIXTURE_BUDGET))
        assertLastInstant(series, Instant.parse(expected.last()), 1_800L)
    }

    @Test
    fun earlierUntilSuppressesTheRuleStartButKeepsIndependentRdates() {
        val series = recurrenceFixture(
            "DTSTART:20240101T090000Z",
            "RRULE:FREQ=DAILY;UNTIL=20231231T090000Z",
            "RDATE:20240103T090000Z",
        )
        val window = instantWindow("2024-01-01T00:00:00Z", "2024-01-04T00:00:00Z")
        val result = expander.expand(series, window, EXPANDER_FIXTURE_BUDGET)
        val start = instantSlot("2024-01-01T09:00:00Z")
        val rdate = series.id(instantSlot("2024-01-03T09:00:00Z"))
        assertTrue(result.complete)
        assertEquals(listOf(rdate), result.items.map { it.id })
        assertEquals(ResolveResult.Absent, expander.resolve(series, series.id(start), EXPANDER_FIXTURE_BUDGET))
        assertEquals(ResolveResult.Found(result.items.single()), expander.resolve(series, rdate, EXPANDER_FIXTURE_BUDGET))
        assertEquals(CountResult.Exact(1), expander.count(series, 10, EXPANDER_FIXTURE_BUDGET))
        assertEquals(CountResult.Exact(0), expander.count(series.copy(rdates = emptySet()), 10, EXPANDER_FIXTURE_BUDGET))
        assertEquals(CountResult.Exact(2), expander.count(series.copy(rdates = series.rdates + start), 10, EXPANDER_FIXTURE_BUDGET))
    }

    @Test
    fun allDayUntilUsesSourceDateAcrossDeviceZoneChanges() {
        val dates = DateRange(LocalDate.parse("2024-01-01"), LocalDate.parse("2024-01-05"))
        for (until in listOf("20240102T010000Z", "20240102T010000")) {
            for (zone in listOf(ZoneId.of("America/Los_Angeles"), ZoneId.of("Pacific/Kiritimati"))) {
                val series = recurrenceFixture(
                    "DTSTART;VALUE=DATE:20240101",
                    "RRULE:FREQ=DAILY;UNTIL=$until",
                    zone = zone,
                )
                val result = expander.expand(series, QueryWindow.forDates(dates, zone), EXPANDER_FIXTURE_BUDGET)
                assertTrue(result.complete)
                val throughUntil = listOf("2024-01-01", "2024-01-02").map { series.id(dateSlot(it)) }
                assertEquals(throughUntil, result.items.map { it.id })
                assertEquals(ResolveResult.Found(result.items.last()), expander.resolve(series, throughUntil.last(), EXPANDER_FIXTURE_BUDGET))
                assertEquals(ResolveResult.Absent, expander.resolve(series, series.id(dateSlot("2024-01-03")), EXPANDER_FIXTURE_BUDGET))
                assertEquals(CountResult.Exact(2), expander.count(series, 10, EXPANDER_FIXTURE_BUDGET))
            }
        }
    }

    @Test
    fun emptyTimedWindowStillIncludesDatesInApiaGap() {
        val zone = ZoneId.of("Pacific/Apia")
        val series = recurrenceFixture("DTSTART;VALUE=DATE:20111229", "DURATION:P2D", "RRULE:FREQ=DAILY;COUNT=2", zone = zone)
        val day = LocalDate.parse("2011-12-30")
        val window = QueryWindow.forDates(DateRange(day, day.plusDays(1)), zone)
        assertEquals(window.instants.start, window.instants.endExcl)
        val expansion = expander.expand(series, window, EXPANDER_FIXTURE_BUDGET)
        assertTrue(expansion.complete)
        assertEquals(listOf("2011-12-29", "2011-12-30").map { series.id(dateSlot(it)) }, expansion.items.map { it.id })
    }

    private fun assertLastInstant(series: ResolvedSeries, last: Instant, stride: Long) {
        val lastId = series.id(RecurrenceSlot.ExactInstant(last))
        val window = instantWindow(last.toString(), last.plusSeconds(stride + 1).toString())
        val result = expander.expand(series, window, testGuard(1_000))
        assertTrue("expected a complete result, got ${result.completeness}", result.complete)
        assertEquals(listOf(lastId), result.items.map { it.id })
        assertEquals(ResolveResult.Found(result.items.single()), expander.resolve(series, lastId, testGuard(1_000)))
        val nextId = series.id(RecurrenceSlot.ExactInstant(last.plusSeconds(stride)))
        assertEquals(ResolveResult.Absent, expander.resolve(series, nextId, testGuard(1_000)))
    }
}
