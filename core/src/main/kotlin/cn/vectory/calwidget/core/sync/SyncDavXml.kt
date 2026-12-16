package cn.vectory.calwidget.core.sync

import cn.vectory.calwidget.core.caldav.DavXml
import cn.vectory.calwidget.core.caldav.HrefNormalizer
import cn.vectory.calwidget.core.caldav.text
import java.net.URI
import java.net.URISyntaxException

/** REPORT 内的单个 DAV response，href 仍相对请求的最终地址。 */
internal data class SyncDavItem(
    val href: String,
    val statusCode: Int?,
    val etag: String?,
    val calendarData: String?,
    /** 属性全部失败（见 [DavResponseElement.propsFailed]）：成员存在与否无法判断。 */
    val propsFailed: Boolean = false,
    /** 资源级状态行存在但无法解析（[DavResponseElement.statusMalformed]）：既不是成功也不是成员级 404。 */
    val statusMalformed: Boolean = false,
)

internal object SyncDavReader {
    class CollectionMeta(val ctag: String?, val token: String?)
    class Report(val items: List<SyncDavItem>, val token: String?)

    fun readMeta(xml: String, landingUrl: String, collectionPath: String): CollectionMeta {
        val parsed = DavXml.parseMultistatus(xml)
        val self = parsed.responses.firstOrNull {
            val path = HrefNormalizer.canonicalize(it.href, landingUrl)
            path?.trimEnd('/') == collectionPath.trimEnd('/') && !it.statusMalformed && (it.status == null || it.status in 200..299)
        }
        return CollectionMeta(
            self?.prop("getctag")?.text()?.takeIf { parsed.valid },
            self?.prop("sync-token")?.text()?.takeIf { parsed.valid },
        )
    }

    fun readReport(xml: String): Report {
        val parsed = DavXml.parseMultistatus(xml)
        if (!parsed.valid) throw SyncProtocolException()
        val items = parsed.responses.map { item ->
            // 标签与内联正文是同一份观测：标签必须是成功 propstat 里的唯一值（缺失 / 冲突 ⇒ 无标签，推送时重新配对）
            SyncDavItem(item.href, item.status, item.uniquePropText("getetag"), item.prop("calendar-data")?.element?.textContent, item.propsFailed, item.statusMalformed)
        }
        // 兼容把 sync-token 放在集合 response 属性里的服务端。
        val token = parsed.syncToken ?: parsed.responses.firstNotNullOfOrNull { it.prop("sync-token")?.text() }
        return Report(items, token)
    }

    fun readEtag(xml: String): String? = DavXml.parseMultistatus(xml).responses.firstNotNullOfOrNull { it.prop("getetag")?.text() }

    /**
     * `PROPFIND Depth 0` 响应里**与请求成员同一资源**的那条成功 response 的 `getetag` 与 `calendar-data`（严格配对，见 [DavResponseElement.strictPropText]）：
     * - 以落地地址 [landingUrl] 解析相对 href，只接受与请求字面成员相同的条目（同源；跨源、同规范键异字面都不算）；
     * - 资源级状态（如有）须可解析且为 2xx，至少有一个显式写出 `D:status` 且为 2xx 的 propstat；
     * - `getetag` 必须是 `DAV:` 命名空间、在该 propstat 内只出现一次、且多个成功 propstat 对它没有分歧：缺失、写在别的命名空间里、
     *   重复出现、互相冲突、propstat 状态行缺失或畸形 ⇒ null（不提供配对）；
     * - `calendar-data` 按同样规则取 CalDAV 命名空间的值；取不到（未请求、空、重复、命名空间不符）时正文为 null，由调用方按「只有标签」处理；
     * - 多条匹配、响应不合法 ⇒ null；同一字面成员在响应里出现不止一次（哪怕其中一条是资源级 404）也是自相矛盾的结论，同样 ⇒ null。
     */
    fun readEtagWithBody(xml: String, landingUrl: String): Pair<String?, String?>? {
        val parsed = DavXml.parseMultistatus(xml)
        if (!parsed.valid) return null
        val base = parseUri(landingUrl) ?: return null
        // 同一字面成员只允许出现一次：一条 2xx 配对 + 一条资源级 404 不是「唯一的成功响应」，不能取其中一条当结论
        val sameMember = parsed.responses.filter { resp -> parseUri(base, resp.href)?.let { it == base } == true }
        if (sameMember.size != 1) return null
        val self = sameMember.single().takeIf { resp ->
            !resp.statusMalformed && (resp.status == null || resp.status in 200..299) &&
                resp.propstats.any { it.status in 200..299 && it.statusDeclared }
        } ?: return null
        // 配对用的标签必须是唯一且无歧义的：缺失（含只在畸形/失败 propstat 里出现）、重复、命名空间不符或冲突都不算有效响应
        val etag = self.strictPropText(DavXml.NS_DAV, "getetag") ?: return null
        return etag to self.strictPropText(DavXml.NS_CALDAV, "calendar-data")
    }

    /** 落地地址本身不是合法 URI：不提供配对（只捕获 URI 语法错误，不吞其它异常）。 */
    private fun parseUri(value: String): URI? = try {
        URI(value)
    } catch (_: URISyntaxException) {
        null
    }

    /** 响应 href 相对落地地址解析后的绝对地址；href 不是合法 URI（[URI.resolve] 对非法字符串抛 [IllegalArgumentException]）时该条不参与配对。 */
    private fun parseUri(base: URI, href: String): URI? = try {
        base.resolve(href)
    } catch (_: IllegalArgumentException) {
        null
    }
}
