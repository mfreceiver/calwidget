package cn.vectory.calwidget.ui.settings

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import cn.vectory.calwidget.core.caldav.CalDavCredentials
import cn.vectory.calwidget.core.model.ContactNameOrder
import cn.vectory.calwidget.core.model.ContactSort
import cn.vectory.calwidget.core.storage.AddressBookRecord
import cn.vectory.calwidget.core.storage.SqlDatabase
import cn.vectory.calwidget.core.storage.SqlRow
import cn.vectory.calwidget.core.storage.SqlTx
import cn.vectory.calwidget.core.sync.SyncCategory
import cn.vectory.calwidget.core.sync.SyncCoordinator
import cn.vectory.calwidget.core.sync.SyncEngine
import cn.vectory.calwidget.core.sync.SyncReport
import cn.vectory.calwidget.core.sync.SyncRequest
import cn.vectory.calwidget.core.sync.SyncSource
import cn.vectory.calwidget.data.credential.CredentialStore
import cn.vectory.calwidget.data.credential.StoredCredentials
import cn.vectory.calwidget.data.settings.SettingsRepository
import java.io.File
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * 通讯录设置 ViewModel（DESIGN §14.6）：重新发现必须在请求器确实受理后才提示、并在同步实际完成后刷新；
 * 请求器缺失不报告成功；显隐与配色只改本地展示字段；设置写入经 SettingsRepository。
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ContactSettingsViewModelTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val dispatcher = UnconfinedTestDispatcher()
    private val scope = CoroutineScope(dispatcher + Job())
    private lateinit var settings: SettingsRepository
    private lateinit var db: FakeAddressBookDatabase
    private val credentialStore = FakeCredentialStore()
    private val engine = FakeSyncEngine()
    private lateinit var coordinator: SyncCoordinator
    private lateinit var vm: ContactSettingsViewModel
    private var collectJob: Job? = null
    private var requester: ((String) -> Unit)? = null
    private val requestedUsernames = mutableListOf<String>()

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
        settings = SettingsRepository(PreferenceDataStoreFactory.create(scope = scope) { File(tmp.root, "settings.preferences_pb") })
        db = FakeAddressBookDatabase()
        coordinator = SyncCoordinator(engine, scope)
    }

    @After
    fun tearDown() {
        collectJob?.cancel()
        scope.cancel()
        Dispatchers.resetMain()
    }

    private suspend fun TestScope.withViewModel(
        credentials: StoredCredentials? = StoredCredentials("https://dav.example/", "user@example.com", "pw"),
        serverSync: Boolean = true,
        systemSync: Boolean = false,
        requester: ((String) -> Unit)? = null,
        block: suspend ContactSettingsViewModel.() -> Unit,
    ) {
        credentialStore.stored = credentials
        settings.update { it.copy(contactsServerSyncEnabled = serverSync, contactsSystemSyncEnabled = systemSync) }
        this@ContactSettingsViewModelTest.requester = requester
        vm = ContactSettingsViewModel(db, settings, credentialStore, coordinator, dispatcher)
        vm.systemSyncRequester = { this@ContactSettingsViewModelTest.requester }
        collectJob = backgroundScope.launch(dispatcher) { vm.state.collect { } }
        // 等首次刷新（busy → false）
        vm.state.first { !it.busy }
        vm.block()
    }

    @Test
    fun `系统接管开启且请求器缺失时不得报告成功，也不发起任何同步`() = runTest(dispatcher.scheduler) {
        withViewModel(systemSync = true, requester = null) {
            rediscover()
            assertTrue(vm.state.value.message!!.contains("未能发起重新发现"))
            assertEquals(0, engine.calls.size)
            assertFalse(vm.state.value.busy)
        }
    }

    @Test
    fun `接管态重新发现：请求器受理且同步实际完成后才提示并刷新清单`() = runTest(dispatcher.scheduler) {
        val gate = CompletableDeferred<Unit>()
        var systemSyncStarted = false
        val requester: (String) -> Unit = { username ->
            requestedUsernames += username
            // 模拟系统 SyncAdapter 受理后开始一轮通讯录同步；引擎在 gate 打开后才结束并写入新地址簿
            scope.launch(dispatcher) {
                systemSyncStarted = true
                coordinator.syncNow(CalDavCredentials("https://dav.example/", username, "pw"), forceFullPull = true, categories = setOf(SyncCategory.CONTACTS))
            }
        }
        engine.onSync = { gate.await(); db.put(book("ab-2", "新发现的地址簿")); SyncReport() }
        withViewModel(systemSync = true, requester = requester) {
            rediscover()
            // 受理后等待系统同步；同步未结束前不得提示成功
            assertEquals(listOf("user@example.com"), requestedUsernames)
            assertTrue(systemSyncStarted)
            assertTrue(vm.state.value.busy)
            assertNull(vm.state.value.message)
            assertEquals(listOf("ab-1"), vm.state.value.books.map { it.id })

            gate.complete(Unit)
            vm.state.first { !it.busy }
            assertTrue(vm.state.value.message!!.contains("已按最新结果刷新"))
            assertEquals(listOf("ab-1", "ab-2"), vm.state.value.books.map { it.id })
        }
    }

    @Test
    fun `接管态同步迟迟不开始时如实提示，不等同于成功`() = runTest(dispatcher.scheduler) {
        withViewModel(systemSync = true, requester = { requestedUsernames += it }) {
            vm.systemSyncStartTimeoutMs = 1_000L
            rediscover()
            vm.state.first { !it.busy }
            assertTrue(vm.state.value.message!!.contains("系统尚未开始同步"))
            assertEquals(listOf("user@example.com"), requestedUsernames)
        }
    }

    @Test
    fun `未接管时直接跑通讯录强制拉取，并按结果刷新与提示`() = runTest(dispatcher.scheduler) {
        engine.onSync = { db.put(book("ab-2", "服务器地址簿")); SyncReport() }
        withViewModel(systemSync = false) {
            rediscover()
            vm.state.first { !it.busy }
            val call = engine.calls.single()
            assertTrue(call.forceFullPull)
            assertEquals(setOf(SyncCategory.CONTACTS), call.categories)
            assertEquals(SyncSource.MANUAL, call.source)
            assertTrue(vm.state.value.message!!.contains("已重新发现 2 个地址簿"))
            assertEquals(listOf("ab-1", "ab-2"), vm.state.value.books.map { it.id })
        }
    }

    @Test
    fun `未配置账户或服务器同步关闭时提示而不发起`() = runTest(dispatcher.scheduler) {
        withViewModel(credentials = null) {
            rediscover()
            assertTrue(vm.state.value.message!!.contains("尚未配置账户"))
        }
        withViewModel(serverSync = false) {
            rediscover()
            assertTrue(vm.state.value.message!!.contains("开启通讯录服务器同步"))
        }
        assertEquals(0, engine.calls.size)
    }

    @Test
    fun `姓名显示与排序经 SettingsRepository 写入并回到状态`() = runTest(dispatcher.scheduler) {
        withViewModel {
            setNameOrder(ContactNameOrder.FAMILY_FIRST)
            setSort(ContactSort.FAMILY)
            vm.state.first { it.settings.contactNameOrder == ContactNameOrder.FAMILY_FIRST && it.settings.contactSort == ContactSort.FAMILY }
            assertEquals(ContactNameOrder.FAMILY_FIRST, settings.settings.first().contactNameOrder)
            assertEquals(ContactSort.FAMILY, settings.settings.first().contactSort)
        }
    }

    @Test
    fun `显隐与配色只改本地展示字段，远端属性与同步授权不变`() = runTest(dispatcher.scheduler) {
        withViewModel {
            setVisible("ab-1", false)
            setColor("ab-1", "#335577")
            setReadonly("ab-1", true)
            vm.state.first { it.books.any { b -> !b.isVisible && b.localColor == "#335577" && b.isLocalReadonly } }
            val stored = db.records.getValue("ab-1")
            assertEquals(book("ab-1", "个人").remoteUrl, stored.remoteUrl)
            assertEquals(book("ab-1", "个人").remoteReadonly, stored.remoteReadonly)
            assertTrue(stored.supportsSyncToken)
            assertFalse(stored.isVisible)
            assertEquals("#335577", stored.localColor)
            assertTrue(stored.isLocalReadonly)
            // 恢复默认颜色
            setColor("ab-1", null)
            vm.state.first { it.books.any { b -> b.localColor == null } }
            assertNull(db.records.getValue("ab-1").localColor)
            // 设置未被触碰
            assertTrue(vm.state.value.settings.contactsServerSyncEnabled)
            assertFalse(vm.state.value.settings.contactsSystemSyncEnabled)
        }
    }

    @Test
    fun `系统接管开启时状态标记为接管态供界面置灰`() = runTest(dispatcher.scheduler) {
        withViewModel(systemSync = true) {
            assertTrue(vm.state.value.systemTakenOver)
            val before = settings.current()
            setNameOrder(ContactNameOrder.FAMILY_FIRST)
            setSort(ContactSort.FAMILY)
            setVisible("ab-1", false)
            setColor("ab-1", "#335577")
            setReadonly("ab-1", true)
            vm.state.first { it.books.any { book -> book.id == "ab-1" && book.isLocalReadonly } }
            assertEquals(before.contactNameOrder, settings.current().contactNameOrder)
            assertEquals(before.contactSort, settings.current().contactSort)
            assertTrue(db.records.getValue("ab-1").isVisible)
            assertNull(db.records.getValue("ab-1").localColor)
        }
    }

    private fun book(id: String, name: String) = AddressBookRecord(
        id = id,
        accountId = "account",
        remoteUrl = "https://dav.example/addr/$id/",
        displayName = name,
        isLocalReadonly = false,
        remoteReadonly = false,
        supportsSyncToken = true,
        ctag = "c1",
        syncToken = null,
        initialized = true,
        sortOrder = 0,
        updatedAtMs = 1L,
    )

    private class FakeCredentialStore : CredentialStore {
        var stored: StoredCredentials? = null
        override fun get(): StoredCredentials? = stored
        override fun save(credentials: StoredCredentials) { stored = credentials }
        override fun clear() { stored = null }
    }

    private class Call(val credentials: CalDavCredentials, val forceFullPull: Boolean, val categories: Set<SyncCategory>, val source: SyncSource)

    private class FakeSyncEngine : SyncEngine {
        val calls = mutableListOf<Call>()
        var onSync: suspend () -> SyncReport = { SyncReport() }
        override suspend fun sync(credentials: CalDavCredentials, forceFullPull: Boolean): SyncReport = sync(SyncRequest(credentials = credentials, forceFullPull = forceFullPull))
        override suspend fun sync(request: SyncRequest): SyncReport {
            calls += Call(request.credentials, request.forceFullPull, request.categories, request.source)
            return onSync()
        }
    }

    /** 只认识 AddressBookRepository 用到的几条语句的最小 SQL 库；存储按 id 的记录映射。 */
    private class FakeAddressBookDatabase : SqlDatabase {
        val records = linkedMapOf<String, AddressBookRecord>()
        private val projection = listOf("id", "account_id", "remote_url", "display_name", "is_local_readonly", "remote_readonly", "supports_sync_token", "ctag", "sync_token", "initialized", "sort_order", "updated_at_ms", "is_visible", "local_color")

        init { put(AddressBookRecord("ab-1", "account", "https://dav.example/addr/ab-1/", "个人", false, false, true, "c1", null, true, 0, 1L)) }

        fun put(record: AddressBookRecord) { records[record.id] = record }

        override fun <T> transaction(block: (SqlTx) -> T): T = block(tx)
        override fun userVersion(): Int = 0
        override fun close() = Unit

        private val tx = object : SqlTx {
            override fun exec(sql: String, vararg args: Any?) {
                val id = args.getOrNull(2) as? String ?: return
                val current = records[id] ?: return
                records[id] = when {
                    sql.startsWith("UPDATE addressbooks SET is_visible") -> current.copy(isVisible = args[0] as Boolean)
                    sql.startsWith("UPDATE addressbooks SET local_color") -> current.copy(localColor = args[0] as? String)
                    sql.startsWith("UPDATE addressbooks SET is_local_readonly") -> current.copy(isLocalReadonly = args[0] as Boolean)
                    else -> current
                }
            }

            override fun <T> query(sql: String, vararg args: Any?, map: (SqlRow) -> T): List<T> {
                val rows = when {
                    sql.contains("WHERE remote_url = ?") -> records.values.filter { it.remoteUrl == args[0] }
                    sql.contains("WHERE id = ?") -> records.values.filter { it.id == args[0] }
                    else -> records.values
                }
                return rows.map { r -> map(Row(r)) }
            }

            override fun execInsert(sql: String, vararg args: Any?): Long = 1L
            override fun changes(): Long = 1L
        }

        private inner class Row(private val r: AddressBookRecord) : SqlRow {
            private fun value(i: Int): Any? = when (projection[i]) {
                "id" -> r.id
                "account_id" -> r.accountId
                "remote_url" -> r.remoteUrl
                "display_name" -> r.displayName
                "is_local_readonly" -> if (r.isLocalReadonly) 1L else 0L
                "remote_readonly" -> if (r.remoteReadonly) 1L else 0L
                "supports_sync_token" -> if (r.supportsSyncToken) 1L else 0L
                "ctag" -> r.ctag
                "sync_token" -> r.syncToken
                "initialized" -> if (r.initialized) 1L else 0L
                "sort_order" -> r.sortOrder.toLong()
                "updated_at_ms" -> r.updatedAtMs
                "is_visible" -> if (r.isVisible) 1L else 0L
                "local_color" -> r.localColor
                else -> null
            }

            override fun long(i: Int): Long = (value(i) as Number).toLong()
            override fun string(i: Int): String = value(i) as String
            override fun isNull(i: Int): Boolean = value(i) == null
            override fun double(i: Int): Double = (value(i) as Number).toDouble()
        }
    }
}
