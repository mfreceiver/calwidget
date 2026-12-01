package cn.vectory.calwidget.reminder

import cn.vectory.calwidget.core.domain.ReminderPlanner
import cn.vectory.calwidget.core.series.AlarmSpec
import cn.vectory.calwidget.core.series.DateRange
import cn.vectory.calwidget.core.series.DisplayAlarm
import cn.vectory.calwidget.core.series.InstantRange
import cn.vectory.calwidget.core.series.QueryWindow
import cn.vectory.calwidget.data.OCCURRENCE_READ_BUDGET
import cn.vectory.calwidget.fixtures.OccurrenceStore
import cn.vectory.calwidget.fixtures.occurrence
import cn.vectory.calwidget.fixtures.vevent
import org.junit.Assert.*
import org.junit.Test
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset

class AlarmTriggerTest {
    private val date = LocalDate.parse("2026-03-08")
    private val ny = ZoneId.of("America/New_York")
    private val allDay = occurrence("all-day", DateRange(date, date.plusDays(1)))

    @Test
    fun positiveAllDayOffsetKeepsWallClockAcrossDst() {
        assertEquals(Instant.parse("2026-03-08T13:00:00Z"),
            ReminderPlanner.triggerAt(allDay, DisplayAlarm(0, AlarmSpec.Relative(Duration.ofHours(9))), ny))
    }

    @Test
    fun negativeAllDayOffsetKeepsPreviousDayClock() {
        assertEquals(Instant.parse("2026-03-07T14:00:00Z"),
            ReminderPlanner.triggerAt(allDay, DisplayAlarm(0, AlarmSpec.Relative(Duration.ofHours(-15))), ny))
    }

    @Test
    fun positiveTimedOffsetStaysUnsupported() {
        val at = Instant.parse("2026-03-08T10:00:00Z")
        assertNull(ReminderPlanner.triggerAt(occurrence("timed", InstantRange(at, at.plusSeconds(60))),
            DisplayAlarm(0, AlarmSpec.Relative(Duration.ofHours(9))), ny))
    }

    @Test
    fun relativeToEndIsIgnored() = OccurrenceStore().use { store ->
        store.insert("end", vevent("end", ";VALUE=DATE:20260308", displayAlarm("-PT15M", ";RELATED=END")))
        val window = QueryWindow.forDates(DateRange(date, date.plusDays(1)), ZoneOffset.UTC)
        assertTrue(store.series.query(window, ZoneOffset.UTC, OCCURRENCE_READ_BUDGET).occurrences.items.single().effective.alarms.isEmpty())
    }
}
