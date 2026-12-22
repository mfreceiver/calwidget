package cn.vectory.calwidget.di

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.util.Log
import cn.vectory.calwidget.core.caldav.CalDavClient
import cn.vectory.calwidget.core.caldav.CalendarDiscovery
import cn.vectory.calwidget.core.ical.DefaultIcsEditor
import cn.vectory.calwidget.core.ical.IcsEditor
import cn.vectory.calwidget.core.storage.AccountRepository
import cn.vectory.calwidget.core.storage.CalendarRepository
import cn.vectory.calwidget.core.storage.EventRepository
import cn.vectory.calwidget.core.storage.DefaultSeriesRepository
import cn.vectory.calwidget.core.storage.DefaultSnoozeRepository
import cn.vectory.calwidget.core.storage.SeriesRepository
import cn.vectory.calwidget.core.storage.SnoozeRepository
import cn.vectory.calwidget.core.storage.FiredReminderRepository
import cn.vectory.calwidget.core.storage.OutboxRepository
import cn.vectory.calwidget.core.storage.SqlDatabase
import cn.vectory.calwidget.core.storage.TodoOutboxRepository
import cn.vectory.calwidget.core.storage.TodoRecurrenceOpRepository
import cn.vectory.calwidget.core.storage.TodoRepository
import cn.vectory.calwidget.core.ical.VTodoEditor
import cn.vectory.calwidget.core.sync.TodoActions
import cn.vectory.calwidget.core.sync.VTodoRecurrenceAdvancer
import cn.vectory.calwidget.core.caldav.CalendarCollectionClient
import cn.vectory.calwidget.core.sync.DefaultTodoListManager
import cn.vectory.calwidget.core.sync.SyncCategory
import cn.vectory.calwidget.core.sync.SyncCoordinator
import cn.vectory.calwidget.core.sync.SyncEngine
import cn.vectory.calwidget.core.sync.SyncSource
import cn.vectory.calwidget.core.sync.TodoListEffects
import cn.vectory.calwidget.core.sync.TodoListManager
import cn.vectory.calwidget.core.sync.TodoListSettings
import cn.vectory.calwidget.data.credential.CredentialStore
import cn.vectory.calwidget.data.credential.EncryptedCredentialStore
import cn.vectory.calwidget.data.db.AndroidSqlDatabase
import cn.vectory.calwidget.data.settings.SettingsRepository
import cn.vectory.calwidget.data.sync.RoutingCalDavClient
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CoroutineDispatcher
import javax.inject.Named
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import java.time.ZoneId
import java.util.UUID
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Qualifier
import javax.inject.Provider
import javax.inject.Singleton

@Qualifier
@Retention(AnnotationRetention.BINARY)
annotation class ApplicationScope

@Module
@InstallIn(SingletonComponent::class)
object AppModule {
    @Provides
    @Named("settingsIo")
    fun provideSettingsIoDispatcher(): CoroutineDispatcher = Dispatchers.IO

    @Provides
    @Singleton
    @ApplicationScope
    fun provideApplicationScope(): CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Provides
    @Singleton
    fun provideDatabase(@ApplicationContext context: Context): SqlDatabase = AndroidSqlDatabase.open(context)

    @Provides
    @Singleton
    fun provideCredentialStore(@ApplicationContext context: Context): CredentialStore = EncryptedCredentialStore(context)

    @Provides
    @Singleton
    fun provideSettingsRepository(@ApplicationContext context: Context): SettingsRepository = SettingsRepository(context.applicationContext)

    @Provides
    @Singleton
    fun provideIcsEditor(): IcsEditor = DefaultIcsEditor()

    @Provides
    @Singleton
    fun provideOkHttpClient(): OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .writeTimeout(60, TimeUnit.SECONDS)
        .followRedirects(false)
        .followSslRedirects(false)
        .retryOnConnectionFailure(true)
        .build()

    @Provides
    @Singleton
    fun provideRoutingCalDavClient(store: CredentialStore, okHttpClient: OkHttpClient): RoutingCalDavClient =
        RoutingCalDavClient(store) { creds -> CalDavClientFactory.create(creds, okHttpClient) }

    /** 同步引擎与清单管理共享同一个按当前账户路由的客户端实例（集合写请求与同步同路由，账户凭据在锁内现取）。 */
    @Provides
    @Singleton
    fun provideCalDavClient(routing: RoutingCalDavClient): CalDavClient = routing

    @Provides
    @Singleton
    fun provideCalendarCollectionClient(routing: RoutingCalDavClient): CalendarCollectionClient = routing

    @Provides
    @Singleton
    fun provideTodoListSettings(settings: SettingsRepository): TodoListSettings = settings

    /** 「清单已变化」在协调器锁外送达（[SyncCoordinator.flushListChanges]）；适配到套件变更通知器。 */
    @Provides
    @Singleton
    fun provideTodoListEffects(dispatcher: SuiteMutationDispatcher): TodoListEffects = SuiteTodoListEffects(dispatcher)

    /**
     * 待办清单管理器（docs/DESIGN.md §14.4 / §14.5）。
     *
     * 构造环：`SyncCoordinator → SyncEngine → (Provider) TodoListManager → (Provider) SyncCoordinator`，两条边都经 [Provider]
     * 延迟解析，组合根不出现即时环；清单管理器的构造函数仍直接持有协调器，调用点不需要区分。
     * 账户凭据只在锁内按需读取（与同步请求的 prepare 一致），禁止使用界面缓存的凭据。
     */
    @Provides
    @Singleton
    fun provideTodoListManager(
        coordinator: Provider<SyncCoordinator>,
        settings: TodoListSettings,
        accounts: AccountRepository,
        calendars: CalendarRepository,
        todos: TodoRepository,
        outbox: TodoOutboxRepository,
        recurrences: TodoRecurrenceOpRepository,
        db: SqlDatabase,
        client: CalendarCollectionClient,
        credentialStore: CredentialStore,
        @ApplicationContext context: Context,
    ): TodoListManager = OperationTrace.lists(DefaultTodoListManager(
        coordinator = coordinator.get(),
        settings = settings,
        accounts = accounts,
        calendars = calendars,
        todos = todos,
        outbox = outbox,
        recurrences = recurrences,
        db = db,
        client = client,
        credentials = { credentialStore.get()?.toCalDav() },
        isOnline = { hasInternet(context) },
    ))

    /** 当前是否具备网络能力（取不到连接服务时视为有网络：由管理器自身的网络结果兜底）。 */
    private fun hasInternet(context: Context): Boolean {
        val connectivity = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return true
        return connectivity.getNetworkCapabilities(connectivity.activeNetwork)
            ?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
    }

    @Provides
    @Singleton
    fun provideTodoRepository(db: SqlDatabase): TodoRepository = TodoRepository(db)

    @Provides
    @Singleton
    fun provideTodoEditor() = VTodoEditor()

    @Provides
    @Singleton
    fun provideTodoActions(
        db: SqlDatabase, calendars: CalendarRepository, todos: TodoRepository,
        outbox: TodoOutboxRepository, ops: TodoRecurrenceOpRepository, editor: VTodoEditor,
    ) = TodoActions(todos, editor, VTodoRecurrenceAdvancer(db, calendars, todos, outbox, ops, editor))

    @Provides
    @Singleton
    fun provideTodoOutboxRepository(db: SqlDatabase): TodoOutboxRepository = TodoOutboxRepository(db)

    @Provides
    @Singleton
    fun provideTodoRecurrenceOpRepository(db: SqlDatabase): TodoRecurrenceOpRepository = TodoRecurrenceOpRepository(db)

    @Provides
    @Singleton
    fun provideCalendarDiscovery(okHttpClient: OkHttpClient): CalendarDiscovery =
        CalendarDiscoveryFactory.create { creds -> CalDavClientFactory.create(creds, okHttpClient) }

    @Provides
    @Singleton
    fun provideAccountRepository(db: SqlDatabase): AccountRepository = AccountRepository(db)

    @Provides
    @Singleton
    fun provideCalendarRepository(db: SqlDatabase): CalendarRepository = CalendarRepository(db)

    @Provides
    @Singleton
    fun provideOutboxRepository(db: SqlDatabase): OutboxRepository = OutboxRepository(db)

    @Provides
    @Singleton
    fun provideEventRepository(db: SqlDatabase, icsEditor: IcsEditor, outbox: OutboxRepository): EventRepository =
        EventRepository(db, icsEditor, clock = System::currentTimeMillis, ids = { UUID.randomUUID().toString() },
            outbox = outbox, zoneProvider = ZoneId::systemDefault)

    @Provides
    @Singleton
    fun provideSeriesRepository(db: SqlDatabase): SeriesRepository = DefaultSeriesRepository(db)

    @Provides
    @Singleton
    fun provideSnoozeRepository(db: SqlDatabase): SnoozeRepository = DefaultSnoozeRepository(db)

    @Provides
    @Singleton
    fun provideFiredReminderRepository(db: SqlDatabase): FiredReminderRepository = FiredReminderRepository(db)

    @Provides
    @Singleton
    fun provideSyncEngine(
        client: CalDavClient,
        calendars: CalendarRepository,
        events: EventRepository,
        outbox: OutboxRepository,
        icsEditor: IcsEditor,
        db: SqlDatabase,
        // 清单管理器依赖 SyncCoordinator（而协调器又依赖本引擎）：经 Provider 延迟取用，只在同步持锁恢复待决创建时解析
        todoLists: Provider<TodoListManager>,
        todoListSettings: TodoListSettings,
    ): SyncEngine = SyncEngineFactory.create(
        client, calendars, events, outbox, icsEditor, db,
        pendingCreateRecovery = {
            val manager = todoLists.get()
            manager.detectExternalRemovalsLocked()
            manager.recoverPendingCreateLocked()
        },
        // 恢复后仍未决的创建路径：本轮普通发现 / 导入对该路径暂停（不被普通发现吞掉意图）
        pendingCreateHref = { todoListSettings.current().pendingTodoListCreate?.href },
    )

    @Provides
    @Singleton
    fun provideSyncCoordinator(engine: SyncEngine, @ApplicationScope scope: CoroutineScope): SyncCoordinator =
        SyncCoordinator(engine, scope, prepare = AppGraph::prepareSync, onRunReport = AppGraph::onSyncReport)

}

/**
 * 套件本地数据变更通知器（供 ViewModel / 挂件触发挂件重绘与提醒链重算，避免 UI 层新增遗留边或 AppGraph 直引）。
 *
 * 套件内所有待办写入（编辑器、列表操作、挂件快捷创建与浮层）都只经此回传，而挂件重绘与提醒重算都不会触发同步，
 * 因此这里同时请求一次 `LOCAL_CHANGE` 同步，否则本地变更会滞留到下一次小时级周期同步。
 * 使用应用级作用域：调用方（挂件 Activity）往往随即 `finish()`，不能依赖会被取消的 `lifecycleScope`。
 */
@Singleton
class SuiteMutationDispatcher @Inject constructor(
    private val credentialStore: CredentialStore,
    private val syncCoordinator: SyncCoordinator,
    @ApplicationScope private val appScope: CoroutineScope,
) {
    @Volatile
    var onMutated: (() -> Unit)? = null

    suspend fun syncTodos(): String {
        val credentials = credentialStore.get()?.toCalDav() ?: return "请先配置同步账户"
        val report = syncCoordinator.syncNow(credentials, source = SyncSource.MANUAL, categories = setOf(SyncCategory.TODOS))
        val result = report.categoryResults[SyncCategory.TODOS]
        return when {
            report.hasConflicts -> "待办有同步冲突，请比较版本"
            report.hasProblems || !result?.issues.isNullOrEmpty() -> "同步未完成，请检查网络或查看同步设置"
            result == null || result.skipped || !result.attempted -> "未执行待办同步，请检查同步设置"
            else -> "待办同步完成"
        }
    }

    fun notifyChanged() {
        onMutated?.invoke()
        requestLocalChangeSync()
    }

    private fun requestLocalChangeSync() {
        appScope.launch {
            try {
                credentialStore.get()?.let { creds ->
                    syncCoordinator.requestSync(credentials = creds.toCalDav(), source = SyncSource.LOCAL_CHANGE)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "请求上传本地变更失败", e)
            }
        }
    }

    /**
     * 新注册清单的首拉：只请求待办类别（不触发日程通道的通用同步），普通排队、不等待完成，绝不在协调器锁内等待。
     */
    fun requestTodoInitialSync() {
        appScope.launch {
            try {
                credentialStore.get()?.let { creds ->
                    syncCoordinator.requestSync(
                        credentials = creds.toCalDav(),
                        source = SyncSource.LOCAL_CHANGE,
                        categories = setOf(SyncCategory.TODOS),
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "请求新清单首拉失败", e)
            }
        }
    }

    private companion object {
        const val TAG = "SuiteMutationDispatcher"
    }
}

/**
 * 清单变更 → 套件统一回传：
 * - 所有变更都刷新挂件与提醒链（列表界面经数据流自动刷新）；
 * - 只有「本次实际新插入的清单需要首拉」时才请求一次仅待办类别的同步（普通排队，不等待完成，绝不在协调器锁内等待）。
 */
private class SuiteTodoListEffects(private val dispatcher: SuiteMutationDispatcher) : TodoListEffects {
    override suspend fun onListsChanged(calendarId: String, requestInitialSync: Boolean) {
        dispatcher.onMutated?.invoke()
        if (requestInitialSync) dispatcher.requestTodoInitialSync()
    }
}
