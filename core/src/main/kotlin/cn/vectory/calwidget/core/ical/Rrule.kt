package cn.vectory.calwidget.core.ical

import cn.vectory.calwidget.core.series.StopReason
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.temporal.ChronoUnit

/** RFC 5545 §3.3.10 的 FREQ 值；[unit] 为该频率的基础周期单位。 */
enum class RruleFreq(val keyword: String, val unit: ChronoUnit) {
    SECONDLY("SECONDLY", ChronoUnit.SECONDS),
    MINUTELY("MINUTELY", ChronoUnit.MINUTES),
    HOURLY("HOURLY", ChronoUnit.HOURS),
    DAILY("DAILY", ChronoUnit.DAYS),
    WEEKLY("WEEKLY", ChronoUnit.WEEKS),
    MONTHLY("MONTHLY", ChronoUnit.MONTHS),
    YEARLY("YEARLY", ChronoUnit.YEARS);

    val isSubDaily: Boolean get() = this == SECONDLY || this == MINUTELY || this == HOURLY

    override fun toString(): String = keyword
}

/**
 * `BYDAY` 条目：[ordinal] 为 0 表示周期内所有同周几（`MO`），±n 表示第 n 个 / 倒数第 n 个（`2TU` / `-1FR`，
 * 序数仅在 MONTHLY / YEARLY 下有意义，见 RFC 5545 §3.3.10 对 BYDAY 的约束）。
 */
data class WeekDayNum(val ordinal: Int, val day: DayOfWeek) {
    val keyword: String get() = DAY_KEYWORD.getValue(day)

    override fun toString(): String = if (ordinal == 0) keyword else "$ordinal$keyword"

    companion object {
        val DAY_KEYWORD: Map<DayOfWeek, String> = linkedMapOf(
            DayOfWeek.MONDAY to "MO", DayOfWeek.TUESDAY to "TU", DayOfWeek.WEDNESDAY to "WE", DayOfWeek.THURSDAY to "TH",
            DayOfWeek.FRIDAY to "FR", DayOfWeek.SATURDAY to "SA", DayOfWeek.SUNDAY to "SU",
        )
        private val PATTERN = Regex("^([+-]?\\d+)?(MO|TU|WE|TH|FR|SA|SU)$", RegexOption.IGNORE_CASE)

        fun parse(text: String): WeekDayNum {
            val m = PATTERN.matchEntire(text.trim()) ?: throw IllegalArgumentException("非法 RRULE: 无法识别 BYDAY 值「$text」")
            val ordGroup = m.groupValues[1]
            // RFC 5545 ordwk 为 ±1..53，显式 0 非法；省略序数即 0（每个该周几）
            val ord = if (ordGroup.isEmpty()) 0 else ordGroup.toIntOrNull()?.takeIf { it in -53..-1 || it in 1..53 }
                ?: throw IllegalArgumentException("非法 RRULE: BYDAY 序数超出范围「$text」")
            val day = DAY_KEYWORD.entries.first { it.value == m.groupValues[2].uppercase() }.key
            return WeekDayNum(ord, day)
        }
    }
}

/** RRULE 的 UNTIL 值（与 [IcsDateTime] 解耦）。RFC 5545 要求与 DTSTART 同值类型，本模型两者都保留。 */
sealed interface RruleUntil {
    /** DATE 形态（`20261231`）：按民用日期比较，含当日。 */
    data class OnDate(val date: LocalDate) : RruleUntil

    /**
     * DATE-TIME 形态（`20261231T235959Z`）：[zone] 为 UTC（带 `Z`）或 null（浮动形态，展开时按事件时区解析）。
     * 比较时刻 = [toInstant]，含该时刻。
     */
    data class AtTime(val localDateTime: LocalDateTime, val zone: ZoneId?) : RruleUntil {
        fun toInstant(eventZone: ZoneId): Instant = localDateTime.atZone(zone ?: eventZone).toInstant()
    }
}

/**
 * 解析后的 RRULE（RFC 5545 §3.3.10）。
 *
 * - 未识别的片段保留在 [raw]（键大写；重复出现的片段以逗号合并），不影响解析；
 * - 已知片段取值非法（非数字、越界、未知 FREQ/WKST/BYDAY）则 [parse] 抛 `IllegalArgumentException`；
 * - COUNT 与 UNTIL 同时出现时按宽容处理：两者都保留，展开时任一达到即停止。
 */
data class Rrule(
    val freq: RruleFreq,
    val interval: Int = 1,
    val count: Int? = null,
    val until: RruleUntil? = null,
    val byDay: List<WeekDayNum> = emptyList(),
    val byMonthDay: List<Int> = emptyList(),
    val byYearDay: List<Int> = emptyList(),
    val byWeekNo: List<Int> = emptyList(),
    val byMonth: List<Int> = emptyList(),
    val bySetPos: List<Int> = emptyList(),
    val wkst: DayOfWeek = DayOfWeek.MONDAY,
    val raw: Map<String, String> = emptyMap(),
) {
    /** 是否有 COUNT/UNTIL 限制。 */
    val isBounded: Boolean get() = count != null || until != null

    companion object {
        private val supportedParts = setOf(
            "FREQ", "INTERVAL", "COUNT", "UNTIL", "BYDAY", "BYMONTHDAY", "BYYEARDAY",
            "BYWEEKNO", "BYMONTH", "BYSETPOS", "WKST",
        )
        private val PART_NAME = Regex("[A-Z0-9-]+")
        private val UNTIL_PATTERN = Regex("^(\\d{8})(?:T(\\d{4}|\\d{6})(Z)?)?$", RegexOption.IGNORE_CASE)

        /**
         * 解析 RRULE 文本（大小写不敏感、允许任意片段顺序与空白）。
         * @throws IllegalArgumentException 文本非法时，消息以 `非法 RRULE: ` 开头。
         */
        fun parse(text: String): Rrule = parse(text, allDay = null)

        /** 组装和展开使用同一规则白名单，旧编辑器继续使用宽容的 parse。 */
        internal fun parseForSeries(text: String, allDay: Boolean): Rrule =
            try {
                parse(text, allDay)
            } catch (error: RruleValidationException) {
                throw error
            } catch (error: IllegalArgumentException) {
                throw RruleValidationException(StopReason.INVALID_DATA, error)
            }

        private fun parse(text: String, allDay: Boolean?): Rrule {
            fun bad(msg: String): Nothing = throw IllegalArgumentException("非法 RRULE: $msg「$text」")
            val body = text.trim().removeSurrounding("\"")
            if (body.isEmpty()) bad("内容为空")
            val parts = ArrayList<Pair<String, String>>()
            for (piece in body.split(';')) {
                if (piece.isBlank()) continue
                val eq = piece.indexOf('=')
                if (eq <= 0) bad("无法识别的片段「$piece」")
                val key = piece.substring(0, eq).trim().uppercase()
                val value = piece.substring(eq + 1).trim()
                if (allDay != null && (!PART_NAME.matches(key) || value.isEmpty())) bad("非法片段「$piece」")
                parts += key to value
            }
            val raw = LinkedHashMap<String, String>()
            for ((k, v) in parts) raw[k] = if (raw.containsKey(k)) raw[k] + "," + v else v
            if (allDay != null) {
                if (parts.size != raw.size || raw.keys.any { it !in supportedParts }) unsupportedRule()
                val frequency = raw["FREQ"] ?: bad("缺少 FREQ")
                if (!PART_NAME.matches(frequency.uppercase())) bad("非法 FREQ")
                if (RruleFreq.entries.none { it.keyword.equals(frequency, ignoreCase = true) }) unsupportedRule()
                if (raw.any { (key, value) -> key.startsWith("BY") && value.split(',').any { it.isBlank() } }) {
                    bad("BY 列表包含空值")
                }
            }
            fun scalar(key: String): String? = parts.lastOrNull { it.first == key }?.second
            fun list(key: String): List<String> =
                parts.filter { it.first == key }.flatMap { it.second.split(',') }.map { it.trim() }.filter { it.isNotEmpty() }
            fun ints(values: List<String>, name: String, maxAbs: Int): List<Int> = values.map { v ->
                val n = v.toIntOrNull() ?: bad("$name 值非整数「$v」")
                if (n == 0 || n !in -maxAbs..maxAbs) bad("$name 值超出范围「$v」")
                n
            }

            val freq = scalar("FREQ")?.let { f -> RruleFreq.entries.firstOrNull { it.keyword == f.uppercase() } } ?: bad("缺少或无法识别 FREQ")
            val interval = scalar("INTERVAL")?.let { it.toIntOrNull() ?: bad("INTERVAL 非整数「$it」") } ?: 1
            if (interval < 1) bad("INTERVAL 必须 ≥ 1")
            val count = scalar("COUNT")?.let { it.toIntOrNull() ?: bad("COUNT 非整数「$it」") }
            if (count != null && count < 1) bad("COUNT 必须 ≥ 1")
            val until = scalar("UNTIL")?.let { parseUntil(it) ?: bad("无法识别 UNTIL「$it」") }
            val byDay = list("BYDAY").map { WeekDayNum.parse(it) }
            val byMonthDay = ints(list("BYMONTHDAY"), "BYMONTHDAY", 31)
            val byYearDay = ints(list("BYYEARDAY"), "BYYEARDAY", 366)
            val byWeekNo = ints(list("BYWEEKNO"), "BYWEEKNO", 53)
            val byMonth = ints(list("BYMONTH"), "BYMONTH", 12).map { if (it < 0) bad("BYMONTH 值超出范围「$it」") else it }
            val bySetPos = ints(list("BYSETPOS"), "BYSETPOS", if (allDay == null) Int.MAX_VALUE else 366)
            val wkst = scalar("WKST")?.let { w -> WeekDayNum.DAY_KEYWORD.entries.firstOrNull { it.value == w.uppercase() }?.key ?: bad("无法识别 WKST「$w」") }
                ?: DayOfWeek.MONDAY
            if (allDay != null) {
                val hasOrdinal = byDay.any { it.ordinal != 0 }
                if ((allDay && freq.isSubDaily) ||
                    (count != null && until != null) ||
                    (byWeekNo.isNotEmpty() && freq != RruleFreq.YEARLY) ||
                    (byYearDay.isNotEmpty() && freq in setOf(RruleFreq.DAILY, RruleFreq.WEEKLY, RruleFreq.MONTHLY)) ||
                    (byMonthDay.isNotEmpty() && freq == RruleFreq.WEEKLY) ||
                    (hasOrdinal && (freq !in setOf(RruleFreq.MONTHLY, RruleFreq.YEARLY) || byWeekNo.isNotEmpty())) ||
                    (bySetPos.isNotEmpty() && raw.keys.none { it.startsWith("BY") && it != "BYSETPOS" })
                ) unsupportedRule()
            }
            return Rrule(freq, interval, count, until, byDay, byMonthDay, byYearDay, byWeekNo, byMonth, bySetPos, wkst, raw)
        }

        private fun parseUntil(text: String): RruleUntil? {
            val m = UNTIL_PATTERN.matchEntire(text.trim()) ?: return null
            // 月/日/时刻越界时 java.time 抛 DateTimeException，统一视为无法识别
            return runCatching {
                val year = m.groupValues[1].substring(0, 4).toInt()
                if (year !in 1..9999) return null
                val date = LocalDate.of(year, m.groupValues[1].substring(4, 6).toInt(), m.groupValues[1].substring(6, 8).toInt())
                val time = m.groupValues[2]
                if (time.isEmpty()) return@runCatching RruleUntil.OnDate(date)
                val hour = time.substring(0, 2).toInt()
                val minute = time.substring(2, 4).toInt()
                val second = if (time.length == 6) time.substring(4, 6).toInt() else 0
                RruleUntil.AtTime(
                    LocalDateTime.of(date, java.time.LocalTime.of(hour, minute, if (second == 60) 59 else second)),
                    if (m.groupValues[3].isNotEmpty()) java.time.ZoneOffset.UTC else null,
                )
            }.getOrNull()
        }
    }
}

internal class RruleValidationException(val reason: StopReason, cause: Throwable? = null) : IllegalArgumentException(cause)

private fun unsupportedRule(): Nothing = throw RruleValidationException(StopReason.UNSUPPORTED)
