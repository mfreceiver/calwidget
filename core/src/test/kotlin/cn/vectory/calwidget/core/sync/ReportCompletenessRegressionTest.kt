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
class ReportCompletenessRegressionTest {

    private val creds = CalDavCredentials("https://example.test/dav/", "u", "p")
    private val calUrl = "/dav/work/"
    private val eventIcs = "BEGIN:VCALENDAR\r\nVERSION:2.0\r\nBEGIN:VEVENT\r\nUID:e1\r\nDTSTAMP:20261220T000000Z\r\nDTSTART:20261221T090000Z\r\nDTEND:20261221T100000Z\r\nSUMMARY:Event 1\r\nEND:VEVENT\r\nEND:VCALENDAR\r\n"
    private val todoIcs = "BEGIN:VCALENDAR\r\nVERSION:2.0\r\nBEGIN:VTODO\r\nUID:t1\r\nDTSTAMP:20261220T000000Z\r\nSUMMARY:Todo 1\r\nSTATUS:NEEDS-ACTION\r\nEND:VTODO\r\nEND:VCALENDAR\r\n"
    private val mixedIcs = "BEGIN:VCALENDAR\r\nVERSION:2.0\r\nBEGIN:VEVENT\r\nUID:m1\r\nDTSTAMP:20261220T000000Z\r\nDTSTART:20261221T090000Z\r\nDTEND:20261221T100000Z\r\nSUMMARY:M\r\nEND:VEVENT\r\nBEGIN:VTODO\r\nUID:m1\r\nDTSTAMP:20261220T000000Z\r\nSUMMARY:M\r\nEND:VTODO\r\nEND:VCALENDAR\r\n"

    private class ScriptedDavClient(
        override val serverUrl: String = "https://example.test/dav/",
        var onReport: suspend (url: String, body: String) -> DavResponse = { url, _ -> DavResponse(500, emptyMap(), "", url) },
        var onGet: suspend (String) -> DavResponse = { url -> DavResponse(404, emptyMap(), "", url) },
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

        override suspend fun get(url: String): DavResponse = onGet(url)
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

    private fun report(vararg members: String) = """<d:multistatus xmlns:d="DAV:" xmlns:c="urn:ietf:params:xml:ns:caldav">${members.joinToString("")}<d:sync-token>tok-2</d:sync-token></d:multistatus>"""
    private fun deleted(href: String) = """<d:response><d:href>$href</d:href><d:status>HTTP/1.1 404 Not Found</d:status></d:response>"""
    private fun member(href: String, body: String) = """<d:response><d:href>$href</d:href><d:propstat><d:prop><c:calendar-data>$body</c:calendar-data></d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response>"""

    @Test fun incrementalAliasTombstoneRequiresFullReconciliationAndReplayPreservesLiveRow() = runBlocking {
        seedDb().use { db ->
            val events = EventRepository(db, DefaultIcsEditor(), ZoneOffset.UTC)
            events.upsertFromRemote("work", "e1", "/dav/work/a@b.ics", "\"v1\"", eventIcs, ZoneOffset.UTC)
            val client = ScriptedDavClient(ctag = "c2", token = "tok-2", onReport = { url, _ ->
                DavResponse(207, emptyMap(), report(deleted("/dav/work/a%40b.ics")), url)
            })
            val calendars = CalendarRepository(db)
            val engine = DefaultSyncEngine(client, calendars, events, OutboxRepository(db), zoneProvider = { ZoneOffset.UTC })
            engine.sync(creds)
            assertEquals(1, events.listByCalendar("work").size)
            assertEquals(null, calendars.get("work")!!.syncToken)
            client.onReport = { url, _ -> DavResponse(207, emptyMap(), report(deleted("/dav/work/a%40b.ics"), member("/dav/work/a@b.ics", eventIcs)), url) }
            engine.sync(creds)
            engine.sync(creds)
            assertEquals(listOf("/dav/work/a@b.ics"), events.listByCalendar("work").map { it.remoteHref })
            assertFalse(client.reportBodies[1].contains("tok-1"))
        }
    }

    @Test fun blankBodyMustBeReadBeforeTombstonesAndFullSweepAndReplay() = runBlocking {
        seedDb(syncToken = null, ctag = "c1").use { db ->
            val events = EventRepository(db, DefaultIcsEditor(), ZoneOffset.UTC)
            events.upsertFromRemote("work", "e1", "/dav/work/a@b.ics", "\"v1\"", eventIcs, ZoneOffset.UTC)
            val xml = report(deleted("/dav/work/a@b.ics"), member("/dav/work/other.ics", "   "))
            var gets = 0
            val client = ScriptedDavClient(ctag = "c2", token = "tok-2", onReport = { url, _ -> DavResponse(207, emptyMap(), xml, url) },
                onGet = { url -> gets++; DavResponse(503, emptyMap(), "", url) })
            val calendars = CalendarRepository(db)
            val engine = DefaultSyncEngine(client, calendars, events, OutboxRepository(db), zoneProvider = { ZoneOffset.UTC })
            engine.sync(creds)
            assertEquals(1, gets)
            assertEquals(1, events.listByCalendar("work").size)
            assertEquals(null, calendars.get("work")!!.syncToken)
            client.onGet = { url -> gets++; DavResponse(200, emptyMap(), eventIcs.replace("UID:e1", "UID:e2"), url) }
            client.onReport = { url, _ -> DavResponse(207, emptyMap(), report(member("/dav/work/a@b.ics", eventIcs), member("/dav/work/other.ics", " ")), url) }
            engine.sync(creds)
            engine.sync(creds)
            assertEquals(2, events.listByCalendar("work").size)
            assertEquals("tok-2", calendars.get("work")!!.syncToken)
        }
    }
    @Test fun failedTodoQueryReadBlocksEventDeletionUntilBothQueriesComplete() = runBlocking {
        seedDb(eventsEnabled = true, todosEnabled = true, eventsInitialized = true, todosInitialized = true).use { db ->
            val calendars = CalendarRepository(db)
            val events = EventRepository(db, DefaultIcsEditor(), ZoneOffset.UTC)
            events.upsertFromRemote("work", "e1", "/dav/work/e1.ics", "\"v1\"", eventIcs, ZoneOffset.UTC)
            var successfulRead = false
            val client = ScriptedDavClient(ctag = "c2", token = "tok-2", onReport = { url, body ->
                when {
                    body.contains("sync-collection") -> DavResponse(405, emptyMap(), "", url)
                    body.contains("VEVENT") -> DavResponse(207, emptyMap(), report(deleted("/dav/work/e1.ics")), url)
                    else -> DavResponse(207, emptyMap(), report(member("/dav/work/t1.ics", " ")), url)
                }
            }, onGet = { url -> if (successfulRead) DavResponse(200, emptyMap(), todoIcs, url) else DavResponse(503, emptyMap(), "", url) })
            val todos = TodoRepository(db)
            val outbox = TodoOutboxRepository(db)
            val ops = TodoRecurrenceOpRepository(db)
            val todoSync = TodoSyncEngine(client = client, db = db, calendars = calendars, todos = todos,
                outbox = outbox, recurrenceOps = ops, advancer = VTodoRecurrenceAdvancer(db, calendars, todos, outbox, ops))
            val engine = DefaultSyncEngine(client, calendars, events, OutboxRepository(db), zoneProvider = { ZoneOffset.UTC }, todoSync = todoSync)
            val request = SyncRequest(creds, categories = setOf(SyncCategory.EVENTS, SyncCategory.TODOS))
            engine.sync(request)
            assertEquals(1, events.listByCalendar("work").size)
            assertEquals("tok-1", calendars.get("work")!!.syncToken)
            successfulRead = true
            engine.sync(request)
            engine.sync(request)
            assertTrue(events.listByCalendar("work").isEmpty())
            assertEquals(1, todos.listByCalendar("work").size)
        }
    }

    @Test fun redirectedSupplementalGetDoesNotAuthorizeDeletion() = runBlocking {
        seedDb(syncToken = null).use { db ->
            val events = EventRepository(db, DefaultIcsEditor(), ZoneOffset.UTC)
            events.upsertFromRemote("work", "e1", "/dav/work/e1.ics", "\"v1\"", eventIcs, ZoneOffset.UTC)
            val client = ScriptedDavClient(ctag = "c2", token = "tok-2", onReport = { url, _ ->
                DavResponse(207, emptyMap(), report(deleted("/dav/work/e1.ics"), member("/dav/work/other.ics", " ")), url)
            }, onGet = { url -> DavResponse(200, emptyMap(), eventIcs, url.replace("other.ics", "e1.ics")) })
            val calendars = CalendarRepository(db)
            val engine = DefaultSyncEngine(client, calendars, events, OutboxRepository(db), zoneProvider = { ZoneOffset.UTC })
            repeat(2) { engine.sync(creds) }
            assertEquals(1, events.listByCalendar("work").size)
            assertEquals(null, calendars.get("work")!!.syncToken)
        }
    }

    @Test fun incrementalTodoAliasTombstonePreservesLiteralMemberAcrossFullReplay() = runBlocking {
        seedDb(eventsEnabled = false, todosEnabled = true, todosInitialized = true).use { db ->
            val calendars = CalendarRepository(db)
            val todos = TodoRepository(db)
            todos.upsertFromRemote("work", "t1", "/dav/work/a@b.ics", "\"v1\"", todoIcs, "fingerprint")
            val client = ScriptedDavClient(ctag = "c2", token = "tok-2", onReport = { url, _ ->
                DavResponse(207, emptyMap(), report(deleted("/dav/work/a%40b.ics")), url)
            })
            val outbox = TodoOutboxRepository(db)
            val ops = TodoRecurrenceOpRepository(db)
            val todoSync = TodoSyncEngine(client = client, db = db, calendars = calendars, todos = todos,
                outbox = outbox, recurrenceOps = ops, advancer = VTodoRecurrenceAdvancer(db, calendars, todos, outbox, ops))
            val engine = DefaultSyncEngine(client, calendars, EventRepository(db, DefaultIcsEditor(), ZoneOffset.UTC),
                OutboxRepository(db), zoneProvider = { ZoneOffset.UTC }, todoSync = todoSync)
            val request = SyncRequest(creds, categories = setOf(SyncCategory.TODOS))
            engine.sync(request)
            assertEquals(1, todos.listByCalendar("work").size)
            assertEquals(null, calendars.get("work")!!.syncToken)
            client.onReport = { url, _ -> DavResponse(207, emptyMap(), report(deleted("/dav/work/a%40b.ics"), member("/dav/work/a@b.ics", todoIcs)), url) }
            engine.sync(request)
            engine.sync(request)
            assertEquals(listOf("/dav/work/a@b.ics"), todos.listByCalendar("work").map { it.remoteHref })
        }
    }

}
