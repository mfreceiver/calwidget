package cn.vectory.calwidget.core.ical

import java.time.Duration

/**
 * RFC 5545 §3.4.6 `dur-value` 解析 / 生成：`[+-]P[nW][nD][T[nH][nM][nS]]`。
 * 不支持小数秒与 `P<date-time>` 扩展形态；遇到垃圾文本抛 [IllegalArgumentException]（不是 java.time 的 DateTimeParseException）。
 */
object IcsDuration {
    private val PATTERN = Regex("^([+-])?P(?:(\\d+)W)?(?:(\\d+)D)?(?:T(?:(\\d+)H)?(?:(\\d+)M)?(?:(\\d+)S)?)?$", RegexOption.IGNORE_CASE)

    /**
     * `dur-value` 的分量：周、日是**名义**分量（RFC 5545 §3.3.6：按它在日历中的位置推进），
     * 时、分、秒是**精确**分量；各项同号，见 [negative]。
     */
    class Parts(weeks: Long, val days: Long, val hours: Long, val minutes: Long, val seconds: Long, val negative: Boolean) {
        /** 名义部分的日数（周折算成天）。为 0 时整个时长是精确时长，与开始时刻无关。 */
        val nominalDays: Long = Math.multiplyExact(weeks, 7L) + days

        /** 精确部分。 */
        val clock: Duration = Duration.ofHours(hours).plusMinutes(minutes).plusSeconds(seconds)
    }

    /**
     * 严格拆分 [text] 的分量：只接受 §3.3.6 的 `dur-value` 形态，任何一项非法都抛 [IllegalArgumentException]，
     * 不做任何兜底（调用方自己决定失败时怎么办）。
     */
    fun parseParts(text: String): Parts {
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
        return Parts(weeks ?: 0L, days ?: 0L, hours ?: 0L, minutes ?: 0L, seconds ?: 0L, m.groupValues[1] == "-")
    }

    fun parse(text: String): Duration {
        val parts = parseParts(text)
        val duration = Duration.ofDays(parts.nominalDays).plus(parts.clock)
        return if (parts.negative) duration.negated() else duration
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
