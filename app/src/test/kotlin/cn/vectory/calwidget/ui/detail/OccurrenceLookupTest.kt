package cn.vectory.calwidget.ui.detail

import cn.vectory.calwidget.core.series.DateRange
import cn.vectory.calwidget.core.series.DefaultOccurrenceIdCodec
import cn.vectory.calwidget.core.series.OccurrenceId
import cn.vectory.calwidget.core.series.RecurrenceSlot
import cn.vectory.calwidget.core.series.ResolveResult
import cn.vectory.calwidget.core.series.SeriesKey
import cn.vectory.calwidget.core.storage.LegacyOccurrenceRef
import cn.vectory.calwidget.core.storage.LegacyResolveResult
import cn.vectory.calwidget.fixtures.OccurrenceStore
import cn.vectory.calwidget.fixtures.vevent
import org.junit.Assert.*
import org.junit.Test
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset

class OccurrenceLookupTest {
    private val utc = ZoneOffset.UTC

    @Test
    fun excludedSlotDoesNotFallBackToANeighbour() = OccurrenceStore().use { store ->
        store.insert("daily", vevent("daily", ":20261201T100000Z", "RRULE:FREQ=DAILY;COUNT=3", "EXDATE:20261202T100000Z"))
        fun result(raw: String) = readOccurrenceDetail(store.series, token("daily", Instant.parse(raw)), utc).result()
        assertEquals(ResolveResult.Absent, result("2026-12-02T10:00:00Z"))
        assertTrue(result("2026-12-01T10:00:00Z") is ResolveResult.Found)
        assertTrue(result("2026-12-03T10:00:00Z") is ResolveResult.Found)
    }

    @Test
    fun exactSlotResolvesAmidOverlappingFrequentInstances() = OccurrenceStore().use { store ->
        store.insert("fast", vevent("fast", ":20260204T230000Z", "DURATION:P2D", "RRULE:FREQ=SECONDLY;INTERVAL=7;COUNT=540"))
        val target = Instant.parse("2026-02-05T00:00:05Z")
        val request = token("fast", target)
        val found = readOccurrenceDetail(store.series, request, utc).result() as ResolveResult.Found
        assertEquals(DefaultOccurrenceIdCodec.decode(request.value), found.occurrence.id)
        assertEquals(ResolveResult.Absent, readOccurrenceDetail(store.series, token("fast", target.plusSeconds(1)), utc).result())
    }

    @Test
    fun distantCrossTypeOverrideUsesOriginalSlotAndValidatesLegacyTarget() = OccurrenceStore().use { store ->
        val original = Instant.parse("2026-03-02T10:00:00Z")
        val moved = LocalDate.parse("2024-12-31")
        val master = vevent("trip", ":20260302T100000Z", "RRULE:FREQ=DAILY;COUNT=2")
        val override = vevent("trip", ";VALUE=DATE:20241231", "RECURRENCE-ID:20260302T100000Z", "SUMMARY:改期")
        val row = store.insert("trip", master, override)
        val found = readOccurrenceDetail(store.series, token("trip", original), utc).result() as ResolveResult.Found
        assertEquals(DateRange(moved, moved.plusDays(1)), found.occurrence.span)
        val exact = LegacyOccurrenceRef(row.id, original.toEpochMilli(), targetEpochDay = moved.toEpochDay())
        assertEquals(found, readOccurrenceDetail(store.series, DetailTarget.Legacy(exact), utc).result())
        val wrong = exact.copy(targetEpochDay = moved.plusDays(1).toEpochDay())
        assertEquals(LegacyResolveResult.Expired, readOccurrenceDetail(store.series, DetailTarget.Legacy(wrong), utc))
    }

    @Test
    fun equalFinalStartsRequireAnOriginalSlotToDisambiguate() = OccurrenceStore().use { store ->
        val final = Instant.parse("2026-03-04T10:00:00Z")
        val row = store.insert(
            "same", vevent("same", ":20260301T100000Z", "RRULE:FREQ=DAILY;COUNT=2"),
            vevent("same", ":20260304T100000Z", "RECURRENCE-ID:20260301T100000Z"),
            vevent("same", ":20260304T100000Z", "RECURRENCE-ID:20260302T100000Z"),
        )
        val targetOnly = LegacyOccurrenceRef(row.id, final.toEpochMilli())
        assertEquals(LegacyResolveResult.Expired, readOccurrenceDetail(store.series, DetailTarget.Legacy(targetOnly), utc))
        val original = Instant.parse("2026-03-02T10:00:00Z")
        val both = targetOnly.copy(occurrenceStartMs = original.toEpochMilli(), targetStartMs = final.toEpochMilli())
        val found = readOccurrenceDetail(store.series, DetailTarget.Legacy(both), utc).result() as ResolveResult.Found
        assertEquals(DefaultOccurrenceIdCodec.decode(token("same", original).value), found.occurrence.id)
    }

    private fun token(uid: String, instant: Instant) = DetailTarget.Token(
        DefaultOccurrenceIdCodec.encode(OccurrenceId.Recurring(SeriesKey("cal", uid), RecurrenceSlot.ExactInstant(instant))),
    )

    private fun LegacyResolveResult.result() = (this as LegacyResolveResult.Found).detail.result
}
