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
    fun `在结束时间上退格直接清空开始时间 重新输入后结束再次预填`() {
        val typed = type(QuickCreateUiState.initial(date, prefilled), 9, 3, 0)
        // 焦点在结束时间时退格：开始、结束一起清空，回到开始时间（这是唯一的清空方式）
        val cleared = typed.withKeypadBackspace()
        assertFalse(cleared.editingEnd)
        assertEquals("--:--", cleared.timeParser.maskText)
        assertEquals("--:--", cleared.endParser.maskText)
        assertEquals(QuickTimeInputParser.INCOMPLETE_MESSAGE, cleared.validationError())
        val again = type(cleared, 1, 4, 3, 0)
        assertEquals("14:30", again.timeParser.maskText)
        assertEquals("15:30", again.endParser.maskText)
        assertTrue(again.editingEnd)
    }

    @Test
    fun `结束时间上被忽略的数字不清空时间`() {
        val typed = type(QuickCreateUiState.initial(date, prefilled), 9, 3, 0) // 09:30 → 10:30，焦点在结束时间
        // 小时第二位按 9 非法（29 时）：解析器忽略，状态不变——不能当成退格而清空起止时间
        val invalid = typed.withKeypadInput(typed.endParser.onDigit(2)).withKeypadInput(typed.endParser.onDigit(2).onDigit(9))
        assertEquals("2", invalid.endParser.buffer)
        assertEquals("09:30", invalid.timeParser.maskText)
        assertTrue(invalid.editingEnd)
        // 结束时间已输满 4 位后再按数字：同样被忽略
        val full = listOf(1, 5, 0, 0).fold(typed.endParser) { p, d -> p.onDigit(d) }.let { typed.withKeypadInput(it) }
        assertEquals("15:00", full.endParser.maskText)
        assertEquals(full, full.withKeypadInput(full.endParser.onDigit(7)))
        assertEquals("09:30", full.timeParser.maskText)
    }

    @Test
    fun `手输的结束时间先逐位退格 删空后再退格才清空开始时间`() {
        val typed = type(QuickCreateUiState.initial(date, prefilled), 9, 3, 0)
        val end = listOf(1, 5, 0, 0).fold(typed.endParser) { p, d -> p.onDigit(d) }.let { typed.withKeypadInput(it) }
        var state = end
        for (expected in listOf("15:0-", "15:--", "1-:--", "--:--")) {
            state = state.withKeypadBackspace()
            assertEquals(expected, state.endParser.maskText)
            assertEquals("09:30", state.timeParser.maskText)
            assertTrue(state.editingEnd)
        }
        // 结束时间已空（仍在结束时间上）：再一次退格才清空开始时间
        state = state.withKeypadBackspace()
        assertFalse(state.editingEnd)
        assertEquals("--:--", state.timeParser.maskText)
        assertEquals("--:--", state.endParser.maskText)
        // 开始时间上的退格只删开始时间的末位
        val restarted = listOf(1, 4, 3, 0).fold(state.timeParser) { p, d -> p.onDigit(d) }.let { state.withKeypadInput(it) }
        assertEquals("14:30", restarted.timeParser.maskText)
        val partial = restarted.copy(editingEnd = false).withKeypadBackspace()
        assertEquals("14:3", partial.timeParser.displayText)
    }

    @Test
    fun `点回开始时间删成不完整时结束失效 补全后重新预填`() {
        val typed = type(QuickCreateUiState.initial(date, prefilled), 9, 3, 0)
        // 点开始时间字段回到开始时间（editingEnd = false），退格删成不完整：自动预填的结束失效（待补全）
        val partial = typed.copy(editingEnd = false).let { it.withKeypadInput(it.timeParser.onBackspace()) }
        assertEquals("09:3", partial.timeParser.displayText)
        assertTrue(partial.endParser.confirm() is QuickTimeInputParser.Confirm.Incomplete)
        assertEquals("--:--", partial.endParser.maskText)
        assertEquals(QuickTimeInputParser.INCOMPLETE_MESSAGE, partial.validationError())
        // 补全后结束时间按默认时长重新预填，焦点跳到结束时间
        val completed = partial.withKeypadInput(partial.timeParser.onDigit(0))
        assertEquals("10:30", completed.endParser.maskText)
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
