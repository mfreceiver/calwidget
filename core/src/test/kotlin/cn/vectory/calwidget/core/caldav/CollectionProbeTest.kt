package cn.vectory.calwidget.core.caldav

import java.util.concurrent.TimeUnit
import javax.xml.parsers.DocumentBuilderFactory
import kotlinx.coroutines.runBlocking
import okhttp3.Credentials
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.w3c.dom.Document

/**
 * 按（方法、路径、Depth、请求体片段）路由的 Dispatcher；未匹配的请求一律返回 404。
 * 同一匹配条件后注册的规则覆盖先注册的，便于在同一个用例里切换服务端行为。
 */
private class ProbeRouter : Dispatcher() {
    private val rules = mutableListOf<Pair<(RecordedRequest) -> Boolean, () -> MockResponse>>()

    fun on(
        method: String,
        path: String,
        depth: Int? = null,
        bodyContains: String? = null,
        response: () -> MockResponse,
    ) {
        rules += Pair({ request: RecordedRequest ->
            request.method == method && request.path == path &&
                (depth == null || request.getHeader("Depth") == depth.toString()) &&
                (bodyContains == null || request.body.clone().readUtf8().contains(bodyContains))
        }, response)
    }

    override fun dispatch(request: RecordedRequest): MockResponse {
        // 只读副本：匹配规则与用例里的断言都要再读请求体
        val body = request.body.clone().readUtf8()
        val matched = rules.lastOrNull { (matches, _) -> matches(request) }
            ?: return MockResponse().setResponseCode(404).setBody("未匹配的请求：${request.method} ${request.path} Depth=${request.getHeader("Depth")} $body")
        return matched.second()
    }
}

class CollectionProbeTest {
    private lateinit var server: MockWebServer
    private lateinit var router: ProbeRouter
    private val username = "mar"
    private val password = "s3cret-pass"
    private val base get() = server.url("/").toString()
    private val client get() = OkHttpCalDavClient(base, username, password)
    private fun assertMemberSummary(count: Int, tasks: Int?, summary: MemberSummary) {
        assertEquals(count, summary.memberCount)
        assertEquals(tasks, summary.taskCount)
        assertNotNull(summary.self)
    }

    private val probe get() = DefaultCollectionProbe(client)

    private val calType = "<d:resourcetype><d:collection/><c:calendar/></d:resourcetype>"

    private fun comps(vararg names: String) =
        "<c:supported-calendar-component-set>${names.joinToString("") { "<c:comp name=\"$it\"/>" }}</c:supported-calendar-component-set>"

    private fun privileges(vararg names: String) =
        "<d:current-user-privilege-set><d:privilege>${names.joinToString("") { "<d:$it/>" }}</d:privilege></d:current-user-privilege-set>"

    /** 一部分属性 200、另一部分（[failed]）按 [status] 失败的 `D:response`。 */
    private fun partial(href: String, status: String, failed: String, vararg ok: String) =
        """<d:response><d:href>$href</d:href>
  <d:propstat><d:prop>${ok.joinToString("")}</d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat>
  <d:propstat><d:prop>$failed</d:prop><d:status>HTTP/1.1 $status</d:status></d:propstat>
</d:response>"""

    /** 发现链：well-known 直达 principal，principal 声明唯一家目录 [/calendars/]。 */
    private fun stubHome(homeChildren: String = "", selfPrivileges: String = privileges("bind", "unbind")) {
        router.on("PROPFIND", "/.well-known/caldav", depth = 0) {
            mockXml(body = davMultistatus(davResponse("/.well-known/caldav/", "<d:current-user-principal><d:href>/principals/mar/</d:href></d:current-user-principal>")))
        }
        router.on("PROPFIND", "/principals/mar/", depth = 0, bodyContains = "calendar-home-set") {
            mockXml(body = davMultistatus(davResponse("/principals/mar/", "<c:calendar-home-set><d:href>/calendars/</d:href></c:calendar-home-set>")))
        }
        router.on("PROPFIND", "/calendars/", depth = 1) {
            mockXml(body = davMultistatus(davResponse("/calendars/", "<d:resourcetype><d:collection/></d:resourcetype>", selfPrivileges) + homeChildren))
        }
    }

    private fun dav(code: Int, body: String, finalUrl: String? = base + "calendars/todo-x/") = DavResponse(code, emptyMap(), body, finalUrl)

    private fun parseXml(body: String): Document =
        DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }.newDocumentBuilder().parse(body.byteInputStream())

    @Before
    fun setUp() {
        router = ProbeRouter()
        server = MockWebServer().apply { dispatcher = router }
        server.start()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun recordedRequests(): List<RecordedRequest> =
        generateSequence { server.takeRequest(200, TimeUnit.MILLISECONDS) }.toList()

    /** 关闭当前 MockWebServer 并换一个新端口（用于隔离同一用例内多套路由）。 */
    private fun restart() {
        server.shutdown()
        setUp()
    }

    private fun calDavFailure(block: suspend () -> Unit): CalDavException {
        try {
            runBlocking { block() }
        } catch (e: CalDavException) {
            return e
        }
        throw AssertionError("预期 CalDavException，实际正常返回")
    }

    // ---- verifyHome ----

    @Test
    fun `空家目录有效：childHrefs 为空集，canBind 按 bind 权限判定`() = runBlocking {
        stubHome()

        val home = probe.verifyHome()

        assertEquals(base + "calendars/", home.url)
        assertEquals(emptySet<String>(), home.childHrefs)
        assertEquals(true, home.canBind)
        val requests = recordedRequests()
        assertEquals(listOf("/.well-known/caldav", "/principals/mar/", "/calendars/"), requests.map { it.path })
        assertEquals(listOf("0", "0", "1"), requests.map { it.getHeader("Depth") })
        assertTrue(requests.all { it.getHeader("Authorization") == Credentials.basic(username, password) })
        val listing = requests[2].body.readUtf8()
        listOf("resourcetype", "displayname", "current-user-privilege-set").forEach {
            assertTrue("家目录列表请求体缺少 $it", listing.contains("<d:$it/>"))
        }
        assertFalse("家目录列表不应请求日历专属属性", listing.contains("supported-calendar-component-set"))
    }

    @Test
    fun `家目录含子集合时逐个列出，自身不计入`() = runBlocking {
        stubHome(homeChildren = davCalendar("/calendars/work/", displayName = "工作") + davCollection("/calendars/todo-abc/", "待办"))

        val home = probe.verifyHome()

        assertEquals(setOf("/calendars/work/", "/calendars/todo-abc/"), home.childHrefs)
        assertEquals(true, home.canBind)
    }

    @Test
    fun `canBind 在权限未知时为 null，明确禁止 bind 时为 false`() = runBlocking {
        suspend fun canBind(selfPrivileges: String): Boolean? {
            restart()
            stubHome(selfPrivileges = selfPrivileges)
            return probe.verifyHome().canBind
        }
        // 权限属性缺失或全部失败：未知
        assertNull(canBind(""))
        assertNull(canBind(partial("/calendars/", "403 Forbidden", "<d:current-user-privilege-set/>", "<d:resourcetype><d:collection/></d:resourcetype>")))
        // 明确没有 bind：false（unbind 单独授予也不能创建）
        assertEquals(false, canBind("<d:current-user-privilege-set/>"))
        assertEquals(false, canBind(privileges("read")))
        assertEquals(false, canBind(privileges("read", "unbind")))
        assertEquals(false, canBind(privileges("unbind")))
        // 授予 bind 即可创建（删除另行由 unbind 决定）
        assertEquals(true, canBind(privileges("bind")))
        assertEquals(true, canBind(privileges("bind", "unbind")))
        assertEquals(true, canBind(privileges("write")))
        assertEquals(true, canBind(privileges("all")))
    }

    @Test
    fun `expectedHomeUrl 支持绝对地址与同源路径，不一致时抛 PROTOCOL`() = runBlocking {
        stubHome()
        assertEquals(base + "calendars/", probe.verifyHome(base + "calendars/").url)
        assertEquals(base + "calendars/", probe.verifyHome("/calendars").url)
        assertEquals(base + "calendars/", probe.verifyHome("").url)
        recordedRequests()

        val mismatch = calDavFailure { probe.verifyHome("/other/") }
        assertEquals(CalDavFailure.PROTOCOL, mismatch.kind)
        assertTrue(mismatch.message!!.contains("不一致"))

        // 账户记录的家目录与当前服务器不同源：不是参数错误，而是无法验证（协议错误），且不发任何请求
        val before = server.requestCount
        val crossOrigin = calDavFailure { probe.verifyHome("https://evil.example/calendars/") }
        assertEquals(CalDavFailure.PROTOCOL, crossOrigin.kind)
        assertEquals(before, server.requestCount)
    }

    @Test
    fun `principal 错误：well-known 401 不得解析为空家目录，HTTP 状态以 CollectionHttpException 保留`() = runBlocking {
        router.on("PROPFIND", "/.well-known/caldav", depth = 0) { MockResponse().setResponseCode(401) }

        val error = assertThrows(CollectionHttpException::class.java) { runBlocking { probe.verifyHome() } }

        assertEquals(401, error.response.code)
        assertEquals("HTTP 401", error.message)
        assertEquals(1, server.requestCount)
    }

    @Test
    fun `principal 拒绝读取 home-set 时上抛，403 以 CollectionHttpException 保留`() = runBlocking {
        router.on("PROPFIND", "/.well-known/caldav", depth = 0) {
            mockXml(body = davMultistatus(davResponse("/.well-known/caldav/", "<d:current-user-principal><d:href>/principals/mar/</d:href></d:current-user-principal>")))
        }
        router.on("PROPFIND", "/principals/mar/", depth = 0, bodyContains = "calendar-home-set") { MockResponse().setResponseCode(403) }

        val error = assertThrows(CollectionHttpException::class.java) { runBlocking { probe.verifyHome() } }

        assertEquals(403, error.response.code)
        assertEquals("HTTP 403", error.message)
        assertEquals(2, server.requestCount)
    }

    @Test
    fun `多个 well-known 候选的失败里保留最有解释力的一个：后续候选的 404 不得覆盖先前的 403`() = runBlocking {
        // 服务器地址带路径：先试 /dav/.well-known/caldav（403），再试站点根 /.well-known/caldav（404）
        val pathProbe = DefaultCollectionProbe(OkHttpCalDavClient(server.url("/dav/").toString(), username, password))
        router.on("PROPFIND", "/dav/.well-known/caldav", depth = 0) { MockResponse().setResponseCode(403) }
        router.on("PROPFIND", "/.well-known/caldav", depth = 0) { MockResponse().setResponseCode(404) }

        val error = assertThrows(CollectionHttpException::class.java) { runBlocking { pathProbe.verifyHome() } }

        assertEquals(403, error.response.code)
        assertEquals(listOf("/dav/.well-known/caldav", "/.well-known/caldav"), recordedRequests().map { it.path })
    }

    @Test
    fun `家目录 Depth 1 列表的 401 403 507 以 CollectionHttpException 原样保留，上层可区分`() = runBlocking {
        for (code in listOf(401, 403, 507)) {
            stubHome()
            router.on("PROPFIND", "/calendars/", depth = 1) { MockResponse().setResponseCode(code).setBody("server detail $code") }
            val error = assertThrows("HTTP $code 应以 CollectionHttpException 上抛", CollectionHttpException::class.java) { runBlocking { probe.verifyHome() } }
            assertEquals(code, error.response.code)
            assertEquals("server detail $code", error.response.body)
            recordedRequests()
        }
    }

    @Test
    fun `异源：服务器把发现链重定向到其他源时抛 REDIRECT，不跟随`() = runBlocking {
        router.on("PROPFIND", "/.well-known/caldav", depth = 0) {
            MockResponse().setResponseCode(302).setHeader("Location", "https://evil.example/principals/mar/")
        }

        val failure = calDavFailure { probe.verifyHome() }

        assertEquals(CalDavFailure.REDIRECT, failure.kind)
        assertFalse(failure.message!!.contains("s3cret"))
        assertEquals(1, server.requestCount)
    }

    @Test
    fun `异源：principal 声明跨源家目录时不得采信`() = runBlocking {
        router.on("PROPFIND", "/.well-known/caldav", depth = 0) {
            mockXml(body = davMultistatus(davResponse("/.well-known/caldav/", "<d:current-user-principal><d:href>/principals/mar/</d:href></d:current-user-principal>")))
        }
        router.on("PROPFIND", "/principals/mar/", depth = 0, bodyContains = "calendar-home-set") {
            mockXml(body = davMultistatus(davResponse("/principals/mar/", "<c:calendar-home-set><d:href>https://evil.example/calendars/</d:href></c:calendar-home-set>")))
        }

        val failure = calDavFailure { probe.verifyHome() }

        assertEquals(CalDavFailure.PROTOCOL, failure.kind)
        assertEquals(2, server.requestCount)
    }

    @Test
    fun `单集合回退：服务器地址自身是日历集合不构成可验证的家目录`() = runBlocking {
        router.on("PROPFIND", "/.well-known/caldav", depth = 0) { MockResponse().setResponseCode(404) }
        router.on("PROPFIND", "/", depth = 1) { mockXml(body = davMultistatus(davCalendar("/"))) }

        // well-known 的 404 原样保留为 CollectionHttpException（P2-2），不会退化成「忽略失败条目」
        val error = assertThrows(CollectionHttpException::class.java) { runBlocking { probe.verifyHome() } }

        assertEquals(404, error.response.code)
        // 只探测 well-known 候选（服务器地址已在站点根，两个候选合一），绝不把根地址当作家目录、绝不发 Depth 1 回退
        assertEquals(listOf("/.well-known/caldav"), recordedRequests().map { it.path })
    }

    @Test
    fun `多个家目录时不猜测，抛 PROTOCOL`() = runBlocking {
        router.on("PROPFIND", "/.well-known/caldav", depth = 0) {
            mockXml(body = davMultistatus(davResponse("/.well-known/caldav/", "<d:current-user-principal><d:href>/principals/mar/</d:href></d:current-user-principal>")))
        }
        router.on("PROPFIND", "/principals/mar/", depth = 0, bodyContains = "calendar-home-set") {
            mockXml(body = davMultistatus(davResponse("/principals/mar/", "<c:calendar-home-set><d:href>/calendars/</d:href><d:href>/calendars-2/</d:href></c:calendar-home-set>")))
        }

        val failure = calDavFailure { probe.verifyHome() }

        assertEquals(CalDavFailure.PROTOCOL, failure.kind)
        assertTrue(failure.message!!.contains("2"))
        assertEquals(2, server.requestCount)
    }

    @Test
    fun `Depth 1 不完整不得解析为空：成员级失败、缺自身、非 207、畸形 XML`() = runBlocking<Unit> {
        stubHome(homeChildren = """<d:response><d:href>/calendars/hidden/</d:href><d:status>HTTP/1.1 403 Forbidden</d:status></d:response>""")
        val memberFailure = calDavFailure { probe.verifyHome() }
        assertEquals(CalDavFailure.PROTOCOL, memberFailure.kind)
        assertTrue(memberFailure.message!!.contains("不完整"))
        recordedRequests()

        router.on("PROPFIND", "/calendars/", depth = 1) { mockXml(body = davMultistatus(davCollection("/calendars/other/"))) }
        val missingSelf = calDavFailure { probe.verifyHome() }
        assertEquals(CalDavFailure.PROTOCOL, missingSelf.kind)
        assertTrue(missingSelf.message!!.contains("自身"))
        recordedRequests()

        router.on("PROPFIND", "/.well-known/caldav", depth = 0) {
            mockXml(body = davMultistatus(davResponse("/.well-known/caldav/", "<d:current-user-principal><d:href>/principals/mar/</d:href></d:current-user-principal>")))
        }
        router.on("PROPFIND", "/principals/mar/", depth = 0, bodyContains = "calendar-home-set") {
            mockXml(body = davMultistatus(davResponse("/principals/mar/", "<c:calendar-home-set><d:href>/calendars/</d:href></c:calendar-home-set>")))
        }
        router.on("PROPFIND", "/calendars/", depth = 1) { MockResponse().setResponseCode(200).setBody("<html>login</html>") }
        val notMultistatus = calDavFailure { probe.verifyHome() }
        assertEquals(CalDavFailure.PROTOCOL, notMultistatus.kind)
        recordedRequests()

        // HTTP 200 即使携带合法 multistatus 正文也不算完整的 Depth 1 列表
        router.on("PROPFIND", "/calendars/", depth = 1) { mockXml(status = 200, body = davMultistatus(davCollection("/calendars/"))) }
        val not207 = calDavFailure { probe.verifyHome() }
        assertEquals(CalDavFailure.PROTOCOL, not207.kind)
        assertTrue(not207.message!!.contains("不完整"))
        recordedRequests()

        router.on("PROPFIND", "/calendars/", depth = 1) { MockResponse().setResponseCode(207).setBody("<d:multistatus xmlns:d=\"DAV:\"><d:response>") }
        val malformed = calDavFailure { probe.verifyHome() }
        assertEquals(CalDavFailure.PROTOCOL, malformed.kind)
        recordedRequests()

        // 非成功 HTTP 状态（503）以 CollectionHttpException 保留，上层可区分 401 / 403 / 507
        router.on("PROPFIND", "/calendars/", depth = 1) { MockResponse().setResponseCode(503) }
        val unavailable = assertThrows(CollectionHttpException::class.java) { runBlocking { probe.verifyHome() } }
        assertEquals(503, unavailable.response.code)
        recordedRequests()
    }

    @Test
    fun `verifyHome 严格列表：仅自身 href、重复成员、非直属成员一律 PROTOCOL`() = runBlocking<Unit> {
        // 只有自身 href、没有任何 propstat：不能证明目录为空
        stubHome(homeChildren = "")
        router.on("PROPFIND", "/calendars/", depth = 1) { mockXml(body = davMultistatus("<d:response><d:href>/calendars/</d:href></d:response>")) }
        val selfOnly = calDavFailure { probe.verifyHome() }
        assertEquals(CalDavFailure.PROTOCOL, selfOnly.kind)
        assertTrue(selfOnly.message!!.contains("不完整"))
        recordedRequests()

        // 同一成员出现两次：列表可能被截断或拼接，拒绝
        stubHome(homeChildren = davCollection("/calendars/a/") + davCollection("/calendars/a/"))
        val duplicated = calDavFailure { probe.verifyHome() }
        assertEquals(CalDavFailure.PROTOCOL, duplicated.kind)
        assertTrue(duplicated.message!!.contains("不完整"))
        recordedRequests()

        // 孙级路径不是家目录的直接子项
        stubHome(homeChildren = davCollection("/calendars/a/b/"))
        val grandchild = calDavFailure { probe.verifyHome() }
        assertEquals(CalDavFailure.PROTOCOL, grandchild.kind)
        assertTrue(grandchild.message!!.contains("非直属"))
        recordedRequests()

        // 合法直接子项 + 家目录自身以成员身份再次出现（重复自身）也拒绝
        stubHome(homeChildren = davCollection("/calendars/") + davCollection("/calendars/a/"))
        val selfTwice = calDavFailure { probe.verifyHome() }
        assertEquals(CalDavFailure.PROTOCOL, selfTwice.kind)
        recordedRequests()

        // 同源 302 到同路径但带 query：正文列的是 /calendars/?view=filtered 的内容，不能当作完整家目录
        router.on("PROPFIND", "/calendars/", depth = 1) { MockResponse().setResponseCode(302).setHeader("Location", "/calendars/?view=filtered") }
        router.on("PROPFIND", "/calendars/?view=filtered", depth = 1) { mockXml(body = davMultistatus(davResponse("/calendars/", "<d:resourcetype><d:collection/></d:resourcetype>", privileges("bind", "unbind")))) }
        val filtered = calDavFailure { probe.verifyHome() }
        assertEquals(CalDavFailure.PROTOCOL, filtered.kind)
        assertTrue(filtered.message!!.contains("不是请求目标本身"))
        assertEquals(listOf("/.well-known/caldav", "/principals/mar/", "/calendars/", "/calendars/?view=filtered"), recordedRequests().map { it.path })
    }

    @Test
    fun `verifyHome：合法与异源 home href 混列时不得判成唯一，且不再发家目录请求`() = runBlocking<Unit> {
        router.on("PROPFIND", "/.well-known/caldav", depth = 0) {
            mockXml(body = davMultistatus(davResponse("/.well-known/caldav/", "<d:current-user-principal><d:href>/principals/mar/</d:href></d:current-user-principal>")))
        }
        router.on("PROPFIND", "/principals/mar/", depth = 0, bodyContains = "calendar-home-set") {
            mockXml(
                body = davMultistatus(
                    davResponse(
                        "/principals/mar/",
                        "<c:calendar-home-set><d:href>/calendars/</d:href><d:href>https://evil.example/calendars/</d:href></c:calendar-home-set>",
                    ),
                ),
            )
        }
        val mixed = calDavFailure { probe.verifyHome() }
        assertEquals(CalDavFailure.PROTOCOL, mixed.kind)
        assertTrue(mixed.message!!.contains("无法在当前服务器下验证"))
        assertEquals(listOf("/.well-known/caldav", "/principals/mar/"), recordedRequests().map { it.path })
    }

    @Test
    fun `verifyHome：服务器声明的 home-set href 含空白、点段、反斜杠或编码分隔符时不得采信`() = runBlocking<Unit> {
        for (href in listOf("/calendars/ ", "/calendars/.\t./", "/calendars/../calendars/", "/calendars/%2Fx/", "/calendars\\x/")) {
            router.on("PROPFIND", "/.well-known/caldav", depth = 0) {
                mockXml(body = davMultistatus(davResponse("/.well-known/caldav/", "<d:current-user-principal><d:href>/principals/mar/</d:href></d:current-user-principal>")))
            }
            router.on("PROPFIND", "/principals/mar/", depth = 0, bodyContains = "calendar-home-set") {
                mockXml(body = davMultistatus(davResponse("/principals/mar/", "<c:calendar-home-set><d:href>$href</d:href></c:calendar-home-set>")))
            }
            val failure = calDavFailure { probe.verifyHome() }
            assertEquals("'$href'", CalDavFailure.PROTOCOL, failure.kind)
            assertTrue("'$href'", failure.message!!.contains("无法在当前服务器下验证"))
            assertEquals("'$href'", listOf("/.well-known/caldav", "/principals/mar/"), recordedRequests().map { it.path })
        }
    }

    // ---- capabilities ----

    @Test
    fun `OPTIONS 读取 DAV 与 Allow 头，缺失为 false 或 null`() = runBlocking {
        router.on("OPTIONS", "/calendars/") {
            MockResponse().setResponseCode(200)
                .setHeader("DAV", "1, 2, 3, calendar-access, extended-mkcol")
                .setHeader("Allow", "options, PROPFIND, MKCOL, MKCALENDAR")
        }
        val caps = probe.capabilities(base + "calendars/")
        assertTrue(caps.calendarAccess)
        assertTrue(caps.extendedMkcol)
        assertEquals(setOf("OPTIONS", "PROPFIND", "MKCOL", "MKCALENDAR"), caps.allow)
        val request = recordedRequests().single()
        assertEquals("OPTIONS", request.method)
        assertEquals(0L, request.bodySize)
        assertNull(request.getHeader("Depth"))

        router.on("OPTIONS", "/calendars/", response = { MockResponse().setResponseCode(200).setHeader("DAV", "1, 2, calendar-access") })
        val noMkcol = probe.capabilities(base + "calendars/")
        assertTrue(noMkcol.calendarAccess)
        assertFalse(noMkcol.extendedMkcol)
        assertNull(noMkcol.allow)

        router.on("OPTIONS", "/calendars/", response = { MockResponse().setResponseCode(200) })
        val bare = probe.capabilities(base + "calendars/")
        assertFalse(bare.calendarAccess)
        assertFalse(bare.extendedMkcol)
        assertNull(bare.allow)

        router.on("OPTIONS", "/calendars/", response = { MockResponse().setResponseCode(405) })
        val error = assertThrows(CollectionHttpException::class.java) { runBlocking { probe.capabilities(base + "calendars/") } }
        assertEquals(405, error.response.code)
        assertEquals("HTTP 405", error.message)
    }

    // ---- slug / href ----

    @Test
    fun `slug 为 todo- 前缀的 32 位小写十六进制，每次不同`() {
        val first = probe.newSlug()
        val second = probe.newSlug()
        assertTrue(first, Regex("todo-[0-9a-f]{32}").matches(first))
        assertTrue(second, Regex("todo-[0-9a-f]{32}").matches(second))
        assertNotEquals(first, second)
        assertEquals("/calendars/$first/", probe.childHref(base + "calendars/", first))
        assertEquals("/calendars/$first/", probe.childHref(base + "calendars", first))
    }

    @Test
    fun `childHref 拒绝点段、编码分隔符、斜杠、query、user-info`() {
        assertEquals("/dav/calendars/x/", probe.childHref(server.url("/dav/calendars/").toString(), "x"))
        listOf("..", ".", "a/b", "%2F", "a%2Fb", "x?y", "x#y", "x@y", "", " todo", "todo ", "../x", "x\\y").forEach { slug ->
            assertThrows("slug 应被拒绝：'$slug'", IllegalArgumentException::class.java) { probe.childHref(base + "calendars/", slug) }
        }
        assertThrows(IllegalArgumentException::class.java) { probe.childHref("https://evil.example/calendars/", "x") }
        assertThrows(IllegalArgumentException::class.java) { probe.childHref(base + "calendars/?x=1", "x") }
        assertThrows(IllegalArgumentException::class.java) { probe.childHref(base + "calendars/#f", "x") }
        assertThrows(IllegalArgumentException::class.java) { probe.childHref("https://mar:pw@localhost/calendars/", "x") }
    }

    @Test
    fun `childHref 在解析前拒绝家目录地址里的反斜杠、点段、编码点段、编码分隔符、用户信息、查询与片段`() {
        val host = server.url("/").let { "${it.scheme}://${it.host}:${it.port}" }
        val rejected = listOf(
            "$host/calendars/../calendars/",
            "$host/calendars/./",
            "$host/calendars/..",
            "$host/calendars\\x/",
            "$host/calendars/%2E%2E/",
            "$host/calendars/%2e/",
            "$host/calendars%2Fx/",
            "$host/calendars/%2Fx/",
            "$host/calendars/%5Cx/",
            "https://mar:pw@$host/calendars/",
            "https://@$host/calendars/",
            "$host/calendars/?x=1",
            "$host/calendars/#f",
        )
        rejected.forEach { home ->
            assertThrows("家目录地址应被拒绝：'$home'", IllegalArgumentException::class.java) { probe.childHref(home, "x") }
        }
        // 路径段里的 @（服务器常用邮箱作路径段；HttpUrl 保留其百分号编码）与百分号编码的非 ASCII 段是合法的
        assertEquals("/dav/mar%40example.com/calendars/x/", probe.childHref("$host/dav/mar%40example.com/calendars/", "x"))
        assertEquals("/dav/%E5%B7%A5%E4%BD%9C/calendars/x/", probe.childHref("$host/dav/%E5%B7%A5%E4%BD%9C/calendars/", "x"))
        assertEquals("/dav/mar@example.com/calendars/x/", probe.childHref("$host/dav/mar@example.com/calendars/", "x"))
    }

    @Test
    fun `路径预检先拒绝会被解析器静默剔除的字符：空白、制表、换行与控制符`() {
        val host = server.url("/").let { "${it.scheme}://${it.host}:${it.port}" }
        // HttpUrl 会剔除首尾空白与控制符、把 ".\t." 折叠成点段：这些都得在解析前拒绝
        val rejectedHomes = listOf("$host/calendars/\t", "$host/calendars/ ", "$host/calendars/\n", " $host/calendars/", "$host/calendars/.\t./", "$host/calendars/\u0000/")
        rejectedHomes.forEach { home ->
            assertThrows("家目录地址应被拒绝：'$home'", IllegalArgumentException::class.java) { probe.childHref(home, "x") }
        }
        val rejectedHrefs = listOf("/calendars/x\t/", "/calendars/x /", "/calendars/\n/", "/calendars/\u007F/", "/calendars/.\t./", "/calendars/\u0001/")
        rejectedHrefs.forEach { href ->
            assertThrows("href 应被拒绝：'$href'", IllegalArgumentException::class.java) { probe.absoluteUrl("$host/calendars/", href) }
        }
        // 账户记录的家目录带尾随制表符：不是参数错误，而是无法在当前服务器下解析（PROTOCOL），且不发请求
        val before = server.requestCount
        val recorded = calDavFailure { probe.verifyHome("$host/calendars/\t") }
        assertEquals(CalDavFailure.PROTOCOL, recorded.kind)
        assertEquals(before, server.requestCount)
    }

    @Test
    fun `absoluteUrl 只接受同源、家目录下的绝对路径 href`() {
        val home = base + "calendars/"
        assertEquals(base + "calendars/todo-x/", probe.absoluteUrl(home, "/calendars/todo-x/"))
        assertEquals(base + "calendars/%E5%B7%A5%E4%BD%9C/", probe.absoluteUrl(home, "/calendars/%E5%B7%A5%E4%BD%9C/"))
        assertEquals(base + "calendars/%E5%B7%A5%E4%BD%9C/", probe.absoluteUrl(home, "/calendars/工作/"))
        // 缺少尾斜杠的集合 href 规范化为含尾斜杠
        assertEquals(base + "calendars/todo-x/", probe.absoluteUrl(home, "/calendars/todo-x"))
        listOf(
            "calendars/todo-x/",
            "../calendars/todo-x/",
            "//evil.example/calendars/todo-x/",
            "https://evil.example/calendars/todo-x/",
            "/calendars/todo-x/?a=1",
            "/calendars/todo-x/#f",
            "/outside/todo-x/",
            "/calendars/%2Ftodo-x/",
            "/",
        ).forEach { href ->
            assertThrows("href 应被拒绝：'$href'", IllegalArgumentException::class.java) { probe.absoluteUrl(home, href) }
        }
        assertThrows(IllegalArgumentException::class.java) { probe.absoluteUrl("https://evil.example/calendars/", "/calendars/todo-x/") }
        assertThrows(IllegalArgumentException::class.java) { probe.absoluteUrl(base + "calendars/?x=1", "/calendars/todo-x/") }
    }

    // ---- 名称与请求体 ----

    @Test
    fun `名称规范化：去首尾空白，按 Unicode 码点计数，拒绝控制符与非法 XML 字符`() {
        assertEquals("工作", probe.normalizeName("  工作\t"))
        // 明确测试预期：首尾的空格、制表符、换行、回车、不换行空格都被 trim 移除
        assertEquals("工作", probe.normalizeName("\t 工作 \n"))
        assertEquals("工作", probe.normalizeName("\r\n工作\u00A0"))
        assertEquals("a", probe.normalizeName("a"))
        val cjk64 = "字".repeat(64)
        assertEquals(cjk64, probe.normalizeName(cjk64))
        assertThrows(IllegalArgumentException::class.java) { probe.normalizeName("字".repeat(65)) }
        // emoji 在 UTF-16 中占 2 个 char，但只有 1 个码点
        val emoji64 = "😀".repeat(64)
        assertEquals(128, emoji64.length)
        assertEquals(emoji64, probe.normalizeName(emoji64))
        assertThrows(IllegalArgumentException::class.java) { probe.normalizeName("😀".repeat(65)) }
        val family = "👨‍👩‍👧"
        assertEquals(family, probe.normalizeName(family))
        assertEquals(5, family.codePointCount(0, family.length))
        assertThrows(IllegalArgumentException::class.java) { probe.normalizeName(family.repeat(13) + "a") }
        assertEquals(family.repeat(12) + "ab", probe.normalizeName(family.repeat(12) + "ab"))
        listOf("", "   ", "a\u0000b", "a\u0001b", "a\u000Bb", "a\u001Fb", "a\u007Fb", "a\u0085b", "a\u009Fb", "a\tb", "a\nb", "\uD800", "a\uFFFEb", "a\uFFFFb").forEach { name ->
            assertThrows("名称应被拒绝：${name.map { it.code.toString(16) }}", IllegalArgumentException::class.java) { probe.normalizeName(name) }
        }
        assertEquals("a\u00A0b", probe.normalizeName("a\u00A0b"))
        // U+FFFD 在 XML 1.0 Char 范围内（#xE000-#xFFFD），是合法字符
        assertEquals("a\uFFFD\uFFFDb", probe.normalizeName("a\uFFFD\uFFFDb"))
        assertEquals("a\uE000b", probe.normalizeName("a\uE000b"))
        assertEquals("😀".repeat(64), probe.normalizeName("  " + "😀".repeat(64) + "  "))
    }

    @Test
    fun `mkcalendarBody 只声明 VTODO 组件集，displayname 正确转义`() {
        val body = probe.mkcalendarBody("  工作 & <计划> \"一\" '二'  ")
        assertEquals("<?xml version=\"1.0\" encoding=\"utf-8\"?><c:mkcalendar xmlns:c=\"urn:ietf:params:xml:ns:caldav\" xmlns:d=\"DAV:\"><d:set><d:prop><d:displayname>工作 &amp; &lt;计划&gt; &quot;一&quot; &apos;二&apos;</d:displayname><c:supported-calendar-component-set><c:comp name=\"VTODO\"/></c:supported-calendar-component-set></d:prop></d:set></c:mkcalendar>", body)
        val doc = parseXml(body)
        val root = doc.documentElement
        assertEquals("urn:ietf:params:xml:ns:caldav", root.namespaceURI)
        assertEquals("mkcalendar", root.localName)
        assertEquals(1, doc.getElementsByTagNameNS("DAV:", "displayname").length)
        assertEquals(0, doc.getElementsByTagNameNS("DAV:", "resourcetype").length)
        val comps = doc.getElementsByTagNameNS("urn:ietf:params:xml:ns:caldav", "comp")
        assertEquals(1, comps.length)
        assertEquals("VTODO", comps.item(0).attributes.getNamedItem("name").nodeValue)
    }

    @Test
    fun `mkcolBody 声明 collection 与 calendar 资源类型，组件集仅 VTODO`() {
        val body = probe.mkcolBody("待办")
        assertEquals("<?xml version=\"1.0\" encoding=\"utf-8\"?><d:mkcol xmlns:d=\"DAV:\" xmlns:c=\"urn:ietf:params:xml:ns:caldav\"><d:set><d:prop><d:resourcetype><d:collection/><c:calendar/></d:resourcetype><d:displayname>待办</d:displayname><c:supported-calendar-component-set><c:comp name=\"VTODO\"/></c:supported-calendar-component-set></d:prop></d:set></d:mkcol>", body)
        val doc = parseXml(body)
        assertEquals("DAV:", doc.documentElement.namespaceURI)
        assertEquals("mkcol", doc.documentElement.localName)
        assertEquals(1, doc.getElementsByTagNameNS("DAV:", "collection").length)
        assertEquals(1, doc.getElementsByTagNameNS("urn:ietf:params:xml:ns:caldav", "calendar").length)
        val comps = doc.getElementsByTagNameNS("urn:ietf:params:xml:ns:caldav", "comp")
        assertEquals(1, comps.length)
        assertEquals("VTODO", comps.item(0).attributes.getNamedItem("name").nodeValue)
        assertEquals("待办", doc.getElementsByTagNameNS("DAV:", "displayname").item(0).textContent)
    }

    @Test
    fun `proppatchBody 仅更新 displayname`() {
        val body = probe.proppatchBody("新名字")
        assertEquals("<?xml version=\"1.0\" encoding=\"utf-8\"?><d:propertyupdate xmlns:d=\"DAV:\"><d:set><d:prop><d:displayname>新名字</d:displayname></d:prop></d:set></d:propertyupdate>", body)
        val doc = parseXml(body)
        assertEquals("DAV:", doc.documentElement.namespaceURI)
        assertEquals("propertyupdate", doc.documentElement.localName)
        assertEquals(1, doc.getElementsByTagNameNS("DAV:", "displayname").length)
        assertEquals(0, doc.getElementsByTagNameNS("urn:ietf:params:xml:ns:caldav", "*").length)
        assertEquals(0, doc.getElementsByTagNameNS("DAV:", "remove").length)
        assertEquals(0, doc.getElementsByTagNameNS("DAV:", "resourcetype").length)
        assertThrows(IllegalArgumentException::class.java) { probe.proppatchBody("") }
    }

    // ---- parseEvidence ----

    private val target = "/calendars/todo-x/"
    private val full get() = dav(207, davMultistatus(davResponse(target, calType, "<d:displayname>待办</d:displayname>", comps("VTODO"), privileges("bind", "unbind"), "<d:getetag>\"etag-1\"</d:getetag>", "<d:supported-report-set><d:report><d:sync-collection/></d:report></d:supported-report-set>")))

    @Test
    fun `parseEvidence：组件集恰为 VTODO 即 ONLY`() {
        val evidence = probe.parseEvidence(full, target)
        assertEquals(target, evidence.href)
        assertEquals("待办", evidence.displayname)
        assertTrue(evidence.isCalendar)
        assertEquals(CollectionScope.ONLY, evidence.scope)
        assertFalse(evidence.readonly)
        assertEquals("etag-1", evidence.etag)
        assertTrue(evidence.supportsSyncToken)
        assertEquals(RemoteCalendarComponents.VTODO_ONLY, evidence.declaredComponents)

        // 期望 href 可用绝对地址
        assertEquals(CollectionScope.ONLY, probe.parseEvidence(full, base + "calendars/todo-x").scope)
    }

    @Test
    fun `parseEvidence：VTODO 与其他组件并存为 MIXED，仅其他组件为 OTHER`() {
        val mixed = probe.parseEvidence(dav(207, davMultistatus(davResponse(target, calType, comps("VEVENT", "VTODO"), privileges("bind", "unbind")))), target)
        assertEquals(CollectionScope.MIXED, mixed.scope)
        assertEquals(RemoteCalendarComponents.BOTH, mixed.declaredComponents)
        assertFalse(mixed.readonly)
        assertFalse(mixed.supportsSyncToken)
        assertNull(mixed.etag)

        val mixedJournal = probe.parseEvidence(dav(207, davMultistatus(davResponse(target, calType, comps("VTODO", "VJOURNAL")))), target)
        assertEquals(CollectionScope.MIXED, mixedJournal.scope)
        assertEquals(RemoteCalendarComponents.VTODO_MIXED, mixedJournal.declaredComponents)
        assertTrue(mixedJournal.readonly)

        val other = probe.parseEvidence(dav(207, davMultistatus(davResponse(target, calType, comps("VJOURNAL")))), target)
        assertEquals(CollectionScope.OTHER, other.scope)
        assertEquals(RemoteCalendarComponents.OTHER, other.declaredComponents)
        val events = probe.parseEvidence(dav(207, davMultistatus(davResponse(target, calType, comps("VEVENT")))), target)
        assertEquals(CollectionScope.OTHER, events.scope)
        assertEquals(RemoteCalendarComponents.VEVENT, events.declaredComponents)
    }

    @Test
    fun `parseEvidence：属性明确缺失为 ABSENT`() {
        val absent = probe.parseEvidence(dav(207, davMultistatus(partial(target, "404 Not Found", "<c:supported-calendar-component-set/>", calType))), target)
        assertEquals(CollectionScope.ABSENT, absent.scope)
        assertEquals(RemoteCalendarComponents.ABSENT, absent.declaredComponents)
        assertTrue(absent.isCalendar)
        assertTrue(absent.readonly)
    }

    @Test
    fun `parseEvidence：畸形 propstat、矛盾或非 207 一律 UNCHECKED`() {
        val malformed = probe.parseEvidence(dav(207, davMultistatus("""<d:response><d:href>$target</d:href><d:propstat><d:prop>${comps("VTODO")}</d:prop><d:status>HTTP/9.9 broken</d:status></d:propstat></d:response>""")), target)
        assertEquals(CollectionScope.UNCHECKED, malformed.scope)
        assertEquals(RemoteCalendarComponents.UNKNOWN, malformed.declaredComponents)
        assertTrue(malformed.readonly)
        assertFalse(malformed.isCalendar)

        // 403 的组件集属性：不是「明确缺失」
        val forbidden = probe.parseEvidence(dav(207, davMultistatus(partial(target, "403 Forbidden", "<c:supported-calendar-component-set/>", calType))), target)
        assertEquals(CollectionScope.UNCHECKED, forbidden.scope)

        // 同一属性出现在两个成功 propstat 中：矛盾
        val duplicated = probe.parseEvidence(dav(207, davMultistatus("""<d:response><d:href>$target</d:href><d:propstat><d:prop>${comps("VTODO")}</d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat><d:propstat><d:prop>${comps("VEVENT")}</d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response>""")), target)
        assertEquals(CollectionScope.UNCHECKED, duplicated.scope)

        // 未知命名空间下的同名属性不算声明
        val wrongNs = probe.parseEvidence(dav(207, davMultistatus(davResponse(target, calType, """<x:supported-calendar-component-set xmlns:x="urn:x">${comps("VTODO")}</x:supported-calendar-component-set>"""))), target)
        assertEquals(CollectionScope.UNCHECKED, wrongNs.scope)

        // 资源级 403
        val resourceFailure = probe.parseEvidence(dav(207, davMultistatus("""<d:response><d:href>$target</d:href><d:status>HTTP/1.1 403 Forbidden</d:status></d:response>""")), target)
        assertEquals(CollectionScope.UNCHECKED, resourceFailure.scope)

        // 非 207、无效 XML、未包含目标 href、finalUrl 指向别处
        assertEquals(CollectionScope.UNCHECKED, probe.parseEvidence(dav(403, "<x/>"), target).scope)
        assertEquals(CollectionScope.UNCHECKED, probe.parseEvidence(dav(207, "<d:multistatus xmlns:d=\"DAV:\">"), target).scope)
        assertEquals(CollectionScope.UNCHECKED, probe.parseEvidence(dav(207, davMultistatus(davCalendar("/calendars/other/"))), target).scope)
        assertEquals(CollectionScope.UNCHECKED, probe.parseEvidence(dav(207, "<x/>", finalUrl = "https://evil.example/elsewhere/"), target).scope)
        assertEquals(target, probe.parseEvidence(dav(404, ""), target).href)
    }

    @Test
    fun `parseEvidence：权限未知或缺少 bind 与 unbind 时 readonly 为 true`() {
        fun readonly(privileges: String?) = probe.parseEvidence(dav(207, davMultistatus(davResponse(target, calType, comps("VTODO"), privileges ?: ""))), target).readonly
        assertTrue(readonly(null))
        assertTrue(readonly("<d:current-user-privilege-set/>"))
        assertTrue(readonly(privileges("read")))
        assertTrue(readonly(privileges("bind")))
        assertTrue(readonly(privileges("unbind")))
        assertTrue(readonly(privileges("write-content")))
        assertFalse(readonly(privileges("bind", "unbind")))
        assertFalse(readonly(privileges("all")))
        assertFalse(readonly(privileges("write")))

        val privileges403 = probe.parseEvidence(dav(207, davMultistatus(partial(target, "403 Forbidden", "<d:current-user-privilege-set/>", calType, comps("VTODO")))), target)
        assertTrue(privileges403.readonly)
        assertEquals(CollectionScope.ONLY, privileges403.scope)
    }

    @Test
    fun `parseEvidence：缺状态的 resourcetype 与 current-user-privilege-set 不得采信，未限定命名空间同理`() {
        // propstat 没有写 D:status：属性再完整也不算证据（不是日历、权限未知即只读、组件集 UNKNOWN、ETag 缺失）
        val noStatus = "<d:response><d:href>$target</d:href><d:propstat><d:prop>$calType${comps("VTODO")}${privileges("bind", "unbind")}<d:getetag>\"etag-1\"</d:getetag></d:prop></d:propstat></d:response>"
        val evidence = probe.parseEvidence(dav(207, davMultistatus(noStatus)), target)
        assertFalse(evidence.isCalendar)
        assertTrue(evidence.readonly)
        assertEquals(CollectionScope.UNCHECKED, evidence.scope)
        assertEquals(RemoteCalendarComponents.UNKNOWN, evidence.declaredComponents)
        assertNull(evidence.etag)

        // 未限定命名空间的 resourcetype / 权限 / ETag：宽松解析读得到，集合证据不采信
        val unqualified = "<d:response><d:href>$target</d:href><d:propstat><d:prop><resourcetype><collection/><calendar/></resourcetype>" +
            "<current-user-privilege-set><privilege><bind/><unbind/></privilege></current-user-privilege-set><getetag>\"etag-1\"</getetag>" +
            "<supported-calendar-component-set><comp name=\"VTODO\"/></supported-calendar-component-set></d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response>"
        val loose = probe.parseEvidence(dav(207, davMultistatus(unqualified)), target)
        assertFalse(loose.isCalendar)
        assertTrue(loose.readonly)
        assertEquals(CollectionScope.UNCHECKED, loose.scope)
        assertNull(loose.etag)

        // 前缀未声明触发非命名空间回退解析：同样不得采信
        val undeclared = "<?xml version=\"1.0\"?><d:multistatus xmlns:d=\"DAV:\"><d:response><d:href>$target</d:href><d:propstat><d:prop><C:supported-calendar-component-set><C:comp name=\"VTODO\"/></C:supported-calendar-component-set></d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response></d:multistatus>"
        assertEquals(CollectionScope.UNCHECKED, probe.parseEvidence(dav(207, undeclared), target).scope)
    }

    @Test
    fun `parseEvidence：ETag 回读只认唯一且显式成功的 DAV getetag，弱标记原样保留`() {
        fun etagOf(vararg props: String) = probe.parseEvidence(dav(207, davMultistatus(davResponse(target, calType, comps("VTODO"), *props))), target).etag
        // 弱 ETag 保留 W/ 前缀（不得被归一化成可用于 If-Match 的强令牌）
        assertEquals("W/\"e1\"", etagOf("<d:getetag>W/\"e1\"</d:getetag>"))
        assertEquals("w/\"e2\"", etagOf("<d:getetag>w/\"e2\"</d:getetag>"))
        assertEquals("e3", etagOf("<d:getetag>\"e3\"</d:getetag>"))

        // 冲突：两个成功 propstat 各报一个不同的 ETag
        val conflict = "<d:response><d:href>$target</d:href>" +
            "<d:propstat><d:prop>$calType${comps("VTODO")}</d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat>" +
            "<d:propstat><d:prop><d:getetag>\"a\"</d:getetag></d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat>" +
            "<d:propstat><d:prop><d:getetag>\"b\"</d:getetag></d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response>"
        assertNull(probe.parseEvidence(dav(207, davMultistatus(conflict)), target).etag)

        // 外来命名空间的 getetag、403 的 getetag 都不是 ETag 证据
        assertNull(etagOf("<x:getetag xmlns:x=\"urn:x\">\"x\"</x:getetag>"))
        assertNull(probe.parseEvidence(dav(207, davMultistatus(partial(target, "403 Forbidden", "<d:getetag/>", calType, comps("VTODO")))), target).etag)
    }

    @Test
    fun `parseEvidence：isPlainCollection 只由唯一且显式成功的 resourcetype 正向核实`() {
        fun plainOf(vararg props: String) = probe.parseEvidence(dav(207, davMultistatus(davResponse(target, *props))), target).isPlainCollection
        val collectionType = "<d:resourcetype><d:collection/></d:resourcetype>"

        // 普通集合（空目录 / 带成员的目录——成员不在证据里；带不带 displayname 都一样）
        assertTrue(plainOf(collectionType))
        assertTrue(plainOf(collectionType, "<d:displayname>归档</d:displayname>"))
        assertTrue(plainOf(collectionType, "<d:getetag>\"e1\"</d:getetag>"))

        // 日历（含混合日历）、伪嵌套、其他类型声明、无 collection、空 resourcetype、缺 resourcetype
        assertFalse(plainOf(calType))
        assertFalse(plainOf("<d:resourcetype><d:collection><c:calendar/></d:collection></d:resourcetype>"))
        assertFalse(plainOf("<d:resourcetype><d:collection/><d:principal/></d:resourcetype>"))
        assertFalse(plainOf("<d:resourcetype><d:collection/><x:thing xmlns:x=\"urn:x\"/></d:resourcetype>"))
        assertFalse(plainOf("<d:resourcetype><c:calendar/></d:resourcetype>"))
        assertFalse(plainOf("<d:resourcetype/>"))
        assertFalse(plainOf("<d:displayname>文件.txt</d:displayname>"))
        // 日历证据成立时也不是普通集合
        assertFalse(probe.parseEvidence(full, target).isPlainCollection)

        // resourcetype 位于 403 propstat、同一属性分属两个成功 propstat、同一 propstat 内重复、与外来命名空间同名属性并存
        assertFalse(probe.parseEvidence(dav(207, davMultistatus(partial(target, "403 Forbidden", collectionType, "<d:displayname>x</d:displayname>"))), target).isPlainCollection)
        val conflict = "<d:response><d:href>$target</d:href>" +
            "<d:propstat><d:prop>$collectionType</d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat>" +
            "<d:propstat><d:prop><d:resourcetype><d:collection/><c:calendar/></d:resourcetype></d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response>"
        assertFalse(probe.parseEvidence(dav(207, davMultistatus(conflict)), target).isPlainCollection)
        val duplicated = "<d:response><d:href>$target</d:href><d:propstat><d:prop>$collectionType<x:resourcetype xmlns:x=\"urn:x\"><x:foo/></x:resourcetype></d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response>"
        assertFalse(probe.parseEvidence(dav(207, davMultistatus(duplicated)), target).isPlainCollection)

        // 缺状态、未限定命名空间、资源级 403：一律未经核实 → false
        val noStatus = "<d:response><d:href>$target</d:href><d:propstat><d:prop>$collectionType</d:prop></d:propstat></d:response>"
        assertFalse(probe.parseEvidence(dav(207, davMultistatus(noStatus)), target).isPlainCollection)
        val unqualified = "<d:response><d:href>$target</d:href><d:propstat><d:prop><resourcetype><collection/></resourcetype></d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response>"
        assertFalse(probe.parseEvidence(dav(207, davMultistatus(unqualified)), target).isPlainCollection)
        assertFalse(probe.parseEvidence(dav(207, davMultistatus("""<d:response><d:href>$target</d:href><d:status>HTTP/1.1 403 Forbidden</d:status></d:response>""")), target).isPlainCollection)
        // 回退的未经核实证据（非 207 等）同样为 false
        assertFalse(probe.parseEvidence(dav(403, "<x/>"), target).isPlainCollection)
    }

    // ---- displayNamePatched ----

    @Test
    fun `displayNamePatched：displayname 必须在成功 propstat 中且无失败依赖`() {
        val patched = dav(207, davMultistatus(davResponse(target, "<d:displayname>新名字</d:displayname>")))
        assertTrue(probe.displayNamePatched(patched, target))
        assertFalse(probe.displayNamePatched(dav(207, davMultistatus(partial(target, "404 Not Found", "<d:getetag/>", "<d:displayname>新名字</d:displayname>"))), target))

        assertFalse(probe.displayNamePatched(dav(207, davMultistatus(davResponse(target, "<d:resourcetype><d:collection/></d:resourcetype>"))), target))
        assertFalse(probe.displayNamePatched(dav(207, davMultistatus(partial(target, "403 Forbidden", "<d:displayname>新名字</d:displayname>", calType))), target))
        assertFalse(probe.displayNamePatched(dav(207, davMultistatus(partial(target, "404 Not Found", "<d:displayname/>", "<d:displayname>新名字</d:displayname>"))), target))
        assertFalse(probe.displayNamePatched(dav(207, davMultistatus(davResponse(target, "<d:displayname>A</d:displayname><d:displayname>B</d:displayname>"))), target))
        assertFalse(probe.displayNamePatched(dav(207, davMultistatus(davResponse("/calendars/other/", "<d:displayname>新名字</d:displayname>"))), target))
        assertFalse(probe.displayNamePatched(dav(207, davMultistatus(davResponse(target, """<x:displayname xmlns:x="urn:x">新名字</x:displayname>"""))), target))
        assertFalse(probe.displayNamePatched(dav(207, davMultistatus(davResponse(target, "<d:displayname>新名字</d:displayname>"), davResponse(target, "<d:displayname>另一个</d:displayname>"))), target))
        assertFalse(probe.displayNamePatched(dav(200, davMultistatus(davResponse(target, "<d:displayname>新名字</d:displayname>"))), target))
        assertFalse(probe.displayNamePatched(dav(207, "not xml"), target))
    }

    // ---- read ----

    @Test
    fun `read：Depth 0 显式请求六个属性，207 含目标即 Found`() = runBlocking<Unit> {
        router.on("PROPFIND", target, depth = 0) { mockXml(body = full.body) }

        val read = probe.read(base + "calendars/todo-x/")

        val found = read as? CollectionRead.Found ?: throw AssertionError("预期 Found，实际为 $read")
        assertEquals(CollectionScope.ONLY, found.evidence.scope)
        assertEquals("待办", found.evidence.displayname)
        val request = recordedRequests().single()
        assertEquals("PROPFIND", request.method)
        assertEquals("0", request.getHeader("Depth"))
        assertEquals(Credentials.basic(username, password), request.getHeader("Authorization"))
        val body = request.body.readUtf8()
        listOf("d:resourcetype", "d:displayname", "c:supported-calendar-component-set", "d:current-user-privilege-set", "d:getetag", "d:supported-report-set").forEach {
            assertTrue("PROPFIND 请求体缺少 $it", body.contains("<$it/>"))
        }
        parseXml(body)
    }

    @Test
    fun `read：非 207 与不含目标的 207 原样返回 Http，404 视为缺席`() = runBlocking {
        router.on("PROPFIND", target, depth = 0) { MockResponse().setResponseCode(404) }
        val absent = probe.read(base + "calendars/todo-x/") as? CollectionRead.Http ?: throw AssertionError("预期 Http(404)")
        assertEquals(404, absent.response.code)

        router.on("PROPFIND", target, depth = 0) { MockResponse().setResponseCode(403) }
        assertEquals(403, (probe.read(base + "calendars/todo-x/") as CollectionRead.Http).response.code)

        router.on("PROPFIND", target, depth = 0) { mockXml(body = davMultistatus(davCalendar("/calendars/other/"))) }
        assertEquals(207, (probe.read(base + "calendars/todo-x/") as CollectionRead.Http).response.code)

        // 目标 href 在响应里，但唯一的 propstat 失败：不算 Found
        router.on("PROPFIND", target, depth = 0) {
            mockXml(
                body = davMultistatus(
                    "<d:response><d:href>$target</d:href><d:propstat><d:prop><c:supported-calendar-component-set/></d:prop>" +
                        "<d:status>HTTP/1.1 403 Forbidden</d:status></d:propstat></d:response>",
                ),
            )
        }
        assertEquals(207, (probe.read(base + "calendars/todo-x/") as CollectionRead.Http).response.code)

        router.on("PROPFIND", target, depth = 0) { MockResponse().setResponseCode(200).setBody("<html/>") }
        assertEquals(200, (probe.read(base + "calendars/todo-x/") as CollectionRead.Http).response.code)
        assertEquals(5, recordedRequests().size)
    }

    @Test
    fun `read 与 capabilities 拒绝跨源地址，不发请求`() = runBlocking {
        assertEquals(CalDavFailure.PROTOCOL, calDavFailure { probe.read("https://evil.example/calendars/x/") }.kind)
        assertEquals(CalDavFailure.PROTOCOL, calDavFailure { probe.read(base + "calendars/x/?a=1") }.kind)
        assertEquals(CalDavFailure.PROTOCOL, calDavFailure { probe.read("not a url") }.kind)
        assertEquals(CalDavFailure.PROTOCOL, calDavFailure { probe.capabilities("https://evil.example/") }.kind)
        assertEquals(CalDavFailure.PROTOCOL, calDavFailure { probe.members("https://evil.example/calendars/x/") }.kind)
        assertEquals(0, server.requestCount)
    }

    // ---- members ----

    private fun ics(href: String, contentType: String? = "text/calendar; charset=utf-8") =
        "<d:response><d:href>$href</d:href>" + (contentType?.let { "<d:propstat><d:prop><d:getcontenttype>$it</d:getcontenttype></d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat>" } ?: """<d:propstat><d:prop><d:getcontenttype/></d:prop><d:status>HTTP/1.1 404 Not Found</d:status></d:propstat>""") + "</d:response>"

    @Test
    fun `members：Depth 1 列表排除自身，taskCount 仅凭明确的 VTODO 证据计数`() = runBlocking {
        // 自身声明仅 VTODO：集合内的 text/calendar 资源无需 component 参数即可确认为任务资源
        router.on("PROPFIND", target, depth = 1) {
            mockXml(
                body = davMultistatus(
                    davResponse(target, calType, comps("VTODO")),
                    ics("$target" + "a.ics"),
                    ics("$target" + "b.ics", "TEXT/CALENDAR"),
                    ics("$target" + "c.ics", "application/xml"),
                    davCollection("$target" + "sub/"),
                ),
            )
        }
        val members = probe.members(base + "calendars/todo-x/")
        // c.ics 是 application/xml：类型不明 → taskCount 为 null；但它与子集合都计入 memberCount
        assertMemberSummary(4, null, members)
        val request = recordedRequests().single()
        assertEquals("1", request.getHeader("Depth"))
        val body = request.body.readUtf8()
        assertTrue(body.contains("<d:resourcetype/>"))
        assertTrue(body.contains("<d:getcontenttype/>"))
        assertTrue(body.contains("<c:supported-calendar-component-set/>"))

        // 每个成员的类型都明确：两个 VTODO + 一个明确为 VEVENT 的日历资源（不计入）
        router.on("PROPFIND", target, depth = 1) {
            mockXml(
                body = davMultistatus(
                    davResponse(target, calType, comps("VTODO")),
                    ics("$target" + "a.ics"),
                    ics("$target" + "b.ics", "text/calendar; component=VTODO"),
                    ics("$target" + "c.ics", "text/calendar; component=VEVENT"),
                    davCollection("$target" + "sub/"),
                ),
            )
        }
        assertMemberSummary(4, 2, probe.members(base + "calendars/todo-x/"))

        // 自身未声明组件集：text/calendar 不带 component 参数时无法确认是 VTODO 资源
        router.on("PROPFIND", target, depth = 1) {
            mockXml(body = davMultistatus(davCollection(target), ics("$target" + "a.ics")))
        }
        assertMemberSummary(1, null, probe.members(base + "calendars/todo-x/"))

        // content-class 明确为 VTODO 时计入；缺少 getcontenttype 的成员类型不明
        fun classified(href: String, contentClass: String) =
            "<d:response><d:href>$href</d:href><d:propstat><d:prop><cs:content-class>$contentClass</cs:content-class></d:prop>" +
                "<d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response>"
        router.on("PROPFIND", target, depth = 1) {
            mockXml(body = davMultistatus(davCollection(target), classified("$target" + "a.ics", "urn:ietf:params:xml:ns:calendarserver:vtodo")))
        }
        assertMemberSummary(1, 1, probe.members(base + "calendars/todo-x/"))
        router.on("PROPFIND", target, depth = 1) {
            mockXml(body = davMultistatus(davCollection(target), classified("$target" + "a.ics", "urn:ietf:params:xml:ns:calendarserver:vevent")))
        }
        assertMemberSummary(1, 0, probe.members(base + "calendars/todo-x/"))

        router.on("PROPFIND", target, depth = 1) { mockXml(body = davMultistatus(davCollection(target), ics("$target" + "d.ics", null))) }
        assertMemberSummary(1, null, probe.members(base + "calendars/todo-x/"))

        router.on("PROPFIND", target, depth = 1) { mockXml(body = davMultistatus(davCollection(target))) }
        assertMemberSummary(0, 0, probe.members(base + "calendars/todo-x/"))

        // content-class 命名空间错误：不构成证据，text/calendar 无 component 参数 → 类型不明 → taskCount = null（成员仍计入）
        fun member(href: String, props: String) = "<d:response><d:href>$href</d:href><d:propstat><d:prop>$props</d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response>"
        router.on("PROPFIND", target, depth = 1) {
            mockXml(body = davMultistatus(davCollection(target), member("$target" + "a.ics", "<x:content-class xmlns:x=\"urn:x\">urn:ietf:params:xml:ns:calendarserver:vtodo</x:content-class><d:getcontenttype>text/calendar</d:getcontenttype>")))
        }
        assertMemberSummary(1, null, probe.members(base + "calendars/todo-x/"))

        // 矛盾声明：MIME 说 component=VEVENT、content-class 说 vtodo → 不下结论
        router.on("PROPFIND", target, depth = 1) {
            mockXml(
                body = davMultistatus(
                    davCollection(target),
                    member("$target" + "a.ics", "<cs:content-class>urn:ietf:params:xml:ns:calendarserver:vtodo</cs:content-class><d:getcontenttype>text/calendar; component=VEVENT</d:getcontenttype>"),
                ),
            )
        }
        assertMemberSummary(1, null, probe.members(base + "calendars/todo-x/"))

        // 成员的属性 propstat 缺少状态行：列表不满足严格核验 → PROTOCOL（绝不当成空或零任务）
        router.on("PROPFIND", target, depth = 1) {
            mockXml(body = davMultistatus(davCollection(target), "<d:response><d:href>$target" + "a.ics</d:href><d:propstat><d:prop><cs:content-class>urn:ietf:params:xml:ns:calendarserver:vtodo</cs:content-class></d:prop></d:propstat></d:response>"))
        }
        assertEquals(CalDavFailure.PROTOCOL, calDavFailure { probe.members(base + "calendars/todo-x/") }.kind)
    }

    @Test
    fun `members：不完整或失败的列表绝不当成空`() = runBlocking {
        router.on("PROPFIND", target, depth = 1) { mockXml(body = davMultistatus(davCollection(target), """<d:response><d:href>${target}secret.ics</d:href><d:status>HTTP/1.1 403 Forbidden</d:status></d:response>""")) }
        assertTrue(calDavFailure { probe.members(base + "calendars/todo-x/") }.message!!.contains("不完整"))
        recordedRequests()

        router.on("PROPFIND", target, depth = 1) { mockXml(body = davMultistatus(ics("$target" + "a.ics"))) }
        assertTrue(calDavFailure { probe.members(base + "calendars/todo-x/") }.message!!.contains("自身"))
        recordedRequests()

        router.on("PROPFIND", target, depth = 1) { MockResponse().setResponseCode(403) }
        assertEquals(403, assertThrows(CollectionHttpException::class.java) { runBlocking { probe.members(base + "calendars/todo-x/") } }.response.code)
        recordedRequests()

        router.on("PROPFIND", target, depth = 1) { mockXml(body = "<html/>") }
        assertEquals(CalDavFailure.PROTOCOL, calDavFailure { probe.members(base + "calendars/todo-x/") }.kind)
    }

    @Test
    fun `members 严格列表：仅自身 href、非直属成员、200 加 multistatus、同路径不同 query 一律 PROTOCOL`() = runBlocking<Unit> {
        // 只有目标 href、没有任何 propstat：不能证明集合为空
        router.on("PROPFIND", target, depth = 1) { mockXml(body = davMultistatus("<d:response><d:href>$target</d:href></d:response>")) }
        val selfOnly = calDavFailure { probe.members(base + "calendars/todo-x/") }
        assertEquals(CalDavFailure.PROTOCOL, selfOnly.kind)
        assertTrue(selfOnly.message!!.contains("不完整"))
        recordedRequests()

        // 成员条目是孙级路径：不是该集合的直接成员，列表不可信
        router.on("PROPFIND", target, depth = 1) { mockXml(body = davMultistatus(davCollection(target), davCollection("$target" + "sub/deep/"))) }
        val grandchild = calDavFailure { probe.members(base + "calendars/todo-x/") }
        assertEquals(CalDavFailure.PROTOCOL, grandchild.kind)
        assertTrue(grandchild.message!!.contains("非直属"))
        recordedRequests()

        // HTTP 200 即使携带合法 multistatus 正文也不是 Depth 1 列表（不是 CollectionHttpException）
        router.on("PROPFIND", target, depth = 1) { mockXml(status = 200, body = davMultistatus(davCollection(target))) }
        val not207 = assertThrows(CalDavException::class.java) { runBlocking { probe.members(base + "calendars/todo-x/") } }
        assertEquals(CalDavFailure.PROTOCOL, not207.kind)
        assertTrue(not207.message!!.contains("207"))
        recordedRequests()

        // 同源 302 到同路径但带 query：正文列的是 /calendars/todo-x/?view=filtered，不能证明目标集合为空
        router.on("PROPFIND", target, depth = 1) { MockResponse().setResponseCode(302).setHeader("Location", "/calendars/todo-x/?view=filtered") }
        router.on("PROPFIND", "/calendars/todo-x/?view=filtered", depth = 1) { mockXml(body = davMultistatus(davCollection(target))) }
        val filtered = calDavFailure { probe.members(base + "calendars/todo-x/") }
        assertEquals(CalDavFailure.PROTOCOL, filtered.kind)
        assertTrue(filtered.message!!.contains("不是请求目标本身"))
        assertEquals(listOf(target, "/calendars/todo-x/?view=filtered"), recordedRequests().map { it.path })
    }

    @Test
    fun `read：同源重定向后的 404 不能证明原目标缺席，归为 PROTOCOL 或 REDIRECT 且不进入创建重试`() = runBlocking {
        router.on("PROPFIND", target, depth = 0) { MockResponse().setResponseCode(301).setHeader("Location", "/calendars/other/") }
        router.on("PROPFIND", "/calendars/other/", depth = 0) { MockResponse().setResponseCode(404) }

        // 读路径按既有行为同源跟随了 301，落地是 /calendars/other/ 的 404：对探测而言路径已变、无法核实目标 → PROTOCOL，
        // 绝不以 CollectionHttpException(404) 交给调用方去结算「缺席」或触发创建重试
        val failure = calDavFailure { probe.read(base + "calendars/todo-x/") }

        assertEquals(CalDavFailure.PROTOCOL, failure.kind)
        assertTrue(failure.message!!.contains("其他地址"))
        // 原目标与跳转目标各一次，之后不再有请求
        assertEquals(listOf(target, "/calendars/other/"), recordedRequests().map { it.path })

        // 跳转目标返回 207 并带着自己的属性，也不能被当作原目标的证据
        router.on("PROPFIND", "/calendars/other/", depth = 0) { mockXml(body = davMultistatus(davCalendar("/calendars/other/", displayName = "别的清单"))) }
        assertEquals(CalDavFailure.PROTOCOL, calDavFailure { probe.read(base + "calendars/todo-x/") }.kind)
        assertEquals(listOf(target, "/calendars/other/"), recordedRequests().map { it.path })

        // 客户端原样交回 3xx（不跟随）时归为 REDIRECT：目标 A → 同源 B，绝不进入缺席结算
        val strict = DefaultCollectionProbe(object : CalendarCollectionClient by client {
            override suspend fun propfind(url: String, depth: Int, body: String?): DavResponse =
                DavResponse(302, mapOf("Location" to "/calendars/other/"), "", null)
        })
        val redirect = calDavFailure { strict.read(base + "calendars/todo-x/") }
        assertEquals(CalDavFailure.REDIRECT, redirect.kind)
        assertTrue(redirect.message!!.contains("重定向"))
        // 同样适用于 members：跳转落地的列表不能被当成目标集合的成员
        val membersFailure = calDavFailure { strict.members(base + "calendars/todo-x/") }
        assertEquals(CalDavFailure.REDIRECT, membersFailure.kind)
        Unit
    }

    @Test
    fun `members 与 read 的 XML 解析拒绝 DTD 与外部实体`() = runBlocking {
        val xxe = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n" +
            "<!DOCTYPE d:multistatus [<!ENTITY xxe SYSTEM \"file:///etc/hostname\">]>\n" +
            "<d:multistatus xmlns:d=\"DAV:\" xmlns:c=\"urn:ietf:params:xml:ns:caldav\">" +
            "<d:response><d:href>$target</d:href><d:propstat><d:prop><d:displayname>&xxe;</d:displayname>$calType" +
            comps("VTODO") + "</d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response></d:multistatus>"

        router.on("PROPFIND", target, depth = 1) { mockXml(body = xxe) }
        val membersFailure = calDavFailure { probe.members(base + "calendars/todo-x/") }
        assertEquals(CalDavFailure.PROTOCOL, membersFailure.kind)
        assertFalse("错误信息不得包含展开后的实体内容", membersFailure.message!!.contains("localhost"))
        recordedRequests()

        router.on("PROPFIND", target, depth = 0) { mockXml(body = xxe) }
        val read = probe.read(base + "calendars/todo-x/")
        assertTrue("携带 DTD 的响应不得被解析为 Found：$read", read is CollectionRead.Http)
        assertFalse((read as CollectionRead.Http).response.body.contains("localhost"))

        // 外部 DTD 子集同样被拒绝
        val externalDtd = "<?xml version=\"1.0\"?><!DOCTYPE d:multistatus SYSTEM \"http://evil.example/x.dtd\">" +
            "<d:multistatus xmlns:d=\"DAV:\"><d:response><d:href>$target</d:href><d:propstat><d:prop>$calType</d:prop>" +
            "<d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response></d:multistatus>"
        router.on("PROPFIND", target, depth = 1) { mockXml(body = externalDtd) }
        assertEquals(CalDavFailure.PROTOCOL, calDavFailure { probe.members(base + "calendars/todo-x/") }.kind)
    }
}
