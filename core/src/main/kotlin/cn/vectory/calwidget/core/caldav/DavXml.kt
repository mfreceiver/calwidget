package cn.vectory.calwidget.core.caldav

import java.io.StringReader
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory
import org.w3c.dom.Element
import org.w3c.dom.Node
import org.xml.sax.InputSource

/**
 * WebDAV `DAV:multistatus` 的小型 DOM 解析器（`javax.xml.parsers`，纯 JVM / Android 均可用）。
 *
 * - 命名空间感知：`DAV:`、CalDAV、CalendarServer、Apple iCal 命名空间按 URI 匹配；
 *   未知命名空间（或未声明 xmlns 的前缀）退化为按 local name 匹配，大小写不敏感；
 * - 对畸形 XML 绝不抛异常：整体不可解析时返回空结果，可解析的 `response` 尽量保留；
 * - 所有文本均去除首尾空白；`href` 的 URL 解码由调用方交给 [HrefNormalizer] 处理。
 */
/**
 * 一个 `D:propstat`。
 * @property status `D:status` 的状态码；没有 status 元素时按 200（RFC 4918 要求必有，个别服务端省略，见 [statusDeclared]），有但无法识别的按 0（永不为 2xx）
 * @property statusDeclared 服务端是否写出了 `D:status` 行。省略时 [status] 仍按 200 参与 REPORT 的宽松读取，
 *   但严格配对（[DavResponseElement.strictPropText]）不采信：一条没有明示成功的 propstat 证明不了其中的属性就是服务器对这次请求给出的值
 * @property duplicated 同一个 prop 里出现多次的属性键（小写 local name，不分命名空间）：重复的属性无法确定哪一个有效，严格配对一律拒绝
 */
data class DavPropstat(
    val status: Int,
    val props: Map<String, DavProp>,
    val statusDeclared: Boolean = true,
    val duplicated: Set<String> = emptySet(),
)

/**
 * `D:multistatus` 中的一个 `D:response`。
 * [props] 只合并状态行为 2xx 的 [DavPropstat]；位于 404 等 propstat 中的占位属性视为缺失。
 */
data class DavResponseElement(
    val href: String,
    /** 资源整体状态码（`D:status`，如 sync-collection 中被删除条目的 404）；缺失时为 null。 */
    val status: Int?,
    val propstats: List<DavPropstat>,
    /**
     * 资源级 `D:status` 元素存在但无法解析（畸形状态行）：它既不是成功也不是失败，
     * 不得当作「没有资源级状态」放行——配对、存在性判断一律按无效响应处理。
     */
    val statusMalformed: Boolean = false,
) {
    /**
     * 资源整体未被报告为失败（没有资源级状态，或状态为 2xx），却没有任何成功的 propstat
     * （如只有占位 `getetag` 的 propstat 报 404）：既不证明成员存在，也不是成员级 404。
     */
    val propsFailed: Boolean
        get() = (status == null || status in 200..299) && propstats.none { it.status in 200..299 }

    /** 键为小写 local name；同名属性以首个非空者为准。 */
    val props: Map<String, DavProp> = mergeDavProps(propstats)

    fun prop(name: String): DavProp? = props[name.lowercase()]

    /**
     * 成功 propstat 中属性 [name] 的**唯一**非空文本：属性缺失，或多个成功 propstat 对同一属性给出不同文本（冲突）时为 null。
     * 标签 ↔ 正文的配对只接受这样的属性；[props] 的合并结果（首个非空者为准）会掩盖冲突，不能用于配对。
     */
    fun uniquePropText(name: String): String? =
        propstats.filter { it.status in 200..299 }.mapNotNull { it.props[name.lowercase()]?.text() }.distinct().singleOrNull()

    /**
     * 标签 ↔ 正文**严格**配对用的属性文本（`PROPFIND Depth 0` 取证，值将被用作条件写入的校验值或落到本行上）。
     * 与 [uniquePropText] 的区别在于每一处歧义都按「取不到」处理，而不是取一个看起来合理的值：
     * - 只认显式写出 `D:status` 且为 2xx 的 propstat（[DavPropstat.statusDeclared]）；
     * - 属性的命名空间必须恰为 [namespace]（`DAV:` 的 `getetag`、CalDAV 的 `calendar-data`）：别的命名空间里同 local name 的属性不是它，
     *   也不能当成「缺失」后被别的 propstat 里的同名属性补上；
     * - 同一 propstat 内重复出现的属性（[DavPropstat.duplicated]）无法确定哪一个有效；
     * - 多个成功 propstat 给出不同文本（冲突）时同样为 null。
     */
    fun strictPropText(namespace: String, name: String): String? {
        val key = name.lowercase()
        val texts = ArrayList<String>()
        for (propstat in propstats) {
            if (propstat.status !in 200..299) continue
            if (!propstat.statusDeclared || key in propstat.duplicated) return null
            val prop = propstat.props[key] ?: continue
            if (prop.namespace != namespace) return null
            prop.text()?.let(texts::add)
        }
        return texts.distinct().singleOrNull()
    }

    /**
     * 集合证据（清单管理的回读、发现链的日历列表）用的严格属性读取：只认**恰好出现一次**、命名空间恰为 [namespace]、
     * 且位于显式声明成功（[DavPropstat.statusDeclared] 且 2xx）的 propstat 中的属性；其余一律 null——
     * 属性缺失（404）与无法核实（没有明示状态、重复、200 与 403 各报一次的矛盾、只以外来命名空间出现、前缀未声明
     * 触发非命名空间回退解析）对调用方没有区别：都不得据此得出任何结论。
     * 不同属性分属多个成功 propstat 的合法场景不受影响（这里只看含该属性的 propstat）。
     */
    fun verifiedProp(namespace: String, name: String): DavProp? {
        val key = name.lowercase()
        val found = ArrayList<Pair<DavPropstat, DavProp>>(2)
        for (propstat in propstats) {
            if (key in propstat.duplicated) return null
            val prop = propstat.props[key] ?: continue
            if (!propstat.statusDeclared) return null
            if (prop.namespace == namespace) found += propstat to prop
        }
        val (propstat, prop) = found.singleOrNull() ?: return null
        return prop.takeIf { propstat.status in 200..299 }
    }
}

class DavMultistatus(
    val responses: List<DavResponseElement>,
    val valid: Boolean = true,
    val syncToken: String? = null,
) {
    /** 按 href 查找 response（先精确匹配，再忽略末尾 `/` 匹配）。 */
    fun first(href: String): DavResponseElement? =
        responses.firstOrNull { it.href == href }
            ?: responses.firstOrNull { it.href.trimEnd('/') == href.trimEnd('/') }

    fun prop(href: String, name: String): DavProp? = first(href)?.prop(name)
}

/**
 * `propstat/prop` 下的一个属性元素（保留 DOM 节点以便按需深入），例如 `displayname`、`resourcetype`、
 * `current-user-principal`（文本在子元素 `href` 中）。
 */
class DavProp(val element: Element) {
    /** 属性 local name（不含前缀）。 */
    val name: String get() = element.davLocalName()

    /** 属性命名空间 URI；未声明 xmlns 时为 null。 */
    val namespace: String? get() = element.namespaceURI

    /** 既无子元素也无文本（例如位于 404 propstat 中的占位属性）。 */
    val isEmpty: Boolean get() = !element.hasElementChildren() && davTextOf(element).isBlank()
}

/** 属性自身的文本内容（去首尾空白）；空白或缺失时为 null。 */
fun DavProp.text(): String? = davTextOf(element).trim().ifEmpty { null }

/** 第一个名为 [name] 的直接子元素的文本；不存在或为空时为 null。 */
fun DavProp.childText(name: String): String? = element.firstChild(null, name)?.let(::davTextOf)?.trim()?.ifEmpty { null }

/** 第一个命名空间匹配 [namespace]（null 表示任意）且名为 [name] 的直接子元素的文本。 */
fun DavProp.childText(namespace: String?, name: String): String? =
    element.firstChild(namespace, name)?.let(::davTextOf)?.trim()?.ifEmpty { null }

/** 所有名为 [name] 的直接子元素的文本（如 `calendar-home-set` 的多个 `href`），忽略空文本。 */
fun DavProp.childTexts(name: String): List<String> =
    element.children().filter { it.davMatches(null, name) }.map { davTextOf(it).trim() }.filter { it.isNotEmpty() }

/**
 * [childTexts] 的严格版：**保留首尾空白**，供调用方先对原始文本做预检（`HttpUrl` 会静默剔除首尾空白与控制符）再决定是否规范化。
 * 只过滤完全为空的文本。
 */
fun DavProp.childTextsRaw(name: String): List<String> =
    element.children().filter { it.davMatches(null, name) }.map(::davTextOf).filter { it.isNotEmpty() }

/** 是否存在名为 [name]（任意命名空间）的后代元素（不含自身）。 */
fun DavProp.hasDescendant(name: String): Boolean = hasDescendant(null, name)

/**
 * 是否存在命名空间匹配 [namespace] 且名为 [name] 的后代元素（不含自身）。
 * [namespace] 为 null 表示任意命名空间；否则要求命名空间相等或为未知命名空间。
 */
fun DavProp.hasDescendant(namespace: String?, name: String): Boolean =
    element.descendants().drop(1).any { it.davMatches(namespace, name) }

/**
 * 严格版：是否存在命名空间**恰为** [namespace]（不接受未声明前缀的空命名空间，也不接受外来命名空间）且名为 [name] 的后代元素。
 * 集合证据（`resourcetype` 的 `calendar`、`current-user-privilege-set` 的权限等）只用它。
 */
fun DavProp.hasStrictDescendant(namespace: String, name: String): Boolean =
    element.descendants().drop(1).any { it.davLocalName().equals(name, ignoreCase = true) && it.namespaceURI == namespace }

/**
 * 严格版的资源类型声明：是否存在命名空间**恰为** [namespace]、名为 [name] 的**直接**子元素，且该子元素自身没有子元素
 * （`resourcetype` 的子元素按 RFC 4918 都是空元素；嵌套在其他类型里的同名元素是伪嵌套，不算声明）。
 */
fun DavProp.hasDirectType(namespace: String, name: String): Boolean =
    element.children().any { it.davLocalName().equals(name, ignoreCase = true) && it.namespaceURI == namespace && !it.hasElementChildren() }

/** `resourcetype` 的直接子元素个数（全部命名空间）；供正向核实「恰只有一个类型声明」。 */
internal fun DavProp.directChildCount(): Int = element.children().size

object DavXml {
    /** WebDAV 核心命名空间（RFC 4918）。 */
    const val NS_DAV = "DAV:"

    /** CalDAV 命名空间（RFC 4791）。 */
    const val NS_CALDAV = "urn:ietf:params:xml:ns:caldav"

    /** CalendarServer 扩展命名空间（`getctag` 等）。 */
    const val NS_CALENDAR_SERVER = "http://calendarserver.org/ns/"

    /** Apple iCal 扩展命名空间（`calendar-color` 等）。 */
    const val NS_APPLE_ICAL = "http://apple.com/ns/ical/"

    private val STATUS_LINE = Regex("""HTTP/\d+(?:\.\d+)?\s+(\d{3})""")

    /**
     * 解析 multistatus 文档，返回所有带 href 的 `response` 元素（文档顺序）。
     * 空文档、非 XML、根元素不是 multistatus 等情况返回空列表，绝不抛异常。
     */
    fun parseMultistatus(xml: String): DavMultistatus {
        val root = parseRootElement(xml)
        if (root == null || !root.davMatches(NS_DAV, "multistatus")) return DavMultistatus(emptyList(), valid = false)
        val elements = root.children().filter { it.davMatches(NS_DAV, "response") }
        val responses = elements.mapNotNull(::parseResponse)
        val token = root.firstChild(NS_DAV, "sync-token")?.let(::davTextOf)?.trim()?.ifBlank { null }
        return DavMultistatus(responses, valid = responses.size == elements.size, syncToken = token)
    }

    /** 从 `HTTP/1.1 200 OK`（或裸 `200`）中取状态码；无法识别返回 null。 */
    fun statusFromLine(line: String?): Int? {
        val text = line?.trim() ?: return null
        STATUS_LINE.find(text)?.let { return it.groupValues[1].toIntOrNull() }
        return text.toIntOrNull()?.takeIf { it in 100..599 }
    }

    private fun parseResponse(element: Element): DavResponseElement? {
        val href = element.firstChild(null, "href")?.let(::davTextOf)?.trim().orEmpty()
        if (href.isEmpty()) return null
        val statusLine = element.firstChild(NS_DAV, "status")?.let(::davTextOf)?.trim()
        val status = statusFromLine(statusLine)
        val propstats = element.children().filter { it.davMatches(null, "propstat") }.mapNotNull(::parsePropstat)
        // 状态行存在却无法识别：显式标记为畸形，调用方不得把它当作「没有资源级状态」
        return DavResponseElement(href, status, propstats, statusMalformed = status == null && !statusLine.isNullOrBlank())
    }

    private fun parsePropstat(element: Element): DavPropstat? {
        val statusLine = element.firstChild(NS_DAV, "status")?.let(::davTextOf)?.trim()
        // 没有 status 元素的 propstat 按 200（RFC 4918 要求必有，个别服务端省略；严格配对不采信，见 [DavPropstat.statusDeclared]）；
        // 有但无法识别的按 0（永不为 2xx）：其中的属性不参与合并，也不参与配对
        val declared = !statusLine.isNullOrBlank()
        val status = statusFromLine(statusLine) ?: if (declared) 0 else 200
        val prop = element.firstChild(null, "prop") ?: return null
        val props = LinkedHashMap<String, DavProp>()
        val duplicated = HashSet<String>()
        for (child in prop.children()) {
            val key = child.davLocalName().lowercase()
            val candidate = DavProp(child)
            val existing = props[key]
            if (existing == null) {
                props[key] = candidate
            } else {
                duplicated += key
                if (existing.isEmpty && !candidate.isEmpty) props[key] = candidate
            }
        }
        return DavPropstat(status, props, statusDeclared = declared, duplicated = duplicated)
    }

    /** 先按命名空间感知解析；失败（如前缀未声明）再退化为非命名空间解析；仍失败返回 null。 */
    private fun parseRootElement(xml: String): Element? {
        val text = xml.removePrefix("\uFEFF")
        if (text.isBlank()) return null
        val root = runCatching { parseDocument(text, namespaceAware = true) }
            .recoverCatching { parseDocument(text, namespaceAware = false) }
            .getOrNull()
        return root
    }

    private fun parseDocument(xml: String, namespaceAware: Boolean): Element? =
        newParser(namespaceAware).newDocumentBuilder().apply {
            setErrorHandler(org.xml.sax.helpers.DefaultHandler())
        }.parse(InputSource(StringReader(xml))).documentElement

    private fun newParser(namespaceAware: Boolean): DocumentBuilderFactory = DocumentBuilderFactory.newInstance().apply {
        isNamespaceAware = namespaceAware
        isValidating = false
        // 禁用 DTD / 外部实体（防 XXE）；不同 JDK/Android 实现支持的特性集不同，逐项容错。
        runCatching { setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true) }
        runCatching { setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
        runCatching { setFeature("http://xml.org/sax/features/external-general-entities", false) }
        runCatching { setFeature("http://xml.org/sax/features/external-parameter-entities", false) }
        runCatching { setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false) }
        runCatching { isExpandEntityReferences = false }
    }
}

// ---- 文件内 DOM 辅助（无递归，抵抗深层嵌套） ----

private val DAV_KNOWN_NAMESPACES = setOf(DavXml.NS_DAV, DavXml.NS_CALDAV, DavXml.NS_CALENDAR_SERVER, DavXml.NS_APPLE_ICAL)

/** 合并 2xx propstat 的属性：键为小写 local name，同名属性以首个非空者为准。 */
private fun mergeDavProps(propstats: List<DavPropstat>): Map<String, DavProp> {
    val merged = LinkedHashMap<String, DavProp>()
    for (propstat in propstats) {
        if (propstat.status !in 200..299) continue
        for ((key, candidate) in propstat.props) {
            val existing = merged[key]
            if (existing == null || (existing.isEmpty && !candidate.isEmpty)) merged[key] = candidate
        }
    }
    return merged
}

internal fun Element.davLocalName(): String = localName ?: nodeName.substringAfter(':', nodeName)

private fun Element.davMatches(expectedNamespace: String?, localName: String): Boolean {
    if (!davLocalName().equals(localName, ignoreCase = true)) return false
    if (expectedNamespace == null) return true
    val ns = namespaceURI
    return ns.isNullOrEmpty() || ns == expectedNamespace || ns !in DAV_KNOWN_NAMESPACES
}

internal fun Element.children(): List<Element> {
    val result = ArrayList<Element>(childNodes.length)
    for (i in 0 until childNodes.length) {
        val node = childNodes.item(i)
        if (node is Element) result += node
    }
    return result
}

internal fun Element.hasElementChildren(): Boolean {
    for (i in 0 until childNodes.length) if (childNodes.item(i) is Element) return true
    return false
}

private fun Element.firstChild(namespace: String?, name: String): Element? = children().firstOrNull { it.davMatches(namespace, name) }

/** 自身及全部后代元素，文档顺序（前序遍历）。 */
private fun Element.descendants(): Sequence<Element> = sequence {
    val stack = ArrayDeque<Element>()
    stack.addLast(this@descendants)
    while (stack.isNotEmpty()) {
        val current = stack.removeLast()
        yield(current)
        val children = current.children()
        for (i in children.indices.reversed()) stack.addLast(children[i])
    }
}

/** 元素内全部文本与 CDATA 的拼接（不含注释），等价于 DOM `getTextContent()`。 */
private fun davTextOf(element: Element): String {
    val sb = StringBuilder()
    val stack = ArrayDeque<Node>()
    stack.addLast(element)
    while (stack.isNotEmpty()) {
        val node = stack.removeLast()
        when (node.nodeType) {
            Node.TEXT_NODE, Node.CDATA_SECTION_NODE -> sb.append(node.nodeValue)
            Node.ELEMENT_NODE -> {
                val children = node.childNodes
                for (i in children.length - 1 downTo 0) {
                    val child = children.item(i)
                    if (child.nodeType == Node.ELEMENT_NODE || child.nodeType == Node.TEXT_NODE || child.nodeType == Node.CDATA_SECTION_NODE) {
                        stack.addLast(child)
                    }
                }
            }
        }
    }
    return sb.toString()
}
