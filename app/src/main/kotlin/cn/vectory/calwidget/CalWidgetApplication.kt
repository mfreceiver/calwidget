package cn.vectory.calwidget

import android.content.Context
import cn.vectory.calwidget.di.CollectionVisibilityEffects
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent

import android.Manifest
import android.app.Application
import android.content.pm.PackageManager
import android.os.SystemClock
import android.util.Log
import androidx.core.content.ContextCompat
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
import cn.vectory.calwidget.core.sync.TodoListEffects
import cn.vectory.calwidget.core.sync.TodoListManager
import cn.vectory.calwidget.data.credential.CredentialStore
import cn.vectory.calwidget.data.settings.SettingsRepository
import cn.vectory.calwidget.data.settings.applyAppCompatNightModeOnce
import cn.vectory.calwidget.data.sync.SyncScheduler
import cn.vectory.calwidget.di.AppGraph
import cn.vectory.calwidget.di.SuiteMutationDispatcher
import kotlinx.coroutines.CancellationException
import cn.vectory.calwidget.reminder.ReminderScheduler
import cn.vectory.calwidget.syncadapter.AndroidContactsProviderStore
import cn.vectory.calwidget.R
import cn.vectory.calwidget.syncadapter.ContactConflictResolveResult
import cn.vectory.calwidget.syncadapter.ContactsAccountReconciler
import cn.vectory.calwidget.syncadapter.ContactsConflictResolver
import cn.vectory.calwidget.syncadapter.ContactsSyncAdapterRuntime
import cn.vectory.calwidget.syncadapter.ContactsSyncRunner
import cn.vectory.calwidget.syncadapter.MappedSyncStats
import cn.vectory.calwidget.syncadapter.SyncStatsMapper
import cn.vectory.calwidget.syncadapter.ContactsChangeGate
import cn.vectory.calwidget.syncadapter.SyncToggleCoordinator
import cn.vectory.calwidget.syncadapter.SystemContactsBridge
import cn.vectory.calwidget.widget.WidgetUpdater
import dagger.hilt.android.HiltAndroidApp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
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
    @Inject lateinit var todos: TodoRepository
    @Inject lateinit var todoEditor: VTodoEditor
    @Inject lateinit var mutationDispatcher: SuiteMutationDispatcher
    @Inject lateinit var todoListManager: TodoListManager
    @Inject lateinit var todoListEffects: TodoListEffects

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private lateinit var syncToggleCoordinator: SyncToggleCoordinator
    private var syncStatusObserverHandle: Any? = null

    override fun onCreate() {
        super.onCreate()
        // 主题模式须在任何 Activity 创建之前同步给 AppCompat（values-night 等资源），否则设置流首帧占位值与真实值
        // 交替会让 AppCompat 1.7.0 无限重建主界面。进程冷启动仅此一次阻塞读取设置（DataStore 文件极小）。
        applyAppCompatNightModeOnce(runBlocking { settingsRepository.current().themeMode })
        AppGraph.install(
            this, credentialStore, settingsRepository, syncCoordinator, events, series, snoozes, fired, calendars, outbox, calDavClient,
            todos = todos, todoEditor = todoEditor,
        )
        // 清单管理在协调器锁内登记的「清单已变化」通知统一在锁外送回套件（刷新挂件 / 提醒链 / 按需首拉）
        syncCoordinator.listEffects = todoListEffects
        syncToggleCoordinator = SyncToggleCoordinator(this)
        reconcileContactsSystemAccount()
        recoverPendingTodoListOperations()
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
        // 手动 / 重置同步时通讯录由系统 SyncAdapter 独占执行：接管开启则同步加急请求一次（系统调度之外给用户即时反馈）
        AppGraph.installHooks(rerender, ::requestContactsSystemSync, ::onAccountCleared) {
            WidgetUpdater.update(this).join()
            ReminderScheduler.rescheduleNow(this)
        }
        ContactsSyncAdapterRuntime.syncRequester = ::requestContactsSystemSync
        mutationDispatcher.onMutated = rerender
        ReminderScheduler.rescheduleAll(this)
    }

    /**
     * 启动时只读恢复清单创建和已确认删除的本地清理（docs/DESIGN.md §14.3、§14.8）：在协调器排他锁内核实服务器状态，
     * 发现已存在的集合则合并登记并清待决，缺席则留给用户按原路径重试；绝不发 MKCALENDAR / PROPPATCH / DELETE。
     * 恢复失败不影响启动（下次同步持锁时或用户再次打开清单面板会重试）。
     */
    private fun recoverPendingTodoListOperations() {
        appScope.launch {
            try {
                todoListManager.recoverPendingCreate()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // 启动恢复是尽力而为：结果不明时保持待决，由后续同步或用户操作收尾
                Log.w(TAG, "启动时恢复清单操作失败：${e.javaClass.simpleName}")
            }
        }
    }

    /** 接管开启时向系统 SyncAdapter 加急请求一次通讯录同步（摄入 + 桥接）；接管关闭时静默忽略。 */
    private fun requestContactsSystemSync(username: String) {
        appScope.launch {
            val settings = settingsRepository.settings.first()
            if (!settings.contactsServerSyncEnabled || !settings.effectiveContactsSystemSyncEnabled) return@launch
            // 账户刚保存 / 重新绑定（或本应用系统账户被移除）后，系统账户可能尚不存在：系统只为已存在的账户调度
            // SyncAdapter，须先建立账户并打开「可同步 / 自动同步 / 周期同步」再请求，否则这次加急请求会被静默忽略
            if (!syncToggleCoordinator.ensureAccount(username)) return@launch
            syncToggleCoordinator.setContactsSystemSyncEnabled(username, true)
            syncToggleCoordinator.refresh(
                serverSyncEnabled = true,
                systemSyncRequested = true,
                expectedAccountName = username,
            )
            syncToggleCoordinator.requestManualContactsSync(username)
        }
    }

    /**
     * 「清除账户」收尾：本应用账户类型下的系统账户及其镜像副本只服务于刚被清除的本地账户，继续保留会让系统联系人里
     * 留下永不再同步的副本（且换绑其他用户名前一直可见）。先停用其系统同步再移除账户（系统随之清掉同步状态与本地镜像行），
     * 绝不生成远端 DELETE，不影响服务器与其他账户的数据。
     */
    private fun onAccountCleared(clearedUsername: String?) {
        if (clearedUsername.isNullOrBlank()) return
        appScope.launch {
            val settings = settingsRepository.settings.first()
            for (name in syncToggleCoordinator.listAccountNames()) {
                syncToggleCoordinator.setContactsSystemSyncEnabled(name, false)
                syncToggleCoordinator.removeAccountIfPresent(name)
            }
            syncToggleCoordinator.refresh(
                serverSyncEnabled = settings.contactsServerSyncEnabled,
                systemSyncRequested = settings.contactsSystemSyncEnabled,
                expectedAccountName = null,
            )
        }
    }

    private var pendingContactsCheck: kotlinx.coroutines.Job? = null

    /** 合并镜像写入通知，静默窗口后仅为同一账户的真实脏行请求同步。 */
    @Synchronized
    private fun requestContactsSyncAfterSystemChange(username: String) {
        pendingContactsCheck?.cancel()
        pendingContactsCheck = appScope.launch {
            try {
                val generation = AccountRepository(db).get()?.accountGeneration ?: return@launch
                val finished = ContactsSyncAdapterRuntime.lastRunFinishedAtMs
                val now = SystemClock.elapsedRealtime()
                if (!ContactsChangeGate.shouldRequest(now, finished, SYNC_SETTLE_WINDOW_MS)) {
                    kotlinx.coroutines.delay((finished + SYNC_SETTLE_WINDOW_MS - now).coerceAtLeast(1))
                    val dirty = contentResolver.query(
                        android.provider.ContactsContract.RawContacts.CONTENT_URI,
                        arrayOf("_id"), "account_type = ? AND account_name = ? AND (dirty = 1 OR deleted = 1)",
                        arrayOf(getString(R.string.account_type), username), null,
                    )?.use { it.moveToFirst() } == true
                    if (!dirty) return@launch
                }
                if (credentialStore.get()?.username == username && AccountRepository(db).get()?.accountGeneration == generation) {
                    requestContactsSystemSync(username)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "系统通讯录变更检查失败：${e.javaClass.simpleName}")
            }
        }
    }

    /** 启动及系统同步状态变化时主动对账账户与开关；基于 AccountManager 持久化 `calw_gen` 判定重建/换绑并递增 `account_generation`（绝不生成远端删除）。 */
    private fun reconcileContactsSystemAccount() {
        appScope.launch {
            syncCoordinator.runExclusive {
                val settings = settingsRepository.settings.first()
                val creds = credentialStore.get()?.toCalDav()
                var latest = syncToggleCoordinator.refresh(
                    serverSyncEnabled = settings.contactsServerSyncEnabled,
                    systemSyncRequested = settings.effectiveContactsSystemSyncEnabled,
                    expectedAccountName = creds?.username,
                )
                if (creds != null && settings.effectiveContactsSystemSyncEnabled && latest.runtimePermissionGranted) {
                    if (reconcileAccountInstanceUnderLock(creds, ensureCreated = true)) {
                        syncToggleCoordinator.setContactsSystemSyncEnabled(creds.username, true)
                    }
                    latest = syncToggleCoordinator.refresh(
                        serverSyncEnabled = settings.contactsServerSyncEnabled,
                        systemSyncRequested = settings.effectiveContactsSystemSyncEnabled,
                        expectedAccountName = creds.username,
                    )
                } else if (!settings.effectiveContactsSystemSyncEnabled) {
                    for (name in syncToggleCoordinator.listAccountNames()) {
                        syncToggleCoordinator.setContactsSystemSyncEnabled(name, false)
                    }
                    latest = syncToggleCoordinator.refresh(
                        serverSyncEnabled = settings.contactsServerSyncEnabled,
                        systemSyncRequested = settings.effectiveContactsSystemSyncEnabled,
                        expectedAccountName = creds?.username,
                    )
                }
                // 接管真正生效时，应用存活期间监听系统通讯录数据变化，让系统联系人 App 里的增删改尽快进入同步
                val observedAccount = if (latest.isEffectivelyActive) creds?.username else null
                syncToggleCoordinator.setContactsChangeObserver(observedAccount) {
                    if (observedAccount != null) requestContactsSyncAfterSystemChange(observedAccount)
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
            val newGen = accounts.incrementAccountGeneration(contactsMirrorOnly = true)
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
        // 冲突中心人工消解：与同步运行器共用排他锁与同一套 bridge 构造
        ContactsSyncAdapterRuntime.conflictResolver = ContactsConflictResolver { contactId, choice ->
            var result: ContactConflictResolveResult = ContactConflictResolveResult.Failed("未配置同步账户")
            syncCoordinator.runExclusive {
                val creds = credentialStore.get()?.toCalDav() ?: return@runExclusive
                val accountType = getString(R.string.account_type)
                val accountName = creds.username
                val touchSystem = ContactsConflictResolver.shouldTouchSystem(
                    settings = settingsRepository.settings.first(),
                    hasContactsPermission = ContextCompat.checkSelfPermission(
                        this@CalWidgetApplication,
                        Manifest.permission.READ_CONTACTS,
                    ) == PackageManager.PERMISSION_GRANTED &&
                        ContextCompat.checkSelfPermission(
                            this@CalWidgetApplication,
                            Manifest.permission.WRITE_CONTACTS,
                        ) == PackageManager.PERMISSION_GRANTED,
                )
                val contactOutbox = ContactOutboxRepository(db)
                result = SystemContactsBridge(
                    db = db,
                    store = AndroidContactsProviderStore(contentResolver),
                    accounts = AccountRepository(db),
                    addressBooks = AddressBookRepository(db),
                    contacts = ContactRepository(db, outbox = contactOutbox),
                    outbox = contactOutbox,
                    links = SystemContactLinkRepository(db),
                    pendingOps = ContactPendingSystemOpRepository(db),
                ).resolveConflict(accountType, accountName, contactId, choice, touchSystem = touchSystem)
            }
            result
        }
    }
}

/** SyncAdapter 刚结束后，其自身镜像写入触发的「系统通讯录变化」通知不再回环请求同步的静默窗口。 */
private const val SYNC_SETTLE_WINDOW_MS = 10_000L

private const val TAG = "CalWidgetApplication"

@Module
@InstallIn(SingletonComponent::class)
object CollectionVisibilityModule {
    @Provides
    fun provideEffects(@ApplicationContext context: Context, snoozes: SnoozeRepository): CollectionVisibilityEffects =
        object : CollectionVisibilityEffects {
            override suspend fun hideCalendar(id: String) = ReminderScheduler.hideCalendar(context, id)
            override suspend fun invalidateCalendar(id: String) = WidgetUpdater.invalidateCalendar(context, id)
            override suspend fun hideTodos(id: String) = ReminderScheduler.hideTodos(context, id, snoozes)
        }
}
