package cn.vectory.calwidget.core.caldav

enum class RemoteCalendarPermission { WRITABLE, READ_ONLY, UNKNOWN }

/** 日历发现结果中的一个远端日历集合。 */
data class DiscoveredCalendar(
    /** 规范化 origin-relative 路径（如 `/user/cal/work/`）。 */
    val href: String,
    val displayName: String?,
    /** `#RRGGBB` 形式；远端未设置或解析失败为 null。 */
    val color: String?,
    val ctag: String?,
    val syncToken: String?,
    /** 远端是否可写（current-user-privilege-set 含 write/write-content）。 */
    val remoteWritable: Boolean,
    val permission: RemoteCalendarPermission = if (remoteWritable) RemoteCalendarPermission.WRITABLE else RemoteCalendarPermission.READ_ONLY,
)

data class DiscoveryResult(
    val principalUrl: String?,
    val homeSetUrl: String?,
    val calendars: List<DiscoveredCalendar>,
    /** 实际使用的发现路径（用于诊断展示）。 */
    val route: Route,
) {
    enum class Route { WELL_KNOWN_CHAIN, USER_URL_DEPTH1, USER_URL_SINGLE_COLLECTION }
}

/** 诊断用的失败原因分类。 */
enum class DiscoveryFailure {
    NETWORK,
    TLS,
    AUTH,
    NOT_FOUND,
    PATH,
    PARSE,
    NO_CALENDARS,
}

sealed interface DiscoveryOutcome {
    data class Success(val result: DiscoveryResult) : DiscoveryOutcome
    data class Failure(
        val failure: DiscoveryFailure,
        val detail: String,
        val httpStatus: Int? = null,
        val unsafeRedirect: Boolean = false,
    ) : DiscoveryOutcome
}

/** 日历发现（兼容 Radicale 多路径形态）。 */
interface CalendarDiscovery {
    suspend fun discover(serverUrl: String, username: String, password: String): DiscoveryOutcome
}
