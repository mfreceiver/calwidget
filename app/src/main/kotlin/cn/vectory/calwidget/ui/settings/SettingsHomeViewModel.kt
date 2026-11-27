package cn.vectory.calwidget.ui.settings

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import cn.vectory.calwidget.data.credential.CredentialStore
import cn.vectory.calwidget.data.settings.SettingsRepository
import cn.vectory.calwidget.core.storage.CalendarRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject

/** 设置首页状态：账户摘要与同步问题提示。 */
data class SettingsHomeUiState(
    val serverUrl: String? = null,
    val calendarCount: Int = 0,
    val syncHadProblems: Boolean = false,
) {
    val accountSummary: String get() = serverUrl ?: "尚未配置账户"
    val calendarSummary: String get() = if (calendarCount == 0) "尚未发现日历" else "$calendarCount 个日历"
}

@HiltViewModel
class SettingsHomeViewModel @Inject constructor(
    private val credentialStore: CredentialStore,
    settingsRepository: SettingsRepository,
    private val calendarRepository: CalendarRepository,
) : ViewModel() {

    private val local = MutableStateFlow(SettingsHomeUiState())

    val ui: StateFlow<SettingsHomeUiState> = combine(
        local,
        settingsRepository.lastSyncHadProblems,
    ) { state, problems -> state.copy(syncHadProblems = problems) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), SettingsHomeUiState())

    /** 从子页返回时刷新摘要（同步 SQLite / EncryptedSharedPreferences 访问，放到 IO）。 */
    fun refresh() {
        viewModelScope.launch(Dispatchers.IO) {
            val credentials = credentialStore.get()
            val count = calendarRepository.list().size
            local.update { it.copy(serverUrl = credentials?.serverUrl, calendarCount = count) }
        }
    }
}
