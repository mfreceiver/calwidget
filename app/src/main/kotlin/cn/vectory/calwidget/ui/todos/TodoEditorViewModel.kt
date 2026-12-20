package cn.vectory.calwidget.ui.todos

import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import cn.vectory.calwidget.core.caldav.HrefNormalizer
import cn.vectory.calwidget.core.ical.VTodoDraft
import cn.vectory.calwidget.core.ical.VTodoEditor
import cn.vectory.calwidget.core.ical.VTodoReminder
import cn.vectory.calwidget.core.ical.VTodoTime
import cn.vectory.calwidget.core.model.Calendar
import cn.vectory.calwidget.core.model.RecurrencePreset
import cn.vectory.calwidget.core.storage.CalendarRepository
import cn.vectory.calwidget.core.storage.SqlDatabase
import cn.vectory.calwidget.core.storage.TodoOutboxRepository
import cn.vectory.calwidget.core.storage.TodoRecurrenceOpRepository
import cn.vectory.calwidget.core.storage.TodoRecord
import cn.vectory.calwidget.core.storage.TodoRepository
import cn.vectory.calwidget.core.sync.toTodoFields
import cn.vectory.calwidget.data.settings.SettingsRepository
import cn.vectory.calwidget.di.SuiteMutationDispatcher
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.util.UUID
import javax.inject.Inject

/** 截止日期模式。 */
enum class TodoDueMode(val label: String) {
    NONE("无截止日期"),
    ALL_DAY("全天日期"),
    DATE_TIME("精确日期时间"),
}

/** 重复频率选项。 */
enum class TodoRepeatFreq(val label: String) {
    NONE("不重复"),
    DAILY("每天"),
    WEEKLY("每周"),
    MONTHLY("每月"),
    YEARLY("每年"),
}

/** 重复结束条件。 */
enum class TodoRepeatEnd(val label: String) {
    NEVER("永不"),
    COUNT("次数"),
    UNTIL("截止日期"),
}

/** 提醒快捷选项（覆盖无 / 准时 / 提前 10 分钟 / 30 分钟 / 1 小时 / 1 天）。 */
enum class TodoReminderOption(val label: String, val minutesBeforeDue: Int?) {
    NONE("无", null),
    AT_TIME("准时", 0),
    MIN_10("提前 10 分钟", 10),
    MIN_30("提前 30 分钟", 30),
    HOUR_1("提前 1 小时", 60),
    DAY_1("提前 1 天", 1440),
    ;

    companion object {
        fun fromMinutes(minutes: Int?): TodoReminderOption? = when (minutes) {
            null -> NONE
            0 -> AT_TIME
            10 -> MIN_10
            30 -> MIN_30
            60 -> HOUR_1
            1440 -> DAY_1
            else -> null
        }
    }
}

/** 父任务下拉候选项。 */
data class ParentCandidate(
    val uid: String,
    val summary: String,
)

/** 待办完整编辑表单状态。 */
data class TodoEditorUiState(
    val loading: Boolean = true,
    val initialized: Boolean = false,
    val todoId: String? = null,
    val todoUid: String? = null,
    val originalCalendarId: String? = null,
    val originalStatus: String = "NEEDS-ACTION",
    val originalPercentComplete: Int? = null,
    val originalCompletedAtMs: Long? = null,
    val originalDurationSpec: String? = null,
    val originalDtStart: VTodoTime? = null,
    val originalDue: VTodoTime? = null,
    val originalPriorityRaw: Int = 0,
    val priorityModified: Boolean = false,
    val originalRruleText: String? = null,
    val keepOriginalRrule: Boolean = false,
    val preserveOriginalAlarms: Boolean = false,
    val dueModified: Boolean = false,
    val missing: Boolean = false,
    val quarantinedReason: String? = null,
    val isReadonlyCalendar: Boolean = false,
    val hasActiveParentOrChild: Boolean = false,
    val hasActiveRecurrenceOp: Boolean = false,
    val title: String = "",
    val description: String = "",
    val calendarId: String? = null,
    val calendars: List<Calendar> = emptyList(),
    val dueMode: TodoDueMode = TodoDueMode.NONE,
    val dueDate: LocalDate = LocalDate.now(),
    val dueTime: LocalTime = LocalTime.of(18, 0),
    val priority: TodoPriorityLevel = TodoPriorityLevel.NONE,
    val parentUid: String? = null,
    val parentCandidates: List<ParentCandidate> = emptyList(),
    val repeatFreq: TodoRepeatFreq = TodoRepeatFreq.NONE,
    val repeatDays: Set<DayOfWeek> = setOf(LocalDate.now().dayOfWeek),
    val repeatEnd: TodoRepeatEnd = TodoRepeatEnd.NEVER,
    val repeatCountText: String = "5",
    val repeatUntil: LocalDate = LocalDate.now().plusMonths(3),
    val reminder: TodoReminderOption = TodoReminderOption.NONE,
    val saving: Boolean = false,
    val saved: Boolean = false,
    val error: String? = null,
    val zone: ZoneId = ZoneId.systemDefault(),
) {
    val isNew: Boolean get() = todoId == null

    val isEditable: Boolean
        get() = !loading && !missing && quarantinedReason == null && !isReadonlyCalendar

    val repeatCountValid: Boolean
        get() = keepOriginalRrule ||
            repeatFreq == TodoRepeatFreq.NONE ||
            repeatEnd != TodoRepeatEnd.COUNT ||
            repeatCountText.toIntOrNull()?.let { it in 1..999 } == true

    val weeklyDaysValid: Boolean
        get() = keepOriginalRrule || repeatFreq != TodoRepeatFreq.WEEKLY || repeatDays.isNotEmpty()

    val canSwitchCalendar: Boolean
        get() = isNew || (!hasActiveParentOrChild && !hasActiveRecurrenceOp)

    val canEditRrule: Boolean
        get() = !hasActiveRecurrenceOp

    val canSave: Boolean
        get() = isEditable &&
            !saving &&
            title.isNotBlank() &&
            calendarId != null &&
            repeatCountValid &&
            weeklyDaysValid
}

@HiltViewModel
class TodoEditorViewModel @Inject constructor(
    private val db: SqlDatabase,
    @Suppress("unused") private val settingsRepository: SettingsRepository,
    private val mutationDispatcher: SuiteMutationDispatcher,
) : ViewModel() {

    private val calendars = CalendarRepository(db)
    private val todos = TodoRepository(db)
    private val outbox = TodoOutboxRepository(db)
    private val recurrenceOps = TodoRecurrenceOpRepository(db)
    private val editor = VTodoEditor()

    private val _state = MutableStateFlow(TodoEditorUiState())
    val state: StateFlow<TodoEditorUiState> = _state.asStateFlow()

    private var existingRecord: TodoRecord? = null

    /** 初始化编辑器（仅首次执行，旋转或重组时保留已编辑草稿）。 */
    fun initialize(todoId: String?) {
        val isCreate = todoId.isNullOrBlank() || todoId == "new"
        if (_state.value.initialized) return
        viewModelScope.launch {
            val zone = ZoneId.systemDefault()
            val result = withContext(Dispatchers.IO) {
                val allCalendars = calendars.list()
                val editableCalendars = allCalendars.filter { it.todosEnabled && !it.isReadonly }
                if (isCreate) {
                    val defaultCal = editableCalendars.firstOrNull { it.isVisible } ?: editableCalendars.firstOrNull()
                    val parentCandidates = defaultCal?.let { loadParentCandidates(it.id, null) }.orEmpty()
                    InitResult.Create(editableCalendars, defaultCal?.id, parentCandidates)
                } else {
                    val record = todos.get(todoId) ?: return@withContext InitResult.Missing
                    val cal = allCalendars.firstOrNull { it.id == record.calendarId }
                    val hasRelation = todos.hasActiveParentOrChild(record.calendarId, record.uid, record.parentUid)
                    val hasActiveOp = recurrenceOps.hasActiveOp(record.id)
                    val parentCandidates = loadParentCandidates(record.calendarId, record.uid)
                    val parsed = editor.parse(record.icalendarData, record.uid, zone)
                    InitResult.Edit(
                        record = record,
                        calendar = cal,
                        editableCalendars = editableCalendars,
                        hasActiveRelation = hasRelation,
                        hasActiveRecurrenceOp = hasActiveOp,
                        parentCandidates = parentCandidates,
                        parsedDtStart = parsed?.dtStart?.let { toVTodoTime(it, zone) },
                        parsedDue = parsed?.due?.let { toVTodoTime(it, zone) },
                    )
                }
            }

            when (result) {
                InitResult.Missing -> {
                    _state.update { it.copy(loading = false, initialized = true, missing = true, zone = zone) }
                }
                is InitResult.Create -> {
                    _state.update {
                        it.copy(
                            loading = false,
                            initialized = true,
                            calendars = result.editableCalendars,
                            calendarId = result.defaultCalendarId,
                            parentCandidates = result.parentCandidates,
                            error = if (result.editableCalendars.isEmpty()) "当前没有可编辑的待办清单，请先在设置中启用" else null,
                            zone = zone,
                        )
                    }
                }
                is InitResult.Edit -> {
                    val rec = result.record
                    val dueMode: TodoDueMode
                    val dueDate: LocalDate
                    val dueTime: LocalTime
                    when {
                        rec.dueIsAllDay -> {
                            dueMode = TodoDueMode.ALL_DAY
                            dueDate = parseLocalDateSafely(rec.dueDate)
                                ?: rec.effectiveDueEpochMs?.let { Instant.ofEpochMilli(it).atZone(zone).toLocalDate() }
                                ?: LocalDate.now()
                            dueTime = LocalTime.of(18, 0)
                        }
                        rec.effectiveDueEpochMs != null -> {
                            val zdt = Instant.ofEpochMilli(rec.effectiveDueEpochMs!!).atZone(zone)
                            dueMode = TodoDueMode.DATE_TIME
                            dueDate = zdt.toLocalDate()
                            dueTime = zdt.toLocalTime().withSecond(0).withNano(0)
                        }
                        else -> {
                            dueMode = TodoDueMode.NONE
                            dueDate = LocalDate.now()
                            dueTime = LocalTime.of(18, 0)
                        }
                    }

                    val rruleText = rec.rrule?.takeIf { it.isNotBlank() }
                    val parsedPreset = rruleText?.let { RecurrencePreset.fromRruleText(it) }
                    val repeatFreq: TodoRepeatFreq
                    val repeatDays: Set<DayOfWeek>
                    val repeatEnd: TodoRepeatEnd
                    val repeatCountText: String
                    val repeatUntil: LocalDate
                    val keepOriginalRrule: Boolean
                    when {
                        rruleText == null -> {
                            repeatFreq = TodoRepeatFreq.NONE
                            repeatDays = setOf(dueDate.dayOfWeek)
                            repeatEnd = TodoRepeatEnd.NEVER
                            repeatCountText = "5"
                            repeatUntil = dueDate.plusMonths(3)
                            keepOriginalRrule = false
                        }
                        parsedPreset == null || parsedPreset.interval != 1 -> {
                            repeatFreq = TodoRepeatFreq.NONE
                            repeatDays = setOf(dueDate.dayOfWeek)
                            repeatEnd = TodoRepeatEnd.NEVER
                            repeatCountText = "5"
                            repeatUntil = dueDate.plusMonths(3)
                            keepOriginalRrule = true
                        }
                        else -> {
                            repeatFreq = when (parsedPreset.freq) {
                                RecurrencePreset.Freq.DAILY -> TodoRepeatFreq.DAILY
                                RecurrencePreset.Freq.WEEKLY -> TodoRepeatFreq.WEEKLY
                                RecurrencePreset.Freq.MONTHLY -> TodoRepeatFreq.MONTHLY
                                RecurrencePreset.Freq.YEARLY -> TodoRepeatFreq.YEARLY
                            }
                            repeatDays = if (parsedPreset.byDay.isNotEmpty()) parsedPreset.byDay.toSet() else setOf(dueDate.dayOfWeek)
                            repeatEnd = when {
                                parsedPreset.count != null -> TodoRepeatEnd.COUNT
                                parsedPreset.until != null -> TodoRepeatEnd.UNTIL
                                else -> TodoRepeatEnd.NEVER
                            }
                            repeatCountText = parsedPreset.count?.toString() ?: "5"
                            repeatUntil = parsedPreset.until ?: dueDate.plusMonths(3)
                            keepOriginalRrule = false
                        }
                    }

                    val matchedReminder = TodoReminderOption.fromMinutes(rec.reminderMinutes) ?: TodoReminderOption.NONE
                    val allChoices = if (result.calendar != null && result.editableCalendars.none { it.id == result.calendar.id }) {
                        listOf(result.calendar) + result.editableCalendars
                    } else {
                        result.editableCalendars
                    }
                    existingRecord = rec
                    _state.update {
                        it.copy(
                            loading = false,
                            initialized = true,
                            todoId = rec.id,
                            todoUid = rec.uid,
                            originalCalendarId = rec.calendarId,
                            originalStatus = rec.status,
                            originalPercentComplete = rec.percentComplete,
                            originalCompletedAtMs = rec.completedAtMs,
                            originalDurationSpec = rec.durationSpec,
                            originalDtStart = result.parsedDtStart,
                            originalDue = result.parsedDue,
                            originalPriorityRaw = rec.priority,
                            priorityModified = false,
                            originalRruleText = rruleText,
                            keepOriginalRrule = keepOriginalRrule,
                            preserveOriginalAlarms = true,
                            dueModified = false,
                            quarantinedReason = rec.quarantineReason,
                            isReadonlyCalendar = result.calendar?.isReadonly == true,
                            hasActiveParentOrChild = result.hasActiveRelation,
                            hasActiveRecurrenceOp = result.hasActiveRecurrenceOp,
                            title = rec.summary,
                            description = rec.description.orEmpty(),
                            calendarId = rec.calendarId,
                            calendars = allChoices,
                            dueMode = dueMode,
                            dueDate = dueDate,
                            dueTime = dueTime,
                            priority = TodoPriorityLevel.fromRfc(rec.priority),
                            parentUid = rec.parentUid,
                            parentCandidates = result.parentCandidates,
                            repeatFreq = repeatFreq,
                            repeatDays = repeatDays,
                            repeatEnd = repeatEnd,
                            repeatCountText = repeatCountText,
                            repeatUntil = repeatUntil,
                            reminder = matchedReminder,
                            zone = zone,
                        )
                    }
                }
            }
        }
    }

    fun onTitleChange(value: String) {
        _state.update { it.copy(title = value, error = null) }
    }

    fun onDescriptionChange(value: String) {
        _state.update { it.copy(description = value) }
    }

    fun onCalendarChange(nextCalendarId: String) {
        val current = _state.value
        if (nextCalendarId == current.calendarId) return
        if (!current.canSwitchCalendar) {
            val hint = if (current.hasActiveParentOrChild) {
                "存在子任务或父任务关联，请先解除关联后再切换清单"
            } else {
                "该重复任务有未收敛的推进操作，暂不支持切换清单"
            }
            _state.update { it.copy(error = hint) }
            return
        }
        _state.update { it.copy(calendarId = nextCalendarId, parentUid = null, error = null) }
        viewModelScope.launch {
            val candidates = withContext(Dispatchers.IO) {
                loadParentCandidates(nextCalendarId, current.todoUid)
            }
            _state.update { it.copy(parentCandidates = candidates) }
        }
    }

    fun onDueModeChange(mode: TodoDueMode) {
        _state.update { it.copy(dueMode = mode, dueModified = true, preserveOriginalAlarms = false, error = null) }
    }

    fun onDueDateChange(date: LocalDate) {
        _state.update { current ->
            current.copy(
                dueDate = date,
                dueModified = true,
                repeatDays = if (current.repeatDays.isEmpty()) setOf(date.dayOfWeek) else current.repeatDays,
                error = null,
            )
        }
    }

    fun onDueTimeChange(time: LocalTime) {
        _state.update { it.copy(dueTime = time, dueModified = true, error = null) }
    }

    fun onPriorityChange(level: TodoPriorityLevel) {
        _state.update { it.copy(priority = level, priorityModified = true) }
    }

    fun onParentUidChange(parentUid: String?) {
        _state.update { it.copy(parentUid = parentUid, error = null) }
    }

    fun onRepeatFreqChange(freq: TodoRepeatFreq) {
        val current = _state.value
        if (!current.canEditRrule) return
        _state.update { s ->
            s.copy(
                repeatFreq = freq,
                keepOriginalRrule = false,
                repeatDays = if (freq == TodoRepeatFreq.WEEKLY && s.repeatDays.isEmpty()) setOf(s.dueDate.dayOfWeek) else s.repeatDays,
                error = null,
            )
        }
    }

    fun onToggleRepeatDay(day: DayOfWeek) {
        if (!_state.value.canEditRrule) return
        _state.update { s ->
            val next = if (day in s.repeatDays) s.repeatDays - day else s.repeatDays + day
            s.copy(repeatDays = next, keepOriginalRrule = false, error = null)
        }
    }

    fun onRepeatEndChange(end: TodoRepeatEnd) {
        if (!_state.value.canEditRrule) return
        _state.update { it.copy(repeatEnd = end, keepOriginalRrule = false, error = null) }
    }

    fun onRepeatCountChange(text: String) {
        if (!_state.value.canEditRrule) return
        val filtered = text.filter { it.isDigit() }.take(3)
        _state.update { it.copy(repeatCountText = filtered, keepOriginalRrule = false, error = null) }
    }

    fun onRepeatUntilChange(date: LocalDate) {
        if (!_state.value.canEditRrule) return
        _state.update { it.copy(repeatUntil = date, keepOriginalRrule = false, error = null) }
    }

    fun onReminderChange(option: TodoReminderOption) {
        _state.update { it.copy(reminder = option, preserveOriginalAlarms = false) }
    }

    fun save() {
        val s = _state.value
        if (!s.canSave || s.saving) return
        val trimmedTitle = s.title.trim()
        if (trimmedTitle.isEmpty()) {
            _state.update { it.copy(error = "请输入待办标题") }
            return
        }
        val targetCalendarId = s.calendarId ?: return
        _state.update { it.copy(saving = true, error = null) }

        viewModelScope.launch {
            val outcome = withContext(Dispatchers.IO) {
                try {
                    val cal = calendars.get(targetCalendarId)
                        ?: return@withContext SaveResult.Failed("所选待办清单不存在")
                    if (cal.isReadonly) {
                        return@withContext SaveResult.Failed("所选待办清单为只读，无法保存")
                    }
                    val now = Instant.now()
                    val zone = s.zone
                    val rruleText = buildRruleText(s)
                    val draft = buildTodoSaveDraft(s, trimmedTitle, rruleText)

                    if (s.isNew) {
                        val uid = UUID.randomUUID().toString()
                        val targetHref = buildTargetHref(cal, uid)
                        val ics = editor.create(draft, uid, now, zone)
                        val index = editor.index(ics, uid, zone)
                        todos.insertLocal(
                            calendarId = cal.id,
                            uid = uid,
                            targetHref = targetHref,
                            icalendarData = ics,
                            fields = index.toTodoFields(),
                        )
                    } else {
                        val existing = existingRecord ?: todos.get(s.todoId!!)
                            ?: return@withContext SaveResult.Failed("待办已不存在")
                        val isMoving = targetCalendarId != existing.calendarId
                        val rruleChanged = !s.hasActiveRecurrenceOp && rruleText != existing.rrule
                        val ics = editor.update(existing.icalendarData, existing.uid, draft, now, zone)
                        val index = editor.index(ics, existing.uid, zone)
                        val nextHref = if (isMoving) {
                            val moveUid = existing.uid ?: UUID.randomUUID().toString()
                            buildTargetHref(cal, moveUid)
                        } else {
                            null
                        }
                        todos.updateLocal(
                            id = existing.id,
                            icalendarData = ics,
                            fields = index.toTodoFields(),
                            targetCalendarId = if (isMoving) targetCalendarId else null,
                            targetHref = nextHref,
                            rruleChanged = rruleChanged,
                        )
                    }
                    SaveResult.Success
                } catch (e: CancellationException) {
                    throw e
                } catch (e: IllegalStateException) {
                    Log.w(TAG, "保存待办状态冲突", e)
                    SaveResult.Failed(e.message ?: "当前状态不允许保存")
                } catch (e: IllegalArgumentException) {
                    Log.w(TAG, "保存待办参数错误", e)
                    SaveResult.Failed(e.message ?: "表单内容无效，请检查后重试")
                } catch (e: NoSuchElementException) {
                    Log.w(TAG, "待办或集合不存在", e)
                    SaveResult.Failed(e.message ?: "目标待办不存在")
                }
            }

            when (outcome) {
                SaveResult.Success -> {
                    mutationDispatcher.notifyChanged()
                    _state.update { it.copy(saving = false, saved = true) }
                }
                is SaveResult.Failed -> {
                    _state.update { it.copy(saving = false, error = outcome.message) }
                }
            }
        }
    }

    private fun buildRruleText(s: TodoEditorUiState): String? {
        if (s.hasActiveRecurrenceOp) return s.originalRruleText
        if (s.keepOriginalRrule) return s.originalRruleText
        val freq = when (s.repeatFreq) {
            TodoRepeatFreq.NONE -> return null
            TodoRepeatFreq.DAILY -> RecurrencePreset.Freq.DAILY
            TodoRepeatFreq.WEEKLY -> RecurrencePreset.Freq.WEEKLY
            TodoRepeatFreq.MONTHLY -> RecurrencePreset.Freq.MONTHLY
            TodoRepeatFreq.YEARLY -> RecurrencePreset.Freq.YEARLY
        }
        val byDay = if (freq == RecurrencePreset.Freq.WEEKLY) {
            s.repeatDays.sortedBy { it.value }
        } else {
            emptyList()
        }
        val count = if (s.repeatEnd == TodoRepeatEnd.COUNT) s.repeatCountText.toIntOrNull() else null
        val until = if (s.repeatEnd == TodoRepeatEnd.UNTIL) s.repeatUntil else null
        val preset = RecurrencePreset(
            freq = freq,
            interval = 1,
            byDay = byDay,
            count = count,
            until = until,
        )
        return preset.toRruleText(allDay = s.dueMode == TodoDueMode.ALL_DAY)
    }

    private fun keepCompatibleDtStart(
        originalDtStart: VTodoTime?,
        newDue: VTodoTime?,
        zone: ZoneId,
    ): VTodoTime? {
        if (originalDtStart == null || newDue == null) return originalDtStart
        val startInstant = when (originalDtStart) {
            is VTodoTime.AllDay -> originalDtStart.date.atStartOfDay(zone).toInstant()
            is VTodoTime.InstantTime -> originalDtStart.instant
        }
        val dueInstant = when (newDue) {
            is VTodoTime.AllDay -> newDue.date.atStartOfDay(zone).toInstant()
            is VTodoTime.InstantTime -> newDue.instant
        }
        val invalid = if (originalDtStart is VTodoTime.AllDay && newDue is VTodoTime.AllDay) {
            newDue.date.isBefore(originalDtStart.date)
        } else {
            dueInstant.isBefore(startInstant)
        }
        return if (invalid) newDue else originalDtStart
    }

    private fun loadParentCandidates(calendarId: String, currentUid: String?): List<ParentCandidate> {
        val list = todos.listByCalendar(calendarId, includeDeleted = false)
        return list.mapNotNull { candidate ->
            val candidateUid = candidate.uid?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            if (candidate.isCompletedOrCancelled() || candidate.isQuarantined) return@mapNotNull null
            if (currentUid != null) {
                if (candidateUid == currentUid) return@mapNotNull null
                if (todos.wouldCreateParentCycle(calendarId, currentUid, candidateUid)) return@mapNotNull null
            }
            ParentCandidate(
                uid = candidateUid,
                summary = candidate.summary.ifBlank { "(无标题)" },
            )
        }
    }

    private fun buildTargetHref(calendar: Calendar, uid: String): String {
        val folderPath = HrefNormalizer.canonicalize(calendar.remoteUrl, calendar.remoteUrl)
            ?: throw IllegalStateException("所属清单路径无效")
        return HrefNormalizer.canonicalizeSegmentPath(calendar.remoteUrl, folderPath, "$uid.ics")
            ?: "${folderPath.trimEnd('/')}/$uid.ics"
    }

    private sealed interface InitResult {
        data object Missing : InitResult
        data class Create(
            val editableCalendars: List<Calendar>,
            val defaultCalendarId: String?,
            val parentCandidates: List<ParentCandidate>,
        ) : InitResult

        data class Edit(
            val record: TodoRecord,
            val calendar: Calendar?,
            val editableCalendars: List<Calendar>,
            val hasActiveRelation: Boolean,
            val hasActiveRecurrenceOp: Boolean,
            val parentCandidates: List<ParentCandidate>,
            val parsedDtStart: VTodoTime?,
            val parsedDue: VTodoTime?,
        ) : InitResult
    }

    private fun toVTodoTime(
        dt: cn.vectory.calwidget.core.ical.IcsDateTime,
        zone: ZoneId,
    ): VTodoTime = if (dt.isDateOnly) {
        VTodoTime.AllDay(dt.localDate)
    } else {
        val targetZone = when {
            dt.isUtc -> ZoneId.of("UTC")
            dt.tzid != null -> try {
                ZoneId.of(dt.tzid)
            } catch (_: java.time.DateTimeException) {
                zone
            }
            else -> zone
        }
        VTodoTime.InstantTime(
            instant = dt.localDateTime.atZone(targetZone).toInstant(),
            floating = !dt.isUtc && dt.tzid == null,
            tzid = dt.tzid,
        )
    }

    private sealed interface SaveResult {
        data object Success : SaveResult
        data class Failed(val message: String) : SaveResult
    }

    private companion object {
        const val TAG = "CalWidgetTodoEditor"
    }
}

/** 生产保存草稿构造（供 [TodoEditorViewModel.save] 与单测共用）：未改截止时置 [VTodoDraft.preserveOriginalTemporal]，未改优先级时保留原 RFC 数值。 */
internal fun buildTodoSaveDraft(
    s: TodoEditorUiState,
    trimmedTitle: String,
    rruleText: String?,
): VTodoDraft {
    val zone = s.zone
    val isAllDay = s.dueMode == TodoDueMode.ALL_DAY
    val preserveTemporal = !s.isNew && !s.dueModified
    val dueTimeValue: VTodoTime?
    val durationValue: String?
    val dtStartValue: VTodoTime?

    if (preserveTemporal) {
        dueTimeValue = null
        durationValue = null
        dtStartValue = null
    } else {
        durationValue = null
        dueTimeValue = when (s.dueMode) {
            TodoDueMode.NONE -> null
            TodoDueMode.ALL_DAY -> VTodoTime.AllDay(s.dueDate)
            TodoDueMode.DATE_TIME -> VTodoTime.InstantTime(
                instant = s.dueDate.atTime(s.dueTime).atZone(zone).toInstant(),
                floating = false,
                tzid = null,
            )
        }
        dtStartValue = when {
            s.isNew && !rruleText.isNullOrBlank() && dueTimeValue != null -> dueTimeValue
            !s.isNew && !rruleText.isNullOrBlank() && s.originalDtStart == null && dueTimeValue != null -> dueTimeValue
            !s.isNew -> keepCompatibleDtStartForSave(s.originalDtStart, dueTimeValue, zone)
            else -> null
        }
    }

    val reminders: List<VTodoReminder> = if (s.dueMode == TodoDueMode.NONE) {
        emptyList()
    } else {
        s.reminder.minutesBeforeDue?.let { mins ->
            if (isAllDay && mins == 0) {
                listOf(VTodoReminder.AllDayAt(0, LocalTime.of(9, 0)))
            } else {
                listOf(VTodoReminder.BeforeDue(mins))
            }
        }.orEmpty()
    }

    return VTodoDraft(
        summary = trimmedTitle,
        description = s.description.trim().takeIf { it.isNotEmpty() },
        status = if (s.isNew) "NEEDS-ACTION" else s.originalStatus,
        percentComplete = if (s.isNew) null else s.originalPercentComplete,
        priority = if (!s.isNew && !s.priorityModified) s.originalPriorityRaw else s.priority.storedValue,
        parentUid = s.parentUid?.takeIf { it.isNotBlank() },
        dtStart = dtStartValue,
        due = dueTimeValue,
        duration = durationValue,
        rrule = rruleText,
        reminders = reminders,
        preserveOriginalAlarms = !s.isNew && s.preserveOriginalAlarms,
        preserveOriginalTemporal = preserveTemporal,
        completedAt = if (s.isNew) null else s.originalCompletedAtMs?.let(Instant::ofEpochMilli),
    )
}

private fun keepCompatibleDtStartForSave(originalStart: VTodoTime?, newDue: VTodoTime?, zone: ZoneId): VTodoTime? {
    if (originalStart == null || newDue == null) return null
    val valid = when {
        originalStart is VTodoTime.AllDay && newDue is VTodoTime.AllDay -> !originalStart.date.isAfter(newDue.date)
        originalStart is VTodoTime.InstantTime && newDue is VTodoTime.InstantTime -> !originalStart.instant.isAfter(newDue.instant)
        originalStart is VTodoTime.AllDay && newDue is VTodoTime.InstantTime ->
            !originalStart.date.atStartOfDay(zone).toInstant().isAfter(newDue.instant)
        originalStart is VTodoTime.InstantTime && newDue is VTodoTime.AllDay ->
            !originalStart.instant.isAfter(newDue.date.atStartOfDay(zone).toInstant())
        else -> false
    }
    return if (valid) originalStart else null
}
