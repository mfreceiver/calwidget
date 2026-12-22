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
    fun frozenCalendarBlocksTodoPushUntilRediscovered() = runBlocking {
        // 删除屏障（docs/DESIGN.md §14.5）：清单处于 remote_missing 冻结时，待办 outbox 条目不推送、不消耗、不改退避。
        val master = seedCleanTodo()
        todos.updateLocal(master.id, master.icalendarData, todoEditor.index(master.icalendarData, "rec-1", zone).toTodoFields().copy(summary = "冻结期间的本地编辑"))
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
}
