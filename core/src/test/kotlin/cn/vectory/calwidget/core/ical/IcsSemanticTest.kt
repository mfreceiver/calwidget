package cn.vectory.calwidget.core.ical

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class IcsSemanticTest {

    private val base = """
        BEGIN:VCALENDAR
        VERSION:2.0
        PRODID:-//Example//Test//EN
        BEGIN:VEVENT
        UID:abc@calwidget
        DTSTAMP:20260101T000000Z
        CREATED:20260101T000000Z
        LAST-MODIFIED:20260101T000000Z
        SEQUENCE:0
        DTSTART:20260105T100000Z
        DTEND:20260105T110000Z
        SUMMARY:周会
        DESCRIPTION:第一行\n第二行
        LOCATION:会议室 A
        BEGIN:VALARM
        ACTION:DISPLAY
        TRIGGER:-PT15M
        DESCRIPTION:提醒
        END:VALARM
        END:VEVENT
        END:VCALENDAR
    """.trimIndent().replace("\n", "\r\n")

    @Test
    fun 忽略时间戳序列与折行差异() {
        val other = """
            BEGIN:VCALENDAR
            VERSION:2.0
            PRODID:-//Another//Server//EN
            BEGIN:VEVENT
            UID:abc@calwidget
            DTSTAMP:20270304T050607Z
            SEQUENCE:7
            X-MOZ-GENERATION:3
            DTSTART:20260105T100000Z
            DTEND:20260105T110000Z
            SUMMARY:周
             会
            DESCRIPTION:第一行\n第二行
            LOCATION:会议室 A
            BEGIN:VALARM
            TRIGGER:-PT15M
            ACTION:DISPLAY
            DESCRIPTION:提醒
            END:VALARM
            END:VEVENT
            END:VCALENDAR
        """.trimIndent()
        assertTrue(IcsSemantic.equal(base, other, "abc@calwidget"))
        assertTrue(IcsSemantic.equal(other, base, "abc@calwidget"))
    }

    @Test
    fun `DURATION 与 DTEND 等价`() {
        val withDuration = base.replace("DTEND:20260105T110000Z", "DURATION:PT1H")
        assertTrue(IcsSemantic.equal(base, withDuration, "abc@calwidget"))
        val wrongDuration = base.replace("DTEND:20260105T110000Z", "DURATION:PT2H")
        assertFalse(IcsSemantic.equal(base, wrongDuration, "abc@calwidget"))
    }

    @Test
    fun `全天事件的 DURATION 与 DTEND 等价`() {
        val allDay = """
            BEGIN:VCALENDAR
            BEGIN:VEVENT
            UID:all@calwidget
            DTSTART;VALUE=DATE:20260105
            DTEND;VALUE=DATE:20260106
            SUMMARY:全天
            END:VEVENT
            END:VCALENDAR
        """.trimIndent()
        val allDayDuration = allDay.replace("DTEND;VALUE=DATE:20260106", "DURATION:P1D")
        assertTrue(IcsSemantic.equal(allDay, allDayDuration, "all@calwidget"))
        // 无 DTEND / DURATION 的全天事件默认持续 1 天，与显式 DURATION:P1D 等价
        val allDayBare = allDay.replace("DTEND;VALUE=DATE:20260106", "")
        assertTrue(IcsSemantic.equal(allDayBare, allDayDuration, "all@calwidget"))
    }

    @Test
    fun `VALUE_DATE 与同日期值等价`() {
        val a = """
            BEGIN:VCALENDAR
            BEGIN:VEVENT
            UID:d@calwidget
            DTSTART;VALUE=DATE:20260105
            DTEND;VALUE=DATE:20260106
            SUMMARY:x
            END:VEVENT
            END:VCALENDAR
        """.trimIndent()
        val b = a.replace("DTSTART;VALUE=DATE:20260105", "DTSTART:20260105").replace("DTEND;VALUE=DATE:20260106", "DTEND:20260106")
        assertTrue(IcsSemantic.equal(a, b, "d@calwidget"))
    }

    @Test
    fun 摘要不同则不等() {
        val other = base.replace("SUMMARY:周会", "SUMMARY:周会（改）")
        assertFalse(IcsSemantic.equal(base, other, "abc@calwidget"))
    }

    @Test
    fun 参数不同则不等() {
        val other = base.replace("DTSTART:20260105T100000Z", "DTSTART;TZID=Asia/Shanghai:20260105T180000")
        assertFalse(IcsSemantic.equal(base, other, "abc@calwidget"))
    }

    @Test
    fun 提醒不同则不等() {
        val other = base.replace("TRIGGER:-PT15M", "TRIGGER:-PT30M")
        assertFalse(IcsSemantic.equal(base, other, "abc@calwidget"))
        val noAlarm = base.replace("BEGIN:VALARM\n", "").replace("ACTION:DISPLAY\r\n", "")
        assertFalse(IcsSemantic.equal(base, noAlarm, "abc@calwidget"))
    }

    @Test
    fun `找不到 UID 或无法解析则为 false`() {
        assertFalse(IcsSemantic.equal(base, base, "other@calwidget"))
        assertFalse(IcsSemantic.equal(base, "not an ics", "abc@calwidget"))
        assertFalse(IcsSemantic.equal("not an ics", base, "abc@calwidget"))
    }

    @Test
    fun 例外实例参与比较() {
        val withException = base.replace("END:VCALENDAR", """
            BEGIN:VEVENT
            UID:abc@calwidget
            RECURRENCE-ID:20260105T100000Z
            DTSTART:20260106T100000Z
            DTEND:20260106T110000Z
            SUMMARY:周会
            END:VEVENT
            END:VCALENDAR
        """.trimIndent())
        // 远端比本地多出一个例外实例 => 不等
        assertFalse(IcsSemantic.equal(base, withException, "abc@calwidget"))
        assertTrue(IcsSemantic.equal(withException, withException.replace("\r\n", "\n"), "abc@calwidget"))
        // 例外的内容不同 => 不等
        val changedException = withException.replace("DTSTART:20260106T100000Z", "DTSTART:20260106T120000Z")
        assertFalse(IcsSemantic.equal(withException, changedException, "abc@calwidget"))
    }
}
