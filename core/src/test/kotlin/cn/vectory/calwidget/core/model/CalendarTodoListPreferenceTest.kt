package cn.vectory.calwidget.core.model

import org.junit.Assert.assertEquals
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
