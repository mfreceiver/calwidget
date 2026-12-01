package cn.vectory.calwidget.core.ical

import cn.vectory.calwidget.core.series.DateRange
import cn.vectory.calwidget.core.series.InstantRange
import cn.vectory.calwidget.core.series.ResourceZoneResolver
import cn.vectory.calwidget.core.series.componentSpan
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

    private val editor = DefaultIcsEditor()

    /** 两段 ICS 中 [uid] 的主 VEVENT（及其例外实例）是否语义相同。 */
    fun equal(icsA: String, icsB: String, uid: String): Boolean =
        equal(icsA, icsB, uid, ZoneId.systemDefault())

    fun equal(icsA: String, icsB: String, uid: String, systemZone: ZoneId): Boolean {
        val a = runCatching { fingerprints(icsA, uid, systemZone) }.getOrNull() ?: return false
        val b = runCatching { fingerprints(icsB, uid, systemZone) }.getOrNull() ?: return false
        return a == b
    }

    /** 该 UID 下全部 VEVENT 的比较键（排序后）；找不到主 VEVENT 返回 null。 */
    private fun fingerprints(ics: String, uid: String, systemZone: ZoneId): List<String>? {
        val doc = IcsDocument.parse(ics)
        val calendars = doc.findComponents("VCALENDAR")
        if (calendars.size > 1) return null
        val calendar = calendars.singleOrNull() ?: doc.root
        val nodes = calendar.children.filter { IcsText.nameEquals(it.name, "VEVENT") && editor.uidOf(it) == uid }
        if (nodes.none { it.prop("RECURRENCE-ID") == null }) return null
        val zones = ResourceZoneResolver(editor.collectVtimezones(calendar))
        return nodes.map { componentKey(it, zones, systemZone) ?: return null }.sorted()
    }

    /** 按源节点独立解析，避免用相同 UID/RID 的第一条排期替代其它版本。 */
    private fun componentKey(node: IcsNode, zones: ResourceZoneResolver, systemZone: ZoneId): String? {
        val event = editor.parseEvent(node, systemZone, zones::resolve)
        if (event == null && node.prop("STATUS")?.value?.trim()?.equals("CANCELLED", ignoreCase = true) != true) return null
        val properties = node.props.map { node.lines[it] }.mapNotNull(::propertyKey).sorted()
        val children = node.children
            .map { child -> child.props.map { child.lines[it] }.mapNotNull(::propertyKey).sorted().joinToString("\n") }
            .sorted()
        val bindings = node.bodyLines.filterNot { IcsText.nameEquals(it.name, "DTEND") }
            .mapNotNull { it.paramValue("TZID") }.distinct().sorted().map {
            "ZONE:$it:${zones.resolve(it).id}"
        }
        val end = when (val span = event?.componentSpan(systemZone, zones::resolve)) {
            is DateRange -> "END:D${span.endExcl}"
            is InstantRange -> "END:T${span.endExcl}"
            null -> "END:none"
        }
        return (properties + end + children + bindings).joinToString("\u0001")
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
        val tz = dt.tzid ?: if (dt.isUtc) "UTC" else ""
        val normalized = when {
            dt.isDateOnly -> IcsDateTime.ofDate(dt.localDate)
            else -> IcsDateTime.ofFloating(dt.localDateTime)
        }
        return "DTSTART;$tz;${normalized.raw}${if (dt.isUtc) "Z" else ""}"
    }
}
