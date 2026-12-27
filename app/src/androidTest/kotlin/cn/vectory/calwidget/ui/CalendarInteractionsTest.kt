package cn.vectory.calwidget.ui

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import cn.vectory.calwidget.core.domain.MonthGrid
import cn.vectory.calwidget.core.series.ResolvedOccurrence
import cn.vectory.calwidget.core.model.Event
import cn.vectory.calwidget.core.model.SyncStatus
import cn.vectory.calwidget.ui.calendar.MonthCallbacks
import cn.vectory.calwidget.ui.calendar.MonthView
import java.time.DayOfWeek
import android.Manifest
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertWidthIsAtLeast
import androidx.compose.ui.test.click
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipe
import androidx.compose.ui.test.swipeLeft
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.activity.ComponentActivity
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cn.vectory.calwidget.MainActivity
import cn.vectory.calwidget.core.model.EventDraft
import cn.vectory.calwidget.core.model.EventTiming
import cn.vectory.calwidget.core.model.WeekStart
import cn.vectory.calwidget.di.AppGraph
import cn.vectory.calwidget.ui.calendar.CalendarUiState
import cn.vectory.calwidget.ui.calendar.CalendarTopBar
import cn.vectory.calwidget.ui.calendar.CalendarViewMode
import cn.vectory.calwidget.ui.calendar.SyncStatusUi
import cn.vectory.calwidget.ui.calendar.TopBarCallbacks
import cn.vectory.calwidget.ui.calendar.topBarTitle
import cn.vectory.calwidget.ui.calendar.weekDates
import cn.vectory.calwidget.ui.common.EventText
import cn.vectory.calwidget.ui.theme.CalWidgetTheme
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId
import kotlin.math.abs
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CalendarInteractionsTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext

    @Test
    fun failureAndViewControlsStackAt360dpAndDoubleFontScale() {
        compose.setContent {
            val density = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(density.density, 2f)) {
                CalWidgetTheme(darkTheme = false) {
                    Box(Modifier.width(360.dp)) {
                        CalendarTopBar(
                            title = "2026年11月",
                            subtitle = "",
                            mode = CalendarViewMode.MONTH,
                            sync = SyncStatusUi(hasAccount = true, lastSyncHadProblems = true),
                            callbacks = TopBarCallbacks({}, {}, {}),
                        )
                    }
                }
            }
        }

        val title = compose.onNodeWithText("2026年11月").assertIsDisplayed().fetchSemanticsNode()
        val sync = compose.onNodeWithContentDescription("同步失败，查看原因")
            .assertIsDisplayed().assertHeightIsAtLeast(48.dp).assertWidthIsAtLeast(48.dp).fetchSemanticsNode()
        val mode = compose.onNodeWithContentDescription("切换到周视图")
            .assertIsDisplayed().assertHeightIsAtLeast(48.dp).assertWidthIsAtLeast(48.dp).fetchSemanticsNode()
        assertTrue(title.boundsInRoot.bottom <= sync.boundsInRoot.top)
        assertTrue(sync.boundsInRoot.right < mode.boundsInRoot.left)
        assertTrue(sync.boundsInRoot.center.y == mode.boundsInRoot.center.y)
    }

    @Test
    fun tappingTheViewCapsuleCyclesMonthWeekListAndBack() {
        grantNotifications()
        val today = LocalDate.now()
        val weekStart = weekStartOf(today)
        ActivityScenario.launch(MainActivity::class.java).use {
            monthPage(today).assertIsDisplayed()
            compose.onNodeWithText(topBarTitle(CalendarViewMode.MONTH, today.withDayOfMonth(1)).first).assertIsDisplayed()

            compose.onNodeWithContentDescription("切换到周视图").performClick()
            weekPage(weekStart).assertIsDisplayed()
            compose.onNodeWithText(topBarTitle(CalendarViewMode.WEEK, weekStart).second).assertIsDisplayed()

            compose.onNodeWithContentDescription("切换到列表视图").performClick()
            compose.onNodeWithTag("列表").assertIsDisplayed()
            compose.onNodeWithContentDescription("切换到月视图").assertIsDisplayed()

            compose.onNodeWithContentDescription("切换到月视图").performClick()
            monthPage(today).assertIsDisplayed()
            compose.onNodeWithContentDescription("切换到周视图").assertIsDisplayed()
        }
    }

    @Test
    fun returnToTodayKeepsPrimaryFabAnchoredAndSelectsToday() {
        grantNotifications()
        val today = LocalDate.now()
        val returnLabel = "回到今天，${EventText.monthDay(today)}"
        val returnButton = compose.onNodeWithContentDescription(returnLabel)
        val newEventButton = compose.onNode(hasContentDescription("新建日程") and hasClickAction())
        ActivityScenario.launch(MainActivity::class.java).use {
            monthCell(today).assertIsSelected()
            returnButton.assertDoesNotExist()
            val anchor = newEventButton.assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            val density = compose.density
            assertEquals(with(density) { 56.dp.toPx() }, anchor.width, 1f)
            assertEquals(with(density) { 56.dp.toPx() }, anchor.height, 1f)

            // 月视图严格一屏：停在今天所在月时今天必然可见，选中的不是今天也不显示「今」。
            val other = today.withDayOfMonth(if (today.dayOfMonth == 15) 16 else 15)
            monthCell(other).performClick()
            compose.onNodeWithContentDescription("关闭").performClick()
            compose.waitForIdle()
            monthCell(other).assertIsSelected()
            returnButton.assertDoesNotExist()

            // 翻到别的月份：「今」出现在 + 按钮正上方，FAB 不动；点它回到今天所在月并选中今天。
            // 每次都在当前显示的页上滑（上一页滑出屏幕后不能再在它上面注入触摸）。
            val thisMonth = monthPage(today)
            var shownMonth = today
            repeat(monthSwipesUntilTodayHidden(today)) {
                monthPage(shownMonth).performTouchInput { swipeLeft() }
                shownMonth = shownMonth.plusMonths(1)
            }
            returnButton.assertIsDisplayed()
            val shown = returnButton.fetchSemanticsNode().boundsInRoot
            assertEquals(with(density) { 44.dp.toPx() }, shown.width, 1f)
            assertEquals(with(density) { 44.dp.toPx() }, shown.height, 1f)
            assertEquals(anchor.center.x, shown.center.x, 1f)
            assertEquals(with(density) { 12.dp.toPx() }, anchor.top - shown.bottom, 1f)
            assertEquals(anchor, newEventButton.fetchSemanticsNode().boundsInRoot)

            returnButton.performTouchInput { click() }
            compose.waitForIdle()
            thisMonth.assertIsDisplayed()
            monthCell(today).assertIsSelected()
            monthCell(other).assertIsNotSelected()
            returnButton.assertDoesNotExist()
            assertEquals(anchor, newEventButton.fetchSemanticsNode().boundsInRoot)
        }
    }

    @Test
    fun monthFitsTheScreenWithoutScrolling() {
        grantNotifications()
        val today = LocalDate.now()
        withTestCalendars(context, listOf("满月测试")) { ids ->
            val calendarId = ids.single()
            // 本月每一天都有 5 条日程：仍然一屏放完，放不下的日程折算成「+N」，网格没有纵向滚动。
            val first = today.withDayOfMonth(1)
            // 高屏设备五条仍可能全部放下，首日额外填入十条保证溢出。
            repeat(10) { timed(calendarId, "额外排期$it", first, 13 + it, 0) }
            (0 until 150).forEach { index -> timed(calendarId, "排期$index", first.plusDays((index / 5).toLong()), 8 + index % 5, 0) }
            ActivityScenario.launch(MainActivity::class.java).use {
                monthPage(today).assertIsDisplayed()
                // 日程异步加载：等 1 日的「+N」出现后再量几何。
                val overflow = hasTestTag("月溢出-$first") and hasAnyAncestor(hasTestTag("月历页-${YearMonth.from(today)}"))
                compose.waitUntil(5_000) { compose.onAllNodes(overflow).fetchSemanticsNodes().isNotEmpty() }
                compose.waitForIdle()
                val fab = newEventFab().getUnclippedBoundsInRoot()
                compose.onNode(overflow).assertIsDisplayed()
                // 日期格没有滚动动作：整月严格一屏；今天所在格完整落在悬浮按钮上方。
                compose.onNode(hasTestTag("日期格-$today") and hasScrollAction()).assertDoesNotExist()
                val cell = monthCell(today).assertIsDisplayed().getUnclippedBoundsInRoot()
                assertTrue("网格应完整落在悬浮按钮上方：$cell vs $fab", cell.bottom <= fab.top + 1.dp)
            }
        }
    }

    @Test
    fun slowMonthDragSnapsBackOrAdvancesByDistance() {
        grantNotifications()
        val today = LocalDate.now()
        ActivityScenario.launch(MainActivity::class.java).use {
            val initial = monthPage(today).getUnclippedBoundsInRoot().left
            fun drag(fraction: Float) {
                monthPage(today).performTouchInput {
                    val start = center.copy(x = width * 0.8f)
                    swipe(start, start.copy(x = start.x - width * fraction), durationMillis = 1800)
                }
            }
            drag(0.2f)
            assertEquals(initial.value, monthPage(today).getUnclippedBoundsInRoot().left.value, 1f)
            drag(0.42f)
            assertEquals(initial.value, monthPage(today.plusMonths(1)).getUnclippedBoundsInRoot().left.value, 1f)
        }
    }

    @Test
    fun returnToTodayAnimatesAcrossPages() {
        grantNotifications()
        val today = LocalDate.now()
        val weekStart = weekStartOf(today)
        for (mode in listOf(CalendarViewMode.MONTH, CalendarViewMode.WEEK)) {
            ActivityScenario.launch(MainActivity::class.java).use {
                if (mode != CalendarViewMode.MONTH) cycleTo(CalendarViewMode.MONTH, mode)
                val destination = if (mode == CalendarViewMode.MONTH) monthPage(today) else weekPage(weekStart)
                val base = destination.getUnclippedBoundsInRoot()
                val fabAnchor = newEventFab().fetchSemanticsNode().boundsInRoot
                val swipes = if (mode == CalendarViewMode.MONTH) monthSwipesUntilTodayHidden(today) else 1
                var shownDate = if (mode == CalendarViewMode.MONTH) today else weekStart
                repeat(swipes) {
                    page(mode, shownDate).performTouchInput { swipeLeft() }
                    shownDate = if (mode == CalendarViewMode.MONTH) shownDate.plusMonths(1) else shownDate.plusWeeks(1)
                }
                returnButton(today).assertIsDisplayed()
                // 相隔两页时「今天页」已不在 Pager 的组合范围内（只组合当前页 ±1），起点按页宽推算，且只断言落点、不断言中途位移。
                val pageWidth = base.right - base.left
                val before = if (swipes == 1) destination.getUnclippedBoundsInRoot().left else base.left - pageWidth * swipes
                assertTrue(before < base.left - pageWidth * 0.9f)

                compose.mainClock.autoAdvance = false
                try {
                    returnButton(today).performClick()
                    compose.mainClock.advanceTimeBy(96)
                    if (swipes == 1) {
                        val mid = destination.getUnclippedBoundsInRoot().left
                        assertTrue("$mode 未发生中间位移，点击前 $before，中间 $mid，落点 $base.left", mid > before + 1.dp && mid < base.left - 1.dp)
                    }
                    compose.mainClock.advanceTimeBy(600)
                } finally {
                    compose.mainClock.autoAdvance = true
                }

                destination.assertIsDisplayed()
                assertEquals(base.left.value, destination.getUnclippedBoundsInRoot().left.value, 1f)
                compose.onNodeWithText(topBarTitle(mode, if (mode == CalendarViewMode.MONTH) today.withDayOfMonth(1) else weekStart).first).assertIsDisplayed()
                if (mode == CalendarViewMode.WEEK) {
                    compose.onNodeWithText(topBarTitle(mode, weekStart).second).assertIsDisplayed()
                }
                monthOrWeekCellSelected(mode, today, weekStart)
                returnButton(today).assertDoesNotExist()
                assertEquals(fabAnchor, newEventFab().fetchSemanticsNode().boundsInRoot)
            }
        }
    }

    @Test
    fun farReturnCanBeInterruptedAndRetried() {
        grantNotifications()
        val today = LocalDate.now()
        val settings = AppGraph.settingsRepository
        val original = runBlocking { settings.current().weekStart }
        ActivityScenario.launch(MainActivity::class.java).use {
            cycleTo(CalendarViewMode.MONTH, CalendarViewMode.WEEK)
            var away = weekStartOf(today)
            repeat(5) {
                page(CalendarViewMode.WEEK, away).performTouchInput { swipeLeft() }
                away = away.plusWeeks(1)
                compose.onNodeWithText(topBarTitle(CalendarViewMode.WEEK, away).second).assertIsDisplayed()
            }
            val settledX = page(CalendarViewMode.WEEK, away).getUnclippedBoundsInRoot().left
            compose.mainClock.autoAdvance = false
            try {
                returnButton(today).performClick()
                compose.mainClock.advanceTimeBy(80)
                // 远距离回今先瞬移到目标附近再动画：在紧邻今天的那一周上滑，接管动画并把它推向更远的一周。
                page(CalendarViewMode.WEEK, weekStartOf(today).plusWeeks(1)).performTouchInput { swipeLeft(durationMillis = 96) }
                compose.mainClock.advanceTimeBy(600)
            } finally {
                compose.mainClock.autoAdvance = true
            }
            val userPage = (1L..5L).map { weekStartOf(today).plusWeeks(it) }.single { date ->
                page(CalendarViewMode.WEEK, date).getUnclippedBoundsIfPresent()
                    ?.let { abs(it - settledX.value) < 1f } == true
            }
            compose.onNodeWithText(topBarTitle(CalendarViewMode.WEEK, userPage).second).assertIsDisplayed()
            returnButton(today).assertIsDisplayed()

            // 切换模式时取消旧请求：列表以仍在显示的那一周的首日为阅读起点（该日没有日程时是一行提示）。
            compose.mainClock.autoAdvance = false
            try {
                val jumpAction = returnButton(today).fetchSemanticsNode().config[SemanticsActions.OnClick].action
                compose.runOnUiThread { checkNotNull(jumpAction).invoke() }
                compose.mainClock.advanceTimeBy(64)
                compose.onNodeWithContentDescription("切换到列表视图").performClick()
                compose.mainClock.advanceTimeBy(600)
            } finally {
                compose.mainClock.autoAdvance = true
            }
            compose.waitForIdle()
            compose.onNodeWithContentDescription("切换到月视图").assertIsDisplayed()
            compose.onNode(hasTestTag("列表提示-$userPage") or hasTestTag("列表日期-$userPage")).assertIsDisplayed()

            // 改周首日也重建 Pager，旧请求不能在新 Pager 上执行。
            cycleTo(CalendarViewMode.LIST, CalendarViewMode.WEEK)
            val flipped = if (original == WeekStart.MONDAY) java.time.DayOfWeek.SUNDAY else java.time.DayOfWeek.MONDAY
            try {
                compose.mainClock.autoAdvance = false
                returnButton(today).performClick()
                compose.mainClock.advanceTimeBy(64)
                runBlocking {
                    settings.update { it.copy(weekStart = if (original == WeekStart.MONDAY) WeekStart.SUNDAY else WeekStart.MONDAY) }
                }
                // 新周首日下选中日所在的周：Pager 重建后落在这页，旧请求不会把它带到今天。
                val expectedPage = userPage.with(java.time.temporal.TemporalAdjusters.previousOrSame(flipped))
                compose.waitUntil(5_000) {
                    compose.mainClock.advanceTimeByFrame()
                    page(CalendarViewMode.WEEK, expectedPage).getUnclippedBoundsIfPresent() != null
                }
                compose.mainClock.advanceTimeBy(600)
                returnButton(today).assertIsDisplayed()
            } finally {
                compose.mainClock.autoAdvance = true
                runBlocking { settings.update { it.copy(weekStart = original) } }
            }
            returnButton(today).performClick()
            compose.waitForIdle()
            returnButton(today).assertDoesNotExist()
            // 周首日已恢复为原设置：今天落在按原周首日起始的那一周。
            weekPage(weekStartOf(today)).assertIsDisplayed()
        }
    }

    @Test
    fun listReturnToTodayScrollsBackToToday() {
        grantNotifications()
        val today = LocalDate.now()
        withTestCalendars(context, listOf("列表回今测试")) { ids ->
            val calendarId = ids.single()
            (0 until 8).forEach { index ->
                timed(calendarId, "日程$index", today.plusDays(index * 2L), 9, 0)
            }
            ActivityScenario.launch(MainActivity::class.java).use {
                cycleTo(CalendarViewMode.MONTH, CalendarViewMode.LIST)
                val todayHeading = hasTestTag("列表日期-$today")
                compose.waitUntil(5_000) { compose.onAllNodes(todayHeading).fetchSemanticsNodes().isNotEmpty() }
                compose.onNode(todayHeading).assertIsDisplayed()
                returnButton(today).assertDoesNotExist()
                val fab = newEventFab().fetchSemanticsNode().boundsInRoot

                compose.onNodeWithTag("列表").performTouchInput { swipeUp(); swipeUp() }
                compose.waitForIdle()
                compose.onNodeWithTag("列表日期-$today").assertDoesNotExist()
                returnButton(today).assertIsDisplayed()

                returnButton(today).performClick()
                compose.waitForIdle()
                compose.onNode(todayHeading).assertIsDisplayed()
                returnButton(today).assertDoesNotExist()
                assertEquals(fab, newEventFab().fetchSemanticsNode().boundsInRoot)
            }
        }
    }

    @Test
    fun listReturnToTodayHidesWhileTodayIsStillOnScreen() {
        grantNotifications()
        val today = LocalDate.now()
        withTestCalendars(context, listOf("列表可见测试")) { ids ->
            val calendarId = ids.single()
            // 今天之前十二天、之后九天各一条：往前翻能看到今天的日程仍在屏幕里，再往前才把它顶出屏幕。
            (-12..9).forEach { offset -> timed(calendarId, "日程$offset", today.plusDays(offset.toLong()), 9, 0) }
            ActivityScenario.launch(MainActivity::class.java).use {
                cycleTo(CalendarViewMode.MONTH, CalendarViewMode.LIST)
                compose.waitUntil(5_000) { compose.onAllNodes(hasTestTag("列表日期-$today")).fetchSemanticsNodes().isNotEmpty() }
                compose.waitForIdle()
                compose.onNodeWithTag("列表日期-$today").assertIsDisplayed()
                returnButton(today).assertDoesNotExist()

                // 翻到前两天的日程：今天仍在屏幕里（不在最顶），「今」不显示；再翻到十天前，今天完全离开屏幕后才出现。
                val list = compose.onNodeWithTag("列表")
                list.performScrollToNode(hasTestTag("列表日期-${today.minusDays(2)}"))
                compose.waitForIdle()
                compose.onNodeWithTag("列表日期-$today").assertIsDisplayed()
                returnButton(today).assertDoesNotExist()
                list.performScrollToNode(hasTestTag("列表日期-${today.minusDays(10)}"))
                compose.waitForIdle()
                compose.onNodeWithTag("列表日期-$today").assertDoesNotExist()
                returnButton(today).assertIsDisplayed()
            }
        }
    }

    @Test
    fun monthAndWeekShowChipsAndOverflowOpensTheList() {
        grantNotifications()
        val today = LocalDate.now()
        withTestCalendars(context, listOf("色块测试")) { ids ->
            val calendarId = ids.single()
            // 今天 12 条定时日程（任何常见屏幕高度的周格与月格都放不下）+ 明天一条全天。
            (0 until 12).forEach { index ->
                timed(calendarId, if (index == 0) "今日会诊" else "排期$index", today, 8 + index / 4, (index % 4) * 15)
            }
            AppGraph.events.create(calendarId, EventDraft("测试休假", EventTiming.AllDay(today.plusDays(1), today.plusDays(2))))
            ActivityScenario.launch(MainActivity::class.java).use {
                val monthTag = "月历页-${YearMonth.from(today)}"
                // 月视图色块名称优先（不带时间）。
                chip("今日会诊", monthTag).assertIsDisplayed()
                chip("排期1", monthTag).assertIsDisplayed()
                chip("测试休假", monthTag).assertIsDisplayed()
                // 月格放不下的日程折算成「+N」。
                compose.onNode(hasTestTag("月溢出-$today") and hasAnyAncestor(hasTestTag(monthTag))).assertIsDisplayed()

                // 周视图色块溢出：今天那格显示「+N」，点击进入列表并定位到今天。
                cycleTo(CalendarViewMode.MONTH, CalendarViewMode.WEEK)
                val weekTag = "周历页-${weekStartOf(today)}"
                chip("08:00 今日会诊", weekTag).assertIsDisplayed()
                compose.onNode(hasTestTag("周溢出-$today")).assertIsDisplayed().performClick()
                compose.onNodeWithContentDescription("切换到月视图").assertIsDisplayed()
                compose.onNodeWithTag("列表日期-$today").assertIsDisplayed()

                // 点色块进只读查看；返回后回到月视图。
                cycleTo(CalendarViewMode.LIST, CalendarViewMode.MONTH)
                chip("今日会诊", monthTag).performClick()
                compose.onNodeWithContentDescription("编辑").assertIsDisplayed()
                instrumentation.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK)
                compose.waitForIdle()
                compose.onNodeWithContentDescription("编辑").assertDoesNotExist()
                monthPage(today).assertIsDisplayed()
            }
        }
    }

    @Test
    fun weekMiniMonthDayTapJumpsToThatWeek() {
        grantNotifications()
        val today = LocalDate.now()
        ActivityScenario.launch(MainActivity::class.java).use {
            cycleTo(CalendarViewMode.MONTH, CalendarViewMode.WEEK)
            val thisWeek = weekStartOf(today)
            weekPage(thisWeek).assertIsDisplayed()
            // 末格小月历与顶栏同月（本周周四所在月）：点一个同月、与今天相隔一周以上的日期，翻到它所在的周并选中它。
            val monthStart = thisWeek.plusDays(3).withDayOfMonth(1)
            val target = generateSequence(monthStart) { it.plusDays(1) }
                .takeWhile { it.month == monthStart.month }
                .firstOrNull { it.isAfter(today.plusDays(6)) || it.isBefore(today.minusDays(6)) }
                ?: monthStart
            // 相邻周页会被 Pager 预先组合，同名日期节点不止一个：限定在当前周页内。
            compose.onNode(
                hasContentDescription("${EventText.monthDay(target)}，翻到该周") and hasAnyAncestor(hasTestTag("周历页-$thisWeek")),
            ).assertIsDisplayed().performClick()
            compose.waitForIdle()
            val targetWeek = target.with(java.time.temporal.TemporalAdjusters.previousOrSame(thisWeek.dayOfWeek))
            weekPage(targetWeek).assertIsDisplayed()
            compose.onNodeWithText(topBarTitle(CalendarViewMode.WEEK, targetWeek).second).assertIsDisplayed()
            compose.onNodeWithTag("周格-$target").assertIsSelected()
            returnButton(today).assertIsDisplayed()

            // 「今」回到本周。
            returnButton(today).performClick()
            compose.waitForIdle()
            weekPage(thisWeek).assertIsDisplayed()
            returnButton(today).assertDoesNotExist()
        }
    }

    @Test
    fun monthKeepsSingleLineChipsAndFoldsOverflowInShortRows() {
        // 高度受限（横屏、分屏）：每周等高（64dp，与日程数无关），色块区 44dp。色块与周视图同高（20dp、单行、名称优先）：
        // 两条放得下，第三条折算进「+N」。
        val today = LocalDate.of(2026, 11, 29)
        val month = YearMonth.from(today)
        val weeks = MonthGrid.cells(month, DayOfWeek.MONDAY)
        val zone = ZoneId.systemDefault()
        fun scheduled(id: String, date: LocalDate, hour: Int, title: String): ResolvedOccurrence {
            val start = date.atTime(hour, 0).atZone(zone).toInstant()
            val event = Event(
                id = id, calendarId = "cal", uid = "uid-$id", remoteHref = null, etag = null, icalendarData = "", summary = title,
                description = null, location = null, isAllDay = false, startEpochMs = start.toEpochMilli(),
                endEpochMs = start.toEpochMilli() + 3_600_000, allDayStartDate = null, allDayEndDateExcl = null, timezoneId = null,
                isFloating = false, rrule = null, recurrenceId = null, reminderMinutes = null, syncStatus = SyncStatus.CLEAN,
                conflictRemoteIcs = null, conflictRemoteEtag = null, conflictRemoteDeleted = false, lastError = null, deletedAtMs = null,
                createdAtMs = 0, updatedAtMs = 0,
            )
            return timedOccurrence(event, start, start.plusSeconds(3600))
        }
        val single = LocalDate.of(2026, 11, 3) // 周二：第 45 周
        val pair = LocalDate.of(2026, 11, 12) // 周四：第 46 周
        val busy = LocalDate.of(2026, 11, 18) // 周三：第 47 周
        val items = listOf(
            scheduled("s", single, 9, "会诊"),
            scheduled("p1", pair, 10, "排期一"), scheduled("p2", pair, 11, "排期二"),
            scheduled("b1", busy, 13, "排期三"), scheduled("b2", busy, 14, "排期四"), scheduled("b3", busy, 15, "排期五"),
        )
        compose.setContent {
            CalWidgetTheme(darkTheme = false) {
                MonthView(
                    month = month, weeks = weeks, showLunar = false, today = today, selectedDate = today, read = testAgenda(items), zone = zone,
                    callbacks = MonthCallbacks(onSelect = {}, onCreateAt = {}, onOpenDetail = { }, onOverflow = {}),
                    modifier = Modifier.fillMaxWidth().height(480.dp),
                )
            }
        }
        // 一条日程：单行色块显示名称，没有「+N」。
        compose.onNodeWithText("会诊").assertIsDisplayed()
        compose.onNodeWithTag("月溢出-$single").assertDoesNotExist()
        // 两条日程：两条单行色块都放得下。
        compose.onNodeWithText("排期一").assertIsDisplayed()
        compose.onNodeWithText("排期二").assertIsDisplayed()
        compose.onNodeWithTag("月溢出-$pair").assertDoesNotExist()
        // 三条日程：放不下第三条（还要给「+N」留位），只剩第一条与「+N」。
        compose.onNodeWithText("排期三").assertIsDisplayed()
        compose.onNodeWithText("排期四").assertDoesNotExist()
        compose.onNodeWithText("排期五").assertDoesNotExist()
        compose.onNodeWithTag("月溢出-$busy").assertIsDisplayed()
    }

    private fun timed(calendarId: String, summary: String, date: LocalDate, hour: Int, minute: Int) {
        val zone = ZoneId.systemDefault()
        val start = date.atTime(hour, minute).atZone(zone).toInstant()
        AppGraph.events.create(calendarId, EventDraft(summary, EventTiming.Timed(start, start.plusSeconds(30 * 60))))
    }

    private fun chip(text: String, pageTag: String) = compose.onNode(hasText(text, substring = true) and hasAnyAncestor(hasTestTag(pageTag)))

    private fun monthOrWeekCellSelected(mode: CalendarViewMode, date: LocalDate, weekStart: LocalDate) {
        if (mode == CalendarViewMode.MONTH) monthCell(date).assertIsSelected() else compose.onNodeWithTag("周格-$date").assertIsSelected()
    }

    private fun cycleTo(from: CalendarViewMode, to: CalendarViewMode) {
        var mode = from
        while (mode != to) {
            compose.onNodeWithContentDescription("切换到${mode.next.label}视图").performClick()
            mode = mode.next
        }
        compose.onNodeWithContentDescription("切换到${to.next.label}视图").assertIsDisplayed()
    }

    private fun page(mode: CalendarViewMode, start: LocalDate) = compose.onNodeWithTag(
        if (mode == CalendarViewMode.MONTH) "月历页-${YearMonth.from(start)}" else "周历页-$start",
    )

    private fun monthPage(date: LocalDate) = page(CalendarViewMode.MONTH, date)

    private fun weekPage(weekStart: LocalDate) = page(CalendarViewMode.WEEK, weekStart)

    private fun monthCell(date: LocalDate) = compose.onNode(
        hasTestTag("日期格-$date") and hasAnyAncestor(hasTestTag("月历页-${YearMonth.from(date)}")),
    )

    /** 月末最后几天会被下一月的网格当作溢出格包含进来，翻一页今天仍可见、「今」不出现；此时要翻两页。 */
    private fun monthSwipesUntilTodayHidden(today: LocalDate): Int {
        val next = YearMonth.from(today).plusMonths(1)
        val weekStart = weekStartOf(today).dayOfWeek
        return if (MonthGrid.cells(next, weekStart).flatten().any { it == today }) 2 else 1
    }

    private fun weekStartOf(date: LocalDate): LocalDate {
        val weekStart = runBlocking { CalendarUiState(weekStart = AppGraph.settingsRepository.current().weekStart).weekStartDay() }
        return date.with(java.time.temporal.TemporalAdjusters.previousOrSame(weekStart))
    }

    private fun newEventFab() = compose.onNode(hasContentDescription("新建日程") and hasClickAction())

    private fun returnButton(today: LocalDate) =
        compose.onNodeWithContentDescription("回到今天，${EventText.monthDay(today)}")

    private fun SemanticsNodeInteraction.getUnclippedBoundsIfPresent(): Float? =
        if (fetchOrNull() == null) null else getUnclippedBoundsInRoot().left.value

    private fun SemanticsNodeInteraction.fetchOrNull() = try {
        fetchSemanticsNode()
    } catch (_: AssertionError) {
        null
    }

    private fun grantNotifications() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.uiAutomation.grantRuntimePermission(
            instrumentation.targetContext.packageName,
            Manifest.permission.POST_NOTIFICATIONS,
        )
    }
}
