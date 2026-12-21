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
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Switch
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
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import cn.vectory.calwidget.core.sync.SyncRunState
import cn.vectory.calwidget.syncadapter.ContactsSystemSyncStatus
import cn.vectory.calwidget.ui.onboarding.OnboardingPrefs
import cn.vectory.calwidget.ui.contacts.ContactConflictSheet
import cn.vectory.calwidget.ui.onboarding.OnboardingSyncMatrixSheet
import cn.vectory.calwidget.ui.onboarding.hasContactsPermissions
import cn.vectory.calwidget.ui.navigation.Routes
import kotlinx.coroutines.launch
import java.time.ZoneId

/**
 * 同步页（docs/REQUIREMENTS.md §7、§9.2 & §13.6.2）：
 * - 最近一次同步状态 + 多类别待上传与冲突中心；
 * - 「同步类别与系统接管」卡片（含 7 项诊断状态、系统账户设置与系统联系人快捷入口）；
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
    var showMatrixSheet by rememberSaveable { mutableStateOf(false) }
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
            onOpenMatrixGuide = { showMatrixSheet = true },
            onOpenTodoSettings = onOpenTodoSettings,
        )
        SettingsCardGroup(contentPadding = PaddingValues(bottom = 8.dp)) {
            SettingsSectionHeader("同步操作")
            if (state.isSyncing) {
                SettingsProgress(visible = true)
                SettingsHint(if (state.runState == SyncRunState.RESETTING) "正在核对远端集合…" else "正在同步…")
            }
            if (state.diagnostics.resetPending && !state.isSyncing && state.diagnostics.attemptMs == null) {
                SettingsHint("重置已准备，等待联网")
            }
            if (!state.hasAccount) {
                SettingsHint("请先配置账户")
                SettingsButtonRow { Button(onClick = onOpenAccount) { Text("前往账户设置") } }
            }
            SettingsButtonRow {
                Button(onClick = { viewModel.syncNow(reset = false) }, enabled = state.hasAccount && !state.isSyncing) {
                    Text("立即同步")
                }
                OutlinedButton(
                    onClick = { confirmFullResync = true },
                    enabled = state.hasAccount && !state.isSyncing,
                ) { Text("重置同步状态") }
            }
            SettingsHint("同步每小时在后台自动进行一次，也可以在这里手动触发。")
        }
    }

    if (confirmFullResync) {
        AlertDialog(
            onDismissRequest = { confirmFullResync = false },
            title = { Text("重置同步状态") },
            text = { Text("将重新核对远端集合。保留本地数据、待上传的 ${state.pendingCount} 项修改和冲突记录。") },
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

    if (showMatrixSheet) {
        OnboardingSyncMatrixSheet(
            settings = state.settings,
            onUpdateSettings = viewModel::updateSuiteSettings,
            onDismiss = {
                OnboardingPrefs.markSyncMatrixDone(context)
                showMatrixSheet = false
            },
            onConfirm = {
                OnboardingPrefs.markSyncMatrixDone(context)
                showMatrixSheet = false
            },
        )
    }
}

/** 同步类别与系统接管卡片：三类数据双层开关 + 通讯录 7 项状态诊断 + 系统快捷入口。 */
@Composable
private fun SuiteSyncCategoriesCard(
    state: SyncUiState,
    permissionHint: String?,
    onCalendarServerSync: (Boolean) -> Unit,
    onContactsServerSync: (Boolean) -> Unit,
    onContactsSystemSync: (Boolean) -> Unit,
    onTodosServerSync: (Boolean) -> Unit,
    onOpenSystemAccountSettings: () -> Unit,
    onOpenSystemContacts: () -> Unit,
    onOpenMatrixGuide: () -> Unit,
    onOpenTodoSettings: () -> Unit = {},
    locate: (String) -> Modifier = { Modifier },
) {
    val settings = state.settings
    val status = state.contactsSystemStatus
    val diagnosticsStatus = status?.takeIf { settings.contactsServerSyncEnabled || it.accountExists }
    SettingsCardGroup(contentPadding = PaddingValues(bottom = 8.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(end = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            SettingsSectionHeader("同步类别与系统接管", modifier = Modifier.weight(1f))
            TextButton(onClick = onOpenMatrixGuide) {
                Text("引导说明")
            }
        }

        // 日历（VEVENT）
        SwitchRow(
            title = "日历（VEVENT）服务器同步",
            subtitle = "系统接管：不接入（私有 SQLite，不申请日历权限）",
            checked = settings.calendarServerSyncEnabled,
            onCheckedChange = onCalendarServerSync,
        )
        SettingsDivider()

        // 通讯录（vCard）
        SwitchRow(
            title = "通讯录（vCard）服务器同步",
            subtitle = if (settings.contactsServerSyncEnabled && !settings.effectiveContactsSystemSyncEnabled) {
                "应用内提供通讯录列表与基础编辑"
            } else {
                "关闭后将自动停用系统通讯录同步"
            },
            checked = settings.contactsServerSyncEnabled,
            onCheckedChange = onContactsServerSync,
            // 诊断块未显示时，contact_diagnostics 定位回退到通讯录开关行
            modifier = locate(Routes.FOCUS_CONTACTS)
                .then(if (diagnosticsStatus != null) Modifier else locate(Routes.FOCUS_CONTACT_DIAGNOSTICS)),
        )
        SwitchRow(
            title = "同步到系统 ContactsContract",
            subtitle = when {
                !settings.contactsServerSyncEnabled -> "请先开启通讯录服务器同步"
                settings.effectiveContactsSystemSyncEnabled -> "系统优先：增删改查交由系统联系人 / 电话应用"
                else -> "开启后按需申请通讯录读写权限"
            },
            checked = settings.effectiveContactsSystemSyncEnabled,
            enabled = settings.contactsServerSyncEnabled,
            onCheckedChange = onContactsSystemSync,
        )
        if (permissionHint != null) {
            SettingsHint(permissionHint, color = MaterialTheme.colorScheme.error)
        }
        if (diagnosticsStatus != null) {
            ContactsDiagnosticsBlock(diagnosticsStatus, modifier = locate(Routes.FOCUS_CONTACT_DIAGNOSTICS))
        }
        SettingsButtonRow {
            OutlinedButton(onClick = onOpenSystemAccountSettings) {
                Text("打开系统账户设置")
            }
            if (settings.effectiveContactsSystemSyncEnabled || status?.isEffectivelyActive == true) {
                OutlinedButton(onClick = onOpenSystemContacts) {
                    Text("打开系统联系人")
                }
            }
        }
        SettingsDivider()

        // 任务（VTODO）
        SwitchRow(
            title = "任务（VTODO）服务器同步",
            subtitle = "优先独立集合，兼容混合集合",
            checked = settings.todosServerSyncEnabled,
            onCheckedChange = onTodosServerSync,
            modifier = locate(Routes.FOCUS_TODOS),
        )
        SettingsButtonRow {
            OutlinedButton(onClick = onOpenTodoSettings) { Text("待办设置") }
        }
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "任务同步到系统",
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f),
                )
                Text(
                    text = "Android 无公开标准任务提供方",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Spacer(Modifier.width(16.dp))
            Switch(checked = false, onCheckedChange = null, enabled = false)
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
            text = "服务器同步：${if (status.serverSyncEnabled) "开" else "关"} · 系统接管请求：${if (status.systemSyncRequested) "开" else "关"}",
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
                text = "检测到应用设置与系统账户同步位不一致，将在下次同步或切回前台时对账。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
            )
        }
    }
}

/** 状态卡片：上次同步时间 / 问题描述 / 分类别待上传数 / 全类别冲突中心。 */
@Composable
private fun SyncStatusCard(
    state: SyncUiState,
    onOpenConflicts: (eventId: String) -> Unit,
    onOpenTodos: () -> Unit,
    onOpenContacts: () -> Unit,
    onOpenSystemContacts: () -> Unit,
    onOpenContactConflicts: () -> Unit,
    locate: (String) -> Modifier = { Modifier },
) {
    SettingsCardGroup(contentPadding = PaddingValues(vertical = 8.dp)) {
        SettingsSectionHeader("最近一次同步")
        if (state.readFailed) SettingsHint("无法读取本地同步状态", color = MaterialTheme.colorScheme.error)
        val diagnostics = state.diagnostics
        val zone = ZoneId.systemDefault()
        SettingsHint(
            when {
                diagnostics.resetPending && diagnostics.attemptMs == null -> "同步状态已重置，等待联网后重新核对"
                else -> diagnostics.attemptMs?.let { "上次尝试 ${SyncReportSummary.formatSyncTime(it, zone)}" } ?: "尚未同步"
            },
        )
        SettingsHint(diagnostics.successMs?.let { "上次成功 ${SyncReportSummary.formatSyncTime(it, zone)}" } ?: "尚无成功记录")
        SyncReportSummary.reasons(diagnostics).forEach { reason ->
            SettingsHint(reason, color = if (diagnostics.hasProblems) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
        }
        val pendingBreakdown = buildList {
            if (state.eventPendingCount > 0) add("日程 ${state.eventPendingCount}")
            if (state.todoPendingCount > 0) add("待办 ${state.todoPendingCount}")
            if (state.contactPendingCount > 0) add("联系人 ${state.contactPendingCount}")
        }
        val pendingSuffix = if (pendingBreakdown.isEmpty()) "" else "（${pendingBreakdown.joinToString(" · ")}）"
        SettingsHint("待上传 ${state.pendingCount} 项$pendingSuffix")
        // 确无冲突时联系人冲突行不挂载：为 contact_conflicts 定位提供稳定落点（标题行）。
        if (state.totalConflictCount == 0) SettingsHint("没有冲突", modifier = locate(Routes.FOCUS_CONTACT_CONFLICTS))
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
                label = "待办冲突 ${state.todoConflictCount} 项",
                actionLabel = if (state.settings.todosServerSyncEnabled) "前往待办" else null,
                onAction = onOpenTodos,
            )
        }
        if (state.contactConflictCount > 0) {
            val sysNote = if (state.contactSystemConflictCount > 0) "（含系统分叉 ${state.contactSystemConflictCount} 项）" else ""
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
    secondaryActionLabel: String? = null,
    onSecondaryAction: () -> Unit = {},
    modifier: Modifier = Modifier,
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
