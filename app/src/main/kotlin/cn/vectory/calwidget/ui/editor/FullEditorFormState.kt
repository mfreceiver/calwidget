package cn.vectory.calwidget.ui.editor

import android.os.Bundle
import androidx.core.os.bundleOf
import cn.vectory.calwidget.core.model.RecurrencePreset
import cn.vectory.calwidget.core.model.ReminderSpec
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId

/** 只包含表单值（含「保持原提醒」意图）。仓库事件、可编辑日历和提交中的状态由编辑器重新加载。 */
internal fun FullEditorUiState.toFormBundle(): Bundle = bundleOf(
    "title" to title, "calendarId" to calendarId, "allDay" to allDay,
    "startDate" to startDate.toString(), "startTime" to startTime.toString(),
    "endDate" to endDate.toString(), "endTime" to endTime.toString(), "zoneId" to zoneId.id,
    "location" to location, "description" to description,
    "freq" to preset?.freq?.name, "interval" to preset?.interval,
    "byDay" to preset?.byDay?.map { it.value }?.toIntArray(),
    "keepOriginalRrule" to keepOriginalRrule,
    "end" to end.name, "count" to count, "countText" to countText, "until" to until.toString(),
    "reminderMinutes" to reminderMinutes, "customMinutes" to customMinutes,
    "customMinutesText" to customMinutesText, "customReminderSelected" to customReminderSelected,
    "preserveOriginalReminders" to preserveOriginalReminders, "originalAlarmCount" to originalAlarmCount,
    "allDayReminder" to when (val reminder = allDayReminder) {
        is ReminderSpec.AllDayAt -> bundleOf("offset" to reminder.dayOffset, "time" to reminder.time.toString())
        is ReminderSpec.BeforeStart -> bundleOf("minutes" to reminder.minutes)
        null -> null
    },
)

/**
 * 旧版应用（表单里还没有「保留原提醒」键）打开同一事件时写进表单的提醒回显值，按旧版 `loadExisting` 的口径复现：
 * 定时事件取索引的 [reminderMinutes]（多条 / 绝对提醒不置空，开始后触发为负数），不在预设内时选中自定义；
 * 全天事件只取首条 DISPLAY 提醒折算的 [allDayReminder]。只用来判定「旧版表单的提醒控件是否被用户改动过」。
 */
internal data class LegacyEditorReminderBaseline(
    val allDay: Boolean,
    val reminderMinutes: Int?,
    val customReminderSelected: Boolean,
    val customMinutes: Int,
    val allDayReminder: ReminderSpec?,
)

internal fun FullEditorUiState.restoreForm(form: Bundle, legacyBaseline: LegacyEditorReminderBaseline? = null): FullEditorUiState? = runCatching {
    fun text(key: String) = requireNotNull(form.getString(key))
    val restoredAllDay = form.getBoolean("allDay")
    // 旧版本表单可能写入负数（开始后触发的提醒被索引成 -60）：原值留给旧版基准比较，不能映射成「提前 N 分钟」
    val storedReminderMinutes = if (form.containsKey("reminderMinutes")) {
        form.getInt("reminderMinutes", Int.MIN_VALUE).takeIf { it != Int.MIN_VALUE }
    } else {
        null
    }
    val restoredReminderMinutes = storedReminderMinutes?.takeIf { it >= 0 }
    val restoredCustomSelected = form.getBoolean("customReminderSelected")
    val restoredAllDayReminder = form.getBundle("allDayReminder")?.let { reminder ->
        if (reminder.containsKey("minutes")) ReminderSpec.BeforeStart(reminder.getInt("minutes"))
        else ReminderSpec.AllDayAt(reminder.getInt("offset"), LocalTime.parse(reminder.getString("time")))
    }
    val restoredCustomMinutes = form.getInt("customMinutes")
    val restoredCustomMinutesText = text("customMinutesText")
    val hasPreserveKey = form.containsKey("preserveOriginalReminders")
    // 旧版本 Bundle 没有这两个键：不能直接把「保留原提醒」覆盖成 false。
    // 表单由旧版写出，恢复出的全天语义与提醒控件只按旧版基准判定：相对旧版基准未改动 ⇒ 用户没有改过提醒，继承本状态的意图、
    // 条数与规范回显值（旧版写入的 15 / -60 / 首条全天提醒不代表用户选择）；与旧版基准不一致 ⇒ 视为用户显式选择，采纳表单值并放弃保留
    // （旧版对多条 / 绝对提醒不置空 reminderMinutes，表单里的「不提醒」(null) 必然是显式选择，不能因恰好等于本状态的初始值而被误判为未改动）。
    val inherited = if (hasPreserveKey) null else inheritPreserveIntent(restoredAllDay, storedReminderMinutes, restoredCustomSelected, restoredCustomMinutes, restoredAllDayReminder, legacyBaseline)
    copy(
        title = text("title"),
        calendarId = form.getString("calendarId"),
        allDay = restoredAllDay,
        startDate = LocalDate.parse(text("startDate")),
        startTime = LocalTime.parse(text("startTime")),
        endDate = LocalDate.parse(text("endDate")),
        endTime = LocalTime.parse(text("endTime")),
        zoneId = ZoneId.of(text("zoneId")),
        location = text("location"),
        description = text("description"),
        preset = form.getString("freq")?.let {
            RecurrencePreset(
                freq = RecurrencePreset.Freq.valueOf(it),
                interval = form.getInt("interval"),
                byDay = requireNotNull(form.getIntArray("byDay")).map(DayOfWeek::of),
            )
        },
        keepOriginalRrule = form.getBoolean("keepOriginalRrule"),
        end = RecurrenceEnd.valueOf(text("end")),
        count = form.getInt("count"),
        countText = text("countText"),
        until = LocalDate.parse(text("until")),
        // 旧版表单且控件未改动（inherited 非空）：回显字段一律重置为本状态的规范值；否则采纳表单值
        reminderMinutes = if (inherited != null) reminderMinutes else restoredReminderMinutes,
        customMinutes = if (inherited != null) customMinutes else restoredCustomMinutes,
        customMinutesText = if (inherited != null) customMinutesText else restoredCustomMinutesText,
        customReminderSelected = if (inherited != null) customReminderSelected else restoredCustomSelected,
        // 「保持原提醒」意图随表单恢复；旧版本 Bundle 缺键时：控件未改动 ⇒ 继承本状态；已改动 ⇒ 视为显式选择，不保留
        preserveOriginalReminders = when {
            hasPreserveKey -> form.getBoolean("preserveOriginalReminders", false)
            inherited != null -> preserveOriginalReminders
            else -> false
        },
        originalAlarmCount = if (hasPreserveKey) form.getInt("originalAlarmCount", 0) else originalAlarmCount,
        allDayReminder = if (inherited != null) allDayReminder else restoredAllDayReminder,
    )
}.getOrNull()

/**
 * 旧版本表单（无「保留原提醒」键）恢复时的意图判定。传入 [legacyBaseline]（旧版应用读取同一事件写出的回显值）时**只按旧版基准**
 * 判定：恢复出的全天语义与提醒控件值（提醒选项 / 是否自定义 / 自定义分钟 / 全天提醒）与旧版基准一致 ⇒ 用户没有改过提醒，原样返回
 * 本状态（含 [preserveOriginalReminders]、[originalAlarmCount] 与规范回显值）；与旧版基准不一致 ⇒ 视为用户显式选择，返回 null
 * （调用方采纳表单值并放弃保留）。不能再与 `this` 的初始值比对：旧版对多条 / 绝对提醒不置空 `reminderMinutes`，用户在旧版
 * 显式选「不提醒」写出的 null 恰好等于本状态的初始值，若按 `||` 同时匹配两个基准，显式选择会被误判为「未改提醒」而继承保留意图
 * （「15 → 不提醒」误继承）。未传入 [legacyBaseline] 时按本状态的初始值判定。
 */
internal fun FullEditorUiState.inheritPreserveIntent(
    allDay: Boolean,
    reminderMinutes: Int?,
    customReminderSelected: Boolean,
    customMinutes: Int,
    allDayReminder: ReminderSpec?,
    legacyBaseline: LegacyEditorReminderBaseline? = null,
): FullEditorUiState? {
    fun untouchedWith(baseAllDay: Boolean, baseReminderMinutes: Int?, baseCustomSelected: Boolean, baseCustomMinutes: Int, baseAllDayReminder: ReminderSpec?) =
        allDay == baseAllDay &&
            reminderMinutes == baseReminderMinutes &&
            customReminderSelected == baseCustomSelected &&
            // 自定义未选中时不比较自定义分钟数：旧版对多条 / 绝对提醒不选中自定义，却仍把默认值写进表单
            (!customReminderSelected || customMinutes == baseCustomMinutes) &&
            allDayReminder == baseAllDayReminder
    val untouched = if (legacyBaseline != null) {
        untouchedWith(legacyBaseline.allDay, legacyBaseline.reminderMinutes, legacyBaseline.customReminderSelected, legacyBaseline.customMinutes, legacyBaseline.allDayReminder)
    } else {
        untouchedWith(this.allDay, this.reminderMinutes, this.customReminderSelected, this.customMinutes, this.allDayReminder)
    }
    return if (untouched) this else null
}
