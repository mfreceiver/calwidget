package cn.vectory.calwidget.ui.settings

import android.content.Context
import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import cn.vectory.calwidget.core.caldav.CalendarDiscovery
import cn.vectory.calwidget.core.caldav.DiscoveryOutcome
import cn.vectory.calwidget.core.model.Calendar
import cn.vectory.calwidget.core.storage.AddressBookRecord
import cn.vectory.calwidget.core.storage.AddressBookRepository
import cn.vectory.calwidget.core.storage.CalendarRepository
import cn.vectory.calwidget.core.storage.SqlDatabase
import cn.vectory.calwidget.data.credential.CredentialStore
import cn.vectory.calwidget.di.AppGraph
import cn.vectory.calwidget.reminder.ReminderScheduler
import cn.vectory.calwidget.widget.WidgetUpdater
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import javax.inject.Inject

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
) {
    val isReadonly: Boolean get() = isLocalReadonly || remoteReadonly
    val isEditable: Boolean get() = isVisible && !isReadonly

    /** 远端集合名（URL 末段），与显示名不同时作为副标题展示。 */
    val remoteName: String?
        get() = remoteUrl.trimEnd('/').substringAfterLast('/').takeIf { it.isNotEmpty() && it != displayName }
}

/** 通讯录集合条目。 */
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
    /** 最近一次「重新发现日历」的结果。 */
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
    private val db: SqlDatabase,
    private val discovery: CalendarDiscovery,
    @ApplicationContext private val context: Context,
) : ViewModel() {

    private val addressBookRepository = AddressBookRepository(db)
    private val flagWrites = Mutex()
    private val _ui = MutableStateFlow(CalendarManagementUiState())
    val ui: StateFlow<CalendarManagementUiState> = _ui

    init {
        refresh()
    }

    fun refresh() {
        viewModelScope.launch(Dispatchers.IO) {
            val calendars = calendarRepository.list().map(Calendar::toItem)
            val addressBooks = addressBookRepository.list().map(AddressBookRecord::toItem)
            val hasAccount = credentialStore.get() != null
            _ui.update {
                it.copy(
                    loaded = true,
                    calendars = calendars,
                    addressBooks = addressBooks,
                    hasAccount = hasAccount,
                )
            }
        }
    }

    fun setAddressBookLocalReadonly(id: String, isLocalReadonly: Boolean) {
        val before = _ui.value.addressBooks
        val target = before.firstOrNull { it.id == id }?.copy(isLocalReadonly = isLocalReadonly) ?: return
        _ui.update { it.copy(addressBooks = before.map { ab -> if (ab.id == id) target else ab }) }
        viewModelScope.launch {
            flagWrites.withLock {
                withContext(Dispatchers.IO) {
                    val updated = addressBookRepository.updateLocalReadonly(id, isLocalReadonly)
                    if (updated == null) {
                        val fresh = addressBookRepository.list().map(AddressBookRecord::toItem)
                        _ui.update { it.copy(addressBooks = fresh, message = "保存失败") }
                    }
                }
            }
        }
    }

    fun setVisible(id: String, isVisible: Boolean) = updateFlags(id) { it.copy(isVisible = isVisible) }

    fun setLocalReadonly(id: String, isLocalReadonly: Boolean) = updateFlags(id) { it.copy(isLocalReadonly = isLocalReadonly) }

    fun setLocalColor(id: String, localColor: String?) = updateFlags(id) { it.copy(localColor = localColor) }

    /** 「恢复远端颜色」。 */
    fun resetColor(id: String) = setLocalColor(id, null)

    /** 乐观更新：先改 UI 再落库；失败时回滚为数据库实际状态并提示。 */
    private fun updateFlags(id: String, transform: (CalendarItem) -> CalendarItem) {
        val before = _ui.value.calendars
        val target = before.firstOrNull { it.id == id }?.let(transform) ?: return
        _ui.update { it.copy(calendars = before.map { calendar -> if (calendar.id == id) target else calendar }) }
        viewModelScope.launch {
            flagWrites.withLock {
                withContext(Dispatchers.IO) {
                    try {
                        calendarRepository.updateLocalFlags(id, target.isVisible, target.isLocalReadonly, target.localColor)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        val fresh = calendarRepository.list().map(Calendar::toItem)
                        _ui.update { it.copy(calendars = fresh, message = "保存失败") }
                        return@withContext
                    }
                    withContext(NonCancellable) {
                        if (!target.isVisible) invalidateHiddenCalendar(id)
                        AppGraph.widgetRerender?.invoke()
                    }
                }
            }
        }
    }

    private suspend fun invalidateHiddenCalendar(id: String) {
        try {
            ReminderScheduler.hideCalendar(context, id)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w("CalWidget", "撤销隐藏日历的提醒失败", e)
        }
        try {
            WidgetUpdater.invalidateCalendar(context, id)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w("CalWidget", "更新隐藏日历的挂件缓存失败", e)
        }
    }

    /** 「重新发现日历」：用已保存的凭据发现并只补入新日历（已有日历的本地标志不动）。 */
    fun rediscover() {
        if (_ui.value.isRediscovering) return
        _ui.update { it.copy(isRediscovering = true, outcome = null, addedCount = null) }
        viewModelScope.launch {
            val stored = withContext(Dispatchers.IO) { credentialStore.get() }
            if (stored == null) {
                _ui.update { it.copy(isRediscovering = false, message = "请先配置账户", hasAccount = false) }
                return@launch
            }
            when (val result = discovery.discoverSafely(stored.serverUrl, stored.username, stored.password)) {
                is DiscoveryOutcome.Success -> {
                    val (calendars, added) = withContext(Dispatchers.IO) {
                        val now = System.currentTimeMillis()
                        val count = CalendarImport.importNew(calendarRepository, result.result.calendars, now)
                        calendarRepository.list().map(Calendar::toItem) to count
                    }
                    if (added > 0) AppGraph.requestSyncIfConfigured()
                    _ui.update { it.copy(isRediscovering = false, outcome = result, addedCount = added, calendars = calendars) }
                }
                is DiscoveryOutcome.Failure -> _ui.update { it.copy(isRediscovering = false, outcome = result) }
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
)

private fun AddressBookRecord.toItem() = AddressBookItem(
    id = id,
    displayName = displayName,
    remoteUrl = remoteUrl,
    isLocalReadonly = isLocalReadonly,
    remoteReadonly = remoteReadonly,
)
