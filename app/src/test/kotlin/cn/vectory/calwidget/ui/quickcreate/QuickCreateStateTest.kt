package cn.vectory.calwidget.ui.quickcreate

import cn.vectory.calwidget.core.domain.AllDayDurationOption
import cn.vectory.calwidget.core.domain.QuickDurationOption
import cn.vectory.calwidget.core.domain.QuickTimeInputParser
import java.time.LocalDate
import java.time.LocalTime
import androidx.compose.ui.unit.dp
import java.time.ZoneId
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class QuickCreateStateTest {
    private val date = LocalDate.of(2026, 11, 29)
    private val prefilled = LocalTime.of(14, 30)

    @Test
    fun presetTimeStartsWithKeypadAndPreservesTime() {
        val start = quickCreateStart(date.atTime(8, 0).atZone(ZoneId.systemDefault()), date, prefilled)
        val state = QuickCreateUiState.initial(start.toLocalDate(), start.toLocalTime())
        assertTrue(state.keypadActive)
        assertEquals("14:30", state.timeParser.displayText)
        assertEquals(prefilled, state.confirmedInput()?.time)
        assertEquals(state, state.withKeypadInput(state.timeParser.onBackspace()))

        val entered = state.withKeypadInput(state.timeParser.onDigit(9))
        assertEquals("09", entered.timeParser.displayText)
        assertNull(entered.confirmedInput())
        assertEquals(prefilled, entered.withKeypadInput(entered.timeParser.onClear()).confirmedInput()?.time)
    }

    @Test
    fun fabAndWidgetPlusStartWithKeypad() {
        val defaultStart = quickCreateStart(date.atTime(8, 5).atZone(ZoneId.systemDefault()), date, null)
        val state = QuickCreateUiState.initial(defaultStart.toLocalDate(), defaultStart.toLocalTime())
        assertTrue(state.keypadActive)
        assertEquals(LocalTime.of(8, 30), state.confirmedInput()?.time)
    }

    @Test
    fun keypadUpdatesTimeOnlyWhenInputIsCompleteOrCleared() {
        val state = QuickCreateUiState.initial(date, prefilled).copy(error = "先前的错误")
        val hour = state.withKeypadInput(state.timeParser.onDigit(9))
        val partial = hour.withKeypadInput(hour.timeParser.onDigit(3))
        assertEquals("09:3", partial.timeParser.displayText)
        assertEquals(prefilled, partial.time)
        assertEquals(LocalTime.of(15, 30), partial.endDateTime.toLocalTime())
        assertNull(partial.error)
        assertTrue(partial.timeParser.confirm() is QuickTimeInputParser.Confirm.Incomplete)

        val complete = partial.withKeypadInput(partial.timeParser.onDigit(0))
        assertEquals(LocalTime.of(9, 30), complete.time)
        assertEquals(LocalTime.of(10, 30), complete.endDateTime.toLocalTime())

        // 输完开始时间后焦点在结束时间：第一次退格先回到开始时间，再退格才删开始时间的末位。
        val backToStart = complete.withKeypadInput(complete.activeParser.onBackspace())
        assertFalse(backToStart.editingEnd)
        val backspace = backToStart.withKeypadInput(backToStart.timeParser.onBackspace())
        assertEquals(LocalTime.of(9, 30), backspace.time)
        assertEquals("09:3", backspace.timeParser.displayText)
        val cleared = backspace.withKeypadInput(backspace.timeParser.onClear())
        assertEquals(prefilled, cleared.time)
        assertEquals("14:30", cleared.timeParser.displayText)
    }

    @Test
    fun blankTitleHandoffRetainsAllDaySelectionAndInclusiveEndDate() {
        val state = QuickCreateUiState.initial(date, prefilled).copy(
            allDay = true,
            allDayDuration = AllDayDurationOption.DAY_3,
            selectedCalendarId = "personal",
        )

        val pending = requireNotNull(state.handoff("session"))
        assertEquals("", pending.title)
        assertEquals("personal", pending.calendarId)
        assertEquals(date, pending.startDate)
        assertEquals(prefilled, pending.startTime)
        assertTrue(pending.allDay)
        assertEquals(date.plusDays(2), pending.endDate)
        assertEquals(LocalTime.of(15, 30), pending.endTime)
    }

    @Test
    fun blankTitleHandoffRetainsTimeEntryAndNextDayEnd() {
        val state = QuickCreateUiState.initial(date, prefilled).copy(defaultDuration = QuickDurationOption.HOUR_1_5)
        val parser = listOf(2, 3, 3, 0).fold(state.timeParser) { input, digit -> input.onDigit(digit) }
        val pending = requireNotNull(state.withKeypadInput(parser).handoff("session"))

        assertFalse(pending.allDay)
        assertEquals(date, pending.startDate)
        assertEquals(LocalTime.of(23, 30), pending.startTime)
        assertEquals(date.plusDays(1), pending.endDate)
        assertEquals(LocalTime.of(1, 0), pending.endTime)
    }

    @Test
    fun explicitTodayAfter2330DefaultsToTomorrowAtNine() {
        val now = date.atTime(23, 45).atZone(ZoneId.of("Asia/Taipei"))
        assertEquals(date.plusDays(1).atTime(9, 0).atZone(now.zone), quickCreateStart(now, date, null))
        assertEquals(date.atTime(23, 30).atZone(now.zone), quickCreateStart(now, date, LocalTime.of(23, 30)))
        assertEquals(date.plusDays(3).atTime(9, 0).atZone(now.zone), quickCreateStart(now, date.plusDays(3), null))
    }

    @Test
    fun repeatedArgumentsCreateDifferentSessions() {
        val first = QuickCreateRequest(date.toString(), "14:30", "work")
        val second = QuickCreateRequest(date.toString(), "14:30", "work")
        assertNotEquals(first.sessionId, second.sessionId)
    }

    @Test
    fun allDayRoundTripKeepsTimedDurationAndPartialInput() {
        val initial = QuickCreateUiState.initial(date, prefilled).copy(defaultDuration = QuickDurationOption.MIN_45)
        val partial = initial.withKeypadInput(initial.timeParser.onDigit(9).onDigit(3))
        val timed = partial.copy(allDay = true, allDayDuration = AllDayDurationOption.DAY_2).copy(allDay = false)
        assertEquals(QuickDurationOption.MIN_45, timed.defaultDuration)
        assertEquals("093", timed.timeParser.buffer)
        assertEquals(AllDayDurationOption.DAY_2, timed.allDayDuration)
    }

    @Test
    fun handoffUsesOnlyConfirmedTimeAndKeepsUnfinishedBuffer() {
        val initial = QuickCreateUiState.initial(date, prefilled)
        assertEquals(prefilled, initial.handoff("session")?.startTime)
        val partial = initial.withKeypadInput(initial.timeParser.onDigit(7).onDigit(3))
        assertNull(partial.handoff("session"))
        assertEquals("073", partial.timeParser.buffer)
        val complete = partial.withKeypadInput(partial.timeParser.onDigit(0))
        assertEquals(LocalTime.of(7, 30), complete.handoff("session")?.startTime)
        // 开始时间输完后焦点在结束时间：第一次退格先回到开始时间，再退格才删开始时间的末位。
        val backToStart = complete.withKeypadInput(complete.activeParser.onBackspace())
        assertFalse(backToStart.editingEnd)
        val backspace = backToStart.withKeypadInput(backToStart.timeParser.onBackspace())
        assertNull(backspace.handoff("session"))
        assertEquals("073", backspace.timeParser.buffer)
        val empty = (1..3).fold(backspace) { state, _ -> state.withKeypadInput(state.timeParser.onBackspace()) }
        assertTrue(empty.timeParser.editing)
        assertEquals("", empty.timeParser.buffer)
        assertNull(empty.handoff("session"))
        assertEquals(prefilled, empty.withKeypadInput(empty.timeParser.onClear()).handoff("session")?.startTime)
        val allDay = requireNotNull(partial.copy(allDay = true).handoff("session"))
        assertTrue(allDay.allDay)
        assertEquals(prefilled, allDay.startTime)
        assertNull(allDay.calendarId)
    }

    @Test
    fun compactKeyHeightUsesFullKeysOnlyWhenTheWholeKeypadFits() {
        // 横屏 640dp 宽抽屉实测可用高度约 315dp：标题 58 + 时间 48 + 5×4 行距 + 2×4 内边距 + 4×44 = 310dp，恰好放得下。
        assertEquals(310.dp, 58.dp + 48.dp + 4.dp * 5 + 4.dp * 2 + 44.dp * 4)
        assertEquals(44.dp, compactKeyHeight(315.dp))
        assertEquals(44.dp, compactKeyHeight(310.dp))
        assertEquals(40.dp, compactKeyHeight(309.dp))
        assertEquals(40.dp, compactKeyHeight(294.dp))
        assertEquals(188.dp, compactKeypadHeight(44.dp, 4.dp))
        assertEquals(172.dp, compactKeypadHeight(40.dp, 4.dp))
    }

    @Test
    fun `控件掩码文本定宽 逐位替换占位不撑开`() {
        val parser = QuickTimeInputParser(LocalTime.of(14, 30))
        // 未编辑态与预填时间一致
        assertEquals("14:30", parser.maskText)
        val masks = listOf(parser.onDigit(1), parser.onDigit(1).onDigit(2), parser.onDigit(1).onDigit(2).onDigit(4), parser.onDigit(1).onDigit(2).onDigit(4).onDigit(5))
            .map { it.maskText }
        assertEquals(listOf("1-:--", "12:--", "12:4-", "12:45"), masks)
        assertTrue(masks.all { it.length == 5 })
        // 一位数小时自动补前导零；删空后回到空掩码
        assertEquals("09:--", parser.onDigit(9).maskText)
        assertEquals("--:--", parser.onDigit(1).onBackspace().maskText)
    }
}
