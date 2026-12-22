package cn.vectory.calwidget.ui.settings

import android.content.ContextWrapper
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import cn.vectory.calwidget.core.caldav.CalDavCredentials
import cn.vectory.calwidget.core.caldav.DiscoveryOutcome
import cn.vectory.calwidget.core.model.Account
import cn.vectory.calwidget.core.model.Calendar
import cn.vectory.calwidget.core.model.PendingTodoListCreate
import cn.vectory.calwidget.core.model.TodoCompat
import cn.vectory.calwidget.core.model.TodoListResolution
import cn.vectory.calwidget.core.storage.AccountRepository
import cn.vectory.calwidget.core.storage.CalendarRepository
import cn.vectory.calwidget.core.storage.DefaultSnoozeRepository
import cn.vectory.calwidget.core.storage.SchemaMigrator
import cn.vectory.calwidget.core.storage.TodoOutboxRepository
import cn.vectory.calwidget.core.storage.TodoRecurrenceOpRepository
import cn.vectory.calwidget.core.storage.TodoRepository
import cn.vectory.calwidget.core.sync.ListFailure
import cn.vectory.calwidget.core.sync.ListResult
import cn.vectory.calwidget.core.sync.FrozenReview
import cn.vectory.calwidget.core.sync.ListTarget
import cn.vectory.calwidget.core.sync.SyncCoordinator
import cn.vectory.calwidget.core.sync.SyncEngine
import cn.vectory.calwidget.core.sync.SyncReport
import cn.vectory.calwidget.core.sync.SyncCategory
import cn.vectory.calwidget.core.sync.SyncCategoryResult
import cn.vectory.calwidget.data.credential.StoredCredentials
import cn.vectory.calwidget.core.sync.TodoListEffects
import cn.vectory.calwidget.core.sync.TodoListManager
import cn.vectory.calwidget.data.settings.SettingsRepository
import java.io.File
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.collect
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

@OptIn(ExperimentalCoroutinesApi::class)
class TodoListsViewModelTest {
    @get:Rule val tmp = TemporaryFolder()
    private val dispatcher = UnconfinedTestDispatcher()
    private val scope = CoroutineScope(dispatcher + Job())
    private lateinit var settings: SettingsRepository
    private lateinit var db: JdbcSqlDatabase
    private lateinit var accounts: AccountRepository
    private lateinit var calendars: CalendarRepository
    private lateinit var todos: TodoRepository
    private lateinit var outbox: TodoOutboxRepository
    private lateinit var recurrences: TodoRecurrenceOpRepository
    private var syncReport = SyncReport(categoryResults = mapOf(SyncCategory.TODOS to SyncCategoryResult(attempted = true)))
    private lateinit var coordinator: SyncCoordinator
    private lateinit var rediscovery: CalendarRediscovery
    private lateinit var discovery: SharedFakeDiscovery
    private lateinit var credentials: FakeCredentialStore
    private lateinit var manager: FakeManager
    private val effectCalls = mutableListOf<Pair<String, Boolean>>()
    private lateinit var vm: TodoListsViewModel

    private class FakeManager : TodoListManager {
        var create: suspend (String, Boolean) -> ListResult = { _, _ -> ListResult.Success("created") }
        var rename: suspend (ListTarget, String) -> ListResult = { _, _ -> ListResult.Success("renamed") }
        var delete: suspend (ListTarget) -> ListResult = { _ -> ListResult.Success("deleted") }
        var recover: suspend () -> ListResult? = { null }
        var abandon: suspend (String, PendingTodoListCreate) -> ListResult = { _, _ -> ListResult.CreateAbandoned }
        val creates = mutableListOf<Pair<String, Boolean>>()
        val renames = mutableListOf<Pair<ListTarget, String>>()
        val deletes = mutableListOf<ListTarget>()
        val recovers = mutableListOf<Unit>()
        val abandons = mutableListOf<Pair<String, PendingTodoListCreate>>()
        var abandonGate: CompletableDeferred<Unit>? = null
        var review: suspend (ListTarget) -> FrozenReview = { FrozenReview.UNAVAILABLE }
        val removals = mutableListOf<ListTarget>()
        override suspend fun removeExternalCopy(target: ListTarget, taskCount: Long): FrozenReview {
            removals += target
            return FrozenReview.BLOCKED
        }
        val reviews = mutableListOf<ListTarget>()
        override suspend fun reviewFrozen(target: ListTarget): FrozenReview {
            reviews += target
            return review(target)
        }

        override suspend fun createList(name: String, retry: Boolean): ListResult {
            creates += name to retry
            return create(name, retry)
        }

        override suspend fun renameList(target: ListTarget, newName: String): ListResult {
            renames += target to newName
            return rename(target, newName)
        }

        override suspend fun deleteList(confirmed: ListTarget): ListResult {
            deletes += confirmed
            return delete(confirmed)
        }

        override suspend fun recoverPendingCreate(): ListResult? {
            recovers += Unit
            return recover()
        }

        override suspend fun recoverPendingCreateLocked(): ListResult? = recover()

        override suspend fun abandonPendingCreate(expectedAccountId: String, expected: PendingTodoListCreate): ListResult {
            abandons += expectedAccountId to expected
            abandonGate?.await()
            return abandon(expectedAccountId, expected)
        }
    }

    @Before fun setUp() {
        Dispatchers.setMain(dispatcher)
        settings = SettingsRepository(PreferenceDataStoreFactory.create(scope = scope) { File(tmp.root, "settings.preferences_pb") })
        db = JdbcSqlDatabase()
        SchemaMigrator.migrate(db)
        accounts = AccountRepository(db)
        calendars = CalendarRepository(db)
        todos = TodoRepository(db)
        outbox = TodoOutboxRepository(db)
        recurrences = TodoRecurrenceOpRepository(db)
        coordinator = SyncCoordinator(object : SyncEngine {
            override suspend fun sync(credentials: CalDavCredentials, forceFullPull: Boolean) = syncReport
        }, scope)
        credentials = FakeCredentialStore(StoredCredentials("https://dav.example/", "u", "password"))
        discovery = SharedFakeDiscovery()
        rediscovery = CalendarRediscovery(credentials, discovery, calendars, settings, coordinator)
        manager = FakeManager()
    }

    @After fun tearDown() {
        scope.cancel()
        db.close()
        Dispatchers.resetMain()
    }

    private fun account(generation: Int = 1) = Account(
        Account.SINGLE_ACCOUNT_ID, "https://dav.example/", "u", null, null, null, 1L, 1L, generation,
    )

    private fun calendar(
        id: String,
        declared: Calendar.DeclaredComponents = Calendar.DeclaredComponents.VTODO_ONLY,
        visible: Boolean = true,
        readonly: Boolean = false,
        remoteReadonly: Boolean = false,
        missing: Boolean = false,
        initialized: Boolean = true,
        compat: TodoCompat = TodoCompat.OFF,
        eventsEnabled: Boolean = false,
        todosEnabled: Boolean = true,
    ) = Calendar(
        id = id, accountId = Account.SINGLE_ACCOUNT_ID, remoteUrl = "https://dav.example/$id/",
        displayName = "清单-$id", remoteColor = null, localColor = null, isVisible = visible,
        isLocalReadonly = readonly, remoteReadonly = remoteReadonly, supportsSyncToken = false,
        ctag = null, syncToken = null, sortOrder = 0, updatedAtMs = 0L,
        eventsEnabled = eventsEnabled, todosEnabled = todosEnabled, declaredComponents = declared,
        todoCompat = compat, remoteMissing = missing, todosInitialized = initialized,
    )

    private suspend fun TestScope.createVm(): TodoListsViewModel {
        vm = TodoListsViewModel(
            settingsRepository = settings,
            credentialStore = credentials,
            accountRepository = accounts,
            calendarRepository = calendars,
            todoRepository = todos,
            todoListManager = manager,
            syncCoordinator = coordinator,
            ioDispatcher = dispatcher,
            calendarRediscovery = rediscovery,
            todoOutboxRepository = outbox,
            todoRecurrenceOpRepository = recurrences,
            db = db,
            todoListEffects = TodoListEffects { id, initial -> effectCalls += id to initial },
            visibilityEffects = NoopCollectionVisibilityEffects,
        )
        vm.status.first { !it.loading }
        return vm
    }

    @Test fun `设置首页保持打开时同步结束和更改偏好刷新分类摘要`() = runTest(dispatcher.scheduler) {
        accounts.upsert(account())
        calendars.upsert(calendar("a"))
        settings.update { it.copy(todosServerSyncEnabled = true) }
        val engine = object : SyncEngine {
            override suspend fun sync(credentials: CalDavCredentials, forceFullPull: Boolean): SyncReport {
                calendars.markRemoteMissing("a", true)
                return SyncReport()
            }
        }
        val sync = SyncCoordinator(engine, scope)
        val home = SettingsHomeViewModel(credentials, settings, sync, dispatcher, db, calendars)
        val observer = backgroundScope.launch(dispatcher) { home.ui.collect() }
        home.ui.first { it.availableLists == 1 }
        sync.syncNow(credentials.get()!!.toCalDav())
        assertTrue(home.ui.first { it.frozenLists == 1 }.needsReview)
        sync.runExclusive {
            calendars.upsert(calendar("b"))
            sync.postListChange("b", false)
        }
        home.ui.first { it.availableLists == 1 && it.frozenLists == 1 }
        settings.update { it.copy(contactsServerSyncEnabled = true, contactsSystemSyncEnabled = true) }
        assertTrue(home.ui.first { it.systemContacts }.contactSummary.startsWith("已开启同步到系统通讯录"))
        observer.cancel()
    }

    @Test fun `设置首页打开时未决改名出现和消除会刷新摘要`() = runTest(dispatcher.scheduler) {
        accounts.upsert(account())
        calendars.upsert(calendar("a"))
        val home = SettingsHomeViewModel(credentials, settings, coordinator, dispatcher, db, calendars)
        val observer = backgroundScope.launch(dispatcher) { home.ui.collect() }
        home.ui.first { it.hasAccount }
        val store = cn.vectory.calwidget.core.storage.TodoListOperationStore(db)
        val op = cn.vectory.calwidget.core.storage.TodoListOperation("a", Account.SINGLE_ACCOUNT_ID, 1,
            calendar("a").remoteUrl, "旧名称", "新名称", "RENAME", 1)
        assertTrue(store.insert(op))
        coordinator.notifyListReviewChanged()
        assertEquals("1 个改名待核对", home.ui.first { it.pendingRenames == 1 }.todoSummary)
        assertTrue(store.remove(op))
        coordinator.notifyListReviewChanged()
        assertFalse(home.ui.first { it.pendingRenames == 0 }.needsReview)
        observer.cancel()
    }

    @Test fun `只有复核缺席后明确确认才移除副本且不能重复提交`() = runTest(dispatcher.scheduler) {
        accounts.upsert(account())
        calendars.upsert(calendar("a"))
        calendars.markRemoteMissing("a", true)
        settings.update { it.copy(todosServerSyncEnabled = true) }
        manager.review = { FrozenReview.EXTERNAL_ABSENT }
        createVm()
        val target = vm.state.value.rows.single().target
        vm.reviewFrozen(target)
        assertEquals(target, vm.state.value.confirmingRemoval?.target)
        vm.cancelRemoval()
        vm.confirmRemoval()
        assertTrue(manager.removals.isEmpty())
        vm.reviewFrozen(target)
        vm.confirmRemoval()
        vm.confirmRemoval()
        assertEquals(listOf(target), manager.removals)
        assertTrue(manager.deletes.isEmpty())
        assertNull(vm.state.value.confirmingRemoval)
        assertTrue(vm.state.value.message!!.contains("已保留副本"))
    }

    @Test fun `冻结清单核对禁止重复并保留失败状态`() = runTest(dispatcher.scheduler) {
        accounts.upsert(account())
        calendars.upsert(calendar("a"))
        calendars.markRemoteMissing("a", true)
        settings.update { it.copy(todosServerSyncEnabled = true) }
        val gate = CompletableDeferred<Unit>()
        manager.review = { gate.await(); FrozenReview.UNAVAILABLE }
        createVm()
        val target = vm.state.value.rows.single().target
        vm.reviewFrozen(target)
        vm.reviewFrozen(target)
        assertEquals(1, manager.reviews.size)
        assertTrue(vm.state.value.busy)
        gate.complete(Unit)
        vm.status.first { !it.writing }
        assertTrue(vm.state.value.rows.single().calendar.remoteMissing)
        assertEquals("暂时无法核对，清单仍暂停写入", vm.state.value.message)
    }

    @Test fun `挂起中双击只创建一次且完成后恢复 busy`() = runTest(dispatcher.scheduler) {
        accounts.upsert(account())
        calendars.upsert(calendar("a"))
        settings.update { it.copy(todosServerSyncEnabled = true) }
        val gate = CompletableDeferred<Unit>()
        manager.create = { _, _ -> gate.await(); ListResult.Success("new") }
        createVm()

        vm.createList(" 新清单 ")
        assertTrue(vm.state.value.busy)
        assertTrue(vm.status.value.writing)
        vm.createList("另一个")
        assertEquals(listOf("新清单" to false), manager.creates)

        gate.complete(Unit)
        vm.status.first { !it.writing }
        assertFalse(vm.state.value.busy)
        assertEquals("已创建清单", vm.state.value.message)
        assertEquals(1, manager.creates.size)
    }

    @Test fun `失败恢复 busy 并展示每个失败文案`() = runTest(dispatcher.scheduler) {
        accounts.upsert(account())
        calendars.upsert(calendar("a"))
        settings.update { it.copy(todosServerSyncEnabled = true) }
        createVm()

        for (failure in listOf(
            ListResult.Failure(ListFailure.DENIED),
            ListResult.Failure(ListFailure.LOCKED),
            ListResult.Failure(ListFailure.NOT_EMPTY, 3L),
            ListResult.NeedsReview("请核对清单"),
        )) {
            manager.create = { _, _ -> failure }
            vm.createList("名字")
            vm.status.first { !it.writing }
            val expected = when (failure) {
                is ListResult.Failure -> if (failure.reason == ListFailure.NOT_EMPTY) "清单内仍有 3 项任务，清空后才能删除" else failure.reason.message
                is ListResult.NeedsReview -> "请核对清单"
                else -> error("unexpected")
            }
            assertEquals(expected, vm.state.value.message)
            vm.consumeMessage()
        }
        assertFalse(vm.state.value.busy)
    }

    @Test fun `名称空白超长控制符与同名在调用前被拒绝`() = runTest(dispatcher.scheduler) {
        accounts.upsert(account())
        calendars.upsert(calendar("a"))
        settings.update { it.copy(todosServerSyncEnabled = true) }
        createVm()

        vm.createList("   ")
        vm.status.first { !it.writing }
        assertEquals(ListFailure.INVALID_NAME.message, vm.state.value.message)
        vm.consumeMessage()
        vm.createList("a\u0000b")
        vm.status.first { !it.writing }
        assertEquals(ListFailure.INVALID_NAME.message, vm.state.value.message)
        vm.consumeMessage()
        vm.createList("字".repeat(65))
        vm.status.first { !it.writing }
        assertEquals(ListFailure.INVALID_NAME.message, vm.state.value.message)
        assertTrue(manager.creates.isEmpty())
    }

    @Test fun `创建占用需核验后放弃且确认绑定快照`() = runTest(dispatcher.scheduler) {
        accounts.upsert(account(3))
        calendars.upsert(calendar("a"))
        settings.update { it.copy(todosServerSyncEnabled = true) }
        val pending = PendingTodoListCreate("https://dav.example/pending/", "新清单", 10L, 3)
        manager.create = { _, _ ->
            settings.update { it.copy(pendingTodoListCreate = pending) }
            ListResult.Failure(ListFailure.CREATE_OCCUPIED)
        }
        manager.abandon = { _, _ ->
            settings.update { it.copy(pendingTodoListCreate = null) }
            ListResult.CreateAbandoned
        }
        createVm()

        vm.createList("新清单")
        vm.status.first { !it.writing }
        assertTrue(vm.status.value.abandonAllowed)
        assertFalse(vm.status.value.retryAllowed)
        assertEquals(pending, vm.state.value.settings.pendingTodoListCreate)
        assertEquals(ListFailure.CREATE_OCCUPIED.message, vm.state.value.message)

        vm.requestAbandonPendingCreate()
        assertTrue(vm.status.value.confirmingAbandon)
        manager.abandonGate = CompletableDeferred()
        vm.confirmAbandonPendingCreate()
        assertTrue(vm.state.value.busy)
        vm.confirmAbandonPendingCreate()
        assertEquals(1, manager.abandons.size)
        assertEquals(Account.SINGLE_ACCOUNT_ID to pending, manager.abandons.single())
        manager.abandonGate?.complete(Unit)
        vm.status.first { !it.writing }
        assertEquals("已放弃此次创建，服务器上的集合已保留", vm.state.value.message)
        assertFalse(vm.status.value.confirmingAbandon)
        assertNull(vm.state.value.settings.pendingTodoListCreate)
    }

    @Test fun `删除前同步失败或账户凭据不一致时禁止确认`() = runTest(dispatcher.scheduler) {
        accounts.upsert(account())
        calendars.upsert(calendar("a"))
        calendars.upsert(calendar("b"))
        settings.update { it.copy(todosServerSyncEnabled = true, defaultTodoCalendarId = "a") }
        createVm()
        val target = vm.state.value.rows.first { it.calendar.id == "b" }.target

        syncReport = SyncReport(categoryResults = mapOf(SyncCategory.TODOS to SyncCategoryResult(skipped = true)))
        vm.requestDelete(target)
        vm.status.first { !it.writing }
        assertNull(vm.state.value.confirmingDelete)
        assertTrue(manager.deletes.isEmpty())
        assertEquals("同步待办失败，请先同步核对", vm.state.value.message)

        credentials.stored = StoredCredentials("https://dav.example/", "other", "password")
        vm.requestDelete(target)
        vm.status.first { !it.writing }
        assertNull(vm.state.value.confirmingDelete)
        assertTrue(manager.deletes.isEmpty())
        assertEquals(ListFailure.ACCOUNT.message, vm.state.value.message)
    }

    @Test fun `默认清单与最后独立清单禁止删除`() = runTest(dispatcher.scheduler) {
        accounts.upsert(account())
        calendars.upsert(calendar("a"))
        calendars.upsert(calendar("b"))
        calendars.upsert(calendar("c"))
        settings.update { it.copy(todosServerSyncEnabled = true, defaultTodoCalendarId = "a") }
        createVm()
        val targetA = vm.state.value.rows.first { it.calendar.id == "a" }.target
        val targetB = vm.state.value.rows.first { it.calendar.id == "b" }.target

        vm.requestDelete(targetA)
        assertEquals("请先更换默认清单", vm.state.value.message)
        assertNull(vm.state.value.confirmingDelete)
        vm.consumeMessage()

        vm.requestDelete(targetB)
        vm.state.first { it.confirmingDelete == targetB }
        vm.cancelDelete()
        assertNull(vm.state.value.confirmingDelete)

        // 只剩一个独立清单时受保护
        calendars.delete("b")
        calendars.delete("c")
        vm.refresh()
        vm.state.first { it.rows.size == 1 }
        vm.requestDelete(targetA)
        assertEquals("请先更换默认清单", vm.state.value.message)
        assertNull(vm.state.value.confirmingDelete)
        vm.consumeMessage()

        // 默认指向兼容清单时，唯一的独立清单即便不是默认也受保护
        calendars.delete("a")
        calendars.upsert(
            calendar(
                "mixed",
                declared = Calendar.DeclaredComponents.BOTH,
                compat = TodoCompat.ON,
                eventsEnabled = true,
            ),
        )
        calendars.upsert(calendar("b"))
        settings.update { it.copy(defaultTodoCalendarId = "mixed") }
        vm.refresh()
        vm.state.first { it.rows.size == 2 }
        val targetLastIndependent = vm.state.value.rows.first { it.calendar.id == "b" }.target
        vm.requestDelete(targetLastIndependent)
        assertEquals("需保留一个可用的独立清单", vm.state.value.message)
        assertNull(vm.state.value.confirmingDelete)
    }

    @Test fun `隐藏冻结只读未初始化均禁止删除`() = runTest(dispatcher.scheduler) {
        accounts.upsert(account())
        calendars.upsert(calendar("keep"))
        calendars.upsert(calendar("frozen"))
        calendars.markRemoteMissing("frozen", true)
        calendars.upsert(calendar("hidden", visible = false))
        calendars.upsert(calendar("ro", readonly = true))
        calendars.upsert(calendar("remote-ro", remoteReadonly = true))
        calendars.upsert(calendar("new", initialized = false))
        settings.update { it.copy(todosServerSyncEnabled = true) }
        createVm()

        val reasons = mapOf(
            "frozen" to "请先核对清单", "hidden" to "请先显示此清单",
            "ro" to "请先关闭本地只读", "remote-ro" to "服务器只读", "new" to "请等待首次同步完成",
        )
        for ((id, reason) in reasons) {
            val target = vm.state.value.rows.first { it.calendar.id == id }.target
            vm.requestDelete(target)
            assertEquals(id, reason, vm.state.value.message)
            assertNull(id, vm.state.value.confirmingDelete)
            vm.consumeMessage()
        }
    }

    @Test fun `关闭待办同步时拒绝远端动作`() = runTest(dispatcher.scheduler) {
        accounts.upsert(account())
        calendars.upsert(calendar("a"))
        settings.update { it.copy(todosServerSyncEnabled = false) }
        createVm()

        vm.createList("新清单")
        vm.status.first { !it.writing }
        assertEquals(ListFailure.DISABLED.message, vm.state.value.message)
        assertTrue(manager.creates.isEmpty())
    }

    @Test fun `兼容开启需确认 确认后写入 ON 且首次请求首拉`() = runTest(dispatcher.scheduler) {
        accounts.upsert(account())
        calendars.upsert(calendar("mixed", declared = Calendar.DeclaredComponents.VTODO_MIXED, eventsEnabled = true, initialized = false))
        settings.update { it.copy(todosServerSyncEnabled = true) }
        createVm()
        val row = vm.state.value.rows.single()
        assertEquals("mixed", row.calendar.id)

        vm.setCompatible("mixed", true)
        assertEquals(row.target, vm.status.value.confirmingEnable)
        assertTrue(manager.creates.isEmpty())
        assertEquals(TodoCompat.OFF, calendars.get("mixed")?.todoCompat)

        vm.confirmCompatibility()
        vm.status.first { !it.writing }
        assertEquals(TodoCompat.ON, calendars.get("mixed")?.todoCompat)
        assertEquals(listOf("mixed" to true), effectCalls)
    }

    @Test fun `兼容关闭需二次确认 未确认前不改库`() = runTest(dispatcher.scheduler) {
        accounts.upsert(account())
        calendars.upsert(calendar("mixed", declared = Calendar.DeclaredComponents.VTODO_MIXED, compat = TodoCompat.ON))
        settings.update { it.copy(todosServerSyncEnabled = true) }
        createVm()

        vm.setCompatible("mixed", false)
        vm.status.first { !it.writing }
        assertTrue(vm.status.value.confirmingDisable != null)
        assertEquals(TodoCompat.ON, calendars.get("mixed")?.todoCompat)
        vm.cancelCompatibility()
        assertNull(vm.status.value.confirmingDisable)
        assertEquals(TodoCompat.ON, calendars.get("mixed")?.todoCompat)
    }

    @Test fun `本地外观更新写入并通知效果且不请求首拉`() = runTest(dispatcher.scheduler) {
        accounts.upsert(account())
        calendars.upsert(calendar("a"))
        settings.update { it.copy(todosServerSyncEnabled = true) }
        createVm()

        vm.setColor("a", "#112233")
        vm.status.first { !it.writing }
        vm.setReadonly("a", true)
        vm.status.first { !it.writing }
        val row = calendars.get("a")!!
        assertEquals("#112233", row.localColor)
        assertTrue(row.isLocalReadonly)
        assertEquals(listOf("a" to false, "a" to false), effectCalls)
    }

    @Test fun `远端只读不可本地解除`() = runTest(dispatcher.scheduler) {
        accounts.upsert(account())
        calendars.upsert(calendar("a", remoteReadonly = true))
        settings.update { it.copy(todosServerSyncEnabled = true) }
        createVm()

        vm.setReadonly("a", false)
        vm.status.first { !it.writing }
        assertEquals(ListFailure.PROTECTED.message, vm.state.value.message)
        assertFalse(calendars.get("a")!!.isLocalReadonly)
    }

    @Test fun `待决创建核验后可同名重试 失败保留授权`() = runTest(dispatcher.scheduler) {
        accounts.upsert(account(2))
        calendars.upsert(calendar("a"))
        val pending = PendingTodoListCreate("https://dav.example/pending/", "新清单", 10L, 2)
        settings.update { it.copy(todosServerSyncEnabled = true, pendingTodoListCreate = pending) }
        manager.recover = { ListResult.Failure(ListFailure.RETRY_CREATE) }
        manager.create = { _, _ -> ListResult.Failure(ListFailure.LOCKED) }
        createVm()
        assertFalse(vm.status.value.retryAllowed)

        vm.recoverPendingCreate()
        vm.status.first { !it.writing }
        assertTrue(vm.status.value.retryAllowed)
        assertEquals(ListFailure.RETRY_CREATE.message, vm.state.value.message)

        vm.retryPendingCreate()
        vm.status.first { !it.writing }
        assertEquals(listOf("新清单" to true), manager.creates)
        assertEquals(ListFailure.LOCKED.message, vm.state.value.message)
        assertFalse(vm.status.value.retryAllowed)
    }

    @Test fun `默认只能设为候选内并处理空白与无账户`() = runTest(dispatcher.scheduler) {
        accounts.upsert(account())
        calendars.upsert(calendar("a"))
        calendars.upsert(calendar("mixed", declared = Calendar.DeclaredComponents.VTODO_MIXED))
        settings.update { it.copy(todosServerSyncEnabled = true) }
        createVm()

        vm.setDefault("mixed")
        vm.status.first { !it.writing }
        assertEquals(ListFailure.CHANGED.message, vm.state.value.message)
        assertNull(settings.current().defaultTodoCalendarId)
        vm.consumeMessage()

        vm.setDefault("a")
        vm.status.first { !it.writing }
        vm.state.first { it.settings.defaultTodoCalendarId == "a" }
        assertEquals("a", settings.current().defaultTodoCalendarId)

        vm.setDefault(" ")
        vm.status.first { !it.writing }
        vm.state.first { it.settings.defaultTodoCalendarId == null }
        assertNull(settings.current().defaultTodoCalendarId)
    }
}
