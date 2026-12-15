package cn.vectory.calwidget.core.sync

import cn.vectory.calwidget.core.caldav.CalDavClient
import cn.vectory.calwidget.core.caldav.CalDavException
import cn.vectory.calwidget.core.caldav.DavResponse
import cn.vectory.calwidget.core.caldav.EtagNormalizer
import okhttp3.Credentials
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * 测试用最小 CalDAV 客户端：Basic Auth + 手动同源重定向跟随（PROPFIND/REPORT/GET 保留方法与请求体），
 * 网络异常统一包装为 [CalDavException]；HTTP 状态码不抛异常。
 */
class SimpleHttpClient(
    override val serverUrl: String,
    username: String = "user",
    password: String = "pass",
    readTimeoutMs: Long = 5_000,
) : CalDavClient {

    private val origin: HttpUrl = serverUrl.toHttpUrl()

    private val http: OkHttpClient = OkHttpClient.Builder()
        .followRedirects(false)
        .followSslRedirects(false)
        .connectTimeout(2, TimeUnit.SECONDS)
        .readTimeout(readTimeoutMs, TimeUnit.MILLISECONDS)
        .writeTimeout(2, TimeUnit.SECONDS)
        .addInterceptor { chain ->
            chain.proceed(
                chain.request().newBuilder().header("Authorization", Credentials.basic(username, password)).build(),
            )
        }
        .build()

    override suspend fun options(url: String): DavResponse = execute(build(url, "OPTIONS", null), follow = false)

    override suspend fun propfind(url: String, depth: Int, body: String?): DavResponse =
        execute(build(url, "PROPFIND", body?.toRequestBody(XML)).newBuilder().header("Depth", depth.toString()).build(), follow = true)

    override suspend fun report(url: String, body: String, depth: Int): DavResponse =
        execute(build(url, "REPORT", body.toRequestBody(XML)).newBuilder().header("Depth", depth.toString()).build(), follow = true)

    override suspend fun get(url: String): DavResponse = execute(build(url, "GET", null), follow = true)

    override suspend fun put(url: String, body: String, contentType: String, ifMatchEtag: String?, ifNoneMatchAny: Boolean): DavResponse {
        val builder = build(url, "PUT", body.toRequestBody(contentType.toMediaType())).newBuilder()
        ifMatchEtag?.let { builder.header("If-Match", checkNotNull(EtagNormalizer.ifMatchHeader(it)) { "弱 ETag 不能用于 If-Match" }) }
        if (ifNoneMatchAny) builder.header("If-None-Match", "*")
        return execute(builder.build(), follow = false)
    }

    override suspend fun delete(url: String, ifMatchEtag: String?): DavResponse {
        val builder = build(url, "DELETE", null).newBuilder()
        ifMatchEtag?.let { builder.header("If-Match", checkNotNull(EtagNormalizer.ifMatchHeader(it)) { "弱 ETag 不能用于 If-Match" }) }
        return execute(builder.build(), follow = false)
    }

    private fun build(url: String, method: String, body: RequestBody?): Request {
        val target = requireNotNull(target(url)) { "跨源 URL: $url" }
        return Request.Builder().url(target).method(method, body).build()
    }

    private fun target(url: String): HttpUrl {
        val parsed = url.toHttpUrlOrNull() ?: throw CalDavException("非法 URL: $url")
        if (!sameOrigin(parsed, origin)) throw CalDavException("跨源请求被拒绝: $url")
        return parsed
    }

    private fun sameOrigin(a: HttpUrl, b: HttpUrl): Boolean = a.scheme == b.scheme && a.host == b.host && a.port == b.port

    private suspend fun execute(initial: Request, follow: Boolean): DavResponse {
        var current = initial
        var redirects = 0
        while (true) {
            val response = try {
                http.newCall(current).execute()
            } catch (e: IOException) {
                throw CalDavException("网络错误: ${e.message}", e)
            }
            val (dav, next) = response.use { r ->
                val text = r.body?.string().orEmpty()
                val location = r.header("Location")
                if (follow && r.code in REDIRECTS && redirects < MAX_REDIRECTS && location != null) {
                    val target = current.url.resolve(location) ?: throw CalDavException("非法重定向: $location")
                    if (!sameOrigin(target, origin)) throw CalDavException("跨源重定向被拒绝: $location")
                    toDav(r, text) to current.newBuilder().url(target).build()
                } else {
                    toDav(r, text) to null
                }
            }
            if (next == null) return dav
            current = next
            redirects++
        }
    }

    private fun toDav(r: okhttp3.Response, text: String): DavResponse {
        val headers = HashMap<String, String>()
        for (name in r.headers.names()) headers[name] = r.header(name).orEmpty()
        return DavResponse(r.code, headers, text)
    }

    companion object {
        private val XML = "application/xml; charset=utf-8".toMediaType()
        private val REDIRECTS = setOf(301, 302, 303, 307, 308)
        private const val MAX_REDIRECTS = 4
    }
}
