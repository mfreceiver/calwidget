package cn.vectory.calwidget.core.ical

import java.nio.charset.StandardCharsets

/**
 * RFC 5545 §3.1 折行：一条内容行按 UTF-8 字节数拆成多条物理行，首行 ≤ [limit] 字节，
 * 续行以单个空格开头且含该空格在内 ≤ [limit] 字节；绝不切断多字节字符（按码点累计字节数）。
 */
fun fold(line: String, limit: Int = IcsDocument.LINE_BYTES_LIMIT): List<String> {
    val total = line.toByteArray(StandardCharsets.UTF_8).size
    if (total <= limit) return listOf(line)
    require(limit >= 5) { "折行上限过小: $limit" }

    val out = ArrayList<String>()
    val sb = StringBuilder()
    var octets = 0
    var i = 0
    while (i < line.length) {
        val codePoint = line.codePointAt(i)
        val bytes = utf8Octets(codePoint)
        val capacity = if (out.isEmpty()) limit else limit - 1 // 续行的首字节被空格占用
        if (octets + bytes > capacity) {
            out += (if (out.isEmpty()) "" else " ") + sb.toString()
            sb.setLength(0)
            octets = 0
        }
        sb.appendCodePoint(codePoint)
        octets += bytes
        i += Character.charCount(codePoint)
    }
    out += (if (out.isEmpty()) "" else " ") + sb.toString()
    return out
}

/** 合并续行：以空格 / 制表符开头的行去掉首个字符后接到上一行。 */
fun unfold(lines: List<String>): List<String> {
    val out = ArrayList<String>(lines.size)
    for (line in lines) {
        if (line.isNotEmpty() && (line[0] == ' ' || line[0] == '\t') && out.isNotEmpty()) {
            out[out.lastIndex] = out.last() + line.substring(1)
        } else {
            out += line
        }
    }
    return out
}

/** 按 `\r\n` / `\n` / `\r` 拆分物理行（行终止符不保留；末尾终止符之后不产生空行）。 */
internal fun splitPhysicalLines(text: String): List<String> {
    if (text.isEmpty()) return emptyList()
    val out = ArrayList<String>()
    val n = text.length
    var start = 0
    var i = 0
    while (i < n) {
        val c = text[i]
        if (c == '\r') {
            out += text.substring(start, i)
            i++
            if (i < n && text[i] == '\n') i++
            start = i
        } else if (c == '\n') {
            out += text.substring(start, i)
            i++
            start = i
        } else {
            i++
        }
    }
    if (start < n) out += text.substring(start)
    return out
}

private fun utf8Octets(codePoint: Int): Int = when {
    codePoint < 0x80 -> 1
    codePoint < 0x800 -> 2
    codePoint < 0x10000 -> 3
    else -> 4
}
