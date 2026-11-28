package cn.vectory.calwidget.widget

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.glance.appwidget.GlanceAppWidgetReceiver
import androidx.glance.appwidget.updateAll
import cn.vectory.calwidget.di.AppGraph
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/** 2×2 挂件接收器。 */
@AndroidEntryPoint
class Widget2x2Receiver : GlanceAppWidgetReceiver() {
    override val glanceAppWidget = AgendaWidget.SMALL
}

/** 2×3 挂件接收器。 */
@AndroidEntryPoint
class Widget2x3Receiver : GlanceAppWidgetReceiver() {
    override val glanceAppWidget = AgendaWidget.LARGE
}

/** 4×2 宽卡挂件接收器。 */
@AndroidEntryPoint
class Widget4x2Receiver : GlanceAppWidgetReceiver() {
    override val glanceAppWidget = AgendaWidget.WIDE
}

/** 立即重绘全部挂件实例（打开应用、本地增删改、日历可见性/颜色变化、同步结束）。 */
object WidgetUpdater {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    fun update(context: Context) {
        val ctx = context.applicationContext
        scope.launch {
            runCatching { AgendaWidget.SMALL.updateAll(ctx) }
            runCatching { AgendaWidget.LARGE.updateAll(ctx) }
            runCatching { AgendaWidget.WIDE.updateAll(ctx) }
        }
    }
}

/**
 * 定时重绘：在下一条「定时日程结束」与下一个 0 点中最早者触发一次重绘（进行中强调 / 隐藏已结束 / 日期标签）。
 * 仅注册最近一次；每次重绘后重新计算。
 */
object WidgetRerenderScheduler {
    private const val REQ = 7101
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /** 从数据计算下一次时刻并注册（后台线程）。 */
    fun scheduleFromEvents(context: Context) {
        val ctx = context.applicationContext
        scope.launch {
            val next = runCatching { nextRerenderAt(ctx) }.getOrNull() ?: return@launch
            scheduleNext(ctx, next)
        }
    }

    fun scheduleNext(context: Context, at: Instant) {
        val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val pi = pendingIntent(context)
        runCatching { am.cancel(pi) }
        val triggerAt = System.currentTimeMillis() + (at.toEpochMilli() - Instant.now().toEpochMilli()).coerceAtLeast(1000L)
        runCatching {
            am.setAndAllowWhileIdle(AlarmManager.RTC, triggerAt, pi)
        }
    }

    fun cancel(context: Context) {
        val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        runCatching { am.cancel(pendingIntent(context)) }
    }

    private fun pendingIntent(context: Context): PendingIntent = PendingIntent.getBroadcast(
        context, REQ, Intent(context, WidgetRerenderReceiver::class.java).setAction(WidgetRerenderReceiver.ACTION),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )

    /** 下一次重绘时刻 = min(窗口内 > now 的最早定时结束时刻, 下一个 0 点)。 */
    fun nextRerenderAt(context: Context): Instant? {
        val zone = ZoneId.systemDefault()
        val now = Instant.now()
        val today = LocalDate.now(zone)
        val windowEnd = today.plusDays(WidgetAgendaLoader.WINDOW_DAYS).atStartOfDay(zone).toInstant()
        val nextEnd = WidgetAgendaLoader.occurrencesInRange(context, now, windowEnd, zone)
            .filter { !it.occurrence.allDay && it.occurrence.end.isAfter(now) }
            .minOfOrNull { it.occurrence.end }
        val nextMidnight = today.plusDays(1).atStartOfDay(zone).toInstant()
        return listOfNotNull(nextEnd, nextMidnight).min()
    }
}

/** 定时重绘触发：更新挂件并重新计算下一次。 */
class WidgetRerenderReceiver : BroadcastReceiver() {
    companion object { const val ACTION = "cn.vectory.calwidget.action.WIDGET_RERENDER" }

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION) return
        WidgetUpdater.update(context)
        WidgetRerenderScheduler.scheduleFromEvents(context)
    }
}
