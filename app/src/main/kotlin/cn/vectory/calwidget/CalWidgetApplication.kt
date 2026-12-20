package cn.vectory.calwidget

import android.app.Application
import cn.vectory.calwidget.core.caldav.CalDavClient
import cn.vectory.calwidget.core.caldav.CalDavCredentials
import cn.vectory.calwidget.core.ical.VTodoEditor
import cn.vectory.calwidget.core.model.Account
import cn.vectory.calwidget.core.storage.AccountRepository
import cn.vectory.calwidget.core.storage.AddressBookRepository
import cn.vectory.calwidget.core.storage.CalendarRepository
import cn.vectory.calwidget.core.storage.ContactOutboxRepository
import cn.vectory.calwidget.core.storage.ContactPendingSystemOpRepository
import cn.vectory.calwidget.core.storage.ContactRepository
import cn.vectory.calwidget.core.storage.EventRepository
import cn.vectory.calwidget.core.storage.FiredReminderRepository
import cn.vectory.calwidget.core.storage.SeriesRepository
import cn.vectory.calwidget.core.storage.SnoozeRepository
import cn.vectory.calwidget.core.storage.OutboxRepository
import cn.vectory.calwidget.core.storage.SqlDatabase
import cn.vectory.calwidget.core.storage.SystemContactLinkRepository
import cn.vectory.calwidget.core.storage.TodoRepository
import cn.vectory.calwidget.core.sync.ContactSyncEngine
import cn.vectory.calwidget.core.sync.SyncCoordinator
import cn.vectory.calwidget.data.credential.CredentialStore
import cn.vectory.calwidget.data.settings.SettingsRepository
import cn.vectory.calwidget.data.sync.SyncScheduler
import cn.vectory.calwidget.di.AppGraph
import cn.vectory.calwidget.di.SuiteMutationDispatcher
import cn.vectory.calwidget.reminder.ReminderScheduler
import cn.vectory.calwidget.syncadapter.AndroidContactsProviderStore
import cn.vectory.calwidget.syncadapter.ContactsAccountReconciler
import cn.vectory.calwidget.syncadapter.ContactsSyncAdapterRuntime
import cn.vectory.calwidget.syncadapter.ContactsSyncRunner
import cn.vectory.calwidget.syncadapter.MappedSyncStats
import cn.vectory.calwidget.syncadapter.SyncStatsMapper
import cn.vectory.calwidget.syncadapter.SyncToggleCoordinator
import cn.vectory.calwidget.syncadapter.SystemContactsBridge
import cn.vectory.calwidget.widget.WidgetUpdater
import dagger.hilt.android.HiltAndroidApp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import javax.inject.Inject

@HiltAndroidApp
class CalWidgetApplication : Application() {
    @Inject lateinit var credentialStore: CredentialStore
    @Inject lateinit var settingsRepository: SettingsRepository
    @Inject lateinit var syncCoordinator: SyncCoordinator
    @Inject lateinit var events: EventRepository
    @Inject lateinit var series: SeriesRepository
    @Inject lateinit var snoozes: SnoozeRepository
    @Inject lateinit var fired: FiredReminderRepository
    @Inject lateinit var calendars: CalendarRepository
    @Inject lateinit var outbox: OutboxRepository
    @Inject lateinit var calDavClient: CalDavClient
    @Inject lateinit var db: SqlDatabase
    @Inject lateinit var mutationDispatcher: SuiteMutationDispatcher

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private lateinit var syncToggleCoordinator: SyncToggleCoordinator
    private var syncStatusObserverHandle: Any? = null

    override fun onCreate() {
        super.onCreate()
        AppGraph.install(
            this, credentialStore, settingsRepository, syncCoordinator, events, series, snoozes, fired, calendars, outbox, calDavClient,
            todos = TodoRepository(db), todoEditor = VTodoEditor(),
        )
        syncToggleCoordinator = SyncToggleCoordinator(this)
        reconcileContactsSystemAccount()
        syncStatusObserverHandle = syncToggleCoordinator.registerObserver {
            reconcileContactsSystemAccount()
        }
        installContactsSyncRunner()
        SyncScheduler.ensurePeriodic(this)
        // 本地数据变化后的统一回传入口：挂件重绘 + 提醒链重算 + 定时重绘
        val rerender: () -> Unit = {
            WidgetUpdater.update(this)
            ReminderScheduler.rescheduleAll(this)
        }
        AppGraph.widgetRerender = rerender
        mutationDispatcher.onMutated = rerender
        ReminderScheduler.rescheduleAll(this)
    }

    /** 启动及系统同步状态变化时主动对账账户与开关；基于 AccountManager 持久化 `calw_gen` 判定重建/换绑并递增 `account_generation`（绝不生成远端删除）。 */
    private fun reconcileContactsSystemAccount() {
        appScope.launch {
            syncCoordinator.runExclusive {
                val settings = settingsRepository.settings.first()
                val creds = credentialStore.get()?.toCalDav()
                val current = syncToggleCoordinator.refresh(
                    serverSyncEnabled = settings.contactsServerSyncEnabled,
                    systemSyncRequested = settings.effectiveContactsSystemSyncEnabled,
                    expectedAccountName = creds?.username,
                )
                if (creds != null && settings.effectiveContactsSystemSyncEnabled && current.runtimePermissionGranted) {
                    if (reconcileAccountInstanceUnderLock(creds, ensureCreated = true)) {
                        syncToggleCoordinator.setContactsSystemSyncEnabled(creds.username, true)
                    }
                    syncToggleCoordinator.refresh(
                        serverSyncEnabled = settings.contactsServerSyncEnabled,
                        systemSyncRequested = settings.effectiveContactsSystemSyncEnabled,
                        expectedAccountName = creds.username,
                    )
                } else if (!settings.effectiveContactsSystemSyncEnabled) {
                    for (name in syncToggleCoordinator.listAccountNames()) {
                        syncToggleCoordinator.setContactsSystemSyncEnabled(name, false)
                    }
                    syncToggleCoordinator.refresh(
                        serverSyncEnabled = settings.contactsServerSyncEnabled,
                        systemSyncRequested = settings.effectiveContactsSystemSyncEnabled,
                        expectedAccountName = creds?.username,
                    )
                }
            }
        }
    }

    /**
     * 必须在 [syncCoordinator.runExclusive] 排他锁内调用：
     * 1. 全量移除与当前 [username] 不符的旧账户（禁止 `any` 短路）；
     * 2. 基于 `AccountManager` 持久化 `calw_gen` 核对当前账户实例代次，若为重建/换绑/失配则递增
     *    `accounts.account_generation` 并清理旧代次本地映射（绝不生成远端删除）。
     */
    private fun reconcileAccountInstanceUnderLock(creds: CalDavCredentials, ensureCreated: Boolean): Boolean {
        val username = creds.username
        val hadExactAccount = syncToggleCoordinator.hasAccount(username)
        val staleNames = syncToggleCoordinator.listAccountNames().filter { it != username }
        val removedStale = staleNames.count { syncToggleCoordinator.removeAccountIfPresent(it) } > 0
        val existsNow = hadExactAccount || (ensureCreated && syncToggleCoordinator.ensureAccount(username))
        if (!existsNow) return false
        val accounts = AccountRepository(db)
        val accountRow = accounts.get() ?: run {
            val now = System.currentTimeMillis()
            accounts.upsert(
                Account(
                    id = Account.SINGLE_ACCOUNT_ID,
                    serverUrl = creds.serverUrl,
                    username = creds.username,
                    displayName = creds.username,
                    principalUrl = null,
                    homeSetUrl = null,
                    createdAtMs = now,
                    updatedAtMs = now,
                ),
            )
        }
        val links = SystemContactLinkRepository(db)
        val pendingOps = ContactPendingSystemOpRepository(db)
        val currentGen = accountRow.accountGeneration
        val boundGen = syncToggleCoordinator.getAccountInstanceGeneration(username)
        val hasExistingMappings =
            links.listByGeneration(currentGen).isNotEmpty() ||
                pendingOps.listByGeneration(currentGen).isNotEmpty()
        val needsBump = ContactsAccountReconciler.shouldBumpGeneration(
            hadExactAccount = hadExactAccount,
            removedStaleAccount = removedStale,
            boundInstanceGeneration = boundGen,
            currentDbGeneration = currentGen,
            hasExistingMappings = hasExistingMappings,
        )
        val effectiveGen = if (needsBump) {
            val newGen = accounts.incrementAccountGeneration()
            pendingOps.deleteStaleGenerations(newGen)
            links.deleteStaleGenerations(newGen)
            newGen
        } else {
            currentGen
        }
        if (boundGen != effectiveGen) {
            if (!syncToggleCoordinator.setAccountInstanceGeneration(username, effectiveGen)) {
                return false
            }
        }
        return true
    }

    private fun installContactsSyncRunner() {
        ContactsSyncAdapterRuntime.runner = object : ContactsSyncRunner {
            override suspend fun performContactsSync(
                accountType: String,
                accountName: String,
                resolver: android.content.ContentResolver,
            ): MappedSyncStats {
                var resultStats = MappedSyncStats()
                syncCoordinator.runExclusive {
                    // P1-1：拿排他锁后复核设置、凭据与账户实例代次，避免重建后抢先拿锁用旧代次映射执行摄入
                    val settings = settingsRepository.settings.first()
                    if (!settings.effectiveContactsSystemSyncEnabled) return@runExclusive
                    val creds = credentialStore.get()?.toCalDav() ?: return@runExclusive
                    if (creds.username != accountName) return@runExclusive
                    if (!reconcileAccountInstanceUnderLock(creds, ensureCreated = false)) return@runExclusive
                    val accounts = AccountRepository(db)
                    val addressBooks = AddressBookRepository(db)
                    val contactOutbox = ContactOutboxRepository(db)
                    val contacts = ContactRepository(db, outbox = contactOutbox)
                    val links = SystemContactLinkRepository(db)
                    val pendingOps = ContactPendingSystemOpRepository(db)
                    val bridge = SystemContactsBridge(
                        db = db,
                        store = AndroidContactsProviderStore(resolver),
                        accounts = accounts,
                        addressBooks = addressBooks,
                        contacts = contacts,
                        outbox = contactOutbox,
                        links = links,
                        pendingOps = pendingOps,
                    )
                    // 阶段 0+1：恢复挂起操作并摄入系统变更
                    val intake = bridge.recoverAndIntake(accountType, accountName)
                    // 阶段 2+3：推送未阻塞 Outbox 并拉取远端 CardDAV
                    val remoteReport = ContactSyncEngine(
                        client = calDavClient,
                        db = db,
                        accounts = accounts,
                        addressBooks = addressBooks,
                        contacts = contacts,
                        outbox = contactOutbox,
                    ).sync(creds, blockedContactIds = intake.deferredPushIds)
                    // 阶段 4：将干净联系人镜像回系统 ContactsContract
                    val mirror = bridge.mirrorToSystem(accountType, accountName)
                    val mapped = SyncStatsMapper.mapIssues(remoteReport.issues)
                    resultStats = mapped.copy(
                        numConflictDetectedExceptions = mapped.numConflictDetectedExceptions + intake.conflicts + mirror.conflicts,
                    )
                }
                return resultStats
            }
        }
    }
}
