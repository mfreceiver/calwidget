package cn.vectory.calwidget.ui.calendar

import org.junit.Assert.assertEquals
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
}
