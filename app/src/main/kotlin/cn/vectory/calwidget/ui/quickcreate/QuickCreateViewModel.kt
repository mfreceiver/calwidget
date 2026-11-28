package cn.vectory.calwidget.ui.quickcreate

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
import cn.vectory.calwidget.ui.navigation.Routes
import dagger.hilt.android.lifecycle.HiltViewModel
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
import javax.inject.Inject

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
    val saving: Boolean = false,
    val defaultTimedReminderMinutes: Int? = ReminderOptions.DEFAULT_TIMED_MINUTES,
    val defaultAllDayReminder: ReminderSpec? = null,
) {
    val candidates: List<Calendar> get() = calendars
    val selectedCalendar: Calendar? get() = candidates.firstOrNull { it.id == selectedCalendarId }
    val canSave: Boolean get() = !loading && !saving && title.isNotBlank() && selectedCalendar != null
    val startDateTime get() = date.atTime(time).atZone(ZoneId.systemDefault())
    val endDateTime get() = startDateTime.plus(duration.duration)
    fun withKeypadInput(next: QuickTimeInputParser): QuickCreateUiState = copy(
        timeParser = next,
        time = next.currentTime ?: if (next == QuickTimeInputParser(next.prefilled)) next.prefilled else time,
        error = null,
    )

    fun handoff(draft: EventDraft?): DraftHandoff.Pending = DraftHandoff.Pending(
        draft = draft,
        title = title,
        calendarId = selectedCalendarId,
        date = date,
        time = time,
        allDay = allDay,
        endDate = if (allDay) date.plusDays(allDayDuration.days - 1) else endDateTime.toLocalDate(),
        endTime = endDateTime.toLocalTime(),
    )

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
@HiltViewModel
class QuickCreateViewModel @Inject constructor(
    private val events: EventRepository,
    calendars: CalendarRepository,
    private val settings: SettingsRepository,
    savedStateHandle: SavedStateHandle,
) : ViewModel() {
    private val zone: ZoneId = ZoneId.systemDefault()
    private val dateArg: String? = savedStateHandle.get<String>(Routes.ARG_DATE)
    private val timeArg: String? = savedStateHandle.get<String>(Routes.ARG_TIME)
    private val calendarArg: String? = savedStateHandle.get<String>(Routes.ARG_CALENDAR_ID)

    private val _state = MutableStateFlow(
        QuickCreateUiState.initial(timeArg, LocalDate.now(zone), QuickCreateDefaults.AFTER_HOURS_START),
    )
    val state: StateFlow<QuickCreateUiState> = _state.asStateFlow()
    val saved = MutableStateFlow<String?>(null)

    init {
        viewModelScope.launch {
            val prefs = settings.settings.first()
            val all = withContext(Dispatchers.IO) { calendars.list() }
            val editable = all.filter { it.isEditable }
            val now = LocalDate.now(zone)
            val date = dateArg?.let { runCatching { LocalDate.parse(it) }.getOrNull() } ?: now
            val presetTime = timeArg?.let { runCatching { LocalTime.parse(it) }.getOrNull() }
            val start = if (presetTime != null) {
                QuickCreateDefaults.fromCell(date, presetTime, zone)
            } else {
                // 「+」入口：下一个半点（23:30 之后 → 次日 09:00）；若指定了其它日期，则沿用今天的时刻
                val computed = QuickCreateDefaults.nextStartTime(java.time.ZonedDateTime.now(zone))
                if (dateArg == null || date == computed.toLocalDate()) computed
                else date.atTime(if (computed.toLocalDate() == now) computed.toLocalTime() else QuickCreateDefaults.AFTER_HOURS_START).atZone(zone)
            }
            val selected = editable.firstOrNull { it.id == calendarArg } ?: editable.firstOrNull { it.id == prefs.defaultCalendarId } ?: editable.firstOrNull()
            _state.update {
                it.copy(
                    loading = false,
                    date = start.toLocalDate(),
                    time = start.toLocalTime(),
                    timeParser = QuickTimeInputParser(start.toLocalTime()),
                    duration = prefs.defaultDuration,
                    allDayDuration = prefs.defaultAllDayDuration,
                    calendars = editable,
                    selectedCalendarId = selected?.id,
                    defaultTimedReminderMinutes = prefs.timedReminderMinutes,
                    defaultAllDayReminder = prefs.allDayReminder,
                )
            }
        }
    }

    fun onTitleChange(value: String) = _state.update { it.copy(title = value, error = null) }
    fun onAllDayChange(value: Boolean) = _state.update { it.copy(allDay = value, error = null) }
    fun onDateChange(value: LocalDate) = _state.update { it.copy(date = value, error = null) }
    fun onDurationChange(value: QuickDurationOption) = _state.update { it.copy(duration = value) }
    fun onAllDayDurationChange(value: AllDayDurationOption) = _state.update { it.copy(allDayDuration = value) }
    fun onCalendarChange(id: String) = _state.update { it.copy(selectedCalendarId = id, error = null) }

    fun setKeypadActive(active: Boolean) = _state.update { it.copy(keypadActive = active) }
    fun onKeypadChange(next: QuickTimeInputParser) = _state.update { it.withKeypadInput(next) }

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
        if (!s.allDay) {
            val confirmation = s.timeParser.confirm()
            if (confirmation is QuickTimeInputParser.Confirm.Incomplete) {
                _state.update { it.copy(error = confirmation.message, keypadActive = true) }
                return
            }
        }
        val summary = s.title.trim()
        if (summary.isBlank()) {
            _state.update { it.copy(error = "请输入标题") }
            return
        }
        val draft = buildDraft(s, summary)
        val calendar = s.selectedCalendar ?: run { _state.update { it.copy(error = "当前没有可编辑的日历") }; return }
        _state.update { it.copy(saving = true, error = null) }
        viewModelScope.launch {
            runCatching { events.create(calendar.id, draft) }
                .onSuccess { event ->
                    afterLocalChange()
                    saved.value = event.id
                    _state.update { it.copy(saving = false) }
                }
                .onFailure { e -> _state.update { it.copy(saving = false, error = e.message ?: "保存失败") } }
        }
    }

    /** 切换到完整模式：暂存草稿，由导航目标（FullEditorViewModel）读取。 */
    fun switchToFullMode(): EventDraft {
        val s = _state.value
        val summary = s.title.trim()
        val draft = buildDraft(s, summary.ifBlank { "(无标题)" })
        DraftHandoff.put(s.handoff(draft.takeIf { summary.isNotBlank() }))
        return draft
    }

    private fun afterLocalChange() {
        AppGraph.widgetRerender?.invoke()
        AppGraph.requestSyncIfConfigured()
    }
}
