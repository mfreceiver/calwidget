package cn.vectory.calwidget.reminder

import cn.vectory.calwidget.core.domain.AlarmId
import cn.vectory.calwidget.core.domain.ReminderPlanner
import cn.vectory.calwidget.core.series.AlarmSpec
import cn.vectory.calwidget.core.series.DefaultOccurrenceIdCodec
import cn.vectory.calwidget.core.series.OccurrenceId
import cn.vectory.calwidget.core.series.ResolveResult
import cn.vectory.calwidget.core.series.SeriesKey
import cn.vectory.calwidget.core.series.StopReason
import cn.vectory.calwidget.core.storage.LegacyOccurrenceRef
import cn.vectory.calwidget.core.storage.SeriesRepository
import cn.vectory.calwidget.core.storage.Snooze
import cn.vectory.calwidget.core.storage.legacySnoozeKey
import cn.vectory.calwidget.fixtures.OccurrenceStore
import cn.vectory.calwidget.fixtures.vevent
import cn.vectory.calwidget.ui.detail.DetailTarget
import cn.vectory.calwidget.ui.detail.EventDetailUiState
import cn.vectory.calwidget.ui.detail.readOccurrenceDetail
import cn.vectory.calwidget.core.storage.LegacyResolveResult
import org.junit.Assert.*
import org.junit.Test
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset

internal class RecordedReminders : ReminderOutput {
    val posted = mutableListOf<ReminderNotice>()
    val scheduled = mutableListOf<Pair<Snooze, Instant>>()
    val cancelled = mutableListOf<Snooze>()
    val cancelledNotices = mutableListOf<String>()
    val cancelledLegacy = mutableListOf<LegacyOccurrenceRef>()
    var legacyNeedsNewNotice = false

    override fun post(notice: ReminderNotice, zone: java.time.ZoneId): Boolean = posted.add(notice)
    override fun schedule(row: Snooze, at: Instant) { scheduled += row to at }
    override fun cancel(row: Snooze) { cancelled += row }
    override fun cancelNotice(tag: String) { cancelledNotices += tag }
    override fun cancelLegacyNotice(ref: LegacyOccurrenceRef) { cancelledLegacy += ref }
    override fun legacyNeedsNewNotice() { legacyNeedsNewNotice = true }
}

class ReminderIdentityTest {
    private val utc = ZoneOffset.UTC
    private val eight = Instant.parse("2026-03-02T08:00:00Z")

    @Test
    fun twoAbsoluteAndTwoEqualOffsetAlarmsKeepTheirOwnIdentityAndEffectivePayload() = OccurrenceStore().use { store ->
        val uid = "ev"
        store.insert(uid, vevent(uid, ":20260301T090000Z", "RRULE:FREQ=DAILY;COUNT=3", "SUMMARY:主"))
        store.insert(uid, vevent(uid, ":20260302T090000Z", "RECURRENCE-ID:20260302T090000Z", "DTSTAMP:20260301T000000Z",
            "SUMMARY:落选", "LOCATION:落选", displayAlarm("-PT15M")), variant = "loser")
        val winner = store.insert(uid, vevent(uid, ":20260302T090000Z", "RECURRENCE-ID:20260302T090000Z",
            "DTSTAMP:20260301T010000Z", "SUMMARY:胜出", "DESCRIPTION:备注", "LOCATION:会议室",
            displayAlarm("20260302T080000Z", ";VALUE=DATE-TIME"), displayAlarm("20260302T083000Z", ";VALUE=DATE-TIME"),
            displayAlarm("-PT30M"), displayAlarm("-PT30M")), variant = "winner")
        val read = readReminderCandidates(store.series, eight, utc)
        val plan = ReminderPlanner.plan(eight, utc, read)
        assertEquals(4, plan.size)
        assertEquals(listOf(0, 1, 2, 3), plan.map { it.id.index })
        assertEquals(setOf(winner.id), plan.map { it.occurrence.ownerEvent.id }.toSet())
        val output = RecordedReminders()
        val delivery = ReminderDelivery(store.series, store.snoozes, store.fired::markFired, output)
        val appointments = plan.map { AlarmAppointment(it.id, it.triggerAt) }
        assertEquals(4, appointments.map { it.alarmKey }.toSet().size)
        for (appointment in appointments) {
            assertEquals(appointment, AlarmAppointment.decode(appointment.firedKey))
            val current = ReminderRequest.Current(ReminderAction.FIRE, appointment)
            repeat(2) { delivery.handle(current, appointment.expectedAt, utc) }
        }
        assertEquals(4, output.posted.size)
        assertEquals(appointments.map { it.alarmKey }, output.posted.map { it.tag })
        for (notice in output.posted) {
            assertEquals("胜出", notice.occurrence.effective.summary)
            assertEquals("备注", notice.occurrence.effective.description)
            assertEquals("会议室", notice.occurrence.effective.location)
            val token = DefaultOccurrenceIdCodec.encode(notice.occurrence.id)
            val detail = (readOccurrenceDetail(store.series, DetailTarget.Token(token), utc) as LegacyResolveResult.Found).detail
            assertEquals(notice.occurrence, (detail.result as ResolveResult.Found).occurrence)
        }
    }

    @Test
    fun singleMoveKeepsAlarmIdWithNewAppointmentAndOriginalNoticeUsesSingleDetail() = OccurrenceStore().use { store ->
        fun put(at: String) = store.insert("single", vevent("single", at, displayAlarm("-PT15M")))
        put(":20260302T081500Z")
        val output = RecordedReminders()
        val delivery = ReminderDelivery(store.series, store.snoozes, store.fired::markFired, output)
        val id = AlarmId(OccurrenceId.Single(SeriesKey("cal", "single")), 0, AlarmSpec.Relative(Duration.ofMinutes(-15)))
        val old = AlarmAppointment(id, eight)
        delivery.handle(ReminderRequest.Current(ReminderAction.FIRE, old), eight, utc)
        val row = output.posted.single().occurrence
        assertFalse(EventDetailUiState(false, row.ownerEvent, output.posted.single().calendar, row).recurring)
        put(":20260302T090500Z")
        val nine = eight.plusSeconds(50 * 60L)
        val new = AlarmAppointment(id, nine)
        assertNotEquals(old.firedKey, new.firedKey)
        delivery.handle(ReminderRequest.Current(ReminderAction.FIRE, old), nine, utc)
        delivery.handle(ReminderRequest.Current(ReminderAction.FIRE, new), nine, utc)
        assertEquals(2, output.posted.size)
        assertEquals(output.posted.first().tag, output.posted.last().tag)
    }

    @Test
    fun snoozeReplacementRestoreReplayAndVisibilityAreCheckedAgainstStoredTuple() = OccurrenceStore().use { store ->
        store.insert("s", vevent("s", ":20260302T081500Z", displayAlarm("-PT15M")))
        val id = AlarmId(OccurrenceId.Single(SeriesKey("cal", "s")), 0, AlarmSpec.Relative(Duration.ofMinutes(-15)))
        val appointment = AlarmAppointment(id, eight)
        val output = RecordedReminders()
        val delivery = ReminderDelivery(store.series, store.snoozes, store.fired::markFired, output)
        val snooze = ReminderRequest.Current(ReminderAction.SNOOZE, appointment)
        delivery.handle(snooze, eight, utc)
        assertTrue(output.scheduled.isEmpty())
        delivery.handle(ReminderRequest.Current(ReminderAction.FIRE, appointment), eight, utc)
        delivery.handle(snooze, eight, utc)
        val prior = output.scheduled.last().first
        delivery.handle(snooze, eight.plusSeconds(3), utc)
        val current = output.scheduled.last().first
        assertEquals(listOf(prior), output.cancelled)
        assertNotEquals(prior.dueAtMs, current.dueAtMs)

        val restored = RecordedReminders()
        val afterBoot = ReminderDelivery(store.series, store.snoozes, store.fired::markFired, restored)
        val now = eight.plusSeconds(4)
        afterBoot.recheckSnooze(store.snoozes.list().single(), now, utc, deliver = false)
        assertEquals(current to Instant.ofEpochMilli(current.dueAtMs), restored.scheduled.single())
        afterBoot.handle(ReminderRequest.Current(ReminderAction.SNOOZE_FIRE, appointment, prior.dueAtMs),
            Instant.ofEpochMilli(prior.dueAtMs), utc)
        assertTrue(restored.posted.isEmpty())
        val fire = ReminderRequest.Current(ReminderAction.SNOOZE_FIRE, appointment, current.dueAtMs)
        afterBoot.handle(fire, Instant.ofEpochMilli(current.dueAtMs - 1), utc)
        assertTrue(restored.posted.isEmpty())
        repeat(2) { afterBoot.handle(fire, Instant.ofEpochMilli(current.dueAtMs), utc) }
        assertEquals(appointment.alarmKey, restored.posted.single().tag)
        assertTrue(store.snoozes.list().isEmpty())

        delivery.handle(snooze, eight.plusSeconds(700), utc)
        val hidden = store.snoozes.list().single()
        store.calendars.updateLocalFlags("cal", false, false, null)
        afterBoot.handle(ReminderRequest.Current(ReminderAction.SNOOZE_FIRE, appointment, hidden.dueAtMs),
            Instant.ofEpochMilli(hidden.dueAtMs), utc)
        assertTrue(store.snoozes.list().isEmpty())
        assertEquals(hidden, restored.cancelled.last())
        assertEquals(1, restored.posted.size)
    }

    @Test
    fun legacySnoozeActionsUseDedicatedEvidenceAndReplayWithoutAlarmSelection() = OccurrenceStore().use { store ->
        val row = store.insert("old", vevent("old", ":20260302T081500Z", "SUMMARY:新版正文", displayAlarm("-PT15M")))
        val ref = LegacyOccurrenceRef(row.id, eight.plusSeconds(900).toEpochMilli())
        val output = RecordedReminders()
        val delivery = ReminderDelivery(store.series, store.snoozes, store.fired::markFired, output)
        val button = ReminderRequest.Legacy(ReminderAction.SNOOZE, ref, null, null, "calwidget://snooze")
        delivery.handle(button, eight, utc)
        val snooze = output.scheduled.single().first
        assertTrue(store.fired.isFired(legacySnoozeKey(snooze)))
        assertEquals(listOf(ref), output.cancelledLegacy)
        val alarm = checkNotNull(cn.vectory.calwidget.core.domain.AlarmIdCodec.decode(snooze.alarmKey))
        val appointment = AlarmAppointment(alarm, eight)
        assertFalse(store.fired.isFired(appointment.firedKey))
        delivery.handle(ReminderRequest.Current(ReminderAction.SNOOZE_FIRE, appointment, snooze.dueAtMs),
            Instant.ofEpochMilli(snooze.dueAtMs), utc)
        assertEquals("新版正文", output.posted.single().occurrence.effective.summary)
        assertFalse(store.fired.isFired(appointment.firedKey))

        val legacyFire = ReminderRequest.Legacy(ReminderAction.SNOOZE_FIRE, ref, null, null, "calwidget://snooze-fire")
        repeat(2) { delivery.handle(legacyFire, eight.plusSeconds(600), utc) }
        assertEquals(2, output.posted.size)
        assertNull(output.posted.last().snooze)
        assertFalse(store.fired.isFired(appointment.firedKey))
    }

    @Test
    fun retryableLookupRetainsSnoozeWithoutMarkingItDelivered() = OccurrenceStore().use { store ->
        store.insert("p", vevent("p", ":20260302T081500Z", displayAlarm("-PT15M")))
        val id = AlarmId(OccurrenceId.Single(SeriesKey("cal", "p")), 0, AlarmSpec.Relative(Duration.ofMinutes(-15)))
        val appointment = AlarmAppointment(id, eight)
        val row = Snooze("cal", appointment.alarmKey, eight.epochSecond, eight.plusSeconds(600).toEpochMilli())
        store.snoozes.replace(row, legacyAction = true)
        val pending = object : SeriesRepository by store.series {
            override fun lookup(id: OccurrenceId, zone: java.time.ZoneId, budget: cn.vectory.calwidget.core.series.ExpansionBudget) =
                store.series.lookup(id, zone, budget).copy(result = ResolveResult.Indeterminate(StopReason.CPU))
        }
        val output = RecordedReminders()
        val delivery = ReminderDelivery(pending, store.snoozes, store.fired::markFired, output)
        assertEquals(DeliveryResult.RETRY, delivery.recheckSnooze(row, Instant.ofEpochMilli(row.dueAtMs), utc, deliver = true))
        assertEquals(listOf(row), store.snoozes.list())
        assertTrue(output.posted.isEmpty())
        assertTrue(store.fired.isFired(legacySnoozeKey(row)))
    }

    @Test
    fun previousCivilDayAlarmFromBeyondPlanBoundaryIsIncluded() = OccurrenceStore().use { store ->
        val now = Instant.parse("2026-03-02T23:00:00Z")
        store.insert("all", vevent("all", ";VALUE=DATE:20260317", displayAlarm("-PT3H")))
        val read = readReminderCandidates(store.series, now, utc)
        assertEquals(Instant.parse("2026-03-16T21:00:00Z"), ReminderPlanner.plan(now, utc, read).single().triggerAt)
    }

    @Test
    fun absoluteAndLongLeadTriggersAreFoundOutsideTheAgendaWindow() = OccurrenceStore().use { store ->
        store.insert("absolute", vevent("absolute", ":20301101T100000Z", displayAlarm("20260302T083000Z", ";VALUE=DATE-TIME")))
        store.insert("advance", vevent("advance", ":20260602T080000Z", displayAlarm("-P92D")))
        val plan = ReminderPlanner.plan(eight, utc, readReminderCandidates(store.series, eight, utc))
        assertEquals(listOf("advance", "absolute"), plan.map { it.occurrence.id.seriesKey.uid })
        assertEquals(listOf(eight, eight.plusSeconds(1800)), plan.map { it.triggerAt })
    }

    @Test
    fun legacyNegativeAndPositiveMinutesMatchWhileOldAbsoluteTimeAndDuplicateOffsetsDoNot() = OccurrenceStore().use { store ->
        val early = store.insert("a", vevent("a", ";VALUE=DATE:20260302", displayAlarm("PT9H")))
        val date = "2026-03-02"
        val midnight = Instant.parse("2026-03-02T00:00:00Z")
        val nine = Instant.parse("2026-03-02T09:00:00Z")
        fun planned() = ReminderPlanner.plan(nine, utc, readReminderCandidates(store.series, nine, utc))
        store.fired.markFired("${early.id}|$midnight|-540", nine.toEpochMilli())
        assertTrue(planned().isEmpty())

        val candidate = store.insert("b", vevent("b", ";VALUE=DATE:20260302", displayAlarm("PT9H")))
        store.fired.markFired("${candidate.id}|$date|540", nine.toEpochMilli())
        assertTrue(planned().isEmpty())

        val changed = store.insert("c", vevent("c", ":20260302T100000Z", displayAlarm("20260302T085000Z", ";VALUE=DATE-TIME")))
        store.fired.markFired("${changed.id}|2026-03-02T10:00:00Z|abs", eight.toEpochMilli())
        val same = store.insert("d", vevent("d", ";VALUE=DATE:20260302", displayAlarm("PT9H"), displayAlarm("PT9H")))
        store.fired.markFired("${same.id}|$date|540", nine.toEpochMilli())
        val remaining = planned()
        assertEquals(3, remaining.size)
        assertEquals(listOf("c", "d", "d"), remaining.map { it.occurrence.id.seriesKey.uid })
    }
}
