package cn.vectory.calwidget.ui.editor

import android.os.Bundle
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import cn.vectory.calwidget.core.domain.QuickCreateDefaults
import cn.vectory.calwidget.core.ical.AlarmTrigger
import cn.vectory.calwidget.core.ical.IcsEditor
import cn.vectory.calwidget.core.ical.ParsedCalendar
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
import cn.vectory.calwidget.di.SuiteMutationDispatcher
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
    /**
     * 「保持原提醒」意图：编辑既有事件时置为 true，此后仅当用户显式改动提醒选择（具体项 / 不提醒 / 自定义）或切换全天语义才清为 false；
     * 只改标题、起止时间、地点、备注、日历或重复规则必须保持 true。保存时映射为 [EventDraft.preserveOriginalAlarms]，
     * 既有 VALARM（多条、同刻、私有属性）原样保留。随表单 Bundle 序列化，旋转 / 进程重建后不丢。
     */
    val preserveOriginalReminders: Boolean = false,
    /** 打开编辑器时既有 DISPLAY 提醒的条数（仅用于「保留原提醒（N 个）」摘要，不参与保存逻辑）。 */
    val originalAlarmCount: Int = 0,
) {
    val countValid: Boolean
        get() = keepOriginalRrule || preset == null || end != RecurrenceEnd.COUNT ||
            countText.toIntOrNull()?.let { it in 1..999 } == true
    /** 自定义分钟数非负才算有效（负数会让 `ReminderSpec.BeforeStart` 在保存前抛出）；全天模式下定时自定义控件不参与。 */
    val customReminderValid: Boolean
        get() = allDay || !customReminderSelected || customMinutesText.toIntOrNull()?.let { it >= 0 } == true
    val canSave: Boolean get() = !loading && !eventMissing && !saving && !deleting && title.isNotBlank() && calendarId != null && timeValid && customReminderValid && countValid
    val timeValid: Boolean get() = if (allDay) !endDate.isBefore(startDate) else endInstant.isAfter(startInstant)
    val startInstant: Instant get() = startDate.atTime(startTime).atZone(zoneId).toInstant()
    val endInstant: Instant get() = endDate.atTime(endTime).atZone(zoneId).toInstant()
    val isNew: Boolean get() = eventId == null
}

/**
 * 摘要行是否显示「保留原提醒（N 个）」：多条提醒无法用单个选项回显；或全天 / 定时控件当前无法回显原提醒
 * （如下拉框里没有的选项折算为空）而原事件确有提醒。单条且能回显为具体选项时仍显示该选项文案，但保存时照旧保留原 VALARM。
 */
internal val FullEditorUiState.keepsOriginalReminders: Boolean
    get() = preserveOriginalReminders && (originalAlarmCount > 1 ||
        (allDay && allDayReminder == null && originalAlarmCount >= 1) ||
        (!allDay && reminderMinutes == null && originalAlarmCount >= 1))

/** 切换全天 / 定时：提醒在两套控件语义之间切换，只有语义确实改变（[allDay] ≠ 当前值）时才放弃「保留原提醒」。 */
internal fun FullEditorUiState.withAllDay(allDay: Boolean): FullEditorUiState =
    if (allDay == this.allDay) this else copy(allDay = allDay, error = null, preserveOriginalReminders = false)

/** 用户显式改动提醒选择（具体项 / 不提醒 / 自定义）：立刻切到明确选择，不再保留原提醒。 */
internal fun FullEditorUiState.explicitReminderChoice(transform: (FullEditorUiState) -> FullEditorUiState): FullEditorUiState =
    transform(this).copy(preserveOriginalReminders = false)

@HiltViewModel
class FullEditorViewModel @Inject constructor(
    private val events: EventRepository,
    private val calendars: CalendarRepository,
    private val series: SeriesRepository,
    private val settings: SettingsRepository,
    private val icsEditor: IcsEditor,
    private val savedStateHandle: SavedStateHandle,
    private val mutationDispatcher: SuiteMutationDispatcher,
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

    private var baseline: FullEditorUiState? = null
    private var hasHandoff = false
    private fun FullEditorUiState.formOnly() = copy(
        loading = false, saving = false, deleting = false, error = null, showDeleteDialog = false,
        calendars = emptyList(), canDelete = false, isRecurringMaster = false,
    )
    internal fun isDirty(state: FullEditorUiState) = !state.loading &&
        (hasHandoff || baseline?.let { it.formOnly() != state.formOnly() } == true)

    private var openedEvent: Event? = null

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
            deleteSnapshot = detail?.takeIf { validMaster && it.calendar?.isEventEditable == true }
            deleteZone = zone
            val editable = allCalendars.filter { it.isEventEditable }
            val form = savedStateHandle.get<Bundle>(KEY_FORM)
            val restored = if (existing != null) {
                val sourceEvent = occurrence?.seriesMasterEvent?.takeIf { validMaster } ?: existing
                openedEvent = sourceEvent
                if (savedStateHandle.get<String>("eventBase") == null) {
                    savedStateHandle["eventBase"] = sourceEvent.calendarId + ":" + icsEditor.representationFingerprint(sourceEvent.icalendarData)
                }
                val initial = initialEditorState(sourceEvent, icsEditor, zone)
                baseline = initial
                form?.let {
                    // 旧版应用写出的表单没有「保留原提醒」键：按旧版口径复现同一事件的初始回显值，才能判定用户是否真的改过提醒
                    val legacyBaseline = if (it.containsKey("preserveOriginalReminders")) null else legacyEditorReminderBaseline(sourceEvent, icsEditor, zone)
                    initial.restoreForm(it, legacyBaseline)
                } ?: initial
            } else {
                hasHandoff = handoff != null
                val fresh = loadNew(handoff, prefs.timedReminderMinutes, prefs.allDayReminder)
                baseline = fresh
                form?.let { _state.value.restoreForm(it) } ?: fresh
            }
            // 已有事件所属日历若已不可编辑日程（被隐藏、变为只读或不接收日程），仍保留在候选里，保存时不静默挪到别的日历。
            val own = if (existing != null) allCalendars.firstOrNull { it.id == restored.calendarId }?.takeIf { !it.isEventEditable } else null
            val choices = editable + listOfNotNull(own)
            val selected = listOfNotNull(restored.calendarId, prefs.defaultCalendarId)
                .firstOrNull { id -> choices.any { it.id == id } } ?: editable.firstOrNull()?.id
            if (existing == null) baseline = baseline?.copy(calendarId = selected)
            storeForm(restored.copy(
                loading = false, calendars = choices, calendarId = selected,
                canDelete = deleteSnapshot != null,
                isRecurringMaster = occurrence?.id?.let { it is OccurrenceId.Recurring } ?: restored.isRecurringMaster,
            ))
        }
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

    /** 提醒选择被用户显式改动：无论改成什么都不再保留原提醒。 */
    private fun updateReminderChoice(transform: (FullEditorUiState) -> FullEditorUiState) = updateForm { it.explicitReminderChoice(transform) }

    fun onTitleChange(v: String) = updateForm { it.copy(title = v, error = null) }
    fun onAllDayChange(v: Boolean) = updateForm { it.withAllDay(v) }
    fun onStartDate(v: LocalDate) = updateForm { it.copy(startDate = v, endDate = if (it.endDate.isBefore(v)) v else it.endDate, error = null) }
    fun onStartTime(v: LocalTime) = updateForm { it.copy(startTime = v, error = null) }
    fun onEndDate(v: LocalDate) = updateForm { it.copy(endDate = v, error = null) }
    fun onEndTime(v: LocalTime) = updateForm { it.copy(endTime = v, error = null) }
    fun onCalendar(v: String) = updateForm { it.copy(calendarId = v, error = null) }
    fun onLocation(v: String) = updateForm { it.copy(location = v) }
    fun onDescription(v: String) = updateForm { it.copy(description = v) }
    fun onReminderMinutes(v: Int?) = updateReminderChoice { it.copy(reminderMinutes = v, customReminderSelected = false) }
    fun selectCustomReminder() = updateReminderChoice {
        if (it.customReminderSelected) it else it.copy(
            customMinutesText = it.customMinutes.toString(),
            reminderMinutes = it.customMinutes,
            customReminderSelected = true,
        )
    }

    fun onCustomMinutes(value: String) {
        if (value.any { it !in '0'..'9' }) return
        val minutes = value.toIntOrNull()
        updateReminderChoice { it.copy(customMinutes = minutes ?: it.customMinutes, customMinutesText = value, reminderMinutes = minutes) }
    }
    fun onAllDayReminder(v: ReminderSpec?) = updateReminderChoice { it.copy(allDayReminder = v) }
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

    private fun buildRecurrence(s: FullEditorUiState): RruleEdit {
        if (s.keepOriginalRrule) return RruleEdit.KeepOriginal
        val base = s.preset ?: return RruleEdit.None
        val preset = when (s.end) {
            RecurrenceEnd.COUNT -> base.copy(count = s.count, until = null)
            RecurrenceEnd.UNTIL -> base.copy(count = null, until = s.until)
            RecurrenceEnd.NEVER -> base.copy(count = null, until = null)
        }
        return RruleEdit.Preset(preset)
    }

    fun draft(): EventDraft? {
        val s = _state.value
        return editorDraftOf(s, buildRecurrence(s))
    }

    fun save() {
        val s = _state.value
        if (s.loading || s.eventMissing || s.saving || s.deleting || !s.customReminderValid || !s.countValid || savedFlow.value != null) return
        val draft = editorDraftOf(s, buildRecurrence(s)) ?: run {
            _state.update { it.copy(error = if (it.title.isBlank()) "请输入标题" else "结束时间必须晚于开始时间") }
            return
        }
        val calendarId = s.calendarId ?: run { _state.update { it.copy(error = "请选择日历") }; return }
        _state.update { it.copy(saving = true, error = null) }
        viewModelScope.launch {
            runCatching {
                withContext(Dispatchers.IO) {
                    val base = openedEvent
                    if (!s.isNew) {
                        check(base != null && savedStateHandle.get<String>("eventBase") ==
                            base.calendarId + ":" + icsEditor.representationFingerprint(base.icalendarData)) {
                            "日程已变化，请复制修改后重新打开"
                        }
                    }
                    executeEditorSave(events, s, draft, calendarId, base).also {
                        mutationDispatcher.notifyChanged()
                    }
                }
            }.onSuccess { event ->
                _state.update { it.copy(saving = false, deleted = false) }
                savedFlow.value = event.id
            }.onFailure { e ->
                if (e is CancellationException) throw e
                _state.update { it.copy(saving = false, error = if (e is IllegalStateException) "日程可能已变化，请复制修改后重新打开" else "保存失败") }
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
                            mutationDispatcher.notifyChanged()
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

/**
 * 读取既有事件为编辑器初始状态（[FullEditorViewModel.initialize] 的纯逻辑，供 JVM 测试直接调用生产逻辑）。
 *
 * 提醒只回显能被单个控件**准确**表示的情形——恰好一条 DISPLAY 提醒且可映射为单条相对提醒；绝对提醒、`RELATED=END`、
 * 开始之后触发、子分钟 / 非整分钟、多条提醒一律置空（`reminderMinutes = null` / `customReminderSelected = false` /
 * `allDayReminder = null`），由摘要行显示「保留原提醒（N 个）」；绝不回落默认值谎称一个并不存在的提醒。
 */
internal fun initialEditorState(event: Event, icsEditor: IcsEditor, systemZone: ZoneId): FullEditorUiState {
    val idx = icsEditor.index(event.icalendarData, event.uid, systemZone)
    val parsedCalendar = parseCalendarOf(event, icsEditor, systemZone)
    val parsed = parsedCalendar?.mainEvent(event.uid)
    val zone = idx.timezoneId?.let { ResourceZoneResolver(parsedCalendar?.vtimezones.orEmpty()).resolve(it) } ?: systemZone
    val start = Instant.ofEpochMilli(idx.startEpochMs).atZone(zone)
    val end = Instant.ofEpochMilli(idx.endEpochMs).atZone(zone)
    val single = parsed?.displayAlarms.orEmpty().singleOrNull()
    val displayAlarmCount = parsed?.displayAlarms?.size ?: 0
    val preset = idx.rrule?.let { RecurrencePreset.fromRruleText(it) }
    // 定时：唯一 DISPLAY 提醒必须是「相对开始、无纳秒、非正时长且为整分钟」才映射为提前分钟数（0 = 准时）
    val timedMinutes = if (idx.isAllDay) null else single?.let { alarm ->
        (alarm.trigger as? AlarmTrigger.Relative)?.takeIf { it.relatedStart }?.let { t ->
            val secs = -t.duration.seconds
            if (t.duration.nano == 0 && secs >= 0L && secs % 60L == 0L && secs / 60L <= Int.MAX_VALUE) (secs / 60L).toInt() else null
        }
    }
    val customMinutes = timedMinutes?.takeIf { it !in ReminderOptions.TIMED_CHOICES_MINUTES }
    return FullEditorUiState(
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
        // 全天：仅唯一一条、相对开始且为整分钟（无纳秒）的 DISPLAY 提醒才折算为全天预设；绝对 / RELATED=END / 多条 / 含秒一律置空
        allDayReminder = if (idx.isAllDay && single != null) {
            (single.trigger as? AlarmTrigger.Relative)
                ?.takeIf { it.relatedStart && it.duration.nano == 0 && it.duration.seconds % 60L == 0L }
                ?.let { single.toAllDayReminder(start.toLocalDate()) }
        } else {
            null
        },
        location = idx.location ?: "",
        description = idx.description ?: "",
        preserveOriginalReminders = true,
        originalAlarmCount = displayAlarmCount,
    )
}

/** 解析事件的 iCalendar；解析失败按「没有可回显的提醒」处理。 */
private fun parseCalendarOf(event: Event, icsEditor: IcsEditor, systemZone: ZoneId): ParsedCalendar? =
    runCatching { icsEditor.parse(event.icalendarData, systemZone) }.getOrNull()

/**
 * 旧版 `loadExisting` 打开同一事件时写进表单的提醒回显值（见 [LegacyEditorReminderBaseline]）：定时事件取索引
 * `reminderMinutes`（多条 / 绝对提醒不置空，开始后触发为负数），不在预设内则选中自定义；全天事件只取首条 DISPLAY 提醒
 * 折算的全天预设。口径必须与旧版一致，否则 [restoreForm] 会把旧版写出的回显值误判成用户改动。
 */
internal fun legacyEditorReminderBaseline(event: Event, icsEditor: IcsEditor, systemZone: ZoneId): LegacyEditorReminderBaseline {
    val idx = icsEditor.index(event.icalendarData, event.uid, systemZone)
    val parsedCalendar = parseCalendarOf(event, icsEditor, systemZone)
    val firstAlarm = parsedCalendar?.mainEvent(event.uid)?.displayAlarms?.firstOrNull()
    val zone = idx.timezoneId?.let { ResourceZoneResolver(parsedCalendar?.vtimezones.orEmpty()).resolve(it) } ?: systemZone
    val start = Instant.ofEpochMilli(idx.startEpochMs).atZone(zone)
    val timedMinutes = if (idx.isAllDay) null else idx.reminderMinutes ?: firstAlarm?.let { ReminderOptions.DEFAULT_TIMED_MINUTES }
    val customMinutes = timedMinutes?.takeIf { it !in ReminderOptions.TIMED_CHOICES_MINUTES }
    return LegacyEditorReminderBaseline(
        allDay = idx.isAllDay,
        reminderMinutes = timedMinutes,
        customReminderSelected = customMinutes != null,
        customMinutes = customMinutes ?: DEFAULT_CUSTOM_MINUTES,
        allDayReminder = if (idx.isAllDay) firstAlarm?.toAllDayReminder(start.toLocalDate()) else null,
    )
}

/** 定时 / 全天起止。 */
private fun buildTiming(s: FullEditorUiState): EventTiming = if (s.allDay) {
    EventTiming.AllDay(s.startDate, s.endDate.plusDays(1))
} else {
    EventTiming.Timed(s.startInstant, s.endInstant, floating = s.floating)
}

/** 按控件选择构造提醒规格。 */
private fun buildReminders(s: FullEditorUiState): List<ReminderSpec> = if (s.allDay) {
    listOfNotNull(s.allDayReminder)
} else {
    listOfNotNull(s.reminderMinutes?.let { ReminderSpec.BeforeStart(it) })
}

/**
 * 由编辑器状态构造草稿（[FullEditorViewModel.draft] 的纯逻辑）：标题空白或时间非法返回 null（与 `save()` 的拦截一致）。
 * 「保留原提醒」时彻底跳过 [ReminderSpec] 构造——既有 VALARM 原样写回，负分钟 / 绝对提醒等无法映射的值不会在保存前抛出。
 */
internal fun editorDraftOf(s: FullEditorUiState, recurrence: RruleEdit): EventDraft? {
    val title = s.title.trim()
    if (title.isBlank()) return null
    if (!s.timeValid) return null
    return EventDraft(
        summary = title,
        timing = buildTiming(s),
        description = s.description.trim().ifBlank { null },
        location = s.location.trim().ifBlank { null },
        recurrence = recurrence,
        reminders = if (s.preserveOriginalReminders) emptyList() else buildReminders(s),
        preserveOriginalAlarms = s.preserveOriginalReminders,
    )
}

/** 实际落库（[FullEditorViewModel.save] 的写路径）：编辑 + 换日历在同一事务内完成，只重写一次 ical、只合并一次 outbox。 */
internal fun executeEditorSave(events: EventRepository, s: FullEditorUiState, draft: EventDraft, calendarId: String, expected: Event? = null): Event =
    if (s.isNew) events.create(calendarId, draft) else events.update(checkNotNull(s.eventId), draft, targetCalendarId = calendarId, expected = expected)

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
