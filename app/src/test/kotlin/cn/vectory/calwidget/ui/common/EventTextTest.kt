package cn.vectory.calwidget.ui.common

import cn.vectory.calwidget.core.ical.Occurrence
import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.Duration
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
    fun `星期标签为周一到周日且支持单字与ISO周`() {
        assertEquals("周一", EventText.weekday(LocalDate.of(2026, 1, 5)))
        assertEquals("周日", EventText.weekday(LocalDate.of(2026, 1, 11)))
        assertEquals("周三", EventText.weekday(LocalDate.of(2026, 1, 7)))
        assertEquals("一", EventText.weekdayShort(LocalDate.of(2026, 1, 5)))
        assertEquals("六", EventText.weekdayShort(LocalDate.of(2026, 11, 28)))
        assertEquals(48, EventText.isoWeekOfYear(LocalDate.of(2026, 11, 28)))
    }

    @Test
    fun `列表短时间段支持同日 跨日与全天`() {
        val day = LocalDate.of(2026, 11, 28)
        val sameDay = Occurrence(
            start = day.atTime(8, 0).atZone(zone).toInstant(),
            end = day.atTime(9, 30).atZone(zone).toInstant(),
            allDay = false,
            allDayStart = null,
            allDayEndExcl = null,
            zone = zone,
        )
        assertEquals("08:00 – 09:30", EventText.shortRange(sameDay, day, zone))

        val crossDay = Occurrence(
            start = day.atTime(22, 0).atZone(zone).toInstant(),
            end = day.plusDays(1).atTime(1, 0).atZone(zone).toInstant(),
            allDay = false,
            allDayStart = null,
            allDayEndExcl = null,
            zone = zone,
        )
        assertEquals("22:00 – 11月29日 01:00", EventText.shortRange(crossDay, day, zone))

        val allDaySingle = Occurrence(
            start = day.atStartOfDay(zone).toInstant(),
            end = day.plusDays(1).atStartOfDay(zone).toInstant(),
            allDay = true,
            allDayStart = day,
            allDayEndExcl = day.plusDays(1),
            zone = zone,
        )
        assertEquals("全天", EventText.shortRange(allDaySingle, day, zone))

        val allDayMulti = Occurrence(
            start = day.atStartOfDay(zone).toInstant(),
            end = day.plusDays(3).atStartOfDay(zone).toInstant(),
            allDay = true,
            allDayStart = day,
            allDayEndExcl = day.plusDays(3),
            zone = zone,
        )
        assertEquals("全天 · 至11月30日", EventText.shortRange(allDayMulti, day, zone))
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
    fun `颜色解析支持 6 位与 8 位十六进制且非法不崩溃`() {
        assertEquals(0xFF2F6BFF, CalendarColors.parseArgb("#2F6BFF"))
        assertEquals(0xFF2F6BFF, CalendarColors.parseArgb("#FF2F6BFF"))
        assertEquals(CalendarColors.DEFAULT_ARGB, CalendarColors.parseArgb("blue"))
        assertEquals(CalendarColors.DEFAULT_ARGB, CalendarColors.parseArgb("zzzzzz"))
        assertEquals(CalendarColors.DEFAULT_ARGB, CalendarColors.parseArgb(null))
        assertEquals(0xFF2F6BFF, CalendarColors.parseArgb("#2f6bff"))
        assertEquals(androidx.compose.ui.graphics.Color(CalendarColors.DEFAULT_ARGB), CalendarColors.parse("zzzzzz"))
    }

    @Test
    fun `相对提醒文案简洁无冗余后缀`() {
        assertEquals("准时提醒", EventText.relativeTriggerText(Duration.ZERO, relatedStart = true))
        assertEquals("提前 15 分钟", EventText.relativeTriggerText(Duration.ofMinutes(-15), relatedStart = true))
        assertEquals("提前 2 小时", EventText.relativeTriggerText(Duration.ofHours(-2), relatedStart = true))
        assertEquals("提前 1 天", EventText.relativeTriggerText(Duration.ofDays(-1), relatedStart = true))
        assertEquals("开始后 10 分钟", EventText.relativeTriggerText(Duration.ofMinutes(10), relatedStart = true))
        assertEquals("结束前 5 分钟", EventText.relativeTriggerText(Duration.ofMinutes(-5), relatedStart = false))
        assertEquals("结束后 30 分钟", EventText.relativeTriggerText(Duration.ofMinutes(30), relatedStart = false))
    }
}
