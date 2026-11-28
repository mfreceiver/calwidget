package cn.vectory.calwidget.ui.calendar

import cn.vectory.calwidget.core.domain.MonthGrid
import cn.vectory.calwidget.core.model.WeekStart
import cn.vectory.calwidget.ui.calendar.CalendarViewMode.DAY
import cn.vectory.calwidget.ui.calendar.CalendarViewMode.MONTH
import cn.vectory.calwidget.ui.calendar.CalendarViewMode.THREE_DAY
import cn.vectory.calwidget.ui.calendar.CalendarViewMode.WEEK
import cn.vectory.calwidget.ui.calendar.PagerIdentity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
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

    /** [displayed] 是月视图当前显示的月份；选中日可能来自网格里相邻月份的溢出格。 */
    private fun month(selected: LocalDate = today, displayed: YearMonth = YearMonth.from(selected)) =
        CalendarUiState(mode = MONTH, anchorDate = displayed.atDay(1), selectedDate = selected)

    private fun week(pageStart: LocalDate, selected: LocalDate, weekStart: WeekStart = WeekStart.MONDAY) =
        CalendarUiState(mode = WEEK, anchorDate = pageStart, selectedDate = selected, weekStart = weekStart)

    private fun threeDay(pageStart: LocalDate, selected: LocalDate) =
        CalendarUiState(mode = THREE_DAY, anchorDate = pageStart, selectedDate = selected)

    /** 新视图的首帧页：月视图选中日落在锚点月的网格里；时间轴视图按 Pager 同一套分页规则，选中日所在页就是锚点页，且窗口包含选中日。 */
    private fun CalendarUiState.assertAnchoredOnSelected() {
        if (mode == MONTH) {
            val weeks = MonthGrid.cells(YearMonth.from(anchorDate), weekStartDay())
            assertTrue("$mode 的网格未包含选中日 $selectedDate", selectedDate in weeks.first().first()..weeks.last().last())
            // 锚点月是选中日所在月；相邻月溢出格的日期若所在月超出可翻页月份（如 2063-12 网格里的 2064-01），则夹到最近的月份。
            val pageableMonths = YearMonth.from(PagerEpoch.DATE)..YearMonth.from(PagerEpoch.monthFor(PagerEpoch.MONTH_PAGES - 1))
            assertEquals(YearMonth.from(selectedDate).coerceIn(pageableMonths), YearMonth.from(anchorDate))
            return
        }
        val dates = timelineDates()
        assertTrue("$mode 的窗口 $dates 未包含选中日 $selectedDate", selectedDate in dates)
        assertEquals(anchorDate, dates.first())
        val paging = TimelinePaging.of(mode, anchorDate, weekStartDay())
        assertEquals("$mode 的首帧页不是选中日所在页", anchorDate, paging.startOf(selectedDate))
        assertEquals(anchorDate, paging.dateFor(paging.pageFor(anchorDate)))
    }

    private fun assertReturnToToday(state: CalendarUiState, shown: Boolean, todayDate: LocalDate = today) {
        val dates = state.timelineDates()
        assertEquals(shown, shouldShowReturnToToday(state.mode, state.anchorDate, state.selectedDate, dates, todayDate))
        assertEquals(shown, shown && state.canPageTo(todayDate))
    }

    @Test
    fun returnToTodayIsHiddenWhenTodayIsBeforeTheFirstThreeDayPage() {
        // 以 2024-01-03 为锚点的三日视图首页为 01-03…01-05，分页起点即首页，比它更早的日期不在任何页内。
        val state = threeDay(PagerEpoch.DATE.plusDays(2), PagerEpoch.DATE.plusDays(2))
        assertFalse(state.canPageTo(PagerEpoch.DATE))
        assertFalse(state.canPageTo(PagerEpoch.DATE.plusDays(1)))
        assertTrue(state.canPageTo(PagerEpoch.DATE.plusDays(2)))
        // 从纪元起的三日视图、周日开周的周视图（首页自 2023-12-31 起）与月视图都能翻到纪元日。
        assertTrue(threeDay(PagerEpoch.DATE, PagerEpoch.DATE).canPageTo(PagerEpoch.DATE))
        assertTrue(week(LocalDate.of(2024, 1, 7), LocalDate.of(2024, 1, 7), WeekStart.SUNDAY).canPageTo(PagerEpoch.DATE))
        assertTrue(month().canPageTo(PagerEpoch.DATE))
        // 月视图可翻页月份止于 2063-12：末页网格之后的日期翻不到。
        assertFalse(month().canPageTo(LocalDate.of(2064, 1, 31)))
        assertTrue(month().canPageTo(LocalDate.of(2063, 12, 31)))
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
        val before = month(selected = selected, displayed = YearMonth.of(2026, 11))
        assertEquals(LocalDate.of(2026, 11, 1), before.anchorDate)
        val state = before.switchedTo(WEEK)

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
                val base = CalendarUiState(mode = from, anchorDate = today, selectedDate = today, weekStart = WeekStart.SUNDAY)
                if (to == from) {
                    // 重选当前视图不重新定位：状态原样返回，也不换 Pager 代次。
                    assertSame(base, base.switchedTo(to))
                    continue
                }
                val onToday = base.switchedTo(to)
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
    fun monthWithADayFromNextYearSelectedSwitchesToThatDate() {
        // 2026-12 网格的末行跨年：点选 2027-01-01（周五）后切换，各视图都落在 2027 年并保留它。
        val selected = LocalDate.of(2027, 1, 1)
        val from = month(selected = selected, displayed = YearMonth.of(2026, 12))

        val week = from.switchedTo(WEEK)
        assertEquals(LocalDate.of(2026, 12, 28), week.anchorDate)
        val threeDay = from.switchedTo(THREE_DAY)
        assertEquals(listOf(selected, selected.plusDays(1), selected.plusDays(2)), threeDay.timelineDates())
        assertEquals("2027年1月" to "第53周", topBarTitle(THREE_DAY, threeDay.timelineDates()))
        assertEquals(listOf(selected), from.switchedTo(DAY).timelineDates())
        for (state in listOf(week, threeDay, from.switchedTo(DAY))) {
            assertEquals(selected, state.selectedDate)
            state.assertAnchoredOnSelected()
        }
        assertEquals(selected.withDayOfMonth(1), threeDay.switchedTo(MONTH).anchorDate)
    }

    @Test
    fun weekSettledOnItsFifthDaySwitchesToThatDay() {
        // 本周翻页落定后选中的是页内第 5 天（周五 11-27）：切三日以它为首日，切单日显示它，切月仍定位 11 月。
        val friday = LocalDate.of(2026, 11, 27)
        val settled = week(thisMonday, thisMonday).settledOn(thisMonday, friday)
        assertEquals(friday, settled.selectedDate)

        val threeDay = settled.switchedTo(THREE_DAY)
        assertEquals(listOf(friday, today, today.plusDays(1)), threeDay.timelineDates())
        val day = settled.switchedTo(DAY)
        assertEquals(listOf(friday), day.timelineDates())
        val month = settled.switchedTo(MONTH)
        assertEquals(LocalDate.of(2026, 11, 1), month.anchorDate)
        for (state in listOf(threeDay, day, month)) {
            assertEquals(friday, state.selectedDate)
            state.assertAnchoredOnSelected()
        }
    }

    @Test
    fun switchingFromTheFirstOrLastPageKeepsTheSelectedDateVisible() {
        // 周日开周时 2024-01 网格首格是 2023-12-31，早于时间轴起点：切三日夹到起点 2024-01-01，标题与首屏一致；切周仍显示它所在的周。
        val beforeEpoch = month(selected = PagerEpoch.DATE.minusDays(1), displayed = YearMonth.from(PagerEpoch.DATE))
            .copy(weekStart = WeekStart.SUNDAY)
        val threeDay = beforeEpoch.switchedTo(THREE_DAY)
        assertEquals(listOf(PagerEpoch.DATE, PagerEpoch.DATE.plusDays(1), PagerEpoch.DATE.plusDays(2)), threeDay.timelineDates())
        assertEquals(PagerEpoch.DATE, threeDay.selectedDate)
        assertEquals("2024年1月" to "第1周", topBarTitle(THREE_DAY, threeDay.timelineDates()))
        threeDay.assertAnchoredOnSelected()
        assertEquals(listOf(PagerEpoch.DATE), beforeEpoch.switchedTo(DAY).timelineDates())
        val firstWeek = beforeEpoch.switchedTo(WEEK)
        assertEquals(PagerEpoch.DATE.minusDays(1), firstWeek.anchorDate)
        firstWeek.assertAnchoredOnSelected()

        // 单日视图末页 2064-01-30 超出月视图末页（2063-12）的网格：切月夹到网格内最近的日期并高亮它；时间轴之间切换保留它。
        val lastDay = lastDay()
        assertEquals(LocalDate.of(2064, 1, 30), lastDay)
        val lastPage = CalendarUiState(mode = DAY, anchorDate = lastDay, selectedDate = lastDay)
        for (weekStart in WeekStart.entries) {
            val month = lastPage.copy(weekStart = weekStart).switchedTo(MONTH)
            val gridEnd = if (weekStart == WeekStart.MONDAY) LocalDate.of(2064, 1, 6) else LocalDate.of(2064, 1, 5)
            assertEquals(gridEnd, month.selectedDate)
            assertEquals(LocalDate.of(2063, 12, 1), month.anchorDate)
            assertEquals("2063年12月" to "", topBarTitle(MONTH, month.timelineDates()))
            month.assertAnchoredOnSelected()
            for (mode in listOf(WEEK, THREE_DAY, DAY)) {
                val timeline = lastPage.copy(weekStart = weekStart).switchedTo(mode)
                assertEquals(lastDay, timeline.selectedDate)
                timeline.assertAnchoredOnSelected()
            }
        }
    }

    @Test
    fun changingWeekStartKeepsTheSelectedDateOnScreen() {
        // 周日开周时点「今」：选中的是页末的今天 11-28。改成周一开周后旧页首 11-22 落到上一周，须改为选中日所在的 11-23 周。
        val sunday = WeekStart.SUNDAY
        val monday = WeekStart.MONDAY
        val returned = week(thisMonday.minusDays(1), thisMonday.minusDays(1), sunday).settledOn(thisMonday.minusDays(1), today)
        val state = returned.withWeekStart(monday)
        assertEquals(thisMonday, state.anchorDate)
        assertEquals(today, state.selectedDate)
        state.assertAnchoredOnSelected()
        assertReturnToToday(state, shown = false)

        // 反向：周一开周的页 [11-23, 11-29] 仍含今天，改周日开周后停在它所在的 11-22 周，页不跳动；改回原值得到同一状态。
        val back = state.withWeekStart(sunday)
        assertEquals(thisMonday.minusDays(1), back.anchorDate)
        assertEquals(today, back.selectedDate)
        back.assertAnchoredOnSelected()
        assertReturnToToday(back, shown = false)
        assertEquals(state, back.withWeekStart(monday).copy(pagerGeneration = state.pagerGeneration))
        val unchanged = week(nextMonday, nextMonday)
        assertSame(unchanged, unchanged.withWeekStart(monday))

        // 三日页 [11-26, 11-28] 选中的是页末的今天：分页与周首日无关，页不动。
        val threeDayPage = threeDay(today.minusDays(2), today)
        assertEquals(threeDayPage, threeDayPage.withWeekStart(sunday).copy(weekStart = monday, pagerGeneration = threeDayPage.pagerGeneration))
        // 不含今天的周页（选中页首 11-30）改周日开周：停到它所在的 11-29 周，「今」仍显示。
        val away = week(nextMonday, nextMonday).withWeekStart(sunday)
        assertEquals(nextMonday.minusDays(1), away.anchorDate)
        assertEquals(nextMonday, away.selectedDate)
        away.assertAnchoredOnSelected()
        assertReturnToToday(away, shown = true)

        // 月视图改周首日：选中日仍在新网格里就停在当月（11 月网格里选的 12-01），否则定位到选中日所在月（12-06）。
        val kept = month(selected = LocalDate.of(2026, 12, 1), displayed = YearMonth.of(2026, 11)).withWeekStart(sunday)
        assertEquals(LocalDate.of(2026, 11, 1), kept.anchorDate)
        val moved = month(selected = LocalDate.of(2026, 12, 6), displayed = YearMonth.of(2026, 11)).withWeekStart(sunday)
        assertEquals(LocalDate.of(2026, 12, 1), moved.anchorDate)
        moved.assertAnchoredOnSelected()

        // 周日开周的首页（2023-12-31 起）改周一开周：旧页首 2023-12-25 早于纪元，Pager 实际只能显示 2024-01-01 起，选中日夹到 2024-01-01。
        val firstSundayWeek = week(PagerEpoch.DATE.minusDays(1), PagerEpoch.DATE.minusDays(1), sunday).withWeekStart(monday)
        assertEquals(PagerEpoch.DATE, firstSundayWeek.anchorDate)
        assertEquals(PagerEpoch.DATE, firstSundayWeek.selectedDate)
        assertEquals("2024年1月" to "第1周", topBarTitle(WEEK, firstSundayWeek.timelineDates()))
        firstSundayWeek.assertAnchoredOnSelected()
        // 任一周页（落定后页首对齐周首日）改周首日后，锚点页都是重建后 Pager 实际显示的页，且选中日仍在页内。
        for (start in listOf(PagerEpoch.DATE, LocalDate.of(2026, 1, 1), today, lastDay())) {
            for (from in WeekStart.entries) {
                val before = week(datesFor(start, WEEK, week(start, start, from).weekStartDay()).first(), start, from)
                before.assertAnchoredOnSelected()
                val state = before.withWeekStart(WeekStart.entries.first { it != from })
                state.assertAnchoredOnSelected()
                assertEquals(start, state.selectedDate)
            }
        }
    }

    private fun lastDay() = PagerEpoch.DATE.plusDays((PagerEpoch.TIMELINE_PAGES - 1).toLong())

    @Test
    fun coldStartAnchorsOnThePageShowingTodayEvenBeyondTheLastMonth() {
        val inside = initialCalendarState(LocalDate.of(2063, 12, 31))
        assertEquals(MONTH, inside.mode)
        assertEquals(LocalDate.of(2063, 12, 1), inside.anchorDate)
        assertEquals(LocalDate.of(2063, 12, 31), inside.selectedDate)
        inside.assertAnchoredOnSelected()

        // 2064-01-03 所在月超出可翻页月份：锚点落在末页（2063-12），选中日保留在末页网格内（周一起的 2063-12 网格排到 2064-01-06）。
        val beyond = initialCalendarState(LocalDate.of(2064, 1, 3))
        assertEquals(MONTH, beyond.mode)
        assertEquals(LocalDate.of(2063, 12, 1), beyond.anchorDate)
        assertEquals(LocalDate.of(2064, 1, 3), beyond.selectedDate)
        beyond.assertAnchoredOnSelected()
        assertEquals(
            PagerEpoch.pageForMonth(beyond.anchorDate),
            PagerEpoch.pageForMonth(LocalDate.of(2064, 1, 3)),
        )
    }

    @Test
    fun coldStartKeepsTodaySelectedWhenTheSavedWeekStartFitsItIntoTheFirstMonth() {
        val newYearsEve = LocalDate.of(2023, 12, 31) // 周日：周一起的 2024-01 网格装不下，周日起的网格第一格就是它
        val monday = initialCalendarState(newYearsEve)
        assertEquals(LocalDate.of(2024, 1, 1), monday.anchorDate)
        assertEquals(LocalDate.of(2024, 1, 1), monday.selectedDate)
        assertTrue(monday.isInitial(monday))
        // 设置里的周首日到达时若仍是冷启动原样，按真实周首日重建：今天保留选中；仅经 withWeekStart 会把夹取结果 01-01 留在网格内。
        assertEquals(LocalDate.of(2024, 1, 1), monday.withWeekStart(WeekStart.SUNDAY).selectedDate)
        val sunday = initialCalendarState(newYearsEve, WeekStart.SUNDAY)
        assertEquals(LocalDate.of(2024, 1, 1), sunday.anchorDate)
        assertEquals(newYearsEve, sunday.selectedDate)
        sunday.assertAnchoredOnSelected()
        // 用户已翻页、选中或切换视图后不再重建。
        assertFalse(monday.copy(selectedDate = LocalDate.of(2024, 1, 5)).isInitial(monday))
        assertFalse(monday.copy(anchorDate = LocalDate.of(2024, 2, 1)).isInitial(monday))
        assertFalse(monday.switchedTo(WEEK).isInitial(monday))
        assertTrue(monday.copy(items = emptyList(), loading = true).isInitial(monday))
        // 设置到达：首次到达且仍是冷启动原样 → 按真实周首日重建并开启新的一代 Pager；之后不再重建，只按周首日重排。
        val rebuilt = monday.withSettings(WeekStart.SUNDAY, true, newYearsEve, monday, untouched = true)
        assertEquals(sunday.anchorDate, rebuilt.anchorDate)
        assertEquals(newYearsEve, rebuilt.selectedDate)
        assertEquals(WeekStart.SUNDAY, rebuilt.weekStart)
        assertEquals(1, rebuilt.pagerGeneration)
        assertTrue(rebuilt.showLunar) // showLunar 照常写入
        val backToMonday = rebuilt.withSettings(WeekStart.MONDAY, false, newYearsEve, monday, untouched = false)
        assertEquals(WeekStart.MONDAY, backToMonday.weekStart)
        assertEquals(LocalDate.of(2024, 1, 1), backToMonday.selectedDate) // 周一的 1 月网格装不下 12-31：夹到网格内最近的 01-01，页面仍是 2024-01
        assertEquals(LocalDate.of(2024, 1, 1), backToMonday.anchorDate)
        assertEquals(2, backToMonday.pagerGeneration)
        assertFalse(backToMonday.showLunar)
        // 用户已点选 01-01（与默认夹取结果相同，状态上无法区分）后周首日才首次到达：ViewModel 已记下用户操作，不重建，尊重用户的选择。
        val userPicked = monday.copy(selectedDate = LocalDate.of(2024, 1, 1), pagerGeneration = 0)
        val lateChange = userPicked.withSettings(WeekStart.SUNDAY, true, newYearsEve, monday, untouched = false)
        assertEquals(LocalDate.of(2024, 1, 1), lateChange.selectedDate)
        assertEquals(1, lateChange.pagerGeneration)
        // 设置到达时周首日与当前相同：不重建、不加代次。
        assertEquals(monday, monday.withSettings(WeekStart.MONDAY, true, newYearsEve, monday, untouched = true))
    }

    @Test
    fun monthSettlingKeepsTheSelectionAndSelectsTheRecordedTodayTarget() {
        // 普通翻页：保留网格内选中日，否则页首日；相邻月溢出格（11 月网格到 12-06）里的 12-01 不会被今天压过。
        val backToNovember = month(selected = LocalDate.of(2026, 12, 1), displayed = YearMonth.of(2026, 12)).settledOn(LocalDate.of(2026, 11, 1), today)
        assertEquals(LocalDate.of(2026, 11, 1), backToNovember.anchorDate)
        assertEquals(LocalDate.of(2026, 12, 1), backToNovember.selectedDate)
        assertReturnToToday(backToNovember, shown = true)
        assertEquals(LocalDate.of(2026, 11, 30), month(selected = LocalDate.of(2026, 11, 30)).settledOn(LocalDate.of(2026, 12, 1), today).selectedDate)
        val december = month(selected = LocalDate.of(2026, 10, 15)).settledOn(LocalDate.of(2026, 12, 1), today)
        assertEquals(LocalDate.of(2026, 12, 1), december.selectedDate)
        assertReturnToToday(december, shown = true)
        // 落回原页且状态不变：与原状态相等，ViewModel 不重复加载。
        assertEquals(month(), month().settledOn(LocalDate.of(2026, 11, 1), today))
        assertEquals(LocalDate.of(2026, 11, 24), month(selected = LocalDate.of(2026, 11, 24)).settledOn(LocalDate.of(2026, 11, 1), today).selectedDate)
        // 普通翻回今天所在月（没有「今」目标）且原选中日不在网格内：选中新月首日，而不是今天。
        val pagedToNovember = month(selected = LocalDate.of(2026, 10, 15)).settledOn(LocalDate.of(2026, 11, 1), today)
        assertEquals(LocalDate.of(2026, 11, 1), pagedToNovember.selectedDate)
        assertReturnToToday(pagedToNovember, shown = true)
        // 「今」跨页正常落到今天所在月：目标日期在网格内 → 选中它，「今」不再显示。
        val landed = month(selected = LocalDate.of(2026, 10, 15)).settledOn(LocalDate.of(2026, 11, 1), today, landing = today)
        assertEquals(today, landed.selectedDate)
        assertEquals(LocalDate.of(2026, 11, 1), landed.anchorDate)
        assertReturnToToday(landed, shown = false)
        // 动画跨过月末午夜：点击时记下的 05-31 是目标，落页时的今天已是 06-01，仍选中 05-31（之后「今」显示）。
        val overMidnight = month(selected = LocalDate.of(2026, 4, 15), displayed = YearMonth.of(2026, 4))
            .settledOn(LocalDate.of(2026, 5, 1), LocalDate.of(2026, 6, 1), landing = LocalDate.of(2026, 5, 31))
        assertEquals(LocalDate.of(2026, 5, 31), overMidnight.selectedDate)
        assertEquals(true, shouldShowReturnToToday(overMidnight.mode, overMidnight.anchorDate, overMidnight.selectedDate, overMidnight.timelineDates(), LocalDate.of(2026, 6, 1)))
        // 目标不在落页网格内（动画被接管后落回原页，目标已被清除）：按普通翻页处理。
        assertEquals(LocalDate.of(2026, 10, 15), month(selected = LocalDate.of(2026, 10, 15)).settledOn(LocalDate.of(2026, 10, 1), today, landing = today).selectedDate)
        assertEquals(LocalDate.of(2026, 10, 15), month(selected = LocalDate.of(2026, 10, 15)).settledOn(LocalDate.of(2026, 10, 1), today).selectedDate)
        // 已有滚动恰好对齐在今天所在月时点「今」：锚点仍是上月，直接点选会被旧网格拒绝，所以目标交给这次滚动的落页——落在今天所在月就选中今天。
        val june = LocalDate.of(2026, 6, 15)
        val carried = month(selected = LocalDate.of(2026, 5, 15), displayed = YearMonth.of(2026, 5))
            .settledOn(LocalDate.of(2026, 6, 1), today = june, landing = june)
        assertEquals(june, carried.selectedDate)
        assertEquals(LocalDate.of(2026, 6, 1), carried.anchorDate)
        assertReturnToToday(carried, shown = false, todayDate = june)
        // 滚动被带到别的月份：即使那个月的溢出格里有目标日期，也按普通翻页处理（12 月周一起的网格首格是 11-30）。
        assertEquals(LocalDate.of(2026, 12, 1), month(selected = LocalDate.of(2026, 10, 15)).settledOn(LocalDate.of(2026, 12, 1), today, landing = LocalDate.of(2026, 11, 30)).selectedDate)
        // 末页：今天在下一年初（2064-01-03），「今」只能翻到 2063-12 的网格，落页不是今天所在的月份但正是目标页，且网格内有今天 → 选中今天。
        val newYear = LocalDate.of(2064, 1, 3)
        val lastPage = month(selected = LocalDate.of(2063, 11, 15), displayed = YearMonth.of(2063, 11))
            .settledOn(LocalDate.of(2063, 12, 1), today = newYear, landing = newYear)
        assertEquals(newYear, lastPage.selectedDate)
        assertEquals(LocalDate.of(2063, 12, 1), lastPage.anchorDate)
        assertReturnToToday(lastPage, shown = false, todayDate = newYear)
    }

    @Test
    fun monthCellTapsOutsideTheAnchorMonthGridAreIgnored() {
        val state = month() // 周一起的 2026-11 网格：10-26 至 12-06
        val page = PagerIdentity(MONTH, WeekStart.MONDAY, state.pagerGeneration)
        assertEquals(LocalDate.of(2026, 12, 6), state.selectMonthDate(page, LocalDate.of(2026, 12, 6)).selectedDate)
        assertEquals(LocalDate.of(2026, 10, 26), state.selectMonthDate(page, LocalDate.of(2026, 10, 26)).selectedDate)
        // 翻页中途露出的相邻页格子（12-07、10-25）不属于当前页。
        assertEquals(state, state.selectMonthDate(page, LocalDate.of(2026, 12, 7)))
        assertEquals(state, state.selectMonthDate(page, LocalDate.of(2026, 10, 25)))
        // 旧代次 Pager 的回调作废。
        assertEquals(state, state.selectMonthDate(page.copy(generation = page.generation - 1), LocalDate.of(2026, 11, 10)))
        assertEquals(state, state.selectMonthDate(PagerIdentity(WEEK, WeekStart.MONDAY, state.pagerGeneration), LocalDate.of(2026, 11, 10)))
    }

    @Test
    fun threeDaySwitchKeepsADateThatTheShiftedLastPageStillShows() {
        // 周视图末页 2064-01-28..02-03 里选中 01-31：固定纪元的三日范围止于 01-30，但以 01-30 为页首的三日末页覆盖 01-30..02-01。
        val state = week(LocalDate.of(2064, 1, 28), LocalDate.of(2064, 1, 31))
        assertEquals(LocalDate.of(2064, 2, 3), state.timelineDates().last())
        val threeDay = state.switchedTo(THREE_DAY)
        assertEquals(LocalDate.of(2064, 1, 30), threeDay.anchorDate)
        assertEquals(LocalDate.of(2064, 1, 31), threeDay.selectedDate)
        assertEquals(listOf(LocalDate.of(2064, 1, 30), LocalDate.of(2064, 1, 31), LocalDate.of(2064, 2, 1)), threeDay.timelineDates())
        threeDay.assertAnchoredOnSelected()
        // 更远的日期夹到首屏内最近的日期：末页最后一天。
        val beyond = week(LocalDate.of(2064, 1, 28), LocalDate.of(2064, 2, 2)).switchedTo(THREE_DAY)
        assertEquals(LocalDate.of(2064, 1, 30), beyond.anchorDate)
        assertEquals(LocalDate.of(2064, 2, 1), beyond.selectedDate)
        beyond.assertAnchoredOnSelected()
        // 周一制末周选中 02-03 后改周日起周：新末页 01-27…02-02，选中夹到 02-02 而不是退回页首。
        val sundayWeek = week(LocalDate.of(2064, 1, 28), LocalDate.of(2064, 2, 3)).withWeekStart(WeekStart.SUNDAY)
        assertEquals(LocalDate.of(2064, 1, 27), sundayWeek.anchorDate)
        assertEquals(LocalDate.of(2064, 2, 2), sundayWeek.selectedDate)
        sundayWeek.assertAnchoredOnSelected()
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

    @Test
    fun reselectingTheCurrentViewKeepsThePage() {
        val state = month(selected = LocalDate.of(2026, 12, 6), displayed = YearMonth.of(2026, 11))
        assertSame(state, state.switchedTo(MONTH))
        assertEquals(0, state.pagerGeneration)
        assertSame(state, state.withWeekStart(WeekStart.MONDAY))
    }

    @Test
    fun switchingTheViewOrTheWeekStartRetiresTheOldPagerCallbacks() {
        val month = month()
        val current = PagerIdentity(MONTH, WeekStart.MONDAY, month.pagerGeneration)
        assertTrue(month.acceptsCallbacksFrom(current))

        val week = month.switchedTo(WEEK)
        assertFalse(week.acceptsCallbacksFrom(current))
        assertTrue(week.acceptsCallbacksFrom(PagerIdentity(WEEK, WeekStart.MONDAY, week.pagerGeneration)))
        // 落页与翻页不改代次：挂载中的 Pager 回调始终有效。
        assertTrue(week.settledOn(week.anchorDate, today).acceptsCallbacksFrom(PagerIdentity(WEEK, WeekStart.MONDAY, week.pagerGeneration)))

        // 同一帧内把周首日改过去又改回：键里的模式与周首日都没变，靠代次区分新旧 Pager。
        val back = week.withWeekStart(WeekStart.SUNDAY).withWeekStart(WeekStart.MONDAY)
        assertEquals(WeekStart.MONDAY, back.weekStart)
        assertEquals(week.pagerGeneration + 2, back.pagerGeneration)
        assertFalse(back.acceptsCallbacksFrom(current))
        assertFalse(back.acceptsCallbacksFrom(PagerIdentity(WEEK, WeekStart.MONDAY, week.pagerGeneration)))
        assertTrue(back.acceptsCallbacksFrom(PagerIdentity(WEEK, WeekStart.MONDAY, back.pagerGeneration)))
    }
}
