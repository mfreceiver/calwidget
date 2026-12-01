package cn.vectory.calwidget.ui.calendar

import cn.vectory.calwidget.core.domain.DateWindow
import cn.vectory.calwidget.core.domain.MonthGrid
import cn.vectory.calwidget.core.series.InstantRange
import cn.vectory.calwidget.core.series.ResolvedOccurrence
import cn.vectory.calwidget.core.storage.AgendaRead
import cn.vectory.calwidget.fixtures.agenda
import cn.vectory.calwidget.fixtures.occurrence
import cn.vectory.calwidget.core.model.WeekStart
import cn.vectory.calwidget.ui.calendar.CalendarViewMode.LIST
import cn.vectory.calwidget.ui.calendar.CalendarViewMode.MONTH
import cn.vectory.calwidget.ui.calendar.CalendarViewMode.WEEK
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.YearMonth

/** 视图切换以选中日为锚点（docs/REQUIREMENTS.md §3.1）：每种切换都断言新窗口包含选中日且选中日不变。 */
class CalendarPagingTest {
    @Test
    fun yearPagesMapOnlyToActualMonthPages() {
        val years = YearPaging(pageableMonths)
        assertEquals(40, years.pageCount)
        assertEquals(2024, years.yearFor(0))
        assertEquals(2063, years.yearFor(years.pageCount - 1))
        assertEquals(0, years.pageFor(2023))
        assertEquals(years.pageCount - 1, years.pageFor(2064))
        for (page in 0 until PagerEpoch.MONTH_PAGES) {
            val date = PagerEpoch.monthFor(page)
            assertEquals(date.year, years.yearFor(years.pageFor(date.year)))
            assertTrue(java.time.YearMonth.from(date) in pageableMonths)
        }

        val first = pageableRange(LIST, DayOfWeek.SUNDAY).start
        val last = pageableRange(LIST, DayOfWeek.SUNDAY).endInclusive
        assertEquals(2024, CalendarUiState(mode = LIST, anchorDate = first).openingYearPicker().yearPickerYear)
        assertEquals(2063, CalendarUiState(mode = LIST, anchorDate = last).openingYearPicker().yearPickerYear)
    }
    /** 2026-11-28 是周六，所在周（周一起）为 11-23…11-29。 */
    private val today = LocalDate.of(2026, 11, 28)
    private val thisMonday = LocalDate.of(2026, 11, 23)
    private val nextMonday = LocalDate.of(2026, 11, 30)

    /** [displayed] 是月视图当前显示的月份；选中日可能来自网格里相邻月份的溢出格。 */
    private fun month(selected: LocalDate = today, displayed: YearMonth = YearMonth.from(selected)) =
        CalendarUiState(mode = MONTH, anchorDate = displayed.atDay(1), selectedDate = selected)

    private fun week(pageStart: LocalDate, selected: LocalDate, weekStart: WeekStart = WeekStart.MONDAY) =
        CalendarUiState(mode = WEEK, anchorDate = pageStart, selectedDate = selected, weekStart = weekStart)

    private fun list(selected: LocalDate = today) = CalendarUiState(mode = LIST, anchorDate = selected, selectedDate = selected).anchoredOn(LIST, selected)

    /** 新视图的首帧页：月视图选中日落在锚点月的网格里；周视图按 Pager 同一套分页规则，选中日所在页就是锚点页；列表以选中日为阅读起点。 */
    private fun CalendarUiState.assertAnchoredOnSelected() {
        when (mode) {
            MONTH -> {
                val weeks = MonthGrid.cells(YearMonth.from(anchorDate), weekStartDay())
                assertTrue("$mode 的网格未包含选中日 $selectedDate", selectedDate in weeks.first().first()..weeks.last().last())
                // 锚点月是选中日所在月；相邻月溢出格的日期若所在月超出可翻页月份（如 2063-12 网格里的 2064-01），则夹到最近的月份。
                val pageableMonths = YearMonth.from(PagerEpoch.DATE)..YearMonth.from(PagerEpoch.monthFor(PagerEpoch.MONTH_PAGES - 1))
                assertEquals(YearMonth.from(selectedDate).coerceIn(pageableMonths), YearMonth.from(anchorDate))
            }
            WEEK -> {
                assertTrue("$mode 的窗口未包含选中日 $selectedDate", selectedDate in weekDates(anchorDate))
                val paging = WeekPaging.of(weekStartDay())
                assertEquals("$mode 的首帧页不是选中日所在页", anchorDate, paging.startOf(selectedDate))
                assertEquals(DayOfWeek.from(weekStartDay()), anchorDate.dayOfWeek)
            }
            LIST -> {
                assertEquals(selectedDate, anchorDate)
                assertEquals(selectedDate, agendaTarget)
                assertTrue(agendaStart <= selectedDate && selectedDate <= agendaEnd)
            }
        }
    }

    /** 「今」只在今天不在当前页覆盖的日期里时显示；显示时必然能定位到今天。 */
    private fun assertReturnToToday(state: CalendarUiState, shown: Boolean, todayDate: LocalDate = today) {
        assertEquals(shown, shouldShowReturnToToday(state.pageDates().let { it.first()..it.last() }, todayDate))
        assertEquals(shown, shown && state.canPageTo(todayDate))
    }

    @Test
    fun cyclingTheCapsuleGoesMonthWeekListAndBack() {
        assertEquals(WEEK, MONTH.next)
        assertEquals(LIST, WEEK.next)
        assertEquals(MONTH, LIST.next)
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
    fun monthToListStartsReadingAtTheSelectedDate() {
        val state = month(selected = today.minusDays(3)).switchedTo(LIST)

        assertEquals(today.minusDays(3), state.anchorDate)
        assertEquals(today.minusDays(3), state.selectedDate)
        assertEquals(today.minusDays(17), state.agendaStart)
        assertEquals(today.plusDays(12), state.agendaEnd)
        assertEquals(today.minusDays(3), state.agendaTarget)
        state.assertAnchoredOnSelected()
    }

    @Test
    fun monthWithAnAdjacentMonthDaySelectedSwitchesToItsOwnWeekAndStartsTheListThere() {
        // 月视图网格里点选了相邻月份的日期：仍以它为锚点，而不是以当前显示的月份为准。
        val selected = LocalDate.of(2026, 12, 1)
        val before = month(selected = selected, displayed = YearMonth.of(2026, 11))
        assertEquals(LocalDate.of(2026, 11, 1), before.anchorDate)
        val week = before.switchedTo(WEEK)
        assertEquals(nextMonday, week.anchorDate)
        assertEquals(selected, week.selectedDate)
        week.assertAnchoredOnSelected()

        val list = before.switchedTo(LIST)
        assertEquals(selected, list.anchorDate)
        assertEquals(selected, list.selectedDate)
        list.assertAnchoredOnSelected()
    }

    @Test
    fun weekToListAfterReturnToTodayKeepsTodayVisibleAndHidesReturnButton() {
        // 周视图翻到别的周后点「今」回到本周：选中日是今天（11-28），而不是周首日（11-23）。
        val returned = week(nextMonday, nextMonday).settledOn(thisMonday, today)
        assertEquals(today, returned.selectedDate)
        val state = returned.switchedTo(LIST)

        assertEquals(today, state.anchorDate)
        assertEquals(today, state.selectedDate)
        state.assertAnchoredOnSelected()
        assertReturnToToday(state, shown = false)
        assertEquals("2026年11月" to "", topBarTitle(LIST, state.anchorDate))
    }

    @Test
    fun weekToMonthShowsTheSelectedDatesMonthAndKeepsItSelected() {
        // 选中日落在周页第 5 天（周五 11-27）：切月定位 11 月并保留它。
        val friday = LocalDate.of(2026, 11, 27)
        assertEquals(thisMonday.plusDays(4), friday)
        val state = week(thisMonday, friday).switchedTo(MONTH)

        assertEquals(LocalDate.of(2026, 11, 1), state.anchorDate)
        assertEquals(friday, state.selectedDate)
        state.assertAnchoredOnSelected()
    }

    @Test
    fun listToMonthShowsTheSelectedDatesMonthAndKeepsItSelected() {
        val away = LocalDate.of(2026, 12, 2)
        val state = list(away).switchedTo(MONTH)

        assertEquals(LocalDate.of(2026, 12, 1), state.anchorDate)
        assertEquals(away, state.selectedDate)
        assertEquals("2026年12月" to "", topBarTitle(MONTH, state.anchorDate))
        assertReturnToToday(state, shown = true)

        val onToday = list(today).switchedTo(MONTH)
        assertEquals(LocalDate.of(2026, 11, 1), onToday.anchorDate)
        assertEquals(today, onToday.selectedDate)
        assertEquals("2026年11月" to "", topBarTitle(MONTH, onToday.anchorDate))
        assertReturnToToday(onToday, shown = false)
    }

    @Test
    fun listToWeekShowsTheWeekOfTheSelectedDate() {
        val selected = LocalDate.of(2026, 12, 2) // 周三
        val state = list(selected).switchedTo(WEEK)

        assertEquals(nextMonday, state.anchorDate)
        assertEquals(selected, state.selectedDate)
        state.assertAnchoredOnSelected()
    }

    @Test
    fun switchingBetweenAnyViewsKeepsTodayVisibleOrReportsItPerTheReturnToTodayRule() {
        val modes = listOf(MONTH, WEEK, LIST)
        for (from in modes) {
            for (to in modes) {
                val base = CalendarUiState(mode = from, anchorDate = today, selectedDate = today, weekStart = WeekStart.SUNDAY).anchoredOn(from, today)
                if (to == from) {
                    // 重选当前视图不重新定位：状态原样返回，也不换 Pager 代次。
                    assertSame(base, base.switchedTo(to))
                    continue
                }
                val onToday = base.switchedTo(to)
                onToday.assertAnchoredOnSelected()
                assertReturnToToday(onToday, shown = false)

                val away = LocalDate.of(2026, 12, 2)
                val awayState = CalendarUiState(mode = from, anchorDate = away, selectedDate = away, weekStart = WeekStart.SUNDAY).anchoredOn(from, away)
                    .switchedTo(to)
                awayState.assertAnchoredOnSelected()
                assertReturnToToday(awayState, shown = true)
            }
        }
    }

    @Test
    fun settlingAWeekPageSelectsTodayWhenVisibleOtherwiseTheFirstDay() {
        // 翻到新页：页内有今天选今天，否则选周首日。
        assertEquals(today, week(nextMonday, nextMonday).settledOn(thisMonday, today).selectedDate)
        assertEquals(nextMonday, week(thisMonday, thisMonday).settledOn(nextMonday, today).selectedDate)
        assertEquals(DayOfWeek.MONDAY, week(thisMonday, today).settledOn(thisMonday, today).anchorDate.dayOfWeek)
        // 落回原页（回弹）保留仍在本周的选中日。
        assertEquals(today, week(thisMonday, today).settledOn(thisMonday, today.minusDays(10)).selectedDate)
        assertEquals(thisMonday, week(thisMonday, thisMonday).settledOn(thisMonday, today).selectedDate)
        // 「今」落页带回目标：落在目标周就选中它；目标不在落页周（被手势带到别的周）按普通翻页处理。
        assertEquals(today, week(nextMonday, nextMonday).settledOn(thisMonday, today, landing = today).selectedDate)
        assertEquals(today, week(nextMonday, today).settledOn(thisMonday, today.minusDays(10), landing = today).selectedDate)
        assertEquals(today, week(nextMonday, nextMonday).settledOn(thisMonday, today, landing = nextMonday).selectedDate)
        // 列表没有翻页落定。
        val list = list(today.minusDays(3))
        assertEquals(list, list.settledOn(today.minusDays(3), today))
    }

    @Test
    fun monthWithADayFromNextYearSelectedSwitchesToThatDate() {
        // 2026-12 网格的末行跨年：点选 2027-01-01（周五）后切换，各视图都落在 2027 年并保留它。
        val selected = LocalDate.of(2027, 1, 1)
        val from = month(selected = selected, displayed = YearMonth.of(2026, 12))

        val week = from.switchedTo(WEEK)
        assertEquals(LocalDate.of(2026, 12, 28), week.anchorDate)
        assertEquals("2026年12月" to "第53周", topBarTitle(WEEK, week.anchorDate))
        val list = from.switchedTo(LIST)
        assertEquals("2027年1月" to "", topBarTitle(LIST, list.anchorDate))
        for (state in listOf(week, list)) {
            assertEquals(selected, state.selectedDate)
            state.assertAnchoredOnSelected()
        }
        assertEquals(selected.withDayOfMonth(1), list.switchedTo(MONTH).anchorDate)
    }

    @Test
    fun weekSettledOnAFifthDayKeepsItAsTheAnchorForOtherViews() {
        // 周页里点选了第 5 天（周五 11-27）后翻回同一页（回弹）：选中日保留，切列表以它为阅读起点，切月定位 11 月。
        val friday = LocalDate.of(2026, 11, 27)
        val settled = week(thisMonday, friday).settledOn(thisMonday, friday)
        assertEquals(friday, settled.selectedDate)

        val list = settled.switchedTo(LIST)
        assertEquals(friday, list.anchorDate)
        val month = settled.switchedTo(MONTH)
        assertEquals(LocalDate.of(2026, 11, 1), month.anchorDate)
        for (state in listOf(list, month)) {
            assertEquals(friday, state.selectedDate)
            state.assertAnchoredOnSelected()
        }
    }

    @Test
    fun switchingFromTheFirstOrLastPageKeepsTheSelectedDateVisible() {
        // 周日开周时 2024-01 网格首格是 2023-12-31：切周仍显示它所在的周；列表与周视图同范围，周日起始时同样能定位到它。
        val beforeEpoch = month(selected = PagerEpoch.DATE.minusDays(1), displayed = YearMonth.from(PagerEpoch.DATE))
            .copy(weekStart = WeekStart.SUNDAY)
        val firstWeek = beforeEpoch.switchedTo(WEEK)
        assertEquals(PagerEpoch.DATE.minusDays(1), firstWeek.anchorDate)
        firstWeek.assertAnchoredOnSelected()
        val firstList = beforeEpoch.switchedTo(LIST)
        assertEquals(PagerEpoch.DATE.minusDays(1), firstList.selectedDate)
        assertEquals(PagerEpoch.DATE.minusDays(1), firstList.anchorDate)
        assertEquals("2023年12月" to "", topBarTitle(LIST, firstList.anchorDate))
        firstList.assertAnchoredOnSelected()
        // 周一起始时列表范围自 2024-01-01 起：之前的日期夹到起点。
        val mondayList = beforeEpoch.copy(weekStart = WeekStart.MONDAY).switchedTo(LIST)
        assertEquals(PagerEpoch.DATE, mondayList.selectedDate)
        assertEquals("2024年1月" to "", topBarTitle(LIST, mondayList.anchorDate))
        mondayList.assertAnchoredOnSelected()

        // 末页日期 2064-01-30 超出月视图末页（2063-12）的网格：切月夹到网格内最近的日期；周与列表之间切换保留它。
        val lastDay = lastDay()
        assertEquals(LocalDate.of(2064, 1, 30), lastDay)
        val lastPage = CalendarUiState(mode = LIST, anchorDate = lastDay, selectedDate = lastDay).anchoredOn(LIST, lastDay)
        for (weekStart in WeekStart.entries) {
            val month = lastPage.copy(weekStart = weekStart).switchedTo(MONTH)
            val gridEnd = if (weekStart == WeekStart.MONDAY) LocalDate.of(2064, 1, 6) else LocalDate.of(2064, 1, 5)
            assertEquals(gridEnd, month.selectedDate)
            assertEquals(LocalDate.of(2063, 12, 1), month.anchorDate)
            assertEquals("2063年12月" to "", topBarTitle(MONTH, month.anchorDate))
            month.assertAnchoredOnSelected()
            val week = lastPage.copy(weekStart = weekStart).switchedTo(WEEK)
            assertEquals(lastDay, week.selectedDate)
            week.assertAnchoredOnSelected()
        }
    }

    @Test
    fun changingWeekStartKeepsTheSelectedDateOnScreen() {
        // 周日开周的页 [11-22, 11-28] 点「今」落页：选中今天 11-28。改成周一开周后旧页首 11-22 落到上一周，须改为选中日所在的 11-23 周。
        val sunday = WeekStart.SUNDAY
        val monday = WeekStart.MONDAY
        val returned = week(thisMonday.minusDays(1), thisMonday.minusDays(1), sunday).settledOn(thisMonday.minusDays(1), today, landing = today)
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
        val restored = back.withWeekStart(monday)
        assertEquals(state.pagerGeneration + 2, restored.pagerGeneration)
        assertEquals(state.positionGeneration + 2, restored.positionGeneration)
        assertEquals(state, restored.copy(pagerGeneration = state.pagerGeneration, positionGeneration = state.positionGeneration))
        val unchanged = week(nextMonday, nextMonday)
        assertSame(unchanged, unchanged.withWeekStart(monday))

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

        // 列表不依赖周首日：阅读日期与加载窗口不变，普通页仍按新周首日重建组合。
        val listState = list(LocalDate.of(2026, 12, 2))
        val listChanged = listState.withWeekStart(sunday)
        assertEquals(
            listState.copy(
                weekStart = sunday, pagerGeneration = listState.pagerGeneration + 1,
                positionGeneration = listState.positionGeneration + 1,
            ),
            listChanged,
        )
        listChanged.assertAnchoredOnSelected()

        // 周日开周的首页（2023-12-31 起）改周一开周：旧页首 2023-12-25 早于纪元，Pager 实际只能显示 2024-01-01 起，选中日夹到 2024-01-01。
        val firstSundayWeek = week(PagerEpoch.DATE.minusDays(1), PagerEpoch.DATE.minusDays(1), sunday).withWeekStart(monday)
        assertEquals(PagerEpoch.DATE, firstSundayWeek.anchorDate)
        assertEquals(PagerEpoch.DATE, firstSundayWeek.selectedDate)
        assertEquals("2024年1月" to "第1周", topBarTitle(WEEK, firstSundayWeek.anchorDate))
        firstSundayWeek.assertAnchoredOnSelected()
        // 任一周页（落定后页首对齐周首日）改周首日后，锚点页都是重建后 Pager 实际显示的页，且选中日仍在页内。
        for (start in listOf(PagerEpoch.DATE, LocalDate.of(2026, 1, 1), today, lastDay())) {
            for (from in WeekStart.entries) {
                val before = week(WeekPaging.of(from.dayOfWeek()).startOf(start), start, from)
                before.assertAnchoredOnSelected()
                val changed = before.withWeekStart(WeekStart.entries.first { it != from })
                changed.assertAnchoredOnSelected()
                assertEquals(start, changed.selectedDate)
            }
        }
    }

    private fun lastDay() = PagerEpoch.DATE.plusDays((PagerEpoch.DAYS - 1).toLong())

    private fun WeekStart.dayOfWeek(): DayOfWeek = if (this == WeekStart.MONDAY) DayOfWeek.MONDAY else DayOfWeek.SUNDAY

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
        assertTrue(monday.copy(read = agenda(), loading = true).isInitial(monday))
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
        // 停在今天所在月页：今天必然可见（网格一屏放得下），选中的不是今天也不显示「今」。
        assertReturnToToday(backToNovember, shown = false)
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
        assertReturnToToday(pagedToNovember, shown = false)
        // 「今」跨页正常落到今天所在月：目标日期在网格内 → 选中它，「今」不再显示。
        val landed = month(selected = LocalDate.of(2026, 10, 15)).settledOn(LocalDate.of(2026, 11, 1), today, landing = today)
        assertEquals(today, landed.selectedDate)
        assertEquals(LocalDate.of(2026, 11, 1), landed.anchorDate)
        assertReturnToToday(landed, shown = false)
        // 动画跨过月末午夜：点击时记下的 05-31 是目标，落页时的今天已是 06-01，仍选中 05-31（之后「今」显示）。
        val overMidnight = month(selected = LocalDate.of(2026, 4, 15), displayed = YearMonth.of(2026, 4))
            .settledOn(LocalDate.of(2026, 5, 1), LocalDate.of(2026, 6, 1), landing = LocalDate.of(2026, 5, 31))
        assertEquals(LocalDate.of(2026, 5, 31), overMidnight.selectedDate)
        assertEquals(true, shouldShowReturnToToday(overMidnight.pageDates().let { it.first()..it.last() }, LocalDate.of(2026, 6, 1)))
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
    fun gridTapsOutsideTheCurrentPageAreIgnored() {
        val state = month() // 周一起的 2026-11 网格：10-26 至 12-06
        val page = PagerIdentity(MONTH, WeekStart.MONDAY, state.pagerGeneration)
        assertEquals(LocalDate.of(2026, 12, 6), state.selectPageDate(page, LocalDate.of(2026, 12, 6)).selectedDate)
        assertEquals(LocalDate.of(2026, 10, 26), state.selectPageDate(page, LocalDate.of(2026, 10, 26)).selectedDate)
        // 翻页中途露出的相邻页格子（12-07、10-25）不属于当前页。
        assertEquals(state, state.selectPageDate(page, LocalDate.of(2026, 12, 7)))
        assertEquals(state, state.selectPageDate(page, LocalDate.of(2026, 10, 25)))
        // 旧代次 Pager 的回调作废。
        assertEquals(state, state.selectPageDate(page.copy(generation = page.generation - 1), LocalDate.of(2026, 11, 10)))
        assertEquals(state, state.selectPageDate(PagerIdentity(WEEK, WeekStart.MONDAY, state.pagerGeneration), LocalDate.of(2026, 11, 10)))

        // 周视图：只接受锚点周内的日期。
        val weekState = week(thisMonday, thisMonday)
        val weekPage = PagerIdentity(WEEK, WeekStart.MONDAY, weekState.pagerGeneration)
        assertEquals(today, weekState.selectPageDate(weekPage, today).selectedDate)
        assertEquals(weekState, weekState.selectPageDate(weekPage, nextMonday))
    }

    @Test
    fun jumpToDateReusesTheLoadedAgendaWindowAndRebuildsOtherwise() {
        val state = month().switchedTo(LIST)
        assertTrue(state.agendaStart < state.selectedDate && state.selectedDate < state.agendaEnd)
        // 目标已在加载窗口内：复用窗口，只更新定位目标与选中日（列表不必重建条目，近距离跳转才能滚动过渡）
        val loaded = state.agendaEnd.minusDays(2)
        val near = state.jumpToDate(loaded)
        assertEquals(state.agendaStart, near.agendaStart)
        assertEquals(state.agendaEnd, near.agendaEnd)
        assertEquals(loaded, near.agendaTarget)
        assertEquals(loaded, near.selectedDate)
        // 目标在窗口外：以它为中心重建窗口
        val far = state.agendaEnd.plusDays(20)
        val rebuilt = state.jumpToDate(far)
        assertEquals(far, rebuilt.agendaTarget)
        assertTrue(rebuilt.agendaStart > state.agendaEnd)
        assertTrue(far in rebuilt.agendaStart..rebuilt.agendaEnd)
        // 月、周视图与 showingDate 一致
        for (mode in listOf(WEEK, MONTH)) {
            val other = month().switchedTo(mode)
            assertEquals(other.showingDate(loaded), other.jumpToDate(loaded))
        }
    }

    @Test
    fun showDateAnchorsEveryViewOnTheDate() {
        val target = LocalDate.of(2026, 12, 3)
        for (mode in listOf(WEEK, MONTH, LIST)) {
            val state = month().switchedTo(mode).showingDate(target)

            assertEquals(mode, state.mode)
            assertEquals(target, state.selectedDate)
            when (mode) {
                MONTH -> assertEquals(LocalDate.of(2026, 12, 1), state.anchorDate)
                WEEK -> assertEquals(LocalDate.of(2026, 11, 30), state.anchorDate)
                LIST -> {
                    assertEquals(target, state.anchorDate)
                    assertEquals(target, state.agendaTarget)
                }
            }
            state.assertAnchoredOnSelected()
        }
    }

    @Test
    fun weekPagingKeepsTheAnchorOnTheFirstDayOfItsPage() {
        for (weekStart in listOf(DayOfWeek.MONDAY, DayOfWeek.SUNDAY)) {
            val paging = WeekPaging.of(weekStart)
            assertEquals(weekStart, paging.dateFor(0).dayOfWeek)
            assertEquals(paging.startOf(today), paging.dateFor(paging.pageFor(today)))
            assertTrue(today in paging.dateFor(paging.pageFor(today))..paging.dateFor(paging.pageFor(today)).plusDays(6))
            assertEquals(paging.startOf(today).plusDays(7), paging.dateFor(paging.pageFor(today) + 1))
            assertEquals(paging.startOf(today).minusDays(7), paging.dateFor(paging.pageFor(today) - 1))
            // 纪元之前与最末页之后都夹在有效页范围内。
            assertEquals(0, paging.pageFor(PagerEpoch.DATE.minusDays(1)))
            assertEquals(paging.pageCount - 1, paging.pageFor(PagerEpoch.DATE.plusDays(PagerEpoch.DAYS.toLong() + 10)))
        }
        // 周视图分页边界对齐周首日，与锚点无关；周日起始的首页自 2023-12-31 起。
        assertEquals(thisMonday, WeekPaging.of(DayOfWeek.MONDAY).startOf(today))
        assertEquals(thisMonday.minusDays(1), WeekPaging.of(DayOfWeek.SUNDAY).startOf(today))
        assertEquals(LocalDate.of(2023, 12, 31), WeekPaging.of(DayOfWeek.SUNDAY).dateFor(0))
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

    @Test
    fun agendaWindowExtendsFromEitherEdgeAndStopsOnceADirectionIsFoundEmpty() {
        val start = list(today)
        assertEquals(LocalDate.of(2026, 11, 14), start.agendaStart)
        assertEquals(LocalDate.of(2026, 12, 13), start.agendaEnd)

        // 向未来滚动到边缘：扩展 28 天并记下待核对区间。
        val extended = start.agendaExtended(towardPast = false, towardFuture = true)!!
        assertEquals(LocalDate.of(2026, 11, 14), extended.agendaStart)
        assertEquals(LocalDate.of(2027, 1, 10), extended.agendaEnd)
        assertEquals(listOf(LocalDate.of(2026, 12, 14)..LocalDate.of(2027, 1, 10)), extended.agendaProbes.map { it.added.start..it.added.end })

        // 新增区间里有日程：该方向可以继续自动扩展。
        val busy = extended.copy(read = agenda(listOf(scheduledOn(LocalDate.of(2027, 1, 2)))), zone = TEST_ZONE).agendaProbed()
        assertFalse(busy.agendaEndReached)
        assertTrue(busy.agendaProbes.isEmpty())
        assertNotNull(busy.agendaExtended(towardPast = false, towardFuture = true))

        // 新增区间里没有日程：标记已探明，不再自动扩展；「查看更晚」入口（force）仍可继续。
        val empty = extended.copy(read = agenda(), zone = TEST_ZONE).agendaProbed()
        assertTrue(empty.agendaEndReached)
        assertFalse(empty.agendaStartReached)
        assertNull(empty.agendaExtended(towardPast = false, towardFuture = true))
        val forced = empty.agendaExtended(towardPast = false, towardFuture = true, force = true)!!
        assertEquals(LocalDate.of(2027, 2, 7), forced.agendaEnd)
        assertFalse(forced.agendaEndReached)

        // 两端同时到达边缘：一次扩展两个方向，各自核对；总长超过 85 天时远端（未来）裁掉一天。
        val both = start.agendaExtended(towardPast = true, towardFuture = true)!!
        assertEquals(LocalDate.of(2026, 10, 17), both.agendaStart)
        assertEquals(LocalDate.of(2027, 1, 9), both.agendaEnd)
        val probed = both.copy(read = agenda(listOf(scheduledOn(LocalDate.of(2026, 10, 20)))), zone = TEST_ZONE).agendaProbed()
        assertFalse(probed.agendaStartReached)
        assertTrue(probed.agendaEndReached)

        // 总长超过 85 天时从远端裁掉：窗口始终不超过 85 天。
        var window = start
        repeat(4) { window = window.agendaExtended(towardPast = false, towardFuture = true)!!.let { it.copy(agendaProbes = emptyList()) } }
        assertEquals(85L, window.agendaEnd.toEpochDay() - window.agendaStart.toEpochDay() + 1)
        assertEquals(LocalDate.of(2027, 4, 4), window.agendaEnd)
        assertEquals(LocalDate.of(2027, 1, 10), window.agendaStart)
    }

    @Test
    fun manualMoreRowsExtendEitherReachedEdgeBy28Days() {
        val reached = list(today).copy(agendaStartReached = true, agendaEndReached = true)
        val window = DateWindow(reached.agendaStart, reached.agendaEnd)
        val (earlier, later) = agendaItems(emptyList(), reached.agendaTarget, true, true, window)
            .filterIsInstance<AgendaItem.More>()
        assertFalse(earlier.towardFuture)
        assertTrue(later.towardFuture)

        assertNull(reached.agendaExtended(towardPast = true, towardFuture = true))
        for (row in listOf(earlier, later)) {
            val extended = checkNotNull(reached.agendaExtended(!row.towardFuture, row.towardFuture, force = true))
            if (row.towardFuture) {
                assertEquals(window.start, extended.agendaStart)
                assertEquals(window.end.plusDays(28), extended.agendaEnd)
                assertFalse(extended.agendaEndReached)
            } else {
                assertEquals(window.start.minusDays(28), extended.agendaStart)
                assertEquals(window.end, extended.agendaEnd)
                assertFalse(extended.agendaStartReached)
            }
        }
    }

    @Test
    fun agendaExtensionIsIgnoredOutsideTheListOrWhileLoading() {
        val month = month()
        assertNull(month.agendaExtended(towardPast = false, towardFuture = true))
        assertNull(list(today).copy(loading = true).agendaExtended(towardPast = false, towardFuture = true))
        // 已到日期范围边界：原样返回。
        val atStart = list(PagerEpoch.DATE)
        assertNull(atStart.agendaExtended(towardPast = true, towardFuture = false))
    }

    @Test
    fun agendaVisibleDayBecomesTheSelectedDateAndMovesNothingElse() {
        val state = list(today)
        val scrolled = state.agendaShowing(today.plusDays(9))
        assertEquals(today.plusDays(9), scrolled.selectedDate)
        assertEquals(today.plusDays(9), scrolled.anchorDate)
        assertEquals(state.agendaStart, scrolled.agendaStart)
        assertEquals(state.agendaTarget, scrolled.agendaTarget)
        assertReturnToToday(scrolled, shown = true)
        assertReturnToToday(state.agendaShowing(today), shown = false)
        // 列表里的点选（加载窗口内）同样跟随为锚点；窗口外忽略。
        val page = PagerIdentity(LIST, WeekStart.MONDAY, state.pagerGeneration)
        assertEquals(today.plusDays(2), state.selectPageDate(page, today.plusDays(2)).anchorDate)
        assertEquals(state, state.selectPageDate(page, today.plusDays(40)))
    }

    @Test
    fun agendaJumpWaitsForRefreshAndReusesItsLoadedWindow() = runBlocking {
        val fixture = JumpFixture(today)
        val initial = fixture.state.value.copy(loading = true)
        fixture.state.value = initial
        val refreshing = CompletableDeferred<Unit>()
        val preparation = fixture.preparation(awaitReload = { refreshing.await() }) { _, _ ->
            error("同窗刷新完成后应复用数据")
        }
        val target = today.plusDays(5)
        val pending = async(start = CoroutineStart.UNDISPATCHED) {
            preparation.prepare(fixture.pager, fixture.request(target))
        }
        assertFalse(pending.isCompleted)
        assertSame(initial, fixture.state.value)
        val loaded = initial.copy(loading = false, read = agenda(listOf(scheduledOn(target))))
        fixture.state.value = loaded
        refreshing.complete(Unit)
        val prepared = checkNotNull(pending.await())
        assertSame(loaded, fixture.state.value)
        assertSame(loaded.read, prepared.read)

        fixture.state.value = loaded.copy(showLunar = false)
        val committed = checkNotNull(preparation.commit(prepared))
        assertEquals(target, committed.anchorDate)
        assertEquals(target, committed.selectedDate)
        assertEquals(target, committed.agendaTarget)
        assertEquals(loaded.windowStart, committed.windowStart)
        assertEquals(loaded.windowEnd, committed.windowEnd)
        assertSame(loaded.read, committed.read)
        assertFalse(committed.showLunar)
    }

    @Test
    fun agendaJumpRebuildsOnlyAtCommitAndRetriesIfRefreshMakesQueryStale() = runBlocking {
        val fixture = JumpFixture(today)
        val initial = fixture.state.value
        val target = today.plusDays(100)
        val first = CompletableDeferred<AgendaRead>()
        var queries = 0
        val newest = agenda(listOf(scheduledOn(target)))
        val preparation = fixture.preparation { window, _ ->
            assertEquals(DateWindow(target.minusDays(14), target.plusDays(15)), window)
            if (++queries == 1) first.await() else newest
        }
        val pending = async(start = CoroutineStart.UNDISPATCHED) {
            preparation.prepare(fixture.pager, fixture.request(target))
        }
        assertSame(initial, fixture.state.value)
        fixture.revision = AgendaDataRevision(reload = 1, data = 1)
        first.complete(agenda())
        val prepared = checkNotNull(pending.await())
        assertEquals(2, queries)
        assertSame(initial, fixture.state.value)
        val committed = checkNotNull(preparation.commit(prepared))
        assertEquals(target, committed.selectedDate)
        assertEquals(target, committed.agendaTarget)
        assertEquals(prepared.window.start, committed.agendaStart)
        assertEquals(prepared.window.end, committed.agendaEnd)
        assertEquals(prepared.window.start, committed.windowStart)
        assertEquals(prepared.window.end, committed.windowEnd)
        assertSame(newest, committed.read)
        assertFalse(committed.agendaStartReached)
        assertFalse(committed.agendaEndReached)
    }

    @Test
    fun olderAgendaJumpCannotOverrideNewRequestOrCommittedWindow() = runBlocking {
        val fixture = JumpFixture(today)
        val oldTarget = today.plusDays(100)
        val newTarget = today.minusDays(100)
        val oldData = CompletableDeferred<AgendaRead>()
        val preparation = fixture.preparation { window, _ ->
            if (oldTarget in window) oldData.await() else agenda(listOf(scheduledOn(newTarget)))
        }
        val old = async(start = CoroutineStart.UNDISPATCHED) {
            preparation.prepare(fixture.pager, fixture.request(oldTarget))
        }
        val request = fixture.request(newTarget)
        val newer = checkNotNull(preparation.prepare(fixture.pager, request))
        fixture.state.value = checkNotNull(preparation.commit(newer))
        oldData.complete(agenda(listOf(scheduledOn(oldTarget))))
        assertNull(old.await())
        assertEquals(newTarget, fixture.state.value.selectedDate)
        assertEquals(newer.window.start, fixture.state.value.windowStart)
        assertEquals(newer.window.end, fixture.state.value.windowEnd)
    }

    @Test
    fun lateDataAfterAgendaJumpCancellationAndQueryFailureLeaveReadingPositionIntact() = runBlocking {
        val fixture = JumpFixture(today)
        val initial = fixture.state.value
        val target = today.plusDays(100)
        val lateData = CompletableDeferred<AgendaRead>()
        val preparation = fixture.preparation { _, _ ->
            withContext(NonCancellable) { lateData.await() }
        }
        val request = fixture.request(target)
        val pending = async(start = CoroutineStart.UNDISPATCHED) {
            try {
                preparation.prepare(fixture.pager, request)?.let { fixture.state.value = checkNotNull(preparation.commit(it)) }
            } finally {
                preparation.finish(request)
            }
        }
        pending.cancel()
        lateData.complete(agenda(listOf(scheduledOn(target))))
        pending.cancelAndJoin()
        assertSame(initial, fixture.state.value)
        val failing = fixture.preparation { _, _ -> throw IllegalStateException("窗口查询失败") }
        assertNull(failing.prepare(fixture.pager, fixture.request(target)))
        assertSame(initial, fixture.state.value)
    }

    @Test
    fun agendaJumpCommitRejectsNewDataRevisionAndPagerChanges() = runBlocking {
        val fixture = JumpFixture(today)
        val target = today.plusDays(100)
        val preparation = fixture.preparation { _, _ -> agenda() }
        val request = fixture.request(target)
        val prepared = checkNotNull(preparation.prepare(fixture.pager, request))
        fixture.revision = AgendaDataRevision(reload = 1, data = 0)
        assertNull(preparation.commit(prepared))
        val refreshed = checkNotNull(preparation.prepare(fixture.pager, request))
        fixture.state.value = fixture.state.value.switchedTo(MONTH).switchedTo(LIST)
        assertNull(preparation.commit(refreshed))
        assertEquals(today, fixture.state.value.selectedDate)
    }

    private class JumpFixture(date: LocalDate) {
        val pager = PagerIdentity(LIST, WeekStart.MONDAY, 0)
        val state = MutableStateFlow(
            CalendarUiState(zone = TEST_ZONE).anchoredOn(LIST, date).let {
                it.copy(windowStart = it.agendaStart, windowEnd = it.agendaEnd, agendaStartReached = true, agendaEndReached = true)
            },
        )
        var revision = AgendaDataRevision(reload = 0, data = 0)
        fun request(date: LocalDate) = AgendaJumpRequest(date, AgendaJumpSource.ACTIVE)
        fun preparation(
            awaitReload: suspend () -> Unit = { error("没有待完成的刷新") },
            query: suspend (DateWindow, java.time.ZoneId) -> AgendaRead,
        ) = AgendaJumpPreparation(state, { revision }, { revision }, awaitReload, query, { TEST_ZONE })
    }

    private fun scheduledOn(date: LocalDate): ResolvedOccurrence {
        val start = date.atTime(9, 0).atZone(TEST_ZONE).toInstant()
        return occurrence("e", InstantRange(start, start.plusSeconds(3600)))
    }
}

private val TEST_ZONE = java.time.ZoneId.of("Asia/Shanghai")
