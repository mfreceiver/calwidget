package cn.vectory.calwidget.widget

import android.content.Context
import android.content.Intent
import cn.vectory.calwidget.MainActivity
import cn.vectory.calwidget.core.domain.AgendaInput
import cn.vectory.calwidget.core.ical.EventSchedule
import cn.vectory.calwidget.core.domain.WidgetAgenda
import cn.vectory.calwidget.core.domain.WidgetAgendaProjector
import cn.vectory.calwidget.core.ical.DefaultRecurrenceExpander
import cn.vectory.calwidget.core.ical.IcsEditor
import cn.vectory.calwidget.core.ical.ParsedVEvent
import cn.vectory.calwidget.core.model.Event
import cn.vectory.calwidget.core.model.SyncStatus
import cn.vectory.calwidget.core.storage.CalendarRepository
import cn.vectory.calwidget.core.storage.EventRepository
import cn.vectory.calwidget.di.AppGraph
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/** 挂件/提醒等非 Hilt 入口（Glance 回调、BroadcastReceiver、Worker）获取仓库的入口点。 */
@EntryPoint
@InstallIn(SingletonComponent::class)
interface AppEntryPoint {
    fun events(): EventRepository
    fun calendars(): CalendarRepository
    fun icsEditor(): IcsEditor
}

internal fun Context.appEntryPoint(): AppEntryPoint =
    EntryPointAccessors.fromApplication(applicationContext, AppEntryPoint::class.java)

/**
 * 挂件数据加载：可见日历、窗口 [今天 0 点, 今天+7 天 0 点)，投影为固定条数的行。
 * 全部在 IO 线程完成；任何异常降级为空列表（挂件永不崩溃）。
 */
object WidgetAgendaLoader {
    const val EMPTY_TEXT = WidgetAgendaProjector.EMPTY_TEXT
    const val NO_ACCOUNT_TEXT = WidgetAgendaProjector.NO_ACCOUNT_TEXT
    const val WINDOW_DAYS = 7L

    class Loaded(
        val agenda: WidgetAgenda,
        val totalCount: Int,
        val hasConflicts: Boolean,
        val noAccount: Boolean,
        val openMainIntent: Intent,
        val quickCreateIntent: Intent,
        val createTodayIntent: Intent,
        private val context: Context,
    ) {
        fun detailIntent(eventId: String, occurrenceStart: Instant): Intent =
            Intent(context, WidgetEventDetailActivity::class.java)
                .putExtra(WidgetEventDetailActivity.EXTRA_EVENT_ID, eventId)
                .putExtra(WidgetEventDetailActivity.EXTRA_OCCURRENCE_START, occurrenceStart.toEpochMilli())
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }

    suspend fun load(context: Context): Loaded = withContext(Dispatchers.IO) {
        val zone = ZoneId.systemDefault()
        val now = Instant.now()
        val today = LocalDate.now(zone)
        val agenda = runCatching { build(context, now, today, zone) }.getOrElse { WidgetAgenda(emptyList(), 0, WidgetAgendaProjector.dateLabel(today)) }
        val hasConflicts = runCatching { AppGraph.events.listConflicts().isNotEmpty() }.getOrDefault(false)
        val noAccount = !AppGraph.credentialStore.isAvailable
        val ctx = context.applicationContext
        Loaded(
            agenda = agenda,
            totalCount = agenda.rows.size + agenda.overflowCount,
            hasConflicts = hasConflicts,
            noAccount = noAccount,
            openMainIntent = Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            quickCreateIntent = quickCreateIntent(ctx, today, null),
            createTodayIntent = quickCreateIntent(ctx, today, now.atZone(zone).toLocalTime().withSecond(0).withNano(0)),
            context = ctx,
        )
    }

    fun quickCreateIntent(context: Context, date: LocalDate, time: java.time.LocalTime?): Intent =
        Intent(context, WidgetQuickCreateActivity::class.java)
            .putExtra(WidgetQuickCreateActivity.EXTRA_DATE, date.toString())
            .apply { time?.let { putExtra(WidgetQuickCreateActivity.EXTRA_TIME, it.toString()) } }
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS)

    private fun build(context: Context, now: Instant, today: LocalDate, zone: ZoneId): WidgetAgenda {
        val ep = context.appEntryPoint()
        val events = ep.events()
        val calendars = ep.calendars()
        val visible = calendars.list().filter { it.isVisible }
        if (visible.isEmpty()) return WidgetAgenda(emptyList(), 0, WidgetAgendaProjector.dateLabel(today))
        val ids = visible.map { it.id }
        val colorOf = visible.associate { it.id to it.effectiveColor }
        val windowStart = today.atStartOfDay(zone).toInstant()
        val windowEnd = today.plusDays(WINDOW_DAYS).atStartOfDay(zone).toInstant()
        // 主事件：非循环事件按时间范围取；循环主事件全取（展开后按窗口过滤）。
        val schedule = EventSchedule(ep.icsEditor(), DefaultRecurrenceExpander())
        val rows = events.listInRange(windowStart.minusSeconds(1).toEpochMilli(), windowEnd.toEpochMilli(), ids) +
            events.listRecurringMasters().filter { it.calendarId in ids && it.syncStatus != SyncStatus.DELETED_LOCAL }
        val items = schedule.occurrences(rows, windowStart, windowEnd, zone)
            .filter { it.event.syncStatus != SyncStatus.DELETED_LOCAL }
            .map { AgendaInput(it.event.id, it.event.summary.ifBlank { "(无标题)" }, colorOf[it.event.calendarId] ?: "#2F6BFF", it.occurrence) }
        return WidgetAgendaProjector.project(now, zone, items, AgendaWidget.MAX_ITEMS.coerceAtLeast(1) * 2)
    }

    /** 可用于提醒/重绘：某窗口内的日程（仅可见日历）。 */
    fun occurrencesInRange(context: Context, windowStart: Instant, windowEnd: Instant, zone: ZoneId): List<EventSchedule.Scheduled> {
        val ep = context.appEntryPoint()
        val visible = ep.calendars().list().filter { it.isVisible }
        if (visible.isEmpty()) return emptyList()
        val ids = visible.map { it.id }
        val rows = ep.events().listInRange(windowStart.minusSeconds(1).toEpochMilli(), windowEnd.toEpochMilli(), ids) +
            ep.events().listRecurringMasters().filter { it.calendarId in ids }
        return EventSchedule(ep.icsEditor(), DefaultRecurrenceExpander())
            .occurrences(rows, windowStart, windowEnd, zone)
            .filter { it.event.syncStatus != SyncStatus.DELETED_LOCAL }
    }

    fun parse(icsEditor: IcsEditor, event: Event): ParsedVEvent? = runCatching { icsEditor.parse(event.icalendarData).mainEvent(event.uid) }.getOrNull()
}
