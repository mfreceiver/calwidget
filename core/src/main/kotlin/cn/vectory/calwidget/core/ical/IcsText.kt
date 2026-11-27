package cn.vectory.calwidget.core.ical

import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneOffset

/**
 * RFC 5545 §3.3.11 TEXT 值的转义 / 反转义（纯函数）。
 *
 * 只用于 TEXT 类型属性值（SUMMARY / DESCRIPTION / LOCATION / UID / VALARM DESCRIPTION 等）；
 * 日期、RRULE 等非文本类型的值不做转义。
 */
object IcsText {
    /** TEXT → 转义：`\` → `\\`，`;` → `\;`，`,` → `\,`，换行（LF / CRLF / CR）→ `\n`。 */
    fun escape(text: String): String {
        if (text.none { it == '\\' || it == ';' || it == ',' || it == '\r' || it == '\n' }) return text
        val sb = StringBuilder(text.length + 8)
        var i = 0
        while (i < text.length) {
            val c = text[i]
            when (c) {
                '\\' -> sb.append("\\\\")
                ';' -> sb.append("\\;")
                ',' -> sb.append("\\,")
                '\n' -> sb.append("\\n")
                '\r' -> {
                    sb.append("\\n")
                    if (i + 1 < text.length && text[i + 1] == '\n') i++
                }
                else -> sb.append(c)
            }
            i++
        }
        return sb.toString()
    }

    /**
     * 转义 → TEXT：识别 `\\`、`\;`、`\,`、`\n`（大小写不敏感）。
     * 未知转义（如 `\:`）原样保留（无损）；末尾孤立反斜杠原样保留。
     */
    fun unescape(text: String): String {
        if (text.indexOf('\\') < 0 && text.indexOf('\r') < 0 && text.indexOf('\n') < 0) return text
        val sb = StringBuilder(text.length)
        var i = 0
        while (i < text.length) {
            val c = text[i]
            if (c == '\r') { // 宽容：文本值中出现的 CRLF / CR / LF 字面量统一为 \n（RFC 5545 §3.3.11 只允许转义的 \n）
                sb.append('\n')
                i += if (i + 1 < text.length && text[i + 1] == '\n') 2 else 1
            } else if (c == '\n') {
                sb.append('\n')
                i++
            } else if (c == '\\' && i + 1 < text.length) {
                when (val next = text[i + 1]) {
                    'n', 'N' -> sb.append('\n')
                    '\\' -> sb.append('\\')
                    ';' -> sb.append(';')
                    ',' -> sb.append(',')
                    else -> sb.append('\\').append(next) // 未知转义原样保留（无损）
                }
                i += 2
            } else {
                sb.append(c)
                i++
            }
        }
        return sb.toString()
    }

    /** 去掉参数值两端的引号（RFC 5545 quoted-string 内无转义），非引号形式原样返回（仅 trim）。 */
    fun unquote(value: String): String {
        val v = value.trim()
        return if (v.length >= 2 && v.startsWith('"') && v.endsWith('"')) v.substring(1, v.length - 1) else v
    }

    /** 按不区分大小写比较属性 / 参数名。 */
    fun nameEquals(a: String, b: String): Boolean = a.trim().equals(b.trim(), ignoreCase = true)
}

/**
 * iCalendar 日期时间文本格式化（全部为 ASCII 数字，与设备 Locale 无关——不要用 `String.format("%d")`，阿拉伯 / 泰文 Locale 会产出本地数字）。
 */
internal object IcsFormat {
    fun date(date: LocalDate): String = pad(date.year, 4) + pad(date.monthValue, 2) + pad(date.dayOfMonth, 2)

    fun local(dateTime: LocalDateTime): String =
        date(dateTime.toLocalDate()) + "T" + pad(dateTime.hour, 2) + pad(dateTime.minute, 2) + pad(dateTime.second, 2)

    fun utc(instant: Instant): String = local(instant.atZone(ZoneOffset.UTC).toLocalDateTime()) + "Z"

    private fun pad(n: Int, width: Int): String = n.toString().padStart(width, '0')
}
