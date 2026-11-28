package cn.vectory.calwidget.core.domain

import cn.vectory.calwidget.core.ical.EventSchedule
import cn.vectory.calwidget.core.ical.Occurrence
import cn.vectory.calwidget.core.ical.ParsedCalendar
import cn.vectory.calwidget.core.ical.ParsedVEvent
import cn.vectory.calwidget.core.ical.RecurrenceExpander
import cn.vectory.calwidget.core.ical.IcsDateTime
import cn.vectory.calwidget.core.ical.EventIndex
import cn.vectory.calwidget.core.ical.IcsEditor
import cn.vectory.calwidget.core.ical.ResolvedDateTime
import cn.vectory.calwidget.core.model.Event
import cn.vectory.calwidget.core.model.EventDraft
import cn.vectory.calwidget.core.model.ReminderSpec
import cn.vectory.calwidget.core.model.SyncStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime

private val ZONE: ZoneId = ZoneId.of("Asia/Shanghai")

private fun at(y: Int, m: Int, d: Int, h: Int, min: Int): Instant =
    ZonedDateTime.of(y, m, d, h, min, 0, 0, ZONE).toInstant()

private fun allDay(start: LocalDate, days: Long): Occurrence {
    val end = start.plusDays(days)
    return Occurrence(
        start = start.atStartOfDay(ZONE).toInstant(),
        end = end.atStartOfDay(ZONE).toInstant(),
        allDay = true,
        allDayStart = start,
        allDayEndExcl = end,
        zone = ZONE,
    )
}

private fun timed(start: Instant, end: Instant, masterStart: Instant? = null): Occurrence =
    Occurrence(start = start, end = end, allDay = false, allDayStart = null, allDayEndExcl = null, zone = ZONE, masterStart = masterStart)

class OverlapLayoutTest {
    private fun slots(vararg pairs: Pair<Instant, Instant>) = OverlapLayout.assign(pairs.toList())

    @Test
    fun `无重叠时各自单列`() {
        val s = slots(at(2026, 1, 1, 9, 0) to at(2026, 1, 1, 10, 0), at(2026, 1, 1, 11, 0) to at(2026, 1, 1, 12, 0))
        assertEquals(listOf(LayoutSlot(0, 0, 1, 1), LayoutSlot(1, 0, 1, 1)), s)
    }

    @Test
    fun `重叠簇分列且允许复用已结束的列`() {
        val s = slots(
            at(2026, 1, 1, 9, 0) to at(2026, 1, 1, 11, 0),   // A col0
            at(2026, 1, 1, 10, 0) to at(2026, 1, 1, 12, 0),  // B col1
            at(2026, 1, 1, 11, 0) to at(2026, 1, 1, 12, 0),  // C 回到 col0
        )
        assertEquals(listOf(LayoutSlot(0, 0, 2, 1), LayoutSlot(1, 1, 2, 1), LayoutSlot(2, 0, 2, 1)), s)
    }

    @Test
    fun `首事件较长时后来的并列放置`() {
        val s = slots(
            at(2026, 1, 1, 9, 0) to at(2026, 1, 1, 12, 0),
            at(2026, 1, 1, 9, 0) to at(2026, 1, 1, 10, 0),
        )
        assertEquals(2, s[0].columns)
        assertEquals(2, s[1].columns)
        assertTrue(s[0].column != s[1].column)
    }

    @Test
    fun `独立簇互不影响`() {
        val s = slots(at(2026, 1, 1, 9, 0) to at(2026, 1, 1, 10, 0), at(2026, 1, 2, 9, 0) to at(2026, 1, 2, 10, 0))
        assertTrue(s.all { it.columns == 1 && it.column == 0 })
    }

    @Test
    fun `向右扩展跨度`() {
        // A 9-10 col0；B 9-12 col1；C 10-11 进入 col0（A 已结束）
        val s = slots(
            at(2026, 1, 1, 9, 0) to at(2026, 1, 1, 10, 0),
            at(2026, 1, 1, 9, 0) to at(2026, 1, 1, 12, 0),
            at(2026, 1, 1, 10, 0) to at(2026, 1, 1, 11, 0),
        )
        assertEquals(1, s[0].span)
        assertEquals(1, s[2].span)
        // 单列簇可向右扩展到全部列（这里总列数为 2，均被 B 阻挡）
        assertEquals(2, s[0].columns)
    }

    @Test
    fun `输出顺序与输入一致`() {
        val s = slots(at(2026, 1, 1, 13, 0) to at(2026, 1, 1, 14, 0), at(2026, 1, 1, 9, 0) to at(2026, 1, 1, 10, 0))
        assertEquals(0, s[0].index)
        assertEquals(1, s[1].index)
    }
}

class WidgetAgendaProjectorTest {
    // 基准时刻：2026-11-27（周五）10:00
    private val now = at(2026, 11, 27, 10, 0)
    private val today = LocalDate.of(2026, 11, 27)

    private fun item(id: String, summary: String, occ: Occurrence, color: String = "#112233") = AgendaInput(id, summary, color, occ)

    @Test
    fun `隐藏已结束实例且进行中的保留`() {
        val ended = timed(at(2026, 11, 27, 8, 0), at(2026, 11, 27, 9, 0))
        val ongoing = timed(at(2026, 11, 27, 9, 30), at(2026, 11, 27, 11, 0))
        val allDayEnded = allDay(LocalDate.of(2026, 11, 26), 1)
        val r = WidgetAgendaProjector.project(now, ZONE, listOf(item("a", "已结束", ended), item("b", "进行中", ongoing), item("c", "昨天全天", allDayEnded)), 4)
        assertEquals(listOf("b"), r.rows.map { it.eventId })
        assertTrue(r.rows[0].ongoing)
        assertEquals("09:30", r.rows[0].timeLabel)
    }

    @Test
    fun `时间标签规则`() {
        val items = listOf(
            item("today", "今天", timed(at(2026, 11, 27, 14, 30), at(2026, 11, 27, 15, 30))),
            item("tmrw", "明天", timed(at(2026, 11, 28, 9, 30), at(2026, 11, 28, 10, 30))),
            item("later", "周日", timed(at(2026, 11, 29, 10, 0), at(2026, 11, 29, 11, 0))),
            item("all", "全天", allDay(today.plusDays(1), 1)),
        )
        val r = WidgetAgendaProjector.project(now, ZONE, items, 10)
        assertEquals(listOf("14:30", "+1 全天", "+1 09:30", "+2 10:00"), r.rows.map { it.timeLabel })
        assertEquals(listOf(0, 1, 1, 2), r.rows.map { it.dayOffsetDays })
        assertEquals(listOf("14:30", "全天", "09:30", "10:00"), r.rows.map { it.timeText })
        assertEquals(listOf("今天", "明天", "明天", "11月29日"), r.rows.map { it.dateText })
        assertEquals("11月27日 周五", r.dateLabel)
    }

    @Test
    fun `跨多日进行中实例保持零偏移并标识进行中或全天`() {
        val ongoingAllDay = allDay(LocalDate.of(2026, 11, 26), 3)
        val ongoingTimed = timed(at(2026, 11, 26, 22, 0), at(2026, 11, 27, 12, 0))
        val r = WidgetAgendaProjector.project(
            now,
            ZONE,
            listOf(item("x", "出差", ongoingAllDay), item("y", "值班", ongoingTimed)),
            4,
        )
        assertEquals(listOf(0, 0), r.rows.map { it.dayOffsetDays })
        assertEquals(listOf("全天", "进行中"), r.rows.map { it.timeText })
        assertEquals(listOf("全天", "进行中"), r.rows.map { it.timeLabel })
        assertEquals(listOf("今天", "今天"), r.rows.map { it.dateText })
        assertTrue(r.rows.all { it.ongoing })
    }

    @Test
    fun `排序为日期 全天置顶 开始时间`() {
        val items = listOf(
            item("b", "b", timed(at(2026, 11, 27, 14, 30), at(2026, 11, 27, 15, 30))),
            item("z", "z", allDay(LocalDate.of(2026, 11, 27), 1)),
            item("a", "a", timed(at(2026, 11, 27, 9, 0), at(2026, 11, 27, 9, 30)).let { timed(it.start.plus(Duration.ofHours(1)), it.end.plus(Duration.ofHours(1))) }),
        )
        val r = WidgetAgendaProjector.project(now, ZONE, items, 10)
        assertEquals(listOf("z", "a", "b"), r.rows.map { it.eventId })
    }

    @Test
    fun `固定条数与溢出计数`() {
        val items = (0 until 10).map { i ->
            val s = at(2026, 11, 30, 8 + i, 0)
            item("e$i", "事件$i", timed(s, s.plus(Duration.ofMinutes(30))))
        }
        val r = WidgetAgendaProjector.project(now, ZONE, items, 3)
        assertEquals(3, r.rows.size)
        assertEquals(7, r.overflowCount)
        assertFalse(r.isEmpty)
    }

    @Test
    fun `七天窗口边界`() {
        val justOutside = timed(at(2026, 12, 4, 0, 0), at(2026, 12, 4, 1, 0))
        val lastMinute = timed(at(2026, 12, 3, 23, 0), at(2026, 12, 4, 0, 0))
        val r = WidgetAgendaProjector.project(now, ZONE, listOf(item("out", "x", justOutside), item("in", "y", lastMinute)), 5)
        assertEquals(listOf("in"), r.rows.map { it.eventId })
        assertEquals(6, r.rows[0].dayOffsetDays)
        assertEquals("12月3日", r.rows[0].dateText)
    }

    @Test
    fun `4x2宽卡完整日期标签覆盖今天明天与跨月跨年具体日期`() {
        assertEquals("今天", WidgetAgendaProjector.wideDateLabel(0, LocalDate.of(2026, 12, 31)))
        assertEquals("明天", WidgetAgendaProjector.wideDateLabel(1, LocalDate.of(2027, 1, 1)))
        assertEquals("1月2日", WidgetAgendaProjector.wideDateLabel(2, LocalDate.of(2027, 1, 2)))
        assertEquals("1月6日", WidgetAgendaProjector.wideDateLabel(6, LocalDate.of(2027, 1, 6)))
    }

    @Test
    fun `空标题显示无标题`() {
        val r = WidgetAgendaProjector.project(now, ZONE, listOf(item("e", "   ", timed(at(2026, 11, 27, 14, 0), at(2026, 11, 27, 15, 0)))), 3)
        assertEquals("(无标题)", r.rows[0].title)
        assertTrue(WidgetAgendaProjector.project(now, ZONE, emptyList(), 3).isEmpty)
    }
}

class ReminderPlannerTest {
    private val now = at(2026, 11, 27, 10, 0)

    @Test
    fun `定时事件提前分钟数`() {
        val occ = timed(at(2026, 11, 27, 14, 0), at(2026, 11, 27, 15, 0))
        val plan = ReminderPlanner.plan(now, ZONE, listOf(ReminderCandidate("e1", occ, listOf(ReminderTrigger.Relative(ReminderSpec.BeforeStart(15))))), emptySet())
        assertEquals(1, plan.size)
        assertEquals(at(2026, 11, 27, 13, 45), plan[0].triggerAt)
        assertEquals(15, plan[0].triggerMinutes)
        assertEquals("e1|${occ.start}|15", plan[0].key)
    }

    @Test
    fun `全天事件当天九点与前一天二十一点`() {
        val occ = allDay(LocalDate.of(2026, 11, 28), 1)
        val triggers = listOf(
            ReminderTrigger.Relative(ReminderSpec.AllDayAt(0, LocalTime.of(9, 0))),
            ReminderTrigger.Relative(ReminderSpec.AllDayAt(-1, LocalTime.of(21, 0))),
        )
        val plan = ReminderPlanner.plan(now, ZONE, listOf(ReminderCandidate("e2", occ, triggers)), emptySet())
        assertEquals(listOf(at(2026, 11, 27, 21, 0), at(2026, 11, 28, 9, 0)), plan.map { it.triggerAt })
        assertEquals(listOf(-180, 540), plan.map { it.triggerMinutes })
    }

    @Test
    fun `全天触发器对定时事件无效`() {
        val occ = timed(at(2026, 11, 27, 14, 0), at(2026, 11, 27, 15, 0))
        val plan = ReminderPlanner.plan(now, ZONE, listOf(ReminderCandidate("e", occ, listOf(ReminderTrigger.Relative(ReminderSpec.AllDayAt(0, LocalTime.of(9, 0)))))), emptySet())
        assertTrue(plan.isEmpty())
    }

    @Test
    fun `绝对触发与已触发过滤`() {
        val occ = timed(at(2026, 11, 27, 14, 0), at(2026, 11, 27, 15, 0))
        val abs = ReminderTrigger.Absolute(at(2026, 11, 27, 11, 0))
        val fired = ReminderTrigger.Relative(ReminderSpec.BeforeStart(30))
        val plan = ReminderPlanner.plan(
            now, ZONE,
            candidates = listOf(ReminderCandidate("e", occ, listOf(abs, fired))),
            firedKeys = setOf(ReminderPlanner.key("e", occ, 30)),
        )
        assertEquals(1, plan.size)
        assertNull(plan[0].triggerMinutes)
        assertEquals("e|${occ.start}|abs", plan[0].key)
        assertEquals(at(2026, 11, 27, 11, 0), ReminderPlanner.nextTriggerAt(plan))
    }

    @Test
    fun `过期与超出窗口的提醒被跳过`() {
        val occSoon = timed(at(2026, 11, 27, 9, 30), at(2026, 11, 27, 9, 40))     // 已结束
        val occGrace = timed(at(2026, 11, 27, 11, 0), at(2026, 11, 27, 12, 0))    // 提前 30 分钟 → 10:30 尚未触发
        val occLate = timed(at(2026, 11, 27, 10, 30), at(2026, 11, 27, 12, 0))    // 提前 60 分钟 → 09:00，超过宽限 60 分钟
        val far = timed(at(2026, 12, 20, 9, 0), at(2026, 12, 20, 10, 0))         // 超出 14 天窗口
        val plan = ReminderPlanner.plan(
            now, ZONE,
            listOf(
                ReminderCandidate("soon", occSoon, listOf(ReminderTrigger.Relative(ReminderSpec.BeforeStart(5)))),
                ReminderCandidate("grace", occGrace, listOf(ReminderTrigger.Relative(ReminderSpec.BeforeStart(30)))),
                ReminderCandidate("late", occLate, listOf(ReminderTrigger.Relative(ReminderSpec.BeforeStart(120)))),
                ReminderCandidate("far", far, listOf(ReminderTrigger.Relative(ReminderSpec.BeforeStart(10)))),
            ),
            emptySet(),
        )
        assertEquals(listOf("grace"), plan.map { it.eventId })
    }

    @Test
    fun `按触发时刻升序`() {
        val a = timed(at(2026, 11, 28, 9, 0), at(2026, 11, 28, 10, 0))
        val b = timed(at(2026, 11, 27, 20, 0), at(2026, 11, 27, 21, 0))
        val plan = ReminderPlanner.plan(
            now, ZONE,
            listOf(
                ReminderCandidate("a", a, listOf(ReminderTrigger.Relative(ReminderSpec.BeforeStart(60)))),
                ReminderCandidate("b", b, listOf(ReminderTrigger.Relative(ReminderSpec.BeforeStart(15)))),
            ),
            emptySet(),
        )
        assertEquals(listOf("b", "a"), plan.map { it.eventId })
    }
}

/** 用最小假实现验证 [EventSchedule] 的分组与归属逻辑（真实引擎另有测试）。 */
class EventScheduleTest {
    private val editor = object : IcsEditor {
        override fun parse(ics: String): ParsedCalendar = ParsedCalendar(
            events = listOf(
                ParsedVEvent(
                    uid = ics.substringAfter("uid:").substringBefore(';'),
                    summary = ics,
                    description = null,
                    location = null,
                    dtStart = IcsDateTime.ofInstantUtc(at(2026, 11, 27, 9, 0)),
                    dtEnd = IcsDateTime.ofInstantUtc(at(2026, 11, 27, 10, 0)),
                    duration = null,
                    rrule = if ("recurring" in ics) "FREQ=DAILY" else null,
                    rdates = emptyList(),
                    exdates = emptyList(),
                    recurrenceId = if ("ex" in ics) IcsDateTime.ofInstantUtc(at(2026, 11, 29, 9, 0)) else null,
                    alarms = emptyList(),
                    sequence = 0,
                    status = null,
                ),
            ),
            vtimezones = emptyMap(),
            prodId = null,
        )

        override fun index(ics: String, uid: String?, systemZone: ZoneId): EventIndex = throw UnsupportedOperationException()
        override fun create(draft: EventDraft, uid: String, now: Instant): String = "created:$uid"
        override fun update(ics: String, uid: String?, draft: EventDraft, now: Instant, systemZone: ZoneId): String = "updated"
        override fun addExdate(ics: String, uid: String?, occurrenceStart: Instant, systemZone: ZoneId): String = "exdate"
        override fun replaceDisplayAlarms(ics: String, uid: String?, reminders: List<ReminderSpec>, allDay: Boolean, now: Instant, systemZone: ZoneId): String = "alarms"
    }

    private val expander = object : RecurrenceExpander {
        var expandedWith: List<ParsedVEvent>? = null
        override fun expand(master: ParsedVEvent, exceptions: List<ParsedVEvent>, windowStart: Instant, windowEnd: Instant, systemZone: ZoneId, zoneOfTzid: (String) -> ZoneId?): List<Occurrence> {
            expandedWith = exceptions
            val first = master.dtStart.resolve(systemZone, systemZone, zoneOfTzid)
            val start = (first as ResolvedDateTime.AtInstant).instant
            return listOf(
                timed(start, start.plus(Duration.ofHours(1)), masterStart = start),
                timed(start.plus(Duration.ofDays(2)), start.plus(Duration.ofDays(2)).plus(Duration.ofHours(1)), masterStart = start.plus(Duration.ofDays(2))),
            )
        }

        override fun single(event: ParsedVEvent, systemZone: ZoneId, zoneOfTzid: (String) -> ZoneId?): Occurrence? {
            val s = (event.dtStart.resolve(systemZone, systemZone, zoneOfTzid) as ResolvedDateTime.AtInstant).instant
            val e = (event.dtEnd!!.resolve(systemZone, systemZone, zoneOfTzid) as ResolvedDateTime.AtInstant).instant
            return timed(s, e)
        }

        override fun countInstances(master: ParsedVEvent, systemZone: ZoneId, zoneOfTzid: (String) -> ZoneId?, cap: Int): Int? = 2
    }

    private fun event(id: String, uid: String, ics: String, recurrenceId: String? = null) = Event(
        id = id, calendarId = "cal", uid = uid, remoteHref = null, etag = null, icalendarData = ics,
        summary = ics, description = null, location = null, isAllDay = false,
        startEpochMs = 0, endEpochMs = 0, allDayStartDate = null, allDayEndDateExcl = null,
        timezoneId = null, isFloating = false, rrule = if (recurrenceId == null && "recurring" in ics) "FREQ=DAILY" else null,
        recurrenceId = recurrenceId, reminderMinutes = null, syncStatus = SyncStatus.CLEAN,
        conflictRemoteIcs = null, conflictRemoteEtag = null, conflictRemoteDeleted = false, lastError = null,
        deletedAtMs = null, createdAtMs = 0, updatedAtMs = 0,
    )

    @Test
    fun `重复主事件展开并吸收例外`() {
        val schedule = EventSchedule(editor, expander)
        val events = listOf(
            event("m", "u1", "uid:u1;recurring"),
            event("x", "u1", "uid:u1;ex", recurrenceId = "20261129T090000Z"),
        )
        val out = schedule.occurrences(events, at(2026, 11, 1, 0, 0), at(2026, 12, 31, 0, 0), ZONE)
        assertEquals(2, out.size)
        assertNotNull(expander.expandedWith)
        assertEquals(1, expander.expandedWith!!.size)
        // 第 2 个实例对应例外行的 RECURRENCE-ID → 归属例外行
        assertEquals("x", out[1].event.id)
        assertEquals("m", out[0].event.id)
    }

    @Test
    fun `已删除行不出现且非重复行作为单实例`() {
        val schedule = EventSchedule(editor, expander)
        val single = event("s", "u2", "uid:u2").copy(syncStatus = SyncStatus.CLEAN)
        val deleted = event("d", "u3", "uid:u3").copy(syncStatus = SyncStatus.DELETED_LOCAL)
        val out = schedule.occurrences(listOf(single, deleted), at(2026, 11, 1, 0, 0), at(2026, 12, 31, 0, 0), ZONE)
        assertEquals(listOf("s"), out.map { it.event.id })
        assertEquals(at(2026, 11, 27, 10, 0), out[0].occurrence.end)
    }
}
