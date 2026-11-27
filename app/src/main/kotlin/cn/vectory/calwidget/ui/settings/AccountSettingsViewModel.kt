package cn.vectory.calwidget.ui.settings

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import cn.vectory.calwidget.core.caldav.CalendarDiscovery
import cn.vectory.calwidget.core.caldav.DiscoveryOutcome
import cn.vectory.calwidget.core.model.Account
import cn.vectory.calwidget.core.storage.AccountRepository
import cn.vectory.calwidget.core.storage.CalendarRepository
import cn.vectory.calwidget.data.credential.CredentialStore
import cn.vectory.calwidget.di.AppGraph
import cn.vectory.calwidget.data.credential.StoredCredentials
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.inject.Inject

/** 账户页状态。`fingerprint` 用于判定「测试成功的结果是否属于当前输入的凭据」。 */
data class AccountUiState(
    val loaded: Boolean = false,
    val hasSavedAccount: Boolean = false,
    val savedServerUrl: String = "",
    val savedUsername: String = "",
    val serverUrl: String = "",
    val username: String = "",
    val password: String = "",
    val isTesting: Boolean = false,
    /** 最近一次发现结果（测试连接 / 重新发现共用）。 */
    val outcome: DiscoveryOutcome? = null,
    /** 测试成功时那组凭据的指纹；仅当当前输入与之匹配时才允许保存。 */
    val verifiedFingerprint: String? = null,
    /** 「重新发现日历」新增的数量；测试连接时为 null。 */
    val addedCount: Int? = null,
    val isSaving: Boolean = false,
    val saved: Boolean = false,
    val message: String? = null,
) {
    /** 已保存账户的「服务器 / 用户名」摘要；无已保存账户时为 null。 */
    val savedSummary: String? get() = if (hasSavedAccount) "服务器：$savedServerUrl\n用户名：$savedUsername" else null
    val form: AccountForm get() = AccountForm(serverUrl, username, password)
    val canSave: Boolean get() = form.isVerified(verifiedFingerprint) && outcome is DiscoveryOutcome.Success && !isSaving
    val failureText: String? get() = (outcome as? DiscoveryOutcome.Failure)?.let { DiscoveryMessages.describe(it.failure, it.detail) }
    val discovered get() = (outcome as? DiscoveryOutcome.Success)?.result?.calendars.orEmpty()
}

@HiltViewModel
class AccountSettingsViewModel @Inject constructor(
    private val credentialStore: CredentialStore,
    private val accountRepository: AccountRepository,
    private val calendarRepository: CalendarRepository,
    private val discovery: CalendarDiscovery,
) : ViewModel() {

    private val _ui = MutableStateFlow(AccountUiState())
    val ui: StateFlow<AccountUiState> = _ui

    init {
        loadSavedAccount()
    }

    private fun loadSavedAccount() {
        viewModelScope.launch(Dispatchers.IO) {
            val stored = credentialStore.get()
            _ui.update { state ->
                state.copy(
                    loaded = true,
                    hasSavedAccount = stored != null,
                    savedServerUrl = stored?.serverUrl.orEmpty(),
                    savedUsername = stored?.username.orEmpty(),
                    serverUrl = stored?.serverUrl.orEmpty(),
                    username = stored?.username.orEmpty(),
                    password = stored?.password.orEmpty(),
                )
            }
        }
    }

    fun updateServerUrl(value: String) = edit { it.copy(serverUrl = value) }
    fun updateUsername(value: String) = edit { it.copy(username = value) }
    fun updatePassword(value: String) = edit { it.copy(password = value) }

    /** 任何输入变化都会使先前的测试结果失效（避免用过期结果保存）。 */
    private fun edit(transform: (AccountUiState) -> AccountUiState) {
        _ui.update { it.copy(outcome = null, addedCount = null).let(transform) }
    }

    /** 「测试连接并发现日历」。 */
    fun testConnection() {
        val form = _ui.value.form.trimmed
        if (!form.isComplete || _ui.value.isTesting) return
        _ui.update { it.copy(isTesting = true, outcome = null, addedCount = null) }
        viewModelScope.launch {
            when (val result = discovery.discoverSafely(form.serverUrl, form.username, form.password)) {
                is DiscoveryOutcome.Success -> _ui.update { it.copy(isTesting = false, outcome = result, verifiedFingerprint = form.fingerprint) }
                is DiscoveryOutcome.Failure -> _ui.update { it.copy(isTesting = false, outcome = result, verifiedFingerprint = null) }
            }
        }
    }

    /** 「重新发现日历」：用已保存的凭据发现并只补入新日历。 */
    fun rediscover() {
        if (_ui.value.isTesting) return
        _ui.update { it.copy(isTesting = true, outcome = null, addedCount = null) }
        viewModelScope.launch {
            val stored = withContext(Dispatchers.IO) { credentialStore.get() }
            if (stored == null) {
                _ui.update { it.copy(isTesting = false, message = "请先配置账户", hasSavedAccount = false) }
                return@launch
            }
            when (val result = discovery.discoverSafely(stored.serverUrl, stored.username, stored.password)) {
                is DiscoveryOutcome.Success -> {
                    val added = withContext(Dispatchers.IO) { CalendarImport.importNew(calendarRepository, result.result.calendars, System.currentTimeMillis()) }
                    // 表单若仍是已保存的这组凭据，则这次成功同样视为「已测试」，允许直接保存。
                    val fingerprint = AccountForm.fingerprint(stored.serverUrl, stored.username, stored.password)
                    _ui.update { it.copy(isTesting = false, outcome = result, addedCount = added, verifiedFingerprint = fingerprint) }
                }
                is DiscoveryOutcome.Failure -> _ui.update { it.copy(isTesting = false, outcome = result) }
            }
        }
    }

    /** 「保存」：须三项非空且当前凭据已测试成功。 */
    fun save() {
        val state = _ui.value
        val result = state.outcome as? DiscoveryOutcome.Success ?: return
        val form = state.form.trimmed
        if (!form.isVerified(state.verifiedFingerprint) || state.isSaving) return
        _ui.update { it.copy(isSaving = true) }
        viewModelScope.launch(Dispatchers.IO) {
            try {
                persist(form, result)
                // 保存后立即做一次同步（首拉），日历页随之显示远端日程
                AppGraph.requestSyncIfConfigured()
                _ui.update { it.copy(isSaving = false, saved = true, hasSavedAccount = true, savedServerUrl = form.serverUrl, savedUsername = form.username) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _ui.update { it.copy(isSaving = false, message = "保存失败：${e.message ?: e.javaClass.simpleName}") }
            }
        }
    }

    private fun persist(form: AccountForm, result: DiscoveryOutcome.Success) {
        credentialStore.save(StoredCredentials(serverUrl = form.serverUrl, username = form.username, password = form.password))
        val now = System.currentTimeMillis()
        accountRepository.upsert(
            Account(
                id = Account.SINGLE_ACCOUNT_ID,
                serverUrl = form.serverUrl,
                username = form.username,
                displayName = form.username,
                principalUrl = result.result.principalUrl,
                homeSetUrl = result.result.homeSetUrl,
                createdAtMs = now,
                updatedAtMs = now,
            ),
        )
        CalendarImport.importNew(calendarRepository, result.result.calendars, now)
    }

    /** 「清除账户」：凭据 + 账户行（calendars / events / outbox 由外键级联删除）。 */
    fun clearAccount() {
        viewModelScope.launch(Dispatchers.IO) {
            credentialStore.clear()
            accountRepository.delete()
            _ui.update { AccountUiState(loaded = true, message = "已清除账户") }
        }
    }

    fun messageShown() {
        _ui.update { it.copy(message = null) }
    }
}
