package cn.vectory.calwidget.widget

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

/**
 * 通用稳定行 ID 分配器（FNV-1a 64-bit + 线性探测去碰撞）。
 * 在同一 `RemoteViewsFactory` 生命周期内保留已分配的 ID，避免刷新/滚动时行闪烁或串位。
 * 调用方传入带命名空间前缀的键（如 `ev:` / `td:` / `hdr:`）以隔离不同实体类型。
 */
internal class StableRowIds(private val hash: (String) -> Long = ::fnv1a64) {
    private val ids = HashMap<String, Long>()
    private val keysById = HashMap<Long, String>()

    fun ensure(keys: Collection<String>) {
        for (key in keys) {
            if (key !in ids) {
                ids[key] = allocate(key)
            }
        }
    }

    fun idFor(key: String): Long = ids.getOrPut(key) { allocate(key) }

    fun clear() {
        ids.clear()
        keysById.clear()
    }

    private fun allocate(key: String): Long {
        var id = hash(key) and Long.MAX_VALUE
        while (id in keysById) {
            id = (id + 1L) and Long.MAX_VALUE
        }
        keysById[id] = key
        return id
    }
}

internal fun fnv1a64(token: String): Long {
    var hash = -3750763034362895579L
    for (byte in token.toByteArray(Charsets.UTF_8)) {
        hash = (hash xor (byte.toLong() and 0xFF)) * 1099511628211L
    }
    return hash
}

/**
 * 为 `(widgetId, mode)` 生成确定性且相互隔离的 `PendingIntent` requestCode，
 * 杜绝多个挂件实例或不同入口共用固定 `REQ_ADD` + `FLAG_UPDATE_CURRENT` 导致模式串用。
 */
internal fun widgetAddRequestCode(widgetId: Int, mode: String): Int {
    val raw = fnv1a64("widget-add|$widgetId|$mode")
    val folded = (raw xor (raw ushr 32)).toInt() and Int.MAX_VALUE
    return if (folded == 0) 1 else folded
}

/** 对应 `(widgetId, mode)` 的唯一 Intent data URI 字符串。 */
internal fun widgetAddDataString(widgetId: Int, mode: String): String =
    "calwidget://widget-add/$widgetId/$mode"

/** 为 `(widgetId, channel)` 生成独立的 `PendingIntent` requestCode（表头、空态、列表模板等）。 */
internal fun widgetChannelRequestCode(widgetId: Int, channel: String): Int {
    val raw = fnv1a64("widget-channel|$widgetId|$channel")
    val folded = (raw xor (raw ushr 32)).toInt() and Int.MAX_VALUE
    return if (folded == 0) 1 else folded
}

/**
 * 从完整未截断可见数据集中计算下一次挂件本地重绘时刻：
 * `min(下一条可见定时日程结束时刻, 下一条可见未完成待办跨入逾期时刻, 次日本地 00:00)`。
 */
internal fun computeNextRerenderInstant(
    now: Instant,
    zone: ZoneId,
    nextEventEnd: Instant?,
    nextTodoOverdue: Instant?,
): Instant {
    val midnight = now.atZone(zone).toLocalDate().plusDays(1).atStartOfDay(zone).toInstant()
    val candidates = ArrayList<Instant>(3)
    candidates += midnight
    if (nextEventEnd != null && nextEventEnd.isAfter(now)) candidates += nextEventEnd
    if (nextTodoOverdue != null && nextTodoOverdue.isAfter(now)) candidates += nextTodoOverdue
    return candidates.min()
}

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
