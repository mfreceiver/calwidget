package cn.vectory.calwidget.core.caldav

import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.Credentials
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import okio.buffer
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** 四种集合写请求。 */
private enum class CollectionWrite(val method: String, val hasBody: Boolean) {
    MKCALENDAR("MKCALENDAR", true),
    MKCOL("MKCOL", true),
    PROPPATCH("PROPPATCH", true),
    DELETE("DELETE", false),
}

/**
 * 集合写请求（MKCALENDAR / 扩展 MKCOL / PROPPATCH / DELETE 集合）的单发纪律：
 * 不跟随任何重定向、不重试、不重放；首次 HTTP 响应（含 408 / 503 / 421 / 401 / 407）原样返回，不被「拒绝重放」改写；
 * 网络层拒绝重放 / 重定向 / 协议错误分别映射为 [CalDavFailure]。
 *
 * 单发保证边界：在 OkHttp 4.12 标准执行链下，同一次集合写调用最多一次进入实际发送阶段；每例同时断言响应 / 异常类型与
 * 服务器收到的写请求数。断言对 `retryOnConnectionFailure` 两种取值都成立（另见注入宽松客户端的用例）。
 */
class OkHttpCalDavClientCollectionTest {

    private val username = "mar"
    private val password = "p@ss:word"
    private val basic = Credentials.basic(username, password, Charsets.UTF_8)
    private val body = """<c:mkcalendar xmlns:c="urn:ietf:params:xml:ns:caldav" xmlns:d="DAV:"><d:set/></c:mkcalendar>"""
    private val target = "/calendars/todo-x/"

    private lateinit var server: MockWebServer
    private lateinit var client: OkHttpCalDavClient

    @Before
    fun setUp() {
        server = startLoopbackServer()
        client = OkHttpCalDavClient(url("/"), username, password)
    }

    /** 只监听 127.0.0.1：地址唯一，路由只有一条，断开 / 拒绝场景不会被 ::1 之类的次地址干扰。 */
    private fun startLoopbackServer(): MockWebServer = MockWebServer().apply { start(InetAddress.getByName("127.0.0.1"), 0) }

    /** 换一个新端口（并重建客户端），隔离同一用例内多套服务端行为。 */
    private fun restart(httpClient: OkHttpClient? = null) {
        server.shutdown()
        server = startLoopbackServer()
        client = newClient(url("/"), httpClient)
    }

    private fun newClient(baseUrl: String, httpClient: OkHttpClient?) =
        if (httpClient == null) OkHttpCalDavClient(baseUrl, username, password) else OkHttpCalDavClient(baseUrl, username, password, httpClient)

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun url(path: String) = "http://127.0.0.1:${server.port}$path"

    private fun takeRequest() = server.takeRequest(5, TimeUnit.SECONDS)!!

    /** 断言服务器在 [millis] 内没有再收到任何请求。 */
    private fun assertNoMoreRequests(millis: Long = 300) {
        val extra = server.takeRequest(millis, TimeUnit.MILLISECONDS)
        assertNull("不得重发：服务器收到了额外的请求 ${extra?.method} ${extra?.path}", extra)
    }

    private suspend fun send(write: CollectionWrite, target: OkHttpCalDavClient = client, targetUrl: String = url(this.target)): DavResponse =
        when (write) {
            CollectionWrite.MKCALENDAR -> target.mkcalendar(targetUrl, body)
            CollectionWrite.MKCOL -> target.mkcol(targetUrl, body)
            CollectionWrite.PROPPATCH -> target.proppatch(targetUrl, body)
            CollectionWrite.DELETE -> target.deleteCollection(targetUrl)
        }

    private fun failureOf(block: suspend () -> Unit): CalDavException {
        try {
            runBlocking { block() }
        } catch (e: CalDavException) {
            return e
        }
        throw AssertionError("预期 CalDavException，实际正常返回")
    }

    @Test
    fun `MKCALENDAR 与扩展 MKCOL：路径、If-None-Match、Content-Type、Basic 头，状态码原样返回`() {
        server.enqueue(MockResponse().setResponseCode(201))
        server.enqueue(MockResponse().setResponseCode(403).setBody("<d:error/>"))

        val created = runBlocking { client.mkcalendar(url("/calendars/todo-x/"), body) }
        val forbidden = runBlocking { client.mkcol(url("/calendars/%E5%B7%A5%E4%BD%9C/"), body) }

        assertEquals(201, created.code)
        assertEquals("", created.body)
        assertEquals(403, forbidden.code)
        assertEquals("<d:error/>", forbidden.body)
        val mkcalendar = takeRequest()
        assertEquals("MKCALENDAR", mkcalendar.method)
        assertEquals("/calendars/todo-x/", mkcalendar.path)
        assertEquals("*", mkcalendar.getHeader("If-None-Match"))
        assertNull("集合写请求不得携带 Depth 头", mkcalendar.getHeader("Depth"))
        assertNull(mkcalendar.getHeader("If-Match"))
        assertEquals("application/xml; charset=utf-8", mkcalendar.getHeader("Content-Type"))
        assertEquals(basic, mkcalendar.getHeader("Authorization"))
        assertEquals(body, mkcalendar.body.readUtf8())
        val mkcol = takeRequest()
        assertEquals("MKCOL", mkcol.method)
        assertEquals("/calendars/%E5%B7%A5%E4%BD%9C/", mkcol.path)
        assertEquals("*", mkcol.getHeader("If-None-Match"))
        assertNull(mkcol.getHeader("Depth"))
        assertEquals("application/xml; charset=utf-8", mkcol.getHeader("Content-Type"))
        assertEquals(basic, mkcol.getHeader("Authorization"))
        assertEquals(body, mkcol.body.readUtf8())
    }

    @Test
    fun `PROPPATCH：If-Match 按需携带、无 Depth 头、207 原样返回、弱 ETag 拒绝`() {
        server.enqueue(MockResponse().setResponseCode(207).setBody("<d:multistatus/>"))
        server.enqueue(MockResponse().setResponseCode(412))

        val patched = runBlocking { client.proppatch(url("/calendars/todo-x/"), body, ifMatchEtag = "\"etag-1\"") }
        val preconditionFailed = runBlocking { client.proppatch(url("/calendars/todo-x/"), body) }

        assertEquals(207, patched.code)
        assertEquals("<d:multistatus/>", patched.body)
        assertEquals(412, preconditionFailed.code)
        val conditional = takeRequest()
        assertEquals("PROPPATCH", conditional.method)
        assertEquals("/calendars/todo-x/", conditional.path)
        assertEquals("\"etag-1\"", conditional.getHeader("If-Match"))
        assertNull("PROPPATCH 不得携带 Depth 头", conditional.getHeader("Depth"))
        assertNull(conditional.getHeader("If-None-Match"))
        assertEquals("application/xml; charset=utf-8", conditional.getHeader("Content-Type"))
        assertEquals(basic, conditional.getHeader("Authorization"))
        assertEquals(body, conditional.body.readUtf8())
        val unconditional = takeRequest()
        assertNull(unconditional.getHeader("If-Match"))
        assertNull(unconditional.getHeader("Depth"))
        assertEquals(body, unconditional.body.readUtf8())

        // 弱 ETag 不得用于 If-Match，也不得退化成无条件写入：不发请求，抛 PROTOCOL 而非 IllegalArgumentException
        val weak = assertThrows(CalDavException::class.java) { runBlocking { client.proppatch(url("/calendars/todo-x/"), body, ifMatchEtag = "W/\"weak\"") } }
        assertEquals(CalDavFailure.PROTOCOL, weak.kind)
        val weakDelete = assertThrows(CalDavException::class.java) { runBlocking { client.deleteCollection(url("/calendars/todo-x/"), ifMatchEtag = "w/\"weak\"") } }
        assertEquals(CalDavFailure.PROTOCOL, weakDelete.kind)
        assertEquals(2, server.requestCount)
    }

    @Test
    fun `DELETE 集合：无请求体、无 Depth 头，If-Match 可选`() {
        server.enqueue(MockResponse().setResponseCode(204))
        server.enqueue(MockResponse().setResponseCode(409))

        val deleted = runBlocking { client.deleteCollection(url("/calendars/todo-x/"), ifMatchEtag = "\"etag-1\"") }
        val conflict = runBlocking { client.deleteCollection(url("/calendars/todo-x/")) }

        assertEquals(204, deleted.code)
        assertEquals(409, conflict.code)
        val conditional = takeRequest()
        assertEquals("DELETE", conditional.method)
        assertEquals("/calendars/todo-x/", conditional.path)
        assertEquals("集合删除不得携带请求体", 0L, conditional.bodySize)
        assertNull("集合删除不得携带 Depth 头", conditional.getHeader("Depth"))
        assertEquals("\"etag-1\"", conditional.getHeader("If-Match"))
        assertEquals(basic, conditional.getHeader("Authorization"))
        val plain = takeRequest()
        assertEquals("DELETE", plain.method)
        assertEquals(0L, plain.bodySize)
        assertNull(plain.getHeader("If-Match"))
        assertNull(plain.getHeader("Depth"))
    }

    @Test
    fun `任意 3xx 一律抛 REDIRECT：原目标恰一次，跳转目标零次`() {
        val codes = listOf(300, 301, 302, 303, 304, 305, 306, 307, 308)
        for (code in codes) {
            for (withLocation in listOf(true, false)) {
                for (write in CollectionWrite.values()) {
                    val before = server.requestCount
                    val response = MockResponse().setResponseCode(code)
                    if (withLocation) response.setHeader("Location", url("/elsewhere/todo-x/"))
                    server.enqueue(response)
                    val failure = failureOf { send(write) }
                    assertEquals("HTTP $code ${write.method} Location=$withLocation", CalDavFailure.REDIRECT, failure.kind)
                    assertEquals("HTTP $code ${write.method} Location=$withLocation", before + 1, server.requestCount)
                }
            }
        }
        val requests = generateSequence { server.takeRequest(100, TimeUnit.MILLISECONDS) }.toList()
        assertEquals(codes.size * 2 * CollectionWrite.values().size, requests.size)
        assertTrue("跳转目标不得收到任何请求", requests.all { it.path == target && it.method in CollectionWrite.values().map { it.method } })
    }

    @Test
    fun `跨源 307 不跟随：抛 REDIRECT，凭据不发往其他源`() {
        server.enqueue(MockResponse().setResponseCode(307).setHeader("Location", "https://evil.example/calendars/todo-x/"))
        val crossOrigin = failureOf { client.mkcol(url("/calendars/todo-x/"), body) }
        assertEquals(CalDavFailure.REDIRECT, crossOrigin.kind)
        assertEquals(1, server.requestCount)
        assertTrue(crossOrigin.message!!.contains("不跟随"))
    }

    @Test
    fun `四种方法在服务器收到请求后断开连接：NETWORK，每种方法服务器只收到一次`() {
        for (write in CollectionWrite.values()) {
            // 每种方法换一个端口：上一条已被服务端关闭的连接不得被连接池复用，保证「服务器先收到请求」的前提
            restart()
            server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST))
            val failure = failureOf { send(write) }
            assertEquals("${write.method} 断开后应为 NETWORK", CalDavFailure.NETWORK, failure.kind)
            assertTrue(failure.cause is java.io.IOException)
            val request = takeRequest()
            assertEquals(write.method, request.method)
            assertEquals(target, request.path)
            assertNoMoreRequests()
        }
    }

    @Test
    fun `XML 写请求在服务器读取部分请求体后断开：NETWORK，没有第二次请求头或请求体`() {
        for (write in CollectionWrite.values().filter { it.hasBody }) {
            restart()
            server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_DURING_REQUEST_BODY))
            val failure = failureOf { send(write) }
            assertEquals("${write.method} 断开后应为 NETWORK", CalDavFailure.NETWORK, failure.kind)
            val request = takeRequest()
            assertEquals(write.method, request.method)
            assertTrue("服务器只读到部分请求体：${request.bodySize}", request.bodySize in 1 until body.length.toLong())
            assertNoMoreRequests()
        }
    }

    /** 固定解析顺序的自定义 DNS（只用本地受控监听地址）。 */
    private fun dns(vararg addresses: String): Dns = object : Dns {
        override fun lookup(hostname: String): List<InetAddress> = addresses.map { InetAddress.getByName(it) }
    }

    @Test
    fun `自定义 DNS 首地址拒绝连接时不自动回退：首次调用 NETWORK，次地址收到 0 个写请求`() {
        val base = "http://localhost:${server.port}/"
        val firstRefused = dns("127.0.0.2", "127.0.0.1")
        val strict = OkHttpCalDavClient(base, username, password, OkHttpClient.Builder().dns(firstRefused).build())
        val failure = failureOf { send(CollectionWrite.MKCALENDAR, strict, base + target.substring(1)) }
        assertEquals(CalDavFailure.NETWORK, failure.kind)
        assertTrue(failure.cause is java.io.IOException)
        assertEquals("次地址不得因自动回退收到写请求", 0, server.requestCount)

        // 对照：同一自定义 DNS 下，注入 retryOnConnectionFailure = true 的客户端同样不回退
        val lenient = OkHttpCalDavClient(base, username, password, OkHttpClient.Builder().dns(firstRefused).retryOnConnectionFailure(true).build())
        assertEquals(CalDavFailure.NETWORK, failureOf { send(CollectionWrite.DELETE, lenient, base + target.substring(1)) }.kind)
        assertEquals(0, server.requestCount)

        // 对照：DNS 只返回可用地址时，同一服务器恰好收到一次
        val direct = dns("127.0.0.1")
        val working = OkHttpCalDavClient(base, username, password, OkHttpClient.Builder().dns(direct).build())
        server.enqueue(MockResponse().setResponseCode(201))
        assertEquals(201, runBlocking { send(CollectionWrite.MKCALENDAR, working, base + target.substring(1)) }.code)
        assertEquals(1, server.requestCount)
    }

    @Test
    fun `503 Retry-After 0 原样返回 503：OkHttp 的 follow-up 被拒绝，四种方法服务器只收到一次`() {
        for (write in CollectionWrite.values()) {
            server.enqueue(MockResponse().setResponseCode(503).setHeader("Retry-After", "0").setBody("busy"))
            val response = runBlocking { send(write) }
            assertEquals("${write.method}", 503, response.code)
            assertEquals("busy", response.body)
            assertEquals("0", response.headers["Retry-After"])
            assertEquals(url(target), response.finalUrl)
            val request = takeRequest()
            assertEquals(write.method, request.method)
            assertEquals(target, request.path)
            assertNoMoreRequests()
        }
    }

    @Test
    fun `408 Retry-After 0 原样返回 408，请求数恰为 1`() {
        for (write in CollectionWrite.values()) {
            server.enqueue(MockResponse().setResponseCode(408).setHeader("Retry-After", "0"))
            assertEquals("${write.method}", 408, runBlocking { send(write) }.code)
            assertEquals(write.method, takeRequest().method)
            assertNoMoreRequests()
        }
    }

    @Test
    fun `503 Retry-After 0 正文传输中断：仍返回 503 与已到达的部分正文，而不是 NETWORK`() {
        val longBody = "x".repeat(20_000)
        for (write in CollectionWrite.values()) {
            restart()
            server.enqueue(
                MockResponse().setResponseCode(503).setHeader("Retry-After", "0").setBody(longBody).setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY),
            )
            val response = runBlocking { send(write) }
            assertEquals("${write.method} 截断正文不得丢失状态码", 503, response.code)
            assertEquals("0", response.headers["Retry-After"])
            assertTrue("应保留已到达的部分正文：${response.body.length}", response.body.length in 1 until longBody.length)
            assertEquals("${write.method} 不得重发", 1, server.requestCount)
            assertEquals(write.method, takeRequest().method)
            assertNoMoreRequests()
        }
    }

    @Test
    fun `503 不带 Retry-After 正文传输中断：返回 503 而不是 NETWORK`() {
        server.enqueue(
            MockResponse().setResponseCode(503).setBody("y".repeat(20_000)).setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY),
        )
        val response = runBlocking { client.mkcalendar(url("/calendars/todo-x/"), body) }
        assertEquals(503, response.code)
        assertTrue(response.body.length in 1 until 20_000)
        assertEquals(1, server.requestCount)
        takeRequest()
        assertNoMoreRequests()
    }

    @Test
    fun `响应行到达后断线仍为 NETWORK：没有首次 HTTP 响应可供保留`() {
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AT_START))
        val failure = failureOf { client.mkcalendar(url("/calendars/todo-x/"), body) }
        assertEquals(CalDavFailure.NETWORK, failure.kind)
        assertTrue("没有首次 HTTP 响应可供保留，至多发出一次", server.requestCount <= 1)
        // MockWebServer 在 DISCONNECT_AT_START 下会记下一条空请求占位；先排空它，再确认没有第二次发送。
        if (server.requestCount == 1) server.takeRequest(100, TimeUnit.MILLISECONDS)
        assertNoMoreRequests()
    }

    @Test
    fun `普通代理返回 gzip 正文的 407：解压后交还真实正文与响应头，不重复发送`() {
        val proxy = startLoopbackServer()
        try {
            proxy.enqueue(
                MockResponse().setResponseCode(407).setHeader("Proxy-Authenticate", "Basic realm=\"corporate\"")
                    .setBody(gzip("proxy auth required")).addHeader("Content-Encoding", "gzip"),
            )
            val proxied = OkHttpClient.Builder().proxy(Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", proxy.port))).build()
            val proxiedClient = newClient(url("/"), proxied)

            val response = runBlocking { send(CollectionWrite.MKCOL, proxiedClient) }

            assertEquals(407, response.code)
            assertEquals("Basic realm=\"corporate\"", response.headers["Proxy-Authenticate"])
            assertEquals("proxy auth required", response.body)
            assertNull("正文已解压，不得再声明 gzip", response.headers["Content-Encoding"])
            assertEquals(1, proxy.requestCount)
            assertEquals("MKCOL", proxy.takeRequest(5, TimeUnit.SECONDS)!!.method)
            assertNull("407 不得触发重发", proxy.takeRequest(300, TimeUnit.MILLISECONDS))
            assertEquals(0, server.requestCount)
        } finally {
            proxy.shutdown()
        }
    }

    /** 把 [text] 压成 gzip 字节（模拟不遵守 `Accept-Encoding: identity` 的代理 / 服务器）。 */
    private fun gzip(text: String): okio.Buffer {
        val compressed = okio.Buffer()
        okio.GzipSink(compressed).buffer().use { it.writeUtf8(text) }
        return compressed
    }

    @Test
    fun `401 原样返回且不重放：保留 WWW-Authenticate；5xx 不带 Retry-After 时原样返回`() {
        server.enqueue(MockResponse().setResponseCode(401).setHeader("WWW-Authenticate", "Basic realm=\"dav\""))
        val unauthorized = runBlocking { client.mkcol(url("/calendars/todo-x/"), body) }
        assertEquals(401, unauthorized.code)
        assertEquals("Basic realm=\"dav\"", unauthorized.headers["WWW-Authenticate"])
        assertEquals(1, server.requestCount)
        assertEquals("MKCOL", takeRequest().method)
        assertNoMoreRequests()

        server.enqueue(MockResponse().setResponseCode(503))
        assertEquals(503, runBlocking { client.proppatch(url("/calendars/todo-x/"), body) }.code)
        assertEquals(2, server.requestCount)
        takeRequest()
    }

    @Test
    fun `跨源地址抛 PROTOCOL，不发请求`() {
        val failure = failureOf { client.mkcalendar("https://evil.example/calendars/todo-x/", body) }
        assertEquals(CalDavFailure.PROTOCOL, failure.kind)
        assertEquals(0, server.requestCount)
        assertEquals(CalDavFailure.PROTOCOL, failureOf { client.deleteCollection("https://evil.example/calendars/todo-x/") }.kind)
        assertEquals(0, server.requestCount)
    }

    @Test
    fun `两次独立发起的调用各自放行一次，单发令牌不跨 Call 污染`() {
        server.enqueue(MockResponse().setResponseCode(201))
        server.enqueue(MockResponse().setResponseCode(204))
        server.enqueue(MockResponse().setResponseCode(207).setBody("<d:multistatus/>"))

        assertEquals(201, runBlocking { send(CollectionWrite.MKCALENDAR) }.code)
        assertEquals(204, runBlocking { send(CollectionWrite.DELETE) }.code)
        assertEquals(207, runBlocking { send(CollectionWrite.PROPPATCH) }.code)
        assertEquals(3, server.requestCount)
        assertEquals("MKCALENDAR", takeRequest().method)
        assertEquals("DELETE", takeRequest().method)
        assertEquals("PROPPATCH", takeRequest().method)
    }

    @Test
    fun `注入的 application interceptor 关闭首次响应后再次 proceed：第二次被守卫拒绝，服务器只收到一次`() {
        var doubleProceed = true
        val sneaky = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val response = chain.proceed(chain.request())
                if (doubleProceed) {
                    doubleProceed = false
                    response.close()
                    chain.proceed(chain.request())
                } else {
                    response
                }
            }
            .build()
        restart(sneaky)
        server.enqueue(MockResponse().setResponseCode(201))

        val failure = failureOf { send(CollectionWrite.MKCALENDAR) }

        assertEquals(CalDavFailure.NETWORK, failure.kind)
        assertEquals(1, server.requestCount)
        assertEquals("MKCALENDAR", takeRequest().method)
        assertNoMoreRequests()

        // 同一客户端下不再二次 proceed 的调用不受影响：仍恰好发送一次
        server.enqueue(MockResponse().setResponseCode(201))
        assertEquals(201, runBlocking { send(CollectionWrite.MKCALENDAR) }.code)
        assertEquals(2, server.requestCount)
    }

    @Test
    fun `普通代理返回 407：不重复发送、不附带 Proxy-Authorization、保留代理的真实响应头`() {
        val proxy = startLoopbackServer()
        try {
            proxy.enqueue(MockResponse().setResponseCode(407).setHeader("Proxy-Authenticate", "Basic realm=\"corporate\"").setBody("proxy auth required"))
            val proxied = OkHttpClient.Builder().proxy(Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", proxy.port))).build()
            val proxiedClient = newClient(url("/"), proxied)

            val response = runBlocking { send(CollectionWrite.MKCALENDAR, proxiedClient) }

            assertEquals(407, response.code)
            assertEquals("Basic realm=\"corporate\"", response.headers["Proxy-Authenticate"])
            assertEquals(1, proxy.requestCount)
            val viaProxy = proxy.takeRequest(5, TimeUnit.SECONDS)!!
            assertEquals("MKCALENDAR", viaProxy.method)
            assertTrue("代理应收到绝对地址形式：${viaProxy.requestLine}", viaProxy.requestLine!!.startsWith("MKCALENDAR http://"))
            assertNull("不得把账户凭据当作代理凭据发送", viaProxy.getHeader("Proxy-Authorization"))
            assertNull("407 不得触发重发", proxy.takeRequest(300, TimeUnit.MILLISECONDS))
            assertEquals("代理未转发：源服务器收到 0 个写请求", 0, server.requestCount)

            // 注入 retryOnConnectionFailure = true 的客户端同样不重发
            val lenient = OkHttpClient.Builder().proxy(Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", proxy.port))).retryOnConnectionFailure(true).build()
            proxy.enqueue(MockResponse().setResponseCode(407).setHeader("Proxy-Authenticate", "Basic realm=\"corporate\""))
            val lenientResponse = runBlocking { send(CollectionWrite.PROPPATCH, newClient(url("/"), lenient)) }
            assertEquals(407, lenientResponse.code)
            assertEquals(2, proxy.requestCount)
            assertEquals("PROPPATCH", proxy.takeRequest(5, TimeUnit.SECONDS)!!.method)
            assertNull("宽松客户端下 407 同样不得触发重发", proxy.takeRequest(300, TimeUnit.MILLISECONDS))
        } finally {
            proxy.shutdown()
        }
    }

    @Test
    fun `代理对 CONNECT 返回 407：写请求体从未发出，407 携带代理的真实响应头`() {
        val proxy = startLoopbackServer()
        try {
            proxy.enqueue(MockResponse().setResponseCode(407).setHeader("Proxy-Authenticate", "Basic realm=\"corporate\""))
            val proxied = OkHttpClient.Builder().proxy(Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", proxy.port))).build()
            val httpsClient = OkHttpCalDavClient("https://dav.invalid/calendars/", username, password, proxied)

            val response = runBlocking { httpsClient.mkcalendar("https://dav.invalid$target", body) }

            assertEquals(407, response.code)
            assertEquals("Basic realm=\"corporate\"", response.headers["Proxy-Authenticate"])
            assertEquals("", response.body)
            assertEquals(1, proxy.requestCount)
            val connect = proxy.takeRequest(5, TimeUnit.SECONDS)!!
            assertEquals("CONNECT", connect.method)
            assertTrue(connect.requestLine!!.startsWith("CONNECT dav.invalid:443 "))
            assertNull("不得把账户凭据当作代理凭据发送", connect.getHeader("Proxy-Authorization"))
            assertNull("407 不得触发重发", proxy.takeRequest(300, TimeUnit.MILLISECONDS))
        } finally {
            proxy.shutdown()
        }
    }

    @Test
    fun `HTTP 2 连接上满足 421 follow-up 条件时不发送第二次集合写，原样返回 421`() {
        val h2 = MockWebServer().apply {
            protocols = listOf(Protocol.H2_PRIOR_KNOWLEDGE)
            start(InetAddress.getByName("127.0.0.1"), 0)
        }
        try {
            h2.enqueue(MockResponse().setResponseCode(421))
            // 两条路由（同一服务器）：OkHttp 对 421 的 follow-up 需要还有备用路由
            val twoRoutes = dns("127.0.0.1", "127.0.0.1")
            val lenient = OkHttpClient.Builder()
                .protocols(listOf(Protocol.H2_PRIOR_KNOWLEDGE))
                .dns(twoRoutes)
                .retryOnConnectionFailure(true)
                .build()
            val base = "http://localhost:${h2.port}/"
            val h2Client = OkHttpCalDavClient(base, username, password, lenient)

            val response = runBlocking { send(CollectionWrite.MKCALENDAR, h2Client, base + target.substring(1)) }

            assertEquals(421, response.code)
            assertEquals("集合写只发送一次", 1, h2.requestCount)
            assertEquals("MKCALENDAR", h2.takeRequest(5, TimeUnit.SECONDS)!!.method)
            assertNull("421 follow-up 不得发出第二次集合写", h2.takeRequest(300, TimeUnit.MILLISECONDS))
        } finally {
            h2.shutdown()
        }
    }

    @Test
    fun `注入开启了自动重定向与连接重试的客户端仍然单发`() {
        val lenient = OkHttpClient.Builder()
            .followRedirects(true)
            .followSslRedirects(true)
            .retryOnConnectionFailure(true)
            .build()
        restart(lenient)

        server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", url("/elsewhere/todo-x/")))
        assertEquals(CalDavFailure.REDIRECT, failureOf { client.mkcalendar(url("/calendars/todo-x/"), body) }.kind)
        assertEquals(1, server.requestCount)
        assertEquals("/calendars/todo-x/", takeRequest().path)

        server.enqueue(MockResponse().setResponseCode(503).setHeader("Retry-After", "0"))
        val retryAfterZero = runBlocking { client.mkcol(url("/calendars/todo-x/"), body) }
        assertEquals("503 Retry-After 0 原样返回，不被改写成 NETWORK", 503, retryAfterZero.code)
        assertEquals(2, server.requestCount)
        takeRequest()
        assertNoMoreRequests()

        server.enqueue(MockResponse().setResponseCode(408).setHeader("Retry-After", "0"))
        assertEquals(408, runBlocking { client.deleteCollection(url("/calendars/todo-x/")) }.code)
        assertEquals(3, server.requestCount)
        takeRequest()
        assertNoMoreRequests()

        // 对比：同一注入客户端下 503 若不带 Retry-After，OkHttp 不会 follow-up，正常原样返回
        server.enqueue(MockResponse().setResponseCode(503))
        assertEquals(503, runBlocking { client.proppatch(url("/calendars/todo-x/"), body) }.code)
        assertEquals(4, server.requestCount)
        takeRequest()

        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST))
        assertEquals(CalDavFailure.NETWORK, failureOf { client.proppatch(url("/calendars/todo-x/"), body) }.kind)
        assertEquals(5, server.requestCount)
        takeRequest()
        assertNoMoreRequests()

        // 断开过的路由已被 OkHttp 延后：换端口再验证正常路径仍只发一次
        restart(lenient)
        server.enqueue(MockResponse().setResponseCode(201))
        assertEquals(201, runBlocking { client.mkcalendar(url("/calendars/todo-x/"), body) }.code)
        assertEquals(1, server.requestCount)
        assertEquals("MKCALENDAR", takeRequest().method)
    }

    @Test
    fun `协程取消向上传递，不被包装成 CalDavException`() {
        server.enqueue(MockResponse().setResponseCode(201).setHeadersDelay(1500, TimeUnit.MILLISECONDS))
        val error = assertThrows(CancellationException::class.java) {
            runBlocking { withTimeout(200) { client.mkcalendar(url("/calendars/todo-x/"), body) } }
        }
        assertEquals(1, server.requestCount)
    }
}
