package cn.vectory.calwidget.data.settings

import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.mutablePreferencesOf
import androidx.datastore.preferences.core.stringPreferencesKey
import cn.vectory.calwidget.core.domain.AllDayDurationOption
import cn.vectory.calwidget.core.domain.QuickDurationOption
import cn.vectory.calwidget.core.model.AppSettings
import cn.vectory.calwidget.core.model.ContactNameOrder
import cn.vectory.calwidget.core.model.ContactSort
import cn.vectory.calwidget.core.model.PendingTodoListCreate
import cn.vectory.calwidget.core.model.ReminderSpec
import cn.vectory.calwidget.core.model.ThemeMode
import cn.vectory.calwidget.core.model.TodoDefaultDue
import cn.vectory.calwidget.core.model.TodoDefaultPriority
import cn.vectory.calwidget.core.model.TodoDefaultReminder
import cn.vectory.calwidget.core.model.TodoSortMode
import cn.vectory.calwidget.core.model.WeekStart
import cn.vectory.calwidget.core.sync.SyncIssue
import cn.vectory.calwidget.core.sync.SyncIssueKind
import cn.vectory.calwidget.core.sync.SyncPhase
import cn.vectory.calwidget.core.sync.SyncReport
import cn.vectory.calwidget.core.sync.SyncSeverity
import cn.vectory.calwidget.core.sync.SyncSource
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.time.LocalTime

class SettingsCodecTest {
    @Test
    fun `空偏好解码为默认设置`() {
        assertEquals(AppSettings.DEFAULT, SettingsCodec.decode(mutablePreferencesOf()))
    }

    @Test
    fun `全部字段往返一致`() {
        val settings = AppSettings(
            defaultCalendarId = "cal-1",
            defaultDuration = QuickDurationOption.MIN_45,
            defaultAllDayDuration = AllDayDurationOption.DAY_3,
            timedReminderMinutes = 30,
            allDayReminder = ReminderSpec.AllDayAt(-1, LocalTime.of(21, 0)),
            showLunar = false,
            weekStart = WeekStart.SUNDAY,
            themeMode = ThemeMode.DARK,
            dynamicColor = true,
            calendarServerSyncEnabled = false,
            contactsServerSyncEnabled = true,
            contactsSystemSyncEnabled = true,
            todosServerSyncEnabled = true,
            defaultTodoCalendarId = "tasks",
            todoCompletedExpanded = true,
            pendingTodoListCreate = PendingTodoListCreate("/dav/calendars/todo-abc/", "任务", 1_700_000_000_000L),
            todoDefaultDue = TodoDefaultDue.TOMORROW,
            todoDefaultReminder = TodoDefaultReminder.AT_DUE,
            todoDefaultPriority = TodoDefaultPriority.HIGH,
            todoSort = TodoSortMode.PRIORITY,
            contactNameOrder = ContactNameOrder.GIVEN_FIRST,
            contactSort = ContactSort.FAMILY,
        )
        assertTrue(settings.effectiveContactsSystemSyncEnabled)
        val prefs = mutablePreferencesOf()
        SettingsCodec.encode(prefs, settings)
        assertTrue(prefs[booleanPreferencesKey("calendar_server_sync_enabled")] == false)
        assertTrue(prefs[booleanPreferencesKey("contacts_server_sync_enabled")] == true)
        assertTrue(prefs[booleanPreferencesKey("contacts_system_sync_enabled")] == true)
        assertTrue(prefs[booleanPreferencesKey("todos_server_sync_enabled")] == true)
        assertEquals("tasks", prefs[stringPreferencesKey("default_todo_calendar_id")])
        assertTrue(prefs[booleanPreferencesKey("todo_completed_expanded")] == true)
        assertEquals("tomorrow", prefs[stringPreferencesKey("todo_default_due")])
        assertEquals("at_due", prefs[stringPreferencesKey("todo_default_reminder")])
        assertEquals("high", prefs[stringPreferencesKey("todo_default_priority")])
        assertEquals("priority", prefs[stringPreferencesKey("todo_sort")])
        assertEquals("given_first", prefs[stringPreferencesKey("contact_name_order")])
        assertEquals("family", prefs[stringPreferencesKey("contact_sort")])
        assertEquals(settings, SettingsCodec.decode(prefs))
    }

    @Test
    fun `不提醒与未选默认日历编码为缺省`() {
        val prefs = mutablePreferencesOf()
        SettingsCodec.encode(prefs, AppSettings(timedReminderMinutes = null, allDayReminder = null))
        val decoded = SettingsCodec.decode(prefs)
        assertNull(decoded.timedReminderMinutes)
        assertNull(decoded.allDayReminder)
        assertNull(decoded.defaultCalendarId)
        assertNull(decoded.defaultTodoCalendarId)
        assertFalse(prefs.asMap().containsKey(stringPreferencesKey("default_todo_calendar_id")))
    }

    @Test
    fun `非法取值回落默认`() {
        assertEquals(null, SettingsCodec.decodeTimedReminder("garbage"))
        assertEquals(0, SettingsCodec.decodeTimedReminder("on_time"))
        assertEquals(60, SettingsCodec.decodeTimedReminder("minutes:60"))
        assertEquals(ReminderSpec.AllDayAt(0, LocalTime.of(9, 0)), SettingsCodec.decodeAllDayReminder("same_day_0900"))
        assertNull(SettingsCodec.decodeAllDayReminder("custom:x:y"))
        assertEquals(ThemeMode.SYSTEM, ThemeMode.fromStorageKey("nope"))
        assertEquals(WeekStart.MONDAY, WeekStart.fromStorageKey(null))
    }

    // ---- 1.1.0 套件偏好：旧设置（无新键）读取为默认；新枚举键非法时回落首值；空白默认待办清单 ID 视为未选择 ----

    @Test
    fun `旧设置没有新键时套件偏好全部读取为默认`() {
        val prefs = mutablePreferencesOf(
            stringPreferencesKey("default_calendar_id") to "cal-1",
            booleanPreferencesKey("todos_server_sync_enabled") to true,
        )
        val decoded = SettingsCodec.decode(prefs)
        assertEquals("cal-1", decoded.defaultCalendarId)
        assertTrue(decoded.todosServerSyncEnabled)
        assertNull(decoded.defaultTodoCalendarId)
        assertFalse(decoded.todoCompletedExpanded)
        assertNull(decoded.pendingTodoListCreate)
        assertEquals(TodoDefaultDue.NONE, decoded.todoDefaultDue)
        assertEquals(TodoDefaultReminder.NONE, decoded.todoDefaultReminder)
        assertEquals(TodoDefaultPriority.NONE, decoded.todoDefaultPriority)
        assertEquals(TodoSortMode.DUE, decoded.todoSort)
        assertEquals(ContactNameOrder.FN, decoded.contactNameOrder)
        assertEquals(ContactSort.DISPLAY, decoded.contactSort)
        assertEquals(AppSettings.DEFAULT.copy(defaultCalendarId = "cal-1", todosServerSyncEnabled = true), decoded)
    }

    @Test
    fun `套件枚举键按存储值解码，非法值回落首值`() {
        val stored = mutablePreferencesOf(
            stringPreferencesKey("todo_default_due") to "tomorrow",
            stringPreferencesKey("todo_default_reminder") to "at_due",
            stringPreferencesKey("todo_default_priority") to "low",
            stringPreferencesKey("todo_sort") to "priority",
            stringPreferencesKey("contact_name_order") to "family_first",
            stringPreferencesKey("contact_sort") to "given",
        )
        val decoded = SettingsCodec.decode(stored)
        assertEquals(TodoDefaultDue.TOMORROW, decoded.todoDefaultDue)
        assertEquals(TodoDefaultReminder.AT_DUE, decoded.todoDefaultReminder)
        assertEquals(TodoDefaultPriority.LOW, decoded.todoDefaultPriority)
        assertEquals(TodoSortMode.PRIORITY, decoded.todoSort)
        assertEquals(ContactNameOrder.FAMILY_FIRST, decoded.contactNameOrder)
        assertEquals(ContactSort.GIVEN, decoded.contactSort)
        val corrupted = mutablePreferencesOf(
            stringPreferencesKey("todo_default_due") to "next_week",
            stringPreferencesKey("todo_default_reminder") to "yes",
            stringPreferencesKey("todo_default_priority") to "urgent",
            stringPreferencesKey("todo_sort") to "name",
            stringPreferencesKey("contact_name_order") to "last_first",
            stringPreferencesKey("contact_sort") to "phone",
        )
        val fallback = SettingsCodec.decode(corrupted)
        assertEquals(TodoDefaultDue.NONE, fallback.todoDefaultDue)
        assertEquals(TodoDefaultReminder.NONE, fallback.todoDefaultReminder)
        assertEquals(TodoDefaultPriority.NONE, fallback.todoDefaultPriority)
        assertEquals(TodoSortMode.DUE, fallback.todoSort)
        assertEquals(ContactNameOrder.FN, fallback.contactNameOrder)
        assertEquals(ContactSort.DISPLAY, fallback.contactSort)
    }

    @Test
    fun `默认待办清单 ID 空白在解码时视为未选择`() {
        assertNull(SettingsCodec.decode(mutablePreferencesOf(stringPreferencesKey("default_todo_calendar_id") to "   ")).defaultTodoCalendarId)
        assertNull(SettingsCodec.decode(mutablePreferencesOf(stringPreferencesKey("default_todo_calendar_id") to "")).defaultTodoCalendarId)
        // 契约：encode 只按 null 删键，非 null 原样落盘；空串往返后仍读作未选择
        val encoded = mutablePreferencesOf()
        SettingsCodec.encode(encoded, AppSettings(defaultTodoCalendarId = "  "))
        assertEquals("  ", encoded[stringPreferencesKey("default_todo_calendar_id")])
        assertNull(SettingsCodec.decode(encoded).defaultTodoCalendarId)
        SettingsCodec.encode(encoded, AppSettings(defaultTodoCalendarId = "tasks"))
        assertEquals("tasks", SettingsCodec.decode(encoded).defaultTodoCalendarId)
        SettingsCodec.encode(encoded, AppSettings(defaultTodoCalendarId = null))
        assertFalse(encoded.asMap().containsKey(stringPreferencesKey("default_todo_calendar_id")))
    }

    // ---- 待决「新建待办清单」意图：三键全缺才是无意图；损坏意图只提示核对 ----

    private val pendingHrefKey = stringPreferencesKey("pending_todo_list_create_href")
    private val pendingNameKey = stringPreferencesKey("pending_todo_list_create_name")
    private val pendingAtKey = longPreferencesKey("pending_todo_list_create_created_at_ms")

    private fun pendingKeysPresent(prefs: androidx.datastore.preferences.core.Preferences): Set<String> =
        prefs.asMap().keys.filter { it.name.startsWith("pending_todo_list_create_") }.map { it.name }.toSet()

    @Test
    fun `待决意图三键全缺才是无意图`() {
        assertNull(SettingsCodec.decode(mutablePreferencesOf()).pendingTodoListCreate)
        val prefs = mutablePreferencesOf()
        SettingsCodec.encode(prefs, AppSettings.DEFAULT)
        assertNull(SettingsCodec.decode(prefs).pendingTodoListCreate)
        assertEquals(emptySet<String>(), pendingKeysPresent(prefs))
    }

    @Test
    fun `待决意图完整三元组往返一致`() {
        val intent = PendingTodoListCreate("/dav/calendars/todo-abc/", "任务", 1_700_000_000_000L)
        val prefs = mutablePreferencesOf()
        SettingsCodec.encode(prefs, AppSettings.DEFAULT.copy(pendingTodoListCreate = intent))
        assertEquals("/dav/calendars/todo-abc/", prefs[pendingHrefKey])
        assertEquals("任务", prefs[pendingNameKey])
        assertEquals(1_700_000_000_000L, prefs[pendingAtKey])
        assertEquals(intent, SettingsCodec.decode(prefs).pendingTodoListCreate)
    }

    @Test
    fun `意图只有 href 时 name 与 createdAtMs 取缺省`() {
        val prefs = mutablePreferencesOf(pendingHrefKey to "/dav/x/")
        assertEquals(PendingTodoListCreate("/dav/x/", "", 0L), SettingsCodec.decode(prefs).pendingTodoListCreate)
    }

    @Test
    fun `损坏意图：href 缺失但 name 或 createdAtMs 残留时解码为 href 空串的非空对象，不当作无意图`() {
        val nameOnly = mutablePreferencesOf(pendingNameKey to "任务")
        assertEquals(PendingTodoListCreate("", "", 0L), SettingsCodec.decode(nameOnly).pendingTodoListCreate)
        val atOnly = mutablePreferencesOf(pendingAtKey to 7L)
        assertEquals(PendingTodoListCreate("", "", 0L), SettingsCodec.decode(atOnly).pendingTodoListCreate)
        val both = mutablePreferencesOf(pendingNameKey to "任务", pendingAtKey to 7L)
        assertEquals(PendingTodoListCreate("", "", 0L), SettingsCodec.decode(both).pendingTodoListCreate)
    }

    @Test
    fun `确认后清空意图会移除三键`() {
        val prefs = mutablePreferencesOf()
        SettingsCodec.encode(prefs, AppSettings.DEFAULT.copy(pendingTodoListCreate = PendingTodoListCreate("/dav/x/", "x", 1L)))
        assertEquals(setOf(pendingHrefKey.name, pendingNameKey.name, pendingAtKey.name), pendingKeysPresent(prefs))
        SettingsCodec.encode(prefs, AppSettings.DEFAULT)
        assertEquals(emptySet<String>(), pendingKeysPresent(prefs))
        assertNull(SettingsCodec.decode(prefs).pendingTodoListCreate)
    }

    // ---- compareAndSetPending：同一次更新内比对完整三元组 ----

    @Test
    fun `compareAndSetPending 命中：当前意图与 expected 完整三元组一致才写入 next`() {
        val prefs = mutablePreferencesOf()
        val intent = PendingTodoListCreate("/dav/a/", "A", 1L)
        val next = PendingTodoListCreate("/dav/b/", "B", 2L)
        // 无意图 → 登记新意图
        assertTrue(SettingsCodec.compareAndSetPending(prefs, null, intent))
        assertEquals(intent, SettingsCodec.decode(prefs).pendingTodoListCreate)
        // 完整三元组一致 → 置换
        assertTrue(SettingsCodec.compareAndSetPending(prefs, intent, next))
        assertEquals(next, SettingsCodec.decode(prefs).pendingTodoListCreate)
    }

    @Test
    fun `compareAndSetPending 命中时只触碰三个意图键，其他设置保持不变`() {
        val intent = PendingTodoListCreate("/dav/a/", "A", 1L)
        val next = PendingTodoListCreate("/dav/b/", "B", 2L)
        val prefs = mutablePreferencesOf()
        SettingsCodec.encode(prefs, AppSettings.DEFAULT.copy(showLunar = false, todoDefaultDue = TodoDefaultDue.TODAY, pendingTodoListCreate = intent))
        assertTrue(SettingsCodec.compareAndSetPending(prefs, intent, next))
        assertEquals(
            AppSettings.DEFAULT.copy(showLunar = false, todoDefaultDue = TodoDefaultDue.TODAY, pendingTodoListCreate = next),
            SettingsCodec.decode(prefs),
        )
    }

    @Test
    fun `compareAndSetPending 不命中：三元组任一字段不同或 expected 为 null 时都不写入`() {
        val intent = PendingTodoListCreate("/dav/a/", "A", 1L)
        val next = PendingTodoListCreate("/dav/b/", "B", 2L)
        val stale = listOf(
            null,
            intent.copy(href = "/dav/other/"),
            intent.copy(name = "B"),
            intent.copy(createdAtMs = 2L),
            PendingTodoListCreate("", "", 0L),
        )
        for (expected in stale) {
            val prefs = mutablePreferencesOf()
            SettingsCodec.encode(prefs, AppSettings.DEFAULT.copy(pendingTodoListCreate = intent))
            val before = prefs.asMap().toMap()
            assertFalse("expected=$expected", SettingsCodec.compareAndSetPending(prefs, expected, next))
            assertEquals("expected=$expected", before, prefs.asMap().toMap())
            assertEquals(intent, SettingsCodec.decode(prefs).pendingTodoListCreate)
        }
    }

    @Test
    fun `compareAndSetPending 清空：expected 命中后传 null 移除三键，重复清空幂等`() {
        val intent = PendingTodoListCreate("/dav/a/", "A", 1L)
        val prefs = mutablePreferencesOf()
        SettingsCodec.encode(prefs, AppSettings.DEFAULT.copy(pendingTodoListCreate = intent))
        assertTrue(SettingsCodec.compareAndSetPending(prefs, intent, null))
        assertEquals(emptySet<String>(), pendingKeysPresent(prefs))
        assertNull(SettingsCodec.decode(prefs).pendingTodoListCreate)
        assertTrue(SettingsCodec.compareAndSetPending(prefs, null, null))
        assertFalse(SettingsCodec.compareAndSetPending(prefs, intent, null))
    }

    @Test
    fun `损坏意图不会被当作无意图覆盖：expected=null 时不命中，按损坏值比对才能清空`() {
        // 契约：损坏意图统一解码为 PendingTodoListCreate("", "", 0L)（不携带残留的 name / createdAtMs），与 null 是不同状态
        val prefs = mutablePreferencesOf(pendingNameKey to "任务", pendingAtKey to 5L)
        val corrupted = PendingTodoListCreate("", "", 0L)
        assertEquals(corrupted, SettingsCodec.decode(prefs).pendingTodoListCreate)
        assertFalse(SettingsCodec.compareAndSetPending(prefs, null, PendingTodoListCreate("/dav/new/", "新", 9L)))
        assertEquals(corrupted, SettingsCodec.decode(prefs).pendingTodoListCreate)
        assertFalse(SettingsCodec.compareAndSetPending(prefs, PendingTodoListCreate("", "任务", 5L), null))
        assertTrue(SettingsCodec.compareAndSetPending(prefs, corrupted, null))
        assertEquals(emptySet<String>(), pendingKeysPresent(prefs))
        assertNull(SettingsCodec.decode(prefs).pendingTodoListCreate)
    }

    // ---- 服务器同步开关：缺省保留 0.7.2 行为；通讯录系统同步依赖通讯录服务器同步，编解码两侧都强制联动 ----

    @Test
    fun `同步开关键缺失时按旧版缺省解码`() {
        val decoded = SettingsCodec.decode(mutablePreferencesOf())
        assertTrue(decoded.calendarServerSyncEnabled)
        assertFalse(decoded.contactsServerSyncEnabled)
        assertFalse(decoded.contactsSystemSyncEnabled)
        assertFalse(decoded.effectiveContactsSystemSyncEnabled)
        assertFalse(decoded.todosServerSyncEnabled)
    }

    @Test
    fun `解码时通讯录服务器同步已关闭则联动清除系统同步`() {
        // 存储里残留 system = true（旧版本或其他写入方），但服务器同步已关：必须解码为关闭
        val prefs = mutablePreferencesOf(
            booleanPreferencesKey("contacts_server_sync_enabled") to false,
            booleanPreferencesKey("contacts_system_sync_enabled") to true,
        )
        val decoded = SettingsCodec.decode(prefs)
        assertFalse(decoded.contactsServerSyncEnabled)
        assertFalse(decoded.contactsSystemSyncEnabled)
        assertFalse(decoded.effectiveContactsSystemSyncEnabled)
    }

    @Test
    fun `编码时通讯录服务器同步已关闭则联动落盘清除系统同步`() {
        val prefs = mutablePreferencesOf()
        SettingsCodec.encode(prefs, AppSettings(contactsServerSyncEnabled = false, contactsSystemSyncEnabled = true))
        assertTrue(prefs[booleanPreferencesKey("contacts_server_sync_enabled")] == false)
        assertTrue(prefs[booleanPreferencesKey("contacts_system_sync_enabled")] == false)
        assertFalse(SettingsCodec.decode(prefs).contactsSystemSyncEnabled)
    }

    @Test
    fun `联动只向下关闭不会把未开启的系统同步打开`() {
        val prefs = mutablePreferencesOf(booleanPreferencesKey("contacts_server_sync_enabled") to true)
        val decoded = SettingsCodec.decode(prefs)
        assertTrue(decoded.contactsServerSyncEnabled)
        assertFalse(decoded.contactsSystemSyncEnabled)
        assertFalse(decoded.effectiveContactsSystemSyncEnabled)
    }

    @Test
    fun `诊断编码合并和限制条数且忽略敏感错误文本`() {
        val prefs = mutablePreferencesOf()
        val secret = "password=private Authorization: Basic test https://user:pass@host.invalid/?token=abc SUMMARY:事件"
        val repeated = SyncIssue(SyncPhase.PULL, SyncIssueKind.SERVER, httpStatus = 503)
        val report = SyncReport(
            errors = listOf(secret),
            issues = listOf(repeated, repeated.copy(count = 3)) +
                SyncIssueKind.entries.map { SyncIssue(SyncPhase.PUSH, it) },
        )
        SettingsCodec.encodeSync(prefs, 1000, SyncSource.HOURLY, report)
        val diag = SettingsCodec.decodeSync(prefs)
        assertEquals(1000L, diag.attemptMs)
        assertNull(diag.successMs)
        assertEquals(SyncSource.HOURLY, diag.source)
        assertEquals(5, diag.issues.size)
        assertTrue(diag.requiresCredentials)
        assertEquals(repeated.copy(count = 4), diag.issues.first { it.kind == SyncIssueKind.SERVER && it.phase == SyncPhase.PULL })
        assertFalse(prefs.asMap().values.joinToString().contains("token="))
        assertTrue(prefs[SettingsCodec.KEY_LAST_SYNC_PROBLEMS] == true)
    }

    @Test
    fun `旧结果兼容与成功覆盖失败`() {
        val prefs = mutablePreferencesOf(SettingsCodec.KEY_LAST_SYNC_MS to 100L, SettingsCodec.KEY_LAST_SYNC_PROBLEMS to true)
        assertTrue(SettingsCodec.decodeSync(prefs).legacyFailure)
        assertNull(SettingsCodec.decodeSync(prefs).successMs)
        val notice = SyncIssue(SyncPhase.DISCOVERY, SyncIssueKind.DISCOVERY_PATH, SyncSeverity.NOTICE)
        SettingsCodec.encodeSync(prefs, 200L, SyncSource.FOREGROUND, SyncReport(issues = listOf(notice)))
        val success = SettingsCodec.decodeSync(prefs)
        assertEquals(200L, success.successMs)
        assertEquals(listOf(notice), success.issues)
        assertFalse(success.hasProblems)
        assertFalse(success.legacyFailure)
        SettingsCodec.clearSync(prefs, keepSuccess = true)
        assertEquals(200L, SettingsCodec.decodeSync(prefs).successMs)
        assertNull(SettingsCodec.decodeSync(prefs).attemptMs)
        assertTrue(SettingsCodec.decodeSync(prefs).issues.isEmpty())
        SettingsCodec.clearSync(prefs)
        assertEquals(SyncDiagnostics(), SettingsCodec.decodeSync(prefs))
    }
}
