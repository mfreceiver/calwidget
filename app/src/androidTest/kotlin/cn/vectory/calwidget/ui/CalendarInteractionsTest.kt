package cn.vectory.calwidget.ui

import android.Manifest
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertWidthIsAtLeast
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.activity.ComponentActivity
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cn.vectory.calwidget.MainActivity
import cn.vectory.calwidget.ui.calendar.CalendarTopBar
import cn.vectory.calwidget.ui.calendar.CalendarViewMode
import cn.vectory.calwidget.ui.calendar.SyncStatusUi
import cn.vectory.calwidget.ui.calendar.TopBarCallbacks
import cn.vectory.calwidget.ui.common.EventText
import cn.vectory.calwidget.ui.theme.CalWidgetTheme
import java.time.LocalDate
import org.junit.Assert.assertEquals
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
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.uiAutomation.grantRuntimePermission(
            instrumentation.targetContext.packageName,
            Manifest.permission.POST_NOTIFICATIONS,
        )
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

                returnButton.performTouchInput { click() }
                compose.mainClock.advanceTimeByFrame()
                compose.mainClock.advanceTimeBy(96)
                todayCell.assertIsDisplayed()
                otherCell.assertIsNotSelected()
                returnButton.assertDoesNotExist()
                val exiting = compose.onNode(SemanticsMatcher("原返回按钮节点") { it.id == shown.id })
                exiting.assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.HideFromAccessibility))
                assertEquals(anchor, newEventButton.fetchSemanticsNode().boundsInRoot)

                compose.mainClock.advanceTimeBy(500)
                exiting.assertDoesNotExist()
                returnButton.assertDoesNotExist()
                assertEquals(anchor, newEventButton.fetchSemanticsNode().boundsInRoot)
            } finally {
                compose.mainClock.autoAdvance = true
            }
        }
    }
}
