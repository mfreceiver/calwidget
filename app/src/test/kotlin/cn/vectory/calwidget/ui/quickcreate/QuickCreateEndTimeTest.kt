package cn.vectory.calwidget.ui.quickcreate

import cn.vectory.calwidget.core.domain.QuickDurationOption
import cn.vectory.calwidget.core.domain.QuickTimeInputParser
import cn.vectory.calwidget.core.model.ReminderSpec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.LocalTime

class QuickCreateEndTimeTest {
    private val date = LocalDate.of(2026, 11, 29)
    private val prefilled = LocalTime.of(14, 30)

    private fun type(state: QuickCreateUiState, vararg digits: Int) =
        digits.fold(state.activeParser) { p, d -> p.onDigit(d) }.let { state.withKeypadInput(it) }

    @Test
    fun `输完开始时间后结束时间按默认时长预填并跳到结束时间`() {
        val base = QuickCreateUiState.initial(date, prefilled, QuickDurationOption.HOUR_1_5)
        val typed = type(base, 9, 3, 0)
        assertEquals(LocalTime.of(9, 30), typed.time)
        assertTrue(typed.editingEnd)
        assertEquals("11:00", typed.endParser.displayText)
        assertNull(typed.validationError())
    }

    @Test
    fun `在结束时间上退格先回到开始时间再删开始时间`() {
        val typed = type(QuickCreateUiState.initial(date, prefilled), 9, 3, 0)
        val back = typed.withKeypadInput(typed.endParser.onBackspace())
        assertFalse(back.editingEnd)
        assertEquals("09:30", back.timeParser.displayText)
        // 开始被删成不完整：自动预填的结束时间失效（待补全）
        val partial = back.withKeypadInput(back.timeParser.onBackspace())
        assertEquals("09:3", partial.timeParser.displayText)
        assertTrue(partial.endParser.confirm() is QuickTimeInputParser.Confirm.Incomplete)
        assertEquals(QuickTimeInputParser.INCOMPLETE_MESSAGE, partial.validationError())
        // 补全后结束时间按默认时长重新预填，焦点跳到结束时间
        val completed = partial.withKeypadInput(partial.timeParser.onDigit(0))
        assertEquals("10:30", completed.endParser.displayText)
        assertTrue(completed.editingEnd)
    }

    @Test
    fun `结束时间可以直接输入 跨午夜按次日计算 相等则拒绝`() {
        val typed = type(QuickCreateUiState.initial(date, prefilled), 2, 3, 3, 0)
        val ended = type(typed, 0, 1, 0, 0)
        assertEquals(date.plusDays(1), ended.endDateTime.toLocalDate())
        assertEquals(LocalTime.of(1, 0), ended.handoff("s")?.endTime)
        val same = type(typed, 2, 3, 3, 0)
        assertEquals(END_ORDER_MESSAGE, same.validationError())
        assertNull(same.handoff("s"))
    }

    @Test
    fun `提醒随全天切换默认值并可草稿往返`() {
        val timed = QuickCreateUiState.initial(date, prefilled).copy(reminder = ReminderSpec.BeforeStart(15))
        // 切换全天时的默认值替换在 ViewModel.onAllDayChange 里（依赖仓库，仪器化用例覆盖）；这里覆盖文案与草稿编码。
        val allDay = timed.copy(reminder = ReminderSpec.AllDayAt(-1, LocalTime.of(21, 0)))
        assertEquals("前一天 21:00", reminderLabel(allDay.reminder, allDay = true))
        // 定时提醒只写提前量，不重复「提前」。
        assertEquals("15 分钟", reminderLabel(timed.reminder, allDay = false))
        assertEquals("1 小时", reminderLabel(ReminderSpec.BeforeStart(60), allDay = false))
        assertEquals("准时", reminderLabel(ReminderSpec.BeforeStart(0), allDay = false))
        assertEquals("不提醒", reminderLabel(null, allDay = true))
        assertNull(parseReminder(formatReminder(null)))
        assertEquals(timed.reminder, parseReminder(formatReminder(timed.reminder)))
        assertEquals(allDay.reminder, parseReminder(formatReminder(allDay.reminder)))
    }
}
