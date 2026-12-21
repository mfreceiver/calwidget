package cn.vectory.calwidget.reminder

import android.Manifest
import android.annotation.SuppressLint
import android.app.AlarmManager
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.util.Log
import android.widget.Toast
import androidx.core.app.NotificationChannelCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import cn.vectory.calwidget.R
import cn.vectory.calwidget.core.domain.AlarmIdCodec
import cn.vectory.calwidget.core.domain.AlarmIdentity
import cn.vectory.calwidget.core.model.ReminderOptions
import cn.vectory.calwidget.core.series.DateRange
import cn.vectory.calwidget.core.series.DefaultOccurrenceIdCodec
import cn.vectory.calwidget.core.series.InstantRange
import cn.vectory.calwidget.core.storage.LegacyOccurrenceRef
import cn.vectory.calwidget.core.storage.Snooze
import cn.vectory.calwidget.core.storage.TodoRecord
import cn.vectory.calwidget.di.AppGraph
import cn.vectory.calwidget.ui.common.CalendarColors
import cn.vectory.calwidget.ui.common.EventText
import cn.vectory.calwidget.widget.WidgetEventDetailActivity
import cn.vectory.calwidget.widget.legacyOccurrenceRef
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

class ReminderReceiver : BroadcastReceiver() {
    companion object {
        const val ACTION_FIRE = "cn.vectory.calwidget.action.REMINDER_FIRE"
        const val ACTION_SNOOZE = "cn.vectory.calwidget.action.REMINDER_SNOOZE"
        const val ACTION_SNOOZE_FIRE = "cn.vectory.calwidget.action.REMINDER_SNOOZE_FIRE"
        const val CHANNEL_ID = "reminders"
        internal const val EXTRA_APPOINTMENT = "appointment"
        internal const val EXTRA_SNOOZE_DUE_MS = "snoozeDueMs"
        internal const val EXTRA_REFRESH = "refresh"
    }

    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.reminderAction() ?: return
        val pending = goAsync()
        ReminderScheduler.scope.launch {
            try {
                ReminderScheduler.receive(context.applicationContext, intent.toReminderRequest(action))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w("CalWidget", "处理提醒广播失败", e)
            } finally {
                pending.finish()
            }
        }
    }
}

internal fun Intent.reminderAction(): ReminderAction? = when (action) {
    ReminderReceiver.ACTION_FIRE -> ReminderAction.FIRE
    ReminderReceiver.ACTION_SNOOZE -> ReminderAction.SNOOZE
    ReminderReceiver.ACTION_SNOOZE_FIRE -> ReminderAction.SNOOZE_FIRE
    else -> null
}

internal fun Intent.toReminderRequest(action: ReminderAction): ReminderRequest? {
    if (getBooleanExtra(ReminderReceiver.EXTRA_REFRESH, false)) return null
    if (hasExtra(ReminderReceiver.EXTRA_APPOINTMENT)) {
        val appointment = getStringExtra(ReminderReceiver.EXTRA_APPOINTMENT)?.let(UnifiedAlarmAppointment::decode) ?: return null
        val due = if (action == ReminderAction.SNOOZE_FIRE && hasExtra(ReminderReceiver.EXTRA_SNOOZE_DUE_MS)) {
            @Suppress("DEPRECATION")
            (extras?.get(ReminderReceiver.EXTRA_SNOOZE_DUE_MS) as? Long) ?: return null
        } else null
        if (action == ReminderAction.SNOOZE_FIRE && due == null) return null
        return when (val identity = appointment.identity) {
            is AlarmIdentity.EventAlarm ->
                ReminderRequest.Current(action, AlarmAppointment(identity.alarmId, appointment.expectedAt), due)
            is AlarmIdentity.TodoAlarm ->
                ReminderRequest.Todo(action, appointment, due)
        }
    }
    val ref = legacyOccurrenceRef() ?: return null
    return ReminderRequest.Legacy(action, ref, getStringExtra("key"),
        getIntExtra("minutes", Int.MIN_VALUE).takeUnless { it == Int.MIN_VALUE }, dataString)
}

private const val REQ_SNOOZE_FIRE = 7311
private const val REQ_SNOOZE_BUTTON = 7312
private const val REQ_CONTENT = 7313
private const val REQ_TODO_CONTENT = 7314
private const val NOTICE_ID = 7300
private const val EXTRA_ROUTE = "cn.vectory.calwidget.extra.ROUTE"
private const val ROUTE_TODOS = "todos"
private const val MAIN_ACTIVITY_CLASS = "cn.vectory.calwidget.MainActivity"

internal fun snoozeButton(context: Context, appointment: AlarmAppointment): PendingIntent =
    unifiedSnoozeButton(context, UnifiedAlarmAppointment.fromEvent(appointment))

internal fun unifiedSnoozeButton(context: Context, appointment: UnifiedAlarmAppointment): PendingIntent =
    PendingIntent.getBroadcast(
        context, REQ_SNOOZE_BUTTON,
        alarmIntent(context, ReminderReceiver.ACTION_SNOOZE, appointment),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )

private fun alarmIntent(context: Context, action: String, appointment: UnifiedAlarmAppointment, dueMs: Long? = null): Intent =
    Intent(context, ReminderReceiver::class.java).setAction(action)
        .setData(Uri.Builder().scheme("calwidget").authority("alarm-v1").appendPath(appointment.alarmKey)
            .appendPath(appointment.expectedAt.epochSecond.toString()).apply { dueMs?.let { appendPath(it.toString()) } }.build())
        .putExtra(ReminderReceiver.EXTRA_APPOINTMENT, appointment.firedKey)
        .apply { dueMs?.let { putExtra(ReminderReceiver.EXTRA_SNOOZE_DUE_MS, it) } }

internal class AndroidReminderOutput(private val context: Context) : ReminderOutput {
    private val notifications = NotificationManagerCompat.from(context)

    @SuppressLint("MissingPermission")
    override fun post(notice: ReminderNotice, zone: ZoneId): Boolean {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED ||
            !notifications.areNotificationsEnabled()) return false
        val occurrence = notice.occurrence
        val span = occurrence.span
        val body = listOfNotNull(EventText.rangeText(span, zone), occurrence.effective.location?.takeIf { it.isNotBlank() }).joinToString(" · ")
        notifications.createNotificationChannel(
            NotificationChannelCompat.Builder(ReminderReceiver.CHANNEL_ID, NotificationManagerCompat.IMPORTANCE_HIGH)
                .setName(context.getString(R.string.notification_channel_reminders))
                .setDescription("日程提醒")
                .build(),
        )
        val intent = PendingIntent.getActivity(
            context, REQ_CONTENT, WidgetEventDetailActivity.contentIntent(context, occurrence.id),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val builder = NotificationCompat.Builder(context, ReminderReceiver.CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification_reminder)
            .setColor(CalendarColors.parseArgb(notice.calendar.effectiveColor).toInt())
            .setContentTitle(occurrence.effective.summary.ifBlank { "(无标题)" })
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setCategory(NotificationCompat.CATEGORY_EVENT)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .setContentIntent(intent)
        when (span) {
            is DateRange -> builder.setShowWhen(false)
            is InstantRange -> builder.setWhen(span.start.toEpochMilli())
        }
        notice.snooze?.let { builder.addAction(0, "${ReminderOptions.SNOOZE_MINUTES} 分钟后再提醒", snoozeButton(context, it)) }
        notifications.notify(notice.tag, NOTICE_ID, builder.build())
        return true
    }

    @SuppressLint("MissingPermission")
    override fun postTodo(notice: TodoReminderNotice, zone: ZoneId): Boolean {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED ||
            !notifications.areNotificationsEnabled()) return false
        val todo = notice.todo
        val body = listOfNotNull(todoDueText(todo, zone), notice.calendar.displayName.takeIf { it.isNotBlank() }).joinToString(" · ")
        notifications.createNotificationChannel(
            NotificationChannelCompat.Builder(ReminderReceiver.CHANNEL_ID, NotificationManagerCompat.IMPORTANCE_HIGH)
                .setName(context.getString(R.string.notification_channel_reminders))
                .setDescription("日程提醒")
                .build(),
        )
        val launchIntent = (context.packageManager.getLaunchIntentForPackage(context.packageName)
            ?: Intent().setClassName(context, MAIN_ACTIVITY_CLASS))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            .putExtra(EXTRA_ROUTE, ROUTE_TODOS)
        val intent = PendingIntent.getActivity(
            context, REQ_TODO_CONTENT, launchIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val builder = NotificationCompat.Builder(context, ReminderReceiver.CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification_reminder)
            .setColor(CalendarColors.parseArgb(notice.calendar.effectiveColor).toInt())
            .setContentTitle(todo.summary.ifBlank { "(无标题)" })
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setCategory(NotificationCompat.CATEGORY_REMINDER)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .setContentIntent(intent)
        if (todo.dueIsAllDay) {
            builder.setShowWhen(false)
        } else {
            todo.effectiveDueEpochMs?.let(builder::setWhen)
        }
        notice.snooze?.let { builder.addAction(0, "${ReminderOptions.SNOOZE_MINUTES} 分钟后再提醒", unifiedSnoozeButton(context, it)) }
        notifications.notify(notice.tag, NOTICE_ID, builder.build())
        return true
    }

    private fun todoDueText(todo: TodoRecord, zone: ZoneId): String? {
        val dueDate = todo.dueDate
        val dueMs = todo.effectiveDueEpochMs
        return when {
            todo.dueIsAllDay && !dueDate.isNullOrBlank() ->
                "截止：${EventText.fullDate(LocalDate.parse(dueDate))} · 全天"
            dueMs != null ->
                "截止：${EventText.dateTime(Instant.ofEpochMilli(dueMs), zone)}"
            else -> null
        }
    }

    override fun schedule(row: Snooze, at: Instant) {
        val intent = snoozeFireIntent(row) ?: return
        val pending = PendingIntent.getBroadcast(context, REQ_SNOOZE_FIRE, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        ReminderScheduler.scheduleExactOrBestEffort(context, at.toEpochMilli(), pending)
    }

    override fun cancel(row: Snooze) {
        val intent = snoozeFireIntent(row) ?: return
        val pending = PendingIntent.getBroadcast(context, REQ_SNOOZE_FIRE, intent,
            PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE) ?: return
        context.getSystemService(AlarmManager::class.java)?.cancel(pending)
        pending.cancel()
    }

    private fun snoozeFireIntent(row: Snooze): Intent? = AlarmIdCodec.decodeIdentity(row.alarmKey)?.let {
        alarmIntent(context, ReminderReceiver.ACTION_SNOOZE_FIRE,
            UnifiedAlarmAppointment(it, Instant.ofEpochSecond(row.expectedAtS)), row.dueAtMs)
    }

    override fun cancelNotice(tag: String) = notifications.cancel(tag, NOTICE_ID)

    override fun cancelLegacyNotice(ref: LegacyOccurrenceRef) {
        val timed = "${ref.eventId}|${ref.occurrenceStartMs}"
        val tagged = ref.allDayEpochDay?.let { "${ref.eventId}|day:$it" } ?: timed
        notifications.cancel(tagged, legacyNotificationId(tagged))
        if (ref.allDayEpochDay == null || ref.occurrenceStartMs != null) notifications.cancel(legacyNotificationId(timed))
    }

    override fun legacyNeedsNewNotice() {
        androidx.core.os.HandlerCompat.createAsync(android.os.Looper.getMainLooper()).post {
            Toast.makeText(context, "此日程包含多条提醒，请使用新版通知", Toast.LENGTH_SHORT).show()
        }
    }

    fun cancelCalendarNotices(calendarId: String) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        for (notice in manager.activeNotifications) {
            val tag = notice.tag ?: continue
            if (ownerCalendarOf(tag, notice.id) == calendarId) notifications.cancel(tag, notice.id)
        }
    }

    /** 仅撤销该集合的待办提醒通知；日程通知与延后提醒保持不变。 */
    fun cancelTodoNotices(calendarId: String) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        for (notice in manager.activeNotifications) {
            val tag = notice.tag ?: continue
            if (AlarmIdCodec.decodeIdentity(tag) !is AlarmIdentity.TodoAlarm) continue
            if (ownerCalendarOf(tag, notice.id) == calendarId) notifications.cancel(tag, notice.id)
        }
    }

    /** 通知 tag 所属集合；AppGraph 的 owner 定位只在这里引用一次。 */
    private fun ownerCalendarOf(tag: String, noticeId: Int): String? {
        val lookupOwner = AppGraph::noticeOwnerCalendarId
        return when (val identity = AlarmIdCodec.decodeIdentity(tag)) {
            is AlarmIdentity.EventAlarm -> identity.alarmId.occurrenceId.seriesKey.calendarId
            is AlarmIdentity.TodoAlarm -> lookupOwner(null, identity.todoId)
            null -> {
                val legacySeries = tag.takeIf { it.startsWith("legacy-snooze-fire.") }
                    ?.removePrefix("legacy-snooze-fire.")?.let(DefaultOccurrenceIdCodec::decode)?.seriesKey
                legacySeries?.calendarId ?: tag.let {
                    val split = it.lastIndexOf('|')
                    if (split < 0 || legacyNotificationId(it) != noticeId) null
                    else lookupOwner(it.substring(0, split), null)
                }
            }
        }
    }

    private fun legacyNotificationId(tag: String): Int = (7300 + (tag.hashCode() and 0x3FFFFF)) and 0x7FFFFFF
}
