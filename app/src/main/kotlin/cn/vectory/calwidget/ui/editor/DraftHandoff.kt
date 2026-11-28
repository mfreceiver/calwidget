package cn.vectory.calwidget.ui.editor

import cn.vectory.calwidget.core.model.EventDraft
import java.time.LocalDate
import java.time.LocalTime

/**
 * 快捷创建 → 完整编辑器的草稿交接（仅内存，进程内有效）。
 * 快捷创建页点击「完整模式」时写入 [pending]，随后导航到 [cn.vectory.calwidget.ui.navigation.Routes.editor]（eventId = new），
 * 完整编辑器启动时读取并清空。
 */
object DraftHandoff {
    data class Pending(
        /** 已含标题时的草稿；标题为空时为 null，由 [title] 单独携带。 */
        val draft: EventDraft?,
        val title: String,
        val calendarId: String?,
        val date: LocalDate?,
        val time: LocalTime?,
        val allDay: Boolean = false,
        /** 编辑器中的结束日期；全天使用包含最后一天的日期。 */
        val endDate: LocalDate? = null,
        val endTime: LocalTime? = null,
    )

    @Volatile
    var pending: Pending? = null

    fun put(
        draft: EventDraft?,
        title: String,
        calendarId: String?,
        date: LocalDate?,
        time: LocalTime?,
        allDay: Boolean = false,
        endDate: LocalDate? = null,
        endTime: LocalTime? = null,
    ) = put(Pending(draft, title, calendarId, date, time, allDay, endDate, endTime))

    fun put(value: Pending) {
        pending = value
    }

    fun take(): Pending? = pending.also { pending = null }
}
