package cn.vectory.calwidget.core.storage

import cn.vectory.calwidget.core.ical.AlarmTrigger
import cn.vectory.calwidget.core.ical.EventIndex
import cn.vectory.calwidget.core.ical.IcsDateTime
import cn.vectory.calwidget.core.ical.IcsEditor
import cn.vectory.calwidget.core.ical.ParsedCalendar
import cn.vectory.calwidget.core.ical.ParsedVEvent
import cn.vectory.calwidget.core.ical.ParsedValarm
import cn.vectory.calwidget.core.ical.ResolvedDateTime
import cn.vectory.calwidget.core.model.EventDraft
import cn.vectory.calwidget.core.model.EventTiming
import cn.vectory.calwidget.core.model.ReminderSpec
import cn.vectory.calwidget.core.model.RruleEdit
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * 测试用最小 IcsEditor：生成/改写一份可被自己解析的 VCALENDAR，记录调用日志；
 * 只覆盖仓储测试需要的语义（UID/SEQUENCE/DTSTART/DTEND/RRULE/EXDATE/RECURRENCE-ID/DISPLAY VALARM）。
 */
class FakeIcsEditor : IcsEditor {
    val calls = mutableListOf<String>()
    var lastUpdateOldIcs: String? = null

    private data class V(
        var uid: String,
        var summary: String,
        var description: String?,
        var location: String?,
        var dtStart: IcsDateTime,
        var dtEnd: IcsDateTime?,
        var duration: String?,
        var rrule: String?,
        val rdates: MutableList<IcsDateTime>,
        val exdates: MutableList<IcsDateTime>,
        var recurrenceId: IcsDateTime?,
        val alarms: MutableList<ParsedValarm>,
        var sequence: Int,
        var status: String?,
    )

    override fun parse(ics: String): ParsedCalendar {
        val events = mutableListOf<V>()
        var cur: V? = null
        var inAlarm = false
        var aAction: String? = null
        var aTrigger: AlarmTrigger? = null
        var aDesc: String? = null
        var prodId: String? = null
        for (raw in ics.lines()) {
            val line = raw.trim()
            if (line.isEmpty()) continue
            val colon = line.indexOf(':')
            val head = line.substring(0, colon)
            val params = head.split(';').drop(1)
            val name = head.substringBefore(';')
            val value = line.substring(colon + 1)
            when (name) {
                "BEGIN" -> when (value) {
                    "VEVENT" -> cur = V("", "", null, null, IcsDateTime.ofDate(java.time.LocalDate.EPOCH), null, null, null, mutableListOf(), mutableListOf(), null, mutableListOf(), 0, null)
                    "VALARM" -> inAlarm = true
                }
                "END" -> when (value) {
                    "VEVENT" -> cur?.let { events += it }
                    "VALARM" -> {
                        cur?.alarms?.add(ParsedValarm(aAction, aTrigger, aDesc))
                        inAlarm = false; aAction = null; aTrigger = null; aDesc = null
                    }
                }
                "PRODID" -> prodId = value
                else -> if (inAlarm) {
                    when (name) {
                        "ACTION" -> aAction = value
                        "TRIGGER" -> aTrigger = parseTrigger(params, value)
                        "DESCRIPTION" -> aDesc = value
                    }
                } else cur?.let { v ->
                    when (name) {
                        "UID" -> v.uid = value
                        "SUMMARY" -> v.summary = value
                        "DESCRIPTION" -> v.description = value
                        "LOCATION" -> v.location = value
                        "DTSTART" -> v.dtStart = dateTime(params, value)
                        "DTEND" -> v.dtEnd = dateTime(params, value)
                        "DURATION" -> v.duration = value
                        "RRULE" -> v.rrule = value
                        "RDATE" -> value.split(',').forEach { v.rdates += dateTime(params, it) }
                        "EXDATE" -> value.split(',').forEach { v.exdates += dateTime(params, it) }
                        "RECURRENCE-ID" -> v.recurrenceId = dateTime(params, value)
                        "SEQUENCE" -> v.sequence = value.toInt()
                        "STATUS" -> v.status = value
                    }
                }
            }
        }
        return ParsedCalendar(events.map { it.toParsed() }, emptyMap(), prodId)
    }

    override fun index(ics: String, uid: String?, systemZone: ZoneId): EventIndex {
        val v = main(ics, uid)
        val start = v.dtStart.resolve(systemZone, zoneOfTzid = { null })
        val allDay = v.dtStart.isDateOnly
        val startMs: Long
        val endMs: Long
        var sDate: java.time.LocalDate? = null
        var eDate: java.time.LocalDate? = null
        when (start) {
            is ResolvedDateTime.DateOnly -> {
                val end = allDayEnd(start.date, v)
                startMs = start.startInstant.toEpochMilli()
                endMs = end.atStartOfDay(systemZone).toInstant().toEpochMilli()
                sDate = start.date
                eDate = end
            }
            is ResolvedDateTime.AtInstant -> {
                val end = (v.dtEnd?.resolve(systemZone, zoneOfTzid = { null }) as? ResolvedDateTime.AtInstant)?.instant
                    ?: start.instant.plus(v.duration?.let { Duration.parse(it) } ?: Duration.ZERO)
                startMs = start.instant.toEpochMilli()
                endMs = end.toEpochMilli()
            }
        }
        val reminders = v.displayAlarms.mapNotNull { a ->
            (a.trigger as? AlarmTrigger.Relative)?.takeIf { it.relatedStart }?.let { (-it.duration.toMinutes()).toInt() }
        }
        return EventIndex(
            summary = v.summary, description = v.description, location = v.location, isAllDay = allDay,
            startEpochMs = startMs, endEpochMs = endMs, allDayStartDate = sDate, allDayEndDateExcl = eDate,
            timezoneId = v.dtStart.tzid, isFloating = !allDay && !v.dtStart.isUtc && v.dtStart.tzid == null,
            rrule = v.rrule, recurrenceId = v.recurrenceId?.raw, reminderMinutes = reminders.minOrNull(),
        )
    }

    override fun create(draft: EventDraft, uid: String, now: Instant): String {
        calls += "create($uid)"
        val v = V(uid, draft.summary, draft.description, draft.location, timingStart(draft), timingEnd(draft), null, null, mutableListOf(), mutableListOf(), null, mutableListOf(), 0, null)
        applyRecurrence(v, draft.recurrence, draft.timing is EventTiming.AllDay)
        v.alarms += draft.reminders.map { alarmOf(it) }
        return render(listOf(v), now)
    }

    override fun update(ics: String, uid: String?, draft: EventDraft, now: Instant, systemZone: ZoneId): String {
        calls += "update(${uid ?: "*"})"
        lastUpdateOldIcs = ics
        val cal = parse(ics)
        val main = cal.mainEvent(uid) ?: throw IllegalArgumentException("ics without VEVENT")
        val mainV = V(
            main.uid, draft.summary, draft.description, draft.location, timingStart(draft), timingEnd(draft), null, main.rrule,
            main.rdates.toMutableList(), main.exdates.toMutableList(), main.recurrenceId,
            main.alarms.filter { !it.isDisplay }.toMutableList(), (main.sequence ?: 0) + 1, main.status,
        )
        applyRecurrence(mainV, draft.recurrence, draft.timing is EventTiming.AllDay)
        mainV.alarms += draft.reminders.map { alarmOf(it) }
        val others = cal.events.filter { it !== main }.map { toV(it) }
        return render(others + mainV, now)
    }

    override fun addExdate(ics: String, uid: String?, occurrenceStart: Instant, systemZone: ZoneId, allDayDate: LocalDate?): String {
        val main = main(ics, uid)
        val value = if (main.dtStart.isDateOnly) {
            DateTimeFormatter.ofPattern("yyyyMMdd").format(allDayDate ?: occurrenceStart.atZone(systemZone).toLocalDate())
        } else {
            DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'").format(occurrenceStart.atZone(ZoneId.of("UTC")))
        }
        calls += "addExdate(${main.uid}, $value)"
        val v = toV(main)
        v.exdates += dateTime(emptyList(), value)
        v.sequence = (main.sequence ?: 0) + 1
        val others = parse(ics).events.filter { it !== main }.map { toV(it) }
        return render(others + v, Instant.now())
    }

    override fun replaceDisplayAlarms(ics: String, uid: String?, reminders: List<ReminderSpec>, allDay: Boolean, now: Instant, systemZone: ZoneId): String {
        calls += "replaceDisplayAlarms(${uid ?: "*"})"
        val main = main(ics, uid)
        val v = toV(main)
        v.alarms.removeAll { it.isDisplay }
        v.alarms += reminders.map { alarmOf(it) }
        v.sequence = (main.sequence ?: 0) + 1
        val others = parse(ics).events.filter { it !== main }.map { toV(it) }
        return render(others + v, now)
    }

    // ---- helpers ----

    private fun main(ics: String, uid: String?): ParsedVEvent = parse(ics).mainEvent(uid) ?: throw IllegalArgumentException("ics without VEVENT")

    private fun applyRecurrence(v: V, edit: RruleEdit, allDay: Boolean) {
        when (edit) {
            RruleEdit.None -> { v.rrule = null }
            is RruleEdit.Preset -> { v.rrule = edit.preset.toRruleText(allDay) }
            RruleEdit.KeepOriginal -> Unit
        }
    }

    private fun toV(p: ParsedVEvent) = V(
        p.uid, p.summary, p.description, p.location, p.dtStart, p.dtEnd, p.duration, p.rrule, p.rdates.toMutableList(), p.exdates.toMutableList(),
        p.recurrenceId, p.alarms.toMutableList(), p.sequence ?: 0, p.status,
    )

    private fun V.toParsed() = ParsedVEvent(
        uid, summary, description, location, dtStart, dtEnd, duration, rrule, rdates.toList(), exdates.toList(), recurrenceId, alarms.toList(), sequence, status,
    )

    private fun allDayEnd(start: java.time.LocalDate, v: ParsedVEvent): java.time.LocalDate {
        (v.dtEnd?.takeIf { it.isDateOnly })?.let { return it.localDate }
        v.duration?.let { return start.plusDays(Duration.parse(it).toDays()) }
        return start.plusDays(1)
    }

    private fun parseTrigger(params: List<String>, value: String): AlarmTrigger {
        if (!params.contains("RELATED=END") && value.length == 16 && value.endsWith("Z")) {
            return AlarmTrigger.Absolute(
                java.time.LocalDateTime.parse(value, DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'")).toInstant(java.time.ZoneOffset.UTC),
                ZoneId.of("UTC"),
            )
        }
        return AlarmTrigger.Relative(Duration.parse(value), relatedStart = !params.contains("RELATED=END"))
    }

    private fun dateTime(params: List<String>, value: String): IcsDateTime {
        val dateOnly = params.contains("VALUE=DATE") || value.length == 8
        return IcsDateTime(value, tzid = params.firstOrNull { it.startsWith("TZID=") }?.substring(5), isDateOnly = dateOnly, isUtc = value.endsWith("Z"))
    }

    private fun timingStart(d: EventDraft): IcsDateTime = when (val t = d.timing) {
        is EventTiming.AllDay -> IcsDateTime.ofDate(t.startDate)
        is EventTiming.Timed -> if (t.floating) IcsDateTime.ofFloating(t.start.atZone(ZoneId.systemDefault()).toLocalDateTime()) else IcsDateTime.ofInstantUtc(t.start)
    }

    private fun timingEnd(d: EventDraft): IcsDateTime = when (val t = d.timing) {
        is EventTiming.AllDay -> IcsDateTime.ofDate(t.endDateExcl)
        is EventTiming.Timed -> if (t.floating) IcsDateTime.ofFloating(t.end.atZone(ZoneId.systemDefault()).toLocalDateTime()) else IcsDateTime.ofInstantUtc(t.end)
    }

    private fun alarmOf(spec: ReminderSpec): ParsedValarm = when (spec) {
        is ReminderSpec.BeforeStart -> ParsedValarm("DISPLAY", AlarmTrigger.Relative(Duration.ofMinutes(-spec.minutes.toLong()), relatedStart = true), spec.minutes.toString())
        is ReminderSpec.AllDayAt -> ParsedValarm("DISPLAY", AlarmTrigger.Relative(Duration.ofMinutes(spec.dayOffset * 1440L + spec.time.hour * 60L + spec.time.minute.toLong()), relatedStart = true), "${spec.dayOffset}/${spec.time}")
    }

    private fun render(events: List<V>, now: Instant): String {
        val sb = StringBuilder()
        sb.append("BEGIN:VCALENDAR\r\nVERSION:2.0\r\nPRODID:-//CalWidget//Test//ZH\r\n")
        for (v in events) {
            sb.append("BEGIN:VEVENT\r\n")
            sb.append("UID:").append(v.uid).append("\r\n")
            sb.append("DTSTAMP:").append(fmt(IcsDateTime.ofInstantUtc(now).raw)).append("\r\n")
            sb.append("SEQUENCE:").append(v.sequence).append("\r\n")
            sb.append("SUMMARY:").append(v.summary).append("\r\n")
            v.description?.let { sb.append("DESCRIPTION:").append(it).append("\r\n") }
            v.location?.let { sb.append("LOCATION:").append(it).append("\r\n") }
            sb.append(dtLine("DTSTART", v.dtStart))
            v.dtEnd?.let { sb.append(dtLine("DTEND", it)) }
            v.duration?.let { sb.append("DURATION:").append(it).append("\r\n") }
            v.recurrenceId?.let { sb.append(dtLine("RECURRENCE-ID", it)) }
            v.rrule?.let { sb.append("RRULE:").append(it).append("\r\n") }
            if (v.rdates.isNotEmpty()) sb.append(dtLine("RDATE", v.rdates.first(), v.rdates.joinToString(",") { it.raw }))
            if (v.exdates.isNotEmpty()) sb.append(dtLine("EXDATE", v.exdates.first(), v.exdates.joinToString(",") { it.raw }))
            v.status?.let { sb.append("STATUS:").append(it).append("\r\n") }
            for (a in v.alarms) {
                sb.append("BEGIN:VALARM\r\n")
                sb.append("ACTION:").append(a.action ?: "DISPLAY").append("\r\n")
                a.trigger?.let { tr ->
                    when (tr) {
                        is AlarmTrigger.Relative -> sb.append("TRIGGER").append(if (tr.relatedStart) "" else ";RELATED=END").append(':').append(tr.duration).append("\r\n")
                        is AlarmTrigger.Absolute -> sb.append("TRIGGER;VALUE=DATE-TIME:").append(fmt(IcsDateTime.ofInstantUtc(tr.instant).raw)).append("\r\n")
                    }
                }
                a.description?.let { sb.append("DESCRIPTION:").append(it).append("\r\n") }
                sb.append("END:VALARM\r\n")
            }
            sb.append("END:VEVENT\r\n")
        }
        sb.append("END:VCALENDAR\r\n")
        return sb.toString()
    }

    private fun dtLine(name: String, value: IcsDateTime, raw: String = value.raw): String {
        val sb = StringBuilder(name)
        when {
            value.isDateOnly -> sb.append(";VALUE=DATE")
            value.tzid != null -> sb.append(";TZID=").append(value.tzid)
        }
        return sb.append(':').append(raw).append("\r\n").toString()
    }

    /** ISO 基本格式已由 [IcsDateTime] 生成，这里只做占位以保持渲染路径单一。 */
    private fun fmt(raw: String) = raw
}
