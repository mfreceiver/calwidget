package cn.vectory.calwidget.ui.todos

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.lifecycle.SavedStateHandle
import cn.vectory.calwidget.core.caldav.CalDavCredentials
import cn.vectory.calwidget.core.ical.VTodoDraft
import cn.vectory.calwidget.core.ical.VTodoEditor
import cn.vectory.calwidget.core.ical.VTodoTime
import cn.vectory.calwidget.core.model.Account
import cn.vectory.calwidget.core.model.Calendar
import cn.vectory.calwidget.core.model.TodoCompat
import cn.vectory.calwidget.core.model.TodoDefaultDue
import cn.vectory.calwidget.core.model.TodoDefaultPriority
import cn.vectory.calwidget.core.model.TodoDefaultReminder
import cn.vectory.calwidget.core.model.TodoSortMode
import cn.vectory.calwidget.core.storage.AccountRepository
import cn.vectory.calwidget.core.storage.CalendarRepository
import cn.vectory.calwidget.core.storage.SchemaMigrator
import cn.vectory.calwidget.core.storage.SqlDatabase
import cn.vectory.calwidget.core.storage.SqlRow
import cn.vectory.calwidget.core.storage.SqlTx
import cn.vectory.calwidget.core.storage.TodoFields
import cn.vectory.calwidget.core.storage.TodoRepository
import cn.vectory.calwidget.core.sync.SyncCoordinator
import cn.vectory.calwidget.core.sync.SyncEngine
import cn.vectory.calwidget.core.sync.SyncReport
import cn.vectory.calwidget.data.credential.CredentialStore
import cn.vectory.calwidget.data.credential.StoredCredentials
import cn.vectory.calwidget.data.settings.SettingsRepository
import cn.vectory.calwidget.di.SuiteMutationDispatcher
import java.io.File
import java.sql.DriverManager
import java.sql.ResultSet
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** 待办主列表状态（第 3 轮契约 §3.3 / §7）：首 settings 展开、排序切换、只读删除与空态。 */
@OptIn(ExperimentalCoroutinesApi::class)
class TodosViewModelTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val zone: ZoneId = ZoneOffset.UTC
    private val mainDispatcher = UnconfinedTestDispatcher()
    private val editor = VTodoEditor()
    private lateinit var scope: CoroutineScope
    private lateinit var db: MemoryDb
    private lateinit var accounts: AccountRepository
    private lateinit var calendars: CalendarRepository
    private lateinit var todos: TodoRepository
    private lateinit var settings: SettingsRepository
    private lateinit var coordinator: SyncCoordinator
    private lateinit var mutation: SuiteMutationDispatcher
    private val fixedNow: Instant = Instant.parse("2027-01-05T10:15:00Z")

    @Before
    fun setUp() {
        Dispatchers.setMain(mainDispatcher)
        scope = CoroutineScope(mainDispatcher + Job())
        db = MemoryDb()
        SchemaMigrator.migrate(db)
        accounts = AccountRepository(db)
        calendars = CalendarRepository(db)
        todos = TodoRepository(db)
        settings = SettingsRepository(
            PreferenceDataStoreFactory.create(scope = scope) { File(tmp.root, "todos-settings.preferences_pb") },
        )
        coordinator = SyncCoordinator(NoopSyncEngine, scope)
        mutation = SuiteMutationDispatcher(emptyCredentials, coordinator, scope)
        accounts.upsert(
            Account(
                id = Account.SINGLE_ACCOUNT_ID,
                serverUrl = "https://example.test",
                username = "user",
                displayName = null,
                principalUrl = null,
                homeSetUrl = null,
                createdAtMs = 0L,
                updatedAtMs = 0L,
                accountGeneration = 1,
            ),
        )
        runBlocking {
            settings.update {
                it.copy(
                    todosServerSyncEnabled = true,
                    defaultTodoCalendarId = "cal-a",
                    todoDefaultDue = TodoDefaultDue.NONE,
                    todoDefaultReminder = TodoDefaultReminder.NONE,
                    todoDefaultPriority = TodoDefaultPriority.NONE,
                    todoSort = TodoSortMode.DUE,
                )
            }
        }
    }

    @After
    fun tearDown() {
        scope.cancel()
        db.close()
        Dispatchers.resetMain()
    }

    @Test
    fun `删除冲突只出现在冲突入口并可采用服务器版本`() {
        calendars.upsert(calendar("cal-a"))
        val row = seedTodo(uid = "deleted-conflict", summary = "待删除", id = "deleted-conflict")
        db.transaction { tx ->
            tx.exec("UPDATE todos SET deleted_at_ms = 1, sync_status = 'CONFLICT', conflict_remote_ics = ?, conflict_remote_href = ? WHERE id = ?",
                row.icalendarData, "/cal-a/deleted-conflict.ics", row.id)
        }
        val vm = TodosViewModel(db, accounts, SavedStateHandle(), settings, coordinator, mutation)
        val state = await(vm) { !it.loading && it.conflicts.any { todo -> todo.id == row.id } }
        assertTrue(state.projection.sections.flatMap { it.items }.none { it.todo.id == row.id })
        assertTrue(state.projection.completed.none { it.todo.id == row.id })
        assertTrue(todos.listVisibleDueTodos().none { it.id == row.id })
        vm.resolveConflict(state.conflicts.single { it.id == row.id }, cn.vectory.calwidget.core.sync.TodoActions.Resolution.REMOTE)
        val resolved = await(vm) { !it.loading && it.message == "已处理冲突" && it.conflicts.none { todo -> todo.id == row.id } }
        assertTrue(resolved.conflicts.none { it.id == row.id })
        assertNull(todos.get(row.id)!!.deletedAtMs)
    }

    @Test
    fun `首次 settings 展开状态仅初始化一次且不因后续设置改写`() {
        calendars.upsert(calendar("cal-a"))
        runBlocking {
            settings.update { it.copy(todoCompletedExpanded = true) }
        }
        val handle = SavedStateHandle()
        val vm = TodosViewModel(db, accounts, handle, settings, coordinator, mutation)
        val initial = await(vm) { it.expansionInitialized && !it.loading }
        assertTrue(initial.completedExpanded)
        assertEquals(true, handle.get<Boolean>("todos_completed_expanded"))

        runBlocking {
            settings.update {
                it.copy(todoCompletedExpanded = false, todoDefaultDue = TodoDefaultDue.TODAY)
            }
            settings.settings.first { it.todoDefaultDue == TodoDefaultDue.TODAY }
        }
        mainDispatcher.scheduler.runCurrent()
        assertTrue(vm.state.value.completedExpanded)
        vm.toggleCompletedExpanded()
        assertFalse(vm.state.value.completedExpanded)
        assertEquals(false, handle.get<Boolean>("todos_completed_expanded"))

        runBlocking {
            settings.update { it.copy(todoDefaultDue = TodoDefaultDue.TOMORROW) }
            settings.settings.first { it.todoDefaultDue == TodoDefaultDue.TOMORROW }
        }
        mainDispatcher.scheduler.runCurrent()
        assertFalse(vm.state.value.completedExpanded)
    }

    @Test
    fun `已有 savedState 展开状态优先于首次 settings 且跨 VM 重建保留`() {
        calendars.upsert(calendar("cal-a"))
        runBlocking { settings.update { it.copy(todoCompletedExpanded = true) } }
        val handle = SavedStateHandle(mapOf("todos_completed_expanded" to false))
        val vm = TodosViewModel(db, accounts, handle, settings, coordinator, mutation)
        val loaded = await(vm) { it.expansionInitialized && !it.loading }
        assertFalse(loaded.completedExpanded)
        assertEquals(false, handle.get<Boolean>("todos_completed_expanded"))
    }

    @Test
    fun `settings 排序变化会重投影且 DUE 与 PRIORITY 顺序不同`() {
        calendars.upsert(calendar("cal-a"))
        seedTodo(
            uid = "low-soon",
            summary = "低优先级先到期",
            id = "low",
            priority = 9,
            due = VTodoTime.InstantTime(Instant.parse("2027-02-01T09:00:00Z")),
        )
        seedTodo(
            uid = "high-later",
            summary = "高优先级后到期",
            id = "high",
            priority = 1,
            due = VTodoTime.InstantTime(Instant.parse("2027-03-01T09:00:00Z")),
        )
        val vm = TodosViewModel(db, accounts, SavedStateHandle(), settings, coordinator, mutation)
        val due = await(vm) { !it.loading && it.projection.sections.any { s -> s.items.isNotEmpty() } }
        assertEquals(TodoSortMode.DUE, due.sort)
        assertEquals(listOf("low", "high"), due.projection.sections.flatMap { it.items }.map { it.todo.id })

        runBlocking { settings.update { it.copy(todoSort = TodoSortMode.PRIORITY) } }
        val priority = await(vm) { it.sort == TodoSortMode.PRIORITY && !it.loading }
        assertEquals(listOf("high", "low"), priority.projection.sections.flatMap { it.items }.map { it.todo.id })
    }

    @Test
    fun `无可建清单时保留只读待办并禁止删除`() {
        calendars.upsert(calendar("cal-a"))
        seedTodo(uid = "ro", summary = "只读任务", id = "ro")
        calendars.upsert(calendar("cal-a", readonly = true))
        val vm = TodosViewModel(db, accounts, SavedStateHandle(), settings, coordinator, mutation)
        val loaded = await(vm) {
            !it.loading && it.projection.sections.any { s -> s.items.any { i -> i.todo.id == "ro" } }
        }
        assertFalse(loaded.canCreateTodo)
        val todo = loaded.projection.sections.flatMap { it.items }.single { it.todo.id == "ro" }.todo
        vm.requestDelete(todo)
        assertEquals("ro", vm.state.value.pendingDeleteTodo?.id)
        vm.confirmDelete()
        val rejected = await(vm) { it.message != null }
        assertEquals("所属清单为只读，无法删除", rejected.message)
        assertNull(rejected.pendingDeleteTodo)
        assertNotNull(todos.listByCalendar("cal-a").firstOrNull { it.id == "ro" })
    }

    @Test
    fun `无可见待办清单时状态为空且不可新建`() {
        val vm = TodosViewModel(db, accounts, SavedStateHandle(), settings, coordinator, mutation)
        val loaded = await(vm) { !it.loading }
        assertFalse(loaded.hasVisibleTodoList)
        assertFalse(loaded.canCreateTodo)
        assertTrue(loaded.projection.sections.isEmpty())
        assertTrue(loaded.projection.completed.isEmpty())
    }

    @Test
    fun `只读清单任务切换完成仅提示且不落库`() {
        calendars.upsert(calendar("cal-a"))
        val seeded = seedTodo(uid = "ro", summary = "只读任务", id = "ro")
        calendars.upsert(calendar("cal-a", readonly = true))
        val vm = TodosViewModel(db, accounts, SavedStateHandle(), settings, coordinator, mutation)
        val loaded = await(vm) { !it.loading && it.projection.sections.isNotEmpty() }
        val todo = loaded.projection.sections.flatMap { it.items }.single().todo
        vm.toggleComplete(todo)
        val rejected = await(vm) { it.message != null }
        assertEquals("所属清单为只读，无法修改状态", rejected.message)
        assertEquals(seeded.icalendarData, todos.listByCalendar("cal-a").single().icalendarData)
    }

    private fun calendar(id: String, readonly: Boolean = false): Calendar = Calendar(
        id = id,
        accountId = Account.SINGLE_ACCOUNT_ID,
        remoteUrl = "/$id/",
        displayName = "清单 A",
        remoteColor = null,
        localColor = null,
        isVisible = true,
        isLocalReadonly = readonly,
        remoteReadonly = false,
        supportsSyncToken = false,
        ctag = null,
        syncToken = null,
        sortOrder = 0,
        updatedAtMs = 0L,
        declaredComponents = Calendar.DeclaredComponents.VTODO_ONLY,
        eventsEnabled = false,
        todosEnabled = true,
        todoCompat = TodoCompat.ON,
    )

    private fun seedTodo(
        uid: String,
        summary: String,
        id: String,
        priority: Int = 0,
        due: VTodoTime? = VTodoTime.AllDay(LocalDate.of(2027, 2, 10)),
    ) = run {
        val draft = VTodoDraft(
            summary = summary,
            status = "NEEDS-ACTION",
            priority = priority,
            due = due,
        )
        val ics = editor.create(draft, uid, fixedNow, zone)
        val index = editor.index(ics, uid, zone)
        val fields = TodoFields(
            summary = index.summary,
            description = index.description,
            status = index.status ?: "NEEDS-ACTION",
            percentComplete = index.percentComplete,
            priority = index.priority ?: 0,
            dtstartIsAllDay = false,
            dtstartEpochMs = index.startEpochMs,
            durationSpec = index.duration,
            dueIsAllDay = index.dueIsAllDay,
            dueEpochMs = index.effectiveDueEpochMs.takeIf { index.hasDue },
            dueDate = index.dueDate,
            effectiveDueEpochMs = index.effectiveDueEpochMs,
            timezoneId = index.timezoneId,
            isFloating = index.isFloating,
            completedAtMs = index.completedAtEpochMs,
            parentUid = index.parentUid,
            rrule = index.rrule,
            reminderMinutes = index.reminderMinutes,
        )
        todos.insertLocal(
            calendarId = "cal-a",
            uid = uid,
            targetHref = "https://example.test/cal-a/$uid.ics",
            icalendarData = ics,
            fields = fields,
            id = id,
        )
    }

    private fun await(
        vm: TodosViewModel,
        timeoutMs: Long = 5_000,
        predicate: (TodosUiState) -> Boolean,
    ): TodosUiState = runBlocking {
        withTimeout(timeoutMs) { vm.state.first(predicate) }
    }

    private object NoopSyncEngine : SyncEngine {
        override suspend fun sync(credentials: CalDavCredentials, forceFullPull: Boolean): SyncReport = SyncReport()
    }

    private object emptyCredentials : CredentialStore {
        override fun get(): StoredCredentials? = null
        override fun save(credentials: StoredCredentials) = Unit
        override fun clear() = Unit
    }

    private class MemoryDb : SqlDatabase, SqlTx {
        private val connection = DriverManager.getConnection("jdbc:sqlite::memory:")
        private var affected = 0L

        init {
            exec("PRAGMA foreign_keys=ON")
        }

        @Synchronized
        override fun userVersion() = query("PRAGMA user_version") { it.long(0).toInt() }.single()
        @Synchronized
        override fun close() = connection.close()
        @Synchronized
        override fun changes() = affected

        @Synchronized
        override fun <T> transaction(block: (SqlTx) -> T): T {
            check(connection.autoCommit)
            connection.autoCommit = false
            try {
                return block(this).also { connection.commit() }
            } catch (e: Throwable) {
                connection.rollback()
                throw e
            } finally {
                connection.autoCommit = true
            }
        }

        @Synchronized
        override fun exec(sql: String, vararg args: Any?) {
            connection.prepareStatement(sql).use { stmt ->
                for ((index, arg) in args.withIndex()) {
                    stmt.setObject(index + 1, if (arg is Boolean) if (arg) 1 else 0 else arg)
                }
                stmt.execute()
                affected = stmt.updateCount.toLong().coerceAtLeast(0L)
            }
        }

        @Synchronized
        override fun execInsert(sql: String, vararg args: Any?): Long {
            exec(sql, *args)
            return query("SELECT last_insert_rowid()") { it.long(0) }.single()
        }

        @Synchronized
        override fun <T> query(sql: String, vararg args: Any?, map: (SqlRow) -> T): List<T> =
            connection.prepareStatement(sql).use { stmt ->
                for ((index, arg) in args.withIndex()) {
                    stmt.setObject(index + 1, if (arg is Boolean) if (arg) 1 else 0 else arg)
                }
                stmt.executeQuery().use { result ->
                    buildList { while (result.next()) add(map(Row(result))) }
                }
            }

        private class Row(private val result: ResultSet) : SqlRow {
            override fun long(i: Int) = result.getLong(i + 1)
            override fun string(i: Int): String = result.getString(i + 1)
            override fun isNull(i: Int) = result.getObject(i + 1) == null
            override fun double(i: Int) = result.getDouble(i + 1)
        }
    }
}
