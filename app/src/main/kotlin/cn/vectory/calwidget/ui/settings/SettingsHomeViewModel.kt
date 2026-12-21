package cn.vectory.calwidget.ui.settings

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import cn.vectory.calwidget.core.model.Account
import cn.vectory.calwidget.core.model.AppSettings
import cn.vectory.calwidget.core.model.Calendar
import cn.vectory.calwidget.core.model.TodoListPolicy
import cn.vectory.calwidget.core.storage.AddressBookRepository
import cn.vectory.calwidget.core.storage.CalendarRepository
import cn.vectory.calwidget.core.storage.SqlDatabase
import cn.vectory.calwidget.core.sync.SyncCoordinator
import cn.vectory.calwidget.data.credential.CredentialStore
import cn.vectory.calwidget.data.settings.SettingsRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import javax.inject.Named
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.stateIn

/** 设置首页状态：账户状态摘要与同步问题提示（不暴露服务器明文地址）。 */
data class SettingsHomeUiState(
    val hasAccount: Boolean = false,
    val calendarCount: Int = 0,
    val availableLists: Int = 0,
    val frozenLists: Int = 0,
    val visibleBooks: Int = 0,
    val totalBooks: Int = 0,
    val todosEnabled: Boolean = false,
    val contactsEnabled: Boolean = false,
    val systemContacts: Boolean = false,
    val pendingCreate: Boolean = false,
    val lastSyncAtMs: Long? = null,
    val syncHadProblems: Boolean = false,
) {
    val accountSummary: String
        get() = when {
            !hasAccount -> "未配置"
            syncHadProblems -> "已配置 · 同步异常"
            lastSyncAtMs != null -> "已同步"
            else -> "已配置"
        }
    val needsReview: Boolean get() = hasAccount && (frozenLists > 0 || pendingCreate)
    val todoSummary: String
        get() = when {
            !hasAccount -> "清单管理、默认值与提醒"
            needsReview -> listOfNotNull(
                "新建结果待核对".takeIf { pendingCreate },
                "${frozenLists} 个清单暂停写入".takeIf { frozenLists > 0 },
            ).joinToString(" · ")
            !todosEnabled -> "同步已关闭 · 清单管理与新建默认值"
            availableLists == 0 -> "暂无可用清单，前往新建或启用"
            else -> "${availableLists} 个可用清单 · 默认值与提醒"
        }
    val contactSummary: String
        get() = when {
            !hasAccount -> "姓名显示、排序与地址簿管理"
            systemContacts -> "已开启同步到系统通讯录 · ${totalBooks} 个地址簿"
            !contactsEnabled -> "同步已关闭 · 姓名显示与排序"
            totalBooks == 0 -> "尚未发现地址簿"
            else -> "显示 ${visibleBooks} 个地址簿，共 ${totalBooks} 个"
        }
    val calendarSummary: String get() = if (calendarCount == 0) "尚未发现日历" else "$calendarCount 个日历"
}

internal fun categorySummary(
    hasAccount: Boolean,
    settings: AppSettings,
    rows: List<Calendar>,
    visibleBooks: Int,
    totalBooks: Int,
): SettingsHomeUiState = SettingsHomeUiState(
    hasAccount = hasAccount,
    calendarCount = rows.count(::showInCalendarManagement),
    availableLists = TodoListPolicy.candidates(settings, Account.SINGLE_ACCOUNT_ID, rows).size,
    frozenLists = rows.count { it.remoteMissing },
    pendingCreate = settings.pendingTodoListCreate != null,
    todosEnabled = settings.todosServerSyncEnabled,
    contactsEnabled = settings.contactsServerSyncEnabled,
    systemContacts = settings.effectiveContactsSystemSyncEnabled,
    visibleBooks = visibleBooks,
    totalBooks = totalBooks,
)

@HiltViewModel
class SettingsHomeViewModel @Inject constructor(
    private val credentialStore: CredentialStore,
    settingsRepository: SettingsRepository,
    coordinator: SyncCoordinator,
    @Named("settingsIo") ioDispatcher: CoroutineDispatcher,
    db: SqlDatabase,
    private val calendarRepository: CalendarRepository,
) : ViewModel() {

    private val books = AddressBookRepository(db)

    // 设置页可见时读取最新摘要。回到页面、偏好改变或同步完成都会重新查询本地集合。
    val ui: StateFlow<SettingsHomeUiState> = combine(
        settingsRepository.settings,
        settingsRepository.syncDiagnostics,
        coordinator.state,
        coordinator.listRevision,
    ) { settings, diagnostics, _, _ ->
        val addressBooks = books.list()
        categorySummary(
            credentialStore.get() != null, settings, calendarRepository.list(),
            addressBooks.count { it.isVisible }, addressBooks.size,
        ).copy(lastSyncAtMs = diagnostics.successMs, syncHadProblems = diagnostics.hasProblems)
    }.flowOn(ioDispatcher).stateIn(viewModelScope, SharingStarted.WhileSubscribed(), SettingsHomeUiState())
}
