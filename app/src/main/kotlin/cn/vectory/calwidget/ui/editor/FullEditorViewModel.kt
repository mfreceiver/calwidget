package cn.vectory.calwidget.ui.editor

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import cn.vectory.calwidget.core.domain.QuickCreateDefaults
import cn.vectory.calwidget.core.ical.AlarmTrigger
import cn.vectory.calwidget.core.ical.IcsEditor
import cn.vectory.calwidget.core.ical.ParsedValarm
import cn.vectory.calwidget.core.model.Calendar
import cn.vectory.calwidget.core.model.Event
import cn.vectory.calwidget.core.model.EventDraft
import cn.vectory.calwidget.core.model.EventTiming
import cn.vectory.calwidget.core.model.RecurrencePreset
import cn.vectory.calwidget.core.model.ReminderOptions
import cn.vectory.calwidget.core.model.ReminderSpec
import cn.vectory.calwidget.core.model.RruleEdit
import cn.vectory.calwidget.core.storage.CalendarRepository
import cn.vectory.calwidget.core.storage.EventRepository
import cn.vectory.calwidget.data.settings.SettingsRepository
import cn.vectory.calwidget.di.AppGraph
import cn.vectory.calwidget.ui.navigation.Routes
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import javax.inject.Inject

/** 结束条件。 */
enum class RecurrenceEnd { NEVER, COUNT, UNTIL }

private const val DEFAULT_CUSTOM_MINUTES = 90

data class FullEditorUiState(
    val loading: Boolean = true,
    val eventId: String? = null,
    val isRecurringMaster: Boolean = false,
    val isDetachedInstance: Boolean = false,
    val title: String = "",
    val allDay: Boolean = false,
    val startDate: LocalDate = LocalDate.now(),
    val startTime: LocalTime = LocalTime.of(9, 0),
    val endDate: LocalDate = LocalDate.now(),
    val endTime: LocalTime = LocalTime.of(10, 0),
    /** 定时事件所在时区（编辑保留原 TZID 的墙钟时间）；floating 事件按系统时区处理。 */
    val zoneId: ZoneId = ZoneId.systemDefault(),
    val floating: Boolean = false,
    val calendarId: String? = null,
    val calendars: List<Calendar> = emptyList(),
    val preset: RecurrencePreset? = null,
    val keepOriginalRrule: Boolean = false,
    val originalRruleText: String? = null,
    val end: RecurrenceEnd = RecurrenceEnd.NEVER,
    val count: Int = 5,
    val countText: String = count.toString(),
    val until: LocalDate = LocalDate.now().plusYears(1),
    val reminderMinutes: Int? = ReminderOptions.DEFAULT_TIMED_MINUTES,
    val customMinutes: Int = DEFAULT_CUSTOM_MINUTES,
    val customMinutesText: String = customMinutes.toString(),
    val customReminderSelected: Boolean = false,
    val allDayReminder: ReminderSpec? = null,
    val location: String = "",
    val description: String = "",
    val saving: Boolean = false,
    val deleting: Boolean = false,
    val showDeleteDialog: Boolean = false,
    val error: String? = null,
    val deleted: Boolean = false,
    /** 新建时是否已从快捷创建接手草稿。 */
    val fromHandoff: Boolean = false,
) {
    val countValid: Boolean
        get() = keepOriginalRrule || preset == null || end != RecurrenceEnd.COUNT ||
            countText.toIntOrNull()?.let { it in 1..999 } == true
    val customReminderValid: Boolean get() = allDay || !customReminderSelected || customMinutesText.toIntOrNull() != null
    val canSave: Boolean get() = !loading && !saving && !deleting && title.isNotBlank() && calendarId != null && timeValid && customReminderValid && countValid
    val timeValid: Boolean get() = if (allDay) !endDate.isBefore(startDate) else endInstant.isAfter(startInstant)
    val startInstant: Instant get() = startDate.atTime(startTime).atZone(zoneId).toInstant()
    val endInstant: Instant get() = endDate.atTime(endTime).atZone(zoneId).toInstant()
    val isNew: Boolean get() = eventId == null
}

@HiltViewModel
class FullEditorViewModel @Inject constructor(
    private val events: EventRepository,
    calendars: CalendarRepository,
    private val settings: SettingsRepository,
    private val icsEditor: IcsEditor,
    savedStateHandle: SavedStateHandle,
) : ViewModel() {
    private val systemZone: ZoneId = ZoneId.systemDefault()
    private val eventIdArg: String? = savedStateHandle.get<String>(Routes.ARG_EVENT_ID)?.takeIf { it != Routes.NEW_EVENT_ID }
    private val dateArg: String? = savedStateHandle.get<String>(Routes.ARG_DATE)
    private val timeArg: String? = savedStateHandle.get<String>(Routes.ARG_TIME)
    private val calendarArg: String? = savedStateHandle.get<String>(Routes.ARG_CALENDAR_ID)

    private val _state = MutableStateFlow(FullEditorUiState(zoneId = systemZone))
    val state: StateFlow<FullEditorUiState> = _state.asStateFlow()

    init {
        viewModelScope.launch {
            val prefs = settings.settings.first()
            val (allCalendars, existing) = withContext(Dispatchers.IO) {
                calendars.list() to eventIdArg?.let { events.get(it) }
            }
            val editable = allCalendars.filter { it.isEditable }
            if (existing != null) {
                loadExisting(existing, editable, allCalendars)
            } else {
                loadNew(prefs.defaultCalendarId, prefs.timedReminderMinutes, prefs.allDayReminder, editable)
            }
        }
    }

    private fun loadExisting(event: Event, editable: List<Calendar>, allCalendars: List<Calendar>) {
        val idx = icsEditor.index(event.icalendarData, event.uid, systemZone)
        val parsed = runCatching { icsEditor.parse(event.icalendarData).mainEvent(event.uid) }.getOrNull()
        val zone = idx.timezoneId?.let { runCatching { ZoneId.of(it) }.getOrNull() } ?: systemZone
        val start = Instant.ofEpochMilli(idx.startEpochMs).atZone(zone)
        val end = Instant.ofEpochMilli(idx.endEpochMs).atZone(zone)
        val alarm = parsed?.displayAlarms?.firstOrNull()
        val preset = idx.rrule?.let { RecurrencePreset.fromRruleText(it) }
        val timedMinutes = if (idx.isAllDay) null else idx.reminderMinutes ?: alarm?.let { ReminderOptions.DEFAULT_TIMED_MINUTES }
        val customMinutes = timedMinutes?.takeIf { it !in ReminderOptions.TIMED_CHOICES_MINUTES }
        _state.update {
            it.copy(
                loading = false,
                eventId = event.id,
                isRecurringMaster = event.isRecurringMaster,
                isDetachedInstance = event.isDetachedException,
                title = idx.summary,
                allDay = idx.isAllDay,
                startDate = idx.allDayStartDate ?: start.toLocalDate(),
                startTime = start.toLocalTime(),
                endDate = idx.allDayEndDateExcl?.minusDays(1) ?: end.toLocalDate(),
                endTime = end.toLocalTime(),
                zoneId = zone,
                floating = idx.isFloating,
                calendarId = event.calendarId,
                calendars = editable + if (editable.none { c -> c.id == event.calendarId }) listOfNotNull(allCalendars.firstOrNull { c -> c.id == event.calendarId }) else emptyList(),
                preset = preset,
                keepOriginalRrule = idx.rrule != null && preset == null,
                originalRruleText = idx.rrule,
                end = when { preset?.count != null -> RecurrenceEnd.COUNT; preset?.until != null -> RecurrenceEnd.UNTIL; else -> RecurrenceEnd.NEVER },
                count = preset?.count ?: 5,
                countText = (preset?.count ?: 5).toString(),
                until = preset?.until ?: LocalDate.now(systemZone).plusYears(1),
                reminderMinutes = timedMinutes,
                customMinutes = customMinutes ?: DEFAULT_CUSTOM_MINUTES,
                customMinutesText = (customMinutes ?: DEFAULT_CUSTOM_MINUTES).toString(),
                customReminderSelected = customMinutes != null,
                allDayReminder = if (idx.isAllDay) alarm?.toAllDayReminder(start.toLocalDate()) else null,
                location = idx.location ?: "",
                description = idx.description ?: "",
            )
        }
    }

    private fun loadNew(defaultCalendarId: String?, defaultTimed: Int?, defaultAllDay: ReminderSpec?, editable: List<Calendar>) {
        val handoff = DraftHandoff.take()
        val zone = systemZone
        val now = java.time.ZonedDateTime.now(zone)
        val parsedDate = dateArg?.let { runCatching { LocalDate.parse(it) }.getOrNull() }
        val parsedTime = timeArg?.let { runCatching { LocalTime.parse(it) }.getOrNull() }
        val start = when {
            handoff?.date != null && handoff.time != null -> QuickCreateDefaults.fromCell(handoff.date, handoff.time, zone)
            parsedDate != null && parsedTime != null -> QuickCreateDefaults.fromCell(parsedDate, parsedTime, zone)
            parsedDate != null -> parsedDate.atTime(QuickCreateDefaults.AFTER_HOURS_START).atZone(zone)
            else -> QuickCreateDefaults.nextStartTime(now)
        }
        val calendarId = handoff?.calendarId ?: calendarArg ?: defaultCalendarId
        val draft = handoff?.draft
        val timing = draft?.timing
        val allDay = handoff?.allDay == true || timing is EventTiming.AllDay
        val timed = timing as? EventTiming.Timed
        val draftStart = timed?.start?.atZone(zone)
        val draftEnd = timed?.end?.atZone(zone)
        val defaultEnd = start.plusHours(1)
        val reminder = draft?.reminders?.firstOrNull()
        // 同时保留定时与全天默认提醒，新建时来回切换「全天」开关不会丢失对应默认提醒。
        val timedMinutes = (reminder as? ReminderSpec.BeforeStart)?.minutes ?: defaultTimed
        val allDaySpec = (reminder as? ReminderSpec.AllDayAt) ?: defaultAllDay
        val customMinutes = timedMinutes?.takeIf { it !in ReminderOptions.TIMED_CHOICES_MINUTES }
        _state.update {
            it.copy(
                loading = false,
                title = handoff?.title ?: draft?.summary.orEmpty(),
                allDay = allDay,
                startDate = handoff?.date ?: (timing as? EventTiming.AllDay)?.startDate ?: draftStart?.toLocalDate() ?: start.toLocalDate(),
                startTime = handoff?.time ?: draftStart?.toLocalTime() ?: start.toLocalTime(),
                endDate = handoff?.endDate ?: (timing as? EventTiming.AllDay)?.endDateExcl?.minusDays(1)
                    ?: draftEnd?.toLocalDate() ?: if (allDay) start.toLocalDate() else defaultEnd.toLocalDate(),
                endTime = handoff?.endTime ?: draftEnd?.toLocalTime() ?: defaultEnd.toLocalTime(),
                zoneId = zone,
                calendarId = editable.firstOrNull { c -> c.id == calendarId }?.id ?: editable.firstOrNull()?.id,
                calendars = editable,
                location = draft?.location ?: "",
                description = draft?.description ?: "",
                reminderMinutes = timedMinutes,
                customMinutes = customMinutes ?: DEFAULT_CUSTOM_MINUTES,
                customMinutesText = (customMinutes ?: DEFAULT_CUSTOM_MINUTES).toString(),
                customReminderSelected = customMinutes != null,
                allDayReminder = allDaySpec,
                fromHandoff = handoff != null,
            )
        }
    }

    fun onTitleChange(v: String) = _state.update { it.copy(title = v, error = null) }
    fun onAllDayChange(v: Boolean) = _state.update { it.copy(allDay = v, error = null) }
    fun onStartDate(v: LocalDate) = _state.update { it.copy(startDate = v, endDate = if (it.endDate.isBefore(v)) v else it.endDate, error = null) }
    fun onStartTime(v: LocalTime) = _state.update { it.copy(startTime = v, error = null) }
    fun onEndDate(v: LocalDate) = _state.update { it.copy(endDate = v, error = null) }
    fun onEndTime(v: LocalTime) = _state.update { it.copy(endTime = v, error = null) }
    fun onCalendar(v: String) = _state.update { it.copy(calendarId = v, error = null) }
    fun onLocation(v: String) = _state.update { it.copy(location = v) }
    fun onDescription(v: String) = _state.update { it.copy(description = v) }
    fun onReminderMinutes(v: Int?) = _state.update { it.copy(reminderMinutes = v, customReminderSelected = false) }
    fun selectCustomReminder() = _state.update {
        if (it.customReminderSelected) it else it.copy(
            customMinutesText = it.customMinutes.toString(),
            reminderMinutes = it.customMinutes,
            customReminderSelected = true,
        )
    }

    fun onCustomMinutes(value: String) {
        if (value.any { it !in '0'..'9' }) return
        val minutes = value.toIntOrNull()
        _state.update { it.copy(customMinutes = minutes ?: it.customMinutes, customMinutesText = value, reminderMinutes = minutes) }
    }
    fun onAllDayReminder(v: ReminderSpec?) = _state.update { it.copy(allDayReminder = v) }
    fun onPreset(freq: RecurrencePreset.Freq?) = _state.update { s ->
        s.copy(preset = freq?.let { RecurrencePreset(it, byDay = if (it == RecurrencePreset.Freq.WEEKLY) listOf(s.startDate.dayOfWeek) else emptyList()) }, keepOriginalRrule = false, error = null)
    }
    fun onWeeklyDay(day: java.time.DayOfWeek, checked: Boolean) = _state.update { s ->
        val days = (s.preset?.byDay ?: emptyList()).let { if (checked) (it + day).distinct().sortedBy { d -> d.value } else it - day }
        s.copy(preset = s.preset?.copy(byDay = days), error = null)
    }
    fun onInterval(v: Int) = _state.update { it.copy(preset = it.preset?.copy(interval = v.coerceIn(1, 99))) }
    fun onEnd(v: RecurrenceEnd) = _state.update { it.copy(end = v) }
    fun onCountText(value: String) {
        if (value.any { it !in '0'..'9' }) return
        val parsed = value.toIntOrNull()?.takeIf { it in 1..999 }
        _state.update { it.copy(countText = value, count = parsed ?: it.count) }
    }
    fun onUntil(v: LocalDate) = _state.update { it.copy(until = v) }
    fun showDelete(v: Boolean) = _state.update { it.copy(showDeleteDialog = v) }

    private fun buildRecurrence(): RruleEdit {
        val s = _state.value
        if (s.keepOriginalRrule) return RruleEdit.KeepOriginal
        val base = s.preset ?: return RruleEdit.None
        val preset = when (s.end) {
            RecurrenceEnd.COUNT -> base.copy(count = s.count, until = null)
            RecurrenceEnd.UNTIL -> base.copy(count = null, until = s.until)
            RecurrenceEnd.NEVER -> base.copy(count = null, until = null)
        }
        return RruleEdit.Preset(preset)
    }

    private fun buildTiming(s: FullEditorUiState): EventTiming = if (s.allDay) {
        EventTiming.AllDay(s.startDate, s.endDate.plusDays(1))
    } else {
        EventTiming.Timed(s.startInstant, s.endInstant, floating = s.floating)
    }

    private fun buildReminders(s: FullEditorUiState): List<ReminderSpec> = if (s.allDay) {
        listOfNotNull(s.allDayReminder)
    } else {
        listOfNotNull(s.reminderMinutes?.let { ReminderSpec.BeforeStart(it) })
    }

    fun draft(): EventDraft? {
        val s = _state.value
        val title = s.title.trim()
        if (title.isBlank()) return null
        if (!s.timeValid) return null
        return EventDraft(
            summary = title,
            timing = buildTiming(s),
            description = s.description.trim().ifBlank { null },
            location = s.location.trim().ifBlank { null },
            recurrence = buildRecurrence(),
            reminders = buildReminders(s),
        )
    }

    fun save() {
        val s = _state.value
        if (s.loading || s.saving || s.deleting || !s.customReminderValid || !s.countValid || savedFlow.value != null) return
        val draft = draft() ?: run {
            _state.update { it.copy(error = if (it.title.isBlank()) "请输入标题" else "结束时间必须晚于开始时间") }
            return
        }
        val calendarId = s.calendarId ?: run { _state.update { it.copy(error = "请选择日历") }; return }
        _state.update { it.copy(saving = true, error = null) }
        viewModelScope.launch {
            runCatching {
                if (s.isNew) {
                    events.create(calendarId, draft)
                } else {
                    val updated = events.update(s.eventId!!, draft)
                    if (updated.calendarId != calendarId) events.move(updated.id, calendarId) else updated
                }
            }.onSuccess { event ->
                AppGraph.widgetRerender?.invoke()
                AppGraph.requestSyncIfConfigured()
                _state.update { it.copy(saving = false, deleted = false) }
                savedFlow.value = event.id
            }.onFailure { e ->
                if (e is CancellationException) throw e
                _state.update { it.copy(saving = false, error = "保存失败") }
            }
        }
    }

    private val savedFlow = MutableStateFlow<String?>(null)
    val saved: StateFlow<String?> = savedFlow.asStateFlow()

    fun deleteSeries() {
        val id = _state.value.eventId ?: return
        _state.update { it.copy(deleting = true, error = null) }
        viewModelScope.launch {
            runCatching { events.delete(id) }
                .onSuccess {
                    AppGraph.widgetRerender?.invoke()
                    AppGraph.requestSyncIfConfigured()
                    _state.update { it.copy(deleting = false, showDeleteDialog = false, deleted = true) }
                }
                .onFailure { e ->
                    if (e is CancellationException) throw e
                    _state.update { it.copy(deleting = false, showDeleteDialog = false, error = "删除失败") }
                }
        }
    }
}

/** 把 DISPLAY VALARM 映射为全天提醒预设（当天 09:00 / 前一天 21:00），否则按相对开始时间折算。 */
internal fun ParsedValarm.toAllDayReminder(startDate: LocalDate): ReminderSpec.AllDayAt? {
    val t = trigger
    return when {
        t is AlarmTrigger.Absolute -> {
            val z = t.instant.atZone(t.zone ?: ZoneId.systemDefault())
            val offset = java.time.temporal.ChronoUnit.DAYS.between(startDate, z.toLocalDate()).toInt()
            ReminderSpec.AllDayAt(offset, z.toLocalTime())
        }
        t is AlarmTrigger.Relative -> {
            val total = t.duration.toMinutes()
            val days = Math.floorDiv(total, 24L * 60).toInt()
            val rem = total - days * 24L * 60
            if (t.relatedStart) ReminderSpec.AllDayAt(days, LocalTime.of((rem / 60).toInt(), (rem % 60).toInt())) else null
        }
        else -> null
    }
}
