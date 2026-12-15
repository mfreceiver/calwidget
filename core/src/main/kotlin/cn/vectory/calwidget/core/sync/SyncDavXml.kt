package cn.vectory.calwidget.core.sync

import cn.vectory.calwidget.core.caldav.DavXml
import cn.vectory.calwidget.core.caldav.HrefNormalizer
import cn.vectory.calwidget.core.caldav.text

/** REPORT 内的单个 DAV response，href 仍相对请求的最终地址。 */
internal data class SyncDavItem(
    val href: String,
    val statusCode: Int?,
    val etag: String?,
    val calendarData: String?,
)

internal object SyncDavReader {
    class CollectionMeta(val ctag: String?, val token: String?)
    class Report(val items: List<SyncDavItem>, val token: String?)

    fun readMeta(xml: String, landingUrl: String, collectionPath: String): CollectionMeta {
        val parsed = DavXml.parseMultistatus(xml)
        val self = parsed.responses.firstOrNull {
            val path = HrefNormalizer.canonicalize(it.href, landingUrl)
            path?.trimEnd('/') == collectionPath.trimEnd('/') && (it.status == null || it.status in 200..299)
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
            SyncDavItem(item.href, item.status, item.prop("getetag")?.text(), item.prop("calendar-data")?.element?.textContent)
        }
        // 兼容把 sync-token 放在集合 response 属性里的服务端。
        val token = parsed.syncToken ?: parsed.responses.firstNotNullOfOrNull { it.prop("sync-token")?.text() }
        return Report(items, token)
    }

    fun readEtag(xml: String): String? = DavXml.parseMultistatus(xml).responses.firstNotNullOfOrNull { it.prop("getetag")?.text() }

    /** `PROPFIND` 响应里同一条成功资源的 `getetag` 与 `calendar-data`：标签与正文出自同一次响应才算一对；响应不合法或没有成功条目时返回 null。 */
    fun readEtagWithBody(xml: String): Pair<String?, String?>? {
        val parsed = DavXml.parseMultistatus(xml)
        if (!parsed.valid) return null
        val self = parsed.responses.firstOrNull { it.status == null || it.status in 200..299 } ?: return null
        return self.prop("getetag")?.text()?.takeIf { it.isNotBlank() } to self.prop("calendar-data")?.element?.textContent
    }
}
