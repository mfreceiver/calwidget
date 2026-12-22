package cn.vectory.calwidget.core.caldav

import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLException
import kotlinx.coroutines.runBlocking
import okhttp3.Credentials
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** 基于 MockWebServer 的 [OkHttpCalDavClient] 行为：Basic 头、同源重定向守卫、方法重放、状态码不抛异常。 */
class OkHttpCalDavClientTest {

    private val username = "mar"
    private val password = "p@ss:word"
    private val basic = Credentials.basic(username, password, Charsets.UTF_8)

    private lateinit var server: MockWebServer
    private lateinit var client: OkHttpCalDavClient

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        client = OkHttpCalDavClient(server.url("/").toString(), username, password)
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun url(path: String) = server.url(path).toString()

    @Test
    fun `资源 PUT 和 DELETE 不隐式重试 503 与 408`() {
        for (method in listOf("PUT", "DELETE")) {
            for (code in listOf(408, 503)) {
                server.enqueue(MockResponse().setResponseCode(code).setHeader("Retry-After", "0").setBody("first"))
                val response = runBlocking {
                    if (method == "PUT") client.put(url("/cal/guard.ics"), "body")
                    else client.delete(url("/cal/guard.ics"))
                }
                assertEquals(code, response.code)
                assertEquals("first", response.body)
                assertEquals(method, server.takeRequest(5, TimeUnit.SECONDS)!!.method)
                assertNull(server.takeRequest(200, TimeUnit.MILLISECONDS))
            }
        }
    }

    @Test
    fun `宽松客户端的资源写仍不隐式重试`() {
        val permissive = OkHttpClient.Builder().retryOnConnectionFailure(true).followRedirects(true).build()
        val guarded = OkHttpCalDavClient(url("/"), username, password, permissive)
        server.enqueue(MockResponse().setResponseCode(503).setHeader("Retry-After", "0"))
        val result = runBlocking { guarded.put(url("/cal/guard.ics"), "body", ifNoneMatchAny = true) }
        assertEquals(503, result.code)
        val request = server.takeRequest(5, TimeUnit.SECONDS)!!
        assertEquals("*", request.getHeader("If-None-Match"))
        assertNull(server.takeRequest(200, TimeUnit.MILLISECONDS))
    }

    @Test
    fun `同源 PROPFIND 预先附带 Basic Authorization 与 Depth 头`() {
        server.enqueue(MockResponse().setResponseCode(207).setBody("<d:multistatus/>"))

        val response = runBlocking { client.propfind(url("/cal/"), depth = 1, body = "<d:propfind/>") }

        val request = server.takeRequest(5, TimeUnit.SECONDS)!!
        assertEquals("PROPFIND", request.method)
        assertEquals("/cal/", request.path)
        assertEquals(basic, request.getHeader("Authorization"))
        assertEquals("1", request.getHeader("Depth"))
        assertEquals("application/xml; charset=utf-8", request.getHeader("Content-Type"))
        assertEquals("<d:propfind/>", request.body.readUtf8())
        assertEquals(207, response.code)
        assertEquals("<d:multistatus/>", response.body)
    }

    @Test
    fun `OPTIONS 与 GET 不带请求体`() {
        server.enqueue(MockResponse().setResponseCode(200).setHeader("DAV", "1, 2, calendar-access"))
        server.enqueue(MockResponse().setResponseCode(200).setBody("BEGIN:VCALENDAR"))

        val options = runBlocking { client.options(url("/")) }
        val get = runBlocking { client.get(url("/cal/a.ics")) }

        assertEquals("1, 2, calendar-access", options.header("DAV"))
        assertEquals("BEGIN:VCALENDAR", get.body)
        val head = server.takeRequest(5, TimeUnit.SECONDS)!!
        val getReq = server.takeRequest(5, TimeUnit.SECONDS)!!
        assertEquals("OPTIONS", head.method)
        assertEquals("GET", getReq.method)
        assertEquals(0L, head.body.size)
        assertEquals(0L, getReq.body.size)
        assertEquals(basic, getReq.getHeader("Authorization"))
    }

    @Test
    fun `无条件 PUT 307 落到其它字面路径时拒绝跟随`() {
        // Round 30 修复轮 2：无条件写入的目标同样是具体的字面资源——307 落到别的成员时，本行的正文会写到未经核对的路径上。
        // 旧断言（跟随到 /cal/real.ics 并解析那边的 ETag）放宽为「无条件可跨路径」，现收紧为与条件写入一致的拒绝
        server.enqueue(MockResponse().setResponseCode(307).setHeader("Location", "/cal/real.ics"))

        val refused = assertThrows(CalDavException::class.java) {
            runBlocking { client.put(url("/cal/new.ics"), "BEGIN:VCALENDAR\r\nEND:VCALENDAR\r\n") }
        }

        assertEquals(CalDavFailure.REDIRECT, refused.kind)
        assertTrue(refused.message!!.startsWith("PUT 的写入被重定向到其它资源"))
        assertEquals(1, server.requestCount)
        val first = server.takeRequest(5, TimeUnit.SECONDS)!!
        assertEquals("PUT", first.method)
        assertEquals("/cal/new.ics", first.path)
        assertEquals("BEGIN:VCALENDAR\r\nEND:VCALENDAR\r\n", first.body.readUtf8())
        assertNull(first.getHeader("If-None-Match"))
        assertEquals(basic, first.getHeader("Authorization"))
    }

    @Test
    fun `字面路径不变的无条件 PUT 307 重放请求体并解析新 ETag`() {
        server.enqueue(MockResponse().setResponseCode(307).setHeader("Location", "/cal/new.ics"))
        server.enqueue(MockResponse().setResponseCode(201).setHeader("ETag", "\"v1\""))

        // 落点与请求是同一字面资源（编码路径 + query 相同）：重放请求体
        val response = runBlocking { client.put(url("/cal/new.ics"), "BEGIN:VCALENDAR\r\nEND:VCALENDAR\r\n") }

        assertEquals(201, response.code)
        assertEquals("v1", response.etag)
        val first = server.takeRequest(5, TimeUnit.SECONDS)!!
        val second = server.takeRequest(5, TimeUnit.SECONDS)!!
        assertEquals("PUT", first.method)
        assertEquals("PUT", second.method)
        assertEquals("/cal/new.ics", first.path)
        assertEquals("/cal/new.ics", second.path)
        assertEquals("BEGIN:VCALENDAR\r\nEND:VCALENDAR\r\n", first.body.readUtf8())
        assertEquals("BEGIN:VCALENDAR\r\nEND:VCALENDAR\r\n", second.body.readUtf8())
        assertNull(first.getHeader("If-None-Match"))
        assertNull(second.getHeader("If-None-Match"))
        assertEquals("text/calendar; charset=utf-8", second.getHeader("Content-Type"))
        assertEquals(basic, first.getHeader("Authorization"))
        assertEquals(basic, second.getHeader("Authorization"))
    }

    @Test
    fun `落到同一成员另一表示（query 不同）的 307 不跟随`() {
        // 路径相同但 query 不同是另一个表示：条件头描述的版本、无条件写入要落的资源都对不上
        server.enqueue(MockResponse().setResponseCode(307).setHeader("Location", "/cal/new.ics?variant=independent"))
        val refused = assertThrows(CalDavException::class.java) {
            runBlocking { client.put(url("/cal/new.ics"), "BEGIN:VCALENDAR\r\nEND:VCALENDAR\r\n", ifNoneMatchAny = true) }
        }
        assertEquals(CalDavFailure.REDIRECT, refused.kind)
        assertEquals(1, server.requestCount)
    }

    @Test
    fun `条件 PUT 的 307 只在字面路径不变时跟随`() {
        // 条件头描述的是某个字面路径上的版本：307 落到别的成员时，条件与目标资源对不上，不能跟随
        server.enqueue(MockResponse().setResponseCode(307).setHeader("Location", "/cal/real.ics"))
        val refused = assertThrows(CalDavException::class.java) {
            runBlocking { client.put(url("/cal/new.ics"), "BEGIN:VCALENDAR\r\nEND:VCALENDAR\r\n", ifNoneMatchAny = true) }
        }
        assertEquals(CalDavFailure.REDIRECT, refused.kind)
        assertTrue(refused.message, refused.message!!.startsWith("PUT 的条件写入被重定向到其它路径"))
        assertEquals(1, server.requestCount)
        assertEquals("*", server.takeRequest(5, TimeUnit.SECONDS)!!.getHeader("If-None-Match"))

        // 字面路径不变的重定向仍可跟随，并保留请求体与条件头
        server.enqueue(MockResponse().setResponseCode(308).setHeader("Location", "/cal/new.ics"))
        server.enqueue(MockResponse().setResponseCode(201).setHeader("ETag", "\"v2\""))
        val response = runBlocking { client.put(url("/cal/new.ics"), "BEGIN:VCALENDAR\r\nEND:VCALENDAR\r\n", ifMatchEtag = "\"v1\"") }
        assertEquals(201, response.code)
        assertEquals("v2", response.etag)
        val first = server.takeRequest(5, TimeUnit.SECONDS)!!
        val second = server.takeRequest(5, TimeUnit.SECONDS)!!
        assertEquals("/cal/new.ics", first.path)
        assertEquals("/cal/new.ics", second.path)
        assertEquals("BEGIN:VCALENDAR\r\nEND:VCALENDAR\r\n", second.body.readUtf8())
        assertEquals("\"v1\"", first.getHeader("If-Match"))
        assertEquals("\"v1\"", second.getHeader("If-Match"))
    }

    @Test
    fun `PUT 301 302 303 一律拒绝`() {
        for (code in listOf(301, 302, 303)) {
            server.enqueue(MockResponse().setResponseCode(code).setHeader("Location", "/cal/moved.ics"))
            val e = assertThrows(CalDavException::class.java) {
                runBlocking { client.put(url("/cal/a.ics"), "BEGIN:VCALENDAR") }
            }
            assertTrue(e.message, e.message!!.startsWith("PUT 不允许跟随 HTTP $code"))
            assertFalse(e.message!!.contains(password))
        }
        assertEquals(3, server.requestCount)
    }

    @Test
    fun `DELETE 仅在 307 308 时重放并保留 If-Match`() {
        server.enqueue(MockResponse().setResponseCode(307).setHeader("Location", "/cal/a.ics"))
        server.enqueue(MockResponse().setResponseCode(204))
        server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", "/cal/real.ics"))

        // 字面路径不变的 307 可以跟随，If-Match 原样保留；落到别的路径的条件 DELETE 见下方用例
        val response = runBlocking { client.delete(url("/cal/a.ics"), ifMatchEtag = "\"old\"") }
        assertEquals(204, response.code)
        val first = server.takeRequest(5, TimeUnit.SECONDS)!!
        val second = server.takeRequest(5, TimeUnit.SECONDS)!!
        assertEquals("DELETE", first.method)
        assertEquals("DELETE", second.method)
        assertEquals("/cal/a.ics", first.path)
        assertEquals("/cal/a.ics", second.path)
        assertEquals("\"old\"", first.getHeader("If-Match"))
        assertEquals("\"old\"", second.getHeader("If-Match"))

        val e = assertThrows(CalDavException::class.java) {
            runBlocking { client.delete(url("/cal/a.ics"), ifMatchEtag = "old") }
        }
        assertTrue(e.message!!.startsWith("DELETE 不允许跟随 HTTP 302"))
        assertEquals("DELETE", server.takeRequest(5, TimeUnit.SECONDS)!!.method)
        assertEquals(3, server.requestCount)
        // 传入弱 ETag 时宁可拒绝，也不退化成无条件 DELETE 或把弱标签升级成强标签（请求根本不发出）
        val weak = assertThrows(IllegalArgumentException::class.java) {
            runBlocking { client.delete(url("/cal/a.ics"), ifMatchEtag = "W/\"old\"") }
        }
        assertTrue(weak.message!!.contains("弱 ETag"))
        assertNull(server.takeRequest(200, TimeUnit.MILLISECONDS))
        assertEquals(3, server.requestCount)
    }

    @Test
    fun `条件 DELETE 的 307 落到其它路径时拒绝跟随`() {
        // If-Match 描述的是 /cal/a.ics 上的版本：跟随到 /cal/real.ics 会按别的资源的版本去删，不能发生
        server.enqueue(MockResponse().setResponseCode(307).setHeader("Location", "/cal/real.ics"))
        server.enqueue(MockResponse().setResponseCode(204))
        val e = assertThrows(CalDavException::class.java) {
            runBlocking { client.delete(url("/cal/a.ics"), ifMatchEtag = "\"old\"") }
        }
        assertEquals(CalDavFailure.REDIRECT, e.kind)
        assertTrue(e.message!!.startsWith("DELETE 的条件写入被重定向到其它路径"))
        assertEquals(1, server.requestCount)
        assertEquals("\"old\"", server.takeRequest(5, TimeUnit.SECONDS)!!.getHeader("If-Match"))
    }

    @Test
    fun `PROPFIND 302 保留方法与请求体重放`() {
        server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", url("/real/")))
        server.enqueue(MockResponse().setResponseCode(207).setBody("<d:multistatus/>"))

        val response = runBlocking { client.propfind(url("/well-known/"), depth = 0, body = "<d:propfind/>") }

        assertEquals(207, response.code)
        val first = server.takeRequest(5, TimeUnit.SECONDS)!!
        val second = server.takeRequest(5, TimeUnit.SECONDS)!!
        assertEquals("PROPFIND", first.method)
        assertEquals("PROPFIND", second.method)
        assertEquals("/well-known/", first.path)
        assertEquals("/real/", second.path)
        assertEquals("<d:propfind/>", second.body.readUtf8())
        assertEquals("0", second.getHeader("Depth"))
        assertEquals("application/xml; charset=utf-8", second.getHeader("Content-Type"))
        assertEquals(basic, second.getHeader("Authorization"))
    }

    @Test
    fun `REPORT 303 保留方法与请求体重放`() {
        server.enqueue(MockResponse().setResponseCode(303).setHeader("Location", "/cal/"))
        server.enqueue(MockResponse().setResponseCode(207).setBody("<d:multistatus/>"))

        val response = runBlocking { client.report(url("/cal-old/"), "<C:calendar-query/>", depth = 1) }

        assertEquals(207, response.code)
        server.takeRequest(5, TimeUnit.SECONDS)!!
        val second = server.takeRequest(5, TimeUnit.SECONDS)!!
        assertEquals("REPORT", second.method)
        assertEquals("/cal/", second.path)
        assertEquals("<C:calendar-query/>", second.body.readUtf8())
        assertEquals("1", second.getHeader("Depth"))
    }

    @Test
    fun `GET 与 OPTIONS 以 GET 跟随任意重定向`() {
        server.enqueue(MockResponse().setResponseCode(301).setHeader("Location", "/a"))
        server.enqueue(MockResponse().setResponseCode(303).setHeader("Location", "/b"))
        server.enqueue(MockResponse().setResponseCode(200).setBody("final"))
        server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", "/opts"))
        server.enqueue(MockResponse().setResponseCode(200))

        val get = runBlocking { client.get(url("/start")) }
        assertEquals("final", get.body)
        val hops = (1..3).map { server.takeRequest(5, TimeUnit.SECONDS)!! }
        assertEquals(listOf("GET", "GET", "GET"), hops.map { it.method })
        assertEquals(listOf("/start", "/a", "/b"), hops.map { it.path })

        assertEquals(200, runBlocking { client.options(url("/start")) }.code)
        val optionsHop = server.takeRequest(5, TimeUnit.SECONDS)!!
        val getHop = server.takeRequest(5, TimeUnit.SECONDS)!!
        assertEquals("OPTIONS", optionsHop.method)
        assertEquals("/start", optionsHop.path)
        assertEquals("GET", getHop.method)
        assertEquals("/opts", getHop.path)
    }

    @Test
    fun `304 305 306 带 Location 不是重定向：通用读与写原样返回状态码，不发第二次请求`() {
        for (code in listOf(304, 305, 306)) {
            for (call in listOf<suspend () -> DavResponse>(
                { client.propfind(url("/cal/"), depth = 1, body = "<d:propfind/>") },
                { client.report(url("/cal/"), "<C:calendar-query/>") },
                { client.put(url("/cal/a.ics"), "BEGIN:VCALENDAR\r\nEND:VCALENDAR\r\n") },
                { client.delete(url("/cal/a.ics")) },
                { client.get(url("/cal/a.ics")) },
                { client.options(url("/cal/")) },
            )) {
                val before = server.requestCount
                server.enqueue(MockResponse().setResponseCode(code).setHeader("Location", url("/elsewhere/")))
                val response = runBlocking { call() }
                assertEquals("HTTP $code 不得被当作重定向跟随", code, response.code)
                assertEquals("HTTP $code 只发一次请求", before + 1, server.requestCount)
                server.takeRequest(5, TimeUnit.SECONDS)!!
                assertNull("HTTP $code 不得产生第二次请求", server.takeRequest(200, TimeUnit.MILLISECONDS))
            }
        }
    }

    @Test
    fun `isRedirect 与 isAnyRedirect 的分界`() {
        for (code in listOf(301, 302, 303, 307, 308)) {
            assertTrue(DavResponse(code, emptyMap(), "").isRedirect)
            assertTrue(DavResponse(code, emptyMap(), "").isAnyRedirect)
        }
        for (code in listOf(300, 304, 305, 306)) {
            assertFalse("HTTP $code 不是手动跟随意义上的重定向", DavResponse(code, emptyMap(), "").isRedirect)
            assertTrue("HTTP $code 仍属 3xx", DavResponse(code, emptyMap(), "").isAnyRedirect)
        }
        for (code in listOf(200, 201, 204, 207, 401, 403, 404, 407, 421, 503)) {
            assertFalse(DavResponse(code, emptyMap(), "").isRedirect)
            assertFalse(DavResponse(code, emptyMap(), "").isAnyRedirect)
        }
    }

    @Test
    fun `跨源 302 被拒绝且第二台服务器收不到任何请求与 Authorization`() {
        val other = MockWebServer()
        other.start()
        try {
            server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", other.url("/steal").toString()))

            val e = assertThrows(CalDavException::class.java) {
                runBlocking { client.propfind(url("/cal/"), depth = 0, body = "<d:propfind/>") }
            }

            assertTrue(e.message, e.message!!.startsWith("跨源/降级重定向被拒绝"))
            assertEquals(0, other.requestCount)
            assertEquals(1, server.requestCount)
            assertEquals(basic, server.takeRequest(5, TimeUnit.SECONDS)!!.getHeader("Authorization"))
        } finally {
            other.shutdown()
        }
    }

    @Test
    fun `凭据绝不发往非同源 URL`() {
        val other = MockWebServer()
        other.start()
        try {
            other.enqueue(MockResponse().setResponseCode(200))

            val response = runBlocking { client.get(other.url("/elsewhere").toString()) }

            assertEquals(200, response.code)
            assertNull(other.takeRequest(5, TimeUnit.SECONDS)!!.getHeader("Authorization"))
        } finally {
            other.shutdown()
        }
    }

    @Test
    fun `https 到 http 降级重定向被拒绝`() {
        SecureMockWebServer.start().use { secure ->
            assertEquals("https", secure.url("/").substringBefore(':'))
            secure.server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", url("/downgrade")))
            val tlsClient = OkHttpCalDavClient(secure.url("/"), username, password, secure.trustingHttpClient())

            val e = assertThrows(CalDavException::class.java) {
                runBlocking { tlsClient.propfind(secure.url("/cal/"), depth = 1, body = "<d:propfind/>") }
            }

            assertTrue(e.message, e.message!!.startsWith("跨源/降级重定向被拒绝"))
            assertEquals(1, secure.server.requestCount)
            assertEquals(0, server.requestCount)
            assertEquals("PROPFIND", secure.server.takeRequest(5, TimeUnit.SECONDS)!!.method)
        }
    }

    @Test
    fun `同源 https 307 正常跟随且仍附带凭据`() {
        SecureMockWebServer.start().use { secure ->
            secure.server.enqueue(MockResponse().setResponseCode(307).setHeader("Location", "/a.ics"))
            secure.server.enqueue(MockResponse().setResponseCode(204))
            val tlsClient = OkHttpCalDavClient(secure.url("/"), username, password, secure.trustingHttpClient())

            val response = runBlocking { tlsClient.put(secure.url("/a.ics"), "BEGIN:VCALENDAR", ifMatchEtag = "e1") }

            assertEquals(204, response.code)
            secure.server.takeRequest(5, TimeUnit.SECONDS)!!
            val second = secure.server.takeRequest(5, TimeUnit.SECONDS)!!
            assertEquals("PUT", second.method)
            assertEquals("/a.ics", second.path)
            assertEquals("\"e1\"", second.getHeader("If-Match"))
            assertEquals(basic, second.getHeader("Authorization"))
        }
    }

    @Test
    fun `TLS 握手失败包装为 CalDavException 并保留 SSL cause`() {
        SecureMockWebServer.start().use { secure ->
            val strictClient = OkHttpCalDavClient(secure.url("/"), username, password)

            val e = assertThrows(CalDavException::class.java) {
                runBlocking { strictClient.propfind(secure.url("/cal/"), depth = 0, body = "<d:propfind/>") }
            }

            assertEquals("网络错误", e.message)
            assertEquals(CalDavFailure.NETWORK, e.kind)
            assertTrue("cause 应为 SSLException，实际 ${e.cause}", e.cause is SSLException)
            assertEquals(0, secure.server.requestCount)
        }
    }

    @Test
    fun `412 等错误状态以 DavResponse 返回而非异常`() {
        server.enqueue(MockResponse().setResponseCode(412))
        server.enqueue(MockResponse().setResponseCode(404))
        server.enqueue(MockResponse().setResponseCode(409))

        val precondition = runBlocking { client.put(url("/cal/a.ics"), "BEGIN:VCALENDAR", ifMatchEtag = "stale") }
        val missing = runBlocking { client.get(url("/cal/missing.ics")) }
        val conflict = runBlocking { client.put(url("/cal/a.ics"), "BEGIN:VCALENDAR") }

        assertEquals(412, precondition.code)
        assertFalse(precondition.isSuccess)
        assertEquals(404, missing.code)
        assertEquals(409, conflict.code)
        assertEquals("\"stale\"", server.takeRequest(5, TimeUnit.SECONDS)!!.getHeader("If-Match"))
        server.takeRequest(5, TimeUnit.SECONDS)!!
        assertNull(server.takeRequest(5, TimeUnit.SECONDS)!!.getHeader("If-Match"))
    }

    @Test
    fun `ETag 头按弱 强两种形式解析`() {
        server.enqueue(MockResponse().setResponseCode(200).setHeader("ETag", "W/\"weak-token\""))
        server.enqueue(MockResponse().setResponseCode(200).setHeader("ETag", "\"strong-token\""))
        server.enqueue(MockResponse().setResponseCode(200))

        val weak = runBlocking { client.get(url("/a")) }
        val strong = runBlocking { client.get(url("/b")) }
        val none = runBlocking { client.get(url("/c")) }

        assertEquals("weak-token", weak.etag)
        assertEquals("W/\"weak-token\"", weak.header("etag"))
        assertEquals("strong-token", strong.etag)
        assertEquals("\"strong-token\"", strong.header("ETag"))
        assertNull(none.etag)
        assertNull(none.header("ETag"))
    }

    @Test
    fun `重定向超过 5 跳抛异常`() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                MockResponse().setResponseCode(302).setHeader("Location", "/loop/${request.path!!.length}")
        }

        val e = assertThrows(CalDavException::class.java) {
            runBlocking { client.propfind(url("/loop"), depth = 0, body = "<d:propfind/>") }
        }

        assertTrue(e.message!!.startsWith("重定向次数过多"))
        assertEquals(OkHttpCalDavClient.MAX_REDIRECTS + 1, server.requestCount)
    }

    @Test
    fun `网络错误包装为 CalDavException`() {
        val dead = MockWebServer()
        dead.start()
        val deadUrl = dead.url("/cal/").toString()
        dead.shutdown()
        val deadClient = OkHttpCalDavClient(deadUrl, username, password)

        val e = assertThrows(CalDavException::class.java) {
            runBlocking { deadClient.propfind(deadUrl, depth = 0, body = "<d:propfind/>") }
        }

        assertEquals("网络错误", e.message)
            assertEquals(CalDavFailure.NETWORK, e.kind)
        assertFalse(e.message!!.contains(password))
    }

    @Test
    fun `originOf 归一化主机大小写与默认端口`() {
        assertEquals("http://example.com:80", OkHttpCalDavClient.originOf("http://Example.COM:80/a/b?c=d"))
        assertEquals("http://example.com:80", OkHttpCalDavClient.originOf("http://example.com"))
        assertEquals("https://example.com:443", OkHttpCalDavClient.originOf("https://example.com"))
        assertEquals("https://example.com:8443", OkHttpCalDavClient.originOf("https://example.com:8443/x"))
        assertNull(OkHttpCalDavClient.originOf("not a url"))
    }

    @Test
    fun `defaultClient 关闭自动重定向并设置 10 30 30 秒超时`() {
        val default = OkHttpCalDavClient.defaultClient()
        assertFalse(default.followRedirects)
        assertFalse(default.followSslRedirects)
        assertEquals(10_000, default.connectTimeoutMillis)
        assertEquals(30_000, default.readTimeoutMillis)
        assertEquals(30_000, default.writeTimeoutMillis)
    }

    @Test
    fun `传入的客户端即使允许自动重定向也会被强制关闭`() {
        // 外部客户端允许自动跨源重定向：必须被本类的同源守卫拦截，第二台服务器收不到任何请求
        val other = MockWebServer()
        other.start()
        try {
            val lax = OkHttpClient.Builder().followRedirects(true).followSslRedirects(true).readTimeout(5, TimeUnit.SECONDS).build()
            val wrapped = OkHttpCalDavClient(url("/"), username, password, lax)
            server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", other.url("/elsewhere")))

            val e = assertThrows(CalDavException::class.java) { runBlocking { wrapped.get(url("/here")) } }
            assertTrue(e.message!!, e.message!!.startsWith("跨源/降级重定向被拒绝"))
            assertEquals(1, server.requestCount)
            assertEquals(0, other.requestCount)
        } finally {
            other.shutdown()
        }
    }

    @Test
    fun `请求体助手生成正确的媒体类型`() {
        assertEquals("application/xml; charset=utf-8", davXmlRequestBody("<a/>").contentType().toString())
        assertEquals("text/calendar; charset=utf-8", davCalendarRequestBody("BEGIN:VCALENDAR").contentType().toString())
        assertEquals("text/calendar; charset=utf-8", davCalendarRequestBody("x", "not a media type").contentType().toString())
        assertEquals("text/plain; charset=utf-8", davCalendarRequestBody("x", "text/plain; charset=utf-8").contentType().toString())
    }
}
