package cn.vectory.calwidget.core.storage

import cn.vectory.calwidget.core.ical.AlarmTrigger
import cn.vectory.calwidget.core.ical.IcsEditor
import cn.vectory.calwidget.core.ical.ParsedVEvent
import cn.vectory.calwidget.core.model.Event
import cn.vectory.calwidget.core.model.EventDraft
import cn.vectory.calwidget.core.model.EventTiming
import cn.vectory.calwidget.core.model.ReminderSpec
import cn.vectory.calwidget.core.model.RruleEdit
import cn.vectory.calwidget.core.series.DateRange
import cn.vectory.calwidget.core.series.InstantRange
import cn.vectory.calwidget.core.series.ResourceZoneResolver
import cn.vectory.calwidget.core.series.componentSpan
import java.time.ZoneId

/**
 * 由事件行重建可编辑草稿（UI 完整编辑器与跨日历移动 [EventRepository.move] 共用）。
 *
 * - 重复规则：原 VEVENT 含 RRULE 或 RDATE 时一律 [RruleEdit.KeepOriginal]（原文不丢），否则 [RruleEdit.None]。
 * - 提醒：仅映射「相对 DTSTART 的 DISPLAY 提醒」；定时事件只接受 DTSTART 之前的触发（[ReminderSpec.BeforeStart]，分钟数向零截断），
 *   全天事件按设备时区换算为 [ReminderSpec.AllDayAt]。相对 DTEND、绝对时间或非 DISPLAY 的 VALARM 不进入草稿（仍保留在 icalendar_data 中，
 *   但调用方若用 [IcsEditor.update] 重写需注意它们会随草稿重写而丢失，见 [IcsEditor.replaceDisplayAlarms]）。
 * - [preserveOriginalAlarms] 为 `true`（跨日历移动等「内容不变」的场景）时草稿携带 [EventDraft.preserveOriginalAlarms]，
 *   [IcsEditor.update] 不用上面映射出的 [reminders] 重写提醒，而是原样保留全部既有 VALARM（双同刻提醒、未知属性与折行都不会被捏平/丢弃）。
 */
fun draftOf(
    event: Event, icsEditor: IcsEditor, systemZone: ZoneId = ZoneId.systemDefault(), preserveOriginalAlarms: Boolean = false,
): EventDraft {
    val resource = icsEditor.parse(event.icalendarData, systemZone)
    val parsed = resource.mainEvent(event.uid)
        ?: throw IllegalArgumentException("事件 ${event.id} 的 icalendar_data 不含 VEVENT")
    return draftOfParsed(parsed, event.summary, systemZone, ResourceZoneResolver(resource.vtimezones), preserveOriginalAlarms)
}

private fun draftOfParsed(
    v: ParsedVEvent, fallbackSummary: String, systemZone: ZoneId, zones: ResourceZoneResolver, preserveOriginalAlarms: Boolean = false,
): EventDraft {
    val timing = when (val span = v.componentSpan(systemZone, zones::resolve)) {
        is DateRange -> EventTiming.AllDay(span.start, span.endExcl)
        is InstantRange -> EventTiming.Timed(span.start, span.endExcl, floating = !v.dtStart.isUtc && v.dtStart.tzid == null)
    }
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
        preserveOriginalAlarms = preserveOriginalAlarms,
    )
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
