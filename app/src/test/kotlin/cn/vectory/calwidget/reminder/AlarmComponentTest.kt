package cn.vectory.calwidget.reminder

import cn.vectory.calwidget.core.domain.ReminderPlanner
import cn.vectory.calwidget.core.series.AlarmSpec
import cn.vectory.calwidget.core.series.DateRange
import cn.vectory.calwidget.core.series.QueryWindow
import cn.vectory.calwidget.data.OCCURRENCE_READ_BUDGET
import cn.vectory.calwidget.fixtures.OccurrenceStore
import cn.vectory.calwidget.fixtures.vevent
import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset

class AlarmComponentTest {
    @Test
    fun embeddedCrossTypeExceptionUsesItsOwnValarm() = OccurrenceStore().use { store ->
        store.insert("cross@test",
            vevent("cross@test", ":20260302T090000Z", "RRULE:FREQ=DAILY;COUNT=2", "SUMMARY:主事件"),
            vevent("cross@test", ";VALUE=DATE:20260302", "RECURRENCE-ID:20260302T090000Z", "SUMMARY:改到全天",
                displayAlarm("-PT15M")),
        )
        val now = Instant.parse("2026-03-01T22:00:00Z")
        val zone = ZoneOffset.UTC
        val dates = DateRange(LocalDate.parse("2026-03-01"), LocalDate.parse("2026-03-04"))
        val read = store.series.query(QueryWindow.forDates(dates, zone), zone, OCCURRENCE_READ_BUDGET)
        val alarm = ReminderPlanner.plan(now, zone, read).single()
        assertEquals(1, alarm.occurrence.owner.index)
        assertEquals("改到全天", alarm.occurrence.effective.summary)
        assertEquals(AlarmSpec.Relative(Duration.ofMinutes(-15)), alarm.id.trigger)
        assertEquals(Instant.parse("2026-03-01T23:45:00Z"), alarm.triggerAt)
    }
}

internal fun displayAlarm(trigger: String, parameters: String = ""): String =
    listOf("BEGIN:VALARM", "ACTION:DISPLAY", "TRIGGER$parameters:$trigger", "DESCRIPTION:提醒", "END:VALARM").joinToString("\r\n")
