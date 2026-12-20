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

    @Test
    fun `任一服务器类别从关闭变为开启时需要立即同步，关闭或不变时不需要`() {
        val base = AppSettings.DEFAULT
        // 默认日历已开启：仅打开通讯录或待办服务器同步算新开启
        assertTrue(base.copy(todosServerSyncEnabled = true).newlyEnabledServerCategory(base))
        assertTrue(base.copy(contactsServerSyncEnabled = true).newlyEnabledServerCategory(base))
        // 系统接管开关不参与：只切换它不触发同步
        assertFalse(base.copy(contactsSystemSyncEnabled = true).newlyEnabledServerCategory(base))
        // 关闭类别、无关设置变化：不触发
        assertFalse(AppSettings(calendarServerSyncEnabled = false).newlyEnabledServerCategory(base))
        assertFalse(base.copy(showLunar = false, themeMode = ThemeMode.DARK).newlyEnabledServerCategory(base))
        // 重新打开此前关闭的类别算新开启
        assertTrue(base.newlyEnabledServerCategory(AppSettings(calendarServerSyncEnabled = false)))
    }

    @Test
    fun `通讯录服务器同步或系统接管任一从关到开时需要立即补一次通讯录同步`() {
        val base = AppSettings.DEFAULT
        // 只打开服务器同步（接管未开）：新激活
        assertTrue(base.copy(contactsServerSyncEnabled = true).newlyActivatedContacts(base))
        // 服务器同步与系统接管同时打开：接管首次生效，新激活
        assertTrue(base.copy(contactsServerSyncEnabled = true, contactsSystemSyncEnabled = true).newlyActivatedContacts(base))
        // 服务器同步早已开启、此刻才打开系统接管：接管首次生效，新激活
        val serverOnly = base.copy(contactsServerSyncEnabled = true)
        assertTrue(serverOnly.copy(contactsSystemSyncEnabled = true).newlyActivatedContacts(serverOnly))
        // 只切系统接管开关但服务器同步仍关闭：接管未生效，不算激活
        assertFalse(base.copy(contactsSystemSyncEnabled = true).newlyActivatedContacts(base))
        // 一直开启、关闭、仅服务器同步开关其他类别：都不触发
        val takeoverOn = base.copy(contactsServerSyncEnabled = true, contactsSystemSyncEnabled = true)
        assertFalse(takeoverOn.newlyActivatedContacts(takeoverOn))
        assertFalse(base.newlyActivatedContacts(takeoverOn))
        assertFalse(serverOnly.newlyActivatedContacts(serverOnly))
        // 接管先关后开（服务器同步保持开启）：再次激活，须重新补一次系统同步
        assertTrue(takeoverOn.newlyActivatedContacts(serverOnly))
        // 接管关闭时先关服务器同步、再一并打开：接管重新生效，算激活
        assertTrue(takeoverOn.newlyActivatedContacts(base.copy(todosServerSyncEnabled = true)))
    }
}
