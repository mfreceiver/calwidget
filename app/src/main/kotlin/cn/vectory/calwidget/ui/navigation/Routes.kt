package cn.vectory.calwidget.ui.navigation

import cn.vectory.calwidget.core.series.OccurrenceId
import cn.vectory.calwidget.core.series.DefaultOccurrenceIdCodec

/**
 * Compose Navigation 路由表。路径和查询携带页面参数，编辑器草稿保存在目标导航项的状态中。
 *
 * - 日历主界面：[CALENDAR]
 * - 设置：[SETTINGS] 及其子页
 * - 事件详情（查看模式）：[detail]；冲突消解：[recovery]
 * - 快捷创建：[quickCreate]；完整编辑器：[editor]
 */
object Routes {
    const val CALENDAR = "calendar"

    const val SETTINGS = "settings"
    const val SETTINGS_ACCOUNT = "settings/account"
    const val SETTINGS_CALENDARS = "settings/calendars"
    const val SETTINGS_DEFAULTS = "settings/defaults"
    const val SETTINGS_VIEW = "settings/view"
    const val SETTINGS_SYNC = "settings/sync"

    const val ARG_EVENT_ID = "eventId"
    const val ARG_DATE = "date"
    const val ARG_TIME = "time"
    const val ARG_CALENDAR_ID = "calendarId"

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
