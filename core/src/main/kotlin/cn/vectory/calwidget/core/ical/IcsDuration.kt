package cn.vectory.calwidget.core.ical

import java.time.Duration

/**
 * RFC 5545 §3.4.6 `dur-value` 解析 / 生成：`[+-]P[nW][nD][T[nH][nM][nS]]`。
 * 不支持小数秒与 `P<date-time>` 扩展形态；遇到垃圾文本抛 [IllegalArgumentException]（不是 java.time 的 DateTimeParseException）。
 */
object IcsDuration {
    private val PATTERN = Regex("^([+-])?P(?:(\\d+)W)?(?:(\\d+)D)?(?:T(?:(\\d+)H)?(?:(\\d+)M)?(?:(\\d+)S)?)?$", RegexOption.IGNORE_CASE)

    fun parse(text: String): Duration {
        val trimmed = text.trim()
        val m = PATTERN.matchEntire(trimmed) ?: throw IllegalArgumentException("非法 DURATION: \"$text\"")
        val weeks = m.groupValues[2].toLongOrNull()
        val days = m.groupValues[3].toLongOrNull()
        val hours = m.groupValues[4].toLongOrNull()
        val minutes = m.groupValues[5].toLongOrNull()
        val seconds = m.groupValues[6].toLongOrNull()
        if (weeks == null && days == null && hours == null && minutes == null && seconds == null) {
            throw IllegalArgumentException("DURATION 没有任何时间分量: \"$text\"")
        }
        if (trimmed.contains('T') && hours == null && minutes == null && seconds == null) {
            throw IllegalArgumentException("DURATION 的 T 之后没有任何时间分量: \"$text\"")
        }
        var duration = Duration.ZERO
        weeks?.let { duration = duration.plusDays(Math.multiplyExact(it, 7L)) }
        days?.let { duration = duration.plusDays(it) }
        hours?.let { duration = duration.plusHours(it) }
        minutes?.let { duration = duration.plusMinutes(it) }
        seconds?.let { duration = duration.plusSeconds(it) }
        return if (m.groupValues[1] == "-") duration.negated() else duration
    }

    /** 生成规范形式：`-PT15M` / `PT9H` / `P1DT2H30M` / `PT0S`；秒以下的小数部分被丢弃。 */
    fun format(duration: Duration): String {
        val abs = if (duration.isNegative) duration.negated() else duration // 不用 JDK 18+ 的 Duration.abs()（Android 运行时无此方法）
        val sb = StringBuilder()
        if (duration.isNegative && !abs.isZero) sb.append('-')
        sb.append('P')
        val days = abs.toDays()
        val rest = abs.minusDays(days)
        if (days > 0) sb.append(days).append('D')
        val hours = rest.toHours()
        val minutes = rest.minusHours(hours).toMinutes()
        val seconds = rest.minusHours(hours).minusMinutes(minutes).seconds
        if (hours > 0 || minutes > 0 || seconds > 0) {
            sb.append('T')
            if (hours > 0) sb.append(hours).append('H')
            if (minutes > 0) sb.append(minutes).append('M')
            if (seconds > 0) sb.append(seconds).append('S')
        } else if (days == 0L) {
            sb.append("T0S")
        }
        return sb.toString()
    }
}
