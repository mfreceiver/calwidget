package cn.vectory.calwidget.ui.settings

import cn.vectory.calwidget.core.caldav.CalendarDiscovery
import cn.vectory.calwidget.core.caldav.CalDavCredentials
import cn.vectory.calwidget.core.caldav.DiscoveredCalendar
import cn.vectory.calwidget.core.caldav.DiscoveryFailure
import cn.vectory.calwidget.core.caldav.DiscoveryOutcome
import cn.vectory.calwidget.core.caldav.DiscoveryResult
import cn.vectory.calwidget.core.caldav.RemoteCalendarComponents
import cn.vectory.calwidget.core.model.AppSettings
import cn.vectory.calwidget.core.model.Calendar.DeclaredComponents
import cn.vectory.calwidget.core.model.PendingTodoListCreate
import cn.vectory.calwidget.core.model.TodoCompat
import cn.vectory.calwidget.core.sync.SyncCoordinator
import cn.vectory.calwidget.core.sync.SyncEngine
import cn.vectory.calwidget.core.sync.SyncReport
import cn.vectory.calwidget.core.sync.TodoListSettings
import cn.vectory.calwidget.data.credential.CredentialStore
import cn.vectory.calwidget.data.credential.StoredCredentials
import cn.vectory.calwidget.fixtures.OccurrenceStore
import cn.vectory.calwidget.fixtures.calendar
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

private class FakeCredentials(var value: StoredCredentials?) : CredentialStore {
    override fun get(): StoredCredentials? = value
    override fun save(credentials: StoredCredentials) { value = credentials }
    override fun clear() { value = null }
}

private class FakeDiscovery(private val respond: suspend (String, String, String) -> DiscoveryOutcome) : CalendarDiscovery {
    var calls = 0
    val arguments = mutableListOf<Triple<String, String, String>>()

    override suspend fun discover(serverUrl: String, username: String, password: String): DiscoveryOutcome {
        calls++
        arguments += Triple(serverUrl, username, password)
        return respond(serverUrl, username, password)
    }
}

private class FakeTodoSettings(var value: AppSettings = AppSettings()) : TodoListSettings {
    override suspend fun current(): AppSettings = value
    override suspend fun compareAndSetPending(expected: PendingTodoListCreate?, next: PendingTodoListCreate?): Boolean =
        false
}

private class NoopSyncEngine : SyncEngine {
    override suspend fun sync(credentials: CalDavCredentials, forceFullPull: Boolean): SyncReport = SyncReport()
}

private fun discovered(
    href: String,
    name: String? = "远端",
    color: String? = null,
    writable: Boolean = true,
    declared: RemoteCalendarComponents = RemoteCalendarComponents.UNKNOWN,
) = DiscoveredCalendar(
    href = href,
    displayName = name,
    color = color,
    ctag = "ctag",
    syncToken = "sync",
    remoteWritable = writable,
    declaredComponents = declared,
)

private fun result(vararg calendars: DiscoveredCalendar) = DiscoveryResult(
    principalUrl = "https://example.test/principals/user/",
    homeSetUrl = "https://example.test/user/",
    calendars = calendars.toList(),
    route = DiscoveryResult.Route.WELL_KNOWN_CHAIN,
)

class CalendarRediscoveryTest {

    @Test
    fun `无凭据返回 PATH 失败且不发起发现`() = runTest {
        val store = OccurrenceStore()
        val discovery = FakeDiscovery { _, _, _ -> DiscoveryOutcome.Success(result()) }
        val rediscovery = CalendarRediscovery(
            FakeCredentials(null), discovery, store.calendars, FakeTodoSettings(), SyncCoordinator(NoopSyncEngine(), backgroundScope),
        )

        val outcome = rediscovery.rediscover()

        assertTrue(outcome is DiscoveryOutcome.Failure)
        assertEquals(DiscoveryFailure.PATH, (outcome as DiscoveryOutcome.Failure).failure)
        assertEquals(0, discovery.calls)
        store.close()
    }

    @Test
    fun `重新发现共用合并入口：新行按类别开关、旧行合并元数据、冻结不解冻、pending 跳过`() = runTest {
        val store = OccurrenceStore()
        val existing = calendar("cal").copy(displayName = "旧名", declaredComponents = DeclaredComponents.UNKNOWN)
        store.calendars.upsert(existing)
        val frozen = calendar("frozen").copy(
            displayName = "旧冻结",
            remoteColor = "#111111",
            isLocalReadonly = true,
            remoteReadonly = true,
            declaredComponents = DeclaredComponents.VEVENT,
            eventsEnabled = false,
            todosEnabled = true,
            channelRevision = 3L,
            todoCompat = TodoCompat.LEGACY,
        )
        store.calendars.upsert(frozen)
        store.calendars.markRemoteMissing("frozen", true)
        val settings = FakeTodoSettings(
            AppSettings(
                calendarServerSyncEnabled = false,
                todosServerSyncEnabled = true,
                pendingTodoListCreate = PendingTodoListCreate("/user/pending/", "新建清单", 0L),
            ),
        )
        val credentials = FakeCredentials(StoredCredentials("https://example.test/", "user", "pw"))
        val discovery = FakeDiscovery { _, _, _ ->
            DiscoveryOutcome.Success(
                result(
                    discovered("/cal/", "改名", "#2F6BFF", declared = RemoteCalendarComponents.VEVENT),
                    discovered("/frozen/", "冻改名", "#222222", writable = false, declared = RemoteCalendarComponents.VTODO_ONLY),
                    discovered("/user/new-event/", declared = RemoteCalendarComponents.VEVENT),
                    discovered("/user/new-todo/", declared = RemoteCalendarComponents.VTODO_ONLY),
                    discovered("/user/pending/", declared = RemoteCalendarComponents.VTODO_ONLY),
                ),
            )
        }
        val rediscovery = CalendarRediscovery(
            credentials, discovery, store.calendars, settings, SyncCoordinator(NoopSyncEngine(), backgroundScope),
        )

        val outcome = rediscovery.rediscover()

        assertTrue(outcome is DiscoveryOutcome.Success)
        assertEquals(1, discovery.calls)
        assertEquals(Triple("https://example.test/", "user", "pw"), discovery.arguments.single())
        val rows = store.calendars.list()
        val merged = rows.single { it.id == "cal" }
        assertEquals("改名", merged.displayName)
        assertEquals("#2F6BFF", merged.remoteColor)
        assertEquals(DeclaredComponents.VEVENT, merged.declaredComponents)
        assertTrue(merged.eventsEnabled)
        assertFalse(merged.todosEnabled)
        assertEquals(0L, merged.channelRevision)

        val keptFrozen = rows.single { it.id == "frozen" }
        assertEquals("旧冻结", keptFrozen.displayName)
        assertEquals("#222222", keptFrozen.remoteColor)
        assertTrue(keptFrozen.remoteReadonly)
        assertTrue(keptFrozen.isLocalReadonly)
        assertEquals(DeclaredComponents.VEVENT, keptFrozen.declaredComponents)
        assertFalse(keptFrozen.eventsEnabled)
        assertTrue(keptFrozen.todosEnabled)
        assertEquals(3L, keptFrozen.channelRevision)
        assertEquals(TodoCompat.LEGACY, keptFrozen.todoCompat)

        val newEvent = rows.single { it.remoteUrl.endsWith("/user/new-event/") }
        assertEquals(DeclaredComponents.VEVENT, newEvent.declaredComponents)
        assertFalse(newEvent.eventsEnabled)
        assertFalse(newEvent.todosEnabled)
        assertEquals(TodoCompat.OFF, newEvent.todoCompat)

        val newTodo = rows.single { it.remoteUrl.endsWith("/user/new-todo/") }
        assertEquals(DeclaredComponents.VTODO_ONLY, newTodo.declaredComponents)
        assertFalse(newTodo.eventsEnabled)
        assertTrue(newTodo.todosEnabled)
        assertEquals(TodoCompat.OFF, newTodo.todoCompat)

        assertFalse(rows.any { it.remoteUrl.contains("/user/pending/") })
        store.close()
    }

    @Test
    fun `发现失败不合并本地日历`() = runTest {
        val store = OccurrenceStore()
        val before = store.calendars.list()
        val discovery = FakeDiscovery { _, _, _ ->
            DiscoveryOutcome.Failure(DiscoveryFailure.AUTH, "拒绝验证", httpStatus = 401)
        }
        val rediscovery = CalendarRediscovery(
            FakeCredentials(StoredCredentials("https://example.test/", "user", "pw")),
            discovery,
            store.calendars,
            FakeTodoSettings(),
            SyncCoordinator(NoopSyncEngine(), backgroundScope),
        )

        val outcome = rediscovery.rediscover()

        assertTrue(outcome is DiscoveryOutcome.Failure)
        assertEquals(1, discovery.calls)
        assertEquals(before.map { it.id }, store.calendars.list().map { it.id })
        store.close()
    }

    @Test
    fun `mergeDiscovered 返回新增数量且重复合并幂等`() = runTest {
        val store = OccurrenceStore()
        val settings = FakeTodoSettings(AppSettings(todosServerSyncEnabled = true))
        val rediscovery = CalendarRediscovery(
            FakeCredentials(StoredCredentials("https://example.test/", "user", "pw")),
            FakeDiscovery { _, _, _ -> error("不应触发发现") },
            store.calendars,
            settings,
            SyncCoordinator(NoopSyncEngine(), backgroundScope),
        )
        val discoveredResult = result(
            discovered("/user/list-a/", "待办 A", declared = RemoteCalendarComponents.VTODO_ONLY),
            discovered("/user/list-b/", "待办 B", declared = RemoteCalendarComponents.VTODO_ONLY),
        )

        assertEquals(2, rediscovery.mergeDiscovered(discoveredResult))
        assertEquals(0, rediscovery.mergeDiscovered(discoveredResult))

        val added = store.calendars.list().filter { it.remoteUrl.contains("/user/list-") }
        assertEquals(2, added.size)
        assertTrue(added.all { it.todosEnabled && !it.eventsEnabled })
        store.close()
    }

    @Test
    fun `rediscover 在排他锁内执行，与账户切换串行`() = runTest {
        val store = OccurrenceStore()
        val discovery = FakeDiscovery { _, _, _ -> DiscoveryOutcome.Success(result()) }
        val coordinator = SyncCoordinator(NoopSyncEngine(), backgroundScope)
        val rediscovery = CalendarRediscovery(
            FakeCredentials(StoredCredentials("https://example.test/", "user", "pw")),
            discovery,
            store.calendars,
            FakeTodoSettings(),
            coordinator,
        )
        val held = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val holder = launch(start = CoroutineStart.UNDISPATCHED) {
            coordinator.runExclusive {
                held.complete(Unit)
                release.await()
            }
        }
        held.await()

        var outcome: DiscoveryOutcome? = null
        val job = launch(start = CoroutineStart.UNDISPATCHED) { outcome = rediscovery.rediscover() }
        assertNull(outcome)
        assertEquals(0, discovery.calls)

        release.complete(Unit)
        holder.join()
        job.join()

        assertEquals(1, discovery.calls)
        assertTrue(outcome is DiscoveryOutcome.Success)
        store.close()
    }
}
