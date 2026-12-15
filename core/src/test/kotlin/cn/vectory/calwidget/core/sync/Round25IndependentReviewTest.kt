package cn.vectory.calwidget.core.sync

import cn.vectory.calwidget.core.caldav.HrefNormalizer
import cn.vectory.calwidget.core.ical.DefaultIcsEditor
import cn.vectory.calwidget.core.ical.IcsSemantic
import cn.vectory.calwidget.core.model.Account
import cn.vectory.calwidget.core.model.Calendar
import cn.vectory.calwidget.core.model.OutboxOpKind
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

class Round25IndependentReviewTest {
    @get:Rule val temp = TemporaryFolder()

    private val a = "/user/source/"
    private val b = "/user/target/"
    private val uid = "round25"
    private val name = "$uid.ics"
    private val zone = ZoneId.of("UTC")
    private val editor = DefaultIcsEditor()

    private fun ics(title: String, alarmInterval: String? = null): String = buildList {
        addAll(listOf(
            "BEGIN:VCALENDAR", "VERSION:2.0", "PRODID:-//Review//EN", "BEGIN:VEVENT",
            "UID:$uid", "DTSTAMP:20261001T120000Z", "DTSTART:20261002T120000Z",
            "DTEND:20261002T130000Z", "SUMMARY:$title", "RRULE:FREQ=DAILY;COUNT=12",
        ))
        if (alarmInterval != null) addAll(listOf(
            "BEGIN:VALARM", "ACTION:DISPLAY", "DESCRIPTION:Reminder", "TRIGGER:-PT15M",
            "REPEAT:2", "DURATION:$alarmInterval", "END:VALARM",
        ))
        addAll(listOf("END:VEVENT", "END:VCALENDAR", ""))
    }.joinToString("\r\n")

    private inner class Fixture : AutoCloseable {
        val fake = FakeRadicale()
        var now = 1790870400000L
        private var ids = 0
        val db = JdbcSqlDatabase(temp.newFile("review.db").absolutePath).also { SchemaMigrator.migrate(it) }
        val calendars = CalendarRepository(db) { now }
        val outbox = OutboxRepository(db) { now }
        val events = EventRepository(db, editor, zone, { now }, { "review-${++ids}" }, outbox)
        lateinit var id: String
        val row get() = checkNotNull(events.get(id))
        val entry get() = outbox.get(id)

        suspend fun init(initial: String) {
            fake.start()
            AccountRepository(db) { now }.upsert(Account(Account.SINGLE_ACCOUNT_ID, fake.baseUrl, "user", "user", null, null, now, now))
            for ((id, path) in listOf("a" to a, "b" to b)) {
                fake.addCalendar(path, id)
                calendars.upsert(Calendar(id, Account.SINGLE_ACCOUNT_ID, path, id, null, null, true, false, false, true, null, null, 0, now))
            }
            fake.putResource(a, name, initial)
            assertTrue(sync().errors.isEmpty())
            id = events.listByCalendar("a").single().id
        }

        suspend fun sync(force: Boolean = false): SyncReport = DefaultSyncEngine(
            SimpleHttpClient(fake.baseUrl), calendars, events, outbox, editor, { now }, zoneProvider = { zone },
        ).sync(CalDavCredentials(fake.baseUrl, "user", "pass"), forceFullPull = force)

        fun move() {
            now += 1000
            events.move(id, "b")
        }

        fun edit(title: String) {
            now += 1000
            events.update(id, draftOf(row, editor, zone).copy(summary = title))
        }

        suspend fun rehome(legacyNoSubmission: Boolean = false): String {
            move()
            fake.beforeProcessing = { req ->
                if (req.method == "DELETE" && req.path == a + name) {
                    if (legacyNoSubmission) edit("local body never uploaded to B")
                    fake.putResource(a, name, ics("A's newer copy"))
                }
                null
            }
            assertEquals(1, sync().pushConflicts)
            fake.beforeProcessing = null
            val bodyBeforeRestore = row.icalendarData
            if (legacyNoSubmission) {
                // Model upgraded on-disk cleanup state without any confirmed PUT body.
                db.transaction { it.exec("DELETE FROM sync_put_submissions WHERE event_id = ?", id) }
            }
            events.restoreRemoteVersion(id)
            return bodyBeforeRestore
        }

        override fun close() {
            fake.shutdown()
            db.close()
        }
    }

    private fun test(initial: String = ics("Original"), run: suspend Fixture.() -> Unit) = runBlocking {
        Fixture().use { fixture ->
            fixture.init(initial)
            fixture.run()
        }
    }

    @Test fun identicalTargetAfter403MustRemainIndependentOfFailedMove() = test {
        move()
        val exactTargetBody = row.icalendarData
        fake.putResource(b, name, exactTargetBody)
        fake.beforeProcessing = { req ->
            if (req.method == "PUT" && req.path == b + name) MockResponse().setResponseCode(403) else null
        }
        assertEquals(1, sync(force = true).pushErrors)
        assertEquals(SyncStatus.ERROR, row.syncStatus)
        assertEquals(a + name, row.remoteHref)
        assertEquals(2, events.listByCalendar("b").size)
        // 被 403 明确拒绝的提交留有记录但已标记为「不是证据」：不得据此把这份恰好相同的副本认成自己的
        assertTrue(outbox.putSubmissionRecord(id)!!.rejected)
        assertNull(outbox.putSubmission(id))
    }

    @Test fun failedMoveCanSnapshotItsBoundSourceThroughFullPull() = test {
        move()
        edit("Latest local")
        val source = fake.resource(a, name)!!
        fake.beforeProcessing = { req ->
            if (req.method == "PUT" && req.path == b + name) MockResponse().setResponseCode(403) else null
        }
        assertEquals(1, sync(force = true).pushErrors)
        assertEquals(SyncStatus.ERROR, row.syncStatus)
        assertEquals(a + name, row.remoteHref)
        assertEquals(a + name, row.conflictRemoteHref)
        assertEquals(source.ics.replace("\r\n", "\n").trimEnd(), row.conflictRemoteIcs?.replace("\r\n", "\n")?.trimEnd())
        assertTrue(events.listByCalendar("a").isEmpty())
    }

    @Test fun divergentTargetPullIsIdempotentAndPreservesSourceSnapshot() = test {
        move()
        edit("Latest local")
        val target = ics("Separate target")
        fake.putResource(b, name, target)
        assertEquals(1, sync(force = true).pushErrors)
        val fork = events.getByHref("b", b + name)!!
        assertEquals(SyncStatus.CLEAN, fork.syncStatus)
        assertEquals(a + name, row.conflictRemoteHref)
        assertEquals("Latest local", row.summary)
        assertEquals(0, sync(force = true).pulledInserted)
        assertEquals(fork.id, events.getByHref("b", b + name)!!.id)
        assertEquals(a + name, row.conflictRemoteHref)
    }

    @Test fun equivalentEscapedHrefMustNotCreateSecondCleanRowForTheFork() = test {
        move()
        edit("Latest local")
        fake.putResource(b, name, ics("Separate target"))
        sync(force = true)
        val fork = events.getByHref("b", b + name)!!
        val escaped = HrefNormalizer.canonicalize(b + "%72ound25.ics", fake.baseUrl)!!
        val pulled = events.upsertFromRemote("b", uid, escaped, fork.etag, fork.icalendarData, zone)
        assertEquals(fork.id, pulled.event.id)
        assertEquals(2, events.listByCalendar("b").size)
    }

    @Test fun pullMustNotBindUnconfirmedCreateErrorOnExactBodyMatch() = test {
        val local = events.create("a", draftOf(row, editor, zone).copy(summary = "New local"))
        val href = outbox.get(local.id)!!.targetHref!!
        fake.putResource(a, href.substringAfterLast('/'), local.icalendarData)
        fake.beforeProcessing = { req ->
            if (req.method == "PUT" && req.path == href) MockResponse().setResponseCode(403) else null
        }
        assertEquals(1, sync(force = true).pushErrors)
        val persisted = events.get(local.id)!!
        assertEquals(SyncStatus.ERROR, persisted.syncStatus)
        assertNull(persisted.remoteHref)
    }

    @Test fun missingSourceTargetSnapshotCanRestoreAtItsExactHref() = test {
        move()
        val target = ics("Remote fork")
        fake.deleteResource(a, name)
        fake.putResource(b, name, target)
        sync(force = true)
        assertEquals(b + name, row.conflictRemoteHref)
        assertEquals(target, row.conflictRemoteIcs)
        assertTrue("The saved same-slot version should be usable for restore", events.canRestoreRemoteVersion(row))
        val restored = events.restoreRemoteVersion(id)!!
        assertEquals(b + name, restored.remoteHref)
        assertEquals(1, events.listByCalendar("b").size)
        edit("After restore")
        assertEquals(OutboxOpKind.UPDATE, entry!!.opKind)
        assertEquals(b + name, entry!!.targetHref)
    }

    @Test fun missingSourceCannotOfferTargetWithSameUidButDifferentRecurrenceSlot() = test {
        move()
        val detached = ics("Unrelated slot").replace(
            "RRULE:FREQ=DAILY;COUNT=12", "RECURRENCE-ID:20261003T120000Z",
        )
        fake.deleteResource(a, name)
        fake.putResource(b, name, detached)
        sync(force = true)
        assertEquals(SyncStatus.ERROR, row.syncStatus)
        assertNull(row.conflictRemoteIcs)
        assertFalse(events.canRestoreRemoteVersion(row))
    }

    @Test fun sameRawRecurrenceIdWithOtherTzidCannotBeARestorableSource() = test(
        ics("Original detached").replace(
            "RRULE:FREQ=DAILY;COUNT=12", "RECURRENCE-ID;TZID=America/New_York:20261003T120000",
        ),
    ) {
        move()
        edit("Pending detached move")
        val ownTarget = ics("Same true recurrence slot").replace(
            "RRULE:FREQ=DAILY;COUNT=12", "RECURRENCE-ID;TZID=America/New_York:20261003T120000",
        )
        fake.putResource(b, name, ownTarget)
        val unrelatedSource = ownTarget.replace("America/New_York", "Asia/Shanghai").replace(
            "SUMMARY:Same true recurrence slot", "SUMMARY:Different recurrence slot",
        )
        fake.putResource(a, name, unrelatedSource)
        assertEquals(1, sync().pushErrors)
        assertEquals(b + name, row.conflictRemoteHref)
        assertEquals(ownTarget, row.conflictRemoteIcs)
    }

    @Test fun missingSourceCanSnapshotTargetEvenWhenTargetGetHasNoStrongEtag() = test {
        move()
        val target = ics("Remote fork")
        fake.deleteResource(a, name)
        fake.putResource(b, name, target)
        fake.beforeProcessing = { req ->
            if (req.method == "GET" && req.path == b + name) MockResponse().setResponseCode(200).setBody(target)
            else null
        }
        sync(force = true)
        assertEquals(SyncStatus.ERROR, row.syncStatus)
        assertEquals(b + name, row.conflictRemoteHref)
        assertEquals(target, row.conflictRemoteIcs)
    }

    @Test fun rejectedUpdateGetMustNotFreezeNewerSamePathEdit() = test {
        edit("Rejected earlier version")
        fake.beforeProcessing = { req ->
            when {
                req.method == "PUT" && req.path == a + name -> MockResponse().setResponseCode(403)
                req.method == "GET" && req.path == a + name -> {
                    edit("New edit while fetching snapshot")
                    null
                }
                else -> null
            }
        }
        sync()
        assertEquals("New edit while fetching snapshot", row.summary)
        assertEquals(SyncStatus.MODIFIED_LOCAL, row.syncStatus)
        assertEquals(OutboxOpKind.UPDATE, entry!!.opKind)
    }

    @Test fun phaseCPicksUpNewerSnapshotAfterPermanentRejectionGet() = test {
        edit("Keep my local edit")
        val latest = ics("Changed between GET and REPORT")
        fake.beforeProcessing = { req ->
            if (req.method == "PUT" && req.path == a + name) MockResponse().setResponseCode(403) else null
        }
        fake.beforeResponse = { req ->
            if (req.method == "GET" && req.path == a + name) fake.putResource(a, name, latest)
            null
        }
        sync(force = true)
        assertEquals(SyncStatus.ERROR, row.syncStatus)
        assertEquals("Keep my local edit", row.summary)
        assertEquals(latest.replace("\r\n", "\n").trimEnd(), row.conflictRemoteIcs?.replace("\r\n", "\n")?.trimEnd())
        assertEquals(a + name, row.conflictRemoteHref)
    }

    @Test fun boundPullMustFillUnknownSnapshotProvenanceEvenWhenTagMatches() = test {
        edit("Failed local edit")
        val source = fake.resource(a, name)!!
        // Model an outstanding error migrated from before conflict_remote_href existed.
        events.markError(id, "Legacy", source.ics, source.etag)
        outbox.delete(id)
        sync(force = true)
        assertEquals(SyncStatus.ERROR, row.syncStatus)
        assertEquals(a + name, row.conflictRemoteHref)
    }

    @Test fun repeatingAlarmIntervalCannotAuthorizeDeletingChangedSource() = test(ics("Original", "PT5M")) {
        move()
        val changed = ics("Original", "PT10M")
        fake.beforeProcessing = { req ->
            if (req.method == "DELETE" && req.path == a + name && fake.resource(a, name)?.ics != changed) {
                fake.putResource(a, name, changed)
            }
            null
        }
        sync()
        assertEquals("The source carries the only ten-minute repeating alarm", changed, fake.resource(a, name)?.ics)
    }

    private fun recurringWithExactEnd(): String = ics("Recurring")
        .replace("DTSTART:20261002T120000Z", "DTSTART;TZID=America/New_York:20261026T120000")
        .replace("DTEND:20261002T130000Z", "DTEND;TZID=America/New_York:20261027T120000")

    private fun recurringWithNominalDay(): String = recurringWithExactEnd()
        .replace("DTEND;TZID=America/New_York:20261027T120000", "DURATION:P1D")

    @Test fun nominalRecurringDayIsNotAnExact24HourEndAcrossDst() {
        assertFalse(IcsSemantic.equal(recurringWithNominalDay(), recurringWithExactEnd(), uid, zone))
    }

    @Test fun nominalRecurringDayCannotAuthorizeDeletingChangedSource() = test(recurringWithExactEnd()) {
        move()
        val changed = recurringWithNominalDay()
        fake.beforeProcessing = { req ->
            if (req.method == "DELETE" && req.path == a + name && fake.resource(a, name)?.ics != changed) {
                fake.putResource(a, name, changed)
            }
            null
        }
        sync()
        assertEquals("The updated source alone carries the nominal duration", changed, fake.resource(a, name)?.ics)
    }

    @Test fun allDayEndAndDurationWithTheSameDateRemainEquivalent() {
        val explicit = ics("All-day")
            .replace("DTSTART:20261002T120000Z", "DTSTART;VALUE=DATE:20261002")
            .replace("DTEND:20261002T130000Z", "DTEND;VALUE=DATE:20261003")
        val relative = explicit
            .replace("DTSTART;VALUE=DATE:20261002", "DTSTART:20261002")
            .replace("DTEND;VALUE=DATE:20261003", "DURATION:P1D")
        assertTrue(IcsSemantic.equal(explicit, relative, uid, zone))
    }

    @Test fun migratedBackupWithoutProvenBodyCannotAuthorizeFreshTagDeletion() = test {
        val unconfirmed = rehome(legacyNoSubmission = true)
        assertTrue(unconfirmed.contains("SUMMARY:local body never uploaded to B"))
        assertNotEquals(unconfirmed, fake.resource(b, name)!!.ics)
        fake.putResource(b, name, unconfirmed)
        edit("A separately edited local title")
        fake.deleteResource(a, name)
        sync()
        sync()
        assertEquals("B carries a remotely changed body never uploaded by this client", unconfirmed, fake.resource(b, name)?.ics)
    }

    @Test fun updateMissingSourceWith503BackupDoesNotWriteOrDeleteAReplacement() = test {
        rehome()
        edit("Pending local UPDATE")
        fake.deleteResource(a, name)
        fake.beforeProcessing = { req ->
            if (req.method == "GET" && req.path == b + name) MockResponse().setResponseCode(503) else null
        }
        fake.clearLog()
        val result = sync()
        assertTrue(result.pushRetrying > 0)
        assertEquals(OutboxOpKind.UPDATE, entry!!.opKind)
        val tombstone = events.listByCalendar("b", includeDeleted = true).single()
        assertTrue(outbox.get(tombstone.id)!!.nextAttemptAtMs!! > now)
        assertTrue(fake.requests("DELETE").isEmpty())
        assertNotNull(fake.resource(b, name))
    }

    @Test fun updateRecoveryPreservesChangedBackupWithConfirmedOldBody() = test {
        rehome()
        val changed = ics("A peer edited B")
        fake.putResource(b, name, changed)
        edit("A separately edited local title")
        fake.deleteResource(a, name)
        sync()
        assertEquals(OutboxOpKind.MOVE, entry!!.opKind)
        sync()
        assertEquals(changed, fake.resource(b, name)?.ics)
        assertEquals(b + name, row.conflictRemoteHref)
        assertEquals(SyncStatus.ERROR, row.syncStatus)
    }

    @Test fun direct404FromConditionalUpdateMustAlsoVerifyBackup() = test {
        rehome()
        edit("Pending local UPDATE")
        fake.deleteResource(a, name)
        fake.beforeProcessing = { req ->
            if (req.method == "PUT" && req.path == a + name) MockResponse().setResponseCode(404) else null
        }
        fake.clearLog()
        sync()
        val probes = fake.requests("GET").map { it.path }
        assertEquals("UPDATE is scheduled ahead of the backup tombstone", b + name, probes.firstOrNull())
        assertEquals(OutboxOpKind.MOVE, entry!!.opKind)
    }
}
