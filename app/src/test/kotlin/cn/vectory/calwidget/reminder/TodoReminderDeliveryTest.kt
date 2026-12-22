package cn.vectory.calwidget.reminder

import cn.vectory.calwidget.core.domain.AlarmId
import cn.vectory.calwidget.core.domain.AlarmIdCodec
import cn.vectory.calwidget.core.domain.AlarmIdentity
import cn.vectory.calwidget.core.domain.ReminderPlanner
import cn.vectory.calwidget.core.ical.DefaultIcsEditor
import cn.vectory.calwidget.core.ical.VTodoDraft
import cn.vectory.calwidget.core.ical.VTodoEditor
import cn.vectory.calwidget.core.ical.VTodoRecurrenceMath
import cn.vectory.calwidget.core.ical.VTodoRecurrenceNext
import cn.vectory.calwidget.core.ical.VTodoReminder
import cn.vectory.calwidget.core.ical.VTodoTime
import cn.vectory.calwidget.core.model.Account
import cn.vectory.calwidget.core.model.Calendar
import cn.vectory.calwidget.core.series.AlarmSpec
import cn.vectory.calwidget.core.series.OccurrenceId
import cn.vectory.calwidget.core.series.SeriesKey
import cn.vectory.calwidget.core.storage.AccountRepository
import cn.vectory.calwidget.core.storage.CalendarRepository
import cn.vectory.calwidget.core.storage.DefaultSeriesRepository
import cn.vectory.calwidget.core.storage.DefaultSnoozeRepository
import cn.vectory.calwidget.core.storage.EventRepository
import cn.vectory.calwidget.core.storage.FiredReminderRepository
import cn.vectory.calwidget.core.storage.LegacyOccurrenceRef
import cn.vectory.calwidget.core.storage.SchemaMigrator
import cn.vectory.calwidget.core.storage.Snooze
import cn.vectory.calwidget.core.storage.SqlDatabase
import cn.vectory.calwidget.core.storage.SqlRow
import cn.vectory.calwidget.core.storage.SqlTx
import cn.vectory.calwidget.core.storage.TodoFields
import cn.vectory.calwidget.core.storage.TodoRecord
import cn.vectory.calwidget.core.storage.TodoRepository
import cn.vectory.calwidget.fixtures.vevent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.sql.DriverManager
import java.sql.ResultSet
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZoneOffset

class TodoReminderDeliveryTest {
    private val utc: ZoneId = ZoneOffset.UTC
    private val now: Instant = Instant.parse("2026-12-20T09:00:00Z")

    private class RecordedOutput : ReminderOutput {
        val postedEvents = mutableListOf<ReminderNotice>()
        val postedTodos = mutableListOf<TodoReminderNotice>()
        val scheduled = mutableListOf<Pair<Snooze, Instant>>()
        val cancelled = mutableListOf<Snooze>()
        val cancelledNotices = mutableListOf<String>()
        val cancelledLegacy = mutableListOf<LegacyOccurrenceRef>()

        override fun post(notice: ReminderNotice, zone: ZoneId): Boolean = postedEvents.add(notice)
        override fun postTodo(notice: TodoReminderNotice, zone: ZoneId): Boolean = postedTodos.add(notice)
        override fun schedule(row: Snooze, at: Instant) { scheduled += row to at }
        override fun cancel(row: Snooze) { cancelled += row }
        override fun cancelNotice(tag: String) { cancelledNotices += tag }
        override fun cancelLegacyNotice(ref: LegacyOccurrenceRef) { cancelledLegacy += ref }
        override fun legacyNeedsNewNotice() = Unit
    }

    private class TestStore : AutoCloseable {
        val db = MemoryDb().also { SchemaMigrator.migrate(it) }
        val accounts = AccountRepository(db)
        val calendars = CalendarRepository(db)
        val series = DefaultSeriesRepository(db)
        val snoozes = DefaultSnoozeRepository(db)
        val fired = FiredReminderRepository(db)
        val todos = TodoRepository(db)
        val todoEditor = VTodoEditor()
        private var nextEventId = 0
        private var nextEtag = 0
        val events = EventRepository(db, DefaultIcsEditor(), ZoneOffset.UTC, ids = { "ev-${++nextEventId}" })

        init {
            accounts.upsert(Account(Account.SINGLE_ACCOUNT_ID, "https://example.test", "user", null, null, null, 0L, 0L))
            calendars.upsert(
                Calendar(
                    id = "cal",
                    accountId = Account.SINGLE_ACCOUNT_ID,
                    remoteUrl = "https://example.test/cal/",
                    displayName = "混合集合",
                    remoteColor = "#4A6FA5",
                    localColor = null,
                    isVisible = true,
                    isLocalReadonly = false,
                    remoteReadonly = false,
                    supportsSyncToken = false,
                    ctag = null,
                    syncToken = null,
                    sortOrder = 0,
                    updatedAtMs = 0L,
                    eventsEnabled = true,
                    todosEnabled = true,
                    declaredComponents = Calendar.DeclaredComponents.BOTH,
                    todoCompat = cn.vectory.calwidget.core.model.TodoCompat.ON,
                ),
            )
        }

        fun insertEvent(uid: String, startSpec: String, vararg props: String) {
            val ics = (listOf("BEGIN:VCALENDAR", "VERSION:2.0", vevent(uid, startSpec, *props), "END:VCALENDAR"))
                .joinToString("\r\n", postfix = "\r\n")
            events.upsertFromRemote("cal", uid, "/cal/$uid.ics", "etag-${++nextEtag}", ics)
        }

        fun insertTodo(uid: String, ics: String, calendarId: String = "cal"): TodoRecord {
            val fields = todoEditor.index(ics, uid, ZoneOffset.UTC).toFields()
            return todos.insertLocal(
                calendarId = calendarId,
                uid = uid,
                targetHref = "/$calendarId/$uid.ics",
                icalendarData = ics,
                fields = fields,
                id = "td-$uid",
            )
        }

        fun updateTodoIcs(id: String, uid: String, ics: String): TodoRecord {
            val fields = todoEditor.index(ics, uid, ZoneOffset.UTC).toFields()
            return todos.updateLocal(id, ics, fields)
        }

        fun delivery(output: ReminderOutput) = ReminderDelivery(
            series = series,
            snoozes = snoozes,
            markFired = fired::markFired,
            output = output,
            todos = todos,
            calendars = calendars,
            todoZoneProvider = { ZoneOffset.UTC },
            isFired = fired::isFired,
            todoEditor = todoEditor,
        )

        override fun close() = db.close()
    }

    @Test
    fun `混合事件与待办 snooze 跨重启保留并按时投递后清理`() = TestStore().use { store ->
        store.insertEvent("ev1", ":20261220T091500Z", "SUMMARY:晨会", eventDisplayAlarm("-PT15M"))
        val todoIcs = store.todoEditor.create(
            VTodoDraft(
                summary = "提交周报",
                due = VTodoTime.InstantTime(Instant.parse("2026-12-20T09:15:00Z")),
                reminders = listOf(VTodoReminder.BeforeDue(15)),
            ),
            uid = "td1",
            now = now,
            systemZone = utc,
        )
        store.insertTodo("td1", todoIcs)

        val eventAlarmId = AlarmId(OccurrenceId.Single(SeriesKey("cal", "ev1")), 0, AlarmSpec.Relative(Duration.ofMinutes(-15)))
        val eventAppt = AlarmAppointment(eventAlarmId, now)
        val todoPlanned = readTodoPlan(store.todos, store.todoEditor, store.calendars, store.fired::isFired, now, utc).single()
        val todoAppt = UnifiedAlarmAppointment(todoPlanned.identity, todoPlanned.triggerAt)
        assertTrue(todoAppt.alarmKey.startsWith("ta1."))
        assertTrue(todoAppt.firedKey.startsWith("tf1."))
        assertEquals(now, todoAppt.expectedAt)

        val firstOut = RecordedOutput()
        val first = store.delivery(firstOut)

        // 首次触发并记账
        assertEquals(DeliveryResult.DONE, first.handle(ReminderRequest.Current(ReminderAction.FIRE, eventAppt), now, utc))
        assertEquals(DeliveryResult.DONE, first.handle(ReminderRequest.Todo(ReminderAction.FIRE, todoAppt), now, utc))
        assertEquals(1, firstOut.postedEvents.size)
        assertEquals(1, firstOut.postedTodos.size)
        assertEquals("提交周报", firstOut.postedTodos.single().todo.summary)
        assertEquals(todoAppt.alarmKey, firstOut.postedTodos.single().tag)

        // 重复触发不二次投递
        first.handle(ReminderRequest.Current(ReminderAction.FIRE, eventAppt), now, utc)
        first.handle(ReminderRequest.Todo(ReminderAction.FIRE, todoAppt), now, utc)
        assertEquals(1, firstOut.postedEvents.size)
        assertEquals(1, firstOut.postedTodos.size)

        // 各自点击「10 分钟后再提醒」
        assertEquals(DeliveryResult.DONE, first.handle(ReminderRequest.Current(ReminderAction.SNOOZE, eventAppt), now.plusSeconds(5), utc))
        assertEquals(DeliveryResult.DONE, first.handle(ReminderRequest.Todo(ReminderAction.SNOOZE, todoAppt), now.plusSeconds(10), utc))
        assertEquals(2, store.snoozes.list().size)
        assertEquals(listOf(eventAppt.alarmKey, todoAppt.alarmKey), firstOut.cancelledNotices)

        val eventSnooze = store.snoozes.get(eventAppt.alarmKey)!!
        val todoSnooze = store.snoozes.get(todoAppt.alarmKey)!!

        // 模拟重启：新建 ReminderDelivery 复核全部 snooze（尚未到期，不投递只重排）
        val afterBootOut = RecordedOutput()
        val afterBoot = store.delivery(afterBootOut)
        for (row in store.snoozes.list()) {
            assertEquals(DeliveryResult.DONE, afterBoot.recheckSnooze(row, now.plusSeconds(30), utc, deliver = false))
        }
        assertTrue(afterBootOut.postedEvents.isEmpty())
        assertTrue(afterBootOut.postedTodos.isEmpty())
        assertEquals(setOf(eventAppt.alarmKey, todoAppt.alarmKey), afterBootOut.scheduled.map { it.first.alarmKey }.toSet())

        // 到期后分别投递并清理，重放不再重复发送
        val evDue = Instant.ofEpochMilli(eventSnooze.dueAtMs)
        val tdDue = Instant.ofEpochMilli(todoSnooze.dueAtMs)
        repeat(2) {
            assertEquals(
                DeliveryResult.DONE,
                afterBoot.handle(ReminderRequest.Current(ReminderAction.SNOOZE_FIRE, eventAppt, eventSnooze.dueAtMs), evDue, utc),
            )
            assertEquals(
                DeliveryResult.DONE,
                afterBoot.handle(ReminderRequest.Todo(ReminderAction.SNOOZE_FIRE, todoAppt, todoSnooze.dueAtMs), tdDue, utc),
            )
        }
        assertEquals(1, afterBootOut.postedEvents.size)
        assertEquals(1, afterBootOut.postedTodos.size)
        assertTrue(store.snoozes.list().isEmpty())
        assertTrue(store.fired.isFired("s1.${eventAppt.firedKey}.${eventSnooze.dueAtMs}"))
        assertTrue(store.fired.isFired("s1.${todoAppt.firedKey}.${todoSnooze.dueAtMs}"))
    }

    @Test
    fun `完成或取消待办后待触发提醒与 snooze 全部失效`() = TestStore().use { store ->
        val ics = store.todoEditor.create(
            VTodoDraft(
                summary = "整理发票",
                due = VTodoTime.InstantTime(Instant.parse("2026-12-20T09:15:00Z")),
                reminders = listOf(VTodoReminder.BeforeDue(15)),
            ),
            uid = "inv",
            now = now,
            systemZone = utc,
        )
        val todo = store.insertTodo("inv", ics)
        val planned = readTodoPlan(store.todos, store.todoEditor, store.calendars, store.fired::isFired, now, utc).single()
        val appt = UnifiedAlarmAppointment(planned.identity, planned.triggerAt)

        // 先完成再触发 FIRE：绝不投递
        val completedIcs = store.todoEditor.completeNonRecurring(ics, "inv", now, utc)
        store.updateTodoIcs(todo.id, "inv", completedIcs)
        val out = RecordedOutput()
        val delivery = store.delivery(out)
        assertEquals(DeliveryResult.DONE, delivery.handle(ReminderRequest.Todo(ReminderAction.FIRE, appt), now, utc))
        assertTrue(out.postedTodos.isEmpty())

        // 恢复为活跃 -> 触发 -> snooze -> 完成 -> SNOOZE_FIRE 必须删行且不投递
        store.updateTodoIcs(todo.id, "inv", ics)
        assertEquals(DeliveryResult.DONE, delivery.handle(ReminderRequest.Todo(ReminderAction.FIRE, appt), now, utc))
        assertEquals(1, out.postedTodos.size)
        assertEquals(DeliveryResult.DONE, delivery.handle(ReminderRequest.Todo(ReminderAction.SNOOZE, appt), now.plusSeconds(2), utc))
        val snoozeRow = store.snoozes.get(appt.alarmKey)!!

        store.updateTodoIcs(todo.id, "inv", completedIcs)
        assertEquals(
            DeliveryResult.DONE,
            delivery.handle(
                ReminderRequest.Todo(ReminderAction.SNOOZE_FIRE, appt, snoozeRow.dueAtMs),
                Instant.ofEpochMilli(snoozeRow.dueAtMs),
                utc,
            ),
        )
        assertEquals(1, out.postedTodos.size)
        assertNull(store.snoozes.get(appt.alarmKey))
        assertTrue(out.cancelled.contains(snoozeRow))

        // 取消（CANCELLED）同样使待发与 snooze 失效
        val cancelledIcs = store.todoEditor.update(
            ics,
            "inv",
            VTodoDraft(
                summary = "整理发票",
                status = "CANCELLED",
                due = VTodoTime.InstantTime(Instant.parse("2026-12-20T09:15:00Z")),
                reminders = listOf(VTodoReminder.BeforeDue(15)),
            ),
            now = now,
            systemZone = utc,
        )
        store.updateTodoIcs(todo.id, "inv", ics)
        assertEquals(DeliveryResult.DONE, delivery.handle(ReminderRequest.Todo(ReminderAction.SNOOZE, appt), now.plusSeconds(5), utc))
        val cancelledRow = store.snoozes.get(appt.alarmKey)!!
        store.updateTodoIcs(todo.id, "inv", cancelledIcs)
        assertEquals(DeliveryResult.DONE, delivery.recheckSnooze(cancelledRow, now.plusSeconds(60), utc, deliver = true))
        assertEquals(1, out.postedTodos.size)
        assertTrue(store.snoozes.list().isEmpty())
        assertTrue(out.cancelled.contains(cancelledRow))
    }

    @Test
    fun `重复待办推进变更 slotKey 后旧槽位提醒与 snooze 立即失效`() = TestStore().use { store ->
        val slot1Due = Instant.parse("2026-12-20T09:15:00Z")
        val initialIcs = store.todoEditor.create(
            VTodoDraft(
                summary = "每日浇花",
                dtStart = VTodoTime.InstantTime(slot1Due),
                due = VTodoTime.InstantTime(slot1Due),
                rrule = "FREQ=DAILY;COUNT=3",
                reminders = listOf(VTodoReminder.BeforeDue(15)),
            ),
            uid = "water",
            now = now,
            systemZone = utc,
        )
        val todo = store.insertTodo("water", initialIcs)
        val slot1Planned = readTodoPlan(store.todos, store.todoEditor, store.calendars, store.fired::isFired, now, utc).single()
        val slot1Appt = UnifiedAlarmAppointment(slot1Planned.identity, slot1Planned.triggerAt)

        val out = RecordedOutput()
        val delivery = store.delivery(out)
        assertEquals(DeliveryResult.DONE, delivery.handle(ReminderRequest.Todo(ReminderAction.FIRE, slot1Appt), now, utc))
        assertEquals(DeliveryResult.DONE, delivery.handle(ReminderRequest.Todo(ReminderAction.SNOOZE, slot1Appt), now.plusSeconds(3), utc))
        val oldSnooze = store.snoozes.get(slot1Appt.alarmKey)!!

        // 推进到下一期（slot2）
        val advanced = VTodoRecurrenceMath.advance(initialIcs, "water", now.plusSeconds(10), utc) as VTodoRecurrenceNext.Advanced
        store.updateTodoIcs(todo.id, "water", advanced.masterIcs)

        // 旧槽位 snooze 必须在复核时立即取消并删除，绝不投递
        assertEquals(
            DeliveryResult.DONE,
            delivery.handle(
                ReminderRequest.Todo(ReminderAction.SNOOZE_FIRE, slot1Appt, oldSnooze.dueAtMs),
                Instant.ofEpochMilli(oldSnooze.dueAtMs),
                utc,
            ),
        )
        assertEquals(1, out.postedTodos.size)
        assertNull(store.snoozes.get(slot1Appt.alarmKey))
        assertEquals(listOf(oldSnooze), out.cancelled)

        // 旧槽位 FIRE 在次日也无效，而新槽位 slot2 可正常计划并投递
        val nextDayFire = now.plus(Duration.ofDays(1))
        val slot2Planned = readTodoPlan(store.todos, store.todoEditor, store.calendars, store.fired::isFired, nextDayFire, utc).single()
        val slot2Appt = UnifiedAlarmAppointment(slot2Planned.identity, slot2Planned.triggerAt)
        assertTrue(slot2Planned.identity.slotKey != slot1Planned.identity.slotKey)
        assertEquals(DeliveryResult.DONE, delivery.handle(ReminderRequest.Todo(ReminderAction.FIRE, slot1Appt), nextDayFire, utc))
        assertEquals(1, out.postedTodos.size)
        assertEquals(DeliveryResult.DONE, delivery.handle(ReminderRequest.Todo(ReminderAction.FIRE, slot2Appt), nextDayFire, utc))
        assertEquals(2, out.postedTodos.size)
    }

    @Test
    fun `隐藏日历或关闭 todosEnabled 后待办提醒失效并删除 snooze`() = TestStore().use { store ->
        val ics = store.todoEditor.create(
            VTodoDraft(
                summary = "备份照片",
                due = VTodoTime.InstantTime(Instant.parse("2026-12-20T09:15:00Z")),
                reminders = listOf(VTodoReminder.BeforeDue(15)),
            ),
            uid = "backup",
            now = now,
            systemZone = utc,
        )
        store.insertTodo("backup", ics)
        val planned = readTodoPlan(store.todos, store.todoEditor, store.calendars, store.fired::isFired, now, utc).single()
        val appt = UnifiedAlarmAppointment(planned.identity, planned.triggerAt)

        val out = RecordedOutput()
        val delivery = store.delivery(out)
        assertEquals(DeliveryResult.DONE, delivery.handle(ReminderRequest.Todo(ReminderAction.FIRE, appt), now, utc))
        assertEquals(DeliveryResult.DONE, delivery.handle(ReminderRequest.Todo(ReminderAction.SNOOZE, appt), now.plusSeconds(1), utc))
        val snoozeRow = store.snoozes.get(appt.alarmKey)!!

        // 隐藏日历
        store.calendars.updateLocalFlags("cal", isVisible = false, isLocalReadonly = false, localColor = null)
        assertTrue(readTodoPlan(store.todos, store.todoEditor, store.calendars, store.fired::isFired, now, utc).isEmpty())
        assertEquals(DeliveryResult.DONE, delivery.recheckSnooze(snoozeRow, Instant.ofEpochMilli(snoozeRow.dueAtMs), utc, deliver = true))
        assertEquals(1, out.postedTodos.size)
        assertTrue(store.snoozes.list().isEmpty())
        assertEquals(listOf(snoozeRow), out.cancelled)

        // 恢复可见但关闭 todosEnabled 通道
        store.calendars.updateLocalFlags("cal", isVisible = true, isLocalReadonly = false, localColor = null)
        store.calendars.updateChannelFlags("cal", eventsEnabled = true, todosEnabled = false)
        assertTrue(readTodoPlan(store.todos, store.todoEditor, store.calendars, store.fired::isFired, now, utc).isEmpty())
        store.snoozes.replace(snoozeRow)
        assertEquals(DeliveryResult.DONE, delivery.recheckSnooze(snoozeRow, Instant.ofEpochMilli(snoozeRow.dueAtMs), utc, deliver = true))
        assertEquals(1, out.postedTodos.size)
        assertTrue(store.snoozes.list().isEmpty())
    }

    @Test
    fun `无有效截止待办忽略 VALARM 而 DTSTART 加 DURATION 与全天截止正常触发`() = TestStore().use { store ->
        // 仅 DTSTART，无 DUE / DURATION -> 不得生成任何候选
        val noDueIcs = (listOf(
            "BEGIN:VCALENDAR", "VERSION:2.0", "BEGIN:VTODO", "UID:no-due",
            "DTSTART:20261220T091500Z", "SUMMARY:无截止",
            todoDisplayAlarm("-PT15M"),
            "END:VTODO", "END:VCALENDAR",
        )).joinToString("\r\n", postfix = "\r\n")
        store.insertTodo("no-due", noDueIcs)

        // DTSTART + DURATION -> 有效截止 = 09:15Z，提前 15 分钟 = 09:00Z
        val durIcs = store.todoEditor.create(
            VTodoDraft(
                summary = "时长任务",
                dtStart = VTodoTime.InstantTime(Instant.parse("2026-12-20T08:15:00Z")),
                duration = "PT1H",
                reminders = listOf(VTodoReminder.BeforeDue(15)),
            ),
            uid = "dur",
            now = now,
            systemZone = utc,
        )
        store.insertTodo("dur", durIcs)

        // 全天截止 2026-12-20，当天 09:00 提醒
        val allDayIcs = store.todoEditor.create(
            VTodoDraft(
                summary = "全天待办",
                due = VTodoTime.AllDay(LocalDate.of(2026, 12, 20)),
                reminders = listOf(VTodoReminder.AllDayAt(0, LocalTime.of(9, 0))),
            ),
            uid = "allday",
            now = now,
            systemZone = utc,
        )
        store.insertTodo("allday", allDayIcs)

        val planned = readTodoPlan(store.todos, store.todoEditor, store.calendars, store.fired::isFired, now, utc)
        assertEquals(setOf("td-dur", "td-allday"), planned.map { it.todoId }.toSet())
        assertTrue(planned.all { it.triggerAt == now })

        // 与事件链头合并：仅剩待办（隐藏事件通道后）仍保留刷新链头而不是 cancelHead
        store.calendars.updateChannelFlags("cal", eventsEnabled = false, todosEnabled = true)
        val emptyEventRead = readReminderCandidates(store.series, now, utc)
        val scheduled = mutableListOf<Pair<Instant, UnifiedAlarmAppointment?>>()
        val next = planned.first()
        rescheduleUnifiedChainHead(
            now = now,
            read = emptyEventRead,
            next = UnifiedAlarmAppointment(next.identity, next.triggerAt) to next.triggerAt,
            hasTodoCandidates = true,
            retryDelivery = false,
            failed = null,
            scheduleHead = { at, appt -> scheduled += at to appt },
            cancelHead = { error("存在待办提醒时不得取消链头") },
        )
        assertEquals(1, scheduled.size)
        assertEquals(now, scheduled.single().first)
        assertEquals(next.firedKey, scheduled.single().second?.firedKey)

        scheduled.clear()
        rescheduleUnifiedChainHead(
            now, emptyEventRead, next = null, hasTodoCandidates = false, readFailed = true,
            retryDelivery = false, failed = null,
            scheduleHead = { at, appt -> scheduled += at to appt },
            cancelHead = { error("待办读取失败不得取消链头") },
        )
        assertEquals(now.plusSeconds(60), scheduled.single().first)
        assertEquals(null, scheduled.single().second)
        scheduled.clear()
        rescheduleUnifiedChainHead(
            now, emptyEventRead, UnifiedAlarmAppointment(next.identity, next.triggerAt) to next.triggerAt,
            hasTodoCandidates = true, readFailed = true, retryDelivery = false, failed = null,
            scheduleHead = { at, appt -> scheduled += at to appt }, cancelHead = { error("不能取消更早的提醒") },
        )
        assertEquals(now, scheduled.single().first)

        // 检查旧事件路径在未安装待办时依旧返回 false/安全退出
        assertFalse(ReminderPlanner.planTodos(now, emptyList(), { true }, { false }, emitSnoozes = true).isNotEmpty())
    }

    @Test
    fun `远端缺失的冻结集合不再计划也不投递待办提醒`() = TestStore().use { store ->
        val ics = store.todoEditor.create(
            VTodoDraft(
                summary = "冻结清单任务",
                due = VTodoTime.InstantTime(Instant.parse("2026-12-20T09:15:00Z")),
                reminders = listOf(VTodoReminder.BeforeDue(15)),
            ),
            uid = "frozen-todo",
            now = now,
            systemZone = utc,
        )
        store.insertTodo("frozen-todo", ics)
        val planned = readTodoPlan(store.todos, store.todoEditor, store.calendars, store.fired::isFired, now, utc).single()
        val appt = UnifiedAlarmAppointment(planned.identity, planned.triggerAt)
        store.calendars.markRemoteMissing("cal", true)

        assertTrue(readTodoPlan(store.todos, store.todoEditor, store.calendars, store.fired::isFired, now, utc).isEmpty())
        val out = RecordedOutput()
        val delivery = store.delivery(out)
        assertEquals(DeliveryResult.DONE, delivery.handle(ReminderRequest.Todo(ReminderAction.FIRE, appt), now, utc))
        assertTrue(out.postedTodos.isEmpty())
        assertFalse(store.fired.isFired(appt.firedKey))
    }

    @Test
    fun `关闭待办兼容仅选中该集合的待办延后 保留日程与其它集合`() {
        val todoKey = AlarmIdCodec.encodeIdentity(AlarmIdentity.TodoAlarm("td-1", "slot", "alarm"))
        val otherTodoKey = AlarmIdCodec.encodeIdentity(AlarmIdentity.TodoAlarm("td-2", "slot", "alarm"))
        val eventKey = AlarmIdCodec.encodeIdentity(
            AlarmIdentity.EventAlarm(AlarmId(OccurrenceId.Single(SeriesKey("cal", "ev")), 0, AlarmSpec.Relative(Duration.ZERO))),
        )
        val rows = listOf(
            Snooze("cal", todoKey, 10L, 20L),
            Snooze("cal", eventKey, 10L, 20L),
            Snooze("other", otherTodoKey, 10L, 20L),
            Snooze("other", todoKey, 10L, 20L),
        )
        assertEquals(listOf(todoKey), filterTodoSnoozes("cal", rows).map { it.alarmKey })
        assertTrue(filterTodoSnoozes("cal", emptyList()).isEmpty())
    }

    private fun eventDisplayAlarm(trigger: String): String =
        "BEGIN:VALARM\r\nACTION:DISPLAY\r\nDESCRIPTION:提醒\r\nTRIGGER:$trigger\r\nEND:VALARM"

    private fun todoDisplayAlarm(trigger: String): String =
        "BEGIN:VALARM\r\nACTION:DISPLAY\r\nDESCRIPTION:提醒\r\nTRIGGER;RELATED=END:$trigger\r\nEND:VALARM"

    private class MemoryDb : SqlDatabase, SqlTx {
        private val connection = DriverManager.getConnection("jdbc:sqlite::memory:")
        private var affected = 0L

        init { exec("PRAGMA foreign_keys=ON") }
        override fun userVersion() = query("PRAGMA user_version") { it.long(0).toInt() }.single()
        override fun close() = connection.close()
        override fun changes() = affected

        override fun <T> transaction(block: (SqlTx) -> T): T {
            check(connection.autoCommit)
            connection.autoCommit = false
            try {
                return block(this).also { connection.commit() }
            } catch (e: Throwable) {
                connection.rollback()
                throw e
            } finally {
                connection.autoCommit = true
            }
        }

        override fun exec(sql: String, vararg args: Any?) {
            connection.prepareStatement(sql).use { stmt ->
                for ((index, arg) in args.withIndex()) {
                    stmt.setObject(index + 1, if (arg is Boolean) if (arg) 1 else 0 else arg)
                }
                stmt.execute()
                affected = stmt.updateCount.toLong().coerceAtLeast(0L)
            }
        }

        override fun execInsert(sql: String, vararg args: Any?): Long {
            exec(sql, *args)
            return query("SELECT last_insert_rowid()") { it.long(0) }.single()
        }

        override fun <T> query(sql: String, vararg args: Any?, map: (SqlRow) -> T): List<T> =
            connection.prepareStatement(sql).use { stmt ->
                for ((index, arg) in args.withIndex()) {
                    stmt.setObject(index + 1, if (arg is Boolean) if (arg) 1 else 0 else arg)
                }
                stmt.executeQuery().use { result ->
                    buildList { while (result.next()) add(map(Row(result))) }
                }
            }

        private class Row(private val result: ResultSet) : SqlRow {
            override fun long(i: Int) = result.getLong(i + 1)
            override fun string(i: Int): String = result.getString(i + 1)
            override fun isNull(i: Int) = result.getObject(i + 1) == null
            override fun double(i: Int) = result.getDouble(i + 1)
        }
    }
}

private fun cn.vectory.calwidget.core.ical.VTodoIndex.toFields() = TodoFields(
    summary = summary,
    description = description,
    status = status ?: "NEEDS-ACTION",
    percentComplete = percentComplete,
    priority = priority ?: 0,
    dtstartIsAllDay = false,
    dtstartEpochMs = startEpochMs,
    dtstartDate = null,
    durationSpec = duration,
    dueIsAllDay = dueIsAllDay,
    dueEpochMs = effectiveDueEpochMs.takeIf { hasDue },
    dueDate = dueDate,
    effectiveDueEpochMs = effectiveDueEpochMs,
    timezoneId = timezoneId,
    isFloating = isFloating,
    completedAtMs = completedAtEpochMs,
    parentUid = parentUid,
    rrule = rrule,
    reminderMinutes = reminderMinutes,
)
