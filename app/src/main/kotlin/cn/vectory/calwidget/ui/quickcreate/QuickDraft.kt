package cn.vectory.calwidget.ui.quickcreate

import cn.vectory.calwidget.core.ical.VTodoReminder
import cn.vectory.calwidget.core.model.AppSettings
import cn.vectory.calwidget.core.model.Calendar
import cn.vectory.calwidget.core.model.TodoDefaultReminder
import cn.vectory.calwidget.core.model.TodoDraftDue
import cn.vectory.calwidget.data.settings.newTodoDefaults
import cn.vectory.calwidget.data.settings.newTodoReminders
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.Collections

/** 快捷创建浮窗模式。 */
internal enum class QuickCreateMode(val wireValue: String) {
    EVENT("event"),
    TODO("todo"),
    ;

    companion object {
        fun fromExtra(raw: String?): QuickCreateMode = when (raw?.trim()?.lowercase()) {
            "todo" -> TODO
            else -> EVENT
        }
    }
}

/** 待办快捷创建截止预设。 */
internal enum class TodoDuePreset(val label: String) {
    NONE("无日期"),
    TODAY("今天"),
    TOMORROW("明天"),
    CUSTOM("选日期"),
}

/** 待办快捷创建优先级预设（RFC 5545 映射）。 */
internal enum class TodoQuickPriority(val label: String, val rfcValue: Int) {
    NONE("无", 0),
    HIGH("高", 1),
    MEDIUM("中", 5),
    LOW("低", 9),
}

/** 待办模式独立草稿。 */
internal data class TodoQuickDraft(
    val description: String = "",
    val duePreset: TodoDuePreset = TodoDuePreset.NONE,
    val customDate: LocalDate? = null,
    val priority: TodoQuickPriority = TodoQuickPriority.NONE,
    val calendarId: String? = null,
    val initialized: Boolean = false,
    val anchorDate: LocalDate? = null,
    val reminderPreset: TodoDefaultReminder = TodoDefaultReminder.NONE,
    val reminderCancelled: Boolean = false,
    val accountGeneration: Int? = null,
    val fallbackConsumed: Boolean = false,
) {
    /**
     * 解析有效截止日期：TODAY/TOMORROW 相对锚定日解析（跨日不漂移），CUSTOM 用选定日期；
     * 旧草稿缺锚时仅以 `today` 补一次锚（调用方应写回 [anchorDate]）。
     */
    fun resolveDueDate(today: LocalDate): LocalDate? = when (duePreset) {
        TodoDuePreset.NONE -> null
        TodoDuePreset.TODAY -> anchorDate ?: today
        TodoDuePreset.TOMORROW -> (anchorDate ?: today).plusDays(1)
        TodoDuePreset.CUSTOM -> customDate ?: today
    }

    /** 有效提醒：使用 §3.2 派生；无截止日期一律为空，取消后不再复活。 */
    fun reminders(): List<VTodoReminder> {
        val dueDate = when (duePreset) {
            TodoDuePreset.NONE -> null
            TodoDuePreset.TODAY -> anchorDate
            TodoDuePreset.TOMORROW -> anchorDate?.plusDays(1)
            TodoDuePreset.CUSTOM -> customDate
        }
        val due = dueDate?.let { TodoDraftDue(it, null) }
        return newTodoReminders(
            due = due,
            preset = reminderPreset,
            overridden = reminderCancelled,
            minutesBeforeDue = null,
        )
    }
}

/** 重新点选截止预设：相对选项才更新锚定日；CUSTOM 保留显式日期。 */
internal fun TodoQuickDraft.selectDue(
    preset: TodoDuePreset,
    date: LocalDate?,
    today: LocalDate,
): TodoQuickDraft = when (preset) {
    TodoDuePreset.NONE -> copy(duePreset = TodoDuePreset.NONE, customDate = null)
    TodoDuePreset.TODAY -> copy(duePreset = TodoDuePreset.TODAY, anchorDate = today, customDate = null)
    TodoDuePreset.TOMORROW -> copy(duePreset = TodoDuePreset.TOMORROW, anchorDate = today, customDate = null)
    TodoDuePreset.CUSTOM -> copy(
        duePreset = TodoDuePreset.CUSTOM,
        customDate = date ?: customDate,
        anchorDate = anchorDate ?: today,
    )
}

/**
 * 首次待办快捷草稿初始化（两个入口统一走 §3.2）：固定一次 `now`，全天；
 * 已初始化后再次调用原样返回，不重复预填。无候选/无账户也记 `initialized`。
 */
internal fun initializeTodoQuickDraft(
    draft: TodoQuickDraft,
    settings: AppSettings,
    accountId: String,
    accountGeneration: Int,
    rows: List<Calendar>,
    now: ZonedDateTime,
): TodoQuickDraft {
    if (draft.initialized) return draft
    val defaults = newTodoDefaults(settings, accountId, rows, now, allDay = true)
    val today = now.toLocalDate()
    val due = defaults.due
    val duePreset = when {
        due == null -> TodoDuePreset.NONE
        due.date == today -> TodoDuePreset.TODAY
        due.date == today.plusDays(1) -> TodoDuePreset.TOMORROW
        else -> TodoDuePreset.CUSTOM
    }
    val priority = when (defaults.priority) {
        in 1..4 -> TodoQuickPriority.HIGH
        5 -> TodoQuickPriority.MEDIUM
        in 6..9 -> TodoQuickPriority.LOW
        else -> TodoQuickPriority.NONE
    }
    return draft.copy(
        duePreset = duePreset,
        customDate = due?.date?.takeIf { duePreset == TodoDuePreset.CUSTOM },
        priority = priority,
        calendarId = defaults.calendarId,
        initialized = true,
        anchorDate = today,
        reminderPreset = settings.todoDefaultReminder,
        reminderCancelled = false,
        accountGeneration = accountGeneration,
    )
}

/** 快捷创建待办浮窗 UI 状态（草稿 + 可写清单加载状态与一次性错误/回退提示）。 */
internal data class TodoQuickUiState(
    val draft: SwitchableQuickCreateDraft,
    val lists: List<Calendar> = emptyList(),
    val loaded: Boolean = false,
    val saving: Boolean = false,
    val error: String? = null,
    val fallbackMessage: String? = null,
)

/**
 * 融合挂件 `SWITCHABLE` 快捷创建双草稿状态：
 * 切换「日程 / 待办」时共享已输入标题，同时严格隔离两种模式的草稿与默认集合。
 */
internal data class SwitchableQuickCreateDraft(
    val activeMode: QuickCreateMode = QuickCreateMode.EVENT,
    val isSwitchable: Boolean = false,
    val sharedTitle: String = "",
    val eventCalendarId: String? = null,
    val todoDraft: TodoQuickDraft = TodoQuickDraft(),
) {
    fun updateTitle(title: String): SwitchableQuickCreateDraft =
        copy(sharedTitle = title)

    fun switchTo(mode: QuickCreateMode, currentModeTitle: String = sharedTitle): SwitchableQuickCreateDraft =
        copy(
            activeMode = mode,
            sharedTitle = currentModeTitle,
        )

    fun updateEventCalendar(calendarId: String?): SwitchableQuickCreateDraft =
        copy(eventCalendarId = calendarId)

    fun updateTodoDraft(transform: (TodoQuickDraft) -> TodoQuickDraft): SwitchableQuickCreateDraft =
        copy(todoDraft = transform(todoDraft))

    fun snapshotForPersistence(): Map<String, String> = Collections.unmodifiableMap(
        linkedMapOf<String, String>(
            "activeMode" to activeMode.wireValue,
            "isSwitchable" to isSwitchable.toString(),
            "sharedTitle" to sharedTitle,
            "eventCalendarId" to eventCalendarId.orEmpty(),
            "todoDescription" to todoDraft.description,
            "todoDuePreset" to todoDraft.duePreset.name,
            "todoCustomDate" to todoDraft.customDate?.toString().orEmpty(),
            "todoPriority" to todoDraft.priority.name,
            "todoCalendarId" to todoDraft.calendarId.orEmpty(),
            "todoInitialized" to todoDraft.initialized.toString(),
            "todoAnchorDate" to todoDraft.anchorDate?.toString().orEmpty(),
            "todoReminderPreset" to todoDraft.reminderPreset.storageKey,
            "todoReminderCancelled" to todoDraft.reminderCancelled.toString(),
            "todoAccountGeneration" to todoDraft.accountGeneration?.toString().orEmpty(),
            "todoFallbackConsumed" to todoDraft.fallbackConsumed.toString(),
        ),
    )

    companion object {
        fun fromPersistence(map: Map<String, String>): SwitchableQuickCreateDraft {
            val activeMode = QuickCreateMode.fromExtra(map["activeMode"])
            val duePreset = TodoDuePreset.entries.firstOrNull { it.name == map["todoDuePreset"] } ?: TodoDuePreset.NONE
            val customDate = map["todoCustomDate"]?.takeIf { it.isNotBlank() }?.let { raw ->
                try {
                    LocalDate.parse(raw)
                } catch (_: java.time.format.DateTimeParseException) {
                    null
                }
            }
            val priority = TodoQuickPriority.entries.firstOrNull { it.name == map["todoPriority"] } ?: TodoQuickPriority.NONE
            val calendarId = map["todoCalendarId"]?.takeIf { it.isNotBlank() }
            val archivedTodoInput = duePreset != TodoDuePreset.NONE || customDate != null ||
                priority != TodoQuickPriority.NONE || calendarId != null || activeMode == QuickCreateMode.TODO
            val initialized = if (map.containsKey("todoInitialized")) {
                map["todoInitialized"]?.toBooleanStrictOrNull() ?: false
            } else {
                // 旧 Bundle：已有待办输入或处于 TODO 模式时视为已初始化，避免重新套用新建默认值；空日程旧快照允许首次初始化
                archivedTodoInput
            }
            val anchorDate = map["todoAnchorDate"]?.takeIf { it.isNotBlank() }?.let { raw ->
                try {
                    LocalDate.parse(raw)
                } catch (_: java.time.format.DateTimeParseException) {
                    null
                }
            }
            val reminderPreset = if (map.containsKey("todoReminderPreset")) {
                TodoDefaultReminder.fromStorageKey(map["todoReminderPreset"])
            } else {
                TodoDefaultReminder.NONE
            }
            val accountGeneration = map["todoAccountGeneration"]?.takeIf { it.isNotBlank() }?.toIntOrNull()
            return SwitchableQuickCreateDraft(
                activeMode = activeMode,
                isSwitchable = map["isSwitchable"]?.toBooleanStrictOrNull() ?: false,
                sharedTitle = map["sharedTitle"].orEmpty(),
                eventCalendarId = map["eventCalendarId"]?.takeIf { it.isNotBlank() },
                todoDraft = TodoQuickDraft(
                    description = map["todoDescription"].orEmpty(),
                    duePreset = duePreset,
                    customDate = customDate,
                    priority = priority,
                    calendarId = calendarId,
                    initialized = initialized,
                    anchorDate = anchorDate,
                    reminderPreset = reminderPreset,
                    reminderCancelled = map["todoReminderCancelled"]?.toBooleanStrictOrNull() ?: false,
                    accountGeneration = accountGeneration,
                    fallbackConsumed = map["todoFallbackConsumed"]?.toBooleanStrictOrNull() ?: false,
                ),
            )
        }
    }
}
