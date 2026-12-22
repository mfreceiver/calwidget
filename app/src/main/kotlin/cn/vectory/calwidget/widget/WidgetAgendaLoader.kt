package cn.vectory.calwidget.widget

import android.content.Context
import android.content.Intent
import android.util.Log
import cn.vectory.calwidget.MainActivity
import cn.vectory.calwidget.core.domain.WidgetAgendaProjector
import cn.vectory.calwidget.core.series.Completeness
import cn.vectory.calwidget.core.series.DateRange
import cn.vectory.calwidget.core.series.QueryWindow
import cn.vectory.calwidget.data.OCCURRENCE_READ_BUDGET
import cn.vectory.calwidget.di.AppGraph
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.Collections

internal data class WidgetAgendaSnapshot(
    val rows: List<AgendaRow>,
    val completeness: Completeness,
)

/**
 * 挂件数据加载：可见日历、窗口 [今天 0 点, 今天+7 天 0 点)，窗口内未结束的日程**全部**投影为行（不截断），
 * 由 `AgendaListService` 逐行供数、挂件内滚动展示。全部在 IO 线程完成。投影失败只记日志：已配置账户时 [load] 返回 null
 * 让调用方保留上一次的外框与行缓存；[loadAgenda] 供列表服务冷启动时取回数据。
 */
internal object WidgetAgendaLoader {
    const val EMPTY_TEXT = WidgetAgendaProjector.EMPTY_TEXT
    const val NO_ACCOUNT_TEXT = WidgetAgendaProjector.NO_ACCOUNT_TEXT
    private const val TAG = "CalWidget"

    class Loaded(
        val agenda: WidgetAgendaSnapshot,
        val now: Instant,
        val zone: ZoneId,
        val hasConflicts: Boolean,
        val noAccount: Boolean,
        val openMainIntent: Intent,
        /** 「+」与无日程空态共用的快捷创建入口：不带日期，由 Activity 在点击时取「今天」。 */
        val quickCreateIntent: Intent,
    )

    /**
     * 框架渲染用的完整快照：日程 + 冲突 / 无账户标志 + 点击 Intent。`today` 与投影用同一个 `Instant` 推导，跨午夜不错位。
     * 账户状态先于投影判定：已确认「无账户」时不投影（空日程），这样即使投影随后抛错，无账户布局也一定会下发；
     * 已配置账户而投影失败则返回 null（已记日志），调用方保留上一次的外框与行缓存。
     */
    suspend fun load(context: Context, round: WidgetTodoLoader.Round = WidgetTodoLoader.Round()): Loaded? = withContext(Dispatchers.IO) {
        val zone = round.zone
        val now = round.now
        val ctx = context.applicationContext
        // 只有凭据读取成功且确认无凭据才算「无账户」；Keystore / 加密偏好读取失败时返回 null，保留上一次的外框，
        // 不能把一次瞬时读错当成账户已清除
        val noAccount = runCatching { !AppGraph.credentialStore.isAvailable }.getOrNull() ?: return@withContext null
        Loaded(
            agenda = if (noAccount) WidgetAgendaSnapshot(emptyList(), Completeness.Complete) else agendaAt(now, zone, round) ?: return@withContext null,
            now = now,
            zone = zone,
            hasConflicts = runCatching { AppGraph.events.listRecoveryItems().isNotEmpty() }.getOrDefault(false),
            noAccount = noAccount,
            openMainIntent = Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            quickCreateIntent = quickCreateIntent(ctx, null, null),
        )
    }

    suspend fun loadAgenda(): WidgetAgendaSnapshot? = withContext(Dispatchers.IO) {
        agendaAt(Instant.now(), ZoneId.systemDefault())
    }

    private fun agendaAt(now: Instant, zone: ZoneId, round: WidgetTodoLoader.Round = WidgetTodoLoader.Round(now, zone)): WidgetAgendaSnapshot? =
        runCatching { build(now, zone, round) }
            .onFailure { Log.w(TAG, "挂件日程投影失败", it) }
            .getOrNull()

    /**
     * 列表服务的行缓存：`WidgetUpdater` 每次渲染前发布最近一份投影，列表与框架共用同一份数据，避免重复投影。
     * 这只是「共享最新行」——宿主应用外框与列表取数是两个异步动作，工厂可能读到比该次外框更新的行；
     * 单次工厂发布内 `getCount / getItemId / getViewAt` 读同一份不可变快照。空态文案由 `setEmptyView` 随适配器行数切换，
     * 空态与「+」的点击在点击时解析「今天」，所以外框不依赖这份快照的新旧。
     */
    internal object RowCache {
        @Volatile private var rows: WidgetAgendaSnapshot? = null
        fun peek(): WidgetAgendaSnapshot? = rows
        fun publish(value: WidgetAgendaSnapshot) { rows = value }
        fun removeCalendar(calendarId: String) {
            rows = rows?.let { previous ->
                previous.copy(rows = Collections.unmodifiableList(previous.rows.filter { it.id.seriesKey.calendarId != calendarId }))
            }
        }
    }

    /** [date] 为空时由快捷创建在打开时取「今天」（挂件的「+」与空态都用它，不在 PendingIntent 里烘焙日期）。 */
    fun quickCreateIntent(context: Context, date: LocalDate?, time: java.time.LocalTime?): Intent =
        Intent(context, WidgetQuickCreateActivity::class.java)
            .apply {
                date?.let { putExtra(WidgetQuickCreateActivity.EXTRA_DATE, it.toString()) }
                time?.let { putExtra(WidgetQuickCreateActivity.EXTRA_TIME, it.toString()) }
            }
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS)

    private fun build(now: Instant, zone: ZoneId, round: WidgetTodoLoader.Round): WidgetAgendaSnapshot {
        val today = now.atZone(zone).toLocalDate()
        val read = round.events(AppGraph.series)
        val agenda = WidgetAgendaProjector.projectAll(now, zone, read)
        return WidgetAgendaSnapshot(
            Collections.unmodifiableList(agenda.rows.map { AgendaRow.from(it, now, today, zone) }),
            agenda.completeness,
        )
    }
}
