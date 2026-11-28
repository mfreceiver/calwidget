package cn.vectory.calwidget.ui.calendar

import java.time.DayOfWeek
import java.time.LocalDate
import java.time.YearMonth
import java.time.temporal.ChronoUnit
import java.time.temporal.TemporalAdjusters

/**
 * 视图切换以选中日为锚点（docs/REQUIREMENTS.md §3.1）：切到 [mode] 后新视图首页的首日，
 * 也就是 [CalendarUiState.anchorDate] 的新值——首页必然包含 [selected]。
 * 月视图为选中日当月 1 日；周视图为它所在周的周首日（周一或周日）；
 * 三日视图以它为首日；单日视图即它本身。
 */
internal fun pageStartFor(mode: CalendarViewMode, selected: LocalDate, weekStart: DayOfWeek): LocalDate = when (mode) {
    CalendarViewMode.MONTH -> selected.withDayOfMonth(1)
    CalendarViewMode.WEEK -> selected.with(TemporalAdjusters.previousOrSame(weekStart))
    CalendarViewMode.THREE_DAY, CalendarViewMode.DAY -> selected
}

/**
 * [mode] 能翻到的日期范围：月视图为可翻页的月份（2024-01 至 2063-12）；
 * 时间轴视图自 [PagerEpoch.DATE] 起共 [PagerEpoch.TIMELINE_PAGES] 天（周视图按周首日对齐，首页可能更早）。
 * 范围外的选中日切换时夹到范围内最近的日期，保证新视图首屏与标题一致。
 */
internal fun pageableRange(mode: CalendarViewMode, weekStart: DayOfWeek): ClosedRange<LocalDate> = when (mode) {
    CalendarViewMode.MONTH ->
        PagerEpoch.DATE..YearMonth.from(PagerEpoch.monthFor(PagerEpoch.MONTH_PAGES - 1)).atEndOfMonth()
    else -> {
        val paging = TimelinePaging.of(mode, PagerEpoch.DATE, weekStart)
        paging.dateFor(0)..paging.dateFor(paging.pageCount - 1).plusDays((paging.days - 1).toLong())
    }
}

/**
 * 时间轴分页（纯函数，[TimelinePager] 与 JVM 单测共用）：每页 [days] 天，第 0 页的首日是 [epoch]。
 * 周视图的 epoch 对齐周首日；三日视图由锚点反推 epoch，使锚点恰好落在页首；单日视图逐日。
 */
internal class TimelinePaging(private val epoch: LocalDate, val days: Int) {
    /** 页数：恰好覆盖 [PagerEpoch.TIMELINE_PAGES] 天。 */
    val pageCount: Int = (PagerEpoch.TIMELINE_PAGES + days - 1) / days

    /** [date] 所在页的页码；超出时间轴范围时取首尾页。 */
    fun pageFor(date: LocalDate): Int =
        Math.floorDiv(ChronoUnit.DAYS.between(epoch, date), days.toLong())
            .coerceIn(0L, pageCount - 1L)
            .toInt()

    /** 第 [page] 页的首日。 */
    fun dateFor(page: Int): LocalDate = epoch.plusDays(page.toLong() * days)

    /** [date] 所在页的首日。 */
    fun startOf(date: LocalDate): LocalDate = dateFor(pageFor(date))

    companion object {
        /** 按当前锚点确定分页边界；锚点只在重建 Pager（切换视图 / 改周首日）时参与，翻页不改变边界。 */
        fun of(mode: CalendarViewMode, anchor: LocalDate, weekStart: DayOfWeek): TimelinePaging {
            val days = mode.days.coerceAtLeast(1)
            val epoch = when (mode) {
                CalendarViewMode.WEEK -> PagerEpoch.DATE.with(TemporalAdjusters.previousOrSame(weekStart))
                CalendarViewMode.THREE_DAY -> PagerEpoch.DATE.plusDays(
                    Math.floorMod(ChronoUnit.DAYS.between(PagerEpoch.DATE, anchor), days.toLong()),
                )
                else -> PagerEpoch.DATE
            }
            return TimelinePaging(epoch, days)
        }
    }
}
