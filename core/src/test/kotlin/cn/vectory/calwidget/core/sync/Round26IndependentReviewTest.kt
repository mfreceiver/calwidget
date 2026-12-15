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

/**
 * Round 26 回归：整份比较的授权口径（子组件 `DURATION` 原值、跨夏令时的周期时长）、未上传正文不得充当删除凭据、
 * 阶段 C 对出错行的认领 / 快照 / 来源补齐、失源快照的还原入口、槽位身份按解析后的实际实例比较。
 */
class Round26IndependentReviewTest {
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
        val db = JdbcSqlDatabase(temp.newFile("round26.db").absolutePath).also { SchemaMigrator.migrate(it) }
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

    // ---- P1：删除授权的整份比较口径 ----

    @Test fun changedSubComponentDurationCannotAuthorizeDeletingTheSource() = test(ics("Initial", "PT5M")) {
        val resnoozed = ics("Initial", "PT30M")
        move()
        replaceSourceBeforeFirstDelete(resnoozed)
        sync()
        assertEquals("The source alone carries the thirty-minute repeating alarm", resnoozed, fake.resource(home, name)?.ics)
    }

    @Test fun subComponentDurationIsComparedVerbatim() {
        assertFalse(IcsSemantic.equal(ics("Initial", "PT5M"), ics("Initial", "PT30M"), uid, zone))
        assertTrue(IcsSemantic.equal(ics("Initial", "PT5M"), ics("Initial", "PT5M"), uid, zone))
    }

    @Test fun nominalDurationOfARecurringEventIsNotAnExactEndAcrossDstChange() {
        assertFalse(IcsSemantic.equal(nominalBerlinEnd(), exactBerlinEnd(), uid, zone))
    }

    @Test fun changedRecurringEndExpressionCannotAuthorizeDeletingTheSource() = test(exactBerlinEnd()) {
        val nominal = nominalBerlinEnd()
        move()
        replaceSourceBeforeFirstDelete(nominal)
        sync()
        assertEquals("The source alone carries the nominal three-day duration", nominal, fake.resource(home, name)?.ics)
    }

    @Test fun endAndDurationStayEquivalentWhereEveryOccurrenceProvablyMatches() {
        // 非周期事件：`DURATION` 恒等于精确结束时刻
        val single = ics("Single").replace("RRULE:FREQ=DAILY;COUNT=9\r\n", "")
        assertTrue(IcsSemantic.equal(single, single.replace("DTEND:20261102T100000Z", "DURATION:PT1H"), uid, zone))
        // 全天事件：日历日结束与名义天数一致
        val allDayExplicit = single.replace("DTSTART:20261102T090000Z", "DTSTART;VALUE=DATE:20261102")
            .replace("DURATION:PT1H", "DTEND;VALUE=DATE:20261104")
        val allDayNominal = allDayExplicit.replace("DTEND;VALUE=DATE:20261104", "DURATION:P2D")
        assertTrue(IcsSemantic.equal(allDayExplicit, allDayNominal, uid, zone))
        // 固定偏移时区没有夏令时：周期事件的名义天数恒等于精确结束
        val fixedExplicit = ics("Fixed offset").replace("DTSTART:20261102T090000Z", "DTSTART;TZID=Asia/Shanghai:20261102T090000")
            .replace("DTEND:20261102T100000Z", "DTEND;TZID=Asia/Shanghai:20261103T090000")
        assertTrue(IcsSemantic.equal(fixedExplicit, fixedExplicit.replace("DTEND;TZID=Asia/Shanghai:20261103T090000", "DURATION:P1D"), uid, zone))
    }

    @Test fun tombstoneBodyWithoutConfirmedUploadCannotAuthorizeDeletingTheBackup() = test {
        val neverUploaded = parkBackup(unconfirmedEdit = "Never uploaded to the backup")
        assertTrue(neverUploaded.contains("SUMMARY:Never uploaded to the backup"))
        assertNotEquals(neverUploaded, fake.resource(work, name)!!.ics)
        // 他端恰好把备份改成了同一份正文
        fake.putResource(work, name, neverUploaded)
        edit("Edited again after restore")
        fake.deleteResource(home, name)
        sync()
        sync()
        assertEquals("The backup carries a body this client never confirmed", neverUploaded, fake.resource(work, name)?.ics)
    }

    // ---- P2：阶段 C 对出错行的认领、快照与来源 ----

    @Test fun identicalTargetResourceIsNotClaimedByTheFailedMove() = test {
        move()
        val submittedBody = row.icalendarData
        fake.putResource(work, name, submittedBody)
        rejectPut(work + name, 403)
        assertEquals(1, sync(force = true).pushErrors)
        assertEquals(SyncStatus.ERROR, row.syncStatus)
        assertEquals(home + name, row.remoteHref)
        assertEquals("The identical copy on the target path becomes its own row", 2, events.listByCalendar("work").size)
        // 被 403 明确拒绝的提交留有记录但已标记为「不是证据」：不得据此把这份恰好相同的副本认成自己的
        assertTrue(outbox.putSubmissionRecord(id)!!.rejected)
        assertNull(outbox.putSubmission(id))
    }

    @Test fun unconfirmedCreateErrorIsNotBoundByAnIdenticalResource() = test {
        val local = events.create("home", draftOf(row, editor, zone).copy(summary = "Local only"))
        val target = outbox.get(local.id)!!.targetHref!!
        fake.putResource(home, target.substringAfterLast('/'), local.icalendarData)
        rejectPut(target, 403)
        assertEquals(1, sync(force = true).pushErrors)
        val stored = events.get(local.id)!!
        assertEquals(SyncStatus.ERROR, stored.syncStatus)
        assertNull(stored.remoteHref)
    }

    @Test fun failedMoveSnapshotsItsBoundSourceOnFullPull() = test {
        move()
        edit("Latest local")
        val source = fake.resource(home, name)!!
        rejectPut(work + name, 403)
        assertEquals(1, sync(force = true).pushErrors)
        assertEquals(SyncStatus.ERROR, row.syncStatus)
        assertEquals(home + name, row.remoteHref)
        assertEquals(home + name, row.conflictRemoteHref)
        assertEquals(source.ics.replace("\r\n", "\n").trimEnd(), row.conflictRemoteIcs?.replace("\r\n", "\n")?.trimEnd())
        assertTrue(events.listByCalendar("home").isEmpty())
    }

    @Test fun divergentTargetPullIsIdempotentAndKeepsTheSourceSnapshot() = test {
        move()
        edit("Latest local")
        fake.putResource(work, name, ics("Independent target copy"))
        assertEquals(1, sync(force = true).pushErrors)
        val fork = events.getByHref("work", work + name)!!
        assertEquals(SyncStatus.CLEAN, fork.syncStatus)
        assertEquals(home + name, row.conflictRemoteHref)
        assertEquals("Latest local", row.summary)
        assertEquals(0, sync(force = true).pulledInserted)
        assertEquals(fork.id, events.getByHref("work", work + name)!!.id)
        assertEquals(home + name, row.conflictRemoteHref)
    }

    @Test fun equivalentPercentEncodedHrefLandsOnTheExistingForkRow() = test {
        move()
        edit("Latest local")
        fake.putResource(work, name, ics("Independent target copy"))
        sync(force = true)
        val fork = events.getByHref("work", work + name)!!
        val spelled = HrefNormalizer.canonicalize(work + "%72ound26-regression.ics", fake.baseUrl)!!
        val pulled = events.upsertFromRemote("work", uid, spelled, fork.etag, fork.icalendarData, zone)
        assertEquals(fork.id, pulled.event.id)
        assertEquals(2, events.listByCalendar("work").size)
    }

    @Test fun snapshotWithoutKnownProvenanceIsCompletedByTheBoundResource() = test {
        edit("Rejected edit")
        val source = fake.resource(home, name)!!
        legacySnapshot("Legacy error without provenance", source.ics, source.etag)
        sync(force = true)
        assertEquals(SyncStatus.ERROR, row.syncStatus)
        assertEquals(home + name, row.conflictRemoteHref)
    }

    @Test fun snapshotLeftWithoutAnEtagIsNotComparedByStaleEtag() = test {
        edit("Rejected edit")
        val source = fake.resource(home, name)!!
        legacySnapshot("Legacy error", source.ics, source.etag)
        db.transaction { it.exec("UPDATE events SET conflict_remote_etag = NULL WHERE id = ?", id) }
        sync(force = true)
        assertEquals(SyncStatus.ERROR, row.syncStatus)
        assertEquals(home + name, row.conflictRemoteHref)
        assertEquals("A snapshot reached without an ETag stays without one", source.etag, row.conflictRemoteEtag)
    }

    @Test fun phaseCPicksUpANewerSnapshotAfterTheRejectedGet() = test {
        edit("Keep this edit")
        val newer = ics("Written between GET and REPORT")
        rejectPut(home + name, 403)
        fake.beforeResponse = { request ->
            if (request.method == "GET" && request.path == home + name) fake.putResource(home, name, newer)
            null
        }
        sync(force = true)
        assertEquals(SyncStatus.ERROR, row.syncStatus)
        assertEquals("Keep this edit", row.summary)
        assertEquals(newer.replace("\r\n", "\n").trimEnd(), row.conflictRemoteIcs?.replace("\r\n", "\n")?.trimEnd())
        assertEquals(home + name, row.conflictRemoteHref)
    }

    // ---- P2：失源后的目标快照与还原 ----

    @Test fun targetSnapshotOfAMissingSourceRestoresAtItsOwnHref() = test {
        move()
        val target = ics("Only remaining copy")
        fake.deleteResource(home, name)
        fake.putResource(work, name, target)
        sync(force = true)
        assertEquals(work + name, row.conflictRemoteHref)
        assertEquals(target, row.conflictRemoteIcs)
        assertTrue(events.canRestoreRemoteVersion(row))
        val restored = events.restoreRemoteVersion(id)!!
        assertEquals(work + name, restored.remoteHref)
        assertEquals(1, events.listByCalendar("work").size)
        edit("Edited after restore")
        assertEquals(OutboxOpKind.UPDATE, entry!!.opKind)
        assertEquals(work + name, entry!!.targetHref)
    }

    @Test fun targetSnapshotWithoutStrongEtagIsStillRecorded() = test {
        move()
        val target = ics("Only remaining copy")
        fake.deleteResource(home, name)
        fake.putResource(work, name, target)
        fake.beforeProcessing = { request ->
            if (request.method == "GET" && request.path == work + name) MockResponse().setResponseCode(200).setBody(target) else null
        }
        sync(force = true)
        assertEquals(SyncStatus.ERROR, row.syncStatus)
        assertEquals(work + name, row.conflictRemoteHref)
        assertEquals(target, row.conflictRemoteIcs)
    }

    @Test fun targetWithAnotherRecurrenceSlotIsNotOfferedAsSnapshot() = test {
        move()
        val otherInstance = ics("Another instance").replace("RRULE:FREQ=DAILY;COUNT=9", "RECURRENCE-ID:20261103T090000Z")
        fake.deleteResource(home, name)
        fake.putResource(work, name, otherInstance)
        sync(force = true)
        assertEquals(SyncStatus.ERROR, row.syncStatus)
        assertNull(row.conflictRemoteIcs)
        assertFalse(events.canRestoreRemoteVersion(row))
    }

    @Test fun sourceWithTheSameRecurrenceIdTextInAnotherZoneIsNotTheSameInstance() = test(
        ics("Detached original").replace("RRULE:FREQ=DAILY;COUNT=9", "RECURRENCE-ID;TZID=Asia/Tokyo:20261104T090000"),
    ) {
        move()
        edit("Pending detached move")
        val sameInstance = ics("Same instance on the target")
            .replace("RRULE:FREQ=DAILY;COUNT=9", "RECURRENCE-ID;TZID=Asia/Tokyo:20261104T090000")
        fake.putResource(work, name, sameInstance)
        val otherInstance = sameInstance.replace("Asia/Tokyo", "Asia/Kolkata")
            .replace("SUMMARY:Same instance on the target", "SUMMARY:Nine and a half hours away")
        fake.putResource(home, name, otherInstance)
        assertEquals(1, sync().pushErrors)
        assertEquals(work + name, row.conflictRemoteHref)
        assertEquals(sameInstance, row.conflictRemoteIcs)
        assertEquals(otherInstance, fake.resource(home, name)?.ics)
    }

    // ---- P2：UPDATE 被拒 / 失源 ----

    @Test fun staleRejectionDoesNotFreezeANewerEditOnTheSamePath() = test {
        edit("First version")
        fake.beforeProcessing = { request ->
            when {
                request.method == "PUT" && request.path == home + name -> MockResponse().setResponseCode(403)
                request.method == "GET" && request.path == home + name -> {
                    edit("Second version saved while the snapshot was loading")
                    null
                }
                else -> null
            }
        }
        sync()
        assertEquals("Second version saved while the snapshot was loading", row.summary)
        assertEquals(SyncStatus.MODIFIED_LOCAL, row.syncStatus)
        assertEquals(OutboxOpKind.UPDATE, entry!!.opKind)
    }

    @Test fun directNotFoundOnConditionalUpdateVerifiesTheBackupFirst() = test {
        parkBackup()
        edit("Pending local UPDATE")
        fake.deleteResource(home, name)
        rejectPut(home + name, 404)
        fake.clearLog()
        sync()
        val probes = fake.requests("GET").map { it.path }
        assertEquals("The UPDATE comes before the backup tombstone in the queue", work + name, probes.firstOrNull())
        assertEquals(OutboxOpKind.MOVE, entry!!.opKind)
    }

    @Test fun changedBackupWithAConfirmedOldBodyIsPreservedOnUpdateRecovery() = test {
        parkBackup()
        val peerEdit = ics("Peer edited the backup")
        fake.putResource(work, name, peerEdit)
        edit("Edited again after restore")
        fake.deleteResource(home, name)
        sync()
        assertEquals(OutboxOpKind.MOVE, entry!!.opKind)
        sync()
        assertEquals(peerEdit, fake.resource(work, name)?.ics)
        assertEquals(work + name, row.conflictRemoteHref)
        assertEquals(SyncStatus.ERROR, row.syncStatus)
    }

    @Test fun unreadableBackupDuringUpdateRecoveryNeitherWritesNorDeletes() = test {
        parkBackup()
        edit("Pending local UPDATE")
        fake.deleteResource(home, name)
        fake.beforeProcessing = { request ->
            if (request.method == "GET" && request.path == work + name) MockResponse().setResponseCode(503) else null
        }
        fake.clearLog()
        val report = sync()
        assertTrue(report.pushRetrying > 0)
        assertEquals(OutboxOpKind.UPDATE, entry!!.opKind)
        val tombstone = events.listByCalendar("work", includeDeleted = true).single()
        assertTrue(outbox.get(tombstone.id)!!.nextAttemptAtMs!! > now)
        assertTrue(fake.requests("DELETE").isEmpty())
        assertNotNull(fake.resource(work, name))
    }
}
