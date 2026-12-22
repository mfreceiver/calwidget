package cn.vectory.calwidget.ui.todos

import cn.vectory.calwidget.core.model.Calendar
import cn.vectory.calwidget.core.model.TodoSortMode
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
        remoteReadonly: Boolean = false,
        remoteMissing: Boolean = false,
    ): Calendar = Calendar(
        id = id,
        accountId = "acc-1",
        remoteUrl = "https://example.com/$id/",
        displayName = "清单 $id",
        remoteColor = "#3B82F6",
        localColor = null,
        isVisible = isVisible,
        isLocalReadonly = isLocalReadonly,
        remoteReadonly = remoteReadonly,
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
        remoteMissing = remoteMissing,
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
    fun checklistChangesMatchFullProjectionAtScale() {
        val calendars = listOf(calendar())
        for (count in listOf(100, 1_000, 5_000)) {
            val rows = MutableList(count) { i -> todo("$i", priority = i % 10, createdAtMs = i.toLong()) }
            var projection = buildTodoListProjection(rows, calendars, nowMs = nowMs, zone = zone)
            var body = (1..100).joinToString("\n") { "- [ ] 项目$it" }
            repeat(10) { i ->
                body = cn.vectory.calwidget.core.domain.TodoChecklist.toggle(body, i)
                val updated = rows[count / 2].copy(description = body)
                rows[count / 2] = updated
                projection = projection.replaceTodo(updated)
            }
            assertEquals(buildTodoListProjection(rows, calendars, nowMs = nowMs, zone = zone), projection)
        }
    }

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
    fun comparatorDueMode_ordersByDuePriorityCreatedAndIdWithoutSubtraction() {
        val due = ms(today, 10)
        val later = ms(today, 12)
        val extremeEarly = Long.MIN_VALUE
        val extremeLate = Long.MAX_VALUE
        val items = listOf(
            todo("undated-high", priority = 1, effectiveDueEpochMs = null, createdAtMs = 1L),
            todo("due-created-late", priority = 1, effectiveDueEpochMs = due, createdAtMs = 20L),
            todo("due-created-early-id-b", priority = 1, effectiveDueEpochMs = due, createdAtMs = 10L),
            todo("due-created-early-id-a", priority = 1, effectiveDueEpochMs = due, createdAtMs = 10L),
            todo("due-low", priority = 9, effectiveDueEpochMs = due, createdAtMs = 1L),
            todo("due-later-high", priority = 1, effectiveDueEpochMs = later, createdAtMs = 1L),
            todo("due-invalid-high", priority = 99, effectiveDueEpochMs = due, createdAtMs = 1L),
            todo("due-zero-high", priority = 0, effectiveDueEpochMs = due, createdAtMs = 2L),
            todo("extreme-early", priority = 0, effectiveDueEpochMs = extremeEarly, createdAtMs = 99L),
            todo("extreme-late", priority = 0, effectiveDueEpochMs = extremeLate, createdAtMs = 1L),
        )
        val ordered = items.sortedWith(todoRecordComparator(TodoSortMode.DUE)).map { it.id }
        assertEquals(
            listOf(
                "extreme-early",
                "due-created-early-id-a",
                "due-created-early-id-b",
                "due-created-late",
                "due-low",
                "due-invalid-high",
                "due-zero-high",
                "due-later-high",
                "extreme-late",
                "undated-high",
            ),
            ordered,
        )

        // 排序键语义：1..9 升序，0 与非法值都映射 10
        assertEquals(1, rfcPrioritySortKey(1))
        assertEquals(9, rfcPrioritySortKey(9))
        assertEquals(10, rfcPrioritySortKey(0))
        assertEquals(10, rfcPrioritySortKey(-7))
        assertEquals(10, rfcPrioritySortKey(10))
        assertEquals(10, rfcPrioritySortKey(Int.MAX_VALUE))
        assertEquals(10, rfcPrioritySortKey(Int.MIN_VALUE))
    }

    @Test
    fun comparatorPriorityMode_ordersByRfcPriorityThenDueThenCreatedThenId() {
        val early = ms(today, 8)
        val later = ms(today, 12)
        val items = listOf(
            todo("p9-early", priority = 9, effectiveDueEpochMs = early, createdAtMs = 1L),
            todo("p1-undated", priority = 1, effectiveDueEpochMs = null, createdAtMs = 1L),
            todo("p1-created-late", priority = 2, effectiveDueEpochMs = early, createdAtMs = 30L),
            todo("p1-later", priority = 1, effectiveDueEpochMs = later, createdAtMs = 1L),
            todo("p1-early-id-z", priority = 4, effectiveDueEpochMs = early, createdAtMs = 10L),
            todo("p1-early-id-a", priority = 3, effectiveDueEpochMs = early, createdAtMs = 10L),
            todo("p5-later", priority = 5, effectiveDueEpochMs = later, createdAtMs = 1L),
            todo("p0-early", priority = 0, effectiveDueEpochMs = early, createdAtMs = 1L),
            todo("p6-early", priority = 6, effectiveDueEpochMs = early, createdAtMs = 1L),
            todo("p-invalid-early", priority = 11, effectiveDueEpochMs = early, createdAtMs = 0L),
            todo("p5-early", priority = 5, effectiveDueEpochMs = early, createdAtMs = 2L),
        )
        val ordered = items.sortedWith(todoRecordComparator(TodoSortMode.PRIORITY)).map { it.id }
        // RFC 优先级先于截止：1/2/3/4 高，5 中，6..9 低，0 与非法值 10 最后；同级内无截止最后
        assertEquals(
            listOf(
                "p1-later",
                "p1-undated",
                "p1-created-late", // priority=2
                "p1-early-id-a", // priority=3, 同截止同创建按 ID
                "p1-early-id-z", // priority=4
                "p5-early",
                "p5-later",
                "p6-early",
                "p9-early",
                "p-invalid-early", // priority=11 -> 10, created=0
                "p0-early", // priority=0 -> 10, created=1
            ),
            ordered,
        )
    }

    @Test
    fun comparatorPriorityMode_usesRfcValueWithinLabelsAndTiesByDue() {
        val early = ms(today, 8)
        val later = ms(today, 12)
        // RFC 2 与 1 同属「高」UI 档但排序按原始 RFC 数值；RFC 6 与 9 同属「低」同理
        val items = listOf(
            todo("rfc4-early", priority = 4, effectiveDueEpochMs = early, createdAtMs = 1L),
            todo("rfc1-undated", priority = 1, effectiveDueEpochMs = null, createdAtMs = 1L),
            todo("rfc1-later", priority = 1, effectiveDueEpochMs = later, createdAtMs = 1L),
            todo("rfc1-early", priority = 1, effectiveDueEpochMs = early, createdAtMs = 50L),
            todo("rfc2-early", priority = 2, effectiveDueEpochMs = early, createdAtMs = 1L),
            todo("rfc5-early", priority = 5, effectiveDueEpochMs = early, createdAtMs = 1L),
            todo("rfc6-early", priority = 6, effectiveDueEpochMs = early, createdAtMs = 1L),
            todo("rfc9-early", priority = 9, effectiveDueEpochMs = early, createdAtMs = 1L),
            todo("rfc0-early", priority = 0, effectiveDueEpochMs = early, createdAtMs = 1L),
            todo("rfc10-early", priority = 10, effectiveDueEpochMs = early, createdAtMs = 1L),
            todo("rfc-neg-early", priority = -1, effectiveDueEpochMs = early, createdAtMs = 1L),
        )
        assertEquals(
            listOf(
                "rfc1-early", "rfc1-later", "rfc1-undated", "rfc2-early", "rfc4-early",
                "rfc5-early", "rfc6-early", "rfc9-early",
                "rfc-neg-early", "rfc0-early", "rfc10-early",
            ),
            items.sortedWith(todoRecordComparator(TodoSortMode.PRIORITY)).map { it.id },
        )
    }

    @Test
    fun projectionHonorsSortModeForRootsAndSiblings() {
        val cal = calendar()
        val dueEarly = ms(today, 9)
        val dueLater = ms(today, 11)
        val items = listOf(
            todo("root-low-early", uid = "u1", priority = 9, effectiveDueEpochMs = dueEarly, createdAtMs = 1L),
            todo("root-high-later", uid = "u2", priority = 1, effectiveDueEpochMs = dueLater, createdAtMs = 9L),
            todo("child-low-early", uid = "u3", parentUid = "u2", priority = 9, effectiveDueEpochMs = dueEarly, createdAtMs = 2L),
            todo("child-high-later", uid = "u4", parentUid = "u2", priority = 2, effectiveDueEpochMs = dueLater, createdAtMs = 1L),
        )
        assertEquals(
            listOf("root-high-later", "child-high-later", "child-low-early", "root-low-early"),
            buildTodoListProjection(items, listOf(cal), nowMs = nowMs, zone = zone, sort = TodoSortMode.PRIORITY)
                .sections.flatMap { it.items }.map { it.todo.id },
        )
        assertEquals(
            listOf("root-low-early", "root-high-later", "child-low-early", "child-high-later"),
            buildTodoListProjection(items, listOf(cal), nowMs = nowMs, zone = zone, sort = TodoSortMode.DUE)
                .sections.flatMap { it.items }.map { it.todo.id },
        )
    }

    @Test
    fun dueGroupBoundaries_exactDueNowIsOverdue_andAllDayUsesLocalMidnight() {
        // 精确截止正好等于 now 即逾期
        assertEquals(TodoDueGroup.OVERDUE, classifyTodoDueGroup(todo("eq", effectiveDueEpochMs = nowMs), nowMs, zone))
        assertEquals(TodoDueGroup.TODAY, classifyTodoDueGroup(todo("plus1ms", effectiveDueEpochMs = nowMs + 1), nowMs, zone))
        assertEquals(
            TodoDueGroup.TODAY,
            classifyTodoDueGroup(todo("later-today", effectiveDueEpochMs = ms(today, 23, 59)), nowMs, zone),
        )
        assertEquals(
            TodoDueGroup.UPCOMING,
            classifyTodoDueGroup(todo("tomorrow", effectiveDueEpochMs = ms(today.plusDays(1), 0)), nowMs, zone),
        )
        // 全天按本地日期（与 effectiveDueEpochMs 的 UTC 偏移无关）
        assertEquals(
            TodoDueGroup.OVERDUE,
            classifyTodoDueGroup(
                todo("all-day-yesterday", dueIsAllDay = true, dueDate = today.minusDays(1).toString(), effectiveDueEpochMs = nowMs + 86_400_000),
                nowMs, zone,
            ),
        )
        assertEquals(
            TodoDueGroup.TODAY,
            classifyTodoDueGroup(
                todo("all-day-today", dueIsAllDay = true, dueDate = today.toString(), effectiveDueEpochMs = 0L),
                nowMs, zone,
            ),
        )
        assertEquals(
            TodoDueGroup.UPCOMING,
            classifyTodoDueGroup(
                todo("all-day-tomorrow", dueIsAllDay = true, dueDate = today.plusDays(1).toString(), effectiveDueEpochMs = 0L),
                nowMs, zone,
            ),
        )
        // 无截止/仅 DTSTART/全天损坏日期且无 epoch → 无截止
        assertEquals(TodoDueGroup.UNDATED, classifyTodoDueGroup(todo("none"), nowMs, zone))
        assertEquals(
            TodoDueGroup.UNDATED,
            classifyTodoDueGroup(todo("bad-allday", dueIsAllDay = true, dueDate = "bad"), nowMs, zone),
        )
        // 全天日期损坏但有 effectiveDueEpochMs 时用 epoch 本地日期回退
        assertEquals(
            TodoDueGroup.TODAY,
            classifyTodoDueGroup(
                todo("bad-allday-fallback", dueIsAllDay = true, dueDate = "bad", effectiveDueEpochMs = ms(today, 6)),
                nowMs, zone,
            ),
        )
    }

    @Test
    fun filtersRemoteMissing_butKeepsReadonlyAndLegacyCollections() {
        val normal = calendar(id = "normal", isVisible = true, todosEnabled = true)
        val missing = calendar(id = "missing", isVisible = true, todosEnabled = true, remoteMissing = true)
        val readonly = calendar(id = "readonly", isVisible = true, todosEnabled = true, isLocalReadonly = true)
        val remoteReadonly = calendar(id = "remote-ro", isVisible = true, todosEnabled = true, remoteReadonly = true)
        val legacy = Calendar(
            id = "legacy", accountId = "acc-1", remoteUrl = "https://example.com/legacy/", displayName = "旧清单",
            remoteColor = null, localColor = null, isVisible = true, isLocalReadonly = false, remoteReadonly = false,
            supportsSyncToken = false, ctag = null, syncToken = null, sortOrder = 0, updatedAtMs = nowMs,
            declaredComponents = Calendar.DeclaredComponents.UNKNOWN, eventsEnabled = false, todosEnabled = true,
            todoCompat = cn.vectory.calwidget.core.model.TodoCompat.LEGACY, remoteMissing = false,
        )
        val items = listOf(
            todo("ok", calendarId = "normal"),
            todo("missing-todo", calendarId = "missing"),
            todo("readonly-todo", calendarId = "readonly"),
            todo("remote-ro-todo", calendarId = "remote-ro"),
            todo("legacy-todo", calendarId = "legacy"),
        )
        val all = buildTodoListProjection(
            items, listOf(normal, missing, readonly, remoteReadonly, legacy), nowMs = nowMs, zone = zone,
        )
        assertEquals(
            setOf("ok", "readonly-todo", "remote-ro-todo", "legacy-todo"),
            all.sections.flatMap { it.items }.map { it.todo.id }.toSet(),
        )
        val missingOnly = buildTodoListProjection(items, listOf(missing), nowMs = nowMs, zone = zone)
        assertTrue(missingOnly.sections.isEmpty())
        assertEquals(0, missingOnly.totalActiveCount)
    }

    @Test
    fun sortComparator_doesNotUseSubtractionOverflow() {
        val early = todo("a", effectiveDueEpochMs = Long.MIN_VALUE, createdAtMs = Long.MIN_VALUE)
        val late = todo("b", effectiveDueEpochMs = Long.MAX_VALUE, createdAtMs = Long.MAX_VALUE)
        assertTrue(todoRecordComparator(TodoSortMode.DUE).compare(early, late) < 0)
        assertTrue(todoRecordComparator(TodoSortMode.DUE).compare(late, early) > 0)
        assertTrue(todoRecordComparator(TodoSortMode.PRIORITY).compare(early, late) < 0)
        assertTrue(todoRecordComparator(TodoSortMode.PRIORITY).compare(late, early) > 0)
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
