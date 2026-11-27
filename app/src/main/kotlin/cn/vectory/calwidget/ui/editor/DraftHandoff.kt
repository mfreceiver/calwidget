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
    )

    @Volatile
    var pending: Pending? = null

    fun put(draft: EventDraft?, title: String, calendarId: String?, date: LocalDate?, time: LocalTime?) {
        pending = Pending(draft, title, calendarId, date, time)
    }

    fun take(): Pending? = pending.also { pending = null }
}
