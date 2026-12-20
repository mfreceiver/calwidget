package cn.vectory.calwidget.ui.todos

import cn.vectory.calwidget.core.model.Calendar
import cn.vectory.calwidget.core.storage.ResourceSyncStatus
import cn.vectory.calwidget.core.storage.TodoRecord
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId

class TodoUiModelsTest {

    private val zone: ZoneId = ZoneId.of("Asia/Shanghai")
    private val today: LocalDate = LocalDate.of(2026, 12, 20)
    private val nowMs: Long = LocalDateTime.of(2026, 12, 20, 14, 0).atZone(zone).toInstant().toEpochMilli()

    private fun ms(date: LocalDate, hour: Int, minute: Int = 0): Long =
        LocalDateTime.of(date.year, date.monthValue, date.dayOfMonth, hour, minute)
            .atZone(zone)
            .toInstant()
            .toEpochMilli()

    private fun calendar(
        id: String = "cal-todo",
        isVisible: Boolean = true,
        todosEnabled: Boolean = true,
        isLocalReadonly: Boolean = false,
    ): Calendar = Calendar(
        id = id,
        accountId = "acc-1",
        remoteUrl = "https://example.com/$id/",
        displayName = "清单 $id",
        remoteColor = "#3B82F6",
        localColor = null,
        isVisible = isVisible,
        isLocalReadonly = isLocalReadonly,
        remoteReadonly = false,
        supportsSyncToken = true,
        ctag = null,
        syncToken = null,
        sortOrder = 0,
        updatedAtMs = nowMs,
        declaredComponents = Calendar.DeclaredComponents.VTODO,
        eventsEnabled = false,
        todosEnabled = todosEnabled,
        eventsInitialized = false,
        todosInitialized = true,
    )

    private fun todo(
        id: String,
        uid: String? = "uid-$id",
        calendarId: String = "cal-todo",
        summary: String = "任务 $id",
        status: String = "NEEDS-ACTION",
        priority: Int = 0,
        dueIsAllDay: Boolean = false,
        dueDate: String? = null,
        effectiveDueEpochMs: Long? = null,
        parentUid: String? = null,
        completedAtMs: Long? = null,
        createdAtMs: Long = 1_000L,
        deletedAtMs: Long? = null,
        syncStatus: ResourceSyncStatus = ResourceSyncStatus.CLEAN,
    ): TodoRecord = TodoRecord(
        id = id,
        calendarId = calendarId,
        uid = uid,
        remoteHref = "/$calendarId/$id.ics",
        etag = "\"e-$id\"",
        version = 1,
        icalendarData = "",
        summary = summary,
        description = null,
        status = status,
        percentComplete = if (status == "COMPLETED") 100 else null,
        priority = priority,
        dtstartIsAllDay = false,
        dtstartEpochMs = null,
        dtstartDate = null,
        durationSpec = null,
        dueIsAllDay = dueIsAllDay,
        dueEpochMs = effectiveDueEpochMs,
        dueDate = dueDate,
        effectiveDueEpochMs = effectiveDueEpochMs,
        timezoneId = null,
        isFloating = false,
        completedAtMs = completedAtMs,
        parentUid = parentUid,
        rrule = null,
        reminderMinutes = null,
        quarantineReason = null,
        syncStatus = syncStatus,
        conflictRemoteIcs = null,
        conflictRemoteEtag = null,
        conflictRemoteHref = null,
        conflictRemoteDeleted = false,
        lastError = null,
        deletedAtMs = deletedAtMs,
        createdAtMs = createdAtMs,
        updatedAtMs = createdAtMs,
    )

    @Test
    fun groupingOrder_isStrict_overdueTodayUpcomingUndated() {
        val cal = calendar()
        val items = listOf(
            todo("undated"),
            todo("upcoming-timed", effectiveDueEpochMs = ms(today.plusDays(2), 10)),
            todo("upcoming-allday", dueIsAllDay = true, dueDate = today.plusDays(1).toString(), effectiveDueEpochMs = ms(today.plusDays(1), 0)),
            todo("today-later", effectiveDueEpochMs = ms(today, 18)),
            todo("today-allday", dueIsAllDay = true, dueDate = today.toString(), effectiveDueEpochMs = ms(today, 0)),
            todo("overdue-earlier-today", effectiveDueEpochMs = ms(today, 9)),
            todo("overdue-yesterday-allday", dueIsAllDay = true, dueDate = today.minusDays(1).toString(), effectiveDueEpochMs = ms(today.minusDays(1), 0)),
        )

        val projection = buildTodoListProjection(items, listOf(cal), nowMs = nowMs, zone = zone)

        assertEquals(
            listOf(TodoDueGroup.OVERDUE, TodoDueGroup.TODAY, TodoDueGroup.UPCOMING, TodoDueGroup.UNDATED),
            projection.sections.map { it.group },
        )
        assertEquals(
            listOf("overdue-yesterday-allday", "overdue-earlier-today"),
            projection.sections[0].items.map { it.todo.id },
        )
        assertEquals(
            listOf("today-allday", "today-later"),
            projection.sections[1].items.map { it.todo.id },
        )
        assertEquals(
            listOf("upcoming-allday", "upcoming-timed"),
            projection.sections[2].items.map { it.todo.id },
        )
        assertEquals(listOf("undated"), projection.sections[3].items.map { it.todo.id })
        assertEquals(2, projection.overdueCount)
        assertEquals(7, projection.totalActiveCount)
    }

    @Test
    fun prioritySorting_followsRfc5545_highBeforeMediumBeforeLowBeforeNone() {
        val cal = calendar()
        val due = ms(today, 18)
        val items = listOf(
            todo("none", priority = 0, effectiveDueEpochMs = due, createdAtMs = 100L),
            todo("low-9", priority = 9, effectiveDueEpochMs = due, createdAtMs = 100L),
            todo("medium-5", priority = 5, effectiveDueEpochMs = due, createdAtMs = 100L),
            todo("high-2", priority = 2, effectiveDueEpochMs = due, createdAtMs = 100L),
            todo("high-1-later", priority = 1, effectiveDueEpochMs = due, createdAtMs = 200L),
            todo("high-1-earlier", priority = 1, effectiveDueEpochMs = due, createdAtMs = 50L),
        )

        val projection = buildTodoListProjection(items, listOf(cal), nowMs = nowMs, zone = zone)

        assertEquals(
            listOf("high-1-earlier", "high-1-later", "high-2", "medium-5", "low-9", "none"),
            projection.sections.single().items.map { it.todo.id },
        )
    }

    @Test
    fun filtersHiddenDisabledAndDeletedTodos() {
        val visibleCal = calendar(id = "visible", isVisible = true, todosEnabled = true)
        val hiddenCal = calendar(id = "hidden", isVisible = false, todosEnabled = true)
        val eventsOnlyCal = calendar(id = "events", isVisible = true, todosEnabled = false)

        val items = listOf(
            todo("ok", calendarId = "visible"),
            todo("from-hidden", calendarId = "hidden"),
            todo("from-events-only", calendarId = "events"),
            todo("deleted-ts", calendarId = "visible", deletedAtMs = nowMs),
            todo("deleted-status", calendarId = "visible", syncStatus = ResourceSyncStatus.DELETED_LOCAL),
        )

        val projection = buildTodoListProjection(
            items,
            listOf(visibleCal, hiddenCal, eventsOnlyCal),
            nowMs = nowMs,
            zone = zone,
        )

        assertEquals(listOf("ok"), projection.sections.single().items.map { it.todo.id })
        assertTrue(projection.completed.isEmpty())
    }

    @Test
    fun completedAndCancelled_foldIntoCompletedSection() {
        val cal = calendar()
        val items = listOf(
            todo("active", status = "NEEDS-ACTION"),
            todo("done-old", status = "COMPLETED", completedAtMs = 1_000L),
            todo("done-new", status = "COMPLETED", completedAtMs = 5_000L),
            todo("cancelled", status = "CANCELLED", completedAtMs = 3_000L),
        )

        val projection = buildTodoListProjection(items, listOf(cal), nowMs = nowMs, zone = zone)

        assertEquals(listOf("active"), projection.sections.single().items.map { it.todo.id })
        assertEquals(listOf("done-new", "cancelled", "done-old"), projection.completed.map { it.todo.id })
    }

    @Test
    fun orphanTodos_andChildrenOfCompletedParent_degradeToRootLevel() {
        val cal = calendar()
        val items = listOf(
            todo("missing-parent-child", parentUid = "non-existent"),
            todo("completed-parent", uid = "p-done", status = "COMPLETED", completedAtMs = 100L),
            todo("child-of-completed", parentUid = "p-done"),
        )

        val projection = buildTodoListProjection(items, listOf(cal), nowMs = nowMs, zone = zone)
        val activeItems = projection.sections.single().items

        assertEquals(2, activeItems.size)
        assertTrue(activeItems.all { it.depth == 0 && it.indentLevel == 0 && it.isOrphan })
        assertEquals(listOf("completed-parent"), projection.completed.map { it.todo.id })
    }

    @Test
    fun deepSubtasks_clampIndentAt3AndShowDepthBadge() {
        val cal = calendar()
        val items = listOf(
            todo("n0", uid = "u0", createdAtMs = 1),
            todo("n1", uid = "u1", parentUid = "u0", createdAtMs = 2),
            todo("n2", uid = "u2", parentUid = "u1", createdAtMs = 3),
            todo("n3", uid = "u3", parentUid = "u2", createdAtMs = 4),
            todo("n4", uid = "u4", parentUid = "u3", createdAtMs = 5),
            todo("n5", uid = "u5", parentUid = "u4", createdAtMs = 6),
        )

        val projection = buildTodoListProjection(items, listOf(cal), nowMs = nowMs, zone = zone)
        val flat = projection.sections.single().items

        assertEquals(listOf("n0", "n1", "n2", "n3", "n4", "n5"), flat.map { it.todo.id })
        assertEquals(listOf(0, 1, 2, 3, 4, 5), flat.map { it.depth })
        assertEquals(listOf(0, 1, 2, 3, 3, 3), flat.map { it.indentLevel })
        assertNull(flat[0].depthBadge)
        assertNull(flat[1].depthBadge)
        assertNull(flat[2].depthBadge)
        assertNull(flat[3].depthBadge)
        assertEquals("层级 4", flat[4].depthBadge)
        assertEquals("层级 5", flat[5].depthBadge)
        assertEquals(5, flat[0].totalDescendantCount)
    }

    @Test
    fun collapsingParent_hidesDescendantsAndKeepsCount() {
        val cal = calendar()
        val items = listOf(
            todo("root", uid = "u-root", createdAtMs = 1),
            todo("child-a", uid = "u-a", parentUid = "u-root", createdAtMs = 2),
            todo("grandchild", uid = "u-gc", parentUid = "u-a", createdAtMs = 3),
            todo("sibling", uid = "u-sib", createdAtMs = 4),
        )

        val projection = buildTodoListProjection(
            todos = items,
            calendars = listOf(cal),
            collapsedIds = setOf("root"),
            nowMs = nowMs,
            zone = zone,
        )
        val flat = projection.sections.single().items

        assertEquals(listOf("root", "sibling"), flat.map { it.todo.id })
        assertTrue(flat[0].isCollapsed)
        assertTrue(flat[0].hasChildren)
        assertEquals(2, flat[0].totalDescendantCount)
        assertFalse(flat[1].isCollapsed)
        assertEquals(4, projection.totalActiveCount)
    }

    @Test
    fun cycleInParentLinks_degradesSafelyWithoutLosingItems() {
        val cal = calendar()
        val items = listOf(
            todo("a", uid = "ua", parentUid = "ub"),
            todo("b", uid = "ub", parentUid = "ua"),
        )

        val projection = buildTodoListProjection(items, listOf(cal), nowMs = nowMs, zone = zone)
        val flat = projection.sections.single().items

        assertEquals(2, flat.size)
        assertTrue(flat.all { it.depth == 0 })
    }

    @Test
    fun reminderFormatting_handlesNoDueAllDayAndTimed() {
        assertEquals("无截止日期（不触发到期提醒）", formatTodoReminderSummary(15, hasDue = false, isAllDay = false))
        assertEquals("不提醒", formatTodoReminderSummary(null, hasDue = true, isAllDay = false))
        assertEquals("准时提醒", formatTodoReminderSummary(0, hasDue = true, isAllDay = false))
        assertEquals("提前 10 分钟", formatTodoReminderSummary(10, hasDue = true, isAllDay = false))
        assertEquals("提前 1 小时", formatTodoReminderSummary(60, hasDue = true, isAllDay = false))
        assertEquals("提前 1 天", formatTodoReminderSummary(1440, hasDue = true, isAllDay = false))
        assertEquals("当天 09:00", formatTodoReminderSummary(-540, hasDue = true, isAllDay = true))
        assertEquals("前一天 21:00", formatTodoReminderSummary(180, hasDue = true, isAllDay = true))
    }

    @Test
    fun editWithoutTouchingDueOrPriority_preservesDstGapFloatingSecondsAndRfcPriority4() {
        val nyZone = java.time.ZoneId.of("America/New_York")
        val editor = cn.vectory.calwidget.core.ical.VTodoEditor()
        // 2026-03-08 02:30:45 落在 America/New_York 春季夏令时跳变缺口内
        val rawDstGapWithSeconds = buildString {
            append("BEGIN:VCALENDAR\r\nVERSION:2.0\r\nPRODID:-//CalWidget//Test//CN\r\n")
            append("BEGIN:VTODO\r\nUID:u-dst-gap\r\nSUMMARY:原标题\r\n")
            append("DUE:20260308T023045\r\nPRIORITY:4\r\nSTATUS:NEEDS-ACTION\r\n")
            append("END:VTODO\r\nEND:VCALENDAR\r\n")
        }
        val state = TodoEditorUiState(
            loading = false,
            initialized = true,
            todoId = "t-dst",
            todoUid = "u-dst-gap",
            originalCalendarId = "cal-1",
            originalStatus = "NEEDS-ACTION",
            originalPriorityRaw = 4,
            priorityModified = false,
            dueModified = false,
            preserveOriginalAlarms = true,
            title = "新标题",
            description = "仅改描述",
            calendarId = "cal-1",
            dueMode = TodoDueMode.DATE_TIME,
            dueDate = java.time.LocalDate.of(2026, 3, 8),
            dueTime = java.time.LocalTime.of(3, 30), // 即使 UI 加载时因系统时区发生了显示偏移
            priority = TodoPriorityLevel.HIGH,
            zone = nyZone,
        )
        // 走生产 buildTodoSaveDraft -> VTodoEditor.update 完整路径
        val draft = buildTodoSaveDraft(state, trimmedTitle = "新标题", rruleText = null)
        assertTrue("未改截止时必须设置 preserveOriginalTemporal", draft.preserveOriginalTemporal)
        assertEquals("未改优先级时必须保留 RFC 4", 4, draft.priority)
        val updated = editor.update(
            ics = rawDstGapWithSeconds,
            uid = "u-dst-gap",
            draft = draft,
            now = java.time.Instant.ofEpochMilli(nowMs),
            systemZone = nyZone,
        )
        assertTrue("DST 缺口内浮动 DUE 必须逐字保留 02:30:45，实际：$updated", updated.contains("DUE:20260308T023045\r\n"))
        assertTrue("应保留 RFC PRIORITY:4，实际：$updated", updated.contains("PRIORITY:4\r\n"))
        assertTrue("应更新标题", updated.contains("SUMMARY:新标题\r\n"))
    }
}
