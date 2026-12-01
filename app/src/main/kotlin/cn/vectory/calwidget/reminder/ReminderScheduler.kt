package cn.vectory.calwidget.reminder

import android.annotation.SuppressLint
import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import android.util.Log
import cn.vectory.calwidget.core.domain.PlannedAlarm
import cn.vectory.calwidget.core.domain.ReminderPlanner
import cn.vectory.calwidget.core.series.Completeness
import cn.vectory.calwidget.core.storage.ReminderRead
import cn.vectory.calwidget.core.storage.SeriesRepository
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

/** REQ_NEXT 是旧包与新版共用的单链链头。稍后提醒使用完整预约元组各自预约。 */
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
        val now = Instant.now()
        val zone = ZoneId.systemDefault()
        val delivery = delivery(ctx)
        for (row in safely { AppGraph.snoozes.list() }.orEmpty()) {
            safely {
                if (delivery.recheckSnooze(row, now, zone, deliver = false) == DeliveryResult.RETRY) {
                    AndroidReminderOutput(ctx).schedule(row, now.plusSeconds(OCCURRENCE_RETRY_SECONDS))
                }
            }
        }
        safely { scheduleChain(ctx, now, zone) }
    }

    internal suspend fun receive(context: Context, request: ReminderRequest?) = lock.withLock {
        val now = Instant.now()
        val zone = ZoneId.systemDefault()
        val outcome = safely { request?.let { delivery(context).handle(it, now, zone) } } ?: if (request == null) DeliveryResult.DONE else DeliveryResult.RETRY
        val retryAt = now.plusSeconds(OCCURRENCE_RETRY_SECONDS)
        var retryChain = outcome == DeliveryResult.RETRY
        val firedAppointment = (request as? ReminderRequest.Current)
            ?.takeIf { it.action == ReminderAction.FIRE }?.alarm
        if (retryChain && request is ReminderRequest.Current && request.action != ReminderAction.FIRE) {
            retryChain = false
            when (request.action) {
                ReminderAction.SNOOZE -> scheduleExactOrBestEffort(context, retryAt.toEpochMilli(), snoozeButton(context, request.alarm))
                ReminderAction.SNOOZE_FIRE -> AppGraph.snoozes.get(request.alarm.alarmKey)?.takeIf {
                    it.dueAtMs == request.snoozeDueMs && it.expectedAtS == request.alarm.expectedAt.epochSecond
                }?.let { AndroidReminderOutput(context).schedule(it, retryAt) }
                ReminderAction.FIRE -> Unit
            }
        }
        safely {
            scheduleChain(context, now, zone, retryChain, firedAppointment)
        }
    }

    suspend fun hideCalendar(context: Context, calendarId: String) = lock.withLock {
        val output = AndroidReminderOutput(context.applicationContext)
        AppGraph.snoozes.removeCalendar(calendarId).forEach(output::cancel)
        output.cancelCalendarNotices(calendarId)
    }

    private fun delivery(context: Context) = ReminderDelivery(
        AppGraph.series, AppGraph.snoozes, AppGraph.fired::markFired, AndroidReminderOutput(context),
    )

    private fun scheduleChain(
        context: Context,
        now: Instant,
        zone: ZoneId,
        retryDelivery: Boolean = false,
        firedAppointment: AlarmAppointment? = null,
    ) {
        val read = safely { readReminderCandidates(AppGraph.series, now, zone) }
        if (read == null) {
            scheduleHead(context, now.plusSeconds(OCCURRENCE_RETRY_SECONDS), firedAppointment.takeIf { retryDelivery })
            return
        }
        val plan = ReminderPlanner.plan(now, zone, read)
        val attempted = HashSet<AlarmAppointment>()
        var failed = firedAppointment?.takeIf { retryDelivery }
        // 同一到期时刻的触发器可在一次唤醒中各自重验、记账和投递。
        if (firedAppointment != null && firedAppointment.expectedAt <= now) {
            attempted += firedAppointment
            val stopAt = SystemClock.elapsedRealtime() + CONCURRENT_ALARM_BUDGET_MS
            val delivery = delivery(context)
            for (alarm in plan) {
                if (alarm.triggerAt > firedAppointment.expectedAt || SystemClock.elapsedRealtime() >= stopAt) break
                if (alarm.triggerAt != firedAppointment.expectedAt) continue
                val appointment = AlarmAppointment(alarm.id, alarm.triggerAt)
                if (!attempted.add(appointment)) continue
                val outcome = safely { delivery.handle(ReminderRequest.Current(ReminderAction.FIRE, appointment), now, zone) }
                if (outcome != DeliveryResult.DONE && failed == null) failed = appointment
            }
        }
        val next = plan.firstOrNull { AlarmAppointment(it.id, it.triggerAt) !in attempted }
        rescheduleChainHead(
            now, read, next, retryDelivery, failed,
            scheduleHead = { at, appointment -> scheduleHead(context, at, appointment) },
            cancelHead = { cancelHead(context) },
        )
    }

    private fun scheduleHead(context: Context, at: Instant, appointment: AlarmAppointment?) {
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

internal fun rescheduleChainHead(
    now: Instant,
    read: ReminderRead,
    next: PlannedAlarm?,
    retryDelivery: Boolean,
    failed: AlarmAppointment?,
    scheduleHead: (Instant, AlarmAppointment?) -> Unit,
    cancelHead: () -> Unit,
) {
    val partial = read.candidates.completeness as? Completeness.Partial
    val deliveryRetry = retryDelivery || failed != null
    val retry = now.plusSeconds(OCCURRENCE_RETRY_SECONDS).takeIf { deliveryRetry || partial?.retryable == true }
    val refresh = when {
        // 投递失败且队列里还有已到期提醒时，也按统一退避重试，避免两者在 now+1ms 乒乓。
        retry != null && (next == null || next.triggerAt >= retry || (deliveryRetry && next.triggerAt <= now)) -> retry
        next == null -> now.plus(Duration.ofDays(1))
        else -> null
    }
    when {
        refresh != null && (read.calendars.isNotEmpty() || partial != null || retry != null) ->
            scheduleHead(refresh, failed.takeIf { retry == refresh })
        next != null -> scheduleHead(next.triggerAt, AlarmAppointment(next.id, next.triggerAt))
        else -> cancelHead()
    }
}

internal fun readReminderCandidates(series: SeriesRepository, now: Instant, zone: ZoneId): ReminderRead =
    series.queryReminderCandidates(
        now.minus(ReminderPlanner.LATE_GRACE),
        now.plus(Duration.ofDays(ReminderPlanner.WINDOW_DAYS)),
        zone,
        OCCURRENCE_READ_BUDGET,
    )
