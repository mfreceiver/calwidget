package cn.vectory.calwidget.ui.settings

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import cn.vectory.calwidget.core.caldav.CalDavCredentials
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
import cn.vectory.calwidget.core.sync.ListFailure
import cn.vectory.calwidget.core.sync.SyncCoordinator
import cn.vectory.calwidget.core.sync.SyncEngine
import cn.vectory.calwidget.core.sync.SyncReport
import cn.vectory.calwidget.data.settings.SettingsRepository
import java.io.File
import java.sql.DriverManager
import java.sql.ResultSet
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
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
class TodoSettingsViewModelTest {
    @get:Rule val tmp = TemporaryFolder()
    private val dispatcher = UnconfinedTestDispatcher()
    private val scope = CoroutineScope(dispatcher + Job())
    private lateinit var settings: SettingsRepository
    private lateinit var db: MemorySqlDatabase
    private lateinit var accounts: AccountRepository
    private lateinit var calendars: CalendarRepository
    private lateinit var coordinator: SyncCoordinator
    private lateinit var vm: TodoSettingsViewModel

    @Before fun setUp() {
        Dispatchers.setMain(dispatcher)
        settings = SettingsRepository(PreferenceDataStoreFactory.create(scope = scope) { File(tmp.root, "settings.preferences_pb") })
        db = MemorySqlDatabase()
        SchemaMigrator.migrate(db)
        accounts = AccountRepository(db)
        calendars = CalendarRepository(db)
        coordinator = SyncCoordinator(object : SyncEngine {
            override suspend fun sync(credentials: CalDavCredentials, forceFullPull: Boolean) = SyncReport()
        }, scope)
    }

    @After fun tearDown() {
        scope.cancel()
        db.close()
        Dispatchers.resetMain()
    }

    private fun account(generation: Int = 1) = Account(
        Account.SINGLE_ACCOUNT_ID, "https://dav.example/", "u", null, null, null, 1L, 1L, generation,
    )

    private fun calendar(id: String, declared: Calendar.DeclaredComponents = Calendar.DeclaredComponents.VTODO_ONLY) = Calendar(
        id = id, accountId = Account.SINGLE_ACCOUNT_ID, remoteUrl = "https://dav.example/$id/",
        displayName = "清单-$id", remoteColor = null, localColor = null, isVisible = true,
        isLocalReadonly = false, remoteReadonly = false, supportsSyncToken = false,
        ctag = null, syncToken = null, sortOrder = 0, updatedAtMs = 0L,
        eventsEnabled = false, todosEnabled = true, declaredComponents = declared,
        todoCompat = TodoCompat.OFF, remoteMissing = false,
    )

    private suspend fun TestScope.createVm(): TodoSettingsViewModel {
        vm = TodoSettingsViewModel(settings, accounts, calendars, coordinator, dispatcher)
        vm.status.first { !it.loading }
        return vm
    }

    @Test fun `无账户时清除旧默认并给出空候选`() = runTest(dispatcher.scheduler) {
        settings.update { it.copy(todosServerSyncEnabled = true, defaultTodoCalendarId = "cal") }
        createVm()
        assertNull(vm.state.value.settings.defaultTodoCalendarId)
        assertTrue(vm.state.value.candidates.isEmpty())
        assertFalse(vm.status.value.hasAccount)
    }

    @Test fun `指定默认仅在候选内生效 空白清除 无账户报账户错误`() = runTest(dispatcher.scheduler) {
        accounts.upsert(account())
        calendars.upsert(calendar("ok"))
        calendars.upsert(calendar("mixed", Calendar.DeclaredComponents.VTODO_MIXED))
        settings.update { it.copy(todosServerSyncEnabled = true) }
        createVm()
        assertEquals(listOf("ok"), vm.state.value.candidates.map { it.id })

        vm.setDefault("missing")
        vm.status.first { !it.writing }
        assertEquals(ListFailure.CHANGED.message, vm.state.value.message)
        vm.consumeMessage()

        vm.setDefault("ok")
        vm.status.first { !it.writing }
        assertEquals("ok", vm.state.value.settings.defaultTodoCalendarId)
        assertEquals("ok", settings.current().defaultTodoCalendarId)

        vm.setDefault("  ")
        vm.status.first { !it.writing }
        assertNull(vm.state.value.settings.defaultTodoCalendarId)

        accounts.delete()
        vm.refresh()
        vm.status.first { !it.loading }
        vm.setDefault("ok")
        vm.status.first { !it.writing }
        assertEquals(ListFailure.ACCOUNT.message, vm.state.value.message)
    }

    @Test fun `账户世代变化后写入被拒绝并清除旧默认`() = runTest(dispatcher.scheduler) {
        accounts.upsert(account(1))
        calendars.upsert(calendar("ok"))
        settings.update { it.copy(todosServerSyncEnabled = true, defaultTodoCalendarId = "ok") }
        createVm()
        assertEquals("ok", vm.state.value.settings.defaultTodoCalendarId)

        accounts.upsert(account(2))
        vm.setDefault("ok")
        vm.status.first { !it.writing }
        assertEquals(ListFailure.ACCOUNT.message, vm.state.value.message)
        assertNull(settings.current().defaultTodoCalendarId)
    }

    @Test fun `默认值选项全部经偏好持久化`() = runTest(dispatcher.scheduler) {
        createVm()
        vm.setDue(TodoDefaultDue.TODAY)
        vm.status.first { !it.writing }
        vm.setReminder(TodoDefaultReminder.AT_DUE)
        vm.status.first { !it.writing }
        vm.setPriority(TodoDefaultPriority.HIGH)
        vm.status.first { !it.writing }
        vm.setCompletedExpanded(true)
        vm.status.first { !it.writing }
        vm.setSort(TodoSortMode.PRIORITY)
        vm.status.first { !it.writing }
        vm.state.first {
            it.settings.todoDefaultDue == TodoDefaultDue.TODAY &&
                it.settings.todoDefaultReminder == TodoDefaultReminder.AT_DUE &&
                it.settings.todoDefaultPriority == TodoDefaultPriority.HIGH &&
                it.settings.todoCompletedExpanded &&
                it.settings.todoSort == TodoSortMode.PRIORITY
        }
        assertEquals(TodoDefaultDue.TODAY, settings.current().todoDefaultDue)
    }

    private class MemorySqlDatabase : SqlDatabase, SqlTx {
        private val connection = DriverManager.getConnection("jdbc:sqlite::memory:")
        private var affected = 0L
        init { exec("PRAGMA foreign_keys=ON") }
        override fun userVersion() = query("PRAGMA user_version") { it.long(0).toInt() }.single()
        override fun close() = connection.close()
        override fun changes() = affected
        override fun <T> transaction(block: (SqlTx) -> T): T {
            check(connection.autoCommit)
            connection.autoCommit = false
            try { return block(this).also { connection.commit() } }
            catch (e: Throwable) { connection.rollback(); throw e }
            finally { connection.autoCommit = true }
        }
        override fun exec(sql: String, vararg args: Any?) {
            connection.prepareStatement(sql).use { stmt ->
                for ((index, arg) in args.withIndex()) stmt.setObject(index + 1, if (arg is Boolean) if (arg) 1 else 0 else arg)
                stmt.execute(); affected = stmt.updateCount.toLong().coerceAtLeast(0L)
            }
        }
        override fun execInsert(sql: String, vararg args: Any?): Long {
            exec(sql, *args); return query("SELECT last_insert_rowid()") { it.long(0) }.single()
        }
        override fun <T> query(sql: String, vararg args: Any?, map: (SqlRow) -> T): List<T> =
            connection.prepareStatement(sql).use { stmt ->
                for ((index, arg) in args.withIndex()) stmt.setObject(index + 1, if (arg is Boolean) if (arg) 1 else 0 else arg)
                stmt.executeQuery().use { result -> buildList { while (result.next()) add(map(Row(result))) } }
            }
        private class Row(private val result: ResultSet) : SqlRow {
            override fun long(i: Int) = result.getLong(i + 1)
            override fun string(i: Int): String = result.getString(i + 1)
            override fun isNull(i: Int) = result.getObject(i + 1) == null
            override fun double(i: Int) = result.getDouble(i + 1)
        }
    }
}
