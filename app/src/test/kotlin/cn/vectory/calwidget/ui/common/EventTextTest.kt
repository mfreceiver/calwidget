package cn.vectory.calwidget.ui.common

import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId

class EventTextTest {
    private val zone: ZoneId = ZoneId.of("Asia/Shanghai")

    @Test
    fun `时间格式为两位小时与分钟`() {
        val instant = LocalDate.of(2026, 1, 5).atTime(9, 5).atZone(zone).toInstant()
        assertEquals("09:05", EventText.time(instant, zone))
        assertEquals("14:30", EventText.time(LocalTime.of(14, 30)))
    }

    @Test
    fun `星期标签为周一到周日`() {
        assertEquals("周一", EventText.weekday(LocalDate.of(2026, 1, 5)))
        assertEquals("周日", EventText.weekday(LocalDate.of(2026, 1, 11)))
        assertEquals("周三", EventText.weekday(LocalDate.of(2026, 1, 7)))
    }

    @Test
    fun `上次同步文本区分尚未同步 当天 昨天与更早`() {
        val now = LocalDate.of(2026, 1, 5).atTime(12, 0).atZone(zone).toInstant().toEpochMilli()
        assertEquals("尚未同步", EventText.lastSyncText(null, zone, now))
        assertEquals("上次同步 08:15", EventText.lastSyncText(LocalDate.of(2026, 1, 5).atTime(8, 15).atZone(zone).toInstant().toEpochMilli(), zone, now))
        assertEquals("昨天 23:00 同步", EventText.lastSyncText(LocalDate.of(2026, 1, 4).atTime(23, 0).atZone(zone).toInstant().toEpochMilli(), zone, now))
        assertEquals("1月2日 10:30 同步", EventText.lastSyncText(LocalDate.of(2026, 1, 2).atTime(10, 30).atZone(zone).toInstant().toEpochMilli(), zone, now))
    }

    @Test
    fun `颜色解析支持 6 位与 8 位十六进制`() {
        assertEquals(0xFF2F6BFF, CalendarColors.parseArgb("#2F6BFF"))
        assertEquals(0xFF2F6BFF, CalendarColors.parseArgb("#FF2F6BFF"))
        assertEquals(CalendarColors.DEFAULT_ARGB, CalendarColors.parseArgb("blue"))
        assertEquals(CalendarColors.DEFAULT_ARGB, CalendarColors.parseArgb(null))
        assertEquals(0xFF2F6BFF, CalendarColors.parseArgb("#2f6bff"))
    }
}
