package cn.vectory.calwidget.core.model

import cn.vectory.calwidget.core.domain.AllDayDurationOption
import cn.vectory.calwidget.core.domain.QuickDurationOption

/** 主题跟随：系统 / 强制浅色 / 强制深色。 */
enum class ThemeMode(val storageKey: String) {
    SYSTEM("system"), LIGHT("light"), DARK("dark");

    companion object {
        fun fromStorageKey(key: String?): ThemeMode = entries.firstOrNull { it.storageKey == key } ?: SYSTEM
    }
}

/** 每周起始日。 */
enum class WeekStart(val storageKey: String) {
    MONDAY("monday"), SUNDAY("sunday");

    companion object {
        fun fromStorageKey(key: String?): WeekStart = entries.firstOrNull { it.storageKey == key } ?: MONDAY
    }
}

/** 新建待办的默认截止日期预设（REQUIREMENTS §9.4）：不预设 / 今天 / 明天。未知键回落 [NONE]。 */
enum class TodoDefaultDue(val storageKey: String) {
    NONE("none"), TODAY("today"), TOMORROW("tomorrow");
    companion object {
        fun fromStorageKey(key: String?): TodoDefaultDue = entries.firstOrNull { it.storageKey == key } ?: NONE
    }
}
/** 新建待办的默认提醒：不提醒 / 截止时提醒（全天任务为当天 09:00）。未知键回落 [NONE]。 */
enum class TodoDefaultReminder(val storageKey: String) {
    NONE("none"), AT_DUE("at_due");
    companion object {
        fun fromStorageKey(key: String?): TodoDefaultReminder = entries.firstOrNull { it.storageKey == key } ?: NONE
    }
}
/** 新建待办的默认优先级（映射到 VTODO PRIORITY：HIGH=1 / MEDIUM=5 / LOW=9，NONE=0）。未知键回落 [NONE]。 */
enum class TodoDefaultPriority(val storageKey: String) {
    NONE("none"), HIGH("high"), MEDIUM("medium"), LOW("low");
    companion object {
        fun fromStorageKey(key: String?): TodoDefaultPriority = entries.firstOrNull { it.storageKey == key } ?: NONE
    }
}
/** 待办排序：按截止日期 / 按优先级。未知键回落 [DUE]。 */
enum class TodoSortMode(val storageKey: String) {
    DUE("due"), PRIORITY("priority");
    companion object {
        fun fromStorageKey(key: String?): TodoSortMode = entries.firstOrNull { it.storageKey == key } ?: DUE
    }
}
/** 通讯录姓名显示顺序：按 FN / 姓在前 / 名在前。未知键回落 [FN]。 */
enum class ContactNameOrder(val storageKey: String) {
    FN("fn"), FAMILY_FIRST("family_first"), GIVEN_FIRST("given_first");
    companion object {
        fun fromStorageKey(key: String?): ContactNameOrder = entries.firstOrNull { it.storageKey == key } ?: FN
    }
}
/** 通讯录排序键：按显示名 / 按姓 / 按名。未知键回落 [DISPLAY]。 */
enum class ContactSort(val storageKey: String) {
    DISPLAY("display"), FAMILY("family"), GIVEN("given");
    companion object {
        fun fromStorageKey(key: String?): ContactSort = entries.firstOrNull { it.storageKey == key } ?: DISPLAY
    }
}
/**
 * 待决的「新建待办清单」意图（发出 MKCALENDAR 之前先原子登记，回读注册后比对并清空）。
 * 完整三元组 href / name / createdAtMs 是比对键；损坏的意图（href 缺失但 name / createdAtMs 残留）解码为 href 为空串的非空对象，
 * 与「无意图」（null）严格区分：损坏意图只提示核对，禁止联网或另建。
 * [accountGeneration] 记录登记意图时（锁内读到）的账户世代：恢复 / 重试时与当前账户世代不符即失效（`ListFailure.ACCOUNT`），
 * 避免 UI 确认后换号时把清单建到别的账户；0 表示未记录世代（旧版数据），同样按不符处理。
 */
data class PendingTodoListCreate(
    val href: String,
    val name: String,
    val createdAtMs: Long,
    val accountGeneration: Int = 0,
)
/**
 * 日历集合对待办的兼容状态（DESIGN §14.3）：
 * - [OFF]：不兼容，该集合不用于新建待办；
 * - [LEGACY]：历史数据（升级前已启用待办通道或已有待办的未核实 / 混合集合），只允许继续处理既有待办；
 * - [ON]：用户显式确认兼容，可新建待办。
 */
enum class TodoCompat { OFF, LEGACY, ON }

/**
 * 应用设置快照（默认值与 REQUIREMENTS §7 一致）。
 * - [timedReminderMinutes]：`null` = 不提醒；`0` = 准时；其余为提前分钟数（5/10/15/30/60）。
 * - [allDayReminder]：`null` = 不提醒；否则为 `AllDayAt(0, 09:00)`（当天 09:00）或 `AllDayAt(-1, 21:00)`（前一天 21:00）。
 * - [dynamicColor]：是否启用 Android 14+ 壁纸动态取色（Material You）；默认关闭，使用调优冷灰蓝品牌色板。
 * - [defaultTodoCalendarId]：新建待办的默认清单；`null` = 未显式指定，由 [TodoListPolicy] 自动选择并提示。
 * - [pendingTodoListCreate]：待决的新建清单意图，三键全缺才是无意图，损坏意图（href 为空串）只提示核对。
 * - [todoDefaultDue] / [todoDefaultReminder] / [todoDefaultPriority]：仅用于初始化新草稿的默认值，现有编辑保留原值。
 */
data class AppSettings(
    val defaultCalendarId: String? = null,
    val defaultDuration: QuickDurationOption = QuickDurationOption.HOUR_1,
    val defaultAllDayDuration: AllDayDurationOption = AllDayDurationOption.DAY_1,
    val timedReminderMinutes: Int? = 15,
    val allDayReminder: ReminderSpec? = null,
    val showLunar: Boolean = true,
    val weekStart: WeekStart = WeekStart.MONDAY,
    val themeMode: ThemeMode = ThemeMode.SYSTEM,
    val dynamicColor: Boolean = false,
    val calendarServerSyncEnabled: Boolean = true,
    val contactsServerSyncEnabled: Boolean = false,
    val contactsSystemSyncEnabled: Boolean = false,
    val todosServerSyncEnabled: Boolean = false,
    val defaultTodoCalendarId: String? = null,
    val todoCompletedExpanded: Boolean = false,
    val pendingTodoListCreate: PendingTodoListCreate? = null,
    val todoDefaultDue: TodoDefaultDue = TodoDefaultDue.NONE,
    val todoDefaultReminder: TodoDefaultReminder = TodoDefaultReminder.NONE,
    val todoDefaultPriority: TodoDefaultPriority = TodoDefaultPriority.NONE,
    val todoSort: TodoSortMode = TodoSortMode.DUE,
    val contactNameOrder: ContactNameOrder = ContactNameOrder.FN,
    val contactSort: ContactSort = ContactSort.DISPLAY,
) {
    /** 通讯录写入系统通讯录的前提是先与服务器同步：服务器同步关闭时系统同步开关不得单独生效。 */
    val effectiveContactsSystemSyncEnabled: Boolean get() = contactsServerSyncEnabled && contactsSystemSyncEnabled

    /**
     * 相对 [previous] 是否有任一「本应用 ↔ 服务器」类别从关闭变为开启。
     * 新开启的类别此前既不推送也不拉取，调用方应立即发起一次同步，而不是等下一次触发。
     */
    fun newlyEnabledServerCategory(previous: AppSettings): Boolean =
        (!previous.calendarServerSyncEnabled && calendarServerSyncEnabled) ||
            (!previous.todosServerSyncEnabled && todosServerSyncEnabled) ||
            (!previous.contactsServerSyncEnabled && contactsServerSyncEnabled)

    /**
     * 相对 [previous] 通讯录是否「新激活」：服务器同步或系统接管任一从关闭变为开启（接管生效 = 两者同时开启）。
     * 接管生效后通讯录由系统 SyncAdapter 独占同步，主引擎的同步请求会裁掉通讯录类别，
     * 调用方须在此时单独加急请求一次系统 SyncAdapter，而不是等手动 / 周期同步。
     */
    fun newlyActivatedContacts(previous: AppSettings): Boolean =
        (!previous.contactsServerSyncEnabled && contactsServerSyncEnabled) ||
            (!previous.effectiveContactsSystemSyncEnabled && effectiveContactsSystemSyncEnabled)

    companion object {
        val DEFAULT = AppSettings()
    }
}
