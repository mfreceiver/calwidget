package cn.vectory.calwidget.data.settings

import cn.vectory.calwidget.core.model.Calendar
import cn.vectory.calwidget.core.model.TodoListResolution

/**
 * 待办清单选择的纯函数（第 3 轮契约 §3.1）：无 Android、Context 或 AppGraph 依赖。
 * 候选与解析复用 `core.model.TodoListPolicy`，这里只负责回退提示与「可见待办清单」读取过滤。
 */

/**
 * 回退提示：仅 [TodoListResolution.Fallback] 且原指定非空、并匹配到实际候选行时提示；
 * [TodoListResolution.Specified] / [TodoListResolution.None] 不提示。不自动写回默认值。
 */
fun todoFallbackMessage(resolution: TodoListResolution, candidates: List<Calendar>): String? {
    if (resolution !is TodoListResolution.Fallback) return null
    val requested = resolution.requestedId
    if (requested.isNullOrBlank()) return null
    val actual = candidates.firstOrNull { it.id == resolution.calendarId } ?: return null
    return "原默认清单不可用，已改用『${actual.displayName}』"
}

/**
 * 可见待办清单：仅当前账户、可见、待办通道开、未冻结；保留只读与旧任务，不以新建资格过滤读取。
 * 无账户返回空。顺序沿用输入（仓储已按 sortOrder 排列）。
 */
fun visibleTodoCalendars(accountId: String?, rows: List<Calendar>): List<Calendar> {
    if (accountId.isNullOrBlank()) return emptyList()
    return rows.filter { it.accountId == accountId && it.isVisible && it.todosEnabled && !it.remoteMissing }
}
