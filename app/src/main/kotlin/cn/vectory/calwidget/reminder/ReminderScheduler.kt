package cn.vectory.calwidget.reminder

import android.annotation.SuppressLint
import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import android.util.Log
import cn.vectory.calwidget.core.domain.AlarmIdCodec
import cn.vectory.calwidget.core.domain.AlarmIdentity
import cn.vectory.calwidget.core.domain.PlannedAlarm
import cn.vectory.calwidget.core.domain.PlannedTodoAlarm
import cn.vectory.calwidget.core.domain.ReminderPlanner
import cn.vectory.calwidget.core.ical.VTodoEditor
import cn.vectory.calwidget.core.series.Completeness
import cn.vectory.calwidget.core.storage.CalendarRepository
import cn.vectory.calwidget.core.storage.ReminderRead
import cn.vectory.calwidget.core.storage.SeriesRepository
import cn.vectory.calwidget.core.storage.Snooze
import cn.vectory.calwidget.core.storage.SnoozeRepository
import cn.vectory.calwidget.core.storage.TodoRepository
import cn.vectory.calwidget.data.OCCURRENCE_READ_BUDGET
import cn.vectory.calwidget.data.OCCURRENCE_RETRY_SECONDS
import cn.vectory.calwidget.di.AppGraph
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId

/** REQ_NEXT 是旧包、新版事件与待办共用的单链链头。稍后提醒使用完整预约元组各自预约。 */
object ReminderScheduler {
    const val REQ_NEXT = 7201
    private const val TAG = "CalWidget"
    private const val MIN_ALARM_DELAY_MS = 1L
    private const val CONCURRENT_ALARM_BUDGET_MS = 2_500L
    internal val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Mutex()

    fun rescheduleAll(context: Context) {
        scope.launch { rescheduleNow(context.applicationContext) }
    }

    suspend fun rescheduleNow(context: Context) = lock.withLock {
        val ctx = context.applicationContext
        val deps = AppGraph.reminderDeps()
        val now = Instant.now()
        val zone = ZoneId.systemDefault()
        val delivery = delivery(ctx, deps)
        for (row in safely { deps.snoozes.list() }.orEmpty()) {
            safely {
                if (delivery.recheckSnooze(row, now, zone, deliver = false) == DeliveryResult.RETRY) {
                    AndroidReminderOutput(ctx).schedule(row, now.plusSeconds(OCCURRENCE_RETRY_SECONDS))
                }
            }
        }
        safely { scheduleChain(ctx, deps, now, zone) }
    }

    internal suspend fun receive(context: Context, request: ReminderRequest?) = lock.withLock {
        val deps = AppGraph.reminderDeps()
        val now = Instant.now()
        val zone = ZoneId.systemDefault()
        val outcome = safely { request?.let { delivery(context, deps).handle(it, now, zone) } }
            ?: if (request == null) DeliveryResult.DONE else DeliveryResult.RETRY
        val retryAt = now.plusSeconds(OCCURRENCE_RETRY_SECONDS)
        var retryChain = outcome == DeliveryResult.RETRY
        val firedAppointment = when (request) {
            is ReminderRequest.Current -> request.takeIf { it.action == ReminderAction.FIRE }
                ?.alarm?.let(UnifiedAlarmAppointment::fromEvent)
            is ReminderRequest.Todo -> request.takeIf { it.action == ReminderAction.FIRE }?.alarm
            is ReminderRequest.Legacy, null -> null
        }
        if (retryChain) {
            when (request) {
                is ReminderRequest.Current -> if (request.action != ReminderAction.FIRE) {
                    retryChain = false
                    when (request.action) {
                        ReminderAction.SNOOZE ->
                            scheduleExactOrBestEffort(context, retryAt.toEpochMilli(), snoozeButton(context, request.alarm))
                        ReminderAction.SNOOZE_FIRE -> deps.snoozes.get(request.alarm.alarmKey)?.takeIf {
                            it.dueAtMs == request.snoozeDueMs && it.expectedAtS == request.alarm.expectedAt.epochSecond
                        }?.let { AndroidReminderOutput(context).schedule(it, retryAt) }
                        ReminderAction.FIRE -> Unit
                    }
                }
                is ReminderRequest.Todo -> if (request.action != ReminderAction.FIRE) {
                    retryChain = false
                    when (request.action) {
                        ReminderAction.SNOOZE ->
                            scheduleExactOrBestEffort(context, retryAt.toEpochMilli(), unifiedSnoozeButton(context, request.alarm))
                        ReminderAction.SNOOZE_FIRE -> deps.snoozes.get(request.alarm.alarmKey)?.takeIf {
                            it.dueAtMs == request.snoozeDueMs && it.expectedAtS == request.alarm.expectedAt.epochSecond
                        }?.let { AndroidReminderOutput(context).schedule(it, retryAt) }
                        ReminderAction.FIRE -> Unit
                    }
                }
                is ReminderRequest.Legacy, null -> Unit
            }
        }
        safely {
            scheduleChain(context, deps, now, zone, retryChain, firedAppointment)
        }
    }

    suspend fun hideCalendar(context: Context, calendarId: String) = lock.withLock {
        val output = AndroidReminderOutput(context.applicationContext)
        AppGraph.reminderDeps().snoozes.removeCalendar(calendarId).forEach(output::cancel)
        output.cancelCalendarNotices(calendarId)
    }

    /** 关闭待办兼容时只撤销该集合的待办延后与通知，保留日程提醒与延后。 */
    suspend fun hideTodos(context: Context, calendarId: String, snoozes: SnoozeRepository) = lock.withLock {
        val output = AndroidReminderOutput(context.applicationContext)
        filterTodoSnoozes(calendarId, snoozes.list())
            .forEach { row -> if (snoozes.removeIfCurrent(row)) output.cancel(row) }
        output.cancelTodoNotices(calendarId)
    }

    private fun delivery(context: Context, deps: AppGraph.ReminderDeps) = ReminderDelivery(
        series = deps.series,
        snoozes = deps.snoozes,
        markFired = deps.fired::markFired,
        output = AndroidReminderOutput(context),
        todos = deps.todos,
        calendars = deps.calendars,
        todoZoneProvider = ZoneId::systemDefault,
        isFired = deps.fired::isFired,
        todoEditor = deps.todoEditor ?: VTodoEditor(),
    )

    private fun scheduleChain(
        context: Context,
        deps: AppGraph.ReminderDeps,
        now: Instant,
        zone: ZoneId,
        retryDelivery: Boolean = false,
        firedAppointment: UnifiedAlarmAppointment? = null,
    ) {
        val read = safely { readReminderCandidates(deps.series, now, zone) }
        if (read == null) {
            scheduleHead(context, now.plusSeconds(OCCURRENCE_RETRY_SECONDS), firedAppointment.takeIf { retryDelivery })
            return
        }
        val eventPlan = ReminderPlanner.plan(now, zone, read)
        val todoPlan = if (deps.todos != null && deps.todoEditor != null) {
            safely { readTodoPlan(deps.todos, deps.todoEditor, deps.calendars, read.firedAtMs::containsKey, now, zone) }
        } else {
            emptyList()
        }
        val merged = (eventPlan.map(ScheduledChainItem::Event) + todoPlan.orEmpty().map(ScheduledChainItem::Todo))
            .sortedWith(compareBy({ it.triggerAt }, { it.appointment.alarmKey }))
        val attempted = HashSet<UnifiedAlarmAppointment>()
        var failed = firedAppointment?.takeIf { retryDelivery }
        // 同一到期时刻的事件与待办触发器可在一次唤醒中各自重验、记账和投递。
        if (firedAppointment != null && firedAppointment.expectedAt <= now) {
            attempted += firedAppointment
            val stopAt = SystemClock.elapsedRealtime() + CONCURRENT_ALARM_BUDGET_MS
            val delivery = delivery(context, deps)
            val activeZone = delivery.currentTodoZone()
            for (item in merged) {
                if (item.triggerAt > firedAppointment.expectedAt || SystemClock.elapsedRealtime() >= stopAt) break
                if (item.triggerAt != firedAppointment.expectedAt) continue
                val appointment = item.appointment
                if (!attempted.add(appointment)) continue
                val request = when (val identity = appointment.identity) {
                    is AlarmIdentity.EventAlarm ->
                        ReminderRequest.Current(ReminderAction.FIRE, AlarmAppointment(identity.alarmId, appointment.expectedAt))
                    is AlarmIdentity.TodoAlarm ->
                        ReminderRequest.Todo(ReminderAction.FIRE, appointment)
                }
                val itemZone = if (item is ScheduledChainItem.Todo) activeZone else zone
                val outcome = safely { delivery.handle(request, now, itemZone) }
                if (outcome != DeliveryResult.DONE && failed == null) failed = appointment
            }
        }
        val next = merged.firstOrNull { it.appointment !in attempted }
        rescheduleUnifiedChainHead(
            now = now,
            read = read,
            next = next?.let { it.appointment to it.triggerAt },
            hasTodoCandidates = !todoPlan.isNullOrEmpty(),
            readFailed = todoPlan == null,
            retryDelivery = retryDelivery,
            failed = failed,
            scheduleHead = { at, appointment -> scheduleHead(context, at, appointment) },
            cancelHead = { cancelHead(context) },
        )
    }

    private fun scheduleHead(context: Context, at: Instant, appointment: UnifiedAlarmAppointment?) {
        val intent = headIntent(context)
        if (appointment != null) {
            intent.putExtra(ReminderReceiver.EXTRA_APPOINTMENT, appointment.firedKey)
        } else {
            intent.putExtra(ReminderReceiver.EXTRA_REFRESH, true)
        }
        val pending = PendingIntent.getBroadcast(context, REQ_NEXT, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        scheduleExactOrBestEffort(context, at.toEpochMilli(), pending)
    }

    private fun cancelHead(context: Context) {
        val pending = PendingIntent.getBroadcast(context, REQ_NEXT, headIntent(context),
            PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE) ?: return
        context.getSystemService(AlarmManager::class.java)?.cancel(pending)
        pending.cancel()
    }

    private fun headIntent(context: Context) =
        Intent(context, ReminderReceiver::class.java).setAction(ReminderReceiver.ACTION_FIRE)

    @SuppressLint("MissingPermission")
    internal fun scheduleExactOrBestEffort(context: Context, triggerAtMs: Long, pendingIntent: PendingIntent) {
        val am = context.getSystemService(AlarmManager::class.java) ?: return
        val at = triggerAtMs.coerceAtLeast(System.currentTimeMillis() + MIN_ALARM_DELAY_MS)
        if (canScheduleExact(context) && runCatching {
                am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pendingIntent)
            }.isSuccess) return
        safely { am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pendingIntent) }
    }

    fun canScheduleExact(context: Context): Boolean =
        runCatching { context.getSystemService(AlarmManager::class.java)?.canScheduleExactAlarms() == true }.getOrDefault(false)

    private inline fun <T> safely(action: () -> T): T? = try {
        action()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.w(TAG, "提醒操作失败", e)
        null
    }
}

private sealed interface ScheduledChainItem {
    val appointment: UnifiedAlarmAppointment
    val triggerAt: Instant

    data class Event(val planned: PlannedAlarm) : ScheduledChainItem {
        override val appointment: UnifiedAlarmAppointment =
            UnifiedAlarmAppointment.fromEvent(AlarmAppointment(planned.id, planned.triggerAt))
        override val triggerAt: Instant = planned.triggerAt
    }

    data class Todo(val planned: PlannedTodoAlarm) : ScheduledChainItem {
        override val appointment: UnifiedAlarmAppointment =
            UnifiedAlarmAppointment(planned.identity, planned.triggerAt)
        override val triggerAt: Instant = planned.triggerAt
    }
}

internal fun rescheduleChainHead(
    now: Instant,
    read: ReminderRead,
    next: PlannedAlarm?,
    retryDelivery: Boolean,
    failed: AlarmAppointment?,
    scheduleHead: (Instant, AlarmAppointment?) -> Unit,
    cancelHead: () -> Unit,
) = rescheduleUnifiedChainHead(
    now = now,
    read = read,
    next = next?.let { UnifiedAlarmAppointment.fromEvent(AlarmAppointment(it.id, it.triggerAt)) to it.triggerAt },
    hasTodoCandidates = false,
    retryDelivery = retryDelivery,
    failed = failed?.let(UnifiedAlarmAppointment::fromEvent),
    scheduleHead = { at, unified ->
        scheduleHead(at, unified?.let {
            val id = (it.identity as AlarmIdentity.EventAlarm).alarmId
            AlarmAppointment(id, it.expectedAt)
        })
    },
    cancelHead = cancelHead,
)

internal fun rescheduleUnifiedChainHead(
    now: Instant,
    read: ReminderRead,
    next: Pair<UnifiedAlarmAppointment, Instant>?,
    hasTodoCandidates: Boolean,
    readFailed: Boolean = false,
    retryDelivery: Boolean,
    failed: UnifiedAlarmAppointment?,
    scheduleHead: (Instant, UnifiedAlarmAppointment?) -> Unit,
    cancelHead: () -> Unit,
) {
    val partial = read.candidates.completeness as? Completeness.Partial
    val deliveryRetry = retryDelivery || failed != null
    val nextTriggerAt = next?.second
    val retry = now.plusSeconds(OCCURRENCE_RETRY_SECONDS).takeIf { readFailed || deliveryRetry || partial?.retryable == true }
    val refresh = when {
        // 投递失败且队列里还有已到期提醒时，也按统一退避重试，避免两者在 now+1ms 乒乓。
        retry != null && (nextTriggerAt == null || nextTriggerAt >= retry || (deliveryRetry && nextTriggerAt <= now)) -> retry
        nextTriggerAt == null -> now.plus(Duration.ofDays(1))
        else -> null
    }
    when {
        refresh != null && (read.calendars.isNotEmpty() || hasTodoCandidates || partial != null || retry != null) ->
            scheduleHead(refresh, failed.takeIf { retry == refresh })
        next != null -> scheduleHead(next.second, next.first)
        else -> cancelHead()
    }
}

internal fun readTodoPlan(
    todos: TodoRepository,
    todoEditor: VTodoEditor,
    calendars: CalendarRepository,
    isFired: (String) -> Boolean,
    now: Instant,
    zone: ZoneId,
): List<PlannedTodoAlarm> {
    val calMap = calendars.list().associateBy { it.id }
    val candidates = todos.listVisibleDueTodos().flatMap { todo ->
        extractTodoAlarmCandidates(todo, todoEditor, zone)
    }
    return ReminderPlanner.planTodos(
        now = now,
        candidates = candidates,
        isCalendarVisible = { calId -> calMap[calId]?.let { it.isVisible && it.todosEnabled && !it.remoteMissing } == true },
        wasFired = isFired,
        emitSnoozes = true,
    )
}

/** 关闭待办兼容时仅选取该集合的待办延后；日程延后与其它集合保持不变。 */
internal fun filterTodoSnoozes(calendarId: String, rows: List<Snooze>) =
    rows.filter { it.calendarId == calendarId && AlarmIdCodec.decodeIdentity(it.alarmKey) is AlarmIdentity.TodoAlarm }

internal fun readReminderCandidates(series: SeriesRepository, now: Instant, zone: ZoneId): ReminderRead =
    series.queryReminderCandidates(
        now.minus(ReminderPlanner.LATE_GRACE),
        now.plus(Duration.ofDays(ReminderPlanner.WINDOW_DAYS)),
        zone,
        OCCURRENCE_READ_BUDGET,
    )
