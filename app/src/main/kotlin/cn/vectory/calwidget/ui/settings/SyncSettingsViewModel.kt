package cn.vectory.calwidget.ui.settings

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import cn.vectory.calwidget.core.model.AppSettings
import cn.vectory.calwidget.core.storage.CalendarRepository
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
import cn.vectory.calwidget.core.storage.ContactRepository
import cn.vectory.calwidget.core.storage.SystemContactLinkRepository
import cn.vectory.calwidget.syncadapter.ContactsSystemSyncStatus
import cn.vectory.calwidget.syncadapter.SyncToggleCoordinator
import cn.vectory.calwidget.syncadapter.ContactConflictChoice
import cn.vectory.calwidget.ui.contacts.ContactConflictItem
import cn.vectory.calwidget.ui.contacts.ContactConflictUseCase
import cn.vectory.calwidget.ui.contacts.loadContactConflictItems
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
    /** 待人工消解的联系人冲突条目（服务器分叉 + 系统分叉）。 */
    val contactConflictItems: List<ContactConflictItem> = emptyList(),
    val resolvingConflictId: String? = null,
    /** 冲突消解结果提示（Snackbar 展示一次后由 [SyncSettingsViewModel.consumeMessage] 清空）。 */
    val message: String? = null,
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
    private val calendarRepository: CalendarRepository,
    private val db: SqlDatabase,
    syncCoordinator: SyncCoordinator,
) : ViewModel() {
    private val toggleCoordinator = SyncToggleCoordinator(context)
    private val conflictUseCase = ContactConflictUseCase(credentialStore, syncCoordinator)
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
                val contactConflictItems = loadContactConflictItems(ContactRepository(db), SystemContactLinkRepository(db))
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
                        contactConflictItems = contactConflictItems,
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

    /**
     * 人工消解一条联系人冲突（冲突中心入口）。成功后触发一次通讯录同步把选择结果推送到服务器与系统通讯录。
     *
     * @param keepLocal `true` 保留本地版本（覆盖服务器），`false` 采用服务器 / 系统联系人版本
     */
    fun resolveContactConflict(contactId: String, keepLocal: Boolean) {
        if (uiValue().resolvingConflictId != null) return
        local.update { it.copy(resolvingConflictId = contactId) }
        viewModelScope.launch {
            val failure = try {
                conflictUseCase.resolve(
                    contactId,
                    if (keepLocal) ContactConflictChoice.KEEP_LOCAL else ContactConflictChoice.KEEP_REMOTE,
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: IllegalStateException) {
                e.message ?: "消解失败"
            }
            local.update {
                it.copy(
                    resolvingConflictId = null,
                    message = failure ?: "已按所选版本消解冲突，将在下次同步时生效",
                )
            }
            refresh()
        }
    }

    private fun uiValue(): SyncUiState = local.value

    fun consumeMessage() {
        local.update { it.copy(message = null) }
    }

    fun updateSuiteSettings(transform: (AppSettings) -> AppSettings) {
        viewModelScope.launch {
            val before = settingsRepository.current()
            settingsRepository.update(transform)
            val updated = settingsRepository.current()
            reconcileContactsSystemSync(updated)
            // 「日历 ↔ 服务器」或「任务 ↔ 服务器」类别开关变化：此前已入库但尚未分类的集合按服务器宣告能力
            // 与当前启用的类别重算默认通道（独立待办集合 / 混合集合开待办；类别关闭则不默认开启对应通道），
            // 否则待办页会一直停在「未开启待办清单」，或「通道开、类别关」让同步引擎每轮全量重拉。
            if (updated.calendarServerSyncEnabled != before.calendarServerSyncEnabled ||
                updated.todosServerSyncEnabled != before.todosServerSyncEnabled
            ) {
                withContext(Dispatchers.IO) {
                    calendarRepository.applyDeclaredChannelDefaultsToUnclassified(
                        eventsEnabled = updated.calendarServerSyncEnabled,
                        todosEnabled = updated.todosServerSyncEnabled,
                    )
                }
            }
            // 任一「本应用 ↔ 服务器」类别从关闭变为开启：立即同步一次（与「立即同步」按钮同源，覆盖全部已启用类别），
            // 让新开启的数据无需等待下一次触发即可出现
            if (updated.newlyEnabledServerCategory(before)) syncNow(reset = false)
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
