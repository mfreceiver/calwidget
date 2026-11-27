package cn.vectory.calwidget.ui.quickcreate

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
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
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ArrowDropDown
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DatePicker
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.ExposedDropdownMenuDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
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
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import cn.vectory.calwidget.core.domain.AllDayDurationOption
import cn.vectory.calwidget.core.domain.QuickDurationOption
import cn.vectory.calwidget.core.model.Calendar
import cn.vectory.calwidget.ui.common.CalendarColors
import cn.vectory.calwidget.ui.common.EventText
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/**
 * 快捷创建：自动聚焦标题；点开始时间收起 IME 并弹出内置键盘；≤3 个可编辑日历平铺为 chip，>3 下拉；「完整模式」携带草稿进入完整编辑器。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun QuickCreateScreen(
    date: String?,
    time: String?,
    calendarId: String?,
    onOpenFullEditor: (draft: cn.vectory.calwidget.core.model.EventDraft, calendarId: String?) -> Unit,
    onSaved: () -> Unit,
    onCancelled: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val vm: QuickCreateViewModel = hiltViewModel()
    val state by vm.state.collectAsStateWithLifecycle()
    val saved by vm.saved.collectAsStateWithLifecycle()
    val zone = ZoneId.systemDefault()
    val focus = LocalFocusManager.current
    val titleFocus = remember { FocusRequester() }
    var showDatePicker by remember { mutableStateOf(false) }
    var dropdownOpen by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { titleFocus.requestFocus() }
    LaunchedEffect(saved) { if (saved != null) onSaved() }

    val keypad = state.keypad
    if (keypad != null) {
        LaunchedEffect(keypad) { focus.clearFocus() }
        TimeKeypadSheet(
            parser = keypad,
            onChange = vm::onKeypadChange,
            onConfirm = { vm.confirmKeypad(it) },
            onError = { vm.onTitleChange(state.title); vm.onKeypadChange(keypad) },
            onDismiss = vm::closeKeypad,
        )
    }
    if (showDatePicker) {
        val picker = rememberDatePickerState(initialSelectedDateMillis = state.date.atStartOfDay(zone).toInstant().toEpochMilli())
        DatePickerDialog(
            onDismissRequest = { showDatePicker = false },
            confirmButton = { TextButton(onClick = { picker.selectedDateMillis?.let { vm.onDateChange(Instant.ofEpochMilli(it).atZone(ZoneId.of("UTC")).toLocalDate()) }; showDatePicker = false }) { Text("确定") } },
            dismissButton = { TextButton(onClick = { showDatePicker = false }) { Text("取消") } },
        ) { DatePicker(state = picker) }
    }

    Column(modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("新建日程", style = MaterialTheme.typography.titleLarge, modifier = Modifier.weight(1f))
            TextButton(onClick = {
                val s = state
                val draft = vm.switchToFullMode()
                    ?: cn.vectory.calwidget.core.model.EventDraft(summary = "(无标题)", timing = cn.vectory.calwidget.core.model.EventTiming.AllDay(s.date, s.date.plusDays(1)))
                onOpenFullEditor(draft, s.selectedCalendarId)
            }) { Text("完整模式") }
        }
        OutlinedTextField(
            value = state.title,
            onValueChange = vm::onTitleChange,
            label = { Text("标题") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth().focusRequester(titleFocus),
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next),
            keyboardActions = KeyboardActions(onNext = { focus.clearFocus(); vm.openKeypad() }),
        )
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("全天", style = MaterialTheme.typography.bodyLarge)
            Switch(checked = state.allDay, onCheckedChange = vm::onAllDayChange)
        }
        if (!state.allDay) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("开始", style = MaterialTheme.typography.bodyLarge)
                AssistChip(onClick = { showDatePicker = true }, label = { Text(EventText.monthDayInYear(state.date, LocalDate.now(zone)) + " " + EventText.weekday(state.date)) })
                AssistChip(onClick = { vm.openKeypad() }, label = { Text(EventText.time(state.time)) }, leadingIcon = { Icon(Icons.Outlined.ArrowDropDown, contentDescription = null) })
            }
        } else {
            AssistChip(onClick = { showDatePicker = true }, label = { Text("开始日期 " + EventText.monthDayInYear(state.date, LocalDate.now(zone)) + " " + EventText.weekday(state.date)) })
        }
        val durations: List<Pair<String, () -> Unit>> = if (state.allDay) {
            AllDayDurationOption.entries.map { o -> o.label to { vm.onAllDayDurationChange(o) } }
        } else {
            QuickDurationOption.entries.map { o -> o.label to { vm.onDurationChange(o) } }
        }
        Column {
            Text("时长", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                durations.forEach { (label, onSelect) ->
                    val selected = label == (if (state.allDay) state.allDayDuration.label else state.duration.label)
                    FilterChip(selected = selected, onClick = onSelect, label = { Text(label) })
                }
            }
            if (!state.allDay) state.endLabel?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
        }
        CalendarPicker(candidates = state.candidates, selected = state.selectedCalendar, onSelect = vm::onCalendarChange, dropdownOpen = dropdownOpen, onDropdown = { dropdownOpen = it })
        if (state.candidates.isEmpty() && !state.loading) {
            Text("当前没有可编辑的日历", color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
        }
        state.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = onCancelled, modifier = Modifier.weight(1f)) { Text("取消") }
            Button(onClick = vm::save, enabled = state.canSave, modifier = Modifier.weight(1f).height(44.dp)) {
                if (state.saving) CircularProgressIndicator(Modifier.width(20.dp).height(20.dp), strokeWidth = 2.dp) else Text("保存")
            }
        }
        Spacer(Modifier.height(24.dp))
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
private fun CalendarPicker(candidates: List<Calendar>, selected: Calendar?, onSelect: (String) -> Unit, dropdownOpen: Boolean, onDropdown: (Boolean) -> Unit) {
    Column {
        Text("日历", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (candidates.size <= 3) {
            FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                candidates.forEach { c ->
                    FilterChip(
                        selected = c.id == selected?.id,
                        onClick = { onSelect(c.id) },
                        label = { Text(c.displayName, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                        leadingIcon = { Box(Modifier.width(10.dp).height(10.dp).background(CalendarColors.parse(c.effectiveColor), androidx.compose.foundation.shape.CircleShape)) },
                    )
                }
            }
        } else {
            ExposedDropdownMenuBox(expanded = dropdownOpen, onExpandedChange = onDropdown) {
                OutlinedTextField(
                    value = selected?.displayName ?: "",
                    onValueChange = {},
                    readOnly = true,
                    label = { Text("日历") },
                    trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded = dropdownOpen) },
                    modifier = Modifier.menuAnchor().fillMaxWidth(),
                )
                ExposedDropdownMenu(expanded = dropdownOpen, onDismissRequest = { onDropdown(false) }) {
                    candidates.forEach { c ->
                        androidx.compose.material3.DropdownMenuItem(text = { Text(c.displayName) }, onClick = { onSelect(c.id); onDropdown(false) })
                    }
                }
            }
        }
    }
}
