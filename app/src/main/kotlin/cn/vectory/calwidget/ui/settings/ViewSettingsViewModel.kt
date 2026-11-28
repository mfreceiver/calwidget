package cn.vectory.calwidget.ui.settings

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import cn.vectory.calwidget.core.model.AppSettings
import cn.vectory.calwidget.core.model.ThemeMode
import cn.vectory.calwidget.core.model.WeekStart
import cn.vectory.calwidget.data.settings.SettingsRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject

data class ViewUiState(
    val loaded: Boolean = false,
    val settings: AppSettings = AppSettings.DEFAULT,
    val message: String? = null,
)

/** 日历显示和外观设置即时持久化。 */
@HiltViewModel
class ViewSettingsViewModel @Inject constructor(
    private val settingsRepository: SettingsRepository,
) : ViewModel() {

    private val message = MutableStateFlow<String?>(null)

    val ui: StateFlow<ViewUiState> = combine(settingsRepository.settings, message) { settings, msg ->
        ViewUiState(loaded = true, settings = settings, message = msg)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), ViewUiState())

    fun setShowLunar(showLunar: Boolean) = update { it.copy(showLunar = showLunar) }

    fun setWeekStart(weekStart: WeekStart) = update { it.copy(weekStart = weekStart) }

    fun setThemeMode(themeMode: ThemeMode) = update { it.copy(themeMode = themeMode) }

    fun setDynamicColor(enabled: Boolean) = update { it.copy(dynamicColor = enabled) }

    fun messageShown() {
        message.update { null }
    }

    private fun update(transform: (AppSettings) -> AppSettings) {
        viewModelScope.launch { settingsRepository.updateReporting(onError = { text -> message.update { text } }, transform = transform) }
    }
}
