package cn.vectory.calwidget.core.storage

import cn.vectory.calwidget.core.model.TodoCompat
import cn.vectory.calwidget.core.model.Account
import cn.vectory.calwidget.core.model.Calendar
import cn.vectory.calwidget.core.model.Calendar.DeclaredComponents
import cn.vectory.calwidget.core.model.ChannelDecision
import cn.vectory.calwidget.core.model.Calendar.DeclaredComponents.ABSENT
import cn.vectory.calwidget.core.model.Calendar.DeclaredComponents.BOTH
import cn.vectory.calwidget.core.model.Calendar.DeclaredComponents.OTHER
import cn.vectory.calwidget.core.model.Calendar.DeclaredComponents.UNKNOWN
import cn.vectory.calwidget.core.model.Calendar.DeclaredComponents.VEVENT
import cn.vectory.calwidget.core.model.Calendar.DeclaredComponents.VTODO
import cn.vectory.calwidget.core.model.Calendar.DeclaredComponents.VTODO_MIXED
import cn.vectory.calwidget.core.model.Calendar.DeclaredComponents.VTODO_ONLY
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 全局同步类别开关变化时，对尚未分类（channel_revision = 0）的集合按服务器宣告能力修正默认启用通道
 * （[CalendarRepository.applyDeclaredChannelDefaultsToUnclassified]，决策由 [Calendar] 统一提供）；
 * 用户已分类的集合一律不动；旧未核实行（UNKNOWN / 旧 VTODO）的既有日程通道不因默认公式收紧而清零。
 */
class CalendarChannelDefaultsTest {

    private fun legacyRow(
        id: String,
        declared: Calendar.DeclaredComponents,
        eventsEnabled: Boolean = true,
        todosEnabled: Boolean = false,
        channelRevision: Long = 0L,
        todoCompat: TodoCompat = TodoCompat.OFF,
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
        todosInitialized = todosEnabled,
        channelRevision = channelRevision,
        todoCompat = todoCompat,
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
        calendars.upsert(legacyRow("tasks", VTODO_ONLY))
        calendars.upsert(legacyRow("mixed", BOTH))
        calendars.upsert(legacyRow("work", VEVENT))
        calendars.upsert(legacyRow("legacy", UNKNOWN))
        // 用户已在「日历管理」里分类过（哪怕结果与旧默认相同）：channel_revision > 0，不能被覆盖。
        calendars.upsert(legacyRow("mine", VTODO_ONLY, eventsEnabled = false, todosEnabled = false, channelRevision = 2L))
        return calendars
    }

    @Test
    fun `开启待办类别时未分类集合只按明确声明修正`() {
        val calendars = repository()

        // 四行夹具只有独立待办集合需要修正（日程关、待办开）；混合 / 纯日程 / 未声明的日程通道本就正确。
        assertEquals(1, calendars.applyDeclaredChannelDefaultsToUnclassified())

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

        // 混合集合：类别开启也不自动补开待办（须在「兼容其他集合」逐个确认），日程保持。
        val mixed = requireNotNull(calendars.get("mixed"))
        assertTrue(mixed.eventsEnabled)
        assertFalse(mixed.todosEnabled)
        assertEquals(0L, mixed.channelRevision)
        assertEquals(TodoCompat.OFF, mixed.todoCompat)

        // 纯日程集合的默认（只开日程）与旧规则一致：不改写、不动 revision。
        val work = requireNotNull(calendars.get("work"))
        assertTrue(work.eventsEnabled)
        assertFalse(work.todosEnabled)
        assertEquals(0L, work.channelRevision)

        // 未声明组件能力的旧集合：保留原来开启的日程通道，待办默认不自动补开。
        val legacy = requireNotNull(calendars.get("legacy"))
        assertTrue(legacy.eventsEnabled)
        assertFalse(legacy.todosEnabled)
        assertEquals(0L, legacy.channelRevision)
        assertEquals(TodoCompat.OFF, legacy.todoCompat)

        // 用户分类过的集合保持原样。
        val mine = requireNotNull(calendars.get("mine"))
        assertFalse(mine.eventsEnabled)
        assertFalse(mine.todosEnabled)
        assertEquals(2L, mine.channelRevision)
    }

    @Test
    fun `重复调用幂等且不递增 revision`() {
        val calendars = repository()
        assertEquals(1, calendars.applyDeclaredChannelDefaultsToUnclassified())
        assertEquals(0, calendars.applyDeclaredChannelDefaultsToUnclassified())
        assertEquals(0L, calendars.get("tasks")!!.channelRevision)
        assertEquals(0L, calendars.get("mixed")!!.channelRevision)
    }

    @Test
    fun `类别关闭时对应通道不默认开启且类别变化后可再次修正`() {
        val calendars = repository()

        // 「任务 ↔ 服务器」关闭：独立待办集合的待办通道随之关闭（否则「通道开、类别关」会让同步引擎扣住游标每轮全量重拉）。
        assertEquals(1, calendars.applyDeclaredChannelDefaultsToUnclassified(eventsEnabled = true, todosEnabled = false))
        val tasks = requireNotNull(calendars.get("tasks"))
        assertFalse(tasks.eventsEnabled || tasks.todosEnabled)
        assertTrue(calendars.get("mixed")!!.eventsEnabled)
        assertFalse(calendars.get("mixed")!!.todosEnabled)

        // 随后开启任务：只有独立待办集合补开待办通道并触发完整对账；混合 / 未声明集合不自动补开。
        assertEquals(1, calendars.applyDeclaredChannelDefaultsToUnclassified(eventsEnabled = true, todosEnabled = true))
        assertTrue(calendars.get("tasks")!!.let { !it.eventsEnabled && it.todosEnabled && !it.todosInitialized })
        assertFalse(calendars.get("mixed")!!.todosEnabled)
        assertFalse(calendars.get("legacy")!!.todosEnabled)

        // 再关闭「日历 ↔ 服务器」：混合 / 纯日程集合的日程通道随之关闭；未声明的旧行程通道是历史选择、
        // 默认公式无法在重新开启时还原，因此暂停期间保持开启；用户分类过的不动。
        assertEquals(2, calendars.applyDeclaredChannelDefaultsToUnclassified(eventsEnabled = false, todosEnabled = true))
        assertFalse(calendars.get("mixed")!!.eventsEnabled)
        assertFalse(calendars.get("work")!!.eventsEnabled)
        assertFalse(calendars.get("work")!!.todosEnabled)
        assertTrue(calendars.get("legacy")!!.eventsEnabled)
        assertEquals(2L, calendars.get("mine")!!.channelRevision)
        // 自动分类全程不递增 revision。
        assertTrue(calendars.list().filter { it.id != "mine" }.all { it.channelRevision == 0L })

        // 重新开启「日历 ↔ 服务器」：混合 / 纯日程按默认公式恢复，未声明的旧行程通道始终未丢。
        assertEquals(2, calendars.applyDeclaredChannelDefaultsToUnclassified(eventsEnabled = true, todosEnabled = true))
        assertTrue(calendars.get("mixed")!!.eventsEnabled)
        assertTrue(calendars.get("work")!!.eventsEnabled)
        assertTrue(calendars.get("legacy")!!.eventsEnabled)
        assertFalse(calendars.get("legacy")!!.todosEnabled)
    }

    @Test
    fun `旧 UNKNOWN 日程开与关两种历史值在全局关闭再开启后保持不变`() {
        val db = openInMemorySchema()
        db.transaction { tx ->
            tx.exec(
                """INSERT INTO accounts (id, server_url, username, display_name, created_at_ms, updated_at_ms, account_generation)
                   VALUES (?, 'https://dav.example.com/', 'user', 'User', 1, 1, 1)""",
                Account.SINGLE_ACCOUNT_ID,
            )
        }
        val calendars = CalendarRepository(db, clock = { 1L })
        calendars.upsert(legacyRow("legacy-on", UNKNOWN, eventsEnabled = true))
        calendars.upsert(legacyRow("legacy-off", UNKNOWN, eventsEnabled = false))
        calendars.upsert(legacyRow("old-vtodo-on", VTODO, eventsEnabled = true))
        calendars.upsert(legacyRow("old-vtodo-off", VTODO, eventsEnabled = false))
        calendars.upsert(legacyRow("absent-on", ABSENT, eventsEnabled = true))
        calendars.upsert(legacyRow("other-on", OTHER, eventsEnabled = true))

        // 全局关闭日程类别：可由公式重开的（ABSENT）关闭；OTHER 明确不含 VEVENT 属合法收紧；
        // UNKNOWN / 旧 VTODO 行的历史选择保持。
        assertEquals(2, calendars.applyDeclaredChannelDefaultsToUnclassified(eventsEnabled = false, todosEnabled = false))
        assertTrue(calendars.get("legacy-on")!!.eventsEnabled)
        assertFalse(calendars.get("legacy-off")!!.eventsEnabled)
        assertTrue(calendars.get("old-vtodo-on")!!.eventsEnabled)
        assertFalse(calendars.get("old-vtodo-off")!!.eventsEnabled)
        assertFalse(calendars.get("absent-on")!!.eventsEnabled)
        assertFalse(calendars.get("other-on")!!.eventsEnabled)

        // 全局重新开启：ABSENT 行恢复；历史开 / 关两种值均不变；待办通道不因旧 VTODO 自动补开。
        assertEquals(1, calendars.applyDeclaredChannelDefaultsToUnclassified(eventsEnabled = true, todosEnabled = true))
        assertTrue(calendars.get("legacy-on")!!.eventsEnabled)
        assertFalse(calendars.get("legacy-off")!!.eventsEnabled)
        assertTrue(calendars.get("old-vtodo-on")!!.eventsEnabled)
        assertFalse(calendars.get("old-vtodo-off")!!.eventsEnabled)
        assertTrue(calendars.get("absent-on")!!.eventsEnabled)
        assertFalse(calendars.get("other-on")!!.eventsEnabled)
        assertFalse(calendars.get("old-vtodo-on")!!.todosEnabled)
        assertTrue(calendars.list().all { it.channelRevision == 0L && it.todoCompat == TodoCompat.OFF })
    }

    @Test
    fun `LEGACY 授权在全局暂停与单类别请求下保持且待办通道随类别恢复`() {
        val db = openInMemorySchema()
        db.transaction { tx ->
            tx.exec(
                """INSERT INTO accounts (id, server_url, username, display_name, created_at_ms, updated_at_ms, account_generation)
                   VALUES (?, 'https://dav.example.com/', 'user', 'User', 1, 1, 1)""",
                Account.SINGLE_ACCOUNT_ID,
            )
        }
        val calendars = CalendarRepository(db, clock = { 1L })
        val legacy = calendars.upsert(legacyRow("legacy-mixed", BOTH, eventsEnabled = true, todosEnabled = true, todoCompat = TodoCompat.LEGACY))
        assertEquals(TodoCompat.LEGACY, legacy.todoCompat)

        // 关闭日程类别（单类别请求期间）：混合行日程通道随类别关闭（可由公式恢复），待办通道与 LEGACY 授权原样保留。
        assertEquals(1, calendars.applyDeclaredChannelDefaultsToUnclassified(eventsEnabled = false, todosEnabled = true))
        val paused = calendars.get("legacy-mixed")!!
        assertFalse(paused.eventsEnabled)
        assertTrue(paused.todosEnabled)
        assertEquals(TodoCompat.LEGACY, paused.todoCompat)
        assertEquals(0L, paused.channelRevision)

        // 日程恢复、关闭待办类别：日程按公式恢复；LEGACY 行的待办通道随类别关闭，但兼容授权保留（不是 OFF）。同一行的两处调整计 1 行。
        assertEquals(1, calendars.applyDeclaredChannelDefaultsToUnclassified(eventsEnabled = true, todosEnabled = false))
        val frozen = calendars.get("legacy-mixed")!!
        assertTrue(frozen.eventsEnabled)
        assertFalse(frozen.todosEnabled)
        assertEquals(TodoCompat.LEGACY, frozen.todoCompat)

        // 重新开启待办类别：LEGACY 授权使待办通道恢复并触发完整对账。
        assertEquals(1, calendars.applyDeclaredChannelDefaultsToUnclassified(eventsEnabled = true, todosEnabled = true))
        val restored = calendars.get("legacy-mixed")!!
        assertTrue(restored.eventsEnabled && restored.todosEnabled)
        assertFalse(restored.todosInitialized)
        assertEquals(TodoCompat.LEGACY, restored.todoCompat)
        assertEquals(0L, restored.channelRevision)
    }

    @Test
    fun `旧 VTODO 行不自动转入兼容且复核为混合时仅在原已启用待办下转 LEGACY`() {
        val db = openInMemorySchema()
        db.transaction { tx ->
            tx.exec(
                """INSERT INTO accounts (id, server_url, username, display_name, created_at_ms, updated_at_ms, account_generation)
                   VALUES (?, 'https://dav.example.com/', 'user', 'User', 1, 1, 1)""",
                Account.SINGLE_ACCOUNT_ID,
            )
        }
        val calendars = CalendarRepository(db, clock = { 1L })
        calendars.upsert(legacyRow("old-vtodo", VTODO, eventsEnabled = true, todosEnabled = false))
        // 旧 VTODO 不等于 VTODO_ONLY：类别开启不补开待办、不清日程。
        assertEquals(0, calendars.applyDeclaredChannelDefaultsToUnclassified())
        val row = calendars.get("old-vtodo")!!
        assertTrue(row.eventsEnabled)
        assertFalse(row.todosEnabled)
        assertEquals(TodoCompat.OFF, row.todoCompat)

        // 重新发现把它复核为混合：原未启用待办 → 不转 LEGACY；原已启用待办 → 转 LEGACY。
        val asMixed = Calendar.mergeDeclared(row, BOTH)
        assertEquals(BOTH, asMixed.declaredComponents)
        assertEquals(TodoCompat.OFF, asMixed.todoCompat)
        val enabled = row.copy(todosEnabled = true)
        assertEquals(TodoCompat.LEGACY, Calendar.mergeDeclared(enabled, BOTH).todoCompat)
        assertEquals(TodoCompat.LEGACY, Calendar.mergeDeclared(enabled, VTODO_MIXED).todoCompat)
        assertEquals(TodoCompat.OFF, Calendar.mergeDeclared(enabled, VTODO_ONLY).todoCompat)
        assertEquals(TodoCompat.OFF, Calendar.mergeDeclared(enabled, UNKNOWN).todoCompat)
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
    fun `新发现集合的默认通道按宣告矩阵与类别开关推导`() {
        val on = ChannelDecision(VEVENT, true, false, TodoCompat.OFF)
        assertEquals(on, Calendar.channelsForNewRow(VEVENT, true, true))
        assertEquals(ChannelDecision(VTODO_ONLY, false, true, TodoCompat.OFF), Calendar.channelsForNewRow(VTODO_ONLY, true, true))
        assertEquals(ChannelDecision(BOTH, true, false, TodoCompat.OFF), Calendar.channelsForNewRow(BOTH, true, true))
        assertEquals(Calendar.channelsForNewRow(ABSENT, true, true), Calendar.channelsForNewRow(VEVENT, true, true).copy(declaredComponents = ABSENT))
        for (declared in listOf(UNKNOWN, VTODO, VTODO_MIXED, OTHER)) {
            assertEquals(ChannelDecision(declared, false, false, TodoCompat.OFF), Calendar.channelsForNewRow(declared, true, true))
        }
        // 类别关闭时对应通道不默认开启。
        assertEquals(ChannelDecision(VTODO_ONLY, false, false, TodoCompat.OFF), Calendar.channelsForNewRow(VTODO_ONLY, true, false))
        assertEquals(ChannelDecision(VEVENT, false, false, TodoCompat.OFF), Calendar.channelsForNewRow(VEVENT, false, true))
    }

    @Test
    fun `重新发现合并声明与通道的规则`() {
        val base = legacyRow("c", UNKNOWN, eventsEnabled = true)
        // (1) 新声明 UNKNOWN 不覆盖旧的非 UNKNOWN 声明。
        assertEquals(VEVENT, Calendar.mergeDeclared(base.copy(declaredComponents = VEVENT), UNKNOWN).declaredComponents)
        assertEquals(UNKNOWN, Calendar.mergeDeclared(base, UNKNOWN).declaredComponents)
        assertEquals(BOTH, Calendar.mergeDeclared(base, BOTH).declaredComponents)
        // (2) 可靠复核为 VTODO_ONLY 的未分类旧行允许修正为仅待办；UNKNOWN / ABSENT 不关闭已开通道。
        val verified = Calendar.channelsForUnclassified(base, VTODO_ONLY, true, true)
        assertFalse(verified.eventsEnabled)
        assertTrue(verified.todosEnabled)
        val kept = Calendar.channelsForUnclassified(base, UNKNOWN, true, true)
        assertTrue(kept.eventsEnabled)
        assertFalse(kept.todosEnabled)
        assertTrue(Calendar.channelsForUnclassified(base, ABSENT, false, false).eventsEnabled)
        // 类别关闭时补开不生效，但可靠声明的收紧仍生效。
        val paused = Calendar.channelsForUnclassified(base, VTODO_ONLY, true, false)
        assertFalse(paused.eventsEnabled || paused.todosEnabled)
        // (3) LEGACY 行保持待办通道现值，不因新声明为 VEVENT 而关闭。
        val legacyRow = base.copy(todosEnabled = true, todoCompat = TodoCompat.LEGACY)
        val legacy = Calendar.channelsForUnclassified(legacyRow, VEVENT, true, true)
        assertTrue(legacy.eventsEnabled && legacy.todosEnabled)
        assertEquals(TodoCompat.LEGACY, legacy.todoCompat)
        // 兼容 OFF 的行：可靠声明不含 VTODO 才关闭待办通道。
        assertFalse(Calendar.channelsForUnclassified(base.copy(todosEnabled = true), VEVENT, true, true).todosEnabled)
        assertTrue(Calendar.channelsForUnclassified(base.copy(todosEnabled = true), VTODO_MIXED, true, true).todosEnabled)
    }

    @Test
    fun `宣告能力对应的默认通道`() {
        // 独立待办集合只开待办；纯日程 / 混合 / 空集合只开日程；旧 VTODO、混合待办、其他与未声明两者都不开。
        for (declared in Calendar.DeclaredComponents.entries) {
            val events = declared in setOf(VEVENT, BOTH, ABSENT)
            val todos = declared == VTODO_ONLY
            assertEquals(events, Calendar.defaultEventsEnabled(declared))
            assertEquals(todos, Calendar.defaultTodosEnabled(declared))
        }
        assertTrue(Calendar.defaultTodosEnabled(VTODO_ONLY))
        assertFalse(Calendar.defaultEventsEnabled(VTODO_ONLY))
        assertFalse(Calendar.defaultTodosEnabled(VTODO))
        assertFalse(Calendar.defaultEventsEnabled(VTODO))
        assertTrue(Calendar.defaultEventsEnabled(VEVENT))
        assertFalse(Calendar.defaultTodosEnabled(VEVENT))
        assertTrue(Calendar.defaultEventsEnabled(BOTH) && !Calendar.defaultTodosEnabled(BOTH))
        assertTrue(Calendar.defaultEventsEnabled(ABSENT) && !Calendar.defaultTodosEnabled(ABSENT))
        assertFalse(Calendar.defaultEventsEnabled(UNKNOWN) || Calendar.defaultTodosEnabled(UNKNOWN))
    }
}
