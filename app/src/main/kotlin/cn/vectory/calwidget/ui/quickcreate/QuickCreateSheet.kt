package cn.vectory.calwidget.ui.quickcreate

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.OpenInFull
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DatePicker
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExposedDropdownMenuAnchorType
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.ExposedDropdownMenuDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.material3.rememberDatePickerState
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import cn.vectory.calwidget.core.domain.AllDayDurationOption
import cn.vectory.calwidget.core.domain.QuickDurationOption
import cn.vectory.calwidget.core.domain.QuickTimeInputParser
import cn.vectory.calwidget.core.model.Calendar
import cn.vectory.calwidget.ui.common.CalendarColors
import cn.vectory.calwidget.ui.common.EventText
import cn.vectory.calwidget.ui.theme.CalWidgetColors
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset

@OptIn(ExperimentalLayoutApi::class, ExperimentalMaterial3Api::class)
@Composable
internal fun QuickCreateSheet(
    vm: QuickCreateViewModel,
    onOpenFullEditor: () -> Unit,
    onSaved: suspend () -> Unit,
    onCancelled: () -> Unit,
) {
    val state by vm.state.collectAsStateWithLifecycle()
    val saved by vm.saved.collectAsStateWithLifecycle()
    val canDismiss = !state.saving && saved == null
    val dismissAllowed by rememberUpdatedState(canDismiss)
    val sheet = rememberModalBottomSheetState(
        skipPartiallyExpanded = true,
        confirmValueChange = { it != SheetValue.Hidden || dismissAllowed },
    )
    val savedCallback by rememberUpdatedState(onSaved)
    LaunchedEffect(saved) { if (saved != null) savedCallback() }

    ModalBottomSheet(
        onDismissRequest = { if (dismissAllowed) onCancelled() },
        sheetState = sheet,
        sheetGesturesEnabled = canDismiss,
        containerColor = CalWidgetColors.cardContainer,
        shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
    ) {
        val focus = LocalFocusManager.current
        val keyboard = LocalSoftwareKeyboardController.current
        val titleFocus = remember { FocusRequester() }
        val imeVisible = WindowInsets.isImeVisible
        var titleFocused by remember { mutableStateOf(false) }
        var titleImeWasVisible by remember { mutableStateOf(false) }
        var showDatePicker by remember { mutableStateOf(false) }

        fun showKeypad() {
            focus.clearFocus()
            keyboard?.hide()
            vm.setKeypadActive(true)
        }

        LaunchedEffect(state.loading) {
            if (!state.loading && !state.keypadActive && !state.allDay) {
                titleFocus.requestFocus()
                keyboard?.show()
            }
        }
        LaunchedEffect(imeVisible, titleFocused) {
            if (imeVisible && titleFocused) titleImeWasVisible = true
            if (!imeVisible && titleImeWasVisible) {
                titleImeWasVisible = false
                showKeypad()
            }
        }
        LaunchedEffect(state.error) {
            when (state.error) {
                QuickTimeInputParser.INCOMPLETE_MESSAGE -> showKeypad()
                "请输入标题" -> {
                    titleFocus.requestFocus()
                    keyboard?.show()
                }
            }
        }

        if (showDatePicker) {
            QuickDatePicker(state.date, onSelect = vm::onDateChange, onDismiss = { showDatePicker = false })
        }

        Row(
            Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(horizontal = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text("新建日程", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
            IconButton(
                enabled = canDismiss && !state.loading,
                onClick = {
                    if (!vm.switchToFullMode()) return@IconButton
                    keyboard?.hide()
                    onOpenFullEditor()
                },
            ) { Icon(Icons.Outlined.OpenInFull, contentDescription = "完整模式") }
            IconButton(onClick = onCancelled, enabled = canDismiss) { Icon(Icons.Outlined.Close, contentDescription = "关闭") }
        }
        if (state.loading) {
            CircularProgressIndicator(Modifier.align(Alignment.CenterHorizontally).padding(12.dp))
        } else {
            val keypadVisible = !state.allDay && state.keypadActive && !titleFocused && !imeVisible
            Column(
                Modifier.weight(1f, fill = false).fillMaxWidth().verticalScroll(rememberScrollState())
                    .padding(horizontal = 12.dp, vertical = 4.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                EditorTitleField(
                    title = state.title,
                    onTitleChange = vm::onTitleChange,
                    modifier = Modifier.heightIn(min = 48.dp).focusRequester(titleFocus).onFocusChanged {
                        titleFocused = it.isFocused
                        if (titleFocused) vm.setKeypadActive(false)
                    },
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next),
                    keyboardActions = KeyboardActions(onNext = { showKeypad() }, onDone = { showKeypad() }),
                    textStyle = MaterialTheme.typography.titleMedium.copy(fontSize = 18.sp),
                    enabled = canDismiss,
                )
                state.error?.takeIf { it == "请输入标题" }?.let { QuickError(it) }
                if (!state.allDay) TimePreview(state, keypadVisible, ::showKeypad)
                state.error?.takeUnless { it == "请输入标题" }?.let { QuickError(it) }
                if (keypadVisible) {
                    KeypadWorkspace(state, vm, onDatePicker = { showDatePicker = true })
                } else {
                    FlowSettings(state, vm, onDatePicker = { showDatePicker = true })
                }
            }
            Button(
                onClick = vm::save,
                enabled = state.canSave && saved == null,
                modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp).heightIn(min = 48.dp),
                shape = CircleShape,
            ) {
                if (state.saving) CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                else Text("保存日程")
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun TimePreview(state: QuickCreateUiState, keypadVisible: Boolean, onEdit: () -> Unit) {
    val end = state.endDateTime
    val endTime = EventText.time(end.toLocalTime())
    val endLabel = when {
        state.timeParser.confirm() is QuickTimeInputParser.Confirm.Incomplete -> "待补全"
        end.toLocalDate() == state.date -> endTime
        end.toLocalDate() == state.date.plusDays(1) -> "次日 $endTime"
        else -> "${EventText.monthDayInYear(end.toLocalDate(), state.date)} $endTime"
    }
    FlowRow(
        Modifier.fillMaxWidth().heightIn(min = 48.dp)
            .clickable(role = Role.Button, onClickLabel = "输入开始时间", onClick = onEdit).padding(horizontal = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        itemVerticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            state.timeParser.displayText, fontSize = 28.sp, fontFamily = FontFamily.Monospace, softWrap = false,
            color = if (keypadVisible) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
        )
        Text("→ $endLabel", fontSize = 18.sp, softWrap = false)
    }
}

@Composable
private fun KeypadWorkspace(state: QuickCreateUiState, vm: QuickCreateViewModel, onDatePicker: () -> Unit) {
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val leftWidth = (maxWidth - 8.dp) * 0.38f
        val labelStyle = MaterialTheme.typography.labelLarge
        val measurer = rememberTextMeasurer()
        val density = LocalDensity.current
        val labels = state.candidates.map { it.displayName }
        // 与日期菜单一致：今天 / 明天 / 后天用短标签，避免 2× 字号下左列折行
        val today = LocalDate.now()
        val dateLabel = quickDates(today).firstOrNull { it.first == state.date }?.second ?: EventText.monthDayInYear(state.date, today)
        val fitsVertically = with(density) {
            val textHeight = measurer.measure("全天", labelStyle, maxLines = 1).size.height.toDp()
            val optionHeight = maxOf(48.dp, textHeight + 12.dp)
            48.dp + optionHeight * (2 + labels.size) + 4.dp * (2 + labels.size) <= 210.dp
        }
        val inlineChips = labels.size in 1..2 && fitsVertically && labels.all {
            val width = with(density) { measurer.measure(it, labelStyle, maxLines = 1).size.width.toDp() }
            width + 44.dp <= leftWidth
        }
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (labels.size <= 3 && !inlineChips) QuickCalendarPicker(state, vm::onCalendarChange)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Column(Modifier.weight(0.38f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    AllDayToggle(state.allDay, vm::onAllDayChange)
                    QuickMenu(dateLabel, "起始日期") { close ->
                        DateOptions(vm::onDateChange, onDatePicker, close)
                    }
                    QuickMenu(state.duration.label, "时长") { close ->
                        QuickDurationOption.entries.forEach { option ->
                            DropdownMenuItem(text = { Text(option.label) }, onClick = { vm.onDurationChange(option); close() })
                        }
                    }
                    if (inlineChips || labels.size > 3) QuickCalendarPicker(state, vm::onCalendarChange, inlineChips)
                }
                EmbeddedTimeKeypad(state.timeParser, vm::onKeypadChange, Modifier.weight(0.62f), compact = true)
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun FlowSettings(state: QuickCreateUiState, vm: QuickCreateViewModel, onDatePicker: () -> Unit) {
    val today = LocalDate.now()
    val dates = quickDates(today)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), itemVerticalAlignment = Alignment.CenterVertically) {
        AllDayToggle(state.allDay, vm::onAllDayChange)
        dates.forEach { (date, label) ->
            FilterChip(state.date == date, { vm.onDateChange(date) }, label = { Text(label) }, shape = CircleShape)
        }
        val custom = dates.none { it.first == state.date }
        FilterChip(
            custom, onDatePicker,
            label = { Text(if (custom) EventText.monthDayInYear(state.date, today) else "选日期") },
            shape = CircleShape,
        )
    }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        if (state.allDay) {
            AllDayDurationOption.entries.forEach { option ->
                FilterChip(state.allDayDuration == option, { vm.onAllDayDurationChange(option) },
                    label = { Text("${option.days}天") }, shape = CircleShape)
            }
        } else {
            QuickDurationOption.entries.forEach { option ->
                FilterChip(state.duration == option, { vm.onDurationChange(option) },
                    label = { Text(option.label) }, shape = CircleShape)
            }
        }
    }
    QuickCalendarPicker(state, vm::onCalendarChange)
}

@Composable
private fun AllDayToggle(checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        Modifier.heightIn(min = 48.dp).toggleable(checked, role = Role.Switch, onValueChange = onChange),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text("全天", style = MaterialTheme.typography.labelLarge)
        Switch(checked = checked, onCheckedChange = null)
    }
}

@Composable
private fun QuickMenu(label: String, action: String, leading: (@Composable () -> Unit)? = null,
    options: @Composable (() -> Unit) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        Row(
            Modifier.heightIn(min = 48.dp).clickable(role = Role.Button, onClickLabel = action) { expanded = true }
                .padding(horizontal = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            leading?.invoke()
            Text(
                label,
                style = MaterialTheme.typography.labelLarge,
                modifier = Modifier.weight(1f, fill = false),
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Ellipsis,
            )
            Icon(Icons.Filled.ArrowDropDown, null, Modifier.size(16.dp))
        }
        DropdownMenu(expanded, onDismissRequest = { expanded = false }) { options { expanded = false } }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun QuickCalendarPicker(state: QuickCreateUiState, onSelect: (String) -> Unit, vertical: Boolean = false) {
    val calendars = state.candidates
    when {
        calendars.isEmpty() -> QuickError("当前没有可编辑的日历")
        calendars.size > 3 -> {
            val current = state.selectedCalendar
            QuickMenu(current?.displayName ?: "选择日历", "选择日历", leading = { if (current != null) CalendarDot(current) }) { close ->
                calendars.forEach { calendar ->
                    DropdownMenuItem(
                        text = { Text(calendar.displayName) }, leadingIcon = { CalendarDot(calendar) },
                        onClick = { onSelect(calendar.id); close() },
                    )
                }
            }
        }
        vertical -> Column { calendars.forEach { QuickCalendarChip(it, state.selectedCalendarId, onSelect) } }
        else -> FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            calendars.forEach { QuickCalendarChip(it, state.selectedCalendarId, onSelect) }
        }
    }
}

@Composable
private fun QuickCalendarChip(calendar: Calendar, selected: String?, onSelect: (String) -> Unit) {
    FilterChip(
        selected = calendar.id == selected,
        onClick = { onSelect(calendar.id) },
        label = { Text(calendar.displayName, maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis) },
        leadingIcon = { CalendarDot(calendar) },
        shape = CircleShape,
    )
}

private fun quickDates(today: LocalDate): List<Pair<LocalDate, String>> =
    listOf(today to "今天", today.plusDays(1) to "明天", today.plusDays(2) to "后天")

@Composable
private fun DateOptions(onDate: (LocalDate) -> Unit, onDatePicker: () -> Unit, close: () -> Unit) {
    quickDates(LocalDate.now()).forEach { (date, label) ->
        DropdownMenuItem(text = { Text(label) }, onClick = { onDate(date); close() })
    }
    DropdownMenuItem(text = { Text("选日期") }, onClick = { close(); onDatePicker() })
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun QuickDatePicker(date: LocalDate, onSelect: (LocalDate) -> Unit, onDismiss: () -> Unit) {
    val picker = rememberDatePickerState(initialSelectedDateMillis = date.atStartOfDay().toInstant(ZoneOffset.UTC).toEpochMilli())
    DatePickerDialog(
        onDismissRequest = onDismiss,
        confirmButton = {
            TextButton(onClick = {
                picker.selectedDateMillis?.let { onSelect(Instant.ofEpochMilli(it).atOffset(ZoneOffset.UTC).toLocalDate()) }
                onDismiss()
            }) { Text("确定") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
    ) { DatePicker(state = picker) }
}

@Composable
private fun QuickError(message: String) {
    Text(message, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
}

@Composable
internal fun EditorTitleField(
    title: String,
    onTitleChange: (String) -> Unit,
    modifier: Modifier = Modifier,
    keyboardOptions: KeyboardOptions = KeyboardOptions.Default,
    keyboardActions: KeyboardActions = KeyboardActions.Default,
    textStyle: TextStyle = MaterialTheme.typography.headlineSmall,
    enabled: Boolean = true,
) {
    TextField(
        value = title,
        onValueChange = onTitleChange,
        placeholder = { Text("日程标题", style = textStyle) },
        singleLine = true,
        enabled = enabled,
        textStyle = textStyle,
        modifier = modifier.fillMaxWidth().semantics { contentDescription = "日程标题" },
        keyboardOptions = keyboardOptions,
        keyboardActions = keyboardActions,
        colors = TextFieldDefaults.colors(
            focusedContainerColor = Color.Transparent,
            unfocusedContainerColor = Color.Transparent,
            focusedIndicatorColor = Color.Transparent,
            unfocusedIndicatorColor = Color.Transparent,
            disabledContainerColor = Color.Transparent,
            disabledIndicatorColor = Color.Transparent,
        ),
    )
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
internal fun EditorCalendarPicker(candidates: List<Calendar>, selected: Calendar?, onSelect: (String) -> Unit) {
    when {
        candidates.isEmpty() -> Text("当前没有可编辑的日历", color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
        candidates.size <= 3 -> {
            Text("日历", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                candidates.forEach { calendar ->
                    FilterChip(
                        selected = calendar.id == selected?.id,
                        onClick = { onSelect(calendar.id) },
                        label = { Text(calendar.displayName, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                        leadingIcon = { CalendarDot(calendar) },
                        shape = CircleShape,
                    )
                }
            }
        }
        else -> {
            var expanded by remember { mutableStateOf(false) }
            ExposedDropdownMenuBox(expanded = expanded, onExpandedChange = { expanded = it }) {
                OutlinedTextField(
                    value = selected?.displayName.orEmpty(),
                    onValueChange = {},
                    readOnly = true,
                    singleLine = true,
                    label = { Text("日历") },
                    leadingIcon = { if (selected != null) CalendarDot(selected) },
                    trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded = expanded) },
                    modifier = Modifier.menuAnchor(ExposedDropdownMenuAnchorType.PrimaryNotEditable).fillMaxWidth(),
                )
                ExposedDropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                    candidates.forEach { calendar ->
                        DropdownMenuItem(
                            text = { Text(calendar.displayName) },
                            leadingIcon = { CalendarDot(calendar) },
                            onClick = {
                                onSelect(calendar.id)
                                expanded = false
                            },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun CalendarDot(calendar: Calendar) {
    Box(Modifier.size(10.dp).background(CalendarColors.parse(calendar.effectiveColor), CircleShape))
}
