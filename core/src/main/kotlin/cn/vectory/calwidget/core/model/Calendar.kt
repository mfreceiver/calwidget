package cn.vectory.calwidget.core.model

/**
 * 集合行自动分类决策：只包含会被自动改写的四个字段（声明、两个通道开关、待办兼容位）。
 * 由同步发现（DefaultSyncEngine.upsertDiscoveredCalendar）、类别开关钩子
 * （CalendarRepository.applyDeclaredChannelDefaultsToUnclassified）与导入（app 侧 CalendarImport）共同经
 * [Calendar] 的 companion 决策函数计算，避免「新发现」与「既有行」两套公式分叉（docs/DESIGN.md §14.3「组件证据映射」）。
 */
data class ChannelDecision(
    val declaredComponents: Calendar.DeclaredComponents,
    val eventsEnabled: Boolean,
    val todosEnabled: Boolean,
    val todoCompat: TodoCompat,
)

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
    val todoCompat: TodoCompat = TodoCompat.OFF,
    val remoteMissing: Boolean = false,
) {
    /**
     * 远端日历集合通过 `supported-calendar-component-set`（RFC 4791 §5.2.3）声明的组件类型（DESIGN §14.3 证据表）：
     * - [VEVENT] / [VTODO_ONLY] / [BOTH]：服务器明确声明为仅日程 / 仅待办 / 混合；
     * - [VTODO_MIXED]：服务器声明混合，但其他证据（如成员类型不明）不足以完全核实；
     * - [ABSENT]：属性缺失，RFC 4791 规定视为支持全部组件；
     * - [OTHER]：声明中不含 VEVENT / VTODO（如仅 VJOURNAL），不支持待办也不是纯日程；
     * - [VTODO] / [UNKNOWN]：旧版仅识别出 VTODO / 未核实的声明（权限错误、空或损坏），没有显式声明就不能默认按 VEVENT 处理。
     */
    enum class DeclaredComponents(val storageKey: String) {
        UNKNOWN("UNKNOWN"), VEVENT("VEVENT"), VTODO("VTODO"), BOTH("VEVENT,VTODO"),
        VTODO_ONLY("VTODO_ONLY"), VTODO_MIXED("VTODO_MIXED"), ABSENT("ABSENT"), OTHER("OTHER");

        companion object {
            fun fromStorageKey(key: String?): DeclaredComponents =
                entries.firstOrNull { it.storageKey == key } ?: UNKNOWN
        }
    }
    /** 只读：本地标记只读，或远端不支持写。 */
    val isReadonly: Boolean get() = isLocalReadonly || remoteReadonly

    /** 可编辑：可见且非只读（快捷创建/完整编辑的候选日历判定）。 */
    val isEditable: Boolean get() = isVisible && !isReadonly

    fun canWriteTodo(newTask: Boolean): Boolean =
        isVisible && !isReadonly && !remoteMissing && todosEnabled && TodoListPolicy.allowsUse(this, newTask)

    /** 事件可编辑：可编辑且事件同步已开启。 */
    val isEventEditable: Boolean get() = isEditable && eventsEnabled

    /** 待办可编辑：可编辑且待办同步已开启（默认关闭，所以默认不可写待办）。 */
    val isTodoEditable: Boolean get() = isEditable && todosEnabled

    val effectiveColor: String get() = CalendarColor.effectiveHex(localColor, remoteColor)

    companion object {
        const val DEFAULT_COLOR = CalendarColor.DEFAULT_HEX

        /**
         * 新发现集合按服务器宣告能力推导的默认启用通道（docs/REQUIREMENTS.md §9.4.1「区分服务器宣告能力与应用启用用途」）：
         * 日程通道仅在明确声明 VEVENT、混合或声明缺失（RFC 4791 §5.2.3：缺失视为支持全部组件）时默认开启；
         * 待办通道仅在明确声明仅 VTODO 的独立集合时默认开启（[defaultTodosEnabled]）。
         * 旧的未核实 / 混合行保留既有通道（升级前已启用或已有数据的由存储迁移回填 LEGACY 兼容状态），不在此处推断。
         * 调用方（同步发现 / 类别开关钩子）会再按当前全局启用的同步类别过滤：类别关闭时对应通道不默认开启。
         * 这只是初始值，用户随时可在「日历管理」里重新分类（`CalendarRepository.updateChannelFlags`）。
         */
        fun defaultEventsEnabled(declaredComponents: DeclaredComponents): Boolean = when (declaredComponents) {
            DeclaredComponents.VEVENT, DeclaredComponents.BOTH, DeclaredComponents.ABSENT -> true
            DeclaredComponents.UNKNOWN, DeclaredComponents.VTODO, DeclaredComponents.VTODO_ONLY,
            DeclaredComponents.VTODO_MIXED, DeclaredComponents.OTHER -> false
        }

        /** 待办通道只对明确声明仅 VTODO 的独立集合默认开启；混合 / 未核实集合须由用户显式确认兼容（`todoCompat = ON`）。 */
        fun defaultTodosEnabled(declaredComponents: DeclaredComponents): Boolean =
            declaredComponents == DeclaredComponents.VTODO_ONLY

        /**
         * 新建待办的默认清单选取顺序：优先独立 VTODO 集合（docs/REQUIREMENTS.md §9.1「优先独立集合，兼容混合集合」），
         * 混合集合与未声明集合排后；组内保持原有排序（`sortOrder`）。稳定排序，不改变输入列表。
         */
        fun preferIndependentTodoLists(calendars: List<Calendar>): List<Calendar> =
            calendars.sortedBy { if (it.declaredComponents == DeclaredComponents.VTODO) 0 else 1 }

        // ------------------------------------------------------------------
        // 集合通道的共享纯决策（docs/DESIGN.md §14.3；1.1.0 第二轮统一规则）。放在模型层是为了让存储层
        // （既有行合并、类别开关钩子）与同步 / 导入共用同一公式，且不增加存储层对模型层的新引用。
        //
        // - **新行**（[channelsForNewRow]）严格按宣告矩阵 × 全局类别开关：VEVENT / BOTH / ABSENT 开日程，VTODO_ONLY 开待办，
        //   其余（UNKNOWN / 旧 VTODO / VTODO_MIXED / OTHER）两者都关。
        // - **既有行再次观察到声明**（[mergeDeclared]，对任何 `channel_revision` 都适用）：UNKNOWN 是失败证据，不覆盖此前声明；
        //   兼容位只增不减——旧 VTODO 行被复核为混合（BOTH / VTODO_MIXED）且原已启用待办时转入 LEGACY，LEGACY / ON 一律保留
        //   （全局暂停、单类别请求、复核为 ONLY 都不清除授权）。
        // - **既有未分类行**（`channel_revision == 0`，[channelsForUnclassified]）的通道只按「明确声明」修正：可靠声明不含
        //   VEVENT / VTODO 才关闭对应通道；否则保留历史值，仅在类别开启且宣告矩阵允许时补开。默认公式收紧（UNKNOWN 不再
        //   默认开日程）不得清零旧未核实行已有的日程通道。
        // - **类别开关变化**（[channelsForCategoryToggle]）：暂停只关闭「恢复时公式能重开」的通道，历史选择（UNKNOWN / 旧 VTODO 行
        //   的日程、兼容授权）在暂停期间原样保留，全局关闭再开启不会丢失。
        // - `channel_revision > 0` 的显式分类：通道开关一律不动，只有 [mergeDeclared] 的声明与兼容位合并适用。
        // ------------------------------------------------------------------

        /** 行映射：按存储名解析待办兼容位（`todo_compat` 列），未知或缺失一律回落 [TodoCompat.OFF]。 */
        fun todoCompatOf(stored: String?): TodoCompat = TodoCompat.entries.firstOrNull { it.name == stored } ?: TodoCompat.OFF

        /** 可靠声明明确不含 VEVENT（允许据此关闭日程通道）；UNKNOWN（未核实）与 ABSENT（协议允许全部）不在此列。 */
        fun reliablyExcludesEvents(declared: DeclaredComponents): Boolean =
            declared == DeclaredComponents.VTODO_ONLY ||
                declared == DeclaredComponents.VTODO_MIXED ||
                declared == DeclaredComponents.OTHER

        /** 可靠声明明确不含 VTODO（允许据此关闭待办通道）。 */
        fun reliablyExcludesTodos(declared: DeclaredComponents): Boolean =
            declared == DeclaredComponents.VEVENT || declared == DeclaredComponents.OTHER

        /** 新发现集合行：宣告矩阵 × 全局类别开关，兼容位 OFF。 */
        fun channelsForNewRow(
            declared: DeclaredComponents,
            eventsCategoryEnabled: Boolean,
            todosCategoryEnabled: Boolean,
        ): ChannelDecision = ChannelDecision(
            declaredComponents = declared,
            eventsEnabled = eventsCategoryEnabled && defaultEventsEnabled(declared),
            todosEnabled = todosCategoryEnabled && defaultTodosEnabled(declared),
            todoCompat = TodoCompat.OFF,
        )

        /**
         * 既有行再次观察到 [observed]：合并声明与兼容位，通道开关原样带回（由调用方按 revision 决定是否再用
         * [channelsForUnclassified] 重算）。
         */
        fun mergeDeclared(existing: Calendar, observed: DeclaredComponents): ChannelDecision {
            val declared = if (observed == DeclaredComponents.UNKNOWN) existing.declaredComponents else observed
            val compat = when {
                existing.todoCompat != TodoCompat.OFF -> existing.todoCompat
                existing.declaredComponents == DeclaredComponents.VTODO &&
                    (declared == DeclaredComponents.BOTH || declared == DeclaredComponents.VTODO_MIXED) &&
                    existing.todosEnabled -> TodoCompat.LEGACY
                else -> TodoCompat.OFF
            }
            return ChannelDecision(declared, existing.eventsEnabled, existing.todosEnabled, compat)
        }

        /**
         * 既有未分类行（`channel_revision == 0`）在再次发现时的通道决策。
         *
         * - 可靠声明不含 VEVENT → 关日程（如旧未核实行被复核为 VTODO_ONLY，允许修正为仅待办）；
         * - 否则日程 = 既有值 ∪（类别开启 ∧ 矩阵允许）：UNKNOWN / ABSENT / 旧 VTODO 不会关闭已开启的日程；
         * - 兼容 LEGACY / ON 的行不因新声明关闭待办通道，待办通道随类别开关（暂停可关、恢复必开）；
         * - 可靠声明不含 VTODO → 关待办；否则待办 = 既有值 ∪（类别开启 ∧ 矩阵允许，仅 VTODO_ONLY）。
         */
        fun channelsForUnclassified(
            existing: Calendar,
            declared: DeclaredComponents,
            eventsCategoryEnabled: Boolean,
            todosCategoryEnabled: Boolean,
        ): ChannelDecision {
            val compatAuthorized = existing.todoCompat != TodoCompat.OFF
            val events = when {
                reliablyExcludesEvents(declared) -> false
                else -> existing.eventsEnabled || (eventsCategoryEnabled && defaultEventsEnabled(declared))
            }
            val todos = when {
                // 兼容授权记忆保存在 todo_compat 列（不被本轮观察改写）：待办通道随类别开关，恢复时必开
                compatAuthorized -> todosCategoryEnabled
                reliablyExcludesTodos(declared) -> false
                else -> existing.todosEnabled || (todosCategoryEnabled && defaultTodosEnabled(declared))
            }
            return ChannelDecision(declared, events, todos, existing.todoCompat)
        }

        /**
         * 「日历 ↔ 服务器」「任务 ↔ 服务器」类别开关变化时，对未分类行（`channel_revision == 0`）按既有声明重算通道。
         * 没有新的服务器观察，声明与兼容位不变。
         *
         * - 类别开启：补开矩阵允许的通道（兼容 LEGACY / ON 的行补开待办）；
         * - 类别暂停：只关闭恢复时公式能重开的通道，避免「通道开、类别关」让同步引擎扣住共享游标；
         *   UNKNOWN / 旧 VTODO 行的日程等历史选择在暂停期间保持原值，恢复后仍是原值。
         */
        fun channelsForCategoryToggle(
            existing: Calendar,
            eventsCategoryEnabled: Boolean,
            todosCategoryEnabled: Boolean,
        ): ChannelDecision {
            val declared = existing.declaredComponents
            val compatAuthorized = existing.todoCompat != TodoCompat.OFF
            val events = when {
                reliablyExcludesEvents(declared) -> false
                eventsCategoryEnabled -> existing.eventsEnabled || defaultEventsEnabled(declared)
                defaultEventsEnabled(declared) -> false
                else -> existing.eventsEnabled
            }
            val todos = when {
                // 兼容授权记忆保存在 todo_compat 列：暂停可关（避免扣住共享游标），恢复时必开，授权本身不受影响
                compatAuthorized -> todosCategoryEnabled
                reliablyExcludesTodos(declared) -> false
                todosCategoryEnabled -> existing.todosEnabled || defaultTodosEnabled(declared)
                defaultTodosEnabled(declared) -> false
                else -> existing.todosEnabled
            }
            return ChannelDecision(declared, events, todos, existing.todoCompat)
        }
    }
}
