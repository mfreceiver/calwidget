package cn.vectory.calwidget.core.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime

/**
 * 待办清单纯策略（DESIGN §14.3 / §14.6）：组件授权矩阵、候选过滤与排序、默认清单解析、新草稿预填。
 */
class TodoListPolicyTest {

    private val zone: ZoneId = ZoneId.of("Asia/Shanghai")

    private fun cal(
        id: String,
        declared: Calendar.DeclaredComponents = Calendar.DeclaredComponents.VTODO_ONLY,
        accountId: String = "acc",
        visible: Boolean = true,
        localReadonly: Boolean = false,
        remoteReadonly: Boolean = false,
        remoteMissing: Boolean = false,
        todosEnabled: Boolean = true,
        compat: TodoCompat = TodoCompat.ON,
        sortOrder: Int = 0,
    ) = Calendar(
        id = id,
        accountId = accountId,
        remoteUrl = "/dav/$id/",
        displayName = id,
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
        declaredComponents = declared,
        eventsEnabled = false,
        todosEnabled = todosEnabled,
        todoCompat = compat,
        remoteMissing = remoteMissing,
    )

    private val syncOn: AppSettings get() = AppSettings.DEFAULT.copy(todosServerSyncEnabled = true)

    private fun at(hour: Int, minute: Int, second: Int = 0): ZonedDateTime =
        ZonedDateTime.of(2026, 12, 21, hour, minute, second, 0, zone)

    // ---- isIndependent ----

    @Test
    fun `仅明确声明仅 VTODO 的集合是独立待办清单`() {
        assertEquals(
            listOf(Calendar.DeclaredComponents.VTODO_ONLY),
            Calendar.DeclaredComponents.entries.filter { TodoListPolicy.isIndependent(it) },
        )
    }

    // ---- allowsUse 授权矩阵 ----

    @Test
    fun `VTODO_ONLY 独立集合不受兼容状态影响，新建与既有待办均可用`() {
        for (compat in TodoCompat.entries) {
            val row = cal("tasks", Calendar.DeclaredComponents.VTODO_ONLY, compat = compat)
            assertTrue("newTask $compat", TodoListPolicy.allowsUse(row, true))
            assertTrue("existing $compat", TodoListPolicy.allowsUse(row, false))
        }
    }

    @Test
    fun `混合与声明缺失集合：显式兼容可新建，LEGACY 只放行既有待办，OFF 全拒`() {
        val mixed = listOf(Calendar.DeclaredComponents.BOTH, Calendar.DeclaredComponents.VTODO_MIXED, Calendar.DeclaredComponents.ABSENT)
        for (declared in mixed) {
            for (compat in TodoCompat.entries) {
                val row = cal("c", declared, compat = compat)
                assertEquals("newTask $declared $compat", compat == TodoCompat.ON, TodoListPolicy.allowsUse(row, true))
                assertEquals("existing $declared $compat", compat != TodoCompat.OFF, TodoListPolicy.allowsUse(row, false))
            }
        }
    }

    @Test
    fun `旧版仅识别出 VTODO 的集合只能继续处理既有待办，与兼容状态无关`() {
        for (compat in TodoCompat.entries) {
            val row = cal("tasks", Calendar.DeclaredComponents.VTODO, compat = compat)
            assertFalse("newTask $compat", TodoListPolicy.allowsUse(row, true))
            assertTrue("existing $compat", TodoListPolicy.allowsUse(row, false))
        }
    }

    @Test
    fun `未核实集合：新建一律拒绝，仅 LEGACY 放行既有待办`() {
        for (compat in TodoCompat.entries) {
            val row = cal("legacy", Calendar.DeclaredComponents.UNKNOWN, compat = compat)
            assertFalse("newTask $compat", TodoListPolicy.allowsUse(row, true))
            assertEquals("existing $compat", compat == TodoCompat.LEGACY, TodoListPolicy.allowsUse(row, false))
        }
    }

    @Test
    fun `纯日程与不支持待办的集合一律不可用`() {
        for (declared in listOf(Calendar.DeclaredComponents.VEVENT, Calendar.DeclaredComponents.OTHER)) {
            for (compat in TodoCompat.entries) {
                for (newTask in listOf(true, false)) {
                    assertFalse("$declared $compat newTask=$newTask", TodoListPolicy.allowsUse(cal("c", declared, compat = compat), newTask))
                }
            }
        }
    }

    @Test
    fun `allowsUse 只判组件授权，不看账户、可见、只读、远端缺失与通道`() {
        val row = cal(
            "c", Calendar.DeclaredComponents.VTODO_ONLY,
            accountId = "other", visible = false, localReadonly = true, remoteMissing = true, todosEnabled = false,
        )
        assertTrue(TodoListPolicy.allowsUse(row, true))
    }

    // ---- candidates ----

    @Test
    fun `候选要求待办服务器同步已开启`() {
        val tasks = cal("tasks")
        assertEquals(emptyList<Calendar>(), TodoListPolicy.candidates(AppSettings.DEFAULT, "acc", listOf(tasks)))
        assertEquals(listOf(tasks), TodoListPolicy.candidates(syncOn, "acc", listOf(tasks)))
    }

    @Test
    fun `候选逐项过滤其他账户、隐藏、本地或远端只读、远端缺失、待办通道关闭与未授权组件`() {
        val ok = cal("ok")
        val rows = listOf(
            ok,
            cal("other-account", accountId = "other"),
            cal("hidden", visible = false),
            cal("local-readonly", localReadonly = true),
            cal("remote-readonly", remoteReadonly = true),
            cal("missing", remoteMissing = true),
            cal("channel-off", todosEnabled = false),
            cal("mixed-off", Calendar.DeclaredComponents.BOTH, compat = TodoCompat.OFF),
            cal("mixed-legacy", Calendar.DeclaredComponents.BOTH, compat = TodoCompat.LEGACY),
            cal("unchecked-unknown", Calendar.DeclaredComponents.UNKNOWN, compat = TodoCompat.LEGACY),
            cal("unchecked-vtodo", Calendar.DeclaredComponents.VTODO),
            cal("events", Calendar.DeclaredComponents.VEVENT),
            cal("other", Calendar.DeclaredComponents.OTHER),
        )
        assertEquals(listOf(ok), TodoListPolicy.candidates(syncOn, "acc", rows))
    }

    @Test
    fun `混合、未核实混合与声明缺失且显式兼容的集合也是候选`() {
        val mixed = cal("mixed", Calendar.DeclaredComponents.BOTH)
        val uncheckedMixed = cal("vmixed", Calendar.DeclaredComponents.VTODO_MIXED)
        val absent = cal("absent", Calendar.DeclaredComponents.ABSENT)
        assertEquals(listOf(absent, mixed, uncheckedMixed), TodoListPolicy.candidates(syncOn, "acc", listOf(mixed, uncheckedMixed, absent)))
    }

    @Test
    fun `候选排序：独立优先，其次 sortOrder，再按 id；不修改输入列表`() {
        val c = cal("c", Calendar.DeclaredComponents.BOTH, sortOrder = 0)
        val b = cal("b", Calendar.DeclaredComponents.VTODO_ONLY, sortOrder = 5)
        val a = cal("a", Calendar.DeclaredComponents.VTODO_ONLY, sortOrder = 5)
        val d = cal("d", Calendar.DeclaredComponents.BOTH, sortOrder = 0)
        val e = cal("e", Calendar.DeclaredComponents.VTODO_ONLY, sortOrder = 1)
        val input = mutableListOf(c, b, a, d, e)
        assertEquals(listOf(e, a, b, c, d), TodoListPolicy.candidates(syncOn, "acc", input))
        assertEquals(listOf(c, b, a, d, e), input)
    }

    @Test
    fun `没有可用集合时候选为空`() {
        assertEquals(emptyList<Calendar>(), TodoListPolicy.candidates(syncOn, "acc", emptyList()))
        assertEquals(emptyList<Calendar>(), TodoListPolicy.candidates(syncOn, "other", listOf(cal("tasks"))))
    }

    // ---- resolve ----

    @Test
    fun `默认清单仍在候选中时为 Specified`() {
        val resolution = TodoListPolicy.resolve(syncOn.copy(defaultTodoCalendarId = "b"), listOf(cal("a"), cal("b")))
        assertEquals(TodoListResolution.Specified("b"), resolution)
        assertEquals("b", resolution.calendarId)
    }

    @Test
    fun `原指定不在候选中时回退到首选候选并保留原指定 ID 以便提示`() {
        val resolution = TodoListPolicy.resolve(syncOn.copy(defaultTodoCalendarId = "gone"), listOf(cal("a"), cal("b")))
        assertEquals(TodoListResolution.Fallback("gone", "a"), resolution)
        assertEquals("a", resolution.calendarId)
    }

    @Test
    fun `未指定默认清单时自动选择且 requestedId 为空`() {
        assertEquals(TodoListResolution.Fallback(null, "a"), TodoListPolicy.resolve(syncOn, listOf(cal("a"), cal("b"))))
    }

    @Test
    fun `没有候选时无论是否指定都是 None`() {
        assertEquals(TodoListResolution.None, TodoListPolicy.resolve(syncOn, emptyList()))
        assertEquals(TodoListResolution.None, TodoListPolicy.resolve(syncOn.copy(defaultTodoCalendarId = "a"), emptyList()))
        assertNull(TodoListResolution.None.calendarId)
    }

    // ---- prefill ----

    @Test
    fun `不预设截止日期时无截止也无提醒，即使提醒预设为截止时`() {
        val settings = syncOn.copy(todoDefaultDue = TodoDefaultDue.NONE, todoDefaultReminder = TodoDefaultReminder.AT_DUE)
        assertEquals(TodoCreationDefaults("a", null, null, 0), TodoListPolicy.prefill(settings, listOf(cal("a")), at(10, 30, 45), allDay = false))
    }

    @Test
    fun `今天预设取设备墙钟日期，全天任务不带时间并提醒当天 0900`() {
        val settings = syncOn.copy(todoDefaultDue = TodoDefaultDue.TODAY, todoDefaultReminder = TodoDefaultReminder.AT_DUE)
        val now = ZonedDateTime.of(2026, 12, 21, 23, 59, 30, 0, zone)
        val defaults = TodoListPolicy.prefill(settings, emptyList(), now, allDay = true)
        assertEquals(TodoDraftDue(LocalDate.of(2026, 12, 21), null), defaults.due)
        assertEquals(TodoDraftReminder.ALL_DAY_0900, defaults.reminder)
    }

    @Test
    fun `明天预设跨午夜落到次日，月末跨年`() {
        val settings = syncOn.copy(todoDefaultDue = TodoDefaultDue.TOMORROW, todoDefaultReminder = TodoDefaultReminder.AT_DUE)
        val beforeMidnight = TodoListPolicy.prefill(settings, emptyList(), ZonedDateTime.of(2026, 12, 21, 23, 59, 30, 0, zone), allDay = true)
        assertEquals(TodoDraftDue(LocalDate.of(2026, 12, 22), null), beforeMidnight.due)
        assertEquals(TodoDraftReminder.ALL_DAY_0900, beforeMidnight.reminder)
        val yearEnd = TodoListPolicy.prefill(settings, emptyList(), ZonedDateTime.of(2026, 12, 31, 23, 59, 0, 0, zone), allDay = true)
        assertEquals(LocalDate.of(2027, 1, 1), yearEnd.due?.date)
    }

    @Test
    fun `精确时间任务取当前墙钟并截到分钟，提醒为截止前 0 分钟`() {
        val settings = syncOn.copy(todoDefaultDue = TodoDefaultDue.TODAY, todoDefaultReminder = TodoDefaultReminder.AT_DUE)
        val defaults = TodoListPolicy.prefill(settings, emptyList(), at(10, 30, 45), allDay = false)
        assertEquals(TodoDraftDue(LocalDate.of(2026, 12, 21), LocalTime.of(10, 30)), defaults.due)
        assertEquals(TodoDraftReminder.BEFORE_DUE_0, defaults.reminder)
    }

    @Test
    fun `提醒预设为不提醒时有截止也无提醒`() {
        val settings = syncOn.copy(todoDefaultDue = TodoDefaultDue.TODAY, todoDefaultReminder = TodoDefaultReminder.NONE)
        val defaults = TodoListPolicy.prefill(settings, emptyList(), at(10, 0), allDay = false)
        assertEquals(TodoDraftDue(LocalDate.of(2026, 12, 21), LocalTime.of(10, 0)), defaults.due)
        assertNull(defaults.reminder)
    }

    @Test
    fun `优先级映射：none=0 high=1 medium=5 low=9`() {
        val expected = mapOf(
            TodoDefaultPriority.NONE to 0, TodoDefaultPriority.HIGH to 1,
            TodoDefaultPriority.MEDIUM to 5, TodoDefaultPriority.LOW to 9,
        )
        for ((priority, value) in expected) {
            assertEquals(priority.name, value, TodoListPolicy.prefill(syncOn.copy(todoDefaultPriority = priority), emptyList(), at(10, 0), allDay = false).priority)
        }
    }

    @Test
    fun `预填的清单 ID 与 resolve 一致：无候选为 null，有候选取解析结果`() {
        assertNull(TodoListPolicy.prefill(syncOn, emptyList(), at(10, 0), allDay = false).calendarId)
        assertEquals("a", TodoListPolicy.prefill(syncOn, listOf(cal("a")), at(10, 0), allDay = false).calendarId)
        assertEquals(
            "b",
            TodoListPolicy.prefill(syncOn.copy(defaultTodoCalendarId = "b"), listOf(cal("a"), cal("b")), at(10, 0), allDay = false).calendarId,
        )
    }
}
