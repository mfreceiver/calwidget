package cn.vectory.calwidget.ui

import android.Manifest
import android.app.NotificationManager
import android.content.Intent
import android.net.Uri
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cn.vectory.calwidget.MainActivity
import cn.vectory.calwidget.core.model.EventDraft
import cn.vectory.calwidget.core.model.EventTiming
import cn.vectory.calwidget.core.model.ReminderSpec
import cn.vectory.calwidget.core.series.DefaultOccurrenceIdCodec
import cn.vectory.calwidget.core.series.OccurrenceId
import cn.vectory.calwidget.core.series.SeriesKey
import cn.vectory.calwidget.core.storage.LegacyOccurrenceRef
import cn.vectory.calwidget.di.AppGraph
import cn.vectory.calwidget.reminder.ReminderAction
import cn.vectory.calwidget.reminder.ReminderReceiver
import cn.vectory.calwidget.reminder.ReminderRequest
import cn.vectory.calwidget.reminder.ReminderScheduler
import cn.vectory.calwidget.reminder.reminderAction
import cn.vectory.calwidget.reminder.toReminderRequest
import cn.vectory.calwidget.ui.navigation.DeepLink
import cn.vectory.calwidget.ui.navigation.Routes
import cn.vectory.calwidget.widget.WidgetEventDetailActivity
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.time.LocalDate
import java.time.LocalTime

@RunWith(AndroidJUnit4::class)
class OccurrenceIntentTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Test
    fun newRouteAndNotificationContentKeepSingleDeletionAfterActivityRecreation() {
        grantNotifications()
        withTestCalendars(context, listOf("0.7 身份测试")) { ids ->
            val start = LocalDate.now()
            val title = "验证实例身份"
            val event = AppGraph.events.create(ids.single(), EventDraft(title, EventTiming.AllDay(start, start.plusDays(1))))
            val id = OccurrenceId.Single(SeriesKey(event.calendarId, event.uid))
            val widget = WidgetEventDetailActivity.contentIntent(context, id)
            val token = widget.getStringExtra(WidgetEventDetailActivity.EXTRA_TOKEN)
            assertEquals(id, token?.let(DefaultOccurrenceIdCodec::decode))
            assertEquals(token, widget.data?.lastPathSegment)
            assertFalse(widget.hasExtra(WidgetEventDetailActivity.EXTRA_EVENT_ID))

            ActivityScenario.launch<MainActivity>(DeepLink.intent(context, Routes.detail(id))).use {
                checkSingleDetail(title)
            }
            ActivityScenario.launch<WidgetEventDetailActivity>(widget).use { scenario ->
                compose.waitUntil(5_000) { compose.onAllNodesWithText(title).fetchSemanticsNodes().isNotEmpty() }
                scenario.recreate()
                checkSingleDetail(title)
            }
        }
    }

    @Test
    fun inFlightLegacySnoozeBroadcastsDecodeHistoricalFiveFieldsWithoutAlarmMetadata() {
        val legacy = Intent().setData(Uri.parse("calwidget://snooze/row/15338"))
            .putExtra("eventId", "row")
            .putExtra("occurrenceStart", 1_325_239_200_000L)
            .putExtra("allDayDate", 15_338L)
            .putExtra("targetStart", 1_325_239_200_000L)
            .putExtra("targetDate", 15_338L)
        val fields = LegacyOccurrenceRef("row", 1_325_239_200_000L, 15_338L, 1_325_239_200_000L, 15_338L)
        for ((action, expected) in listOf(
            ReminderReceiver.ACTION_SNOOZE to ReminderAction.SNOOZE,
            ReminderReceiver.ACTION_SNOOZE_FIRE to ReminderAction.SNOOZE_FIRE,
        )) {
            val replay = Intent(legacy).setAction(action)
            val parsed = replay.toReminderRequest(requireNotNull(replay.reminderAction()))
            assertEquals(ReminderRequest.Legacy(expected, fields, null, null, legacy.dataString), parsed)
        }
    }

    @Test
    fun legacyBroadcastsRevalidateAndDeliverCompatibilityNoticeOrStoreSnooze() {
        grantNotifications()
        withTestCalendars(context, listOf("0.7 广播回放")) { ids ->
            val calendarId = ids.single()
            val start = LocalDate.now().minusDays(2)
            val event = AppGraph.events.create(calendarId, EventDraft(
                "来自旧版的稍后提醒",
                EventTiming.AllDay(start, start.plusDays(1)),
                reminders = listOf(ReminderSpec.AllDayAt(0, LocalTime.of(9, 0))),
            ))
            val id = OccurrenceId.Single(SeriesKey(calendarId, event.uid))
            val tag = "legacy-snooze-fire." + DefaultOccurrenceIdCodec.encode(id)
            val notifications = context.getSystemService(NotificationManager::class.java)
            fun replay(action: String) {
                context.sendBroadcast(Intent(context, ReminderReceiver::class.java).setAction(action)
                    .setData(Uri.parse("calwidget://snooze-fire/${event.id}/${start.toEpochDay()}"))
                    .putExtra("eventId", event.id)
                    .putExtra("allDayDate", start.toEpochDay()))
            }

            try {
                replay(ReminderReceiver.ACTION_SNOOZE_FIRE)
                compose.waitUntil(5_000) { notifications.activeNotifications.any { it.tag == tag } }
                assertTrue(AppGraph.snoozes.list().none { it.calendarId == calendarId })
                replay(ReminderReceiver.ACTION_SNOOZE)
                compose.waitUntil(5_000) { AppGraph.snoozes.list().any { it.calendarId == calendarId } }
            } finally {
                runBlocking { ReminderScheduler.hideCalendar(context, calendarId) }
            }
        }
    }

    private fun grantNotifications() {
        InstrumentationRegistry.getInstrumentation().uiAutomation.grantRuntimePermission(
            context.packageName, Manifest.permission.POST_NOTIFICATIONS,
        )
    }

    private fun checkSingleDetail(title: String) {
        compose.waitUntil(5_000) { compose.onAllNodesWithText(title).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithContentDescription("删除").performClick()
        compose.onNodeWithText("删除事件").assertIsDisplayed()
        compose.onNodeWithText("删除整个系列").assertDoesNotExist()
        compose.onNodeWithText("取消").performClick()
    }
}
