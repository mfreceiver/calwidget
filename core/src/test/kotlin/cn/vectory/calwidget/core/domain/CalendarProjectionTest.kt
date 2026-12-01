package cn.vectory.calwidget.core.domain

import cn.vectory.calwidget.core.model.Event
import cn.vectory.calwidget.core.model.SyncStatus
import cn.vectory.calwidget.core.series.AlarmSpec
import cn.vectory.calwidget.core.series.Completeness
import cn.vectory.calwidget.core.series.ComponentRef
import cn.vectory.calwidget.core.series.DateRange
import cn.vectory.calwidget.core.series.DisplayAlarm
import cn.vectory.calwidget.core.series.EffectiveEvent
import cn.vectory.calwidget.core.series.ExpansionResult
import cn.vectory.calwidget.core.series.InstantRange
import cn.vectory.calwidget.core.series.OccurrenceId
import cn.vectory.calwidget.core.series.RecurrenceSlot
import cn.vectory.calwidget.core.series.ResolvedOccurrence
import cn.vectory.calwidget.core.series.SeriesKey
import cn.vectory.calwidget.core.series.StopReason
import cn.vectory.calwidget.core.series.TimeSpan
import cn.vectory.calwidget.core.storage.AgendaRead
import cn.vectory.calwidget.core.storage.calendar
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime

private val ZONE: ZoneId = ZoneId.of("Asia/Shanghai")

private fun at(y: Int, m: Int, d: Int, h: Int, min: Int): Instant = ZonedDateTime.of(y, m, d, h, min, 0, 0, ZONE).toInstant()

private fun allDay(start: LocalDate, days: Long) = DateRange(start, start.plusDays(days))

private fun timed(start: Instant, end: Instant) = InstantRange(start, end)

private fun event(id: String, summary: String = id): Event = Event(
    id = id, calendarId = "cal", uid = "uid-$id", remoteHref = null, etag = null, icalendarData = "",
    summary = summary, description = null, location = null, isAllDay = false,
    startEpochMs = 0, endEpochMs = 0, allDayStartDate = null, allDayEndDateExcl = null,
    timezoneId = null, isFloating = false, rrule = null, recurrenceId = null, reminderMinutes = null,
    syncStatus = SyncStatus.CLEAN, conflictRemoteIcs = null, conflictRemoteEtag = null, conflictRemoteDeleted = false,
    lastError = null, deletedAtMs = null, createdAtMs = 0, updatedAtMs = 0,
)

private val projectionCalendar = calendar("cal", "https://example.test/")

private fun occurrence(id: String, span: TimeSpan, slot: RecurrenceSlot? = null): ResolvedOccurrence {
    val key = SeriesKey(projectionCalendar.id, id)
    val owner = ComponentRef(event(id), 0)
    val occurrenceId = if (slot == null) OccurrenceId.Single(key) else OccurrenceId.Recurring(key, slot)
    return ResolvedOccurrence(occurrenceId, span, EffectiveEvent(id, null, null, emptyList()), owner, owner)
}

private fun entries(items: List<ResolvedOccurrence>, window: DateRange, zone: ZoneId): List<DayEntryV2> =
    CalendarProjection.dayEntries(
        AgendaRead(mapOf(projectionCalendar.id to projectionCalendar), ExpansionResult(items, Completeness.Complete)),
        window,
        zone,
    )

/** 2026-11-23（周一）起的一周。 */
private val MONDAY: LocalDate = LocalDate.of(2026, 11, 23)
private val WEEK = DateRange(MONDAY, MONDAY.plusWeeks(1))

private fun window(start: LocalDate, days: Long) = DateRange(start, start.plusDays(days))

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
        )
        assertEquals(window(LocalDate.of(2026, 11, 28), 1), CalendarProjection.coveredDays(occ, ZONE))
    }

    @Test
    fun `日期投影保留窗口交集内的条目`() {
        val start = LocalDate.of(2026, 11, 30)
        val trip = occurrence("trip", allDay(start, 3))
        assertEquals(listOf(start, start.plusDays(1)),
            entries(listOf(trip), window(LocalDate.of(2026, 11, 20), 12), ZONE).map { it.day })
        assertTrue(entries(listOf(trip), WEEK, ZONE).isEmpty())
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
        val trip = occurrence("trip", allDay(MONDAY.plusDays(4), 2))
        val entries = entries(listOf(trip, trip, trip), WEEK, ZONE)
        assertEquals(listOf(MONDAY.plusDays(4), MONDAY.plusDays(5)), entries.map { it.day })
        assertEquals(listOf("trip"), entries.map { it.occurrence.id.seriesKey.uid }.distinct())
    }

    @Test
    fun `跳日里的相邻全天实例按权威日期区分键与色块`() {
        // Apia 2011-12-30 整天被跳过：30 日与 31 日的午夜都解析成 2011-12-30T10:00Z，
        // 只按时刻做键会把两天并成一个跨日色块。
        val zone = ZoneId.of("Pacific/Apia")
        fun skipped(day: LocalDate) = occurrence("trip", allDay(day, 1), RecurrenceSlot.CivilDate(day))
        val items = listOf(skipped(LocalDate.of(2011, 12, 30)), skipped(LocalDate.of(2011, 12, 31)))
        val window = DateRange(LocalDate.of(2011, 12, 30), LocalDate.of(2012, 1, 1))
        val entries = entries(items, window, zone)
        assertEquals(listOf(LocalDate.of(2011, 12, 30), LocalDate.of(2011, 12, 31)), entries.map { it.day })
        assertEquals(2, entries.map { it.occurrence.id }.distinct().size)
        assertEquals(2, CalendarProjection.weekBlocks(entries, LocalDate.of(2011, 12, 26), zone).size)
    }

    @Test
    fun `跳日里重叠的全天实例同一天仍保留不同实例键`() {
        // 真实的多日全天事件：30 日实例覆盖 30–31，31 日实例覆盖 31–归并日；31 日会同时出现两条，
        // 列表行键必须带民用日期，否则 Compose LazyColumn 收到重复键。
        val zone = ZoneId.of("Pacific/Apia")
        fun spanning(day: LocalDate) = occurrence("trip", allDay(day, 2), RecurrenceSlot.CivilDate(day))
        val items = listOf(spanning(LocalDate.of(2011, 12, 30)), spanning(LocalDate.of(2011, 12, 31)))
        val window = DateRange(LocalDate.of(2011, 12, 31), LocalDate.of(2012, 1, 1))
        val entries = entries(items, window, zone)
        assertEquals(2, entries.size)
        assertEquals(2, entries.map { it.occurrence.id }.distinct().size)
    }

    @Test
    fun `组内排序为全天置顶 开始时间 跨度长优先 稳定实例键`() {
        val d = MONDAY
        val items = listOf(
            occurrence("late", timed(at(2026, 11, 23, 14, 0), at(2026, 11, 23, 15, 0))),
            occurrence("short", timed(at(2026, 11, 23, 9, 0), at(2026, 11, 23, 9, 30))),
            occurrence("allDay", allDay(d, 1)),
            occurrence("long", timed(at(2026, 11, 23, 9, 0), at(2026, 11, 23, 12, 0))),
            occurrence("early", timed(at(2026, 11, 23, 8, 0), at(2026, 11, 23, 8, 30))),
        )
        assertEquals(listOf("allDay", "early", "long", "short", "late"), entries(items, WEEK, ZONE).map { it.occurrence.id.seriesKey.uid })
    }

    @Test
    fun `窗口外的日程不出现且结果按日期升序`() {
        val items = listOf(
            occurrence("next", timed(at(2026, 11, 30, 9, 0), at(2026, 11, 30, 10, 0))),
            occurrence("in", timed(at(2026, 11, 29, 9, 0), at(2026, 11, 29, 10, 0))),
            occurrence("first", timed(at(2026, 11, 23, 9, 0), at(2026, 11, 23, 10, 0))),
        )
        assertEquals(listOf("first", "in"), entries(items, WEEK, ZONE).map { it.occurrence.id.seriesKey.uid })
    }

    @Test
    fun `实例键取重复实例的原始起始时刻`() {
        val slot = RecurrenceSlot.ExactInstant(at(2026, 11, 20, 9, 0))
        val moved = occurrence("e", timed(at(2026, 11, 23, 9, 0), at(2026, 11, 23, 10, 0)), slot)
        val entry = entries(listOf(moved), WEEK, ZONE).single()
        assertEquals(OccurrenceId.Recurring(SeriesKey("cal", "e"), slot), entry.occurrence.id)
    }
}

class WeekBlocksTest {
    @Test
    fun `单日日程各占一列并按开始时间排列`() {
        val entries = entries(
            listOf(
                occurrence("late", timed(at(2026, 11, 27, 9, 0), at(2026, 11, 27, 10, 0))),
                occurrence("early", timed(at(2026, 11, 23, 9, 0), at(2026, 11, 23, 10, 0))),
            ),
            WEEK,
            ZONE,
        )
        val blocks = CalendarProjection.weekBlocks(entries, MONDAY, ZONE)
        assertEquals(listOf("early", "late"), blocks.map { it.entry.occurrence.id.seriesKey.uid })
        assertEquals(listOf(0 to 1, 4 to 5), blocks.map { it.firstCol to it.endColExclusive })
        assertTrue(blocks.all { !it.continuesBefore && !it.continuesAfter })
    }

    @Test
    fun `跨日事件横跨多列且全天排在定时事件之前`() {
        val entries = entries(
            listOf(
                occurrence("B", timed(at(2026, 11, 27, 10, 0), at(2026, 11, 29, 18, 0))),
                occurrence("A", allDay(MONDAY.plusDays(4), 1)),
                occurrence("C", timed(at(2026, 11, 28, 19, 0), at(2026, 11, 28, 20, 0))),
            ),
            WEEK,
            ZONE,
        )
        val blocks = CalendarProjection.weekBlocks(entries, MONDAY, ZONE)
        assertEquals(listOf("A", "B", "C"), blocks.map { it.entry.occurrence.id.seriesKey.uid })
        val b = blocks.first { it.entry.occurrence.id.seriesKey.uid == "B" }
        assertEquals(4 to 7, b.firstCol to b.endColExclusive)
    }

    @Test
    fun `跨周的日程在本周分段并标记续`() {
        // 11-20（上周五）到 11-24（本周二）的行程：本周一段是周一、周二，标「接上周」。
        val entries = entries(listOf(occurrence("trip", allDay(LocalDate.of(2026, 11, 20), 5))), WEEK, ZONE)
        val block = CalendarProjection.weekBlocks(entries, MONDAY, ZONE).single()
        assertEquals(0 to 2, block.firstCol to block.endColExclusive)
        assertTrue(block.continuesBefore)
        assertFalse(block.continuesAfter)

        val startHere = CalendarProjection.weekBlocks(
            entries(listOf(occurrence("trip", allDay(MONDAY.plusDays(5), 3))), WEEK, ZONE), MONDAY, ZONE,
        ).single()
        assertEquals(5 to 7, startHere.firstCol to startHere.endColExclusive)
        assertFalse(startHere.continuesBefore)
        assertTrue(startHere.continuesAfter)
    }

    @Test
    fun `周外的日期不进入本周`() {
        val items = (0 until 3).map { i -> occurrence("e$i", timed(at(2026, 11, 23, 8 + i, 0), at(2026, 11, 23, 8 + i, 30))) }
        val twoWeeks = window(MONDAY, 14)
        val entries = entries(items, twoWeeks, ZONE)
        assertEquals(3, CalendarProjection.weekBlocks(entries, MONDAY, ZONE).size)
        assertTrue(CalendarProjection.weekBlocks(entries, MONDAY.plusWeeks(1), ZONE).isEmpty())
    }
}

class FitWeekBlocksTest {
    private fun block(id: String, firstCol: Int, endCol: Int) = WeekBlockV2(
        DayEntryV2(MONDAY, occurrence(id, allDay(MONDAY, 1)), projectionCalendar),
        firstCol, endCol, false, false,
    )

    @Test
    fun `同一列的色块紧贴堆叠 没有空隙`() {
        // 周一三个色块高度不同；周二一个高色块。周一的堆叠不受周二影响。
        val blocks = listOf(block("a", 0, 1), block("b", 1, 2), block("c", 0, 1), block("d", 0, 1))
        val fit = fitWeekBlocks(blocks, listOf(20f, 60f, 34f, 20f), maxChipArea = 500f, gap = 2f, overflowHeight = 16f)
        assertEquals(listOf("a", "b", "c", "d"), fit.placed.map { it.block.entry.occurrence.id.seriesKey.uid })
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
        assertEquals(listOf("a", "b"), fit.placed.map { it.block.entry.occurrence.id.seriesKey.uid })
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
        val fit = fitWeekBlocks(emptyList<WeekBlockV2>(), emptyList(), maxChipArea = 100f, gap = 2f, overflowHeight = 16f)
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

class EqualRowHeightsTest {
    @Test
    fun `每周等高且与日程数无关`() {
        val heights = equalRowHeights(rows = 6, available = 690f)
        assertEquals(List(6) { 115f }, heights.toList())
        assertEquals(690f, heights.sum(), 0.01f)
        assertEquals(4, equalRowHeights(4, 600f).size)
        assertTrue(equalRowHeights(0, 100f).isEmpty())
    }
}

class AgendaGroupsTest {
    @Test
    fun `只保留有日程的日期并按日期升序`() {
        val entries = entries(
            listOf(
                occurrence("b", timed(at(2026, 11, 25, 9, 0), at(2026, 11, 25, 10, 0))),
                occurrence("a", timed(at(2026, 11, 30, 9, 0), at(2026, 11, 30, 10, 0))),
                occurrence("c", allDay(LocalDate.of(2026, 11, 25), 1)),
            ),
            WEEK,
            ZONE,
        )
        val groups = agendaGroups(entries)
        assertEquals(listOf(LocalDate.of(2026, 11, 25)), groups.map { it.date })
        assertEquals(listOf("c", "b"), groups.single().entries.map { it.occurrence.id.seriesKey.uid })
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

class CalendarProjectionTest {
    private val zone = ZoneId.of("America/New_York")
    private val day = LocalDate.parse("2026-03-08")
    private val midnight = day.atStartOfDay(zone).toInstant()
    private val nextMidnight = day.plusDays(1).atStartOfDay(zone).toInstant()
    private val calendar = projectionCalendar

    private fun occurrence(uid: String, span: TimeSpan, vararg alarms: DisplayAlarm): ResolvedOccurrence {
        val owner = ComponentRef(event(uid), 0)
        return ResolvedOccurrence(OccurrenceId.Single(SeriesKey("cal", uid)), span,
            EffectiveEvent(uid, null, null, alarms.toList()), owner, owner)
    }

    private fun read(vararg items: ResolvedOccurrence, completeness: Completeness = Completeness.Complete) =
        AgendaRead(mapOf(calendar.id to calendar), ExpansionResult(items.toList(), completeness))

    @Test
    fun dualDomainOrderingCoverageAndSharedWeekFit() {
        val longer = occurrence("long", DateRange(day.minusDays(1), day.plusDays(2)))
        val shorter = occurrence("short", DateRange(day.minusDays(1), day.plusDays(1)))
        val endsAtMidnight = occurrence("timed", InstantRange(midnight, nextMidnight))
        val window = DateRange(day, day.plusDays(2))
        val entries = CalendarProjection.dayEntries(read(endsAtMidnight, shorter, longer, longer), window, zone)
        assertEquals(listOf(longer, shorter, endsAtMidnight, longer), entries.map { it.occurrence })
        assertEquals(listOf(day, day.plusDays(1)), agendaGroups(entries).map { it.date })
        val blocks = CalendarProjection.weekBlocks(entries, day, zone)
        assertEquals(listOf(2, 1, 1), blocks.map { it.endColExclusive })
        assertEquals(listOf(true, true, false), blocks.map { it.continuesBefore })
        assertEquals(listOf(false, false, false), blocks.map { it.continuesAfter })
        val fit = fitWeekBlocks(blocks, listOf(10f, 10f, 10f), 21f, 1f, 5f)
        assertEquals(listOf(2, 0, 0, 0, 0, 0, 0), fit.hiddenByColumn)
        assertEquals(listOf(longer), fit.placed.map { it.block.entry.occurrence })
    }

    @Test
    fun skippedDateHasOnlyCivilDayRows() {
        val apia = ZoneId.of("Pacific/Apia")
        val missing = LocalDate.parse("2011-12-30")
        val jump = missing.atStartOfDay(apia).toInstant()
        val civil = occurrence("civil", DateRange(missing, missing.plusDays(1)))
        val timed = occurrence("timed", InstantRange(jump.minusSeconds(1), jump.plusSeconds(1)))
        val window = DateRange(missing.minusDays(1), missing.plusDays(2))
        val entries = CalendarProjection.dayEntries(read(timed, civil), window, apia)
        assertEquals(listOf(missing.minusDays(1) to timed, missing to civil, missing.plusDays(1) to timed),
            entries.map { it.day to it.occurrence })
    }

    @Test
    fun widgetKeepsConfirmedRowsAndDoesNotReportEmptyOnPartialReads() {
        val partial = Completeness.Partial(setOf(StopReason.STEPS, StopReason.UNSUPPORTED))
        val now = midnight.plusSeconds(5 * 3600)
        val ongoing = occurrence("ongoing", InstantRange(midnight.minusSeconds(1), now.plusSeconds(1)))
        val ended = occurrence("ended", InstantRange(midnight, now))
        val older = occurrence("older", DateRange(day.minusDays(2), day))
        val equalB = occurrence("b", DateRange(day.minusDays(1), day.plusDays(1)))
        val equalA = occurrence("a", equalB.span)
        val upcoming = occurrence("later", DateRange(day.minusDays(1), day.plusDays(2)))
        val boundary = occurrence("boundary", DateRange(day.plusDays(7), day.plusDays(8)))
        val result = WidgetAgendaProjector.project(now, zone,
            read(ongoing, ended, older, boundary, upcoming, equalB, equalA, completeness = partial), 3)
        assertEquals(listOf(equalA, equalB, upcoming), result.rows.map { it.occurrence })
        assertTrue(result.rows.all { it.day == day })
        assertEquals(1, result.overflowCount)
        assertEquals(partial, result.completeness)
        assertEquals("部分日程尚未载入", result.statusText)
        assertFalse(WidgetAgendaProjector.projectAll(now, zone, read(completeness = partial)).isEmpty)
    }

    @Test
    fun partialReadsKeepConfirmedCalendarRowsAndAlarmsAcrossPageExpansion() {
        val partial = Completeness.Partial(setOf(StopReason.STEPS, StopReason.UNSUPPORTED))
        val alarm = DisplayAlarm(0, AlarmSpec.Relative(Duration.ofMinutes(-15)))
        val start = midnight.plusSeconds(12 * 3600)
        val confirmed = occurrence("confirmed", InstantRange(start, start.plusSeconds(3600)), alarm)
        val next = occurrence("next", DateRange(day.plusDays(20), day.plusDays(21)))
        val bounds = DateWindow(day.minusDays(40), day.plusDays(60))
        val initial = AgendaWindow.initial(day, bounds)
        val shifted = AgendaWindow.shift(initial, towardFuture = true, bounds)
        assertTrue(shifted.end > initial.end)

        fun entries(page: DateWindow, input: AgendaRead) =
            CalendarProjection.dayEntries(input, DateRange(page.start, page.end.plusDays(1)), zone)

        val input = read(confirmed, confirmed, completeness = partial)
        val current = entries(initial, input)
        assertEquals(confirmed, current.single().occurrence)
        assertEquals(confirmed, CalendarProjection.weekBlocks(current, day, zone).single().entry.occurrence)
        assertEquals(confirmed, agendaGroups(current).single().entries.single().occurrence)
        val later = agendaGroups(entries(shifted, read(confirmed, next, completeness = partial)))
        assertEquals(listOf(confirmed, next), later.map { it.entries.single().occurrence })

        val planned = ReminderPlanner.plan(midnight, zone, input).single()
        assertEquals(AlarmId(confirmed.id, alarm.index, alarm.trigger), planned.id)
        assertEquals(start.minusSeconds(900), planned.triggerAt)
    }

    @Test
    fun alarmPlanningUsesWallClockAndTriggerWindowAndFullKey() {
        val dayAlarm = DisplayAlarm(0, AlarmSpec.Relative(Duration.ofHours(9)))
        val allDay = occurrence("all-day", DateRange(day, day.plusDays(1)), dayAlarm)
        assertEquals(day.atTime(9, 0).atZone(zone).toInstant(), ReminderPlanner.triggerAt(allDay, dayAlarm, zone))
        assertEquals(Duration.ofHours(8), Duration.between(midnight, ReminderPlanner.triggerAt(allDay, dayAlarm, zone)))

        val windowEnd = midnight.plus(Duration.ofDays(14))
        val at = windowEnd.minusSeconds(60)
        val earlier = DisplayAlarm(0, AlarmSpec.Relative(Duration.ofMinutes(-2)))
        val duplicate = earlier.copy(index = 1)
        val atEnd = DisplayAlarm(2, AlarmSpec.Relative(Duration.ofMinutes(-1)))
        val outside = occurrence("outside", InstantRange(windowEnd.plusSeconds(60), windowEnd.plusSeconds(90)),
            duplicate, atEnd, earlier)
        val input = read(outside, allDay)
        val planned = ReminderPlanner.plan(midnight, zone, input)
        assertEquals(listOf(0, 0, 1), planned.map { it.id.index })
        assertEquals(listOf(at, at), planned.drop(1).map { it.triggerAt })
        val canonical = AlarmIdCodec.encode(planned.last().id)
        assertEquals(planned.last().id, AlarmIdCodec.decode(canonical))
        assertNull(AlarmIdCodec.decode(canonical.replace(".1.r.", ".-1.r.")))
        assertThrows(IllegalArgumentException::class.java) { planned.last().id.copy(index = -1) }
        val fired = FiredKeyCodec.encode(planned[1].id, at)
        assertEquals(planned[1].id to at, FiredKeyCodec.decode(fired))
        assertEquals(listOf(planned[0], planned[2]), ReminderPlanner.plan(midnight, zone, input.copy(firedAtMs = mapOf(fired to 1L))))
    }
}
