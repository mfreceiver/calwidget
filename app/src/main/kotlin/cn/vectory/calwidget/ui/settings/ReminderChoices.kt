package cn.vectory.calwidget.ui.settings

import cn.vectory.calwidget.core.model.ReminderSpec
import java.time.LocalTime

/** 「默认值」页提醒选项（docs/REQUIREMENTS.md §7）。`null` 表示不提醒。 */
data class TimedReminderChoice(val minutes: Int?, val label: String)

data class AllDayReminderChoice(val spec: ReminderSpec.AllDayAt?, val label: String)

object ReminderChoices {
    /** 定时提醒：不提醒 / 准时 / 提前 5、10、15（默认）、30、60 分钟。 */
    val TIMED: List<TimedReminderChoice> = listOf(
        TimedReminderChoice(null, "不提醒"),
        TimedReminderChoice(0, "准时"),
        TimedReminderChoice(5, "提前 5 分钟"),
        TimedReminderChoice(10, "提前 10 分钟"),
        TimedReminderChoice(15, "提前 15 分钟"),
        TimedReminderChoice(30, "提前 30 分钟"),
        TimedReminderChoice(60, "提前 60 分钟"),
    )

    /** 全天提醒：不提醒 / 当天 09:00 / 前一天 21:00。 */
    val ALL_DAY: List<AllDayReminderChoice> = listOf(
        AllDayReminderChoice(null, "不提醒"),
        AllDayReminderChoice(ReminderSpec.AllDayAt(0, LocalTime.of(9, 0)), "当天 09:00"),
        AllDayReminderChoice(ReminderSpec.AllDayAt(-1, LocalTime.of(21, 0)), "前一天 21:00"),
    )

    /** 列表外的自定义值也能显示。 */
    fun timedLabel(minutes: Int?): String =
        TIMED.firstOrNull { it.minutes == minutes }?.label ?: "提前 $minutes 分钟"

    fun allDayLabel(spec: ReminderSpec?): String {
        when (spec) {
            null -> return "不提醒"
            is ReminderSpec.BeforeStart -> return timedLabel(spec.minutes)
            is ReminderSpec.AllDayAt -> Unit
        }
        val preset = ALL_DAY.firstOrNull { it.spec == spec }?.label
        if (preset != null) return preset
        val text = "${spec.time.hour.toString().padStart(2, '0')}:${spec.time.minute.toString().padStart(2, '0')}"
        return when (spec.dayOffset) {
            0 -> "当天 $text"
            -1 -> "前一天 $text"
            else -> "${if (spec.dayOffset < 0) "前" else "后"}${kotlin.math.abs(spec.dayOffset)} 天 $text"
        }
    }
}
