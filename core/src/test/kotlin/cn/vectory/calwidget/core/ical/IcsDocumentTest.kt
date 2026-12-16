package cn.vectory.calwidget.core.ical

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.charset.CodingErrorAction

class IcsDocumentTest : IcsTestBase() {

    private val sampleUnfolded = listOf(
        "BEGIN:VCALENDAR",
        "VERSION:2.0",
        "PRODID:-//Example Corp.//Calendar Client//ZH",
        "CALSCALE:GREGORIAN",
        "METHOD:PUBLISH",
        "X-WR-CALNAME:工作日程",
        "BEGIN:VTIMEZONE",
        "TZID:Asia/Shanghai",
        "BEGIN:STANDARD",
        "DTSTART:19700101T000000",
        "TZOFFSETFROM:+0800",
        "TZOFFSETTO:+0800",
        "TZNAME:CST",
        "END:STANDARD",
        "END:VTIMEZONE",
        "BEGIN:VEVENT",
        "UID:roundtrip-1@example.com",
        "DTSTAMP:20260101T000000Z",
        "DTSTART;TZID=Asia/Shanghai:20260101T090000",
        "DTEND;TZID=Asia/Shanghai:20260101T100000",
        "SUMMARY:季度评审会议（线上\\, 需登录）——请准时参加并带上材料",
        "ATTENDEE;CN=\"Zhang, San; Mr.\";ROLE=REQ-PARTICIPANT;PARTSTAT=NEEDS-ACTION;RSVP=TRUE:mailto:zhangsan@example.com",
        "LOCATION;LANGUAGE=zh-CN;X-ORDER=2:3F 大会议室",
        "BEGIN:VALARM",
        "ACTION:AUDIO",
        "TRIGGER:-PT30M",
        "END:VALARM",
        "X-PRIVATE-NOTE:line one\\nline two\\nand more text to make this line longer than seventy five octets for sure",
        "END:VEVENT",
        "END:VCALENDAR",
    )

    @Test
    fun serializeOfParsedCanonicalInputIsByteIdentical() {
        val canonical = canonical(*sampleUnfolded.toTypedArray())
        // 样例本身必须含折行，否则该用例没有覆盖续行解析
        assertTrue(canonical.contains("\r\n "))
        assertEquals(canonical, IcsDocument.parse(canonical).serialize())
        assertEquals(sampleUnfolded, logical(canonical))
    }

    @Test
    fun nonCanonicalInputYieldsSameSemanticModelAfterRoundTrip() {
        val canonical = canonical(*sampleUnfolded.toTypedArray())
        // 非规范：LF 行尾、不折行、末尾多余空行、开头 BOM
        val sloppy = "\uFEFF" + sampleUnfolded.joinToString("\n", "", "\n\n")
        val once = IcsDocument.parse(sloppy).serialize()
        assertTrue(once.endsWith("\r\n"))
        assertFalse(once.endsWith("\r\n\r\n"))
        assertEquals(raws(canonical), raws(once))
        assertEquals(editor.parse(canonical), editor.parse(sloppy))
        assertEquals(editor.parse(canonical), editor.parse(once))
    }

    @Test
    fun foldedChineseSummaryIsUnfoldedIntact() {
        val summary = "季度评审会议（线上\\, 需登录）——请准时参加并带上材料"
        val canonical = canonical(*sampleUnfolded.toTypedArray())
        val event = editor.parse(canonical).events.single()
        assertEquals(IcsText.unescape(summary), event.summary)
        assertEquals("季度评审会议（线上, 需登录）——请准时参加并带上材料", event.summary)
    }

    @Test
    fun quotedParametersMayContainColonAndSemicolon() {
        val line = IcsContentLine.of("ATTENDEE", "mailto:zhangsan@example.com", ";CN=\"Zhang, San; Mr.\";ROLE=REQ-PARTICIPANT")
        assertEquals("ATTENDEE", line.name)
        assertEquals("mailto:zhangsan@example.com", line.value)
        assertEquals(listOf("Zhang, San; Mr."), line.param("CN")?.values)
        assertEquals("REQ-PARTICIPANT", line.paramValue("ROLE"))
        assertTrue(line.hasParam("ROLE", "req-participant"))
        assertEquals("Zhang, San; Mr.", IcsText.unquote("\"Zhang, San; Mr.\""))
        assertEquals("mailto:x@y", IcsContentLine("ATTENDEE;CN=\"A:B;C\":mailto:x@y").value)
        // 续行保留：物理行保持原样
        val doc = IcsDocument.parse(ics("BEGIN:VEVENT", "SUMMARY:abc", " def", "END:VEVENT"))
        assertEquals(listOf("SUMMARY:abc", " def"), doc.lines[1].physicalLines)
        assertEquals("SUMMARY:abcdef", doc.lines[1].raw)
        assertEquals(ics("BEGIN:VEVENT", "SUMMARY:abc", " def", "END:VEVENT"), doc.serialize(preserveFolding = true))
    }

    @Test
    fun crlfAloneAndLfLineEndingsAreUnfolded() {
        val text = "BEGIN:VCALENDAR\rSUMMARY:a\r b\r\nX:1\n 2\nEND:VCALENDAR\r\n"
        val doc = IcsDocument.parse(text)
        assertEquals(listOf("BEGIN:VCALENDAR", "SUMMARY:ab", "X:12", "END:VCALENDAR"), doc.lines.map { it.raw }) // RFC 5545 §3.1：展开时去掉 CRLF 与紧随的单个空白
    }

    @Test
    fun nestedComponentsAreFoundAndKept() {
        val canonical = canonical(*sampleUnfolded.toTypedArray())
        val doc = IcsDocument.parse(canonical)
        val vevents = doc.findComponents("VEVENT")
        assertEquals(1, vevents.size)
        val event = vevents.single()
        assertEquals(listOf("VALARM"), event.children.map { it.name })
        assertEquals("VALARM", event.findAll("VALARM").single().name)
        assertEquals(1, doc.findComponents("VTIMEZONE").single().children.size)
        assertEquals("STANDARD", doc.findComponents("STANDARD").single().name)
        // 组件正文不含 BEGIN/END
        assertEquals("UID", event.bodyLines.first().name)
        assertEquals("X-PRIVATE-NOTE", event.bodyLines.last().name)
    }

    @Test
    fun foldingSixtyChineseChars() {
        val summary = "SUMMARY:" + "测".repeat(60)
        val folded = fold(summary)
        // 首行 "SUMMARY:"(8) + 22×3 = 74 字节；续行 " " + 24×3 = 73 字节；共 22+24+14 = 60
        assertEquals(3, folded.size)
        assertEquals(74, utf8Octets(folded[0]))
        assertEquals(73, utf8Octets(folded[1]))
        assertEquals(1 + 14 * 3, utf8Octets(folded[2]))
        folded.forEach { assertTrue(it, utf8Octets(it) <= 75) }
        folded.drop(1).forEach {
            assertTrue(it.startsWith(" ") && !it.startsWith("  "))
        }
        // 每一行都是合法 UTF-8（未在多字节字符中间切断）
        val decoder = Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)
        folded.forEach { decoder.reset().decode(java.nio.ByteBuffer.wrap(it.toByteArray(Charsets.UTF_8))) }
        assertEquals(listOf(summary), unfold(folded))
        assertEquals(summary, IcsDocument.parse(folded.joinToString("\r\n", "", "\r\n")).lines.single().raw)
    }

    @Test
    fun foldingNeverSplitsMultiByteCharacter() {
        assertEquals(listOf("A".repeat(73) + "é"), fold("A".repeat(73) + "é")) // 恰好 75 字节
        assertEquals(listOf("A".repeat(74), " é"), fold("A".repeat(74) + "é"))
        assertEquals(listOf("A".repeat(73), " 中"), fold("A".repeat(73) + "中"))
        assertEquals(listOf("A".repeat(75)), fold("A".repeat(75)))
        assertEquals(listOf("A".repeat(75), " A"), fold("A".repeat(76)))
        // emoji（代理对按单个码点计）
        val emoji = "😀"
        assertEquals(listOf("A".repeat(72), " $emoji"), fold("A".repeat(72) + emoji))
        assertEquals(listOf("A".repeat(71) + emoji), fold("A".repeat(71) + emoji, 75).also { assertEquals(75, utf8Octets(it[0])) })
    }

    @Test
    fun serializeFoldsLongLines() {
        val doc = IcsDocument.parse("BEGIN:VEVENT\nSUMMARY:" + "测".repeat(60) + "\nEND:VEVENT\n")
        val out = doc.serialize()
        val lines = physical(out)
        assertEquals(5, lines.size)
        lines.forEach { assertTrue(utf8Octets(it) <= 75) }
        assertEquals(" 测", lines[2].substring(0, 2))
        assertEquals(doc.lines.map { it.raw }, raws(out))
    }

    @Test
    fun unknownComponentsArePreserved() {
        val text = ics(
            "BEGIN:VCALENDAR", "VERSION:2.0", "PRODID:x",
            "BEGIN:VTODO", "UID:todo-1", "DUE:20260101T120000Z", "END:VTODO",
            "BEGIN:VJOURNAL", "UID:j-1", "END:VJOURNAL",
            "BEGIN:VEVENT", "UID:e-1", "DTSTART:20260101T090000Z", "END:VEVENT",
            "END:VCALENDAR",
        )
        assertEquals(text, IcsDocument.parse(text).serialize(preserveFolding = true))
        assertEquals(text, IcsDocument.parse(text).serialize())
        val parsed = editor.parse(text)
        assertEquals(1, parsed.events.size)
    }

    @Test
    fun toleratesMissingEndAndStrayEnd() {
        val doc = IcsDocument.parse(ics("BEGIN:VCALENDAR", "BEGIN:VEVENT", "UID:a", "END:VEVENT", "END:NOTHING"))
        val event = doc.findComponents("VEVENT").single()
        assertEquals("UID:a", event.bodyLines.single().raw)
        assertTrue(event.hasEnd)
        val unclosed = IcsDocument.parse(ics("BEGIN:VCALENDAR", "BEGIN:VEVENT", "UID:a"))
        assertEquals("UID:a", unclosed.findComponents("VEVENT").single().bodyLines.single().raw)
    }

    /**
     * 整份表示的指纹（[IcsDocument.representationFingerprint]）是标签配对记录「这份标签配到的是哪份正文」的凭据：
     * 折行形态、行尾风格、BOM 之类的传输差异不能改变它；任何内容行（含 `X-` 属性、嵌套组件、参数值）的增删改都必须改变它；
     * 行内值尾部的空白属于版本的一部分（终审裁决 P1.1：`SUMMARY:Initial ` 与 `SUMMARY:Initial` 是两个远端版本），会改变它；
     * 不是 iCalendar 的文本没有指纹（`null`），调用方不得把它当作匹配。
     */
    @Test
    fun representationFingerprintIgnoresTransportShapeButTracksEveryContentLine() {
        val folded = "BEGIN:VCALENDAR\r\nVERSION:2.0\r\nPRODID:-//Example Corp.//Calendar Client//ZH\r\nBEGIN:VEVENT\r\nUID:fp-1@example.com\r\n" +
            "DTSTAMP:20260101T000000Z\r\nSUMMARY:this summary is long enough to be folded by the producer at seventy-fiv\r\n e octets\r\n" +
            "DTSTART:20260105T090000Z\r\nEND:VEVENT\r\nEND:VCALENDAR\r\n"
        val unfoldedLf = "BEGIN:VCALENDAR\nVERSION:2.0\nPRODID:-//Example Corp.//Calendar Client//ZH\nBEGIN:VEVENT\nUID:fp-1@example.com\n" +
            "DTSTAMP:20260101T000000Z\nSUMMARY:this summary is long enough to be folded by the producer at seventy-five octets\n" +
            "DTSTART:20260105T090000Z\nEND:VEVENT\nEND:VCALENDAR\n"
        val withBom = "\uFEFF" + folded
        val withBomAndTrailingSpaces = "\uFEFF" + folded.replace("VERSION:2.0\r\n", "VERSION:2.0  \r\n")
        val base = IcsDocument.representationFingerprint(folded)
        assertTrue(base != null && base.length == 64 && base.all { it in "0123456789abcdef" })
        assertEquals(base, IcsDocument.representationFingerprint(unfoldedLf))
        assertEquals(base, IcsDocument.representationFingerprint(withBom))
        // 行内值尾部的空白是版本的一部分：不裁掉（Round 30 修复轮 3 / 终审裁决 P1.1），尾随空格必须换指纹
        assertTrue(IcsDocument.representationFingerprint(withBomAndTrailingSpaces) != base)
        // 任何一处内容差异都换指纹：SUMMARY / DTSTART / 新增 X- 属性 / 新增参数 / 嵌套组件 / 属性顺序
        val variants = listOf(
            folded.replace("DTSTART:20260105T090000Z", "DTSTART:20260106T090000Z"),
            folded.replace("UID:fp-1@example.com", "UID:fp-1@example.com\r\nX-MOZ-GENERATION:1"),
            folded.replace("DTSTART:20260105T090000Z", "DTSTART;VALUE=DATE:20260105"),
            folded.replace("END:VEVENT", "BEGIN:VALARM\r\nACTION:DISPLAY\r\nEND:VALARM\r\nEND:VEVENT"),
            "BEGIN:VCALENDAR\r\nPRODID:-//Example Corp.//Calendar Client//ZH\r\nVERSION:2.0\r\n" + folded.substringAfter("PRODID:-//Example Corp.//Calendar Client//ZH\r\n"),
            folded.replace("SUMMARY:this summary is long enough to be folded by the producer at seventy-fiv\r\n e octets", "SUMMARY:another summary"),
        )
        val fingerprints = variants.map { IcsDocument.representationFingerprint(it) }
        assertTrue(fingerprints.all { it != null && it != base })
        assertEquals(fingerprints.size, fingerprints.toSet().size)
        // 不是 iCalendar 的文本没有指纹
        assertNull(IcsDocument.representationFingerprint("<html><body>not a calendar</body></html>"))
        assertNull(IcsDocument.representationFingerprint(""))
        assertNull(IcsDocument.representationFingerprint("BEGIN:VCALENDAR\r\nVERSION:2.0\r\n"))
    }
}
