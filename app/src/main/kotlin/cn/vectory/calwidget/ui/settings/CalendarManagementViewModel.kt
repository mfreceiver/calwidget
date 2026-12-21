package cn.vectory.calwidget.ui.settings

import cn.vectory.calwidget.ui.common.mapFailure

import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import cn.vectory.calwidget.core.caldav.DiscoveryOutcome
import cn.vectory.calwidget.core.model.Calendar
import cn.vectory.calwidget.core.storage.AccountRepository
import cn.vectory.calwidget.core.storage.CalendarRepository
import cn.vectory.calwidget.core.sync.SyncCoordinator
import cn.vectory.calwidget.core.sync.TodoListEffects
import cn.vectory.calwidget.di.CollectionVisibilityEffects
import cn.vectory.calwidget.data.credential.CredentialStore
import cn.vectory.calwidget.di.AppGraph
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** 日历管理页的一个日历/待办集合条目（仅 UI 需要的字段）。 */
data class CalendarItem(
    val id: String,
    val displayName: String,
    val remoteUrl: String,
    val remoteColor: String?,
    val localColor: String?,
    val isVisible: Boolean,
    val isLocalReadonly: Boolean,
    val remoteReadonly: Boolean,
    val eventsEnabled: Boolean = true,
    val todosEnabled: Boolean = false,
    val remoteMissing: Boolean = false,
    val sharedWithTodos: Boolean = false,
) {
    val isReadonly: Boolean get() = isLocalReadonly || remoteReadonly
    val isEditable: Boolean get() = isVisible && !isReadonly

    /** 远端集合名（URL 末段），与显示名不同时作为副标题展示。 */
    val remoteName: String?
        get() = remoteUrl.trimEnd('/').substringAfterLast('/').takeIf { it.isNotEmpty() && it != displayName }
}

/** 兼容旧调用：地址簿不再由本页管理，保留空类型供外部测试编译。 */
data class AddressBookItem(
    val id: String,
    val displayName: String,
    val remoteUrl: String,
    val isLocalReadonly: Boolean,
    val remoteReadonly: Boolean,
) {
    val isReadonly: Boolean get() = isLocalReadonly || remoteReadonly
    val remoteName: String?
        get() = remoteUrl.trimEnd('/').substringAfterLast('/').takeIf { it.isNotEmpty() && it != displayName }
}

data class CalendarManagementUiState(
    val loaded: Boolean = false,
    val calendars: List<CalendarItem> = emptyList(),
    val addressBooks: List<AddressBookItem> = emptyList(),
    val hasAccount: Boolean = false,
    val isRediscovering: Boolean = false,
    val outcome: DiscoveryOutcome? = null,
    val addedCount: Int? = null,
    val message: String? = null,
) {
    val failureText: String? get() = (outcome as? DiscoveryOutcome.Failure)?.let { DiscoveryMessages.describe(it) }
}

@HiltViewModel
class CalendarManagementViewModel @Inject constructor(
    private val credentialStore: CredentialStore,
    private val calendarRepository: CalendarRepository,
    private val accountRepository: AccountRepository,
    private val syncCoordinator: SyncCoordinator,
    private val todoListEffects: TodoListEffects,
    private val rediscovery: CalendarRediscovery,
    private val visibilityEffects: CollectionVisibilityEffects,
) : ViewModel() {

    private val _ui = MutableStateFlow(CalendarManagementUiState())
    val ui: StateFlow<CalendarManagementUiState> = _ui
    private var loadGeneration = 0L
    @Volatile private var loadedGeneration: Int? = null

    init {
        refresh()
    }

    fun refresh() {
        val generation = ++loadGeneration
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val account = accountRepository.get()
                val calendars = calendarRepository.list()
                    .filter(::showInCalendarManagement)
                    .sortedWith(compareBy<Calendar> { it.sortOrder }.thenBy { it.id })
                    .map(Calendar::toItem)
                val hasAccount = account != null
                if (generation != loadGeneration) return@launch
                loadedGeneration = account?.accountGeneration
                _ui.update {
                    it.copy(
                        loaded = true,
                        calendars = calendars,
                        addressBooks = emptyList(),
                        hasAccount = hasAccount,
                    )
                }
            } catch (error: Exception) { mapFailure(error) {
                if (generation == loadGeneration) {
                    _ui.update { it.copy(loaded = true, message = "读取日历失败") }
                }
            } }
        }
    }

    fun setVisible(id: String, isVisible: Boolean) = updateFlags(id, "显隐") { it.copy(isVisible = isVisible) }

    fun setLocalReadonly(id: String, isLocalReadonly: Boolean) = updateFlags(id, "只读") { it.copy(isLocalReadonly = isLocalReadonly) }

    fun setLocalColor(id: String, localColor: String?) = updateFlags(id, "颜色") { it.copy(localColor = localColor) }

    /** 「恢复远端颜色」。 */
    fun resetColor(id: String) = setLocalColor(id, null)

    /** 乐观更新：先改 UI 再落库；排他锁内复核账号世代与新鲜行，失败时回滚为数据库实际状态并提示。冻结行禁止写入。 */
    private fun updateFlags(id: String, label: String, transform: (CalendarItem) -> CalendarItem) {
        val before = _ui.value.calendars
        val existing = before.firstOrNull { it.id == id } ?: return
        if (existing.remoteMissing) {
            _ui.update { it.copy(message = "清单已冻结，请先核对") }
            return
        }
        val target = transform(existing)
        if (existing.remoteReadonly && label == "只读" && !target.isLocalReadonly) {
            _ui.update { it.copy(message = "远端只读，无法在本地解除") }
            return
        }
        _ui.update { it.copy(calendars = before.map { calendar -> if (calendar.id == id) target else calendar }) }
        val expectedGeneration = loadedGeneration
        val wasVisible = existing.isVisible
        viewModelScope.launch {
            var updated: CalendarItem? = null
            var failure: String? = null
            try {
                syncCoordinator.runExclusive {
                    withContext(Dispatchers.IO) {
                        val account = accountRepository.get()
                        if (account == null || (expectedGeneration != null && account.accountGeneration != expectedGeneration)) {
                            failure = "清单已变更，请刷新后重试"
                            return@withContext
                        }
                        val fresh = calendarRepository.get(id)
                        if (fresh == null || fresh.accountId != account.id || !showInCalendarManagement(fresh)) {
                            failure = "清单已变更，请刷新后重试"
                            return@withContext
                        }
                        if (fresh.remoteMissing) {
                            failure = "清单已冻结，请先核对"
                            return@withContext
                        }
                        if (fresh.remoteReadonly && label == "只读" && !target.isLocalReadonly) {
                            failure = "远端只读，无法在本地解除"
                            return@withContext
                        }
                        val nextVisible = if (label == "显隐") target.isVisible else fresh.isVisible
                        val nextLocalReadonly = if (label == "只读") target.isLocalReadonly else fresh.isLocalReadonly
                        val nextLocalColor = if (label == "颜色") target.localColor else fresh.localColor
                        val row = calendarRepository.updateLocalFlags(id, nextVisible, nextLocalReadonly, nextLocalColor)
                        if (row == null) {
                            failure = "清单已冻结，请先核对"
                            return@withContext
                        }
                        updated = row.toItem()
                    }
                }
            } catch (error: Exception) { mapFailure(error) {
                failure = "保存失败"
            } }
            val saved = updated
            if (failure != null || saved == null) {
                rollbackCalendars(failure ?: "保存失败")
                return@launch
            }
            _ui.update { ui ->
                if (ui.calendars.none { it.id == id }) ui
                else ui.copy(calendars = ui.calendars.map { if (it.id == id) saved else it })
            }
            withContext(NonCancellable) {
                val hide = label == "显隐" && wasVisible && !saved.isVisible
                applyCollectionEffects(id, hide)
            }
        }
    }

    private suspend fun applyCollectionEffects(id: String, hide: Boolean) {
        if (hide) {
            try {
                visibilityEffects.hideCalendar(id)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w("CalWidget", "撤销隐藏日历的提醒失败", e)
            }
            try {
                visibilityEffects.invalidateCalendar(id)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w("CalWidget", "更新隐藏日历的挂件缓存失败", e)
            }
        }
        try {
            todoListEffects.onListsChanged(id, requestInitialSync = false)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w("CalWidget", "刷新清单关联挂件与提醒失败", e)
        }
    }

    private suspend fun rollbackCalendars(message: String) {
        val fresh = try {
            withContext(Dispatchers.IO) {
                calendarRepository.list()
                    .filter(::showInCalendarManagement)
                    .sortedWith(compareBy<Calendar> { it.sortOrder }.thenBy { it.id })
                    .map(Calendar::toItem)
            }
        } catch (error: Exception) { mapFailure(error) {
            null
        } }
        _ui.update { ui ->
            if (fresh != null) ui.copy(calendars = fresh, message = message)
            else ui.copy(message = message)
        }
    }

    /** 「重新发现日历」：经第 2 轮共享发现合并入口，只补入新日历并保留已有本地设置。 */
    fun rediscover() {
        if (_ui.value.isRediscovering) return
        _ui.update { it.copy(isRediscovering = true, outcome = null, addedCount = null, message = null) }
        viewModelScope.launch {
            val stored = try {
                withContext(Dispatchers.IO) { credentialStore.get() }
            } catch (e: CancellationException) {
                _ui.update { it.copy(isRediscovering = false) }
                throw e
            } catch (error: Exception) { mapFailure(error) {
                _ui.update { it.copy(isRediscovering = false, message = "重新发现失败，请重试") }
                return@launch
            } }
            if (stored == null) {
                _ui.update { it.copy(isRediscovering = false, message = "请先配置账户", hasAccount = false) }
                return@launch
            }
            val beforeIds = try {
                withContext(Dispatchers.IO) { calendarRepository.list().map { it.id }.toSet() }
            } catch (e: CancellationException) {
                _ui.update { it.copy(isRediscovering = false) }
                throw e
            } catch (error: Exception) { mapFailure(error) {
                _ui.update { it.copy(isRediscovering = false, message = "读取日历失败") }
                return@launch
            } }
            val result = try {
                rediscovery.rediscover()
            } catch (e: CancellationException) {
                _ui.update { it.copy(isRediscovering = false) }
                throw e
            } catch (error: Exception) { mapFailure(error) {
                _ui.update { it.copy(isRediscovering = false, message = "重新发现失败，请重试") }
                return@launch
            } }
            val (calendars, added, hasAccount) = try {
                withContext(Dispatchers.IO) {
                    val account = accountRepository.get()
                    val after = calendarRepository.list()
                    val fresh = after
                        .filter(::showInCalendarManagement)
                        .sortedWith(compareBy<Calendar> { it.sortOrder }.thenBy { it.id })
                        .map(Calendar::toItem)
                    val addedCount = after.map { it.id }.toSet().count { it !in beforeIds }
                    loadedGeneration = account?.accountGeneration
                    Triple(fresh, addedCount, account != null)
                }
            } catch (e: CancellationException) {
                _ui.update { it.copy(isRediscovering = false) }
                throw e
            } catch (error: Exception) { mapFailure(error) {
                _ui.update { it.copy(isRediscovering = false, outcome = result, message = "读取日历失败") }
                return@launch
            } }
            if (added > 0) AppGraph.requestSyncIfConfigured()
            _ui.update {
                it.copy(
                    isRediscovering = false,
                    outcome = result,
                    addedCount = if (result is DiscoveryOutcome.Failure) null else added,
                    calendars = calendars,
                    hasAccount = hasAccount,
                )
            }
        }
    }

    fun messageShown() {
        _ui.update { it.copy(message = null) }
    }
}

private fun Calendar.toItem() = CalendarItem(
    id = id,
    displayName = displayName,
    remoteUrl = remoteUrl,
    remoteColor = remoteColor,
    localColor = localColor,
    isVisible = isVisible,
    isLocalReadonly = isLocalReadonly,
    remoteReadonly = remoteReadonly,
    eventsEnabled = eventsEnabled,
    todosEnabled = todosEnabled,
    remoteMissing = remoteMissing,
    sharedWithTodos = supportsTodoCompatibility(this),
)
