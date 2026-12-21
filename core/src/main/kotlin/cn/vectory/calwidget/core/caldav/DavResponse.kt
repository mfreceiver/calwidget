package cn.vectory.calwidget.core.caldav

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/** 一次 CalDAV / HTTP 响应的最小抽象（纯 JVM，便于 MockWebServer 测试）。 */
data class DavResponse(
    val code: Int,
    val headers: Map<String, String>,
    val body: String,
    val finalUrl: String? = null,
) {
    private val lower: Map<String, String> = headers.entries.associate { it.key.lowercase() to it.value }

    /**
     * 响应是否表明请求已被服务器**确定处理**：2xx 中排除 202 Accepted——它只表示请求已接受、尚未处理，
     * 服务器没有承诺落盘；对 PUT / DELETE 而言 202 不能结算为成功（资源可能从未创建），一律保持未决、转重试。
     */
    val isSuccess: Boolean get() = code in 200..299 && code != 202
    /**
     * 允许手动同源跟随的重定向状态：301 / 302 / 303 / 307 / 308（通用客户端、CalDAV / CardDAV 发现链据此跟随到同源地址；
     * 304 / 305 / 306 等其余 3xx 不是重定向，照常作为 HTTP 状态交给调用方）。集合写请求与集合探测不用它，见 [isAnyRedirect]。
     */
    val isRedirect: Boolean get() = code == 301 || code == 302 || code == 303 || code == 307 || code == 308

    /**
     * 任何 3xx：单发的集合写请求与清单管理的集合读取拒绝全部 3xx——无论服务器给出的是常见的 301/302/307/308 还是 300/304/305/306 等，
     * 都不得自动改写到其它地址，也不得把别的地址上的结果当作目标的结果。
     */
    val isAnyRedirect: Boolean get() = code in 300..399

    /**
     * 单成员写请求（PUT / DELETE）被服务器**确定处理**的状态码：200 / 201 / 204。
     * 207 Multi-Status 的结论只在成员级状态里（见 [memberStatus]）；202（已接受、尚未处理）、206 等其余 2xx 都不是定论。
     */
    val isWriteConfirmed: Boolean get() = code == 200 || code == 201 || code == 204

    /**
     * 响应正文 / 标签是否确实来自请求的字面资源：没有发生重定向，或最终 URL 与请求同源、编码路径**与编码 query** 逐字相同。
     * 同源但落到其它成员、集合或同一成员的另一个表示（如 `302 → ../independent.ics`、`302 → member.ics?variant=…`）
     * 返回 false——此时读到的 ETag 与正文不属于请求的那个资源，不能作为条件写入、删除或认领的依据。
     * query 按编码后的原文比较（`encodedQuery`）：解码后同为 `a/b` 的 `view=a/b` 与 `view=a%2Fb` 是两个不同的资源，不能等同。
     */
    fun landedOn(requestUrl: String): Boolean {
        val finalUrl = finalUrl ?: return true
        if (finalUrl == requestUrl) return true
        val expected = requestUrl.toHttpUrlOrNull() ?: return false
        val actual = finalUrl.toHttpUrlOrNull() ?: return false
        return expected.scheme == actual.scheme && expected.host == actual.host && expected.port == actual.port &&
            expected.encodedPath == actual.encodedPath && expected.encodedQuery == actual.encodedQuery
    }

    fun header(name: String): String? = lower[name.lowercase()]

    /** 解析后的强 ETag 令牌（去引号、去 W/ 前缀）；无 ETag 头时为 null。 */
    val etag: String? get() = EtagNormalizer.normalize(header("ETag"))

    /**
     * 207 Multi-Status 中**与请求成员同一资源**的唯一一条 `D:response` 的资源级状态码（写请求 PUT / DELETE 的逐成员结果）：
     * 成员 href 相对本响应的落地地址解析后，与 [requestUrl] 同源、编码路径与编码 query 逐字相同。
     * 响应不是 207、正文解析不出合法 multistatus、没有对应成员、多条匹配、资源级状态缺失或畸形 ⇒ null（结果未知，不结算）。
     * 外层响应上的 ETag 等头不属于任何一份可配对的正文，不能替代这里的成员级结论。
     */
    fun memberStatus(requestUrl: String): Int? {
        if (code != 207) return null
        val parsed = DavXml.parseMultistatus(body)
        if (!parsed.valid) return null
        val request = requestUrl.toHttpUrlOrNull() ?: return null
        val landing = (finalUrl ?: requestUrl).toHttpUrlOrNull() ?: return null
        val matches = parsed.responses.filter { resp ->
            val href = landing.resolve(resp.href) ?: return@filter false
            OkHttpCalDavClient.originOf(href) == OkHttpCalDavClient.originOf(request) &&
                href.encodedPath == request.encodedPath && href.encodedQuery == request.encodedQuery
        }
        return matches.singleOrNull()?.takeIf { !it.statusMalformed }?.status
    }

    /** 同一次响应去掉 ETag / Location：207 的外层头不属于任何成员，不能当成「已确认的标签」结算。 */
    fun withoutMemberHeaders(): DavResponse =
        copy(headers = headers.filterKeys { !it.equals("ETag", true) && !it.equals("Location", true) })
}
