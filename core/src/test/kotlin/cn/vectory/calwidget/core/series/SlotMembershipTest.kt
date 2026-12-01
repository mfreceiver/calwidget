package cn.vectory.calwidget.core.series

import cn.vectory.calwidget.core.ical.IcsDateTime
import cn.vectory.calwidget.core.model.Event
import cn.vectory.calwidget.core.model.SyncStatus
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SlotMembershipTest {
    @Test
    fun baseProofAppliesSetPosBeforeStartAndHonorsUntil() {
        val series = recurrenceFixture(
            "DTSTART;VALUE=DATE:20240120",
            "RRULE:FREQ=MONTHLY;BYMONTHDAY=1,20;BYSETPOS=1;UNTIL=20240301",
            "RDATE;VALUE=DATE:20240601",
            "EXDATE;VALUE=DATE:20240301",
        )
        val contains = SlotMembership(testGuard())
        val base = BaseSeries(checkNotNull(series.master), series.systemZone, series.rdates, series.validatedRule())
        for (day in listOf("2024-01-20", "2024-02-01", "2024-03-01", "2024-06-01")) {
            assertEquals(day, BaseMembership.Present, contains.contains(base, dateSlot(day)))
        }
        for (day in listOf("2024-01-01", "2024-02-20", "2024-04-01")) {
            assertEquals(day, BaseMembership.Absent, contains.contains(base, dateSlot(day)))
        }
        assertEquals(ResolveResult.Absent, DefaultSeriesExpander().resolve(
            series, series.id(dateSlot("2024-03-01")), EXPANDER_FIXTURE_BUDGET,
        ))
    }

    @Test
    fun floatingReferenceExcludesMasterWallWithoutBaseProof() {
        val series = recurrenceFixture(
            "DTSTART;TZID=America/New_York:20240101T090000",
            "RRULE:FREQ=DAILY;COUNT=2",
            "RDATE:20240102T090000Z",
            "EXDATE:20240102T090000",
        )
        val masterWall = instantSlot("2024-01-02T14:00:00Z")
        val independentRdate = instantSlot("2024-01-02T09:00:00Z")
        val expander = DefaultSeriesExpander()
        assertEquals(setOf(masterWall), series.exclusions.slots)
        assertEquals(ResolveResult.Absent, expander.resolve(series, series.id(masterWall), EXPANDER_FIXTURE_BUDGET))
        assertTrue(expander.resolve(series, series.id(independentRdate), EXPANDER_FIXTURE_BUDGET) is ResolveResult.Found)
    }

    @Test
    fun foldRuleOnlyGeneratesFirstPassButExplicitRdateRetainsSecond() {
        val series = recurrenceFixture(
            "DTSTART:20241102T013000",
            "RRULE:FREQ=DAILY;COUNT=2",
            "RDATE:20241103T063000Z",
            zone = ZoneId.of("America/New_York"),
        )
        val base = BaseSeries(checkNotNull(series.master), series.systemZone, series.rdates, series.validatedRule())
        val proof = SlotMembership(testGuard())
        val second = instantSlot("2024-11-03T06:30:00Z")
        assertEquals(BaseMembership.Present, proof.contains(base, second))
        assertEquals(BaseMembership.Absent, proof.contains(base.copy(rdates = emptySet()), second))
        val window = instantWindow("2024-11-03T06:00:00Z", "2024-11-03T07:00:00Z")
        val expansion = DefaultSeriesExpander().expand(series, window, EXPANDER_FIXTURE_BUDGET)
        assertTrue(expansion.complete)
        assertEquals(listOf(series.id(second)), expansion.items.map { it.id })

        val absolute = recurrenceFixture(
            "DTSTART;TZID=America/New_York:20241102T013000",
            "RRULE:FREQ=DAILY;UNTIL=20241103T063000Z",
        )
        assertEquals(ResolveResult.Absent, DefaultSeriesExpander().resolve(absolute, absolute.id(second), EXPANDER_FIXTURE_BUDGET))
        assertEquals(CountResult.Exact(2), DefaultSeriesExpander().count(absolute, 10, EXPANDER_FIXTURE_BUDGET))
    }

    @Test
    fun leapSecondUntilIsInclusive() {
        val leap = recurrenceFixture("DTSTART:20161231T235958Z", "RRULE:FREQ=SECONDLY;UNTIL=20161231T235960Z")
        assertEquals(CountResult.Exact(2), DefaultSeriesExpander().count(leap, 10, EXPANDER_FIXTURE_BUDGET))
    }

    @Test
    fun manualSeriesValidatesBeforeEmittingOrTakingShortcuts() {
        val expander = DefaultSeriesExpander()
        val valid = recurrenceFixture(
            "DTSTART:20240101T090000Z",
            "RRULE:FREQ=DAILY;COUNT=2",
            "RDATE:20240103T090000Z",
            "END:VEVENT",
            "BEGIN:VEVENT",
            "UID:$EXPANDER_FIXTURE_UID",
            "RECURRENCE-ID:20240102T090000Z",
            "DTSTART:20240102T100000Z",
        )
        val master = checkNotNull(valid.master)
        val window = instantWindow("2024-01-01T00:00:00Z", "2024-01-04T00:00:00Z")
        val empty = instantWindow("2024-01-01T00:00:00Z", "2024-01-01T00:00:00Z")
        val start = instantSlot("2024-01-01T09:00:00Z")
        val badRules = listOf("BYHOUR=10", "BYMINUTE=30", "BYSECOND=15", "COUNT=2;UNTIL=20240105")
            .map { it to StopReason.UNSUPPORTED } + ("INTERVAL=0" to StopReason.INVALID_DATA)
        for ((parts, reason) in badRules) {
            val series = valid.copy(master = master.copy(parsed = checkNotNull(master.parsed).copy(rrule = "FREQ=DAILY;$parts")))
            for (query in listOf(window, empty)) {
                val actual = expander.expand(series, query, EXPANDER_FIXTURE_BUDGET)
                assertEquals(parts, Completeness.Partial(setOf(reason)), actual.completeness)
                assertEquals(setOf(reason), actual.reasons)
                assertTrue(actual.items.isEmpty())
            }
            for (slot in setOf(start) + series.rdates + series.overrides.keys) {
                assertEquals(ResolveResult.Indeterminate(reason), expander.resolve(series, series.id(slot), EXPANDER_FIXTURE_BUDGET))
            }
            assertEquals(CountResult.Unknown(reason), expander.count(series, 1, EXPANDER_FIXTURE_BUDGET))
        }
    }

    @Test
    fun manualSeriesRejectsRangeOnALosingComponentBeforeAnyShortcut() {
        val valid = recurrenceFixture(
            "DTSTART:20240101T090000Z",
            "RRULE:FREQ=DAILY;COUNT=2",
            "END:VEVENT",
            "BEGIN:VEVENT",
            "UID:$EXPANDER_FIXTURE_UID",
            "RECURRENCE-ID:20240102T090000Z",
            "SEQUENCE:2",
            "DTSTART:20240102T100000Z",
        )
        val (slot, winner) = valid.overrides.entries.single()
        val loser = winner.copy(ref = winner.ref.copy(index = 2), sequence = 1, ridRange = "THISANDFUTURE")
        val series = valid.copy(components = valid.components + loser)
        val expander = DefaultSeriesExpander()
        val budget = ExpansionBudget(0, 0)
        for (end in listOf("2024-01-01T00:00:00Z", "2024-01-04T00:00:00Z")) {
            val window = instantWindow("2024-01-01T00:00:00Z", end)
            val result = expander.expand(series, window, budget)
            assertEquals(Completeness.Partial(setOf(StopReason.UNSUPPORTED)), result.completeness)
            assertTrue(result.items.isEmpty())
        }
        assertEquals(ResolveResult.Indeterminate(StopReason.UNSUPPORTED), expander.resolve(series, series.id(slot), budget))
        assertEquals(CountResult.Unknown(StopReason.UNSUPPORTED), expander.count(series, 1, budget))
    }

    @Test
    fun manualSeriesRejectsMalformedOverrideStartEvenWhenExcluded() {
        val valid = recurrenceFixture(
            "DTSTART:20240101T090000Z",
            "RRULE:FREQ=DAILY;COUNT=2",
            "EXDATE:20240102T090000Z",
            "END:VEVENT",
            "BEGIN:VEVENT",
            "UID:$EXPANDER_FIXTURE_UID",
            "RECURRENCE-ID:20240102T090000Z",
            "DTSTART:20240102T100000Z",
        )
        val (slot, winner) = valid.overrides.entries.single()
        val invalid = winner.copy(parsed = checkNotNull(winner.parsed).copy(dtStart = IcsDateTime("20240102T1x0000")))
        val series = valid.copy(overrides = mapOf(slot to invalid))
        val expander = DefaultSeriesExpander()
        val budget = ExpansionBudget(0, 0)
        val window = instantWindow("2024-01-01T00:00:00Z", "2024-01-01T00:00:00Z")
        assertEquals(setOf(StopReason.INVALID_DATA), expander.expand(series, window, budget).reasons)
        assertEquals(ResolveResult.Indeterminate(StopReason.INVALID_DATA), expander.resolve(series, series.id(slot), budget))
        assertEquals(CountResult.Unknown(StopReason.INVALID_DATA), expander.count(series, 1, budget))
    }

    @Test
    fun emptyUnboundedRuleHasOnlyItsExplicitStart() {
        val series = recurrenceFixture("DTSTART;VALUE=DATE:20240131", "RRULE:FREQ=MONTHLY;BYMONTH=2;BYMONTHDAY=31")
        assertEquals(CountResult.Exact(1), DefaultSeriesExpander().count(series, 10, EXPANDER_FIXTURE_BUDGET))
        val infinite = recurrenceFixture("DTSTART;VALUE=DATE:20240131", "RRULE:FREQ=MONTHLY;BYMONTHDAY=31")
        assertEquals(CountResult.Unbounded, DefaultSeriesExpander().count(infinite, 1, EXPANDER_FIXTURE_BUDGET))
        val unreachableMonth = recurrenceFixture("DTSTART;VALUE=DATE:20240131", "RRULE:FREQ=MONTHLY;INTERVAL=12;BYMONTH=2")
        assertEquals(CountResult.Exact(1), DefaultSeriesExpander().count(unreachableMonth, 10, EXPANDER_FIXTURE_BUDGET))
    }
}

internal val EXPANDER_FIXTURE_BUDGET = ExpansionBudget(1_000_000L, 5000L)
internal const val EXPANDER_FIXTURE_UID = "recurrence"

internal fun testGuard(steps: Long = EXPANDER_FIXTURE_BUDGET.maxSteps) =
    BudgetGuard(ExpansionBudget(steps, EXPANDER_FIXTURE_BUDGET.maxCpuMillis)) { 0L }

private fun recurrenceEvent(vararg lines: String) = Event(
    id = "master", calendarId = "calendar", uid = EXPANDER_FIXTURE_UID, remoteHref = "/calendar/master.ics",
    icalendarData = (listOf("BEGIN:VCALENDAR", "VERSION:2.0", "BEGIN:VEVENT", "UID:$EXPANDER_FIXTURE_UID") +
        lines + listOf("END:VEVENT", "END:VCALENDAR", "")).joinToString("\r\n"),
    etag = null, summary = "", description = null, location = null, isAllDay = false,
    startEpochMs = 0, endEpochMs = 0, allDayStartDate = null, allDayEndDateExcl = null,
    timezoneId = null, isFloating = false, rrule = null, recurrenceId = null, reminderMinutes = null,
    syncStatus = SyncStatus.CLEAN, conflictRemoteIcs = null, conflictRemoteEtag = null, conflictRemoteDeleted = false,
    lastError = null, deletedAtMs = null, createdAtMs = 0, updatedAtMs = 0,
)

internal fun recurrenceFixture(vararg lines: String, zone: ZoneId = ZoneOffset.UTC): ResolvedSeries {
    val result = SeriesAssembler().assemble(listOf(recurrenceEvent(*lines)), zone)
    return (result.values.single() as SeriesAssembly.Ready).series
}

internal fun instantWindow(first: String, end: String): QueryWindow {
    val empty = LocalDate.ofEpochDay(0)
    return QueryWindow(DateRange(empty, empty), InstantRange(Instant.parse(first), Instant.parse(end)))
}

internal fun instantSlot(at: String) = RecurrenceSlot.ExactInstant(Instant.parse(at))
internal fun dateSlot(day: String) = RecurrenceSlot.CivilDate(LocalDate.parse(day))
internal fun ResolvedSeries.id(slot: RecurrenceSlot) = OccurrenceId.Recurring(key, slot)
