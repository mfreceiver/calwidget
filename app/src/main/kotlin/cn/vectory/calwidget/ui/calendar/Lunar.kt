package cn.vectory.calwidget.ui.calendar

import android.icu.util.ChineseCalendar
import cn.vectory.calwidget.core.domain.LunarLabels
import java.time.LocalDate
import java.time.ZoneId
import java.util.concurrent.ConcurrentHashMap

/**
 * 农历文本：基于 `android.icu.util.ChineseCalendar`（API 24+），初一显示月份名（正月 / 腊月 / 闰二月），
 * 其余显示初二 … 三十（月、周视图的日期旁）；[monthDayLabel] 输出完整月日（如「十月二十」，列表日期组头）。结果按日期缓存。
 */
object Lunar {
    private data class LunarDate(val month: Int, val isLeap: Boolean, val day: Int)

    private val cache = ConcurrentHashMap<Pair<LocalDate, ZoneId>, LunarDate>()

    private fun resolve(date: LocalDate, zone: ZoneId): LunarDate = cache.getOrPut(date to zone) {
        val cc = ChineseCalendar(android.icu.util.TimeZone.getTimeZone(zone.id))
        cc.setLenient(false)
        cc.setTimeInMillis(date.atStartOfDay(zone).toInstant().toEpochMilli())
        LunarDate(
            month = cc.get(ChineseCalendar.MONTH) + 1,
            isLeap = cc.get(ChineseCalendar.IS_LEAP_MONTH) == 1,
            day = cc.get(ChineseCalendar.DAY_OF_MONTH),
        )
    }

    fun label(date: LocalDate, zone: ZoneId): String =
        resolve(date, zone).let { LunarLabels.dayLabel(it.month, it.isLeap, it.day) }

    /** 完整农历月日（如「十月二十」「冬月初一」「闰二月初三」）。 */
    fun monthDayLabel(date: LocalDate, zone: ZoneId): String =
        resolve(date, zone).let { LunarLabels.monthDayLabel(it.month, it.isLeap, it.day) }
}
