package cn.vectory.calwidget.ui.quickcreate

import android.os.Bundle
import androidx.core.os.bundleOf
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import cn.vectory.calwidget.core.domain.AllDayDurationOption
import cn.vectory.calwidget.core.domain.QuickCreateDefaults
import cn.vectory.calwidget.core.domain.QuickDurationOption
import cn.vectory.calwidget.core.domain.QuickTimeInputParser
import cn.vectory.calwidget.core.model.Calendar
import cn.vectory.calwidget.core.model.EventDraft
import cn.vectory.calwidget.core.model.EventTiming
import cn.vectory.calwidget.core.model.ReminderOptions
import cn.vectory.calwidget.core.model.ReminderSpec
import cn.vectory.calwidget.core.storage.CalendarRepository
import cn.vectory.calwidget.core.storage.EventRepository
import cn.vectory.calwidget.data.settings.SettingsRepository
import cn.vectory.calwidget.di.AppGraph
import cn.vectory.calwidget.ui.editor.DraftHandoff
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import kotlinx.coroutines.CancellationException
import java.time.ZonedDateTime

data class QuickCreateUiState(
    val loading: Boolean = true,
    val title: String = "",
    val allDay: Boolean = false,
    val date: LocalDate,
    val time: LocalTime,
    val duration: QuickDurationOption,
    val allDayDuration: AllDayDurationOption,
    val calendars: List<Calendar> = emptyList(),
    val selectedCalendarId: String? = null,
    val timeParser: QuickTimeInputParser = QuickTimeInputParser(time),
    val keypadActive: Boolean = true,
    val initialFocusTitle: Boolean = false,
    val error: String? = null,
    val errorSeq: Int = 0,
    val saving: Boolean = false,
    val defaultTimedReminderMinutes: Int? = ReminderOptions.DEFAULT_TIMED_MINUTES,
    val defaultAllDayReminder: ReminderSpec? = null,
) {
    val candidates: List<Calendar> get() = calendars
    val selectedCalendar: Calendar? get() = candidates.firstOrNull { it.id == selectedCalendarId }
    val canSave: Boolean get() = !loading && !saving && selectedCalendar != null
    val startDateTime get() = date.atTime(time).atZone(ZoneId.systemDefault())
    val endDateTime get() = startDateTime.plus(duration.duration)
    fun withKeypadInput(next: QuickTimeInputParser): QuickCreateUiState {
        if (next == timeParser) return this
        val confirmed = next.confirm() as? QuickTimeInputParser.Confirm.Ok
        return copy(
            timeParser = next,
            time = confirmed?.time ?: time,
            error = error.takeIf { it == QuickTimeInputParser.INCOMPLETE_MESSAGE && confirmed == null },
        )
    }

    internal fun confirmedInput(): QuickCreateUiState? {
        if (allDay) return this
        val confirmed = timeParser.confirm() as? QuickTimeInputParser.Confirm.Ok ?: return null
        return copy(time = confirmed.time)
    }

    internal fun handoff(sessionId: String): DraftHandoff.Pending? = confirmedInput()?.let { input ->
        DraftHandoff.Pending(
            sessionId = sessionId,
            title = title,
            calendarId = selectedCalendarId,
            allDay = allDay,
            startDate = date,
            startTime = input.time,
            endDate = if (allDay) date.plusDays(allDayDuration.days - 1) else input.endDateTime.toLocalDate(),
            endTime = input.endDateTime.toLocalTime(),
        )
    }

    companion object {
        internal fun initial(timeArg: String?, date: LocalDate, time: LocalTime): QuickCreateUiState {
            val focusTitle = !timeArg.isNullOrBlank()
            return QuickCreateUiState(
                date = date,
                time = time,
                duration = QuickDurationOption.DEFAULT,
                allDayDuration = AllDayDurationOption.DEFAULT,
                keypadActive = !focusTitle,
                initialFocusTitle = focusTitle,
            )
        }
    }
}

/**
 * 快捷创建（方案 A）：标题 + 开始时间（内置键盘）+ 日历（≤3 平铺 / >3 下拉）+ 时长，可无缝切换到完整模式。
 */
internal class QuickCreateViewModel(
    private val events: EventRepository,
    calendars: CalendarRepository,
    private val settings: SettingsRepository,
    private val savedStateHandle: SavedStateHandle,
    request: QuickCreateRequest,
) : ViewModel() {
    private val zone: ZoneId = ZoneId.systemDefault()
    private val sessionId = request.sessionId
    private val dateArg = request.date
    private val timeArg = request.time
    private val calendarArg = request.calendarId

    private val _state = MutableStateFlow(
        QuickCreateUiState.initial(timeArg, LocalDate.now(zone), QuickCreateDefaults.AFTER_HOURS_START),
    )
    val state: StateFlow<QuickCreateUiState> = _state.asStateFlow()
    val saved = MutableStateFlow<String?>(null)
    val isSaving: Boolean get() = _state.value.saving

    init {
        viewModelScope.launch {
            val prefs = settings.settings.first()
            val all = withContext(Dispatchers.IO) { calendars.list() }
            val editable = all.filter { it.isEditable }
            val now = ZonedDateTime.now(zone)
            val date = dateArg?.let { runCatching { LocalDate.parse(it) }.getOrNull() } ?: now.toLocalDate()
            val presetTime = timeArg?.let { runCatching { LocalTime.parse(it) }.getOrNull() }
            val start = quickCreateStart(now, date, presetTime)
            val restored = savedStateHandle.get<Bundle>(QuickCreateHost.DRAFT)
            val restoredTime = restored?.getString("time")?.let(LocalTime::parse) ?: start.toLocalTime()
            val prefilled = restored?.getString("prefilled")?.let(LocalTime::parse) ?: start.toLocalTime()
            val selected = editable.firstOrNull { it.id == calendarArg } ?: editable.firstOrNull { it.id == prefs.defaultCalendarId } ?: editable.firstOrNull()
            _state.update {
                it.copy(
                    loading = false,
                    title = restored?.getString("title").orEmpty(),
                    error = restored?.getString("error"),
                    date = restored?.getString("date")?.let(LocalDate::parse) ?: start.toLocalDate(),
                    time = restoredTime,
                    timeParser = QuickTimeInputParser(prefilled, restored?.getString("digits").orEmpty(), restored?.getBoolean("editing") == true),
                    allDay = restored?.getBoolean("allDay") == true,
                    duration = QuickDurationOption.entries.firstOrNull { it.name == restored?.getString("duration") } ?: prefs.defaultDuration,
                    allDayDuration = AllDayDurationOption.entries.firstOrNull { it.name == restored?.getString("allDayDuration") } ?: prefs.defaultAllDayDuration,
                    keypadActive = restored?.getBoolean("keypad") ?: timeArg.isNullOrBlank(),
                    calendars = editable,
                    selectedCalendarId = restored?.getString("calendar")?.takeIf { id -> editable.any { it.id == id } } ?: selected?.id,
                    defaultTimedReminderMinutes = prefs.timedReminderMinutes,
                    defaultAllDayReminder = prefs.allDayReminder,
                )
            }
        }
    }

    fun onTitleChange(value: String) = updateDraft { if (it.title == value) it else it.copy(title = value, error = it.timeError) }
    fun onAllDayChange(value: Boolean) = updateDraft { if (it.allDay == value) it else it.copy(allDay = value, error = null) }
    fun onDateChange(value: LocalDate) = updateDraft { if (it.date == value) it else it.copy(date = value, error = it.timeError) }
    fun onDurationChange(value: QuickDurationOption) = updateDraft { it.copy(duration = value) }
    fun onAllDayDurationChange(value: AllDayDurationOption) = updateDraft { it.copy(allDayDuration = value) }
    fun onCalendarChange(id: String) = updateDraft { if (it.selectedCalendarId == id) it else it.copy(selectedCalendarId = id, error = it.timeError) }

    private val QuickCreateUiState.timeError get() = error.takeIf { it == QuickTimeInputParser.INCOMPLETE_MESSAGE }

    fun setKeypadActive(active: Boolean) = updateDraft { it.copy(keypadActive = active) }
    fun onKeypadChange(next: QuickTimeInputParser) = updateDraft { it.withKeypadInput(next) }

    private fun updateDraft(transform: (QuickCreateUiState) -> QuickCreateUiState) {
        if (isSaving || saved.value != null) return
        val previous = _state.value
        val state = transform(previous)
        if (state != previous) storeDraft(state)
    }

    private fun storeDraft(state: QuickCreateUiState) {
        savedStateHandle[QuickCreateHost.DRAFT] = bundleOf(
            "title" to state.title, "allDay" to state.allDay, "date" to state.date.toString(),
            "time" to state.time.toString(), "duration" to state.duration.name, "allDayDuration" to state.allDayDuration.name,
            "calendar" to state.selectedCalendarId, "prefilled" to state.timeParser.prefilled.toString(),
            "digits" to state.timeParser.buffer, "editing" to state.timeParser.editing, "keypad" to state.keypadActive,
            "error" to state.error,
        )
        _state.value = state
    }

    private fun buildDraft(s: QuickCreateUiState, summary: String): EventDraft {
        val timing = if (s.allDay) {
            EventTiming.AllDay(s.date, s.date.plusDays(s.allDayDuration.days))
        } else {
            EventTiming.Timed(s.startDateTime.toInstant(), s.endDateTime.toInstant())
        }
        val reminder: ReminderSpec? = if (s.allDay) s.defaultAllDayReminder else s.defaultTimedReminderMinutes?.let { ReminderSpec.BeforeStart(it) }
        return EventDraft(summary = summary, timing = timing, reminders = reminder?.let { listOf(it) } ?: emptyList())
    }

    fun save() {
        val s = _state.value
        if (s.loading || s.saving || saved.value != null) return
        val confirmed = s.confirmedInput() ?: return showError(QuickTimeInputParser.INCOMPLETE_MESSAGE)
        val summary = s.title.trim()
        if (summary.isBlank()) return showError("请输入标题")
        val calendar = s.selectedCalendar ?: return showError("当前没有可编辑的日历")
        val draft = buildDraft(confirmed, summary)
        storeDraft(s.copy(saving = true, error = null))
        viewModelScope.launch {
            val event = try {
                withContext(Dispatchers.IO) { events.create(calendar.id, draft) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val failed = _state.value
                storeDraft(failed.copy(saving = false, error = "保存日程失败", errorSeq = failed.errorSeq + 1))
                return@launch
            }
            _state.update { it.copy(saving = false) }
            saved.value = event.id
            AppGraph.requestSyncIfConfigured()
            try {
                AppGraph.widgetRerender?.invoke()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // 本地日程已保存，挂件刷新失败不重复写入。
            }
        }
    }

    fun switchToFullMode(): DraftHandoff.Pending? {
        val s = _state.value
        if (s.loading || s.saving || saved.value != null) return null
        return s.handoff(sessionId) ?: run {
            showError(QuickTimeInputParser.INCOMPLETE_MESSAGE)
            null
        }
    }

    private fun showError(message: String) = updateDraft {
        it.copy(
            error = message,
            errorSeq = it.errorSeq + 1,
            keypadActive = it.keypadActive || message == QuickTimeInputParser.INCOMPLETE_MESSAGE,
        )
    }
}

internal fun quickCreateStart(now: ZonedDateTime, date: LocalDate, time: LocalTime?): ZonedDateTime {
    if (time != null) return QuickCreateDefaults.fromCell(date, time, now.zone)
    val computed = QuickCreateDefaults.nextStartTime(now)
    return if (date == now.toLocalDate()) computed else date.atTime(computed.toLocalTime()).atZone(now.zone)
}
