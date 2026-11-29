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
     * 把一周（[weekStart] 起 7 天）内的日程排成色块：跨日事件在行内横跨多列；按 [DAY_ENTRY_ORDER] 的放置顺序输出
     * （全天在前，其次按开始时间），实际位置由 [fitWeekBlocks] 按列堆叠决定。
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
        return segments.sortedWith { a, b -> DAY_ENTRY_ORDER.compare(a.first, b.first) }.map { seg ->
            val firstCol = ChronoUnit.DAYS.between(weekStart, seg.first.day).toInt()
            val endCol = ChronoUnit.DAYS.between(weekStart, seg.last.day).toInt() + 1
            WeekBlock(seg.first, firstCol, endCol, seg.continuesBefore, seg.continuesAfter)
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
    /** 各列「+N」色块的顶部位置（色块区内）；该列没有隐藏项时为 null。 */
    val overflowTops: List<Float?>,
)

data class PlacedBlock(val block: WeekBlock, val height: Float, val top: Float)

/**
 * 月视图周行的排布与空间裁剪：日程按日期简单堆叠，不做时间对齐——每个色块放在它覆盖的各列当前堆叠底部的最大值处，
 * 同一列里的色块之间只有 [gap]，没有因为别的列而留下的空隙。放不下时从那一列的下一个色块起全部隐藏，按列计数交给「+N」；
 * 一旦某列还会溢出，就为「+N」预留高度，它紧接在该列最后一个可见色块之后。只隐藏完整放不下的色块，不裁切。
 *
 * @param heights 与 [blocks] 一一对应的色块高度
 * @param maxChipArea 色块区可用高度
 * @param gap 色块垂直间距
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
    // hasLater[i]：第 i 个色块覆盖的列之后还有色块（这一列可能溢出，需要给「+N」留位置）。
    val seenLater = BooleanArray(7)
    val hasLater = BooleanArray(blocks.size)
    for (i in blocks.indices.reversed()) {
        val block = blocks[i]
        hasLater[i] = (block.firstCol until block.endColExclusive).any { seenLater[it] }
        for (col in block.firstCol until block.endColExclusive) seenLater[col] = true
    }
    // reserveColumns 为 null 时不预留（全部放得下就没有「+N」）；否则只给这些列里后面还有色块的色块预留。
    fun run(reserveColumns: BooleanArray?): WeekFit {
        val bottom = FloatArray(7) // 各列下一个色块的顶部（已含上一个色块之后的间距）
        val closed = BooleanArray(7) // 该列已溢出：之后的色块一律隐藏
        val hidden = IntArray(7)
        val placed = ArrayList<PlacedBlock>(blocks.size)
        for (i in blocks.indices) {
            val block = blocks[i]
            val height = heights[i]
            val cols = block.firstCol until block.endColExclusive
            val top = cols.maxOf { bottom[it] }
            val reserve = if (hasLater[i] && reserveColumns != null && cols.any { reserveColumns[it] }) gap + overflowHeight else 0f
            if (cols.any { closed[it] } || top + height + reserve > maxChipArea + 0.01f) {
                for (col in cols) {
                    hidden[col]++
                    closed[col] = true
                }
                continue
            }
            placed += PlacedBlock(block, height, top)
            for (col in cols) bottom[col] = top + height + gap
        }
        val overflowTops = (0 until 7).map { col -> if (hidden[col] > 0) bottom[col] else null }
        val areaHeight = (0 until 7).maxOf { col ->
            if (hidden[col] > 0) bottom[col] + overflowHeight else (bottom[col] - gap).coerceAtLeast(0f)
        }
        return WeekFit(placed, hidden.toList(), areaHeight, overflowTops)
    }
    // 先不预留地放一遍：全部放得下就直接出结果（不为「+N」牺牲本可显示的色块）；
    // 有列溢出时，只给这些列预留「+N」的位置再放一遍——最后一个色块给「+N」让位。
    val plain = run(reserveColumns = null)
    val overflow = BooleanArray(7) { plain.hiddenByColumn[it] > 0 }
    return if (overflow.any { it }) run(overflow) else plain
}

/**
 * 把可用高度分给各周行（月视图严格一屏、不滚动），渐进填充：每行至少 [floor]；各行需求（已按底座取大）总和不超出 [available] 时，
 * 剩余空间平分给每一行；超出时，从需求最小的行起依次按实际需求满足——只要它和剩余各行都能至少分到同样多——
 * 直到某一行做不到为止；其余（需求更大的）行按「超出底座的需求」比例分享剩下的空间，放不下的日程由 [fitWeekBlocks] 折算成「+N」。
 * 返回的高度之和恰为 [available]（底座总和已超出时等分）。
 */
fun allocateRowHeights(needs: List<Float>, available: Float, floor: Float): FloatArray {
    val count = needs.size
    if (count == 0) return FloatArray(0)
    val wanted = FloatArray(count) { maxOf(needs[it], floor) }
    val total = wanted.sum()
    if (total <= available) {
        val extra = (available - total) / count
        return FloatArray(count) { wanted[it] + extra }
    }
    val result = FloatArray(count) { floor }
    var remaining = available - floor * count
    if (remaining <= 0f) return FloatArray(count) { available / count }
    val order = wanted.indices.sortedBy { wanted[it] }
    var next = 0
    while (next < order.size) {
        val index = order[next]
        val extra = wanted[index] - floor
        val rowsLeft = order.size - next
        if (extra * rowsLeft > remaining + 0.001f) break
        result[index] = wanted[index]
        remaining -= extra
        next++
    }
    val rest = order.drop(next)
    val deficitTotal = rest.sumOf { (wanted[it] - floor).toDouble() }
    if (deficitTotal > 0.0) {
        val scale = remaining / deficitTotal.toFloat()
        rest.forEach { result[it] = floor + (wanted[it] - floor) * scale }
    } else {
        rest.forEach { result[it] = floor + remaining / rest.size }
    }
    return result
}

/** 按日分组后的清单（列表视图）。 */
data class AgendaGroup(val date: LocalDate, val entries: List<DayEntry>)

/** 列表分组：只保留有日程的日期，按日期升序。 */
fun agendaGroups(entries: List<DayEntry>): List<AgendaGroup> = entries.groupBy { it.day }.toSortedMap().map { (d, list) -> AgendaGroup(d, list.sortedWith(DAY_ENTRY_ORDER)) }
