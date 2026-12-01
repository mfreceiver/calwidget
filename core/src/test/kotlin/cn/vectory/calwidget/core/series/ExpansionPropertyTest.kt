package cn.vectory.calwidget.core.series

import cn.vectory.calwidget.core.ical.DefaultIcsEditor
import cn.vectory.calwidget.core.model.Event
import cn.vectory.calwidget.core.model.SyncStatus
import cn.vectory.calwidget.core.series.oracle.ClosedOpen
import cn.vectory.calwidget.core.series.oracle.ExpectedOccurrence
import cn.vectory.calwidget.core.series.oracle.Fields
import cn.vectory.calwidget.core.series.oracle.OracleWindow
import cn.vectory.calwidget.core.series.oracle.SAMPLE_SEED
import cn.vectory.calwidget.core.series.oracle.Sample
import cn.vectory.calwidget.core.series.oracle.absoluteDateFold
import cn.vectory.calwidget.core.series.oracle.absoluteDateGap
import cn.vectory.calwidget.core.series.oracle.allDayMixedReferences
import cn.vectory.calwidget.core.series.oracle.enumerate
import cn.vectory.calwidget.core.series.oracle.fixtureHref
import cn.vectory.calwidget.core.series.oracle.floatingDateReference
import cn.vectory.calwidget.core.series.oracle.interruptedOverrides
import cn.vectory.calwidget.core.series.oracle.ics
import cn.vectory.calwidget.core.series.oracle.losingRange
import cn.vectory.calwidget.core.series.oracle.masterOnly
import cn.vectory.calwidget.core.series.oracle.samples
import cn.vectory.calwidget.core.series.oracle.slot
import cn.vectory.calwidget.core.series.oracle.winningCancelledSlots
import cn.vectory.calwidget.core.storage.AccountRepository
import cn.vectory.calwidget.core.storage.CalendarRepository
import cn.vectory.calwidget.core.storage.DefaultSeriesRepository
import cn.vectory.calwidget.core.storage.EventRepository
import cn.vectory.calwidget.core.storage.account
import cn.vectory.calwidget.core.storage.calendar
import cn.vectory.calwidget.core.storage.openInMemorySchema
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ExpansionPropertyTest {
    private val juneWindow = OracleWindow(
        ClosedOpen(LocalDate.parse("2024-06-01"), LocalDate.parse("2024-06-05")),
        ClosedOpen(Instant.parse("2024-06-01T00:00:00Z"), Instant.parse("2024-06-05T00:00:00Z")),
    )

    @Test
    fun windowHomomorphismResolveAndSourcePermutationAcross5000Samples() {
        samples(5000).forEachIndexed { index, fixture ->
            fixture.checking(index) { sample ->
                val shuffle = Random(SAMPLE_SEED xor index)
                val series = TestSeries(sample)
                val wide = series.expand(sample.wide)
                assertEquals(Completeness.Complete, wide.completeness)
                val wideTuples = wide.items.map(ResolvedOccurrence::tuple)
                assertEquals(wideTuples.size, wideTuples.map { it.slot }.toSet().size)
                assertEquals(wide.items.map { it.id }.sortedWith(OccurrenceIdOrder), wide.items.map { it.id })

                val left = series.expand(sample.left)
                val right = series.expand(sample.right)
                assertEquals(Completeness.Complete, left.completeness)
                assertEquals(Completeness.Complete, right.completeness)
                assertEquals(wideTuples.filter { it.intersects(sample.left) }, left.items.map(ResolvedOccurrence::tuple))
                assertEquals(wideTuples.filter { it.intersects(sample.right) }, right.items.map(ResolvedOccurrence::tuple))
                assertEquals(
                    wideTuples.filter { it.intersects(sample.left) || it.intersects(sample.right) }.toSet(),
                    (left.items + right.items).map(ResolvedOccurrence::tuple).toSet(),
                )

                val rearranged = sample.copy(resources = sample.resources.shuffled(shuffle),
                    dates = sample.dates.shuffled(shuffle), exclusions = sample.exclusions.shuffled(shuffle))
                val permuted = TestSeries(rearranged).expand(sample.wide)
                assertEquals(wide.completeness, permuted.completeness)
                assertEquals(wideTuples, permuted.items.map(ResolvedOccurrence::tuple))

                for (occurrence in wide.items) {
                    assertEquals(ResolveResult.Found(occurrence), series.resolve(occurrence.id))
                    val token = DefaultOccurrenceIdCodec.encode(occurrence.id)
                    assertEquals(occurrence.id, DefaultOccurrenceIdCodec.decode(token))
                }
                val absentSlots = sample.exclusions.map { it.slot(sample.zone) } + sample.winningCancelledSlots()
                if (series.recurring) for (slot in absentSlots.toSet()) {
                    assertEquals(ResolveResult.Absent, series.resolve(series.id(slot)))
                }

                val short = series.expand(sample.wide, ExpansionBudget(1, TEST_BUDGET.maxCpuMillis))
                assertTrue(short.items.all { it in wide.items })
                if (short.complete) assertEquals(wide.items, short.items)
            }
        }
    }

    @Test
    fun floatingDateExdateUsesWallDayAndSystemZoneInstantDay() {
        val ics = """
            BEGIN:VEVENT
            UID:oracle
            DTSTART:20240601T090000
            DURATION:PT1H
            RDATE:20240602T090000,20240603T090000
            RDATE:20240602T020000Z,20240603T020000Z
            EXDATE;VALUE=DATE:20240602
            END:VEVENT
        """
        val utc = "UTC"
        val losAngeles = "America/Los_Angeles"
        for (zone in listOf(utc, losAngeles)) {
            val series = fixtureSeries(ics, zone)
            // 02:00Z falls at 19:00 on the previous day in Los Angeles.
            val excludedInstant = if (zone == utc) "2024-06-02T02:00:00Z" else "2024-06-03T02:00:00Z"
            val retainedInstant = if (zone == utc) "2024-06-03T02:00:00Z" else "2024-06-02T02:00:00Z"
            val retainedHour = if (zone == utc) "09" else "16"
            val expected = mapOf(
                series.id("w:2024-06-01T09:00") to Instant.parse("2024-06-01T${retainedHour}:00:00Z"),
                series.id("w:2024-06-03T09:00") to Instant.parse("2024-06-03T${retainedHour}:00:00Z"),
                series.id("i:$retainedInstant") to Instant.parse(retainedInstant),
            )
            val expanded = series.expand(juneWindow)
            assertEquals(zone, Completeness.Complete, expanded.completeness)
            assertEquals(zone, expected.size, expanded.items.size)
            assertEquals(zone, expected.mapValues { (_, start) -> InstantRange(start, start.plus(Duration.ofHours(1))) },
                expanded.items.associate { it.id to it.span })
            for (occurrence in expanded.items) {
                assertEquals(zone, ResolveResult.Found(occurrence), series.resolve(occurrence.id))
            }
            assertEquals(zone, ResolveResult.Absent, series.resolve(series.id("w:2024-06-02T09:00")))
            assertEquals(zone, ResolveResult.Absent, series.resolve(series.id("i:$excludedInstant")))
            assertEquals(zone, CountResult.Exact(3), series.count())
        }
    }

    @Test
    fun unsupportedRangeMakesAllEntrypointsIndeterminateEvenWhenItsVersionLoses() {
        val reason = StopReason.UNSUPPORTED
        val partial = ExpansionResult<ResolvedOccurrence>(emptyList(), Completeness.Partial(setOf(reason)))
        for (sample in listOf(losingRange, losingRange.copy(resources = losingRange.resources.take(1)))) {
            val series = TestSeries(sample)
            val ids = listOf(series.id("d:2024-06-01"), series.id("d:2024-06-02"))
            assertEquals(partial, series.expand(juneWindow))
            assertEquals(CountResult.Unknown(reason), series.count())
            for (id in ids) {
                assertEquals(ResolveResult.Indeterminate(reason), series.resolve(id))
            }

            openInMemorySchema().use { db ->
                val url = "https://dav.example.com/calendar/"
                AccountRepository(db).upsert(account())
                CalendarRepository(db).upsert(calendar(FIXTURE_CALENDAR, url))
                val events = EventRepository(db, DefaultIcsEditor(), sample.zone)
                for (resource in sample.resources) {
                    events.upsertFromRemote(FIXTURE_CALENDAR, FIXTURE_UID, fixtureHref(resource.id), "1", resource.ics(sample))
                }
                val repository = DefaultSeriesRepository(db)
                assertEquals(partial, repository.query(juneWindow.queryWindow(), sample.zone, TEST_BUDGET).occurrences)
                for (id in ids) {
                    assertEquals(ResolveResult.Indeterminate(reason), repository.lookup(id, sample.zone, TEST_BUDGET).result)
                }
            }
        }
    }

    @Test
    fun allDayReferencesUseTheirOwnCalendarDatesInBothSystemZones() {
        val sample = allDayMixedReferences
        val expected = setOf("d:2011-12-29", "d:2011-12-31", "d:2024-06-01", "d:2024-06-02")
        for (zone in mixedReferenceZones) {
            val local = sample.copy(zone = zone)
            assertFiniteFixture(local.masterOnly(), expected, "d:2011-12-30")
            assertFiniteFixture(local, expected, "d:2011-12-30")
            assertFiniteFixture(local.copy(exclusions = local.dates), setOf("d:2011-12-29"),
                "d:2011-12-31", "d:2024-06-01", "d:2024-06-02")
        }
    }

    @Test
    fun absoluteDateReferencesUseNewYorkWallTimeThroughFoldAndGapInBothSystemZones() {
        val foldSlots = setOf("i:2024-01-01T06:30:45Z", "i:2024-11-03T05:30:45Z")
        val gapSlots = setOf("i:2024-01-01T07:30:45Z", "i:2024-03-10T07:30:45Z")
        for (zone in mixedReferenceZones) {
            val fold = absoluteDateFold.copy(zone = zone)
            assertFiniteFixture(fold.masterOnly(), foldSlots, "i:2024-11-03T06:30:45Z")
            assertFiniteFixture(fold, foldSlots, "i:2024-11-03T06:30:45Z")
            val gap = absoluteDateGap.copy(zone = zone)
            assertFiniteFixture(gap.masterOnly(), gapSlots, "i:2024-03-10T06:30:45Z")
            assertFiniteFixture(gap, gapSlots, "i:2024-03-10T06:30:45Z")
        }
    }

    @Test
    fun floatingDateReferencesKeepWallIdentityEvenAcrossTheDeviceGap() {
        val expected = setOf("w:2024-03-09T02:30:45", "w:2024-03-10T02:30:45")
        for (zone in mixedReferenceZones) {
            val local = floatingDateReference.copy(zone = zone)
            assertFiniteFixture(local.masterOnly(), expected, "w:2024-03-10T03:30:45")
            assertFiniteFixture(local, expected, "w:2024-03-10T04:00")
        }
    }

    @Test
    fun interruptedOverrideScanKeepsConfirmedInstancesWithoutLeakingShadowedBaseSlots() {
        val sample = interruptedOverrides
        val expected = enumerate(sample)
        val inWindow = expected.filter { it.intersects(sample.wide) }
        assertEquals(listOf("d:2024-06-01"), inWindow.map { it.slot })
        assertFiniteFixture(sample, setOf("d:2024-06-01", "d:2024-06-02", "d:2024-06-04",
            "d:2024-06-09", "d:2024-06-10", "d:2024-06-11", "d:2024-06-12"), "d:2024-06-03")
        assertInterruptedScan(TestSeries(sample), sample.wide, inWindow, maxSteps = 6)
    }

    private val mixedReferenceZones = listOf(ZoneId.of("UTC"), ZoneId.of("America/Los_Angeles"))

    private fun assertFiniteFixture(sample: Sample, slots: Set<String>, vararg absent: String) {
        val series = TestSeries(sample)
        val expected = enumerate(sample)
        val context = "${sample.zone} slots=$slots"
        assertEquals(context, slots, expected.map { it.slot }.toSet())
        val actual = series.expand(sample.wide)
        assertEquals(context, Completeness.Complete, actual.completeness)
        assertEquals(context, expected.filter { it.intersects(sample.wide) }.sortedBy { it.slot },
            actual.items.map(ResolvedOccurrence::tuple).sortedBy { it.slot })
        for (occurrence in expected) {
            val resolved = series.resolve(series.id(occurrence.slot))
            assertEquals(context, occurrence, (resolved as? ResolveResult.Found)?.occurrence?.tuple())
        }
        for (slot in absent) {
            assertEquals("$context absent=$slot", ResolveResult.Absent, series.resolve(series.id(slot)))
        }
        assertEquals(context, CountResult.Exact(expected.size.toLong()), series.count())
    }

    @Test
    fun standaloneExdateSuppressesSingle() {
        for (exdate in listOf("EXDATE:20240601T090000Z", "EXDATE;VALUE=DATE:20240601")) {
            val series = singleSeries(exdate)
            assertFalse(exdate, series.recurring)
            assertEquals(exdate, ExpansionResult<ResolvedOccurrence>(emptyList(), Completeness.Complete),
                series.expand(juneWindow))
            assertEquals(exdate, ResolveResult.Absent, series.resolve(series.id("s")))
            assertEquals(exdate, CountResult.Exact(0), series.count())
        }
    }

    @Test
    fun cancelledMasterSuppressesActiveOverride() {
        val series = cancelledSeries()
        assertTrue(series.recurring)
        assertEquals(ExpansionResult<ResolvedOccurrence>(emptyList(), Completeness.Complete), series.expand(juneWindow))
        assertEquals(ResolveResult.Absent, series.resolve(series.id("d:2024-06-02")))
        assertEquals(CountResult.Exact(0), series.count())
    }

    @Test
    fun zeroBudgetStopsActiveSeriesAtThePublicEntrypoints() {
        val series = singleSeries()
        val id = series.id("s")
        val occurrence = series.expand(juneWindow).items.single()
        assertEquals(id, occurrence.id)
        assertEquals(ResolveResult.Found(occurrence), series.resolve(id))
        assertEquals(CountResult.Exact(1), series.count())
        assertZeroBudgetStops(series, id)
    }

    @Test
    fun zeroBudgetStopsCancelledSeriesAtThePublicEntrypoints() {
        val series = cancelledSeries()
        assertZeroBudgetStops(series, series.id("d:2024-06-02"))
    }

    private fun assertZeroBudgetStops(series: TestSeries, id: OccurrenceId) {
        val emptyWindow = OracleWindow(
            ClosedOpen(juneWindow.dates.start, juneWindow.dates.start),
            ClosedOpen(juneWindow.instants.start, juneWindow.instants.start),
        )
        val cases = listOf(ExpansionBudget(0, 0) to StopReason.STEPS, ExpansionBudget(1, 0) to StopReason.CPU)
        for ((budget) in cases) {
            assertEquals(budget.toString(), ExpansionResult<ResolvedOccurrence>(emptyList(), Completeness.Complete),
                series.expand(emptyWindow, budget))
        }
        val expected = cases.associate { (budget, reason) ->
            budget to Triple(
                ExpansionResult<ResolvedOccurrence>(emptyList(), Completeness.Partial(setOf(reason))),
                ResolveResult.Indeterminate(reason),
                CountResult.Unknown(reason),
            )
        }
        val actual = cases.associate { (budget) ->
            budget to Triple(series.expand(juneWindow, budget), series.resolve(id, budget), series.count(budget))
        }
        assertEquals("(expand, resolve, count)", expected, actual)
    }

    private fun singleSeries(exdate: String = "") = fixtureSeries(
        """
            BEGIN:VEVENT
            UID:oracle
            DTSTART:20240601T090000Z
            DURATION:PT1H
            $exdate
            END:VEVENT
        """,
    )

    private fun cancelledSeries() = fixtureSeries(
        """
            BEGIN:VEVENT
            UID:oracle
            DTSTART;VALUE=DATE:20240601
            RRULE:FREQ=DAILY;COUNT=2
            STATUS:CANCELLED
            END:VEVENT
            BEGIN:VEVENT
            UID:oracle
            RECURRENCE-ID;VALUE=DATE:20240602
            DTSTART;VALUE=DATE:20240603
            SUMMARY:Active override
            END:VEVENT
        """,
    )

    private fun fixtureSeries(components: String, zone: String = "UTC"): TestSeries {
        val ics = listOf("BEGIN:VCALENDAR", "VERSION:2.0", "PRODID:-//CalWidget//Properties//EN",
            components.trimIndent(), "END:VCALENDAR").joinToString("\n", postfix = "\n")
        return TestSeries(listOf(fixtureEvent("master", ics)), ZoneId.of(zone))
    }
}

internal val TEST_BUDGET = ExpansionBudget(1_000_000L, 5000L)
internal const val FIXTURE_CALENDAR = "calendar"
internal const val FIXTURE_UID = "oracle"

internal fun fixtureEvent(id: String, ics: String, detached: Boolean = false) = Event(
    id = id, calendarId = FIXTURE_CALENDAR, uid = FIXTURE_UID, remoteHref = fixtureHref(id),
    etag = null, icalendarData = ics, summary = "", description = null, location = null,
    isAllDay = false, startEpochMs = 0, endEpochMs = 0, allDayStartDate = null, allDayEndDateExcl = null,
    timezoneId = null, isFloating = false, rrule = null, recurrenceId = "fixture".takeIf { detached },
    reminderMinutes = null, syncStatus = SyncStatus.CLEAN, conflictRemoteIcs = null, conflictRemoteEtag = null,
    conflictRemoteDeleted = false, lastError = null, deletedAtMs = null, createdAtMs = 0, updatedAtMs = 0,
)

private fun OracleWindow.queryWindow() =
    QueryWindow(DateRange(dates.start, dates.end), InstantRange(instants.start, instants.end))

internal fun assertInterruptedScan(
    series: TestSeries,
    window: OracleWindow,
    expected: List<ExpectedOccurrence>,
    maxSteps: Long,
): ExpansionResult<ResolvedOccurrence> {
    // The fixture has seven active overrides. At least one step is needed per scanned override.
    // Probe several budgets so a change in fixed setup cost cannot move the test out of the scan.
    var witness: ExpansionResult<ResolvedOccurrence>? = null
    for (steps in 1..maxSteps) {
        val actual = series.expand(window, ExpansionBudget(steps, TEST_BUDGET.maxCpuMillis))
        val tuples = actual.items.map(ResolvedOccurrence::tuple)
        assertEquals("steps=$steps", Completeness.Partial(setOf(StopReason.STEPS)), actual.completeness)
        assertTrue("steps=$steps emitted an unproven occurrence: $tuples", tuples.all { it in expected })
        if (tuples == expected) witness = actual
    }
    return checkNotNull(witness) { "No budget in 1..$maxSteps retained the confirmed occurrences: $expected" }
}

internal class TestSeries(rows: List<Event>, zone: ZoneId) {
    constructor(sample: Sample) : this(sample.resources.map {
        fixtureEvent(it.id, it.ics(sample), detached = it.components.all { c -> c.rid != null })
    }, sample.zone)

    private val key = SeriesKey(FIXTURE_CALENDAR, FIXTURE_UID)
    private val expander: SeriesExpander = DefaultSeriesExpander()
    private val series = SeriesAssembler().assemble(rows, zone).getValue(key)
    val recurring: Boolean get() = (series as? SeriesAssembly.Ready)?.series?.recurring == true
    fun id(slot: String): OccurrenceId {
        if (slot == "s") return OccurrenceId.Single(key)
        val value = slot.substring(2)
        val originalSlot = when (slot.first()) {
            'd' -> RecurrenceSlot.CivilDate(LocalDate.parse(value))
            'w' -> RecurrenceSlot.FloatingWall(LocalDateTime.parse(value))
            'i' -> RecurrenceSlot.ExactInstant(Instant.parse(value))
            else -> error("Unknown fixture slot: $slot")
        }
        return OccurrenceId.Recurring(key, originalSlot)
    }

    fun expand(window: OracleWindow, budget: ExpansionBudget = TEST_BUDGET): ExpansionResult<ResolvedOccurrence> =
        when (val assembly = series) {
            is SeriesAssembly.Ready -> expander.expand(assembly.series, window.queryWindow(), budget)
            is SeriesAssembly.Unavailable -> ExpansionResult(emptyList(), Completeness.Partial(setOf(assembly.reason)))
        }

    fun resolve(id: OccurrenceId, budget: ExpansionBudget = TEST_BUDGET): ResolveResult = when (val assembly = series) {
        is SeriesAssembly.Ready -> expander.resolve(assembly.series, id, budget)
        is SeriesAssembly.Unavailable -> ResolveResult.Indeterminate(assembly.reason)
    }

    fun count(budget: ExpansionBudget = TEST_BUDGET): CountResult = when (val assembly = series) {
        is SeriesAssembly.Ready -> expander.count(assembly.series, Long.MAX_VALUE, budget)
        is SeriesAssembly.Unavailable -> CountResult.Unknown(assembly.reason)
    }
}

internal fun ResolvedOccurrence.tuple(): ExpectedOccurrence {
    assertEquals(SeriesKey(FIXTURE_CALENDAR, FIXTURE_UID), id.seriesKey)
    val slot = when (val occurrenceId = id) {
        is OccurrenceId.Single -> "s"
        is OccurrenceId.Recurring -> when (val slot = occurrenceId.originalSlot) {
            is RecurrenceSlot.CivilDate -> "d:${slot.date}"
            is RecurrenceSlot.FloatingWall -> "w:${slot.wall}"
            is RecurrenceSlot.ExactInstant -> "i:${slot.at}"
        }
    }
    val endpoints = when (val range = span) {
        is DateRange -> range.start.toString() to range.endExcl.toString()
        is InstantRange -> range.start.toString() to range.endExcl.toString()
    }
    fun ComponentRef.label() = "${event.id}:$index"
    return ExpectedOccurrence(slot, endpoints.first, endpoints.second, owner.label(), master?.label(),
        Fields(effective.summary, effective.location, effective.description, effective.alarms.map {
            "${it.index}:" + when (val trigger = it.trigger) {
                is AlarmSpec.Absolute -> trigger.fireAt.toString()
                is AlarmSpec.Relative -> trigger.offset.toString()
            }
        }))
}

internal fun Sample.checking(index: Int, block: (Sample) -> Unit) {
    val original = runCatching { block(this) }.exceptionOrNull() ?: return
    if (original !is AssertionError && original !is RuntimeException) throw original

    fun witness(error: Throwable): StackTraceElement? =
        error.stackTrace.firstOrNull { it.fileName?.endsWith("Test.kt") == true }

    var reduced = this
    while (true) {
        reduced = reduced.withOneLessInput().firstOrNull { candidate ->
            val replay = runCatching { block(candidate) }.exceptionOrNull()
            replay?.javaClass == original.javaClass && witness(checkNotNull(replay)) == witness(original)
        } ?: break
    }
    throw AssertionError(reduced.diagnostic(index), original)
}

private fun Sample.withOneLessInput(): Sequence<Sample> = sequence {
    for ((resourceIndex, resource) in resources.withIndex()) {
        if (resource.components.all { it.rid != null }) {
            yield(copy(resources = resources.filterIndexed { i, _ -> i != resourceIndex }))
        }
        // Keep component zero and its source index. Removing later components can change
        // tie-breakers, so the failing assertion must still reproduce on each trial.
        for (componentIndex in 1 until resource.components.size) {
            val fewer = resource.copy(components = resource.components.filterIndexed { i, _ -> i != componentIndex })
            yield(copy(resources = resources.mapIndexed { i, row -> if (i == resourceIndex) fewer else row }))
        }
    }
    for (index in dates.indices) yield(copy(dates = dates.filterIndexed { i, _ -> i != index }))
    for (index in exclusions.indices) yield(copy(exclusions = exclusions.filterIndexed { i, _ -> i != index }))
    if (rule != null) yield(copy(rule = null))
}

internal fun Sample.diagnostic(index: Int) = buildString {
    appendLine("seed=$SAMPLE_SEED sample=$index zone=$zone horizon=$horizon")
    appendLine("wide=$wide left=$left right=$right")
    for (resource in resources) {
        appendLine("--- ${resource.id}.ics")
        append(resource.ics(this@diagnostic))
    }
}
