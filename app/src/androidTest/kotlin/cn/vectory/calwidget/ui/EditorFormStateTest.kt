package cn.vectory.calwidget.ui

import android.os.Bundle
import android.os.Parcel
import androidx.lifecycle.SavedStateHandle
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cn.vectory.calwidget.core.ical.DefaultIcsEditor
import cn.vectory.calwidget.core.model.EventDraft
import cn.vectory.calwidget.core.model.EventTiming
import cn.vectory.calwidget.core.model.RecurrencePreset
import cn.vectory.calwidget.core.model.ReminderSpec
import cn.vectory.calwidget.di.AppGraph
import cn.vectory.calwidget.ui.editor.DraftHandoff
import cn.vectory.calwidget.ui.editor.FullEditorViewModel
import cn.vectory.calwidget.ui.editor.RecurrenceEnd
import cn.vectory.calwidget.ui.navigation.Routes
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.LocalTime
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

    private fun editor(handle: SavedStateHandle, initial: DraftHandoff.Pending?): FullEditorViewModel {
        lateinit var vm: FullEditorViewModel
        instrumentation.runOnMainSync {
            vm = FullEditorViewModel(
                AppGraph.events, AppGraph.calendars, AppGraph.series, AppGraph.settingsRepository, DefaultIcsEditor(), handle,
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
