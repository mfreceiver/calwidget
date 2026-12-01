package cn.vectory.calwidget.core.series

import cn.vectory.calwidget.core.series.SeriesAssemblyFixtures.TEST_UTC
import cn.vectory.calwidget.core.series.SeriesAssemblyFixtures.assemble
import cn.vectory.calwidget.core.series.SeriesAssemblyFixtures.component
import cn.vectory.calwidget.core.series.SeriesAssemblyFixtures.row
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId

class TemporalDomainTest {
    @Test
    fun `Apia 跳日保留民用日期槽并且只有定时窗为空`() {
        val zone = ZoneId.of("Pacific/Apia")
        val start = LocalDate.of(2011, 12, 29)
        val skippedDay = start.plusDays(1)
        val dates = DateRange(skippedDay, skippedDay.plusDays(1))
        val window = QueryWindow.forDates(dates, zone)
        assertEquals(dates, window.dates)
        assertEquals(window.instants.start, window.instants.endExcl)

        val row = row("apia", component("""
            DTSTART;VALUE=DATE:20111229
            DTEND;VALUE=DATE:20120101
            RDATE;VALUE=DATE:20111230,20111231
        """))
        val series = assemble(row, zone = zone).series
        val master = requireNotNull(series.master)
        val slots = listOf(requireNotNull(master.startSlot(zone))) + series.rdates
        assertEquals((0L..2L).map { RecurrenceSlot.CivilDate(start.plusDays(it)) }, slots)
        assertEquals(3, slots.map { OccurrenceId.Recurring(series.key, it) }.toSet().size)
        assertTrue(window.intersects(requireNotNull(master.span(zone))))
        assertFalse(window.intersects(InstantRange(window.instants.start.minusSeconds(1), window.instants.start.plusSeconds(1))))
    }

    @Test
    fun `空窗和相接的半开区间无交集`() {
        val day = LocalDate.of(2026, 1, 1)
        val time = Instant.EPOCH
        val empty = QueryWindow(DateRange(day, day), InstantRange(time, time))
        assertFalse(empty.intersects(DateRange(day.minusDays(1), day.plusDays(1))))
        assertFalse(empty.intersects(InstantRange(time.minusSeconds(1), time.plusSeconds(1))))
        assertFalse(DateRange(day, day.plusDays(1)).intersects(DateRange(day.minusDays(1), day)))
        assertFalse(InstantRange(time, time.plusSeconds(1)).intersects(InstantRange(time.minusSeconds(1), time)))
    }

    @Test
    fun `拒绝反向区间和亚秒槽`() {
        assertThrows(IllegalArgumentException::class.java) { DateRange(LocalDate.MAX, LocalDate.MIN) }
        assertThrows(IllegalArgumentException::class.java) { InstantRange(Instant.MAX, Instant.MIN) }
        assertThrows(IllegalArgumentException::class.java) { RecurrenceSlot.ExactInstant(Instant.EPOCH.plusNanos(1)) }
        assertThrows(IllegalArgumentException::class.java) { RecurrenceSlot.FloatingWall(LocalDateTime.of(2026, 1, 1, 0, 0, 0, 1)) }
    }

    @Test
    fun `槽位限制在 ICS 年域 内部区间仍允许使用跨边界端点`() {
        val first = LocalDate.of(1, 1, 1)
        val last = LocalDate.of(9999, 12, 31)
        assertThrows(IllegalArgumentException::class.java) { RecurrenceSlot.CivilDate(first.minusDays(1)) }
        assertThrows(IllegalArgumentException::class.java) { RecurrenceSlot.CivilDate(last.plusDays(1)) }
        assertThrows(IllegalArgumentException::class.java) { RecurrenceSlot.FloatingWall(first.minusDays(1).atStartOfDay()) }
        assertThrows(IllegalArgumentException::class.java) { RecurrenceSlot.FloatingWall(last.plusDays(1).atStartOfDay()) }
        assertThrows(IllegalArgumentException::class.java) { RecurrenceSlot.ExactInstant(Instant.MIN) }
        assertThrows(IllegalArgumentException::class.java) { RecurrenceSlot.ExactInstant(Instant.parse("+10000-01-01T00:00:00Z")) }

        val valid = row("last", component("DTSTART;VALUE=DATE:99991231"))
        assertEquals(DateRange(last, last.plusDays(1)), assemble(valid).series.master?.span(TEST_UTC))
        val utcUnderflow = row("first", component("DTSTART;TZID=Asia/Shanghai:00010101T000000"))
        val utcOverflow = row("overflow", component("DTSTART;TZID=America/New_York:99991231T235959"))
        for (event in listOf(utcUnderflow, utcOverflow)) {
            assertEquals(SeriesAssembly.Unavailable(StopReason.INVALID_DATA),
                SeriesAssembler().assemble(listOf(event), TEST_UTC)[SeriesKey("c", "u")])
        }
    }

    @Test
    fun `未完成结果保留所有原因且只在预算耗尽时可重试`() {
        val reasons = setOf(StopReason.UNSUPPORTED, StopReason.STEPS)
        val partial = Completeness.Partial(reasons)
        val result = ExpansionResult(emptyList<Int>(), partial)
        assertFalse(result.complete)
        assertTrue(partial.retryable)
        assertTrue(Completeness.Partial(setOf(StopReason.CPU)).retryable)
        assertFalse(Completeness.Partial(setOf(StopReason.INVALID_DATA, StopReason.UNSUPPORTED)).retryable)
        assertEquals(reasons, result.reasons)
        assertEquals(emptySet<StopReason>(), ExpansionResult(emptyList<Int>(), Completeness.Complete).reasons)
        assertThrows(IllegalArgumentException::class.java) { Completeness.Partial(emptySet()) }
    }

    @Test
    fun `浮动墙钟与两个绝对 RDATE 同刻或回拨后仍为不同身份`() {
        val newYork = ZoneId.of("America/New_York")
        val row = row("mixed", component("""
            DTSTART:20261101T013000
            RDATE:20261101T063000Z,20261101T053000Z
            EXDATE:20261101T013000
        """))
        val read = assemble(row, zone = newYork).series
        val wall = RecurrenceSlot.FloatingWall(LocalDateTime.parse("2026-11-01T01:30:00"))
        val first = RecurrenceSlot.ExactInstant(Instant.parse("2026-11-01T05:30:00Z"))
        val second = RecurrenceSlot.ExactInstant(Instant.parse("2026-11-01T06:30:00Z"))
        val master = requireNotNull(read.master)
        assertEquals(wall, master.startSlot(newYork))
        assertEquals(first.at, (master.span(newYork) as InstantRange).start)
        assertEquals(listOf(first, second), read.rdates.toList())
        assertEquals(setOf(wall), read.exclusions.slots)
        assertFalse(read.exclusions.excludes(first, newYork))
        assertFalse(read.exclusions.excludes(second, newYork))

        val changed = assemble(row).series
        assertEquals(wall, changed.master?.startSlot(TEST_UTC))
        assertEquals(read.rdates, changed.rdates)
        assertEquals(Instant.parse("2026-11-01T01:30:00Z"), (changed.master?.span(TEST_UTC) as InstantRange).start)
    }
}
