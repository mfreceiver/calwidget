package cn.vectory.calwidget.core.caldav

import java.io.IOException
import java.net.ProtocolException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Authenticator
import okhttp3.Credentials
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response

private val DAV_XML_MEDIA_TYPE: MediaType = OkHttpCalDavClient.XML_CONTENT_TYPE.toMediaType()
private val DAV_CALENDAR_MEDIA_TYPE: MediaType = OkHttpCalDavClient.CALENDAR_CONTENT_TYPE.toMediaType()

/** PROPFIND / REPORT 请求体：`application/xml; charset=utf-8`。 */
fun davXmlRequestBody(xml: String): RequestBody = xml.toRequestBody(DAV_XML_MEDIA_TYPE)

/** PUT 日历资源请求体，默认 `text/calendar; charset=utf-8`；[contentType] 非法时回落到默认类型。 */
fun davCalendarRequestBody(ics: String, contentType: String = OkHttpCalDavClient.CALENDAR_CONTENT_TYPE): RequestBody =
    ics.toRequestBody(contentType.toMediaTypeOrNull() ?: DAV_CALENDAR_MEDIA_TYPE)

/**
 * 基于 OkHttp 的 [CalDavClient] 实现。
 *
 * - 无论传入的 [httpClient] 如何配置，都强制关闭自动重定向，由本类手动实现同源守卫；
 * - Basic 凭据以 `Authorization` 头预先（preemptive）附加（不经 authenticator），且仅当目标 URL 与 [serverUrl] 同源
 *   （scheme + host + port，默认端口归一化）时才附加；每一跳重定向都重新核对；
 * - 重定向规则：PROPFIND/REPORT 在 301/302/303/307/308 保留方法与请求体重放；PUT/DELETE 仅允许 307/308
 *   （301/302/303 抛 [CalDavException]）；OPTIONS/GET 以 GET 跟随；最多 [OkHttpCalDavClient.MAX_REDIRECTS] 跳；
 *   跨源或 HTTPS→HTTP 降级一律拒绝；
 * - `IOException` 统一包装为 [CalDavException]（固定文案，保留 cause 供上层判断证书与协议问题）；HTTP 状态码不抛异常。
 */
class OkHttpCalDavClient(
    override val serverUrl: String,
    username: String,
    password: String,
    httpClient: OkHttpClient = OkHttpCalDavClient.defaultClient(),
) : CalDavClient {

    private val http: OkHttpClient = httpClient.newBuilder()
        .followRedirects(false)
        .followSslRedirects(false)
        .authenticator(Authenticator.NONE)
        .proxyAuthenticator { _, response ->
            if (response.header("Proxy-Authenticate") == "OkHttp-Preemptive") null
            else throw ProxyAuthenticationRequired()
        }
        .addNetworkInterceptor { chain ->
            val response = chain.proceed(chain.request())
            // OkHttp 会把源服务器返回的 407 转成 ProtocolException，先保留其状态语义。
            if (response.code == 407) {
                response.close()
                throw ProxyAuthenticationRequired()
            }
            response
        }
        .build()

    /** 允许附带凭据的源（`scheme://host:port`）；[serverUrl] 无法解析时为 null，此时绝不发送 Authorization。 */
    private val credentialOrigin: String? = OkHttpCalDavClient.originOf(serverUrl)

    private val authorization: String = Credentials.basic(username, password, Charsets.UTF_8)

    override suspend fun options(url: String): DavResponse = execute("OPTIONS", url, body = null, headers = emptyMap())

    override suspend fun propfind(url: String, depth: Int, body: String?): DavResponse =
        execute("PROPFIND", url, body?.let(::davXmlRequestBody), mapOf("Depth" to depth.toString()))

    override suspend fun report(url: String, body: String, depth: Int): DavResponse =
        execute("REPORT", url, davXmlRequestBody(body), mapOf("Depth" to depth.toString()))

    override suspend fun get(url: String): DavResponse = execute("GET", url, body = null, headers = emptyMap())

    override suspend fun put(
        url: String,
        body: String,
        contentType: String,
        ifMatchEtag: String?,
        ifNoneMatchAny: Boolean,
    ): DavResponse {
        val headers = LinkedHashMap<String, String>()
        // 传入了 ETag 就必须带 If-Match：弱 ETag 不得被升级成强标签，也不能因为没有可用值而退化成无条件写入
        if (ifMatchEtag != null) headers["If-Match"] = requireNotNull(EtagNormalizer.ifMatchHeader(ifMatchEtag)) { "弱 ETag 不能用于 If-Match" }
        if (ifNoneMatchAny) headers["If-None-Match"] = "*"
        return execute("PUT", url, davCalendarRequestBody(body, contentType), headers)
    }

    override suspend fun delete(url: String, ifMatchEtag: String?): DavResponse {
        val headers = LinkedHashMap<String, String>()
        // 传入了 ETag 就必须带 If-Match：弱 ETag 不得被升级成强标签，也不能因为没有可用值而退化成无条件写入
        if (ifMatchEtag != null) headers["If-Match"] = requireNotNull(EtagNormalizer.ifMatchHeader(ifMatchEtag)) { "弱 ETag 不能用于 If-Match" }
        return execute("DELETE", url, body = null, headers = headers)
    }

    /** 执行一次请求并手动处理同源重定向，直到得到非重定向响应。 */
    /**
     * 以 Result 承载结果跨协程边界再 [getOrThrow]：避免协程调试模式（测试 JVM 默认开启）的栈恢复用
     * `(message, cause)` 复制异常并把原异常当作 cause，导致 `cause` 变成嵌套的 CalDavException 而非真正的 IOException。
     */
    private suspend fun execute(method: String, url: String, body: RequestBody?, headers: Map<String, String>): DavResponse =
        withContext(Dispatchers.IO) {
            try {
                Result.success(followRedirects(method, url, body, headers))
            } catch (e: CalDavException) {
                Result.failure(e)
            } catch (e: IOException) {
                Result.failure(CalDavException("网络错误", e, CalDavFailure.NETWORK))
            }
        }.getOrThrow()

    private fun followRedirects(method: String, url: String, body: RequestBody?, headers: Map<String, String>): DavResponse {
        val requestOrigin = OkHttpCalDavClient.originOf(url) ?: throw CalDavException("服务器地址不正确")
        var current: HttpUrl = url.toHttpUrl().newBuilder().username("").password("").build()
        var currentMethod = method
        var currentBody = body
        var hops = 0
        while (true) {
            val response = try {
                call(buildRequest(currentMethod, current, currentBody, headers))
            } catch (_: ProxyAuthenticationRequired) {
                return DavResponse(407, emptyMap(), "", current.toString())
            }
            val location = response.header("Location")
            if (response.code !in REDIRECT_CODES || location.isNullOrBlank()) return response.toDavResponse()

            val target = current.resolve(location)
            if (target == null) {
                response.close()
                throw CalDavException("非法重定向地址")
            }
            if (hops >= OkHttpCalDavClient.MAX_REDIRECTS) {
                response.close()
                throw CalDavException("重定向次数过多（超过 ${OkHttpCalDavClient.MAX_REDIRECTS} 次）")
            }
            val downgrade = requestOrigin.startsWith("https://") && target.scheme == "http"
            if (OkHttpCalDavClient.originOf(target) != requestOrigin || downgrade) {
                response.close()
                throw CalDavException("跨源/降级重定向被拒绝", kind = CalDavFailure.REDIRECT)
            }
            when (method) {
                "PROPFIND", "REPORT" -> Unit // 保留原方法与请求体重放
                "PUT", "DELETE" -> if (response.code != 307 && response.code != 308) {
                    response.close()
                    throw CalDavException("$method 不允许跟随 HTTP ${response.code} 重定向")
                } else if (target.encodedPath != current.encodedPath || target.encodedQuery != current.encodedQuery) {
                    // 写请求的目标是具体的字面资源（编码路径 + query）：307/308 落到别的成员、集合或同一成员的另一个表示时，
                    // 条件头所描述的版本与目标资源对不上，无条件写入也会把本行的正文落到未经核对的资源上；每一跳都核对，不跟随，
                    // 按「结果未知」抛出，由引擎按未决提交处理。
                    response.close()
                    val conditional = headers.keys.any { it.equals("If-Match", true) || it.equals("If-None-Match", true) }
                    throw CalDavException(
                        if (conditional) "$method 的条件写入被重定向到其它路径，未跟随" else "$method 的写入被重定向到其它资源，未跟随",
                        kind = CalDavFailure.REDIRECT,
                    )
                }
                else -> {
                    currentMethod = "GET"
                    currentBody = null
                }
            }
            response.close()
            hops++
            current = target.newBuilder().username("").password("").build()
        }
    }

    private fun buildRequest(method: String, url: HttpUrl, body: RequestBody?, headers: Map<String, String>): Request {
        val builder = Request.Builder().url(url).method(method, body)
        try {
            for ((name, value) in headers) builder.header(name, value)
            // 每一跳都重新核对：只有与账户服务器同源才附带 Basic 凭据
            if (credentialOrigin != null && OkHttpCalDavClient.originOf(url) == credentialOrigin) {
                builder.header("Authorization", authorization)
            }
        } catch (e: IllegalArgumentException) {
            throw CalDavException("非法请求头", e)
        }
        return builder.build()
    }

    private fun call(request: Request): Response = try {
        http.newCall(request).execute()
    } catch (e: ProxyAuthenticationRequired) {
        throw e
    } catch (e: ProtocolException) {
        throw CalDavException("HTTP 协议错误", e, CalDavFailure.PROTOCOL)
    } catch (e: IOException) {
        throw CalDavException("网络错误", e, CalDavFailure.NETWORK)
    }

    private class ProxyAuthenticationRequired : ProtocolException()

    private fun Response.toDavResponse(): DavResponse = use { response ->
        val flattened = LinkedHashMap<String, String>()
        for (name in response.headers.names()) flattened[name] = response.headers.values(name).joinToString(", ")
        DavResponse(response.code, flattened, response.body?.string().orEmpty(), response.request.url.toString())
    }

    companion object {
        /** PROPFIND / REPORT 请求体内容类型。 */
        const val XML_CONTENT_TYPE = "application/xml; charset=utf-8"

        /** PUT 请求体默认内容类型。 */
        const val CALENDAR_CONTENT_TYPE = "text/calendar; charset=utf-8"

        /** 允许手动跟随的最大重定向跳数，超过即抛 [CalDavException]。 */
        const val MAX_REDIRECTS = 5

        private val REDIRECT_CODES = setOf(301, 302, 303, 307, 308)

        /** 生产默认客户端：关闭自动重定向，连接 10s / 读 30s / 写 30s 超时。 */
        fun defaultClient(): OkHttpClient = OkHttpClient.Builder()
            .followRedirects(false)
            .followSslRedirects(false)
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .build()

        /** origin = `scheme://host:port`（主机小写，默认端口归一化为 80/443）；无法解析返回 null。 */
        fun originOf(url: String): String? = url.toHttpUrlOrNull()?.let(::originOf)

        fun originOf(url: HttpUrl): String = "${url.scheme}://${url.host}:${url.port}"
    }
}
