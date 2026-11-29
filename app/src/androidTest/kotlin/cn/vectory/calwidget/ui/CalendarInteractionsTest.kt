package cn.vectory.calwidget.ui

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
import androidx.compose.ui.test.performTouchInput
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
        val mode = compose.onNodeWithContentDescription("切换视图，当前月，点击切到周")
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
            compose.onNodeWithText(topBarTitle(CalendarViewMode.MONTH, listOf(today)).first).assertIsDisplayed()

            compose.onNodeWithContentDescription("切换视图，当前月，点击切到周").performClick()
            weekPage(weekStart).assertIsDisplayed()
            compose.onNodeWithText(topBarTitle(CalendarViewMode.WEEK, weekDates(weekStart)).second).assertIsDisplayed()

            compose.onNodeWithContentDescription("切换视图，当前周，点击切到列表").performClick()
            compose.onNodeWithTag("列表").assertIsDisplayed()
            compose.onNodeWithContentDescription("切换视图，当前列表，点击切到月").assertIsDisplayed()

            compose.onNodeWithContentDescription("切换视图，当前列表，点击切到月").performClick()
            monthPage(today).assertIsDisplayed()
            compose.onNodeWithContentDescription("切换视图，当前月，点击切到周").assertIsDisplayed()
        }
    }

    @Test
    fun returnToTodayKeepsPrimaryFabAnchoredAndSelectsToday() {
        grantNotifications()
        val today = LocalDate.now()
        val other = today.withDayOfMonth(if (today.dayOfMonth == 15) 16 else 15)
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

            // 点别的日期的空白处：选中它并打开快捷创建。关掉抽屉后「今」出现，FAB 不动。
            monthCell(other).performScrollTo().performClick()
            compose.onNodeWithContentDescription("关闭").performClick()
            compose.waitForIdle()
            monthCell(other).assertIsSelected()
            val shown = returnButton.assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            assertEquals(with(density) { 44.dp.toPx() }, shown.width, 1f)
            assertEquals(with(density) { 44.dp.toPx() }, shown.height, 1f)
            assertEquals(anchor.center.x, shown.center.x, 1f)
            assertEquals(with(density) { 12.dp.toPx() }, anchor.top - shown.bottom, 1f)
            assertEquals(anchor, newEventButton.fetchSemanticsNode().boundsInRoot)

            returnButton.performTouchInput { click() }
            compose.waitForIdle()
            monthCell(today).assertIsSelected()
            monthCell(other).assertIsNotSelected()
            returnButton.assertDoesNotExist()
            assertEquals(anchor, newEventButton.fetchSemanticsNode().boundsInRoot)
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
                destination.performTouchInput { swipeLeft() }
                returnButton(today).assertIsDisplayed()
                val before = destination.getUnclippedBoundsInRoot().left
                assertTrue(before < base.left - (base.right - base.left) * 0.9f)

                compose.mainClock.autoAdvance = false
                try {
                    returnButton(today).performClick()
                    compose.mainClock.advanceTimeBy(96)
                    val mid = destination.getUnclippedBoundsInRoot().left
                    assertTrue("$mode 未发生中间位移，点击前 $before，中间 $mid，落点 ${base.left}", mid > before + 1.dp && mid < base.left - 1.dp)
                    compose.mainClock.advanceTimeBy(600)
                } finally {
                    compose.mainClock.autoAdvance = true
                }

                destination.assertIsDisplayed()
                assertEquals(base.left.value, destination.getUnclippedBoundsInRoot().left.value, 1f)
                val dates = if (mode == CalendarViewMode.MONTH) listOf(today) else weekDates(weekStart)
                compose.onNodeWithText(topBarTitle(mode, dates).first).assertIsDisplayed()
                if (mode == CalendarViewMode.WEEK) {
                    compose.onNodeWithText(topBarTitle(mode, dates).second).assertIsDisplayed()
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
                compose.onNodeWithText(topBarTitle(CalendarViewMode.WEEK, weekDates(away)).second).assertIsDisplayed()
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
            compose.onNodeWithText(topBarTitle(CalendarViewMode.WEEK, weekDates(userPage)).second).assertIsDisplayed()
            returnButton(today).assertIsDisplayed()

            // 切换模式时取消旧请求：列表以仍在显示的那一周的首日为阅读起点（该日没有日程时是一行提示）。
            compose.mainClock.autoAdvance = false
            try {
                val jumpAction = returnButton(today).fetchSemanticsNode().config[SemanticsActions.OnClick].action
                compose.runOnUiThread { checkNotNull(jumpAction).invoke() }
                compose.mainClock.advanceTimeBy(64)
                compose.onNodeWithContentDescription("切换视图，当前周，点击切到列表").performClick()
                compose.mainClock.advanceTimeBy(600)
            } finally {
                compose.mainClock.autoAdvance = true
            }
            compose.waitForIdle()
            compose.onNodeWithContentDescription("切换视图，当前列表，点击切到月").assertIsDisplayed()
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
                compose.onNodeWithTag("列表日期-$today").assertIsDisplayed()
                returnButton(today).assertDoesNotExist()

                compose.onNodeWithTag("列表").performTouchInput { swipeUp(); swipeUp() }
                compose.waitForIdle()
                compose.onNodeWithTag("列表日期-$today").assertDoesNotExist()
                returnButton(today).assertIsDisplayed()

                returnButton(today).performClick()
                compose.waitForIdle()
                compose.onNodeWithTag("列表日期-$today").assertIsDisplayed()
                returnButton(today).assertDoesNotExist()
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
                chip("08:00 今日会诊", monthTag).assertIsDisplayed()
                chip("08:15 排期1", monthTag).assertIsDisplayed()
                chip("测试休假", monthTag).assertIsDisplayed()
                // 月格放不下的日程折算成「+N」。
                compose.onNode(hasTestTag("月溢出-$today")).assertIsDisplayed()

                // 周视图色块溢出：今天那格显示「+N」，点击进入列表并定位到今天。
                cycleTo(CalendarViewMode.MONTH, CalendarViewMode.WEEK)
                val weekTag = "周历页-${weekStartOf(today)}"
                chip("08:00 今日会诊", weekTag).assertIsDisplayed()
                compose.onNode(hasTestTag("周溢出-$today")).assertIsDisplayed().performClick()
                compose.onNodeWithContentDescription("切换视图，当前列表，点击切到月").assertIsDisplayed()
                compose.onNodeWithTag("列表日期-$today").assertIsDisplayed()

                // 点色块进只读查看；返回后回到月视图。
                cycleTo(CalendarViewMode.LIST, CalendarViewMode.MONTH)
                chip("08:00 今日会诊", monthTag).performClick()
                compose.onNodeWithContentDescription("编辑").assertIsDisplayed()
                instrumentation.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK)
                compose.waitForIdle()
                compose.onNodeWithContentDescription("编辑").assertDoesNotExist()
                monthPage(today).assertIsDisplayed()
            }
        }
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
            compose.onNodeWithContentDescription("切换视图，当前${mode.label}", substring = true).performClick()
            mode = mode.next
        }
        compose.onNodeWithContentDescription("切换视图，当前${to.label}", substring = true).assertIsDisplayed()
    }

    private fun page(mode: CalendarViewMode, start: LocalDate) = compose.onNodeWithTag(
        if (mode == CalendarViewMode.MONTH) "月历页-${YearMonth.from(start)}" else "周历页-$start",
    )

    private fun monthPage(date: LocalDate) = page(CalendarViewMode.MONTH, date)

    private fun weekPage(weekStart: LocalDate) = page(CalendarViewMode.WEEK, weekStart)

    private fun monthCell(date: LocalDate) = compose.onNode(
        hasTestTag("日期格-$date") and hasAnyAncestor(hasTestTag("月历页-${YearMonth.from(date)}")),
    )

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
