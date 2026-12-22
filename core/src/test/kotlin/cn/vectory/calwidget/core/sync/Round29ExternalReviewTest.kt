package cn.vectory.calwidget.core.sync

import cn.vectory.calwidget.core.ical.DefaultIcsEditor
import cn.vectory.calwidget.core.model.Account
import cn.vectory.calwidget.core.model.Calendar
import cn.vectory.calwidget.core.model.EventDraft
import cn.vectory.calwidget.core.model.EventTiming
import cn.vectory.calwidget.core.model.RecurrencePreset
import cn.vectory.calwidget.core.model.RruleEdit
import cn.vectory.calwidget.core.model.SyncStatus
import cn.vectory.calwidget.core.series.SeriesKey
import cn.vectory.calwidget.core.storage.AccountRepository
import cn.vectory.calwidget.core.storage.CalendarRepository
import cn.vectory.calwidget.core.storage.DefaultSeriesRepository
import cn.vectory.calwidget.core.storage.EventRepository
import cn.vectory.calwidget.core.storage.MutationResult
import cn.vectory.calwidget.core.storage.JdbcSqlDatabase
import cn.vectory.calwidget.core.storage.OutboxRepository
import cn.vectory.calwidget.core.storage.PutCondition
import cn.vectory.calwidget.core.storage.PutResult
import cn.vectory.calwidget.core.storage.RemoteSnapshot
import cn.vectory.calwidget.core.storage.RestoreRejectedException
import cn.vectory.calwidget.core.storage.SchemaMigrator
import cn.vectory.calwidget.core.storage.SqlDatabase
import cn.vectory.calwidget.core.storage.SqlTx
import cn.vectory.calwidget.core.storage.draftOf
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class Round29ExternalReviewTest {
    @get:Rule val temp = TemporaryFolder()

    private val home = "/dav/home/"
    private val work = "/dav/work/"
    private val uid = "round29-external"
    private val name = "$uid.ics"
    private val alias = "%72" + name.substring(1)
    private val utc = ZoneId.of("UTC")
    private val editor = DefaultIcsEditor()

    private fun calendar(vararg lines: String): String =
        (listOf("BEGIN:VCALENDAR", "VERSION:2.0", "PRODID:-//CalWidget//Review//EN") +
            lines + listOf("END:VCALENDAR", "")).joinToString("\r\n")

    private fun ics(title: String): String = calendar(
        "BEGIN:VEVENT", "UID:$uid", "DTSTAMP:20261101T080000Z", "DTSTART:20261102T090000Z",
        "DTEND:20261102T100000Z", "SUMMARY:$title", "END:VEVENT",
    )

    private fun exception(ridLine: String, vararg declaration: String): String = calendar(
        *declaration, "BEGIN:VEVENT", "UID:$uid", "DTSTAMP:20261101T080000Z", ridLine,
        "DTSTART:20261103T120000Z", "DTEND:20261103T130000Z", "SUMMARY:Exception", "END:VEVENT",
    )

    private fun season(summer: String): Array<String> = arrayOf(
        "BEGIN:VTIMEZONE", "TZID:Review/Seasonal",
        "BEGIN:STANDARD", "DTSTART:19701025T030000", "TZOFFSETFROM:$summer", "TZOFFSETTO:+0100",
        "RRULE:FREQ=YEARLY;BYMONTH=10;BYDAY=-1SU", "END:STANDARD",
        "BEGIN:DAYLIGHT", "DTSTART:19700329T020000", "TZOFFSETFROM:+0100", "TZOFFSETTO:$summer",
        "RRULE:FREQ=YEARLY;BYMONTH=3;BYDAY=-1SU", "END:DAYLIGHT", "END:VTIMEZONE",
    )

    private fun response(href: String, etag: String? = null, body: String? = null): String =
        "<d:response><d:href>$href</d:href><d:propstat><d:prop>" +
            (etag?.let { "<d:getetag>$it</d:getetag>" } ?: "") +
            (body?.let { "<c:calendar-data>${it.replace("&", "&amp;").replace("<", "&lt;")}</c:calendar-data>" } ?: "") +
            "</d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response>"

    private fun failedItem(href: String, status: Int): String =
        "<d:response><d:href>$href</d:href><d:status>HTTP/1.1 $status Failed</d:status></d:response>"

    private fun report(token: Int, vararg items: String): MockResponse = MockResponse().setResponseCode(207).setBody(
        "<d:multistatus xmlns:d=\"DAV:\" xmlns:c=\"urn:ietf:params:xml:ns:caldav\">" +
            items.joinToString("") + "<d:sync-token>$token</d:sync-token></d:multistatus>",
    )

    private class InterleavingDb(private val backing: JdbcSqlDatabase) : SqlDatabase by backing {
        var transactionsBeforeAction = 0
        var action: (() -> Unit)? = null

        override fun <T> transaction(block: (SqlTx) -> T): T {
            if (action != null && transactionsBeforeAction-- == 0) {
                val interleave = checkNotNull(action)
                action = null
                interleave()
            }
            return backing.transaction(block)
        }
    }

    private inner class Fixture : AutoCloseable {
        val fake = FakeRadicale()
        val db = InterleavingDb(JdbcSqlDatabase(temp.newFile().absolutePath))
        var now = 1793433600000L
        private var ids = 0
        val calendars = CalendarRepository(db) { now }
        val outbox = OutboxRepository(db) { now }
        val events = EventRepository(db, editor, utc, { now }, { "review-${++ids}" }, outbox)
        lateinit var id: String
        val row get() = checkNotNull(events.get(id))
        val entry get() = outbox.get(id)

        suspend fun init(source: String? = ics("Original"), sourceTag: String? = null) {
            SchemaMigrator.migrate(db)
            fake.start()
            AccountRepository(db) { now }.upsert(
                Account(Account.SINGLE_ACCOUNT_ID, fake.baseUrl, "reviewer", "reviewer", null, null, now, now),
            )
            for ((calendarId, path) in listOf("home" to home, "work" to work)) {
                fake.addCalendar(path, calendarId)
                calendars.upsert(
                    Calendar(calendarId, Account.SINGLE_ACCOUNT_ID, path, calendarId, null, null, true,
                        false, false, true, null, null, 0, now),
                )
            }
            if (source != null) {
                fake.putResource(home, name, source).also { if (sourceTag != null) it.etag = sourceTag }
                val pulled = sync()
                assertTrue(pulled.errors.toString(), pulled.errors.isEmpty())
                id = checkNotNull(events.getByHref("home", home + name)).id
            }
            fake.clearLog()
        }

        suspend fun sync(force: Boolean = false): SyncReport = DefaultSyncEngine(
            SimpleHttpClient(fake.baseUrl), calendars, events, outbox, editor, { now }, zoneProvider = { utc },
        ).sync(CalDavCredentials(fake.baseUrl, "reviewer", "test"), forceFullPull = force)

        fun edit(title: String) {
            now += 1_000L
            events.update(id, draftOf(row, editor, utc).copy(summary = title))
        }

        fun move() {
            now += 1_000L
            events.move(id, "work")
        }

        override fun close() {
            fake.shutdown()
            db.close()
        }
    }

    private fun test(block: suspend Fixture.() -> Unit) {
        Fixture().use { fixture -> runBlocking { fixture.block() } }
    }

    private fun status(code: Int) = MockResponse().setResponseCode(code)

    @Test fun rejectedMoveRetargetMustNotDeleteIndependentOldTarget() = test {
        init()
        move()
        val independent = row.icalendarData
        fake.putResource(work, name, independent)
        fake.beforeProcessing = { request ->
            status(503).takeIf { request.method == "GET" && request.path == work + name }
        }
        sync()
        assertTrue(checkNotNull(outbox.putSubmissionRecord(id)).rejected)
        assertNull(outbox.putSubmission(id))

        now += 1_000
        events.move(id, "home")
        fake.beforeProcessing = null
        fake.clearLog()
        sync()
        assertEquals("放弃未落盘的迁移目标时必须保留独立资源", independent, fake.resource(work, name)?.ics)
        assertTrue(fake.requests("DELETE").none { it.path == work + name })
    }

    @Test fun move404IsDefinitivelyRejectedBeforeRetry() = checkDefinitiveMoveRejection(404)

    @Test fun move410IsDefinitivelyRejectedBeforeRetry() = checkDefinitiveMoveRejection(410)

    private fun checkDefinitiveMoveRejection(code: Int) = test {
        init()
        move()
        val independent = row.icalendarData
        fake.beforeProcessing = { request ->
            status(code).takeIf { request.method == "PUT" && request.path == work + name }
        }
        sync()
        val rejected = outbox.putSubmissionRecord(id)?.rejected
        fake.beforeProcessing = null
        fake.putResource(work, name, independent)
        now += 120_000
        fake.clearLog()
        sync()
        assertNotNull("HTTP $code 已明确拒绝，后续预置副本不能授权删除源，记录 rejected=$rejected", fake.resource(home, name))
        assertTrue(fake.requests("DELETE").isEmpty())
    }

    @Test fun rejectedSubmissionDoesNotBecomeBaselineWhenHrefOrBodyChanges() = test {
        init()
        move()
        val firstOp = checkNotNull(entry)
        val oldRecord = checkNotNull(outbox.beginPut(firstOp, row, work + name))
        outbox.rejectPutSubmission(id, oldRecord)
        val versionOnly = row.updatedAtMs + 1
        db.transaction { it.exec("UPDATE events SET updated_at_ms = ? WHERE id = ?", versionOnly, id) }
        val repeated = checkNotNull(outbox.beginPut(firstOp, row, work + name))
        assertTrue(repeated.freshAttempt)
        assertEquals(versionOnly, repeated.eventVersion)
        outbox.rejectPutSubmission(id, repeated)
        assertNull(outbox.putSubmission(id))
        val onceAgain = checkNotNull(outbox.beginPut(firstOp, row, work + name))
        assertTrue(onceAgain.freshAttempt)
        outbox.rejectPutSubmission(id, onceAgain)
        edit("Different body")
        val other = checkNotNull(outbox.beginPut(checkNotNull(entry), row, work + alias))
        assertTrue(other.freshAttempt)
        assertEquals(work + alias, other.href)
        assertTrue(events.recreateBaselines(id).none { it.href == work + name })
    }

    // 契约修订（Round 30 设计裁决 Q2 / :222 与 :587 仲裁）：迁入路径是新目标，结果不明的那次提交（B1 已落盘但响应丢失）不构成归属证据——
    // 目标上读到逐字相同的正文，对客户端与「他端恰好同正文的独立副本」（:587）不可区分。因此保留输入与保全断言（本地 B2、目标 B1、源副本都在，
    // 没有 If-Match 覆盖、没有源 DELETE），删去「第二次 PUT 以 If-Match 条件补发并把目标改写成 B2」的断言；
    // 有确认绑定的按值恢复另由 confirmedStep1LeavesIndependentTraceForTheNextPut 承接。
    @Test fun lostSecondMovePutRetainsItsOwnEvidence() = test {
        // 与 supersededUnapplied503DoesNotAuthorizeUpdatingIndependentExactBody 钉住同一套 ETag / GET 观测：
        // 源副本 e-source；目标路径被一份独立同正文副本 B1 占用并带同一强标签 e-target；本地改到 B2 后重启/再同步
        init(source = ics("Original"), sourceTag = "e-source")
        move()
        val sourceBody = checkNotNull(fake.resource(home, name)).ics
        assertEquals("e-source", fake.resource(home, name)?.etag)
        fake.beforeResponse = { request ->
            status(503).takeIf { request.method == "PUT" && request.path == work + name }
        }
        sync()
        val first = checkNotNull(fake.resource(work, name)).ics
        fake.resource(work, name)!!.etag = "e-target"
        edit("Second write reached server")
        fake.beforeResponse = { request ->
            status(503).takeIf { request.method == "PUT" && request.path == work + name && request.getHeader("If-Match") != null }
        }
        now += 120_000
        fake.clearLog()
        sync()
        // 目标 B1 原样保留，不被本地的 B2 覆盖；该次 GET 观测到的就是 (B1, e-target)
        assertTrue("必须对目标字面路径做 GET 观测：${fake.requests("GET").map { it.path }}", fake.requests("GET").any { it.path == work + name })
        assertEquals(first, fake.resource(work, name)?.ics)
        assertEquals("e-target", fake.resource(work, name)?.etag)
        assertEquals(SyncStatus.ERROR, row.syncStatus)
        assertEquals("Second write reached server", row.summary)
        assertTrue(fake.requests("PUT").none { it.getHeader("If-Match") != null })
        assertTrue(fake.requests("DELETE").isEmpty())
        // 源副本保留，并作为可还原快照（来源 = 源路径）
        assertEquals(sourceBody, fake.resource(home, name)?.ics)
        assertEquals(home + name, RemoteSnapshot.of(row).href)
        assertEquals(sourceBody, RemoteSnapshot.of(row).ics)
        // 没有任何已确认的尝试；两次 PUT 各自留痕：第一次未知（B1），第二次被拒（B2）
        assertNull(outbox.putSubmission(id))
        val trace = outbox.putAttemptLog(id, work + name)
        assertEquals(listOf(PutResult.UNKNOWN, PutResult.REJECTED), trace.map { it.result })
        assertEquals(first, trace[0].ics)
        assertEquals(row.icalendarData, trace[1].ics)
    }

    // 有确认绑定的正例：步骤 1 的 2xx 已持久化后，行绑定在目标路径上；之后每一次 PUT 都有自己的留痕，
    // 结果不明的那次可以在绑定路径上按值恢复（整份正文 == 本操作的未决提交 ⇒ 自愈 / 以 GET 自带的强标签条件重推），不需要重新认领目标
    @Test fun confirmedStep1LeavesIndependentTraceForTheNextPut() = test {
        init()
        move()
        sync()
        assertEquals(SyncStatus.CLEAN, row.syncStatus)
        assertNull(fake.resource(home, name))
        assertEquals(work + name, row.remoteHref)
        edit("Second write reached server")
        var lose = true
        fake.beforeResponse = { request ->
            status(503).takeIf { lose && request.method == "PUT" && request.path == work + name && request.getHeader("If-Match") != null }
        }
        now += 120_000
        sync()
        lose = false
        // 第二次 PUT 的留痕独立于步骤 1（那次确认已随操作完成而清除）：结果未知、带请求条件、正文是当前本地稿
        val trace = outbox.putAttemptLog(id, work + name)
        assertEquals(listOf(PutResult.UNKNOWN), trace.map { it.result })
        assertEquals(PutCondition.IF_MATCH, trace.single().condKind)
        assertEquals(row.icalendarData, trace.single().ics)
        now += 120_000
        fake.clearLog()
        sync()
        assertEquals(SyncStatus.CLEAN, row.syncStatus)
        assertEquals(row.icalendarData, fake.resource(work, name)?.ics)
        assertTrue(fake.requests("DELETE").isEmpty())
        assertTrue(outbox.putAttemptLog(id, work + name).isEmpty())
    }

    @Test fun twoLostBoundConditionalPutsKeepPerAttemptNumbersAndConvergeOnRestart() = test {
        init()
        move()
        sync()
        assertEquals(SyncStatus.CLEAN, row.syncStatus)
        assertEquals(work + name, row.remoteHref)
        val boundEtag = checkNotNull(row.etag)
        // 第一次合法条件 PUT：服务器落盘成功但响应丢失（attempt 1 = UNKNOWN，条件 = 绑定标签）
        edit("Bound write one")
        val firstBody = row.icalendarData
        var lostPuts = 0
        fake.beforeResponse = { request ->
            if (lostPuts < 2 && request.method == "PUT" && request.path == work + name && request.getHeader("If-Match") != null) {
                lostPuts++
                status(503)
            } else null
        }
        now += 120_000
        sync()
        assertEquals(1, lostPuts)
        val afterFirst = checkNotNull(fake.resource(work, name))
        assertEquals(firstBody, afterFirst.ics)
        assertNotEquals(boundEtag, afterFirst.etag)
        val log1 = outbox.putAttemptLog(id, work + name)
        assertEquals(listOf(PutResult.UNKNOWN), log1.map { it.result })
        assertEquals(PutCondition.IF_MATCH, log1.single().condKind)
        assertEquals(boundEtag, log1.single().condEtag)
        assertEquals(firstBody, log1.single().ics)
        val attemptOne = checkNotNull(log1.single().attemptNo)

        // 第二次合法条件 PUT（仍在同一世代内再次编辑）：GET 读回 attempt 1 的正文与强标签后按值重推，这次同样落盘成功但响应丢失
        edit("Bound write two")
        val secondBody = row.icalendarData
        now += 120_000
        sync()
        assertEquals(2, lostPuts)
        val afterSecond = checkNotNull(fake.resource(work, name))
        assertEquals(secondBody, afterSecond.ics)
        assertNotEquals(afterFirst.etag, afterSecond.etag)
        val log2 = outbox.putAttemptLog(id, work + name)
        assertEquals(listOf(PutResult.UNKNOWN, PutResult.UNKNOWN), log2.map { it.result })
        assertNotEquals(attemptOne, checkNotNull(log2[1].attemptNo))
        assertEquals(afterFirst.etag, log2[1].condEtag)
        assertEquals(secondBody, log2[1].ics)

        // 重启（全新引擎实例，仅靠 SQLite 留痕）：不覆盖、不发无条件写，按绑定路径对账后收敛到 CLEAN 且远端保持 attempt 2 的正文
        fake.beforeResponse = null
        fake.clearLog()
        now += 120_000
        sync()
        assertEquals(SyncStatus.CLEAN, row.syncStatus)
        assertEquals(secondBody, fake.resource(work, name)?.ics)
        assertEquals(afterSecond.etag, fake.resource(work, name)?.etag)
        assertTrue(fake.resource(home, name) == null)
        assertTrue(fake.requests("DELETE").isEmpty())
        // 对账靠读取结算：GET 读回的正文与强标签就是未决操作自己的提交，末轮零 PUT（旧条件的 PUT 也不发）
        assertTrue(fake.requests("PUT").isEmpty())
        assertTrue(fake.requests("GET").any { it.path == work + name })
        assertTrue(outbox.putAttemptLog(id, work + name).isEmpty())
    }

    @Test fun initiallyConfirmedMoveMustRecheckTargetBeforeDeletingUnchangedSource() = test {
        init()
        move()
        val original = checkNotNull(fake.resource(home, name)).ics
        val peer = ics("Peer replaced the confirmed target")
        fake.beforeResponse = { request ->
            if (request.method == "PUT" && request.path == work + name) {
                val confirmed = checkNotNull(fake.resource(work, name)).etag
                fake.putResource(work, name, peer)
                status(201).setHeader("ETag", "\"$confirmed\"")
            } else null
        }
        sync()
        assertEquals(peer, fake.resource(work, name)?.ics)
        assertEquals(original, fake.resource(home, name)?.ics)
        assertTrue(fake.requests("DELETE").isEmpty())
    }

    @Test fun cleanupRetryMustPreserveSourceVersionWhenTargetChangesAfterPrecheck() = test {
        init()
        move()
        fake.beforeProcessing = { request ->
            status(503).takeIf { request.method == "DELETE" && request.path == home + name }
        }
        sync()
        assertTrue(checkNotNull(entry).isMoveCleanupOnly)
        val authorized = checkNotNull(fake.resource(work, name)).ics
        fake.putResource(home, name, authorized)
        val peer = ics("Peer changed the target after its precheck")
        var replaced = false
        fake.beforeProcessing = { request ->
            if (!replaced && request.method == "GET" && request.path == home + name) {
                replaced = true
                fake.putResource(work, name, peer)
            }
            null
        }
        now += 120_000
        sync()
        assertTrue(replaced)
        assertEquals(peer, fake.resource(work, name)?.ics)
        assertEquals(authorized, fake.resource(home, name)?.ics)
    }

    @Test fun weakSourceStillRequiresTargetRecheckOnInitialCleanup() = test {
        init()
        db.transaction { it.exec("UPDATE events SET etag = ? WHERE id = ?", "W/\"weak-source\"", id) }
        move()
        val submitted = row.icalendarData
        fake.putResource(home, name, submitted)
        val peer = ics("Different target with weak validator")
        fake.beforeResponse = { request ->
            if (request.method == "PUT" && request.path == work + name) {
                fake.putResource(work, name, peer)
                status(201).setHeader("ETag", "W/\"weak-target\"")
            } else null
        }
        sync()
        assertEquals(submitted, fake.resource(home, name)?.ics)
        assertTrue(fake.requests("DELETE").isEmpty())
    }

    @Test fun propfindMustTakeTagAndBodyFromTheRequestedHref() = test {
        init()
        edit("First local write")
        val submitted = row.icalendarData
        fake.omitEtagOnPut = true
        fake.omitEtagOnGet = true
        val unrelatedTag = "future-peer-tag"
        fake.beforeProcessing = { request ->
            when {
                request.method == "PROPFIND" && request.path == home + name -> report(
                    8, response(home + "other.ics", "\"$unrelatedTag\"", submitted),
                    response(home + name, "\"actual-target-tag\"", submitted),
                ).setResponseCode(200)
                request.method == "REPORT" && request.path == home -> report(8)
                else -> null
            }
        }
        sync()
        val stored = row.etag
        val peer = ics("Unseen peer version")
        fake.putResource(home, name, peer).etag = unrelatedTag
        edit("Second local write")
        sync()
        assertEquals("A foreign href supplied the validator $stored", peer, fake.resource(home, name)?.ics)
        assertNotEquals(unrelatedTag, stored)
    }

    @Test fun tagOnlyPropfindBetweenEqualGetsCannotSupplyStrongCondition() = test {
        init()
        edit("First local write")
        val submitted = row.icalendarData
        val peer = ics("Intermediate unseen version")
        val peerTag = "peer-content-hash"
        fake.omitEtagOnPut = true
        fake.omitEtagOnGet = true
        var afterListing = false
        fake.beforeProcessing = { request ->
            when {
                request.method == "PROPFIND" && request.path == home + name -> {
                    fake.putResource(home, name, peer).etag = peerTag
                    afterListing = true
                    report(8, response(home + name, "\"$peerTag\""))
                }
                afterListing && request.method == "GET" && request.path == home + name -> {
                    afterListing = false
                    fake.putResource(home, name, submitted)
                    status(200).setHeader("ETag", "W/\"submitted\"").setBody(submitted)
                }
                request.method == "REPORT" && request.path == home -> report(8)
                else -> null
            }
        }
        sync()
        val stored = row.etag
        fake.putResource(home, name, peer).etag = peerTag
        fake.beforeProcessing = null
        edit("Second local write")
        sync()
        assertEquals("中间版本的强标签不能取代同正文 GET 的弱标签，落库标签=$stored", peer, fake.resource(home, name)?.ics)
    }

    private fun respPropstatFailure(path: String) =
        "<d:response><d:href>$path</d:href><d:propstat><d:prop><d:getetag/></d:prop>" +
            "<d:status>HTTP/1.1 404 Not Found</d:status></d:propstat></d:response>"

    @Test fun failedPropertyOnlyAliasDoesNotBecomePermanentSeparateResourceEvidence() = test {
        init()
        fake.beforeProcessing = { request ->
            if (request.method == "REPORT" && request.path == home) {
                report(8, response(home + name, "\"e2\"", ics("Original")), respPropstatFailure(home + alias))
            } else null
        }
        sync(force = true)
        assertTrue(events.sharedPathKeys("home").isEmpty())
        assertTrue(events.sharedPathKeys("work").isEmpty())
    }

    @Test fun provenAliasRemainsSeparateFromInFlightLiteralAndOtherCalendar() = test {
        init()
        fake.putResource(home, alias, ics("Alias"))
        fake.putResource(work, alias, ics("Other calendar alias"))
        sync(force = true)
        assertTrue(events.sharedPathKeys("home").contains(home + name))
        assertTrue(events.sharedPathKeys("work").isEmpty())
        edit("Pending literal")
        db.transaction { it.exec("UPDATE sync_outbox SET next_attempt_at_ms = ? WHERE event_id = ?", now + 600_000, id) }
        fake.putResource(home, alias, ics("Alias updated independently"))
        sync(force = true)
        assertEquals("Pending literal", row.summary)
        assertEquals("Alias updated independently", events.getByHref("home", home + alias)?.summary)
        fake.deleteResource(home, alias)
        sync(force = true)
        assertNull(events.getByHref("home", home + alias))
        assertTrue(events.sharedPathKeys("home").contains(home + name))
    }

    private suspend fun Fixture.snapshotAheadOfCleanOccupant(): RemoteSnapshot {
        init()
        move()
        fake.deleteResource(home, name)
        val old = ics("Older occupant")
        fake.putResource(work, name, old)
        sync()
        val occupant = checkNotNull(events.getByHref("work", work + name))
        assertEquals("Older occupant", occupant.summary)
        val newer = ics("Newer snapshot only")
        fake.putResource(work, name, newer).etag = "newer"
        edit("Retry the failed move")
        fake.beforeProcessing = { request ->
            status(503).takeIf { request.method == "REPORT" && request.path == work }
        }
        sync()
        assertEquals(newer, row.conflictRemoteIcs)
        assertEquals("Older occupant", events.get(occupant.id)?.summary)
        return RemoteSnapshot.of(row)
    }

    @Test fun openingRestorePanelCannotReplaceNewerSnapshotWithOlderCleanOccupant() = test {
        val newer = snapshotAheadOfCleanOccupant()
        fake.deleteResource(work, name)
        assertFalse(events.canRestoreRemoteVersion(row))
        assertEquals(newer, RemoteSnapshot.of(row))
    }

    @Test fun checkedRestoreCannotReplaceNewerSnapshotWithOlderCleanOccupant() = test {
        val newer = snapshotAheadOfCleanOccupant()
        fake.deleteResource(work, name)
        assertThrows(RestoreRejectedException::class.java) { events.restoreRemoteVersion(id, newer) }
        assertEquals(newer, RemoteSnapshot.of(row))
    }

    @Test fun staleRestoreRejectsEveryChangedSnapshotFieldWithoutWriting() = test {
        init()
        edit("Unsynced local change")
        events.markError(id, "Preview", ics("Snapshot"), "snapshot", remoteHref = home + name)
        val current = RemoteSnapshot.of(row)
        for (expected in listOf(
            current.copy(href = home + alias), current.copy(etag = "other"), current.copy(deleted = true),
            current.copy(ics = ics("Different preview")),
        )) {
            assertThrows(RestoreRejectedException::class.java) { events.restoreRemoteVersion(id, expected) }
            assertEquals(current, RemoteSnapshot.of(row))
            assertEquals("Unsynced local change", row.summary)
        }
    }

    @Test fun duplicateRidRemainsUnknownWithCancellationAndExdate() {
        val rid = "20261103T090000Z"
        val one = exception("RECURRENCE-ID:$rid")
        val active = one.substringAfter("PRODID:-//CalWidget//Review//EN\r\n").substringBefore("END:VCALENDAR")
        val master = ics("Master").substringAfter("PRODID:-//CalWidget//Review//EN\r\n")
            .substringBefore("END:VCALENDAR").replace("END:VEVENT", "RRULE:FREQ=DAILY;COUNT=3\r\nEXDATE:$rid\r\nEND:VEVENT")
        val duplicate = active.replace("SUMMARY:Exception", "STATUS:CANCELLED")
        val pair = one.replace("END:VCALENDAR", master + duplicate + "END:VCALENDAR")
        assertTrue(editor.slotUncertain(one, pair, uid, rid, utc))
    }

    @Test fun rdateEndProofChecksHistoricalDatesUnlessExcludedForBoundedAndUnboundedRules() {
        val zone = "America/Sao_Paulo"
        fun timed(end: String, rule: String, excluded: Boolean) = calendar(
            "BEGIN:VEVENT", "UID:$uid", "DTSTAMP:20261101T080000Z", "DTSTART;TZID=$zone:20260110T120000",
            end, rule, "RDATE;TZID=$zone:20181103T120000,20260112T120000",
            *(if (excluded) arrayOf("EXDATE;TZID=$zone:20181103T120000") else emptyArray()),
            "END:VEVENT",
        )
        for (rule in listOf("RRULE:FREQ=YEARLY", "RRULE:FREQ=DAILY;COUNT=2", "RRULE:FREQ=DAILY;UNTIL=20260111T150000Z")) {
            fun equivalent(excluded: Boolean) = editor.sameContent(
                timed("DTEND;TZID=$zone:20260111T120000", rule, excluded), timed("DURATION:P1D", rule, excluded), uid, utc,
            )
            assertFalse(rule, equivalent(false))
            assertTrue(rule, equivalent(true))
        }
    }

    @Test fun deletingRejectedLocalSeriesCannotDeleteIndependentRemoteSeries() = test {
        init(source = null)
        val created = events.create(
            "home",
            EventDraft(
                "Independent recurrence",
                EventTiming.AllDay(LocalDate.of(2026, 11, 2), LocalDate.of(2026, 11, 3)),
                recurrence = RruleEdit.Preset(RecurrencePreset(RecurrencePreset.Freq.DAILY, count = 2)),
            ),
        )
        id = created.id
        val path = checkNotNull(entry?.targetHref)
        val filename = path.substringAfterLast('/')
        val independent = row.icalendarData
        fake.putResource(home, filename, independent)
        fake.beforeProcessing = { request ->
            status(503).takeIf { request.method == "GET" && request.path == path }
        }
        sync()
        assertTrue(checkNotNull(outbox.putSubmissionRecord(id)).rejected)
        assertEquals(
            MutationResult.Applied,
            DefaultSeriesRepository(db).deleteSeries(SeriesKey("home", row.uid), mapOf(id to row), utc, Instant.ofEpochMilli(now)),
        )
        fake.beforeProcessing = null
        fake.clearLog()
        sync()
        assertEquals(independent, fake.resource(home, filename)?.ics)
        assertTrue(fake.requests("DELETE").none { it.path == path })
    }

    @Test fun deferredSeriesCleanupRechecksPeerTargetAndPreservesBothSourceRows() = test {
        init(ics("Master").replace("END:VEVENT", "RRULE:FREQ=DAILY;COUNT=3\r\nEND:VEVENT"))
        val detachedName = "detached.ics"
        val detached = exception("RECURRENCE-ID:20261103T090000Z")
        fake.putResource(home, detachedName, detached)
        sync(force = true)
        val detachedId = checkNotNull(events.getByHref("home", home + detachedName)).id
        move()
        val detachedTarget = checkNotNull(outbox.get(detachedId)?.targetHref)
        val detachedFilename = detachedTarget.substringAfterLast('/')
        val peer = detached.replace("SUMMARY:Exception", "SUMMARY:Other edited exception")
        fake.beforeResponse = { request ->
            if (request.method == "PUT" && request.path == detachedTarget) {
                val acknowledged = checkNotNull(fake.resource(work, detachedFilename)).etag
                fake.putResource(work, detachedFilename, peer)
                status(201).setHeader("ETag", "\"$acknowledged\"")
            } else null
        }
        sync()
        assertEquals(peer, fake.resource(work, detachedFilename)?.ics)
        assertEquals(detached, fake.resource(home, detachedName)?.ics)
        assertNotNull("系列不能因目标端例外已换版而拆开", fake.resource(home, name))
    }

    @Test fun identicalUnknownDetachedBodyCannotBypassRejectedMove412() = test {
        val wall = "20260706T090000"
        val malformed = season("+0200").filterNot { it == "TZOFFSETTO:+0200" }.toTypedArray()
        val source = exception("RECURRENCE-ID;TZID=Review/Seasonal:$wall", *malformed)
        init(source)
        move()
        val targetName = checkNotNull(entry?.targetHref).substringAfterLast('/')
        val independent = row.icalendarData
        assertTrue(editor.slotUncertain(source, independent, uid, wall, utc))
        fake.putResource(work, targetName, independent)
        sync()
        assertEquals(independent, fake.resource(work, targetName)?.ics)
        assertEquals(source, fake.resource(home, name)?.ics)
        assertTrue(fake.requests("DELETE").isEmpty())
    }

    @Test fun utcObservanceStartCannotProveIdenticalSeasonalBinding() =
        checkInvalidObservanceStart("DTSTART:19700329T020000Z")

    @Test fun tzidObservanceStartCannotProveIdenticalSeasonalBinding() =
        checkInvalidObservanceStart("DTSTART;TZID=Review/Other:19700329T020000")

    private fun checkInvalidObservanceStart(invalidStart: String) {
        val rid = "20260706T090000"
        val declaration = season("+0200").map {
            if (it == "DTSTART:19700329T020000") invalidStart else it
        }.toTypedArray()
        val a = exception("RECURRENCE-ID;TZID=Review/Seasonal:$rid", *declaration)
        val b = a.replace("SUMMARY:Exception", "SUMMARY:Peer")
        assertTrue(invalidStart, editor.slotUncertain(a, b, uid, rid, utc))
    }

    @Test fun rejectedAttemptFollowedByAnUnapplied503DoesNotAuthorizeSourceCleanup() = test {
        init()
        move()
        val independent = row.icalendarData
        fake.putResource(work, name, independent)
        fake.beforeProcessing = { request ->
            status(503).takeIf { request.method == "GET" && request.path == work + name }
        }
        sync()
        assertTrue(checkNotNull(outbox.putSubmissionRecord(id)).rejected)
        now += 120_000
        fake.beforeProcessing = { request ->
            status(503).takeIf { request.method == "PUT" && request.path == work + name }
        }
        sync()
        now += 1_000_000
        fake.beforeProcessing = null
        fake.clearLog()
        sync()
        assertEquals(independent, fake.resource(work, name)?.ics)
        assertNotNull("未落盘的 503 不能给此前明确拒绝的正文字节补发删除许可", fake.resource(home, name))
    }

    @Test fun supersededUnapplied503DoesNotAuthorizeUpdatingIndependentExactBody() = test {
        // 与 lostSecondMovePutRetainsItsOwnEvidence 钉住同一套 ETag / GET 观测：
        // 源副本 e-source；目标路径被一份独立同正文副本 B1 占用并带同一强标签 e-target；本地改到 B2 后重启/再同步
        init(source = ics("Original"), sourceTag = "e-source")
        move()
        val independent = row.icalendarData
        fake.beforeProcessing = { request ->
            status(503).takeIf { request.method == "PUT" && request.path == work + name }
        }
        sync()
        assertNull(fake.resource(work, name))
        fake.putResource(work, name, independent).etag = "e-target"
        edit("Later version must not overwrite independent copy")
        fake.beforeProcessing = null
        now += 120_000
        fake.clearLog()
        sync()
        // 该次 GET 观测到的就是 (B1, e-target)；与上一用例的输入观测一致，仅因先前尝试已被明确拒绝而不得条件覆盖
        assertTrue("必须对目标字面路径做 GET 观测：${fake.requests("GET").map { it.path }}", fake.requests("GET").any { it.path == work + name })
        assertEquals(independent, fake.resource(work, name)?.ics)
        assertEquals("e-target", fake.resource(work, name)?.etag)
        assertTrue(fake.requests("PUT").none { it.getHeader("If-Match") != null })
        assertEquals(ics("Original"), fake.resource(home, name)?.ics)
        assertEquals("e-source", fake.resource(home, name)?.etag)
    }

    @Test fun migrationCannotPromoteLegacyUnconfirmedAttemptToDeleteAuthority() = test {
        init()
        move()
        val independent = row.icalendarData
        fake.putResource(work, name, independent)
        fake.beforeProcessing = { request ->
            status(503).takeIf { request.method == "GET" && request.path == work + name }
        }
        sync()
        assertTrue(checkNotNull(outbox.putSubmissionRecord(id)).rejected)
        // A v4 row had this same path/body/version after a 412 and failed GET, but there was no outcome column.
        db.transaction {
            it.exec("ALTER TABLE sync_put_submissions DROP COLUMN rejected")
            it.exec("ALTER TABLE calendars DROP COLUMN external_missing")
            it.exec("DROP TABLE todo_list_ops") // v4 尚无清单删除恢复表。
            it.exec("PRAGMA user_version = 4")
        }
        SchemaMigrator.migrate(db)
        now += 120_000
        fake.beforeProcessing = null
        fake.clearLog()
        sync()
        assertEquals(independent, fake.resource(work, name)?.ics)
        assertNotNull(fake.resource(home, name))
        assertTrue(fake.requests("DELETE").isEmpty())
    }

    @Test fun cleanAliasIsNotAnOccupantForTheLiteralErrorRow() = test {
        init()
        fake.putResource(home, alias, ics("Distinct alias"))
        sync(force = true)
        val independent = checkNotNull(events.getByHref("home", home + alias))
        edit("Local literal edit")
        val literalSnapshot = ics("Peer edited literal")
        fake.putResource(home, name, literalSnapshot)
        fake.beforeProcessing = { request ->
            status(403).takeIf { request.method == "PUT" && request.path == home + name }
        }
        sync()
        assertEquals(SyncStatus.ERROR, row.syncStatus)
        val confirmed = RemoteSnapshot.of(row)
        assertTrue(events.canRestoreRemoteVersion(row))
        assertEquals(literalSnapshot, events.restoreRemoteVersion(id, confirmed)?.icalendarData)
        assertEquals(independent, events.get(independent.id))
    }

    @Test fun staleTakeRemoteClickCannotOverwriteTheCurrentConflictSnapshot() = test {
        init()
        val older = events.upsertFromRemote("home", uid, home + "old-clean.ics", "older", ics("Older occupancy"), utc).event
        db.transaction { it.exec("UPDATE events SET remote_href = ? WHERE id = ?", home + alias, older.id) }
        edit("Unsynced edit")
        assertTrue(events.markUpdateConflictIfUnchanged(id, "home", home + name, uid, "s1", ics("First snapshot"), false, utc))
        val preview = RemoteSnapshot.of(row)
        events.upsertFromRemote("home", uid, home + name, "s2", ics("New snapshot"), utc)
        val latest = RemoteSnapshot.of(row)
        assertNotEquals(preview, latest)
        assertThrows(RestoreRejectedException::class.java) { events.resolveConflictTakeRemote(id, preview) }
        assertEquals(latest, RemoteSnapshot.of(row))
    }

    @Test fun weakUpdateWithLostWriteAndNewLocalEditUsesSubmissionEvidence() = test {
        init()
        db.transaction { it.exec("UPDATE events SET etag = ? WHERE id = ?", "W/\"initial\"", id) }
        edit("First edit committed remotely")
        val first = row.icalendarData
        fake.beforeResponse = { request ->
            status(503).takeIf { request.method == "PUT" && request.path == home + name }
        }
        sync()
        assertEquals(first, fake.resource(home, name)?.ics)
        edit("Later local edit")
        now += 120_000
        fake.beforeResponse = null
        sync()
        assertEquals(SyncStatus.CLEAN, row.syncStatus)
        assertEquals(row.icalendarData, fake.resource(home, name)?.ics)
    }

    @Test fun unknownDetachedSpeculativeTargetKeepsTombstonePending() = test {
        val rid = "RECURRENCE-ID;TZID=Asia/Tokyo:20260706T090000"
        val source = exception(rid)
        val unknown = exception(rid, "BEGIN:VTIMEZONE", "TZID:Asia/Tokyo",
            "BEGIN:STANDARD", "DTSTART:19700101T000000", "END:STANDARD", "END:VTIMEZONE")
        init(source)
        move()
        val target = checkNotNull(entry?.targetHref)
        val targetName = target.substringAfterLast('/')
        fake.beforeProcessing = { request ->
            if (request.method == "PUT" && request.path == target) {
                now += 1000
                events.move(id, "home")
                fake.putResource(work, targetName, unknown)
                status(503)
            } else null
        }
        sync()
        val tombstone = events.listByCalendar("work", includeDeleted = true).single { it.deletedAtMs != null }
        fake.beforeProcessing = null
        fake.clearLog()
        sync()
        assertEquals(unknown, fake.resource(work, targetName)?.ics)
        assertTrue(fake.requests("DELETE").none { it.path == target })
        assertNotNull("无法确认身份时继续保留墓碑等待探测", events.get(tombstone.id))
    }

    @Test fun taglessMoveTargetMustNotInheritSourceStrongTagOnStep2() = test {
        val sourceTag = "source-resource-token"
        init(sourceTag = sourceTag)
        move()
        fake.omitEtagOnPut = true
        fake.omitEtagOnGet = true
        fake.beforeProcessing = { request ->
            when {
                request.method == "PROPFIND" && request.path == work + name -> status(404)
                request.method == "REPORT" && request.path == work -> report(8)
                else -> null
            }
        }
        sync()
        assertEquals(SyncStatus.CLEAN, row.syncStatus)
        assertEquals(work + name, row.remoteHref)
        val stored = row.etag
        val peer = ics("Peer target version with the same opaque token as the old source")
        fake.putResource(work, name, peer).etag = sourceTag
        edit("Local target edit")
        sync()
        assertEquals("目标三次确认均无标签，步骤 2 落库标签=$stored", peer, fake.resource(work, name)?.ics)
        assertNotEquals(sourceTag, stored)
    }

    @Test fun reviewRecheckWithMatchingBodyAndDifferentTagCannotEvictOccupant() = test {
        val snapshot = snapshotAheadOfCleanOccupant()
        val retained = checkNotNull(events.getByHref("work", work + name))
        fake.putResource(work, name, snapshot.ics!!).etag = "different-observation"
        // Keep the ordinary pull from replacing the occupant before the explicit recheck.
        sync()
        assertNotNull("only cached occupant was evicted without matching the preview tag", events.get(retained.id))
    }

    @Test fun reviewSameTagDifferentBodyCannotEvictOccupantOnRestore() = test {
        val snapshot = snapshotAheadOfCleanOccupant()
        val occupant = checkNotNull(events.getByHref("work", work + name))
        assertNotEquals(snapshot.ics, occupant.icalendarData)
        db.transaction { it.exec("UPDATE events SET etag = ? WHERE id = ?", snapshot.etag, occupant.id) }
        assertThrows(RestoreRejectedException::class.java) { events.restoreRemoteVersion(id, snapshot) }
        assertNotNull(events.get(occupant.id))
    }
}
