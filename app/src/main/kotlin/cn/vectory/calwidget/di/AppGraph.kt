package cn.vectory.calwidget.di

import android.annotation.SuppressLint
import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.SystemClock
import cn.vectory.calwidget.core.model.Account
import cn.vectory.calwidget.core.sync.SyncRequest
import cn.vectory.calwidget.core.sync.SyncRunState
import cn.vectory.calwidget.core.sync.SyncSource
import cn.vectory.calwidget.data.sync.ForegroundSyncPolicy
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import cn.vectory.calwidget.core.caldav.CalDavClient
import cn.vectory.calwidget.core.ical.VTodoEditor
import cn.vectory.calwidget.core.storage.CalendarRepository
import cn.vectory.calwidget.core.storage.EventRepository
import cn.vectory.calwidget.core.storage.FiredReminderRepository
import cn.vectory.calwidget.core.storage.SeriesRepository
import cn.vectory.calwidget.core.storage.SnoozeRepository
import cn.vectory.calwidget.core.storage.OutboxRepository
import cn.vectory.calwidget.core.storage.TodoRepository
import cn.vectory.calwidget.core.sync.SyncCoordinator
import cn.vectory.calwidget.core.sync.SyncCategory
import cn.vectory.calwidget.core.sync.SyncReport
import cn.vectory.calwidget.data.credential.CredentialStore
import cn.vectory.calwidget.data.settings.SettingsRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.io.IOException

/**
 * 非 Hilt 入口（WorkManager Worker、BroadcastReceiver、AppWidgetProvider / RemoteViewsService）使用的
 * 只读依赖图。由 [cn.vectory.calwidget.CalWidgetApplication] 在 onCreate 中用 Hilt 提供的单例填充，
 * 以避免引入 `androidx.hilt:hilt-work` 等白名单外依赖。
 */
@SuppressLint("StaticFieldLeak") // 仅持有 applicationContext 级别的单例（Application 生命周期），由 Application.onCreate 安装
object AppGraph {
    lateinit var credentialStore: CredentialStore; private set
    lateinit var settingsRepository: SettingsRepository; private set
    lateinit var syncCoordinator: SyncCoordinator; private set
    lateinit var events: EventRepository; private set
    lateinit var series: SeriesRepository; private set
    lateinit var snoozes: SnoozeRepository; private set
    lateinit var fired: FiredReminderRepository; private set
    lateinit var calendars: CalendarRepository; private set
    lateinit var outbox: OutboxRepository; private set
    lateinit var calDavClient: CalDavClient; private set
    lateinit var todos: TodoRepository; private set
    lateinit var todoEditor: VTodoEditor; private set

    fun installTodos(todos: TodoRepository, todoEditor: VTodoEditor) {
        this.todos = todos
        this.todoEditor = todoEditor
    }

    internal data class ReminderDeps(
        val series: SeriesRepository,
        val snoozes: SnoozeRepository,
        val fired: FiredReminderRepository,
        val calendars: CalendarRepository,
        val todos: TodoRepository?,
        val todoEditor: VTodoEditor?,
    )

    internal fun reminderDeps(): ReminderDeps = ReminderDeps(
        series = series,
        snoozes = snoozes,
        fired = fired,
        calendars = calendars,
        todos = if (::todos.isInitialized) todos else null,
        todoEditor = if (::todoEditor.isInitialized) todoEditor else null,
    )

    internal fun noticeOwnerCalendarId(eventId: String?, todoId: String?): String? = when {
        todoId != null -> if (::todos.isInitialized) todos.get(todoId)?.calendarId else null
        eventId != null -> events.get(eventId)?.calendarId
        else -> null
    }

    private val _clockChanges = MutableStateFlow(0L)
    val clockChanges = _clockChanges.asStateFlow()

    fun onClockChanged() {
        _clockChanges.update { it + 1 }
    }

    @Volatile
    var widgetRerender: (() -> Unit)? = null


    /** 通讯录系统接管开启时，手动 / 重置同步由组合根注册的系统 SyncAdapter 加急请求补齐（参数为账户名；未注册时不请求）。 */
    @Volatile
    var contactsSystemSyncRequester: ((String) -> Unit)? = null
        private set

    /** 「清除账户」后由组合根执行的收尾（参数为被清除账户的用户名）：移除接管通讯录时建立的本应用系统账户及其本地镜像副本。 */
    @Volatile
    var accountClearedHook: ((String?) -> Unit)? = null
        private set

    /** 由组合根一次性注册运行期回调：本地变更后的统一回传（挂件重绘 + 提醒链重算）与通讯录系统 SyncAdapter 的手动加急请求。 */
    private var refreshHourly: (suspend () -> Unit)? = null

    fun installHooks(
        rerender: () -> Unit,
        contactsSystemSyncRequester: (String) -> Unit,
        accountCleared: (String?) -> Unit,
        hourlyRefresh: (suspend () -> Unit)? = null,
    ) {
        refreshHourly = hourlyRefresh
        widgetRerender = rerender
        this.contactsSystemSyncRequester = contactsSystemSyncRequester
        accountClearedHook = accountCleared
    }

    fun install(
        context: Context,
        credentialStore: CredentialStore,
        settingsRepository: SettingsRepository,
        syncCoordinator: SyncCoordinator,
        events: EventRepository,
        series: SeriesRepository,
        snoozes: SnoozeRepository,
        fired: FiredReminderRepository,
        calendars: CalendarRepository,
        outbox: OutboxRepository,
        calDavClient: CalDavClient,
        todos: TodoRepository? = null,
        todoEditor: VTodoEditor? = null,
    ) {
        this.credentialStore = credentialStore
        this.settingsRepository = settingsRepository
        this.syncCoordinator = syncCoordinator
        this.events = events
        this.series = series
        this.snoozes = snoozes
        this.fired = fired
        this.calendars = calendars
        this.outbox = outbox
        this.calDavClient = calDavClient
        if (todos != null && todoEditor != null) {
            installTodos(todos, todoEditor)
        }
        connectivity = context.getSystemService(ConnectivityManager::class.java)
        connectivity.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
            override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
                if (capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) && foreground) checkForeground()
            }
        })
        scope.launch {
            syncCoordinator.state.collect { state ->
                if (state == SyncRunState.IDLE && foreground && online()) checkForeground(onlyPendingReset = true)
            }
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val foregroundPolicy = ForegroundSyncPolicy(System::currentTimeMillis, SystemClock::elapsedRealtime)
    private lateinit var connectivity: ConnectivityManager
    @Volatile private var foreground = false

    private fun online(): Boolean =
        connectivity.getNetworkCapabilities(connectivity.activeNetwork)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true

    fun setForeground(active: Boolean) {
        foreground = active
        if (active) checkForeground()
    }

    private fun checkForeground(onlyPendingReset: Boolean = false) {
        scope.launch {
            try {
                val credentials = credentialStore.get()?.toCalDav() ?: return@launch
                val diagnostics = settingsRepository.syncDiagnostics.first()
                if (onlyPendingReset && (!diagnostics.resetPending || diagnostics.attemptMs != null)) return@launch
                if (foreground && foregroundPolicy.shouldSync(true, online(), syncCoordinator.isRunning, diagnostics)) {
                    syncCoordinator.requestSync(credentials, source = SyncSource.FOREGROUND, onlyIfIdle = true)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // 无法读取账户或上次结果时，下次前台通知可重新检查。
            }
        }
    }

    suspend fun prepareSync(request: SyncRequest): SyncRequest? {
        if (credentialStore.get()?.toCalDav() != request.credentials) return null
        val diagnostics = settingsRepository.syncDiagnostics.first()
        if (request.source != SyncSource.MANUAL && request.source != SyncSource.RESET && diagnostics.requiresCredentials) return null
        // 按套件开关裁剪类别：关闭「本应用 ↔ 服务器」的类别既不推送也不拉取（全部关闭时不开启新的重置）；
        // 通讯录开启系统接管后由 ContactsSyncAdapterService 独占同步（摄入 + 桥接），主引擎不得绕过它推送或拉取
        val settings = settingsRepository.settings.first()
        // 全局类别开关快照（与本次请求包含哪些类别无关）：既用于裁剪本次请求，也作为引擎推导未分类集合默认通道的依据
        val suiteCategories = buildSet {
            if (settings.calendarServerSyncEnabled) add(SyncCategory.EVENTS)
            if (settings.todosServerSyncEnabled) add(SyncCategory.TODOS)
            if (settings.contactsServerSyncEnabled && !settings.effectiveContactsSystemSyncEnabled) add(SyncCategory.CONTACTS)
        }
        val categories = request.categories.filterTo(mutableSetOf()) { it in suiteCategories }
        if (categories.isEmpty()) return null
        if (request.reset) settingsRepository.beginSyncReset()
        val reset = request.reset || diagnostics.resetPending
        if (reset) calendars.clearSyncCursors(Account.SINGLE_ACCOUNT_ID)
        if (!online()) {
            // 后台来源离线时静默跳过且不记失败；手动同步需要明确反馈，重置保持待处理等联网后补做
            if (request.source == SyncSource.MANUAL && !reset) throw OfflineSync()
            return null
        }
        // suiteCategories：全局类别开关快照，供引擎推导未分类集合的默认通道（与本次请求裁剪后的 categories 不同，
        // 单类别请求只缩小本轮同步范围，不得改写集合分类）。
        return if (reset) {
            request.copy(categories = categories, suiteCategories = suiteCategories, reset = true, source = SyncSource.RESET)
        } else {
            request.copy(categories = categories, suiteCategories = suiteCategories)
        }
    }

    suspend fun onSyncReport(request: SyncRequest, report: SyncReport) {
        OperationTrace.sync(request.source, request.categories, report)
        val atMs = report.startedAtMs.takeIf { it > 0 } ?: System.currentTimeMillis()
        settingsRepository.recordSyncResult(atMs, request.source, report, request.reset)
        try {
            if (request.source != SyncSource.HOURLY || refreshHourly == null) widgetRerender?.invoke()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // 已提交同步结果，挂件和提醒调度不改变该结果。
        }
    }

    /** 等协调锁释放再等待桌面与闹钟更新，避免 Worker 提前退出。 */
    suspend fun syncHourly(credentials: cn.vectory.calwidget.core.caldav.CalDavCredentials): SyncReport {
        val report = syncCoordinator.syncNow(credentials, source = SyncSource.HOURLY)
        refreshHourly?.invoke()
        return report
    }

    suspend fun changeAccount(change: suspend () -> Unit) {
        syncCoordinator.changeAccount {
            settingsRepository.clearSyncDiagnostics()
            change()
            foregroundPolicy.accountChanged()
        }
        // 账户保存 / 清除后挂件必须立刻重投影：清除后没有凭据就不会有同步报告来触发重绘，
        // 挂件会一直停在旧列表（模拟器复现：清除账户后仍显示 11 条日程）
        widgetRerender?.invoke()
    }

    /**
     * 「清除账户」：与 [changeAccount] 同一排他通道内执行 [clear]，随后在排他区内回调组合根收尾
     * （接管通讯录时建立的本应用系统账户及本地镜像副本随之移除，绝不触碰服务器数据）。
     * 排他区内没有同步在跑，系统账户不会被运行中的 SyncAdapter 使用。
     * @param clearedUsername 被清除账户的用户名（由调用方在清除凭据前读出；无凭据时传 null）。
     */
    suspend fun clearAccount(clearedUsername: String?, clear: () -> Unit) {
        syncCoordinator.changeAccount {
            settingsRepository.clearSyncDiagnostics()
            clear()
            foregroundPolicy.accountChanged()
            accountClearedHook?.invoke(clearedUsername)
        }
        widgetRerender?.invoke()
    }

    /**
     * @param systemContacts 额外请求一次通讯录系统 SyncAdapter 加急同步：通讯录开启系统接管后由系统 SyncAdapter 独占同步，
     * 主引擎的请求会被裁掉通讯录类别；账户配置 / 类别新开启等「需要立刻看到数据」的时机须显式补上。
     */
    fun requestSyncIfConfigured(source: SyncSource = SyncSource.LOCAL_CHANGE, reset: Boolean = false, systemContacts: Boolean = false) {
        scope.launch {
            val credentials = try {
                credentialStore.get()?.toCalDav()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            } ?: return@launch
            syncCoordinator.requestSync(credentials, source = if (reset) SyncSource.RESET else source, reset = reset)
            // 手动与重置同步覆盖全部已启用类别：通讯录系统接管由系统 SyncAdapter 独占执行，需要单独加急请求
            if (source == SyncSource.MANUAL || reset || systemContacts) contactsSystemSyncRequester?.invoke(credentials.username)
        }
    }
}

/** 离线时的手动同步：经 SyncCoordinator 映射为可重试的「网络中断」诊断。 */
private class OfflineSync : IOException()
