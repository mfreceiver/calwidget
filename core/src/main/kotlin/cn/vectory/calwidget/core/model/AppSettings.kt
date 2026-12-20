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

/**
 * 应用设置快照（默认值与 REQUIREMENTS §7 一致）。
 * - [timedReminderMinutes]：`null` = 不提醒；`0` = 准时；其余为提前分钟数（5/10/15/30/60）。
 * - [allDayReminder]：`null` = 不提醒；否则为 `AllDayAt(0, 09:00)`（当天 09:00）或 `AllDayAt(-1, 21:00)`（前一天 21:00）。
 * - [dynamicColor]：是否启用 Android 14+ 壁纸动态取色（Material You）；默认关闭，使用调优冷灰蓝品牌色板。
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
