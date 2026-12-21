package cn.vectory.calwidget.ui.settings

import android.content.ContextWrapper
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.lifecycle.viewModelScope
import cn.vectory.calwidget.core.caldav.CalDavCredentials
import cn.vectory.calwidget.core.caldav.DiscoveryFailure
import cn.vectory.calwidget.core.caldav.DiscoveryOutcome
import cn.vectory.calwidget.core.model.Account
import cn.vectory.calwidget.core.model.Calendar
import cn.vectory.calwidget.core.model.TodoCompat
import cn.vectory.calwidget.core.storage.AccountRepository
import cn.vectory.calwidget.core.storage.CalendarRepository
import cn.vectory.calwidget.core.storage.SchemaMigrator
import cn.vectory.calwidget.core.sync.SyncCoordinator
import cn.vectory.calwidget.core.sync.SyncEngine
import cn.vectory.calwidget.core.sync.SyncReport
import cn.vectory.calwidget.core.sync.TodoListEffects
import cn.vectory.calwidget.data.credential.StoredCredentials
import cn.vectory.calwidget.data.settings.SettingsRepository
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

@OptIn(ExperimentalCoroutinesApi::class)
class CalendarManagementViewModelTest {
    @get:Rule val tmp = TemporaryFolder()
    private val dispatcher = UnconfinedTestDispatcher()
    private val scope = CoroutineScope(dispatcher + Job())
    private lateinit var settings: SettingsRepository
    private lateinit var db: JdbcSqlDatabase
    private lateinit var accounts: AccountRepository
    private lateinit var calendars: CalendarRepository
    private lateinit var coordinator: SyncCoordinator
    private lateinit var credentials: FakeCredentialStore
    private lateinit var discovery: SharedFakeDiscovery
    private lateinit var rediscovery: CalendarRediscovery
    private val effects = mutableListOf<Pair<String, Boolean>>()
    private lateinit var vm: CalendarManagementViewModel

    @Before fun setUp() {
        Dispatchers.setMain(dispatcher)
        settings = SettingsRepository(PreferenceDataStoreFactory.create(scope = scope) { File(tmp.root, "settings.preferences_pb") })
        db = JdbcSqlDatabase()
        SchemaMigrator.migrate(db)
        accounts = AccountRepository(db)
        calendars = CalendarRepository(db)
        coordinator = SyncCoordinator(object : SyncEngine {
            override suspend fun sync(credentials: CalDavCredentials, forceFullPull: Boolean) = SyncReport()
        }, scope)
        credentials = FakeCredentialStore()
        discovery = SharedFakeDiscovery()
        rediscovery = CalendarRediscovery(credentials, discovery, calendars, settings, coordinator)
    }

    @After fun tearDown() {
        if (::vm.isInitialized) vm.viewModelScope.cancel()
        scope.cancel()
        db.close()
        Dispatchers.resetMain()
    }

    private fun account(generation: Int = 1) = Account(
        Account.SINGLE_ACCOUNT_ID, "https://dav.example/", "u", null, null, null, 1L, 1L, generation,
    )

    private fun calendar(
        id: String,
        declared: Calendar.DeclaredComponents = Calendar.DeclaredComponents.VEVENT,
        visible: Boolean = true,
        readonly: Boolean = false,
        remoteReadonly: Boolean = false,
        missing: Boolean = false,
        compat: TodoCompat = TodoCompat.OFF,
    ) = Calendar(
        id = id, accountId = Account.SINGLE_ACCOUNT_ID, remoteUrl = "https://dav.example/$id/",
        displayName = "集合-$id", remoteColor = "#111111", localColor = null, isVisible = visible,
        isLocalReadonly = readonly, remoteReadonly = remoteReadonly, supportsSyncToken = false,
        ctag = null, syncToken = null, sortOrder = 0, updatedAtMs = 0L,
        declaredComponents = declared, eventsEnabled = true, todosEnabled = declared == Calendar.DeclaredComponents.BOTH,
        todoCompat = compat, remoteMissing = missing,
    )

    private suspend fun createVm(): CalendarManagementViewModel {
        vm = CalendarManagementViewModel(
            credentialStore = credentials,
            calendarRepository = calendars,
            accountRepository = accounts,
            syncCoordinator = coordinator,
            todoListEffects = TodoListEffects { id, initial -> effects += id to initial },
            rediscovery = rediscovery,
            visibilityEffects = NoopCollectionVisibilityEffects,
        )
        withTimeout(3000) { vm.ui.first { it.loaded } }
        return vm
    }

    @Test fun `加载仅展示管理集合并按排序输出`() = runBlocking {
        accounts.upsert(account())
        calendars.upsert(calendar("b").copy(sortOrder = 2))
        calendars.upsert(calendar("a").copy(sortOrder = 1))
        calendars.upsert(calendar("todo", declared = Calendar.DeclaredComponents.VTODO_ONLY))
        calendars.upsert(calendar("mixed", declared = Calendar.DeclaredComponents.VTODO_MIXED, compat = TodoCompat.ON))
        createVm()

        assertEquals(listOf("mixed", "a", "b"), vm.ui.value.calendars.map { it.id })
        assertTrue(vm.ui.value.hasAccount)
        val mixed = vm.ui.value.calendars.first { it.id == "mixed" }
        assertTrue(mixed.sharedWithTodos)
        assertEquals(3, vm.ui.value.calendars.size)
    }

    @Test fun `修改颜色只读与显隐写入本地并通知效果`() = runBlocking {
        accounts.upsert(account())
        calendars.upsert(calendar("a", visible = false))
        createVm()

        vm.setLocalColor("a", "#00AA55")
        vm.setLocalReadonly("a", true)
        vm.setVisible("a", true)
        withTimeout(3000) {
            vm.ui.first {
                val row = it.calendars.singleOrNull()
                row?.localColor == "#00AA55" && row.isLocalReadonly && row.isVisible
            }
        }
        withTimeout(3000) { while (effects.size < 3) delay(5) }
        val row = calendars.get("a")!!
        assertEquals("#00AA55", row.localColor)
        assertTrue(row.isLocalReadonly)
        assertTrue(row.isVisible)
        assertEquals(3, effects.size)
        assertTrue(effects.all { it.first == "a" && !it.second })

        vm.resetColor("a")
        withTimeout(3000) { while (effects.size < 4) delay(5) }
        withTimeout(3000) { vm.ui.first { it.calendars.single().localColor == null } }
        assertNull(calendars.get("a")!!.localColor)
    }

    @Test fun `冻结行拒绝写入并提示核对`() = runBlocking {
        accounts.upsert(account())
        calendars.upsert(calendar("frozen"))
        calendars.markRemoteMissing("frozen", true)
        createVm()

        vm.setLocalColor("frozen", "#123456")
        assertEquals("清单已冻结，请先核对", vm.ui.value.message)
        assertNull(calendars.get("frozen")!!.localColor)
        vm.messageShown()
        assertNull(vm.ui.value.message)
    }

    @Test fun `远端只读不可在本地解除`() = runBlocking {
        accounts.upsert(account())
        calendars.upsert(calendar("a", remoteReadonly = true))
        createVm()

        vm.setLocalReadonly("a", false)
        assertEquals("远端只读，无法在本地解除", vm.ui.value.message)
        assertFalse(calendars.get("a")!!.isLocalReadonly)
    }

    @Test fun `账户世代变化时乐观更新回滚并提示刷新`() = runBlocking {
        accounts.upsert(account(1))
        calendars.upsert(calendar("a"))
        createVm()

        accounts.upsert(account(2))
        vm.setLocalColor("a", "#ABCDEF")
        withTimeout(3000) { vm.ui.first { it.message == "清单已变更，请刷新后重试" } }
        assertNull(calendars.get("a")!!.localColor)
        assertNull(vm.ui.value.calendars.single().localColor)
        assertTrue(effects.isEmpty())
    }

    @Test fun `重新发现无凭据提示配置账户`() = runBlocking {
        accounts.upsert(account())
        createVm()

        vm.rediscover()
        withTimeout(3000) { vm.ui.first { !it.isRediscovering && it.message != null } }
        assertEquals("请先配置账户", vm.ui.value.message)
        assertFalse(vm.ui.value.hasAccount)
        assertNull(vm.ui.value.outcome)
        assertEquals(0, discovery.calls)
    }

    @Test fun `重新发现失败展示诊断且不触发同步`() = runBlocking {
        accounts.upsert(account())
        calendars.upsert(calendar("a"))
        credentials.stored = StoredCredentials("https://dav.example/", "u", "p")
        discovery.outcome = DiscoveryOutcome.Failure(DiscoveryFailure.NETWORK, "timeout")
        createVm()

        vm.rediscover()
        withTimeout(3000) { vm.ui.first { !it.isRediscovering && it.outcome != null } }
        assertEquals("无法连接服务器", vm.ui.value.failureText)
        assertNull(vm.ui.value.addedCount)
        assertEquals(1, discovery.calls)
    }

    @Test fun `重新发现无新集合保留本地设置`() = runBlocking {
        accounts.upsert(account())
        calendars.upsert(calendar("a"))
        credentials.stored = StoredCredentials("https://dav.example/", "u", "p")
        discovery.outcome = DiscoveryOutcome.Connected(
            cn.vectory.calwidget.core.caldav.DiscoveryResult(
                principalUrl = "https://dav.example/principals/u/",
                homeSetUrl = "https://dav.example/u/",
                calendars = emptyList(),
                route = cn.vectory.calwidget.core.caldav.DiscoveryResult.Route.WELL_KNOWN_CHAIN,
            ),
        )
        createVm()

        vm.rediscover()
        withTimeout(3000) { vm.ui.first { !it.isRediscovering && it.outcome != null } }
        assertTrue(vm.ui.value.outcome is DiscoveryOutcome.Connected)
        assertEquals(0, vm.ui.value.addedCount)
        assertEquals(listOf("a"), vm.ui.value.calendars.map { it.id })
        assertNull(vm.ui.value.message)
        assertEquals(1, discovery.calls)
    }
}
