package cn.vectory.calwidget.core.sync

import cn.vectory.calwidget.core.caldav.CalDavClient
import cn.vectory.calwidget.core.domain.WidgetAgendaProjector
import cn.vectory.calwidget.core.ical.DefaultIcsEditor
import cn.vectory.calwidget.core.model.Account
import cn.vectory.calwidget.core.model.Calendar
import cn.vectory.calwidget.core.model.Event
import cn.vectory.calwidget.core.model.EventDraft
import cn.vectory.calwidget.core.model.EventTiming
import cn.vectory.calwidget.core.model.OutboxOpKind
import cn.vectory.calwidget.core.model.SyncStatus
import cn.vectory.calwidget.core.model.TodoCompat
import cn.vectory.calwidget.core.storage.AccountRepository
import cn.vectory.calwidget.core.storage.CalendarRepository
import cn.vectory.calwidget.core.storage.DefaultSeriesRepository
import cn.vectory.calwidget.core.storage.EventRepository
import cn.vectory.calwidget.core.storage.EventRepository.RemoteUpsertResult
import cn.vectory.calwidget.core.storage.OutboxRepository
import cn.vectory.calwidget.core.storage.SqlDatabase
import cn.vectory.calwidget.core.storage.openInMemorySchema
import cn.vectory.calwidget.core.storage.snapshotBudget
import cn.vectory.calwidget.core.storage.snapshotWindow
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.SocketPolicy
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
import java.time.ZoneId
import kotlinx.coroutines.runBlocking

/**
 * [DefaultSyncEngine] 对内存版 Radicale（[FakeRadicale]）走真实 HTTP 的端到端测试（DESIGN §6.2 M2 验收场景 ①–⑦）。
 */
class DefaultSyncEngineTest {

    private class FakeClock(var current: Long) {
        fun now(): Long = current
    }

    private lateinit var db: SqlDatabase
    private lateinit var fake: FakeRadicale
    private lateinit var client: SimpleHttpClient
    private lateinit var calendars: CalendarRepository
    private lateinit var events: EventRepository
    private lateinit var outbox: OutboxRepository
    private val clock = FakeClock(NOW)
    private var idCounter = 0

    @Before
    fun setUp() {
        db = openInMemorySchema()
        fake = FakeRadicale().also { it.start() }
        client = SimpleHttpClient(fake.baseUrl)
        calendars = CalendarRepository(db, clock::now)
        outbox = OutboxRepository(db, clock::now)
        events = EventRepository(db, DefaultIcsEditor(), ZONE, clock::now, { "id${++idCounter}" }, outbox)
        // calendars.account_id 外键指向 accounts；同步引擎本身不管理账户行，测试需先落一条单账户记录
        AccountRepository(db, clock::now).upsert(
            Account(Account.SINGLE_ACCOUNT_ID, fake.baseUrl, "user", "user", null, null, clock.now(), clock.now()),
        )
    }

    @After
    fun tearDown() {
        fake.shutdown()
        db.close()
    }

    // ----------------------------------------------------------------------------------------- 工具

    private fun engine(http: CalDavClient = client) = DefaultSyncEngine(http, calendars, events, outbox, DefaultIcsEditor(), clock::now)

    /** 接入 todoSync 的引擎：等价于「任务 ↔ 服务器」已开启（`allowTodos = true`）的套件形态。 */
    private fun suiteEngine(http: CalDavClient = client) =
        DefaultSyncEngine(http, calendars, events, outbox, DefaultIcsEditor(), clock::now, todoSync = TodoSyncEngine(http, db))

    private suspend fun sync(forceFullPull: Boolean = false, http: CalDavClient = client, target: DefaultSyncEngine? = null): SyncReport =
        (target ?: engine(http)).sync(CalDavCredentials(fake.baseUrl, "user", "pass"), forceFullPull)

    private fun seedCalendar(id: String, path: String, displayName: String): Calendar {
        // 普通日程同步夹具：显式宣告 VEVENT（默认夹具省略属性 = UNKNOWN，新行不再默认开启日程通道）。
        fake.addCalendar(path, displayName, components = listOf("VEVENT"))
        return calendars.upsert(
            Calendar(
                id = id, accountId = "default", remoteUrl = path, displayName = displayName, remoteColor = null, localColor = null,
                isVisible = true, isLocalReadonly = false, remoteReadonly = false, supportsSyncToken = true, ctag = null,
                syncToken = null, sortOrder = 0, updatedAtMs = clock.now(),
            ),
        )
    }

    /** 升级前入库的既有未分类行（channel_revision = 0）：显式给出通道与兼容位，模拟旧版本写入的历史选择。
     *  默认不宣告组件（UNKNOWN，即升级前未核实的旧行）；[declared] 非 UNKNOWN 时同步宣告对应组件。 */
    private fun seedUnclassified(
        id: String,
        path: String,
        displayName: String,
        eventsEnabled: Boolean,
        todosEnabled: Boolean,
        compat: TodoCompat = TodoCompat.OFF,
        declared: Calendar.DeclaredComponents = Calendar.DeclaredComponents.UNKNOWN,
    ): Calendar {
        fake.addCalendar(path, displayName, components = declared.remoteComponents)
        return calendars.upsert(
            Calendar(
                id = id, accountId = "default", remoteUrl = path, displayName = displayName, remoteColor = null, localColor = null,
                isVisible = true, isLocalReadonly = false, remoteReadonly = false, supportsSyncToken = true, ctag = null,
                syncToken = null, sortOrder = 0, updatedAtMs = clock.now(),
                declaredComponents = declared, eventsEnabled = eventsEnabled, todosEnabled = todosEnabled,
                channelRevision = 0L, todoCompat = compat,
            ),
        )
    }

    private val Calendar.DeclaredComponents.remoteComponents: List<String>
        get() = when (this) {
            Calendar.DeclaredComponents.VEVENT -> listOf("VEVENT")
            Calendar.DeclaredComponents.VTODO_ONLY -> listOf("VTODO")
            Calendar.DeclaredComponents.BOTH -> listOf("VEVENT", "VTODO")
            else -> emptyList()
        }

    private fun byUid(calendarId: String, uid: String): Event? = events.listByCalendar(calendarId, includeDeleted = true).firstOrNull { it.uid == uid }

    private fun draft(summary: String, day: Int = 5) = EventDraft(
        summary = summary,
        timing = EventTiming.Timed(Instant.parse("2026-01-%02dT02:00:00Z".format(day)), Instant.parse("2026-01-%02dT03:00:00Z".format(day))),
    )

    private fun ics(uid: String, summary: String, start: String = "20260105T100000Z", end: String = "20260105T110000Z") = """
        BEGIN:VCALENDAR
        VERSION:2.0
        PRODID:-//Fake//Radicale//EN
        BEGIN:VEVENT
        UID:$uid
        DTSTAMP:20260101T000000Z
        DTSTART:$start
        DTEND:$end
        SUMMARY:$summary
        END:VEVENT
        END:VCALENDAR
    """.trimIndent().replace("\n", "\r\n")

    private fun bodyOf(method: String) = fake.requests(method).map { it.body.clone().readUtf8() }

    /** 远端先改（新 ETag），本地再改别的字段，然后同步 ⇒ 412 分叉为 CONFLICT。 */
    private suspend fun fork(calendarId: String, eventId: String, uid: String, remoteSummary: String, localSummary: String, name: String) {
        fake.putResource("/user/work/", name, ics(uid, remoteSummary))
        events.update(eventId, draft(localSummary))
        val report = sync()
        assertEquals(1, report.pushConflicts)
        assertEquals(SyncStatus.CONFLICT, events.get(eventId)!!.syncStatus)
        assertTrue(outbox.listAll().isEmpty())
    }

    // ----------------------------------------------------------------------------------------- 场景 ①

    @Test
    fun `非标准 href 编辑时 PUT 到存储的远端路径`() {
        runBlocking {
            val work = seedCalendar("work", "/user/work/", "工作")
            val remote = fake.putResource("/user/work/", "not-a-uid-name.ics", ics("odd@calwidget", "远端标题"))
            val inserted = events.upsertFromRemote(work.id, "odd@calwidget", "/user/work/not-a-uid-name.ics", remote.etag, remote.ics)
            assertTrue(inserted is RemoteUpsertResult.Inserted)
            val id = (inserted as RemoteUpsertResult.Inserted).event.id
            events.update(id, draft("本地改"))
            fake.clearLog()

            val report = sync()

            assertEquals(1, report.pushed)
            assertEquals(report.errors.toString(), emptyList<String>(), report.errors)
            val put = fake.requests("PUT").single()
            assertEquals("/user/work/not-a-uid-name.ics", put.path)
            assertEquals("\"${remote.etag}\"", put.getHeader("If-Match"))
            assertNull(put.getHeader("If-None-Match"))
            val row = events.get(id)!!
            assertEquals(SyncStatus.CLEAN, row.syncStatus)
            assertEquals("/user/work/not-a-uid-name.ics", row.remoteHref)
            assertEquals(fake.resource("/user/work/", "not-a-uid-name.ics")!!.etag, row.etag)
            assertEquals(1, fake.resourceCount("/user/work/"))
        }
    }

    // ----------------------------------------------------------------------------------------- 场景 ②

    @Test
    fun `跨日历移动先 PUT 目标再 DELETE 旧资源`() {
        runBlocking {
            val a = seedCalendar("a", "/user/a/", "A")
            val b = seedCalendar("b", "/user/b/", "B")
            sync()
            val created = events.create(a.id, draft("会议"))
            sync()
            val uid = created.uid
            val oldHref = "/user/a/$uid.ics"
            val old = fake.resource("/user/a/", "$uid.ics")
            assertNotNull(old)

            events.move(created.id, b.id)
            assertEquals(OutboxOpKind.MOVE, outbox.get(created.id)!!.opKind)
            fake.clearLog()
            val report = sync()

            assertEquals(report.errors.toString(), emptyList<String>(), report.errors)
            assertEquals(1, report.pushed)
            val put = fake.requests("PUT").single()
            assertEquals("/user/b/$uid.ics", put.path)
            assertEquals("*", put.getHeader("If-None-Match"))
            val delete = fake.requests("DELETE").single()
            assertEquals(oldHref, delete.path)
            assertEquals("\"${old!!.etag}\"", delete.getHeader("If-Match"))
            val row = events.get(created.id)!!
            assertEquals(SyncStatus.CLEAN, row.syncStatus)
            assertEquals(b.id, row.calendarId)
            assertEquals("/user/b/$uid.ics", row.remoteHref)
            assertNull(fake.resource("/user/a/", "$uid.ics"))
            assertNotNull(fake.resource("/user/b/", "$uid.ics"))
            assertTrue(outbox.listAll().isEmpty())
        }
    }

    @Test
    fun 跨日历移动第二步失败后只重试删除() {
        runBlocking {
            val a = seedCalendar("a", "/user/a/", "A")
            val b = seedCalendar("b", "/user/b/", "B")
            sync()
            val created = events.create(a.id, draft("会议"))
            sync()
            val uid = created.uid
            val oldHref = "/user/a/$uid.ics"
            events.move(created.id, b.id)
            fake.beforeProcessing = { req -> if (req.method == "DELETE") MockResponse().setResponseCode(503) else null }
            fake.clearLog()

            val failed = sync(forceFullPull = true)

            assertNotNull(fake.resource("/user/a/", "$uid.ics"))
            assertNull(byUid(a.id, uid))
            assertEquals(0, failed.pushed)
            assertEquals(1, failed.pushRetrying)
            val row = events.get(created.id)!!
            assertEquals(b.id, row.calendarId)
            assertEquals("/user/b/$uid.ics", row.remoteHref)
            assertNotNull(fake.resource("/user/b/", "$uid.ics")!!.etag)
            val entry = outbox.get(created.id)!!
            assertEquals(OutboxOpKind.MOVE, entry.opKind)
            assertNull(entry.targetHref)
            assertEquals(oldHref, entry.oldRemoteHref)
            assertEquals(1, entry.attemptCount)
            assertTrue(entry.nextAttemptAtMs!! > clock.now())

            fake.beforeProcessing = null
            fake.clearLog()
            clock.current += 31_000
            val retried = sync()

            assertEquals(retried.errors.toString(), emptyList<String>(), retried.errors)
            assertEquals(1, retried.pushed)
            assertTrue(fake.requests("PUT").isEmpty())
            assertEquals(oldHref, fake.requests("DELETE").single().path)
            val done = events.get(created.id)!!
            assertEquals(SyncStatus.CLEAN, done.syncStatus)
            assertEquals(b.id, done.calendarId)
            assertTrue(outbox.listAll().isEmpty())
        }
    }

    /** 移动第二步失败后用户又删除了事件：删除推送失败期间，源日历全量拉取不能把旧资源当作新事件复活。 */
    @Test
    fun `移动第二步失败后被删除且删除推送失败时旧资源不被复活`() {
        runBlocking {
            val a = seedCalendar("a", "/user/a/", "A")
            val b = seedCalendar("b", "/user/b/", "B")
            sync()
            val created = events.create(a.id, draft("会议"))
            sync()
            val uid = created.uid
            events.move(created.id, b.id)
            fake.beforeProcessing = { req -> if (req.method == "DELETE") MockResponse().setResponseCode(503) else null }
            assertEquals(1, sync(forceFullPull = true).pushRetrying)

            events.delete(created.id)
            fake.clearLog()
            val failed = sync(forceFullPull = true)

            assertEquals(OutboxOpKind.DELETE, outbox.get(created.id)!!.opKind)
            assertEquals(1, failed.pushRetrying)
            assertEquals(failed.errors.toString(), 0, failed.pulledInserted)
            assertNull(byUid(a.id, uid))
            assertNotNull(fake.resource("/user/a/", "$uid.ics"))
            assertNotNull(fake.resource("/user/b/", "$uid.ics"))

            fake.beforeProcessing = null
            clock.current += 31_000
            val done = sync()

            assertTrue(done.errors.toString(), done.errors.isEmpty())
            assertTrue(outbox.listAll().isEmpty())
            assertNull(fake.resource("/user/a/", "$uid.ics"))
            assertNull(fake.resource("/user/b/", "$uid.ics"))
        }
    }

    // ----------------------------------------------------------------------------------------- 场景 ③

    @Test
    fun `PUT 无 ETag 时回查补全 ETag`() {
        runBlocking {
            // PUT 不带 ETag：先 GET 一次（同一条响应里的正文与标签成对），正文仍是提交的那份才采信这条响应自带的 ETag
            fake.omitEtagOnPut = true
            val work = seedCalendar("work", "/user/work/", "工作")
            val created = events.create(work.id, draft("回查"))
            fake.clearLog()

            val report = sync()

            assertEquals(1, report.pushed)
            val href = "/user/work/${created.uid}.ics"
            assertTrue(fake.requests("GET").any { it.path == href })
            assertTrue(fake.requests("PROPFIND").none { it.path == href && it.getHeader("Depth") == "0" })
            val stored = events.get(created.id)!!
            assertEquals(SyncStatus.CLEAN, stored.syncStatus)
            assertEquals(fake.resource("/user/work/", "${created.uid}.ics")!!.etag, stored.etag)
            assertEquals(href, stored.remoteHref)

            // GET 也不带 ETag：再 PROPFIND Depth 0，同一条成功响应里的 getetag 与 calendar-data 成对采信
            fake.omitEtagOnGet = true
            val second = events.create(work.id, draft("回查二"))
            fake.clearLog()
            val report2 = sync()
            assertEquals(1, report2.pushed)
            val href2 = "/user/work/${second.uid}.ics"
            assertTrue(fake.requests("PROPFIND").any { it.path == href2 && it.getHeader("Depth") == "0" })
            val stored2 = events.get(second.id)!!
            assertEquals(SyncStatus.CLEAN, stored2.syncStatus)
            assertEquals(fake.resource("/user/work/", "${second.uid}.ics")!!.etag, stored2.etag)
            assertEquals(href2, stored2.remoteHref)
            fake.omitEtagOnGet = false
            fake.omitEtagOnPut = false
        }
    }

    // ----------------------------------------------------------------------------------------- 场景 ④

    @Test
    fun `CREATE 超时后重试遇 412 不认领未确认的副本`() {
        runBlocking {
            val work = seedCalendar("work", "/user/work/", "工作")
            sync()
            val created = events.create(work.id, draft("超时"))
            val shortClient = SimpleHttpClient(fake.baseUrl, readTimeoutMs = 500)
            fake.beforeResponse = { req -> if (req.method == "PUT") MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE) else null }

            val first = sync(http = shortClient)

            assertEquals(1, first.pushRetrying)
            assertEquals(0, first.pushed)
            var row = events.get(created.id)!!
            assertEquals(SyncStatus.NEW_LOCAL, row.syncStatus)
            val entry = outbox.get(created.id)!!
            assertEquals(OutboxOpKind.CREATE, entry.opKind)
            assertEquals(1, entry.attemptCount)
            assertNotNull(entry.lastError)
            assertTrue(entry.nextAttemptAtMs!! > clock.now())
            assertEquals(1, fake.resourceCount("/user/work/")) // 服务器其实已写入

            fake.beforeResponse = null
            fake.clearLog()
            clock.current += 31_000
            val second = sync(http = shortClient)

            // Round 30 契约（astra Q2 方案 C）：首次 PUT 的结果未知。新目标上即使回读到与本行逐字相同的正文，对客户端也与他端独立写入的副本
            // 不可区分——不认领、不发 If-Match 覆盖；保留本地稿与服务器上的那份副本，进入可处理的 ERROR（快照取自目标路径）
            assertEquals(second.errors.toString(), 1, second.errors.size)
            assertEquals(0, second.pushed)
            assertEquals(1, fake.requests("PUT").size)
            assertEquals(1, fake.requests("GET").size)
            assertTrue(fake.requests("PUT").none { it.getHeader("If-Match") != null })
            row = events.get(created.id)!!
            assertEquals(SyncStatus.ERROR, row.syncStatus)
            assertEquals(created.icalendarData, row.icalendarData)
            assertEquals("/user/work/${created.uid}.ics", row.conflictRemoteHref)
            assertEquals(fake.resource("/user/work/", "${created.uid}.ics")!!.etag, row.conflictRemoteEtag)
            assertEquals(1, fake.resourceCount("/user/work/"))
            assertEquals(1, events.listByCalendar(work.id).size)

            // 已进入待处理状态（outbox 已移除）：之后的同步不再向目标路径重发，也不再重复报错——错误随行展示，直到用户处理
            clock.current += 31_000
            fake.clearLog()
            val third = sync(http = shortClient)
            assertEquals(0, third.errors.size)
            assertTrue(fake.requests("PUT").isEmpty())
            assertTrue(fake.requests("DELETE").isEmpty())
            assertEquals(SyncStatus.ERROR, events.get(created.id)?.syncStatus)
        }
    }

    // ----------------------------------------------------------------------------------------- 场景 ⑤

    @Test
    fun `UPDATE 遇 412 分叉并支持三种消解`() {
        runBlocking {
            val work = seedCalendar("work", "/user/work/", "工作")
            fake.putResource("/user/work/", "u1.ics", ics("u1@calwidget", "远端标题"))
            sync()
            val row = byUid(work.id, "u1@calwidget")!!
            assertEquals(SyncStatus.CLEAN, row.syncStatus)

            fork(work.id, row.id, "u1@calwidget", "远端标题 v2", "本地标题", "u1.ics")
            val forked = events.get(row.id)!!
            assertTrue(forked.conflictRemoteIcs!!.contains("远端标题 v2"))
            assertNotNull(forked.conflictRemoteEtag)
            assertFalse(forked.conflictRemoteDeleted)

            // 保留本地：下次同步以远端 ETag If-Match 强制覆盖
            events.resolveConflictKeepLocal(row.id)
            fake.clearLog()
            val keep = sync()
            assertEquals(keep.errors.toString(), emptyList<String>(), keep.errors)
            assertEquals(1, keep.pushed)
            val put = fake.requests("PUT").single()
            assertEquals("\"${forked.conflictRemoteEtag}\"", put.getHeader("If-Match"))
            val kept = events.get(row.id)!!
            assertEquals(SyncStatus.CLEAN, kept.syncStatus)
            assertEquals("本地标题", kept.summary)

            // 采用远端：本地回到远端版本，不再推送
            fork(work.id, row.id, "u1@calwidget", "远端标题 v3", "本地标题 2", "u1.ics")
            fake.clearLog()
            events.resolveConflictTakeRemote(row.id)
            val take = sync()
            assertTrue(fake.requests("PUT").isEmpty())
            assertEquals(0, take.pushed)
            val taken = events.get(row.id)!!
            assertEquals(SyncStatus.CLEAN, taken.syncStatus)
            assertEquals("远端标题 v3", taken.summary)

            // 另存副本：原事件回到远端版本，副本作为新事件推送
            fork(work.id, row.id, "u1@calwidget", "远端标题 v4", "本地标题 3", "u1.ics")
            val copy = events.resolveConflictSaveAsCopy(row.id)
            val original = events.get(row.id)!!
            assertEquals(SyncStatus.CLEAN, original.syncStatus)
            assertEquals("远端标题 v4", original.summary)
            assertEquals(SyncStatus.NEW_LOCAL, copy.syncStatus)
            assertEquals("本地标题 3", copy.summary)
            fake.clearLog()
            val copyReport = sync()
            assertEquals(1, copyReport.pushed)
            assertTrue(fake.requests("PUT").any { it.path == "/user/work/${copy.uid}.ics" })
            val pushedCopy = events.get(copy.id)!!
            assertEquals(SyncStatus.CLEAN, pushedCopy.syncStatus)
            assertEquals(2, fake.resourceCount("/user/work/"))
            assertEquals(2, events.listByCalendar(work.id).size)
        }
    }

    @Test
    fun `UPDATE 遇远端已删除时标记冲突`() {
        runBlocking {
            val work = seedCalendar("work", "/user/work/", "工作")
            fake.putResource("/user/work/", "u1.ics", ics("u1@calwidget", "远端标题"))
            sync()
            val row = byUid(work.id, "u1@calwidget")!!
            events.update(row.id, draft("本地标题"))
            fake.deleteResource("/user/work/", "u1.ics")

            val report = sync()

            assertEquals(1, report.pushConflicts)
            val forked = events.get(row.id)!!
            assertEquals(SyncStatus.CONFLICT, forked.syncStatus)
            assertTrue(forked.conflictRemoteDeleted)
            assertEquals("本地标题", forked.summary)
            assertTrue(outbox.listAll().isEmpty())
        }
    }

    // ----------------------------------------------------------------------------------------- 场景 ⑥

    @Test
    fun 本地只读日历拒绝创建且不产生推送() {
        runBlocking {
            val work = seedCalendar("work", "/user/work/", "工作")
            sync()
            calendars.updateLocalFlags(work.id, true, true, null)

            val error = assertThrows(IllegalStateException::class.java) { events.create(work.id, draft("只读")) }

            assertEquals("日历为只读", error.message)
            assertTrue(outbox.listAll().isEmpty())
            fake.clearLog()
            val report = sync()
            assertTrue(fake.requests("PUT").isEmpty())
            assertEquals(0, report.pushed)
            assertTrue(events.listByCalendar(work.id).isEmpty())
        }
    }

    // ----------------------------------------------------------------------------------------- 场景 ⑦

    @Test
    fun `sync_token 失效时清空 token 并全量对账`() {
        runBlocking {
            val work = seedCalendar("work", "/user/work/", "工作")
            fake.putResource("/user/work/", "u1.ics", ics("u1@calwidget", "一"))
            fake.putResource("/user/work/", "u2.ics", ics("u2@calwidget", "二"))
            fake.putResource("/user/work/", "u3.ics", ics("u3@calwidget", "三"))
            val first = sync()
            assertEquals(first.errors.toString(), emptyList<String>(), first.errors)
            assertEquals(3, first.pulledInserted)
            assertEquals(1, first.pulledCalendars)
            val after = calendars.get(work.id)!!
            assertNotNull(after.syncToken)
            assertNotNull(after.ctag)
            assertTrue(after.supportsSyncToken)
            assertEquals(3, events.listByCalendar(work.id).size)

            val idle = sync()
            assertEquals(1, idle.skippedByCtag)
            assertEquals(0, idle.pulledInserted)

            for (code in listOf(403, 412)) {
                // 远端删除发生在 token 失效期间：增量拉取已不可能，必须全量对账才能发现
                fake.deleteResource("/user/work/", "u2.ics")
                fake.rejectSyncTokenStatus = code
                fake.putResource("/user/work/", "u3.ics", ics("u3@calwidget", "三（改）"))
                fake.clearLog()
                val report = sync()
                assertTrue(report.errors.toString(), report.errors.isEmpty())
                assertEquals(0, report.skippedByCtag)
                assertTrue(report.pulledDeleted >= 1)
                assertNull(byUid(work.id, "u2@calwidget"))
                assertEquals("三（改）", byUid(work.id, "u3@calwidget")!!.summary)
                assertEquals(2, events.listByCalendar(work.id).size)
                val reports = bodyOf("REPORT")
                assertEquals(2, reports.size)
                assertTrue(reports[0].contains("<d:sync-token>"))
                assertFalse(reports[1].contains("<d:sync-token>"))
                val refreshed = calendars.get(work.id)!!
                assertNotNull(refreshed.syncToken)
                // token 恢复有效后：ctag 与 token 都未变 → 再次跳过
                fake.rejectSyncTokenStatus = null
                val again = sync()
                assertEquals(1, again.skippedByCtag)
                fake.putResource("/user/work/", "u2.ics", ics("u2@calwidget", "二"))
                sync()
            }
        }
    }

    @Test
    fun `ctag 未变但 token 变化仍然拉取`() {
        runBlocking {
            val work = seedCalendar("work", "/user/work/", "工作")
            fake.freezeCtag = true
            fake.putResource("/user/work/", "u1.ics", ics("u1@calwidget", "一"))
            sync()
            fake.putResource("/user/work/", "u1.ics", ics("u1@calwidget", "一（改）"))

            val report = sync()

            assertEquals(0, report.skippedByCtag)
            assertEquals(1, report.pulledUpdated)
            assertEquals("一（改）", byUid(work.id, "u1@calwidget")!!.summary)
        }
    }

    @Test
    fun 强制全量拉取对账远端删除() {
        runBlocking {
            val work = seedCalendar("work", "/user/work/", "工作")
            fake.freezeCtag = true
            fake.putResource("/user/work/", "u1.ics", ics("u1@calwidget", "一"))
            fake.putResource("/user/work/", "u2.ics", ics("u2@calwidget", "二"))
            sync()
            fake.deleteResource("/user/work/", "u2.ics")

            val forced = sync(forceFullPull = true)

            assertEquals(0, forced.skippedByCtag)
            assertTrue(forced.pulledDeleted >= 1)
            assertNull(byUid(work.id, "u2@calwidget"))
            assertNotNull(byUid(work.id, "u1@calwidget"))
            assertTrue(fake.requests("REPORT").none { it.body.clone().readUtf8().contains("<d:sync-token>") })
        }
    }

    // ----------------------------------------------------------------------------------------- 退回与隔离

    @Test
    fun `sync_collection 不支持时退回时间窗查询`() {
        runBlocking {
            val work = seedCalendar("work", "/user/work/", "工作")
            fake.syncCollectionStatus = 405
            fake.putResource("/user/work/", "in.ics", ics("in@calwidget", "窗口内"))
            fake.putResource("/user/work/", "old.ics", ics("old@calwidget", "很久以前", start = "20200301T100000Z", end = "20200301T110000Z"))
            events.upsertFromRemote(work.id, "ghost@calwidget", "/user/work/ghost.ics", "g1", ics("ghost@calwidget", "幽灵"))
            events.upsertFromRemote(
                work.id, "ancient@calwidget", "/user/work/ancient.ics", "a1",
                ics("ancient@calwidget", "远古", start = "20190301T100000Z", end = "20190301T110000Z"),
            )

            val report = sync()

            assertEquals(report.errors.toString(), emptyList<String>(), report.errors)
            assertEquals(1, report.pulledInserted)
            assertTrue(report.pulledDeleted >= 1)
            assertTrue(bodyOf("REPORT").any { it.contains("calendar-query") && it.contains("time-range") })
            val after = calendars.get(work.id)!!
            assertFalse(after.supportsSyncToken)
            assertNotNull(after.ctag)
            assertNull(after.syncToken)
            assertNotNull(byUid(work.id, "in@calwidget"))
            assertNull(byUid(work.id, "ghost@calwidget")) // 窗口内且远端已不存在 → 删除
            assertNotNull(byUid(work.id, "ancient@calwidget")) // 窗口外不动

            fake.clearLog()
            val second = sync()
            assertEquals(1, second.skippedByCtag)
            assertTrue(fake.requests("REPORT").isEmpty())
        }
    }

    @Test
    fun 单个日历拉取失败不影响其他日历() {
        runBlocking {
            seedCalendar("a", "/user/a/", "A")
            seedCalendar("b", "/user/b/", "B")
            fake.putResource("/user/b/", "b1.ics", ics("b1@calwidget", "B 事件"))
            fake.beforeResponse = { req -> if (req.method == "REPORT" && req.path == "/user/a/") MockResponse().setResponseCode(503) else null }

            val report = sync()

            assertEquals(report.errors.toString(), 1, report.errors.size)
            assertEquals(SyncIssue(SyncPhase.PULL, SyncIssueKind.SERVER, httpStatus = 503), report.issues.single())
            assertEquals(1, report.pulledInserted)
            assertEquals(1, report.pulledCalendars)
            assertNotNull(byUid("b", "b1@calwidget"))
        }
    }

    @Test
    fun `发现路径受限且已有日历未变只记录提示`() = runBlocking {
        seedCalendar("a", "/user/a/", "A")
        assertFalse(sync().hasProblems)
        fake.beforeProcessing = { req ->
            if (req.path in setOf(FakeRadicale.WELL_KNOWN, "/")) MockResponse().setResponseCode(403) else null
        }
        val report = sync()
        assertEquals(1, report.skippedByCtag)
        assertFalse(report.hasProblems)
        assertFalse(report.hasRetryableFailures)
        assertEquals(SyncSeverity.NOTICE, report.issues.single().severity)
    }

    @Test
    fun `无日历且发现耗尽给出明确诊断`() = runBlocking {
        // 发现「已连接但无清单」不是失败（NOTICE），但诊断仍必须是 NO_CALENDARS 而不是静默成功
        val report = sync()
        assertFalse(report.hasProblems)
        assertFalse(report.hasRetryableFailures)
        val issue = report.issues.single()
        assertEquals(SyncIssueKind.NO_CALENDARS, issue.kind)
        assertEquals(SyncSeverity.NOTICE, issue.severity)
    }

    /** 没有本地日历且发现失败时，必须如实报告发现失败的真实原因（如登录页），不能误报成「未发现日历」。 */
    @Test
    fun `无日历且服务器返回非 DAV 响应时报告真实原因而非未发现日历`() = runBlocking {
        fake.beforeProcessing = { MockResponse().setResponseCode(200).setBody("<html><body>请登录</body></html>") }
        val report = sync()
        assertTrue(report.issues.toString(), report.hasProblems)
        assertFalse(report.issues.toString(), report.hasRetryableFailures)
        assertEquals(SyncIssueKind.PROTOCOL, report.issues.single().kind)
    }

    @Test
    fun `非法目标不能把路径失败降级为提示`() = runBlocking {
        val local = seedCalendar("a", "/user/a/", "A")
        calendars.upsert(local.copy(remoteUrl = "https://other.invalid/cal/"))
        fake.beforeProcessing = { MockResponse().setResponseCode(403) }
        val report = sync()
        assertTrue(report.hasProblems)
        assertEquals(setOf(SyncIssueKind.NO_CALENDARS, SyncIssueKind.INVALID_TARGET), report.issues.map { it.kind }.toSet())
    }

    @Test
    fun `缺失权限保留已有日历状态并保守处理新日历`() = runBlocking {
        seedCalendar("a", "/user/a/", "A")
        seedCalendar("b", "/user/b/", "B").let { calendars.upsert(it.copy(remoteReadonly = true, isLocalReadonly = true)) }
        fake.addCalendar("/user/new/", "新日历")
        fake.omitPrivileges = true
        assertFalse(sync().hasProblems)
        assertFalse(calendars.get("a")!!.remoteReadonly)
        assertTrue(calendars.get("b")!!.remoteReadonly)
        assertTrue(calendars.getByRemoteUrl("/user/new/")!!.remoteReadonly)

        fake.omitPrivileges = false
        fake.addCalendar("/user/a/", "A", writable = false)
        assertFalse(sync().hasProblems)
        assertTrue(calendars.get("a")!!.remoteReadonly)
        assertFalse(calendars.get("b")!!.remoteReadonly)
        assertTrue(calendars.get("b")!!.isReadonly)
        assertTrue(calendars.getByRemoteUrl("/user/new/")!!.isEditable)
    }

    @Test
    fun `发现到的 CalDAV 颜色按存储约定入库并保留已有颜色`() = runBlocking {
        seedCalendar("a", "/user/a/", "A")
        fake.addCalendar("/user/b/", "B", color = "#2F6BFF80")
        fake.addCalendar("/user/a/", "A", color = "#802F6BFF")
        assertFalse(sync().hasProblems)
        // 新日历与已有日历都归一化为不透明的大写 #RRGGBB（远端 alpha 丢弃）。
        assertEquals("#2F6BFF", calendars.getByRemoteUrl("/user/b/")!!.remoteColor)
        assertEquals("#802F6B", calendars.get("a")!!.remoteColor)
        // 远端不再给出颜色、或给出无法解析的颜色：保留已有颜色，不抹成默认。
        fake.addCalendar("/user/a/", "A", color = null)
        assertFalse(sync().hasProblems)
        assertEquals("#802F6B", calendars.get("a")!!.remoteColor)
        fake.addCalendar("/user/a/", "A", color = "not-a-color")
        assertFalse(sync().hasProblems)
        assertEquals("#802F6B", calendars.get("a")!!.remoteColor)
    }

    @Test
    fun `新发现集合按服务器宣告能力推导启用通道且不覆盖用户分类`() = runBlocking {
        // 旧规则一律 events_enabled=1 / todos_enabled=0：独立待办集合永远进不了待办页。
        // 接入 todoSync 的引擎 = 「任务 ↔ 服务器」已开启；游标不会被「待办通道开但被跳过」扣住。
        fake.addCalendar("/user/tasks/", "任务清单", components = listOf("VTODO"))
        fake.addCalendar("/user/mixed/", "混合", components = listOf("VEVENT", "VTODO"))
        fake.addCalendar("/user/work/", "工作", components = listOf("VEVENT"))
        fake.addCalendar("/user/legacy/", "未宣告")
        assertFalse(sync(target = suiteEngine()).hasProblems)

        val tasks = requireNotNull(calendars.getByRemoteUrl("/user/tasks/"))
        assertEquals(Calendar.DeclaredComponents.VTODO_ONLY, tasks.declaredComponents)
        assertFalse(tasks.eventsEnabled)
        assertTrue(tasks.todosEnabled)
        assertEquals(0L, tasks.channelRevision)
        val mixed = requireNotNull(calendars.getByRemoteUrl("/user/mixed/"))
        assertEquals(Calendar.DeclaredComponents.BOTH, mixed.declaredComponents)
        assertTrue(mixed.eventsEnabled)
        assertFalse(mixed.todosEnabled)
        assertEquals(TodoCompat.OFF, mixed.todoCompat)
        val work = requireNotNull(calendars.getByRemoteUrl("/user/work/"))
        assertEquals(Calendar.DeclaredComponents.VEVENT, work.declaredComponents)
        assertTrue(work.eventsEnabled)
        assertFalse(work.todosEnabled)
        // FakeRadicale 对未宣告集合完全省略属性 → UNKNOWN：新行两通道都关（默认公式收紧）。
        val legacy = requireNotNull(calendars.getByRemoteUrl("/user/legacy/"))
        assertEquals(Calendar.DeclaredComponents.UNKNOWN, legacy.declaredComponents)
        assertFalse(legacy.eventsEnabled || legacy.todosEnabled)
        // 仅日程通道启用：混合集合的共享游标正常提交。
        assertNotNull(mixed.ctag)

        // 用户在「日历管理」里把任务清单改成只开日程：再次发现只刷新远端元数据，不碰用户的分类。
        calendars.updateChannelFlags(tasks.id, eventsEnabled = true, todosEnabled = false)
        fake.addCalendar("/user/tasks/", "任务清单-改名", components = listOf("VTODO"))
        assertFalse(sync(target = suiteEngine()).hasProblems)
        val reclassified = requireNotNull(calendars.get(tasks.id))
        assertEquals("任务清单-改名", reclassified.displayName)
        assertTrue(reclassified.eventsEnabled)
        assertFalse(reclassified.todosEnabled)
    }

    @Test
    fun `任务类别未启用时新发现集合不默认开启待办通道`() = runBlocking {
        // 本夹具引擎未接入 todoSync = 「任务 ↔ 服务器」关闭：若混合 / 独立待办集合仍默认开待办通道，
        // 引擎会因「已启用通道被跳过」扣住共享游标并每轮全量重拉。
        val mixedPath = "/user/mixed/"
        fake.addCalendar("/user/tasks/", "任务清单", components = listOf("VTODO"))
        fake.addCalendar(mixedPath, "混合", components = listOf("VEVENT", "VTODO")).let { fake.putResource(mixedPath, "meeting.ics", ics("uid-mixed-1", "混合日程")) }
        fake.addCalendar("/user/legacy/", "未宣告")
        assertFalse(sync().hasProblems)

        val tasks = requireNotNull(calendars.getByRemoteUrl("/user/tasks/"))
        assertFalse(tasks.eventsEnabled || tasks.todosEnabled)
        val mixed = requireNotNull(calendars.getByRemoteUrl(mixedPath))
        assertTrue(mixed.eventsEnabled)
        assertFalse(mixed.todosEnabled)
        assertEquals(0L, mixed.channelRevision)
        // 省略属性的 legacy 行是 UNKNOWN：新行默认公式两者都关。
        val legacy = requireNotNull(calendars.getByRemoteUrl("/user/legacy/"))
        assertFalse(legacy.eventsEnabled || legacy.todosEnabled)
        // 没有被跳过的已启用通道：混合集合的共享游标正常提交。
        assertNotNull(mixed.ctag)

        // 随后开启任务类别：独立待办集合在再次发现时自动补开待办通道（不递增 revision）；
        // 新发现的混合集合不再默认开启待办通道（需用户显式开启兼容）。
        assertFalse(sync(target = suiteEngine()).hasProblems)
        assertFalse(calendars.getByRemoteUrl(mixedPath)!!.todosEnabled)
        assertEquals(0L, calendars.getByRemoteUrl(mixedPath)!!.channelRevision)
        val reopened = requireNotNull(calendars.getByRemoteUrl("/user/tasks/"))
        assertTrue(reopened.todosEnabled)
        assertFalse(reopened.eventsEnabled)
        assertEquals(0L, reopened.channelRevision)
    }

    @Test
    fun `单类别请求只缩小本轮范围不按请求类别改写未分类集合的默认通道`() = runBlocking {
        // 全局开关（suiteCategories）视为日程 + 待办均开启：本轮只请求待办 / 只请求日程也不得把混合集合的日程 / 待办通道关掉，
        // 否则会破坏「双通道集合单类别请求扣住共享游标」的不变量（TodoSyncEngineTest p1_5）。
        val mixedPath = "/user/mixed/"
        fake.addCalendar(mixedPath, "混合", components = listOf("VEVENT", "VTODO")).let { fake.putResource(mixedPath, "meeting.ics", ics("uid-mixed-1", "混合日程")) }
        // 新发现的混合集合不再默认双开：预置已获兼容授权（LEGACY）且双通道开启的既有未分类行。
        val seeded = seedUnclassified("mixed", mixedPath, "混合", eventsEnabled = true, todosEnabled = true, compat = TodoCompat.LEGACY, declared = Calendar.DeclaredComponents.BOTH)
        val engine = suiteEngine()
        val credentials = CalDavCredentials(fake.baseUrl, "user", "pass")

        assertFalse(engine.sync(SyncRequest(credentials, categories = setOf(SyncCategory.TODOS))).hasProblems)
        val mixed = requireNotNull(calendars.getByRemoteUrl(mixedPath))
        assertTrue(mixed.eventsEnabled && mixed.todosEnabled)
        assertEquals(TodoCompat.LEGACY, mixed.todoCompat)
        assertEquals(0L, mixed.channelRevision)

        assertFalse(engine.sync(SyncRequest(credentials, categories = setOf(SyncCategory.EVENTS), suiteCategories = SyncCategory.ALL)).hasProblems)
        assertTrue(calendars.getByRemoteUrl(mixedPath)!!.eventsEnabled)
        assertTrue(calendars.getByRemoteUrl(mixedPath)!!.todosEnabled)
    }

    @Test
    fun `既有未分类集合再次发现时按宣告能力修正通道且已分类集合不动`() = runBlocking {
        // 旧规则入库的独立待办集合：events_enabled=1 / todos_enabled=0 且从未被用户分类（channel_revision = 0）
        val legacyTasks = seedCalendar("tasks", "/user/tasks/", "任务清单")
        val classified = seedCalendar("mixed", "/user/mixed/", "混合")
        // 用户在「日历管理」里把混合集合分类为只开待办（与宣告推导的默认值相反）
        calendars.updateChannelFlags(classified.id, eventsEnabled = false, todosEnabled = true)
        fake.addCalendar("/user/tasks/", "任务清单", components = listOf("VTODO"))
        fake.addCalendar("/user/mixed/", "混合", components = listOf("VEVENT", "VTODO"))

        assertFalse(sync(target = suiteEngine()).hasProblems)
        val tasks = requireNotNull(calendars.get(legacyTasks.id))
        assertEquals(Calendar.DeclaredComponents.VTODO_ONLY, tasks.declaredComponents)
        assertFalse(tasks.eventsEnabled)
        assertTrue(tasks.todosEnabled)
        // 自动修正不递增 revision：仍视为未经用户分类。
        assertEquals(0L, tasks.channelRevision)
        val mixed = requireNotNull(calendars.get(classified.id))
        assertEquals(Calendar.DeclaredComponents.BOTH, mixed.declaredComponents)
        assertFalse(mixed.eventsEnabled)
        assertTrue(mixed.todosEnabled)
        assertEquals(1L, mixed.channelRevision)
    }

    @Test
    fun `既有未核实行再次发现仍为 UNKNOWN 时保留原有日程通道`() = runBlocking {
        // 升级前入库的未宣告集合：events_enabled=1 / todos_enabled=0 / channel_revision=0。
        // 默认公式收紧（UNKNOWN 不再默认开日程）不得清零旧日程；再次发现仍为 UNKNOWN 也不是关闭的证据。
        for (eventsEnabled in listOf(true, false)) {
            val id = if (eventsEnabled) "unknown-open" else "unknown-closed"
            val path = "/user/$id/"
            val seeded = seedUnclassified(id, path, "未宣告", eventsEnabled = eventsEnabled, todosEnabled = false)

            assertFalse(sync(target = suiteEngine()).hasProblems)

            val row = requireNotNull(calendars.get(seeded.id))
            assertEquals(Calendar.DeclaredComponents.UNKNOWN, row.declaredComponents)
            assertEquals("升级前开启的日程通道必须保留", eventsEnabled, row.eventsEnabled)
            assertFalse(row.todosEnabled)
            assertEquals(TodoCompat.OFF, row.todoCompat)
            assertEquals(0L, row.channelRevision)
        }
    }

    @Test
    fun `服务器明确以 404 propstat 表示不支持组件集时按 ABSENT 仅开日程`() = runBlocking {
        fake.addCalendar("/user/absent/", "无组件集", componentSetAbsent = true)
        assertFalse(sync(target = suiteEngine()).hasProblems)
        val row = requireNotNull(calendars.getByRemoteUrl("/user/absent/"))
        assertEquals(Calendar.DeclaredComponents.ABSENT, row.declaredComponents)
        assertTrue(row.eventsEnabled)
        assertFalse(row.todosEnabled)
        assertEquals(TodoCompat.OFF, row.todoCompat)
        assertEquals(0L, row.channelRevision)
    }

    @Test
    fun `全局暂停再开启待办类别不清除兼容授权且旧未核实行日程不丢`() = runBlocking {
        val seeded = seedUnclassified("unknown", "/user/unknown/", "未宣告", eventsEnabled = true, todosEnabled = false)
        val mixed = seedUnclassified("mixed", "/user/mixed/", "混合", eventsEnabled = true, todosEnabled = true, compat = TodoCompat.LEGACY)
        fake.addCalendar("/user/mixed/", "混合", components = listOf("VEVENT", "VTODO"))

        // 仅有日程类别（任务类别暂停）：兼容授权保留，待办通道暂停；旧未核实行日程不丢。
        assertFalse(sync().hasProblems)
        assertTrue(calendars.get(seeded.id)!!.eventsEnabled)
        val paused = requireNotNull(calendars.get(mixed.id))
        assertEquals(TodoCompat.LEGACY, paused.todoCompat)
        assertFalse(paused.todosEnabled)
        assertTrue(paused.eventsEnabled)

        // 任务类别恢复：兼容行待办补开，授权不变；未核实行日程仍开。
        assertFalse(sync(target = suiteEngine()).hasProblems)
        val resumed = requireNotNull(calendars.get(mixed.id))
        assertEquals(TodoCompat.LEGACY, resumed.todoCompat)
        assertTrue(resumed.todosEnabled)
        assertTrue(calendars.get(seeded.id)!!.eventsEnabled)
        assertFalse(calendars.get(seeded.id)!!.todosEnabled)
    }

    @Test
    fun `P3 跨入口通道回归：暂停 → 仅待办请求 → UNKNOWN 观察 → 恢复类别 → 重新发现，日程值、兼容授权与分类版本逐步保留`() = runBlocking {
        // 存量未核实行（历史选择日程开）、混合兼容行（双开 + LEGACY）、已显式分类的行（revision 1，仅待办）
        val unknown = seedUnclassified("unknown", "/user/unknown/", "未宣告", eventsEnabled = true, todosEnabled = false)
        val mixed = seedUnclassified(
            "mixed", "/user/mixed/", "混合", eventsEnabled = true, todosEnabled = true, compat = TodoCompat.LEGACY,
            declared = Calendar.DeclaredComponents.BOTH,
        )
        val explicit = seedUnclassified(
            "explicit", "/user/explicit/", "已分类", eventsEnabled = true, todosEnabled = false, compat = TodoCompat.ON,
            declared = Calendar.DeclaredComponents.VEVENT,
        )
        // 用户显式改为仅待办：channelRevision 递增到 1，此后任何自动分类都不得触碰
        requireNotNull(calendars.updateChannelFlags(explicit.id, eventsEnabled = false, todosEnabled = true))
        assertEquals(1L, requireNotNull(calendars.get(explicit.id)).channelRevision)
        val credentials = CalDavCredentials(fake.baseUrl, "user", "pass")

        fun snapshot(id: String): String {
            val row = requireNotNull(calendars.get(id))
            return "events=${row.eventsEnabled} todos=${row.todosEnabled} rev=${row.channelRevision} compat=${row.todoCompat} declared=${row.declaredComponents}"
        }
        val unknownExpect = "events=true todos=false rev=0 compat=OFF declared=UNKNOWN"
        val explicitExpect = "events=false todos=true rev=1 compat=ON declared=VEVENT"

        // 1) 全局暂停待办类别（套件类别仅日程；请求仍为全类别）：未核实行日程不丢；兼容行待办暂停但授权保留；已分类行完全不动
        assertFalse(suiteEngine().sync(SyncRequest(credentials, suiteCategories = setOf(SyncCategory.EVENTS))).hasProblems)
        assertEquals(unknownExpect, snapshot(unknown.id))
        assertEquals("events=true todos=false rev=0 compat=LEGACY declared=BOTH", snapshot(mixed.id))
        assertEquals(explicitExpect, snapshot(explicit.id))

        // 2) 仅待办请求：未核实行无授权不补开；兼容行待办补开、授权不变
        assertFalse(suiteEngine().sync(SyncRequest(credentials, categories = setOf(SyncCategory.TODOS))).hasProblems)
        assertEquals(unknownExpect, snapshot(unknown.id))
        assertEquals("events=true todos=true rev=0 compat=LEGACY declared=BOTH", snapshot(mixed.id))
        assertEquals(explicitExpect, snapshot(explicit.id))

        // 3) UNKNOWN 观察（全类别同步再次发现，服务器仍省略属性）：未核实行日程仍开
        assertFalse(sync(target = suiteEngine()).hasProblems)
        assertEquals(unknownExpect, snapshot(unknown.id))
        assertEquals("events=true todos=true rev=0 compat=LEGACY declared=BOTH", snapshot(mixed.id))
        assertEquals(explicitExpect, snapshot(explicit.id))

        // 4) 恢复类别（类别钩子入口对未分类行重算默认通道）
        assertEquals(0, calendars.applyDeclaredChannelDefaultsToUnclassified(eventsEnabled = true, todosEnabled = true))
        assertEquals(unknownExpect, snapshot(unknown.id))
        assertEquals(explicitExpect, snapshot(explicit.id))

        // 5) 手动重新发现（新集合按新默认矩阵：VEVENT → 仅日程；旧行不受影响）
        fake.addCalendar("/user/new/", "新集合", components = listOf("VEVENT"))
        assertFalse(sync(target = suiteEngine()).hasProblems)
        assertEquals("events=true todos=false rev=0 compat=OFF declared=VEVENT", snapshot(requireNotNull(calendars.getByRemoteUrl("/user/new/")).id))
        assertEquals(unknownExpect, snapshot(unknown.id))
        assertEquals("events=true todos=true rev=0 compat=LEGACY declared=BOTH", snapshot(mixed.id))
        assertEquals(explicitExpect, snapshot(explicit.id))
    }

    @Test
    fun `删除结果不明的冻结清单在普通同步中不拉取不推送不重发 DELETE`() = runBlocking {
        val work = seedCalendar("work", "/user/work/", "工作")
        val remote = fake.putResource("/user/work/", "a.ics", ics("frozen-1@calwidget", "已同步"))
        val inserted = events.upsertFromRemote(work.id, "frozen-1@calwidget", "/user/work/a.ics", remote.etag, remote.ics)
        assertTrue(inserted is RemoteUpsertResult.Inserted)
        assertFalse(sync().hasProblems)
        // DELETE 已发出但结果不明：清单行冻结（remote_missing = 1），服务器侧实际已删除（家目录列表不再出现）。
        assertTrue(requireNotNull(calendars.markRemoteMissing(work.id, true)).remoteMissing)
        fake.calendars.remove("/user/work/")
        events.update((inserted as RemoteUpsertResult.Inserted).event.id, draft("冻结期间的本地编辑"))
        fake.clearLog()

        val report = sync()

        assertFalse(report.hasProblems)
        assertEquals(0, report.pushed)
        assertTrue(fake.requests("PUT").isEmpty())
        assertTrue(fake.requests("DELETE").isEmpty())
        assertTrue(fake.requests("PROPFIND").none { it.path!!.startsWith("/user/work") })
        assertEquals(1, outbox.listAll().size)
        assertTrue(requireNotNull(calendars.get(work.id)).remoteMissing)

        // 重新发现到同一 remote_url（如服务器侧恢复）：普通发现不得解冻（冻结位只能经只读核实入口清除），本地值保留，仍不推送。
        fake.addCalendar("/user/work/", "工作").resources["/user/work/a.ics"] = remote
        fake.clearLog()
        assertFalse(sync().hasProblems)
        val stillFrozen = requireNotNull(calendars.get(work.id))
        assertTrue(stillFrozen.remoteMissing)
        assertEquals(work.id, stillFrozen.id)
        assertEquals("工作", stillFrozen.displayName)
        assertTrue(fake.requests("PUT").isEmpty())
        assertTrue(fake.requests("DELETE").isEmpty())
        assertEquals(1, outbox.listAll().size)
    }

    @Test
    fun `普通发现的重新发现只刷新远端元数据：冻结位保持为 1`() = runBlocking {
        val work = seedCalendar("work", "/user/work/", "工作")
        assertTrue(requireNotNull(calendars.markRemoteMissing(work.id, true)).remoteMissing)
        val rediscovered = requireNotNull(
            calendars.updateDiscoveredMeta(work.id, "新名字", "#112233", true, Calendar.DeclaredComponents.VEVENT, TodoCompat.OFF),
        )
        assertTrue(rediscovered.remoteMissing)
        // 冻结行只刷新远端颜色，名称 / 只读 / 声明与通道保持冻结前状态
        assertEquals("工作", rediscovered.displayName)
        assertEquals("#112233", rediscovered.remoteColor)
        assertTrue(requireNotNull(calendars.get(work.id)).remoteMissing)
    }

    @Test
    fun `同步起步：待决创建的只读恢复先于普通发现，未决 href 的集合不被普通发现登记`() = runBlocking {
        val pending = "/user/pending-todo/"
        fake.addCalendar(pending, "待决清单", components = listOf("VTODO"))
        fake.addCalendar("/user/work/", "工作", components = listOf("VEVENT"))
        fake.clearLog()
        val order = mutableListOf<String>()
        val target = DefaultSyncEngine(
            client, calendars, events, outbox, DefaultIcsEditor(), clock::now,
            todoSync = TodoSyncEngine(client, db),
            pendingCreateRecovery = {
                order += "recovery@propfind=${fake.requests("PROPFIND").size}"
                null
            },
            pendingCreateHref = { pending },
        )

        assertFalse(sync(target = target).hasProblems)

        // 恢复在普通发现之前执行（当时尚未发出任何 PROPFIND）；待决 href 的集合未被登记，其余集合正常导入
        assertEquals(listOf("recovery@propfind=0"), order)
        assertNull(calendars.list().firstOrNull { it.remoteUrl == pending })
        assertNotNull(calendars.list().firstOrNull { it.remoteUrl == "/user/work/" })
    }

    @Test
    fun `同一 ctag 同步日历色并保留本地覆盖与各自的快照颜色`() = runBlocking {
        val work = "/user/work/"
        val home = "/user/home/"
        fake.freezeCtag = true
        // 显式宣告为纯日程集合：本用例只验证颜色与 ctag，不绑定「未宣告集合的默认通道」策略。
        val workResources = fake.addCalendar(work, "工作", color = "red", components = listOf("VEVENT")).resources
        fake.addCalendar(home, "家庭", color = "DarkSlateGrey", components = listOf("VEVENT"))
        for (path in listOf(work, home)) {
            fake.putResource(path, "meeting.ics", ics("shared-uid", "同名日程"))
        }

        assertFalse(sync().hasProblems)
        val imported = requireNotNull(calendars.getByRemoteUrl(work))
        val homeId = requireNotNull(calendars.getByRemoteUrl(home)).id
        assertEquals("#FF0000", imported.remoteColor)
        assertNull(imported.localColor)
        assertNotNull(imported.ctag)
        calendars.updateLocalFlags(imported.id, isVisible = true, isLocalReadonly = false, localColor = "#8E4EC6")

        for (color in listOf("#18A45C80", null, "unknown-color")) {
            fake.addCalendar(work, "工作", color = color, components = listOf("VEVENT")).resources.putAll(workResources)
            assertFalse(sync().hasProblems)
            val stored = requireNotNull(calendars.get(imported.id))
            assertEquals(imported.ctag, stored.ctag)
            assertEquals("#18A45C", stored.remoteColor)
            assertEquals("#8E4EC6", stored.localColor)
            assertEquals("#8E4EC6", stored.effectiveColor)
        }

        val restored = requireNotNull(
            calendars.updateLocalFlags(imported.id, isVisible = true, isLocalReadonly = false, localColor = null),
        )
        assertNull(restored.localColor)
        assertEquals("#18A45C", restored.effectiveColor)

        val read = DefaultSeriesRepository(db).query(snapshotWindow("2026-01-05", "2026-01-12", ZONE), ZONE, snapshotBudget)
        val rows = WidgetAgendaProjector.projectAll(Instant.parse("2026-01-05T00:00:00Z"), ZONE, read).rows
        assertEquals(2, rows.size)
        assertEquals(
            mapOf(imported.id to "#18A45C", homeId to "#2F4F4F"),
            rows.associate { it.occurrence.id.seriesKey.calendarId to it.calendar.effectiveColor },
        )
    }

    @Test
    fun `HTTP 鉴权拒绝保留本地操作且不会退避重试或回显服务器内容`() = runBlocking {
        seedCalendar("a", "/user/a/", "日历私密名")
        val event = events.create("a", draft("事件私密名"))
        fake.beforeProcessing = { req ->
            if (req.method == "PUT") MockResponse().setResponseCode(401)
                .setHeader("X-Private", "private-test-header").setBody("内容私密名")
            else null
        }
        val report = sync()
        assertTrue(report.hasProblems)
        assertFalse(report.hasRetryableFailures)
        assertEquals(SyncIssue(SyncPhase.PUSH, SyncIssueKind.AUTH, httpStatus = 401), report.issues.single())
        assertEquals("服务器拒绝验证账户（HTTP 401）", outbox.get(event.id)!!.lastError)
        assertFalse(report.errors.joinToString().contains("私密名"))
        assertFalse(report.errors.joinToString().contains("private-test-header"))
    }

    // ----------------------------------------------------------------------------------------- 删除

    @Test
    fun `本地删除推送 DELETE 并移除行`() {
        runBlocking {
            val work = seedCalendar("work", "/user/work/", "工作")
            val remote = fake.putResource("/user/work/", "u1.ics", ics("u1@calwidget", "一"))
            sync()
            val row = byUid(work.id, "u1@calwidget")!!
            events.delete(row.id)
            assertEquals(OutboxOpKind.DELETE, outbox.get(row.id)!!.opKind)
            fake.clearLog()

            val report = sync()

            assertEquals(1, report.pushed)
            val delete = fake.requests("DELETE").single()
            assertEquals("/user/work/u1.ics", delete.path)
            assertEquals("\"${remote.etag}\"", delete.getHeader("If-Match"))
            assertNull(events.get(row.id))
            assertTrue(outbox.listAll().isEmpty())
            assertNull(fake.resource("/user/work/", "u1.ics"))
        }
    }

    @Test
    fun `DELETE 遇 412 标记错误后可选择强制删除`() {
        runBlocking {
            val work = seedCalendar("work", "/user/work/", "工作")
            fake.putResource("/user/work/", "u1.ics", ics("u1@calwidget", "一"))
            sync()
            val row = byUid(work.id, "u1@calwidget")!!
            events.delete(row.id)
            val changed = fake.putResource("/user/work/", "u1.ics", ics("u1@calwidget", "一（他人改）"))

            val report = sync()

            assertEquals(1, report.pushConflicts)
            val errored = events.get(row.id)!!
            assertEquals(SyncStatus.ERROR, errored.syncStatus)
            assertNotNull(errored.deletedAtMs) // 状态被打成 ERROR，但 deleted_at_ms 保留，供「强制删除」回到 DELETED_LOCAL
            assertNotNull(errored.lastError)
            assertEquals(changed.etag, errored.conflictRemoteEtag)
            assertTrue(outbox.listAll().isEmpty())

            events.resolveConflictKeepLocal(row.id)
            assertEquals(SyncStatus.DELETED_LOCAL, events.get(row.id)!!.syncStatus)
            fake.clearLog()
            val forced = sync()
            assertEquals(1, forced.pushed)
            assertEquals("\"${changed.etag}\"", fake.requests("DELETE").single().getHeader("If-Match"))
            assertNull(events.get(row.id))
            assertNull(fake.resource("/user/work/", "u1.ics"))
        }
    }

    companion object {
        private val ZONE = ZoneId.of("Asia/Shanghai")
        private const val NOW = 1_768_000_000_000L
    }
}
