package cn.vectory.calwidget.core.caldav

import cn.vectory.calwidget.core.sync.CalDavCredentials
import java.io.IOException
import java.time.ZoneId
import javax.net.ssl.SSLException
import kotlinx.coroutines.CancellationException
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

private const val HTTP_UNAUTHORIZED = 401
private const val HTTP_FORBIDDEN = 403
private const val HTTP_NOT_FOUND = 404
private const val HTTP_METHOD_NOT_ALLOWED = 405
private const val HTTP_PROXY_AUTH_REQUIRED = 407
private const val HTTP_NOT_IMPLEMENTED = 501
private const val WELL_KNOWN_CALDAV_PATH = "/.well-known/caldav"

private const val PRINCIPAL_PROPFIND =
    """<?xml version="1.0" encoding="utf-8"?><d:propfind xmlns:d="DAV:"><d:prop><d:current-user-principal/></d:prop></d:propfind>"""

private const val HOME_SET_PROPFIND =
    """<?xml version="1.0" encoding="utf-8"?><d:propfind xmlns:d="DAV:" xmlns:c="urn:ietf:params:xml:ns:caldav"><d:prop><c:calendar-home-set/></d:prop></d:propfind>"""

/** 同时请求 CalDAV 与 Apple 命名空间的颜色、CalendarServer 的 getctag 与 DAV sync-token；缺失的属性由 404 propstat 表达。 */
private const val CALENDAR_PROPS_PROPFIND =
    """<?xml version="1.0" encoding="utf-8"?><d:propfind xmlns:d="DAV:" xmlns:c="urn:ietf:params:xml:ns:caldav" xmlns:cs="http://calendarserver.org/ns/" xmlns:ical="http://apple.com/ns/ical/"><d:prop><d:displayname/><d:resourcetype/><d:current-user-privilege-set/><c:calendar-color/><ical:calendar-color/><cs:getctag/><d:sync-token/></d:prop></d:propfind>"""

/** 出现任一即视为远端可写的权限 local name。 */
private val WRITABLE_PRIVILEGES = listOf("write", "write-content", "all")

/**
 * 把远端 `calendar-color` 归一化为大写 `#RRGGBB`。
 * 接受 `#RRGGBB`、`#RRGGBBAA`（丢弃 alpha）、无 `#`、3 位缩写（`#F0A` → `#FF00AA`）与 4 位缩写；无法解析返回 null。
 */
fun normalizeCalendarColor(raw: String?): String? {
    val hex = raw?.trim()?.removePrefix("#") ?: return null
    if (hex.isEmpty() || hex.length > 8 || !hex.all { it.isDigit() || it.lowercaseChar() in 'a'..'f' }) return null
    val rrggbb = when (hex.length) {
        3 -> hex.map { "$it$it" }.joinToString("")
        4 -> hex.take(3).map { "$it$it" }.joinToString("")
        6 -> hex
        8 -> hex.take(6)
        else -> return null
    }
    return "#$rrggbb".uppercase()
}

private fun pathOf(url: HttpUrl): String = HrefNormalizer.decoded(url.encodedPath)

private fun sameCollection(a: String, b: String): Boolean = a.trimEnd('/') == b.trimEnd('/')

/** displayname 缺失时用 href 末段（解码后）作为显示名。 */
private fun fallbackDisplayName(href: String): String? =
    HrefNormalizer.decoded(href).trimEnd('/').substringAfterLast('/').ifEmpty { null }

/**
 * 标准链路 + 兜底路径的日历发现（兼容 Radicale 多路径形态）。
 *
 * 标准链路：`PROPFIND /.well-known/caldav`（Depth 0，`current-user-principal`；服务器把 well-known 重定向到
 * principal 时以落地集合为准）→ `PROPFIND <principal>`（`calendar-home-set`）→ `PROPFIND <home-set>` Depth 1
 * 枚举 `<C:calendar/>` 集合（displayname / resourcetype / current-user-privilege-set / calendar-color / getctag / sync-token）。
 *
 * 兜底路径（链路无日历或任一步 404/405 时）：`PROPFIND <serverUrl>` Depth 1；若用户 URL 自身是日历集合 →
 * [DiscoveryResult.Route.USER_URL_SINGLE_COLLECTION]，否则其一级子日历 → [DiscoveryResult.Route.USER_URL_DEPTH1]。
 *
 * 所有 href 经 [HrefNormalizer.canonicalize] 规范化为 origin-relative 已编码路径（相对 href 按发起请求的 URL 解析；
 * 跨源/带查询串的条目跳过），日历 href 统一以 `/` 结尾。失败按 [DiscoveryFailure] 分类，`detail` 为面向
 * 「测试连接并发现日历」向导的中文说明（含 HTTP 状态与尝试的路径，绝不含凭据）。除协程取消外本方法不抛异常。
 */
class DefaultCalendarDiscovery(
    private val clientFactory: (CalDavCredentials) -> CalDavClient = { credentials ->
        OkHttpCalDavClient(credentials.serverUrl, credentials.username, credentials.password)
    },
    /** 预留：诊断信息所用时区（当前文案不含时间，不读取系统默认时区以外的任何状态）。 */
    private val systemZone: ZoneId = ZoneId.systemDefault(),
) : CalendarDiscovery {

    /** 兼容形参工厂：`(serverUrl, username, password) -> CalDavClient`。 */
    constructor(
        clientFactory: (serverUrl: String, username: String, password: String) -> CalDavClient,
        systemZone: ZoneId = ZoneId.systemDefault(),
    ) : this(
        clientFactory = { credentials -> clientFactory(credentials.serverUrl, credentials.username, credentials.password) },
        systemZone = systemZone,
    )

    override suspend fun discover(serverUrl: String, username: String, password: String): DiscoveryOutcome {
        val base = normalizeServerUrl(serverUrl)
            ?: return DiscoveryOutcome.Failure(
                DiscoveryFailure.PATH,
                "服务器地址格式不正确：请填写完整的 http:// 或 https:// 地址",
            )
        val client = try {
            clientFactory(CalDavCredentials(base.toString(), username, password))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return DiscoveryOutcome.Failure(
                DiscoveryFailure.PATH,
                "无法创建 CalDAV 客户端（路径 ${pathOf(base)}）：${e.message ?: e.javaClass.simpleName}",
            )
        }
        val log = AttemptLog(pathOf(base))
        val result = try {
            wellKnownChain(client, base, log) ?: userUrlFallback(client, base, log)
        } catch (e: AbortException) {
            return DiscoveryOutcome.Failure(e.failure, e.message ?: "日历发现失败")
        } catch (e: CalDavException) {
            val (failure, detail) = classifyTransportFailure(e, log.lastPath)
            return DiscoveryOutcome.Failure(failure, detail)
        } catch (e: IOException) {
            return DiscoveryOutcome.Failure(
                DiscoveryFailure.NETWORK,
                "网络错误（路径 ${log.lastPath}）：${e.message ?: e.javaClass.simpleName}，请检查网络连接与服务器地址",
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return DiscoveryOutcome.Failure(
                DiscoveryFailure.PATH,
                "发现日历时发生内部错误（路径 ${log.lastPath}）：${e.message ?: e.javaClass.simpleName}",
            )
        }
        if (result != null) return DiscoveryOutcome.Success(result)
        val (failure, detail) = log.classify()
        return DiscoveryOutcome.Failure(failure, detail)
    }

    // ---- 标准链路 ----

    private suspend fun wellKnownChain(client: CalDavClient, base: HttpUrl, log: AttemptLog): DiscoveryResult? {
        val principal = findPrincipal(client, base, log) ?: return null
        val homeSet = findHomeSet(client, base, log, principal) ?: return null
        val homeUrl = base.resolve(homeSet) ?: return null
        val listing = fetchCollections(client, log, homeUrl, depth = 1) ?: return null
        val calendars = toCalendars(listing.collections)
        if (calendars.isEmpty()) {
            log.emptyListing(listing.code, homeUrl)
            return null
        }
        return DiscoveryResult(principal, homeSet, calendars, DiscoveryResult.Route.WELL_KNOWN_CHAIN)
    }

    /** 依次尝试 `<serverUrl>/.well-known/caldav` 与根源 `scheme://host[:port]/.well-known/caldav`，返回 principal 的规范化路径。 */
    private suspend fun findPrincipal(client: CalDavClient, base: HttpUrl, log: AttemptLog): String? {
        for (wellKnown in wellKnownCandidates(base)) {
            val response = client.propfind(wellKnown.toString(), depth = 0, body = PRINCIPAL_PROPFIND)
            if (response.code == HTTP_UNAUTHORIZED || response.code == HTTP_PROXY_AUTH_REQUIRED) {
                throw AbortException(DiscoveryFailure.AUTH, authDetail(response.code, wellKnown))
            }
            if (!response.isSuccess) {
                log.record(response.code, wellKnown)
                continue
            }
            log.success(wellKnown)
            val usable = usableResponses(response.body, wellKnown)
            if (usable.isEmpty()) {
                log.parseFailure(response.code, wellKnown)
                continue
            }
            usable.firstNotNullOfOrNull { (element, _) ->
                element.prop("current-user-principal")?.childText("href")?.let { canonicalOrNull(it, wellKnown) }
            }?.let { return it }
            // 服务器把 well-known 重定向到了别处（如 Radicale 的 /user/）：把落地集合视作 principal
            val landing = usable.first().second
            if (!sameCollection(landing, wellKnown.encodedPath)) return landing
            log.chainBreak(response.code, wellKnown)
        }
        return null
    }

    private suspend fun findHomeSet(client: CalDavClient, base: HttpUrl, log: AttemptLog, principal: String): String? {
        val principalUrl = base.resolve(principal) ?: return null
        val response = client.propfind(principalUrl.toString(), depth = 0, body = HOME_SET_PROPFIND)
        if (response.code == HTTP_UNAUTHORIZED || response.code == HTTP_PROXY_AUTH_REQUIRED) {
            throw AbortException(DiscoveryFailure.AUTH, authDetail(response.code, principalUrl))
        }
        if (!response.isSuccess) {
            log.record(response.code, principalUrl)
            return null
        }
        log.success(principalUrl)
        val usable = usableResponses(response.body, principalUrl)
        if (usable.isEmpty()) {
            log.parseFailure(response.code, principalUrl)
            return null
        }
        usable.firstNotNullOfOrNull { (element, _) ->
            element.prop("calendar-home-set")?.childTexts("href")?.firstNotNullOfOrNull { canonicalOrNull(it, principalUrl) }
        }?.let { return it }
        log.chainBreak(response.code, principalUrl)
        return null
    }

    // ---- 兜底路径：用户 URL Depth 1 / 单集合 ----

    private suspend fun userUrlFallback(client: CalDavClient, base: HttpUrl, log: AttemptLog): DiscoveryResult? {
        val selfUrl = base.withTrailingSlashOnPath()
        var listing = fetchCollections(client, log, selfUrl, depth = 1)
        if (listing == null && log.lastRecordedCode != HTTP_NOT_FOUND) {
            // 某些服务器禁止 Depth 1（403 propfind-finite-depth / 405）：退化为 Depth 0 识别单集合
            listing = fetchCollections(client, log, selfUrl, depth = 0)
        }
        if (listing == null) return null
        val self = listing.collections.firstOrNull { sameCollection(it.href, selfUrl.encodedPath) }
        if (self != null && self.isCalendar()) {
            return DiscoveryResult(
                principalUrl = null,
                homeSetUrl = null,
                calendars = listOf(self.toDiscoveredCalendar()),
                route = DiscoveryResult.Route.USER_URL_SINGLE_COLLECTION,
            )
        }
        val children = toCalendars(listing.collections.filter { it !== self })
        if (children.isNotEmpty()) {
            return DiscoveryResult(
                principalUrl = null,
                homeSetUrl = selfUrl.encodedPath,
                calendars = children,
                route = DiscoveryResult.Route.USER_URL_DEPTH1,
            )
        }
        log.emptyListing(listing.code, selfUrl)
        return null
    }

    /** Depth 枚举 [url] 的集合（含自身）；非 2xx 时记录并返回 null。 */
    private suspend fun fetchCollections(client: CalDavClient, log: AttemptLog, url: HttpUrl, depth: Int): Listing? {
        val response = client.propfind(url.toString(), depth, CALENDAR_PROPS_PROPFIND)
        if (response.code == HTTP_UNAUTHORIZED || response.code == HTTP_PROXY_AUTH_REQUIRED) {
            throw AbortException(DiscoveryFailure.AUTH, authDetail(response.code, url))
        }
        if (!response.isSuccess) {
            log.record(response.code, url)
            return null
        }
        log.success(url)
        val collections = usableResponses(response.body, url).map { (element, href) -> RemoteCollection(href, element) }
        if (collections.isEmpty()) log.parseFailure(response.code, url)
        return Listing(response.code, collections)
    }

    // ---- 解析辅助 ----

    /** 可用 response：href 可规范化（同源、无查询串）的条目，返回 (response 元素, 以 `/` 结尾的规范化路径)。 */
    private fun usableResponses(body: String, requestUrl: HttpUrl): List<Pair<DavResponseElement, String>> =
        DavXml.parseMultistatus(body).responses.mapNotNull { element ->
            canonicalOrNull(element.href, requestUrl)?.let { element to it }
        }

    private fun toCalendars(collections: List<RemoteCollection>): List<DiscoveredCalendar> =
        collections.filter { it.isCalendar() }.map { it.toDiscoveredCalendar() }.distinctBy { it.href }

    private fun canonicalOrNull(href: String, requestUrl: HttpUrl): String? =
        HrefNormalizer.canonicalize(href, requestUrl.toString())?.let { if (it.endsWith("/")) it else "$it/" }

    private fun wellKnownCandidates(base: HttpUrl): List<HttpUrl> {
        val underBasePath = base.newBuilder().encodedPath("${base.encodedPath.trimEnd('/')}$WELL_KNOWN_CALDAV_PATH").build()
        val atRoot = base.newBuilder().encodedPath(WELL_KNOWN_CALDAV_PATH).build()
        return listOf(underBasePath, atRoot).distinctBy { it.toString() }
    }

    private fun normalizeServerUrl(raw: String): HttpUrl? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null
        val url = trimmed.toHttpUrlOrNull() ?: return null
        // 去掉可能内嵌在 URL 中的 userinfo / 查询串：凭据只走 Authorization 头，也绝不出现在诊断信息里
        return url.newBuilder().username("").password("").query(null).fragment(null).build()
    }

    private fun HttpUrl.withTrailingSlashOnPath(): HttpUrl =
        if (encodedPath.endsWith("/")) this else newBuilder().encodedPath("$encodedPath/").build()

    /** 远端集合条目（规范化 href + 原始 response 元素）。 */
    private class RemoteCollection(val href: String, private val element: DavResponseElement) {
        /** resourcetype 含 CalDAV（或未知命名空间）的 `calendar` 元素。 */
        fun isCalendar(): Boolean = element.prop("resourcetype")?.hasDescendant(DavXml.NS_CALDAV, "calendar") == true

        fun toDiscoveredCalendar(): DiscoveredCalendar {
            val privileges = element.prop("current-user-privilege-set")
            val writable = privileges != null && WRITABLE_PRIVILEGES.any { privileges.hasDescendant(it) }
            return DiscoveredCalendar(
                href = href,
                displayName = element.prop("displayname")?.text()?.takeIf { it.isNotBlank() } ?: fallbackDisplayName(href),
                color = normalizeCalendarColor(element.prop("calendar-color")?.text()),
                ctag = element.prop("getctag")?.text(),
                syncToken = element.prop("sync-token")?.text(),
                remoteWritable = writable,
            )
        }
    }

    private class Listing(val code: Int, val collections: List<RemoteCollection>)

    // ---- 失败分类 ----

    private class AbortException(val failure: DiscoveryFailure, detail: String) : Exception(detail)

    private fun authDetail(code: Int, url: HttpUrl): String = when (code) {
        HTTP_PROXY_AUTH_REQUIRED -> "代理服务器要求认证（HTTP $code，路径 ${pathOf(url)}）"
        else -> "鉴权失败（HTTP $code，路径 ${pathOf(url)}）：请检查用户名与密码"
    }

    /** 传输层异常：TLS 失败 → TLS；跨源/降级重定向被拒 → PATH；其余 → NETWORK。 */
    private fun classifyTransportFailure(e: CalDavException, path: String): Pair<DiscoveryFailure, String> {
        val message = e.message ?: e.javaClass.simpleName
        val ssl = e.findCause { it is SSLException }
        return when {
            ssl != null -> DiscoveryFailure.TLS to
                "TLS/证书校验失败（路径 $path）：${ssl.message ?: ssl.javaClass.simpleName}，" +
                "请检查服务器证书，或确认地址应为 http:// 还是 https://"
            message.contains("跨源") -> DiscoveryFailure.PATH to
                "服务器把请求重定向到了不同源或降级的地址，已拒绝继续（路径 $path）：$message，请检查服务器地址与反向代理配置"
            else -> DiscoveryFailure.NETWORK to
                "网络错误（路径 $path）：${message.removePrefix("网络错误: ")}，请检查网络连接与服务器地址"
        }
    }

    private fun Throwable.findCause(predicate: (Throwable) -> Boolean): Throwable? {
        var current: Throwable? = this
        var depth = 0
        while (current != null && depth < 16) {
            if (predicate(current)) return current
            current = current.cause
            depth++
        }
        return null
    }

    /** 记录每次尝试（HTTP 状态 + 路径），用于最终分类与诊断文案。 */
    private class AttemptLog(initialPath: String) {
        private class Attempt(val code: Int, val path: String)

        private val failures = mutableListOf<Attempt>()
        private val parseFailures = mutableListOf<Attempt>()
        private val chainBreaks = mutableListOf<Attempt>()
        private var emptyListing: Attempt? = null
        private var attempts = 0

        /** 最近一次尝试的路径（仅路径，不含 origin 与凭据）。 */
        var lastPath: String = initialPath

        var lastRecordedCode: Int? = null
            private set

        fun success(url: HttpUrl) {
            lastPath = pathOf(url)
            attempts++
        }

        fun record(code: Int, url: HttpUrl) {
            lastPath = pathOf(url)
            lastRecordedCode = code
            attempts++
            failures += Attempt(code, lastPath)
        }

        fun parseFailure(code: Int, url: HttpUrl) {
            lastPath = pathOf(url)
            parseFailures += Attempt(code, lastPath)
        }

        fun chainBreak(code: Int, url: HttpUrl) {
            lastPath = pathOf(url)
            chainBreaks += Attempt(code, lastPath)
        }

        /** 2xx 列表可用但没有日历集合（保留首次出现的层级，通常是 home-set）。 */
        fun emptyListing(code: Int, url: HttpUrl) {
            lastPath = pathOf(url)
            if (emptyListing == null) emptyListing = Attempt(code, lastPath)
        }

        fun classify(): Pair<DiscoveryFailure, String> {
            failures.lastOrNull { it.code == HTTP_METHOD_NOT_ALLOWED || it.code == HTTP_NOT_IMPLEMENTED }?.let {
                return DiscoveryFailure.PATH to
                    "服务器不支持 CalDAV 方法（HTTP ${it.code}，路径 ${it.path}）：" +
                    "请确认服务器地址指向 CalDAV 服务（例如 Radicale 根地址或某个日历集合）"
            }
            parseFailures.lastOrNull()?.let {
                return DiscoveryFailure.PARSE to
                    "服务器返回的内容不是有效的 DAV 响应（HTTP ${it.code}，路径 ${it.path}）：请确认服务器地址指向 CalDAV 服务而非网页"
            }
            chainBreaks.lastOrNull()?.let {
                return DiscoveryFailure.PATH to
                    "无法从服务器取得日历根目录（HTTP ${it.code}，路径 ${it.path}）：请尝试直接填写日历集合或日历根目录地址"
            }
            failures.lastOrNull { it.code == HTTP_FORBIDDEN }?.let {
                return DiscoveryFailure.AUTH to
                    "服务器拒绝访问（HTTP ${it.code}，路径 ${it.path}）：当前账号可能没有访问权限，请检查用户名、密码与服务器地址"
            }
            emptyListing?.let {
                return DiscoveryFailure.NO_CALENDARS to
                    "未发现日历（HTTP ${it.code}，路径 ${it.path}）：该地址下没有日历集合，请确认地址指向日历根目录或单个日历集合"
            }
            if (attempts > 0 && failures.size == attempts && failures.all { it.code == HTTP_NOT_FOUND }) {
                val tried = failures.map { it.path }.distinct().joinToString("、")
                return DiscoveryFailure.NOT_FOUND to "未找到 CalDAV 服务（HTTP 404）：已尝试 $tried，请检查服务器地址"
            }
            failures.lastOrNull()?.let {
                val hint = if (it.code >= 500) "，服务器内部错误，请稍后重试" else ""
                return DiscoveryFailure.NETWORK to "服务器返回错误（HTTP ${it.code}，路径 ${it.path}）$hint"
            }
            return DiscoveryFailure.PATH to "未能发现日历：请检查服务器地址是否指向 CalDAV 服务"
        }
    }
}
