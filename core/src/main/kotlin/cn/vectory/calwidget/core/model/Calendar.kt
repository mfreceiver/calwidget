package cn.vectory.calwidget.core.model

/**
 * 日历集合（远端 CalDAV collection 的本地镜像 + 本地覆盖项）。
 * 颜色字符串统一为 `#AARRGGBB` 或 `#RRGGBB`；[effectiveColor] 依次取有效的本地覆盖、远端色、默认色。
 * [eventsEnabled] / [todosEnabled] 是用户对某一组件类型的本地同步开关；[eventsInitialized] / [todosInitialized]
 * 记录该类型是否已完成过一次初始同步。
 */
data class Calendar(
    val id: String,
    val accountId: String,
    val remoteUrl: String,
    val displayName: String,
    val remoteColor: String?,
    val localColor: String?,
    val isVisible: Boolean,
    val isLocalReadonly: Boolean,
    val remoteReadonly: Boolean,
    val supportsSyncToken: Boolean,
    val ctag: String?,
    val syncToken: String?,
    val sortOrder: Int,
    val updatedAtMs: Long,
    val declaredComponents: DeclaredComponents = DeclaredComponents.UNKNOWN,
    val eventsEnabled: Boolean = true,
    val todosEnabled: Boolean = false,
    val eventsInitialized: Boolean = false,
    val todosInitialized: Boolean = false,
    val channelRevision: Long = 0L,
) {
    /**
     * 远端日历集合通过 `supported-calendar-component-set`（RFC 4791 §5.2.3）声明的组件类型。
     * [UNKNOWN] 表示服务器未返回该属性、或声明中不含 `VEVENT` / `VTODO`：没有显式声明就不能默认按 VEVENT 处理。
     */
    enum class DeclaredComponents(val storageKey: String) {
        UNKNOWN("UNKNOWN"),
        VEVENT("VEVENT"),
        VTODO("VTODO"),
        BOTH("VEVENT,VTODO");

        companion object {
            fun fromStorageKey(key: String?): DeclaredComponents =
                entries.firstOrNull { it.storageKey == key } ?: UNKNOWN
        }
    }
    /** 只读：本地标记只读，或远端不支持写。 */
    val isReadonly: Boolean get() = isLocalReadonly || remoteReadonly

    /** 可编辑：可见且非只读（快捷创建/完整编辑的候选日历判定）。 */
    val isEditable: Boolean get() = isVisible && !isReadonly

    /** 事件可编辑：可编辑且事件同步已开启。 */
    val isEventEditable: Boolean get() = isEditable && eventsEnabled

    /** 待办可编辑：可编辑且待办同步已开启（默认关闭，所以默认不可写待办）。 */
    val isTodoEditable: Boolean get() = isEditable && todosEnabled

    val effectiveColor: String get() = CalendarColor.effectiveHex(localColor, remoteColor)

    companion object {
        const val DEFAULT_COLOR = CalendarColor.DEFAULT_HEX

        /**
         * 新发现集合按服务器宣告能力推导的默认启用通道（docs/REQUIREMENTS.md §9.4.1「区分服务器宣告能力与应用启用用途」）：
         * 只宣告 VTODO 的独立待办集合默认只启用待办通道，只宣告 VEVENT 的集合只启用日程通道；
         * 混合集合与未声明集合（RFC 4791 §5.2.3：缺失视为支持全部组件）两者都启用。
         * 调用方（同步发现 / 类别开关钩子）会再按当前全局启用的同步类别过滤：类别关闭时对应通道不默认开启。
         * 这只是初始值，用户随时可在「日历管理」里重新分类（`CalendarRepository.updateChannelFlags`）。
         */
        fun defaultEventsEnabled(declaredComponents: DeclaredComponents): Boolean = declaredComponents != DeclaredComponents.VTODO

        fun defaultTodosEnabled(declaredComponents: DeclaredComponents): Boolean = declaredComponents != DeclaredComponents.VEVENT

        /**
         * 新建待办的默认清单选取顺序：优先独立 VTODO 集合（docs/REQUIREMENTS.md §9.1「优先独立集合，兼容混合集合」），
         * 混合集合与未声明集合排后；组内保持原有排序（`sortOrder`）。稳定排序，不改变输入列表。
         */
        fun preferIndependentTodoLists(calendars: List<Calendar>): List<Calendar> =
            calendars.sortedBy { if (it.declaredComponents == DeclaredComponents.VTODO) 0 else 1 }
    }
}
