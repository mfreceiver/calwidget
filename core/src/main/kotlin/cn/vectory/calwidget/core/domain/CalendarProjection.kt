package cn.vectory.calwidget.core.domain

import cn.vectory.calwidget.core.ical.EventSchedule
import cn.vectory.calwidget.core.ical.Occurrence
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.temporal.ChronoUnit

/** 闭区间日期窗口。 */
data class DateWindow(val start: LocalDate, val end: LocalDate) {
    init {
        require(!end.isBefore(start)) { "窗口结束不能早于开始: $this" }
    }

    operator fun contains(date: LocalDate): Boolean = !date.isBefore(start) && !date.isAfter(end)

    fun clamp(date: LocalDate): LocalDate = date.coerceIn(start, end)

    override fun toString(): String = "$start..$end"
}

/** 实例键：事件 + 原始起始时刻（重复实例取 masterStart）。同一天内同键只出现一次。 */
data class InstanceKey(val eventId: String, val originalStart: Instant)

/** 某个覆盖日上的一条日程。 */
data class DayEntry(val day: LocalDate, val item: EventSchedule.Scheduled, val key: InstanceKey)

/** 组内排序：全天置顶 → 原始开始时间 → 同起点跨度长优先 → 稳定实例键。 */
val DAY_ENTRY_ORDER: Comparator<DayEntry> = compareBy<DayEntry> { !it.item.occurrence.allDay }
    .thenBy { it.item.occurrence.start }
    .thenByDescending { Duration.between(it.item.occurrence.start, it.item.occurrence.end) }
    .thenBy { it.key.eventId }
    .thenBy { it.key.originalStart }

/** 周行里的一个色块：同一周内连续覆盖日的一段（跨周在下一周另起一段）。 */
data class WeekBlock(
    val entry: DayEntry,
    val firstCol: Int,
    /** 不含。 */
    val endColExclusive: Int,
    val lane: Int,
    /** 段起点不是实例的真实起点（实例在本周之前已开始）。 */
    val continuesBefore: Boolean,
    /** 段终点不是实例的真实终点（实例在本周之后仍继续）。 */
    val continuesAfter: Boolean,
) {
    val span: Int get() = endColExclusive - firstCol
    val item: EventSchedule.Scheduled get() = entry.item
    val key: InstanceKey get() = entry.key
}

/** 容量计算结果：可见数与隐藏数。 */
data class Capacity(val visible: Int, val hidden: Int)

/**
 * 主界面三种视图共用的投影（docs/DESIGN.md §7.1）：把实例按本地日期摊开，周视图与月视图再按周排成色块。
 * 全部是纯函数，日期一律按设备时区取本地日；全天事件以权威日期字段为准。
 */
object CalendarProjection {
    fun instanceKey(s: EventSchedule.Scheduled): InstanceKey =
        InstanceKey(s.event.id, s.occurrence.masterStart ?: s.occurrence.start)

    /** 实例覆盖的本地日期（按设备时区 [zone]；恰好零点结束不进入次日）。全天事件以权威日期字段为准。 */
    fun coveredDays(o: Occurrence, zone: ZoneId): DateWindow = if (o.allDay) {
        DateWindow(o.allDayStart!!, o.allDayEndExcl!!.minusDays(1))
    } else {
        DateWindow(o.start.atZone(zone).toLocalDate(), o.end.minusNanos(1).atZone(zone).toLocalDate())
    }

    /** 实例覆盖的本地日期与 [window] 的交集；不覆盖窗口内任何一天返回 null。 */
    fun coveredDays(o: Occurrence, window: DateWindow, zone: ZoneId): DateWindow? {
        val days = coveredDays(o, zone)
        val start = maxOf(days.start, window.start)
        val end = minOf(days.end, window.end)
        return if (end.isBefore(start)) null else DateWindow(start, end)
    }

    /** 窗口内每个覆盖日各一条（跨日事件逐日出现），按日期、组内排序键排列；同日同键去重。 */
    fun dayEntries(items: List<EventSchedule.Scheduled>, window: DateWindow, zone: ZoneId): List<DayEntry> {
        val out = LinkedHashMap<Pair<LocalDate, InstanceKey>, DayEntry>()
        for (s in items) {
            val days = coveredDays(s.occurrence, window, zone) ?: continue
            val key = instanceKey(s)
            var day = days.start
            while (!day.isAfter(days.end)) {
                out.putIfAbsent(day to key, DayEntry(day, s, key))
                day = day.plusDays(1)
            }
        }
        return out.values.sortedWith(DAY_ENTRY_ORDER)
    }

    /**
     * 把一周（[weekStart] 起 7 天）内的日程排成色块：跨日事件在行内横跨多列；
     * 每块放在它覆盖的所有列中最低的空闲层，占完后只更新这些列。输入顺序任意，输出按放置顺序。
     * [entries] 应是这一周的 [dayEntries] 结果；[zone] 为设备时区，用来判断段的「续」标记。
     */
    fun weekBlocks(entries: List<DayEntry>, weekStart: LocalDate, zone: ZoneId): List<WeekBlock> {
        val inWeek = entries.filter { !it.day.isBefore(weekStart) && it.day.isBefore(weekStart.plusDays(7)) }
        // 同一实例在周内的连续日合并成一段；段的首尾是否是实例的真实首尾决定「续」标记。
        class Segment(val first: DayEntry, val last: DayEntry, val continuesBefore: Boolean, val continuesAfter: Boolean)
        val segments = inWeek.groupBy { it.key }.flatMap { (_, days) ->
            val sorted = days.sortedBy { it.day }
            val real = coveredDays(sorted.first().item.occurrence, zone)
            val runs = ArrayList<Segment>()
            var runStart = 0
            for (i in sorted.indices) {
                val endsRun = i == sorted.lastIndex || sorted[i + 1].day != sorted[i].day.plusDays(1)
                if (endsRun) {
                    runs += Segment(sorted[runStart], sorted[i], sorted[runStart].day != real.start, sorted[i].day != real.end)
                    runStart = i + 1
                }
            }
            runs
        }
        val ordered = segments.sortedWith { a, b -> DAY_ENTRY_ORDER.compare(a.first, b.first) }
        val nextFree = IntArray(7)
        return ordered.map { seg ->
            val firstCol = ChronoUnit.DAYS.between(weekStart, seg.first.day).toInt()
            val endCol = ChronoUnit.DAYS.between(weekStart, seg.last.day).toInt() + 1
            val lane = (firstCol until endCol).maxOf { nextFree[it] }
            for (col in firstCol until endCol) nextFree[col] = lane + 1
            WeekBlock(seg.first, firstCol, endCol, lane, seg.continuesBefore, seg.continuesAfter)
        }
    }

    /** 容量不足时为「+N」留一格；容量为 0 时全部隐藏（「+N」由容器保底显示）。 */
    fun visibleAndHidden(total: Int, capacity: Int): Capacity {
        if (total <= capacity) return Capacity(total, 0)
        val visible = (capacity - 1).coerceAtLeast(0)
        return Capacity(visible, total - visible)
    }
}

/** 周行按高度裁剪后的结果（单位为像素）。 */
data class WeekFit(
    /** 仍显示的色块及其在色块区内的位置。 */
    val placed: List<PlacedBlock>,
    /** 各列因空间不足隐藏的日程数（7 项）。 */
    val hiddenByColumn: List<Int>,
    /** 色块区高度（不含日期带）。 */
    val chipAreaHeight: Float,
    /** 「+N」色块的顶部位置；没有隐藏项时为 null。 */
    val overflowTop: Float?,
)

data class PlacedBlock(val block: WeekBlock, val height: Float, val top: Float)

/**
 * 月视图周行的空间裁剪：各行按层堆叠；整行放不下时从最底层起整层隐藏，被隐藏的日程按列计数交给「+N」。
 * 只隐藏完整放不下的层，不裁切单个色块。
 *
 * @param heights 与 [blocks] 一一对应的色块高度
 * @param maxChipArea 色块区可用高度
 * @param gap 层间距
 * @param overflowHeight 「+N」色块高度
 */
fun fitWeekBlocks(
    blocks: List<WeekBlock>,
    heights: List<Float>,
    maxChipArea: Float,
    gap: Float,
    overflowHeight: Float,
): WeekFit {
    require(blocks.size == heights.size) { "色块数量与高度数量不一致" }
    val lanes = blocks.maxOfOrNull { it.lane }?.plus(1) ?: 0
    val laneHeights = FloatArray(lanes)
    blocks.indices.forEach { i -> laneHeights[blocks[i].lane] = maxOf(laneHeights[blocks[i].lane], heights[i]) }
    val laneTop = FloatArray(lanes)
    for (l in 1 until lanes) laneTop[l] = laneTop[l - 1] + laneHeights[l - 1] + gap
    val total = if (lanes == 0) 0f else laneTop[lanes - 1] + laneHeights[lanes - 1]
    if (total <= maxChipArea || lanes == 0) {
        return WeekFit(blocks.indices.map { PlacedBlock(blocks[it], heights[it], laneTop[blocks[it].lane]) }, List(7) { 0 }, total, null)
    }
    // 从最底层起整层隐藏，直到剩余层 + 「+N」放得下；一层都留不下时只放「+N」。
    var kept = lanes
    while (kept > 0 && laneTop[kept - 1] + laneHeights[kept - 1] + gap + overflowHeight > maxChipArea) kept--
    val hidden = IntArray(7)
    blocks.forEach { b -> if (b.lane >= kept) for (col in b.firstCol until b.endColExclusive) hidden[col]++ }
    val keptHeight = if (kept == 0) 0f else laneTop[kept - 1] + laneHeights[kept - 1]
    val overflowTop = if (kept == 0) 0f else keptHeight + gap
    return WeekFit(
        blocks.indices.filter { blocks[it].lane < kept }.map { PlacedBlock(blocks[it], heights[it], laneTop[blocks[it].lane]) },
        hidden.toList(),
        overflowTop + overflowHeight,
        overflowTop,
    )
}

/** 按日分组后的清单（列表视图）。 */
data class AgendaGroup(val date: LocalDate, val entries: List<DayEntry>)

/** 列表分组：只保留有日程的日期，按日期升序。 */
fun agendaGroups(entries: List<DayEntry>): List<AgendaGroup> = entries.groupBy { it.day }.toSortedMap().map { (d, list) -> AgendaGroup(d, list.sortedWith(DAY_ENTRY_ORDER)) }
