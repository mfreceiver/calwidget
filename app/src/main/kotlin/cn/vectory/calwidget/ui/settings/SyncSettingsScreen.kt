package cn.vectory.calwidget.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import cn.vectory.calwidget.core.sync.SyncRunState
import java.time.ZoneId

/**
 * 同步页（docs/REQUIREMENTS.md §7「同步与冲突」）：状态卡片 + 「立即同步」/「重置同步状态」（二次确认）。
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
    var confirmFullResync by rememberSaveable { mutableStateOf(false) }

    LaunchedEffect(Unit) { viewModel.refresh() }
    SettingsScaffold(title = "同步", onBack = onBack, modifier = modifier) {
        SyncStatusCard(state = state, onOpenConflicts = onOpenConflicts)
        SettingsCardGroup(contentPadding = PaddingValues(bottom = 8.dp)) {
            SettingsSectionHeader("同步操作")
            if (state.isSyncing) {
                SettingsProgress(visible = true)
                SettingsHint(if (state.runState == SyncRunState.RESETTING) "正在核对远端日历…" else "正在同步…")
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
            text = { Text("将重新核对远端日历。保留本地日程、待上传的 ${state.pendingCount} 项修改和冲突记录。") },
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
}

/** 状态卡片：上次同步时间 / 问题描述 / 待上传数 / 冲突数与入口。 */
@Composable
private fun SyncStatusCard(state: SyncUiState, onOpenConflicts: (eventId: String) -> Unit) {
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
        SettingsHint("待上传 ${state.pendingCount} 项")
        if (state.conflictCount == 0) SettingsHint("没有冲突")
    }
    val conflictId = state.firstConflictId ?: return
    SettingsCardGroup(
        containerColor = MaterialTheme.colorScheme.errorContainer,
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 4.dp),
    ) {
        Row(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "${state.conflictCount} 个冲突",
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onErrorContainer,
                modifier = Modifier.weight(1f),
            )
            TextButton(
                onClick = { onOpenConflicts(conflictId) },
                colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.onErrorContainer),
            ) { Text("查看冲突") }
        }
    }
}
