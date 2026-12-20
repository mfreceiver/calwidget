package cn.vectory.calwidget.ui.settings

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import cn.vectory.calwidget.core.model.AppSettings
import cn.vectory.calwidget.core.storage.ContactOutboxRepository
import cn.vectory.calwidget.core.storage.EventRepository
import cn.vectory.calwidget.core.storage.OutboxRepository
import cn.vectory.calwidget.core.storage.SqlDatabase
import cn.vectory.calwidget.core.storage.TodoOutboxRepository
import cn.vectory.calwidget.core.sync.SyncCoordinator
import cn.vectory.calwidget.core.sync.SyncRunState
import cn.vectory.calwidget.core.sync.SyncSource
import cn.vectory.calwidget.data.credential.CredentialStore
import cn.vectory.calwidget.data.settings.SettingsRepository
import cn.vectory.calwidget.data.settings.SyncDiagnostics
import cn.vectory.calwidget.di.AppGraph
import cn.vectory.calwidget.syncadapter.ContactsSystemSyncStatus
import cn.vectory.calwidget.syncadapter.SyncToggleCoordinator
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class SyncUiState(
    val hasAccount: Boolean = false,
    val settings: AppSettings = AppSettings.DEFAULT,
    val contactsSystemStatus: ContactsSystemSyncStatus? = null,
    val diagnostics: SyncDiagnostics = SyncDiagnostics(),
    val eventPendingCount: Int = 0,
    val todoPendingCount: Int = 0,
    val contactPendingCount: Int = 0,
    val conflictCount: Int = 0,
    val firstConflictId: String? = null,
    val todoConflictCount: Int = 0,
    val contactConflictCount: Int = 0,
    val contactSystemConflictCount: Int = 0,
    val runState: SyncRunState = SyncRunState.IDLE,
    val readFailed: Boolean = false,
) {
    val isSyncing: Boolean get() = runState != SyncRunState.IDLE
    val pendingCount: Int get() = eventPendingCount + todoPendingCount + contactPendingCount
    val totalConflictCount: Int get() = conflictCount + todoConflictCount + contactConflictCount
}

@HiltViewModel
class SyncSettingsViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    private val credentialStore: CredentialStore,
    private val settingsRepository: SettingsRepository,
    private val outboxRepository: OutboxRepository,
    private val eventRepository: EventRepository,
    private val db: SqlDatabase,
    syncCoordinator: SyncCoordinator,
) : ViewModel() {
    private val toggleCoordinator = SyncToggleCoordinator(context)
    private val local = MutableStateFlow(SyncUiState())
    val ui = combine(
        local,
        settingsRepository.settings,
        settingsRepository.syncDiagnostics,
        syncCoordinator.state,
        toggleCoordinator.status,
    ) { state, settings, diagnostics, runState, contactsStatus ->
        state.copy(
            settings = settings,
            diagnostics = diagnostics,
            runState = runState,
            contactsSystemStatus = contactsStatus,
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), SyncUiState())

    init {
        viewModelScope.launch {
            syncCoordinator.state.collect { if (it == SyncRunState.IDLE) refresh() }
        }
    }

    /** 在主线程 Looper 上注册系统同步状态监听；返回句柄供 [unregisterSyncStatusObserver] 注销。 */
    fun registerSyncStatusObserver(): Any? = toggleCoordinator.registerObserver { refresh() }

    fun unregisterSyncStatusObserver(handle: Any?) {
        toggleCoordinator.unregisterObserver(handle)
    }

    fun refresh() {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val conflicts = eventRepository.listRecoveryItems()
                val eventPending = outboxRepository.listAll().size
                val todoPending = TodoOutboxRepository(db).listAll().size
                val contactPending = ContactOutboxRepository(db).listAll().size
                val todoConflicts = queryCount(
                    "SELECT COUNT(*) FROM todos WHERE deleted_at_ms IS NULL AND sync_status IN ('CONFLICT', 'ERROR')",
                )
                val contactConflicts = queryCount(
                    "SELECT COUNT(*) FROM contacts WHERE deleted_at_ms IS NULL AND (sync_status IN ('CONFLICT', 'ERROR') OR system_conflict_snapshot_json IS NOT NULL)",
                )
                val contactSystemConflicts = queryCount(
                    "SELECT COUNT(*) FROM contacts WHERE deleted_at_ms IS NULL AND system_conflict_snapshot_json IS NOT NULL",
                )
                val currentSettings = settingsRepository.current()
                val creds = credentialStore.get()
                val accountName = creds?.username?.takeIf { it.isNotBlank() }
                val contactsStatus = toggleCoordinator.refresh(
                    serverSyncEnabled = currentSettings.contactsServerSyncEnabled,
                    systemSyncRequested = currentSettings.contactsSystemSyncEnabled,
                    expectedAccountName = accountName,
                )
                local.update {
                    it.copy(
                        hasAccount = creds != null,
                        contactsSystemStatus = contactsStatus,
                        eventPendingCount = eventPending,
                        todoPendingCount = todoPending,
                        contactPendingCount = contactPending,
                        conflictCount = conflicts.size,
                        firstConflictId = conflicts.firstOrNull()?.id,
                        todoConflictCount = todoConflicts,
                        contactConflictCount = contactConflicts,
                        contactSystemConflictCount = contactSystemConflicts,
                        readFailed = false,
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                local.update { it.copy(readFailed = true) }
            }
        }
    }

    fun updateSuiteSettings(transform: (AppSettings) -> AppSettings) {
        viewModelScope.launch {
            settingsRepository.update(transform)
            val updated = settingsRepository.current()
            reconcileContactsSystemSync(updated)
            refresh()
        }
    }

    fun setCalendarServerSync(enabled: Boolean) {
        updateSuiteSettings { it.copy(calendarServerSyncEnabled = enabled) }
    }

    fun setTodosServerSync(enabled: Boolean) {
        updateSuiteSettings { it.copy(todosServerSyncEnabled = enabled) }
    }

    fun setContactsServerSync(enabled: Boolean) {
        updateSuiteSettings {
            it.copy(
                contactsServerSyncEnabled = enabled,
                contactsSystemSyncEnabled = if (enabled) it.contactsSystemSyncEnabled else false,
            )
        }
    }

    fun setContactsSystemSync(enabled: Boolean) {
        updateSuiteSettings {
            it.copy(contactsSystemSyncEnabled = if (it.contactsServerSyncEnabled) enabled else false)
        }
    }

    private suspend fun reconcileContactsSystemSync(settings: AppSettings) {
        withContext(Dispatchers.IO) {
            val accountName = credentialStore.get()?.username?.takeIf { it.isNotBlank() }
            if (accountName != null) {
                if (settings.effectiveContactsSystemSyncEnabled) {
                    toggleCoordinator.ensureAccount(accountName)
                    toggleCoordinator.setContactsSystemSyncEnabled(accountName, true)
                } else {
                    toggleCoordinator.setContactsSystemSyncEnabled(accountName, false)
                }
            }
            toggleCoordinator.refresh(
                serverSyncEnabled = settings.contactsServerSyncEnabled,
                systemSyncRequested = settings.contactsSystemSyncEnabled,
                expectedAccountName = accountName,
            )
        }
    }

    fun syncNow(reset: Boolean) = AppGraph.requestSyncIfConfigured(SyncSource.MANUAL, reset)

    private fun queryCount(sql: String): Int =
        db.query(sql) { it.long(0).toInt() }.firstOrNull() ?: 0
}
