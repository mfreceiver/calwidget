package cn.vectory.calwidget.core.sync

import cn.vectory.calwidget.core.caldav.HrefNormalizer
import cn.vectory.calwidget.core.ical.DefaultIcsEditor
import cn.vectory.calwidget.core.ical.IcsSemantic
import cn.vectory.calwidget.core.model.Account
import cn.vectory.calwidget.core.model.Calendar
import cn.vectory.calwidget.core.model.OutboxOpKind
import cn.vectory.calwidget.core.model.ReminderSpec
import cn.vectory.calwidget.core.model.SyncStatus
import cn.vectory.calwidget.core.storage.AccountRepository
import cn.vectory.calwidget.core.storage.CalendarRepository
import cn.vectory.calwidget.core.storage.EventRepository
import cn.vectory.calwidget.core.storage.JdbcSqlDatabase
import cn.vectory.calwidget.core.storage.OutboxRepository
import cn.vectory.calwidget.core.storage.SchemaMigrator
import cn.vectory.calwidget.core.storage.draftOf
import java.time.ZoneId
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class Round26ExternalReviewTest {
    @get:Rule val temp = TemporaryFolder()

    private val home = "/dav/home/"
    private val work = "/dav/work/"
    private val uid = "round26-regression"
    private val name = "$uid.ics"
    private val zone = ZoneId.of("UTC")
    private val editor = DefaultIcsEditor()

    private fun ics(title: String, snooze: String? = null): String = buildList {
        addAll(
            listOf(
                "BEGIN:VCALENDAR", "VERSION:2.0", "PRODID:-//CalWidget//Round 26//ZH", "BEGIN:VEVENT",
                "UID:$uid", "DTSTAMP:20261101T080000Z", "DTSTART:20261102T090000Z",
                "DTEND:20261102T100000Z", "SUMMARY:$title", "RRULE:FREQ=DAILY;COUNT=9",
            ),
        )
        if (snooze != null) {
            addAll(
                listOf(
                    "BEGIN:VALARM", "ACTION:DISPLAY", "DESCRIPTION:Prepare", "TRIGGER:-PT20M",
                    "REPEAT:3", "DURATION:$snooze", "END:VALARM",
                ),
            )
        }
        addAll(listOf("END:VEVENT", "END:VCALENDAR", ""))
    }.joinToString("\r\n")

    private fun berlinMeeting(end: String): String =
        ics("Berlin series")
            .replace("DTSTART:20261102T090000Z", "DTSTART;TZID=Europe/Berlin:20261020T080000")
            .replace("DTEND:20261102T100000Z", end)

    /** 2026-10-25 柏林结束夏令时：`P3D` 的第三个实例比精确 72 小时多出一小时。 */
    private fun exactBerlinEnd() = berlinMeeting("DTEND;TZID=Europe/Berlin:20261023T080000")

    private fun nominalBerlinEnd() = berlinMeeting("DURATION:P3D")

    private inner class Fixture : AutoCloseable {
        val fake = FakeRadicale()
        var now = 1793433600000L
        private var ids = 0
        val db = JdbcSqlDatabase(temp.newFile().absolutePath).also { SchemaMigrator.migrate(it) }
        val calendars = CalendarRepository(db) { now }
        val outbox = OutboxRepository(db) { now }
        val events = EventRepository(db, editor, zone, { now }, { "round26-${++ids}" }, outbox)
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
            assertTrue(sync().errors.isEmpty())
            id = events.listByCalendar("home").single().id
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

        /** 步骤 2 的首个 `DELETE` 到达前把源换成 [replacement]（模拟他端在迁移期间改了源）。 */
        fun replaceSourceBeforeFirstDelete(replacement: String) {
            fake.beforeProcessing = { request ->
                if (request.method == "DELETE" && request.path == home + name && fake.resource(home, name)?.ics != replacement) {
                    fake.putResource(home, name, replacement)
                }
                null
            }
        }

        fun rejectPut(path: String, code: Int) {
            fake.beforeProcessing = { request ->
                if (request.method == "PUT" && request.path == path) MockResponse().setResponseCode(code) else null
            }
        }

        /**
         * 把行变成「备份墓碑 + 还原行」：步骤 2 首探发现源已被改 ⇒ 冲突 ⇒ 用户选择还原远端版本。
         * [unconfirmedEdit] 非空时在首探前往墓碑正文里塞一份从未上传的本地编辑，并抹掉提交记录（模拟旧版引擎留下的在盘状态）。
         */
        suspend fun parkBackup(unconfirmedEdit: String? = null): String {
            move()
            fake.beforeProcessing = { request ->
                if (request.method == "DELETE" && request.path == home + name) {
                    if (unconfirmedEdit != null) edit(unconfirmedEdit)
                    fake.putResource(home, name, ics("Peer moved back"))
                }
                null
            }
            assertEquals(1, sync().pushConflicts)
            fake.beforeProcessing = null
            val tombstoneBody = row.icalendarData
            if (unconfirmedEdit != null) {
                db.transaction { it.exec("DELETE FROM sync_put_submissions WHERE event_id = ?", id) }
            }
            events.restoreRemoteVersion(id)
            return tombstoneBody
        }

        fun legacySnapshot(message: String, ics: String, etag: String?) {
            events.markError(id, message, ics, etag)
            outbox.delete(id)
        }

        override fun close() {
            fake.shutdown()
            db.close()
        }
    }

    private fun test(initial: String = ics("Initial"), run: suspend Fixture.() -> Unit) = runBlocking {
        Fixture().use { fixture ->
            fixture.init(initial)
            fixture.run()
        }
    }

    private val customTz = "App/Seasonal"
    private val seasonalZone = listOf(
        "BEGIN:VTIMEZONE", "TZID:$customTz",
        "BEGIN:STANDARD", "DTSTART:20261025T030000", "TZOFFSETFROM:+0200", "TZOFFSETTO:+0100",
        "RRULE:FREQ=YEARLY;BYMONTH=10;BYDAY=-1SU", "END:STANDARD",
        "BEGIN:DAYLIGHT", "DTSTART:20260329T020000", "TZOFFSETFROM:+0100", "TZOFFSETTO:+0200",
        "RRULE:FREQ=YEARLY;BYMONTH=3;BYDAY=-1SU", "END:DAYLIGHT", "END:VTIMEZONE", "",
    ).joinToString("\r\n")
    private fun customSeries(end: String) = berlinMeeting(end)
        .replace("Europe/Berlin", customTz)
        .replace("BEGIN:VEVENT", seasonalZone + "BEGIN:VEVENT")

    @Test fun changingEndInCustomSeasonalZoneDoesNotDeleteSource() = test(
        customSeries("DTEND;TZID=$customTz:20261023T080000"),
    ) {
        move()
        val revisedSource = customSeries("DURATION:P3D")
        replaceSourceBeforeFirstDelete(revisedSource)
        val report = sync()
        assertEquals("Source changed the end across a VTIMEZONE transition. Report: $report", revisedSource, fake.resource(home, name)?.ics)
    }

    @Test fun embeddedObservancesAreAlsoCheckedForPrefixedBuiltinId() {
        val label = "/mozilla.org/20070129_1/Asia/Shanghai"
        val explicit = customSeries("DTEND;TZID=$customTz:20261023T080000").replace(customTz, label)
        val nominal = explicit.replace("DTEND;TZID=$label:20261023T080000", "DURATION:P3D")
        assertFalse(IcsSemantic.equal(explicit, nominal, uid, zone))
    }

    @Test fun rdatesBeforeDtstartCanCrossTheLastHistoricalTransition() {
        val explicit = ics("Last DST in Brazil")
            .replace("DTSTART:20261102T090000Z", "DTSTART;TZID=America/Sao_Paulo:20200101T090000")
            .replace("DTEND:20261102T100000Z", "DTEND;TZID=America/Sao_Paulo:20200102T090000")
            .replace("RRULE:FREQ=DAILY;COUNT=9", "RDATE;TZID=America/Sao_Paulo:20190216T090000,20200104T090000\r\nRDATE;TZID=America/Sao_Paulo:20200105T090000")
        assertFalse(IcsSemantic.equal(explicit, explicit.replace("DTEND;TZID=America/Sao_Paulo:20200102T090000", "DURATION:P1D"), uid, zone))
    }

    @Test fun boundedInstancesAndExactHoursCanBeEquivalentInDstZones() {
        val explicit = berlinMeeting("DTEND;TZID=Europe/Berlin:20261020T090000")
        val nominal = explicit.replace("DTEND;TZID=Europe/Berlin:20261020T090000", "DURATION:PT1H")
        for (rule in listOf("FREQ=DAILY;COUNT=2", "FREQ=DAILY;UNTIL=20261021T060000Z")) {
            val (a, b) = listOf(explicit, nominal).map { it.replace("FREQ=DAILY;COUNT=9", rule) }
            assertTrue(rule, IcsSemantic.equal(a, b, uid, zone))
        }
    }

    @Test fun recurringAllDayEventsAcrossDstKeepCalendarDayLength() {
        val explicit = berlinMeeting("DTEND;VALUE=DATE:20261026")
            .replace("DTSTART;TZID=Europe/Berlin:20261020T080000", "DTSTART;VALUE=DATE:20261024")
            .replace("RRULE:FREQ=DAILY;COUNT=9", "RRULE:FREQ=DAILY;COUNT=9\r\nRDATE;VALUE=DATE:20261001,20261030")
        assertTrue(IcsSemantic.equal(explicit, explicit.replace("DTEND;VALUE=DATE:20261026", "DURATION:P2D"), uid, ZoneId.of("Europe/Berlin")))
    }

    @Test fun singleFloatingCalendarDayIsNotAnExactTwentyFourHoursInAnotherZone() {
        val explicit = berlinMeeting("DTEND:20261025T080000")
            .replace("DTSTART;TZID=Europe/Berlin:20261020T080000", "DTSTART:20261024T080000")
            .replace("RRULE:FREQ=DAILY;COUNT=9\r\n", "")
        val exact = explicit.replace("DTEND:20261025T080000", "DURATION:PT24H")
        assertFalse(IcsSemantic.equal(explicit, exact, uid, zone))
    }

    @Test fun backupSubmissionSurvivesRestoreWithEditDuringCleanup() = test {
        var expected: String? = null
        move()
        fake.beforeProcessing = { request ->
            if (request.method == "DELETE" && request.path == home + name && expected == null) {
                expected = fake.resource(work, name)!!.ics
                edit("Never uploaded during cleanup")
                fake.putResource(home, name, ics("Peer in source"))
            }
            null
        }
        sync()
        assertEquals(SyncStatus.ERROR, row.syncStatus)
        assertNotEquals(expected, row.icalendarData)
        events.restoreRemoteVersion(id)
        val tombstone = events.getByHref("work", work + name)!!
        val submitted = outbox.putSubmission(tombstone.id)!!
        assertEquals(work + name, submitted.href)
        assertEquals(expected, submitted.ics)
        assertEquals(expected, tombstone.icalendarData)
    }

    @Test fun rehomeCannotUseUnuploadedDuringPutRevisionToDeleteChangedBackup() = test {
        parkBackup(unconfirmedEdit = "Legacy unconfirmed body")
        fake.deleteResource(home, name)
        val changedBackup = ics("Remote backup edit")
        fake.putResource(work, name, changedBackup)
        sync()
        assertEquals(OutboxOpKind.MOVE, entry!!.opKind)
        fake.beforeResponse = { request ->
            if (request.method == "PUT" && request.path == home + name) {
                edit("Remote backup edit")
            }
            null
        }
        sync()
        assertEquals(changedBackup, fake.resource(work, name)?.ics)
    }

    @Test fun normalRestoreGateRejectsLegacyEtaglessBackupWithoutSubmission() = test {
        val localTombstoneBody = parkBackup(unconfirmedEdit = "Legacy never uploaded")
        val tombstone = events.getByHref("work", work + name)!!
        db.transaction { tx ->
            tx.exec("UPDATE events SET etag = NULL WHERE id = ?", tombstone.id)
            tx.exec("UPDATE sync_outbox SET old_etag = NULL WHERE event_id = ?", tombstone.id)
        }
        fake.putResource(work, name, localTombstoneBody)
        sync()
        assertEquals(localTombstoneBody, fake.resource(work, name)?.ics)
    }

    @Test fun rebuildAfterBothCopiesDisappearKeepsLatestLocalEdit() = test {
        parkBackup()
        fake.deleteResource(home, name)
        fake.deleteResource(work, name)
        edit("Rebuild latest")
        sync()
        assertEquals(SyncStatus.CLEAN, row.syncStatus)
        assertTrue(fake.resource(home, name)!!.ics.contains("SUMMARY:Rebuild latest"))
        assertTrue(events.listByCalendar("work", includeDeleted = true).isEmpty())
    }

    @Test fun cleanNewerOccupantVersionSurvivesRestoreOfStaleSnapshot() = test {
        move()
        fake.deleteResource(home, name)
        val readByPush = ics("Version seen by push")
        val pulledLater = ics("Newer version seen by pull")
        fake.putResource(work, name, readByPush)
        fake.beforeResponse = { request ->
            if (request.method == "GET" && request.path == work + name) fake.putResource(work, name, pulledLater)
            null
        }
        sync(force = true)
        assertEquals(readByPush, row.conflictRemoteIcs)
        assertEquals("Newer version seen by pull", events.getByHref("work", work + name)!!.summary)
        fake.beforeResponse = null
        fake.deleteResource(work, name)
        runCatching { events.restoreRemoteVersion(id) }
        assertEquals("Newer version seen by pull", events.getByHref("work", work + name)?.summary)
    }

    @Test fun restoreRejectsExactDirtyTargetInsideTransaction() = test {
        move()
        fake.deleteResource(home, name)
        fake.putResource(work, name, ics("Target version"))
        sync(force = true)
        val occupant = events.getByHref("work", work + name)!!
        events.update(occupant.id, draftOf(occupant, editor, zone).copy(summary = "Occupant pending edit"))
        assertTrue(runCatching { events.restoreRemoteVersion(id) }.exceptionOrNull() is IllegalStateException)
        assertEquals("Occupant pending edit", events.get(occupant.id)?.summary)
        assertEquals(SyncStatus.ERROR, row.syncStatus)
    }

    @Test fun restoreDoesNotBindASecondOwnerThroughAnAlias() = test {
        move()
        fake.deleteResource(home, name)
        val target = ics("Target version")
        fake.putResource(work, name, target)
        sync()
        val oldOccupant = events.getByHref("work", work + name)!!
        val alias = work + "%72ound26-regression.ics"
        db.transaction { it.exec("UPDATE events SET remote_href = ? WHERE id = ?", alias, oldOccupant.id) }
        val occupant = events.get(oldOccupant.id)!!
        events.update(occupant.id, draftOf(occupant, editor, zone).copy(summary = "Aliased occupant pending edit"))
        assertTrue(runCatching { events.restoreRemoteVersion(id) }.exceptionOrNull() is IllegalStateException)
        assertEquals(SyncStatus.ERROR, row.syncStatus)
    }

    @Test fun absentAndWeakTargetEtagsPreventRestore() {
        for (etag in listOf(null, "W/\"weak\"")) {
            Fixture().use { fixture ->
                runBlocking {
                    fixture.init()
                    with(fixture) {
                        move()
                        fake.deleteResource(home, name)
                        val target = ics("Target version")
                        fake.putResource(work, name, target)
                        fake.beforeProcessing = { request ->
                            if (request.method == "GET" && request.path == work + name) {
                                MockResponse().setResponseCode(200).setBody(target).apply { if (etag != null) setHeader("ETag", etag) }
                            } else null
                        }
                        sync()
                        assertFalse("etag=$etag", events.canRestoreRemoteVersion(row))
                        assertTrue(runCatching { events.restoreRemoteVersion(id) }.exceptionOrNull() is IllegalStateException)
                    }
                }
            }
        }
    }

    @Test fun phaseCPullOfAliasDoesNotConflictWithUnchangedDirtyVersion() = test {
        val original = row
        edit("Keep my local changes")
        val alias = home + "%72ound26-regression.ics"
        val remote = fake.resource(home, name)!!
        val result = events.upsertFromRemote("home", uid, alias, remote.etag, remote.ics, zone)
        assertEquals(original.id, result.event.id)
        assertEquals(SyncStatus.MODIFIED_LOCAL, row.syncStatus)
        assertEquals("Keep my local changes", row.summary)
        assertEquals(OutboxOpKind.UPDATE, entry!!.opKind)
    }

    @Test fun newTagAtEquivalentTargetHrefUpdatesExistingForkWithoutDuplicatingIt() = test {
        move()
        fake.putResource(work, name, ics("Original target"))
        sync(force = true)
        val updated = fake.putResource(work, name, ics("Updated target"))
        val alias = work + "%72ound26-regression.ics"
        events.upsertFromRemote("work", uid, alias, updated.etag, updated.ics, zone)
        assertEquals(2, events.listByCalendar("work").size)
        assertEquals(SyncStatus.ERROR, row.syncStatus)
    }

    @Test fun sameClockAlarmOnlyEditIsKeptQueuedAfterOlderPutRejection() = test {
        edit("Queued edit")
        val original = row
        var changed = false
        fake.beforeProcessing = { request ->
            when {
                request.method == "PUT" && request.path == home + name -> MockResponse().setResponseCode(403)
                request.method == "GET" && request.path == home + name && !changed -> {
                    // Preserve the timestamp while changing only the alarm through the editor.
                    val draft = draftOf(row, editor, zone)
                    events.update(id, draft.copy(reminders = listOf(ReminderSpec.BeforeStart(25))))
                    changed = true
                    null
                }
                else -> null
            }
        }
        sync()
        assertTrue(changed)
        assertEquals(original.updatedAtMs, row.updatedAtMs)
        assertTrue(row.icalendarData.contains("TRIGGER:-PT25M"))
        assertEquals(SyncStatus.MODIFIED_LOCAL, row.syncStatus)
        assertEquals(OutboxOpKind.UPDATE, entry!!.opKind)
    }

    private fun detached(rid: String, start: String = "DTSTART:20261102T090000Z", calendarZone: String = "") =
        ics("Detached").replace("RRULE:FREQ=DAILY;COUNT=9", rid)
            .replace("DTSTART:20261102T090000Z", start)
            .replace("BEGIN:VEVENT", calendarZone + "BEGIN:VEVENT")

    @Test fun sameActualSlotSupportsUtcAndZonedTokensAcrossTheDateLine() {
        val first = detached("RECURRENCE-ID;TZID=Asia/Tokyo:20261102T003000")
        val second = detached("RECURRENCE-ID:20261101T153000Z")
        assertTrue(editor.sameRecurrenceSlot(first, second, uid, "20261102T003000", zone))
    }

    @Test fun sameRidInDifferentlyDefinedEmbeddedZonesDoesNotMatch() {
        val first = detached("RECURRENCE-ID;TZID=$customTz:20261102T003000", calendarZone = seasonalZone)
        val second = first.replace("TZOFFSETTO:+0100", "TZOFFSETTO:-0800")
        assertFalse(editor.sameRecurrenceSlot(first, second, uid, "20261102T003000", zone))
    }

    @Test fun isolatedFloatingRidUsesSourceSlotEvenIfItsNewStartHasAZone() {
        val rid = "RECURRENCE-ID:20261102T090000"
        val first = detached(rid, "DTSTART:20261102T090000")
        val second = detached(rid, "DTSTART;TZID=Asia/Tokyo:20261102T090000")
        assertTrue(editor.sameRecurrenceSlot(first, second, uid, "20261102T090000", zone))
    }

    @Test fun dateAndFloatingRecurrenceHaveDistinctSlots() {
        val date = detached("RECURRENCE-ID;VALUE=DATE:20261102", "DTSTART;VALUE=DATE:20261102")
        val floating = detached("RECURRENCE-ID:20261102T000000", "DTSTART:20261102T000000")
        assertTrue(editor.sameRecurrenceSlot(date, date, uid, "20261102", zone))
        assertFalse(editor.sameRecurrenceSlot(date, floating, uid, "20261102", zone))
    }

    @Test fun legacyTombstoneBodyCannotAuthorizeTakingOverAnIndependentFallbackOnRebuild() = test {
        val neverUploaded = parkBackup(unconfirmedEdit = "Legacy unconfirmed body")
        fake.deleteResource(work, name)
        fake.putResource(home, name, ics("Foreign occupant").replace("UID:$uid", "UID:foreign"))
        val fallback = "$uid-$id.ics"
        fake.putResource(home, fallback, neverUploaded)
        edit("Rebuild latest")
        sync()
        assertEquals(neverUploaded, fake.resource(home, fallback)?.ics)
    }

    @Test fun sourceAliasInReportDoesNotReimportAnInFlightCleanup() = test {
        move()
        fake.beforeProcessing = { request ->
            when {
                request.method == "DELETE" && request.path == home + name -> MockResponse().setResponseCode(503)
                request.method == "REPORT" && request.path == home -> {
                    val resource = fake.resource(home, name)!!
                    MockResponse().setResponseCode(207).setHeader("Content-Type", "application/xml").setBody(
                        """<d:multistatus xmlns:d="DAV:" xmlns:c="urn:ietf:params:xml:ns:caldav"><d:response>
                        <d:href>${home}%72ound26-regression.ics</d:href><d:propstat><d:prop>
                        <d:getetag>"${resource.etag}"</d:getetag><c:calendar-data>${resource.ics}</c:calendar-data>
                        </d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response>
                        <d:sync-token>999</d:sync-token></d:multistatus>""".trimIndent(),
                    )
                }
                else -> null
            }
        }
        sync(force = true)
        assertTrue(entry!!.isMoveCleanupOnly)
        assertEquals(work + name, row.remoteHref)
        assertTrue(events.listByCalendar("home").isEmpty())
    }

    @Test fun replacingTargetWithDifferentEmbeddedSlotDoesNotDeleteTheOnlyOriginalCopy() = test(
        detached("RECURRENCE-ID;TZID=$customTz:20261102T003000", calendarZone = seasonalZone),
    ) {
        move()
        fake.beforeProcessing = { request ->
            if (request.method == "DELETE" && request.path == home + name) MockResponse().setResponseCode(503) else null
        }
        sync()
        assertTrue(entry!!.isMoveCleanupOnly)
        val uploaded = fake.resource(work, name)!!.ics
        val another = uploaded.replace("TZOFFSETTO:+0100", "TZOFFSETTO:-0800")
        assertNotEquals(uploaded, another)
        fake.putResource(work, name, another)
        fake.beforeProcessing = null
        now += 60_000L
        sync()
        assertNotNull(fake.resource(home, name))
    }

    @Test fun genuineCurrentPut403SettlesWithoutRequeue() = test {
        edit("Queued edit")
        rejectPut(home + name, 403)
        val report = sync()
        assertEquals(1, report.pushErrors)
        assertEquals(SyncStatus.ERROR, row.syncStatus)
        assertNull(entry)
        fake.clearLog()
        now += 360_000L
        sync()
        assertTrue(fake.requests("PUT").isEmpty())
    }
}
