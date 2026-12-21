package cn.vectory.calwidget.core.caldav

import cn.vectory.calwidget.core.sync.CalDavCredentials
import okhttp3.Credentials
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.time.ZoneId
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking

/** 按（方法、路径、Depth、请求体片段）路由的 Dispatcher；未匹配的请求一律返回 404。 */
private class Router : Dispatcher() {
    private val rules = mutableListOf<Pair<(RecordedRequest) -> Boolean, () -> MockResponse>>()

    fun on(
        method: String,
        path: String,
        depth: Int? = null,
        bodyContains: String? = null,
        response: () -> MockResponse,
    ) {
        rules += { request: RecordedRequest ->
            request.method == method &&
                request.path == path &&
                (depth == null || request.getHeader("Depth") == depth.toString()) &&
                (bodyContains == null || request.body.copy().readUtf8().contains(bodyContains))
        } to response
    }

    override fun dispatch(request: RecordedRequest): MockResponse =
        rules.firstOrNull { it.first(request) }?.second?.invoke() ?: MockResponse().setResponseCode(404)
}

class DefaultCalendarDiscoveryTest {
    private lateinit var server: MockWebServer
    private lateinit var router: Router
    private val username = "mar"
    private val password = "s3cret-pass"
    private val base get() = server.url("/").toString()
    private val discovery get() = DefaultCalendarDiscovery()

    @Before
    fun setUp() {
        router = Router()
        server = MockWebServer().apply { dispatcher = router }
        server.start()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun recordedRequests(): List<RecordedRequest> =
        generateSequence { server.takeRequest(200, TimeUnit.MILLISECONDS) }.toList()

    private fun assertAllAuthenticated(requests: List<RecordedRequest>) {
        val expected = Credentials.basic(username, password)
        requests.forEachIndexed { index, request ->
            assertEquals("第 ${index + 1} 个请求缺少或错误携带 Authorization", expected, request.getHeader("Authorization"))
        }
    }

    private fun failureOf(outcome: DiscoveryOutcome): DiscoveryOutcome.Failure {
        val failure = outcome as? DiscoveryOutcome.Failure ?: throw AssertionError("预期失败，实际为 $outcome")
        assertFalse("失败详情不得包含密码: ${failure.detail}", failure.detail.contains(password))
        assertFalse("失败详情不得包含 Base64 凭据: ${failure.detail}", failure.detail.contains(Credentials.basic(username, password)))
        return failure
    }

    private fun successOf(outcome: DiscoveryOutcome): DiscoveryResult =
        (outcome as? DiscoveryOutcome.Success ?: throw AssertionError("预期成功，实际为 $outcome")).result

    @Test
    fun `标准链路：well-known 重定向到 principal，再到 home-set 枚举日历`() = runBlocking {
        router.on("PROPFIND", "/.well-known/caldav", depth = 0) {
            MockResponse().setResponseCode(301).setHeader("Location", "/user/")
        }
        router.on("PROPFIND", "/user/", depth = 0, bodyContains = "current-user-principal") {
            mockXml(
                body = davMultistatus(
                    davResponse("/user/", "<d:current-user-principal><d:href>/user/</d:href></d:current-user-principal>"),
                ),
            )
        }
        router.on("PROPFIND", "/user/", depth = 0, bodyContains = "calendar-home-set") {
            mockXml(
                body = davMultistatus(
                    davResponse("/user/", "<c:calendar-home-set><d:href>/user/calendars/</d:href></c:calendar-home-set>"),
                ),
            )
        }
        router.on("PROPFIND", "/user/calendars/", depth = 1) {
            mockXml(
                body = davMultistatus(
                    davCollection("/user/calendars/", "user"),
                    davCalendar("/user/calendars/private/", displayName = "私人日程", color = "#7fa7ffff", ctag = "ctag-private", syncToken = "http://example.com/sync/1"),
                    davCalendar("/user/calendars/工作/", displayName = "工作", ctag = "ctag-work"),
                    davCalendar("/user/calendars/shared/", displayName = "共享（只读）", color = "#FF8800", colorNs = "ical", writable = false, syncToken = "http://example.com/sync/1"),
                    davCalendar("/user/calendars/named/", color = "  ReD  "),
                ),
            )
        }

        val result = successOf(discovery.discover(base, username, password))

        assertEquals(DiscoveryResult.Route.WELL_KNOWN_CHAIN, result.route)
        assertEquals("/user/", result.principalUrl)
        assertEquals("/user/calendars/", result.homeSetUrl)
        assertEquals(
            listOf("/user/calendars/private/", "/user/calendars/%E5%B7%A5%E4%BD%9C/", "/user/calendars/shared/", "/user/calendars/named/"),
            result.calendars.map { it.href },
        )
        assertEquals(listOf("私人日程", "工作", "共享（只读）", "named"), result.calendars.map { it.displayName })
        assertEquals(listOf("#7FA7FF", null, "#FF8800", "#FF0000"), result.calendars.map { it.color })
        assertEquals(listOf(true, true, false, true), result.calendars.map { it.remoteWritable })
        assertEquals("ctag-private", result.calendars[0].ctag)
        assertEquals("http://example.com/sync/1", result.calendars[0].syncToken)
        assertEquals("ctag-work", result.calendars[1].ctag)
        assertNull(result.calendars[1].syncToken)
        assertNull(result.calendars[2].ctag)

        val requests = recordedRequests()
        assertEquals(listOf("/.well-known/caldav", "/user/", "/user/", "/user/calendars/"), requests.map { it.path })
        assertEquals(listOf("0", "0", "0", "1"), requests.map { it.getHeader("Depth") })
        assertTrue(requests.all { it.method == "PROPFIND" })
        assertAllAuthenticated(requests)
        val listing = requests[3].body.readUtf8()
        listOf("displayname", "resourcetype", "current-user-privilege-set", "calendar-color", "getctag", "sync-token").forEach {
            assertTrue("日历列表请求体缺少 $it", listing.contains(it))
        }
    }

    @Test
    fun `家目录列表逐日历输出 docs DESIGN 14-3 的组件证据枚举`() = runBlocking {
        router.on("PROPFIND", "/.well-known/caldav", depth = 0) {
            mockXml(body = davMultistatus(davResponse("/.well-known/caldav/", "<d:current-user-principal><d:href>/user/</d:href></d:current-user-principal>")))
        }
        router.on("PROPFIND", "/user/", depth = 0, bodyContains = "calendar-home-set") {
            // 发现链保持既有形态：多个家目录时取第一个（唯一性校验是清单管理的职责）
            mockXml(
                body = davMultistatus(
                    davResponse("/user/", "<c:calendar-home-set><d:href>/user/calendars/</d:href><d:href>/user/other/</d:href></c:calendar-home-set>"),
                ),
            )
        }
        val calendarType = "<d:resourcetype><d:collection/><c:calendar/></d:resourcetype>"
        fun set(vararg comps: String) = "<c:supported-calendar-component-set>${comps.joinToString("") { "<c:comp name=\"$it\"/>" }}</c:supported-calendar-component-set>"
        router.on("PROPFIND", "/user/calendars/", depth = 1) {
            mockXml(
                body = davMultistatus(
                    davCollection("/user/calendars/", "user"),
                    davResponse("/user/calendars/tasks/", calendarType, "<d:displayname>待办</d:displayname>", set("VTODO")),
                    davResponse("/user/calendars/mixed/", calendarType, set("VEVENT", "VTODO")),
                    davResponse("/user/calendars/notes/", calendarType, set("VTODO", "VJOURNAL")),
                    davResponse("/user/calendars/journal/", calendarType, set("VJOURNAL")),
                    davResponse("/user/calendars/events/", calendarType, set("VEVENT")),
                    davResponse("/user/calendars/legacy/", calendarType),
                    """<d:response><d:href>/user/calendars/absent/</d:href>
  <d:propstat><d:prop>$calendarType</d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat>
  <d:propstat><d:prop><c:supported-calendar-component-set/></d:prop><d:status>HTTP/1.1 404 Not Found</d:status></d:propstat>
</d:response>""",
                    """<d:response><d:href>/user/calendars/hidden/</d:href>
  <d:propstat><d:prop><c:supported-calendar-component-set>${set("VTODO").substringAfter('>').substringBeforeLast("</c:supported")}</c:supported-calendar-component-set></d:prop><d:status>HTTP/1.1 403 Forbidden</d:status></d:propstat>
</d:response>""",
                ),
            )
        }

        val result = successOf(discovery.discover(base, username, password))

        assertEquals(DiscoveryResult.Route.WELL_KNOWN_CHAIN, result.route)
        assertEquals("/user/calendars/", result.homeSetUrl)
        assertEquals(
            listOf("tasks", "mixed", "notes", "journal", "events", "legacy", "absent"),
            result.calendars.map { it.href.trimEnd('/').substringAfterLast('/') },
        )
        // hidden 的全部属性都失败（仅 403 propstat）：发现链沿用既有规则丢弃该条目，不猜测
        assertFalse(result.calendars.any { it.href.startsWith("/user/calendars/hidden") })
        assertEquals(
            listOf(
                RemoteCalendarComponents.VTODO_ONLY, RemoteCalendarComponents.BOTH, RemoteCalendarComponents.VTODO_MIXED,
                RemoteCalendarComponents.OTHER, RemoteCalendarComponents.VEVENT, RemoteCalendarComponents.UNKNOWN,
                RemoteCalendarComponents.ABSENT,
            ),
            result.calendars.map { it.declaredComponents },
        )
        assertTrue(recordedRequests()[2].body.readUtf8().contains("<c:supported-calendar-component-set/>"))
    }

    @Test
    fun `服务器地址带路径时先试路径下的 well-known，再试站点根`() = runBlocking {
        val base = server.url("/dav/").toString()
        router.on("PROPFIND", "/.well-known/caldav", depth = 0) {
            mockXml(body = davMultistatus(davResponse("/dav/principals/user/", "<d:current-user-principal><d:href>/dav/principals/user/</d:href></d:current-user-principal>")))
        }
        router.on("PROPFIND", "/dav/principals/user/", depth = 0, bodyContains = "calendar-home-set") {
            mockXml(body = davMultistatus(davResponse("/dav/principals/user/", "<c:calendar-home-set><d:href>/dav/calendars/</d:href></c:calendar-home-set>")))
        }
        router.on("PROPFIND", "/dav/calendars/", depth = 1) {
            mockXml(body = davMultistatus(davCollection("/dav/calendars/"), davCalendar("/dav/calendars/a/", "A"), davCalendar("/dav/calendars/b/", "B")))
        }

        val result = successOf(discovery.discover(base, username, password))

        assertEquals(DiscoveryResult.Route.WELL_KNOWN_CHAIN, result.route)
        assertEquals("/dav/principals/user/", result.principalUrl)
        assertEquals("/dav/calendars/", result.homeSetUrl)
        assertEquals(listOf("/dav/calendars/a/", "/dav/calendars/b/"), result.calendars.map { it.href })
        assertEquals(listOf("/dav/.well-known/caldav", "/.well-known/caldav", "/dav/principals/user/", "/dav/calendars/"), recordedRequests().map { it.path })
    }

    @Test
    fun `子路径 403 和 405 都继续尝试源根发现`() = runBlocking {
        router.on("PROPFIND", "/.well-known/caldav", depth = 0) {
            mockXml(body = davMultistatus(davResponse("/principal/", "<d:current-user-principal><d:href>/principal/</d:href></d:current-user-principal>")))
        }
        router.on("PROPFIND", "/principal/", depth = 0, bodyContains = "<c:calendar-home-set/>") {
            mockXml(body = davMultistatus(davResponse("/principal/", "<c:calendar-home-set><d:href>/home/</d:href></c:calendar-home-set>")))
        }
        router.on("PROPFIND", "/home/", depth = 1) {
            mockXml(body = davMultistatus(davCalendar("/home/main/", "主日历")))
        }
        for (status in listOf(403, 405)) {
            router.on("PROPFIND", "/edge-$status/.well-known/caldav") { MockResponse().setResponseCode(status) }
            val result = successOf(discovery.discover(server.url("/edge-$status/").toString(), username, password))
            assertEquals(listOf("/home/main/"), result.calendars.map { it.href })
        }
    }

    @Test
    fun `同源跳转后的相对 href 以落地地址为基准`() = runBlocking {
        router.on("PROPFIND", "/.well-known/caldav", depth = 0) {
            MockResponse().setResponseCode(302).setHeader("Location", "/landing/")
        }
        router.on("PROPFIND", "/landing/", depth = 0) {
            mockXml(body = davMultistatus(davResponse("./", "<d:current-user-principal><d:href>principal/</d:href></d:current-user-principal>")))
        }
        router.on("PROPFIND", "/landing/principal/", depth = 0) {
            mockXml(body = davMultistatus(davResponse("./", "<c:calendar-home-set><d:href>../home/</d:href></c:calendar-home-set>")))
        }
        router.on("PROPFIND", "/landing/home/", depth = 1) {
            mockXml(body = davMultistatus(davCalendar("main/", "主日历")))
        }
        val result = successOf(discovery.discover(base, username, password))
        assertEquals("/landing/principal/", result.principalUrl)
        assertEquals("/landing/home/", result.homeSetUrl)
        assertEquals("/landing/home/main/", result.calendars.single().href)
    }

    @Test
    fun `407 立即终止鉴权且诊断不包含服务端内容`() = runBlocking {
        val secret = "Authorization: Basic fictional-test-secret"
        router.on("PROPFIND", "/edge/.well-known/caldav") { MockResponse().setResponseCode(407).setBody(secret) }
        val result = failureOf(discovery.discover(server.url("/edge/").toString(), username, password))
        assertEquals(DiscoveryFailure.AUTH, result.failure)
        assertEquals(407, result.httpStatus)
        assertFalse(result.detail.contains(secret))
        assertEquals(1, server.requestCount)
    }

    @Test
    fun `well-known 不存在时回退到用户地址 Depth 1`() = runBlocking {
        router.on("PROPFIND", "/", depth = 1) {
            mockXml(body = davMultistatus(davCollection("/", "mar"), davCalendar("/work/", "工作"), davCalendar("/home/", "家庭")))
        }

        val result = successOf(discovery.discover(base, username, password))

        assertEquals(DiscoveryResult.Route.USER_URL_DEPTH1, result.route)
        assertNull(result.principalUrl)
        assertEquals("/", result.homeSetUrl)
        assertEquals(listOf("/work/", "/home/"), result.calendars.map { it.href })
        assertEquals(listOf("工作", "家庭"), result.calendars.map { it.displayName })
        assertTrue(result.calendars.all { it.remoteWritable })
        assertEquals(listOf("/.well-known/caldav", "/"), recordedRequests().map { it.path })
    }

    @Test
    fun `用户地址自身就是日历集合时走单集合路线`() = runBlocking {
        val base = server.url("/user/calendars/work/").toString()
        router.on("PROPFIND", "/user/calendars/work/", depth = 1) {
            mockXml(
                body = davMultistatus(
                    davCalendar("/user/calendars/work/", displayName = "工作", color = "DarkSlateGrey", colorNs = "ical", ctag = "ctag-1")
                        .replace(
                            "<d:href>/user/calendars/work/</d:href>",
                            """<d:href>/user/calendars/work/</d:href>
                                <d:propstat><d:prop><c:calendar-color>red</c:calendar-color></d:prop>
                                <d:status>HTTP/1.1 404 Not Found</d:status></d:propstat>""",
                        ),
                    davResponse("/user/calendars/work/1.ics", "<d:resourcetype/>", "<d:getcontenttype>text/calendar</d:getcontenttype>"),
                ),
            )
        }

        val result = successOf(discovery.discover(base, username, password))

        assertEquals(DiscoveryResult.Route.USER_URL_SINGLE_COLLECTION, result.route)
        assertNull(result.principalUrl)
        assertNull(result.homeSetUrl)
        assertEquals(1, result.calendars.size)
        assertEquals("/user/calendars/work/", result.calendars.single().href)
        assertEquals("工作", result.calendars.single().displayName)
        assertEquals("#2F4F4F", result.calendars.single().color)
        assertEquals("ctag-1", result.calendars.single().ctag)
        assertEquals(
            listOf("/user/calendars/work/.well-known/caldav", "/.well-known/caldav", "/user/calendars/work/"),
            recordedRequests().map { it.path },
        )
    }

    @Test
    fun `Depth 1 被拒绝时退化为 Depth 0 识别单集合`() = runBlocking {
        val base = server.url("/user/calendars/work/").toString()
        router.on("PROPFIND", "/user/calendars/work/", depth = 1) { MockResponse().setResponseCode(403) }
        router.on("PROPFIND", "/user/calendars/work/", depth = 0) {
            mockXml(body = davMultistatus(davCalendar("/user/calendars/work/", "工作")))
        }

        val result = successOf(discovery.discover(base, username, password))

        assertEquals(DiscoveryResult.Route.USER_URL_SINGLE_COLLECTION, result.route)
        assertEquals(listOf("/user/calendars/work/"), result.calendars.map { it.href })
        assertEquals(listOf("1", "0"), recordedRequests().drop(2).map { it.getHeader("Depth") })
    }

    @Test
    fun `两种工厂形参的构造函数都能完成链路`() = runBlocking {
        router.on("PROPFIND", "/.well-known/caldav", depth = 0) {
            mockXml(body = davMultistatus(davResponse("/.well-known/caldav", "<d:current-user-principal><d:href>/principals/mar/</d:href></d:current-user-principal>")))
        }
        router.on("PROPFIND", "/principals/mar/", depth = 0, bodyContains = "calendar-home-set") {
            mockXml(body = davMultistatus(davResponse("/principals/mar/", "<c:calendar-home-set><d:href>/calendars/mar/</d:href></c:calendar-home-set>")))
        }
        router.on("PROPFIND", "/calendars/mar/", depth = 1) {
            mockXml(
                body = davMultistatus(
                    davCollection("/calendars/mar/", "mar"),
                    davResponse(
                        "/calendars/mar/main/",
                        "<d:resourcetype><d:collection/><c:calendar/></d:resourcetype>",
                        "<d:displayname>主日历</d:displayname>",
                        "<d:getctag>legacy-ctag</d:getctag>",
                    ),
                ),
            )
        }

        val byTriple = DefaultCalendarDiscovery({ s, u, p -> OkHttpCalDavClient(s, u, p) }, ZoneId.of("Asia/Shanghai"))
        // 主构造函数（app 模块使用的形参形态）必须用带括号的 lambda 调用，避免与次构造函数重载歧义
        val byCredentials = DefaultCalendarDiscovery({ credentials: CalDavCredentials ->
            OkHttpCalDavClient(credentials.serverUrl, credentials.username, credentials.password)
        }, ZoneId.of("Asia/Shanghai"))

        val first = successOf(byTriple.discover(base, username, password))
        val second = successOf(byCredentials.discover(base, username, password))

        listOf(first, second).forEach { result ->
            assertEquals(DiscoveryResult.Route.WELL_KNOWN_CHAIN, result.route)
            assertEquals("/principals/mar/", result.principalUrl)
            assertEquals("/calendars/mar/", result.homeSetUrl)
            val calendar = result.calendars.single()
            assertEquals("/calendars/mar/main/", calendar.href)
            assertEquals("主日历", calendar.displayName)
            assertEquals("legacy-ctag", calendar.ctag)
            assertNull(calendar.color)
            assertFalse(calendar.remoteWritable)
        }
        val requests = recordedRequests()
        assertEquals(6, requests.size)
        assertAllAuthenticated(requests)
    }

    @Test
    fun `401 返回 AUTH`() = runBlocking {
        router.on("PROPFIND", "/.well-known/caldav") { MockResponse().setResponseCode(401) }

        val failure = failureOf(discovery.discover(base, username, password))

        assertEquals(DiscoveryFailure.AUTH, failure.failure)
        assertTrue(failure.detail, failure.detail.contains("HTTP 401"))
        assertFalse(failure.detail, failure.detail.contains("/.well-known/caldav"))
        assertEquals(1, server.requestCount)
    }

    @Test
    fun `所有位置都 404 且诊断隐藏请求路径`() = runBlocking {
        val base = server.url("/dav/").toString()

        val failure = failureOf(discovery.discover(base, username, password))

        assertEquals(DiscoveryFailure.NOT_FOUND, failure.failure)
        assertTrue(failure.detail, failure.detail.contains("HTTP 404"))
        assertFalse(failure.detail, failure.detail.contains("/dav/.well-known/caldav"))
        assertFalse(failure.detail, failure.detail.contains("/.well-known/caldav"))
        assertEquals(listOf("/dav/.well-known/caldav", "/.well-known/caldav", "/dav/", "/dav/"), recordedRequests().map { it.path })
    }

    @Test
    fun `已验证的家目录没有任何日历时返回 Connected：已连接、尚无清单，并继续尝试用户地址回退`() = runBlocking {
        router.on("PROPFIND", "/.well-known/caldav", depth = 0) {
            mockXml(body = davMultistatus(davResponse("/user/", "<d:current-user-principal><d:href>/user/</d:href></d:current-user-principal>")))
        }
        router.on("PROPFIND", "/user/", depth = 0, bodyContains = "calendar-home-set") {
            mockXml(body = davMultistatus(davResponse("/user/", "<c:calendar-home-set><d:href>/user/calendars/</d:href></c:calendar-home-set>")))
        }
        router.on("PROPFIND", "/user/calendars/", depth = 1) { mockXml(body = davMultistatus(davCollection("/user/calendars/", "user"))) }
        router.on("PROPFIND", "/", depth = 1) { mockXml(body = davMultistatus(davCollection("/", "mar"))) }

        val outcome = discovery.discover(base, username, password)

        val connected = outcome as? DiscoveryOutcome.Connected ?: throw AssertionError("预期 Connected，实际为 $outcome")
        assertEquals("/user/calendars/", connected.result.homeSetUrl)
        assertEquals("/user/", connected.result.principalUrl)
        assertTrue(connected.result.calendars.isEmpty())
        assertEquals(listOf("/.well-known/caldav", "/user/", "/user/calendars/", "/", "/"), recordedRequests().map { it.path })
    }

    @Test
    fun `家目录 Depth 1 列表不完整时不得报告 Connected，仍按忽略失败条目的既有行为返回 NO_CALENDARS`() = runBlocking {
        router.on("PROPFIND", "/.well-known/caldav", depth = 0) {
            mockXml(body = davMultistatus(davResponse("/user/", "<d:current-user-principal><d:href>/user/</d:href></d:current-user-principal>")))
        }
        router.on("PROPFIND", "/user/", depth = 0, bodyContains = "calendar-home-set") {
            mockXml(body = davMultistatus(davResponse("/user/", "<c:calendar-home-set><d:href>/user/calendars/</d:href></c:calendar-home-set>")))
        }
        // 列表只有自身 href、没有任何 propstat：无法证明目录为空，也不是「已连接尚无清单」
        router.on("PROPFIND", "/user/calendars/", depth = 1) { mockXml(body = davMultistatus("<d:response><d:href>/user/calendars/</d:href></d:response>")) }

        val failure = failureOf(discovery.discover(base, username, password))

        assertEquals(DiscoveryFailure.NO_CALENDARS, failure.failure)
    }

    @Test
    fun `空 multistatus 没有自身条目：不得报告 Connected，返回 NO_CALENDARS`() = runBlocking {
        router.on("PROPFIND", "/.well-known/caldav", depth = 0) {
            mockXml(body = davMultistatus(davResponse("/user/", "<d:current-user-principal><d:href>/user/</d:href></d:current-user-principal>")))
        }
        router.on("PROPFIND", "/user/", depth = 0, bodyContains = "calendar-home-set") {
            mockXml(body = davMultistatus(davResponse("/user/", "<c:calendar-home-set><d:href>/user/calendars/</d:href></c:calendar-home-set>")))
        }
        // 空列表（没有任何 response）：不能证明这是完整家目录
        router.on("PROPFIND", "/user/calendars/", depth = 1) { mockXml(body = davMultistatus()) }

        val failure = failureOf(discovery.discover(base, username, password))

        assertEquals(DiscoveryFailure.NO_CALENDARS, failure.failure)
    }

    @Test
    fun `家目录列表缺少自身条目时不得报告 Connected`() = runBlocking {
        router.on("PROPFIND", "/.well-known/caldav", depth = 0) {
            mockXml(body = davMultistatus(davResponse("/user/", "<d:current-user-principal><d:href>/user/</d:href></d:current-user-principal>")))
        }
        router.on("PROPFIND", "/user/", depth = 0, bodyContains = "calendar-home-set") {
            mockXml(body = davMultistatus(davResponse("/user/", "<c:calendar-home-set><d:href>/user/calendars/</d:href></c:calendar-home-set>")))
        }
        // 只列出一个子集合、没有 /user/calendars/ 自身：无法证明家目录里只有这些
        router.on("PROPFIND", "/user/calendars/", depth = 1) { mockXml(body = davMultistatus(davCollection("/user/calendars/other/", "other"))) }

        val failure = failureOf(discovery.discover(base, username, password))

        assertEquals(DiscoveryFailure.NO_CALENDARS, failure.failure)
    }

    @Test
    fun `服务器声明多个 home-set 时不得报告 Connected：仍按既有行为继续`() = runBlocking {
        router.on("PROPFIND", "/.well-known/caldav", depth = 0) {
            mockXml(body = davMultistatus(davResponse("/user/", "<d:current-user-principal><d:href>/user/</d:href></d:current-user-principal>")))
        }
        router.on("PROPFIND", "/user/", depth = 0, bodyContains = "calendar-home-set") {
            mockXml(
                body = davMultistatus(
                    davResponse("/user/", "<c:calendar-home-set><d:href>/user/calendars/</d:href><d:href>/user/tasks/</d:href></c:calendar-home-set>"),
                ),
            )
        }
        router.on("PROPFIND", "/user/calendars/", depth = 1) { mockXml(body = davMultistatus(davCollection("/user/calendars/", "user"))) }

        val failure = failureOf(discovery.discover(base, username, password))

        assertEquals(DiscoveryFailure.NO_CALENDARS, failure.failure)
    }

    @Test
    fun `唯一家目录 403 不得被用户地址回退的空列表覆盖：返回带 HTTP 403 的 PATH`() = runBlocking {
        router.on("PROPFIND", "/.well-known/caldav", depth = 0) {
            mockXml(body = davMultistatus(davResponse("/user/", "<d:current-user-principal><d:href>/user/</d:href></d:current-user-principal>")))
        }
        router.on("PROPFIND", "/user/", depth = 0, bodyContains = "calendar-home-set") {
            mockXml(body = davMultistatus(davResponse("/user/", "<c:calendar-home-set><d:href>/user/calendars/</d:href></c:calendar-home-set>")))
        }
        router.on("PROPFIND", "/user/calendars/", depth = 1) { MockResponse().setResponseCode(403) }
        router.on("PROPFIND", "/", depth = 1) { mockXml(body = davMultistatus(davCollection("/", "mar"))) }

        val failure = failureOf(discovery.discover(base, username, password))

        assertEquals(DiscoveryFailure.PATH, failure.failure)
        assertEquals(403, failure.httpStatus)
        assertTrue(failure.detail, failure.detail.contains("HTTP 403"))
    }

    @Test
    fun `家目录声明含异源地址时无法全部验证：返回 PATH 且不请求家目录列表、不向异源发请求`() = runBlocking {
        router.on("PROPFIND", "/.well-known/caldav", depth = 0) {
            mockXml(body = davMultistatus(davResponse("/user/", "<d:current-user-principal><d:href>/user/</d:href></d:current-user-principal>")))
        }
        router.on("PROPFIND", "/user/", depth = 0, bodyContains = "calendar-home-set") {
            mockXml(
                body = davMultistatus(
                    davResponse("/user/", "<c:calendar-home-set><d:href>/user/calendars/</d:href><d:href>https://evil.example/calendars/</d:href></c:calendar-home-set>"),
                ),
            )
        }

        val failure = failureOf(discovery.discover(base, username, password))

        assertEquals(DiscoveryFailure.PATH, failure.failure)
        assertTrue(failure.detail, failure.detail.contains("无法在当前服务器下验证"))
        val paths = recordedRequests().map { it.path ?: "" }
        assertTrue("不得请求家目录列表：$paths", paths.none { it.startsWith("/user/calendars") })
        assertTrue("不得向异源发送请求：$paths", paths.none { it.contains("evil.example") })
    }

    @Test
    fun `well-known 返回 304 305 306 带 Location 时不跟随：按既有失败继续回退到用户地址，不向 Location 发请求`() = runBlocking<Unit> {
        for (code in listOf(304, 305, 306)) {
            router.on("PROPFIND", "/.well-known/caldav", depth = 0) { MockResponse().setResponseCode(code).setHeader("Location", "https://evil.example/dav/") }
            router.on("PROPFIND", "/", depth = 1) { mockXml(body = davMultistatus(davCollection("/", "mar"), davCalendar("/work/", displayName = "工作"))) }
            val result = successOf(discovery.discover(base, username, password))

            assertEquals("HTTP $code", listOf("/.well-known/caldav", "/"), recordedRequests().map { it.path })
            assertEquals(DiscoveryResult.Route.USER_URL_DEPTH1, result.route)
            assertEquals(listOf("/work/"), result.calendars.map { it.href })
        }
    }

    @Test
    fun `405 返回 PATH`() = runBlocking {
        router.on("PROPFIND", "/.well-known/caldav") { MockResponse().setResponseCode(405) }
        router.on("PROPFIND", "/") { MockResponse().setResponseCode(405) }

        val failure = failureOf(discovery.discover(base, username, password))

        assertEquals(DiscoveryFailure.PATH, failure.failure)
        assertTrue(failure.detail, failure.detail.contains("HTTP 405"))
    }

    @Test
    fun `返回登录网页而非 DAV 响应时返回 PARSE`() = runBlocking {
        router.on("PROPFIND", "/.well-known/caldav") { MockResponse().setResponseCode(200).setBody("<html><body>请登录</body></html>") }
        router.on("PROPFIND", "/") { MockResponse().setResponseCode(200).setBody("<html><body>请登录</body></html>") }

        val failure = failureOf(discovery.discover(base, username, password))

        assertEquals(DiscoveryFailure.PARSE, failure.failure)
        assertTrue(failure.detail, failure.detail.contains("不是有效的 DAV 响应"))
    }

    @Test
    fun `TLS 证书校验失败返回 TLS`() = runBlocking {
        SecureMockWebServer.start().use { secure ->
            val failure = failureOf(discovery.discover(secure.url("/"), username, password))
            assertEquals(DiscoveryFailure.TLS, failure.failure)
            assertTrue(failure.detail, failure.detail.contains("证书"))
            assertEquals(0, secure.server.requestCount)
        }
    }

    @Test
    fun `连接失败返回 NETWORK`() = runBlocking {
        val dead = MockWebServer()
        dead.start()
        val deadBase = dead.url("/").toString()
        dead.shutdown()

        val failure = failureOf(discovery.discover(deadBase, username, password))

        assertEquals(DiscoveryFailure.NETWORK, failure.failure)
        assertTrue(failure.detail, failure.detail.contains("无法连接"))
    }

    @Test
    fun `跨源重定向返回 PATH 且不会把凭据发往其他源`() = runBlocking {
        val other = MockWebServer()
        other.start()
        try {
            router.on("PROPFIND", "/.well-known/caldav") {
                MockResponse().setResponseCode(302).setHeader("Location", other.url("/x/"))
            }

            val failure = failureOf(discovery.discover(base, username, password))

            assertEquals(DiscoveryFailure.PATH, failure.failure)
            assertTrue(failure.detail, failure.detail.contains("跨源"))
            assertEquals(0, other.requestCount)
        } finally {
            other.shutdown()
        }
    }

    @Test
    fun `非法地址返回 PATH 且不发请求`() = runBlocking {
        val failure = failureOf(discovery.discover("not a url", username, password))
        assertEquals(DiscoveryFailure.PATH, failure.failure)
        assertEquals(0, server.requestCount)
    }

    @Test
    fun `日历颜色归一化`() {
        assertEquals("#AABBCC", normalizeCalendarColor("#aabbcc"))
        assertEquals("#AABBCC", normalizeCalendarColor("#AABBCCDD"))
        assertEquals("#AABBCC", normalizeCalendarColor("aabbccdd"))
        assertEquals("#AABBCC", normalizeCalendarColor("abc"))
        assertEquals("#FF00AA", normalizeCalendarColor("#F0A"))
        assertEquals("#A1B2C3", normalizeCalendarColor("  #a1b2c3 "))
        assertNull(normalizeCalendarColor(null))
        assertNull(normalizeCalendarColor(""))
        assertNull(normalizeCalendarColor("   "))
        assertNull(normalizeCalendarColor("#GGGGGG"))
        assertNull(normalizeCalendarColor("#12345"))
        assertEquals("#FF0000", normalizeCalendarColor("red"))
        assertNotNull(normalizeCalendarColor("#123456"))
    }
}
