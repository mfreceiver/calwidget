package cn.vectory.calwidget.core.domain

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit

/** 桌面挂件待办投影输入（与数据库/UI 实体解耦，纯 JVM 模型）。 */
data class WidgetTodoInput(
    val id: String,
    val calendarId: String,
    val calendarColorArgb: Long,
    val calendarName: String,
    val uid: String?,
    val parentUid: String?,
    val summary: String,
    val status: String,
    val priority: Int,
    val dueIsAllDay: Boolean,
    val dueDate: LocalDate?,
    val effectiveDueEpochMs: Long?,
    val isQuarantined: Boolean = false,
    val isDeleted: Boolean = false,
    val isVisibleCalendar: Boolean = true,
    val todosEnabled: Boolean = true,
    val createdAtMs: Long = 0L,
)

enum class WidgetTodoSection { OVERDUE, TODAY, UPCOMING, UNDATED }

data class WidgetTodoRow(
    val todoId: String,
    val calendarId: String,
    val calendarColorArgb: Long,
    val calendarName: String,
    val title: String,
    val section: WidgetTodoSection,
    val priority: Int,
    val dueIsAllDay: Boolean,
    val dueDate: LocalDate?,
    val effectiveDueEpochMs: Long?,
    val depth: Int,
    val indentLevel: Int,        // clamped to 0..2
    val depthHint: String?,      // non-null when depth > 2, e.g. "层级 $depth"
    val compactDueLabel: String, // e.g. "逾期 2天" / "已逾期" / "今天 14:00" / "明天" / "4/12" / ""
    val dateCapsuleLabel: String, // e.g. "逾期" / "今天" / "明天" / "4/12 周日" / ""
    val stableKey: String,       // "td:$todoId"
)

data class WidgetTodoProjection(
    val rows: List<WidgetTodoRow>,
    val overdueCount: Int,
    val nextOverdueInstant: Instant?,
)

/**
 * 专用待办桌面挂件投影（docs/REQUIREMENTS.md §9.5 / docs/DESIGN.md §13.7）：
 * - 过滤已删除、隐藏集合、未启用待办通道、已完成及已取消记录（隔离的未完成记录保留只读展示）；
 * - 固定分区顺序：`OVERDUE → TODAY → UPCOMING → UNDATED`；
 * - 组内及同级子任务按 `effectiveDueEpochMs`（空置后）→ RFC 5545 `PRIORITY`（1..9 升序，0/越界置后）→ `createdAtMs` → `id`；
 * - 子任务通过 `(calendarId, uid) → parentUid` 挂载；孤儿及成环节点降级至根级展示，绝不丢失条目；
 * - 视觉缩进上限 [MAX_WIDGET_INDENT]，超出层级附加 `层级 N` 提示；
 * - [WidgetTodoProjection.nextOverdueInstant] 基于全部未截断的可见未完成待办计算。
 */
object WidgetTodoProjector {
    const val MAX_WIDGET_INDENT = 2
    private const val UNTITLED = "(无标题)"
    private val TIME_FORMATTER: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm")

    private data class TodoKey(val calendarId: String, val uid: String)
    private data class PendingNode(val todo: WidgetTodoInput, val depth: Int)

    private val todoComparator: Comparator<WidgetTodoInput> = Comparator { a, b ->
        val aDue = a.effectiveDueEpochMs
        val bDue = b.effectiveDueEpochMs
        val dueCmp = when {
            aDue == null && bDue == null -> 0
            aDue == null -> 1
            bDue == null -> -1
            else -> aDue.compareTo(bDue)
        }
        if (dueCmp != 0) return@Comparator dueCmp
        val priorityCmp = prioritySortKey(a.priority).compareTo(prioritySortKey(b.priority))
        if (priorityCmp != 0) return@Comparator priorityCmp
        val createdCmp = a.createdAtMs.compareTo(b.createdAtMs)
        if (createdCmp != 0) return@Comparator createdCmp
        a.id.compareTo(b.id)
    }

    fun project(
        todos: List<WidgetTodoInput>,
        now: Instant,
        zone: ZoneId,
    ): WidgetTodoProjection {
        val active = todos.filter { todo ->
            !todo.isDeleted &&
                todo.isVisibleCalendar &&
                todo.todosEnabled &&
                !isCompletedOrCancelled(todo.status)
        }
        if (active.isEmpty()) {
            return WidgetTodoProjection(rows = emptyList(), overdueCount = 0, nextOverdueInstant = null)
        }

        val nowMs = now.toEpochMilli()
        val today = now.atZone(zone).toLocalDate()
        val sectionById = HashMap<String, WidgetTodoSection>(active.size)
        var overdueCount = 0
        var nextOverdueInstant: Instant? = null

        for (todo in active) {
            val section = classifySection(todo, nowMs, today, zone)
            sectionById[todo.id] = section
            if (section == WidgetTodoSection.OVERDUE) {
                overdueCount++
            }
            val candidateOverdueAt = overdueTransitionInstant(todo, zone)
            if (candidateOverdueAt != null && candidateOverdueAt.isAfter(now)) {
                if (nextOverdueInstant == null || candidateOverdueAt.isBefore(nextOverdueInstant)) {
                    nextOverdueInstant = candidateOverdueAt
                }
            }
        }

        // 建立活跃父子映射（仅同集合内 `(calendarId, uid)` 可作为父任务）。
        val activeByKey = HashMap<TodoKey, WidgetTodoInput>()
        for (todo in active) {
            val uid = todo.uid?.takeIf { it.isNotBlank() } ?: continue
            activeByKey.putIfAbsent(TodoKey(todo.calendarId, uid), todo)
        }

        val parentIdByChildId = HashMap<String, String>()
        for (todo in active) {
            val parentUid = todo.parentUid?.takeIf { it.isNotBlank() } ?: continue
            if (parentUid == todo.uid) continue
            val parent = activeByKey[TodoKey(todo.calendarId, parentUid)] ?: continue
            if (parent.id == todo.id) continue
            parentIdByChildId[todo.id] = parent.id
        }

        val cycleNodes = findCycleNodes(parentIdByChildId)
        for (cycleId in cycleNodes) {
            parentIdByChildId.remove(cycleId)
        }

        val childrenByParentId = HashMap<String, MutableList<WidgetTodoInput>>()
        val parentIdsWithValidParent = HashSet<String>()
        for (todo in active) {
            val parentId = parentIdByChildId[todo.id]
            if (parentId != null) {
                childrenByParentId.getOrPut(parentId) { ArrayList() } += todo
                parentIdsWithValidParent += todo.id
            }
        }

        // 先按完整树计算每个节点的真实层级（depth），避免跨分区子任务丢失缩进提示。
        val depthById = HashMap<String, Int>(active.size)
        val depthStack = ArrayDeque<PendingNode>()
        for (todo in active) {
            if (todo.id !in parentIdsWithValidParent) {
                depthStack.addLast(PendingNode(todo, depth = 0))
            }
        }
        while (depthStack.isNotEmpty()) {
            val (node, depth) = depthStack.removeLast()
            if (node.id in depthById) continue
            depthById[node.id] = depth
            val children = childrenByParentId[node.id] ?: continue
            for (i in children.lastIndex downTo 0) {
                depthStack.addLast(PendingNode(children[i], depth = depth + 1))
            }
        }

        // 严格按「每一行自身所属分区」输出（OVERDUE → TODAY → UPCOMING → UNDATED）：
        // 同分区内的父子保持 DFS 相邻层级顺序，跨分区子任务在自身分区内作为局部根输出并保留层级。
        val rows = ArrayList<WidgetTodoRow>(active.size)
        val visited = HashSet<String>(active.size)
        val stack = ArrayDeque<PendingNode>()

        for (section in WidgetTodoSection.entries) {
            val sectionNodes = active.filter { sectionById.getValue(it.id) == section }
            val sectionNodeIds = sectionNodes.mapTo(HashSet()) { it.id }
            val localRoots = sectionNodes
                .filter { node ->
                    val parentId = parentIdByChildId[node.id]
                    parentId == null || parentId !in sectionNodeIds
                }
                .sortedWith(todoComparator)

            for (i in localRoots.lastIndex downTo 0) {
                val root = localRoots[i]
                stack.addLast(PendingNode(root, depth = depthById[root.id] ?: 0))
            }
            while (stack.isNotEmpty()) {
                val (node, depth) = stack.removeLast()
                if (!visited.add(node.id)) continue
                rows += toRow(node, section, depth, today, zone)
                val sameSectionChildren = childrenByParentId[node.id]
                    ?.filter { it.id in sectionNodeIds }
                    ?.sortedWith(todoComparator)
                    ?: continue
                for (i in sameSectionChildren.lastIndex downTo 0) {
                    val child = sameSectionChildren[i]
                    stack.addLast(PendingNode(child, depth = depthById[child.id] ?: (depth + 1)))
                }
            }
        }

        // 兜底：若仍存在未被遍历的活跃项（理论上不可达），降级至根级追加避免丢条目。
        val unvisited = active.filter { it.id !in visited }.sortedWith(
            compareBy<WidgetTodoInput> { sectionById.getValue(it.id).ordinal }.then(todoComparator),
        )
        for (todo in unvisited) {
            rows += toRow(todo, sectionById.getValue(todo.id), depth = depthById[todo.id] ?: 0, today = today, zone = zone)
        }

        return WidgetTodoProjection(
            rows = rows,
            overdueCount = overdueCount,
            nextOverdueInstant = nextOverdueInstant,
        )
    }

    private fun isCompletedOrCancelled(status: String): Boolean {
        val trimmed = status.trim()
        return trimmed.equals("COMPLETED", ignoreCase = true) ||
            trimmed.equals("CANCELLED", ignoreCase = true)
    }

    private fun prioritySortKey(priority: Int): Int = if (priority in 1..9) priority else 10

    private fun classifySection(
        todo: WidgetTodoInput,
        nowMs: Long,
        today: LocalDate,
        zone: ZoneId,
    ): WidgetTodoSection {
        if (todo.dueIsAllDay && todo.dueDate != null) {
            return when {
                todo.dueDate.isBefore(today) -> WidgetTodoSection.OVERDUE
                todo.dueDate.isEqual(today) -> WidgetTodoSection.TODAY
                else -> WidgetTodoSection.UPCOMING
            }
        }
        if (!todo.dueIsAllDay && todo.effectiveDueEpochMs != null) {
            if (nowMs >= todo.effectiveDueEpochMs) return WidgetTodoSection.OVERDUE
            val dueLocalDate = Instant.ofEpochMilli(todo.effectiveDueEpochMs).atZone(zone).toLocalDate()
            return if (dueLocalDate.isEqual(today)) WidgetTodoSection.TODAY else WidgetTodoSection.UPCOMING
        }
        return WidgetTodoSection.UNDATED
    }

    private fun overdueTransitionInstant(todo: WidgetTodoInput, zone: ZoneId): Instant? = when {
        todo.dueIsAllDay && todo.dueDate != null ->
            todo.dueDate.plusDays(1).atStartOfDay(zone).toInstant()
        !todo.dueIsAllDay && todo.effectiveDueEpochMs != null ->
            Instant.ofEpochMilli(todo.effectiveDueEpochMs)
        else -> null
    }

    private fun findCycleNodes(parentById: Map<String, String>): Set<String> {
        val cycleNodes = HashSet<String>()
        val state = HashMap<String, Int>() // absent/0=未访问, 1=访问中, 2=已完成
        val path = ArrayList<String>()
        for (startId in parentById.keys) {
            if (state[startId] == 2) continue
            path.clear()
            var curr: String? = startId
            while (curr != null) {
                when (state[curr]) {
                    1 -> {
                        val loopStart = path.indexOf(curr)
                        if (loopStart >= 0) {
                            for (i in loopStart until path.size) {
                                cycleNodes += path[i]
                            }
                        }
                        break
                    }
                    2 -> break
                    else -> {
                        state[curr] = 1
                        path += curr
                        curr = parentById[curr]
                    }
                }
            }
            for (id in path) {
                state[id] = 2
            }
        }
        return cycleNodes
    }

    private fun toRow(
        todo: WidgetTodoInput,
        section: WidgetTodoSection,
        depth: Int,
        today: LocalDate,
        zone: ZoneId,
    ): WidgetTodoRow {
        val indentLevel = depth.coerceIn(0, MAX_WIDGET_INDENT)
        val depthHint = if (depth > MAX_WIDGET_INDENT) "层级 $depth" else null
        return WidgetTodoRow(
            todoId = todo.id,
            calendarId = todo.calendarId,
            calendarColorArgb = todo.calendarColorArgb,
            calendarName = todo.calendarName,
            title = todo.summary.ifBlank { UNTITLED },
            section = section,
            priority = todo.priority,
            dueIsAllDay = todo.dueIsAllDay,
            dueDate = todo.dueDate,
            effectiveDueEpochMs = todo.effectiveDueEpochMs,
            depth = depth,
            indentLevel = indentLevel,
            depthHint = depthHint,
            compactDueLabel = formatCompactDueLabel(todo, section, today, zone),
            dateCapsuleLabel = formatDateCapsuleLabel(todo, section, today, zone),
            stableKey = "td:${todo.id}",
        )
    }

    private fun formatCompactDueLabel(
        todo: WidgetTodoInput,
        section: WidgetTodoSection,
        today: LocalDate,
        zone: ZoneId,
    ): String = when (section) {
        WidgetTodoSection.UNDATED -> ""
        WidgetTodoSection.OVERDUE -> {
            val dueLocalDate = resolveDueLocalDate(todo, zone)
            val daysLate = dueLocalDate?.let { ChronoUnit.DAYS.between(it, today) } ?: 0L
            if (daysLate >= 1L) "逾期 ${daysLate}天" else "已逾期"
        }
        WidgetTodoSection.TODAY -> {
            if (todo.dueIsAllDay || todo.effectiveDueEpochMs == null) {
                "今天"
            } else {
                val time = Instant.ofEpochMilli(todo.effectiveDueEpochMs).atZone(zone).toLocalTime()
                "今天 ${time.format(TIME_FORMATTER)}"
            }
        }
        WidgetTodoSection.UPCOMING -> {
            val dueLocalDate = resolveDueLocalDate(todo, zone) ?: return ""
            val dayOffset = ChronoUnit.DAYS.between(today, dueLocalDate)
            if (dayOffset == 1L) "明天" else "${dueLocalDate.monthValue}/${dueLocalDate.dayOfMonth}"
        }
    }

    private fun formatDateCapsuleLabel(
        todo: WidgetTodoInput,
        section: WidgetTodoSection,
        today: LocalDate,
        zone: ZoneId,
    ): String = when (section) {
        WidgetTodoSection.UNDATED -> ""
        WidgetTodoSection.OVERDUE -> "逾期"
        WidgetTodoSection.TODAY -> "今天"
        WidgetTodoSection.UPCOMING -> {
            val dueLocalDate = resolveDueLocalDate(todo, zone) ?: return ""
            val dayOffset = ChronoUnit.DAYS.between(today, dueLocalDate)
            if (dayOffset == 1L) {
                "明天"
            } else {
                "${dueLocalDate.monthValue}/${dueLocalDate.dayOfMonth} ${QuickCreateDefaults.weekdayLabel(dueLocalDate.dayOfWeek)}"
            }
        }
    }

    private fun resolveDueLocalDate(todo: WidgetTodoInput, zone: ZoneId): LocalDate? = when {
        todo.dueIsAllDay && todo.dueDate != null -> todo.dueDate
        !todo.dueIsAllDay && todo.effectiveDueEpochMs != null ->
            Instant.ofEpochMilli(todo.effectiveDueEpochMs).atZone(zone).toLocalDate()
        else -> null
    }
}
