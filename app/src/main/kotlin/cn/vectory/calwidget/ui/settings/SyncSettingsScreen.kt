package cn.vectory.calwidget.ui.settings

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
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
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle

/**
 * 同步页（docs/REQUIREMENTS.md §7「同步与冲突」）：状态卡片 + 「立即同步」/「全量重同步」（二次确认）。
 * 每次进入页面刷新一次计数，之后由 ViewModel 轮询协调器状态并在同步结束时刷新。
 */
@Composable
fun SyncSettingsScreen(
    onBack: () -> Unit,
    onOpenConflicts: (eventId: String) -> Unit,
    onOpenAccount: () -> Unit,
    modifier: Modifier = Modifier,
    viewModel: SyncSettingsViewModel = hiltViewModel(),
) {
    val state by viewModel.ui.collectAsStateWithLifecycle()
    val snackbarHostState = remember { SnackbarHostState() }
    var confirmFullResync by rememberSaveable { mutableStateOf(false) }

    LaunchedEffect(Unit) { viewModel.refresh() }
    LaunchedEffect(state.message) {
        val message = state.message ?: return@LaunchedEffect
        snackbarHostState.showSnackbar(message)
        viewModel.messageShown()
    }

    SettingsScaffold(title = "同步", onBack = onBack, modifier = modifier, snackbarHostState = snackbarHostState) {
        SyncStatusCard(state = state, onOpenConflicts = onOpenConflicts)
        state.latestReport?.let { report ->
            SettingsHint(
                text = "最近一次手动同步：${SyncReportSummary.format(report)}",
                color = if (report.hasProblems) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (state.isSyncing) {
            SettingsProgress(visible = true)
            SettingsHint("正在同步…")
        }
        if (!state.hasAccount) {
            SettingsHint("请先配置账户")
            Button(onClick = onOpenAccount, modifier = Modifier.padding(horizontal = 16.dp)) { Text("前往账户设置") }
        }
        SettingsButtonRow {
            Button(onClick = { viewModel.syncNow(forceFullPull = false) }, enabled = state.hasAccount && !state.isSyncing) {
                Text("立即同步")
            }
            OutlinedButton(
                onClick = { confirmFullResync = true },
                enabled = state.hasAccount && !state.isSyncing,
            ) { Text("全量重同步") }
        }
        SettingsHint("同步每小时在后台自动进行一次，也可以在这里手动触发。")
    }

    if (confirmFullResync) {
        AlertDialog(
            onDismissRequest = { confirmFullResync = false },
            title = { Text("全量重同步") },
            text = {
                Text(
                    if (state.pendingCount > 0) {
                        "将重新拉取服务器上所有日历的全部事件，耗时较长。当前有 ${state.pendingCount} 项待上传的本地变更，" +
                            "若服务器上同一事件已被修改，可能产生冲突。是否继续？"
                    } else {
                        "将重新拉取服务器上所有日历的全部事件，耗时较长。是否继续？"
                    },
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirmFullResync = false
                        viewModel.syncNow(forceFullPull = true)
                    },
                ) { Text("继续") }
            },
            dismissButton = { TextButton(onClick = { confirmFullResync = false }) { Text("取消") } },
        )
    }
}

/** 状态卡片：上次同步时间 / 问题描述 / 待上传数 / 冲突数与入口。 */
@Composable
private fun SyncStatusCard(state: SyncUiState, onOpenConflicts: (eventId: String) -> Unit) {
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 8.dp),
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surfaceVariant,
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Text(
                text = state.lastSyncAtMs?.let { "上次同步：${SyncReportSummary.formatSyncTime(it, zone = java.time.ZoneId.systemDefault())}" }
                    ?: "尚未同步",
                style = MaterialTheme.typography.titleMedium,
            )
            if (state.lastSyncHadProblems) {
                Text(
                    text = "上次同步存在问题",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.padding(top = 4.dp),
                )
            }
            Text(
                text = "待上传 ${state.pendingCount} 项",
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.padding(top = 4.dp),
            )
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (state.conflicts.isEmpty()) {
                    Text(text = "没有冲突", style = MaterialTheme.typography.bodyMedium)
                } else {
                    Text(
                        text = "${state.conflicts.size} 个冲突",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.error,
                    )
                    TextButton(onClick = { state.firstConflictId?.let(onOpenConflicts) }) { Text("查看冲突") }
                }
            }
        }
    }
}
