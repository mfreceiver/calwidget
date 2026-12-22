package cn.vectory.calwidget.ui.settings

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import cn.vectory.calwidget.core.model.Account
import cn.vectory.calwidget.core.model.AppSettings
import cn.vectory.calwidget.core.model.Calendar
import cn.vectory.calwidget.core.sync.ListTarget
import cn.vectory.calwidget.ui.theme.CalWidgetTheme
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class TodoListReviewComposeTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private fun row(id: String, frozen: Boolean): TodoListRow {
        val calendar = Calendar(
            id, Account.SINGLE_ACCOUNT_ID, "/$id/", id, null, null, true, false, false,
            false, null, null, 0, 0L, declaredComponents = Calendar.DeclaredComponents.VTODO_ONLY,
            eventsEnabled = false, todosEnabled = true, remoteMissing = frozen,
        )
        return TodoListRow(calendar, ListTarget(calendar.accountId, 1, id, calendar.remoteUrl, id, false), 0)
    }

    @Test fun renameNeedsNewNameAndSupportsKeyboardSubmit() {
        val name = androidx.compose.runtime.mutableStateOf("工作")
        var submitted = 0
        compose.setContent {
            CalWidgetTheme(darkTheme = false) {
                TodoListNameDialog(name.value, false, false, false, { name.value = it }, { submitted++ }, {}, "工作")
            }
        }
        val input = compose.onNodeWithTag("todo-list-name-input")
        compose.onNodeWithTag("todo-list-name-confirm").assertIsNotEnabled()
        input.performImeAction()
        compose.runOnIdle { assertEquals(0, submitted) }
        input.performTextReplacement("差旅")
        compose.onNodeWithTag("todo-list-name-confirm").assertIsEnabled()
        input.performImeAction()
        compose.runOnIdle { assertEquals(1, submitted) }
    }

    @Test fun frozenReviewIsSeparateFromWriteActionsAndAppearance() {
        val paused = row("paused", true)
        val normal = row("normal", false)
        val reviews = mutableListOf<ListTarget>()
        val actions = object : TodoListsActions {
            override val state = MutableStateFlow(TodoListsState(
                settings = AppSettings(todosServerSyncEnabled = true), rows = listOf(paused, normal),
            ))
            override fun reviewFrozen(target: ListTarget) { reviews += target }
            override fun refresh() = Unit
            override fun rediscover() = Unit
            override fun createList(name: String) = error("unexpected create")
            override fun retryPendingCreate() = Unit
            override fun recoverPendingCreate() = Unit
            override fun renameList(target: ListTarget, newName: String) = error("unexpected rename")
            override fun requestDelete(target: ListTarget) = error("unexpected delete")
            override fun cancelDelete() = Unit
            override fun confirmDelete() = error("unexpected delete")
            override fun requestAbandonPendingCreate() = Unit
            override fun cancelAbandonPendingCreate() = Unit
            override fun confirmAbandonPendingCreate() = Unit
            override fun setDefault(calendarId: String?) = Unit
            override fun setVisible(id: String, visible: Boolean) = Unit
            override fun setReadonly(id: String, readonly: Boolean) = Unit
            override fun setColor(id: String, color: String?) = Unit
            override fun setCompatible(id: String, enabled: Boolean) = Unit
            override fun consumeMessage() = Unit
        }
        val snapshot = actions.state.value
        compose.setContent {
            CalWidgetTheme(darkTheme = false) {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    TodoListsContent(snapshot, TodoManagementStatus(loading = false, hasAccount = true),
                        actions, {}, {}, {}, {}, {})
                }
            }
        }
        compose.onNodeWithTag("todo-list-more-paused").assertIsNotEnabled()
        compose.onNodeWithTag("todo-list-review-paused").performScrollTo().performClick()
        compose.runOnIdle { assertEquals(listOf(paused.target), reviews) }
        compose.onNodeWithTag("todo-list-visible-paused").assertDoesNotExist()
        compose.onNodeWithTag("todo-list-review-normal").assertDoesNotExist()
        compose.onNodeWithTag("todo-list-visible-normal").assertDoesNotExist()
        compose.onNodeWithContentDescription("展开设置 normal").performScrollTo().performClick()
        compose.onNodeWithTag("todo-list-visible-normal").performScrollTo().assertIsEnabled()
        compose.onNodeWithContentDescription("收起设置 normal").performScrollTo().performClick()
        compose.onNodeWithTag("todo-list-visible-normal").assertDoesNotExist()
        compose.onNodeWithTag("todo-list-more-normal").performScrollTo().performClick()
        compose.onNodeWithTag("todo-list-delete-normal").assertIsNotEnabled()
        compose.onNodeWithText("请等待首次同步完成").assertIsDisplayed()
    }
}
