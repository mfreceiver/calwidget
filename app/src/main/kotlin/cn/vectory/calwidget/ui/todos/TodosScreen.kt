package cn.vectory.calwidget.ui.todos

import cn.vectory.calwidget.core.domain.TodoChecklist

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
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.CheckCircleOutline
import androidx.compose.material.icons.outlined.ChevronRight
import androidx.compose.material.icons.outlined.ExpandMore
import androidx.compose.material.icons.outlined.Repeat
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.Sync
import androidx.compose.material.icons.outlined.TaskAlt
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import cn.vectory.calwidget.core.storage.ResourceSyncStatus
import cn.vectory.calwidget.ui.common.CalendarColors
import cn.vectory.calwidget.ui.settings.NoTodoListEmptyState
import cn.vectory.calwidget.ui.settings.TodoTargetWarning
import cn.vectory.calwidget.ui.theme.CalInsetDivider
import cn.vectory.calwidget.ui.theme.CalSectionCard

/**
 * 待办主界面：
 * - 分组顺序：逾期 → 今日 → 未来到期 → 无截止日期；
 * - 支持子任务层级缩进（最多 3 级，更深层级显示 `层级 N` 角标）与父节点折叠；
 * - 已完成 / 已取消任务默认折叠至底部「已完成」区；
 * - 遵循「先看后改」：点击条目先打开 [TodoDetailSheet]，再点击「编辑」进入 [TodoEditorScreen]。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TodosScreen(
    onOpenSettings: () -> Unit,
    onOpenEditor: (todoId: String) -> Unit,
    onCreateTodo: () -> Unit,
    modifier: Modifier = Modifier,
    onOpenTodoLists: () -> Unit = {},
    onOpenTodoSync: () -> Unit = {},
    initialTodoId: String? = null,
    onFinishRequest: () -> Unit = {},
) {
    val vm: TodosViewModel = hiltViewModel()
    val state by vm.state.collectAsStateWithLifecycle()
    val snackbarHostState = remember { SnackbarHostState() }
    val lifecycleOwner = LocalLifecycleOwner.current
    var pending by rememberSaveable { mutableStateOf(initialTodoId) }
    var comparing by rememberSaveable { mutableStateOf<String?>(null) }
    LaunchedEffect(state.loading, pending) {
        val id = pending ?: return@LaunchedEffect
        if (!state.loading && id != "conflicts") {
            vm.openDetail(id)
            pending = null
        }
    }
    if (!state.loading && pending == "conflicts" && comparing == null) {
        AlertDialog(
            onDismissRequest = onFinishRequest,
            title = { Text("待办冲突") },
            text = {
                androidx.compose.foundation.lazy.LazyColumn {
                    if (state.conflicts.isEmpty()) item { Text("没有可见的冲突，请检查清单是否已隐藏。") }
                    items(state.conflicts.size) { i ->
                        val todo = state.conflicts[i]
                        TextButton(onClick = { comparing = todo.id }) { Text(todo.summary.ifBlank { "无标题" }) }
                    }
                }
            },
            confirmButton = { TextButton(onClick = onFinishRequest) { Text("返回") } },
        )
    }
    comparing?.let { id ->
        val todo = state.conflicts.firstOrNull { it.id == id }
        if (todo == null) LaunchedEffect(id) { comparing = null }
        else TodoConflictDialog(todo, state.allCalendars.firstOrNull { it.id == todo.calendarId },
            activeRecurrence = id in state.activeRecurrences,
            onDismiss = { comparing = null },
            onResolve = { choice ->
                comparing = null
                pending = null
                vm.resolveConflict(todo, choice) { if (initialTodoId != null) onFinishRequest() }
            })
    }

    // 返回此页（如编辑保存后或修改清单设置后）自动刷新本地投影
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) vm.refresh()
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    LaunchedEffect(state.message) {
        val msg = state.message ?: return@LaunchedEffect
        snackbarHostState.showSnackbar(msg)
        vm.clearMessage()
    }

    val subtitleText = when {
        !state.hasVisibleTodoList -> "未开启待办清单"
        state.projection.totalActiveCount == 0 && state.projection.completed.isEmpty() -> "暂无待办"
        state.projection.overdueCount > 0 -> "${state.projection.totalActiveCount} 项待办 · ${state.projection.overdueCount} 项逾期"
        else -> "${state.projection.totalActiveCount} 项待办"
    }

    Scaffold(
        modifier = modifier,
        snackbarHost = { SnackbarHost(snackbarHostState) },
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text("待办", style = MaterialTheme.typography.titleLarge)
                        Text(
                            text = subtitleText,
                            style = MaterialTheme.typography.labelSmall,
                            color = if (state.projection.overdueCount > 0) {
                                MaterialTheme.colorScheme.error
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            },
                        )
                    }
                },
                actions = {
                    IconButton(enabled = !state.isSyncing, onClick = vm::manualSync) {
                        if (state.isSyncing) {
                            CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                        } else {
                            Icon(Icons.Outlined.Sync, contentDescription = "同步待办")
                        }
                    }
                    IconButton(onClick = onOpenSettings) {
                        Icon(Icons.Outlined.Settings, contentDescription = "设置")
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.surface),
            )
        },
        floatingActionButton = {
            if (state.canCreateTodo) {
                FloatingActionButton(
                    onClick = onCreateTodo,
                    modifier = Modifier.semantics { contentDescription = "新建待办" },
                ) {
                    Icon(Icons.Outlined.Add, contentDescription = null)
                }
            }
        },
    ) { innerPadding ->
        when {
            state.loading -> {
                Box(
                    modifier = Modifier.fillMaxSize().padding(innerPadding),
                    contentAlignment = Alignment.Center,
                ) {
                    CircularProgressIndicator()
                }
            }
            !state.hasVisibleTodoList ||
                (!state.canCreateTodo && state.projection.sections.isEmpty() && state.projection.completed.isEmpty()) -> {
                NoTodoListEmptyState(
                    onOpenTodoLists = onOpenTodoLists,
                    onOpenTodoSync = onOpenTodoSync,
                    modifier = Modifier.fillMaxSize().padding(innerPadding).padding(24.dp),
                )
            }
            state.projection.sections.isEmpty() && state.projection.completed.isEmpty() -> {
                EmptyTodosState(
                    modifier = Modifier.fillMaxSize().padding(innerPadding).padding(24.dp),
                )
            }
            else -> {
                LazyColumn(
                    modifier = Modifier.fillMaxSize().padding(innerPadding),
                    contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 96.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    if (!state.canCreateTodo) {
                        item(key = "todo_target_warning") {
                            TodoTargetWarning(
                                message = "当前没有可新建待办的清单，请检查清单管理或同步设置。",
                                onOpenTodoLists = onOpenTodoLists,
                                onOpenTodoSync = onOpenTodoSync,
                            )
                        }
                    }
                    for (section in state.projection.sections) {
                        val groupCollapsed = section.group in state.collapsedGroups
                        item(key = "header_${section.group.name}") {
                            GroupHeaderRow(
                                group = section.group,
                                count = section.items.size,
                                collapsed = groupCollapsed,
                                onToggle = { vm.toggleGroupCollapsed(section.group) },
                            )
                        }
                        if (!groupCollapsed) {
                            item(key = "card_${section.group.name}") {
                                CalSectionCard {
                                    section.items.forEachIndexed { idx, item ->
                                        if (idx > 0) CalInsetDivider(Modifier.padding(start = 52.dp + (item.indentLevel * 18).dp))
                                        TodoListRow(
                                            item = item,
                                            nowMs = state.nowMs,
                                            zone = state.zone,
                                            onClick = { vm.openDetail(item.todo.id) },
                                            onToggleComplete = { vm.toggleComplete(item.todo) },
                                            onToggleCollapse = { vm.toggleCollapse(item.todo.id) },
                                        )
                                    }
                                }
                            }
                        }
                    }

                    if (state.projection.completed.isNotEmpty()) {
                        item(key = "completed_header") {
                            Spacer(Modifier.height(4.dp))
                            CompletedHeaderRow(
                                count = state.projection.completed.size,
                                expanded = state.completedExpanded,
                                onToggle = vm::toggleCompletedExpanded,
                            )
                        }
                        if (state.completedExpanded) {
                            item(key = "completed_card") {
                                CalSectionCard {
                                    state.projection.completed.forEachIndexed { idx, item ->
                                        if (idx > 0) CalInsetDivider(Modifier.padding(start = 52.dp))
                                        TodoListRow(
                                            item = item,
                                            nowMs = state.nowMs,
                                            zone = state.zone,
                                            onClick = { vm.openDetail(item.todo.id) },
                                            onToggleComplete = { vm.toggleComplete(item.todo) },
                                            onToggleCollapse = {},
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    // 只读详情底部抽屉
    state.selectedItem?.let { item ->
        val parentKey = item.todo.parentUid?.takeIf { it.isNotBlank() }?.let { item.todo.calendarId to it }
        val parentTodo = parentKey?.let { state.todoByKey[it] }
        val childCount = item.todo.uid?.takeIf { it.isNotBlank() }
            ?.let { state.childCountByParentKey[item.todo.calendarId to it] } ?: 0
        TodoDetailSheet(
            item = item,
            parentTodo = parentTodo,
            childCount = childCount,
            zone = state.zone,
            onDismiss = {
                vm.closeDetail()
                if (initialTodoId != null) onFinishRequest()
            },
            onCompare = { comparing = item.todo.id },
            onToggleComplete = { vm.toggleComplete(item.todo) },
            onToggleChecklistItem = { vm.toggleChecklistItem(item.todo, it) },
            checklistSaving = state.checklistSaving,
            onEdit = {
                vm.closeDetail()
                onOpenEditor(item.todo.id)
            },
            onDelete = { vm.requestDelete(item.todo) },
        )
        if (state.checklistCompletionPrompt != null) {
            AlertDialog(
                onDismissRequest = vm::dismissChecklistCompletionPrompt,
                title = { Text("清单已全部勾选") },
                text = { Text("是否完成整个待办？") },
                confirmButton = { TextButton(onClick = vm::confirmChecklistCompletion) { Text("完成待办") } },
                dismissButton = { TextButton(onClick = vm::dismissChecklistCompletionPrompt) { Text("暂不") } },
            )
        }
    }

    // 删除二次确认对话框
    state.pendingDeleteTodo?.let { target ->
        AlertDialog(
            onDismissRequest = vm::dismissDeleteDialog,
            title = { Text("删除待办？") },
            text = { Text("将删除「${target.summary.ifBlank { "(无标题)" }}」，并在下次同步时从服务器移除。") },
            confirmButton = {
                TextButton(onClick = vm::confirmDelete) {
                    Text("删除", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = vm::dismissDeleteDialog) { Text("取消") }
            },
        )
    }
}

@Composable
private fun GroupHeaderRow(
    group: TodoDueGroup,
    count: Int,
    collapsed: Boolean,
    onToggle: () -> Unit,
) {
    val isOverdue = group == TodoDueGroup.OVERDUE
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(8.dp))
            .clickable(onClick = onToggle)
            .padding(horizontal = 4.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Icon(
            imageVector = if (collapsed) Icons.Outlined.ChevronRight else Icons.Outlined.ExpandMore,
            contentDescription = if (collapsed) "展开${group.title}" else "收起${group.title}",
            tint = if (isOverdue) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(18.dp),
        )
        Text(
            text = group.title,
            style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
            color = if (isOverdue) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
        )
        Surface(
            shape = RoundedCornerShape(10.dp),
            color = if (isOverdue) MaterialTheme.colorScheme.errorContainer else MaterialTheme.colorScheme.surfaceContainerHigh,
        ) {
            Text(
                text = count.toString(),
                style = MaterialTheme.typography.labelSmall,
                color = if (isOverdue) MaterialTheme.colorScheme.onErrorContainer else MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 7.dp, vertical = 1.dp),
            )
        }
    }
}

@Composable
private fun CompletedHeaderRow(
    count: Int,
    expanded: Boolean,
    onToggle: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(8.dp))
            .clickable(onClick = onToggle)
            .padding(horizontal = 4.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Icon(
            imageVector = if (expanded) Icons.Outlined.ExpandMore else Icons.Outlined.ChevronRight,
            contentDescription = if (expanded) "收起已完成" else "展开已完成",
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(18.dp),
        )
        Text(
            text = "已完成",
            style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Medium),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Surface(
            shape = RoundedCornerShape(10.dp),
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
        ) {
            Text(
                text = count.toString(),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 7.dp, vertical = 1.dp),
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun TodoListRow(
    item: TodoTreeItem,
    nowMs: Long,
    zone: java.time.ZoneId,
    onClick: () -> Unit,
    onToggleComplete: () -> Unit,
    onToggleCollapse: () -> Unit,
) {
    val todo = item.todo
    val completed = todo.isCompletedOrCancelled()
    val accent = CalendarColors.parse(item.calendar?.effectiveColor)
    val priority = TodoPriorityLevel.fromRfc(todo.priority)
    val dueLabel = formatTodoDueLabel(todo, nowMs, zone)
    val isOverdue = !completed && item.dueGroup == TodoDueGroup.OVERDUE
    val isReadonly = item.calendar?.isReadonly == true
    val canToggle = !isReadonly && !todo.isQuarantined
    val syncBadge = formatTodoSyncBadge(todo)

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(
                start = (4 + item.indentLevel * 18).dp,
                end = 12.dp,
                top = 6.dp,
                bottom = 6.dp,
            ),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (item.indentLevel > 0) {
            Box(
                Modifier
                    .width(2.dp)
                    .height(28.dp)
                    .clip(RoundedCornerShape(1.dp))
                    .background(accent.copy(alpha = 0.35f)),
            )
            Spacer(Modifier.width(4.dp))
        }
        Checkbox(
            checked = completed,
            onCheckedChange = { if (canToggle) onToggleComplete() },
            enabled = canToggle,
            colors = CheckboxDefaults.colors(
                checkedColor = MaterialTheme.colorScheme.primary,
                uncheckedColor = if (priority == TodoPriorityLevel.HIGH && !completed) {
                    MaterialTheme.colorScheme.error
                } else {
                    accent
                },
            ),
            modifier = Modifier.semantics {
                contentDescription = if (completed) "取消完成 ${todo.summary}" else "完成 ${todo.summary}"
            },
        )
        Column(
            modifier = Modifier.weight(1f).padding(vertical = 2.dp),
            verticalArrangement = Arrangement.spacedBy(3.dp),
        ) {
            Text(
                text = todo.summary.ifBlank { "(无标题)" },
                style = MaterialTheme.typography.bodyLarge.copy(
                    textDecoration = if (completed) TextDecoration.LineThrough else TextDecoration.None,
                ),
                color = if (completed) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                todo.description?.let(TodoChecklist::progress)?.let { progress ->
                    Text(
                        text = "${progress.completed}/${progress.total}",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (item.calendar != null) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Box(Modifier.size(7.dp).clip(CircleShape).background(accent))
                        Text(
                            text = item.calendar.displayName,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                if (dueLabel != null) {
                    Text(
                        text = dueLabel,
                        style = MaterialTheme.typography.labelSmall.copy(
                            fontWeight = if (isOverdue) FontWeight.SemiBold else FontWeight.Normal,
                        ),
                        color = if (isOverdue) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (priority != TodoPriorityLevel.NONE && !completed) {
                    MiniBadge(
                        text = priority.label,
                        container = priorityColor(priority).copy(alpha = 0.14f),
                        content = priorityColor(priority),
                    )
                }
                if (!todo.rrule.isNullOrBlank()) {
                    Icon(
                        imageVector = Icons.Outlined.Repeat,
                        contentDescription = "重复任务",
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(14.dp),
                    )
                }
                item.depthBadge?.let { badge ->
                    MiniBadge(
                        text = badge,
                        container = MaterialTheme.colorScheme.surfaceContainerHighest,
                        content = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (item.isOrphan) {
                    MiniBadge(
                        text = "父任务缺失",
                        container = MaterialTheme.colorScheme.surfaceContainerHighest,
                        content = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (item.isCollapsed && item.totalDescendantCount > 0) {
                    MiniBadge(
                        text = "已收起 ${item.totalDescendantCount} 项",
                        container = MaterialTheme.colorScheme.secondaryContainer,
                        content = MaterialTheme.colorScheme.onSecondaryContainer,
                    )
                }
                if (todo.isQuarantined) {
                    MiniBadge(
                        text = "只读隔离",
                        container = MaterialTheme.colorScheme.errorContainer,
                        content = MaterialTheme.colorScheme.onErrorContainer,
                    )
                } else if (syncBadge != null) {
                    val isError = todo.syncStatus == ResourceSyncStatus.CONFLICT || todo.syncStatus == ResourceSyncStatus.ERROR
                    MiniBadge(
                        text = syncBadge,
                        container = if (isError) MaterialTheme.colorScheme.errorContainer else MaterialTheme.colorScheme.secondaryContainer,
                        content = if (isError) MaterialTheme.colorScheme.onErrorContainer else MaterialTheme.colorScheme.onSecondaryContainer,
                    )
                }
            }
        }
        if (item.hasChildren) {
            IconButton(onClick = onToggleCollapse, modifier = Modifier.size(36.dp)) {
                Icon(
                    imageVector = if (item.isCollapsed) Icons.Outlined.ChevronRight else Icons.Outlined.ExpandMore,
                    contentDescription = if (item.isCollapsed) "展开子任务" else "收起子任务",
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(20.dp),
                )
            }
        }
    }
}

@Composable
private fun MiniBadge(text: String, container: Color, content: Color) {
    Surface(
        shape = RoundedCornerShape(5.dp),
        color = container,
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelSmall,
            color = content,
            modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp),
        )
    }
}

@Composable
private fun EmptyTodosState(modifier: Modifier = Modifier) {
    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Icon(
            Icons.Outlined.CheckCircleOutline,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(48.dp),
        )
        Spacer(Modifier.height(12.dp))
        Text("暂无待办任务", style = MaterialTheme.typography.titleMedium)
        Spacer(Modifier.height(6.dp))
        Text(
            "点击右下角 + 按钮创建第一条待办。",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}
