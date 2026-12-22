package cn.vectory.calwidget.ui.todos

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import cn.vectory.calwidget.ui.settings.NoTodoListEmptyState
import cn.vectory.calwidget.ui.quickcreate.TodoQuickReminderSummary
import cn.vectory.calwidget.ui.settings.TodoTargetWarning
import cn.vectory.calwidget.ui.theme.CalWidgetTheme
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** 第 3 轮契约 §9.1：待办空态/目标警告双按钮回调与快捷提醒取消的 Compose 语义。 */
@RunWith(AndroidJUnit4::class)
class TodoListComponentsComposeTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun `空态两个按钮分别命中各自回调`() {
        val lists = AtomicInteger()
        val sync = AtomicInteger()
        compose.setContent {
            CalWidgetTheme(darkTheme = false) {
                NoTodoListEmptyState(
                    onOpenTodoLists = { lists.incrementAndGet() },
                    onOpenTodoSync = { sync.incrementAndGet() },
                )
            }
        }
        compose.onNodeWithText("还没有可用的待办清单").assertIsDisplayed()
        compose.onNodeWithText("请先在清单管理或同步设置中配置。").assertIsDisplayed()
        compose.onNodeWithText("前往清单管理").assertIsDisplayed().performClick()
        compose.runOnIdle { assertEquals(1, lists.get()); assertEquals(0, sync.get()) }
        compose.onNodeWithText("前往同步设置").assertIsDisplayed().performClick()
        compose.runOnIdle { assertEquals(1, lists.get()); assertEquals(1, sync.get()) }
    }

    @Test
    fun `目标警告展示原因且两个按钮分别命中`() {
        val lists = AtomicInteger()
        val sync = AtomicInteger()
        compose.setContent {
            CalWidgetTheme(darkTheme = false) {
                TodoTargetWarning(
                    message = "当前没有可新建待办的清单，请检查清单管理或同步设置。",
                    onOpenTodoLists = { lists.incrementAndGet() },
                    onOpenTodoSync = { sync.incrementAndGet() },
                )
            }
        }
        compose.onNodeWithText("当前没有可新建待办的清单，请检查清单管理或同步设置。").assertIsDisplayed()
        compose.onNodeWithText("前往清单管理").performClick()
        compose.onNodeWithText("前往同步设置").performClick()
        compose.runOnIdle { assertEquals(1, lists.get()); assertEquals(1, sync.get()) }
    }

    @Test
    fun `快捷提醒摘要显示并可通过取消提醒命中取消回调`() {
        val cancelled = AtomicInteger()
        compose.setContent {
            CalWidgetTheme(darkTheme = false) {
                Column {
                    TodoQuickReminderSummary(
                        text = "当天 09:00",
                        onCancel = { cancelled.incrementAndGet() },
                    )
                }
            }
        }
        compose.onNodeWithText("当天 09:00").assertIsDisplayed()
        compose.onNodeWithText("取消提醒").assertIsDisplayed().performClick()
        compose.runOnIdle { assertEquals(1, cancelled.get()) }
    }
}
