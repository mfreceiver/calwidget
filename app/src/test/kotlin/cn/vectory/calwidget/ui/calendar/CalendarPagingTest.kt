package cn.vectory.calwidget.ui.calendar

import cn.vectory.calwidget.core.domain.MonthGrid
import cn.vectory.calwidget.core.model.WeekStart
import cn.vectory.calwidget.ui.calendar.CalendarViewMode.DAY
import cn.vectory.calwidget.ui.calendar.CalendarViewMode.MONTH
import cn.vectory.calwidget.ui.calendar.CalendarViewMode.THREE_DAY
import cn.vectory.calwidget.ui.calendar.CalendarViewMode.WEEK
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.YearMonth

/** 视图切换以选中日为锚点（docs/REQUIREMENTS.md §3.1）：每种切换都断言新窗口包含选中日且选中日不变。 */
class CalendarPagingTest {
    /** 2026-11-28 是周六，所在周（周一起）为 11-23…11-29。 */
    private val today = LocalDate.of(2026, 11, 28)
    private val thisMonday = LocalDate.of(2026, 11, 23)
    private val nextMonday = LocalDate.of(2026, 11, 30)

    private fun month(selected: LocalDate = today) =
        CalendarUiState(mode = MONTH, anchorDate = selected.withDayOfMonth(1), selectedDate = selected)

    private fun week(pageStart: LocalDate, selected: LocalDate, weekStart: WeekStart = WeekStart.MONDAY) =
        CalendarUiState(mode = WEEK, anchorDate = pageStart, selectedDate = selected, weekStart = weekStart)

    private fun threeDay(pageStart: LocalDate, selected: LocalDate) =
        CalendarUiState(mode = THREE_DAY, anchorDate = pageStart, selectedDate = selected)

    /** 新视图的首帧页：月视图选中日落在锚点月的网格里；时间轴视图按 Pager 同一套分页规则，选中日所在页就是锚点页，且窗口包含选中日。 */
    private fun CalendarUiState.assertAnchoredOnSelected() {
        if (mode == MONTH) {
            val weeks = MonthGrid.cells(YearMonth.from(anchorDate), weekStartDay())
            assertTrue("$mode 的网格未包含选中日 $selectedDate", selectedDate in weeks.first().first()..weeks.last().last())
            assertEquals(selectedDate.withDayOfMonth(1), anchorDate)
            return
        }
        val dates = timelineDates()
        assertTrue("$mode 的窗口 $dates 未包含选中日 $selectedDate", selectedDate in dates)
        assertEquals(anchorDate, dates.first())
        val paging = TimelinePaging.of(mode, anchorDate, weekStartDay())
        assertEquals("$mode 的首帧页不是选中日所在页", anchorDate, paging.startOf(selectedDate))
        assertEquals(anchorDate, paging.dateFor(paging.pageFor(anchorDate)))
    }

    private fun assertReturnToToday(state: CalendarUiState, shown: Boolean) {
        val dates = state.timelineDates()
        assertEquals(shown, shouldShowReturnToToday(state.mode, state.anchorDate, state.selectedDate, dates, today))
    }

    @Test
    fun monthToWeekShowsTheWeekContainingTheSelectedDate() {
        for (weekStart in WeekStart.entries) {
            val state = month().copy(weekStart = weekStart).switchedTo(WEEK)
            val expected = if (weekStart == WeekStart.MONDAY) thisMonday else thisMonday.minusDays(1)
            assertEquals(expected, state.anchorDate)
            assertEquals(today, state.selectedDate)
            state.assertAnchoredOnSelected()
        }
    }

    @Test
    fun monthToThreeDayStartsAtTheSelectedDate() {
        val state = month().switchedTo(THREE_DAY)

        assertEquals(today, state.anchorDate)
        assertEquals(listOf(today, today.plusDays(1), today.plusDays(2)), state.timelineDates())
        state.assertAnchoredOnSelected()
    }

    @Test
    fun monthToDayShowsTheSelectedDate() {
        val state = month(selected = today.minusDays(3)).switchedTo(DAY)

        assertEquals(today.minusDays(3), state.anchorDate)
        assertEquals(listOf(today.minusDays(3)), state.timelineDates())
        state.assertAnchoredOnSelected()
    }

    @Test
    fun monthWithAnAdjacentMonthDaySelectedSwitchesToItsOwnWeek() {
        // 月视图网格里点选了相邻月份的日期：仍以它为锚点，而不是以当前显示的月份为准。
        val selected = LocalDate.of(2026, 12, 1)
        val state = month(selected = selected).switchedTo(WEEK)

        assertEquals(nextMonday, state.anchorDate)
        assertEquals(selected, state.selectedDate)
        state.assertAnchoredOnSelected()
    }

    @Test
    fun weekToThreeDayAfterReturnToTodayKeepsTodayVisibleAndHidesReturnButton() {
        // 周视图翻到别的周后点「今」回到本周：选中日是今天（11-28），而不是周首日（11-23）。
        val returned = week(nextMonday, nextMonday).settledOn(thisMonday, today)
        assertEquals(today, returned.selectedDate)
        val state = returned.switchedTo(THREE_DAY)

        assertEquals(today, state.anchorDate)
        assertEquals(listOf(today, today.plusDays(1), today.plusDays(2)), state.timelineDates())
        assertEquals(today, state.selectedDate)
        state.assertAnchoredOnSelected()
        assertReturnToToday(state, shown = false)
        assertEquals("2026年11月" to "第48周", topBarTitle(THREE_DAY, state.timelineDates()))
    }

    @Test
    fun weekToThreeDayUsesTheSelectedDayInsideThePage() {
        // 选中日落在周页第 5 天（周五 11-27）：三日页以它为首日，前两天不属于新窗口。
        val friday = LocalDate.of(2026, 11, 27)
        assertEquals(thisMonday.plusDays(4), friday)
        val state = week(thisMonday, friday).switchedTo(THREE_DAY)

        assertEquals(friday, state.anchorDate)
        assertEquals(listOf(friday, today, today.plusDays(1)), state.timelineDates())
        assertEquals(friday, state.selectedDate)
        state.assertAnchoredOnSelected()
    }

    @Test
    fun weekToDayShowsTheSelectedDate() {
        val state = week(thisMonday, today).switchedTo(DAY)

        assertEquals(listOf(today), state.timelineDates())
        assertEquals(today, state.selectedDate)
        state.assertAnchoredOnSelected()
        assertReturnToToday(state, shown = false)
    }

    @Test
    fun threeDayToDayShowsTodayWhenThePageContainsIt() {
        // 三日视图 26–28 切单日：显示今天 28，而不是页首日 26。
        val state = threeDay(today.minusDays(2), today.minusDays(2)).settledOn(today.minusDays(2), today).switchedTo(DAY)

        assertEquals(listOf(today), state.timelineDates())
        assertEquals(today, state.selectedDate)
        state.assertAnchoredOnSelected()
        assertReturnToToday(state, shown = false)
    }

    @Test
    fun threeDayToDayKeepsTheFirstDayWhenTodayIsNotOnThePage() {
        val pageStart = today.plusDays(5)
        val state = threeDay(pageStart, pageStart).switchedTo(DAY)

        assertEquals(listOf(pageStart), state.timelineDates())
        assertEquals(pageStart, state.selectedDate)
        state.assertAnchoredOnSelected()
        assertReturnToToday(state, shown = true)
    }

    @Test
    fun threeDayToWeekShowsTheWeekOfTheSelectedDate() {
        val pageStart = today.plusDays(3)
        val state = threeDay(pageStart, pageStart).switchedTo(WEEK)

        assertEquals(nextMonday, state.anchorDate)
        assertEquals(pageStart, state.selectedDate)
        state.assertAnchoredOnSelected()
    }

    @Test
    fun timelineToMonthShowsTheSelectedDatesMonthAndKeepsItSelected() {
        for (from in listOf(WEEK, THREE_DAY, DAY)) {
            val away = LocalDate.of(2026, 12, 2)
            val state = CalendarUiState(mode = from, anchorDate = away, selectedDate = away).switchedTo(MONTH)

            assertEquals(LocalDate.of(2026, 12, 1), state.anchorDate)
            assertEquals(away, state.selectedDate)
            assertEquals("2026年12月" to "", topBarTitle(MONTH, state.timelineDates()))
            assertReturnToToday(state, shown = true)

            val onToday = CalendarUiState(mode = from, anchorDate = today, selectedDate = today).switchedTo(MONTH)
            assertEquals(LocalDate.of(2026, 11, 1), onToday.anchorDate)
            assertEquals(today, onToday.selectedDate)
            assertEquals("2026年11月" to "", topBarTitle(MONTH, onToday.timelineDates()))
            assertReturnToToday(onToday, shown = false)
        }
    }

    @Test
    fun switchingBetweenAnyViewsKeepsTodayVisibleOrReportsItPerTheReturnToTodayRule() {
        val modes = listOf(DAY, THREE_DAY, WEEK, MONTH)
        for (from in modes) {
            for (to in modes) {
                val onToday = CalendarUiState(mode = from, anchorDate = today, selectedDate = today, weekStart = WeekStart.SUNDAY)
                    .switchedTo(to)
                onToday.assertAnchoredOnSelected()
                assertReturnToToday(onToday, shown = false)

                val away = LocalDate.of(2026, 12, 2)
                val awayState = CalendarUiState(mode = from, anchorDate = away, selectedDate = away, weekStart = WeekStart.SUNDAY)
                    .switchedTo(to)
                awayState.assertAnchoredOnSelected()
                assertReturnToToday(awayState, shown = true)
            }
        }
    }

    @Test
    fun settlingATimelinePageSelectsTodayWhenVisibleOtherwiseTheFirstDay() {
        assertEquals(today, week(nextMonday, nextMonday).settledOn(thisMonday, today).selectedDate)
        assertEquals(thisMonday, week(thisMonday, today).settledOn(thisMonday, today.minusDays(10)).selectedDate)
        assertEquals(today, threeDay(today.minusDays(2), today.minusDays(2)).settledOn(today.minusDays(2), today).selectedDate)
        assertEquals(nextMonday, threeDay(nextMonday, today).settledOn(nextMonday, today).selectedDate)
        assertEquals(DayOfWeek.MONDAY, week(thisMonday, today).settledOn(thisMonday, today).anchorDate.dayOfWeek)
    }

    @Test
    fun showDateAnchorsEveryViewOnTheDate() {
        val target = LocalDate.of(2026, 12, 3)
        for (mode in listOf(DAY, THREE_DAY, WEEK, MONTH)) {
            val state = month().switchedTo(mode).showingDate(target)

            assertEquals(mode, state.mode)
            assertEquals(target, state.selectedDate)
            when (mode) {
                MONTH -> assertEquals(LocalDate.of(2026, 12, 1), state.anchorDate)
                WEEK -> assertEquals(LocalDate.of(2026, 11, 30), state.anchorDate)
                else -> assertEquals(target, state.anchorDate)
            }
            state.assertAnchoredOnSelected()
        }
    }

    @Test
    fun timelinePagingKeepsTheAnchorOnTheFirstDayOfItsPage() {
        for (mode in listOf(DAY, THREE_DAY, WEEK)) {
            val paging = TimelinePaging.of(mode, today, DayOfWeek.MONDAY)
            assertEquals(datesFor(today, mode, DayOfWeek.MONDAY).first(), paging.startOf(today))
            assertEquals(paging.startOf(today), paging.dateFor(paging.pageFor(today)))
            assertTrue(today in paging.dateFor(paging.pageFor(today))..paging.dateFor(paging.pageFor(today)).plusDays((paging.days - 1).toLong()))
            assertEquals(mode.days.coerceAtLeast(1), paging.days)
            assertEquals(datesFor(today, mode, DayOfWeek.MONDAY), datesFor(paging.dateFor(paging.pageFor(today)), mode, DayOfWeek.MONDAY))
            // 纪元之前与最末页之后都夹在有效页范围内。
            assertEquals(0, paging.pageFor(PagerEpoch.DATE.minusDays(1)))
            assertEquals(paging.pageCount - 1, paging.pageFor(PagerEpoch.DATE.plusDays(PagerEpoch.TIMELINE_PAGES.toLong() + 10)))
        }
        // 三日视图：锚点决定分页边界，翻页按三天步进。
        val three = TimelinePaging.of(THREE_DAY, today, DayOfWeek.MONDAY)
        assertEquals(today.plusDays(3), three.dateFor(three.pageFor(today) + 1))
        assertEquals(today.minusDays(3), three.dateFor(three.pageFor(today) - 1))
        assertEquals(today, three.startOf(today.plusDays(2)))
        // 周视图：分页边界对齐周首日，与锚点无关。
        val sundayWeek = TimelinePaging.of(WEEK, today, DayOfWeek.SUNDAY)
        assertEquals(thisMonday.minusDays(1), sundayWeek.startOf(today))
    }
}
