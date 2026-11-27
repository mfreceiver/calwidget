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
import cn.vectory.calwidget.core.model.ReminderSpec
import cn.vectory.calwidget.core.model.ReminderOptions
import cn.vectory.calwidget.core.storage.CalendarRepository
import cn.vectory.calwidget.core.storage.EventRepository
import cn.vectory.calwidget.data.settings.SettingsRepository
import cn.vectory.calwidget.di.AppGraph
import cn.vectory.calwidget.ui.navigation.Routes
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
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
    val keypad: QuickTimeInputParser? = null,
    val error: String? = null,
    val saving: Boolean = false,
    val defaultTimedReminderMinutes: Int? = ReminderOptions.DEFAULT_TIMED_MINUTES,
    val defaultAllDayReminder: ReminderSpec? = null,
) {
    val candidates: List<Calendar> get() = calendars
    val selectedCalendar: Calendar? get() = candidates.firstOrNull { it.id == selectedCalendarId }
    val canSave: Boolean get() = !loading && !saving && title.isNotBlank() && selectedCalendar != null && keypad == null
    val startDate: LocalDate get() = date
    val startDateTime get() = date.atTime(time).atZone(ZoneId.systemDefault())
    val endDateTime get() = startDateTime.plus(duration.duration)
    val endLabel: String? get() = QuickCreateDefaults.crossingMidnightLabel(startDateTime, endDateTime)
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

    private val _state = MutableStateFlow(QuickCreateUiState(date = LocalDate.now(zone), time = LocalTime.of(9, 0), duration = QuickDurationOption.DEFAULT, allDayDuration = AllDayDurationOption.DEFAULT))
    val state: StateFlow<QuickCreateUiState> = _state.asStateFlow()
    val saved = MutableStateFlow<String?>(null)

    init {
        viewModelScope.launch {
            val prefs = settings.settings.first()
            val all = calendars.list()
            val editable = all.filter { it.isEditable }
            val now = LocalDate.now(zone)
            val date = dateArg?.let { runCatching { LocalDate.parse(it) }.getOrNull() } ?: now
            val fromCell = dateArg != null && timeArg != null
            val start = if (fromCell) {
                QuickCreateDefaults.fromCell(date, runCatching { LocalTime.parse(timeArg!!) }.getOrDefault(LocalTime.of(9, 0)), zone)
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
    fun onAllDayChange(value: Boolean) = _state.update { it.copy(allDay = value, keypad = null, error = null) }
    fun onDateChange(value: LocalDate) = _state.update { it.copy(date = value, error = null) }
    fun onDurationChange(value: QuickDurationOption) = _state.update { it.copy(duration = value) }
    fun onAllDayDurationChange(value: AllDayDurationOption) = _state.update { it.copy(allDayDuration = value) }
    fun onCalendarChange(id: String) = _state.update { it.copy(selectedCalendarId = id, error = null) }

    fun openKeypad() = _state.update { it.copy(keypad = QuickTimeInputParser(it.time)) }
    fun onKeypadChange(parser: QuickTimeInputParser) = _state.update { it.copy(keypad = parser) }
    fun closeKeypad() = _state.update { it.copy(keypad = null) }
    fun confirmKeypad(time: LocalTime) = _state.update { it.copy(keypad = null, time = time, error = null) }

    fun draft(): EventDraft? {
        val s = _state.value
        val summary = s.title.trim()
        if (summary.isBlank()) return null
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
        val draft = draft() ?: run { _state.update { it.copy(error = "请输入标题") }; return }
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
    fun switchToFullMode(): EventDraft? {
        val s = _state.value
        val draft = if (s.title.isBlank()) null else draft()
        cn.vectory.calwidget.ui.editor.DraftHandoff.put(draft, s.title.trim(), s.selectedCalendarId, s.date, s.time)
        return draft
    }

    private fun afterLocalChange() {
        AppGraph.widgetRerender?.invoke()
        AppGraph.requestSyncIfConfigured()
    }
}
