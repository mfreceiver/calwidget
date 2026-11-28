package cn.vectory.calwidget.ui

import android.Manifest
import android.content.Intent
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cn.vectory.calwidget.MainActivity
import cn.vectory.calwidget.core.model.Account
import cn.vectory.calwidget.core.model.Calendar
import cn.vectory.calwidget.core.storage.AccountRepository
import cn.vectory.calwidget.data.db.AndroidSqlDatabase
import cn.vectory.calwidget.di.AppGraph
import cn.vectory.calwidget.ui.navigation.DeepLink
import cn.vectory.calwidget.ui.navigation.Routes
import cn.vectory.calwidget.ui.quickcreate.QuickCreateHost
import cn.vectory.calwidget.widget.WidgetQuickCreateActivity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class QuickCreateSessionsTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext

    @Test
    fun calendarDeepLinkSurvivesRecreationAndNewSessionStartsBlank() {
        instrumentation.uiAutomation.grantRuntimePermission(context.packageName, Manifest.permission.POST_NOTIFICATIONS)
        val intent = DeepLink.intent(context, Routes.quickCreate("2026-12-02", null, null))
        ActivityScenario.launch<MainActivity>(intent).use { scenario ->
            val title = compose.onNodeWithContentDescription("日程标题")
            title.assertIsDisplayed().performTextInput("First draft")
            title.assertTextContains("First draft")
            scenario.recreate()
            title.assertTextContains("First draft")

            compose.onNodeWithContentDescription("关闭").performClick()
            title.assertDoesNotExist()
            compose.onNodeWithContentDescription("新建日程").performClick()
            title.assertIsDisplayed()
            compose.onNodeWithText("First draft").assertDoesNotExist()
            compose.onNodeWithContentDescription("完整模式").performClick()
            compose.onNodeWithContentDescription("日程标题").assertIsDisplayed()
            scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
            compose.onNodeWithText("新建日程").assertDoesNotExist()
        }
    }

    @Test
    fun widgetNewIntentWithSameArgumentsStartsAnIndependentDraft() {
        fun newIntent() = Intent(context, WidgetQuickCreateActivity::class.java)
            .putExtra(WidgetQuickCreateActivity.EXTRA_DATE, "2026-12-02")
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        ActivityScenario.launch<WidgetQuickCreateActivity>(newIntent()).use { scenario ->
            val title = compose.onNodeWithContentDescription("日程标题")
            title.performTextInput("First widget draft")
            val first = scenario.currentSessionId()
            scenario.onActivity { it.startActivity(newIntent()) }
            compose.waitUntil(5_000) { scenario.currentSessionId() != first }
            title.assertIsDisplayed()
            compose.onNodeWithText("First widget draft").assertDoesNotExist()
        }
    }

    private fun ActivityScenario<WidgetQuickCreateActivity>.currentSessionId(): String? {
        var id: String? = null
        onActivity { id = ViewModelProvider(it)[QuickCreateHost::class.java].request.value?.sessionId }
        return id
    }

    @Test
    fun widgetSaveRejectsSecondSubmissionInSameSession() {
        val id = "quick-session-instrumentation"
        AndroidSqlDatabase.open(context).use { db ->
            val accounts = AccountRepository(db)
            val existing = accounts.get()
            if (existing == null) {
                accounts.upsert(Account(Account.SINGLE_ACCOUNT_ID, "https://example.invalid/", "fixture", "fixture", null, null, 0, 0))
            }
            try {
                AppGraph.calendars.upsert(Calendar(
                    id, Account.SINGLE_ACCOUNT_ID, "/fixture/", "测试日历", null, null,
                    true, false, false, false, null, null, 0, 0,
                ))
                val intent = Intent(context, WidgetQuickCreateActivity::class.java)
                    .putExtra(WidgetQuickCreateActivity.EXTRA_CALENDAR_ID, id)
                ActivityScenario.launch<WidgetQuickCreateActivity>(intent).use { scenario ->
                    compose.onNodeWithContentDescription("日程标题").performTextInput("One saved event")
                    scenario.onActivity { activity ->
                        val host = ViewModelProvider(activity)[QuickCreateHost::class.java]
                        val request = checkNotNull(host.request.value)
                        val vm = host.editor(request)
                        vm.save()
                        vm.save()
                        assertFalse(vm.switchToFullMode())
                        assertFalse(host.close(request.sessionId))
                    }
                    compose.waitUntil(5_000) { AppGraph.events.listByCalendar(id).size == 1 }
                    compose.waitUntil(5_000) { scenario.state == androidx.lifecycle.Lifecycle.State.DESTROYED }
                    assertEquals(listOf("One saved event"), AppGraph.events.listByCalendar(id).map { it.summary })
                }
            } finally {
                AppGraph.calendars.delete(id)
                if (existing == null) accounts.delete()
            }
        }
    }
}
