package cn.vectory.calwidget.core.ical

import java.time.Duration
import java.time.Instant
import java.time.ZoneId

/** VALARM 的触发器。 */
sealed interface AlarmTrigger {
    /** 相对 DTSTART（`RELATED=START`）或 DTEND（`RELATED=END`）的偏移；负值=提前。 */
    data class Relative(val duration: Duration, val relatedStart: Boolean) : AlarmTrigger

    /** 绝对时刻（TRIGGER 为 DATE-TIME）。 */
    data class Absolute(val instant: Instant, val zone: ZoneId) : AlarmTrigger
}

/** 解析后的 VALARM。非 DISPLAY 的（AUDIO/EMAIL）仅保留原文，不参与提醒调度。 */
data class ParsedValarm(
    val action: String?,
    val trigger: AlarmTrigger?,
    val description: String?,
) {
    val isDisplay: Boolean get() = action?.equals("DISPLAY", ignoreCase = true) == true
}

/**
 * 解析后的 VEVENT 语义视图（未知属性行仍完整保留在 IcsDocument 中）。
 */
data class ParsedVEvent(
    val uid: String,
    val summary: String,
    val description: String?,
    val location: String?,
    val dtStart: IcsDateTime,
    val dtEnd: IcsDateTime?,
    /** 原始 DURATION 文本（如 `PT1H30M` / `P1D`），存在且 dtEnd 为空时由其推导结束。 */
    val duration: String?,
    val rrule: String?,
    val rdates: List<IcsDateTime>,
    val exdates: List<IcsDateTime>,
    /** 本组件若为分离例外（RECURRENCE-ID），记录其所指的实例起始。 */
    val recurrenceId: IcsDateTime?,
    val alarms: List<ParsedValarm>,
    val sequence: Int?,
    val status: String?,
    /** 原文含 DTEND，即使该结束值无法解析。 */
    val hasExplicitEnd: Boolean = dtEnd != null,
    /** 解码后的 SUMMARY 等文本已反转义；`X-` 扩展属性不在语义视图内。 */
) {
    val hasDuration: Boolean get() = duration != null

    /** 本应用管理的显示提醒（DISPLAY VALARM）。 */
    val displayAlarms: List<ParsedValarm> get() = alarms.filter { it.isDisplay }
}

/** 解析后的 VCALENDAR：主组件 + 嵌入的 VTIMEZONE 定义（TZID → 原文），供 TimezoneResolver 兜底。 */
data class ParsedCalendar(
    val events: List<ParsedVEvent>,
    val vtimezones: Map<String, String>,
    val prodId: String?,
) {
    /** 主 VEVENT：按 [uid] 且无 RECURRENCE-ID 优先；找不到时取第一个无 RECURRENCE-ID 的；再退化为第一个。 */
    fun mainEvent(uid: String? = null): ParsedVEvent? =
        events.firstOrNull { it.recurrenceId == null && (uid == null || it.uid == uid) }
            ?: events.firstOrNull { it.recurrenceId == null }
            ?: events.firstOrNull()
}
