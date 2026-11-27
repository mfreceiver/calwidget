package cn.vectory.calwidget.ui.settings

import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import cn.vectory.calwidget.core.model.ThemeMode
import cn.vectory.calwidget.core.model.WeekStart

/** 视图页（docs/REQUIREMENTS.md §7）：显示农历、每周开始于、主题（跟随系统 / 浅色 / 深色）。 */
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

    SettingsScaffold(title = "视图", onBack = onBack, modifier = modifier, snackbarHostState = snackbarHostState) {
        SwitchRow(title = "显示农历", checked = state.settings.showLunar, onCheckedChange = viewModel::setShowLunar)
        SettingsDivider()
        SettingsSectionHeader("每周开始于")
        WeekStart.entries.forEach { start ->
            RadioRow(
                title = if (start == WeekStart.MONDAY) "周一" else "周日",
                selected = state.settings.weekStart == start,
                onClick = { viewModel.setWeekStart(start) },
            )
        }
        SettingsSectionHeader("主题")
        ThemeMode.entries.forEach { mode ->
            RadioRow(
                title = themeLabel(mode),
                selected = state.settings.themeMode == mode,
                onClick = { viewModel.setThemeMode(mode) },
            )
        }
    }
}

internal fun themeLabel(mode: ThemeMode): String = when (mode) {
    ThemeMode.SYSTEM -> "跟随系统"
    ThemeMode.LIGHT -> "浅色"
    ThemeMode.DARK -> "深色"
}
