package cn.vectory.calwidget.widget

import cn.vectory.calwidget.ui.quickcreate.*

import cn.vectory.calwidget.core.ical.VTodoReminder
import cn.vectory.calwidget.core.model.Account
import cn.vectory.calwidget.core.model.AppSettings
import cn.vectory.calwidget.core.model.Calendar
import cn.vectory.calwidget.core.model.TodoDefaultDue
import cn.vectory.calwidget.core.model.TodoDefaultPriority
import cn.vectory.calwidget.core.model.TodoDefaultReminder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime

class WidgetSuiteTest {

    @Test
    fun widgetRefreshSharesInputsOnlyWithinOneRound() {
        var reads = 0
        val round = WidgetTodoLoader.Round()
        repeat(5) {
            round.todos { reads++; emptyList<cn.vectory.calwidget.core.domain.WidgetTodoInput>() to false }
        }
        assertEquals(1, reads)
        WidgetTodoLoader.Round().todos { reads++; emptyList<cn.vectory.calwidget.core.domain.WidgetTodoInput>() to false }
        assertEquals(2, reads)
    }

    @Test
    fun checklistProgressPrecedesLongWidgetTitle() {
        val title = "很长的待办标题".repeat(20)
        assertEquals("1/2  $title", widgetTodoTitle(title, "- [x] 完成\n- [ ] 未完成"))
        assertEquals(title, widgetTodoTitle(title, "普通正文"))
    }

    @Test
    fun stableRowIds_isDeterministicAndResolvesCollisions() {
        val ids = StableRowIds()
        val keys = listOf("hdr:overdue", "ev:123", "td:123", "td:456")
        ids.ensure(keys)
        val firstPass = keys.map { ids.idFor(it) }
        // 再次查询顺序颠倒仍返回完全相同的稳定 ID
        val secondPass = keys.reversed().map { ids.idFor(it) }.reversed()
        assertEquals(firstPass, secondPass)
        assertEquals(keys.size, firstPass.toSet().size)
        assertTrue(firstPass.all { it >= 0L })

        // 强制哈希碰撞：三个键都哈希到同一槽位，仍必须分配互不相同的非负 ID
        val colliding = StableRowIds(hash = { 42L })
        val c1 = colliding.idFor("ev:same")
        val c2 = colliding.idFor("td:same")
        val c3 = colliding.idFor("hdr:same")
        assertEquals(3, setOf(c1, c2, c3).size)
        assertTrue(listOf(c1, c2, c3).all { it >= 0L })
        assertEquals(c1, colliding.idFor("ev:same"))
        assertEquals(c2, colliding.idFor("td:same"))

        colliding.clear()
        // 清空后重新从首槽位分配
        assertEquals(42L, colliding.idFor("td:same"))
    }

    @Test
    fun stableRowIds_isolatesEventTodoAndHeaderNamespaces() {
        val ids = StableRowIds()
        val evId = ids.idFor("ev:abc-1")
        val tdId = ids.idFor("td:abc-1")
        val hdrId = ids.idFor("hdr:abc-1")
        assertNotEquals(evId, tdId)
        assertNotEquals(evId, hdrId)
        assertNotEquals(tdId, hdrId)
    }

    @Test
    fun widgetAddRequestCode_isDistinctPerWidgetIdAndMode() {
        val modes = listOf("event", "todo", "switchable")
        val widgetIds = listOf(1, 2, 10, 101, 202)
        val codes = mutableSetOf<Int>()
        val uris = mutableSetOf<String>()

        for (id in widgetIds) {
            for (mode in modes) {
                val code = widgetAddRequestCode(id, mode)
                assertTrue("requestCode 应为正整数: $code", code > 0)
                // 确定性
                assertEquals(code, widgetAddRequestCode(id, mode))
                codes += code
                uris += widgetAddDataString(id, mode)
            }
        }
        val expectedCount = widgetIds.size * modes.size
        assertEquals(expectedCount, codes.size)
        assertEquals(expectedCount, uris.size)
    }

    @Test
    fun computeNextRerenderInstant_picksEarliestValidCandidate() {
        val zone = ZoneId.of("Asia/Shanghai")
        val now = LocalDate.of(2026, 4, 10).atTime(10, 0).atZone(zone).toInstant()
        val midnight = LocalDate.of(2026, 4, 11).atStartOfDay(zone).toInstant()
        val eventEndSoon = LocalDate.of(2026, 4, 10).atTime(11, 30).atZone(zone).toInstant()
        val todoOverdueSooner = LocalDate.of(2026, 4, 10).atTime(10, 45).atZone(zone).toInstant()
        val tomorrowNoon = LocalDate.of(2026, 4, 11).atTime(12, 0).atZone(zone).toInstant()
        val pastInstant = LocalDate.of(2026, 4, 10).atTime(9, 0).atZone(zone).toInstant()

        // 日程结束最早
        assertEquals(eventEndSoon, computeNextRerenderInstant(now, zone, eventEndSoon, tomorrowNoon))
        // 仅待办挂件（无日程）时，待办跨入逾期时刻最早
        assertEquals(todoOverdueSooner, computeNextRerenderInstant(now, zone, null, todoOverdueSooner))
        // 二者皆有且待办更早
        assertEquals(todoOverdueSooner, computeNextRerenderInstant(now, zone, eventEndSoon, todoOverdueSooner))
        // 都在次日午夜之后 → 取午夜
        assertEquals(midnight, computeNextRerenderInstant(now, zone, tomorrowNoon, tomorrowNoon.plusSeconds(60)))
        // 均为空 → 取午夜
        assertEquals(midnight, computeNextRerenderInstant(now, zone, null, null))
        // 忽略已经过去或等于 now 的时刻
        assertEquals(midnight, computeNextRerenderInstant(now, zone, pastInstant, now))
    }

    @Test
    fun switchableQuickCreateDraft_sharesTitleAndIsolatesModeDrafts() {
        val customDate = LocalDate.of(2026, 5, 20)
        var draft = SwitchableQuickCreateDraft(
            activeMode = QuickCreateMode.EVENT,
            isSwitchable = true,
            sharedTitle = "季度复盘",
            eventCalendarId = "cal-work",
        )
        draft = draft.updateTodoDraft {
            it.copy(
                duePreset = TodoDuePreset.CUSTOM,
                customDate = customDate,
                priority = TodoQuickPriority.HIGH,
                calendarId = "cal-tasks",
            )
        }

        // 日程 → 待办：携带编辑中的最新标题
        draft = draft.switchTo(QuickCreateMode.TODO, currentModeTitle = "季度复盘与行动项")
        assertEquals(QuickCreateMode.TODO, draft.activeMode)
        assertEquals("季度复盘与行动项", draft.sharedTitle)
        assertEquals("cal-work", draft.eventCalendarId)
        assertEquals("cal-tasks", draft.todoDraft.calendarId)
        assertEquals(TodoDuePreset.CUSTOM, draft.todoDraft.duePreset)
        assertEquals(customDate, draft.todoDraft.customDate)
        assertEquals(TodoQuickPriority.HIGH, draft.todoDraft.priority)

        // 待办 → 日程：再次同步标题，同时待办草稿完整保留
        draft = draft.switchTo(QuickCreateMode.EVENT, currentModeTitle = "季度复盘与行动项（最终）")
        assertEquals(QuickCreateMode.EVENT, draft.activeMode)
        assertEquals("季度复盘与行动项（最终）", draft.sharedTitle)
        assertEquals("cal-work", draft.eventCalendarId)
        assertEquals("cal-tasks", draft.todoDraft.calendarId)
        assertEquals(TodoDuePreset.CUSTOM, draft.todoDraft.duePreset)
        assertEquals(customDate, draft.todoDraft.customDate)
        assertEquals(TodoQuickPriority.HIGH, draft.todoDraft.priority)

        // 旋转持久化往返无损
        val restored = SwitchableQuickCreateDraft.fromPersistence(draft.snapshotForPersistence())
        assertEquals(draft, restored)

        // 预设截止日期解析
        val today = LocalDate.of(2026, 4, 10)
        assertEquals(null, TodoQuickDraft(duePreset = TodoDuePreset.NONE).resolveDueDate(today))
        assertEquals(today, TodoQuickDraft(duePreset = TodoDuePreset.TODAY).resolveDueDate(today))
        assertEquals(today.plusDays(1), TodoQuickDraft(duePreset = TodoDuePreset.TOMORROW).resolveDueDate(today))
        assertEquals(customDate, TodoQuickDraft(duePreset = TodoDuePreset.CUSTOM, customDate = customDate).resolveDueDate(today))
    }

    private fun todoCalendar(
        id: String,
        visible: Boolean = true,
        todosEnabled: Boolean = true,
        readonly: Boolean = false,
        frozen: Boolean = false,
        sortOrder: Int = 0,
    ) = Calendar(
        id = id,
        accountId = Account.SINGLE_ACCOUNT_ID,
        remoteUrl = "https://example.test/$id/",
        displayName = "清单-$id",
        remoteColor = null,
        localColor = null,
        isVisible = visible,
        isLocalReadonly = readonly,
        remoteReadonly = false,
        supportsSyncToken = false,
        ctag = null,
        syncToken = null,
        sortOrder = sortOrder,
        updatedAtMs = 0L,
        eventsEnabled = true,
        todosEnabled = todosEnabled,
        declaredComponents = Calendar.DeclaredComponents.VTODO_ONLY,
        remoteMissing = frozen,
    )

    @Test
    fun todoQuickDraft_relativeDatesAnchorAcrossMidnightAndReselectUpdatesAnchor() {
        val anchor = LocalDate.of(2026, 4, 10)
        val later = LocalDate.of(2026, 4, 12)
        val draft = TodoQuickDraft(duePreset = TodoDuePreset.TODAY, anchorDate = anchor)
        assertEquals(anchor, draft.resolveDueDate(later))
        val tomorrow = TodoQuickDraft(duePreset = TodoDuePreset.TOMORROW, anchorDate = anchor)
        assertEquals(anchor.plusDays(1), tomorrow.resolveDueDate(later))

        // 跨日后重新点 TODAY/TOMORROW 更新锚定日，不沿用旧锚
        val reToday = draft.selectDue(TodoDuePreset.TODAY, date = null, today = later)
        assertEquals(later, reToday.anchorDate)
        assertEquals(later, reToday.resolveDueDate(later.plusDays(3)))
        val reTomorrow = reToday.selectDue(TodoDuePreset.TOMORROW, date = null, today = later.plusDays(1))
        assertEquals(later.plusDays(1), reTomorrow.anchorDate)
        assertEquals(later.plusDays(2), reTomorrow.resolveDueDate(later.plusDays(9)))

        // CUSTOM 使用明确选定日期，不被 today 替换；重新点 CUSTOM 无新日期保留原日期
        val customDate = LocalDate.of(2027, 1, 2)
        val custom = reTomorrow.selectDue(TodoDuePreset.CUSTOM, date = customDate, today = later)
        assertEquals(customDate, custom.resolveDueDate(later.plusDays(30)))
        assertEquals(custom, custom.selectDue(TodoDuePreset.CUSTOM, date = null, today = later.plusDays(1)))

        // NONE 清除自定义日期且截止为空，提醒为空
        val none = custom.selectDue(TodoDuePreset.NONE, date = null, today = later)
        assertNull(none.customDate)
        assertNull(none.resolveDueDate(later))
        assertTrue(none.reminders().isEmpty())
    }

    @Test
    fun todoQuickDraft_remindersFollowPresetAndCancelNeverRevives() {
        val today = LocalDate.of(2026, 4, 10)
        val base = TodoQuickDraft(
            duePreset = TodoDuePreset.TODAY,
            anchorDate = today,
            reminderPreset = TodoDefaultReminder.AT_DUE,
        )
        assertEquals(
            listOf(VTodoReminder.AllDayAt(0, LocalTime.of(9, 0))),
            base.reminders(),
        )
        assertTrue(base.copy(reminderPreset = TodoDefaultReminder.NONE).reminders().isEmpty())

        val cancelled = base.copy(reminderCancelled = true)
        assertTrue(cancelled.reminders().isEmpty())
        // 切日期/切优先级/切清单不会复活已取消提醒
        val afterChanges = cancelled
            .selectDue(TodoDuePreset.TOMORROW, null, today.plusDays(1))
            .copy(priority = TodoQuickPriority.HIGH, calendarId = "cal-1")
        assertTrue(afterChanges.reminders().isEmpty())
        // 无截止日期即使未取消也不生成提醒
        assertTrue(base.selectDue(TodoDuePreset.NONE, null, today).reminders().isEmpty())
    }

    @Test
    fun quickCreatePersistence_roundTripIncludesTodoRound3Fields() {
        val draft = SwitchableQuickCreateDraft(
            activeMode = QuickCreateMode.TODO,
            isSwitchable = true,
            sharedTitle = "买牛奶",
            eventCalendarId = "cal-events",
            todoDraft = TodoQuickDraft(
                description = "  正文\n- [ ] 第一项\n",
                duePreset = TodoDuePreset.CUSTOM,
                customDate = LocalDate.of(2026, 7, 1),
                priority = TodoQuickPriority.MEDIUM,
                calendarId = "cal-todo",
                initialized = true,
                anchorDate = LocalDate.of(2026, 6, 20),
                reminderPreset = TodoDefaultReminder.AT_DUE,
                reminderCancelled = true,
                accountGeneration = 5,
                fallbackConsumed = true,
            ),
        )
        val map = draft.snapshotForPersistence()
        assertTrue(
            listOf(
                "todoInitialized", "todoAnchorDate", "todoReminderPreset",
                "todoReminderCancelled", "todoAccountGeneration", "todoFallbackConsumed",
            ).all { it in map.keys },
        )
        assertEquals(draft, SwitchableQuickCreateDraft.fromPersistence(map))
    }

    @Test
    fun quickCreatePersistence_legacyBundleInfersInitializedAndSafeDefaults() {
        // 旧日程空快照允许首次初始化
        val legacyEvent = SwitchableQuickCreateDraft.fromPersistence(
            mapOf("activeMode" to "event", "sharedTitle" to "旧日程"),
        )
        assertEquals(QuickCreateMode.EVENT, legacyEvent.activeMode)
        assertEquals("旧日程", legacyEvent.sharedTitle)
        assertFalse(legacyEvent.todoDraft.initialized)
        assertEquals(TodoDefaultReminder.NONE, legacyEvent.todoDraft.reminderPreset)
        assertEquals(false, legacyEvent.todoDraft.reminderCancelled)
        assertNull(legacyEvent.todoDraft.accountGeneration)

        // 旧待办已输入但缺新键：视为已初始化，保留输入，提醒回落 NONE，世代缺失要求重选
        val legacyTodo = SwitchableQuickCreateDraft.fromPersistence(
            mapOf(
                "activeMode" to "todo",
                "sharedTitle" to "旧待办",
                "todoDuePreset" to "CUSTOM",
                "todoCustomDate" to "2026-05-20",
                "todoPriority" to "HIGH",
                "todoCalendarId" to "cal-old",
            ),
        )
        assertEquals(QuickCreateMode.TODO, legacyTodo.activeMode)
        assertTrue(legacyTodo.todoDraft.initialized)
        assertEquals(TodoDuePreset.CUSTOM, legacyTodo.todoDraft.duePreset)
        assertEquals(LocalDate.of(2026, 5, 20), legacyTodo.todoDraft.customDate)
        assertEquals(TodoQuickPriority.HIGH, legacyTodo.todoDraft.priority)
        assertEquals("cal-old", legacyTodo.todoDraft.calendarId)
        assertEquals(TodoDefaultReminder.NONE, legacyTodo.todoDraft.reminderPreset)
        assertNull(legacyTodo.todoDraft.anchorDate)
        assertNull(legacyTodo.todoDraft.accountGeneration)
        assertEquals(false, legacyTodo.todoDraft.fallbackConsumed)

        // 损坏枚举/日期与严格布尔安全回落
        val broken = SwitchableQuickCreateDraft.fromPersistence(
            mapOf(
                "activeMode" to "bogus",
                "isSwitchable" to "TRUE",
                "todoDuePreset" to "BROKEN",
                "todoCustomDate" to "not-date",
                "todoPriority" to "BROKEN",
                "todoInitialized" to "yes",
                "todoAnchorDate" to "bad-date",
                "todoReminderPreset" to "unknown",
                "todoReminderCancelled" to "1",
                "todoAccountGeneration" to "abc",
                "todoFallbackConsumed" to "TRUE",
            ),
        )
        assertEquals(QuickCreateMode.EVENT, broken.activeMode)
        assertFalse(broken.isSwitchable)
        assertEquals(TodoDuePreset.NONE, broken.todoDraft.duePreset)
        assertNull(broken.todoDraft.customDate)
        assertEquals(TodoQuickPriority.NONE, broken.todoDraft.priority)
        assertFalse(broken.todoDraft.initialized)
        assertNull(broken.todoDraft.anchorDate)
        assertEquals(TodoDefaultReminder.NONE, broken.todoDraft.reminderPreset)
        assertFalse(broken.todoDraft.reminderCancelled)
        assertNull(broken.todoDraft.accountGeneration)
        assertFalse(broken.todoDraft.fallbackConsumed)
    }

    @Test
    fun quickCreateInitialization_usesCandidateOrderVisibilityAndDefaults() {
        val now = ZonedDateTime.of(2026, 12, 20, 14, 35, 42, 0, ZoneId.of("Asia/Shanghai"))
        val settings = AppSettings.DEFAULT.copy(
            todosServerSyncEnabled = true,
            defaultTodoCalendarId = "missing",
            todoDefaultDue = TodoDefaultDue.TODAY,
            todoDefaultPriority = TodoDefaultPriority.MEDIUM,
            todoDefaultReminder = TodoDefaultReminder.AT_DUE,
        )
        val rows = listOf(
            todoCalendar("hidden", visible = false),
            todoCalendar("frozen", frozen = true),
            todoCalendar("readonly", readonly = true),
            todoCalendar("disabled", todosEnabled = false),
            todoCalendar("b", sortOrder = 2),
            todoCalendar("a", sortOrder = 1),
        )
        val draft = initializeTodoQuickDraft(
            TodoQuickDraft(),
            settings,
            Account.SINGLE_ACCOUNT_ID,
            accountGeneration = 8,
            rows = rows,
            now = now,
        )
        assertTrue(draft.initialized)
        assertEquals("a", draft.calendarId)
        assertEquals(TodoDuePreset.TODAY, draft.duePreset)
        assertEquals(now.toLocalDate(), draft.anchorDate)
        assertEquals(TodoQuickPriority.MEDIUM, draft.priority)
        assertEquals(TodoDefaultReminder.AT_DUE, draft.reminderPreset)
        assertEquals(8, draft.accountGeneration)
        assertFalse(draft.fallbackConsumed)
        assertEquals(
            listOf(VTodoReminder.AllDayAt(0, LocalTime.of(9, 0))),
            draft.reminders(),
        )
        assertEquals(
            listOf(VTodoReminder.AllDayAt(0, LocalTime.of(9, 0))),
            cn.vectory.calwidget.data.settings.newTodoReminders(
                cn.vectory.calwidget.core.model.TodoDraftDue(now.toLocalDate(), null),
                TodoDefaultReminder.AT_DUE,
                overridden = false,
                minutesBeforeDue = null,
            ),
        )
    }

    @Test
    fun fusionRouter_validatesEventTokenAndTodoIdContract() {
        assertEquals(
            null,
            cn.vectory.calwidget.core.series.DefaultOccurrenceIdCodec.decode("not-a-valid-token"),
        )
        val sampleId = cn.vectory.calwidget.core.series.OccurrenceId.Single(
            cn.vectory.calwidget.core.series.SeriesKey("cal-1", "uid-1"),
        )
        val encoded = cn.vectory.calwidget.core.series.DefaultOccurrenceIdCodec.encode(sampleId)
        assertEquals(sampleId, cn.vectory.calwidget.core.series.DefaultOccurrenceIdCodec.decode(encoded))
    }
}
