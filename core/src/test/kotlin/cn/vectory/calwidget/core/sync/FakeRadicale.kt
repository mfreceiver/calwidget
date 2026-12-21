package cn.vectory.calwidget.core.sync

import cn.vectory.calwidget.core.caldav.EtagNormalizer
import cn.vectory.calwidget.core.caldav.DavXml
import java.io.StringReader
import javax.xml.parsers.DocumentBuilderFactory
import org.xml.sax.InputSource
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Collections
import java.util.concurrent.atomic.AtomicLong

/**
 * 内存版 Radicale 风格 CalDAV 服务器（基于 MockWebServer `Dispatcher`），仅供同步引擎测试使用。
 *
 * - 发现链：`/.well-known/caldav`（可 301 到 `/user/`）→ `current-user-principal`（`/principals/user/`）→ `calendar-home-set`（`/user/`）→ Depth 1 集合列表；
 * - 每个日历维护资源表与墓碑表，所有写操作推进一个全局计数器；`sync-collection` 按 token（计数器值）增量返回，
 *  带未知 token 或被 [rejectSyncTokenStatus] 拒绝时返回 `valid-sync-token` 错误；
 * - `getctag` 由资源与墓碑的最新变更号计算（[freezeCtag] 为 true 时固定不变）；
 * - `PUT` 尊重 `If-None-Match: *` / `If-Match`，成功返回强 ETag（[omitEtagOnPut] 时省略，客户端需 PROPFIND 回查）；
 * - 故障注入：[beforeResponse] 返回非 null 时覆盖正常响应（503、`SocketPolicy.NO_RESPONSE` 等），但请求已按正常流程处理。
 */
class FakeRadicale {

    class Resource(var ics: String, var etag: String, var changedAt: Long)

    class FakeCalendar(
        val path: String,
        val displayName: String,
        val writable: Boolean = true,
        val color: String? = null,
        /** `supported-calendar-component-set` 里宣告的组件（如 `listOf("VTODO")`）；为空则不宣告该属性。 */
        val components: List<String> = emptyList(),
        /**
         * 为 true 时把 `supported-calendar-component-set` 放在单独的 404 propstat 里（服务器明确表示不支持该属性，
         * 即协议允许全部组件 → ABSENT 证据）；与 [components] 为空（完全省略属性 → UNKNOWN）区分。
         */
        val componentSetAbsent: Boolean = false,
    ) {
        /** href（以 `/` 开头的绝对路径）→ 资源。 */
        val resources = linkedMapOf<String, Resource>()

        /** 已删除资源的墓碑：href → 删除时的计数器值。 */
        val tombstones = linkedMapOf<String, Long>()
    }

    val server = MockWebServer()

    /** calendar 路径（如 `/user/work/`）→ 日历。 */
    val calendars = linkedMapOf<String, FakeCalendar>()

    var redirectWellKnown = true
    var omitPrivileges = false

    /** PUT 成功时不返回 ETag，模拟必须 PROPFIND Depth 0 回查的服务器。 */
    var omitEtagOnPut = false

    /** [true] 时 GET 的响应不带 `ETag`（客户端需改用 PROPFIND 回查）。 */
    var omitEtagOnGet = false

    /** 是否在集合元数据里宣告 `sync-token`。 */
    var advertiseSyncToken = true

    /** 非 null 时对 `sync-collection` 一律返回该状态码（如 405，表示不支持）。 */
    var syncCollectionStatus: Int? = null

    /** 非 null 时对带 token 的 `sync-collection` 一律返回该状态码（403 / 412，`valid-sync-token`）。 */
    var rejectSyncTokenStatus: Int? = null

    /** 为 true 时 getctag 恒定不变（模拟「内容变了但 ctag 没变」的服务器）。 */
    var freezeCtag = false

    /** 故障注入钩子：返回非 null 的响应将覆盖正常响应（请求已按正常流程处理完毕）。 */
    var beforeProcessing: ((RecordedRequest) -> MockResponse?)? = null

    var beforeResponse: ((RecordedRequest) -> MockResponse?)? = null

    /** 收到的全部请求（线程安全）。 */
    val requestLog: MutableList<RecordedRequest> = Collections.synchronizedList(mutableListOf())

    private val counter = AtomicLong(1)

    /** 服务器根 URL（无尾随 `/`），作为账户 `serverUrl`。 */
    val baseUrl: String get() = server.url("/").toString().trimEnd('/')

    fun start() {
        server.dispatcher = Handler()
        server.start()
    }

    fun shutdown() {
        server.shutdown()
    }

    @Synchronized
    fun addCalendar(
        path: String,
        displayName: String,
        writable: Boolean = true,
        color: String? = null,
        components: List<String> = emptyList(),
        componentSetAbsent: Boolean = false,
    ): FakeCalendar {
        require(path.startsWith("/") && path.endsWith("/")) { "calendar path must be like /user/work/" }
        return FakeCalendar(path, displayName, writable, color, components, componentSetAbsent).also { calendars[path] = it }
    }

    /** 直接写入远端资源（模拟其他客户端的修改），name 形如 `abc.ics`。 */
    @Synchronized
    fun putResource(calendarPath: String, name: String, ics: String): Resource {
        val cal = calendars.getValue(calendarPath)
        val href = cal.path + name
        val resource = Resource(ics, "e${counter.incrementAndGet()}", counter.get())
        cal.resources[href] = resource
        cal.tombstones.remove(href)
        return resource
    }

    /** 直接删除远端资源（留下墓碑供增量同步上报 404）。 */
    @Synchronized
    fun deleteResource(calendarPath: String, name: String) {
        val cal = calendars.getValue(calendarPath)
        val href = cal.path + name
        if (cal.resources.remove(href) != null) cal.tombstones[href] = counter.incrementAndGet()
    }

    @Synchronized
    fun resource(calendarPath: String, name: String): Resource? = calendars[calendarPath]?.resources?.get(calendarPath + name)

    @Synchronized
    fun resources(calendarPath: String): List<Resource> = calendars[calendarPath]?.resources?.values?.toList().orEmpty()

    @Synchronized
    fun resourceCount(calendarPath: String): Int = calendars[calendarPath]?.resources?.size ?: 0

    fun requests(method: String): List<RecordedRequest> = synchronized(requestLog) { requestLog.filter { it.method == method } }

    fun clearLog() = synchronized(requestLog) { requestLog.clear() }

    // ---------------------------------------------------------------------------------------------
    // 请求处理
    // ---------------------------------------------------------------------------------------------

    private inner class Handler : Dispatcher() {
        override fun dispatch(request: RecordedRequest): MockResponse {
            requestLog += request
            beforeProcessing?.invoke(request)?.let { return it }
            val response = handle(request)
            return beforeResponse?.invoke(request) ?: response
        }
    }

    @Synchronized
    private fun handle(request: RecordedRequest): MockResponse {
        val path = request.requestUrl?.encodedPath ?: request.path.orEmpty().substringBefore('?')
        val body = request.body.clone().readUtf8()
        return when (request.method) {
            "OPTIONS" -> MockResponse().setResponseCode(200).setHeader("DAV", "1, 2, 3, calendar-access, sync-collection")
            "PROPFIND" -> propfind(path, request.getHeader("Depth"), body)
            "REPORT" -> report(path, body)
            "GET" -> get(path)
            "PUT" -> put(path, body, request)
            "DELETE" -> delete(path, request)
            else -> MockResponse().setResponseCode(405)
        }
    }

    private fun propfind(path: String, depth: String?, body: String): MockResponse = when {
        path == WELL_KNOWN ->
            if (redirectWellKnown) MockResponse().setResponseCode(301).setHeader("Location", PRINCIPAL)
            else xml(200, multistatus(response(PRINCIPAL, "<d:current-user-principal><d:href>$PRINCIPAL</d:href></d:current-user-principal>")))

        path == PRINCIPAL && asksFor(body, DavXml.NS_CALDAV, "calendar-home-set") ->
            xml(200, multistatus(response(PRINCIPAL, "<c:calendar-home-set><d:href>$HOME_SET</d:href></c:calendar-home-set>")))

        path == PRINCIPAL && asksFor(body, DavXml.NS_DAV, "current-user-principal") ->
            xml(200, multistatus(response(PRINCIPAL, "<d:current-user-principal><d:href>$PRINCIPAL</d:href></d:current-user-principal>")))

        path == HOME_SET && depth == "1" -> xml(207, multistatus(homeSetResponse(), *calendars.values.map { calendarResponse(it, full = true) }.toTypedArray()))

        calendars[path] != null && depth == "0" -> calendarMeta(path, body)

        depth == "0" && resourceAt(path) != null ->
            xml(207, multistatus(response(path, "<d:getetag>\"${resourceAt(path)!!.etag}\"</d:getetag>")))

        else -> MockResponse().setResponseCode(404)
    }

    private fun asksFor(body: String, namespace: String, name: String): Boolean {
        if (body.isBlank()) return false
        val builder = DocumentBuilderFactory.newInstance().apply {
            isNamespaceAware = true
            setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
        }.newDocumentBuilder()
        return builder.parse(InputSource(StringReader(body))).getElementsByTagNameNS(namespace, name).length > 0
    }

    /** 任意日历下位于 [path] 的资源。 */
    fun resourceAt(path: String): Resource? = calendars.values.firstNotNullOfOrNull { it.resources[path] }

    private fun calendarMeta(path: String, body: String): MockResponse {
        val cal = calendars.getValue(path)
        val props = buildString {
            if (body.contains("getctag")) append("<cs:getctag>${ctag(cal)}</cs:getctag>")
            if (body.contains("sync-token") && advertiseSyncToken) append("<d:sync-token>${counter.get()}</d:sync-token>")
            if (body.contains("getetag")) append("<d:getetag>\"${ctag(cal)}\"</d:getetag>")
        }
        return xml(207, multistatus(response(path, props)))
    }

    private fun report(path: String, body: String): MockResponse {
        val cal = calendars[path] ?: return MockResponse().setResponseCode(404)
        if (body.contains("sync-collection")) {
            syncCollectionStatus?.let { return status(it, ERROR_UNSUPPORTED) }
            val token = SYNC_TOKEN.find(body)?.groupValues?.get(1)?.trim()
            val rejectStatus = rejectSyncTokenStatus
            if (token != null && rejectStatus != null) return status(rejectStatus, ERROR_VALID_SYNC_TOKEN)
            val since = token?.toLongOrNull()
            if (token != null && (since == null || since > counter.get())) return status(403, ERROR_VALID_SYNC_TOKEN)
            val responses = buildList {
                cal.resources.forEach { (href, res) -> if (since == null || res.changedAt > since) add(itemResponse(href, res)) }
                cal.tombstones.forEach { (href, at) -> if (since == null || at > since) add(responseStatus(href, "HTTP/1.1 404 Not Found")) }
                add(response(cal.path, "<d:sync-token>${counter.get()}</d:sync-token>"))
            }
            return xml(207, multistatus(*responses.toTypedArray()))
        }
        if (body.contains("calendar-query")) {
            // 时间窗退回：只返回开始日期不早于窗口起点 400 天以内的事件
            val windowStart = TIME_RANGE_START.find(body)?.groupValues?.get(1)?.let { LocalDate.parse(it, DateTimeFormatter.BASIC_ISO_DATE) }
            val responses = cal.resources.filter { (_, res) ->
                windowStart == null || icsStartDate(res.ics)?.let { !it.isBefore(windowStart.minusDays(400)) } == true
            }.map { (href, res) -> itemResponse(href, res) }
            return xml(207, multistatus(*responses.toTypedArray()))
        }
        return status(403, ERROR_UNSUPPORTED)
    }

    private fun get(path: String): MockResponse {
        val res = resourceAt(path) ?: return if (calendars[path] != null) MockResponse().setResponseCode(200) else MockResponse().setResponseCode(404)
        val response = MockResponse().setResponseCode(200)
        if (!omitEtagOnGet) response.setHeader("ETag", "\"${res.etag}\"")
        return response.setHeader("Content-Type", "text/calendar; charset=utf-8")
            .setBody(res.ics)
    }

    private fun put(path: String, body: String, request: RecordedRequest): MockResponse {
        val cal = calendars.values.firstOrNull { path.startsWith(it.path) } ?: return MockResponse().setResponseCode(404)
        if (!cal.writable) return MockResponse().setResponseCode(403)
        val existing = cal.resources[path]
        if (request.getHeader("If-None-Match") == "*" && existing != null) return MockResponse().setResponseCode(412)
        val ifMatch = request.getHeader("If-Match")?.let(EtagNormalizer::normalize)
        if (ifMatch != null && (existing == null || existing.etag != ifMatch)) return MockResponse().setResponseCode(412)
        val resource = Resource(body, "e${counter.incrementAndGet()}", counter.get())
        cal.resources[path] = resource
        cal.tombstones.remove(path)
        val response = MockResponse().setResponseCode(if (existing == null) 201 else 204)
        if (!omitEtagOnPut) response.setHeader("ETag", "\"${resource.etag}\"")
        return response
    }

    private fun delete(path: String, request: RecordedRequest): MockResponse {
        val res = resourceAt(path) ?: return MockResponse().setResponseCode(404)
        val ifMatch = request.getHeader("If-Match")?.let(EtagNormalizer::normalize)
        if (ifMatch != null && res.etag != ifMatch) return MockResponse().setResponseCode(412)
        calendars.values.first { it.resources.remove(path) != null }.tombstones[path] = counter.incrementAndGet()
        return MockResponse().setResponseCode(204)
    }

    // ---------------------------------------------------------------------------------------------
    // XML 构造
    // ---------------------------------------------------------------------------------------------

    private fun ctag(cal: FakeCalendar): String {
        if (freezeCtag) return "ctag-frozen"
        val latest = (cal.resources.values.maxOfOrNull { it.changedAt } ?: 0L)
            .coerceAtLeast(cal.tombstones.values.maxOfOrNull { it } ?: 0L)
        return "ctag-$latest"
    }

    private fun homeSetResponse() = response(HOME_SET, "<d:resourcetype><d:collection/></d:resourcetype>")

    private fun calendarResponse(cal: FakeCalendar, full: Boolean): String {
        val privileges = if (cal.writable) "<d:privilege><d:write/></d:privilege>" else "<d:privilege><d:read/></d:privilege>"
        val props = buildString {
            append("<d:resourcetype><d:collection/><c:calendar/></d:resourcetype>")
            append("<d:displayname>${escape(cal.displayName)}</d:displayname>")
            if (full) {
                if (!omitPrivileges) append("<d:current-user-privilege-set>$privileges</d:current-user-privilege-set>")
                cal.color?.let { append("<c:calendar-color>$it</c:calendar-color>") }
                if (cal.components.isNotEmpty() && !cal.componentSetAbsent) {
                    append("<c:supported-calendar-component-set>")
                    cal.components.forEach { append("<c:comp name=\"$it\"/>") }
                    append("</c:supported-calendar-component-set>")
                }
            }
            append("<cs:getctag>${ctag(cal)}</cs:getctag>")
            if (advertiseSyncToken) append("<d:sync-token>${counter.get()}</d:sync-token>")
        }
        return if (cal.componentSetAbsent && full) {
            "<d:response><d:href>${cal.path}</d:href>" +
                "<d:propstat><d:prop>$props</d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat>" +
                "<d:propstat><d:prop><c:supported-calendar-component-set/></d:prop><d:status>HTTP/1.1 404 Not Found</d:status></d:propstat>" +
                "</d:response>"
        } else {
            response(cal.path, props)
        }
    }

    private fun itemResponse(href: String, res: Resource) =
        response(href, "<d:getetag>\"${res.etag}\"</d:getetag><d:getlastmodified>Thu, 01 Jan 2026 00:00:00 GMT</d:getlastmodified>" +
            "<c:calendar-data>${escape(res.ics)}</c:calendar-data>")

    private fun multistatus(vararg responses: String) = """<?xml version="1.0" encoding="utf-8"?>
<d:multistatus xmlns:d="DAV:" xmlns:c="urn:ietf:params:xml:ns:caldav" xmlns:cs="http://calendarserver.org/ns/">${responses.joinToString("")}</d:multistatus>"""

    private fun response(href: String, props: String) =
        "<d:response><d:href>$href</d:href><d:propstat><d:prop>$props</d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response>"

    private fun responseStatus(href: String, status: String) = "<d:response><d:href>$href</d:href><d:status>$status</d:status></d:response>"

    private fun escape(text: String) = text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")

    private fun xml(code: Int, body: String) =
        MockResponse().setResponseCode(code).setHeader("Content-Type", "application/xml; charset=utf-8").setBody(body)

    private fun status(code: Int, errorBody: String) = xml(code, errorBody)

    private fun icsStartDate(ics: String): LocalDate? {
        val m = DTSTART.find(ics) ?: return null
        return runCatching { LocalDate.of(m.groupValues[1].toInt(), m.groupValues[2].toInt(), m.groupValues[3].toInt()) }.getOrNull()
    }

    companion object {
        const val WELL_KNOWN = "/.well-known/caldav"
        const val PRINCIPAL = "/principals/user/"
        const val HOME_SET = "/user/"

        private val SYNC_TOKEN = Regex("""<d:sync-token>(.*?)</d:sync-token>""")
        private val TIME_RANGE_START = Regex("""time-range\s+start="(\d{8})""")
        private val DTSTART = Regex("""(?m)^DTSTART(?:;[^:\r\n]*)?:(\d{4})(\d{2})(\d{2})""")

        private const val ERROR_VALID_SYNC_TOKEN = """<?xml version="1.0" encoding="utf-8"?>
<d:error xmlns:d="DAV:" xmlns:c="urn:ietf:params:xml:ns:caldav"><d:valid-sync-token/></d:error>"""

        private const val ERROR_UNSUPPORTED = """<?xml version="1.0" encoding="utf-8"?>
<d:error xmlns:d="DAV:" xmlns:c="urn:ietf:params:xml:ns:caldav"><d:supported-report/></d:error>"""
    }
}
