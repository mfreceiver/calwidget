package cn.vectory.calwidget.ui.editor

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Notes
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.LocationOn
import androidx.compose.material.icons.outlined.Notifications
import androidx.compose.material.icons.outlined.Repeat
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DatePicker
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.rememberDatePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import cn.vectory.calwidget.core.domain.QuickTimeInputParser
import cn.vectory.calwidget.core.model.RecurrencePreset
import cn.vectory.calwidget.core.model.ReminderOptions
import cn.vectory.calwidget.core.model.ReminderSpec
import cn.vectory.calwidget.ui.common.CalendarColors
import cn.vectory.calwidget.ui.common.EventText
import cn.vectory.calwidget.ui.quickcreate.EditorTitleField
import cn.vectory.calwidget.ui.quickcreate.TimeKeypadSheet
import cn.vectory.calwidget.ui.settings.ReminderChoices
import cn.vectory.calwidget.ui.theme.CalInsetDivider
import cn.vectory.calwidget.ui.theme.CalSectionCard
import cn.vectory.calwidget.ui.theme.CalWidgetColors
import java.time.DayOfWeek
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit

/** 完整编辑器：新建（可接手快捷创建草稿）或编辑事件；单行展开式日历/重复/提醒 + 无边框地点/备注；删除整个系列。 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun FullEditorScreen(
    handoff: DraftHandoff.Pending?,
    onSaved: (eventId: String) -> Unit,
    onCancelled: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val vm: FullEditorViewModel = hiltViewModel()
    val state by vm.state.collectAsStateWithLifecycle()
    val exit = cn.vectory.calwidget.ui.editor.editorExit(vm.isDirty(state), state.saving || state.deleting, onCancelled)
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

    LaunchedEffect(vm) { vm.initialize(handoff) }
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
                        when (target) {
                            "start" -> vm.onStartDate(d)
                            "until" -> vm.onUntil(d)
                            else -> vm.onEndDate(d)
                        }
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
                navigationIcon = { IconButton(onClick = exit) { Icon(Icons.Outlined.Close, contentDescription = "关闭") } },
                actions = {
                    if (state.canDelete) {
                        IconButton(onClick = { vm.showDelete(true) }, enabled = !state.saving && !state.deleting) {
                            Icon(Icons.Outlined.DeleteOutline, contentDescription = "删除日程", tint = MaterialTheme.colorScheme.error)
                        }
                    }
                    if (!state.eventMissing) FilledIconButton(
                        onClick = vm::save,
                        enabled = state.canSave,
                        modifier = Modifier.padding(end = 8.dp),
                    ) {
                        if (state.saving) {
                            CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp, color = MaterialTheme.colorScheme.onPrimary)
                        } else {
                            Icon(Icons.Outlined.Check, contentDescription = "保存")
                        }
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
        } else if (state.eventMissing) {
            Box(Modifier.fillMaxSize().padding(innerPadding), contentAlignment = Alignment.Center) {
                Text("日程不存在")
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
                CalSectionCard(contentPadding = PaddingValues(vertical = 2.dp)) {
                    EditorTitleField(state.title, vm::onTitleChange, Modifier.fillMaxWidth())
                }
                CalSectionCard(contentPadding = PaddingValues(16.dp)) {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            Text("全天", modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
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
                            modifier = Modifier.align(Alignment.End),
                        )
                    }
                }
                CalSectionCard(contentPadding = PaddingValues(vertical = 4.dp)) {
                    CalendarRow(state, vm)
                    CalInsetDivider(Modifier.padding(start = 56.dp, end = 16.dp))
                    RepeatRow(state, vm, onPickUntil = { datePickerFor = "until" })
                    CalInsetDivider(Modifier.padding(start = 56.dp, end = 16.dp))
                    ReminderRow(state, vm)
                }
                CalSectionCard(contentPadding = PaddingValues(vertical = 4.dp)) {
                    Row(
                        Modifier.fillMaxWidth().heightIn(min = 52.dp).padding(horizontal = 16.dp, vertical = 14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Box(Modifier.size(24.dp), contentAlignment = Alignment.Center) {
                            Icon(
                                Icons.Outlined.LocationOn,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(20.dp),
                            )
                        }
                        Spacer(Modifier.width(16.dp))
                        BorderlessInputField(
                            value = state.location,
                            onValueChange = vm::onLocation,
                            placeholder = "添加地点",
                            singleLine = true,
                            modifier = Modifier.weight(1f).semantics { contentDescription = "地点" },
                        )
                    }
                    CalInsetDivider(Modifier.padding(start = 56.dp, end = 16.dp))
                    Row(
                        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp),
                        verticalAlignment = Alignment.Top,
                    ) {
                        Box(Modifier.size(24.dp).padding(top = 1.dp), contentAlignment = Alignment.TopCenter) {
                            Icon(
                                Icons.AutoMirrored.Outlined.Notes,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(20.dp),
                            )
                        }
                        Spacer(Modifier.width(16.dp))
                        BorderlessInputField(
                            value = state.description,
                            onValueChange = vm::onDescription,
                            placeholder = "添加备注",
                            singleLine = false,
                            minLines = 3,
                            modifier = Modifier.weight(1f).heightIn(min = 88.dp).semantics { contentDescription = "备注" },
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
private fun CalendarRow(state: FullEditorUiState, vm: FullEditorViewModel) {
    var expanded by remember { mutableStateOf(false) }
    val selected = state.calendars.firstOrNull { it.id == state.calendarId }
    EditorSelectorRow(
        leading = {
            Box(
                Modifier.size(14.dp).clip(CircleShape).background(CalendarColors.parse(selected?.effectiveColor)),
            )
        },
        label = "日历",
        value = selected?.displayName ?: "无可用日历",
        valueColor = if (state.calendars.isEmpty()) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
        enabled = state.calendars.isNotEmpty(),
        expanded = expanded,
        onExpandedChange = { expanded = it },
    ) {
        state.calendars.forEach { cal ->
            val isSelected = cal.id == state.calendarId
            DropdownMenuItem(
                text = { Text(cal.displayName, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                leadingIcon = {
                    Box(Modifier.size(12.dp).clip(CircleShape).background(CalendarColors.parse(cal.effectiveColor)))
                },
                trailingIcon = if (isSelected) {
                    { Icon(Icons.Outlined.Check, contentDescription = null, modifier = Modifier.size(18.dp)) }
                } else null,
                onClick = {
                    vm.onCalendar(cal.id)
                    expanded = false
                },
            )
        }
    }
}

@Composable
private fun RepeatRow(state: FullEditorUiState, vm: FullEditorViewModel, onPickUntil: () -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    val summary = when {
        state.keepOriginalRrule -> "自定义（保留原规则）"
        state.preset == null -> "不重复"
        state.preset.interval > 1 -> "每 ${state.preset.interval} ${freqUnit(state.preset.freq)}"
        else -> freqLabel(state.preset.freq)
    }
    EditorSelectorRow(
        leading = {
            Icon(
                Icons.Outlined.Repeat,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(20.dp),
            )
        },
        label = "重复",
        value = summary,
        expanded = expanded,
        onExpandedChange = { expanded = it },
    ) {
        REPEAT_PRESETS.forEach { (freq, label) ->
            val isSelected = !state.keepOriginalRrule && state.preset?.freq == freq && (freq != null || state.preset == null)
            DropdownMenuItem(
                text = { Text(label) },
                trailingIcon = if (isSelected) {
                    { Icon(Icons.Outlined.Check, contentDescription = null, modifier = Modifier.size(18.dp)) }
                } else null,
                onClick = {
                    vm.onPreset(freq)
                    expanded = false
                },
            )
        }
    }
    AnimatedVisibility(visible = state.preset != null) {
        val preset = state.preset ?: return@AnimatedVisibility
        Column(
            Modifier.fillMaxWidth().padding(start = 56.dp, end = 16.dp, bottom = 12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            if (preset.freq == RecurrencePreset.Freq.WEEKLY) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    DayOfWeek.entries.forEach { day ->
                        val weekday = EventText.weekday(WeekdayAnchor.plusDays((day.value - 1).toLong()))
                        val checked = day in preset.byDay
                        Surface(
                            onClick = { vm.onWeeklyDay(day, !checked) },
                            shape = CircleShape,
                            color = if (checked) MaterialTheme.colorScheme.primaryContainer else CalWidgetColors.controlContainer,
                            contentColor = if (checked) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(32.dp).semantics {
                                contentDescription = weekday
                                selected = checked
                            },
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Text(
                                    weekday.takeLast(1),
                                    style = MaterialTheme.typography.labelMedium,
                                    fontWeight = if (checked) FontWeight.SemiBold else FontWeight.Normal,
                                )
                            }
                        }
                    }
                }
            }
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("间隔", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.weight(1f))
                StepperButton("−", enabled = preset.interval > 1, onClick = { vm.onInterval(preset.interval - 1) })
                Text("${preset.interval} ${freqUnit(preset.freq)}", style = MaterialTheme.typography.bodyMedium)
                StepperButton("+", enabled = preset.interval < 99, onClick = { vm.onInterval(preset.interval + 1) })
            }
            var endExpanded by remember { mutableStateOf(false) }
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("结束", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.weight(1f))
                Box {
                    Surface(
                        onClick = { endExpanded = true },
                        shape = MaterialTheme.shapes.small,
                        color = CalWidgetColors.controlContainer,
                    ) {
                        Row(Modifier.padding(horizontal = 10.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                            Text(endLabel(state.end), style = MaterialTheme.typography.labelLarge)
                            Icon(Icons.Filled.ArrowDropDown, contentDescription = null, modifier = Modifier.size(18.dp))
                        }
                    }
                    DropdownMenu(expanded = endExpanded, onDismissRequest = { endExpanded = false }) {
                        RecurrenceEnd.entries.forEach { option ->
                            DropdownMenuItem(
                                text = { Text(endLabel(option)) },
                                trailingIcon = if (option == state.end) {
                                    { Icon(Icons.Outlined.Check, contentDescription = null, modifier = Modifier.size(18.dp)) }
                                } else null,
                                onClick = {
                                    vm.onEnd(option)
                                    endExpanded = false
                                },
                            )
                        }
                    }
                }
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
                RecurrenceEnd.UNTIL -> AssistChip(
                    onClick = onPickUntil,
                    label = { Text("直到 " + EventText.monthDayInYear(state.until, state.startDate)) },
                )
                RecurrenceEnd.NEVER -> Unit
            }
        }
    }
}

@Composable
private fun ReminderRow(state: FullEditorUiState, vm: FullEditorViewModel) {
    var expanded by remember { mutableStateOf(false) }
    // 「保留原提醒」：既有 VALARM 原样写回；此时任何单项都不代表实际提醒，下拉框不显示勾选，用户点选任意项即切到明确选择
    val keepOriginal = state.keepsOriginalReminders
    val summary = if (keepOriginal) {
        "保留原提醒（${state.originalAlarmCount} 个）"
    } else if (state.allDay) {
        ReminderChoices.allDayLabel(state.allDayReminder)
    } else if (state.customReminderSelected) {
        state.customMinutesText.toIntOrNull()?.let { "自定义（$it 分钟）" } ?: "自定义"
    } else {
        when (val m = state.reminderMinutes) {
            null -> "不提醒"
            0 -> "准时"
            else -> "提前 $m 分钟"
        }
    }
    EditorSelectorRow(
        leading = {
            Icon(
                Icons.Outlined.Notifications,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(20.dp),
            )
        },
        label = "提醒",
        value = summary,
        expanded = expanded,
        onExpandedChange = { expanded = it },
    ) {
        if (state.allDay) {
            ReminderChoices.ALL_DAY.forEach { choice ->
                val isSelected = !keepOriginal && state.allDayReminder == choice.spec
                DropdownMenuItem(
                    text = { Text(choice.label) },
                    trailingIcon = if (isSelected) {
                        { Icon(Icons.Outlined.Check, contentDescription = null, modifier = Modifier.size(18.dp)) }
                    } else null,
                    onClick = {
                        vm.onAllDayReminder(choice.spec)
                        expanded = false
                    },
                )
            }
            val currentAllDay = state.allDayReminder
            if (currentAllDay != null && ReminderChoices.ALL_DAY.none { it.spec == currentAllDay }) {
                DropdownMenuItem(
                    text = { Text(ReminderChoices.allDayLabel(currentAllDay)) },
                    trailingIcon = if (!keepOriginal) {
                        { Icon(Icons.Outlined.Check, contentDescription = null, modifier = Modifier.size(18.dp)) }
                    } else null,
                    onClick = {
                        vm.onAllDayReminder(currentAllDay)
                        expanded = false
                    },
                )
            }
        } else {
            DropdownMenuItem(
                text = { Text("不提醒") },
                trailingIcon = if (!keepOriginal && !state.customReminderSelected && state.reminderMinutes == null) {
                    { Icon(Icons.Outlined.Check, contentDescription = null, modifier = Modifier.size(18.dp)) }
                } else null,
                onClick = {
                    vm.onReminderMinutes(null)
                    expanded = false
                },
            )
            ReminderOptions.TIMED_CHOICES_MINUTES.forEach { m ->
                val isSelected = !keepOriginal && !state.customReminderSelected && state.reminderMinutes == m
                DropdownMenuItem(
                    text = { Text(if (m == 0) "准时" else "提前 $m 分钟") },
                    trailingIcon = if (isSelected) {
                        { Icon(Icons.Outlined.Check, contentDescription = null, modifier = Modifier.size(18.dp)) }
                    } else null,
                    onClick = {
                        vm.onReminderMinutes(m)
                        expanded = false
                    },
                )
            }
            DropdownMenuItem(
                text = { Text("自定义…") },
                trailingIcon = if (!keepOriginal && state.customReminderSelected) {
                    { Icon(Icons.Outlined.Check, contentDescription = null, modifier = Modifier.size(18.dp)) }
                } else null,
                onClick = {
                    vm.selectCustomReminder()
                    expanded = false
                },
            )
        }
    }
    AnimatedVisibility(!keepOriginal && !state.allDay && state.customReminderSelected) {
        Box(Modifier.fillMaxWidth().padding(start = 56.dp, end = 16.dp, bottom = 12.dp)) {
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
private fun EditorSelectorRow(
    leading: @Composable () -> Unit,
    label: String,
    value: String,
    expanded: Boolean,
    onExpandedChange: (Boolean) -> Unit,
    valueColor: Color = MaterialTheme.colorScheme.onSurfaceVariant,
    enabled: Boolean = true,
    menuContent: @Composable ColumnScope.() -> Unit,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .then(if (enabled) Modifier.clickable(role = Role.Button) { onExpandedChange(true) } else Modifier)
            .heightIn(min = 52.dp)
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(24.dp), contentAlignment = Alignment.Center) { leading() }
        Spacer(Modifier.width(16.dp))
        Text(label, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
        Box {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    value,
                    style = MaterialTheme.typography.bodyMedium,
                    color = valueColor,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.widthIn(max = 180.dp),
                )
                if (enabled) {
                    Icon(
                        Icons.Filled.ArrowDropDown,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(20.dp),
                    )
                }
            }
            DropdownMenu(expanded = expanded, onDismissRequest = { onExpandedChange(false) }, content = menuContent)
        }
    }
}

@Composable
private fun StepperButton(text: String, enabled: Boolean, onClick: () -> Unit) {
    Surface(
        onClick = onClick,
        enabled = enabled,
        shape = CircleShape,
        color = if (enabled) CalWidgetColors.controlContainer else CalWidgetColors.controlContainer.copy(alpha = 0.4f),
        contentColor = MaterialTheme.colorScheme.onSurface.copy(alpha = if (enabled) 1f else 0.38f),
        modifier = Modifier.size(28.dp),
    ) {
        Box(contentAlignment = Alignment.Center) {
            Text(text, style = MaterialTheme.typography.titleSmall)
        }
    }
}

@Composable
private fun BorderlessInputField(
    value: String,
    onValueChange: (String) -> Unit,
    placeholder: String,
    modifier: Modifier = Modifier,
    singleLine: Boolean = false,
    minLines: Int = 1,
) {
    val textStyle = MaterialTheme.typography.bodyLarge.copy(color = MaterialTheme.colorScheme.onSurface)
    BasicTextField(
        value = value,
        onValueChange = onValueChange,
        textStyle = textStyle,
        singleLine = singleLine,
        minLines = minLines,
        cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
        modifier = modifier,
        decorationBox = { innerTextField ->
            if (value.isEmpty()) {
                Text(
                    placeholder,
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
                )
            }
            innerTextField()
        },
    )
}

@Composable
private fun EditorTimingRow(label: String, date: String, time: String?, onDate: () -> Unit, onTime: () -> Unit) {
    val buttonColors = ButtonDefaults.filledTonalButtonColors(
        containerColor = CalWidgetColors.controlContainer,
        contentColor = MaterialTheme.colorScheme.onSurface,
    )
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(label, modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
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

private val REPEAT_PRESETS: List<Pair<RecurrencePreset.Freq?, String>> = listOf(
    null to "不重复",
    RecurrencePreset.Freq.DAILY to "每天",
    RecurrencePreset.Freq.WEEKLY to "每周",
    RecurrencePreset.Freq.MONTHLY to "每月",
    RecurrencePreset.Freq.YEARLY to "每年",
)

private fun freqLabel(freq: RecurrencePreset.Freq): String = when (freq) {
    RecurrencePreset.Freq.DAILY -> "每天"
    RecurrencePreset.Freq.WEEKLY -> "每周"
    RecurrencePreset.Freq.MONTHLY -> "每月"
    RecurrencePreset.Freq.YEARLY -> "每年"
}

private fun freqUnit(freq: RecurrencePreset.Freq): String = when (freq) {
    RecurrencePreset.Freq.DAILY -> "天"
    RecurrencePreset.Freq.WEEKLY -> "周"
    RecurrencePreset.Freq.MONTHLY -> "月"
    RecurrencePreset.Freq.YEARLY -> "年"
}

private fun endLabel(end: RecurrenceEnd): String = when (end) {
    RecurrenceEnd.NEVER -> "永不"
    RecurrenceEnd.COUNT -> "按次数"
    RecurrenceEnd.UNTIL -> "截止日期"
}

/** 任意周一。 */
private val WeekdayAnchor: LocalDate = LocalDate.of(2024, 1, 1)
