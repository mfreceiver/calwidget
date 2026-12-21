package cn.vectory.calwidget.ui.settings

import cn.vectory.calwidget.core.model.Account
import cn.vectory.calwidget.core.model.AppSettings
import cn.vectory.calwidget.core.model.Calendar
import cn.vectory.calwidget.core.model.PendingTodoListCreate
import cn.vectory.calwidget.core.model.TodoCompat
import org.junit.Assert.*
import org.junit.Test

class CategorySummaryTest {
    private val list = Calendar(
        id = "list", accountId = Account.SINGLE_ACCOUNT_ID, remoteUrl = "/list/", displayName = "清单",
        remoteColor = null, localColor = null, isVisible = true, isLocalReadonly = false,
        remoteReadonly = false, supportsSyncToken = false, ctag = null, syncToken = null,
        sortOrder = 1, updatedAtMs = 0, declaredComponents = Calendar.DeclaredComponents.VTODO_ONLY,
        eventsEnabled = false, todosEnabled = true,
    )

    @Test fun countsMatchManagementAndCreationRules() {
        val mixed = list.copy(id = "mixed", declaredComponents = Calendar.DeclaredComponents.BOTH, eventsEnabled = true)
        val settings = AppSettings(todosServerSyncEnabled = true, contactsServerSyncEnabled = true)
        val state = categorySummary(true, settings, listOf(list, mixed, list.copy(id = "hidden", isVisible = false)), 1, 2)
        assertEquals(1, state.calendarCount)
        assertEquals(1, state.availableLists)
        assertEquals("显示 1 个地址簿，共 2 个", state.contactSummary)
        assertEquals(2, categorySummary(true, settings, listOf(list, mixed.copy(todoCompat = TodoCompat.ON)), 1, 2).availableLists)
        assertTrue(state.copy(systemContacts = true).contactSummary.contains("系统通讯录"))
    }

    @Test fun pendingAndFrozenTakePriorityWithoutExposingNames() {
        val state = categorySummary(true, AppSettings(
            pendingTodoListCreate = PendingTodoListCreate("/private/", "private", 1L),
        ), listOf(list.copy(remoteMissing = true)), 0, 0)
        assertTrue(state.needsReview)
        assertEquals("新建结果待核对 · 1 个清单暂停写入", state.todoSummary)
        assertFalse(state.copy(hasAccount = false).needsReview)
        assertEquals(0, state.availableLists)
    }
}
