package cn.vectory.calwidget.ui.settings

import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Contacts
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.ExpandLess
import androidx.compose.material.icons.outlined.ExpandMore
import androidx.compose.material.icons.outlined.ManageAccounts
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Sync
import androidx.compose.material.icons.outlined.Troubleshoot
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import cn.vectory.calwidget.core.model.ContactNameOrder
import cn.vectory.calwidget.core.model.ContactSort
import cn.vectory.calwidget.core.storage.AddressBookRecord
import cn.vectory.calwidget.ui.navigation.Routes
import kotlinx.coroutines.launch

/**
 * 通讯录设置页（契约 §6、DESIGN §14.6「分类设置 → 通讯录」）：状态摘要与「前往同步设置」、地址簿列表（色点、显示、只读、
 * 「重新发现地址簿」）、姓名显示、排序方式，以及打开系统联系人、系统账户设置、同步诊断、冲突中心入口。
 * 显隐与本地配色只影响应用展示，不改变 CardDAV 同步授权、系统联系人同步或远端内容。
 * 系统接管开启时：保留只读操作与诊断入口，应用显示选项（姓名、排序、显隐、配色）置灰并解释。
 */
@Composable
fun ContactSettingsScreen(
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    onOpenSync: (focus: String) -> Unit = {},
    viewModel: ContactSettingsViewModel = hiltViewModel(),
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()
    val state by viewModel.state.collectAsStateWithLifecycle()
    val snackbarHostState = remember { SnackbarHostState() }
    var paletteFor by rememberSaveable { mutableStateOf<String?>(null) }
    val takenOver = state.systemTakenOver
    val showSnackbar: (String) -> Unit = { message -> scope.launch { snackbarHostState.showSnackbar(message) } }

    LaunchedEffect(state.message) {
        val message = state.message ?: return@LaunchedEffect
        snackbarHostState.showSnackbar(message)
        viewModel.consumeMessage()
    }

    // 回到前台（例如从系统账户设置 / 系统联系人返回）时重新读取地址簿与开关状态
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) viewModel.refresh()
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    SettingsScaffold(
        title = "通讯录",
        onBack = onBack,
        modifier = modifier,
        snackbarHostState = snackbarHostState,
        actions = {
            IconButton(
                onClick = viewModel::rediscover,
                enabled = !state.busy && state.settings.contactsServerSyncEnabled,
            ) {
                if (state.busy) {
                    CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                } else {
                    Icon(Icons.Outlined.Refresh, contentDescription = "重新发现地址簿")
                }
            }
        },
    ) {
        SettingsCardGroup {
            SettingsSectionHeader("状态")
            if (state.busy && state.books.isEmpty()) {
                SettingsProgress(visible = true)
            }
            SettingsHint(state.summary)
            if (!state.settings.contactsServerSyncEnabled) {
                SettingsHint("开启通讯录同步后，可以重新发现地址簿。")
            }
            SettingsButtonRow {
                Button(onClick = { onOpenSync(Routes.FOCUS_CONTACTS) }) { Text("前往同步设置") }
            }
            if (takenOver) {
                SettingsHint(
                    "已开启同步到系统通讯录。你仍可设置只读保护和查看诊断。" +
                        "关闭「同步到系统通讯录」后可调整姓名、排序、显示与配色。",
                )
            }
        }
        SettingsCardGroup {
            SettingsSectionHeader("姓名显示")
            NameOrderRow("按显示名（FN）", "使用联系人自带的完整姓名", ContactNameOrder.FN, state, viewModel::setNameOrder, enabled = !takenOver)
            NameOrderRow("姓在前", "示例：张 三", ContactNameOrder.FAMILY_FIRST, state, viewModel::setNameOrder, enabled = !takenOver)
            NameOrderRow("名在前", "示例：三 张", ContactNameOrder.GIVEN_FIRST, state, viewModel::setNameOrder, enabled = !takenOver)
        }
        SettingsCardGroup {
            SettingsSectionHeader("排序方式")
            SortRow("按显示名", ContactSort.DISPLAY, state, viewModel::setSort, enabled = !takenOver)
            SortRow("按姓", ContactSort.FAMILY, state, viewModel::setSort, enabled = !takenOver)
            SortRow("按名", ContactSort.GIVEN, state, viewModel::setSort, enabled = !takenOver)
        }
        SettingsCardGroup {
            SettingsSectionHeader("地址簿")
            if (state.books.isEmpty()) {
                when {
                    state.busy -> SettingsHint("正在读取地址簿…")
                    state.settings.contactsServerSyncEnabled -> {
                        SettingsHint("尚未发现地址簿。")
                        SettingsButtonRow {
                            OutlinedButton(onClick = viewModel::rediscover) { Text("重新发现地址簿") }
                        }
                    }
                    else -> SettingsHint("尚无地址簿，请先开启通讯录同步。")
                }
            }
            state.books.forEachIndexed { index, book ->
                if (index > 0) SettingsDivider(Modifier.padding(start = 68.dp, end = 16.dp))
                key(book.accountId, book.id) {
                    AddressBookDisplayRow(
                        book = book,
                        displayEnabled = !takenOver,
                        onVisible = { viewModel.setVisible(book.id, it) },
                        onPickColor = { paletteFor = book.id },
                        onResetColor = { viewModel.setColor(book.id, null) },
                        onReadonly = { viewModel.setReadonly(book.id, it) },
                    )
                }
            }
        }
        SettingsCardGroup {
            SettingsSectionHeader("系统与诊断")
            SettingsNavRow(
                icon = Icons.Outlined.Contacts,
                title = "打开系统联系人",
                supporting = "在系统通讯录应用中查看",
                onClick = { openSystemContacts(context, showSnackbar) },
            )
            SettingsNavRow(
                icon = Icons.Outlined.ManageAccounts,
                title = "系统账户设置",
                supporting = "管理本应用在系统中的账户与同步开关",
                onClick = { openSystemSyncSettings(context, showSnackbar) },
            )
            SettingsNavRow(
                icon = Icons.Outlined.Troubleshoot,
                title = "同步诊断",
                supporting = "通讯录服务器同步、系统账户与权限状态",
                onClick = { onOpenSync(Routes.FOCUS_CONTACT_DIAGNOSTICS) },
            )
            SettingsNavRow(
                icon = Icons.Outlined.ErrorOutline,
                title = "冲突中心",
                supporting = "处理本地与服务器 / 系统联系人之间的冲突",
                onClick = { onOpenSync(Routes.FOCUS_CONTACT_CONFLICTS) },
            )
            if (!state.settings.contactsServerSyncEnabled) {
                SettingsNavRow(
                    icon = Icons.Outlined.Sync,
                    title = "前往同步设置",
                    supporting = "开启通讯录服务器同步",
                    onClick = { onOpenSync(Routes.FOCUS_CONTACTS) },
                )
            }
        }
    }

    val paletteBook = state.books.firstOrNull { it.id == paletteFor }
    LaunchedEffect(takenOver, paletteBook?.id) {
        if (takenOver || paletteBook == null) paletteFor = null
    }
    if (!takenOver && paletteBook != null) {
        ColorPaletteDialog(
            current = paletteBook.localColor ?: ColorPalette.DEFAULT_HEX,
            hasLocalOverride = paletteBook.localColor != null,
            onPick = { hex ->
                viewModel.setColor(paletteBook.id, hex)
                paletteFor = null
            },
            onReset = {
                viewModel.setColor(paletteBook.id, null)
                paletteFor = null
            },
            onDismiss = { paletteFor = null },
            hint = "选择后仅影响本机显示，不会修改服务器上的地址簿。",
            resetLabel = "恢复默认颜色",
        )
    }
}

@Composable
private fun NameOrderRow(
    title: String,
    subtitle: String,
    value: ContactNameOrder,
    state: ContactSettingsState,
    onPick: (ContactNameOrder) -> Unit,
    enabled: Boolean,
) {
    RadioRow(title = title, subtitle = subtitle, selected = state.settings.contactNameOrder == value, onClick = { onPick(value) }, enabled = enabled)
}

@Composable
private fun SortRow(title: String, value: ContactSort, state: ContactSettingsState, onPick: (ContactSort) -> Unit, enabled: Boolean) {
    RadioRow(title = title, selected = state.settings.contactSort == value, onClick = { onPick(value) }, enabled = enabled)
}

/** 名称与状态占用整行，展开后按开关分别操作，避免窄屏下颜色和开关挤占名称空间。 */
@Composable
internal fun AddressBookDisplayRow(
    book: AddressBookRecord,
    displayEnabled: Boolean,
    onVisible: (Boolean) -> Unit,
    onPickColor: () -> Unit,
    onResetColor: () -> Unit,
    onReadonly: (Boolean) -> Unit,
) {
    var expanded by rememberSaveable(book.accountId, book.id) { mutableStateOf(false) }
    val notes = buildList {
        if (displayEnabled) add(if (book.isVisible) "已显示" else "已隐藏")
        add(when {
            book.remoteReadonly -> "服务器只读"
            book.isLocalReadonly -> "本地只读"
            else -> "可编辑"
        })
        if (displayEnabled && book.localColor != null) add("本地配色")
    }
    SettingsListItem(
        headline = book.displayName,
        supporting = notes.joinToString(" · "),
        leading = { ColorDot(calendarColor(book.localColor ?: ColorPalette.DEFAULT_HEX)) },
        trailing = {
            Icon(if (expanded) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore, null)
        },
        modifier = Modifier.testTag("address-book-${book.id}").semantics {
            stateDescription = if (expanded) "已展开" else "已收起"
        },
        onClick = { expanded = !expanded },
    )
    if (!expanded) return
    SwitchRow(
        title = "在应用中显示",
        subtitle = "隐藏后仍会同步联系人",
        checked = book.isVisible,
        enabled = displayEnabled,
        onCheckedChange = onVisible,
        modifier = Modifier.testTag("address-book-visible-${book.id}")
            .semantics { contentDescription = "显示地址簿 ${book.displayName}" },
    )
    SwitchRow(
        title = if (book.remoteReadonly) "服务器只读" else "本地只读",
        subtitle = if (book.remoteReadonly) "服务器未授予修改权限" else "开启后禁止在本应用中修改联系人",
        checked = book.isReadonly,
        enabled = !book.remoteReadonly,
        onCheckedChange = onReadonly,
        modifier = Modifier.testTag("address-book-readonly-${book.id}")
            .semantics { contentDescription = "只读保护 ${book.displayName}" },
    )
    SettingsButtonRow {
        OutlinedButton(onClick = onPickColor, enabled = displayEnabled,
            modifier = Modifier.testTag("address-book-color-${book.id}")) {
            Text("选择颜色")
        }
        if (book.localColor != null) {
            TextButton(onClick = onResetColor, enabled = displayEnabled) { Text("恢复默认颜色") }
        }
    }
}
