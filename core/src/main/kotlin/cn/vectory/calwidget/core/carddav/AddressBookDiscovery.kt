package cn.vectory.calwidget.core.carddav

import cn.vectory.calwidget.core.caldav.CalDavClient
import cn.vectory.calwidget.core.caldav.CalDavException
import cn.vectory.calwidget.core.caldav.CalDavFailure
import cn.vectory.calwidget.core.caldav.DavResponseElement
import cn.vectory.calwidget.core.caldav.DavXml
import cn.vectory.calwidget.core.caldav.DiscoveryFailure
import cn.vectory.calwidget.core.caldav.HrefNormalizer
import cn.vectory.calwidget.core.caldav.OkHttpCalDavClient
import cn.vectory.calwidget.core.caldav.RemoteCalendarPermission
import cn.vectory.calwidget.core.caldav.childTexts
import cn.vectory.calwidget.core.caldav.hasDescendant
import cn.vectory.calwidget.core.caldav.text
import java.io.IOException
import javax.net.ssl.SSLException
import kotlinx.coroutines.CancellationException
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/** CardDAV 命名空间（RFC 6352）；发现链本地定义，不依赖同包的 `CardDavXml`。 */
const val NS_CARDDAV_DISCOVERY = "urn:ietf:params:xml:ns:carddav"

private const val WELL_KNOWN_CARDDAV_PATH = "/.well-known/carddav"

private const val PRINCIPAL_PROPFIND =
    """<?xml version="1.0" encoding="utf-8"?><d:propfind xmlns:d="DAV:"><d:prop><d:current-user-principal/></d:prop></d:propfind>"""

/** RFC 6352 §7.1.1：当前主体的通讯录根集合（`addressbook-home-set`，CardDAV 命名空间）。 */
private const val HOME_SET_PROPFIND =
    """<?xml version="1.0" encoding="utf-8"?><d:propfind xmlns:d="DAV:" xmlns:card="urn:ietf:params:xml:ns:carddav"><d:prop><card:addressbook-home-set/></d:prop></d:propfind>"""

/**
 * 通讯录集合列表请求的属性：`displayname`、`resourcetype`（识别 `card:addressbook`）、`current-user-privilege-set`、
 * CalendarServer 的 `getctag` 与 DAV `sync-token`；缺失的属性由 404 propstat 表达。
 */
private const val ADDRESSBOOK_PROPS_PROPFIND =
    """<?xml version="1.0" encoding="utf-8"?><d:propfind xmlns:d="DAV:" xmlns:card="urn:ietf:params:xml:ns:carddav" xmlns:cs="http://calendarserver.org/ns/"><d:prop><d:displayname/><d:resourcetype/><d:current-user-privilege-set/><cs:getctag/><d:sync-token/></d:prop></d:propfind>"""

/** 出现任一即视为远端可写的权限 local name。 */
private val WRITABLE_PRIVILEGES = listOf("write", "write-content", "all")

/** CardDAV 通讯录发现结果中的一个远端通讯录集合。 */
data class DiscoveredAddressBook(
    /** 规范化 origin-relative 路径（如 `/user/contacts/`），统一以 `/` 结尾。 */
    val href: String,
    val displayName: String?,
    /** 远端 `getctag`；未返回为 null。 */
    val ctag: String?,
    /** 远端 `sync-token`；未返回为 null。 */
    val syncToken: String?,
    /** 远端是否可写（`current-user-privilege-set` 含 write/write-content/all）。 */
    val remoteWritable: Boolean,
    /** 权限字段缺失时为 [RemoteCalendarPermission.UNKNOWN]（此时 [remoteWritable] 为 false）。 */
    val permission: RemoteCalendarPermission,
)

data class AddressBookDiscoveryResult(
    val principalUrl: String?,
    val homeSetUrl: String?,
    val addressBooks: List<DiscoveredAddressBook>,
    /** 实际使用的发现路径（用于诊断展示）。 */
    val route: Route,
) {
    enum class Route { WELL_KNOWN_CHAIN, USER_URL_DEPTH1, USER_URL_SINGLE_COLLECTION }
}

/**
 * 通讯录发现失败；分类复用 CalDAV 的 [DiscoveryFailure]，链路走通但没有通讯录集合时记为
 * [DiscoveryFailure.NO_CALENDARS]（「空结果」分类），[detail] 文案为通讯录专用。
 */
sealed interface AddressBookDiscoveryOutcome {
    data class Success(val result: AddressBookDiscoveryResult) : AddressBookDiscoveryOutcome

    data class Failure(
        val failure: DiscoveryFailure,
        val detail: String,
        val httpStatus: Int? = null,
        val unsafeRedirect: Boolean = false,
    ) : AddressBookDiscoveryOutcome
}

/**
 * CardDAV 通讯录集合发现（RFC 6352 §7，与 CalDAV 日历发现相互独立）：
 * 依次尝试配置路径与源根的 `/.well-known/carddav` → `current-user-principal` → `addressbook-home-set`
 * → `PROPFIND Depth: 1` 枚举 `resourcetype` 含 `card:addressbook` 的集合；标准链路无结果时回退到配置地址
 * 本身（`Depth: 1` 枚举，再退化为 `Depth: 0` 识别单集合）。
 *
 * - 401 / 407 立即终止；403 / 404 / 405 等继续尝试其他路径；
 * - 严格同源守卫：重定向落地地址与 `Location` 均以 [OkHttpCalDavClient.originOf] 对配置源校验，
 *   `addressbook-home-set` 指向他源的 href 由 [HrefNormalizer.canonicalize] 判为非法而丢弃，绝不请求、不带凭据；
 * - 返回的全部 `href` 均经 [HrefNormalizer.canonicalize] 规范化为 origin-relative 路径并以 `/` 结尾。
 */
suspend fun discoverAddressBooks(client: CalDavClient, serverUrl: String): AddressBookDiscoveryOutcome {
    val base = normalizeServerUrl(serverUrl) ?: return addressBookDiscoveryFailure(DiscoveryFailure.PATH)
    return try {
        AddressBookDiscoverySearch(client, base).search()
    } catch (e: Exception) {
        classifyAddressBookDiscoveryException(e)
    }
}

private fun normalizeServerUrl(raw: String): HttpUrl? =
    raw.trim().toHttpUrlOrNull()?.newBuilder()?.username("")?.password("")?.query(null)?.fragment(null)?.build()

private class AddressBookDiscoverySearch(private val client: CalDavClient, private val base: HttpUrl) {
    private val failures = mutableListOf<AddressBookDiscoveryOutcome.Failure>()

    suspend fun search(): AddressBookDiscoveryOutcome {
        val candidates = listOf(
            base.newBuilder().encodedPath(base.encodedPath.trimEnd('/') + WELL_KNOWN_CARDDAV_PATH).build(),
            base.newBuilder().encodedPath(WELL_KNOWN_CARDDAV_PATH).build(),
        ).distinct()
        for (candidate in candidates) {
            val principalResponse = request(candidate, 0, PRINCIPAL_PROPFIND) ?: continue
            val principal = principalResponse.propertyHref("current-user-principal")
                ?: principalResponse.url.encodedPath.takeUnless { sameCollection(it, candidate.encodedPath) }
                ?: principalResponse.entries.firstOrNull()?.second?.takeUnless { sameCollection(it, candidate.encodedPath) }
                ?: continue
            val homeResponse = request(checkNotNull(base.resolve(principal)), 0, HOME_SET_PROPFIND) ?: continue
            val home = homeResponse.propertyHref("addressbook-home-set") ?: continue
            val listing = request(checkNotNull(base.resolve(home)), 1, ADDRESSBOOK_PROPS_PROPFIND) ?: continue
            val addressBooks = listing.addressBooks()
            if (addressBooks.isNotEmpty()) {
                return AddressBookDiscoveryOutcome.Success(
                    AddressBookDiscoveryResult(principal, home, addressBooks, AddressBookDiscoveryResult.Route.WELL_KNOWN_CHAIN),
                )
            }
            failures += addressBookDiscoveryFailure(DiscoveryFailure.NO_CALENDARS)
        }

        val userUrl = base.newBuilder().encodedPath(base.encodedPath.trimEnd('/') + "/").build()
        for (depth in listOf(1, 0)) {
            val listing = request(userUrl, depth, ADDRESSBOOK_PROPS_PROPFIND) ?: continue
            val addressBooks = listing.addressBooks()
            val self = addressBooks.firstOrNull { sameCollection(it.href, listing.url.encodedPath) }
            if (self != null) {
                return AddressBookDiscoveryOutcome.Success(
                    AddressBookDiscoveryResult(null, null, listOf(self), AddressBookDiscoveryResult.Route.USER_URL_SINGLE_COLLECTION),
                )
            }
            if (depth == 1 && addressBooks.isNotEmpty()) {
                return AddressBookDiscoveryOutcome.Success(
                    AddressBookDiscoveryResult(null, listing.url.encodedPath, addressBooks, AddressBookDiscoveryResult.Route.USER_URL_DEPTH1),
                )
            }
            failures += addressBookDiscoveryFailure(DiscoveryFailure.NO_CALENDARS)
        }
        return failures.firstOrNull { it.failure == DiscoveryFailure.NETWORK }
            ?: failures.firstOrNull { it.failure == DiscoveryFailure.NO_CALENDARS }
            ?: failures.firstOrNull { it.failure == DiscoveryFailure.PARSE }
            ?: failures.firstOrNull { it.httpStatus == 403 || it.httpStatus == 405 }
            ?: failures.lastOrNull()
            ?: addressBookDiscoveryFailure(DiscoveryFailure.PATH)
    }

    /** 发起一次 PROPFIND：同源重定向至多跟 [OkHttpCalDavClient.MAX_REDIRECTS] 跳；401/407 抛 [AddressBookDiscoveryAbort] 立即终止。 */
    private suspend fun request(start: HttpUrl, depth: Int, body: String): AddressBookListing? {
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
                throw AddressBookDiscoveryAbort(addressBookDiscoveryFailure(DiscoveryFailure.AUTH, response.code))
            }
            if (!response.isSuccess) {
                val kind = when (response.code) {
                    404 -> DiscoveryFailure.NOT_FOUND
                    408, 429, in 500..599 -> DiscoveryFailure.NETWORK
                    else -> DiscoveryFailure.PATH
                }
                failures += addressBookDiscoveryFailure(kind, response.code)
                return null
            }
            val parsed = DavXml.parseMultistatus(response.body)
            if (!parsed.valid) {
                failures += addressBookDiscoveryFailure(DiscoveryFailure.PARSE, response.code)
                return null
            }
            val entries = parsed.responses.mapNotNull { item ->
                if (item.status != null && item.status !in 200..299) return@mapNotNull null
                collectionHref(item.href, landing)?.let { item to it }
            }
            return AddressBookListing(landing, entries)
        }
        throw AddressBookDiscoveryAbort(addressBookDiscoveryFailure(DiscoveryFailure.PATH))
    }

    /** 解析相对 / 绝对地址并校验与配置源同源；跨源或降级一律按不安全重定向终止本条链路。 */
    private fun sameOriginUrl(from: HttpUrl, value: String): HttpUrl {
        val url = from.resolve(value)
        if (url == null || OkHttpCalDavClient.originOf(url) != OkHttpCalDavClient.originOf(base)) {
            throw AddressBookDiscoveryAbort(addressBookDiscoveryFailure(DiscoveryFailure.PATH, unsafeRedirect = true))
        }
        return url
    }

    private class AddressBookListing(val url: HttpUrl, val entries: List<Pair<DavResponseElement, String>>) {
        /** 任一 `D:response` 中属性 [name]（如 `addressbook-home-set`）的首个可规范化 `href`；他源 href 返回 null。 */
        fun propertyHref(name: String): String? = entries.firstNotNullOfOrNull { (element, _) ->
            element.prop(name)?.childTexts("href")?.firstNotNullOfOrNull { collectionHref(it, url) }
        }

        fun addressBooks(): List<DiscoveredAddressBook> = entries.mapNotNull { (element, href) ->
            if (element.prop("resourcetype")?.hasDescendant(NS_CARDDAV_DISCOVERY, "addressbook") != true) return@mapNotNull null
            val privileges = element.prop("current-user-privilege-set")
            val permission = when {
                privileges == null -> RemoteCalendarPermission.UNKNOWN
                WRITABLE_PRIVILEGES.any { privileges.hasDescendant(DavXml.NS_DAV, it) } -> RemoteCalendarPermission.WRITABLE
                else -> RemoteCalendarPermission.READ_ONLY
            }
            DiscoveredAddressBook(
                href,
                element.prop("displayname")?.text() ?: HrefNormalizer.decoded(href).trimEnd('/').substringAfterLast('/').ifBlank { null },
                element.prop("getctag")?.text(), element.prop("sync-token")?.text(),
                permission == RemoteCalendarPermission.WRITABLE, permission,
            )
        }.distinctBy { it.href }
    }
}

private fun sameCollection(a: String, b: String): Boolean = a.trimEnd('/') == b.trimEnd('/')

/** 规范化为 origin-relative 路径并以 `/` 结尾；跨源、带 query/fragment 或无法解析返回 null。 */
private fun collectionHref(value: String, base: HttpUrl): String? =
    HrefNormalizer.canonicalize(value, base.toString())?.let { it.trimEnd('/') + "/" }

private class AddressBookDiscoveryAbort(val outcome: AddressBookDiscoveryOutcome.Failure) : Exception()

private fun classifyAddressBookDiscoveryException(e: Exception): AddressBookDiscoveryOutcome.Failure = when {
    e is CancellationException -> throw e
    e is AddressBookDiscoveryAbort -> e.outcome
    e is CalDavException && e.kind == CalDavFailure.REDIRECT -> addressBookDiscoveryFailure(DiscoveryFailure.PATH, unsafeRedirect = true)
    generateSequence<Throwable>(e) { it.cause }.take(16).any { it is SSLException } -> addressBookDiscoveryFailure(DiscoveryFailure.TLS)
    generateSequence<Throwable>(e) { it.cause }.take(16).any { it is IOException } ||
        e is CalDavException && e.kind == CalDavFailure.NETWORK -> addressBookDiscoveryFailure(DiscoveryFailure.NETWORK)
    else -> addressBookDiscoveryFailure(DiscoveryFailure.PATH)
}

private fun addressBookDiscoveryFailure(
    failure: DiscoveryFailure,
    status: Int? = null,
    unsafeRedirect: Boolean = false,
): AddressBookDiscoveryOutcome.Failure {
    val reason = when (failure) {
        DiscoveryFailure.AUTH -> "服务器拒绝验证账户"
        DiscoveryFailure.NETWORK -> "无法连接服务器"
        DiscoveryFailure.TLS -> "服务器证书校验失败"
        DiscoveryFailure.NOT_FOUND -> "未找到 CardDAV 服务"
        DiscoveryFailure.PATH -> if (unsafeRedirect) "服务器的跨源或降级重定向已被拒绝" else "未找到可用的通讯录发现路径"
        DiscoveryFailure.PARSE -> "服务器返回的内容不是有效的 DAV 响应"
        DiscoveryFailure.NO_CALENDARS -> "未发现可同步通讯录"
    }
    return AddressBookDiscoveryOutcome.Failure(failure, reason + (status?.let { "（HTTP $it）" } ?: ""), status, unsafeRedirect)
}
