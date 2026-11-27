package cn.vectory.calwidget.core.sync

import cn.vectory.calwidget.core.caldav.HrefNormalizer
import org.w3c.dom.Document
import org.w3c.dom.Element
import java.io.ByteArrayInputStream
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory

/** 日历发现（Phase A）得到的远端集合信息；[href] 已规范化为 origin-relative 路径且以 `/` 结尾。 */
data class SyncCollection(
    val href: String,
    val displayName: String?,
    val isCalendar: Boolean,
    val writable: Boolean,
    val color: String?,
    val ctag: String?,
    val syncToken: String?,
)

/** 多状态响应中的单个 `<response>`（Phase C 读取 sync-collection / calendar-query 结果）。 */
data class SyncDavItem(
    /** 原始 href（未规范化）。 */
    val href: String?,
    /** response 级 `status` 的 HTTP 状态码（如远端已删除的 404）；没有 response 级 status 时为 null。 */
    val statusCode: Int?,
    val etag: String?,
    val calendarData: String?,
)

/**
 * 极简、命名空间容忍的 DAV 多状态读取器（仅覆盖同步引擎需要的字段）。
 *
 * 只依赖 JDK 内置 DOM；按 local name 匹配元素（`DAV:` / `urn:ietf:params:xml:ns:caldav` / `CS:` 均可），
 * 不做 schema 校验；禁用外部实体与 DTD。解析失败一律返回空结果 / null，由调用方决定是否记为错误。
 */
object SyncDavReader {

    private val WRITE_PRIVILEGES = setOf("write", "write-content", "write-properties", "bind")

    /** 读取 `calendar-home-set` Depth 1 的多状态：每个 `<response>` 一条，非日历集合 [SyncCollection.isCalendar] 为 false。 */
    fun readHomeSetCollections(xml: String, serverUrl: String): List<SyncCollection> {
        val doc = parse(xml) ?: return emptyList()
        return elements(doc.documentElement, "response").mapNotNull { resp ->
            val rawHref = childText(resp, "href") ?: return@mapNotNull null
            val href = HrefNormalizer.canonicalize(rawHref, serverUrl) ?: return@mapNotNull null
            val isCalendar = elements(resp, "resourcetype").any { rt -> elements(rt, "calendar").isNotEmpty() }
            val privilegeSets = elements(resp, "current-user-privilege-set")
            // 未返回权限集合时无法判断，按可写处理（真正的只读集合会在 PUT 时以 403 暴露）
            val writable = privilegeSets.isEmpty() || privilegeSets.any { priv ->
                WRITE_PRIVILEGES.any { name -> elements(priv, name).isNotEmpty() }
            }
            SyncCollection(
                href = if (href.endsWith("/")) href else "$href/",
                displayName = propValue(resp, "displayname"),
                isCalendar = isCalendar,
                writable = writable,
                color = propValue(resp, "calendar-color"),
                ctag = propValue(resp, "getctag"),
                syncToken = propValue(resp, "sync-token"),
            )
        }
    }

    /** 读取第一个名为 [propName] 的属性里的 `<href>` 原文（如 `current-user-principal` / `calendar-home-set`）。 */
    fun readHrefOf(xml: String, propName: String): String? {
        val doc = parse(xml) ?: return null
        return elements(doc.documentElement, propName).asSequence().mapNotNull { childText(it, "href") }.firstOrNull()
    }

    /** 读取多状态中第一个带值的 `getetag`（Depth 0 的 ETag 回查）。 */
    fun readEtag(xml: String): String? = firstText(parse(xml), "getetag")

    /** 读取 Depth 0 的 `getctag`（`CS:getctag` 或 `DAV:getctag`）。 */
    fun readCtag(xml: String): String? = firstText(parse(xml), "getctag")

    /** 读取多状态中第一个带值的集合级 `sync-token`。 */
    fun readSyncToken(xml: String): String? = firstText(parse(xml), "sync-token")

    /** 读取 REPORT / PROPFIND Depth 1 多状态里的全部 `<response>`。 */
    fun readItems(xml: String): List<SyncDavItem> {
        val doc = parse(xml) ?: return emptyList()
        return elements(doc.documentElement, "response").map { resp ->
            SyncDavItem(
                href = childText(resp, "href"),
                statusCode = childText(resp, "status")?.let(::statusCode),
                etag = propValue(resp, "getetag"),
                calendarData = elements(resp, "calendar-data").firstOrNull()?.textContent,
            )
        }
    }

    private val WILDCARD_NS = "*"

    private val STATUS_LINE = Regex("""HTTP/\d(?:\.\d)?\s+(\d{3})""")

    /** 从 `HTTP/1.1 404 Not Found` 之类状态行取状态码。 */
    fun statusCode(line: String): Int? = STATUS_LINE.find(line)?.groupValues?.get(1)?.toIntOrNull()

    private fun parse(xml: String): Document? {
        if (xml.isBlank()) return null
        return runCatching {
            val factory = DocumentBuilderFactory.newInstance()
            // 必须开启命名空间感知，否则 getElementsByTagNameNS 按 localName 查找永远匹配不到带前缀的元素
            factory.isNamespaceAware = true
            runCatching { factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true) }
            runCatching { factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
            runCatching { factory.setFeature("http://xml.org/sax/features/external-general-entities", false) }
            runCatching { factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false) }
            runCatching { factory.setXIncludeAware(false) }
            runCatching { factory.isExpandEntityReferences = false }
            factory.newDocumentBuilder().parse(ByteArrayInputStream(xml.toByteArray(Charsets.UTF_8)))
        }.getOrNull()
    }

    private fun firstText(doc: Document?, localName: String): String? =
        doc?.documentElement?.let { elements(it, localName) }?.asSequence()?.map { it.textContent?.trim() }?.firstOrNull { !it.isNullOrEmpty() }

    /** 命名空间容忍：按 local name 查找后代元素（任意命名空间）。 */
    private fun elements(root: Element, localName: String): List<Element> {
        val nodes = root.getElementsByTagNameNS(WILDCARD_NS, localName) ?: return emptyList()
        return (0 until nodes.length).mapNotNull { nodes.item(it) as? Element }
    }

    /** 直接子元素里按 local name 查找。 */
    private fun childElements(root: Element, localName: String): List<Element> {
        val children = root.childNodes ?: return emptyList()
        return (0 until children.length).mapNotNull { children.item(it) as? Element }
            .filter { it.localName.equals(localName, ignoreCase = true) }
    }

    private fun childText(root: Element, localName: String): String? =
        childElements(root, localName).firstOrNull()?.textContent?.trim()?.takeIf { it.isNotEmpty() }

    /** response 下任意 propstat 内第一个名为 [propName] 的属性元素的文本（空白视为无值）。 */
    private fun propValue(root: Element, propName: String): String? =
        elements(root, propName).firstOrNull()?.textContent?.trim()?.takeIf { it.isNotEmpty() }
}
