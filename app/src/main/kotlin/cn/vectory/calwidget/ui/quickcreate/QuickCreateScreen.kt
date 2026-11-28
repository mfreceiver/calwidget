package cn.vectory.calwidget.ui.quickcreate

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.exclude
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DatePicker
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExposedDropdownMenuAnchorType
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.ExposedDropdownMenuDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.ScaffoldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.rememberDatePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import cn.vectory.calwidget.core.domain.AllDayDurationOption
import cn.vectory.calwidget.core.domain.QuickDurationOption
import cn.vectory.calwidget.core.domain.QuickTimeInputParser
import cn.vectory.calwidget.core.model.Calendar
import cn.vectory.calwidget.core.model.EventDraft
import cn.vectory.calwidget.ui.common.CalendarColors
import cn.vectory.calwidget.ui.common.EventText
import cn.vectory.calwidget.ui.theme.CalInsetDivider
import cn.vectory.calwidget.ui.theme.CalSectionCard
import cn.vectory.calwidget.ui.theme.CalWidgetColors
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset

@OptIn(ExperimentalLayoutApi::class, ExperimentalMaterial3Api::class)
@Composable
fun QuickCreateScreen(
    date: String?,
    time: String?,
    calendarId: String?,
    onOpenFullEditor: (draft: EventDraft, calendarId: String?) -> Unit,
    onSaved: () -> Unit,
    onCancelled: () -> Unit,
    modifier: Modifier = Modifier,
    inFloatingCard: Boolean = false,
) {
    val vm: QuickCreateViewModel = hiltViewModel()
    val state by vm.state.collectAsStateWithLifecycle()
    val saved by vm.saved.collectAsStateWithLifecycle()
    val focus = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    val titleFocus = remember { FocusRequester() }
    val imeVisible = WindowInsets.isImeVisible
    var titleFocused by remember { mutableStateOf(false) }
    var titleImeWasVisible by remember { mutableStateOf(false) }
    var initialFocusHandled by rememberSaveable { mutableStateOf(false) }
    var showDatePicker by remember { mutableStateOf(false) }

    fun showKeypad() {
        focus.clearFocus()
        keyboard?.hide()
        vm.setKeypadActive(true)
    }

    LaunchedEffect(state.loading) {
        if (!state.loading && state.initialFocusTitle && !initialFocusHandled) {
            initialFocusHandled = true
            titleFocus.requestFocus()
            keyboard?.show()
        }
    }
    LaunchedEffect(imeVisible, titleFocused) {
        if (imeVisible && titleFocused) {
            titleImeWasVisible = true
        } else if (!imeVisible && titleImeWasVisible) {
            titleImeWasVisible = false
            showKeypad()
        }
    }
    LaunchedEffect(state.error) {
        if (state.error == QuickTimeInputParser.INCOMPLETE_MESSAGE) showKeypad()
    }
    LaunchedEffect(saved) { if (saved != null) onSaved() }

    if (showDatePicker) {
        val picker = rememberDatePickerState(initialSelectedDateMillis = state.date.atStartOfDay().toInstant(ZoneOffset.UTC).toEpochMilli())
        DatePickerDialog(
            onDismissRequest = { showDatePicker = false },
            confirmButton = {
                TextButton(onClick = {
                    picker.selectedDateMillis?.let { vm.onDateChange(Instant.ofEpochMilli(it).atOffset(ZoneOffset.UTC).toLocalDate()) }
                    showDatePicker = false
                }) { Text("确定") }
            },
            dismissButton = { TextButton(onClick = { showDatePicker = false }) { Text("取消") } },
        ) { DatePicker(state = picker) }
    }

    val noInsets = WindowInsets(0, 0, 0, 0)
    Scaffold(
        modifier = modifier,
        contentWindowInsets = if (inFloatingCard) noInsets else ScaffoldDefaults.contentWindowInsets,
        topBar = {
            TopAppBar(
                title = { Text("新建日程") },
                navigationIcon = { IconButton(onClick = onCancelled) { Icon(Icons.Outlined.Close, contentDescription = "关闭") } },
                actions = {
                    FilledTonalButton(
                        enabled = !state.loading && !state.saving,
                        onClick = {
                            val draft = vm.switchToFullMode()
                            keyboard?.hide()
                            onOpenFullEditor(draft, state.selectedCalendarId)
                        },
                        modifier = Modifier.padding(end = 12.dp),
                    ) { Text("完整模式") }
                },
                windowInsets = if (inFloatingCard) noInsets else TopAppBarDefaults.windowInsets,
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = if (inFloatingCard) CalWidgetColors.cardContainer else MaterialTheme.colorScheme.surface,
                ),
            )
        },
    ) { innerPadding ->
        BoxWithConstraints(
            Modifier.fillMaxSize().padding(innerPadding).consumeWindowInsets(innerPadding).imePadding(),
        ) {
            if (state.loading) {
                CircularProgressIndicator(Modifier.align(Alignment.Center))
            } else {
                val maxKeypadHeight = maxHeight * 0.55f
                val keypadVisible = !state.allDay && state.keypadActive && !titleFocused && !imeVisible
                Column(Modifier.fillMaxSize()) {
                    Column(
                        Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 8.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        CalSectionCard {
                            EditorTitleField(
                                title = state.title,
                                onTitleChange = vm::onTitleChange,
                                modifier = Modifier.focusRequester(titleFocus).onFocusChanged {
                                    titleFocused = it.isFocused
                                    if (it.isFocused) vm.setKeypadActive(false)
                                },
                                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next),
                                keyboardActions = KeyboardActions(onNext = { showKeypad() }, onDone = { showKeypad() }),
                            )
                        }
                        CalSectionCard(contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp)) {
                            QuickTimingRow(
                                state = state,
                                keypadFocused = keypadVisible,
                                onEditTime = ::showKeypad,
                                onAllDayChange = vm::onAllDayChange,
                            )
                            val today = LocalDate.now()
                            val quickDates = listOf(today to "今天", today.plusDays(1) to "明天", today.plusDays(2) to "后天")
                            val isCustomDate = quickDates.none { (day, _) -> day == state.date }
                            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                quickDates.forEach { (day, label) ->
                                    FilterChip(
                                        selected = day == state.date,
                                        onClick = { vm.onDateChange(day) },
                                        label = { Text(label) },
                                        shape = CircleShape,
                                    )
                                }
                                FilterChip(
                                    selected = isCustomDate,
                                    onClick = { showDatePicker = true },
                                    label = { Text(if (isCustomDate) EventText.monthDayInYear(state.date, today) else "选日期") },
                                    shape = CircleShape,
                                    modifier = if (isCustomDate) {
                                        Modifier.semantics { contentDescription = "选日期，${EventText.monthDayInYear(state.date, today)}" }
                                    } else Modifier,
                                )
                            }
                            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                if (state.allDay) {
                                    AllDayDurationOption.entries.forEach { option ->
                                        FilterChip(
                                            selected = state.allDayDuration == option,
                                            onClick = { vm.onAllDayDurationChange(option) },
                                            label = { Text("${option.days}天") },
                                            shape = CircleShape,
                                        )
                                    }
                                } else {
                                    QuickDurationOption.entries.forEach { option ->
                                        FilterChip(
                                            selected = state.duration == option,
                                            onClick = { vm.onDurationChange(option) },
                                            label = { Text(option.label) },
                                            shape = CircleShape,
                                        )
                                    }
                                }
                            }
                            CalInsetDivider(Modifier.padding(vertical = 6.dp))
                            EditorCalendarPicker(state.candidates, state.selectedCalendar, vm::onCalendarChange)
                        }
                    }
                    Surface(
                        shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp),
                        color = CalWidgetColors.cardContainer,
                        tonalElevation = 1.dp,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column {
                            CalInsetDivider(Modifier.padding(horizontal = 24.dp))
                            Column(
                                Modifier
                                    .windowInsetsPadding(
                                        WindowInsets.navigationBars.exclude(WindowInsets.ime).only(WindowInsetsSides.Bottom),
                                    )
                                    .padding(horizontal = 16.dp, vertical = 8.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                state.error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
                                AnimatedVisibility(keypadVisible) {
                                    EmbeddedTimeKeypad(
                                        state.timeParser,
                                        vm::onKeypadChange,
                                        modifier = Modifier.heightIn(max = maxKeypadHeight).verticalScroll(rememberScrollState()),
                                    )
                                }
                                Button(
                                    onClick = vm::save,
                                    enabled = state.canSave,
                                    modifier = Modifier.fillMaxWidth().height(48.dp),
                                    shape = CircleShape,
                                ) {
                                    if (state.saving) CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp, color = MaterialTheme.colorScheme.onPrimary)
                                    else Text("保存日程")
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun QuickTimingRow(
    state: QuickCreateUiState,
    keypadFocused: Boolean,
    onEditTime: () -> Unit,
    onAllDayChange: (Boolean) -> Unit,
) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        if (state.allDay) {
            Text("全天日程", style = MaterialTheme.typography.titleLarge, modifier = Modifier.weight(1f))
        } else {
            val end = state.endDateTime
            val endTime = EventText.time(end.toLocalTime())
            val endLabel = when (val endDate = end.toLocalDate()) {
                state.date -> endTime
                state.date.plusDays(1) -> "次日 $endTime"
                else -> "${EventText.monthDayInYear(endDate, state.date)} $endTime"
            }
            Surface(onClick = onEditTime, shape = MaterialTheme.shapes.medium, color = Color.Transparent, modifier = Modifier.weight(1f)) {
                Row(Modifier.padding(vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        state.timeParser.displayText,
                        style = MaterialTheme.typography.displaySmall,
                        fontFamily = FontFamily.Monospace,
                        color = if (keypadFocused) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                    )
                    Text("→ $endLabel", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
        Text("全天", style = MaterialTheme.typography.labelLarge)
        Switch(checked = state.allDay, onCheckedChange = onAllDayChange, modifier = Modifier.semantics { contentDescription = "全天" })
    }
}

@Composable
internal fun EditorTitleField(
    title: String,
    onTitleChange: (String) -> Unit,
    modifier: Modifier = Modifier,
    keyboardOptions: KeyboardOptions = KeyboardOptions.Default,
    keyboardActions: KeyboardActions = KeyboardActions.Default,
) {
    TextField(
        value = title,
        onValueChange = onTitleChange,
        placeholder = { Text("日程标题", style = MaterialTheme.typography.headlineSmall) },
        singleLine = true,
        textStyle = MaterialTheme.typography.headlineSmall,
        modifier = modifier.fillMaxWidth().semantics { contentDescription = "日程标题" },
        keyboardOptions = keyboardOptions,
        keyboardActions = keyboardActions,
        colors = TextFieldDefaults.colors(
            focusedContainerColor = Color.Transparent,
            unfocusedContainerColor = Color.Transparent,
            focusedIndicatorColor = Color.Transparent,
            unfocusedIndicatorColor = Color.Transparent,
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
