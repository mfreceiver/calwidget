package cn.vectory.calwidget.ui.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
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
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import cn.vectory.calwidget.core.caldav.DiscoveryOutcome
import cn.vectory.calwidget.ui.theme.CalWidgetColors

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
        if (state.loaded && state.hasAccount && state.calendars.isEmpty()) {
            SettingsCardGroup(contentPadding = PaddingValues(vertical = 8.dp)) {
                SettingsHint("尚未发现日历，点击右上角「重新发现日历」。")
            }
        }

        state.calendars.forEach { calendar ->
            CalendarItemBlock(
                calendar = calendar,
                onVisible = { viewModel.setVisible(calendar.id, it) },
                onLocalReadonly = { viewModel.setLocalReadonly(calendar.id, it) },
                onPickColor = { paletteFor = calendar.id },
                onResetColor = { viewModel.resetColor(calendar.id) },
            )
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
    val color = calendarColor(calendar.localColor ?: calendar.remoteColor)
    SettingsCardGroup {
        SettingsListItem(
            headline = calendar.displayName,
            supporting = calendar.remoteName,
            leading = { ColorDot(color, size = 20.dp) },
            trailing = if (calendar.remoteReadonly) {
                { TagBadge("只读") }
            } else {
                null
            },
        )
        SettingsDivider()
        SwitchRow(
            title = "显示",
            checked = calendar.isVisible,
            onCheckedChange = onVisible,
            subtitle = if (calendar.isVisible) null else "隐藏后该日历的事件不再显示",
        )
        SwitchRow(
            title = "本地只读",
            checked = calendar.isLocalReadonly,
            onCheckedChange = onLocalReadonly,
            subtitle = if (calendar.remoteReadonly) "远端已标记为只读" else if (calendar.isLocalReadonly) "本地只能查看，不能新建或修改事件" else null,
        )
        SettingsDivider()
        SettingsButtonRow {
            TextButton(onClick = onPickColor) {
                ColorDot(color)
                Spacer(Modifier.width(8.dp))
                Text("选择颜色")
            }
            TextButton(onClick = onResetColor, enabled = calendar.localColor != null) { Text("恢复远端颜色") }
        }
    }
}

private const val PALETTE_COLUMNS = 5

/** 高对比调色板，当前色带描边和对勾。 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ColorPaletteDialog(current: String?, onPick: (String) -> Unit, onDismiss: () -> Unit) {
    val currentArgb = ColorPalette.parseColor(current) ?: ColorPalette.parseColor(ColorPalette.DEFAULT_HEX)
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
        confirmButton = { TextButton(onClick = onDismiss) { Text("关闭") } },
    )
}
