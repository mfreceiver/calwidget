package cn.vectory.calwidget.ui.editor

import android.os.Bundle
import androidx.core.os.bundleOf
import cn.vectory.calwidget.core.model.RecurrencePreset
import cn.vectory.calwidget.core.model.ReminderSpec
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId

/** 只包含表单值。仓库事件、可编辑日历和提交中的状态由编辑器重新加载。 */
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
    "allDayReminder" to when (val reminder = allDayReminder) {
        is ReminderSpec.AllDayAt -> bundleOf("offset" to reminder.dayOffset, "time" to reminder.time.toString())
        is ReminderSpec.BeforeStart -> bundleOf("minutes" to reminder.minutes)
        null -> null
    },
)

internal fun FullEditorUiState.restoreForm(form: Bundle): FullEditorUiState? = runCatching {
    fun text(key: String) = requireNotNull(form.getString(key))
    copy(
        title = text("title"),
        calendarId = form.getString("calendarId"),
        allDay = form.getBoolean("allDay"),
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
        reminderMinutes = form.getInt("reminderMinutes", -1).takeIf { it >= 0 },
        customMinutes = form.getInt("customMinutes"),
        customMinutesText = text("customMinutesText"),
        customReminderSelected = form.getBoolean("customReminderSelected"),
        allDayReminder = form.getBundle("allDayReminder")?.let { reminder ->
            if (reminder.containsKey("minutes")) ReminderSpec.BeforeStart(reminder.getInt("minutes"))
            else ReminderSpec.AllDayAt(reminder.getInt("offset"), LocalTime.parse(reminder.getString("time")))
        },
    )
}.getOrNull()
