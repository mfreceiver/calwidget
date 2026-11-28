package cn.vectory.calwidget.core.caldav

/** 一次 CalDAV / HTTP 响应的最小抽象（纯 JVM，便于 MockWebServer 测试）。 */
data class DavResponse(
    val code: Int,
    val headers: Map<String, String>,
    val body: String,
    val finalUrl: String? = null,
) {
    private val lower: Map<String, String> = headers.entries.associate { it.key.lowercase() to it.value }

    val isSuccess: Boolean get() = code in 200..299
    val isRedirect: Boolean get() = code in listOf(301, 302, 303, 307, 308)

    fun header(name: String): String? = lower[name.lowercase()]

    /** 解析后的强 ETag 令牌（去引号、去 W/ 前缀）；无 ETag 头时为 null。 */
    val etag: String? get() = EtagNormalizer.normalize(header("ETag"))
}
