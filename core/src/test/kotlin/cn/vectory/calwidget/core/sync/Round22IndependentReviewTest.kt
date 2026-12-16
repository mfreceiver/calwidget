package cn.vectory.calwidget.core.sync

import cn.vectory.calwidget.core.ical.DefaultIcsEditor
import cn.vectory.calwidget.core.model.Account
import cn.vectory.calwidget.core.model.Calendar
import cn.vectory.calwidget.core.model.Event
import cn.vectory.calwidget.core.model.OutboxOpKind
import cn.vectory.calwidget.core.model.SyncStatus
import cn.vectory.calwidget.core.storage.AccountRepository
import cn.vectory.calwidget.core.storage.CalendarRepository
import cn.vectory.calwidget.core.storage.EventRepository
import cn.vectory.calwidget.core.storage.JdbcSqlDatabase
import cn.vectory.calwidget.core.storage.OutboxRepository
import cn.vectory.calwidget.core.storage.PutCondition
import cn.vectory.calwidget.core.storage.PutResult
import cn.vectory.calwidget.core.storage.RecreateBaselineKind
import cn.vectory.calwidget.core.storage.SchemaMigrator
import cn.vectory.calwidget.core.storage.draftOf
import java.time.ZoneId
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class Round22IndependentReviewTest {
    @get:Rule val temp = TemporaryFolder()

    private val a = "/user/alpha/"
    private val b = "/user/bravo/"
    private val c = "/user/charlie/"
    private val uid = "round22-independent"
    private val name = "$uid.ics"
    private val zone = ZoneId.of("UTC")
    private val editor = DefaultIcsEditor()

    private fun body(title: String, id: String = uid, exception: Boolean = false): String {
        val main = listOf(
            "BEGIN:VCALENDAR", "VERSION:2.0", "PRODID:-//Review//EN", "BEGIN:VEVENT",
            "UID:$id", "DTSTAMP:20261001T120000Z", "DTSTART:20261002T120000Z",
            "DTEND:20261002T130000Z", "SUMMARY:$title", "RRULE:FREQ=DAILY;COUNT=3", "END:VEVENT",
        )
        val extra = listOf(
            "BEGIN:VEVENT", "UID:$id", "DTSTAMP:20261001T130000Z", "RECURRENCE-ID:20261003T120000Z",
            "DTSTART:20261003T150000Z", "DTEND:20261003T160000Z", "SUMMARY:remote-only-exception", "END:VEVENT",
        )
        return (main + (if (exception) extra else emptyList()) + listOf("END:VCALENDAR", "")).joinToString("\r\n")
    }

    private fun same(expected: String, actual: String?): Boolean =
        actual != null && editor.sameContent(expected, actual, uid, zone)

    private inner class Fixture {
        val fake = FakeRadicale()
        val dbPath = temp.newFile("review.db").absolutePath
        var db = JdbcSqlDatabase(dbPath).also { SchemaMigrator.migrate(it) }
        var now = 1790870400000L
        var count = 0
        var calendars = CalendarRepository(db) { now }
        var outbox = OutboxRepository(db) { now }
        var events = repository()
        lateinit var eventId: String
        val row get() = checkNotNull(events.get(eventId))
        val entry get() = outbox.get(eventId)
        val fallbackName get() = "$uid-$eventId.ics"
        val fallback get() = a + fallbackName

        fun repository() = EventRepository(db, editor, zone, { now }, { "review-${++count}" }, outbox)

        fun reopen() {
            db.close()
            db = JdbcSqlDatabase(dbPath).also { SchemaMigrator.migrate(it) }
            calendars = CalendarRepository(db) { now }
            outbox = OutboxRepository(db) { now }
            events = repository()
        }

        suspend fun init(etagless: Boolean) {
            fake.start()
            AccountRepository(db) { now }.upsert(Account(Account.SINGLE_ACCOUNT_ID, fake.baseUrl, "user", "user", null, null, now, now))
            for ((id, path) in listOf("a" to a, "b" to b, "c" to c)) {
                fake.addCalendar(path, id, true)
                calendars.upsert(Calendar(id, Account.SINGLE_ACCOUNT_ID, path, id, null, null, true, false, false, true, null, null, 0, now))
            }
            val initial = body("source-original")
            fake.putResource(a, name, initial)
            if (etagless) {
                eventId = events.upsertFromRemote("a", uid, a + name, null, initial, zone).event.id
            } else {
                assertTrue(sync().errors.isEmpty())
                eventId = events.listByCalendar("a").single().id
            }
        }

        suspend fun sync(force: Boolean = false): SyncReport = DefaultSyncEngine(
            SimpleHttpClient(fake.baseUrl), calendars, events, outbox, editor, { now }, zoneProvider = { zone },
        ).sync(CalDavCredentials(fake.baseUrl, "user", "pass"), forceFullPull = force)

        fun edit(summary: String): Event {
            now += 1000
            return events.update(eventId, draftOf(row, editor, zone).copy(summary = summary))
        }

        fun move(to: String) {
            now += 1000
            events.move(eventId, to)
        }

        fun due() { now += 6 * 60_000L }

        fun occupySource() { fake.putResource(a, name, body("foreign occupant", "foreign")) }

        suspend fun rehome(duringDelete: () -> Unit = {}): Event {
            move("b")
            fake.beforeProcessing = { request ->
                if (request.method == "DELETE" && request.path == a + name) {
                    duringDelete()
                    fake.putResource(a, name, body("source-restored"))
                }
                null
            }
            assertEquals(1, sync().pushConflicts)
            fake.beforeProcessing = null
            events.restoreRemoteVersion(eventId)
            return events.listByCalendar("b", includeDeleted = true).single()
        }

        /**
         * 有明确成功回执的夹具：[href] 上这次 PUT 已获 2xx 并把「已确认」落库，但进程在目标落库确认之前中断。
         * Round 30 契约：结果未知的尝试（响应丢失 / 5xx）不构成归属证据，那一分支的断言见 Round 30 独立回归。
         */
        fun confirmPutBeforeCrash(href: String) {
            val queued = checkNotNull(entry)
            fake.putResource(href.removeSuffix(href.substringAfterLast('/')), href.substringAfterLast('/'), row.icalendarData)
            val submitted = checkNotNull(outbox.beginPut(queued, row, href, PutCondition.IF_NONE_MATCH_ANY))
            outbox.confirmPutSubmission(eventId, submitted, null)
        }

        fun forceFallbackCreate() {
            fake.beforeProcessing = { request ->
                if (request.method == "DELETE" && request.path == b + name) {
                    occupySource()
                    edit("local-before-create")
                }
                null
            }
        }
    }

    private fun test(etagless: Boolean = false, exercise: suspend Fixture.() -> Unit) {
        val f = Fixture()
        try {
            runBlocking {
                f.init(etagless)
                f.exercise()
            }
        } finally {
            f.fake.shutdown()
            f.db.close()
        }
    }

    @Test fun item1ConfirmedBackupBodyAndLaterUnsentEditAreDifferent() = test {
        lateinit var unsent: String
        val tombstone = rehome { unsent = edit("late-local").icalendarData }
        val uploaded = checkNotNull(fake.resource(b, name)).ics
        assertTrue(same(uploaded, tombstone.icalendarData))
        assertFalse(same(unsent, tombstone.icalendarData))
        fake.putResource(b, name, unsent)
        occupySource()
        sync()
        assertEquals(1, sync().pushConflicts)
        assertEquals(SyncStatus.ERROR, row.syncStatus)
        assertEquals("source-restored", row.summary)
        assertTrue(same(unsent, row.conflictRemoteIcs))
        assertTrue(same(unsent, fake.resource(b, name)?.ics))
    }

    @Test fun item2RefreshedBackupTagOnlyAuthorizesDeletingUnchangedBody() = test {
        val tombstone = rehome()
        occupySource()
        val original = checkNotNull(fake.resource(b, name)).ics
        val refreshed = fake.putResource(b, name, original)
        assertNotEquals(tombstone.etag, refreshed.etag)
        sync()
        assertEquals(refreshed.etag, entry?.oldEtag)
        val modified = body("backup-diverged", exception = true)
        fake.putResource(b, name, modified)
        fake.clearLog()
        assertEquals(1, sync().pushConflicts)
        val deletes = fake.requests("DELETE").filter { it.path == b + name }
        // Round 30 终审裁决（条件 DELETE）：删除前的预检 GET 已读到备份换版（正文与标签都已不是登记的那一版）⇒ 不再把已知过期的
        // If-Match 条件发出去（原断言「至少发 1 次 If-Match=refreshed 的 DELETE、靠 412 被拒」属于「预检已见源换版却发旧条件 DELETE」的同类，按裁决修订）：
        // 零 DELETE，以这次读到的换版正文作冲突快照、保留源
        assertTrue(deletes.isEmpty())
        assertTrue(same(modified, row.conflictRemoteIcs))
        assertTrue(same(modified, fake.resource(b, name)?.ics))
    }

    @Test fun item3CrashAndSameCalendarEditKeepFallbackCreate() = test {
        // Round 30 契约（astra Q2 方案 C）：备用路径上的 PUT 结果未知（服务器已落盘、响应 503 丢失）不是归属证据。
        // 之后本地又有编辑：重发 If-None-Match:* 撞 412 ⇒ 只读探测——不认领、不以 If-Match 覆盖，本地最新稿与
        // 目标上的旧稿都保留，也不改派到被占的默认路径、不删除任何副本（有明确成功回执的正例见 Round 30 独立回归）
        rehome()
        forceFallbackCreate()
        fake.beforeResponse = { request ->
            if (request.method == "PUT" && request.path == fallback) MockResponse().setResponseCode(503) else null
        }
        assertEquals(1, sync().pushRetrying)
        val sent = checkNotNull(fake.resource(a, fallbackName)).ics
        reopen()
        // 结果未知的尝试只留痕（路径提示），不构成有效证据
        assertTrue(same(sent, outbox.putSubmissionRecord(eventId)?.ics))
        assertNull(outbox.putSubmission(eventId))
        edit("local-after-reopen")
        assertEquals(fallback, entry?.targetHref)
        assertEquals(listOf(eventId), outbox.listAll().map { it.eventId })
        fake.beforeProcessing = null
        fake.beforeResponse = null
        due()
        fake.clearLog()
        val report = sync()
        assertEquals(report.errors.toString(), 1, report.pushErrors)
        assertTrue("If-Match PUT after an unknown outcome: " + fake.requests("PUT").map { it.path }, fake.requests("PUT").none { it.getHeader("If-Match") != null })
        assertTrue(fake.requests("PUT").none { it.path == a + name })
        assertEquals(SyncStatus.ERROR, row.syncStatus)
        assertEquals("local-after-reopen", row.summary)
        assertTrue(same(row.icalendarData, fake.resource(a, fallbackName)?.ics).not())
        assertTrue(same(sent, fake.resource(a, fallbackName)?.ics))
        assertTrue(fake.requests("DELETE").isEmpty())
    }

    @Test fun item4RestoreFallbackSnapshotBindsRealHrefAcrossRestart() = test {
        rehome()
        forceFallbackCreate()
        val originalHook = fake.beforeProcessing
        val divergent = body("fallback-remote", exception = true)
        fake.beforeProcessing = { request ->
            originalHook?.invoke(request)
            if (request.method == "DELETE" && request.path == b + name) fake.putResource(a, fallbackName, divergent)
            null
        }
        assertEquals(1, sync().pushErrors)
        fake.beforeProcessing = null
        assertEquals("local-before-create", row.summary)
        assertTrue(same(divergent, row.conflictRemoteIcs))
        reopen()
        assertEquals(fallback, events.restoreRemoteVersion(eventId)?.remoteHref)
        edit("edit-restored-fallback")
        assertEquals(OutboxOpKind.UPDATE, entry?.opKind)
        assertEquals(fallback, entry?.targetHref)
        assertTrue(sync().errors.isEmpty())
        assertTrue(checkNotNull(fake.resource(a, fallbackName)).ics.contains("SUMMARY:remote-only-exception"))
    }

    @Test fun item5BoundErrorPullKeepsLocalAndStoresSameTagSnapshotOnce() = test {
        val original = row
        val edited = edit("local-dirty")
        fake.beforeProcessing = { request ->
            if (request.method == "PUT" && request.path == a + name) MockResponse().setResponseCode(403) else null
        }
        val first = sync(force = true)
        assertEquals(1, first.pushErrors)
        // Round 24 起推送阶段在落 ERROR 前先 GET 绑定路径并存快照（来源 href = 绑定路径）；随后的拉取按同 ETag + 同 href 去重，不再重复报冲突
        assertEquals(0, first.pulledConflicts)
        assertEquals(SyncStatus.ERROR, row.syncStatus)
        assertEquals(original.etag, row.conflictRemoteEtag)
        assertEquals(a + name, row.conflictRemoteHref)
        assertTrue(same(original.icalendarData, row.conflictRemoteIcs))
        assertTrue(same(edited.icalendarData, row.icalendarData))
        assertEquals(0, sync(force = true).pulledConflicts)
        val tag = row.etag
        val result = events.upsertFromRemote("a", uid, a + name, tag, edited.icalendarData, zone)
        assertTrue(result is EventRepository.RemoteUpsertResult.UpdatedClean)
        assertEquals(SyncStatus.CLEAN, row.syncStatus)
    }

    @Test fun item6TemporarySourceReadFailureKeepsMoveAndSurvivesReopen() = test {
        val source = row
        edit("new-local")
        move("c")
        // 迁入路径上住着一份本行没有写过的同事件副本（测试端预置）：Round 28 证据模型下它不构成条件重推的授权，对账须先核验源端
        fake.putResource(c, name, source.icalendarData)
        fake.beforeProcessing = { request ->
            if (request.method == "GET" && request.path == a + name) MockResponse().setResponseCode(503) else null
        }
        // 源端读取暂时失败（503）⇒ 退避保留 MOVE，不删源，也不把读失败判成永久错误
        assertEquals(1, sync().pushRetrying)
        assertEquals(OutboxOpKind.MOVE, entry?.opKind)
        assertTrue(checkNotNull(entry?.nextAttemptAtMs) > now)
        assertTrue(fake.requests("DELETE").isEmpty())
        assertTrue(same(source.icalendarData, fake.resource(a, name)?.ics))
        assertTrue(same(source.icalendarData, fake.resource(c, name)?.ics))
        fake.beforeProcessing = null
        reopen()
        due()
        // 源端恢复可读后：迁入路径上的副本不是本行写过的版本，不能以 If-Match 覆盖 ⇒ 落 ERROR，双方正文原样保留、不删源
        assertEquals(1, sync().pushErrors)
        assertEquals(SyncStatus.ERROR, row.syncStatus)
        assertNull(entry)
        assertTrue(fake.requests("DELETE").isEmpty())
        assertTrue(same(source.icalendarData, fake.resource(a, name)?.ics))
        assertTrue(same(source.icalendarData, fake.resource(c, name)?.ics))
        assertTrue(same(source.icalendarData, row.conflictRemoteIcs))
        assertTrue(row.icalendarData.contains("SUMMARY:new-local"))
    }

    @Test fun item7SecondConditional412BacksOffWithBothBodiesIntact() = test {
        val source = row
        move("c")
        edit("local-moving")
        // 迁入路径上的副本是本行步骤 1 的一次有明确成功回执的 PUT：2xx 已落库为「已确认」，
        // 但进程在目标落库确认之前中断（结果未知的提交不构成授权，见 Round 30 独立回归）
        confirmPutBeforeCrash(c + name)
        reopen()
        // 已确认的提交之后本地又有编辑：重试时 If-None-Match:* 撞 412，按已确认副本的强标签条件重推新正文；
        // PUT 在途期间远端被改 ⇒ 412
        val latest = edit("local-moving-later")
        val other = body("target-before-conditional-put", exception = true)
        fake.beforeProcessing = { request ->
            if (request.method == "PUT" && request.path == c + name && request.getHeader("If-Match") != null) {
                fake.putResource(c, name, other)
            }
            null
        }
        fake.clearLog()
        assertEquals(1, sync().pushRetrying)
        assertTrue(checkNotNull(entry?.nextAttemptAtMs) > now)
        // `If-None-Match: *` 探测撞 412 后，按已确认副本的强标签条件重推（第二个 PUT）
        assertEquals(2, fake.requests("PUT").size)
        assertEquals("*", fake.requests("PUT").first().getHeader("If-None-Match"))
        assertNotNull(fake.requests("PUT").last().getHeader("If-Match"))
        assertNull(fake.requests("PUT").last().getHeader("If-None-Match"))
        assertTrue(fake.requests("DELETE").isEmpty())
        assertTrue(same(other, fake.resource(c, name)?.ics))
        assertTrue(same(source.icalendarData, fake.resource(a, name)?.ics))
        assertTrue(same(latest.icalendarData, row.icalendarData))
    }

    @Test fun item8ChangedSourceAndTargetStayUntouched() = test {
        move("c")
        val local = edit("moving-local")
        val other = body("shared-anchor-diverged", exception = true)
        fake.putResource(a, name, other)
        fake.putResource(c, name, other)
        fake.clearLog()
        assertEquals(1, sync(force = true).pushErrors)
        assertEquals("迁入路径上已有本事件的其它版本", row.lastError)
        assertEquals(SyncStatus.ERROR, row.syncStatus)
        assertNull(entry)
        assertTrue(fake.requests("PUT").none { it.getHeader("If-Match") != null })
        assertTrue(fake.requests("DELETE").isEmpty())
        assertTrue(same(other, fake.resource(a, name)?.ics))
        assertTrue(same(other, fake.resource(c, name)?.ics))
        assertTrue(same(local.icalendarData, row.icalendarData))
        assertTrue(same(other, row.conflictRemoteIcs))
    }

    @Test fun etaglessSourceCannotAuthorizeOverwritingOnlyRemoteException() = test(etagless = true) {
        move("c")
        val local = edit("pending-local")
        assertNull(entry?.oldEtag)
        val divergent = body("other-client", exception = true)
        fake.putResource(a, name, divergent)
        fake.putResource(c, name, divergent)
        var conditionalIssued = false
        fake.beforeProcessing = { request ->
            if (request.method == "PUT" && request.path == c + name && request.getHeader("If-Match") != null) {
                conditionalIssued = true
                fake.deleteResource(a, name)
            }
            null
        }
        val report = sync()
        assertTrue(
            "conditionalIssued=$conditionalIssued, source=${fake.resource(a, name)?.ics}, " +
                "target=${fake.resource(c, name)?.ics}, state=${row.syncStatus}, report=$report",
            same(divergent, fake.resource(c, name)?.ics) || same(divergent, row.conflictRemoteIcs),
        )
        assertTrue(same(local.icalendarData, row.icalendarData))
    }

    @Test fun repeatedMovePutMustReplaceAcknowledgedBackupBodyBeforeRestore() = test {
        val first = row.icalendarData
        move("b")
        fake.beforeProcessing = { request ->
            if (request.method == "PUT" && request.path == b + name) MockResponse().setResponseCode(503) else null
        }
        assertEquals(1, sync().pushRetrying)
        val newerBackup = edit("confirmed-after-retry")
        due()
        fake.beforeProcessing = { request ->
            if (request.method == "DELETE" && request.path == a + name) {
                fake.putResource(a, name, body("source-fork"))
            }
            null
        }
        assertEquals(1, sync().pushConflicts)
        fake.beforeProcessing = null
        assertTrue(same(newerBackup.icalendarData, fake.resource(b, name)?.ics))
        val logged = outbox.putSubmission(eventId)
        events.restoreRemoteVersion(eventId)
        val tombstone = events.listByCalendar("b", includeDeleted = true).single()
        fake.putResource(b, name, first)
        occupySource()
        fake.clearLog()
        sync()
        val second = sync()
        assertTrue(
            "confirmed body=${logged?.ics}, tombstone=${tombstone.summary}, state=${row.syncStatus}, " +
                "DELETE tags=${fake.requests("DELETE").map { it.getHeader("If-Match") }}, report=$second",
            same(first, fake.resource(b, name)?.ics) || same(first, row.conflictRemoteIcs),
        )
        assertTrue(same(newerBackup.icalendarData, tombstone.icalendarData))
    }

    @Test fun moveDivergenceAfterBackoffMustSaveTargetSnapshotWithoutFullPull() = test {
        val initial = row
        move("c")
        edit("moving-dirty")
        // 迁入路径上的副本来自本行步骤 1 的一次有明确成功回执的 PUT（2xx 已落库为「已确认」，进程在目标落库确认前中断），
        // 重试时才有条件重推的授权；结果未知的那一分支见 Round 30 独立回归
        confirmPutBeforeCrash(c + name)
        reopen()
        val local = edit("moving-dirty-later")
        val divergent = body("different-target", exception = true)
        fake.beforeProcessing = { request ->
            if (request.method == "PUT" && request.path == c + name && request.getHeader("If-Match") != null) {
                fake.putResource(c, name, divergent)
            }
            null
        }
        assertEquals(1, sync().pushRetrying)
        fake.beforeProcessing = null
        reopen()
        due()
        assertEquals(1, sync().pushErrors)
        assertEquals(SyncStatus.ERROR, row.syncStatus)
        assertNull(entry)
        assertTrue(same(local.icalendarData, row.icalendarData))
        assertTrue(same(divergent, fake.resource(c, name)?.ics))
        // Round 24 起：对账判分叉时把刚核验过的源副本（A 上行真正代表的远端副本，来源 href = A）的正文存为快照，
        // 不再依赖拉取补存目标 C 上的分叉副本（其归属未经确认）
        assertTrue("No remote snapshot in ERROR; calendar cursor=${calendars.get("c")?.syncToken}", same(initial.icalendarData, row.conflictRemoteIcs))
        assertEquals(a + name, row.conflictRemoteHref)
        assertTrue(fake.requests("DELETE").isEmpty())
    }

    @Test fun interruptedSecondPutAfterEditRecoversLatestVersionWithoutManualCleanup() = test {
        move("c")
        fake.beforeProcessing = { request ->
            if (request.method == "PUT" && request.path == c + name) MockResponse().setResponseCode(503) else null
        }
        assertEquals(1, sync().pushRetrying)
        val second = edit("written-without-ack")
        due()
        fake.beforeProcessing = null
        // Round 30 契约：第二次 PUT 必须有明确成功回执（204）才算本行的写入；响应到达时本地已有更新的编辑。
        // 结果未知（503）的那一分支不再认领，见 Round 30 独立回归
        fake.beforeResponse = { request ->
            if (request.method == "PUT" && request.path == c + name) {
                edit("later-local-during-put")
                MockResponse().setResponseCode(204)
            } else null
        }
        val written = sync()
        assertTrue("report=$written", written.errors.isEmpty())
        // 204 已把那次真实 PUT 记为已确认，且 PUT 在途的新编辑把操作转为下一轮 UPDATE：确认记录转存为该路径上的 CONFIRMED 基线，正文必须是这次发出的正文
        val putBody = fake.requests("PUT").last().body.clone().readUtf8()
        assertTrue("PUT body must equal the sent body; report=$written", same(second.icalendarData, putBody))
        assertTrue("server must hold the confirmed body; report=$written", same(second.icalendarData, fake.resource(c, name)?.ics))
        val baseline = events.recreateBaselines(eventId).singleOrNull { it.href == c + name }
        assertNotNull("confirmed attempt must roll over into a path baseline; report=$written", baseline)
        assertEquals(RecreateBaselineKind.CONFIRMED, baseline!!.kind)
        assertTrue("baseline body must equal the PUT body; report=$written", same(second.icalendarData, baseline.ics))
        assertEquals(1, written.pushed)
        fake.beforeResponse = null
        reopen()
        due()
        val report = sync()
        assertEquals("report=$report, remote=${fake.resource(c, name)?.ics}, error=${row.lastError}", SyncStatus.CLEAN, row.syncStatus)
        assertEquals("later-local-during-put", row.summary)
        assertTrue(same(row.icalendarData, fake.resource(c, name)?.ics))
        assertTrue(fake.requests("DELETE").size <= 1)
    }

    @Test fun sameEtaglessSnapshotShouldNotCountRepeatedConflicts() = test {
        val divergent = row.icalendarData
        val local = edit("preserve-local")
        events.markPermanentPushError(eventId, "test 403", expectedTargetCalendarId = "a")
        val first = events.upsertFromRemote("a", uid, a + name, null, divergent, zone)
        val duplicate = events.upsertFromRemote("a", uid, a + name, null, divergent, zone)
        assertTrue(first is EventRepository.RemoteUpsertResult.MarkedConflict)
        assertTrue(same(local.icalendarData, row.icalendarData))
        assertTrue(same(divergent, row.conflictRemoteIcs))
        assertTrue("Unchanged etagless payload reported as $duplicate", duplicate is EventRepository.RemoteUpsertResult.Unchanged)
    }

    @Test fun source501ShouldKeepMoveWithBackoffLikeOtherTransientReadFailures() = test {
        val source = row
        move("c")
        edit("local-moving")
        fake.putResource(c, name, source.icalendarData)
        fake.beforeProcessing = { request ->
            if (request.method == "GET" && request.path == a + name) MockResponse().setResponseCode(501) else null
        }
        val result = sync()
        assertTrue(same(source.icalendarData, fake.resource(a, name)?.ics))
        assertTrue(same(source.icalendarData, fake.resource(c, name)?.ics))
        assertEquals("status=${row.syncStatus}, report=$result", OutboxOpKind.MOVE, entry?.opKind)
        assertTrue(checkNotNull(entry?.nextAttemptAtMs) > now)
    }

    @Test fun item8MissingSourceDoesNotAuthorizeOverwriteOfTargetFork() = test {
        move("c")
        val local = edit("moving-local")
        val other = body("only-target-version", exception = true)
        fake.putResource(c, name, other)
        fake.deleteResource(a, name)
        fake.clearLog()
        assertEquals(1, sync(force = true).pushErrors)
        assertEquals("迁入路径上已有本事件的其它版本", row.lastError)
        assertEquals(SyncStatus.ERROR, row.syncStatus)
        assertNull(entry)
        assertTrue(fake.requests("PUT").none { it.getHeader("If-Match") != null })
        assertTrue(fake.requests("DELETE").isEmpty())
        assertTrue(same(other, fake.resource(c, name)?.ics))
        assertTrue(same(local.icalendarData, row.icalendarData))
        assertTrue(same(other, row.conflictRemoteIcs))
    }

    @Test fun changedCaseSensitiveAttendeeDirectoryMustKeepBackupAndSnapshot() = test {
        val previous = "https://example.invalid/People/Alice"
        val current = "https://example.invalid/People/alice"
        val initial = body("source-with-attendee").replace(
            "END:VEVENT",
            "ATTENDEE;DIR=\"$previous\":mailto:alice@example.invalid\r\nEND:VEVENT",
        )
        fake.putResource(a, name, initial)
        assertTrue(sync().errors.isEmpty())
        val tombstone = rehome()
        val before = checkNotNull(fake.resource(b, name)).ics
        assertTrue(before.contains(previous))
        val changed = fake.putResource(b, name, before.replace(previous, current))
        occupySource()
        fake.clearLog()
        sync()
        val queued = entry
        sync()
        val visibleVersions = listOfNotNull(fake.resource(b, name)?.ics, fake.resource(a, fallbackName)?.ics, row.conflictRemoteIcs)
        assertTrue(
            "tombstoneTag=${tombstone.etag}, newTag=${changed.etag}, moveOldTag=${queued?.oldEtag}, " +
                "DELETE tags=${fake.requests("DELETE").map { it.getHeader("If-Match") }}, state=${row.syncStatus}",
            visibleVersions.any { it.contains(current) },
        )
    }

    @Test fun updateOnBoundFallbackWithRemoteForkUsesUpdateConflictRules() = test {
        rehome()
        forceFallbackCreate()
        assertTrue(sync().errors.isEmpty())
        fake.beforeProcessing = null
        assertEquals(fallback, row.remoteHref)
        val local = edit("changed-after-fallback-binding")
        val divergent = body("other-client-on-fallback", exception = true)
        fake.putResource(a, fallbackName, divergent)
        fake.clearLog()
        val report = sync()
        assertEquals(1, report.pushConflicts)
        assertEquals(0, report.pushErrors)
        assertEquals(SyncStatus.CONFLICT, row.syncStatus)
        assertTrue(same(local.icalendarData, row.icalendarData))
        assertTrue(same(divergent, row.conflictRemoteIcs))
        assertTrue(same(divergent, fake.resource(a, fallbackName)?.ics))
    }


    @Test fun alreadyDeletedBackupWithLostResponseSurvivesReopenAndRebuilds() = test {
        val tombstone = rehome()
        lateinit var latest: Event
        fake.beforeResponse = { request ->
            if (request.method == "DELETE" && request.path == b + name) {
                latest = edit("kept-after-lost-delete-response")
                fake.deleteResource(a, name)
                MockResponse().setResponseCode(503)
            } else null
        }
        assertEquals(1, sync().pushRetrying)
        assertNull(fake.resource(b, name))
        assertNull(fake.resource(a, name))
        assertEquals(a + name, outbox.get(tombstone.id)?.targetHref)
        assertTrue(same(latest.icalendarData, row.icalendarData))
        fake.beforeResponse = null
        reopen()
        due()
        assertTrue(sync().errors.isEmpty())
        assertNull(events.get(tombstone.id))
        assertNull(entry)
        assertEquals(SyncStatus.CLEAN, row.syncStatus)
        assertEquals(a + name, row.remoteHref)
        assertTrue(same(latest.icalendarData, fake.resource(a, name)?.ics))
    }


    @Test fun sameTagUpdateFailureMustSaveSnapshotWithoutFullPull() = test {
        val source = row
        val local = edit("unsent-local")
        fake.beforeProcessing = { request ->
            if (request.method == "PUT" && request.path == a + name) MockResponse().setResponseCode(403) else null
        }
        val report = sync()
        assertEquals(1, report.pushErrors)
        assertEquals(SyncStatus.ERROR, row.syncStatus)
        assertEquals(source.etag, row.etag)
        assertTrue(same(local.icalendarData, row.icalendarData))
        assertTrue(same(source.icalendarData, fake.resource(a, name)?.ics))
        assertTrue("skipped=${report.skippedByCtag}, pull=${report.pulledCalendars}", same(source.icalendarData, row.conflictRemoteIcs))
    }

}
