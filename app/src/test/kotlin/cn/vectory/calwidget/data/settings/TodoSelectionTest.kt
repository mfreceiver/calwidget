package cn.vectory.calwidget.data.settings

import cn.vectory.calwidget.core.model.AppSettings
import cn.vectory.calwidget.core.model.Calendar
import cn.vectory.calwidget.core.model.TodoCompat
import cn.vectory.calwidget.core.model.TodoListResolution
import cn.vectory.calwidget.core.sync.ListFailure
import cn.vectory.calwidget.core.sync.ListResult
import cn.vectory.calwidget.ui.settings.listResultMessage
import cn.vectory.calwidget.ui.settings.showInCalendarManagement
import cn.vectory.calwidget.ui.settings.supportsTodoCompatibility
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TodoSelectionTest {

    private fun calendar(
        id: String,
        accountId: String = "acc",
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
    fun `回退提示仅在原指定非空且失效时出现`() {
        val rows = listOf(calendar("new"))
        assertNull(todoFallbackMessage(TodoListResolution.Specified("new"), rows))
        assertNull(todoFallbackMessage(TodoListResolution.Fallback(null, "new"), rows))
        assertNull(todoFallbackMessage(TodoListResolution.None, rows))
        assertEquals(
            "原默认清单不可用，已改用『清单-new』",
            todoFallbackMessage(TodoListResolution.Fallback("old", "new"), rows),
        )
        assertNull(todoFallbackMessage(TodoListResolution.Fallback("old", "missing"), rows))
    }

    @Test
    fun `可见待办集合保留只读和旧任务但排除冻结关闭隐藏及跨账户`() {
        val rows = listOf(
            calendar("ok"),
            calendar("readonly", localReadonly = true),
            calendar("remote-readonly", remoteReadonly = true),
            calendar("hidden", visible = false),
            calendar("disabled", todosEnabled = false),
            calendar("frozen", remoteMissing = true),
            calendar("other-account", accountId = "acc2"),
            calendar("no-account", accountId = ""),
        )
        assertEquals(
            listOf("ok", "readonly", "remote-readonly"),
            visibleTodoCalendars("acc", rows).map { it.id },
        )
        assertTrue(visibleTodoCalendars("", rows).isEmpty())
    }

    @Test
    fun `日历管理展示与兼容判据区分声明类型`() {
        val cases = listOf(
            Calendar.DeclaredComponents.VEVENT to true,
            Calendar.DeclaredComponents.BOTH to true,
            Calendar.DeclaredComponents.VTODO_MIXED to true,
            Calendar.DeclaredComponents.ABSENT to true,
            Calendar.DeclaredComponents.UNKNOWN to true,
            Calendar.DeclaredComponents.VTODO_ONLY to false,
            Calendar.DeclaredComponents.VTODO to false,
            Calendar.DeclaredComponents.OTHER to false,
        )
        for ((declared, shown) in cases) {
            val row = calendar("x", declared = declared)
            assertEquals(declared.name, shown, showInCalendarManagement(row))
            assertEquals(
                declared.name,
                declared == Calendar.DeclaredComponents.BOTH ||
                    declared == Calendar.DeclaredComponents.VTODO_MIXED ||
                    declared == Calendar.DeclaredComponents.ABSENT,
                supportsTodoCompatibility(row),
            )
        }
        assertFalse(showInCalendarManagement(calendar("u", declared = Calendar.DeclaredComponents.UNKNOWN).copy(eventsEnabled = false)))
        assertFalse(supportsTodoCompatibility(calendar("v", declared = Calendar.DeclaredComponents.VEVENT)))
    }

    @Test
    fun `清单结果提示不暴露原始异常且计数仅接受正数`() {
        assertNull(listResultMessage(ListResult.Success("id")))
        assertEquals("请核对清单", listResultMessage(ListResult.NeedsReview(message = "请核对清单")))
        assertEquals(ListFailure.CREATE_OCCUPIED.message, listResultMessage(ListResult.Failure(ListFailure.CREATE_OCCUPIED)))
        assertEquals(
            ListFailure.NOT_EMPTY.message.format(3),
            listResultMessage(ListResult.Failure(ListFailure.NOT_EMPTY, taskCount = 3)),
        )
        assertEquals(
            ListFailure.UNKNOWN_MEMBER.message,
            listResultMessage(ListResult.Failure(ListFailure.NOT_EMPTY, taskCount = 0)),
        )
        assertEquals(
            "已放弃此次创建，服务器上的集合已保留",
            listResultMessage(ListResult.CreateAbandoned),
        )
    }
}
