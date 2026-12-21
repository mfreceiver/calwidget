package cn.vectory.calwidget.ui.todos

import cn.vectory.calwidget.core.model.TodoDefaultReminder
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.LocalTime
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TodoDraftStateTest {

    private fun baseState(isNew: Boolean = true) = TodoEditorUiState(
        loading = false,
        initialized = true,
        todoId = if (isNew) null else "td-1",
        calendarId = if (isNew) null else "cal-original",
        calendars = emptyList(),
        title = "基线标题",
        description = "基线备注",
        dueMode = TodoDueMode.ALL_DAY,
        dueDate = LocalDate.of(2026, 12, 20),
        dueTime = LocalTime.of(18, 0),
        priority = TodoPriorityLevel.NONE,
        parentUid = if (isNew) null else "parent-base",
        lockedParentCalendarId = if (isNew) null else "cal-original",
        reminder = TodoReminderOption.NONE,
        reminderPreset = TodoDefaultReminder.AT_DUE,
        reminderOverridden = false,
        accountGeneration = 3,
        targetValid = true,
        fallbackMessage = "原默认清单不可用",
    )

    private fun fullState() = TodoEditorUiState(
        loading = false,
        initialized = true,
        todoId = "td-1",
        calendarId = "cal-2",
        title = "改后的标题",
        description = "改后的备注",
        dueMode = TodoDueMode.DATE_TIME,
        dueDate = LocalDate.of(2027, 1, 2),
        dueTime = LocalTime.of(9, 30),
        priority = TodoPriorityLevel.HIGH,
        priorityModified = true,
        dueModified = true,
        reminder = TodoReminderOption.MIN_10,
        reminderPreset = TodoDefaultReminder.AT_DUE,
        reminderOverridden = true,
        parentUid = "parent-2",
        lockedParentCalendarId = "cal-2",
        repeatFreq = TodoRepeatFreq.WEEKLY,
        repeatDays = setOf(DayOfWeek.MONDAY, DayOfWeek.WEDNESDAY),
        repeatEnd = TodoRepeatEnd.UNTIL,
        repeatCountText = "9",
        repeatUntil = LocalDate.of(2027, 3, 1),
        keepOriginalRrule = true,
        preserveOriginalAlarms = false,
        accountGeneration = 3,
        targetValid = true,
        fallbackMessage = null,
    )

    @Test
    fun `全字段快照往返保留用户输入与修改标记`() {
        val state = fullState()
        val map = state.toDraftSnapshot().toPersistMap()
        assertEquals(TODO_EDITOR_DRAFT_KEYS.toSet(), map.keys)

        val decoded = todoEditorDraftFromPersistMap(map)!!
        val merged = decoded.applyTo(baseState(isNew = false), currentAccountGeneration = 3)

        assertEquals("td-1", merged.todoId)
        assertEquals("改后的标题", merged.title)
        assertEquals("改后的备注", merged.description)
        assertEquals(TodoDueMode.DATE_TIME, merged.dueMode)
        assertEquals(LocalDate.of(2027, 1, 2), merged.dueDate)
        assertEquals(LocalTime.of(9, 30), merged.dueTime)
        assertEquals(TodoPriorityLevel.HIGH, merged.priority)
        assertTrue(merged.priorityModified)
        assertTrue(merged.dueModified)
        assertEquals(TodoReminderOption.MIN_10, merged.reminder)
        assertEquals(TodoDefaultReminder.AT_DUE, merged.reminderPreset)
        assertTrue(merged.reminderOverridden)
        assertEquals("cal-2", merged.calendarId)
        assertEquals("parent-2", merged.parentUid)
        assertEquals("cal-2", merged.lockedParentCalendarId)
        assertEquals(TodoRepeatFreq.WEEKLY, merged.repeatFreq)
        assertEquals(setOf(DayOfWeek.MONDAY, DayOfWeek.WEDNESDAY), merged.repeatDays)
        assertEquals(TodoRepeatEnd.UNTIL, merged.repeatEnd)
        assertEquals("9", merged.repeatCountText)
        assertEquals(LocalDate.of(2027, 3, 1), merged.repeatUntil)
        assertEquals(true, merged.keepOriginalRrule)
        assertEquals(false, merged.preserveOriginalAlarms)
        assertNull(merged.fallbackMessage)
    }

    @Test
    fun `未初始化和非严格布尔快照被拒绝`() {
        assertNull(todoEditorDraftFromPersistMap(emptyMap()))
        assertNull(todoEditorDraftFromPersistMap(mapOf("initialized" to "false")))
        assertNull(todoEditorDraftFromPersistMap(mapOf("initialized" to "TRUE")))
        assertNull(todoEditorDraftFromPersistMap(mapOf("initialized" to "1")))
        assertNull(todoEditorDraftFromPersistMap(mapOf("title" to "x")))
        assertEquals(
            true,
            todoEditorDraftFromPersistMap(mapOf("initialized" to "true"))!!.initialized,
        )
    }

    @Test
    fun `未知枚举和损坏字段安全回落且不覆盖基线可空字段`() {
        val map = mapOf(
            "initialized" to "true",
            "accountGeneration" to "not-an-int",
            "todoId" to "td-1",
            "calendarId" to "",
            "title" to "",
            "description" to "",
            "dueMode" to "BROKEN_MODE",
            "dueDate" to "2026-99-99",
            "dueTime" to "25:99",
            "priority" to "BROKEN_PRIORITY",
            "priorityModified" to "yes",
            "dueModified" to "TRUE",
            "reminder" to "BROKEN_REMINDER",
            "reminderPreset" to "unknown-preset",
            "reminderOverridden" to "nope",
            "parentUid" to "",
            "repeatFreq" to "BROKEN_FREQ",
            "repeatDays" to "MONDAY,BROKEN,FRIDAY",
            "repeatEnd" to "BROKEN_END",
            "repeatCountText" to "",
            "repeatUntil" to "bad",
            "keepOriginalRrule" to "maybe",
            "preserveOriginalAlarms" to "TRUE",
            // 故意缺少 fallbackConsumed：旧载荷按已消费处理
        )
        val snapshot = todoEditorDraftFromPersistMap(map)!!
        assertNull(snapshot.accountGeneration)
        assertEquals("", snapshot.title)
        assertEquals(TodoDueMode.NONE, snapshot.dueMode)
        assertNull(snapshot.dueDate)
        assertNull(snapshot.dueTime)
        assertEquals(TodoPriorityLevel.NONE, snapshot.priority)
        assertEquals(false, snapshot.priorityModified)
        assertEquals(false, snapshot.dueModified)
        assertEquals(TodoReminderOption.NONE, snapshot.reminder)
        assertEquals(TodoDefaultReminder.NONE, snapshot.reminderPreset)
        assertEquals(false, snapshot.reminderOverridden)
        assertNull(snapshot.parentUid)
        assertNull(snapshot.repeatFreq)
        assertEquals(setOf(DayOfWeek.MONDAY, DayOfWeek.FRIDAY), snapshot.repeatDays)
        assertNull(snapshot.repeatEnd)
        assertNull(snapshot.repeatCountText)
        assertNull(snapshot.repeatUntil)
        assertNull(snapshot.keepOriginalRrule)
        assertNull(snapshot.preserveOriginalAlarms)
        assertEquals(true, snapshot.fallbackConsumed)

        val base = baseState(isNew = false)
        val merged = snapshot.applyTo(base, currentAccountGeneration = 3)
        assertEquals(base.dueDate, merged.dueDate)
        assertEquals(base.dueTime, merged.dueTime)
        assertEquals(base.repeatCountText, merged.repeatCountText)
        assertEquals(base.repeatUntil, merged.repeatUntil)
        assertEquals("缺世代时编辑保留基线父任务", "parent-base", merged.parentUid)
        assertEquals("缺世代时编辑保留基线目标", "cal-original", merged.calendarId)
        assertNull("旧载荷默认已消费提示", merged.fallbackMessage)
    }

    @Test
    fun `缺少 reminderPreset 的旧快照按 NONE 回落且旧载荷不重复提示`() {
        val map = mapOf(
            "initialized" to "true",
            "todoId" to "td-1",
            "accountGeneration" to "3",
            "title" to "旧草稿",
            "calendarId" to "cal-original",
        )
        val snapshot = todoEditorDraftFromPersistMap(map)!!
        assertEquals(TodoDefaultReminder.NONE, snapshot.reminderPreset)
        val base = baseState(isNew = false)
        val merged = snapshot.applyTo(base, currentAccountGeneration = 3)
        assertEquals("旧草稿", merged.title)
        assertNull("缺少 fallbackConsumed 的旧载荷按已消费处理，避免重复提示", merged.fallbackMessage)
        assertEquals("cal-original", merged.calendarId)
    }

    @Test
    fun `todoId 不匹配的快照被忽略`() {
        val snapshot = fullState().toDraftSnapshot().copy(todoId = "other-todo")
        val base = baseState(isNew = false)
        assertEquals(base, snapshot.applyTo(base, currentAccountGeneration = 3))
    }

    @Test
    fun `账户世代变化时新建草稿清空目标与父任务且要求重新选择`() {
        val snapshot = fullState().toDraftSnapshot().copy(
            todoId = null,
            accountGeneration = 2,
            calendarId = "cal-old-account",
            parentUid = "old-parent",
        )
        val merged = snapshot.applyTo(baseState(isNew = true), currentAccountGeneration = 3)
        assertEquals("改后的标题", merged.title)
        assertNull(merged.calendarId)
        assertNull(merged.parentUid)
        // applyTo 只合并非目标字段；调用方 applyRestoredSnapshot 会在世代不符时把有效世代置空。
        assertEquals(3, merged.accountGeneration)
    }

    @Test
    fun `账户世代变化时编辑草稿保留原记录目标与父任务但清除新目标选择`() {
        val snapshot = fullState().toDraftSnapshot().copy(
            accountGeneration = 2,
            calendarId = "cal-moved-before-generation-change",
            parentUid = "parent-moved",
        )
        val base = baseState(isNew = false)
        val merged = snapshot.applyTo(base, currentAccountGeneration = 3)
        assertEquals("改后的标题", merged.title)
        assertEquals("cal-original", merged.calendarId)
        assertEquals("parent-base", merged.parentUid)
        assertEquals("父任务仍保留时锁回基线清单", "cal-original", merged.lockedParentCalendarId)
    }

    @Test
    fun `未消费的 fallback 在恢复时保留_消费后不再复活`() {
        val base = baseState(isNew = true)
        val unconsumed = fullState().toDraftSnapshot().copy(
            todoId = null,
            accountGeneration = 3,
            calendarId = "cal-2",
            fallbackConsumed = false,
        )
        val merged = unconsumed.applyTo(base, currentAccountGeneration = 3)
        assertEquals("原默认清单不可用", merged.fallbackMessage)
        val consumed = unconsumed.copy(fallbackConsumed = true).applyTo(base, currentAccountGeneration = 3)
        assertNull(consumed.fallbackMessage)
        // toDraftSnapshot 以 fallbackMessage == null 判定已消费
        assertEquals(false, base.toDraftSnapshot().fallbackConsumed)
    }

    @Test
    fun `快照不含凭据原 ICS 或账户资料且只存约定键`() {
        val map = fullState().toDraftSnapshot().toPersistMap()
        assertEquals(TODO_EDITOR_DRAFT_KEYS.toSet(), map.keys)
        assertTrue(map.values.none { it.contains("BEGIN:VCALENDAR") || it.contains("password") })
    }
}
