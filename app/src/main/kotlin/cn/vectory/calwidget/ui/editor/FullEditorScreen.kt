package cn.vectory.calwidget.ui.editor

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DatePicker
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.ExposedDropdownMenuDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberDatePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import cn.vectory.calwidget.core.model.RecurrencePreset
import cn.vectory.calwidget.core.model.ReminderOptions
import cn.vectory.calwidget.core.model.ReminderSpec
import cn.vectory.calwidget.ui.common.EventText
import cn.vectory.calwidget.ui.quickcreate.TimeKeypadSheet
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId

/** 完整编辑器：新建（可接手快捷创建草稿）或编辑事件；重复规则预设、提醒、位置、备注；删除整个系列。 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun FullEditorScreen(
    eventId: String,
    date: String?,
    time: String?,
    calendarId: String?,
    onSaved: (eventId: String) -> Unit,
    onCancelled: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val vm: FullEditorViewModel = hiltViewModel()
    val state by vm.state.collectAsStateWithLifecycle()
    val saved by vm.saved.collectAsStateWithLifecycle()
    val zone = ZoneId.systemDefault()
    var keypadTarget by remember { mutableStateOf<String?>(null) }
    var keypadParser by remember { mutableStateOf<cn.vectory.calwidget.core.domain.QuickTimeInputParser?>(null) }
    fun openKeypad(target: String) {
        keypadTarget = target
        keypadParser = cn.vectory.calwidget.core.domain.QuickTimeInputParser(if (target == "start") state.startTime else state.endTime)
    }
    var datePickerFor by remember { mutableStateOf<String?>(null) }
    var calendarMenu by remember { mutableStateOf(false) }

    LaunchedEffect(saved) { if (saved) state.eventId?.let(onSaved) }
    LaunchedEffect(state.deleted) { if (state.deleted) onCancelled() }

    keypadParser?.let { parser ->
        TimeKeypadSheet(
            parser = parser,
            onChange = { keypadParser = it },
            onConfirm = { t -> if (keypadTarget == "start") vm.onStartTime(t) else vm.onEndTime(t); keypadParser = null; keypadTarget = null },
            onError = { },
            onDismiss = { keypadParser = null; keypadTarget = null },
        )
    }
    datePickerFor?.let { target ->
        val initial = (if (target == "start") state.startDate else if (target == "until") state.until else state.endDate)
            .atStartOfDay(ZoneId.of("UTC")).toInstant().toEpochMilli()
        val picker = rememberDatePickerState(initialSelectedDateMillis = initial)
        DatePickerDialog(
            onDismissRequest = { datePickerFor = null },
            confirmButton = {
                TextButton(onClick = {
                    picker.selectedDateMillis?.let { ms ->
                        val d = Instant.ofEpochMilli(ms).atZone(ZoneId.of("UTC")).toLocalDate()
                        when (target) { "start" -> vm.onStartDate(d); "until" -> vm.onUntil(d); else -> vm.onEndDate(d) }
                    }
                    datePickerFor = null
                }) { Text("确定") }
            },
            dismissButton = { TextButton(onClick = { datePickerFor = null }) { Text("取消") } },
        ) { DatePicker(state = picker) }
    }

    Column(modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(if (state.isNew) "新建日程" else "编辑日程", style = MaterialTheme.typography.titleLarge, modifier = Modifier.weight(1f))
            if (!state.isNew) TextButton(onClick = { vm.showDelete(true) }) { Text("删除", color = MaterialTheme.colorScheme.error) }
        }
        if (state.isRecurringMaster || state.isDetachedInstance) {
            Text(if (state.isDetachedInstance) "这是重复日程的单个实例；此处编辑将作用于整个系列" else "正在编辑整个重复系列", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        OutlinedTextField(value = state.title, onValueChange = vm::onTitleChange, label = { Text("标题（必填）") }, singleLine = true, modifier = Modifier.fillMaxWidth(), isError = state.error == "请输入标题")
        ExposedDropdownMenuBox(expanded = calendarMenu, onExpandedChange = { calendarMenu = it }, modifier = Modifier.fillMaxWidth()) {
            val current = state.calendars.firstOrNull { it.id == state.calendarId }
            OutlinedTextField(
                value = current?.displayName ?: "",
                onValueChange = {},
                readOnly = true,
                label = { Text("日历") },
                trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded = calendarMenu) },
                modifier = Modifier.menuAnchor().fillMaxWidth(),
            )
            ExposedDropdownMenu(expanded = calendarMenu, onDismissRequest = { calendarMenu = false }) {
                state.calendars.forEach { c ->
                    androidx.compose.material3.DropdownMenuItem(text = { Text(c.displayName) }, onClick = { vm.onCalendar(c.id); calendarMenu = false })
                }
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("全天", modifier = Modifier.weight(1f))
            Switch(checked = state.allDay, onCheckedChange = vm::onAllDayChange)
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("开始", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                AssistChip(onClick = { datePickerFor = "start" }, label = { Text(EventText.monthDayInYear(state.startDate, state.startDate)) })
                if (!state.allDay) AssistChip(onClick = { openKeypad("start") }, label = { Text(EventText.time(state.startTime)) })
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("结束", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                AssistChip(onClick = { datePickerFor = "end" }, label = { Text(EventText.monthDayInYear(state.endDate, state.startDate)) })
                if (!state.allDay) AssistChip(onClick = { openKeypad("end") }, label = { Text(EventText.time(state.endTime)) })
            }
        }
        HorizontalDivider()
        Text("重复", style = MaterialTheme.typography.titleSmall)
        FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            if (state.keepOriginalRrule) {
                AssistChip(onClick = { }, label = { Text("自定义（保留原规则）") }, leadingIcon = null)
                TextButton(onClick = { vm.onPreset(null) }) { Text("改为预设") }
            } else {
                listOf(null to "不重复", RecurrencePreset.Freq.DAILY to "每天", RecurrencePreset.Freq.WEEKLY to "每周", RecurrencePreset.Freq.MONTHLY to "每月", RecurrencePreset.Freq.YEARLY to "每年").forEach { (f, label) ->
                    FilterChip(selected = state.preset?.freq == f && (f != null || state.preset == null), onClick = { vm.onPreset(f) }, label = { Text(label) })
                }
            }
        }
        state.preset?.let { p ->
            if (p.freq == RecurrencePreset.Freq.WEEKLY) {
                FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    DayOfWeek.entries.forEach { d ->
                        FilterChip(selected = d in p.byDay, onClick = { vm.onWeeklyDay(d, d !in p.byDay) }, label = { Text(EventText.weekday(WeekdayAnchor.plusDays((d.value - 1).toLong()))) })
                    }
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("间隔", style = MaterialTheme.typography.bodyMedium)
                OutlinedButton(onClick = { vm.onInterval(p.interval - 1) }, enabled = p.interval > 1) { Text("−") }
                Text("${p.interval}", style = MaterialTheme.typography.titleMedium)
                OutlinedButton(onClick = { vm.onInterval(p.interval + 1) }, enabled = p.interval < 99) { Text("+") }
                Text(freqUnit(p.freq), style = MaterialTheme.typography.bodyMedium)
            }
            Text("结束", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                FilterChip(selected = state.end == RecurrenceEnd.NEVER, onClick = { vm.onEnd(RecurrenceEnd.NEVER) }, label = { Text("永不") })
                FilterChip(selected = state.end == RecurrenceEnd.COUNT, onClick = { vm.onEnd(RecurrenceEnd.COUNT) }, label = { Text("按次数") })
                FilterChip(selected = state.end == RecurrenceEnd.UNTIL, onClick = { vm.onEnd(RecurrenceEnd.UNTIL) }, label = { Text("截止日期") })
            }
            when (state.end) {
                RecurrenceEnd.COUNT -> OutlinedTextField(value = state.count.toString(), onValueChange = { vm.onCount(it.toIntOrNull() ?: 1) }, label = { Text("重复次数") }, singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), modifier = Modifier.width(160.dp))
                RecurrenceEnd.UNTIL -> AssistChip(onClick = { datePickerFor = "until" }, label = { Text("直到 " + EventText.monthDayInYear(state.until, state.startDate)) })
                RecurrenceEnd.NEVER -> Unit
            }
        }
        HorizontalDivider()
        Text("提醒", style = MaterialTheme.typography.titleSmall)
        if (state.allDay) {
            FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                FilterChip(selected = state.allDayReminder == null, onClick = { vm.onAllDayReminder(null) }, label = { Text("不提醒") })
                FilterChip(selected = state.allDayReminder == ReminderOptions.ALL_DAY_DEFAULT_CHOICES[0], onClick = { vm.onAllDayReminder(ReminderOptions.ALL_DAY_DEFAULT_CHOICES[0]) }, label = { Text("当天 09:00") })
                FilterChip(selected = state.allDayReminder == ReminderOptions.ALL_DAY_DEFAULT_CHOICES[1], onClick = { vm.onAllDayReminder(ReminderOptions.ALL_DAY_DEFAULT_CHOICES[1]) }, label = { Text("前一天 21:00") })
            }
        } else {
            FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                FilterChip(selected = state.reminderMinutes == null, onClick = { vm.onReminderMinutes(null) }, label = { Text("不提醒") })
                ReminderOptions.TIMED_CHOICES_MINUTES.forEach { m ->
                    FilterChip(selected = state.reminderMinutes == m, onClick = { vm.onReminderMinutes(m) }, label = { Text(if (m == 0) "准时" else "$m 分钟") })
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(selected = state.reminderMinutes != null && state.reminderMinutes !in ReminderOptions.TIMED_CHOICES_MINUTES, onClick = { vm.onCustomMinutes(state.customMinutes) }, label = { Text("自定义") })
                OutlinedTextField(value = state.customMinutes.toString(), onValueChange = { vm.onCustomMinutes(it.toIntOrNull() ?: 1) }, label = { Text("提前分钟数") }, singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), modifier = Modifier.width(160.dp))
            }
        }
        HorizontalDivider()
        OutlinedTextField(value = state.location, onValueChange = vm::onLocation, label = { Text("位置") }, singleLine = true, modifier = Modifier.fillMaxWidth())
        OutlinedTextField(value = state.description, onValueChange = vm::onDescription, label = { Text("备注") }, minLines = 3, modifier = Modifier.fillMaxWidth())
        state.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = onCancelled, modifier = Modifier.weight(1f)) { Text("取消") }
            Button(onClick = vm::save, enabled = state.canSave, modifier = Modifier.weight(1f).height(44.dp)) {
                if (state.saving) CircularProgressIndicator(Modifier.width(20.dp).height(20.dp), strokeWidth = 2.dp) else Text("保存")
            }
        }
        Spacer(Modifier.height(24.dp))
    }

    if (state.showDeleteDialog) {
        AlertDialog(
            onDismissRequest = { vm.showDelete(false) },
            title = { Text(if (state.isRecurringMaster || state.isDetachedInstance) "删除整个系列？" else "删除日程？") },
            text = { Text(if (state.isRecurringMaster || state.isDetachedInstance) "将删除该重复系列的所有实例。" else "此操作可在同步前通过冲突面板撤销。") },
            confirmButton = { TextButton(onClick = vm::deleteSeries) { Text("删除", color = MaterialTheme.colorScheme.error) } },
            dismissButton = { TextButton(onClick = { vm.showDelete(false) }) { Text("取消") } },
        )
    }
}

private fun freqUnit(freq: RecurrencePreset.Freq): String = when (freq) { RecurrencePreset.Freq.DAILY -> "天"; RecurrencePreset.Freq.WEEKLY -> "周"; RecurrencePreset.Freq.MONTHLY -> "月"; RecurrencePreset.Freq.YEARLY -> "年" }

/** 任意周一。 */
private val WeekdayAnchor: LocalDate = LocalDate.of(2024, 1, 1)
