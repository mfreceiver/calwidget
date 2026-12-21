package cn.vectory.calwidget.ui.settings

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import cn.vectory.calwidget.core.caldav.CalendarDiscovery
import cn.vectory.calwidget.core.caldav.DiscoveryOutcome
import cn.vectory.calwidget.core.caldav.DiscoveryResult
import cn.vectory.calwidget.core.model.Account
import cn.vectory.calwidget.core.storage.AccountRepository
import cn.vectory.calwidget.core.storage.CalendarRepository
import cn.vectory.calwidget.data.credential.CredentialStore
import cn.vectory.calwidget.di.AppGraph
import cn.vectory.calwidget.data.credential.StoredCredentials
import cn.vectory.calwidget.data.credential.safeServerUrl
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
    val canTest: Boolean get() = loaded && form.isCompleteAllowingSavedPassword(hasSavedAccount) && !isTesting && !isSaving
    val canSave: Boolean get() = form.isVerifiedAllowingSavedPassword(verifiedFingerprint, hasSavedAccount) && DiscoveryMessages.resultOf(outcome) != null && !isSaving
    val failureText: String? get() = (outcome as? DiscoveryOutcome.Failure)?.let { DiscoveryMessages.describe(it) }
    val discovered get() = DiscoveryMessages.resultOf(outcome)?.calendars.orEmpty()
    /** 已连接（含「服务器上还没有日历或清单」）但没有任何日历可导入：不是错误，账户可以保存。 */
    val connectedWithoutLists: Boolean get() = outcome is DiscoveryOutcome.Connected
}

@HiltViewModel
class AccountSettingsViewModel @Inject constructor(
    private val credentialStore: CredentialStore,
    private val accountRepository: AccountRepository,
    private val calendarRepository: CalendarRepository,
    private val discovery: CalendarDiscovery,
    private val calendarRediscovery: CalendarRediscovery,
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
                    // 绝不将已保存的明文密码回填至 UI 状态
                    password = "",
                )
            }
        }
    }

    fun updateServerUrl(value: String) {
        if (value != _ui.value.serverUrl) edit { it.copy(serverUrl = value) }
    }

    fun updateUsername(value: String) {
        if (value != _ui.value.username) edit { it.copy(username = value) }
    }

    fun updatePassword(value: String) {
        if (value != _ui.value.password) edit { it.copy(password = value) }
    }

    /** 任何输入变化都会使先前的测试结果失效（避免用过期结果保存）。 */
    private fun edit(transform: (AccountUiState) -> AccountUiState) {
        _ui.update { it.copy(outcome = null, addedCount = null, verifiedFingerprint = null).let(transform) }
    }

    /** 「测试连接并发现日历」。 */
    fun testConnection() {
        val state = _ui.value
        if (!state.canTest) return
        val trimmed = state.form.trimmed
        val useSavedPassword = state.hasSavedAccount && trimmed.password.isEmpty()
        _ui.update { it.copy(isTesting = true, outcome = null, addedCount = null, verifiedFingerprint = null) }
        viewModelScope.launch {
            val effectivePassword = if (useSavedPassword) {
                withContext(Dispatchers.IO) { credentialStore.get()?.password }
            } else {
                trimmed.password
            }
            if (effectivePassword == null) {
                _ui.update { it.copy(isTesting = false, hasSavedAccount = false, message = "请重新输入密码") }
                return@launch
            }
            when (val result = discovery.discoverSafely(trimmed.serverUrl, trimmed.username, effectivePassword)) {
                // Connected：鉴权与路径都正确，只是服务器上还没有日历或清单——同样是测试成功
                is DiscoveryOutcome.Success, is DiscoveryOutcome.Connected -> _ui.update {
                    it.copy(
                        isTesting = false,
                        outcome = result,
                        verifiedFingerprint = state.form.effectiveFingerprint(state.hasSavedAccount),
                    )
                }
                is DiscoveryOutcome.Failure -> _ui.update {
                    it.copy(isTesting = false, outcome = result, verifiedFingerprint = null)
                }
            }
        }
    }

    /** 「重新发现日历」：用已保存的凭据发现并按第 2 轮共享合并入口刷新本地集合。 */
    fun rediscover() {
        if (_ui.value.isTesting) return
        _ui.update { it.copy(isTesting = true, outcome = null, addedCount = null) }
        viewModelScope.launch {
            try {
                val stored = withContext(Dispatchers.IO) { credentialStore.get() }
                if (stored == null) {
                    _ui.update { it.copy(isTesting = false, message = "请先配置账户", hasSavedAccount = false) }
                    return@launch
                }
                val beforeIds = withContext(Dispatchers.IO) { calendarRepository.list().map { it.id }.toSet() }
                val discovered = calendarRediscovery.rediscover()
                when (discovered) {
                    is DiscoveryOutcome.Success, is DiscoveryOutcome.Connected -> {
                        val added = withContext(Dispatchers.IO) {
                            calendarRepository.list().count { it.id !in beforeIds }
                        }
                        // 表单若仍是已保存账户且密码留空，则这次成功同样视为「已测试」，允许直接保存。
                        val fingerprint = AccountForm.savedPasswordFingerprint(stored.serverUrl, stored.username)
                        _ui.update { it.copy(isTesting = false, outcome = discovered, addedCount = added, verifiedFingerprint = fingerprint) }
                    }
                    is DiscoveryOutcome.Failure -> _ui.update { it.copy(isTesting = false, outcome = discovered) }
                }
            } catch (e: CancellationException) {
                _ui.update { it.copy(isTesting = false) }
                throw e
            } catch (e: Exception) {
                _ui.update { it.copy(isTesting = false, message = "重新发现失败，请重试") }
            }
        }
    }

    /** 「保存」：须凭据完整（已保存账户留空复用原密码）且当前输入已测试成功（含「已连接尚无清单」）。 */
    fun save() {
        val state = _ui.value
        val result = DiscoveryMessages.resultOf(state.outcome) ?: return
        if (!state.canSave) return
        val trimmed = state.form.trimmed
        val useSavedPassword = state.hasSavedAccount && trimmed.password.isEmpty()
        _ui.update { it.copy(isSaving = true) }
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val effectivePassword = if (useSavedPassword) {
                    credentialStore.get()?.password ?: run {
                        _ui.update { it.copy(isSaving = false, hasSavedAccount = false, message = "请重新输入密码") }
                        return@launch
                    }
                } else {
                    trimmed.password
                }
                val resolved = trimmed.copy(serverUrl = requireNotNull(safeServerUrl(trimmed.serverUrl)), password = effectivePassword)
                AppGraph.changeAccount { persist(resolved, result) }
                // 保存后立即做一次同步（首拉），日历页随之显示远端日程；
                // 通讯录开启系统接管时由系统 SyncAdapter 独占同步（主引擎请求会裁掉该类别），须一并加急请求，否则首次拉取要等到手动 / 周期同步
                AppGraph.requestSyncIfConfigured(systemContacts = true)
                _ui.update {
                    it.copy(
                        isSaving = false,
                        saved = true,
                        hasSavedAccount = true,
                        savedServerUrl = resolved.serverUrl,
                        savedUsername = resolved.username,
                        password = "",
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _ui.update { it.copy(isSaving = false, message = "无法保存账户") }
            }
        }
    }

    private suspend fun persist(form: AccountForm, result: DiscoveryResult) {
        credentialStore.save(StoredCredentials(serverUrl = form.serverUrl, username = form.username, password = form.password))
        val now = System.currentTimeMillis()
        val existing = accountRepository.get()
        val generation = nextAccountGeneration(existing, form.serverUrl, form.username)
        accountRepository.upsert(
            Account(
                id = Account.SINGLE_ACCOUNT_ID,
                serverUrl = form.serverUrl,
                username = form.username,
                displayName = form.username,
                principalUrl = result.principalUrl,
                homeSetUrl = result.homeSetUrl,
                createdAtMs = now,
                updatedAtMs = now,
                accountGeneration = generation,
            ),
        )
        calendarRediscovery.mergeDiscovered(result)
    }

    /**
     * 「清除账户」：凭据 + 账户行（calendars / events / outbox 由外键级联删除）。
     * 接管通讯录时建立的本应用系统账户及本地镜像副本由组合根在 [AppGraph.clearAccount] 内一并移除（不触碰服务器数据）。
     */
    fun clearAccount() {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                // 用户名须在清除凭据前读出，供组合根定位并移除接管通讯录时建立的本应用系统账户
                val clearedUsername = credentialStore.get()?.username
                AppGraph.clearAccount(clearedUsername) {
                    credentialStore.clear()
                    accountRepository.delete()
                }
                _ui.update { AccountUiState(loaded = true, message = "已清除账户") }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                _ui.update { it.copy(message = "无法清除账户") }
            }
        }
    }

    fun messageShown() {
        _ui.update { it.copy(message = null) }
    }
}

/**
 * 保存账户时决定落库代次：同一服务器与用户名沿用原代次；换服务器或换用户名视为重建账户，代次单调递增，
 * 使旧账户的待决清单创建意图与系统通讯录映射自动失效（禁止旧确认串绑到新身份）。
 */
internal fun nextAccountGeneration(existing: Account?, serverUrl: String, username: String): Int =
    if (existing != null && existing.serverUrl == serverUrl && existing.username == username) {
        existing.accountGeneration
    } else {
        (existing?.accountGeneration ?: 0) + 1
    }
