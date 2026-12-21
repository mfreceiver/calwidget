package cn.vectory.calwidget.core.sync

import cn.vectory.calwidget.core.caldav.DiscoveredCalendar
import cn.vectory.calwidget.core.caldav.RemoteCalendarComponents
import cn.vectory.calwidget.core.caldav.RemoteCalendarPermission
import cn.vectory.calwidget.core.model.Account
import cn.vectory.calwidget.core.model.Calendar
import cn.vectory.calwidget.core.model.TodoCompat
import cn.vectory.calwidget.core.storage.TestDb
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CalendarDiscoveryMergerTest {

    private val origin = "https://dav.example.com"

    private fun discovered(
        href: String,
        displayName: String? = "工作",
        color: String? = "#E5484D",
        ctag: String? = "ctag-1",
        syncToken: String? = "token-1",
        remoteWritable: Boolean = true,
        permission: RemoteCalendarPermission = if (remoteWritable) RemoteCalendarPermission.WRITABLE else RemoteCalendarPermission.READ_ONLY,
        components: RemoteCalendarComponents = RemoteCalendarComponents.VEVENT,
    ) = DiscoveredCalendar(href, displayName, color, ctag, syncToken, remoteWritable, permission, components)

    private fun row(
        id: String,
        url: String,
        name: String = "旧名字",
        remoteColor: String? = null,
        remoteReadonly: Boolean = false,
        declared: Calendar.DeclaredComponents = Calendar.DeclaredComponents.UNKNOWN,
        eventsEnabled: Boolean = true,
        todosEnabled: Boolean = false,
        channelRevision: Long = 0L,
        todoCompat: TodoCompat = TodoCompat.OFF,
        remoteMissing: Boolean = false,
    ) = Calendar(
        id = id,
        accountId = Account.SINGLE_ACCOUNT_ID,
        remoteUrl = url,
        displayName = name,
        remoteColor = remoteColor,
        localColor = null,
        isVisible = true,
        isLocalReadonly = false,
        remoteReadonly = remoteReadonly,
        supportsSyncToken = true,
        ctag = null,
        syncToken = null,
        sortOrder = 0,
        updatedAtMs = 0L,
        declaredComponents = declared,
        eventsEnabled = eventsEnabled,
        todosEnabled = todosEnabled,
        channelRevision = channelRevision,
        todoCompat = todoCompat,
        remoteMissing = remoteMissing,
    )

    @Test
    fun `新行按宣告与全局类别开关推导通道`() {
        val h = TestDb()
        val merger = CalendarDiscoveryMerger(h.calendars) { origin }

        val event = merger.merge(discovered("/user/events/"), sortOrder = 5, nowMs = 100L, suiteEvents = true, suiteTodos = true)
        val eventRow = (event as CalendarDiscoveryMerger.Outcome.Added).calendar
        assertEquals("/user/events/", eventRow.remoteUrl)
        assertEquals("工作", eventRow.displayName)
        assertEquals("#E5484D", eventRow.remoteColor)
        assertEquals(5, eventRow.sortOrder)
        assertTrue(eventRow.eventsEnabled)
        assertFalse(eventRow.todosEnabled)
        assertEquals(Calendar.DeclaredComponents.VEVENT, eventRow.declaredComponents)
        assertTrue(eventRow.supportsSyncToken)
        assertTrue(eventRow.id.startsWith("cal-"))

        val closed = merger.merge(
            discovered("/user/todo-closed/", displayName = "待办", components = RemoteCalendarComponents.VTODO_ONLY),
            sortOrder = 6, nowMs = 100L, suiteEvents = true, suiteTodos = false,
        ) as CalendarDiscoveryMerger.Outcome.Added
        assertFalse(closed.calendar.eventsEnabled)
        assertFalse(closed.calendar.todosEnabled)

        val todo = merger.merge(
            discovered("/user/todo/", displayName = "  ", components = RemoteCalendarComponents.VTODO_ONLY),
            sortOrder = 7, nowMs = 100L, suiteEvents = false, suiteTodos = true,
        ) as CalendarDiscoveryMerger.Outcome.Added
        assertEquals("todo", todo.calendar.displayName)
        assertFalse(todo.calendar.eventsEnabled)
        assertTrue(todo.calendar.todosEnabled)
        assertEquals(TodoCompat.OFF, todo.calendar.todoCompat)

        val readonly = merger.merge(
            discovered("/user/readonly/", remoteWritable = false, permission = RemoteCalendarPermission.UNKNOWN),
            sortOrder = 8, nowMs = 100L, suiteEvents = true, suiteTodos = true,
        ) as CalendarDiscoveryMerger.Outcome.Added
        assertTrue(readonly.calendar.remoteReadonly)
        assertFalse(readonly.calendar.isLocalReadonly)
        assertTrue(readonly.calendar.isReadonly)
    }

    @Test
    fun `既有未分类行合并元数据并按新宣告修正通道`() {
        val h = TestDb()
        h.calendars.upsert(
            row(
                id = "legacy",
                url = "/user/legacy/",
                name = "旧名字",
                declared = Calendar.DeclaredComponents.UNKNOWN,
                eventsEnabled = true,
                todosEnabled = false,
            ),
        )
        val merger = CalendarDiscoveryMerger(h.calendars) { origin }

        val outcome = merger.merge(
            discovered(
                "/user/legacy/",
                displayName = "新名字",
                color = "#2F6BFF",
                components = RemoteCalendarComponents.VTODO_ONLY,
            ),
            sortOrder = 0, nowMs = 100L, suiteEvents = true, suiteTodos = true,
        ) as CalendarDiscoveryMerger.Outcome.Updated

        val merged = outcome.calendar
        assertEquals("legacy", merged.id)
        assertEquals("新名字", merged.displayName)
        assertEquals("#2F6BFF", merged.remoteColor)
        assertEquals(Calendar.DeclaredComponents.VTODO_ONLY, merged.declaredComponents)
        assertFalse(merged.eventsEnabled)
        assertTrue(merged.todosEnabled)
        assertEquals(0L, merged.channelRevision)
        assertEquals(1, h.calendars.list().count { it.remoteUrl == "/user/legacy/" })
    }

    @Test
    fun `用户已分类行只合并声明与元数据，通道保持显式选择`() {
        val h = TestDb()
        h.calendars.upsert(
            row(
                id = "explicit",
                url = "/user/explicit/",
                declared = Calendar.DeclaredComponents.VEVENT,
                eventsEnabled = true,
                todosEnabled = false,
                channelRevision = 2L,
            ),
        )
        val merger = CalendarDiscoveryMerger(h.calendars) { origin }

        val outcome = merger.merge(
            discovered(
                "/user/explicit/",
                displayName = "改名",
                color = "#112233",
                components = RemoteCalendarComponents.VTODO_ONLY,
            ),
            sortOrder = 0, nowMs = 100L, suiteEvents = true, suiteTodos = true,
        ) as CalendarDiscoveryMerger.Outcome.Updated

        assertEquals("改名", outcome.calendar.displayName)
        assertEquals("#112233", outcome.calendar.remoteColor)
        assertEquals(Calendar.DeclaredComponents.VTODO_ONLY, outcome.calendar.declaredComponents)
        assertTrue(outcome.calendar.eventsEnabled)
        assertFalse(outcome.calendar.todosEnabled)
        assertEquals(2L, outcome.calendar.channelRevision)
        assertEquals(2L, h.calendars.get("explicit")!!.channelRevision)
    }

    @Test
    fun `旧 VTODO 行观察到混合声明保留 LEGACY 授权并随类别开启待办`() {
        val h = TestDb()
        h.calendars.upsert(
            row(
                id = "mixed",
                url = "/user/mixed/",
                declared = Calendar.DeclaredComponents.VTODO,
                eventsEnabled = true,
                todosEnabled = true,
                todoCompat = TodoCompat.LEGACY,
            ),
        )
        val merger = CalendarDiscoveryMerger(h.calendars) { origin }

        val outcome = merger.merge(
            discovered("/user/mixed/", components = RemoteCalendarComponents.BOTH),
            sortOrder = 0, nowMs = 100L, suiteEvents = true, suiteTodos = true,
        ) as CalendarDiscoveryMerger.Outcome.Updated

        assertEquals(Calendar.DeclaredComponents.BOTH, outcome.calendar.declaredComponents)
        assertEquals(TodoCompat.LEGACY, outcome.calendar.todoCompat)
        assertTrue(outcome.calendar.eventsEnabled)
        assertTrue(outcome.calendar.todosEnabled)
    }

    @Test
    fun `冻结行只刷新远端颜色，不解冻也不改声明与通道`() {
        val h = TestDb()
        h.calendars.upsert(
            row(
                id = "frozen",
                url = "/user/frozen/",
                name = "冻结清单",
                declared = Calendar.DeclaredComponents.VEVENT,
                eventsEnabled = true,
                todosEnabled = false,
            ),
        )
        h.calendars.markRemoteMissing("frozen", true)
        val merger = CalendarDiscoveryMerger(h.calendars) { origin }

        val outcome = merger.merge(
            discovered(
                "/user/frozen/",
                displayName = "服务器改名",
                color = "#445566",
                remoteWritable = false,
                components = RemoteCalendarComponents.VTODO_ONLY,
            ),
            sortOrder = 0, nowMs = 100L, suiteEvents = true, suiteTodos = true,
        ) as CalendarDiscoveryMerger.Outcome.Updated

        assertTrue(outcome.calendar.remoteMissing)
        assertEquals("冻结清单", outcome.calendar.displayName)
        assertFalse(outcome.calendar.remoteReadonly)
        assertEquals("#445566", outcome.calendar.remoteColor)
        assertEquals(Calendar.DeclaredComponents.VEVENT, outcome.calendar.declaredComponents)
        assertTrue(outcome.calendar.eventsEnabled)
        assertFalse(outcome.calendar.todosEnabled)
        assertTrue(h.calendars.get("frozen")!!.remoteMissing)
    }

    @Test
    fun `未决创建同源路径跳过且不登记新行`() {
        val h = TestDb()
        h.calendars.upsert(row(id = "pending", url = "/user/pending-todo/", name = "旧名"))
        val merger = CalendarDiscoveryMerger(h.calendars) { origin }

        val outcome = merger.merge(
            discovered("/user/pending-todo", displayName = "新名"),
            sortOrder = 0, nowMs = 100L, suiteEvents = true, suiteTodos = true,
            pendingHref = "https://dav.example.com/user/pending-todo/",
        )

        assertTrue(outcome is CalendarDiscoveryMerger.Outcome.SkippedPending)
        assertEquals("旧名", h.calendars.get("pending")!!.displayName)
        assertEquals(1, h.calendars.list().count { it.remoteUrl == "/user/pending-todo/" })
    }

    @Test
    fun `尾斜杠差异仍匹配既有行而不重复建行`() {
        val h = TestDb()
        h.calendars.upsert(row(id = "work", url = "/user/work/", name = "工作"))
        val merger = CalendarDiscoveryMerger(h.calendars) { origin }

        val outcome = merger.merge(
            discovered("/user/work", displayName = "工作新名"),
            sortOrder = 0, nowMs = 100L, suiteEvents = true, suiteTodos = true,
        ) as CalendarDiscoveryMerger.Outcome.Updated

        assertEquals("work", outcome.calendar.id)
        assertEquals("工作新名", outcome.calendar.displayName)
        assertEquals(1, h.calendars.list().count { it.remoteUrl.trimEnd('/') == "/user/work" })
        assertNull(h.calendars.list().firstOrNull { it.id != "work" && it.remoteUrl == "/user/work" })
        assertNotNull(h.calendars.get("work"))
    }
}
