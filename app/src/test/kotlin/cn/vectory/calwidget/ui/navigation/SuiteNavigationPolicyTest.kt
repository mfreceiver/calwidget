package cn.vectory.calwidget.ui.navigation

import cn.vectory.calwidget.core.model.AppSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SuiteNavigationPolicyTest {

    @Test
    fun defaultSettingsShowOnlyCalendarAndHideBottomBar() {
        val settings = AppSettings.DEFAULT
        assertEquals(listOf(SuiteTab.CALENDAR), SuiteNavigationPolicy.visibleTabs(settings))
        assertFalse(SuiteNavigationPolicy.shouldShowBottomBar(Routes.CALENDAR, settings))
    }

    @Test
    fun todosEnabledShowsCalendarAndTodos() {
        val settings = AppSettings(todosServerSyncEnabled = true)
        assertEquals(listOf(SuiteTab.CALENDAR, SuiteTab.TODOS), SuiteNavigationPolicy.visibleTabs(settings))
        assertTrue(SuiteNavigationPolicy.shouldShowBottomBar(Routes.CALENDAR, settings))
        assertTrue(SuiteNavigationPolicy.shouldShowBottomBar(Routes.TODOS, settings))
        assertFalse(SuiteNavigationPolicy.shouldShowBottomBar(Routes.SETTINGS, settings))
        assertFalse(SuiteNavigationPolicy.shouldShowBottomBar(Routes.TODO_EDITOR, settings))
    }

    @Test
    fun contactsServerSyncWithoutSystemSyncShowsContactsTab() {
        val settings = AppSettings(
            contactsServerSyncEnabled = true,
            contactsSystemSyncEnabled = false,
        )
        assertEquals(listOf(SuiteTab.CALENDAR, SuiteTab.CONTACTS), SuiteNavigationPolicy.visibleTabs(settings))
        assertTrue(SuiteNavigationPolicy.shouldShowBottomBar(Routes.CONTACTS, settings))
    }

    @Test
    fun contactsSystemSyncTakesOverAndHidesContactsTab() {
        val settings = AppSettings(
            contactsServerSyncEnabled = true,
            contactsSystemSyncEnabled = true,
        )
        assertEquals(listOf(SuiteTab.CALENDAR), SuiteNavigationPolicy.visibleTabs(settings))
        assertFalse(SuiteNavigationPolicy.shouldShowBottomBar(Routes.CALENDAR, settings))
        assertEquals(Routes.CALENDAR, SuiteNavigationPolicy.fallbackRouteIfHidden(Routes.CONTACTS, settings))
    }

    @Test
    fun disablingContactsServerSyncHidesContactsTabEvenIfSystemFlagTrue() {
        val settings = AppSettings(
            contactsServerSyncEnabled = false,
            contactsSystemSyncEnabled = true,
        )
        assertFalse(settings.effectiveContactsSystemSyncEnabled)
        assertEquals(listOf(SuiteTab.CALENDAR), SuiteNavigationPolicy.visibleTabs(settings))
        assertEquals(Routes.CALENDAR, SuiteNavigationPolicy.fallbackRouteIfHidden(Routes.CONTACTS, settings))
    }

    @Test
    fun allThreeTabsShownWhenTodosOnAndContactsAppManaged() {
        val settings = AppSettings(
            todosServerSyncEnabled = true,
            contactsServerSyncEnabled = true,
            contactsSystemSyncEnabled = false,
        )
        assertEquals(
            listOf(SuiteTab.CALENDAR, SuiteTab.TODOS, SuiteTab.CONTACTS),
            SuiteNavigationPolicy.visibleTabs(settings),
        )
        assertNull(SuiteNavigationPolicy.fallbackRouteIfHidden(Routes.TODOS, settings))
        assertNull(SuiteNavigationPolicy.fallbackRouteIfHidden(Routes.CONTACTS, settings))
        assertNull(SuiteNavigationPolicy.fallbackRouteIfHidden(Routes.CALENDAR, settings))
    }

    @Test
    fun fallbackReturnsNullForNonTopLevelRoutes() {
        val settings = AppSettings.DEFAULT
        assertNull(SuiteNavigationPolicy.fallbackRouteIfHidden(Routes.SETTINGS, settings))
        assertNull(SuiteNavigationPolicy.fallbackRouteIfHidden(Routes.TODO_EDITOR, settings))
        assertNull(SuiteNavigationPolicy.fallbackRouteIfHidden(Routes.CONTACT_EDITOR, settings))
        assertNull(SuiteNavigationPolicy.fallbackRouteIfHidden(null, settings))
    }

    @Test
    fun disablingTodosWhileOnTodosTabFallsBackToCalendar() {
        val settings = AppSettings(todosServerSyncEnabled = false)
        assertEquals(Routes.CALENDAR, SuiteNavigationPolicy.fallbackRouteIfHidden(Routes.TODOS, settings))
    }

    @Test
    fun editorRouteHelpersUseNewSentinelWhenNullOrBlank() {
        assertEquals("todo-editor/new", Routes.todoEditor(null))
        assertEquals("todo-editor/new", Routes.todoEditor(""))
        assertEquals("todo-editor/t-1", Routes.todoEditor("t-1"))
        assertEquals("contact-editor/new", Routes.contactEditor(null))
        assertEquals("contact-editor/new", Routes.contactEditor("  "))
        assertEquals("contact-editor/c-1", Routes.contactEditor("c-1"))
    }
}
