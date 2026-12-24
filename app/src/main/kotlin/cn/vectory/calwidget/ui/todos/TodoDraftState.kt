package cn.vectory.calwidget.ui.todos

import cn.vectory.calwidget.core.model.TodoDefaultReminder
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.LocalTime
import java.time.format.DateTimeParseException

/**
 * 全屏待办编辑器的可持久化草稿（SavedStateHandle）编解码（第 3 轮契约 §5.2）。
 * 纯 JVM 可测：不存凭据、原 ICS 或 ListTarget；值均为字符串，恢复时严格校验并安全回落。
 */
internal const val KEY_TODO_EDITOR_STATE_PREFIX = "todoEditorDraft."

internal val TODO_EDITOR_DRAFT_KEYS: List<String> = listOf(
    "initialized", "accountGeneration", "todoId", "calendarId", "title", "description",
    "dueMode", "dueDate", "dueTime", "priority", "priorityModified", "dueModified",
    "reminder", "reminderPreset", "reminderOverridden", "parentUid", "repeatFreq",
    "repeatDays", "repeatEnd", "repeatCountText", "repeatUntil", "keepOriginalRrule",
    "preserveOriginalAlarms", "fallbackConsumed",
)

internal data class TodoEditorDraftSnapshot(
    val initialized: Boolean = false,
    val accountGeneration: Int? = null,
    val todoId: String? = null,
    val calendarId: String? = null,
    val title: String = "",
    val description: String = "",
    val dueMode: TodoDueMode = TodoDueMode.NONE,
    val dueDate: LocalDate? = null,
    val dueTime: LocalTime? = null,
    val priority: TodoPriorityLevel = TodoPriorityLevel.NONE,
    val priorityModified: Boolean = false,
    val dueModified: Boolean = false,
    val reminder: TodoReminderOption = TodoReminderOption.NONE,
    val reminderPreset: TodoDefaultReminder = TodoDefaultReminder.NONE,
    val reminderOverridden: Boolean = false,
    val parentUid: String? = null,
    val repeatFreq: TodoRepeatFreq? = null,
    val repeatDays: Set<DayOfWeek>? = null,
    val repeatEnd: TodoRepeatEnd? = null,
    val repeatCountText: String? = null,
    val repeatUntil: LocalDate? = null,
    val keepOriginalRrule: Boolean? = null,
    val preserveOriginalAlarms: Boolean? = null,
    val fallbackConsumed: Boolean = true,
)

/** Interaction flags describe how the form was edited, not its final values. */
internal fun TodoEditorDraftSnapshot.persistedValues(): TodoEditorDraftSnapshot = copy(
    dueDate = if (dueMode == TodoDueMode.NONE) null else dueDate,
    dueTime = if (dueMode == TodoDueMode.DATE_TIME) dueTime else null,
    repeatDays = if (repeatFreq == TodoRepeatFreq.WEEKLY) repeatDays else null,
    repeatEnd = if (repeatFreq == TodoRepeatFreq.NONE) null else repeatEnd,
    repeatCountText = if (repeatFreq != TodoRepeatFreq.NONE && repeatEnd == TodoRepeatEnd.COUNT) repeatCountText else null,
    repeatUntil = if (repeatFreq != TodoRepeatFreq.NONE && repeatEnd == TodoRepeatEnd.UNTIL) repeatUntil else null,
    priorityModified = false,
    dueModified = false,
    reminderOverridden = false,
    keepOriginalRrule = null,
    preserveOriginalAlarms = null,
    fallbackConsumed = true,
)

internal fun TodoEditorUiState.toDraftSnapshot(): TodoEditorDraftSnapshot = TodoEditorDraftSnapshot(
    initialized = initialized,
    accountGeneration = accountGeneration,
    todoId = todoId,
    calendarId = calendarId,
    title = title,
    description = description,
    dueMode = dueMode,
    dueDate = dueDate,
    dueTime = dueTime,
    priority = priority,
    priorityModified = priorityModified,
    dueModified = dueModified,
    reminder = reminder,
    reminderPreset = reminderPreset,
    reminderOverridden = reminderOverridden,
    parentUid = parentUid,
    repeatFreq = repeatFreq,
    repeatDays = repeatDays,
    repeatEnd = repeatEnd,
    repeatCountText = repeatCountText,
    repeatUntil = repeatUntil,
    keepOriginalRrule = keepOriginalRrule,
    preserveOriginalAlarms = preserveOriginalAlarms,
    fallbackConsumed = fallbackMessage == null,
)

internal fun TodoEditorDraftSnapshot.toPersistMap(): Map<String, String> = buildMap {
    put("initialized", initialized.toString())
    put("accountGeneration", accountGeneration?.toString().orEmpty())
    put("todoId", todoId.orEmpty())
    put("calendarId", calendarId.orEmpty())
    put("title", title)
    put("description", description)
    put("dueMode", dueMode.name)
    put("dueDate", dueDate?.toString().orEmpty())
    put("dueTime", dueTime?.toString().orEmpty())
    put("priority", priority.name)
    put("priorityModified", priorityModified.toString())
    put("dueModified", dueModified.toString())
    put("reminder", reminder.name)
    put("reminderPreset", reminderPreset.storageKey)
    put("reminderOverridden", reminderOverridden.toString())
    put("parentUid", parentUid.orEmpty())
    put("repeatFreq", repeatFreq?.name.orEmpty())
    put("repeatDays", repeatDays?.joinToString(",") { it.name }.orEmpty())
    put("repeatEnd", repeatEnd?.name.orEmpty())
    put("repeatCountText", repeatCountText.orEmpty())
    put("repeatUntil", repeatUntil?.toString().orEmpty())
    put("keepOriginalRrule", keepOriginalRrule?.toString().orEmpty())
    put("preserveOriginalAlarms", preserveOriginalAlarms?.toString().orEmpty())
    put("fallbackConsumed", fallbackConsumed.toString())
}

internal fun todoEditorDraftFromPersistMap(map: Map<String, String>): TodoEditorDraftSnapshot? {
    if (!map.containsKey("initialized")) return null
    val initialized = map["initialized"]?.toBooleanStrictOrNull() ?: return null
    if (!initialized) return null
    fun parseDate(raw: String?): LocalDate? = raw?.takeIf { it.isNotBlank() }?.let {
        try {
            LocalDate.parse(it)
        } catch (_: DateTimeParseException) {
            null
        }
    }
    fun parseTime(raw: String?): LocalTime? = raw?.takeIf { it.isNotBlank() }?.let {
        try {
            LocalTime.parse(it)
        } catch (_: DateTimeParseException) {
            null
        }
    }
    fun parseBool(raw: String?): Boolean? = raw?.takeIf { it.isNotBlank() }?.toBooleanStrictOrNull()
    val dueMode = TodoDueMode.entries.firstOrNull { it.name == map["dueMode"] } ?: TodoDueMode.NONE
    val priority = TodoPriorityLevel.entries.firstOrNull { it.name == map["priority"] } ?: TodoPriorityLevel.NONE
    val reminder = TodoReminderOption.entries.firstOrNull { it.name == map["reminder"] } ?: TodoReminderOption.NONE
    val reminderPreset = if (map.containsKey("reminderPreset")) {
        TodoDefaultReminder.fromStorageKey(map["reminderPreset"])
    } else {
        TodoDefaultReminder.NONE
    }
    val repeatDays = map["repeatDays"]?.takeIf { it.isNotBlank() }?.split(",")?.mapNotNull { raw ->
        DayOfWeek.entries.firstOrNull { it.name == raw.trim() }
    }?.toSet()
    return TodoEditorDraftSnapshot(
        initialized = true,
        accountGeneration = map["accountGeneration"]?.takeIf { it.isNotBlank() }?.toIntOrNull(),
        todoId = map["todoId"]?.takeIf { it.isNotBlank() },
        calendarId = map["calendarId"]?.takeIf { it.isNotBlank() },
        title = map["title"].orEmpty(),
        description = map["description"].orEmpty(),
        dueMode = dueMode,
        dueDate = parseDate(map["dueDate"]),
        dueTime = parseTime(map["dueTime"]),
        priority = priority,
        priorityModified = map["priorityModified"]?.toBooleanStrictOrNull() ?: false,
        dueModified = map["dueModified"]?.toBooleanStrictOrNull() ?: false,
        reminder = reminder,
        reminderPreset = reminderPreset,
        reminderOverridden = map["reminderOverridden"]?.toBooleanStrictOrNull() ?: false,
        parentUid = map["parentUid"]?.takeIf { it.isNotBlank() },
        repeatFreq = TodoRepeatFreq.entries.firstOrNull { it.name == map["repeatFreq"] },
        repeatDays = repeatDays,
        repeatEnd = TodoRepeatEnd.entries.firstOrNull { it.name == map["repeatEnd"] },
        repeatCountText = map["repeatCountText"]?.takeIf { it.isNotBlank() },
        repeatUntil = parseDate(map["repeatUntil"]),
        keepOriginalRrule = parseBool(map["keepOriginalRrule"]),
        preserveOriginalAlarms = parseBool(map["preserveOriginalAlarms"]),
        fallbackConsumed = map["fallbackConsumed"]?.toBooleanStrictOrNull() ?: true,
    )
}

/**
 * 将恢复的草稿合并进刚加载的基线状态：
 * - `todoId` 不匹配则忽略（防串会话）；
 * - 账户世代不一致时丢弃旧目标清单/父任务并要求重新选择，绝不自动投向新身份；
 * - 其余用户输入与修改标记恢复，未知值已由编解码回落。
 */
internal fun TodoEditorDraftSnapshot.applyTo(
    base: TodoEditorUiState,
    currentAccountGeneration: Int?,
): TodoEditorUiState {
    if (todoId != base.todoId) return base
    val sameGeneration = accountGeneration != null && accountGeneration == currentAccountGeneration
    val restoredCalendarId = if (sameGeneration) {
        calendarId
    } else if (base.isNew) {
        null
    } else {
        base.calendarId
    }
    val restoredParentUid = if (sameGeneration) parentUid else if (base.isNew) null else base.parentUid
    val targetDropped = !sameGeneration && (base.isNew || restoredCalendarId != calendarId)
    val restoredLockedParentCalendarId = when {
        restoredParentUid.isNullOrBlank() -> null
        sameGeneration -> restoredCalendarId?.takeIf { it.isNotBlank() } ?: base.lockedParentCalendarId
        else -> base.lockedParentCalendarId ?: restoredCalendarId
    }
    return base.copy(
        title = title,
        description = description,
        dueMode = dueMode,
        dueDate = dueDate ?: base.dueDate,
        dueTime = dueTime ?: base.dueTime,
        priority = priority,
        priorityModified = priorityModified,
        dueModified = dueModified,
        reminder = reminder,
        reminderPreset = reminderPreset,
        reminderOverridden = reminderOverridden,
        calendarId = restoredCalendarId,
        parentUid = restoredParentUid,
        repeatFreq = repeatFreq ?: base.repeatFreq,
        repeatDays = repeatDays ?: base.repeatDays,
        repeatEnd = repeatEnd ?: base.repeatEnd,
        repeatCountText = repeatCountText ?: base.repeatCountText,
        repeatUntil = repeatUntil ?: base.repeatUntil,
        keepOriginalRrule = keepOriginalRrule ?: base.keepOriginalRrule,
        preserveOriginalAlarms = preserveOriginalAlarms ?: base.preserveOriginalAlarms,
        lockedParentCalendarId = restoredLockedParentCalendarId,
        fallbackMessage = if (fallbackConsumed) null else base.fallbackMessage,
    )
}
