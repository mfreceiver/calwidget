package cn.vectory.calwidget.core.domain

import cn.vectory.calwidget.core.model.Calendar
import cn.vectory.calwidget.core.series.DateRange
import cn.vectory.calwidget.core.series.InstantRange
import cn.vectory.calwidget.core.series.OccurrenceIdOrder
import cn.vectory.calwidget.core.series.ResolvedOccurrence
import cn.vectory.calwidget.core.series.TimeSpan
import cn.vectory.calwidget.core.series.snapshotList
import cn.vectory.calwidget.core.storage.AgendaRead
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

/** 某个覆盖日上的一条日程。 */
data class DayEntryV2(val day: LocalDate, val occurrence: ResolvedOccurrence, val calendar: Calendar)

/** 周行里的一个色块：同一周内连续覆盖日的一段（跨周在下一周另起一段）。 */
data class WeekBlockV2(
    val entry: DayEntryV2,
    val firstCol: Int,
    val endColExclusive: Int,
    val continuesBefore: Boolean,
    val continuesAfter: Boolean,
)

/** 容量计算结果：可见数与隐藏数。 */
data class Capacity(val visible: Int, val hidden: Int)

/**
 * 主界面三种视图共用的投影（docs/DESIGN.md §7.1）：把实例按本地日期摊开，周视图与月视图再按周排成色块。
 * 全部是纯函数，日期一律按设备时区取本地日；全天事件以权威日期字段为准。
 */
object CalendarProjection {
    fun coveredDays(span: TimeSpan, zone: ZoneId): DateRange {
        if (span is DateRange) return span
        val ranges = displayDateRanges(span, zone).iterator()
        if (!ranges.hasNext()) {
            val day = (span as InstantRange).start.atZone(zone).toLocalDate()
            return DateRange(day, day)
        }
        val first = ranges.next()
        var start = first.start
        var end = first.endExcl
        for (range in ranges) {
            start = minOf(start, range.start)
            end = maxOf(end, range.endExcl)
        }
        return DateRange(start, end)
    }

    fun dayEntries(read: AgendaRead, window: DateRange, zone: ZoneId): List<DayEntryV2> {
        val entries = read.occurrences.items.distinctBy { it.id }.flatMap { occurrence ->
            val calendar = read.calendars[occurrence.id.seriesKey.calendarId]?.takeIf { it.isVisible }
                ?: return@flatMap emptyList()
            val days = linkedSetOf<LocalDate>()
            for (range in displayDateRanges(occurrence.span, zone)) {
                val end = minOf(window.endExcl, range.endExcl)
                var day = maxOf(window.start, range.start)
                while (day < end) {
                    days += day
                    day = day.plusDays(1)
                }
            }
            days.map { DayEntryV2(it, occurrence, calendar) }
        }
        return snapshotList(entries.sortedWith(compareBy<DayEntryV2> { it.day }.then(calendarEntryOrder)))
    }

    fun weekBlocks(entries: Collection<DayEntryV2>, weekStart: LocalDate, zone: ZoneId): List<WeekBlockV2> {
        val weekEnd = weekStart.plusDays(7)
        val blocks = entries.filter { it.day >= weekStart && it.day < weekEnd }
            .groupBy { it.occurrence.id }.values.flatMap { days ->
                val sorted = days.distinctBy { it.day }.sortedBy { it.day }
                val coverage = coveredDays(sorted.first().occurrence.span, zone)
                consecutiveRuns(sorted, DayEntryV2::day).map { (first, last) ->
                    val end = last.day.plusDays(1)
                    WeekBlockV2(
                        first, ChronoUnit.DAYS.between(weekStart, first.day).toInt(),
                        ChronoUnit.DAYS.between(weekStart, end).toInt(),
                        first.day > coverage.start, end < coverage.endExcl,
                    )
                }
            }
        return snapshotList(blocks.sortedWith { a, b -> calendarEntryOrder.compare(a.entry, b.entry) })
    }

    /** 容量不足时为「+N」留一格；容量为 0 时全部隐藏（「+N」由容器保底显示）。 */
    fun visibleAndHidden(total: Int, capacity: Int): Capacity {
        if (total <= capacity) return Capacity(total, 0)
        val visible = (capacity - 1).coerceAtLeast(0)
        return Capacity(visible, total - visible)
    }
}

/** 定时跨度可能跨跳日或在午夜附近回拨，按偏移连续的瞬时段转换民用日期。 */
private fun displayDateRanges(span: TimeSpan, zone: ZoneId): Sequence<DateRange> = sequence {
    when (span) {
        is DateRange -> yield(span)
        is InstantRange -> {
            var start = span.start
            while (start < span.endExcl) {
                val nextTransition = zone.rules.nextTransition(start)?.instant
                val end = minOf(span.endExcl, nextTransition ?: span.endExcl)
                yield(DateRange(start.atZone(zone).toLocalDate(), end.minusNanos(1).atZone(zone).toLocalDate().plusDays(1)))
                start = end
            }
        }
    }
}

private fun <T> consecutiveRuns(sorted: List<T>, day: (T) -> LocalDate): List<Pair<T, T>> = buildList {
    var start = 0
    for (i in sorted.indices) {
        if (i == sorted.lastIndex || day(sorted[i + 1]) != day(sorted[i]).plusDays(1)) {
            add(sorted[start] to sorted[i])
            start = i + 1
        }
    }
}

private val calendarEntryOrder = occurrenceEntryOrder(endDescending = true)

internal fun occurrenceEntryOrder(endDescending: Boolean): Comparator<DayEntryV2> = Comparator { a, b ->
    val first = a.occurrence.span
    val second = b.occurrence.span
    val spanOrder = when (first) {
        is DateRange -> if (second is DateRange) {
            compareEndpoints(first.start, first.endExcl, second.start, second.endExcl, endDescending)
        } else -1
        is InstantRange -> if (second is InstantRange) {
            compareEndpoints(first.start, first.endExcl, second.start, second.endExcl, endDescending)
        } else 1
    }
    if (spanOrder != 0) spanOrder else OccurrenceIdOrder.compare(a.occurrence.id, b.occurrence.id)
}

private fun <T : Comparable<T>> compareEndpoints(
    start: T, end: T, otherStart: T, otherEnd: T, endDescending: Boolean,
): Int {
    val starts = start.compareTo(otherStart)
    if (starts != 0) return starts
    return if (endDescending) otherEnd.compareTo(end) else end.compareTo(otherEnd)
}

data class PlacedBlockV2(val block: WeekBlockV2, val height: Float, val top: Float)

/** 周行按高度裁剪后的结果（单位为像素）。 */
data class WeekFitV2(
    val placed: List<PlacedBlockV2>,
    val hiddenByColumn: List<Int>,
    val chipAreaHeight: Float,
    val overflowTops: List<Float?>,
)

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
    blocks: Collection<WeekBlockV2>,
    heights: List<Float>,
    maxChipArea: Float,
    gap: Float,
    overflowHeight: Float,
): WeekFitV2 {
    val items = blocks.toList()
    val fit = fitWeekColumns(items.map { it.firstCol until it.endColExclusive }, heights, maxChipArea, gap, overflowHeight)
    return WeekFitV2(
        snapshotList(fit.placed.map { (index, top) -> PlacedBlockV2(items[index], heights[index], top) }),
        fit.hiddenByColumn, fit.chipAreaHeight, fit.overflowTops,
    )
}

private data class WeekColumnFit(
    val placed: List<Pair<Int, Float>>,
    val hiddenByColumn: List<Int>,
    val chipAreaHeight: Float,
    val overflowTops: List<Float?>,
)

private fun fitWeekColumns(
    columns: List<IntRange>,
    heights: List<Float>,
    maxChipArea: Float,
    gap: Float,
    overflowHeight: Float,
): WeekColumnFit {
    require(columns.size == heights.size) { "色块数量与高度数量不一致" }
    // hasLater[i]：第 i 个色块覆盖的列之后还有色块（这一列可能溢出，需要给「+N」留位置）。
    val seenLater = BooleanArray(7)
    val hasLater = BooleanArray(columns.size)
    for (i in columns.indices.reversed()) {
        hasLater[i] = columns[i].any { seenLater[it] }
        for (col in columns[i]) seenLater[col] = true
    }
    // reserveColumns 为 null 时不预留（全部放得下就没有「+N」）；否则只给这些列里后面还有色块的色块预留。
    fun run(reserveColumns: BooleanArray?): WeekColumnFit {
        val bottom = FloatArray(7) // 各列下一个色块的顶部（已含上一个色块之后的间距）
        val closed = BooleanArray(7) // 该列已溢出：之后的色块一律隐藏
        val hidden = IntArray(7)
        val placed = ArrayList<Pair<Int, Float>>(columns.size)
        for (i in columns.indices) {
            val height = heights[i]
            val cols = columns[i]
            val top = cols.maxOf { bottom[it] }
            val reserve = if (hasLater[i] && reserveColumns != null && cols.any { reserveColumns[it] }) gap + overflowHeight else 0f
            if (cols.any { closed[it] } || top + height + reserve > maxChipArea + 0.01f) {
                for (col in cols) {
                    hidden[col]++
                    closed[col] = true
                }
                continue
            }
            placed += i to top
            for (col in cols) bottom[col] = top + height + gap
        }
        val overflowTops = (0 until 7).map { col -> if (hidden[col] > 0) bottom[col] else null }
        val areaHeight = (0 until 7).maxOf { col ->
            if (hidden[col] > 0) bottom[col] + overflowHeight else (bottom[col] - gap).coerceAtLeast(0f)
        }
        return WeekColumnFit(placed, snapshotList(hidden.toList()), areaHeight, snapshotList(overflowTops))
    }
    // 先不预留地放一遍：全部放得下就直接出结果（不为「+N」牺牲本可显示的色块）；
    // 有列溢出时，只给这些列预留「+N」的位置再放一遍——最后一个色块给「+N」让位。
    val plain = run(reserveColumns = null)
    val overflow = BooleanArray(7) { plain.hiddenByColumn[it] > 0 }
    return if (overflow.any { it }) run(overflow) else plain
}

/**
 * 把可用高度平均分给各周行（月视图严格一屏、不滚动）：每周高度相同，与日程多少无关，
 * 放不下的日程由 [fitWeekBlocks] 折算成「+N」。各行之和恰为 [available]。
 */
fun equalRowHeights(rows: Int, available: Float): FloatArray = FloatArray(rows) { available / rows }

/** 按日分组后的清单（列表视图）。 */
data class AgendaGroupV2(val date: LocalDate, val entries: List<DayEntryV2>)

/** 列表分组：只保留有日程的日期，按日期升序。 */
fun agendaGroups(entries: Collection<DayEntryV2>): List<AgendaGroupV2> =
    snapshotList(entries.groupBy { it.day }.toSortedMap().map { (date, daily) ->
        AgendaGroupV2(date, snapshotList(daily.distinctBy { it.occurrence.id }.sortedWith(calendarEntryOrder)))
    })
