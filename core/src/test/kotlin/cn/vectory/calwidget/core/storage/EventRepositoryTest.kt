package cn.vectory.calwidget.core.storage

import cn.vectory.calwidget.core.caldav.DefaultCalendarDiscovery
import cn.vectory.calwidget.core.caldav.DiscoveryOutcome
import cn.vectory.calwidget.core.ical.DefaultIcsEditor
import cn.vectory.calwidget.core.model.OutboxOpKind.CREATE
import cn.vectory.calwidget.core.model.OutboxOpKind.DELETE
import cn.vectory.calwidget.core.model.OutboxOpKind.MOVE
import cn.vectory.calwidget.core.model.OutboxOpKind.UPDATE
import cn.vectory.calwidget.core.model.RecurrencePreset
import cn.vectory.calwidget.core.model.ReminderSpec
import cn.vectory.calwidget.core.model.RruleEdit
import cn.vectory.calwidget.core.model.Event
import cn.vectory.calwidget.core.model.SyncStatus
import cn.vectory.calwidget.core.storage.EventRepository.RemoteUpsertResult
import cn.vectory.calwidget.core.sync.CalDavCredentials
import cn.vectory.calwidget.core.sync.DefaultSyncEngine
import cn.vectory.calwidget.core.sync.FakeRadicale
import cn.vectory.calwidget.core.sync.SimpleHttpClient
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZoneOffset

class EventRepositoryTest {

    private val t = TestDb()
    private val t0: Instant = instant("2026-01-05T02:00:00Z")

    private fun draft(summary: String, start: Instant = t0, hours: Long = 1) = timed(summary, start, hours)

    @Test
    fun sameRepositoryUsesCurrentZoneWhenReindexingFloatingResource() {
        openInMemorySchema().use { db ->
            seedSnapshotCalendars(db)
            var zone: ZoneId = ZoneOffset.UTC
            val repo = EventRepository(db, DefaultIcsEditor(), zoneProvider = { zone })
            val raw = vc(ve("floating", ":20260106T100000", "DTEND:20260106T110000"))
            val first = repo.upsertFromRemote(CAL_A, "floating", "/a/floating.ics", "1", raw).event
            assertEquals(instant("2026-01-06T10:00:00Z").toEpochMilli(), first.startEpochMs)
            assertEquals(instant("2026-01-06T11:00:00Z").toEpochMilli(), first.endEpochMs)
            zone = ZoneId.of("America/New_York")
            val updated = repo.upsertFromRemote(CAL_A, "floating", "/a/floating.ics", "2", raw).event
            assertEquals(first.id, updated.id)
            assertEquals(instant("2026-01-06T15:00:00Z").toEpochMilli(), updated.startEpochMs)
            assertEquals(instant("2026-01-06T16:00:00Z").toEpochMilli(), updated.endEpochMs)
        }
    }

    @Test
    fun syncSamplesEachZoneOnceAndWindowReconcilePreservesRdateResources() = runBlocking {
        val fake = FakeRadicale().also { it.start() }
        try {
            openInMemorySchema().use { db ->
                val path = "/user/a/"
                fake.addCalendar(path, "A")
                AccountRepository(db).upsert(account().copy(serverUrl = fake.baseUrl))
                val calendars = CalendarRepository(db)
                calendars.upsert(calendar(CAL_A, path))
                val events = EventRepository(db, DefaultIcsEditor(), systemZone = utc)
                val outbox = OutboxRepository(db)
                val now = instant("2026-01-06T00:00:00Z")
                val credentials = CalDavCredentials(fake.baseUrl, "user", "pass")
                val raw = vc(ve("float", ":20260106T100000"))
                fake.putResource(path, "float.ics", raw)
                var zone: ZoneId = utc
                val samples = mutableListOf<ZoneId>()
                val discovery = DefaultCalendarDiscovery(clientFactory = { _: CalDavCredentials -> SimpleHttpClient(fake.baseUrl) },
                    zoneProvider = { zone.also(samples::add) })
                val sync = DefaultSyncEngine(SimpleHttpClient(fake.baseUrl), calendars, events, outbox,
                    clock = now::toEpochMilli, zoneProvider = { zone.also(samples::add) })
                assertTrue(discovery.discover(fake.baseUrl, "user", "pass") is DiscoveryOutcome.Success)
                assertFalse(sync.sync(credentials).hasProblems)
                assertEquals(instant("2026-01-06T10:00:00Z").toEpochMilli(),
                    events.getByHref(CAL_A, path + "float.ics")!!.startEpochMs)
                zone = ZoneId.of("America/New_York")
                fake.putResource(path, "float.ics", raw)
                assertTrue(discovery.discover(fake.baseUrl, "user", "pass") is DiscoveryOutcome.Success)
                assertFalse(sync.sync(credentials).hasProblems)
                assertEquals(instant("2026-01-06T15:00:00Z").toEpochMilli(),
                    events.getByHref(CAL_A, path + "float.ics")!!.startEpochMs)
                assertEquals(listOf(utc, utc, zone, zone), samples)

                val retained = fake.putResource(path, "rdate.ics", vc(
                    ve("indexed", ":20260106T090000Z"),
                    ve("rdate", ":20260107T090000Z", "RD\r\n ATE:20260108T090000Z"),
                ))
                val missing = events.upsertFromRemote(CAL_A, "gone", path + "gone.ics", "old",
                    vc(ve("gone", ":20260106T130000Z"))).event
                val indexed = events.upsertFromRemote(CAL_A, "indexed", path + "rdate.ics", retained.etag, retained.ics).event
                assertTrue(indexed.hasRdate)
                fake.deleteResource(path, "float.ics")
                fake.syncCollectionStatus = 405
                fake.beforeProcessing = { request ->
                    if (request.method == "REPORT" && request.body.clone().readUtf8().contains("calendar-query")) {
                        MockResponse().setResponseCode(207).setBody("<d:multistatus xmlns:d=\"DAV:\"/>")
                    } else null
                }
                val report = sync.sync(credentials, forceFullPull = true)
                assertFalse(report.hasProblems)
                assertEquals(2, report.pulledDeleted)
                assertNull(events.get(missing.id))
                assertEquals(indexed, events.get(indexed.id))
            }
        } finally {
            fake.shutdown()
        }
    }

    // ----------------------------------------------------------------------------------------- create

    @Test
    fun createRegeneratesIcsIndexesAndEnqueuesCreateWithTargetHref() {
        val e = t.events.create(
            CAL_A, timed("周会", t0, hours = 1, reminders = listOf(ReminderSpec.BeforeStart(15)), description = "d", location = "l"),
        )
        assertEquals("id1", e.id)
        assertEquals("id2@calwidget", e.uid)
        assertEquals(SyncStatus.NEW_LOCAL, e.syncStatus)
        assertNull(e.remoteHref)
        assertNull(e.etag)
        assertEquals(t.now, e.updatedAtMs)
        assertEquals(t.now, e.createdAtMs)
        assertEquals("周会", e.summary)
        assertEquals("d", e.description)
        assertEquals("l", e.location)
        assertEquals(t0.toEpochMilli(), e.startEpochMs)
        assertEquals(t0.plusSeconds(3600).toEpochMilli(), e.endEpochMs)
        assertEquals(15, e.reminderMinutes)
        assertFalse(e.isAllDay)
        assertTrue(e.icalendarData.contains("SUMMARY:周会"))
        assertTrue(e.icalendarData.contains("TRIGGER:PT-15M"))
        assertTrue(e.icalendarData.contains("UID:id2@calwidget"))
        val o = t.outboxOf(e.id)!!
        assertEquals(CREATE, o.opKind)
        assertEquals(CAL_A, o.targetCalendarId)
        assertEquals("https://dav.example.com/cal/a/id2@calwidget.ics", o.targetHref)
        assertEquals(0, o.attemptCount)
        assertEquals(t.now, o.nextAttemptAtMs)
        assertEquals(listOf("create(id2@calwidget)"), t.ics.calls)
        assertEquals(e, t.events.get(e.id))
        assertEquals(listOf(e), t.events.listDirty())
    }

    @Test
    fun createHandlesTrailingSlashAllDayAndRefusesMissingOrReadonlyCalendar() {
        val e = t.events.create(CAL_B, allDay("全天", LocalDate.of(2026, 1, 6), days = 2, reminders = listOf(ReminderSpec.AllDayAt(0, LocalTime.of(9, 0)))))
        assertEquals("https://dav.example.com/cal/b/id2@calwidget.ics", t.outboxOf(e.id)!!.targetHref)
        assertTrue(e.isAllDay)
        assertEquals(LocalDate.of(2026, 1, 6), e.allDayStartDate)
        assertEquals(LocalDate.of(2026, 1, 8), e.allDayEndDateExcl)
        assertEquals(LocalDate.of(2026, 1, 6).atStartOfDay(ZONE).toInstant().toEpochMilli(), e.startEpochMs)
        assertEquals(LocalDate.of(2026, 1, 8).atStartOfDay(ZONE).toInstant().toEpochMilli(), e.endEpochMs)
        assertEquals(-540, e.reminderMinutes) // 当天 09:00 = DTSTART 后 9h
        try {
            t.events.create("NOPE", draft("x"))
            fail("expected IllegalArgumentException")
        } catch (e: IllegalArgumentException) {
            assertEquals("日历不存在", e.message)
        }
        try {
            t.events.create(CAL_R, draft("x"))
            fail("expected IllegalStateException")
        } catch (e: IllegalStateException) {
            assertEquals("日历为只读", e.message)
        }
        assertEquals(1, t.strings("SELECT id FROM events").size)
        assertEquals(1, t.outbox.listAll().size)
    }

    // ----------------------------------------------------------------------------------------- update

    @Test
    fun updateKeepsNewLocalAndOutboxCreateRegeneratesIcs() {
        val created = t.events.create(CAL_A, draft("a"))
        val oldIcs = created.icalendarData
        val oldOutbox = t.outboxOf(created.id)
        t.tick(1000)
        val updated = t.events.update(created.id, draft("b", t0.plusSeconds(3600), hours = 2))
        assertEquals(SyncStatus.NEW_LOCAL, updated.syncStatus)
        assertEquals(t.now, updated.updatedAtMs)
        assertNotEquals(oldIcs, updated.icalendarData)
        assertTrue(updated.icalendarData.contains("SUMMARY:b"))
        assertTrue(updated.icalendarData.contains("SEQUENCE:1"))
        assertEquals(oldIcs, t.ics.lastUpdateOldIcs)
        assertEquals(t0.plusSeconds(3600).toEpochMilli(), updated.startEpochMs)
        assertEquals(CREATE, t.outboxOf(created.id)!!.opKind)
        assertEquals(oldOutbox!!.targetHref, t.outboxOf(created.id)!!.targetHref)
        assertEquals(t.now, t.outboxOf(created.id)!!.nextAttemptAtMs) // 退避重置
        assertEquals(updated, t.events.get(created.id))
    }

    @Test
    fun updateCleanBecomesModifiedLocalWithUpdateOutboxAndResetsBackoffOnRepeat() {
        val remote = t.remoteEvent()
        assertEquals(SyncStatus.CLEAN, remote.syncStatus)
        t.tick(5000)
        val u1 = t.events.update(remote.id, draft("local edit"))
        assertEquals(SyncStatus.MODIFIED_LOCAL, u1.syncStatus)
        assertEquals(t.now, u1.updatedAtMs)
        val o1 = t.outboxOf(remote.id)!!
        assertEquals(UPDATE, o1.opKind)
        assertEquals(CAL_A, o1.targetCalendarId)
        assertEquals(remote.remoteHref, o1.targetHref)
        assertEquals(t.now, o1.nextAttemptAtMs)
        assertEquals(remote.remoteHref, u1.remoteHref)
        assertEquals("e1", u1.etag)

        t.outbox.recordFailure(remote.id, "500", 2, t.now + 60_000)
        t.tick(1000)
        val u2 = t.events.update(remote.id, draft("again"))
        assertEquals(SyncStatus.MODIFIED_LOCAL, u2.syncStatus)
        val o2 = t.outboxOf(remote.id)!!
        assertEquals(UPDATE, o2.opKind)
        assertEquals(0, o2.attemptCount)
        assertNull(o2.lastError)
        assertEquals(t.now, o2.nextAttemptAtMs)
        assertNull(u2.lastError)
    }

    @Test
    fun updateOnConflictKeepsConflictDataAndNoOutboxChange() {
        val remote = t.remoteEvent()
        t.events.update(remote.id, draft("local edit"))
        val remoteIcs = t.remoteIcs(draft("remote v2"), remote.uid)
        t.events.upsertFromRemote(CAL_A, remote.uid, remote.remoteHref!!, "e2", remoteIcs)
        val conflict = t.events.get(remote.id)!!
        assertEquals(SyncStatus.CONFLICT, conflict.syncStatus)
        val outboxBefore = t.outboxOf(remote.id)
        t.tick(1000)
        val updated = t.events.update(remote.id, draft("local edit 2"))
        assertEquals(SyncStatus.CONFLICT, updated.syncStatus)
        assertEquals("local edit 2", updated.summary)
        assertEquals(remoteIcs, updated.conflictRemoteIcs)
        assertEquals("e2", updated.conflictRemoteEtag)
        assertEquals(outboxBefore, t.outboxOf(remote.id))
    }

    @Test
    fun updateOnMissingOrDeletedThrowsAndReadonlyCalendarRefused() {
        try {
            t.events.update("missing", draft("x"))
            fail("expected IllegalArgumentException")
        } catch (e: IllegalArgumentException) {
            assertEquals("事件不存在", e.message)
        }
        val remote = t.remoteEvent()
        t.events.delete(remote.id)
        try {
            t.events.update(remote.id, draft("x"))
            fail("expected IllegalStateException")
        } catch (e: IllegalStateException) {
            assertTrue(e.message!!.contains("已删除"))
        }
        val ro = t.remoteEvent(calendarId = CAL_R, uid = "ro", href = "R/ro.ics", etag = "r1")
        try {
            t.events.update(ro.id, draft("x"))
            fail("expected IllegalStateException")
        } catch (e: IllegalStateException) {
            assertEquals("日历为只读", e.message)
        }
    }

    // ----------------------------------------------------------------------------------------- delete

    @Test
    fun deleteNeverUploadedPurgesRowAndOutbox() {
        val created = t.events.create(CAL_A, draft("tmp"))
        assertEquals(CREATE, t.opOf(created.id))
        t.events.delete(created.id)
        assertNull(t.events.get(created.id))
        assertNull(t.outboxOf(created.id))
        assertTrue(t.strings("SELECT id FROM events").isEmpty())
    }

    @Test
    fun deleteUploadedMarksDeletedLocalWithDeleteOutboxAndIsIdempotent() {
        val remote = t.remoteEvent()
        t.tick(1000)
        t.events.delete(remote.id)
        val d = t.events.get(remote.id)!!
        assertEquals(SyncStatus.DELETED_LOCAL, d.syncStatus)
        assertEquals(t.now, d.deletedAtMs)
        assertEquals(t.now, d.updatedAtMs)
        assertEquals(remote.icalendarData, d.icalendarData)
        val o = t.outboxOf(remote.id)!!
        assertEquals(DELETE, o.opKind)
        assertEquals(CAL_A, o.targetCalendarId)
        assertNull(o.targetHref)
        assertEquals(remote.remoteHref, o.oldRemoteHref)
        assertEquals("e1", o.oldEtag)
        assertEquals(listOf(d), t.events.listDirty())
        t.tick(1000)
        t.events.delete(remote.id) // 第二次删除：无变化
        assertEquals(d, t.events.get(remote.id))
        assertTrue(t.events.listByCalendar(CAL_A).isEmpty())
        assertEquals(listOf(d), t.events.listByCalendar(CAL_A, includeDeleted = true))
    }

    @Test
    fun deleteAfterLocalUpdateConvertsUpdateToDelete() {
        val remote = t.remoteEvent()
        t.events.update(remote.id, draft("edited"))
        assertEquals(UPDATE, t.opOf(remote.id))
        t.events.delete(remote.id)
        val o = t.outboxOf(remote.id)!!
        assertEquals(DELETE, o.opKind)
        assertEquals(remote.remoteHref, o.oldRemoteHref)
        assertEquals("e1", o.oldEtag)
        assertEquals(SyncStatus.DELETED_LOCAL, t.events.get(remote.id)!!.syncStatus)
    }

    // ----------------------------------------------------------------------------------------- move

    @Test
    fun moveSwitchesCalendarImmediatelyAndEnqueuesMoveThenBackDegradesToUpdate() {
        val remote = t.remoteEvent(draft = timed("每周", t0, recurrence = RruleEdit.Preset(RecurrencePreset(RecurrencePreset.Freq.WEEKLY, byDay = listOf(DayOfWeek.MONDAY)))))
        val moved = t.events.move(remote.id, CAL_B)
        assertEquals(CAL_B, moved.calendarId)
        assertEquals(remote.remoteHref, moved.remoteHref)
        assertEquals("e1", moved.etag)
        assertEquals(SyncStatus.MODIFIED_LOCAL, moved.syncStatus)
        assertEquals("每周", moved.summary)
        assertTrue(moved.rrule!!.startsWith("FREQ=WEEKLY"))
        assertTrue(moved.icalendarData.contains("RRULE:FREQ=WEEKLY"))
        assertTrue(t.ics.calls.last().startsWith("update("))
        val o = t.outboxOf(remote.id)!!
        assertEquals(MOVE, o.opKind)
        assertEquals(CAL_B, o.targetCalendarId)
        assertEquals("https://dav.example.com/cal/b/remote-1.ics", o.targetHref)
        assertEquals(CAL_A, o.oldCalendarId)
        assertEquals(remote.remoteHref, o.oldRemoteHref)
        assertEquals("e1", o.oldEtag)
        assertEquals(listOf(moved), t.events.listByCalendar(CAL_B))

        t.tick(1000)
        val back = t.events.move(remote.id, CAL_A)
        assertEquals(CAL_A, back.calendarId)
        assertEquals(remote.remoteHref, back.remoteHref)
        assertEquals("e1", back.etag)
        val o2 = t.outboxOf(remote.id)!!
        assertEquals(UPDATE, o2.opKind)
        assertEquals(CAL_A, o2.targetCalendarId)
        assertEquals(remote.remoteHref, o2.targetHref)
        assertNull(o2.oldCalendarId)
        assertNull(o2.oldRemoteHref)
        assertNull(o2.oldEtag)
    }

    @Test
    fun moveNewLocalKeepsCreateWithNewTargetAndRefusesReadonlyTarget() {
        val created = t.events.create(CAL_A, draft("new"))
        val moved = t.events.move(created.id, CAL_B)
        assertEquals(CAL_B, moved.calendarId)
        assertEquals(SyncStatus.NEW_LOCAL, moved.syncStatus)
        val o = t.outboxOf(created.id)!!
        assertEquals(CREATE, o.opKind)
        assertEquals(CAL_B, o.targetCalendarId)
        assertEquals("https://dav.example.com/cal/b/id2@calwidget.ics", o.targetHref)
        try {
            t.events.move(created.id, CAL_R)
            fail("expected IllegalStateException")
        } catch (e: IllegalStateException) {
            assertEquals("日历为只读", e.message)
        }
        try {
            t.events.move(created.id, "NOPE")
            fail("expected IllegalArgumentException")
        } catch (e: IllegalArgumentException) {
            assertEquals("日历不存在", e.message)
        }
    }

    // ----------------------------------------------------------------------------------------- conflicts

    private fun makeConflict(): Pair<Event, String> {
        val remote = t.remoteEvent()
        t.events.update(remote.id, draft("local edit"))
        val remoteIcs = t.remoteIcs(draft("remote wins"), remote.uid)
        val res = t.events.upsertFromRemote(CAL_A, remote.uid, remote.remoteHref!!, "e2", remoteIcs)
        assertTrue(res is RemoteUpsertResult.MarkedConflict)
        return t.events.get(remote.id)!! to remoteIcs
    }

    @Test
    fun restoreRemoteVersionReplacesIcsAndClearsOutbox() {
        val (conflict, remoteIcs) = makeConflict()
        assertEquals(SyncStatus.CONFLICT, conflict.syncStatus)
        assertEquals(remoteIcs, conflict.conflictRemoteIcs)
        assertEquals("e2", conflict.conflictRemoteEtag)
        assertEquals("local edit", conflict.summary)
        assertEquals(UPDATE, t.opOf(conflict.id))
        t.tick(1000)
        val restored = t.events.restoreRemoteVersion(conflict.id)!!
        assertEquals(SyncStatus.CLEAN, restored.syncStatus)
        assertEquals("remote wins", restored.summary)
        assertEquals(remoteIcs, restored.icalendarData)
        assertNull(restored.conflictRemoteIcs)
        assertNull(restored.conflictRemoteEtag)
        assertNull(t.outboxOf(conflict.id))
        assertEquals("e2", restored.etag) // 恢复的原文与 ETag 必须来自同一个远端版本。
        assertEquals(t.now, restored.updatedAtMs)
        assertTrue(t.events.listDirty().isEmpty())
    }

    @Test
    fun restoreRemoteVersionWhenRemoteDeletedPhysicallyDeletes() {
        val remote = t.remoteEvent()
        t.events.update(remote.id, draft("local edit"))
        assertTrue(t.events.markDeletedRemote(CAL_A, remote.remoteHref!!, remote.uid))
        val c = t.events.get(remote.id)!!
        assertEquals(SyncStatus.CONFLICT, c.syncStatus)
        assertTrue(c.conflictRemoteDeleted)
        assertEquals("local edit", c.summary)
        assertEquals(UPDATE, t.opOf(remote.id)) // outbox 保留，由引擎决定
        assertNull(t.events.restoreRemoteVersion(remote.id))
        assertNull(t.events.get(remote.id))
        assertNull(t.outboxOf(remote.id))
    }

    @Test
    fun restoreRemoteVersionRequiresConflictOrErrorWithRemoteData() {
        val remote = t.remoteEvent()
        try {
            t.events.restoreRemoteVersion(remote.id)
            fail("expected IllegalStateException")
        } catch (e: IllegalStateException) {
            assertTrue(e.message!!.contains("冲突或错误"))
        }
    }

    @Test
    fun markErrorOnCleanThrowsAndErrorWithoutRemoteDataCannotRestore() {
        val remote = t.remoteEvent(uid = "ce2", href = "A/ce2.ics", etag = "1", draft = draft("ce2"))
        try {
            t.events.markError(remote.id, "x")
            fail("expected IllegalStateException")
        } catch (e: IllegalStateException) {
            assertTrue(e.message!!.contains("CLEAN"))
        }
        t.events.update(remote.id, draft("edited"))
        t.events.markError(remote.id, "403")
        try {
            t.events.restoreRemoteVersion(remote.id)
            fail("expected IllegalStateException")
        } catch (e: IllegalStateException) {
            assertEquals("没有可还原的远端版本", e.message)
        }
    }

    @Test
    fun resolveConflictKeepLocalUsesRemoteEtagAndEnqueuesUpdate() {
        val (conflict, _) = makeConflict()
        t.tick(1000)
        val kept = t.events.resolveConflictKeepLocal(conflict.id)
        assertEquals(SyncStatus.MODIFIED_LOCAL, kept.syncStatus)
        assertEquals("e2", kept.etag)
        assertEquals(conflict.remoteHref, kept.remoteHref)
        assertEquals("local edit", kept.summary)
        assertNull(kept.conflictRemoteIcs)
        assertNull(kept.conflictRemoteEtag)
        assertFalse(kept.conflictRemoteDeleted)
        val o = t.outboxOf(conflict.id)!!
        assertEquals(UPDATE, o.opKind)
        assertEquals(conflict.remoteHref, o.targetHref)
        assertEquals(t.now, o.nextAttemptAtMs)
    }

    @Test
    fun resolveConflictKeepLocalWhenRemoteDeletedRecreatesAsNewLocal() {
        val remote = t.remoteEvent()
        t.events.update(remote.id, draft("local edit"))
        t.events.markDeletedRemote(CAL_A, remote.remoteHref!!, remote.uid)
        val kept = t.events.resolveConflictKeepLocal(remote.id)
        assertEquals(SyncStatus.NEW_LOCAL, kept.syncStatus)
        assertNull(kept.remoteHref)
        assertNull(kept.etag)
        assertEquals("local edit", kept.summary)
        assertFalse(kept.conflictRemoteDeleted)
        val o = t.outboxOf(remote.id)!!
        assertEquals(CREATE, o.opKind)
        assertEquals(CAL_A, o.targetCalendarId)
        assertEquals("https://dav.example.com/cal/a/remote-1.ics", o.targetHref)
    }

    @Test
    fun resolveConflictTakeRemoteDropsOutboxAndHandlesRemoteDeleted() {
        val (conflict, remoteIcs) = makeConflict()
        val taken = t.events.resolveConflictTakeRemote(conflict.id)!!
        assertEquals(SyncStatus.CLEAN, taken.syncStatus)
        assertEquals(remoteIcs, taken.icalendarData)
        assertNull(t.outboxOf(conflict.id))

        val remote = t.remoteEvent(uid = "remote-2", href = "A/remote-2.ics", etag = "x", draft = draft("second"))
        t.events.update(remote.id, draft("edited"))
        t.events.markDeletedRemote(CAL_A, remote.remoteHref!!, remote.uid)
        assertNull(t.events.resolveConflictTakeRemote(remote.id))
        assertNull(t.events.get(remote.id))
        assertNull(t.outboxOf(remote.id))
    }

    @Test
    fun resolveConflictSaveAsCopyCreatesNewEventAndRestoresOriginal() {
        val (conflict, remoteIcs) = makeConflict()
        val copy = t.events.resolveConflictSaveAsCopy(conflict.id)
        assertNotEquals(conflict.id, copy.id)
        assertNotEquals(conflict.uid, copy.uid)
        assertTrue(copy.uid.endsWith("@calwidget"))
        assertEquals(CAL_A, copy.calendarId)
        assertEquals(SyncStatus.NEW_LOCAL, copy.syncStatus)
        assertEquals("local edit", copy.summary)
        assertNull(copy.remoteHref)
        val o = t.outboxOf(copy.id)!!
        assertEquals(CREATE, o.opKind)
        assertEquals("https://dav.example.com/cal/a/${copy.uid}.ics", o.targetHref)
        val original = t.events.get(conflict.id)!!
        assertEquals(SyncStatus.CLEAN, original.syncStatus)
        assertEquals(remoteIcs, original.icalendarData)
        assertNull(t.outboxOf(conflict.id))
        assertEquals(2, t.events.listByCalendar(CAL_A).size)
    }

    @Test
    fun resolveConflictSaveAsCopyWhenRemoteDeletedPurgesOriginal() {
        val remote = t.remoteEvent(uid = "remote-2", href = "A/remote-2.ics", etag = "x", draft = draft("second"))
        t.events.update(remote.id, draft("edited"))
        t.events.markDeletedRemote(CAL_A, remote.remoteHref!!, remote.uid)
        val copy = t.events.resolveConflictSaveAsCopy(remote.id)
        assertEquals("edited", copy.summary)
        assertEquals(SyncStatus.NEW_LOCAL, copy.syncStatus)
        assertNull(t.events.get(remote.id))
        assertEquals(listOf(copy), t.events.listByCalendar(CAL_A, includeDeleted = true))
    }

    // ----------------------------------------------------------------------------------------- upsertFromRemote

    @Test
    fun upsertFromRemoteProtectionMatrix() {
        // Inserted
        val inserted = t.events.upsertFromRemote(CAL_A, "u-new", "A/u-new.ics", "e1", t.remoteIcs(draft("new remote"), "u-new"))
        assertTrue(inserted is RemoteUpsertResult.Inserted)
        assertEquals(SyncStatus.CLEAN, inserted.event.syncStatus)
        assertEquals("A/u-new.ics", inserted.event.remoteHref)
        assertEquals("e1", inserted.event.etag)
        assertEquals("new remote", inserted.event.summary)

        // Unchanged (etag 相同)
        val same = t.events.upsertFromRemote(CAL_A, "u-new", "A/u-new.ics", "e1", t.remoteIcs(draft("ignored"), "u-new"))
        assertTrue(same is RemoteUpsertResult.Unchanged)
        assertEquals("new remote", same.event.summary)

        // UpdatedClean (etag 变化)
        t.tick(1000)
        val updated = t.events.upsertFromRemote(CAL_A, "u-new", "A/u-new.ics", "e2", t.remoteIcs(draft("new remote v2"), "u-new"))
        assertTrue(updated is RemoteUpsertResult.UpdatedClean)
        assertEquals(SyncStatus.CLEAN, updated.event.syncStatus)
        assertEquals("new remote v2", updated.event.summary)
        assertEquals("e2", updated.event.etag)
        assertEquals(t.now, updated.event.updatedAtMs)

        // SkippedDirty：脏行 + etag 相同
        val remote = t.remoteEvent(uid = "u-mod", href = "A/u-mod.ics", etag = "m1", draft = draft("remote"))
        t.events.update(remote.id, draft("local"))
        val skipped = t.events.upsertFromRemote(CAL_A, "u-mod", "A/u-mod.ics", "m1", t.remoteIcs(draft("remote v1"), "u-mod"))
        assertTrue(skipped is RemoteUpsertResult.SkippedDirty)
        assertEquals("local", skipped.event.summary)
        assertEquals(SyncStatus.MODIFIED_LOCAL, skipped.event.syncStatus)

        // MarkedConflict：脏行 + etag 变化
        val conflict = t.events.upsertFromRemote(CAL_A, "u-mod", "A/u-mod.ics", "m2", t.remoteIcs(draft("remote v2"), "u-mod"))
        assertTrue(conflict is RemoteUpsertResult.MarkedConflict)
        assertEquals(SyncStatus.CONFLICT, conflict.event.syncStatus)
        assertEquals("local", conflict.event.summary)
        assertEquals("remote v2", t.ics.index(conflict.event.conflictRemoteIcs!!, "u-mod", ZONE).summary)
        assertEquals("m2", conflict.event.conflictRemoteEtag)
        assertEquals("m1", conflict.event.etag)

        // CONFLICT 行再次收到远端变化 → 刷新 conflict_remote_*
        val refreshed = t.events.upsertFromRemote(CAL_A, "u-mod", "A/u-mod.ics", "m3", t.remoteIcs(draft("remote v3"), "u-mod"))
        assertTrue(refreshed is RemoteUpsertResult.MarkedConflict)
        assertEquals("m3", refreshed.event.conflictRemoteEtag)

        // NEW_LOCAL 行（尚未上传）遇到同 UID 的远端对象 → CONFLICT，并记录远端 href
        val local = t.events.create(CAL_A, draft("local new"))
        val newConflict = t.events.upsertFromRemote(CAL_A, local.uid, "A/${local.uid}.ics", "n1", t.remoteIcs(draft("from other client"), local.uid))
        assertTrue(newConflict is RemoteUpsertResult.MarkedConflict)
        assertEquals(SyncStatus.CONFLICT, newConflict.event.syncStatus)
        assertEquals("A/${local.uid}.ics", newConflict.event.remoteHref)
        assertNull(newConflict.event.etag)
        assertEquals("from other client", newConflict.event.conflictRemoteIcs!!.let { t.ics.index(it, local.uid, ZONE).summary })
        assertEquals(CREATE, t.opOf(local.id))

        // ERROR 行：远端变化 → 覆盖并清错（outbox 删除）；远端不变 → Unchanged
        val errored = t.remoteEvent(uid = "u-err", href = "A/u-err.ics", etag = "x1", draft = draft("err"))
        t.events.update(errored.id, draft("err local"))
        t.events.markError(errored.id, "403")
        val overwritten = t.events.upsertFromRemote(CAL_A, "u-err", "A/u-err.ics", "x2", t.remoteIcs(draft("err remote"), "u-err"))
        assertTrue(overwritten is RemoteUpsertResult.UpdatedClean)
        assertEquals(SyncStatus.CLEAN, overwritten.event.syncStatus)
        assertNull(overwritten.event.lastError)
        assertNull(t.outboxOf(errored.id))
        // DELETED_LOCAL 行 + etag 相同 → SkippedDirty（引擎随后以 If-Match 删除）
        val deleted = t.remoteEvent(uid = "u-del", href = "A/u-del.ics", etag = "d1", draft = draft("del"))
        t.events.delete(deleted.id)
        assertTrue(t.events.upsertFromRemote(CAL_A, "u-del", "A/u-del.ics", "d1", t.remoteIcs(draft("del"), "u-del")) is RemoteUpsertResult.SkippedDirty)
    }

    @Test
    fun upsertFromRemoteDoesNotMergeBoundResourcesWithDifferentHrefs() {
        val remote = t.remoteEvent(uid = "u-1", href = "A/old.ics", etag = "1", draft = draft("v1"))
        // 远端资源按 href 绑定；两个已绑定的不同 href 不能因 UID/RID 相同而覆盖同一行。
        val renamed = t.events.upsertFromRemote(CAL_A, "u-1", "A/renamed.ics", "2", t.remoteIcs(draft("v2"), "u-1"))
        assertTrue(renamed is RemoteUpsertResult.Inserted)
        assertNotEquals(remote.id, renamed.event.id)
        assertEquals("A/renamed.ics", renamed.event.remoteHref)
        assertEquals("v1", t.events.get(remote.id)!!.summary)
        assertEquals("v2", t.events.get(renamed.event.id)!!.summary)
        // 同 UID 的独立例外（RECURRENCE-ID）作为自己的行插入，不与主事件混同
        val exceptionIcs = t.ics.create(draft("exception"), "u-1", t.now.let { Instant.ofEpochMilli(it) })
            .replace("SEQUENCE:0", "RECURRENCE-ID:20260105T020000Z\r\nSEQUENCE:0")
        val ex = t.events.upsertFromRemote(CAL_A, "u-1", "A/u-1-1.ics", "3", exceptionIcs)
        assertTrue(ex is RemoteUpsertResult.Inserted)
        assertEquals("20260105T020000Z", ex.event.recurrenceId)
        assertEquals(3, t.events.listByCalendar(CAL_A).size)
    }

    @Test
    fun upsertFromRemoteKeepsSeparateExceptionsWithSameUidAndDifferentRecurrenceIds() {
        t.remoteEvent(uid = "u-split", href = "A/u-split.ics", etag = "1", draft = draft("master"))
        fun exception(rid: String, href: String): Event {
            val raw = t.ics.create(draft("exception $rid"), "u-split", Instant.ofEpochMilli(t.now))
                .replace("SEQUENCE:0", "RECURRENCE-ID:$rid\r\nSEQUENCE:0")
            return t.events.upsertFromRemote(CAL_A, "u-split", href, rid, raw).event
        }
        val first = exception("20260105T020000Z", "A/u-split-ex1.ics")
        val second = exception("20260106T020000Z", "A/u-split-ex2.ics")
        assertNotEquals(first.id, second.id)
        assertEquals("20260105T020000Z", first.recurrenceId)
        assertEquals("20260106T020000Z", second.recurrenceId)
    }

    @Test
    fun upsertFromRemoteKeepsBoundResourcesWithEquivalentRecurrenceIdSeparate() {
        t.remoteEvent(uid = "u-rid-eq", href = "A/u-rid-eq.ics", etag = "1", draft = draft("master"))
        fun detached(rid: String, seq: Int, summary: String, href: String): Event {
            val ridLine = if (rid.startsWith(";")) "RECURRENCE-ID$rid" else "RECURRENCE-ID:$rid"
            val raw = t.ics.create(draft(summary), "u-rid-eq", Instant.ofEpochMilli(t.now))
                .replace("SEQUENCE:0", "$ridLine\r\nSEQUENCE:$seq")
            return t.events.upsertFromRemote(CAL_A, "u-rid-eq", href, "e$seq", raw).event
        }
        val older = detached("20260105T140000Z", 1, "older", "A/u-rid-eq-old.ics")
        val newer = detached(";TZID=America/New_York:20260105T090000", 2, "newer", "A/u-rid-eq-new.ics")
        // 两个已绑定的不同资源保留为两行；等价 RID 的版本取舍交给组装器。
        assertNotEquals(older.id, newer.id)
        assertEquals("SEQUENCE:2", t.events.get(newer.id)!!.icalendarData.lineSequence().first { it.startsWith("SEQUENCE:") })
    }

    @Test
    fun upsertFromRemoteKeepsBoundVersionsSeparateUntilAssembly() {
        t.remoteEvent(uid = "u-seq", href = "A/u-seq.ics", etag = "1", draft = draft("master"))
        fun detached(seq: Int, summary: String, href: String): Event {
            val raw = t.ics.create(draft(summary), "u-seq", Instant.ofEpochMilli(t.now))
                .replace("SEQUENCE:0", "RECURRENCE-ID:20260105T020000Z\r\nSEQUENCE:$seq")
            return t.events.upsertFromRemote(CAL_A, "u-seq", href, "e$seq", raw).event
        }
        val high = detached(2, "newer", "A/u-seq-new.ics")
        val low = detached(1, "older", "A/u-seq-old.ics")
        // 不同 href 的两个已绑定版本都保留；低版本不会覆盖高版本。
        assertNotEquals(high.id, low.id)
        assertEquals("SEQUENCE:2", t.events.get(high.id)!!.icalendarData.lineSequence().first { it.startsWith("SEQUENCE:") })
    }

    @Test
    fun listInRangePadWidensTheSqlPrefilterForStaleIndexedZones() {
        t.events.create(CAL_A, draft("early", instant("2026-01-06T00:30:00Z"), hours = 1))
        val from = instant("2026-01-06T05:00:00Z").toEpochMilli()
        val to = instant("2026-01-06T06:00:00Z").toEpochMilli()
        assertTrue(t.events.listInRange(from, to).isEmpty())
        assertEquals(listOf("early"), t.events.listInRange(from, to, padMs = 2L * 86_400_000L).map { it.summary })
    }

    @Test
    fun markDeletedRemoteRemovesCleanRowsAndFlagsDirtyOnes() {
        val clean = t.remoteEvent(uid = "c", href = "A/c.ics", etag = "1", draft = draft("c"))
        assertFalse(t.events.markDeletedRemote(CAL_A, "A/c.ics", "c"))
        assertNull(t.events.get(clean.id))
        assertFalse(t.events.markDeletedRemote(CAL_A, "A/none.ics", null))
        val dirty = t.remoteEvent(uid = "d", href = "A/d.ics", etag = "1", draft = draft("d"))
        t.events.update(dirty.id, draft("d local"))
        assertTrue(t.events.markDeletedRemote(CAL_A, "A/d.ics", "d"))
        val row = t.events.get(dirty.id)!!
        assertEquals(SyncStatus.CONFLICT, row.syncStatus)
        assertTrue(row.conflictRemoteDeleted)
        assertNull(row.conflictRemoteIcs)
        assertEquals("d local", row.summary)
        assertEquals(UPDATE, t.opOf(dirty.id))
    }

    // ----------------------------------------------------------------------------------------- acknowledgePushed

    @Test
    fun acknowledgePushedWhenUnchangedBecomesCleanAndDropsOutbox() {
        val created = t.events.create(CAL_A, draft("pushed"))
        assertTrue(t.events.acknowledgePushed(created.id, "etag-new", "A/real.ics", created.updatedAtMs))
        val row = t.events.get(created.id)!!
        assertEquals(SyncStatus.CLEAN, row.syncStatus)
        assertEquals("A/real.ics", row.remoteHref)
        assertEquals("etag-new", row.etag)
        assertNull(t.outboxOf(created.id))
        assertTrue(t.events.listDirty().isEmpty())
        assertTrue(t.events.acknowledgePushed("gone", "e", "h", 0L))
    }

    @Test
    fun acknowledgePushedWhenEditedDuringPutStaysDirtyAndReshapesOutbox() {
        val created = t.events.create(CAL_A, draft("pushed"))
        val expected = created.updatedAtMs
        t.tick(1000)
        val edited = t.events.update(created.id, draft("edited during PUT"))
        assertEquals(CREATE, t.opOf(created.id))
        assertFalse(t.events.acknowledgePushed(created.id, "etag-new", "A/real.ics", expected))
        val row = t.events.get(created.id)!!
        assertEquals(SyncStatus.MODIFIED_LOCAL, row.syncStatus)
        assertEquals("A/real.ics", row.remoteHref)
        assertEquals("etag-new", row.etag)
        assertEquals(edited.updatedAtMs, row.updatedAtMs)
        val o = t.outboxOf(created.id)!!
        assertEquals(UPDATE, o.opKind)
        assertEquals(CAL_A, o.targetCalendarId)
        assertEquals("A/real.ics", o.targetHref)

        // DELETE 成功 → 行与 outbox 物理删除
        t.events.delete(created.id)
        assertEquals(DELETE, t.opOf(created.id))
        assertTrue(t.events.acknowledgePushed(created.id, null, "A/real.ics", t.events.get(created.id)!!.updatedAtMs))
        assertNull(t.events.get(created.id))
        assertNull(t.outboxOf(created.id))
    }


    @Test
    fun acknowledgeMoveStep1DowngradesToCleanupOnlyAndFinalAckCleans() {
        val remote = t.remoteEvent(uid = "m", href = "A/m.ics", etag = "a1", draft = draft("m"))
        val moved = t.events.move(remote.id, CAL_B)
        val expected = moved.updatedAtMs
        t.tick(1000)
        val afterStep1 = t.events.acknowledgeMoveStep1(remote.id, "b1", "B/m.ics")
        assertEquals(CAL_B, afterStep1.calendarId)
        assertEquals("B/m.ics", afterStep1.remoteHref)
        assertEquals("b1", afterStep1.etag)
        assertEquals(expected, afterStep1.updatedAtMs)
        val cleanup = t.outboxOf(remote.id)!!
        assertEquals(MOVE, cleanup.opKind)
        assertTrue(cleanup.isMoveCleanupOnly)
        assertNull(cleanup.targetHref)
        assertEquals("A/m.ics", cleanup.oldRemoteHref)
        assertEquals("a1", cleanup.oldEtag)
        assertEquals(CAL_B, cleanup.targetCalendarId)

        assertTrue(t.events.acknowledgePushed(remote.id, "b1", "B/m.ics", expected))
        assertEquals(SyncStatus.CLEAN, t.events.get(remote.id)!!.syncStatus)
        assertNull(t.outboxOf(remote.id))
    }

    @Test
    fun acknowledgePushedDuringCleanupOnlyMoveConvertsEditToUpdate() {
        val remote = t.remoteEvent(uid = "m2", href = "A/m2.ics", etag = "a1", draft = draft("m2"))
        val moved = t.events.move(remote.id, CAL_B)
        t.events.acknowledgeMoveStep1(remote.id, "b1", "B/m2.ics")
        t.tick(1000)
        t.events.update(remote.id, draft("edited after step1"))
        assertEquals(MOVE, t.opOf(remote.id)) // 清理态保持，等待步骤 2 完成
        assertFalse(t.events.acknowledgePushed(remote.id, "b1", "B/m2.ics", moved.updatedAtMs))
        val row = t.events.get(remote.id)!!
        assertEquals(SyncStatus.MODIFIED_LOCAL, row.syncStatus)
        val o = t.outboxOf(remote.id)!!
        assertEquals(UPDATE, o.opKind)
        assertEquals(CAL_B, o.targetCalendarId)
        assertEquals("B/m2.ics", o.targetHref)
    }

    // ----------------------------------------------------------------------------------------- errors

    @Test
    fun markErrorAndClearErrorRoundTrip() {
        val created = t.events.create(CAL_A, draft("will fail"))
        try {
            t.events.markError("missing", "x")
            fail("expected IllegalArgumentException")
        } catch (e: IllegalArgumentException) {
            assertEquals("事件不存在", e.message)
        }
        t.events.markError(created.id, "403 Forbidden", remoteIcs = "REMOTE", remoteEtag = "r9")
        val row = t.events.get(created.id)!!
        assertEquals(SyncStatus.ERROR, row.syncStatus)
        assertEquals("403 Forbidden", row.lastError)
        assertEquals("REMOTE", row.conflictRemoteIcs)
        assertEquals("r9", row.conflictRemoteEtag)
        assertEquals(CREATE, t.opOf(created.id))
        t.tick(1000)
        val cleared = t.events.clearError(created.id)
        assertEquals(SyncStatus.NEW_LOCAL, cleared.syncStatus)
        assertNull(cleared.lastError)
        assertEquals(t.now, cleared.updatedAtMs)
        assertEquals(CREATE, t.opOf(created.id))

        // 远端版本可还原（ERROR 行带 conflict_remote_ics）
        val remoteBody = t.remoteIcs(draft("remote copy"), created.uid)
        t.events.markError(created.id, "412", remoteIcs = remoteBody, remoteEtag = "r10")
        assertEquals(remoteBody, t.events.get(created.id)!!.conflictRemoteIcs)
        val restored = t.events.restoreRemoteVersion(created.id)!!
        assertEquals(SyncStatus.CLEAN, restored.syncStatus)
        assertEquals("remote copy", restored.summary)
        assertNull(restored.lastError)
    }

    @Test
    fun clearErrorOnUploadedEventBecomesModifiedLocalAndReenqueuesMissingOutbox() {
        val remote = t.remoteEvent(uid = "ce", href = "A/ce.ics", etag = "1", draft = draft("ce"))
        t.events.update(remote.id, draft("ce local"))
        t.events.markError(remote.id, "403")
        t.outbox.delete(remote.id)
        val cleared = t.events.clearError(remote.id)
        assertEquals(SyncStatus.MODIFIED_LOCAL, cleared.syncStatus)
        assertEquals(UPDATE, t.opOf(remote.id))
        assertEquals(remote.remoteHref, t.outboxOf(remote.id)!!.targetHref)
        try {
            t.events.clearError(remote.id)
            fail("expected IllegalStateException")
        } catch (e: IllegalStateException) {
            assertTrue(e.message!!.contains("错误"))
        }
    }

    // ----------------------------------------------------------------------------------------- queries

    @Test
    fun listInRangeUsesFixedZoneForAllDayAndTimedBoundaries() {
        // 定时：2026-01-05 23:30Z – 2026-01-06 00:30Z = 上海 01-06 07:30–08:30
        val spanning = t.events.create(CAL_A, timed("spanning", instant("2026-01-05T23:30:00Z"), hours = 1))
        // 全天 01-05（上海 01-05 00:00 至 01-06 00:00）
        val allday5 = t.events.create(CAL_A, allDay("allday 5", LocalDate.of(2026, 1, 5)))
        // 全天 01-06
        val allday6 = t.events.create(CAL_A, allDay("allday 6", LocalDate.of(2026, 1, 6)))
        // 定时：01-04 23:00Z – 01-05 00:00Z（上海 01-05 08:00 结束，恰在窗口起点）
        val touching = t.events.create(CAL_A, timed("touching", instant("2026-01-04T23:00:00Z"), hours = 1))
        // 重复主事件：01-01 开始每天
        val daily = t.events.create(CAL_A, timed("daily", instant("2026-01-01T01:00:00Z"), recurrence = RruleEdit.Preset(RecurrencePreset(RecurrencePreset.Freq.DAILY))))
        // 另一日历
        t.events.create(CAL_B, timed("other cal", instant("2026-01-06T01:00:00Z")))

        val jan6 = LocalDate.of(2026, 1, 6).atStartOfDay(ZONE).toInstant().toEpochMilli()
        val jan7 = LocalDate.of(2026, 1, 7).atStartOfDay(ZONE).toInstant().toEpochMilli()
        val names = t.events.listInRange(jan6, jan7).map { it.summary }.toSet()
        assertEquals(setOf("spanning", "allday 6", "daily", "allday 5", "other cal"), names)

        // 全天 Jan 5 的 end 恰为窗口起点（>= 边界，按「可能相交」语义包含）

        val jan6noon = LocalDate.of(2026, 1, 6).atTime(12, 0).atZone(ZONE).toInstant().toEpochMilli()
        val noon = setOf("spanning", "allday 6", "daily", "other cal", "allday 5")
        assertEquals(noon, t.events.listInRange(jan6, jan6noon).map { it.summary }.toSet())
        assertEquals(noon - "other cal", t.events.listInRange(jan6, jan6noon, calendarIds = listOf(CAL_A)).map { it.summary }.toSet())
        assertEquals(setOf("other cal"), t.events.listInRange(jan6, jan6noon, calendarIds = listOf(CAL_B)).map { it.summary }.toSet())
        assertEquals(setOf("touching", "allday 5", "daily"), t.events.listInRange(jan6 - 86_400_000L, jan6).map { it.summary }.toSet())
        // 已删除不出现
        t.events.delete(allday6.id)
        assertEquals(setOf("spanning", "daily", "allday 5", "other cal"), t.events.listInRange(jan6, jan7).map { it.summary }.toSet())
        assertEquals(listOf(daily.id), t.events.listRecurringMasters().map { it.id })
        assertNull(t.events.getByHref(CAL_A, "https://dav.example.com/cal/a/${spanning.uid}.ics")) // 未上传：remote_href 为 NULL
        val remote = t.remoteEvent(uid = "byhref", href = "A/byhref.ics", etag = "h", draft = draft("byhref"))
        assertEquals(remote, t.events.getByHref(CAL_A, "A/byhref.ics"))
        assertNull(t.events.getByHref(CAL_B, "A/byhref.ics"))
    }

    @Test
    fun listDueOrdersByCreatedAtAndRespectsNextAttempt() {
        val a = t.events.create(CAL_A, draft("a"))
        t.tick(1000)
        val b = t.events.create(CAL_A, draft("b"))
        t.tick(1000)
        val c = t.events.create(CAL_A, draft("c"))
        assertEquals(listOf(a.id, b.id, c.id), t.outbox.listDue(t.now).map { it.eventId })
        t.outbox.recordFailure(a.id, "timeout", 1, t.now + 30_000)
        assertEquals(listOf(b.id, c.id), t.outbox.listDue(t.now).map { it.eventId })
        assertEquals(listOf(a.id, b.id, c.id), t.outbox.listDue(t.now + 30_000).map { it.eventId })
        assertEquals(3, t.outbox.listAll().size)
        assertEquals("timeout", t.outboxOf(a.id)!!.lastError)
        assertEquals(1, t.outboxOf(a.id)!!.attemptCount)
        t.outbox.delete(b.id)
        assertNull(t.outbox.get(b.id))
        assertEquals(2, t.outbox.listAll().size)
    }
}
