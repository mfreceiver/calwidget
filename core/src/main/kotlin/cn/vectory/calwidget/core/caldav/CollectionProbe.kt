package cn.vectory.calwidget.core.caldav

import java.util.UUID
import kotlinx.coroutines.CancellationException
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/**
 * 清单管理对远端集合 `supported-calendar-component-set` 的核实结论（docs/DESIGN.md §14.3）。
 * 证据 → 本枚举的映射与 [RemoteCalendarComponents] 共用同一解析（[parseComponentEvidence]）。
 */
enum class CollectionScope {
    /** ONLY：恰为 VTODO，唯一可以注册为待办清单的证据。 */
    ONLY,
    /** MIXED：明确含 VTODO 且含其他组件。 */
    MIXED,
    /** ABSENT：属性明确缺失（404 propstat），协议允许全部组件。 */
    ABSENT,
    /** OTHER：有声明但不含 VTODO。 */
    OTHER,
    /** UNCHECKED：未核实（未请求、权限错误、空 / 损坏 / 矛盾的声明、非 207 或找不到目标 href）。 */
    UNCHECKED,
}

/**
 * 一个远端集合的证据。[href] 为规范化 origin-relative 路径（含尾斜杠）。
 * [readonly] 在权限未知或未同时授予 bind 与 unbind 时为 true；
 * [etag] 为 `getetag` 去引号后的值，弱校验标记（`W/`）原样保留——集合写入口不得用它生成 If-Match；属性缺失、未经核实（缺状态、重复、冲突）或命名空间不符为 null。
 * 所有属性都只从恰出现一次、位于显式成功 propstat 的读取结果取得，任何一项无法核实都按「不是已确认的日历 / 只读 / 无 ETag」处理。
 */
data class CollectionEvidence(
    val href: String,
    val displayname: String?,
    /** `resourcetype` 含 CalDAV `calendar`。 */
    val isCalendar: Boolean,
    val scope: CollectionScope,
    val readonly: Boolean,
    val etag: String?,
    /** `supported-report-set` 含 `DAV:sync-collection`。 */
    val supportsSyncToken: Boolean,
    val declaredComponents: RemoteCalendarComponents,
    /**
     * 已正向核实为「普通 DAV 集合」：唯一、显式成功的 `DAV:resourcetype` 恰含一个直接子元素 `DAV:collection`（自身无子元素），
     * 没有 calendar 或其他类型声明。缺失、重复、错误命名空间、失败状态、未经核实一律 false；绝不由 `!isCalendar` 反推。
     */
    val isPlainCollection: Boolean = false,
)

/**
 * 已验证的日历家目录。[url] 为绝对地址（与账户服务器同源，尾斜杠）；[canBind] 为 null 表示权限未知、false 表示明确禁止 bind；
 * [childHrefs] 为 Depth 1 全部成员（排除自身）的规范化路径，且每个都是家目录的直接子项——
 * 只有列表严格完整（恰为 207、无丢弃或重复条目、每个成员都有显式成功的 propstat）时才会构造本对象，空目录是合法结果。
 */
data class CalendarHome(
    val url: String,
    val canBind: Boolean?,
    val childHrefs: Set<String>,
)

/** 家目录的 `OPTIONS` 结果；头缺失为 false / null。 */
data class CollectionCapabilities(
    val calendarAccess: Boolean,
    val extendedMkcol: Boolean,
    /** `Allow` 头的方法集合（大写）；头缺失为 null。 */
    val allow: Set<String>?,
)

/**
 * 集合的 Depth 1 成员概览：[memberCount] 排除自身；
 * [taskCount] 仅凭明确的 VTODO 证据计数（`getcontenttype` 含 `text/calendar` 且 `component=VTODO`、或位于仅支持 VTODO 的集合内、
 * 或 `content-class` 声明为 VTODO），任一成员类型不明时为 null。
 */
data class MemberSummary(
    val memberCount: Int,
    val taskCount: Int?,
    val self: CollectionEvidence? = null,
    /** 全部成员均为有强 ETag 的待办资源时提供，键为保留文件路径的同源 href。 */
    val inventory: Map<String, String>? = null,
)

/**
 * [CollectionProbe.read] 的结果：仅合法 207 且目标 href 位于成功 propstat 才是 [Found]；其余状态（含同路径 404）原样返回 [Http]。
 * 读取被重定向到其他地址（路径不一致）时抛 [CalDavException]（REDIRECT / PROTOCOL），绝不以 [Http] 形式交给调用方结算缺席。
 */
sealed interface CollectionRead {
    data class Found(val evidence: CollectionEvidence) : CollectionRead
    data class Http(val response: DavResponse) : CollectionRead
}

/**
 * 清单管理（docs/DESIGN.md §14.4）的协议原语层：家目录验证、能力探测、路径 / 名称 / 请求体构造与响应解析。
 * 约定：`url` 参数为绝对同源地址；`href` 为规范 origin-relative 路径含尾斜杠；所有列表仅完整有效才返回，拒绝把失败解析为空。
 * 家目录验证与读取类探测的 HTTP 非成功状态（401 / 403 / 404 / 507 等）以 [CollectionHttpException] 原样保留 [DavResponse] 供上层区分，
 * 网络 / 重定向 / 协议错误用 [CalDavException]。
 */
interface CollectionProbe {
    /**
     * 从 `client.serverUrl` 重走 principal → calendar-home-set；[expectedHomeUrl] 非空时须与解析结果一致，否则抛 `CalDavException(PROTOCOL)`。
     * 要求：服务器声明的全部家目录 href 都能在账户服务器下规范化（解析前通过原始预检）且恰有一个；家目录 Depth 1 列表通过严格核验——
     * 恰为 207、无丢弃或重复条目、落在请求的家目录地址上（同源跳到别的路径 / 查询不算）、唯一的自身证据、其余成员都是家目录的直接子项、
     * 每条目带显式成功的 propstat——任一条件不满足抛 `CalDavException(PROTOCOL)`，绝不把不完整的列表当作空目录。
     * 多个 well-known 候选位置的失败里保留最有解释力的一个（403 / 协议错误优先于 404）。
     */
    suspend fun verifyHome(expectedHomeUrl: String? = null): CalendarHome

    suspend fun capabilities(homeUrl: String): CollectionCapabilities
    fun newSlug(): String
    /** [slug] 拼接到家目录路径之后得到的规范 href（直接子项，仅一层）。 */
    fun childHref(homeUrl: String, slug: String): String
    fun absoluteUrl(homeUrl: String, href: String): String

    /**
     * 先去首尾空白（[String.trim]：按 Unicode 空白判定，首尾的空格、制表符、换行、回车、不换行空格等都会被移除），
     * 再校验（1–64 个 Unicode 码点、无控制符、无非法 XML 字符）。名称**内部**的制表符 / 换行属于控制符，一律拒绝
     * （只有首尾的会被 trim 掉）；去空白后为空按不合法处理。不合法时抛 [IllegalArgumentException]。
     */
    fun normalizeName(name: String): String
    fun mkcalendarBody(name: String): String
    fun mkcolBody(name: String): String
    fun proppatchBody(name: String): String
    /** Depth 0 读取集合证据：落地地址必须就是请求的目标（同源且路径一致），同源重定向到他处后的 404 不能证明目标缺席。 */
    suspend fun read(url: String): CollectionRead
    fun parseEvidence(response: DavResponse, expectedHref: String): CollectionEvidence
    fun displayNamePatched(response: DavResponse, expectedHref: String): Boolean
    /**
     * Depth 1 成员概览，与 [verifyHome] 共用同一套严格核验（恰为 207、完整、落在请求地址上、唯一自身、全部直属成员、每条目显式成功 propstat）。
     * 非成功 HTTP 状态以 [CollectionHttpException] 原样保留；成功状态却不是 207、列表不完整、含非直属成员、被重定向到别的地址
     * 一律抛 `CalDavException(PROTOCOL)`（3xx 为 REDIRECT），绝不返回空的 [MemberSummary]。
     */
    suspend fun members(url: String): MemberSummary
}

internal const val HOME_LISTING_PROPFIND =
    """<?xml version="1.0" encoding="utf-8"?><d:propfind xmlns:d="DAV:"><d:prop><d:resourcetype/><d:displayname/><d:current-user-privilege-set/></d:prop></d:propfind>"""

internal const val COLLECTION_PROPS_PROPFIND =
    """<?xml version="1.0" encoding="utf-8"?><d:propfind xmlns:d="DAV:" xmlns:c="urn:ietf:params:xml:ns:caldav"><d:prop><d:resourcetype/><d:displayname/><c:supported-calendar-component-set/><d:current-user-privilege-set/><d:getetag/><d:supported-report-set/></d:prop></d:propfind>"""

private const val MEMBER_LISTING_PROPFIND =
    """<?xml version="1.0" encoding="utf-8"?><d:propfind xmlns:d="DAV:" xmlns:c="urn:ietf:params:xml:ns:caldav" xmlns:cs="http://calendarserver.org/ns/"><d:prop><d:resourcetype/><d:displayname/><d:current-user-privilege-set/><d:getcontenttype/><d:getetag/><cs:content-class/><c:supported-calendar-component-set/></d:prop></d:propfind>"""

/** 集合路径段：RFC 3986 unreserved / sub-delims 子集，且不得以点开头（拒绝 `.`、`..`）。 */
private val SLUG_PATTERN = Regex("[A-Za-z0-9_-][A-Za-z0-9._~-]*")
private const val MAX_NAME_CODE_POINTS = 64
private const val CALDAV_XMLNS = """xmlns:c="urn:ietf:params:xml:ns:caldav""""

class DefaultCollectionProbe(private val client: CalendarCollectionClient) : CollectionProbe {

    private val base: HttpUrl
        get() = normalizeServerUrl(client.serverUrl) ?: throw CalDavException("服务器地址不正确")

    // ---- 家目录验证 ----

    override suspend fun verifyHome(expectedHomeUrl: String?): CalendarHome = verified {
        val base = base
        val expected = expectedHomeUrl?.takeIf { it.isNotBlank() }?.let {
            try {
                normalizeHref(it)
            } catch (e: IllegalArgumentException) {
                // 账户记录的期望地址与当前服务器不同源 / 不可解析：按协议错误处理，不退化成参数错误
                throw CalDavException("账户记录的日历家目录地址无法在当前服务器下解析", e)
            }
        }
        var failure: DiscoveryOutcome.Failure? = null
        var failureResponse: DavResponse? = null
        var home: PrincipalHome? = null
        for (candidate in wellKnownCandidates(base)) {
            home = resolvePrincipalHome(client, base, candidate, strictHrefs = true) { f, r ->
                // 多个候选位置的失败里保留最有解释力的一个（后续候选的 404 不得覆盖先前的 403 / 协议错误）
                val current = failure
                if (current == null || f.explanatoryRank() < current.explanatoryRank()) {
                    failure = f
                    failureResponse = r
                }
            }
            if (home != null) break
        }
        val resolved = home ?: throw unresolvedHome(failure, failureResponse)
        if (!resolved.homeHrefsVerified) throw CalDavException("服务器声明的日历家目录无法在当前服务器下验证")
        val hrefs = resolved.homeHrefs
        if (hrefs.size != 1) throw CalDavException("服务器声明了 ${hrefs.size} 个日历家目录，无法确定唯一家目录")
        val homeHref = hrefs.single()
        if (expected != null && expected != homeHref) throw CalDavException("日历家目录与账户记录不一致")
        val homeUrl = base.resolve(homeHref) ?: throw CalDavException("日历家目录地址不正确")
        // 家目录自身的失败一律中止：不完整 / 失败的 Depth 1 列表绝不能被当作空目录
        val listing = propfindListing(client, base, homeUrl, 1, HOME_LISTING_PROPFIND, strictHrefs = true) { f, r -> throw DiscoveryAbort(f, r) }
            ?: throw CalDavException("日历家目录列表不可用")
        // 与成员概览共用同一套严格 Depth 1 核验：恰为 207、完整、落在请求的 homeUrl 上（同源跳到别的路径 / 查询不算）、唯一自身、其余皆直属成员
        val strict = listing.strictDepth1(homeHref)
            ?: throw CalDavException("日历家目录的 Depth 1 列表未通过严格核验：${listing.strictDepth1Rejection(homeHref) ?: "未知原因"}")
        val privileges = strict.self.verifiedProp(DavXml.NS_DAV, "current-user-privilege-set")
        CalendarHome(
            url = homeUrl.toString(),
            canBind = privileges.grants("bind"),
            childHrefs = strict.members.map { it.second }.toSet(),
        )
    }

    override suspend fun capabilities(homeUrl: String): CollectionCapabilities {
        val response = client.options(collectionUrl(homeUrl).toString())
        if (!response.isSuccess) throw CollectionHttpException(response)
        val dav = response.header("DAV")?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }
        return CollectionCapabilities(
            calendarAccess = dav?.any { it.equals("calendar-access", ignoreCase = true) } == true,
            extendedMkcol = dav?.any { it.equals("extended-mkcol", ignoreCase = true) } == true,
            allow = response.header("Allow")?.split(',')?.map { it.trim().uppercase() }?.filter { it.isNotEmpty() }?.toSet(),
        )
    }

    // ---- 路径与名称 ----

    /** `todo-` + 32 位小写 UUID 十六进制（无连字符），满足 [SLUG_PATTERN]。 */
    override fun newSlug(): String = "todo-" + UUID.randomUUID().toString().replace("-", "")

    override fun childHref(homeUrl: String, slug: String): String {
        require(SLUG_PATTERN.matches(slug)) { "清单路径段只能包含字母、数字、- . _ ~，且不得以点开头" }
        val home = homeCollectionUrl(homeUrl)
        val homePath = home.encodedPath.trimEnd('/') + "/"
        val child = home.newBuilder().addPathSegment(slug).build()
        val childPath = child.encodedPath.trimEnd('/') + "/"
        // 解析后再核对：同源且父路径恰为家目录（直接子项，仅一层）
        if (OkHttpCalDavClient.originOf(child) != OkHttpCalDavClient.originOf(base) || childPath != homePath + slug + "/") {
            throw IllegalArgumentException("清单路径必须是日历家目录的直接子项")
        }
        return childPath
    }

    override fun absoluteUrl(homeUrl: String, href: String): String {
        val home = homeCollectionUrl(homeUrl)
        require(href.startsWith("/") && !href.startsWith("//")) { "集合 href 必须是同源绝对路径" }
        rejectUnsafeRaw(href, hasAuthority = false)
        val target = home.resolve(href) ?: throw IllegalArgumentException("集合 href 不正确")
        val homePath = home.encodedPath.trimEnd('/') + "/"
        val path = target.encodedPath.trimEnd('/') + "/"
        if (OkHttpCalDavClient.originOf(target) != OkHttpCalDavClient.originOf(home) ||
            target.encodedUsername.isNotEmpty() || target.encodedPassword.isNotEmpty() ||
            target.encodedQuery != null || target.encodedFragment != null || ENCODED_SEPARATOR.containsMatchIn(target.encodedPath)
        ) {
            throw IllegalArgumentException("集合 href 必须是与账户同源的绝对路径，且不含用户信息、查询、片段或编码分隔符")
        }
        if (path != homePath && !path.startsWith(homePath)) throw IllegalArgumentException("集合 href 必须位于日历家目录之下")
        return target.newBuilder().encodedPath(path).build().toString()
    }

    override fun normalizeName(name: String): String {
        val trimmed = name.trim()
        require(trimmed.isNotEmpty()) { "清单名称不能为空" }
        var index = 0
        var count = 0
        while (index < trimmed.length) {
            val codePoint = trimmed.codePointAt(index)
            index += Character.charCount(codePoint)
            count++
            require(!(codePoint < 0x20 || codePoint in 0x7F..0x9F)) { "清单名称不得包含控制字符" }
            require(isXmlChar(codePoint)) { "清单名称包含非法字符" }
        }
        require(count <= MAX_NAME_CODE_POINTS) { "清单名称长度须为 1–$MAX_NAME_CODE_POINTS 个字符" }
        return trimmed
    }

    // ---- 请求体 ----

    override fun mkcalendarBody(name: String): String {
        val displayname = escapeXmlText(normalizeName(name))
        return "<?xml version=\"1.0\" encoding=\"utf-8\"?><c:mkcalendar xmlns:c=\"urn:ietf:params:xml:ns:caldav\" xmlns:d=\"DAV:\">" +
            "<d:set><d:prop><d:displayname>$displayname</d:displayname>" +
            "<c:supported-calendar-component-set><c:comp name=\"VTODO\"/></c:supported-calendar-component-set>" +
            "</d:prop></d:set></c:mkcalendar>"
    }

    override fun mkcolBody(name: String): String {
        val displayname = escapeXmlText(normalizeName(name))
        return "<?xml version=\"1.0\" encoding=\"utf-8\"?><d:mkcol xmlns:d=\"DAV:\" $CALDAV_XMLNS>" +
            "<d:set><d:prop><d:resourcetype><d:collection/><c:calendar/></d:resourcetype>" +
            "<d:displayname>$displayname</d:displayname>" +
            "<c:supported-calendar-component-set><c:comp name=\"VTODO\"/></c:supported-calendar-component-set>" +
            "</d:prop></d:set></d:mkcol>"
    }

    override fun proppatchBody(name: String): String {
        val displayname = escapeXmlText(normalizeName(name))
        return "<?xml version=\"1.0\" encoding=\"utf-8\"?><d:propertyupdate xmlns:d=\"DAV:\"><d:set><d:prop>" +
            "<d:displayname>$displayname</d:displayname>" +
            "</d:prop></d:set></d:propertyupdate>"
    }

    // ---- 读取与解析 ----

    override suspend fun read(url: String): CollectionRead {
        val target = collectionUrl(url)
        val response = client.propfind(target.toString(), 0, COLLECTION_PROPS_PROPFIND)
        requireLanding(response, target)
        val href = target.encodedPath.trimEnd('/') + "/"
        val element = locate(response, href, target) ?: return CollectionRead.Http(response)
        return CollectionRead.Found(evidenceOf(element, href))
    }

    override fun parseEvidence(response: DavResponse, expectedHref: String): CollectionEvidence {
        val href = normalizeHref(expectedHref)
        val fallback = base.resolve(href) ?: throw IllegalArgumentException("集合 href 不正确：$expectedHref")
        val element = locate(response, href, fallback) ?: return unchecked(href)
        return evidenceOf(element, href)
    }

    override fun displayNamePatched(response: DavResponse, expectedHref: String): Boolean {
        val href = normalizeHref(expectedHref)
        val fallback = base.resolve(href) ?: throw IllegalArgumentException("集合 href 不正确：$expectedHref")
        val element = locate(response, href, fallback) ?: return false
        // 目标资源不得有任何失败的 propstat（无失败依赖）；displayname 必须恰好出现一次且位于显式声明成功的 propstat 中
        if (element.propstats.any { it.status !in 200..299 }) return false
        val withName = element.propstats.filter { it.davProp("displayname") != null }
        val propstat = withName.singleOrNull() ?: return false
        return propstat.statusDeclared && "displayname" !in propstat.duplicated
    }

    /**
     * Depth 1 成员概览：与 [verifyHome] 共用同一套严格 Depth 1 核验（恰为 207、完整、落在请求的 [url] 上、唯一自身、其余皆直属成员、
     * 每条目显式成功 propstat）。非成功 HTTP 状态（401 / 403 / 404 / 507 等）以 [CollectionHttpException] 原样保留；
     * 成功状态却不是 207（如 200 + multistatus）、列表不完整、被重定向到别的地址一律 [CalDavException]（PROTOCOL），绝不返回空的 [MemberSummary]。
     */
    override suspend fun members(url: String): MemberSummary = verified {
        val target = collectionUrl(url)
        val listing = propfindListing(client, base, target, 1, MEMBER_LISTING_PROPFIND, strictHrefs = true) { f, r -> throw DiscoveryAbort(f, r) }
            ?: throw CalDavException("集合成员列表不可用")
        val selfHref = target.encodedPath.trimEnd('/') + "/"
        val strict = listing.strictDepth1(selfHref)
            ?: throw CalDavException("集合成员列表未通过严格核验：${listing.strictDepth1Rejection(selfHref) ?: "未知原因"}")
        // 集合自身严格核实为仅支持 VTODO 时，其中没有 component 参数的 text/calendar 成员才能被确认为 VTODO 资源
        val todoOnly = parseComponentEvidenceStrict(strict.self).toCollectionScope() == CollectionScope.ONLY
        var tasks = 0
        var unknown = false
        val inventory = mutableMapOf<String, String>()
        for ((element, path) in strict.members) {
            if (element.verifiedProp(DavXml.NS_DAV, "resourcetype")?.hasStrictDescendant(DavXml.NS_DAV, "collection") == true) continue
            val contentType = element.verifiedProp(DavXml.NS_DAV, "getcontenttype")?.text()
            val contentClass = element.verifiedProp(DavXml.NS_CALENDAR_SERVER, "content-class")?.text()
            when (isTaskResource(contentType, contentClass, todoOnly)) {
                true -> {
                    tasks++
                    val type = element.verifiedProp(DavXml.NS_DAV, "resourcetype")
                    val etag = element.verifiedProp(DavXml.NS_DAV, "getetag")?.text()?.trim()
                    if (type != null && type.directChildCount() == 0 && !element.href.endsWith('/') &&
                        etag != null && etag.matches(Regex("\"[^\"\\s]+\""))) {
                        inventory[path.trimEnd('/')] = etag.removeSurrounding("\"")
                    }
                }
                null -> unknown = true
                else -> Unit
            }
        }
        MemberSummary(
            strict.members.size, if (unknown) null else tasks, evidenceOf(strict.self, selfHref),
            inventory.takeIf { todoOnly && it.size == strict.members.size },
        )
    }

    // ---- 内部 ----

    private suspend fun <T> verified(block: suspend () -> T): T = try {
        block()
    } catch (e: DiscoveryAbort) {
        throw abortToException(e.outcome, e.response)
    }

    /** 家目录验证链路中止：任何 3xx 归为 REDIRECT（即使没有 Location 也证明不了落在家目录上），HTTP 层面的其余非成功状态（401 / 403 / 404 / 507 等）
     *  以 [CollectionHttpException] 原样交给上层区分；解析失败、网络、重定向仍是 [CalDavException]。 */
    private fun abortToException(outcome: DiscoveryOutcome.Failure, response: DavResponse?): Exception = when {
        response != null && response.isAnyRedirect ->
            CalDavException("日历家目录的请求被重定向（HTTP ${response.code}），已拒绝跟随", kind = CalDavFailure.REDIRECT)
        response != null && outcome.failure != DiscoveryFailure.PARSE -> CollectionHttpException(response)
        else -> DiscoveryAbort(outcome).toCalDavException()
    }

    private fun unresolvedHome(failure: DiscoveryOutcome.Failure?, response: DavResponse?): Exception =
        failure?.let { abortToException(it, response) } ?: CalDavException("未找到可验证的日历家目录")

    /**
     * 仅接受与账户服务器同源、无用户信息 / 查询 / 片段的绝对家目录地址；解析前先做原始字符串预检（[rejectUnsafeRaw]）。
     */
    private fun homeCollectionUrl(homeUrl: String): HttpUrl {
        rejectUnsafeRaw(homeUrl, hasAuthority = true)
        val url = homeUrl.toHttpUrlOrNull() ?: throw IllegalArgumentException("家目录地址不正确")
        if (url.encodedUsername.isNotEmpty() || url.encodedPassword.isNotEmpty() || url.encodedQuery != null || url.encodedFragment != null) {
            throw IllegalArgumentException("家目录地址不得包含用户信息、查询或片段")
        }
        if (OkHttpCalDavClient.originOf(url) != OkHttpCalDavClient.originOf(base)) throw IllegalArgumentException("家目录必须与账户服务器同源")
        return url
    }

    /**
     * 读取类探测（[read] / [members] / [capabilities]）的目标地址：不正确或与账户服务器不同源的地址按协议错误拒绝，
     * 绝不向其他源发请求（地址来自持久化的 href，属运行期数据而非调用方参数，故不抛 [IllegalArgumentException]）。
     */
    private fun collectionUrl(url: String): HttpUrl = try {
        homeCollectionUrl(url)
    } catch (e: IllegalArgumentException) {
        throw CalDavException("集合地址必须是与账户服务器同源的绝对路径，且不含用户信息、查询、片段、点段或编码分隔符", e)
    }

    /** href 统一为尾斜杠路径（调用参数与持久化的 href 同样先经 [rejectUnsafeRaw] 预检，不折叠空白 / 点段）；绝对地址须经 [HrefNormalizer] 同源校验。 */
    private fun normalizeHref(href: String): String {
        rejectUnsafeRaw(href, hasAuthority = "://" in href)
        val canonical = if (href.startsWith("/")) HrefNormalizer.canonicalize(href, base.toString()) else href.toHttpUrlOrNull()?.let { HrefNormalizer.canonicalize(it.toString(), base.toString()) }
        return canonical?.let { it.trimEnd('/') + "/" } ?: throw IllegalArgumentException("集合 href 必须是与账户同源的绝对路径：$href")
    }

    private fun landingOf(response: DavResponse, fallback: HttpUrl): HttpUrl? =
        (response.finalUrl ?: fallback.toString()).toHttpUrlOrNull()
            ?.takeIf { OkHttpCalDavClient.originOf(it) == OkHttpCalDavClient.originOf(base) }

    /**
     * 读类探测的落地地址必须就是请求的目标（同源且路径一致）：同源重定向到他处后再 404 证明不了目标缺席，
     * 任何 3xx（含 304 / 305 / 306 等不用于重定向的状态）归为 REDIRECT、其余归为 PROTOCOL，绝不进入创建重试或删除结算。
     */
    private fun requireLanding(response: DavResponse, target: HttpUrl) {
        // 3xx 本身就不是读取结果：无论客户端是否跟随，都归为 REDIRECT（没有 Location 的 3xx 同样不会落到目标）
        if (response.isAnyRedirect) throw CalDavException("集合读取被重定向到其他地址，已拒绝跟随", kind = CalDavFailure.REDIRECT)
        if (response.landedOn(target.toString())) return
        throw CalDavException("集合读取落到了其他地址，无法核实目标")
    }

    /** 仅合法 207 且包含目标 href 的成功 propstat 才返回该 response 元素。 */
    private fun locate(response: DavResponse, expectedPath: String, fallback: HttpUrl): DavResponseElement? {
        if (response.code != 207) return null
        val landing = landingOf(response, fallback) ?: return null
        val parsed = DavXml.parseMultistatus(response.body)
        if (!parsed.valid) return null
        val element = parsed.responses.filter { item -> collectionHrefStrict(item.href, landing)?.let { sameCollection(it, expectedPath) } == true }
            .singleOrNull() ?: return null
        return element.takeIf { !it.statusMalformed && (it.status == null || it.status in 200..299) && !it.propsFailed }
    }

    private fun evidenceOf(element: DavResponseElement, href: String): CollectionEvidence {
        // 集合证据逐项严格核实（[DavResponseElement.verifiedProp]）：属性恰出现一次、命名空间正确、位于显式成功的 propstat；
        // 缺状态 / 重复 / 跨 propstat 冲突 / 外来命名空间一律 null——resourcetype 不明即不是已确认的日历，权限不明即只读，
        // ETag 不明即无条件写入的前置值缺失。弱 ETag（`W/"..."`）原样保留，由写入口拒绝生成 If-Match。
        val evidence = parseComponentEvidenceStrict(element)
        val privileges = element.verifiedProp(DavXml.NS_DAV, "current-user-privilege-set")
        val reports = element.verifiedProp(DavXml.NS_DAV, "supported-report-set")
        val resourcetype = element.verifiedProp(DavXml.NS_DAV, "resourcetype")
        return CollectionEvidence(
            href = href,
            displayname = element.verifiedProp(DavXml.NS_DAV, "displayname")?.text(),
            // 日历类型声明只认 resourcetype 的直接 CalDAV `calendar` 子元素（伪嵌套的不算）。
            isCalendar = resourcetype?.hasDirectType(DavXml.NS_CALDAV, "calendar") == true,
            scope = evidence.toCollectionScope(),
            readonly = !(privileges.grants("bind") == true && privileges.grants("unbind") == true),
            etag = element.verifiedProp(DavXml.NS_DAV, "getetag")?.text()?.let(EtagNormalizer::forStorage),
            supportsSyncToken = reports?.hasStrictDescendant(DavXml.NS_DAV, "sync-collection") == true,
            declaredComponents = evidence.toRemoteComponents(),
            isPlainCollection = isPlainCollectionType(resourcetype),
        )
    }

    /**
     * 正向核实「普通 DAV 集合」（astra 裁决 round3-decision-pending-create「证据与状态机」）：[resourcetype] 须经 [verifiedProp]
     * 核实（唯一、显式成功、DAV: 命名空间、无重复 / 跨 propstat 冲突），且恰有一个直接子元素 `DAV:collection`、该子元素自身无子元素
     * （无伪嵌套），没有 calendar 或任何其他类型声明。任一条件不满足为 false。
     */
    private fun isPlainCollectionType(resourcetype: DavProp?): Boolean {
        val prop = resourcetype ?: return false
        if (prop.directChildCount() != 1) return false
        return prop.hasDirectType(DavXml.NS_DAV, "collection")
    }

    private fun unchecked(href: String) = CollectionEvidence(
        href, null, false, CollectionScope.UNCHECKED, readonly = true, etag = null, supportsSyncToken = false,
        declaredComponents = RemoteCalendarComponents.UNKNOWN,
    )

    private fun DiscoveryAbort.toCalDavException(): CalDavException = CalDavException(
        "无法验证日历家目录：${outcome.detail}",
        kind = when {
            outcome.failure == DiscoveryFailure.NETWORK || outcome.failure == DiscoveryFailure.TLS -> CalDavFailure.NETWORK
            outcome.unsafeRedirect -> CalDavFailure.REDIRECT
            else -> CalDavFailure.PROTOCOL
        },
    )
}

/**
 * 成员是否为 VTODO 资源：`true` 是、`false` 明确不是、`null` 类型不明（含证据互相矛盾）。
 * 证据有三类，每一类为 true / false / null（不明），**全部一致**才下结论；任何一类不明或两类矛盾都返回 null：
 * - `content-class`（调用方已核实为 CalendarServer 命名空间、显式成功）：VTODO → true，其他值 → false，缺失 → null；
 * - `getcontenttype`：缺失 → null；非 `text/calendar` 的 MIME 类型 → null（类型不明，不得计为零任务）；
 *   `component=VTODO` → true，`component=<其他>` → false，无 `component` 参数 → null（交给下面两条）；
 * - 位于严格核实为仅支持 VTODO 的集合内：无 `component` 参数的 `text/calendar` 资源 → true；否则 → null。
 */
private fun isTaskResource(contentType: String?, contentClass: String?, todoOnlyCollection: Boolean): Boolean? {
    val classValue = contentClass?.substringAfterLast(':')?.substringAfterLast('/')?.trim()?.uppercase()?.ifEmpty { null }
    val fromClass = when (classValue) {
        null -> null
        "VTODO" -> true
        else -> false
    }
    var fromType: Boolean? = null
    var textCalendar = false
    if (contentType != null) {
        val type = contentType.trim()
        val mediaType = type.substringBefore(';').trim().lowercase().ifEmpty { null }
        if (mediaType == "text/calendar") {
            textCalendar = true
            val component = type.substringAfter(';', "").split(';')
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .map { it.substringBefore('=') to it.substringAfter('=', "") }
                .firstOrNull { (key, _) -> key.trim().equals("component", ignoreCase = true) }
                ?.second?.trim()?.trim('"')?.uppercase()?.ifEmpty { null }
            fromType = when (component) {
                "VTODO" -> true
                null -> null
                else -> false
            }
        } else if (mediaType != null && classValue != null) {
            // 有明确的非日历 MIME 类型又有 content-class：两者不可能同时成立
            return null
        }
    }
    val fromCollection = if (textCalendar && fromType == null && fromClass == null && todoOnlyCollection) true else null
    val evidence = listOfNotNull(fromClass, fromType, fromCollection)
    return when {
        evidence.isEmpty() -> null
        evidence.all { it } -> true
        evidence.none { it } -> false
        else -> null
    }
}

/** 权限属性（`current-user-privilege-set`）是否授予 [privilege]：属性缺失 / 未经核实为 null（未知）；`DAV:write` / `DAV:all` 聚合视为授予；只认 `DAV:` 命名空间的元素。 */
private fun DavProp?.grants(privilege: String): Boolean? {
    val prop = this ?: return null
    if (prop.hasStrictDescendant(DavXml.NS_DAV, privilege) || prop.hasStrictDescendant(DavXml.NS_DAV, "all") || prop.hasStrictDescendant(DavXml.NS_DAV, "write")) return true
    return false
}

private fun DavPropstat.davProp(name: String): DavProp? =
    props[name]?.takeIf { it.namespace.isNullOrEmpty() || it.namespace == DavXml.NS_DAV }

/** XML 1.0 Char 产生式：制表 / 换行 / 回车、BMP 中除代理区与 U+FFFE/U+FFFF 外的字符、补充平面字符。 */
private fun isXmlChar(codePoint: Int): Boolean =
    codePoint == 0x9 || codePoint == 0xA || codePoint == 0xD ||
        codePoint in 0x20..0xD7FF || codePoint in 0xE000..0xFFFD || codePoint in 0x10000..0x10FFFF

/** 文本节点转义（`& < > " '`），其余字符原样输出（请求体以 UTF-8 发送）。 */
internal fun escapeXmlText(text: String): String = buildString(text.length) {
    for (ch in text) {
        when (ch) {
            '&' -> append("&amp;")
            '<' -> append("&lt;")
            '>' -> append("&gt;")
            '"' -> append("&quot;")
            '\'' -> append("&apos;")
            else -> append(ch)
        }
    }
}
