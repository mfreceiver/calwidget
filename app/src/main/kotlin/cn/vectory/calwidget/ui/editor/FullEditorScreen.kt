package cn.vectory.calwidget.ui.editor

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.LocationOn
import androidx.compose.material.icons.automirrored.outlined.Notes
import androidx.compose.material.icons.outlined.Notifications
import androidx.compose.material.icons.outlined.Repeat
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DatePicker
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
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
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import cn.vectory.calwidget.core.domain.QuickTimeInputParser
import cn.vectory.calwidget.core.model.RecurrencePreset
import cn.vectory.calwidget.core.model.ReminderOptions
import cn.vectory.calwidget.core.model.ReminderSpec
import cn.vectory.calwidget.ui.common.EventText
import cn.vectory.calwidget.ui.quickcreate.EditorCalendarPicker
import cn.vectory.calwidget.ui.quickcreate.EditorTitleField
import cn.vectory.calwidget.ui.quickcreate.TimeKeypadSheet
import cn.vectory.calwidget.ui.theme.CalInsetDivider
import cn.vectory.calwidget.ui.theme.CalSectionCard
import cn.vectory.calwidget.ui.theme.CalWidgetColors
import java.time.DayOfWeek
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit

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
    val focus = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    var keypadTarget by remember { mutableStateOf<String?>(null) }
    var keypadParser by remember { mutableStateOf<QuickTimeInputParser?>(null) }
    fun openKeypad(target: String) {
        focus.clearFocus()
        keyboard?.hide()
        keypadTarget = target
        keypadParser = QuickTimeInputParser(if (target == "start") state.startTime else state.endTime)
    }
    var datePickerFor by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(saved) { saved?.let(onSaved) }
    LaunchedEffect(state.deleted) { if (state.deleted) onCancelled() }

    keypadParser?.let { parser ->
        TimeKeypadSheet(
            parser = parser,
            onChange = { keypadParser = it },
            onConfirm = {
                if (keypadTarget == "start") vm.onStartTime(it) else vm.onEndTime(it)
                keypadParser = null
                keypadTarget = null
            },
            onError = {},
            onDismiss = {
                keypadParser = null
                keypadTarget = null
            },
        )
    }
    datePickerFor?.let { target ->
        val initial = (if (target == "start") state.startDate else if (target == "until") state.until else state.endDate)
            .atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
        val picker = rememberDatePickerState(initialSelectedDateMillis = initial)
        DatePickerDialog(
            onDismissRequest = { datePickerFor = null },
            confirmButton = {
                TextButton(onClick = {
                    picker.selectedDateMillis?.let { ms ->
                        val d = Instant.ofEpochMilli(ms).atZone(ZoneOffset.UTC).toLocalDate()
                        when (target) { "start" -> vm.onStartDate(d); "until" -> vm.onUntil(d); else -> vm.onEndDate(d) }
                    }
                    datePickerFor = null
                }) { Text("确定") }
            },
            dismissButton = { TextButton(onClick = { datePickerFor = null }) { Text("取消") } },
        ) { DatePicker(state = picker) }
    }

    Scaffold(
        modifier = modifier,
        topBar = {
            TopAppBar(
                title = { Text(if (state.isNew) "新建日程" else "编辑日程") },
                navigationIcon = { IconButton(onClick = onCancelled) { Icon(Icons.Outlined.Close, contentDescription = "关闭") } },
                actions = {
                    if (!state.isNew) {
                        IconButton(onClick = { vm.showDelete(true) }, enabled = !state.saving && !state.deleting) {
                            Icon(Icons.Outlined.DeleteOutline, contentDescription = "删除日程", tint = MaterialTheme.colorScheme.error)
                        }
                    }
                    Button(
                        onClick = vm::save,
                        enabled = state.canSave,
                        shape = CircleShape,
                        modifier = Modifier.padding(end = 12.dp),
                    ) {
                        if (state.saving) CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp, color = MaterialTheme.colorScheme.onPrimary)
                        else Text("保存")
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.surface),
            )
        },
    ) { innerPadding ->
        if (state.loading) {
            Box(Modifier.fillMaxSize().padding(innerPadding), contentAlignment = Alignment.Center) {
                CircularProgressIndicator()
            }
        } else {
            Column(
                Modifier.fillMaxSize().padding(innerPadding).consumeWindowInsets(innerPadding).imePadding()
                    .verticalScroll(rememberScrollState()).padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                if (state.isRecurringMaster || state.isDetachedInstance) {
                    Text(
                        if (state.isDetachedInstance) "这是重复日程的单个实例，编辑将作用于整个系列" else "正在编辑整个重复系列",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                CalSectionCard {
                    EditorTitleField(state.title, vm::onTitleChange)
                    Column(Modifier.padding(start = 16.dp, end = 16.dp, bottom = 12.dp)) {
                        EditorCalendarPicker(state.calendars, state.calendars.firstOrNull { it.id == state.calendarId }, vm::onCalendar)
                    }
                }
                val sectionPadding = PaddingValues(16.dp)
                CalSectionCard(contentPadding = sectionPadding) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text("全天", modifier = Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                        Switch(
                            checked = state.allDay,
                            onCheckedChange = vm::onAllDayChange,
                            modifier = Modifier.semantics { contentDescription = "全天" },
                        )
                    }
                    EditorTimingRow(
                        "开始", EventText.monthDayInYear(state.startDate, LocalDate.now()),
                        if (state.allDay) null else EventText.time(state.startTime),
                        onDate = { datePickerFor = "start" }, onTime = { openKeypad("start") },
                    )
                    EditorTimingRow(
                        "结束", EventText.monthDayInYear(state.endDate, LocalDate.now()),
                        if (state.allDay) null else EventText.time(state.endTime),
                        onDate = { datePickerFor = "end" }, onTime = { openKeypad("end") },
                    )
                    Text(
                        if (state.timeValid) durationText(state) else "结束时间必须晚于开始时间",
                        color = if (state.timeValid) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.align(Alignment.End).padding(top = 6.dp),
                    )
                }
                CalSectionCard(contentPadding = sectionPadding) {
                    RepeatAndReminderFields(state, vm, onPickUntil = { datePickerFor = "until" })
                }
                CalSectionCard(contentPadding = sectionPadding) {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(
                            value = state.location,
                            onValueChange = vm::onLocation,
                            label = { Text("地点") },
                            leadingIcon = { Icon(Icons.Outlined.LocationOn, contentDescription = null) },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        OutlinedTextField(
                            value = state.description,
                            onValueChange = vm::onDescription,
                            label = { Text("备注") },
                            leadingIcon = { Icon(Icons.AutoMirrored.Outlined.Notes, contentDescription = null) },
                            minLines = 3,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
                state.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            }
        }
    }

    if (state.showDeleteDialog) {
        AlertDialog(
            onDismissRequest = { vm.showDelete(false) },
            title = { Text(if (state.isRecurringMaster || state.isDetachedInstance) "删除整个系列？" else "删除日程？") },
            text = { Text(if (state.isRecurringMaster || state.isDetachedInstance) "将删除该重复系列的所有实例。" else "此操作可在同步前通过冲突面板撤销。") },
            confirmButton = { TextButton(onClick = vm::deleteSeries, enabled = !state.deleting) { Text("删除", color = MaterialTheme.colorScheme.error) } },
            dismissButton = { TextButton(onClick = { vm.showDelete(false) }) { Text("取消") } },
        )
    }
}

@Composable
private fun EditorTimingRow(label: String, date: String, time: String?, onDate: () -> Unit, onTime: () -> Unit) {
    val buttonColors = ButtonDefaults.filledTonalButtonColors(
        containerColor = CalWidgetColors.controlContainer,
        contentColor = MaterialTheme.colorScheme.onSurface,
    )
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(label, modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
        FilledTonalButton(onClick = onDate, colors = buttonColors, modifier = Modifier.semantics { contentDescription = "${label}日期 $date" }) {
            Text(date)
        }
        if (time != null) {
            FilledTonalButton(onClick = onTime, colors = buttonColors, modifier = Modifier.semantics { contentDescription = "${label}时间 $time" }) {
                Text(time)
            }
        }
    }
}

private fun durationText(state: FullEditorUiState): String {
    if (state.allDay) return "共 ${ChronoUnit.DAYS.between(state.startDate, state.endDate) + 1} 天"
    val minutes = Duration.between(state.startInstant, state.endInstant).toMinutes()
    if (minutes < 1) return "少于 1 分钟"
    val hours = minutes / 60
    val remainder = minutes % 60
    return when {
        hours == 0L -> "共 $remainder 分钟"
        remainder == 0L -> "共 $hours 小时"
        else -> "共 $hours 小时 $remainder 分钟"
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun RepeatAndReminderFields(state: FullEditorUiState, vm: FullEditorViewModel, onPickUntil: () -> Unit) {
    EditorSectionHeading(Icons.Outlined.Repeat, "重复")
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
                    val weekday = EventText.weekday(WeekdayAnchor.plusDays((d.value - 1).toLong()))
                    FilterChip(
                        selected = d in p.byDay,
                        onClick = { vm.onWeeklyDay(d, d !in p.byDay) },
                        label = { Text(weekday.takeLast(1), modifier = Modifier.semantics { contentDescription = weekday }) },
                        shape = MaterialTheme.shapes.small,
                    )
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
            RecurrenceEnd.COUNT -> OutlinedTextField(
                value = state.countText,
                onValueChange = vm::onCountText,
                label = { Text("重复次数") },
                isError = !state.countValid,
                supportingText = if (state.countValid) null else { { Text("请输入 1–999 的次数") } },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                modifier = Modifier.width(160.dp),
            )
            RecurrenceEnd.UNTIL -> AssistChip(onClick = onPickUntil, label = { Text("直到 " + EventText.monthDayInYear(state.until, state.startDate)) })
            RecurrenceEnd.NEVER -> Unit
        }
    }
    CalInsetDivider(Modifier.padding(vertical = 12.dp))
    EditorSectionHeading(Icons.Outlined.Notifications, "提醒")
    if (state.allDay) {
        FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            FilterChip(selected = state.allDayReminder == null, onClick = { vm.onAllDayReminder(null) }, label = { Text("不提醒") })
            FilterChip(selected = state.allDayReminder == ReminderOptions.ALL_DAY_DEFAULT_CHOICES[0], onClick = { vm.onAllDayReminder(ReminderOptions.ALL_DAY_DEFAULT_CHOICES[0]) }, label = { Text("当天 09:00") })
            FilterChip(selected = state.allDayReminder == ReminderOptions.ALL_DAY_DEFAULT_CHOICES[1], onClick = { vm.onAllDayReminder(ReminderOptions.ALL_DAY_DEFAULT_CHOICES[1]) }, label = { Text("前一天 21:00") })
        }
    } else {
        FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            FilterChip(selected = !state.customReminderSelected && state.reminderMinutes == null, onClick = { vm.onReminderMinutes(null) }, label = { Text("不提醒") })
            ReminderOptions.TIMED_CHOICES_MINUTES.forEach { m ->
                FilterChip(selected = !state.customReminderSelected && state.reminderMinutes == m, onClick = { vm.onReminderMinutes(m) }, label = { Text(if (m == 0) "准时" else "$m 分钟") })
            }
            FilterChip(
                selected = state.customReminderSelected,
                onClick = vm::selectCustomReminder,
                label = { Text("自定义") },
            )
        }
        AnimatedVisibility(state.customReminderSelected) {
            OutlinedTextField(
                value = state.customMinutesText,
                onValueChange = vm::onCustomMinutes,
                label = { Text("提前分钟数") },
                isError = !state.customReminderValid,
                supportingText = if (state.customReminderValid) null else { { Text("请输入有效的分钟数") } },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                modifier = Modifier.width(160.dp),
            )
        }
    }
}

@Composable
private fun EditorSectionHeading(icon: ImageVector, label: String) {
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        Icon(icon, contentDescription = null, modifier = Modifier.size(20.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(label, style = MaterialTheme.typography.titleMedium)
    }
}

private fun freqUnit(freq: RecurrencePreset.Freq): String = when (freq) { RecurrencePreset.Freq.DAILY -> "天"; RecurrencePreset.Freq.WEEKLY -> "周"; RecurrencePreset.Freq.MONTHLY -> "月"; RecurrencePreset.Freq.YEARLY -> "年" }

/** 任意周一。 */
private val WeekdayAnchor: LocalDate = LocalDate.of(2024, 1, 1)
