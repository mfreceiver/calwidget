package cn.vectory.calwidget.core.carddav

import cn.vectory.calwidget.core.caldav.DavResponseElement
import cn.vectory.calwidget.core.caldav.DavXml
import cn.vectory.calwidget.core.caldav.text
import org.w3c.dom.Element
import org.w3c.dom.Node

/** CardDAV 命名空间（RFC 6352）。 */
const val NS_CARDDAV = "urn:ietf:params:xml:ns:carddav"

/**
 * REPORT 内的单个 DAV response。[href] 与 [etag] 均为服务端原文（仅由 [DavXml] 去除首尾空白），
 * 未做 URL 解码或 ETag 规范化，由调用方交给 `HrefNormalizer` / `EtagNormalizer` 处理。
 */
data class CardDavItem(
    val href: String,
    val etag: String?,
    /**
     * `address-data` 的原始文本：**不去首尾空白**，vCard 的前导空格与尾随换行原样保留；缺失或为空文本时为 null。
     * 注意 XML 处理器会把正文字面量中的 `\r\n` 归一为 `\n`（XML 1.0 §3.3.3），换行归一须由 vCard 层完成。
     */
    val rawAddressData: String?,
    /** 资源整体状态码（`D:status`，如 sync-collection 中被删除条目的 404）；缺失时为 null。 */
    val statusCode: Int?,
    /** 属性全部失败（见 [DavResponseElement.propsFailed]）：成员存在与否无法判断。 */
    val propsFailed: Boolean,
    /** 资源级状态行存在但无法解析（[DavResponseElement.statusMalformed]）：既不是成功也不是成员级 404。 */
    val statusMalformed: Boolean,
)

/** 一次 REPORT 的解析结果；[valid] 为 false 表示正文不是完整可解析的 multistatus，[items] 不可采信。 */
data class CardDavReport(
    val items: List<CardDavItem>,
    val syncToken: String?,
    val valid: Boolean,
)

/**
 * 纯 CardDAV（RFC 6352 / RFC 6578）请求体构造与 REPORT 响应解析，仅依赖 JVM 标准库与 [DavXml]。
 * - 请求体统一使用标准前缀 `d="DAV:"`、`card="urn:ietf:params:xml:ns:carddav"`，UTF-8 编码声明；
 * - 响应解析复用 [DavXml.parseMultistatus]，对畸形输入绝不抛异常；
 * - `address-data` 原文提取绝不 `trim()`，保留 vCard 的前导空白与尾随换行。
 */
object CardDavXml {
    private const val XML_DECL = """<?xml version="1.0" encoding="utf-8"?>"""
    private const val ADDRESS_DATA = "address-data"

    /** `addressbook-query`（RFC 6352 §8.6）：无筛选，只请求 `getetag`，用于枚举全部成员。 */
    fun addressBookQueryHrefEtagBody(): String =
        """$XML_DECL<d:addressbook-query xmlns:d="${DavXml.NS_DAV}" xmlns:card="$NS_CARDDAV"><d:prop><d:getetag/></d:prop></d:addressbook-query>"""

    /**
     * `addressbook-multiget`（RFC 6352 §8.7）：对 [hrefs] 逐条请求 `getetag`，[includeAddressData] 为 true 时一并请求 `card:address-data`。
     * href 作为元素文本写入并做 XML 转义（`&`、`<`、`>`、`"`、`'`），保持输入顺序。
     */
    fun addressBookMultigetBody(hrefs: List<String>, includeAddressData: Boolean = true): String = buildString {
        append(XML_DECL)
        append("""<d:addressbook-multiget xmlns:d="${DavXml.NS_DAV}" xmlns:card="$NS_CARDDAV"><d:prop><d:getetag/>""")
        if (includeAddressData) append("<card:address-data/>")
        append("</d:prop>")
        for (href in hrefs) append("<d:href>").append(escapeXml(href)).append("</d:href>")
        append("</d:addressbook-multiget>")
    }

    /**
     * `d:sync-collection`（RFC 6578）：`sync-level` 固定为 1，请求 `getetag` 与 `card:address-data`。
     * [syncToken] 为 null 或空白时写出空元素 `<d:sync-token/>`（初始同步，返回全部成员）；非空 token 作为元素文本写入并转义。
     */
    fun syncCollectionBody(syncToken: String?): String {
        val tokenElement = if (syncToken.isNullOrBlank()) "<d:sync-token/>" else "<d:sync-token>${escapeXml(syncToken)}</d:sync-token>"
        return """$XML_DECL<d:sync-collection xmlns:d="${DavXml.NS_DAV}" xmlns:card="$NS_CARDDAV">$tokenElement<d:sync-level>1</d:sync-level><d:prop><d:getetag/><card:address-data/></d:prop></d:sync-collection>"""
    }

    /**
     * 解析 REPORT 响应（`addressbook-query` / `addressbook-multiget` / `sync-collection` 的 `DAV:multistatus`）。
     * - [DavXml.parseMultistatus] 的结果逐条映射为 [CardDavItem]；`getetag` 只取成功 propstat 中的唯一非空文本（冲突 ⇒ null）；
     * - `sync-token` 取 multistatus 顶层元素；兼容放在某条 response 属性里的写法；正文不完整可解析（[CardDavReport.valid] 为 false）时一律为 null，
     *   不得把残缺报告的 token 当作同步检查点；
     * - 任何输入都不抛异常。
     */
    fun parseReport(xml: String): CardDavReport {
        val parsed = DavXml.parseMultistatus(xml)
        val items = parsed.responses.map { response ->
            CardDavItem(
                href = response.href,
                etag = response.uniquePropText("getetag"),
                rawAddressData = readAddressData(response),
                statusCode = response.status,
                propsFailed = response.propsFailed,
                statusMalformed = response.statusMalformed,
            )
        }
        val token = (parsed.syncToken ?: parsed.responses.firstNotNullOfOrNull { it.prop("sync-token")?.text() }).takeIf { parsed.valid }
        return CardDavReport(items = items, syncToken = token, valid = parsed.valid)
    }

    /**
     * 把 href 列表切成 `addressbook-multiget` 批次：每批不超过 [maxItems] 条，且预估总字节不超过 [maxEstimatedBytes]。
     * - 预估大小由 [estimatedSizeByHref] 给出（每个 href 恰好调用一次，负值按 0 计）；
     * - 单条预估超过字节预算的 href 单独成批：当前批为空时无条件收下第一条，保证前进、不死循环；
     * - 保持输入顺序、不丢弃任何 href；空列表返回空列表。
     */
    fun splitMultigetBatches(
        hrefs: List<String>,
        maxItems: Int = 60,
        maxEstimatedBytes: Int = 512 * 1024,
        estimatedSizeByHref: (String) -> Int = { 2048 },
    ): List<List<String>> {
        val batches = ArrayList<List<String>>()
        var current = ArrayList<String>()
        var currentBytes = 0L
        for (href in hrefs) {
            val size = estimatedSizeByHref(href).coerceAtLeast(0).toLong()
            if (current.isNotEmpty() && (current.size >= maxItems || currentBytes + size > maxEstimatedBytes)) {
                batches += current
                current = ArrayList()
                currentBytes = 0L
            }
            current += href
            currentBytes += size
        }
        if (current.isNotEmpty()) batches += current
        return batches
    }

    /**
     * 成功 propstat 中的 `address-data`：命名空间须恰为 [NS_CARDDAV] 或未声明命名空间（local name 大小写不敏感）；
     * 只拼接元素的直接子文本 / CDATA 节点，**不调用 `trim()`**；缺失或为空文本时返回 null。
     */
    private fun readAddressData(response: DavResponseElement): String? {
        for (propstat in response.propstats) {
            if (propstat.status !in 200..299) continue
            val prop = propstat.props[ADDRESS_DATA] ?: continue
            val namespace = prop.namespace
            if (!namespace.isNullOrEmpty() && namespace != NS_CARDDAV) continue
            return rawText(prop.element).ifEmpty { null }
        }
        return null
    }

    /** 元素直接子文本与 CDATA 节点的原文拼接（不含注释与子元素），保留全部空白。 */
    private fun rawText(element: Element): String {
        val sb = StringBuilder()
        val children = element.childNodes
        for (i in 0 until children.length) {
            val node = children.item(i)
            if (node.nodeType == Node.TEXT_NODE || node.nodeType == Node.CDATA_SECTION_NODE) sb.append(node.nodeValue)
        }
        return sb.toString()
    }

    /** XML 元素文本转义：`&`、`<`、`>`、`"`、`'`。 */
    private fun escapeXml(text: String): String = buildString(text.length) {
        for (ch in text) when (ch) {
            '&' -> append("&amp;")
            '<' -> append("&lt;")
            '>' -> append("&gt;")
            '"' -> append("&quot;")
            '\'' -> append("&apos;")
            else -> append(ch)
        }
    }
}
