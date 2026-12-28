package cn.vectory.calwidget.ui.settings

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import cn.vectory.calwidget.core.model.ThemeMode
import cn.vectory.calwidget.core.model.WeekStart

/** 视图与外观设置。 */
@Composable
fun ViewSettingsScreen(
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    viewModel: ViewSettingsViewModel = hiltViewModel(),
) {
    val state by viewModel.ui.collectAsStateWithLifecycle()
    val snackbarHostState = remember { SnackbarHostState() }

    LaunchedEffect(state.message) {
        val message = state.message ?: return@LaunchedEffect
        snackbarHostState.showSnackbar(message)
        viewModel.messageShown()
    }

    SettingsScaffold(title = "视图与外观", onBack = onBack, modifier = modifier, snackbarHostState = snackbarHostState) {
        SettingsCardGroup {
            SettingsSectionHeader("日历显示")
            SwitchRow(title = "显示农历", checked = state.settings.showLunar, onCheckedChange = viewModel::setShowLunar)
            SettingsDivider()
            Column(Modifier.selectableGroup()) {
                SettingsSectionHeader("每周开始于")
                WeekStart.entries.forEach { start ->
                    RadioRow(
                        title = weekStartLabel(start),
                        selected = state.settings.weekStart == start,
                        onClick = { viewModel.setWeekStart(start) },
                    )
                }
            }
        }
        SettingsCardGroup {
            SettingsSectionHeader("外观与主题")
            Column(Modifier.selectableGroup()) {
                ThemeMode.entries.forEach { mode ->
                    RadioRow(
                        title = themeLabel(mode),
                        selected = state.settings.themeMode == mode,
                        onClick = { viewModel.setThemeMode(mode) },
                    )
                }
            }
            SettingsDivider()
            SwitchRow(
                title = "动态取色（Material You）",
                subtitle = "跟随系统壁纸自动调整界面强调色",
                checked = state.settings.dynamicColor,
                onCheckedChange = viewModel::setDynamicColor,
            )
        }
    }
}

internal fun weekStartLabel(start: WeekStart): String = when (start) {
    WeekStart.MONDAY -> "周一"
    WeekStart.SUNDAY -> "周日"
}

internal fun themeLabel(mode: ThemeMode): String = when (mode) {
    ThemeMode.SYSTEM -> "跟随系统"
    ThemeMode.LIGHT -> "浅色"
    ThemeMode.DARK -> "深色"
}
