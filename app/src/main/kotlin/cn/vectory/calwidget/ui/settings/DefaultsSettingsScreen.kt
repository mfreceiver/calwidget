package cn.vectory.calwidget.ui.settings

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CalendarMonth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import cn.vectory.calwidget.core.domain.AllDayDurationOption
import cn.vectory.calwidget.core.domain.QuickDurationOption
import cn.vectory.calwidget.core.model.ReminderSpec

/**
 * 默认值页（docs/REQUIREMENTS.md §7）：默认日历 / 默认持续时长 / 全天默认持续 / 定时与全天默认提醒。
 * 全部即时持久化（SettingsRepository.update），无需保存按钮。
 */
@Composable
fun DefaultsSettingsScreen(
    onBack: () -> Unit,
    onOpenCalendars: () -> Unit,
    onOpenSync: () -> Unit,
    modifier: Modifier = Modifier,
    viewModel: DefaultsSettingsViewModel = hiltViewModel(),
) {
    val state by viewModel.ui.collectAsStateWithLifecycle()
    val snackbarHostState = remember { SnackbarHostState() }

    LaunchedEffect(state.message) {
        val message = state.message ?: return@LaunchedEffect
        snackbarHostState.showSnackbar(message)
        viewModel.messageShown()
    }

    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { viewModel.refreshCalendars() }
    val calendarChoices = remember(state.calendars) {
        listOf(Choice<String?>(null, "自动选择")) + state.calendars.map { Choice<String?>(it.id, it.displayName) }
    }
    val durationChoices = remember { QuickDurationOption.entries.map { Choice(it, it.label) } }
    val allDayDurationChoices = remember { AllDayDurationOption.entries.map { Choice(it, it.label) } }
    // 当前值不在预设档位（历史/其它端写入）时补一个选项，避免下拉框显示「未设置」。
    val timedChoices = remember(state.settings.timedReminderMinutes) {
        val base = ReminderChoices.TIMED.map { Choice<Int?>(it.minutes, it.label) }
        val current = state.settings.timedReminderMinutes
        if (current != null && base.none { it.value == current }) base + Choice<Int?>(current, ReminderChoices.timedLabel(current)) else base
    }
    val allDayChoices = remember(state.settings.allDayReminder) {
        val base = ReminderChoices.ALL_DAY.map { Choice<ReminderSpec?>(it.spec, it.label) }
        val current = state.settings.allDayReminder as? ReminderSpec.AllDayAt
        if (current != null && base.none { it.value == current }) base + Choice<ReminderSpec?>(current, ReminderChoices.allDayLabel(current)) else base
    }

    SettingsScaffold(title = "日程", onBack = onBack, modifier = modifier, snackbarHostState = snackbarHostState) {
        if (!state.loaded) {
            SettingsProgress(visible = true)
            return@SettingsScaffold
        }
        val unavailableDefault = state.settings.defaultCalendarId != null && state.defaultCalendar == null
        CategoryManagement(
            Icons.Filled.CalendarMonth, "日历管理",
            if (state.calendars.isEmpty()) "暂无可编辑的日历" else "${state.calendars.size} 个可编辑日历",
            state.settings.calendarServerSyncEnabled, onOpenCalendars, onOpenSync,
        )
        SettingsCardGroup {
            SettingsSectionHeader("新建默认值")
            PreferenceChoice("默认日历", calendarChoices, state.settings.defaultCalendarId, viewModel::setDefaultCalendar,
                enabled = state.calendars.isNotEmpty() || unavailableDefault)
            if (unavailableDefault) {
                SettingsHint("原默认日历不可用，请重新选择。", color = MaterialTheme.colorScheme.error)
            }
            SettingsDivider()
            PreferenceChoice("日程时长", durationChoices, state.settings.defaultDuration, viewModel::setDefaultDuration)
            SettingsDivider()
            PreferenceChoice("全天日程天数", allDayDurationChoices, state.settings.defaultAllDayDuration, viewModel::setDefaultAllDayDuration)
        }
        SettingsCardGroup {
            SettingsSectionHeader("默认提醒")
            PreferenceChoice("定时日程", timedChoices, state.settings.timedReminderMinutes, viewModel::setTimedReminder)
            SettingsDivider()
            PreferenceChoice("全天日程", allDayChoices, state.settings.allDayReminder, viewModel::setAllDayReminder)
        }
    }
}
