package cn.vectory.calwidget.core.ical

import java.time.Duration
import java.time.ZoneId

/**
 * iCalendar 语义相等：判断两段 ICS 文本中指定 UID 的 VEVENT（主事件 + 其 RECURRENCE-ID 例外实例）是否表达同一内容。
 *
 * 用途（DESIGN §1 规则 3）：PUT / DELETE 收到 412 后回查远端，若远端与本地「语义相同」则直接采纳远端
 * ETag 自愈为 CLEAN，而不是误报冲突。比较口径：
 * - 每个 VEVENT 的属性按「属性名 + 参数（顺序无关、值去引号）+ 值」比较，属性顺序无关（多重集）；
 * - 忽略 `DTSTAMP` / `CREATED` / `LAST-MODIFIED` / `SEQUENCE` / `X-MOZ-GENERATION`（`PRODID` 属于 VCALENDAR，天然不参与）；
 * - 嵌套组件（`VALARM` 等）逐个按同样的属性多重集比较，个数与内容都须一致；
 * - 折行、CRLF/LF、首尾空白差异由 [IcsDocument] 解析吸收；
 * - `DURATION` 与 `DTEND` 表达同一结束时刻时视为等价；`DTSTART;VALUE=DATE` 与同日期的 `DTSTART` 视为等价；
 * - 任一输入无法解析、或找不到该 UID 的主 VEVENT ⇒ `false`。
 */
object IcsSemantic {

    /** 比较时忽略的属性名（大小写不敏感）。 */
    private val IGNORED_PROPERTIES = setOf("DTSTAMP", "CREATED", "LAST-MODIFIED", "SEQUENCE", "X-MOZ-GENERATION")

    private val editor: IcsEditor = DefaultIcsEditor()
    private val zone: ZoneId = ZoneId.systemDefault()
    private val zoneResolver: TimezoneResolver = DefaultTimezoneResolver()

    /** 两段 ICS 中 [uid] 的主 VEVENT（及其例外实例）是否语义相同。 */
    fun equal(icsA: String, icsB: String, uid: String): Boolean {
        val a = runCatching { fingerprints(icsA, uid) }.getOrNull() ?: return false
        val b = runCatching { fingerprints(icsB, uid) }.getOrNull() ?: return false
        return a == b
    }

    /** 该 UID 下全部 VEVENT 的比较键（排序后）；找不到主 VEVENT 返回 null。 */
    private fun fingerprints(ics: String, uid: String): List<String>? {
        val nodes = IcsDocument.parse(ics).findComponents("VEVENT").filter { it.prop("UID")?.value?.trim() == uid }
        if (nodes.none { it.prop("RECURRENCE-ID") == null }) return null
        val parsed = editor.parse(ics)
        return nodes.map { componentKey(it, parsed, uid) }.sorted()
    }

    /** 单个 VEVENT 的比较键：自身属性多重集 + 结束时刻 + 嵌套组件多重集。 */
    private fun componentKey(node: IcsNode, parsed: ParsedCalendar, uid: String): String {
        val recurrenceId = node.prop("RECURRENCE-ID")?.let(DefaultIcsEditor::parseDateTime)?.raw
        val event = parsed.events.firstOrNull { it.uid == uid && it.recurrenceId?.raw == recurrenceId }
        val properties = node.props.map { node.lines[it] }.mapNotNull(::propertyKey).sorted()
        val children = node.children
            .map { child -> child.props.map { child.lines[it] }.mapNotNull(::propertyKey).sorted().joinToString("\n") }
            .sorted()
        return (properties + endKey(event, parsed.vtimezones) + children).joinToString("\u0001")
    }

    /** 单个属性行的比较键；返回 null 表示该行不参与比较。 */
    private fun propertyKey(line: IcsContentLine): String? {
        val name = line.name.trim().uppercase()
        if (name in IGNORED_PROPERTIES || name == "BEGIN" || name == "END") return null
        if (name == "DTEND" || name == "DURATION") return null // 由 endKey 统一换算为结束时刻
        if (name == "DTSTART") return dtStartKey(line)
        return "$name;${paramsKey(line)}:${line.value.trim()}"
    }

    private fun paramsKey(line: IcsContentLine): String =
        line.params
            .map { p -> p.name.trim().uppercase() + "=" + p.values.map { it.trim().uppercase() }.sorted().joinToString(",") }
            .sorted()
            .joinToString(";")

    /** DTSTART 键：`VALUE=DATE` 与无参数的纯日期值等价；TZID / UTC / 浮动语义保留在键里。 */
    private fun dtStartKey(line: IcsContentLine): String {
        val value = line.value.trim()
        val dt = DefaultIcsEditor.parseDateTime(line) ?: return "DTSTART;?;$value"
        val tz = line.paramValue("TZID")?.trim()?.uppercase() ?: if (dt.isUtc) "UTC" else ""
        return "DTSTART;$tz;${dt.raw.trim().uppercase()}"
    }

    /** 结束时刻键：DTEND / DURATION（相对 DTSTART）/ 缺省（仅由 DTSTART 的值类型决定）。 */
    private fun endKey(event: ParsedVEvent?, vtimezones: Map<String, String>): String {
        if (event == null) return "END:none"
        val zoneOfTzid: (String) -> ZoneId? = { tzid ->
            runCatching { zoneResolver.resolve(tzid, vtimezones[tzid], zone) }.getOrNull()
        }
        val start = runCatching { event.dtStart.resolve(zone, zone, zoneOfTzid) }.getOrNull() ?: return "END:bad"
        return when {
            event.dtEnd != null -> "END:at:" + instantKey(runCatching { event.dtEnd.resolve(zone, zone, zoneOfTzid) }.getOrNull())
            event.duration != null -> {
                val duration = runCatching { IcsDuration.parse(event.duration) }.getOrNull() ?: return "END:bad"
                "END:at:" + instantKey(plusDuration(start, duration))
            }
            // RFC 5545 §3.6.1：无 DTEND/DURATION 时，DATE 值类型的结束日期为开始日期的下一天，DATE-TIME 则在同一时刻结束
            else -> "END:at:" + instantKey(plusDuration(start, if (start is ResolvedDateTime.DateOnly) Duration.ofDays(1) else Duration.ZERO))
        }
    }

    private fun instantKey(resolved: ResolvedDateTime?): String = when (resolved) {
        null -> "?"
        is ResolvedDateTime.DateOnly -> "D" + resolved.date
        is ResolvedDateTime.AtInstant -> "T" + resolved.instant.toEpochMilli()
    }

    private fun plusDuration(start: ResolvedDateTime, duration: Duration): ResolvedDateTime = when (start) {
        is ResolvedDateTime.DateOnly -> ResolvedDateTime.DateOnly(start.date.plusDays(duration.toDays()), start.dayZone)
        is ResolvedDateTime.AtInstant -> ResolvedDateTime.AtInstant(start.instant.plus(duration), start.zone)
    }
}
