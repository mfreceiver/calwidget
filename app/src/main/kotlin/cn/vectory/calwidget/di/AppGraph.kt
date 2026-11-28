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
import kotlinx.coroutines.flow.first
import cn.vectory.calwidget.core.caldav.CalDavClient
import cn.vectory.calwidget.core.storage.CalendarRepository
import cn.vectory.calwidget.core.storage.EventRepository
import cn.vectory.calwidget.core.storage.OutboxRepository
import cn.vectory.calwidget.core.sync.SyncCoordinator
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
        context: Context,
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
        if (request.reset) settingsRepository.beginSyncReset()
        val diagnostics = settingsRepository.syncDiagnostics.first()
        val reset = request.reset || diagnostics.resetPending
        if (reset) calendars.clearSyncCursors(Account.SINGLE_ACCOUNT_ID)
        if (!online()) {
            // 后台来源离线时静默跳过且不记失败；手动同步需要明确反馈，重置保持待处理等联网后补做
            if (request.source == SyncSource.MANUAL && !reset) throw OfflineSync()
            return null
        }
        if (request.source != SyncSource.MANUAL && request.source != SyncSource.RESET && diagnostics.requiresCredentials) return null
        return if (reset) request.copy(reset = true, source = SyncSource.RESET) else request
    }

    suspend fun onSyncReport(request: SyncRequest, report: SyncReport) {
        val atMs = report.startedAtMs.takeIf { it > 0 } ?: System.currentTimeMillis()
        settingsRepository.recordSyncResult(atMs, request.source, report, request.reset)
        try {
            widgetRerender?.invoke()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // 已提交同步结果，挂件和提醒调度不改变该结果。
        }
    }

    suspend fun changeAccount(change: () -> Unit) {
        syncCoordinator.changeAccount {
            settingsRepository.clearSyncDiagnostics()
            change()
            foregroundPolicy.accountChanged()
        }
    }

    fun requestSyncIfConfigured(source: SyncSource = SyncSource.LOCAL_CHANGE, reset: Boolean = false) {
        scope.launch {
            val credentials = try {
                credentialStore.get()?.toCalDav()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            } ?: return@launch
            syncCoordinator.requestSync(credentials, source = if (reset) SyncSource.RESET else source, reset = reset)
        }
    }
}

/** 离线时的手动同步：经 SyncCoordinator 映射为可重试的「网络中断」诊断。 */
private class OfflineSync : IOException()
