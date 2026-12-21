package cn.vectory.calwidget.ui.navigation

import cn.vectory.calwidget.core.model.AppSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 1.1.0 第一期（契约 §6）：设置首页分组路由、通讯录设置页与同步页定位参数。 */
class RoutesTest {

    @Test
    fun `分类设置路由常量与契约一致`() {
        assertEquals("settings/todos", Routes.SETTINGS_TODOS)
        assertEquals("settings/todos/lists", Routes.SETTINGS_TODO_LISTS)
        assertEquals("settings/contacts", Routes.SETTINGS_CONTACTS)
    }

    @Test
    fun `无参同步页路由保持不变`() {
        assertEquals("settings/sync", Routes.SETTINGS_SYNC)
        assertEquals(Routes.SETTINGS_SYNC, Routes.settingsSync())
        assertEquals(Routes.SETTINGS_SYNC, Routes.settingsSync(null))
    }

    @Test
    fun `带定位参数的同步页路由`() {
        assertEquals("focus", Routes.ARG_SYNC_FOCUS)
        assertEquals("settings/sync?focus={focus}", Routes.SETTINGS_SYNC_PATTERN)
        assertEquals("todos", Routes.FOCUS_TODOS)
        assertEquals("contacts", Routes.FOCUS_CONTACTS)
        assertEquals("contact_diagnostics", Routes.FOCUS_CONTACT_DIAGNOSTICS)
        assertEquals("contact_conflicts", Routes.FOCUS_CONTACT_CONFLICTS)
        assertEquals("settings/sync?focus=contact_conflicts", Routes.settingsSync(Routes.FOCUS_CONTACT_CONFLICTS))
    }

    @Test
    fun `合法定位目标恰为四个且互不相同`() {
        val focuses = Routes.SYNC_FOCUSES
        assertEquals(4, focuses.size)
        assertTrue(focuses.containsAll(listOf(Routes.FOCUS_TODOS, Routes.FOCUS_CONTACTS, Routes.FOCUS_CONTACT_DIAGNOSTICS, Routes.FOCUS_CONTACT_CONFLICTS)))
        assertFalse("unknown" in focuses)
    }

    @Test
    fun `带参日历路由使用一次编码且空白视为无参`() {
        assertEquals("settings/calendars", Routes.settingsCalendars())
        assertEquals("settings/calendars", Routes.settingsCalendars(""))
        assertEquals("settings/calendars", Routes.settingsCalendars("   "))
        assertEquals("settings/calendars?calendarId={calendarId}", Routes.SETTINGS_CALENDARS_PATTERN)
        assertEquals("settings/calendars?calendarId=cal%2F1%20a", Routes.settingsCalendars("cal/1 a"))
        assertEquals("settings/calendars?calendarId=%E4%B8%AD%E6%96%87", Routes.settingsCalendars("中文"))
        assertEquals("settings/calendars?calendarId=a%26b%3Dc", Routes.settingsCalendars("a&b=c"))
    }

    @Test
    fun `新增设置子页仍属顶层套件之外 不显示底栏`() {
        listOf(
            Routes.SETTINGS_TODOS,
            Routes.SETTINGS_TODO_LISTS,
            Routes.SETTINGS_CONTACTS,
            Routes.SETTINGS_SYNC_PATTERN,
            Routes.SETTINGS_CALENDARS_PATTERN,
            Routes.settingsCalendars("cal/1"),
        ).forEach { route ->
            assertFalse(route, SuiteNavigationPolicy.isTopLevelRoute(route))
            assertFalse(route, SuiteNavigationPolicy.shouldShowBottomBar(route, AppSettings.DEFAULT))
            assertFalse(route, Routes.isDetailRoute(route))
        }
    }
}
