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

    @Test
    fun `CSS3 全部具名色及别名符合规范的十进制 RGB`() {
        val expectations = css3DecimalRgb.trim().split(Regex("\\s+"))
        assertEquals(147, expectations.size)
        assertEquals(expectations.map { it.substringBefore(':') }.toSet(), css3NamedColors.keys)
        for (entry in expectations) {
            val name = entry.substringBefore(':')
            val (red, green, blue) = entry.substringAfter(':').split(',').map(String::toInt)
            val expected = "#%02X%02X%02X".format(java.util.Locale.ROOT, red, green, blue)
            assertEquals(name, expected, CalendarColor.fromCalDav(name))
            val normalized = CalendarColor.fromCalDav("  ${name.uppercase()}  ")
            assertEquals(name, expected, normalized)
            assertEquals(name, expected, CalendarColor.fromCalDav(normalized))
        }
    }

    @Test
    fun `远端与存储按各自的八位字节顺序解释`() {
        val samples = listOf(
            Triple("#18a45c80", "#18A45C", 0x18A45C80L),
            Triple("18A45C00", "#18A45C", 0x18A45C00L),
            Triple("#8018A45C", "#8018A4", 0x8018A45CL),
            Triple("18a45c", "#18A45C", 0xFF18A45CL),
            Triple("F0A", "#FF00AA", null),
            Triple("#F0A0", "#FF00AA", null),
        )
        for ((input, remote, stored) in samples) {
            assertEquals(input, remote, CalendarColor.fromCalDav(input))
            assertEquals(input, stored, CalendarColor.parseStoredArgbOrNull(input))
        }
    }

    @Test
    fun `非字面色及非 ASCII 十六进制均拒绝`() {
        val invalid = listOf(null, " 	 ", "transparent", "currentColor", "#red", "+12345", "-1234567",
            "١٢٣٤٥٦", "１２３４５６", "blacK", "rebeccapurple", "rgb(0,0,0)", "#123456７8")
        for (input in invalid) {
            assertNull(input, CalendarColor.fromCalDav(input))
            assertNull(input, CalendarColor.parseStoredArgbOrNull(input))
            assertEquals(input, 0xFF2F6BFFL, CalendarColor.parseArgb(input))
        }
    }

    @Test
    fun `有效色依次选择合法的本地覆盖远端色与默认色`() {
        assertEquals(" #8018a45c ", CalendarColor.effectiveHex(" #8018a45c ", "#FF0000"))
        assertEquals("#18A45C", CalendarColor.effectiveHex("坏值", "#18A45C"))
        assertEquals("#18A45C", CalendarColor.effectiveHex(null, "#18A45C"))
        assertEquals("#2F6BFF", CalendarColor.effectiveHex("#FFF", "#GG0000"))
        assertEquals("#2F6BFF", CalendarColor.effectiveHex(null, null))
    }

    // W3C CSS Color Level 3 §4.3 的 Decimal 列。
    private val css3DecimalRgb = """
        aliceblue:240,248,255 antiquewhite:250,235,215 aqua:0,255,255 aquamarine:127,255,212
        azure:240,255,255 beige:245,245,220 bisque:255,228,196 black:0,0,0 blanchedalmond:255,235,205
        blue:0,0,255 blueviolet:138,43,226 brown:165,42,42 burlywood:222,184,135 cadetblue:95,158,160
        chartreuse:127,255,0 chocolate:210,105,30 coral:255,127,80 cornflowerblue:100,149,237
        cornsilk:255,248,220 crimson:220,20,60 cyan:0,255,255 darkblue:0,0,139 darkcyan:0,139,139
        darkgoldenrod:184,134,11 darkgray:169,169,169 darkgreen:0,100,0 darkgrey:169,169,169
        darkkhaki:189,183,107 darkmagenta:139,0,139 darkolivegreen:85,107,47 darkorange:255,140,0
        darkorchid:153,50,204 darkred:139,0,0 darksalmon:233,150,122 darkseagreen:143,188,143
        darkslateblue:72,61,139 darkslategray:47,79,79 darkslategrey:47,79,79 darkturquoise:0,206,209
        darkviolet:148,0,211 deeppink:255,20,147 deepskyblue:0,191,255 dimgray:105,105,105
        dimgrey:105,105,105 dodgerblue:30,144,255 firebrick:178,34,34 floralwhite:255,250,240
        forestgreen:34,139,34 fuchsia:255,0,255 gainsboro:220,220,220 ghostwhite:248,248,255
        gold:255,215,0 goldenrod:218,165,32 gray:128,128,128 green:0,128,0 greenyellow:173,255,47
        grey:128,128,128 honeydew:240,255,240 hotpink:255,105,180 indianred:205,92,92 indigo:75,0,130
        ivory:255,255,240 khaki:240,230,140 lavender:230,230,250 lavenderblush:255,240,245
        lawngreen:124,252,0 lemonchiffon:255,250,205 lightblue:173,216,230 lightcoral:240,128,128
        lightcyan:224,255,255 lightgoldenrodyellow:250,250,210 lightgray:211,211,211
        lightgreen:144,238,144 lightgrey:211,211,211 lightpink:255,182,193 lightsalmon:255,160,122
        lightseagreen:32,178,170 lightskyblue:135,206,250 lightslategray:119,136,153
        lightslategrey:119,136,153 lightsteelblue:176,196,222 lightyellow:255,255,224 lime:0,255,0
        limegreen:50,205,50 linen:250,240,230 magenta:255,0,255 maroon:128,0,0
        mediumaquamarine:102,205,170 mediumblue:0,0,205 mediumorchid:186,85,211 mediumpurple:147,112,219
        mediumseagreen:60,179,113 mediumslateblue:123,104,238 mediumspringgreen:0,250,154
        mediumturquoise:72,209,204 mediumvioletred:199,21,133 midnightblue:25,25,112
        mintcream:245,255,250 mistyrose:255,228,225 moccasin:255,228,181 navajowhite:255,222,173
        navy:0,0,128 oldlace:253,245,230 olive:128,128,0 olivedrab:107,142,35 orange:255,165,0
        orangered:255,69,0 orchid:218,112,214 palegoldenrod:238,232,170 palegreen:152,251,152
        paleturquoise:175,238,238 palevioletred:219,112,147 papayawhip:255,239,213 peachpuff:255,218,185
        peru:205,133,63 pink:255,192,203 plum:221,160,221 powderblue:176,224,230 purple:128,0,128
        red:255,0,0 rosybrown:188,143,143 royalblue:65,105,225 saddlebrown:139,69,19 salmon:250,128,114
        sandybrown:244,164,96 seagreen:46,139,87 seashell:255,245,238 sienna:160,82,45
        silver:192,192,192 skyblue:135,206,235 slateblue:106,90,205 slategray:112,128,144
        slategrey:112,128,144 snow:255,250,250 springgreen:0,255,127 steelblue:70,130,180
        tan:210,180,140 teal:0,128,128 thistle:216,191,216 tomato:255,99,71 turquoise:64,224,208
        violet:238,130,238 wheat:245,222,179 white:255,255,255 whitesmoke:245,245,245 yellow:255,255,0
        yellowgreen:154,205,50
    """.trimIndent()
}
