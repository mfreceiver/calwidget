package cn.vectory.calwidget.ui.settings

import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import cn.vectory.calwidget.core.model.CalendarColor
import cn.vectory.calwidget.core.sync.ListTarget

@Composable
fun TodoListsScreen(
    onBack: () -> Unit,
    onOpenSync: () -> Unit,
    onOpenCalendar: (String) -> Unit,
    modifier: Modifier = Modifier,
    viewModel: TodoListsViewModel = hiltViewModel(),
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val status by viewModel.status.collectAsStateWithLifecycle()
    val snackbarHostState = remember { SnackbarHostState() }
    val lifecycleOwner = LocalLifecycleOwner.current
    var createDialog by rememberSaveable { mutableStateOf(false) }
    var dialogName by rememberSaveable { mutableStateOf("") }
    var reviewRename by remember { mutableStateOf<TodoListRow?>(null) }
    var renameTarget by remember { mutableStateOf<ListTarget?>(null) }
    var paletteFor by rememberSaveable { mutableStateOf<String?>(null) }
    var observedGeneration by rememberSaveable { mutableStateOf<Int?>(null) }
    var generationInitialized by rememberSaveable { mutableStateOf(false) }

    LaunchedEffect(state.message) {
        val message = state.message ?: return@LaunchedEffect
        snackbarHostState.showSnackbar(message)
        if (viewModel.state.value.message == message) viewModel.consumeMessage()
    }
    LaunchedEffect(status.accountGeneration) {
        val generation = status.accountGeneration
        if (!generationInitialized) {
            generationInitialized = true
            observedGeneration = generation
        } else if (observedGeneration != generation) {
            createDialog = false
            dialogName = ""
            renameTarget = null
            reviewRename = null
            paletteFor = null
            observedGeneration = generation
        }
    }
    LaunchedEffect(state.rows, paletteFor) {
        val id = paletteFor ?: return@LaunchedEffect
        if (state.rows.none { it.calendar.id == id && !it.calendar.remoteMissing }) {
            paletteFor = null
        }
    }
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) viewModel.refresh()
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    SettingsScaffold(
        title = "清单管理",
        onBack = onBack,
        modifier = modifier,
        snackbarHostState = snackbarHostState,
    ) {
        TodoListsContent(
            state = state,
            status = status,
            actions = viewModel,
            onOpenCalendar = onOpenCalendar,
            onOpenSync = onOpenSync,
            onCreate = {
                dialogName = "待办"
                createDialog = true
            },
            onRename = { target ->
                val row = state.rows.firstOrNull { it.calendar.id == target.calendarId }
                if (row != null && row.target == target) {
                    renameTarget = target
                    dialogName = target.displayName
                }
            },
            onPickColor = { paletteFor = it },
            onReviewRename = { reviewRename = it },
        )
    }

    if (createDialog) {
        val duplicate = state.rows.any { it.calendar.displayName == dialogName.trim() }
        TodoListNameDialog(
            name = dialogName,
            creating = true,
            duplicate = duplicate && dialogName.isNotBlank(),
            busy = state.busy || status.writing,
            onChange = { dialogName = it },
            onConfirm = {
                if (!state.busy && !status.writing && !status.loading &&
                    state.settings.todosServerSyncEnabled && state.settings.pendingTodoListCreate == null
                ) {
                    viewModel.createList(dialogName)
                    createDialog = false
                }
            },
            onDismiss = { createDialog = false },
        )
    }
    renameTarget?.let { target ->
        val stillValid = state.settings.todosServerSyncEnabled && state.rows.any {
            it.calendar.id == target.calendarId &&
                it.target == target && it.pendingRename == null &&
                !it.calendar.remoteMissing &&
                !it.calendar.isReadonly &&
                it.calendar.declaredComponents == cn.vectory.calwidget.core.model.Calendar.DeclaredComponents.VTODO_ONLY
        }
        val duplicate = state.rows.any {
            it.calendar.id != target.calendarId && it.calendar.displayName == dialogName.trim()
        }
        TodoListNameDialog(
            name = dialogName,
            creating = false,
            originalName = target.displayName,
            duplicate = duplicate && dialogName.isNotBlank(),
            busy = state.busy || status.writing,
            onChange = { dialogName = it },
            onConfirm = {
                if (stillValid && !state.busy && !status.writing && !status.loading) {
                    viewModel.renameList(target, dialogName)
                }
                renameTarget = null
            },
            onDismiss = { renameTarget = null },
        )
    }
    reviewRename?.let { row ->
        val current = state.rows.any { it.target == row.target && it.pendingRename == row.pendingRename }
        TodoListConfirmation(
            title = "核对『${row.target.displayName}』的改名结果？",
            text = "将重新读取服务器名称。若仍未改为『${row.pendingRename?.desiredName}』，将放弃本机的改名记录。服务器可能稍后才完成改名。",
            busy = state.busy || status.writing || status.loading,
            onConfirm = {
                if (current) viewModel.dismissRename(row)
                reviewRename = null
            },
            onDismiss = { reviewRename = null },
            confirmLabel = "核对并结束",
            dismissLabel = "继续等待",
        )
    }
    state.confirmingRemoval?.let { row ->
        TodoListConfirmation(
            title = "移除『${row.target.displayName}』的本地副本？",
            text = "服务器上已找不到此清单。移除后，本机的 ${row.taskCount} 项任务将永久删除。不会修改服务器或其他设备。",
            busy = state.busy || status.writing || status.loading,
            onConfirm = viewModel::confirmRemoval,
            onDismiss = viewModel::cancelRemoval,
            confirmLabel = "移除本地副本",
            dismissLabel = "保留副本",
        )
    }
    state.confirmingDelete?.let { target ->
        TodoListConfirmation(
            title = "永久删除空清单『${target.displayName}』？",
            text = "服务器和其他设备上的清单也会删除，无法撤销。\n删除期间请勿在其他设备添加任务",
            busy = state.busy || status.writing,
            onConfirm = viewModel::confirmDelete,
            onDismiss = viewModel::cancelDelete,
            confirmLabel = "删除",
        )
    }
    status.confirmingDisable?.let { target ->
        TodoListConfirmation(
            text = "关闭后将隐藏此清单的待办并取消待办提醒，保留本地任务，不影响日程",
            busy = state.busy || status.writing,
            onConfirm = viewModel::confirmCompatibility,
            onDismiss = viewModel::cancelCompatibility,
            confirmLabel = "停止用于待办",
        )
    }
    status.confirmingEnable?.let { target ->
        TodoListConfirmation(
            text = "将允许在『${target.displayName}』中新建待办，并同步到服务器。",
            busy = state.busy || status.writing,
            onConfirm = viewModel::confirmCompatibility,
            onDismiss = viewModel::cancelCompatibility,
            confirmLabel = "允许新建",
        )
    }
    if (status.confirmingAbandon) {
        val pendingName = state.settings.pendingTodoListCreate?.name.orEmpty()
        TodoListConfirmation(
            title = "放弃创建『$pendingName』？",
            text = "仅清除本机的创建记录。服务器上的集合和本机已有数据都会保留。如果稍后重新创建，可能出现两个同名清单。",
            busy = state.busy || status.writing,
            onConfirm = viewModel::confirmAbandonPendingCreate,
            onDismiss = viewModel::cancelAbandonPendingCreate,
            confirmLabel = "放弃此次创建",
        )
    }
    paletteFor?.let { id ->
        val row = state.rows.firstOrNull { it.calendar.id == id && !it.calendar.remoteMissing }
        if (row != null) {
            ColorPaletteDialog(
                current = CalendarColor.effectiveHex(row.calendar.localColor, row.calendar.remoteColor),
                hasLocalOverride = row.calendar.localColor != null,
                onPick = { hex ->
                    if (!state.busy && !status.writing) viewModel.setColor(id, hex)
                    paletteFor = null
                },
                onReset = {
                    if (!state.busy && !status.writing) viewModel.setColor(id, null)
                    paletteFor = null
                },
                onDismiss = { paletteFor = null },
                hint = "选择后仅影响本机显示，不会修改服务器上的清单颜色。",
                resetLabel = "恢复远端颜色",
            )
        }
    }
}
