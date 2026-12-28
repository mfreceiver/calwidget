package cn.vectory.calwidget.ui.settings

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.provider.ContactsContract
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import cn.vectory.calwidget.core.sync.SyncRunState
import cn.vectory.calwidget.syncadapter.ContactsSystemSyncStatus
import cn.vectory.calwidget.ui.contacts.ContactConflictSheet
import cn.vectory.calwidget.ui.onboarding.hasContactsPermissions
import cn.vectory.calwidget.ui.navigation.Routes
import kotlinx.coroutines.launch
import java.time.ZoneId

/**
 * 同步页（docs/REQUIREMENTS.md §7、§9.2 & §13.6.2）：
 * - 最近一次同步状态 + 多类别待上传与冲突中心；
 * - 「同步内容」卡片（含 7 项诊断状态、系统账户设置与系统联系人快捷入口）；
 * - 「立即同步」/「重置同步状态」（二次确认）。
 * - [focus]（契约 §6，`Routes.settingsSync(focus)`）：进入时把对应卡片定位到可见位置，只定位一次；未知值忽略。
 */
@Composable
fun SyncSettingsScreen(
    onBack: () -> Unit,
    onOpenConflicts: (eventId: String) -> Unit,
    onOpenAccount: () -> Unit,
    modifier: Modifier = Modifier,
    onOpenTodos: () -> Unit = {},
    onOpenContacts: () -> Unit = {},
    focus: String? = null,
    viewModel: SyncSettingsViewModel = hiltViewModel(),
    onOpenTodoSettings: () -> Unit = {},
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()
    val snackbarHostState = remember { SnackbarHostState() }
    val state by viewModel.ui.collectAsStateWithLifecycle()
    var confirmFullResync by rememberSaveable { mutableStateOf(false) }
    var showContactConflicts by rememberSaveable { mutableStateOf(false) }
    var permissionHint by rememberSaveable { mutableStateOf<String?>(null) }

    // 契约 §6：带 focus 进入时把对应卡片滚到可见位置；只定位一次（配置变更 / 从子页返回后不重复），未知值忽略。
    // 定位必须同时等两件事：状态已加载（通讯录系统状态快照已到，或读取已失败）且目标节点已完成布局——
    // 首帧目标尚未挂载时 bringIntoView 无处可滚，定位请求却会被白白消耗；contact_conflicts 在确无冲突时落在稳定落点。
    val focusKey = focus?.takeIf { it in Routes.SYNC_FOCUSES }
    val locateRequester = remember(focusKey) { BringIntoViewRequester() }
    val locator = remember(focusKey) { SyncFocusLocator(requested = focusKey != null) }
    var targetLaidOut by remember(focusKey) { mutableStateOf(false) }
    val stateLoaded = state.contactsSystemStatus != null || state.readFailed
    LaunchedEffect(focusKey, stateLoaded, targetLaidOut) {
        if (locator.consume(stateLoaded, targetLaidOut)) {
            locateRequester.bringIntoView()
        }
    }
    val locate: (String) -> Modifier = { key ->
        if (focusKey == key) {
            Modifier
                .onGloballyPositioned { if (it.isAttached) targetLaidOut = true }
                .bringIntoViewRequester(locateRequester)
        } else {
            Modifier
        }
    }

    // 冲突消解结果提示（一次性 Snackbar）
    val conflictMessage = state.message
    LaunchedEffect(conflictMessage) {
        if (conflictMessage != null) {
            snackbarHostState.showSnackbar(conflictMessage)
            viewModel.consumeMessage()
        }
    }

    val contactsPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions(),
    ) { grants ->
        val granted = grants[Manifest.permission.READ_CONTACTS] == true &&
            grants[Manifest.permission.WRITE_CONTACTS] == true
        if (granted) {
            permissionHint = null
            viewModel.setContactsSystemSync(true)
        } else {
            permissionHint = "未授予通讯录读写权限，已保持「同步到系统」关闭。"
            viewModel.setContactsSystemSync(false)
        }
    }

    LaunchedEffect(Unit) { viewModel.refresh() }

    // 回到前台时主动对账系统账户与同步开关位。
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) viewModel.refresh()
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    // 注册主线程 SyncStatusObserver，实时响应系统设置中的同步位变化。
    DisposableEffect(viewModel) {
        val handle = viewModel.registerSyncStatusObserver()
        onDispose { viewModel.unregisterSyncStatusObserver(handle) }
    }

    SettingsScaffold(
        title = "同步",
        onBack = onBack,
        modifier = modifier,
        snackbarHostState = snackbarHostState,
    ) {
        SyncStatusCard(
            state = state,
            onOpenAccount = onOpenAccount,
            onSync = { viewModel.syncNow(reset = false) },
            onReset = { confirmFullResync = true },
            showConflicts = focusKey == Routes.FOCUS_CONTACT_CONFLICTS,
            onOpenConflicts = onOpenConflicts,
            onOpenTodos = onOpenTodos,
            onOpenContacts = onOpenContacts,
            onOpenSystemContacts = {
                openSystemContacts(context) { msg -> scope.launch { snackbarHostState.showSnackbar(msg) } }
            },
            onOpenContactConflicts = { showContactConflicts = true },
            locate = locate,
        )
        SuiteSyncCategoriesCard(
            state = state,
            permissionHint = permissionHint,
            locate = locate,
            onCalendarServerSync = viewModel::setCalendarServerSync,
            onContactsServerSync = { enabled ->
                permissionHint = null
                viewModel.setContactsServerSync(enabled)
            },
            onContactsSystemSync = { enabled ->
                if (!enabled) {
                    permissionHint = null
                    viewModel.setContactsSystemSync(false)
                } else if (hasContactsPermissions(context)) {
                    permissionHint = null
                    viewModel.setContactsSystemSync(true)
                } else {
                    contactsPermissionLauncher.launch(
                        arrayOf(
                            Manifest.permission.READ_CONTACTS,
                            Manifest.permission.WRITE_CONTACTS,
                        ),
                    )
                }
            },
            onTodosServerSync = viewModel::setTodosServerSync,
            onOpenSystemAccountSettings = {
                openSystemSyncSettings(context) { msg -> scope.launch { snackbarHostState.showSnackbar(msg) } }
            },
            onOpenSystemContacts = {
                openSystemContacts(context) { msg -> scope.launch { snackbarHostState.showSnackbar(msg) } }
            },
            showDiagnosticsInitially = shouldExpandContactDiagnostics(focusKey),
            onOpenTodoSettings = onOpenTodoSettings,
        )
    }

    if (confirmFullResync) {
        AlertDialog(
            onDismissRequest = { confirmFullResync = false },
            title = { Text("重置同步状态") },
            text = { Text("将重新检查服务器上的全部数据。本机数据、${state.pendingCount} 项待上传的修改和冲突记录都会保留。") },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirmFullResync = false
                        viewModel.syncNow(reset = true)
                    },
                ) { Text("继续") }
            },
            dismissButton = { TextButton(onClick = { confirmFullResync = false }) { Text("取消") } },
        )
    }

    if (showContactConflicts && state.contactConflictItems.isNotEmpty()) {
        ContactConflictSheet(
            items = state.contactConflictItems,
            busy = state.resolvingConflictId != null,
            onResolve = { item, keepLocal -> viewModel.resolveContactConflict(item.id, keepLocal) },
            onDismiss = { showContactConflicts = false },
        )
    }
}

internal fun shouldExpandContactDiagnostics(focus: String?): Boolean = focus == Routes.FOCUS_CONTACT_DIAGNOSTICS

/** 同步类别与系统接管卡片：三类数据双层开关 + 通讯录 7 项状态诊断 + 系统快捷入口。 */
@Composable
internal fun SuiteSyncCategoriesCard(
    state: SyncUiState,
    permissionHint: String?,
    onCalendarServerSync: (Boolean) -> Unit,
    onContactsServerSync: (Boolean) -> Unit,
    onContactsSystemSync: (Boolean) -> Unit,
    onTodosServerSync: (Boolean) -> Unit,
    onOpenSystemAccountSettings: () -> Unit,
    onOpenSystemContacts: () -> Unit,
    showDiagnosticsInitially: Boolean = false,
    onOpenTodoSettings: () -> Unit = {},
    locate: (String) -> Modifier = { Modifier },
) {
    val settings = state.settings
    val status = state.contactsSystemStatus
    var showDiagnostics by rememberSaveable(showDiagnosticsInitially) { mutableStateOf(showDiagnosticsInitially) }
    SettingsCardGroup(contentPadding = PaddingValues(bottom = 8.dp)) {
        SettingsSectionHeader("同步内容")
        SwitchRow(
            title = "同步日程",
            checked = settings.calendarServerSyncEnabled,
            onCheckedChange = onCalendarServerSync,
        )
        SwitchRow(
            title = "同步待办",
            checked = settings.todosServerSyncEnabled,
            onCheckedChange = onTodosServerSync,
            modifier = locate(Routes.FOCUS_TODOS),
        )
        SwitchRow(
            title = "同步通讯录",
            checked = settings.contactsServerSyncEnabled,
            onCheckedChange = onContactsServerSync,
            modifier = locate(Routes.FOCUS_CONTACTS),
        )
        SwitchRow(
            title = "同步到系统通讯录",
            subtitle = when {
                !settings.contactsServerSyncEnabled -> "请先开启通讯录同步"
                !settings.effectiveContactsSystemSyncEnabled -> "开启时需要通讯录权限"
                status?.runtimePermissionGranted == false -> "请在系统设置中允许访问通讯录"
                status?.isEffectivelyActive != true -> "系统同步尚未就绪，请查看详情"
                !status.masterSyncAuto || !status.systemSyncAuto -> "自动同步已关闭，可手动同步"
                else -> "可在系统联系人和电话应用中使用"
            },
            checked = settings.effectiveContactsSystemSyncEnabled,
            enabled = settings.contactsServerSyncEnabled,
            onCheckedChange = onContactsSystemSync,
        )
        if (permissionHint != null) {
            SettingsHint(permissionHint, color = MaterialTheme.colorScheme.error)
        }
        if (status?.needsReconcileHint == true && !showDiagnostics) {
            SettingsHint("通讯录同步设置需要核对", color = MaterialTheme.colorScheme.error)
        }
        SettingsButtonRow {
            TextButton(onClick = onOpenTodoSettings) { Text("待办设置") }
            TextButton(onClick = { showDiagnostics = !showDiagnostics }, modifier = locate(Routes.FOCUS_CONTACT_DIAGNOSTICS)) {
                Text(if (showDiagnostics) "收起通讯录同步详情" else "通讯录同步详情")
            }
        }
        if (showDiagnostics) {
            if (status != null) ContactsDiagnosticsBlock(status)
            SettingsButtonRow {
                OutlinedButton(onClick = onOpenSystemAccountSettings) { Text("系统账户设置") }
                if (settings.effectiveContactsSystemSyncEnabled || status?.isEffectivelyActive == true) {
                    OutlinedButton(onClick = onOpenSystemContacts) { Text("系统联系人") }
                }
            }
        }
    }
}

@Composable
private fun ContactsDiagnosticsBlock(status: ContactsSystemSyncStatus, modifier: Modifier = Modifier) {
    val syncableLabel = when (status.isSyncable) {
        1 -> "可同步"
        0 -> "不可同步"
        else -> "未知"
    }
    Column(
        modifier = modifier.padding(horizontal = 16.dp, vertical = 4.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Text(
            text = "通讯录系统同步诊断",
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            text = "通讯录同步：${if (status.serverSyncEnabled) "开" else "关"} · 同步到系统：${if (status.systemSyncRequested) "开" else "关"}",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            text = "系统账户：${if (status.accountExists) "已建立" else "未建立"} · 状态：$syncableLabel · 自动同步：${if (status.systemSyncAuto) "开" else "关"}",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            text = "联系人权限：${if (status.runtimePermissionGranted) "已授予" else "未授予"} · 系统总同步：${if (status.masterSyncAuto) "开" else "关"}",
            style = MaterialTheme.typography.bodySmall,
            color = if (status.systemSyncRequested && !status.runtimePermissionGranted) {
                MaterialTheme.colorScheme.error
            } else {
                MaterialTheme.colorScheme.onSurfaceVariant
            },
        )
        if (status.needsReconcileHint) {
            Text(
                text = "应用与系统的通讯录同步设置不一致，将在下次同步或返回应用时核对。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
            )
        }
    }
}

/** 状态卡片：上次同步时间 / 问题描述 / 分类别待上传数 / 全类别冲突中心。 */
@Composable
internal fun SyncStatusCard(
    state: SyncUiState,
    onOpenAccount: () -> Unit,
    onSync: () -> Unit,
    onReset: () -> Unit,
    showConflicts: Boolean,
    onOpenConflicts: (eventId: String) -> Unit,
    onOpenTodos: () -> Unit,
    onOpenContacts: () -> Unit,
    onOpenSystemContacts: () -> Unit,
    onOpenContactConflicts: () -> Unit,
    locate: (String) -> Modifier = { Modifier },
) {
    var showDetails by rememberSaveable { mutableStateOf(false) }
    SettingsCardGroup(contentPadding = PaddingValues(vertical = 8.dp)) {
        SettingsSectionHeader("同步状态")
        if (state.isSyncing) SettingsProgress(visible = true)
        if (state.readFailed) SettingsHint("无法读取本地同步状态", color = MaterialTheme.colorScheme.error)
        val diagnostics = state.diagnostics
        val zone = ZoneId.systemDefault()
        SettingsHint(
            when {
                state.isSyncing -> if (state.runState == SyncRunState.RESETTING) "正在重新检查全部数据…" else "正在同步…"
                !state.hasAccount -> "添加账户后即可同步"
                diagnostics.resetPending && diagnostics.attemptMs == null -> "等待联网后重新同步"
                else -> diagnostics.successMs?.let { "上次成功 ${SyncReportSummary.formatSyncTime(it, zone)}" } ?: "尚未成功同步"
            },
        )
        if (diagnostics.hasProblems && !state.isSyncing) {
            SettingsHint("上次同步未完成，请查看同步详情。", color = MaterialTheme.colorScheme.error)
        }
        val pendingBreakdown = buildList {
            if (state.eventPendingCount > 0) add("日程 ${state.eventPendingCount}")
            if (state.todoPendingCount > 0) add("待办 ${state.todoPendingCount}")
            if (state.contactPendingCount > 0) add("联系人 ${state.contactPendingCount}")
        }
        val pendingSuffix = if (pendingBreakdown.isEmpty()) "" else "（${pendingBreakdown.joinToString(" · ")}）"
        if (state.pendingCount > 0 && !showDetails) SettingsHint("待上传 ${state.pendingCount} 项")
        SettingsButtonRow {
            if (state.hasAccount) {
                Button(onClick = onSync, enabled = !state.isSyncing) { Text("立即同步") }
            } else {
                Button(onClick = onOpenAccount) { Text("添加账户") }
            }
            TextButton(onClick = { showDetails = !showDetails }) { Text(if (showDetails) "收起同步详情" else "同步详情") }
        }
        if (showDetails) {
            diagnostics.attemptMs?.let { SettingsHint("上次尝试 ${SyncReportSummary.formatSyncTime(it, zone)}") }
            SettingsHint("待上传 ${state.pendingCount} 项$pendingSuffix")
            SettingsHint("日程和待办只在本应用及桌面挂件中显示，不会写入系统日历或系统待办。")
            SyncReportSummary.reasons(diagnostics).forEach { reason ->
                SettingsHint(reason, color = MaterialTheme.colorScheme.error)
            }
            if (state.hasAccount) {
                SettingsHint("应用每小时尝试自动同步一次。")
                SettingsButtonRow {
                    OutlinedButton(onClick = onReset, enabled = !state.isSyncing) { Text("重置同步状态") }
                }
            }
        }
        // 确无冲突时联系人冲突行不挂载：为 contact_conflicts 定位提供稳定落点（标题行）。
        if (state.totalConflictCount == 0 && (showDetails || showConflicts)) SettingsHint("没有冲突", modifier = locate(Routes.FOCUS_CONTACT_CONFLICTS))
    }

    if (state.totalConflictCount == 0) return

    SettingsCardGroup(
        containerColor = MaterialTheme.colorScheme.errorContainer,
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
    ) {
        Text(
            text = "冲突中心（共 ${state.totalConflictCount} 项）",
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onErrorContainer,
            modifier = Modifier
                .padding(bottom = 4.dp)
                .then(if (state.contactConflictCount > 0) Modifier else locate(Routes.FOCUS_CONTACT_CONFLICTS)),
        )
        val eventConflictId = state.firstConflictId
        if (state.conflictCount > 0 && eventConflictId != null) {
            ConflictSummaryRow(
                label = "日程冲突 ${state.conflictCount} 项",
                actionLabel = "查看冲突",
                onAction = { onOpenConflicts(eventConflictId) },
            )
        }
        if (state.todoConflictCount > 0) {
            ConflictSummaryRow(
                label = "待办冲突 ${state.todoConflictCount} 项" +
                    if (state.settings.todosServerSyncEnabled) "" else "，请先在本页开启待办同步",
                actionLabel = if (state.settings.todosServerSyncEnabled) "处理待办冲突" else null,
                onAction = onOpenTodos,
            )
        }
        if (state.contactConflictCount > 0) {
            val sysNote = if (state.contactSystemConflictCount > 0) "（含系统联系人 ${state.contactSystemConflictCount} 项）" else ""
            val takenOver = state.settings.effectiveContactsSystemSyncEnabled
            ConflictSummaryRow(
                label = "联系人冲突 ${state.contactConflictCount} 项$sysNote",
                actionLabel = if (state.contactConflictItems.isNotEmpty()) "选择保留版本" else "查看冲突",
                onAction = onOpenContactConflicts,
                secondaryActionLabel = when {
                    takenOver -> "系统联系人"
                    state.settings.contactsServerSyncEnabled -> "通讯录"
                    else -> null
                },
                onSecondaryAction = if (takenOver) onOpenSystemContacts else onOpenContacts,
                modifier = locate(Routes.FOCUS_CONTACT_CONFLICTS),
            )
        }
    }
}

@Composable
private fun ConflictSummaryRow(
    label: String,
    actionLabel: String?,
    onAction: () -> Unit,
    modifier: Modifier = Modifier,
    secondaryActionLabel: String? = null,
    onSecondaryAction: () -> Unit = {},
) {
    Row(
        modifier = modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onErrorContainer,
            modifier = Modifier.weight(1f),
        )
        if (actionLabel != null) {
            TextButton(
                onClick = onAction,
                colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.onErrorContainer),
            ) { Text(actionLabel) }
        }
        if (secondaryActionLabel != null) {
            TextButton(
                onClick = onSecondaryAction,
                colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.onErrorContainer),
            ) { Text(secondaryActionLabel) }
        }
    }
}

/** 打开系统「账户与同步」设置；系统入口不可用时经 [onError] 提示（通讯录设置页复用）。 */
internal fun openSystemSyncSettings(context: Context, onError: (String) -> Unit) {
    try {
        context.startActivity(Intent(Settings.ACTION_SYNC_SETTINGS))
    } catch (e: ActivityNotFoundException) {
        onError("当前系统无法直接打开账户同步设置")
    }
}

/** 打开系统联系人应用；系统入口不可用时经 [onError] 提示（通讯录设置页复用）。 */
internal fun openSystemContacts(context: Context, onError: (String) -> Unit) {
    try {
        context.startActivity(Intent(Intent.ACTION_VIEW, ContactsContract.Contacts.CONTENT_URI))
    } catch (e: ActivityNotFoundException) {
        onError("未找到可用的系统联系人应用")
    }
}
