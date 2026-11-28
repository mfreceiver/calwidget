package cn.vectory.calwidget.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertWidthIsAtLeast
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.activity.ComponentActivity
import androidx.test.ext.junit.runners.AndroidJUnit4
import cn.vectory.calwidget.ui.calendar.CalendarTopBar
import cn.vectory.calwidget.ui.calendar.CalendarViewMode
import cn.vectory.calwidget.ui.calendar.SyncStatusUi
import cn.vectory.calwidget.ui.calendar.TopBarCallbacks
import cn.vectory.calwidget.ui.theme.CalWidgetTheme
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
}
