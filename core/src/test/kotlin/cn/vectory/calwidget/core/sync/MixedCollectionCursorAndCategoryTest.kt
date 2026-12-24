package cn.vectory.calwidget.core.sync

import cn.vectory.calwidget.core.caldav.CalDavClient
import cn.vectory.calwidget.core.caldav.DavResponse
import cn.vectory.calwidget.core.ical.DefaultIcsEditor
import cn.vectory.calwidget.core.model.Account
import cn.vectory.calwidget.core.model.Calendar
import cn.vectory.calwidget.core.storage.AccountRepository
import cn.vectory.calwidget.core.storage.CalendarRepository
import cn.vectory.calwidget.core.storage.CollectionResourceIndexRepository
import cn.vectory.calwidget.core.storage.EventRepository
import cn.vectory.calwidget.core.storage.JdbcSqlDatabase
import cn.vectory.calwidget.core.storage.OutboxRepository
import cn.vectory.calwidget.core.storage.ResourceComponentKind
import cn.vectory.calwidget.core.storage.SchemaMigrator
import cn.vectory.calwidget.core.storage.TodoRepository
import cn.vectory.calwidget.core.storage.TodoOutboxRepository
import cn.vectory.calwidget.core.storage.TodoRecurrenceOpRepository
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneOffset

@OptIn(ExperimentalCoroutinesApi::class)
class MixedCollectionCursorAndCategoryTest {

    private val creds = CalDavCredentials("https://example.test/dav/", "u", "p")
    private val calUrl = "/dav/work/"
    private val eventIcs = "BEGIN:VCALENDAR\r\nVERSION:2.0\r\nBEGIN:VEVENT\r\nUID:e1\r\nDTSTAMP:20261220T000000Z\r\nDTSTART:20261221T090000Z\r\nDTEND:20261221T100000Z\r\nSUMMARY:Event 1\r\nEND:VEVENT\r\nEND:VCALENDAR\r\n"
    private val todoIcs = "BEGIN:VCALENDAR\r\nVERSION:2.0\r\nBEGIN:VTODO\r\nUID:t1\r\nDTSTAMP:20261220T000000Z\r\nSUMMARY:Todo 1\r\nSTATUS:NEEDS-ACTION\r\nEND:VTODO\r\nEND:VCALENDAR\r\n"
    private val mixedIcs = "BEGIN:VCALENDAR\r\nVERSION:2.0\r\nBEGIN:VEVENT\r\nUID:m1\r\nDTSTAMP:20261220T000000Z\r\nDTSTART:20261221T090000Z\r\nDTEND:20261221T100000Z\r\nSUMMARY:M\r\nEND:VEVENT\r\nBEGIN:VTODO\r\nUID:m1\r\nDTSTAMP:20261220T000000Z\r\nSUMMARY:M\r\nEND:VTODO\r\nEND:VCALENDAR\r\n"

    private class ScriptedDavClient(
        override val serverUrl: String = "https://example.test/dav/",
        var onReport: suspend (url: String, body: String) -> DavResponse = { url, _ -> DavResponse(500, emptyMap(), "", url) },
        var ctag: String = "c1",
        var token: String = "tok-1",
    ) : CalDavClient {
        var reportCalls = 0
        val reportBodies = mutableListOf<String>()

        override suspend fun options(url: String): DavResponse = DavResponse(200, emptyMap(), "", url)

        override suspend fun propfind(url: String, depth: Int, body: String?): DavResponse {
            val xml = when {
                body?.contains("getctag") == true -> """
                    <d:multistatus xmlns:d="DAV:" xmlns:cs="http://calendarserver.org/ns/">
                      <d:response><d:href>$url</d:href><d:propstat><d:prop>
                        <cs:getctag>$ctag</cs:getctag><d:sync-token>$token</d:sync-token>
                      </d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response>
                    </d:multistatus>
                """.trimIndent()
                else -> """
                    <d:multistatus xmlns:d="DAV:" xmlns:c="urn:ietf:params:xml:ns:caldav">
                      <d:response><d:href>/dav/work/</d:href><d:propstat><d:prop>
                        <d:resourcetype><d:collection/><c:calendar/></d:resourcetype>
                        <d:displayname>Work</d:displayname>
                        <d:sync-token>$token</d:sync-token>
                        <c:supported-calendar-component-set><c:comp name="VEVENT"/><c:comp name="VTODO"/></c:supported-calendar-component-set>
                      </d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response>
                    </d:multistatus>
                """.trimIndent()
            }
            return DavResponse(207, emptyMap(), xml, url)
        }

        override suspend fun report(url: String, body: String, depth: Int): DavResponse {
            reportCalls++
            reportBodies += body
            return onReport(url, body)
        }

        override suspend fun get(url: String): DavResponse = DavResponse(404, emptyMap(), "", url)
        override suspend fun put(url: String, body: String, contentType: String, ifMatchEtag: String?, ifNoneMatchAny: Boolean): DavResponse =
            DavResponse(500, emptyMap(), "", url)
        override suspend fun delete(url: String, ifMatchEtag: String?): DavResponse = DavResponse(500, emptyMap(), "", url)
    }

    private fun seedDb(
        eventsEnabled: Boolean = true,
        todosEnabled: Boolean = false,
        eventsInitialized: Boolean = true,
        todosInitialized: Boolean = false,
        ctag: String? = "c1",
        syncToken: String? = "tok-1",
    ): JdbcSqlDatabase {
        val db = JdbcSqlDatabase(":memory:")
        SchemaMigrator.migrate(db)
        AccountRepository(db) { 100L }.upsert(Account(Account.SINGLE_ACCOUNT_ID, creds.serverUrl, "u", "u", null, null, 100L, 100L))
        CalendarRepository(db) { 100L }.upsert(
            Calendar(
                id = "work",
                accountId = Account.SINGLE_ACCOUNT_ID,
                remoteUrl = calUrl,
                displayName = "Work",
                remoteColor = null,
                localColor = null,
                isVisible = true,
                isLocalReadonly = false,
                remoteReadonly = false,
                supportsSyncToken = true,
                ctag = ctag,
                syncToken = syncToken,
                sortOrder = 0,
                updatedAtMs = 100L,
                declaredComponents = Calendar.DeclaredComponents.BOTH,
                eventsEnabled = eventsEnabled,
                todosEnabled = todosEnabled,
                eventsInitialized = eventsInitialized,
                todosInitialized = todosInitialized,
            ),
        )
        return db
    }

    @Test
    fun syncCoordinatorMergesCategoriesAcrossQueuedRequests() = runTest {
        val startedFirst = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        val received = mutableListOf<Set<SyncCategory>>()
        val engine = object : SyncEngine {
            override suspend fun sync(credentials: CalDavCredentials, forceFullPull: Boolean): SyncReport = SyncReport()
            override suspend fun sync(request: SyncRequest): SyncReport {
                received += request.categories
                if (received.size == 1) {
                    startedFirst.complete(Unit)
                    gate.await()
                }
                return SyncReport()
            }
        }
        val coordinator = SyncCoordinator(engine, backgroundScope)
        val first = async { coordinator.syncNow(creds, categories = setOf(SyncCategory.EVENTS)) }
        startedFirst.await()
        coordinator.requestSync(creds, categories = setOf(SyncCategory.CONTACTS))
        val second = async { coordinator.syncNow(creds, categories = setOf(SyncCategory.TODOS)) }
        runCurrent()
        gate.complete(Unit)
        first.await()
        second.await()
        // 第一批已在途执行 EVENTS，后两条合并为 {CONTACTS, TODOS}，绝不丢失任一类别
        assertEquals(listOf(setOf(SyncCategory.EVENTS), setOf(SyncCategory.CONTACTS, SyncCategory.TODOS)), received)
    }

    @Test
    fun syncEngineSkipsEventsWhenOnlyContactsRequested() = runBlocking {
        seedDb().use { db ->
            val client = ScriptedDavClient()
            val engine = DefaultSyncEngine(
                client,
                CalendarRepository(db),
                EventRepository(db, DefaultIcsEditor(), ZoneOffset.UTC),
                OutboxRepository(db),
                zoneProvider = { ZoneOffset.UTC },
            )
            val report = engine.sync(SyncRequest(creds, categories = setOf(SyncCategory.CONTACTS)))
            assertEquals(0, report.pulledCalendars)
            assertEquals(0, client.reportCalls)
            assertTrue(report.categoryResults[SyncCategory.EVENTS]?.skipped == true)
            assertTrue(report.categoryResults[SyncCategory.CONTACTS]?.skipped == true)
        }
    }

    @Test
    fun mixedCollectionDoesNotFastSkipWhileTodosUninitializedAndIndexesAllKinds() = runBlocking {
        seedDb(eventsEnabled = true, todosEnabled = true, eventsInitialized = true, todosInitialized = false).use { db ->
            val reportXml = """
                <d:multistatus xmlns:d="DAV:" xmlns:c="urn:ietf:params:xml:ns:caldav">
                  <d:response><d:href>/dav/work/e1.ics</d:href><d:propstat><d:prop><d:getetag>"et1"</d:getetag><c:calendar-data>$eventIcs</c:calendar-data></d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response>
                  <d:response><d:href>/dav/work/t1.ics</d:href><d:propstat><d:prop><d:getetag>"tt1"</d:getetag><c:calendar-data>$todoIcs</c:calendar-data></d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response>
                  <d:response><d:href>/dav/work/m1.ics</d:href><d:propstat><d:prop><d:getetag>"mt1"</d:getetag><c:calendar-data>$mixedIcs</c:calendar-data></d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response>
                  <d:sync-token>tok-2</d:sync-token>
                </d:multistatus>
            """.trimIndent()
            val client = ScriptedDavClient(onReport = { url, _ -> DavResponse(207, emptyMap(), reportXml, url) }, ctag = "c2", token = "tok-2")
            val calendars = CalendarRepository(db)
            val engine = DefaultSyncEngine(
                client, calendars, EventRepository(db, DefaultIcsEditor(), ZoneOffset.UTC), OutboxRepository(db),
                zoneProvider = { ZoneOffset.UTC },
            )
            val report = engine.sync(creds)
            assertEquals(0, report.skippedByCtag)
            assertEquals(1, client.reportCalls)
            // P1-2：有启用通道未初始化时，必须以空 token 发起全量拉取，且不得推进共享物理集合游标
            assertFalse("uninitialized channel must send empty sync-token", client.reportBodies.single().contains("tok-1"))
            val index = CollectionResourceIndexRepository(db)
            assertEquals(ResourceComponentKind.VEVENT, index.get("work", "/dav/work/e1.ics")?.componentKind)
            assertEquals(ResourceComponentKind.VTODO, index.get("work", "/dav/work/t1.ics")?.componentKind)
            assertEquals(ResourceComponentKind.MIXED_UNSUPPORTED, index.get("work", "/dav/work/m1.ics")?.componentKind)
            // MIXED_UNSUPPORTED 与 VTODO 不得进入普通 events 表
            assertEquals(listOf("e1"), EventRepository(db, DefaultIcsEditor(), ZoneOffset.UTC).listByCalendar("work").map { it.uid })
            val after = calendars.get("work")!!
            assertFalse(after.todosInitialized)
            assertEquals("c1", after.ctag)
            assertEquals("tok-1", after.syncToken)
        }
    }

    @Test
    fun unknownBodylessDeleteOnActiveMixedCollectionPersistsFullReconcile() = runBlocking {
        seedDb(eventsEnabled = true, todosEnabled = true, eventsInitialized = true, todosInitialized = true, ctag = "c1", syncToken = "tok-1").use { db ->
            val reportXml = """
                <d:multistatus xmlns:d="DAV:" xmlns:c="urn:ietf:params:xml:ns:caldav">
                  <d:response><d:href>/dav/work/mystery.ics</d:href><d:status>HTTP/1.1 404 Not Found</d:status></d:response>
                  <d:sync-token>tok-2</d:sync-token>
                </d:multistatus>
            """.trimIndent()
            val client = ScriptedDavClient(onReport = { url, _ -> DavResponse(207, emptyMap(), reportXml, url) }, ctag = "c2", token = "tok-2")
            val calendars = CalendarRepository(db)
            val engine = DefaultSyncEngine(
                client, calendars, EventRepository(db, DefaultIcsEditor(), ZoneOffset.UTC), OutboxRepository(db),
                zoneProvider = { ZoneOffset.UTC },
            )
            engine.sync(creds)
            val after = calendars.get("work")!!
            assertEquals(null, after.ctag)
            assertEquals(null, after.syncToken)
            assertFalse(after.eventsInitialized)
            // 第二轮确认确实发起了空 token 全量重对账（而非重复消费旧 tok-1）
            client.onReport = { url, _ -> DavResponse(207, emptyMap(), """<d:multistatus xmlns:d="DAV:"><d:sync-token>tok-3</d:sync-token></d:multistatus>""", url) }
            engine.sync(creds)
            assertFalse(client.reportBodies.last().contains("tok-1"))
        }
    }

    @Test
    fun abaToggleFromUninitializedStateRejectsStalePullViaChannelRevision() = runBlocking {
        seedDb(eventsEnabled = true, todosEnabled = true, eventsInitialized = true, todosInitialized = false, ctag = "c1", syncToken = "tok-1").use { db ->
            val calendars = CalendarRepository(db)
            val events = EventRepository(db, DefaultIcsEditor(), ZoneOffset.UTC)
            events.upsertFromRemote("work", "e1", "/dav/work/e1.ics", "\"v1\"", eventIcs, ZoneOffset.UTC)
            val client = ScriptedDavClient(
                onReport = { url, _ ->
                    // 完整 ABA：起点 todosEnabled=true, todosInitialized=false，拉取期间关→开回到同一组 6 字段，仅 channel_revision 递增
                    calendars.updateChannelFlags("work", eventsEnabled = true, todosEnabled = false)
                    calendars.updateChannelFlags("work", eventsEnabled = true, todosEnabled = true)
                    DavResponse(207, emptyMap(), """<d:multistatus xmlns:d="DAV:"><d:sync-token>tok-2</d:sync-token></d:multistatus>""", url)
                },
                ctag = "c2",
                token = "tok-2",
            )
            val engine = DefaultSyncEngine(
                client, calendars, EventRepository(db, DefaultIcsEditor(), ZoneOffset.UTC), OutboxRepository(db),
                zoneProvider = { ZoneOffset.UTC },
            )
            val report = engine.sync(creds)
            assertEquals(0, report.pulledCalendars)
            val after = calendars.get("work")!!
            assertEquals("c1", after.ctag)
            assertEquals("tok-1", after.syncToken)
            assertFalse(after.todosInitialized)
            assertEquals(2L, after.channelRevision)
            assertEquals(1, events.listByCalendar("work").size)
        }
    }

    @Test
    fun invalidTokenFollowedBy405FallbackClearsTokenSafelyAndCommitsCalendarQuery() = runBlocking {
        seedDb(eventsEnabled = true, todosEnabled = false, eventsInitialized = true, todosInitialized = false, ctag = "c1", syncToken = "tok-stale").use { db ->
            val calendars = CalendarRepository(db)
            var call = 0
            val client = ScriptedDavClient(
                onReport = { url, _ ->
                    when (++call) {
                        1 -> DavResponse(403, emptyMap(), "", url) // 旧 token 失效 → CAS 清空库内 sync_token
                        2 -> DavResponse(405, emptyMap(), "", url) // 空 token 重试返回 405 → 退回 calendar-query
                        else -> DavResponse(207, emptyMap(), """<d:multistatus xmlns:d="DAV:"/>""", url)
                    }
                },
                ctag = "c2",
                token = "tok-2",
            )
            val engine = DefaultSyncEngine(
                client, calendars, EventRepository(db, DefaultIcsEditor(), ZoneOffset.UTC), OutboxRepository(db),
                zoneProvider = { ZoneOffset.UTC },
            )
            val report = engine.sync(creds)
            assertEquals(1, report.pulledCalendars)
            val after = calendars.get("work")!!
            assertFalse(after.supportsSyncToken)
            assertEquals(null, after.syncToken)
            assertEquals("c2", after.ctag)
        }
    }

    @Test
    fun invalidTokenClearedWithoutNewTokenStaysNullInsteadOfResurrectingStaleToken() = runBlocking {
        seedDb(eventsEnabled = true, todosEnabled = false, eventsInitialized = true, todosInitialized = false, ctag = "c1", syncToken = "tok-stale").use { db ->
            val calendars = CalendarRepository(db)
            var call = 0
            val client = ScriptedDavClient(
                onReport = { url, _ ->
                    when (++call) {
                        1 -> DavResponse(403, emptyMap(), "", url)
                        else -> DavResponse(207, emptyMap(), """<d:multistatus xmlns:d="DAV:"/>""", url)
                    }
                },
                ctag = "c2",
                token = "",
            )
            val engine = DefaultSyncEngine(
                client, calendars, EventRepository(db, DefaultIcsEditor(), ZoneOffset.UTC), OutboxRepository(db),
                zoneProvider = { ZoneOffset.UTC },
            )
            engine.sync(creds)
            val after = calendars.get("work")!!
            assertEquals(null, after.syncToken)
        }
    }

    @Test
    fun skippedTodoChannelPreservesIndexOnDeleteAndFullReconcile() = runBlocking {
        seedDb(eventsEnabled = true, todosEnabled = false, eventsInitialized = true, todosInitialized = false, ctag = "c1", syncToken = "tok-1").use { db ->
            val calendars = CalendarRepository(db)
            val index = CollectionResourceIndexRepository(db)
            index.upsert("work", "/dav/work/old-todo.ics", ResourceComponentKind.VTODO, "\"t0\"")
            index.upsert("work", "/dav/work/%61.ics", ResourceComponentKind.VTODO, "\"a0\"")
            val deleteXml = """
                <d:multistatus xmlns:d="DAV:" xmlns:c="urn:ietf:params:xml:ns:caldav">
                  <d:response><d:href>/dav/work/a.ics</d:href><d:status>HTTP/1.1 404 Not Found</d:status></d:response>
                  <d:sync-token>tok-2</d:sync-token>
                </d:multistatus>
            """.trimIndent()
            val client = ScriptedDavClient(onReport = { url, _ -> DavResponse(207, emptyMap(), deleteXml, url) }, ctag = "c2", token = "tok-2")
            val engine = DefaultSyncEngine(
                client, calendars, EventRepository(db, DefaultIcsEditor(), ZoneOffset.UTC), OutboxRepository(db),
                zoneProvider = { ZoneOffset.UTC },
            )
            engine.sync(creds)
            assertEquals(ResourceComponentKind.VTODO, index.get("work", "/dav/work/%61.ics")?.componentKind)
            assertEquals(ResourceComponentKind.VTODO, index.get("work", "/dav/work/old-todo.ics")?.componentKind)
            // 未参与的待办通道保留索引，即使本轮是全量。
            client.onReport = { url, _ -> DavResponse(207, emptyMap(), """<d:multistatus xmlns:d="DAV:"><d:sync-token>tok-3</d:sync-token></d:multistatus>""", url) }
            engine.sync(creds, forceFullPull = true)
            assertEquals(ResourceComponentKind.VTODO, index.get("work", "/dav/work/old-todo.ics")?.componentKind)
        }
    }
    @Test
    fun fullReportLiveMemberWinsOverHistoricalTombstone() = runBlocking {
        for (liveFirst in listOf(true, false)) seedDb(ctag = "old", syncToken = null).use { db ->
            val live = """<d:response><d:href>/dav/work/e1.ics</d:href><d:propstat><d:prop><d:getetag>"v1"</d:getetag><c:calendar-data>$eventIcs</c:calendar-data></d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response>"""
            val dead = """<d:response><d:href>/dav/work/%65%31.ics</d:href><d:status>HTTP/1.1 404 Not Found</d:status></d:response>"""
            val entries = if (liveFirst) live + dead else dead + live
            val xml = """<d:multistatus xmlns:d="DAV:" xmlns:c="urn:ietf:params:xml:ns:caldav">$entries<d:sync-token>tok-2</d:sync-token></d:multistatus>"""
            val client = ScriptedDavClient(onReport = { url, _ -> DavResponse(207, emptyMap(), xml, url) }, ctag = "c2", token = "tok-2")
            val events = EventRepository(db, DefaultIcsEditor(), ZoneOffset.UTC)
            val engine = DefaultSyncEngine(client, CalendarRepository(db), events, OutboxRepository(db), zoneProvider = { ZoneOffset.UTC })
            val report = engine.sync(creds)
            assertTrue(report.errors.isEmpty())
            assertEquals(1, events.listByCalendar("work").size)
        }
    }

    @Test
    fun unsupportedSyncUsesSeparateUnfilteredTodoQuery() = runBlocking {
        seedDb(eventsEnabled = true, todosEnabled = true, eventsInitialized = false, todosInitialized = false, ctag = null, syncToken = null).use { db ->
            val empty = """<d:multistatus xmlns:d="DAV:"/>"""
            val client = ScriptedDavClient(onReport = { url, body ->
                if (body.contains("sync-collection")) DavResponse(405, emptyMap(), "", url)
                else DavResponse(207, emptyMap(), empty, url)
            })
            val calendars = CalendarRepository(db)
            val todos = TodoRepository(db)
            val todoOutbox = TodoOutboxRepository(db)
            val ops = TodoRecurrenceOpRepository(db)
            val todoSync = TodoSyncEngine(client = client, db = db, calendars = calendars, todos = todos,
                outbox = todoOutbox, recurrenceOps = ops,
                advancer = VTodoRecurrenceAdvancer(db, calendars, todos, todoOutbox, ops))
            val engine = DefaultSyncEngine(client, calendars, EventRepository(db, DefaultIcsEditor(), ZoneOffset.UTC),
                OutboxRepository(db), zoneProvider = { ZoneOffset.UTC }, todoSync = todoSync)
            val report = engine.sync(SyncRequest(creds, categories = setOf(SyncCategory.EVENTS, SyncCategory.TODOS)))
            assertTrue(report.errors.isEmpty())
            val queries = client.reportBodies.filter { it.contains("calendar-query") }
            assertEquals(2, queries.size)
            assertTrue(queries[0].contains("VEVENT") && queries[0].contains("time-range"))
            assertTrue(queries[1].contains("VTODO") && !queries[1].contains("time-range"))
            assertTrue(calendars.get("work")!!.todosInitialized)
        }
    }

    @Test
    fun sweepGuardRejectsFreezeAccountReplacementAndChannelAba() {
        seedDb().use { db ->
            val calendars = CalendarRepository(db)
            fun snapshot() = calendars.capturePullSweepSnapshot(calendars.get("work")!!)!!
            var swept = 0
            val aba = snapshot()
            calendars.updateChannelFlags("work", false, false)
            calendars.updateChannelFlags("work", true, false)
            assertFalse(calendars.withPullSweepSnapshot(aba, "tok-1") { swept++ })
            val account = snapshot()
            db.transaction { it.exec("UPDATE accounts SET account_generation = account_generation + 1 WHERE id = ?", Account.SINGLE_ACCOUNT_ID) }
            assertFalse(calendars.withPullSweepSnapshot(account, "tok-1") { swept++ })
            val frozen = snapshot()
            calendars.markRemoteMissing("work", true)
            assertFalse(calendars.withPullSweepSnapshot(frozen, "tok-1") { swept++ })
            assertEquals(0, swept)
        }
    }

}
