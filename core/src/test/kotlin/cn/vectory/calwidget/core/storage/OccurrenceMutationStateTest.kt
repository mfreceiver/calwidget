package cn.vectory.calwidget.core.storage

import cn.vectory.calwidget.core.domain.AlarmId
import cn.vectory.calwidget.core.domain.AlarmIdCodec
import cn.vectory.calwidget.core.domain.CalendarProjection
import cn.vectory.calwidget.core.domain.WidgetAgendaProjector
import cn.vectory.calwidget.core.domain.agendaGroups
import cn.vectory.calwidget.core.ical.DefaultIcsEditor
import cn.vectory.calwidget.core.domain.FiredKeyCodec
import cn.vectory.calwidget.core.domain.ReminderPlanner
import cn.vectory.calwidget.core.model.Event
import cn.vectory.calwidget.core.model.OutboxOpKind
import cn.vectory.calwidget.core.model.RecurrencePreset
import cn.vectory.calwidget.core.model.RruleEdit
import cn.vectory.calwidget.core.model.SyncStatus
import cn.vectory.calwidget.core.series.DefaultOccurrenceIdCodec
import cn.vectory.calwidget.core.series.ExpansionBudget
import cn.vectory.calwidget.core.series.OccurrenceId
import cn.vectory.calwidget.core.series.RecurrenceSlot
import cn.vectory.calwidget.core.series.ResolveResult
import cn.vectory.calwidget.core.series.SeriesKey
import cn.vectory.calwidget.core.series.StopReason
import cn.vectory.calwidget.core.sync.CalDavCredentials
import cn.vectory.calwidget.core.sync.DefaultSyncEngine
import cn.vectory.calwidget.core.sync.FakeRadicale
import cn.vectory.calwidget.core.sync.SeriesRemovalBlock
import cn.vectory.calwidget.core.sync.SeriesRemovalBlockReason
import cn.vectory.calwidget.core.sync.SimpleHttpClient
import cn.vectory.calwidget.core.sync.SyncIssueKind
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import org.junit.Assert.*
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId

class OccurrenceMutationStateTest {
    @Test
    fun outOfRangeLegacyMillisecondsExpireBeforeExpansion() {
        openInMemorySchema().use { db ->
            seedSnapshotCalendars(db)
            val event = snapshotEvents(db).upsertFromRemote(CAL_A, "series", "/a/series.ics", "1",
                vc(ve("series", ":20260106T100000Z", "RRULE:FREQ=DAILY;COUNT=1"))).event
            val repo = DefaultSeriesRepository(db)
            val start = instant("2026-01-06T10:00:00Z").toEpochMilli()
            val zone = ZoneId.of("America/New_York")
            for (extreme in listOf(Long.MIN_VALUE, Long.MAX_VALUE)) {
                for (ref in listOf(LegacyOccurrenceRef(event.id, extreme), LegacyOccurrenceRef(event.id, start, targetStartMs = extreme))) {
                    assertEquals(LegacyResolveResult.Expired, repo.resolveLegacy(ref, zone, ExpansionBudget(0, 0)))
                }
            }
        }
    }

    @Test
    fun floatingRidWithAbsoluteStartCannotVerifyAnOldInstantFiredKey() {
        openInMemorySchema().use { db ->
            seedSnapshotCalendars(db)
            val events = snapshotEvents(db)
            val start = instant("2026-01-06T10:00:00Z")
            val due = start.minusSeconds(900)
            val alarm = "BEGIN:VALARM\r\nACTION:DISPLAY\r\nTRIGGER:-PT15M\r\nEND:VALARM"
            fun save(rid: String, etag: String) = events.upsertFromRemote(CAL_A, "u", "/a/u.ics", etag, vc(
                ve("u", ":20260106T100000Z", "RRULE:FREQ=DAILY;COUNT=1"),
                ve("u", ":20260106T100000Z", "RECURRENCE-ID:$rid", alarm),
            )).event
            val event = save("20260106T100000", "1")
            FiredReminderRepository(db).markFired("${event.id}|$start|15", due.toEpochMilli())
            val repo = DefaultSeriesRepository(db)
            val window = snapshotWindow("2026-01-06", "2026-01-07")
            val floating = repo.query(window, utc, snapshotBudget)
            val id = OccurrenceId.Recurring(SeriesKey(CAL_A, "u"), RecurrenceSlot.ExactInstant(start))
            assertEquals(id, floating.occurrences.items.single().id)
            assertEquals(id, ReminderPlanner.plan(due, utc, floating).single().id.occurrenceId)
            assertTrue(floating.verifiedLegacyFired.isEmpty())
            save("20260106T100000Z", "2")
            val absolute = repo.query(window, utc, snapshotBudget)
            assertEquals(id, absolute.occurrences.items.single().id)
            assertEquals(1, absolute.verifiedLegacyFired.size)
        }
    }

    @Test
    fun oldSourceAndFinalStartUnionIsAmbiguousUntilTargetDisambiguates() {
        openInMemorySchema().use { db ->
            seedSnapshotCalendars(db)
            val events = snapshotEvents(db)
            val event = events.upsertFromRemote(CAL_A, "switch", "/a/switch.ics", "1", vc(
                ve("switch", ":20260105T100000Z", "RRULE:FREQ=DAILY;COUNT=2"),
                ve("switch", ":20260106T100000Z", "RECURRENCE-ID:20260105T100000Z", "SUMMARY:after"),
                ve("switch", ":20260105T100000Z", "RECURRENCE-ID:20260106T100000Z", "SUMMARY:before"),
            )).event
            val repo = DefaultSeriesRepository(db)
            val first = instant("2026-01-05T10:00:00Z")
            val second = instant("2026-01-06T10:00:00Z")
            val ref = LegacyOccurrenceRef(event.id, first.toEpochMilli())
            assertEquals(LegacyResolveResult.Expired, repo.resolveLegacy(ref, utc, snapshotBudget))
            val found = repo.resolveLegacy(ref.copy(targetStartMs = second.toEpochMilli()), utc, snapshotBudget) as LegacyResolveResult.Found
            assertEquals(OccurrenceId.Recurring(SeriesKey(CAL_A, "switch"), RecurrenceSlot.ExactInstant(first)),
                (found.detail.result as ResolveResult.Found).occurrence.id)
            assertEquals(mapOf(event.id to event), found.detail.expectedRows)
            assertEquals("FREQ=DAILY;COUNT=2", found.detail.masterRrule)
            assertTrue(repo.resolveLegacy(LegacyOccurrenceRef(event.id), utc, snapshotBudget) is LegacyResolveResult.SeriesSummary)
            assertEquals(LegacyResolveResult.Indeterminate(StopReason.STEPS),
                repo.resolveLegacy(ref, utc, ExpansionBudget(0, 10_000)))
        }
    }

    @Test
    fun oldFloatingStartExpiresWhenAnotherSlotCouldHaveUsedTheHistoricalDeviceZone() {
        openInMemorySchema().use { db ->
            seedSnapshotCalendars(db)
            val events = snapshotEvents(db)
            val event = events.upsertFromRemote(CAL_A, "float", "/a/float.ics", "1",
                vc(ve("float", ":20260106T100000", "RRULE:FREQ=HOURLY;COUNT=2"))).event
            val repo = DefaultSeriesRepository(db)
            val start = instant("2026-01-06T10:00:00Z").toEpochMilli()
            assertEquals(LegacyResolveResult.Expired,
                repo.resolveLegacy(LegacyOccurrenceRef(event.id, start), utc, snapshotBudget))
        }
    }

    @Test
    fun oldApiaMidnightNeedsExplicitAllDayDate() {
        openInMemorySchema().use { db ->
            seedSnapshotCalendars(db)
            val events = snapshotEvents(db)
            val event = events.upsertFromRemote(CAL_A, "apia", "/a/date.ics", "1",
                vc(ve("apia", ";VALUE=DATE:20111230", "RRULE:FREQ=DAILY;COUNT=2"))).event
            val repo = DefaultSeriesRepository(db)
            val zone = ZoneId.of("Pacific/Apia")
            val day = LocalDate.parse("2011-12-30")
            val midnight = day.atStartOfDay(zone).toInstant().toEpochMilli()
            assertEquals(LegacyResolveResult.Expired, repo.resolveLegacy(LegacyOccurrenceRef(event.id, midnight), zone, snapshotBudget))
            val explicit = repo.resolveLegacy(LegacyOccurrenceRef(event.id, midnight, day.toEpochDay()), zone, snapshotBudget)
                as LegacyResolveResult.Found
            assertEquals(RecurrenceSlot.CivilDate(day), ((explicit.detail.result as ResolveResult.Found).occurrence.id as OccurrenceId.Recurring).originalSlot)
        }
    }

    @Test
    fun firedProofChecksBothGenerationsAndRejectsDuplicateOrChangedAlarms() {
        openInMemorySchema().use { db ->
            seedSnapshotCalendars(db)
            val fired = FiredReminderRepository(db)
            val events = snapshotEvents(db)
            fun alarm(trigger: String) = "BEGIN:VALARM\r\nACTION:DISPLAY\r\nTRIGGER$trigger\r\nEND:VALARM"
            fun put(uid: String, vararg alarms: String): Event =
                events.upsertFromRemote(CAL_A, uid, "/a/$uid.ics", "1",
                    vc(ve(uid, ";VALUE=DATE:20260106", "RRULE:FREQ=DAILY;COUNT=1", *alarms))).event
            val published = put("published", alarm(":PT9H"))
            val candidate = put("candidate", alarm(":PT9H"))
            val ambiguous = put("ambiguous", alarm(":PT9H"), alarm(":PT9H"))
            val changed = put("changed", alarm(";VALUE=DATE-TIME:20260106T085000Z"))
            val day = "2026-01-06"
            val midnight = "${day}T00:00:00Z"
            val due = instant("${day}T09:00:00Z")
            fired.markFired("${published.id}|$midnight|-540", due.toEpochMilli())
            fired.markFired("${candidate.id}|$day|540", due.toEpochMilli())
            fired.markFired("${ambiguous.id}|$day|540", due.toEpochMilli())
            fired.markFired("${changed.id}|$day|abs", instant("${day}T08:00:00Z").toEpochMilli())
            val repo = DefaultSeriesRepository(db)
            val read = repo.query(snapshotWindow(day, "2026-01-07"), utc, snapshotBudget)
            val expected = read.occurrences.items.filter { it.ownerEvent.id in setOf(published.id, candidate.id) }.map {
                val alarm = it.effective.alarms.single()
                FiredKeyCodec.encode(AlarmId(it.id, alarm.index, alarm.trigger), due)
            }.toSet()
            assertEquals(2, expected.size)
            assertEquals(expected, read.verifiedLegacyFired)
            assertEquals(3, ReminderPlanner.plan(instant("${day}T07:00:00Z"), utc, read).size)
            val subject = read.occurrences.items.single { it.ownerEvent.id == candidate.id }
            val detail = repo.lookup(subject.id, utc, snapshotBudget)
            assertEquals(1, detail.verifiedLegacyFired.size)
            assertTrue(read.verifiedLegacyFired.containsAll(detail.verifiedLegacyFired))
        }
    }

    @Test
    fun firedUniquenessIncludesMovedCandidateOutsideProjectionWindow() {
        openInMemorySchema().use { db ->
            seedSnapshotCalendars(db)
            val events = snapshotEvents(db)
            val alarm = "BEGIN:VALARM\r\nACTION:DISPLAY\r\nTRIGGER:-PT15M\r\nEND:VALARM"
            val absolute = "BEGIN:VALARM\r\nACTION:DISPLAY\r\nTRIGGER;VALUE=DATE-TIME:20260105T094500Z\r\nEND:VALARM"
            val event = events.upsertFromRemote(CAL_A, "switch", "/a/switch.ics", "1", vc(
                ve("switch", ":20260105T100000Z", "RRULE:FREQ=DAILY;COUNT=2"),
                ve("switch", ":20270106T100000Z", "RECURRENCE-ID:20260105T100000Z", absolute),
                ve("switch", ":20260105T100000Z", "RECURRENCE-ID:20260106T100000Z", absolute, alarm),
            )).event
            FiredReminderRepository(db).markFired("${event.id}|2026-01-05T10:00:00Z|abs", instant("2026-01-05T09:45:00Z").toEpochMilli())
            val read = DefaultSeriesRepository(db).query(snapshotWindow("2026-01-05", "2026-01-06"), utc, snapshotBudget)
            assertEquals(1, read.occurrences.items.size)
            assertTrue(read.verifiedLegacyFired.isEmpty())
        }
    }
    @Test
    fun deleteSingleReindexesMultiUidResourceAndRemovesLosingMaster() {
        openInMemorySchema().use { db ->
            seedWritable(db)
            val events = snapshotEvents(db)
            val multi = events.upsertFromRemote(CAL_A, "single", "/a/multi.ics", "1", vc(
                ve("single", ":20260106T100000Z", "SEQUENCE:2"),
                ve("other", ":20260107T100000Z", "X-UNKNOWN:保留", "RDATE:20260108T100000Z"),
            )).event
            val loser = events.upsertFromRemote(CAL_A, "single", "/a/loser.ics", "2",
                vc(ve("single", ":20260106T100000Z", "SEQUENCE:1"))).event
            val repo = DefaultSeriesRepository(db)
            val id = OccurrenceId.Single(SeriesKey(CAL_A, "single"))
            val detail = repo.lookup(id, utc, snapshotBudget)
            val now = instant("2026-01-05T00:00:00Z")
            assertEquals(MutationResult.Applied, repo.deleteSingle(id, detail.expectedRows, utc, now))
            assertEquals(ResolveResult.Absent, repo.lookup(id, utc, snapshotBudget).result)
            val remaining = events.get(multi.id)!!
            assertEquals("other", remaining.uid)
            assertEquals(multi.remoteHref, remaining.remoteHref)
            assertEquals(multi.etag, remaining.etag)
            assertEquals(instant("2026-01-07T10:00:00Z").toEpochMilli(), remaining.startEpochMs)
            assertTrue(remaining.hasRdate)
            assertTrue(remaining.icalendarData.contains("X-UNKNOWN:保留"))
            val outbox = OutboxRepository(db)
            assertEquals(OutboxOpKind.UPDATE, outbox.get(multi.id)?.opKind)
            assertEquals(OutboxOpKind.DELETE, outbox.get(loser.id)?.opKind)
        }
    }

    @Test
    fun deleteThisKeepsPendingCreateAndQueuesUpdateForBoundMaster() {
        openInMemorySchema().use { db ->
            seedWritable(db)
            val createdAt = instant("2026-01-05T00:00:00Z")
            val now = createdAt.plusSeconds(10)
            val rows = EventRepository(db, DefaultIcsEditor(), utc, clock = { createdAt.toEpochMilli() })
            val local = rows.create(CAL_A, timed(
                "每日", instant("2026-01-05T02:00:00Z"),
                recurrence = RruleEdit.Preset(RecurrencePreset(RecurrencePreset.Freq.DAILY)),
            ))
            val bound = rows.upsertFromRemote(CAL_A, "bound", "/a/bound.ics", "etag", vc(
                ve("bound", ":20260105T020000Z", "RRULE:FREQ=DAILY;COUNT=3"),
            )).event
            val repo = DefaultSeriesRepository(db)
            val outbox = OutboxRepository(db)
            for ((before, status, op) in listOf(
                Triple(local, SyncStatus.NEW_LOCAL, OutboxOpKind.CREATE),
                Triple(bound, SyncStatus.MODIFIED_LOCAL, OutboxOpKind.UPDATE),
            )) {
                val id = recurring(before.uid, "2026-01-06T02:00:00Z")
                val detail = repo.lookup(id, utc, snapshotBudget)
                assertTrue(detail.result is ResolveResult.Found)
                assertEquals(MutationResult.Applied, repo.deleteThis(id, detail.expectedRows, utc, now))
                assertEquals(ResolveResult.Absent, repo.lookup(id, utc, snapshotBudget).result)
                assertTrue(repo.lookup(recurring(before.uid, "2026-01-05T02:00:00Z"), utc, snapshotBudget)
                    .result is ResolveResult.Found)

                val saved = requireNotNull(rows.get(before.id))
                assertTrue(saved.icalendarData.contains("EXDATE:20260106T020000Z"))
                assertEquals(before.rrule, saved.rrule)
                assertEquals(status, saved.syncStatus)
                assertEquals(op, outbox.get(saved.id)?.opKind)
                assertEquals(now.toEpochMilli(), saved.updatedAtMs)
            }
        }
    }

    @Test
    fun deleteThisExcludesFoldedRdateAndKeepsTheOriginalStart() {
        openInMemorySchema().use { db ->
            seedWritable(db)
            val rows = snapshotEvents(db)
            val master = rows.upsertFromRemote(CAL_A, "rdate", "/a/rdate.ics", "etag", vc(
                ve("rdate", ":20260101T100000Z", "RD\r\n ATE:20260102T100000Z"),
            )).event
            assertTrue(master.hasRdate)
            assertNull(master.rrule)
            val repo = DefaultSeriesRepository(db)
            val window = snapshotWindow("2026-01-01", "2026-01-03")
            val first = recurring(master.uid, "2026-01-01T10:00:00Z")
            val extra = recurring(master.uid, "2026-01-02T10:00:00Z")
            assertEquals(listOf(first, extra), repo.query(window, utc, snapshotBudget).occurrences.items.map { it.id })
            val detail = repo.lookup(extra, utc, snapshotBudget)
            assertEquals(MutationResult.Applied,
                repo.deleteThis(extra, detail.expectedRows, utc, instant("2026-01-01T00:00:00Z")))
            assertEquals(ResolveResult.Absent, repo.lookup(extra, utc, snapshotBudget).result)
            assertEquals(listOf(first), repo.query(window, utc, snapshotBudget).occurrences.items.map { it.id })
            val saved = requireNotNull(rows.get(master.id))
            assertTrue(saved.icalendarData.contains("DTSTART:20260101T100000Z"))
            assertTrue(saved.icalendarData.contains("EXDATE:20260102T100000Z"))
        }
    }

    @Test
    fun deleteThisUsesOriginalOverlapInstantAndRemovesAllMatchingRidVersions() {
        openInMemorySchema().use { db ->
            seedWritable(db)
            val events = snapshotEvents(db)
            val first = "20261101T053000Z"
            val second = "20261101T063000Z"
            fun master(seq: Int) = ve("dst", ";TZID=America/New_York:20261101T013000",
                "RDATE:$second", "SEQUENCE:$seq", "X-MASTER:preserved")
            fun detached(rid: String, seq: Int) =
                ve("dst", ":20261102T160000Z", "RECURRENCE-ID:$rid", "SEQUENCE:$seq")
            val winner = events.upsertFromRemote(CAL_A, "dst", "/a/winner.ics", "1", vc(
                master(3), detached(second, 5), detached(second, 4), detached(first, 1),
            )).event
            val loser = events.upsertFromRemote(CAL_A, "dst", "/a/loser.ics", "2", vc(master(2))).event
            val detached = events.upsertFromRemote(CAL_A, "dst", "/a/detached.ics", "3", vc(detached(second, 6))).event
            val repo = DefaultSeriesRepository(db)
            val id = recurring("dst", "2026-11-01T06:30:00Z")
            val zone = ZoneId.of("America/New_York")
            val window = snapshotWindow("2026-11-01", "2026-11-04", zone)
            val before = repo.query(window, zone, snapshotBudget).occurrences.items.associate { it.id to it.span }
            val detail = repo.lookup(id, zone, snapshotBudget)
            assertEquals(detached.id, (detail.result as ResolveResult.Found).occurrence.ownerEvent.id)
            assertEquals(MutationResult.Applied, repo.deleteThis(id, detail.expectedRows, zone, instant("2026-11-02T00:00:00Z")))
            val after = repo.query(window, zone, snapshotBudget).occurrences.items.associate { it.id to it.span }
            assertEquals(before - id, after)
            val winnerIcs = events.get(winner.id)!!.icalendarData
            assertTrue(winnerIcs.contains("X-MASTER:preserved"))
            assertTrue(winnerIcs.contains("RECURRENCE-ID:$first"))
            assertFalse(winnerIcs.contains("RECURRENCE-ID:$second"))
            for (resource in listOf(winner, loser)) {
                assertTrue(events.get(resource.id)!!.icalendarData.contains("EXDATE:$second"))
            }
            val outbox = OutboxRepository(db)
            val saved = outbox.listAll()
            assertEquals(OutboxOpKind.DELETE, outbox.get(detached.id)?.opKind)
            assertEquals(MutationResult.AlreadyAbsent, repo.deleteThis(id, detail.expectedRows, zone, instant("2026-11-03T00:00:00Z")))
            assertEquals(winnerIcs, events.get(winner.id)!!.icalendarData)
            assertEquals(saved, outbox.listAll())
        }
    }

    @Test
    fun deleteThisRefreshesAfterRemoteConversionToSingleButIsIdempotentAfterRemoteExclusion() {
        openInMemorySchema().use { db ->
            seedWritable(db)
            val events = snapshotEvents(db)
            val id = recurring("series", "2026-01-06T10:00:00Z")
            val href = "/a/master.ics"
            val start = ":20260106T100000Z"
            val rule = "RRULE:FREQ=DAILY;COUNT=2"
            events.upsertFromRemote(CAL_A, "series", href, "1", vc(ve("series", start, rule)))
            val repo = DefaultSeriesRepository(db)
            val original = repo.lookup(id, utc, snapshotBudget)
            assertTrue(original.result is ResolveResult.Found)
            val now = instant("2026-01-05T00:00:00Z")

            events.upsertFromRemote(CAL_A, "series", href, "2", vc(ve("series", start)))
            assertEquals(MutationResult.RefreshRequired, repo.deleteThis(id, original.expectedRows, utc, now))
            events.upsertFromRemote(CAL_A, "series", href, "3", vc(ve("series", start, rule, "EXDATE:20260106T100000Z")))
            assertEquals(MutationResult.AlreadyAbsent, repo.deleteThis(id, original.expectedRows, utc, now))
            assertTrue(OutboxRepository(db).listAll().isEmpty())
        }
    }

    @Test
    fun changingGroupOrPermissionsRejectsTheWholeCommandAndSqlFailureRollsBack() {
        openInMemorySchema().use { db ->
            seedWritable(db)
            val events = snapshotEvents(db)
            val cal = CalendarRepository(db)
            val raw = vc(ve("series", ":20260106T100000Z", "RRULE:FREQ=DAILY;COUNT=2"))
            val main = events.upsertFromRemote(CAL_A, "series", "/a/master.ics", "1", raw).event
            val detached = events.upsertFromRemote(CAL_A, "series", "/a/detached.ics", "1",
                vc(ve("series", ":20260106T120000Z", "RECURRENCE-ID:20260106T100000Z"))).event
            val repo = DefaultSeriesRepository(db)
            val id = recurring("series", "2026-01-06T10:00:00Z")
            val expected = repo.lookup(id, utc, snapshotBudget).expectedRows
            val now = instant("2026-01-05T00:00:00Z")
            cal.updateLocalFlags(CAL_A, true, true, null)
            assertEquals(MutationResult.ReadOnly, repo.deleteThis(id, expected, utc, now))
            cal.updateLocalFlags(CAL_A, false, false, null)
            assertEquals(MutationResult.RefreshRequired, repo.deleteThis(id, expected, utc, now))
            cal.updateLocalFlags(CAL_A, true, false, null)
            events.upsertFromRemote(CAL_A, "series", "/a/master.ics", "2", raw)
            assertEquals(MutationResult.RefreshRequired, repo.deleteThis(id, expected, utc, now))
            val current = repo.lookup(id, utc, snapshotBudget).expectedRows
            db.transaction { tx ->
                tx.exec("""CREATE TRIGGER reject_cleanup BEFORE UPDATE ON events
                    WHEN NEW.id = '${detached.id}' BEGIN SELECT RAISE(ABORT, 'injected'); END""")
            }
            assertThrows(Exception::class.java) { repo.deleteThis(id, current, utc, now) }
            assertEquals(current[main.id], events.get(main.id))
            assertEquals(current[detached.id], events.get(detached.id))
            assertTrue(OutboxRepository(db).listAll().isEmpty())
        }
    }

    @Test
    fun orphanDeleteOnlyRemovesOriginalSlotAndCancelsUnsubmittedCreate() {
        openInMemorySchema().use { db ->
            seedWritable(db)
            val events = snapshotEvents(db)
            val raw = vc(
                ve("orphan", ":20260107T100000", "RECURRENCE-ID:20260106T100000", "SEQUENCE:2"),
                ve("orphan", ":20260106T100000", "RECURRENCE-ID:20260106T100000", "SEQUENCE:1"),
                ve("orphan", ":20260107T100000", "RECURRENCE-ID:20260107T100000"),
            )
            val row = events.upsertFromRemote(CAL_A, "orphan", "/a/orphan.ics", "1", raw).event
            val repo = DefaultSeriesRepository(db)
            val id = OccurrenceId.Recurring(SeriesKey(CAL_A, "orphan"), RecurrenceSlot.FloatingWall(LocalDateTime.parse("2026-01-06T10:00:00")))
            val now = instant("2026-01-05T00:00:00Z")
            assertEquals(MutationResult.Applied, repo.deleteThis(id, repo.lookup(id, utc, snapshotBudget).expectedRows, utc, now))
            val remaining = events.get(row.id)!!.icalendarData
            assertFalse(remaining.contains("EXDATE"))
            assertFalse(remaining.contains("RECURRENCE-ID:20260106T100000"))
            assertTrue(remaining.contains("RECURRENCE-ID:20260107T100000"))

            val created = events.create(CAL_A, timed("local", now))
            val single = OccurrenceId.Single(SeriesKey(CAL_A, created.uid))
            assertEquals(MutationResult.Applied, repo.deleteSingle(single, repo.lookup(single, utc, snapshotBudget).expectedRows, utc, now))
            assertNull(events.get(created.id))
            assertNull(OutboxRepository(db).get(created.id))
        }
    }

    @Test
    fun splitDeleteIsBlockedThroughBackoffConflictTakeRemoteAndRestart() = runBlocking {
        val folder = TemporaryFolder().also { it.create() }
        val file = folder.newFile("series.db")
        val fake = FakeRadicale().also { it.start() }
        try {
            val path = "/user/a/"
            fake.addCalendar(path, "A")
            val start = instant("2026-01-06T10:00:00Z")
            val id = recurring("series", "2026-01-06T10:00:00Z")
            val alarm = "BEGIN:VALARM\r\nACTION:DISPLAY\r\nTRIGGER:-PT15M\r\nEND:VALARM"
            fun master(summary: String, vararg fields: String) = vc(ve("series", ":20260106T100000Z",
                "RRULE:FREQ=DAILY;COUNT=2", "SUMMARY:$summary", *fields))
            val original = fake.putResource(path, "main.ics", master("main"))
            val exception = fake.putResource(path, "exception.ics", vc(
                ve("series", ":20260106T120000Z", "RECURRENCE-ID:20260106T100000Z", "SUMMARY:override", alarm),
            ))
            var now = start.minusSeconds(3600).toEpochMilli()
            val creds = CalDavCredentials(fake.baseUrl, "user", "pass")
            fun events(db: SqlDatabase) = EventRepository(db, DefaultIcsEditor(), utc, clock = { now })
            fun engine(db: SqlDatabase, rows: EventRepository) =
                DefaultSyncEngine(SimpleHttpClient(fake.baseUrl), CalendarRepository(db), rows, OutboxRepository(db),
                    clock = { now }, backoffMillis = { 60_000 }, zoneProvider = { utc })
            lateinit var mainId: String
            lateinit var exceptionId: String
            lateinit var snooze: Snooze
            JdbcSqlDatabase(file.absolutePath).use { db ->
                SchemaMigrator.migrate(db)
                AccountRepository(db).upsert(account().copy(serverUrl = fake.baseUrl))
                CalendarRepository(db).upsert(calendar(CAL_A, path))
                val rows = events(db)
                val sync = engine(db, rows)
                assertFalse(sync.sync(creds).hasProblems)
                mainId = rows.getByHref(CAL_A, path + "main.ics")!!.id
                exceptionId = rows.getByHref(CAL_A, path + "exception.ics")!!.id
                val date = LocalDate.parse("2026-01-06")
                val window = snapshotWindow("2026-01-06", "2026-01-08")
                val repo = DefaultSeriesRepository(db)
                val read = repo.query(window, utc, snapshotBudget)
                val entries = CalendarProjection.dayEntries(read, window.dates, utc)
                val occurrence = entries.single { it.occurrence.id == id }.occurrence
                assertEquals(exceptionId, occurrence.ownerEvent.id)
                val blocks = CalendarProjection.weekBlocks(entries, date, utc)
                val group = agendaGroups(entries).first()
                val widget = WidgetAgendaProjector.projectAll(start.minusSeconds(3600), utc, read)
                assertEquals(occurrence, blocks.single { it.entry.occurrence.id == id }.entry.occurrence)
                assertEquals(occurrence, group.entries.single().occurrence)
                assertEquals(occurrence, widget.rows.single { it.occurrence.id == id }.occurrence)

                val token = DefaultOccurrenceIdCodec.encode(occurrence.id)
                val selected = DefaultOccurrenceIdCodec.decode(token) as OccurrenceId.Recurring
                val planned = ReminderPlanner.plan(start, utc, read).single()
                assertEquals(occurrence, planned.occurrence)
                assertEquals(instant("2026-01-06T11:45:00Z"), planned.triggerAt)
                now = planned.triggerAt.toEpochMilli()
                FiredReminderRepository(db).markFired(FiredKeyCodec.encode(planned.id, planned.triggerAt), now)
                snooze = Snooze(CAL_A, AlarmIdCodec.encode(planned.id), planned.triggerAt.epochSecond, now + 600_000)
                DefaultSnoozeRepository(db).replace(snooze)
                assertTrue(ReminderPlanner.plan(planned.triggerAt, utc, repo.query(window, utc, snapshotBudget)).isEmpty())

                // 分离 UPDATE 更早入队，删除与既有条目合并，主 EXDATE 仍先发送。
                OutboxRepository(db).enqueue(null, rows.get(exceptionId)!!, NewOp.Update(CAL_A))
                db.transaction { it.exec("UPDATE events SET sync_status = 'MODIFIED_LOCAL' WHERE id = ?", exceptionId) }
                val detail = repo.lookup(selected, utc, snapshotBudget)
                assertEquals(occurrence.id, (detail.result as ResolveResult.Found).occurrence.id)
                assertEquals(MutationResult.Applied, repo.deleteThis(selected, detail.expectedRows, utc, planned.triggerAt))
                assertEquals(ResolveResult.Absent, repo.lookup(id, utc, snapshotBudget).result)
                assertTrue(DefaultSnoozeRepository(db).removeIfCurrent(snooze))
                assertEquals(listOf(OutboxOpKind.UPDATE, OutboxOpKind.DELETE), OutboxRepository(db).listDue(now).map { it.opKind })

                fake.clearLog()
                fake.beforeProcessing = { request ->
                    if (request.method == "PUT" && request.path == path + "main.ics") MockResponse().setResponseCode(503) else null
                }
                val failed = sync.sync(creds)
                assertEquals(1, failed.pushRetrying)
                assertEquals(SeriesRemovalBlock(id.seriesKey, id, SeriesRemovalBlockReason.MASTER_STILL_IN_OUTBOX),
                    failed.issues.single { it.kind == SyncIssueKind.SERIES_REMOVAL_BLOCKED }.detail)
                assertEquals("\"${original.etag}\"", fake.requests("PUT").single().getHeader("If-Match"))
                assertTrue(fake.requests("DELETE").isEmpty())

                fake.beforeProcessing = null
                fake.clearLog()
                assertTrue(sync.sync(creds).issues.any { it.kind == SyncIssueKind.SERIES_REMOVAL_BLOCKED })
                assertTrue(fake.requests("PUT").isEmpty())
                assertTrue(fake.requests("DELETE").isEmpty())

                val remote = fake.putResource(path, "main.ics", master("remote changed"))
                now += 60_000
                val conflict = sync.sync(creds)
                assertEquals(1, conflict.pushConflicts)
                assertEquals(SeriesRemovalBlock(id.seriesKey, id, SeriesRemovalBlockReason.MASTER_CONFLICT),
                    conflict.issues.single { it.kind == SyncIssueKind.SERIES_REMOVAL_BLOCKED }.detail)
                assertEquals(SyncStatus.CONFLICT, rows.get(mainId)?.syncStatus)
                assertTrue(fake.requests("DELETE").isEmpty())
                val restored = rows.resolveConflictTakeRemote(mainId)!!
                assertEquals(remote.etag, restored.etag)
                assertFalse(restored.icalendarData.contains("EXDATE"))
                assertNotNull(OutboxRepository(db).get(exceptionId))
            }

            JdbcSqlDatabase(file.absolutePath).use { reopened ->
                SchemaMigrator.migrate(reopened)
                val rows = events(reopened)
                val sync = engine(reopened, rows)
                fake.clearLog()
                val blocked = sync.sync(creds, forceFullPull = true)
                assertEquals(SeriesRemovalBlock(id.seriesKey, id, SeriesRemovalBlockReason.MASTER_NOT_EXCLUDED_REMOTELY),
                    blocked.issues.single { it.kind == SyncIssueKind.SERIES_REMOVAL_BLOCKED }.detail)
                assertTrue(fake.requests("DELETE").isEmpty())
                assertEquals("SERIES_REMOVAL_BLOCKED reason=MASTER_NOT_EXCLUDED_REMOTELY intent=${DefaultOccurrenceIdCodec.encode(id)}",
                    OutboxRepository(reopened).get(exceptionId)?.lastError)
                assertNotNull(fake.resource(path, "exception.ics"))
                assertNull(DefaultSnoozeRepository(reopened).get(snooze.alarmKey))

                fake.putResource(path, "main.ics", master("remote changed", "EXDATE:20260106T100000Z"))
                // 本轮先核验旧快照，拉取成功后下一轮才能提交分离删除。
                assertTrue(sync.sync(creds).issues.any { it.kind == SyncIssueKind.SERIES_REMOVAL_BLOCKED })
                // 主资源在本地已确认后又被其它客户端改回，发送前按远端版本重新核验。
                fake.putResource(path, "main.ics", master("remote changed again"))
                assertEquals(SeriesRemovalBlock(id.seriesKey, id, SeriesRemovalBlockReason.MASTER_CHANGED_REMOTELY),
                    sync.sync(creds).issues.single { it.kind == SyncIssueKind.SERIES_REMOVAL_BLOCKED }.detail)
                assertTrue(fake.requests("DELETE").isEmpty())
                fake.putResource(path, "main.ics", master("remote repaired", "EXDATE:20260106T100000Z"))
                assertTrue(sync.sync(creds).issues.any { it.kind == SyncIssueKind.SERIES_REMOVAL_BLOCKED })
                val done = sync.sync(creds, forceFullPull = true)
                assertEquals(1, done.pushed)
                assertEquals("\"${exception.etag}\"", fake.requests("DELETE").single().getHeader("If-Match"))
                assertNull(fake.resource(path, "exception.ics"))
                assertNull(OutboxRepository(reopened).get(exceptionId))
                assertEquals(ResolveResult.Absent, DefaultSeriesRepository(reopened).lookup(id, utc, snapshotBudget).result)
                assertTrue(rows.get(mainId)!!.icalendarData.contains("EXDATE:20260106T100000Z"))
            }
        } finally {
            fake.shutdown()
            folder.delete()
        }
    }

    @Test
    fun deleteSeriesWaitsForMainRemovalEvenWhenSeparatelyIndexedFirst() = runBlocking {
        val fake = FakeRadicale().also { it.start() }
        try {
            openInMemorySchema().use { db ->
                val path = "/user/a/"
                fake.addCalendar(path, "A")
                AccountRepository(db).upsert(account().copy(serverUrl = fake.baseUrl))
                val calendars = CalendarRepository(db)
                calendars.upsert(calendar(CAL_A, path))
                val main = fake.putResource(path, "main.ics", vc(
                    ve("u", ":20260106T100000Z", "RRULE:FREQ=DAILY;COUNT=2"),
                    ve("keep", ":20260108T100000Z", "X-KEEP:yes"),
                ))
                val detached = fake.putResource(path, "d.ics", vc(ve("u", ":20260107T130000Z", "RECURRENCE-ID:20260107T100000Z")))
                val rows = snapshotEvents(db)
                rows.upsertFromRemote(CAL_A, "u", path + "d.ics", detached.etag, detached.ics)
                rows.upsertFromRemote(CAL_A, "u", path + "main.ics", main.etag, main.ics)
                val outbox = OutboxRepository(db)
                val repo = DefaultSeriesRepository(db)
                val id = recurring("u", "2026-01-07T10:00:00Z")
                val now = instant("2026-01-06T00:00:00Z")
                val detail = repo.lookup(id, utc, snapshotBudget)
                assertEquals(MutationResult.Applied, repo.deleteSeries(id.seriesKey, detail.expectedRows, utc, now))
                val engine = DefaultSyncEngine(SimpleHttpClient(fake.baseUrl), calendars, rows, outbox, clock = now::toEpochMilli)
                val sync = engine.sync(CalDavCredentials(fake.baseUrl, "user", "pass"))
                assertEquals(2, sync.pushed)
                assertEquals(listOf("PUT", "DELETE"), fake.requestLog.map { it.method }.filter { it in setOf("PUT", "DELETE") })
                assertTrue(fake.resource(path, "main.ics")!!.ics.contains("X-KEEP:yes"))
                assertNull(fake.resource(path, "d.ics"))
            }
        } finally {
            fake.shutdown()
        }
    }

    @Test
    fun deleteSeriesPushesMasterDeleteBeforeGuardedMultiEventUpdate() =
        assertMasterPushedBeforeMultiEventUpdate(OutboxOpKind.DELETE)

    @Test
    fun deleteThisPushesMasterUpdateBeforeGuardedMultiEventUpdateWithEarlierId() =
        assertMasterPushedBeforeMultiEventUpdate(OutboxOpKind.UPDATE)

    private fun assertMasterPushedBeforeMultiEventUpdate(masterOp: OutboxOpKind) = runBlocking {
        val fake = FakeRadicale().also { it.start() }
        try {
            openInMemorySchema().use { db ->
                val path = "/user/a/"
                val masterHref = path + "master.ics"
                val detachedHref = path + "detached.ics"
                val uid = "series-a"
                fake.addCalendar(path, "A")
                val other = ve("other-b", ":20260108T120000Z", "X-KEEP:yes")
                val detached = fake.putResource(path, "detached.ics", vc(
                    ve(uid, ":20260107T130000Z", "RECURRENCE-ID:20260107T100000Z"), other,
                ))
                val master = fake.putResource(path, "master.ics", vc(
                    ve(uid, ":20260106T100000Z", "RRULE:FREQ=DAILY;COUNT=2"),
                ))
                val calendars = CalendarRepository(db)
                AccountRepository(db).upsert(account().copy(serverUrl = fake.baseUrl))
                calendars.upsert(calendar(CAL_A, path))
                val events = snapshotEvents(db)
                val detachedRow = events.upsertFromRemote(CAL_A, uid, detachedHref, detached.etag, detached.ics).event
                val masterRow = events.upsertFromRemote(CAL_A, uid, masterHref, master.etag, master.ics).event
                val now = instant("2026-01-06T00:00:00Z")
                val outbox = OutboxRepository(db, now::toEpochMilli)
                outbox.enqueue(null, detachedRow, NewOp.Update(CAL_A))
                db.transaction { it.exec("UPDATE events SET sync_status = 'MODIFIED_LOCAL' WHERE id = ?", detachedRow.id) }

                val repo = DefaultSeriesRepository(db)
                val id = recurring(uid, "2026-01-07T10:00:00Z")
                val expected = repo.lookup(id, utc, snapshotBudget).expectedRows
                val deleted = if (masterOp == OutboxOpKind.DELETE) repo.deleteSeries(id.seriesKey, expected, utc, now)
                else repo.deleteThis(id, expected, utc, now)
                assertEquals(MutationResult.Applied, deleted)
                val due = outbox.listDue(now.toEpochMilli())
                assertEquals(listOf(detachedRow.id, masterRow.id), due.map { it.eventId })
                assertEquals(listOf(OutboxOpKind.UPDATE, masterOp), due.map { it.opKind })
                assertTrue(due[0].id < due[1].id)
                assertEquals(due[0].createdAtMs, due[1].createdAtMs)
                assertEquals(due.reversed(), outbox.pushOrder(due))

                val engine = DefaultSyncEngine(SimpleHttpClient(fake.baseUrl), calendars, events, outbox,
                    clock = now::toEpochMilli, zoneProvider = { utc })
                val sync = engine.sync(CalDavCredentials(fake.baseUrl, "user", "pass"))
                assertEquals(2, sync.pushed)
                assertTrue(sync.issues.isEmpty())
                val mutations = fake.requestLog.filter { it.method in setOf("PUT", "DELETE") }
                assertEquals(listOf(masterHref, detachedHref), mutations.map { it.path })
                assertEquals(listOf(if (masterOp == OutboxOpKind.DELETE) "DELETE" else "PUT", "PUT"),
                    mutations.map { it.method })
                assertTrue(outbox.listAll().isEmpty())
                val remaining = fake.resource(path, "detached.ics")!!.ics
                assertTrue(remaining.contains(other))
                assertFalse(remaining.contains("RECURRENCE-ID"))
            }
        } finally {
            fake.shutdown()
        }
    }

    @Test
    fun dateAndFloatingExclusionsStayInTheirOriginalDomains() {
        openInMemorySchema().use { db ->
            seedWritable(db)
            val rows = snapshotEvents(db)
            val zone = ZoneId.of("Pacific/Apia")
            val day = LocalDate.parse("2011-12-30")
            val dateId = OccurrenceId.Recurring(SeriesKey(CAL_A, "civil"), RecurrenceSlot.CivilDate(day))
            val wallId = OccurrenceId.Recurring(
                SeriesKey(CAL_A, "float"), RecurrenceSlot.FloatingWall(LocalDateTime.parse("2026-01-06T10:00:00")),
            )
            val civil = rows.upsertFromRemote(CAL_A, "civil", "/a/civil.ics", "1",
                vc(ve("civil", ";VALUE=DATE:20111229", "RRULE:FREQ=DAILY;COUNT=3"))).event
            val float = rows.upsertFromRemote(CAL_A, "float", "/a/float.ics", "1",
                vc(ve("float", ":20260106T100000", "RRULE:FREQ=DAILY;COUNT=2"))).event
            val repo = DefaultSeriesRepository(db)
            val now = instant("2026-01-05T00:00:00Z")
            for (id in listOf(dateId, wallId)) {
                val expected = repo.lookup(id, zone, snapshotBudget).expectedRows
                assertEquals(MutationResult.Applied, repo.deleteThis(id, expected, zone, now))
                assertEquals(ResolveResult.Absent, repo.lookup(id, utc, snapshotBudget).result)
            }
            assertTrue(rows.get(civil.id)!!.icalendarData.contains("EXDATE;VALUE=DATE:20111230\r\n"))
            assertTrue(rows.get(float.id)!!.icalendarData.contains("EXDATE:20260106T100000\r\n"))
        }
    }

    @Test
    fun deletingAnInstanceCannotElectALosingMasterOrWriteAgainstAnUnsupportedGroup() {
        openInMemorySchema().use { db ->
            seedWritable(db)
            val rows = snapshotEvents(db)
            val main = rows.upsertFromRemote(CAL_A, "u", "/a/a.ics", "1", vc(
                ve("u", ":20260106T100000Z", "RRULE:FREQ=DAILY;COUNT=2", "SEQUENCE:2", "DTSTAMP:20260105T000000Z", "SUMMARY:winner"),
            )).event
            val loser = rows.upsertFromRemote(CAL_A, "u", "/a/z.ics", "2", vc(
                ve("u", ":20260106T100000Z", "RRULE:FREQ=DAILY;COUNT=2", "SEQUENCE:2", "DTSTAMP:20260104T000000Z", "SUMMARY:loser"),
            )).event
            val repo = DefaultSeriesRepository(db)
            val first = recurring("u", "2026-01-06T10:00:00Z")
            val second = recurring("u", "2026-01-07T10:00:00Z")
            val now = instant("2026-01-06T00:00:00Z")
            assertEquals(MutationResult.Applied, repo.deleteThis(first, repo.lookup(first, utc, snapshotBudget).expectedRows, utc, now))
            val found = repo.lookup(second, utc, snapshotBudget).result as ResolveResult.Found
            assertEquals(main.id, found.occurrence.ownerEvent.id)
            assertEquals("winner", found.occurrence.effective.summary)
            val loserIcs = rows.get(loser.id)!!.icalendarData
            assertTrue(loserIcs.contains("DTSTAMP:20260104T000000Z"))
            assertTrue(loserIcs.contains("SEQUENCE:2"))
            assertTrue(loserIcs.contains("EXDATE:20260106T100000Z"))

            val unsupported = rows.upsertFromRemote(CAL_A, "bad", "/a/bad.ics", "1", vc(
                ve("bad", ":20260106T100000Z", "RRULE:FREQ=DAILY;COUNT=2;BYEASTER=1"),
            )).event
            val id = recurring("bad", "2026-01-06T10:00:00Z")
            val detail = repo.lookup(id, utc, snapshotBudget)
            assertEquals(ResolveResult.Indeterminate(StopReason.UNSUPPORTED), detail.result)
            val before = OutboxRepository(db).listAll()
            assertEquals(MutationResult.Undetermined(StopReason.UNSUPPORTED), repo.deleteThis(id, detail.expectedRows, utc, now))
            assertEquals(unsupported, rows.get(unsupported.id))
            assertEquals(before, OutboxRepository(db).listAll())
        }
    }

    @Test
    fun occurrenceEditDuringMoveCleanupIsUploadedAfterOldResourceIsRemoved() = runBlocking {
        val fake = FakeRadicale().also { it.start() }
        try {
            openInMemorySchema().use { db ->
                val sourcePath = "/user/a/"
                val targetPath = "/user/b/"
                fake.addCalendar(sourcePath, "A")
                fake.addCalendar(targetPath, "B")
                val calendars = CalendarRepository(db)
                AccountRepository(db).upsert(account().copy(serverUrl = fake.baseUrl))
                calendars.upsert(calendar(CAL_A, sourcePath))
                calendars.upsert(calendar(CAL_B, targetPath))
                val original = fake.putResource(sourcePath, "u.ics",
                    vc(ve("u", ":20260106T100000Z", "RRULE:FREQ=DAILY;COUNT=2")))
                var now = instant("2026-01-06T00:00:00Z").toEpochMilli()
                val rows = EventRepository(db, DefaultIcsEditor(), utc, clock = { now })
                val row = rows.upsertFromRemote(CAL_A, "u", sourcePath + "u.ics", original.etag, original.ics).event
                rows.move(row.id, CAL_B)
                val outbox = OutboxRepository(db)
                val sync = DefaultSyncEngine(SimpleHttpClient(fake.baseUrl), calendars, rows, outbox,
                    clock = { now }, backoffMillis = { 60_000 })
                val creds = CalDavCredentials(fake.baseUrl, "user", "pass")
                fake.beforeProcessing = { request ->
                    if (request.method == "DELETE") MockResponse().setResponseCode(503) else null
                }
                assertEquals(1, sync.sync(creds).pushRetrying)
                assertTrue(outbox.get(row.id)!!.isMoveCleanupOnly)
                val target = fake.resource(targetPath, "u.ics")!!
                assertFalse(target.ics.contains("EXDATE"))
                val id = OccurrenceId.Recurring(SeriesKey(CAL_B, "u"), RecurrenceSlot.ExactInstant(instant("2026-01-06T10:00:00Z")))
                val repo = DefaultSeriesRepository(db)
                val detail = repo.lookup(id, utc, snapshotBudget)
                assertEquals(MutationResult.Applied, repo.deleteThis(id, detail.expectedRows, utc, java.time.Instant.ofEpochMilli(now)))
                assertTrue(outbox.get(row.id)!!.isMoveCleanupOnly)

                fake.beforeProcessing = null
                fake.clearLog()
                assertFalse(sync.sync(creds).hasProblems)
                assertTrue(fake.requests("PUT").isEmpty())
                assertEquals("\"${original.etag}\"", fake.requests("DELETE").single().getHeader("If-Match"))
                assertNull(fake.resource(sourcePath, "u.ics"))
                assertEquals(OutboxOpKind.UPDATE, outbox.get(row.id)?.opKind)
                now += 60_000
                assertFalse(sync.sync(creds).hasProblems)
                assertEquals("\"${target.etag}\"", fake.requests("PUT").single().getHeader("If-Match"))
                assertTrue(fake.resource(targetPath, "u.ics")!!.ics.contains("EXDATE:20260106T100000Z"))
                assertNull(outbox.get(row.id))
            }
        } finally {
            fake.shutdown()
        }
    }

    @Test
    fun deletingAfterAnUnacknowledgedCreateOnlyProbesAndKeepsUnconfirmedResidueHidden() = runBlocking {
        val fake = FakeRadicale().also { it.start() }
        try {
            openInMemorySchema().use { db ->
                val path = "/user/a/"
                fake.addCalendar(path, "A")
                AccountRepository(db).upsert(account().copy(serverUrl = fake.baseUrl))
                val calendars = CalendarRepository(db)
                calendars.upsert(calendar(CAL_A, path))
                val now = instant("2026-01-06T00:00:00Z")
                val rows = EventRepository(db, DefaultIcsEditor(), utc, clock = now::toEpochMilli)
                val outbox = OutboxRepository(db)
                val created = rows.create(CAL_A, timed("local", now))
                val filename = created.uid + ".ics"
                val sync = DefaultSyncEngine(SimpleHttpClient(fake.baseUrl), calendars, rows, outbox, clock = now::toEpochMilli)
                val creds = CalDavCredentials(fake.baseUrl, "user", "pass")
                fake.beforeResponse = { request ->
                    if (request.method == "PUT") MockResponse().setResponseCode(503) else null
                }
                assertEquals(1, sync.sync(creds).pushRetrying)
                val remote = fake.resource(path, filename)!!
                assertEquals(SyncStatus.NEW_LOCAL, rows.get(created.id)?.syncStatus)
                val repo = DefaultSeriesRepository(db)
                val id = OccurrenceId.Single(SeriesKey(CAL_A, created.uid))
                assertEquals(MutationResult.Applied, repo.deleteSingle(id, repo.lookup(id, utc, snapshotBudget).expectedRows, utc, now))
                assertEquals(OutboxOpKind.DELETE, outbox.get(created.id)?.opKind)

                fake.beforeResponse = null
                fake.clearLog()
                val report = sync.sync(creds)
                // Round 30 契约：那次 PUT 的结果未知，服务器上的副本无法证明归属 ⇒ 墓碑只读探测：不删除、保持待探测；
                // 行与墓碑都保留，拉取不会把这份未确认的副本复活成本地事件
                assertTrue("DELETEs: ${fake.requests("DELETE")}", fake.requests("DELETE").isEmpty())
                assertEquals(listOf(path + filename), fake.requests("GET").map { it.path }.distinct())
                assertEquals(0, report.pushed)
                assertEquals(0, report.pushRetrying)
                assertEquals("issues: ${report.issues}", 1, report.issues.size)
                assertFalse(report.issues.single().retryable)
                assertEquals(remote.ics, fake.resource(path, filename)?.ics)
                assertEquals(SyncStatus.DELETED_LOCAL, rows.get(created.id)?.syncStatus)
                assertEquals(OutboxOpKind.DELETE, outbox.get(created.id)?.opKind)
            }
        } finally {
            fake.shutdown()
        }
    }

    @Test
    fun deletingAfterAConfirmedCreateConditionallyRemovesExactlyItsSubmittedResource() = runBlocking {
        val fake = FakeRadicale().also { it.start() }
        try {
            openInMemorySchema().use { db ->
                val path = "/user/a/"
                fake.addCalendar(path, "A")
                AccountRepository(db).upsert(account().copy(serverUrl = fake.baseUrl))
                val calendars = CalendarRepository(db)
                calendars.upsert(calendar(CAL_A, path))
                val now = instant("2026-01-06T00:00:00Z")
                val rows = EventRepository(db, DefaultIcsEditor(), utc, clock = now::toEpochMilli)
                val outbox = OutboxRepository(db)
                val created = rows.create(CAL_A, timed("local", now))
                val filename = created.uid + ".ics"
                val sync = DefaultSyncEngine(SimpleHttpClient(fake.baseUrl), calendars, rows, outbox, clock = now::toEpochMilli)
                val creds = CalDavCredentials(fake.baseUrl, "user", "pass")
                fake.beforeResponse = { request ->
                    if (request.method == "PUT") MockResponse().setResponseCode(503) else null
                }
                assertEquals(1, sync.sync(creds).pushRetrying)
                val remote = fake.resource(path, filename)!!
                assertEquals(SyncStatus.NEW_LOCAL, rows.get(created.id)?.syncStatus)
                // 这次落盘有明确成功回执（2xx 已落库为「已确认」），只是行尚未完成确认
                outbox.confirmPutSubmission(created.id, checkNotNull(outbox.putSubmissionRecord(created.id)), remote.etag)
                val repo = DefaultSeriesRepository(db)
                val id = OccurrenceId.Single(SeriesKey(CAL_A, created.uid))
                assertEquals(MutationResult.Applied, repo.deleteSingle(id, repo.lookup(id, utc, snapshotBudget).expectedRows, utc, now))
                assertEquals(OutboxOpKind.DELETE, outbox.get(created.id)?.opKind)

                fake.beforeResponse = null
                fake.clearLog()
                assertEquals(1, sync.sync(creds).pushed)
                assertEquals("\"${remote.etag}\"", fake.requests("DELETE").single().getHeader("If-Match"))
                assertNull(fake.resource(path, filename))
                assertNull(rows.get(created.id))
            }
        } finally {
            fake.shutdown()
        }
    }

    private fun seedWritable(db: SqlDatabase) {
        seedSnapshotCalendars(db)
        CalendarRepository(db).updateLocalFlags(CAL_A, true, false, null)
    }

    private fun recurring(uid: String, at: String) =
        OccurrenceId.Recurring(SeriesKey(CAL_A, uid), RecurrenceSlot.ExactInstant(instant(at)))
}
