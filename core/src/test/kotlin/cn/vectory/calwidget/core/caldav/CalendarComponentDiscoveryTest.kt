package cn.vectory.calwidget.core.caldav

import cn.vectory.calwidget.core.caldav.RemoteCalendarComponents.ABSENT
import cn.vectory.calwidget.core.caldav.RemoteCalendarComponents.BOTH
import cn.vectory.calwidget.core.caldav.RemoteCalendarComponents.OTHER
import cn.vectory.calwidget.core.caldav.RemoteCalendarComponents.UNKNOWN
import cn.vectory.calwidget.core.caldav.RemoteCalendarComponents.VEVENT
import cn.vectory.calwidget.core.caldav.RemoteCalendarComponents.VTODO_MIXED
import cn.vectory.calwidget.core.caldav.RemoteCalendarComponents.VTODO_ONLY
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
 * `supported-calendar-component-set`（RFC 4791 §5.2.3）的精确证据解析（docs/DESIGN.md §14.3 映射表）：
 * 请求体携带该属性、按直接 `comp` 子元素解析、只认成功 propstat，并同时映射到发现层的 `RemoteCalendarComponents`
 * 与清单管理的 `CollectionScope`（两者共用同一解析）。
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

    // ---- 解析规则（直接喂 DavXml 解析出的 response 元素） ----

    @Test
    fun `仅含 VEVENT`() {
        assertEquals(VEVENT, declared(componentSet(comp("VEVENT"))))
        // 重复声明同一组件不改变结果
        assertEquals(VEVENT, declared(componentSet(comp("VEVENT"), comp("VEVENT"))))
        assertEquals(CollectionScope.OTHER, scopeOf(componentSet(comp("VEVENT"))))
    }

    @Test
    fun `仅含 VTODO 为 VTODO_ONLY 而不再沿用旧键 VTODO`() {
        assertEquals(VTODO_ONLY, declared(componentSet(comp("VTODO"))))
        assertEquals(VTODO_ONLY, declared(componentSet(comp("VTODO"), comp(" vtodo "))))
        assertEquals(CollectionScope.ONLY, scopeOf(componentSet(comp("VTODO"))))
    }

    @Test
    fun `同时含 VEVENT 与 VTODO 不论顺序均为 BOTH`() {
        assertEquals(BOTH, declared(componentSet(comp("VEVENT"), comp("VTODO"))))
        assertEquals(BOTH, declared(componentSet(comp("VTODO"), comp("VEVENT"))))
        assertEquals(BOTH, declared(componentSet(comp("VTODO"), comp("VJOURNAL"), comp("VEVENT"))))
        assertEquals(CollectionScope.MIXED, scopeOf(componentSet(comp("VTODO"), comp("VEVENT"))))
    }

    @Test
    fun `VTODO 与 VEVENT 以外的组件同在为 VTODO_MIXED`() {
        assertEquals(VTODO_MIXED, declared(componentSet(comp("VTODO"), comp("VJOURNAL"))))
        assertEquals(VTODO_MIXED, declared(componentSet(comp("VJOURNAL"), comp("VTODO"), comp("VFREEBUSY"))))
        assertEquals(CollectionScope.MIXED, scopeOf(componentSet(comp("VTODO"), comp("VJOURNAL"))))
    }

    @Test
    fun `name 属性大小写不敏感且忽略首尾空白`() {
        assertEquals(BOTH, declared(componentSet(comp(" vevent "), comp("Vtodo"))))
    }

    @Test
    fun `不含 VTODO 的声明为 VEVENT 或 OTHER`() {
        assertEquals(VEVENT, declared(componentSet(comp("VEVENT"), comp("VJOURNAL"))))
        assertEquals(OTHER, declared(componentSet(comp("VJOURNAL"))))
        assertEquals(OTHER, declared(componentSet(comp("VJOURNAL"), comp("VFREEBUSY"))))
        assertEquals(CollectionScope.OTHER, scopeOf(componentSet(comp("VJOURNAL"))))
    }

    @Test
    fun `未请求、为空或 comp 没有 name 一律 UNKNOWN 而非默认 VEVENT`() {
        assertEquals(UNKNOWN, declared())
        assertEquals(UNKNOWN, declared(componentSet()))
        assertEquals(UNKNOWN, declared(componentSet("<c:comp/>", comp(""), comp("   "))))
        assertEquals(CollectionScope.UNCHECKED, scopeOf(componentSet()))
    }

    @Test
    fun `属性位于 404 propstat 为明确缺失 ABSENT`() {
        val xml = davMultistatus(
            """<d:response><d:href>/cal/x/</d:href>
  <d:propstat><d:prop><d:displayname>x</d:displayname></d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat>
  <d:propstat><d:prop>${componentSet(comp("VEVENT"))}</d:prop><d:status>HTTP/1.1 404 Not Found</d:status></d:propstat>
</d:response>""",
        )
        assertEquals(ABSENT, declaredIn(xml))
        assertEquals(CollectionScope.ABSENT, scopeIn(xml))
    }

    @Test
    fun `属性位于 403 等失败 propstat 或资源级失败为 UNCHECKED`() {
        val forbidden = davMultistatus(
            """<d:response><d:href>/cal/x/</d:href>
  <d:propstat><d:prop>${componentSet(comp("VTODO"))}</d:prop><d:status>HTTP/1.1 403 Forbidden</d:status></d:propstat>
</d:response>""",
        )
        assertEquals(UNKNOWN, declaredIn(forbidden))
        assertEquals(CollectionScope.UNCHECKED, scopeIn(forbidden))
        val resourceForbidden = davMultistatus(
            """<d:response><d:href>/cal/x/</d:href><d:status>HTTP/1.1 403 Forbidden</d:status>
  <d:propstat><d:prop>${componentSet(comp("VTODO"))}</d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat>
</d:response>""",
        )
        assertEquals(UNKNOWN, declaredIn(resourceForbidden))
        assertEquals(CollectionScope.UNCHECKED, scopeIn(resourceForbidden))
    }

    @Test
    fun `同一属性出现在多个成功 propstat 为矛盾 UNCHECKED`() {
        val xml = davMultistatus(
            """<d:response><d:href>/cal/x/</d:href>
  <d:propstat><d:prop>${componentSet(comp("VTODO"))}</d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat>
  <d:propstat><d:prop>${componentSet(comp("VEVENT"))}</d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat>
</d:response>""",
        )
        assertEquals(UNKNOWN, declaredIn(xml))
        assertEquals(CollectionScope.UNCHECKED, scopeIn(xml))
    }

    @Test
    fun `只认直接子元素中的 comp`() {
        val nested = "<c:other>${comp("VEVENT")}</c:other>"
        assertEquals(UNKNOWN, declared(componentSet(nested)))
        assertEquals(VTODO_ONLY, declared(componentSet(comp("VTODO"), nested)))
    }

    @Test
    fun `属于其他命名空间的 comp 不算声明`() {
        assertEquals(UNKNOWN, declared("""<c:supported-calendar-component-set xmlns:x="DAV:"><x:comp name="VEVENT"/></c:supported-calendar-component-set>"""))
        assertEquals(UNKNOWN, declared("""<c:supported-calendar-component-set xmlns:x="http://apple.com/ns/ical/"><x:comp name="VEVENT"/><x:comp name="VTODO"/></c:supported-calendar-component-set>"""))
        assertEquals(VTODO_ONLY, declared("""<c:supported-calendar-component-set xmlns:x="DAV:"><x:comp name="VEVENT"/>${comp("VTODO")}</c:supported-calendar-component-set>"""))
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
    fun `集合证据路径：未限定命名空间或前缀未声明触发解析回退时一律 UNKNOWN，不得沿用宽松解析`() {
        // 未限定命名空间：属性与 comp 都没有命名空间
        val unqualified = """<?xml version="1.0"?>
<d:multistatus xmlns:d="DAV:">
  <d:response><d:href>/cal/x/</d:href>
    <d:propstat><d:prop><supported-calendar-component-set><comp name="VTODO"/></supported-calendar-component-set></d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat>
  </d:response>
</d:multistatus>"""
        assertEquals(UNKNOWN, strictDeclaredIn(unqualified))

        // 前缀未声明：命名空间感知解析失败后回退为非命名空间解析，回退结果的命名空间为空——宽松解析仍读出 BOTH，集合证据不得采信
        val undeclared = """<?xml version="1.0"?>
<D:multistatus xmlns:D="DAV:">
  <D:response><D:href>/cal/x/</D:href>
    <D:propstat><D:prop><C:supported-calendar-component-set><C:comp name="VEVENT"/><C:comp name="VTODO"/></C:supported-calendar-component-set></D:prop><D:status>HTTP/1.1 200 OK</D:status></D:propstat>
  </D:response>
</D:multistatus>"""
        assertEquals(BOTH, declaredIn(undeclared))
        assertEquals(UNKNOWN, strictDeclaredIn(undeclared))

        // 属性在 CalDAV 命名空间但 comp 未限定命名空间
        val mixedNamespaces = davMultistatus(davResponse("/cal/x/", """<c:supported-calendar-component-set><comp name="VTODO"/></c:supported-calendar-component-set>"""))
        assertEquals(UNKNOWN, strictDeclaredIn(mixedNamespaces))
    }

    private fun strictDeclaredIn(xml: String): RemoteCalendarComponents {
        val parsed = DavXml.parseMultistatus(xml)
        assertTrue("测试夹具不是有效的 multistatus", parsed.valid)
        return (parsed.first("/cal/x/") ?: throw AssertionError("测试夹具缺少 /cal/x/ 的 response")).declaredComponents()
    }

    @Test
    fun `外层 supported-calendar-component-set 命名空间错误时视为 UNKNOWN`() {
        val xml = davMultistatus(
            davResponse("/cal/x/", "<d:supported-calendar-component-set><c:comp name=\"VEVENT\"/></d:supported-calendar-component-set>"),
        )
        assertEquals(UNKNOWN, declaredIn(xml))
    }

    // ---- 严格核实：显式状态、CalDAV 命名空间、跨 propstat 冲突 ----

    @Test
    fun `propstat 缺失、空白或畸形状态时不得默认 200 采信，一律 UNCHECKED`() {
        fun response(statusLine: String) = davMultistatus(
            """<d:response><d:href>/cal/x/</d:href>
  <d:propstat><d:prop>${componentSet(comp("VTODO"))}</d:prop>$statusLine</d:propstat>
</d:response>""",
        )
        val missing = response("")
        assertEquals(UNKNOWN, declaredIn(missing))
        assertEquals(CollectionScope.UNCHECKED, scopeIn(missing))
        val blank = response("<d:status>   </d:status>")
        assertEquals(UNKNOWN, declaredIn(blank))
        assertEquals(CollectionScope.UNCHECKED, scopeIn(blank))
        val malformed = response("<d:status>HTTP/1.1 OK</d:status>")
        assertEquals(UNKNOWN, declaredIn(malformed))
        assertEquals(CollectionScope.UNCHECKED, scopeIn(malformed))
    }

    @Test
    fun `404 分支只认 CalDAV 命名空间，外来命名空间的同名属性不构成 ABSENT`() {
        // DAV: 命名空间下的同名属性
        val davNs = davMultistatus(
            """<d:response><d:href>/cal/x/</d:href>
  <d:propstat><d:prop><d:supported-calendar-component-set/></d:prop><d:status>HTTP/1.1 404 Not Found</d:status></d:propstat>
</d:response>""",
        )
        assertEquals(UNKNOWN, declaredIn(davNs))
        assertEquals(CollectionScope.UNCHECKED, scopeIn(davNs))
        // 厂商命名空间下的同名属性
        val vendorNs = davMultistatus(
            """<d:response><d:href>/cal/x/</d:href>
  <d:propstat><d:prop><x:supported-calendar-component-set xmlns:x="http://apple.com/ns/ical/"/></d:prop><d:status>HTTP/1.1 404 Not Found</d:status></d:propstat>
</d:response>""",
        )
        assertEquals(UNKNOWN, declaredIn(vendorNs))
        assertEquals(CollectionScope.UNCHECKED, scopeIn(vendorNs))
        // 前缀未声明时退化为非命名空间解析（命名空间为空）：与 200 分支一致，仍按 CalDAV 属性处理
        val noNs = """<?xml version="1.0"?>
<D:multistatus xmlns:D="DAV:">
  <D:response>
    <D:href>/cal/x/</D:href>
    <D:propstat><D:prop><C:supported-calendar-component-set/></D:prop><D:status>HTTP/1.1 404 Not Found</D:status></D:propstat>
  </D:response>
</D:multistatus>"""
        assertEquals(ABSENT, declaredIn(noNs))
        // 404 propstat 里属性带内容：RFC 4918 规定 404 propstat 的属性值无意义，显式状态才是证据，仍按明确缺失处理
        val nonEmpty = davMultistatus(
            """<d:response><d:href>/cal/x/</d:href>
  <d:propstat><d:prop>${componentSet(comp("VTODO"))}</d:prop><d:status>HTTP/1.1 404 Not Found</d:status></d:propstat>
</d:response>""",
        )
        assertEquals(ABSENT, declaredIn(nonEmpty))
    }

    @Test
    fun `同一属性跨 propstat 冲突时一律 UNCHECKED，不同属性分属多个成功 propstat 仍可读取`() {
        // 200 与 403 并存：不得优先采信 200
        val conflict403 = davMultistatus(
            """<d:response><d:href>/cal/x/</d:href>
  <d:propstat><d:prop>${componentSet(comp("VTODO"))}</d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat>
  <d:propstat><d:prop>${componentSet(comp("VEVENT"))}</d:prop><d:status>HTTP/1.1 403 Forbidden</d:status></d:propstat>
</d:response>""",
        )
        assertEquals(UNKNOWN, declaredIn(conflict403))
        assertEquals(CollectionScope.UNCHECKED, scopeIn(conflict403))
        // 200 与 404 并存同样是矛盾证据
        val conflict404 = davMultistatus(
            """<d:response><d:href>/cal/x/</d:href>
  <d:propstat><d:prop>${componentSet(comp("VTODO"))}</d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat>
  <d:propstat><d:prop><c:supported-calendar-component-set/></d:prop><d:status>HTTP/1.1 404 Not Found</d:status></d:propstat>
</d:response>""",
        )
        assertEquals(UNKNOWN, declaredIn(conflict404))
        // 同一 propstat 内重复出现也是矛盾
        val duplicated = davMultistatus(
            """<d:response><d:href>/cal/x/</d:href>
  <d:propstat><d:prop>${componentSet(comp("VTODO"))}${componentSet(comp("VEVENT"))}</d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat>
</d:response>""",
        )
        assertEquals(UNKNOWN, declaredIn(duplicated))
        // 合法场景：不同属性分属多个成功 propstat
        val split = davMultistatus(
            """<d:response><d:href>/cal/x/</d:href>
  <d:propstat><d:prop><d:displayname>x</d:displayname></d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat>
  <d:propstat><d:prop>${componentSet(comp("VTODO"))}</d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat>
  <d:propstat><d:prop><d:getetag/></d:prop><d:status>HTTP/1.1 404 Not Found</d:status></d:propstat>
</d:response>""",
        )
        assertEquals(VTODO_ONLY, declaredIn(split))
        assertEquals(CollectionScope.ONLY, scopeIn(split))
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
        assertEquals(listOf(VEVENT, VTODO_ONLY, BOTH, UNKNOWN, OTHER, UNKNOWN), result.calendars.map { it.declaredComponents })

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

    private fun scopeOf(vararg props: String): CollectionScope = scopeIn(davMultistatus(davResponse("/cal/x/", *props)))

    private fun declaredIn(xml: String): RemoteCalendarComponents = evidenceOf(xml).toRemoteComponents()

    private fun scopeIn(xml: String): CollectionScope = evidenceOf(xml).toCollectionScope()

    private fun evidenceOf(xml: String): ComponentEvidence {
        val parsed = DavXml.parseMultistatus(xml)
        assertTrue("测试夹具不是有效的 multistatus", parsed.valid)
        val element = parsed.first("/cal/x/") ?: throw AssertionError("测试夹具缺少 /cal/x/ 的 response")
        return parseComponentEvidence(element)
    }
}
