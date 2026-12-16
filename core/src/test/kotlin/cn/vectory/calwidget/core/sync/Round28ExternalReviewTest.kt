package cn.vectory.calwidget.core.sync

import cn.vectory.calwidget.core.caldav.EtagNormalizer
import cn.vectory.calwidget.core.ical.DefaultIcsEditor
import cn.vectory.calwidget.core.model.Account
import cn.vectory.calwidget.core.model.Calendar
import cn.vectory.calwidget.core.model.EventDraft
import cn.vectory.calwidget.core.model.EventTiming
import cn.vectory.calwidget.core.model.OutboxOpKind
import cn.vectory.calwidget.core.model.SyncStatus
import cn.vectory.calwidget.core.storage.AccountRepository
import cn.vectory.calwidget.core.storage.CalendarRepository
import cn.vectory.calwidget.core.storage.EventRepository
import cn.vectory.calwidget.core.storage.JdbcSqlDatabase
import cn.vectory.calwidget.core.storage.OutboxRepository
import cn.vectory.calwidget.core.storage.RemoteSnapshot
import cn.vectory.calwidget.core.storage.RestoreRejectedException
import cn.vectory.calwidget.core.storage.SchemaMigrator
import cn.vectory.calwidget.core.storage.SqlDatabase
import cn.vectory.calwidget.core.storage.SqlTx
import cn.vectory.calwidget.core.storage.draftOf
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class Round28ExternalReviewTest {
    @get:Rule val temp = TemporaryFolder()

    private val home = "/dav/home/"
    private val work = "/dav/work/"
    private val uid = "round28-external"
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

        fun addBaseline(href: String, body: String) {
            db.transaction {
                it.exec("INSERT INTO sync_recreate_baselines (event_id, href, icalendar_data) VALUES (?, ?, ?)", id, href, body)
            }
        }

        override fun close() {
            fake.shutdown()
            db.close()
        }
    }

    private fun test(block: suspend Fixture.() -> Unit) {
        Fixture().use { fixture -> runBlocking { fixture.block() } }
    }

    @Test fun firstCreate412DoesNotClaimAnIndependentlyPreplacedExactBody() = test {
        init(source = null)
        val draft = EventRepository(
            db, editor, utc, { now }, { "created" }, outbox,
        ).create(
            "home", EventDraft("New", EventTiming.AllDay(LocalDate.of(2026, 11, 2), LocalDate.of(2026, 11, 3))),
        )
        id = draft.id
        val filename = checkNotNull(entry?.targetHref).substringAfterLast('/')
        fake.putResource(home, filename, row.icalendarData)
        sync()
        assertEquals(SyncStatus.ERROR, row.syncStatus)
        assertNull(row.remoteHref)
        assertNotNull(row.conflictRemoteIcs)
    }

    @Test fun firstMove412DoesNotDeleteSourceForAnIndependentlyPreplacedExactBody() = test {
        init()
        move()
        fake.putResource(work, name, row.icalendarData)
        sync()
        assertNotNull("未证实属于本行的目标副本不能授权删除源副本", fake.resource(home, name))
        assertTrue(fake.requests("DELETE").isEmpty())
        assertEquals(SyncStatus.ERROR, row.syncStatus)
    }

    @Test fun definitivelyRejectedMovePutDoesNotBecomeAReplayBaselineWhenGetFails() = test {
        init()
        move()
        val preplaced = row.icalendarData
        fake.putResource(work, name, preplaced)
        fake.beforeProcessing = { request ->
            if (request.method == "GET" && request.path == work + name) MockResponse().setResponseCode(503) else null
        }
        assertEquals(1, sync().pushRetrying)
        edit("Must not overwrite independent target")
        now += 120_000
        fake.beforeProcessing = null
        fake.clearLog()
        sync()
        assertEquals("服务器已经明确拒绝第一次 PUT，不能把它提升为已写基线", preplaced, fake.resource(work, name)?.ics)
        assertTrue(fake.requests("PUT").none { it.getHeader("If-Match") != null })
        assertNotNull(fake.resource(home, name))
    }

    @Test fun cleanupDoesNotDeleteTheOnlyRemoteCopyWhenTargetDivergedAfterStepOne() = test {
        init()
        edit("Body published to target")
        move()
        fake.beforeProcessing = { request ->
            if (request.method == "DELETE" && request.path == home + name) MockResponse().setResponseCode(503) else null
        }
        assertEquals(1, sync().pushRetrying)
        assertEquals(OutboxOpKind.MOVE, entry?.opKind)
        assertNull(entry?.targetHref)
        val uploadedBody = checkNotNull(fake.resource(work, name)).ics
        fake.putResource(home, name, uploadedBody)
        fake.putResource(work, name, ics("Peer changed the only target"))
        fake.beforeProcessing = null
        fake.clearLog()
        now += 120_000
        sync()
        assertEquals("目标正文已不含获确认的版本，源副本不能按历史提交清理", uploadedBody, fake.resource(home, name)?.ics)
        assertTrue(fake.requests("DELETE").size <= 1)
    }

    @Test fun lostMovePutWithLaterEditKeepsPeerSourceAndTargetWithoutReplay() = test {
        init()
        move()
        var uploaded: String? = null
        fake.beforeProcessing = { request ->
            if (request.method == "PUT" && request.path == work + name) {
                uploaded = request.body.clone().readUtf8()
                fake.putResource(work, name, checkNotNull(uploaded))
                MockResponse().setResponseCode(503)
            } else null
        }
        assertEquals(1, sync().pushRetrying)
        edit("Latest local write")
        val peer = ics("Peer edited source")
        fake.putResource(home, name, peer)
        fake.beforeProcessing = null
        fake.clearLog()
        now += 120_000
        val retried = sync()
        // Round 30 契约（astra Q2 方案 C）：迁入路径上只有结果未知的那次写入，之后本地又有编辑——不认领、不 If-Match 重推、不删源；
        // 他端改过的源、迁入路径上的旧副本、本地最新稿三者都保留，行进入可处理的 ERROR
        assertEquals(peer, fake.resource(home, name)?.ics)
        assertEquals(uploaded, fake.resource(work, name)?.ics)
        assertTrue(fake.requests("PUT").none { it.getHeader("If-Match") != null })
        assertTrue(fake.requests("DELETE").isEmpty())
        assertEquals(1, retried.errors.size)
        assertEquals("Latest local write", row.summary)
        assertEquals(SyncStatus.ERROR, row.syncStatus)
    }

    private suspend fun Fixture.restoreMoveAndGetBackup(): String {
        init()
        move()
        var changed = false
        fake.beforeProcessing = { request ->
            if (!changed && request.method == "DELETE" && request.path == home + name) {
                changed = true
                fake.putResource(home, name, ics("Peer source"))
            }
            null
        }
        sync()
        assertTrue(changed)
        assertEquals(SyncStatus.ERROR, row.syncStatus)
        assertNotNull(events.restoreRemoteVersion(id, RemoteSnapshot.of(row)))
        fake.beforeProcessing = null
        return "$uid-$id.ics"
    }

    @Test fun rehomedMoveDoesNotClaimAnExactIndependentFallback() = test {
        val fallback = restoreMoveAndGetBackup()
        fake.putResource(home, name, ics("Foreign").replace("UID:$uid", "UID:foreign"))
        sync()
        assertEquals(OutboxOpKind.MOVE, entry?.opKind)
        assertEquals(home + fallback, entry?.targetHref)
        val independent = row.icalendarData
        fake.putResource(home, fallback, independent)
        fake.clearLog()
        sync()
        assertNotNull("回迁不能用预置的同正文备用路径授权删除备份", fake.resource(work, name))
        assertEquals(independent, fake.resource(home, fallback)?.ics)
        assertTrue(fake.requests("DELETE").isEmpty())
        assertEquals(SyncStatus.ERROR, row.syncStatus)
    }

    @Test fun rebuiltCreateDoesNotClaimAnExactIndependentFallback() = test {
        val fallback = restoreMoveAndGetBackup()
        val independent = row.icalendarData
        fake.beforeProcessing = { request ->
            if (request.method == "DELETE" && request.path == work + name) {
                fake.putResource(home, name, ics("Foreign").replace("UID:$uid", "UID:foreign"))
                fake.putResource(home, fallback, independent)
            }
            null
        }
        sync()
        assertEquals(independent, fake.resource(home, fallback)?.ics)
        assertNull("重建没写入备用路径，不能认领他端已有副本", row.remoteHref)
        assertEquals(SyncStatus.ERROR, row.syncStatus)
    }

    @Test fun baselineOnADifferentLiteralSharedPathCannotAuthorizeMoveReplay() = test {
        init()
        val oldTarget = ics("Peer put this independently")
        fake.putResource(work, name, oldTarget)
        fake.putResource(work, alias, oldTarget.replace("independently", "at alias"))
        sync(force = true)
        assertTrue(events.sharedPathKeys("work").contains(work + name))
        move()
        addBaseline(work + alias, oldTarget)
        fake.clearLog()
        sync()
        assertEquals("另一个字面路径的基线不能签发覆盖许可", oldTarget, fake.resource(work, name)?.ics)
        assertTrue(fake.requests("PUT").none { it.getHeader("If-Match") != null })
        assertNotNull(fake.resource(home, name))
    }

    private suspend fun Fixture.importWeakSource() {
        init(sourceTag = "e3")
        fake.beforeProcessing = { request ->
            if (request.method == "REPORT" && request.path == home) {
                report(8, response(home + name, "W/\"e3\"", ics("Original")))
            } else null
        }
        sync(force = true)
        assertEquals("W/\"e3\"", row.etag)
        fake.beforeProcessing = null
        fake.clearLog()
    }

    @Test fun weakTagDoesNotAuthorizeUpdateDeleteOrMoveCleanupAfterStrongGetOfChangedBody() {
        for (action in listOf("update", "delete", "move")) test {
            importWeakSource()
            val peer = ics("Peer changed")
            fake.putResource(home, name, peer).etag = "e3"
            when (action) {
                "update" -> edit("Local edit")
                "delete" -> events.delete(id)
                "move" -> move()
            }
            sync()
            assertEquals(action, peer, fake.resource(home, name)?.ics)
            assertTrue(action, fake.requests("DELETE").isEmpty())
            assertTrue(action, fake.requests("PUT").none { it.path == home + name })
        }
    }

    @Test fun reportStrongTagCannotBeJoinedToTaglessGetAndUsedToOverwrite() = test {
        init()
        val peer = ics("Peer only version")
        fake.putResource(home, name, peer).etag = "e3"
        fake.beforeProcessing = { request ->
            when {
                request.method == "REPORT" && request.path == home -> report(8, response(home + name, "\"e3\""))
                request.method == "GET" && request.path == home + name ->
                    MockResponse().setResponseCode(200).setBody(ics("Different GET representation"))
                else -> null
            }
        }
        sync(force = true)
        fake.beforeProcessing = null
        edit("Local edit")
        sync()
        assertEquals(peer, fake.resource(home, name)?.ics)
    }

    @Test fun reportStrongTagIsNotPromotedWhenGetReturnsWeakTag() = test {
        init()
        val peer = ics("Peer changed")
        fake.putResource(home, name, peer).etag = "e3"
        fake.beforeProcessing = { request ->
            when {
                request.method == "REPORT" && request.path == home -> report(8, response(home + name, "\"e3\""))
                request.method == "GET" && request.path == home + name ->
                    MockResponse().setResponseCode(200).setHeader("ETag", "W/\"e3\"").setBody(ics("Previously read"))
                else -> null
            }
        }
        sync(force = true)
        assertEquals("W/\"e3\"", row.etag)
        fake.beforeProcessing = null
        edit("Local edit")
        sync()
        assertEquals(peer, fake.resource(home, name)?.ics)
    }

    @Test fun successfulPutFollowedByWeakGetRetainsWeakEvidence() = test {
        init()
        edit("First local write")
        fake.beforeResponse = { request ->
            if (request.method == "PUT" && request.path == home + name) {
                val stored = checkNotNull(fake.resource(home, name))
                MockResponse().setResponseCode(204).setHeader("ETag", "W/\"${stored.etag}\"")
            } else if (request.method == "GET" && request.path == home + name) {
                val stored = checkNotNull(fake.resource(home, name))
                MockResponse().setResponseCode(200).setHeader("ETag", "W/\"${stored.etag}\"").setBody(stored.ics)
            } else if (request.method == "REPORT" && request.path == home) {
                // 增量报告暂时还没包含这次写入，因此检查推送写下的 ETag。
                report(8)
            } else null
        }
        val result = sync()
        assertTrue(result.errors.toString(), result.errors.isEmpty())
        assertTrue(row.etag, EtagNormalizer.isWeak(row.etag))
    }

    @Test fun weakMoveTargetConfirmationCannotReuseTheStrongTagFromTheSourcePath() = test {
        val sourceToken = "resource-scoped-tag"
        init(sourceTag = sourceToken)
        move()
        fake.beforeResponse = { request ->
            when {
                request.method == "PUT" && request.path == work + name ->
                    MockResponse().setResponseCode(201).setHeader("ETag", "W/\"target-weak\"")
                request.method == "GET" && request.path == work + name ->
                    MockResponse().setResponseCode(200).setHeader("ETag", "W/\"target-weak\"")
                        .setBody(checkNotNull(fake.resource(work, name)).ics)
                request.method == "REPORT" && request.path == work -> report(8)
                else -> null
            }
        }
        sync()
        assertEquals(SyncStatus.CLEAN, row.syncStatus)
        assertEquals(work + name, row.remoteHref)
        val peer = ics("Peer changed the target")
        fake.putResource(work, name, peer).etag = sourceToken
        fake.beforeResponse = null
        edit("Local target edit")
        sync()
        assertEquals(peer, fake.resource(work, name)?.ics)
    }

    @Test fun strongOpaqueSlashesRoundTripAndEmptyStrongTagIsNotACondition() = test {
        init(sourceTag = "W/W/")
        assertEquals("W/W/", row.etag)
        edit("New local text")
        sync()
        assertEquals("\"W/W/\"", fake.requests("PUT").single().getHeader("If-Match"))
        assertNull(EtagNormalizer.forStorage("\"\""))
        assertNull(EtagNormalizer.ifMatchHeader("\"\""))
    }

    @Test fun identicalMalformedDeclarationsCannotProveDetachedIdentity() {
        val malformed = season("+0200").filterNot { it == "TZOFFSETTO:+0200" }.toTypedArray()
        val a = exception("RECURRENCE-ID;TZID=Review/Seasonal:20260706T090000", *malformed)
        val b = a.replace("SUMMARY:Exception", "SUMMARY:Remote")
        assertTrue(editor.slotUncertain(a, b, uid, "20260706T090000", utc))
        assertFalse(editor.sameRecurrenceSlot(a, b, uid, "20260706T090000", utc))
    }

    @Test fun seasonalDeclarationProofIsNarrowAndDateOrFloatingIdentityIsZoneIndependent() {
        val wall = "20260706T090000"
        val a = exception("RECURRENCE-ID;TZID=Review/Seasonal:$wall", *season("+0200"))
        val changed = exception("RECURRENCE-ID;TZID=Review/Seasonal:$wall", *season("+0300"))
        val zulu = exception("RECURRENCE-ID:20260706T070000Z", *season("+0200"))
        assertTrue(editor.sameRecurrenceSlot(a, a, uid, wall, utc))
        assertTrue(editor.slotUncertain(a, changed, uid, wall, utc))
        assertTrue(editor.slotUncertain(a, zulu, uid, wall, utc))
        val floating = exception("RECURRENCE-ID:$wall")
        val date = exception("RECURRENCE-ID;VALUE=DATE:20260706")
        for (zone in listOf(ZoneId.of("Asia/Tokyo"), ZoneId.of("America/Los_Angeles"))) {
            assertTrue(editor.sameRecurrenceSlot(floating, floating, uid, wall, zone))
            assertTrue(editor.sameRecurrenceSlot(date, date, uid, "20260706", zone))
            assertFalse(editor.sameRecurrenceSlot(floating, date, uid, wall, zone))
        }
    }

    @Test fun incompleteSingleOffsetDeclarationDoesNotAuthorizeMatchingUtcSlot() {
        val a = exception(
            "RECURRENCE-ID;TZID=Review/Incomplete:20260706T090000",
            "BEGIN:VTIMEZONE", "TZID:Review/Incomplete",
            "BEGIN:STANDARD", "TZOFFSETTO:+0100", "END:STANDARD", "END:VTIMEZONE",
        )
        val b = exception("RECURRENCE-ID:20260706T080000Z")
        assertTrue(editor.slotUncertain(a, b, uid, "20260706T090000", utc))
    }

    @Test fun completeSeasonalDeclarationStillRequiresUniqueLiteralException() {
        val wall = "20260706T090000"
        val a = exception("RECURRENCE-ID;TZID=Review/Seasonal:$wall", *season("+0200"))
        val duplicate = a.substringAfter("END:VTIMEZONE\r\n").substringBefore("END:VCALENDAR")
        val b = a.replace("END:VCALENDAR", duplicate.replace("SUMMARY:Exception", "SUMMARY:Competing exception") + "END:VCALENDAR")
        assertFalse(editor.sameRecurrenceSlot(a, b, uid, wall, utc))
    }

    private val tokyoRid = "RECURRENCE-ID;TZID=Asia/Tokyo:20260706T090000"

    private fun detachedWithUnknownZone(): String = exception(
        tokyoRid, "BEGIN:VTIMEZONE", "TZID:Asia/Tokyo",
        "BEGIN:STANDARD", "DTSTART:19700101T000000", "END:STANDARD", "END:VTIMEZONE",
    )

    private suspend fun Fixture.restoreDetachedMoveAndGetTombstone(): String {
        init(source = exception(tokyoRid))
        move()
        var injected = false
        fake.beforeProcessing = { request ->
            if (!injected && request.method == "DELETE" && request.path == home + name) {
                injected = true
                fake.putResource(home, name, exception(tokyoRid).replace("SUMMARY:Exception", "SUMMARY:Peer source"))
            }
            null
        }
        sync()
        assertTrue(injected)
        assertEquals(SyncStatus.ERROR, row.syncStatus)
        assertNotNull(events.restoreRemoteVersion(id, RemoteSnapshot.of(row)))
        fake.beforeProcessing = null
        return events.listByCalendar("work", includeDeleted = true).single().id
    }

    @Test fun update412OnUnknownRestoredSourceDoesNotRehomeViaBackup() = test {
        val tombstoneId = restoreDetachedMoveAndGetTombstone()
        edit("Pending source update")
        db.transaction { it.exec("UPDATE sync_outbox SET next_attempt_at_ms = ? WHERE event_id = ?", now + 600_000, tombstoneId) }
        val unknown = detachedWithUnknownZone()
        fake.putResource(home, name, unknown)
        fake.clearLog()
        sync()
        assertEquals(unknown, fake.resource(home, name)?.ics)
        assertNotNull("无法确认源槽位时应继续保留备份墓碑", events.get(tombstoneId))
        assertNotEquals(OutboxOpKind.MOVE, entry?.opKind)
        assertTrue(fake.requests("DELETE").isEmpty())
    }

    @Test fun successfulButUnknownBackupProbeDoesNotRecreateOrRetireTheTombstone() = test {
        val tombstoneId = restoreDetachedMoveAndGetTombstone()
        val unknown = detachedWithUnknownZone()
        fake.deleteResource(home, name)
        fake.putResource(work, name, unknown)
        fake.clearLog()
        sync()
        assertEquals(unknown, fake.resource(work, name)?.ics)
        assertNotNull("无法确认备份槽位时应继续保留墓碑", events.get(tombstoneId))
        assertTrue(fake.requests("PUT").isEmpty())
        assertTrue(fake.requests("DELETE").isEmpty())
    }

    private fun timedEnd(zone: String, start: String, end: String, vararg rest: String): String = calendar(
        "BEGIN:VEVENT", "UID:$uid", "DTSTAMP:20261101T080000Z", "DTSTART;TZID=$zone:$start", end,
        *rest, "SUMMARY:Timed", "END:VEVENT",
    )

    @Test fun unboundedRuleInAbolishedDstZoneStillChecksHistoricalRdates() {
        val zone = "America/Sao_Paulo"
        val start = "20260110T120000"
        val recurrence = arrayOf(
            "RRULE:FREQ=YEARLY",
            "RDATE;TZID=$zone:20181103T120000,20260112T120000",
        )
        val exact = timedEnd(zone, start, "DTEND;TZID=$zone:20260111T120000", *recurrence)
        val nominal = timedEnd(zone, start, "DURATION:P1D", *recurrence)
        assertFalse("2018-11-03 的名义日跨巴西夏令时，精确时长只有 23 小时", editor.sameContent(exact, nominal, uid, utc))
    }

    @Test fun historicalRdateMeaningfulEndChangeMustKeepTheMoveSource() = test {
        val zone = "America/Sao_Paulo"
        val start = "20260110T120000"
        val recurrence = arrayOf("RRULE:FREQ=YEARLY", "RDATE;TZID=$zone:20181103T120000")
        val exact = timedEnd(zone, start, "DTEND;TZID=$zone:20260111T120000", *recurrence)
        val nominal = timedEnd(zone, start, "DURATION:P1D", *recurrence)
        init(source = exact)
        move()
        // 迁移会升版本地正文（DTSTAMP / LAST-MODIFIED / SEQUENCE）：目标上应是本行提交的那一份，而不是源端最初的字节
        val submitted = row.icalendarData
        fake.beforeProcessing = { request ->
            if (request.method == "PUT" && request.path == work + name) fake.putResource(home, name, nominal)
            null
        }
        sync()
        assertEquals(nominal, fake.resource(home, name)?.ics)
        assertEquals(submitted, fake.resource(work, name)?.ics)
    }

    @Test fun southernHemisphereRdateAndExdateProofSeparatesNominalDaysFromExactHours() {
        val zone = "Australia/Sydney"
        val start = "20260928T120000"
        val rdates = "RDATE;TZID=$zone:20260929T120000,20261003T120000"
        val exdate = "EXDATE;TZID=$zone:20261003T120000"
        val exact = "DTEND;TZID=$zone:20260929T120000"
        assertFalse(editor.sameContent(
            timedEnd(zone, start, exact, rdates), timedEnd(zone, start, "DURATION:P1D", rdates), uid, utc,
        ))
        assertTrue(editor.sameContent(
            timedEnd(zone, start, exact, rdates, exdate), timedEnd(zone, start, "DURATION:P1D", rdates, exdate), uid, utc,
        ))
        assertTrue(editor.sameContent(
            timedEnd(zone, start, exact, rdates), timedEnd(zone, start, "DURATION:PT24H", rdates), uid, utc,
        ))
    }

    @Test fun recurrenceGuardsForPeriodsExceptionsAndCandidateCapStayConservative() {
        val zone = "Australia/Sydney"
        val start = "20260928T120000"
        val exact = "DTEND;TZID=$zone:20260929T120000"
        val period = "RDATE;VALUE=PERIOD:20261001T020000Z/PT2H"
        assertFalse(editor.sameContent(
            timedEnd(zone, start, exact, period), timedEnd(zone, start, "DURATION:PT24H", period), uid, utc,
        ))
        val detached = listOf(
            "BEGIN:VEVENT", "UID:$uid", "DTSTAMP:20261101T080000Z",
            "RECURRENCE-ID;TZID=$zone:20260929T120000", "DTSTART;TZID=$zone:20261003T120000", "END:VEVENT",
        ).joinToString("\r\n", postfix = "\r\n")
        fun withException(end: String) = timedEnd(zone, start, end, "RRULE:FREQ=DAILY;COUNT=2")
            .replace("END:VCALENDAR", detached + "END:VCALENDAR")
        assertFalse(editor.sameContent(withException(exact), withException("DURATION:P1D"), uid, utc))
        val overBudget = "RRULE:FREQ=DAILY;COUNT=5000"
        assertFalse(editor.sameContent(
            timedEnd("Etc/UTC", start, "DTEND;TZID=Etc/UTC:20260929T120000", overBudget),
            timedEnd("Etc/UTC", start, "DURATION:P1D", overBudget), uid, utc,
        ))
    }

    @Test fun allDayDurationRemainsCalendarBasedAcrossDstInEitherHemisphere() {
        fun allDay(end: String) = calendar(
            "BEGIN:VEVENT", "UID:$uid", "DTSTAMP:20261101T080000Z",
            "DTSTART;VALUE=DATE:20261003", end, "RRULE:FREQ=DAILY;COUNT=3", "END:VEVENT",
        )
        for (zone in listOf(ZoneId.of("Australia/Sydney"), ZoneId.of("America/New_York"))) {
            assertTrue(editor.sameContent(allDay("DTEND;VALUE=DATE:20261005"), allDay("DURATION:P2D"), uid, zone))
        }
    }

    @Test fun literalAliasesAcrossPagesStaySeparateEvenWithIdenticalBodyAndTag() = test {
        init()
        val duplicate = ics("Identical representations")
        var page = 0
        fake.beforeProcessing = { request ->
            if (request.method == "REPORT" && request.path == work) {
                when (++page) {
                    1 -> report(8, response(work + name, "\"equal\"", duplicate), failedItem(work, 507))
                    else -> report(9, response(work + alias, "\"equal\"", duplicate))
                }
            } else null
        }
        val imported = sync(force = true)
        assertTrue(imported.errors.toString(), imported.errors.isEmpty())
        assertEquals(2, page)
        assertTrue(events.sharedPathKeys("work").contains(work + name))
        assertEquals(setOf(work + name, work + alias), events.listByCalendar("work").map { it.remoteHref }.toSet())
    }

    @Test fun tombstonePlusSuccessDoesNotProveTwoLiveLiteralResources() = test {
        init(source = null)
        events.upsertFromRemote("work", uid, work + name, "old", ics("Original"), utc)
        fake.beforeProcessing = { request ->
            if (request.method == "REPORT" && request.path == work) {
                report(8, failedItem(work + name, 404), response(work + alias, "\"new\"", ics("Renamed spelling")))
            } else null
        }
        val imported = sync(force = true)
        assertTrue(imported.errors.toString(), imported.errors.isEmpty())
        assertTrue("404 不是第二份资源的证据", events.sharedPathKeys("work").isEmpty())
    }

    private suspend fun Fixture.failedMoveWithSnapshot() {
        init()
        move()
        fake.deleteResource(home, name)
        fake.putResource(work, name, ics("Snapshot one"))
        sync()
        assertEquals(SyncStatus.ERROR, row.syncStatus)
        assertEquals(work + name, row.conflictRemoteHref)
        assertNull(entry)
    }

    @Test fun staleClickDoesNotRefreshASecondSnapshotBehindTheUsersBack() = test {
        failedMoveWithSnapshot()
        val seen = RemoteSnapshot.of(row)
        events.markError(id, "New snapshot", ics("Snapshot two"), "snapshot-two", remoteHref = work + name)
        val second = RemoteSnapshot.of(row)
        assertNotEquals(seen, second)
        val failure = runCatching { events.restoreRemoteVersion(id, seen) }.exceptionOrNull()
        assertTrue(failure.toString(), failure is RestoreRejectedException)
        assertEquals("拒绝使用旧预览时不能先改写当前快照", second, RemoteSnapshot.of(row))
    }

    @Test fun restoreRechecksOccupantEditedAfterPreflightEvenWithUnchangedTag() = test {
        failedMoveWithSnapshot()
        val seen = RemoteSnapshot.of(row)
        val occupant = checkNotNull(events.getByHref("work", work + name))
        assertEquals(seen.etag, occupant.etag)
        // 适配说明（Round 29）：本实现的还原只有「预检读取」与「还原事务」两次事务，快照核对与占位核对都在还原事务内完成，
        // 所以交错位置是预检读取之后、还原事务之前（第 2 个事务），而不是第 3 个；用例要构造的「预检之后、写入之前占位被编辑」不变
        db.transactionsBeforeAction = 1
        db.action = {
            now += 1_000
            events.update(occupant.id, draftOf(occupant, editor, utc).copy(summary = "Unsynced occupant edit"))
        }
        val failure = runCatching { events.restoreRemoteVersion(id, seen) }.exceptionOrNull()
        assertNotNull(failure)
        assertEquals("Unsynced occupant edit", events.get(occupant.id)?.summary)
        assertEquals(SyncStatus.MODIFIED_LOCAL, events.get(occupant.id)?.syncStatus)
        assertEquals(occupant.etag, events.get(occupant.id)?.etag)
        assertEquals(seen, RemoteSnapshot.of(row))
    }

    @Test fun stalePreviewWithoutOccupantCannotRestoreTheNewSnapshot() = test {
        init()
        edit("Unsynced local edit")
        events.markError(id, "Preview", ics("Snapshot one"), "s1", remoteHref = home + name)
        val seen = RemoteSnapshot.of(row)
        events.markError(id, "Refresh", ics("Snapshot two"), "s2", remoteHref = home + name)
        val second = RemoteSnapshot.of(row)
        val failure = runCatching { events.restoreRemoteVersion(id, seen) }.exceptionOrNull()
        assertTrue(failure.toString(), failure is RestoreRejectedException)
        assertEquals(second, RemoteSnapshot.of(row))
        assertEquals("Unsynced local edit", row.summary)
    }
}
