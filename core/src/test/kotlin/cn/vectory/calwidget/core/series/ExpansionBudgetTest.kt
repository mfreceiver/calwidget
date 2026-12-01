package cn.vectory.calwidget.core.series

import cn.vectory.calwidget.core.ical.IcsDateTime
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ExpansionBudgetTest {
    private val expander = DefaultSeriesExpander { 0L }

    @Test
    fun checksStepsBeforeCpuAndSupportsSharedAllowance() {
        assertEquals(StopReason.STEPS, BudgetGuard(ExpansionBudget(0, 0)) { 0L }.charge(1))
        assertEquals(StopReason.CPU, BudgetGuard(ExpansionBudget(1, 0)) { 0L }.charge(1))
        val series = recurrenceFixture("DTSTART;VALUE=DATE:20240101")
        val day = LocalDate.parse("2024-01-01")
        val window = QueryWindow.forDates(DateRange(day, day.plusDays(1)), ZoneOffset.UTC)
        val guard = testGuard(3)
        assertTrue(expander.expand(series, window, guard).complete)
        assertEquals(setOf(StopReason.STEPS), expander.expand(series, window, guard).reasons)

        val recurring = recurrenceFixture("DTSTART;VALUE=DATE:20240101", "RRULE:FREQ=DAILY;COUNT=2")
        val empty = QueryWindow.forDates(DateRange(day, day), ZoneOffset.UTC)
        assertTrue(expander.expand(recurring, empty, ExpansionBudget(0, 0)).complete)
    }

    @Test
    fun emptySeriesInNonemptyWindowUseSameBudgetAcrossEntrypoints() {
        val active = recurrenceFixture("DTSTART;VALUE=DATE:20240101", "RRULE:FREQ=DAILY;COUNT=2")
        val master = checkNotNull(active.master).copy(cancelled = true)
        val cancelled = active.copy(master = master, components = listOf(master))
        val masterless = active.copy(master = null, components = emptyList())
        val day = LocalDate.parse("2024-01-01")
        val window = QueryWindow.forDates(DateRange(day, day.plusDays(1)), ZoneOffset.UTC)
        for (series in listOf(cancelled, masterless)) {
            val id = series.id(dateSlot("2024-01-01"))
            for ((budget, reason) in listOf(
                ExpansionBudget(0, 0) to StopReason.STEPS,
                ExpansionBudget(1, 0) to StopReason.CPU,
            )) {
                assertEquals(ExpansionResult<ResolvedOccurrence>(emptyList(), Completeness.Partial(setOf(reason))),
                    expander.expand(series, window, budget))
                assertEquals(ResolveResult.Indeterminate(reason), expander.resolve(series, id, budget))
                assertEquals(CountResult.Unknown(reason), expander.count(series, 1, budget))
            }
            assertEquals(ExpansionResult<ResolvedOccurrence>(emptyList(), Completeness.Complete),
                expander.expand(series, window, testGuard(1)))
            assertEquals(ResolveResult.Absent, expander.resolve(series, id, testGuard(1)))
            assertEquals(CountResult.Exact(0), expander.count(series, 1, testGuard(1)))
        }
    }

    @Test
    fun nonRecurringSeriesWithOnlyAnOverrideChargesOneStep() {
        val series = recurrenceFixture(
            "RECURRENCE-ID;VALUE=DATE:20240101",
            "DTSTART;VALUE=DATE:20240101",
        ).copy(recurring = false)
        val day = LocalDate.of(2024, 1, 1)
        val window = QueryWindow.forDates(DateRange(day, day.plusDays(1)), ZoneOffset.UTC)
        assertEquals(
            ExpansionResult<ResolvedOccurrence>(emptyList(), Completeness.Partial(setOf(StopReason.STEPS))),
            expander.expand(series, window, ExpansionBudget(0, 0)),
        )
        assertEquals(
            ExpansionResult<ResolvedOccurrence>(emptyList(), Completeness.Complete),
            expander.expand(series, window, ExpansionBudget(1, 1000)),
        )
    }

    @Test
    fun rdateOnlySeriesChargesStepsWhenOnlyTheOtherWindowDomainIsNonempty() {
        val series = recurrenceFixture("DTSTART:20260101T090000Z", "RDATE:20260102T090000Z")
        val day = LocalDate.of(2026, 1, 1)
        val window = QueryWindow(DateRange(day, day.plusDays(1)), InstantRange(Instant.EPOCH, Instant.EPOCH))
        val expected = ExpansionResult<ResolvedOccurrence>(emptyList(), Completeness.Partial(setOf(StopReason.STEPS)))
        assertEquals(expected, expander.expand(series, window, ExpansionBudget(0, 0)))
        assertEquals(expected, expander.expand(series, window, ExpansionBudget(0, 1000)))
        assertEquals(ExpansionResult<ResolvedOccurrence>(emptyList(), Completeness.Complete),
            expander.expand(series, window, testGuard(1)))
    }

    @Test
    fun unboundedProofTakesPrecedenceOverAnAlreadyProvedCap() {
        val rdates = recurrenceFixture(
            "DTSTART;VALUE=DATE:20240101",
            "RRULE:FREQ=DAILY;BYMONTH=12",
            "RDATE;VALUE=DATE:20240201",
        )
        val overrides = recurrenceFixture(
            "DTSTART;VALUE=DATE:20240101",
            "RRULE:FREQ=DAILY;BYMONTH=12",
            "END:VEVENT",
            "BEGIN:VEVENT",
            "UID:$EXPANDER_FIXTURE_UID",
            "RECURRENCE-ID;VALUE=DATE:20240201",
            "DTSTART;VALUE=DATE:20240202",
        )
        for (series in listOf(rdates, overrides)) {
            val ruleSteps = checkNotNull(series.master?.parsed?.rrule).length.toLong()
            assertEquals(CountResult.Unknown(StopReason.STEPS), expander.count(series, 1, testGuard(ruleSteps)))
            assertEquals(CountResult.AtLeast(1), expander.count(series, 1, testGuard(ruleSteps + 2)))
            assertEquals(CountResult.Unbounded, expander.count(series, 1, testGuard()))
        }
    }

    @Test
    fun finalCpuCheckpointCanMakeAProvedItemPartial() {
        val series = recurrenceFixture("DTSTART:20240101T090000Z")
        val window = instantWindow("2024-01-01T09:00:00Z", "2024-01-01T09:00:01Z")
        var tick = 0L
        val guard = BudgetGuard(ExpansionBudget(10, 3)) { tick++ * 1_000_000 }
        val result = expander.expand(series, window, guard)
        assertEquals(Completeness.Partial(setOf(StopReason.CPU)), result.completeness)
        assertEquals(1, result.items.size)
        assertEquals(1, expander.expand(series, window, testGuard(10)).items.size)
    }

    @Test
    fun partialResultsAcrossBudgetsOnlyContainVerifiedOccurrences() {
        val series = recurrenceFixture(
            "DTSTART;VALUE=DATE:20240101",
            "RRULE:FREQ=MONTHLY;BYMONTH=2,4,6;BYDAY=MO,TU;BYSETPOS=-1;UNTIL=20240630",
            "RDATE;VALUE=DATE:20240112",
            "EXDATE;VALUE=DATE:20240227",
            "END:VEVENT",
            "BEGIN:VEVENT",
            "UID:$EXPANDER_FIXTURE_UID",
            "RECURRENCE-ID;VALUE=DATE:20990101",
            "DTSTART;VALUE=DATE:20240112",
            "SUMMARY:moved from outside",
        )
        val window = QueryWindow.forDates(DateRange(LocalDate.parse("2024-01-01"), LocalDate.parse("2024-07-01")), ZoneOffset.UTC)
        val full = expander.expand(series, window, testGuard())
        assertTrue(full.complete)
        assertEquals(2, full.items.count { it.span == DateRange(LocalDate.parse("2024-01-12"), LocalDate.parse("2024-01-13")) })
        for (steps in 0L..550L) {
            val result = expander.expand(series, window, testGuard(steps))
            assertTrue(result.items.all { it in full.items })
            if (result.complete) assertEquals(full.items, result.items)
            else assertEquals(setOf(StopReason.STEPS), result.reasons)
        }
        val april = series.id(dateSlot("2024-04-30"))
        assertEquals(ResolveResult.Indeterminate(StopReason.STEPS), expander.resolve(series, april, testGuard(100)))
        assertTrue(expander.resolve(series, april, testGuard()) is ResolveResult.Found)
        assertEquals(CountResult.Unknown(StopReason.STEPS), expander.count(series, 10, testGuard(100)))
        assertEquals(CountResult.AtLeast(2), expander.count(series, 2, testGuard(100)))
        assertEquals(CountResult.Exact(full.items.size.toLong()), expander.count(series, full.items.size.toLong(), testGuard()))
    }

    @Test
    fun partialOverrideScanDoesNotReturnTheCoveredInWindowBaseSlot() {
        val series = recurrenceFixture(
            "DTSTART;VALUE=DATE:20240101",
            "RDATE;VALUE=DATE:20240103",
            "END:VEVENT",
            "BEGIN:VEVENT",
            "UID:$EXPANDER_FIXTURE_UID",
            "RECURRENCE-ID;VALUE=DATE:20240101",
            "DTSTART;VALUE=DATE:20240102",
            "END:VEVENT",
            "BEGIN:VEVENT",
            "UID:$EXPANDER_FIXTURE_UID",
            "RECURRENCE-ID;VALUE=DATE:20240103",
            "DTSTART;VALUE=DATE:20240110",
        )
        val window = QueryWindow.forDates(
            DateRange(LocalDate.of(2024, 1, 1), LocalDate.of(2024, 1, 5)), ZoneOffset.UTC,
        )
        val coveredId = series.id(dateSlot("2024-01-03"))
        val base = expander.expand(series.copy(overrides = emptyMap()), window, testGuard())
        assertTrue(base.items.any { it.id == coveredId })

        val full = expander.expand(series, window, testGuard())
        assertTrue(full.complete)
        val confirmedOverride = full.items.single()
        assertEquals(series.id(dateSlot("2024-01-01")), confirmedOverride.id)
        assertTrue(confirmedOverride.isOverride)

        // One step to enter expansion, one to scan the first override, and one to add it.
        val partial = expander.expand(series, window, testGuard(3))
        assertEquals(Completeness.Partial(setOf(StopReason.STEPS)), partial.completeness)
        assertEquals(listOf(confirmedOverride), partial.items)
    }

    @Test
    fun invalidStepConversionsReportInvalidData() {
        assertEquals(StopReason.INVALID_DATA, evaluate({ it }) {
            testGuard().spend(-1)
            null
        })
        assertEquals(StopReason.INVALID_DATA, evaluate({ it }) {
            checkedStepProduct(Long.MAX_VALUE, 2)
            null
        })
    }

    @Test
    fun slotDomainOverflowIsPartialUnlessWindowOrRuleProvesTermination() {
        val lastDay = LocalDate.of(9999, 12, 31)
        val inDomain = QueryWindow.forDates(DateRange(lastDay, lastDay.plusDays(1)), ZoneOffset.UTC)
        val beyond = QueryWindow.forDates(DateRange(lastDay, lastDay.plusDays(2)), ZoneOffset.UTC)
        val series = recurrenceFixture("DTSTART;VALUE=DATE:99991231", "RRULE:FREQ=DAILY;COUNT=2")
        val complete = expander.expand(series, inDomain, testGuard())
        assertTrue(complete.complete)
        val partial = expander.expand(series, beyond, testGuard())
        assertEquals(setOf(StopReason.INVALID_DATA), partial.reasons)
        assertEquals(complete.items, partial.items)
        assertEquals(CountResult.Unknown(StopReason.INVALID_DATA), expander.count(series, 10, testGuard()))
        assertEquals(CountResult.AtLeast(1), expander.count(series, 1, testGuard()))

        val bounded = recurrenceFixture("DTSTART;VALUE=DATE:99991231", "RRULE:FREQ=DAILY;UNTIL=99991231")
        assertTrue(expander.expand(bounded, beyond, testGuard()).complete)
        assertEquals(CountResult.Exact(1), expander.count(bounded, 10, testGuard()))
        val timed = recurrenceFixture("DTSTART:99991231T235959Z", "RRULE:FREQ=SECONDLY;COUNT=2")
        val instantWindow = instantWindow("9999-12-31T23:59:59Z", "+10000-01-01T00:00:01Z")
        assertEquals(setOf(StopReason.INVALID_DATA), expander.expand(timed, instantWindow, testGuard()).reasons)
        assertEquals(CountResult.Unknown(StopReason.INVALID_DATA), expander.count(timed, 10, testGuard()))

        val floating = recurrenceFixture("DTSTART:99991231T000000", "RRULE:FREQ=DAILY;COUNT=2")
        assertEquals(setOf(StopReason.INVALID_DATA), expander.expand(floating, beyond, testGuard()).reasons)
        assertEquals(CountResult.Unknown(StopReason.INVALID_DATA), expander.count(floating, 10, testGuard()))
    }

    @Test
    fun minimumDateAndUtcInstantAreValidButEarlierUtcSourceIsInvalid() {
        val firstDay = LocalDate.of(1, 1, 1)
        val window = QueryWindow.forDates(DateRange(firstDay, firstDay.plusDays(2)), ZoneOffset.UTC)
        val weekly = recurrenceFixture("DTSTART;VALUE=DATE:00010101", "RRULE:FREQ=WEEKLY;WKST=SU;COUNT=2")
        val result = expander.expand(weekly, window, testGuard())
        assertTrue(result.complete)
        assertEquals(listOf(weekly.id(RecurrenceSlot.CivilDate(firstDay))), result.items.map { it.id })

        val valid = recurrenceFixture("DTSTART:00010101T000000Z", "RRULE:FREQ=SECONDLY;COUNT=1")
        val master = checkNotNull(valid.master)
        assertTrue(expander.resolve(valid, valid.id(instantSlot("0001-01-01T00:00:00Z")), testGuard()) is ResolveResult.Found)
        val parsed = checkNotNull(master.parsed)
        val invalid = valid.copy(master = master.copy(parsed = parsed.copy(
            dtStart = IcsDateTime("00010101T000000", tzid = "Etc/GMT-14"),
        )))
        val empty = QueryWindow.forDates(DateRange(firstDay, firstDay), ZoneOffset.UTC)
        for (query in listOf(window, empty)) {
            val result = expander.expand(invalid, query, testGuard())
            assertEquals(setOf(StopReason.INVALID_DATA), result.reasons)
            assertTrue(result.items.isEmpty())
        }
        assertEquals(ResolveResult.Indeterminate(StopReason.INVALID_DATA),
            expander.resolve(invalid, invalid.id(instantSlot("0001-01-01T00:00:00Z")), testGuard()))
        assertEquals(ResolveResult.Indeterminate(StopReason.INVALID_DATA),
            expander.resolve(invalid, OccurrenceId.Single(invalid.key), testGuard()))
        assertEquals(CountResult.Unknown(StopReason.INVALID_DATA), expander.count(invalid, 10, testGuard()))
    }

    @Test
    fun mathematicalPeriodicityCanBeProvedBeyondTheSlotDomain() {
        val series = recurrenceFixture("DTSTART;VALUE=DATE:99991231", "RRULE:FREQ=YEARLY;INTERVAL=2147483647")
        assertEquals(CountResult.Unbounded, expander.count(series, 10, testGuard()))
        val bounded = recurrenceFixture("DTSTART;VALUE=DATE:99991231", "RRULE:FREQ=YEARLY;INTERVAL=2147483647;COUNT=2")
        assertEquals(CountResult.Unknown(StopReason.INVALID_DATA), expander.count(bounded, 10, testGuard()))
    }

}
