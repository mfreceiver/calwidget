package cn.vectory.calwidget.ui.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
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
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import cn.vectory.calwidget.core.caldav.DiscoveryOutcome
import cn.vectory.calwidget.core.model.CalendarColor
import cn.vectory.calwidget.ui.theme.CalWidgetColors

/**
 * 日历管理页（docs/REQUIREMENTS.md §2 / §7、第 3 轮契约 §4.2）：
 * 管理日程日历与兼容待办集合；支持本地显隐/只读/颜色与带参数定位高亮。
 */
@Composable
fun CalendarManagementScreen(
    onBack: () -> Unit,
    onOpenAccount: () -> Unit,
    modifier: Modifier = Modifier,
    viewModel: CalendarManagementViewModel = hiltViewModel(),
    focusCalendarId: String? = null,
    onOpenTodoLists: () -> Unit = {},
) {
    val state by viewModel.ui.collectAsStateWithLifecycle()
    val snackbarHostState = remember { SnackbarHostState() }
    val lifecycleOwner = LocalLifecycleOwner.current
    var paletteFor by rememberSaveable { mutableStateOf<String?>(null) }
    val focusRequester = remember { BringIntoViewRequester() }
    var focusConsumed by rememberSaveable(focusCalendarId) { mutableStateOf(false) }
    var highlightId by rememberSaveable(focusCalendarId) { mutableStateOf<String?>(null) }
    var pendingFocusId by rememberSaveable(focusCalendarId) { mutableStateOf<String?>(null) }

    LaunchedEffect(state.message) {
        val message = state.message ?: return@LaunchedEffect
        snackbarHostState.showSnackbar(message)
        if (viewModel.ui.value.message == message) viewModel.messageShown()
    }
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) viewModel.refresh()
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    val failureText = state.failureText
    val discoverySummary = (state.outcome as? DiscoveryOutcome.Success)?.let { success ->
        state.addedCount?.let { "已发现 ${success.result.calendars.size} 个日历，新增 $it 个" }
    } ?: (state.outcome as? DiscoveryOutcome.Connected)?.let { DiscoveryMessages.CONNECTED_NO_LISTS }
    val hasDiscoveryCard = state.isRediscovering || failureText != null || discoverySummary != null
    val hasNoAccountCard = state.loaded && !state.hasAccount
    val hasEmptyCard = state.loaded && state.hasAccount && state.calendars.isEmpty()
    LaunchedEffect(focusCalendarId, state.loaded, state.calendars, focusConsumed) {
        val target = focusCalendarId
        if (target.isNullOrBlank() || focusConsumed || !state.loaded) return@LaunchedEffect
        focusConsumed = true
        if (state.calendars.any { it.id == target }) {
            highlightId = target
            pendingFocusId = target
        } else {
            snackbarHostState.showSnackbar("未找到该日历，请重新发现")
        }
    }
    LaunchedEffect(pendingFocusId) {
        if (pendingFocusId == null) return@LaunchedEffect
        withFrameNanos { }
        focusRequester.bringIntoView()
        pendingFocusId = null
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
        SettingsCardGroup(contentPadding = PaddingValues(vertical = 8.dp)) {
            SettingsHint("颜色、显隐和只读也会影响日程。")
            SettingsHint("兼容集合的待办开关与共享外观请在「管理待办清单」中调整；颜色、显隐和只读也会同时影响待办。")
            SettingsButtonRow {
                OutlinedButton(onClick = onOpenTodoLists) { Text("管理待办清单") }
            }
        }
        if (state.loaded && state.hasAccount && state.calendars.isEmpty()) {
            SettingsCardGroup(contentPadding = PaddingValues(vertical = 8.dp)) {
                SettingsHint("尚未发现集合，点击右上角刷新按钮重新发现。")
            }
        }
        Column(Modifier.fillMaxWidth()) {
            state.calendars.forEach { item ->
                val frozen = item.remoteMissing
                val rowEnabled = !frozen
                val highlighted = highlightId == item.id
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .then(
                            if (highlighted) Modifier.background(MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.35f))
                            else Modifier,
                        )
                        .then(if (highlighted) Modifier.bringIntoViewRequester(focusRequester) else Modifier)
                        .padding(horizontal = 16.dp, vertical = 6.dp)
                        .testTag("calendar-row-${item.id}"),
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        val swatch = calendarColor(CalendarColor.effectiveHex(item.localColor, item.remoteColor))
                        IconButton(
                            onClick = { paletteFor = item.id },
                            enabled = rowEnabled,
                            modifier = Modifier
                                .testTag("calendar-color-${item.id}")
                                .semantics {
                                    contentDescription = "选择颜色 ${item.displayName}"
                                    selected = item.localColor != null
                                },
                        ) {
                            ColorDot(swatch)
                        }
                        Spacer(Modifier.width(4.dp))
                        Column(Modifier.weight(1f)) {
                            Text(item.displayName, style = MaterialTheme.typography.bodyLarge)
                            val notes = buildList {
                                item.remoteName?.let { add("远端：$it") }
                                if (item.sharedWithTodos) add("同时用于待办")
                                if (frozen) add("待核对")
                                if (item.remoteReadonly) add("远端只读")
                            }
                            if (notes.isNotEmpty()) {
                                Text(
                                    notes.joinToString(" · "),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                    SwitchRow(
                        title = "显示",
                        checked = item.isVisible,
                        onCheckedChange = { viewModel.setVisible(item.id, it) },
                        enabled = rowEnabled,
                        modifier = Modifier
                            .testTag("calendar-visible-${item.id}")
                            .semantics { contentDescription = "显示 ${item.displayName}" },
                    )
                    SwitchRow(
                        title = "本地只读",
                        checked = item.isLocalReadonly,
                        onCheckedChange = { viewModel.setLocalReadonly(item.id, it) },
                        enabled = rowEnabled && !item.remoteReadonly,
                        subtitle = if (item.remoteReadonly) "远端只读，无法在本地解除" else null,
                        modifier = Modifier
                            .testTag("calendar-readonly-${item.id}")
                            .semantics { contentDescription = "本地只读 ${item.displayName}" },
                    )
                    if (item.sharedWithTodos) {
                        SettingsHint("颜色、显隐和只读也会影响待办", color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
                SettingsDivider()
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
            hint = if (paletteCalendar.sharedWithTodos) {
                "选择后仅影响本机显示，不会修改服务器上的日历颜色；该集合同时用于待办，颜色也会影响待办。"
            } else {
                "选择后仅影响本机显示，不会修改服务器上的日历颜色。"
            },
            resetLabel = "恢复远端颜色",
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ColorPaletteDialog(
    current: String,
    hasLocalOverride: Boolean,
    onPick: (String) -> Unit,
    onReset: () -> Unit,
    onDismiss: () -> Unit,
    hint: String = "选择后仅影响本机显示，不会修改服务器上的日历颜色。",
    resetLabel: String = "恢复远端颜色",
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
                    maxItemsInEachRow = 5,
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
                SettingsHint(hint, modifier = Modifier.padding(top = 8.dp))
            }
        },
        dismissButton = if (hasLocalOverride) {
            { TextButton(onClick = onReset) { Text(resetLabel) } }
        } else null,
        confirmButton = { TextButton(onClick = onDismiss) { Text("关闭") } },
    )
}
