package cn.vectory.calwidget.ui.settings

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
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
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.hilt.navigation.compose.hiltViewModel
import cn.vectory.calwidget.ui.common.HyperOsPermissionCard

/** 设置首页：同步与日历、体验与偏好、提醒保障。 */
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
        SettingsCardGroup {
            SettingsSectionHeader("同步与日历")
            SettingsNavRow(
                icon = Icons.Filled.Person,
                title = "账户",
                supporting = state.accountSummary,
                onClick = onOpenAccount,
            )
            SettingsDivider(Modifier.padding(start = 52.dp))
            SettingsNavRow(
                icon = Icons.Filled.CalendarMonth,
                title = "日历管理",
                supporting = state.calendarSummary,
                onClick = onOpenCalendars,
            )
            SettingsDivider(Modifier.padding(start = 52.dp))
            SettingsNavRow(
                icon = Icons.Filled.Sync,
                title = "同步",
                supporting = if (state.syncHadProblems) "上次同步存在问题" else "同步类别、系统接管与冲突处理",
                supportingColor = if (state.syncHadProblems) MaterialTheme.colorScheme.error else Color.Unspecified,
                onClick = onOpenSync,
            )
        }
        SettingsCardGroup {
            SettingsSectionHeader("体验与偏好")
            SettingsNavRow(
                icon = Icons.Filled.Tune,
                title = "新建默认值",
                supporting = "默认日历、持续时间与提醒",
                onClick = onOpenDefaults,
            )
            SettingsDivider(Modifier.padding(start = 52.dp))
            SettingsNavRow(
                icon = Icons.Filled.Palette,
                title = "视图与外观",
                supporting = "农历、周起始、主题与动态取色",
                onClick = onOpenView,
            )
        }
        Column {
            SettingsSectionHeader("提醒保障")
            HyperOsPermissionCard(Modifier.padding(horizontal = 16.dp))
        }
    }
}
