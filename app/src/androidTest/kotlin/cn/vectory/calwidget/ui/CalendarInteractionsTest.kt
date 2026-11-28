package cn.vectory.calwidget.ui

import android.Manifest
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertHasClickAction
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
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import androidx.compose.ui.test.swipeLeft
import androidx.compose.ui.test.swipeRight
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.activity.ComponentActivity
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cn.vectory.calwidget.MainActivity
import cn.vectory.calwidget.core.model.WeekStart
import cn.vectory.calwidget.di.AppGraph
import cn.vectory.calwidget.ui.calendar.datesFor
import cn.vectory.calwidget.ui.calendar.CalendarUiState
import cn.vectory.calwidget.ui.calendar.topBarTitle
import cn.vectory.calwidget.ui.calendar.CalendarTopBar
import cn.vectory.calwidget.ui.calendar.CalendarViewMode
import cn.vectory.calwidget.ui.calendar.SyncStatusUi
import cn.vectory.calwidget.ui.calendar.TopBarCallbacks
import cn.vectory.calwidget.ui.common.EventText
import cn.vectory.calwidget.ui.theme.CalWidgetTheme
import java.time.LocalDate
import java.time.LocalTime
import java.time.YearMonth
import kotlin.math.abs
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CalendarInteractionsTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun failureAndViewControlsStackAt360dpAndDoubleFontScale() {
        compose.setContent {
            val density = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(density.density, 2f)) {
                CalWidgetTheme(darkTheme = false) {
                    Box(Modifier.width(360.dp)) {
                        CalendarTopBar(
                            title = "2026年11月28日",
                            subtitle = "周六 · 农历十月二十",
                            mode = CalendarViewMode.DAY,
                            sync = SyncStatusUi(hasAccount = true, lastSyncHadProblems = true),
                            callbacks = TopBarCallbacks({}, {}, {}),
                        )
                    }
                }
            }
        }

        val title = compose.onNodeWithText("2026年11月28日").assertIsDisplayed().fetchSemanticsNode()
        val subtitle = compose.onNodeWithText("周六 · 农历十月二十").assertIsDisplayed().fetchSemanticsNode()
        val sync = compose.onNodeWithContentDescription("同步失败，查看原因")
            .assertIsDisplayed().assertHeightIsAtLeast(48.dp).assertWidthIsAtLeast(48.dp).fetchSemanticsNode()
        val mode = compose.onNodeWithContentDescription("切换视图，当前单日")
            .assertIsDisplayed().assertHeightIsAtLeast(48.dp).assertWidthIsAtLeast(48.dp).fetchSemanticsNode()
        assertTrue(title.boundsInRoot.bottom <= subtitle.boundsInRoot.top)
        assertTrue(subtitle.boundsInRoot.bottom <= sync.boundsInRoot.top)
        assertTrue(sync.boundsInRoot.right < mode.boundsInRoot.left)
        assertTrue(sync.boundsInRoot.center.y == mode.boundsInRoot.center.y)
    }

    @Test
    fun returnToTodayKeepsPrimaryFabAnchoredAndSelectsToday() {
        grantNotifications()
        val today = LocalDate.now()
        val other = today.withDayOfMonth(if (today.dayOfMonth == 15) 16 else 15)
        val returnLabel = "回到今天，${EventText.monthDay(today)}"
        val returnButton = compose.onNodeWithContentDescription(returnLabel)
        val newEventButton = compose.onNode(hasContentDescription("新建日程") and hasClickAction())
        val buttonRole = SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button)
        val inViewport = SemanticsMatcher("日期格在当前页面可见") { it.boundsInRoot.width > 0 }
        val otherCell = compose.onNode(hasText(other.dayOfMonth.toString()) and buttonRole and inViewport)
        val todayCell = compose.onNode(
            hasText(today.dayOfMonth.toString()) and buttonRole and inViewport and
                SemanticsMatcher.expectValue(SemanticsProperties.Selected, true),
        )

        ActivityScenario.launch(MainActivity::class.java).use {
            todayCell.assertIsDisplayed()
            returnButton.assertDoesNotExist()
            val anchor = newEventButton.assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            val density = compose.density
            assertEquals(with(density) { 56.dp.toPx() }, anchor.width, 1f)
            assertEquals(with(density) { 56.dp.toPx() }, anchor.height, 1f)

            compose.mainClock.autoAdvance = false
            try {
                otherCell.performTouchInput { click() }
                compose.mainClock.advanceTimeByFrame()
                compose.mainClock.advanceTimeBy(96)
                val entering = returnButton.fetchSemanticsNode().boundsInRoot
                assertEquals(anchor, newEventButton.fetchSemanticsNode().boundsInRoot)

                compose.mainClock.advanceTimeBy(500)
                compose.onAllNodesWithContentDescription(returnLabel).assertCountEquals(1)
                val shown = returnButton.assertIsDisplayed().assert(buttonRole)
                    .assertHasClickAction().fetchSemanticsNode()
                val bounds = shown.boundsInRoot
                assertTrue(entering.width < bounds.width)
                assertEquals(anchor, newEventButton.fetchSemanticsNode().boundsInRoot)
                assertEquals(with(density) { 44.dp.toPx() }, bounds.width, 1f)
                assertEquals(with(density) { 44.dp.toPx() }, bounds.height, 1f)
                assertEquals(anchor.center.x, bounds.center.x, 1f)
                assertEquals(with(density) { 12.dp.toPx() }, anchor.top - bounds.bottom, 1f)

                val cell = monthCell(today)
                val unselected = cell.backgroundSample()
                returnButton.performTouchInput { click() }
                compose.mainClock.advanceTimeByFrame()
                compose.mainClock.advanceTimeBy(96)
                val transitioning = cell.backgroundSample()
                assertNotEquals(unselected, transitioning)
                todayCell.assertIsDisplayed()
                otherCell.assertIsNotSelected()
                returnButton.assertDoesNotExist()
                val exiting = compose.onNode(SemanticsMatcher("原返回按钮节点") { it.id == shown.id })
                exiting.assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.HideFromAccessibility))
                assertEquals(anchor, newEventButton.fetchSemanticsNode().boundsInRoot)

                compose.mainClock.advanceTimeBy(500)
                exiting.assertDoesNotExist()
                assertNotEquals(cell.backgroundSample(), transitioning)
                returnButton.assertDoesNotExist()
                assertEquals(anchor, newEventButton.fetchSemanticsNode().boundsInRoot)
            } finally {
                compose.mainClock.autoAdvance = true
            }
        }
    }

    @Test
    fun returnToTodayAnimatesAcrossPages() {
        grantNotifications()
        val today = LocalDate.now()
        val weekStart = runBlocking { CalendarUiState(weekStart = AppGraph.settingsRepository.current().weekStart).weekStartDay() }
        for (mode in CalendarViewMode.entries) {
            ActivityScenario.launch(MainActivity::class.java).use {
                if (mode != CalendarViewMode.MONTH) selectMode(CalendarViewMode.MONTH, mode)
                val first = datesFor(today, mode, weekStart).first()
                val destination = page(mode, first)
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
                val (title, subtitle) = topBarTitle(mode, datesFor(today, mode, weekStart))
                compose.onNodeWithText(title).assertIsDisplayed()
                if (mode == CalendarViewMode.WEEK || mode == CalendarViewMode.THREE_DAY) {
                    compose.onNodeWithText(subtitle).assertIsDisplayed()
                }
                if (mode == CalendarViewMode.MONTH) {
                    monthCell(today).assertIsSelected()
                    compose.onNode(
                        hasText("今天 · ${EventText.monthDay(today)} ${EventText.weekday(today)}") and
                            hasAnyAncestor(hasTestTag("月历页-${YearMonth.from(today)}")),
                    ).assertIsDisplayed()
                }
                returnButton(today).assertDoesNotExist()
                assertEquals(fabAnchor, newEventFab().fetchSemanticsNode().boundsInRoot)
            }
        }
    }

    @Test
    fun switchingViewsAnchorsOnTheSelectedDate() {
        grantNotifications()
        val today = LocalDate.now()
        val weekStart = runBlocking { CalendarUiState(weekStart = AppGraph.settingsRepository.current().weekStart).weekStartDay() }
        val thisWeek = datesFor(today, CalendarViewMode.WEEK, weekStart).first()
        val nextWeek = thisWeek.plusWeeks(1)
        ActivityScenario.launch(MainActivity::class.java).use {
            // 周视图翻到别的周再点「今」回来：选中日是今天而不是周首日。
            selectMode(CalendarViewMode.MONTH, CalendarViewMode.WEEK)
            page(CalendarViewMode.WEEK, thisWeek).performTouchInput { swipeLeft() }
            page(CalendarViewMode.WEEK, nextWeek).assertIsDisplayed()
            returnButton(today).performClick()
            page(CalendarViewMode.WEEK, thisWeek).assertIsDisplayed()
            returnButton(today).assertDoesNotExist()

            // 三日视图以今天为首日：今天在窗口内，「今」不再出现。
            selectMode(CalendarViewMode.WEEK, CalendarViewMode.THREE_DAY)
            page(CalendarViewMode.THREE_DAY, today).assertIsDisplayed()
            val (title, subtitle) = topBarTitle(CalendarViewMode.THREE_DAY, datesFor(today, CalendarViewMode.THREE_DAY, weekStart))
            compose.onNodeWithText(title).assertIsDisplayed()
            compose.onNodeWithText(subtitle).assertIsDisplayed()
            returnButton(today).assertDoesNotExist()

            selectMode(CalendarViewMode.THREE_DAY, CalendarViewMode.DAY)
            page(CalendarViewMode.DAY, today).assertIsDisplayed()
            compose.onNodeWithText(EventText.fullDate(today)).assertIsDisplayed()
            returnButton(today).assertDoesNotExist()

            selectMode(CalendarViewMode.DAY, CalendarViewMode.MONTH)
            page(CalendarViewMode.MONTH, today).assertIsDisplayed()
            monthCell(today).assertIsSelected()
            returnButton(today).assertDoesNotExist()
        }
    }

    @Test
    fun farReturnCanBeInterruptedAndRetried() {
        grantNotifications()
        val today = LocalDate.now()
        val settings = AppGraph.settingsRepository
        val original = runBlocking { settings.current().weekStart }
        ActivityScenario.launch(MainActivity::class.java).use {
            selectMode(CalendarViewMode.MONTH, CalendarViewMode.DAY)
            var away = today
            repeat(5) {
                page(CalendarViewMode.DAY, away).performTouchInput { swipeLeft() }
                away = away.plusDays(1)
                compose.onNodeWithText(EventText.fullDate(away)).assertIsDisplayed()
            }
            val settledX = page(CalendarViewMode.DAY, away).getUnclippedBoundsInRoot().left
            compose.mainClock.autoAdvance = false
            try {
                returnButton(today).performClick()
                compose.mainClock.advanceTimeBy(80)
                val closer = page(CalendarViewMode.DAY, today.plusDays(1))
                closer.performTouchInput { swipeLeft(durationMillis = 96) }
                compose.mainClock.advanceTimeBy(600)
            } finally {
                compose.mainClock.autoAdvance = true
            }
            val userPage = (1L..5L).map(today::plusDays).single { date ->
                page(CalendarViewMode.DAY, date).getUnclippedBoundsIfPresent()
                    ?.let { abs(it - settledX.value) < 1f } == true
            }
            compose.onNodeWithText(EventText.fullDate(userPage)).assertIsDisplayed()
            returnButton(today).assertIsDisplayed()

            // 切换模式时取消旧请求。三日组以仍在显示的日期为首日。
            compose.onNodeWithContentDescription("切换视图，当前单日").performClick()
            compose.mainClock.autoAdvance = false
            try {
                val jumpAction = returnButton(today).fetchSemanticsNode().config[SemanticsActions.OnClick].action
                compose.runOnUiThread { checkNotNull(jumpAction).invoke() }
                compose.mainClock.advanceTimeBy(64)
                compose.onNodeWithText("三天").performClick()
                compose.mainClock.advanceTimeBy(600)
                page(CalendarViewMode.THREE_DAY, userPage).assertIsDisplayed()
            } finally {
                compose.mainClock.autoAdvance = true
            }

            // 改周首日也重建 Pager，旧请求不能在新 Pager 上执行。
            try {
                compose.mainClock.autoAdvance = false
                returnButton(today).performClick()
                compose.mainClock.advanceTimeBy(64)
                runBlocking {
                    settings.update { it.copy(weekStart = if (original == WeekStart.MONDAY) WeekStart.SUNDAY else WeekStart.MONDAY) }
                }
                compose.waitUntil(5_000) {
                    compose.mainClock.advanceTimeByFrame()
                    page(CalendarViewMode.THREE_DAY, userPage).getUnclippedBoundsIfPresent()
                        ?.let { abs(it - settledX.value) < 1f } == true
                }
                compose.mainClock.advanceTimeBy(600)
                returnButton(today).assertIsDisplayed()
            } finally {
                compose.mainClock.autoAdvance = true
                runBlocking { settings.update { it.copy(weekStart = original) } }
            }
            returnButton(today).performClick()
            returnButton(today).assertDoesNotExist()
            val arrived = (0L..2L).map(today::minusDays).single { date ->
                page(CalendarViewMode.THREE_DAY, date).getUnclippedBoundsIfPresent()
                    ?.let { abs(it - settledX.value) < 1f } == true
            }
            assertTrue(today in arrived..arrived.plusDays(2))
        }
    }

    @Test
    fun returnToTodayRevealsCurrentHourWhenCachedPageWasScrolledAway() {
        grantNotifications()
        val today = LocalDate.now()
        ActivityScenario.launch(MainActivity::class.java).use {
            selectMode(CalendarViewMode.MONTH, CalendarViewMode.DAY)
            val timeline = compose.onNodeWithTag("时间轴滚动-$today")
            val line = compose.onNodeWithTag("当前时间线-$today")
            line.assertIsDisplayed()
            val scrollEarlier = LocalTime.now().hour >= 12
            fun scrollAway() = repeat(2) {
                timeline.performTouchInput { if (scrollEarlier) swipeDown() else swipeUp() }
            }
            scrollAway()
            val manualOffset = timeline.scrollPosition()
            val anchor = page(CalendarViewMode.DAY, today)
            val next = page(CalendarViewMode.DAY, today.plusDays(1))
            fun assertLineOutOfView() {
                val lineTop = line.getUnclippedBoundsInRoot().top
                val viewport = timeline.getUnclippedBoundsInRoot()
                assertTrue(lineTop < viewport.top || lineTop >= viewport.bottom)
            }
            assertLineOutOfView()

            anchor.performTouchInput { swipeLeft() }
            next.performTouchInput { swipeRight() }
            assertEquals(manualOffset, timeline.scrollPosition(), 1f)
            assertLineOutOfView()
            anchor.performTouchInput { swipeLeft() }
            returnButton(today).performClick()
            line.assertIsDisplayed()
            assertNotEquals(manualOffset, timeline.scrollPosition())

            scrollAway()
            assertLineOutOfView()
        }
    }

    private fun selectMode(from: CalendarViewMode, to: CalendarViewMode) {
        compose.onNodeWithContentDescription("切换视图，当前${from.label}").performClick()
        compose.onNodeWithText(to.label).performClick()
        compose.onNodeWithContentDescription("切换视图，当前${to.label}").assertIsDisplayed()
    }

    private fun page(mode: CalendarViewMode, start: LocalDate) = compose.onNodeWithTag(
        if (mode == CalendarViewMode.MONTH) "月历页-${YearMonth.from(start)}" else "时间轴页-$start",
    )

    private fun monthCell(date: LocalDate) = compose.onNode(
        hasTestTag("日期格-$date") and hasAnyAncestor(hasTestTag("月历页-${YearMonth.from(date)}")),
    )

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

    private fun SemanticsNodeInteraction.scrollPosition(): Float =
        fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange].value()

    private fun SemanticsNodeInteraction.backgroundSample(): Int {
        val pixels = captureToImage().toPixelMap()
        return pixels[pixels.width / 5, pixels.height / 4].hashCode()
    }

    private fun grantNotifications() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.uiAutomation.grantRuntimePermission(
            instrumentation.targetContext.packageName,
            Manifest.permission.POST_NOTIFICATIONS,
        )
    }
}
