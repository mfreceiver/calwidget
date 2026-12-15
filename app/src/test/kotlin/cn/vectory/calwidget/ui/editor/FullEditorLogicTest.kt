package cn.vectory.calwidget.ui.editor

import cn.vectory.calwidget.core.ical.AlarmTrigger
import cn.vectory.calwidget.core.ical.DefaultIcsEditor
import cn.vectory.calwidget.core.ical.ParsedValarm
import cn.vectory.calwidget.core.model.Event
import cn.vectory.calwidget.core.model.RecurrencePreset
import cn.vectory.calwidget.core.model.ReminderSpec
import cn.vectory.calwidget.core.model.RruleEdit
import cn.vectory.calwidget.core.model.SyncStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Duration
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId

class FullEditorLogicTest {
    private val startDate = LocalDate.of(2026, 11, 28)

    @Test
    fun `全天相对提醒准确回显当天0900与前一天2100`() {
        val sameDayNine = ParsedValarm("DISPLAY", AlarmTrigger.Relative(Duration.ofHours(9), relatedStart = true), null)
        val prevDayNinePm = ParsedValarm("DISPLAY", AlarmTrigger.Relative(Duration.ofHours(-3), relatedStart = true), null)
        val prevDayMidnight = ParsedValarm("DISPLAY", AlarmTrigger.Relative(Duration.ofDays(-1), relatedStart = true), null)
        val relatedEnd = ParsedValarm("DISPLAY", AlarmTrigger.Relative(Duration.ofHours(-3), relatedStart = false), null)

        assertEquals(ReminderSpec.AllDayAt(0, LocalTime.of(9, 0)), sameDayNine.toAllDayReminder(startDate))
        assertEquals(ReminderSpec.AllDayAt(-1, LocalTime.of(21, 0)), prevDayNinePm.toAllDayReminder(startDate))
        assertEquals(ReminderSpec.AllDayAt(-1, LocalTime.MIDNIGHT), prevDayMidnight.toAllDayReminder(startDate))
        assertNull(relatedEnd.toAllDayReminder(startDate))
    }

    @Test
    fun `全天绝对提醒按起始日计算天数偏移`() {
        val zone = ZoneId.systemDefault()
        val triggerInstant = startDate.minusDays(1).atTime(21, 0).atZone(zone).toInstant()
        val alarm = ParsedValarm("DISPLAY", AlarmTrigger.Absolute(triggerInstant, zone), null)

        assertEquals(ReminderSpec.AllDayAt(-1, LocalTime.of(21, 0)), alarm.toAllDayReminder(startDate))
    }

    @Test
    fun `重复次数与自定义提醒文本校验独立且不阻止全天模式保存`() {
        val base = FullEditorUiState(
            loading = false,
            title = "周会",
            calendarId = "work",
            startDate = startDate,
            endDate = startDate,
            preset = RecurrencePreset(RecurrencePreset.Freq.DAILY),
            end = RecurrenceEnd.COUNT,
            countText = "",
        )
        assertFalse(base.countValid)
        assertFalse(base.canSave)

        val validCount = base.copy(countText = "12", count = 12)
        assertTrue(validCount.countValid)
        assertTrue(validCount.canSave)

        val invalidCustomTimed = validCount.copy(customReminderSelected = true, customMinutesText = "")
        assertFalse(invalidCustomTimed.customReminderValid)
        assertFalse(invalidCustomTimed.canSave)

        val allDayIgnoresTimedCustom = invalidCustomTimed.copy(allDay = true)
        assertTrue(allDayIgnoresTimedCustom.customReminderValid)
        assertTrue(allDayIgnoresTimedCustom.canSave)
    }

    @Test
    fun `保留原提醒意图随状态携带且只在显式改动提醒或切换全天时清除`() {
        // 新建 / 缺省：不保留
        val fresh = FullEditorUiState(loading = false, title = "新事件", calendarId = "work")
        assertFalse(fresh.preserveOriginalReminders)
        assertEquals(0, fresh.originalAlarmCount)
        assertFalse(fresh.keepsOriginalReminders)

        // 读取双提醒日程后的状态：多条提醒无法用单个选项回显 → 摘要显示「保留原提醒（2 个）」；意图本身不影响可保存性
        val loaded = fresh.copy(eventId = "e1", preserveOriginalReminders = true, originalAlarmCount = 2, reminderMinutes = 15)
        assertTrue(loaded.keepsOriginalReminders)
        assertTrue(loaded.canSave)

        // 只改标题 / 时间 / 地点 / 备注日历 / 重复规则：字段随 copy 携带，意图与摘要不变；
        // 旋转恢复只依赖这两个持久化字段，不依赖任何瞬时状态
        val edited = loaded.copy(
            title = "改标题", calendarId = "home", location = "会议室", description = "备注",
            preset = RecurrencePreset(RecurrencePreset.Freq.DAILY), keepOriginalRrule = false,
            startDate = startDate.plusDays(1), endDate = startDate.plusDays(1),
        )
        assertTrue(edited.preserveOriginalReminders)
        assertEquals(2, edited.originalAlarmCount)
        assertTrue(edited.keepsOriginalReminders)
        val restored = edited.copy()
        assertTrue(restored.keepsOriginalReminders)

        // 切换全天：语义确实改变才清除；重复设置同值不清除
        val toAllDay = edited.withAllDay(true)
        assertTrue(toAllDay.allDay)
        assertFalse(toAllDay.preserveOriginalReminders)
        assertEquals(edited, edited.withAllDay(false))
        assertTrue(edited.withAllDay(false).preserveOriginalReminders)

        // 全天：无法回显（allDayReminder == null）而原事件确有提醒 → 保留；单条能回显为具体选项 → 显示选项文案
        val allDay = fresh.copy(allDay = true, preserveOriginalReminders = true, originalAlarmCount = 1, reminderMinutes = null)
        assertTrue(allDay.keepsOriginalReminders)
        assertFalse(allDay.copy(allDayReminder = ReminderSpec.AllDayAt(0, LocalTime.of(9, 0))).keepsOriginalReminders)
        assertFalse(allDay.copy(originalAlarmCount = 0).keepsOriginalReminders)
        // 定时：单条能回显 → 选项文案（保存时仍保留原 VALARM）；多条或无法回显 → 保留
        assertFalse(loaded.copy(originalAlarmCount = 1).keepsOriginalReminders)
        assertTrue(loaded.copy(originalAlarmCount = 1, reminderMinutes = null).keepsOriginalReminders)
        assertFalse(loaded.copy(preserveOriginalReminders = false).keepsOriginalReminders)

        // 显式改动提醒（具体项 / 不提醒 / 自定义）：不再保留；条数仅用于展示，保持不变
        val chosen = loaded.explicitReminderChoice { it.copy(reminderMinutes = 30) }
        assertFalse(chosen.preserveOriginalReminders)
        assertEquals(30, chosen.reminderMinutes)
        assertEquals(2, chosen.originalAlarmCount)
        assertFalse(chosen.keepsOriginalReminders)
        val none = loaded.explicitReminderChoice { it.copy(reminderMinutes = null, customReminderSelected = false) }
        assertFalse(none.preserveOriginalReminders)
        assertNull(none.reminderMinutes)
        assertFalse(none.keepsOriginalReminders)
        assertTrue(none.canSave)
    }

    @Test
    fun `负自定义分钟数校验失败且零与正数有效`() {
        val base = FullEditorUiState(
            loading = false, title = "周会", calendarId = "work", startDate = startDate, endDate = startDate,
            preset = RecurrencePreset(RecurrencePreset.Freq.DAILY), customReminderSelected = true, customMinutes = 90, customMinutesText = "-5",
        )
        assertFalse(base.customReminderValid)
        assertFalse(base.canSave)
        assertFalse(base.copy(customMinutesText = "-90").customReminderValid)
        assertTrue(base.copy(customMinutesText = "0").customReminderValid)
        assertTrue(base.copy(customMinutesText = "45", customMinutes = 45).canSave)
        // 全天模式的定时自定义控件不参与校验
        assertTrue(base.copy(allDay = true).customReminderValid)
    }

    // ------------------------------------------------------- 真实生产逻辑：initialEditorState / editorDraftOf / inheritPreserveIntent

    private fun alarmIcs(triggerLine: String, vararg moreTriggers: String): String = buildString {
        append("BEGIN:VCALENDAR\r\nVERSION:2.0\r\nPRODID:-//Test//EN\r\nBEGIN:VEVENT\r\nUID:u1\r\nDTSTAMP:20260101T000000Z\r\n")
        append("DTSTART:20260106T090000Z\r\nDTEND:20260106T100000Z\r\nSUMMARY:原标题\r\n")
        for (trigger in listOf(triggerLine) + moreTriggers) {
            append("BEGIN:VALARM\r\nACTION:DISPLAY\r\nDESCRIPTION:提醒\r\n").append(trigger).append("\r\nEND:VALARM\r\n")
        }
        append("END:VEVENT\r\nEND:VCALENDAR\r\n")
    }

    private fun eventOf(ics: String, zone: ZoneId): Event {
        val idx = DefaultIcsEditor().index(ics, "u1", zone)
        return Event(
            id = "e1", calendarId = "work", uid = "u1", remoteHref = "https://dav.example.com/cal/work/u1.ics", etag = "\"1\"",
            icalendarData = ics, summary = idx.summary, description = idx.description, location = idx.location, isAllDay = idx.isAllDay,
            startEpochMs = idx.startEpochMs, endEpochMs = idx.endEpochMs, allDayStartDate = idx.allDayStartDate, allDayEndDateExcl = idx.allDayEndDateExcl,
            timezoneId = idx.timezoneId, isFloating = idx.isFloating, rrule = idx.rrule, recurrenceId = idx.recurrenceId,
            reminderMinutes = idx.reminderMinutes, syncStatus = SyncStatus.CLEAN, conflictRemoteIcs = null, conflictRemoteEtag = null,
            conflictRemoteDeleted = false, lastError = null, deletedAtMs = null, createdAtMs = 0L, updatedAtMs = 0L,
        )
    }

    @Test
    fun `绝对提醒与开始后触发的提醒不折算成负分钟而是保留原提醒`() {
        val zone = ZoneId.of("UTC")
        val editor = DefaultIcsEditor()
        val absolute = eventOf(alarmIcs("TRIGGER;VALUE=DATE-TIME:20260106T100000Z"), zone)
        assertEquals(-60, editor.index(absolute.icalendarData, "u1", zone).reminderMinutes) // 索引口径：开始后 60 分钟 → -60

        val s = initialEditorState(absolute, editor, zone)
        assertEquals("原标题", s.title)
        assertTrue(s.preserveOriginalReminders)
        assertEquals(1, s.originalAlarmCount)
        assertNull(s.reminderMinutes)
        assertFalse(s.customReminderSelected)
        assertTrue(s.keepsOriginalReminders) // 摘要显示「保留原提醒（1 个）」而不是谎称「提前 15 分钟」
        assertTrue(s.canSave)
        // 仅改标题：不再经过 ReminderSpec.BeforeStart(-60)（会抛 IllegalArgumentException）；提醒列表为空并保留原 VALARM
        val draft = editorDraftOf(s.copy(title = "只改标题"), RruleEdit.None)
        assertNotNull(draft)
        assertEquals("只改标题", draft!!.summary)
        assertTrue(draft.reminders.isEmpty())
        assertTrue(draft.preserveOriginalAlarms)
        // 显式放弃保留后才按控件构造提醒（未选具体项 / 自定义 → 不提醒）
        val explicit = editorDraftOf(s.copy(preserveOriginalReminders = false), RruleEdit.None)!!
        assertTrue(explicit.reminders.isEmpty())
        assertFalse(explicit.preserveOriginalAlarms)
        val chosen = editorDraftOf(s.copy(preserveOriginalReminders = false, reminderMinutes = 30), RruleEdit.None)!!
        assertEquals(listOf(ReminderSpec.BeforeStart(30)), chosen.reminders)
        assertEquals(listOf(ReminderSpec.BeforeStart(45)), editorDraftOf(s.copy(preserveOriginalReminders = false, reminderMinutes = 45, customReminderSelected = true, customMinutes = 45, customMinutesText = "45"), RruleEdit.None)!!.reminders)
    }

    @Test
    fun `定时提醒只有单条相对开始的整分钟值才折算为选项`() {
        val zone = ZoneId.of("UTC")
        val editor = DefaultIcsEditor()
        fun state(trigger: String, vararg more: String): FullEditorUiState = initialEditorState(eventOf(alarmIcs(trigger, *more), zone), editor, zone)

        val quarter = state("TRIGGER:-PT15M")
        assertEquals(15, quarter.reminderMinutes)
        assertEquals(1, quarter.originalAlarmCount)
        assertTrue(quarter.preserveOriginalReminders) // 回显为选项文案；保存时仍逐字节保留原 VALARM
        assertFalse(quarter.keepsOriginalReminders)
        val seven = state("TRIGGER:-PT7M")
        assertTrue(seven.customReminderSelected)
        assertEquals("7", seven.customMinutesText)
        assertEquals(7, seven.reminderMinutes)
        assertEquals(0, state("TRIGGER:PT0S").reminderMinutes)
        for (unmappable in listOf("TRIGGER;RELATED=END:-PT15M", "TRIGGER:PT15M", "TRIGGER:-PT90S", "TRIGGER;VALUE=DATE-TIME:20260106T084500Z")) {
            val s = state(unmappable)
            assertNull(unmappable, s.reminderMinutes)
            assertFalse(unmappable, s.customReminderSelected)
            assertEquals(unmappable, 1, s.originalAlarmCount)
            assertTrue(unmappable, s.keepsOriginalReminders)
            assertTrue(unmappable, s.canSave)
        }
        val two = state("TRIGGER:-PT15M", "TRIGGER:-PT30M")
        assertEquals(2, two.originalAlarmCount)
        assertNull(two.reminderMinutes)
        assertTrue(two.keepsOriginalReminders)
    }

    @Test
    fun `全天提醒只有单条相对开始值才折算为预设`() {
        val zone = ZoneId.of("UTC")
        val editor = DefaultIcsEditor()
        fun allDayState(trigger: String, vararg more: String): FullEditorUiState {
            val ics = alarmIcs(trigger, *more)
                .replace("DTSTART:20260106T090000Z", "DTSTART;VALUE=DATE:20260106")
                .replace("DTEND:20260106T100000Z", "DTEND;VALUE=DATE:20260107")
            return initialEditorState(eventOf(ics, zone), editor, zone)
        }

        val nine = allDayState("TRIGGER:PT9H")
        assertTrue(nine.allDay)
        assertEquals(ReminderSpec.AllDayAt(0, LocalTime.of(9, 0)), nine.allDayReminder)
        assertFalse(nine.keepsOriginalReminders)
        assertTrue(nine.preserveOriginalReminders)
        for (unmappable in listOf("TRIGGER;VALUE=DATE-TIME:20260106T010000Z", "TRIGGER;RELATED=END:-PT3H", "TRIGGER:-PT30S")) {
            val s = allDayState(unmappable)
            assertNull(unmappable, s.allDayReminder)
            assertEquals(unmappable, 1, s.originalAlarmCount)
            assertTrue(unmappable, s.keepsOriginalReminders)
        }
        // 含余秒的提醒不能截断成整分钟预设（-PT30S 不是「当天 00:00」）：置空后显示「保留原提醒（1 个）」
        val halfMinute = allDayState("TRIGGER:-PT30S")
        assertNull(halfMinute.allDayReminder)
        assertTrue(halfMinute.keepsOriginalReminders)
        assertEquals(ReminderSpec.AllDayAt(0, LocalTime.MIDNIGHT), allDayState("TRIGGER:PT0S").allDayReminder)
        assertEquals(ReminderSpec.AllDayAt(-1, LocalTime.of(9, 0)), allDayState("TRIGGER:-PT15H").allDayReminder)
        val two = allDayState("TRIGGER:PT9H", "TRIGGER:PT12H")
        assertEquals(2, two.originalAlarmCount)
        assertNull(two.allDayReminder)
        assertTrue(two.keepsOriginalReminders)
    }

    @Test
    fun `旧版表单状态仅在提醒控件相对初始值改动时才放弃保留原提醒`() {
        val base = FullEditorUiState(
            loading = false, title = "双提醒", calendarId = "work", startDate = startDate, endDate = startDate,
            preserveOriginalReminders = true, originalAlarmCount = 2, reminderMinutes = null, customReminderSelected = false,
        )
        // 全部未动 → 原样继承
        assertEquals(base, base.inheritPreserveIntent(allDay = false, reminderMinutes = null, customReminderSelected = false, customMinutes = base.customMinutes, allDayReminder = null))
        assertTrue(checkNotNull(base.inheritPreserveIntent(false, null, false, base.customMinutes, null)).keepsOriginalReminders)
        // 切换全天 / 选了具体提醒 / 全天提醒改变 → 放弃保留（返回 null：由调用方采纳表单值）
        assertNull(base.inheritPreserveIntent(allDay = true, reminderMinutes = null, customReminderSelected = false, customMinutes = base.customMinutes, allDayReminder = null))
        assertNull(base.inheritPreserveIntent(false, 30, false, base.customMinutes, null))
        val allDayBase = base.copy(allDay = true)
        assertNotNull(allDayBase.inheritPreserveIntent(true, null, false, allDayBase.customMinutes, null))
        assertNull(allDayBase.inheritPreserveIntent(true, null, false, allDayBase.customMinutes, ReminderSpec.AllDayAt(0, LocalTime.of(9, 0))))
        // 自定义已选中：分钟数未变 → 继承；分钟数变化 → 放弃
        val custom = base.copy(customReminderSelected = true, customMinutes = 90, customMinutesText = "90")
        assertNotNull(custom.inheritPreserveIntent(false, null, true, 90, null))
        assertNull(custom.inheritPreserveIntent(false, null, true, 45, null))
        // 本来就不保留（如新建）：不因恢复而变成保留
        val fresh = base.copy(preserveOriginalReminders = false, originalAlarmCount = 0)
        assertEquals(fresh, fresh.inheritPreserveIntent(false, null, false, fresh.customMinutes, null))
    }

    // ------------------------------------------------------- 真实旧版表单：legacyEditorReminderBaseline + 旧版写出的回显字段

    @Test
    fun `旧版表单的提醒回显值与旧版基准一致时视为未改动并回到规范回显`() {
        val zone = ZoneId.of("UTC")
        val editor = DefaultIcsEditor()
        fun allDayIcs(vararg triggers: String) = alarmIcs(triggers[0], *triggers.drop(1).toTypedArray())
            .replace("DTSTART:20260106T090000Z", "DTSTART;VALUE=DATE:20260106")
            .replace("DTEND:20260106T100000Z", "DTEND;VALUE=DATE:20260107")

        // 双 -PT15M：旧版写 reminderMinutes = 15（自定义未选中，仍写默认 90）；新版多条置空
        val two = eventOf(alarmIcs("TRIGGER:-PT15M", "TRIGGER:-PT15M"), zone)
        val initial = initialEditorState(two, editor, zone)
        val legacy = legacyEditorReminderBaseline(two, editor, zone)
        assertEquals(LegacyEditorReminderBaseline(allDay = false, reminderMinutes = 15, customReminderSelected = false, customMinutes = 90, allDayReminder = null), legacy)
        assertNull(initial.reminderMinutes)
        assertEquals(2, initial.originalAlarmCount)
        // 与新版初始值（null）不一致、但与旧版基准一致 ⇒ 用户没有改过提醒：原样继承，回显字段不被旧版的 15 污染
        assertEquals(initial, initial.inheritPreserveIntent(false, 15, false, 90, null, legacy))
        assertNull(initial.inheritPreserveIntent(false, 15, false, 90, null)) // 没有旧版基准：仍只按新版初始值判定
        assertNull(initial.inheritPreserveIntent(false, 30, false, 90, null, legacy)) // 真正改成 30 → 显式选择
        assertNull(initial.inheritPreserveIntent(true, null, false, 90, null, legacy)) // 切换全天 → 显式选择

        // 全天双提醒：旧版写首条提醒折算的全天预设（PT9H → 当天 09:00）；新版多条置空
        val allDay = eventOf(allDayIcs("TRIGGER:PT9H", "TRIGGER:PT12H"), zone)
        val allDayInitial = initialEditorState(allDay, editor, zone)
        val allDayLegacy = legacyEditorReminderBaseline(allDay, editor, zone)
        assertEquals(LegacyEditorReminderBaseline(true, null, false, 90, ReminderSpec.AllDayAt(0, LocalTime.of(9, 0))), allDayLegacy)
        assertNull(allDayInitial.allDayReminder)
        assertEquals(allDayInitial, allDayInitial.inheritPreserveIntent(true, null, false, 90, ReminderSpec.AllDayAt(0, LocalTime.of(9, 0)), allDayLegacy))
        assertNull(allDayInitial.inheritPreserveIntent(true, null, false, 90, ReminderSpec.AllDayAt(0, LocalTime.of(12, 0)), allDayLegacy))

        // 开始后 60 分钟的绝对提醒：旧版写 reminderMinutes = -60 且选中自定义（-60 / "-60"）；新版不回显
        val afterStart = eventOf(alarmIcs("TRIGGER;VALUE=DATE-TIME:20260106T100000Z"), zone)
        val afterInitial = initialEditorState(afterStart, editor, zone)
        val afterLegacy = legacyEditorReminderBaseline(afterStart, editor, zone)
        assertEquals(LegacyEditorReminderBaseline(false, -60, true, -60, null), afterLegacy)
        assertNull(afterInitial.reminderMinutes)
        assertFalse(afterInitial.customReminderSelected)
        assertEquals(afterInitial, afterInitial.inheritPreserveIntent(false, -60, true, -60, null, afterLegacy))
        assertNull(afterInitial.inheritPreserveIntent(false, -60, true, 45, null, afterLegacy)) // 自定义改成 45 → 显式选择
        assertNull(afterInitial.inheritPreserveIntent(false, -60, true, -60, null)) // 没有旧版基准：-60 对新版是显式改动

        // 单条 -PT15M：新旧版回显一致（15），旧版基准与新版初始值相同
        val single = eventOf(alarmIcs("TRIGGER:-PT15M"), zone)
        val singleInitial = initialEditorState(single, editor, zone)
        assertEquals(singleInitial.reminderMinutes, legacyEditorReminderBaseline(single, editor, zone).reminderMinutes)
        assertEquals(singleInitial, singleInitial.inheritPreserveIntent(false, 15, false, 90, null, legacyEditorReminderBaseline(single, editor, zone)))
        // 旧版用户在表单里选了「不提醒」(null) → 与旧版基准不一致 → 显式选择
        assertNull(singleInitial.inheritPreserveIntent(false, null, false, 90, null, legacyEditorReminderBaseline(single, editor, zone)))
    }

    @Test
    fun `旧版表单显式选「不提醒」即使恰好等于新版初始值也不再继承保留原提醒`() {
        val zone = ZoneId.of("UTC")
        val editor = DefaultIcsEditor()
        fun allDayIcs(vararg triggers: String) = alarmIcs(triggers[0], *triggers.drop(1).toTypedArray())
            .replace("DTSTART:20260106T090000Z", "DTSTART;VALUE=DATE:20260106")
            .replace("DTEND:20260106T100000Z", "DTEND;VALUE=DATE:20260107")

        // 双 -PT15M：旧版基准 reminderMinutes = 15，新版多条置空（初始值 null）
        val two = eventOf(alarmIcs("TRIGGER:-PT15M", "TRIGGER:-PT15M"), zone)
        val twoInitial = initialEditorState(two, editor, zone)
        val twoLegacy = legacyEditorReminderBaseline(two, editor, zone)
        assertEquals(15, twoLegacy.reminderMinutes)
        assertNull(twoInitial.reminderMinutes)
        assertTrue(twoInitial.preserveOriginalReminders)
        // 旧版用户把 15 显式改成「不提醒」(null)：表单值恰好等于新版初始值，但与旧版基准不一致 ⇒ 显式选择，
        // 不能因为 || 同时匹配了新版初始值而被误判为「未改提醒」
        assertNull(twoInitial.inheritPreserveIntent(false, null, false, 90, null, twoLegacy))
        assertNull(twoInitial.inheritPreserveIntent(false, null, true, 90, null, twoLegacy))
        // 对照：与旧版基准一致 ⇒ 仍然继承；没有旧版基准（新版自身恢复）时 null 等于初始值 ⇒ 未改动
        assertEquals(twoInitial, twoInitial.inheritPreserveIntent(false, 15, false, 90, null, twoLegacy))
        assertEquals(twoInitial, twoInitial.inheritPreserveIntent(false, null, false, 90, null))

        // 全天双提醒：旧版基准 allDayReminder = 首条 PT9H 折算的当天 09:00，新版多条置空
        val allDay = eventOf(allDayIcs("TRIGGER:PT9H", "TRIGGER:PT12H"), zone)
        val allDayInitial = initialEditorState(allDay, editor, zone)
        val allDayLegacy = legacyEditorReminderBaseline(allDay, editor, zone)
        assertEquals(ReminderSpec.AllDayAt(0, LocalTime.of(9, 0)), allDayLegacy.allDayReminder)
        assertNull(allDayInitial.allDayReminder)
        assertTrue(allDayInitial.preserveOriginalReminders)
        // 旧版用户把 09:00 显式改成「不提醒」(null)：恰好等于新版初始值，但与旧版基准不一致 ⇒ 显式选择
        assertNull(allDayInitial.inheritPreserveIntent(true, null, false, 90, null, allDayLegacy))
        assertEquals(allDayInitial, allDayInitial.inheritPreserveIntent(true, null, false, 90, ReminderSpec.AllDayAt(0, LocalTime.of(9, 0)), allDayLegacy))

        // 开始后 60 分钟的绝对提醒：旧版基准 reminderMinutes = -60 且选中自定义；旧版用户显式选「不提醒」⇒ null
        val afterStart = eventOf(alarmIcs("TRIGGER;VALUE=DATE-TIME:20260106T100000Z"), zone)
        val afterInitial = initialEditorState(afterStart, editor, zone)
        val afterLegacy = legacyEditorReminderBaseline(afterStart, editor, zone)
        assertEquals(-60, afterLegacy.reminderMinutes)
        assertNull(afterInitial.reminderMinutes)
        assertFalse(afterInitial.customReminderSelected)
        assertTrue(afterInitial.preserveOriginalReminders)
        // 「不提醒」时自定义未选中（旧版仍把 -60 或默认 90 写进表单都一样）：恰好等于新版初始值，但与旧版基准不一致 ⇒ 显式选择
        assertNull(afterInitial.inheritPreserveIntent(false, null, false, -60, null, afterLegacy))
        assertNull(afterInitial.inheritPreserveIntent(false, null, false, 90, null, afterLegacy))
        assertEquals(afterInitial, afterInitial.inheritPreserveIntent(false, -60, true, -60, null, afterLegacy))
    }
}
