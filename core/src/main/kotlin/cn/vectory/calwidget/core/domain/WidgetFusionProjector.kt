package cn.vectory.calwidget.core.domain

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.temporal.ChronoUnit

/** 融合桌面挂件日程输入（与 `RemoteViews` 行模型解耦，纯 JVM）。 */
data class WidgetFusionEventInput(
    val token: String,
    val title: String,
    val dotArgb: Long,
    val dayOffsetDays: Int,
    val dateLabel: String,
    val timeText: String,
    val ongoing: Boolean,
    val isAllDay: Boolean,
    val startEpochMs: Long?,
    val timedEnd: Instant?,
)

sealed interface WidgetFusionItem {
    val stableKey: String

    data class Header(
        val id: String,
        val title: String,
        val badgeCount: Int? = null,
    ) : WidgetFusionItem {
        override val stableKey: String get() = "hdr:$id"
    }

    data class EventItem(
        val token: String,
        val title: String,
        val dotArgb: Long,
        val dateLabel: String,
        val timeText: String,
        val ongoing: Boolean,
        val dayOffsetDays: Int,
        val timedEnd: Instant?,
    ) : WidgetFusionItem {
        override val stableKey: String get() = "ev:$token"
    }

    data class TodoItem(
        val row: WidgetTodoRow,
    ) : WidgetFusionItem {
        override val stableKey: String get() = row.stableKey
    }
}

data class WidgetFusionProjection(
    val items: List<WidgetFusionItem>,
    val overdueCount: Int,
    val nextTimedEventEnd: Instant?,
    val nextTodoOverdueInstant: Instant?,
)

/**
 * 融合桌面挂件（日程 + 待办）投影（docs/REQUIREMENTS.md §9.5 / docs/DESIGN.md §13.7）：
 * 1. **逾期置顶区**：所有逾期待办在组头 `逾期待办`（带 `badgeCount = overdueCount`）下仅出现一次，不重复混入按日分区；
 * 2. **`[今日, 今日+6]` 混排区**：仅输出有日程或有到期未完成待办的日期，组内全天置顶、定时按时刻升序，
 *    同时刻日程优先于待办，其次按标题与 `stableKey` 稳定排序；
 * 3. **无截止日期置底区**：组头 `无截止日期`；
 * - [WidgetFusionProjection.nextTimedEventEnd] 与 [WidgetFusionProjection.nextTodoOverdueInstant]
 *   均基于完整未截断输入集合计算（含第 7 天及以后的记录）。
 */
object WidgetFusionProjector {
    const val FUSION_DAYS = 7 // [today, today+6]

    private const val HEADER_OVERDUE_ID = "overdue"
    private const val HEADER_OVERDUE_TITLE = "逾期待办"
    private const val HEADER_UNDATED_ID = "undated"
    private const val HEADER_UNDATED_TITLE = "无截止日期"
    private const val UNTITLED = "(无标题)"

    private data class DaySlot(
        val isAllDay: Boolean,
        val sortEpochMs: Long,
        val kindOrder: Int, // 0 = Event, 1 = Todo
        val title: String,
        val item: WidgetFusionItem,
    )

    private val daySlotComparator: Comparator<DaySlot> = compareBy(
        { if (it.isAllDay) 0 else 1 },
        { it.sortEpochMs },
        { it.kindOrder },
        { it.title },
        { it.item.stableKey },
    )

    fun project(
        events: List<WidgetFusionEventInput>,
        todos: List<WidgetTodoInput>,
        now: Instant,
        zone: ZoneId,
    ): WidgetFusionProjection {
        val today = now.atZone(zone).toLocalDate()
        val todoProjection = WidgetTodoProjector.project(todos, now, zone)
        val nextTimedEventEnd = events
            .mapNotNull { it.timedEnd }
            .filter { it.isAfter(now) }
            .minOrNull()

        val overdueTodos = ArrayList<WidgetTodoRow>()
        val undatedTodos = ArrayList<WidgetTodoRow>()
        val dayBuckets = Array(FUSION_DAYS) { ArrayList<DaySlot>() }

        for (row in todoProjection.rows) {
            when (row.section) {
                WidgetTodoSection.OVERDUE -> overdueTodos += row
                WidgetTodoSection.UNDATED -> undatedTodos += row
                WidgetTodoSection.TODAY, WidgetTodoSection.UPCOMING -> {
                    val dueDay = resolveTodoLocalDate(row, zone) ?: continue
                    val offset = ChronoUnit.DAYS.between(today, dueDay).toInt()
                    if (offset in 0 until FUSION_DAYS) {
                        dayBuckets[offset] += DaySlot(
                            isAllDay = row.dueIsAllDay,
                            sortEpochMs = if (row.dueIsAllDay) 0L else (row.effectiveDueEpochMs ?: Long.MAX_VALUE),
                            kindOrder = 1,
                            title = row.title,
                            item = WidgetFusionItem.TodoItem(row),
                        )
                    }
                }
            }
        }

        for (event in events) {
            val offset = event.dayOffsetDays
            if (offset !in 0 until FUSION_DAYS) continue
            val normalizedTitle = event.title.ifBlank { UNTITLED }
            val eventItem = WidgetFusionItem.EventItem(
                token = event.token,
                title = normalizedTitle,
                dotArgb = event.dotArgb,
                dateLabel = event.dateLabel,
                timeText = event.timeText,
                ongoing = event.ongoing,
                dayOffsetDays = offset,
                timedEnd = event.timedEnd,
            )
            dayBuckets[offset] += DaySlot(
                isAllDay = event.isAllDay,
                sortEpochMs = if (event.isAllDay) 0L else (event.startEpochMs ?: Long.MAX_VALUE),
                kindOrder = 0,
                title = normalizedTitle,
                item = eventItem,
            )
        }

        val items = ArrayList<WidgetFusionItem>()
        if (overdueTodos.isNotEmpty()) {
            items += WidgetFusionItem.Header(
                id = HEADER_OVERDUE_ID,
                title = HEADER_OVERDUE_TITLE,
                badgeCount = todoProjection.overdueCount,
            )
            for (row in overdueTodos) {
                items += WidgetFusionItem.TodoItem(row)
            }
        }

        for (offset in 0 until FUSION_DAYS) {
            val bucket = dayBuckets[offset]
            if (bucket.isEmpty()) continue
            bucket.sortWith(daySlotComparator)
            val date = today.plusDays(offset.toLong())
            items += WidgetFusionItem.Header(
                id = "day-$offset",
                title = dayHeaderLabel(offset, date),
            )
            for (slot in bucket) {
                items += slot.item
            }
        }

        if (undatedTodos.isNotEmpty()) {
            items += WidgetFusionItem.Header(
                id = HEADER_UNDATED_ID,
                title = HEADER_UNDATED_TITLE,
            )
            for (row in undatedTodos) {
                items += WidgetFusionItem.TodoItem(row)
            }
        }

        return WidgetFusionProjection(
            items = items,
            overdueCount = todoProjection.overdueCount,
            nextTimedEventEnd = nextTimedEventEnd,
            nextTodoOverdueInstant = todoProjection.nextOverdueInstant,
        )
    }

    private fun resolveTodoLocalDate(row: WidgetTodoRow, zone: ZoneId): LocalDate? = when {
        row.dueIsAllDay && row.dueDate != null -> row.dueDate
        !row.dueIsAllDay && row.effectiveDueEpochMs != null ->
            Instant.ofEpochMilli(row.effectiveDueEpochMs).atZone(zone).toLocalDate()
        else -> null
    }

    private fun dayHeaderLabel(offset: Int, date: LocalDate): String = when (offset) {
        0 -> "今天"
        1 -> "明天"
        else -> "${date.monthValue}月${date.dayOfMonth}日 ${QuickCreateDefaults.weekdayLabel(date.dayOfWeek)}"
    }
}
