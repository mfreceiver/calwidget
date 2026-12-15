package cn.vectory.calwidget.core.domain

import cn.vectory.calwidget.core.domain.agendaGroups
import cn.vectory.calwidget.core.model.Account
import cn.vectory.calwidget.core.model.Calendar
import cn.vectory.calwidget.core.model.Event
import cn.vectory.calwidget.core.model.SyncStatus
import cn.vectory.calwidget.core.series.Completeness
import cn.vectory.calwidget.core.series.DateRange
import cn.vectory.calwidget.core.series.DefaultSeriesExpander
import cn.vectory.calwidget.core.series.ExpansionBudget
import cn.vectory.calwidget.core.series.ExpansionResult
import cn.vectory.calwidget.core.series.QueryWindow
import cn.vectory.calwidget.core.series.ResolvedOccurrence
import cn.vectory.calwidget.core.series.SeriesAssembly
import cn.vectory.calwidget.core.series.SeriesAssembler
import cn.vectory.calwidget.core.storage.AgendaRead
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime

/**
 * 隐藏日历（`isVisible = false`）的条目必须被 [CalendarProjection] 的三条入口（[CalendarProjection.dayEntries]、
 * [CalendarProjection.weekBlocks]、[agendaGroups]）以及挂件投影 / 提醒计划**完全排除**，
 * 同时保留可见对照日历的条目。
 *
 * 实例由真实的 [SeriesAssembler] + [DefaultSeriesExpander] 从 ical 展开，`OccurrenceId.seriesKey.calendarId`
 * 即投影层用来回查日历可见性的键。
 */
class CalendarProjectionVisibilityTest {

    // ----------------------------------------------------------------------------------------- 夹具

    private fun ics(uid: String, vararg lines: String): String =
        (listOf("BEGIN:VCALENDAR", "VERSION:2.0", "PRODID:-//CalWidget//VisibilityTest//ZH", "BEGIN:VEVENT", "UID:$uid", "DTSTAMP:20260101T000000Z") +
            lines.toList() + listOf("END:VEVENT", "END:VCALENDAR")).joinToString("\r\n")

    private fun event(calendarId: String, uid: String, vararg lines: String): Event = Event(
        id = "$calendarId/$uid", calendarId = calendarId, uid = uid, remoteHref = "/$calendarId/$uid.ics", etag = null,
        icalendarData = ics(uid, *lines), summary = uid, description = null, location = null, isAllDay = false,
        startEpochMs = 0L, endEpochMs = 0L, allDayStartDate = null, allDayEndDateExcl = null, timezoneId = null,
        isFloating = false, rrule = null, recurrenceId = null, reminderMinutes = null, syncStatus = SyncStatus.CLEAN,
        conflictRemoteIcs = null, conflictRemoteEtag = null, conflictRemoteDeleted = false, lastError = null,
        deletedAtMs = null, createdAtMs = 0L, updatedAtMs = 0L,
    )

    private fun calendar(id: String, visible: Boolean): Calendar = Calendar(
        id = id, accountId = Account.SINGLE_ACCOUNT_ID, remoteUrl = "https://example.test/$id/", displayName = id,
        remoteColor = null, localColor = null, isVisible = visible, isLocalReadonly = false, remoteReadonly = false,
        supportsSyncToken = false, ctag = null, syncToken = null, sortOrder = 0, updatedAtMs = 0L,
    )

    private val displayAlarm = arrayOf("BEGIN:VALARM", "ACTION:DISPLAY", "DESCRIPTION:提醒", "TRIGGER:-PT15M", "END:VALARM")

    /** 隐藏日历：一条跨三日（03-10 ~ 03-12）的全天 + 一条单日（03-11）带提醒的定时。 */
    private val hiddenEvents = listOf(
        event(HIDDEN, "hidden-span", "DTSTART;VALUE=DATE:20260310", "DTEND;VALUE=DATE:20260313"),
        event(HIDDEN, "hidden-single", "DTSTART;TZID=Asia/Shanghai:20260311T090000", "DTEND;TZID=Asia/Shanghai:20260311T100000", *displayAlarm),
    )

    /** 可见对照日历：一条单日（03-11）带提醒的定时。 */
    private val visibleEvents = listOf(
        event(VISIBLE, "visible-single", "DTSTART;TZID=Asia/Shanghai:20260311T140000", "DTEND;TZID=Asia/Shanghai:20260311T150000", *displayAlarm),
    )

    private fun expand(vararg events: Event): List<ResolvedOccurrence> {
        val expander = DefaultSeriesExpander()
        val window = QueryWindow.forDates(WINDOW, ZONE)
        return SeriesAssembler().assemble(events.toList(), ZONE).values.flatMap { assembly ->
            val series = (assembly as SeriesAssembly.Ready).series
            expander.expand(series, window, BUDGET).items
        }
    }

    private fun read(hiddenVisible: Boolean): AgendaRead {
        val occurrences = expand(*(hiddenEvents + visibleEvents).toTypedArray())
        assertEquals("夹具自检：应展开出 3 个实例（跨日 1 + 单日 1 + 可见单日 1）", 3, occurrences.size)
        return AgendaRead(
            calendars = mapOf(HIDDEN to calendar(HIDDEN, hiddenVisible), VISIBLE to calendar(VISIBLE, true)),
            occurrences = ExpansionResult(occurrences, Completeness.Complete),
        )
    }

    private fun calendarIds(entries: List<DayEntryV2>): List<String> = entries.map { it.calendar.id }

    // ----------------------------------------------------------------------------------------- dayEntries

    @Test
    fun `dayEntries 完全排除隐藏日历的跨日与单日条目并保留可见对照`() {
        val entries = CalendarProjection.dayEntries(read(hiddenVisible = false), WINDOW, ZONE)
        assertEquals(listOf(VISIBLE), calendarIds(entries).distinct())
        assertEquals(1, entries.size)
        assertEquals("visible-single", entries.single().occurrence.id.seriesKey.uid)
        assertEquals(LocalDate.of(2026, 3, 11), entries.single().day)
        assertTrue(entries.single().calendar.isVisible)
        assertFalse(entries.any { it.occurrence.id.seriesKey.calendarId == HIDDEN })
        assertFalse(entries.any { it.calendar.id == HIDDEN })
    }

    @Test
    fun `dayEntries 的排除只取决于 isVisible：同一份数据在日历可见时全部出现`() {
        val entries = CalendarProjection.dayEntries(read(hiddenVisible = true), WINDOW, ZONE)
        assertEquals(5, entries.size)
        assertEquals(listOf(LocalDate.of(2026, 3, 10), LocalDate.of(2026, 3, 11), LocalDate.of(2026, 3, 12)),
            entries.filter { it.occurrence.id.seriesKey.uid == "hidden-span" }.map { it.day })
        assertEquals(3, entries.count { it.day == LocalDate.of(2026, 3, 11) })
        assertEquals(setOf(HIDDEN, VISIBLE), calendarIds(entries).toSet())
    }

    // ----------------------------------------------------------------------------------------- weekBlocks

    @Test
    fun `weekBlocks 不含隐藏日历的色块且可见对照的列区间不变`() {
        val entries = CalendarProjection.dayEntries(read(hiddenVisible = false), WINDOW, ZONE)
        val blocks = CalendarProjection.weekBlocks(entries, WEEK_START, ZONE)
        assertEquals(1, blocks.size)
        val block = blocks.single()
        assertEquals(VISIBLE, block.entry.calendar.id)
        assertEquals("visible-single", block.entry.occurrence.id.seriesKey.uid)
        // 2026-03-11 是周三：周一为第 0 列 → [2, 3)
        assertEquals(2, block.firstCol)
        assertEquals(3, block.endColExclusive)
        assertFalse(blocks.any { it.entry.occurrence.id.seriesKey.calendarId == HIDDEN })
    }

    @Test
    fun `weekBlocks 对照：隐藏日历改为可见后跨日色块与单日色块按列出现`() {
        val entries = CalendarProjection.dayEntries(read(hiddenVisible = true), WINDOW, ZONE)
        val blocks = CalendarProjection.weekBlocks(entries, WEEK_START, ZONE).sortedBy { it.firstCol }
        assertEquals(3, blocks.size)
        val span = blocks.first { it.entry.occurrence.id.seriesKey.uid == "hidden-span" }
        assertEquals(HIDDEN, span.entry.calendar.id)
        assertEquals(1, span.firstCol)
        assertEquals(4, span.endColExclusive)
        assertEquals(2, blocks.count { it.firstCol == 2 && it.endColExclusive == 3 })
    }

    // ----------------------------------------------------------------------------------------- agendaGroups

    @Test
    fun `agendaGroups 不含隐藏日历条目且只保留有可见日程的日期`() {
        val entries = CalendarProjection.dayEntries(read(hiddenVisible = false), WINDOW, ZONE)
        val groups = agendaGroups(entries)
        assertEquals(listOf(LocalDate.of(2026, 3, 11)), groups.map { it.date })
        assertEquals(listOf("visible-single"), groups.flatMap { it.entries }.map { it.occurrence.id.seriesKey.uid })
        assertEquals(listOf(VISIBLE), groups.flatMap { it.entries }.map { it.calendar.id })
        assertFalse(groups.flatMap { it.entries }.any { it.calendar.id == HIDDEN })
    }

    @Test
    fun `agendaGroups 对照：隐藏日历改为可见后三日分组齐全`() {
        val entries = CalendarProjection.dayEntries(read(hiddenVisible = true), WINDOW, ZONE)
        val groups = agendaGroups(entries)
        assertEquals(listOf(LocalDate.of(2026, 3, 10), LocalDate.of(2026, 3, 11), LocalDate.of(2026, 3, 12)), groups.map { it.date })
        assertEquals(listOf(1, 3, 1), groups.map { it.entries.size })
    }

    // ----------------------------------------------------------------------------------------- 同一可见性规则的其它入口

    @Test
    fun `挂件投影与提醒计划同样排除隐藏日历的条目与提醒`() {
        val read = read(hiddenVisible = false)
        val now = ZonedDateTime.of(2026, 3, 9, 8, 0, 0, 0, ZONE).toInstant()
        val agenda = WidgetAgendaProjector.projectAll(now, ZONE, read)
        assertEquals(listOf("visible-single"), agenda.rows.map { it.occurrence.id.seriesKey.uid })
        assertEquals(listOf(VISIBLE), agenda.rows.map { it.calendar.id })

        val plan = ReminderPlanner.plan(now, ZONE, read)
        assertEquals(1, plan.size)
        assertEquals("visible-single", plan.single().occurrence.id.seriesKey.uid)
        assertEquals(VISIBLE, plan.single().occurrence.id.seriesKey.calendarId)
        assertEquals(ZonedDateTime.of(2026, 3, 11, 13, 45, 0, 0, ZONE).toInstant(), plan.single().triggerAt)
    }

    @Test
    fun `对照：隐藏日历改为可见后挂件与提醒计划包含其条目`() {
        val read = read(hiddenVisible = true)
        val now = ZonedDateTime.of(2026, 3, 9, 8, 0, 0, 0, ZONE).toInstant()
        // 挂件投影：每个实例一行（跨日实例只在其首个覆盖日出现一次）→ 3 行
        val agenda = WidgetAgendaProjector.projectAll(now, ZONE, read)
        assertEquals(3, agenda.rows.size)
        assertEquals(setOf("hidden-span", "hidden-single", "visible-single"), agenda.rows.map { it.occurrence.id.seriesKey.uid }.toSet())
        val plan = ReminderPlanner.plan(now, ZONE, read)
        assertEquals(setOf("hidden-single", "visible-single"), plan.map { it.occurrence.id.seriesKey.uid }.toSet())
        assertEquals(2, plan.size)
    }

    @Test
    fun `日历表缺失该日历时条目同样被丢弃而非回退为可见`() {
        val read = read(hiddenVisible = false).copy(calendars = mapOf(VISIBLE to calendar(VISIBLE, true)))
        assertTrue(CalendarProjection.dayEntries(read, WINDOW, ZONE).none { it.occurrence.id.seriesKey.calendarId == HIDDEN })
        assertEquals(1, CalendarProjection.dayEntries(read, WINDOW, ZONE).size)
        assertTrue(ReminderPlanner.plan(Instant.parse("2026-03-09T00:00:00Z"), ZONE, read).none { it.occurrence.id.seriesKey.calendarId == HIDDEN })
    }

    private companion object {
        val ZONE: ZoneId = ZoneId.of("Asia/Shanghai")
        const val HIDDEN = "hidden"
        const val VISIBLE = "visible"
        val BUDGET = ExpansionBudget(300_000, 10_000)

        /** 2026-03-09（周一）起两周。 */
        val WEEK_START: LocalDate = LocalDate.of(2026, 3, 9)
        val WINDOW = DateRange(WEEK_START, WEEK_START.plusWeeks(2))
    }
}
