package cn.vectory.calwidget.core.ical

import java.security.MessageDigest
import java.util.Collections
import java.time.DateTimeException
import java.time.DayOfWeek
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit

/** `VTODO` 资源隔离原因常量（对齐 `docs/DESIGN.md` §13.4）。 */
object VTodoQuarantine {
    const val MIXED_COMPONENTS = "MIXED_COMPONENTS"
    const val MULTIPLE_UIDS = "MULTIPLE_UIDS"
    const val MISSING_UID = "MISSING_UID"
    const val INVALID_RRULE_COUNT = "INVALID_RRULE_COUNT"
    const val MALFORMED_ICS = "MALFORMED_ICS"
    const val HAS_RECURRENCE_OVERRIDES = "HAS_RECURRENCE_OVERRIDES"
    const val NOT_RECURRING = "NOT_RECURRING"
    const val UNSUPPORTED_RRULE = "UNSUPPORTED_RRULE"
}

/** 待办时间值（编辑入参）。 */
sealed interface VTodoTime {
    /** 全天日期（序列化为 `;VALUE=DATE:YYYYMMDD`）。 */
    data class AllDay(val date: LocalDate) : VTodoTime

    /**
     * 精确时刻。
     * - [floating] = true 且 [tzid] == null 时序列化为浮动墙上时间（按 `systemZone`）；
     * - [tzid] 非空时序列化为 `;TZID=<tzid>:<local>`；
     * - 其余序列化为 UTC `Z`。
     */
    data class InstantTime(
        val instant: Instant,
        val floating: Boolean = false,
        val tzid: String? = null,
    ) : VTodoTime
}

/** 待办提醒规则（避免 `core.ical -> core.model` 新增遗留依赖边）。 */
sealed interface VTodoReminder {
    data class BeforeDue(val minutes: Int) : VTodoReminder {
        init {
            require(minutes >= 0) { "提前分钟数不能为负：$minutes" }
        }
    }

    data class AllDayAt(val dayOffset: Int, val time: LocalTime) : VTodoReminder
}

/** `VTODO` 创建/编辑草稿（纯值对象，无 Android 依赖）。 */
data class VTodoDraft(
    val summary: String,
    val description: String? = null,
    val status: String? = null,
    val percentComplete: Int? = null,
    val priority: Int? = null,
    val parentUid: String? = null,
    val dtStart: VTodoTime? = null,
    val due: VTodoTime? = null,
    /** RFC 5545 `DURATION` 文本（如 `P2D` / `PT3H`）；禁止与 [due] 同时非空。 */
    val duration: String? = null,
    val rrule: String? = null,
    val reminders: List<VTodoReminder> = emptyList(),
    val preserveOriginalAlarms: Boolean = false,
    /** 为 `true` 时在 `update(...)` 中逐字保留原有 `DTSTART`、`DUE` 与 `DURATION` 物理行（规避 DST 缺口偏移、秒数截断与浮动/TZID 改写）。 */
    val preserveOriginalTemporal: Boolean = false,
    val completedAt: Instant? = null,
) {
    init {
        require(!(due != null && duration != null)) { "VTODO 禁止同时写入 DUE 与 DURATION" }
        require(percentComplete == null || percentComplete in 0..100) { "PERCENT-COMPLETE 必须在 0..100 之间" }
        require(priority == null || priority in 0..9) { "PRIORITY 必须在 0..9 之间" }
    }
}

/** 解析后的 `VTODO` 语义视图（未知属性与非 DISPLAY `VALARM` 仍完整保留在 [IcsDocument] 中）。 */
data class ParsedVTodo(
    val uid: String,
    val summary: String,
    val description: String?,
    val status: String?,
    val percentComplete: Int?,
    val priority: Int?,
    val parentUid: String?,
    val dtStart: IcsDateTime?,
    val due: IcsDateTime?,
    val duration: String?,
    val rrule: String?,
    val completed: IcsDateTime?,
    val recurrenceId: IcsDateTime?,
    val alarms: List<ParsedValarm>,
    val sequence: Int?,
    val hasRecurrenceOverrides: Boolean = false,
    val vtimezones: Map<String, String> = emptyMap(),
) {
    val displayAlarms: List<ParsedValarm> get() = alarms.filter { it.isDisplay }
    val isCompleted: Boolean get() = status?.equals("COMPLETED", ignoreCase = true) == true
    val hasDuration: Boolean get() = duration != null
}

/**
 * `todos` 索引视图（由 `icalendar_data` 派生，严格对齐 `docs/DESIGN.md` §13.4 时间模型表）。
 *
 * - **仅 `DTSTART`、无 `DUE`、无 `DURATION`**：[effectiveDueEpochMs] 为 `null`、[dueIsAllDay] 为 `false`、[dueDate] 为 `null`；
 *   即使含 `VALARM` 也不产生到期提醒（[earliestReminderEpochMs] = `null`、`reminderMinutes` = `null`）。
 * - **`DTSTART + DURATION`**：推导 [effectiveDueEpochMs]（若 `DTSTART` 为 `DATE` 且 `DURATION` 仅含名义周/日分量，
 *   则 [dueIsAllDay] = `true` 并写 [dueDate]）。
 * - **`DUE;VALUE=DATE` 全天截止**：[dueIsAllDay] = `true`、[dueDate] 存 `YYYY-MM-DD`，
 *   [effectiveDueEpochMs] 取该日在 `systemZone` 的本地 00:00 午夜毫秒（与 `EventIndex` 全天口径一致）；
 *   判定逾期时因 [dueIsAllDay] = `true`，当日结束前可操作，自次日本地午夜（`dueDate + 1d` 的 00:00）转逾期。
 * - **精确 `DUE`（`DATE-TIME`）**：[dueIsAllDay] = `false`、[dueDate] = `null`、[effectiveDueEpochMs] = `dueInstant.toEpochMilli()`，
 *   自 `now >= effectiveDueEpochMs` 转逾期。
 */
data class VTodoIndex(
    val uid: String?,
    val summary: String,
    val description: String?,
    val status: String?,
    val percentComplete: Int?,
    val priority: Int?,
    val parentUid: String?,
    val completedAtEpochMs: Long?,
    val hasDtStart: Boolean,
    val startEpochMs: Long?,
    val hasDue: Boolean,
    val duration: String?,
    val dueIsAllDay: Boolean,
    /** 全天截止日期（`YYYY-MM-DD`），仅 [dueIsAllDay] = `true` 时非空。 */
    val dueDate: String?,
    /**
     * 有效截止毫秒；无有效截止时为 `null`（不触发到期提醒）。
     * 全天截止时定义为 [dueDate] 在 `systemZone` 的本地 00:00 午夜毫秒（当日结束前可操作，次日本地午夜转逾期）。
     */
    val effectiveDueEpochMs: Long?,
    val timezoneId: String?,
    val isFloating: Boolean,
    val rrule: String?,
    val hasRecurrenceOverrides: Boolean,
    val quarantineReason: String?,
    /** 最早可触发 `DISPLAY` `VALARM` 的绝对毫秒；[effectiveDueEpochMs] 为 `null` 时恒为 `null`。 */
    val earliestReminderEpochMs: Long?,
    /** 最早触发提醒相对有效截止的分钟数（提前为正、延后为负、向零取整）；无有效截止或无显示提醒时为 `null`。 */
    val reminderMinutes: Int?,
    val alarms: List<ParsedValarm>,
) {
    val isQuarantined: Boolean get() = quarantineReason != null
    val isReadOnly: Boolean get() = isQuarantined || hasRecurrenceOverrides
}

/** 重复待办推进结果。 */
sealed interface VTodoRecurrenceNext {
    /** 推进到下一期：生成单次归档副本并更新主任务（`COUNT > 1` 时必写入 `COUNT = N - 1`）。 */
    data class Advanced(
        val slotKey: String,
        val archiveUid: String,
        val archiveIcs: String,
        val masterIcs: String,
        val expectedNextDue: String,
        val expectedNextRrule: String,
        val nextEffectiveDueEpochMs: Long?,
        val nextIsAllDay: Boolean,
        val nextDueDate: LocalDate?,
    ) : VTodoRecurrenceNext

    /** 最后一期完成（`COUNT = 1` 或下一期超出 `UNTIL`）：不生成归档副本，主任务置 COMPLETED 并保留原 `RRULE`。 */
    data class Finalized(
        val slotKey: String,
        val masterIcs: String,
        val rrule: String,
        val completedAt: Instant,
    ) : VTodoRecurrenceNext

    /** 无法安全推进（隔离资源、非法 `COUNT`、存在 `RECURRENCE-ID` 例外、非重复或不支持的 `RRULE`）。 */
    data class Rejected(
        val reason: String,
        val message: String,
    ) : VTodoRecurrenceNext
}

/**
 * 无损行保留 `VTODO` 编辑器（`docs/DESIGN.md` §13.4 第 2–3 节）。
 *
 * - 未修改行、未知 `X-*` 属性、非 `DISPLAY` `VALARM` 与未改动行的折行形态逐字节保留；
 * - 写入 `DUE` 必删 `DURATION`，写入 `DURATION` 必删 `DUE`；
 * - `RELATED-TO;RELTYPE=PARENT`（及缺省 `RELTYPE`）映射为 `parentUid`，其余 `RELTYPE` 行原样保留；
 * - 隔离资源（混合组件、多 UID、缺 UID、畸形 ICS、非法 `COUNT`）与含 `RECURRENCE-ID` 分离组件的主任务禁止破坏性编辑。
 */
class VTodoEditor(
    private val timezoneResolver: TimezoneResolver = DefaultTimezoneResolver.builtin,
) {

    /** 整份 iCalendar 表示的明确指纹（复用 [IcsDocument.representationFingerprint]）。 */
    fun representationFingerprint(ics: String): String? = IcsDocument.representationFingerprint(ics)

    /** 分类检查资源隔离原因；可正常处理时返回 `null`。 */
    fun classify(ics: String): String? = inspectDocument(ics).quarantineReason

    /** 解析主 `VTODO` 语义视图；资源畸形或缺少 `VTODO` 时返回 `null`。 */
    fun parse(ics: String, uid: String? = null, systemZone: ZoneId = ZoneId.systemDefault()): ParsedVTodo? {
        val inspection = inspectDocument(ics)
        val calendar = inspection.calendar ?: return null
        val nodes = inspection.vtodoNodes
        if (nodes.isEmpty()) return null
        val candidates = if (uid == null) nodes else nodes.filter { uidOf(it) == uid }
        if (candidates.isEmpty()) return null
        val master = candidates.firstOrNull { it.prop("RECURRENCE-ID") == null } ?: candidates.first()
        val hasOverrides = candidates.any { it.prop("RECURRENCE-ID") != null }
        val vtimezones = collectVtimezones(calendar)
        val zoneOfTzid = zoneLookup(vtimezones)
        return parseNode(master, systemZone, zoneOfTzid, hasOverrides, vtimezones)
    }

    /** 派生 `todos` 索引；畸形/隔离资源不抛异常，通过 [VTodoIndex.quarantineReason] 暴露原因。 */
    fun index(ics: String, uid: String? = null, systemZone: ZoneId = ZoneId.systemDefault()): VTodoIndex {
        val inspection = inspectDocument(ics)
        val calendar = inspection.calendar
        val allTodos = inspection.vtodoNodes
        val candidates = when {
            allTodos.isEmpty() -> emptyList()
            uid == null -> allTodos
            else -> allTodos.filter { uidOf(it) == uid }
        }
        val master = candidates.firstOrNull { it.prop("RECURRENCE-ID") == null } ?: candidates.firstOrNull()
        val hasOverrides = candidates.any { it.prop("RECURRENCE-ID") != null }
        val vtimezones = calendar?.let(::collectVtimezones) ?: emptyMap()
        val zoneOfTzid = zoneLookup(vtimezones)

        val baseQuarantine = when {
            inspection.quarantineReason != null -> inspection.quarantineReason
            uid != null && candidates.isEmpty() -> VTodoQuarantine.MALFORMED_ICS
            else -> null
        }

        if (master == null) {
            return emptyQuarantinedIndex(uid, baseQuarantine ?: VTodoQuarantine.MALFORMED_ICS, hasOverrides)
        }

        val parsed = parseNode(master, systemZone, zoneOfTzid, hasOverrides, vtimezones)
        if (parsed == null) {
            return emptyQuarantinedIndex(
                uid = uidOf(master) ?: uid,
                quarantineReason = baseQuarantine ?: VTodoQuarantine.MALFORMED_ICS,
                hasOverrides = hasOverrides,
            )
        }

        val timingResult = deriveTiming(master, parsed, systemZone, zoneOfTzid)
        val rruleReason = parsed.rrule?.let { if (inspectRruleCountIssue(it)) VTodoQuarantine.INVALID_RRULE_COUNT else null }
        val quarantine = baseQuarantine ?: rruleReason ?: timingResult.errorReason

        val timing = timingResult.timing
        val completedMs = parsed.completed?.let { dt ->
            resolveCompletedEpochMs(dt, systemZone, zoneOfTzid)
        }
        val (earliestReminderMs, reminderMinutes) = if (timing?.effectiveDueInstant != null) {
            earliestDisplayReminder(parsed.alarms, timing.startInstant, timing.effectiveDueInstant)
        } else {
            null to null
        }

        return VTodoIndex(
            uid = parsed.uid.takeIf { it.isNotBlank() },
            summary = parsed.summary,
            description = parsed.description,
            status = parsed.status,
            percentComplete = parsed.percentComplete,
            priority = parsed.priority,
            parentUid = parsed.parentUid,
            completedAtEpochMs = completedMs,
            hasDtStart = parsed.dtStart != null,
            startEpochMs = timing?.startInstant?.toEpochMilli(),
            hasDue = parsed.due != null,
            duration = parsed.duration,
            dueIsAllDay = timing?.dueIsAllDay ?: false,
            dueDate = timing?.dueDate?.toString(),
            effectiveDueEpochMs = timing?.effectiveDueInstant?.toEpochMilli(),
            timezoneId = timing?.timezoneId,
            isFloating = timing?.isFloating ?: false,
            rrule = parsed.rrule,
            hasRecurrenceOverrides = hasOverrides,
            quarantineReason = quarantine,
            earliestReminderEpochMs = earliestReminderMs,
            reminderMinutes = reminderMinutes,
            alarms = parsed.alarms,
        )
    }

    /** 新建规范 `VTODO` `VCALENDAR`（标准重复任务若仅传 [VTodoDraft.due] 会自动补写同类型 `DTSTART`）。 */
    fun create(draft: VTodoDraft, uid: String, now: Instant, systemZone: ZoneId = ZoneId.systemDefault()): String {
        require(uid.isNotBlank()) { "VTODO UID 不能为空" }
        draft.duration?.let(::validatePositiveDuration)
        require(!(draft.duration != null && draft.dtStart == null)) { "使用 DURATION 必须同时指定 DTSTART" }
        draft.rrule?.takeIf { it.isNotBlank() }?.let {
            require(!inspectRruleCountIssue(it)) { "非法 RRULE COUNT: $it" }
        }

        val effectiveDtStart = if (!draft.rrule.isNullOrBlank() && draft.dtStart == null && draft.due != null) {
            draft.due
        } else {
            draft.dtStart
        }
        validateDraftOrder(effectiveDtStart, draft.due, systemZone)

        val stamp = IcsFormat.utc(now)
        val lines = ArrayList<IcsContentLine>()
        lines += IcsContentLine.begin("VCALENDAR")
        lines += IcsContentLine.of("VERSION", "2.0")
        lines += IcsContentLine.of("PRODID", DefaultIcsEditor.PRODID)
        lines += IcsContentLine.of("CALSCALE", "GREGORIAN")
        lines += IcsContentLine.begin("VTODO")
        lines += IcsContentLine.of("UID", IcsText.escape(uid))
        lines += IcsContentLine.of("DTSTAMP", stamp)
        lines += IcsContentLine.of("CREATED", stamp)
        lines += IcsContentLine.of("LAST-MODIFIED", stamp)
        lines += IcsContentLine.of("SEQUENCE", "0")

        effectiveDtStart?.let { lines += formatTimeLine("DTSTART", it, systemZone) }
        draft.due?.let { lines += formatTimeLine("DUE", it, systemZone) }
        draft.duration?.let { lines += IcsContentLine.of("DURATION", it.trim().uppercase()) }

        lines += IcsContentLine.of("SUMMARY", IcsText.escape(draft.summary))
        draft.description?.takeIf { it.isNotEmpty() }?.let {
            lines += IcsContentLine.of("DESCRIPTION", IcsText.escape(it))
        }
        lines += IcsContentLine.of("STATUS", (draft.status?.trim()?.uppercase()).takeUnless { it.isNullOrBlank() } ?: STATUS_NEEDS_ACTION)
        draft.percentComplete?.let { lines += IcsContentLine.of("PERCENT-COMPLETE", it.toString()) }
        draft.priority?.let { lines += IcsContentLine.of("PRIORITY", it.toString()) }
        draft.completedAt?.let { lines += IcsContentLine.of("COMPLETED", IcsFormat.utc(it)) }
        draft.parentUid?.takeIf { it.isNotBlank() }?.let {
            lines += IcsContentLine.of("RELATED-TO", IcsText.escape(it), ";RELTYPE=PARENT")
        }
        draft.rrule?.takeIf { it.isNotBlank() }?.let {
            lines += IcsContentLine.of("RRULE", it.trim())
        }

        val derivedDue = deriveDraftDue(effectiveDtStart, draft.due, draft.duration, systemZone)
        if (derivedDue != null && draft.reminders.isNotEmpty()) {
            for (block in todoAlarmBlocks(draft.reminders, derivedDue.first, derivedDue.second, systemZone, draft.summary)) {
                lines += IcsContentLine.begin("VALARM")
                lines += block
                lines += IcsContentLine.end("VALARM")
            }
        }

        lines += IcsContentLine.end("VTODO")
        lines += IcsContentLine.end("VCALENDAR")
        return IcsDocument(lines).serialize()
    }

    /** 冲突另存副本，只替换主任务的 UID，保留扩展属性与提醒。 */
    fun copyWithUid(ics: String, uid: String?, newUid: String, now: Instant, zone: ZoneId): String {
        require(newUid.isNotBlank())
        val ctx = locateEditable(ics, uid, zone)
        val editor = TodoComponentEditor(ctx.node.bodyLines.toMutableList())
        editor.setTextProp("UID", newUid)
        bumpRevision(editor, now)
        return rebuild(ctx.doc, ctx.node, editor.body).serialize(preserveFolding = true)
    }

    /** 只修改备注并更新修订信息，保留其他属性和提醒。 */
    fun updateDescription(ics: String, uid: String?, description: String, now: Instant, systemZone: ZoneId = ZoneId.systemDefault()): String {
        val ctx = locateEditable(ics, uid, systemZone)
        val editor = TodoComponentEditor(ctx.node.bodyLines.toMutableList())
        editor.setOptionalText("DESCRIPTION", description)
        bumpRevision(editor, now)
        return rebuild(ctx.doc, ctx.node, editor.body).serialize(preserveFolding = true)
    }

    /** 外科编辑主 `VTODO`：未改行与非 `DISPLAY` `VALARM` 原文逐字保留；写 `DUE` 必删 `DURATION`，写 `DURATION` 必删 `DUE`。 */
    fun update(ics: String, uid: String?, draft: VTodoDraft, now: Instant, systemZone: ZoneId = ZoneId.systemDefault()): String {
        val ctx = locateEditable(ics, uid, systemZone)
        draft.duration?.let(::validatePositiveDuration)
        draft.rrule?.takeIf { it.isNotBlank() }?.let {
            require(!inspectRruleCountIssue(it)) { "非法 RRULE COUNT: $it" }
        }
        val effectiveDtStart = if (!draft.rrule.isNullOrBlank() && draft.dtStart == null && draft.due != null) {
            draft.due
        } else {
            draft.dtStart
        }
        val editor = TodoComponentEditor(ctx.node.bodyLines.toMutableList())
        editor.setTextProp("SUMMARY", draft.summary)
        editor.setOptionalText("DESCRIPTION", draft.description)
        if (!draft.preserveOriginalTemporal) {
            require(!(draft.duration != null && effectiveDtStart == null)) { "使用 DURATION 必须同时指定 DTSTART" }
            validateDraftOrder(effectiveDtStart, draft.due, systemZone)
            applyTimeProp(editor, "DTSTART", ctx.parsed.dtStart, effectiveDtStart, ctx.zoneOfTzid, systemZone, TIME_ANCHORS)
            when {
                draft.due != null -> {
                    applyTimeProp(editor, "DUE", ctx.parsed.due, draft.due, ctx.zoneOfTzid, systemZone, TIME_ANCHORS)
                    editor.removeProp("DURATION")
                }
                draft.duration != null -> {
                    val normalizedDuration = draft.duration.trim().uppercase()
                    val existing = editor.prop("DURATION")
                    if (existing == null) {
                        editor.insert(IcsContentLine.of("DURATION", normalizedDuration), TIME_ANCHORS)
                    } else if (!existing.value.trim().equals(normalizedDuration, ignoreCase = true)) {
                        editor.replace(existing, existing.withValue(normalizedDuration))
                    }
                    editor.removeProp("DUE")
                }
                else -> {
                    editor.removeProp("DUE")
                    editor.removeProp("DURATION")
                }
            }
        }
        applyOptionalScalar(editor, "STATUS", draft.status?.trim()?.uppercase(), META_ANCHORS)
        applyOptionalScalar(editor, "PERCENT-COMPLETE", draft.percentComplete?.toString(), META_ANCHORS)
        applyOptionalScalar(editor, "PRIORITY", draft.priority?.toString(), META_ANCHORS)
        applyOptionalScalar(editor, "COMPLETED", draft.completedAt?.let(IcsFormat::utc), META_ANCHORS)
        applyParentRelation(editor, draft.parentUid)
        applyRrule(editor, draft.rrule)

        if (!draft.preserveOriginalAlarms) {
            val derivedDue: Pair<LocalDate?, Instant>? = if (draft.preserveOriginalTemporal) {
                val parsedDue = ctx.parsed.due
                when {
                    parsedDue != null && parsedDue.isDateOnly ->
                        parsedDue.localDate to parsedDue.localDate.atStartOfDay(systemZone).toInstant()
                    parsedDue != null ->
                        (resolveOrNull(parsedDue, systemZone, ctx.zoneOfTzid) as? ResolvedDateTime.AtInstant)
                            ?.let { null to it.instant }
                    ctx.parsed.dtStart != null && !ctx.parsed.duration.isNullOrBlank() -> {
                        val idx = index(ics, uid, systemZone)
                        idx.effectiveDueEpochMs?.let { ms ->
                            val inst = Instant.ofEpochMilli(ms)
                            if (idx.dueIsAllDay) {
                                inst.atZone(systemZone).toLocalDate() to inst
                            } else {
                                null to inst
                            }
                        }
                    }
                    else -> null
                }
            } else {
                deriveDraftDue(effectiveDtStart, draft.due, draft.duration, systemZone)
            }
            val blocks = if (derivedDue != null) {
                todoAlarmBlocks(draft.reminders, derivedDue.first, derivedDue.second, systemZone, draft.summary)
            } else {
                emptyList()
            }
            ValarmSyntax.applyDisplayAlarms(editor.body, blocks)
        }

        bumpRevision(editor, now)
        return rebuild(ctx.doc, ctx.node, editor.body).serialize(preserveFolding = true)
    }

    /** 完成非重复待办（写 `STATUS:COMPLETED`、`PERCENT-COMPLETE:100`、`COMPLETED:<now>`，保留未知属性与非 DISPLAY 提醒）。 */
    fun completeNonRecurring(ics: String, uid: String?, now: Instant, systemZone: ZoneId = ZoneId.systemDefault()): String {
        val ctx = locateEditable(ics, uid, systemZone)
        require(ctx.parsed.rrule == null) { "重复待办请使用 VTodoRecurrenceMath.advance 推进" }
        val editor = TodoComponentEditor(ctx.node.bodyLines.toMutableList())
        markCompleted(editor, now)
        bumpRevision(editor, now)
        return rebuild(ctx.doc, ctx.node, editor.body).serialize(preserveFolding = true)
    }

    /** 重新打开已完成待办（置 `STATUS:NEEDS-ACTION`，清空 `COMPLETED` 与 `PERCENT-COMPLETE`，保留原 `RRULE` 与未知行）。 */
    fun reopen(ics: String, uid: String?, now: Instant, systemZone: ZoneId = ZoneId.systemDefault()): String {
        val ctx = locateEditable(ics, uid, systemZone)
        val editor = TodoComponentEditor(ctx.node.bodyLines.toMutableList())
        markActive(editor)
        bumpRevision(editor, now)
        return rebuild(ctx.doc, ctx.node, editor.body).serialize(preserveFolding = true)
    }

    // ---------------------------------------------------------------- 内部：定位与解析

    internal class Inspection(
        val doc: IcsDocument,
        val calendar: IcsNode?,
        val vtodoNodes: List<IcsNode>,
        val quarantineReason: String?,
    )

    internal class LocatedTodo(
        val doc: IcsDocument,
        val node: IcsNode,
        val parsed: ParsedVTodo,
        val zoneOfTzid: (String) -> ZoneId,
    )

    internal fun inspectDocument(ics: String): Inspection {
        val doc = IcsDocument.parse(ics)
        if (!isWellFormedCalendar(doc)) {
            return Inspection(doc, null, emptyList(), VTodoQuarantine.MALFORMED_ICS)
        }
        val calendar = doc.root.children.single()
        val events = calendar.findAll("VEVENT")
        val todos = calendar.findAll("VTODO")
        if (todos.isEmpty()) {
            return Inspection(doc, calendar, emptyList(), VTodoQuarantine.MALFORMED_ICS)
        }
        if (events.isNotEmpty()) {
            return Inspection(doc, calendar, todos, VTodoQuarantine.MIXED_COMPONENTS)
        }
        val uids = todos.map { uidOf(it)?.trim() }
        if (uids.any { it.isNullOrEmpty() }) {
            return Inspection(doc, calendar, todos, VTodoQuarantine.MISSING_UID)
        }
        if (uids.toSet().size > 1) {
            return Inspection(doc, calendar, todos, VTodoQuarantine.MULTIPLE_UIDS)
        }
        return Inspection(doc, calendar, todos, null)
    }

    internal fun locateEditable(ics: String, uid: String?, systemZone: ZoneId): LocatedTodo {
        val inspection = inspectDocument(ics)
        if (inspection.quarantineReason != null) {
            throw IllegalStateException("VTODO 资源已隔离（${inspection.quarantineReason}），禁止修改")
        }
        val calendar = inspection.calendar ?: throw IllegalStateException("VTODO 资源畸形（${VTodoQuarantine.MALFORMED_ICS}）")
        val candidates = if (uid == null) inspection.vtodoNodes else inspection.vtodoNodes.filter { uidOf(it) == uid }
        if (candidates.isEmpty()) throw IllegalArgumentException("VCALENDAR 中没有 UID 为 \"$uid\" 的 VTODO")
        if (candidates.any { it.prop("RECURRENCE-ID") != null }) {
            throw IllegalStateException("VTODO 含 RECURRENCE-ID 分离组件（${VTodoQuarantine.HAS_RECURRENCE_OVERRIDES}），禁止破坏性修改")
        }
        val master = candidates.first()
        val vtimezones = collectVtimezones(calendar)
        val zoneOfTzid = zoneLookup(vtimezones)
        val parsed = parseNode(master, systemZone, zoneOfTzid, hasOverrides = false, vtimezones = vtimezones)
            ?: throw IllegalStateException("VTODO 解析失败（${VTodoQuarantine.MALFORMED_ICS}）")
        if (parsed.rrule != null && inspectRruleCountIssue(parsed.rrule)) {
            throw IllegalStateException("VTODO RRULE COUNT 非法（${VTodoQuarantine.INVALID_RRULE_COUNT}），禁止修改")
        }
        return LocatedTodo(inspection.doc, master, parsed, zoneOfTzid)
    }

    internal fun collectVtimezones(calendar: IcsContainer): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        for (node in calendar.children.filter { IcsText.nameEquals(it.name, "VTIMEZONE") }) {
            val tzid = node.prop("TZID")?.value?.trim()?.let(IcsText::unquote)?.takeIf { it.isNotEmpty() } ?: continue
            val declaration = node.componentLines.joinToString("\r\n") { it.raw } + "\r\n"
            val previous = out.putIfAbsent(tzid, declaration)
            if (previous != null && previous != declaration) out[tzid] = ""
        }
        return Collections.unmodifiableMap(LinkedHashMap(out))
    }

    internal fun zoneLookup(vtimezones: Map<String, String>): (String) -> ZoneId =
        if (timezoneResolver is DefaultTimezoneResolver) {
            { tzid -> resolveIcsZone(vtimezones, tzid) }
        } else {
            { tzid -> timezoneResolver.resolve(tzid, vtimezones[tzid], DefaultTimezoneResolver.utc) }
        }

    internal fun uidOf(node: IcsNode): String? = node.prop("UID")?.value?.let(IcsText::unescape)

    internal fun parseNode(
        node: IcsNode,
        systemZone: ZoneId,
        zoneOfTzid: (String) -> ZoneId,
        hasOverrides: Boolean,
        vtimezones: Map<String, String>,
    ): ParsedVTodo? {
        val dtStartLine = node.prop("DTSTART")
        val dtStart = if (dtStartLine != null) DefaultIcsEditor.parseDateTime(dtStartLine) ?: return null else null
        val dueLine = node.prop("DUE")
        val due = if (dueLine != null) DefaultIcsEditor.parseDateTime(dueLine) ?: return null else null
        val completedLine = node.prop("COMPLETED")
        val completed = completedLine?.let(DefaultIcsEditor::parseDateTime)
        val recIdLine = node.prop("RECURRENCE-ID")
        val recurrenceId = recIdLine?.let(DefaultIcsEditor::parseDateTime)
        return ParsedVTodo(
            uid = uidOf(node) ?: "",
            summary = node.prop("SUMMARY")?.value?.let(IcsText::unescape) ?: "",
            description = node.prop("DESCRIPTION")?.value?.let(IcsText::unescape),
            status = node.prop("STATUS")?.value?.trim()?.takeIf { it.isNotEmpty() }?.uppercase(),
            percentComplete = node.prop("PERCENT-COMPLETE")?.value?.trim()?.toIntOrNull(),
            priority = node.prop("PRIORITY")?.value?.trim()?.toIntOrNull(),
            parentUid = findParentRelation(node)?.value?.let(IcsText::unescape)?.takeIf { it.isNotBlank() },
            dtStart = dtStart,
            due = due,
            duration = node.prop("DURATION")?.value?.trim()?.takeIf { it.isNotEmpty() },
            rrule = node.prop("RRULE")?.value?.trim()?.takeIf { it.isNotEmpty() },
            completed = completed,
            recurrenceId = recurrenceId,
            alarms = ValarmSyntax.parseAlarms(node, systemZone, zoneOfTzid),
            sequence = node.prop("SEQUENCE")?.value?.trim()?.toIntOrNull(),
            hasRecurrenceOverrides = hasOverrides,
            vtimezones = vtimezones,
        )
    }

    internal class DerivedTiming(
        val startInstant: Instant?,
        val effectiveDueInstant: Instant?,
        val dueIsAllDay: Boolean,
        val dueDate: LocalDate?,
        val timezoneId: String?,
        val isFloating: Boolean,
    )

    internal class TimingDerivation(
        val timing: DerivedTiming?,
        val errorReason: String?,
    )

    internal fun deriveTiming(
        node: IcsNode,
        parsed: ParsedVTodo,
        systemZone: ZoneId,
        zoneOfTzid: (String) -> ZoneId,
    ): TimingDerivation {
        val dtStart = parsed.dtStart
        val due = parsed.due
        val durationText = parsed.duration

        if (due != null && durationText != null) {
            return TimingDerivation(null, VTodoQuarantine.MALFORMED_ICS)
        }

        val startResolved = dtStart?.let { resolveOrNull(it, systemZone, zoneOfTzid) }
        if (dtStart != null && startResolved == null) {
            return TimingDerivation(null, VTodoQuarantine.MALFORMED_ICS)
        }
        val startInstant = when (startResolved) {
            is ResolvedDateTime.DateOnly -> startResolved.startInstant
            is ResolvedDateTime.AtInstant -> startResolved.instant
            null -> null
        }

        val anchorForMeta = due ?: dtStart
        val metaZone = when {
            anchorForMeta == null || anchorForMeta.isDateOnly || anchorForMeta.isUtc -> null
            anchorForMeta.tzid != null -> {
                val z = zoneOfTzid(anchorForMeta.tzid)
                if (!DefaultTimezoneResolver.isUtc(z)) z.id else null
            }
            else -> null
        }
        val isFloating = anchorForMeta != null && !anchorForMeta.isDateOnly && !anchorForMeta.isUtc && anchorForMeta.tzid == null

        if (due != null) {
            val dueResolved = resolveOrNull(due, systemZone, zoneOfTzid)
                ?: return TimingDerivation(null, VTodoQuarantine.MALFORMED_ICS)
            val (dueIsAllDay, dueDate, dueInstant) = when (dueResolved) {
                is ResolvedDateTime.DateOnly -> Triple(true, dueResolved.date, dueResolved.startInstant)
                is ResolvedDateTime.AtInstant -> Triple(false, null, dueResolved.instant)
            }
            if (dtStart != null && startInstant != null) {
                val invalidOrder = if (dtStart.isDateOnly && due.isDateOnly) {
                    due.localDate.isBefore(dtStart.localDate)
                } else {
                    dueInstant.isBefore(startInstant)
                }
                if (invalidOrder) return TimingDerivation(null, VTodoQuarantine.MALFORMED_ICS)
            }
            return TimingDerivation(
                DerivedTiming(startInstant, dueInstant, dueIsAllDay, dueDate, metaZone, isFloating),
                null,
            )
        }

        if (durationText != null) {
            if (dtStart == null || startResolved == null || startInstant == null) {
                return TimingDerivation(null, VTodoQuarantine.MALFORMED_ICS)
            }
            val parts = try {
                IcsDuration.parseParts(durationText)
            } catch (_: IllegalArgumentException) {
                return TimingDerivation(null, VTodoQuarantine.MALFORMED_ICS)
            } catch (_: ArithmeticException) {
                return TimingDerivation(null, VTodoQuarantine.MALFORMED_ICS)
            }
            if (parts.negative) {
                return TimingDerivation(null, VTodoQuarantine.MALFORMED_ICS)
            }
            val timing = try {
                when (startResolved) {
                    is ResolvedDateTime.DateOnly -> {
                        if (parts.clock.isZero) {
                            val endDate = startResolved.date.plusDays(parts.nominalDays)
                            DerivedTiming(
                                startInstant = startInstant,
                                effectiveDueInstant = endDate.atStartOfDay(systemZone).toInstant(),
                                dueIsAllDay = true,
                                dueDate = endDate,
                                timezoneId = null,
                                isFloating = false,
                            )
                        } else {
                            val endInstant = startInstant.plus(Duration.ofDays(parts.nominalDays)).plus(parts.clock)
                            DerivedTiming(startInstant, endInstant, false, null, null, false)
                        }
                    }
                    is ResolvedDateTime.AtInstant -> {
                        val endInstant = dtStart.localDateTime
                            .plusDays(parts.nominalDays)
                            .atZone(startResolved.zone)
                            .toInstant()
                            .plus(parts.clock)
                        DerivedTiming(startInstant, endInstant, false, null, metaZone, isFloating)
                    }
                }
            } catch (_: DateTimeException) {
                return TimingDerivation(null, VTodoQuarantine.MALFORMED_ICS)
            } catch (_: ArithmeticException) {
                return TimingDerivation(null, VTodoQuarantine.MALFORMED_ICS)
            }
            return TimingDerivation(timing, null)
        }

        // 仅 DTSTART（无 DUE、无 DURATION）或完全无时间字段：effectiveDueEpochMs = null
        return TimingDerivation(
            DerivedTiming(
                startInstant = startInstant,
                effectiveDueInstant = null,
                dueIsAllDay = false,
                dueDate = null,
                timezoneId = metaZone,
                isFloating = isFloating,
            ),
            null,
        )
    }

    private fun earliestDisplayReminder(
        alarms: List<ParsedValarm>,
        startInstant: Instant?,
        effectiveDueInstant: Instant,
    ): Pair<Long?, Int?> {
        var earliest: Instant? = null
        for (alarm in alarms) {
            if (!alarm.isDisplay) continue
            val trigger = alarm.trigger ?: continue
            val instant = when (trigger) {
                is AlarmTrigger.Absolute -> trigger.instant
                is AlarmTrigger.Relative -> {
                    val anchor = if (trigger.relatedStart) startInstant ?: effectiveDueInstant else effectiveDueInstant
                    ValarmSyntax.resolveTriggerInstant(trigger, anchor, effectiveDueInstant)
                }
            } ?: continue
            if (earliest == null || instant.isBefore(earliest)) earliest = instant
        }
        val best = earliest ?: return null to null
        val leadMinutes = try {
            Duration.between(best, effectiveDueInstant).toMinutes().toInt()
        } catch (_: ArithmeticException) {
            return best.toEpochMilli() to null
        }
        return best.toEpochMilli() to leadMinutes
    }

    private fun emptyQuarantinedIndex(uid: String?, quarantineReason: String, hasOverrides: Boolean): VTodoIndex =
        VTodoIndex(
            uid = uid,
            summary = "",
            description = null,
            status = null,
            percentComplete = null,
            priority = null,
            parentUid = null,
            completedAtEpochMs = null,
            hasDtStart = false,
            startEpochMs = null,
            hasDue = false,
            duration = null,
            dueIsAllDay = false,
            dueDate = null,
            effectiveDueEpochMs = null,
            timezoneId = null,
            isFloating = false,
            rrule = null,
            hasRecurrenceOverrides = hasOverrides,
            quarantineReason = quarantineReason,
            earliestReminderEpochMs = null,
            reminderMinutes = null,
            alarms = emptyList(),
        )

    private fun resolveCompletedEpochMs(
        dt: IcsDateTime,
        systemZone: ZoneId,
        zoneOfTzid: (String) -> ZoneId,
    ): Long? = when (val resolved = resolveOrNull(dt, systemZone, zoneOfTzid)) {
        is ResolvedDateTime.AtInstant -> resolved.instant.toEpochMilli()
        is ResolvedDateTime.DateOnly -> resolved.startInstant.toEpochMilli()
        null -> null
    }

    // ---------------------------------------------------------------- 内部：编辑辅助

    private fun formatTimeLine(propName: String, time: VTodoTime, systemZone: ZoneId): IcsContentLine = when (time) {
        is VTodoTime.AllDay -> IcsContentLine.of(propName, IcsFormat.date(time.date), ";VALUE=DATE")
        is VTodoTime.InstantTime -> when {
            time.tzid != null -> {
                val zone = timezoneResolver.resolve(time.tzid, null, DefaultTimezoneResolver.utc)
                IcsContentLine.of(propName, IcsFormat.local(time.instant.atZone(zone).toLocalDateTime()), ";TZID=${time.tzid}")
            }
            time.floating -> IcsContentLine.of(propName, IcsFormat.local(time.instant.atZone(systemZone).toLocalDateTime()))
            else -> IcsContentLine.of(propName, IcsFormat.utc(time.instant))
        }
    }

    private fun applyTimeProp(
        editor: TodoComponentEditor,
        propName: String,
        current: IcsDateTime?,
        target: VTodoTime?,
        zoneOfTzid: (String) -> ZoneId,
        systemZone: ZoneId,
        anchors: List<String>,
    ) {
        val existing = editor.prop(propName)
        if (target == null) {
            if (existing != null) editor.remove(existing)
            return
        }
        val newLine = when {
            existing == null || current == null -> formatTimeLine(propName, target, systemZone)
            target is VTodoTime.AllDay && current.isDateOnly ->
                existing.withValue(IcsFormat.date(target.date))
            target is VTodoTime.InstantTime && !current.isDateOnly && target.tzid != null &&
                current.tzid != null && target.tzid.equals(current.tzid, ignoreCase = true) ->
                existing.withValue(IcsFormat.local(target.instant.atZone(zoneOfTzid(current.tzid)).toLocalDateTime()))
            target is VTodoTime.InstantTime && !current.isDateOnly && target.tzid == null && !target.floating ->
                when {
                    current.tzid != null -> existing.withValue(IcsFormat.local(target.instant.atZone(zoneOfTzid(current.tzid)).toLocalDateTime()))
                    current.isUtc -> existing.withValue(IcsFormat.utc(target.instant))
                    else -> existing.withValue(IcsFormat.local(target.instant.atZone(systemZone).toLocalDateTime()))
                }
            else -> formatTimeLine(propName, target, systemZone)
        }
        if (existing == null) {
            editor.insert(newLine, anchors)
        } else if (existing.raw != newLine.raw) {
            editor.replace(existing, newLine)
        }
    }

    private fun validateDraftOrder(dtStart: VTodoTime?, due: VTodoTime?, systemZone: ZoneId) {
        if (dtStart == null || due == null) return
        val startInstant = when (dtStart) {
            is VTodoTime.AllDay -> dtStart.date.atStartOfDay(systemZone).toInstant()
            is VTodoTime.InstantTime -> dtStart.instant
        }
        val dueInstant = when (due) {
            is VTodoTime.AllDay -> due.date.atStartOfDay(systemZone).toInstant()
            is VTodoTime.InstantTime -> due.instant
        }
        val invalid = if (dtStart is VTodoTime.AllDay && due is VTodoTime.AllDay) {
            due.date.isBefore(dtStart.date)
        } else {
            dueInstant.isBefore(startInstant)
        }
        require(!invalid) { "VTODO 的 DUE 不得早于 DTSTART" }
    }

    private fun deriveDraftDue(
        dtStart: VTodoTime?,
        due: VTodoTime?,
        durationText: String?,
        systemZone: ZoneId,
    ): Pair<LocalDate?, Instant>? {
        if (due != null) {
            return when (due) {
                is VTodoTime.AllDay -> due.date to due.date.atStartOfDay(systemZone).toInstant()
                is VTodoTime.InstantTime -> null to due.instant
            }
        }
        if (durationText != null && dtStart != null) {
            val parts = IcsDuration.parseParts(durationText)
            return when (dtStart) {
                is VTodoTime.AllDay -> {
                    if (parts.clock.isZero) {
                        val endDate = dtStart.date.plusDays(parts.nominalDays)
                        endDate to endDate.atStartOfDay(systemZone).toInstant()
                    } else {
                        null to dtStart.date.atStartOfDay(systemZone).toInstant()
                            .plus(Duration.ofDays(parts.nominalDays))
                            .plus(parts.clock)
                    }
                }
                is VTodoTime.InstantTime -> {
                    null to dtStart.instant.plus(Duration.ofDays(parts.nominalDays)).plus(parts.clock)
                }
            }
        }
        return null
    }

    private fun todoAlarmBlocks(
        reminders: List<VTodoReminder>,
        dueAllDayDate: LocalDate?,
        dueInstant: Instant,
        systemZone: ZoneId,
        summary: String,
    ): List<List<IcsContentLine>> =
        reminders
            .map { spec ->
                val duration = when (spec) {
                    is VTodoReminder.BeforeDue -> Duration.ofMinutes(-spec.minutes.toLong())
                    is VTodoReminder.AllDayAt -> {
                        val baseDate = dueAllDayDate ?: dueInstant.atZone(systemZone).toLocalDate()
                        Duration.between(
                            dueInstant,
                            baseDate.plusDays(spec.dayOffset.toLong()).atTime(spec.time).atZone(systemZone).toInstant(),
                        )
                    }
                }
                ValarmSyntax.alarmBlock(summary, duration, explicitRelated = false, relatedEnd = true) to duration
            }
            .sortedBy { it.second }
            .map { it.first }

    private fun applyOptionalScalar(
        editor: TodoComponentEditor,
        propName: String,
        value: String?,
        anchors: List<String>,
    ) {
        val existing = editor.prop(propName)
        if (value.isNullOrBlank()) {
            if (existing != null) editor.remove(existing)
            return
        }
        if (existing == null) {
            editor.insert(IcsContentLine.of(propName, value), anchors)
        } else if (!existing.value.trim().equals(value, ignoreCase = false)) {
            editor.replace(existing, existing.withValue(value))
        }
    }

    private fun applyParentRelation(editor: TodoComponentEditor, parentUid: String?) {
        val existing = findParentRelation(editor.structure())
        if (parentUid.isNullOrBlank()) {
            if (existing != null) editor.remove(existing)
            return
        }
        if (existing != null) {
            if (IcsText.unescape(existing.value) != parentUid) {
                editor.replace(existing, existing.withValue(IcsText.escape(parentUid)))
            }
        } else {
            editor.insert(IcsContentLine.of("RELATED-TO", IcsText.escape(parentUid), ";RELTYPE=PARENT"), META_ANCHORS)
        }
    }

    private fun applyRrule(editor: TodoComponentEditor, rrule: String?) {
        val existing = editor.prop("RRULE")
        if (rrule.isNullOrBlank()) {
            if (existing != null) editor.remove(existing)
            return
        }
        val trimmed = rrule.trim()
        if (existing == null) {
            editor.insert(IcsContentLine.of("RRULE", trimmed), RRULE_ANCHORS)
        } else if (parseRruleParts(existing.value) != parseRruleParts(trimmed)) {
            editor.replace(existing, existing.withValue(trimmed))
        }
    }

    private fun validatePositiveDuration(text: String) {
        val parts = IcsDuration.parseParts(text)
        require(!parts.negative) { "VTODO DURATION 不得为负: $text" }
    }
}

/**
 * `VTODO` 语义相等与确定性归档路径工具（`docs/DESIGN.md` §13.4 第 3 节）。
 */
object VTodoSemantic {

    private val BASE_IGNORED_PROPERTIES = setOf("DTSTAMP", "CREATED", "LAST-MODIFIED", "SEQUENCE", "X-MOZ-GENERATION")
    private val VOLATILE_IGNORED_PROPERTIES = BASE_IGNORED_PROPERTIES + "COMPLETED"
    private val SET_VALUED_PARAMS = setOf("MEMBER", "DELEGATED-FROM", "DELEGATED-TO")
    private val CASE_INSENSITIVE_PARAM_VALUES = setOf(
        "VALUE", "RELTYPE", "RELATED", "ENCODING", "ROLE", "CUTYPE", "PARTSTAT", "RSVP", "RANGE", "FBTYPE", "FMTTYPE", "LANGUAGE",
        "SCHEDULE-AGENT", "SCHEDULE-FORCE-SEND",
    )

    private val editor = VTodoEditor()

    /**
     * 判断两段 ICS 中 [uid] 的 `VTODO` 是否语义一致。
     * - [ignoreVolatile] = `true` 时忽略 `DTSTAMP` / `LAST-MODIFIED` / `SEQUENCE` / `COMPLETED`（及 `CREATED` / `X-MOZ-GENERATION`），
     *   用于归档副本并发幂等比对；
     * - [ignoreVolatile] = `false` 时保留 `COMPLETED` 参与比对。
     * 任一输入畸形或找不到该 UID 时返回 `false`。
     */
    fun equal(
        icsA: String,
        icsB: String,
        uid: String,
        systemZone: ZoneId = ZoneId.systemDefault(),
        ignoreVolatile: Boolean = false,
    ): Boolean {
        val a = fingerprint(icsA, uid, systemZone, ignoreVolatile) ?: return false
        val b = fingerprint(icsB, uid, systemZone, ignoreVolatile) ?: return false
        return a == b
    }

    /**
     * 由 ([masterUid], [slotKey]) 确定性推导归档副本的 `(archiveUid, archiveHref)`。
     * 使用 SHA-256 截断（24 位小写十六进制），保证文件名合法且跨端确定。
     */
    fun archiveUidAndHref(calendarPath: String, masterUid: String, slotKey: String): Pair<String, String> {
        val digest = sha256Hex("$masterUid\u0000$slotKey").take(24)
        val archiveUid = "vtodo-arch-$digest"
        val base = calendarPath.trimEnd('/')
        val archiveHref = if (base.isEmpty()) "/$archiveUid.ics" else "$base/$archiveUid.ics"
        return archiveUid to archiveHref
    }

    private fun fingerprint(ics: String, uid: String, systemZone: ZoneId, ignoreVolatile: Boolean): String? {
        val inspection = editor.inspectDocument(ics)
        val calendar = inspection.calendar ?: return null
        if (inspection.quarantineReason != null) return null
        val nodes = inspection.vtodoNodes.filter { editor.uidOf(it) == uid }
        if (nodes.isEmpty()) return null
        val vtimezones = editor.collectVtimezones(calendar)
        val ignored = if (ignoreVolatile) VOLATILE_IGNORED_PROPERTIES else BASE_IGNORED_PROPERTIES
        return nodes.map { nodeKey(it, vtimezones, ignored) }.sorted().joinToString("\u0000")
    }

    private fun nodeKey(node: IcsNode, vtimezones: Map<String, String>, ignored: Set<String>): String {
        val properties = node.props.map { node.lines[it] }.mapNotNull { propKey(it, ignored) }.sorted()
        val children = node.children.map { childKey(it, ignored) }.sorted()
        val bindings = node.bodyLines.mapNotNull { it.paramValue("TZID") }.distinct().sorted().map { "ZONE:$it:${resolveIcsZone(vtimezones, it).id}" }
        return (properties + children + bindings).joinToString("\u0001")
    }

    private fun childKey(node: IcsNode, ignored: Set<String>): String {
        val properties = node.props.map { node.lines[it] }.mapNotNull { propKey(it, ignored) }.sorted()
        return (listOf("BEGIN:${node.name.trim().uppercase()}") + properties + node.children.map { childKey(it, ignored) }.sorted()).joinToString("\u0001")
    }

    private fun propKey(line: IcsContentLine, ignored: Set<String>): String? {
        val name = line.name.trim().uppercase()
        if (name in ignored || name == "BEGIN" || name == "END") return null
        if (name == "DTSTART" || name == "DUE") return dateTimeKey(name, line)
        if (name == "RRULE") return "RRULE;${paramsKey(line)}:${canonicalRrule(line.value)}"
        return "$name;${paramsKey(line)}:${line.value}"
    }

    private fun dateTimeKey(name: String, line: IcsContentLine): String {
        val params = paramsKey(line, "VALUE", "TZID")
        val dt = DefaultIcsEditor.parseDateTime(line) ?: return "$name;?;$params;${line.value}"
        val tz = dt.tzid ?: if (dt.isUtc) "UTC" else ""
        val normalized = if (dt.isDateOnly) IcsDateTime.ofDate(dt.localDate) else IcsDateTime.ofFloating(dt.localDateTime)
        return "$name;$tz;$params;${normalized.raw}${if (dt.isUtc) "Z" else ""}"
    }

    private fun paramsKey(line: IcsContentLine, vararg skip: String): String =
        line.params
            .filterNot { p -> skip.any { IcsText.nameEquals(p.name, it) } }
            .map { p ->
                val name = p.name.trim().uppercase()
                var values = p.values.map { if (name in CASE_INSENSITIVE_PARAM_VALUES) it.uppercase() else it }
                if (name in SET_VALUED_PARAMS) values = values.sorted()
                "$name=${values.joinToString("\u0002") { "${it.length}:${escapeKey(it)}" }}"
            }
            .sorted()
            .joinToString(";")

    private fun escapeKey(value: String): String =
        if (value.none { it <= '\u0003' }) value else buildString(value.length + 8) {
            for (c in value) {
                if (c in '\u0001'..'\u0003') append("\u0001").append(c.code.toString(16).uppercase().padStart(4, '0')) else append(c)
            }
        }
}

/**
 * 重复待办期次键、推进数学与 412 重读核对（`docs/DESIGN.md` §13.4 第 3 节）。
 */
object VTodoRecurrenceMath {

    private val editor = VTodoEditor()

    /**
     * 推导当前活跃期次的确定性 `slotKey`。
     * 优先级：`DUE`（若存在）→ `DTSTART`；两者均不存在时返回 `null`。
     */
    fun slotKeyOf(parsed: ParsedVTodo, systemZone: ZoneId = ZoneId.systemDefault()): String? {
        val anchor = parsed.due ?: parsed.dtStart ?: return null
        val zoneOfTzid = editor.zoneLookup(parsed.vtimezones)
        return canonicalSlotKey(anchor, systemZone, zoneOfTzid)
    }

    /**
     * 推进一次重复待办完成。
     * - `COUNT=0` 或非法 `COUNT` → [VTodoRecurrenceNext.Rejected]（[VTodoQuarantine.INVALID_RRULE_COUNT]）；
     * - `COUNT=1` → [VTodoRecurrenceNext.Finalized]（不生成归档副本，主任务置 COMPLETED 并保留原 `RRULE`）；
     * - `COUNT>1` → [VTodoRecurrenceNext.Advanced]（生成归档副本 + 推进主任务并写 `COUNT=N-1`，严禁保留旧 `COUNT`）；
     * - 下一期超出 `UNTIL` → [VTodoRecurrenceNext.Finalized]（直接收敛为已完成）。
     */
    fun advance(
        ics: String,
        uid: String,
        completedAt: Instant,
        systemZone: ZoneId = ZoneId.systemDefault(),
        nextDescription: (String) -> String = { it },
    ): VTodoRecurrenceNext {
        val inspection = editor.inspectDocument(ics)
        if (inspection.quarantineReason != null) {
            return VTodoRecurrenceNext.Rejected(inspection.quarantineReason, "资源已隔离：${inspection.quarantineReason}")
        }
        val calendar = inspection.calendar
            ?: return VTodoRecurrenceNext.Rejected(VTodoQuarantine.MALFORMED_ICS, "无法解析 VCALENDAR")
        val candidates = inspection.vtodoNodes.filter { editor.uidOf(it) == uid }
        if (candidates.isEmpty()) {
            return VTodoRecurrenceNext.Rejected(VTodoQuarantine.MALFORMED_ICS, "找不到 UID=$uid 的 VTODO")
        }
        if (candidates.any { it.prop("RECURRENCE-ID") != null }) {
            return VTodoRecurrenceNext.Rejected(VTodoQuarantine.HAS_RECURRENCE_OVERRIDES, "含 RECURRENCE-ID 分离组件")
        }
        val master = candidates.first()
        val vtimezones = editor.collectVtimezones(calendar)
        val zoneOfTzid = editor.zoneLookup(vtimezones)
        val parsed = editor.parseNode(master, systemZone, zoneOfTzid, hasOverrides = false, vtimezones = vtimezones)
            ?: return VTodoRecurrenceNext.Rejected(VTodoQuarantine.MALFORMED_ICS, "VTODO 解析失败")
        val rawRrule = parsed.rrule
            ?: return VTodoRecurrenceNext.Rejected(VTodoQuarantine.NOT_RECURRING, "非重复待办")
        if (inspectRruleCountIssue(rawRrule)) {
            return VTodoRecurrenceNext.Rejected(VTodoQuarantine.INVALID_RRULE_COUNT, "RRULE COUNT 非法：$rawRrule")
        }
        val rule = try {
            Rrule.parse(rawRrule)
        } catch (e: IllegalArgumentException) {
            return VTodoRecurrenceNext.Rejected(VTodoQuarantine.UNSUPPORTED_RRULE, e.message ?: "RRULE 无法解析")
        }
        if (rule.freq !in SUPPORTED_FREQS) {
            return VTodoRecurrenceNext.Rejected(VTodoQuarantine.UNSUPPORTED_RRULE, "暂不支持的频率：${rule.freq}")
        }
        val timingResult = editor.deriveTiming(master, parsed, systemZone, zoneOfTzid)
        if (timingResult.errorReason != null) {
            return VTodoRecurrenceNext.Rejected(timingResult.errorReason, "时间模型非法：${timingResult.errorReason}")
        }
        val slotKey = slotKeyOf(parsed, systemZone)
            ?: return VTodoRecurrenceNext.Rejected(VTodoQuarantine.MALFORMED_ICS, "缺少 DTSTART 与 DUE，无法推进")

        // COUNT == 1：不生成归档副本，直接完成并保留原 RRULE
        if (rule.count == 1) {
            val finalizedBody = master.bodyLines.toMutableList()
            val bodyEditor = TodoComponentEditor(finalizedBody)
            markCompleted(bodyEditor, completedAt)
            bumpRevision(bodyEditor, completedAt)
            val masterIcs = rebuild(inspection.doc, master, bodyEditor.body).serialize(preserveFolding = true)
            return VTodoRecurrenceNext.Finalized(slotKey, masterIcs, rawRrule, completedAt)
        }

        // 计算下一期锚点（有 DTSTART 时以 DTSTART 为锚，仅 DUE 时以 DUE 为锚）
        val hasStart = parsed.dtStart != null
        val anchorDt = parsed.dtStart ?: parsed.due
            ?: return VTodoRecurrenceNext.Rejected(VTodoQuarantine.MALFORMED_ICS, "缺少时间锚点")
        val anchorZone = zoneOfDateTime(anchorDt, systemZone, zoneOfTzid)
        val nextAnchorDt = try {
            computeNextDateTime(anchorDt, rule, anchorZone)
        } catch (e: IllegalArgumentException) {
            return VTodoRecurrenceNext.Rejected(VTodoQuarantine.UNSUPPORTED_RRULE, e.message ?: "无法计算下一期")
        }

        // 检查 UNTIL 是否已超出
        val until = rule.until
        if (until != null && exceedsUntil(nextAnchorDt, until, anchorZone)) {
            val finalizedBody = master.bodyLines.toMutableList()
            val bodyEditor = TodoComponentEditor(finalizedBody)
            markCompleted(bodyEditor, completedAt)
            bumpRevision(bodyEditor, completedAt)
            val masterIcs = rebuild(inspection.doc, master, bodyEditor.body).serialize(preserveFolding = true)
            return VTodoRecurrenceNext.Finalized(slotKey, masterIcs, rawRrule, completedAt)
        }

        // 计算推进后的 DTSTART / DUE / DURATION
        val nextDtStart: IcsDateTime?
        val nextDue: IcsDateTime?
        if (hasStart) {
            nextDtStart = nextAnchorDt
            nextDue = parsed.due?.let { oldDue ->
                shiftDueWithAnchor(parsed.dtStart, oldDue, nextAnchorDt, systemZone, zoneOfTzid)
            }
        } else {
            nextDtStart = null
            nextDue = nextAnchorDt
        }

        // 构建归档副本（单次已完成快照，不含 RRULE）
        val archiveUid = VTodoSemantic.archiveUidAndHref("", uid, slotKey).first
        val archiveIcs = buildArchiveIcs(inspection.doc, master, archiveUid, completedAt)

        // 构建推进后的主任务（COUNT > 1 必递减，绝不保留旧 COUNT）
        val nextRrule = if (rule.count != null && rule.count > 1) {
            replaceRruleCount(rawRrule, rule.count - 1)
        } else {
            rawRrule
        }
        val masterBody = master.bodyLines.toMutableList()
        val masterEditor = TodoComponentEditor(masterBody)
        if (nextDtStart != null) {
            replaceDateTimeValue(masterEditor, "DTSTART", nextDtStart)
        }
        if (nextDue != null) {
            replaceDateTimeValue(masterEditor, "DUE", nextDue)
        }
        val rruleLine = masterEditor.prop("RRULE")
        if (rruleLine != null && nextRrule != rruleLine.value.trim()) {
            masterEditor.replace(rruleLine, rruleLine.withValue(nextRrule))
        }
        masterEditor.prop("DESCRIPTION")?.let { description ->
            val original = IcsText.unescape(description.value)
            val reset = nextDescription(original)
            if (reset != original) masterEditor.setTextProp("DESCRIPTION", reset)
        }
        markActive(masterEditor)
        bumpRevision(masterEditor, completedAt)
        val masterIcs = rebuild(inspection.doc, master, masterEditor.body).serialize(preserveFolding = true)

        // 派生预期下一期有效截止与规范 expectedNextDue
        val nextIndex = editor.index(masterIcs, uid, systemZone)
        val nextDueAnchor = nextDue ?: nextDtStart
        val expectedNextDue = when {
            nextDue != null -> canonicalSlotKey(nextDue, systemZone, zoneOfTzid)
            nextIndex.dueIsAllDay && nextIndex.dueDate != null -> "DATE:${IcsFormat.date(LocalDate.parse(nextIndex.dueDate))}"
            nextIndex.effectiveDueEpochMs != null -> "UTC:${IcsFormat.utc(Instant.ofEpochMilli(nextIndex.effectiveDueEpochMs))}"
            else -> canonicalSlotKey(nextDueAnchor!!, systemZone, zoneOfTzid)
        }
        return VTodoRecurrenceNext.Advanced(
            slotKey = slotKey,
            archiveUid = archiveUid,
            archiveIcs = archiveIcs,
            masterIcs = masterIcs,
            expectedNextDue = expectedNextDue,
            expectedNextRrule = nextRrule,
            nextEffectiveDueEpochMs = nextIndex.effectiveDueEpochMs,
            nextIsAllDay = nextIndex.dueIsAllDay,
            nextDueDate = nextIndex.dueDate?.let(LocalDate::parse),
        )
    }

    /**
     * 主任务 412 冲突重读判定：必须**同时**核对远端符合 [expectedNextDue] 与 [expectedNextRrule]。
     * 严禁仅凭日期晚于 `slotKey` 就判定他端已完成该期（避免吞掉用户手工改期）。
     */
    fun matchesExpectedNext(
        remoteIcs: String,
        uid: String,
        expectedNextDue: String?,
        expectedNextRrule: String?,
        systemZone: ZoneId = ZoneId.systemDefault(),
    ): Boolean {
        val inspection = editor.inspectDocument(remoteIcs)
        if (inspection.quarantineReason != null) return false
        val calendar = inspection.calendar ?: return false
        val candidates = inspection.vtodoNodes.filter { editor.uidOf(it) == uid }
        if (candidates.size != 1 || candidates.single().prop("RECURRENCE-ID") != null) return false
        val master = candidates.single()
        val vtimezones = editor.collectVtimezones(calendar)
        val zoneOfTzid = editor.zoneLookup(vtimezones)
        val parsed = editor.parseNode(master, systemZone, zoneOfTzid, hasOverrides = false, vtimezones = vtimezones)
            ?: return false

        // 1. 核对 RRULE（含精确 COUNT）
        val remoteRrule = parsed.rrule
        val rruleMatches = when {
            expectedNextRrule == null -> remoteRrule == null
            remoteRrule == null -> false
            else -> parseRruleParts(remoteRrule) == parseRruleParts(expectedNextRrule)
        }
        if (!rruleMatches) return false

        // 2. 核对 DUE（或 DTSTART+DURATION 推导的有效截止）
        if (expectedNextDue == null) return parsed.due == null && parsed.duration == null
        val remoteDueKey = when {
            parsed.due != null -> canonicalSlotKey(parsed.due, systemZone, zoneOfTzid)
            parsed.duration != null -> {
                val derived = editor.deriveTiming(master, parsed, systemZone, zoneOfTzid)
                if (derived.errorReason != null) return false
                val t = derived.timing ?: return false
                when {
                    t.dueIsAllDay && t.dueDate != null -> "DATE:${IcsFormat.date(t.dueDate)}"
                    t.effectiveDueInstant != null -> "UTC:${IcsFormat.utc(t.effectiveDueInstant)}"
                    else -> return false
                }
            }
            else -> return false
        }
        return canonicalExpectedDue(expectedNextDue, systemZone) == remoteDueKey
    }

    // ---------------------------------------------------------------- 内部：日期推进与格式化

    private val SUPPORTED_FREQS = setOf(RruleFreq.DAILY, RruleFreq.WEEKLY, RruleFreq.MONTHLY, RruleFreq.YEARLY)

    private fun computeNextDateTime(anchor: IcsDateTime, rule: Rrule, zone: ZoneId): IcsDateTime {
        val nextDate = computeNextDate(anchor.localDate, rule)
        return when {
            anchor.isDateOnly -> IcsDateTime.ofDate(nextDate)
            anchor.isUtc -> {
                val ldt = nextDate.atTime(anchor.localDateTime.toLocalTime())
                IcsDateTime.ofInstantUtc(ldt.toInstant(ZoneOffset.UTC))
            }
            anchor.tzid != null -> {
                // 在目标时区按本地墙上时间推进（自动处理 DST 缺口/回拨）
                val ldt = nextDate.atTime(anchor.localDateTime.toLocalTime())
                val zdt = ldt.atZone(zone)
                IcsDateTime.ofZoned(zdt, anchor.tzid)
            }
            else -> IcsDateTime.ofFloating(nextDate.atTime(anchor.localDateTime.toLocalTime()))
        }
    }

    private fun computeNextDate(current: LocalDate, rule: Rrule): LocalDate {
        val interval = rule.interval.toLong()
        return when (rule.freq) {
            RruleFreq.DAILY -> current.plusDays(interval)
            RruleFreq.WEEKLY -> nextWeeklyDate(current, rule, interval)
            RruleFreq.MONTHLY -> nextMonthlyDate(current, rule, interval)
            RruleFreq.YEARLY -> current.plusYears(interval)
            else -> throw IllegalArgumentException("暂不支持的频率: ${rule.freq}")
        }
    }

    private fun nextWeeklyDate(current: LocalDate, rule: Rrule, interval: Long): LocalDate {
        if (rule.byDay.isEmpty()) return current.plusWeeks(interval)
        val allowedDays = rule.byDay.map { it.day }.toSet()
        val weekStart = startOfWeek(current, rule.wkst)
        // 先在本周内严格晚于 current 的日子里找
        for (offset in 1L..6L) {
            val candidate = current.plusDays(offset)
            if (startOfWeek(candidate, rule.wkst) != weekStart) break
            if (candidate.dayOfWeek in allowedDays) return candidate
        }
        // 本周已无匹配日：跳到 interval 周后该周最早匹配日
        val nextWeekStart = weekStart.plusWeeks(interval)
        for (offset in 0L..6L) {
            val candidate = nextWeekStart.plusDays(offset)
            if (candidate.dayOfWeek in allowedDays) return candidate
        }
        return current.plusWeeks(interval)
    }

    private fun nextMonthlyDate(current: LocalDate, rule: Rrule, interval: Long): LocalDate {
        if (rule.byMonthDay.isEmpty()) {
            // java.time.LocalDate.plusMonths 天然将 1 月 31 日夹逼到 2 月 28/29 日
            return current.plusMonths(interval)
        }
        var monthStart = current.withDayOfMonth(1)
        // 先检查本月是否有严格晚于 current 的有效日
        val inCurrent = resolveMonthDays(monthStart, rule.byMonthDay).firstOrNull { it.isAfter(current) }
        if (inCurrent != null) return inCurrent
        monthStart = monthStart.plusMonths(interval)
        return resolveMonthDays(monthStart, rule.byMonthDay).firstOrNull()
            ?: current.plusMonths(interval)
    }

    private fun resolveMonthDays(monthStart: LocalDate, byMonthDay: List<Int>): List<LocalDate> {
        val lastDay = monthStart.lengthOfMonth()
        return byMonthDay.map { rawDay ->
            val clamped = when {
                rawDay > 0 -> rawDay.coerceAtMost(lastDay)
                rawDay < 0 -> (lastDay + 1 + rawDay).coerceIn(1, lastDay)
                else -> 1
            }
            monthStart.withDayOfMonth(clamped)
        }.distinct().sorted()
    }

    private fun startOfWeek(date: LocalDate, wkst: DayOfWeek): LocalDate {
        val diff = (date.dayOfWeek.value - wkst.value + 7) % 7
        return date.minusDays(diff.toLong())
    }

    private fun shiftDueWithAnchor(
        oldStart: IcsDateTime,
        oldDue: IcsDateTime,
        newStart: IcsDateTime,
        systemZone: ZoneId,
        zoneOfTzid: (String) -> ZoneId,
    ): IcsDateTime {
        if (oldStart.isDateOnly && oldDue.isDateOnly) {
            val daySpan = ChronoUnit.DAYS.between(oldStart.localDate, oldDue.localDate)
            return IcsDateTime.ofDate(newStart.localDate.plusDays(daySpan))
        }
        val oldStartZone = zoneOfDateTime(oldStart, systemZone, zoneOfTzid)
        val oldDueZone = zoneOfDateTime(oldDue, systemZone, zoneOfTzid)
        val oldStartInstant = toInstant(oldStart, oldStartZone)
        val oldDueInstant = toInstant(oldDue, oldDueZone)
        val exactSpan = Duration.between(oldStartInstant, oldDueInstant)
        val newStartZone = zoneOfDateTime(newStart, systemZone, zoneOfTzid)
        val newDueInstant = toInstant(newStart, newStartZone).plus(exactSpan)
        return when {
            oldDue.isDateOnly -> IcsDateTime.ofDate(newDueInstant.atZone(systemZone).toLocalDate())
            oldDue.isUtc -> IcsDateTime.ofInstantUtc(newDueInstant)
            oldDue.tzid != null -> IcsDateTime.ofZoned(newDueInstant.atZone(oldDueZone), oldDue.tzid)
            else -> IcsDateTime.ofFloating(newDueInstant.atZone(systemZone).toLocalDateTime())
        }
    }

    private fun exceedsUntil(nextAnchor: IcsDateTime, until: RruleUntil, anchorZone: ZoneId): Boolean = when (until) {
        is RruleUntil.OnDate -> nextAnchor.localDate.isAfter(until.date)
        is RruleUntil.AtTime -> {
            val candidateInstant = toInstant(nextAnchor, anchorZone)
            val untilInstant = until.toInstant(anchorZone)
            candidateInstant.isAfter(untilInstant)
        }
    }

    private fun buildArchiveIcs(
        doc: IcsDocument,
        master: IcsNode,
        archiveUid: String,
        completedAt: Instant,
    ): String {
        val body = master.bodyLines.toMutableList()
        val bodyEditor = TodoComponentEditor(body)
        val uidLine = bodyEditor.prop("UID")
        if (uidLine != null) {
            bodyEditor.replace(uidLine, uidLine.withValue(IcsText.escape(archiveUid)))
        } else {
            bodyEditor.insert(IcsContentLine.of("UID", IcsText.escape(archiveUid)), emptyList())
        }
        bodyEditor.removeProp("RRULE")
        markCompleted(bodyEditor, completedAt)
        val stamp = IcsFormat.utc(completedAt)
        bodyEditor.setProp("DTSTAMP", IcsContentLine.of("DTSTAMP", stamp), STAMP_ANCHORS)
        bodyEditor.setProp("CREATED", IcsContentLine.of("CREATED", stamp), STAMP_ANCHORS)
        bodyEditor.setProp("LAST-MODIFIED", IcsContentLine.of("LAST-MODIFIED", stamp), STAMP_ANCHORS)
        bodyEditor.setProp("SEQUENCE", IcsContentLine.of("SEQUENCE", "0"), STAMP_ANCHORS)
        return rebuild(doc, master, bodyEditor.body).serialize(preserveFolding = true)
    }

    private fun replaceDateTimeValue(editor: TodoComponentEditor, propName: String, dt: IcsDateTime) {
        val formatted = when {
            dt.isDateOnly -> IcsFormat.date(dt.localDate)
            dt.isUtc -> IcsFormat.utc(dt.localDateTime.toInstant(ZoneOffset.UTC))
            else -> IcsFormat.local(dt.localDateTime)
        }
        val existing = editor.prop(propName)
        if (existing != null) {
            editor.replace(existing, existing.withValue(formatted))
        } else {
            editor.insert(IcsContentLine.of(propName, formatted, dt.paramSuffix), TIME_ANCHORS)
        }
    }

    private fun zoneOfDateTime(dt: IcsDateTime, systemZone: ZoneId, zoneOfTzid: (String) -> ZoneId): ZoneId = when {
        dt.isUtc -> DefaultTimezoneResolver.utc
        dt.tzid != null -> zoneOfTzid(dt.tzid)
        else -> systemZone
    }

    private fun toInstant(dt: IcsDateTime, zone: ZoneId): Instant = when {
        dt.isDateOnly -> dt.localDate.atStartOfDay(zone).toInstant()
        dt.isUtc -> dt.localDateTime.toInstant(ZoneOffset.UTC)
        else -> dt.localDateTime.atZone(zone).toInstant()
    }

    private fun canonicalSlotKey(dt: IcsDateTime, systemZone: ZoneId, zoneOfTzid: (String) -> ZoneId): String = when {
        dt.isDateOnly -> "DATE:${IcsFormat.date(dt.localDate)}"
        dt.isUtc -> "UTC:${IcsFormat.utc(dt.localDateTime.toInstant(ZoneOffset.UTC))}"
        dt.tzid != null -> {
            val z = zoneOfTzid(dt.tzid)
            "UTC:${IcsFormat.utc(dt.localDateTime.atZone(z).toInstant())}"
        }
        else -> "FLOAT:${IcsFormat.local(dt.localDateTime)}"
    }

    private fun canonicalExpectedDue(expected: String, systemZone: ZoneId): String {
        val trimmed = expected.trim()
        if (trimmed.startsWith("DATE:") || trimmed.startsWith("UTC:") || trimmed.startsWith("FLOAT:")) {
            return trimmed
        }
        val parsed = DefaultIcsEditor.parseDateTime(IcsContentLine.of("DUE", trimmed)) ?: return trimmed
        return canonicalSlotKey(parsed, systemZone) { DefaultTimezoneResolver.builtin.resolve(it, null, DefaultTimezoneResolver.utc) }
    }

    private fun replaceRruleCount(rrule: String, newCount: Int): String {
        var replaced = false
        val parts = ArrayList<String>()
        for (part in rrule.split(';')) {
            val eq = part.indexOf('=')
            if (eq > 0 && part.substring(0, eq).trim().equals("COUNT", ignoreCase = true)) {
                if (!replaced) {
                    parts += "${part.substring(0, eq).trim()}=$newCount"
                    replaced = true
                }
            } else if (part.isNotBlank()) {
                parts += part
            }
        }
        if (!replaced) parts += "COUNT=$newCount"
        return parts.joinToString(";")
    }
}

// ---------------------------------------------------------------- 文件内共享辅助

private const val STATUS_NEEDS_ACTION = "NEEDS-ACTION"
private const val STATUS_COMPLETED = "COMPLETED"

private val TIME_ANCHORS = listOf("DTSTART", "DUE", "DURATION", "UID", "DTSTAMP", "CREATED", "LAST-MODIFIED", "SEQUENCE")
private val META_ANCHORS = listOf("SUMMARY", "DESCRIPTION", "STATUS", "PERCENT-COMPLETE", "PRIORITY", "COMPLETED", "RELATED-TO", "DUE", "DTSTART")
private val RRULE_ANCHORS = listOf("DUE", "DURATION", "DTSTART", "RDATE", "EXDATE")
private val STAMP_ANCHORS = listOf("DTSTAMP", "LAST-MODIFIED", "SEQUENCE", "CREATED", "UID", "DTSTART", "DUE")

private fun isWellFormedCalendar(document: IcsDocument): Boolean {
    val root = document.root
    if (root.props.isNotEmpty() || root.children.size != 1) return false
    val calendar = root.children.single()
    if (!IcsText.nameEquals(calendar.name, "VCALENDAR") || !calendar.hasEnd) return false
    fun allClosed(node: IcsNode): Boolean = node.hasEnd && node.children.all(::allClosed)
    return calendar.children.all(::allClosed)
}

internal fun inspectRruleCountIssue(rruleText: String): Boolean {
    for (part in rruleText.split(';')) {
        val eq = part.indexOf('=')
        if (eq <= 0) continue
        val key = part.substring(0, eq).trim().uppercase()
        if (key == "COUNT") {
            val n = part.substring(eq + 1).trim().toIntOrNull()
            if (n == null || n <= 0) return true
        }
    }
    return false
}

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

private fun canonicalRrule(text: String): String =
    parseRruleParts(text).entries.sortedBy { it.key }.joinToString(";") { (k, vs) ->
        "$k=${vs.sorted().joinToString(",")}"
    }

private fun findParentRelation(container: IcsContainer): IcsContentLine? =
    container.props("RELATED-TO").firstOrNull { line ->
        val relType = line.paramValue("RELTYPE")
        relType == null || relType.equals("PARENT", ignoreCase = true)
    }

private fun markCompleted(editor: TodoComponentEditor, completedAt: Instant) {
    editor.setProp("STATUS", IcsContentLine.of("STATUS", STATUS_COMPLETED), META_ANCHORS)
    editor.setProp("PERCENT-COMPLETE", IcsContentLine.of("PERCENT-COMPLETE", "100"), META_ANCHORS)
    editor.setProp("COMPLETED", IcsContentLine.of("COMPLETED", IcsFormat.utc(completedAt)), META_ANCHORS)
}

private fun markActive(editor: TodoComponentEditor) {
    editor.setProp("STATUS", IcsContentLine.of("STATUS", STATUS_NEEDS_ACTION), META_ANCHORS)
    editor.removeProp("COMPLETED")
    editor.removeProp("PERCENT-COMPLETE")
}

private fun bumpRevision(editor: TodoComponentEditor, now: Instant) {
    val stamp = IcsFormat.utc(now)
    val seq = editor.prop("SEQUENCE")?.value?.trim()?.toIntOrNull()?.coerceAtLeast(0) ?: 0
    editor.setProp("DTSTAMP", IcsContentLine.of("DTSTAMP", stamp), STAMP_ANCHORS)
    editor.setProp("LAST-MODIFIED", IcsContentLine.of("LAST-MODIFIED", stamp), STAMP_ANCHORS)
    editor.setProp("SEQUENCE", IcsContentLine.of("SEQUENCE", (seq + 1).toString()), STAMP_ANCHORS)
}

private fun resolveOrNull(dt: IcsDateTime, systemZone: ZoneId, zoneOfTzid: (String) -> ZoneId): ResolvedDateTime? = try {
    dt.resolve(systemZone, systemZone, zoneOfTzid)
} catch (_: DateTimeException) {
    null
} catch (_: IllegalArgumentException) {
    null
}

private fun rebuild(doc: IcsDocument, node: IcsNode, body: List<IcsContentLine>): IcsDocument {
    val out = ArrayList<IcsContentLine>(doc.lines.size + 16)
    out += doc.lines.subList(0, node.begin + 1)
    out += body
    out += if (node.hasEnd) doc.lines[node.end] else IcsContentLine.end(node.name)
    out += doc.lines.subList(if (node.hasEnd) node.end + 1 else node.end, doc.lines.size)
    return IcsDocument(out)
}

private fun sha256Hex(text: String): String {
    val digest = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
    val hex = "0123456789abcdef"
    val out = StringBuilder(digest.size * 2)
    for (b in digest) {
        val v = b.toInt() and 0xff
        out.append(hex[v ushr 4]).append(hex[v and 0x0f])
    }
    return out.toString()
}

private class TodoComponentEditor(val body: MutableList<IcsContentLine>) {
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

    fun setProp(name: String, line: IcsContentLine, anchors: List<String>) {
        val existing = prop(name)
        if (existing == null) insert(line, anchors) else if (existing.raw != line.raw) replace(existing, line)
    }

    fun insert(line: IcsContentLine, anchors: List<String>) {
        val s = structure()
        val anchorIndex = s.props.filter { idx -> anchors.any { IcsText.nameEquals(body[idx].name, it) } }.maxOrNull()
        val at = anchorIndex?.plus(1) ?: s.children.firstOrNull()?.begin ?: body.size
        body.add(at, line)
    }

    fun setOptionalText(name: String, value: String?) {
        if (value.isNullOrEmpty()) {
            prop(name)?.let { remove(it) }
            return
        }
        setTextProp(name, value)
    }

    fun setTextProp(name: String, value: String) {
        val existing = prop(name)
        if (existing != null && IcsText.unescape(existing.value) == value) return
        val escaped = IcsText.escape(value)
        if (existing == null) insert(IcsContentLine.of(name, escaped), META_ANCHORS) else replace(existing, existing.withValue(escaped))
    }
}
