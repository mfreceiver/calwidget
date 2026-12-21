package cn.vectory.calwidget.core.caldav

enum class RemoteCalendarPermission { WRITABLE, READ_ONLY, UNKNOWN }

/**
 * 远端 `supported-calendar-component-set`（RFC 4791 §5.2.3）声明的组件证据，
 * 与 `Calendar.DeclaredComponents` 共用同一 [storageKey]（docs/DESIGN.md §14.3 映射表）。
 * 旧四值（[UNKNOWN] / [VEVENT] / [VTODO] / [BOTH]）保持原键；新增四值区分
 * 「恰为 VTODO」「VTODO 与其他组件混存」「属性明确缺失」「有声明但不含 VTODO」。
 */
enum class RemoteCalendarComponents(val storageKey: String) {
    UNKNOWN("UNKNOWN"),
    VEVENT("VEVENT"),
    VTODO("VTODO"),
    BOTH("VEVENT,VTODO"),
    VTODO_ONLY("VTODO_ONLY"),
    VTODO_MIXED("VTODO_MIXED"),
    ABSENT("ABSENT"),
    OTHER("OTHER"),
    ;

    companion object {
        /** 按 [storageKey] 反查（与 `Calendar.DeclaredComponents.fromStorageKey` 同规则），未知键回退 [UNKNOWN]。 */
        fun fromStorageKey(key: String?): RemoteCalendarComponents =
            entries.firstOrNull { it.storageKey == key } ?: UNKNOWN
    }
}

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
    /** 远端 `supported-calendar-component-set` 声明的组件类型；未返回或不含 VEVENT/VTODO 时为 [RemoteCalendarComponents.UNKNOWN]。 */
    val declaredComponents: RemoteCalendarComponents = RemoteCalendarComponents.UNKNOWN,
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

    /**
     * 已连接并通过验证（principal → calendar-home-set 链路走通，家目录的 Depth 1 列表完整有效），但服务器上还没有任何日历 / 清单：
     * 账户可以保存，清单可随后在家目录下创建。不是失败——调用方不得把它显示成错误。
     */
    data class Connected(val result: DiscoveryResult) : DiscoveryOutcome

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
