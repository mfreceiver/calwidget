package cn.vectory.calwidget.core.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/** 新建待办默认清单：优先独立 VTODO 集合，混合 / 未声明集合排后，组内保持排序（REQUIREMENTS §9.1）。 */
class CalendarTodoListPreferenceTest {

    private fun cal(id: String, declared: Calendar.DeclaredComponents) = Calendar(
        id = id,
        accountId = "acc",
        remoteUrl = "/tester/$id/",
        displayName = id,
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
        declaredComponents = declared,
        todosEnabled = true,
    )

    // ---- DeclaredComponents 枚举（DESIGN §14.3 证据表）----

    @Test
    fun `声明组件恰为八项，存储键可往返，旧行存储键保持且未知键回落 UNKNOWN`() {
        assertEquals(
            listOf("UNKNOWN", "VEVENT", "VTODO", "VEVENT,VTODO", "VTODO_ONLY", "VTODO_MIXED", "ABSENT", "OTHER"),
            Calendar.DeclaredComponents.entries.map { it.storageKey },
        )
        for (declared in Calendar.DeclaredComponents.entries) {
            assertEquals(declared, Calendar.DeclaredComponents.fromStorageKey(declared.storageKey))
        }
        assertEquals(Calendar.DeclaredComponents.BOTH, Calendar.DeclaredComponents.fromStorageKey("VEVENT,VTODO"))
        assertEquals(Calendar.DeclaredComponents.UNKNOWN, Calendar.DeclaredComponents.fromStorageKey("nope"))
        assertEquals(Calendar.DeclaredComponents.UNKNOWN, Calendar.DeclaredComponents.fromStorageKey(null))
    }

    @Test
    fun `日程通道只对 VEVENT、BOTH、ABSENT 默认开启`() {
        val events = Calendar.DeclaredComponents.entries.filter { Calendar.defaultEventsEnabled(it) }
        assertEquals(
            listOf(Calendar.DeclaredComponents.VEVENT, Calendar.DeclaredComponents.BOTH, Calendar.DeclaredComponents.ABSENT),
            events,
        )
    }

    @Test
    fun `待办通道只对 VTODO_ONLY 默认开启`() {
        val todos = Calendar.DeclaredComponents.entries.filter { Calendar.defaultTodosEnabled(it) }
        assertEquals(listOf(Calendar.DeclaredComponents.VTODO_ONLY), todos)
    }

    @Test
    fun `新发现的集合默认不兼容、未冻结，兼容状态恰为 OFF LEGACY ON`() {
        val row = cal("tasks", Calendar.DeclaredComponents.VTODO_ONLY)
        assertEquals(TodoCompat.OFF, row.todoCompat)
        assertFalse(row.remoteMissing)
        assertEquals(listOf("OFF", "LEGACY", "ON"), TodoCompat.entries.map { it.name })
    }

    // ---- 旧的 preferIndependentTodoLists 排序（待后续工作包替换调用点）----

    @Test
    fun `独立 VTODO 集合排到混合集合之前`() {
        val mixed = cal("mixed", Calendar.DeclaredComponents.BOTH)
        val tasks = cal("tasks", Calendar.DeclaredComponents.VTODO)
        assertEquals(listOf(tasks, mixed), Calendar.preferIndependentTodoLists(listOf(mixed, tasks)))
    }

    @Test
    fun `未声明集合与混合集合同组并保持原有顺序`() {
        val unknown = cal("unknown", Calendar.DeclaredComponents.UNKNOWN)
        val mixed = cal("mixed", Calendar.DeclaredComponents.BOTH)
        val tasks = cal("tasks", Calendar.DeclaredComponents.VTODO)
        assertEquals(listOf(tasks, unknown, mixed), Calendar.preferIndependentTodoLists(listOf(unknown, mixed, tasks)))
    }

    @Test
    fun `没有独立集合时顺序不变且输入列表不被修改`() {
        val unknown = cal("unknown", Calendar.DeclaredComponents.UNKNOWN)
        val mixed = cal("mixed", Calendar.DeclaredComponents.BOTH)
        val input = listOf(unknown, mixed)
        assertEquals(input, Calendar.preferIndependentTodoLists(input))
        assertEquals(unknown, input.first())
        assertEquals(emptyList<Calendar>(), Calendar.preferIndependentTodoLists(emptyList()))
    }
}
