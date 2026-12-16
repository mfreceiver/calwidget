package cn.vectory.calwidget.core.sync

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
 * Round 30 回归（独立于外部评审用例）——证据按次留痕：
 * 每一次真实发出的 PUT 各有一条尝试记录（操作世代、字面路径、条件、正文、结果），迟到或被拒的结果只落在自己那一次尝试上；
 * 「已确认」的尝试才是认领新目标、授权清理的唯一依据，结果未知的尝试只用于只读探测与绑定路径上的按值恢复，且只在它所属的操作世代内有效；
 * 步骤 2 的门禁只认步骤 1 固定下来的确认版本，源副本删除之后仍要复核目标仍是这一版。
 */
class Round30IndependentReviewTest {
    @get:Rule val temp = TemporaryFolder()

    private val home = "/dav/home/"
    private val work = "/dav/work/"
    private val uid = "round30-regression"
    private val name = "$uid.ics"
    private val zone = ZoneId.of("UTC")
    private val editor = DefaultIcsEditor()

    private fun ics(title: String): String = listOf(
        "BEGIN:VCALENDAR", "VERSION:2.0", "PRODID:-//CalWidget//Round 30//ZH", "BEGIN:VEVENT",
        "UID:$uid", "DTSTAMP:20261101T080000Z", "DTSTART:20261102T090000Z", "DTEND:20261102T100000Z", "SUMMARY:$title",
        "END:VEVENT", "END:VCALENDAR", "",
    ).joinToString("\r\n")

    private fun sameBody(a: String, b: String) = editor.sameContent(a, b, uid, zone)

    private inner class Fixture : AutoCloseable {
        val fake = FakeRadicale()
        var now = 1793433600000L
        private var ids = 0
        val db = JdbcSqlDatabase(temp.newFile("round30.db").absolutePath).also { SchemaMigrator.migrate(it) }
        val calendars = CalendarRepository(db) { now }
        val outbox = OutboxRepository(db) { now }
        val events = EventRepository(db, editor, zone, { now }, { "round30-${++ids}" }, outbox)
        lateinit var id: String
        val row get() = checkNotNull(events.get(id))
        val entry get() = outbox.get(id)

        suspend fun init(initial: String = ics("Initial")) {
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
            fake.putResource(home, name, initial)
            assertTrue(sync().errors.toString(), sync().errors.isEmpty())
            id = events.listByCalendar("home").single { it.uid == uid }.id
        }

        suspend fun sync(force: Boolean = false, realClient: Boolean = false): SyncReport = DefaultSyncEngine(
            if (realClient) cn.vectory.calwidget.core.caldav.OkHttpCalDavClient(fake.baseUrl, "mar", "secret") else SimpleHttpClient(fake.baseUrl),
            calendars, events, outbox, editor, { now }, zoneProvider = { zone },
        ).sync(CalDavCredentials(fake.baseUrl, "mar", "secret"), forceFullPull = force)

        fun move() {
            now += 1000
            events.move(id, "work")
        }

        fun edit(title: String) {
            now += 1000
            events.update(id, draftOf(row, editor, zone).copy(summary = title))
        }

        /** 迁入路径上的步骤 1 PUT：服务器保存后回 503（响应丢失），之后一切照常。 */
        fun loseFirstStep1Put() {
            var lost = false
            fake.beforeProcessing = { request ->
                if (!lost && request.method == "PUT" && request.path == work + name && request.getHeader("If-None-Match") == "*") {
                    lost = true
                    fake.putResource(work, name, request.body.readUtf8())
                    MockResponse().setResponseCode(503)
                } else null
            }
        }

        /** 绑定路径上的第一次条件 PUT：服务器保存后回 503（响应丢失），之后一切照常。 */
        fun loseFirstUpdatePut() {
            var lost = false
            fake.beforeProcessing = { request ->
                if (!lost && request.method == "PUT" && request.path == home + name && request.getHeader("If-Match") != null) {
                    lost = true
                    fake.putResource(home, name, request.body.readUtf8())
                    MockResponse().setResponseCode(503)
                } else null
            }
        }

        fun conditionalPuts() = fake.requests("PUT").filter { it.getHeader("If-Match") != null }

        override fun close() {
            fake.shutdown()
            db.close()
        }
    }

    private fun test(block: suspend Fixture.() -> Unit) {
        Fixture().use { fixture -> runBlocking { fixture.block() } }
    }

    // ---------------------------------------------------------------------------------------------
    // 留痕：结果按尝试号落回自己那一次
    // ---------------------------------------------------------------------------------------------

    @Test fun attemptResultsAreKeyedByAttemptNumberNotByRow() = test {
        init()
        edit("Local edit")
        val entry = checkNotNull(entry)
        val event = row
        val first = checkNotNull(outbox.beginPut(entry, event, home + name, PutCondition.IF_MATCH, event.etag))
        val second = checkNotNull(outbox.beginPut(entry, event, home + name, PutCondition.IF_MATCH, event.etag))
        assertNotEquals(first.attemptNo, second.attemptNo)
        assertTrue(first.freshAttempt && second.freshAttempt)

        // 第二次尝试被拒；迟到的 2xx 只结算第一次尝试
        outbox.rejectPutSubmission(id, second)
        outbox.confirmPutSubmission(id, first, "etag-first")
        val log = outbox.putAttemptLog(id, home + name)
        assertEquals(listOf(PutResult.CONFIRMED, PutResult.REJECTED), log.map { it.result })
        assertEquals("etag-first", log.first().directEtag)
        // 被拒的记录可读（定位残留用），但有效证据仍是没有被抹掉的第一次
        assertEquals(second.attemptNo, outbox.putSubmissionRecord(id)?.attemptNo)
        assertEquals(first.attemptNo, outbox.putSubmission(id)?.attemptNo)
        assertTrue(log.none { it.freshAttempt })

        // 已确认之后又发出一次结果未知的尝试：未知的那次不能顶替已确认的清理正文，只能作为待结算的尝试被读到
        val third = checkNotNull(outbox.beginPut(entry, event, home + name, PutCondition.IF_MATCH, event.etag))
        assertEquals(third.attemptNo, outbox.pendingPutSubmission(id, entry.generation)?.attemptNo)
        assertEquals(first.attemptNo, outbox.putSubmission(id)?.attemptNo)
        // 操作换到另一个世代后，旧世代的未知尝试不是这一代的待结算尝试
        assertNull(outbox.pendingPutSubmission(id, entry.generation + 1))
        outbox.confirmPutSubmission(id, third, "etag-third")
        assertEquals(third.attemptNo, outbox.putSubmission(id)?.attemptNo)
        assertNull(outbox.pendingPutSubmission(id, entry.generation))
    }

    // ---------------------------------------------------------------------------------------------
    // 绑定路径上的按值恢复：未知的尝试只在它所属的操作世代内有效
    // ---------------------------------------------------------------------------------------------

    @Test fun lostUpdateWithLaterEditIsRecoveredOnceByValueInTheSameGeneration() = test {
        init()
        val before = row.etag
        edit("Submitted then lost")
        loseFirstUpdatePut()
        assertEquals(1, sync().pushRetrying)
        val pending = outbox.pendingPutSubmission(id, checkNotNull(entry).generation)
        assertNotNull(pending)
        edit("Later local edit")
        fake.beforeProcessing = null
        fake.clearLog()
        now += 120_000L
        assertEquals(0, sync().errors.size)
        // 412 之后：远端正是本操作未决的那次提交、且这次 GET 自带强标签 ⇒ 以它为条件把当前本地稿重推恰好一次
        val replay = conditionalPuts()
        assertEquals(1, replay.size)
        // 条件是这次 GET 读到的标签，不是行上原有的旧标签
        assertNotEquals(before!!.replace("\"", ""), replay.single().getHeader("If-Match")!!.replace("\"", ""))
        assertEquals("Later local edit", row.summary)
        assertEquals(SyncStatus.CLEAN, row.syncStatus)
        assertTrue(sameBody(row.icalendarData, fake.resource(home, name)!!.ics))
        assertNotEquals(before, row.etag)
    }

    @Test fun pendingAttemptDoesNotSurviveRetargetingBackToTheSamePath() = test {
        init()
        val before = row.etag
        edit("Submitted then lost")
        loseFirstUpdatePut()
        assertEquals(1, sync().pushRetrying)
        edit("Later local edit")
        // 改派去别的日历再改回来：这是新的操作，旧世代里结果未知的那次提交不能替它取得对这条路径的授权
        move()
        now += 1000
        events.move(id, "home")
        val generation = checkNotNull(entry).generation
        fake.beforeProcessing = null
        fake.clearLog()
        now += 120_000L
        sync()
        // 只剩带着行上原有标签的那一次条件 PUT（撞 412），没有任何以读到的标签进行的重推
        assertEquals(
            listOf(before!!.replace("\"", "")),
            fake.requests("PUT").filter { it.path == home + name }.map { it.getHeader("If-Match")!!.replace("\"", "") },
        )
        assertTrue(fake.requests("DELETE").isEmpty())
        assertEquals("Later local edit", row.summary)
        assertEquals(SyncStatus.CONFLICT, row.syncStatus)
        assertTrue(sameBody(ics("Submitted then lost"), row.conflictRemoteIcs!!))
        assertTrue(sameBody(ics("Submitted then lost"), fake.resource(home, name)!!.ics))
        assertNull(outbox.pendingPutSubmission(id, generation))
    }

    // ---------------------------------------------------------------------------------------------
    // 新目标：只有已确认的那次写入才能被认领
    // ---------------------------------------------------------------------------------------------

    @Test fun confirmedStepOneIsClaimedOnRetryEvenWithoutAVerifyingRead() = test {
        init()
        edit("Local edit")
        move()
        // 步骤 1 的 2xx 已到并持久化；随后的核验读取失败，这一轮以退避结束
        var putSeen = false
        // 步骤 1 的响应不带标签，引擎只能靠随后的 GET 核验
        fake.omitEtagOnPut = true
        fake.beforeProcessing = { request ->
            when {
                request.method == "PUT" && request.path == work + name -> { putSeen = true; null }
                putSeen && request.method == "GET" && request.path == work + name -> MockResponse().setResponseCode(503)
                else -> null
            }
        }
        assertEquals(1, sync().pushRetrying)
        assertTrue(outbox.putSubmission(id)?.confirmed == true)
        fake.omitEtagOnPut = false
        fake.beforeProcessing = null
        fake.clearLog()
        now += 120_000L
        assertEquals(0, sync().errors.size)
        // 重试撞 412：迁入路径上的正文正是本行已确认的那次写入 ⇒ 认领并继续清理，不需要任何 If-Match 覆盖
        assertTrue(conditionalPuts().isEmpty())
        assertEquals(work + name, row.remoteHref)
        assertEquals(SyncStatus.CLEAN, row.syncStatus)
        assertNull(fake.resource(home, name))
        assertTrue(sameBody(row.icalendarData, fake.resource(work, name)!!.ics))
    }

    @Test fun retryingAnErroredMoveDoesNotTurnOccupancyIntoAuthorization() = test {
        init()
        edit("Local edit")
        move()
        loseFirstStep1Put()
        assertEquals(1, sync().pushRetrying)
        now += 120_000L
        val rejected = sync()
        assertEquals(1, rejected.errors.size)
        assertEquals(SyncStatus.ERROR, row.syncStatus)
        val occupied = fake.resource(work, name)!!.ics
        // 用户在错误面板上改了内容再试：仍是未获确认的新目标，占用它的那份副本不因重试变成可覆盖 / 可删除
        edit("Edited after the error")
        fake.clearLog()
        now += 120_000L
        val again = sync()
        assertEquals(1, again.errors.size)
        assertTrue(
            "不得以 If-Match 覆盖迁入路径上的副本：" + fake.requests("PUT").map { it.path + " " + it.getHeader("If-Match") },
            conditionalPuts().isEmpty(),
        )
        assertTrue(fake.requests("DELETE").isEmpty())
        assertEquals(SyncStatus.ERROR, row.syncStatus)
        assertEquals("Edited after the error", row.summary)
        assertEquals(occupied, fake.resource(work, name)!!.ics)
        assertTrue(sameBody(ics("Initial"), fake.resource(home, name)!!.ics))
    }

    // ---------------------------------------------------------------------------------------------
    // 步骤 2 的门禁
    // ---------------------------------------------------------------------------------------------

    @Test fun postDeleteVerificationDoesNotAcceptTheSameBodyUnderAnotherConfirmedTag() = test {
        init()
        edit("Local edit")
        move()
        // 源 DELETE 发出之后、记下成功之前，目标副本以同一份正文被重新保存（标签变了）：不再是步骤 1 确认的那一版
        var resealed = false
        fake.beforeProcessing = { request ->
            if (!resealed && request.method == "DELETE" && request.path == home + name) {
                resealed = true
                fake.putResource(work, name, fake.resource(work, name)!!.ics)
            }
            null
        }
        val report = sync()
        assertTrue(resealed)
        assertEquals(1, report.errors.size)
        assertEquals(SyncStatus.ERROR, row.syncStatus)
        assertEquals(work + name, row.conflictRemoteHref)
        assertEquals(work + name, row.remoteHref)
        // 落库的不是步骤 1 时的旧标签，也不是事后读到的另一个标签：行没有按 CLEAN 确认
        assertNotEquals(SyncStatus.CLEAN, row.syncStatus)
        assertTrue(sameBody(row.conflictRemoteIcs!!, fake.resource(work, name)!!.ics))
        assertNull(fake.resource(home, name))
    }

    @Test fun legacyCleanupStateRebuildsItsGateFromTheRowBindingAtTheTarget() = test {
        init()
        edit("Local edit")
        move()
        fake.beforeProcessing = { request ->
            if (request.method == "DELETE" && request.path == home + name) MockResponse().setResponseCode(503) else null
        }
        val first = sync()
        assertEquals(1, first.pushRetrying)
        val cleanup = checkNotNull(entry)
        assertTrue(cleanup.isMoveCleanupOnly)
        assertNotNull(cleanup.confirmedTargetIcs)
        // 升级前入队的遗留清理态：没有步骤 1 固定下来的确认正文 / 标签，也没有新版的确认尝试记录，
        // 门禁只能由行自身在目标路径上的绑定重建（P3.2：必须真的移除现代证据，否则测的不是遗留路径）
        db.transaction { tx ->
            tx.exec("UPDATE sync_outbox SET confirmed_target_href = NULL, confirmed_target_ics = NULL, confirmed_target_etag = NULL WHERE event_id = ?", id)
            tx.exec("DELETE FROM sync_put_attempts WHERE event_id = ?", id)
        }
        // 目标副本已被他端改动：与行绑定的那一版不同 ⇒ 不删源，落可处理的错误
        fake.putResource(work, name, ics("Peer edit at the target"))
        fake.beforeProcessing = null
        fake.clearLog()
        now += 120_000L
        val second = sync()
        assertEquals(1, second.errors.size)
        assertTrue(fake.requests("DELETE").isEmpty())
        assertEquals(SyncStatus.ERROR, row.syncStatus)
        assertTrue(sameBody(ics("Initial"), fake.resource(home, name)!!.ics))
        assertTrue(sameBody(ics("Peer edit at the target"), fake.resource(work, name)!!.ics))
    }

    @Test fun legacyCleanupStateDeletesTheSourceWhenTheTargetStillMatchesTheBoundRow() = test {
        init()
        edit("Local edit")
        move()
        fake.beforeProcessing = { request ->
            if (request.method == "DELETE" && request.path == home + name) MockResponse().setResponseCode(503) else null
        }
        assertEquals(1, sync().pushRetrying)
        db.transaction { tx ->
            tx.exec("UPDATE sync_outbox SET confirmed_target_href = NULL, confirmed_target_ics = NULL, confirmed_target_etag = NULL WHERE event_id = ?", id)
            tx.exec("DELETE FROM sync_put_attempts WHERE event_id = ?", id)
        }
        fake.beforeProcessing = null
        now += 120_000L
        val legacySync = sync()
        assertEquals(legacySync.errors.toString(), 0, legacySync.errors.size)
        assertNull(fake.resource(home, name))
        assertEquals(work + name, row.remoteHref)
        assertEquals(SyncStatus.CLEAN, row.syncStatus)
        assertNull(entry)
    }

    @Test fun legacyCleanupStateWithoutTrustedRowBindingKeepsTheSource() = test {
        init()
        edit("Local edit")
        move()
        fake.beforeProcessing = { request ->
            if (request.method == "DELETE" && request.path == home + name) MockResponse().setResponseCode(503) else null
        }
        assertEquals(1, sync().pushRetrying)
        // 遗留清理态没有步骤 1 确认记录，且行上只有弱标签（证明不了目标仍是绑定那一版）：不得删源、保留两份副本
        db.transaction { tx ->
            tx.exec("UPDATE sync_outbox SET confirmed_target_href = NULL, confirmed_target_ics = NULL, confirmed_target_etag = NULL WHERE event_id = ?", id)
            tx.exec("DELETE FROM sync_put_attempts WHERE event_id = ?", id)
            tx.exec("UPDATE events SET etag = ? WHERE id = ?", "W/\"weak-target\"", id)
        }
        fake.beforeProcessing = null
        fake.clearLog()
        now += 120_000L
        val report = sync()
        assertEquals(1, report.pushConflicts)
        assertEquals(SyncStatus.ERROR, row.syncStatus)
        assertEquals("迁移清理缺少获确认的目标版本，源副本未删除，请核对两个日历中的副本", row.lastError)
        assertTrue(fake.requests("DELETE").isEmpty())
        assertNotNull(fake.resource(home, name))
        assertNotNull(fake.resource(work, name))
        assertNull(entry?.confirmedTargetIcs)
        assertNotNull(entry)
    }

    // ---------------------------------------------------------------------------------------------
    // 步骤 2 的源副本没有强标签：协议问题与「源已被修改」分开报告（裁决稿 Q5 / Q3.2）
    // ---------------------------------------------------------------------------------------------

    private fun Fixture.weakenSourceTag() {
        db.transaction { it.exec("UPDATE events SET etag = ? WHERE id = ?", "W/\"weak-source\"", id) }
    }

    @Test fun untaggedUnchangedSourceIsReportedAsMissingConditionNotAsModification() = test {
        init()
        weakenSourceTag()
        move()
        // 行上只有弱标签、这次源 GET 也不带 ETag：步骤 2 没有任何条件可用于源 DELETE，但源仍是步骤 1 确认的那一版
        fake.omitEtagOnGet = true
        val report = sync()
        // P3.1 / 裁决稿 Q5：持续缺少条件属于协议问题（非可重试），与内容冲突分开报告
        assertEquals(1, report.pushErrors)
        assertEquals(0, report.pushConflicts)
        assertEquals(SyncStatus.ERROR, row.syncStatus)
        assertTrue(report.issues.any { it.phase == SyncPhase.PUSH && it.kind == SyncIssueKind.PROTOCOL && !it.retryable })
        val error = row.lastError!!
        assertTrue("文案应说明缺少的是条件而非源被改动：$error", error.contains("原日历资源未提供强 ETag"))
        assertTrue("文案应指出两份副本内容相同：$error", error.contains("内容相同"))
        assertFalse("未改动的源不得被报成已被修改：$error", error.contains("已被修改"))
        assertNotNull(fake.resource(home, name))
        assertNotNull(fake.resource(work, name))
        assertTrue(fake.requests("DELETE").isEmpty())
        assertTrue(conditionalPuts().isEmpty())
        // 可还原快照指向源副本本身（来源 href = 源路径）
        assertEquals(home + name, row.conflictRemoteHref)
        assertTrue(sameBody(ics("Initial"), row.conflictRemoteIcs!!))
    }

    @Test fun untaggedChangedSourceIsStillReportedAsModified() = test {
        init()
        weakenSourceTag()
        move()
        val changed = ics("Peer edit at the source while the move was in flight")
        var changedOnce = false
        fake.beforeProcessing = { request ->
            if (!changedOnce && request.method == "GET" && request.path == home + name) {
                changedOnce = true
                fake.putResource(home, name, changed)
            }
            null
        }
        fake.omitEtagOnGet = true
        val report = sync()
        assertTrue(changedOnce)
        // 源正文已不是获确认的那一版：这是真正的内容分叉，文案不变、照旧留冲突并保留源
        assertEquals(1, report.pushConflicts)
        assertEquals(SyncStatus.ERROR, row.syncStatus)
        assertEquals("原日历资源已被修改，请在冲突面板处理", row.lastError)
        assertEquals(changed, fake.resource(home, name)?.ics)
        assertNotNull(fake.resource(work, name))
        assertTrue(fake.requests("DELETE").isEmpty())
        assertEquals(home + name, row.conflictRemoteHref)
        assertEquals(changed, row.conflictRemoteIcs)
    }

    @Test fun reviewDoesNotDeleteRecreatedSourceAfterSuccessfulDeleteAndLostTargetRead() = test {
        init()
        move()
        var deleteSeen = false
        fake.beforeProcessing = { req ->
            when {
                req.method == "DELETE" && req.path == home + name -> { deleteSeen = true; null }
                deleteSeen && req.method == "GET" && req.path == work + name -> MockResponse().setResponseCode(503)
                else -> null
            }
        }
        assertEquals(1, sync().pushRetrying)
        assertNull(fake.resource(home, name))
        val recreated = fake.putResource(home, name, fake.resource(work, name)!!.ics)
        fake.beforeProcessing = null
        fake.clearLog()
        now += 120_000
        sync()
        assertTrue("recreated source was targeted by DELETE: " + fake.requests("DELETE").map { it.getHeader("If-Match") },
            fake.requests("DELETE").none { it.path == home + name })
        assertEquals(recreated.etag, fake.resource(home, name)?.etag)
    }

    @Test fun reviewDoesNotUseLegacyUnpairedStrongTagForUpdate() = test {
        init()
        val other = fake.putResource(home, name, ics("Unique third-party edit"))
        // Migrated v5 observation: row stores the old body with a strong tag from its replacement.
        db.transaction { it.exec("UPDATE events SET etag = ? WHERE id = ?", other.etag, id) }
        edit("User edit")
        fake.clearLog()
        sync()
        assertEquals("lost remote version", other.ics, fake.resource(home, name)?.ics)
        assertTrue(fake.requests("PUT").isEmpty())
    }

    @Test fun reviewWeakTargetTagChangeStopsDeletion() = test {
        init()
        move()
        var created = false
        fake.beforeProcessing = { req ->
            when {
                req.method == "PUT" && req.path == work + name -> {
                    fake.putResource(work, name, req.body.clone().readUtf8())
                    created = true
                    MockResponse().setResponseCode(201).setHeader("ETag", "W/\"first\"")
                }
                created && req.method == "GET" && req.path == work + name ->
                    MockResponse().setResponseCode(200).setBody(fake.resource(work, name)!!.ics).setHeader("ETag", "W/\"different\"")
                else -> null
            }
        }
        fake.clearLog()
        sync()
        assertTrue("source was deleted despite contradictory weak tag", fake.requests("DELETE").isEmpty())
        assertNotNull(fake.resource(home, name))
    }

    @Test fun reviewUnknownUpdateDoesNotWriteAfterSeeingLossOfBinding() = test {
        init()
        edit("First edit")
        fake.beforeProcessing = { req ->
            if (req.method == "PUT" && req.path == home + name) MockResponse().setResponseCode(503) else null
        }
        assertEquals(1, sync().pushRetrying)
        edit("Second edit")
        var read = false
        fake.beforeProcessing = { req ->
            if (!read && req.method == "GET" && req.path == home + name) {
                read = true
                // The member was missing at read time. An independent new resource subsequently has the same strong value.
                val oldTag = fake.resource(home, name)!!.etag
                fake.deleteResource(home, name)
                fake.putResource(home, name, ics("Different resource reusing tag")).etag = oldTag
                MockResponse().setResponseCode(404)
            } else null
        }
        fake.clearLog()
        now += 120_000
        sync()
        assertTrue(read)
        assertTrue("no PUT after observing 404", fake.requests("PUT").isEmpty())
        assertEquals(ics("Different resource reusing tag"), fake.resource(home, name)?.ics)
    }

    @Test fun reviewPropfindDoesNotPairInvalidStatusOrConflictingTags() {
        fun xml(status: String, extra: String = "") = """
            <d:multistatus xmlns:d="DAV:" xmlns:c="urn:ietf:params:xml:ns:caldav">
              <d:response><d:href>/dav/home/round30-regression.ics</d:href>
                <d:propstat><d:prop><d:getetag>"a"</d:getetag><c:calendar-data>body</c:calendar-data></d:prop>
                <d:status>$status</d:status></d:propstat>$extra
              </d:response>
            </d:multistatus>
        """.trimIndent()
        val url = "https://example.test/dav/home/round30-regression.ics"
        assertEquals(
            listOf(null, null), listOf(
                SyncDavReader.readEtagWithBody(xml("invalid"), url),
                SyncDavReader.readEtagWithBody(
                    xml("HTTP/1.1 200 OK", "<d:propstat><d:prop><d:getetag>\"b\"</d:getetag></d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat>"), url,
                ),
            ),
        )
    }

    @Test fun reviewRedirectedTargetReadCannotAuthorizeSourceDelete() = test {
        init()
        edit("Move body")
        move()
        var redirected = false
        fake.beforeProcessing = { req ->
            if (req.method == "GET" && req.path == work + name) {
                if (!redirected) {
                    redirected = true
                    val written = fake.resource(work, name)!!
                    fake.putResource(work, "independent.ics", written.ics).etag = written.etag
                    fake.deleteResource(work, name)
                }
                MockResponse().setResponseCode(302).setHeader("Location", work + "independent.ics")
            } else null
        }
        fake.clearLog()
        sync(realClient = true)
        assertTrue(redirected)
        assertTrue("redirected GET authorized removal of the source", fake.requests("DELETE").isEmpty())
        assertNotNull(fake.resource(home, name))
    }

    @Test fun reviewReportRequiresBothLiveTagOnlyAliasesToStayIndependent() = test {
        init()
        val second = "%72" + name.drop(1)
        val one = fake.resource(home, name)!!
        val two = fake.putResource(home, second, ics("Independent second alias"))
        fun tag(path: String, token: String) = """
            <d:response><d:href>$path</d:href><d:propstat>
            <d:prop><d:getetag>"$token"</d:getetag></d:prop><d:status>HTTP/1.1 200 OK</d:status>
            </d:propstat></d:response>
        """.trimIndent()
        fake.beforeProcessing = { req ->
            if (req.method == "REPORT" && req.path == home) MockResponse().setResponseCode(207)
                .setBody("""<d:multistatus xmlns:d="DAV:">${tag(home + name, one.etag)}${tag(home + second, two.etag)}<d:sync-token>new</d:sync-token></d:multistatus>""")
            else null
        }
        fake.clearLog()
        sync(force = true)
        assertEquals(setOf(home + name, home + second), fake.requests("GET").map { it.path }.filter { it?.startsWith(home) == true }.toSet())
        assertEquals(setOf(home + name, home + second), events.listByCalendar("home").map { it.remoteHref }.toSet())
    }

    @Test fun reviewIncompleteReportCannotSkipItsLaterPageOrAdvanceCursor() = test {
        init()
        val oldToken = calendars.get("home")!!.syncToken
        val second = "later.ics"
        fake.putResource(home, second, ics("Present on page two"))
        val missingProp = """<d:response><d:href>$home$name</d:href><d:propstat><d:prop><d:getetag/></d:prop><d:status>HTTP/1.1 404 Not Found</d:status></d:propstat></d:response>"""
        val truncated = """<d:response><d:href>$home</d:href><d:status>HTTP/1.1 507 Insufficient Storage</d:status></d:response>"""
        val later = """<d:response><d:href>$home$second</d:href><d:propstat><d:prop><c:calendar-data>${ics("Present on page two")}</c:calendar-data></d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response>"""
        fun page(items: String, cursor: String) = MockResponse().setResponseCode(207).setBody(
            """<d:multistatus xmlns:d="DAV:" xmlns:c="urn:ietf:params:xml:ns:caldav">$items<d:sync-token>$cursor</d:sync-token></d:multistatus>""",
        )
        fake.beforeProcessing = { req ->
            if (req.method == "REPORT" && req.path == home) {
                if (req.body.clone().readUtf8().contains("page-v1")) page(later, "page-v2") else page(missingProp + truncated, "page-v1")
            } else null
        }
        fake.clearLog()
        sync()
        assertEquals(2, fake.requests("REPORT").count { it.path == home })
        assertEquals(
            oldToken to setOf(home + name, home + second),
            calendars.get("home")!!.syncToken to events.listByCalendar("home").map { it.remoteHref }.toSet(),
        )
    }

    @Test fun reviewDeletingCreateKeepsEarlierUnknownProbeAfterItsLaterRejection() = test {
        init()
        val owner = events.create("home", draftOf(row, editor, zone).copy(summary = "Create locally"))
        val path = checkNotNull(outbox.get(owner.id)?.targetHref)
        var initial = true
        fake.beforeProcessing = { req ->
            if (req.method == "PUT" && req.path == path && initial) {
                initial = false
                fake.putResource(home, path.substringAfterLast('/'), req.body.clone().readUtf8())
                MockResponse().setResponseCode(503)
            } else null
        }
        assertEquals(1, sync().pushRetrying)
        now += 120_000
        sync()
        assertEquals(SyncStatus.ERROR, events.get(owner.id)?.syncStatus)
        assertEquals(listOf(PutResult.UNKNOWN, PutResult.REJECTED), outbox.putAttemptLog(owner.id, path).map { it.result })
        events.delete(owner.id)
        assertEquals(SyncStatus.DELETED_LOCAL, events.get(owner.id)?.syncStatus)
        assertNotNull(outbox.get(owner.id))
    }

    @Test fun reviewAcceptedButUncommittedPutDoesNotAuthorizeCreateBinding() = test {
        init()
        val owner = events.create("home", draftOf(row, editor, zone).copy(summary = "Create asynchronously"))
        val path = checkNotNull(outbox.get(owner.id)?.targetHref)
        fake.beforeProcessing = { req ->
            if (req.method == "PUT" && req.path == path) MockResponse().setResponseCode(202).setHeader("ETag", "\"queued\"") else null
        }
        sync()
        assertNotEquals(SyncStatus.CLEAN, events.get(owner.id)?.syncStatus)
        assertNull(fake.resource(home, path.substringAfterLast('/')))
    }

    @Test fun reviewExplicitConflictResponseIsPersistedAsRejection() = test {
        init()
        move()
        val path = checkNotNull(entry?.targetHref)
        fake.beforeProcessing = { req ->
            if (req.method == "PUT" && req.path == path) MockResponse().setResponseCode(409) else null
        }
        sync()
        assertEquals(PutResult.REJECTED, outbox.putAttemptLog(id, path).single().result)
    }

    @Test fun reviewSameCalendarRetargetGenerationCannotBeSettledByOldPut() = test {
        init()
        move()
        val first = checkNotNull(entry)
        var secondGeneration = 0L
        fake.beforeResponse = { req ->
            if (req.method == "PUT" && req.path == work + name && secondGeneration == 0L) {
                // Exercise the response boundary with a fresh pending operation at the same href.
                outbox.replace(first.copy(generation = first.generation + 1))
                secondGeneration = checkNotNull(entry).generation
            }
            null
        }
        fake.clearLog()
        sync()
        assertTrue(secondGeneration > first.generation)
        assertEquals(secondGeneration, entry?.generation)
        assertEquals(work + name, entry?.targetHref)
        assertTrue(fake.requests("DELETE").isEmpty())
    }

    @Test fun reviewConfirmedOldTargetTagCannotAuthorizeOverwritingASameBodyReplacement() = test {
        init()
        move()
        val pending = checkNotNull(entry)
        val path = work + name
        // Persist the actual version and simulate interruption before switching to cleanup state.
        val sent = row.icalendarData
        val first = fake.putResource(work, name, sent)
        val submitted = checkNotNull(outbox.beginPut(pending, row, path, PutCondition.IF_NONE_MATCH_ANY))
        outbox.confirmPutSubmission(id, submitted, first.etag)
        val replacement = fake.putResource(work, name, sent)
        assertNotEquals(first.etag, replacement.etag)
        edit("Later user edit")
        fake.clearLog()
        sync()
        assertEquals("independent replacement was overwritten", sent, fake.resource(work, name)?.ics)
        assertEquals(replacement.etag, fake.resource(work, name)?.etag)
        assertTrue(conditionalPuts().isEmpty())
        assertTrue(fake.requests("DELETE").isEmpty())
    }
}
