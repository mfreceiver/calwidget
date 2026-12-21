package cn.vectory.calwidget.ui.settings

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CalendarMonth
import androidx.compose.material.icons.filled.CheckBox
import androidx.compose.material.icons.filled.Contacts
import androidx.compose.material.icons.filled.Palette
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.Sync
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.hilt.navigation.compose.hiltViewModel
import cn.vectory.calwidget.ui.common.HyperOsPermissionCard

/**
 * 设置首页（REQUIREMENTS §7 三组）：
 * - 「账户与同步」：账户、同步；
 * - 「分类设置」：日历管理、待办、通讯录；
 * - 「体验与偏好」：日程新建默认值、视图与外观。
 */
@Composable
fun SettingsHomeScreen(
    onBack: () -> Unit,
    onOpenAccount: () -> Unit,
    onOpenCalendars: () -> Unit,
    onOpenDefaults: () -> Unit,
    onOpenView: () -> Unit,
    onOpenSync: () -> Unit,
    modifier: Modifier = Modifier,
    onOpenTodos: () -> Unit = {},
    onOpenContacts: () -> Unit = {},
    viewModel: SettingsHomeViewModel = hiltViewModel(),
) {
    val state by viewModel.ui.collectAsStateWithLifecycle()

    SettingsScaffold(title = "设置", onBack = onBack, modifier = modifier) {
        SettingsCardGroup {
            SettingsSectionHeader("账户与同步")
            SettingsNavRow(
                icon = Icons.Filled.Person,
                title = "账户",
                supporting = state.accountSummary,
                onClick = onOpenAccount,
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
            SettingsSectionHeader("分类设置")
            SettingsNavRow(
                icon = Icons.Filled.CalendarMonth,
                title = "日历管理",
                supporting = state.calendarSummary,
                onClick = onOpenCalendars,
            )
            SettingsDivider(Modifier.padding(start = 52.dp))
            SettingsNavRow(
                icon = Icons.Filled.CheckBox,
                title = "待办",
                supporting = state.todoSummary,
                supportingColor = if (state.needsReview) MaterialTheme.colorScheme.error else Color.Unspecified,
                onClick = onOpenTodos,
            )
            SettingsDivider(Modifier.padding(start = 52.dp))
            SettingsNavRow(
                icon = Icons.Filled.Contacts,
                title = "通讯录",
                supporting = state.contactSummary,
                onClick = onOpenContacts,
            )
        }
        SettingsCardGroup {
            SettingsSectionHeader("体验与偏好")
            SettingsNavRow(
                icon = Icons.Filled.Tune,
                title = "日程新建默认值",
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
            SettingsSectionHeader("提醒与延迟优化")
            HyperOsPermissionCard(Modifier.padding(horizontal = 16.dp))
        }
    }
}
