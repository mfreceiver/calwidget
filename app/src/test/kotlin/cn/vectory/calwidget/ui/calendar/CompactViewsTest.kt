package cn.vectory.calwidget.ui.calendar

import androidx.compose.ui.graphics.Color
import cn.vectory.calwidget.core.domain.AgendaGroup
import cn.vectory.calwidget.core.domain.CalendarProjection
import cn.vectory.calwidget.core.domain.DateWindow
import cn.vectory.calwidget.core.domain.DayEntry
import cn.vectory.calwidget.core.ical.EventSchedule
import cn.vectory.calwidget.core.ical.Occurrence
import cn.vectory.calwidget.core.model.Event
import cn.vectory.calwidget.core.model.SyncStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime

private val ZONE: ZoneId = ZoneId.of("Asia/Shanghai")

private fun at(y: Int, m: Int, d: Int, h: Int, min: Int): Instant = ZonedDateTime.of(y, m, d, h, min, 0, 0, ZONE).toInstant()

private fun scheduled(id: String, occ: Occurrence, summary: String = id): EventSchedule.Scheduled = EventSchedule.Scheduled(
    Event(
        id = id, calendarId = "cal", uid = "uid-$id", remoteHref = null, etag = null, icalendarData = "", summary = summary,
        description = null, location = null, isAllDay = occ.allDay, startEpochMs = occ.start.toEpochMilli(), endEpochMs = occ.end.toEpochMilli(),
        allDayStartDate = occ.allDayStart, allDayEndDateExcl = occ.allDayEndExcl, timezoneId = null, isFloating = false, rrule = null,
        recurrenceId = null, reminderMinutes = null, syncStatus = SyncStatus.CLEAN, conflictRemoteIcs = null, conflictRemoteEtag = null,
        conflictRemoteDeleted = false, lastError = null, deletedAtMs = null, createdAtMs = 0, updatedAtMs = 0,
    ),
    occ,
)

private fun timed(start: Instant, end: Instant): Occurrence = Occurrence(start, end, allDay = false, allDayStart = null, allDayEndExcl = null, zone = ZONE)

private fun allDay(start: LocalDate, days: Long): Occurrence = Occurrence(
    start = start.atStartOfDay(ZONE).toInstant(), end = start.plusDays(days).atStartOfDay(ZONE).toInstant(),
    allDay = true, allDayStart = start, allDayEndExcl = start.plusDays(days), zone = ZONE,
)

class ChipTextTest {
    @Test
    fun `定时事件带起点时间 全天只有标题 延续段标续`() {
        assertEquals("09:30 会诊", blockText(scheduled("a", timed(at(2026, 11, 29, 9, 30), at(2026, 11, 29, 10, 0)), "会诊"), continued = false, zone = ZONE))
        assertEquals("休假", blockText(scheduled("b", allDay(LocalDate.of(2026, 11, 30), 1), "休假"), continued = false, zone = ZONE))
        assertEquals("续 · 出差", blockText(scheduled("c", timed(at(2026, 11, 29, 9, 30), at(2026, 11, 30, 18, 0)), "出差"), continued = true, zone = ZONE))
        assertEquals("(无标题)", blockText(scheduled("d", allDay(LocalDate.of(2026, 11, 30), 1), "  "), continued = false, zone = ZONE))
        assertEquals("09:30 (无标题)", blockText(scheduled("e", timed(at(2026, 11, 29, 9, 30), at(2026, 11, 29, 10, 0)), "  "), continued = false, zone = ZONE))
    }

    @Test
    fun `月视图一行模式在窄列只显示时间与全天标题`() {
        val wide = scheduled("a", timed(at(2026, 11, 29, 9, 30), at(2026, 11, 29, 10, 0)), "会诊")
        val entries = CalendarProjection.dayEntries(listOf(wide), DateWindow(LocalDate.of(2026, 11, 23), LocalDate.of(2026, 11, 29)), ZONE)
        val block = CalendarProjection.weekBlocks(entries, LocalDate.of(2026, 11, 23), ZONE).single()
        assertEquals("09:30 会诊", weekBlockText(block, ZONE, singleLine = false))
        assertEquals("09:30", weekBlockText(block, ZONE, singleLine = true))

        val holiday = scheduled("h", allDay(LocalDate.of(2026, 11, 30), 1), "休假")
        val holidayBlock = CalendarProjection.weekBlocks(
            CalendarProjection.dayEntries(listOf(holiday), DateWindow(LocalDate.of(2026, 11, 30), LocalDate.of(2026, 12, 6)), ZONE),
            LocalDate.of(2026, 11, 30),
            ZONE,
        ).single()
        assertEquals("休假", weekBlockText(holidayBlock, ZONE, singleLine = true))
    }

    @Test
    fun `周视图条目在跨日事件的后续日期标续`() {
        val trip = scheduled("trip", timed(at(2026, 11, 28, 20, 0), at(2026, 11, 30, 12, 0)), "旅行")
        val entries = CalendarProjection.dayEntries(listOf(trip), DateWindow(LocalDate.of(2026, 11, 27), LocalDate.of(2026, 12, 1)), ZONE)
        assertEquals(listOf("20:00 旅行", "续 · 旅行", "续 · 旅行"), entries.map { entryText(it, ZONE) })
    }

    @Test
    fun `无障碍描述包含日期 时间 标题与日历名`() {
        val trip = scheduled("trip", timed(at(2026, 11, 28, 20, 0), at(2026, 11, 30, 12, 0)), "旅行")
        val entries = CalendarProjection.dayEntries(listOf(trip), DateWindow(LocalDate.of(2026, 11, 28), LocalDate.of(2026, 11, 29)), ZONE)
        assertEquals("11月28日 周六，20:00 – 11月30日 12:00，旅行，工作", chipDescription(entries[0], ZONE, "工作"))
        assertEquals("11月29日 周日，11月28日 20:00 – 11月30日 12:00，旅行（续），工作", chipDescription(entries[1], ZONE, "工作"))
        val holiday = CalendarProjection.dayEntries(listOf(scheduled("h", allDay(LocalDate.of(2026, 10, 1), 7), "国庆")), DateWindow(LocalDate.of(2026, 10, 1), LocalDate.of(2026, 10, 8)), ZONE)
        assertEquals("10月1日 周四，全天，10月1日至10月7日，国庆", chipDescription(holiday[0], ZONE, ""))
    }
}

class BlockColorTest {
    @Test
    fun `深色底用白字 浅色底用深字`() {
        assertEquals(Color.White, contrastingTextColor(Color(0xFFC23B22)))
        assertEquals(Color.White, contrastingTextColor(Color(0xFF2F6BFF)))
        assertEquals(Color.White, contrastingTextColor(Color(0xFF3F8F4F)))
        // 浅黄、纯白：白字对比度不足，改用深字。
        assertTrue(contrastingTextColor(Color(0xFFFFD54F)) != Color.White)
        assertTrue(contrastingTextColor(Color.White) != Color.White)
    }

    @Test
    fun `半透明日历色合成到页面底色上 不透明的原样保留`() {
        val surface = Color(0xFFF6F8FC)
        val half = solidBlockColor(Color(0x80FF0000), surface)
        assertTrue(half.red > surface.red && half.green < surface.green)
        assertEquals(Color(0xFF112233), solidBlockColor(Color(0xFF112233), surface))
    }
}

class AgendaItemsTest {
    private fun entry(id: String, date: LocalDate): DayEntry {
        val s = scheduled(id, timed(at(date.year, date.monthValue, date.dayOfMonth, 9, 0), at(date.year, date.monthValue, date.dayOfMonth, 10, 0)))
        return CalendarProjection.dayEntries(listOf(s), DateWindow(date, date), ZONE).single()
    }

    private fun group(date: LocalDate, vararg ids: String) = AgendaGroup(date, ids.map { entry(it, date) })

    private val window = DateWindow(LocalDate.of(2026, 11, 14), LocalDate.of(2026, 12, 13))

    @Test
    fun `组头与行按日期排列 定位日没有日程时插入一行提示`() {
        val items = agendaItems(
            groups = listOf(group(LocalDate.of(2026, 11, 27), "a"), group(LocalDate.of(2026, 11, 30), "b", "c")),
            target = LocalDate.of(2026, 11, 28),
            startReached = false,
            endReached = false,
            window = window,
        )
        assertEquals(
            listOf("Heading 11-27", "Row a", "Hint 11-28", "Heading 11-30", "Row b", "Row c"),
            items.map {
                when (it) {
                    is AgendaItem.Heading -> "Heading ${it.date.monthValue}-${it.date.dayOfMonth}"
                    is AgendaItem.Row -> "Row ${it.entry.key.eventId}"
                    is AgendaItem.Hint -> "Hint ${it.date.monthValue}-${it.date.dayOfMonth}"
                    is AgendaItem.More -> "More"
                    is AgendaItem.Empty -> "Empty"
                }
            },
        )
        assertEquals(1, (items[0] as AgendaItem.Heading).count)
        assertEquals(2, (items[3] as AgendaItem.Heading).count)
    }

    @Test
    fun `定位日有日程时不插提示 目标在末尾或开头也落在正确位置`() {
        val groups = listOf(group(LocalDate.of(2026, 11, 27), "a"))
        assertEquals(2, agendaItems(groups, LocalDate.of(2026, 11, 27), false, false, window).size)
        val after = agendaItems(groups, LocalDate.of(2026, 12, 5), false, false, window)
        assertTrue(after.last() is AgendaItem.Hint)
        val before = agendaItems(groups, LocalDate.of(2026, 11, 15), false, false, window)
        assertTrue(before.first() is AgendaItem.Hint)
        assertEquals(2, agendaItems(groups, null, false, false, window).size)
    }

    @Test
    fun `已探明的方向显示查看入口 整个窗口没有日程时只留目标日的提示 没有目标才是空态`() {
        val groups = listOf(group(LocalDate.of(2026, 11, 27), "a"))
        val items = agendaItems(groups, null, startReached = true, endReached = true, window = window)
        assertTrue(items.first() is AgendaItem.More && !(items.first() as AgendaItem.More).towardFuture)
        assertTrue(items.last() is AgendaItem.More && (items.last() as AgendaItem.More).towardFuture)
        assertEquals(window.start, items.first().date)
        assertEquals(window.end, items.last().date)

        val emptyWithTarget = agendaItems(emptyList(), LocalDate.of(2026, 11, 28), startReached = true, endReached = false, window = window)
        assertEquals(2, emptyWithTarget.size)
        assertEquals(LocalDate.of(2026, 11, 28), (emptyWithTarget[1] as AgendaItem.Hint).date)

        val empty = agendaItems(emptyList(), null, startReached = false, endReached = false, window = window)
        assertEquals(1, empty.size)
        assertEquals(window.start, (empty.single() as AgendaItem.Empty).date)
    }

    @Test
    fun `行键包含日期 事件与实例起点`() {
        val a = entry("a", LocalDate.of(2026, 11, 27))
        val anotherDay = entry("a", LocalDate.of(2026, 11, 28))
        assertTrue(agendaItemKey(AgendaItem.Row(a)) != agendaItemKey(AgendaItem.Row(anotherDay)))
        assertEquals(agendaItemKey(AgendaItem.Row(a)), agendaItemKey(AgendaItem.Row(a.copy())))
    }

    private fun agendaItemKey(item: AgendaItem): String = when (item) {
        is AgendaItem.Heading -> "day-${item.date}"
        is AgendaItem.Row -> "row-${item.entry.day}-${item.entry.key.eventId}-${item.entry.key.originalStart}"
        is AgendaItem.Hint -> "hint-${item.date}"
        is AgendaItem.More -> "more-${if (item.towardFuture) "end" else "start"}"
        is AgendaItem.Empty -> "empty"
    }
}
