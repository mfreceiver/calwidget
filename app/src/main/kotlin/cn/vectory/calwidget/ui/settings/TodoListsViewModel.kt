package cn.vectory.calwidget.ui.settings

import cn.vectory.calwidget.ui.common.mapFailure

import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import cn.vectory.calwidget.core.caldav.DiscoveryOutcome
import cn.vectory.calwidget.core.model.AppSettings
import cn.vectory.calwidget.core.model.Calendar
import cn.vectory.calwidget.core.model.PendingTodoListCreate
import cn.vectory.calwidget.core.model.TodoCompat
import cn.vectory.calwidget.core.model.TodoListPolicy
import cn.vectory.calwidget.core.model.TodoListResolution
import cn.vectory.calwidget.core.storage.AccountRepository
import cn.vectory.calwidget.core.storage.CalendarRepository
import cn.vectory.calwidget.core.storage.SqlDatabase
import cn.vectory.calwidget.core.storage.TodoOutboxRepository
import cn.vectory.calwidget.core.storage.TodoRecurrenceOpRepository
import cn.vectory.calwidget.core.storage.TodoRepository
import cn.vectory.calwidget.core.sync.ListFailure
import cn.vectory.calwidget.core.sync.ListResult
import cn.vectory.calwidget.core.storage.TodoListOperation
import cn.vectory.calwidget.core.storage.TodoListOperationStore
import cn.vectory.calwidget.core.sync.FrozenReview
import cn.vectory.calwidget.core.sync.ListTarget
import cn.vectory.calwidget.core.sync.SyncCoordinator
import cn.vectory.calwidget.core.sync.SyncCategory
import cn.vectory.calwidget.core.sync.SyncSource
import cn.vectory.calwidget.data.credential.CredentialStore
import cn.vectory.calwidget.core.sync.SyncRunState
import cn.vectory.calwidget.core.sync.TodoListEffects
import cn.vectory.calwidget.di.CollectionVisibilityEffects
import cn.vectory.calwidget.core.sync.TodoListManager
import cn.vectory.calwidget.data.settings.SettingsRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import javax.inject.Named
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

data class TodoListRow(val calendar: Calendar, val target: ListTarget, val taskCount: Long, val pendingRename: TodoListOperation? = null)

data class TodoListsState(
    val settings: AppSettings = AppSettings.DEFAULT,
    val rows: List<TodoListRow> = emptyList(),
    val resolution: TodoListResolution = TodoListResolution.None,
    val confirmingDelete: ListTarget? = null,
    val confirmingRemoval: TodoListRow? = null,
    val busy: Boolean = false,
    val message: String? = null,
)

/** 仅用于本地预检。服务器判空、同步后复查和最终事务守卫仍独立执行。 */
internal fun TodoListsState.deleteRestriction(row: TodoListRow, candidates: List<Calendar>): String? {
    val calendar = row.calendar
    return when {
        !settings.todosServerSyncEnabled -> "请先开启待办同步"
        settings.pendingTodoListCreate != null -> "请先核对新建结果"
        !TodoListPolicy.isIndependent(calendar.declaredComponents) -> "仅支持独立清单"
        row.pendingRename != null || calendar.remoteMissing -> "请先核对清单"
        calendar.remoteReadonly -> "服务器只读"
        calendar.isLocalReadonly -> "请先关闭本地只读"
        !calendar.isVisible -> "请先显示此清单"
        !calendar.todosInitialized -> "请等待首次同步完成"
        calendar.id == settings.defaultTodoCalendarId || calendar.id == resolution.calendarId -> "请先更换默认清单"
        candidates.none { it.id != calendar.id && it.accountId == calendar.accountId &&
            TodoListPolicy.isIndependent(it.declaredComponents) } -> "需保留一个可用的独立清单"
        else -> null
    }
}

interface TodoListsActions {
    val state: StateFlow<TodoListsState>
    fun refresh()
    fun rediscover()
    fun createList(name: String)
    fun retryPendingCreate()
    fun recoverPendingCreate()
    fun renameList(target: ListTarget, newName: String)
    fun reviewFrozen(target: ListTarget)
    fun requestDelete(target: ListTarget)
    fun cancelDelete()
    fun confirmDelete()
    fun requestAbandonPendingCreate()
    fun cancelAbandonPendingCreate()
    fun confirmAbandonPendingCreate()
    fun setDefault(calendarId: String?)
    fun setVisible(id: String, visible: Boolean)
    fun setReadonly(id: String, readonly: Boolean)
    fun setColor(id: String, color: String?)
    fun setCompatible(id: String, enabled: Boolean)
    fun consumeMessage()
}

/** 1–64 Unicode 码点，拒绝控制符与非法 XML 字符；返回错误文案或 null。 */
internal fun todoListNameError(raw: String): String? {
    val name = raw.trim()
    val count = name.codePointCount(0, name.length)
    if (count !in 1..64) return ListFailure.INVALID_NAME.message
    var i = 0
    while (i < name.length) {
        val cp = name.codePointAt(i)
        if (cp < 0x20 || cp in 0x7F..0x9F) return ListFailure.INVALID_NAME.message
        val validXml = cp == 0x9 || cp == 0xA || cp == 0xD ||
            cp in 0x20..0xD7FF || cp in 0xE000..0xFFFD || cp in 0x10000..0x10FFFF
        if (!validXml) return ListFailure.INVALID_NAME.message
        i += Character.charCount(cp)
    }
    return null
}

@HiltViewModel
class TodoListsViewModel @Inject constructor(
    private val settingsRepository: SettingsRepository,
    private val credentialStore: CredentialStore,
    private val accountRepository: AccountRepository,
    private val calendarRepository: CalendarRepository,
    private val todoRepository: TodoRepository,
    private val todoListManager: TodoListManager,
    private val syncCoordinator: SyncCoordinator,
    @Named("settingsIo") private val ioDispatcher: CoroutineDispatcher,
    private val calendarRediscovery: CalendarRediscovery,
    private val todoOutboxRepository: TodoOutboxRepository,
    private val todoRecurrenceOpRepository: TodoRecurrenceOpRepository,
    private val db: SqlDatabase,
    private val todoListEffects: TodoListEffects,
    private val visibilityEffects: CollectionVisibilityEffects,
) : ViewModel(), TodoListsActions {

    private val _state = MutableStateFlow(TodoListsState())
    override val state: StateFlow<TodoListsState> = _state
    private val _status = MutableStateFlow(TodoManagementStatus())
    val status: StateFlow<TodoManagementStatus> = _status

    private var loadedAccountId: String? = null
    private var loadedAccountGeneration: Int? = null
    private var accountInitialized = false
    private val reloadMutex = Mutex()
    @Volatile private var confirmingDisableCompat: TodoCompat? = null
    @Volatile private var confirmingEnableCompat: TodoCompat? = null
    @Volatile private var abandonSnapshot: PendingTodoListCreate? = null
    @Volatile private var abandonAccountId: String? = null

    private fun clearPrivateConfirmations() {
        confirmingDisableCompat = null
        confirmingEnableCompat = null
        abandonSnapshot = null
        abandonAccountId = null
    }

    /** 同身份刷新保留指定默认；账户清除/换身份/默认行属于其它账户时清除。 */
    private suspend fun normalizeDefault(settings: AppSettings, account: cn.vectory.calwidget.core.model.Account?): AppSettings {
        val previousId = loadedAccountId
        val previousGeneration = loadedAccountGeneration
        val identityChanged = accountInitialized &&
            (previousId != account?.id || previousGeneration != account?.accountGeneration)
        loadedAccountId = account?.id
        loadedAccountGeneration = account?.accountGeneration
        accountInitialized = true
        val defaultId = settings.defaultTodoCalendarId ?: return settings
        var clear = account == null || identityChanged
        if (!clear && account != null) {
            val row = try {
                calendarRepository.get(defaultId)
            } catch (failure: Exception) { mapFailure(failure) {
                null
            } }
            if (row != null && row.accountId != account.id) clear = true
        }
        if (!clear) return settings
        var updated = settings
        syncCoordinator.runExclusive {
            val current = settingsRepository.current()
            if (current.defaultTodoCalendarId == defaultId) {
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

    init {
        refresh()
        viewModelScope.launch(ioDispatcher) {
            settingsRepository.settings.collect { settings ->
                withContext(ioDispatcher) { loadSnapshot() }
            }
        }
        viewModelScope.launch {
            syncCoordinator.listRevision.drop(1).collect { refresh() }
        }
        viewModelScope.launch {
            var previous = syncCoordinator.state.value
            syncCoordinator.state.collect { current ->
                if (previous != SyncRunState.IDLE && current == SyncRunState.IDLE) refresh()
                previous = current
            }
        }
    }

    private suspend fun loadSnapshot() {
        reloadMutex.withLock {
            val accountIdBefore = loadedAccountId
            try {
                val account = accountRepository.get()
                val baseSettings = settingsRepository.current()
                val settings = normalizeDefault(baseSettings, account)
                val rows = if (account == null) emptyList() else calendarRepository.list()
                    .filter { it.accountId == account.id }
                    .sortedWith(compareBy<Calendar> { it.sortOrder }.thenBy { it.id })
                val renames = account?.let {
                    TodoListOperationStore(db).pending(it.id, it.accountGeneration.toLong())
                        .filter { op -> op.kind == "RENAME" }.associateBy { op -> op.calendarId }
                }.orEmpty()
                val mapped = if (account == null) emptyList() else rows.map { row ->
                    val count = try {
                        todoRepository.countByCalendar(row.id)
                    } catch (failure: Exception) { mapFailure(failure) {
                        -1L
                    } }
                    TodoListRow(
                        row,
                        ListTarget(account.id, account.accountGeneration, row.id, row.remoteUrl, row.displayName, row.isReadonly),
                        count, renames[row.id]?.takeIf { it.remoteUrl == row.remoteUrl && !row.remoteMissing },
                    )
                }
                val candidates = if (account == null) emptyList() else TodoListPolicy.candidates(settings, account.id, rows)
                val resolution = TodoListPolicy.resolve(settings, candidates)
                val oldStatus = _status.value
                val oldPending = _state.value.settings.pendingTodoListCreate
                val newPending = settings.pendingTodoListCreate
                val oldGeneration = oldStatus.accountGeneration
                val identityChanged = (oldGeneration != null && oldGeneration != account?.accountGeneration) ||
                    (accountIdBefore != null && accountIdBefore != account?.id)
                val pendingRemoved = oldPending != null && newPending == null
                val pendingReplaced = oldPending != null && newPending != null && oldPending != newPending
                val revokeAuthorization = identityChanged || account == null ||
                    !settings.todosServerSyncEnabled || pendingRemoved || pendingReplaced
                if (revokeAuthorization) clearPrivateConfirmations()
                _state.update {
                    it.copy(
                        settings = settings,
                        rows = mapped,
                        resolution = resolution,
                        confirmingRemoval = it.confirmingRemoval?.takeIf { row ->
                            !revokeAuthorization && mapped.any { fresh ->
                                fresh.target == row.target && fresh.calendar.remoteMissing && fresh.taskCount == row.taskCount
                            }
                        },
                        confirmingDelete = if (revokeAuthorization) null else it.confirmingDelete,
                    )
                }
                _status.update {
                    it.copy(
                        loading = false,
                        hasAccount = account != null,
                        accountGeneration = account?.accountGeneration,
                        retryAllowed = if (revokeAuthorization) false else it.retryAllowed,
                        abandonAllowed = if (revokeAuthorization) false else it.abandonAllowed,
                        confirmingAbandon = if (revokeAuthorization) false else it.confirmingAbandon,
                        confirmingDisable = if (revokeAuthorization) null else it.confirmingDisable,
                        confirmingEnable = if (revokeAuthorization) null else it.confirmingEnable,
                    )
                }
            } catch (failure: Exception) { mapFailure(failure) {
                _state.update { it.copy(message = "读取清单失败") }
                _status.update { it.copy(loading = false) }
            } }
        }
    }

    override fun refresh() {
        viewModelScope.launch(ioDispatcher) { loadSnapshot() }
    }

    private suspend fun refreshNow() {
        loadSnapshot()
    }

    private fun startBusy(block: suspend () -> Unit) {
        if (_state.value.busy || _status.value.writing) return
        _state.update { it.copy(busy = true) }
        _status.update { it.copy(writing = true) }
        viewModelScope.launch(ioDispatcher) {
            try {
                block()
            } catch (failure: Exception) { mapFailure(failure) {
                _state.update { it.copy(message = "操作失败，请重试") }
            } } finally {
                withContext(NonCancellable) {
                    _state.update { it.copy(busy = false) }
                    _status.update { it.copy(writing = false) }
                }
            }
        }
    }

    private fun setMessage(message: String?) {
        _state.update { it.copy(message = message) }
    }

    override fun consumeMessage() {
        _state.update { it.copy(message = null) }
    }

    override fun rediscover() {
        startBusy {
            clearPrivateConfirmations()
            _status.update {
                it.copy(retryAllowed = false, abandonAllowed = false, confirmingAbandon = false)
            }
            val accountBefore = accountRepository.get()
            val pendingBefore = settingsRepository.current().pendingTodoListCreate
            var recovered: ListResult? = null
            if (pendingBefore != null) {
                recovered = todoListManager.recoverPendingCreate()
            }
            val outcome = calendarRediscovery.rediscover()
            val accountAfter = accountRepository.get()
            val pendingAfter = settingsRepository.current().pendingTodoListCreate
            val sameSnapshot = accountBefore != null && accountAfter != null &&
                accountBefore.id == accountAfter.id &&
                accountBefore.accountGeneration == accountAfter.accountGeneration &&
                pendingBefore == pendingAfter &&
                (pendingBefore == null || pendingBefore.accountGeneration == accountBefore.accountGeneration)
            if (pendingBefore != null && sameSnapshot && recovered is ListResult.Failure) {
                _status.update {
                    it.copy(
                        retryAllowed = recovered.reason == ListFailure.RETRY_CREATE,
                        abandonAllowed = recovered.reason == ListFailure.CREATE_OCCUPIED,
                    )
                }
            }
            val message = when (outcome) {
                is DiscoveryOutcome.Success -> "已重新发现 ${outcome.result.calendars.size} 个日历"
                is DiscoveryOutcome.Connected -> DiscoveryMessages.CONNECTED_NO_LISTS
                is DiscoveryOutcome.Failure -> DiscoveryMessages.describe(outcome)
            }
            setMessage(message)
            refreshNow()
        }
    }

    override fun createList(name: String) {
        val normalized = name.trim()
        startBusy {
            val error = todoListNameError(name)
            if (error != null) {
                setMessage(error)
                return@startBusy
            }
            val current = settingsRepository.current()
            if (!current.todosServerSyncEnabled) {
                setMessage(ListFailure.DISABLED.message)
                return@startBusy
            }
            if (current.pendingTodoListCreate != null) {
                setMessage("请先核对清单")
                return@startBusy
            }
            val accountBefore = accountRepository.get()
            val pendingBefore = current.pendingTodoListCreate
            val result = todoListManager.createList(normalized)
            if (result is ListResult.Failure &&
                (result.reason == ListFailure.RETRY_CREATE || result.reason == ListFailure.CREATE_OCCUPIED)
            ) {
                val accountAfter = accountRepository.get()
                val pendingAfter = settingsRepository.current().pendingTodoListCreate
                if (accountBefore != null && accountAfter != null &&
                    accountAfter.id == accountBefore.id &&
                    accountAfter.accountGeneration == accountBefore.accountGeneration &&
                    pendingBefore == null && pendingAfter != null &&
                    pendingAfter.accountGeneration == accountBefore.accountGeneration
                ) {
                    _status.update {
                        it.copy(
                            retryAllowed = result.reason == ListFailure.RETRY_CREATE,
                            abandonAllowed = result.reason == ListFailure.CREATE_OCCUPIED,
                        )
                    }
                }
            }
            handleListResult(result, successMessage = "已创建清单")
        }
    }

    private suspend fun handleListResult(result: ListResult?, successMessage: String? = null) {
        if (result == null) {
            refreshNow()
            return
        }
        when (result) {
            is ListResult.Success -> {
                setMessage(successMessage)
                refreshNow()
            }
            is ListResult.NeedsReview -> {
                setMessage(listResultMessage(result))
                refreshNow()
            }
            is ListResult.CreateAbandoned -> {
                setMessage(listResultMessage(result))
                refreshNow()
            }
            is ListResult.Failure -> {
                setMessage(listResultMessage(result))
                refreshNow()
            }
        }
    }

    override fun retryPendingCreate() {
        if (!_state.value.settings.todosServerSyncEnabled) {
            setMessage(ListFailure.DISABLED.message)
            return
        }
        val pending = _state.value.settings.pendingTodoListCreate ?: return
        if (!_status.value.retryAllowed) return
        startBusy {
            clearPrivateConfirmations()
            _status.update { it.copy(retryAllowed = false, abandonAllowed = false, confirmingAbandon = false) }
            val account = accountRepository.get()
            val current = settingsRepository.current()
            val currentPending = current.pendingTodoListCreate
            if (!current.todosServerSyncEnabled) {
                setMessage(ListFailure.DISABLED.message)
                refreshNow()
                return@startBusy
            }
            if (account == null) {
                setMessage(ListFailure.ACCOUNT.message)
                refreshNow()
                return@startBusy
            }
            if (currentPending != pending || account.accountGeneration != pending.accountGeneration) {
                setMessage(ListFailure.CHANGED.message)
                refreshNow()
                return@startBusy
            }
            val result = todoListManager.createList(pending.name, retry = true)
            if (result is ListResult.Failure &&
                (result.reason == ListFailure.RETRY_CREATE || result.reason == ListFailure.CREATE_OCCUPIED)
            ) {
                val accountAfter = accountRepository.get()
                val pendingAfter = settingsRepository.current().pendingTodoListCreate
                if (accountAfter != null && accountAfter.id == account.id &&
                    accountAfter.accountGeneration == account.accountGeneration && pendingAfter == pending
                ) {
                    _status.update {
                        it.copy(
                            retryAllowed = result.reason == ListFailure.RETRY_CREATE,
                            abandonAllowed = result.reason == ListFailure.CREATE_OCCUPIED,
                        )
                    }
                }
            }
            handleListResult(result, successMessage = "已创建清单")
        }
    }

    override fun recoverPendingCreate() {
        if (!_state.value.settings.todosServerSyncEnabled) {
            setMessage(ListFailure.DISABLED.message)
            return
        }
        startBusy {
            clearPrivateConfirmations()
            _status.update { it.copy(retryAllowed = false, abandonAllowed = false, confirmingAbandon = false) }
            val accountBefore = accountRepository.get()
            val pendingBefore = settingsRepository.current().pendingTodoListCreate
            val result = todoListManager.recoverPendingCreate()
            val accountAfter = accountRepository.get()
            val pendingAfter = settingsRepository.current().pendingTodoListCreate
            val sameSnapshot = accountBefore != null && accountAfter != null &&
                accountBefore.id == accountAfter.id &&
                accountBefore.accountGeneration == accountAfter.accountGeneration &&
                pendingAfter == pendingBefore &&
                (pendingBefore == null || pendingBefore.accountGeneration == accountBefore.accountGeneration)
            if (result is ListResult.Failure && result.reason == ListFailure.RETRY_CREATE && sameSnapshot) {
                _status.update { it.copy(retryAllowed = true, abandonAllowed = false) }
            }
            if (result is ListResult.Failure && result.reason == ListFailure.CREATE_OCCUPIED && sameSnapshot) {
                _status.update { it.copy(abandonAllowed = true, retryAllowed = false) }
            }
            handleListResult(result)
        }
    }

    override fun requestAbandonPendingCreate() {
        if (_state.value.busy || _status.value.writing) return
        val pending = _state.value.settings.pendingTodoListCreate ?: return
        val status = _status.value
        if (!status.abandonAllowed || !_state.value.settings.todosServerSyncEnabled) return
        val accountId = loadedAccountId ?: return
        if (status.accountGeneration == null || status.accountGeneration != pending.accountGeneration) return
        if (loadedAccountGeneration != pending.accountGeneration) return
        abandonSnapshot = pending
        abandonAccountId = accountId
        _status.update { it.copy(confirmingAbandon = true) }
    }

    override fun cancelAbandonPendingCreate() {
        abandonSnapshot = null
        abandonAccountId = null
        _status.update { it.copy(confirmingAbandon = false) }
    }

    override fun confirmAbandonPendingCreate() {
        if (_state.value.busy || _status.value.writing) return
        if (!_status.value.confirmingAbandon) return
        val pending = abandonSnapshot ?: return
        val expectedAccountId = abandonAccountId
        abandonSnapshot = null
        abandonAccountId = null
        _status.update { it.copy(confirmingAbandon = false, abandonAllowed = false) }
        startBusy {
            if (expectedAccountId == null) {
                setMessage(ListFailure.ACCOUNT.message)
                refreshNow()
                return@startBusy
            }
            val result = todoListManager.abandonPendingCreate(expectedAccountId, pending)
            setMessage(listResultMessage(result))
            if (result is ListResult.Failure &&
                (result.reason == ListFailure.RETRY_CREATE || result.reason == ListFailure.CREATE_OCCUPIED)
            ) {
                val accountAfter = accountRepository.get()
                val pendingAfter = settingsRepository.current().pendingTodoListCreate
                if (accountAfter != null && accountAfter.id == expectedAccountId &&
                    accountAfter.accountGeneration == pending.accountGeneration &&
                    pendingAfter == pending
                ) {
                    _status.update {
                        it.copy(
                            retryAllowed = result.reason == ListFailure.RETRY_CREATE,
                            abandonAllowed = result.reason == ListFailure.CREATE_OCCUPIED,
                        )
                    }
                }
            }
            refreshNow()
        }
    }

    override fun renameList(target: ListTarget, newName: String) {
        startBusy {
            val error = todoListNameError(newName)
            if (error != null) {
                setMessage(error)
                return@startBusy
            }
            val current = settingsRepository.current()
            if (!current.todosServerSyncEnabled) {
                setMessage(ListFailure.DISABLED.message)
                return@startBusy
            }
            val account = accountRepository.get()
            if (account == null || account.id != target.accountId ||
                account.accountGeneration != target.accountGeneration ||
                _status.value.accountGeneration != target.accountGeneration
            ) {
                setMessage(ListFailure.CHANGED.message)
                return@startBusy
            }
            val fresh = calendarRepository.get(target.calendarId)
            if (fresh == null || fresh.accountId != target.accountId || fresh.remoteUrl != target.href ||
                fresh.displayName != target.displayName || fresh.isReadonly != target.readonly ||
                fresh.remoteMissing || fresh.declaredComponents != Calendar.DeclaredComponents.VTODO_ONLY ||
                fresh.isReadonly
            ) {
                setMessage(ListFailure.PROTECTED.message)
                return@startBusy
            }
            val result = todoListManager.renameList(target, newName.trim())
            handleListResult(result, successMessage = "已重命名清单")
        }
    }

    fun dismissRename(row: TodoListRow) {
        val op = row.pendingRename ?: return
        if (_state.value.rows.none { it.target == row.target && it.pendingRename == op }) return
        startBusy {
            handleListResult(todoListManager.dismissRename(row.target, op), "已结束本次改名核对")
        }
    }

    override fun reviewFrozen(target: ListTarget) {
        if (_state.value.busy || _status.value.writing) return
        val row = _state.value.rows.firstOrNull { it.target == target && it.calendar.remoteMissing }
        if (row == null) { setMessage("清单已变化，请刷新后重试"); return }
        startBusy {
            val result = todoListManager.reviewFrozen(target)
            refreshNow()
            if (result == FrozenReview.EXTERNAL_ABSENT) {
                _state.update { state ->
                    val snapshot = state.rows.singleOrNull {
                        it.target == target && it.calendar.remoteMissing && it.taskCount >= 0
                    }
                    if (snapshot == null || !state.settings.todosServerSyncEnabled) {
                        state.copy(message = "无法确认本地任务数量，已保留副本")
                    } else state.copy(confirmingRemoval = snapshot)
                }
            } else showReviewResult(result)
        }
    }

    fun cancelRemoval() {
        _state.update { it.copy(confirmingRemoval = null) }
    }

    fun confirmRemoval() {
        val state = _state.value
        val snapshot = state.confirmingRemoval ?: return
        if (state.busy || _status.value.writing || _status.value.loading) return
        cancelRemoval()
        if (!state.settings.todosServerSyncEnabled || state.rows.none {
                it.target == snapshot.target && it.calendar.remoteMissing && it.taskCount == snapshot.taskCount
            }) {
            setMessage("清单已变化，请重新核对")
            return
        }
        startBusy {
            val result = todoListManager.removeExternalCopy(snapshot.target, snapshot.taskCount)
            refreshNow()
            showReviewResult(result)
        }
    }

    private fun showReviewResult(result: FrozenReview) {
        setMessage(when (result) {
            FrozenReview.RESTORED -> "任务已核对一致，清单已恢复同步"
            FrozenReview.DIFFERENT -> "服务器清单或任务已变化，已保留本地副本并暂停写入"
            FrozenReview.BLOCKED -> "本地仍有未同步的更改或关联数据，已保留副本"
            FrozenReview.REMOVED -> "已从本机移除清单副本"
            FrozenReview.EXTERNAL_ABSENT -> "服务器上已找不到此清单"
            FrozenReview.CLEANED -> "清单已确认删除"
            FrozenReview.PRESENT -> "服务器仍有此清单，已保留并暂停写入"
            FrozenReview.ABSENT_UNCONFIRMED -> "尚不能确认删除结果，清单仍暂停写入"
            FrozenReview.UNAVAILABLE -> "暂时无法核对，清单仍暂停写入"
            FrozenReview.DISABLED -> "待办同步已关闭，无法核对"
            FrozenReview.OFFLINE -> "网络不可用，无法核对"
            FrozenReview.CHANGED -> "清单已变化，请刷新后重试"
        })
    }

    override fun requestDelete(target: ListTarget) {
        if (_state.value.busy || _status.value.writing || _status.value.loading) return
        val state = _state.value
        val row = state.rows.firstOrNull { it.calendar.id == target.calendarId }
        if (row == null || row.target != target || _status.value.accountGeneration != target.accountGeneration) {
            setMessage(ListFailure.CHANGED.message)
            return
        }
        val calendar = row.calendar
        val available = TodoListPolicy.candidates(state.settings, target.accountId, state.rows.map { it.calendar })
        state.deleteRestriction(row, available)?.let { reason ->
            setMessage(reason)
            return
        }
        startBusy {
            val account = accountRepository.get()
            val credentials = credentialStore.get()?.toCalDav()
            if (account == null || account.id != target.accountId || account.accountGeneration != target.accountGeneration ||
                credentials == null || account.serverUrl != credentials.serverUrl || account.username != credentials.username
            ) {
                setMessage(ListFailure.ACCOUNT.message)
                return@startBusy
            }
            val report = syncCoordinator.syncNow(credentials, forceFullPull = true, source = SyncSource.MANUAL, categories = setOf(SyncCategory.TODOS))
            val todosResult = report.categoryResults[SyncCategory.TODOS]
            if (todosResult == null || !todosResult.attempted || todosResult.skipped || todosResult.issues.isNotEmpty() ||
                report.hasProblems || report.errors.isNotEmpty() || report.issues.isNotEmpty()
            ) {
                setMessage("同步待办失败，请先同步核对")
                return@startBusy
            }
            val count = try { todoRepository.countByCalendar(calendar.id) } catch (failure: Exception) { mapFailure(failure) { -1L } }
            if (count < 0) {
                setMessage(ListFailure.LOCAL.message)
                return@startBusy
            }
            if (count > 0) {
                setMessage(ListFailure.NOT_EMPTY.message.format(count))
                return@startBusy
            }
            val dependency = try {
                db.transaction { tx ->
                    calendarRepository.hasDeleteDependencies(tx, calendar.id) ||
                        todoRepository.hasConflicts(tx, calendar.id) ||
                        todoOutboxRepository.hasPendingForCalendar(tx, calendar.id) ||
                        todoRecurrenceOpRepository.hasOperationsForCalendar(tx, calendar.id)
                }
            } catch (failure: Exception) { mapFailure(failure) { true } }
            if (dependency) {
                setMessage(ListFailure.DEPENDENCY.message)
                return@startBusy
            }
            val currentSettings = settingsRepository.current()
            if (!currentSettings.todosServerSyncEnabled) {
                setMessage(ListFailure.DISABLED.message)
                return@startBusy
            }
            val fresh = calendarRepository.get(calendar.id)
            if (fresh == null || fresh.accountId != target.accountId || fresh.remoteUrl != target.href ||
                fresh.displayName != target.displayName || fresh.isReadonly != target.readonly ||
                fresh.declaredComponents != Calendar.DeclaredComponents.VTODO_ONLY
            ) {
                setMessage(ListFailure.CHANGED.message)
                return@startBusy
            }
            val candidates = TodoListPolicy.candidates(currentSettings, target.accountId, calendarRepository.list())
            val resolution = TodoListPolicy.resolve(currentSettings, candidates)
            val checked = state.copy(settings = currentSettings, resolution = resolution)
            val currentRename = TodoListOperationStore(db).pending(target.accountId, target.accountGeneration.toLong())
                .firstOrNull { it.kind == "RENAME" && it.calendarId == calendar.id }
            checked.deleteRestriction(row.copy(calendar = fresh, pendingRename = currentRename), candidates)?.let {
                setMessage(it)
                return@startBusy
            }
            _state.update { it.copy(confirmingDelete = target) }
        }
    }

    override fun cancelDelete() {
        _state.update { it.copy(confirmingDelete = null) }
    }

    override fun confirmDelete() {
        if (_state.value.busy || _status.value.writing) return
        val target = _state.value.confirmingDelete ?: return
        _state.update { it.copy(confirmingDelete = null) }
        startBusy {
            val result = todoListManager.deleteList(target)
            if (result is ListResult.Success) {
                syncCoordinator.runExclusive {
                    val current = settingsRepository.current()
                    if (current.defaultTodoCalendarId == target.calendarId) {
                        settingsRepository.update {
                            if (it.defaultTodoCalendarId == target.calendarId) it.copy(defaultTodoCalendarId = null) else it
                        }
                    }
                }
            }
            handleListResult(result, successMessage = "已删除清单")
        }
    }

    override fun setDefault(calendarId: String?) {
        val requested = calendarId?.takeIf { it.isNotBlank() }
        val expectedGeneration = _status.value.accountGeneration
        startBusy {
            var changed = false
            syncCoordinator.runExclusive {
                val account = accountRepository.get()
                if (account == null) {
                    if (requested == null) {
                        val settings = settingsRepository.current()
                        if (settings.defaultTodoCalendarId != null) {
                            settingsRepository.update { it.copy(defaultTodoCalendarId = null) }
                            changed = true
                        }
                    } else {
                        setMessage(ListFailure.ACCOUNT.message)
                    }
                    return@runExclusive
                }
                if (expectedGeneration == null || account.accountGeneration != expectedGeneration) {
                    setMessage(ListFailure.ACCOUNT.message)
                    return@runExclusive
                }
                val settings = settingsRepository.current()
                val rows = calendarRepository.list()
                val candidates = TodoListPolicy.candidates(settings, account.id, rows)
                if (requested == null || candidates.any { it.id == requested }) {
                    if (settings.defaultTodoCalendarId != requested) {
                        settingsRepository.update { it.copy(defaultTodoCalendarId = requested) }
                        changed = true
                    }
                } else {
                    setMessage(ListFailure.CHANGED.message)
                }
            }
            refreshNow()
        }
    }

    private fun currentAccountGeneration(): Int? = _status.value.accountGeneration

    private fun bindTarget(calendar: Calendar, accountId: String, generation: Int): ListTarget? {
        if (calendar.accountId != accountId) return null
        return ListTarget(accountId, generation, calendar.id, calendar.remoteUrl, calendar.displayName, calendar.isReadonly)
    }

    override fun setVisible(id: String, visible: Boolean) = updateLocalFlag(id) { row ->
        row.copy(isVisible = visible)
    }

    override fun setReadonly(id: String, readonly: Boolean) = updateLocalFlag(id) { row ->
        if (!readonly && row.remoteReadonly) null else row.copy(isLocalReadonly = readonly)
    }

    override fun setColor(id: String, color: String?) = updateLocalFlag(id) { row ->
        row.copy(localColor = color)
    }

    private fun updateLocalFlag(id: String, transform: (Calendar) -> Calendar?) {
        val expectedGeneration = currentAccountGeneration()
        startBusy {
            var updated: Calendar? = null
            var wasVisible = true
            syncCoordinator.runExclusive {
                val account = accountRepository.get() ?: run {
                    setMessage(ListFailure.ACCOUNT.message)
                    return@runExclusive
                }
                if (expectedGeneration == null || account.accountGeneration != expectedGeneration) {
                    setMessage(ListFailure.ACCOUNT.message)
                    return@runExclusive
                }
                val current = calendarRepository.get(id)?.takeIf { it.accountId == account.id } ?: run {
                    setMessage(ListFailure.CHANGED.message)
                    return@runExclusive
                }
                wasVisible = current.isVisible
                val next = transform(current)
                if (next == null) {
                    setMessage(ListFailure.PROTECTED.message)
                    return@runExclusive
                }
                if (next.remoteMissing) {
                    setMessage(ListFailure.CHANGED.message)
                    return@runExclusive
                }
                updated = calendarRepository.updateLocalFlags(id, next.isVisible, next.isLocalReadonly, next.localColor)
                if (updated == null) setMessage(ListFailure.CHANGED.message)
            }
            val fresh = updated
            if (fresh != null) {
                if (wasVisible && !fresh.isVisible) {
                    try {
                        visibilityEffects.hideCalendar(id)
                    } catch (e: CancellationException) { throw e } catch (e: Exception) { Log.w("CalWidget", "撤销隐藏清单的提醒失败", e) }
                    try {
                        visibilityEffects.invalidateCalendar(id)
                    } catch (e: CancellationException) { throw e } catch (e: Exception) { Log.w("CalWidget", "更新隐藏清单的挂件缓存失败", e) }
                }
                try {
                    todoListEffects.onListsChanged(id, requestInitialSync = false)
                } catch (e: CancellationException) { throw e } catch (e: Exception) { Log.w("CalWidget", "刷新清单关联挂件与提醒失败", e) }
            }
            refreshNow()
        }
    }

    override fun setCompatible(id: String, enabled: Boolean) {
        if (_state.value.busy || _status.value.writing || _status.value.loading) return
        val state = _state.value
        val row = state.rows.firstOrNull { it.calendar.id == id } ?: return
        if (!supportsTodoCompatibility(row.calendar)) {
            setMessage(ListFailure.CHANGED.message)
            return
        }
        if (!state.settings.todosServerSyncEnabled) {
            setMessage(ListFailure.DISABLED.message)
            return
        }
        if (row.calendar.remoteMissing || row.calendar.isReadonly) {
            setMessage(ListFailure.PROTECTED.message)
            return
        }
        if (enabled) {
            if (row.calendar.todoCompat == TodoCompat.ON) return
            if (state.settings.pendingTodoListCreate != null) {
                setMessage("请先核对清单")
                return
            }
            confirmingEnableCompat = row.calendar.todoCompat
            confirmingDisableCompat = null
            _status.update { it.copy(confirmingEnable = row.target, confirmingDisable = null) }
        } else {
            if (row.calendar.todoCompat == TodoCompat.OFF) return
            val expectedCompat = row.calendar.todoCompat
            startBusy {
                val blocked = try {
                    db.transaction { tx ->
                        todoRepository.hasConflicts(tx, id) ||
                            todoOutboxRepository.hasPendingForCalendar(tx, id) ||
                            todoRecurrenceOpRepository.hasOperationsForCalendar(tx, id)
                    }
                } catch (failure: Exception) { mapFailure(failure) { true } }
                if (blocked) {
                    setMessage(ListFailure.DEPENDENCY.message)
                } else {
                    val account = accountRepository.get()
                    val currentSettings = settingsRepository.current()
                    val fresh = calendarRepository.get(id)
                    val stillValid = account != null && account.id == row.target.accountId &&
                        account.accountGeneration == row.target.accountGeneration &&
                        currentSettings.todosServerSyncEnabled &&
                        fresh != null && fresh.accountId == row.target.accountId &&
                        fresh.remoteUrl == row.target.href && fresh.displayName == row.target.displayName &&
                        fresh.isReadonly == row.target.readonly && !fresh.remoteMissing &&
                        supportsTodoCompatibility(fresh) && fresh.todoCompat == expectedCompat
                    if (!stillValid) {
                        setMessage(ListFailure.CHANGED.message)
                    } else {
                        confirmingDisableCompat = expectedCompat
                        confirmingEnableCompat = null
                        _status.update { it.copy(confirmingDisable = row.target, confirmingEnable = null) }
                    }
                }
            }
        }
    }

    fun confirmCompatibility() {
        if (_state.value.busy || _status.value.writing) return
        val disable = _status.value.confirmingDisable
        val enable = _status.value.confirmingEnable
        val target = disable ?: enable ?: return
        val enabling = disable == null
        val expectedCompat = if (enabling) confirmingEnableCompat else confirmingDisableCompat
        confirmingDisableCompat = null
        confirmingEnableCompat = null
        _status.update { it.copy(confirmingDisable = null, confirmingEnable = null) }
        startBusy {
            var updated: Calendar? = null
            var failure: String? = null
            syncCoordinator.runExclusive {
                val account = accountRepository.get()
                val settings = settingsRepository.current()
                if (account == null) { failure = ListFailure.ACCOUNT.message; return@runExclusive }
                if (account.id != target.accountId || account.accountGeneration != target.accountGeneration) {
                    failure = ListFailure.ACCOUNT.message; return@runExclusive
                }
                if (!settings.todosServerSyncEnabled) { failure = ListFailure.DISABLED.message; return@runExclusive }
                if (enabling && settings.pendingTodoListCreate != null) { failure = "请先核对清单"; return@runExclusive }
                val row = calendarRepository.get(target.calendarId) ?: run { failure = ListFailure.CHANGED.message; return@runExclusive }
                if (row.accountId != target.accountId || row.remoteUrl != target.href || row.displayName != target.displayName ||
                    row.isReadonly != target.readonly || !supportsTodoCompatibility(row) || row.remoteMissing
                ) {
                    failure = ListFailure.CHANGED.message; return@runExclusive
                }
                if (expectedCompat != null && row.todoCompat != expectedCompat) {
                    failure = ListFailure.CHANGED.message; return@runExclusive
                }
                if (enabling && row.todoCompat == TodoCompat.ON) { failure = ListFailure.CHANGED.message; return@runExclusive }
                if (!enabling && row.todoCompat == TodoCompat.OFF) { failure = ListFailure.CHANGED.message; return@runExclusive }
                if (!enabling) {
                    val blocked = try {
                        db.transaction { tx ->
                            todoRepository.hasConflicts(tx, target.calendarId) ||
                                todoOutboxRepository.hasPendingForCalendar(tx, target.calendarId) ||
                                todoRecurrenceOpRepository.hasOperationsForCalendar(tx, target.calendarId)
                        }
                    } catch (failure: Exception) { mapFailure(failure) { true } }
                    if (blocked) {
                        failure = ListFailure.DEPENDENCY.message
                        return@runExclusive
                    }
                }
                val next = calendarRepository.updateTodoCompat(target.calendarId, if (enabling) TodoCompat.ON else TodoCompat.OFF)
                if (next == null) {
                    failure = if (enabling) ListFailure.CHANGED.message else ListFailure.DEPENDENCY.message
                } else {
                    updated = next
                }
            }
            if (failure != null) {
                setMessage(failure)
                refreshNow()
                return@startBusy
            }
            val fresh = updated ?: return@startBusy
            val requestInitial = enabling && fresh.todosEnabled && !fresh.todosInitialized
            if (!enabling) {
                try {
                    visibilityEffects.hideTodos(fresh.id)
                } catch (e: CancellationException) { throw e } catch (e: Exception) { Log.w("CalWidget", "撤销待办提醒失败", e) }
            }
            try {
                todoListEffects.onListsChanged(fresh.id, requestInitialSync = requestInitial)
            } catch (e: CancellationException) { throw e } catch (e: Exception) { Log.w("CalWidget", "刷新清单关联挂件与提醒失败", e) }
            refreshNow()
        }
    }

    fun cancelCompatibility() {
        clearPrivateConfirmations()
        _status.update { it.copy(confirmingDisable = null, confirmingEnable = null) }
    }
}
