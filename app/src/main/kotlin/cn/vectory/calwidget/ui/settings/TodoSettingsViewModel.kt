package cn.vectory.calwidget.ui.settings

import cn.vectory.calwidget.ui.common.mapFailure

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import cn.vectory.calwidget.core.model.AppSettings
import cn.vectory.calwidget.core.model.Calendar
import cn.vectory.calwidget.core.model.TodoDefaultDue
import cn.vectory.calwidget.core.model.TodoDefaultPriority
import cn.vectory.calwidget.core.model.TodoDefaultReminder
import cn.vectory.calwidget.core.model.TodoListPolicy
import cn.vectory.calwidget.core.model.TodoListResolution
import cn.vectory.calwidget.core.model.TodoSortMode
import cn.vectory.calwidget.core.storage.AccountRepository
import cn.vectory.calwidget.core.storage.CalendarRepository
import cn.vectory.calwidget.core.sync.ListFailure
import cn.vectory.calwidget.core.sync.SyncCoordinator
import cn.vectory.calwidget.core.sync.SyncRunState
import cn.vectory.calwidget.data.settings.SettingsRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import javax.inject.Named
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

data class TodoSettingsState(
    val settings: AppSettings = AppSettings.DEFAULT,
    val candidates: List<Calendar> = emptyList(),
    val resolution: TodoListResolution = TodoListResolution.None,
    val message: String? = null,
)

data class TodoManagementStatus(
    val loading: Boolean = true,
    val hasAccount: Boolean = false,
    val accountGeneration: Int? = null,
    val writing: Boolean = false,
    val retryAllowed: Boolean = false,
    val confirmingDisable: cn.vectory.calwidget.core.sync.ListTarget? = null,
    val confirmingEnable: cn.vectory.calwidget.core.sync.ListTarget? = null,
    val abandonAllowed: Boolean = false,
    val confirmingAbandon: Boolean = false,
)

interface TodoSettingsActions {
    val state: StateFlow<TodoSettingsState>
    fun refresh()
    fun setDefault(calendarId: String?)
    fun setDue(value: TodoDefaultDue)
    fun setReminder(value: TodoDefaultReminder)
    fun setPriority(value: TodoDefaultPriority)
    fun setCompletedExpanded(value: Boolean)
    fun setSort(value: TodoSortMode)
    fun consumeMessage()
}

@HiltViewModel
class TodoSettingsViewModel @Inject constructor(
    private val settingsRepository: SettingsRepository,
    private val accountRepository: AccountRepository,
    private val calendarRepository: CalendarRepository,
    private val syncCoordinator: SyncCoordinator,
    @Named("settingsIo") private val ioDispatcher: CoroutineDispatcher,
) : ViewModel(), TodoSettingsActions {

    private val _state = MutableStateFlow(TodoSettingsState())
    override val state: StateFlow<TodoSettingsState> = _state
    private val _status = MutableStateFlow(TodoManagementStatus())
    val status: StateFlow<TodoManagementStatus> = _status

    private var loadGeneration = 0L
    private var loadedAccountId: String? = null
    private var loadedAccountGeneration: Int? = null
    private var accountInitialized = false
    private val reloadMutex = Mutex()

    init {
        refresh()
        viewModelScope.launch(ioDispatcher) {
            settingsRepository.settings.collect {
                withContext(ioDispatcher) { loadSnapshot() }
            }
        }
        viewModelScope.launch {
            var previous = syncCoordinator.state.value
            syncCoordinator.state.collect { current ->
                if (previous != SyncRunState.IDLE && current == SyncRunState.IDLE) refresh()
                previous = current
            }
        }
    }

    override fun refresh() {
        viewModelScope.launch(ioDispatcher) { loadSnapshot() }
    }

    private suspend fun loadSnapshot() {
        val generation = ++loadGeneration
        reloadMutex.withLock {
            if (generation != loadGeneration) return
            try {
                val account = accountRepository.get()
                if (generation != loadGeneration) return
                val settings = normalizeDefault(account)
                if (generation != loadGeneration) return
                val rows = calendarRepository.list()
                if (generation != loadGeneration) return
                val candidates = TodoListPolicy.candidates(settings, account?.id.orEmpty(), rows)
                _state.update {
                    it.copy(
                        settings = settings,
                        candidates = candidates,
                        resolution = TodoListPolicy.resolve(settings, candidates),
                    )
                }
                _status.update {
                    it.copy(
                        loading = false,
                        hasAccount = account != null,
                        accountGeneration = account?.accountGeneration,
                    )
                }
            } catch (failure: Exception) { mapFailure(failure) {
                if (generation == loadGeneration) {
                    _state.update { it.copy(message = "读取待办设置失败") }
                    _status.update { it.copy(loading = false) }
                }
            } }
        }
    }

    private suspend fun normalizeDefault(
        account: cn.vectory.calwidget.core.model.Account?,
    ): AppSettings {
        val current = settingsRepository.current()
        val identityChanged = accountInitialized && (
            loadedAccountId != account?.id || loadedAccountGeneration != account?.accountGeneration
            )
        val defaultId = current.defaultTodoCalendarId
        val otherAccount = if (account != null && defaultId != null) {
            try {
                calendarRepository.get(defaultId)?.accountId?.let { it != account.id } == true
            } catch (failure: Exception) { mapFailure(failure) {
                false
            } }
        } else {
            false
        }
        val stale = defaultId != null && (account == null || identityChanged || otherAccount)
        loadedAccountId = account?.id
        loadedAccountGeneration = account?.accountGeneration
        accountInitialized = true
        if (!stale) return current
        var updated = current
        syncCoordinator.runExclusive {
            val fresh = settingsRepository.current()
            if (fresh.defaultTodoCalendarId == defaultId) {
                settingsRepository.updateReporting({ message ->
                    _state.update { it.copy(message = message) }
                }) {
                    if (it.defaultTodoCalendarId == defaultId) it.copy(defaultTodoCalendarId = null) else it
                }
            }
            updated = settingsRepository.current()
        }
        return updated
    }

    override fun setDefault(calendarId: String?) {
        if (_status.value.writing) return
        val requested = calendarId?.takeIf { it.isNotBlank() }
        val expectedGeneration = _status.value.accountGeneration
        _status.update { it.copy(writing = true) }
        viewModelScope.launch(ioDispatcher) {
            var error: String? = null
            try {
                syncCoordinator.runExclusive {
                    val current = settingsRepository.current()
                    val account = accountRepository.get()
                    val rows = calendarRepository.list()
                    val generationMissing = expectedGeneration == null && account != null
                    val generationChanged = expectedGeneration != null &&
                        account?.accountGeneration != expectedGeneration
                    val invalidIdentity = account == null || generationChanged
                    error = when {
                        requested == null && generationMissing -> ListFailure.CHANGED.message
                        requested == null -> null
                        invalidIdentity || generationMissing -> ListFailure.ACCOUNT.message
                        TodoListPolicy.candidates(current, account.id, rows).none { it.id == requested } ->
                            ListFailure.CHANGED.message
                        else -> null
                    }
                    if (error == null || invalidIdentity) {
                        settingsRepository.updateReporting({ message ->
                            _state.update { it.copy(message = message) }
                        }) {
                            if (invalidIdentity) {
                                if (it.defaultTodoCalendarId == current.defaultTodoCalendarId) {
                                    it.copy(defaultTodoCalendarId = null)
                                } else {
                                    it
                                }
                            } else {
                                it.copy(defaultTodoCalendarId = requested)
                            }
                        }
                    }
                }
                loadSnapshot()
                if (error != null) {
                    _state.update { it.copy(message = error) }
                }
            } catch (failure: Exception) { mapFailure(failure) {
                _state.update { it.copy(message = "保存失败") }
            } } finally {
                withContext(NonCancellable) {
                    _status.update { it.copy(writing = false) }
                }
            }
        }
    }

    override fun setDue(value: TodoDefaultDue) = write { it.copy(todoDefaultDue = value) }
    override fun setReminder(value: TodoDefaultReminder) = write { it.copy(todoDefaultReminder = value) }
    override fun setPriority(value: TodoDefaultPriority) = write { it.copy(todoDefaultPriority = value) }
    override fun setCompletedExpanded(value: Boolean) = write { it.copy(todoCompletedExpanded = value) }
    override fun setSort(value: TodoSortMode) = write { it.copy(todoSort = value) }

    private fun write(transform: (AppSettings) -> AppSettings) {
        if (_status.value.writing) return
        _status.update { it.copy(writing = true) }
        viewModelScope.launch(ioDispatcher) {
            try {
                settingsRepository.updateReporting({ message ->
                    _state.update { it.copy(message = message) }
                }, transform)
                loadSnapshot()
            } catch (failure: Exception) { mapFailure(failure) {
                _state.update { it.copy(message = "保存失败") }
            } } finally {
                withContext(NonCancellable) {
                    _status.update { it.copy(writing = false) }
                }
            }
        }
    }

    override fun consumeMessage() {
        _state.update { it.copy(message = null) }
    }
}
