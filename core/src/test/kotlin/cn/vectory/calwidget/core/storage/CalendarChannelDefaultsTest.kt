package cn.vectory.calwidget.core.storage

import cn.vectory.calwidget.core.model.Account
import cn.vectory.calwidget.core.model.Calendar
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「任务 ↔ 服务器」从关到开时，对尚未分类（channel_revision = 0）的集合按服务器宣告能力补默认启用通道
 * （[CalendarRepository.applyDeclaredChannelDefaultsToUnclassified]）；用户已分类的集合一律不动。
 */
class CalendarChannelDefaultsTest {

    private fun legacyRow(
        id: String,
        declared: Calendar.DeclaredComponents,
        eventsEnabled: Boolean = true,
        todosEnabled: Boolean = false,
        channelRevision: Long = 0L,
    ) = Calendar(
        id = id,
        accountId = Account.SINGLE_ACCOUNT_ID,
        remoteUrl = "https://dav.example.com/$id/",
        displayName = id,
        remoteColor = null,
        localColor = null,
        isVisible = true,
        isLocalReadonly = false,
        remoteReadonly = false,
        supportsSyncToken = true,
        ctag = "ctag-1",
        syncToken = "tok-1",
        sortOrder = 0,
        updatedAtMs = 0L,
        declaredComponents = declared,
        eventsEnabled = eventsEnabled,
        todosEnabled = todosEnabled,
        eventsInitialized = true,
        todosInitialized = false,
        channelRevision = channelRevision,
    )

    private fun repository(): CalendarRepository {
        val db = openInMemorySchema()
        db.transaction { tx ->
            tx.exec(
                """INSERT INTO accounts (id, server_url, username, display_name, created_at_ms, updated_at_ms, account_generation)
                   VALUES (?, 'https://dav.example.com/', 'user', 'User', 1, 1, 1)""",
                Account.SINGLE_ACCOUNT_ID,
            )
        }
        val calendars = CalendarRepository(db, clock = { 1L })
        // 旧规则入库的四类集合：一律 events_enabled = 1 / todos_enabled = 0，且从未被用户分类。
        calendars.upsert(legacyRow("tasks", Calendar.DeclaredComponents.VTODO))
        calendars.upsert(legacyRow("mixed", Calendar.DeclaredComponents.BOTH))
        calendars.upsert(legacyRow("work", Calendar.DeclaredComponents.VEVENT))
        calendars.upsert(legacyRow("legacy", Calendar.DeclaredComponents.UNKNOWN))
        // 用户已在「日历管理」里分类过（哪怕结果与旧默认相同）：channel_revision > 0，不能被覆盖。
        calendars.upsert(legacyRow("mine", Calendar.DeclaredComponents.VTODO, eventsEnabled = false, todosEnabled = false, channelRevision = 2L))
        return calendars
    }

    @Test
    fun `开启待办类别时未分类集合按宣告能力补默认通道`() {
        val calendars = repository()

        assertEquals(3, calendars.applyDeclaredChannelDefaultsToUnclassified())

        val tasks = requireNotNull(calendars.get("tasks"))
        assertFalse(tasks.eventsEnabled)
        assertTrue(tasks.todosEnabled)
        // 自动分类不递增 revision：集合仍视为「未经用户分类」，后续类别开关变化或再次发现时仍可自动修正。
        assertEquals(0L, tasks.channelRevision)
        // 新开的待办通道必须从头完整对账；日程通道本就已初始化、游标不动。
        assertFalse(tasks.todosInitialized)
        assertTrue(tasks.eventsInitialized)
        assertEquals("ctag-1", tasks.ctag)
        assertEquals("tok-1", tasks.syncToken)

        val mixed = requireNotNull(calendars.get("mixed"))
        assertTrue(mixed.eventsEnabled && mixed.todosEnabled)
        assertEquals(0L, mixed.channelRevision)
        assertFalse(mixed.todosInitialized)

        // 纯日程集合的默认（只开日程）与旧规则一致：不改写、不动 revision。
        val work = requireNotNull(calendars.get("work"))
        assertTrue(work.eventsEnabled)
        assertFalse(work.todosEnabled)
        assertEquals(0L, work.channelRevision)

        // 未声明组件能力的集合按「支持全部」处理：两个通道都开。
        val legacy = requireNotNull(calendars.get("legacy"))
        assertTrue(legacy.eventsEnabled && legacy.todosEnabled)
        assertEquals(0L, legacy.channelRevision)

        // 用户分类过的集合保持原样。
        val mine = requireNotNull(calendars.get("mine"))
        assertFalse(mine.eventsEnabled)
        assertFalse(mine.todosEnabled)
        assertEquals(2L, mine.channelRevision)
    }

    @Test
    fun `重复调用幂等且不递增 revision`() {
        val calendars = repository()
        assertEquals(3, calendars.applyDeclaredChannelDefaultsToUnclassified())
        assertEquals(0, calendars.applyDeclaredChannelDefaultsToUnclassified())
        assertEquals(0L, calendars.get("tasks")!!.channelRevision)
        assertEquals(0L, calendars.get("mixed")!!.channelRevision)
    }

    @Test
    fun `类别关闭时对应通道不默认开启且类别变化后可再次修正`() {
        val calendars = repository()

        // 「任务 ↔ 服务器」关闭：独立待办集合两个通道都不开（否则「通道开、类别关」会让同步引擎扣住游标每轮全量重拉）。
        assertEquals(1, calendars.applyDeclaredChannelDefaultsToUnclassified(eventsEnabled = true, todosEnabled = false))
        val tasks = requireNotNull(calendars.get("tasks"))
        assertFalse(tasks.eventsEnabled || tasks.todosEnabled)
        assertTrue(calendars.get("mixed")!!.eventsEnabled)
        assertFalse(calendars.get("mixed")!!.todosEnabled)

        // 随后开启任务：独立待办 / 混合 / 未声明集合补开待办通道并触发完整对账。
        assertEquals(3, calendars.applyDeclaredChannelDefaultsToUnclassified(eventsEnabled = true, todosEnabled = true))
        assertTrue(calendars.get("tasks")!!.let { !it.eventsEnabled && it.todosEnabled && !it.todosInitialized })
        assertTrue(calendars.get("mixed")!!.todosEnabled)
        assertTrue(calendars.get("legacy")!!.todosEnabled)

        // 再关闭「日历 ↔ 服务器」：未分类集合的日程通道随之关闭，用户分类过的不动。
        assertEquals(3, calendars.applyDeclaredChannelDefaultsToUnclassified(eventsEnabled = false, todosEnabled = true))
        assertFalse(calendars.get("mixed")!!.eventsEnabled)
        assertFalse(calendars.get("work")!!.eventsEnabled)
        assertFalse(calendars.get("work")!!.todosEnabled)
        assertEquals(2L, calendars.get("mine")!!.channelRevision)
        // 自动分类全程不递增 revision。
        assertTrue(calendars.list().filter { it.id != "mine" }.all { it.channelRevision == 0L })
    }

    @Test
    fun `applyAutoChannelFlags 不改动用户分类过的集合`() {
        val calendars = repository()

        val mine = requireNotNull(calendars.applyAutoChannelFlags("mine", eventsEnabled = true, todosEnabled = true))
        assertFalse(mine.eventsEnabled || mine.todosEnabled)
        assertEquals(2L, mine.channelRevision)

        val tasks = requireNotNull(calendars.applyAutoChannelFlags("tasks", eventsEnabled = false, todosEnabled = true))
        assertFalse(tasks.eventsEnabled)
        assertTrue(tasks.todosEnabled)
        assertFalse(tasks.todosInitialized)
        assertEquals(0L, tasks.channelRevision)
        // 幂等：值未变化时不再改写（初始化状态保持）。
        assertFalse(requireNotNull(calendars.applyAutoChannelFlags("tasks", eventsEnabled = false, todosEnabled = true)).todosInitialized)
    }

    @Test
    fun `宣告能力对应的默认通道`() {
        // 独立待办集合只开待办；纯日程集合只开日程；混合 / 未声明两者都开（RFC 4791 §5.2.3 缺失视为支持全部）。
        for (declared in Calendar.DeclaredComponents.entries) {
            val events = declared != Calendar.DeclaredComponents.VTODO
            val todos = declared != Calendar.DeclaredComponents.VEVENT
            assertEquals(events, Calendar.defaultEventsEnabled(declared))
            assertEquals(todos, Calendar.defaultTodosEnabled(declared))
        }
        assertTrue(Calendar.defaultTodosEnabled(Calendar.DeclaredComponents.VTODO))
        assertTrue(Calendar.defaultEventsEnabled(Calendar.DeclaredComponents.VEVENT))
        assertTrue(Calendar.defaultEventsEnabled(Calendar.DeclaredComponents.BOTH) && Calendar.defaultTodosEnabled(Calendar.DeclaredComponents.BOTH))
    }
}
