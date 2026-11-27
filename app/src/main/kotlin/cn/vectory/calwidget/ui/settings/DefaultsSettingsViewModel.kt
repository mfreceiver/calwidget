package cn.vectory.calwidget.ui.settings

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import cn.vectory.calwidget.core.domain.AllDayDurationOption
import cn.vectory.calwidget.core.domain.QuickDurationOption
import cn.vectory.calwidget.core.model.AppSettings
import cn.vectory.calwidget.core.model.ReminderSpec
import cn.vectory.calwidget.core.storage.CalendarRepository
import cn.vectory.calwidget.data.settings.SettingsRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject

/** 默认值页可选的日历（仅可编辑日历：已显示且非只读）。 */
data class CalendarChoice(val id: String, val displayName: String, val color: String?)

data class DefaultsUiState(
    val loaded: Boolean = false,
    val calendars: List<CalendarChoice> = emptyList(),
    val settings: AppSettings = AppSettings.DEFAULT,
    val message: String? = null,
) {
    /** 当前默认日历；若已被隐藏 / 只读或删除则不在可选列表中，此时应提示用户重新选择。 */
    val defaultCalendar: CalendarChoice? get() = calendars.firstOrNull { it.id == settings.defaultCalendarId }
}

@HiltViewModel
class DefaultsSettingsViewModel @Inject constructor(
    private val settingsRepository: SettingsRepository,
    private val calendarRepository: CalendarRepository,
) : ViewModel() {

    private val calendars = MutableStateFlow<List<CalendarChoice>>(emptyList())
    private val message = MutableStateFlow<String?>(null)

    val ui: StateFlow<DefaultsUiState> = combine(settingsRepository.settings, calendars, message) { settings, list, msg ->
        DefaultsUiState(loaded = true, calendars = list, settings = settings, message = msg)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), DefaultsUiState())

    init {
        refreshCalendars()
    }

    fun refreshCalendars() {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                calendars.value = calendarRepository.list().filter { it.isEditable }.map { CalendarChoice(it.id, it.displayName, it.effectiveColor) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                message.update { "读取日历失败：${e.message ?: e.javaClass.simpleName}" }
            }
        }
    }

    fun setDefaultCalendar(id: String) = update { it.copy(defaultCalendarId = id) }

    fun setDefaultDuration(option: QuickDurationOption) = update { it.copy(defaultDuration = option) }

    fun setDefaultAllDayDuration(option: AllDayDurationOption) = update { it.copy(defaultAllDayDuration = option) }

    /** `null` = 不提醒。 */
    fun setTimedReminder(minutes: Int?) = update { it.copy(timedReminderMinutes = minutes) }

    /** `null` = 不提醒。 */
    fun setAllDayReminder(spec: ReminderSpec?) = update { it.copy(allDayReminder = spec) }

    fun messageShown() {
        message.update { null }
    }

    private fun update(transform: (AppSettings) -> AppSettings) {
        viewModelScope.launch { settingsRepository.updateReporting(onError = { text -> message.update { text } }, transform = transform) }
    }
}
