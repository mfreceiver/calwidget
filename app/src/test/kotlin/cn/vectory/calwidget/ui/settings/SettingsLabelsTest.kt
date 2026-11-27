package cn.vectory.calwidget.ui.settings

import cn.vectory.calwidget.core.model.ThemeMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SettingsLabelsTest {

    @Test
    fun `主题模式文案`() {
        assertEquals("跟随系统", themeLabel(ThemeMode.SYSTEM))
        assertEquals("浅色", themeLabel(ThemeMode.LIGHT))
        assertEquals("深色", themeLabel(ThemeMode.DARK))
    }

    private fun item(remoteUrl: String, displayName: String, visible: Boolean = true, localReadonly: Boolean = false, remoteReadonly: Boolean = false) =
        CalendarItem("id", displayName, remoteUrl, null, null, visible, localReadonly, remoteReadonly)

    @Test
    fun `远端名仅在不同于显示名时展示`() {
        assertEquals("work", item("https://dav/user/cal/work/", "工作").remoteName)
        assertNull(item("https://dav/user/cal/work/", "work").remoteName)
        assertNull(item("https://dav/user/cal", "cal").remoteName)
        assertEquals("cal", item("https://dav/user/cal", "工作").remoteName)
    }

    @Test
    fun `只读与可编辑由三个标志共同决定`() {
        assertTrue(item("u", "n", localReadonly = true).isReadonly)
        assertTrue(item("u", "n", remoteReadonly = true).isReadonly)
        assertFalse(item("u", "n").isReadonly)
        assertTrue(item("u", "n").isEditable)
        assertFalse(item("u", "n", visible = false).isEditable)
        assertFalse(item("u", "n", remoteReadonly = true).isEditable)
    }

    @Test
    fun `默认日历页状态指向当前可选日历`() {
        val state = DefaultsUiState(loaded = true, calendars = listOf(CalendarChoice("a", "A", null)))
        assertEquals("A", state.copy(settings = state.settings.copy(defaultCalendarId = "a")).defaultCalendar?.displayName)
        assertNull(state.copy(settings = state.settings.copy(defaultCalendarId = "gone")).defaultCalendar)
    }

    @Test
    fun `同步页状态给出第一个冲突 id`() {
        assertNull(SyncUiState().firstConflictId)
        assertEquals(
            "e1",
            SyncUiState(conflicts = listOf(ConflictBrief("e1", "会议"), ConflictBrief("e2", "聚餐"))).firstConflictId,
        )
    }
}
