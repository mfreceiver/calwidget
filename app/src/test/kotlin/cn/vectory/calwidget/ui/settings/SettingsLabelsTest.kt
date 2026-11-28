package cn.vectory.calwidget.ui.settings

import cn.vectory.calwidget.core.model.ThemeMode
import cn.vectory.calwidget.core.model.WeekStart
import cn.vectory.calwidget.ui.common.PermissionStatus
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

    @Test
    fun `周起始文案与动态取色默认状态`() {
        assertEquals("周一", weekStartLabel(WeekStart.MONDAY))
        assertEquals("周日", weekStartLabel(WeekStart.SUNDAY))
        assertFalse(ViewUiState().settings.dynamicColor)
    }

    @Test
    fun `电池放行文案独立于通知权限和系统类型`() {
        val status = PermissionStatus(notifications = true, batteryWhitelist = false, miui = true)
        assertEquals("默认尽力准时触发；若息屏延迟可放宽省电限制", status.batteryOptimizationSummary)
        assertEquals("已放宽省电限制", status.copy(batteryWhitelist = true).batteryOptimizationSummary)
        assertEquals(status.batteryOptimizationSummary, status.copy(notifications = false, miui = false).batteryOptimizationSummary)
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

    @Test
    fun `设置首页账户摘要不暴露服务器地址`() {
        assertEquals("未配置", SettingsHomeUiState(hasAccount = false).accountSummary)
        assertEquals("已配置", SettingsHomeUiState(hasAccount = true, lastSyncAtMs = null, syncHadProblems = false).accountSummary)
        assertEquals("已同步", SettingsHomeUiState(hasAccount = true, lastSyncAtMs = 1_700_000_000_000L, syncHadProblems = false).accountSummary)
        assertEquals("已配置 · 同步异常", SettingsHomeUiState(hasAccount = true, lastSyncAtMs = 1_700_000_000_000L, syncHadProblems = true).accountSummary)
    }
}
