package cn.vectory.calwidget.ui.todos

import androidx.activity.ComponentActivity
import android.content.Intent
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import cn.vectory.calwidget.widget.WidgetQuickCreateActivity
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class TodoBodyEditorTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun mixedTextConvertsOnlyOnRequestAndKeepsChecks() {
        val body = mutableStateOf("青椒\n- [X] 鸡蛋")
        compose.setContent { TodoBodyEditor(body.value, { body.value = it }) }
        compose.onNodeWithText("转为清单").performClick()
        compose.onAllNodes(isToggleable())[1].assertIsOn()
        compose.onAllNodes(isToggleable())[0].performClick()
        compose.onNodeWithText("转为文本").performClick()
        compose.onNode(hasSetTextAction()).assertTextContains("- [x] 青椒\n- [X] 鸡蛋")
        compose.onNodeWithText("转为清单").performClick()
        compose.onAllNodes(isToggleable())[0].assertIsOn()
    }

    @Test fun pasteAndAddFocusTheLastItem() {
        val body = mutableStateOf("")
        compose.setContent { TodoBodyEditor(body.value, { body.value = it }) }
        compose.onNodeWithText("转为清单").performClick()
        compose.onNode(hasSetTextAction()).assertIsFocused().performTextInput("- [X] 土豆\n鸡蛋")
        compose.onAllNodes(hasSetTextAction())[1].assertIsFocused()
        compose.runOnIdle { assertEquals("- [X] 土豆\n- [ ] 鸡蛋", body.value) }
        compose.onNodeWithText("添加清单项").performClick()
        compose.onAllNodes(hasSetTextAction())[2].assertIsFocused()
        compose.onAllNodesWithContentDescription("删除清单项")[2].performClick()
        compose.onAllNodes(hasSetTextAction())[1].assertIsFocused()
    }
}

class TodoQuickSheetTest {
    @get:Rule val compose = createEmptyComposeRule()

    @Test fun titleAndBodySurviveRecreationAndReminderCanBeReenabled() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val intent = Intent(context, WidgetQuickCreateActivity::class.java)
            .putExtra(WidgetQuickCreateActivity.EXTRA_MODE, WidgetQuickCreateActivity.MODE_TODO)
        ActivityScenario.launch<WidgetQuickCreateActivity>(intent).use { scenario ->
            compose.onNode(hasSetTextAction()).assertIsFocused().performTextInput("买菜")
            compose.onNodeWithText("添加正文").performScrollTo().performClick()
            compose.onNodeWithText("转为清单").performScrollTo().performClick()
            compose.onAllNodes(hasSetTextAction())[1].performTextInput("青椒")
            scenario.recreate()
            compose.onNodeWithText("买菜").assertExists()
            compose.onNodeWithText("青椒").assertExists()
            compose.onNodeWithText("今天 ", substring = true).performScrollTo().performClick()
            if (compose.onAllNodesWithText("取消提醒").fetchSemanticsNodes().isNotEmpty()) {
                compose.onNodeWithText("取消提醒").performScrollTo().performClick()
            }
            compose.onNodeWithText("开启当天 09:00 提醒").performScrollTo().performClick()
            compose.onNodeWithText("取消提醒").assertExists()
            compose.onNodeWithText("保存待办").assertIsDisplayed()
        }
    }
}
