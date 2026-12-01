package cn.vectory.calwidget.core.series

import cn.vectory.calwidget.core.series.oracle.ClosedOpen
import cn.vectory.calwidget.core.series.oracle.ExpectedOccurrence
import cn.vectory.calwidget.core.series.oracle.Fields
import cn.vectory.calwidget.core.series.oracle.OracleWindow
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Test

class RecurrenceGoldenTest {
    @Test
    fun staticVectorsMatchIntervalsIdentityAndProvenance() {
        val vectors = Json.decodeFromString<List<GoldenVector>>(resource("vectors.json"))
        for (vector in vectors) {
            val rows = vector.resources.map { id ->
                fixtureEvent(id, resource("${vector.name}-$id.ics"), detached = id != "master")
            }
            val window = OracleWindow(
                ClosedOpen(LocalDate.parse(vector.dates.first()), LocalDate.parse(vector.dates.last())),
                ClosedOpen(Instant.parse(vector.instants.first()), Instant.parse(vector.instants.last())),
            )
            for (zone in listOf(vector.zone) + vector.additionalZones) {
                for (resourceOrder in listOf(rows, rows.reversed()).distinct()) {
                    val context = "${vector.name} zone=$zone window=$window"
                    assertVector(vector, TestSeries(resourceOrder, ZoneId.of(zone)), window, context)
                }
            }
        }
    }

    private fun assertVector(vector: GoldenVector, series: TestSeries, window: OracleWindow, context: String) {
        val expected = vector.items.map(GoldenOccurrence::tuple)
        val actual = vector.partialScanStepLimit?.let { assertInterruptedScan(series, window, expected, it) }
            ?: series.expand(window)
        assertEquals(context, vector.complete, actual.complete)
        assertEquals(context, vector.expectedReasons, actual.reasons)
        assertEquals(context, expected.sortedBy { it.slot }, actual.items.map(ResolvedOccurrence::tuple).sortedBy { it.slot })
        for (occurrence in actual.items) {
            assertEquals(context, ResolveResult.Found(occurrence), series.resolve(occurrence.id))
        }
        for (slot in vector.absent) {
            assertEquals("$context absent=$slot", ResolveResult.Absent, series.resolve(series.id(slot)))
        }
        for (outside in vector.outsideWindow) {
            val result = series.resolve(series.id(outside.slot))
            assertEquals("$context outsideWindow=${outside.slot}", outside.tuple(),
                (result as? ResolveResult.Found)?.occurrence?.tuple())
        }
        vector.exactCount?.let { assertEquals(context, CountResult.Exact(it), series.count()) }
        if (vector.indeterminate.isNotEmpty()) {
            val reason = vector.expectedReasons.single()
            for (slot in vector.indeterminate) {
                assertEquals("$context indeterminate=$slot", ResolveResult.Indeterminate(reason), series.resolve(series.id(slot)))
            }
            assertEquals(context, CountResult.Unknown(reason), series.count())
        }
    }

    private fun resource(name: String): String =
        checkNotNull(javaClass.getResourceAsStream("/recurrence/0.7/$name")) { "Missing golden fixture $name" }
            .bufferedReader(Charsets.UTF_8).use { it.readText() }
}

@Serializable
private data class GoldenVector(
    val name: String,
    val zone: String,
    val resources: List<String>,
    val dates: List<String>,
    val instants: List<String>,
    val complete: Boolean,
    val reason: String? = null,
    val items: List<GoldenOccurrence>,
    val absent: List<String>,
    val reasons: Set<String>? = null,
    val outsideWindow: List<GoldenOccurrence> = emptyList(),
    val indeterminate: List<String> = emptyList(),
    val additionalZones: List<String> = emptyList(),
    val partialScanStepLimit: Long? = null,
    val exactCount: Long? = null,
) {
    val expectedReasons: Set<StopReason>
        get() = if (complete) emptySet()
            else (reasons ?: setOfNotNull(reason)).map(StopReason::valueOf).toSet()
}

@Serializable
private data class GoldenOccurrence(
    val slot: String,
    val start: String,
    val end: String,
    val owner: String,
    val master: String?,
    val summary: String,
    val location: String?,
    val description: String?,
    val alarms: List<String>,
) {
    fun tuple() = ExpectedOccurrence(slot, start, end, owner, master, Fields(summary, location, description, alarms))
}
