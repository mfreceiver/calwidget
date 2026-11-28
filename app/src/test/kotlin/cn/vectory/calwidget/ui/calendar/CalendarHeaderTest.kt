package cn.vectory.calwidget.ui.calendar

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneId

class CalendarHeaderTest {
    @Test
    fun monthShowsYearAndMonthWithoutSubtitle() {
        val date = LocalDate.of(2026, 11, 28)

        assertEquals("2026年11月" to "", topBarTitle(CalendarViewMode.MONTH, listOf(date)))
    }

    @Test
    fun weekShowsTheIsoWeekOfTheMiddleDate() {
        val monday = LocalDate.of(2026, 11, 23)
        val dates = List(7) { monday.plusDays(it.toLong()) }

        assertEquals("2026年11月" to "第48周", topBarTitle(CalendarViewMode.WEEK, dates))
    }

    @Test
    fun crossMonthWeekUsesTheMonthOfTheMiddleDate() {
        val monday = LocalDate.of(2026, 11, 30)
        val dates = List(7) { monday.plusDays(it.toLong()) }

        assertEquals("2026年12月" to "第49周", topBarTitle(CalendarViewMode.WEEK, dates))
    }

    @Test
    fun crossMonthThreeDayWindowUsesTheFirstDatesMonthAndWeek() {
        val first = LocalDate.of(2026, 11, 29)
        val dates = List(3) { first.plusDays(it.toLong()) }

        assertEquals("2026年11月" to "第48周", topBarTitle(CalendarViewMode.THREE_DAY, dates))
    }

    @Test
    fun weekCrossingNewYearUsesIsoWeekNumber() {
        val sunday = LocalDate.of(2025, 12, 28)
        val dates = List(7) { sunday.plusDays(it.toLong()) }

        assertEquals("2025年12月" to "第1周", topBarTitle(CalendarViewMode.WEEK, dates))
    }

    @Test
    fun singleDayShowsTheFullDateAndWeekdayWhenLunarIsHidden() {
        val date = LocalDate.of(2026, 11, 28)

        assertEquals(
            "2026年11月28日" to "周六",
            topBarTitle(CalendarViewMode.DAY, listOf(date), showLunar = false, zone = ZoneId.of("Asia/Taipei")),
        )
    }

    @Test
    fun returnToTodayAppearsOnlyWhenTodayIsHiddenOrUnselected() {
        val today = LocalDate.of(2026, 11, 28)
        assertFalse(shouldShowReturnToToday(CalendarViewMode.MONTH, today.withDayOfMonth(1), today, listOf(today), today))
        assertTrue(shouldShowReturnToToday(CalendarViewMode.MONTH, today.withDayOfMonth(1), today.minusDays(1), listOf(today), today))
        assertTrue(shouldShowReturnToToday(CalendarViewMode.MONTH, today.plusMonths(1).withDayOfMonth(1), today, listOf(today), today))
        // 月页止于 2063-12：末页网格能显示并选中下一年（翻不到）的今天时，不再显示「今」。
        val nextYearToday = LocalDate.of(2064, 1, 3)
        assertFalse(shouldShowReturnToToday(CalendarViewMode.MONTH, LocalDate.of(2063, 12, 1), nextYearToday, listOf(nextYearToday), nextYearToday))
        assertTrue(shouldShowReturnToToday(CalendarViewMode.MONTH, LocalDate.of(2063, 11, 1), nextYearToday, listOf(nextYearToday), nextYearToday))

        val dayDates = listOf(today)
        assertFalse(shouldShowReturnToToday(CalendarViewMode.DAY, today, today, dayDates, today))
        assertTrue(shouldShowReturnToToday(CalendarViewMode.DAY, today.plusDays(1), today, listOf(today.plusDays(1)), today))

        val threeDays = listOf(today.minusDays(1), today, today.plusDays(1))
        assertFalse(shouldShowReturnToToday(CalendarViewMode.THREE_DAY, today.minusDays(1), today, threeDays, today))
        assertTrue(shouldShowReturnToToday(CalendarViewMode.THREE_DAY, today.plusDays(1), today, List(3) { today.plusDays(1L + it) }, today))

        val week = List(7) { LocalDate.of(2026, 11, 23).plusDays(it.toLong()) }
        assertFalse(shouldShowReturnToToday(CalendarViewMode.WEEK, week.first(), today, week, today))
        assertTrue(shouldShowReturnToToday(CalendarViewMode.WEEK, week.first().plusWeeks(1), today, week.map { it.plusWeeks(1) }, today))
    }

    @Test
    fun layoutUsesMeasuredWidthsToDegradeAndStacksOnlyWhenIconWouldNotFit() {
        assertEquals(TopBarFit(false, SyncLabelFit.FULL), chooseTopBarFit(340f, 100f, 116f, 102f, 68f))
        assertEquals(TopBarFit(false, SyncLabelFit.SHORT), chooseTopBarFit(290f, 100f, 116f, 102f, 68f))
        assertEquals(TopBarFit(false, SyncLabelFit.ICON), chooseTopBarFit(264f, 100f, 116f, 102f, 68f))
        assertEquals(TopBarFit(true, SyncLabelFit.FULL), chooseTopBarFit(336f, 206f, 130f, 144f, 92f))
    }
}
