package cn.vectory.calwidget.core.domain

import java.time.DayOfWeek
import java.time.LocalDate
import java.time.YearMonth

/** 月视图 7 列网格：以 [weekStart] 开始，行数按需要（4–6 行）。 */
object MonthGrid {
    /** 行数为恰好覆盖当月所需的 4–6 周。 */
    fun cells(month: YearMonth, weekStart: DayOfWeek = DayOfWeek.MONDAY): List<List<LocalDate>> {
        val first = month.atDay(1)
        val offset = (first.dayOfWeek.value - weekStart.value + 7) % 7
        val gridStart = first.minusDays(offset.toLong())
        val total = month.lengthOfMonth() + offset
        val weeks = (total + 6) / 7
        return (0 until weeks).map { w -> (0 until 7).map { d -> gridStart.plusDays((w * 7 + d).toLong()) } }
    }

    /** 标题行周几短名。 */
    fun weekdayHeaders(weekStart: DayOfWeek): List<String> = (0 until 7).map { i ->
        QuickCreateDefaults.weekdayLabel(weekStart.plus(i.toLong()))
    }

    private val WEEKDAY_CHARS: List<String> = listOf("一", "二", "三", "四", "五", "六", "日")

    /** 月视图表头的完整星期名（星期一…星期日）。 */
    fun fullWeekdayHeaders(weekStart: DayOfWeek): List<String> = (0 until 7).map { i ->
        "星期" + WEEKDAY_CHARS[weekStart.plus(i.toLong()).value - 1]
    }
}

/** 农历文本规则（docs/DESIGN.md §7.1）；`android.icu` 的 ChineseCalendar 取数在 app 层完成。 */
object LunarLabels {
    val MONTH_NAMES: List<String> = listOf("正月", "二月", "三月", "四月", "五月", "六月", "七月", "八月", "九月", "十月", "冬月", "腊月")
    private val DAY_NAMES: List<String> = listOf(
        "初一", "初二", "初三", "初四", "初五", "初六", "初七", "初八", "初九", "初十",
        "十一", "十二", "十三", "十四", "十五", "十六", "十七", "十八", "十九", "二十",
        "廿一", "廿二", "廿三", "廿四", "廿五", "廿六", "廿七", "廿八", "廿九", "三十",
    )

    /**
     * @param month 农历月份 1..12
     * @param isLeapMonth 是否闰月
     * @param day 农历日 1..30
     */
    fun dayLabel(month: Int, isLeapMonth: Boolean, day: Int): String {
        require(month in 1..12) { "农历月份须在 1..12: $month" }
        require(day in 1..30) { "农历日须在 1..30: $day" }
        if (day == 1) return (if (isLeapMonth) "闰" else "") + MONTH_NAMES[month - 1]
        return DAY_NAMES[day - 1]
    }

    /** 完整农历月日（如「十月二十」「冬月初一」「闰二月初三」），用于列表日期组头。 */
    fun monthDayLabel(month: Int, isLeapMonth: Boolean, day: Int): String {
        require(month in 1..12) { "农历月份须在 1..12: $month" }
        require(day in 1..30) { "农历日须在 1..30: $day" }
        val monthPrefix = (if (isLeapMonth) "闰" else "") + MONTH_NAMES[month - 1]
        return monthPrefix + DAY_NAMES[day - 1]
    }
}
