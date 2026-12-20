package cn.vectory.calwidget.core.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId

class WidgetTodoAndFusionProjectorTest {
    private val zone: ZoneId = ZoneId.of("Asia/Shanghai")
    // 2026-04-08 为周三，+4天 2026-04-12 为周日
    private val today: LocalDate = LocalDate.of(2026, 4, 8)
    private val now: Instant = today.atTime(10, 0).atZone(zone).toInstant()

    private fun ms(date: LocalDate, hour: Int, minute: Int = 0): Long =
        date.atTime(LocalTime.of(hour, minute)).atZone(zone).toInstant().toEpochMilli()

    private fun todo(
        id: String,
        summary: String = id,
        calendarId: String = "cal-1",
        calendarName: String = "默认清单",
        color: Long = 0xFF3B82F6L,
        uid: String? = "uid-$id",
        parentUid: String? = null,
        status: String = "NEEDS-ACTION",
        priority: Int = 0,
        dueIsAllDay: Boolean = false,
        dueDate: LocalDate? = null,
        effectiveDueEpochMs: Long? = null,
        isQuarantined: Boolean = false,
        isDeleted: Boolean = false,
        isVisibleCalendar: Boolean = true,
        todosEnabled: Boolean = true,
        createdAtMs: Long = 0L,
    ): WidgetTodoInput = WidgetTodoInput(
        id = id,
        calendarId = calendarId,
        calendarColorArgb = color,
        calendarName = calendarName,
        uid = uid,
        parentUid = parentUid,
        summary = summary,
        status = status,
        priority = priority,
        dueIsAllDay = dueIsAllDay,
        dueDate = dueDate,
        effectiveDueEpochMs = effectiveDueEpochMs,
        isQuarantined = isQuarantined,
        isDeleted = isDeleted,
        isVisibleCalendar = isVisibleCalendar,
        todosEnabled = todosEnabled,
        createdAtMs = createdAtMs,
    )

    private fun event(
        token: String,
        title: String = token,
        dayOffsetDays: Int = 0,
        isAllDay: Boolean = false,
        startEpochMs: Long? = null,
        timedEnd: Instant? = null,
        dateLabel: String = "",
        timeText: String = "",
        ongoing: Boolean = false,
        dotArgb: Long = 0xFF10B981L,
    ): WidgetFusionEventInput = WidgetFusionEventInput(
        token = token,
        title = title,
        dotArgb = dotArgb,
        dayOffsetDays = dayOffsetDays,
        dateLabel = dateLabel,
        timeText = timeText,
        ongoing = ongoing,
        isAllDay = isAllDay,
        startEpochMs = startEpochMs,
        timedEnd = timedEnd,
    )

    @Test
    fun `filters deleted hidden disabled completed and cancelled while keeping quarantined incomplete`() {
        val inputs = listOf(
            todo("keep-normal", status = "NEEDS-ACTION"),
            todo("keep-in-progress", status = "IN-PROCESS"),
            todo("keep-quarantined", isQuarantined = true),
            todo("drop-deleted", isDeleted = true),
            todo("drop-hidden", isVisibleCalendar = false),
            todo("drop-disabled", todosEnabled = false),
            todo("drop-completed", status = "COMPLETED"),
            todo("drop-completed-lower", status = "completed"),
            todo("drop-cancelled", status = "CANCELLED"),
            todo("drop-cancelled-lower", status = "cancelled"),
            todo("blank-title", summary = "   "),
        )

        val projection = WidgetTodoProjector.project(inputs, now, zone)
        assertEquals(
            setOf("keep-normal", "keep-in-progress", "keep-quarantined", "blank-title"),
            projection.rows.map { it.todoId }.toSet(),
        )
        assertEquals("(无标题)", projection.rows.first { it.todoId == "blank-title" }.title)
        assertTrue(projection.rows.all { it.stableKey == "td:${it.todoId}" })
    }

    @Test
    fun `classifies due sections labels and computes nextOverdueInstant accurately`() {
        val inputs = listOf(
            todo("overdue-allday", dueIsAllDay = true, dueDate = today.minusDays(2)),
            todo("overdue-timed-prevday", effectiveDueEpochMs = ms(today.minusDays(1), 23, 0)),
            todo("overdue-timed-today", effectiveDueEpochMs = ms(today, 9, 30)),
            todo("overdue-boundary-exact", effectiveDueEpochMs = now.toEpochMilli()),
            todo("today-timed", effectiveDueEpochMs = ms(today, 14, 0)),
            todo("today-allday", dueIsAllDay = true, dueDate = today),
            todo("tomorrow-allday", dueIsAllDay = true, dueDate = today.plusDays(1)),
            todo("upcoming-sunday", dueIsAllDay = true, dueDate = today.plusDays(4)), // 4/12 周日
            todo("undated-plain"),
            todo("undated-allday-null-date", dueIsAllDay = true, dueDate = null, effectiveDueEpochMs = ms(today, 11, 0)),
            // 不可见/已完成的更早定时项不应影响 nextOverdueInstant
            todo("hidden-earlier", isVisibleCalendar = false, effectiveDueEpochMs = ms(today, 10, 5)),
            todo("completed-earlier", status = "COMPLETED", effectiveDueEpochMs = ms(today, 10, 10)),
        )

        val projection = WidgetTodoProjector.project(inputs, now, zone)
        val byId = projection.rows.associateBy { it.todoId }

        assertEquals(4, projection.overdueCount)
        assertEquals(Instant.ofEpochMilli(ms(today, 14, 0)), projection.nextOverdueInstant)

        assertEquals(WidgetTodoSection.OVERDUE, byId.getValue("overdue-allday").section)
        assertEquals("逾期 2天", byId.getValue("overdue-allday").compactDueLabel)
        assertEquals("逾期", byId.getValue("overdue-allday").dateCapsuleLabel)

        assertEquals("逾期 1天", byId.getValue("overdue-timed-prevday").compactDueLabel)
        assertEquals("已逾期", byId.getValue("overdue-timed-today").compactDueLabel)
        assertEquals(WidgetTodoSection.OVERDUE, byId.getValue("overdue-boundary-exact").section)
        assertEquals("已逾期", byId.getValue("overdue-boundary-exact").compactDueLabel)

        assertEquals(WidgetTodoSection.TODAY, byId.getValue("today-timed").section)
        assertEquals("今天 14:00", byId.getValue("today-timed").compactDueLabel)
        assertEquals("今天", byId.getValue("today-timed").dateCapsuleLabel)

        assertEquals(WidgetTodoSection.TODAY, byId.getValue("today-allday").section)
        assertEquals("今天", byId.getValue("today-allday").compactDueLabel)
        assertEquals("今天", byId.getValue("today-allday").dateCapsuleLabel)

        assertEquals(WidgetTodoSection.UPCOMING, byId.getValue("tomorrow-allday").section)
        assertEquals("明天", byId.getValue("tomorrow-allday").compactDueLabel)
        assertEquals("明天", byId.getValue("tomorrow-allday").dateCapsuleLabel)

        assertEquals(WidgetTodoSection.UPCOMING, byId.getValue("upcoming-sunday").section)
        assertEquals("4/12", byId.getValue("upcoming-sunday").compactDueLabel)
        assertEquals("4/12 周日", byId.getValue("upcoming-sunday").dateCapsuleLabel)

        assertEquals(WidgetTodoSection.UNDATED, byId.getValue("undated-plain").section)
        assertEquals("", byId.getValue("undated-plain").compactDueLabel)
        assertEquals("", byId.getValue("undated-plain").dateCapsuleLabel)

        assertEquals(WidgetTodoSection.UNDATED, byId.getValue("undated-allday-null-date").section)
    }

    @Test
    fun `nextOverdueInstant picks next midnight for all-day todo due today when no earlier timed todo exists`() {
        val inputs = listOf(
            todo("today-allday", dueIsAllDay = true, dueDate = today),
            todo("future-allday", dueIsAllDay = true, dueDate = today.plusDays(10)),
        )

        val projection = WidgetTodoProjector.project(inputs, now, zone)
        assertEquals(today.plusDays(1).atStartOfDay(zone).toInstant(), projection.nextOverdueInstant)
    }

    @Test
    fun `strictly orders sections and sorts by due then RFC priority then createdAt then id`() {
        val inputs = listOf(
            todo("u-id-b", priority = 0, createdAtMs = 100L),
            todo("u-id-a", priority = 0, createdAtMs = 100L),
            todo("u-p9", priority = 9, createdAtMs = 999L),
            todo("u-p1-late", priority = 1, createdAtMs = 200L),
            todo("u-p1-early", priority = 1, createdAtMs = 100L),
            todo("up-2", dueIsAllDay = true, dueDate = today.plusDays(2), effectiveDueEpochMs = ms(today.plusDays(2), 0)),
            todo("up-1", effectiveDueEpochMs = ms(today.plusDays(1), 12)),
            todo("t-late", effectiveDueEpochMs = ms(today, 18)),
            todo("t-early", effectiveDueEpochMs = ms(today, 11)),
            todo("o-late", effectiveDueEpochMs = ms(today, 9)),
            todo("o-early", effectiveDueEpochMs = ms(today, 8)),
        )

        val projection = WidgetTodoProjector.project(inputs, now, zone)
        assertEquals(
            listOf(
                "o-early", "o-late",
                "t-early", "t-late",
                "up-1", "up-2",
                "u-p1-early", "u-p1-late", "u-p9", "u-id-a", "u-id-b",
            ),
            projection.rows.map { it.todoId },
        )
        assertEquals(
            listOf(
                WidgetTodoSection.OVERDUE, WidgetTodoSection.OVERDUE,
                WidgetTodoSection.TODAY, WidgetTodoSection.TODAY,
                WidgetTodoSection.UPCOMING, WidgetTodoSection.UPCOMING,
                WidgetTodoSection.UNDATED, WidgetTodoSection.UNDATED, WidgetTodoSection.UNDATED,
                WidgetTodoSection.UNDATED, WidgetTodoSection.UNDATED,
            ),
            projection.rows.map { it.section },
        )
    }

    @Test
    fun `subtasks clamp indent to 2 with depthHint and orphan or cycle nodes degrade safely`() {
        val inputs = listOf(
            // 深层链路：root -> child1 -> child2 -> child3 -> child4
            todo("root", uid = "r", createdAtMs = 1L),
            todo("child1", uid = "c1", parentUid = "r", createdAtMs = 2L),
            todo("child2", uid = "c2", parentUid = "c1", createdAtMs = 3L),
            todo("child3", uid = "c3", parentUid = "c2", createdAtMs = 4L),
            todo("child4", uid = "c4", parentUid = "c3", createdAtMs = 5L),
            // 跨集合同 UID 不得关联
            todo("cross-cal-orphan", calendarId = "cal-2", uid = "x1", parentUid = "r", createdAtMs = 6L),
            // 父任务已完成的孤儿
            todo("done-parent", uid = "dp", status = "COMPLETED", createdAtMs = 0L),
            todo("orphan-child", uid = "oc", parentUid = "dp", createdAtMs = 7L),
            // 自环
            todo("self-loop", uid = "sl", parentUid = "sl", createdAtMs = 8L),
            // 二元环 + 指向环的尾节点
            todo("cyc-a", uid = "ca", parentUid = "cb", createdAtMs = 9L),
            todo("cyc-b", uid = "cb", parentUid = "ca", createdAtMs = 10L),
            todo("tail-into-cyc", uid = "tc", parentUid = "cb", createdAtMs = 11L),
        )

        val projection = WidgetTodoProjector.project(inputs, now, zone)
        val byId = projection.rows.associateBy { it.todoId }

        assertEquals(11, projection.rows.size)
        assertFalse(byId.containsKey("done-parent"))

        assertEquals(0, byId.getValue("root").depth)
        assertEquals(0, byId.getValue("root").indentLevel)
        assertNull(byId.getValue("root").depthHint)

        assertEquals(1, byId.getValue("child1").depth)
        assertEquals(1, byId.getValue("child1").indentLevel)
        assertNull(byId.getValue("child1").depthHint)

        assertEquals(2, byId.getValue("child2").depth)
        assertEquals(2, byId.getValue("child2").indentLevel)
        assertNull(byId.getValue("child2").depthHint)

        assertEquals(3, byId.getValue("child3").depth)
        assertEquals(WidgetTodoProjector.MAX_WIDGET_INDENT, byId.getValue("child3").indentLevel)
        assertEquals("层级 3", byId.getValue("child3").depthHint)

        assertEquals(4, byId.getValue("child4").depth)
        assertEquals(WidgetTodoProjector.MAX_WIDGET_INDENT, byId.getValue("child4").indentLevel)
        assertEquals("层级 4", byId.getValue("child4").depthHint)

        // 深度链顺序紧邻父节点之后
        assertEquals(
            listOf("root", "child1", "child2", "child3", "child4"),
            projection.rows.take(5).map { it.todoId },
        )

        // 跨集合孤儿、缺失父节点、自环、环节点全部降级为根级（depth = 0）
        for (id in listOf("cross-cal-orphan", "orphan-child", "self-loop", "cyc-a", "cyc-b")) {
            assertEquals("Expected $id to degrade to root", 0, byId.getValue(id).depth)
            assertEquals(0, byId.getValue(id).indentLevel)
            assertNull(byId.getValue(id).depthHint)
        }
        // tail-into-cyc 不丢条目，且安全挂在已降级为根的 cyc-b 下
        assertEquals(1, byId.getValue("tail-into-cyc").depth)
    }

    @Test
    fun `fusion pins overdue once mixes 7-day window all-day first with event tie-break and pins undated bottom`() {
        val events = listOf(
            event("past-ev", dayOffsetDays = -1, startEpochMs = ms(today.minusDays(1), 9), timedEnd = Instant.ofEpochMilli(ms(today.minusDays(1), 10))),
            event("d0-allday", title = "出差", dayOffsetDays = 0, isAllDay = true),
            event("d0-14", title = "评审", dayOffsetDays = 0, startEpochMs = ms(today, 14), timedEnd = Instant.ofEpochMilli(ms(today, 15))),
            event("d0-16", title = "演示", dayOffsetDays = 0, startEpochMs = ms(today, 16), timedEnd = Instant.ofEpochMilli(ms(today, 17))),
            event("d4-10", title = "周会", dayOffsetDays = 4, startEpochMs = ms(today.plusDays(4), 10), timedEnd = Instant.ofEpochMilli(ms(today.plusDays(4), 11))),
            // 超过 7 天范围：不应渲染，但 timedEnd 若为最小未来时刻仍参与计算
            event("d9-ev", title = "远期事件", dayOffsetDays = 9, startEpochMs = ms(today.plusDays(9), 8), timedEnd = Instant.ofEpochMilli(ms(today.plusDays(9), 9))),
        )
        val todos = listOf(
            todo("od-prev", summary = "补报销", dueIsAllDay = true, dueDate = today.minusDays(1)),
            todo("od-today", summary = "早间逾期", effectiveDueEpochMs = ms(today, 8, 30)),
            todo("d0-allday-td", summary = "全天待办", dueIsAllDay = true, dueDate = today),
            todo("d0-14-td", summary = "同刻待办", effectiveDueEpochMs = ms(today, 14)),
            todo("d0-11-td", summary = "午间待办", effectiveDueEpochMs = ms(today, 11)),
            todo("d1-td", summary = "明天任务", dueIsAllDay = true, dueDate = today.plusDays(1)),
            todo("d7-far", summary = "第8天任务", effectiveDueEpochMs = ms(today.plusDays(7), 9)),
            todo("undated-1", summary = "买咖啡"),
            todo("done-hidden", status = "COMPLETED", dueIsAllDay = true, dueDate = today),
        )

        val projection = WidgetFusionProjector.project(events, todos, now, zone)
        assertEquals(2, projection.overdueCount)
        assertEquals(Instant.ofEpochMilli(ms(today, 15)), projection.nextTimedEventEnd)
        assertEquals(Instant.ofEpochMilli(ms(today, 11)), projection.nextTodoOverdueInstant)

        val expectedHeaders = listOf(
            WidgetFusionItem.Header(id = "overdue", title = "逾期待办", badgeCount = 2),
            WidgetFusionItem.Header(id = "day-0", title = "今天"),
            WidgetFusionItem.Header(id = "day-1", title = "明天"),
            WidgetFusionItem.Header(id = "day-4", title = "4月12日 周日"),
            WidgetFusionItem.Header(id = "undated", title = "无截止日期"),
        )
        assertEquals(expectedHeaders, projection.items.filterIsInstance<WidgetFusionItem.Header>())

        assertEquals(
            listOf(
                "hdr:overdue",
                "td:od-today",
                "td:od-prev",
                "hdr:day-0",
                "ev:d0-allday",
                "td:d0-allday-td",
                "td:d0-11-td",
                "ev:d0-14",
                "td:d0-14-td",
                "ev:d0-16",
                "hdr:day-1",
                "td:d1-td",
                "hdr:day-4",
                "ev:d4-10",
                "hdr:undated",
                "td:undated-1",
            ),
            projection.items.map { it.stableKey },
        )

        // 逾期待办仅出现一次，未重复落入 day-0
        assertEquals(1, projection.items.count { it.stableKey == "td:od-today" })
        assertEquals(1, projection.items.count { it.stableKey == "td:od-prev" })
        // 窗口外与已完成项不出现
        assertFalse(projection.items.any { it.stableKey == "td:d7-far" || it.stableKey == "ev:d9-ev" || it.stableKey == "ev:past-ev" })
    }

    @Test
    fun `fusion computes nextTimedEventEnd and nextTodoOverdueInstant from full dataset beyond day 6`() {
        val farEventEnd = Instant.ofEpochMilli(ms(today.plusDays(12), 18))
        val farTodoDue = ms(today.plusDays(10), 9)
        val projection = WidgetFusionProjector.project(
            events = listOf(event("far-ev", dayOffsetDays = 12, timedEnd = farEventEnd)),
            todos = listOf(todo("far-td", effectiveDueEpochMs = farTodoDue)),
            now = now,
            zone = zone,
        )

        assertTrue(projection.items.isEmpty())
        assertEquals(0, projection.overdueCount)
        assertEquals(farEventEnd, projection.nextTimedEventEnd)
        assertEquals(Instant.ofEpochMilli(farTodoDue), projection.nextTodoOverdueInstant)
    }

    @Test
    fun `cross-section children stay strictly inside their own due section while keeping depth`() {
        val todos = listOf(
            todo("parent-upcoming", uid = "u-p", summary = "未来父任务", dueIsAllDay = true, dueDate = today.plusDays(3)),
            todo("child-overdue", uid = "u-od", parentUid = "u-p", summary = "逾期子任务", effectiveDueEpochMs = ms(today, 8)),
            todo("child-undated", uid = "u-un", parentUid = "u-p", summary = "无日期子任务"),
            todo("root-today", uid = "u-td", summary = "今日根任务", dueIsAllDay = true, dueDate = today),
        )
        val projection = WidgetTodoProjector.project(todos, now, zone)
        assertEquals(
            listOf("child-overdue", "root-today", "parent-upcoming", "child-undated"),
            projection.rows.map { it.todoId },
        )
        val byId = projection.rows.associateBy { it.todoId }
        assertEquals(WidgetTodoSection.OVERDUE, byId.getValue("child-overdue").section)
        assertEquals(1, byId.getValue("child-overdue").depth)
        assertEquals(WidgetTodoSection.UNDATED, byId.getValue("child-undated").section)
        assertEquals(1, byId.getValue("child-undated").depth)
    }
}
