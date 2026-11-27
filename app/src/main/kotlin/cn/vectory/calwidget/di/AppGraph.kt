package cn.vectory.calwidget.di

import android.annotation.SuppressLint
import cn.vectory.calwidget.core.caldav.CalDavClient
import cn.vectory.calwidget.core.storage.CalendarRepository
import cn.vectory.calwidget.core.storage.EventRepository
import cn.vectory.calwidget.core.storage.OutboxRepository
import cn.vectory.calwidget.core.sync.SyncCoordinator
import cn.vectory.calwidget.core.sync.SyncReport
import cn.vectory.calwidget.data.credential.CredentialStore
import cn.vectory.calwidget.data.settings.SettingsRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * 非 Hilt 入口（WorkManager Worker、BroadcastReceiver、Glance `ActionCallback`、AppWidgetProvider）使用的
 * 只读依赖图。由 [cn.vectory.calwidget.CalWidgetApplication] 在 onCreate 中用 Hilt 提供的单例填充，
 * 以避免引入 `androidx.hilt:hilt-work` 等白名单外依赖。
 */
@SuppressLint("StaticFieldLeak") // 仅持有 applicationContext 级别的单例（Application 生命周期），由 Application.onCreate 安装
object AppGraph {
    lateinit var credentialStore: CredentialStore; private set
    lateinit var settingsRepository: SettingsRepository; private set
    lateinit var syncCoordinator: SyncCoordinator; private set
    lateinit var events: EventRepository; private set
    lateinit var calendars: CalendarRepository; private set
    lateinit var outbox: OutboxRepository; private set
    lateinit var calDavClient: CalDavClient; private set

    @Volatile
    var widgetRerender: (() -> Unit)? = null

    fun install(
        credentialStore: CredentialStore,
        settingsRepository: SettingsRepository,
        syncCoordinator: SyncCoordinator,
        events: EventRepository,
        calendars: CalendarRepository,
        outbox: OutboxRepository,
        calDavClient: CalDavClient,
    ) {
        this.credentialStore = credentialStore
        this.settingsRepository = settingsRepository
        this.syncCoordinator = syncCoordinator
        this.events = events
        this.calendars = calendars
        this.outbox = outbox
        this.calDavClient = calDavClient
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /** 每轮同步结束后统一记录结果并刷新挂件 / 提醒链（HourlySyncWorker 与前台触发共用）。 */
    fun onSyncReport(report: SyncReport) {
        scope.launch {
            runCatching { settingsRepository.recordSyncResult(System.currentTimeMillis(), report.hasProblems) }
            widgetRerender?.invoke()
        }
    }

    /** 有账户才触发同步（本地增删改后调用）。 */
    fun requestSyncIfConfigured() {
        val creds = credentialStore.get()?.toCalDav() ?: return
        syncCoordinator.requestSync(creds)
    }

    /** 有账户才触发全量重同步。 */
    fun requestFullResyncIfConfigured() {
        val creds = credentialStore.get()?.toCalDav() ?: return
        syncCoordinator.requestSync(creds, forceFullPull = true)
    }
}
