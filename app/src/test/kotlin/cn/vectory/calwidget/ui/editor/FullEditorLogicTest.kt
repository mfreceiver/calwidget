package cn.vectory.calwidget.ui.editor

import cn.vectory.calwidget.core.ical.AlarmTrigger
import cn.vectory.calwidget.core.ical.ParsedValarm
import cn.vectory.calwidget.core.model.RecurrencePreset
import cn.vectory.calwidget.core.model.ReminderSpec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Duration
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId

class FullEditorLogicTest {
    private val startDate = LocalDate.of(2026, 11, 28)

    @Test
    fun `全天相对提醒准确回显当天0900与前一天2100`() {
        val sameDayNine = ParsedValarm("DISPLAY", AlarmTrigger.Relative(Duration.ofHours(9), relatedStart = true), null)
        val prevDayNinePm = ParsedValarm("DISPLAY", AlarmTrigger.Relative(Duration.ofHours(-3), relatedStart = true), null)
        val prevDayMidnight = ParsedValarm("DISPLAY", AlarmTrigger.Relative(Duration.ofDays(-1), relatedStart = true), null)
        val relatedEnd = ParsedValarm("DISPLAY", AlarmTrigger.Relative(Duration.ofHours(-3), relatedStart = false), null)

        assertEquals(ReminderSpec.AllDayAt(0, LocalTime.of(9, 0)), sameDayNine.toAllDayReminder(startDate))
        assertEquals(ReminderSpec.AllDayAt(-1, LocalTime.of(21, 0)), prevDayNinePm.toAllDayReminder(startDate))
        assertEquals(ReminderSpec.AllDayAt(-1, LocalTime.MIDNIGHT), prevDayMidnight.toAllDayReminder(startDate))
        assertNull(relatedEnd.toAllDayReminder(startDate))
    }

    @Test
    fun `全天绝对提醒按起始日计算天数偏移`() {
        val zone = ZoneId.systemDefault()
        val triggerInstant = startDate.minusDays(1).atTime(21, 0).atZone(zone).toInstant()
        val alarm = ParsedValarm("DISPLAY", AlarmTrigger.Absolute(triggerInstant, zone), null)

        assertEquals(ReminderSpec.AllDayAt(-1, LocalTime.of(21, 0)), alarm.toAllDayReminder(startDate))
    }

    @Test
    fun `重复次数与自定义提醒文本校验独立且不阻止全天模式保存`() {
        val base = FullEditorUiState(
            loading = false,
            title = "周会",
            calendarId = "work",
            startDate = startDate,
            endDate = startDate,
            preset = RecurrencePreset(RecurrencePreset.Freq.DAILY),
            end = RecurrenceEnd.COUNT,
            countText = "",
        )
        assertFalse(base.countValid)
        assertFalse(base.canSave)

        val validCount = base.copy(countText = "12", count = 12)
        assertTrue(validCount.countValid)
        assertTrue(validCount.canSave)

        val invalidCustomTimed = validCount.copy(customReminderSelected = true, customMinutesText = "")
        assertFalse(invalidCustomTimed.customReminderValid)
        assertFalse(invalidCustomTimed.canSave)

        val allDayIgnoresTimedCustom = invalidCustomTimed.copy(allDay = true)
        assertTrue(allDayIgnoresTimedCustom.customReminderValid)
        assertTrue(allDayIgnoresTimedCustom.canSave)
    }
}
