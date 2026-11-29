package cn.vectory.calwidget.core.domain

import cn.vectory.calwidget.core.ical.EventSchedule
import cn.vectory.calwidget.core.ical.Occurrence
import cn.vectory.calwidget.core.model.Event
import cn.vectory.calwidget.core.model.SyncStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime

private val ZONE: ZoneId = ZoneId.of("Asia/Shanghai")

private fun at(y: Int, m: Int, d: Int, h: Int, min: Int): Instant = ZonedDateTime.of(y, m, d, h, min, 0, 0, ZONE).toInstant()

private fun allDay(start: LocalDate, days: Long): Occurrence = Occurrence(
    start = start.atStartOfDay(ZONE).toInstant(),
    end = start.plusDays(days).atStartOfDay(ZONE).toInstant(),
    allDay = true,
    allDayStart = start,
    allDayEndExcl = start.plusDays(days),
    zone = ZONE,
)

private fun timed(start: Instant, end: Instant, masterStart: Instant? = null, zone: ZoneId = ZONE): Occurrence =
    Occurrence(start = start, end = end, allDay = false, allDayStart = null, allDayEndExcl = null, zone = zone, masterStart = masterStart)

private fun event(id: String, summary: String = id): Event = Event(
    id = id, calendarId = "cal", uid = "uid-$id", remoteHref = null, etag = null, icalendarData = "",
    summary = summary, description = null, location = null, isAllDay = false,
    startEpochMs = 0, endEpochMs = 0, allDayStartDate = null, allDayEndDateExcl = null,
    timezoneId = null, isFloating = false, rrule = null, recurrenceId = null, reminderMinutes = null,
    syncStatus = SyncStatus.CLEAN, conflictRemoteIcs = null, conflictRemoteEtag = null, conflictRemoteDeleted = false,
    lastError = null, deletedAtMs = null, createdAtMs = 0, updatedAtMs = 0,
)

private fun scheduled(id: String, occ: Occurrence, summary: String = id): EventSchedule.Scheduled = EventSchedule.Scheduled(event(id, summary), occ)

/** 2026-11-23（周一）起的一周。 */
private val MONDAY: LocalDate = LocalDate.of(2026, 11, 23)
private val WEEK: DateWindow = DateWindow(MONDAY, MONDAY.plusDays(6))

private fun window(start: LocalDate, days: Long) = DateWindow(start, start.plusDays(days - 1))

class CoveredDaysTest {
    @Test
    fun `全天事件以权威日期为准且多日逐日覆盖`() {
        assertEquals(window(LocalDate.of(2026, 11, 14), 2), CalendarProjection.coveredDays(allDay(LocalDate.of(2026, 11, 14), 2), ZONE))
    }

    @Test
    fun `恰好零点结束不进入次日而跨午夜的进入`() {
        val day = LocalDate.of(2026, 11, 27)
        assertEquals(window(day, 1), CalendarProjection.coveredDays(timed(at(2026, 11, 27, 22, 0), at(2026, 11, 28, 0, 0)), ZONE))
        assertEquals(window(day, 2), CalendarProjection.coveredDays(timed(at(2026, 11, 27, 22, 0), at(2026, 11, 28, 0, 30)), ZONE))
    }

    @Test
    fun `定时事件按设备时区取本地日而不是实例自带的时区`() {
        // 纽约 11-27 20:00（EST）= 上海 11-28 09:00：对上海用户它落在 11-28。
        val newYork = ZoneId.of("America/New_York")
        val occ = timed(
            ZonedDateTime.of(2026, 11, 27, 20, 0, 0, 0, newYork).toInstant(),
            ZonedDateTime.of(2026, 11, 27, 21, 0, 0, 0, newYork).toInstant(),
            zone = newYork,
        )
        assertEquals(window(LocalDate.of(2026, 11, 28), 1), CalendarProjection.coveredDays(occ, ZONE))
    }

    @Test
    fun `与窗口求交且不覆盖时返回 null`() {
        val occ = allDay(LocalDate.of(2026, 11, 30), 3) // 11-30 … 12-02
        assertEquals(DateWindow(LocalDate.of(2026, 11, 30), LocalDate.of(2026, 12, 1)), CalendarProjection.coveredDays(occ, window(LocalDate.of(2026, 11, 20), 12), ZONE))
        assertNull(CalendarProjection.coveredDays(occ, WEEK, ZONE))
    }

    @Test
    fun `夏令时切换日仍是一整个本地日`() {
        // 美国 2026-03-08 春令时只有 23 小时：当天 00:30 到次日 00:30 的事件覆盖 03-08 与 03-09。
        val newYork = ZoneId.of("America/New_York")
        val start = ZonedDateTime.of(2026, 3, 8, 0, 30, 0, 0, newYork).toInstant()
        val occ = timed(start, start.plus(Duration.ofHours(24)))
        assertEquals(window(LocalDate.of(2026, 3, 8), 2), CalendarProjection.coveredDays(occ, newYork))
    }
}

class DayEntriesTest {
    @Test
    fun `跨日事件在每个覆盖日各出现一次且同日同键去重`() {
        val trip = scheduled("trip", allDay(MONDAY.plusDays(4), 2))
        val entries = CalendarProjection.dayEntries(listOf(trip, trip, trip), WEEK, ZONE)
        assertEquals(listOf(MONDAY.plusDays(4), MONDAY.plusDays(5)), entries.map { it.day })
        assertEquals(listOf("trip"), entries.map { it.key.eventId }.distinct())
    }

    @Test
    fun `组内排序为全天置顶 开始时间 跨度长优先 稳定实例键`() {
        val d = MONDAY
        val items = listOf(
            scheduled("late", timed(at(2026, 11, 23, 14, 0), at(2026, 11, 23, 15, 0))),
            scheduled("short", timed(at(2026, 11, 23, 9, 0), at(2026, 11, 23, 9, 30))),
            scheduled("allDay", allDay(d, 1)),
            scheduled("long", timed(at(2026, 11, 23, 9, 0), at(2026, 11, 23, 12, 0))),
            scheduled("early", timed(at(2026, 11, 23, 8, 0), at(2026, 11, 23, 8, 30))),
        )
        assertEquals(listOf("allDay", "early", "long", "short", "late"), CalendarProjection.dayEntries(items, WEEK, ZONE).map { it.key.eventId })
    }

    @Test
    fun `窗口外的日程不出现且结果按日期升序`() {
        val items = listOf(
            scheduled("next", timed(at(2026, 11, 30, 9, 0), at(2026, 11, 30, 10, 0))),
            scheduled("in", timed(at(2026, 11, 29, 9, 0), at(2026, 11, 29, 10, 0))),
            scheduled("first", timed(at(2026, 11, 23, 9, 0), at(2026, 11, 23, 10, 0))),
        )
        assertEquals(listOf("first", "in"), CalendarProjection.dayEntries(items, WEEK, ZONE).map { it.key.eventId })
    }

    @Test
    fun `实例键取重复实例的原始起始时刻`() {
        val master = at(2026, 11, 20, 9, 0)
        val occ = timed(at(2026, 11, 23, 9, 0), at(2026, 11, 23, 10, 0), masterStart = master)
        assertEquals(InstanceKey("e", master), CalendarProjection.instanceKey(scheduled("e", occ)))
    }
}

class WeekBlocksTest {
    private fun col(date: LocalDate) = java.time.temporal.ChronoUnit.DAYS.between(MONDAY, date).toInt()

    @Test
    fun `单日日程各占一列并按开始时间排列`() {
        val entries = CalendarProjection.dayEntries(
            listOf(
                scheduled("late", timed(at(2026, 11, 27, 9, 0), at(2026, 11, 27, 10, 0))),
                scheduled("early", timed(at(2026, 11, 23, 9, 0), at(2026, 11, 23, 10, 0))),
            ),
            WEEK,
            ZONE,
        )
        val blocks = CalendarProjection.weekBlocks(entries, MONDAY, ZONE)
        assertEquals(listOf("early", "late"), blocks.map { it.key.eventId })
        assertEquals(listOf(0 to 1, 4 to 5), blocks.map { it.firstCol to it.endColExclusive })
        assertTrue(blocks.all { !it.continuesBefore && !it.continuesAfter })
    }

    @Test
    fun `跨日事件横跨多列且全天排在定时事件之前`() {
        val entries = CalendarProjection.dayEntries(
            listOf(
                scheduled("B", timed(at(2026, 11, 27, 10, 0), at(2026, 11, 29, 18, 0))),
                scheduled("A", allDay(MONDAY.plusDays(4), 1)),
                scheduled("C", timed(at(2026, 11, 28, 19, 0), at(2026, 11, 28, 20, 0))),
            ),
            WEEK,
            ZONE,
        )
        val blocks = CalendarProjection.weekBlocks(entries, MONDAY, ZONE)
        assertEquals(listOf("A", "B", "C"), blocks.map { it.key.eventId })
        val b = blocks.first { it.key.eventId == "B" }
        assertEquals(4 to 7, b.firstCol to b.endColExclusive)
        assertEquals(3, b.span)
    }

    @Test
    fun `跨周的日程在本周分段并标记续`() {
        // 11-20（上周五）到 11-24（本周二）的行程：本周一段是周一、周二，标「接上周」。
        val entries = CalendarProjection.dayEntries(listOf(scheduled("trip", allDay(LocalDate.of(2026, 11, 20), 5))), WEEK, ZONE)
        val block = CalendarProjection.weekBlocks(entries, MONDAY, ZONE).single()
        assertEquals(0 to 2, block.firstCol to block.endColExclusive)
        assertTrue(block.continuesBefore)
        assertFalse(block.continuesAfter)

        val startHere = CalendarProjection.weekBlocks(
            CalendarProjection.dayEntries(listOf(scheduled("trip", allDay(MONDAY.plusDays(5), 3))), WEEK, ZONE), MONDAY, ZONE,
        ).single()
        assertEquals(5 to 7, startHere.firstCol to startHere.endColExclusive)
        assertFalse(startHere.continuesBefore)
        assertTrue(startHere.continuesAfter)
    }

    @Test
    fun `周外的日期不进入本周`() {
        val items = (0 until 3).map { i -> scheduled("e$i", timed(at(2026, 11, 23, 8 + i, 0), at(2026, 11, 23, 8 + i, 30))) }
        val twoWeeks = window(MONDAY, 14)
        val entries = CalendarProjection.dayEntries(items, twoWeeks, ZONE)
        assertEquals(3, CalendarProjection.weekBlocks(entries, MONDAY, ZONE).size)
        assertTrue(CalendarProjection.weekBlocks(entries, MONDAY.plusWeeks(1), ZONE).isEmpty())
    }
}

class FitWeekBlocksTest {
    private fun block(id: String, firstCol: Int, endCol: Int) = WeekBlock(
        DayEntry(MONDAY, scheduled(id, allDay(MONDAY, 1)), InstanceKey(id, MONDAY.atStartOfDay(ZONE).toInstant())),
        firstCol, endCol, false, false,
    )

    @Test
    fun `同一列的色块紧贴堆叠 没有空隙`() {
        // 周一三个色块高度不同；周二一个高色块。周一的堆叠不受周二影响。
        val blocks = listOf(block("a", 0, 1), block("b", 1, 2), block("c", 0, 1), block("d", 0, 1))
        val fit = fitWeekBlocks(blocks, listOf(20f, 60f, 34f, 20f), maxChipArea = 500f, gap = 2f, overflowHeight = 16f)
        assertEquals(listOf("a", "b", "c", "d"), fit.placed.map { it.block.key.eventId })
        assertEquals(listOf(0f, 0f, 22f, 58f), fit.placed.map { it.top }) // 周一：a 在 0，c 在 a + 2，d 在 c + 34 + 2
        assertEquals(78f, fit.chipAreaHeight, 0f) // 周一 58 + 20（周二的 60 更矮）
        assertEquals(List(7) { 0 }, fit.hiddenByColumn)
        assertTrue(fit.overflowTops.all { it == null })
    }

    @Test
    fun `跨列色块对齐到覆盖列中较低的堆叠底部并推动两列`() {
        // 周五已有一个 20 的色块，周五到周日的跨列色块从 22 开始；周六之后的色块接在跨列色块之下。
        val blocks = listOf(block("fri", 4, 5), block("span", 4, 7), block("sat", 5, 6), block("sun", 6, 7))
        val fit = fitWeekBlocks(blocks, listOf(20f, 30f, 20f, 20f), maxChipArea = 500f, gap = 2f, overflowHeight = 16f)
        assertEquals(listOf(0f, 22f, 54f, 54f), fit.placed.map { it.top })
        assertEquals(74f, fit.chipAreaHeight, 0f)
    }

    @Test
    fun `放不下时该列之后的色块隐藏并为加号留出位置`() {
        // 周一四个 20 的色块，可用高度 74：前两个放下（0–20、22–42），第三个本可放到 64，但要给「+N」留位置
        // （64 + 2 + 16 > 74），于是从它起隐藏两条，「+N」紧接在第二个色块之后。
        val blocks = listOf(block("a", 0, 1), block("b", 0, 1), block("c", 0, 1), block("d", 0, 1))
        val fit = fitWeekBlocks(blocks, listOf(20f, 20f, 20f, 20f), maxChipArea = 74f, gap = 2f, overflowHeight = 16f)
        assertEquals(listOf("a", "b"), fit.placed.map { it.block.key.eventId })
        assertEquals(listOf(2, 0, 0, 0, 0, 0, 0), fit.hiddenByColumn)
        assertEquals(44f, fit.overflowTops[0]!!, 0f)
        assertEquals(60f, fit.chipAreaHeight, 0f)
    }

    @Test
    fun `全部放得下时不为加号预留`() {
        // 三个 20 的色块正好放到 64：不需要「+N」，一个都不隐藏（若预先给「+N」留位，第三个会被挤掉）。
        val three = listOf(block("a", 0, 1), block("b", 0, 1), block("c", 0, 1))
        val fit = fitWeekBlocks(three, listOf(20f, 20f, 20f), maxChipArea = 64f, gap = 2f, overflowHeight = 16f)
        assertEquals(3, fit.placed.size)
        assertEquals(listOf(0, 0, 0, 0, 0, 0, 0), fit.hiddenByColumn)
        assertEquals(64f, fit.chipAreaHeight, 0f)
        assertTrue(fit.overflowTops.all { it == null })
    }

    @Test
    fun `第一个色块就放不下时只显示加号`() {
        val fit = fitWeekBlocks(listOf(block("a", 0, 7), block("b", 2, 3)), listOf(40f, 40f), maxChipArea = 20f, gap = 2f, overflowHeight = 16f)
        assertTrue(fit.placed.isEmpty())
        assertEquals(listOf(1, 1, 2, 1, 1, 1, 1), fit.hiddenByColumn)
        assertEquals(0f, fit.overflowTops[0]!!, 0f)
        assertEquals(16f, fit.chipAreaHeight, 0f)
    }

    @Test
    fun `空行高度为零`() {
        val fit = fitWeekBlocks(emptyList(), emptyList(), maxChipArea = 100f, gap = 2f, overflowHeight = 16f)
        assertTrue(fit.placed.isEmpty())
        assertEquals(0f, fit.chipAreaHeight, 0f)
    }

    @Test
    fun `容量不足时为加号留一格`() {
        assertEquals(Capacity(3, 0), CalendarProjection.visibleAndHidden(3, 5))
        assertEquals(Capacity(3, 0), CalendarProjection.visibleAndHidden(3, 3))
        assertEquals(Capacity(4, 2), CalendarProjection.visibleAndHidden(6, 5))
        assertEquals(Capacity(0, 6), CalendarProjection.visibleAndHidden(6, 1))
        assertEquals(Capacity(0, 6), CalendarProjection.visibleAndHidden(6, 0))
    }
}

class AllocateRowHeightsTest {
    @Test
    fun `总需求不超出时不足底座的行取底座 剩余空间平分`() {
        // 需求 60 / 40 / 100，底座 50：按 60 / 50 / 100 计，剩余 150 平分。
        val heights = allocateRowHeights(listOf(60f, 40f, 100f), available = 360f, floor = 50f)
        assertEquals(listOf(110f, 100f, 150f), heights.toList())
        assertEquals(360f, heights.sum(), 0.01f)
    }

    @Test
    fun `超出时需求小的行先按实际满足 其余按超出部分比例分享剩余`() {
        // 需求 80 / 40 / 160 / 300，底座 50，可用 400：底座之外剩 200。40 的行取底座；80 的行超出 30，
        // 余下三行都至少能分到 30（30×3 ≤ 200），按需满足（剩 170）；160 的行超出 110，110×2 > 170，停；
        // 160 与 300 两行按超出部分 110:250 分享 170。
        val heights = allocateRowHeights(listOf(80f, 40f, 160f, 300f), available = 400f, floor = 50f)
        assertEquals(listOf(80f, 50f, 101.94f, 168.06f), heights.map { kotlin.math.round(it * 100) / 100 })
        assertEquals(400f, heights.sum(), 0.01f)
    }

    @Test
    fun `剩余空间连最小的超出需求都给不起时 所有忙行按比例分享`() {
        // 需求 300 / 300 / 300 / 60，底座 50，可用 400：60 的行按需满足（用掉 10）；三个忙行各需超出 250，190 / 3 不够，
        // 按比例各分 50 + 63.33。
        val heights = allocateRowHeights(listOf(300f, 300f, 300f, 60f), available = 400f, floor = 50f)
        assertEquals(60f, heights[3], 0.01f)
        assertEquals(listOf(113.33f, 113.33f, 113.33f), heights.take(3).map { kotlin.math.round(it * 100) / 100 })
        assertEquals(400f, heights.sum(), 0.01f)
    }

    @Test
    fun `底座总和已超出时等分`() {
        val heights = allocateRowHeights(listOf(200f, 200f), available = 80f, floor = 50f)
        assertEquals(listOf(40f, 40f), heights.toList())
        assertTrue(allocateRowHeights(emptyList(), 100f, 10f).isEmpty())
    }
}

class AgendaGroupsTest {
    @Test
    fun `只保留有日程的日期并按日期升序`() {
        val entries = CalendarProjection.dayEntries(
            listOf(
                scheduled("b", timed(at(2026, 11, 25, 9, 0), at(2026, 11, 25, 10, 0))),
                scheduled("a", timed(at(2026, 11, 30, 9, 0), at(2026, 11, 30, 10, 0))),
                scheduled("c", allDay(LocalDate.of(2026, 11, 25), 1)),
            ),
            WEEK,
            ZONE,
        )
        val groups = agendaGroups(entries)
        assertEquals(listOf(LocalDate.of(2026, 11, 25)), groups.map { it.date })
        assertEquals(listOf("c", "b"), groups.single().entries.map { it.key.eventId })
    }
}

class AgendaWindowTest {
    private val bounds = DateWindow(LocalDate.of(2024, 1, 1), LocalDate.of(2064, 1, 30))
    private val target = LocalDate.of(2026, 11, 29)

    @Test
    fun `首窗为目标前后各半个月并夹到边界`() {
        assertEquals(DateWindow(LocalDate.of(2026, 11, 15), LocalDate.of(2026, 12, 14)), AgendaWindow.initial(target, bounds))
        assertEquals(DateWindow(LocalDate.of(2024, 1, 1), LocalDate.of(2024, 1, 16)), AgendaWindow.initial(LocalDate.of(2024, 1, 1), bounds))
    }

    @Test
    fun `向未来扩展二十八天并在超过八十五天时裁掉远端`() {
        var w = AgendaWindow.initial(target, bounds)
        w = AgendaWindow.shift(w, towardFuture = true, bounds)
        assertEquals(DateWindow(LocalDate.of(2026, 11, 15), LocalDate.of(2027, 1, 11)), w)
        w = AgendaWindow.shift(w, towardFuture = true, bounds)
        // 11-15 … 02-08 共 86 天：裁到 85 天，起点后移一天。
        assertEquals(DateWindow(LocalDate.of(2026, 11, 16), LocalDate.of(2027, 2, 8)), w)
        assertEquals(AgendaWindow.MAX_DAYS, w.end.toEpochDay() - w.start.toEpochDay() + 1)
    }

    @Test
    fun `向过去扩展同理且到边界后原样返回`() {
        val w = AgendaWindow.shift(AgendaWindow.initial(target, bounds), towardFuture = false, bounds)
        assertEquals(DateWindow(LocalDate.of(2026, 10, 18), LocalDate.of(2026, 12, 14)), w)
        val atStart = DateWindow(bounds.start, bounds.start.plusDays(40))
        assertEquals(atStart, AgendaWindow.shift(atStart, towardFuture = false, bounds))
        val atEnd = DateWindow(bounds.end.minusDays(40), bounds.end)
        assertEquals(atEnd, AgendaWindow.shift(atEnd, towardFuture = true, bounds))
        val shifted = AgendaWindow.shift(atStart, towardFuture = true, bounds)
        assertEquals(DateWindow(bounds.start, bounds.start.plusDays(68)), shifted)
    }
}
