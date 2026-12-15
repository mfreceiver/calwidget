package cn.vectory.calwidget.ui.editor

import cn.vectory.calwidget.core.domain.AlarmId
import cn.vectory.calwidget.core.domain.ReminderPlanner
import cn.vectory.calwidget.core.domain.WidgetAgendaProjector
import cn.vectory.calwidget.core.ical.AlarmTrigger
import cn.vectory.calwidget.core.ical.DefaultIcsEditor
import cn.vectory.calwidget.core.ical.IcsEditor
import cn.vectory.calwidget.core.ical.IcsText
import cn.vectory.calwidget.core.model.Account
import cn.vectory.calwidget.core.model.Calendar
import cn.vectory.calwidget.core.model.CalendarColor
import cn.vectory.calwidget.core.model.Event
import cn.vectory.calwidget.core.model.EventTiming
import cn.vectory.calwidget.core.model.OutboxOpKind
import cn.vectory.calwidget.core.model.RecurrencePreset
import cn.vectory.calwidget.core.model.ReminderSpec
import cn.vectory.calwidget.core.model.RruleEdit
import cn.vectory.calwidget.core.model.SyncStatus
import cn.vectory.calwidget.core.series.AlarmSpec
import cn.vectory.calwidget.core.series.Completeness
import cn.vectory.calwidget.core.series.DateRange
import cn.vectory.calwidget.core.series.ExpansionBudget
import cn.vectory.calwidget.core.series.InstantRange
import cn.vectory.calwidget.core.series.OccurrenceId
import cn.vectory.calwidget.core.series.QueryWindow
import cn.vectory.calwidget.core.storage.AccountRepository
import cn.vectory.calwidget.core.storage.CalendarRepository
import cn.vectory.calwidget.core.storage.DefaultSeriesRepository
import cn.vectory.calwidget.core.storage.EventRepository
import cn.vectory.calwidget.core.storage.OutboxRepository
import cn.vectory.calwidget.core.storage.SchemaMigrator
import cn.vectory.calwidget.core.storage.SqlDatabase
import cn.vectory.calwidget.core.storage.SqlRow
import cn.vectory.calwidget.core.storage.SqlTx
import cn.vectory.calwidget.core.storage.draftOf
import cn.vectory.calwidget.reminder.AlarmAppointment
import cn.vectory.calwidget.reminder.readReminderCandidates
import cn.vectory.calwidget.ui.settings.ReminderChoices
import cn.vectory.calwidget.widget.AgendaRow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.sql.Connection
import java.sql.DriverManager
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.sql.SQLException
import java.sql.Statement
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.util.concurrent.locks.ReentrantLock

/**
 * 全能编辑器纯 JVM 保真测试（不触碰 Android `Bundle` / `Log`）：
 * 以真实 SQLite（JDBC）+ 真实 [EventRepository] **直接驱动生产端的纯逻辑入口**——[initialEditorState]（读取既有事件 →
 * [FullEditorUiState]）、[editorDraftOf]（状态 → 草稿）与 [executeEditorSave]（编辑 + 换日历单事务落库）——验证
 * 「读取既有事件 → 编辑器状态（保留原提醒）→ 草稿 → 落库 → 挂件投影 / 提醒身份」全链路。
 *
 * 本文件不再镜像 `FullEditorViewModel` 的 `loadExisting` / `draft()`：生产端一旦把 `save()` 的写路径改回两次仓储调用、
 * 或让状态初始化 / 草稿构造漂移（例如把绝对提醒谎称为某个分钟选项），这里的端到端断言立即失败。
 * 语料 100% 合成，无任何真实隐私信息。
 */
class FullEditorLogicFidelityTest {
    private val shanghai: ZoneId = ZoneId.of("Asia/Shanghai")
    private val editor: IcsEditor = DefaultIcsEditor()
    private val budget = ExpansionBudget(1_000_000L, 500L)
    private val day = LocalDate.of(2026, 6, 2)

    // ----------------------------------------------------------------纯逻辑：FullEditorUiState 校验矩阵

    @Test
    fun `保留原提醒不改变可保存性与时间校验`() {
        val loaded = FullEditorUiState(
            loading = false, eventId = "row-1", title = "合成周同步", calendarId = "work",
            startDate = day, startTime = LocalTime.of(14, 0), endDate = day, endTime = LocalTime.of(15, 0), zoneId = shanghai,
            reminderMinutes = 15, preserveOriginalReminders = true, originalAlarmCount = 2,
        )
        assertTrue(loaded.preserveOriginalReminders)
        assertEquals(2, loaded.originalAlarmCount)
        assertFalse(loaded.isNew)
        assertTrue(loaded.timeValid)
        assertTrue(loaded.canSave)
        assertTrue(loaded.keepsOriginalReminders)

        // 标题空白 / 日历缺失 / 进行中状态：意图字段不参与放行
        assertFalse(loaded.copy(title = "   ").canSave)
        assertFalse(loaded.copy(calendarId = null).canSave)
        assertFalse(loaded.copy(loading = true).canSave)
        assertFalse(loaded.copy(saving = true).canSave)
        assertFalse(loaded.copy(deleting = true).canSave)
        assertFalse(loaded.copy(eventMissing = true).canSave)

        // 定时：结束必须晚于开始（同一瞬间也不行）；跨日合法
        val sameInstant = loaded.copy(endTime = LocalTime.of(14, 0))
        assertFalse(sameInstant.timeValid)
        assertFalse(sameInstant.canSave)
        assertFalse(loaded.copy(endTime = LocalTime.of(13, 0)).canSave)
        assertTrue(loaded.copy(endDate = day.plusDays(1), endTime = LocalTime.of(9, 0)).timeValid)
        assertTrue(loaded.copy(endDate = day.plusDays(1), endTime = LocalTime.of(9, 0)).canSave)
        // 结束日早于开始日（即使墙钟更晚）→ 非法：区间按瞬时比较
        val endBeforeStart = loaded.copy(endDate = day.minusDays(1), endTime = LocalTime.of(23, 59))
        assertFalse(endBeforeStart.timeValid)

        // 全天：[today, today] 合法，结束日早于开始日非法；切换全天语义会清掉保留意图（重复设置同值不清）
        val allDay = loaded.copy(allDay = true, endDate = day)
        assertTrue(allDay.timeValid)
        assertTrue(allDay.canSave)
        assertFalse(loaded.copy(allDay = true, endDate = day.minusDays(1)).canSave)
        assertFalse(loaded.withAllDay(true).preserveOriginalReminders)
        assertEquals(loaded, loaded.withAllDay(false))
        assertTrue(loaded.withAllDay(false).preserveOriginalReminders)

        // 草稿：合法状态产出草稿并携带意图（保留时彻底不构造 ReminderSpec）；标题空白或时间非法产出 null（与 save() 的拦截一致）
        val draft = editorDraftOf(loaded, RruleEdit.None)
        assertNotNull(draft)
        assertTrue(draft!!.preserveOriginalAlarms)
        assertEquals(emptyList<ReminderSpec>(), draft.reminders)
        assertNull(editorDraftOf(loaded.copy(title = " "), RruleEdit.None))
        assertNull(editorDraftOf(loaded.copy(endTime = LocalTime.of(14, 0)), RruleEdit.None))
        assertNull(editorDraftOf(loaded.copy(allDay = true, endDate = day.minusDays(1)), RruleEdit.None))
    }

    @Test
    fun `保留原提醒时自定义提醒与重复次数校验独立`() {
        val base = FullEditorUiState(
            loading = false, eventId = "row-1", title = "合成周同步", calendarId = "work",
            startDate = day, endDate = day, zoneId = shanghai,
            reminderMinutes = 15, preserveOriginalReminders = true, originalAlarmCount = 2,
        )

        // 自定义提醒：选了自定义但文本非法 → 不可保存；全天模式下定时自定义控件不参与
        val badCustom = base.copy(customReminderSelected = true, customMinutesText = "", reminderMinutes = null)
        assertFalse(badCustom.customReminderValid)
        assertFalse(badCustom.canSave)
        assertTrue(badCustom.copy(allDay = true, endDate = day).customReminderValid)
        assertTrue(badCustom.copy(allDay = true, endDate = day).canSave)
        // 经生产路径显式选择自定义 90 分钟：保留意图清除，草稿按控件构造出单条提醒
        val goodCustom = base.explicitReminderChoice {
            it.copy(customReminderSelected = true, customMinutesText = "90", customMinutes = 90, reminderMinutes = 90)
        }
        assertTrue(goodCustom.customReminderValid)
        assertTrue(goodCustom.canSave)
        assertFalse(goodCustom.preserveOriginalReminders)
        assertEquals(2, goodCustom.originalAlarmCount)
        val goodCustomDraft = editorDraftOf(goodCustom, RruleEdit.None)!!
        assertEquals(listOf(ReminderSpec.BeforeStart(90)), goodCustomDraft.reminders)
        assertFalse(goodCustomDraft.preserveOriginalAlarms)

        // 原 RRULE 无法映射为预设（BYMONTHDAY）→ 保持原规则：次数文本不参与校验，重复编辑为 KeepOriginal
        val keep = base.copy(
            preset = null, keepOriginalRrule = true, originalRruleText = "FREQ=MONTHLY;COUNT=25;INTERVAL=1;BYMONTHDAY=10",
            end = RecurrenceEnd.COUNT, countText = "",
        )
        assertTrue(keep.countValid)
        assertTrue(keep.canSave)
        assertEquals(RruleEdit.KeepOriginal, editorDraftOf(keep, RruleEdit.KeepOriginal)!!.recurrence)

        // 选了预设 + 按次数结束：次数文本越界 → 不可保存；NEVER / UNTIL 结束时次数文本不参与
        val counted = base.copy(
            preset = RecurrencePreset(RecurrencePreset.Freq.DAILY), keepOriginalRrule = false,
            end = RecurrenceEnd.COUNT, countText = "0", count = 5,
        )
        assertFalse(counted.countValid)
        assertFalse(counted.canSave)
        val twelve = counted.copy(countText = "12", count = 12)
        assertTrue(twelve.canSave)
        assertTrue(counted.copy(end = RecurrenceEnd.NEVER).countValid)
        assertTrue(counted.copy(end = RecurrenceEnd.UNTIL).countValid)
        // 草稿原样携带重复编辑：按次数 → 预设只带 count；按日期 → 预设只带 until
        val countEdit = RruleEdit.Preset(RecurrencePreset(RecurrencePreset.Freq.DAILY, count = 12, until = null))
        assertEquals(countEdit, editorDraftOf(twelve, countEdit)!!.recurrence)
        val untilEdit = RruleEdit.Preset(RecurrencePreset(RecurrencePreset.Freq.DAILY, count = null, until = day.plusMonths(2)))
        assertEquals(untilEdit, editorDraftOf(counted.copy(end = RecurrenceEnd.UNTIL, until = day.plusMonths(2)), untilEdit)!!.recurrence)
        assertNull(untilEdit.preset.count)
        assertEquals(day.plusMonths(2), untilEdit.preset.until)
    }

    // ----------------------------------------------------------------端到端：真实 SQLite + 真实仓储，直接驱动生产纯逻辑入口

    @Test
    fun `initialEditorState 与仓储 draftOf 的草稿语义一致且保留原提醒意图随草稿携带`() {
        EditorStore().use { store ->
            val event = store.insert(store.work, FIDELITY_UID, fidelityIcs(FIDELITY_UID))
            val state = initialEditorState(event, editor, shanghai)

            // 状态：双 -PT15M 无法准确回显为单个选项，置空并显示「保留原提醒（2 个）」
            assertEquals("合成周同步", state.title)
            assertNull(state.reminderMinutes)
            assertFalse(state.customReminderSelected)
            assertEquals(2, state.originalAlarmCount)
            assertTrue(state.preserveOriginalReminders)
            assertTrue(state.keepsOriginalReminders)
            assertEquals(shanghai, state.zoneId)
            assertFalse(state.floating)
            assertEquals(LocalTime.of(14, 0), state.startTime)
            assertEquals(LocalTime.of(15, 0), state.endTime)
            assertEquals("线上会议室 Z", state.location)
            assertEquals("多字节中文描述行，用于验证逐字节保留", state.description)
            assertFalse(state.isNew)
            assertTrue(state.canSave)

            val fromDraftOf = draftOf(event, editor, shanghai, preserveOriginalAlarms = true)
            val fromState = editorDraftOf(state, RruleEdit.None)!!
            // 保留原提醒时编辑器草稿彻底不构造 ReminderSpec（既有 VALARM 原样写回）；仓储 draftOf 则给出可回显的单条规格
            assertEquals(fromDraftOf.copy(reminders = emptyList()), fromState)
            assertEquals("合成周同步", fromState.summary)
            assertEquals(
                EventTiming.Timed(Instant.parse("2026-06-02T06:00:00Z"), Instant.parse("2026-06-02T07:00:00Z"), floating = false),
                fromState.timing,
            )
            assertEquals(emptyList<ReminderSpec>(), fromState.reminders)
            assertEquals(listOf(ReminderSpec.BeforeStart(15)), fromDraftOf.reminders)
            assertEquals(RruleEdit.None, fromState.recurrence)
            assertTrue(fromState.preserveOriginalAlarms)
            // draftOf 缺省不保留；只有显式传入才携带意图
            assertFalse(draftOf(event, editor, shanghai).preserveOriginalAlarms)

            // 只改标题 / 地点 / 日历：意图随 copy 携带；显式改提醒选择才放弃
            val edited = state.copy(title = " 改名 ", location = " 会议室 B ", calendarId = store.home.id)
            assertTrue(edited.preserveOriginalReminders)
            assertEquals(2, edited.originalAlarmCount)
            val editedDraft = editorDraftOf(edited, RruleEdit.None)!!
            assertEquals("改名", editedDraft.summary)
            assertEquals("会议室 B", editedDraft.location)
            assertTrue(editedDraft.preserveOriginalAlarms)
            assertEquals(fromState.reminders, editedDraft.reminders)
            val chosen = edited.explicitReminderChoice { it.copy(reminderMinutes = 30) }
            assertFalse(chosen.preserveOriginalReminders)
            assertFalse(chosen.keepsOriginalReminders)
            assertEquals(2, chosen.originalAlarmCount)
            assertEquals(listOf(ReminderSpec.BeforeStart(30)), editorDraftOf(chosen, RruleEdit.None)!!.reminders)
        }
    }

    @Test
    fun `编辑换日历单事务后挂件行与提醒身份保真`() {
        EditorStore().use { store ->
            val event = store.insert(store.work, FIDELITY_UID, fidelityIcs(FIDELITY_UID))
            assertEquals(SyncStatus.CLEAN, event.syncStatus)
            val now = Instant.parse("2026-06-01T00:00:00Z")
            val today = LocalDate.of(2026, 6, 1)
            val originalAlarms = alarmBlocks(event.icalendarData)
            assertEquals(3, originalAlarms.size)

            val alarmKeysBefore = alarmIdentities(store, now).map { it.first }
            assertEquals(2, alarmKeysBefore.size)
            assertEquals(2, alarmKeysBefore.toSet().size)

            // 第一步：只改标题、不换日历 → 提醒身份（AlarmId 编码键 / index / 触发时刻）必须与编辑前完全一致
            val state = initialEditorState(event, editor, shanghai)
            val renamedState = state.copy(title = "改名后的周同步")
            executeEditorSave(store.events, renamedState, editorDraftOf(renamedState, RruleEdit.None)!!, renamedState.calendarId!!)
            val beforeMove = alarmIdentities(store, now)
            assertEquals(alarmKeysBefore, beforeMove.map { it.first })

            // 第二步：编辑 + 换日历（同一事务，只重写一次 ical、只合并一次 outbox）
            val movedState = state.copy(title = "改名后的周同步", calendarId = store.home.id)
            val moved = executeEditorSave(store.events, movedState, editorDraftOf(movedState, RruleEdit.None)!!, store.home.id)
            assertEquals(store.home.id, moved.calendarId)
            assertEquals("改名后的周同步", moved.summary)
            assertEquals(SyncStatus.MODIFIED_LOCAL, moved.syncStatus)
            assertEquals(event.uid, moved.uid)
            assertEquals(event.remoteHref, moved.remoteHref)
            assertEquals(event.etag, moved.etag)
            // 只有原日历下这一行：换日历是移动而非复制
            assertEquals(listOf(event.id), store.db.query("SELECT id FROM events WHERE uid = ?", event.uid) { it.string(0) })
            // 双 -PT15M DISPLAY 块 + 非 DISPLAY 块逐字节保留，顺序不变
            assertEquals(originalAlarms, alarmBlocks(moved.icalendarData))
            assertEquals("改名后的周同步", editor.index(moved.icalendarData, moved.uid, shanghai).summary)
            assertTrue(moved.icalendarData.contains("X-MICROSOFT-CDO-APPT-SEQUENCE:3"))
            // outbox：单条 MOVE，指向新日历并记住原日历 / 原 href / 原 etag
            val queued = store.outbox.get(event.id)
            assertNotNull(queued)
            assertEquals(OutboxOpKind.MOVE, queued!!.opKind)
            assertEquals(store.home.id, queued.targetCalendarId)
            assertEquals(store.work.id, queued.oldCalendarId)
            assertEquals(event.remoteHref, queued.oldRemoteHref)
            assertEquals(event.etag, queued.oldEtag)
            assertEquals(store.home.remoteUrl + "$FIDELITY_UID.ics", queued.targetHref)
            assertEquals("/home/$FIDELITY_UID.ics", queued.targetHref!!.removePrefix("https://example.test"))
            assertEquals(1, store.outbox.listAll().size)

            // 挂件投影：窗口内恰一行，标题 / 时间 / 色点 / 日期标签均来自新日历下的事件
            val read = store.series.query(QueryWindow(DateRange(today, today.plusDays(7)), InstantRange(now, now.plusSeconds(7L * 24 * 3600))), shanghai, budget)
            val widget = WidgetAgendaProjector.projectAll(now, shanghai, read)
            assertEquals(Completeness.Complete, widget.completeness)
            assertEquals(1, widget.rows.size)
            val row = widget.rows.single()
            assertEquals(day, row.day)
            assertEquals(store.home.id, row.calendar.id)
            assertEquals(store.home.effectiveColor, row.calendar.effectiveColor)
            assertEquals("改名后的周同步", row.occurrence.effective.summary)
            assertEquals(2, row.occurrence.effective.alarms.size)
            assertTrue(row.occurrence.id is OccurrenceId.Single)
            val agendaRow = AgendaRow.from(row, now, today, shanghai)
            assertEquals("改名后的周同步", agendaRow.title)
            assertEquals("14:00", agendaRow.timeText)
            assertEquals(1, agendaRow.dayOffsetDays)
            assertEquals("明天", WidgetAgendaProjector.wideDateLabel(agendaRow.dayOffsetDays, row.day))
            assertFalse(agendaRow.ongoing)
            assertEquals(CalendarColor.parseArgb(store.home.effectiveColor), agendaRow.dotArgb)

            // 提醒身份：换日历后 OccurrenceId 带新日历，键随之改变；但两条同刻提醒仍是两个不同的 index / 键，
            // 触发器与触发时刻不变，FiredKey 可解码回同一身份；再次规划结果稳定
            val afterMove = alarmIdentities(store, now)
            assertEquals(2, afterMove.size)
            assertEquals(2, afterMove.map { it.first }.toSet().size)
            assertTrue(afterMove.none { it.first in alarmKeysBefore })
            assertEquals(beforeMove.map { it.second to it.third }, afterMove.map { it.second to it.third })
            assertEquals(beforeMove.map { it.first.trigger }, afterMove.map { it.first.trigger })
            assertEquals(listOf(0, 1), afterMove.map { it.second })
            assertEquals(listOf(Instant.parse("2026-06-02T05:45:00Z"), Instant.parse("2026-06-02T05:45:00Z")), afterMove.map { it.third })
            assertEquals(afterMove, alarmIdentities(store, now))
            afterMove.forEach { (alarmKey, _, triggerAt) ->
                val appointment = AlarmAppointment(alarmKey, triggerAt)
                assertNotEquals(appointment.alarmKey, appointment.firedKey)
                val decoded = AlarmAppointment.decode(appointment.firedKey)
                assertNotNull(decoded)
                assertEquals(alarmKey, decoded!!.id)
                assertEquals(triggerAt, decoded.expectedAt)
            }
        }
    }

    @Test
    fun `只读目标日历整笔回滚后仍可改选可编辑日历保存`() {
        EditorStore().use { store ->
            val event = store.insert(store.work, FIDELITY_UID, fidelityIcs(FIDELITY_UID))
            val state = initialEditorState(event, editor, shanghai)
            val rejected = state.copy(title = "不应落库")
            val draft = editorDraftOf(rejected, RruleEdit.None)!!
            val before = store.events.get(event.id)!!
            val beforeSql = rowSnapshot(store, event.id)
            assertNull(store.outbox.get(event.id))

            // 编辑 + 换到只读日历：抛出且 SQLite 中 summary / calendar_id / icalendar_data / sync_status 全部不变
            try {
                executeEditorSave(store.events, rejected, draft, store.locked.id)
                fail("只读日历必须拒绝")
            } catch (e: IllegalStateException) {
                assertEquals("日历为只读", e.message)
            }
            val after = store.events.get(event.id)!!
            assertEquals(before, after)
            assertEquals("合成周同步", after.summary)
            assertEquals(store.work.id, after.calendarId)
            assertEquals(SyncStatus.CLEAN, after.syncStatus)
            assertNull(store.outbox.get(event.id))
            // 直接读 SQLite：summary / calendar_id / icalendar_data / sync_status 与执行前逐字节一致，sync_outbox 仍为空
            assertEquals(beforeSql, rowSnapshot(store, event.id))
            assertEquals(0L, store.db.query("SELECT COUNT(*) FROM sync_outbox") { it.long(0) }.single())

            // 不存在的目标日历：同样整笔回滚（IllegalArgumentException）
            try {
                executeEditorSave(store.events, rejected, draft, "missing")
                fail("不存在的日历必须拒绝")
            } catch (e: IllegalArgumentException) {
                assertEquals("日历不存在", e.message)
            }
            assertEquals(before, store.events.get(event.id))

            // UI 语义：选了只读日历时保存失败后，改选可编辑日历仍可保存并保留原提醒
            val rejectedState = state.copy(title = "改名后的周同步", calendarId = store.locked.id)
            assertTrue(rejectedState.canSave)
            val retriedState = rejectedState.copy(calendarId = store.work.id)
            val retried = executeEditorSave(store.events, retriedState, editorDraftOf(retriedState, RruleEdit.None)!!, store.work.id)
            assertEquals("改名后的周同步", retried.summary)
            assertEquals(store.work.id, retried.calendarId)
            assertEquals(SyncStatus.MODIFIED_LOCAL, retried.syncStatus)
            assertEquals(alarmBlocks(event.icalendarData), alarmBlocks(retried.icalendarData))
            val queued = store.outbox.get(event.id)
            assertNotNull(queued)
            assertEquals(OutboxOpKind.UPDATE, queued!!.opKind)
            assertEquals(store.work.id, queued.targetCalendarId)
            assertEquals(event.remoteHref, queued.targetHref)
        }
    }

    @Test
    fun `显式选择提醒后 DISPLAY 块按草稿重写而非 DISPLAY 块逐字节保留`() {
        EditorStore().use { store ->
            val event = store.insert(store.work, FIDELITY_UID, fidelityIcs(FIDELITY_UID))
            val state = initialEditorState(event, editor, shanghai)
            val originalAlarms = alarmBlocks(event.icalendarData)

            // 用户显式改为 30 分钟前：意图清除，DISPLAY 块按草稿重写为单条 -PT30M；AUDIO 块原样保留
            val chosen = state.explicitReminderChoice { it.copy(reminderMinutes = 30) }
            assertFalse(chosen.preserveOriginalReminders)
            assertFalse(chosen.keepsOriginalReminders)
            val draft = editorDraftOf(chosen, RruleEdit.None)!!
            assertFalse(draft.preserveOriginalAlarms)
            assertEquals(listOf(ReminderSpec.BeforeStart(30)), draft.reminders)
            val updated = executeEditorSave(store.events, chosen, draft, chosen.calendarId!!)
            val alarms = alarmBlocks(updated.icalendarData)
            assertEquals(2, alarms.size)
            assertEquals(displayAlarmBlock("合成周同步", "TRIGGER:-PT30M"), alarms[0])
            assertEquals(originalAlarms.last(), alarms[1])
            assertFalse(updated.icalendarData.contains("X-APPLE-DEFAULT-ALARM"))
            assertEquals(1, editor.parse(updated.icalendarData, shanghai).mainEvent(updated.uid)!!.displayAlarms.size)

            // 显式选择不提醒：DISPLAY 块全部移除，AUDIO 块仍在
            val reloaded = initialEditorState(updated, editor, shanghai)
            assertEquals(30, reloaded.reminderMinutes)
            assertEquals(1, reloaded.originalAlarmCount)
            val none = reloaded.explicitReminderChoice { it.copy(reminderMinutes = null, customReminderSelected = false) }
            assertTrue(none.canSave)
            val cleared = executeEditorSave(store.events, none, editorDraftOf(none, RruleEdit.None)!!, store.work.id)
            assertEquals(listOf(originalAlarms.last()), alarmBlocks(cleared.icalendarData))
            assertTrue(cleared.icalendarData.contains("TRIGGER:-PT10M\r\n"))
            assertEquals(SyncStatus.MODIFIED_LOCAL, cleared.syncStatus)
        }
    }

    @Test
    fun `全天月重复主事件保持原规则与双提醒`() {
        EditorStore().use { store ->
            val event = store.insert(store.work, MONTHLY_UID, monthlyIcs())
            val state = initialEditorState(event, editor, shanghai)
            assertTrue(state.allDay)
            assertTrue(state.isRecurringMaster)
            assertTrue(state.keepOriginalRrule)
            assertNull(state.preset)
            assertEquals("FREQ=MONTHLY;COUNT=25;INTERVAL=1;BYMONTHDAY=10", state.originalRruleText)
            assertEquals(RecurrenceEnd.NEVER, state.end)
            assertEquals(2, state.originalAlarmCount)
            assertTrue(state.preserveOriginalReminders)
            // 全天双提醒无法由单个全天选项准确表示：allDayReminder 置空，摘要显示「保留原提醒（2 个）」
            assertNull(state.allDayReminder)
            assertTrue(state.keepsOriginalReminders)
            assertTrue(state.canSave)

            // draftOf 保留两条提醒；编辑器草稿在保留意图下不构造任何 ReminderSpec——既有 VALARM 原样写回，两条都保住
            val fromDraftOf = draftOf(event, editor, shanghai, preserveOriginalAlarms = true)
            assertEquals(
                listOf(ReminderSpec.AllDayAt(-1, LocalTime.of(9, 0)), ReminderSpec.AllDayAt(-1, LocalTime.of(12, 0))),
                fromDraftOf.reminders,
            )
            assertEquals(RruleEdit.KeepOriginal, fromDraftOf.recurrence)
            val renamedState = state.copy(title = "改名后的月度复盘")
            val draft = editorDraftOf(renamedState, RruleEdit.KeepOriginal)!!
            assertEquals(RruleEdit.KeepOriginal, draft.recurrence)
            assertEquals(emptyList<ReminderSpec>(), draft.reminders)
            assertEquals(EventTiming.AllDay(LocalDate.of(2026, 6, 10), LocalDate.of(2026, 6, 11)), draft.timing)
            assertTrue(draft.preserveOriginalAlarms)

            val updated = executeEditorSave(store.events, renamedState, draft, store.work.id)
            assertEquals("FREQ=MONTHLY;COUNT=25;INTERVAL=1;BYMONTHDAY=10", updated.rrule)
            assertTrue(updated.isRecurringMaster)
            assertTrue(updated.icalendarData.contains("RRULE:FREQ=MONTHLY;COUNT=25;INTERVAL=1;BYMONTHDAY=10"))
            assertEquals(alarmBlocks(event.icalendarData), alarmBlocks(updated.icalendarData))
            assertEquals("改名后的月度复盘", editor.index(updated.icalendarData, updated.uid, shanghai).summary)

            // 挂件：首现日 06-10 显示为全天行；提醒计划：两条提醒分别在前一天 09:00 / 12:00 触发
            val now = Instant.parse("2026-06-09T00:00:00Z")
            val today = LocalDate.of(2026, 6, 9)
            val read = store.series.query(QueryWindow(DateRange(today, today.plusDays(7)), InstantRange(now, now.plusSeconds(7L * 24 * 3600))), shanghai, budget)
            val widget = WidgetAgendaProjector.projectAll(now, shanghai, read)
            assertEquals(1, widget.rows.size)
            val agendaRow = AgendaRow.from(widget.rows.single(), now, today, shanghai)
            assertEquals("改名后的月度复盘", agendaRow.title)
            assertEquals("全天", agendaRow.timeText)
            assertEquals(1, agendaRow.dayOffsetDays)
            val planned = ReminderPlanner.plan(now, shanghai, readReminderCandidates(store.series, now, shanghai))
            assertEquals(2, planned.size)
            assertEquals(
                listOf(Instant.parse("2026-06-09T01:00:00Z"), Instant.parse("2026-06-09T04:00:00Z")),
                planned.map { it.triggerAt },
            )
            assertEquals(listOf(0, 1), planned.map { it.id.index })
            assertTrue(planned.all { it.id.occurrenceId is OccurrenceId.Recurring })
            assertEquals(Duration.ofHours(-15), (planned[0].id.trigger as AlarmSpec.Relative).offset)
            assertEquals(Duration.ofHours(-12), (planned[1].id.trigger as AlarmSpec.Relative).offset)
        }
    }

    @Test
    fun `新建事件经 executeEditorSave 走 create 路径入队 CREATE 且不携带保留原提醒意图`() {
        EditorStore().use { store ->
            val fresh = FullEditorUiState(
                loading = false, title = " 新建事件 ", calendarId = store.home.id,
                startDate = day, startTime = LocalTime.of(9, 0), endDate = day, endTime = LocalTime.of(10, 0), zoneId = shanghai,
                reminderMinutes = 30,
            )
            assertTrue(fresh.isNew)
            assertTrue(fresh.canSave)
            assertFalse(fresh.preserveOriginalReminders)
            assertFalse(fresh.keepsOriginalReminders)
            val draft = editorDraftOf(fresh, RruleEdit.None)!!
            assertEquals("新建事件", draft.summary)
            assertEquals(listOf(ReminderSpec.BeforeStart(30)), draft.reminders)
            assertFalse(draft.preserveOriginalAlarms)

            val created = executeEditorSave(store.events, fresh, draft, store.home.id)
            assertEquals("新建事件", created.summary)
            assertEquals(store.home.id, created.calendarId)
            assertEquals(SyncStatus.NEW_LOCAL, created.syncStatus)
            assertNull(created.remoteHref)
            assertNull(created.etag)
            assertTrue(created.uid.endsWith("@calwidget"))
            assertTrue(created.icalendarData.contains("TRIGGER:-PT30M\r\n"))
            assertEquals(
                listOf(Duration.ofMinutes(-30)),
                editor.parse(created.icalendarData, shanghai).mainEvent(created.uid)!!.displayAlarms.map { (it.trigger as AlarmTrigger.Relative).duration },
            )
            val queued = store.outbox.get(created.id)!!
            assertEquals(OutboxOpKind.CREATE, queued.opKind)
            assertEquals(store.home.id, queued.targetCalendarId)
            assertEquals(store.home.remoteUrl + created.uid + ".ics", queued.targetHref)
            assertEquals(1, store.outbox.listAll().size)
        }
    }

    // ----------------------------------------------------------------边界：原提醒无法映射为单个控件选项

    @Test
    fun `定时事件带开始之后触发的绝对提醒时不谎称分钟数，改标题后原 VALARM 逐字节保留`() {
        EditorStore().use { store ->
            val absoluteLines = listOf("ACTION:DISPLAY", "DESCRIPTION:绝对提醒", "TRIGGER;VALUE=DATE-TIME:20260410T020000Z")
            val event = store.insert(store.work, ABSOLUTE_UID, alarmIcs(ABSOLUTE_UID, "DTSTART:20260410T010000Z", "DTEND:20260410T020000Z", absoluteLines))
            val originalAlarms = alarmBlocks(event.icalendarData)
            assertEquals(listOf("BEGIN:VALARM", *absoluteLines.toTypedArray(), "END:VALARM").joinToString("\r\n"), originalAlarms.single())
            assertEquals(SyncStatus.CLEAN, event.syncStatus)

            // 索引层把「开始后 60 分钟」记成 reminderMinutes = -60；编辑器状态绝不把它回显成任何提醒选项，而是「保留原提醒（1 个）」
            assertEquals(-60, editor.index(event.icalendarData, event.uid, shanghai).reminderMinutes)
            val state = initialEditorState(event, editor, shanghai)
            assertTrue(state.preserveOriginalReminders)
            assertEquals(1, state.originalAlarmCount)
            assertNull(state.reminderMinutes)
            assertFalse(state.customReminderSelected)
            assertTrue(state.keepsOriginalReminders)
            assertEquals("合成提醒边界", state.title)
            assertEquals(LocalTime.of(9, 0), state.startTime)
            assertEquals(LocalTime.of(10, 0), state.endTime)
            assertTrue(state.canSave)

            // 仅改标题：保留意图下彻底跳过 ReminderSpec 构造（-60 分钟根本构造不出来），不抛 IllegalArgumentException
            val edited = state.copy(title = "改名后的绝对提醒")
            assertTrue(edited.keepsOriginalReminders)
            val draft = editorDraftOf(edited, RruleEdit.None)
            assertNotNull(draft)
            assertEquals(emptyList<ReminderSpec>(), draft!!.reminders)
            assertTrue(draft.preserveOriginalAlarms)
            assertEquals("改名后的绝对提醒", draft.summary)
            assertEquals("合成地点", draft.location)
            assertEquals(EventTiming.Timed(Instant.parse("2026-04-10T01:00:00Z"), Instant.parse("2026-04-10T02:00:00Z"), floating = false), draft.timing)

            val updated = executeEditorSave(store.events, edited, draft, store.work.id)
            assertEquals("改名后的绝对提醒", updated.summary)
            assertEquals(SyncStatus.MODIFIED_LOCAL, updated.syncStatus)
            assertEquals(originalAlarms, alarmBlocks(updated.icalendarData))
            val trigger = editor.parse(updated.icalendarData, shanghai).mainEvent(updated.uid)!!.displayAlarms.single().trigger
            assertEquals(Instant.parse("2026-04-10T02:00:00Z"), (trigger as AlarmTrigger.Absolute).instant)
            // 再次打开：状态与保存前一致（不因本地编辑而漂移）
            assertEquals(edited, initialEditorState(updated, editor, shanghai))
        }
    }

    @Test
    fun `全天事件带绝对提醒或 RELATED END 提醒时不折算全天预设并保留原提醒`() {
        EditorStore().use { store ->
            val cases = listOf(
                ABSOLUTE_ALLDAY_UID to listOf("ACTION:DISPLAY", "TRIGGER;VALUE=DATE-TIME:20260609T010000Z"),
                RELATED_END_ALLDAY_UID to listOf("ACTION:DISPLAY", "TRIGGER;RELATED=END:-PT15M"),
            )
            for ((uid, alarm) in cases) {
                val event = store.insert(store.work, uid, alarmIcs(uid, "DTSTART;VALUE=DATE:20260610", "DTEND;VALUE=DATE:20260611", alarm))
                val state = initialEditorState(event, editor, shanghai)
                assertTrue(state.allDay)
                assertTrue(state.preserveOriginalReminders)
                assertEquals(1, state.originalAlarmCount)
                assertNull(state.allDayReminder)
                assertNull(state.reminderMinutes)
                assertFalse(state.customReminderSelected)
                assertTrue(state.keepsOriginalReminders)
                assertEquals(LocalDate.of(2026, 6, 10), state.startDate)
                assertEquals(LocalDate.of(2026, 6, 10), state.endDate)
                assertTrue(state.canSave)

                val edited = state.copy(title = "改名后的全天")
                val draft = editorDraftOf(edited, RruleEdit.None)!!
                assertTrue(draft.preserveOriginalAlarms)
                assertEquals(emptyList<ReminderSpec>(), draft.reminders)
                assertEquals(EventTiming.AllDay(LocalDate.of(2026, 6, 10), LocalDate.of(2026, 6, 11)), draft.timing)
                val updated = executeEditorSave(store.events, edited, draft, store.work.id)
                assertEquals("改名后的全天", updated.summary)
                assertEquals(alarmBlocks(event.icalendarData), alarmBlocks(updated.icalendarData))
                assertEquals(1, editor.parse(updated.icalendarData, shanghai).mainEvent(updated.uid)!!.displayAlarms.size)
            }
        }
    }

    @Test
    fun `定时事件带非整分钟或 RELATED END 提醒时不折算分钟选项并保留原提醒`() {
        EditorStore().use { store ->
            val cases = listOf(
                SUB_MINUTE_UID to listOf("ACTION:DISPLAY", "TRIGGER:-PT30S"),
                RELATED_END_TIMED_UID to listOf("ACTION:DISPLAY", "TRIGGER;RELATED=END:-PT15M"),
            )
            for ((uid, alarm) in cases) {
                val event = store.insert(store.work, uid, alarmIcs(uid, "DTSTART:20260410T010000Z", "DTEND:20260410T020000Z", alarm))
                val state = initialEditorState(event, editor, shanghai)
                assertFalse(state.allDay)
                assertTrue(state.preserveOriginalReminders)
                assertEquals(1, state.originalAlarmCount)
                assertNull(state.reminderMinutes)
                assertFalse(state.customReminderSelected)
                assertTrue(state.keepsOriginalReminders)
                assertTrue(state.canSave)

                val edited = state.copy(title = "改名后的定时")
                val draft = editorDraftOf(edited, RruleEdit.None)!!
                assertTrue(draft.preserveOriginalAlarms)
                assertEquals(emptyList<ReminderSpec>(), draft.reminders)
                val updated = executeEditorSave(store.events, edited, draft, store.work.id)
                assertEquals("改名后的定时", updated.summary)
                assertEquals(alarmBlocks(event.icalendarData), alarmBlocks(updated.icalendarData))
            }
        }
    }

    // ----------------------------------------------------------------边界：换日历前置校验与未同步 MOVE

    @Test
    fun `目标日历隐藏或事件处于冲突时换日历保存整笔拒绝且 SQLite 与 outbox 完全不变`() {
        EditorStore().use { store ->
            assertFalse(store.calendars.get(store.hidden.id)!!.isVisible)
            assertFalse(store.calendars.get(store.hidden.id)!!.isReadonly)
            val event = store.insert(store.work, FIDELITY_UID, fidelityIcs(FIDELITY_UID))
            val state = initialEditorState(event, editor, shanghai)
            val before = store.events.get(event.id)!!
            val beforeSql = rowSnapshot(store, event.id)
            val beforeOutbox = outboxSnapshot(store)
            assertEquals(emptyList<List<Any?>>(), beforeOutbox)

            // 1) 目标日历已隐藏（ neither 只读 nor 不存在，但不可见）：编辑 + 换日历被拒绝
            val toHidden = state.copy(title = "不应落库", calendarId = store.hidden.id)
            val hiddenError = assertThrows(IllegalStateException::class.java) {
                executeEditorSave(store.events, toHidden, editorDraftOf(toHidden, RruleEdit.None)!!, store.hidden.id)
            }
            assertEquals("日历已隐藏", hiddenError.message)
            assertEquals(before, store.events.get(event.id))
            assertEquals(beforeSql, rowSnapshot(store, event.id))
            assertEquals(beforeOutbox, outboxSnapshot(store))

            // 2) 同步把事件标成 CONFLICT 后（编辑器仍停留在旧状态），换日历保存被拒绝
            store.db.transaction { it.exec("UPDATE events SET sync_status = ? WHERE id = ?", SyncStatus.CONFLICT.storageKey, event.id) }
            val conflicted = store.events.get(event.id)!!
            assertEquals(SyncStatus.CONFLICT, conflicted.syncStatus)
            val conflictSql = rowSnapshot(store, event.id)
            val toHome = state.copy(title = "不应落库", calendarId = store.home.id)
            val conflictError = assertThrows(IllegalStateException::class.java) {
                executeEditorSave(store.events, toHome, editorDraftOf(toHome, RruleEdit.None)!!, store.home.id)
            }
            assertEquals("事件存在未解决的冲突，不能更换日历", conflictError.message)
            assertEquals(conflicted, store.events.get(event.id))
            assertEquals(conflictSql, rowSnapshot(store, event.id))
            assertEquals(beforeOutbox, outboxSnapshot(store))
            assertEquals(0L, store.db.query("SELECT COUNT(*) FROM sync_outbox") { it.long(0) }.single())
        }
    }

    @Test
    fun `未同步的 A 到 B MOVE 再改标题保存后 outbox 仍指向 B 而不退回 A`() {
        EditorStore().use { store ->
            val event = store.insert(store.work, FIDELITY_UID, fidelityIcs(FIDELITY_UID))
            // 第一步：work → home（尚未推送）
            val state = initialEditorState(event, editor, shanghai)
            val movedState = state.copy(title = "第一次搬家", calendarId = store.home.id)
            val moved = executeEditorSave(store.events, movedState, editorDraftOf(movedState, RruleEdit.None)!!, store.home.id)
            assertEquals(store.home.id, moved.calendarId)
            assertEquals("第一次搬家", moved.summary)
            assertEquals(SyncStatus.MODIFIED_LOCAL, moved.syncStatus)
            // 行已切到 home，但 remote_href 仍是 work 的旧路径：MOVE 尚未完成
            assertEquals(event.remoteHref, moved.remoteHref)
            val first = store.outbox.get(event.id)!!
            assertEquals(OutboxOpKind.MOVE, first.opKind)
            assertEquals(store.home.id, first.targetCalendarId)
            assertEquals(store.work.id, first.oldCalendarId)
            assertEquals(event.remoteHref, first.oldRemoteHref)
            assertEquals(event.etag, first.oldEtag)
            assertEquals(store.home.remoteUrl + "$FIDELITY_UID.ics", first.targetHref)

            // 第二步：基于已移动的行重新打开编辑器，只改标题、日历仍是 home
            val reopened = initialEditorState(store.events.get(event.id)!!, editor, shanghai)
            assertEquals(store.home.id, reopened.calendarId)
            assertEquals("第一次搬家", reopened.title)
            assertTrue(reopened.canSave)
            val renamedState = reopened.copy(title = "第二次改名")
            val renamed = executeEditorSave(store.events, renamedState, editorDraftOf(renamedState, RruleEdit.None)!!, renamedState.calendarId!!)
            assertEquals(store.home.id, renamed.calendarId)
            assertEquals("第二次改名", renamed.summary)
            assertEquals(SyncStatus.MODIFIED_LOCAL, renamed.syncStatus)
            assertEquals(event.remoteHref, renamed.remoteHref)
            // outbox：仍是单条 MOVE，目标 href 仍指向 B（home），原 A（work）的 href / etag 不被改写
            val second = store.outbox.get(event.id)!!
            assertEquals(OutboxOpKind.MOVE, second.opKind)
            assertEquals(store.home.id, second.targetCalendarId)
            assertEquals(store.work.id, second.oldCalendarId)
            assertEquals(event.remoteHref, second.oldRemoteHref)
            assertEquals(event.etag, second.oldEtag)
            assertEquals(store.home.remoteUrl + "$FIDELITY_UID.ics", second.targetHref)
            assertEquals("/home/$FIDELITY_UID.ics", second.targetHref!!.removePrefix("https://example.test"))
            assertEquals(first.targetHref, second.targetHref)
            assertEquals(1, store.outbox.listAll().size)
            assertEquals(listOf(event.id), store.db.query("SELECT id FROM events WHERE uid = ?", event.uid) { it.string(0) })
            assertEquals(alarmBlocks(event.icalendarData), alarmBlocks(renamed.icalendarData))
        }
    }

    // ----------------------------------------------------------------边界：全天子分钟提醒（摘要不截断为「当天 00:00」）

    @Test
    fun `全天事件带子分钟提醒时摘要显示保留原提醒而不截断为当天零点，改标题后 TRIGGER 逐字节保留`() {
        EditorStore().use { store ->
            val alarm = listOf("ACTION:DISPLAY", "DESCRIPTION:前一天 23:59:30", "TRIGGER:-PT30S")
            val event = store.insert(
                store.work, ALLDAY_SUB_MINUTE_UID,
                alarmIcs(ALLDAY_SUB_MINUTE_UID, "DTSTART;VALUE=DATE:20260610", "DTEND;VALUE=DATE:20260611", alarm),
            )
            val originalAlarms = alarmBlocks(event.icalendarData)
            assertEquals(listOf("BEGIN:VALARM", *alarm.toTypedArray(), "END:VALARM").joinToString("\r\n"), originalAlarms.single())
            assertEquals(SyncStatus.CLEAN, event.syncStatus)

            // 新版初始状态：全天 + 唯一一条含秒的相对开始提醒无法折算为任何全天预设 → allDayReminder 置空、保留原提醒
            val state = initialEditorState(event, editor, shanghai)
            assertTrue(state.allDay)
            assertEquals(1, state.originalAlarmCount)
            assertTrue(state.preserveOriginalReminders)
            assertNull(state.allDayReminder)
            assertNull(state.reminderMinutes)
            assertFalse(state.customReminderSelected)
            assertTrue(state.keepsOriginalReminders)
            assertEquals(LocalDate.of(2026, 6, 10), state.startDate)
            assertEquals(LocalDate.of(2026, 6, 10), state.endDate)
            assertTrue(state.canSave)

            // UI 摘要行（ReminderRow 的分支条件）：keepsOriginalReminders 为真 → 「保留原提醒（N 个）」；allDayReminder 为 null，
            // 绝不落到全天预设文案。若被截断成 AllDayAt(0, 00:00)，摘要就会谎称「当天 00:00」
            val summary = if (state.keepsOriginalReminders) {
                "保留原提醒（${state.originalAlarmCount} 个）"
            } else {
                ReminderChoices.allDayLabel(state.allDayReminder)
            }
            assertEquals("保留原提醒（1 个）", summary)
            assertEquals("当天 00:00", ReminderChoices.allDayLabel(ReminderSpec.AllDayAt(0, LocalTime.MIDNIGHT)))
            assertNull(state.allDayReminder)

            // 旧版表单基准按首条提醒直接折算：-PT30S 被截断成「当天 00:00」；恢复出的旧版控件值与该基准一致 ⇒ 视为未改动，继承新版
            // 初始状态（allDayReminder 仍为 null、保留原提醒），不被旧版的截断值污染
            val legacy = legacyEditorReminderBaseline(event, editor, shanghai)
            assertEquals(
                LegacyEditorReminderBaseline(
                    allDay = true, reminderMinutes = null, customReminderSelected = false, customMinutes = 90,
                    allDayReminder = ReminderSpec.AllDayAt(0, LocalTime.MIDNIGHT),
                ),
                legacy,
            )
            assertEquals(
                "当天 00:00",
                ReminderChoices.allDayLabel(legacy.allDayReminder),
            )
            val inherited = state.inheritPreserveIntent(true, null, false, 90, legacy.allDayReminder, legacy)
            assertEquals(state, inherited)
            assertTrue(checkNotNull(inherited).keepsOriginalReminders)
            assertNull(checkNotNull(inherited).allDayReminder)
            assertEquals(1, checkNotNull(inherited).originalAlarmCount)
            // 用户明确改选「当天 09:00」→ 与新版初始值和旧版基准都不同 → 显式选择，放弃保留
            assertNull(state.inheritPreserveIntent(true, null, false, 90, ReminderSpec.AllDayAt(0, LocalTime.of(9, 0)), legacy))

            // 仅改标题：保留意图下跳过 ReminderSpec 构造，VALARM 原样写回
            val edited = state.copy(title = "改名后的全天子分钟提醒")
            assertTrue(edited.keepsOriginalReminders)
            val draft = editorDraftOf(edited, RruleEdit.None)
            assertNotNull(draft)
            assertEquals(emptyList<ReminderSpec>(), draft!!.reminders)
            assertTrue(draft.preserveOriginalAlarms)
            assertEquals(EventTiming.AllDay(LocalDate.of(2026, 6, 10), LocalDate.of(2026, 6, 11)), draft.timing)
            val updated = executeEditorSave(store.events, edited, draft, store.work.id)
            assertEquals("改名后的全天子分钟提醒", updated.summary)
            assertEquals(SyncStatus.MODIFIED_LOCAL, updated.syncStatus)
            // TRIGGER:-PT30S 逐字节保留（整个 VALARM 块与原始字节完全一致）
            assertEquals(originalAlarms, alarmBlocks(updated.icalendarData))
            assertEquals(1, updated.icalendarData.split("TRIGGER:-PT30S\r\n").size - 1)
            val parsedAlarm = editor.parse(updated.icalendarData, shanghai).mainEvent(updated.uid)!!.displayAlarms.single()
            assertEquals(AlarmTrigger.Relative(Duration.ofSeconds(-30L), relatedStart = true), parsedAlarm.trigger)
        }
    }

    // ----------------------------------------------------------------旧版表单提醒基准（legacyEditorReminderBaseline）

    @Test
    fun `旧版表单提醒基准按旧版口径回显且用户未改提醒时继承新版保留原提醒意图，明确改选时放弃`() {
        EditorStore().use { store ->
            // 1) 定时双 -PT15M：旧版写 reminderMinutes = 15（自定义未选中、仍写默认 90）；新版多条置空
            val two = store.insert(
                store.work, LEGACY_DOUBLE_UID,
                alarmIcs(
                    LEGACY_DOUBLE_UID, "DTSTART:20260410T010000Z", "DTEND:20260410T020000Z",
                    listOf("ACTION:DISPLAY", "TRIGGER:-PT15M"), listOf("ACTION:DISPLAY", "TRIGGER:-PT15M"),
                ),
            )
            val twoLegacy = legacyEditorReminderBaseline(two, editor, shanghai)
            assertEquals(
                LegacyEditorReminderBaseline(allDay = false, reminderMinutes = 15, customReminderSelected = false, customMinutes = 90, allDayReminder = null),
                twoLegacy,
            )
            assertEquals(15, twoLegacy.reminderMinutes)
            assertFalse(twoLegacy.customReminderSelected)
            assertEquals(90, twoLegacy.customMinutes)
            val twoInitial = initialEditorState(two, editor, shanghai)
            assertFalse(twoInitial.allDay)
            assertTrue(twoInitial.preserveOriginalReminders)
            assertEquals(2, twoInitial.originalAlarmCount)
            assertNull(twoInitial.reminderMinutes)
            assertFalse(twoInitial.customReminderSelected)
            assertTrue(twoInitial.keepsOriginalReminders)
            // 表单值 == 旧版基准（15）⇒ 用户没有改过提醒：原样继承新版的保留意图与条数，回显字段不被旧版的 15 污染
            assertEquals(twoInitial, twoInitial.inheritPreserveIntent(allDay = false, reminderMinutes = 15, customReminderSelected = false, customMinutes = 90, allDayReminder = null, legacyBaseline = twoLegacy))
            val twoInherited = checkNotNull(twoInitial.inheritPreserveIntent(false, 15, false, 90, null, twoLegacy))
            assertTrue(twoInherited.preserveOriginalReminders)
            assertEquals(2, twoInherited.originalAlarmCount)
            assertNull(twoInherited.reminderMinutes)
            // 明确改选 30 分钟 → 与两个基准都不同 → 显式选择，放弃保留
            assertNull(twoInitial.inheritPreserveIntent(false, 30, false, 90, null, twoLegacy))
            // 没有旧版基准：15 相对新版初始值（null）是显式改动
            assertNull(twoInitial.inheritPreserveIntent(false, 15, false, 90, null))
            // 切换全天 → 显式选择
            assertNull(twoInitial.inheritPreserveIntent(true, null, false, 90, null, twoLegacy))

            // 2) 全天双提醒（PT9H / PT12H）：旧版取首条折算为「当天 09:00」；新版多条置空
            val allDay = store.insert(
                store.work, LEGACY_ALLDAY_UID,
                alarmIcs(
                    LEGACY_ALLDAY_UID, "DTSTART;VALUE=DATE:20260610", "DTEND;VALUE=DATE:20260611",
                    listOf("ACTION:DISPLAY", "TRIGGER:PT9H"), listOf("ACTION:DISPLAY", "TRIGGER:PT12H"),
                ),
            )
            val allDayLegacy = legacyEditorReminderBaseline(allDay, editor, shanghai)
            assertEquals(
                LegacyEditorReminderBaseline(allDay = true, reminderMinutes = null, customReminderSelected = false, customMinutes = 90, allDayReminder = ReminderSpec.AllDayAt(0, LocalTime.of(9, 0))),
                allDayLegacy,
            )
            assertEquals(ReminderSpec.AllDayAt(0, LocalTime.of(9, 0)), allDayLegacy.allDayReminder)
            assertEquals("当天 09:00", ReminderChoices.allDayLabel(allDayLegacy.allDayReminder))
            val allDayInitial = initialEditorState(allDay, editor, shanghai)
            assertTrue(allDayInitial.allDay)
            assertTrue(allDayInitial.preserveOriginalReminders)
            assertEquals(2, allDayInitial.originalAlarmCount)
            assertNull(allDayInitial.allDayReminder)
            assertTrue(allDayInitial.keepsOriginalReminders)
            assertEquals(
                allDayInitial,
                allDayInitial.inheritPreserveIntent(true, null, false, 90, ReminderSpec.AllDayAt(0, LocalTime.of(9, 0)), allDayLegacy),
            )
            assertTrue(checkNotNull(allDayInitial.inheritPreserveIntent(true, null, false, 90, allDayLegacy.allDayReminder, allDayLegacy)).keepsOriginalReminders)
            // 改选第二条（当天 12:00）→ 显式选择
            assertNull(allDayInitial.inheritPreserveIntent(true, null, false, 90, ReminderSpec.AllDayAt(0, LocalTime.of(12, 0)), allDayLegacy))
            // 切回定时 → 显式选择
            assertNull(allDayInitial.inheritPreserveIntent(false, null, false, 90, null, allDayLegacy))

            // 3) 开始后 60 分钟的绝对提醒：旧版写 reminderMinutes = -60 且选中自定义（-60）；新版不回显
            val afterStart = store.insert(
                store.work, LEGACY_AFTER_START_UID,
                alarmIcs(
                    LEGACY_AFTER_START_UID, "DTSTART:20260410T010000Z", "DTEND:20260410T020000Z",
                    listOf("ACTION:DISPLAY", "TRIGGER;VALUE=DATE-TIME:20260410T020000Z"),
                ),
            )
            assertEquals(-60, editor.index(afterStart.icalendarData, afterStart.uid, shanghai).reminderMinutes)
            val afterLegacy = legacyEditorReminderBaseline(afterStart, editor, shanghai)
            assertEquals(
                LegacyEditorReminderBaseline(allDay = false, reminderMinutes = -60, customReminderSelected = true, customMinutes = -60, allDayReminder = null),
                afterLegacy,
            )
            assertEquals(-60, afterLegacy.reminderMinutes)
            assertTrue(afterLegacy.customReminderSelected)
            assertEquals(-60, afterLegacy.customMinutes)
            val afterInitial = initialEditorState(afterStart, editor, shanghai)
            assertTrue(afterInitial.preserveOriginalReminders)
            assertEquals(1, afterInitial.originalAlarmCount)
            assertNull(afterInitial.reminderMinutes)
            assertFalse(afterInitial.customReminderSelected)
            assertEquals(90, afterInitial.customMinutes)
            assertTrue(afterInitial.keepsOriginalReminders)
            // 表单值 == 旧版基准（-60 / 自定义选中 / -60）⇒ 未改动，继承
            assertEquals(afterInitial, afterInitial.inheritPreserveIntent(false, -60, true, -60, null, afterLegacy))
            val afterInherited = checkNotNull(afterInitial.inheritPreserveIntent(false, -60, true, -60, null, afterLegacy))
            assertTrue(afterInherited.preserveOriginalReminders)
            assertEquals(1, afterInherited.originalAlarmCount)
            assertNull(afterInherited.reminderMinutes)
            assertFalse(afterInherited.customReminderSelected)
            // 自定义分钟改成 45 → 显式选择
            assertNull(afterInitial.inheritPreserveIntent(false, -60, true, 45, null, afterLegacy))
            // 没有旧版基准：-60 对新版初始值（null）是显式改动
            assertNull(afterInitial.inheritPreserveIntent(false, -60, true, -60, null))
        }
    }

    // ----------------------------------------------------------------清理态 MOVE：再换日历整笔拒绝

    @Test
    fun `清理态 MOVE 再换日历经 executeEditorSave 整笔拒绝且 SQLite 与 outbox 完全不变，清理确认后恢复可移动`() {
        EditorStore().use { store ->
            val extra: Calendar = store.work.copy(id = "extra", remoteUrl = "https://example.test/extra/", displayName = "备用", remoteColor = "#2FBF71")
            store.calendars.upsert(extra)
            val event = store.insert(store.work, FIDELITY_UID, fidelityIcs(FIDELITY_UID))
            // 第一步：work → home（尚未推送）
            val state = initialEditorState(event, editor, shanghai)
            val movedState = state.copy(title = "第一次搬家", calendarId = store.home.id)
            val moved = executeEditorSave(store.events, movedState, editorDraftOf(movedState, RruleEdit.None)!!, store.home.id)
            assertEquals(store.home.id, moved.calendarId)
            val queued = store.outbox.get(event.id)!!
            assertEquals(OutboxOpKind.MOVE, queued.opKind)
            assertEquals(store.home.remoteUrl + "$FIDELITY_UID.ics", queued.targetHref)

            // 同步步骤 1（PUT home 成功）：行 href 切到 home，outbox 降级为仅清理态 MOVE（targetHref = null，只待 DELETE work）
            val homeHref = queued.targetHref
            val step1 = store.events.acknowledgeMoveStep1(event.id, "etag-step1", homeHref, moved.updatedAtMs)
            assertEquals(store.home.id, step1.calendarId)
            assertEquals(homeHref, step1.remoteHref)
            assertEquals("etag-step1", step1.etag)
            assertEquals(SyncStatus.MODIFIED_LOCAL, step1.syncStatus)
            val cleanup = store.outbox.get(event.id)!!
            assertEquals(OutboxOpKind.MOVE, cleanup.opKind)
            assertTrue(cleanup.isMoveCleanupOnly)
            assertNull(cleanup.targetHref)
            assertEquals(store.home.id, cleanup.targetCalendarId)
            assertEquals(store.work.id, cleanup.oldCalendarId)
            assertEquals(event.remoteHref, cleanup.oldRemoteHref)
            assertEquals(event.etag, cleanup.oldEtag)
            assertEquals(1, store.outbox.listAll().size)

            // 清理态下再换日历（home → extra）以及换回原日历（home → work）：executeEditorSave 抛 IllegalStateException，事务整笔回滚
            val reopened = initialEditorState(step1, editor, shanghai)
            assertEquals(store.home.id, reopened.calendarId)
            assertTrue(reopened.canSave)
            val beforeRow = store.events.get(event.id)
            val beforeSql = rowSnapshot(store, event.id)
            val beforeOutbox = outboxSnapshot(store)
            val beforeOutboxRows = store.outbox.listAll()
            for (target in listOf(extra, store.work)) {
                val toThird = reopened.copy(title = "不应落库", calendarId = target.id)
                val error = assertThrows(IllegalStateException::class.java) {
                    executeEditorSave(store.events, toThird, editorDraftOf(toThird, RruleEdit.None)!!, target.id)
                }
                assertEquals("原日历旧资源尚未清理完成，请先同步后再更换日历", error.message)
                assertEquals(beforeRow, store.events.get(event.id))
                assertEquals(beforeSql, rowSnapshot(store, event.id))
                assertEquals(beforeOutbox, outboxSnapshot(store))
                assertEquals(beforeOutboxRows, store.outbox.listAll())
            }
            // 只读快照：事件行仍归 home 且 href 指向 home；outbox 仍为 MOVE(target = home, targetHref = null, old = work)
            val stuck = store.events.get(event.id)!!
            assertEquals(store.home.id, stuck.calendarId)
            assertEquals(homeHref, stuck.remoteHref)
            assertEquals("etag-step1", stuck.etag)
            assertEquals("第一次搬家", stuck.summary)
            assertEquals(SyncStatus.MODIFIED_LOCAL, stuck.syncStatus)
            assertNull(stuck.lastError)
            val stuckOp = store.outbox.get(event.id)!!
            assertEquals(OutboxOpKind.MOVE, stuckOp.opKind)
            assertTrue(stuckOp.isMoveCleanupOnly)
            assertEquals(store.home.id, stuckOp.targetCalendarId)
            assertNull(stuckOp.targetHref)
            assertEquals(store.work.id, stuckOp.oldCalendarId)
            assertEquals(event.remoteHref, stuckOp.oldRemoteHref)
            assertEquals(event.etag, stuckOp.oldEtag)
            assertEquals(listOf(event.id), store.outbox.listAll().map { it.eventId })
            assertTrue(store.events.listByCalendar(store.work.id).isEmpty())
            assertTrue(store.events.listByCalendar(extra.id).isEmpty())
            assertEquals(listOf(event.id), store.events.listByCalendar(store.home.id).map { it.id })
            assertEquals(listOf(event.id), store.db.query("SELECT id FROM events WHERE uid = ?", event.uid) { it.string(0) })

            // 对照：清理态下同日历（home）只改标题是被允许的——拒绝的只是更换日历
            val sameCalendar = reopened.copy(title = "清理态只改标题")
            val renamed = executeEditorSave(store.events, sameCalendar, editorDraftOf(sameCalendar, RruleEdit.None)!!, store.home.id)
            assertEquals("清理态只改标题", renamed.summary)
            assertEquals(store.home.id, renamed.calendarId)
            assertEquals(homeHref, renamed.remoteHref)
            assertEquals(SyncStatus.MODIFIED_LOCAL, renamed.syncStatus)
            val stillCleanup = store.outbox.get(event.id)!!
            assertEquals(OutboxOpKind.MOVE, stillCleanup.opKind)
            assertTrue(stillCleanup.isMoveCleanupOnly)
            assertNull(stillCleanup.targetHref)
            assertEquals(store.home.id, stillCleanup.targetCalendarId)
            assertEquals(event.remoteHref, stillCleanup.oldRemoteHref)
            assertEquals(alarmBlocks(event.icalendarData), alarmBlocks(renamed.icalendarData))

            // 同步步骤 2（DELETE work 成功）：事件转 CLEAN，outbox 清空
            val afterRename = store.events.get(event.id)!!
            assertTrue(store.events.acknowledgePushed(event.id, null, afterRename.remoteHref, afterRename.updatedAtMs))
            val cleaned = store.events.get(event.id)!!
            assertEquals(SyncStatus.CLEAN, cleaned.syncStatus)
            assertEquals(store.home.id, cleaned.calendarId)
            assertEquals(homeHref, cleaned.remoteHref)
            assertTrue(store.outbox.listAll().isEmpty())

            // 清理完成后恢复可移动：home → extra 经 executeEditorSave 入队新的 MOVE（目标 extra、旧日历 home、旧 href / etag 为步骤 1 的结果）
            val fresh = initialEditorState(cleaned, editor, shanghai)
            val toExtra = fresh.copy(title = "第二次搬家", calendarId = extra.id)
            val archived = executeEditorSave(store.events, toExtra, editorDraftOf(toExtra, RruleEdit.None)!!, extra.id)
            assertEquals(extra.id, archived.calendarId)
            assertEquals("第二次搬家", archived.summary)
            assertEquals(SyncStatus.MODIFIED_LOCAL, archived.syncStatus)
            assertEquals(homeHref, archived.remoteHref)
            val secondMove = store.outbox.get(event.id)!!
            assertEquals(OutboxOpKind.MOVE, secondMove.opKind)
            assertFalse(secondMove.isMoveCleanupOnly)
            assertEquals(extra.id, secondMove.targetCalendarId)
            assertEquals(extra.remoteUrl + "$FIDELITY_UID.ics", secondMove.targetHref)
            assertEquals(store.home.id, secondMove.oldCalendarId)
            assertEquals(homeHref, secondMove.oldRemoteHref)
            assertEquals("etag-step1", secondMove.oldEtag)
            assertEquals(1, store.outbox.listAll().size)
        }
    }

    @Test
    fun `步骤 1 被 412 落 ERROR 的跨日历 MOVE 残留只改标题经 executeEditorSave 后 outbox 仍是 MOVE 而非退回指向源日历的 UPDATE`() {
        EditorStore().use { store ->
            val event = store.insert(store.work, FIDELITY_UID, fidelityIcs(FIDELITY_UID))
            // 第一步：work → home（尚未推送）
            val state = initialEditorState(event, editor, shanghai)
            val movedState = state.copy(title = "第一次搬家", calendarId = store.home.id)
            val moved = executeEditorSave(store.events, movedState, editorDraftOf(movedState, RruleEdit.None)!!, store.home.id)
            val queued = store.outbox.get(event.id)!!
            assertEquals(OutboxOpKind.MOVE, queued.opKind)
            val homeHref = queued.targetHref!!
            assertEquals(store.home.remoteUrl + "$FIDELITY_UID.ics", homeHref)

            // 模拟引擎步骤 1（PUT home 得 412）：beginPut 记下从未获确认的目标写入，随后引擎 markError 并把 outbox 出队。
            // beginPut 是 core 模块的 internal API，这里按同一条 SQL 直接写 sync_put_submissions（INSERT OR IGNORE）。
            store.db.transaction { tx ->
                tx.exec(
                    "INSERT OR IGNORE INTO sync_put_submissions (event_id, href, icalendar_data, event_version) VALUES (?, ?, ?, ?)",
                    event.id, homeHref, moved.icalendarData, moved.updatedAtMs,
                )
            }
            store.events.markError(event.id, "目标路径已被占用")
            store.outbox.delete(event.id)
            val stuck = store.events.get(event.id)!!
            assertEquals(SyncStatus.ERROR, stuck.syncStatus)
            assertEquals("目标路径已被占用", stuck.lastError)
            assertEquals(store.home.id, stuck.calendarId)
            // remote_href 仍是 work 的旧路径：目标写入从未获确认
            assertEquals(event.remoteHref, stuck.remoteHref)
            assertEquals(event.etag, stuck.etag)
            assertTrue(store.outbox.listAll().isEmpty())
            val submissionRows = store.db.query("SELECT href, event_version FROM sync_put_submissions WHERE event_id = ?", event.id) { r -> r.string(0) to r.long(1) }
            assertEquals(listOf(homeHref to moved.updatedAtMs), submissionRows)

            // 不点「清除错误重试」，直接在编辑器里只改标题、日历仍是 home：保存成功且转回 MODIFIED_LOCAL，
            // outbox 必须仍是 MOVE（目标 home / home 的 href，old_* = work / work 的 href / 源 etag）——与 clearError 重试的意图完全一致
            val reopened = initialEditorState(stuck, editor, shanghai)
            assertEquals(store.home.id, reopened.calendarId)
            assertTrue(reopened.canSave)
            val renamedState = reopened.copy(title = "只改标题")
            val edited = executeEditorSave(store.events, renamedState, editorDraftOf(renamedState, RruleEdit.None)!!, store.home.id)
            assertEquals("只改标题", edited.summary)
            assertEquals(store.home.id, edited.calendarId)
            assertEquals(event.remoteHref, edited.remoteHref)
            assertEquals(event.etag, edited.etag)
            assertEquals(SyncStatus.MODIFIED_LOCAL, edited.syncStatus)
            assertNull(edited.lastError)
            val requeued = store.outbox.get(event.id)!!
            assertEquals(OutboxOpKind.MOVE, requeued.opKind)
            assertFalse(requeued.isMoveCleanupOnly)
            assertEquals(store.home.id, requeued.targetCalendarId)
            assertEquals(homeHref, requeued.targetHref)
            assertEquals(store.work.id, requeued.oldCalendarId)
            assertEquals(event.remoteHref, requeued.oldRemoteHref)
            assertEquals(event.etag, requeued.oldEtag)
            assertEquals(listOf(event.id), store.outbox.listAll().map { it.eventId })
            // 过期的 sync_put_submissions 已清理：下次同步 beginPut 会按本次编辑后的 ICS 与时间戳重新记录
            assertTrue(store.db.query("SELECT href FROM sync_put_submissions WHERE event_id = ?", event.id) { it.string(0) }.isEmpty())
            assertEquals(listOf(event.id), store.db.query("SELECT id FROM events WHERE uid = ?", event.uid) { it.string(0) })
            assertEquals(alarmBlocks(event.icalendarData), alarmBlocks(edited.icalendarData))
        }
    }

    @Test
    fun `步骤 2 的源 DELETE 遇 412 落 ERROR 的事件经 executeEditorSave 换日历整笔拒绝且 SQLite 与 outbox 完全不变，同日历编辑不受影响`() {
        EditorStore().use { store ->
            val extra: Calendar = store.work.copy(id = "extra", remoteUrl = "https://example.test/extra/", displayName = "备用", remoteColor = "#2FBF71")
            store.calendars.upsert(extra)
            val event = store.insert(store.work, FIDELITY_UID, fidelityIcs(FIDELITY_UID))
            // work → home：步骤 1（PUT home 成功）后行 href 切到 home，outbox 降级为仅清理态 MOVE（只待 DELETE work）
            val state = initialEditorState(event, editor, shanghai)
            val movedState = state.copy(title = "第一次搬家", calendarId = store.home.id)
            val moved = executeEditorSave(store.events, movedState, editorDraftOf(movedState, RruleEdit.None)!!, store.home.id)
            val homeHref = store.outbox.get(event.id)!!.targetHref!!
            val step1 = store.events.acknowledgeMoveStep1(event.id, "etag-step1", homeHref, moved.updatedAtMs)
            assertTrue(store.outbox.get(event.id)!!.isMoveCleanupOnly)

            // 步骤 2（DELETE work）得 412 且远端 work 端已被他人修改：引擎 markError（带远端新内容快照），同时保留仅清理态 MOVE（不丢失源清理路径）
            val remoteEdited = fidelityIcs(FIDELITY_UID).replace("SUMMARY:合成周同步", "SUMMARY:别处改过的标题")
            store.events.markError(event.id, "原日历资源已被修改，请在冲突面板处理", remoteEdited, "etag-remote")
            val stuck = store.events.get(event.id)!!
            assertEquals(SyncStatus.ERROR, stuck.syncStatus)
            assertEquals("原日历资源已被修改，请在冲突面板处理", stuck.lastError)
            assertEquals(store.home.id, stuck.calendarId)
            assertEquals(homeHref, stuck.remoteHref)
            assertEquals(remoteEdited, stuck.conflictRemoteIcs)
            assertEquals("etag-remote", stuck.conflictRemoteEtag)
            val stuckOp = store.outbox.get(event.id)!!
            assertEquals(OutboxOpKind.MOVE, stuckOp.opKind)
            assertTrue(stuckOp.isMoveCleanupOnly)
            assertEquals(store.work.id, stuckOp.oldCalendarId)
            assertEquals(step1.let { event.remoteHref }, stuckOp.oldRemoteHref)

            // 未解决的同步错误：换到备用日历、或换回原日历 work，executeEditorSave 均抛 IllegalStateException，事务整笔回滚
            val reopened = initialEditorState(stuck, editor, shanghai)
            assertEquals(store.home.id, reopened.calendarId)
            assertTrue(reopened.canSave)
            val beforeRow = store.events.get(event.id)
            val beforeSql = rowSnapshot(store, event.id)
            val beforeOutbox = outboxSnapshot(store)
            for (target in listOf(extra, store.work)) {
                val toOther = reopened.copy(title = "不应落库", calendarId = target.id)
                val error = assertThrows(IllegalStateException::class.java) {
                    executeEditorSave(store.events, toOther, editorDraftOf(toOther, RruleEdit.None)!!, target.id)
                }
                assertEquals("事件存在未解决的同步错误，不能更换日历", error.message)
                assertEquals(beforeRow, store.events.get(event.id))
                assertEquals(beforeSql, rowSnapshot(store, event.id))
                assertEquals(beforeOutbox, outboxSnapshot(store))
            }
            assertTrue(store.events.listByCalendar(extra.id).isEmpty())
            assertTrue(store.events.listByCalendar(store.work.id).isEmpty())
            assertEquals(listOf(event.id), store.events.listByCalendar(store.home.id).map { it.id })

            // 同日历（「编辑后重试」）只改标题并保存：清除 ERROR 并写入 home 新内容，但必须继续保留仅清理态 MOVE（源工作区清理路径不丢失），
            // 紧接着再尝试从 home 换到 extra 或 work 仍必须被 SOURCE_CLEANUP_PENDING 拒绝，绝不退化成普通 UPDATE(home) 后放行换日历
            val sameCalendar = reopened.copy(title = "错误态只改标题")
            val renamed = executeEditorSave(store.events, sameCalendar, editorDraftOf(sameCalendar, RruleEdit.None)!!, store.home.id)
            assertEquals("错误态只改标题", renamed.summary)
            assertEquals(store.home.id, renamed.calendarId)
            assertEquals(homeHref, renamed.remoteHref)
            assertEquals(SyncStatus.MODIFIED_LOCAL, renamed.syncStatus)
            assertNull(renamed.lastError)
            val stillCleanup = store.outbox.get(event.id)!!
            assertEquals(OutboxOpKind.MOVE, stillCleanup.opKind)
            assertTrue(stillCleanup.isMoveCleanupOnly)
            assertEquals(store.home.id, stillCleanup.targetCalendarId)
            assertNull(stillCleanup.targetHref)
            assertEquals(store.work.id, stillCleanup.oldCalendarId)
            assertEquals(event.remoteHref, stillCleanup.oldRemoteHref)
            assertEquals(listOf(event.id), store.outbox.listAll().map { it.eventId })

            val afterEditReopened = initialEditorState(renamed, editor, shanghai)
            val afterEditBeforeRow = store.events.get(event.id)
            val afterEditBeforeSql = rowSnapshot(store, event.id)
            val afterEditBeforeOutbox = outboxSnapshot(store)
            for (target in listOf(extra, store.work)) {
                val blocked = afterEditReopened.copy(title = "清理前仍不得换日历", calendarId = target.id)
                val error = assertThrows(IllegalStateException::class.java) {
                    executeEditorSave(store.events, blocked, editorDraftOf(blocked, RruleEdit.None)!!, target.id)
                }
                assertEquals("原日历旧资源尚未清理完成，请先同步后再更换日历", error.message)
                assertEquals(afterEditBeforeRow, store.events.get(event.id))
                assertEquals(afterEditBeforeSql, rowSnapshot(store, event.id))
                assertEquals(afterEditBeforeOutbox, outboxSnapshot(store))
            }
        }
    }

    // ----------------------------------------------------------------断言工具

    /** 当前提醒计划中每条提醒的 (alarmKey, index, triggerAt)，按计划器输出顺序。 */
    private fun alarmIdentities(store: EditorStore, now: Instant): List<Triple<AlarmId, Int, Instant>> {
        val planned = ReminderPlanner.plan(now, shanghai, readReminderCandidates(store.series, now, shanghai))
        return planned.map { Triple(it.id, it.id.index, it.triggerAt) }
    }

    /** 直接读 SQLite 的 events 行中编辑事务会触碰的列（含 updated_at_ms：被拒绝的保存连时间戳都不能变）。 */
    private fun rowSnapshot(store: EditorStore, eventId: String): List<String?> =
        store.db.query("SELECT summary, calendar_id, icalendar_data, sync_status, remote_href, etag, updated_at_ms FROM events WHERE id = ?", eventId) { r ->
            (0..6).map { if (r.isNull(it)) null else r.string(it) }
        }.single()

    /** 直接读 SQLite 的全部 sync_outbox 行（event_id, op_kind, target_calendar_id, target_href, old_calendar_id, old_remote_href, old_etag）。 */
    private fun outboxSnapshot(store: EditorStore): List<List<Any?>> =
        store.db.query("SELECT event_id, op_kind, target_calendar_id, target_href, old_calendar_id, old_remote_href, old_etag FROM sync_outbox ORDER BY id") { r ->
            (0..6).map { if (r.isNull(it)) null else r.string(it) }
        }

    // ----------------------------------------------------------------合成语料

    /** 取出 ics 中每个 `BEGIN:VALARM … END:VALARM` 块（含首尾行）的原文；空行（块间分隔）不计。 */
    private fun alarmBlocks(ics: String): List<String> {
        val lines = ics.split("\r\n").filter { it.isNotEmpty() }
        val blocks = mutableListOf<String>()
        var current: MutableList<String>? = null
        for (line in lines) {
            when (line) {
                "BEGIN:VALARM" -> current = mutableListOf(line)
                "END:VALARM" -> {
                    current!!.add(line)
                    blocks += current.joinToString("\r\n")
                    current = null
                }
                else -> current?.add(line)
            }
        }
        return blocks
    }

    /** 草稿重写出的 DISPLAY 块形态（`DefaultIcsEditor.alarmBlock`）：ACTION / DESCRIPTION=标题 / TRIGGER（定时提醒不写 RELATED）。 */
    private fun displayAlarmBlock(summary: String, trigger: String): String =
        listOf("BEGIN:VALARM", "ACTION:DISPLAY", "DESCRIPTION:${IcsText.escape(summary)}", trigger, "END:VALARM").joinToString("\r\n")

    /** 合成主事件：双同刻 -PT15M DISPLAY 提醒（各自带 UID / X-WR-ALARMUID / ACKNOWLEDGED / X-APPLE-DEFAULT-ALARM）+ 未知属性 + 一条非 DISPLAY 块。 */
    private fun fidelityIcs(uid: String): String = listOf(
        "BEGIN:VCALENDAR",
        "VERSION:2.0",
        "PRODID:-//Example//Synth//CN",
        "BEGIN:VTIMEZONE",
        "TZID:Asia/Shanghai",
        "BEGIN:STANDARD",
        "DTSTART:19700101T000000",
        "TZOFFSETFROM:+0800",
        "TZOFFSETTO:+0800",
        "TZNAME:CST",
        "END:STANDARD",
        "END:VTIMEZONE",
        "BEGIN:VEVENT",
        "UID:$uid",
        "DTSTAMP:20260601T000000Z",
        "SEQUENCE:3",
        "X-MICROSOFT-CDO-APPT-SEQUENCE:3",
        "SUMMARY:合成周同步",
        "LOCATION:线上会议室 Z",
        "DTSTART;TZID=Asia/Shanghai:20260602T140000",
        "DTEND;TZID=Asia/Shanghai:20260602T150000",
        "DESCRIPTION:多字节中文描述行，用于验证逐字节保留",
        "BEGIN:VALARM",
        "ACTION:DISPLAY",
        "TRIGGER:-PT15M",
        "UID:alarm-$uid-a",
        "X-WR-ALARMUID:alarm-$uid-a",
        "ACKNOWLEDGED:20260601T000000Z",
        "X-APPLE-DEFAULT-ALARM:TRUE",
        "END:VALARM",
        "BEGIN:VALARM",
        "ACTION:DISPLAY",
        "TRIGGER:-PT15M",
        "UID:alarm-$uid-b",
        "X-WR-ALARMUID:alarm-$uid-b",
        "END:VALARM",
        "BEGIN:VALARM",
        "ACTION:AUDIO",
        "TRIGGER:-PT10M",
        "X-KEEP-ME:yes",
        "END:VALARM",
        "END:VEVENT",
        "END:VCALENDAR",
        "",
    ).joinToString("\r\n")

    /** 合成全天月重复主事件（RRULE 无法映射为预设）：两条全天提醒 -PT15H / -PT12H。 */
    private fun monthlyIcs(): String = listOf(
        "BEGIN:VCALENDAR",
        "VERSION:2.0",
        "PRODID:-//Example//Synth//CN",
        "BEGIN:VEVENT",
        "UID:$MONTHLY_UID",
        "DTSTAMP:20260601T000000Z",
        "SUMMARY:合成月度复盘",
        "DTSTART;VALUE=DATE:20260610",
        "DTEND;VALUE=DATE:20260611",
        "RRULE:FREQ=MONTHLY;COUNT=25;INTERVAL=1;BYMONTHDAY=10",
        "BEGIN:VALARM",
        "ACTION:DISPLAY",
        "TRIGGER:-PT15H",
        "END:VALARM",
        "BEGIN:VALARM",
        "ACTION:DISPLAY",
        "TRIGGER:-PT12H",
        "END:VALARM",
        "END:VEVENT",
        "END:VCALENDAR",
        "",
    ).joinToString("\r\n")

    /** 合成单 VEVENT（无 VTIMEZONE，起止行由调用方给出）：每条提醒以内容行列表描述，包成完整的 BEGIN/END:VALARM 块。 */
    private fun alarmIcs(uid: String, dtStart: String, dtEnd: String, vararg alarms: List<String>): String = buildList {
        addAll(
            listOf(
                "BEGIN:VCALENDAR", "VERSION:2.0", "PRODID:-//Example//Synth//CN",
                "BEGIN:VEVENT", "UID:$uid", "DTSTAMP:20260401T000000Z", "SUMMARY:合成提醒边界", dtStart, dtEnd,
                "LOCATION:合成地点", "DESCRIPTION:合成描述（逐字节保留）",
            ),
        )
        for (alarm in alarms) {
            add("BEGIN:VALARM")
            addAll(alarm)
            add("END:VALARM")
        }
        addAll(listOf("END:VEVENT", "END:VCALENDAR"))
    }.joinToString("\r\n", postfix = "\r\n")

    private companion object {
        const val FIDELITY_UID = "editor-fidelity-0001"
        const val MONTHLY_UID = "editor-monthly-0002"
        const val ABSOLUTE_UID = "editor-absolute-0003"
        const val ABSOLUTE_ALLDAY_UID = "editor-absolute-allday-0004"
        const val RELATED_END_ALLDAY_UID = "editor-related-end-allday-0005"
        const val SUB_MINUTE_UID = "editor-sub-minute-0006"
        const val RELATED_END_TIMED_UID = "editor-related-end-timed-0007"
        const val ALLDAY_SUB_MINUTE_UID = "editor-allday-sub-minute-0008"
        const val LEGACY_DOUBLE_UID = "editor-legacy-double-0009"
        const val LEGACY_ALLDAY_UID = "editor-legacy-allday-0010"
        const val LEGACY_AFTER_START_UID = "editor-legacy-after-start-0011"
    }
}

// ----------------------------------------------------------------真实 SQLite（JDBC）测试基建

/** 真实 SQLite + 真实仓储：账户、日历（可编辑 / 只读 / 隐藏）、事件、outbox、系列读取。 */
private class EditorStore : AutoCloseable {
    val db: SqlDatabase = JdbcSqlDatabase().also { SchemaMigrator.migrate(it) }
    private var nextId = 0
    private val nowMs = Instant.parse("2026-06-01T00:00:00Z").toEpochMilli()
    val outbox = OutboxRepository(db) { nowMs }
    val events = EventRepository(
        db = db, icsEditor = DefaultIcsEditor(), systemZone = ZoneId.of("Asia/Shanghai"), clock = { nowMs },
        ids = { "row-${++nextId}" }, outbox = outbox,
    )
    val series = DefaultSeriesRepository(db)
    val calendars = CalendarRepository(db) { nowMs }
    val work: Calendar = Calendar(
        "work", Account.SINGLE_ACCOUNT_ID, "https://example.test/work/", "工作", "#E8552F", null,
        isVisible = true, isLocalReadonly = false, remoteReadonly = false, supportsSyncToken = false, ctag = null, syncToken = null, sortOrder = 0, updatedAtMs = 0L,
    )
    val home: Calendar = work.copy(id = "home", remoteUrl = "https://example.test/home/", displayName = "个人", remoteColor = "#2F6BE8")
    val locked: Calendar = work.copy(id = "locked", remoteUrl = "https://example.test/locked/", displayName = "只读", remoteReadonly = true)
    /** 已隐藏的日历：既非只读也非不存在，但可见性为 false，不可作为任何事件的保存目标。 */
    val hidden: Calendar = work.copy(id = "hidden", remoteUrl = "https://example.test/hidden/", displayName = "隐藏", isVisible = false)

    init {
        AccountRepository(db) { nowMs }.upsert(Account(Account.SINGLE_ACCOUNT_ID, "https://example.test", "user", null, null, null, 0L, 0L))
        calendars.upsert(work)
        calendars.upsert(home)
        calendars.upsert(locked)
        calendars.upsert(hidden)
    }

    fun insert(calendar: Calendar, uid: String, ics: String): Event =
        events.upsertFromRemote(calendar.id, uid, "/${calendar.id}/$uid.ics", "etag-$uid", ics, ZoneId.of("Asia/Shanghai")).event

    override fun close() = db.close()
}

/** 与 core 测试 `JdbcSqlDatabase` 同构的最小实现：单连接 + SAVEPOINT 嵌套事务，供 app 模块 JVM 单测跑真实 SQLite。 */
private class JdbcSqlDatabase : SqlDatabase {
    private val conn: Connection = DriverManager.getConnection("jdbc:sqlite::memory:")
    private val lock = ReentrantLock()
    private val tx = JdbcTx()
    private var depth = 0

    init {
        conn.autoCommit = true
        primitives("PRAGMA foreign_keys=ON")
        primitives("PRAGMA busy_timeout=5000")
    }

    private fun primitives(sql: String) {
        conn.createStatement().use { st ->
            st.execute(sql)
            st.resultSet?.close()
        }
    }

    private fun rawExec(sql: String) {
        conn.createStatement().use { it.execute(sql) }
    }

    override fun userVersion(): Int = transaction { t -> t.query("PRAGMA user_version") { it.long(0).toInt() }.first() }

    override fun <T> transaction(block: (SqlTx) -> T): T {
        lock.lock()
        try {
            if (depth > 0) {
                val sp = "calw_sp_$depth"
                rawExec("SAVEPOINT $sp")
                depth++
                try {
                    val result = block(tx)
                    rawExec("RELEASE SAVEPOINT $sp")
                    return result
                } catch (e: Throwable) {
                    try {
                        rawExec("ROLLBACK TO SAVEPOINT $sp")
                        rawExec("RELEASE SAVEPOINT $sp")
                    } catch (suppressed: SQLException) {
                        e.addSuppressed(suppressed)
                    }
                    throw e
                } finally {
                    depth--
                }
            }
            conn.autoCommit = false
            depth = 1
            try {
                val result = block(tx)
                conn.commit()
                return result
            } catch (e: Throwable) {
                try {
                    conn.rollback()
                } catch (suppressed: SQLException) {
                    e.addSuppressed(suppressed)
                }
                throw e
            } finally {
                depth = 0
                conn.autoCommit = true
            }
        } finally {
            lock.unlock()
        }
    }

    override fun close() = conn.close()

    private fun bind(st: PreparedStatement, args: Array<out Any?>) {
        args.forEachIndexed { i, arg ->
            when (arg) {
                null -> st.setObject(i + 1, null)
                is Long -> st.setLong(i + 1, arg)
                is Int -> st.setInt(i + 1, arg)
                is Boolean -> st.setInt(i + 1, if (arg) 1 else 0)
                is String -> st.setString(i + 1, arg)
                is ByteArray -> st.setBytes(i + 1, arg)
                else -> st.setObject(i + 1, arg)
            }
        }
    }

    private inner class JdbcTx : SqlTx {
        private var lastChanges = 0L

        override fun exec(sql: String, vararg args: Any?) {
            conn.prepareStatement(sql).use { st ->
                bind(st, args)
                if (st.execute()) drain(st.resultSet) else lastChanges = st.updateCount.toLong()
            }
        }

        override fun execInsert(sql: String, vararg args: Any?): Long {
            conn.prepareStatement(sql).use { st ->
                bind(st, args)
                st.executeUpdate()
                lastChanges = st.updateCount.toLong()
            }
            conn.createStatement().use { st ->
                st.executeQuery("SELECT last_insert_rowid()").use { rs -> if (rs.next()) return rs.getLong(1) }
            }
            return 0L
        }

        override fun <T> query(sql: String, vararg args: Any?, map: (SqlRow) -> T): List<T> {
            conn.prepareStatement(sql).use { st ->
                bind(st, args)
                val out = ArrayList<T>()
                st.executeQuery().use { rs ->
                    val row = JdbcRow(rs)
                    while (rs.next()) out += map(row)
                }
                return out
            }
        }

        override fun changes(): Long = lastChanges

        private fun drain(rs: ResultSet?) {
            while (rs?.next() == true) { /* 读完丢弃 */ }
            rs?.close()
        }
    }

    private class JdbcRow(private val rs: ResultSet) : SqlRow {
        override fun long(i: Int): Long = rs.getLong(i + 1)
        override fun string(i: Int): String = rs.getString(i + 1)
        override fun isNull(i: Int): Boolean = rs.getObject(i + 1) == null
        override fun double(i: Int): Double = rs.getDouble(i + 1)
    }
}
