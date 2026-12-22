package cn.vectory.calwidget.ui.settings

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import cn.vectory.calwidget.core.model.AppSettings
import cn.vectory.calwidget.core.model.ContactNameOrder
import cn.vectory.calwidget.core.model.ContactSort
import cn.vectory.calwidget.core.storage.AddressBookRecord
import cn.vectory.calwidget.core.storage.AddressBookDisplayStore
import cn.vectory.calwidget.core.storage.AddressBookRepository
import cn.vectory.calwidget.core.storage.SqlDatabase
import cn.vectory.calwidget.core.sync.SyncCategory
import cn.vectory.calwidget.core.sync.SyncCoordinator
import cn.vectory.calwidget.core.sync.SyncRunState
import cn.vectory.calwidget.core.sync.SyncSource
import cn.vectory.calwidget.data.credential.CredentialStore
import cn.vectory.calwidget.data.settings.SettingsRepository
import cn.vectory.calwidget.syncadapter.ContactsSyncAdapterRuntime
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import javax.inject.Named
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** 通讯录设置页状态（契约 §6）：姓名显示顺序、排序方式、地址簿显隐与本地配色。 */
data class ContactSettingsState(
    val settings: AppSettings = AppSettings.DEFAULT,
    val books: List<AddressBookRecord> = emptyList(),
    val busy: Boolean = false,
    val message: String? = null,
) {
    /** 系统接管开启：通讯录由系统 SyncAdapter 独占同步，应用显示选项置灰并解释（DESIGN §14.6）。 */
    val systemTakenOver: Boolean get() = settings.effectiveContactsSystemSyncEnabled

    /** 状态摘要（DESIGN §14.6「状态摘要与前往同步设置」）。 */
    val summary: String
        get() {
            val server = if (settings.contactsServerSyncEnabled) "服务器同步已开启" else "服务器同步已关闭"
            val system = if (settings.effectiveContactsSystemSyncEnabled) "同步到系统已开启" else "同步到系统已关闭"
            val count = if (books.isEmpty()) "尚未发现地址簿" else "${books.size} 个地址簿"
            return "$server · $system · $count"
        }
}

/** 通讯录设置页动作（契约 §6）。显隐与本地配色只影响应用展示，不改变同步授权、系统联系人同步或远端内容。 */
interface ContactSettingsActions {
    val state: StateFlow<ContactSettingsState>

    fun refresh()

    /**
     * 重新发现服务器上的地址簿：走既有通讯录同步链。系统接管开启时经系统 SyncAdapter（请求器必须已安装才算受理，
     * 地址簿清单在那一轮系统同步实际结束后刷新）；未接管时直接跑一轮通讯录强制拉取。结果以 [ContactSettingsState.message] 反馈。
     */
    fun rediscover()

    fun setNameOrder(value: ContactNameOrder)
    fun setSort(value: ContactSort)
    fun setVisible(id: String, visible: Boolean)
    fun setReadonly(id: String, readonly: Boolean)
    fun setColor(id: String, color: String?)
    fun consumeMessage()
}

@HiltViewModel
class ContactSettingsViewModel @Inject constructor(
    private val db: SqlDatabase,
    private val settingsRepository: SettingsRepository,
    private val credentialStore: CredentialStore,
    private val syncCoordinator: SyncCoordinator,
    @Named("settingsIo") private val ioDispatcher: CoroutineDispatcher,
) : ViewModel(), ContactSettingsActions {
    private val addressBooks: AddressBookDisplayStore = AddressBookRepository(db)
    private val booksSource = AddressBookRepository(db)
    private val local = MutableStateFlow(ContactSettingsState(busy = true))

    /** 系统通讯录同步请求器（应用层安装）；单测可替换。 */
    internal var systemSyncRequester: () -> ((String) -> Unit)? = { ContactsSyncAdapterRuntime.syncRequester }

    /** 等系统 SyncAdapter 开始本轮同步的时限：超时视为系统尚未受理，不再空等，先刷新并如实提示。 */
    internal var systemSyncStartTimeoutMs: Long = SYSTEM_SYNC_START_TIMEOUT_MS

    override val state: StateFlow<ContactSettingsState> = combine(local, settingsRepository.settings) { s, settings ->
        s.copy(settings = settings)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), ContactSettingsState(busy = true))

    init {
        refresh()
    }

    override fun refresh() {
        viewModelScope.launch(ioDispatcher) {
            val books = try {
                booksSource.list()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                local.update { it.copy(message = "读取地址簿失败") }
                emptyList()
            }
            local.update { it.copy(books = books, busy = false) }
        }
    }

    override fun rediscover() {
        if (state.value.busy) return
        val settings = state.value.settings
        val credentials = credentialStore.get()
        val requester = systemSyncRequester()
        when {
            credentials == null -> local.update { it.copy(message = "尚未配置账户，请先在「账户」中登录") }
            !settings.contactsServerSyncEnabled -> local.update { it.copy(message = "请先在「同步」中开启通讯录服务器同步") }
            settings.effectiveContactsSystemSyncEnabled && requester == null ->
                local.update { it.copy(message = "系统通讯录同步尚未就绪，未能发起重新发现，请稍后重试") }
            else -> viewModelScope.launch {
                local.update { it.copy(busy = true) }
                try {
                    if (settings.effectiveContactsSystemSyncEnabled) {
                        // 系统接管开启时通讯录由系统 SyncAdapter 独占同步（主引擎会裁掉该类别），经桥接侧入口加急请求；
                        // 只有请求器确实受理（已安装且调用未抛异常）才提示，并等那一轮同步实际结束后再刷新清单
                        try {
                            checkNotNull(requester)(credentials.username)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            local.update { it.copy(message = "系统通讯录同步请求未被受理：${e.message ?: "未知错误"}") }
                            return@launch
                        }
                        val started = awaitSystemSyncCompletion()
                        local.update {
                            it.copy(
                                message = if (started) {
                                    "已请求系统通讯录同步，地址簿清单已按最新结果刷新"
                                } else {
                                    "已请求系统通讯录同步，但系统尚未开始同步；地址簿清单将在同步完成后更新"
                                },
                            )
                        }
                    } else {
                        val report = withContext(ioDispatcher) {
                            syncCoordinator.syncNow(
                                credentials = credentials.toCalDav(),
                                forceFullPull = true,
                                source = SyncSource.MANUAL,
                                categories = setOf(SyncCategory.CONTACTS),
                            )
                        }
                        val issue = report.categoryResults[SyncCategory.CONTACTS]?.issues?.firstOrNull()
                            ?: report.issues.firstOrNull()
                        val count = try {
                            booksSource.list().size
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            state.value.books.size
                        }
                        local.update {
                            it.copy(
                                message = if (issue != null) {
                                    "重新发现完成，但存在问题：${issue.message}"
                                } else {
                                    "已重新发现 $count 个地址簿"
                                },
                            )
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    local.update { it.copy(message = "重新发现失败：${e.message ?: "未知错误"}") }
                } finally {
                    refresh()
                    local.update { it.copy(busy = false) }
                }
            }
        }
    }

    /**
     * 等系统 SyncAdapter 这一轮跑完：协调器已不在空闲就直接等它回到空闲；否则先等它进入同步中（超过 [systemSyncStartTimeoutMs]
     * 视为系统尚未开始，返回 false），再等它回到空闲。
     */
    private suspend fun awaitSystemSyncCompletion(): Boolean {
        if (syncCoordinator.isRunning) {
            syncCoordinator.state.first { it == SyncRunState.IDLE }
            return true
        }
        val started = withTimeoutOrNull(systemSyncStartTimeoutMs) { syncCoordinator.state.first { it != SyncRunState.IDLE } } != null
        if (!started) return false
        syncCoordinator.state.first { it == SyncRunState.IDLE }
        return true
    }

    override fun setNameOrder(value: ContactNameOrder) = updateSettings { it.copy(contactNameOrder = value) }

    override fun setSort(value: ContactSort) = updateSettings { it.copy(contactSort = value) }

    override fun setVisible(id: String, visible: Boolean) {
        updateBook("保存失败") { addressBooks.updateVisibility(id, visible) }
    }

    override fun setReadonly(id: String, readonly: Boolean) {
        updateBook("保存失败", displayOnly = false) { booksSource.updateLocalReadonly(id, readonly); null }
    }

    override fun setColor(id: String, color: String?) {
        updateBook("保存失败") { addressBooks.updateLocalColor(id, color) }
    }

    override fun consumeMessage() {
        local.update { it.copy(message = null) }
    }

    private fun updateSettings(transform: (AppSettings) -> AppSettings) {
        viewModelScope.launch {
            settingsRepository.updateReporting(onError = { msg -> local.update { it.copy(message = msg) } }) {
                if (it.effectiveContactsSystemSyncEnabled) it else transform(it)
            }
        }
    }

    private fun updateBook(error: String, displayOnly: Boolean = true, block: () -> AddressBookRecord?) {
        viewModelScope.launch(ioDispatcher) {
            try {
                if (displayOnly && settingsRepository.current().effectiveContactsSystemSyncEnabled) return@launch
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                local.update { it.copy(message = error) }
            }
            refresh()
        }
    }

    private companion object {
        /** 系统 SyncAdapter 由系统调度，通常在加急请求后数秒内开始；给 15 秒。 */
        const val SYSTEM_SYNC_START_TIMEOUT_MS = 15_000L
    }
}
