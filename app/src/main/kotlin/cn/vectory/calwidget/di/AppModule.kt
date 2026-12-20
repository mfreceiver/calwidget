package cn.vectory.calwidget.di

import android.content.Context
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
import cn.vectory.calwidget.core.sync.SyncCoordinator
import cn.vectory.calwidget.core.sync.SyncEngine
import cn.vectory.calwidget.core.sync.SyncSource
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
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import java.time.ZoneId
import java.util.UUID
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Qualifier
import javax.inject.Singleton

@Qualifier
@Retention(AnnotationRetention.BINARY)
annotation class ApplicationScope

@Module
@InstallIn(SingletonComponent::class)
object AppModule {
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
    fun provideCalDavClient(store: CredentialStore, okHttpClient: OkHttpClient): CalDavClient =
        RoutingCalDavClient(store) { creds -> CalDavClientFactory.create(creds, okHttpClient) }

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
    ): SyncEngine = SyncEngineFactory.create(client, calendars, events, outbox, icsEditor, db)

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
class SuiteMutationDispatcher @Inject constructor(
    private val credentialStore: CredentialStore,
    private val syncCoordinator: SyncCoordinator,
    @ApplicationScope private val appScope: CoroutineScope,
) {
    @Volatile
    var onMutated: (() -> Unit)? = null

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

    private companion object {
        const val TAG = "SuiteMutationDispatcher"
    }
}
