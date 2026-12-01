package cn.vectory.calwidget.ui.calendar

import java.time.DayOfWeek
import java.time.LocalDate
import java.time.YearMonth
import java.time.temporal.ChronoUnit
import java.time.temporal.TemporalAdjusters

/**
 * 翻页基准：周视图每次翻一周，月视图每次翻一个月；列表视图不翻页，但可定位的日期范围与周视图相同（docs/DESIGN.md §7.1）。
 */
internal object PagerEpoch {
    val DATE: LocalDate = LocalDate.of(2024, 1, 1)

    /** 周视图可翻页的天数（40 年）。 */
    const val DAYS = 366 * 40
    const val MONTH_PAGES = 12 * 40

    fun pageForMonth(firstDay: LocalDate): Int = ChronoUnit.MONTHS.between(DATE.withDayOfMonth(1), firstDay.withDayOfMonth(1)).toInt().coerceIn(0, MONTH_PAGES - 1)
    fun monthFor(page: Int): LocalDate = DATE.withDayOfMonth(1).plusMonths(page.toLong())
}

/** 可翻到的月页，不含首末月网格的溢出格。 */
internal val pageableMonths: ClosedRange<YearMonth> =
    YearMonth.from(PagerEpoch.monthFor(0))..YearMonth.from(PagerEpoch.monthFor(PagerEpoch.MONTH_PAGES - 1))

internal class YearPaging(bounds: ClosedRange<YearMonth>) {
    private val firstYear = bounds.start.year
    private val lastYear = bounds.endInclusive.year
    val pageCount: Int = lastYear - firstYear + 1

    fun yearFor(page: Int): Int = firstYear + page
    fun pageFor(year: Int): Int = year.coerceIn(firstYear, lastYear) - firstYear
}

internal data class YearMonthCell(val month: YearMonth, val days: Int, val enabled: Boolean)

internal fun yearMonths(year: Int, bounds: ClosedRange<YearMonth>): List<YearMonthCell> =
    (1..12).map { number ->
        val month = YearMonth.of(year, number)
        YearMonthCell(month, month.lengthOfMonth(), month in bounds)
    }

/**
 * 视图切换以选中日为锚点（docs/REQUIREMENTS.md §3.1）：切到 [mode] 后新视图首屏的锚点，
 * 也就是 [CalendarUiState.anchorDate] 的新值——首屏必然包含 [selected]。
 * 月视图为选中日所在月的 1 日；周视图为它所在周的周首日；列表视图即它本身（定位目标）。
 */
internal fun pageStartFor(mode: CalendarViewMode, selected: LocalDate, weekStart: DayOfWeek): LocalDate = when (mode) {
    CalendarViewMode.MONTH -> selected.withDayOfMonth(1)
    CalendarViewMode.WEEK -> selected.with(TemporalAdjusters.previousOrSame(weekStart))
    CalendarViewMode.LIST -> selected
}

/** [anchorDate] 所在月的网格日期范围（含相邻月溢出格）。 */
internal fun monthGridRange(anchorDate: LocalDate, weekStart: DayOfWeek): ClosedRange<LocalDate> {
    val weeks = cn.vectory.calwidget.core.domain.MonthGrid.cells(YearMonth.from(anchorDate), weekStart)
    return weeks.first().first()..weeks.last().last()
}

/**
 * [mode] 能定位到的日期范围：月视图为可翻页月份的全部网格（2024-01 至 2063-12，首尾网格各溢出几天）；
 * 周视图自 [PagerEpoch.DATE] 所在周起共 [PagerEpoch.DAYS] 天（首页可能更早）；列表与周视图同范围。
 * 范围外的日期切换时夹到范围内最近的日期，保证首屏与标题一致。
 */
internal fun pageableRange(mode: CalendarViewMode, weekStart: DayOfWeek): ClosedRange<LocalDate> = when (mode) {
    CalendarViewMode.MONTH -> {
        val first = monthGridRange(pageableMonths.start.atDay(1), weekStart).start
        val last = monthGridRange(pageableMonths.endInclusive.atDay(1), weekStart).endInclusive
        first..last
    }
    CalendarViewMode.WEEK, CalendarViewMode.LIST -> {
        val paging = WeekPaging.of(weekStart)
        paging.dateFor(0)..paging.dateFor(paging.pageCount - 1).plusDays(6)
    }
}

/** 自 [weekStart] 起的七天。 */
internal fun weekDates(weekStart: LocalDate): List<LocalDate> = List(7) { weekStart.plusDays(it.toLong()) }

/**
 * 周视图分页（纯函数，[WeekPager] 与 JVM 单测共用）：每页 7 天，第 0 页的首日是 [PagerEpoch.DATE] 所在周的周首日。
 * 周日起始时首页自 2023-12-31 起。
 */
internal class WeekPaging(private val epoch: LocalDate) {
    /** 页数：恰好覆盖 [PagerEpoch.DAYS] 天。 */
    val pageCount: Int = (PagerEpoch.DAYS + 6) / 7

    /** [date] 所在页的页码；超出范围时取首尾页。 */
    fun pageFor(date: LocalDate): Int =
        Math.floorDiv(ChronoUnit.DAYS.between(epoch, date), 7L).coerceIn(0L, pageCount - 1L).toInt()

    /** 第 [page] 页的首日。 */
    fun dateFor(page: Int): LocalDate = epoch.plusDays(page.toLong() * 7)

    /** [date] 所在页的首日。 */
    fun startOf(date: LocalDate): LocalDate = dateFor(pageFor(date))

    companion object {
        fun of(weekStart: DayOfWeek): WeekPaging = WeekPaging(PagerEpoch.DATE.with(TemporalAdjusters.previousOrSame(weekStart)))
    }
}
