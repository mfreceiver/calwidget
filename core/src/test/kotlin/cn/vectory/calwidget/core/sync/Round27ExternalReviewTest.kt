package cn.vectory.calwidget.core.sync

import cn.vectory.calwidget.core.ical.DefaultIcsEditor
import cn.vectory.calwidget.core.ical.IcsSemantic
import cn.vectory.calwidget.core.model.Account
import cn.vectory.calwidget.core.model.Calendar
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
import java.time.ZoneId
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class Round27ExternalReviewTest {
    @get:Rule val temp = TemporaryFolder()

    private val editor = DefaultIcsEditor()
    private val utc = ZoneId.of("UTC")
    private val uid = "review"
    private val name = "$uid.ics"
    private val aliasName = "%72eview.ics"
    private val home = "/dav/home/"
    private val work = "/dav/work/"

    private fun envelope(vararg contents: String): String =
        (listOf("BEGIN:VCALENDAR", "VERSION:2.0", "PRODID:-//Review//EN") + contents + "END:VCALENDAR" + "").joinToString("\r\n")

    private fun event(vararg contents: String): String =
        (listOf("BEGIN:VEVENT", "UID:$uid", "DTSTAMP:20260101T000000Z") + contents + "END:VEVENT").joinToString("\r\n")

    private fun plain(summary: String) = envelope(event(
        "DTSTART:20261102T090000Z", "DTEND:20261102T100000Z", "SUMMARY:$summary",
    ))

    private fun item(path: String, tag: String, body: String): String =
        "<d:response><d:href>$path</d:href><d:propstat><d:prop><d:getetag>$tag</d:getetag>" +
            "<c:calendar-data>$body</c:calendar-data></d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response>"

    private fun deleted(path: String): String =
        "<d:response><d:href>$path</d:href><d:status>HTTP/1.1 404 Not Found</d:status></d:response>"

    private fun report(token: Int, vararg items: String, more: Boolean = false): MockResponse {
        val continuation = if (more) "<d:response><d:href>$home</d:href><d:status>HTTP/1.1 507 Insufficient Storage</d:status></d:response>" else ""
        return MockResponse().setResponseCode(207).setHeader("Content-Type", "application/xml").setBody(
            "<d:multistatus xmlns:d=\"DAV:\" xmlns:c=\"urn:ietf:params:xml:ns:caldav\">" +
                "$continuation${items.joinToString("")}<d:sync-token>$token</d:sync-token></d:multistatus>",
        )
    }

    private class InterleavedDb(private val delegate: SqlDatabase) : SqlDatabase by delegate {
        var afterCommit: (() -> Unit)? = null
        override fun <T> transaction(block: (SqlTx) -> T): T = delegate.transaction(block).also { afterCommit?.invoke() }
    }

    private inner class Fixture : AutoCloseable {
        val fake = FakeRadicale()
        var now = 1793433600000L
        private var serial = 0
        val db = InterleavedDb(JdbcSqlDatabase(temp.newFile().absolutePath))
        val calendars = CalendarRepository(db) { now }
        val outbox = OutboxRepository(db) { now }
        val events = EventRepository(db, editor, utc, { now }, { "review-${++serial}" }, outbox)
        lateinit var id: String
        val row get() = checkNotNull(events.get(id))

        suspend fun open(initial: String, initialName: String) {
            SchemaMigrator.migrate(db)
            fake.start()
            AccountRepository(db) { now }.upsert(Account(Account.SINGLE_ACCOUNT_ID, fake.baseUrl, "review", "review", null, null, now, now))
            for ((cal, path) in listOf("home" to home, "work" to work)) {
                fake.addCalendar(path, cal)
                calendars.upsert(Calendar(cal, Account.SINGLE_ACCOUNT_ID, path, cal, null, null, true, false, false, true, null, null, 0, now))
            }
            fake.putResource(home, initialName, initial)
            assertTrue(sync().errors.isEmpty())
            id = events.listByCalendar("home").single().id
        }

        suspend fun sync(force: Boolean = false) = DefaultSyncEngine(
            SimpleHttpClient(fake.baseUrl), calendars, events, outbox, editor, { now }, zoneProvider = { utc },
        ).sync(CalDavCredentials(fake.baseUrl, "review", "fixture"), forceFullPull = force)

        fun edit(id: String = this.id, title: String) {
            now += 1000
            events.update(id, draftOf(checkNotNull(events.get(id)), editor, utc).copy(summary = title))
        }

        fun move() {
            now += 1000
            events.move(id, "work")
        }

        fun homeReports(vararg pages: MockResponse) {
            var page = 0
            fake.beforeProcessing = { req ->
                if (req.method == "REPORT" && req.path == home && page < pages.size) pages[page++] else null
            }
        }

        suspend fun forkForRestore() {
            move()
            fake.deleteResource(home, name)
            fake.putResource(work, name, plain("Target snapshot"))
            sync(force = true)
            assertEquals(SyncStatus.ERROR, row.syncStatus)
            assertNotNull(row.conflictRemoteIcs)
        }

        suspend fun restoreAfterSourceConflict(): String {
            move()
            var changed = false
            fake.beforeProcessing = { req ->
                if (req.method == "DELETE" && req.path == home + name && !changed) {
                    fake.putResource(home, name, plain("Source conflict"))
                    changed = true
                }
                null
            }
            sync()
            assertTrue(changed)
            val backup = fake.resource(work, name)!!.ics
            fake.beforeProcessing = null
            events.restoreRemoteVersion(id)
            val tombstone = events.listByCalendar("work", includeDeleted = true).single()
            assertEquals(backup, outbox.putSubmission(tombstone.id)?.ics)
            return backup
        }

        override fun close() {
            fake.shutdown()
            db.close()
        }
    }

    private fun scenario(initial: String = plain("Initial"), initialName: String = name, block: suspend Fixture.() -> Unit) = runBlocking {
        Fixture().use { f -> f.open(initial, initialName); f.block() }
    }

    @Test fun monthlyCountSkipsSeptember31BeforeNominalDurationCrossesDst() {
        val tz = "America/New_York"
        fun series(end: String) = envelope(event("DTSTART;TZID=$tz:20260831T080000", end, "RRULE:FREQ=MONTHLY;COUNT=2"))
        assertFalse(IcsSemantic.equal(series("DTEND;TZID=$tz:20260902T080000"), series("DURATION:P2D"), uid, utc))
    }

    @Test fun monthlyNominalChangeOnSourceSurvivesMoveRetry() = scenario(
        envelope(event("DTSTART;TZID=America/New_York:20260831T080000", "DTEND;TZID=America/New_York:20260902T080000", "RRULE:FREQ=MONTHLY;COUNT=2")),
    ) {
        move()
        var changed: String? = null
        fake.beforeProcessing = { req ->
            if (req.method == "DELETE" && req.path == home + name && changed == null) {
                changed = fake.resource(work, name)!!.ics.replace("DTEND;TZID=America/New_York:20260902T080000", "DURATION:P2D")
                check(changed!!.contains("DURATION:P2D"))
                fake.putResource(home, name, changed!!)
            }
            null
        }
        sync()
        assertNotNull(changed)
        assertEquals(changed, fake.resource(home, name)?.ics)
    }

    @Test fun multipleRdatesAndUntilCrossingDstKeepDayAndWeekChangesDistinct() {
        val tz = "Europe/Berlin"
        fun meeting(end: String, recurrence: String) = envelope(event("DTSTART;TZID=$tz:20261017T080000", end, recurrence))
        for (recurrence in listOf(
            "RDATE;TZID=$tz:20261019T080000,20261020T080000\r\nRDATE;TZID=$tz:20261024T080000",
            "RRULE:FREQ=DAILY;UNTIL=20261026T080000Z",
        )) {
            assertFalse(IcsSemantic.equal(meeting("DTEND;TZID=$tz:20261024T080000", recurrence), meeting("DURATION:P1W", recurrence), uid, utc))
        }
        val date = "DTSTART;VALUE=DATE:20261024"
        assertTrue(IcsSemantic.equal(envelope(event(date, "DTEND;VALUE=DATE:20261031")), envelope(event(date, "DURATION:P1W")), uid, utc))
        assertFalse(IcsSemantic.equal(envelope(event(date, "DTEND;VALUE=DATE:20261025")), envelope(event(date, "DURATION:-P1D")), uid, utc))
    }

    @Test fun untilAfterDstDoesNotChangeAnExactHoursDuration() {
        val tz = "Europe/Berlin"
        fun meeting(end: String) = envelope(event("DTSTART;TZID=$tz:20261020T080000", end, "RRULE:FREQ=DAILY;UNTIL=20261026T080000Z"))
        assertTrue(IcsSemantic.equal(meeting("DTEND;TZID=$tz:20261020T090000"), meeting("DURATION:PT1H"), uid, utc))
    }

    private val customTz = "Review/Observances"

    private fun observances(tz: String, summerOffset: String): String = listOf(
        "BEGIN:VTIMEZONE", "TZID:$tz", "BEGIN:STANDARD", "DTSTART:20261025T030000", "TZOFFSETFROM:$summerOffset", "TZOFFSETTO:+0100",
        "RRULE:FREQ=YEARLY;BYMONTH=10;BYDAY=-1SU", "END:STANDARD",
        "BEGIN:DAYLIGHT", "DTSTART:20260329T020000", "TZOFFSETFROM:+0100", "TZOFFSETTO:$summerOffset",
        "RRULE:FREQ=YEARLY;BYMONTH=3;BYDAY=-1SU", "END:DAYLIGHT", "END:VTIMEZONE",
    ).joinToString("\r\n")

    private fun detached(rid: String) = event(rid, "DTSTART:20260701T100000Z", "SUMMARY:Exception")

    @Test fun summerObservationDisambiguatesIdenticalDetachedRidBeforeSourceDelete() = scenario(
        envelope(observances(customTz, "+0200"), detached("RECURRENCE-ID;TZID=$customTz:20260701T090000")),
    ) {
        move()
        fake.beforeProcessing = { req ->
            if (req.method == "DELETE" && req.path == home + name) MockResponse().setResponseCode(503) else null
        }
        sync()
        assertTrue(outbox.get(id)!!.isMoveCleanupOnly)
        val target = fake.resource(work, name)!!.ics.replace("+0200", "+0300")
        fake.putResource(work, name, target)
        fake.beforeProcessing = null
        now += 60_000
        sync()
        assertNotNull(fake.resource(home, name))
    }

    @Test fun prefixedBuiltinWithConflictingDeclarationDoesNotNormalizeEnd() {
        val tz = "/apple.com/Europe/Berlin"
        fun meeting(end: String) = envelope(observances(tz, "+0300"), event("DTSTART;TZID=$tz:20260701T090000", end))
        assertFalse(IcsSemantic.equal(meeting("DTEND;TZID=$tz:20260701T100000"), meeting("DURATION:PT1H"), uid, utc))
    }

    @Test fun validEmbeddedFixedOffsetAllowsEquivalentEndAndDuration() {
        val tz = "Review/NoSeasonalShift"
        val embedded = listOf(
            "BEGIN:VTIMEZONE", "TZID:$tz", "BEGIN:STANDARD", "DTSTART:19700101T000000",
            "TZOFFSETFROM:+0100", "TZOFFSETTO:+0100", "END:STANDARD", "END:VTIMEZONE",
        ).joinToString("\r\n")
        fun meeting(end: String) = envelope(embedded, event("DTSTART;TZID=$tz:20260701T090000", end))
        assertTrue(IcsSemantic.equal(meeting("DTEND;TZID=$tz:20260701T100000"), meeting("DURATION:PT1H"), uid, utc))
    }

    @Test fun seriesFloatingRidInheritsMasterWhileIndependentDateAndFloatingStayDistinct() {
        val wall = "20260701T090000"
        val utcRid = detached("RECURRENCE-ID:20260701T000000Z")
        val floatingRid = detached("RECURRENCE-ID:$wall")
        val dateRid = detached("RECURRENCE-ID;VALUE=DATE:20260701")
        val master = event("DTSTART;TZID=Asia/Tokyo:20260630T090000", "RRULE:FREQ=DAILY;COUNT=5")
        assertTrue(editor.sameRecurrenceSlot(envelope(master, floatingRid), envelope(master, utcRid), uid, wall, utc))
        assertFalse(editor.sameRecurrenceSlot(envelope(floatingRid), envelope(utcRid), uid, wall, utc))
        assertFalse(editor.sameRecurrenceSlot(envelope(dateRid), envelope(floatingRid), uid, "20260701", utc))
        assertFalse(editor.sameRecurrenceSlot(envelope(master, floatingRid), envelope(master, dateRid), uid, wall, utc))
    }

    @Test fun malformedEmbeddedDeclarationCannotBeHiddenByAPrefixedBuiltinName() {
        val tz = "/apple.com/Asia/Tokyo"
        val valid = observances(tz, "+0900")
        val malformed = valid.replace("TZOFFSETTO:+0100", "TZOFFSETTO:bad")
        val raw = "20260701T090000"
        val rid = detached("RECURRENCE-ID;TZID=$tz:$raw")
        assertFalse(editor.sameRecurrenceSlot(envelope(valid, rid), envelope(malformed, rid), uid, raw, utc))
    }

    @Test fun lostMoveResponseWithLaterEditKeepsTargetAndSourceWithoutReplay() = scenario {
        move()
        var lost = false
        fake.beforeResponse = { req ->
            if (req.method == "PUT" && req.path == work + name && !lost) {
                lost = true
                MockResponse().setResponseCode(503)
            } else null
        }
        sync()
        assertTrue(lost)
        val uploaded = checkNotNull(fake.resource(work, name)).ics
        edit(title = "Replayed body")
        now += 60_000
        fake.beforeResponse = null
        fake.clearLog()
        val retried = sync()
        // Round 30 契约（astra Q2 方案 C）：迁入路径上只有结果未知的那次写入，之后本地又有编辑——新目标上的这份副本即使就是本行发出的正文，
        // 对客户端也与他端独立写入的副本不可区分：不认领、不发 If-Match 覆盖、不删源；本地最新稿、目标上的副本、源副本都保留，进入可处理的 ERROR
        assertEquals(retried.errors.toString(), 1, retried.errors.size)
        assertTrue(fake.requests("PUT").none { it.path == work + name && it.getHeader("If-Match") != null })
        assertTrue(fake.requests("DELETE").isEmpty())
        assertEquals(SyncStatus.ERROR, row.syncStatus)
        assertEquals("Replayed body", row.summary)
        assertEquals(uploaded, fake.resource(work, name)?.ics)
        assertNotNull(fake.resource(home, name))
    }

    @Test fun laterLocalEditDuringUnconfirmedMoveNeverDeletesSource() = scenario {
        move()
        fake.beforeResponse = { req ->
            if (req.method == "PUT" && req.path == work + name) MockResponse().setResponseCode(503) else null
        }
        sync()
        val uploaded = checkNotNull(fake.resource(work, name)).ics
        fake.beforeResponse = null
        edit(title = "Replayed version")
        now += 60_000
        // 重试期间（引擎读取迁入路径之前）本地又保存了一版，源副本同时被他端改成相同正文
        var changed: String? = null
        fake.beforeProcessing = { req ->
            if (req.method == "GET" && req.path == work + name && changed == null) {
                edit(title = "Unsent edit")
                changed = row.icalendarData
                fake.putResource(home, name, changed!!)
            }
            null
        }
        fake.clearLog()
        val retried = sync()
        assertNotNull(changed)
        // Round 30 契约：不认领迁入路径上的副本、不 If-Match 重推；源副本无论是否被改动都不删除，本地最新稿（同步期间保存的那一版）不被覆盖。
        // 核对迁入路径时行刚被再次编辑：按旧版本得出的结论不能落到新版本上，这一轮只退避、不报错
        assertTrue(fake.requests("PUT").none { it.path == work + name && it.getHeader("If-Match") != null })
        assertTrue(fake.requests("DELETE").isEmpty())
        assertEquals(changed, row.icalendarData)
        assertEquals(SyncStatus.MODIFIED_LOCAL, row.syncStatus)
        assertEquals(cn.vectory.calwidget.core.model.OutboxOpKind.MOVE, outbox.get(row.id)?.opKind)
        // 下一次同步没有新的在途编辑：迁入路径上副本的归属仍无法确认 ⇒ 可处理的 ERROR；三份正文各自保留
        fake.beforeProcessing = null
        fake.clearLog()
        now += 60_000
        val settled = sync()
        assertEquals(settled.errors.toString(), 1, settled.errors.size)
        assertTrue(fake.requests("PUT").none { it.getHeader("If-Match") != null })
        assertTrue(fake.requests("DELETE").isEmpty())
        assertEquals(SyncStatus.ERROR, row.syncStatus)
        assertEquals("Unsent edit", row.summary)
        assertEquals(changed, fake.resource(home, name)?.ics)
        assertEquals(uploaded, fake.resource(work, name)?.ics)
        assertEquals(changed, row.icalendarData)
    }

    @Test fun confirmedTombstoneOnWorkDoesNotAuthorizeWritingAnIndependentHomeFallback() = scenario {
        val backup = restoreAfterSourceConflict()
        fake.deleteResource(work, name)
        fake.putResource(home, name, plain("Unrelated occupant").replace("UID:$uid", "UID:other"))
        val fallback = "$uid-$id.ics"
        fake.putResource(home, fallback, backup)
        edit(title = "Unsynced restored edit")
        sync()
        assertEquals(backup, fake.resource(home, fallback)?.ics)
    }

    @Test fun moveBackCannotUseWorkBackupAsEvidenceAboutAnIndependentHomeFallback() = scenario {
        val backup = restoreAfterSourceConflict()
        fake.putResource(home, name, plain("Unrelated occupant").replace("UID:$uid", "UID:other"))
        val fallback = "$uid-$id.ics"
        fake.putResource(home, fallback, backup)
        edit(title = "Unsynced restoration")
        sync()
        now += 60_000
        sync()
        assertEquals(backup, fake.resource(home, fallback)?.ics)
    }

    @Test fun weakReportTagCannotBePromotedToOverwriteCurrentStrongVersion() = scenario {
        val newer = fake.putResource(home, name, plain("Concurrent strong version"))
        homeReports(report(88, item(home + name, "W/\"${newer.etag}\"", plain("Weak report version"))))
        sync(force = true)
        assertEquals("W/\"${newer.etag}\"", row.etag)
        edit(title = "Local edit")
        fake.clearLog()
        sync()
        val header = fake.requests("PUT").firstOrNull()?.getHeader("If-Match")
        assertEquals("PUT If-Match=$header", newer.ics, fake.resource(home, name)?.ics)
    }

    @Test fun weakStoredTagCannotAuthorizeDeletingAMoveSourceChangedByPeer() = scenario {
        val newer = fake.putResource(home, name, plain("Concurrent strong version"))
        homeReports(report(88, item(home + name, "W/\"${newer.etag}\"", plain("Weak report version"))))
        sync(force = true)
        move()
        fake.clearLog()
        sync()
        assertEquals(newer.ics, fake.resource(home, name)?.ics)
    }

    @Test fun strongOpaqueValueBeginningWithWSlashAllowsFailedMoveTargetRestore() = scenario {
        move()
        fake.deleteResource(home, name)
        val target = plain("Target body with a strong tag")
        fake.putResource(work, name, target)
        fake.beforeProcessing = { req ->
            if (req.method == "GET" && req.path == work + name) {
                MockResponse().setResponseCode(200).setHeader("ETag", "\"W/W/\"").setBody(target)
            } else null
        }
        sync()
        assertEquals("W/W/", row.conflictRemoteEtag)
        assertTrue(events.canRestoreRemoteVersion(row))
    }

    @Test fun equivalentSpellingsOnSeparatePagesPreserveBothResources() = scenario {
        homeReports(report(101, item(home + name, "\"plain\"", plain("Plain path")), more = true),
            report(102, item(home + aliasName, "\"alias\"", plain("Encoded path"))))
        val result = sync(force = true)
        assertTrue(result.errors.toString(), result.errors.isEmpty())
        assertEquals(2, fake.requests("REPORT").takeLast(3).count { it.path == home })
        assertEquals(setOf(home + name, home + aliasName), events.listByCalendar("home").map { it.remoteHref }.toSet())
    }

    @Test fun fullMembershipRemovesMissingLiteralWhenServerDistinguishesSpellings() = scenario {
        homeReports(report(101, item(home + name, "\"plain\"", plain("Plain path")), item(home + aliasName, "\"alias\"", plain("Encoded path"))))
        sync(force = true)
        assertEquals(2, events.listByCalendar("home").size)
        homeReports(report(102, item(home + aliasName, "\"alias\"", plain("Encoded path"))))
        sync(force = true)
        assertEquals(listOf(home + aliasName), events.listByCalendar("home").map { it.remoteHref })
    }

    @Test fun replayedLiteralDeletionDoesNotRemovePreviouslyDistinctAlias() = scenario {
        homeReports(report(101, item(home + name, "\"plain\"", plain("Plain path")), item(home + aliasName, "\"alias\"", plain("Encoded path"))))
        sync(force = true)
        homeReports(report(102, deleted(home + aliasName)))
        sync()
        assertEquals(listOf(home + name), events.listByCalendar("home").map { it.remoteHref })
        homeReports(report(103, deleted(home + aliasName)))
        sync()
        assertEquals(listOf(home + name), events.listByCalendar("home").map { it.remoteHref })
    }

    @Test fun recreationAfterLiteralRemovalDoesNotOverwritePlainSibling() = scenario {
        homeReports(report(101, item(home + name, "\"plain\"", plain("Plain path")), item(home + aliasName, "\"alias\"", plain("Encoded path"))))
        sync(force = true)
        homeReports(report(102, deleted(home + aliasName)))
        sync()
        homeReports(report(103, item(home + aliasName, "\"new-alias\"", plain("Recreated encoded path"))))
        sync()
        assertEquals(setOf("Plain path", "Recreated encoded path"), events.listByCalendar("home").map { it.summary }.toSet())
        assertEquals("Plain path", row.summary)
    }

    @Test fun canonicalSpellingMatchesAnExistingEncodedRow() = scenario(initialName = aliasName) {
        homeReports(report(101, item(home + name, "\"new\"", plain("Updated version"))))
        sync(force = true)
        val rows = events.listByCalendar("home")
        assertEquals(listOf(id), rows.map { it.id })
        assertEquals("Updated version", rows.single().summary)
    }

    @Test fun restoreKeepsAnotherSpellingWhenItRepresentsAnIndependentCleanResource() = scenario {
        forkForRestore()
        val later = plain("Independent resource").replace("20261102T", "20261103T")
        val distinct = fake.putResource(work, aliasName, later)
        sync(force = true)
        val other = events.getByHref("work", work + aliasName)!!
        assertEquals(distinct.etag, other.etag)
        assertEquals(2, events.listByCalendar("work").count { it.id != id })
        fake.deleteResource(work, aliasName)
        events.restoreRemoteVersion(id)
        assertEquals("Independent resource", events.get(other.id)?.summary)
    }

    @Test fun restoreRechecksDirtyAliasEvenWhenItStillHasTheSnapshotEtag() = scenario {
        forkForRestore()
        val occupant = events.getByHref("work", work + name)!!
        db.transaction { it.exec("UPDATE events SET remote_href = ? WHERE id = ?", work + aliasName, occupant.id) }
        var commits = 0
        db.afterCommit = {
            // 预检与还原各是一次提交：编辑落在预检之后、还原事务之前（还原事务必须在写入时复核占位行仍是预检时看到的状态）
            if (++commits == 1) {
                db.afterCommit = null
                edit(occupant.id, "New local work during restore")
            }
        }
        val error = runCatching { events.restoreRemoteVersion(id) }.exceptionOrNull()
        assertTrue(error is IllegalStateException)
        assertEquals(SyncStatus.ERROR, row.syncStatus)
        assertEquals("New local work during restore", events.get(occupant.id)?.summary)
    }

    @Test fun restoreOfChangedEtaglessBodyRequiresAnotherConfirmation() = scenario {
        forkForRestore()
        val occupant = events.getByHref("work", work + name)!!
        val original = occupant.icalendarData.replace("\r\n", "\n")
        val reordered = original.replace("DTSTAMP:20260101T000000Z\nDTSTART:20261102T090000Z", "DTSTART:20261102T090000Z\nDTSTAMP:20260101T000000Z")
        assertNotEquals(original, reordered)
        assertTrue(IcsSemantic.equal(occupant.icalendarData, reordered, uid, utc))
        // Round 30 契约：换入观测发生在「同步明确读到」的时刻（不再在读面板 / 点还原时改写快照）。
        // 用户在面板上看到的是换入之前的快照，按它点下的「还原」必须被拒绝并要求再次确认
        val seen = RemoteSnapshot.of(row)
        events.upsertFromRemote("work", uid, work + name, null, reordered, utc)
        assertTrue(runCatching { events.restoreRemoteVersion(id, seen) }.exceptionOrNull() is RestoreRejectedException)
        assertEquals(reordered, row.conflictRemoteIcs)
        assertEquals(reordered, events.get(occupant.id)?.icalendarData)
    }
}
