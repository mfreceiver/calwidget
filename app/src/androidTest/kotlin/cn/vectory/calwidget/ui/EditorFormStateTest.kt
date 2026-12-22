package cn.vectory.calwidget.ui

import android.os.Bundle
import android.os.Parcel
import androidx.lifecycle.SavedStateHandle
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cn.vectory.calwidget.core.ical.DefaultIcsEditor
import cn.vectory.calwidget.core.model.EventDraft
import cn.vectory.calwidget.core.model.EventTiming
import cn.vectory.calwidget.core.model.OutboxOpKind
import cn.vectory.calwidget.core.model.RecurrencePreset
import cn.vectory.calwidget.core.model.ReminderSpec
import cn.vectory.calwidget.core.model.SyncStatus
import cn.vectory.calwidget.di.AppGraph
import cn.vectory.calwidget.ui.editor.DraftHandoff
import cn.vectory.calwidget.ui.editor.FullEditorUiState
import cn.vectory.calwidget.ui.editor.FullEditorViewModel
import cn.vectory.calwidget.ui.editor.RecurrenceEnd
import cn.vectory.calwidget.ui.editor.keepsOriginalReminders
import cn.vectory.calwidget.ui.editor.toFormBundle
import cn.vectory.calwidget.ui.navigation.Routes
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class EditorFormStateTest {
    private companion object {
        /** 与 `FullEditorViewModel` 私有的 `KEY_FORM` 同名：表单在 `SavedStateHandle` 中的键。 */
        const val FORM_KEY = "full_editor_form"
    }

    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val date = LocalDate.of(2026, 12, 2)
    private val handoff = DraftHandoff.Pending(
        "session", "来自快捷创建", "unavailable-calendar", false,
        date, LocalTime.of(23, 20), date.plusDays(1), LocalTime.of(0, 20),
    )

    @Test
    fun handoffBundleRoundTripAndRejectsInvalidFields() {
        assertEquals(handoff, DraftHandoff.fromBundle(handoff.toBundle().parcelCopy()))
        val allDay = handoff.copy(calendarId = null, title = "", allDay = true)
        assertEquals(allDay, DraftHandoff.fromBundle(allDay.toBundle().parcelCopy()))
        val invalid = listOf<Bundle.() -> Unit>(
            { remove("calendarId") },
            { putInt("calendarId", 2) },
            { putString("sessionId", " ") },
            { putString("startDate", "2026-02-30") },
            { putString("startTime", "25:00") },
            { putString("endDate", date.minusDays(1).toString()) },
            { putString("allDay", "false") },
            { remove("title") },
        )
        for (corrupt in invalid) assertNull(DraftHandoff.fromBundle(handoff.toBundle().apply(corrupt)))
        assertNull(DraftHandoff.fromBundle(Bundle()))
    }

    @Test
    fun initialAndEditedSnapshotsWinOverHandoffAndDirectDefaults() {
        val args = mapOf(Routes.ARG_DATE to "2026-10-01", Routes.ARG_TIME to "16:40")
        val direct = editor(SavedStateHandle(args), null).loaded()
        assertEquals("", direct.title)
        assertEquals(LocalDate.of(2026, 10, 1), direct.startDate)
        assertEquals(LocalTime.of(16, 40), direct.startTime)

        val handle = SavedStateHandle(args)
        val editor = editor(handle, handoff)
        val initial = editor.loaded()
        assertEquals(handoff.title, initial.title)
        assertEquals(handoff.startDate, initial.startDate)
        assertEquals(handoff.startTime, initial.startTime)
        assertEquals(handoff.endDate, initial.endDate)
        assertEquals(handoff.endTime, initial.endTime)
        assertTrue(initial.calendarId != handoff.calendarId)

        val nextHandoff = handoff.copy(title = "后到的交接")
        assertEquals(initial, editor(handle.parcelCopy(), nextHandoff).loaded())
        instrumentation.runOnMainSync {
            editor.onTitleChange("修改后的标题")
            editor.onAllDayChange(true)
            editor.onStartDate(date.plusDays(2))
            editor.onStartTime(LocalTime.of(10, 5))
            editor.onEndDate(date.plusDays(4))
            editor.onEndTime(LocalTime.of(17, 45))
            editor.onLocation("会议室")
            editor.onDescription("补充备注")
            editor.onPreset(RecurrencePreset.Freq.WEEKLY)
            val originalDay = date.plusDays(2).dayOfWeek
            editor.onWeeklyDay(originalDay, false)
            assertEquals(listOf(originalDay), editor.state.value.preset?.byDay)
            editor.onWeeklyDay(DayOfWeek.MONDAY, true)
            editor.onInterval(2)
            editor.onEnd(RecurrenceEnd.COUNT)
            editor.onCountText("12")
            editor.onCountText("")
            editor.onUntil(date.plusMonths(2))
            editor.selectCustomReminder()
            editor.onCustomMinutes("71")
            editor.onCustomMinutes("")
            editor.onAllDayReminder(ReminderSpec.AllDayAt(-1, LocalTime.of(21, 0)))
        }
        val edited = editor.state.value
        val restored = editor(handle.parcelCopy(), nextHandoff).loaded()
        assertEquals(edited, restored)
        assertFalse(restored.countValid)
        assertEquals("", restored.customMinutesText)
        assertEquals(71, restored.customMinutes)
    }

    @Test
    fun missingExistingEventIgnoresHandoff() {
        val handle = SavedStateHandle(mapOf(Routes.ARG_EVENT_ID to "no-such-event"))
        val state = editor(handle, handoff).loaded()
        assertTrue(state.eventMissing)
        assertFalse(state.isNew)
        assertFalse(state.canSave)
        assertEquals("", state.title)
    }

    @Test
    fun existingFormRestoresFieldsAndFallsBackWhenCalendarIsRemoved() {
        withTestCalendars(instrumentation.targetContext, listOf("原始日历", "改选日历")) { ids ->
            val event = AppGraph.events.create(
                ids.first(),
                EventDraft("已有事件", EventTiming.AllDay(date, date.plusDays(1))),
            )
            val handle = SavedStateHandle(mapOf(Routes.ARG_EVENT_ID to event.id))
            val vm = editor(handle, handoff)
            val initial = vm.loaded()
            assertEquals(event.id, initial.eventId)
            assertEquals("已有事件", initial.title)
            instrumentation.runOnMainSync {
                vm.onTitleChange("已改标题")
                vm.onCalendar(ids.last())
                vm.onDescription("已有事件也恢复备注")
            }
            AppGraph.calendars.delete(ids.last())

            val restored = editor(handle.parcelCopy(), handoff).loaded()
            assertEquals(event.id, restored.eventId)
            assertEquals("已改标题", restored.title)
            assertEquals("已有事件也恢复备注", restored.description)
            assertEquals(ids.first(), restored.calendarId)
            assertTrue(restored.canSave)
        }
    }

    @Test
    fun existingEventWithTwoRemindersKeepsPreserveIntentAcrossRotation() {
        withTestCalendars(instrumentation.targetContext, listOf("原始日历", "目标日历")) { ids ->
            val start = date.atTime(9, 0).atZone(ZoneId.systemDefault()).toInstant()
            val created = AppGraph.events.create(
                ids.first(),
                EventDraft("双提醒日程", EventTiming.Timed(start, start.plusSeconds(3600)), reminders = listOf(ReminderSpec.BeforeStart(15), ReminderSpec.BeforeStart(15))),
            )
            assertEquals(2, created.icalendarData.split("BEGIN:VALARM").size - 1)
            val handle = SavedStateHandle(mapOf(Routes.ARG_EVENT_ID to created.id))
            val vm = editor(handle, null)
            val initial = vm.loaded()
            assertFalse(initial.isNew)
            assertTrue(initial.preserveOriginalReminders)
            assertEquals(2, initial.originalAlarmCount)
            assertTrue(initial.canSave)

            // 仅改标题 / 地点 / 日历 / 备注 / 重复规则：保持「保留原提醒」
            instrumentation.runOnMainSync {
                vm.onTitleChange("只改标题")
                vm.onLocation("只改地点")
                vm.onCalendar(ids.last())
                vm.onDescription("只改备注")
                vm.onPreset(RecurrencePreset.Freq.DAILY)
            }
            val edited = vm.state.value
            assertTrue(edited.preserveOriginalReminders)
            assertEquals(2, edited.originalAlarmCount)
            assertEquals(ids.last(), edited.calendarId)

            // 旋转 / 进程重建：经 Bundle.parcelCopy() 序列化恢复后意图与条数不丢
            val rotated = handle.parcelCopy()
            val restoredVm = editor(rotated, null)
            val restored = restoredVm.loaded()
            assertEquals(edited, restored)
            assertTrue(restored.preserveOriginalReminders)
            assertEquals(2, restored.originalAlarmCount)
            assertTrue(restored.canSave)
            // 仅改标题再保存：草稿携带 preserveOriginalAlarms = true
            val draft = restoredVm.draft()!!
            assertEquals("只改标题", draft.summary)
            assertTrue(draft.preserveOriginalAlarms)

            // 用户显式选「不提醒」→ 立刻切到明确选择，不再保留
            instrumentation.runOnMainSync { vm.onReminderMinutes(null) }
            assertFalse(vm.state.value.preserveOriginalReminders)
            assertEquals(2, vm.state.value.originalAlarmCount)
            val cleared = vm.draft()!!
            assertFalse(cleared.preserveOriginalAlarms)
            assertTrue(cleared.reminders.isEmpty())

            // 显式修改提醒 → false，并按新选择生成提醒
            val vm2 = editor(rotated.parcelCopy(), null)
            assertTrue(vm2.loaded().preserveOriginalReminders)
            instrumentation.runOnMainSync { vm2.onReminderMinutes(30) }
            assertFalse(vm2.state.value.preserveOriginalReminders)
            assertEquals(listOf(ReminderSpec.BeforeStart(30)), vm2.draft()!!.reminders)

            // 切换全天：同值不清除，语义改变才清除
            val vm3 = editor(rotated.parcelCopy(), null)
            vm3.loaded()
            instrumentation.runOnMainSync {
                vm3.onAllDayChange(false)
                assertTrue(vm3.state.value.preserveOriginalReminders)
                vm3.onAllDayChange(true)
            }
            assertFalse(vm3.state.value.preserveOriginalReminders)
        }
    }

    @Test
    fun saveThroughRotatedEditorKeepsBothValarmsAndMergesIntoSingleMove() {
        withTestCalendars(instrumentation.targetContext, listOf("原始日历", "目标日历")) { ids ->
            val (originId, targetId) = ids
            val uid = "keep-alarms-move"
            val original = twoAlarmIcs(uid)
            val href = "/fixture/0/$uid.ics"
            val seeded = AppGraph.events.upsertFromRemote(originId, uid, href, "\"etag-1\"", original).event
            assertEquals(SyncStatus.CLEAN, seeded.syncStatus)
            val handle = SavedStateHandle(mapOf(Routes.ARG_EVENT_ID to seeded.id))
            val vm = editor(handle, null)
            val initial = vm.loaded()
            assertFalse(initial.isNew)
            assertTrue(initial.preserveOriginalReminders)
            assertEquals(2, initial.originalAlarmCount)
            assertTrue(initial.canSave)
            instrumentation.runOnMainSync {
                vm.onTitleChange("只改标题")
                vm.onCalendar(targetId)
            }

            // 旋转 / 进程重建后从恢复出的表单穿过真实保存入口（而不是只断言草稿）
            val restoredVm = editor(handle.parcelCopy(), null)
            val restored = restoredVm.loaded()
            assertTrue(restored.preserveOriginalReminders)
            assertEquals(2, restored.originalAlarmCount)
            assertEquals(targetId, restored.calendarId)
            assertEquals(seeded.id, restoredVm.saveAwaited())

            val saved = checkNotNull(AppGraph.events.get(seeded.id))
            assertEquals("只改标题", saved.summary)
            assertEquals(targetId, saved.calendarId)
            assertEquals(SyncStatus.MODIFIED_LOCAL, saved.syncStatus)
            assertEquals(valarmBlocks(original), valarmBlocks(saved.icalendarData))
            assertEquals(listOf("TRIGGER:-PT15M", "TRIGGER:-PT15M"), saved.icalendarData.lines().filter { it.startsWith("TRIGGER:") })
            val outbox = AppGraph.outbox.listAll().filter { it.eventId == seeded.id }
            assertEquals(1, outbox.size)
            val move = outbox.single()
            assertEquals(OutboxOpKind.MOVE, move.opKind)
            assertEquals(targetId, move.targetCalendarId)
            assertEquals("/fixture/1/$uid.ics", move.targetHref)
            assertEquals(originId, move.oldCalendarId)
            assertEquals(href, move.oldRemoteHref)
            assertEquals("\"etag-1\"", move.oldEtag)
            assertTrue(AppGraph.events.listByCalendar(originId).isEmpty())
        }
    }

    @Test
    fun absoluteReminderAfterStartIsEchoedAsKeepOriginalAndSurvivesTitleOnlySave() {
        withTestCalendars(instrumentation.targetContext, listOf("原始日历")) { ids ->
            val calendarId = ids.single()
            val uid = "absolute-alarm"
            // 开始 09:00Z、提醒 10:00Z（开始之后触发）：索引 reminderMinutes = -60，不能折算成任何 UI 选项
            val original = """
                BEGIN:VCALENDAR
                VERSION:2.0
                PRODID:-//CalWidget//Test//EN
                BEGIN:VEVENT
                UID:$uid
                DTSTAMP:20261101T000000Z
                DTSTART:20261202T090000Z
                DTEND:20261202T100000Z
                SUMMARY:绝对提醒日程
                BEGIN:VALARM
                ACTION:DISPLAY
                DESCRIPTION:绝对提醒
                TRIGGER;VALUE=DATE-TIME:20261202T100000Z
                END:VALARM
                END:VEVENT
                END:VCALENDAR
            """.trimIndent()
            val seeded = AppGraph.events.upsertFromRemote(calendarId, uid, "/fixture/0/$uid.ics", "\"etag-1\"", original).event
            val vm = editor(SavedStateHandle(mapOf(Routes.ARG_EVENT_ID to seeded.id)), null)
            val initial = vm.loaded()
            assertTrue(initial.preserveOriginalReminders)
            assertEquals(1, initial.originalAlarmCount)
            assertNull(initial.reminderMinutes)
            assertFalse(initial.customReminderSelected)
            assertTrue(initial.keepsOriginalReminders)
            assertTrue(initial.canSave)
            instrumentation.runOnMainSync { vm.onTitleChange("只改标题") }
            // 以前 draft() 会构造 BeforeStart(-60) 抛 IllegalArgumentException；保留原提醒时根本不构造 ReminderSpec
            val draft = vm.draft()!!
            assertEquals("只改标题", draft.summary)
            assertTrue(draft.preserveOriginalAlarms)
            assertTrue(draft.reminders.isEmpty())
            assertEquals(seeded.id, vm.saveAwaited())
            val saved = checkNotNull(AppGraph.events.get(seeded.id))
            assertEquals("只改标题", saved.summary)
            assertEquals(calendarId, saved.calendarId)
            assertEquals(valarmBlocks(original), valarmBlocks(saved.icalendarData))
            val outbox = AppGraph.outbox.listAll().filter { it.eventId == seeded.id }
            assertEquals(OutboxOpKind.UPDATE, outbox.single().opKind)
        }
    }

    @Test
    fun legacyFormBundleWithoutPreserveKeysStillKeepsBothReminders() {
        withTestCalendars(instrumentation.targetContext, listOf("原始日历")) { ids ->
            val calendarId = ids.single()
            val uid = "legacy-form"
            val original = twoAlarmIcs(uid)
            val seeded = AppGraph.events.upsertFromRemote(calendarId, uid, "/fixture/0/$uid.ics", "\"etag-1\"", original).event
            val handle = SavedStateHandle(mapOf(Routes.ARG_EVENT_ID to seeded.id))
            val vm = editor(handle, null)
            assertTrue(vm.loaded().preserveOriginalReminders)
            instrumentation.runOnMainSync { vm.onTitleChange("旧版表单只改标题") }

            // 真实旧版 `loadExisting` 对同一事件写出的提醒回显字段：双 -PT15M → `reminderMinutes = 15`，自定义未选中、沿用默认 90
            val rotated = handle.parcelCopy()
            fun trueLegacyForm(title: String, reminderMinutes: Int): Bundle = checkNotNull(rotated.get<Bundle>(FORM_KEY)).parcelCopy().apply {
                remove("preserveOriginalReminders")
                remove("originalAlarmCount")
                putString("title", title)
                putInt("reminderMinutes", reminderMinutes)
                putBoolean("customReminderSelected", false)
                putInt("customMinutes", 90)
                putString("customMinutesText", "90")
            }

            // 旧版回显值 15 与新版初始值（多条 → null）不同，但与旧版基准一致 ⇒ 用户没有改过提醒：
            // 继承保留意图并把回显字段归位（不显示「提前 15 分钟」），保存后两条 -PT15M 原封保留
            val trueLegacyVm = editor(SavedStateHandle(mapOf(FORM_KEY to trueLegacyForm("旧版仅改标题", 15), Routes.ARG_EVENT_ID to seeded.id)), null)
            val trueLegacy = trueLegacyVm.loaded()
            assertEquals("旧版仅改标题", trueLegacy.title)
            assertTrue(trueLegacy.preserveOriginalReminders)
            assertEquals(2, trueLegacy.originalAlarmCount)
            assertNull(trueLegacy.reminderMinutes)
            assertFalse(trueLegacy.customReminderSelected)
            assertEquals(90, trueLegacy.customMinutes)
            assertEquals("90", trueLegacy.customMinutesText)
            assertTrue(trueLegacy.keepsOriginalReminders)
            assertEquals(seeded.id, trueLegacyVm.saveAwaited())
            val trueLegacySaved = checkNotNull(AppGraph.events.get(seeded.id))
            assertEquals("旧版仅改标题", trueLegacySaved.summary)
            assertEquals(valarmBlocks(original), valarmBlocks(trueLegacySaved.icalendarData))

            // 旧版表单里用户真的改了提醒（15 → 30，与新旧两版的初始值都不同）⇒ 不再继承，按显式选择生成单条 -PT30M
            val explicitVm = editor(SavedStateHandle(mapOf(FORM_KEY to trueLegacyForm("旧版改了提醒", 30), Routes.ARG_EVENT_ID to seeded.id)), null)
            val explicit = explicitVm.loaded()
            assertFalse(explicit.preserveOriginalReminders)
            assertEquals(30, explicit.reminderMinutes)
            assertFalse(explicit.keepsOriginalReminders)
            assertEquals(listOf(ReminderSpec.BeforeStart(30)), explicitVm.draft()!!.reminders)
            assertEquals(seeded.id, explicitVm.saveAwaited())
            val explicitSaved = checkNotNull(AppGraph.events.get(seeded.id))
            assertEquals(listOf("TRIGGER:-PT30M"), Regex("TRIGGER:[^\\r\\n]+").findAll(explicitSaved.icalendarData).map { it.value }.toList())
        }
    }

    @Test
    fun `双 -PT15M 旧版从 15 显式选「不提醒」后恢复并保存`() {
        withTestCalendars(instrumentation.targetContext, listOf("原始日历")) { ids ->
            val calendarId = ids.single()
            val uid = "legacy-form-none"
            val original = twoAlarmIcs(uid)
            val seeded = AppGraph.events.upsertFromRemote(calendarId, uid, "/fixture/0/$uid.ics", "\"etag-1\"", original).event
            val handle = SavedStateHandle(mapOf(Routes.ARG_EVENT_ID to seeded.id))
            val vm = editor(handle, null)
            val initial = vm.loaded()
            // 新版对双 -PT15M 的回显：多条 → reminderMinutes 置空、自定义未选中、保留原提醒
            assertTrue(initial.preserveOriginalReminders)
            assertNull(initial.reminderMinutes)
            instrumentation.runOnMainSync { vm.onTitleChange("旧版从 15 显式选不提醒") }

            // 手工构造旧版应用写出的表单 Bundle：没有「保留原提醒」两个键、只含表单值；
            // 旧版对双 -PT15M 回显 15，用户在旧版显式改成「不提醒」⇒ reminderMinutes = null（与新版 toFormBundle 写 null 的方式相同）、
            // 自定义未选中（仍写默认 90）
            val legacyForm = checkNotNull(handle.parcelCopy().get<Bundle>(FORM_KEY)).parcelCopy().apply {
                remove("preserveOriginalReminders")
                remove("originalAlarmCount")
                putString("title", "旧版从 15 显式选不提醒")
                putBoolean("customReminderSelected", false)
                putInt("customMinutes", 90)
                putString("customMinutesText", "90")
            }
            assertFalse(legacyForm.containsKey("preserveOriginalReminders"))
            assertFalse(legacyForm.containsKey("originalAlarmCount"))
            assertEquals(Int.MIN_VALUE, legacyForm.getInt("reminderMinutes", Int.MIN_VALUE))

            val restoredVm = editor(SavedStateHandle(mapOf(FORM_KEY to legacyForm, Routes.ARG_EVENT_ID to seeded.id)), null)
            val restored = restoredVm.loaded()
            assertEquals("旧版从 15 显式选不提醒", restored.title)
            // 表单里的 null 恰好等于新版对多条提醒的初始值（null）：有旧版基准时只按旧版基准（15）判定 ⇒ 显式选择，不再继承
            assertFalse(restored.preserveOriginalReminders)
            assertEquals(2, restored.originalAlarmCount)
            assertNull(restored.reminderMinutes)
            assertFalse(restored.keepsOriginalReminders)
            assertTrue(restored.canSave)
            assertEquals(emptyList<ReminderSpec>(), restoredVm.draft()!!.reminders)
            assertEquals(seeded.id, restoredVm.saveAwaited())
            val saved = checkNotNull(AppGraph.events.get(seeded.id))
            assertEquals("旧版从 15 显式选不提醒", saved.summary)
            assertEquals(calendarId, saved.calendarId)
            // 显式「不提醒」：保存后两条 -PT15M DISPLAY VALARM 均被清除
            assertEquals(emptyList<String>(), valarmBlocks(saved.icalendarData))
            AppGraph.outbox.listAll().filter { it.eventId == seeded.id }.single().let { assertEquals(OutboxOpKind.UPDATE, it.opKind) }
        }
    }

    @Test
    fun legacyFormBundleWithNegativeOrAllDayEchoKeepsAbsoluteAndAllDayReminders() {
        withTestCalendars(instrumentation.targetContext, listOf("原始日历")) { ids ->
            val calendarId = ids.single()
            // 开始后 60 分钟触发的绝对提醒：旧版索引为 -60，旧版表单写 reminderMinutes = -60、选中自定义、customMinutes = -60 / "-60"
            val absoluteUid = "legacy-absolute"
            val absoluteIcs = singleAlarmIcs(absoluteUid, "TRIGGER;VALUE=DATE-TIME:20261202T020000Z")
            val absolute = AppGraph.events.upsertFromRemote(calendarId, absoluteUid, "/fixture/0/$absoluteUid.ics", "\"etag-1\"", absoluteIcs).event
            val absoluteForm = editor(SavedStateHandle(mapOf(Routes.ARG_EVENT_ID to absolute.id)), null).loaded().toLegacyForm("旧版绝对提醒仅改标题").apply {
                putInt("reminderMinutes", -60)
                putBoolean("customReminderSelected", true)
                putInt("customMinutes", -60)
                putString("customMinutesText", "-60")
            }
            val absoluteVm = editor(SavedStateHandle(mapOf(FORM_KEY to absoluteForm, Routes.ARG_EVENT_ID to absolute.id)), null)
            val absoluteState = absoluteVm.loaded()
            assertEquals("旧版绝对提醒仅改标题", absoluteState.title)
            assertTrue(absoluteState.preserveOriginalReminders)
            assertEquals(1, absoluteState.originalAlarmCount)
            assertNull(absoluteState.reminderMinutes)
            assertFalse(absoluteState.customReminderSelected)
            assertEquals("90", absoluteState.customMinutesText)
            assertTrue(absoluteState.keepsOriginalReminders)
            assertTrue(absoluteState.canSave)
            assertEquals(absolute.id, absoluteVm.saveAwaited())
            assertEquals(valarmBlocks(absoluteIcs), valarmBlocks(checkNotNull(AppGraph.events.get(absolute.id)).icalendarData))

            // 全天双提醒：旧版写首条提醒折算的全天预设（PT9H → 当天 09:00）；新版多条置空
            val allDayUid = "legacy-all-day"
            val allDayIcs = singleAlarmIcs(allDayUid, "TRIGGER:PT9H", "TRIGGER:PT12H")
                .replace("DTSTART:20261202T010000Z", "DTSTART;VALUE=DATE:20261202")
                .replace("DTEND:20261202T020000Z", "DTEND;VALUE=DATE:20261203")
            val allDay = AppGraph.events.upsertFromRemote(calendarId, allDayUid, "/fixture/0/$allDayUid.ics", "\"etag-1\"", allDayIcs).event
            val allDayForm = editor(SavedStateHandle(mapOf(Routes.ARG_EVENT_ID to allDay.id)), null).loaded().toLegacyForm("旧版全天仅改标题").apply {
                putBundle("allDayReminder", Bundle().apply { putInt("offset", 0); putString("time", "09:00") })
            }
            val allDayVm = editor(SavedStateHandle(mapOf(FORM_KEY to allDayForm, Routes.ARG_EVENT_ID to allDay.id)), null)
            val allDayState = allDayVm.loaded()
            assertEquals("旧版全天仅改标题", allDayState.title)
            assertTrue(allDayState.preserveOriginalReminders)
            assertEquals(2, allDayState.originalAlarmCount)
            assertNull(allDayState.allDayReminder)
            assertTrue(allDayState.keepsOriginalReminders)
            assertTrue(allDayState.canSave)
            assertEquals(allDay.id, allDayVm.saveAwaited())
            assertEquals(valarmBlocks(allDayIcs), valarmBlocks(checkNotNull(AppGraph.events.get(allDay.id)).icalendarData))
        }
    }

    /** 新版表单去掉「保留原提醒」两个键后的旧版表单（其余字段仍是新版回显值，由调用方按旧版口径覆盖提醒字段）。 */
    private fun FullEditorUiState.toLegacyForm(title: String): Bundle = toFormBundle().parcelCopy().apply {
        remove("preserveOriginalReminders")
        remove("originalAlarmCount")
        putString("title", title)
    }

    /** 在主线程调起 [FullEditorViewModel.save] 并等待其协程结束，返回保存后的事件 id（保存失败或被守卫拦截时超时失败）。 */
    private fun FullEditorViewModel.saveAwaited(): String? {
        instrumentation.runOnMainSync { save() }
        return runBlocking { withTimeout(5_000) { saved.first { it != null } } }
    }

    /** 两个同刻 `-PT15M` DISPLAY 提醒的远端事件原文。 */
    private fun twoAlarmIcs(uid: String): String = singleAlarmIcs(uid, "TRIGGER:-PT15M", "TRIGGER:-PT15M")

    /** 09:00Z 开始、带若干 DISPLAY 提醒的远端事件原文。 */
    private fun singleAlarmIcs(uid: String, vararg triggers: String): String = buildString {
        append("BEGIN:VCALENDAR\nVERSION:2.0\nPRODID:-//CalWidget//Test//EN\nBEGIN:VEVENT\nUID:$uid\nDTSTAMP:20261101T000000Z\n")
        append("DTSTART:20261202T010000Z\nDTEND:20261202T020000Z\nSUMMARY:提醒日程\n")
        triggers.forEachIndexed { i, trigger ->
            append("BEGIN:VALARM\nACTION:DISPLAY\nDESCRIPTION:提醒 ${i + 1}\n$trigger\nEND:VALARM\n")
        }
        append("END:VEVENT\nEND:VCALENDAR\n")
    }

    /** 逐个 VALARM 块原文（行尾归一化后）比较。 */
    private fun valarmBlocks(ics: String): List<String> =
        Regex("BEGIN:VALARM[\\s\\S]*?END:VALARM").findAll(ics.replace("\r\n", "\n")).map { it.value }.toList()

    private fun editor(handle: SavedStateHandle, initial: DraftHandoff.Pending?): FullEditorViewModel {
        lateinit var vm: FullEditorViewModel
        instrumentation.runOnMainSync {
            vm = FullEditorViewModel(
                AppGraph.events, AppGraph.calendars, AppGraph.series, AppGraph.settingsRepository, DefaultIcsEditor(), handle,
                (instrumentation.targetContext.applicationContext as cn.vectory.calwidget.CalWidgetApplication).mutationDispatcher,
            )
            vm.initialize(initial)
        }
        return vm
    }

    private fun FullEditorViewModel.loaded() = runBlocking { withTimeout(5_000) { state.first { !it.loading } } }

    private fun SavedStateHandle.parcelCopy(): SavedStateHandle = SavedStateHandle(
        keys().associateWith { key ->
            val value = get<Any?>(key)
            if (value is Bundle) value.parcelCopy() else value
        },
    )

    private fun Bundle.parcelCopy(): Bundle {
        val parcel = Parcel.obtain()
        return try {
            parcel.writeBundle(this)
            parcel.setDataPosition(0)
            checkNotNull(parcel.readBundle(javaClass.classLoader))
        } finally {
            parcel.recycle()
        }
    }
}
