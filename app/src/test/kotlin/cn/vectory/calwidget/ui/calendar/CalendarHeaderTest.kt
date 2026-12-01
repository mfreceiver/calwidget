package cn.vectory.calwidget.ui.calendar

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate

class CalendarHeaderTest {
    @Test
    fun monthShowsYearAndMonthWithoutSubtitle() {
        val date = LocalDate.of(2026, 11, 28)

        assertEquals("2026年11月" to "", topBarTitle(CalendarViewMode.MONTH, date))
    }

    @Test
    fun weekShowsTheIsoWeekOfTheMiddleDate() {
        val monday = LocalDate.of(2026, 11, 23)
        val dates = List(7) { monday.plusDays(it.toLong()) }

        assertEquals("2026年11月" to "第48周", topBarTitle(CalendarViewMode.WEEK, monday))
    }

    @Test
    fun crossMonthWeekUsesTheMonthOfTheMiddleDate() {
        val monday = LocalDate.of(2026, 11, 30)
        val dates = List(7) { monday.plusDays(it.toLong()) }

        assertEquals("2026年12月" to "第49周", topBarTitle(CalendarViewMode.WEEK, monday))
    }

    @Test
    fun weekCrossingNewYearUsesIsoWeekNumber() {
        val sunday = LocalDate.of(2025, 12, 28)
        val dates = List(7) { sunday.plusDays(it.toLong()) }

        assertEquals("2025年12月" to "第1周", topBarTitle(CalendarViewMode.WEEK, sunday))
    }

    @Test
    fun yearPickerUsesTheSameReferenceAsTheTitleForACrossYearWeek() {
        val monday = LocalDate.of(2024, 12, 30)
        val week = CalendarUiState(mode = CalendarViewMode.WEEK, anchorDate = monday)

        assertEquals(LocalDate.of(2025, 1, 2), titleReferenceDate(week.mode, week.anchorDate))
        assertEquals("2025年1月" to "第1周", topBarTitle(week.mode, week.anchorDate))
        assertEquals(2025, week.openingYearPicker().yearPickerYear)
    }

    @Test
    fun listShowsTheReadingDatesYearAndMonthWithoutSubtitle() {
        assertEquals("2026年11月" to "", topBarTitle(CalendarViewMode.LIST, LocalDate.of(2026, 11, 28)))
        assertEquals("2027年1月" to "", topBarTitle(CalendarViewMode.LIST, LocalDate.of(2027, 1, 1)))
    }

    @Test
    fun returnToTodayAppearsOnlyWhenTodayIsOutsideTheVisibleDates() {
        val today = LocalDate.of(2026, 11, 28)
        assertFalse(shouldShowReturnToToday(LocalDate.of(2026, 10, 26)..LocalDate.of(2026, 12, 6), today))
        // 月视图严格一屏：今天所在月页里今天必然可见，选中的是不是今天无关。
        assertTrue(shouldShowReturnToToday(LocalDate.of(2026, 11, 30)..LocalDate.of(2027, 1, 10), today))
        // 月页止于 2063-12：末页网格里能显示下一年（翻不到）的今天时，不再显示「今」。
        val nextYearToday = LocalDate.of(2064, 1, 3)
        assertFalse(shouldShowReturnToToday(LocalDate.of(2063, 11, 30)..LocalDate.of(2064, 1, 6), nextYearToday))
        // 周视图整周都在页内。
        val week = List(7) { LocalDate.of(2026, 11, 23).plusDays(it.toLong()) }
        assertFalse(shouldShowReturnToToday(week.first()..week.last(), today))
        assertTrue(shouldShowReturnToToday(week.first().plusWeeks(1)..week.last().plusWeeks(1), today))
        // 列表：今天只要在可见范围内（哪怕不是第一个可见日期）就不显示。
        assertFalse(shouldShowReturnToToday(LocalDate.of(2026, 11, 26)..today.plusDays(2), today))
        assertTrue(shouldShowReturnToToday(today.plusDays(1)..today.plusDays(4), today))
    }

    @Test
    fun layoutUsesMeasuredWidthsToDegradeAndStacksOnlyWhenIconWouldNotFit() {
        assertEquals(TopBarFit(false, SyncLabelFit.FULL), chooseTopBarFit(340f, 100f, 116f, 102f, 68f))
        assertEquals(TopBarFit(false, SyncLabelFit.SHORT), chooseTopBarFit(290f, 100f, 116f, 102f, 68f))
        assertEquals(TopBarFit(false, SyncLabelFit.ICON), chooseTopBarFit(264f, 100f, 116f, 102f, 68f))
        assertEquals(TopBarFit(true, SyncLabelFit.FULL), chooseTopBarFit(336f, 206f, 130f, 144f, 92f))
    }
}
