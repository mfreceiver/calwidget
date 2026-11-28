package cn.vectory.calwidget.reminder

import android.annotation.SuppressLint
import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import cn.vectory.calwidget.core.domain.ReminderCandidate
import cn.vectory.calwidget.core.domain.ReminderPlanner
import cn.vectory.calwidget.core.domain.ReminderTrigger
import cn.vectory.calwidget.core.model.ReminderSpec
import cn.vectory.calwidget.core.ical.AlarmTrigger
import cn.vectory.calwidget.core.ical.IcsEditor
import cn.vectory.calwidget.core.model.SyncStatus
import cn.vectory.calwidget.core.storage.FiredReminderRepository
import cn.vectory.calwidget.widget.WidgetAgendaLoader
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId

@EntryPoint
@InstallIn(SingletonComponent::class)
interface ReminderEntryPoint {
    fun firedReminders(): FiredReminderRepository
    fun icsEditor(): IcsEditor
}

/**
 * 链式本地提醒：每次（本地增删改、同步结束、开机、时间/时区变化）重算整份计划，
 * 只向 AlarmManager 注册「最近一次」触发；触发后由 [ReminderReceiver] 发通知并续上下一次。
 */
object ReminderScheduler {
    const val REQ_NEXT = 7201
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val mutex = Mutex()

    fun rescheduleAll(context: Context) {
        val ctx = context.applicationContext
        scope.launch { mutex.withLock { runCatching { reschedule(ctx) } } }
    }

    /** 同步执行版（供 Receiver 的 goAsync 协程调用）。 */
    suspend fun rescheduleNow(context: Context) {
        val ctx = context.applicationContext
        mutex.withLock { runCatching { reschedule(ctx) } }
    }

    private suspend fun reschedule(context: Context) {
        val ep = EntryPointAccessors.fromApplication(context.applicationContext, ReminderEntryPoint::class.java)
        val plan = plan(context, Instant.now(), ep.icsEditor(), ep.firedReminders())
        val next = ReminderPlanner.nextTriggerAt(plan)
        val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val pi = nextPendingIntent(context)
        am.cancel(pi)
        if (next == null) return
        // 5 秒宽限：避免刚触发即被视为「已过时」而丢弃。
        val triggerAt = next.toEpochMilli().coerceAtLeast(System.currentTimeMillis() + 5_000L)
        val intent = Intent(context, ReminderReceiver::class.java)
            .setAction(ReminderReceiver.ACTION_FIRE)
            .putExtra(ReminderReceiver.EXTRA_KEY, plan.first().key)
            .putExtra(ReminderReceiver.EXTRA_EVENT_ID, plan.first().eventId)
            .putExtra(ReminderReceiver.EXTRA_OCCURRENCE_START, plan.first().occurrenceStart.toEpochMilli())
            .putExtra(ReminderReceiver.EXTRA_MINUTES, plan.first().triggerMinutes ?: Int.MIN_VALUE)
        val full = PendingIntent.getBroadcast(context, REQ_NEXT, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        scheduleExactOrBestEffort(context, triggerAt, full)
    }

    /** 清单已声明日历专属 USE_EXACT_ALARM；运行时先判 canScheduleExact 并捕获异常，受限时静默回落 setAndAllowWhileIdle。 */
    @SuppressLint("MissingPermission")
    fun scheduleExactOrBestEffort(context: Context, triggerAtMs: Long, pendingIntent: PendingIntent) {
        val am = context.getSystemService(AlarmManager::class.java) ?: return
        val scheduledExactly = canScheduleExact(context) && runCatching {
            am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAtMs, pendingIntent)
            true
        }.getOrDefault(false)
        if (!scheduledExactly) {
            runCatching { am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAtMs, pendingIntent) }
        }
    }

    fun canScheduleExact(context: Context): Boolean {
        return runCatching {
            context.getSystemService(AlarmManager::class.java)?.canScheduleExactAlarms() == true
        }.getOrDefault(false)
    }

    fun cancel(context: Context) {
        val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        am.cancel(nextPendingIntent(context))
    }

    private fun nextPendingIntent(context: Context): PendingIntent = PendingIntent.getBroadcast(
        context, REQ_NEXT, Intent(context, ReminderReceiver::class.java).setAction(ReminderReceiver.ACTION_FIRE),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )

    /** 候选 = 可见日历、窗口 [now-1d, now+14d]、未删除的事件，每个事件带其 DISPLAY VALARM 触发器。 */
    fun plan(context: Context, now: Instant, icsEditor: IcsEditor, fired: FiredReminderRepository): List<cn.vectory.calwidget.core.domain.PlannedReminder> {
        val zone = ZoneId.systemDefault()
        val windowEnd = now.plus(Duration.ofDays(ReminderPlanner.WINDOW_DAYS.toLong()))
        val rows = WidgetAgendaLoader.occurrencesInRange(context, now.minus(Duration.ofDays(1)), windowEnd, zone)
            .filter { it.event.syncStatus != SyncStatus.DELETED_LOCAL }
        val candidates = rows.mapNotNull { s ->
            val parsed = WidgetAgendaLoader.parse(icsEditor, s.event) ?: return@mapNotNull null
            val triggers = parsed.displayAlarms.mapNotNull { a -> a.trigger?.toTrigger() }
            if (triggers.isEmpty()) null else ReminderCandidate(s.event.id, s.occurrence, triggers)
        }
        val firedKeys = candidates.flatMap { c ->
            c.triggers.mapNotNull { t ->
                ReminderPlanner.resolve(t, c.occurrence, zone)?.let { r -> ReminderPlanner.key(c.eventId, c.occurrence, r.second) }
            }
        }.filter { fired.isFired(it) }.toSet()
        return ReminderPlanner.plan(now, zone, candidates, firedKeys)
    }

    /** VALARM → 触发器：相对开始（任意 RELATED=START 偏移，全天事件折算为 AllDayAt）；RELATED=END 与绝对触发之外的形式忽略。 */
    fun AlarmTrigger.toTrigger(): ReminderTrigger? = when (this) {
        is AlarmTrigger.Absolute -> ReminderTrigger.Absolute(instant)
        is AlarmTrigger.Relative -> {
            if (!relatedStart) null
            else ReminderTrigger.Relative(ReminderSpec.BeforeStart(-duration.toMinutes().toInt()))
        }
    }
}
