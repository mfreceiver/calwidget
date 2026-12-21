package cn.vectory.calwidget.core.caldav

import java.io.IOException
import java.time.ZoneId
import javax.net.ssl.SSLException
import kotlinx.coroutines.CancellationException
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import cn.vectory.calwidget.core.model.CalendarColor
import org.w3c.dom.Element

/** RFC 6764：CalDAV 的 well-known 位置。 */
internal const val WELL_KNOWN_CALDAV_PATH = "/.well-known/caldav"

internal const val PRINCIPAL_PROPFIND =
    """<?xml version="1.0" encoding="utf-8"?><d:propfind xmlns:d="DAV:"><d:prop><d:current-user-principal/></d:prop></d:propfind>"""

internal const val HOME_SET_PROPFIND =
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

// ---- 组件证据：发现层与清单管理（DefaultCollectionProbe）共用的精确解析（docs/DESIGN.md §14.3） ----

/**
 * `supported-calendar-component-set` 的证据（docs/DESIGN.md §14.3 映射表的左列，枚举名即证据名）。
 * 右列的两个枚举由 [toRemoteComponents] / [toCollectionScope] 映射，二者共享同一解析，保证发现与清单管理结论一致。
 */
internal enum class ComponentEvidence {
    /** ONLY：恰为 VTODO。 */
    VTODO_ONLY,
    /** MIXED：VTODO 与 VEVENT 同在，可含其他组件。 */
    VTODO_WITH_VEVENT,
    /** MIXED：VTODO 与其他组件同在但无 VEVENT。 */
    VTODO_WITH_OTHERS,
    /** ABSENT：属性明确缺失（位于 404 propstat），协议允许全部组件。 */
    ABSENT,
    /** OTHER：无 VTODO，有 VEVENT（可含其他组件）。 */
    VEVENT_ONLY,
    /** OTHER：两者皆无但有其他组件。 */
    OTHERS_ONLY,
    /** UNCHECKED：未请求、权限错误、资源级失败、空或损坏的声明、互相矛盾的 propstat。 */
    UNCHECKED,
}

/**
 * 按一个 `D:response` 解析 `supported-calendar-component-set` 的证据（严格核实，docs/DESIGN.md §14.3）：
 * - 资源级状态非 2xx 或畸形 → UNCHECKED；
 * - 含该属性的**每个** propstat 都必须写出可识别的 `D:status`（缺失 / 空白 / 畸形的状态行证明不了属性属于哪一类结果，UNCHECKED），
 *   且同一 propstat 内不得重复；不同属性分属多个成功 propstat 的合法场景不受影响（这里只看含该属性的 propstat）；
 * - 属性的命名空间必须是 CalDAV（`urn:ietf:params:xml:ns:caldav`）；只以外来命名空间出现的同名属性不算这个属性
 *   （既不能得出 ABSENT，也不能被采信）。[strict] 为 false 时（REPORT 同步等既有调用方）还接受空命名空间——前缀未声明时
 *   [DavXml] 退化为非命名空间解析、命名空间为空，按 local name 匹配；集合路径（[parseComponentEvidenceStrict]）不接受；
 * - 属性恰好出现在一个 propstat：成功（2xx）→ 按声明分类；404 → [ComponentEvidence.ABSENT]（RFC 4918 §9.1：404 propstat 里的
 *   属性值没有意义，服务器可能回显空占位也可能回显任意内容，只信显式状态）；403 等其他失败、同时出现于多个 propstat
 *   （如 200 与 403 各报一次，矛盾）→ UNCHECKED；
 * - 只看属性元素的**直接** CalDAV `comp` 子元素，`name` 属性转大写去重；没有任何 `comp`、任一 `comp` 没有可用 `name`
 *   都视为空 / 损坏的声明 → UNCHECKED。任何异常一律 UNCHECKED，绝不猜测。
 */
internal fun parseComponentEvidence(element: DavResponseElement): ComponentEvidence = parseComponentEvidence(element, strict = false)

/**
 * 集合路径的组件证据（发现链的日历列表、清单管理的回读）：与 [parseComponentEvidence] 的区别只有一点——属性与 `comp` 的命名空间
 * 必须恰为 CalDAV。未限定命名空间的属性、未声明前缀触发非命名空间回退解析的文档、缺状态的声明都不得让集合被判成 ONLY / ABSENT。
 */
internal fun parseComponentEvidenceStrict(element: DavResponseElement): ComponentEvidence = parseComponentEvidence(element, strict = true)

private fun parseComponentEvidence(element: DavResponseElement, strict: Boolean): ComponentEvidence {
    val key = COMPONENT_SET_LOCAL_NAME
    if (element.statusMalformed || (element.status != null && element.status !in 200..299)) return ComponentEvidence.UNCHECKED
    val mentioning = element.propstats.filter { key in it.props }
    if (mentioning.any { !it.statusDeclared || key in it.duplicated }) return ComponentEvidence.UNCHECKED
    val caldav = mentioning.map { it to it.props.getValue(key) }
        .filter { (_, prop) -> prop.namespace == DavXml.NS_CALDAV || (!strict && prop.namespace.isNullOrEmpty()) }
    val (propstat, prop) = caldav.singleOrNull() ?: return ComponentEvidence.UNCHECKED
    return when {
        propstat.status in 200..299 -> classifyComponentSet(prop, strict)
        propstat.status == 404 -> ComponentEvidence.ABSENT
        else -> ComponentEvidence.UNCHECKED
    }
}

private const val COMPONENT_SET_LOCAL_NAME = "supported-calendar-component-set"

private fun classifyComponentSet(prop: DavProp, strict: Boolean): ComponentEvidence {
    if (!prop.namespace.isNullOrEmpty() && prop.namespace != DavXml.NS_CALDAV) return ComponentEvidence.UNCHECKED
    val declared = HashSet<String>()
    val children = prop.element.childNodes
    var comps = 0
    for (i in 0 until children.length) {
        val child = children.item(i) as? Element ?: continue
        if (!child.isCalDavComp(strict)) continue
        comps++
        val name = child.getAttribute("name").trim().uppercase()
        if (name.isEmpty()) return ComponentEvidence.UNCHECKED
        declared += name
    }
    if (comps == 0) return ComponentEvidence.UNCHECKED
    val events = "VEVENT" in declared
    val todos = "VTODO" in declared
    return when {
        todos && declared.size == 1 -> ComponentEvidence.VTODO_ONLY
        todos && events -> ComponentEvidence.VTODO_WITH_VEVENT
        todos -> ComponentEvidence.VTODO_WITH_OTHERS
        events -> ComponentEvidence.VEVENT_ONLY
        else -> ComponentEvidence.OTHERS_ONLY
    }
}

/** 是否为 CalDAV 命名空间的 `comp`（local name 大小写不敏感；宽松模式下命名空间为空视为未声明前缀的非命名空间解析结果）。 */
private fun Element.isCalDavComp(strict: Boolean): Boolean {
    val name = localName ?: nodeName.substringAfter(':', nodeName)
    if (!name.equals("comp", ignoreCase = true)) return false
    val namespace = namespaceURI
    return if (strict) namespace == DavXml.NS_CALDAV else namespace.isNullOrEmpty() || namespace == DavXml.NS_CALDAV
}

/** docs/DESIGN.md §14.3：证据 → `RemoteCalendarComponents`（与 `Calendar.DeclaredComponents` 共用 storageKey）。 */
internal fun ComponentEvidence.toRemoteComponents(): RemoteCalendarComponents = when (this) {
    ComponentEvidence.VTODO_ONLY -> RemoteCalendarComponents.VTODO_ONLY
    ComponentEvidence.VTODO_WITH_VEVENT -> RemoteCalendarComponents.BOTH
    ComponentEvidence.VTODO_WITH_OTHERS -> RemoteCalendarComponents.VTODO_MIXED
    ComponentEvidence.ABSENT -> RemoteCalendarComponents.ABSENT
    ComponentEvidence.VEVENT_ONLY -> RemoteCalendarComponents.VEVENT
    ComponentEvidence.OTHERS_ONLY -> RemoteCalendarComponents.OTHER
    ComponentEvidence.UNCHECKED -> RemoteCalendarComponents.UNKNOWN
}

/** docs/DESIGN.md §14.3：证据 → 清单管理的 [CollectionScope]。 */
internal fun ComponentEvidence.toCollectionScope(): CollectionScope = when (this) {
    ComponentEvidence.VTODO_ONLY -> CollectionScope.ONLY
    ComponentEvidence.VTODO_WITH_VEVENT, ComponentEvidence.VTODO_WITH_OTHERS -> CollectionScope.MIXED
    ComponentEvidence.ABSENT -> CollectionScope.ABSENT
    ComponentEvidence.VEVENT_ONLY, ComponentEvidence.OTHERS_ONLY -> CollectionScope.OTHER
    ComponentEvidence.UNCHECKED -> CollectionScope.UNCHECKED
}

/** 发现层对某个远端日历的组件证据结论（集合路径：命名空间、显式状态、无冲突逐项核实）。 */
internal fun DavResponseElement.declaredComponents(): RemoteCalendarComponents =
    parseComponentEvidenceStrict(this).toRemoteComponents()

// ---- 共享的 PROPFIND 列表与 principal → calendar-home-set 链路（发现链与清单管理共用） ----

/**
 * 一次 Depth 0 / 1 PROPFIND 的解析结果：落地地址 [url]、HTTP 状态码 [code]，与资源级状态为 2xx（或缺失）的 response 条目，
 * 每个条目的 href 已规范化为 origin-relative 尾斜杠路径。
 * [incomplete] 为 true 表示响应里有被丢弃或重复的条目（成员级失败状态、畸形状态行、无法规范化或未通过原始预检的 href、同一成员出现多次）：
 * 发现链忽略它们继续，清单管理必须据此拒绝把不完整的列表当作空目录。
 * [landed] 为 false 表示列表并非请求目标本身（同源重定向到了别的路径 / 查询）：发现链照常读取，严格核验不得把它当作目标的列表。
 */
internal class DavListing(
    val url: HttpUrl,
    val entries: List<Pair<DavResponseElement, String>>,
    val incomplete: Boolean,
    val code: Int,
    val landed: Boolean = true,
) {
    /**
     * 严格完整（清单管理的集合核验用）：恰为 207、没有丢弃或重复的条目，且每个条目都有显式声明的状态
     * （成功 propstat 或 404 等显式失败的 propstat 都证明服务器给出了该资源的明确回答；只有 href、没有资源状态
     * 也没有 propstat 的条目证明不了任何事，不能当作合法成员或合法的自身证据）。
     */
    val strictComplete: Boolean
        get() = code == 207 && !incomplete && entries.all { it.first.hasDeclaredStatus() }

    /**
     * 严格 Depth 1 核验（家目录验证与成员概览共用同一套规则）：列表严格完整且就是 [selfHref] 自身的请求结果（[landed]）、
     * 恰有一个自身条目、其余条目全是 [selfHref] 的直接子项。任一条件不满足返回 null，调用方按协议错误处理，绝不把不完整的列表当作空目录。
     * 不满足时的原因见 [strictDepth1Rejection]。
     */
    fun strictDepth1(selfHref: String): StrictDepth1? {
        if (!strictComplete || !landed) return null
        val self = entries.filter { (_, href) -> sameCollection(href, selfHref) }
        if (self.size == 1) {
            val members = entries.filter { !sameCollection(it.second, selfHref) }
            if (members.all { isDirectChild(it.second, selfHref) }) return StrictDepth1(self.single().first, members)
        }
        return null
    }

    /** [strictDepth1] 不通过的原因（供调用方写进 PROTOCOL 异常消息）；通过时返回 null。 */
    fun strictDepth1Rejection(selfHref: String): String? {
        if (code != 207) return "HTTP 状态须为 207（实际 $code）：该响应不是 Depth 1 多状态列表，不完整"
        if (!landed) return "列表不是请求目标本身（落地于 ${url.encodedPath}${url.encodedQuery?.let { "?$it" } ?: ""}），不完整"
        if (incomplete) return "列表不完整：存在被丢弃或重复的条目"
        entries.firstOrNull { !it.first.hasDeclaredStatus() }?.let { return "列表不完整：条目 ${it.second} 没有显式属性状态" }
        val self = entries.filter { (_, href) -> sameCollection(href, selfHref) }
        if (self.isEmpty()) return "缺少自身条目 $selfHref"
        if (self.size > 1) return "自身条目 $selfHref 重复出现"
        entries.firstOrNull { !sameCollection(it.second, selfHref) && !isDirectChild(it.second, selfHref) }
            ?.let { return "包含非直属成员 ${it.second}" }
        return null
    }

    /** 名为 [name] 的属性里全部 `href` 子元素规范化后的路径（文档顺序去重）；无法规范化的 href 被丢弃（发现链的宽松读取），如 `calendar-home-set` 的多个 href。 */
    fun propertyHrefs(name: String): List<String> = propertyHrefsVerified(name)
        ?: entries.flatMap { (element, _) -> element.prop(name)?.childTexts("href")?.mapNotNull { collectionHref(it, url) } ?: emptyList() }.distinct()

    /**
     * [propertyHrefs] 的严格版：任一 href 跨源、带 query / fragment、含会被解析器静默折叠的字符（空白、点段、反斜杠、编码分隔符）
     * 或无法规范化时返回 null，调用方不得把剩下的值当作完整声明。
     */
    fun propertyHrefsVerified(name: String, strictHrefs: Boolean = true): List<String>? {
        // 保留首尾空白：`/calendars/ ` 这类声明不能先被 trim 再通过预检
        val values = entries.flatMap { (element, _) -> element.prop(name)?.childTextsRaw("href") ?: emptyList() }
        if (values.isEmpty()) return emptyList()
        val canonical = ArrayList<String>(values.size)
        for (value in values) {
            val href = if (strictHrefs) collectionHrefStrict(value, url) else collectionHref(value, url)
            canonical += href ?: return null
        }
        return canonical.distinct()
    }

    fun propertyHref(name: String): String? = propertyHrefs(name).firstOrNull()
}

/** [DavListing.strictDepth1] 的结果：[self] 为唯一的自身条目，[members] 为其余全部直接子项。 */
internal class StrictDepth1(val self: DavResponseElement, val members: List<Pair<DavResponseElement, String>>)

/**
 * 条目带有显式状态：资源级 `D:status` 为 2xx（且非畸形），或至少一个 propstat 且每个 propstat 都写出了可识别的 `D:status`
 * （含 404 等显式缺失：服务器对该资源给出了明确回答；缺少状态行或状态行畸形的 propstat 无法核实）。
 */
internal fun DavResponseElement.hasDeclaredStatus(): Boolean =
    (!statusMalformed && status != null && status in 200..299) ||
        (propstats.isNotEmpty() && propstats.all { it.statusDeclared && it.status > 0 })

/**
 * 发现链与清单管理共用的一次 PROPFIND：手动跟随同源重定向（保留方法与请求体，最多 [OkHttpCalDavClient.MAX_REDIRECTS] 跳），
 * 401 / 407 与跨源 / 降级重定向抛 [DiscoveryAbort]（携带原始 [DavResponse]），非 2xx 或畸形 multistatus 经 [onFailure] 回调后返回 null
 * （回调也可以直接抛出以中止）。重定向后的相对 href 以落地地址为基准；最终落地地址与请求目标不一致时 [DavListing.landed] 为 false。
 */
internal suspend fun propfindListing(
    client: CalDavClient,
    base: HttpUrl,
    start: HttpUrl,
    depth: Int,
    body: String,
    strictHrefs: Boolean = false,
    onFailure: (failure: DiscoveryOutcome.Failure, response: DavResponse) -> Unit,
): DavListing? {
    var url = start
    var landed = true
    var lastResponse: DavResponse? = null
    repeat(OkHttpCalDavClient.MAX_REDIRECTS + 1) {
        val response = client.propfind(url.toString(), depth, body)
        lastResponse = response
        val landing = response.finalUrl?.let { sameOriginUrl(base, url, it) } ?: url
        val location = response.header("Location")
        if (response.isRedirect && location != null) {
            url = sameOriginUrl(base, landing, location)
            return@repeat
        }
        if (response.code == 401 || response.code == 407) {
            throw DiscoveryAbort(discoveryFailure(DiscoveryFailure.AUTH, response.code), response)
        }
        if (!response.isSuccess) {
            val kind = when (response.code) {
                404 -> DiscoveryFailure.NOT_FOUND
                408, 429, in 500..599 -> DiscoveryFailure.NETWORK
                else -> DiscoveryFailure.PATH
            }
            onFailure(discoveryFailure(kind, response.code), response)
            return null
        }
        landed = response.landedOn(start.toString())
        val parsed = DavXml.parseMultistatus(response.body)
        if (!parsed.valid) {
            onFailure(discoveryFailure(DiscoveryFailure.PARSE, response.code), response)
            return null
        }
        val entries = parsed.responses.mapNotNull { item ->
            if (item.status != null && item.status !in 200..299) return@mapNotNull null
            (if (strictHrefs) collectionHrefStrict(item.href, landing) else collectionHref(item.href, landing))?.let { item to it }
        }
        val duplicated = entries.groupBy { it.second }.any { it.value.size > 1 }
        return DavListing(
            landing, entries,
            incomplete = entries.size != parsed.responses.size || parsed.responses.any { it.statusMalformed } || duplicated,
            code = response.code,
            landed = landed,
        )
    }
    throw DiscoveryAbort(discoveryFailure(DiscoveryFailure.PATH), lastResponse)
}

/** 账户服务器地址（去用户信息 / query / fragment）；无法解析为 null。 */
internal fun normalizeServerUrl(raw: String): HttpUrl? =
    raw.trim().toHttpUrlOrNull()?.newBuilder()?.username("")?.password("")?.query(null)?.fragment(null)?.build()

/** well-known 候选地址：服务器地址路径下优先，其次站点根；两者相同时只试一次。 */
internal fun wellKnownCandidates(base: HttpUrl): List<HttpUrl> = listOf(
    base.newBuilder().encodedPath(base.encodedPath.trimEnd('/') + WELL_KNOWN_CALDAV_PATH).build(),
    base.newBuilder().encodedPath(WELL_KNOWN_CALDAV_PATH).build(),
).distinct()

/**
 * principal → calendar-home-set 链路解析出的家目录：principal 与服务器声明的全部家目录 href（文档顺序去重，origin-relative 尾斜杠路径）。
 * [homeHrefsVerified] 为 false 表示服务器声明的某个 href 跨源 / 带 query 等、无法在账户服务器下规范化：此时 [homeHrefs] 只是可规范化的子集，
 * 发现链与严格核验（清单管理）都必须拒绝继续——一个有效值加一个异源值不得被折叠成「唯一家目录」。
 */
internal class PrincipalHome(val principalHref: String, val homeHrefs: List<String>, val homeHrefsVerified: Boolean = true)

/**
 * 从 [candidate]（well-known 位置）出发解析 principal（`current-user-principal`；缺失时退化为与候选地址不同的落地地址或首个条目），
 * 再向 principal 请求 `calendar-home-set`。任一步失败经 [onFailure] 回调后返回 null；解析不出 principal 或 home-set 时静默返回 null。
 * 单集合回退与用户地址 Depth 1 回退**不**在此链路内：它们推断不出可创建集合的家目录（docs/DESIGN.md §14.4）。
 */
internal suspend fun resolvePrincipalHome(
    client: CalDavClient,
    base: HttpUrl,
    candidate: HttpUrl,
    strictHrefs: Boolean = false,
    onFailure: (failure: DiscoveryOutcome.Failure, response: DavResponse) -> Unit,
): PrincipalHome? {
    val principalResponse = propfindListing(client, base, candidate, 0, PRINCIPAL_PROPFIND, strictHrefs, onFailure) ?: return null
    val principal = principalResponse.propertyHref("current-user-principal")
        ?: principalResponse.url.encodedPath.takeUnless { sameCollection(it, candidate.encodedPath) }
        ?: principalResponse.entries.firstOrNull()?.second?.takeUnless { sameCollection(it, candidate.encodedPath) }
        ?: return null
    val principalUrl = base.resolve(principal) ?: return null
    val homeResponse = propfindListing(client, base, principalUrl, 0, HOME_SET_PROPFIND, strictHrefs, onFailure) ?: return null
    val verified = homeResponse.propertyHrefsVerified("calendar-home-set", strictHrefs)
    val homeHrefs = verified ?: homeResponse.propertyHrefs("calendar-home-set")
    if (homeHrefs.isEmpty()) return null
    return PrincipalHome(principal, homeHrefs, homeHrefsVerified = verified != null)
}

internal fun sameCollection(a: String, b: String): Boolean = a.trimEnd('/') == b.trimEnd('/')

/** 把响应里的 href（相对落地地址）规范化为 origin-relative 尾斜杠路径；跨源、带 query / fragment 或无法解析为 null。 */
internal fun collectionHref(value: String, base: HttpUrl): String? =
    HrefNormalizer.canonicalize(value, base.toString())?.let { it.trimEnd('/') + "/" }

/**
 * [collectionHref] 的严格版（严格核验所用的服务器 href）：解析前先做原始字符串预检 [rejectUnsafeRaw]——`HttpUrl` 解析会把反斜杠当作 `/`、
 * 静默剔除首尾空白与控制符、折叠字面 / 编码点段，这些折叠之后的路径证明不了服务器声明的是哪个资源。预检不通过或无法规范化返回 null。
 */
internal fun collectionHrefStrict(value: String, base: HttpUrl): String? {
    try {
        rejectUnsafeRaw(value, hasAuthority = "://" in value)
    } catch (e: IllegalArgumentException) {
        return null
    }
    return collectionHref(value, base)
}

internal val ENCODED_SEPARATOR = Regex("(?i)%2F|%5C")
private val ENCODED_DOT = Regex("(?i)%2E")

/**
 * 解析前的原始字符串预检（调用参数与严格核验所用的服务器 href 共用）。`HttpUrl` 会静默剔除首尾 ASCII 空白与制表 / 换行 / 控制符、
 * 把 `\` 当作 `/`、丢弃字面 `.` / `..` 段并解码 `%2E`，这些都必须在解析前拒绝：
 * - 任何位置的白字符（[Char.isWhitespace]）与 ISO 控制符（末段点号后带空白、点段中夹制表符都会在预检之后才被折叠）；
 * - 反斜杠、查询与片段；[hasAuthority] 时（完整地址）authority 中的 `@`（用户信息），路径中的 `@` 允许（部分服务器用邮箱作路径段）；
 * - 字面点段（`.` / `..`）、编码点段（`%2E`，不区分大小写）、编码分隔符（`%2F`、`%5C`）。
 * 不合法时抛 [IllegalArgumentException]。
 */
internal fun rejectUnsafeRaw(raw: String, hasAuthority: Boolean) {
    require(raw.none { it.isWhitespace() || it.isISOControl() }) { "地址不得包含空白或控制字符" }
    require('\\' !in raw && '?' !in raw && '#' !in raw) { "地址不得包含反斜杠、查询或片段" }
    val path = if (hasAuthority) {
        val start = raw.indexOf("://")
        val authorityAndPath = if (start >= 0) raw.substring(start + 3) else raw
        val authority = authorityAndPath.substringBefore('/')
        require('@' !in authority) { "地址不得包含用户信息" }
        authorityAndPath.substringAfter('/', "")
    } else {
        raw
    }
    for (segment in path.split('/')) {
        require(segment != "." && segment != "..") { "地址不得包含点段" }
    }
    require(!ENCODED_DOT.containsMatchIn(path)) { "地址不得包含编码点段" }
    require(!ENCODED_SEPARATOR.containsMatchIn(path)) { "地址不得包含编码分隔符" }
}

/**
 * 失败的解释力（越小越能解释「为什么没发现日历」）：认证与 TLS 最强，其次是服务器对发现路径的拒绝（403 / 405）与协议问题
 * （非 DAV 响应、无法验证的家目录声明），再到网络层失败；「路径不存在」与「没有日历」最弱——
 * 唯一家目录 403 之后用户地址回退返回一个没有日历的有效列表时，不得让 NO_CALENDARS 覆盖那个 403。
 */
internal fun DiscoveryOutcome.Failure.explanatoryRank(): Int = when {
    failure == DiscoveryFailure.AUTH || failure == DiscoveryFailure.TLS -> 0
    httpStatus == 401 || httpStatus == 407 -> 0
    httpStatus == 403 || httpStatus == 405 -> 1
    failure == DiscoveryFailure.PARSE -> 2
    failure == DiscoveryFailure.NETWORK -> 3
    failure == DiscoveryFailure.PATH -> 4
    failure == DiscoveryFailure.NO_CALENDARS -> 5
    failure == DiscoveryFailure.NOT_FOUND -> 6
    else -> 7
}

/** [path] 是否为 [parentPath] 的直接子项：既不是父目录自身，也不是更深的后代（两者都按尾斜杠集合路径比较）。 */
internal fun isDirectChild(path: String, parentPath: String): Boolean {
    val parent = parentPath.trimEnd('/') + "/"
    if (!path.startsWith(parent)) return false
    val rest = path.removePrefix(parent).trimEnd('/')
    return rest.isNotEmpty() && '/' !in rest
}

/** 中止发现链 / 家目录验证：携带已经归类的失败（401 / 407、跨源或降级重定向、重定向过多）与触发它的原始响应（重定向过多时为 null）。 */
internal class DiscoveryAbort(val outcome: DiscoveryOutcome.Failure, val response: DavResponse? = null) : Exception()

private fun sameOriginUrl(base: HttpUrl, from: HttpUrl, value: String): HttpUrl {
    val url = from.resolve(value)
    if (url == null || OkHttpCalDavClient.originOf(url) != OkHttpCalDavClient.originOf(base)) {
        throw DiscoveryAbort(discoveryFailure(DiscoveryFailure.PATH, unsafeRedirect = true))
    }
    return url
}

// ---- 日历发现 ----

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

private class DiscoverySearch(private val client: CalDavClient, private val base: HttpUrl) {
    private val failures = mutableListOf<DiscoveryOutcome.Failure>()

    suspend fun search(): DiscoveryOutcome {
        var connected: DiscoveryResult? = null
        var unverifiableHome: DiscoveryOutcome.Failure? = null
        for (candidate in wellKnownCandidates(base)) {
            val home = resolvePrincipalHome(client, base, candidate) { failure, _ -> failures += failure } ?: continue
            if (!home.homeHrefsVerified) {
                // 服务器声明的某个家目录 href 跨源 / 带 query 等、无法验证：一个有效值加一个异源值不得被折叠成「唯一家目录」。
                // 这是服务器侧的协议问题，比后续回退产生的 NOT_FOUND / NO_CALENDARS 更能解释失败原因，单独记录并在汇总时优先
                val failure = DiscoveryOutcome.Failure(DiscoveryFailure.PATH, "服务器声明的日历家目录无法在当前服务器下验证")
                failures += failure
                if (unverifiableHome == null) unverifiableHome = failure
                continue
            }
            val homeHref = home.homeHrefs.first()
            val listing = propfindListing(client, base, checkNotNull(base.resolve(homeHref)), 1, CALENDAR_PROPS_PROPFIND) { failure, _ -> failures += failure } ?: continue
            val calendars = listing.calendars()
            if (calendars.isNotEmpty()) {
                return DiscoveryOutcome.Success(DiscoveryResult(home.principalHref, homeHref, calendars, DiscoveryResult.Route.WELL_KNOWN_CHAIN))
            }
            // principal → home-set 链路已走通、服务器只声明了一个家目录、家目录的 Depth 1 列表通过严格核验（恰为 207、完整、落在该地址、
            // 唯一自身、其余皆直属成员）却没有任何日历：这是「已连接，尚无清单」（docs/DESIGN.md §14.4），不是发现失败。
            // 仍按既有顺序尝试用户地址回退（找到日历照常成功），全部落空时以 Connected 优先于各类失败返回；
            // 列表不完整或服务器声明了多个家目录时仍按忽略失败条目的既有行为继续
            if (connected == null && home.homeHrefs.size == 1 && listing.strictDepth1(homeHref) != null) {
                connected = DiscoveryResult(home.principalHref, homeHref, emptyList(), DiscoveryResult.Route.WELL_KNOWN_CHAIN)
            }
            failures += discoveryFailure(DiscoveryFailure.NO_CALENDARS)
        }

        val userUrl = base.newBuilder().encodedPath(base.encodedPath.trimEnd('/') + "/").build()
        for (depth in listOf(1, 0)) {
            val listing = propfindListing(client, base, userUrl, depth, CALENDAR_PROPS_PROPFIND) { failure, _ -> failures += failure } ?: continue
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
        // 最有解释力的失败优先（[explanatoryRank]）：权限 / 协议问题不得被回退路径产生的「没有日历」「路径不存在」覆盖；
        // 无法验证的家目录声明是服务器侧的协议问题，仅次于网络层失败
        return connected?.let { DiscoveryOutcome.Connected(it) }
            ?: failures.firstOrNull { it.failure == DiscoveryFailure.NETWORK }
            ?: unverifiableHome
            ?: failures.minByOrNull { it.explanatoryRank() }
            ?: discoveryFailure(DiscoveryFailure.PATH)
    }

    /** 集合路径逐项严格核实：`resourcetype` / 权限 / 名称等只认恰一次、命名空间正确、显式成功 propstat 中的属性（[DavResponseElement.verifiedProp]）。 */
    private fun DavListing.calendars(): List<DiscoveredCalendar> = entries.mapNotNull { (element, href) ->
        val resourcetype = element.verifiedProp(DavXml.NS_DAV, "resourcetype")
        if (resourcetype?.hasStrictDescendant(DavXml.NS_CALDAV, "calendar") != true) return@mapNotNull null
        val privileges = element.verifiedProp(DavXml.NS_DAV, "current-user-privilege-set")
        val permission = when {
            privileges == null -> RemoteCalendarPermission.UNKNOWN
            WRITABLE_PRIVILEGES.any { privileges.hasStrictDescendant(DavXml.NS_DAV, it) } -> RemoteCalendarPermission.WRITABLE
            else -> RemoteCalendarPermission.READ_ONLY
        }
        val color = element.verifiedProp(DavXml.NS_CALDAV, "calendar-color") ?: element.verifiedProp(DavXml.NS_APPLE_ICAL, "calendar-color")
        DiscoveredCalendar(
            href, element.verifiedProp(DavXml.NS_DAV, "displayname")?.text() ?: HrefNormalizer.decoded(href).trimEnd('/').substringAfterLast('/').ifBlank { null },
            normalizeCalendarColor(color?.text()),
            element.verifiedProp(DavXml.NS_CALENDAR_SERVER, "getctag")?.text() ?: element.prop("getctag")?.text(),
            element.verifiedProp(DavXml.NS_DAV, "sync-token")?.text(),
            permission == RemoteCalendarPermission.WRITABLE, permission,
            element.declaredComponents(),
        )
    }.distinctBy { it.href }
}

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
