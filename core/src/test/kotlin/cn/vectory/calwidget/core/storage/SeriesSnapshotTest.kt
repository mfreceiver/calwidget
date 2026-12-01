package cn.vectory.calwidget.core.storage

import cn.vectory.calwidget.core.domain.AlarmId
import cn.vectory.calwidget.core.domain.FiredKeyCodec
import cn.vectory.calwidget.core.domain.ReminderPlanner
import cn.vectory.calwidget.core.ical.DefaultIcsEditor
import cn.vectory.calwidget.core.model.SyncStatus
import cn.vectory.calwidget.core.series.Completeness
import cn.vectory.calwidget.core.series.DateRange
import cn.vectory.calwidget.core.series.ExpansionBudget
import cn.vectory.calwidget.core.series.InstantRange
import cn.vectory.calwidget.core.series.OccurrenceId
import cn.vectory.calwidget.core.series.QueryWindow
import cn.vectory.calwidget.core.series.RecurrenceSlot
import cn.vectory.calwidget.core.series.ResolveResult
import cn.vectory.calwidget.core.series.SeriesKey
import cn.vectory.calwidget.core.series.StopReason
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset

internal val snapshotBudget = ExpansionBudget(300_000, 10_000)
internal val utc = ZoneOffset.UTC

internal fun vc(vararg components: String): String =
    (listOf("BEGIN:VCALENDAR", "VERSION:2.0") + components + "END:VCALENDAR").joinToString("\r\n", postfix = "\r\n")

internal fun ve(uid: String, start: String, vararg fields: String): String =
    (listOf("BEGIN:VEVENT", "UID:$uid", "DTSTART$start") + fields + "END:VEVENT").joinToString("\r\n")

internal fun seedSnapshotCalendars(db: SqlDatabase) {
    AccountRepository(db).upsert(account())
    val calendars = CalendarRepository(db)
    calendars.upsert(calendar(CAL_A, URL_A, readonly = true).copy(localColor = "#AABBCC"))
    calendars.upsert(calendar(CAL_B, URL_B).copy(isVisible = false))
}

internal fun snapshotEvents(db: SqlDatabase, prefix: String = "row"): EventRepository {
    var next = 0
    return EventRepository(db, DefaultIcsEditor(), utc, ids = { "$prefix-${++next}" })
}

internal fun snapshotWindow(start: String, end: String, zone: ZoneId = utc): QueryWindow =
    QueryWindow.forDates(DateRange(LocalDate.parse(start), LocalDate.parse(end)), zone)

class SeriesSnapshotTest {
    @get:Rule val folder = TemporaryFolder()

    @Test
    fun triggerWindowFindsFarAbsoluteRelativeAndMovedCandidatesWithFiredEvidence() {
        openInMemorySchema().use { db ->
            seedSnapshotCalendars(db)
            CalendarRepository(db).updateLocalFlags(CAL_A, true, false, null)
            val events = snapshotEvents(db)
            val repo = DefaultSeriesRepository(db)
            val due = instant("2026-01-06T00:00:00Z")
            fun put(uid: String, raw: String, calendarId: String = CAL_A) =
                events.upsertFromRemote(calendarId, uid, "/$calendarId/$uid.ics", "1", raw).event
            val absolute = displayAlarm(";VALUE=DATE-TIME:20260106T000000Z")
            put("absolute-past", vc(ve("absolute-past", ":20200101T060000Z", absolute)))
            put("absolute-series", vc(ve("absolute-series", ":20350101T160000Z", "RRULE:FREQ=DAILY;COUNT=2", absolute)))
            put("timed-long", vc(ve("timed-long", ":20270106T000000Z", displayAlarm(":-P365D"))))
            put("date-long", vc(ve("date-long", ";VALUE=DATE:20270106", displayAlarm(":-P365D"))))
            put("moved", vc(
                ve("moved", ":20350101T160000Z", "RRULE:FREQ=DAILY;COUNT=1", "SUMMARY:base has no alarm"),
                ve("moved", ":20990101T060000Z", "RECURRENCE-ID:20350101T160000Z", "SUMMARY:winning override", absolute),
            ))
            put("at-upper-bound", vc(ve("at-upper-bound", ":20350101T070000Z", displayAlarm(";VALUE=DATE-TIME:20260106T000001Z"))))
            put("hidden", vc(ve("hidden", ":20350101T060000Z", absolute)), CAL_B)
            val removed = put("deleted", vc(ve("deleted", ":20350101T060000Z", "RRULE:FREQ=DAILY;COUNT=1", absolute)))
            val target = OccurrenceId.Recurring(SeriesKey(CAL_A, removed.uid), RecurrenceSlot.ExactInstant(instant("2035-01-01T06:00:00Z")))
            assertEquals(MutationResult.Applied, repo.deleteThis(target, repo.lookup(target, utc, snapshotBudget).expectedRows, utc, due))
            val tombstone = put("tombstone", vc(ve("tombstone", ":20350101T050000Z", absolute)))
            val singleId = OccurrenceId.Single(SeriesKey(CAL_A, tombstone.uid))
            assertEquals(MutationResult.Applied, repo.deleteSingle(singleId, repo.lookup(singleId, utc, snapshotBudget).expectedRows, utc, due))
            val firedId = OccurrenceId.Single(SeriesKey(CAL_A, "timed-long"))
            val signed = (repo.lookup(firedId, utc, snapshotBudget).result as ResolveResult.Found).occurrence.effective.alarms.single()
            val firedKey = FiredKeyCodec.encode(AlarmId(firedId, signed.index, signed.trigger), due)
            FiredReminderRepository(db).markFired(firedKey, due.toEpochMilli())

            val read = repo.queryReminderCandidates(due, due.plusSeconds(1), utc, snapshotBudget)
            assertTrue(read.candidates.complete)
            assertEquals(setOf(CAL_A), read.calendars.keys)
            assertEquals(6, read.candidates.items.size)
            assertEquals(setOf("absolute-past", "absolute-series", "timed-long", "date-long", "moved"),
                read.candidates.items.map { it.occurrence.id.seriesKey.uid }.toSet())
            assertTrue(read.candidates.items.all { it.triggerAt == due })
            assertEquals("winning override", read.candidates.items.single { it.occurrence.id.seriesKey.uid == "moved" }.occurrence.effective.summary)
            assertEquals(mapOf(firedKey to due.toEpochMilli()), read.firedAtMs)
            assertEquals(5, ReminderPlanner.plan(due, utc, read).size)
            assertEquals(5, ReminderPlanner.plan(due.plusSeconds(5), utc, read).size)
            val partial = repo.queryReminderCandidates(due, due.plusSeconds(1), utc, ExpansionBudget(0, 1_000))
            assertEquals(setOf(StopReason.STEPS), partial.candidates.reasons)
            assertTrue(partial.candidates.items.isEmpty())
        }
    }

    @Test
    fun relativeReminderSurvivesEarlierUnboundedAbsoluteScanExhaustingSteps() {
        openInMemorySchema().use { db ->
            seedSnapshotCalendars(db)
            val events = snapshotEvents(db)
            val due = instant("2026-01-06T09:45:00Z")
            events.upsertFromRemote(CAL_A, "a-absolute", "/a/absolute.ics", "1", vc(
                ve("a-absolute", ":20260106T100000Z", "RRULE:FREQ=DAILY",
                    displayAlarm(";VALUE=DATE-TIME:20260106T094500Z")),
            ))
            events.upsertFromRemote(CAL_A, "b-relative", "/a/relative.ics", "1", vc(
                ve("b-relative", ":20260106T100000Z", displayAlarm(":-PT15M")),
            ))
            val read = DefaultSeriesRepository(db)
                .queryReminderCandidates(due, due.plusSeconds(1), utc, ExpansionBudget(1_000, 10_000))
            assertEquals(Completeness.Partial(setOf(StopReason.STEPS)), read.candidates.completeness)
            val id = OccurrenceId.Single(SeriesKey(CAL_A, "b-relative"))
            assertEquals(id, read.candidates.items.first().occurrence.id)
            val relative = ReminderPlanner.plan(due, utc, read).single { it.id.occurrenceId == id }
            assertEquals(due, relative.triggerAt)
        }
    }

    @Test
    fun reminderPlannerDeduplicatesByAlarmIdAndKeepsSeparateValarms() {
        openInMemorySchema().use { db ->
            seedSnapshotCalendars(db)
            val due = instant("2026-01-06T09:45:00Z")
            val alarm = displayAlarm(":-PT15M")
            snapshotEvents(db).upsertFromRemote(CAL_A, "duplicate", "/a/duplicate.ics", "1", vc(
                ve("duplicate", ":20260106T100000Z", alarm, alarm),
            ))
            val read = DefaultSeriesRepository(db).queryReminderCandidates(due, due.plusSeconds(1), utc, snapshotBudget)
            assertEquals(2, read.candidates.items.size)
            val repeated = read.copy(candidates = read.candidates.copy(items = read.candidates.items + read.candidates.items))
            val planned = ReminderPlanner.plan(due, utc, repeated)
            assertEquals(listOf(0, 1), planned.map { it.id.index })
            assertTrue(planned.all { it.triggerAt == due })
        }
    }

    @Test
    fun reminderSnapshotKeepsVisibleOccurrenceAndFiredDuringConcurrentHide() {
        val path = folder.newFile("alarm-snapshot.db").absolutePath
        JdbcSqlDatabase(path).use { reader ->
            SchemaMigrator.migrate(reader)
            seedSnapshotCalendars(reader)
            val events = snapshotEvents(reader)
            val due = instant("2026-03-08T07:30:00Z")
            val zone = ZoneId.of("America/New_York")
            events.upsertFromRemote(CAL_A, "dst", "/a/dst.ics", "1", vc(
                ve("dst", ";VALUE=DATE:20260308", "SUMMARY:visible snapshot", displayAlarm(":PT2H30M")),
            ))
            val id = OccurrenceId.Single(SeriesKey(CAL_A, "dst"))
            val oldOccurrence = (DefaultSeriesRepository(reader).lookup(id, zone, snapshotBudget).result as ResolveResult.Found).occurrence
            val alarm = oldOccurrence.effective.alarms.single()
            val firedKey = FiredKeyCodec.encode(AlarmId(id, alarm.index, alarm.trigger), due)
            FiredReminderRepository(reader).markFired(firedKey, due.toEpochMilli())

            JdbcSqlDatabase(path).use { writer ->
                var committed = false
                val intercepted = object : SqlDatabase by reader {
                    override fun <T> transaction(block: (SqlTx) -> T): T = reader.transaction { tx ->
                        block(object : SqlTx by tx {
                            override fun <U> query(sql: String, vararg args: Any?, map: (SqlRow) -> U): List<U> =
                                tx.query(sql, *args) { row ->
                                    val result = map(row)
                                    if (!committed && sql.startsWith(SELECT_EVENT)) {
                                        writer.transaction { update ->
                                            update.exec("UPDATE calendars SET is_visible = 0 WHERE id = ?", CAL_A)
                                            update.exec("DELETE FROM fired_reminders WHERE reminder_key = ?", firedKey)
                                        }
                                        committed = true
                                    }
                                    result
                                }
                        })
                    }
                }
                val repository = DefaultSeriesRepository(intercepted)
                val before = repository.queryReminderCandidates(due, due.plusSeconds(1), zone, snapshotBudget)
                assertTrue(committed)
                assertEquals(ReminderCandidate(oldOccurrence, alarm, due), before.candidates.items.single())
                assertEquals(setOf(CAL_A), before.calendars.keys)
                assertEquals(setOf(firedKey), before.firedAtMs.keys)
                assertTrue(ReminderPlanner.plan(due, zone, before).isEmpty())
                val after = repository.queryReminderCandidates(due, due.plusSeconds(1), zone, snapshotBudget)
                assertTrue(after.candidates.complete)
                assertTrue(after.candidates.items.isEmpty())
                assertTrue(after.firedAtMs.isEmpty())
            }
        }
    }

    private fun displayAlarm(trigger: String): String =
        "BEGIN:VALARM\r\nACTION:DISPLAY\r\nTRIGGER$trigger\r\nEND:VALARM"

    @Test
    fun newDeviceZoneChangesFloatingSpanButKeepsOriginalIdentity() {
        openInMemorySchema().use { db ->
            seedSnapshotCalendars(db)
            snapshotEvents(db).upsertFromRemote(CAL_A, "float", "/a/float.ics", "1",
                vc(ve("float", ":20260106T100000", "RRULE:FREQ=DAILY;COUNT=1")))
            val repo = DefaultSeriesRepository(db)
            val date = "2026-01-06"
            fun occurrence(zone: ZoneId) =
                repo.query(snapshotWindow(date, "2026-01-07", zone), zone, snapshotBudget).occurrences.items.single()
            val before = occurrence(utc)
            val ny = ZoneId.of("America/New_York")
            val after = occurrence(ny)
            assertEquals(before.id, after.id)
            assertEquals(before.owner, after.owner)
            assertEquals(instant("2026-01-06T10:00:00Z"), (before.span as InstantRange).start)
            assertEquals(instant("2026-01-06T15:00:00Z"), (after.span as InstantRange).start)
            assertEquals(ResolveResult.Found(after), repo.lookup(after.id, ny, snapshotBudget).result)
        }
    }

    @Test
    fun fullScanUsesAllUidsAndIgnoresUnreliableRowIndexes() {
        openInMemorySchema().use { db ->
            seedSnapshotCalendars(db)
            val events = snapshotEvents(db)
            val series = DefaultSeriesRepository(db)
            val raw = vc(
                ve("indexed", ":20300101T090000Z", "SUMMARY:out of window"),
                ve("second", ";VALUE=DATE:20300101", "rDa\r\n\tTe;VALUE=DATE:20260105", "SUMMARY:from RDATE"),
                ve("rdate-only", ";VALUE=DATE:20300102", "RD\r\n ATE;VALUE=DATE:20260106", "SUMMARY:RDATE only"),
            )
            val multi = events.upsertFromRemote(CAL_A, "indexed", "/a/multi.ics", "1", raw).event
            val detached = events.upsertFromRemote(CAL_A, "second", "/a/detached.ics", "2", vc(
                ve("second", ":20260106T100000Z", "RECURRENCE-ID;VALUE=DATE:20260105", "SUMMARY:moved"),
            )).event
            val duplicate = events.upsertFromRemote(CAL_A, "second", "/a/duplicate.ics", "3", vc(
                ve("second", ":20260107T110000Z", "RECURRENCE-ID;VALUE=DATE:20260105", "SUMMARY:lost"),
            )).event
            assertNotEquals(detached.id, duplicate.id)
            assertTrue(multi.hasRdate)
            val floating = events.upsertFromRemote(CAL_A, "floating", "/a/floating.ics", "1",
                vc(ve("floating", ":20260106T114500", "SUMMARY:floating"))).event
            val fallback = events.upsertFromRemote(CAL_A, "fallback", "/a/x.ics", "1",
                vc(ve("fallback", ":20260106T120000Z", "SUMMARY:one second"))).event
            assertEquals(1_000L, fallback.endEpochMs - fallback.startEpochMs)
            db.transaction { it.exec("UPDATE events SET start_epoch_ms = 0, end_epoch_ms = 0, has_rdate = 0") }

            val read = series.query(snapshotWindow("2026-01-06", "2026-01-08"), utc, snapshotBudget)
            assertTrue(read.occurrences.complete)
            assertEquals(setOf("lost", "RDATE only", "floating", "one second"), read.occurrences.items.map { it.effective.summary }.toSet())
            val slot = RecurrenceSlot.CivilDate(LocalDate.parse("2026-01-05"))
            val detail = series.lookup(OccurrenceId.Recurring(SeriesKey(CAL_A, "second"), slot), utc, snapshotBudget)
            assertEquals(setOf(multi.id, detached.id, duplicate.id), detail.expectedRows.keys)
            assertEquals(duplicate.id, (detail.result as ResolveResult.Found).occurrence.ownerEvent.id)
            assertEquals("#AABBCC", detail.calendar?.effectiveColor)
            assertTrue(detail.calendar!!.isReadonly)
            assertEquals(floating.id, read.occurrences.items.first { it.effective.summary == "floating" }.ownerEvent.id)
        }
    }

    @Test
    fun replacingIcsRecomputesRdateIndexFromSavedResource() {
        openInMemorySchema().use { db ->
            seedSnapshotCalendars(db)
            CalendarRepository(db).updateLocalFlags(CAL_A, true, false, null)
            val events = snapshotEvents(db)
            val plain = vc(ve("u", ":20260106T100000Z", "SUMMARY:plain"))
            val recurring = vc(
                ve("u", ":20260106T100000Z", "SUMMARY:main"),
                ve("other", ":20260106T110000Z", "RD\r\n ATE:20260107T110000Z"),
            )
            val path = "/a/u.ics"
            val imported = events.upsertFromRemote(CAL_A, "u", path, "r1", recurring).event
            assertTrue(imported.hasRdate)
            val overwritten = events.upsertFromRemote(CAL_A, "u", path, "r2", plain).event
            assertEquals(imported.id, overwritten.id)
            assertFalse(overwritten.hasRdate)
            val local = events.update(overwritten.id, timed("local", instant("2026-01-06T10:00:00Z")))
            assertFalse(local.hasRdate)
            assertFalse(events.upsertFromRemote(CAL_A, "u", path, "r3", recurring).event.hasRdate)
            val restored = events.resolveConflictTakeRemote(local.id)!!
            assertTrue(restored.hasRdate)
            assertEquals(recurring, restored.icalendarData)
            val edited = events.update(restored.id, timed("again", instant("2026-01-06T10:00:00Z")))
            assertTrue(edited.hasRdate) // 修改索引主组件仍保留第二个 UID 的 RDATE。
        }
    }

    @Test
    fun visibilityFailedDeletesAndConflictRecoveryAreResourceScoped() {
        openInMemorySchema().use { db ->
            seedSnapshotCalendars(db)
            val events = snapshotEvents(db)
            fun insert(uid: String, cal: String = CAL_A) = events.upsertFromRemote(cal, uid, "/$cal/$uid.ics", "1",
                vc(ve(uid, ":20260106T090000Z", "SUMMARY:$uid"))).event
            val hidden = insert("hidden", CAL_B)
            val deleted = insert("deleted")
            val failed = insert("failed")
            val deleteConflict = insert("delete-conflict")
            val liveConflict = insert("live-conflict")
            db.transaction { tx ->
                tx.exec("UPDATE events SET sync_status = 'DELETED_LOCAL' WHERE id = ?", deleted.id)
                tx.exec("UPDATE events SET sync_status = 'ERROR', deleted_at_ms = 5 WHERE id = ?", failed.id)
                tx.exec("UPDATE events SET sync_status = 'CONFLICT', deleted_at_ms = 5 WHERE id = ?", deleteConflict.id)
                tx.exec("UPDATE events SET sync_status = 'CONFLICT' WHERE id = ?", liveConflict.id)
            }
            val repo = DefaultSeriesRepository(db)
            val read = repo.query(snapshotWindow("2026-01-06", "2026-01-08"), utc, snapshotBudget)
            assertEquals(setOf(CAL_A), read.calendars.keys)
            assertEquals(listOf(liveConflict.id), read.occurrences.items.map { it.ownerEvent.id })
            assertEquals(setOf(liveConflict.id, deleteConflict.id), events.listConflicts().map { it.id }.toSet())
            assertEquals(SyncStatus.ERROR, events.get(failed.id)!!.syncStatus)
            for (event in listOf(hidden, deleted, failed, deleteConflict)) {
                val id = OccurrenceId.Single(SeriesKey(event.calendarId, event.uid))
                assertEquals(ResolveResult.Absent, repo.lookup(id, utc, snapshotBudget).result)
                assertEquals(LegacyResolveResult.Expired, repo.resolveLegacy(LegacyOccurrenceRef(event.id), utc, snapshotBudget))
            }
        }
    }

    @Test
    fun singleTransactionKeepsOldCalendarEventAndFiredSnapshotDuringConcurrentCommit() {
        val path = folder.newFile("snapshot.db").absolutePath
        JdbcSqlDatabase(path).use { reader ->
            SchemaMigrator.migrate(reader)
            seedSnapshotCalendars(reader)
            val events = snapshotEvents(reader)
            val main = events.upsertFromRemote(CAL_A, "series", "/a/main.ics", "1",
                vc(ve("series", ":20260106T100000Z", "RRULE:FREQ=DAILY;COUNT=1"))).event
            val moved = events.upsertFromRemote(CAL_A, "series", "/a/ex.ics", "1", vc(
                ve("series", ":20260106T110000Z", "RECURRENCE-ID:20260106T100000Z", "SUMMARY:old"),
            )).event
            FiredReminderRepository(reader).markFired("before", 10)
            JdbcSqlDatabase(path).use { writer ->
                var committed = false
                val intercepted = object : SqlDatabase by reader {
                    override fun <T> transaction(block: (SqlTx) -> T): T = reader.transaction { tx ->
                        block(object : SqlTx by tx {
                            override fun <U> query(sql: String, vararg args: Any?, map: (SqlRow) -> U): List<U> =
                                tx.query(sql, *args) { row ->
                                    val result = map(row)
                                    if (!committed && sql.startsWith(SELECT_EVENT)) {
                                        writer.transaction { update ->
                                            update.exec("UPDATE calendars SET is_visible = 0, local_color = '#000000' WHERE id = ?", CAL_A)
                                            update.exec("UPDATE events SET etag = '2', icalendar_data = replace(icalendar_data, 'old', 'new') WHERE id = ?", moved.id)
                                            update.exec("UPDATE fired_reminders SET fired_at_ms = 20 WHERE reminder_key = 'before'")
                                        }
                                        committed = true
                                    }
                                    result
                                }
                        })
                    }
                }
                val repository = DefaultSeriesRepository(intercepted)
                val id = OccurrenceId.Recurring(SeriesKey(CAL_A, main.uid), RecurrenceSlot.ExactInstant(instant("2026-01-06T10:00:00Z")))
                val detail = repository.lookup(id, utc, snapshotBudget)
                assertTrue(committed)
                assertEquals("old", (detail.result as ResolveResult.Found).occurrence.effective.summary)
                assertEquals("1", detail.expectedRows.getValue(moved.id).etag)
                assertEquals("#AABBCC", detail.calendar?.effectiveColor)
                assertEquals(mapOf("before" to 10L), detail.firedAtMs)
                assertEquals(ResolveResult.Absent, repository.lookup(id, utc, snapshotBudget).result)
            }
        }
    }

    @Test
    fun equivalentRidWithHigherSequenceWinsAcrossDistinctHrefs() {
        openInMemorySchema().use { db ->
            seedSnapshotCalendars(db)
            val events = snapshotEvents(db)
            val older = events.upsertFromRemote(CAL_A, "u", "/a/z-older.ics", "1",
                vc(ve("u", ":20260106T110000Z", "RECURRENCE-ID:20260106T100000Z", "SEQUENCE:1", "SUMMARY:older"))).event
            val newer = events.upsertFromRemote(CAL_A, "u", "/a/a-newer.ics", "2",
                vc(ve("u", ":20260106T120000Z",
                    "RECURRENCE-ID;TZID=America/New_York:20260106T050000", "SEQUENCE:2", "SUMMARY:newer"))).event
            assertNotEquals(older.id, newer.id)

            val repo = DefaultSeriesRepository(db)
            val id = OccurrenceId.Recurring(SeriesKey(CAL_A, "u"), RecurrenceSlot.ExactInstant(instant("2026-01-06T10:00:00Z")))
            val read = repo.query(snapshotWindow("2026-01-06", "2026-01-07"), utc, snapshotBudget)
            assertTrue(read.occurrences.complete)
            val occurrence = read.occurrences.items.single()
            assertEquals(id, occurrence.id)
            assertEquals("newer", occurrence.effective.summary)
            assertEquals(newer.id, occurrence.ownerEvent.id)
            val detail = repo.lookup(id, utc, snapshotBudget)
            assertEquals(ResolveResult.Found(occurrence), detail.result)
            assertEquals(mapOf(older.id to older, newer.id to newer), detail.expectedRows)
        }
    }

    @Test
    fun legacyResolutionAndFiredProofIncludeOtherUidsOutsideTheQueryWindow() {
        openInMemorySchema().use { db ->
            seedSnapshotCalendars(db)
            val events = snapshotEvents(db)
            val due = instant("2026-01-06T09:45:00Z")
            val start = instant("2026-01-06T10:00:00Z")
            val moved = instant("2027-01-06T10:00:00Z")
            val alarm = "BEGIN:VALARM\r\nACTION:DISPLAY\r\nTRIGGER;VALUE=DATE-TIME:20260106T094500Z\r\nEND:VALARM"
            val event = events.upsertFromRemote(CAL_A, "indexed", "/a/multi.ics", "1", vc(
                ve("indexed", ":20260106T100000Z", alarm),
                ve("other", ":20270106T100000Z", "RECURRENCE-ID:20260106T100000Z", alarm),
            )).event
            FiredReminderRepository(db).markFired("${event.id}|$start|abs", due.toEpochMilli())
            val repo = DefaultSeriesRepository(db)
            val ref = LegacyOccurrenceRef(event.id, start.toEpochMilli())
            assertEquals(LegacyResolveResult.Expired, repo.resolveLegacy(ref, utc, snapshotBudget))
            val indexed = OccurrenceId.Single(SeriesKey(CAL_A, "indexed"))
            val other = OccurrenceId.Recurring(SeriesKey(CAL_A, "other"), RecurrenceSlot.ExactInstant(start))
            for ((target, id) in listOf(start to indexed, moved to other)) {
                val resolved = repo.resolveLegacy(ref.copy(targetStartMs = target.toEpochMilli()), utc, snapshotBudget)
                    as LegacyResolveResult.Found
                assertEquals(id, (resolved.detail.result as ResolveResult.Found).occurrence.id)
                assertTrue(resolved.detail.verifiedLegacyFired.isEmpty())
            }
            val window = snapshotWindow("2026-01-06", "2026-01-07")
            val read = repo.query(window, utc, snapshotBudget)
            assertEquals(indexed, read.occurrences.items.single().id)
            assertTrue(read.verifiedLegacyFired.isEmpty())
            assertEquals(indexed, ReminderPlanner.plan(due, utc, read).single().id.occurrenceId)

            // 消除 indexed 的旧起点匹配后，仍可验证窗口内非索引 UID 的唯一提醒。
            events.upsertFromRemote(CAL_A, "indexed", "/a/multi.ics", "2", vc(
                ve("indexed", ":20260105T100000Z", alarm),
                ve("other", ":20260106T100000Z", alarm),
            ))
            val unique = repo.query(window, utc, snapshotBudget)
            val occurrence = unique.occurrences.items.single()
            assertEquals(OccurrenceId.Single(other.seriesKey), occurrence.id)
            val display = occurrence.effective.alarms.single()
            assertEquals(setOf(FiredKeyCodec.encode(AlarmId(occurrence.id, display.index, display.trigger), due)), unique.verifiedLegacyFired)
        }
    }

    @Test
    fun rangeOnAnotherUidMakesLegacyProofIndeterminateWithoutHidingReadyItems() {
        openInMemorySchema().use { db ->
            seedSnapshotCalendars(db)
            val events = snapshotEvents(db)
            val start = instant("2026-01-06T10:00:00Z")
            val due = start.minusSeconds(900)
            val event = events.upsertFromRemote(CAL_A, "indexed", "/a/multi.ics", "1", vc(
                ve("indexed", ":20260106T100000Z", "RRULE:FREQ=DAILY;COUNT=1",
                    "BEGIN:VALARM\r\nACTION:DISPLAY\r\nTRIGGER:-PT15M\r\nEND:VALARM"),
                ve("ranged", ":20260106T110000Z", "RECURRENCE-ID;RANGE=THISANDFUTURE:20260106T100000Z"),
            )).event
            FiredReminderRepository(db).markFired("${event.id}|$start|15", due.toEpochMilli())
            val repo = DefaultSeriesRepository(db)
            val read = repo.query(snapshotWindow("2026-01-06", "2026-01-07"), utc, snapshotBudget)
            assertEquals(Completeness.Partial(setOf(StopReason.UNSUPPORTED)), read.occurrences.completeness)
            assertEquals("indexed", read.occurrences.items.single().id.seriesKey.uid)
            assertTrue(read.verifiedLegacyFired.isEmpty())
            val ranged = OccurrenceId.Recurring(SeriesKey(CAL_A, "ranged"), RecurrenceSlot.ExactInstant(start))
            assertEquals(ResolveResult.Indeterminate(StopReason.UNSUPPORTED), repo.lookup(ranged, utc, snapshotBudget).result)
            for (ref in listOf(LegacyOccurrenceRef(event.id), LegacyOccurrenceRef(event.id, start.toEpochMilli()))) {
                assertEquals(LegacyResolveResult.Indeterminate(StopReason.UNSUPPORTED), repo.resolveLegacy(ref, utc, snapshotBudget))
            }
            assertEquals(LegacyResolveResult.Indeterminate(StopReason.UNSUPPORTED),
                repo.resolveLegacy(LegacyOccurrenceRef(event.id, start.toEpochMilli()), utc, ExpansionBudget(0, 0)))
        }
    }

    @Test
    fun legacySummaryRequiresExactlyOneActiveRecurringMasterForResource() {
        openInMemorySchema().use { db ->
            seedSnapshotCalendars(db)
            val events = snapshotEvents(db)
            val first = ve("first", ":20260106T100000Z", "RRULE:FREQ=DAILY;COUNT=1")
            val second = ve("second", ":20260106T110000Z", "RRULE:FREQ=DAILY;COUNT=2")
            val cancelledFirst = ve("first", ":20260106T100000Z", "RRULE:FREQ=DAILY;COUNT=1", "STATUS:CANCELLED")
            val event = events.upsertFromRemote(CAL_A, "first", "/a/multi.ics", "1", vc(first, second)).event
            val repo = DefaultSeriesRepository(db)
            val ref = LegacyOccurrenceRef(event.id)
            assertEquals(LegacyResolveResult.Expired, repo.resolveLegacy(ref, utc, snapshotBudget))
            events.upsertFromRemote(CAL_A, "first", "/a/multi.ics", "2", vc(cancelledFirst, second))
            val summary = repo.resolveLegacy(ref, utc, snapshotBudget) as LegacyResolveResult.SeriesSummary
            assertEquals(event.id, summary.event.id)
            assertEquals("FREQ=DAILY;COUNT=2", summary.masterRrule)

            val id = OccurrenceId.Recurring(SeriesKey(CAL_A, "first"), RecurrenceSlot.ExactInstant(instant("2026-01-06T10:00:00Z")))
            val detail = repo.lookup(id, utc, snapshotBudget)
            assertEquals(ResolveResult.Absent, detail.result)
            assertNull(detail.masterRrule)
        }
    }

    @Test
    fun legacySummaryExpiresWhenTheResourceAlsoIdentifiesAnOccurrence() {
        openInMemorySchema().use { db ->
            seedSnapshotCalendars(db)
            val events = snapshotEvents(db)
            val first = ve("first", ":20260106T100000Z", "RRULE:FREQ=DAILY;COUNT=1")
            val second = ve("second", ":20260106T110000Z", "RRULE:FREQ=DAILY;COUNT=2")
            val single = ve("third", ":20260106T120000Z")
            val detached = ve("third", ":20260106T130000Z", "RECURRENCE-ID:20260106T120000Z")
            val cases = listOf(
                "one recurring master and a single" to vc(first, single),
                "two recurring masters and a single" to vc(first, second, single),
                "two recurring masters and a detached override" to vc(first, second, detached),
            )
            val repo = DefaultSeriesRepository(db)
            for ((index, case) in cases.withIndex()) {
                val (description, ics) = case
                val event = events.upsertFromRemote(CAL_A, "first", "/a/multi.ics", "$index", ics).event
                assertEquals(description, LegacyResolveResult.Expired,
                    repo.resolveLegacy(LegacyOccurrenceRef(event.id), utc, snapshotBudget))
            }
        }
    }

    @Test
    fun legacyInstantChecksFloatingOccurrencesInOtherUids() {
        openInMemorySchema().use { db ->
            seedSnapshotCalendars(db)
            val events = snapshotEvents(db)
            fun save(floatingStart: String, etag: String) = events.upsertFromRemote(CAL_A, "abs", "/a/multi.ics", etag, vc(
                ve("abs", ":20260106T100000Z"),
                ve("flt", floatingStart),
            )).event
            val event = save(":20260106T120000", "1")
            val repo = DefaultSeriesRepository(db)
            val start = instant("2026-01-06T10:00:00Z").toEpochMilli()
            val refs = listOf(
                LegacyOccurrenceRef(event.id, occurrenceStartMs = start),
                LegacyOccurrenceRef(event.id, targetStartMs = start),
            )
            for (ref in refs) {
                assertEquals(LegacyResolveResult.Expired, repo.resolveLegacy(ref, utc, snapshotBudget))
                assertEquals(LegacyResolveResult.Indeterminate(StopReason.STEPS),
                    repo.resolveLegacy(ref, utc, ExpansionBudget(2, 10_000)))
            }

            save(":20260108T120000", "2")
            for (ref in refs) {
                val found = repo.resolveLegacy(ref, utc, snapshotBudget) as LegacyResolveResult.Found
                assertEquals(OccurrenceId.Single(SeriesKey(CAL_A, "abs")),
                    (found.detail.result as ResolveResult.Found).occurrence.id)
            }
        }
    }

    @Test
    fun confirmedFirstGroupSurvivesSecondGroupExhaustingSharedBudget() {
        openInMemorySchema().use { db ->
            seedSnapshotCalendars(db)
            val events = snapshotEvents(db)
            fun put(uid: String, vararg fields: String) = events.upsertFromRemote(CAL_A, uid, "/a/$uid.ics", "1",
                vc(ve(uid, ":20260106T090000Z", *fields))).event
            val first = put("a-first")
            val second = put("b-second")
            val bad = put("z-bad", "RRULE:FREQ=DAILY;X-UNKNOWN=1")
            val repo = DefaultSeriesRepository(db)
            val window = snapshotWindow("2026-01-06", "2026-01-07")
            val full = repo.query(window, utc, snapshotBudget)
            assertEquals(listOf(first.id, second.id), full.occurrences.items.map { it.ownerEvent.id })
            assertEquals(setOf(StopReason.UNSUPPORTED), full.occurrences.reasons)
            val read = repo.query(window, utc, ExpansionBudget(2, 10_000))
            assertEquals(listOf(full.occurrences.items.first()), read.occurrences.items)
            assertEquals(setOf(StopReason.UNSUPPORTED, StopReason.STEPS), read.occurrences.reasons)
            assertEquals(LegacyResolveResult.Indeterminate(StopReason.UNSUPPORTED),
                repo.resolveLegacy(LegacyOccurrenceRef(bad.id), utc, snapshotBudget))
        }
    }
}
