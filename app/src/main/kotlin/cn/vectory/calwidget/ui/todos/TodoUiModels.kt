package cn.vectory.calwidget.ui.todos

import cn.vectory.calwidget.core.ical.RruleSummaryFormatter
import cn.vectory.calwidget.core.model.Calendar
import cn.vectory.calwidget.core.model.TodoSortMode
import cn.vectory.calwidget.core.storage.ResourceSyncStatus
import cn.vectory.calwidget.core.storage.TodoRecord
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException

/** 列表最大视觉缩进层级（超过此层级的子任务保持该缩进并显示层级角标）。 */
const val MAX_VISUAL_INDENT_LEVEL = 3

/** RFC 5545 `PRIORITY` 映射到界面 4 档优先级（1–4 高、5 中、6–9 低、0 无）。 */
enum class TodoPriorityLevel(val label: String, val storedValue: Int) {
    HIGH("高", 1),
    MEDIUM("中", 5),
    LOW("低", 9),
    NONE("无", 0),
    ;

    companion object {
        fun fromRfc(priority: Int): TodoPriorityLevel = when (priority) {
            in 1..4 -> HIGH
            5 -> MEDIUM
            in 6..9 -> LOW
            else -> NONE
        }
    }
}

/** 严格按展示顺序排列的未完成待办分组。 */
enum class TodoDueGroup(val title: String) {
    OVERDUE("逾期"),
    TODAY("今日"),
    UPCOMING("未来到期"),
    UNDATED("无截止日期"),
}

/** 扁平化后的单条待办列表项（含层级缩进、折叠状态与辅助提示）。 */
data class TodoTreeItem(
    val todo: TodoRecord,
    val calendar: Calendar?,
    val depth: Int,
    val indentLevel: Int,
    val depthBadge: String?,
    val hasChildren: Boolean,
    val directChildCount: Int,
    val totalDescendantCount: Int,
    val isCollapsed: Boolean,
    val isOrphan: Boolean,
    val hasActiveRecurrenceOp: Boolean,
    val hasActiveParentOrChild: Boolean,
    val dueGroup: TodoDueGroup,
)

/** 待办列表分组。 */
data class TodoGroupSection(
    val group: TodoDueGroup,
    val items: List<TodoTreeItem>,
    val rootCount: Int,
)

/** 完整待办列表投影结果。 */
data class TodoListProjection(
    val sections: List<TodoGroupSection>,
    val completed: List<TodoTreeItem>,
    val totalActiveCount: Int,
    val overdueCount: Int,
)

private data class TodoKey(val calendarId: String, val uid: String)

/** RFC 5545 `PRIORITY` 排序键：1 最高、9 最低、0（未定义）排最后。 */
fun rfcPrioritySortKey(priority: Int): Int = if (priority in 1..9) priority else 10

/** 是否已完成或已取消。 */
fun TodoRecord.isCompletedOrCancelled(): Boolean {
    val normalized = status.trim().uppercase()
    return normalized == "COMPLETED" || normalized == "CANCELLED"
}

/** 组内排序：有效截止时刻（无截止排后）→ RFC 优先级 → 创建时间 → ID 稳定兜底。 */
val TodoRecordComparator: Comparator<TodoRecord> = Comparator { a, b ->
    val aDue = a.effectiveDueEpochMs
    val bDue = b.effectiveDueEpochMs
    val dueCmp = when {
        aDue == null && bDue == null -> 0
        aDue == null -> 1
        bDue == null -> -1
        else -> aDue.compareTo(bDue)
    }
    if (dueCmp != 0) return@Comparator dueCmp
    val priorityCmp = rfcPrioritySortKey(a.priority).compareTo(rfcPrioritySortKey(b.priority))
    if (priorityCmp != 0) return@Comparator priorityCmp
    val createdCmp = a.createdAtMs.compareTo(b.createdAtMs)
    if (createdCmp != 0) return@Comparator createdCmp
    a.id.compareTo(b.id)
}

/**
 * 按偏好返回列表排序比较器（第 3 轮契约 §3.3）：
 * - [TodoSortMode.DUE]：有效截止 → RFC 优先级 → 创建时间 → ID；
 * - [TodoSortMode.PRIORITY]：RFC 优先级 → 有效截止 → 创建时间 → ID。
 * 无截止排最后，RFC 1..9 升序、其余（含 0 / 非法）视为 10；不使用相减避免溢出。
 */
fun todoRecordComparator(mode: TodoSortMode): Comparator<TodoRecord> = when (mode) {
    TodoSortMode.DUE -> TodoRecordComparator
    TodoSortMode.PRIORITY -> Comparator { a, b ->
        val priorityCmp = rfcPrioritySortKey(a.priority).compareTo(rfcPrioritySortKey(b.priority))
        if (priorityCmp != 0) return@Comparator priorityCmp
        val aDue = a.effectiveDueEpochMs
        val bDue = b.effectiveDueEpochMs
        val dueCmp = when {
            aDue == null && bDue == null -> 0
            aDue == null -> 1
            bDue == null -> -1
            else -> aDue.compareTo(bDue)
        }
        if (dueCmp != 0) return@Comparator dueCmp
        val createdCmp = a.createdAtMs.compareTo(b.createdAtMs)
        if (createdCmp != 0) return@Comparator createdCmp
        a.id.compareTo(b.id)
    }
}

/**
 * 判定单条待办所属截止分组。
 * - 无有效截止（含仅 `DTSTART` 无 `DUE`/`DURATION`）：[TodoDueGroup.UNDATED]
 * - 全天 `DUE;VALUE=DATE`：当日结束前为 [TodoDueGroup.TODAY]，次日本地午夜转 [TodoDueGroup.OVERDUE]
 * - 精确 `DUE`：`nowMs >= effectiveDueEpochMs` 转 [TodoDueGroup.OVERDUE]
 */
fun classifyTodoDueGroup(
    todo: TodoRecord,
    nowMs: Long,
    zone: ZoneId = ZoneId.systemDefault(),
): TodoDueGroup {
    val today = Instant.ofEpochMilli(nowMs).atZone(zone).toLocalDate()
    if (todo.dueIsAllDay) {
        val dueLocalDate = parseLocalDateSafely(todo.dueDate)
            ?: todo.effectiveDueEpochMs?.let { Instant.ofEpochMilli(it).atZone(zone).toLocalDate() }
            ?: return TodoDueGroup.UNDATED
        return when {
            dueLocalDate.isBefore(today) -> TodoDueGroup.OVERDUE
            dueLocalDate.isEqual(today) -> TodoDueGroup.TODAY
            else -> TodoDueGroup.UPCOMING
        }
    }
    val dueEpochMs = todo.effectiveDueEpochMs ?: return TodoDueGroup.UNDATED
    if (nowMs >= dueEpochMs) return TodoDueGroup.OVERDUE
    val dueLocalDate = Instant.ofEpochMilli(dueEpochMs).atZone(zone).toLocalDate()
    return if (!dueLocalDate.isAfter(today)) TodoDueGroup.TODAY else TodoDueGroup.UPCOMING
}

/**
 * 构建待办列表分组与层级树投影（纯函数，无 Android 依赖）。
 *
 * - 仅保留可见且启用了待办通道（`isVisible && todosEnabled`）的未删除集合记录；
 * - 未完成任务按 `OVERDUE → TODAY → UPCOMING → UNDATED` 分组，组内与同级子节点按 [TodoRecordComparator] 排序；
 * - 父任务缺失（含父任务已完成的孤儿任务）或成环节点降级至根级展示；
 * - 子任务视觉缩进最多 [MAX_VISUAL_INDENT_LEVEL] 级，更深层级附加 `层级 N` 角标；
 * - 折叠节点隐藏其全部后代，并在自身携带 [TodoTreeItem.totalDescendantCount]；
 * - 已完成 / 已取消任务独立折叠至 [TodoListProjection.completed]。
 */
fun buildTodoListProjection(
    todos: List<TodoRecord>,
    calendars: List<Calendar>,
    collapsedIds: Set<String> = emptySet(),
    activeRecurrenceMasterIds: Set<String> = emptySet(),
    nowMs: Long,
    zone: ZoneId = ZoneId.systemDefault(),
    sort: TodoSortMode = TodoSortMode.DUE,
): TodoListProjection {
    val comparator = todoRecordComparator(sort)
    val visibleCalendars = calendars
        .filter { it.isVisible && it.todosEnabled && !it.remoteMissing }
        .associateBy { it.id }

    val visibleTodos = todos.filter { !it.isDeleted && it.calendarId in visibleCalendars }

    // 活跃父子关系判定覆盖全部未删除待办（与 TodoRepository.hasActiveParentOrChild 一致）
    val allActiveKeys = HashSet<TodoKey>()
    val allParentKeys = HashSet<TodoKey>()
    for (todo in visibleTodos) {
        val uid = todo.uid?.takeIf { it.isNotBlank() }
        if (uid != null) allActiveKeys += TodoKey(todo.calendarId, uid)
        val parentUid = todo.parentUid?.takeIf { it.isNotBlank() }
        if (parentUid != null) allParentKeys += TodoKey(todo.calendarId, parentUid)
    }

    fun hasActiveRelation(todo: TodoRecord): Boolean {
        val parentUid = todo.parentUid?.takeIf { it.isNotBlank() }
        if (parentUid != null && TodoKey(todo.calendarId, parentUid) in allActiveKeys) return true
        val uid = todo.uid?.takeIf { it.isNotBlank() }
        return uid != null && TodoKey(todo.calendarId, uid) in allParentKeys
    }

    val (completedRaw, activeRaw) = visibleTodos.partition { it.isCompletedOrCancelled() }

    val activeByKey = HashMap<TodoKey, TodoRecord>()
    for (todo in activeRaw) {
        val uid = todo.uid?.takeIf { it.isNotBlank() } ?: continue
        activeByKey.putIfAbsent(TodoKey(todo.calendarId, uid), todo)
    }

    val parentIdByChildId = HashMap<String, String>()
    val orphanIds = HashSet<String>()
    for (todo in activeRaw) {
        val parentUid = todo.parentUid?.takeIf { it.isNotBlank() } ?: continue
        if (parentUid == todo.uid) {
            orphanIds += todo.id
            continue
        }
        val parent = activeByKey[TodoKey(todo.calendarId, parentUid)]
        if (parent == null || parent.id == todo.id) {
            orphanIds += todo.id
        } else {
            parentIdByChildId[todo.id] = parent.id
        }
    }

    // 检测并打断潜在多跳环，保证任何活跃任务都不会在 DFS 中丢失
    val recordById = activeRaw.associateBy { it.id }
    val childrenByParentId = HashMap<String, MutableList<TodoRecord>>()
    val roots = ArrayList<TodoRecord>()
    for (todo in activeRaw) {
        val parentId = parentIdByChildId[todo.id]
        if (parentId == null || isInCycle(todo.id, parentIdByChildId)) {
            roots += todo
        } else {
            childrenByParentId.getOrPut(parentId) { ArrayList() } += todo
        }
    }

    // 计算后代总数（仅遍历已去环树）
    val descendantCountCache = HashMap<String, Int>()
    fun countDescendants(id: String): Int {
        descendantCountCache[id]?.let { return it }
        val children = childrenByParentId[id].orEmpty()
        var total = 0
        for (child in children) {
            total += 1 + countDescendants(child.id)
        }
        descendantCountCache[id] = total
        return total
    }

    val rootByGroup = TodoDueGroup.entries.associateWith { ArrayList<TodoRecord>() }
    for (root in roots) {
        rootByGroup.getValue(classifyTodoDueGroup(root, nowMs, zone)) += root
    }

    fun emitSubtree(
        node: TodoRecord,
        depth: Int,
        group: TodoDueGroup,
        out: MutableList<TodoTreeItem>,
        visited: MutableSet<String>,
    ) {
        if (!visited.add(node.id)) return
        val children = childrenByParentId[node.id].orEmpty().sortedWith(comparator)
        val isCollapsed = children.isNotEmpty() && node.id in collapsedIds
        val indentLevel = depth.coerceAtMost(MAX_VISUAL_INDENT_LEVEL)
        val depthBadge = if (depth > MAX_VISUAL_INDENT_LEVEL) "层级 $depth" else null
        out += TodoTreeItem(
            todo = node,
            calendar = visibleCalendars[node.calendarId],
            depth = depth,
            indentLevel = indentLevel,
            depthBadge = depthBadge,
            hasChildren = children.isNotEmpty(),
            directChildCount = children.size,
            totalDescendantCount = countDescendants(node.id),
            isCollapsed = isCollapsed,
            isOrphan = node.id in orphanIds,
            hasActiveRecurrenceOp = node.id in activeRecurrenceMasterIds,
            hasActiveParentOrChild = hasActiveRelation(node),
            dueGroup = classifyTodoDueGroup(node, nowMs, zone),
        )
        if (!isCollapsed) {
            for (child in children) {
                emitSubtree(child, depth + 1, group, out, visited)
            }
        }
    }

    val visited = HashSet<String>()
    val hiddenByCollapse = HashSet<String>()
    fun markDescendantsHidden(id: String) {
        for (child in childrenByParentId[id].orEmpty()) {
            if (hiddenByCollapse.add(child.id)) {
                markDescendantsHidden(child.id)
            }
        }
    }

    val sections = ArrayList<TodoGroupSection>()
    for (group in TodoDueGroup.entries) {
        val groupRoots = rootByGroup.getValue(group).sortedWith(comparator)
        if (groupRoots.isEmpty()) continue
        val flattened = ArrayList<TodoTreeItem>()
        for (root in groupRoots) {
            emitSubtree(root, depth = 0, group = group, out = flattened, visited = visited)
        }
        for (item in flattened) {
            if (item.isCollapsed) markDescendantsHidden(item.todo.id)
        }
        sections += TodoGroupSection(
            group = group,
            items = flattened,
            rootCount = groupRoots.size,
        )
    }

    // 兜底：若存在任何未归入上述树（理论上不可达），追加至其对应分组避免静默丢条目（跳过折叠隐藏的后代）
    for (todo in activeRaw) {
        if (todo.id !in visited && todo.id !in hiddenByCollapse && recordById.containsKey(todo.id)) {
            val g = classifyTodoDueGroup(todo, nowMs, zone)
            val fallbackItem = TodoTreeItem(
                todo = todo,
                calendar = visibleCalendars[todo.calendarId],
                depth = 0,
                indentLevel = 0,
                depthBadge = null,
                hasChildren = false,
                directChildCount = 0,
                totalDescendantCount = 0,
                isCollapsed = false,
                isOrphan = todo.id in orphanIds,
                hasActiveRecurrenceOp = todo.id in activeRecurrenceMasterIds,
                hasActiveParentOrChild = hasActiveRelation(todo),
                dueGroup = g,
            )
            val existingIdx = sections.indexOfFirst { it.group == g }
            if (existingIdx >= 0) {
                val sec = sections[existingIdx]
                sections[existingIdx] = sec.copy(items = sec.items + fallbackItem, rootCount = sec.rootCount + 1)
            } else {
                sections += TodoGroupSection(group = g, items = listOf(fallbackItem), rootCount = 1)
            }
        }
    }
    sections.sortBy { it.group.ordinal }

    val completedItems = completedRaw
        .sortedWith(
            compareByDescending<TodoRecord> { it.completedAtMs ?: it.updatedAtMs }
                .thenByDescending { it.createdAtMs },
        )
        .map { todo ->
            TodoTreeItem(
                todo = todo,
                calendar = visibleCalendars[todo.calendarId],
                depth = 0,
                indentLevel = 0,
                depthBadge = null,
                hasChildren = false,
                directChildCount = 0,
                totalDescendantCount = 0,
                isCollapsed = false,
                isOrphan = false,
                hasActiveRecurrenceOp = todo.id in activeRecurrenceMasterIds,
                hasActiveParentOrChild = hasActiveRelation(todo),
                dueGroup = classifyTodoDueGroup(todo, nowMs, zone),
            )
        }

    val overdueCount = activeRaw.count { classifyTodoDueGroup(it, nowMs, zone) == TodoDueGroup.OVERDUE }
    return TodoListProjection(
        sections = sections,
        completed = completedItems,
        totalActiveCount = activeRaw.size,
        overdueCount = overdueCount,
    )
}

private fun isInCycle(startId: String, parentById: Map<String, String>): Boolean {
    val seen = HashSet<String>()
    var cursor: String? = startId
    while (cursor != null) {
        if (!seen.add(cursor)) return true
        cursor = parentById[cursor]
    }
    return false
}

private val DATE_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("M月d日")
private val FULL_DATE_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy年M月d日")
private val TIME_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm")

fun parseLocalDateSafely(dateText: String?): LocalDate? {
    if (dateText.isNullOrBlank()) return null
    return try {
        LocalDate.parse(dateText.trim())
    } catch (_: DateTimeParseException) {
        null
    }
}

/** 格式化待办紧凑截止文案；无有效截止时返回 `null`。 */
fun formatTodoDueLabel(
    todo: TodoRecord,
    nowMs: Long,
    zone: ZoneId = ZoneId.systemDefault(),
): String? {
    val today = Instant.ofEpochMilli(nowMs).atZone(zone).toLocalDate()
    if (todo.dueIsAllDay) {
        val date = parseLocalDateSafely(todo.dueDate)
            ?: todo.effectiveDueEpochMs?.let { Instant.ofEpochMilli(it).atZone(zone).toLocalDate() }
            ?: return null
        return when (date) {
            today -> "今日"
            today.plusDays(1) -> "明天"
            today.minusDays(1) -> "昨天"
            else -> if (date.year == today.year) DATE_FORMAT.format(date) else FULL_DATE_FORMAT.format(date)
        }
    }
    val epochMs = todo.effectiveDueEpochMs ?: return null
    val zdt = Instant.ofEpochMilli(epochMs).atZone(zone)
    val date = zdt.toLocalDate()
    val time = TIME_FORMAT.format(zdt)
    return when (date) {
        today -> "今日 $time"
        today.plusDays(1) -> "明天 $time"
        today.minusDays(1) -> "昨天 $time"
        else -> {
            val d = if (date.year == today.year) DATE_FORMAT.format(date) else FULL_DATE_FORMAT.format(date)
            "$d $time"
        }
    }
}

/** 格式化详情页完整截止时间。 */
fun formatTodoDueFull(todo: TodoRecord, zone: ZoneId = ZoneId.systemDefault()): String {
    if (todo.dueIsAllDay) {
        val date = parseLocalDateSafely(todo.dueDate)
            ?: todo.effectiveDueEpochMs?.let { Instant.ofEpochMilli(it).atZone(zone).toLocalDate() }
            ?: return "无截止日期"
        return "${FULL_DATE_FORMAT.format(date)}（全天）"
    }
    val epochMs = todo.effectiveDueEpochMs ?: return "无截止日期"
    val zdt = Instant.ofEpochMilli(epochMs).atZone(zone)
    val suffix = if (!todo.durationSpec.isNullOrBlank()) "（由开始时间 + 持续时长推导）" else ""
    return "${FULL_DATE_FORMAT.format(zdt)} ${TIME_FORMAT.format(zdt)}$suffix"
}

/** 格式化重复规则中文摘要。 */
fun formatTodoRecurrenceSummary(
    rrule: String?,
    allDay: Boolean,
    zone: ZoneId = ZoneId.systemDefault(),
): String {
    if (rrule.isNullOrBlank()) return "不重复"
    return RruleSummaryFormatter.summarize(rrule, allDay, zone)
}

/** 格式化提醒中文摘要。 */
fun formatTodoReminderSummary(
    reminderMinutes: Int?,
    hasDue: Boolean,
    isAllDay: Boolean,
): String {
    if (!hasDue) return "无截止日期（不触发到期提醒）"
    if (reminderMinutes == null) return "不提醒"
    if (reminderMinutes == 0) return "准时提醒"
    if (isAllDay && reminderMinutes == -540) return "当天 09:00"
    if (isAllDay && reminderMinutes == 180) return "前一天 21:00"
    return when {
        reminderMinutes > 0 && reminderMinutes % 1440 == 0 -> "提前 ${reminderMinutes / 1440} 天"
        reminderMinutes > 0 && reminderMinutes % 60 == 0 -> "提前 ${reminderMinutes / 60} 小时"
        reminderMinutes > 0 -> "提前 $reminderMinutes 分钟"
        else -> "截止后 ${-reminderMinutes} 分钟"
    }
}

/** 待办状态中文文案。 */
fun formatTodoStatus(status: String): String = when (status.trim().uppercase()) {
    "COMPLETED" -> "已完成"
    "CANCELLED" -> "已取消"
    "IN-PROCESS" -> "进行中"
    else -> "待办"
}

/** 隔离原因中文说明。 */
fun formatQuarantineReason(reason: String): String = when (reason) {
    "MIXED_COMPONENTS" -> "资源混合了日程与待办，已只读隔离"
    "MULTIPLE_UIDS" -> "资源包含多个不同 UID，已只读隔离"
    "MISSING_UID" -> "资源缺少 UID，已只读隔离"
    "INVALID_RRULE_COUNT" -> "重复规则 COUNT 非法（如 COUNT=0），已只读隔离"
    "MALFORMED_ICS" -> "ICS 内容异常，无法安全解析，已只读隔离"
    "HAS_RECURRENCE_OVERRIDES" -> "包含单次例外实例（RECURRENCE-ID），暂只读保护"
    else -> "该待办已只读隔离（$reason）"
}

/** 同步状态短标签（CLEAN 态返回 null 以隐藏冗余徽章）。 */
fun formatTodoSyncBadge(todo: TodoRecord): String? = when (todo.syncStatus) {
    ResourceSyncStatus.CLEAN -> null
    ResourceSyncStatus.NEW_LOCAL -> "待上传"
    ResourceSyncStatus.MODIFIED_LOCAL -> "待上传"
    ResourceSyncStatus.DELETED_LOCAL -> "待删除"
    ResourceSyncStatus.CONFLICT -> if (todo.conflictRemoteDeleted) "冲突 · 远端已删" else "冲突 · 远端已改"
    ResourceSyncStatus.ERROR -> "同步失败"
}

/** 仅正文变化时保留原分组、层级与排序。 */
internal fun TodoListProjection.replaceTodo(saved: TodoRecord): TodoListProjection {
    fun replace(item: TodoTreeItem) = if (item.todo.id == saved.id) item.copy(todo = saved) else item
    return copy(
        sections = sections.map { section -> section.copy(items = section.items.map(::replace)) },
        completed = completed.map(::replace),
    )
}
