package cn.vectory.calwidget.ui.settings

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import cn.vectory.calwidget.core.storage.EventRepository
import cn.vectory.calwidget.core.storage.OutboxRepository
import cn.vectory.calwidget.core.sync.SyncCoordinator
import cn.vectory.calwidget.core.sync.SyncRunState
import cn.vectory.calwidget.core.sync.SyncSource
import cn.vectory.calwidget.data.credential.CredentialStore
import cn.vectory.calwidget.data.settings.SettingsRepository
import cn.vectory.calwidget.data.settings.SyncDiagnostics
import cn.vectory.calwidget.di.AppGraph
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class SyncUiState(
    val hasAccount: Boolean = false,
    val diagnostics: SyncDiagnostics = SyncDiagnostics(),
    val pendingCount: Int = 0,
    val conflictCount: Int = 0,
    val firstConflictId: String? = null,
    val runState: SyncRunState = SyncRunState.IDLE,
    val readFailed: Boolean = false,
) {
    val isSyncing: Boolean get() = runState != SyncRunState.IDLE
}

@HiltViewModel
class SyncSettingsViewModel @Inject constructor(
    private val credentialStore: CredentialStore,
    settingsRepository: SettingsRepository,
    private val outboxRepository: OutboxRepository,
    private val eventRepository: EventRepository,
    syncCoordinator: SyncCoordinator,
) : ViewModel() {
    private val local = MutableStateFlow(SyncUiState())
    val ui = combine(local, settingsRepository.syncDiagnostics, syncCoordinator.state) { state, diagnostics, runState ->
        state.copy(diagnostics = diagnostics, runState = runState)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), SyncUiState())

    init {
        viewModelScope.launch {
            syncCoordinator.state.collect { if (it == SyncRunState.IDLE) refresh() }
        }
    }

    fun refresh() {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val conflicts = eventRepository.listRecoveryItems()
                local.value = SyncUiState(
                    hasAccount = credentialStore.isAvailable,
                    pendingCount = outboxRepository.listAll().size,
                    conflictCount = conflicts.size,
                    firstConflictId = conflicts.firstOrNull()?.id,
                )
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                local.update { it.copy(readFailed = true) }
            }
        }
    }

    fun syncNow(reset: Boolean) = AppGraph.requestSyncIfConfigured(SyncSource.MANUAL, reset)
}
