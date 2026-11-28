package cn.vectory.calwidget.core.caldav

/**
 * CalDAV 客户端抽象。所有 URL 参数均为绝对 URL；实现必须：
 * - 关闭自动重定向并手动实现同源守卫（scheme/host/port 必须相同，禁止 HTTPS→HTTP 降级；
 *   PROPFIND/REPORT 在 301/302/303/307/308 保留方法与请求体；PUT/DELETE 仅允许跟随 307/308）；
 * - Basic Auth 凭据绝不发往非同源主机；
 * - 不抛异常表达 HTTP 状态，网络异常以 [CalDavException] 抛出。
 */
interface CalDavClient {
    /** 服务器根 URL（账户配置），作为相对 href 的解析基准。 */
    val serverUrl: String

    suspend fun options(url: String): DavResponse
    suspend fun propfind(url: String, depth: Int, body: String? = null): DavResponse
    suspend fun report(url: String, body: String, depth: Int = 1): DavResponse
    suspend fun get(url: String): DavResponse
    suspend fun put(
        url: String,
        body: String,
        contentType: String = "text/calendar; charset=utf-8",
        ifMatchEtag: String? = null,
        ifNoneMatchAny: Boolean = false,
    ): DavResponse

    suspend fun delete(url: String, ifMatchEtag: String? = null): DavResponse
}

/** 网络/协议层不可恢复错误（超时、连接失败、跨源重定向、非法 URL）。 */
enum class CalDavFailure { NETWORK, REDIRECT, PROTOCOL }

class CalDavException(
    message: String,
    cause: Throwable? = null,
    val kind: CalDavFailure = CalDavFailure.PROTOCOL,
) : Exception(message, cause)
