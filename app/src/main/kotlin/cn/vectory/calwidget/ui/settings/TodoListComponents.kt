package cn.vectory.calwidget.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import cn.vectory.calwidget.core.model.Calendar
import cn.vectory.calwidget.core.model.CalendarColor
import cn.vectory.calwidget.core.model.TodoCompat
import cn.vectory.calwidget.core.model.TodoDefaultDue
import cn.vectory.calwidget.core.model.TodoDefaultPriority
import cn.vectory.calwidget.core.model.TodoDefaultReminder
import cn.vectory.calwidget.core.model.TodoListPolicy
import cn.vectory.calwidget.core.model.TodoListResolution
import cn.vectory.calwidget.core.model.TodoSortMode
import cn.vectory.calwidget.data.settings.todoFallbackMessage
import cn.vectory.calwidget.core.sync.ListTarget

@Composable
internal fun TodoSettingsContent(
    state: TodoSettingsState,
    status: TodoManagementStatus,
    actions: TodoSettingsActions,
    onOpenLists: () -> Unit,
    onOpenSync: () -> Unit,
) {
    val enabled = !status.writing && !status.loading
    SettingsCardGroup(contentPadding = PaddingValues(vertical = 8.dp)) {
        if (status.loading) {
            SettingsProgress(visible = true)
            SettingsHint("正在读取待办设置…")
        } else {
            SettingsHint(
                when {
                    !status.hasAccount -> "未配置账户"
                    !state.settings.todosServerSyncEnabled -> "待办同步已关闭"
                    else -> "待办同步已开启 · 可用清单 ${state.candidates.size} 个"
                },
            )
            if (!status.hasAccount) {
                SettingsHint("配置账户后可选择默认待办清单。")
            }
        }
        val fallback = if (state.resolution is TodoListResolution.Fallback && !state.resolution.requestedId.isNullOrBlank()) {
            todoFallbackMessage(state.resolution, state.candidates)
        } else null
        if (fallback != null) {
            SettingsHint("原指定的默认清单已失效，未自动改写设置", color = MaterialTheme.colorScheme.error)
            SettingsHint(fallback, color = MaterialTheme.colorScheme.error)
        }
        SettingsButtonRow {
            OutlinedButton(onClick = onOpenSync) { Text("前往同步设置") }
            OutlinedButton(onClick = onOpenLists) { Text("清单管理") }
        }
    }

    SettingsSectionHeader("默认清单")
    SettingsCardGroup {
        RadioRow(
            title = "自动选择",
            selected = state.settings.defaultTodoCalendarId == null,
            onClick = { if (enabled) actions.setDefault(null) },
            enabled = enabled,
        )
        val nameCounts = state.candidates.groupingBy { it.displayName }.eachCount()
        val seenNames = mutableMapOf<String, Int>()
        state.candidates.forEach { calendar ->
            val kind = if (TodoListPolicy.isIndependent(calendar.declaredComponents)) "独立" else "兼容"
            val ordinal = (seenNames[calendar.displayName] ?: 0) + 1
            seenNames[calendar.displayName] = ordinal
            val suffix = if ((nameCounts[calendar.displayName] ?: 0) > 1) "（$ordinal）" else ""
            RadioRow(
                title = "${calendar.displayName}$suffix · $kind",
                selected = state.settings.defaultTodoCalendarId == calendar.id,
                onClick = { if (enabled) actions.setDefault(calendar.id) },
                enabled = enabled,
                modifier = Modifier
                    .testTag("todo-default-${calendar.id}")
                    .semantics {
                        contentDescription = "默认清单 ${calendar.displayName}$suffix $kind"
                    },
            )
        }
    }

    SettingsSectionHeader("新建待办默认值")
    SettingsCardGroup {
        SettingsHint("默认截止日期")
        TodoDefaultDue.entries.forEach { option ->
            val label = when (option) {
                TodoDefaultDue.NONE -> "无截止日期"
                TodoDefaultDue.TODAY -> "今天"
                TodoDefaultDue.TOMORROW -> "明天"
            }
            RadioRow(label, state.settings.todoDefaultDue == option, { if (enabled) actions.setDue(option) }, enabled = enabled)
        }
        SettingsHint("默认提醒")
        TodoDefaultReminder.entries.forEach { option ->
            val label = when (option) {
                TodoDefaultReminder.NONE -> "不提醒"
                TodoDefaultReminder.AT_DUE -> "准时（全天为当天上午九点）"
            }
            RadioRow(label, state.settings.todoDefaultReminder == option, { if (enabled) actions.setReminder(option) }, enabled = enabled)
        }
        SettingsHint("默认优先级")
        TodoDefaultPriority.entries.forEach { option ->
            val label = when (option) {
                TodoDefaultPriority.NONE -> "无"
                TodoDefaultPriority.HIGH -> "高"
                TodoDefaultPriority.MEDIUM -> "中"
                TodoDefaultPriority.LOW -> "低"
            }
            RadioRow(label, state.settings.todoDefaultPriority == option, { if (enabled) actions.setPriority(option) }, enabled = enabled)
        }
    }

    SettingsSectionHeader("待办显示")
    SettingsCardGroup {
        SwitchRow(
            title = "已完成默认展开",
            checked = state.settings.todoCompletedExpanded,
            onCheckedChange = { if (enabled) actions.setCompletedExpanded(it) },
            enabled = enabled,
        )
        SettingsHint("排序方式")
        RadioRow("截止时间优先", state.settings.todoSort == TodoSortMode.DUE, { if (enabled) actions.setSort(TodoSortMode.DUE) }, enabled = enabled)
        RadioRow("优先级优先", state.settings.todoSort == TodoSortMode.PRIORITY, { if (enabled) actions.setSort(TodoSortMode.PRIORITY) }, enabled = enabled)
    }

    SettingsCardGroup(contentPadding = PaddingValues(vertical = 8.dp)) {
        SettingsHint("完成重复待办会归档本次并推进到下一期，到达末次后结束")
        SettingsHint("通知可延后十分钟")
        SettingsHint("完成父任务不会完成子任务，应用最多缩进三级，挂件最多两级")
    }
}

@Composable
internal fun TodoListsContent(
    state: TodoListsState,
    status: TodoManagementStatus,
    actions: TodoListsActions,
    onOpenCalendar: (String) -> Unit,
    onOpenSync: () -> Unit,
    onCreate: () -> Unit,
    onRename: (ListTarget) -> Unit,
    onPickColor: (String) -> Unit,
) {
    val busy = state.busy || status.writing
    val loading = status.loading
    val interactionEnabled = !busy && !loading
    val syncOn = state.settings.todosServerSyncEnabled
    val pending = state.settings.pendingTodoListCreate
    val independent = state.rows.filter { TodoListPolicy.isIndependent(it.calendar.declaredComponents) }
    val compat = state.rows.filter { supportsTodoCompatibility(it.calendar) }
    val legacy = state.rows.filter {
        it.calendar.declaredComponents == Calendar.DeclaredComponents.VTODO ||
            it.calendar.declaredComponents == Calendar.DeclaredComponents.UNKNOWN
    }

    SettingsCardGroup(contentPadding = PaddingValues(vertical = 8.dp)) {
        if (loading) {
            SettingsProgress(visible = true)
            SettingsHint("正在读取待办清单…")
        } else {
            SettingsHint(
                when {
                    !status.hasAccount -> "未配置账户"
                    !syncOn -> "待办同步已关闭"
                    else -> "可用清单 ${TodoListPolicy.candidates(state.settings, state.rows.firstOrNull()?.calendar?.accountId.orEmpty(), state.rows.map { it.calendar }).size} 个"
                },
            )
        }
        if (busy) {
            SettingsProgress(visible = true)
            SettingsHint("正在核对清单")
        }
        if (!syncOn && !loading) {
            SettingsHint("待办同步已关闭，远端管理与授权变更不可用；仍可修改本地外观。", color = MaterialTheme.colorScheme.error)
        }
        SettingsButtonRow {
            Button(onClick = onCreate, enabled = interactionEnabled && syncOn && pending == null) { Text("新建清单") }
            OutlinedButton(onClick = actions::rediscover, enabled = interactionEnabled && syncOn) { Text("重新发现") }
            OutlinedButton(onClick = onOpenSync, enabled = !busy) { Text("前往同步设置") }
        }
    }

    if (pending != null) {
        SettingsCardGroup(contentPadding = PaddingValues(vertical = 8.dp)) {
            SettingsHint("待决创建：${pending.name.ifBlank { "（未命名）" }}")
            SettingsHint("上次创建结果尚未确认，请先核对清单。")
            SettingsButtonRow {
                OutlinedButton(onClick = actions::recoverPendingCreate, enabled = interactionEnabled && syncOn) { Text("核对清单") }
                if (status.retryAllowed) {
                    Button(onClick = actions::retryPendingCreate, enabled = interactionEnabled && syncOn) { Text("重试创建") }
                }
                if (status.abandonAllowed) {
                    Button(onClick = actions::requestAbandonPendingCreate, enabled = interactionEnabled && syncOn) { Text("放弃此次创建") }
                }
            }
            if (status.abandonAllowed) {
                SettingsHint("服务器上的目标位置已被占用，可放弃此次创建")
            }
        }
    }

    SettingsSectionHeader("独立清单")
    SettingsCardGroup {
        if (independent.isEmpty()) {
            SettingsHint("还没有独立待办清单。")
        }
        independent.forEach { row ->
            val calendar = row.calendar
            val frozen = calendar.remoteMissing
            val rowEnabled = interactionEnabled && !frozen
            var menuOpen by remember(calendar.id, row.target?.accountGeneration) { mutableStateOf(false) }
            var expanded by remember(calendar.id, row.target?.accountGeneration) { mutableStateOf(false) }
            Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp).testTag("todo-list-row-${calendar.id}")) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    ColorDot(calendarColor(calendar.effectiveColor))
                    Spacer(Modifier.width(8.dp))
                    Column(Modifier.weight(1f)) {
                        Text(calendar.displayName, style = MaterialTheme.typography.bodyLarge)
                        val tags = buildList {
                            when {
                                state.settings.defaultTodoCalendarId == calendar.id -> add("默认")
                                state.resolution.calendarId == calendar.id -> add("自动选择")
                            }
                            if (!calendar.isVisible) add("已隐藏")
                            if (frozen) add("待核对")
                            if (pending != null && calendar.remoteUrl == pending.href) add("未决创建")
                            if (calendar.isReadonly) add("只读")
                            add("${if (row.taskCount >= 0) row.taskCount.toString() else "?"} 项任务")
                        }
                        Text(tags.joinToString(" · "), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        if (calendar.isLocalReadonly) Text("本地只读", style = MaterialTheme.typography.bodySmall)
                        if (calendar.remoteReadonly) Text("远端保护（只读）", style = MaterialTheme.typography.bodySmall)
                    }
                    OutlinedButton(
                        onClick = { menuOpen = true },
                        enabled = rowEnabled,
                        modifier = Modifier
                            .testTag("todo-list-more-${calendar.id}")
                            .semantics { contentDescription = "更多 ${calendar.displayName}" },
                    ) { Text("更多") }
                    DropdownMenu(expanded = menuOpen && rowEnabled, onDismissRequest = { menuOpen = false }) {
                        DropdownMenuItem(
                            text = { Text("重命名") },
                            enabled = rowEnabled && syncOn && !calendar.isReadonly,
                            onClick = { menuOpen = false; onRename(row.target) },
                        )
                        DropdownMenuItem(
                            text = { Text("设为默认") },
                            enabled = rowEnabled,
                            onClick = { menuOpen = false; actions.setDefault(calendar.id) },
                        )
                        DropdownMenuItem(
                            text = { Text("仅删除空清单") },
                            enabled = rowEnabled && syncOn && pending == null,
                            onClick = { menuOpen = false; actions.requestDelete(row.target) },
                        )
                    }
                }
                if (frozen) {
                    Text("已暂停写入。核对时只读取服务器状态，不会再次删除。", style = MaterialTheme.typography.bodySmall)
                    OutlinedButton(
                        onClick = { actions.reviewFrozen(row.target) },
                        enabled = interactionEnabled && syncOn,
                        modifier = Modifier.testTag("todo-list-review-${calendar.id}")
                            .semantics { contentDescription = "核对状态 ${calendar.displayName}" },
                    ) { Text("核对状态") }
                } else {
                    TextButton(onClick = { expanded = !expanded }, enabled = interactionEnabled,
                        modifier = Modifier.semantics { contentDescription = "${if (expanded) "收起" else "展开"}设置 ${calendar.displayName}" }) {
                        Text(if (expanded) "收起设置" else "显示、只读与颜色")
                    }
                }
                if (expanded && !frozen) {
                    SwitchRow(
                        title = "显示",
                        checked = calendar.isVisible,
                        onCheckedChange = { actions.setVisible(calendar.id, it) },
                        enabled = rowEnabled,
                        modifier = Modifier
                            .testTag("todo-list-visible-${calendar.id}")
                            .semantics { contentDescription = "显示 ${calendar.displayName}" },
                    )
                    SwitchRow(
                        title = "本地只读",
                        checked = calendar.isLocalReadonly,
                        onCheckedChange = { actions.setReadonly(calendar.id, it) },
                        enabled = rowEnabled && !calendar.remoteReadonly,
                        modifier = Modifier
                            .testTag("todo-list-readonly-${calendar.id}")
                            .semantics { contentDescription = "本地只读 ${calendar.displayName}" },
                    )
                    SettingsButtonRow {
                        OutlinedButton(
                            onClick = { onPickColor(calendar.id) },
                            enabled = rowEnabled,
                            modifier = Modifier
                                .testTag("todo-list-color-${calendar.id}")
                                .semantics {
                                    contentDescription = "选择颜色 ${calendar.displayName}"
                                    selected = calendar.localColor != null
                                },
                        ) { Text("颜色") }
                    }
                }
            }
            SettingsDivider()
        }
    }

    SettingsSectionHeader("兼容日历集合")
    SettingsCardGroup {
        if (compat.isEmpty()) {
            SettingsHint("没有可用于待办的日历集合。")
        }
        compat.forEach { row ->
            val calendar = row.calendar
            val frozen = calendar.remoteMissing || calendar.remoteReadonly
            val enabled = interactionEnabled && syncOn && !frozen
            Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp).testTag("todo-compat-row-${calendar.id}")) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    ColorDot(calendarColor(calendar.effectiveColor))
                    Spacer(Modifier.width(8.dp))
                    Column(Modifier.weight(1f)) {
                        Text(calendar.displayName, style = MaterialTheme.typography.bodyLarge)
                        val label = when (calendar.todoCompat) {
                            TodoCompat.OFF -> "未用于待办"
                            TodoCompat.LEGACY -> "旧任务继续同步，尚未允许新建"
                            TodoCompat.ON -> "已用于待办"
                        }
                        Text(label, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        if (calendar.todoCompat == TodoCompat.ON) Text("可用于新建待办")
                        SettingsHint("颜色、显隐和只读也会影响日程", color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
                SettingsButtonRow {
                    when (calendar.todoCompat) {
                        TodoCompat.OFF -> Button(
                            onClick = { actions.setCompatible(calendar.id, true) },
                            enabled = enabled && pending == null,
                            modifier = Modifier
                                .testTag("todo-compat-toggle-${calendar.id}")
                                .semantics { contentDescription = "用于待办 ${calendar.displayName}" },
                        ) { Text("用于待办") }
                        TodoCompat.LEGACY -> {
                            Button(
                                onClick = { actions.setCompatible(calendar.id, true) },
                                enabled = enabled && pending == null,
                                modifier = Modifier
                                    .testTag("todo-compat-enable-${calendar.id}")
                                    .semantics { contentDescription = "允许新建 ${calendar.displayName}" },
                            ) { Text("允许新建") }
                            OutlinedButton(
                                onClick = { actions.setCompatible(calendar.id, false) },
                                enabled = enabled,
                                modifier = Modifier
                                    .testTag("todo-compat-disable-${calendar.id}")
                                    .semantics { contentDescription = "停止用于待办 ${calendar.displayName}" },
                            ) { Text("停止用于待办") }
                        }
                        TodoCompat.ON -> OutlinedButton(
                            onClick = { actions.setCompatible(calendar.id, false) },
                            enabled = enabled,
                            modifier = Modifier
                                .testTag("todo-compat-disable-${calendar.id}")
                                .semantics { contentDescription = "停止用于待办 ${calendar.displayName}" },
                        ) { Text("停止用于待办") }
                    }
                    OutlinedButton(
                        onClick = { onOpenCalendar(calendar.id) },
                        enabled = !busy,
                        modifier = Modifier
                            .testTag("todo-compat-calendar-${calendar.id}")
                            .semantics { contentDescription = "前往日历管理 ${calendar.displayName}" },
                    ) { Text("前往日历管理") }
                }
            }
            SettingsDivider()
        }
    }

    if (legacy.isNotEmpty()) {
        SettingsSectionHeader("其他集合")
        SettingsCardGroup(contentPadding = PaddingValues(vertical = 8.dp)) {
            SettingsHint("以下旧数据待重新发现，仅作只读说明，不代表独立清单。")
            legacy.forEach { row ->
                SettingsListItem(
                    headline = row.calendar.displayName,
                    supporting = "待重新发现",
                )
            }
        }
    }
}

@Composable
internal fun TodoListNameDialog(
    name: String,
    creating: Boolean,
    duplicate: Boolean,
    busy: Boolean,
    onChange: (String) -> Unit,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    val error = todoListNameError(name)
    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = { Text(if (creating) "新建清单" else "重命名清单") },
        text = {
            Column {
                if (creating) SettingsHint("将在服务器创建独立清单")
                OutlinedTextField(
                    value = name,
                    onValueChange = onChange,
                    label = { Text("清单名称") },
                    singleLine = true,
                    enabled = !busy,
                    isError = error != null && name.isNotEmpty(),
                    supportingText = {
                        when {
                            error != null && name.isNotEmpty() -> Text(error)
                            duplicate -> Text("已有同名清单，可继续提交")
                            else -> Text("1 至 64 个字符")
                        }
                    },
                    modifier = Modifier.fillMaxWidth().testTag("todo-list-name-input"),
                )
            }
        },
        dismissButton = {
            TextButton(
                onClick = onDismiss,
                enabled = !busy,
                modifier = Modifier.testTag("todo-list-name-cancel"),
            ) { Text("取消") }
        },
        confirmButton = {
            Button(
                onClick = onConfirm,
                enabled = !busy && error == null,
                modifier = Modifier.testTag("todo-list-name-confirm"),
            ) {
                Text(if (creating) "创建" else "保存")
            }
        },
    )
}

@Composable
internal fun TodoListConfirmation(
    text: String,
    busy: Boolean,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
    confirmLabel: String = "确认",
    dismissLabel: String = "取消",
    title: String = confirmLabel,
) {
    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = { Text(title) },
        text = { Text(text) },
        dismissButton = {
            TextButton(
                onClick = onDismiss,
                enabled = !busy,
                modifier = Modifier.testTag("confirmation-cancel"),
            ) { Text(dismissLabel) }
        },
        confirmButton = {
            Button(
                onClick = onConfirm,
                enabled = !busy,
                modifier = Modifier.testTag("confirmation-confirm"),
            ) { Text(confirmLabel) }
        },
    )
}

@Composable
internal fun NoTodoListEmptyState(
    onOpenTodoLists: () -> Unit,
    onOpenTodoSync: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier.fillMaxWidth().padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text("还没有可用的待办清单", style = MaterialTheme.typography.titleMedium)
        Text("请先在清单管理或同步设置中配置。", style = MaterialTheme.typography.bodyMedium)
        SettingsButtonRow {
            Button(onClick = onOpenTodoLists) { Text("前往清单管理") }
            OutlinedButton(onClick = onOpenTodoSync) { Text("前往同步设置") }
        }
    }
}

@Composable
internal fun TodoTargetWarning(
    message: String,
    onOpenTodoLists: () -> Unit,
    onOpenTodoSync: () -> Unit,
) {
    Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(message, color = MaterialTheme.colorScheme.error)
        SettingsButtonRow {
            OutlinedButton(onClick = onOpenTodoLists) { Text("前往清单管理") }
            OutlinedButton(onClick = onOpenTodoSync) { Text("前往同步设置") }
        }
    }
}
