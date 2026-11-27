package cn.vectory.calwidget.ui.settings

import cn.vectory.calwidget.core.caldav.DiscoveredCalendar
import cn.vectory.calwidget.core.model.Account
import cn.vectory.calwidget.core.model.Calendar
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CalendarImportTest {

    private fun calendar(
        href: String = "/user/cal/work/",
        displayName: String? = "工作",
        color: String? = "#E5484D",
        ctag: String? = "ctag-1",
        syncToken: String? = "token-1",
        remoteWritable: Boolean = true,
    ) = DiscoveredCalendar(href, displayName, color, ctag, syncToken, remoteWritable)

    @Test
    fun `发现结果映射为本地日历行`() {
        val now = 1_700_000_000_000L
        val row = CalendarImport.toCalendar(calendar(), sortOrder = 3, nowMs = now)
        assertEquals(Account.SINGLE_ACCOUNT_ID, row.accountId)
        assertEquals("/user/cal/work/", row.remoteUrl)
        assertEquals("工作", row.displayName)
        assertEquals("#E5484D", row.remoteColor)
        assertNull(row.localColor)
        assertTrue(row.isVisible)
        assertTrue(!row.isLocalReadonly && !row.remoteReadonly)
        assertTrue(row.supportsSyncToken)
        assertNull(row.ctag)
        assertEquals(null, row.syncToken)
        assertEquals(3, row.sortOrder)
        assertEquals(now, row.updatedAtMs)
        assertTrue(row.isEditable)
        assertNotEquals(CalendarImport.toCalendar(calendar(), 0, now).id, row.id)
    }

    @Test
    fun `远端只历时本地只读同步置位且无 syncToken 时不支持增量`() {
        val row = CalendarImport.toCalendar(calendar(remoteWritable = false, syncToken = null), 0, 0L)
        assertTrue(row.isLocalReadonly)
        assertTrue(row.remoteReadonly)
        assertTrue(row.isReadonly)
        assertTrue(!row.supportsSyncToken)
        assertTrue(!row.isEditable)
    }

    @Test
    fun `显示名缺失时回落到远端集合名`() {
        assertEquals("工作", CalendarImport.displayNameOf(calendar()))
        assertEquals("work", CalendarImport.displayNameOf(calendar(displayName = null)))
        assertEquals("work", CalendarImport.displayNameOf(calendar(displayName = "   ")))
    }

    @Test
    fun `newOnly 排除已存在与重复的 href`() {
        val discovered = listOf(calendar("/a/"), calendar("/b/"), calendar("/a/"))
        val fresh = CalendarImport.newOnly(discovered, existingHrefs = setOf("/a/"))
        assertEquals(listOf("/b/"), fresh.map { it.href })
        assertTrue(CalendarImport.newOnly(discovered, existingHrefs = setOf("/a/", "/b/")).isEmpty())
    }

    @Test
    fun `Calendar 的 isEditable 由显示与只读共同决定`() {
        fun row(visible: Boolean, localReadonly: Boolean, remoteReadonly: Boolean) = Calendar(
            id = "c", accountId = Account.SINGLE_ACCOUNT_ID, remoteUrl = "/c/", displayName = "c",
            remoteColor = null, localColor = null, isVisible = visible, isLocalReadonly = localReadonly,
            remoteReadonly = remoteReadonly, supportsSyncToken = false, ctag = null, syncToken = null,
            sortOrder = 0, updatedAtMs = 0L,
        )
        assertTrue(row(visible = true, localReadonly = false, remoteReadonly = false).isEditable)
        assertTrue(!row(visible = false, localReadonly = false, remoteReadonly = false).isEditable)
        assertTrue(!row(visible = true, localReadonly = true, remoteReadonly = false).isEditable)
        assertTrue(!row(visible = true, localReadonly = false, remoteReadonly = true).isEditable)
    }
}
