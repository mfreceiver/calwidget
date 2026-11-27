package cn.vectory.calwidget.core.ical

import org.junit.After
import org.junit.Before
import java.time.ZoneId
import java.util.TimeZone

/**
 * 测试基类：把默认时区固定为 Asia/Shanghai（`parse` / `create` 走 `ZoneId.systemDefault()`），结束后恢复。
 */
abstract class IcsTestBase {
    private lateinit var previousDefault: TimeZone

    protected val shanghai: ZoneId = ZoneId.of("Asia/Shanghai")
    protected val berlin: ZoneId = ZoneId.of("Europe/Berlin")
    protected val utc: ZoneId = ZoneId.of("UTC")
    protected val editor: DefaultIcsEditor = DefaultIcsEditor()

    @Before
    fun fixDefaultZone() {
        previousDefault = TimeZone.getDefault()
        TimeZone.setDefault(TimeZone.getTimeZone("Asia/Shanghai"))
    }

    @After
    fun restoreDefaultZone() {
        TimeZone.setDefault(previousDefault)
    }

    /** 用 `\r\n` 连接逻辑行（不折行）。 */
    protected fun ics(vararg lines: String): String = lines.joinToString("\r\n", "", "\r\n")

    /** 规范形态：先按 75 字节折行再用 `\r\n` 连接。 */
    protected fun canonical(vararg lines: String): String = lines.flatMap { fold(it) }.joinToString("\r\n", "", "\r\n")

    /** 物理行（去掉行终止符）。 */
    protected fun physical(text: String): List<String> {
        require(text.endsWith("\r\n")) { "测试文本必须以 CRLF 结尾" }
        return text.substring(0, text.length - 2).split("\r\n")
    }

    /** 合并续行后的逻辑行原文。 */
    protected fun logical(text: String): List<String> = unfold(physical(text))

    /** 经 IcsDocument 解析后的内容行原文（比较语义模型用）。 */
    protected fun raws(text: String): List<String> = IcsDocument.parse(text).lines.map { it.raw }

    /** 取某个组件（含 BEGIN/END）的原文块。 */
    protected fun component(text: String, name: String, occurrence: Int = 0): String {
        val lines = logical(text)
        val starts = lines.indices.filter { lines[it].equals("BEGIN:$name", ignoreCase = true) }
        val start = starts[occurrence]
        val end = lines.indices.first { it > start && lines[it].equals("END:$name", ignoreCase = true) }
        return lines.subList(start, end + 1).joinToString("\r\n", "", "\r\n")
    }

    protected fun utf8Octets(s: String): Int = s.toByteArray(Charsets.UTF_8).size
}
