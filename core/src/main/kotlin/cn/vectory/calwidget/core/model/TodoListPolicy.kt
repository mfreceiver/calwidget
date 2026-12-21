package cn.vectory.calwidget.core.model

import java.time.LocalDate
import java.time.LocalTime
import java.time.ZonedDateTime

/**
 * 待办清单的纯策略（DESIGN §14.3 / §14.6）：只依赖 `core.model` 与 `java.time`，不反向依赖 `core.ical`。
 * - [TodoListPolicy.allowsUse] 仅判组件授权；现有编辑另验账户、可见、可写、未冻结及通道。
 * - 自动选择用 [TodoListResolution.Fallback]，仅原指定非空才提示。
 * - 日期预设默认全天；精确模式采用设备当前墙钟分钟。
 */
sealed interface TodoListResolution {
    val calendarId: String?
    data class Specified(override val calendarId: String) : TodoListResolution
    data class Fallback(val requestedId: String?, override val calendarId: String) : TodoListResolution
    data object None : TodoListResolution { override val calendarId: String? = null }
}
data class TodoDraftDue(val date: LocalDate, val time: LocalTime?)
enum class TodoDraftReminder { ALL_DAY_0900, BEFORE_DUE_0 }
data class TodoCreationDefaults(
    val calendarId: String?, val due: TodoDraftDue?,
    val reminder: TodoDraftReminder?, val priority: Int
)
object TodoListPolicy {
    fun isIndependent(declared: Calendar.DeclaredComponents): Boolean =
        declared == Calendar.DeclaredComponents.VTODO_ONLY

    fun allowsUse(row: Calendar, newTask: Boolean): Boolean {
        return when (row.declaredComponents) {
            Calendar.DeclaredComponents.VTODO_ONLY -> true
            Calendar.DeclaredComponents.BOTH, Calendar.DeclaredComponents.VTODO_MIXED,
            Calendar.DeclaredComponents.ABSENT -> row.todoCompat == TodoCompat.ON ||
                (!newTask && row.todoCompat == TodoCompat.LEGACY)
            Calendar.DeclaredComponents.VTODO -> !newTask
            Calendar.DeclaredComponents.UNKNOWN -> !newTask && row.todoCompat == TodoCompat.LEGACY
            else -> false
        }
    }

    fun candidates(settings: AppSettings, accountId: String, rows: List<Calendar>): List<Calendar> =
        rows.filter { settings.todosServerSyncEnabled && it.accountId == accountId &&
            it.isVisible && !it.isReadonly && !it.remoteMissing && it.todosEnabled && allowsUse(it, true) }
            .sortedWith(compareBy<Calendar> { !isIndependent(it.declaredComponents) }
                .thenBy { it.sortOrder }.thenBy { it.id })

    fun resolve(settings: AppSettings, candidates: List<Calendar>): TodoListResolution {
        val id = settings.defaultTodoCalendarId
        if (id != null && candidates.any { it.id == id }) return TodoListResolution.Specified(id)
        return candidates.firstOrNull()?.let { TodoListResolution.Fallback(id, it.id) } ?: TodoListResolution.None
    }

    fun prefill(settings: AppSettings, candidates: List<Calendar>, now: ZonedDateTime,
                allDay: Boolean): TodoCreationDefaults {
        val date = when (settings.todoDefaultDue) {
            TodoDefaultDue.NONE -> null
            TodoDefaultDue.TODAY -> now.toLocalDate()
            TodoDefaultDue.TOMORROW -> now.toLocalDate().plusDays(1)
        }
        val due = date?.let { TodoDraftDue(it, if (allDay) null else now.toLocalTime().withSecond(0).withNano(0)) }
        val reminder = when {
            due == null || settings.todoDefaultReminder == TodoDefaultReminder.NONE -> null
            allDay -> TodoDraftReminder.ALL_DAY_0900
            else -> TodoDraftReminder.BEFORE_DUE_0
        }
        val priority = when (settings.todoDefaultPriority) {
            TodoDefaultPriority.NONE -> 0
            TodoDefaultPriority.HIGH -> 1
            TodoDefaultPriority.MEDIUM -> 5
            TodoDefaultPriority.LOW -> 9
        }
        return TodoCreationDefaults(resolve(settings, candidates).calendarId, due, reminder, priority)
    }
}
