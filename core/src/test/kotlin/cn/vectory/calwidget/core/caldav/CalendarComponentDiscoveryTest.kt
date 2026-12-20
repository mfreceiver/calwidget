package cn.vectory.calwidget.core.caldav

import cn.vectory.calwidget.core.caldav.RemoteCalendarComponents
import cn.vectory.calwidget.core.caldav.RemoteCalendarComponents.BOTH
import cn.vectory.calwidget.core.caldav.RemoteCalendarComponents.UNKNOWN
import cn.vectory.calwidget.core.caldav.RemoteCalendarComponents.VEVENT
import cn.vectory.calwidget.core.caldav.RemoteCalendarComponents.VTODO
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking

/**
 * `supported-calendar-component-set`（RFC 4791 §5.2.3）的发现：请求体携带该属性、按直接 `comp` 子元素解析，
 * 以及「没有显式声明就不默认 VEVENT」的 UNKNOWN 语义。
 */
class CalendarComponentDiscoveryTest {
    private lateinit var server: MockWebServer
    private val username = "mar"
    private val password = "s3cret-pass"
    private val base get() = server.url("/").toString()
    private val discovery get() = DefaultCalendarDiscovery()

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    // ---- 解析规则（直接喂 DavXml 解析出的属性元素） ----

    @Test
    fun `仅含 VEVENT`() {
        assertEquals(VEVENT, declared(componentSet(comp("VEVENT"))))
        // 重复声明同一组件不改变结果
        assertEquals(VEVENT, declared(componentSet(comp("VEVENT"), comp("VEVENT"))))
    }

    @Test
    fun `仅含 VTODO`() {
        assertEquals(VTODO, declared(componentSet(comp("VTODO"))))
    }

    @Test
    fun `同时含 VEVENT 与 VTODO 不论顺序均为 BOTH`() {
        assertEquals(BOTH, declared(componentSet(comp("VEVENT"), comp("VTODO"))))
        assertEquals(BOTH, declared(componentSet(comp("VTODO"), comp("VEVENT"))))
    }

    @Test
    fun `name 属性大小写不敏感且忽略首尾空白`() {
        assertEquals(BOTH, declared(componentSet(comp(" vevent "), comp("Vtodo"))))
    }

    @Test
    fun `VJOURNAL 等其他组件不参与判定`() {
        assertEquals(VEVENT, declared(componentSet(comp("VEVENT"), comp("VJOURNAL"))))
        assertEquals(VTODO, declared(componentSet(comp("VTODO"), comp("VFREEBUSY"))))
        assertEquals(UNKNOWN, declared(componentSet(comp("VJOURNAL"))))
        assertEquals(UNKNOWN, declared(componentSet(comp("VJOURNAL"), comp("VFREEBUSY"))))
    }

    @Test
    fun `属性缺失、为空或 comp 没有 name 一律 UNKNOWN 而非默认 VEVENT`() {
        assertEquals(UNKNOWN, declared())
        assertEquals(UNKNOWN, declared(componentSet()))
        assertEquals(UNKNOWN, declared(componentSet("<c:comp/>", comp(""), comp("   "))))
    }

    @Test
    fun `只认直接子元素中的 comp`() {
        val nested = "<c:other>${comp("VEVENT")}</c:other>"
        assertEquals(UNKNOWN, declared(componentSet(nested)))
        assertEquals(VTODO, declared(componentSet(comp("VTODO"), nested)))
    }

    @Test
    fun `属于其他命名空间的 comp 不算声明`() {
        assertEquals(UNKNOWN, declared("""<c:supported-calendar-component-set xmlns:x="DAV:"><x:comp name="VEVENT"/></c:supported-calendar-component-set>"""))
        assertEquals(UNKNOWN, declared("""<c:supported-calendar-component-set xmlns:x="http://apple.com/ns/ical/"><x:comp name="VEVENT"/><x:comp name="VTODO"/></c:supported-calendar-component-set>"""))
        assertEquals(VTODO, declared("""<c:supported-calendar-component-set xmlns:x="DAV:"><x:comp name="VEVENT"/>${comp("VTODO")}</c:supported-calendar-component-set>"""))
    }

    @Test
    fun `前缀未声明时退化为非命名空间解析仍能读取`() {
        // `C:` 前缀没有 xmlns 声明：命名空间感知解析失败后按 nodeName 取 local name，此时命名空间为空，仍应匹配
        val xml = """<?xml version="1.0"?>
<D:multistatus xmlns:D="DAV:">
  <D:response>
    <D:href>/cal/x/</D:href>
    <D:propstat><D:prop><C:supported-calendar-component-set><C:comp name="VEVENT"/><C:comp name="VTODO"/></C:supported-calendar-component-set></D:prop><D:status>HTTP/1.1 200 OK</D:status></D:propstat>
  </D:response>
</D:multistatus>"""
        assertEquals(BOTH, declaredIn(xml))
    }

    @Test
    fun `位于 404 propstat 的占位属性视为缺失`() {
        val xml = davMultistatus(
            """<d:response><d:href>/cal/x/</d:href>
  <d:propstat><d:prop><d:displayname>x</d:displayname></d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat>
  <d:propstat><d:prop>${componentSet(comp("VEVENT"))}</d:prop><d:status>HTTP/1.1 404 Not Found</d:status></d:propstat>
</d:response>""",
        )
        assertEquals(UNKNOWN, declaredIn(xml))
    }

    // ---- 端到端：请求体与逐日历结果 ----

    @Test
    fun `日历列表 PROPFIND 携带 CalDAV 命名空间的 supported-calendar-component-set 并逐日历解析`() = runBlocking {
        // well-known 位置不存在 → 回退到用户地址 Depth 1 列表
        server.enqueue(MockResponse().setResponseCode(404))
        server.enqueue(
            mockXml(
                body = davMultistatus(
                    davCollection("/", "mar"),
                    davResponse("/cal/events/", CALENDAR_RESOURCE_TYPE, componentSet(comp("VEVENT"))),
                    davResponse("/cal/tasks/", CALENDAR_RESOURCE_TYPE, componentSet(comp("VTODO"))),
                    davResponse("/cal/both/", CALENDAR_RESOURCE_TYPE, componentSet(comp("VEVENT"), comp("VTODO"), comp("VJOURNAL"))),
                    davResponse("/cal/legacy/", CALENDAR_RESOURCE_TYPE),
                    davResponse("/cal/journal/", CALENDAR_RESOURCE_TYPE, componentSet(comp("VJOURNAL"))),
                    davResponse("/cal/broken/", CALENDAR_RESOURCE_TYPE, componentSet("<c:comp/>")),
                ),
            ),
        )

        val result = (discovery.discover(base, username, password) as? DiscoveryOutcome.Success ?: throw AssertionError("预期成功"))
            .result

        assertEquals(DiscoveryResult.Route.USER_URL_DEPTH1, result.route)
        assertEquals(
            listOf("/cal/events/", "/cal/tasks/", "/cal/both/", "/cal/legacy/", "/cal/journal/", "/cal/broken/"),
            result.calendars.map { it.href },
        )
        assertEquals(listOf(VEVENT, VTODO, BOTH, UNKNOWN, UNKNOWN, UNKNOWN), result.calendars.map { it.declaredComponents })

        val requests = recordedRequests()
        assertEquals(listOf("/.well-known/caldav", "/"), requests.map { it.path })
        assertEquals("1", requests[1].getHeader("Depth"))
        val listing = requests[1].body.readUtf8()
        assertTrue("日历列表请求体的 c 前缀未绑定 CalDAV 命名空间：$listing", listing.contains("""xmlns:c="urn:ietf:params:xml:ns:caldav""""))
        val tag = listing.indexOf("<c:supported-calendar-component-set/>")
        assertTrue(
            "日历列表请求体的 d:prop 内缺少 supported-calendar-component-set：$listing",
            tag > listing.indexOf("<d:prop>") && tag < listing.indexOf("</d:prop>"),
        )
    }

    @Test
    fun `外层 supported-calendar-component-set 命名空间错误时视为 UNKNOWN`() {
        val xml = davMultistatus(
            davResponse("/cal/x/", "<d:supported-calendar-component-set><c:comp name=\"VEVENT\"/></d:supported-calendar-component-set>"),
        )
        assertEquals(UNKNOWN, declaredIn(xml))
    }

    // ---- 夹具 ----

    private companion object {
        const val CALENDAR_RESOURCE_TYPE = "<d:resourcetype><d:collection/><c:calendar/></d:resourcetype>"
    }

    private fun recordedRequests(): List<RecordedRequest> =
        generateSequence { server.takeRequest(200, TimeUnit.MILLISECONDS) }.toList()

    private fun comp(name: String): String = "<c:comp name=\"$name\"/>"

    private fun componentSet(vararg comps: String): String =
        "<c:supported-calendar-component-set>${comps.joinToString("")}</c:supported-calendar-component-set>"

    /** 把 [props] 放进 `/cal/x/` 的 200 propstat 后解析其 `supported-calendar-component-set`；不传即属性缺失。 */
    private fun declared(vararg props: String): RemoteCalendarComponents = declaredIn(davMultistatus(davResponse("/cal/x/", *props)))

    private fun declaredIn(xml: String): RemoteCalendarComponents {
        val parsed = DavXml.parseMultistatus(xml)
        assertTrue("测试夹具不是有效的 multistatus", parsed.valid)
        val element = parsed.first("/cal/x/") ?: throw AssertionError("测试夹具缺少 /cal/x/ 的 response")
        return parseDeclaredComponents(element.prop("supported-calendar-component-set"))
    }
}
