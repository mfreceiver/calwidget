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

/** 2×2 专用待办挂件。 */
class TodoWidget2x2Receiver : AgendaWidgetProvider()

/** 4×2 专用待办挂件。 */
class TodoWidget4x2Receiver : AgendaWidgetProvider()

/** 4×2 融合挂件（日程与待办）。 */
class FusionWidget4x2Receiver : AgendaWidgetProvider()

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

    /** 规格 → Receiver 的对应关系：覆盖全部 5 个原生挂件（2 个日程 + 2 个待办 + 1 个融合）。 */
    private val specs = listOf(
        Widget2x2Receiver::class.java to AgendaVariant.SMALL,
        Widget4x2Receiver::class.java to AgendaVariant.WIDE,
    )
    private val todoSpecs = listOf(
        TodoWidget2x2Receiver::class.java to AgendaVariant.SMALL,
        TodoWidget4x2Receiver::class.java to AgendaVariant.WIDE,
    )
    private val fusionReceivers = listOf(FusionWidget4x2Receiver::class.java)

    /** 异步入口（应用内：打开应用 / 增删改 / 日历显隐 / 同步结束）。各规格互不影响，失败只记日志。 */
    private val requested = java.util.concurrent.atomic.AtomicLong()
    private val asyncMutex = Mutex()
    private var rendered = 0L

    fun update(context: Context): kotlinx.coroutines.Job {
        val ticket = requested.incrementAndGet()
        return scope.launch {
            asyncMutex.withLock {
                if (ticket <= rendered) return@withLock
                val through = requested.get()
                updateOnce(context.applicationContext)
                rendered = through
            }
        }
    }

    private suspend fun updateOnce(context: Context) {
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
     * 否则进程可能在提交前被回收，外框停在旧状态。逐规格、逐实例故障隔离。
     */
    suspend fun refreshAll(context: Context, allowRetry: Boolean = true) {
        val ctx = context.applicationContext
        val agendaTargets = specs.flatMap { (receiver, variant) -> ids(ctx, receiver).map { it to variant } }
        val todoTargets = todoSpecs.flatMap { (receiver, variant) -> ids(ctx, receiver).map { it to variant } }
        val fusionTargets = fusionReceivers.flatMap { receiver -> ids(ctx, receiver).toList() }
        publishAndRender(ctx, agendaTargets, todoTargets, fusionTargets, allowRetry)
    }

    suspend fun invalidateCalendar(context: Context, calendarId: String) {
        mutex.withLock {
            WidgetAgendaLoader.RowCache.removeCalendar(calendarId)
            WidgetTodoLoader.TodoRowCache.removeCalendar(calendarId)
            WidgetTodoLoader.FusionRowCache.clear()
            val manager = AppWidgetManager.getInstance(context) ?: return@withLock
            for ((receiver, _) in specs) {
                val affected = ids(context, receiver)
                if (affected.isNotEmpty()) manager.notifyAppWidgetViewDataChanged(affected, R.id.agenda_list)
            }
            for ((receiver, _) in todoSpecs) {
                val affected = ids(context, receiver)
                if (affected.isNotEmpty()) manager.notifyAppWidgetViewDataChanged(affected, R.id.todo_list)
            }
            for (receiver in fusionReceivers) {
                val affected = ids(context, receiver)
                if (affected.isNotEmpty()) manager.notifyAppWidgetViewDataChanged(affected, R.id.fusion_list)
            }
        }
    }

    private suspend fun publishAndRender(
        ctx: Context,
        agendaTargets: List<Pair<Int, AgendaVariant>>,
        todoTargets: List<Pair<Int, AgendaVariant>>,
        fusionTargets: List<Int>,
        allowRetry: Boolean,
    ) {
        if (agendaTargets.isEmpty() && todoTargets.isEmpty() && fusionTargets.isEmpty()) return
        mutex.withLock {
            val round = WidgetTodoLoader.Round()
            val currentZone = round.zone
            val agendaLoaded = if (agendaTargets.isNotEmpty()) {
                WidgetAgendaLoader.load(ctx, round)?.takeIf { it.zone == currentZone }
            } else {
                null
            }
            val todoLoaded = if (todoTargets.isNotEmpty()) {
                WidgetTodoLoader.loadTodo(ctx, round)?.takeIf { it.zone == currentZone }
            } else {
                null
            }
            val fusionLoaded = if (fusionTargets.isNotEmpty()) {
                WidgetTodoLoader.loadFusion(ctx, round)?.takeIf { it.zone == currentZone }
            } else {
                null
            }

            // 即使桌面只摆放了待办挂件（0 个日程挂件），依然基于完整未截断数据集计算并预约下一次重绘
            val now = agendaLoaded?.now ?: todoLoaded?.now ?: fusionLoaded?.now ?: Instant.now()
            val nextEventEnd = listOfNotNull(
                agendaLoaded?.agenda?.rows?.mapNotNull { it.timedEnd }?.filter { it > now }?.minOrNull(),
                fusionLoaded?.projection?.nextTimedEventEnd,
            ).minOrNull()
            val nextTodoOverdue = listOfNotNull(
                todoLoaded?.projection?.nextOverdueInstant,
                fusionLoaded?.projection?.nextTodoOverdueInstant,
            ).minOrNull()
            val hasRetryablePartial =
                (agendaLoaded?.agenda?.completeness as? Completeness.Partial)?.retryable == true ||
                    (fusionLoaded?.agendaCompleteness as? Completeness.Partial)?.retryable == true

            runCatching {
                WidgetRerenderScheduler.scheduleSuite(
                    context = ctx,
                    now = now,
                    zone = currentZone,
                    nextEventEnd = nextEventEnd,
                    nextTodoOverdue = nextTodoOverdue,
                    allowRetry = allowRetry,
                    hasRetryablePartial = hasRetryablePartial,
                )
            }.onFailure { Log.w(TAG, "挂件重绘续约失败", it) }

            val manager = AppWidgetManager.getInstance(ctx) ?: return@withLock

            if (agendaLoaded != null && agendaTargets.isNotEmpty()) {
                WidgetAgendaLoader.RowCache.publish(agendaLoaded.agenda)
                for ((id, variant) in agendaTargets) {
                    runCatching {
                        manager.updateAppWidget(id, AgendaWidgetRenderer.build(ctx, id, variant, agendaLoaded))
                        manager.notifyAppWidgetViewDataChanged(id, R.id.agenda_list)
                    }.onFailure { Log.w(TAG, "挂件实例 $id 渲染失败（$variant）", it) }
                }
            }

            if (todoLoaded != null && todoTargets.isNotEmpty()) {
                WidgetTodoLoader.TodoRowCache.publish(todoLoaded.projection)
                for ((id, variant) in todoTargets) {
                    try {
                        manager.updateAppWidget(id, TodoWidgetRenderer.build(ctx, id, variant, todoLoaded))
                        manager.notifyAppWidgetViewDataChanged(id, R.id.todo_list)
                    } catch (e: Exception) {
                        Log.w(TAG, "待办挂件实例 $id 渲染失败（$variant）", e)
                    }
                }
            }

            if (fusionLoaded != null && fusionTargets.isNotEmpty()) {
                WidgetTodoLoader.FusionRowCache.publish(fusionLoaded.projection)
                for (id in fusionTargets) {
                    try {
                        manager.updateAppWidget(id, FusionWidgetRenderer.build(ctx, id, fusionLoaded))
                        manager.notifyAppWidgetViewDataChanged(id, R.id.fusion_list)
                    } catch (e: Exception) {
                        Log.w(TAG, "融合挂件实例 $id 渲染失败", e)
                    }
                }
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
        val agenda = loaded?.agenda
        val nextEnd = agenda?.rows?.mapNotNull { it.timedEnd }?.filter { it > now }?.minOrNull()
        val hasRetryable = (agenda?.completeness as? Completeness.Partial)?.retryable == true
        scheduleSuite(
            context = context,
            now = now,
            zone = zone,
            nextEventEnd = nextEnd,
            nextTodoOverdue = null,
            allowRetry = allowRetry,
            hasRetryablePartial = hasRetryable,
        )
    }

    fun scheduleSuite(
        context: Context,
        now: Instant,
        zone: ZoneId,
        nextEventEnd: Instant?,
        nextTodoOverdue: Instant?,
        allowRetry: Boolean,
        hasRetryablePartial: Boolean,
    ) {
        val regular = computeNextRerenderInstant(now, zone, nextEventEnd, nextTodoOverdue)
        val retry = now.plusSeconds(OCCURRENCE_RETRY_SECONDS).takeIf {
            allowRetry && hasRetryablePartial && it < regular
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
