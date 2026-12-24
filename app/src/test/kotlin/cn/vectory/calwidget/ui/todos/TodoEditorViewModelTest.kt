package cn.vectory.calwidget.ui.todos


import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.lifecycle.SavedStateHandle
import cn.vectory.calwidget.core.caldav.CalDavCredentials
import cn.vectory.calwidget.core.ical.VTodoDraft
import cn.vectory.calwidget.core.ical.VTodoEditor
import cn.vectory.calwidget.core.ical.VTodoReminder
import cn.vectory.calwidget.core.ical.VTodoTime
import cn.vectory.calwidget.core.model.Account

import cn.vectory.calwidget.core.model.Calendar
import cn.vectory.calwidget.core.model.TodoCompat
import cn.vectory.calwidget.core.model.TodoDefaultDue
import cn.vectory.calwidget.core.model.TodoDefaultPriority
import cn.vectory.calwidget.core.model.TodoDefaultReminder
import cn.vectory.calwidget.core.storage.AccountRepository
import cn.vectory.calwidget.core.storage.CalendarRepository
import cn.vectory.calwidget.core.storage.SchemaMigrator
import cn.vectory.calwidget.core.storage.SqlDatabase
import cn.vectory.calwidget.core.storage.SqlRow
import cn.vectory.calwidget.core.storage.SqlTx
import cn.vectory.calwidget.core.storage.TodoFields
import cn.vectory.calwidget.core.storage.TodoOutboxRepository
import cn.vectory.calwidget.core.storage.TodoRepository
import cn.vectory.calwidget.core.sync.SyncCoordinator
import cn.vectory.calwidget.core.sync.SyncEngine
import cn.vectory.calwidget.core.sync.SyncReport
import cn.vectory.calwidget.data.credential.CredentialStore
import cn.vectory.calwidget.data.credential.StoredCredentials
import cn.vectory.calwidget.data.settings.SettingsRepository
import cn.vectory.calwidget.di.SuiteMutationDispatcher
import java.io.File
import java.sql.DriverManager
import java.sql.ResultSet
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.ZonedDateTime
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * 待办完整编辑（第 3 轮契约 §5.2 / §9.1）：两入口默认草稿、ICS 提醒映射、未知属性无损、
 * 目标失效/账户世代/只读/LEGACY/父任务锁与保存前重读零误写。
 */
@OptIn(ExperimentalCoroutinesApi::class)
class TodoEditorViewModelTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val zone: ZoneId = ZoneOffset.UTC
    private val mainDispatcher = UnconfinedTestDispatcher()
    private val editor = VTodoEditor()
    private lateinit var scope: CoroutineScope
    private lateinit var db: MemoryDb
    private lateinit var accounts: AccountRepository
    private lateinit var calendars: CalendarRepository
    private lateinit var todos: TodoRepository
    private lateinit var outbox: TodoOutboxRepository
    private lateinit var settings: SettingsRepository
    private lateinit var coordinator: SyncCoordinator
    private lateinit var mutation: SuiteMutationDispatcher
    private var notified = 0

    private val fixedNow: Instant = Instant.parse("2027-01-05T10:15:00Z")

    @Before
    fun setUp() {
        Dispatchers.setMain(mainDispatcher)
        scope = CoroutineScope(mainDispatcher + Job())
        db = MemoryDb()
        SchemaMigrator.migrate(db)
        accounts = AccountRepository(db)
        calendars = CalendarRepository(db)
        todos = TodoRepository(db)
        outbox = TodoOutboxRepository(db)
        settings = SettingsRepository(
            PreferenceDataStoreFactory.create(scope = scope) { File(tmp.root, "editor-settings.preferences_pb") },
        )
        coordinator = SyncCoordinator(NoopSyncEngine, scope)
        mutation = SuiteMutationDispatcher(emptyCredentials, coordinator, scope)
        mutation.onMutated = { notified++ }

        accounts.upsert(
            Account(
                id = Account.SINGLE_ACCOUNT_ID,
                serverUrl = "https://example.test",
                username = "user",
                displayName = null,
                principalUrl = null,
                homeSetUrl = null,
                createdAtMs = 0L,
                updatedAtMs = 0L,
                accountGeneration = 2,
            ),
        )
        calendars.upsert(calendar("cal-a", "清单 A"))
        runBlocking {
            settings.update {
                it.copy(
                    todosServerSyncEnabled = true,
                    defaultTodoCalendarId = "cal-a",
                    todoDefaultDue = TodoDefaultDue.NONE,
                    todoDefaultReminder = TodoDefaultReminder.NONE,
                    todoDefaultPriority = TodoDefaultPriority.NONE,
                )
            }
        }
    }

    @After
    fun tearDown() {
        scope.cancel()
        db.close()
        Dispatchers.resetMain()
    }

    // ---------------------------------------------------------------- 纯草稿映射

    @Test
    fun `新建无截止日期零 VALARM 且无截止草稿映射为空`() {
        val draft = buildTodoSaveDraft(
            TodoEditorUiState(
                todoId = null,
                initialized = true,
                loading = false,
                dueMode = TodoDueMode.NONE,
                reminderPreset = TodoDefaultReminder.AT_DUE,
                reminderOverridden = false,
                zone = zone,
            ),
            "无截止",
            null,
        )
        assertTrue(draft.reminders.isEmpty())
        val ics = editor.create(draft, "uid-none", fixedNow, zone)
        assertFalse(ics.contains("BEGIN:VALARM"))
        val index = editor.index(ics, "uid-none", zone)
        assertFalse(index.hasDue)
        assertNull(index.effectiveDueEpochMs)
        assertNull(index.reminderMinutes)
        assertTrue(index.alarms.isEmpty())
    }

    @Test
    fun `新建全天 0 点与精确 0 点默认 AT_DUE 映射不同提醒`() {
        val allDay = buildTodoSaveDraft(
            TodoEditorUiState(
                todoId = null,
                initialized = true,
                loading = false,
                dueMode = TodoDueMode.ALL_DAY,
                dueDate = LocalDate.of(2027, 2, 3),
                reminderPreset = TodoDefaultReminder.AT_DUE,
                reminderOverridden = false,
                zone = zone,
            ),
            "全天任务",
            null,
        )
        assertEquals(VTodoTime.AllDay(LocalDate.of(2027, 2, 3)), allDay.due)
        assertEquals(listOf(VTodoReminder.AllDayAt(0, LocalTime.of(9, 0))), allDay.reminders)
        val allDayIcs = editor.create(allDay, "uid-allday", fixedNow, zone)
        val allDayIndex = editor.index(allDayIcs, "uid-allday", zone)
        assertTrue(allDayIndex.dueIsAllDay)
        assertEquals("2027-02-03", allDayIndex.dueDate)
        assertEquals(Instant.parse("2027-02-03T09:00:00Z").toEpochMilli(), allDayIndex.earliestReminderEpochMs)
        assertEquals(-540, allDayIndex.reminderMinutes)

        val exact = buildTodoSaveDraft(
            TodoEditorUiState(
                todoId = null,
                initialized = true,
                loading = false,
                dueMode = TodoDueMode.DATE_TIME,
                dueDate = LocalDate.of(2027, 2, 3),
                dueTime = LocalTime.of(18, 0),
                reminderPreset = TodoDefaultReminder.AT_DUE,
                reminderOverridden = false,
                zone = zone,
            ),
            "精确任务",
            null,
        )
        assertEquals(SingleReminder(VTodoReminder.BeforeDue(0)), SingleReminder(exact.reminders.single()))
        val exactIcs = editor.create(exact, "uid-exact", fixedNow, zone)
        val exactIndex = editor.index(exactIcs, "uid-exact", zone)
        assertFalse(exactIndex.dueIsAllDay)
        assertEquals(Instant.parse("2027-02-03T18:00:00Z").toEpochMilli(), exactIndex.earliestReminderEpochMs)
        assertEquals(0, exactIndex.reminderMinutes)
    }

    @Test
    fun `覆盖提醒分钟与显式取消在新建和编辑中生效`() {
        val overridden = buildTodoSaveDraft(
            TodoEditorUiState(
                todoId = null,
                initialized = true,
                loading = false,
                dueMode = TodoDueMode.DATE_TIME,
                dueDate = LocalDate.of(2027, 2, 3),
                dueTime = LocalTime.of(18, 0),
                reminderPreset = TodoDefaultReminder.AT_DUE,
                reminderOverridden = true,
                reminder = TodoReminderOption.MIN_10,
                zone = zone,
            ),
            "提前十分钟",
            null,
        )
        assertEquals(listOf(VTodoReminder.BeforeDue(10)), overridden.reminders)
        val overriddenIcs = editor.create(overridden, "uid-min10", fixedNow, zone)
        assertTrue(overriddenIcs.contains("TRIGGER;RELATED=END:-PT10M"))
        assertEquals(10, editor.index(overriddenIcs, "uid-min10", zone).reminderMinutes)

        val cancelled = buildTodoSaveDraft(
            TodoEditorUiState(
                todoId = null,
                initialized = true,
                loading = false,
                dueMode = TodoDueMode.ALL_DAY,
                dueDate = LocalDate.of(2027, 2, 3),
                reminderPreset = TodoDefaultReminder.AT_DUE,
                reminderOverridden = true,
                reminder = TodoReminderOption.NONE,
                zone = zone,
            ),
            "取消提醒",
            null,
        )
        assertTrue(cancelled.reminders.isEmpty())
        val cancelledIcs = editor.create(cancelled, "uid-cancel", fixedNow, zone)
        assertFalse(cancelledIcs.contains("BEGIN:VALARM"))

        val legacyAllDayZero = buildTodoSaveDraft(
            TodoEditorUiState(
                todoId = "td-existing",
                initialized = true,
                loading = false,
                dueMode = TodoDueMode.ALL_DAY,
                dueDate = LocalDate.of(2027, 2, 3),
                reminder = TodoReminderOption.AT_TIME,
                zone = zone,
            ),
            "编辑全天",
            null,
        )
        assertEquals(listOf(VTodoReminder.AllDayAt(0, LocalTime.of(9, 0))), legacyAllDayZero.reminders)

        val legacyNoDue = buildTodoSaveDraft(
            TodoEditorUiState(
                todoId = "td-existing",
                initialized = true,
                loading = false,
                dueMode = TodoDueMode.NONE,
                reminder = TodoReminderOption.AT_TIME,
                zone = zone,
            ),
            "编辑无截止",
            null,
        )
        assertTrue(legacyNoDue.reminders.isEmpty())
    }

    @Test
    fun `编辑保留原始优先级未知报警多报警与重复规则无损`() {
        val originalIcs = """
            BEGIN:VCALENDAR
            VERSION:2.0
            PRODID:-//CalWidget//Test//EN
            BEGIN:VTODO
            UID:todo-legacy
            DTSTAMP:20261220T000000Z
            SUMMARY:旧标题
            STATUS:NEEDS-ACTION
            PRIORITY:7
            DUE;VALUE=DATE:20261225
            RRULE:FREQ=WEEKLY;BYDAY=MO,WE;COUNT=5
            BEGIN:VALARM
            ACTION:DISPLAY
            DESCRIPTION:绝对提醒
            TRIGGER;VALUE=DATE-TIME:20261224T100000Z
            END:VALARM
            BEGIN:VALARM
            ACTION:DISPLAY
            DESCRIPTION:提前十分钟
            TRIGGER:-PT10M
            END:VALARM
            BEGIN:VALARM
            ACTION:DISPLAY
            DESCRIPTION:提前十五分钟
            TRIGGER:-PT15M
            END:VALARM
            BEGIN:VALARM
            ACTION:AUDIO
            DESCRIPTION:非显示报警
            TRIGGER:-PT20M
            END:VALARM
            X-UNKNOWN-PROP:keep-me
            END:VTODO
            END:VCALENDAR
        """.trimIndent()
        val rrule = "FREQ=WEEKLY;BYDAY=MO,WE;COUNT=5"
        val draft = buildTodoSaveDraft(
            TodoEditorUiState(
                todoId = "td-legacy",
                initialized = true,
                loading = false,
                originalStatus = "NEEDS-ACTION",
                originalPriorityRaw = 7,
                priority = TodoPriorityLevel.LOW,
                priorityModified = false,
                dueMode = TodoDueMode.ALL_DAY,
                dueDate = LocalDate.of(2027, 1, 9),
                dueModified = false,
                preserveOriginalAlarms = true,
                keepOriginalRrule = true,
                originalRruleText = rrule,
                zone = zone,
            ),
            "改后的标题",
            rrule,
        )
        assertEquals(7, draft.priority)
        assertTrue(draft.preserveOriginalAlarms)
        assertTrue(draft.preserveOriginalTemporal)
        assertNull(draft.due)
        assertEquals(rrule, draft.rrule)

        val updated = editor.update(originalIcs, "todo-legacy", draft, fixedNow, zone)
        assertTrue(updated.contains("SUMMARY:改后的标题"))
        assertTrue(updated.contains("PRIORITY:7"))
        assertTrue(updated.contains("DUE;VALUE=DATE:20261225"))
        assertTrue(updated.contains("RRULE:$rrule"))
        assertTrue(updated.contains("TRIGGER;VALUE=DATE-TIME:20261224T100000Z"))
        assertTrue(updated.contains("TRIGGER:-PT10M"))
        assertTrue(updated.contains("TRIGGER:-PT15M"))
        assertTrue(updated.contains("ACTION:AUDIO"))
        assertTrue(updated.contains("X-UNKNOWN-PROP:keep-me"))
        val parsed = editor.parse(updated, "todo-legacy", zone)
        assertNotNull(parsed)
        assertEquals("NEEDS-ACTION", parsed!!.status)
        assertEquals(3, parsed.displayAlarms.size)
        assertEquals(4, parsed.alarms.size)
    }

    // ---------------------------------------------------------------- 编辑流程

    @Test
    fun `切换截止模式后还原不清除无法回显的绝对提醒`() {
        seedTodo("cal-a", "absolute-restore", "原始标题", "absolute-restore")
        val row = todos.get("absolute-restore")!!
        val alarm = "BEGIN:VALARM\r\nACTION:DISPLAY\r\nDESCRIPTION:提醒\r\nTRIGGER;VALUE=DATE-TIME:20270209T100000Z\r\nEND:VALARM\r\n"
        val ics = row.icalendarData.replace("END:VTODO", alarm + "END:VTODO")
        db.transaction { it.exec("UPDATE todos SET icalendar_data = ? WHERE id = ?", ics, row.id) }
        val before = todos.get(row.id)!!
        val vm = newVm()
        vm.initialize(row.id)
        val initial = awaitState(vm) { it.initialized && it.targetValid }
        vm.onDueModeChange(if (initial.dueMode == TodoDueMode.NONE) TodoDueMode.DATE_TIME else TodoDueMode.NONE)
        vm.onDueModeChange(initial.dueMode)
        vm.save()
        val saved = awaitState(vm) { (it.saved || it.error != null) && !it.saving }
        assertNull(saved.error)
        assertTrue(saved.saved)
        assertEquals(before, todos.get(row.id))
    }

    @Test
    fun `无截止任务临时修改日期后改标题仍保留绝对提醒`() {
        seedTodo("cal-a", "absolute-no-due", "原始标题", "absolute-no-due", due = null)
        val row = todos.get("absolute-no-due")!!
        val alarm = "BEGIN:VALARM\r\nACTION:DISPLAY\r\nDESCRIPTION:提醒\r\nTRIGGER;VALUE=DATE-TIME:20270209T100000Z\r\nEND:VALARM\r\n"
        val ics = row.icalendarData.replace("END:VTODO", alarm + "END:VTODO")
        db.transaction { it.exec("UPDATE todos SET icalendar_data = ? WHERE id = ?", ics, row.id) }
        val vm = newVm()
        vm.initialize(row.id)
        val initial = awaitState(vm) { it.initialized && it.targetValid }
        assertEquals(TodoDueMode.NONE, initial.dueMode)
        vm.onDueModeChange(TodoDueMode.DATE_TIME)
        vm.onDueDateChange(initial.dueDate.plusDays(2))
        vm.onDueModeChange(TodoDueMode.NONE)
        vm.onTitleChange("修改标题")
        vm.save()
        val saved = awaitState(vm) { (it.saved || it.error != null) && !it.saving }
        assertNull(saved.error)
        assertTrue(saved.saved)
        val updated = todos.get(row.id)!!.icalendarData
        assertTrue(updated.contains(alarm))
        assertEquals("修改标题", editor.index(updated, row.uid!!, zone).summary)
        assertFalse(editor.index(updated, row.uid!!, zone).hasDue)
    }

    @Test
    fun `原样保存保留正文版本与原有队列且不通知`() {
        seedTodo("cal-a", "uid-unchanged", "原始标题", "unchanged")
        val before = todos.get("unchanged")
        val pending = outbox.get("unchanged")
        val vm = newVm()
        vm.initialize("unchanged")
        awaitState(vm) { it.initialized && it.targetValid }

        vm.save()
        val result = awaitState(vm) { (it.saved || it.error != null) && !it.saving }
        assertNull(result.error)
        assertTrue(result.saved)
        assertEquals(before, todos.get("unchanged"))
        assertEquals(pending, outbox.get("unchanged"))
        assertEquals(0, notified)

        val restored = newVm()
        restored.initialize("unchanged")
        awaitState(restored) { it.initialized && it.targetValid }
        restored.onTitleChange("临时修改")
        restored.onTitleChange("原始标题")
        val original = restored.state.value
        restored.onPriorityChange(TodoPriorityLevel.HIGH)
        restored.onPriorityChange(original.priority)
        restored.onDueModeChange(TodoDueMode.DATE_TIME)
        restored.onDueDateChange(original.dueDate.plusDays(2))
        restored.onDueDateChange(original.dueDate)
        restored.onDueModeChange(original.dueMode)
        restored.save()
        val restoredResult = awaitState(restored) { (it.saved || it.error != null) && !it.saving }
        assertNull(restoredResult.error)
        assertTrue(restoredResult.saved)
        assertEquals(before, todos.get("unchanged"))
        assertEquals(pending, outbox.get("unchanged"))
        assertEquals(0, notified)
    }

    @Test
    fun `显式清除自定义重复与无法映射的提醒会写入`() {
        for (clearRule in listOf(true, false)) {
            val id = if (clearRule) "custom-rule" else "custom-alarm"
            seedTodo("cal-a", id, "标题", id)
            val row = todos.get(id)!!
            val extra = if (clearRule) "RRULE:FREQ=DAILY;INTERVAL=2\r\n" else
                "BEGIN:VALARM\r\nACTION:DISPLAY\r\nDESCRIPTION:提醒\r\nTRIGGER;VALUE=DATE-TIME:20270209T100000Z\r\nEND:VALARM\r\n"
            val ics = row.icalendarData.replace("END:VTODO", extra + "END:VTODO")
            db.transaction { tx ->
                tx.exec("UPDATE todos SET icalendar_data = ?, rrule = ? WHERE id = ?", ics,
                    if (clearRule) "FREQ=DAILY;INTERVAL=2" else null, id)
            }
            val vm = newVm()
            vm.initialize(id)
            val initial = awaitState(vm) { it.initialized && it.targetValid }
            if (clearRule) {
                assertTrue(initial.keepOriginalRrule)
                vm.onRepeatFreqChange(TodoRepeatFreq.NONE)
            } else {
                assertEquals(TodoReminderOption.NONE, initial.reminder)
                vm.onReminderChange(TodoReminderOption.NONE)
            }
            vm.save()
            val saved = awaitState(vm) { (it.saved || it.error != null) && !it.saving }
            assertNull(saved.error)
            assertTrue(saved.saved)
            val result = todos.get(id)!!
            assertTrue(result.version > row.version)
            assertFalse(result.icalendarData.contains(if (clearRule) "RRULE:" else "BEGIN:VALARM"))
        }
    }

    @Test
    fun `合法新建保存写入一条待办并仅通知一次`() {
        val vm = newVm()
        vm.initialize(null)
        val initial = awaitState(vm) { it.initialized && !it.loading }
        assertEquals("cal-a", initial.calendarId)
        assertTrue(initial.targetValid)
        assertEquals(TodoDueMode.NONE, initial.dueMode)
        assertEquals(2, initial.accountGeneration)

        vm.onTitleChange("买牛奶")
        vm.onDescriptionChange("两盒")
        vm.onDueModeChange(TodoDueMode.DATE_TIME)
        vm.onDueDateChange(LocalDate.of(2027, 3, 5))
        vm.onDueTimeChange(LocalTime.of(9, 30))
        vm.onPriorityChange(TodoPriorityLevel.HIGH)
        vm.onReminderChange(TodoReminderOption.MIN_10)
        assertTrue(vm.state.value.canSave)

        vm.save()
        val saved = awaitState(vm) { (it.saved || it.error != null) && !it.saving }
        assertEquals("save error=" + saved.error, null, saved.error)
        assertTrue(saved.saved)
        assertEquals("买牛奶", saved.title)
        assertEquals("两盒", saved.description)
        assertEquals(1, notified)
        val records = todos.listByCalendar("cal-a")
        assertEquals(1, records.size)
        val rec = records.single()
        assertEquals("买牛奶", rec.summary)
        assertEquals("两盒", rec.description)
        assertEquals("NEEDS-ACTION", rec.status)
        assertEquals(1, rec.priority)
        assertFalse(rec.dueIsAllDay)
        assertEquals(
            LocalDate.of(2027, 3, 5).atTime(9, 30).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli(),
            rec.effectiveDueEpochMs,
        )
        assertEquals(10, rec.reminderMinutes)
        assertTrue(rec.icalendarData.contains("BEGIN:VALARM"))
        assertTrue(rec.icalendarData.contains("PRIORITY:1"))
        assertEquals(1, outbox.listAll().size)

        // 已保存后重复调用不重复写入/通知。
        vm.save()
        assertEquals(1, notified)
        assertEquals(1, todos.listByCalendar("cal-a").size)
    }

    @Test
    fun `保存前目标清单被隐藏则失败零写入并刷新资格保留草稿`() {
        val vm = newVm()
        vm.initialize(null)
        awaitState(vm) { it.initialized && it.targetValid }
        vm.onTitleChange("保留标题")
        vm.onDescriptionChange("保留描述")
        calendars.upsert(calendar("cal-a", "清单 A").copy(isVisible = false))
        assertTrue(vm.state.value.canSave)

        vm.save()
        awaitState(vm) { !it.saving && it.error != null }
        val failed = awaitState(vm) { !it.saving && !it.targetValid && it.error != null }
        assertEquals("所选清单已不可用，请重新选择", failed.error)
        assertEquals("保留标题", failed.title)
        assertEquals("保留描述", failed.description)
        assertEquals("cal-a", failed.calendarId)
        assertTrue(failed.calendars.isEmpty())
        assertTrue(todos.listByCalendar("cal-a", includeDeleted = true).isEmpty())
        assertTrue(outbox.listAll().isEmpty())
        assertEquals(0, notified)
    }

    @Test
    fun `保存前账户世代变化失败零写入且不把草稿投向新身份`() {
        val vm = newVm()
        vm.initialize(null)
        awaitState(vm) { it.initialized && it.targetValid }
        vm.onTitleChange("旧账户草稿")
        accounts.incrementAccountGeneration()

        vm.save()
        val failed = awaitState(vm) { !it.saving && it.error != null }
        assertEquals("账户已变更，请重新确认所选清单", failed.error)
        val refreshed = awaitState(vm) { !it.targetValid && it.calendars.isNotEmpty() }
        assertEquals("旧账户草稿", refreshed.title)
        assertEquals(2, refreshed.accountGeneration)
        assertNull(refreshed.lockedParentCalendarId)
        assertTrue(todos.listByCalendar("cal-a", includeDeleted = true).isEmpty())
        assertTrue(outbox.listAll().isEmpty())
        assertEquals(0, notified)
    }

    @Test
    fun `保存前全局待办同步关闭失败零写入`() {
        val vm = newVm()
        vm.initialize(null)
        awaitState(vm) { it.initialized && it.targetValid }
        vm.onTitleChange("同步关闭")
        runBlocking {
            settings.update { it.copy(todosServerSyncEnabled = false) }
        }
        vm.save()
        val failed = awaitState(vm) { !it.saving && it.error != null }
        assertEquals("所选清单已不可用，请重新选择", failed.error)
        awaitState(vm) { !it.targetValid }
        assertTrue(todos.listByCalendar("cal-a", includeDeleted = true).isEmpty())
        assertTrue(outbox.listAll().isEmpty())
    }

    @Test
    fun `LEGACY 清单现有待办可原地编辑且保留原优先级`() {
        val legacy = calendar("cal-legacy", "旧清单").copy(
            declaredComponents = Calendar.DeclaredComponents.ABSENT,
            todoCompat = TodoCompat.LEGACY,
        )
        calendars.upsert(calendar("cal-legacy", "旧清单"))
        val seeded = seedTodo(
            calendarId = "cal-legacy",
            uid = "todo-legacy-edit",
            summary = "旧待办",
            id = "td-legacy-edit",
            priority = 7,
            due = VTodoTime.AllDay(LocalDate.of(2027, 2, 10)),
        )
        calendars.upsert(legacy)
        val vm = newVm()
        vm.initialize(seeded.id)
        val loaded = awaitState(vm) { it.initialized && !it.loading && it.targetValid }
        assertFalse(loaded.isNew)
        assertEquals("cal-legacy", loaded.calendarId)
        assertFalse(loaded.isReadonlyCalendar)
        assertTrue(loaded.calendars.any { it.id == "cal-legacy" })
        assertTrue(loaded.canSave)

        vm.onTitleChange("旧待办已改")
        vm.save()
        awaitState(vm) { it.saved && !it.saving }
        val updated = todos.get(seeded.id)!!
        assertEquals("cal-legacy", updated.calendarId)
        assertEquals("旧待办已改", updated.summary)
        assertEquals(7, updated.priority)
        assertTrue(updated.icalendarData.contains("DUE;VALUE=DATE:20270210"))
        assertEquals(1, notified)
    }

    @Test
    fun `只读清单上的现有待办保存被拒且零误写`() {
        val vm = newVm()
        runBlocking {
            settings.update { it.copy(defaultTodoCalendarId = "cal-readonly") }
        }
        calendars.upsert(calendar("cal-readonly", "只读清单"))
        val seeded = seedTodo(
            calendarId = "cal-readonly",
            uid = "todo-readonly",
            summary = "只读任务",
            id = "td-readonly",
        )
        val outboxBefore = outbox.listAll().size
        val icsBefore = todos.get(seeded.id)!!.icalendarData
        val versionBefore = todos.get(seeded.id)!!.version

        vm.initialize(seeded.id)
        awaitState(vm) { it.initialized && !it.loading && it.targetValid }
        vm.onTitleChange("试图修改")
        calendars.upsert(calendar("cal-readonly", "只读清单").copy(remoteReadonly = true))
        if (vm.state.value.canSave) {
            vm.save()
            val failed = awaitState(vm) { !it.saving && it.error != null }
            assertEquals("所选清单已不可用，请重新选择", failed.error)
        } else {
            // 若进入页面后先刷新，保存按钮已禁用；显式刷新验证目标失效。
            vm.refreshTargets()
            awaitState(vm) { !it.targetValid }
            assertFalse(vm.state.value.canSave)
        }
        val after = todos.get(seeded.id)!!
        assertEquals("只读任务", after.summary)
        assertEquals(icsBefore, after.icalendarData)
        assertEquals(versionBefore, after.version)
        assertEquals(outboxBefore, outbox.listAll().size)
        assertEquals(0, notified)
    }

    @Test
    fun `选择父任务锁定清单并可清除后切换`() {
        val parent = seedTodo(
            calendarId = "cal-a",
            uid = "todo-parent",
            summary = "父任务",
            id = "td-parent",
        )
        calendars.upsert(calendar("cal-b", "清单 B"))
        val vm = newVm()
        vm.initialize(null)
        awaitState(vm) { it.initialized && it.targetValid }

        vm.onParentUidChange(parent.uid)
        assertEquals("cal-a", vm.state.value.lockedParentCalendarId)
        assertFalse(vm.state.value.canSwitchCalendar)

        vm.onCalendarChange("cal-b")
        assertTrue(vm.state.value.error!!.contains("父任务"))
        assertEquals("cal-a", vm.state.value.calendarId)
        assertEquals("todo-parent", vm.state.value.parentUid)

        vm.onParentUidChange(null)
        assertNull(vm.state.value.lockedParentCalendarId)
        assertTrue(vm.state.value.canSwitchCalendar)
        vm.onCalendarChange("cal-b")
        val moved = awaitState(vm) { it.calendarId == "cal-b" && it.targetValid && !it.saving }
        assertNull(moved.error)
        assertTrue(moved.calendars.any { it.id == "cal-b" })
    }

    @Test
    fun `存在活跃父子关系的待办禁止跨清单移动`() {
        val parent = seedTodo("cal-a", "todo-parent-2", "父任务", "td-parent-2")
        seedTodo(
            calendarId = "cal-a",
            uid = "todo-child-2",
            summary = "子任务",
            id = "td-child-2",
            parentUid = parent.uid,
        )
        calendars.upsert(calendar("cal-b", "清单 B"))
        val vm = newVm()
        vm.initialize("td-child-2")
        val loaded = awaitState(vm) { it.initialized && !it.loading }
        assertTrue(loaded.hasActiveParentOrChild)
        assertFalse(loaded.canSwitchCalendar)
        assertEquals("cal-a", loaded.lockedParentCalendarId)
        vm.onCalendarChange("cal-b")
        assertTrue(vm.state.value.error.let { it != null && (it.contains("关联") || it.contains("父任务")) })
        assertEquals("cal-a", vm.state.value.calendarId)
    }

    @Test
    fun `同一世代恢复已编辑草稿，异世代恢复输入但丢弃旧目标`() {
        val vm = newVm()
        vm.initialize(null)
        awaitState(vm) { it.initialized && it.targetValid }
        vm.onTitleChange("恢复的标题")
        vm.onDescriptionChange("恢复的备注")
        vm.onPriorityChange(TodoPriorityLevel.LOW)
        val snapshotMap = vm.state.value.toDraftSnapshot().toPersistMap()
            .mapKeys { KEY_TODO_EDITOR_STATE_PREFIX + it.key }

        val restoredVm = TodoEditorViewModel(
            db,
            SavedStateHandle(snapshotMap),
            accounts,
            settings,
            coordinator,
            mutation,
        )
        restoredVm.initialize(null)
        val restored = awaitState(restoredVm) { it.initialized && !it.loading && it.targetValid }
        assertEquals("恢复的标题", restored.title)
        assertEquals("恢复的备注", restored.description)
        assertEquals(TodoPriorityLevel.LOW, restored.priority)
        assertEquals("cal-a", restored.calendarId)
        assertTrue(restored.targetValid)
        assertEquals(2, restored.accountGeneration)

        val staleMap = snapshotMap.toMutableMap().apply {
            put(KEY_TODO_EDITOR_STATE_PREFIX + "accountGeneration", "1")
        }
        val staleVm = TodoEditorViewModel(
            db,
            SavedStateHandle(staleMap.toMap()),
            accounts,
            settings,
            coordinator,
            mutation,
        )
        staleVm.initialize(null)
        val stale = awaitState(staleVm) { it.initialized && !it.loading && it.targetValid.not() }
        assertEquals("恢复的标题", stale.title)
        assertNull(stale.calendarId)
        assertNull(stale.accountGeneration)
        assertFalse(stale.targetValid)
        assertFalse(stale.canSave)
    }

    @Test
    fun `快捷草稿交接恢复字段及自定义提醒，已有快照优先`() {
        val handoff = TodoEditorDraftSnapshot(
            initialized = true, accountGeneration = 2, calendarId = "cal-a",
            title = "快捷标题", description = "  正文\n", dueMode = TodoDueMode.ALL_DAY,
            dueDate = LocalDate.of(2027, 1, 6), priority = TodoPriorityLevel.LOW,
            priorityModified = true, dueModified = true, reminder = TodoReminderOption.MIN_30,
            reminderPreset = TodoDefaultReminder.AT_DUE, reminderOverridden = true,
        ).toPersistMap()
        val vm = newVm()
        vm.initialize(null, handoff)
        val loaded = awaitState(vm) { it.initialized && !it.loading && it.targetValid }
        assertEquals("快捷标题", loaded.title)
        assertEquals("  正文\n", loaded.description)
        assertEquals(TodoPriorityLevel.LOW, loaded.priority)
        assertEquals(TodoReminderOption.MIN_30, loaded.reminder)
        assertTrue(loaded.reminderOverridden)
        assertEquals(listOf(VTodoReminder.BeforeDue(30)), buildTodoSaveDraft(loaded, loaded.title, null).reminders)

        val saved = loaded.toDraftSnapshot().copy(title = "已恢复的编辑").toPersistMap()
            .mapKeys { KEY_TODO_EDITOR_STATE_PREFIX + it.key }
        val restoredVm = newVm(SavedStateHandle(saved))
        restoredVm.initialize(null, handoff)
        val restored = awaitState(restoredVm) { it.initialized && !it.loading && it.targetValid }
        assertEquals("已恢复的编辑", restored.title)
        assertEquals(TodoReminderOption.MIN_30, restored.reminder)
    }

    @Test
    fun `默认清单失效时提示一次并可消费`() {
        runBlocking {
            settings.update { it.copy(defaultTodoCalendarId = "missing-cal") }
        }
        val vm = newVm()
        vm.initialize(null)
        val loaded = awaitState(vm) { it.initialized && !it.loading }
        assertNotNull(loaded.fallbackMessage)
        assertTrue(loaded.fallbackMessage!!.contains("清单 A") || loaded.fallbackMessage!!.contains("默认"))
        assertEquals("cal-a", loaded.calendarId)
        assertTrue(loaded.targetValid)
        vm.consumeFallback()
        assertNull(vm.state.value.fallbackMessage)
        assertEquals(true, vm.state.value.toDraftSnapshot().fallbackConsumed)
    }

    // ---------------------------------------------------------------- 工具

    private fun newVm(savedState: SavedStateHandle = SavedStateHandle()): TodoEditorViewModel =
        TodoEditorViewModel(db, savedState, accounts, settings, coordinator, mutation)

    private fun awaitState(
        vm: TodoEditorViewModel,
        timeoutMs: Long = 5_000,
        predicate: (TodoEditorUiState) -> Boolean,
    ): TodoEditorUiState = runBlocking {
        withTimeout(timeoutMs) { vm.state.first(predicate) }
    }

    private fun calendar(id: String, name: String): Calendar = Calendar(
        id = id,
        accountId = Account.SINGLE_ACCOUNT_ID,
        remoteUrl = "/$id/",
        displayName = name,
        remoteColor = null,
        localColor = null,
        isVisible = true,
        isLocalReadonly = false,
        remoteReadonly = false,
        supportsSyncToken = false,
        ctag = null,
        syncToken = null,
        sortOrder = 0,
        updatedAtMs = 0L,
        declaredComponents = Calendar.DeclaredComponents.VTODO_ONLY,
        eventsEnabled = false,
        todosEnabled = true,
        todoCompat = TodoCompat.ON,
    )

    private fun seedTodo(
        calendarId: String,
        uid: String,
        summary: String,
        id: String,
        priority: Int = 0,
        parentUid: String? = null,
        due: VTodoTime? = VTodoTime.AllDay(LocalDate.of(2027, 2, 10)),
    ) = run {
        val draft = VTodoDraft(
            summary = summary,
            status = "NEEDS-ACTION",
            priority = priority,
            parentUid = parentUid,
            due = due,
        )
        val ics = editor.create(draft, uid, fixedNow, zone)
        val index = editor.index(ics, uid, zone)
        val fields = TodoFields(
            summary = index.summary,
            description = index.description,
            status = index.status ?: "NEEDS-ACTION",
            percentComplete = index.percentComplete,
            priority = index.priority ?: 0,
            dtstartIsAllDay = false,
            dtstartEpochMs = index.startEpochMs,
            durationSpec = index.duration,
            dueIsAllDay = index.dueIsAllDay,
            dueEpochMs = index.effectiveDueEpochMs.takeIf { index.hasDue },
            dueDate = index.dueDate,
            effectiveDueEpochMs = index.effectiveDueEpochMs,
            timezoneId = index.timezoneId,
            isFloating = index.isFloating,
            completedAtMs = index.completedAtEpochMs,
            parentUid = index.parentUid,
            rrule = index.rrule,
            reminderMinutes = index.reminderMinutes,
        )
        todos.insertLocal(
            calendarId = calendarId,
            uid = uid,
            targetHref = "https://example.test/$calendarId/$uid.ics",
            icalendarData = ics,
            fields = fields,
            id = id,
        )
    }

    private data class SingleReminder(val reminder: VTodoReminder)

    private object NoopSyncEngine : SyncEngine {
        override suspend fun sync(credentials: CalDavCredentials, forceFullPull: Boolean): SyncReport = SyncReport()
    }

    private object emptyCredentials : CredentialStore {
        override fun get(): StoredCredentials? = null
        override fun save(credentials: StoredCredentials) = Unit
        override fun clear() = Unit
    }

    private class MemoryDb : SqlDatabase, SqlTx {
        private val connection = DriverManager.getConnection("jdbc:sqlite::memory:")
        private var affected = 0L

        init {
            exec("PRAGMA foreign_keys=ON")
        }

        @Synchronized
        override fun userVersion() = query("PRAGMA user_version") { it.long(0).toInt() }.single()
        @Synchronized
        override fun close() = connection.close()
        @Synchronized
        override fun changes() = affected

        @Synchronized
        override fun <T> transaction(block: (SqlTx) -> T): T {
            check(connection.autoCommit)
            connection.autoCommit = false
            try {
                return block(this).also { connection.commit() }
            } catch (e: Throwable) {
                connection.rollback()
                throw e
            } finally {
                connection.autoCommit = true
            }
        }

        @Synchronized
        override fun exec(sql: String, vararg args: Any?) {
            connection.prepareStatement(sql).use { stmt ->
                for ((index, arg) in args.withIndex()) {
                    stmt.setObject(index + 1, if (arg is Boolean) if (arg) 1 else 0 else arg)
                }
                stmt.execute()
                affected = stmt.updateCount.toLong().coerceAtLeast(0L)
            }
        }

        @Synchronized
        override fun execInsert(sql: String, vararg args: Any?): Long {
            exec(sql, *args)
            return query("SELECT last_insert_rowid()") { it.long(0) }.single()
        }

        @Synchronized
        override fun <T> query(sql: String, vararg args: Any?, map: (SqlRow) -> T): List<T> =
            connection.prepareStatement(sql).use { stmt ->
                for ((index, arg) in args.withIndex()) {
                    stmt.setObject(index + 1, if (arg is Boolean) if (arg) 1 else 0 else arg)
                }
                stmt.executeQuery().use { result ->
                    buildList { while (result.next()) add(map(Row(result))) }
                }
            }

        private class Row(private val result: ResultSet) : SqlRow {
            override fun long(i: Int) = result.getLong(i + 1)
            override fun string(i: Int): String = result.getString(i + 1)
            override fun isNull(i: Int) = result.getObject(i + 1) == null
            override fun double(i: Int) = result.getDouble(i + 1)
        }
    }
}
