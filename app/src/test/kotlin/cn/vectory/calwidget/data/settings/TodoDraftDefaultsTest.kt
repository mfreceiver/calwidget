package cn.vectory.calwidget.data.settings

import cn.vectory.calwidget.core.ical.VTodoDraft
import cn.vectory.calwidget.core.ical.VTodoEditor
import cn.vectory.calwidget.core.ical.VTodoReminder
import cn.vectory.calwidget.core.ical.VTodoTime
import cn.vectory.calwidget.core.model.Account
import cn.vectory.calwidget.core.model.AppSettings
import cn.vectory.calwidget.core.model.Calendar
import cn.vectory.calwidget.core.model.TodoCompat
import cn.vectory.calwidget.core.model.TodoDefaultDue
import cn.vectory.calwidget.core.model.TodoDefaultPriority
import cn.vectory.calwidget.core.model.TodoDefaultReminder
import cn.vectory.calwidget.core.model.TodoDraftDue
import cn.vectory.calwidget.core.model.TodoDraftReminder
import cn.vectory.calwidget.ui.quickcreate.TodoDuePreset
import cn.vectory.calwidget.ui.quickcreate.TodoQuickDraft
import cn.vectory.calwidget.ui.quickcreate.TodoQuickPriority
import cn.vectory.calwidget.ui.quickcreate.initializeTodoQuickDraft
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 第 3 轮契约 §3.2 / §5.3：两新建入口共用的草稿默认值与提醒映射。 */
class TodoDraftDefaultsTest {

    private val zone: ZoneId = ZoneId.of("Asia/Shanghai")
    private val now: ZonedDateTime = ZonedDateTime.of(2026, 12, 20, 14, 35, 42, 123_000_000, zone)
    private val today: LocalDate = now.toLocalDate()

    private fun row(
        id: String,
        accountId: String = Account.SINGLE_ACCOUNT_ID,
        visible: Boolean = true,
        localReadonly: Boolean = false,
        remoteReadonly: Boolean = false,
        todosEnabled: Boolean = true,
        remoteMissing: Boolean = false,
        declared: Calendar.DeclaredComponents = Calendar.DeclaredComponents.VTODO_ONLY,
        compat: TodoCompat = TodoCompat.OFF,
        sortOrder: Int = 0,
    ) = Calendar(
        id = id,
        accountId = accountId,
        remoteUrl = "https://example.test/$id/",
        displayName = "清单-$id",
        remoteColor = null,
        localColor = null,
        isVisible = visible,
        isLocalReadonly = localReadonly,
        remoteReadonly = remoteReadonly,
        supportsSyncToken = false,
        ctag = null,
        syncToken = null,
        sortOrder = sortOrder,
        updatedAtMs = 0L,
        eventsEnabled = true,
        todosEnabled = todosEnabled,
        declaredComponents = declared,
        todoCompat = compat,
        remoteMissing = remoteMissing,
    )

    @Test
    fun `newTodoDefaults 与快捷待办初始化使用同一固定 now 和全天语义`() {
        val rows = listOf(row("mixed", declared = Calendar.DeclaredComponents.BOTH, compat = TodoCompat.ON), row("ind"))
        val settings = AppSettings.DEFAULT.copy(
            todosServerSyncEnabled = true,
            defaultTodoCalendarId = "mixed",
            todoDefaultDue = TodoDefaultDue.TODAY,
            todoDefaultReminder = TodoDefaultReminder.AT_DUE,
            todoDefaultPriority = TodoDefaultPriority.HIGH,
        )

        val defaults = newTodoDefaults(settings, Account.SINGLE_ACCOUNT_ID, rows, now, allDay = true)
        val quick = initializeTodoQuickDraft(
            TodoQuickDraft(),
            settings,
            Account.SINGLE_ACCOUNT_ID,
            accountGeneration = 4,
            rows = rows,
            now = now,
        )

        assertEquals("mixed", defaults.calendarId)
        assertEquals(TodoDraftDue(today, null), defaults.due)
        assertEquals(1, defaults.priority)
        assertEquals(TodoDraftReminder.ALL_DAY_0900, defaults.reminder)
        assertEquals(defaults.calendarId, quick.calendarId)
        assertEquals(TodoDuePreset.TODAY, quick.duePreset)
        assertEquals(today, quick.anchorDate)
        assertEquals(TodoQuickPriority.HIGH, quick.priority)
        assertEquals(TodoDefaultReminder.AT_DUE, quick.reminderPreset)
        assertTrue(quick.initialized)
        assertEquals(listOf(VTodoReminder.AllDayAt(0, LocalTime.of(9, 0))), quick.reminders())
        assertEquals(
            todoDraftReminderFor(defaults.reminder!!),
            quick.reminders().single(),
        )
    }

    @Test
    fun `定时草稿默认精确时间截断到分钟且默认偏移映射全天与精确不同`() {
        val rows = listOf(row("ind"))
        val base = AppSettings.DEFAULT.copy(
            todosServerSyncEnabled = true,
            todoDefaultDue = TodoDefaultDue.TOMORROW,
            todoDefaultReminder = TodoDefaultReminder.AT_DUE,
            todoDefaultPriority = TodoDefaultPriority.MEDIUM,
        )

        val timed = newTodoDefaults(base, Account.SINGLE_ACCOUNT_ID, rows, now, allDay = false)
        assertEquals(TodoDraftDue(today.plusDays(1), LocalTime.of(14, 35)), timed.due)
        assertEquals(TodoDraftReminder.BEFORE_DUE_0, timed.reminder)
        assertEquals(5, timed.priority)

        val allDay = newTodoDefaults(base, Account.SINGLE_ACCOUNT_ID, rows, now, allDay = true)
        assertEquals(TodoDraftDue(today.plusDays(1), null), allDay.due)
        assertEquals(TodoDraftReminder.ALL_DAY_0900, allDay.reminder)
    }

    @Test
    fun `无候选或无账户或服务器同步关闭时不选目标清单但仍可用固定时间填写默认`() {
        val rows = listOf(
            row("hidden", visible = false),
            row("frozen", remoteMissing = true),
            row("readonly", localReadonly = true),
            row("disabled", todosEnabled = false),
            row("legacy", declared = Calendar.DeclaredComponents.UNKNOWN, compat = TodoCompat.LEGACY),
            row("other", accountId = "acc-2"),
        )
        val settings = AppSettings.DEFAULT.copy(
            todosServerSyncEnabled = true,
            todoDefaultDue = TodoDefaultDue.TODAY,
            todoDefaultReminder = TodoDefaultReminder.AT_DUE,
            todoDefaultPriority = TodoDefaultPriority.HIGH,
        )
        val blocked = newTodoDefaults(settings, Account.SINGLE_ACCOUNT_ID, rows, now, allDay = true)
        assertNull(blocked.calendarId)
        assertEquals(today, blocked.due?.date)
        assertEquals(1, blocked.priority)

        val noSync = newTodoDefaults(
            settings.copy(todosServerSyncEnabled = false),
            Account.SINGLE_ACCOUNT_ID,
            listOf(row("nosync")),
            now,
            allDay = true,
        )
        assertNull(noSync.calendarId)

        // 快捷草稿无候选也记录 initialized，避免用 calendarId == null 判首次。
        val quick = initializeTodoQuickDraft(
            TodoQuickDraft(),
            settings.copy(todosServerSyncEnabled = false),
            Account.SINGLE_ACCOUNT_ID,
            1,
            listOf(row("nosync")),
            now,
        )
        assertTrue(quick.initialized)
        assertNull(quick.calendarId)
        assertEquals(TodoDuePreset.TODAY, quick.duePreset)
        assertEquals(TodoQuickPriority.HIGH, quick.priority)
    }

    @Test
    fun `快捷初始化已初始化时不重复预填并保留用户编辑`() {
        val edited = TodoQuickDraft(
            duePreset = TodoDuePreset.CUSTOM,
            customDate = LocalDate.of(2027, 1, 2),
            priority = TodoQuickPriority.LOW,
            calendarId = "kept",
            initialized = true,
            anchorDate = LocalDate.of(2026, 12, 1),
            reminderPreset = TodoDefaultReminder.NONE,
            reminderCancelled = true,
            accountGeneration = 7,
            fallbackConsumed = true,
        )
        val after = initializeTodoQuickDraft(
            edited,
            AppSettings.DEFAULT.copy(
                todosServerSyncEnabled = true,
                todoDefaultDue = TodoDefaultDue.TODAY,
                todoDefaultReminder = TodoDefaultReminder.AT_DUE,
                todoDefaultPriority = TodoDefaultPriority.HIGH,
            ),
            Account.SINGLE_ACCOUNT_ID,
            99,
            listOf(row("new")),
            now,
        )
        assertEquals(edited, after)
    }

    @Test
    fun `newTodoReminders 无截止零提醒_未覆盖遵循预设_覆盖可取消或指定分钟`() {
        val allDay = TodoDraftDue(today, null)
        val timed = TodoDraftDue(today, LocalTime.of(14, 0))

        // 无截止日期一律零 VALARM（即使预设 AT_DUE 或覆盖有分钟）。
        for (preset in TodoDefaultReminder.entries) {
            assertTrue(newTodoReminders(null, preset, overridden = false, minutesBeforeDue = null).isEmpty())
            assertTrue(newTodoReminders(null, preset, overridden = true, minutesBeforeDue = 15).isEmpty())
        }

        assertTrue(newTodoReminders(allDay, TodoDefaultReminder.NONE, overridden = false, minutesBeforeDue = null).isEmpty())
        assertTrue(newTodoReminders(timed, TodoDefaultReminder.NONE, overridden = false, minutesBeforeDue = null).isEmpty())

        assertEquals(
            listOf(VTodoReminder.AllDayAt(0, LocalTime.of(9, 0))),
            newTodoReminders(allDay, TodoDefaultReminder.AT_DUE, overridden = false, minutesBeforeDue = null),
        )
        assertEquals(
            listOf(VTodoReminder.BeforeDue(0)),
            newTodoReminders(timed, TodoDefaultReminder.AT_DUE, overridden = false, minutesBeforeDue = null),
        )

        // 覆盖后 null 明确取消（不复活预设提醒）。
        assertTrue(newTodoReminders(allDay, TodoDefaultReminder.AT_DUE, overridden = true, minutesBeforeDue = null).isEmpty())
        assertTrue(newTodoReminders(timed, TodoDefaultReminder.AT_DUE, overridden = true, minutesBeforeDue = null).isEmpty())

        // 全天 + 0 分钟按 09:00；其他合法分钟按 BeforeDue。
        assertEquals(
            listOf(VTodoReminder.AllDayAt(0, LocalTime.of(9, 0))),
            newTodoReminders(allDay, TodoDefaultReminder.NONE, overridden = true, minutesBeforeDue = 0),
        )
        assertEquals(
            listOf(VTodoReminder.BeforeDue(0)),
            newTodoReminders(timed, TodoDefaultReminder.NONE, overridden = true, minutesBeforeDue = 0),
        )
        assertEquals(
            listOf(VTodoReminder.BeforeDue(30)),
            newTodoReminders(allDay, TodoDefaultReminder.AT_DUE, overridden = true, minutesBeforeDue = 30),
        )
        assertEquals(
            listOf(VTodoReminder.BeforeDue(30)),
            newTodoReminders(timed, TodoDefaultReminder.AT_DUE, overridden = true, minutesBeforeDue = 30),
        )
    }

    @Test
    fun `toVTodoTime 和 toVTodoReminder 保持全天与精确时区语义`() {
        assertEquals(VTodoTime.AllDay(today), TodoDraftDue(today, null).toVTodoTime(zone))
        val timed = TodoDraftDue(today, LocalTime.of(9, 30)).toVTodoTime(zone)
        assertEquals(
            VTodoTime.InstantTime(
                ZonedDateTime.of(today, LocalTime.of(9, 30), zone).toInstant(),
                tzid = zone.id,
            ),
            timed,
        )
        assertEquals(VTodoReminder.AllDayAt(0, LocalTime.of(9, 0)), TodoDraftReminder.ALL_DAY_0900.toVTodoReminder())
        assertEquals(VTodoReminder.BeforeDue(0), TodoDraftReminder.BEFORE_DUE_0.toVTodoReminder())
    }

    @Test
    fun `两入口生成的 ICS 无截止零 VALARM_全天 09 点和精确准时可被索引`() {
        val editor = VTodoEditor()
        val instant = now.toInstant()
        val rows = listOf(row("ind"))
        val base = AppSettings.DEFAULT.copy(
            todosServerSyncEnabled = true,
            todoDefaultDue = TodoDefaultDue.NONE,
            todoDefaultReminder = TodoDefaultReminder.AT_DUE,
        )

        // 无截止：草稿默认零 VALARM，ICS 也没有 VALARM。
        val noDueDefaults = newTodoDefaults(base, Account.SINGLE_ACCOUNT_ID, rows, now, allDay = true)
        val noDueReminders = newTodoReminders(noDueDefaults.due, TodoDefaultReminder.AT_DUE, false, null)
        assertTrue(noDueReminders.isEmpty())
        val noDueIcs = editor.create(
            VTodoDraft(summary = "无截止", due = noDueDefaults.due?.toVTodoTime(zone), reminders = noDueReminders),
            uid = "uid-no-due",
            now = instant,
            systemZone = zone,
        )
        assertTrue(!noDueIcs.contains("BEGIN:VALARM"))
        val noDueIndex = editor.index(noDueIcs, "uid-no-due", zone)
        assertTrue(!noDueIndex.hasDue)
        assertTrue(noDueIndex.alarms.isEmpty())
        assertNull(noDueIndex.reminderMinutes)

        // 全天 + AT_DUE -> 09:00。
        val allDayDefaults = newTodoDefaults(base.copy(todoDefaultDue = TodoDefaultDue.TODAY), Account.SINGLE_ACCOUNT_ID, rows, now, allDay = true)
        val allDayReminders = newTodoReminders(allDayDefaults.due, TodoDefaultReminder.AT_DUE, false, null)
        val allDayIcs = editor.create(
            VTodoDraft(summary = "全天", due = allDayDefaults.due!!.toVTodoTime(zone), reminders = allDayReminders),
            uid = "uid-all-day",
            now = instant,
            systemZone = zone,
        )
        val allDayIndex = editor.index(allDayIcs, "uid-all-day", zone)
        assertEquals(1, allDayIndex.alarms.size)
        assertEquals(today.toString(), allDayIndex.dueDate)
        assertEquals(
            ZonedDateTime.of(today, LocalTime.of(9, 0), zone).toInstant().toEpochMilli(),
            allDayIndex.earliestReminderEpochMs,
        )

        // 定时 + AT_DUE -> BeforeDue(0)，earliestReminder = due。
        val timedDefaults = newTodoDefaults(base.copy(todoDefaultDue = TodoDefaultDue.TODAY), Account.SINGLE_ACCOUNT_ID, rows, now, allDay = false)
        val timedReminders = newTodoReminders(timedDefaults.due, TodoDefaultReminder.AT_DUE, false, null)
        val timedIcs = editor.create(
            VTodoDraft(summary = "定时", due = timedDefaults.due!!.toVTodoTime(zone), reminders = timedReminders),
            uid = "uid-timed",
            now = instant,
            systemZone = zone,
        )
        val timedIndex = editor.index(timedIcs, "uid-timed", zone)
        assertEquals(0, timedIndex.reminderMinutes)
        assertEquals(
            ZonedDateTime.of(today, LocalTime.of(14, 35), zone).toInstant().toEpochMilli(),
            timedIndex.earliestReminderEpochMs,
        )

        // 覆盖取消：即便预设 AT_DUE 也无提醒。
        val cancelledReminders = newTodoReminders(timedDefaults.due, TodoDefaultReminder.AT_DUE, true, null)
        assertTrue(cancelledReminders.isEmpty())
        val cancelledIcs = editor.create(
            VTodoDraft(summary = "取消提醒", due = timedDefaults.due!!.toVTodoTime(zone), reminders = cancelledReminders),
            uid = "uid-cancel",
            now = instant,
            systemZone = zone,
        )
        val cancelledIndex = editor.index(cancelledIcs, "uid-cancel", zone)
        assertTrue(cancelledIndex.alarms.isEmpty())
        assertNull(cancelledIndex.earliestReminderEpochMs)
    }

    @Test
    fun `默认截止提醒优先级完整矩阵`() {
        val rows = listOf(row("cal"))
        val expectedPriorities = mapOf(
            TodoDefaultPriority.NONE to 0,
            TodoDefaultPriority.HIGH to 1,
            TodoDefaultPriority.MEDIUM to 5,
            TodoDefaultPriority.LOW to 9,
        )
        for (due in TodoDefaultDue.entries) {
            for (reminder in TodoDefaultReminder.entries) {
                for (allDay in listOf(true, false)) {
                    val settings = AppSettings.DEFAULT.copy(
                        todosServerSyncEnabled = true,
                        defaultTodoCalendarId = "cal",
                        todoDefaultDue = due,
                        todoDefaultReminder = reminder,
                        todoDefaultPriority = TodoDefaultPriority.HIGH,
                    )
                    val defaults = newTodoDefaults(settings, Account.SINGLE_ACCOUNT_ID, rows, now, allDay)
                    val expectedDate = when (due) {
                        TodoDefaultDue.NONE -> null
                        TodoDefaultDue.TODAY -> today
                        TodoDefaultDue.TOMORROW -> today.plusDays(1)
                    }
                    assertEquals(expectedDate, defaults.due?.date)
                    assertEquals(
                        if (expectedDate == null) null else if (allDay) null else now.toLocalTime().withSecond(0).withNano(0),
                        defaults.due?.time,
                    )
                    val expectedReminder = when {
                        expectedDate == null || reminder == TodoDefaultReminder.NONE -> null
                        allDay -> TodoDraftReminder.ALL_DAY_0900
                        else -> TodoDraftReminder.BEFORE_DUE_0
                    }
                    assertEquals(expectedReminder, defaults.reminder)
                    assertEquals(if (expectedDate == null) emptyList() else listOfNotNull(expectedReminder?.toVTodoReminder()), listOfNotNull(defaults.reminder?.toVTodoReminder()))
                    assertEquals("cal", defaults.calendarId)
                }
            }
        }
        for ((priority, expected) in expectedPriorities) {
            val settings = AppSettings.DEFAULT.copy(
                todosServerSyncEnabled = true,
                defaultTodoCalendarId = "cal",
                todoDefaultDue = TodoDefaultDue.NONE,
                todoDefaultReminder = TodoDefaultReminder.NONE,
                todoDefaultPriority = priority,
            )
            assertEquals(expected, newTodoDefaults(settings, Account.SINGLE_ACCOUNT_ID, rows, now, true).priority)
        }
    }

    private fun todoDraftReminderFor(reminder: TodoDraftReminder): VTodoReminder = reminder.toVTodoReminder()
}
