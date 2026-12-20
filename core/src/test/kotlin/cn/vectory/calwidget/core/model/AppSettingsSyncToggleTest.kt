package cn.vectory.calwidget.core.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 套件化同步开关：默认值与 [AppSettings.effectiveContactsSystemSyncEnabled] 的联动规则。 */
class AppSettingsSyncToggleTest {

    @Test
    fun `默认只开启日历服务器同步，通讯录与待办默认全部关闭`() {
        val settings = AppSettings()
        assertTrue(settings.calendarServerSyncEnabled)
        assertFalse(settings.contactsServerSyncEnabled)
        assertFalse(settings.contactsSystemSyncEnabled)
        assertFalse(settings.todosServerSyncEnabled)
        assertFalse(settings.effectiveContactsSystemSyncEnabled)
        assertEquals(AppSettings.DEFAULT, settings)
    }

    @Test
    fun `通讯录系统同步仅在服务器同步也开启时生效`() {
        for (server in listOf(false, true)) {
            for (system in listOf(false, true)) {
                val settings = AppSettings(contactsServerSyncEnabled = server, contactsSystemSyncEnabled = system)
                assertEquals("server=$server system=$system", server && system, settings.effectiveContactsSystemSyncEnabled)
            }
        }
        // 只打开系统同步开关而服务器同步仍关闭：不得单独生效
        assertFalse(AppSettings(contactsSystemSyncEnabled = true).effectiveContactsSystemSyncEnabled)
        assertTrue(AppSettings(contactsServerSyncEnabled = true, contactsSystemSyncEnabled = true).effectiveContactsSystemSyncEnabled)
    }

    @Test
    fun `copy 保留各同步开关且互不影响`() {
        val allOn = AppSettings(calendarServerSyncEnabled = false, contactsServerSyncEnabled = true, contactsSystemSyncEnabled = true, todosServerSyncEnabled = true)
        val copied = allOn.copy(showLunar = !allOn.showLunar, themeMode = ThemeMode.DARK)
        assertFalse(copied.calendarServerSyncEnabled)
        assertTrue(copied.contactsServerSyncEnabled)
        assertTrue(copied.contactsSystemSyncEnabled)
        assertTrue(copied.todosServerSyncEnabled)
        assertTrue(copied.effectiveContactsSystemSyncEnabled)

        // 待办开关与通讯录开关彼此独立
        val todosOnly = AppSettings.DEFAULT.copy(todosServerSyncEnabled = true)
        assertTrue(todosOnly.todosServerSyncEnabled)
        assertFalse(todosOnly.contactsServerSyncEnabled)
        assertFalse(todosOnly.effectiveContactsSystemSyncEnabled)
    }

    @Test
    fun `布尔同步开关恰为四个且没有日历的系统同步字段`() {
        // v1 不接入系统 CalendarProvider（见 REQUIREMENTS / DESIGN），日历只有服务器同步开关。
        val toggles = AppSettings::class.java.declaredFields
            .filter { it.type == java.lang.Boolean.TYPE && it.name.endsWith("SyncEnabled") }
            .map { it.name }
            .toSet()
        assertEquals(
            setOf("calendarServerSyncEnabled", "contactsServerSyncEnabled", "contactsSystemSyncEnabled", "todosServerSyncEnabled"),
            toggles,
        )
    }
}
