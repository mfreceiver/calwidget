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
import cn.vectory.calwidget.core.model.EventDraft
import cn.vectory.calwidget.core.model.SyncStatus
import cn.vectory.calwidget.core.series.InstantRange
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
import org.junit.Assert.assertNotNull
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
    fun staleEditorCannotOverwriteNewContentOrRequeueAnOldMove() {
        val shown = t.events.create(CAL_A, draft("初始"))
        val latest = t.events.update(shown.id, draft("另一端修改"))
        val pending = t.outboxOf(shown.id)
        org.junit.Assert.assertThrows(IllegalStateException::class.java) {
            t.events.update(shown.id, draft("旧表单"), targetCalendarId = CAL_B, expected = shown)
        }
        assertEquals(latest, t.events.get(shown.id))
        assertEquals(pending, t.outboxOf(shown.id))
    }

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

    // ----------------------------------------------------------------------------------------- alarm fidelity / edit + move

    /** 走真实 [DefaultIcsEditor] 的仓储：验证 ical 原文保真（FakeIcsEditor 会整份重建 VEVENT，不适用）。 */
    private val real = EventRepository(t.db, DefaultIcsEditor(), ZONE, clock = { t.now }, outbox = t.outbox)

    /** 两条同刻 `-PT15M` DISPLAY 提醒（带客户端私有 / 未知属性）+ 一条 AUDIO 提醒的远端资源。 */
    private fun richAlarmResource(uid: String): String = vc(
        ve(
            uid, ":20260105T020000Z", "DTEND:20260105T030000Z", "SUMMARY:原标题", "X-KEEP-ME:yes",
            "BEGIN:VALARM", "ACTION:AUDIO", "TRIGGER:-PT30M", "END:VALARM",
            "BEGIN:VALARM", "ACTION:DISPLAY", "DESCRIPTION:原提醒", "TRIGGER:-PT15M", "UID:$uid-alarm-a", "X-WR-ALARMUID:$uid-alarm-a",
            "ACKNOWLEDGED:20260101T000000Z", "X-APPLE-DEFAULT-ALARM:TRUE", "END:VALARM",
            "BEGIN:VALARM", "ACTION:DISPLAY", "DESCRIPTION:原提醒", "TRIGGER:-PT15M", "UID:$uid-alarm-b", "X-MOZ-LASTACK:20260101T000000Z", "END:VALARM",
        ),
    )

    private fun alarmBlocks(ics: String): List<String> = Regex("(?s)BEGIN:VALARM.*?END:VALARM\r\n").findAll(ics).map { it.value }.toList()

    private fun sequenceOf(ics: String): String = ics.lineSequence().single { it.startsWith("SEQUENCE:") }

    @Test
    fun moveKeepsEveryValarmAndUnknownPropertyByteForByte() {
        val raw = richAlarmResource("alarms")
        assertEquals(3, alarmBlocks(raw).size)
        val event = real.upsertFromRemote(CAL_A, "alarms", "A/alarms.ics", "e1", raw).event
        assertEquals(SyncStatus.CLEAN, event.syncStatus)

        val moved = real.move(event.id, CAL_B)
        assertEquals(CAL_B, moved.calendarId)
        assertEquals("原标题", moved.summary)
        assertEquals(SyncStatus.MODIFIED_LOCAL, moved.syncStatus)
        // 双同刻 -PT15M（此前被草稿去重捏平为一条）、AUDIO 块、VALARM 内私有 / 未知属性与顺序全部原样保留
        assertEquals(alarmBlocks(raw), alarmBlocks(moved.icalendarData))
        assertEquals(2, DefaultIcsEditor().parse(moved.icalendarData, ZONE).mainEvent("alarms")!!.displayAlarms.size)
        assertEquals(15, moved.reminderMinutes)
        assertTrue(moved.icalendarData.contains("X-KEEP-ME:yes")) // VEVENT 级未知属性
        assertEquals("SUMMARY:原标题", moved.icalendarData.lineSequence().single { it.startsWith("SUMMARY:") })
        assertEquals("SEQUENCE:1", sequenceOf(moved.icalendarData)) // 修订戳仍按规范推进
        // outbox 按 §4.2 合并为 MOVE；remote_href / etag 仍表示服务器上真实存在的对象
        val o = t.outboxOf(event.id)!!
        assertEquals(MOVE, o.opKind)
        assertEquals(CAL_B, o.targetCalendarId)
        assertEquals("https://dav.example.com/cal/b/alarms.ics", o.targetHref)
        assertEquals(CAL_A, o.oldCalendarId)
        assertEquals("A/alarms.ics", o.oldRemoteHref)
        assertEquals("e1", o.oldEtag)
        assertEquals("A/alarms.ics", moved.remoteHref)
        assertEquals("e1", moved.etag)
        assertEquals(moved, real.get(event.id))
        assertEquals(listOf(moved), real.listByCalendar(CAL_B))
        assertTrue(real.listByCalendar(CAL_A).isEmpty())
    }

    @Test
    fun updateWithTargetCalendarEditsAndMovesInOneTransaction() {
        val raw = richAlarmResource("alarms")
        val event = real.upsertFromRemote(CAL_A, "alarms", "A/alarms.ics", "e1", raw).event
        t.tick(1000)
        val draft = draftOf(event, DefaultIcsEditor(), ZONE, preserveOriginalAlarms = true).copy(summary = "改标题并移动", location = "新地点")

        val moved = real.update(event.id, draft, targetCalendarId = CAL_B)
        assertEquals(CAL_B, moved.calendarId)
        assertEquals("改标题并移动", moved.summary)
        assertEquals("新地点", moved.location)
        assertEquals(SyncStatus.MODIFIED_LOCAL, moved.syncStatus)
        assertEquals(t.now, moved.updatedAtMs)
        // 只重写一次：修订戳只推进一级（旧的两步 update + move 会是 2）；提醒原样保留
        assertEquals("SEQUENCE:1", sequenceOf(moved.icalendarData))
        assertEquals(alarmBlocks(raw), alarmBlocks(moved.icalendarData))
        assertEquals("A/alarms.ics", moved.remoteHref)
        assertEquals("e1", moved.etag)
        val o = t.outboxOf(event.id)!!
        assertEquals(MOVE, o.opKind)
        assertEquals(CAL_B, o.targetCalendarId)
        assertEquals("https://dav.example.com/cal/b/alarms.ics", o.targetHref)
        assertEquals("A/alarms.ics", o.oldRemoteHref)
        assertEquals("e1", o.oldEtag)
        assertEquals(moved, real.get(event.id))
        assertEquals(listOf(moved), real.listByCalendar(CAL_B))
        assertTrue(real.listByCalendar(CAL_A).isEmpty())

        // 目标等于当前日历 / 两参形式：不换日历，与原 update 语义一致
        t.tick(1000)
        val same = real.update(event.id, draftOf(moved, DefaultIcsEditor(), ZONE, preserveOriginalAlarms = true).copy(summary = "再改"), targetCalendarId = CAL_B)
        assertEquals(CAL_B, same.calendarId)
        assertEquals("再改", same.summary)
        assertEquals("SEQUENCE:2", sequenceOf(same.icalendarData))
        assertEquals(alarmBlocks(raw), alarmBlocks(same.icalendarData))
        // 未同步的跨日历 MOVE 再编辑：事件行已在 B 而 remote_href 仍是 A 的旧路径，outbox 必须保持 MOVE 的目标路径，
        // 不能被 [OutboxRepository.merge] 用 A/alarms.ics 覆盖回去
        val merged = t.outboxOf(event.id)!!
        assertEquals(MOVE, merged.opKind)
        assertEquals(CAL_B, merged.targetCalendarId)
        assertEquals("https://dav.example.com/cal/b/alarms.ics", merged.targetHref)
        assertEquals("A/alarms.ics", merged.oldRemoteHref)
        assertEquals("e1", merged.oldEtag)
        assertEquals("A/alarms.ics", same.remoteHref)
        t.tick(1000)
        val twoArg = real.update(event.id, draftOf(same, DefaultIcsEditor(), ZONE, preserveOriginalAlarms = true).copy(summary = "两参"))
        assertEquals(CAL_B, twoArg.calendarId)
        assertEquals("两参", twoArg.summary)
        assertEquals("SEQUENCE:3", sequenceOf(twoArg.icalendarData))
        assertEquals("https://dav.example.com/cal/b/alarms.ics", t.outboxOf(event.id)!!.targetHref)
        assertEquals("A/alarms.ics", t.outboxOf(event.id)!!.oldRemoteHref)
    }

    @Test
    fun updateToReadonlyOrMissingTargetCalendarRollsBackWholeTransaction() {
        val raw = richAlarmResource("ro")
        val event = real.upsertFromRemote(CAL_A, "ro", "A/ro.ics", "e1", raw).event
        val before = real.get(event.id)
        t.tick(1000)
        val draft = draftOf(event, DefaultIcsEditor(), ZONE).copy(summary = "不该落库", reminders = listOf(ReminderSpec.BeforeStart(60)))
        try {
            real.update(event.id, draft, targetCalendarId = CAL_R)
            fail("expected IllegalStateException")
        } catch (e: IllegalStateException) {
            assertEquals("日历为只读", e.message)
        }
        try {
            real.update(event.id, draft, targetCalendarId = "NOPE")
            fail("expected IllegalArgumentException")
        } catch (e: IllegalArgumentException) {
            assertEquals("日历不存在", e.message)
        }
        // 整笔回滚：标题 / ical / 日历归属 / 状态 / 更新时间全部不变，outbox 未入队
        assertEquals(before, real.get(event.id))
        assertEquals("原标题", real.get(event.id)!!.summary)
        assertEquals(raw, real.get(event.id)!!.icalendarData)
        assertEquals(SyncStatus.CLEAN, real.get(event.id)!!.syncStatus)
        assertEquals(CAL_A, real.get(event.id)!!.calendarId)
        assertNull(t.outboxOf(event.id))
        assertEquals(listOf(before), real.listByCalendar(CAL_A))
        assertTrue(real.listByCalendar(CAL_R).isEmpty())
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

        // ERROR 行带未确认的本地编辑：远端正文 ≠ 本地 → 只存快照并保持 ERROR（绝不吞掉本地编辑）；
        // 同一快照再次拉取 → Unchanged（不重复计冲突）；远端正文回到与本地相同 → 覆盖并清错（outbox 删除）
        val errored = t.remoteEvent(uid = "u-err", href = "A/u-err.ics", etag = "x1", draft = draft("err"))
        t.events.update(errored.id, draft("err local"))
        t.events.markError(errored.id, "403")
        val snapshotted = t.events.upsertFromRemote(CAL_A, "u-err", "A/u-err.ics", "x2", t.remoteIcs(draft("err remote"), "u-err"))
        assertTrue(snapshotted is RemoteUpsertResult.MarkedConflict)
        assertEquals(SyncStatus.ERROR, snapshotted.event.syncStatus)
        assertEquals("403", snapshotted.event.lastError)
        assertEquals("err local", snapshotted.event.icalendarData.let { t.ics.index(it, "u-err", ZONE).summary })
        assertEquals("err remote", snapshotted.event.conflictRemoteIcs!!.let { t.ics.index(it, "u-err", ZONE).summary })
        assertEquals("x2", snapshotted.event.conflictRemoteEtag)
        val sameSnapshot = t.events.upsertFromRemote(CAL_A, "u-err", "A/u-err.ics", "x2", t.remoteIcs(draft("err remote"), "u-err"))
        assertTrue(sameSnapshot is RemoteUpsertResult.Unchanged)
        assertEquals("err local", sameSnapshot.event.icalendarData.let { t.ics.index(it, "u-err", ZONE).summary })
        val recovered = t.events.upsertFromRemote(CAL_A, "u-err", "A/u-err.ics", "x3", t.remoteIcs(draft("err local"), "u-err"))
        assertTrue(recovered is RemoteUpsertResult.UpdatedClean)
        assertEquals(SyncStatus.CLEAN, recovered.event.syncStatus)
        assertNull(recovered.event.lastError)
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

    // ------------------------------------------------- 换日历：隐藏目标 / 未解决冲突 / 例外随行 / 端到端 MOVE

    @Test
    fun movingToHiddenCalendarIsRefusedAndRollsBackWhileSameCalendarEditStillWorks() {
        val event = real.upsertFromRemote(CAL_A, "hidden", "A/hidden.ics", "e1", richAlarmResource("hidden")).event
        val before = real.get(event.id)
        t.calendars.updateLocalFlags(CAL_B, false, false, null)
        assertFalse(t.calendars.get(CAL_B)!!.isVisible)
        t.tick(1000)
        val draft = draftOf(event, DefaultIcsEditor(), ZONE, preserveOriginalAlarms = true).copy(summary = "不该落库")
        try {
            real.update(event.id, draft, targetCalendarId = CAL_B)
            fail("expected IllegalStateException")
        } catch (e: IllegalStateException) {
            assertEquals("日历已隐藏", e.message)
        }
        try {
            real.move(event.id, CAL_B)
            fail("expected IllegalStateException")
        } catch (e: IllegalStateException) {
            assertEquals("日历已隐藏", e.message)
        }
        // 整笔回滚：标题 / ical / 日历归属 / 状态 / 更新时间全部不变，outbox 未入队
        assertEquals(before, real.get(event.id))
        assertNull(t.outboxOf(event.id))
        assertEquals(listOf(before), real.listByCalendar(CAL_A))
        assertTrue(real.listByCalendar(CAL_B).isEmpty())
        // 同日历保存只校验源日历可写：隐藏日历内的编辑照旧允许
        t.calendars.updateLocalFlags(CAL_A, false, false, null)
        assertFalse(t.calendars.get(CAL_A)!!.isVisible)
        val same = real.update(event.id, draft.copy(summary = "隐藏日历内编辑"))
        assertEquals("隐藏日历内编辑", same.summary)
        assertEquals(CAL_A, same.calendarId)
        assertEquals(UPDATE, t.opOf(event.id))
    }

    @Test
    fun unresolvedConflictRefusesCalendarChangeAndLeavesRowAndOutboxUntouched() {
        val (conflict, remoteIcs) = makeConflict()
        val before = real.get(conflict.id)
        val queued = t.outboxOf(conflict.id)
        assertNotNull(queued)
        t.tick(1000)
        val draft = draft("冲突时换日历", hours = 2)
        try {
            t.events.update(conflict.id, draft, targetCalendarId = CAL_B)
            fail("expected IllegalStateException")
        } catch (e: IllegalStateException) {
            assertEquals("事件存在未解决的冲突，不能更换日历", e.message)
        }
        try {
            t.events.move(conflict.id, CAL_B)
            fail("expected IllegalStateException")
        } catch (e: IllegalStateException) {
            assertEquals("事件存在未解决的冲突，不能更换日历", e.message)
        }
        assertEquals(before, real.get(conflict.id))
        assertEquals(queued, t.outboxOf(conflict.id))
        assertEquals(CAL_A, real.get(conflict.id)!!.calendarId)
        assertEquals("local edit", real.get(conflict.id)!!.summary)
        assertTrue(real.listByCalendar(CAL_B).isEmpty())
        // 同日历 CONFLICT 编辑行为不变：更新本地 ical、保留冲突数据、不动 outbox
        val edited = t.events.update(conflict.id, draft)
        assertEquals("冲突时换日历", edited.summary)
        assertEquals(SyncStatus.CONFLICT, edited.syncStatus)
        assertEquals(remoteIcs, edited.conflictRemoteIcs)
        assertEquals(queued, t.outboxOf(conflict.id))
    }

    @Test
    fun moveCarriesDetachedRecurrenceIdExceptionsSoOverrideKeepsWinningInTargetCalendar() {
        val master = real.upsertFromRemote(CAL_A, "series", "A/series.ics", "e1", vc(
            ve("series", ":20260106T100000Z", "DTSTAMP:20260101T000000Z", "DTEND:20260106T110000Z", "RRULE:FREQ=DAILY;COUNT=3", "SUMMARY:base"),
        )).event
        val exception = real.upsertFromRemote(CAL_A, "series", "A/series-ex.ics", "e1", vc(
            ve("series", ":20260107T130000Z", "DTSTAMP:20260101T000000Z", "DTEND:20260107T140000Z", "RECURRENCE-ID:20260107T100000Z", "SUMMARY:override"),
        )).event
        assertTrue(exception.isDetachedException)
        assertEquals(master.uid, exception.uid)
        val series = DefaultSeriesRepository(t.db)
        fun slots(calendarId: String): List<Pair<Instant, String>> = series.query(snapshotWindow("2026-01-06", "2026-01-09"), utc, snapshotBudget)
            .occurrences.items.filter { it.ownerEvent.calendarId == calendarId }
            .map { (it.span as InstantRange).start to it.effective.summary }
            .sortedBy { it.first }
        val expected = listOf(
            instant("2026-01-06T10:00:00Z") to "base",
            instant("2026-01-07T13:00:00Z") to "override",
            instant("2026-01-08T10:00:00Z") to "base",
        )
        assertEquals(expected, slots(CAL_A))
        assertTrue(slots(CAL_B).isEmpty())

        t.tick(1000)
        val moved = real.move(master.id, CAL_B)
        assertEquals(CAL_B, moved.calendarId)
        val movedException = real.get(exception.id)!!
        assertEquals(CAL_B, movedException.calendarId)
        assertEquals("A/series-ex.ics", movedException.remoteHref)
        assertEquals("e1", movedException.etag)
        assertEquals(SyncStatus.MODIFIED_LOCAL, movedException.syncStatus)
        assertEquals(t.now, movedException.updatedAtMs)
        // 例外行只换日历：ical 原文（含 VALARM）一字不改
        assertEquals(exception.icalendarData, movedException.icalendarData)
        val mainOp = t.outboxOf(master.id)!!
        val exOp = t.outboxOf(exception.id)!!
        assertEquals(MOVE, mainOp.opKind)
        assertEquals("https://dav.example.com/cal/b/series.ics", mainOp.targetHref)
        assertEquals(MOVE, exOp.opKind)
        assertEquals(CAL_B, exOp.targetCalendarId)
        assertEquals(CAL_A, exOp.oldCalendarId)
        assertEquals("A/series-ex.ics", exOp.oldRemoteHref)
        // 例外行保留自己的远端文件名，不与主行 series.ics 撞名
        assertEquals("https://dav.example.com/cal/b/series-ex.ics", exOp.targetHref)
        // 目标日历展开：被覆盖的原槽位（01-07 10:00）不会重新出现；源日历清空
        assertEquals(expected, slots(CAL_B))
        assertTrue(slots(CAL_A).isEmpty())
        assertTrue(real.listByCalendar(CAL_A).isEmpty())
        assertEquals(setOf(master.id, exception.id), real.listByCalendar(CAL_B).map { it.id }.toSet())
    }

    @Test
    fun detachedExceptionInConflictBlocksMovingItsMasterAndRollsBackEverything() {
        val master = real.upsertFromRemote(CAL_A, "series", "A/series.ics", "e1", vc(
            ve("series", ":20260106T100000Z", "DTSTAMP:20260101T000000Z", "DTEND:20260106T110000Z", "RRULE:FREQ=DAILY;COUNT=3", "SUMMARY:base"),
        )).event
        val exception = real.upsertFromRemote(CAL_A, "series", "A/series-ex.ics", "e1", vc(
            ve("series", ":20260107T130000Z", "DTSTAMP:20260101T000000Z", "DTEND:20260107T140000Z", "RECURRENCE-ID:20260107T100000Z", "SUMMARY:override"),
        )).event
        t.tx { it.exec("UPDATE events SET sync_status = 'CONFLICT' WHERE id = ?", exception.id) }
        assertEquals(SyncStatus.CONFLICT, real.get(exception.id)!!.syncStatus)
        val masterBefore = real.get(master.id)
        val exceptionBefore = real.get(exception.id)
        try {
            real.move(master.id, CAL_B)
            fail("expected IllegalStateException")
        } catch (e: IllegalStateException) {
            assertEquals("事件存在未解决的冲突，不能更换日历", e.message)
        }
        // 整笔回滚：主行与例外行都留在 A，outbox 未入队
        assertEquals(masterBefore, real.get(master.id))
        assertEquals(exceptionBefore, real.get(exception.id))
        assertNull(t.outboxOf(master.id))
        assertNull(t.outboxOf(exception.id))
        assertEquals(2, real.listByCalendar(CAL_A).size)
        assertTrue(real.listByCalendar(CAL_B).isEmpty())
    }

    @Test
    fun unsyncedMoveThenEditInTargetCalendarPushesToTargetAndDeletesSource() = runBlocking {
        val fake = FakeRadicale().also { it.start() }
        try {
            openInMemorySchema().use { db ->
                val pathA = "/user/a/"
                val pathB = "/user/b/"
                fake.addCalendar(pathA, "A")
                fake.addCalendar(pathB, "B")
                AccountRepository(db).upsert(account().copy(serverUrl = fake.baseUrl))
                val calendars = CalendarRepository(db)
                calendars.upsert(calendar(CAL_A, pathA))
                calendars.upsert(calendar(CAL_B, pathB))
                val events = EventRepository(db, DefaultIcsEditor(), systemZone = utc)
                val outbox = OutboxRepository(db)
                val sync = DefaultSyncEngine(SimpleHttpClient(fake.baseUrl), calendars, events, outbox, zoneProvider = { utc })
                val credentials = CalDavCredentials(fake.baseUrl, "user", "pass")
                fake.putResource(pathA, "mv.ics", vc(ve("mv", ":20260106T100000Z", "DTSTAMP:20260101T000000Z", "DTEND:20260106T110000Z", "SUMMARY:原始")))
                assertFalse(sync.sync(credentials).hasProblems)
                val event = events.getByHref(CAL_A, pathA + "mv.ics")!!
                assertEquals(SyncStatus.CLEAN, event.syncStatus)

                // A → B（不推送），再在 B 里只改标题：outbox 必须仍是指向 B 路径的单条 MOVE
                val moved = events.move(event.id, CAL_B)
                assertEquals(pathB + "mv.ics", outbox.get(event.id)!!.targetHref)
                val edited = events.update(
                    event.id, draftOf(moved, DefaultIcsEditor(), utc, preserveOriginalAlarms = true).copy(summary = "B 再改"), targetCalendarId = CAL_B,
                )
                assertEquals("B 再改", edited.summary)
                val queued = outbox.get(event.id)!!
                assertEquals(MOVE, queued.opKind)
                assertEquals(CAL_B, queued.targetCalendarId)
                assertEquals(pathB + "mv.ics", queued.targetHref)
                assertEquals(CAL_A, queued.oldCalendarId)
                assertEquals(pathA + "mv.ics", queued.oldRemoteHref)

                assertFalse(sync.sync(credentials).hasProblems)
                val pushed = fake.resource(pathB, "mv.ics")
                assertNotNull("目标日历必须存在新版本", pushed)
                assertTrue(pushed!!.ics.lineSequence().any { it == "SUMMARY:B 再改" })
                assertNull("源日历的旧文件必须被删除", fake.resource(pathA, "mv.ics"))
                val after = events.listByCalendar(CAL_B).single()
                assertEquals(event.id, after.id)
                assertEquals(SyncStatus.CLEAN, after.syncStatus)
                assertEquals(pathB + "mv.ics", after.remoteHref)
                assertEquals(pushed.etag, after.etag)
                assertNull(outbox.get(event.id))
                assertTrue(events.listByCalendar(CAL_A).isEmpty())
            }
        } finally {
            fake.shutdown()
        }
    }

    // -------------------------------------------------------------------------- 清理态 MOVE / 分离例外共迁

    /** 主事件 + 同源分离 `RECURRENCE-ID` 例外（各自独立远端文件）的 ICS 片段。 */
    private fun seriesMasterIcs(): String =
        vc(ve("series", ":20260106T100000Z", "DTSTAMP:20260101T000000Z", "DTEND:20260106T110000Z", "RRULE:FREQ=DAILY;COUNT=3", "SUMMARY:base"))

    private fun seriesExceptionIcs(): String =
        vc(ve("series", ":20260107T130000Z", "DTSTAMP:20260101T000000Z", "DTEND:20260107T140000Z", "RECURRENCE-ID:20260107T100000Z", "SUMMARY:override"))

    @Test
    fun cleanupOnlyMoveRejectsSwitchingCalendarUntilSourceIsCleaned() {
        val calC = "C"
        val urlC = "https://dav.example.com/cal/c/"
        t.calendars.upsert(calendar(calC, urlC))
        val remote = t.remoteEvent(uid = "m3", href = URL_A + "m3.ics", etag = "a1", draft = draft("m3"))
        real.move(remote.id, CAL_B)
        t.tick(1000)
        val afterStep1 = real.acknowledgeMoveStep1(remote.id, "b1", URL_B + "/m3.ics")
        val cleanup = t.outboxOf(remote.id)!!
        assertTrue(cleanup.isMoveCleanupOnly)
        assertEquals(CAL_A, cleanup.oldCalendarId)
        assertEquals(URL_A + "m3.ics", cleanup.oldRemoteHref)

        // B → C 或退回 A 都被拒绝（move / 编辑带换日历同口径）：行与 outbox 原样保留，不会只删 A 不 PUT C
        for (target in listOf(calC, CAL_A)) {
            try {
                real.move(remote.id, target)
                fail("清理态 MOVE 不允许换日历")
            } catch (e: IllegalStateException) {
                assertEquals(OutboxRepository.SOURCE_CLEANUP_PENDING, e.message)
            }
            try {
                real.update(remote.id, draft("换个日历"), targetCalendarId = target)
                fail("清理态 MOVE 不允许换日历")
            } catch (e: IllegalStateException) {
                assertEquals(OutboxRepository.SOURCE_CLEANUP_PENDING, e.message)
            }
            assertEquals(afterStep1, real.get(remote.id))
            assertEquals(cleanup, t.outboxOf(remote.id))
            assertEquals("m3", real.get(remote.id)!!.summary)
        }
        // outbox 合并层同样拒绝，不会把 target_calendar_id 悄悄改成 C 而保持 target_href 为空
        try {
            t.outbox.merge(cleanup, afterStep1, NewOp.Update(calC, urlC + "m3.ics"), nowMs = t.now)
            fail("清理态 MOVE 不允许换日历")
        } catch (e: IllegalStateException) {
            assertEquals(OutboxRepository.SOURCE_CLEANUP_PENDING, e.message)
        }
        assertEquals(cleanup, t.outboxOf(remote.id))

        // 同日历编辑照旧允许，并保持清理态等待步骤 2
        t.tick(1000)
        val edited = real.update(remote.id, draft("B 内编辑"), targetCalendarId = CAL_B)
        assertEquals("B 内编辑", edited.summary)
        assertEquals(CAL_B, edited.calendarId)
        assertEquals(URL_B + "/m3.ics", edited.remoteHref)
        assertEquals(MOVE, t.opOf(remote.id))
        assertTrue(t.outboxOf(remote.id)!!.isMoveCleanupOnly)
        assertEquals(CAL_A, t.outboxOf(remote.id)!!.oldCalendarId)
        assertEquals(URL_A + "m3.ics", t.outboxOf(remote.id)!!.oldRemoteHref)

        // 步骤 2 完成后恢复正常：此时才允许再换日历，且新 MOVE 的 old_* 指向 B
        assertTrue(real.acknowledgePushed(remote.id, "b1", URL_B + "/m3.ics", edited.updatedAtMs))
        assertNull(t.outboxOf(remote.id))
        real.move(remote.id, calC)
        val next = t.outboxOf(remote.id)!!
        assertEquals(MOVE, next.opKind)
        assertEquals(calC, next.targetCalendarId)
        assertEquals(urlC + "m3.ics", next.targetHref)
        assertEquals(CAL_B, next.oldCalendarId)
        assertEquals(URL_B + "/m3.ics", next.oldRemoteHref)
    }

    @Test
    fun clearErrorReenqueuesFailedCrossCalendarMoveStep1() {
        val master = real.upsertFromRemote(CAL_A, "series", URL_A + "series.ics", "m1", seriesMasterIcs()).event
        val exception = real.upsertFromRemote(CAL_A, "series", URL_A + "series-ex.ics", "e1", seriesExceptionIcs()).event
        real.move(master.id, CAL_B)
        val queued = t.outboxOf(exception.id)!!
        assertEquals(MOVE, queued.opKind)
        assertEquals(URL_B + "/series-ex.ics", queued.targetHref)

        // 例外的步骤 1 PUT 412：与引擎 permanentError 一致——置 ERROR、移除 outbox，但 sync_put_submissions 留有已提交的目标路径
        val submitted = checkNotNull(t.outbox.beginPut(queued, real.get(exception.id)!!, queued.targetHref!!))
        real.markError(exception.id, "远端同路径资源 UID 不一致/不可读", remoteIcs = "OTHER", remoteEtag = "x1")
        t.outbox.delete(exception.id)
        val errored = real.get(exception.id)!!
        assertEquals(SyncStatus.ERROR, errored.syncStatus)
        assertEquals(CAL_B, errored.calendarId)
        assertEquals(URL_A + "series-ex.ics", errored.remoteHref)
        assertEquals("e1", errored.etag)
        assertNull(t.outboxOf(exception.id))
        assertEquals(submitted.href, t.outbox.putSubmissionRecord(exception.id)!!.href)
        assertTrue(t.outbox.failedMoveResidues().any { it.id == exception.id })

        // 障碍消除后用户点重试：不是 UPDATE（那会把 A 端旧资源遗留），而是恢复为指向已提交目标路径的完整 MOVE
        t.tick(1000)
        val cleared = real.clearError(exception.id)
        assertEquals(SyncStatus.MODIFIED_LOCAL, cleared.syncStatus)
        assertNull(cleared.lastError)
        val reopened = t.outboxOf(exception.id)!!
        assertEquals(MOVE, reopened.opKind)
        assertEquals(CAL_B, reopened.targetCalendarId)
        assertEquals(URL_B + "/series-ex.ics", reopened.targetHref)
        assertEquals(CAL_A, reopened.oldCalendarId)
        assertEquals(URL_A + "series-ex.ics", reopened.oldRemoteHref)
        assertEquals("e1", reopened.oldEtag)
        assertFalse(reopened.isMoveCleanupOnly)
        assertTrue(reopened.nextAttemptAtMs!! <= t.now)
        // 主行不受影响
        assertEquals(MOVE, t.opOf(master.id))
        assertTrue(t.outbox.failedMoveResidues().isEmpty())
    }

    @Test
    fun siblingTargetPutPendingTracksQueuedAndFailedStep1OfCoMovedSibling() {
        val master = real.upsertFromRemote(CAL_A, "series", URL_A + "series.ics", "m1", seriesMasterIcs()).event
        val exception = real.upsertFromRemote(CAL_A, "series", URL_A + "series-ex.ics", "e1", seriesExceptionIcs()).event
        // 尚未共迁：无 MOVE ⇒ 恒为 false
        assertFalse(t.outbox.siblingTargetPutPending(master.id))

        real.move(master.id, CAL_B)
        // 两条 MOVE 都在排队：彼此的目标写入都未确认
        assertTrue(t.outbox.siblingTargetPutPending(master.id))
        assertTrue(t.outbox.siblingTargetPutPending(exception.id))

        // 主行步骤 1 完成（清理态）：例外仍在排队 ⇒ 主行必须暂缓；主行目标已确认 ⇒ 例外可以推进
        real.acknowledgeMoveStep1(master.id, "mb", URL_B + "/series.ics")
        assertTrue(t.outbox.siblingTargetPutPending(master.id))
        assertFalse(t.outbox.siblingTargetPutPending(exception.id))

        // 例外步骤 1 失败（412 → ERROR、outbox 移除、目标路径已提交但未确认）⇒ 主行仍需等待；例外自身无 MOVE ⇒ false
        val queued = t.outboxOf(exception.id)!!
        checkNotNull(t.outbox.beginPut(queued, real.get(exception.id)!!, queued.targetHref!!))
        real.markError(exception.id, "远端同路径资源 UID 不一致/不可读", remoteIcs = "OTHER", remoteEtag = "x1")
        t.outbox.delete(exception.id)
        assertTrue(t.outbox.siblingTargetPutPending(master.id))
        assertFalse(t.outbox.siblingTargetPutPending(exception.id))

        // 重试后例外重新排队（MOVE 指向已提交路径）⇒ 主行继续等待；主行目标写入已确认，例外自身不受阻塞
        real.clearError(exception.id)
        assertEquals(MOVE, t.opOf(exception.id))
        assertTrue(t.outbox.siblingTargetPutPending(master.id))
        assertFalse(t.outbox.siblingTargetPutPending(exception.id))

        // 例外步骤 1 也完成：两行都只剩步骤 2，互不阻塞
        real.acknowledgeMoveStep1(exception.id, "eb", URL_B + "/series-ex.ics")
        assertTrue(t.outboxOf(exception.id)!!.isMoveCleanupOnly)
        assertFalse(t.outbox.siblingTargetPutPending(master.id))
        assertFalse(t.outbox.siblingTargetPutPending(exception.id))
    }

    /** 分离例外共迁：例外的目标 PUT 503 时，主事件即使步骤 1 已成功也不删 A 端源资源；障碍消除后同一轮内一起清理。 */
    @Test
    fun coMovedExceptionMoveDefersSourceCleanupUntilSiblingTargetPutIsConfirmed() = runBlocking {
        val fake = FakeRadicale().also { it.start() }
        try {
            openInMemorySchema().use { db ->
                val pathA = "/user/a/"
                val pathB = "/user/b/"
                fake.addCalendar(pathA, "A")
                fake.addCalendar(pathB, "B")
                AccountRepository(db).upsert(account().copy(serverUrl = fake.baseUrl))
                val calendars = CalendarRepository(db)
                calendars.upsert(calendar(CAL_A, pathA))
                calendars.upsert(calendar(CAL_B, pathB))
                var now = instant("2026-01-10T00:00:00Z").toEpochMilli()
                val outbox = OutboxRepository(db) { now }
                val events = EventRepository(db, DefaultIcsEditor(), systemZone = utc, clock = { now }, outbox = outbox)
                val sync = DefaultSyncEngine(SimpleHttpClient(fake.baseUrl), calendars, events, outbox, zoneProvider = { utc }, clock = { now })
                val credentials = CalDavCredentials(fake.baseUrl, "user", "pass")
                fake.putResource(pathA, "series.ics", seriesMasterIcs())
                fake.putResource(pathA, "series-ex.ics", seriesExceptionIcs())
                assertFalse(sync.sync(credentials).hasProblems)
                val master = events.listByCalendar(CAL_A).single { it.recurrenceId == null }
                val exception = events.listByCalendar(CAL_A).single { it.recurrenceId != null }
                assertEquals(pathA + "series.ics", master.remoteHref)
                assertEquals(pathA + "series-ex.ics", exception.remoteHref)

                // 主事件与分离例外同事务共迁 A → B；例外的目标 PUT 回 503
                events.move(master.id, CAL_B)
                assertEquals(MOVE, outbox.get(master.id)!!.opKind)
                assertEquals(pathB + "series-ex.ics", outbox.get(exception.id)!!.targetHref)
                fake.beforeProcessing = { req ->
                    if (req.method == "PUT" && req.path == pathB + "series-ex.ics") MockResponse().setResponseCode(503) else null
                }
                fake.clearLog()
                val failed = sync.sync(credentials)

                assertEquals(1, failed.pushRetrying)
                assertEquals(0, failed.pushed)
                assertTrue(fake.requests("DELETE").isEmpty())
                assertNotNull("目标日历已有主事件", fake.resource(pathB, "series.ics"))
                assertNull("例外的目标 PUT 未成功", fake.resource(pathB, "series-ex.ics"))
                assertNotNull("源日历旧资源必须完整保留", fake.resource(pathA, "series.ics"))
                assertNotNull("源日历旧资源必须完整保留", fake.resource(pathA, "series-ex.ics"))
                val masterOp = outbox.get(master.id)!!
                assertEquals(MOVE, masterOp.opKind)
                assertTrue(masterOp.isMoveCleanupOnly)
                assertEquals(pathA + "series.ics", masterOp.oldRemoteHref)
                assertEquals("暂缓不是失败：不计尝试次数、不记错误、不进退避", 0, masterOp.attemptCount)
                assertNull(masterOp.lastError)
                assertEquals(1, outbox.get(exception.id)!!.attemptCount)
                assertTrue(outbox.siblingTargetPutPending(master.id))
                assertEquals(2, events.listByCalendar(CAL_B).count { it.uid == "series" })

                // 障碍消除后的下一轮：例外先完成步骤 1，主事件与例外在同一轮内一起清理 A 端旧资源
                fake.beforeProcessing = null
                now += 31_000
                fake.clearLog()
                val done = sync.sync(credentials)
                assertFalse(done.errors.toString(), done.hasProblems)
                assertEquals(2, done.pushed)
                assertEquals(listOf(pathA + "series-ex.ics", pathA + "series.ics"), fake.requests("DELETE").map { it.path.orEmpty() }.sorted())
                assertNull(fake.resource(pathA, "series.ics"))
                assertNull(fake.resource(pathA, "series-ex.ics"))
                assertNotNull(fake.resource(pathB, "series.ics"))
                assertNotNull(fake.resource(pathB, "series-ex.ics"))
                val rows = events.listByCalendar(CAL_B).filter { it.uid == "series" }
                assertEquals(2, rows.size)
                for (row in rows) {
                    assertEquals(SyncStatus.CLEAN, row.syncStatus)
                    assertNull(outbox.get(row.id))
                }
                assertTrue(events.listByCalendar(CAL_A).isEmpty())
                // 全组结算（两个成员的源副本都删、outbox 都清）之后共迁组记录随之删除
                assertEquals(emptyList<String>(), cohortRows(db))
            }
        } finally {
            fake.shutdown()
        }
    }

    private fun cohortRows(db: SqlDatabase): List<String> =
        db.query("SELECT member_event_id || ':' || settled FROM sync_move_cohorts ORDER BY member_event_id") { it.string(0) }

    private fun changedExceptionIcs(): String =
        vc(ve("series", ":20260107T130000Z", "DTSTAMP:20260108T000000Z", "DTEND:20260107T140000Z", "RECURRENCE-ID:20260107T100000Z", "SUMMARY:override changed by peer"))

    private class CohortFixture(val fake: FakeRadicale, val db: SqlDatabase, val sync: DefaultSyncEngine, val credentials: CalDavCredentials,
                                val outbox: OutboxRepository, val events: EventRepository, val master: Event, val exception: Event,
                                val pathA: String, val pathB: String, val advance: (Long) -> Unit)

    /**
     * 主事件 + 分离例外共迁 A → B，例外的目标 PUT 先 503 一轮（主事件已处于仅清理态、例外落后一步）；
     * 随后一轮里例外完成自己的清理并结算（源已删、outbox 已清），主事件的源预检读失败退避、仍在清理态。
     */
    private suspend fun coMovedSeriesWithSettledException(): CohortFixture {
        val fake = FakeRadicale().also { it.start() }
        val db = openInMemorySchema()
        try {
            val pathA = "/user/a/"
            val pathB = "/user/b/"
            fake.addCalendar(pathA, "A")
            fake.addCalendar(pathB, "B")
            AccountRepository(db).upsert(account().copy(serverUrl = fake.baseUrl))
            val calendars = CalendarRepository(db)
            calendars.upsert(calendar(CAL_A, pathA))
            calendars.upsert(calendar(CAL_B, pathB))
            var now = instant("2026-01-10T00:00:00Z").toEpochMilli()
            val outbox = OutboxRepository(db) { now }
            val events = EventRepository(db, DefaultIcsEditor(), systemZone = utc, clock = { now }, outbox = outbox)
            val sync = DefaultSyncEngine(SimpleHttpClient(fake.baseUrl), calendars, events, outbox, zoneProvider = { utc }, clock = { now })
            val credentials = CalDavCredentials(fake.baseUrl, "user", "pass")
            fake.putResource(pathA, "series.ics", seriesMasterIcs())
            fake.putResource(pathA, "series-ex.ics", seriesExceptionIcs())
            assertFalse(sync.sync(credentials).hasProblems)
            val master = events.listByCalendar(CAL_A).single { it.recurrenceId == null }
            val exception = events.listByCalendar(CAL_A).single { it.recurrenceId != null }
            events.move(master.id, CAL_B)
            fake.beforeProcessing = { req ->
                if (req.method == "PUT" && req.path == pathB + "series-ex.ics") MockResponse().setResponseCode(503) else null
            }
            assertEquals(1, sync.sync(credentials).pushRetrying)
            assertTrue(outbox.get(master.id)!!.isMoveCleanupOnly)
            // 下一轮例外完成自己的清理并结算；主事件的源预检这一轮读失败（503 退避），要等再下一轮才复核
            fake.beforeProcessing = { req ->
                if (req.method == "GET" && req.path == pathA + "series.ics") MockResponse().setResponseCode(503) else null
            }
            now += 31_000
            val settled = sync.sync(credentials)
            fake.beforeProcessing = null
            assertEquals(settled.errors.toString(), 1, settled.pushRetrying)
            assertEquals("只有例外这一条 outbox 结清", 1, settled.pushed)
            assertEquals(SyncStatus.CLEAN, events.get(exception.id)!!.syncStatus)
            assertNull(outbox.get(exception.id))
            assertNotNull("主事件的源副本仍在", fake.resource(pathA, "series.ics"))
            assertTrue(outbox.get(master.id)!!.isMoveCleanupOnly)
            assertEquals(setOf("${exception.id}:1", "${master.id}:0"), cohortRows(db).toSet())
            return CohortFixture(fake, db, sync, credentials, outbox, events, master, exception, pathA, pathB, advance = { now += it })
        } catch (e: Exception) {
            db.close()
            fake.shutdown()
            throw e
        }
    }

    /**
     * 同批共迁的例外先结算（源已删、outbox 已清）之后，它在目标日历的副本被他端换版，主事件下一轮才复核到：
     * 已结算成员必须留在主事件的复核集合里——主事件的源副本不删，并由主事件落下错误（例外的 outbox 已清，没有别的行会为它报错）。
     */
    @Test
    fun settledCohortMemberStillGuardsRemainingSourceCleanup() = runBlocking {
        val f = coMovedSeriesWithSettledException()
        try {
            // 两轮之间他端改掉例外的目标副本
            f.fake.beforeProcessing = { req ->
                if (req.method == "PROPFIND" && req.path == "/.well-known/caldav") {
                    f.fake.putResource(f.pathB, "series-ex.ics", changedExceptionIcs())
                }
                null
            }
            f.fake.clearLog()
            f.advance(31_000)
            val frozen = f.sync.sync(f.credentials)
            assertEquals(1, frozen.pushConflicts)
            assertEquals(0, frozen.pushed)
            assertTrue("主事件的源副本没有发出 DELETE", f.fake.requests("DELETE").isEmpty())
            assertNotNull("主事件的源副本必须保留", f.fake.resource(f.pathA, "series.ics"))
            assertEquals(changedExceptionIcs(), f.fake.resource(f.pathB, "series-ex.ics")!!.ics)
            assertEquals(SyncStatus.CLEAN, f.events.get(f.exception.id)!!.syncStatus)
            assertNull(f.outbox.get(f.exception.id))
            val masterRow = f.events.get(f.master.id)!!
            assertEquals(SyncStatus.ERROR, masterRow.syncStatus)
            assertEquals("同批迁移的成员在目标日历的副本已变化，本组源副本未删除，请核对两个日历中的副本", masterRow.lastError)
            // 主行以自己的源副本作可还原快照：还原即回到源日历的远端版本
            assertEquals(seriesMasterIcs(), masterRow.conflictRemoteIcs)
            assertEquals(f.pathA + "series.ics", masterRow.conflictRemoteHref)
            assertNotNull(f.outbox.get(f.master.id))
            // 成员键随清理态保留：已结算的例外仍在组里、主事件未结算
            assertEquals(setOf("${f.exception.id}:1", "${f.master.id}:0"), cohortRows(f.db).toSet())
        } finally {
            f.db.close()
            f.fake.shutdown()
        }
    }

    /** 同上，但换版发生在主事件复核通过之后、源 `DELETE` 被 412 否定之时：源副本复核后再次整组核对，主事件不再发第二次 `DELETE`。 */
    @Test
    fun settledCohortMemberChangeSeenAtSourceRecheckKeepsSourceWithoutSecondDelete() = runBlocking {
        val f = coMovedSeriesWithSettledException()
        try {
            f.fake.beforeProcessing = { req ->
                if (req.method == "DELETE" && req.path == f.pathA + "series.ics") {
                    f.fake.putResource(f.pathB, "series-ex.ics", changedExceptionIcs())
                    MockResponse().setResponseCode(412)
                } else {
                    null
                }
            }
            f.fake.clearLog()
            f.advance(31_000)
            val report = f.sync.sync(f.credentials)
            assertEquals(1, report.pushConflicts)
            assertEquals("同批迁移的兄弟成员的目标副本已变化，源副本未删除", f.events.get(f.master.id)!!.lastError)
            assertEquals(1, f.fake.requests("DELETE").count { it.path == f.pathA + "series.ics" })
            assertNotNull("主事件的源副本必须保留", f.fake.resource(f.pathA, "series.ics"))
            assertEquals(SyncStatus.ERROR, f.events.get(f.master.id)!!.syncStatus)
            assertNotNull(f.outbox.get(f.master.id))
            assertEquals(setOf("${f.exception.id}:1", "${f.master.id}:0"), cohortRows(f.db).toSet())
        } finally {
            f.db.close()
            f.fake.shutdown()
        }
    }

    /** 分离例外的目标 PUT 412 落 ERROR：A 端系列完整保留、全量拉取不把旧资源拉回成重复行；清障后 `clearError` 重试一齐完成。 */
    @Test
    fun coMovedExceptionStuckOnPreconditionKeepsSeriesWholeUntilRetryClearsIt() = runBlocking {
        val fake = FakeRadicale().also { it.start() }
        try {
            openInMemorySchema().use { db ->
                val pathA = "/user/a/"
                val pathB = "/user/b/"
                fake.addCalendar(pathA, "A")
                fake.addCalendar(pathB, "B")
                AccountRepository(db).upsert(account().copy(serverUrl = fake.baseUrl))
                val calendars = CalendarRepository(db)
                calendars.upsert(calendar(CAL_A, pathA))
                calendars.upsert(calendar(CAL_B, pathB))
                var now = instant("2026-01-10T00:00:00Z").toEpochMilli()
                val outbox = OutboxRepository(db) { now }
                val events = EventRepository(db, DefaultIcsEditor(), systemZone = utc, clock = { now }, outbox = outbox)
                val sync = DefaultSyncEngine(SimpleHttpClient(fake.baseUrl), calendars, events, outbox, zoneProvider = { utc }, clock = { now })
                val credentials = CalDavCredentials(fake.baseUrl, "user", "pass")
                fake.putResource(pathA, "series.ics", seriesMasterIcs())
                fake.putResource(pathA, "series-ex.ics", seriesExceptionIcs())
                assertFalse(sync.sync(credentials).hasProblems)
                val master = events.listByCalendar(CAL_A).single { it.recurrenceId == null }
                val exception = events.listByCalendar(CAL_A).single { it.recurrenceId != null }
                // 目标日历同路径被其他事件占用 ⇒ 例外的 PUT（If-None-Match: *）得到 412
                fake.putResource(pathB, "series-ex.ics", vc(ve("other", ":20260107T130000Z", "DTSTAMP:20260101T000000Z", "DTEND:20260107T140000Z", "SUMMARY:foreign")))

                events.move(master.id, CAL_B)
                val failed = sync.sync(credentials)

                assertEquals(1, failed.pushErrors)
                assertEquals(0, failed.pushed)
                assertTrue(fake.requests("DELETE").isEmpty())
                assertNotNull("主事件步骤 1 已成功", fake.resource(pathB, "series.ics"))
                assertEquals("SUMMARY:foreign", fake.resource(pathB, "series-ex.ics")!!.ics.lineSequence().single { it.startsWith("SUMMARY:") })
                assertNotNull("源日历旧资源必须完整保留", fake.resource(pathA, "series.ics"))
                assertNotNull("源日历旧资源必须完整保留", fake.resource(pathA, "series-ex.ics"))
                assertEquals(SyncStatus.ERROR, events.get(exception.id)!!.syncStatus)
                assertNull(outbox.get(exception.id))
                assertTrue(outbox.get(master.id)!!.isMoveCleanupOnly)
                assertEquals(0, outbox.get(master.id)!!.attemptCount)

                // 全量拉取：A 端尚未清理的例外旧资源不能被当作新事件拉回（ERROR 残留行计入 ownedHrefs）
                sync.sync(credentials, forceFullPull = true)
                assertEquals(2, events.listByCalendar(CAL_B).count { it.uid == "series" })
                assertTrue(events.listByCalendar(CAL_A).isEmpty())
                assertNotNull(fake.resource(pathA, "series-ex.ics"))

                // 障碍消除（占用者被移走）后用户点重试：恢复 MOVE，下一轮例外完成步骤 1 并与主事件一起清理 A 端
                fake.deleteResource(pathB, "series-ex.ics")
                sync.sync(credentials)
                val retried = events.clearError(exception.id)
                assertEquals(SyncStatus.MODIFIED_LOCAL, retried.syncStatus)
                val reopened = outbox.get(exception.id)!!
                assertEquals(MOVE, reopened.opKind)
                assertEquals(pathB + "series-ex.ics", reopened.targetHref)
                assertEquals(pathA + "series-ex.ics", reopened.oldRemoteHref)
                assertTrue(outbox.siblingTargetPutPending(master.id))

                now += 31_000
                fake.clearLog()
                val done = sync.sync(credentials)
                assertFalse(done.errors.toString(), done.hasProblems)
                assertEquals(2, done.pushed)
                assertEquals(listOf(pathA + "series-ex.ics", pathA + "series.ics"), fake.requests("DELETE").map { it.path.orEmpty() }.sorted())
                assertNull(fake.resource(pathA, "series.ics"))
                assertNull(fake.resource(pathA, "series-ex.ics"))
                assertNotNull(fake.resource(pathB, "series.ics"))
                assertEquals("SUMMARY:override", fake.resource(pathB, "series-ex.ics")!!.ics.lineSequence().single { it.startsWith("SUMMARY:") })
                assertTrue(outbox.listAll().isEmpty())
                val rows = events.listByCalendar(CAL_B).filter { it.uid == "series" }
                assertEquals(2, rows.size)
                for (row in rows) assertEquals(SyncStatus.CLEAN, row.syncStatus)
                assertTrue(events.listByCalendar(CAL_A).isEmpty())
            }
        } finally {
            fake.shutdown()
        }
    }

    /**
     * 主事件步骤 1 失败落 ERROR（outbox 已空、`sync_put_submissions` 留有已提交的目标路径）后的普通同日历编辑
     * （`update` / 显式同日历 `update` / 同日历 `move`）：以 MOVE 语义重新入队而不是指向原日历的 UPDATE，
     * 过期的提交记录随之清除；仍在等待主事件的兄弟例外不会被放行去删除源资源。
     */
    @Test
    fun editingMasterStuckOnFailedMoveStep1ReenqueuesMoveInsteadOfUpdateAndKeepsSiblingCleanupDeferred() {
        val master = real.upsertFromRemote(CAL_A, "series", "$URL_A/series.ics", "m1", seriesMasterIcs()).event
        val exception = real.upsertFromRemote(CAL_A, "series", "$URL_A/series-ex.ics", "e1", seriesExceptionIcs()).event
        real.move(master.id, CAL_B)
        // 例外的步骤 1 先成功：停在清理态等待主事件
        real.acknowledgeMoveStep1(exception.id, "eb", "$URL_B/series-ex.ics")
        assertTrue(t.outboxOf(exception.id)!!.isMoveCleanupOnly)
        assertTrue(t.outbox.siblingTargetPutPending(exception.id))

        // 与引擎 permanentError 一致：主事件置 ERROR、移除 outbox，sync_put_submissions 留有已提交的目标路径
        fun failMasterStep1(): Event {
            val queued = t.outboxOf(master.id)!!
            val submitted = checkNotNull(t.outbox.beginPut(queued, real.get(master.id)!!, queued.targetHref!!))
            real.markError(master.id, "远端同路径资源 UID 不一致/不可读", remoteIcs = "OTHER", remoteEtag = "x1")
            t.outbox.delete(master.id)
            val errored = real.get(master.id)!!
            assertEquals(SyncStatus.ERROR, errored.syncStatus)
            assertEquals(CAL_B, errored.calendarId)
            assertEquals("$URL_A/series.ics", errored.remoteHref)
            assertNull(t.outboxOf(master.id))
            assertEquals("$URL_B/series.ics", submitted.href)
            assertEquals(submitted.href, t.outbox.putSubmissionRecord(master.id)!!.href)
            return errored
        }

        val entryPoints = listOf(
            Triple("update", { _: Event -> "只改标题" }, { d: EventDraft -> real.update(master.id, d) }),
            Triple("update（显式同日历）", { _: Event -> "只改标题" }, { d: EventDraft -> real.update(master.id, d, CAL_B) }),
            Triple("move（同日历）", { before: Event -> before.summary }, { _: EventDraft -> real.move(master.id, CAL_B) }),
        )
        for ((label, expectedSummary, edit) in entryPoints) {
            val errored = failMasterStep1()
            t.tick(1000)
            val edited = edit(draftOf(errored, DefaultIcsEditor(), ZONE).copy(summary = "只改标题"))
            assertEquals(label, expectedSummary(errored), edited.summary)
            assertEquals(label, SyncStatus.MODIFIED_LOCAL, edited.syncStatus)
            assertEquals(label, CAL_B, edited.calendarId)
            assertEquals(label, "$URL_A/series.ics", edited.remoteHref)
            assertNull(label, edited.lastError)
            // 与 clearError 完全一致的 MOVE 意图：目标 = B / 已提交路径，old_* = A / 源资源 / 源 etag；绝不是指向 A 的 UPDATE
            val requeued = t.outboxOf(master.id)!!
            assertEquals(label, MOVE, requeued.opKind)
            assertEquals(label, CAL_B, requeued.targetCalendarId)
            assertEquals(label, "$URL_B/series.ics", requeued.targetHref)
            assertEquals(label, CAL_A, requeued.oldCalendarId)
            assertEquals(label, "$URL_A/series.ics", requeued.oldRemoteHref)
            assertEquals(label, errored.etag, requeued.oldEtag)
            assertFalse(label, requeued.isMoveCleanupOnly)
            assertTrue(label, requeued.nextAttemptAtMs!! <= t.now)
            // 过期的提交记录已清除：下次同步 beginPut 记录的是新编辑后的 ICS 与时间戳
            assertNull(label, t.outbox.putSubmission(master.id))
            // 等待中的例外仍被暂缓：不因主行失去 MOVE 而放行去删除 A 端
            assertTrue(label, t.outbox.siblingTargetPutPending(exception.id))
            assertTrue(label, t.outboxOf(exception.id)!!.isMoveCleanupOnly)
            assertTrue(label, t.outbox.failedMoveResidues().isEmpty())
        }
    }

    /**
     * 主事件步骤 1 遇 412 落 ERROR（例外已写入 B 停在清理态等待主事件）后不点重试、直接普通编辑主事件：outbox 仍是 MOVE；
     * 占位还在时例外的源 DELETE 绝不执行（A 端两条资源完整保留），清障后主事件以新标题 PUT 到 B 并与例外在同一轮内清理 A 端。
     */
    @Test
    fun editingMasterStuckOnPreconditionKeepsMoveIntentAndSeriesWholeUntilObstacleClears() = runBlocking {
        val fake = FakeRadicale().also { it.start() }
        try {
            openInMemorySchema().use { db ->
                val pathA = "/user/a/"
                val pathB = "/user/b/"
                fake.addCalendar(pathA, "A")
                fake.addCalendar(pathB, "B")
                AccountRepository(db).upsert(account().copy(serverUrl = fake.baseUrl))
                val calendars = CalendarRepository(db)
                calendars.upsert(calendar(CAL_A, pathA))
                calendars.upsert(calendar(CAL_B, pathB))
                var now = instant("2026-01-10T00:00:00Z").toEpochMilli()
                val outbox = OutboxRepository(db) { now }
                val events = EventRepository(db, DefaultIcsEditor(), systemZone = utc, clock = { now }, outbox = outbox)
                val sync = DefaultSyncEngine(SimpleHttpClient(fake.baseUrl), calendars, events, outbox, zoneProvider = { utc }, clock = { now })
                val credentials = CalDavCredentials(fake.baseUrl, "user", "pass")
                fake.putResource(pathA, "series.ics", seriesMasterIcs())
                fake.putResource(pathA, "series-ex.ics", seriesExceptionIcs())
                assertFalse(sync.sync(credentials).hasProblems)
                val master = events.listByCalendar(CAL_A).single { it.recurrenceId == null }
                val exception = events.listByCalendar(CAL_A).single { it.recurrenceId != null }

                // 另一客户端在 B 占用了主事件的目标路径：主事件的 PUT 得 412 落 ERROR；例外的目标路径空闲，先写入 B 停在清理态等待主事件
                val occupant = fake.putResource(
                    pathB, "series.ics",
                    vc(ve("other", ":20260106T100000Z", "DTSTAMP:20260101T000000Z", "DTEND:20260106T110000Z", "SUMMARY:foreign")),
                )
                events.move(master.id, CAL_B)
                val blocked = sync.sync(credentials)
                assertEquals(1, blocked.pushErrors)
                assertEquals(0, blocked.pushed)
                assertTrue(fake.requests("DELETE").isEmpty())
                assertNotNull(fake.resource(pathB, "series-ex.ics"))
                assertEquals(occupant.ics, fake.resource(pathB, "series.ics")!!.ics)
                assertNotNull(fake.resource(pathA, "series.ics"))
                assertNotNull(fake.resource(pathA, "series-ex.ics"))
                val errored = events.get(master.id)!!
                assertEquals(SyncStatus.ERROR, errored.syncStatus)
                assertEquals(CAL_B, errored.calendarId)
                assertEquals(pathA + "series.ics", errored.remoteHref)
                assertNull(outbox.get(master.id))
                // 被 412 明确拒绝的提交不是证据（不参与此后的认领），但留有记录可查
                val rejectedMaster = outbox.putSubmissionRecord(master.id)!!
                assertEquals(pathB + "series.ics", rejectedMaster.href)
                assertTrue(rejectedMaster.rejected)
                assertTrue(outbox.get(exception.id)!!.isMoveCleanupOnly)

                // 不点重试，直接普通编辑主事件（只改标题）：outbox 仍是 MOVE（不是指向 A 的 UPDATE），过期提交记录已清除
                now += 1000
                val edited = events.update(master.id, draftOf(events.get(master.id)!!, DefaultIcsEditor(), utc).copy(summary = "只改标题"))
                assertEquals("只改标题", edited.summary)
                assertEquals(SyncStatus.MODIFIED_LOCAL, edited.syncStatus)
                assertEquals(CAL_B, edited.calendarId)
                assertEquals(pathA + "series.ics", edited.remoteHref)
                assertNull(edited.lastError)
                val requeued = outbox.get(master.id)!!
                assertEquals(MOVE, requeued.opKind)
                assertEquals(CAL_B, requeued.targetCalendarId)
                assertEquals(pathB + "series.ics", requeued.targetHref)
                assertEquals(CAL_A, requeued.oldCalendarId)
                assertEquals(pathA + "series.ics", requeued.oldRemoteHref)
                assertEquals(errored.etag, requeued.oldEtag)
                assertFalse(requeued.isMoveCleanupOnly)
                assertNull(outbox.putSubmission(master.id))
                assertTrue(outbox.siblingTargetPutPending(exception.id))
                assertTrue(outbox.get(exception.id)!!.isMoveCleanupOnly)

                // 占位还在：主事件重做步骤 1 仍 412；例外（清理态）的源 DELETE 绝不执行，A 端两条资源完整保留
                now += 31_000
                fake.clearLog()
                val stillBlocked = sync.sync(credentials)
                assertEquals(1, stillBlocked.pushErrors)
                assertEquals(0, stillBlocked.pushed)
                assertEquals(listOf(pathB + "series.ics"), fake.requests("PUT").map { it.path.orEmpty() })
                assertTrue(fake.requests("DELETE").isEmpty())
                assertNotNull(fake.resource(pathA, "series.ics"))
                assertNotNull(fake.resource(pathA, "series-ex.ics"))
                assertEquals("SUMMARY:override", fake.resource(pathB, "series-ex.ics")!!.ics.lineSequence().single { it.startsWith("SUMMARY:") })
                assertEquals(SyncStatus.ERROR, events.get(master.id)!!.syncStatus)
                assertTrue(outbox.get(exception.id)!!.isMoveCleanupOnly)
                assertNull(outbox.get(master.id))

                // 清障（占用者被移走）后用户点重试：恢复为「继续 MOVE」
                fake.deleteResource(pathB, "series.ics")
                assertNull(fake.resource(pathB, "series.ics"))
                assertEquals(1, sync.sync(credentials).pulledDeleted)
                now += 1000
                val retried = events.clearError(master.id)
                assertEquals(SyncStatus.MODIFIED_LOCAL, retried.syncStatus)
                assertEquals("只改标题", retried.summary)
                val reopened = outbox.get(master.id)!!
                assertEquals(MOVE, reopened.opKind)
                assertFalse(reopened.isMoveCleanupOnly)
                assertEquals(CAL_B, reopened.targetCalendarId)
                assertEquals(pathB + "series.ics", reopened.targetHref)
                assertEquals(CAL_A, reopened.oldCalendarId)
                assertEquals(pathA + "series.ics", reopened.oldRemoteHref)

                // 主事件以新标题 PUT 到 B，随后与例外在同一轮内清理 A 端，双双 CLEAN 在 B
                now += 31_000
                fake.clearLog()
                val done = sync.sync(credentials)
                assertFalse(done.errors.toString(), done.hasProblems)
                assertEquals(2, done.pushed)
                assertEquals(
                    listOf(pathA + "series-ex.ics", pathA + "series.ics"),
                    fake.requests("DELETE").map { it.path.orEmpty() }.sorted(),
                )
                assertNull(fake.resource(pathA, "series.ics"))
                assertNull(fake.resource(pathA, "series-ex.ics"))
                assertEquals("SUMMARY:只改标题", fake.resource(pathB, "series.ics")!!.ics.lineSequence().single { it.startsWith("SUMMARY:") })
                assertNotNull(fake.resource(pathB, "series-ex.ics"))
                assertTrue(outbox.listAll().isEmpty())
                val rows = events.listByCalendar(CAL_B).filter { it.uid == "series" }
                assertEquals(2, rows.size)
                for (row in rows) assertEquals(SyncStatus.CLEAN, row.syncStatus)
                assertTrue(events.listByCalendar(CAL_A).isEmpty())
            }
        } finally {
            fake.shutdown()
        }
    }

    /**
     * MOVE 步骤 2 的源 DELETE 遇 412 且源资源已被远端修改（引擎置 ERROR、outbox 保留仅清理态 MOVE、目标已写入）：再换日历被拒绝，
     * SQLite 事件行与 outbox 完全不变；主行正常而随行的分离例外处于 ERROR 时，主行同样不可换日历。
     */
    @Test
    fun erroredSourceCleanupRejectsSwitchingCalendarUntilResolved() {
        val calC = "C"
        val urlC = "https://dav.example.com/cal/c/"
        t.calendars.upsert(calendar(calC, urlC))
        val remote = t.remoteEvent(uid = "m9", href = URL_A + "m9.ics", etag = "a1", draft = draft("源端待清理"))
        real.move(remote.id, CAL_B)
        t.tick(1000)
        real.acknowledgeMoveStep1(remote.id, "b1", URL_B + "m9.ics")
        assertTrue(t.outboxOf(remote.id)!!.isMoveCleanupOnly)
        // 与引擎 Step2.Conflict(permanent = false) 一致：markError 置 ERROR，仅清理态 MOVE 留在 outbox（源资源仍由本引擎负责清理），远端新内容留在 conflict_*
        real.markError(remote.id, "原日历资源已被修改，请在冲突面板处理", remoteIcs = "REMOTE-EDITED", remoteEtag = "a2")
        val errored = real.get(remote.id)!!
        assertEquals(SyncStatus.ERROR, errored.syncStatus)
        assertEquals(CAL_B, errored.calendarId)
        assertEquals(URL_B + "m9.ics", errored.remoteHref)
        assertEquals("REMOTE-EDITED", errored.conflictRemoteIcs)
        assertEquals("a2", errored.conflictRemoteEtag)
        val cleanupMove = t.outboxOf(remote.id)!!
        assertTrue(cleanupMove.isMoveCleanupOnly)
        assertEquals(CAL_A, cleanupMove.oldCalendarId)
        assertEquals(URL_A + "m9.ics", cleanupMove.oldRemoteHref)
        assertEquals("a1", cleanupMove.oldEtag)

        fun expectRejected(block: () -> Unit) {
            try {
                block()
                fail("存在未解决同步错误的行不允许换日历")
            } catch (e: IllegalStateException) {
                assertEquals("事件存在未解决的同步错误，不能更换日历", e.message)
            }
        }

        // B → C 或退回 A 都被拒绝（move / 编辑带换日历同口径）：行与 outbox 原样保留，不会把行搬到 C 却留下 A 端旧资源无人清理
        for (target in listOf(calC, CAL_A)) {
            expectRejected { real.move(remote.id, target) }
            expectRejected { real.update(remote.id, draft("试图换日历"), targetCalendarId = target) }
            assertEquals(errored, real.get(remote.id))
            assertEquals(listOf(cleanupMove), t.outbox.listAll())
            assertTrue(real.listByCalendar(calC).isEmpty())
        }

        // 主行已完成清理而随行的分离例外停在 ERROR：主行同样不可换日历
        val master = real.upsertFromRemote(CAL_A, "series", URL_A + "series.ics", "m1", seriesMasterIcs()).event
        val exception = real.upsertFromRemote(CAL_A, "series", URL_A + "series-ex.ics", "e1", seriesExceptionIcs()).event
        real.move(master.id, CAL_B)
        real.acknowledgeMoveStep1(master.id, "mb", URL_B + "series.ics")
        real.acknowledgeMoveStep1(exception.id, "eb", URL_B + "series-ex.ics")
        assertTrue(real.acknowledgePushed(master.id, "mb", URL_B + "series.ics", master.updatedAtMs))
        real.markError(exception.id, "原日历资源已被修改，请在冲突面板处理", remoteIcs = "REMOTE-EDITED", remoteEtag = "a2")
        assertEquals(SyncStatus.CLEAN, real.get(master.id)!!.syncStatus)
        assertEquals(SyncStatus.ERROR, real.get(exception.id)!!.syncStatus)
        val exceptionCleanup = t.outboxOf(exception.id)!!
        assertTrue(exceptionCleanup.isMoveCleanupOnly)
        expectRejected { real.move(master.id, calC) }
        expectRejected { real.update(master.id, draft("试图换日历"), targetCalendarId = calC) }
        assertEquals(CAL_B, real.get(master.id)!!.calendarId)
        assertEquals(SyncStatus.CLEAN, real.get(master.id)!!.syncStatus)
        assertEquals(CAL_B, real.get(exception.id)!!.calendarId)
        assertEquals(SyncStatus.ERROR, real.get(exception.id)!!.syncStatus)
        assertEquals(listOf(remote.id, exception.id), t.outbox.listAll().map { it.eventId })
        assertEquals(exceptionCleanup, t.outboxOf(exception.id))
        assertTrue(real.listByCalendar(calC).isEmpty())
    }

    /**
     * 反向系列保护：共迁 A → B 时主行源端 DELETE 遇 412 落 ERROR（仅清理态 MOVE 保留）、分离例外清理成功（CLEAN），
     * 从例外行入口 move / 带换日历的 update 到 C 同样被拒绝并整笔回滚：例外搬到 C 后主行留在 B，B 端旧资源无人清理。
     * 主行仅处于清理态 MOVE（步骤 2 尚未完成）时从例外行入口换日历同样拒绝。
     */
    @Test
    fun erroredMasterRejectsSwitchingCalendarFromDetachedException() {
        val calC = "C"
        val urlC = "https://dav.example.com/cal/c/"
        t.calendars.upsert(calendar(calC, urlC))
        val master = real.upsertFromRemote(CAL_A, "series", URL_A + "series.ics", "m1", seriesMasterIcs()).event
        val exception = real.upsertFromRemote(CAL_A, "series", URL_A + "series-ex.ics", "e1", seriesExceptionIcs()).event
        real.move(master.id, CAL_B)
        real.acknowledgeMoveStep1(master.id, "mb", URL_B + "/series.ics")
        real.acknowledgeMoveStep1(exception.id, "eb", URL_B + "/series-ex.ics")
        assertTrue(real.acknowledgePushed(exception.id, "eb", URL_B + "/series-ex.ics", real.get(exception.id)!!.updatedAtMs))
        real.markError(master.id, "原日历资源已被修改，请在冲突面板处理", remoteIcs = "REMOTE-EDITED", remoteEtag = "a2")
        assertEquals(SyncStatus.ERROR, real.get(master.id)!!.syncStatus)
        assertEquals(SyncStatus.CLEAN, real.get(exception.id)!!.syncStatus)
        val masterRow = real.get(master.id)!!
        val exceptionRow = real.get(exception.id)!!
        val masterCleanup = t.outboxOf(master.id)!!
        assertTrue(masterCleanup.isMoveCleanupOnly)
        assertNull(t.outboxOf(exception.id))

        fun expectRejected(block: () -> Unit) {
            try {
                block()
                fail("主行存在未解决同步错误时例外行不允许换日历")
            } catch (e: IllegalStateException) {
                assertEquals("事件存在未解决的同步错误，不能更换日历", e.message)
            }
        }

        expectRejected { real.move(exception.id, calC) }
        expectRejected { real.update(exception.id, draft("试图换到 C"), targetCalendarId = calC) }
        // 整笔回滚：主行 / 例外行 / outbox 原样保留，C 为空
        assertEquals(masterRow, real.get(master.id))
        assertEquals(exceptionRow, real.get(exception.id))
        assertEquals(listOf(masterCleanup), t.outbox.listAll())
        assertTrue(real.listByCalendar(calC).isEmpty())

        // 主行仅处于清理态 MOVE（目标已写入、源待删）、分离例外已清理：从例外行入口换日历同样拒绝，须先同步完成清理
        val master2 = real.upsertFromRemote(CAL_A, "series2", URL_A + "series2.ics", "m2", seriesMasterIcs().replace("series", "series2")).event
        val exception2 = real.upsertFromRemote(CAL_A, "series2", URL_A + "series2-ex.ics", "e2", seriesExceptionIcs().replace("series", "series2")).event
        real.move(master2.id, CAL_B)
        real.acknowledgeMoveStep1(master2.id, "mb", URL_B + "/series2.ics")
        real.acknowledgeMoveStep1(exception2.id, "eb", URL_B + "/series2-ex.ics")
        assertTrue(real.acknowledgePushed(exception2.id, "eb", URL_B + "/series2-ex.ics", real.get(exception2.id)!!.updatedAtMs))
        assertEquals(SyncStatus.CLEAN, real.get(exception2.id)!!.syncStatus)
        assertEquals(SyncStatus.MODIFIED_LOCAL, real.get(master2.id)!!.syncStatus)
        val pendingMaster = real.get(master2.id)!!
        val pendingException = real.get(exception2.id)!!
        val pendingCleanup = t.outboxOf(master2.id)!!
        assertTrue(pendingCleanup.isMoveCleanupOnly)
        assertNull(t.outboxOf(exception2.id))
        try {
            real.move(exception2.id, calC)
            fail("主行待清理时例外行不允许换日历")
        } catch (e: IllegalStateException) {
            assertEquals(OutboxRepository.SOURCE_CLEANUP_PENDING, e.message)
        }
        assertEquals(pendingMaster, real.get(master2.id))
        assertEquals(pendingException, real.get(exception2.id))
        assertEquals(listOf(master.id, master2.id), t.outbox.listAll().map { it.eventId })
        assertEquals(pendingCleanup, t.outboxOf(master2.id))
        assertTrue(real.listByCalendar(calC).isEmpty())
    }

    /**
     * A → B 步骤 1 成功、步骤 2 的源 DELETE 遇 412（源资源已被另一客户端修改）落 ERROR：再换日历被拒绝且 SQLite / outbox 不变。
     */
    @Test
    fun sourceCleanupConflictLeavesErrorThatRejectsSwitchingCalendarAgain() = runBlocking {
        val fake = FakeRadicale().also { it.start() }
        try {
            openInMemorySchema().use { db ->
                val pathA = "/user/a/"
                val pathB = "/user/b/"
                val pathC = "/user/c/"
                val calC = "C"
                fake.addCalendar(pathA, "A")
                fake.addCalendar(pathB, "B")
                fake.addCalendar(pathC, "C")
                AccountRepository(db).upsert(account().copy(serverUrl = fake.baseUrl))
                val calendars = CalendarRepository(db)
                calendars.upsert(calendar(CAL_A, pathA))
                calendars.upsert(calendar(CAL_B, pathB))
                calendars.upsert(calendar(calC, pathC))
                var now = instant("2026-01-10T00:00:00Z").toEpochMilli()
                val outbox = OutboxRepository(db) { now }
                val events = EventRepository(db, DefaultIcsEditor(), systemZone = utc, clock = { now }, outbox = outbox)
                val sync = DefaultSyncEngine(SimpleHttpClient(fake.baseUrl), calendars, events, outbox, zoneProvider = { utc }, clock = { now })
                val credentials = CalDavCredentials(fake.baseUrl, "user", "pass")
                fake.putResource(pathA, "m.ics", vc(ve("m", ":20260106T100000Z", "DTSTAMP:20260101T000000Z", "DTEND:20260106T110000Z", "SUMMARY:base")))
                assertFalse(sync.sync(credentials).hasProblems)
                val event = events.listByCalendar(CAL_A).single()
                val sourceEtag = event.etag

                // PUT B 成功之后、DELETE A 之前：另一客户端改了 A 端资源 ⇒ DELETE A 得 412，回查内容已不同 ⇒ ERROR（非永久）
                val editedIcs = vc(ve("m", ":20260106T100000Z", "DTSTAMP:20260101T000000Z", "DTEND:20260106T110000Z", "SUMMARY:edited-elsewhere"))
                fake.beforeProcessing = { request ->
                    if (request.method == "DELETE" && request.path == pathA + "m.ics") fake.putResource(pathA, "m.ics", editedIcs)
                    null
                }
                fake.clearLog()
                val moved = events.move(event.id, CAL_B)
                val round1 = sync.sync(credentials)
                fake.beforeProcessing = null
                assertEquals(0, round1.pushed)
                assertEquals(0, round1.pushRetrying)
                assertEquals(0, round1.pushErrors)
                assertEquals(1, round1.pushConflicts)
                assertEquals(listOf(pathB + "m.ics"), fake.requests("PUT").map { it.path.orEmpty() })
                assertEquals(listOf(pathA + "m.ics"), fake.requests("DELETE").map { it.path.orEmpty() })
                val stuck = events.get(event.id)!!
                assertEquals(SyncStatus.ERROR, stuck.syncStatus)
                assertEquals("原日历资源已被修改，请在冲突面板处理", stuck.lastError)
                assertEquals(CAL_B, stuck.calendarId)
                assertEquals(pathB + "m.ics", stuck.remoteHref)
                assertEquals(moved.icalendarData, stuck.icalendarData)
                assertEquals(editedIcs, stuck.conflictRemoteIcs)
                assertEquals(fake.resource(pathA, "m.ics")!!.etag, stuck.conflictRemoteEtag)
                assertNotEquals(sourceEtag, stuck.conflictRemoteEtag)
                // 仅清理态 MOVE 留在 outbox：pushOutbox 跳过 ERROR 行，不会在用户处理前盲目重推；ownedHrefs(A) 仍计入源资源，不会被拉回成新事件
                val cleanupMove = outbox.get(event.id)!!
                assertTrue(cleanupMove.isMoveCleanupOnly)
                assertEquals(event.id, cleanupMove.eventId)
                assertEquals(CAL_A, cleanupMove.oldCalendarId)
                assertEquals(pathA + "m.ics", cleanupMove.oldRemoteHref)
                assertEquals(sourceEtag, cleanupMove.oldEtag)
                assertEquals(listOf(cleanupMove), outbox.listAll())
                // A 端旧资源仍在、B 端已写入新副本
                assertEquals(editedIcs, fake.resource(pathA, "m.ics")!!.ics)
                assertEquals(moved.icalendarData, fake.resource(pathB, "m.ics")!!.ics)

                fun expectRejected(block: () -> Unit) {
                    try {
                        block()
                        fail("存在未解决同步错误的行不允许换日历")
                    } catch (e: IllegalStateException) {
                        assertEquals("事件存在未解决的同步错误，不能更换日历", e.message)
                    }
                }

                // 再换到 C 或退回 A 都被拒绝（编辑带换日历 / move 同口径）：行仍归 B、ERROR，outbox 仅保留清理态 MOVE
                expectRejected { events.update(event.id, draftOf(stuck, DefaultIcsEditor(), utc).copy(summary = "试图换到 C"), calC) }
                expectRejected { events.move(event.id, calC) }
                expectRejected { events.move(event.id, CAL_A) }
                assertEquals(stuck, events.get(event.id))
                assertEquals(SyncStatus.ERROR, events.get(event.id)!!.syncStatus)
                assertEquals(CAL_B, events.get(event.id)!!.calendarId)
                assertEquals(pathB + "m.ics", events.get(event.id)!!.remoteHref)
                assertEquals(listOf(cleanupMove), outbox.listAll())
                assertTrue(events.listByCalendar(calC).isEmpty())
            }
        } finally {
            fake.shutdown()
        }
    }

    /**
     * 步骤 1（目标日历 PUT）遇 412 落为 ERROR 的跨日历 MOVE 残留：目标写入从未获确认（`remote_href` 仍是源资源、
     * `sync_put_submissions` 记录着已提交的目标路径）。无论 `conflict_remote_ics` 是异构 UID 还是同 UID 的远端资源，都不能借此
     * 「还原远端版本」：否则会把仍在源日历的行标成目标日历 CLEAN、清掉提交记录，放行兄弟例外的步骤 2 源删除，把系列撕裂到两个日历。
     * 非 MOVE 的普通错误行带异构 UID 的 `conflict_remote_ics` 时同样拒绝，绝不改写事件身份。
     */
    @Test
    fun stepOneFailureResidueRejectsRestoreUntilTargetWritten() {
        val masterIcs = seriesMasterIcs().replace("series", "m7")
        val exceptionIcs = seriesExceptionIcs().replace("series", "m7")
        val master = real.upsertFromRemote(CAL_A, "m7", URL_A + "m7.ics", "a1", masterIcs).event
        val exception = real.upsertFromRemote(CAL_A, "m7", URL_A + "m7-ex.ics", "a2", exceptionIcs).event
        real.move(master.id, CAL_B)
        val movedMaster = real.get(master.id)!!
        val masterEntry = t.outboxOf(master.id)!!
        val exceptionEntry = t.outboxOf(exception.id)!!
        assertEquals(URL_B + "/m7.ics", masterEntry.targetHref)
        assertEquals(URL_B + "/m7-ex.ics", exceptionEntry.targetHref)
        // 引擎步骤 1：主行 PUT 已尝试（留下提交记录）后得 412 落为 ERROR、outbox 被出队；例外行步骤 1 成功，只待清理源端
        val submission = t.outbox.beginPut(masterEntry, movedMaster, URL_B + "/m7.ics")!!
        assertEquals(movedMaster.icalendarData, submission.ics)
        t.outbox.delete(master.id)
        real.acknowledgeMoveStep1(exception.id, "eb", URL_B + "/m7-ex.ics")
        val exceptionCleanup = t.outboxOf(exception.id)!!
        assertTrue(exceptionCleanup.isMoveCleanupOnly)
        val foreignIcs = vc(ve("unrelated-8002", ":20260106T100000Z", "DTSTAMP:20260101T000000Z", "DTEND:20260106T110000Z", "SUMMARY:foreign"))
        val sameUidIcs = vc(ve("m7", ":20260106T100000Z", "DTSTAMP:20260101T000000Z", "DTEND:20260106T110000Z", "SUMMARY:edited-elsewhere"))

        fun expectRestoreRejected(remoteIcs: String) {
            real.markError(master.id, "远端同路径资源 UID 不一致/不可读", remoteIcs = remoteIcs, remoteEtag = "x1")
            val errored = real.get(master.id)!!
            assertEquals(SyncStatus.ERROR, errored.syncStatus)
            assertEquals(remoteIcs, errored.conflictRemoteIcs)
            assertEquals("x1", errored.conflictRemoteEtag)
            assertEquals(CAL_B, errored.calendarId)
            assertEquals(URL_A + "m7.ics", errored.remoteHref)
            assertTrue(t.outbox.siblingTargetPutPending(exception.id))
            try {
                real.restoreRemoteVersion(master.id)
                fail("目标写入未获确认的 MOVE 残留不能直接还原远端版本")
            } catch (e: IllegalStateException) {
                assertEquals("迁移尚未完成目标写入，不能直接还原远端版本", e.message)
            }
            // 整笔回滚：行身份 / 内容 / 状态不变，提交记录与错误都保留，例外行的步骤 2 仍被主行残留挡住
            assertEquals(errored, real.get(master.id))
            assertEquals(movedMaster.icalendarData, real.get(master.id)!!.icalendarData)
            assertNull(t.outboxOf(master.id))
            assertEquals(submission, t.outbox.putSubmissionRecord(master.id))
            assertEquals(exceptionCleanup, t.outboxOf(exception.id))
            assertTrue(t.outbox.siblingTargetPutPending(exception.id))
            assertEquals(listOf(exception.id), t.outbox.listAll().map { it.eventId })
        }

        expectRestoreRejected(foreignIcs)
        expectRestoreRejected(sameUidIcs)

        // 非 MOVE 的普通错误行：conflict_remote_ics 带异构 UID 时同样拒绝，不改写事件身份、保留 CREATE 意图
        val created = real.create(CAL_A, draft("本地新建"))
        val createEntry = t.outboxOf(created.id)!!
        assertEquals(CREATE, createEntry.opKind)
        real.markError(created.id, "远端同路径资源 UID 不一致/不可读", remoteIcs = foreignIcs, remoteEtag = "x1")
        val erroredCreated = real.get(created.id)!!
        assertEquals(foreignIcs, erroredCreated.conflictRemoteIcs)
        try {
            real.restoreRemoteVersion(created.id)
            fail("异构 UID 的远端资源不能用来还原")
        } catch (e: IllegalStateException) {
            assertEquals("没有可还原的远端版本", e.message)
        }
        assertEquals(erroredCreated, real.get(created.id))
        assertEquals(created.uid, real.get(created.id)!!.uid)
        assertEquals(created.icalendarData, real.get(created.id)!!.icalendarData)
        assertEquals(createEntry, t.outboxOf(created.id))
        assertEquals(listOf(exception.id, created.id), t.outbox.listAll().map { it.eventId })
    }

    /**
     * 步骤 2 源端 DELETE 遇 412 后的两种用户出口：
     * 1. 「编辑后重试」：同日历编辑清除错误后仍是仅清理态 MOVE（源 A 待删、不再 PUT 目标），不能换到第三日历；再同步只重试源端 DELETE，
     *    仍冲突则回到同一 ERROR 态；
     * 2. 「还原远端版本」：行回到源日历 A（源 href / 远端 ETag / 远端 ICS），B 端步骤 1 写入的目标副本落墓碑并入队 DELETE，
     *    本地列表立刻不可见；墓碑清理完成前不能再搬回 B；下一轮同步删除 B 端副本后 A/B 均无重复行。
     */
    @Test
    fun sourceCleanupConflictRestoreReturnsToSourceAndQueuesTargetTombstone() = runBlocking {
        val fake = FakeRadicale().also { it.start() }
        try {
            openInMemorySchema().use { db ->
                val pathA = "/user/a/"
                val pathB = "/user/b/"
                val pathC = "/user/c/"
                val calC = "C"
                fake.addCalendar(pathA, "A")
                fake.addCalendar(pathB, "B")
                fake.addCalendar(pathC, "C")
                AccountRepository(db).upsert(account().copy(serverUrl = fake.baseUrl))
                val calendars = CalendarRepository(db)
                calendars.upsert(calendar(CAL_A, pathA))
                calendars.upsert(calendar(CAL_B, pathB))
                calendars.upsert(calendar(calC, pathC))
                var now = instant("2026-01-10T00:00:00Z").toEpochMilli()
                val outbox = OutboxRepository(db) { now }
                val events = EventRepository(db, DefaultIcsEditor(), systemZone = utc, clock = { now }, outbox = outbox)
                val sync = DefaultSyncEngine(SimpleHttpClient(fake.baseUrl), calendars, events, outbox, zoneProvider = { utc }, clock = { now })
                val credentials = CalDavCredentials(fake.baseUrl, "user", "pass")
                fake.putResource(pathA, "m.ics", vc(ve("m", ":20260106T100000Z", "DTSTAMP:20260101T000000Z", "DTEND:20260106T110000Z", "SUMMARY:base")))
                assertFalse(sync.sync(credentials).hasProblems)
                val event = events.listByCalendar(CAL_A).single()
                val sourceEtag = event.etag
                val editedIcs = vc(ve("m", ":20260106T100000Z", "DTSTAMP:20260101T000000Z", "DTEND:20260106T110000Z", "SUMMARY:edited-elsewhere"))
                fake.beforeProcessing = { request ->
                    if (request.method == "DELETE" && request.path == pathA + "m.ics") fake.putResource(pathA, "m.ics", editedIcs)
                    null
                }
                val moved = events.move(event.id, CAL_B)
                val round1 = sync.sync(credentials)
                fake.beforeProcessing = null
                assertEquals(0, round1.pushed)
                assertEquals(1, round1.pushConflicts)
                val stuck = events.get(event.id)!!
                assertEquals(SyncStatus.ERROR, stuck.syncStatus)
                assertEquals(pathB + "m.ics", stuck.remoteHref)
                assertEquals(editedIcs, stuck.conflictRemoteIcs)
                val sourceEtagEdited = fake.resource(pathA, "m.ics")!!.etag
                assertTrue(outbox.get(event.id)!!.isMoveCleanupOnly)

                // 1. 编辑后重试（同日历）：错误清除，仍是仅清理态 MOVE（目标 B、源 A 待删）；换到 C 被拒绝且回滚
                now += 60_000
                val edited = events.update(event.id, draftOf(stuck, DefaultIcsEditor(), utc).copy(summary = "同日历编辑"))
                assertEquals(SyncStatus.MODIFIED_LOCAL, edited.syncStatus)
                assertEquals(CAL_B, edited.calendarId)
                assertEquals(pathB + "m.ics", edited.remoteHref)
                assertNull(edited.lastError)
                val retained = outbox.get(event.id)!!
                assertTrue(retained.isMoveCleanupOnly)
                assertEquals(CAL_B, retained.targetCalendarId)
                assertEquals(CAL_A, retained.oldCalendarId)
                assertEquals(pathA + "m.ics", retained.oldRemoteHref)
                assertEquals(sourceEtag, retained.oldEtag)
                try {
                    events.move(event.id, calC)
                    fail("源日历未清理完成前不能换到第三日历")
                } catch (e: IllegalStateException) {
                    assertEquals(OutboxRepository.SOURCE_CLEANUP_PENDING, e.message)
                }
                try {
                    events.update(event.id, draftOf(edited, DefaultIcsEditor(), utc).copy(summary = "试图换到 C"), calC)
                    fail("源日历未清理完成前不能借编辑换到第三日历")
                } catch (e: IllegalStateException) {
                    assertEquals(OutboxRepository.SOURCE_CLEANUP_PENDING, e.message)
                }
                assertEquals(edited, events.get(event.id))
                assertEquals(listOf(retained), outbox.listAll())
                assertTrue(events.listByCalendar(calC).isEmpty())
                // 再同步：只重试源端 DELETE（不再 PUT 目标）。源资源仍被改过——预检 GET 已读到换版（不同强标签、正文不是配对登记的那一版），
                // 终审裁决 §3（条件 DELETE）：禁止发送已知过期的 If-Match，零 DELETE，直接以这次源 GET 落冲突 ⇒ 回到同一 ERROR 态
                now += 60_000
                fake.clearLog()
                val retry = sync.sync(credentials)
                assertEquals(0, retry.pushed)
                assertEquals(0, retry.pushErrors)
                assertEquals(1, retry.pushConflicts)
                assertTrue(fake.requests("PUT").isEmpty())
                // Round 30 修复轮 3（终审裁决 §4「预检已观测到源换版、却强制断言发出 1 次旧条件 DELETE」的同类用例）：
                // 原断言 `listOf(pathA + "m.ics") == DELETE 路径` 改为零 DELETE；源 / 目标保全与冲突快照断言全部保留
                assertTrue(fake.requests("DELETE").isEmpty())
                val stuckAgain = events.get(event.id)!!
                assertEquals(SyncStatus.ERROR, stuckAgain.syncStatus)
                assertEquals("原日历资源已被修改，请在冲突面板处理", stuckAgain.lastError)
                assertEquals(editedIcs, stuckAgain.conflictRemoteIcs)
                assertEquals(sourceEtagEdited, stuckAgain.conflictRemoteEtag)
                assertEquals(edited.icalendarData, stuckAgain.icalendarData)
                assertEquals("同日历编辑", stuckAgain.summary)
                assertEquals(moved.icalendarData, fake.resource(pathB, "m.ics")!!.ics)

                // 2. 放弃本地修改，还原远端版本：行回到源日历 A（CLEAN、源 href、远端 ETag / ICS）；B 端目标副本落墓碑并入队 DELETE
                now += 60_000
                val restored = events.restoreRemoteVersion(event.id)!!
                assertEquals(SyncStatus.CLEAN, restored.syncStatus)
                assertEquals(CAL_A, restored.calendarId)
                assertEquals(pathA + "m.ics", restored.remoteHref)
                assertEquals(sourceEtagEdited, restored.etag)
                assertEquals(editedIcs, restored.icalendarData)
                assertEquals("edited-elsewhere", restored.summary)
                assertNull(restored.conflictRemoteIcs)
                assertNull(restored.conflictRemoteEtag)
                assertNull(restored.lastError)
                assertNull(restored.deletedAtMs)
                assertNull(outbox.get(event.id))
                assertNull(outbox.putSubmission(event.id))
                assertEquals(restored, events.get(event.id))
                // 本地列表与日历视图中 B 端副本立刻不可见
                assertTrue(events.listByCalendar(CAL_B).isEmpty())
                val tombstones = events.listByCalendar(CAL_B, includeDeleted = true)
                assertEquals(listOf("m"), tombstones.map { it.uid })
                val tombstone = tombstones.single()
                assertNotEquals(event.id, tombstone.id)
                assertEquals(SyncStatus.DELETED_LOCAL, tombstone.syncStatus)
                assertNotNull(tombstone.deletedAtMs)
                assertEquals(CAL_B, tombstone.calendarId)
                assertEquals(pathB + "m.ics", tombstone.remoteHref)
                assertEquals(stuckAgain.etag, tombstone.etag)
                // 墓碑正文是备份副本 B 上最后一次获确认（已上传）的正文，而不是还原时尚未上传的本地编辑（sol Round 21 P1）
                assertEquals(moved.icalendarData, tombstone.icalendarData)
                assertEquals(fake.resource(pathB, "m.ics")!!.ics, tombstone.icalendarData)
                assertNotEquals(edited.icalendarData, tombstone.icalendarData)
                assertNull(tombstone.conflictRemoteIcs)
                assertNull(tombstone.conflictRemoteEtag)
                val queuedDelete = outbox.get(tombstone.id)!!
                assertEquals(DELETE, queuedDelete.opKind)
                assertEquals(CAL_B, queuedDelete.targetCalendarId)
                assertEquals(pathB + "m.ics", queuedDelete.oldRemoteHref)
                assertEquals(stuckAgain.etag, queuedDelete.oldEtag)
                assertEquals(listOf(queuedDelete), outbox.listAll())
                // 墓碑尚未同步清理：此时再搬回 B 会与待删副本撞路径 ⇒ 拒绝并回滚
                try {
                    events.move(event.id, CAL_B)
                    fail("目标日历的待删副本清理完成前不能搬回")
                } catch (e: IllegalStateException) {
                    assertEquals("目标日历有待删除的同名日程，请先同步完成清理", e.message)
                }
                assertEquals(restored, events.get(event.id))
                assertEquals(listOf(queuedDelete), outbox.listAll())

                // 3. 同步：只删除 B 端副本，墓碑行与 DELETE 一起消失；A 端保留还原后的唯一一行，A/B 均无重复
                now += 60_000
                fake.clearLog()
                val round2 = sync.sync(credentials)
                assertFalse(round2.hasProblems)
                assertEquals(1, round2.pushed)
                assertEquals(0, round2.pushRetrying)
                assertEquals(0, round2.pushErrors)
                assertEquals(0, round2.pushConflicts)
                assertTrue(fake.requests("PUT").isEmpty())
                assertEquals(listOf(pathB + "m.ics"), fake.requests("DELETE").map { it.path.orEmpty() })
                assertNull(fake.resource(pathB, "m.ics"))
                assertEquals(editedIcs, fake.resource(pathA, "m.ics")!!.ics)
                assertTrue(events.listByCalendar(CAL_B, includeDeleted = true).isEmpty())
                assertTrue(outbox.listAll().isEmpty())
                val rows = events.listByCalendar(CAL_A, includeDeleted = true).filter { it.uid == "m" }
                assertEquals(1, rows.size)
                assertEquals(restored, rows.single())
                assertTrue(events.listByCalendar(calC).isEmpty())
            }
        } finally {
            fake.shutdown()
        }
    }

    /**
     * 步骤 1 的目标 `PUT` 遇 412（目标路径上已有异构 UID 资源）落为 ERROR 后，远端占位资源被删除；用户不经过中间拉取、
     * 直接「清除错误 + 同步」重试：写入目标 href 前必须淘汰本地残留的过期 `CLEAN` 占位行，不得撞 `UNIQUE(calendar_id, remote_href)`；
     * 一轮内收敛（步骤 2 删除源资源），目标日历只剩迁入的这一行。
     */
    @Test
    fun retryAfterRemoteTargetRemovedEvictsStaleCleanPlaceholderInOneRound() = runBlocking {
        val fake = FakeRadicale().also { it.start() }
        try {
            openInMemorySchema().use { db ->
                val pathA = "/user/a/"
                val pathB = "/user/b/"
                fake.addCalendar(pathA, "A")
                fake.addCalendar(pathB, "B")
                AccountRepository(db).upsert(account().copy(serverUrl = fake.baseUrl))
                val calendars = CalendarRepository(db)
                calendars.upsert(calendar(CAL_A, pathA))
                calendars.upsert(calendar(CAL_B, pathB))
                var now = instant("2026-01-10T00:00:00Z").toEpochMilli()
                val outbox = OutboxRepository(db) { now }
                val events = EventRepository(db, DefaultIcsEditor(), systemZone = utc, clock = { now }, outbox = outbox)
                val sync = DefaultSyncEngine(SimpleHttpClient(fake.baseUrl), calendars, events, outbox, zoneProvider = { utc }, clock = { now })
                val credentials = CalDavCredentials(fake.baseUrl, "user", "pass")
                val baseIcs = vc(ve("m", ":20260106T100000Z", "DTSTAMP:20260101T000000Z", "DTEND:20260106T110000Z", "SUMMARY:base"))
                val foreignIcs = vc(ve("unrelated", ":20260106T100000Z", "DTSTAMP:20260101T000000Z", "DTEND:20260106T110000Z", "SUMMARY:foreign"))
                fake.putResource(pathA, "m.ics", baseIcs)
                fake.putResource(pathB, "m.ics", foreignIcs)
                assertFalse(sync.sync(credentials).hasProblems)
                val event = events.listByCalendar(CAL_A).single()
                val foreign = events.listByCalendar(CAL_B).single()
                assertEquals("unrelated", foreign.uid)
                assertEquals(SyncStatus.CLEAN, foreign.syncStatus)
                assertEquals(pathB + "m.ics", foreign.remoteHref)

                // 步骤 1：目标 B/m.ics 已被异构 UID 资源占用 ⇒ PUT 412，回查 UID 不一致 ⇒ ERROR（不可恢复），不记录异构远端版本
                val moved = events.move(event.id, CAL_B)
                val round1 = sync.sync(credentials)
                assertEquals(0, round1.pushed)
                assertEquals(0, round1.pushRetrying)
                assertEquals(1, round1.pushErrors)
                val stuck = events.get(event.id)!!
                assertEquals(SyncStatus.ERROR, stuck.syncStatus)
                assertEquals("远端同路径资源 UID 不一致/不可读", stuck.lastError)
                assertNull(stuck.conflictRemoteIcs)
                assertNull(stuck.conflictRemoteEtag)
                assertEquals(CAL_B, stuck.calendarId)
                assertEquals(pathA + "m.ics", stuck.remoteHref)
                assertNull(outbox.get(event.id))
                // 被 412 明确拒绝的提交留有记录，但已标记为「不是证据」
                assertTrue(outbox.putSubmissionRecord(event.id)!!.rejected)
                assertNull(outbox.putSubmission(event.id))
                assertEquals(foreignIcs, fake.resource(pathB, "m.ics")!!.ics)
                assertEquals(baseIcs, fake.resource(pathA, "m.ics")!!.ics)

                // 远端占位资源被删除；本地不经过中间拉取（B 端的 CLEAN 占位行仍在），直接清除错误后同步
                fake.deleteResource(pathB, "m.ics")
                assertEquals(foreign, events.get(foreign.id))
                now += 60_000
                val cleared = events.clearError(event.id)
                assertEquals(SyncStatus.MODIFIED_LOCAL, cleared.syncStatus)
                val retryMove = outbox.get(event.id)!!
                assertEquals(MOVE, retryMove.opKind)
                assertEquals(CAL_B, retryMove.targetCalendarId)
                assertEquals(pathB + "m.ics", retryMove.targetHref)
                assertEquals(CAL_A, retryMove.oldCalendarId)
                assertEquals(pathA + "m.ics", retryMove.oldRemoteHref)

                fake.clearLog()
                now += 60_000
                val round2 = sync.sync(credentials)
                assertFalse(round2.hasProblems)
                assertEquals(1, round2.pushed)
                assertEquals(0, round2.pushRetrying)
                assertEquals(0, round2.pushErrors)
                assertEquals(0, round2.pushConflicts)
                assertEquals(listOf(pathB + "m.ics"), fake.requests("PUT").map { it.path.orEmpty() })
                assertEquals(listOf(pathA + "m.ics"), fake.requests("DELETE").map { it.path.orEmpty() })
                val done = events.get(event.id)!!
                assertEquals(SyncStatus.CLEAN, done.syncStatus)
                assertEquals(CAL_B, done.calendarId)
                assertEquals(pathB + "m.ics", done.remoteHref)
                assertEquals(fake.resource(pathB, "m.ics")!!.etag, done.etag)
                assertNull(done.lastError)
                assertNull(done.conflictRemoteIcs)
                // 过期 CLEAN 占位行在写入目标 href 前被淘汰：B 只剩迁入的这一行，A 无残留，无 UNIQUE 冲突
                assertEquals(listOf(event.id), events.listByCalendar(CAL_B, includeDeleted = true).map { it.id })
                assertTrue(events.listByCalendar(CAL_A, includeDeleted = true).isEmpty())
                assertTrue(outbox.listAll().isEmpty())
                assertNull(outbox.putSubmission(event.id))
                assertNull(fake.resource(pathA, "m.ics"))
                assertEquals(moved.icalendarData, fake.resource(pathB, "m.ics")!!.ics)
                assertEquals(done.icalendarData, moved.icalendarData)
            }
        } finally {
            fake.shutdown()
        }
    }

    /**
     * 升级前（旧版引擎在步骤 2 源 DELETE 遇 412 后删除 outbox）遗留的行：事件已切到 B 且 `remote_href` 指向 B，
     * `sync_put_submissions` 仍存着步骤 1 对 B 的目标路径、`sync_outbox` 为空，而 `conflict_remote_*` 保留的是 A 端版本。
     * 新版必须识别为不可直接写回当前日历的遗留冲突：`canRestoreRemoteVersion == false` 且 `restoreRemoteVersion` 拒绝把 A 的内容/ETag
     * 写到 B 端 href 并标成 CLEAN。
     */
    @Test
    fun legacyUpgradedStep2ErrorWithPutSubmissionRejectsCorruptRestore() {
        val remote = t.remoteEvent(uid = "legacy-step2", href = URL_A + "legacy-step2.ics", etag = "a1", draft = draft("源版"))
        real.move(remote.id, CAL_B)
        val queued = t.outboxOf(remote.id)!!
        val targetHref = queued.targetHref!!
        checkNotNull(t.outbox.beginPut(queued, real.get(remote.id)!!, targetHref))
        real.acknowledgeMoveStep1(remote.id, "b1", targetHref, real.get(remote.id)!!.updatedAtMs)
        val sourceEdited = t.remoteIcs(draft("A端他人改写"), remote.uid)
        real.markError(remote.id, "原日历资源已被修改，请在冲突面板处理", remoteIcs = sourceEdited, remoteEtag = "a2")
        // 模拟旧版引擎删除 cleanup-only MOVE outbox，留下 sync_put_submissions.href == remote_href
        t.outbox.delete(remote.id)

        val stuck = real.get(remote.id)!!
        assertEquals(CAL_B, stuck.calendarId)
        assertEquals(targetHref, stuck.remoteHref)
        assertNull(t.outboxOf(remote.id))
        assertEquals(targetHref, t.outbox.putSubmissionRecord(remote.id)!!.href)
        assertFalse(real.canRestoreRemoteVersion(stuck))

        try {
            real.restoreRemoteVersion(stuck.id)
            fail("升级前遗留的无源清理记录行不得直接将 A 端快照写到 B 端 href")
        } catch (e: IllegalStateException) {
            assertEquals("原日历清理记录已丢失，不能直接将原日历版本还原到当前日历", e.message)
        }
        assertEquals(stuck, real.get(remote.id))
        assertEquals(targetHref, t.outbox.putSubmissionRecord(remote.id)!!.href)
        assertTrue(t.outbox.listAll().isEmpty())
    }

    @Test
    fun listRecoveryItemsIncludesErrorTombstonesWhileListConflictsStaysConflictOnly() {
        val clean = t.remoteEvent(uid = "c-ok", href = URL_A + "ok.ics", etag = "e1", draft = draft("ok"))
        val conflict = t.remoteEvent(uid = "c-conf", href = URL_A + "conf.ics", etag = "e2", draft = draft("local"))
        t.events.update(conflict.id, draft("local edit"))
        t.events.upsertFromRemote(CAL_A, "c-conf", URL_A + "conf.ics", "e3", t.remoteIcs(draft("remote edit"), "c-conf"))
        val tomb = t.remoteEvent(uid = "c-tomb", href = URL_B + "tomb.ics", etag = "b1", draft = draft("tomb"))
        t.events.delete(tomb.id)
        t.events.markError(tomb.id, "远端已被修改", tomb.icalendarData, "b2")
        t.outbox.delete(tomb.id)

        assertEquals(listOf(conflict.id), t.events.listConflicts().map { it.id })
        assertEquals(setOf(conflict.id, tomb.id), t.events.listRecoveryItems().map { it.id }.toSet())
        assertEquals(SyncStatus.CLEAN, t.events.get(clean.id)!!.syncStatus)
    }

    @Test
    fun recoveryPriorityPlacesActionableItemsBeforeUnrecoverable403TombstoneAndTombstoneGuardIgnoresUnrelatedCalendar() {
        val calC = "C"
        val calD = "D"
        val calE = "E"
        val urlC = "https://dav.example.com/cal/c/"
        val urlD = "https://dav.example.com/cal/d/"
        val urlE = "https://dav.example.com/cal/e/"
        t.calendars.upsert(calendar(calC, urlC))
        t.calendars.upsert(calendar(calD, urlD))
        t.calendars.upsert(calendar(calE, urlE))

        // 先产生无远端快照的 403 删除墓碑（较早时间戳），再产生带远端快照的 412 删除墓碑（较晚时间戳）
        val tomb403 = t.remoteEvent(uid = "t-403", href = URL_B + "t403.ics", etag = "e1", draft = draft("403"))
        t.events.delete(tomb403.id)
        t.events.markError(tomb403.id, "403", remoteIcs = null, remoteEtag = null)
        t.outbox.delete(tomb403.id)
        t.tick(5000)

        val tomb412 = t.remoteEvent(uid = "t-412", href = URL_B + "t412.ics", etag = "e2", draft = draft("412"))
        t.events.delete(tomb412.id)
        t.events.markError(tomb412.id, "远端已被修改", remoteIcs = tomb412.icalendarData, remoteEtag = "e2-new")
        t.outbox.delete(tomb412.id)
        // 可恢复的 412 墓碑必须排在无快照的 403 墓碑之前
        assertEquals(listOf(tomb412.id, tomb403.id), t.events.listRecoveryItems().map { it.id })

        // B 的待删墓碑 + D -> E 的同 UID 独立事件在 Step 1 落 ERROR：D->E 从未涉及 B，不得阻塞 B 的墓碑清理
        val masterTomb = t.remoteEvent(uid = "shared-uid", href = URL_B + "b-copy.ics", etag = "b1", draft = draft("B副本"))
        t.events.delete(masterTomb.id)
        val unrelated = t.remoteEvent(uid = "shared-uid", href = urlD + "d.ics", etag = "d1", draft = draft("D事件"))
        t.events.move(unrelated.id, calE)
        val unrelatedOp = t.outboxOf(unrelated.id)!!
        checkNotNull(t.outbox.beginPut(unrelatedOp, t.events.get(unrelated.id)!!, unrelatedOp.targetHref!!))
        t.events.markError(unrelated.id, "远端同路径资源 UID 不一致/不可读")
        t.outbox.delete(unrelated.id)

        assertFalse(t.outbox.siblingTargetPutPending(masterTomb.id))
    }

    @Test
    fun atomicPushErrorAndRecordFailureRejectStaleTargetCalendar() {
        val calC = "C"
        t.calendars.upsert(calendar(calC, "https://dav.example.com/cal/c/"))
        val remote = t.remoteEvent(uid = "cas-1", href = URL_A + "cas.ics", etag = "a1", draft = draft("cas"))
        t.events.move(remote.id, CAL_B)
        // 已改到 C 时，B 的永久错误与退避写入均不得作用到当前 C 行
        t.events.move(remote.id, calC)
        assertFalse(t.events.markPermanentPushError(remote.id, "403", expectedTargetCalendarId = CAL_B))
        assertFalse(t.outbox.recordFailure(remote.id, "503", 1, t.now + 30_000L, expectedTargetCalendarId = CAL_B))
        val current = t.events.get(remote.id)!!
        assertEquals(SyncStatus.MODIFIED_LOCAL, current.syncStatus)
        assertEquals(calC, current.calendarId)
        val currentOp = t.outboxOf(remote.id)!!
        assertEquals(calC, currentOp.targetCalendarId)
        assertEquals(0, currentOp.attemptCount)
    }

    @Test
    fun recoveryPriorityPlacesVisibleEditableAheadOfHiddenReadonlyAndOwnershipDistinguishesPathCase() {
        val calWorkUpper = "WorkUpper"
        val calWorkLower = "workLower"
        val calTarget = "Target"
        t.calendars.upsert(calendar(calWorkUpper, "https://dav.example.com/user/Work/"))
        t.calendars.upsert(calendar(calWorkLower, "https://dav.example.com/user/work/"))
        t.calendars.upsert(calendar(calTarget, "https://dav.example.com/user/target/"))

        // 在 CAL_A（随后隐藏）先产生带快照的 412 墓碑，然后在可交互的 CAL_B 产生第二个 412 墓碑
        val hiddenTomb = t.remoteEvent(uid = "h-1", href = URL_A + "h1.ics", etag = "a1", draft = draft("隐藏墓碑"))
        t.events.delete(hiddenTomb.id)
        t.events.markError(hiddenTomb.id, "412", hiddenTomb.icalendarData, "a2")
        t.outbox.delete(hiddenTomb.id)
        t.calendars.updateLocalFlags(CAL_A, isVisible = false, isLocalReadonly = false, localColor = null)
        t.tick(5000)

        val visibleTomb = t.remoteEvent(calendarId = CAL_B, uid = "v-1", href = URL_B + "v1.ics", etag = "b1", draft = draft("可见墓碑"))
        t.events.delete(visibleTomb.id)
        t.events.markError(visibleTomb.id, "412", visibleTomb.icalendarData, "b2")
        t.outbox.delete(visibleTomb.id)

        assertEquals(listOf(visibleTomb.id, hiddenTomb.id), t.events.listRecoveryItems().map { it.id })

        // /user/Work/ 与 /user/work/ 大小写不同是两个独立集合：/user/work/ → target 的 ERROR 不得阻拦 /user/Work/ 墓碑
        val workTomb = t.remoteEvent(calendarId = calWorkUpper, uid = "case-uid", href = "https://dav.example.com/user/Work/case.ics", etag = "w1", draft = draft("W"))
        t.events.delete(workTomb.id)
        val other = t.remoteEvent(calendarId = calWorkLower, uid = "case-uid", href = "https://dav.example.com/user/work/case.ics", etag = "l1", draft = draft("L"))
        t.events.move(other.id, calTarget)
        val op = t.outboxOf(other.id)!!
        checkNotNull(t.outbox.beginPut(op, t.events.get(other.id)!!, op.targetHref!!))
        t.events.markPermanentPushError(other.id, "412", expectedTargetCalendarId = calTarget)
        assertFalse(t.outbox.siblingTargetPutPending(workTomb.id))
    }
}
