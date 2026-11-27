package cn.vectory.calwidget.ui.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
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
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import cn.vectory.calwidget.core.caldav.DiscoveryOutcome

/**
 * 日历管理页（docs/REQUIREMENTS.md §2 / §7）：逐日历的显示开关、本地只读、颜色（12+ 色板 + 恢复远端颜色），
 * 顶部「重新发现日历」只补入新日历。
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
                TextButton(onClick = viewModel::rediscover, enabled = !state.isRediscovering) { Text("重新发现日历") }
            }
        },
    ) {
        if (state.isRediscovering) {
            SettingsProgress(visible = true)
            SettingsHint("正在重新发现日历…")
        }
        state.failureText?.let { SettingsHint(text = it, color = MaterialTheme.colorScheme.error) }
        (state.outcome as? DiscoveryOutcome.Success)?.let { success ->
            if (state.addedCount != null) SettingsHint("已发现 ${success.result.calendars.size} 个日历，新增 ${state.addedCount} 个")
        }
        if (state.loaded && !state.hasAccount) {
            SettingsHint("尚未配置账户，请先添加 CalDAV 账户并测试连接。")
            Button(onClick = onOpenAccount, modifier = Modifier.padding(horizontal = 16.dp)) { Text("前往账户设置") }
        }
        if (state.loaded && state.hasAccount && state.calendars.isEmpty()) {
            SettingsHint("尚未发现日历，点击右上角「重新发现日历」。")
        }

        state.calendars.forEach { calendar ->
            CalendarItemBlock(
                calendar = calendar,
                onVisible = { viewModel.setVisible(calendar.id, it) },
                onLocalReadonly = { viewModel.setLocalReadonly(calendar.id, it) },
                onPickColor = { paletteFor = calendar.id },
                onResetColor = { viewModel.resetColor(calendar.id) },
            )
            SettingsDivider()
        }
    }

    val paletteCalendar = state.calendars.firstOrNull { it.id == paletteFor }
    if (paletteCalendar != null) {
        ColorPaletteDialog(
            current = paletteCalendar.localColor ?: paletteCalendar.remoteColor,
            onPick = { hex ->
                viewModel.setLocalColor(paletteCalendar.id, hex)
                paletteFor = null
            },
            onDismiss = { paletteFor = null },
        )
    }
}

/** 单个日历：标题行（色点、名称、远端名、只读标签）+ 显示 / 本地只读 / 颜色三行。 */
@Composable
private fun CalendarItemBlock(
    calendar: CalendarItem,
    onVisible: (Boolean) -> Unit,
    onLocalReadonly: (Boolean) -> Unit,
    onPickColor: () -> Unit,
    onResetColor: () -> Unit,
) {
    Column(modifier = Modifier.fillMaxWidth()) {
        SettingsListItem(
            headline = calendar.displayName,
            supporting = calendar.remoteName,
            leading = { ColorDot(calendarColor(calendar.localColor ?: calendar.remoteColor), size = 20.dp) },
            trailing = if (calendar.remoteReadonly) {
                { TagBadge("只读") }
            } else {
                null
            },
        )
        SwitchRow(
            title = "显示",
            checked = calendar.isVisible,
            onCheckedChange = onVisible,
            modifier = Modifier.padding(start = 40.dp),
            subtitle = if (calendar.isVisible) null else "隐藏后该日历的事件不再显示",
        )
        SwitchRow(
            title = "本地只读",
            checked = calendar.isLocalReadonly,
            onCheckedChange = onLocalReadonly,
            modifier = Modifier.padding(start = 40.dp),
            subtitle = if (calendar.remoteReadonly) "远端已标记为只读" else if (calendar.isLocalReadonly) "本地只能查看，不能新建或修改事件" else null,
        )
        // SettingsListItem 自带 16dp 水平内边距，这里再补 24dp 与上方开关行文字（40dp）对齐。
        SettingsListItem(
            headline = "颜色",
            modifier = Modifier.padding(start = 24.dp),
            leading = { ColorDot(calendarColor(calendar.localColor ?: calendar.remoteColor)) },
            onClick = onPickColor,
            trailing = {
                TextButton(onClick = onResetColor, enabled = calendar.localColor != null) { Text("恢复远端颜色") }
            },
        )
    }
}

private const val PALETTE_COLUMNS = 5

/** 颜色选择对话框：5 列平铺高对比色板（含默认 #2F6BFF），当前色带描边。 */
@Composable
private fun ColorPaletteDialog(current: String?, onPick: (String) -> Unit, onDismiss: () -> Unit) {
    val currentArgb = ColorPalette.parseColor(current)
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("选择颜色") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                ColorPalette.HEXES.chunked(PALETTE_COLUMNS).forEach { rowHexes ->
                    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        rowHexes.forEach { hex ->
                            val selected = ColorPalette.parseColor(hex) == currentArgb
                            val label = "颜色 ${ColorPalette.formatHex(ColorPalette.parseColor(hex)!!)}"
                            IconButton(
                                onClick = { onPick(hex) },
                                modifier = Modifier
                                    .size(48.dp)
                                    .semantics { contentDescription = label },
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(36.dp)
                                        .clip(CircleShape)
                                        .background(calendarColor(hex))
                                        .then(
                                            if (selected) {
                                                Modifier.border(3.dp, MaterialTheme.colorScheme.onSurface, CircleShape)
                                            } else {
                                                Modifier
                                            },
                                        ),
                                )
                            }
                        }
                    }
                }
                SettingsHint("选择后仅影响本机显示，不会修改服务器上的日历颜色。", modifier = Modifier.padding(top = 8.dp))
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("关闭") } },
    )
}
