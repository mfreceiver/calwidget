package cn.vectory.calwidget.ui.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Contacts
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.LockOpen
import androidx.compose.material.icons.outlined.ManageAccounts
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Sync
import androidx.compose.material.icons.outlined.Troubleshoot
import androidx.compose.material.icons.outlined.Visibility
import androidx.compose.material.icons.outlined.VisibilityOff
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import cn.vectory.calwidget.core.model.ContactNameOrder
import cn.vectory.calwidget.core.model.ContactSort
import cn.vectory.calwidget.core.storage.AddressBookRecord
import cn.vectory.calwidget.ui.navigation.Routes
import cn.vectory.calwidget.ui.theme.CalWidgetColors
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
                SettingsHint("通讯录服务器同步未开启：只能编辑偏好与缓存展示属性，重新发现地址簿需要先开启。")
            }
            SettingsButtonRow {
                Button(onClick = { onOpenSync(Routes.FOCUS_CONTACTS) }) { Text("前往同步设置") }
            }
            if (takenOver) {
                SettingsHint(
                    "系统接管已开启：联系人由系统通讯录应用管理。姓名显示、排序、显隐与配色在本应用置灰，" +
                        "地址簿只读保护与诊断仍然可用；关闭「同步到系统通讯录」后可修改这些选项。",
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
            if (state.busy && state.books.isEmpty()) {
                SettingsProgress(visible = true)
                SettingsHint("正在读取地址簿…")
            } else if (state.books.isEmpty()) {
                SettingsHint("尚未发现地址簿。请先在「同步」中开启通讯录服务器同步，再点击右上角刷新按钮重新发现。")
            }
            state.books.forEachIndexed { index, book ->
                if (index > 0) SettingsDivider(Modifier.padding(start = 68.dp, end = 16.dp))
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
    if (paletteBook != null) {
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

/**
 * 地址簿行：颜色圆点（点击选色）、名称、只读开关、可见性开关；存在本地配色时提供「恢复默认颜色」。
 * [displayEnabled] 为 false（系统接管）时显隐与配色置灰，只读保护仍可操作。
 */
@Composable
private fun AddressBookDisplayRow(
    book: AddressBookRecord,
    displayEnabled: Boolean,
    onVisible: (Boolean) -> Unit,
    onPickColor: () -> Unit,
    onResetColor: () -> Unit,
    onReadonly: (Boolean) -> Unit,
) {
    val color = calendarColor(book.localColor ?: ColorPalette.DEFAULT_HEX)
    val muted = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = if (displayEnabled) 1f else 0.5f)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 60.dp)
            .padding(start = 16.dp, end = 8.dp, top = 8.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .size(42.dp)
                .clip(CircleShape)
                .clickable(enabled = displayEnabled, role = Role.Button, onClickLabel = "选择颜色", onClick = onPickColor),
            contentAlignment = Alignment.Center,
        ) {
            Box(
                Modifier
                    .size(34.dp)
                    .clip(CircleShape)
                    .background(color.copy(alpha = if (book.isVisible) 1f else 0.45f)),
            )
            if (displayEnabled) {
                Box(
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        .size(16.dp)
                        .clip(CircleShape)
                        .background(CalWidgetColors.cardContainer)
                        .border(1.dp, MaterialTheme.colorScheme.outlineVariant, CircleShape),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = Icons.Outlined.Edit,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(10.dp),
                    )
                }
            }
        }
        Column(modifier = Modifier.weight(1f).padding(horizontal = 12.dp)) {
            Text(
                text = book.displayName,
                style = MaterialTheme.typography.bodyLarge,
                color = if (book.isVisible) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            val notes = buildList {
                if (book.isReadonly) add("只读：不在本应用中修改")
                if (book.localColor != null) add("本地配色")
                if (!book.isVisible) add("已隐藏")
            }
            if (notes.isNotEmpty()) {
                Text(
                    text = notes.joinToString(" · "),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
        }
        if (book.localColor != null && displayEnabled) {
            Text(
                text = "恢复默认颜色",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier
                    .clickable(role = Role.Button, onClick = onResetColor)
                    .padding(horizontal = 8.dp, vertical = 8.dp),
            )
        }
        Spacer(Modifier.width(4.dp))
        Icon(
            imageVector = if (book.isReadonly) Icons.Outlined.Lock else Icons.Outlined.LockOpen,
            contentDescription = if (book.isReadonly) "只读" else "可编辑",
            tint = if (book.isReadonly) MaterialTheme.colorScheme.primary else muted,
        )
        Spacer(Modifier.width(4.dp))
        Switch(checked = book.isReadonly, onCheckedChange = onReadonly)
        Spacer(Modifier.width(8.dp))
        Icon(
            imageVector = if (book.isVisible) Icons.Outlined.Visibility else Icons.Outlined.VisibilityOff,
            contentDescription = if (book.isVisible) "隐藏地址簿" else "显示地址簿",
            tint = if (book.isVisible && displayEnabled) MaterialTheme.colorScheme.primary else muted,
        )
        Spacer(Modifier.width(4.dp))
        Switch(checked = book.isVisible, onCheckedChange = onVisible, enabled = displayEnabled)
    }
}
