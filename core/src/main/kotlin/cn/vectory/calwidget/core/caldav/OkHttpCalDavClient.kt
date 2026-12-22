package cn.vectory.calwidget.core.caldav

import java.io.IOException
import java.net.ProtocolException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Authenticator
import okhttp3.Credentials
import okhttp3.Headers
import okhttp3.Headers.Companion.toHeaders
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import okio.GzipSource

private val DAV_XML_MEDIA_TYPE: MediaType = OkHttpCalDavClient.XML_CONTENT_TYPE.toMediaType()
private val DAV_CALENDAR_MEDIA_TYPE: MediaType = OkHttpCalDavClient.CALENDAR_CONTENT_TYPE.toMediaType()

/** PROPFIND / REPORT 请求体：`application/xml; charset=utf-8`。 */
fun davXmlRequestBody(xml: String): RequestBody = xml.toRequestBody(DAV_XML_MEDIA_TYPE)

/** PUT 日历资源请求体，默认 `text/calendar; charset=utf-8`；[contentType] 非法时回落到默认类型。 */
fun davCalendarRequestBody(ics: String, contentType: String = OkHttpCalDavClient.CALENDAR_CONTENT_TYPE): RequestBody =
    ics.toRequestBody(contentType.toMediaTypeOrNull() ?: DAV_CALENDAR_MEDIA_TYPE)

/**
 * 基于 OkHttp 的 [CalendarCollectionClient] 实现。
 *
 * - 无论传入的 [httpClient] 如何配置，都强制关闭自动重定向，由本类手动实现同源守卫；
 * - Basic 凭据以 `Authorization` 头预先（preemptive）附加（不经 authenticator），且仅当目标 URL 与 [serverUrl] 同源
 *   （scheme + host + port，默认端口归一化）时才附加；每一跳重定向都重新核对；
 * - 重定向规则：携带 `Location` 的 301 / 302 / 303 / 307 / 308 按重定向处理（[DavResponse.isRedirect]）：PROPFIND/REPORT 保留方法与请求体重放；
 *   PUT/DELETE 仅允许 307/308（其余抛 [CalDavException]）；OPTIONS/GET 以 GET 跟随；最多 [OkHttpCalDavClient.MAX_REDIRECTS] 跳；
 *   跨源或 HTTPS→HTTP 降级一律拒绝；304 / 305 / 306 等其余 3xx 不是重定向，照常作为 HTTP 状态交给调用方；
 * - `IOException` 统一包装为 [CalDavException]（固定文案，保留 cause 供上层判断证书与协议问题）；HTTP 状态码不抛异常。
 * - 集合写请求（[mkcalendar] / [mkcol] / [proppatch] / [deleteCollection]）走**独立客户端** [collectionHttp]：
 *   不跟随任何重定向、不做连接失败重试、不重放认证，也不在本地手工补发——网络拦截器保证每个 Call 最多放行一次；
 *   任何 3xx 直接抛 [CalDavException]（kind = [CalDavFailure.REDIRECT]），其余 HTTP 状态码（含 OkHttp 本会自动 follow-up 的
 *   408 / 503 / 421 / 401 / 407）原样放进 [DavResponse]。
 * - 单发边界：普通 PUT / 资源 DELETE 走通用 [execute]，不在守卫范围（以 href 为键幂等，由引擎按结果未知处理重试）。
 */
class OkHttpCalDavClient(
    override val serverUrl: String,
    username: String,
    password: String,
    httpClient: OkHttpClient = OkHttpCalDavClient.defaultClient(),
) : CalendarCollectionClient {

    private val http: OkHttpClient = httpClient.newBuilder()
        .followRedirects(false)
        .followSslRedirects(false)
        .authenticator(Authenticator.NONE)
        .proxyAuthenticator { _, response ->
            if (response.header("Proxy-Authenticate") == "OkHttp-Preemptive") null
            else throw ProxyAuthenticationRequired(flattenHeaders(response.headers))
        }
        .addNetworkInterceptor { chain ->
            val response = chain.proceed(chain.request())
            // OkHttp 会把源服务器返回的 407 转成 ProtocolException，先保留其状态语义与真实响应头。
            if (response.code == 407) {
                val headers = flattenHeaders(response.headers)
                response.close()
                throw ProxyAuthenticationRequired(headers)
            }
            response
        }
        .build()

    /**
     * 集合写请求专用客户端：在 [httpClient] 之上强制关闭自动重定向 / SSL 重定向 / 连接失败重试，Authenticator 为 NONE（401 不重放）、
     * 代理 407 不重放。单发保证分两层：
     *
     * 1. 网络层守卫 [CollectionWriteGuard]（按 Call 令牌，位于 Connect 之后、CallServer 之前）：只放行第一次真正到达网络的请求，
     *    并留存首次 HTTP 响应的快照 [CollectionWriteGuard.firstResponse]——状态码与响应头在正文读取**之前**就已保存，正文尽量读全
     *    （读不全也保留已到达的部分，不会因正文预读失败而丢失已得到的状态与头）。OkHttp 内部的 follow-up（`408 / 503 Retry-After: 0`、
     *    HTTP/2 的 421 等）发生在其外层的 RetryAndFollowUp，重放会再次经过守卫并被拒绝，绝不出现在网络上；
     * 2. 应用层（位于 RetryAndFollowUp 之外）：重放被守卫拒绝、或代理 407 被转成异常时，把守卫留存的首次响应解码后交还调用方
     *    （gzip 正文在此解压、`Content-Encoding` / `Content-Length` 随之移除；集合写请求本身以 `Accept-Encoding: identity` 发出），
     *    让 `503` / `421` / `407` 等状态码原样进入 [DavResponse]——「拒绝重放」不得改写首次响应的结论。
     *    调用方自己注入的拦截器二次 `proceed` 属于真正的第二次写入，仍抛出。
     *
     * 边界：同一次集合写调用在 OkHttp 标准执行链下最多一次进入实际发送阶段；TCP 重传、代理补发、上层另建 Call 不在守卫范围。
     */
    private val collectionHttp: OkHttpClient = httpClient.newBuilder()
        .followRedirects(false)
        .followSslRedirects(false)
        .retryOnConnectionFailure(false)
        .authenticator(Authenticator.NONE)
        .proxyAuthenticator { _, response ->
            if (response.header("Proxy-Authenticate") == "OkHttp-Preemptive") {
                null
            } else {
                // 代理对 CONNECT 回 407：请求体尚未发出。带着代理的真实响应头抛出，由应用层转成 407 响应。
                throw ProxyAuthenticationRequired(flattenHeaders(response.headers))
            }
        }
        .addInterceptor { chain ->
            val request = chain.request()
            val guard = request.tag(CollectionWriteGuard::class.java)
            val admittedBefore = guard?.admitted?.get() == true
            try {
                chain.proceed(request)
            } catch (e: CollectionReplayRejected) {
                if (admittedBefore) throw e
                guard?.firstResponse?.toResponse(request) ?: throw e
            } catch (e: ProxyAuthenticationRequired) {
                if (admittedBefore) throw e
                guard?.firstResponse?.toResponse(request) ?: e.toResponse(request)
            }
        }
        .addNetworkInterceptor { chain ->
            val response = chain.proceed(chain.request())
            // OkHttp 会把未经代理却收到的 407 转成 ProtocolException；这里统一转成 407 状态语义（首次响应已由内层守卫留存）。
            if (response.code == 407) {
                response.close()
                throw ProxyAuthenticationRequired()
            }
            response
        }
        .addNetworkInterceptor { chain ->
            val request = chain.request()
            val guard = request.tag(CollectionWriteGuard::class.java) ?: throw CollectionReplayRejected(CalDavFailure.PROTOCOL)
            if (!guard.admitted.compareAndSet(false, true)) {
                // 这不是首次到达网络层：无论上次是重定向（不会发生，已禁用）还是 follow-up 重试，都不得发出第二次写入；
                // 首次响应已由应用层以快照形式交还，这里释放它占用的连接
                try {
                    guard.firstRaw?.close()
                } catch (_: IOException) {
                    // 释放首次响应占用的连接失败不影响拒绝结论
                }
                throw CollectionReplayRejected(if (guard.lastCode in 300..399) CalDavFailure.REDIRECT else CalDavFailure.NETWORK)
            }
            val response = chain.proceed(request)
            guard.lastCode = response.code
            guard.firstResponse = FirstResponseSnapshot.of(response)
            guard.firstRaw = response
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
        val headers = resourceConditionalHeaders(ifMatchEtag)
        if (ifNoneMatchAny) headers["If-None-Match"] = "*"
        return execute("PUT", url, davCalendarRequestBody(body, contentType), headers)
    }

    override suspend fun delete(url: String, ifMatchEtag: String?): DavResponse =
        execute("DELETE", url, body = null, headers = resourceConditionalHeaders(ifMatchEtag))

    // ---- 集合写请求（docs/DESIGN.md §14.4）：独立客户端，不跟随、不重试、不重放 ----

    /** MKCALENDAR：请求体 `application/xml; charset=utf-8`，带 `If-None-Match: *`（新集合不得覆盖已有资源）。 */
    override suspend fun mkcalendar(url: String, body: String): DavResponse =
        executeCollection("MKCALENDAR", url, davXmlRequestBody(body), mapOf("If-None-Match" to "*"))

    /** 扩展 MKCOL（RFC 5689）：仅在服务器 `DAV:` 头声明 `extended-mkcol` 时使用；同样带 `If-None-Match: *`。 */
    override suspend fun mkcol(url: String, body: String): DavResponse =
        executeCollection("MKCOL", url, davXmlRequestBody(body), mapOf("If-None-Match" to "*"))

    /** PROPPATCH 无 Depth 头；传入 ETag 时带 If-Match。 */
    override suspend fun proppatch(url: String, body: String, ifMatchEtag: String?): DavResponse =
        executeCollection("PROPPATCH", url, davXmlRequestBody(body), collectionConditionalHeaders(ifMatchEtag))

    /** 删除集合：无请求体、无 Depth 头（服务器按需决定是否递归，不由客户端暗示）。 */
    override suspend fun deleteCollection(url: String, ifMatchEtag: String?): DavResponse =
        executeCollection("DELETE", url, body = null, collectionConditionalHeaders(ifMatchEtag))

    /** 传入了 ETag 就必须带 If-Match：弱 ETag 不得被升级成强标签，也不能因为没有可用值而退化成无条件写入。 */
    private fun resourceConditionalHeaders(ifMatchEtag: String?): LinkedHashMap<String, String> {
        val headers = LinkedHashMap<String, String>()
        if (ifMatchEtag != null) {
            headers["If-Match"] = requireNotNull(EtagNormalizer.ifMatchHeader(ifMatchEtag)) {
                "弱 ETag 不能用于 If-Match 条件写入"
            }
        }
        return headers
    }

    private fun collectionConditionalHeaders(ifMatchEtag: String?): LinkedHashMap<String, String> {
        val headers = LinkedHashMap<String, String>()
        if (ifMatchEtag != null) {
            headers["If-Match"] = EtagNormalizer.ifMatchHeader(ifMatchEtag)
                ?: throw CalDavException("弱 ETag 不能用于 If-Match 条件写入", kind = CalDavFailure.PROTOCOL)
        }
        return headers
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
                val request = buildRequest(currentMethod, current, currentBody, headers)
                if (method == "PUT" || method == "DELETE") {
                    // 保留同路径 307/308 的既有显式跟随；每一跳独立阻止 OkHttp 隐式重放。
                    callCollection(request.newBuilder()
                        .header("Accept-Encoding", "identity")
                        .tag(CollectionWriteGuard::class.java, CollectionWriteGuard())
                        .build())
                } else {
                    call(request)
                }
            } catch (e: ProxyAuthenticationRequired) {
                return DavResponse(407, e.headers, "", current.toString())
            }
            val location = response.header("Location")
            if (!response.isRedirect || location.isNullOrBlank()) return response.toDavResponse()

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

    /**
     * 集合写请求只发一次：不跟随重定向（任何 3xx 抛 [CalDavException]，kind = [CalDavFailure.REDIRECT]），其余 HTTP 状态码原样返回——
     * 包括 OkHttp 本会自动 follow-up 的 `408 / 503 Retry-After: 0`、421 与 401 / 407；代理 407 保留代理的真实响应头。
     * 响应正文容错读取：正文读到一半断线不会丢掉已得到的状态码与响应头（那仍是对已发出写入的真实首次响应）。
     * 以 Result 承载结果跨协程边界的原因同 [execute]。
     */
    private suspend fun executeCollection(method: String, url: String, body: RequestBody?, headers: Map<String, String>): DavResponse =
        withContext(Dispatchers.IO) {
            try {
                val response = callCollection(buildCollectionRequest(method, url, body, headers)).toDavResponseLenient()
                if (response.isAnyRedirect) {
                    throw CalDavException("集合写请求不跟随 HTTP ${response.code} 重定向", kind = CalDavFailure.REDIRECT)
                }
                Result.success(response)
            } catch (e: CalDavException) {
                Result.failure(e)
            } catch (e: IOException) {
                Result.failure(CalDavException("网络错误", e, CalDavFailure.NETWORK))
            }
        }.getOrThrow()

    /** 集合写请求只允许发往账户服务器的同源地址（凭据也只发给它），并挂上单次放行令牌 [CollectionWriteGuard]。 */
    private fun buildCollectionRequest(method: String, url: String, body: RequestBody?, headers: Map<String, String>): Request {
        val origin = OkHttpCalDavClient.originOf(url) ?: throw CalDavException("服务器地址不正确")
        if (credentialOrigin == null || origin != credentialOrigin) {
            throw CalDavException("集合写请求只能发往账户服务器的同源地址")
        }
        return buildRequest(method, url.toHttpUrl(), body, headers).newBuilder()
            .header("Accept-Encoding", "identity")
            .tag(CollectionWriteGuard::class.java, CollectionWriteGuard())
            .build()
    }

    private fun callCollection(request: Request): Response = try {
        collectionHttp.newCall(request).execute()
    } catch (e: ProxyAuthenticationRequired) {
        throw e
    } catch (e: CollectionReplayRejected) {
        throw CalDavException("集合写请求不会被重放：重定向或重试已被拒绝", e, e.kind)
    } catch (e: ProtocolException) {
        throw CalDavException("HTTP 协议错误", e, CalDavFailure.PROTOCOL)
    } catch (e: IOException) {
        throw CalDavException("网络错误", e, CalDavFailure.NETWORK)
    }

    /** 代理要求认证（407）：[headers] 为代理的真实响应头，CONNECT 阶段由 proxyAuthenticator 携带，普通响应由网络层转换时为空。 */
    private class ProxyAuthenticationRequired(val headers: Map<String, String> = emptyMap()) : ProtocolException() {
        /** CONNECT 阶段的 407（请求从未到达网络，没有可留存的首次响应）：以代理的真实响应头合成空正文响应。 */
        fun toResponse(request: Request): Response = Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(407)
            .message("Proxy Authentication Required")
            .headers(headers.toHeaders())
            .body(ByteArray(0).toResponseBody())
            .build()
    }

    /**
     * 首次 HTTP 响应的快照：状态码与响应头在读取正文**之前**保存（正文读取失败也不丢），正文尽量读全，
     * 超过 [FIRST_RESPONSE_MAX_BYTES] 的部分截断（[truncated]）。由网络层守卫在响应刚到达时创建，
     * 供应用层在 OkHttp 内部 follow-up 被拒绝时代替异常交还调用方。
     */
    private class FirstResponseSnapshot(
        val code: Int,
        val headers: Map<String, String>,
        val body: ByteArray,
        val truncated: Boolean,
        val url: String,
    ) {
        /** 还原成可交给通用 `toDavResponse()` 的 OkHttp 响应：透明解压发生在更外层，这里按 `Content-Encoding` 自行解压 gzip 正文。 */
        fun toResponse(request: Request): Response {
            val rawHeaders = headers.toMutableMap()
            val encodingEntry = rawHeaders.entries.firstOrNull { it.key.equals("Content-Encoding", ignoreCase = true) }
            val decoded = if (encodingEntry?.value?.contains("gzip", ignoreCase = true) == true) {
                rawHeaders.remove(encodingEntry.key)
                gunzip(body)
            } else {
                body
            }
            rawHeaders.keys.firstOrNull { it.equals("Content-Length", ignoreCase = true) }?.let { rawHeaders.remove(it) }
            return Response.Builder()
                .request(request)
                .protocol(Protocol.HTTP_1_1)
                .code(code)
                .message("HTTP $code")
                .headers(rawHeaders.toHeaders())
                .body(decoded.toResponseBody())
                .build()
        }

        companion object {
            /**
             * 在网络层响应刚到达时留存快照：状态与头先保存，再尽量读全正文（上限 [FIRST_RESPONSE_MAX_BYTES]，超出截断）。
             * 正文读取失败（连接在正文阶段中断）只影响正文，不影响已保存的状态与头。
             */
            fun of(response: Response): FirstResponseSnapshot {
                val code = response.code
                val headers = flatten(response.headers)
                val url = response.request.url.toString()
                val source = response.body?.source()
                    ?: return FirstResponseSnapshot(code, headers, ByteArray(0), truncated = false, url = url)
                var truncated = false
                try {
                    // request(n) 在缓冲区已有 n 字节时返回 true（正文还有或刚好到上限，超过部分不再保留），读到 EOF 返回 false
                    if (source.request(FIRST_RESPONSE_MAX_BYTES)) truncated = true
                } catch (_: IOException) {
                    truncated = true
                }
                val buffered = source.buffer.size
                val limit = minOf(buffered, FIRST_RESPONSE_MAX_BYTES).toInt()
                val bytes = source.buffer.copy().readByteArray(limit.toLong())
                return FirstResponseSnapshot(code, headers, bytes, truncated, url)
            }

            /** 解压 gzip 正文；截断的 gzip 流保留已解压的部分（调用方只看状态码与头，正文尽力而为）。 */
            private fun gunzip(bytes: ByteArray): ByteArray {
                val out = Buffer()
                try {
                    GzipSource(Buffer().write(bytes)).use { out.writeAll(it) }
                } catch (_: IOException) {
                    // 保留已解压部分
                }
                return out.readByteArray()
            }
        }
    }

    /**
     * 集合写请求的 Call 令牌：[admitted] 置位后再次到达网络层即拒绝；[lastCode] 记录上一次响应状态以区分重定向与重试；
     * [firstResponse] 留存首次 HTTP 响应的快照，供应用层在 OkHttp 内部 follow-up 被拒绝时交还调用方。
     */
    private class CollectionWriteGuard {
        val admitted = AtomicBoolean(false)
        @Volatile var lastCode: Int = 0
        @Volatile var firstResponse: FirstResponseSnapshot? = null

        /** 首次响应本体（快照已单独留存），仅在重放被拒绝时用于释放连接。 */
        @Volatile var firstRaw: Response? = null
    }

    /** 集合写请求在同一 Call 内第二次到达网络层：绝不发出（由 [callCollection] 转成 [CalDavException]）。 */
    private class CollectionReplayRejected(val kind: CalDavFailure) : IOException("集合写请求不重放")

    private fun Response.toDavResponse(): DavResponse = use { response ->
        DavResponse(response.code, flattenHeaders(response.headers), response.body?.string().orEmpty(), response.request.url.toString())
    }

    /**
     * 集合写响应的容错读取：正文读取抛 `IOException`（已发出请求后连接中断）时仍保留状态码与响应头，
     * 正文取已到达的部分。没有状态码的失败（连接在响应行到达前断开）仍由 [callCollection] 映射为 NETWORK。
     */
    private fun Response.toDavResponseLenient(): DavResponse = use { response ->
        val flattened = flattenHeaders(response.headers)
        val url = response.request.url.toString()
        val body = response.body ?: return@use DavResponse(response.code, flattened, "", url)
        val source = body.source()
        val partial = Buffer()
        try {
            while (true) {
                if (source.read(partial, 8192) == -1L) break
            }
        } catch (_: IOException) {
            // 已发出的请求在正文传输中途断开：保留已到达的正文片段。
        }
        DavResponse(response.code, flattened, partial.readString(Charsets.UTF_8), url)
    }

    private fun flattenHeaders(headers: Headers): Map<String, String> = flatten(headers)

    companion object {
        /** 同名响应头以 `, ` 合并成一个值（与 [DavResponse.headers] 契约一致）。 */
        private fun flatten(headers: Headers): Map<String, String> {
            val flattened = LinkedHashMap<String, String>()
            for (name in headers.names()) flattened[name] = headers.values(name).joinToString(", ")
            return flattened
        }

        /** PROPFIND / REPORT 请求体内容类型。 */
        const val XML_CONTENT_TYPE = "application/xml; charset=utf-8"

        /** PUT 请求体默认内容类型。 */
        const val CALENDAR_CONTENT_TYPE = "text/calendar; charset=utf-8"

        /** 允许手动跟随的最大重定向跳数，超过即抛 [CalDavException]。 */
        const val MAX_REDIRECTS = 5

        /** 集合写请求首次响应的留存上限：集合写响应（201 / 204 / 207 multistatus）都很小，超过部分截断（状态与头不受影响）。 */
        private const val FIRST_RESPONSE_MAX_BYTES = 8L shl 20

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
