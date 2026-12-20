package cn.vectory.calwidget.core.caldav

import java.net.URLDecoder
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/**
 * Href 规范化：把服务器返回的相对路径、未编码中文或绝对同源 URL 统一转为
 * 规范化的 origin-relative 已编码路径（如 `/cal/%E5%B7%A5%E4%BD%9C/a.ics`）。
 *
 * 规则：
 * - 解析基准为账户服务器 URL；跨源（scheme/host/port 不同）的绝对 URL 视为非法，返回 null；
 * - 相对路径按 RFC 3986 相对服务器 URL 解析；`..`/`.` 段由 HttpUrl 规范化；
 * - 非法输入（空、无法解析、跨源）返回 null。
 */
object HrefNormalizer {
    fun canonicalize(href: String?, serverUrl: String): String? {
        if (href.isNullOrBlank()) return null
        val base = cleanBase(serverUrl) ?: return null
        val resolved = base.resolve(href.trim()) ?: return null
        if (resolved.scheme != base.scheme || resolved.host != base.host || resolved.port != base.port) return null
        if (resolved.encodedUsername.isNotEmpty() || resolved.encodedPassword.isNotEmpty()) return null
        if (resolved.encodedQuery != null || resolved.encodedFragment != null) return null
        return resolved.encodedPath
    }

    /** 解码后的 origin-relative 路径（仅用于日志/展示）。 */
    fun decoded(path: String): String =
        runCatching { URLDecoder.decode(path.replace("+", "%2B"), "UTF-8") }.getOrDefault(path)

    /** 把目录路径与单段文件名按 RFC 3986 编码拼接，避免 UID 含空格、`?`、`#`、`/` 等字符时被拆段或丢弃。 */
    fun canonicalizeSegmentPath(serverUrl: String, folderPath: String, fileName: String): String? {
        val base = cleanBase(serverUrl) ?: return null
        val folder = if (folderPath.endsWith("/")) folderPath else "$folderPath/"
        return base.newBuilder().encodedPath(folder).addPathSegment(fileName).build().encodedPath
    }

    /**
     * 集合内新建资源的 origin-relative 路径：集合目录 [collectionPath]（即日历 / 清单 / 通讯录持久化的 `remoteUrl`，
     * 天然就是相对服务器的已编码路径）+ 按 RFC 3986 编码的单段 [fileName]。
     * 不依赖账户根地址——绝不能把集合地址当 `serverUrl` 传给 [canonicalize]（相对地址无 scheme，必然失败）。
     * @return 规范化路径；集合目录为空或不是以 `/` 开头的路径时返回 null。
     */
    fun collectionResourcePath(collectionPath: String, fileName: String): String? {
        val folder = collectionPath.trim()
        if (folder.isEmpty() || !folder.startsWith("/")) return null
        val folderWithSlash = if (folder.endsWith("/")) folder else "$folder/"
        return try {
            PATH_ENCODING_BASE.newBuilder().encodedPath(folderWithSlash).addPathSegment(fileName).build().encodedPath
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    /** 把规范化路径拼成完整请求 URL。 */
    fun toUrl(serverUrl: String, canonicalPath: String): String? {
        val base = cleanBase(serverUrl) ?: return null
        val url = base.resolve(canonicalPath) ?: return null
        return url.toString()
    }

    private fun cleanBase(serverUrl: String): HttpUrl? =
        serverUrl.toHttpUrlOrNull()?.newBuilder()?.username("")?.password("")?.query(null)?.fragment(null)?.build()

    /** 仅用于 [collectionResourcePath] 的路径编码与规范化，不发任何请求。 */
    private val PATH_ENCODING_BASE: HttpUrl = "http://localhost/".toHttpUrl()

    fun same(a: String?, b: String?): Boolean = a != null && b != null && a == b
}
