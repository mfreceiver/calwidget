package cn.vectory.calwidget.core.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CalendarColorTest {
    @Test
    fun `存储格式按 AARRGGBB 解析 6 位补全不透明 alpha`() {
        assertEquals(0xFF2F6BFFL, CalendarColor.parseArgb("#2F6BFF"))
        assertEquals(0xFF2F6BFFL, CalendarColor.parseArgb(" 2f6bff "))
        assertEquals(0x802F6BFFL, CalendarColor.parseArgb("#802F6BFF"))
        assertEquals(0x802F6BFFL, CalendarColor.parseArgb("802F6BFF"))
    }

    @Test
    fun `非法存储值回落到默认色`() {
        assertEquals(CalendarColor.DEFAULT_ARGB, CalendarColor.parseArgb(null))
        assertEquals(CalendarColor.DEFAULT_ARGB, CalendarColor.parseArgb(""))
        assertEquals(CalendarColor.DEFAULT_ARGB, CalendarColor.parseArgb("#FFF"))
        assertEquals(CalendarColor.DEFAULT_ARGB, CalendarColor.parseArgb("#GG0000"))
        assertEquals(CalendarColor.DEFAULT_ARGB, CalendarColor.parseArgb("blue"))
        assertEquals(CalendarColor.DEFAULT_ARGB, CalendarColor.parseArgb("GG0000"))
        assertEquals(CalendarColor.DEFAULT_HEX, "#2F6BFF")
    }

    @Test
    fun `CalDAV 颜色归一化为不透明的大写 RRGGBB`() {
        assertEquals("#2F6BFF", CalendarColor.fromCalDav("#2f6bff"))
        assertEquals("#2F6BFF", CalendarColor.fromCalDav("2F6BFF"))
        // RFC 7986 的 8 位写法 alpha 在末尾：一律丢弃，只保留 RGB。
        assertEquals("#802F6B", CalendarColor.fromCalDav("#802F6BFF"))
        assertEquals("#2F6BFF", CalendarColor.fromCalDav("#2F6BFF80"))
        assertEquals("#2F6BFF", CalendarColor.fromCalDav("2f6bff80"))
        // 3 / 4 位缩写展开。
        assertEquals("#FF00AA", CalendarColor.fromCalDav("#F0A"))
        assertEquals("#FF00AA", CalendarColor.fromCalDav("#F0A0"))
    }

    @Test
    fun `无法解析的 CalDAV 颜色返回 null`() {
        assertNull(CalendarColor.fromCalDav(null))
        assertNull(CalendarColor.fromCalDav(""))
        assertNull(CalendarColor.fromCalDav("#FF"))
        assertNull(CalendarColor.fromCalDav("#12345"))
        assertNull(CalendarColor.fromCalDav("#1234567"))
        assertNull(CalendarColor.fromCalDav("#1234567"))
        assertNull(CalendarColor.fromCalDav("#123456789"))
        assertNull(CalendarColor.fromCalDav("not-a-color"))
    }

    @Test
    fun `转换结果可被存储解析器读回同一颜色且幂等`() {
        assertEquals(0xFF2F6BFFL, CalendarColor.parseArgb(CalendarColor.fromCalDav("#2F6BFF80")))
        assertEquals(0xFF2F6BFFL, CalendarColor.parseArgb(CalendarColor.fromCalDav("#2F6BFFFF")))
        assertEquals(CalendarColor.fromCalDav("#2f6bff80"), CalendarColor.fromCalDav(CalendarColor.fromCalDav("#2f6bff80")))
        assertEquals("#2F6BFF", CalendarColor.formatHex(0x802F6BFFL))
    }
}
