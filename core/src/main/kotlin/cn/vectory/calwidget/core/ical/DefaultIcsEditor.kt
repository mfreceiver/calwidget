package cn.vectory.calwidget.core.ical

import cn.vectory.calwidget.core.model.EventDraft
import cn.vectory.calwidget.core.model.EventTiming
import cn.vectory.calwidget.core.model.ReminderSpec
import cn.vectory.calwidget.core.model.RruleEdit
import cn.vectory.calwidget.core.series.DateRange
import cn.vectory.calwidget.core.series.ExclusionInput
import cn.vectory.calwidget.core.series.InstantRange
import cn.vectory.calwidget.core.series.RecurrenceSlot
import cn.vectory.calwidget.core.series.ResourceZoneResolver
import cn.vectory.calwidget.core.series.compile
import cn.vectory.calwidget.core.series.componentSpan
import cn.vectory.calwidget.core.series.snapshotList
import cn.vectory.calwidget.core.series.snapshotMap
import java.time.Duration
import java.time.Instant
import java.time.LocalDateTime
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset

/**
 * 行保留式外科编辑器（docs/DESIGN.md §1 规则 2、§5.2）。
 *
 * - [parse]：语义视图（VEVENT / VALARM / VTIMEZONE / PRODID）；浮动时间与绝对触发器按 `ZoneId.systemDefault()` 解释；
 * - [index]：按 DESIGN §4.1 DDL 口径推导事件索引列（全天 = 本地 00:00 毫秒；`timezoneId` 为 TZID 解析出的区域 id，
 *   UTC / 浮动 / 全天为 null；`reminderMinutes` = 最早触发的 DISPLAY 提醒相对 DTSTART 的分钟数，提前为正、延后为负，向零取整）；
 * - [create]：生成规范 VCALENDAR（UTC `Z`；`floating=true` 时按传入时区写浮动墙钟，旧重载使用系统默认时区）；
 * - [update] / [replaceDisplayAlarms] / [addExdate]：只替换语义值发生变化的受管属性行，其余行逐字节保留
 *   （未改动行沿用原文折行形态；仅新建 / 改动的行按 75 字节折行）。每次编辑 SEQUENCE+1、刷新 DTSTAMP / LAST-MODIFIED、保留 CREATED。
 *   [addExdate] 接口无 `now` 参数，取 `Instant.now()`；该实例已在 EXDATE 中时原样返回输入。
 *
 * 受管属性：SUMMARY / DESCRIPTION / LOCATION / DTSTART / DTEND（写 DTEND 必删 DURATION）/ RRULE / DISPLAY VALARM / SEQUENCE / DTSTAMP / LAST-MODIFIED。
 * 其余一切（X-*、ATTENDEE、ORGANIZER、STATUS、CLASS、GEO、URL、RECURRENCE-ID、EXDATE、RDATE、未知参数与组件、VCALENDAR 级属性）原样保留。
 *
 * @param timezoneResolver TZID → ZoneId 解析器，默认 [DefaultTimezoneResolver]。
 */
class DefaultIcsEditor(
    private val timezoneResolver: TimezoneResolver = DefaultTimezoneResolver.builtin,
) : IcsEditor {

    override fun parse(ics: String): ParsedCalendar = parse(ics, ZoneId.systemDefault())

    override fun parse(ics: String, systemZone: ZoneId): ParsedCalendar {
        val doc = IcsDocument.parse(ics)
        val calendar = doc.findComponents("VCALENDAR").firstOrNull() ?: doc.root
        val vtimezones = collectVtimezones(calendar)
        val zoneOfTzid = zoneLookup(vtimezones)
        val events = calendar.findAll("VEVENT").mapNotNull { parseEvent(it, systemZone, zoneOfTzid) }
        return ParsedCalendar(snapshotList(events), vtimezones, calendar.prop("PRODID")?.value)
    }

    override fun index(ics: String, uid: String?, systemZone: ZoneId): EventIndex {
        val context = locate(ics, uid, systemZone)
        val event = context.event
        val timing = context.timing
        return EventIndex(
            summary = event.summary,
            description = event.description,
            location = event.location,
            isAllDay = timing.isAllDay,
            startEpochMs = timing.startInstant.toEpochMilli(),
            endEpochMs = timing.endInstant.toEpochMilli(),
            allDayStartDate = timing.startDate,
            allDayEndDateExcl = timing.endDateExcl,
            timezoneId = timing.timezoneIdForIndex,
            isFloating = timing.kind == TimeKind.FLOATING,
            rrule = event.rrule,
            recurrenceId = context.node.prop("RECURRENCE-ID")?.value?.trim()?.takeIf { it.isNotEmpty() },
            reminderMinutes = earliestDisplayReminderMinutes(event.alarms, timing),
            hasRdate = context.doc.findComponents("VEVENT").any { it.prop("RDATE") != null },
        )
    }

    override fun create(draft: EventDraft, uid: String, now: Instant): String =
        create(draft, uid, now, ZoneId.systemDefault())

    override fun create(draft: EventDraft, uid: String, now: Instant, systemZone: ZoneId): String {
        val stamp = IcsFormat.utc(now)
        val lines = ArrayList<IcsContentLine>()
        lines += IcsContentLine.begin("VCALENDAR")
        lines += IcsContentLine.of("VERSION", "2.0")
        lines += IcsContentLine.of("PRODID", PRODID)
        lines += IcsContentLine.of("CALSCALE", "GREGORIAN")
        lines += IcsContentLine.begin("VEVENT")
        lines += IcsContentLine.of("UID", IcsText.escape(uid))
        lines += IcsContentLine.of("DTSTAMP", stamp)
        lines += IcsContentLine.of("CREATED", stamp)
        lines += IcsContentLine.of("LAST-MODIFIED", stamp)
        lines += IcsContentLine.of("SEQUENCE", "0")
        when (val timing = draft.timing) {
            is EventTiming.AllDay -> {
                lines += IcsContentLine.of("DTSTART", IcsFormat.date(timing.startDate), ";VALUE=DATE")
                lines += IcsContentLine.of("DTEND", IcsFormat.date(timing.endDateExcl), ";VALUE=DATE")
            }
            is EventTiming.Timed -> {
                if (timing.floating) {
                    lines += IcsContentLine.of("DTSTART", IcsFormat.local(timing.start.atZone(systemZone).toLocalDateTime()))
                    lines += IcsContentLine.of("DTEND", IcsFormat.local(timing.end.atZone(systemZone).toLocalDateTime()))
                } else {
                    lines += IcsContentLine.of("DTSTART", IcsFormat.utc(timing.start))
                    lines += IcsContentLine.of("DTEND", IcsFormat.utc(timing.end))
                }
            }
        }
        lines += IcsContentLine.of("SUMMARY", IcsText.escape(draft.summary))
        draft.description?.takeIf { it.isNotBlank() }?.let { lines += IcsContentLine.of("DESCRIPTION", IcsText.escape(it)) }
        draft.location?.takeIf { it.isNotBlank() }?.let { lines += IcsContentLine.of("LOCATION", IcsText.escape(it)) }
        val allDay = draft.timing is EventTiming.AllDay
        (draft.recurrence as? RruleEdit.Preset)?.let { lines += IcsContentLine.of("RRULE", it.preset.toRruleText(allDay)) }
        val (startDate, startInstant, _) = alarmContext(allDay, draft.timing, null, null, systemZone)
        for (block in alarmBlocks(draft.reminders, startDate, startInstant, systemZone, draft.summary)) {
            lines += IcsContentLine.begin("VALARM")
            lines += block
            lines += IcsContentLine.end("VALARM")
        }
        lines += IcsContentLine.end("VEVENT")
        lines += IcsContentLine.end("VCALENDAR")
        return IcsDocument(lines).serialize()
    }

    override fun update(ics: String, uid: String?, draft: EventDraft, now: Instant, systemZone: ZoneId): String {
        val context = locate(ics, uid, systemZone)
        val editor = ComponentEditor(context.node.bodyLines.toMutableList())

        editor.setTextProp("SUMMARY", draft.summary)
        editor.setOptionalText("DESCRIPTION", draft.description)
        editor.setOptionalText("LOCATION", draft.location)
        applyTiming(editor, context, draft.timing, systemZone)
        applyRrule(editor, draft.recurrence, draft.timing is EventTiming.AllDay)
        val allDay = draft.timing is EventTiming.AllDay
        if (!draft.preserveOriginalAlarms) {
            // 「保持原提醒」：既有 VALARM（含私有属性与物理折行）一律不动，草稿里的提醒不参与写入
            val (startDate, startInstant, _) = alarmContext(allDay, draft.timing, context.timing.startDate, context.timing.startInstant, systemZone)
            applyDisplayAlarms(editor, alarmBlocks(draft.reminders, startDate, startInstant, systemZone, draft.summary))
        }
        bumpRevision(editor, now)
        return context.rebuild(editor.body).serialize(preserveFolding = true)
    }

    override fun replaceDisplayAlarms(
        ics: String,
        uid: String?,
        reminders: List<ReminderSpec>,
        allDay: Boolean,
        now: Instant,
        systemZone: ZoneId,
    ): String {
        val context = locate(ics, uid, systemZone)
        val editor = ComponentEditor(context.node.bodyLines.toMutableList())
        val (startDate, startInstant, _) = alarmContext(allDay, null, context.timing.startDate, context.timing.startInstant, systemZone)
        applyDisplayAlarms(editor, alarmBlocks(reminders, startDate, startInstant, systemZone, context.event.summary))
        bumpRevision(editor, now)
        return context.rebuild(editor.body).serialize(preserveFolding = true)
    }

    override fun addExdate(ics: String, uid: String?, occurrenceStart: Instant, systemZone: ZoneId, allDayDate: LocalDate?): String {
        val context = locate(ics, uid, systemZone)
        val dtStartLine = context.node.prop("DTSTART") ?: throw IllegalArgumentException("VEVENT 缺少 DTSTART")
        val dtStart = context.event.dtStart
        val paramsText: String
        val value: String
        when {
            dtStart.isDateOnly -> {
                paramsText = ";VALUE=DATE"
                value = IcsFormat.date(allDayDate ?: occurrenceStart.atZone(systemZone).toLocalDate())
            }
            dtStart.tzid != null -> {
                // 回拨日的同一墙上时间有两个合法偏移，TZID 本地写法只能命中第一次；此时改写成 UTC，
                // 才能精确排除用户选中的那个绝对时刻。
                val local = occurrenceStart.atZone(context.timing.zone).toLocalDateTime()
                val offsets = context.timing.zone.rules.getValidOffsets(local)
                if (offsets.size == 1) {
                    paramsText = dtStartLine.paramsText // 沿用 DTSTART 的参数（TZID=…，可能带引号 / 其他参数）
                    value = IcsFormat.local(local)
                } else {
                    paramsText = ""
                    value = IcsFormat.utc(occurrenceStart)
                }
            }
            dtStart.isUtc -> {
                paramsText = ""
                value = IcsFormat.utc(occurrenceStart)
            }
            else -> {
                paramsText = ""
                value = IcsFormat.local(occurrenceStart.atZone(systemZone).toLocalDateTime())
            }
        }
        // 合并到同「值类型」的 EXDATE 行：歧义回拨改写 UTC 时必须新建 UTC 行，不能把 UTC 值追加到 TZID 行。
        // 查重不区分大小写（RFC 5545 DATE-TIME 的 T / Z 字母大小写等价），但只在同一类型（参数 / TZID 一致）的行内比较。
        val type = exdateTypeOf(IcsContentLine.of("EXDATE", value, paramsText)) ?: exdateType(dtStart)
        val editor = ComponentEditor(context.node.bodyLines.toMutableList())
        val sameType = editor.structure().props("EXDATE").filter { exdateTypeOf(it) == type }
        if (sameType.any { line -> IcsContentLine.splitRespectingQuotes(line.value, ',').any { it.trim().equals(value, ignoreCase = true) } }) {
            return ics // 已存在：不改任何字节，也不 bump
        }
        if (sameType.isNotEmpty()) {
            val first = sameType.first()
            editor.replace(first, first.withValue(first.value.trimEnd() + "," + value))
        } else {
            editor.insert(IcsContentLine.of("EXDATE", value, paramsText), EXDATE_ANCHORS)
        }
        bumpRevision(editor, Instant.now())
        return context.rebuild(editor.body).serialize(preserveFolding = true)
    }

    override fun addExdate(
        ics: String,
        masterIndex: Int,
        slot: RecurrenceSlot,
        now: Instant,
        systemZone: ZoneId,
    ): String {
        val doc = IcsDocument.parse(ics)
        val node = requireNotNull(doc.findComponents("VEVENT").getOrNull(masterIndex))
        require(node.prop("RECURRENCE-ID") == null)
        val calendar = doc.findComponents("VCALENDAR").firstOrNull { it.begin < node.begin && node.end <= it.end }
            ?: doc.root
        val zones = ResourceZoneResolver(collectVtimezones(calendar))
        val event = requireNotNull(parseEvent(node, systemZone, zones::resolve))
        val start = event.dtStart
        val masterZone = (zones.resolve(start, systemZone) as? ResolvedDateTime.AtInstant)?.zone ?: systemZone
        val input = ExclusionInput(start, event.exdates, zones)
        if (compile(input, masterZone).excludes(slot, masterZone)) return ics

        val line = when (slot) {
            is RecurrenceSlot.CivilDate -> IcsContentLine.of("EXDATE", IcsFormat.date(slot.date), ";VALUE=DATE")
            is RecurrenceSlot.FloatingWall -> IcsContentLine.of("EXDATE", IcsFormat.local(slot.wall))
            is RecurrenceSlot.ExactInstant -> IcsContentLine.of("EXDATE", IcsFormat.utc(slot.at))
        }
        val value = checkNotNull(parseDateTime(line))
        require(slot in compile(input.copy(values = listOf(value)), masterZone).slots)
        val editor = ComponentEditor(node.bodyLines.toMutableList())
        editor.insert(line, EXDATE_ANCHORS)
        bumpRevision(editor, now)
        return rebuild(doc, node, editor.body).serialize(preserveFolding = true)
    }

    override fun removeComponents(ics: String, indices: Set<Int>, now: Instant, systemZone: ZoneId): String? {
        if (indices.isEmpty()) return ics
        val doc = IcsDocument.parse(ics)
        val events = doc.findComponents("VEVENT")
        require(indices.all { it in events.indices })
        val removed = BooleanArray(doc.lines.size)
        for (index in indices) {
            val node = events[index]
            val endExcl = if (node.hasEnd) node.end + 1 else node.end
            removed.fill(true, node.begin, endExcl)
        }
        if (events.all { removed[it.begin] }) return null
        return IcsDocument(doc.lines.filterIndexed { index, _ -> !removed[index] }).serialize(preserveFolding = true)
    }

    // ---------------------------------------------------------------- 定位与解析

    /** 已定位的目标 VEVENT 及其上下文。 */
    private class Located(
        val doc: IcsDocument,
        val node: IcsNode,
        val event: ParsedVEvent,
        val timing: EventTimingInfo,
    ) {
        /** 用编辑后的组件正文重建整篇文档（未闭合的组件顺带补上 END）。 */
        fun rebuild(body: List<IcsContentLine>): IcsDocument = rebuild(doc, node, body)
    }

    /** 按 [uid] 定位主 VEVENT（优先无 RECURRENCE-ID 的组件）；没有 VEVENT 时抛 `VCALENDAR 中没有 VEVENT`。 */
    private fun locate(ics: String, uid: String?, systemZone: ZoneId): Located {
        val doc = IcsDocument.parse(ics)
        val calendar = doc.findComponents("VCALENDAR").firstOrNull() ?: doc.root
        val vtimezones = collectVtimezones(calendar)
        val events = calendar.findAll("VEVENT")
        if (events.isEmpty()) throw IllegalArgumentException("VCALENDAR 中没有 VEVENT")
        val candidates = if (uid == null) events else events.filter { uidOf(it) == uid }
        if (candidates.isEmpty()) throw IllegalArgumentException("VCALENDAR 中没有 UID 为 \"$uid\" 的 VEVENT")
        val node = candidates.firstOrNull { it.prop("RECURRENCE-ID") == null } ?: candidates.first()
        val zoneOfTzid = zoneLookup(vtimezones)
        val event = parseEvent(node, systemZone, zoneOfTzid)
            ?: throw IllegalArgumentException("VEVENT 缺少 DTSTART 或 DTSTART 无法解析（uid=${uid ?: ""}）")
        return Located(doc, node, event, EventTimingInfo.of(event, systemZone, zoneOfTzid))
    }

    private fun zoneLookup(vtimezones: Map<String, String>): (String) -> ZoneId =
        if (timezoneResolver is DefaultTimezoneResolver) {
            ResourceZoneResolver(vtimezones)::resolve
        } else {
            { tzid -> timezoneResolver.resolve(tzid, vtimezones[tzid], DefaultTimezoneResolver.utc) }
        }

    internal fun collectVtimezones(calendar: IcsContainer): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        for (node in calendar.children.filter { IcsText.nameEquals(it.name, "VTIMEZONE") }) {
            val tzid = node.prop("TZID")?.value?.trim()?.let(IcsText::unquote)?.takeIf { it.isNotEmpty() } ?: continue
            // 设计条款 C（时区作用域）的解释：同一资源内同名的不同声明无法唯一绑定。
            val declaration = node.componentLines.joinToString("\r\n") { it.raw } + "\r\n"
            val previous = out.putIfAbsent(tzid, declaration)
            if (previous != null && previous != declaration) out[tzid] = ""
        }
        return snapshotMap(out)
    }

    internal fun uidOf(node: IcsNode): String? = node.prop("UID")?.value?.let(IcsText::unescape)

    internal fun parseEvent(node: IcsNode, systemZone: ZoneId, zoneOfTzid: (String) -> ZoneId): ParsedVEvent? {
        val dtStart = node.prop("DTSTART")?.let(::parseDateTime) ?: return null
        return ParsedVEvent(
            uid = uidOf(node) ?: "",
            summary = node.prop("SUMMARY")?.value?.let(IcsText::unescape) ?: "",
            description = node.prop("DESCRIPTION")?.value?.takeIf { it.isNotBlank() }?.let(IcsText::unescape),
            location = node.prop("LOCATION")?.value?.takeIf { it.isNotBlank() }?.let(IcsText::unescape),
            dtStart = dtStart,
            dtEnd = node.prop("DTEND")?.let(::parseDateTime),
            duration = node.prop("DURATION")?.value?.trim()?.takeIf { it.isNotEmpty() },
            rrule = node.prop("RRULE")?.value?.trim()?.takeIf { it.isNotEmpty() },
            rdates = snapshotList(node.props("RDATE").flatMap(::parseDateTimeList)),
            exdates = snapshotList(node.props("EXDATE").flatMap(::parseDateTimeList)),
            recurrenceId = node.prop("RECURRENCE-ID")?.let(::parseDateTime),
            alarms = parseAlarms(node, systemZone, zoneOfTzid),
            sequence = node.prop("SEQUENCE")?.value?.trim()?.toIntOrNull(),
            status = node.prop("STATUS")?.value?.trim()?.takeIf { it.isNotEmpty() },
            hasExplicitEnd = node.prop("DTEND") != null,
        )
    }

    internal fun parseAlarms(node: IcsNode, systemZone: ZoneId, zoneOfTzid: (String) -> ZoneId): List<ParsedValarm> =
        snapshotList(node.children.filter { IcsText.nameEquals(it.name, "VALARM") }.map {
            parseValarm(it, systemZone, zoneOfTzid)
        })

    private fun parseValarm(node: IcsNode, systemZone: ZoneId, zoneOfTzid: (String) -> ZoneId): ParsedValarm =
        ParsedValarm(
            action = node.prop("ACTION")?.value?.trim()?.takeIf { it.isNotEmpty() },
            trigger = node.prop("TRIGGER")?.let { parseTrigger(it, systemZone, zoneOfTzid) },
            description = node.prop("DESCRIPTION")?.value?.let(IcsText::unescape),
        )

    private fun parseTrigger(line: IcsContentLine, systemZone: ZoneId, zoneOfTzid: (String) -> ZoneId): AlarmTrigger? {
        val value = line.value.trim()
        if (value.isEmpty()) return null
        val relatedStart = !line.hasParam("RELATED", "END")
        val valueParam = line.paramValue("VALUE")?.uppercase()
        val isDuration = valueParam == "DURATION" || (valueParam == null && DURATION_LIKE.containsMatchIn(value))
        if (isDuration) {
            val duration = runCatching { IcsDuration.parse(value) }.getOrNull() ?: return null
            return AlarmTrigger.Relative(duration, relatedStart)
        }
        val dt = parseDateTime(line) ?: return null
        val resolved = resolveOrNull(dt, systemZone, zoneOfTzid) as? ResolvedDateTime.AtInstant ?: return null
        return AlarmTrigger.Absolute(resolved.instant, resolved.zone)
    }

    // ---------------------------------------------------------------- 索引：时间语义

    private enum class TimeKind { ALL_DAY, UTC, FLOATING, TZID }

    /** 一个 VEVENT 的绝对时间语义（按 systemZone 与 TimezoneResolver 解析后）。 */
    private class EventTimingInfo(
        val kind: TimeKind,
        /** TZID 解析出的时区；UTC 值为 UTC；浮动值为解释所用系统时区；全天值为 systemZone。 */
        val zone: ZoneId,
        val tzid: String?,
        val startDate: LocalDate?,
        val endDateExcl: LocalDate?,
        val startInstant: Instant,
        val endInstant: Instant,
    ) {
        val isAllDay: Boolean get() = kind == TimeKind.ALL_DAY

        /** `events.timezone_id`：TZID 解析出的区域 id（IANA，或仅由 VTIMEZONE 推出的固定偏移）；UTC / 浮动 / 全天为 null。 */
        val timezoneIdForIndex: String?
            get() = if (kind == TimeKind.TZID && tzid != null && !DefaultTimezoneResolver.isUtc(zone)) zone.id else null

        companion object {
            fun of(event: ParsedVEvent, systemZone: ZoneId, zoneOfTzid: (String) -> ZoneId): EventTimingInfo {
                val dtStart = event.dtStart
                if (dtStart.isDateOnly) {
                    val (start, end) = event.componentSpan(systemZone, zoneOfTzid) as DateRange
                    return EventTimingInfo(
                        TimeKind.ALL_DAY, systemZone, null, start, end,
                        start.atStartOfDay(systemZone).toInstant(),
                        end.atStartOfDay(systemZone).toInstant(),
                    )
                }
                val startResolved = resolveOrNull(dtStart, systemZone, zoneOfTzid) as? ResolvedDateTime.AtInstant
                    ?: throw IllegalArgumentException("DTSTART 无法解析: ${dtStart.raw}")
                val kind = when {
                    dtStart.isUtc -> TimeKind.UTC
                    dtStart.tzid != null -> TimeKind.TZID
                    else -> TimeKind.FLOATING
                }
                val span = event.componentSpan(systemZone, zoneOfTzid) as InstantRange
                return EventTimingInfo(kind, startResolved.zone, dtStart.tzid, null, null, span.start, span.endExcl)
            }
        }
    }

    /** 草稿的目标时间语义（全天按 systemZone 的 00:00；浮动按 systemZone 解释）。 */
    private fun targetTiming(timing: EventTiming, systemZone: ZoneId): Pair<Instant, Instant> = when (timing) {
        is EventTiming.AllDay -> timing.startDate.atStartOfDay(systemZone).toInstant() to timing.endDateExcl.atStartOfDay(systemZone).toInstant()
        is EventTiming.Timed -> timing.start to timing.end
    }

    /** 最早触发的 DISPLAY 提醒相对 DTSTART 的分钟数（提前为正、延后为负、向零取整）；没有可解析的 DISPLAY 提醒 → null。 */
    private fun earliestDisplayReminderMinutes(alarms: List<ParsedValarm>, timing: EventTimingInfo): Int? {
        var best: Duration? = null
        for (alarm in alarms) {
            if (!alarm.isDisplay) continue
            val trigger = alarm.trigger ?: continue
            val instant = when (trigger) {
                is AlarmTrigger.Relative -> (if (trigger.relatedStart) timing.startInstant else timing.endInstant) + trigger.duration
                is AlarmTrigger.Absolute -> trigger.instant
            }
            val lead = runCatching { Duration.between(instant, timing.startInstant) }.getOrNull() ?: continue
            if (best == null || lead > best) best = lead
        }
        return best?.toMinutes()?.toInt()
    }

    private fun exdateType(dt: IcsDateTime): String = when {
        dt.isDateOnly -> "DATE"
        // 只有能被 resolveKnown 解析的 TZID（IANA 标准写法 / Windows 旧名 / 偏移）才归一化，与 ResourceZoneResolver 的第一级解析一致；
        // 解析不出来的（自定义 VTIMEZONE 的 TZID、小写 IANA 名）按原文区分大小写绑定（Fixture/Shift ≠ fixture/shift），
        // 归一化会让两个不同时区的值被合并进同一 EXDATE 行（一个 TZID 参数）。
        dt.tzid != null -> if (DefaultTimezoneResolver.builtin.resolveKnown(dt.tzid) != null) "KNOWN:" + dt.tzid.lowercase() else "RAW:" + dt.tzid
        dt.isUtc -> "UTC"
        else -> "FLOATING"
    }

    /**
     * EXDATE 行的值类型；任意成员非法 / 为空、同一行混合多种类型，或行参数与成员值类型不一致（RFC 5545：
     * `TZID` 不得修饰 UTC / DATE 值，`VALUE=DATE` / `VALUE=DATE-TIME` 必须与实际写法相符）时返回 null：
     * 这样的损坏行不参与合并，新排除日期绝不会追加到它后面。
     *
     * [IcsDateTime] 不保留解析时被丢弃的 `TZID` 参数（`EXDATE;TZID=Asia/Shanghai:20260115T010000Z` 会被读成 UTC 值），
     * 所以参数合法性必须在这里按原始行检查——否则 UTC 新值会被追加到这条自相矛盾的行里。
     */
    private fun exdateTypeOf(line: IcsContentLine): String? {
        val members = dateListMembers(line)
        if (members.isEmpty() || members.any { it == null }) return null
        val hasTzid = line.paramValue("TZID")?.isNotBlank() == true
        val valueParam = line.paramValue("VALUE")?.uppercase()
        fun inconsistent(dt: IcsDateTime): Boolean =
            (hasTzid && (dt.isUtc || dt.isDateOnly)) ||
                (valueParam == "DATE" && !dt.isDateOnly) ||
                (valueParam == "DATE-TIME" && dt.isDateOnly)
        if (members.any { inconsistent(it!!) }) return null
        return members.map { exdateType(it!!) }.distinct().singleOrNull()
    }

    // ---------------------------------------------------------------- 编辑：各受管属性

    private fun applyTiming(editor: ComponentEditor, context: Located, target: EventTiming, systemZone: ZoneId) {
        val current = context.timing
        val (targetStart, targetEnd) = targetTiming(target, systemZone)
        val changed = when {
            current.isAllDay != (target is EventTiming.AllDay) -> true
            target is EventTiming.AllDay -> current.startDate != target.startDate || current.endDateExcl != target.endDateExcl
            else -> current.startInstant != targetStart || current.endInstant != targetEnd
        }
        val existingDtStart = context.node.prop("DTSTART") ?: throw IllegalArgumentException("VEVENT 缺少 DTSTART")
        val existingDtEnd = editor.prop("DTEND")
        if (changed) {
            val newStart = writeDtStart(existingDtStart, target, current, systemZone)
            editor.replace(existingDtStart, newStart)
            val newEnd = writeDtEnd(existingDtEnd, newStart, target, current, targetEnd, systemZone)
            if (existingDtEnd != null) editor.replace(existingDtEnd, newEnd) else editor.insert(newEnd, DTEND_ANCHORS)
        } else if (existingDtEnd == null && editor.prop("DURATION") != null) {
            // 语义未变但只有 DURATION：规范化为与 DTSTART 同值类型的 DTEND
            editor.insert(writeDtEnd(null, existingDtStart, target, current, current.endInstant, systemZone), DTEND_ANCHORS)
        }
        editor.removeProp("DURATION") // 写 DTEND 必删 DURATION
    }

    private fun writeDtStart(existing: IcsContentLine, target: EventTiming, current: EventTimingInfo, systemZone: ZoneId): IcsContentLine {
        val existingDt = parseDateTime(existing) ?: throw IllegalArgumentException("DTSTART 无法解析: ${existing.raw}")
        return when (target) {
            is EventTiming.AllDay ->
                if (existingDt.isDateOnly) existing.withValue(IcsFormat.date(target.startDate))
                else IcsContentLine.of("DTSTART", IcsFormat.date(target.startDate), ";VALUE=DATE")
            is EventTiming.Timed -> when (current.kind) {
                // 类型由全天变为定时的：按草稿的 floating 决定浮动 / UTC
                TimeKind.ALL_DAY ->
                    if (target.floating) IcsContentLine.of("DTSTART", IcsFormat.local(target.start.atZone(systemZone).toLocalDateTime()))
                    else IcsContentLine.of("DTSTART", IcsFormat.utc(target.start))
                // 类型不变：保留原值类型（浮动墙上时间按 systemZone、TZID 墙上时间按该时区、UTC 保留 Z）
                TimeKind.FLOATING -> existing.withValue(IcsFormat.local(target.start.atZone(systemZone).toLocalDateTime()))
                TimeKind.TZID -> existing.withValue(IcsFormat.local(target.start.atZone(current.zone).toLocalDateTime()))
                TimeKind.UTC -> existing.withValue(IcsFormat.utc(target.start))
            }
        }
    }

    /** 按 DTSTART 的值类型生成 DTEND（全天 → `;VALUE=DATE` 的结束日期（不含）；TZID → `;TZID=…` 墙上时间；UTC → `Z`；浮动 → systemZone 墙上时间）。 */
    private fun writeDtEnd(
        existing: IcsContentLine?,
        dtStartLine: IcsContentLine,
        target: EventTiming,
        current: EventTimingInfo,
        endInstant: Instant,
        systemZone: ZoneId,
    ): IcsContentLine {
        val dtStart = parseDateTime(dtStartLine) ?: throw IllegalArgumentException("DTSTART 无法解析: ${dtStartLine.raw}")
        val zone = if (dtStart.tzid != null) current.zone else systemZone // TZID 保留时沿用其时区
        val value = when {
            dtStart.isDateOnly -> IcsFormat.date((target as? EventTiming.AllDay)?.endDateExcl ?: current.endDateExcl ?: dtStart.localDate)
            dtStart.isUtc -> IcsFormat.utc(endInstant)
            else -> IcsFormat.local(endInstant.atZone(zone).toLocalDateTime())
        }
        val existingDt = if (existing != null) parseDateTime(existing) else null
        if (existing == null || existingDt == null) return IcsContentLine.of("DTEND", value, dtStartLine.paramsText)
        val sameForm = when {
            dtStart.isDateOnly -> existingDt.isDateOnly
            dtStart.tzid != null -> !existingDt.isDateOnly && existingDt.tzid != null && existingDt.tzid.equals(dtStart.tzid, ignoreCase = true)
            dtStart.isUtc -> existingDt.isUtc
            else -> !existingDt.isDateOnly && !existingDt.isUtc && existingDt.tzid == null
        }
        return if (sameForm) existing.withValue(value) else IcsContentLine.of("DTEND", value, dtStartLine.paramsText)
    }

    private fun applyRrule(editor: ComponentEditor, edit: RruleEdit, allDay: Boolean) {
        when (edit) {
            RruleEdit.None -> editor.removeProp("RRULE")
            RruleEdit.KeepOriginal -> Unit
            is RruleEdit.Preset -> {
                val text = edit.preset.toRruleText(allDay)
                val existing = editor.prop("RRULE")
                if (existing == null) {
                    editor.insert(IcsContentLine.of("RRULE", text), RRULE_ANCHORS)
                } else if (!rruleSemanticallyEqual(existing.value, text)) {
                    editor.replace(existing, existing.withValue(text))
                }
            }
        }
    }

    /** 比较两条 RRULE 的部分集合（名称与值均不区分大小写、顺序无关；多值按逗号拆开比较）。 */
    internal fun rruleSemanticallyEqual(a: String, b: String): Boolean = parseRruleParts(a) == parseRruleParts(b)

    private fun parseRruleParts(text: String): Map<String, Set<String>> {
        val out = LinkedHashMap<String, MutableSet<String>>()
        for (part in text.split(';')) {
            val eq = part.indexOf('=')
            if (eq <= 0) continue
            val name = part.substring(0, eq).trim().uppercase()
            val values = out.getOrPut(name) { LinkedHashSet() }
            part.substring(eq + 1).split(',').forEach { values += it.trim().uppercase() }
        }
        return out
    }

    // ---------------------------------------------------------------- 编辑：DISPLAY VALARM

    /**
     * 提醒的参照：(起始日期, DTSTART 瞬时)。全天 → 起始日期在 systemZone 的 00:00；定时 → 事件起始瞬时，其「日期」按 systemZone。
     * [timing] 非空时取草稿，否则取当前事件的 [startDate] / [startInstant]。
     */
    private fun alarmContext(
        allDay: Boolean,
        timing: EventTiming?,
        startDate: LocalDate?,
        startInstant: Instant?,
        systemZone: ZoneId,
    ): Triple<LocalDate, Instant, ZoneId> {
        val start = when (timing) {
            is EventTiming.AllDay -> timing.startDate.atStartOfDay(systemZone).toInstant()
            is EventTiming.Timed -> timing.start
            null -> startInstant ?: startDate?.atStartOfDay(systemZone)?.toInstant() ?: throw IllegalArgumentException("缺少起始时间")
        }
        val date = if (timing is EventTiming.AllDay) timing.startDate else startDate ?: start.atZone(systemZone).toLocalDate()
        return Triple(date, start, systemZone)
    }

    /**
     * 生成 DISPLAY VALARM 块（不含 BEGIN/END），按触发先后排序。
     * BeforeStart → `TRIGGER:-PT<n>M`；AllDayAt → `TRIGGER;RELATED=START:PT9H` / `-PT3H`（相对 DTSTART 的带符号时长）。
     */
    private fun alarmBlocks(
        reminders: List<ReminderSpec>,
        startDate: LocalDate,
        startInstant: Instant,
        zone: ZoneId,
        summary: String,
    ): List<List<IcsContentLine>> =
        reminders
            .map { spec ->
                val duration = when (spec) {
                    is ReminderSpec.BeforeStart -> Duration.ofMinutes(-spec.minutes.toLong())
                    is ReminderSpec.AllDayAt -> Duration.between(
                        startInstant,
                        startDate.plusDays(spec.dayOffset.toLong()).atTime(spec.time).atZone(zone).toInstant(),
                    )
                }
                alarmBlock(summary, duration, explicitRelated = spec is ReminderSpec.AllDayAt) to duration
            }
            .sortedBy { it.second }
            .map { it.first }

    private fun alarmBlock(description: String, duration: Duration, explicitRelated: Boolean): List<IcsContentLine> = listOf(
        IcsContentLine.of("ACTION", "DISPLAY"),
        IcsContentLine.of("DESCRIPTION", IcsText.escape(description)),
        IcsContentLine.of("TRIGGER", IcsDuration.format(duration), if (explicitRelated) ";RELATED=START" else ""),
    )

    /** 原位复用完全相同的 DISPLAY 块（保留其原始折行），其余删除；多出的新块追加到 VEVENT 末尾。非 DISPLAY VALARM 一律不动。 */
    private fun applyDisplayAlarms(editor: ComponentEditor, wanted: List<List<IcsContentLine>>) {
        fun isDisplay(node: IcsNode) = node.prop("ACTION")?.value?.trim()?.equals("DISPLAY", ignoreCase = true) == true
        val display = editor.structure().children.filter(::isDisplay)
        for (i in display.indices.reversed()) {
            val node = display[i]
            val rangeStart = node.begin
            val rangeEnd = if (node.hasEnd) node.end else editor.body.size - 1
            val w = wanted.getOrNull(i)
            if (w != null && node.bodyLines.map { it.raw } == w.map { it.raw }) continue
            editor.body.subList(rangeStart, rangeEnd + 1).clear()
            if (w != null) {
                val block = ArrayList<IcsContentLine>(w.size + 2)
                block += IcsContentLine.begin("VALARM")
                block += w
                block += IcsContentLine.end("VALARM")
                editor.body.addAll(rangeStart, block)
            }
        }
        for (i in display.size until wanted.size) {
            editor.body += IcsContentLine.begin("VALARM")
            editor.body += wanted[i]
            editor.body += IcsContentLine.end("VALARM")
        }
    }

    // ---------------------------------------------------------------- 编辑：版本戳

    /** SEQUENCE+1（缺失视为 0）、DTSTAMP / LAST-MODIFIED = now（UTC）；CREATED 不动。 */
    private fun bumpRevision(editor: ComponentEditor, now: Instant) {
        val stamp = IcsFormat.utc(now)
        val seq = editor.prop("SEQUENCE")?.value?.trim()?.toIntOrNull()?.coerceAtLeast(0) ?: 0
        editor.setProp("DTSTAMP", IcsContentLine.of("DTSTAMP", stamp), STAMP_ANCHORS)
        editor.setProp("LAST-MODIFIED", IcsContentLine.of("LAST-MODIFIED", stamp), STAMP_ANCHORS)
        editor.setProp("SEQUENCE", IcsContentLine.of("SEQUENCE", (seq + 1).toString()), STAMP_ANCHORS)
    }

    companion object {
        const val PRODID = "-//CalWidget//Android Calendar//ZH"

        private val DURATION_LIKE = Regex("^[+-]?P", RegexOption.IGNORE_CASE)


        private val DATE_TOKEN = Regex("[0-9]{8}")
        private val TIME_TOKEN = Regex("[0-9]{8}T[0-9]{6}Z?", RegexOption.IGNORE_CASE)

        /** 解析并校验整个值，源文本仍由 IcsDocument 保留。 */
        internal fun parseDateTime(line: IcsContentLine): IcsDateTime? {
            val value = line.value.trim()
            val valueParam = line.paramValue("VALUE")?.uppercase()
            val isDate = valueParam == "DATE" || (valueParam == null && DATE_TOKEN.matches(value))
            val isUtc = !isDate && value.endsWith("Z", ignoreCase = true)
            if (isDate && !DATE_TOKEN.matches(value)) return null
            val periodStart = valueParam == "PERIOD" && IcsText.nameEquals(line.name, "RDATE")
            if (!isDate && (!TIME_TOKEN.matches(value) || (valueParam != null && valueParam != "DATE-TIME" && !periodStart))) {
                return null
            }
            val tzid = if (isDate || isUtc) null else line.paramValue("TZID")?.takeIf { it.isNotBlank() }
            val time = IcsDateTime(value, tzid, isDate, isUtc)
            return try {
                if (time.localDate.year !in 1..9999) return null
                if (!isDate) time.localDateTime
                time
            } catch (_: java.time.DateTimeException) {
                null
            }
        }

        /** 解析 RDATE/EXDATE；PERIOD 只取开始时刻。空或非法成员保留为 null 供组装识别。 */
        internal fun dateListMembers(line: IcsContentLine): List<IcsDateTime?> =
            IcsContentLine.splitRespectingQuotes(line.value, ',').map { value ->
                val period = IcsText.nameEquals(line.name, "RDATE") && line.hasParam("VALUE", "PERIOD")
                if (!period && line.hasParam("VALUE", "PERIOD")) null
                else parseDateTime(line.withValue(if (period) value.substringBefore('/') else value))
            }

        internal fun parseDateTimeList(line: IcsContentLine): List<IcsDateTime> = dateListMembers(line).filterNotNull()

    }
}

private fun rebuild(doc: IcsDocument, node: IcsNode, body: List<IcsContentLine>): IcsDocument {
    val out = ArrayList<IcsContentLine>(doc.lines.size + 16)
    out += doc.lines.subList(0, node.begin + 1)
    out += body
    out += if (node.hasEnd) doc.lines[node.end] else IcsContentLine.end(node.name)
    out += doc.lines.subList(if (node.hasEnd) node.end + 1 else node.end, doc.lines.size)
    return IcsDocument(out)
}

/** 解析 DATE / DATE-TIME 为具体时刻；格式不对（如非法日期）返回 null 而不是抛出。 */
private fun resolveOrNull(dt: IcsDateTime, systemZone: ZoneId, zoneOfTzid: (String) -> ZoneId): ResolvedDateTime? =
    try {
        dt.resolve(systemZone, systemZone, zoneOfTzid)
    } catch (e: RuntimeException) {
        null
    }

private val TEXT_ANCHORS = listOf("SUMMARY", "DESCRIPTION", "LOCATION", "UID", "DTSTAMP", "DTSTART", "DTEND", "DURATION")
private val DTEND_ANCHORS = listOf("DTSTART")
private val RRULE_ANCHORS = listOf("DTEND", "DURATION", "DTSTART", "RDATE", "EXDATE")
private val EXDATE_ANCHORS = listOf("EXDATE", "RDATE", "RRULE", "DTEND", "DURATION", "DTSTART")
private val STAMP_ANCHORS = listOf("DTSTAMP", "LAST-MODIFIED", "SEQUENCE", "CREATED", "UID", "DTSTART", "DTEND")

/** 在 VEVENT 正文（不含 BEGIN/END）上做原位替换 / 插入 / 删除；每次操作都重新推导结构，索引始终新鲜。 */
private class ComponentEditor(val body: MutableList<IcsContentLine>) {
    fun structure(): IcsBlock = IcsBlock.build(body)

    fun prop(name: String): IcsContentLine? = structure().prop(name)

    fun replace(old: IcsContentLine, new: IcsContentLine) {
        val index = body.indexOfFirst { it === old }
        require(index >= 0) { "待替换的行不在组件内: $old" }
        body[index] = new
    }

    fun remove(line: IcsContentLine) {
        val index = body.indexOfFirst { it === line }
        require(index >= 0) { "待删除的行不在组件内: $line" }
        body.removeAt(index)
    }

    fun removeProp(name: String) {
        structure().props(name).forEach { remove(it) }
    }

    /** 语义相同（原文逐字相同）则不动；存在则原位替换；不存在则按 [anchors] 插入。 */
    fun setProp(name: String, line: IcsContentLine, anchors: List<String>) {
        val existing = prop(name)
        if (existing == null) insert(line, anchors) else if (existing.raw != line.raw) replace(existing, line)
    }

    /** 插到最后一个名为 [anchors] 之一的直接属性之后；没有锚点则插到第一个子组件之前（无子组件则末尾）。 */
    fun insert(line: IcsContentLine, anchors: List<String>) {
        val s = structure()
        val anchorIndex = s.props.filter { idx -> anchors.any { IcsText.nameEquals(body[idx].name, it) } }.maxOrNull()
        val at = anchorIndex?.plus(1) ?: s.children.firstOrNull()?.begin ?: body.size
        body.add(at, line)
    }
}

/** 可选文本属性：值为空 → 删除该行；否则同 [ComponentEditor.setProp]。 */
private fun ComponentEditor.setOptionalText(name: String, value: String?) {
    if (value.isNullOrBlank()) {
        prop(name)?.let { remove(it) }
        return
    }
    setTextProp(name, value)
}

/** 文本属性：语义值（反转义后）相同则原文逐字节保留（含参数 / 转义形态 / 折行）；变化时只替换值、保留参数；缺失则插入。 */
private fun ComponentEditor.setTextProp(name: String, value: String) {
    val existing = prop(name)
    if (existing != null && IcsText.unescape(existing.value) == value) return
    val escaped = IcsText.escape(value)
    if (existing == null) insert(IcsContentLine.of(name, escaped), TEXT_ANCHORS) else replace(existing, existing.withValue(escaped))
}

/**
 * 事件槽位身份：本地原文 [icsA] 里「UID = [uid]、`RECURRENCE-ID` 原始值 = [recurrenceId]（null = 主事件）」的 VEVENT，
 * 在另一段原文 [icsB] 里是否有指向同一个实例的 VEVENT。
 *
 * 分离例外的槽位不能只看 `RECURRENCE-ID` 的字面值：`RECURRENCE-ID;TZID=America/New_York:20261003T120000` 与
 * `RECURRENCE-ID;TZID=Asia/Shanghai:20261003T120000` 字面相同却相差十几个小时，是两个不同实例；反过来同一个实例也可以换一种写法
 * （东京 `20261102T003000` 与 `20261101T153000Z`）。做法：先在 [icsA] 按字面值定位组件并解析出实际槽位，再在 [icsB] 里认这个槽位——
 * 字面值相同的组件优先，其次取同 UID 的例外里解析后槽位相同的那一个。
 *
 * 槽位按系列展开时的规则解释，纯日期 / 浮动墙钟 / 绝对时刻三者互不等价。时区按严格口径绑定（`ResourceZoneResolver.bind`）：带时区的
 * `RECURRENCE-ID` 只在时区能确定时落成绝对时刻（资源内声明为单一固定偏移，或没有声明且时区库已知），否则保留「TZID + 墙钟 + 它绑定的
 * 声明」；浮动的 `RECURRENCE-ID` 只在主事件带时区且该时区能确定时沿用主事件开始的时区，没有主事件上下文时保留浮动类型。
 *
 * 结论是三态（[SlotVerdict]）：时区无法确定、任一方解析失败时是 [SlotVerdict.Unknown]——既不能当成本事件的副本，也不能当成另一个实例，
 * 由调用方按各自的保守动作处理（不放行覆盖 / 删除 / 还原，也不把远端副本当作异物去救援或重建）。
 */
internal object RecurrenceSlots {

    fun compare(icsA: String, icsB: String, uid: String, recurrenceId: String?, systemZone: ZoneId): SlotVerdict = try {
        val a = Resource(icsA, uid, recurrenceId) ?: return SlotVerdict.Unknown
        val b = Resource(icsB, uid, recurrenceId) ?: return SlotVerdict.Unknown
        if (recurrenceId == null) return SlotVerdict.Same
        // 同一个 RECURRENCE-ID 字面对应多个 VEVENT：哪一个是这个实例无法确定（资源畸形），不下结论
        if (a.ambiguousLiteral || b.ambiguousLiteral) return SlotVerdict.Unknown
        val local = a.literal ?: return SlotVerdict.Different
        val slot = a.slotOf(local) ?: return SlotVerdict.Unknown
        // 字面值相同的组件优先：它解析出别的槽位时就是另一个实例，不再在其它例外里找
        b.literal?.let { literal ->
            val verdict = b.slotOf(literal)?.let { verdictOf(slot, it) } ?: SlotVerdict.Unknown
            if (verdict != SlotVerdict.Unknown) return verdict
        }
        // 另一段原文换了一种写法：同 UID 的例外里解析后槽位相同的恰好一个，且没有任何一个无法判定；
        // 槽位相同的多于一个同样是「哪一个是这个实例无法确定」
        val verdicts = b.exceptions.map { node -> b.slotOf(node)?.let { verdictOf(slot, it) } ?: SlotVerdict.Unknown }
        return when {
            verdicts.any { it == SlotVerdict.Unknown } -> SlotVerdict.Unknown
            verdicts.count { it == SlotVerdict.Same } == 1 -> SlotVerdict.Same
            verdicts.count { it == SlotVerdict.Same } > 1 -> SlotVerdict.Unknown
            else -> SlotVerdict.Different
        }
    } catch (e: Exception) {
        SlotVerdict.Unknown
    }

    fun same(icsA: String, icsB: String, uid: String, recurrenceId: String?, systemZone: ZoneId): Boolean =
        compare(icsA, icsB, uid, recurrenceId, systemZone) == SlotVerdict.Same

    private fun byValue(equal: Boolean): SlotVerdict = if (equal) SlotVerdict.Same else SlotVerdict.Different

    /** 比较两个已解析的槽位：种类不同且不可能指向同一实例 ⇒ [SlotVerdict.Different]；时区未知的一方可能落在任何时刻 ⇒ [SlotVerdict.Unknown]。 */
    private fun verdictOf(a: InstanceSlot, b: InstanceSlot): SlotVerdict = when (a) {
        is InstanceSlot.CivilDate -> if (b is InstanceSlot.CivilDate) byValue(a.date == b.date) else SlotVerdict.Different
        is InstanceSlot.FloatingWall -> if (b is InstanceSlot.FloatingWall) byValue(a.wall == b.wall) else SlotVerdict.Different
        is InstanceSlot.Instant -> when (b) {
            is InstanceSlot.Instant -> byValue(a.at == b.at)
            is InstanceSlot.Bound -> SlotVerdict.Unknown
            else -> SlotVerdict.Different
        }
        is InstanceSlot.Bound -> when (b) {
            is InstanceSlot.Bound -> when {
                // 窄正例：同一 TZID 绑定到同一份结构完整的声明（[DefaultTimezoneResolver.hasCompleteZoneDeclaration]），且墙钟相同
                // ⇒ 两份表达式指定同一槽位，无须算出 UTC。没有声明（只是字面相同的未知 TZID）、声明不同、声明残缺，都证明不了是同一时刻：
                // 残缺的声明没有确定的规则，不同实现会把同一个墙钟解释到不同的时刻。
                a.tzid == b.tzid && a.declaration != null && a.declaration == b.declaration &&
                    DefaultTimezoneResolver.hasCompleteZoneDeclaration(a.declaration) -> byValue(a.wall == b.wall)
                else -> SlotVerdict.Unknown
            }
            is InstanceSlot.Instant -> SlotVerdict.Unknown
            else -> SlotVerdict.Different
        }
    }

    private fun ridOf(node: IcsNode): String? = node.prop("RECURRENCE-ID")?.value?.trim()?.takeIf(String::isNotEmpty)

    /** 一段原文里该 UID 的主事件、字面值匹配的例外与全部例外；时区取 `VCALENDAR` 内的声明（散装原文退回根容器）。 */
    private class Resource(ics: String, uid: String, recurrenceId: String?) {
        val editor = DefaultIcsEditor()
        val zones: ResourceZoneResolver
        val master: IcsNode?
        val exceptions: List<IcsNode>
        val literal: IcsNode?

        /** 带这一 `RECURRENCE-ID` 字面的例外多于一个：字面无法唯一指到一个组件。 */
        val ambiguousLiteral: Boolean

        init {
            val doc = IcsDocument.parse(ics)
            val calendar = doc.findComponents("VCALENDAR").singleOrNull() ?: doc.root
            zones = ResourceZoneResolver(editor.collectVtimezones(calendar))
            val events = doc.findComponents("VEVENT").filter { (editor.uidOf(it) ?: it.prop("UID")?.value?.trim()) == uid }
            master = events.firstOrNull { ridOf(it) == null }
            exceptions = events.filter { ridOf(it) != null }
            val literalMatches = if (recurrenceId == null) emptyList() else exceptions.filter { ridOf(it) == recurrenceId }
            ambiguousLiteral = literalMatches.size > 1
            literal = if (recurrenceId == null) master else literalMatches.singleOrNull()
        }

        /** 该例外指向的实际槽位；`RECURRENCE-ID` 本身无法解析时返回 null（无法判定）。 */
        fun slotOf(node: IcsNode): InstanceSlot? {
            val rid = node.prop("RECURRENCE-ID")?.let(DefaultIcsEditor::parseDateTime) ?: return null
            if (rid.isDateOnly) return InstanceSlot.CivilDate(rid.localDate)
            if (rid.isUtc) return InstanceSlot.Instant(rid.localDateTime.toInstant(ZoneOffset.UTC))
            val tzid = rid.tzid
            if (tzid != null) return atZone(tzid, rid.localDateTime)
            // 浮动的 RECURRENCE-ID：主事件带时区时按主事件开始的时区解释，否则保留浮动墙钟
            val context = master?.prop("DTSTART")?.let(DefaultIcsEditor::parseDateTime) ?: return InstanceSlot.FloatingWall(rid.localDateTime)
            val contextTzid = context.tzid
            return when {
                context.isUtc -> InstanceSlot.Instant(rid.localDateTime.toInstant(ZoneOffset.UTC))
                contextTzid != null -> atZone(contextTzid, rid.localDateTime)
                else -> InstanceSlot.FloatingWall(rid.localDateTime)
            }
        }

        /** 带时区的墙钟落成绝对时刻；时区无法严格确定时保留 TZID、墙钟与它绑定的声明（可能落在任何时刻）。 */
        private fun atZone(tzid: String, wall: LocalDateTime): InstanceSlot = when (val binding = zones.bind(tzid)) {
            is ResourceZoneResolver.ZoneBinding.Known -> InstanceSlot.Instant(wall.atZone(binding.zone).toInstant())
            ResourceZoneResolver.ZoneBinding.Unknown -> InstanceSlot.Bound(tzid, wall, zones.declaration(tzid))
        }
    }
}

/** 槽位身份的三态结论。 */
sealed interface SlotVerdict {
    data object Same : SlotVerdict

    data object Different : SlotVerdict

    data object Unknown : SlotVerdict
}

/** 解析后的实际槽位；[Bound] 是时区无法严格确定时的占位（TZID + 墙钟 + 它绑定的声明）。 */
internal sealed interface InstanceSlot {
    data class CivilDate(val date: LocalDate) : InstanceSlot

    data class Instant(val at: java.time.Instant) : InstanceSlot

    data class FloatingWall(val wall: LocalDateTime) : InstanceSlot

    data class Bound(val tzid: String, val wall: LocalDateTime, val declaration: String?) : InstanceSlot
}
