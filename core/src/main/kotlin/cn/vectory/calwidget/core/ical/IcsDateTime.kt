package cn.vectory.calwidget.core.ical

import java.util.Locale
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/**
 * iCalendar 日期/日期时间值的原始形态（保留参数，供无损编辑），语义解析经 [resolve]。
 *
 * - [isDateOnly]=true：`VALUE=DATE`，[raw] 形如 `20260101`
 * - [isUtc]=true：UTC 时间，[raw] 以 `Z` 结尾
 * - [tzid] 非空：`TZID=` 参数指定的 IANA/自定义时区（解析顺序见 TimezoneResolver）
 * - 其余：浮动时间（按当前设备时区解释）
 */
data class IcsDateTime(
    val raw: String,
    val tzid: String? = null,
    val isDateOnly: Boolean = false,
    val isUtc: Boolean = false,
) {
    /** 仅含值类型的参数串（`;VALUE=DATE` / `;TZID=…` / 空），供编辑器整体替换 DTSTART/DTEND 参数。 */
    val paramSuffix: String
        get() = when {
            isDateOnly -> ";VALUE=DATE"
            tzid != null -> ";TZID=$tzid"
            else -> ""
        }

    val localDate: LocalDate get() = LocalDate.of(raw.substring(0, 4).toInt(), raw.substring(4, 6).toInt(), raw.substring(6, 8).toInt())

    /** 本地墙上时间 `HHMMSS`（浮动/TZID 值），日期时间值形如 `20260101T093000`。 */
    val localTimeText: String? get() = if (isDateOnly) null else raw.substring(9)

    /** 解析为绝对语义；浮动时间按 [systemZone] 解释。全天值无绝对语义，用 [dayZone] 的 00:00 代表（仅供索引）。 */
    fun resolve(systemZone: ZoneId, dayZone: ZoneId = systemZone, zoneOfTzid: (String) -> ZoneId?): ResolvedDateTime {
        if (isDateOnly) return ResolvedDateTime.DateOnly(localDate, dayZone)
        val date = localDate
        val t = localTimeText ?: "000000"
        val h = t.substring(0, 2).toInt(); val m = t.substring(2, 4).toInt(); val s = t.substring(4, 6).toInt()
        if (isUtc) return ResolvedDateTime.AtInstant(Instant.parse("${raw.substring(0, 4)}-${raw.substring(4, 6)}-${raw.substring(6, 8)}T${t.substring(0, 2)}:${t.substring(2, 4)}:${t.substring(4, 6)}Z"), ZoneId.of("UTC"))
        val zdt = date.atTime(h, m, s).atZone(tzid?.let(zoneOfTzid) ?: systemZone)
        return ResolvedDateTime.AtInstant(zdt.toInstant(), zdt.zone)
    }

    companion object {
        fun ofDate(date: LocalDate) = IcsDateTime(String.format(Locale.ROOT, "%04d%02d%02d", date.year, date.monthValue, date.dayOfMonth), isDateOnly = true)

        fun ofInstantUtc(instant: Instant): IcsDateTime {
            val z = instant.atZone(ZoneId.of("UTC"))
            return IcsDateTime(String.format(Locale.ROOT, "%04d%02d%02dT%02d%02d%02dZ", z.year, z.monthValue, z.dayOfMonth, z.hour, z.minute, z.second), isUtc = true)
        }

        fun ofFloating(dateTime: java.time.LocalDateTime) =
            IcsDateTime(String.format(Locale.ROOT, "%04d%02d%02dT%02d%02d%02d", dateTime.year, dateTime.monthValue, dateTime.dayOfMonth, dateTime.hour, dateTime.minute, dateTime.second))

        fun ofZoned(dateTime: java.time.ZonedDateTime, tzid: String) = ofFloating(dateTime.toLocalDateTime()).copy(tzid = tzid)
    }
}

/** 解析后的时间语义。 */
sealed interface ResolvedDateTime {
    /** 全天日期；[dayZone] 仅用于换算「本地 00:00」索引毫秒。 */
    data class DateOnly(val date: LocalDate, val dayZone: ZoneId) : ResolvedDateTime {
        val startInstant: Instant get() = date.atStartOfDay(dayZone).toInstant()
    }

    /** 带时间的绝对时刻；[zone] 是该值所属时区（UTC 值为 `UTC`，浮动值为解释用系统时区）。 */
    data class AtInstant(val instant: Instant, val zone: ZoneId) : ResolvedDateTime
}
