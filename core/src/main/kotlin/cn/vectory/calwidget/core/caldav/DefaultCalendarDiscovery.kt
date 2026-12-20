package cn.vectory.calwidget.core.caldav

import cn.vectory.calwidget.core.sync.CalDavCredentials
import java.io.IOException
import java.time.ZoneId
import javax.net.ssl.SSLException
import kotlinx.coroutines.CancellationException
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import cn.vectory.calwidget.core.model.CalendarColor
import org.w3c.dom.Element

private const val WELL_KNOWN_CALDAV_PATH = "/.well-known/caldav"

private const val PRINCIPAL_PROPFIND =
    """<?xml version="1.0" encoding="utf-8"?><d:propfind xmlns:d="DAV:"><d:prop><d:current-user-principal/></d:prop></d:propfind>"""

private const val HOME_SET_PROPFIND =
    """<?xml version="1.0" encoding="utf-8"?><d:propfind xmlns:d="DAV:" xmlns:c="urn:ietf:params:xml:ns:caldav"><d:prop><c:calendar-home-set/></d:prop></d:propfind>"""

/**
 * 同时请求 CalDAV 与 Apple 命名空间的颜色、CalendarServer 的 getctag 与 DAV sync-token、以及 CalDAV 的
 * `supported-calendar-component-set`（RFC 4791 §5.2.3，声明日历集合支持 VEVENT / VTODO）；缺失的属性由 404 propstat 表达。
 */
private const val CALENDAR_PROPS_PROPFIND =
    """<?xml version="1.0" encoding="utf-8"?><d:propfind xmlns:d="DAV:" xmlns:c="urn:ietf:params:xml:ns:caldav" xmlns:cs="http://calendarserver.org/ns/" xmlns:ical="http://apple.com/ns/ical/"><d:prop><d:displayname/><d:resourcetype/><d:current-user-privilege-set/><c:calendar-color/><ical:calendar-color/><cs:getctag/><d:sync-token/><c:supported-calendar-component-set/></d:prop></d:propfind>"""

/** 出现任一即视为远端可写的权限 local name。 */
private val WRITABLE_PRIVILEGES = listOf("write", "write-content", "all")
/** 把远端 `calendar-color` 归一化为大写 `#RRGGBB`（规则见 [CalendarColor.fromCalDav]，那是唯一来源）。 */
fun normalizeCalendarColor(raw: String?): String? = CalendarColor.fromCalDav(raw)

/**
 * 解析 `supported-calendar-component-set`（RFC 4791 §5.2.3）：只看属性元素的**直接** `comp` 子元素
 * （CalDAV 命名空间；前缀未声明时 [DavXml] 退化为非命名空间解析，命名空间为空，此时按 local name 匹配），
 * `name` 属性转大写。
 * 属性缺失、没有任何 `comp`、或声明的组件里不含 `VEVENT` / `VTODO`（如只有 `VJOURNAL`）一律为 [RemoteCalendarComponents.UNKNOWN]：
 * 服务器没有显式声明就不能默认按 VEVENT 处理。
 */
internal fun parseDeclaredComponents(prop: DavProp?): RemoteCalendarComponents {
    if (prop == null) return RemoteCalendarComponents.UNKNOWN
    if (!prop.namespace.isNullOrEmpty() && prop.namespace != DavXml.NS_CALDAV) return RemoteCalendarComponents.UNKNOWN
    val declared = HashSet<String>()
    val children = prop.element.childNodes
    for (i in 0 until children.length) {
        val child = children.item(i) as? Element ?: continue
        if (!child.isCalDavComp()) continue
        child.getAttribute("name").trim().uppercase().takeIf { it.isNotEmpty() }?.let(declared::add)
    }
    val events = "VEVENT" in declared
    val todos = "VTODO" in declared
    return when {
        events && todos -> RemoteCalendarComponents.BOTH
        events -> RemoteCalendarComponents.VEVENT
        todos -> RemoteCalendarComponents.VTODO
        else -> RemoteCalendarComponents.UNKNOWN
    }
}

/** 是否为 CalDAV 命名空间的 `comp`（local name 大小写不敏感；命名空间为空视为未声明前缀的非命名空间解析结果）。 */
private fun Element.isCalDavComp(): Boolean {
    val name = localName ?: nodeName.substringAfter(':', nodeName)
    if (!name.equals("comp", ignoreCase = true)) return false
    val namespace = namespaceURI
    return namespace.isNullOrEmpty() || namespace == DavXml.NS_CALDAV
}

/** 账户向导与同步引擎共用日历发现链。 */
class DefaultCalendarDiscovery(
    private val clientFactory: (CalDavCredentials) -> CalDavClient = { credentials ->
        OkHttpCalDavClient(credentials.serverUrl, credentials.username, credentials.password)
    },
    systemZone: ZoneId? = null,
    private val zoneProvider: () -> ZoneId = { systemZone ?: ZoneId.systemDefault() },
) : CalendarDiscovery {
    constructor(
        clientFactory: (serverUrl: String, username: String, password: String) -> CalDavClient,
        systemZone: ZoneId? = null,
        zoneProvider: () -> ZoneId = { systemZone ?: ZoneId.systemDefault() },
    ) : this({ credentials -> clientFactory(credentials.serverUrl, credentials.username, credentials.password) }, systemZone, zoneProvider)

    override suspend fun discover(serverUrl: String, username: String, password: String): DiscoveryOutcome {
        val base = normalizeServerUrl(serverUrl) ?: return discoveryFailure(DiscoveryFailure.PATH)
        return try {
            // 发现链仅消费集合元数据；当前时区供本次操作采样，无需转换服务器属性。
            zoneProvider()
            discoverCalendars(clientFactory(CalDavCredentials(base.toString(), username, password)), base.toString())
        } catch (e: Exception) {
            classifyDiscoveryException(e)
        }
    }
}

internal suspend fun discoverCalendars(client: CalDavClient, serverUrl: String): DiscoveryOutcome {
    val base = normalizeServerUrl(serverUrl) ?: return discoveryFailure(DiscoveryFailure.PATH)
    return try {
        DiscoverySearch(client, base).search()
    } catch (e: Exception) {
        classifyDiscoveryException(e)
    }
}

private fun normalizeServerUrl(raw: String): HttpUrl? =
    raw.trim().toHttpUrlOrNull()?.newBuilder()?.username("")?.password("")?.query(null)?.fragment(null)?.build()

private class DiscoverySearch(private val client: CalDavClient, private val base: HttpUrl) {
    private val failures = mutableListOf<DiscoveryOutcome.Failure>()

    suspend fun search(): DiscoveryOutcome {
        val candidates = listOf(
            base.newBuilder().encodedPath(base.encodedPath.trimEnd('/') + WELL_KNOWN_CALDAV_PATH).build(),
            base.newBuilder().encodedPath(WELL_KNOWN_CALDAV_PATH).build(),
        ).distinct()
        for (candidate in candidates) {
            val principalResponse = request(candidate, 0, PRINCIPAL_PROPFIND) ?: continue
            val principal = principalResponse.propertyHref("current-user-principal")
                ?: principalResponse.url.encodedPath.takeUnless { sameCollection(it, candidate.encodedPath) }
                ?: principalResponse.entries.firstOrNull()?.second?.takeUnless { sameCollection(it, candidate.encodedPath) }
                ?: continue
            val homeResponse = request(checkNotNull(base.resolve(principal)), 0, HOME_SET_PROPFIND) ?: continue
            val home = homeResponse.propertyHref("calendar-home-set") ?: continue
            val listing = request(checkNotNull(base.resolve(home)), 1, CALENDAR_PROPS_PROPFIND) ?: continue
            val calendars = listing.calendars()
            if (calendars.isNotEmpty()) {
                return DiscoveryOutcome.Success(DiscoveryResult(principal, home, calendars, DiscoveryResult.Route.WELL_KNOWN_CHAIN))
            }
            failures += discoveryFailure(DiscoveryFailure.NO_CALENDARS)
        }

        val userUrl = base.newBuilder().encodedPath(base.encodedPath.trimEnd('/') + "/").build()
        for (depth in listOf(1, 0)) {
            val listing = request(userUrl, depth, CALENDAR_PROPS_PROPFIND) ?: continue
            val calendars = listing.calendars()
            val self = calendars.firstOrNull { sameCollection(it.href, listing.url.encodedPath) }
            if (self != null) {
                return DiscoveryOutcome.Success(DiscoveryResult(null, null, listOf(self), DiscoveryResult.Route.USER_URL_SINGLE_COLLECTION))
            }
            if (depth == 1 && calendars.isNotEmpty()) {
                return DiscoveryOutcome.Success(DiscoveryResult(null, listing.url.encodedPath, calendars, DiscoveryResult.Route.USER_URL_DEPTH1))
            }
            failures += discoveryFailure(DiscoveryFailure.NO_CALENDARS)
        }
        return failures.firstOrNull { it.failure == DiscoveryFailure.NETWORK }
            ?: failures.firstOrNull { it.failure == DiscoveryFailure.NO_CALENDARS }
            ?: failures.firstOrNull { it.failure == DiscoveryFailure.PARSE }
            ?: failures.firstOrNull { it.httpStatus == 403 || it.httpStatus == 405 }
            ?: failures.lastOrNull()
            ?: discoveryFailure(DiscoveryFailure.PATH)
    }

    private suspend fun request(start: HttpUrl, depth: Int, body: String): Listing? {
        var url = start
        repeat(OkHttpCalDavClient.MAX_REDIRECTS + 1) {
            val response = client.propfind(url.toString(), depth, body)
            val landing = response.finalUrl?.let { sameOriginUrl(url, it) } ?: url
            val location = response.header("Location")
            if (response.isRedirect && location != null) {
                url = sameOriginUrl(landing, location)
                return@repeat
            }
            if (response.code == 401 || response.code == 407) {
                throw DiscoveryAbort(discoveryFailure(DiscoveryFailure.AUTH, response.code))
            }
            if (!response.isSuccess) {
                val kind = when (response.code) {
                    404 -> DiscoveryFailure.NOT_FOUND
                    408, 429, in 500..599 -> DiscoveryFailure.NETWORK
                    else -> DiscoveryFailure.PATH
                }
                failures += discoveryFailure(kind, response.code)
                return null
            }
            val parsed = DavXml.parseMultistatus(response.body)
            if (!parsed.valid) {
                failures += discoveryFailure(DiscoveryFailure.PARSE, response.code)
                return null
            }
            val entries = parsed.responses.mapNotNull { item ->
                if (item.status != null && item.status !in 200..299) return@mapNotNull null
                collectionHref(item.href, landing)?.let { item to it }
            }
            return Listing(landing, entries)
        }
        throw DiscoveryAbort(discoveryFailure(DiscoveryFailure.PATH))
    }

    private fun sameOriginUrl(from: HttpUrl, value: String): HttpUrl {
        val url = from.resolve(value)
        if (url == null || OkHttpCalDavClient.originOf(url) != OkHttpCalDavClient.originOf(base)) {
            throw DiscoveryAbort(discoveryFailure(DiscoveryFailure.PATH, unsafeRedirect = true))
        }
        return url
    }

    private class Listing(val url: HttpUrl, val entries: List<Pair<DavResponseElement, String>>) {
        fun propertyHref(name: String): String? = entries.firstNotNullOfOrNull { (element, _) ->
            element.prop(name)?.childTexts("href")?.firstNotNullOfOrNull { collectionHref(it, url) }
        }

        fun calendars(): List<DiscoveredCalendar> = entries.mapNotNull { (element, href) ->
            if (element.prop("resourcetype")?.hasDescendant(DavXml.NS_CALDAV, "calendar") != true) return@mapNotNull null
            val privileges = element.prop("current-user-privilege-set")
            val permission = when {
                privileges == null -> RemoteCalendarPermission.UNKNOWN
                WRITABLE_PRIVILEGES.any { privileges.hasDescendant(DavXml.NS_DAV, it) } -> RemoteCalendarPermission.WRITABLE
                else -> RemoteCalendarPermission.READ_ONLY
            }
            DiscoveredCalendar(
                href, element.prop("displayname")?.text() ?: HrefNormalizer.decoded(href).trimEnd('/').substringAfterLast('/').ifBlank { null },
                normalizeCalendarColor(element.prop("calendar-color")?.text()),
                element.prop("getctag")?.text(), element.prop("sync-token")?.text(),
                permission == RemoteCalendarPermission.WRITABLE, permission,
                parseDeclaredComponents(element.prop("supported-calendar-component-set")),
            )
        }.distinctBy { it.href }
    }
}

private fun sameCollection(a: String, b: String): Boolean = a.trimEnd('/') == b.trimEnd('/')

private fun collectionHref(value: String, base: HttpUrl): String? =
    HrefNormalizer.canonicalize(value, base.toString())?.let { it.trimEnd('/') + "/" }

private class DiscoveryAbort(val outcome: DiscoveryOutcome.Failure) : Exception()

private fun classifyDiscoveryException(e: Exception): DiscoveryOutcome.Failure = when {
    e is CancellationException -> throw e
    e is DiscoveryAbort -> e.outcome
    e is CalDavException && e.kind == CalDavFailure.REDIRECT -> discoveryFailure(DiscoveryFailure.PATH, unsafeRedirect = true)
    generateSequence<Throwable>(e) { it.cause }.take(16).any { it is SSLException } -> discoveryFailure(DiscoveryFailure.TLS)
    generateSequence<Throwable>(e) { it.cause }.take(16).any { it is IOException } ||
        e is CalDavException && e.kind == CalDavFailure.NETWORK -> discoveryFailure(DiscoveryFailure.NETWORK)
    else -> discoveryFailure(DiscoveryFailure.PATH)
}

private fun discoveryFailure(
    failure: DiscoveryFailure,
    status: Int? = null,
    unsafeRedirect: Boolean = false,
): DiscoveryOutcome.Failure {
    val reason = when (failure) {
        DiscoveryFailure.AUTH -> "服务器拒绝验证账户"
        DiscoveryFailure.NETWORK -> "无法连接服务器"
        DiscoveryFailure.TLS -> "服务器证书校验失败"
        DiscoveryFailure.NOT_FOUND -> "未找到 CalDAV 服务"
        DiscoveryFailure.PATH -> if (unsafeRedirect) "服务器的跨源或降级重定向已被拒绝" else "未找到可用的日历发现路径"
        DiscoveryFailure.PARSE -> "服务器返回的内容不是有效的 DAV 响应"
        DiscoveryFailure.NO_CALENDARS -> "未发现可同步日历"
    }
    return DiscoveryOutcome.Failure(failure, reason + (status?.let { "（HTTP $it）" } ?: ""), status, unsafeRedirect)
}
