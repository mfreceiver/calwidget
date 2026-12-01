package cn.vectory.calwidget.core.domain

import cn.vectory.calwidget.core.series.Completeness
import cn.vectory.calwidget.core.series.DateRange
import cn.vectory.calwidget.core.series.InstantRange
import cn.vectory.calwidget.core.series.snapshotList
import cn.vectory.calwidget.core.storage.AgendaRead
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/** 挂件投影结果。 */
data class WidgetAgendaV2(
    val rows: List<DayEntryV2>,
    val completeness: Completeness,
    val overflowCount: Int = 0,
) {
    val isEmpty: Boolean get() = completeness == Completeness.Complete && rows.isEmpty() && overflowCount == 0
    val statusText: String? get() = when {
        completeness is Completeness.Partial -> WidgetAgendaProjector.PARTIAL_TEXT
        isEmpty -> WidgetAgendaProjector.EMPTY_TEXT
        else -> null
    }
}

/**
 * 桌面挂件数据投影（docs/DESIGN.md §8.2）：窗口 `[today 00:00, today+7d 00:00)`，排除已结束实例，
 * 排序=发生日期升序 → 全天置顶 → 定时按开始时间。
 * 挂件走 [projectAll]（窗口内全部展示，由 `RemoteViewsService` 逐行供数，没有包体理由再截断）；
 * [project] 保留显式 `maxItems` 截断并返回溢出数，供需要固定条数的调用方使用。
 */
object WidgetAgendaProjector {
    const val TITLE = "近期日程"
    const val WINDOW_DAYS = 7L
    const val PARTIAL_TEXT = "部分日程尚未载入"
    const val EMPTY_TEXT = "未来 7 天暂无日程"
    const val NO_ACCOUNT_TEXT = "点击配置 CalDAV 账户"

    fun projectAll(now: Instant, zone: ZoneId, read: AgendaRead): WidgetAgendaV2 =
        project(now, zone, read, Int.MAX_VALUE)

    fun project(now: Instant, zone: ZoneId, read: AgendaRead, maxItems: Int): WidgetAgendaV2 {
        require(maxItems >= 1) { "maxItems 必须 ≥ 1" }
        val today = now.atZone(zone).toLocalDate()
        val endDate = today.plusDays(WINDOW_DAYS)
        val endTime = endDate.atStartOfDay(zone).toInstant()
        val rows = read.occurrences.items.mapNotNull { occurrence ->
            val calendar = read.calendars[occurrence.id.seriesKey.calendarId]?.takeIf { it.isVisible }
                ?: return@mapNotNull null
            val day = when (val span = occurrence.span) {
                is DateRange -> span.start.takeIf { span.endExcl > today && it < endDate }
                is InstantRange -> span.start.takeIf { span.endExcl > now && it < endTime }
                    ?.atZone(zone)?.toLocalDate()
            } ?: return@mapNotNull null
            DayEntryV2(maxOf(day, today), occurrence, calendar)
        }.distinctBy { it.occurrence.id }
            .sortedWith(compareBy<DayEntryV2> { it.day }.then(occurrenceEntryOrder(endDescending = false)))
        return WidgetAgendaV2(
            snapshotList(rows.take(maxItems)), read.occurrences.completeness, (rows.size - maxItems).coerceAtLeast(0),
        )
    }

    fun wideDateLabel(dayOffsetDays: Int, date: LocalDate): String = when {
        dayOffsetDays <= 0 -> "今天"
        dayOffsetDays == 1 -> "明天"
        else -> "${date.monthValue}月${date.dayOfMonth}日"
    }
}
