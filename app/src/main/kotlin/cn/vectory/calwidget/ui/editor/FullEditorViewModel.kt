package cn.vectory.calwidget.ui.editor

import android.os.Bundle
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
import cn.vectory.calwidget.core.series.DefaultOccurrenceIdCodec
import cn.vectory.calwidget.core.series.OccurrenceId
import cn.vectory.calwidget.core.series.ResolveResult
import cn.vectory.calwidget.core.series.ResourceZoneResolver
import cn.vectory.calwidget.core.storage.DetailRead
import cn.vectory.calwidget.core.storage.LegacyOccurrenceRef
import cn.vectory.calwidget.core.storage.LegacyResolveResult
import cn.vectory.calwidget.core.storage.MutationResult
import cn.vectory.calwidget.core.storage.SeriesRepository
import cn.vectory.calwidget.data.OCCURRENCE_READ_BUDGET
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
private const val KEY_FORM = "full_editor_form"

data class FullEditorUiState(
    val loading: Boolean = true,
    val eventId: String? = null,
    val isRecurringMaster: Boolean = false,
    val isDetachedInstance: Boolean = false,
    val canDelete: Boolean = false,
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
    val eventMissing: Boolean = false,
) {
    val countValid: Boolean
        get() = keepOriginalRrule || preset == null || end != RecurrenceEnd.COUNT ||
            countText.toIntOrNull()?.let { it in 1..999 } == true
    val customReminderValid: Boolean get() = allDay || !customReminderSelected || customMinutesText.toIntOrNull() != null
    val canSave: Boolean get() = !loading && !eventMissing && !saving && !deleting && title.isNotBlank() && calendarId != null && timeValid && customReminderValid && countValid
    val timeValid: Boolean get() = if (allDay) !endDate.isBefore(startDate) else endInstant.isAfter(startInstant)
    val startInstant: Instant get() = startDate.atTime(startTime).atZone(zoneId).toInstant()
    val endInstant: Instant get() = endDate.atTime(endTime).atZone(zoneId).toInstant()
    val isNew: Boolean get() = eventId == null
}

@HiltViewModel
class FullEditorViewModel @Inject constructor(
    private val events: EventRepository,
    private val calendars: CalendarRepository,
    private val series: SeriesRepository,
    private val settings: SettingsRepository,
    private val icsEditor: IcsEditor,
    private val savedStateHandle: SavedStateHandle,
) : ViewModel() {
    private val systemZone: ZoneId get() = ZoneId.systemDefault()
    private val eventIdArg: String? = savedStateHandle.get<String>(Routes.ARG_EVENT_ID)?.takeIf { it != Routes.NEW_EVENT_ID }
    private val dateArg: String? = savedStateHandle.get<String>(Routes.ARG_DATE)
    private val timeArg: String? = savedStateHandle.get<String>(Routes.ARG_TIME)
    private val calendarArg: String? = savedStateHandle.get<String>(Routes.ARG_CALENDAR_ID)

    private val _state = MutableStateFlow(FullEditorUiState(zoneId = systemZone))
    val state: StateFlow<FullEditorUiState> = _state.asStateFlow()

    private var initialized = false
    private var deleteSnapshot: DetailRead? = null
    private var deleteZone: ZoneId? = null

    internal fun initialize(handoff: DraftHandoff.Pending?) {
        if (initialized) return
        initialized = true
        viewModelScope.launch {
            val prefs = settings.settings.first()
            val zone = systemZone
            val token = savedStateHandle.get<String>(Routes.ARG_TOKEN)
            val (allCalendars, existing, detail) = withContext(Dispatchers.IO) {
                val event = eventIdArg?.let(events::get)
                val read = event?.let {
                    if (token != null) {
                        DefaultOccurrenceIdCodec.decode(token)?.let { occurrenceId ->
                            series.lookup(occurrenceId, zone, OCCURRENCE_READ_BUDGET)
                        }
                    } else {
                        (series.resolveLegacy(LegacyOccurrenceRef(it.id), zone, OCCURRENCE_READ_BUDGET) as? LegacyResolveResult.Found)?.detail
                    }
                }
                Triple(calendars.list(), event, read)
            }
            val occurrence = (detail?.result as? ResolveResult.Found)?.occurrence
            val validMaster = occurrence?.editorRowId()?.let { it == existing?.id } == true
            if (eventIdArg != null && (existing == null || existing.recurrenceId != null || (token != null && !validMaster))) {
                _state.value = _state.value.copy(loading = false, eventId = eventIdArg, eventMissing = true)
                return@launch
            }
            deleteSnapshot = detail?.takeIf { validMaster && it.calendar?.isEditable == true }
            deleteZone = zone
            val editable = allCalendars.filter { it.isEditable }
            val form = savedStateHandle.get<Bundle>(KEY_FORM)
            val restored = if (existing != null) {
                val initial = loadExisting(occurrence?.seriesMasterEvent?.takeIf { validMaster } ?: existing, zone)
                form?.let(initial::restoreForm) ?: initial
            } else {
                form?.let(_state.value::restoreForm)
                    ?: loadNew(handoff, prefs.timedReminderMinutes, prefs.allDayReminder)
            }
            // 已有事件所属日历若已不可编辑（被隐藏或变为只读），仍保留在候选里，保存时不静默挪到别的日历。
            val own = if (existing != null) allCalendars.firstOrNull { it.id == restored.calendarId }?.takeIf { !it.isEditable } else null
            val choices = editable + listOfNotNull(own)
            val selected = listOfNotNull(restored.calendarId, prefs.defaultCalendarId)
                .firstOrNull { id -> choices.any { it.id == id } } ?: editable.firstOrNull()?.id
            storeForm(restored.copy(
                loading = false, calendars = choices, calendarId = selected,
                canDelete = deleteSnapshot != null,
                isRecurringMaster = occurrence?.id?.let { it is OccurrenceId.Recurring } ?: restored.isRecurringMaster,
            ))
        }
    }

    private fun loadExisting(event: Event, systemZone: ZoneId): FullEditorUiState {
        val idx = icsEditor.index(event.icalendarData, event.uid, systemZone)
        val parsedCalendar = runCatching { icsEditor.parse(event.icalendarData, systemZone) }.getOrNull()
        val parsed = parsedCalendar?.mainEvent(event.uid)
        val zone = idx.timezoneId?.let { ResourceZoneResolver(parsedCalendar?.vtimezones.orEmpty()).resolve(it) } ?: systemZone
        val start = Instant.ofEpochMilli(idx.startEpochMs).atZone(zone)
        val end = Instant.ofEpochMilli(idx.endEpochMs).atZone(zone)
        val alarm = parsed?.displayAlarms?.firstOrNull()
        val preset = idx.rrule?.let { RecurrencePreset.fromRruleText(it) }
        val timedMinutes = if (idx.isAllDay) null else idx.reminderMinutes ?: alarm?.let { ReminderOptions.DEFAULT_TIMED_MINUTES }
        val customMinutes = timedMinutes?.takeIf { it !in ReminderOptions.TIMED_CHOICES_MINUTES }
        return FullEditorUiState(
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

    private fun loadNew(
        handoff: DraftHandoff.Pending?,
        defaultTimed: Int?,
        defaultAllDay: ReminderSpec?,
    ): FullEditorUiState {
        val now = java.time.ZonedDateTime.now(systemZone)
        val parsedDate = dateArg?.let { runCatching { LocalDate.parse(it) }.getOrNull() }
        val parsedTime = timeArg?.let { runCatching { LocalTime.parse(it) }.getOrNull() }
        val start = when {
            parsedDate != null && parsedTime != null -> QuickCreateDefaults.fromCell(parsedDate, parsedTime, systemZone)
            parsedDate != null -> parsedDate.atTime(QuickCreateDefaults.AFTER_HOURS_START).atZone(systemZone)
            else -> QuickCreateDefaults.nextStartTime(now)
        }
        val defaultEnd = start.plusHours(1)
        val customMinutes = defaultTimed?.takeIf { it !in ReminderOptions.TIMED_CHOICES_MINUTES }
        return FullEditorUiState(
            title = handoff?.title.orEmpty(),
            allDay = handoff?.allDay == true,
            startDate = handoff?.startDate ?: start.toLocalDate(),
            startTime = handoff?.startTime ?: start.toLocalTime(),
            endDate = handoff?.endDate ?: defaultEnd.toLocalDate(),
            endTime = handoff?.endTime ?: defaultEnd.toLocalTime(),
            zoneId = systemZone,
            calendarId = if (handoff != null) handoff.calendarId else calendarArg,
            reminderMinutes = defaultTimed,
            customMinutes = customMinutes ?: DEFAULT_CUSTOM_MINUTES,
            customMinutesText = (customMinutes ?: DEFAULT_CUSTOM_MINUTES).toString(),
            customReminderSelected = customMinutes != null,
            allDayReminder = defaultAllDay,
        )
    }

    private fun storeForm(state: FullEditorUiState) {
        savedStateHandle[KEY_FORM] = state.toFormBundle()
        _state.value = state
    }

    private fun updateForm(transform: (FullEditorUiState) -> FullEditorUiState) {
        val current = _state.value
        if (current.loading || current.eventMissing) return
        storeForm(transform(current))
    }

    fun onTitleChange(v: String) = updateForm { it.copy(title = v, error = null) }
    fun onAllDayChange(v: Boolean) = updateForm { it.copy(allDay = v, error = null) }
    fun onStartDate(v: LocalDate) = updateForm { it.copy(startDate = v, endDate = if (it.endDate.isBefore(v)) v else it.endDate, error = null) }
    fun onStartTime(v: LocalTime) = updateForm { it.copy(startTime = v, error = null) }
    fun onEndDate(v: LocalDate) = updateForm { it.copy(endDate = v, error = null) }
    fun onEndTime(v: LocalTime) = updateForm { it.copy(endTime = v, error = null) }
    fun onCalendar(v: String) = updateForm { it.copy(calendarId = v, error = null) }
    fun onLocation(v: String) = updateForm { it.copy(location = v) }
    fun onDescription(v: String) = updateForm { it.copy(description = v) }
    fun onReminderMinutes(v: Int?) = updateForm { it.copy(reminderMinutes = v, customReminderSelected = false) }
    fun selectCustomReminder() = updateForm {
        if (it.customReminderSelected) it else it.copy(
            customMinutesText = it.customMinutes.toString(),
            reminderMinutes = it.customMinutes,
            customReminderSelected = true,
        )
    }

    fun onCustomMinutes(value: String) {
        if (value.any { it !in '0'..'9' }) return
        val minutes = value.toIntOrNull()
        updateForm { it.copy(customMinutes = minutes ?: it.customMinutes, customMinutesText = value, reminderMinutes = minutes) }
    }
    fun onAllDayReminder(v: ReminderSpec?) = updateForm { it.copy(allDayReminder = v) }
    fun onPreset(freq: RecurrencePreset.Freq?) = updateForm { s ->
        s.copy(preset = freq?.let { RecurrencePreset(it, byDay = if (it == RecurrencePreset.Freq.WEEKLY) listOf(s.startDate.dayOfWeek) else emptyList()) }, keepOriginalRrule = false, error = null)
    }
    // 每周重复至少保留一个星期：取消唯一勾选项时保持原状，避免生成空的 BYDAY 规则。
    fun onWeeklyDay(day: java.time.DayOfWeek, checked: Boolean) = updateForm { s ->
        val preset = s.preset?.takeIf { it.freq == RecurrencePreset.Freq.WEEKLY } ?: return@updateForm s
        val days = if (checked) (preset.byDay + day).distinct().sortedBy { it.value } else preset.byDay - day
        if (days.isEmpty()) s else s.copy(preset = preset.copy(byDay = days), error = null)
    }
    fun onInterval(v: Int) = updateForm { it.copy(preset = it.preset?.copy(interval = v.coerceIn(1, 99))) }
    fun onEnd(v: RecurrenceEnd) = updateForm { it.copy(end = v) }
    fun onCountText(value: String) {
        if (value.any { it !in '0'..'9' }) return
        val parsed = value.toIntOrNull()?.takeIf { it in 1..999 }
        updateForm { it.copy(countText = value, count = parsed ?: it.count) }
    }
    fun onUntil(v: LocalDate) = updateForm { it.copy(until = v) }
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
        if (s.loading || s.eventMissing || s.saving || s.deleting || !s.customReminderValid || !s.countValid || savedFlow.value != null) return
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
        val current = _state.value
        if (!current.canDelete || current.saving || current.deleting) return
        val snapshot = deleteSnapshot ?: return
        val occurrence = (snapshot.result as? ResolveResult.Found)?.occurrence ?: return
        _state.update { it.copy(deleting = true, error = null) }
        viewModelScope.launch {
            val result = try {
                withContext(Dispatchers.IO) {
                    val zone = systemZone
                    if (zone != deleteZone) return@withContext MutationResult.RefreshRequired
                    val now = Instant.now()
                    when (val id = occurrence.id) {
                        is OccurrenceId.Single -> series.deleteSingle(id, snapshot.expectedRows, zone, now)
                        is OccurrenceId.Recurring -> series.deleteSeries(id.seriesKey, snapshot.expectedRows, zone, now)
                    }.also {
                        if (it == MutationResult.Applied) {
                            AppGraph.widgetRerender?.invoke()
                            AppGraph.requestSyncIfConfigured()
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                _state.update { it.copy(deleting = false, showDeleteDialog = false, error = "删除失败，请重试") }
                return@launch
            }
            val error = when (result) {
                MutationResult.Applied, MutationResult.AlreadyAbsent -> null
                MutationResult.RefreshRequired -> "日程已更新，请退出后重新打开"
                MutationResult.ReadOnly -> "当前日程无法修改"
                is MutationResult.Undetermined -> "暂不能确认该日程实例，请重试"
            }
            _state.update {
                it.copy(deleting = false, showDeleteDialog = false, deleted = error == null, error = error,
                    canDelete = result is MutationResult.Undetermined)
            }
        }
    }
}

/** 把 DISPLAY VALARM 映射为全天提醒预设（当天 09:00 / 前一天 21:00），否则按相对开始时间折算。 */
internal fun ParsedValarm.toAllDayReminder(startDate: LocalDate): ReminderSpec.AllDayAt? {
    val t = trigger
    return when {
        t is AlarmTrigger.Absolute -> {
            val z = t.instant.atZone(t.zone)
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
