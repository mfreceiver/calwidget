package cn.vectory.calwidget.widget

import cn.vectory.calwidget.core.domain.TodoChecklist

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.util.Log
import cn.vectory.calwidget.core.domain.WidgetAgendaProjector
import cn.vectory.calwidget.core.domain.WidgetFusionEventInput
import cn.vectory.calwidget.core.domain.WidgetFusionItem
import cn.vectory.calwidget.core.domain.WidgetFusionProjection
import cn.vectory.calwidget.core.domain.WidgetFusionProjector
import cn.vectory.calwidget.core.domain.WidgetTodoInput
import cn.vectory.calwidget.core.domain.WidgetTodoProjection
import cn.vectory.calwidget.core.domain.WidgetTodoProjector
import cn.vectory.calwidget.core.model.CalendarColor
import cn.vectory.calwidget.core.series.Completeness
import cn.vectory.calwidget.core.series.DateRange
import cn.vectory.calwidget.core.series.DefaultOccurrenceIdCodec
import cn.vectory.calwidget.core.series.InstantRange
import cn.vectory.calwidget.core.series.QueryWindow
import cn.vectory.calwidget.core.storage.AccountRepository
import cn.vectory.calwidget.core.storage.CalendarRepository
import cn.vectory.calwidget.core.storage.EventRepository
import cn.vectory.calwidget.core.storage.ResourceSyncStatus
import cn.vectory.calwidget.core.storage.SeriesRepository
import cn.vectory.calwidget.core.storage.SqlDatabase
import cn.vectory.calwidget.core.storage.TodoRepository
import cn.vectory.calwidget.data.OCCURRENCE_READ_BUDGET
import cn.vectory.calwidget.data.credential.CredentialStore
import cn.vectory.calwidget.data.settings.visibleTodoCalendars
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import java.time.temporal.ChronoUnit

internal fun widgetTodoTitle(summary: String, description: String?): String =
    description?.let(TodoChecklist::progress)?.let { "${it.completed}/${it.total}  $summary" } ?: summary

/**
 * 供新挂件数据加载器与列表服务使用的 Hilt EntryPoint。
 * 不经过 `AppGraph` 服务定位器，也不修改 `WidgetAgendaLoader.kt` 的既有依赖边界。
 */
@EntryPoint
@InstallIn(SingletonComponent::class)
internal interface WidgetSuiteEntryPoint {
    fun accounts(): AccountRepository
    fun todos(): TodoRepository
    fun calendars(): CalendarRepository
    fun credentialStore(): CredentialStore
    fun events(): EventRepository
    fun series(): SeriesRepository
}

internal data class TodoSuiteLoaded(
    val projection: WidgetTodoProjection,
    val now: Instant,
    val zone: ZoneId,
    val hasConflicts: Boolean,
    val noAccount: Boolean,
    val openMainIntent: Intent,
)

internal data class FusionSuiteLoaded(
    val projection: WidgetFusionProjection,
    val agendaCompleteness: Completeness,
    val now: Instant,
    val zone: ZoneId,
    val hasConflicts: Boolean,
    val noAccount: Boolean,
    val openMainIntent: Intent,
)

/**
 * 待办与融合挂件的数据加载器：
 * - 全部 SQLite 读取与投影在 IO 线程完成；
 * - 即使桌面只摆放了待办挂件（无任何日程挂件），也会独立完成加载并产出 `nextOverdueInstant` 供定时重绘续约；
 * - 凭据读取失败时返回 `null`，避免将 Keystore 瞬时错误误判为“未配置账户”；
 * - 维护内存快照缓存供 `TodoListService` / `FusionListService` 共享最新投影，进程冷启时回退重新加载。
 */
internal object WidgetTodoLoader {
    private const val TAG = "CalWidget"
    private val TIME_FMT: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm")

    internal object TodoRowCache {
        @Volatile private var snapshot: WidgetTodoProjection? = null
        fun peek(): WidgetTodoProjection? = snapshot
        fun publish(value: WidgetTodoProjection) { snapshot = value }
        fun removeCalendar(calendarId: String) {
            snapshot = snapshot?.let { prev ->
                val remaining = prev.rows.filter { it.calendarId != calendarId }
                prev.copy(rows = remaining)
            }
        }

        /** 仅保留仍可见/通道开启/当前账户/未冻结的清单行；失效行立即删除，避免失败回退复现。 */
        fun retainCalendars(visibleCalendarIds: Set<String>): Boolean {
            val prev = snapshot ?: return false
            val remaining = prev.rows.filter { it.calendarId in visibleCalendarIds }
            if (remaining.size == prev.rows.size) return false
            snapshot = prev.copy(rows = remaining)
            return true
        }
    }

    internal object FusionRowCache {
        @Volatile private var snapshot: WidgetFusionProjection? = null
        fun peek(): WidgetFusionProjection? = snapshot
        fun publish(value: WidgetFusionProjection) { snapshot = value }
        fun clear() { snapshot = null }
    }

    private fun entryPoint(context: Context): WidgetSuiteEntryPoint =
        EntryPointAccessors.fromApplication(context.applicationContext, WidgetSuiteEntryPoint::class.java)

    /** 生命周期仅为一次受互斥锁保护的刷新，不跨刷新复用账户或集合快照。 */
    class Round(val now: Instant = Instant.now(), val zone: ZoneId = ZoneId.systemDefault()) {
        private var tasks: Pair<List<WidgetTodoInput>, Boolean>? = null
        private var agenda: cn.vectory.calwidget.core.storage.AgendaRead? = null

        fun todos(load: () -> Pair<List<WidgetTodoInput>, Boolean>) = tasks ?: load().also { tasks = it }

        fun events(series: SeriesRepository): cn.vectory.calwidget.core.storage.AgendaRead {
            val today = now.atZone(zone).toLocalDate()
            val window = QueryWindow.forDates(DateRange(today, today.plusDays(WidgetAgendaProjector.WINDOW_DAYS)), zone)
            return agenda ?: series.queryDisplay(window, zone, OCCURRENCE_READ_BUDGET).also { agenda = it }
        }
    }

    suspend fun loadTodo(context: Context, round: Round = Round()): TodoSuiteLoaded? = withContext(Dispatchers.IO) {
        val ctx = context.applicationContext
        val deps = entryPoint(ctx)
        val noAccount = readNoAccount(deps.credentialStore()) ?: return@withContext null
        val now = round.now
        val zone = round.zone
        val openMain = openMainIntent(ctx)
        if (noAccount) {
            pruneVisibleTodoCaches("", emptySet())
            TodoRowCache.publish(WidgetTodoProjection(emptyList(), overdueCount = 0, nextOverdueInstant = null))
            FusionRowCache.clear()
            return@withContext TodoSuiteLoaded(
                projection = WidgetTodoProjection(emptyList(), overdueCount = 0, nextOverdueInstant = null),
                now = now,
                zone = zone,
                hasConflicts = false,
                noAccount = true,
                openMainIntent = openMain,
            )
        }
        try {
            val (todoInputs, hasTodoConflicts) = round.todos { loadVisibleTodoInputs(deps) }
            val projection = WidgetTodoProjector.project(todoInputs, now, zone)
            TodoRowCache.publish(projection)
            val hasEventConflicts = readHasEventConflicts(deps.events())
            TodoSuiteLoaded(
                projection = projection,
                now = now,
                zone = zone,
                hasConflicts = hasTodoConflicts || hasEventConflicts,
                noAccount = false,
                openMainIntent = openMain,
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "待办挂件投影失败", e)
            null
        }
    }

    suspend fun loadTodoProjection(context: Context): WidgetTodoProjection? = withContext(Dispatchers.IO) {
        val deps = entryPoint(context.applicationContext)
        val noAccount = readNoAccount(deps.credentialStore()) ?: return@withContext null
        try {
            if (noAccount) {
                pruneVisibleTodoCaches("", emptySet())
                val empty = WidgetTodoProjection(emptyList(), overdueCount = 0, nextOverdueInstant = null)
                TodoRowCache.publish(empty)
                FusionRowCache.clear()
                return@withContext empty
            }
            val (todoInputs, _) = loadVisibleTodoInputs(deps)
            val projection = WidgetTodoProjector.project(todoInputs, Instant.now(), ZoneId.systemDefault())
            TodoRowCache.publish(projection)
            projection
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "待办挂件列表冷加载失败", e)
            null
        }
    }

    suspend fun loadFusion(context: Context, round: Round = Round()): FusionSuiteLoaded? = withContext(Dispatchers.IO) {
        val ctx = context.applicationContext
        val deps = entryPoint(ctx)
        val noAccount = readNoAccount(deps.credentialStore()) ?: return@withContext null
        val now = round.now
        val zone = round.zone
        val openMain = openMainIntent(ctx)
        if (noAccount) {
            pruneVisibleTodoCaches("", emptySet())
            TodoRowCache.publish(WidgetTodoProjection(emptyList(), overdueCount = 0, nextOverdueInstant = null))
            FusionRowCache.clear()
            return@withContext FusionSuiteLoaded(
                projection = WidgetFusionProjection(emptyList(), overdueCount = 0, nextTimedEventEnd = null, nextTodoOverdueInstant = null),
                agendaCompleteness = Completeness.Complete,
                now = now,
                zone = zone,
                hasConflicts = false,
                noAccount = true,
                openMainIntent = openMain,
            )
        }
        try {
            val (todoInputs, hasTodoConflicts) = round.todos { loadVisibleTodoInputs(deps) }
            val (eventInputs, completeness, earliestRawTimedEnd) = loadVisibleEventInputs(deps.series(), now, zone, round)
            val rawProjection = WidgetFusionProjector.project(eventInputs, todoInputs, now, zone)
            val nextEventEnd = listOfNotNull(rawProjection.nextTimedEventEnd, earliestRawTimedEnd).minOrNull()
            val projection = rawProjection.copy(nextTimedEventEnd = nextEventEnd)
            FusionRowCache.publish(projection)
            val hasEventConflicts = readHasEventConflicts(deps.events())
            FusionSuiteLoaded(
                projection = projection,
                agendaCompleteness = completeness,
                now = now,
                zone = zone,
                hasConflicts = hasTodoConflicts || hasEventConflicts,
                noAccount = false,
                openMainIntent = openMain,
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "融合挂件投影失败", e)
            null
        }
    }

    suspend fun loadFusionProjection(context: Context): WidgetFusionProjection? = withContext(Dispatchers.IO) {
        val deps = entryPoint(context.applicationContext)
        val noAccount = readNoAccount(deps.credentialStore()) ?: return@withContext null
        try {
            val now = Instant.now()
            val zone = ZoneId.systemDefault()
            if (noAccount) {
                pruneVisibleTodoCaches("", emptySet())
                TodoRowCache.publish(WidgetTodoProjection(emptyList(), overdueCount = 0, nextOverdueInstant = null))
                FusionRowCache.clear()
                val empty = WidgetFusionProjection(
                    items = emptyList(),
                    overdueCount = 0,
                    nextTimedEventEnd = null,
                    nextTodoOverdueInstant = null,
                )
                return@withContext empty
            }
            val (todoInputs, _) = loadVisibleTodoInputs(deps)
            val (eventInputs, _, earliestRawTimedEnd) = loadVisibleEventInputs(deps.series(), now, zone)
            val rawProjection = WidgetFusionProjector.project(eventInputs, todoInputs, now, zone)
            val projection = rawProjection.copy(nextTimedEventEnd = listOfNotNull(rawProjection.nextTimedEventEnd, earliestRawTimedEnd).minOrNull())
            FusionRowCache.publish(projection)
            projection
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "融合挂件列表冷加载失败", e)
            null
        }
    }

    private fun readNoAccount(store: CredentialStore): Boolean? = try {
        !store.isAvailable
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.w(TAG, "读取账户凭据状态失败", e)
        null
    }

    private fun readHasEventConflicts(events: EventRepository): Boolean = try {
        events.listRecoveryItems().isNotEmpty()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.w(TAG, "读取日程冲突状态失败", e)
        false
    }

    private fun openMainIntent(ctx: Context): Intent =
        Intent()
            .setComponent(ComponentName(ctx, "cn.vectory.calwidget.MainActivity"))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)

    private fun loadVisibleTodoInputs(deps: WidgetSuiteEntryPoint): Pair<List<WidgetTodoInput>, Boolean> {
        val account = deps.accounts().get()
        if (account == null) {
            pruneVisibleTodoCaches("", emptySet())
            return emptyList<WidgetTodoInput>() to false
        }
        val todoRepo = deps.todos()
        val allCalendars = deps.calendars().list()
        val visibleTodoCalendars = visibleTodoCalendars(account.id, allCalendars)
        pruneVisibleTodoCaches(account.id, visibleTodoCalendars.mapTo(HashSet()) { it.id })
        if (visibleTodoCalendars.isEmpty()) return emptyList<WidgetTodoInput>() to false
        val inputs = ArrayList<WidgetTodoInput>()
        var hasConflict = false
        for (cal in visibleTodoCalendars) {
            val colorArgb = CalendarColor.parseArgb(cal.effectiveColor)
            val records = todoRepo.listByCalendar(cal.id, includeDeleted = false)
            for (record in records) {
                if (record.syncStatus == ResourceSyncStatus.CONFLICT || record.syncStatus == ResourceSyncStatus.ERROR) {
                    hasConflict = true
                }
                val dueDate = record.dueDate?.takeIf { it.isNotBlank() }?.let { raw ->
                    try {
                        LocalDate.parse(raw)
                    } catch (e: DateTimeParseException) {
                        Log.w(TAG, "待办截止日期格式异常: ${record.id}", e)
                        null
                    }
                }
                inputs += WidgetTodoInput(
                    id = record.id,
                    calendarId = record.calendarId,
                    calendarColorArgb = colorArgb,
                    calendarName = cal.displayName,
                    uid = record.uid,
                    parentUid = record.parentUid,
                    summary = widgetTodoTitle(record.summary, record.description),
                    status = record.status,
                    priority = record.priority,
                    dueIsAllDay = record.dueIsAllDay,
                    dueDate = dueDate,
                    effectiveDueEpochMs = record.effectiveDueEpochMs,
                    isQuarantined = record.isQuarantined,
                    isDeleted = record.isDeleted,
                    isVisibleCalendar = cal.isVisible,
                    todosEnabled = cal.todosEnabled,
                    createdAtMs = record.createdAtMs,
                )
            }
        }
        return inputs to hasConflict
    }

    @Volatile
    private var lastVisibleTodoKey: Pair<String, Set<String>>? = null

    /** 清单失效（隐藏、冻结、通道关闭、remoteMissing、换号等）时立即清除缓存中的旧行与融合快照。 */
    @Synchronized
    private fun pruneVisibleTodoCaches(accountId: String, visibleCalendarIds: Set<String>) {
        val key = accountId to visibleCalendarIds
        val changed = lastVisibleTodoKey != null && lastVisibleTodoKey != key
        val firstObservation = lastVisibleTodoKey == null
        lastVisibleTodoKey = key
        val removed = TodoRowCache.retainCalendars(visibleCalendarIds)
        val fusion = FusionRowCache.peek()
        val fusionHasTodo = fusion?.items?.any { it is WidgetFusionItem.TodoItem } == true
        val emptyVisible = visibleCalendarIds.isEmpty()
        if (removed || changed || (fusionHasTodo && (emptyVisible || firstObservation))) {
            FusionRowCache.clear()
        }
    }

    private fun loadVisibleEventInputs(
        series: SeriesRepository,
        now: Instant,
        zone: ZoneId,
        round: Round = Round(now, zone),
    ): Triple<List<WidgetFusionEventInput>, Completeness, Instant?> {
        val today = now.atZone(zone).toLocalDate()
        val read = round.events(series)
        val projected = WidgetAgendaProjector.projectAll(now, zone, read)
        // 从未经过显示裁切的原始可见日程集合独立计算最早定时结束时刻，避免截断遗漏重绘
        val earliestRawTimedEnd = read.occurrences.items
            .asSequence()
            .filter {
                val cal = read.calendars[it.id.seriesKey.calendarId]
                cal?.isVisible == true && cal.remoteMissing != true
            }
            .mapNotNull { (it.span as? InstantRange)?.endExcl }
            .filter { it > now }
            .minOrNull()
        val inputs = projected.rows
            .filter { it.calendar.isVisible && !it.calendar.remoteMissing }
            .map { entry ->
            val span = entry.occurrence.span
            val timed = span as? InstantRange
            val dayOffset = ChronoUnit.DAYS.between(today, entry.day).toInt()
            val timeText = when (span) {
                is DateRange -> "全天"
                is InstantRange -> if (span.start.atZone(zone).toLocalDate() < today) {
                    "进行中"
                } else {
                    span.start.atZone(zone).toLocalTime().format(TIME_FMT)
                }
            }
            val ongoing = when (span) {
                is DateRange -> span.start < today && today < span.endExcl
                is InstantRange -> span.start < now && now < span.endExcl
            }
            WidgetFusionEventInput(
                token = DefaultOccurrenceIdCodec.encode(entry.occurrence.id),
                title = entry.occurrence.effective.summary,
                dotArgb = CalendarColor.parseArgb(entry.calendar.effectiveColor),
                dayOffsetDays = dayOffset,
                dateLabel = WidgetAgendaProjector.wideDateLabel(dayOffset, entry.day),
                timeText = timeText,
                ongoing = ongoing,
                isAllDay = span is DateRange,
                startEpochMs = timed?.start?.toEpochMilli(),
                timedEnd = timed?.endExcl,
            )
        }
        return Triple(inputs, projected.completeness, earliestRawTimedEnd)
    }
}
