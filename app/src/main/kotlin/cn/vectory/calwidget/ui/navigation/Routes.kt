package cn.vectory.calwidget.ui.navigation

/**
 * Compose Navigation 路由表（单一事实源；页面参数一律走路径/查询参数，禁止把对象塞进 Bundle）。
 *
 * - 日历主界面：[CALENDAR]
 * - 设置：[SETTINGS] 及其子页
 * - 事件详情（查看模式）：[detail]；冲突消解：[conflict]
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

    /** 查看模式 / 冲突消解：`detail/{eventId}?conflict=true&occurrenceStart=1704153000000`。 */
    const val DETAIL = "detail/{$ARG_EVENT_ID}?$ARG_CONFLICT={$ARG_CONFLICT}&$ARG_OCCURRENCE_START={$ARG_OCCURRENCE_START}"
    fun detail(eventId: String, conflict: Boolean = false, occurrenceStart: Long? = null): String =
        "detail/$eventId?$ARG_CONFLICT=${if (conflict) "true" else ""}&$ARG_OCCURRENCE_START=${occurrenceStart?.toString().orEmpty()}"

    /**
     * 快捷创建：`quickCreate?date=2026-01-05&time=14:30&calendarId=...`。
     * [date] 缺省为今天；[time] 缺省表示「从 + 号进入」→ 取下一个半点；全天事件不传 time。
     */
    const val QUICK_CREATE = "quickCreate?date={$ARG_DATE}&time={$ARG_TIME}&calendarId={$ARG_CALENDAR_ID}"
    fun quickCreate(date: String? = null, time: String? = null, calendarId: String? = null): String =
        "quickCreate?date=${date.orEmpty()}&time=${time.orEmpty()}&calendarId=${calendarId.orEmpty()}"

    /** 完整编辑器：`editor/{eventId}`；eventId 为 `new` 表示新建（可带 date/time/calendarId 参数）。 */
    const val EDITOR = "editor/{$ARG_EVENT_ID}?date={$ARG_DATE}&time={$ARG_TIME}&calendarId={$ARG_CALENDAR_ID}"
    const val NEW_EVENT_ID = "new"
    fun editor(eventId: String, date: String? = null, time: String? = null, calendarId: String? = null): String =
        "editor/$eventId?date=${date.orEmpty()}&time=${time.orEmpty()}&calendarId=${calendarId.orEmpty()}"

}
