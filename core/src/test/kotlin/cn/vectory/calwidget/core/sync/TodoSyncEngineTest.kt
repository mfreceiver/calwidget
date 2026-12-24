package cn.vectory.calwidget.core.sync

import cn.vectory.calwidget.core.caldav.CalDavCredentials
import cn.vectory.calwidget.core.caldav.OkHttpCalDavClient
import cn.vectory.calwidget.core.ical.DefaultIcsEditor
import cn.vectory.calwidget.core.ical.VTodoEditor
import cn.vectory.calwidget.core.model.Account
import cn.vectory.calwidget.core.model.Calendar
import cn.vectory.calwidget.core.storage.AccountRepository
import cn.vectory.calwidget.core.storage.CalendarRepository
import cn.vectory.calwidget.core.storage.EventRepository
import cn.vectory.calwidget.core.storage.OutboxRepository
import cn.vectory.calwidget.core.storage.ResourceSyncStatus
import cn.vectory.calwidget.core.storage.SqlDatabase
import cn.vectory.calwidget.core.storage.TodoOutboxRepository
import cn.vectory.calwidget.core.storage.TodoRecurrenceOpRepository
import cn.vectory.calwidget.core.storage.TodoRecurrenceOpState
import cn.vectory.calwidget.core.storage.TodoRepository
import cn.vectory.calwidget.core.storage.openInMemorySchema
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.time.Instant
import java.time.ZoneOffset
import java.util.concurrent.TimeUnit

class TodoSyncEngineTest {

    private lateinit var server: MockWebServer
    private lateinit var db: SqlDatabase
    private lateinit var calendars: CalendarRepository
    private lateinit var events: EventRepository
    private lateinit var eventOutbox: OutboxRepository
    private lateinit var todos: TodoRepository
    private lateinit var todoOutbox: TodoOutboxRepository
    private lateinit var recurrenceOps: TodoRecurrenceOpRepository
    private lateinit var advancer: VTodoRecurrenceAdvancer
    private lateinit var todoSync: TodoSyncEngine
    private lateinit var syncEngine: DefaultSyncEngine
    private lateinit var creds: CalDavCredentials
    private lateinit var cal: Calendar

    private var handler: (RecordedRequest) -> MockResponse = { MockResponse().setResponseCode(404) }
    private val zone = ZoneOffset.UTC
    private val todoEditor = VTodoEditor()

    @Before
    fun setUp() {
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = handler(request)
        }
        server.start()
        val baseUrl = server.url("/dav/").toString()
        creds = CalDavCredentials(baseUrl, "u", "p")

        db = openInMemorySchema()
        AccountRepository(db).upsert(
            Account(Account.SINGLE_ACCOUNT_ID, baseUrl, "u", "u", null, null, 1L, 1L),
        )
        calendars = CalendarRepository(db)
        events = EventRepository(db, DefaultIcsEditor())
        eventOutbox = OutboxRepository(db)
        todos = TodoRepository(db)
        todoOutbox = TodoOutboxRepository(db)
        recurrenceOps = TodoRecurrenceOpRepository(db)
        advancer = VTodoRecurrenceAdvancer(db, calendars, todos, todoOutbox, recurrenceOps)

        val client = OkHttpCalDavClient(
            serverUrl = baseUrl,
            username = "u",
            password = "p",
            httpClient = OkHttpClient.Builder()
                .retryOnConnectionFailure(false)
                .connectTimeout(3, TimeUnit.SECONDS)
                .readTimeout(3, TimeUnit.SECONDS)
                .build(),
        )
        todoSync = TodoSyncEngine(
            client = client,
            db = db,
            calendars = calendars,
            todos = todos,
            outbox = todoOutbox,
            recurrenceOps = recurrenceOps,
            advancer = advancer,
        )
        syncEngine = DefaultSyncEngine(
            client = client,
            calendars = calendars,
            events = events,
            outbox = eventOutbox,
            zoneProvider = { zone },
            todoSync = todoSync,
        )

        cal = calendars.upsert(
            Calendar(
                id = "cal-1",
                accountId = Account.SINGLE_ACCOUNT_ID,
                remoteUrl = "/dav/tasks/",
                displayName = "Tasks",
                remoteColor = null,
                localColor = null,
                isVisible = true,
                isLocalReadonly = false,
                remoteReadonly = false,
                supportsSyncToken = true,
                ctag = null,
                syncToken = null,
                sortOrder = 0,
                updatedAtMs = 1L,
                declaredComponents = Calendar.DeclaredComponents.BOTH,
                todoCompat = cn.vectory.calwidget.core.model.TodoCompat.ON,
                eventsEnabled = true,
                todosEnabled = true,
                eventsInitialized = false,
                todosInitialized = false,
            ),
        )
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun recurringTodoIcs(
        uid: String = "rec-1",
        summary: String = "周报",
        dtStart: String = "20261201T090000Z",
        due: String = "20261201T100000Z",
        rrule: String = "FREQ=DAILY;COUNT=3",
    ): String = buildString {
        append("BEGIN:VCALENDAR\r\n")
        append("VERSION:2.0\r\n")
        append("PRODID:-//CalWidget//Test//ZH\r\n")
        append("BEGIN:VTODO\r\n")
        append("UID:$uid\r\n")
        append("DTSTAMP:20261201T000000Z\r\n")
        append("DTSTART:$dtStart\r\n")
        append("DUE:$due\r\n")
        append("RRULE:$rrule\r\n")
        append("SUMMARY:$summary\r\n")
        append("STATUS:NEEDS-ACTION\r\n")
        append("END:VTODO\r\n")
        append("END:VCALENDAR\r\n")
    }

    private fun seedCleanTodo(uid: String = "rec-1", href: String = "/dav/tasks/$uid.ics", etag: String = "e1", ics: String = recurringTodoIcs(uid)) =
        todos.upsertFromRemote(
            calendarId = cal.id,
            uid = uid,
            remoteHref = href,
            etag = etag,
            icalendarData = ics,
            contentFp = todoEditor.representationFingerprint(ics).orEmpty(),
            fields = todoEditor.index(ics, uid, zone).toTodoFields(),
        ).todo

    @Test
    fun oldAcceptedCreateInAnotherListIsPulledSeparatelyAndCannotAuthorizeItsOverwrite() = runBlocking {
        val destination = calendars.upsert(cal.copy(id = "dest-old", remoteUrl = "/dav/dest-old/"))
        val hrefA = "/dav/tasks/cross.ics"
        val hrefB = "/dav/dest-old/cross.ics"
        val old = recurringTodoIcs("cross", "旧稿")
        val draft = recurringTodoIcs("cross", "新稿")
        val row = todos.insertLocal(cal.id, "cross", hrefA, old)
        var putsA = 0
        var putsB = 0
        handler = { req -> when {
            req.method == "PUT" && req.path == hrefA -> { putsA++; MockResponse().setResponseCode(202) }
            req.method == "PUT" && req.path == hrefB -> { putsB++; MockResponse().setResponseCode(201).addHeader("ETag", "\"b\"") }
            req.method == "GET" && req.path == hrefA -> MockResponse().setResponseCode(200).addHeader("ETag", "\"a\"").setBody(old)
            else -> MockResponse().setResponseCode(404)
        } }
        todoSync.pushPending(zone)
        todos.updateLocal(row.id, draft, todoEditor.index(draft, "cross", zone).toTodoFields(), targetCalendarId = destination.id, targetHref = hrefB)
        calendars.upsert(cal.copy(remoteReadonly = true, todosInitialized = true))
        db.transaction { it.exec("UPDATE todo_outbox SET next_attempt_at_ms = 0 WHERE todo_id = ?", row.id) }
        todoSync.pushPending(zone)
        todoSync.pushPending(zone)
        val after = todos.get(row.id)!!
        assertEquals(draft, after.icalendarData)
        assertEquals(destination.id, after.calendarId)
        assertNull(after.conflictRemoteHref)
        assertEquals(1, putsA)
        assertEquals(1, putsB)
        assertFalse(calendars.get(cal.id)!!.todosInitialized)
    }

    @Test
    fun fullReportReleasesStaleCleanAliasForUpdateAndDeleteThenReplays() = checkAliasReplay(false)

    @Test
    fun acceptingServerSnapshotRechecksAliasDespiteUnchangedCursor() = checkAliasReplay(true)

    private fun checkAliasReplay(acceptRemote: Boolean) = runBlocking {
        for (deleting in listOf(false, true)) {
            val uid = "stale-$deleting"
            val href = "/dav/tasks/$uid@x.ics"
            val old = recurringTodoIcs(uid, "确认基线")
            val row = seedCleanTodo(uid, href, ics = if (acceptRemote) recurringTodoIcs(uid, "分叉前") else old)
            val changed = recurringTodoIcs(uid, "新稿")
            if (deleting) todos.markDeletedLocal(row.id) else todos.updateLocal(row.id, changed, todoEditor.index(changed, uid, zone).toTodoFields())
            val placeholder = seedCleanTodo(uid, "/dav/tasks/temp-$uid.ics", ics = recurringTodoIcs(uid, "落后版本"))
            db.transaction { it.exec("UPDATE todos SET remote_href = ? WHERE id = ?", "/dav/tasks/$uid%40x.ics", placeholder.id) }
            var writes = 0
            handler = { req ->
                val requestBody = req.body.clone().readUtf8()
                when {
                    req.method == "GET" -> MockResponse().setResponseCode(200).addHeader("ETag", "\"base\"").setBody(old)
                    req.method == "PUT" || req.method == "DELETE" -> { writes++; MockResponse().setResponseCode(204).addHeader("ETag", "\"new\"") }
                    req.method == "PROPFIND" && req.path.orEmpty().endsWith("/.well-known/caldav") -> MockResponse().setResponseCode(404)
                    req.method == "PROPFIND" && requestBody.contains("getctag") && !requestBody.contains("resourcetype") -> MockResponse().setResponseCode(207).setBody("""<d:multistatus xmlns:d="DAV:" xmlns:cs="http://calendarserver.org/ns/"><d:response><d:href>/dav/tasks/</d:href><d:propstat><d:prop><cs:getctag>c1</cs:getctag><d:sync-token>tok</d:sync-token></d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response></d:multistatus>""")
                    req.method == "PROPFIND" -> MockResponse().setResponseCode(207).setBody("""<d:multistatus xmlns:d="DAV:" xmlns:c="urn:ietf:params:xml:ns:caldav"><d:response><d:href>/dav/tasks/</d:href><d:propstat><d:prop><d:resourcetype><d:collection/><c:calendar/></d:resourcetype><d:displayname>Tasks</d:displayname><c:supported-calendar-component-set><c:comp name="VEVENT"/><c:comp name="VTODO"/></c:supported-calendar-component-set></d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response></d:multistatus>""")
                    req.method == "REPORT" -> MockResponse().setResponseCode(207).setBody("""<d:multistatus xmlns:d="DAV:" xmlns:c="urn:ietf:params:xml:ns:caldav"><d:response><d:href>$href</d:href><d:propstat><d:prop><d:getetag>"base"</d:getetag><c:calendar-data><![CDATA[$old]]></c:calendar-data></d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response></d:multistatus>""")
                    else -> MockResponse().setResponseCode(404)
                }
            }
            todoSync.pushPending(zone)
            assertNotNull(todos.get(placeholder.id))
            assertEquals(0, writes)
            if (acceptRemote) {
                val snapshot = todos.get(row.id)!!
                assertEquals(ResourceSyncStatus.CONFLICT, snapshot.syncStatus)
                db.transaction { it.exec("UPDATE calendars SET todos_initialized = 1, events_initialized = 1, ctag = 'c1', sync_token = 'tok' WHERE id = ?", cal.id) }
                TodoActions(todos, todoEditor, advancer).resolve(snapshot, cal, TodoActions.Resolution.REMOTE, zone)
                assertFalse(calendars.get(cal.id)!!.todosInitialized)
                assertNull(todoOutbox.get(row.id))
            }
            syncEngine.sync(SyncRequest(creds, categories = setOf(SyncCategory.TODOS)))
            assertNull(todos.get(placeholder.id))
            if (acceptRemote) {
                assertEquals(listOf(row.id), todos.listByCalendar(cal.id).filter { it.uid == uid }.map { it.id })
                assertEquals(0, writes)
                continue
            }
            assertNotNull(todoOutbox.get(row.id))
            todoSync.pushPending(zone)
            todoSync.pushPending(zone)
            assertEquals(1, writes)
            assertNull(todoOutbox.get(row.id))
            if (!deleting) assertEquals(changed, todos.get(row.id)!!.icalendarData) else assertNull(todos.get(row.id))
        }
    }

    @Test
    fun conflictResolutionRejectsAnotherCollectionsMemberEvenWhenCurrentListIsWritable() {
        val row = seedCleanTodo("cross-conflict")
        val foreign = "/dav/foreign/cross-conflict.ics"
        db.transaction { it.exec("UPDATE todos SET sync_status = 'CONFLICT', conflict_remote_href = ?, conflict_remote_etag = ?, conflict_remote_ics = ? WHERE id = ?", foreign, "\"foreign\"", row.icalendarData, row.id) }
        assertThrows(IllegalStateException::class.java) { todos.resolveConflictKeepLocal(row.id, approvedRemoteContentFp = "fp") }
        assertThrows(IllegalStateException::class.java) { todos.resolveConflictKeepRemote(row.id) }
        assertNull(todoOutbox.get(row.id))
        assertEquals(foreign, todos.get(row.id)!!.conflictRemoteHref)
    }

    @Test
    fun fullPullDoesNotDiscardSharedOrDirtyAlias() {
        val uid = "protected-alias"
        val href = "/dav/tasks/protected@x.ics"
        val alias = "/dav/tasks/protected%40x.ics"
        val old = recurringTodoIcs(uid)
        val row = seedCleanTodo(uid, href, ics = old)
        val changed = recurringTodoIcs(uid, "改动")
        todos.updateLocal(row.id, changed, todoEditor.index(changed, uid, zone).toTodoFields())
        val occupant = seedCleanTodo(uid, "/dav/tasks/placeholder.ics", ics = old)
        db.transaction { it.exec("UPDATE todos SET remote_href = ? WHERE id = ?", alias, occupant.id) }
        assertFalse(todos.releaseFullPullPlaceholder(cal.id, href, old, setOf(href, alias)))
        db.transaction { it.exec("UPDATE todos SET sync_status = 'MODIFIED_LOCAL' WHERE id = ?", occupant.id) }
        assertFalse(todos.releaseFullPullPlaceholder(cal.id, href, old, setOf(href)))
        assertNotNull(todos.get(occupant.id))
        assertNotNull(todoOutbox.get(row.id))
    }

    @Test
    fun fullPullReleasesAbsentCreatePlaceholderAndPreservesDraftOnReplay() = runBlocking {
        val href = "/dav/tasks/occupied.ics"
        val placeholder = seedCleanTodo("occupied", href)
        val draftBody = recurringTodoIcs("occupied", "新稿")
        val draft = todos.insertLocal(cal.id, "occupied", href, draftBody, todoEditor.index(draftBody, "occupied", zone).toTodoFields())
        val modified = seedCleanTodo("modified")
        val changedBody = recurringTodoIcs("modified", "待保存")
        todos.updateLocal(modified.id, changedBody, todoEditor.index(changedBody, "modified", zone).toTodoFields())
        db.transaction { it.exec("UPDATE todo_outbox SET next_attempt_at_ms = ? WHERE todo_id = ?", Long.MAX_VALUE, modified.id) }
        var puts = 0
        handler = { req ->
            val path = req.requestUrl?.encodedPath.orEmpty()
            val body = req.body.clone().readUtf8()
            when {
                req.method == "PUT" -> { puts++; MockResponse().setResponseCode(201).addHeader("ETag", "\"new\"") }
                req.method == "GET" -> MockResponse().setResponseCode(404)
                req.method == "PROPFIND" && path.endsWith("/.well-known/caldav") -> MockResponse().setResponseCode(404)
                req.method == "PROPFIND" && body.contains("getctag") && !body.contains("resourcetype") -> MockResponse().setResponseCode(207).setBody("""<d:multistatus xmlns:d="DAV:" xmlns:cs="http://calendarserver.org/ns/"><d:response><d:href>/dav/tasks/</d:href><d:propstat><d:prop><cs:getctag>c1</cs:getctag><d:sync-token>tok</d:sync-token></d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response></d:multistatus>""")
                req.method == "PROPFIND" -> MockResponse().setResponseCode(207).setBody("""<d:multistatus xmlns:d="DAV:" xmlns:c="urn:ietf:params:xml:ns:caldav"><d:response><d:href>/dav/tasks/</d:href><d:propstat><d:prop><d:resourcetype><d:collection/><c:calendar/></d:resourcetype><d:displayname>Tasks</d:displayname><c:supported-calendar-component-set><c:comp name="VEVENT"/><c:comp name="VTODO"/></c:supported-calendar-component-set></d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response></d:multistatus>""")
                req.method == "REPORT" -> MockResponse().setResponseCode(207).setBody("""<d:multistatus xmlns:d="DAV:"><d:sync-token>tok</d:sync-token></d:multistatus>""")
                else -> MockResponse().setResponseCode(404)
            }
        }
        syncEngine.sync(SyncRequest(creds, categories = setOf(SyncCategory.EVENTS, SyncCategory.TODOS)))
        assertNull(todos.get(placeholder.id))
        assertEquals(draftBody, todos.get(draft.id)!!.icalendarData)
        assertNotNull(todoOutbox.get(draft.id))
        assertEquals(0, puts)
        assertEquals(ResourceSyncStatus.CONFLICT, todos.get(modified.id)!!.syncStatus)
        assertTrue(todos.get(modified.id)!!.conflictRemoteDeleted)
        assertEquals(changedBody, todos.get(modified.id)!!.icalendarData)
        todoSync.pushPending(zone)
        assertEquals(1, puts)
        assertEquals(draftBody, todos.get(draft.id)!!.icalendarData)
    }

    @Test
    fun missingAliasGroupAndDeleteTombstoneAreReconciledOnReplay() {
        val a = seedCleanTodo("first", "/dav/tasks/a@b.ics")
        val b = seedCleanTodo("second", "/dav/tasks/other.ics")
        val tombstone = seedCleanTodo("deleted")
        todos.markDeletedLocal(tombstone.id)
        db.transaction { it.exec("UPDATE todos SET remote_href = ? WHERE id = ?", "/dav/tasks/a%40b.ics", b.id) }
        val canonical: (String) -> String? = { it }
        val compare: (String) -> String? = EventRepository::canonicalPathForCompare
        assertTrue(todoSync.preparePull(cal.id, emptySet(), true))
        assertEquals(3, todoSync.reconcileMissing(cal.id, emptySet(), emptySet(), emptySet(), canonical, compare))
        assertNull(todos.get(a.id)); assertNull(todos.get(b.id)); assertNull(todos.get(tombstone.id))
        assertEquals(0, todoSync.reconcileMissing(cal.id, emptySet(), emptySet(), emptySet(), canonical, compare))
    }

    @Test
    fun sharedLiveSpellingAndMoveSourceSurviveMissingReconciliation() {
        val a = seedCleanTodo("a", "/dav/tasks/a@b.ics")
        val b = seedCleanTodo("b", "/dav/tasks/other.ics")
        val source = seedCleanTodo("move-source")
        val destination = calendars.upsert(cal.copy(id = "destination", remoteUrl = "/dav/destination/"))
        todos.updateLocal(source.id, source.icalendarData, todoEditor.index(source.icalendarData, source.uid, zone).toTodoFields(), targetCalendarId = destination.id, targetHref = "/dav/destination/move-source.ics")
        db.transaction { it.exec("UPDATE todos SET remote_href = ? WHERE id = ?", "/dav/tasks/a%40b.ics", b.id) }
        val key = EventRepository.canonicalPathForCompare(a.remoteHref)!!
        db.transaction { it.exec("INSERT INTO todo_shared_paths (calendar_id, path_key) VALUES (?, ?)", cal.id, key) }
        val seen = setOf("/dav/tasks/a%40b.ics")
        val canonical: (String) -> String? = { it }
        val compare: (String) -> String? = EventRepository::canonicalPathForCompare
        assertEquals(1, todoSync.reconcileMissing(cal.id, seen, seen.mapNotNull(compare).toSet(), setOf(key), canonical, compare))
        assertNull(todos.get(a.id))
        assertNotNull(todos.get(b.id))
        assertNotNull(todos.get(source.id))
        assertNotNull(todoOutbox.get(source.id))
        assertEquals(TodoSyncEngine.RemoteTodoOutcome.UNCHANGED, todoSync.applyRemoteDelete(cal.id, "/dav/tasks/move-source.ics"))
    }

    @Test
    fun olderUnknownCreateIsVerifiedAndConvergesAfterGenerationChanges() = runBlocking {
        val body = recurringTodoIcs("generation")
        val row = todos.insertLocal(cal.id, "generation", "/dav/tasks/generation.ics", body)
        val op = todoOutbox.get(row.id)!!
        val safety = cn.vectory.calwidget.core.storage.ResourceSafetyStore(db, cn.vectory.calwidget.core.storage.ResourceTableSet.TODO)
        safety.recordPutAttempt(row.id, op.generation, cn.vectory.calwidget.core.storage.ResourceOpKind.CREATE, cal.id, op.targetHref!!, body, row.version)
        db.transaction { it.exec("UPDATE todo_outbox SET generation = generation + 2 WHERE todo_id = ?", row.id) }
        var gets = 0
        var puts = 0
        handler = { req ->
            when (req.method) {
                "GET" -> { gets++; MockResponse().setResponseCode(200).addHeader("ETag", "\"created\"").setBody(body) }
                "PUT" -> { puts++; MockResponse().setResponseCode(201) }
                else -> MockResponse().setResponseCode(404)
            }
        }
        todoSync.pushPending(zone)
        todoSync.pushPending(zone)
        assertEquals(1, gets)
        assertEquals(0, puts)
        assertNull(todoOutbox.get(row.id))
        assertEquals(ResourceSyncStatus.CLEAN, todos.get(row.id)!!.syncStatus)
    }

    @Test
    fun lostCreateWithNewDraftSettlesVerifiedOldBodyWithOrWithoutPlaceholder() = runBlocking {
        for (occupied in listOf(false, true)) {
            val uid = "lost-$occupied"
            val href = "/dav/tasks/$uid.ics"
            val old = recurringTodoIcs(uid, "旧稿")
            val placeholder = if (occupied) seedCleanTodo(uid, href, ics = old) else null
            val row = todos.insertLocal(cal.id, uid, href, old, todoEditor.index(old, uid, zone).toTodoFields())
            val op = todoOutbox.get(row.id)!!
            val safety = cn.vectory.calwidget.core.storage.ResourceSafetyStore(db, cn.vectory.calwidget.core.storage.ResourceTableSet.TODO)
            safety.recordPutAttempt(row.id, op.generation, cn.vectory.calwidget.core.storage.ResourceOpKind.CREATE, cal.id, href, old, row.version)
            val changed = recurringTodoIcs(uid, "新稿")
            todos.updateLocal(row.id, changed, todoEditor.index(changed, uid, zone).toTodoFields())
            var puts = 0
            handler = { request -> when (request.method) {
                "GET" -> MockResponse().setResponseCode(200).addHeader("ETag", "\"old\"").setBody(old)
                "PUT" -> { puts++; MockResponse().setResponseCode(204).addHeader("ETag", "\"new\"") }
                else -> MockResponse().setResponseCode(404)
            } }
            todoSync.pushPending(zone)
            if (placeholder != null) assertNull(todos.get(placeholder.id))
            assertEquals(changed, todos.get(row.id)!!.icalendarData)
            assertEquals(cn.vectory.calwidget.core.storage.ResourceOpKind.UPDATE, todoOutbox.get(row.id)!!.opKind)
            todoSync.pushPending(zone)
            assertEquals(1, puts)
            assertNull(todoOutbox.get(row.id))
            assertEquals(ResourceSyncStatus.CLEAN, todos.get(row.id)!!.syncStatus)
        }
    }

    @Test
    fun updatePlaceholderMatchingConfirmedBaselineIsReleasedBeforePush() = runBlocking {
        val uid = "update-duplicate"
        val href = "/dav/tasks/a@b.ics"
        val old = recurringTodoIcs(uid, "旧稿")
        val row = seedCleanTodo(uid, href, ics = old)
        val changed = recurringTodoIcs(uid, "新稿")
        todos.updateLocal(row.id, changed, todoEditor.index(changed, uid, zone).toTodoFields())
        val placeholder = seedCleanTodo(uid, "/dav/tasks/temp.ics", ics = old)
        db.transaction { it.exec("UPDATE todos SET remote_href = ? WHERE id = ?", "/dav/tasks/a%40b.ics", placeholder.id) }
        var puts = 0
        handler = { request -> when (request.method) {
            "GET" -> MockResponse().setResponseCode(200).addHeader("ETag", "\"old\"").setBody(old)
            "PUT" -> { puts++; MockResponse().setResponseCode(204).addHeader("ETag", "\"new\"") }
            else -> MockResponse().setResponseCode(404)
        } }
        todoSync.pushPending(zone)
        assertNotNull(todos.get(placeholder.id))
        assertEquals(ResourceSyncStatus.MODIFIED_LOCAL, todos.get(row.id)!!.syncStatus)
        assertEquals(0, puts)
        assertTrue(todos.releaseFullPullPlaceholder(cal.id, href, old, setOf(href)))
        assertNull(todos.get(placeholder.id))
        todoSync.pushPending(zone)
        assertEquals(1, puts)
        assertNull(todoOutbox.get(row.id))
        assertEquals(changed, todos.get(row.id)!!.icalendarData)
    }

    @Test
    fun moveTargetRedirectNeverAuthorizesSourceDeletion() = runBlocking {
        val destination = calendars.upsert(cal.copy(id = "dest", remoteUrl = "/dav/dest/"))
        val row = seedCleanTodo(uid = "redirect")
        val target = "/dav/dest/redirect.ics"
        todos.updateLocal(row.id, row.icalendarData, todoEditor.index(row.icalendarData, row.uid, zone).toTodoFields(), targetCalendarId = destination.id, targetHref = target)
        var deletes = 0
        handler = { request -> when {
            request.method == "PUT" -> MockResponse().setResponseCode(201).addHeader("ETag", "\"dst\"")
            request.method == "GET" && request.path == target -> MockResponse().setResponseCode(302).addHeader("Location", "/dav/dest/other.ics")
            request.method == "GET" -> MockResponse().setResponseCode(200).addHeader("ETag", "\"dst\"").setBody(row.icalendarData)
            request.method == "DELETE" -> { deletes++; MockResponse().setResponseCode(204) }
            else -> MockResponse().setResponseCode(404)
        } }
        todoSync.pushPending(zone)
        assertEquals(0, deletes)
        assertNotNull(todoOutbox.get(row.id))
        assertTrue(todoOutbox.get(row.id)!!.isMoveCleanupOnly)
    }

    @Test
    fun remoteDeleteRecognizesUnsharedEquivalentHrefWithoutIndex() {
        val row = seedCleanTodo(uid = "remote-delete", href = "/dav/tasks/a@b.ics")
        assertEquals(TodoSyncEngine.RemoteTodoOutcome.DELETED, todoSync.applyRemoteDelete(cal.id, "/dav/tasks/a%40b.ics"))
        assertNull(todos.get(row.id))
    }

    @Test
    fun moveUnknownResultIsVerifiedBeforeRetryAndPreservesSource() = runBlocking {
        val destination = calendars.upsert(cal.copy(id = "dest", remoteUrl = "/dav/dest/"))
        val row = seedCleanTodo(uid = "move-unknown")
        val target = "/dav/dest/move-unknown.ics"
        todos.updateLocal(row.id, row.icalendarData, todoEditor.index(row.icalendarData, row.uid, zone).toTodoFields(), targetCalendarId = destination.id, targetHref = target)
        var puts = 0
        var deletes = 0
        handler = { request ->
            when (request.method) {
                "PUT" -> { puts++; MockResponse().setResponseCode(500) }
                "GET" -> MockResponse().setResponseCode(200).addHeader("ETag", "\"dst\"").setBody(row.icalendarData)
                "DELETE" -> { deletes++; MockResponse().setResponseCode(204) }
                else -> MockResponse().setResponseCode(404)
            }
        }
        todoSync.pushPending(zone)
        assertEquals(1, puts)
        assertEquals(0, deletes)
        assertTrue(target in todoSync.ownedHrefs(destination.id))
        assertTrue(row.remoteHref in todoSync.ownedHrefs(cal.id))
        db.transaction { it.exec("UPDATE todo_outbox SET next_attempt_at_ms = 0 WHERE todo_id = ?", row.id) }
        todoSync.pushPending(zone)
        assertEquals(1, puts)
        assertEquals(0, deletes)
        assertTrue(todoOutbox.get(row.id)!!.isMoveCleanupOnly)
        todoSync.pushPending(zone)
        assertEquals(1, puts)
        assertEquals(1, deletes)
        assertNull(todoOutbox.get(row.id))
    }

    @Test
    fun moveRejectedTargetIsNotClaimedEvenWhenBodyMatches() = runBlocking {
        val destination = calendars.upsert(cal.copy(id = "dest", remoteUrl = "/dav/dest/"))
        val row = seedCleanTodo(uid = "move-412")
        todos.updateLocal(row.id, row.icalendarData, todoEditor.index(row.icalendarData, row.uid, zone).toTodoFields(), targetCalendarId = destination.id, targetHref = "/dav/dest/move-412.ics")
        var deletes = 0
        handler = { request ->
            when (request.method) {
                "PUT" -> MockResponse().setResponseCode(412)
                "GET" -> MockResponse().setResponseCode(200).addHeader("ETag", "\"other\"").setBody(row.icalendarData)
                "DELETE" -> { deletes++; MockResponse().setResponseCode(204) }
                else -> MockResponse().setResponseCode(404)
            }
        }
        val report = todoSync.pushPending(zone)
        assertEquals(1, report.pushConflicts)
        assertEquals(0, deletes)
        assertEquals(ResourceSyncStatus.CONFLICT, todos.get(row.id)!!.syncStatus)
    }

    @Test
    fun frozenCalendarBlocksTodoPushUntilRediscovered() = runBlocking {
        // 删除屏障（docs/DESIGN.md §14.5）：清单处于 remote_missing 冻结时，待办 outbox 条目不推送、不消耗、不改退避。
        val master = seedCleanTodo()
        todos.updateLocal(master.id, master.icalendarData.replace("SUMMARY:周报", "SUMMARY:冻结期间的本地编辑"), todoEditor.index(master.icalendarData, "rec-1", zone).toTodoFields().copy(summary = "冻结期间的本地编辑"))
        assertEquals(1, todoOutbox.listAll().size)
        assertTrue(requireNotNull(calendars.markRemoteMissing(cal.id, true)).remoteMissing)

        var puts = 0
        handler = { req ->
            if (req.method == "PUT") puts++
            MockResponse().setResponseCode(204).addHeader("ETag", "\"e2\"")
        }

        val frozen = todoSync.pushPending(zone)

        assertEquals(0, puts)
        assertEquals(0, frozen.pushed)
        val pending = todoOutbox.listAll()
        assertEquals(1, pending.size)
        assertEquals(0, pending.single().attemptCount)

        // 解冻（用户确认身份后）：条目原样恢复推送。
        db.transaction { tx ->
            assertTrue(calendars.clearRemoteMissingVerified(tx, cal.id, Account.SINGLE_ACCOUNT_ID, cal.remoteUrl, cal.displayName))
        }
        val thawed = todoSync.pushPending(zone)
        assertEquals(1, puts)
        assertEquals(1, thawed.pushed)
        assertTrue(todoOutbox.listAll().isEmpty())
    }

    @Test
    fun frozenRecurringAdvanceSendsNoWritesInEitherPhase() = runBlocking {
        val master = seedCleanTodo()
        val advance = advancer.completeRecurring(master.id, Instant.parse("2026-12-01T10:30:00Z"), zone) as CompleteRecurringResult.Advanced
        val pendingBefore = todoOutbox.listAll()
        assertTrue(requireNotNull(calendars.markRemoteMissing(cal.id, true)).remoteMissing)
        var writes = 0
        handler = { request ->
            if (request.method == "PUT" || request.method == "DELETE") writes++
            MockResponse().setResponseCode(204)
        }
        todoSync.pushPending(zone)
        assertEquals(0, writes)
        assertEquals(TodoRecurrenceOpState.PENDING, recurrenceOps.get(master.id, advance.op.slotKey)!!.state)
        assertEquals(pendingBefore, todoOutbox.listAll())

        recurrenceOps.markArchiveConfirmed(master.id, advance.op.slotKey, advance.archive.id, "\"archive\"", advance.op.archiveContentFp)
        val confirmedBefore = todoOutbox.listAll()
        todoSync.pushPending(zone)
        assertEquals(0, writes)
        assertEquals(TodoRecurrenceOpState.ARCHIVE_CONFIRMED, recurrenceOps.get(master.id, advance.op.slotKey)!!.state)
        assertEquals(confirmedBefore, todoOutbox.listAll())
    }

    @Test
    fun staleSnapshotCannotCompleteOrAdvanceRecurringTodo() {
        for (count in listOf(1, 3)) {
            val uid = "stale-$count"
            val master = seedCleanTodo(uid = uid, ics = recurringTodoIcs(uid = uid, rrule = "FREQ=DAILY;COUNT=$count"))
            val changedIcs = todoEditor.updateDescription(master.icalendarData, uid, "新内容", Instant.parse("2026-12-01T10:00:00Z"), zone)
            val changed = todos.updateLocal(master.id, changedIcs, todoEditor.index(changedIcs, uid, zone).toTodoFields())
            val result = advancer.completeRecurring(master.id, Instant.parse("2026-12-01T10:30:00Z"), zone, master.icalendarData)
            assertEquals("STALE", (result as CompleteRecurringResult.Rejected).reason)
            assertEquals(changed.icalendarData, todos.get(master.id)!!.icalendarData)
            assertTrue(recurrenceOps.listActiveForMaster(master.id).isEmpty())
            assertThrows(IllegalStateException::class.java) {
                todos.updateLocal(master.id, master.icalendarData, todoEditor.index(master.icalendarData, uid, zone).toTodoFields(), expectedIcalendarData = master.icalendarData)
            }
            assertThrows(IllegalStateException::class.java) {
                todos.commitRecurringAdvanceAtomically(
                    masterId = master.id, archiveUid = "archive-$uid", archiveHref = "/archive-$uid.ics",
                    archiveIcs = master.icalendarData, archiveFields = todoEditor.index(master.icalendarData, uid, zone).toTodoFields(),
                    archiveFp = null, masterIcs = master.icalendarData,
                    masterFields = todoEditor.index(master.icalendarData, uid, zone).toTodoFields(),
                    slotKey = "slot", originCalendarId = master.calendarId, masterUid = uid,
                    masterHref = master.remoteHref, masterEtag = master.etag, originRrule = master.rrule!!,
                    expectedNextDue = null, expectedNextRrule = null, expectedMasterIcalendarData = master.icalendarData,
                )
            }
            assertEquals(changed.icalendarData, todos.get(master.id)!!.icalendarData)
            assertTrue(recurrenceOps.listActiveForMaster(master.id).isEmpty())
            assertTrue(todos.listByCalendar(cal.id).none { it.uid == "archive-$uid" })
        }
    }

    @Test
    fun recurringCount3CreatesArchiveFreezesVersionAndConvergesToDone() = runBlocking {
        val master = seedCleanTodo()
        val doneAt = Instant.parse("2026-12-01T10:30:00Z")
        val res = advancer.completeRecurring(master.id, doneAt, zone) as CompleteRecurringResult.Advanced
        assertEquals(TodoRecurrenceOpState.PENDING, res.op.state)
        assertTrue(res.master.rrule!!.contains("COUNT=2"))
        assertEquals("COMPLETED", res.archive.status)

        // 活跃互斥：禁止硬删、禁止跨集合 MOVE、禁止改写 RRULE、禁止再次完成
        assertThrows(IllegalStateException::class.java) { todos.deleteHard(master.id) }
        assertThrows(IllegalStateException::class.java) { todos.markDeletedLocal(master.id) }
        assertThrows(IllegalStateException::class.java) {
            todos.updateLocal(master.id, res.master.icalendarData, todoEditor.index(res.master.icalendarData, "rec-1", zone).toTodoFields(), rruleChanged = true)
        }
        assertTrue(advancer.completeRecurring(master.id, doneAt, zone) is CompleteRecurringResult.Rejected)

        // 普通字段编辑允许并递增 version，不篡改冻结 master_generation
        val frozenGen = res.op.masterGeneration
        val edited = todos.updateLocal(master.id, res.master.icalendarData, todoEditor.index(res.master.icalendarData, "rec-1", zone).toTodoFields().copy(summary = "周报(备注)"), rruleChanged = false)
        assertTrue(edited.version > res.master.version)
        assertEquals(frozenGen, recurrenceOps.get(master.id, res.op.slotKey)!!.masterGeneration)

        var sawArchivePut = false
        var sawMasterPut = false
        handler = { req ->
            val path = req.requestUrl?.encodedPath ?: ""
            when {
                req.method == "PUT" && path == res.op.archiveHref -> {
                    sawArchivePut = true
                    assertEquals("*", req.getHeader("If-None-Match"))
                    MockResponse().setResponseCode(201).addHeader("ETag", "\"arch-e1\"")
                }
                req.method == "PUT" && path == "/dav/tasks/rec-1.ics" -> {
                    sawMasterPut = true
                    assertEquals("\"e1\"", req.getHeader("If-Match"))
                    MockResponse().setResponseCode(204).addHeader("ETag", "\"m-e2\"")
                }
                else -> MockResponse().setResponseCode(404)
            }
        }

        val report = todoSync.pushPending(zone)
        assertTrue(sawArchivePut)
        assertTrue(sawMasterPut)
        assertEquals(1, report.recurrenceConverged)
        assertEquals(TodoRecurrenceOpState.DONE, recurrenceOps.get(master.id, res.op.slotKey)!!.state)
    }

    @Test
    fun recurringCount1CompletesDirectlyKeepingRruleWithoutArchive() {
        val ics = recurringTodoIcs(uid = "last-1", rrule = "FREQ=DAILY;COUNT=1")
        val master = seedCleanTodo(uid = "last-1", ics = ics)
        val res = advancer.completeRecurring(master.id, Instant.parse("2026-12-01T10:30:00Z"), zone) as CompleteRecurringResult.Finalized
        assertEquals("COMPLETED", res.master.status)
        assertEquals(100, res.master.percentComplete)
        assertNotNull(res.master.rrule)
        assertTrue(recurrenceOps.listActiveForMaster(master.id).isEmpty())
        assertEquals(1, todos.listByCalendar(cal.id).size)
    }

    @Test
    fun archive403NoUidConflictConvergesViaUidLookupIgnoringVolatileFields() = runBlocking {
        val master = seedCleanTodo(uid = "nuid-1")
        val res = advancer.completeRecurring(master.id, Instant.parse("2026-12-01T10:30:00Z"), zone) as CompleteRecurringResult.Advanced
        val altHref = "/dav/tasks/other-client-name.ics"
        val equivalentArchive = res.archive.icalendarData
            .replace("DTSTAMP:20261201T000000Z", "DTSTAMP:20261202T121212Z")
            .replace(Regex("COMPLETED:[^\r\n]+"), "COMPLETED:20261202T121212Z")

        handler = { req ->
            val path = req.requestUrl?.encodedPath ?: ""
            when {
                req.method == "PUT" && path == res.op.archiveHref ->
                    MockResponse().setResponseCode(403).setBody("""<d:error xmlns:d="DAV:" xmlns:c="urn:ietf:params:xml:ns:caldav"><c:no-uid-conflict/></d:error>""")
                req.method == "REPORT" && path == "/dav/tasks/" ->
                    MockResponse().setResponseCode(207).setBody(
                        """<?xml version="1.0" encoding="utf-8"?><d:multistatus xmlns:d="DAV:"><d:response><d:href>$altHref</d:href><d:propstat><d:prop><d:getetag>"arch-alt"</d:getetag></d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response></d:multistatus>""",
                    )
                req.method == "GET" && path == altHref ->
                    MockResponse().setResponseCode(200).addHeader("ETag", "\"arch-alt\"").setBody(equivalentArchive)
                req.method == "PUT" && path == "/dav/tasks/nuid-1.ics" ->
                    MockResponse().setResponseCode(204).addHeader("ETag", "\"m-e2\"")
                else -> MockResponse().setResponseCode(404)
            }
        }

        val report = todoSync.pushPending(zone)
        assertEquals(1, report.recurrenceConverged)
        assertEquals(TodoRecurrenceOpState.DONE, recurrenceOps.get(master.id, res.op.slotKey)!!.state)
    }

    @Test
    fun master412ManualRescheduleConflictsWhileExactExpectedNextConverges() = runBlocking {
        // Case A: 手工改期（日期晚于 slotKey，但 COUNT 仍是 3）→ 禁止误吞，必须置 CONFLICT
        val m1 = seedCleanTodo(uid = "resched-1")
        val r1 = advancer.completeRecurring(m1.id, Instant.parse("2026-12-01T10:30:00Z"), zone) as CompleteRecurringResult.Advanced
        val manualResched = recurringTodoIcs(uid = "resched-1", dtStart = "20261215T090000Z", due = "20261215T100000Z", rrule = "FREQ=DAILY;COUNT=3")

        handler = { req ->
            val path = req.requestUrl?.encodedPath ?: ""
            when {
                req.method == "PUT" && path == r1.op.archiveHref -> MockResponse().setResponseCode(201).addHeader("ETag", "\"a1\"")
                req.method == "PUT" && path == "/dav/tasks/resched-1.ics" -> MockResponse().setResponseCode(412)
                req.method == "GET" && path == "/dav/tasks/resched-1.ics" -> MockResponse().setResponseCode(200).addHeader("ETag", "\"m-manual\"").setBody(manualResched)
                else -> MockResponse().setResponseCode(404)
            }
        }
        val repA = todoSync.pushPending(zone)
        assertEquals(1, repA.recurrenceConflicts)
        assertEquals(TodoRecurrenceOpState.CONFLICT, recurrenceOps.get(m1.id, r1.op.slotKey)!!.state)

        // Case B: 远端精确匹配 expected_next_due + expected_next_rrule (COUNT=2) → 自动收敛 DONE
        val m2 = seedCleanTodo(uid = "match-1")
        val r2 = advancer.completeRecurring(m2.id, Instant.parse("2026-12-01T10:30:00Z"), zone) as CompleteRecurringResult.Advanced
        val expectedRemote = recurringTodoIcs(uid = "match-1", dtStart = "20261202T090000Z", due = "20261202T100000Z", rrule = "FREQ=DAILY;COUNT=2")
        handler = { req ->
            val path = req.requestUrl?.encodedPath ?: ""
            when {
                req.method == "PUT" && path == r2.op.archiveHref -> MockResponse().setResponseCode(201).addHeader("ETag", "\"a2\"")
                req.method == "PUT" && path == "/dav/tasks/match-1.ics" -> MockResponse().setResponseCode(412)
                req.method == "GET" && path == "/dav/tasks/match-1.ics" -> MockResponse().setResponseCode(200).addHeader("ETag", "\"m-next\"").setBody(expectedRemote)
                else -> MockResponse().setResponseCode(404)
            }
        }
        val repB = todoSync.pushPending(zone)
        assertEquals(1, repB.recurrenceConverged)
        assertEquals(TodoRecurrenceOpState.DONE, recurrenceOps.get(m2.id, r2.op.slotKey)!!.state)
    }

    @Test
    fun masterDeletedRemotelyAfterArchiveConfirmedMarksConflictAndKeepsOpLog() = runBlocking {
        val m = seedCleanTodo(uid = "del-m-1")
        val r = advancer.completeRecurring(m.id, Instant.parse("2026-12-01T10:30:00Z"), zone) as CompleteRecurringResult.Advanced
        handler = { req ->
            val path = req.requestUrl?.encodedPath ?: ""
            when {
                req.method == "PUT" && path == r.op.archiveHref -> MockResponse().setResponseCode(201).addHeader("ETag", "\"a1\"")
                req.method == "PUT" && path == "/dav/tasks/del-m-1.ics" -> MockResponse().setResponseCode(404)
                else -> MockResponse().setResponseCode(404)
            }
        }
        val rep = todoSync.pushPending(zone)
        assertEquals(1, rep.recurrenceConflicts)
        val op = recurrenceOps.get(m.id, r.op.slotKey)!!
        assertEquals(TodoRecurrenceOpState.CONFLICT, op.state)
        assertTrue(op.lastError!!.contains("删除"))
    }

    @Test
    fun todoDeleteHttp202RemainsPending() = runBlocking {
        val todo = seedCleanTodo(uid = "t202")
        todos.markDeletedLocal(todo.id)
        handler = { req ->
            if (req.method == "DELETE") MockResponse().setResponseCode(202)
            else MockResponse().setResponseCode(404)
        }
        val rep = todoSync.pushPending(zone)
        assertEquals(0, rep.pushed)
        assertEquals(1, rep.pushRetrying)
        assertNotNull(todos.get(todo.id))
    }

    @Test
    fun acceptedCreateThenDeleteRequiresCompleteAttemptRepresentation() = runBlocking {
        for (diverged in listOf(false, true)) {
            val uid = "accepted-delete-$diverged"
            val body = recurringTodoIcs(uid)
            val href = "/dav/tasks/$uid.ics"
            val row = todos.insertLocal(cal.id, uid, href, body)
            var deletes = 0
            var ifMatch: String? = null
            val remote = if (diverged) body.replace("BEGIN:VTODO", "X-SERVER:extra\r\nBEGIN:VTODO") else body
            handler = { req -> when (req.method) {
                "PUT" -> MockResponse().setResponseCode(202)
                "GET" -> MockResponse().setResponseCode(200).addHeader("ETag", "\"remote\"").setBody(remote)
                "DELETE" -> { deletes++; ifMatch = req.getHeader("If-Match"); MockResponse().setResponseCode(204) }
                else -> MockResponse().setResponseCode(404)
            } }
            todoSync.pushPending(zone)
            todos.markDeletedLocal(row.id)
            db.transaction { it.exec("UPDATE todo_outbox SET generation = generation + 2, next_attempt_at_ms = 0 WHERE todo_id = ?", row.id) }
            val report = todoSync.pushPending(zone)
            if (diverged) {
                assertEquals(0, deletes)
                assertEquals(1, report.pushConflicts)
                assertEquals(remote, todos.get(row.id)!!.conflictRemoteIcs)
                assertNotNull(todoOutbox.get(row.id))
                todos.resolveConflictKeepRemote(row.id, todoEditor.index(remote, uid, zone).toTodoFields())
                assertEquals(remote, todos.get(row.id)!!.icalendarData)
            } else {
                assertEquals(1, deletes)
                assertEquals("\"remote\"", ifMatch)
                assertNull(todos.get(row.id))
            }
        }
    }

    @Test
    fun acceptedCreateDeleteRetryRejectsCalendarPropertyChange() = runBlocking {
        for (deleteStatus in listOf(202, 207)) {
            val uid = "accepted-retry-$deleteStatus"
            val body = recurringTodoIcs(uid)
            val href = "/dav/tasks/$uid.ics"
            val row = todos.insertLocal(cal.id, uid, href, body)
            val changed = body.replace("BEGIN:VTODO", "X-SERVER:changed\r\nBEGIN:VTODO")
            var gets = 0
            var deletes = 0
            handler = { req -> when (req.method) {
                "PUT" -> MockResponse().setResponseCode(202)
                "GET" -> { gets++; MockResponse().setResponseCode(200)
                    .addHeader("ETag", if (gets == 1) "\"one\"" else "\"two\"")
                    .setBody(if (gets == 1) body else changed) }
                "DELETE" -> { deletes++; MockResponse().setResponseCode(deleteStatus) }
                else -> MockResponse().setResponseCode(404)
            } }
            todoSync.pushPending(zone)
            todos.markDeletedLocal(row.id)
            db.transaction { it.exec("UPDATE todo_outbox SET next_attempt_at_ms = 0 WHERE todo_id = ?", row.id) }
            todoSync.pushPending(zone)
            assertEquals(1, deletes)
            db.transaction { it.exec("UPDATE todo_outbox SET next_attempt_at_ms = 0 WHERE todo_id = ?", row.id) }
            val report = todoSync.pushPending(zone)
            assertEquals(1, deletes)
            assertEquals(1, report.pushConflicts)
            assertEquals(changed, todos.get(row.id)!!.conflictRemoteIcs)
            assertNotNull(todos.get(row.id)!!.deletedAtMs)
            assertNotNull(todoOutbox.get(row.id))
        }
    }

    @Test
    fun ordinaryDeleteMultistatusFailureDoesNotClearTombstone() = runBlocking {
        val row = seedCleanTodo("delete-multistatus")
        todos.markDeletedLocal(row.id)
        var deletes = 0
        handler = { req -> when (req.method) {
            "DELETE" -> { deletes++; MockResponse().setResponseCode(207).setBody("""<d:multistatus xmlns:d="DAV:"><d:response><d:href>/dav/tasks/delete-multistatus.ics</d:href><d:status>HTTP/1.1 412 Precondition Failed</d:status></d:response></d:multistatus>""") }
            else -> MockResponse().setResponseCode(404)
        } }
        val report = todoSync.pushPending(zone)
        assertEquals(1, deletes)
        assertEquals(0, report.pushed)
        assertEquals(1, report.pushRetrying)
        assertNotNull(todos.get(row.id))
        assertFalse(todoOutbox.get(row.id)!!.sourceDeleted)
    }

    @Test
    fun occupiedUpdateAndDeleteRecordDivergedLiteralWithoutRemovingAlias() = runBlocking {
        for ((deleting, legacy) in listOf(false to false, true to false, false to true, true to true)) {
            val uid = "occupied-diverged-$deleting-$legacy"
            val href = "/dav/tasks/$uid@x.ics"
            val baseline = recurringTodoIcs(uid, "基线")
            val remote = recurringTodoIcs(uid, "远端")
            val row = seedCleanTodo(uid, href, ics = baseline)
            if (deleting) todos.markDeletedLocal(row.id) else {
                val local = recurringTodoIcs(uid, "本地")
                todos.updateLocal(row.id, local, todoEditor.index(local, uid, zone).toTodoFields())
            }
            if (legacy) db.transaction { it.exec("DELETE FROM todo_recreate_baselines WHERE todo_id = ?", row.id) }
            val alias = seedCleanTodo(uid, "/dav/tasks/temp-$uid.ics", ics = baseline)
            db.transaction { it.exec("UPDATE todos SET remote_href = ? WHERE id = ?", "/dav/tasks/$uid%40x.ics", alias.id) }
            var writes = 0
            handler = { req -> when (req.method) {
                "GET" -> MockResponse().setResponseCode(200).addHeader("ETag", "\"remote\"").setBody(remote)
                "PUT", "DELETE" -> { writes++; MockResponse().setResponseCode(204) }
                else -> MockResponse().setResponseCode(404)
            } }
            val report = todoSync.pushPending(zone)
            assertEquals(0, writes)
            assertEquals(1, report.pushConflicts)
            assertEquals(ResourceSyncStatus.CONFLICT, todos.get(row.id)!!.syncStatus)
            assertEquals(remote, todos.get(row.id)!!.conflictRemoteIcs)
            assertNotNull(todos.get(alias.id))
            assertNotNull(todoOutbox.get(row.id))
            assertTrue(todos.listConflictsByCalendar(cal.id).any { it.id == row.id })
            if (deleting) {
                assertFalse(todos.listByCalendar(cal.id).any { it.id == row.id })
                assertFalse(todos.listVisibleDueTodos().any { it.id == row.id })
                val shown = todos.get(row.id)!!
                TodoActions(todos, todoEditor, advancer).resolve(shown, cal, TodoActions.Resolution.LOCAL, zone)
                assertNotNull(todos.get(row.id)!!.deletedAtMs)
                assertEquals(ResourceSyncStatus.DELETED_LOCAL, todos.get(row.id)!!.syncStatus)
                assertEquals(cn.vectory.calwidget.core.storage.ResourceOpKind.DELETE, todoOutbox.get(row.id)!!.opKind)
                assertEquals("remote", todoOutbox.get(row.id)!!.oldEtag)
                // 每一组共用同一测试服务器，不能让已重新排队的删除消费下一组的响应。
                assertTrue(todos.settlePushDeleteSuccess(row.id, todoOutbox.get(row.id)!!.generation))
            }
        }
    }

    @Test
    fun mixedCollectionPullWithTodoSyncInitializesBothChannelsAndIsolatesMixedResource() = runBlocking {
        val eventIcs = "BEGIN:VCALENDAR\r\nVERSION:2.0\r\nBEGIN:VEVENT\r\nUID:e1\r\nDTSTAMP:20261201T000000Z\r\nDTSTART:20261221T090000Z\r\nDTEND:20261221T100000Z\r\nSUMMARY:Event 1\r\nEND:VEVENT\r\nEND:VCALENDAR\r\n"
        val todoIcs = recurringTodoIcs(uid = "t1", summary = "Todo 1")
        val mixedIcs = "BEGIN:VCALENDAR\r\nVERSION:2.0\r\nBEGIN:VEVENT\r\nUID:m1\r\nDTSTAMP:20261201T000000Z\r\nDTSTART:20261221T090000Z\r\nDTEND:20261221T100000Z\r\nSUMMARY:M\r\nEND:VEVENT\r\nBEGIN:VTODO\r\nUID:m1\r\nDTSTAMP:20261201T000000Z\r\nSUMMARY:M\r\nEND:VTODO\r\nEND:VCALENDAR\r\n"

        fun esc(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
        handler = { req ->
            val path = req.requestUrl?.encodedPath ?: ""
            val body = req.body.clone().readUtf8()
            when {
                req.method == "PROPFIND" && path.endsWith("/.well-known/caldav") -> MockResponse().setResponseCode(404)
                req.method == "PROPFIND" && body.contains("getctag") && !body.contains("resourcetype") ->
                    MockResponse().setResponseCode(207).setBody(
                        """<?xml version="1.0" encoding="utf-8"?><d:multistatus xmlns:d="DAV:" xmlns:cs="http://calendarserver.org/ns/"><d:response><d:href>/dav/tasks/</d:href><d:propstat><d:prop><cs:getctag>c1</cs:getctag><d:sync-token>tok-1</d:sync-token></d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response></d:multistatus>""",
                    )
                req.method == "PROPFIND" ->
                    MockResponse().setResponseCode(207).setBody(
                        """<?xml version="1.0" encoding="utf-8"?><d:multistatus xmlns:d="DAV:" xmlns:c="urn:ietf:params:xml:ns:caldav"><d:response><d:href>/dav/tasks/</d:href><d:propstat><d:prop><d:resourcetype><d:collection/><c:calendar/></d:resourcetype><d:displayname>Tasks</d:displayname><c:supported-calendar-component-set><c:comp name="VEVENT"/><c:comp name="VTODO"/></c:supported-calendar-component-set></d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response></d:multistatus>""",
                    )
                req.method == "REPORT" ->
                    MockResponse().setResponseCode(207).setBody(
                        """<?xml version="1.0" encoding="utf-8"?><d:multistatus xmlns:d="DAV:" xmlns:c="urn:ietf:params:xml:ns:caldav">
                          <d:response><d:href>/dav/tasks/e1.ics</d:href><d:propstat><d:prop><d:getetag>"ee1"</d:getetag><c:calendar-data>${esc(eventIcs)}</c:calendar-data></d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response>
                          <d:response><d:href>/dav/tasks/t1.ics</d:href><d:propstat><d:prop><d:getetag>"et1"</d:getetag><c:calendar-data>${esc(todoIcs)}</c:calendar-data></d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response>
                          <d:response><d:href>/dav/tasks/m1.ics</d:href><d:propstat><d:prop><d:getetag>"em1"</d:getetag><c:calendar-data>${esc(mixedIcs)}</c:calendar-data></d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response>
                          <d:sync-token>tok-2</d:sync-token>
                        </d:multistatus>""",
                    )
                else -> MockResponse().setResponseCode(404)
            }
        }

        syncEngine.sync(SyncRequest(creds, categories = setOf(SyncCategory.EVENTS, SyncCategory.TODOS)))
        val refreshedCal = calendars.get(cal.id)!!
        assertTrue(refreshedCal.eventsInitialized)
        assertTrue(refreshedCal.todosInitialized)
        assertEquals("tok-2", refreshedCal.syncToken)
        assertEquals(1, events.listByCalendar(cal.id).size)
        assertEquals("MIXED_UNSUPPORTED", calendars.getIndexedResourceKind(cal.id, "/dav/tasks/m1.ics"))
        assertEquals("VTODO", calendars.getIndexedResourceKind(cal.id, "/dav/tasks/t1.ics"))
        val normalTodo = todos.getByHref(cal.id, "/dav/tasks/t1.ics")!!
        val mixedTodo = todos.getByHref(cal.id, "/dav/tasks/m1.ics")!!
        assertFalse(normalTodo.isQuarantined)
        assertTrue(mixedTodo.isQuarantined)
        assertEquals("MIXED_COMPONENTS", mixedTodo.quarantineReason)
    }

    @Test
    fun p1_2_master412WithLaterEditGenerationPreservesLocalEditAsModified() = runBlocking {
        val m = seedCleanTodo(uid = "gen-1")
        val r = advancer.completeRecurring(m.id, Instant.parse("2026-12-01T10:30:00Z"), zone) as CompleteRecurringResult.Advanced
        // 归档后用户在本地继续编辑普通字段（version 递增，正文与远端预期下一期不同）
        val editedFields = todoEditor.index(r.master.icalendarData, "gen-1", zone).toTodoFields().copy(summary = "周报-未上传备注")
        val editedIcs = r.master.icalendarData.replace("SUMMARY:周报", "SUMMARY:周报-未上传备注")
        todos.updateLocal(m.id, editedIcs, editedFields, rruleChanged = false)

        // 远端 412 重读刚好匹配预期截止和 RRULE (COUNT=2)，但不含“未上传备注”
        val remoteNext = recurringTodoIcs(uid = "gen-1", summary = "周报", dtStart = "20261202T090000Z", due = "20261202T100000Z", rrule = "FREQ=DAILY;COUNT=2")
        handler = { req ->
            val path = req.requestUrl?.encodedPath ?: ""
            when {
                req.method == "PUT" && path == r.op.archiveHref -> MockResponse().setResponseCode(201).addHeader("ETag", "\"a1\"")
                req.method == "PUT" && path == "/dav/tasks/gen-1.ics" -> MockResponse().setResponseCode(412)
                req.method == "GET" && path == "/dav/tasks/gen-1.ics" -> MockResponse().setResponseCode(200).addHeader("ETag", "\"m-next\"").setBody(remoteNext)
                else -> MockResponse().setResponseCode(404)
            }
        }
        val rep = todoSync.pushPending(zone)
        assertEquals(1, rep.recurrenceConverged)
        assertEquals(TodoRecurrenceOpState.DONE, recurrenceOps.get(m.id, r.op.slotKey)!!.state)
        // 本地新编辑未被误标为 CLEAN：重复推进收敛为 DONE 后，后续普通 UPDATE 遇远端 412 正确保留本地编辑并落 CONFLICT
        val after = todos.get(m.id)!!
        assertEquals(ResourceSyncStatus.CONFLICT, after.syncStatus)
        assertEquals("周报-未上传备注", after.summary)
        assertNotNull(after.conflictRemoteIcs)
        assertNotNull(todoOutbox.get(m.id))
    }

    @Test
    fun p1_3_moveCleanupAbortsSourceDeleteWhenTargetDeletedRemotely() = runBlocking {
        val calB = calendars.upsert(
            cal.copy(id = "cal-b", remoteUrl = "/dav/tasks-b/", displayName = "Tasks B"),
        )
        val ics = recurringTodoIcs(uid = "mv-safe", rrule = "FREQ=DAILY")
        val todo = seedCleanTodo(uid = "mv-safe", etag = "src-e1", ics = ics)
        todos.updateLocal(todo.id, ics, todoEditor.index(ics, "mv-safe", zone).toTodoFields(), targetCalendarId = calB.id, targetHref = "/dav/tasks-b/mv-safe.ics")

        // Round 1: PUT 目标成功，DELETE 源 500 退避
        handler = { req ->
            val path = req.requestUrl?.encodedPath ?: ""
            when {
                req.method == "PUT" && path == "/dav/tasks-b/mv-safe.ics" -> MockResponse().setResponseCode(201).addHeader("ETag", "\"dst-e1\"")
                req.method == "GET" && path == "/dav/tasks-b/mv-safe.ics" -> MockResponse().setResponseCode(200).addHeader("ETag", "\"dst-e1\"").setBody(ics)
                req.method == "DELETE" && path == "/dav/tasks/mv-safe.ics" -> MockResponse().setResponseCode(500)
                else -> MockResponse().setResponseCode(404)
            }
        }
        todoSync.pushPending(zone)
        assertTrue(todoOutbox.get(todo.id)!!.isMoveCleanupOnly)

        // Round 2: 目标在远端已被删除 (404) → 取消删源，保留源副本并落冲突
        db.transaction { it.exec("UPDATE todo_outbox SET next_attempt_at_ms = 0 WHERE todo_id = ?", todo.id) }
        var sourceDeleted = false
        handler = { req ->
            val path = req.requestUrl?.encodedPath ?: ""
            when {
                req.method == "GET" && path == "/dav/tasks-b/mv-safe.ics" -> MockResponse().setResponseCode(404)
                req.method == "DELETE" && path == "/dav/tasks/mv-safe.ics" -> {
                    sourceDeleted = true
                    MockResponse().setResponseCode(204)
                }
                else -> MockResponse().setResponseCode(404)
            }
        }
        val rep = todoSync.pushPending(zone)
        assertFalse("目标已不存在时绝不能删源", sourceDeleted)
        assertEquals(1, rep.pushConflicts)
        assertEquals(ResourceSyncStatus.CONFLICT, todos.get(todo.id)!!.syncStatus)
    }

    @Test
    fun p1_5_todosOnlyCategoryDoesNotPushEventsOrWriteEvents() = runBlocking {
        val eventIcs = "BEGIN:VCALENDAR\r\nVERSION:2.0\r\nBEGIN:VEVENT\r\nUID:ev-only\r\nDTSTAMP:20261201T000000Z\r\nDTSTART:20261221T090000Z\r\nDTEND:20261221T100000Z\r\nSUMMARY:Event\r\nEND:VEVENT\r\nEND:VCALENDAR\r\n"
        val todoIcs = recurringTodoIcs(uid = "td-only", summary = "Only Todo")
        var sawEventPut = false
        fun esc(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
        handler = { req ->
            val path = req.requestUrl?.encodedPath ?: ""
            val body = req.body.clone().readUtf8()
            when {
                req.method == "PUT" -> {
                    sawEventPut = true
                    MockResponse().setResponseCode(500)
                }
                req.method == "PROPFIND" && path.endsWith("/.well-known/caldav") -> MockResponse().setResponseCode(404)
                req.method == "PROPFIND" && body.contains("getctag") && !body.contains("resourcetype") ->
                    MockResponse().setResponseCode(207).setBody(
                        """<?xml version="1.0" encoding="utf-8"?><d:multistatus xmlns:d="DAV:" xmlns:cs="http://calendarserver.org/ns/"><d:response><d:href>/dav/tasks/</d:href><d:propstat><d:prop><cs:getctag>c1</cs:getctag><d:sync-token>tok-1</d:sync-token></d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response></d:multistatus>""",
                    )
                req.method == "PROPFIND" ->
                    MockResponse().setResponseCode(207).setBody(
                        """<?xml version="1.0" encoding="utf-8"?><d:multistatus xmlns:d="DAV:" xmlns:c="urn:ietf:params:xml:ns:caldav"><d:response><d:href>/dav/tasks/</d:href><d:propstat><d:prop><d:resourcetype><d:collection/><c:calendar/></d:resourcetype><d:displayname>Tasks</d:displayname><c:supported-calendar-component-set><c:comp name="VEVENT"/><c:comp name="VTODO"/></c:supported-calendar-component-set></d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response></d:multistatus>""",
                    )
                req.method == "REPORT" ->
                    MockResponse().setResponseCode(207).setBody(
                        """<?xml version="1.0" encoding="utf-8"?><d:multistatus xmlns:d="DAV:" xmlns:c="urn:ietf:params:xml:ns:caldav">
                          <d:response><d:href>/dav/tasks/ev-only.ics</d:href><d:propstat><d:prop><d:getetag>"ee1"</d:getetag><c:calendar-data>${esc(eventIcs)}</c:calendar-data></d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response>
                          <d:response><d:href>/dav/tasks/td-only.ics</d:href><d:propstat><d:prop><d:getetag>"et1"</d:getetag><c:calendar-data>${esc(todoIcs)}</c:calendar-data></d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response>
                          <d:sync-token>tok-2</d:sync-token>
                        </d:multistatus>""",
                    )
                else -> MockResponse().setResponseCode(404)
            }
        }
        syncEngine.sync(SyncRequest(creds, categories = setOf(SyncCategory.TODOS)))
        assertFalse(sawEventPut)
        assertEquals(0, events.listByCalendar(cal.id).size)
        assertEquals(1, todos.listByCalendar(cal.id).size)
        assertFalse(calendars.get(cal.id)!!.eventsInitialized)
        assertTrue(calendars.get(cal.id)!!.todosInitialized)
        assertNull("跳过已启用 EVENTS 通道时不得推进共享 sync_token", calendars.get(cal.id)!!.syncToken)
    }

    @Test
    fun p1_5_singleCategorySyncOnDualInitializedCalendarHoldsSharedCursor() = runBlocking {
        calendars.upsert(
            cal.copy(eventsInitialized = true, todosInitialized = true, ctag = "c1", syncToken = "tok-1"),
        )
        val eventIcs = "BEGIN:VCALENDAR\r\nVERSION:2.0\r\nBEGIN:VEVENT\r\nUID:ev-skip\r\nDTSTAMP:20261201T000000Z\r\nDTSTART:20261221T090000Z\r\nDTEND:20261221T100000Z\r\nSUMMARY:Event\r\nEND:VEVENT\r\nEND:VCALENDAR\r\n"
        fun esc(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
        handler = { req ->
            val path = req.requestUrl?.encodedPath ?: ""
            val body = req.body.clone().readUtf8()
            when {
                req.method == "PROPFIND" && path.endsWith("/.well-known/caldav") -> MockResponse().setResponseCode(404)
                req.method == "PROPFIND" && body.contains("getctag") && !body.contains("resourcetype") ->
                    MockResponse().setResponseCode(207).setBody(
                        """<?xml version="1.0" encoding="utf-8"?><d:multistatus xmlns:d="DAV:" xmlns:cs="http://calendarserver.org/ns/"><d:response><d:href>/dav/tasks/</d:href><d:propstat><d:prop><cs:getctag>c2</cs:getctag><d:sync-token>tok-2</d:sync-token></d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response></d:multistatus>""",
                    )
                req.method == "PROPFIND" ->
                    MockResponse().setResponseCode(207).setBody(
                        """<?xml version="1.0" encoding="utf-8"?><d:multistatus xmlns:d="DAV:" xmlns:c="urn:ietf:params:xml:ns:caldav"><d:response><d:href>/dav/tasks/</d:href><d:propstat><d:prop><d:resourcetype><d:collection/><c:calendar/></d:resourcetype><d:displayname>Tasks</d:displayname><c:supported-calendar-component-set><c:comp name="VEVENT"/><c:comp name="VTODO"/></c:supported-calendar-component-set></d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response></d:multistatus>""",
                    )
                req.method == "REPORT" ->
                    MockResponse().setResponseCode(207).setBody(
                        """<?xml version="1.0" encoding="utf-8"?><d:multistatus xmlns:d="DAV:" xmlns:c="urn:ietf:params:xml:ns:caldav"><d:response><d:href>/dav/tasks/ev-skip.ics</d:href><d:propstat><d:prop><d:getetag>"ee2"</d:getetag><c:calendar-data>${esc(eventIcs)}</c:calendar-data></d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response><d:sync-token>tok-2</d:sync-token></d:multistatus>""",
                    )
                else -> MockResponse().setResponseCode(404)
            }
        }
        syncEngine.sync(SyncRequest(creds, categories = setOf(SyncCategory.TODOS)))
        val after = calendars.get(cal.id)!!
        assertEquals("c1", after.ctag)
        assertEquals("tok-1", after.syncToken)
        assertEquals(0, events.listByCalendar(cal.id).size)
    }

    @Test
    fun p1_3_movePut201MissingEtagWithDivergedGetBodyConflictsWithoutDeletingSource() = runBlocking {
        val calB = calendars.upsert(cal.copy(id = "cal-b", remoteUrl = "/dav/tasks-b/", displayName = "Tasks B"))
        val localIcs = recurringTodoIcs(uid = "mv-div", summary = "本地搬家", rrule = "FREQ=DAILY")
        val divergedRemote = recurringTodoIcs(uid = "mv-div", summary = "远端被替换", rrule = "FREQ=DAILY")
        val todo = seedCleanTodo(uid = "mv-div", etag = "src-e1", ics = localIcs)
        todos.updateLocal(todo.id, localIcs, todoEditor.index(localIcs, "mv-div", zone).toTodoFields(), targetCalendarId = calB.id, targetHref = "/dav/tasks-b/mv-div.ics")

        var sourceDeleted = false
        handler = { req ->
            val path = req.requestUrl?.encodedPath ?: ""
            when {
                req.method == "PUT" && path == "/dav/tasks-b/mv-div.ics" -> MockResponse().setResponseCode(201) // 无 ETag
                req.method == "GET" && path == "/dav/tasks-b/mv-div.ics" -> MockResponse().setResponseCode(200).addHeader("ETag", "\"dst-div\"").setBody(divergedRemote)
                req.method == "DELETE" && path == "/dav/tasks/mv-div.ics" -> {
                    sourceDeleted = true
                    MockResponse().setResponseCode(204)
                }
                else -> MockResponse().setResponseCode(404)
            }
        }
        val rep = todoSync.pushPending(zone)
        assertFalse("回读正文分歧时绝不能删源", sourceDeleted)
        assertEquals(1, rep.pushConflicts)
        assertEquals(ResourceSyncStatus.CONFLICT, todos.get(todo.id)!!.syncStatus)
        assertNull(todoOutbox.get(todo.id)!!.confirmedTargetHref)
    }

    @Test
    fun moveReadbackWithDifferentCalendarExtensionDoesNotDeleteSource() = runBlocking {
        val destination = calendars.upsert(cal.copy(id = "dest", remoteUrl = "/dav/dest/"))
        val row = seedCleanTodo("move-extension")
        val target = "/dav/dest/move-extension.ics"
        val other = row.icalendarData.replace("BEGIN:VTODO", "X-REMOTE-EXTENSION:other\r\nBEGIN:VTODO")
        todos.updateLocal(row.id, row.icalendarData, todoEditor.index(row.icalendarData, row.uid, zone).toTodoFields(), targetCalendarId = destination.id, targetHref = target)
        var deletes = 0
        handler = { req -> when (req.method) {
            "PUT" -> MockResponse().setResponseCode(201)
            "GET" -> MockResponse().setResponseCode(200).addHeader("ETag", "\"dst\"").setBody(other)
            "DELETE" -> { deletes++; MockResponse().setResponseCode(204) }
            else -> MockResponse().setResponseCode(404)
        } }
        val report = todoSync.pushPending(zone)
        assertEquals(0, deletes)
        assertEquals(1, report.pushConflicts)
        assertEquals(ResourceSyncStatus.CONFLICT, todos.get(row.id)!!.syncStatus)
    }

    @Test
    fun moveDeleteMultistatusFailureRemainsPending() = runBlocking {
        val destination = calendars.upsert(cal.copy(id = "dest", remoteUrl = "/dav/dest/"))
        val row = seedCleanTodo("move-multistatus")
        val target = "/dav/dest/move-multistatus.ics"
        todos.updateLocal(row.id, row.icalendarData, todoEditor.index(row.icalendarData, row.uid, zone).toTodoFields(), targetCalendarId = destination.id, targetHref = target)
        var deletes = 0
        handler = { req -> when (req.method) {
            "PUT" -> MockResponse().setResponseCode(201).addHeader("ETag", "\"dst\"")
            "GET" -> MockResponse().setResponseCode(200).addHeader("ETag", "\"dst\"").setBody(row.icalendarData)
            "DELETE" -> { deletes++; MockResponse().setResponseCode(207).setBody("""<d:multistatus xmlns:d="DAV:"><d:response><d:href>/dav/tasks/move-multistatus.ics</d:href><d:status>HTTP/1.1 412 Precondition Failed</d:status></d:response></d:multistatus>""") }
            else -> MockResponse().setResponseCode(404)
        } }
        todoSync.pushPending(zone)
        assertEquals(1, deletes)
        assertNotNull(todoOutbox.get(row.id))
        assertFalse(todoOutbox.get(row.id)!!.sourceDeleted)
        assertEquals(row.remoteHref, todos.get(row.id)!!.remoteHref)
    }

    @Test
    fun moveAcceptedThenEditedRetainsConfirmedBaselineAndUpdatesNewDraft() = runBlocking {
        val destination = calendars.upsert(cal.copy(id = "dest", remoteUrl = "/dav/dest/"))
        val row = seedCleanTodo("move-edit")
        val target = "/dav/dest/move-edit.ics"
        todos.updateLocal(row.id, row.icalendarData, todoEditor.index(row.icalendarData, row.uid, zone).toTodoFields(), targetCalendarId = destination.id, targetHref = target)
        val newer = row.icalendarData.replace("SUMMARY:周报", "SUMMARY:新稿")
        var puts = 0
        var deletes = 0
        var lastIfMatch: String? = null
        handler = { req -> when (req.method) {
            "PUT" -> {
                puts++
                if (puts == 1) MockResponse().setResponseCode(202)
                else { lastIfMatch = req.getHeader("If-Match"); MockResponse().setResponseCode(204).addHeader("ETag", "\"new\"") }
            }
            "GET" -> MockResponse().setResponseCode(200).addHeader("ETag", if (req.path == target) "\"dst\"" else "\"e1\"").setBody(row.icalendarData)
            "DELETE" -> { deletes++; MockResponse().setResponseCode(204) }
            else -> MockResponse().setResponseCode(404)
        } }
        todoSync.pushPending(zone)
        todos.updateLocal(row.id, newer, todoEditor.index(newer, row.uid, zone).toTodoFields())
        db.transaction { it.exec("UPDATE todo_outbox SET next_attempt_at_ms = 0 WHERE todo_id = ?", row.id) }
        todoSync.pushPending(zone) // 确认 202 对应的旧稿
        todoSync.pushPending(zone) // 复核目标并删除源，保留新稿待更新
        assertEquals(1, deletes)
        assertNotNull(todoOutbox.get(row.id))
        assertEquals(newer, todos.get(row.id)!!.icalendarData)
        todoSync.pushPending(zone)
        assertEquals(2, puts)
        assertEquals("\"dst\"", lastIfMatch)
        assertNull(todoOutbox.get(row.id))
        assertEquals(ResourceSyncStatus.CLEAN, todos.get(row.id)!!.syncStatus)
        assertEquals(newer, todos.get(row.id)!!.icalendarData)
    }

}
