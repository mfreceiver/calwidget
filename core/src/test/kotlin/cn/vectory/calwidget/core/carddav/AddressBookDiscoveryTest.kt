package cn.vectory.calwidget.core.carddav

import cn.vectory.calwidget.core.caldav.DiscoveryFailure
import cn.vectory.calwidget.core.caldav.OkHttpCalDavClient
import cn.vectory.calwidget.core.caldav.RemoteCalendarPermission
import cn.vectory.calwidget.core.carddav.AddressBookDiscoveryResult.Route
import okhttp3.Credentials
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking

private const val WRITABLE_PRIVILEGES =
    "<d:current-user-privilege-set><d:privilege><d:read/><d:write/><d:write-content/><d:bind/><d:unbind/></d:privilege></d:current-user-privilege-set>"
private const val READ_ONLY_PRIVILEGES =
    "<d:current-user-privilege-set><d:privilege><d:read/><d:read-acl/></d:privilege></d:current-user-privilege-set>"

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

/** CardDAV multistatus 文档；声明 CardDAV（`card`）、CalDAV（`c`）与 CalendarServer（`cs`）命名空间。 */
private fun multistatus(vararg responses: String): String = """<?xml version="1.0" encoding="utf-8"?>
<d:multistatus xmlns:d="DAV:" xmlns:card="urn:ietf:params:xml:ns:carddav" xmlns:c="urn:ietf:params:xml:ns:caldav" xmlns:cs="http://calendarserver.org/ns/">
${responses.joinToString("\n")}
</d:multistatus>"""

/** 一个全部属性 200 的 `D:response`；[props] 为 `D:prop` 的原始内容。 */
private fun response(href: String, vararg props: String): String =
    """<d:response><d:href>$href</d:href><d:propstat><d:prop>${props.joinToString("")}</d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response>"""

/** 普通集合（非通讯录）。 */
private fun collection(href: String, displayName: String? = null): String =
    response(href, "<d:resourcetype><d:collection/></d:resourcetype>", displayName?.let { "<d:displayname>$it</d:displayname>" } ?: "")

/** 通讯录集合；[privileges] 传 null 表示完全不返回 `current-user-privilege-set`。 */
private fun addressBook(
    href: String,
    displayName: String? = null,
    privileges: String? = WRITABLE_PRIVILEGES,
    ctag: String? = null,
    syncToken: String? = null,
): String = response(
    href,
    "<d:resourcetype><d:collection/><card:addressbook/></d:resourcetype>",
    displayName?.let { "<d:displayname>$it</d:displayname>" } ?: "",
    ctag?.let { "<cs:getctag>$it</cs:getctag>" } ?: "",
    syncToken?.let { "<d:sync-token>$it</d:sync-token>" } ?: "",
    privileges ?: "",
)

/** 日历集合（必须被通讯录发现忽略）。 */
private fun calendar(href: String, displayName: String? = null): String = response(
    href,
    "<d:resourcetype><d:collection/><c:calendar/></d:resourcetype>",
    displayName?.let { "<d:displayname>$it</d:displayname>" } ?: "",
    WRITABLE_PRIVILEGES,
)

private fun xml207(body: String): MockResponse = MockResponse().setResponseCode(207).setBody(body)

class AddressBookDiscoveryTest {
    private lateinit var server: MockWebServer
    private lateinit var router: Router
    private val username = "mar"
    private val password = "s3cret-pass"
    private val base get() = server.url("/").toString()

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

    private suspend fun discover(serverUrl: String = base): AddressBookDiscoveryOutcome =
        discoverAddressBooks(OkHttpCalDavClient(serverUrl, username, password), serverUrl)

    private fun recordedRequests(): List<RecordedRequest> =
        generateSequence { server.takeRequest(200, TimeUnit.MILLISECONDS) }.toList()

    private fun assertAllAuthenticated(requests: List<RecordedRequest>) {
        val expected = Credentials.basic(username, password)
        requests.forEachIndexed { index, request ->
            assertEquals("第 ${index + 1} 个请求缺少或错误携带 Authorization", expected, request.getHeader("Authorization"))
        }
    }

    private fun failureOf(outcome: AddressBookDiscoveryOutcome): AddressBookDiscoveryOutcome.Failure {
        val failure = outcome as? AddressBookDiscoveryOutcome.Failure ?: throw AssertionError("预期失败，实际为 $outcome")
        assertFalse("失败详情不得包含密码: ${failure.detail}", failure.detail.contains(password))
        assertFalse("失败详情不得包含 Base64 凭据: ${failure.detail}", failure.detail.contains(Credentials.basic(username, password)))
        return failure
    }

    private fun successOf(outcome: AddressBookDiscoveryOutcome): AddressBookDiscoveryResult =
        (outcome as? AddressBookDiscoveryOutcome.Success ?: throw AssertionError("预期成功，实际为 $outcome")).result

    @Test
    fun `标准链路：well-known 重定向到 principal，再到 addressbook-home-set 枚举通讯录`() = runBlocking {
        router.on("PROPFIND", "/.well-known/carddav", depth = 0) {
            MockResponse().setResponseCode(301).setHeader("Location", "/user/")
        }
        router.on("PROPFIND", "/user/", depth = 0, bodyContains = "current-user-principal") {
            xml207(multistatus(response("/user/", "<d:current-user-principal><d:href>/user/</d:href></d:current-user-principal>")))
        }
        router.on("PROPFIND", "/user/", depth = 0, bodyContains = "addressbook-home-set") {
            xml207(multistatus(response("/user/", "<card:addressbook-home-set><d:href>/user/contacts/</d:href></card:addressbook-home-set>")))
        }
        router.on("PROPFIND", "/user/contacts/", depth = 1) {
            xml207(
                multistatus(
                    collection("/user/contacts/", "user"),
                    addressBook("/user/contacts/private/", displayName = "私人通讯录", ctag = "ctag-private", syncToken = "http://example.com/sync/1"),
                    addressBook("/user/contacts/工作/", ctag = "ctag-work"),
                    addressBook("/user/contacts/shared/", displayName = "共享（只读）", privileges = READ_ONLY_PRIVILEGES, syncToken = "http://example.com/sync/1"),
                ),
            )
        }

        val result = successOf(discover())

        assertEquals(Route.WELL_KNOWN_CHAIN, result.route)
        assertEquals("/user/", result.principalUrl)
        assertEquals("/user/contacts/", result.homeSetUrl)
        assertEquals(
            listOf("/user/contacts/private/", "/user/contacts/%E5%B7%A5%E4%BD%9C/", "/user/contacts/shared/"),
            result.addressBooks.map { it.href },
        )
        assertEquals(listOf("私人通讯录", "工作", "共享（只读）"), result.addressBooks.map { it.displayName })
        assertEquals(listOf(true, true, false), result.addressBooks.map { it.remoteWritable })
        assertEquals(
            listOf(RemoteCalendarPermission.WRITABLE, RemoteCalendarPermission.WRITABLE, RemoteCalendarPermission.READ_ONLY),
            result.addressBooks.map { it.permission },
        )
        assertEquals("ctag-private", result.addressBooks[0].ctag)
        assertEquals("http://example.com/sync/1", result.addressBooks[0].syncToken)
        assertEquals("ctag-work", result.addressBooks[1].ctag)
        assertNull(result.addressBooks[1].syncToken)
        assertNull(result.addressBooks[2].ctag)

        val requests = recordedRequests()
        assertEquals(listOf("/.well-known/carddav", "/user/", "/user/", "/user/contacts/"), requests.map { it.path })
        assertEquals(listOf("0", "0", "0", "1"), requests.map { it.getHeader("Depth") })
        assertTrue(requests.all { it.method == "PROPFIND" })
        assertAllAuthenticated(requests)
        val homeSetBody = requests[2].body.readUtf8()
        assertTrue("addressbook-home-set 请求体应使用 CardDAV 命名空间: $homeSetBody", homeSetBody.contains("addressbook-home-set"))
        assertTrue(homeSetBody.contains(NS_CARDDAV_DISCOVERY))
        assertFalse("principal 请求不应询问 home-set", requests[1].body.readUtf8().contains("home-set"))
        val listing = requests[3].body.readUtf8()
        listOf("displayname", "resourcetype", "current-user-privilege-set", "getctag", "sync-token", NS_CARDDAV_DISCOVERY).forEach {
            assertTrue("通讯录列表请求体缺少 $it", listing.contains(it))
        }
        assertFalse("通讯录发现不应请求 CalDAV 专属属性: $listing", listing.contains("calendar-color") || listing.contains("supported-calendar-component-set"))
    }

    @Test
    fun `服务器地址带路径时先试路径下的 well-known，再试站点根`() = runBlocking {
        val base = server.url("/dav/").toString()
        router.on("PROPFIND", "/.well-known/carddav", depth = 0) {
            xml207(multistatus(response("/dav/principals/user/", "<d:current-user-principal><d:href>/dav/principals/user/</d:href></d:current-user-principal>")))
        }
        router.on("PROPFIND", "/dav/principals/user/", depth = 0, bodyContains = "addressbook-home-set") {
            xml207(multistatus(response("/dav/principals/user/", "<card:addressbook-home-set><d:href>/dav/contacts/</d:href></card:addressbook-home-set>")))
        }
        router.on("PROPFIND", "/dav/contacts/", depth = 1) {
            xml207(multistatus(collection("/dav/contacts/"), addressBook("/dav/contacts/a/", "A"), addressBook("/dav/contacts/b/", "B")))
        }

        val result = successOf(discover(base))

        assertEquals(Route.WELL_KNOWN_CHAIN, result.route)
        assertEquals("/dav/principals/user/", result.principalUrl)
        assertEquals("/dav/contacts/", result.homeSetUrl)
        assertEquals(listOf("/dav/contacts/a/", "/dav/contacts/b/"), result.addressBooks.map { it.href })
        assertEquals(listOf("/dav/.well-known/carddav", "/.well-known/carddav", "/dav/principals/user/", "/dav/contacts/"), recordedRequests().map { it.path })
    }

    @Test
    fun `同源跳转后的相对 href 以落地地址为基准`() = runBlocking {
        router.on("PROPFIND", "/.well-known/carddav") {
            MockResponse().setResponseCode(302).setHeader("Location", "/landing/")
        }
        router.on("PROPFIND", "/landing/", depth = 0, bodyContains = "current-user-principal") {
            xml207(multistatus(response("./", "<d:current-user-principal><d:href>principal/</d:href></d:current-user-principal>")))
        }
        router.on("PROPFIND", "/landing/principal/", depth = 0, bodyContains = "addressbook-home-set") {
            xml207(multistatus(response("./", "<card:addressbook-home-set><d:href>../home/</d:href></card:addressbook-home-set>")))
        }
        router.on("PROPFIND", "/landing/home/", depth = 1) {
            xml207(multistatus(addressBook("main/", "主通讯录")))
        }

        val result = successOf(discover())

        assertEquals(Route.WELL_KNOWN_CHAIN, result.route)
        assertEquals("/landing/principal/", result.principalUrl)
        assertEquals("/landing/home/", result.homeSetUrl)
        assertEquals("/landing/home/main/", result.addressBooks.single().href)
    }

    @Test
    fun `子路径 well-known 返回 403 时继续尝试源根`() = runBlocking {
        router.on("PROPFIND", "/.well-known/carddav", depth = 0) {
            xml207(multistatus(response("/principal/", "<d:current-user-principal><d:href>/principal/</d:href></d:current-user-principal>")))
        }
        router.on("PROPFIND", "/principal/", depth = 0, bodyContains = "<card:addressbook-home-set/>") {
            xml207(multistatus(response("/principal/", "<card:addressbook-home-set><d:href>/home/</d:href></card:addressbook-home-set>")))
        }
        router.on("PROPFIND", "/home/", depth = 1) {
            xml207(multistatus(addressBook("/home/main/", "主通讯录")))
        }
        router.on("PROPFIND", "/edge/.well-known/carddav") { MockResponse().setResponseCode(403) }

        val result = successOf(discover(server.url("/edge/").toString()))

        assertEquals(Route.WELL_KNOWN_CHAIN, result.route)
        assertEquals(listOf("/home/main/"), result.addressBooks.map { it.href })
        assertEquals(listOf("/edge/.well-known/carddav", "/.well-known/carddav", "/principal/", "/home/"), recordedRequests().map { it.path })
    }

    @Test
    fun `well-known 不存在时回退到配置地址 Depth 1`() = runBlocking {
        router.on("PROPFIND", "/", depth = 1) {
            xml207(multistatus(collection("/", "mar"), addressBook("/work/", "工作"), addressBook("/home/", "家庭")))
        }

        val result = successOf(discover())

        assertEquals(Route.USER_URL_DEPTH1, result.route)
        assertNull(result.principalUrl)
        assertEquals("/", result.homeSetUrl)
        assertEquals(listOf("/work/", "/home/"), result.addressBooks.map { it.href })
        assertEquals(listOf("工作", "家庭"), result.addressBooks.map { it.displayName })
        assertTrue(result.addressBooks.all { it.remoteWritable })
        assertEquals(listOf("/.well-known/carddav", "/"), recordedRequests().map { it.path })
    }

    @Test
    fun `用户地址自身就是通讯录集合时走单集合路线`() = runBlocking {
        val base = server.url("/user/contacts/work/").toString()
        router.on("PROPFIND", "/user/contacts/work/", depth = 1) {
            xml207(
                multistatus(
                    addressBook("/user/contacts/work/", displayName = "工作", ctag = "ctag-1"),
                    response("/user/contacts/work/alice.vcf", "<d:resourcetype/>", "<d:getcontenttype>text/vcard</d:getcontenttype>"),
                ),
            )
        }

        val result = successOf(discover(base))

        assertEquals(Route.USER_URL_SINGLE_COLLECTION, result.route)
        assertNull(result.principalUrl)
        assertNull(result.homeSetUrl)
        val book = result.addressBooks.single()
        assertEquals("/user/contacts/work/", book.href)
        assertEquals("工作", book.displayName)
        assertEquals("ctag-1", book.ctag)
        assertEquals(
            listOf("/user/contacts/work/.well-known/carddav", "/.well-known/carddav", "/user/contacts/work/"),
            recordedRequests().map { it.path },
        )
    }

    @Test
    fun `Depth 1 被拒绝时退化为 Depth 0 识别单集合`() = runBlocking {
        val base = server.url("/user/contacts/work/").toString()
        router.on("PROPFIND", "/user/contacts/work/", depth = 1) { MockResponse().setResponseCode(403) }
        router.on("PROPFIND", "/user/contacts/work/", depth = 0) {
            xml207(multistatus(addressBook("/user/contacts/work/", "工作")))
        }

        val result = successOf(discover(base))

        assertEquals(Route.USER_URL_SINGLE_COLLECTION, result.route)
        assertEquals(listOf("/user/contacts/work/"), result.addressBooks.map { it.href })
        assertEquals(listOf("1", "0"), recordedRequests().drop(2).map { it.getHeader("Depth") })
    }

    @Test
    fun `401 立即终止且不再尝试其他路径`() = runBlocking {
        router.on("PROPFIND", "/.well-known/carddav") { MockResponse().setResponseCode(401) }

        val failure = failureOf(discover())

        assertEquals(DiscoveryFailure.AUTH, failure.failure)
        assertEquals(401, failure.httpStatus)
        assertTrue(failure.detail, failure.detail.contains("HTTP 401"))
        assertFalse(failure.detail, failure.detail.contains("/.well-known/carddav"))
        assertEquals(1, server.requestCount)
    }

    @Test
    fun `407 立即终止鉴权且诊断不包含服务端内容`() = runBlocking {
        val secret = "Proxy-Authenticate: Basic fictional-test-secret"
        router.on("PROPFIND", "/edge/.well-known/carddav") { MockResponse().setResponseCode(407).setBody(secret) }

        val failure = failureOf(discover(server.url("/edge/").toString()))

        assertEquals(DiscoveryFailure.AUTH, failure.failure)
        assertEquals(407, failure.httpStatus)
        assertFalse(failure.detail.contains(secret))
        assertEquals(1, server.requestCount)
    }

    @Test
    fun `跨源重定向返回 PATH 且不会把凭据发往其他源`() = runBlocking {
        val other = MockWebServer()
        other.start()
        try {
            router.on("PROPFIND", "/.well-known/carddav") {
                MockResponse().setResponseCode(302).setHeader("Location", other.url("/x/"))
            }

            val failure = failureOf(discover())

            assertEquals(DiscoveryFailure.PATH, failure.failure)
            assertTrue(failure.unsafeRedirect)
            assertTrue(failure.detail, failure.detail.contains("跨源"))
            assertEquals(0, other.requestCount)
            assertEquals(1, server.requestCount)
        } finally {
            other.shutdown()
        }
    }

    @Test
    fun `addressbook-home-set 指向他源时拒收并回退配置地址，凭据不外泄`() = runBlocking {
        val other = MockWebServer()
        other.start()
        try {
            router.on("PROPFIND", "/.well-known/carddav", depth = 0) {
                xml207(multistatus(response("/user/", "<d:current-user-principal><d:href>/user/</d:href></d:current-user-principal>")))
            }
            router.on("PROPFIND", "/user/", depth = 0, bodyContains = "addressbook-home-set") {
                xml207(multistatus(response("/user/", "<card:addressbook-home-set><d:href>${other.url("/contacts/")}</d:href></card:addressbook-home-set>")))
            }
            router.on("PROPFIND", "/", depth = 1) {
                xml207(multistatus(collection("/"), addressBook("/fallback/", "本机通讯录")))
            }

            val result = successOf(discover())

            assertEquals(Route.USER_URL_DEPTH1, result.route)
            assertEquals(listOf("/fallback/"), result.addressBooks.map { it.href })
            assertEquals(0, other.requestCount)
            assertEquals(listOf("/.well-known/carddav", "/user/", "/"), recordedRequests().map { it.path })
        } finally {
            other.shutdown()
        }
    }

    @Test
    fun `他源 home-set 被丢弃后无回退结果则报空结果且他源零请求`() = runBlocking {
        val other = MockWebServer()
        other.start()
        try {
            router.on("PROPFIND", "/.well-known/carddav", depth = 0) {
                xml207(multistatus(response("/user/", "<d:current-user-principal><d:href>/user/</d:href></d:current-user-principal>")))
            }
            router.on("PROPFIND", "/user/", depth = 0, bodyContains = "addressbook-home-set") {
                xml207(multistatus(response("/user/", "<card:addressbook-home-set><d:href>${other.url("/contacts/")}</d:href></card:addressbook-home-set>")))
            }
            router.on("PROPFIND", "/", depth = 1) { xml207(multistatus(collection("/"))) }
            router.on("PROPFIND", "/", depth = 0) { xml207(multistatus(collection("/"))) }

            val failure = failureOf(discover())

            assertEquals(DiscoveryFailure.NO_CALENDARS, failure.failure)
            assertEquals(0, other.requestCount)
            assertEquals(listOf("/.well-known/carddav", "/user/", "/", "/"), recordedRequests().map { it.path })
        } finally {
            other.shutdown()
        }
    }

    @Test
    fun `缺失权限字段标为 UNKNOWN，显式只读为 READ_ONLY，显式可写为 WRITABLE`() = runBlocking {
        router.on("PROPFIND", "/", depth = 1) {
            xml207(
                multistatus(
                    collection("/"),
                    addressBook("/a/", "无权限字段", privileges = null),
                    """<d:response><d:href>/b/</d:href>
                        <d:propstat><d:prop><d:resourcetype><d:collection/><card:addressbook/></d:resourcetype><d:displayname>404 占位权限</d:displayname></d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat>
                        <d:propstat><d:prop><d:current-user-privilege-set/></d:prop><d:status>HTTP/1.1 404 Not Found</d:status></d:propstat>
                    </d:response>""",
                    addressBook("/c/", "只读", privileges = READ_ONLY_PRIVILEGES),
                    addressBook("/d/", "仅 write-content", privileges = "<d:current-user-privilege-set><d:privilege><d:read/><d:write-content/></d:privilege></d:current-user-privilege-set>"),
                    addressBook("/e/", "仅 all", privileges = "<d:current-user-privilege-set><d:privilege><d:all/></d:privilege></d:current-user-privilege-set>"),
                    addressBook("/f/", "空权限集", privileges = "<d:current-user-privilege-set/>"),
                ),
            )
        }

        val result = successOf(discover())

        assertEquals(listOf("/a/", "/b/", "/c/", "/d/", "/e/", "/f/"), result.addressBooks.map { it.href })
        assertEquals(
            listOf(
                RemoteCalendarPermission.UNKNOWN,
                RemoteCalendarPermission.UNKNOWN,
                RemoteCalendarPermission.READ_ONLY,
                RemoteCalendarPermission.WRITABLE,
                RemoteCalendarPermission.WRITABLE,
                RemoteCalendarPermission.READ_ONLY,
            ),
            result.addressBooks.map { it.permission },
        )
        assertEquals(listOf(false, false, false, true, true, false), result.addressBooks.map { it.remoteWritable })
        assertEquals(listOf("无权限字段", "404 占位权限", "只读", "仅 write-content", "仅 all", "空权限集"), result.addressBooks.map { it.displayName })
    }

    @Test
    fun `displayname 缺失时回退为路径末段`() = runBlocking {
        router.on("PROPFIND", "/", depth = 1) {
            xml207(multistatus(collection("/"), addressBook("/%E5%B7%A5%E4%BD%9C/", privileges = null)))
        }

        val book = successOf(discover()).addressBooks.single()

        assertEquals("/%E5%B7%A5%E4%BD%9C/", book.href)
        assertEquals("工作", book.displayName)
    }

    @Test
    fun `仅识别 addressbook 集合，不误收 calendar 与普通集合`() = runBlocking {
        router.on("PROPFIND", "/", depth = 1) {
            xml207(
                multistatus(
                    collection("/", "根"),
                    calendar("/calendars/work/", "工作日历"),
                    addressBook("/contacts/main/", "主通讯录"),
                    response("/mixed/", "<d:resourcetype><d:collection/><c:calendar/><card:addressbook/></d:resourcetype>", "<d:displayname>混合集合</d:displayname>", WRITABLE_PRIVILEGES),
                    response("/cards.vcf", "<d:resourcetype/>", "<d:getcontenttype>text/vcard</d:getcontenttype>"),
                    response("/sub/", "<d:resourcetype><d:collection/></d:resourcetype>", "<d:displayname>不是 addressbook</d:displayname>", "<card:addressbook-home-set><d:href>/x/</d:href></card:addressbook-home-set>", WRITABLE_PRIVILEGES),
                ),
            )
        }

        val result = successOf(discover())

        assertEquals(Route.USER_URL_DEPTH1, result.route)
        assertEquals(listOf("/contacts/main/", "/mixed/"), result.addressBooks.map { it.href })
        assertEquals(listOf("主通讯录", "混合集合"), result.addressBooks.map { it.displayName })
    }

    @Test
    fun `链路走通但没有通讯录集合返回 NO_CALENDARS 且文案为通讯录`() = runBlocking {
        router.on("PROPFIND", "/.well-known/carddav", depth = 0) {
            xml207(multistatus(response("/user/", "<d:current-user-principal><d:href>/user/</d:href></d:current-user-principal>")))
        }
        router.on("PROPFIND", "/user/", depth = 0, bodyContains = "addressbook-home-set") {
            xml207(multistatus(response("/user/", "<card:addressbook-home-set><d:href>/user/contacts/</d:href></card:addressbook-home-set>")))
        }
        router.on("PROPFIND", "/user/contacts/", depth = 1) {
            xml207(multistatus(collection("/user/contacts/", "user"), calendar("/user/calendars/", "只有日历")))
        }
        router.on("PROPFIND", "/", depth = 1) { xml207(multistatus(collection("/", "mar"))) }

        val failure = failureOf(discover())

        assertEquals(DiscoveryFailure.NO_CALENDARS, failure.failure)
        assertTrue(failure.detail, failure.detail.contains("未发现可同步通讯录"))
        assertFalse(failure.detail, failure.detail.contains("日历"))
        assertEquals(listOf("/.well-known/carddav", "/user/", "/user/contacts/", "/", "/"), recordedRequests().map { it.path })
    }

    @Test
    fun `所有位置都 404 返回 NOT_FOUND 且诊断隐藏请求路径`() = runBlocking {
        val base = server.url("/dav/").toString()

        val failure = failureOf(discover(base))

        assertEquals(DiscoveryFailure.NOT_FOUND, failure.failure)
        assertTrue(failure.detail, failure.detail.contains("HTTP 404"))
        assertFalse(failure.detail, failure.detail.contains("/dav/.well-known/carddav"))
        assertFalse(failure.detail, failure.detail.contains("/.well-known/carddav"))
        assertEquals(listOf("/dav/.well-known/carddav", "/.well-known/carddav", "/dav/", "/dav/"), recordedRequests().map { it.path })
    }

    @Test
    fun `返回登录网页而非 DAV 响应时返回 PARSE`() = runBlocking {
        router.on("PROPFIND", "/.well-known/carddav") { MockResponse().setResponseCode(200).setBody("<html><body>请登录</body></html>") }
        router.on("PROPFIND", "/") { MockResponse().setResponseCode(200).setBody("<html><body>请登录</body></html>") }

        val failure = failureOf(discover())

        assertEquals(DiscoveryFailure.PARSE, failure.failure)
        assertTrue(failure.detail, failure.detail.contains("不是有效的 DAV 响应"))
    }

    @Test
    fun `405 返回 PATH`() = runBlocking {
        router.on("PROPFIND", "/.well-known/carddav") { MockResponse().setResponseCode(405) }
        router.on("PROPFIND", "/") { MockResponse().setResponseCode(405) }

        val failure = failureOf(discover())

        assertEquals(DiscoveryFailure.PATH, failure.failure)
        assertTrue(failure.detail, failure.detail.contains("HTTP 405"))
    }

    @Test
    fun `连接失败返回 NETWORK`() = runBlocking {
        val dead = MockWebServer()
        dead.start()
        val deadBase = dead.url("/").toString()
        dead.shutdown()

        val failure = failureOf(discover(deadBase))

        assertEquals(DiscoveryFailure.NETWORK, failure.failure)
        assertTrue(failure.detail, failure.detail.contains("无法连接"))
    }

    @Test
    fun `非法地址返回 PATH 且不发请求`() = runBlocking {
        val failure = failureOf(discoverAddressBooks(OkHttpCalDavClient(base, username, password), "not a url"))

        assertEquals(DiscoveryFailure.PATH, failure.failure)
        assertEquals(0, server.requestCount)
    }
}
