package cn.vectory.calwidget.core.sync

import cn.vectory.calwidget.core.caldav.EtagNormalizer
import cn.vectory.calwidget.core.ical.DefaultIcsEditor
import cn.vectory.calwidget.core.model.Account
import cn.vectory.calwidget.core.model.Calendar
import cn.vectory.calwidget.core.model.OutboxOpKind
import cn.vectory.calwidget.core.model.SyncStatus
import cn.vectory.calwidget.core.storage.AccountRepository
import cn.vectory.calwidget.core.storage.CalendarRepository
import cn.vectory.calwidget.core.storage.EventRepository
import cn.vectory.calwidget.core.storage.JdbcSqlDatabase
import cn.vectory.calwidget.core.storage.OutboxRepository
import cn.vectory.calwidget.core.storage.PutCondition
import cn.vectory.calwidget.core.storage.PutResult
import cn.vectory.calwidget.core.storage.SchemaMigrator
import cn.vectory.calwidget.core.storage.draftOf
import java.time.ZoneId
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * Round 30 修复轮 2 的补充断言（独立于外部评审用例）。
 *
 * 202 Accepted 的分类：服务器只表示「已接受、尚未处理」，这次写入的结果未知——既不能结算为成功，也不是拒绝。
 * 必须给出明确的未决问题类型（可重试）、挂上退避、保留请求阶段，退避期满后先读取再决定是否重发。
 */
class Round30Fix2Test {
    @get:Rule val temp = TemporaryFolder()

    private val home = "/dav/home/"
    private val work = "/dav/work/"
    private val uid = "round30-fix2"
    private val name = "$uid.ics"
    private val zone = ZoneId.of("UTC")
    private val editor = DefaultIcsEditor()

    private fun ics(title: String): String = listOf(
        "BEGIN:VCALENDAR", "VERSION:2.0", "PRODID:-//CalWidget//Round 30//ZH", "BEGIN:VEVENT",
        "UID:$uid", "DTSTAMP:20261101T080000Z", "DTSTART:20261102T090000Z", "DTEND:20261102T100000Z", "SUMMARY:$title",
        "END:VEVENT", "END:VCALENDAR", "",
    ).joinToString("\r\n")

    private inner class Fixture : AutoCloseable {
        val fake = FakeRadicale()
        var now = 1793433600000L
        private var ids = 0
        val db = JdbcSqlDatabase(temp.newFile("round30-fix2.db").absolutePath).also { SchemaMigrator.migrate(it) }
        val calendars = CalendarRepository(db) { now }
        val outbox = OutboxRepository(db) { now }
        val events = EventRepository(db, editor, zone, { now }, { "round30-fix2-${++ids}" }, outbox)
        lateinit var id: String
        val row get() = checkNotNull(events.get(id))
        val entry get() = outbox.get(id)

        suspend fun init() {
            fake.start()
            AccountRepository(db) { now }.upsert(
                Account(Account.SINGLE_ACCOUNT_ID, fake.baseUrl, "mar", "mar", null, null, now, now),
            )
            for ((calendarId, path) in listOf("home" to home, "work" to work)) {
                fake.addCalendar(path, calendarId)
                calendars.upsert(
                    Calendar(calendarId, Account.SINGLE_ACCOUNT_ID, path, calendarId, null, null, true, false, false, true, null, null, 0, now),
                )
            }
            fake.putResource(home, name, ics("Initial"))
            val initialReport = sync()
            assertTrue(initialReport.errors.toString(), initialReport.errors.isEmpty())
            id = events.listByCalendar("home").single { it.uid == uid }.id
        }

        suspend fun sync(force: Boolean = false): SyncReport = DefaultSyncEngine(
            SimpleHttpClient(fake.baseUrl), calendars, events, outbox, editor, { now }, zoneProvider = { zone },
        ).sync(CalDavCredentials(fake.baseUrl, "mar", "secret"), forceFullPull = force)

        fun move() {
            now += 1000
            events.move(id, "work")
        }

        fun edit(title: String) {
            now += 1000
            events.update(id, draftOf(row, editor, zone).copy(summary = title))
        }

        /** 只看写入 / 单成员读取请求（忽略 REPORT / PROPFIND 等发现类请求），保持先后顺序。 */
        fun writeAndMemberReads(): List<String> = synchronized(fake.requestLog) {
            fake.requestLog.filter { it.method == "PUT" || it.method == "DELETE" || it.method == "GET" }
                .map { "${it.method} ${it.path}" }
        }

        override fun close() {
            fake.shutdown()
            db.close()
        }
    }

    private fun test(block: suspend Fixture.() -> Unit) {
        Fixture().use { fixture -> runBlocking { fixture.block() } }
    }

    @Test fun acceptedSourceDeleteIsClassifiedPendingWithBackoffAndRecheckedAfterBackoff() = test {
        init()
        move()
        fake.beforeProcessing = { req ->
            if (req.method == "DELETE" && req.path == home + name) MockResponse().setResponseCode(202) else null
        }
        val result = sync()
        // 未决：既不是冲突也不是永久错误，计入退避重试
        assertEquals(1, result.pushRetrying)
        assertEquals(0, result.pushConflicts)
        assertEquals(0, result.pushErrors)
        val issue = result.issues.single { it.phase == SyncPhase.PUSH }
        assertEquals(SyncIssueKind.ACCEPTED_PENDING, issue.kind)
        assertEquals(SyncSeverity.PROBLEM, issue.severity)
        assertEquals(202, issue.httpStatus)
        assertTrue(issue.retryable)
        assertTrue(result.hasRetryableFailures)
        // 请求阶段保留：源副本未记为已删除、本次 DELETE 的条件标签落库、尝试号与退避时间写入
        val pending = checkNotNull(entry)
        assertEquals(OutboxOpKind.MOVE, pending.opKind)
        assertFalse(pending.sourceDeleted)
        val sourceDeleteEtag = checkNotNull(pending.sourceDeleteEtag)
        assertEquals(1, pending.attemptCount)
        assertEquals(now + DefaultSyncEngine.defaultBackoff(0), pending.nextAttemptAtMs)
        assertNotNull(fake.resource(home, name))
        assertNotNull(fake.resource(work, name))
        assertEquals(listOf("DELETE $home$name"), fake.requests("DELETE").map { "${it.method} ${it.path}" })

        // 退避期内（条目未到期）：不推送、不发任何 DELETE，条目保持未决与原退避时刻
        fake.clearLog()
        now += 1000
        val withinBackoff = sync()
        assertTrue(fake.requests("DELETE").isEmpty())
        assertTrue(fake.requests("PUT").isEmpty())
        assertEquals(0, withinBackoff.pushRetrying)
        assertEquals(OutboxOpKind.MOVE, entry?.opKind)
        assertEquals(sourceDeleteEtag, entry?.sourceDeleteEtag)
        assertEquals(now - 1000 + DefaultSyncEngine.defaultBackoff(0), entry?.nextAttemptAtMs)
        assertNotNull(fake.resource(home, name))

        // 退避期满：先读源副本（标签仍是请求时的那一个，证明服务器尚未处理或处理结果与请求一致），再带同一条件重发一次
        fake.clearLog()
        now = checkNotNull(entry?.nextAttemptAtMs)
        fake.beforeProcessing = null
        val settled = sync()
        assertEquals(0, settled.pushRetrying)
        assertEquals(0, settled.pushConflicts)
        assertEquals(0, settled.pushErrors)
        val deletes = fake.requests("DELETE")
        assertEquals(1, deletes.size)
        assertEquals(home + name, deletes.single().path)
        assertEquals(sourceDeleteEtag, EtagNormalizer.normalize(deletes.single().getHeader("If-Match")))
        assertNull(fake.resource(home, name))
        assertNotNull(fake.resource(work, name))
        assertTrue(outbox.listAll().isEmpty())
        assertEquals(SyncStatus.CLEAN, row.syncStatus)
        assertEquals(work + name, row.remoteHref)
    }

    @Test fun acceptedUpdatePutIsClassifiedPendingKeepsAttemptUnknownAndRechecksAfterBackoff() = test {
        init()
        val original = fake.resource(home, name)!!
        edit("Local edit")
        val submitted = row.icalendarData
        fake.beforeProcessing = { req ->
            if (req.method == "PUT" && req.path == home + name && req.getHeader("If-Match") != null) MockResponse().setResponseCode(202) else null
        }
        val result = sync()
        assertEquals(1, result.pushRetrying)
        assertEquals(0, result.pushConflicts)
        assertEquals(0, result.pushErrors)
        val issue = result.issues.single { it.phase == SyncPhase.PUSH }
        assertEquals(SyncIssueKind.ACCEPTED_PENDING, issue.kind)
        assertEquals(202, issue.httpStatus)
        assertTrue(issue.retryable)
        // 这次尝试按「结果未知」留痕，行不结算为 CLEAN、不贴服务器尚未给出的新标签
        val attempts = outbox.putAttemptLog(id, home + name)
        assertEquals(listOf(PutResult.UNKNOWN), attempts.map { it.result })
        assertEquals(PutCondition.IF_MATCH, attempts.single().condKind)
        assertEquals(original.etag, attempts.single().condEtag)
        assertEquals(submitted, attempts.single().ics)
        assertEquals(SyncStatus.MODIFIED_LOCAL, row.syncStatus)
        assertEquals(EtagNormalizer.normalize(original.etag), EtagNormalizer.normalize(row.etag))
        assertEquals("Local edit", row.summary)
        val nextAt = checkNotNull(entry?.nextAttemptAtMs)
        assertEquals(now + DefaultSyncEngine.defaultBackoff(0), nextAt)
        assertEquals(1, entry?.attemptCount)
        assertEquals(original.ics, fake.resource(home, name)!!.ics)

        // 退避期内（条目未到期）：不发任何写入，行与尝试记录保持未决
        fake.clearLog()
        now += 1000
        assertEquals(0, sync().pushRetrying)
        assertTrue(fake.requests("PUT").isEmpty())
        assertEquals(nextAt, entry?.nextAttemptAtMs)
        assertEquals(1, entry?.attemptCount)
        assertEquals(SyncStatus.MODIFIED_LOCAL, row.syncStatus)

        // 退避期满：服务器仍是旧版（这次 202 从未被处理）→ 先 GET 核实，再按值以原条件重推，恰一次 PUT
        fake.clearLog()
        now = nextAt
        fake.beforeProcessing = null
        val settled = sync()
        assertEquals(0, settled.pushRetrying)
        assertEquals(0, settled.pushConflicts)
        assertEquals(0, settled.pushErrors)
        val puts = fake.requests("PUT")
        assertEquals(1, puts.size)
        assertEquals(EtagNormalizer.normalize(original.etag), EtagNormalizer.normalize(puts.single().getHeader("If-Match")))
        assertEquals("GET $home$name", writeAndMemberReads().first())
        assertEquals(SyncStatus.CLEAN, row.syncStatus)
        assertEquals("Local edit", fake.resource(home, name)!!.ics.substringAfter("SUMMARY:").substringBefore("\r"))
        assertEquals(EtagNormalizer.normalize(fake.resource(home, name)!!.etag), EtagNormalizer.normalize(row.etag))
        assertTrue(outbox.listAll().isEmpty())
    }
}
