package cn.vectory.calwidget.widget

import android.app.AlarmManager
import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.util.Log
import cn.vectory.calwidget.R
import cn.vectory.calwidget.core.series.Completeness
import cn.vectory.calwidget.data.OCCURRENCE_RETRY_SECONDS
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.time.Instant
import java.time.ZoneId

/** 2×2 挂件。 */
class Widget2x2Receiver : AgendaWidgetProvider()

/** 4×2 宽卡挂件。 */
class Widget4x2Receiver : AgendaWidgetProvider()

/** 两个规格共用的 AppWidgetProvider：`onUpdate` 在 `goAsync()` 的生命周期内异步完成渲染（投影要读 SQLite，不能占主线程）。 */
abstract class AgendaWidgetProvider : AppWidgetProvider() {
    override fun onUpdate(context: Context, appWidgetManager: AppWidgetManager, appWidgetIds: IntArray) {
        val pending = goAsync()
        WidgetUpdater.scope.launch {
            try {
                WidgetUpdater.refreshAll(context)
            } catch (e: Exception) {
                Log.w(TAG, "挂件渲染失败", e)
            } finally {
                pending.finish()
            }
        }
    }

    private companion object { const val TAG = "CalWidget" }
}

/**
 * 挂件刷新管线。所有刷新都经 [publishAndRender]：**持锁串行**地「读快照 → 发布行缓存 → 下发外框 → 通知列表重新取数」，
 * 应用侧按此顺序调用；宿主应用外框与列表取数是两个异步动作，工厂读到的是最新行缓存（单次发布内行与 id 一致）。
 * 任何一步失败都只记日志，不向外抛：这里是 `launch` 的根，未捕获异常会让进程退出。
 */
object WidgetUpdater {
    /** 协程作用域：`AgendaWidgetProvider.onUpdate` 与各广播路径在 `goAsync()` 内借用它完成刷新。 */
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val mutex = Mutex()
    private const val TAG = "CalWidget"

    /** 规格 → Receiver 的对应关系：按 Receiver 各自枚举实例，用对应规格渲染。 */
    private val specs = listOf(
        Widget2x2Receiver::class.java to AgendaVariant.SMALL,
        Widget4x2Receiver::class.java to AgendaVariant.WIDE,
    )

    /** 异步入口（应用内：打开应用 / 增删改 / 日历显隐 / 同步结束）。两种规格互不影响，失败只记日志。 */
    fun update(context: Context) = scope.launch {
        try {
            refreshAll(context)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "挂件刷新失败", e)
        }
    }

    /**
     * 可等待入口：广播路径（定时重绘、开机 / 时间变化 / 应用更新）在 `goAsync()` 的生命周期内等它完成，
     * 否则进程可能在提交前被回收，外框停在旧状态。逐规格隔离失败。
     */
    suspend fun refreshAll(context: Context, allowRetry: Boolean = true) {
        val targets = specs.flatMap { (receiver, variant) -> ids(context, receiver).map { it to variant } }
        publishAndRender(context.applicationContext, targets, allowRetry)
    }

    suspend fun invalidateCalendar(context: Context, calendarId: String) {
        mutex.withLock {
            WidgetAgendaLoader.RowCache.removeCalendar(calendarId)
            val manager = AppWidgetManager.getInstance(context) ?: return@withLock
            for ((receiver, _) in specs) {
                val affected = ids(context, receiver)
                if (affected.isNotEmpty()) manager.notifyAppWidgetViewDataChanged(affected, R.id.agenda_list)
            }
        }
    }

    private suspend fun publishAndRender(ctx: Context, targets: List<Pair<Int, AgendaVariant>>, allowRetry: Boolean) {
        if (targets.isEmpty()) return
        mutex.withLock {
            val loaded = WidgetAgendaLoader.load(ctx)?.takeIf { it.zone == ZoneId.systemDefault() }
            runCatching { WidgetRerenderScheduler.schedule(ctx, loaded, allowRetry) }
                .onFailure { Log.w(TAG, "挂件重绘续约失败", it) }
            if (loaded == null) return@withLock
            WidgetAgendaLoader.RowCache.publish(loaded.agenda)
            val manager = AppWidgetManager.getInstance(ctx) ?: return@withLock
            for ((id, variant) in targets) {
                runCatching {
                    manager.updateAppWidget(id, AgendaWidgetRenderer.build(ctx, id, variant, loaded))
                    manager.notifyAppWidgetViewDataChanged(id, R.id.agenda_list)
                }.onFailure { Log.w(TAG, "挂件实例 $id 渲染失败（$variant）", it) }
            }
        }
    }

    private fun ids(context: Context, receiver: Class<out AppWidgetProvider>): IntArray =
        AppWidgetManager.getInstance(context)?.getAppWidgetIds(ComponentName(context, receiver)) ?: IntArray(0)
}

/**
 * 定时重绘：在下一条「定时日程结束」与下一个 0 点中最早者触发一次重绘（进行中强调 / 隐藏已结束 / 日期标签）。
 * 仅注册最近一次；每次重绘后重新计算。
 */
internal object WidgetRerenderScheduler {
    private const val REQ = 7101

    fun schedule(context: Context, loaded: WidgetAgendaLoader.Loaded?, allowRetry: Boolean) {
        val zone = loaded?.zone ?: ZoneId.systemDefault()
        val now = loaded?.now ?: Instant.now()
        val midnight = now.atZone(zone).toLocalDate().plusDays(1).atStartOfDay(zone).toInstant()
        val agenda = loaded?.agenda
        val nextEnd = agenda?.rows?.mapNotNull { it.timedEnd }?.filter { it > now }?.minOrNull()
        val regular = listOfNotNull(nextEnd, midnight).min()
        val retry = now.plusSeconds(OCCURRENCE_RETRY_SECONDS).takeIf {
            allowRetry && (agenda?.completeness as? Completeness.Partial)?.retryable == true && it < regular
        }
        scheduleNext(context, retry ?: regular, retry != null)
    }

    private fun scheduleNext(context: Context, at: Instant, retry: Boolean) {
        val am = context.getSystemService(AlarmManager::class.java) ?: return
        val pi = PendingIntent.getBroadcast(
            context, REQ,
            Intent(context, WidgetRerenderReceiver::class.java).setAction(WidgetRerenderReceiver.ACTION)
                .putExtra(WidgetRerenderReceiver.EXTRA_RETRY, retry),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val triggerAt = at.toEpochMilli().coerceAtLeast(System.currentTimeMillis() + 1_000L)
        runCatching { am.setAndAllowWhileIdle(AlarmManager.RTC, triggerAt, pi) }
            .onFailure { Log.w("CalWidget", "预约挂件重绘闹钟失败", it) }
    }

}

/** 到期和重试都刷新两个规格并续约。 */
class WidgetRerenderReceiver : BroadcastReceiver() {
    companion object {
        const val ACTION = "cn.vectory.calwidget.action.WIDGET_RERENDER"
        internal const val EXTRA_RETRY = "partialRetry"
    }

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION) return
        val pending = goAsync()
        WidgetUpdater.scope.launch {
            try {
                runCatching { WidgetUpdater.refreshAll(context, allowRetry = !intent.getBooleanExtra(EXTRA_RETRY, false)) }
                    .onFailure { Log.w("CalWidget", "挂件定时重绘失败", it) }
            } finally {
                pending.finish()
            }
        }
    }
}
