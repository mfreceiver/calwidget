package cn.vectory.calwidget.ui.calendar

import cn.vectory.calwidget.core.series.DateRange
import cn.vectory.calwidget.core.series.ExpansionBudget
import cn.vectory.calwidget.core.series.QueryWindow
import cn.vectory.calwidget.fixtures.OccurrenceStore
import cn.vectory.calwidget.fixtures.vevent
import java.time.LocalDate
import java.time.ZoneOffset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DisplayQueryScaleTest {
    @Test fun displayMatchesReminderAwareReadIncludingRecurringMasterOutsideWindow() {
        val sizes = if (System.getenv("CALW_SCALE_TEST") == "1") listOf(1_000, 10_000, 50_000) else listOf(1_000)
        val start = LocalDate.of(2026, 12, 21)
        val zone = ZoneOffset.UTC
        val window = QueryWindow.forDates(DateRange(start, start.plusDays(7)), zone)
        val budget = ExpansionBudget(5_000_000, 60_000)
        for (size in sizes) OccurrenceStore().use { store ->
            store.seedHistory(size)
            store.fired.markFired("fixture", 1L)
            store.insert("weekly", vevent("weekly", ":20250106T090000Z", "DTEND:20250106T100000Z", "RRULE:FREQ=WEEKLY"))
            val full = store.series.query(window, zone, budget)
            val display = store.series.queryDisplay(window, zone, budget)
            assertTrue(full.occurrences.complete)
            assertEquals(1, full.occurrences.items.size)
            assertEquals(full.occurrences, display.occurrences)
            assertEquals(1L, full.firedAtMs["fixture"])
            assertTrue(display.firedAtMs.isEmpty())
        }
    }
}
