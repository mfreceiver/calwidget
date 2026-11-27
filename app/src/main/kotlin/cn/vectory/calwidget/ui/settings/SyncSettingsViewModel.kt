package cn.vectory.calwidget.ui.settings

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import cn.vectory.calwidget.core.storage.EventRepository
import cn.vectory.calwidget.core.storage.OutboxRepository
import cn.vectory.calwidget.core.sync.SyncCoordinator
import cn.vectory.calwidget.core.sync.SyncReport
import cn.vectory.calwidget.data.credential.CredentialStore
import cn.vectory.calwidget.data.settings.SettingsRepository
import cn.vectory.calwidget.di.ApplicationScope
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.inject.Inject

/** 冲突事件的精简表示（同步页只展示数量与入口）。 */
data class ConflictBrief(val id: String, val summary: String)

data class SyncUiState(
    val hasAccount: Boolean = false,
    val lastSyncAtMs: Long? = null,
    val lastSyncHadProblems: Boolean = false,
    val pendingCount: Int = 0,
    val conflicts: List<ConflictBrief> = emptyList(),
    val isSyncing: Boolean = false,
    /** 本页最近一次手动同步的报告（由本页触发时才有）。 */
    val latestReport: SyncReport? = null,
    val message: String? = null,
) {
    val firstConflictId: String? get() = conflicts.firstOrNull()?.id
}

private data class LocalSyncState(
    val hasAccount: Boolean = false,
    val pendingCount: Int = 0,
    val conflicts: List<ConflictBrief> = emptyList(),
    /** 本页触发、尚未返回的同步（避免协调器加锁前的空档把进度条闪没）。 */
    val ownSyncInFlight: Boolean = false,
    val coordinatorRunning: Boolean = false,
    val latestReport: SyncReport? = null,
    val message: String? = null,
)

/**
 * 同步页（docs/REQUIREMENTS.md §7「同步与冲突」）：上次同步时间 / 待上传数 / 冲突入口 / 立即同步 / 全量重同步。
 *
 * 手动同步通过 [SyncCoordinator.syncNow] 在应用级作用域执行（页面退出不中断），完成后把结果写入
 * [SettingsRepository.recordSyncResult]（与 `AppGraph.onSyncReport` 的记录一致），以便拿到报告展示「最近一次同步」摘要；
 * `requestSync` 既不返回报告，页面也无法得知同步何时结束。
 */
@HiltViewModel
class SyncSettingsViewModel @Inject constructor(
    private val credentialStore: CredentialStore,
    private val settingsRepository: SettingsRepository,
    private val outboxRepository: OutboxRepository,
    private val eventRepository: EventRepository,
    private val syncCoordinator: SyncCoordinator,
    @ApplicationScope private val appScope: CoroutineScope,
) : ViewModel() {

    private val local = MutableStateFlow(LocalSyncState())

    val ui: StateFlow<SyncUiState> = combine(
        local,
        settingsRepository.lastSyncAtMs,
        settingsRepository.lastSyncHadProblems,
    ) { state, lastSyncAtMs, hadProblems ->
        SyncUiState(
            hasAccount = state.hasAccount,
            lastSyncAtMs = lastSyncAtMs,
            lastSyncHadProblems = hadProblems,
            pendingCount = state.pendingCount,
            conflicts = state.conflicts,
            isSyncing = state.ownSyncInFlight || state.coordinatorRunning,
            latestReport = state.latestReport,
            message = state.message,
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), SyncUiState())

    init {
        refresh()
        // 协调器没有运行状态流，轮询即可：运行结束（true → false）时刷新待上传 / 冲突计数。
        viewModelScope.launch {
            while (isActive) {
                val running = syncCoordinator.isRunning
                val wasRunning = local.value.coordinatorRunning
                local.update { it.copy(coordinatorRunning = running) }
                if (wasRunning && !running) refresh()
                delay(1_000)
            }
        }
    }

    fun refresh() {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val pending = outboxRepository.listAll().size
                val conflicts = eventRepository.listConflicts().map { ConflictBrief(it.id, it.summary) }
                val hasAccount = credentialStore.get() != null
                local.update { it.copy(hasAccount = hasAccount, pendingCount = pending, conflicts = conflicts) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                local.update { it.copy(message = "读取同步状态失败：${e.message ?: e.javaClass.simpleName}") }
            }
        }
    }

    /** 「立即同步」；[forceFullPull] = true 为「全量重同步」。 */
    fun syncNow(forceFullPull: Boolean) {
        if (local.value.ownSyncInFlight) return
        viewModelScope.launch {
            val stored = withContext(Dispatchers.IO) { credentialStore.get() }
            if (stored == null) {
                local.update { it.copy(hasAccount = false, message = "请先配置账户") }
                return@launch
            }
            local.update { it.copy(ownSyncInFlight = true) }
            appScope.launch {
                val report = try {
                    syncCoordinator.syncNow(stored.toCalDav(), forceFullPull)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    null
                }
                if (report != null) {
                    settingsRepository.recordSyncResult(System.currentTimeMillis(), report.hasProblems)
                }
                local.update { it.copy(ownSyncInFlight = false, latestReport = report) }
                refresh()
            }
        }
    }

    fun messageShown() {
        local.update { it.copy(message = null) }
    }
}
