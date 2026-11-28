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

/** 设置首页状态：账户状态摘要与同步问题提示（不暴露服务器明文地址）。 */
data class SettingsHomeUiState(
    val hasAccount: Boolean = false,
    val calendarCount: Int = 0,
    val lastSyncAtMs: Long? = null,
    val syncHadProblems: Boolean = false,
) {
    val accountSummary: String
        get() = when {
            !hasAccount -> "未配置"
            syncHadProblems -> "已配置 · 同步异常"
            lastSyncAtMs != null -> "已同步"
            else -> "已配置"
        }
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
        settingsRepository.lastSyncAtMs,
        settingsRepository.lastSyncHadProblems,
    ) { state, lastSyncAt, problems ->
        state.copy(lastSyncAtMs = lastSyncAt, syncHadProblems = problems)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), SettingsHomeUiState())

    /** 从子页返回时刷新摘要（同步 SQLite / EncryptedSharedPreferences 访问，放到 IO）。 */
    fun refresh() {
        viewModelScope.launch(Dispatchers.IO) {
            val hasAccount = credentialStore.get() != null
            val count = calendarRepository.list().size
            local.update { it.copy(hasAccount = hasAccount, calendarCount = count) }
        }
    }
}
