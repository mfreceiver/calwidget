package cn.vectory.calwidget.ui.settings

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CalendarMonth
import androidx.compose.material.icons.filled.Palette
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.Sync
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.hilt.navigation.compose.hiltViewModel
import cn.vectory.calwidget.ui.common.HyperOsPermissionCard

/** 设置首页：账户 / 日历管理 / 默认值 / 视图 / 同步 + 「提醒与后台权限自检卡」（REQUIREMENTS §6/§7）。 */
@Composable
fun SettingsHomeScreen(
    onBack: () -> Unit,
    onOpenAccount: () -> Unit,
    onOpenCalendars: () -> Unit,
    onOpenDefaults: () -> Unit,
    onOpenView: () -> Unit,
    onOpenSync: () -> Unit,
    modifier: Modifier = Modifier,
    viewModel: SettingsHomeViewModel = hiltViewModel(),
) {
    val state by viewModel.ui.collectAsStateWithLifecycle()
    LaunchedEffect(Unit) { viewModel.refresh() }

    SettingsScaffold(title = "设置", onBack = onBack, modifier = modifier) {
        SettingsNavRow(
            icon = Icons.Filled.Person,
            title = "账户",
            supporting = state.accountSummary,
            onClick = onOpenAccount,
        )
        SettingsDivider()
        SettingsNavRow(
            icon = Icons.Filled.CalendarMonth,
            title = "日历管理",
            supporting = state.calendarSummary,
            onClick = onOpenCalendars,
        )
        SettingsDivider()
        SettingsNavRow(
            icon = Icons.Filled.Tune,
            title = "默认值",
            supporting = "默认日历、持续时间与提醒",
            onClick = onOpenDefaults,
        )
        SettingsDivider()
        SettingsNavRow(
            icon = Icons.Filled.Palette,
            title = "视图",
            supporting = "农历、周起始与主题",
            onClick = onOpenView,
        )
        SettingsDivider()
        SettingsNavRow(
            icon = Icons.Filled.Sync,
            title = "同步",
            supporting = if (state.syncHadProblems) "上次同步存在问题" else "上次同步状态与冲突处理",
            supportingColor = if (state.syncHadProblems) MaterialTheme.colorScheme.error else Color.Unspecified,
            onClick = onOpenSync,
        )
        SettingsDivider()
        SettingsSectionHeader("提醒与后台权限")
        HyperOsPermissionCard()
    }
}
