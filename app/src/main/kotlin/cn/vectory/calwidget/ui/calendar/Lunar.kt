package cn.vectory.calwidget.ui.calendar

import android.icu.util.ChineseCalendar
import cn.vectory.calwidget.core.domain.LunarLabels
import java.time.LocalDate
import java.time.ZoneId
import java.util.concurrent.ConcurrentHashMap

/**
 * 农历副标题：基于 `android.icu.util.ChineseCalendar`（API 24+），初一显示月份名（正月 / 腊月 / 闰二月），
 * 其余显示初二 … 三十。结果按日期缓存（月历 42 格、滑动翻月时命中率高）。
 */
object Lunar {
    private val cache = ConcurrentHashMap<Pair<LocalDate, ZoneId>, String>()

    fun label(date: LocalDate, zone: ZoneId): String = cache.getOrPut(date to zone) {
        val cc = ChineseCalendar(android.icu.util.TimeZone.getTimeZone(zone.id))
        cc.setLenient(false)
        cc.setTimeInMillis(date.atStartOfDay(zone).toInstant().toEpochMilli())
        val month: Int = cc.get(ChineseCalendar.MONTH) + 1
        val leap: Boolean = cc.get(ChineseCalendar.IS_LEAP_MONTH) == 1
        val day: Int = cc.get(ChineseCalendar.DAY_OF_MONTH)
        LunarLabels.dayLabel(month, leap, day)
    }

    /** 是否为农历月份名（正月初一 / 腊月初一 / 闰二月初一 显示为月份名）。 */
    fun isMonthName(label: String): Boolean = label.length <= 3 && label.endsWith("月")

    /** 纯 JVM 可测的格式化部分（ICU 不可用于单元测试）。 */
    internal fun format(month: Int, isLeapMonth: Boolean, day: Int): String = LunarLabels.dayLabel(month, isLeapMonth, day)
}
