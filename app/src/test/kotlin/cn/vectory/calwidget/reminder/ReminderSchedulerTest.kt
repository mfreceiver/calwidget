package cn.vectory.calwidget.reminder

import cn.vectory.calwidget.core.domain.ReminderPlanner
import cn.vectory.calwidget.core.series.Completeness
import cn.vectory.calwidget.core.series.ExpansionResult
import cn.vectory.calwidget.core.series.StopReason
import cn.vectory.calwidget.core.storage.ReminderRead
import cn.vectory.calwidget.fixtures.OccurrenceStore
import cn.vectory.calwidget.fixtures.vevent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset

class ReminderSchedulerTest {
    private val now = Instant.parse("2026-03-02T08:00:00Z")
    private val utc = ZoneOffset.UTC

    @Test
    fun permanentPartialRefreshesTomorrowAndThenFindsTheFutureAlarm() = OccurrenceStore().use { store ->
        store.insert("unsupported", vevent("unsupported", ":20260302T090000Z",
            "RRULE:FREQ=DAILY;BYHOUR=9", displayAlarm("-PT15M")))
        store.insert("later", vevent("later", ":20260317T080000Z", displayAlarm("-PT15M")))
        val read = readReminderCandidates(store.series, now, utc)
        val partial = read.candidates.completeness as Completeness.Partial
        assertEquals(setOf(StopReason.UNSUPPORTED), partial.reasons)
        assertFalse(partial.retryable)
        assertEquals(setOf("cal"), read.calendars.keys)
        val next = ReminderPlanner.plan(now, utc, read).firstOrNull()
        assertNull(next)

        val scheduled = mutableListOf<Pair<Instant, AlarmAppointment?>>()
        rescheduleChainHead(
            now, read, next, retryDelivery = false, failed = null,
            scheduleHead = { at, appointment -> scheduled += at to appointment },
            cancelHead = { error("可见日历应保留提醒链") },
        )
        val tomorrow = now.plus(Duration.ofDays(1))
        assertEquals(listOf(tomorrow to null), scheduled)
        assertEquals("later",
            ReminderPlanner.plan(tomorrow, utc, readReminderCandidates(store.series, tomorrow, utc))
                .single().id.occurrenceId.seriesKey.uid)
    }

    @Test
    fun completeReadWithoutVisibleCalendarsCancelsChainHead() = OccurrenceStore().use { store ->
        store.calendars.updateLocalFlags("cal", false, false, null)
        val read = readReminderCandidates(store.series, now, utc)
        assertTrue(read.calendars.isEmpty())
        assertEquals(Completeness.Complete, read.candidates.completeness)

        var cancellations = 0
        rescheduleChainHead(
            now, read, ReminderPlanner.plan(now, utc, read).firstOrNull(), retryDelivery = false, failed = null,
            scheduleHead = { _, _ -> error("没有可见日历时应取消提醒链") },
            cancelHead = { cancellations++ },
        )
        assertEquals(1, cancellations)
    }

    @Test
    fun deliveryRetryBacksOffInsteadOfPingingWithTheQueuedDueAlarm() = OccurrenceStore().use { store ->
        store.insert("twice", vevent("twice", ":20260302T090000Z",
            displayAlarm("-PT15M"), displayAlarm("-PT10M")))
        val at = Instant.parse("2026-03-02T08:50:00Z")
        val read = readReminderCandidates(store.series, at, utc)
        val plan = ReminderPlanner.plan(at, utc, read)
        assertEquals(2, plan.size)
        val failed = AlarmAppointment(plan.last().id, plan.last().triggerAt)
        val next = plan.first()
        assertTrue(next.triggerAt <= at)

        val scheduled = mutableListOf<Pair<Instant, AlarmAppointment?>>()
        rescheduleChainHead(
            at, read, next, retryDelivery = true, failed = failed,
            scheduleHead = { trigger, appointment -> scheduled += trigger to appointment },
            cancelHead = { error("投递重试应保留提醒链") },
        )
        assertEquals(listOf(at.plusSeconds(60) to failed), scheduled)
    }

    @Test
    fun retryablePartialStillDeliversTheDueAlarmImmediately() = OccurrenceStore().use { store ->
        store.insert("due", vevent("due", ":20260302T080000Z", displayAlarm("-PT15M")))
        val read = readReminderCandidates(store.series, now, utc)
        val plan = ReminderPlanner.plan(now, utc, read)
        assertEquals(1, plan.size)
        val next = plan.single()
        assertTrue(next.triggerAt <= now)
        val retryable = ReminderRead(
            calendars = read.calendars,
            candidates = ExpansionResult(read.candidates.items, Completeness.Partial(setOf(StopReason.STEPS))),
            firedAtMs = read.firedAtMs,
            verifiedLegacyFired = read.verifiedLegacyFired,
        )

        val scheduled = mutableListOf<Pair<Instant, AlarmAppointment?>>()
        rescheduleChainHead(
            now, retryable, next, retryDelivery = false, failed = null,
            scheduleHead = { trigger, appointment -> scheduled += trigger to appointment },
            cancelHead = { error("retryable 部分结果不应吞掉已到期提醒") },
        )
        assertEquals(listOf(next.triggerAt to AlarmAppointment(next.id, next.triggerAt)), scheduled)
    }

    @Test
    fun failedAppointmentBacksOffWithAnotherAlarmDueAtTheSameTime() = OccurrenceStore().use { store ->
        store.insert("same-time", vevent("same-time", ":20260302T081500Z",
            displayAlarm("-PT15M"), displayAlarm("-PT15M")))
        val read = readReminderCandidates(store.series, now, utc)
        val plan = ReminderPlanner.plan(now, utc, read)
        assertEquals(listOf(now, now), plan.map { it.triggerAt })
        val failed = AlarmAppointment(plan.first().id, now)
        val next = plan.last()
        assertTrue(failed.id != next.id)

        val scheduled = mutableListOf<Pair<Instant, AlarmAppointment?>>()
        rescheduleChainHead(
            now, read, next, retryDelivery = false, failed = failed,
            scheduleHead = { trigger, appointment -> scheduled += trigger to appointment },
            cancelHead = { error("投递失败应保留提醒链") },
        )
        assertEquals(listOf(now.plusSeconds(60) to failed), scheduled)
    }

    @Test
    fun deliveryRetryKeepsAlarmDueBeforeBackoffAtItsTriggerTime() = OccurrenceStore().use { store ->
        store.insert("soon", vevent("soon", ":20260302T081530Z", displayAlarm("-PT15M")))
        val read = readReminderCandidates(store.series, now, utc)
        val next = ReminderPlanner.plan(now, utc, read).single()
        assertEquals(now.plusSeconds(30), next.triggerAt)

        val scheduled = mutableListOf<Pair<Instant, AlarmAppointment?>>()
        rescheduleChainHead(
            now, read, next, retryDelivery = true, failed = null,
            scheduleHead = { trigger, appointment -> scheduled += trigger to appointment },
            cancelHead = { error("即将到期的提醒应保留预约") },
        )
        assertEquals(listOf(next.triggerAt to AlarmAppointment(next.id, next.triggerAt)), scheduled)
    }

    @Test
    fun retryablePartialRefreshesWithoutAnAppointmentWhenNextAlarmIsAtBackoff() = OccurrenceStore().use { store ->
        store.insert("later", vevent("later", ":20260302T081600Z", displayAlarm("-PT15M")))
        val read = readReminderCandidates(store.series, now, utc)
        val partial = Completeness.Partial(setOf(StopReason.STEPS))
        val retryable = read.copy(candidates = read.candidates.copy(completeness = partial))
        assertTrue(partial.retryable)
        val next = ReminderPlanner.plan(now, utc, retryable).single()
        assertEquals(now.plusSeconds(60), next.triggerAt)

        val scheduled = mutableListOf<Pair<Instant, AlarmAppointment?>>()
        rescheduleChainHead(
            now, retryable, next, retryDelivery = false, failed = null,
            scheduleHead = { trigger, appointment -> scheduled += trigger to appointment },
            cancelHead = { error("可重试的部分结果应安排刷新") },
        )
        assertEquals(listOf(now.plusSeconds(60) to null), scheduled)
    }
}
