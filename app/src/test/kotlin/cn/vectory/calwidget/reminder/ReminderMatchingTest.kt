package cn.vectory.calwidget.reminder

import cn.vectory.calwidget.core.series.DateRange
import cn.vectory.calwidget.core.series.InstantRange
import cn.vectory.calwidget.core.storage.LegacyOccurrenceRef
import cn.vectory.calwidget.fixtures.OccurrenceStore
import cn.vectory.calwidget.fixtures.vevent
import org.junit.Assert.*
import org.junit.Test
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset

class ReminderMatchingTest {
    private val day = LocalDate.parse("2026-03-02")
    private val finalAt = Instant.parse("2026-03-04T10:00:00Z")
    private val utc = ZoneOffset.UTC

    @Test
    fun legacyMasterSnoozeActionsFollowTheDetachedOverride() = OccurrenceStore().use { store ->
        val uid = "u1"
        val alarm = displayAlarm("-PT15M")
        val master = store.insert(uid, vevent(uid, ":20260303T100000Z", "RRULE:FREQ=DAILY;COUNT=2",
            "SUMMARY:原日程", "LOCATION:旧地点", alarm))
        val override = store.insert(uid, vevent(uid, ":20260304T100000Z", "RECURRENCE-ID:20260304T100000Z",
            "SUMMARY:更新后的日程", "LOCATION:新地点", alarm), variant = "override")
        val ref = LegacyOccurrenceRef(master.id, finalAt.toEpochMilli())
        val output = RecordedReminders()
        val delivery = ReminderDelivery(store.series, store.snoozes, store.fired::markFired, output)
        val firedAt = finalAt.minus(Duration.ofMinutes(15))
        val due = firedAt.plus(Duration.ofMinutes(10))

        assertEquals(DeliveryResult.DONE,
            delivery.handle(ReminderRequest.Legacy(ReminderAction.SNOOZE, ref, null, null, null), firedAt, utc))
        val snooze = store.snoozes.list().single()
        assertEquals(listOf(ref), output.cancelledLegacy)
        assertEquals(due.toEpochMilli(), snooze.dueAtMs)
        assertEquals(firedAt.epochSecond, snooze.expectedAtS)
        assertEquals(snooze to due, output.scheduled.single())

        val legacyFire = ReminderRequest.Legacy(ReminderAction.SNOOZE_FIRE, ref, null, null, "calwidget://snooze-fire")
        repeat(2) { assertEquals(DeliveryResult.DONE, delivery.handle(legacyFire, due, utc)) }
        val notice = output.posted.single()
        assertTrue(notice.tag.startsWith("legacy-snooze-fire."))
        assertNull(notice.snooze)
        assertEquals(override.id, notice.occurrence.ownerEvent.id)
        assertEquals("更新后的日程", notice.occurrence.effective.summary)
        assertEquals("新地点", notice.occurrence.effective.location)
    }

    @Test
    fun dateOnlySnoozeRevalidatesAndSupportsTimedOverride() = OccurrenceStore().use { store ->
        val event = store.insert("u", vevent("u", ";VALUE=DATE:20260302", "RRULE:FREQ=DAILY;COUNT=1"),
            vevent("u", ":20260304T100000Z", "RECURRENCE-ID;VALUE=DATE:20260302", displayAlarm("-PT1H")))
        val ref = LegacyOccurrenceRef(event.id, finalAt.toEpochMilli(), day.toEpochDay(), finalAt.toEpochMilli())
        val output = RecordedReminders()
        val delivery = ReminderDelivery(store.series, store.snoozes, store.fired::markFired, output)
        delivery.handle(ReminderRequest.Legacy(ReminderAction.SNOOZE_FIRE, ref, null, null, null), finalAt, utc)
        assertEquals(finalAt, (output.posted.single().occurrence.span as InstantRange).start)

        store.insert("u", vevent("u", ";VALUE=DATE:20260302", "RRULE:FREQ=DAILY;COUNT=1", "EXDATE;VALUE=DATE:20260302"))
        val dateOnly = LegacyOccurrenceRef(event.id, allDayEpochDay = day.toEpochDay())
        delivery.handle(ReminderRequest.Legacy(ReminderAction.SNOOZE_FIRE, dateOnly, null, null, null), finalAt, utc)
        assertEquals(1, output.posted.size)
    }

    @Test
    fun allDayOverrideMatchesItsExactTimedSlotButNeverTheNextSlot() = OccurrenceStore().use { store ->
        val event = store.insert("u", vevent("u", ":20260302T100000Z", "RRULE:FREQ=DAILY;COUNT=1"),
            vevent("u", ";VALUE=DATE:20260304", "RECURRENCE-ID:20260302T100000Z", displayAlarm("PT9H")))
        val target = LocalDate.parse("2026-03-04")
        val original = Instant.parse("2026-03-02T10:00:00Z")
        val right = LegacyOccurrenceRef(event.id, original.toEpochMilli(), targetEpochDay = target.toEpochDay())
        val voice = RecordedReminders()
        val delivery = ReminderDelivery(store.series, store.snoozes, store.fired::markFired, voice)
        delivery.handle(ReminderRequest.Legacy(ReminderAction.SNOOZE_FIRE, right, null, null, null), finalAt, utc)
        assertEquals(DateRange(target, target.plusDays(1)), voice.posted.single().occurrence.span)
        val wrong = right.copy(occurrenceStartMs = original.plusSeconds(86400).toEpochMilli())
        delivery.handle(ReminderRequest.Legacy(ReminderAction.SNOOZE_FIRE, wrong, null, null, null), finalAt, utc)
        assertEquals(1, voice.posted.size)
    }
}
