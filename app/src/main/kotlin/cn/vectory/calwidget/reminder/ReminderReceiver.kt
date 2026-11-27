package cn.vectory.calwidget.reminder

import android.Manifest
import android.app.AlarmManager
import android.app.PendingIntent
import android.util.Log
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import androidx.core.net.toUri
import android.os.Build
import androidx.core.app.NotificationChannelCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import cn.vectory.calwidget.R
import cn.vectory.calwidget.core.ical.EventSchedule
import cn.vectory.calwidget.core.ical.DefaultRecurrenceExpander
import cn.vectory.calwidget.core.ical.Occurrence
import cn.vectory.calwidget.core.model.ReminderOptions
import cn.vectory.calwidget.di.AppGraph
import cn.vectory.calwidget.ui.common.CalendarColors
import cn.vectory.calwidget.widget.WidgetEventDetailActivity
import dagger.hilt.android.AndroidEntryPoint
import dagger.hilt.android.EntryPointAccessors
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.time.Duration
import java.time.Instant
import java.time.ZoneId

/**
 * 链式提醒触发：发高优先级通知（操作「10 分钟后再提醒」；点击 → 查看模式卡片），记录已触发，续注册下一次。
 * 「稍后提醒」为本地闹钟（不写入 VALARM）：通知按钮 → [ACTION_SNOOZE] 设一次性闹钟 → 到点 [ACTION_SNOOZE_FIRE] 再通知。
 */
@AndroidEntryPoint
class ReminderReceiver : BroadcastReceiver() {
    companion object {
        const val ACTION_FIRE = "cn.vectory.calwidget.action.REMINDER_FIRE"
        const val ACTION_SNOOZE = "cn.vectory.calwidget.action.REMINDER_SNOOZE"
        const val ACTION_SNOOZE_FIRE = "cn.vectory.calwidget.action.REMINDER_SNOOZE_FIRE"
        const val EXTRA_KEY = "key"
        const val EXTRA_EVENT_ID = "eventId"
        const val EXTRA_OCCURRENCE_START = "occurrenceStart"
        const val EXTRA_MINUTES = "minutes"
        const val CHANNEL_ID = "reminders"
        private const val TAG = "ReminderReceiver"
        private const val REQ_SNOOZE_FIRE = 7311
        private const val REQ_SNOOZE_BUTTON = 7312
        private const val REQ_CONTENT = 7313
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    override fun onReceive(context: Context, intent: Intent) {
        val ctx = context.applicationContext
        val eventId = intent.getStringExtra(EXTRA_EVENT_ID) ?: return
        val occ = intent.getLongExtra(EXTRA_OCCURRENCE_START, -1L).takeIf { it >= 0 }?.let(Instant::ofEpochMilli)
        Log.i(TAG, "收到提醒广播 action=${intent.action} event=$eventId occ=$occ")
        when (intent.action) {
            ACTION_FIRE, ACTION_SNOOZE_FIRE -> {
                val key = intent.getStringExtra(EXTRA_KEY)
                val minutes = intent.getIntExtra(EXTRA_MINUTES, Int.MIN_VALUE).takeIf { it != Int.MIN_VALUE }
                val pending = goAsync()
                scope.launch {
                    try {
                        if (intent.action == ACTION_FIRE && key != null) {
                            val fired = EntryPointAccessors.fromApplication(ctx, ReminderEntryPoint::class.java).firedReminders()
                            runCatching { fired.markFired(key) }
                        }
                        runCatching { notify(ctx, eventId, occ, key, minutes) }
                            .onFailure { Log.w(TAG, "提醒通知失败: ${it.message}", it) }
                        runCatching { ReminderScheduler.rescheduleNow(ctx) }
                            .onFailure { Log.w(TAG, "重新调度提醒失败: ${it.message}", it) }
                    } finally {
                        pending.finish()
                    }
                }
            }
            ACTION_SNOOZE -> {
                scheduleSnooze(ctx, eventId, occ)
                // 同一事件实例只保留一条通知（稍后提醒与准时提醒共用 id）
                NotificationManagerCompat.from(ctx).cancel(notificationId("$eventId|${occ?.toEpochMilli()}"))
            }
        }
    }

    /** 仅本地闹钟，不改变已触发记录。 */
    fun scheduleSnooze(ctx: Context, eventId: String, occ: Instant?) {
        val am = ctx.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val at = System.currentTimeMillis() + Duration.ofMinutes(ReminderOptions.SNOOZE_MINUTES.toLong()).toMillis()
        val pi = PendingIntent.getBroadcast(
            ctx, REQ_SNOOZE_FIRE,
            Intent(ctx, ReminderReceiver::class.java).setAction(ACTION_SNOOZE_FIRE)
                .setData("calwidget://snooze-fire/$eventId/${occ?.toEpochMilli()}".toUri())
                .putExtra(EXTRA_EVENT_ID, eventId)
                .apply { occ?.let { putExtra(EXTRA_OCCURRENCE_START, it.toEpochMilli()) } },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        if (ReminderScheduler.canScheduleExact(ctx)) am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi)
        else am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi)
    }

    private suspend fun notify(ctx: Context, eventId: String, occ: Instant?, key: String?, minutes: Int?) {
        val event = runCatching { AppGraph.events.get(eventId) }.onFailure { Log.w(TAG, "读取事件失败: ${it.message}", it) }.getOrNull() ?: run { Log.i(TAG, "事件不存在，跳过通知"); return }
        if (event.deletedAtMs != null) return
        val calendar = runCatching { AppGraph.calendars.get(event.calendarId) }.getOrNull()
        if (calendar?.isVisible == false) return
        val ep = EntryPointAccessors.fromApplication(ctx, ReminderEntryPoint::class.java)
        val zone = ZoneId.systemDefault()
        val occurrence = occ?.let { o -> resolveOccurrence(ep.icsEditor(), event, o, zone) }
        val title = event.summary.ifBlank { "(无标题)" }
        val start = occurrence?.start ?: occ ?: Instant.ofEpochMilli(event.startEpochMs)
        val body = buildString {
            append(whenText(start, zone))
            occurrence?.takeIf { it.end > start }?.let { append(" – ").append(whenText(it.end, zone)) }
            event.location?.takeIf { it.isNotBlank() }?.let { append(" · ").append(it) }
        }
        if (ContextCompat.checkSelfPermission(ctx, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            Log.i(TAG, "缺少通知权限，跳过通知"); return
        }
        val nm = NotificationManagerCompat.from(ctx)
        nm.createNotificationChannel(
            NotificationChannelCompat.Builder(CHANNEL_ID, NotificationManagerCompat.IMPORTANCE_HIGH)
                .setName(ctx.getString(R.string.notification_channel_reminders))
                .setDescription("日程开始前提醒")
                .build(),
        )
        val contentIntent = PendingIntent.getActivity(
            ctx, REQ_CONTENT,
            Intent(ctx, WidgetEventDetailActivity::class.java)
                .putExtra(WidgetEventDetailActivity.EXTRA_EVENT_ID, eventId)
                .apply { occ?.let { putExtra(WidgetEventDetailActivity.EXTRA_OCCURRENCE_START, it.toEpochMilli()) } }
                .putExtra(WidgetEventDetailActivity.EXTRA_FROM_NOTIFICATION, true)
                .setData("calwidget://detail/$eventId/${occ?.toEpochMilli()}".toUri())
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val snoozeIntent = PendingIntent.getBroadcast(
            ctx, REQ_SNOOZE_BUTTON,
            Intent(ctx, ReminderReceiver::class.java).setAction(ACTION_SNOOZE)
                .setData("calwidget://snooze/$eventId/${occ?.toEpochMilli()}".toUri())
                .putExtra(EXTRA_EVENT_ID, eventId)
                .apply { occ?.let { putExtra(EXTRA_OCCURRENCE_START, it.toEpochMilli()) } },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val id = notificationId("$eventId|${occ?.toEpochMilli()}")
        val color = calendar?.let { CalendarColors.parseArgb(it.effectiveColor) } ?: CalendarColors.DEFAULT_ARGB
        val notification = NotificationCompat.Builder(ctx, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification_reminder)
            .setColor(color.toInt())
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setCategory(NotificationCompat.CATEGORY_EVENT)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .setWhen(start.toEpochMilli())
            .setContentIntent(contentIntent)
            .addAction(0, "${ReminderOptions.SNOOZE_MINUTES} 分钟后再提醒", snoozeIntent)
            .build()
        runCatching { nm.notify(id, notification) }
    }

    private fun resolveOccurrence(icsEditor: cn.vectory.calwidget.core.ical.IcsEditor, event: cn.vectory.calwidget.core.model.Event, start: Instant, zone: ZoneId): Occurrence? {
        val schedule = EventSchedule(icsEditor, DefaultRecurrenceExpander())
        val list = schedule.occurrences(listOf(event), start.minus(Duration.ofDays(2)), start.plus(Duration.ofDays(2)), zone)
        return list.firstOrNull { s -> if (s.occurrence.allDay) s.occurrence.allDayStart?.atStartOfDay(zone)?.toInstant() == start else s.occurrence.start == start }?.occurrence
    }

    private fun notificationId(s: String): Int = (7300 + (s.hashCode() and 0x3FFFFF)) and 0x7FFFFFF

    private fun whenText(instant: Instant, zone: ZoneId): String {
        val z = instant.atZone(zone)
        val today = java.time.LocalDate.now(zone)
        val d = z.toLocalDate()
        val day = when (d) {
            today -> "今天"
            today.plusDays(1) -> "明天"
            else -> "${d.monthValue}月${d.dayOfMonth}日"
        }
        return "$day %02d:%02d".format(z.hour, z.minute)
    }
}
