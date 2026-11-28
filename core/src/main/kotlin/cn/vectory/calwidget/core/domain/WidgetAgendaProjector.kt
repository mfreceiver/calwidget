package cn.vectory.calwidget.core.domain

import cn.vectory.calwidget.core.ical.Occurrence
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.temporal.ChronoUnit
import java.util.Locale

/** 挂件/日程列表的一条输入：事件行 + 展开后的实例。 */
data class AgendaInput(val eventId: String, val summary: String, val color: String, val occurrence: Occurrence)

/** 挂件一行（已格式化：标题在前、紧凑时间/日期偏移角标在后）。 */
data class WidgetRow(
    val eventId: String,
    val title: String,
    val color: String,
    /** 紧凑拼接串（如 `14:30`、`全天`、`+1 09:30`、`+2 全天`、`进行中`）。 */
    val timeLabel: String,
    val occurrenceStart: Instant,
    /** 正在进行中（已开始未结束，多日/全天跨今天）——UI 强调。 */
    val ongoing: Boolean,
    /** 距今天的天数偏移（今天或已跨天进行中为 `0`，明天为 `1`，后天为 `2`…）。 */
    val dayOffsetDays: Int = 0,
    /** 纯时间或状态文案（不含日期前缀：`19:00`、`全天`、`进行中`）。 */
    val timeText: String = timeLabel,
    /** 4×2 宽卡完整日期标签：`今天`、`明天` 或具体日期 `M月d日`（最多覆盖未来 7 天窗口）。 */
    val dateText: String = "",
)

/** 挂件投影结果。 */
data class WidgetAgenda(
    val rows: List<WidgetRow>,
    val overflowCount: Int,
    val dateLabel: String,
) {
    val isEmpty: Boolean get() = rows.isEmpty() && overflowCount == 0
}

/**
 * 桌面挂件数据投影（docs/DESIGN.md §8.2）：窗口 `[today 00:00, today+7d 00:00)`，排除已结束实例，
 * 排序=发生日期升序 → 全天置顶 → 定时按开始时间；固定条数 + `+K`。
 */
object WidgetAgendaProjector {
    const val WINDOW_DAYS = 7L
    const val EMPTY_TEXT = "未来 7 天暂无日程"
    const val NO_ACCOUNT_TEXT = "点击配置 CalDAV 账户"

    fun project(now: Instant, zone: ZoneId, items: List<AgendaInput>, maxItems: Int): WidgetAgenda {
        require(maxItems >= 1) { "maxItems 必须 ≥ 1" }
        val today = now.atZone(zone).toLocalDate()
        val windowStart = today.atStartOfDay(zone).toInstant()
        val windowEnd = today.plusDays(WINDOW_DAYS).atStartOfDay(zone).toInstant()
        val visible = items.asSequence()
            .map { it to it.occurrence }
            .filter { (_, occ) -> overlaps(occ, windowStart, windowEnd) && !ended(occ, now, today) }
            .sortedWith(compareBy({ (_, occ) -> dayOf(occ, zone) }, { (_, occ) -> !occ.allDay }, { (_, occ) -> occ.start }, { (_, occ) -> occ.end }))
            .map { (input, occ) -> row(input, occ, now, today, zone) }
            .toList()
        val shown = visible.take(maxItems)
        return WidgetAgenda(shown, (visible.size - shown.size).coerceAtLeast(0), dateLabel(today))
    }

    fun dateLabel(today: LocalDate): String = "${today.monthValue}月${today.dayOfMonth}日 ${QuickCreateDefaults.weekdayLabel(today.dayOfWeek)}"

    fun wideDateLabel(dayOffsetDays: Int, date: LocalDate): String = when {
        dayOffsetDays <= 0 -> "今天"
        dayOffsetDays == 1 -> "明天"
        else -> "${date.monthValue}月${date.dayOfMonth}日"
    }

    private fun overlaps(occ: Occurrence, windowStart: Instant, windowEnd: Instant): Boolean =
        if (occ.allDay) occ.allDayEndExcl!!.atStartOfDay(occ.zone).toInstant() > windowStart && occ.allDayStart!!.atStartOfDay(occ.zone).toInstant() < windowEnd
        else occ.end > windowStart && occ.start < windowEnd

    /** 已结束：定时 now >= end；全天 endDateExclusive <= today。 */
    private fun ended(occ: Occurrence, now: Instant, today: LocalDate): Boolean =
        if (occ.allDay) !occ.allDayEndExcl!!.isAfter(today) else !now.isBefore(occ.end)

    private fun dayOf(occ: Occurrence, zone: ZoneId): LocalDate =
        if (occ.allDay) occ.allDayStart!! else occ.start.atZone(zone).toLocalDate()

    private fun row(input: AgendaInput, occ: Occurrence, now: Instant, today: LocalDate, zone: ZoneId): WidgetRow {
        val startDay = dayOf(occ, zone)
        val rawOffset = ChronoUnit.DAYS.between(today, startDay).toInt()
        val dayOffsetDays = rawOffset.coerceAtLeast(0)
        val displayDay = if (rawOffset < 0) today else startDay
        val timeText = when {
            occ.allDay -> "全天"
            rawOffset < 0 -> "进行中"
            else -> {
                val t = occ.start.atZone(zone)
                String.format(Locale.ROOT, "%02d:%02d", t.hour, t.minute)
            }
        }
        val timeLabel = if (dayOffsetDays > 0) "+$dayOffsetDays $timeText" else timeText
        val ongoing = if (occ.allDay) occ.allDayStart!!.isBefore(today) && occ.allDayEndExcl!!.isAfter(today) else occ.start.isBefore(now) && occ.end.isAfter(now)
        val title = input.summary.ifBlank { "(无标题)" }
        return WidgetRow(
            eventId = input.eventId,
            title = title,
            color = input.color,
            timeLabel = timeLabel,
            occurrenceStart = occ.masterStart ?: occ.start,
            ongoing = ongoing,
            dayOffsetDays = dayOffsetDays,
            timeText = timeText,
            dateText = wideDateLabel(dayOffsetDays, displayDay),
        )
    }
}
