package cn.vectory.calwidget.core.storage

import cn.vectory.calwidget.core.model.Account.Companion.SINGLE_ACCOUNT_ID
import cn.vectory.calwidget.core.model.EventTiming
import cn.vectory.calwidget.core.model.RecurrencePreset
import cn.vectory.calwidget.core.model.ReminderSpec
import cn.vectory.calwidget.core.model.RruleEdit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.LocalTime

class RepositoriesTest {

    // ------------------------------------------------------------------------------------ Account

    @Test
    fun accountUpsertKeepsCreatedAtAndDelete() {
        val t = TestDb()
        val first = t.accounts.get()!!
        assertEquals(SINGLE_ACCOUNT_ID, first.id)
        assertEquals(t.now, first.createdAtMs)
        assertEquals(t.now, first.updatedAtMs)
        t.tick(5000)
        val updated = t.accounts.upsert(first.copy(displayName = "Marble", principalUrl = "/p/", homeSetUrl = "/h/"))
        assertEquals(first.createdAtMs, updated.createdAtMs)
        assertEquals(t.now, updated.updatedAtMs)
        assertEquals("Marble", updated.displayName)
        assertEquals("/p/", updated.principalUrl)
        assertEquals(1, t.strings("SELECT id FROM accounts").size)
        try {
            t.accounts.upsert(first.copy(id = "second"))
            fail("expected IllegalArgumentException")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("单账户"))
        }
        t.accounts.delete()
        assertNull(t.accounts.get())
    }

    // ----------------------------------------------------------------------------------- Calendar

    @Test
    fun calendarListOrderLookupAndRemoteMetaKeepsLocalFlags() {
        val t = TestDb()
        t.tick(1000)
        val withFlags = t.calendars.updateLocalFlags(CAL_A, isVisible = false, isLocalReadonly = true, localColor = "#FF0000")!!
        assertEquals("#FF0000", withFlags.localColor)
        assertFalse(withFlags.isVisible)
        assertTrue(withFlags.isReadonly)
        assertEquals(t.now, withFlags.updatedAtMs)
        // 远端元数据更新不碰本地覆盖项
        t.tick(1000)
        val meta = t.calendars.updateRemoteMeta(CAL_A, "工作", "#00FF00", remoteReadonly = false, supportsSyncToken = true, ctag = "c1", syncToken = "s1")!!
        assertEquals("工作", meta.displayName)
        assertEquals("#00FF00", meta.remoteColor)
        assertEquals("#FF0000", meta.localColor)
        assertFalse(meta.isVisible)
        assertTrue(meta.isLocalReadonly)
        assertEquals("c1", meta.ctag)
        assertEquals("s1", meta.syncToken)
        assertTrue(meta.supportsSyncToken)
        assertEquals(t.now, meta.updatedAtMs)
        t.calendars.clearSyncToken(CAL_A)
        assertNull(t.calendars.get(CAL_A)!!.syncToken)
        assertEquals("c1", t.calendars.get(CAL_A)!!.ctag)
        // localColor = null ⇒ 恢复远端颜色
        val restored = t.calendars.updateLocalFlags(CAL_A, true, false, null)!!
        assertNull(restored.localColor)
        assertEquals("#00FF00", restored.effectiveColor)
        assertNull(t.calendars.updateLocalFlags("NOPE", true, false, null))
        // 查找
        assertEquals(CAL_A, t.calendars.getByRemoteUrl(URL_A)!!.id)
        assertNull(t.calendars.getByRemoteUrl("https://dav.example.com/cal/a")) // 规范化 URL 必须精确匹配
        assertEquals(listOf(CAL_A, CAL_B, CAL_R), t.calendars.list().map { it.id })
        t.calendars.upsert(calendar(CAL_B, URL_B).copy(displayName = "生活", sortOrder = -1))
        assertEquals(listOf(CAL_B, CAL_A, CAL_R), t.calendars.list().map { it.id })
        assertEquals("生活", t.calendars.get(CAL_B)!!.displayName)
    }

    @Test
    fun clearSyncCursorsPreservesCalendarOverridesEventsAndOutbox() {
        val t = TestDb()
        val draft = timed("修改", instant("2026-01-05T02:00:00Z"))
        val moved = t.remoteEvent(uid = "move")
        t.events.move(moved.id, CAL_B)
        t.events.acknowledgeMoveStep1(moved.id, "target-etag", "/cal/b/moved.ics")
        t.outbox.recordFailure(moved.id, "远端服务暂时不可用", 2, t.now + 60_000)
        val deleted = t.remoteEvent(uid = "deleted")
        t.events.delete(deleted.id)
        val conflict = t.remoteEvent(uid = "conflict")
        t.events.update(conflict.id, draft)
        t.events.markDeletedRemote(CAL_A, conflict.remoteHref!!, conflict.uid)
        t.calendars.updateLocalFlags(CAL_R, isVisible = false, isLocalReadonly = true, localColor = "#112233")
        val before = t.calendars.list().map {
            t.calendars.upsert(it.copy(ctag = "ctag-${it.id}", syncToken = "token-${it.id}"))
        }
        val events = before.associate { it.id to t.events.listByCalendar(it.id, includeDeleted = true) }
        val outbox = t.outbox.listAll()
        assertTrue(events.getValue(CAL_A).any { it.conflictRemoteDeleted })
        assertTrue(events.getValue(CAL_A).any { it.deletedAtMs != null })
        assertTrue(outbox.any { it.oldCalendarId == CAL_A && it.targetHref == null })

        t.calendars.clearSyncCursors("other")
        assertEquals(before, t.calendars.list())
        t.tick(1000)
        t.calendars.clearSyncCursors(SINGLE_ACCOUNT_ID)

        assertEquals(before.map { it.copy(ctag = null, syncToken = null) }, t.calendars.list())
        events.forEach { (id, rows) -> assertEquals(rows, t.events.listByCalendar(id, includeDeleted = true)) }
        assertEquals(outbox, t.outbox.listAll())
    }

    @Test
    fun calendarUpsertRejectsMissingAccountAndRemovesCascade() {
        val t = TestDb()
        try {
            t.tx { it.exec("INSERT INTO calendars (id, account_id, remote_url, display_name, updated_at_ms) VALUES ('x', 'ghost', 'u', 'n', 0)") }
            fail("expected SQLiteException")
        } catch (e: java.sql.SQLException) {
            assertTrue(e.message!!.contains("foreign key", ignoreCase = true))
        }
        val e = t.events.create(CAL_B, timed("x", instant("2026-01-05T02:00:00Z")))
        t.calendars.delete(CAL_B)
        assertNull(t.calendars.get(CAL_B))
        assertNull(t.events.get(e.id))
        assertTrue(t.outbox.listAll().isEmpty())
    }

    // ---------------------------------------------------------------------------- FiredReminder

    @Test
    fun firedRemindersMarkQueryAndPurge() {
        val t = TestDb()
        assertFalse(t.fired.isFired("k1"))
        t.fired.markFired("k1", firedAtMs = 1000L)
        t.tick(10_000)
        t.fired.markFired("k2") // 默认 clock()
        assertTrue(t.fired.isFired("k1"))
        assertTrue(t.fired.isFired("k2"))
        assertEquals(listOf("1000", (t.now).toString()), t.strings("SELECT fired_at_ms FROM fired_reminders ORDER BY reminder_key"))
        t.fired.markFired("k1", firedAtMs = 2000L)
        t.fired.markFired("k3", firedAtMs = 1400L)
        assertEquals("2000", t.strings("SELECT fired_at_ms FROM fired_reminders WHERE reminder_key = 'k1'").single())
        t.fired.purgeBefore(1500L)
        assertEquals(listOf("k1", "k2"), t.strings("SELECT reminder_key FROM fired_reminders ORDER BY reminder_key"))
        t.fired.purgeBefore(t.now + 1)
        assertTrue(t.strings("SELECT reminder_key FROM fired_reminders").isEmpty())
    }

    // --------------------------------------------------------------------------------- draftOf

    @Test
    fun draftOfTimedEventKeepsTimingTextAndBeforeStartReminders() {
        val t = TestDb()
        val created = t.events.create(
            CAL_A, timed("周会", instant("2026-01-05T02:00:00Z"), hours = 2, reminders = listOf(ReminderSpec.BeforeStart(15), ReminderSpec.BeforeStart(90)), description = "d", location = "l"),
        )
        val draft = draftOf(created, t.ics, ZONE)
        assertEquals("周会", draft.summary)
        assertEquals("d", draft.description)
        assertEquals("l", draft.location)
        assertEquals(EventTiming.Timed(instant("2026-01-05T02:00:00Z"), instant("2026-01-05T04:00:00Z")), draft.timing)
        assertEquals(listOf(ReminderSpec.BeforeStart(15), ReminderSpec.BeforeStart(90)), draft.reminders) // 按分钟升序
        assertEquals(RruleEdit.None, draft.recurrence)
        assertTrue(draft.timing.isValid)
    }

    @Test
    fun draftOfAllDayEventMapsRemindersRelativeToStartDay() {
        val t = TestDb()
        val created = t.events.create(
            CAL_A, allDay("全天", LocalDate.of(2026, 1, 6), days = 2, reminders = listOf(ReminderSpec.AllDayAt(0, LocalTime.of(9, 0)), ReminderSpec.AllDayAt(-1, LocalTime.of(8, 0)))),
        )
        val draft = draftOf(created, t.ics, ZONE)
        assertEquals(EventTiming.AllDay(LocalDate.of(2026, 1, 6), LocalDate.of(2026, 1, 8)), draft.timing)
        assertEquals(listOf(ReminderSpec.AllDayAt(-1, LocalTime.of(8, 0)), ReminderSpec.AllDayAt(0, LocalTime.of(9, 0))), draft.reminders)
        assertEquals(RruleEdit.None, draft.recurrence)
    }

    @Test
    fun draftOfRecurringMasterKeepsOriginalAndIgnoresUnmappableAlarms() {
        val t = TestDb()
        val created = t.events.create(
            CAL_A, timed("每周", instant("2026-01-05T02:00:00Z"), recurrence = RruleEdit.Preset(RecurrencePreset(RecurrencePreset.Freq.WEEKLY, byDay = listOf(DayOfWeek.MONDAY))), reminders = listOf(ReminderSpec.BeforeStart(10))),
        )
        // 注入：DTEND 相对提醒、绝对提醒、DTSTART 之后的提醒（均不进入草稿，但保留在 ical 中）
        val injected = created.icalendarData.replace(
            "END:VEVENT",
            "BEGIN:VALARM\r\nACTION:DISPLAY\r\nTRIGGER;RELATED=END:PT5M\r\nEND:VALARM\r\n" +
                "BEGIN:VALARM\r\nACTION:DISPLAY\r\nTRIGGER;VALUE=DATE-TIME:20260104T000000Z\r\nEND:VALARM\r\n" +
                "BEGIN:VALARM\r\nACTION:DISPLAY\r\nTRIGGER:PT30M\r\nEND:VALARM\r\n" +
                "END:VEVENT",
        )
        t.tx { it.exec("UPDATE events SET icalendar_data = ? WHERE id = ?", injected, created.id) }
        val event = t.events.get(created.id)!!
        assertEquals(4, t.ics.parse(injected).mainEvent(created.uid)!!.alarms.size)
        val draft = draftOf(event, t.ics, ZONE)
        assertEquals(RruleEdit.KeepOriginal, draft.recurrence)
        assertEquals(listOf(ReminderSpec.BeforeStart(10)), draft.reminders)
        // 移动重复主事件：RRULE 原文保留；无法映射的 DISPLAY 提醒不进入草稿（重写后丢失，见 draftOf 文档）
        val moved = t.events.move(event.id, CAL_B)
        assertTrue(moved.icalendarData.contains("RRULE:FREQ=WEEKLY"))
        assertEquals(1, moved.icalendarData.split("BEGIN:VALARM").size - 1)
        assertTrue(moved.icalendarData.contains("TRIGGER:PT-10M"))
    }
}
