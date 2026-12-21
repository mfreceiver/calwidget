package cn.vectory.calwidget.core.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 套件化同步开关：默认值与 [AppSettings.effectiveContactsSystemSyncEnabled] 的联动规则；以及 1.1.0 套件偏好的默认值与回落。 */
class AppSettingsSyncToggleTest {

    @Test
    fun `默认只开启日历服务器同步，通讯录与待办默认全部关闭`() {
        val settings = AppSettings()
        assertTrue(settings.calendarServerSyncEnabled)
        assertFalse(settings.contactsServerSyncEnabled)
        assertFalse(settings.contactsSystemSyncEnabled)
        assertFalse(settings.todosServerSyncEnabled)
        assertFalse(settings.effectiveContactsSystemSyncEnabled)
        assertEquals(AppSettings.DEFAULT, settings)
    }

    @Test
    fun `通讯录系统同步仅在服务器同步也开启时生效`() {
        for (server in listOf(false, true)) {
            for (system in listOf(false, true)) {
                val settings = AppSettings(contactsServerSyncEnabled = server, contactsSystemSyncEnabled = system)
                assertEquals("server=$server system=$system", server && system, settings.effectiveContactsSystemSyncEnabled)
            }
        }
        // 只打开系统同步开关而服务器同步仍关闭：不得单独生效
        assertFalse(AppSettings(contactsSystemSyncEnabled = true).effectiveContactsSystemSyncEnabled)
        assertTrue(AppSettings(contactsServerSyncEnabled = true, contactsSystemSyncEnabled = true).effectiveContactsSystemSyncEnabled)
    }

    @Test
    fun `copy 保留各同步开关且互不影响`() {
        val allOn = AppSettings(calendarServerSyncEnabled = false, contactsServerSyncEnabled = true, contactsSystemSyncEnabled = true, todosServerSyncEnabled = true)
        val copied = allOn.copy(showLunar = !allOn.showLunar, themeMode = ThemeMode.DARK)
        assertFalse(copied.calendarServerSyncEnabled)
        assertTrue(copied.contactsServerSyncEnabled)
        assertTrue(copied.contactsSystemSyncEnabled)
        assertTrue(copied.todosServerSyncEnabled)
        assertTrue(copied.effectiveContactsSystemSyncEnabled)

        // 待办开关与通讯录开关彼此独立
        val todosOnly = AppSettings.DEFAULT.copy(todosServerSyncEnabled = true)
        assertTrue(todosOnly.todosServerSyncEnabled)
        assertFalse(todosOnly.contactsServerSyncEnabled)
        assertFalse(todosOnly.effectiveContactsSystemSyncEnabled)
    }

    @Test
    fun `布尔同步开关恰为四个且没有日历的系统同步字段`() {
        // v1 不接入系统 CalendarProvider（见 REQUIREMENTS / DESIGN），日历只有服务器同步开关。
        val toggles = AppSettings::class.java.declaredFields
            .filter { it.type == java.lang.Boolean.TYPE && it.name.endsWith("SyncEnabled") }
            .map { it.name }
            .toSet()
        assertEquals(
            setOf("calendarServerSyncEnabled", "contactsServerSyncEnabled", "contactsSystemSyncEnabled", "todosServerSyncEnabled"),
            toggles,
        )
    }

    @Test
    fun `任一服务器类别从关闭变为开启时需要立即同步，关闭或不变时不需要`() {
        val base = AppSettings.DEFAULT
        // 默认日历已开启：仅打开通讯录或待办服务器同步算新开启
        assertTrue(base.copy(todosServerSyncEnabled = true).newlyEnabledServerCategory(base))
        assertTrue(base.copy(contactsServerSyncEnabled = true).newlyEnabledServerCategory(base))
        // 系统接管开关不参与：只切换它不触发同步
        assertFalse(base.copy(contactsSystemSyncEnabled = true).newlyEnabledServerCategory(base))
        // 关闭类别、无关设置变化：不触发
        assertFalse(AppSettings(calendarServerSyncEnabled = false).newlyEnabledServerCategory(base))
        assertFalse(base.copy(showLunar = false, themeMode = ThemeMode.DARK).newlyEnabledServerCategory(base))
        // 重新打开此前关闭的类别算新开启
        assertTrue(base.newlyEnabledServerCategory(AppSettings(calendarServerSyncEnabled = false)))
    }

    @Test
    fun `通讯录服务器同步或系统接管任一从关到开时需要立即补一次通讯录同步`() {
        val base = AppSettings.DEFAULT
        // 只打开服务器同步（接管未开）：新激活
        assertTrue(base.copy(contactsServerSyncEnabled = true).newlyActivatedContacts(base))
        // 服务器同步与系统接管同时打开：接管首次生效，新激活
        assertTrue(base.copy(contactsServerSyncEnabled = true, contactsSystemSyncEnabled = true).newlyActivatedContacts(base))
        // 服务器同步早已开启、此刻才打开系统接管：接管首次生效，新激活
        val serverOnly = base.copy(contactsServerSyncEnabled = true)
        assertTrue(serverOnly.copy(contactsSystemSyncEnabled = true).newlyActivatedContacts(serverOnly))
        // 只切系统接管开关但服务器同步仍关闭：接管未生效，不算激活
        assertFalse(base.copy(contactsSystemSyncEnabled = true).newlyActivatedContacts(base))
        // 一直开启、关闭、仅服务器同步开关其他类别：都不触发
        val takeoverOn = base.copy(contactsServerSyncEnabled = true, contactsSystemSyncEnabled = true)
        assertFalse(takeoverOn.newlyActivatedContacts(takeoverOn))
        assertFalse(base.newlyActivatedContacts(takeoverOn))
        assertFalse(serverOnly.newlyActivatedContacts(serverOnly))
        // 接管先关后开（服务器同步保持开启）：再次激活，须重新补一次系统同步
        assertTrue(takeoverOn.newlyActivatedContacts(serverOnly))
        // 接管关闭时先关服务器同步、再一并打开：接管重新生效，算激活
        assertTrue(takeoverOn.newlyActivatedContacts(base.copy(todosServerSyncEnabled = true)))
    }

    // ---- 1.1.0 套件偏好：默认值、枚举回落与 copy 保留 ----

    @Test
    fun `套件偏好默认值：无默认待办清单、不展开已完成、无待决意图、枚举均为首值`() {
        val settings = AppSettings.DEFAULT
        assertNull(settings.defaultTodoCalendarId)
        assertFalse(settings.todoCompletedExpanded)
        assertNull(settings.pendingTodoListCreate)
        assertEquals(TodoDefaultDue.NONE, settings.todoDefaultDue)
        assertEquals(TodoDefaultReminder.NONE, settings.todoDefaultReminder)
        assertEquals(TodoDefaultPriority.NONE, settings.todoDefaultPriority)
        assertEquals(TodoSortMode.DUE, settings.todoSort)
        assertEquals(ContactNameOrder.FN, settings.contactNameOrder)
        assertEquals(ContactSort.DISPLAY, settings.contactSort)
        assertEquals(AppSettings(), settings)
    }

    @Test
    fun `套件枚举存储键可往返`() {
        for (v in TodoDefaultDue.entries) assertEquals(v, TodoDefaultDue.fromStorageKey(v.storageKey))
        for (v in TodoDefaultReminder.entries) assertEquals(v, TodoDefaultReminder.fromStorageKey(v.storageKey))
        for (v in TodoDefaultPriority.entries) assertEquals(v, TodoDefaultPriority.fromStorageKey(v.storageKey))
        for (v in TodoSortMode.entries) assertEquals(v, TodoSortMode.fromStorageKey(v.storageKey))
        for (v in ContactNameOrder.entries) assertEquals(v, ContactNameOrder.fromStorageKey(v.storageKey))
        for (v in ContactSort.entries) assertEquals(v, ContactSort.fromStorageKey(v.storageKey))
        assertEquals(listOf("none", "today", "tomorrow"), TodoDefaultDue.entries.map { it.storageKey })
        assertEquals(listOf("none", "at_due"), TodoDefaultReminder.entries.map { it.storageKey })
        assertEquals(listOf("none", "high", "medium", "low"), TodoDefaultPriority.entries.map { it.storageKey })
        assertEquals(listOf("due", "priority"), TodoSortMode.entries.map { it.storageKey })
        assertEquals(listOf("fn", "family_first", "given_first"), ContactNameOrder.entries.map { it.storageKey })
        assertEquals(listOf("display", "family", "given"), ContactSort.entries.map { it.storageKey })
    }

    @Test
    fun `套件枚举未知或缺失键回落首值`() {
        assertEquals(TodoDefaultDue.NONE, TodoDefaultDue.fromStorageKey("nope"))
        assertEquals(TodoDefaultDue.NONE, TodoDefaultDue.fromStorageKey(null))
        assertEquals(TodoDefaultReminder.NONE, TodoDefaultReminder.fromStorageKey("nope"))
        assertEquals(TodoDefaultReminder.NONE, TodoDefaultReminder.fromStorageKey(null))
        assertEquals(TodoDefaultPriority.NONE, TodoDefaultPriority.fromStorageKey("nope"))
        assertEquals(TodoDefaultPriority.NONE, TodoDefaultPriority.fromStorageKey(null))
        assertEquals(TodoSortMode.DUE, TodoSortMode.fromStorageKey("nope"))
        assertEquals(TodoSortMode.DUE, TodoSortMode.fromStorageKey(null))
        assertEquals(ContactNameOrder.FN, ContactNameOrder.fromStorageKey("nope"))
        assertEquals(ContactNameOrder.FN, ContactNameOrder.fromStorageKey(null))
        assertEquals(ContactSort.DISPLAY, ContactSort.fromStorageKey("nope"))
        assertEquals(ContactSort.DISPLAY, ContactSort.fromStorageKey(null))
    }

    @Test
    fun `copy 保留套件偏好且与同步开关互不影响，可单独清空待决意图`() {
        val intent = PendingTodoListCreate("/dav/calendars/todo-abc/", "任务", 42L)
        val suite = AppSettings.DEFAULT.copy(
            defaultTodoCalendarId = "tasks",
            todoCompletedExpanded = true,
            pendingTodoListCreate = intent,
            todoDefaultDue = TodoDefaultDue.TODAY,
            todoDefaultReminder = TodoDefaultReminder.AT_DUE,
            todoDefaultPriority = TodoDefaultPriority.HIGH,
            todoSort = TodoSortMode.PRIORITY,
            contactNameOrder = ContactNameOrder.FAMILY_FIRST,
            contactSort = ContactSort.FAMILY,
        )
        val copied = suite.copy(todosServerSyncEnabled = true, showLunar = false)
        assertEquals("tasks", copied.defaultTodoCalendarId)
        assertTrue(copied.todoCompletedExpanded)
        assertEquals(intent, copied.pendingTodoListCreate)
        assertEquals(TodoDefaultDue.TODAY, copied.todoDefaultDue)
        assertEquals(TodoDefaultReminder.AT_DUE, copied.todoDefaultReminder)
        assertEquals(TodoDefaultPriority.HIGH, copied.todoDefaultPriority)
        assertEquals(TodoSortMode.PRIORITY, copied.todoSort)
        assertEquals(ContactNameOrder.FAMILY_FIRST, copied.contactNameOrder)
        assertEquals(ContactSort.FAMILY, copied.contactSort)
        assertFalse(suite.todosServerSyncEnabled)
        assertTrue(suite.showLunar)
        assertNull(suite.copy(pendingTodoListCreate = null).pendingTodoListCreate)
        assertNull(suite.copy(defaultTodoCalendarId = null).defaultTodoCalendarId)
    }

    @Test
    fun `待决意图按完整三元组比对，损坏意图（href 空串）与无意图是不同状态`() {
        val intent = PendingTodoListCreate("/dav/calendars/todo-abc/", "任务", 42L)
        assertEquals(intent, intent.copy())
        assertNotEquals(intent, intent.copy(href = ""))
        assertNotEquals(intent, intent.copy(name = "任务 2"))
        assertNotEquals(intent, intent.copy(createdAtMs = 43L))
        assertNotEquals(intent, PendingTodoListCreate("", "", 0L))
        assertEquals(PendingTodoListCreate("", "", 0L), PendingTodoListCreate("", "", 0L))
    }

    @Test
    fun `套件偏好变化不触发新开启同步判定`() {
        val base = AppSettings.DEFAULT
        val changed = base.copy(todoCompletedExpanded = true, todoSort = TodoSortMode.PRIORITY, todoDefaultDue = TodoDefaultDue.TODAY)
        assertFalse(changed.newlyEnabledServerCategory(base))
        assertFalse(changed.newlyActivatedContacts(base))
    }
}
