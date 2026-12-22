package cn.vectory.calwidget.ui.todos

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import cn.vectory.calwidget.core.ical.VTodoDraft
import cn.vectory.calwidget.core.ical.VTodoEditor
import cn.vectory.calwidget.core.model.Calendar
import cn.vectory.calwidget.core.storage.*
import cn.vectory.calwidget.core.sync.TodoActions.Resolution
import cn.vectory.calwidget.core.sync.toTodoFields
import cn.vectory.calwidget.data.db.AndroidSqlDatabase
import cn.vectory.calwidget.ui.withTestCalendars
import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.Rule

class TodoConflictDialogTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private fun show(deleted: Boolean, check: () -> Unit) {
        val context = compose.activity.applicationContext
        withTestCalendars(context, listOf("待办测试")) { ids ->
            AndroidSqlDatabase.open(context).use { db ->
                val calendars = CalendarRepository(db)
                val calendar = checkNotNull(calendars.get(ids.single())).copy(
                    todosEnabled = true, declaredComponents = Calendar.DeclaredComponents.VTODO_ONLY)
                calendars.upsert(calendar)
                val editor = VTodoEditor()
                val local = editor.create(VTodoDraft("买菜", "- [x] 鸡蛋"), "fixture", Instant.EPOCH)
                val remote = editor.create(VTodoDraft("购物", "- [ ] 鸡蛋"), "fixture", Instant.EPOCH)
                val row = TodoRepository(db).insertLocal(calendar.id, "fixture", "/fixture/0/fixture.ics",
                    local, editor.index(local, "fixture").toTodoFields()).copy(
                        syncStatus = ResourceSyncStatus.CONFLICT, conflictRemoteDeleted = deleted,
                        conflictRemoteIcs = if (deleted) null else remote)
                compose.setContent { TodoConflictDialog(row, calendar, {}, { selected = it }) }
                compose.onNodeWithText("确认处理").assertIsNotEnabled()
                check()
                compose.onNodeWithText("确认处理").performClick()
            }
        }
    }

    private var selected: Resolution? = null

    @Test fun remoteChangeShowsBothChecklistsAndRequiresExplicitChoice() {
        show(false) {
            compose.waitUntil(5000) { compose.onAllNodesWithText("购物", substring = true).fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithText("- [x] 鸡蛋", substring = true).assertExists()
            compose.onNodeWithText("- [ ] 鸡蛋", substring = true).assertExists()
            compose.onNodeWithText("采用服务器版本，并将本地另存一份").performScrollTo().performClick()
        }
        assertEquals(Resolution.COPY, selected)
    }

    @Test fun remoteDeletionOffersRecreationAndNoCopy() {
        show(true) {
            compose.onNodeWithText("服务器已删除这条待办").assertExists()
            compose.onNodeWithText("采用服务器版本，并将本地另存一份").assertDoesNotExist()
            compose.onNodeWithText("重新上传本地版本").performClick()
        }
        assertEquals(Resolution.LOCAL, selected)
    }
}
