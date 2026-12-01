package cn.vectory.calwidget.ui.settings

import androidx.compose.ui.graphics.toArgb
import cn.vectory.calwidget.core.model.CalendarColor
import cn.vectory.calwidget.ui.common.CalendarColors
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ColorPaletteTest {

    @Test
    fun `解析 RRGGBB 与 AARRGGBB 并忽略大小写与井号`() {
        assertEquals(0xFF2F6BFFL, ColorPalette.parseColor("#2F6BFF"))
        assertEquals(0xFF2F6BFFL, ColorPalette.parseColor("2f6bff"))
        // 8 位写法按存储约定为 AARRGGBB（alpha 在前），与月 / 周网格、提醒通知同一规则；
        // CalDAV 的 #RRGGBBAA 写法在入库前已由 CalendarColor.fromCalDav 归一化为不透明的 #RRGGBB。
        assertEquals(0x802F6BFFL, ColorPalette.parseColor("#802F6BFF"))
        assertEquals(0x2F6BFF80L, ColorPalette.parseColor("#2F6BFF80"))
        assertEquals(0xFF2F6BFFL, ColorPalette.parseColor("#FF2F6BFF"))
        assertEquals(ColorPalette.parseColor("#802F6BFF"), CalendarColors.parseArgb("#802F6BFF"))
    }

    @Test
    fun `非法颜色返回 null`() {
        assertNull(ColorPalette.parseColor(null))
        assertNull(ColorPalette.parseColor(""))
        assertNull(ColorPalette.parseColor("#FFF"))
        assertNull(ColorPalette.parseColor("#GG0000"))
        assertNull(ColorPalette.parseColor("blue"))
        assertNull(ColorPalette.parseColor("+12345"))
        assertNull(ColorPalette.parseColor("１２３４５６"))
    }

    @Test
    fun `设置色块调色板和主日历共享同一有效色`() {
        val samples = listOf(
            Triple("#8018A45C", "#FF0000", 0x8018A45CL),
            Triple("无效", "#18A45C", 0xFF18A45CL),
            Triple(null, "无效", 0xFF2F6BFFL),
        )
        for ((local, remote, expected) in samples) {
            val current = CalendarColor.effectiveHex(local, remote)
            assertEquals(expected, ColorPalette.parseColor(current))
            assertEquals(expected.toInt(), calendarColor(current).toArgb())
            assertEquals(expected.toInt(), CalendarColors.parse(current).toArgb())
        }
    }

    @Test
    fun `formatHex 输出 RRGGBB 并可与 parseColor 往返`() {
        assertEquals("#2F6BFF", ColorPalette.formatHex(0xFF2F6BFFL))
        assertEquals("#2F6BFF", ColorPalette.formatHex(0x002F6BFFL))
        ColorPalette.HEXES.forEach { hex ->
            assertEquals(hex.uppercase(), ColorPalette.formatHex(ColorPalette.parseColor(hex)!!))
        }
    }

    @Test
    fun `色板至少 12 色且互不重复并包含默认色`() {
        assertTrue(ColorPalette.HEXES.size >= 12)
        assertEquals(ColorPalette.HEXES.size, ColorPalette.HEXES.toSet().size)
        assertTrue(ColorPalette.HEXES.contains("#2F6BFF"))
        assertEquals(ColorPalette.DEFAULT_HEX, "#2F6BFF")
    }

    @Test
    fun `色板每一色在浅色与深色背景上都有足够对比度`() {
        ColorPalette.HEXES.forEach { hex ->
            val argb = ColorPalette.parseColor(hex)!!
            assertTrue("$hex 浅色背景对比度 ${ColorPalette.contrastRatio(argb, ColorPalette.LIGHT_BACKGROUND)}", ColorPalette.contrastRatio(argb, ColorPalette.LIGHT_BACKGROUND) >= 3.0)
            assertTrue("$hex 深色背景对比度 ${ColorPalette.contrastRatio(argb, ColorPalette.DARK_BACKGROUND)}", ColorPalette.contrastRatio(argb, ColorPalette.DARK_BACKGROUND) >= 3.0)
            assertTrue(ColorPalette.isHighContrast(argb))
        }
        assertFalse(ColorPalette.isHighContrast(ColorPalette.DARK_BACKGROUND))
        assertFalse(ColorPalette.isHighContrast(ColorPalette.LIGHT_BACKGROUND))
    }

    @Test
    fun `isPaletteColor 仅识别色板中的颜色`() {
        assertTrue(ColorPalette.isPaletteColor(0xFF2F6BFFL))
        assertTrue(ColorPalette.isPaletteColor(0x002F6BFFL))
        assertFalse(ColorPalette.isPaletteColor(0xFF123456L))
    }

    @Test
    fun `foregroundOn 为深色选白为浅色选黑`() {
        // WCAG：相对亮度 > 0.179 时黑字更清晰。
        assertEquals(0xFFFFFFFFL, ColorPalette.foregroundOn(ColorPalette.parseColor("#6E56CF")!!))
        assertEquals(0xFFFFFFFFL, ColorPalette.foregroundOn(ColorPalette.parseColor("#0000FF")!!))
        assertEquals(0xFF000000L, ColorPalette.foregroundOn(ColorPalette.parseColor("#AD7F58")!!))
        assertEquals(0xFF000000L, ColorPalette.foregroundOn(ColorPalette.parseColor("#F2F2F2")!!))
    }

    @Test
    fun `对比度满足黑白端点`() {
        assertEquals(21.0, ColorPalette.contrastRatio(0xFFFFFFFFL, 0xFF000000L), 0.01)
        assertEquals(1.0, ColorPalette.contrastRatio(0xFF777777L, 0xFF777777L), 0.0001)
    }
}
