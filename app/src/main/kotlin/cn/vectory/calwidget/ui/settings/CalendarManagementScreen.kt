package cn.vectory.calwidget.ui.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.outlined.Contacts
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.LockOpen
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Visibility
import androidx.compose.material.icons.outlined.VisibilityOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import cn.vectory.calwidget.core.caldav.DiscoveryOutcome
import cn.vectory.calwidget.core.model.CalendarColor
import cn.vectory.calwidget.ui.theme.CalWidgetColors

/**
 * 日历管理页（docs/REQUIREMENTS.md §2 / §7）：单卡片紧凑行，每行含颜色圆点（含编辑角标）、名称、显示/只读图标；
 * 顶部刷新图标触发「重新发现日历」仅补入新日历。
 */
@Composable
fun CalendarManagementScreen(
    onBack: () -> Unit,
    onOpenAccount: () -> Unit,
    modifier: Modifier = Modifier,
    viewModel: CalendarManagementViewModel = hiltViewModel(),
) {
    val state by viewModel.ui.collectAsStateWithLifecycle()
    val snackbarHostState = remember { SnackbarHostState() }
    var paletteFor by rememberSaveable { mutableStateOf<String?>(null) }

    LaunchedEffect(state.message) {
        val message = state.message ?: return@LaunchedEffect
        snackbarHostState.showSnackbar(message)
        viewModel.messageShown()
    }

    SettingsScaffold(
        title = "日历管理",
        onBack = onBack,
        modifier = modifier,
        snackbarHostState = snackbarHostState,
        actions = {
            if (state.hasAccount) {
                IconButton(onClick = viewModel::rediscover, enabled = !state.isRediscovering) {
                    if (state.isRediscovering) {
                        CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                    } else {
                        Icon(Icons.Outlined.Refresh, contentDescription = "重新发现日历")
                    }
                }
            }
        },
    ) {
        val failureText = state.failureText
        val discoverySummary = (state.outcome as? DiscoveryOutcome.Success)?.let { success ->
            state.addedCount?.let { "已发现 ${success.result.calendars.size} 个日历，新增 $it 个" }
        }
        when {
            state.isRediscovering -> SettingsCardGroup {
                SettingsProgress(visible = true)
                SettingsHint("正在重新发现日历…")
            }
            failureText != null -> SettingsCardGroup(containerColor = MaterialTheme.colorScheme.errorContainer) {
                SettingsHint(text = failureText, color = MaterialTheme.colorScheme.onErrorContainer)
            }
            discoverySummary != null -> SettingsCardGroup { SettingsHint(discoverySummary) }
        }
        if (state.loaded && !state.hasAccount) {
            SettingsCardGroup(contentPadding = PaddingValues(vertical = 8.dp)) {
                SettingsHint("尚未配置账户，请先添加 CalDAV 账户并测试连接。")
                SettingsButtonRow { Button(onClick = onOpenAccount) { Text("前往账户设置") } }
            }
        }
        if (state.loaded && state.hasAccount && state.calendars.isEmpty() && state.addressBooks.isEmpty()) {
            SettingsCardGroup(contentPadding = PaddingValues(vertical = 8.dp)) {
                SettingsHint("尚未发现集合，点击右上角刷新按钮重新发现。")
            }
        }
        val calendarCollections = state.calendars.filter { it.eventsEnabled && !it.todosEnabled }
        val todoCollections = state.calendars.filter { it.todosEnabled && !it.eventsEnabled }
        val mixedCollections = state.calendars.filter { it.eventsEnabled && it.todosEnabled }
        val disabledCollections = state.calendars.filter { !it.eventsEnabled && !it.todosEnabled }

        CollectionGroupSection(
            title = "日历集合",
            items = calendarCollections,
            onVisible = viewModel::setVisible,
            onLocalReadonly = viewModel::setLocalReadonly,
            onPickColor = { paletteFor = it },
        )
        CollectionGroupSection(
            title = "待办清单",
            items = todoCollections,
            onVisible = viewModel::setVisible,
            onLocalReadonly = viewModel::setLocalReadonly,
            onPickColor = { paletteFor = it },
        )
        CollectionGroupSection(
            title = "混合集合",
            items = mixedCollections,
            onVisible = viewModel::setVisible,
            onLocalReadonly = viewModel::setLocalReadonly,
            onPickColor = { paletteFor = it },
        )
        CollectionGroupSection(
            title = "未启用集合",
            items = disabledCollections,
            onVisible = viewModel::setVisible,
            onLocalReadonly = viewModel::setLocalReadonly,
            onPickColor = { paletteFor = it },
        )

        if (state.addressBooks.isNotEmpty()) {
            SettingsCardGroup {
                SettingsSectionHeader("通讯录集合")
                state.addressBooks.forEachIndexed { index, book ->
                    if (index > 0) SettingsDivider(Modifier.padding(start = 68.dp, end = 16.dp))
                    AddressBookRow(
                        book = book,
                        onLocalReadonly = { viewModel.setAddressBookLocalReadonly(book.id, it) },
                    )
                }
            }
        }
    }

    val paletteCalendar = state.calendars.firstOrNull { it.id == paletteFor }
    if (paletteCalendar != null) {
        ColorPaletteDialog(
            current = CalendarColor.effectiveHex(paletteCalendar.localColor, paletteCalendar.remoteColor),
            hasLocalOverride = paletteCalendar.localColor != null,
            onPick = { hex ->
                viewModel.setLocalColor(paletteCalendar.id, hex)
                paletteFor = null
            },
            onReset = {
                viewModel.resetColor(paletteCalendar.id)
                paletteFor = null
            },
            onDismiss = { paletteFor = null },
        )
    }
}

/** 分组展示日历 / 待办 / 混合 / 未启用集合。 */
@Composable
private fun CollectionGroupSection(
    title: String,
    items: List<CalendarItem>,
    onVisible: (String, Boolean) -> Unit,
    onLocalReadonly: (String, Boolean) -> Unit,
    onPickColor: (String) -> Unit,
) {
    if (items.isEmpty()) return
    SettingsCardGroup {
        SettingsSectionHeader(title)
        items.forEachIndexed { index, calendar ->
            if (index > 0) SettingsDivider(Modifier.padding(start = 68.dp, end = 16.dp))
            CalendarRow(
                calendar = calendar,
                onVisible = { onVisible(calendar.id, it) },
                onLocalReadonly = { onLocalReadonly(calendar.id, it) },
                onPickColor = { onPickColor(calendar.id) },
            )
        }
    }
}

/** 通讯录集合单行条目：展示名称、远端集合名/只读标记与本地只读切换。 */
@Composable
private fun AddressBookRow(
    book: AddressBookItem,
    onLocalReadonly: (Boolean) -> Unit,
) {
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
                .background(MaterialTheme.colorScheme.secondaryContainer),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = Icons.Outlined.Contacts,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSecondaryContainer,
                modifier = Modifier.size(20.dp),
            )
        }
        Column(modifier = Modifier.weight(1f).padding(horizontal = 12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    text = book.displayName,
                    style = MaterialTheme.typography.bodyLarge,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                if (book.isReadonly) {
                    TagBadge(if (book.remoteReadonly) "远端只读" else "只读")
                }
            }
            book.remoteName?.let { remote ->
                Text(
                    text = remote,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        IconButton(
            onClick = { onLocalReadonly(!book.isLocalReadonly) },
            enabled = !book.remoteReadonly,
            modifier = Modifier.size(42.dp),
        ) {
            Icon(
                imageVector = if (book.isReadonly) Icons.Outlined.Lock else Icons.Outlined.LockOpen,
                contentDescription = when {
                    book.remoteReadonly -> "远端只读"
                    book.isLocalReadonly -> "取消只读"
                    else -> "设为只读"
                },
                tint = when {
                    book.remoteReadonly -> MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.45f)
                    book.isLocalReadonly -> MaterialTheme.colorScheme.primary
                    else -> MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.55f)
                },
            )
        }
    }
}

/** 紧凑单行日历条目：带编辑角标的颜色大圆点、名称、显示开关图标、只读锁图标。 */
@Composable
private fun CalendarRow(
    calendar: CalendarItem,
    onVisible: (Boolean) -> Unit,
    onLocalReadonly: (Boolean) -> Unit,
    onPickColor: () -> Unit,
) {
    val color = calendarColor(CalendarColor.effectiveHex(calendar.localColor, calendar.remoteColor))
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
                .clickable(role = Role.Button, onClickLabel = "选择颜色", onClick = onPickColor),
            contentAlignment = Alignment.Center,
        ) {
            Box(
                Modifier
                    .size(34.dp)
                    .clip(CircleShape)
                    .background(color.copy(alpha = if (calendar.isVisible) 1f else 0.45f)),
            )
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
        Text(
            text = calendar.displayName,
            style = MaterialTheme.typography.bodyLarge,
            color = if (calendar.isVisible) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f).padding(horizontal = 12.dp),
        )
        Row(
            horizontalArrangement = Arrangement.spacedBy(2.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(
                onClick = { onVisible(!calendar.isVisible) },
                modifier = Modifier.size(42.dp),
            ) {
                Icon(
                    imageVector = if (calendar.isVisible) Icons.Outlined.Visibility else Icons.Outlined.VisibilityOff,
                    contentDescription = if (calendar.isVisible) "隐藏日历" else "显示日历",
                    tint = if (calendar.isVisible) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.55f),
                )
            }
            val isReadonly = calendar.isReadonly
            IconButton(
                onClick = { onLocalReadonly(!calendar.isLocalReadonly) },
                enabled = !calendar.remoteReadonly,
                modifier = Modifier.size(42.dp),
            ) {
                Icon(
                    imageVector = if (isReadonly) Icons.Outlined.Lock else Icons.Outlined.LockOpen,
                    contentDescription = when {
                        calendar.remoteReadonly -> "远端只读"
                        calendar.isLocalReadonly -> "取消只读"
                        else -> "设为只读"
                    },
                    tint = when {
                        calendar.remoteReadonly -> MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.45f)
                        calendar.isLocalReadonly -> MaterialTheme.colorScheme.primary
                        else -> MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.55f)
                    },
                )
            }
        }
    }
}

private const val PALETTE_COLUMNS = 5

/** 高对比调色板，当前色带描边和对勾；存在本地覆盖色时支持恢复远端颜色。 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ColorPaletteDialog(
    current: String,
    hasLocalOverride: Boolean,
    onPick: (String) -> Unit,
    onReset: () -> Unit,
    onDismiss: () -> Unit,
) {
    val currentArgb = CalendarColor.parseArgb(current)
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = CalWidgetColors.cardContainer,
        title = { Text("选择颜色") },
        text = {
            Column {
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.Center,
                    maxItemsInEachRow = PALETTE_COLUMNS,
                ) {
                    ColorPalette.HEXES.forEach { hex ->
                        val argb = requireNotNull(ColorPalette.parseColor(hex))
                        val isSelected = argb == currentArgb
                        IconButton(
                            onClick = { onPick(hex) },
                            modifier = Modifier
                                .size(48.dp)
                                .semantics {
                                    contentDescription = "颜色 $hex"
                                    selected = isSelected
                                },
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(36.dp)
                                    .clip(CircleShape)
                                    .background(Color(argb.toInt()))
                                    .then(
                                        if (isSelected) {
                                            Modifier.border(2.dp, MaterialTheme.colorScheme.onSurface, CircleShape)
                                        } else {
                                            Modifier
                                        },
                                    ),
                                contentAlignment = Alignment.Center,
                            ) {
                                if (isSelected) {
                                    Icon(
                                        imageVector = Icons.Filled.Check,
                                        contentDescription = null,
                                        tint = Color(ColorPalette.foregroundOn(argb).toInt()),
                                        modifier = Modifier.size(20.dp),
                                    )
                                }
                            }
                        }
                    }
                }
                SettingsHint("选择后仅影响本机显示，不会修改服务器上的日历颜色。", modifier = Modifier.padding(top = 8.dp))
            }
        },
        dismissButton = if (hasLocalOverride) {
            { TextButton(onClick = onReset) { Text("恢复远端颜色") } }
        } else null,
        confirmButton = { TextButton(onClick = onDismiss) { Text("关闭") } },
    )
}
