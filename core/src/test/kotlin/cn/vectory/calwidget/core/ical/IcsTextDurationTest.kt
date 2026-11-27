package cn.vectory.calwidget.core.ical

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.time.Duration

class IcsTextDurationTest {
    private val editor = DefaultIcsEditor()

    @Test
    fun textEscapeRoundTrip() {
        val raw = "反斜杠\\ 逗号, 分号; 换行\n 结束"
        val escaped = IcsText.escape(raw)
        assertEquals("反斜杠\\\\ 逗号\\, 分号\\; 换行\\n 结束", escaped)
        assertEquals(raw, IcsText.unescape(escaped))
        assertEquals("a\\,b", IcsText.escape("a,b"))
        assertEquals("a\\;b", IcsText.escape("a;b"))
        assertEquals("a\\\\b", IcsText.escape("a\\b"))
    }

    @Test
    fun textUnescapeIsTolerant() {
        assertEquals("a,b;c\nd", IcsText.unescape("a\\,b\\;c\\nd"))
        assertEquals("a\\nb", IcsText.unescape("a\\\\nb")) // 反斜杠转义在前
        assertEquals("a\nb", IcsText.unescape("a\\Nb"))
        assertEquals("a\nb", IcsText.unescape("a\\nb"))
        assertEquals("a\\xb", IcsText.unescape("a\\xb")) // 未知转义原样保留
        assertEquals("plain", IcsText.unescape("plain"))
        assertEquals("", IcsText.unescape(""))
        assertEquals("尾反斜杠\\", IcsText.unescape("尾反斜杠\\"))
        // RFC 允许 CRLF 字面写入文本值
        assertEquals("a\nb", IcsText.unescape("a\r\nb"))
    }

    @Test
    fun quoteHelpers() {
        assertEquals("Asia/Shanghai", IcsText.unquote("\"Asia/Shanghai\""))
        assertEquals("Asia/Shanghai", IcsText.unquote("Asia/Shanghai"))
        assertEquals("", IcsText.unquote("\"\""))
        assertEquals("\"a", IcsText.unquote("\"a"))
    }

    @Test
    fun durationParsing() {
        assertEquals(Duration.ofMinutes(90), IcsDuration.parse("PT1H30M"))
        assertEquals(Duration.ofHours(15), IcsDuration.parse("PT15H"))
        assertEquals(Duration.ofSeconds(5), IcsDuration.parse("PT5S"))
        assertEquals(Duration.ofDays(1).plusHours(2).plusMinutes(30), IcsDuration.parse("P1DT2H30M"))
        assertEquals(Duration.ofDays(7), IcsDuration.parse("P1W"))
        assertEquals(Duration.ofDays(21), IcsDuration.parse("P3W"))
        assertEquals(Duration.ofDays(2), IcsDuration.parse("P2D"))
        assertEquals(Duration.ofMinutes(-15), IcsDuration.parse("-PT15M"))
        assertEquals(Duration.ofMinutes(15), IcsDuration.parse("+PT15M"))
        assertEquals(Duration.ofHours(9), IcsDuration.parse("PT9H"))
        assertEquals(Duration.ofHours(-3), IcsDuration.parse("-PT3H"))
        assertEquals(Duration.ZERO, IcsDuration.parse("PT0S"))
        assertEquals(Duration.ofMinutes(30), IcsDuration.parse("pt30m"))
        assertEquals(Duration.ofDays(1).plusMinutes(30), IcsDuration.parse("P1DT30M"))
    }

    @Test
    fun durationParsingRejectsGarbage() {
        listOf("garbage", "P", "PT", "", "1H", "PT1H2M3S4", "PX", "P1D T1H", "PT15", "P-1D", "P1.5D", "P1HT", "PT1M30SX").forEach { bad ->
            try {
                IcsDuration.parse(bad)
                AssertionError("should reject: $bad")
            } catch (e: IllegalArgumentException) {
                // expected
            }
        }
    }

    @Test
    fun durationFormatting() {
        assertEquals("PT1H30M", IcsDuration.format(Duration.ofMinutes(90)))
        assertEquals("-PT15M", IcsDuration.format(Duration.ofMinutes(-15)))
        assertEquals("PT9H", IcsDuration.format(Duration.ofHours(9)))
        assertEquals("-PT3H", IcsDuration.format(Duration.ofHours(-3)))
        assertEquals("P1DT2H30M", IcsDuration.format(Duration.ofDays(1).plusHours(2).plusMinutes(30)))
        assertEquals("PT0S", IcsDuration.format(Duration.ZERO))
        assertEquals("PT30S", IcsDuration.format(Duration.ofSeconds(30)))
        assertEquals("P7D", IcsDuration.format(Duration.ofDays(7)))
        assertEquals("P7D", IcsDuration.format(Duration.ofHours(168)))
    }

    @Test
    fun foldingHelpers() {
        assertEquals(listOf("abc"), fold("abc"))
        assertEquals(listOf("A".repeat(75)), fold("A".repeat(75)))
        assertEquals(listOf("A".repeat(75), " A"), fold("A".repeat(76)))
        assertEquals(listOf("A".repeat(75), " " + "B".repeat(74), " C"), fold("A".repeat(75) + "B".repeat(74) + "C"))
        assertEquals(listOf("abcdef"), unfold(listOf("abc", " def"))) // RFC 5545 §3.1：去掉 CRLF 与紧随的单个空白
        assertEquals(listOf("abcdef", "x"), unfold(listOf("abc", " def", "x")))
        assertEquals(listOf("abcdef"), unfold(listOf("abc", "\tdef")))
        assertEquals(listOf("abc", "def"), unfold(listOf("abc", "def")))
        assertEquals(listOf<String>(), unfold(emptyList()))
    }

    @Test
    fun parsedDurationFeedsEndDerivation() {
        val text = "BEGIN:VCALENDAR\r\nBEGIN:VEVENT\r\nUID:d\r\nDTSTART:20260101T090000Z\r\nDURATION:P1DT1H\r\nEND:VEVENT\r\nEND:VCALENDAR\r\n"
        val event = editor.parse(text).events.single()
        assertEquals("P1DT1H", event.duration)
        assertEquals(true, event.hasDuration)
        assertNull(event.dtEnd)
        val index = editor.index(text, "d", java.time.ZoneId.of("UTC"))
        assertEquals(java.time.Instant.parse("2026-01-02T10:00:00Z").toEpochMilli(), index.endEpochMs)
    }
}
