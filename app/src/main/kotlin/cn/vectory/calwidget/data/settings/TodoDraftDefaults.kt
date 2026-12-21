package cn.vectory.calwidget.data.settings

import cn.vectory.calwidget.core.ical.VTodoReminder
import cn.vectory.calwidget.core.ical.VTodoTime
import cn.vectory.calwidget.core.model.AppSettings
import cn.vectory.calwidget.core.model.Calendar
import cn.vectory.calwidget.core.model.TodoCreationDefaults
import cn.vectory.calwidget.core.model.TodoDefaultReminder
import cn.vectory.calwidget.core.model.TodoDraftDue
import cn.vectory.calwidget.core.model.TodoDraftReminder
import cn.vectory.calwidget.core.model.TodoListPolicy
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime

/**
 * 新建待办草稿默认值（第 3 轮契约 §3.2）：纯函数，无 Compose / Context / AppGraph 依赖。
 * 两个新建入口必须使用同一个固定 `now`（设备 ZoneId），默认全天。
 */
fun newTodoDefaults(
    settings: AppSettings,
    accountId: String,
    rows: List<Calendar>,
    now: ZonedDateTime,
    allDay: Boolean,
): TodoCreationDefaults {
    val candidates = TodoListPolicy.candidates(settings, accountId, rows)
    return TodoListPolicy.prefill(settings, candidates, now, allDay)
}

/** 将编辑草稿的截止日期时间映射为 VTODO 时间；`time == null` 表示全天。 */
fun TodoDraftDue.toVTodoTime(zone: ZoneId): VTodoTime =
    time?.let { VTodoTime.InstantTime(date.atTime(it).atZone(zone).toInstant(), tzid = zone.id) }
        ?: VTodoTime.AllDay(date)

/** 将草稿提醒意图映射为 VTODO 提醒。 */
fun TodoDraftReminder.toVTodoReminder(): VTodoReminder = when (this) {
    TodoDraftReminder.ALL_DAY_0900 -> VTodoReminder.AllDayAt(0, LocalTime.of(9, 0))
    TodoDraftReminder.BEFORE_DUE_0 -> VTodoReminder.BeforeDue(0)
}

/**
 * 新建待办提醒派生：
 * - 无截止日期一律为空（零 VALARM）；
 * - 未覆盖（[overridden] 为 false）按初始化时 preset：NONE 空，AT_DUE 取 0；
 * - 覆盖后 null 是明确取消（空），非空合法分钟按 due.time 是否为空映射全天 09:00 / 精确前 N 分钟。
 */
fun newTodoReminders(
    due: TodoDraftDue?,
    preset: TodoDefaultReminder,
    overridden: Boolean,
    minutesBeforeDue: Int?,
): List<VTodoReminder> {
    if (due == null) return emptyList()
    if (!overridden) {
        return when (preset) {
            TodoDefaultReminder.NONE -> emptyList()
            TodoDefaultReminder.AT_DUE -> listOf(
                if (due.time == null) {
                    TodoDraftReminder.ALL_DAY_0900.toVTodoReminder()
                } else {
                    TodoDraftReminder.BEFORE_DUE_0.toVTodoReminder()
                },
            )
        }
    }
    val minutes = minutesBeforeDue ?: return emptyList()
    return if (due.time == null && minutes == 0) {
        listOf(TodoDraftReminder.ALL_DAY_0900.toVTodoReminder())
    } else {
        listOf(VTodoReminder.BeforeDue(minutes))
    }
}
