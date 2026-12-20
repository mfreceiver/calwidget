package cn.vectory.calwidget.core.ical

import cn.vectory.calwidget.core.series.ResourceZoneResolver
import cn.vectory.calwidget.core.series.endComparisonKey
import java.time.ZoneId

/**
 * iCalendar 语义相等：判断两段 ICS 文本中指定 UID 的 VEVENT（主事件 + 其 RECURRENCE-ID 例外实例）是否表达同一内容。
 *
 * 用途（DESIGN §1 规则 3）：PUT / DELETE 收到 412 后回查远端，若远端与本地「语义相同」则直接采纳远端
 * ETag 自愈为 CLEAN，而不是误报冲突。比较口径（只有 RFC 明确规定等价的形式才归一化，其余差异一律视为不同正文——
 * 把不同正文判成相同会让删除授权 / If-Match 覆盖掉他端的改动）：
 * - 每个 VEVENT 的属性按「属性名 + 参数（顺序无关、值去引号但保留引号内空白与多值顺序）+ 原值」比较，属性顺序无关（多重集）；
 * - 忽略 `DTSTAMP` / `CREATED` / `LAST-MODIFIED` / `SEQUENCE` / `X-MOZ-GENERATION`（`PRODID` 属于 VCALENDAR，天然不参与）；
 * - 嵌套组件（`VALARM` 等）以组件名 + 同样的属性多重集 + 更深层子组件递归比较，个数与内容都须一致；子组件内的属性（含 `DURATION`）一律按原行比较；
 * - 折行、CRLF/LF、首尾空白差异由 [IcsDocument] 解析吸收；
 * - `DURATION` 与 `DTEND` 表达同一结束时刻时视为等价（判定见 [endComparisonKey]，按 RFC 5545 §3.8.5.3：重复事件的 `DTEND` 是所有
 *   实例共用的精确时长，`DURATION` 是逐实例重新施加的名义时长；证明不了时按原行比较）；`DTSTART;VALUE=DATE` 与同日期的 `DTSTART` 视为等价；
 * - 任一输入无法解析、或找不到该 UID 的主 VEVENT ⇒ `false`。
 */
internal fun resolveIcsZone(vtimezones: Map<String, String>, tzid: String): ZoneId =
    ResourceZoneResolver(vtimezones).resolve(tzid)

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
        // 不带结束属性的例外继承主组件的时长：主组件改写结束属性时它的结束时刻也随之改变，无法证明两份写法等价
        val exceptionInheritsEnd = nodes.any { node ->
            node.prop("RECURRENCE-ID") != null && node.prop("DTEND") == null && node.prop("DURATION") == null
        }
        return nodes.map { componentKey(it, zones, systemZone, exceptionInheritsEnd) ?: return null }.sorted()
    }

    /** 按源节点独立解析，避免用相同 UID/RID 的第一条排期替代其它版本。 */
    private fun componentKey(node: IcsNode, zones: ResourceZoneResolver, systemZone: ZoneId, exceptionInheritsEnd: Boolean): String? {
        val event = editor.parseEvent(node, systemZone, zones::resolve)
        if (event == null && node.prop("STATUS")?.value?.trim()?.equals("CANCELLED", ignoreCase = true) != true) return null
        // 结束属性的归一化只在 DTEND 与 DURATION 对本事件的每个实例都表达同一结束时刻时才做（[endComparisonKey]）；
        // 否则 DTEND / DURATION 按原行比较，不再另算结束时刻键
        val end = event?.let {
            endComparisonKey(
                parsed = it,
                zones = zones,
                systemZone = systemZone,
                rdatePeriod = node.props("RDATE").any { line -> line.paramValue("VALUE")?.equals("PERIOD", ignoreCase = true) == true },
                exceptionInheritsEnd = exceptionInheritsEnd,
            )
        }
        val normalizeEnd = end != null
        val properties = node.props.map { node.lines[it] }.mapNotNull { propertyKey(it, normalizeEnd) }.sorted()
        // 子组件：组件名参与比较（VALARM 改名成别的组件不是同一份正文），属性与更深层子组件按同一规则递归
        val children = node.children.map { childKey(it) }.sorted()
        val bindings = node.bodyLines.mapNotNull { it.paramValue("TZID") }.distinct().sorted().map { "ZONE:$it:${zones.resolve(it).id}" }
        return (properties + listOfNotNull(end?.let { "END:$it" }) + children + bindings).joinToString("\u0001")
    }

    /**
     * 嵌套组件（VALARM / VTIMEZONE 等）的比较键：`BEGIN:<组件名>` + 属性多重集 + 子组件；不解析排期，
     * `DTEND` / `DURATION` 等属性一律按原行比较（子组件里的 `DURATION` 是它自己的属性，不是事件结束时刻的表达）。
     */
    private fun childKey(node: IcsNode): String {
        val properties = node.props.map { node.lines[it] }.mapNotNull { propertyKey(it, normalizeEnd = false) }.sorted()
        return (listOf("BEGIN:${node.name.trim().uppercase()}") + properties + node.children.map(::childKey).sorted()).joinToString("\u0001")
    }

    /**
     * 单个属性行的比较键；返回 null 表示该行不参与比较。
     * 值不 trim：文本属性的尾随空格、制表符都是内容的一部分，忽略它们会让删除授权把他端的正文改动判成「未变」。
     * [normalizeEnd] 为 false（子组件、周期事件）时 `DTEND` / `DURATION` 与其它属性一样按原行比较。
     */
    private fun propertyKey(line: IcsContentLine, normalizeEnd: Boolean): String? {
        val name = line.name.trim().uppercase()
        if (name in IGNORED_PROPERTIES || name == "BEGIN" || name == "END") return null
        // 结束时刻由 endKey 统一换算（DTEND 与 DURATION 表达同一时刻即等价，缺省一天的全程事件亦然）：行本身不产生键，
        // 但 TZID / VALUE 之外的参数（含扩展参数）照常比较，且键带上属性名——`DTEND;X-…` 与 `DURATION;X-…` 不是同一份正文
        if (normalizeEnd && (name == "DTEND" || name == "DURATION")) {
            val params = paramsKey(line, *CONSUMED_END_PARAMS)
            return if (params.isEmpty()) null else "END;$name;$params"
        }
        if (name == "DTSTART") return dtStartKey(line)
        return "$name;${paramsKey(line)}:${line.value}"
    }

    /**
     * 参数比较键：参数名大小写不敏感；参数值只有 RFC 5545 / RFC 6638 / RFC 2045 / RFC 5646 定义为大小写不敏感的（[CASE_INSENSITIVE_PARAM_VALUES]）才归一化，
     * 其余（`CN`、`DIR`、`TZID`、`DELEGATED-FROM/TO`、`MEMBER`、`SENT-BY`、`X-*` 等）保留大小写——
     * URI 路径、区名与显示名都区分大小写，把 `/People/Alice` 与 `/People/alice` 判成同一正文会让删除授权误删他端改动。
     * 参数值保留引号内的空白与原顺序（`X-NOTE="Alpha "` 与 `X-NOTE="Alpha"` 不同；RFC 定义为集合的 [SET_VALUED_PARAMS] 例外，与顺序无关）。
     * 每个参数值带长度前缀、以 U+0002 分隔，值内的 U+0001–U+0003 先转义：带逗号的单个引号参数值 `"a,b"` 与两个参数值 `a`,`b` 必须得到不同的键。
     * [skip] 为已由其它语义键吸收、不在此重复比较的参数名（如 DTSTART 的 `VALUE`）。
     */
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
                if (c in '\u0001'..'\u0003') append("\u0001").append("%04X".format(c.code)) else append(c)
            }
        }

    /** RFC 定义取值为集合、顺序无关的参数（RFC 5541 `MEMBER`、RFC 5546 `DELEGATED-FROM` / `DELEGATED-TO`）；其余多值参数保留原顺序。 */
    private val SET_VALUED_PARAMS = setOf("MEMBER", "DELEGATED-FROM", "DELEGATED-TO")

    /** 已由 DTSTART / DTEND 的时刻键吸收、不再单独比较的参数。 */
    private val CONSUMED_END_PARAMS = arrayOf("TZID", "VALUE")

    /**
     * 取值为枚举或大小写不敏感记号、按 RFC 应忽略大小写的参数名：
     * `VALUE`、`RELTYPE`、`RELATED`、`ENCODING`、`ROLE`、`CUTYPE`、`PARTSTAT`、`RSVP`、`RANGE`、`FBTYPE`（RFC 5545），
     * `FMTTYPE`（RFC 2045 媒体类型 / 子类型）、`LANGUAGE`（RFC 5646 语言标签），以及 RFC 6638 的 `SCHEDULE-AGENT`、`SCHEDULE-FORCE-SEND`。
     * `SCHEDULE-STATUS` 是数字状态码，无需归一化。
     */
    private val CASE_INSENSITIVE_PARAM_VALUES = setOf(
        "VALUE", "RELTYPE", "RELATED", "ENCODING", "ROLE", "CUTYPE", "PARTSTAT", "RSVP", "RANGE", "FBTYPE", "FMTTYPE", "LANGUAGE",
        "SCHEDULE-AGENT", "SCHEDULE-FORCE-SEND",
    )

    /** DTSTART 键：`VALUE=DATE` 与无参数的纯日期值等价（`VALUE` 已由值的形态表达，不再比较）；TZID / UTC / 浮动语义与其余参数保留在键里。 */
    private fun dtStartKey(line: IcsContentLine): String {
        val value = line.value
        val params = paramsKey(line, "VALUE", "TZID")
        val dt = DefaultIcsEditor.parseDateTime(line) ?: return "DTSTART;?;$params;$value"
        val tz = dt.tzid ?: if (dt.isUtc) "UTC" else ""
        val normalized = when {
            dt.isDateOnly -> IcsDateTime.ofDate(dt.localDate)
            else -> IcsDateTime.ofFloating(dt.localDateTime)
        }
        return "DTSTART;$tz;$params;${normalized.raw}${if (dt.isUtc) "Z" else ""}"
    }
}
