package cn.vectory.calwidget.ui.todos

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Notes
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.outlined.AccountTree
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Flag
import androidx.compose.material.icons.outlined.Notifications
import androidx.compose.material.icons.outlined.Repeat
import androidx.compose.material.icons.outlined.Schedule
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DatePicker
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Button
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TimePicker
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.rememberDatePickerState
import androidx.compose.material3.rememberTimePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.material3.Surface
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import cn.vectory.calwidget.ui.common.CalendarColors
import cn.vectory.calwidget.ui.common.EventText
import cn.vectory.calwidget.ui.theme.CalInsetDivider
import cn.vectory.calwidget.ui.settings.NoTodoListEmptyState
import cn.vectory.calwidget.ui.settings.TodoTargetWarning
import cn.vectory.calwidget.ui.theme.CalSectionCard
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneOffset

/**
 * 待办完整编辑页：支持新建（`todoId == null || todoId == "new"`）与编辑既有待办。
 * - 标题必填、备注、所属待办清单（活跃父子关系禁用跨清单移动并提示）；
 * - 截止模式（无截止日期 / 全天日期 / 精确日期时间）；
 * - 优先级（无 / 高 / 中 / 低）；
 * - 父任务选择（自动排除自身与成环候选）；
 * - 重复规则（不重复 / 每天 / 每周 / 每月 / 每年 + 永不 / 次数 / 截止日期）；
 * - 提醒（无 / 准时 / 提前 10 分钟 / 30 分钟 / 1 小时 / 1 天）。
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun TodoEditorScreen(
    todoId: String?,
    onSaved: () -> Unit,
    onCancelled: () -> Unit,
    modifier: Modifier = Modifier,
    onOpenTodoLists: () -> Unit = {},
    onOpenTodoSync: () -> Unit = {},
) {
    val vm: TodoEditorViewModel = hiltViewModel()
    val state by vm.state.collectAsStateWithLifecycle()
    val snackbarHostState = remember { SnackbarHostState() }
    val lifecycleOwner = LocalLifecycleOwner.current
    var datePickerFor by remember { mutableStateOf<String?>(null) }
    var showTimePicker by remember { mutableStateOf(false) }

    LaunchedEffect(todoId) {
        vm.initialize(todoId)
    }
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) vm.refreshTargets()
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    LaunchedEffect(state.saved) {
        if (state.saved) onSaved()
    }
    LaunchedEffect(state.fallbackMessage) {
        val msg = state.fallbackMessage ?: return@LaunchedEffect
        vm.consumeFallback()
        snackbarHostState.showSnackbar(msg)
    }

    datePickerFor?.let { target ->
        val initialDate = if (target == "until") state.repeatUntil else state.dueDate
        val pickerState = rememberDatePickerState(
            initialSelectedDateMillis = initialDate.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli(),
        )
        DatePickerDialog(
            onDismissRequest = { datePickerFor = null },
            confirmButton = {
                TextButton(
                    onClick = {
                        pickerState.selectedDateMillis?.let { ms ->
                            val picked = Instant.ofEpochMilli(ms).atZone(ZoneOffset.UTC).toLocalDate()
                            if (target == "until") vm.onRepeatUntilChange(picked) else vm.onDueDateChange(picked)
                        }
                        datePickerFor = null
                    },
                ) { Text("确定") }
            },
            dismissButton = {
                TextButton(onClick = { datePickerFor = null }) { Text("取消") }
            },
        ) {
            DatePicker(state = pickerState)
        }
    }

    if (showTimePicker) {
        val timePickerState = rememberTimePickerState(
            initialHour = state.dueTime.hour,
            initialMinute = state.dueTime.minute,
            is24Hour = true,
        )
        Dialog(onDismissRequest = { showTimePicker = false }) {
            Surface(
                shape = RoundedCornerShape(24.dp),
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
            ) {
                Column(
                    modifier = Modifier.padding(20.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Text("选择截止时间", style = MaterialTheme.typography.titleMedium)
                    TimePicker(state = timePickerState)
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.End,
                    ) {
                        TextButton(onClick = { showTimePicker = false }) { Text("取消") }
                        TextButton(
                            onClick = {
                                vm.onDueTimeChange(LocalTime.of(timePickerState.hour, timePickerState.minute))
                                showTimePicker = false
                            },
                        ) { Text("确定") }
                    }
                }
            }
        }
    }

    Scaffold(
        modifier = modifier,
        snackbarHost = { SnackbarHost(snackbarHostState) },
        topBar = {
            TopAppBar(
                title = { Text(if (state.isNew) "新建待办" else "编辑待办") },
                navigationIcon = {
                    IconButton(onClick = onCancelled) {
                        Icon(Icons.Outlined.Close, contentDescription = "关闭")
                    }
                },
                actions = {
                    if (!state.missing && state.isEditable) {
                        FilledIconButton(
                            onClick = vm::save,
                            enabled = state.canSave,
                            modifier = Modifier.padding(end = 8.dp),
                        ) {
                            if (state.saving) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(18.dp),
                                    strokeWidth = 2.dp,
                                    color = MaterialTheme.colorScheme.onPrimary,
                                )
                            } else {
                                Icon(Icons.Outlined.Check, contentDescription = "保存")
                            }
                        }
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.surface),
            )
        },
    ) { innerPadding ->
        when {
            state.loading -> {
                Box(Modifier.fillMaxSize().padding(innerPadding), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator()
                }
            }
            state.missing -> {
                Box(Modifier.fillMaxSize().padding(innerPadding), contentAlignment = Alignment.Center) {
                    Text("待办不存在或已被删除", style = MaterialTheme.typography.titleMedium)
                }
            }
            state.quarantinedReason != null -> {
                Box(
                    Modifier.fillMaxSize().padding(innerPadding).padding(24.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        formatQuarantineReason(state.quarantinedReason.orEmpty()),
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }
            state.isReadonlyCalendar -> {
                Box(
                    Modifier.fillMaxSize().padding(innerPadding).padding(24.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        "所属待办清单为只读，无法编辑",
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            !state.initialized && state.error != null -> {
                Box(
                    Modifier.fillMaxSize().padding(innerPadding).padding(24.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Text(
                            state.error.orEmpty(),
                            style = MaterialTheme.typography.bodyLarge,
                            color = MaterialTheme.colorScheme.error,
                        )
                        Button(onClick = { vm.initialize(todoId) }) {
                            Text("重试")
                        }
                    }
                }
            }
            state.isNew && state.calendars.isEmpty() -> {
                NoTodoListEmptyState(
                    onOpenTodoLists = onOpenTodoLists,
                    onOpenTodoSync = onOpenTodoSync,
                    modifier = Modifier.fillMaxSize().padding(innerPadding).padding(24.dp),
                )
            }
            else -> {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(innerPadding)
                        .consumeWindowInsets(innerPadding)
                        .imePadding()
                        .verticalScroll(rememberScrollState())
                        .padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    // 标题与备注
                    CalSectionCard(contentPadding = PaddingValues(16.dp)) {
                        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            OutlinedTextField(
                                value = state.title,
                                onValueChange = vm::onTitleChange,
                                label = { Text("标题（必填）") },
                                singleLine = true,
                                isError = state.title.isBlank() && state.error != null,
                                modifier = Modifier.fillMaxWidth(),
                            )
                            OutlinedTextField(
                                value = state.description,
                                onValueChange = vm::onDescriptionChange,
                                label = { Text("备注") },
                                leadingIcon = {
                                    Icon(Icons.AutoMirrored.Outlined.Notes, contentDescription = null)
                                },
                                minLines = 3,
                                maxLines = 6,
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                    }

                    if (!state.targetValid) {
                        TodoTargetWarning(
                            message = "所选清单已不可用，请重新选择",
                            onOpenTodoLists = onOpenTodoLists,
                            onOpenTodoSync = onOpenTodoSync,
                        )
                    }

                    // 所属待办清单与父任务关联
                    CalSectionCard(contentPadding = PaddingValues(vertical = 4.dp)) {
                        CalendarSelectorRow(state = state, onSelect = vm::onCalendarChange)
                        if (!state.isNew && state.hasActiveParentOrChild) {
                            Text(
                                text = "存在子任务或父任务关联，请先解除关联后再切换清单",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(start = 52.dp, end = 16.dp, bottom = 10.dp),
                            )
                        } else if (!state.isNew && state.hasActiveRecurrenceOp) {
                            Text(
                                text = "该重复任务有未收敛的推进操作，暂不支持切换清单",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error,
                                modifier = Modifier.padding(start = 52.dp, end = 16.dp, bottom = 10.dp),
                            )
                        }
                        CalInsetDivider(Modifier.padding(start = 52.dp, end = 16.dp))
                        ParentTaskSelectorRow(state = state, onSelect = vm::onParentUidChange)
                    }

                    // 截止日期与时间
                    CalSectionCard(contentPadding = PaddingValues(16.dp)) {
                        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Icon(
                                    Icons.Outlined.Schedule,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(20.dp),
                                )
                                Text("截止时间", style = MaterialTheme.typography.titleSmall)
                            }
                            SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                                TodoDueMode.entries.forEachIndexed { index, mode ->
                                    SegmentedButton(
                                        selected = state.dueMode == mode,
                                        onClick = { vm.onDueModeChange(mode) },
                                        shape = SegmentedButtonDefaults.itemShape(index, TodoDueMode.entries.size),
                                        label = {
                                            Text(
                                                text = when (mode) {
                                                    TodoDueMode.NONE -> "无日期"
                                                    TodoDueMode.ALL_DAY -> "全天"
                                                    TodoDueMode.DATE_TIME -> "精确时间"
                                                },
                                                maxLines = 1,
                                            )
                                        },
                                    )
                                }
                            }
                            AnimatedVisibility(visible = state.dueMode != TodoDueMode.NONE) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                                ) {
                                    TextButton(
                                        onClick = { datePickerFor = "due" },
                                        modifier = Modifier.weight(1f),
                                    ) {
                                        Text(
                                            EventText.fullDate(state.dueDate),
                                            style = MaterialTheme.typography.bodyLarge,
                                        )
                                    }
                                    if (state.dueMode == TodoDueMode.DATE_TIME) {
                                        TextButton(
                                            onClick = { showTimePicker = true },
                                        ) {
                                            Text(
                                                EventText.time(state.dueTime),
                                                style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.Medium),
                                            )
                                        }
                                    }
                                }
                            }
                            if (!state.isNew && !state.dueModified && !state.originalDurationSpec.isNullOrBlank()) {
                                Text(
                                    text = "当前由开始时间 + 持续时长（${state.originalDurationSpec}）推导；如不修改截止时间将原样保留。",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }

                    // 优先级
                    CalSectionCard(contentPadding = PaddingValues(16.dp)) {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Icon(
                                    Icons.Outlined.Flag,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(20.dp),
                                )
                                Text("优先级", style = MaterialTheme.typography.titleSmall)
                            }
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                listOf(
                                    TodoPriorityLevel.NONE,
                                    TodoPriorityLevel.HIGH,
                                    TodoPriorityLevel.MEDIUM,
                                    TodoPriorityLevel.LOW,
                                ).forEach { level ->
                                    FilterChip(
                                        selected = state.priority == level,
                                        onClick = { vm.onPriorityChange(level) },
                                        label = { Text(level.label) },
                                    )
                                }
                            }
                        }
                    }

                    // 重复规则与提醒
                    CalSectionCard(contentPadding = PaddingValues(vertical = 4.dp)) {
                        RepeatSection(
                            state = state,
                            vm = vm,
                            onPickUntil = { datePickerFor = "until" },
                        )
                        CalInsetDivider(Modifier.padding(start = 52.dp, end = 16.dp))
                        ReminderSelectorRow(state = state, onSelect = vm::onReminderChange)
                    }

                    state.error?.let { err ->
                        Text(
                            text = err,
                            color = MaterialTheme.colorScheme.error,
                            style = MaterialTheme.typography.bodyMedium,
                            modifier = Modifier.padding(horizontal = 4.dp),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun CalendarSelectorRow(
    state: TodoEditorUiState,
    onSelect: (String) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    val selected = state.calendars.firstOrNull { it.id == state.calendarId }
    val enabled = state.canSwitchCalendar && state.calendars.isNotEmpty()
    Box {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 52.dp)
                .clickable(enabled = enabled) { expanded = true }
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(Modifier.size(20.dp), contentAlignment = Alignment.Center) {
                Box(
                    Modifier
                        .size(12.dp)
                        .clip(CircleShape)
                        .background(CalendarColors.parse(selected?.effectiveColor)),
                )
            }
            Spacer(Modifier.width(16.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text("所属待办清单", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text(
                    text = selected?.displayName ?: "无可用待办清单",
                    style = MaterialTheme.typography.bodyLarge,
                    color = if (enabled) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (enabled) {
                Icon(Icons.Filled.ArrowDropDown, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            for (cal in state.calendars) {
                DropdownMenuItem(
                    text = {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Box(
                                Modifier
                                    .size(10.dp)
                                    .clip(CircleShape)
                                    .background(CalendarColors.parse(cal.effectiveColor)),
                            )
                            Text(cal.displayName, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    },
                    onClick = {
                        expanded = false
                        onSelect(cal.id)
                    },
                )
            }
        }
    }
}

@Composable
private fun ParentTaskSelectorRow(
    state: TodoEditorUiState,
    onSelect: (String?) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    val selectedParent = state.parentCandidates.firstOrNull { it.uid == state.parentUid }
    val label = when {
        selectedParent != null -> selectedParent.summary
        !state.parentUid.isNullOrBlank() -> "原父任务缺失（保持关联）"
        else -> "无（作为根任务）"
    }
    Box {
        EditorRowHeader(
            icon = Icons.Outlined.AccountTree,
            label = "父任务",
            value = label,
            onClick = { expanded = true },
        )
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            DropdownMenuItem(
                text = { Text("无（作为根任务）") },
                onClick = {
                    expanded = false
                    onSelect(null)
                },
            )
            for (candidate in state.parentCandidates) {
                DropdownMenuItem(
                    text = { Text(candidate.summary, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                    onClick = {
                        expanded = false
                        onSelect(candidate.uid)
                    },
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun RepeatSection(
    state: TodoEditorUiState,
    vm: TodoEditorViewModel,
    onPickUntil: () -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    val valueText = when {
        state.keepOriginalRrule -> "自定义（保留原规则）"
        state.repeatFreq == TodoRepeatFreq.NONE -> "不重复"
        else -> buildString {
            append(state.repeatFreq.label)
            if (state.repeatEnd == TodoRepeatEnd.COUNT) append(" · 共 ${state.repeatCountText} 次")
            if (state.repeatEnd == TodoRepeatEnd.UNTIL) append(" · 至 ${EventText.fullDate(state.repeatUntil)}")
        }
    }
    Column {
        Box {
            EditorRowHeader(
                icon = Icons.Outlined.Repeat,
                label = "重复规则",
                value = valueText,
                enabled = state.canEditRrule,
                onClick = { expanded = true },
            )
            DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                TodoRepeatFreq.entries.forEach { freq ->
                    DropdownMenuItem(
                        text = { Text(freq.label) },
                        onClick = {
                            expanded = false
                            vm.onRepeatFreqChange(freq)
                        },
                    )
                }
            }
        }
        if (!state.canEditRrule) {
            Text(
                text = "存在未收敛的重复推进操作，重复规则已锁定",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.padding(start = 52.dp, end = 16.dp, bottom = 8.dp),
            )
        }
        AnimatedVisibility(visible = state.canEditRrule && !state.keepOriginalRrule && state.repeatFreq != TodoRepeatFreq.NONE) {
            Column(
                modifier = Modifier.padding(start = 52.dp, end = 16.dp, bottom = 12.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                if (state.repeatFreq == TodoRepeatFreq.WEEKLY) {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        listOf(
                            DayOfWeek.MONDAY to "一",
                            DayOfWeek.TUESDAY to "二",
                            DayOfWeek.WEDNESDAY to "三",
                            DayOfWeek.THURSDAY to "四",
                            DayOfWeek.FRIDAY to "五",
                            DayOfWeek.SATURDAY to "六",
                            DayOfWeek.SUNDAY to "日",
                        ).forEach { (day, label) ->
                            FilterChip(
                                selected = day in state.repeatDays,
                                onClick = { vm.onToggleRepeatDay(day) },
                                label = { Text(label) },
                            )
                        }
                    }
                    if (!state.weeklyDaysValid) {
                        Text(
                            "请至少选择一个星期",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TodoRepeatEnd.entries.forEach { end ->
                        FilterChip(
                            selected = state.repeatEnd == end,
                            onClick = { vm.onRepeatEndChange(end) },
                            label = { Text(end.label) },
                        )
                    }
                }
                if (state.repeatEnd == TodoRepeatEnd.COUNT) {
                    OutlinedTextField(
                        value = state.repeatCountText,
                        onValueChange = vm::onRepeatCountChange,
                        label = { Text("重复次数（1–999）") },
                        singleLine = true,
                        isError = !state.repeatCountValid,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        modifier = Modifier.fillMaxWidth(0.6f),
                    )
                } else if (state.repeatEnd == TodoRepeatEnd.UNTIL) {
                    TextButton(onClick = onPickUntil) {
                        Text("截止至 ${EventText.fullDate(state.repeatUntil)}")
                    }
                }
            }
        }
    }
}

@Composable
private fun ReminderSelectorRow(
    state: TodoEditorUiState,
    onSelect: (TodoReminderOption) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    val hasDue = state.dueMode != TodoDueMode.NONE
    Column {
        Box {
            EditorRowHeader(
                icon = Icons.Outlined.Notifications,
                label = "提醒",
                value = if (hasDue) state.reminder.label else "无（无截止日期）",
                enabled = hasDue,
                onClick = { expanded = true },
            )
            DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                TodoReminderOption.entries.forEach { option ->
                    DropdownMenuItem(
                        text = { Text(option.label) },
                        onClick = {
                            expanded = false
                            onSelect(option)
                        },
                    )
                }
            }
        }
        if (!hasDue) {
            Text(
                text = "无截止日期的任务不会触发到期提醒",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(start = 52.dp, end = 16.dp, bottom = 10.dp),
            )
        }
    }
}

@Composable
private fun EditorRowHeader(
    icon: ImageVector,
    label: String,
    value: String,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 52.dp)
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(20.dp),
        )
        Spacer(Modifier.width(16.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(
                text = value,
                style = MaterialTheme.typography.bodyLarge,
                color = if (enabled) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (enabled) {
            Icon(Icons.Filled.ArrowDropDown, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}
