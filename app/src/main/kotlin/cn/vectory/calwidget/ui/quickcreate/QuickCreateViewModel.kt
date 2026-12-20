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

/** 结束时间不晚于开始时间时的提示。 */
internal const val END_ORDER_MESSAGE = "结束时间须晚于开始时间"

data class QuickCreateUiState(
    val loading: Boolean = true,
    val title: String = "",
    val allDay: Boolean = false,
    val date: LocalDate,
    val time: LocalTime,
    val timeParser: QuickTimeInputParser = QuickTimeInputParser(time),
    /** 结束时间输入：开始时间输完后按默认时长预填，输入焦点自动跳到这里。 */
    val endParser: QuickTimeInputParser = QuickTimeInputParser(time.plusHours(1)),
    /** 拨盘正在编辑结束时间（否则编辑开始时间）。 */
    val editingEnd: Boolean = false,
    val allDayDuration: AllDayDurationOption,
    /** 提醒（null = 不提醒）：默认取自设置，切换全天时换成对应默认值。 */
    val reminder: ReminderSpec? = null,
    val calendars: List<Calendar> = emptyList(),
    val selectedCalendarId: String? = null,
    val keypadActive: Boolean = true,
    val error: String? = null,
    val errorSeq: Int = 0,
    val saving: Boolean = false,
    val defaultTimedReminderMinutes: Int? = ReminderOptions.DEFAULT_TIMED_MINUTES,
    val defaultAllDayReminder: ReminderSpec? = null,
    /** 开始时间输完后用来预填结束时间的默认时长。 */
    val defaultDuration: QuickDurationOption = QuickDurationOption.DEFAULT,
) {
    val candidates: List<Calendar> get() = calendars
    val selectedCalendar: Calendar? get() = candidates.firstOrNull { it.id == selectedCalendarId }
    val canSave: Boolean get() = !loading && !saving && selectedCalendar != null
    val startDateTime get() = date.atTime(time).atZone(ZoneId.systemDefault())
    /** 已确认的结束时间（未输完时取预填值）。 */
    val endTime: LocalTime get() = (endParser.confirm() as? QuickTimeInputParser.Confirm.Ok)?.time ?: time.plusHours(1)
    /** 结束不晚于开始视为跨到次日（与此前按时长推算的结果一致）。 */
    val endDateTime get() = (if (!endTime.isAfter(time)) date.plusDays(1) else date).atTime(endTime).atZone(ZoneId.systemDefault())
    /** 拨盘当前编辑的字段。 */
    val activeParser: QuickTimeInputParser get() = if (editingEnd) endParser else timeParser

    /** 保存 / 扩展前的校验：返回错误文案，null 表示通过。 */
    fun validationError(): String? {
        if (allDay) return null
        if (timeParser.confirm() !is QuickTimeInputParser.Confirm.Ok) return QuickTimeInputParser.INCOMPLETE_MESSAGE
        if (endParser.confirm() !is QuickTimeInputParser.Confirm.Ok) return QuickTimeInputParser.INCOMPLETE_MESSAGE
        if (endTime == time) return END_ORDER_MESSAGE
        return null
    }

    /** 校验通过时返回已确认起止时间的状态，否则 null。 */
    internal fun confirmedInput(): QuickCreateUiState? {
        if (validationError() != null) return null
        if (allDay) return this
        val start = (timeParser.confirm() as QuickTimeInputParser.Confirm.Ok).time
        return copy(time = start, endParser = endParser.copy(prefilled = endTime))
    }

    /**
     * 拨盘数字键作用于当前字段（开始或结束）。开始时间输满 4 位成为合法时间后，结束时间按默认时长预填、焦点跳到结束时间。
     * 被解析器忽略的按键（非法数字、缓冲已满）不改变任何状态——退格不经过这里，见 [withKeypadBackspace]。
     */
    fun withKeypadInput(next: QuickTimeInputParser): QuickCreateUiState {
        if (next == activeParser) return this
        if (editingEnd) {
            return copy(
                endParser = next,
                error = error.takeIf { it == QuickTimeInputParser.INCOMPLETE_MESSAGE && next.confirm() !is QuickTimeInputParser.Confirm.Ok },
            )
        }
        val confirmed = next.confirm() as? QuickTimeInputParser.Confirm.Ok
        val updated = copy(
            timeParser = next,
            time = confirmed?.time ?: time,
            error = error.takeIf { it == QuickTimeInputParser.INCOMPLETE_MESSAGE && confirmed == null },
        )
        // 开始时间变了：用户没有亲手输过结束时间时，结束时间按默认时长重新预填；输完（4 位）才把焦点跳到结束时间。
        // 开始时间被删成不完整时，自动预填的结束时间随之失效（显示「待补全」），用户亲手输入过的结束时间保持不变。
        // 「亲手输过」以缓冲里有无数字为准：待补全态的结束时间虽处于编辑态，但缓冲为空。
        val keepEnd = endParser.editing && endParser.buffer.isNotEmpty()
        return when {
            confirmed != null && !keepEnd -> updated.copy(
                endParser = QuickTimeInputParser(confirmed.time.plus(defaultDuration.duration)),
                editingEnd = next.editing,
            )
            confirmed == null && !keepEnd -> updated.copy(endParser = QuickTimeInputParser(endParser.prefilled, "", editing = true))
            else -> updated
        }
    }

    /**
     * 拨盘退格作用于当前字段。在结束时间上而已无可删的数字时（自动预填或已删空），直接清空开始时间并回到开始时间——
     * 这是快捷创建里唯一的清空方式（拨盘没有「清空」键）。按下的数字被忽略时不会走到这里。
     */
    fun withKeypadBackspace(): QuickCreateUiState {
        if (!editingEnd) return withKeypadInput(timeParser.onBackspace())
        if (endParser.buffer.isNotEmpty()) return withKeypadInput(endParser.onBackspace())
        return copy(
            editingEnd = false,
            timeParser = QuickTimeInputParser(timeParser.prefilled, "", editing = true),
            endParser = QuickTimeInputParser(endParser.prefilled, "", editing = true),
            error = error.takeIf { it != END_ORDER_MESSAGE },
        )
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

        internal fun initial(date: LocalDate, time: LocalTime, defaultDuration: QuickDurationOption = QuickDurationOption.DEFAULT) =
            QuickCreateUiState(
                date = date,
                time = time,
                defaultDuration = defaultDuration,
                endParser = QuickTimeInputParser(time.plus(defaultDuration.duration)),
                allDayDuration = AllDayDurationOption.DEFAULT,
            )

        /**
         * 新建事件且入口没有带时间：开始、结束都未输入（显示 `--:--`），由用户键入开始时间后再按默认时长预填结束。
         * [time] 只是个占位值，保存 / 扩展前会因未输完而被拒绝。
         */
        internal fun blank(date: LocalDate, defaultDuration: QuickDurationOption = QuickDurationOption.DEFAULT) = QuickCreateUiState(
            date = date,
            time = LocalTime.MIDNIGHT,
            defaultDuration = defaultDuration,
            timeParser = QuickTimeInputParser(LocalTime.MIDNIGHT, "", editing = true),
            endParser = QuickTimeInputParser(LocalTime.MIDNIGHT.plus(defaultDuration.duration), "", editing = true),
            allDayDuration = AllDayDurationOption.DEFAULT,
        )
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
    private val zone: ZoneId get() = ZoneId.systemDefault()
    private val sessionId = request.sessionId
    private val dateArg = request.date
    private val timeArg = request.time
    private val calendarArg = request.calendarId

    private val _state = MutableStateFlow(
        QuickCreateUiState.initial(LocalDate.now(zone), QuickCreateDefaults.AFTER_HOURS_START, QuickDurationOption.DEFAULT),
    )
    val state: StateFlow<QuickCreateUiState> = _state.asStateFlow()
    val saved = MutableStateFlow<String?>(null)
    val isSaving: Boolean get() = _state.value.saving

    init {
        viewModelScope.launch {
            val prefs = settings.settings.first()
            val all = withContext(Dispatchers.IO) { calendars.list() }
            // 只接收日程的集合才能作为候选：未来启用仅待办（todos_enabled = 1）的专用集合不得混入选择器，也不得被兜底选中。
            val editable = all.filter { it.isEventEditable }
            val now = ZonedDateTime.now(zone)
            val date = dateArg?.let { runCatching { LocalDate.parse(it) }.getOrNull() } ?: now.toLocalDate()
            val presetTime = timeArg?.let { runCatching { LocalTime.parse(it) }.getOrNull() }
            val start = quickCreateStart(now, date, presetTime)
            val restored = savedStateHandle.get<Bundle>(QuickCreateHost.DRAFT)
            val restoredTime = restored?.getString("time")?.let(LocalTime::parse) ?: start.toLocalTime()
            val prefilled = restored?.getString("prefilled")?.let(LocalTime::parse) ?: start.toLocalTime()
            // 新建事件不预填开始时间：只有带时间的入口或恢复草稿时才有预填值，其余情况开始 / 结束都从「--:--」开始由用户输入。
            val blank = if (restored == null && presetTime == null) QuickCreateUiState.blank(start.toLocalDate(), prefs.defaultDuration) else null
            val selected = editable.firstOrNull { it.id == calendarArg } ?: editable.firstOrNull { it.id == prefs.defaultCalendarId } ?: editable.firstOrNull()
            _state.update {
                it.copy(
                    loading = false,
                    title = restored?.getString("title").orEmpty(),
                    error = restored?.getString("error"),
                    date = restored?.getString("date")?.let(LocalDate::parse) ?: start.toLocalDate(),
                    time = blank?.time ?: restoredTime,
                    timeParser = blank?.timeParser
                        ?: QuickTimeInputParser(prefilled, restored?.getString("digits").orEmpty(), restored?.getBoolean("editing") == true),
                    allDay = restored?.getBoolean("allDay") == true,
                    endParser = blank?.endParser ?: QuickTimeInputParser(
                        restored?.getString("endPrefilled")?.let(LocalTime::parse) ?: start.toLocalTime().plus(prefs.defaultDuration.duration),
                        restored?.getString("endDigits").orEmpty(), restored?.getBoolean("endEditing") == true,
                    ),
                    editingEnd = restored?.getBoolean("editingEnd") == true,
                    defaultDuration = prefs.defaultDuration,
                    reminder = restored?.getString("reminder")?.let { parseReminder(it) }
                        ?: if (restored?.getBoolean("allDay") == true) prefs.allDayReminder else prefs.timedReminderMinutes?.let { ReminderSpec.BeforeStart(it) },
                    allDayDuration = AllDayDurationOption.entries.firstOrNull { it.name == restored?.getString("allDayDuration") } ?: prefs.defaultAllDayDuration,
                    keypadActive = true,
                    calendars = editable,
                    selectedCalendarId = restored?.getString("calendar")?.takeIf { id -> editable.any { it.id == id } } ?: selected?.id,
                    defaultTimedReminderMinutes = prefs.timedReminderMinutes,
                    defaultAllDayReminder = prefs.allDayReminder,
                )
            }
        }
    }

    fun onTitleChange(value: String) = updateDraft { if (it.title == value) it else it.copy(title = value, error = it.timeError) }
    /** 切换全天：提醒换成对应默认值（定时 → 提前 N 分钟，全天 → 当天 09:00 / 前一天 21:00 / 不提醒）。 */
    fun onAllDayChange(value: Boolean) = updateDraft {
        if (it.allDay == value) it else it.copy(
            allDay = value, error = null,
            reminder = if (value) it.defaultAllDayReminder else it.defaultTimedReminderMinutes?.let { m -> ReminderSpec.BeforeStart(m) },
        )
    }
    fun onReminderChange(value: ReminderSpec?) = updateDraft { if (it.reminder == value) it else it.copy(reminder = value) }
    /** 点时间预览的结束时间：拨盘改为编辑结束时间。 */
    fun onEditEnd() = setKeypadActive(active = true, editingEnd = true)
    /** 点时间预览的开始时间：拨盘改为编辑开始时间。 */
    fun onEditStart() = setKeypadActive(active = true, editingEnd = false)

    fun onDateChange(value: LocalDate) = updateDraft { if (it.date == value) it else it.copy(date = value, error = it.timeError) }
    fun onAllDayDurationChange(value: AllDayDurationOption) = updateDraft { it.copy(allDayDuration = value) }
    fun onCalendarChange(id: String) = updateDraft { if (it.selectedCalendarId == id) it else it.copy(selectedCalendarId = id, error = it.timeError) }

    private val QuickCreateUiState.timeError get() = error.takeIf { it == QuickTimeInputParser.INCOMPLETE_MESSAGE }

    fun setKeypadActive(active: Boolean, editingEnd: Boolean? = null) = updateDraft {
        it.copy(keypadActive = active, editingEnd = editingEnd ?: it.editingEnd)
    }
    fun onKeypadBackspace() = updateDraft { it.withKeypadBackspace() }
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
            "time" to state.time.toString(), "allDayDuration" to state.allDayDuration.name,
            "calendar" to state.selectedCalendarId, "prefilled" to state.timeParser.prefilled.toString(),
            "digits" to state.timeParser.buffer, "editing" to state.timeParser.editing,
            "endPrefilled" to state.endParser.prefilled.toString(), "endDigits" to state.endParser.buffer,
            "endEditing" to state.endParser.editing, "editingEnd" to state.editingEnd,
            "reminder" to state.reminder?.let(::formatReminder), "error" to state.error,
        )
        _state.value = state
    }

    private fun buildDraft(s: QuickCreateUiState, summary: String): EventDraft {
        val timing = if (s.allDay) {
            EventTiming.AllDay(s.date, s.date.plusDays(s.allDayDuration.days))
        } else {
            EventTiming.Timed(s.startDateTime.toInstant(), s.endDateTime.toInstant())
        }
        return EventDraft(summary = summary, timing = timing, reminders = s.reminder?.let { listOf(it) } ?: emptyList())
    }

    fun save() {
        val s = _state.value
        if (s.loading || s.saving || saved.value != null) return
        s.validationError()?.let { return showError(it) }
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
        s.validationError()?.let { showError(it); return null }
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

/**
 * 快捷创建的起点：带时间的入口（深链、挂件）用传入的时间；没有传入时间时只取日期，
 * 开始时间不预填、留给用户输入（此前会预填下一个半点）。
 */
internal fun quickCreateStart(now: ZonedDateTime, date: LocalDate, time: LocalTime?): ZonedDateTime =
    if (time != null) QuickCreateDefaults.fromCell(date, time, now.zone) else date.atStartOfDay(now.zone)

/** 草稿里的提醒编码：`none` / `before:N` / `allday:offset:HH:mm`。 */
internal fun formatReminder(spec: ReminderSpec?): String = when (spec) {
    null -> "none"
    is ReminderSpec.BeforeStart -> "before:${spec.minutes}"
    is ReminderSpec.AllDayAt -> "allday:${spec.dayOffset}:%02d%02d".format(spec.time.hour, spec.time.minute)
}

internal fun parseReminder(text: String): ReminderSpec? {
    val parts = text.split(':')
    return when (parts.first()) {
        "none" -> null
        "before" -> parts.getOrNull(1)?.toIntOrNull()?.let { ReminderSpec.BeforeStart(it) }
        "allday" -> {
            val t = parts.getOrNull(2) ?: return null
            if (t.length != 4) return null
            ReminderSpec.AllDayAt(parts.getOrNull(1)?.toIntOrNull() ?: return null, LocalTime.of(t.substring(0, 2).toInt(), t.substring(2).toInt()))
        }
        else -> null
    }
}
