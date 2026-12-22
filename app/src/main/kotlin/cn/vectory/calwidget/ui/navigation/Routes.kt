package cn.vectory.calwidget.ui.navigation

import cn.vectory.calwidget.core.model.AppSettings
import cn.vectory.calwidget.core.series.OccurrenceId
import cn.vectory.calwidget.core.series.DefaultOccurrenceIdCodec

/**
 * Compose Navigation 路由表。路径和查询携带页面参数，编辑器草稿保存在目标导航项的状态中。
 *
 * - 主界面顶层标签：[CALENDAR] / [TODOS] / [CONTACTS]（按 [SuiteNavigationPolicy] 动态显隐）
 * - 设置：[SETTINGS] 及其子页
 * - 事件详情（查看模式）：[detail]；冲突消解：[recovery]
 * - 快捷创建：[quickCreate]；完整编辑器：[editor]
 * - 待办编辑：[todoEditor]；通讯录编辑：[contactEditor]
 */
object Routes {
    const val CALENDAR = "calendar"
    const val TODOS = "todos"
    const val TODO_OPEN = "todo-open/{todoId}"
    const val TODO_CONFLICTS = "todo-open/conflicts"
    const val CONTACTS = "contacts"

    const val ARG_TODO_ID = "todoId"
    const val NEW_TODO_ID = "new"
    const val TODO_EDITOR = "todo-editor/{$ARG_TODO_ID}"
    fun todoEditor(todoId: String? = null): String = "todo-editor/${todoId?.takeIf { it.isNotBlank() } ?: NEW_TODO_ID}"

    const val ARG_CONTACT_ID = "contactId"
    const val NEW_CONTACT_ID = "new"
    const val CONTACT_EDITOR = "contact-editor/{$ARG_CONTACT_ID}"
    fun contactEditor(contactId: String? = null): String = "contact-editor/${contactId?.takeIf { it.isNotBlank() } ?: NEW_CONTACT_ID}"

    const val SETTINGS = "settings"
    const val SETTINGS_ACCOUNT = "settings/account"
    const val SETTINGS_CALENDARS = "settings/calendars"
    const val ARG_CALENDAR_ID = "calendarId"
    /** 第 3 轮契约 §1：日历管理带本地日历 ID 定位（`settings/calendars?calendarId=…`），与无参入口共用同一页面。 */
    const val SETTINGS_CALENDARS_PATTERN = "$SETTINGS_CALENDARS?$ARG_CALENDAR_ID={$ARG_CALENDAR_ID}"
    /** ID 经 RFC 3986 编码一次（与 `Uri.encode` 一致），导航图由 NavType 自动解码一次；空白 ID 视为无参。 */
    fun settingsCalendars(calendarId: String? = null): String =
        if (calendarId.isNullOrBlank()) SETTINGS_CALENDARS
        else "$SETTINGS_CALENDARS?$ARG_CALENDAR_ID=${encodeCalendarId(calendarId)}"

    private fun encodeCalendarId(value: String): String = buildString {
        for (byte in value.toByteArray(Charsets.UTF_8)) {
            val c = byte.toInt() and 0xFF
            val ch = c.toChar()
            if (ch.isLetterOrDigit() && c < 0x80 || ch in "-_.!~*'()") {
                append(ch)
            } else {
                append('%')
                append(HEX[c shr 4])
                append(HEX[c and 0x0F])
            }
        }
    }

    private const val HEX = "0123456789ABCDEF"
    const val SETTINGS_DEFAULTS = "settings/defaults"
    const val SETTINGS_VIEW = "settings/view"
    const val SETTINGS_SYNC = "settings/sync"
    /** 1.1.0 第一期（契约 §6）：分类设置子页。 */
    const val SETTINGS_TODOS = "settings/todos"
    const val SETTINGS_TODO_LISTS = "settings/todos/lists"
    const val SETTINGS_CONTACTS = "settings/contacts"
    const val ARG_SYNC_FOCUS = "focus"
    /** 同步页带定位参数：`settings/sync?focus=todos|contacts|contact_diagnostics|contact_conflicts`；无参仍用 [SETTINGS_SYNC]。 */
    const val SETTINGS_SYNC_PATTERN = "$SETTINGS_SYNC?$ARG_SYNC_FOCUS={$ARG_SYNC_FOCUS}"
    const val FOCUS_TODOS = "todos"
    const val FOCUS_CONTACTS = "contacts"
    const val FOCUS_CONTACT_DIAGNOSTICS = "contact_diagnostics"
    const val FOCUS_CONTACT_CONFLICTS = "contact_conflicts"
    fun settingsSync(focus: String? = null): String =
        if (focus == null) SETTINGS_SYNC else "$SETTINGS_SYNC?$ARG_SYNC_FOCUS=$focus"

    /** 合法的同步页定位目标；未知 focus 由页面忽略（契约 §6）。 */
    val SYNC_FOCUSES: Set<String> = setOf(FOCUS_TODOS, FOCUS_CONTACTS, FOCUS_CONTACT_DIAGNOSTICS, FOCUS_CONTACT_CONFLICTS)

    const val ARG_EVENT_ID = "eventId"
    const val ARG_DATE = "date"
    const val ARG_TIME = "time"

    const val ARG_CONFLICT = "conflict"

    /** 实例开始时刻（epoch 毫秒）：重复事件的具体某一次实例；缺省表示主事件/无重复。 */
    const val ARG_OCCURRENCE_START = "occurrenceStart"

    /** 原始系列身份：全天实例的民用日期（epochDay）：跳时日相邻日期毫秒相同，详情页靠它选中正确实例。 */
    const val ARG_ALL_DAY_DATE = "allDayDate"

    /** 最终显示起点（epoch 毫秒）/ 最终全天日期（epochDay）：改期例外可能离开原始系列起点。 */
    const val ARG_TARGET_START = "targetStart"
    const val ARG_TARGET_DATE = "targetDate"

    const val ARG_TOKEN = "token"
    const val ARG_RESOURCE_ID = "resourceId"
    private const val DETAIL_V1_PREFIX = "detail-v1/"
    const val DETAIL = "$DETAIL_V1_PREFIX{$ARG_TOKEN}"
    internal const val EXPIRED_DETAIL = "${DETAIL_V1_PREFIX}expired"
    internal fun isDetailRoute(route: String): Boolean =
        route == "detail-v1" || route.startsWith(DETAIL_V1_PREFIX) || route.startsWith("detail/")
    const val RESOURCE_RECOVERY = "event-recovery/{$ARG_RESOURCE_ID}"
    fun detail(id: OccurrenceId): String = DETAIL_V1_PREFIX + DefaultOccurrenceIdCodec.encode(id)
    fun recovery(rowId: String): String = "event-recovery/$rowId"

    /** 供历史导航栈与深链接读入。 */
    const val LEGACY_DETAIL = "detail/{$ARG_EVENT_ID}?$ARG_CONFLICT={$ARG_CONFLICT}&$ARG_OCCURRENCE_START={$ARG_OCCURRENCE_START}&$ARG_ALL_DAY_DATE={$ARG_ALL_DAY_DATE}&$ARG_TARGET_START={$ARG_TARGET_START}&$ARG_TARGET_DATE={$ARG_TARGET_DATE}"

    /**
     * 快捷创建：`quickCreate?date=2026-01-05&time=14:30&calendarId=...`。
     * [date] 缺省为今天；[time] 缺省表示「从 + 号进入」→ 取下一个半点；全天事件不传 time。
     */
    const val QUICK_CREATE = "quickCreate?date={$ARG_DATE}&time={$ARG_TIME}&calendarId={$ARG_CALENDAR_ID}"
    fun quickCreate(date: String? = null, time: String? = null, calendarId: String? = null): String =
        "quickCreate?date=${date.orEmpty()}&time=${time.orEmpty()}&calendarId=${calendarId.orEmpty()}"

    /** 完整编辑器：`editor/{eventId}`；eventId 为 `new` 表示新建（可带 date/time/calendarId 参数）。 */
    const val EDITOR = "editor/{$ARG_EVENT_ID}?date={$ARG_DATE}&time={$ARG_TIME}&calendarId={$ARG_CALENDAR_ID}"
    const val OCCURRENCE_EDITOR = "editor-v1/{$ARG_EVENT_ID}/{$ARG_TOKEN}"
    fun editor(eventId: String, occurrence: OccurrenceId): String =
        "editor-v1/$eventId/" + DefaultOccurrenceIdCodec.encode(occurrence)

    const val NEW_EVENT_ID = "new"
    fun editor(eventId: String, date: String? = null, time: String? = null, calendarId: String? = null): String =
        "editor/$eventId?date=${date.orEmpty()}&time=${time.orEmpty()}&calendarId=${calendarId.orEmpty()}"

}

/** 主界面顶层导航标签。 */
enum class SuiteTab(val route: String, val label: String) {
    CALENDAR(Routes.CALENDAR, "日历"),
    TODOS(Routes.TODOS, "待办"),
    CONTACTS(Routes.CONTACTS, "通讯录"),
}

/**
 * 套件导航显隐策略（纯函数，docs/REQUIREMENTS.md §9.2 & docs/DESIGN.md §13.8）：
 * - 日历：始终显示；
 * - 待办：仅当开启待办服务器同步时显示；
 * - 通讯录：仅当开启通讯录服务器同步且未开启系统通讯录接管时显示（系统优先，避免重复入口）。
 */
object SuiteNavigationPolicy {
    fun visibleTabs(settings: AppSettings): List<SuiteTab> = buildList {
        add(SuiteTab.CALENDAR)
        if (settings.todosServerSyncEnabled) add(SuiteTab.TODOS)
        if (settings.contactsServerSyncEnabled && !settings.effectiveContactsSystemSyncEnabled) add(SuiteTab.CONTACTS)
    }

    fun isTopLevelRoute(route: String?): Boolean =
        route == Routes.CALENDAR || route == Routes.TODOS || route == Routes.CONTACTS

    /** 仅在顶层标签页且可见标签超过 1 个时展示底栏，默认单标签用户零视觉负担。 */
    fun shouldShowBottomBar(currentRoute: String?, settings: AppSettings): Boolean =
        isTopLevelRoute(currentRoute) && visibleTabs(settings).size > 1

    /** 当前所在顶层标签因设置变化被隐藏时，返回应回退的路由（否则为 null）。 */
    fun fallbackRouteIfHidden(currentRoute: String?, settings: AppSettings): String? {
        if (!isTopLevelRoute(currentRoute)) return null
        return if (visibleTabs(settings).none { it.route == currentRoute }) Routes.CALENDAR else null
    }
}
