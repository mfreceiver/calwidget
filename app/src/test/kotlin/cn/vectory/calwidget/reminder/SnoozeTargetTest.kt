package cn.vectory.calwidget.reminder

import cn.vectory.calwidget.core.domain.AlarmId
import cn.vectory.calwidget.core.series.AlarmSpec
import cn.vectory.calwidget.core.series.OccurrenceId
import cn.vectory.calwidget.core.series.RecurrenceSlot
import cn.vectory.calwidget.core.series.SeriesKey
import org.junit.Assert.assertNotEquals
import org.junit.Test
import java.time.Duration
import java.time.Instant
import java.time.LocalDate

class SnoozeTargetTest {
    @Test
    fun sameInstantAllDayOccurrencesHaveDifferentAppointments() {
        val sameInstant = Instant.parse("2011-12-30T10:00:00Z")
        fun at(day: Int): AlarmAppointment {
            val id = OccurrenceId.Recurring(SeriesKey("cal", "e"), RecurrenceSlot.CivilDate(LocalDate.of(2011, 12, day)))
            return AlarmAppointment(AlarmId(id, 0, AlarmSpec.Relative(Duration.ZERO)), sameInstant)
        }
        assertNotEquals(at(29).firedKey, at(30).firedKey)
    }
}
