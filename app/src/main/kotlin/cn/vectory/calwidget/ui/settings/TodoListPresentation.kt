package cn.vectory.calwidget.ui.settings

import cn.vectory.calwidget.core.model.Calendar
import cn.vectory.calwidget.core.sync.ListFailure
import cn.vectory.calwidget.core.sync.ListResult

/** 日历管理是否展示该行：VEVENT、三类兼容集合与保有日程通道的 UNKNOWN；排除独立待办、旧 VTODO、OTHER。 */
fun showInCalendarManagement(row: Calendar): Boolean = when (row.declaredComponents) {
    Calendar.DeclaredComponents.VEVENT,
    Calendar.DeclaredComponents.BOTH,
    Calendar.DeclaredComponents.VTODO_MIXED,
    Calendar.DeclaredComponents.ABSENT,
    -> true
    Calendar.DeclaredComponents.UNKNOWN -> row.eventsEnabled
    else -> false
}

/** 兼容判据仅 BOTH / VTODO_MIXED / ABSENT；ABSENT 与 UNKNOWN 不混同。 */
fun supportsTodoCompatibility(row: Calendar): Boolean = when (row.declaredComponents) {
    Calendar.DeclaredComponents.BOTH,
    Calendar.DeclaredComponents.VTODO_MIXED,
    Calendar.DeclaredComponents.ABSENT,
    -> true
    else -> false
}

/** 清单操作结果 → 中文提示：成功无提示，禁止展示原始异常、响应或地址。 */
fun listResultMessage(result: ListResult): String? = when (result) {
    is ListResult.Success -> null
    is ListResult.NeedsReview -> result.message
    is ListResult.CreateAbandoned -> "已放弃此次创建，服务器上的集合已保留"
    is ListResult.Failure -> when (result.reason) {
        ListFailure.NOT_EMPTY -> result.taskCount?.takeIf { it > 0 }?.let { result.reason.message.format(it) }
            ?: ListFailure.UNKNOWN_MEMBER.message
        else -> result.reason.message
    }
}
