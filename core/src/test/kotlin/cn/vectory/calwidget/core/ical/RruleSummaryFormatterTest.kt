package cn.vectory.calwidget.core.ical

import cn.vectory.calwidget.core.ical.Fixtures.SH
import cn.vectory.calwidget.core.ical.Fixtures.UTC
import org.junit.Assert.assertEquals
import org.junit.Test

class RruleSummaryFormatterTest {
    private fun s(rrule: String, allDay: Boolean = false, zone: java.time.ZoneId = UTC) = RruleSummaryFormatter.summarize(rrule, allDay, zone)

    @Test
    fun `presets`() {
        assertEquals("每天", s("FREQ=DAILY"))
        assertEquals("每 3 天", s("FREQ=DAILY;INTERVAL=3"))
        assertEquals("每周（周一、周三）", s("FREQ=WEEKLY;BYDAY=WE,MO;WKST=MO"))
        assertEquals("每周（周一、周二、周三、周四、周五、周六、周日）", s("FREQ=WEEKLY;BYDAY=MO,TU,WE,TH,FR,SA,SU;WKST=MO"))
        assertEquals("每 2 周（周五）", s("FREQ=WEEKLY;INTERVAL=2;BYDAY=FR;WKST=MO"))
        assertEquals("每月", s("FREQ=MONTHLY"))
        assertEquals("每 6 月", s("FREQ=MONTHLY;INTERVAL=6"))
        assertEquals("每年", s("FREQ=YEARLY"))
        assertEquals("每 2 年", s("FREQ=YEARLY;INTERVAL=2"))
        // 大小写与空白
        assertEquals("每天", s(" freq=daily "))
    }

    @Test
    fun `count and until suffixes`() {
        assertEquals("每天，共 10 次", s("FREQ=DAILY;COUNT=10"))
        assertEquals("每周（周二），共 1 次", s("FREQ=WEEKLY;BYDAY=TU;WKST=MO;COUNT=1"))
        assertEquals("每天，直到 2026年12月31日", s("FREQ=DAILY;UNTIL=20261231", allDay = true))
        // DATE-TIME 形态 UNTIL 按 systemZone 取日期：2026-12-31T18:30:00Z 在上海已是 2027-01-01
        assertEquals("每周（周一），直到 2027年1月1日", s("FREQ=WEEKLY;BYDAY=MO;WKST=MO;UNTIL=20261231T183000Z", zone = SH))
        assertEquals("每周（周一），直到 2026年12月31日", s("FREQ=WEEKLY;BYDAY=MO;WKST=MO;UNTIL=20261231T183000Z", zone = UTC))
        assertEquals("每月，直到 2026年3月31日", s("FREQ=MONTHLY;UNTIL=20260331T235959Z", zone = UTC))
    }

    @Test
    fun `custom rules`() {
        val custom = "自定义（保留原规则）"
        assertEquals(custom, s("FREQ=MONTHLY;BYDAY=2TU"))
        assertEquals(custom, s("FREQ=MONTHLY;BYDAY=-1FR"))
        assertEquals(custom, s("FREQ=YEARLY;BYMONTH=11;BYDAY=4TH"))
        assertEquals(custom, s("FREQ=YEARLY;BYYEARDAY=1,-1"))
        assertEquals(custom, s("FREQ=MONTHLY;BYDAY=MO,TU,WE,TH,FR;BYSETPOS=1"))
        assertEquals(custom, s("FREQ=WEEKLY;BYDAY=MO,TU;WKST=SU"))
        assertEquals(custom, s("FREQ=WEEKLY;BYDAY=MO;BYHOUR=9"))
        assertEquals(custom, s("FREQ=HOURLY"))
        assertEquals(custom, s("FREQ=SECONDLY;COUNT=5"))
        assertEquals(custom, s("FREQ=DAILY;INTERVAL=2;BYMONTHDAY=1"))
        assertEquals(custom, s("FREQ=MONTHLY;BYDAY=MO"))
        assertEquals(custom, s("FREQ=WEEKLY"))
        assertEquals(custom, s("garbage"))
        assertEquals(custom, s("FREQ=DAILY;COUNT=0"))
    }

    @Test
    fun `blank`() {
        assertEquals("", s(""))
        assertEquals("", s("   "))
    }
}
