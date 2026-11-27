package cn.vectory.calwidget.core.storage

import cn.vectory.calwidget.core.ical.AlarmTrigger
import cn.vectory.calwidget.core.ical.IcsEditor
import cn.vectory.calwidget.core.ical.ParsedVEvent
import cn.vectory.calwidget.core.ical.ResolvedDateTime
import cn.vectory.calwidget.core.model.Event
import cn.vectory.calwidget.core.model.EventDraft
import cn.vectory.calwidget.core.model.EventTiming
import cn.vectory.calwidget.core.model.ReminderSpec
import cn.vectory.calwidget.core.model.RruleEdit
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/**
 * 由事件行重建可编辑草稿（UI 完整编辑器与跨日历移动 [EventRepository.move] 共用）。
 *
 * - 重复规则：原 VEVENT 含 RRULE 或 RDATE 时一律 [RruleEdit.KeepOriginal]（原文不丢），否则 [RruleEdit.None]。
 * - 提醒：仅映射「相对 DTSTART 的 DISPLAY 提醒」；定时事件只接受 DTSTART 之前的触发（[ReminderSpec.BeforeStart]，分钟数向零截断），
 *   全天事件按设备时区换算为 [ReminderSpec.AllDayAt]。相对 DTEND、绝对时间或非 DISPLAY 的 VALARM 不进入草稿（仍保留在 icalendar_data 中，
 *   但调用方若用 [IcsEditor.update] 重写需注意它们会随草稿重写而丢失，见 [IcsEditor.replaceDisplayAlarms]）。
 */
fun draftOf(event: Event, icsEditor: IcsEditor, systemZone: ZoneId = ZoneId.systemDefault()): EventDraft {
    val parsed = icsEditor.parse(event.icalendarData).mainEvent(event.uid)
        ?: throw IllegalArgumentException("事件 ${event.id} 的 icalendar_data 不含 VEVENT")
    return draftOfParsed(parsed, fallbackSummary = event.summary, systemZone = systemZone)
}

internal fun draftOfParsed(v: ParsedVEvent, fallbackSummary: String, systemZone: ZoneId): EventDraft {
    val timing = timingOf(v, systemZone)
    val recurrence = if (v.rrule != null || v.rdates.isNotEmpty()) RruleEdit.KeepOriginal else RruleEdit.None
    val reminders = remindersOf(v, timing)
    val summary = v.summary.ifBlank { fallbackSummary.ifBlank { "（无标题）" } }
    return EventDraft(
        summary = summary,
        timing = timing,
        description = v.description?.takeIf { it.isNotEmpty() },
        location = v.location?.takeIf { it.isNotEmpty() },
        recurrence = recurrence,
        reminders = reminders,
    )
}

private fun timingOf(v: ParsedVEvent, systemZone: ZoneId): EventTiming {
    val start = v.dtStart.resolve(systemZone, systemZone) { tzid -> runCatching { ZoneId.of(tzid) }.getOrNull() }
    return when (start) {
        is ResolvedDateTime.DateOnly -> EventTiming.AllDay(start.date, allDayEndExcl(start.date, v, systemZone))
        is ResolvedDateTime.AtInstant -> {
            val end: Instant = when (val e = v.dtEnd?.resolve(systemZone, systemZone) { tzid -> runCatching { ZoneId.of(tzid) }.getOrNull() }) {
                is ResolvedDateTime.AtInstant -> e.instant
                is ResolvedDateTime.DateOnly -> e.date.atStartOfDay(systemZone).toInstant()
                null -> start.instant + (v.duration?.let { parseDurationOrNull(it) } ?: Duration.ZERO)
            }
            val floating = !v.dtStart.isDateOnly && !v.dtStart.isUtc && v.dtStart.tzid == null
            EventTiming.Timed(start = start.instant, end = if (end.isAfter(start.instant)) end else start.instant, floating = floating)
        }
    }
}

private fun allDayEndExcl(start: LocalDate, v: ParsedVEvent, systemZone: ZoneId): LocalDate {
    when (val e = v.dtEnd?.resolve(systemZone, systemZone) { tzid -> runCatching { ZoneId.of(tzid) }.getOrNull() }) {
        is ResolvedDateTime.DateOnly -> if (e.date.isAfter(start)) return e.date
        is ResolvedDateTime.AtInstant -> {
            val endDay = e.instant.atZone(systemZone).toLocalDate()
            if (endDay.isAfter(start)) return endDay
        }
        null -> Unit
    }
    v.duration?.let { d -> parseDurationOrNull(d)?.toDays() }?.let { days -> if (days >= 1) return start.plusDays(days) }
    return start.plusDays(1)
}

private fun remindersOf(v: ParsedVEvent, timing: EventTiming): List<ReminderSpec> {
    val minutes = v.displayAlarms.mapNotNull { alarm ->
        (alarm.trigger as? AlarmTrigger.Relative)?.takeIf { it.relatedStart }?.let { -it.duration.toMinutes() }
    }
    return when (timing) {
        is EventTiming.AllDay -> minutes.map { allDayReminderAt(it) }
        is EventTiming.Timed -> minutes.filter { it >= 0 }.map { ReminderSpec.BeforeStart(it.toInt()) }
    }.distinct().sortedBy { spec ->
        when (spec) {
            is ReminderSpec.BeforeStart -> spec.minutes.toLong()
            is ReminderSpec.AllDayAt -> (spec.dayOffset * 1440L + spec.time.hour * 60L + spec.time.minute) - 1440L
        }
    }
}

/** 全天提醒：DTSTART 为起始日 00:00；`minutes` 为相对 DTSTART 的提前分钟数（负数表示 DTSTART 之后，如当天 09:00 = -540）。 */
private fun allDayReminderAt(minutes: Long): ReminderSpec.AllDayAt {
    val offset: Int
    val minuteOfDay: Int
    if (minutes >= 0) {
        offset = -((minutes + 1439) / 1440).toInt()
        minuteOfDay = ((1440 - minutes % 1440) % 1440).toInt()
    } else {
        val after = -minutes
        offset = (after / 1440).toInt()
        minuteOfDay = (after % 1440).toInt()
    }
    return ReminderSpec.AllDayAt(dayOffset = offset, time = java.time.LocalTime.of(minuteOfDay / 60, minuteOfDay % 60))
}

/** RFC 5545 DURATION 的最小解析（支持 `PnW`，其余交给 java.time.Duration.parse）。 */
internal fun parseDurationOrNull(text: String): Duration? {
    val weekly = Regex("^([+-]?)P(\\d+)W$").matchEntire(text.trim()) ?: return runCatching { Duration.parse(text.trim()) }.getOrNull()
    val days = weekly.groupValues[2].toLong() * 7
    return Duration.ofDays(if (weekly.groupValues[1] == "-") -days else days)
}

