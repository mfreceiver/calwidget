package cn.vectory.calwidget.core.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime

class QuickTimeInputParserTest {
    private val zone: ZoneId = ZoneId.of("Asia/Shanghai")

    @Test
    fun `未编辑时显示预填时间`() {
        val p = QuickTimeInputParser(prefilled = java.time.LocalTime.of(9, 30))
        assertEquals("09:30", p.displayText)
        assertTrue(p.confirm() is QuickTimeInputParser.Confirm.Ok)
    }

    @Test
    fun `第一次按键清空预填并只保留该位`() {
        val p = QuickTimeInputParser(java.time.LocalTime.of(9, 30)).onDigit(1)
        assertEquals("1", p.displayText)
    }

    @Test
    fun `合法输入 0930 得到 09点30分`() {
        val p = QuickTimeInputParser(java.time.LocalTime.of(9, 30)).onDigit(0).onDigit(9).onDigit(3).onDigit(0)
        assertEquals("0930", p.buffer)
        assertEquals("09:30", p.displayText)
        val ok = p.confirm() as QuickTimeInputParser.Confirm.Ok
        assertEquals(java.time.LocalTime.of(9, 30), ok.time)
    }

    @Test
    fun `第二位在首位为2时不得超过3`() {
        val p = QuickTimeInputParser(java.time.LocalTime.of(9, 30)).onDigit(2).onDigit(4)
        assertEquals("2", p.displayText)
    }

    @Test
    fun `第三位分钟十位必须为0到5`() {
        val p = QuickTimeInputParser(java.time.LocalTime.of(9, 30)).onDigit(1).onDigit(2).onDigit(6)
        assertEquals("12", p.displayText)
    }

    @Test
    fun `退格与清空`() {
        var p = QuickTimeInputParser(java.time.LocalTime.of(9, 30)).onDigit(1).onDigit(2).onDigit(3).onDigit(4)
        p = p.onBackspace()
        assertEquals("12:3", p.displayText)
        p = p.onClear()
        assertEquals("09:30", p.displayText)
        assertFalse(p.editing)
    }

    @Test
    fun `清空后确定被拒绝并提示四位时间`() {
        val p = QuickTimeInputParser(java.time.LocalTime.of(9, 30)).onClear().onDigit(9)
        val r = p.confirm()
        assertTrue(r is QuickTimeInputParser.Confirm.Incomplete)
        assertEquals("请输入 4 位时间，如 0930", (r as QuickTimeInputParser.Confirm.Incomplete).message)
    }

    @Test
    fun `一到三位数字确定时一律拒绝`() {
        for (keys in listOf("1", "12", "123")) {
            var p = QuickTimeInputParser(java.time.LocalTime.of(9, 30))
            for (k in keys) p = p.onDigitKey(k)
            assertTrue(keys, p.confirm() is QuickTimeInputParser.Confirm.Incomplete)
        }
    }

    @Test
    fun `一位数小时自动补零`() {
        val p = QuickTimeInputParser(java.time.LocalTime.of(14, 30)).onDigit(9).onDigit(3).onDigit(0)
        assertEquals("0930", p.buffer)
        assertEquals("09:30", p.displayText)
        assertEquals(java.time.LocalTime.of(9, 30), (p.confirm() as QuickTimeInputParser.Confirm.Ok).time)
        // 自动补零后分钟十位仍受 0..5 约束
        val q = QuickTimeInputParser(java.time.LocalTime.of(14, 30)).onDigit(9).onDigit(6)
        assertEquals("09", q.buffer)
    }

    @Test
    fun `无效按键被忽略且预填保持`() {
        val base = QuickTimeInputParser(java.time.LocalTime.of(9, 30))
        assertEquals("2", base.onDigit(2).onDigit(4).buffer)
        assertEquals("12", base.onDigit(1).onDigit(2).onDigit(6).buffer)
        // 非数字字符同样忽略
        assertEquals(base, base.onDigitKey('x'))
    }

    @Test
    fun `输满四位后多余按键被忽略`() {
        val p = QuickTimeInputParser(java.time.LocalTime.of(9, 30)).onDigit(0).onDigit(9).onDigit(3).onDigit(0).onDigit(5)
        assertEquals("09:30", p.displayText)
    }
}

class QuickCreateDefaultsTest {
    private val zone: ZoneId = ZoneId.of("Asia/Shanghai")
    private fun at(h: Int, m: Int): ZonedDateTime = ZonedDateTime.of(2026, 11, 27, h, m, 0, 0, zone)

    @Test
    fun `从加号进入取下一个半点`() {
        assertEquals(at(14, 30), QuickCreateDefaults.nextStartTime(at(14, 12)))
        assertEquals(at(15, 0), QuickCreateDefaults.nextStartTime(at(14, 40)))
        assertEquals(at(14, 0), QuickCreateDefaults.nextStartTime(at(14, 0)))
        assertEquals(at(14, 30), QuickCreateDefaults.nextStartTime(at(14, 30)))
    }

    @Test
    fun `23点30分之后顺延到次日9点`() {
        assertEquals(at(23, 30).plusDays(1).withHour(9).withMinute(0), QuickCreateDefaults.nextStartTime(at(23, 30)))
        assertEquals(at(23, 59).plusDays(1).withHour(9).withMinute(0), QuickCreateDefaults.nextStartTime(at(23, 59)))
    }

    @Test
    fun `跨午夜提示`() {
        assertNull(QuickCreateDefaults.crossingMidnightLabel(at(14, 0), at(15, 0)))
        assertEquals("次日 01:00 结束", QuickCreateDefaults.crossingMidnightLabel(at(23, 0), at(23, 0).plusHours(2)))
        assertEquals("11月29日 01:00 结束", QuickCreateDefaults.crossingMidnightLabel(at(23, 0), at(23, 0).plusDays(1).plusHours(2)))
    }

    @Test
    fun `周几标签`() {
        assertEquals("周一", QuickCreateDefaults.weekdayLabel(java.time.DayOfWeek.MONDAY))
        assertEquals("周日", QuickCreateDefaults.weekdayLabel(java.time.DayOfWeek.SUNDAY))
    }

    @Test
    fun `全天档位天数`() {
        assertEquals(3, AllDayDurationOption.entries.size)
        assertEquals(1, AllDayDurationOption.DEFAULT.days)
        assertEquals(5, QuickDurationOption.entries.size)
    }
}

class MonthGridTest {
    @Test
    fun `2026年11月周一起始为六周且首日落在周日列`() {
        val cells = MonthGrid.cells(java.time.YearMonth.of(2026, 11))
        assertEquals(6, cells.size)
        assertEquals(LocalDate.of(2026, 10, 26), cells[0][0])
        assertEquals(LocalDate.of(2026, 11, 1), cells[0][6])
        assertEquals(LocalDate.of(2026, 11, 30), cells[5][0])
        assertEquals(LocalDate.of(2026, 12, 6), cells[5][6])
    }

    @Test
    fun `周日起始时表头为周日到周六`() {
        assertEquals(listOf("周日", "周一", "周二", "周三", "周四", "周五", "周六"), MonthGrid.weekdayHeaders(java.time.DayOfWeek.SUNDAY))
    }

    @Test
    fun `2026年2月周日起始需五周`() {
        val cells = MonthGrid.cells(java.time.YearMonth.of(2026, 2))
        assertEquals(5, cells.size)
        assertEquals(LocalDate.of(2026, 1, 26), cells[0][0])
        assertEquals(LocalDate.of(2026, 2, 16), cells[3][0])
        assertEquals(LocalDate.of(2026, 3, 1), cells[4][6])
    }

    @Test
    fun `2026年2月周日起始恰好四周`() {
        val cells = MonthGrid.cells(java.time.YearMonth.of(2026, 2), java.time.DayOfWeek.SUNDAY)
        assertEquals(4, cells.size)
        assertEquals(LocalDate.of(2026, 2, 1), cells[0][0])
        assertEquals(LocalDate.of(2026, 2, 28), cells[3][6])
    }

    @Test
    fun `需要六周的月份`() {
        val cells = MonthGrid.cells(java.time.YearMonth.of(2026, 8))
        assertEquals(6, cells.size)
    }
}

class LunarLabelsTest {
    @Test
    fun `初一显示月名且闰月带闰字`() {
        assertEquals("冬月", LunarLabels.dayLabel(11, false, 1))
        assertEquals("闰二月", LunarLabels.dayLabel(2, true, 1))
        assertEquals("腊月", LunarLabels.dayLabel(12, false, 1))
        assertEquals("正月", LunarLabels.dayLabel(1, false, 1))
    }

    @Test
    fun `非初一显示日名`() {
        assertEquals("初二", LunarLabels.dayLabel(1, false, 2))
        assertEquals("十五", LunarLabels.dayLabel(8, false, 15))
        assertEquals("廿一", LunarLabels.dayLabel(1, false, 21))
        assertEquals("三十", LunarLabels.dayLabel(1, false, 30))
    }

    @Test(expected = IllegalArgumentException::class)
    fun `非法农历日被拒绝`() {
        LunarLabels.dayLabel(1, false, 31)
    }

    @Test
    fun `完整农历月日保留月份与初一及闰月前缀`() {
        assertEquals("十月二十", LunarLabels.monthDayLabel(10, false, 20))
        assertEquals("冬月初一", LunarLabels.monthDayLabel(11, false, 1))
        assertEquals("闰二月初三", LunarLabels.monthDayLabel(2, true, 3))
        assertEquals("腊月三十", LunarLabels.monthDayLabel(12, false, 30))
    }
}
