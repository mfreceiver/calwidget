package cn.vectory.calwidget.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckBox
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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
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
    if (status.loading) {
        SettingsProgress(visible = true)
        return
    }
    val settings = state.settings
    CategoryManagement(
        Icons.Filled.CheckBox, "清单管理",
        when {
            !status.hasAccount -> "未配置账户"
            settings.pendingTodoListCreate != null -> "新建结果待核对"
            !settings.todosServerSyncEnabled -> "查看清单与显示设置"
            state.candidates.isEmpty() -> "暂无可用清单，前往新建或启用"
            else -> "${state.candidates.size} 个可用清单"
        },
        settings.todosServerSyncEnabled, onOpenLists, onOpenSync,
    )
    val lists = remember(state.candidates) {
        val counts = state.candidates.groupingBy { it.displayName }.eachCount()
        val seen = mutableMapOf<String, Int>()
        listOf(Choice<String?>(null, "自动选择")) + state.candidates.map { calendar ->
            val name = calendar.displayName
            val ordinal = seen.getOrDefault(name, 0) + 1
            seen[name] = ordinal
            val suffix = if (counts.getValue(name) > 1) "（$ordinal）" else ""
            val type = if (TodoListPolicy.isIndependent(calendar.declaredComponents)) "独立" else "与日程共用"
            Choice<String?>(calendar.id, "$name$suffix · $type")
        }
    }
    SettingsCardGroup {
        SettingsSectionHeader("新建默认值")
        PreferenceChoice("默认清单", lists, settings.defaultTodoCalendarId, actions::setDefault,
            enabled && (state.candidates.isNotEmpty() || settings.defaultTodoCalendarId != null))
        val resolution = state.resolution
        if (resolution is TodoListResolution.Fallback && !resolution.requestedId.isNullOrBlank()) {
            todoFallbackMessage(resolution, state.candidates)?.let { SettingsHint(it, color = MaterialTheme.colorScheme.error) }
        }
        SettingsDivider()
        PreferenceChoice("截止日期", listOf(
            Choice(TodoDefaultDue.NONE, "无截止日期"), Choice(TodoDefaultDue.TODAY, "今天"),
            Choice(TodoDefaultDue.TOMORROW, "明天"),
        ), settings.todoDefaultDue, actions::setDue, enabled)
        SettingsDivider()
        PreferenceChoice("优先级", listOf(
            Choice(TodoDefaultPriority.NONE, "无"), Choice(TodoDefaultPriority.HIGH, "高"),
            Choice(TodoDefaultPriority.MEDIUM, "中"), Choice(TodoDefaultPriority.LOW, "低"),
        ), settings.todoDefaultPriority, actions::setPriority, enabled)
    }
    SettingsCardGroup {
        SettingsSectionHeader("默认提醒")
        PreferenceChoice("到期提醒", listOf(
            Choice(TodoDefaultReminder.NONE, "不提醒"), Choice(TodoDefaultReminder.AT_DUE, "到期时提醒"),
        ), settings.todoDefaultReminder, actions::setReminder, enabled)
        if (settings.todoDefaultReminder == TodoDefaultReminder.AT_DUE) {
            SettingsHint("设有截止日期才会提醒。全天待办在当天上午 9 点提醒。")
        }
    }
    SettingsCardGroup {
        SettingsSectionHeader("列表显示")
        PreferenceChoice("排序方式", listOf(
            Choice(TodoSortMode.DUE, "截止时间优先"), Choice(TodoSortMode.PRIORITY, "优先级优先"),
        ), settings.todoSort, actions::setSort, enabled)
        SettingsDivider()
        SwitchRow("展开已完成的待办", settings.todoCompletedExpanded, actions::setCompletedExpanded, enabled = enabled)
    }
    var expanded by remember { mutableStateOf(false) }
    SettingsCardGroup {
        SettingsListItem("待办使用说明", trailing = { Text(if (expanded) "收起" else "展开") },
            onClick = { expanded = !expanded })
        if (expanded) {
            SettingsHint("完成重复待办会保留本次记录，并自动生成下一次，直到重复结束。")
            SettingsHint("收到通知后可延后 10 分钟提醒。")
            SettingsHint("完成父待办不会同时完成子待办。应用最多显示三级，桌面挂件最多显示两级。")
        }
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
    onReviewRename: (TodoListRow) -> Unit = {},
) {
    val busy = state.busy || status.writing
    val loading = status.loading
    val interactionEnabled = !busy && !loading
    val syncOn = state.settings.todosServerSyncEnabled && status.hasAccount
    val candidates = TodoListPolicy.candidates(
        state.settings, state.rows.firstOrNull()?.calendar?.accountId.orEmpty(), state.rows.map { it.calendar },
    )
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
                    else -> "可用清单 ${candidates.size} 个"
                },
            )
        }
        if (busy) {
            SettingsProgress(visible = true)
            SettingsHint("正在处理清单…")
        }
        if (!syncOn && !loading && state.rows.isNotEmpty()) {
            SettingsHint("仍可调整本地显示、只读和颜色。")
        }
        SettingsButtonRow {
            if (syncOn) {
                Button(onClick = onCreate, enabled = interactionEnabled && pending == null) { Text("新建清单") }
                OutlinedButton(onClick = actions::rediscover, enabled = interactionEnabled) { Text("重新发现") }
                TextButton(onClick = onOpenSync, enabled = !busy) { Text("同步设置") }
            } else {
                Button(onClick = onOpenSync, enabled = interactionEnabled) { Text("前往同步设置") }
            }
        }
    }

    if (pending != null) {
        SettingsCardGroup(contentPadding = PaddingValues(vertical = 8.dp)) {
            SettingsHint("新建『${pending.name.ifBlank { "未命名" }}』待核对")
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
            SettingsHint(when {
                !status.hasAccount -> "先在同步设置中添加账户，再创建清单。"
                !syncOn -> "开启待办同步后，可在这里创建独立清单。"
                else -> "还没有独立清单。点击「新建清单」即可开始，已有日程不会受影响。"
            })
        }
        independent.sortedByDescending { it.calendar.remoteMissing || it.pendingRename != null }.forEach { row ->
            val calendar = row.calendar
            val frozen = calendar.remoteMissing
            val rowEnabled = interactionEnabled && !frozen && row.pendingRename == null
            val canSetDefault = syncOn && candidates.any { it.id == calendar.id } &&
                state.settings.defaultTodoCalendarId != calendar.id
            val deleteHint = state.deleteRestriction(row, candidates)
                ?: if (row.taskCount > 0) "请先清空 ${row.taskCount} 项待办" else null
            var menuOpen by remember(calendar.id, row.target.accountGeneration) { mutableStateOf(false) }
            var expanded by remember(calendar.id, row.target.accountGeneration) { mutableStateOf(false) }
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
                            when {
                                calendar.remoteReadonly -> add("服务器只读")
                                calendar.isLocalReadonly -> add("本地只读")
                            }
                            add(if (row.taskCount >= 0) "${row.taskCount} 项待办" else "待办数未知")
                        }
                        Text(tags.joinToString(" · "), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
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
                            text = { Text(if (state.settings.defaultTodoCalendarId == calendar.id) "已设为默认" else "设为默认") },
                            enabled = rowEnabled && canSetDefault,
                            onClick = { menuOpen = false; actions.setDefault(calendar.id) },
                        )
                        DropdownMenuItem(
                            text = {
                                Column {
                                    Text("仅删除空清单")
                                    if (deleteHint != null) Text(deleteHint, style = MaterialTheme.typography.bodySmall)
                                }
                            },
                            modifier = Modifier.testTag("todo-list-delete-${calendar.id}"),
                            enabled = rowEnabled && syncOn && deleteHint == null,
                            onClick = { menuOpen = false; actions.requestDelete(row.target) },
                        )
                    }
                }
                if (row.pendingRename != null) {
                    Text("改名为『${row.pendingRename.desiredName}』的结果尚未确认。", style = MaterialTheme.typography.bodyMedium)
                    OutlinedButton(onClick = { onReviewRename(row) }, enabled = interactionEnabled && syncOn) {
                        Text("核对改名")
                    }
                } else if (frozen) {
                    Text(
                        if (syncOn) "已暂停写入。核对只读取服务器，移除本地副本前会再次询问。"
                        else "已暂停写入。请先开启待办同步，再核对清单。",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.padding(top = 4.dp, bottom = 8.dp),
                    )
                    Button(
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
                if (expanded && !frozen && row.pendingRename == null) {
                    ListAppearance(
                        "todo-list", calendar.id, calendar.displayName, calendar.isVisible,
                        calendar.isLocalReadonly, calendar.remoteReadonly, calendar.localColor != null,
                        enabled = rowEnabled,
                        onVisible = { actions.setVisible(calendar.id, it) },
                        onReadonly = { actions.setReadonly(calendar.id, it) },
                        onColor = { onPickColor(calendar.id) },
                    )
                }
            }
            SettingsDivider()
        }
    }

    SettingsSectionHeader("与日程共用")
    SettingsCardGroup {
        if (compat.isEmpty()) {
            SettingsHint("暂无可共用的日历。")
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
                            TodoCompat.LEGACY -> "仅同步已有待办"
                            TodoCompat.ON -> "已用于待办"
                        }
                        Text(label, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        if (calendar.todoCompat == TodoCompat.ON) {
                            Text(when {
                                !syncOn -> "已关闭待办同步"
                                calendar.remoteMissing -> "已暂停写入"
                                calendar.isReadonly -> "只读，无法新建"
                                !calendar.isVisible -> "已隐藏，无法新建"
                                candidates.any { it.id == calendar.id } -> "可用于新建待办"
                                else -> "暂不可新建待办"
                            })
                        }
                        SettingsHint("显示、只读和颜色与日程共用", color = MaterialTheme.colorScheme.onSurfaceVariant)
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
        SettingsSectionHeader("其他日历")
        SettingsCardGroup(contentPadding = PaddingValues(vertical = 8.dp)) {
            SettingsHint("请点「重新发现」确认以下日历是否支持待办。")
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
    originalName: String? = null,
) {
    val focus = remember { FocusRequester() }
    val error = todoListNameError(name)
    val count = name.trim().let { it.codePointCount(0, it.length) }
    val canSubmit = !busy && error == null && name.trim() != originalName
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
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(onDone = { if (canSubmit) onConfirm() }),
                    enabled = !busy,
                    isError = error != null && name.isNotEmpty(),
                    supportingText = {
                        when {
                            error != null && name.isNotEmpty() -> Text(error)
                            duplicate -> Text("已有同名清单，可继续提交")
                            name.trim() == originalName -> Text("请输入不同的名称")
                            else -> Text("$count / 64 个字符")
                        }
                    },
                    modifier = Modifier.fillMaxWidth().focusRequester(focus).testTag("todo-list-name-input"),
                )
                LaunchedEffect(Unit) { focus.requestFocus() }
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
                enabled = canSubmit,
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
