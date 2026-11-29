package cn.vectory.calwidget.core.domain

import java.time.LocalDate

/**
 * 列表视图的加载窗口（docs/DESIGN.md §7.1）：自定位目标向前后各取一段，滚动到边缘时按 28 天扩展，
 * 总长不超过 85 天（超出部分从远端裁掉，可见区域始终在窗口内）。
 */
object AgendaWindow {
    const val INITIAL_BEFORE_DAYS = 14L
    const val INITIAL_AFTER_DAYS = 15L
    const val STEP_DAYS = 28L
    const val MAX_DAYS = 85L

    /** 首窗 [target − 14, target + 15]，两端夹到 [bounds] 内。 */
    fun initial(target: LocalDate, bounds: DateWindow): DateWindow {
        val start = target.minusDays(INITIAL_BEFORE_DAYS).let { if (it.isBefore(bounds.start)) bounds.start else it }
        val end = target.plusDays(INITIAL_AFTER_DAYS).let { if (it.isAfter(bounds.end)) bounds.end else it }
        return DateWindow(start, end)
    }

    /** 向过去或未来扩展 28 天，超过 [MAX_DAYS] 时从远端裁掉；已到 [bounds] 边界时原样返回。 */
    fun shift(window: DateWindow, towardFuture: Boolean, bounds: DateWindow): DateWindow {
        if (towardFuture) {
            if (!window.end.isBefore(bounds.end)) return window
            val end = window.end.plusDays(STEP_DAYS).let { if (it.isAfter(bounds.end)) bounds.end else it }
            val start = maxOf(window.start, end.minusDays(MAX_DAYS - 1))
            return DateWindow(start, end)
        }
        if (!window.start.isAfter(bounds.start)) return window
        val start = window.start.minusDays(STEP_DAYS).let { if (it.isBefore(bounds.start)) bounds.start else it }
        val end = minOf(window.end, start.plusDays(MAX_DAYS - 1))
        return DateWindow(start, end)
    }
}
