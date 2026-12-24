package cn.vectory.calwidget.ui.todos

import android.util.Log
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import cn.vectory.calwidget.core.caldav.HrefNormalizer
import cn.vectory.calwidget.core.ical.VTodoDraft
import cn.vectory.calwidget.core.ical.VTodoEditor
import cn.vectory.calwidget.core.ical.VTodoReminder
import cn.vectory.calwidget.core.ical.VTodoTime
import cn.vectory.calwidget.core.model.Account
import cn.vectory.calwidget.core.model.AppSettings
import cn.vectory.calwidget.core.model.Calendar
import cn.vectory.calwidget.core.model.RecurrencePreset
import cn.vectory.calwidget.core.model.TodoDefaultReminder
import cn.vectory.calwidget.core.model.TodoDraftDue
import cn.vectory.calwidget.core.model.TodoListPolicy
import cn.vectory.calwidget.core.storage.AccountRepository
import cn.vectory.calwidget.core.storage.CalendarRepository
import cn.vectory.calwidget.core.storage.SqlDatabase
import cn.vectory.calwidget.core.storage.TodoRecurrenceOpRepository
import cn.vectory.calwidget.core.storage.TodoRecord
import cn.vectory.calwidget.core.storage.TodoRepository
import cn.vectory.calwidget.core.sync.SyncCoordinator
import cn.vectory.calwidget.core.sync.toTodoFields
import cn.vectory.calwidget.data.settings.SettingsRepository
import cn.vectory.calwidget.data.settings.newTodoDefaults
import cn.vectory.calwidget.data.settings.newTodoReminders
import cn.vectory.calwidget.data.settings.todoFallbackMessage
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
import java.time.ZonedDateTime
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
    val accountGeneration: Int? = null,
    val targetValid: Boolean = false,
    val lockedParentCalendarId: String? = null,
    val reminderPreset: TodoDefaultReminder = TodoDefaultReminder.NONE,
    val reminderOverridden: Boolean = false,
    val fallbackMessage: String? = null,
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
        get() = lockedParentCalendarId == null &&
            (isNew || (!hasActiveParentOrChild && !hasActiveRecurrenceOp))

    val canEditRrule: Boolean
        get() = !hasActiveRecurrenceOp

    val canSave: Boolean
        get() = isEditable &&
            !saving &&
            !saved &&
            targetValid &&
            title.isNotBlank() &&
            calendarId != null &&
            repeatCountValid &&
            weeklyDaysValid
}

@HiltViewModel
class TodoEditorViewModel @Inject constructor(
    private val db: SqlDatabase,
    private val savedStateHandle: SavedStateHandle,
    private val accountRepository: AccountRepository,
    private val settingsRepository: SettingsRepository,
    private val syncCoordinator: SyncCoordinator,
    private val mutationDispatcher: SuiteMutationDispatcher,
    private val calendars: CalendarRepository = CalendarRepository(db),
    private val todos: TodoRepository = TodoRepository(db),
    private val recurrenceOps: TodoRecurrenceOpRepository = TodoRecurrenceOpRepository(db),
    private val editor: VTodoEditor = VTodoEditor(),
) : ViewModel() {

    private val _state = MutableStateFlow(TodoEditorUiState())
    val state: StateFlow<TodoEditorUiState> = _state.asStateFlow()

    private var baseline: TodoEditorDraftSnapshot? = null
    private var hasHandoff = false
    internal fun isDirty(state: TodoEditorUiState) = state.initialized &&
        (hasHandoff || baseline?.let { it.copy(fallbackConsumed = true) != state.toDraftSnapshot().copy(fallbackConsumed = true) } == true)

    private var initInProgress = false
    private var targetsGeneration = 0
    private var lastCandidates: List<Calendar> = emptyList()

    @Volatile
    private var currentAccountGeneration: Int? = null

    /** 初始化编辑器（仅首次执行，旋转或重组时保留已编辑草稿）。 */
    fun initialize(todoId: String?, handoff: Map<String, String>? = null) {
        val isCreate = todoId.isNullOrBlank() || todoId == "new"
        if (_state.value.initialized || initInProgress) return
        initInProgress = true
        _state.update { it.copy(loading = true, error = null) }
        val requestedTodoId = if (isCreate) null else todoId
        val restoredSnapshot = readSnapshot() ?: if (isCreate) handoff?.let(::todoEditorDraftFromPersistMap) else null

        viewModelScope.launch {
            val zone = ZoneId.systemDefault()
            val now = ZonedDateTime.now(zone)
            val result = withContext(Dispatchers.IO) {
                try {
                    val account = accountRepository.get()
                    val settings = settingsRepository.current()
                    val allCalendars = calendars.list()
                    val accountId = account?.id.orEmpty()
                    val candidates = account?.let {
                        TodoListPolicy.candidates(settings, it.id, allCalendars)
                    }.orEmpty()
                    if (isCreate) {
                        InitResult.Create(
                            account = account,
                            settings = settings,
                            allCalendars = allCalendars,
                            candidates = candidates,
                            now = now,
                        )
                    } else {
                        val record = todos.get(requestedTodoId!!) ?: return@withContext InitResult.Missing
                        val cal = allCalendars.firstOrNull { it.id == record.calendarId }
                        val hasRelation = todos.hasActiveParentOrChild(record.calendarId, record.uid, record.parentUid)
                        val hasActiveOp = recurrenceOps.hasActiveOp(record.id)
                        val parentCandidates = loadParentCandidates(record.calendarId, record.uid)
                        val parsed = editor.parse(record.icalendarData, record.uid, zone)
                        InitResult.Edit(
                            account = account,
                            settings = settings,
                            allCalendars = allCalendars,
                            candidates = candidates,
                            record = record,
                            calendar = cal,
                            hasActiveRelation = hasRelation,
                            hasActiveRecurrenceOp = hasActiveOp,
                            parentCandidates = parentCandidates,
                            parsedDtStart = parsed?.dtStart?.let { toVTodoTime(it, zone) },
                            parsedDue = parsed?.due?.let { toVTodoTime(it, zone) },
                        )
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(TAG, "初始化待办编辑失败", e)
                    InitResult.Failure
                }
            }

            when (result) {
                InitResult.Failure -> {
                    initInProgress = false
                    _state.update {
                        it.copy(loading = false, initialized = false, error = "加载待办失败，请重试")
                    }
                }
                InitResult.Missing -> {
                    initInProgress = false
                    _state.update { it.copy(loading = false, initialized = true, missing = true, zone = zone) }
                }
                is InitResult.Create -> {
                    val settings = result.settings
                    val accountId = result.account?.id.orEmpty()
                    val defaults = newTodoDefaults(settings, accountId, result.allCalendars, result.now, allDay = true)
                    val candidates = result.candidates
                    lastCandidates = candidates
                    currentAccountGeneration = result.account?.accountGeneration
                    val due = defaults.due
                    val dueMode = when {
                        due == null -> TodoDueMode.NONE
                        due.time == null -> TodoDueMode.ALL_DAY
                        else -> TodoDueMode.DATE_TIME
                    }
                    val resolution = TodoListPolicy.resolve(settings, candidates)
                    val fallback = if (defaults.calendarId != null) {
                        todoFallbackMessage(resolution, candidates)
                    } else {
                        null
                    }
                    val preset = settings.todoDefaultReminder
                    val base = TodoEditorUiState(
                        loading = false,
                        initialized = true,
                        todoId = null,
                        calendarId = defaults.calendarId,
                        calendars = candidates,
                        dueMode = dueMode,
                        dueDate = due?.date ?: result.now.toLocalDate(),
                        dueTime = due?.time ?: LocalTime.of(18, 0),
                        priority = TodoPriorityLevel.fromRfc(defaults.priority),
                        reminder = if (preset == TodoDefaultReminder.AT_DUE) {
                            TodoReminderOption.AT_TIME
                        } else {
                            TodoReminderOption.NONE
                        },
                        zone = zone,
                        accountGeneration = result.account?.accountGeneration,
                        targetValid = defaults.calendarId != null && candidates.any { it.id == defaults.calendarId },
                        reminderPreset = preset,
                        reminderOverridden = false,
                        fallbackMessage = fallback,
                    )
                    baseline = base.toDraftSnapshot()
                    hasHandoff = handoff != null && restoredSnapshot != null
                    val merged = applyRestoredSnapshot(base, restoredSnapshot, currentAccountGeneration)
                    initInProgress = false
                    _state.value = merged
                    _state.update { current ->
                        val calId = current.calendarId
                        val choices = candidates
                        val selectedCal = result.allCalendars.firstOrNull { it.id == calId }
                        val valid = current.accountGeneration != null &&
                            current.accountGeneration == result.account?.accountGeneration &&
                            calId != null && candidates.any { it.id == calId }
                        current.copy(
                            calendars = choices,
                            targetValid = valid,
                            parentCandidates = selectedCal?.let { loadParentCandidates(it.id, null) }
                                ?: loadParentCandidatesForNullable(calId, null),
                            reminder = if (current.isNew && !current.reminderOverridden &&
                                current.reminderPreset == TodoDefaultReminder.AT_DUE
                            ) {
                                TodoReminderOption.AT_TIME
                            } else {
                                current.reminder
                            },
                        )
                    }
                    persist()
                    if (restoredSnapshot != null && restoredSnapshot.accountGeneration != null &&
                        restoredSnapshot.accountGeneration != result.account?.accountGeneration
                    ) {
                        // 世代变化后保持内存候选可刷新，但目标已失效。
                        _state.update { it.copy(targetValid = false) }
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
                                ?: now.toLocalDate()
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
                            dueDate = now.toLocalDate()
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
                    val allChoices = buildCalendarChoices(result.candidates, result.calendar)
                    lastCandidates = result.candidates
                    currentAccountGeneration = result.account?.accountGeneration
                    if (savedStateHandle.get<String>("todoBase") == null) {
                        savedStateHandle["todoBase"] = rec.calendarId + ":" + editor.representationFingerprint(rec.icalendarData)
                    }
                    val base = TodoEditorUiState(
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
                        accountGeneration = result.account?.accountGeneration,
                        targetValid = existingTargetUsable(result.settings, result.account, result.calendar, rec),
                        lockedParentCalendarId = if (rec.parentUid.isNullOrBlank()) null else rec.calendarId,
                        reminderPreset = TodoDefaultReminder.NONE,
                        reminderOverridden = false,
                        fallbackMessage = null,
                    )
                    baseline = base.toDraftSnapshot()
                    hasHandoff = handoff != null && restoredSnapshot != null
                    val merged = applyRestoredSnapshot(base, restoredSnapshot, currentAccountGeneration)
                    initInProgress = false
                    _state.value = merged
                    _state.update { current ->
                        val originalCal = result.allCalendars.firstOrNull { it.id == rec.calendarId }
                        val choices = buildCalendarChoices(lastCandidates, originalCal)
                        val selected = current.calendarId
                        val valid = current.accountGeneration != null &&
                            current.accountGeneration == result.account?.accountGeneration &&
                            selected != null &&
                            (if (selected == rec.calendarId) {
                                existingTargetUsable(result.settings, result.account, originalCal, rec)
                            } else {
                                lastCandidates.any { it.id == selected }
                            })
                        val parentCalendar = if (selected == rec.calendarId) rec.calendarId else selected
                        current.copy(
                            calendars = choices,
                            targetValid = valid,
                            parentCandidates = loadParentCandidatesForNullable(parentCalendar, rec.uid),
                            lockedParentCalendarId = if (current.parentUid.isNullOrBlank()) null else {
                                current.lockedParentCalendarId ?: selected
                            },
                        )
                    }
                    persist()
                    if (restoredSnapshot != null && restoredSnapshot.accountGeneration != null &&
                        restoredSnapshot.accountGeneration != result.account?.accountGeneration
                    ) {
                        _state.update { it.copy(targetValid = false) }
                    }
                }
            }
        }
    }

    /** 管理页/设置返回后刷新目标资格与候选，不覆盖草稿字段。 */
    fun refreshTargets() {
        val s = _state.value
        if (!s.initialized || s.saving || initInProgress || s.missing) return
        val requestGeneration = ++targetsGeneration
        viewModelScope.launch {
            val zone = ZoneId.systemDefault()
            val loaded = withContext(Dispatchers.IO) {
                try {
                    val account = accountRepository.get()
                    val settings = settingsRepository.current()
                    val allCalendars = calendars.list()
                    val candidates = account?.let {
                        TodoListPolicy.candidates(settings, it.id, allCalendars)
                    }.orEmpty()
                    val existing = if (!s.isNew) s.todoId?.let { todos.get(it) } else null
                    val relation = existing?.let {
                        todos.hasActiveParentOrChild(it.calendarId, it.uid, it.parentUid)
                    } ?: false
                    val activeOp = existing?.let { recurrenceOps.hasActiveOp(it.id) } ?: false
                    val parentCalendarId = when {
                        existing == null -> s.calendarId
                        s.calendarId == s.originalCalendarId -> existing.calendarId
                        else -> s.calendarId
                    }
                    val parentCandidates = parentCalendarId?.let {
                        loadParentCandidates(it, if (s.isNew) null else (existing?.uid ?: s.todoUid))
                    }.orEmpty()
                    LoadedTargets(
                        account = account,
                        settings = settings,
                        allCalendars = allCalendars,
                        candidates = candidates,
                        existing = existing,
                        relation = relation,
                        activeOp = activeOp,
                        parentCandidates = parentCandidates,
                        zone = zone,
                    )
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(TAG, "刷新待办目标失败", e)
                    null
                }
            }
            if (requestGeneration != targetsGeneration) return@launch
            if (loaded == null) {
                _state.update { it.copy(targetValid = false, error = "刷新可用清单失败，请重试") }
                persist()
                return@launch
            }
            currentAccountGeneration = loaded.account?.accountGeneration
            lastCandidates = loaded.candidates
            _state.update { current ->
                val originalCal = if (current.isNew) null else {
                    loaded.allCalendars.firstOrNull { it.id == current.originalCalendarId }
                }
                val selectedCal = loaded.allCalendars.firstOrNull { it.id == current.calendarId }
                val valid = current.accountGeneration != null &&
                    current.accountGeneration == loaded.account?.accountGeneration &&
                    current.calendarId != null &&
                    when {
                        !current.isNew && loaded.existing == null -> false
                        current.isNew -> loaded.candidates.any { it.id == current.calendarId }
                        current.calendarId == current.originalCalendarId && loaded.existing != null ->
                            existingTargetUsable(loaded.settings, loaded.account, selectedCal, loaded.existing)
                        else -> loaded.candidates.any { it.id == current.calendarId }
                    }
                current.copy(
                    calendars = buildCalendarChoices(loaded.candidates, originalCal),
                    missing = !current.isNew && loaded.existing == null,
                    quarantinedReason = if (current.isNew) null else loaded.existing?.quarantineReason,
                    isReadonlyCalendar = if (current.isNew) false else selectedCal?.isReadonly == true,
                    targetValid = valid,
                    hasActiveParentOrChild = if (current.isNew) current.hasActiveParentOrChild else loaded.relation,
                    hasActiveRecurrenceOp = if (current.isNew) current.hasActiveRecurrenceOp else loaded.activeOp,
                    parentCandidates = loaded.parentCandidates,
                    zone = loaded.zone,
                )
            }
            persist()
        }
    }

    fun consumeFallback() {
        if (_state.value.fallbackMessage == null) return
        _state.update { it.copy(fallbackMessage = null) }
        persist()
    }

    fun onTitleChange(value: String) = updateState { it.copy(title = value, error = null) }

    fun onDescriptionChange(value: String) = updateState { it.copy(description = value) }

    fun onCalendarChange(nextCalendarId: String) {
        val current = _state.value
        if (!current.initialized) return
        if (nextCalendarId == current.calendarId && current.targetValid) return
        if (nextCalendarId != current.calendarId && !current.canSwitchCalendar) {
            val hint = if (current.lockedParentCalendarId != null) {
                "已选择父任务，请先解除父任务后再切换清单"
            } else if (current.hasActiveParentOrChild) {
                "存在子任务或父任务关联，请先解除关联后再切换清单"
            } else {
                "该重复任务有未收敛的推进操作，暂不支持切换清单"
            }
            _state.update { it.copy(error = hint) }
            persist()
            return
        }
        val allowedNow = if (current.isNew) {
            lastCandidates.any { it.id == nextCalendarId }
        } else {
            (nextCalendarId == current.originalCalendarId) || lastCandidates.any { it.id == nextCalendarId }
        }
        if (!allowedNow) {
            _state.update { it.copy(error = TARGET_UNAVAILABLE_MESSAGE) }
            persist()
            return
        }
        val calendarChanged = nextCalendarId != current.calendarId
        updateState {
            it.copy(
                calendarId = nextCalendarId,
                parentUid = if (calendarChanged) null else it.parentUid,
                lockedParentCalendarId = if (calendarChanged) null else it.lockedParentCalendarId,
                targetValid = false,
                parentCandidates = if (calendarChanged) emptyList() else it.parentCandidates,
                error = null,
                accountGeneration = currentAccountGeneration,
            )
        }
        val requestGeneration = ++targetsGeneration
        viewModelScope.launch {
            val zone = ZoneId.systemDefault()
            val loaded = withContext(Dispatchers.IO) {
                try {
                    val account = accountRepository.get()
                    val settings = settingsRepository.current()
                    val allCalendars = calendars.list()
                    val candidates = account?.let {
                        TodoListPolicy.candidates(settings, it.id, allCalendars)
                    }.orEmpty()
                    val existing = if (current.isNew) null else {
                        current.todoId?.let { todos.get(it) }
                    }
                    val cal = allCalendars.firstOrNull { it.id == nextCalendarId }
                    val allowed = if (current.isNew) {
                        candidates.any { it.id == nextCalendarId }
                    } else if (nextCalendarId == current.originalCalendarId && existing != null) {
                        existingTargetUsable(settings, account, cal, existing)
                    } else {
                        candidates.any { it.id == nextCalendarId }
                    }
                    val valid = allowed && account != null && (current.isNew || existing != null)
                    val parentCandidates = if (allowed) {
                        loadParentCandidates(nextCalendarId, if (current.isNew) null else existing?.uid)
                    } else {
                        emptyList()
                    }
                    LoadedSelection(
                        account = account,
                        settings = settings,
                        allCalendars = allCalendars,
                        candidates = candidates,
                        existing = existing,
                        allowed = valid,
                        relation = existing?.let {
                            todos.hasActiveParentOrChild(it.calendarId, it.uid, it.parentUid)
                        } ?: false,
                        activeOp = existing?.let { recurrenceOps.hasActiveOp(it.id) } ?: false,
                        parentCandidates = parentCandidates,
                        zone = zone,
                    )
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(TAG, "切换待办清单失败", e)
                    null
                }
            }
            if (requestGeneration != targetsGeneration) return@launch
            if (loaded == null) {
                _state.update { state ->
                    if (state.calendarId != nextCalendarId) state else state.copy(
                        targetValid = false,
                        error = "切换待办清单失败，请重试",
                    )
                }
                persist()
                return@launch
            }
            currentAccountGeneration = loaded.account?.accountGeneration
            lastCandidates = loaded.candidates
            _state.update { state ->
                if (state.calendarId != nextCalendarId) return@update state
                val originalCal = if (state.isNew) null else {
                    loaded.allCalendars.firstOrNull { it.id == state.originalCalendarId }
                }
                state.copy(
                    calendars = buildCalendarChoices(loaded.candidates, originalCal),
                    targetValid = loaded.allowed,
                    parentCandidates = loaded.parentCandidates,
                    hasActiveParentOrChild = if (state.isNew) state.hasActiveParentOrChild else loaded.relation,
                    hasActiveRecurrenceOp = if (state.isNew) state.hasActiveRecurrenceOp else loaded.activeOp,
                    accountGeneration = loaded.account?.accountGeneration,
                    error = if (loaded.allowed) null else TARGET_UNAVAILABLE_MESSAGE,
                    zone = loaded.zone,
                )
            }
            persist()
        }
    }

    fun onParentUidChange(parentUid: String?) {
        updateState { s ->
            val normalized = parentUid?.takeIf { it.isNotBlank() }
            val lock = if (normalized != null) {
                s.lockedParentCalendarId ?: s.calendarId
            } else {
                null
            }
            s.copy(parentUid = normalized, lockedParentCalendarId = lock, error = null)
        }
    }

    fun onDueModeChange(mode: TodoDueMode) = updateState { s ->
        val newReminder = if (s.isNew && !s.reminderOverridden) {
            if (s.reminderPreset == TodoDefaultReminder.AT_DUE) {
                TodoReminderOption.AT_TIME
            } else {
                TodoReminderOption.NONE
            }
        } else {
            s.reminder
        }
        s.copy(
            dueMode = mode,
            dueModified = true,
            preserveOriginalAlarms = false,
            reminder = newReminder,
            error = null,
        )
    }

    fun onDueDateChange(date: LocalDate) = updateState { current ->
        current.copy(
            dueDate = date,
            dueModified = true,
            repeatDays = if (current.repeatDays.isEmpty()) setOf(date.dayOfWeek) else current.repeatDays,
            error = null,
        )
    }

    fun onDueTimeChange(time: LocalTime) = updateState {
        it.copy(dueTime = time, dueModified = true, error = null)
    }

    fun onPriorityChange(level: TodoPriorityLevel) = updateState {
        it.copy(priority = level, priorityModified = true)
    }

    fun onRepeatFreqChange(freq: TodoRepeatFreq) {
        val current = _state.value
        if (!current.canEditRrule) return
        updateState { s ->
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
        updateState { s ->
            val next = if (day in s.repeatDays) s.repeatDays - day else s.repeatDays + day
            s.copy(repeatDays = next, keepOriginalRrule = false, error = null)
        }
    }

    fun onRepeatEndChange(end: TodoRepeatEnd) {
        if (!_state.value.canEditRrule) return
        updateState { it.copy(repeatEnd = end, keepOriginalRrule = false, error = null) }
    }

    fun onRepeatCountChange(text: String) {
        if (!_state.value.canEditRrule) return
        val filtered = text.filter { it.isDigit() }.take(3)
        updateState { it.copy(repeatCountText = filtered, keepOriginalRrule = false, error = null) }
    }

    fun onRepeatUntilChange(date: LocalDate) {
        if (!_state.value.canEditRrule) return
        updateState { it.copy(repeatUntil = date, keepOriginalRrule = false, error = null) }
    }

    fun onReminderChange(option: TodoReminderOption) = updateState {
        it.copy(
            reminder = option,
            reminderOverridden = true,
            preserveOriginalAlarms = false,
        )
    }

    /** 保存：冻结提交快照及 busy；在协调器排他区内重读并校验目标后写入。 */
    fun save() {
        val s = _state.value
        if (!s.canSave || s.saving || s.saved) return
        val trimmedTitle = s.title.trim()
        if (trimmedTitle.isEmpty()) {
            updateState { it.copy(error = "请输入待办标题") }
            return
        }
        _state.update { it.copy(saving = true, error = null) }
        persist()
        val frozen = s

        viewModelScope.launch {
            val outcome = withContext(Dispatchers.IO) {
                try {
                    var result: SaveResult = SaveResult.Failed("保存失败，请重试")
                    syncCoordinator.runExclusive {
                        result = performSave(frozen, trimmedTitle)
                    }
                    if (result == SaveResult.Success) mutationDispatcher.notifyChanged()
                    result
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
                } catch (e: Exception) {
                    Log.w(TAG, "保存待办失败", e)
                    SaveResult.Failed("保存失败，请重试")
                }
            }

            when (outcome) {
                SaveResult.Success, SaveResult.Unchanged -> {
                    _state.update { it.copy(saving = false, saved = true) }
                    persist()
                }
                is SaveResult.Failed -> {
                    _state.update { it.copy(saving = false, error = outcome.message) }
                    persist()
                    if (outcome.refreshTargets) refreshTargets()
                }
            }
        }
    }

    private suspend fun performSave(s: TodoEditorUiState, trimmedTitle: String): SaveResult {
        val account = accountRepository.get()
            ?: return SaveResult.Failed("当前未配置账户，请重新确认所选清单", refreshTargets = true)
        val expectedGeneration = s.accountGeneration
        if (expectedGeneration == null || account.accountGeneration != expectedGeneration) {
            return SaveResult.Failed("账户已变更，请重新确认所选清单", refreshTargets = true)
        }
        val settings = settingsRepository.current()
        val allCalendars = calendars.list()
        val candidates = TodoListPolicy.candidates(settings, account.id, allCalendars)
        val targetCalendarId = s.calendarId
            ?: return SaveResult.Failed(TARGET_UNAVAILABLE_MESSAGE, refreshTargets = true)
        val cal = allCalendars.firstOrNull { it.id == targetCalendarId }
            ?: return SaveResult.Failed(TARGET_UNAVAILABLE_MESSAGE, refreshTargets = true)
        val now = Instant.now()
        val zone = s.zone

        if (s.isNew) {
            if (candidates.none { it.id == targetCalendarId }) {
                return SaveResult.Failed(TARGET_UNAVAILABLE_MESSAGE, refreshTargets = true)
            }
            val lockedParentCalendarId = s.lockedParentCalendarId
            if (!lockedParentCalendarId.isNullOrBlank() && lockedParentCalendarId != targetCalendarId) {
                return SaveResult.Failed("所选父任务已不可用，请重新选择父任务")
            }
            if (!s.parentUid.isNullOrBlank()) {
                val parents = loadParentCandidates(targetCalendarId, null)
                if (parents.none { it.uid == s.parentUid }) {
                    return SaveResult.Failed("所选父任务已不可用，请重新选择父任务")
                }
            }
            val uid = UUID.randomUUID().toString()
            val targetHref = try {
                buildTargetHref(cal, uid)
            } catch (e: IllegalStateException) {
                return SaveResult.Failed(TARGET_UNAVAILABLE_MESSAGE, refreshTargets = true)
            }
            val rruleText = buildRruleText(s)
            val draft = buildTodoSaveDraft(s, trimmedTitle, rruleText)
            val ics = editor.create(draft, uid, now, zone)
            val index = editor.index(ics, uid, zone)
            todos.insertLocal(
                calendarId = cal.id,
                uid = uid,
                targetHref = targetHref,
                icalendarData = ics,
                fields = index.toTodoFields(),
            )
            return SaveResult.Success
        }

        val existing = todos.get(s.todoId!!)
            ?: return SaveResult.Failed("待办已不存在", refreshTargets = true)
        if (existing.isDeleted || existing.isQuarantined) {
            return SaveResult.Failed("当前状态不允许保存")
        }
        if (savedStateHandle.get<String>("todoBase") != existing.calendarId + ":" + editor.representationFingerprint(existing.icalendarData)) {
            return SaveResult.Failed("待办已变化，请复制修改后重新打开")
        }
        if (existing.calendarId != s.originalCalendarId) {
            return SaveResult.Failed("待办所在清单已变化，请重新打开", refreshTargets = true)
        }
        val isMoving = targetCalendarId != existing.calendarId
        val hasRelation = todos.hasActiveParentOrChild(existing.calendarId, existing.uid, existing.parentUid)
        val hasActiveOp = recurrenceOps.hasActiveOp(existing.id)

        if (!isMoving) {
            val originalCal = allCalendars.firstOrNull { it.id == existing.calendarId }
            if (!existingTargetUsable(settings, account, originalCal, existing)) {
                return SaveResult.Failed(TARGET_UNAVAILABLE_MESSAGE, refreshTargets = true)
            }
            if (!s.lockedParentCalendarId.isNullOrBlank() && s.lockedParentCalendarId != targetCalendarId) {
                return SaveResult.Failed("所选父任务已不可用，请重新选择父任务")
            }
            if (!s.parentUid.isNullOrBlank()) {
                val parents = loadParentCandidates(existing.calendarId, existing.uid)
                if (parents.none { it.uid == s.parentUid }) {
                    return SaveResult.Failed("所选父任务已不可用，请重新选择父任务")
                }
            }
        } else {
            if (candidates.none { it.id == targetCalendarId }) {
                return SaveResult.Failed(TARGET_UNAVAILABLE_MESSAGE, refreshTargets = true)
            }
            if (!s.lockedParentCalendarId.isNullOrBlank()) {
                return SaveResult.Failed("已选择父任务，暂不支持切换清单")
            }
            if (hasRelation || hasActiveOp) {
                val message = if (hasRelation) {
                    "存在子任务或父任务关联，请先解除关联后再切换清单"
                } else {
                    "该重复任务有未收敛的推进操作，暂不支持切换清单"
                }
                return SaveResult.Failed(message, refreshTargets = true)
            }
            if (!s.parentUid.isNullOrBlank()) {
                return SaveResult.Failed("所选父任务已不可用，请重新选择父任务")
            }
        }

        // 比较原始表单之前已重新校验账户、权限和旧稿；保持原有正文、修订字段与队列。
        val originalForm = baseline
        val restoredOriginalAlarms = originalForm?.preserveOriginalAlarms == true && !s.reminderOverridden &&
            originalForm.dueMode == s.dueMode && (s.dueMode == TodoDueMode.NONE || originalForm.dueDate == s.dueDate) &&
            (s.dueMode != TodoDueMode.DATE_TIME || originalForm.dueTime == s.dueTime)
        val clearsCustomRrule = originalForm?.keepOriginalRrule == true && !s.keepOriginalRrule &&
            buildRruleText(s) != existing.rrule
        val clearsUnrepresentedAlarms = originalForm?.reminder == TodoReminderOption.NONE &&
            s.reminder == TodoReminderOption.NONE && s.reminderOverridden &&
            editor.parse(existing.icalendarData, existing.uid, zone)?.alarms?.isNotEmpty() == true
        if (!isMoving && !clearsCustomRrule && !clearsUnrepresentedAlarms &&
            originalForm?.persistedValues() == s.toDraftSnapshot().persistedValues()) {
            return SaveResult.Unchanged
        }
        val rruleText = if (hasActiveOp) existing.rrule else buildRruleText(s)
        val rruleChanged = !hasActiveOp && rruleText != existing.rrule
        val draft = buildTodoSaveDraft(if (restoredOriginalAlarms) s.copy(preserveOriginalAlarms = true) else s, trimmedTitle, rruleText)
        val ics = editor.update(existing.icalendarData, existing.uid, draft, now, zone)
        val index = editor.index(ics, existing.uid, zone)
        val nextHref = if (isMoving) {
            val moveUid = existing.uid ?: UUID.randomUUID().toString()
            try {
                buildTargetHref(cal, moveUid)
            } catch (e: IllegalStateException) {
                return SaveResult.Failed(TARGET_UNAVAILABLE_MESSAGE, refreshTargets = true)
            }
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
            expectedIcalendarData = existing.icalendarData,
            expectedCalendarId = existing.calendarId,
        )
        return SaveResult.Success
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

    private fun loadParentCandidatesForNullable(calendarId: String?, currentUid: String?): List<ParentCandidate> =
        calendarId?.let { loadParentCandidates(it, currentUid) }.orEmpty()

    private fun buildTargetHref(calendar: Calendar, uid: String): String =
        HrefNormalizer.collectionResourcePath(calendar.remoteUrl, "$uid.ics")
            ?: throw IllegalStateException("所属清单路径无效")

    private fun existingTargetUsable(
        settings: AppSettings,
        account: Account?,
        cal: Calendar?,
        record: TodoRecord,
    ): Boolean {
        if (account == null || cal == null) return false
        if (!settings.todosServerSyncEnabled) return false
        if (cal.accountId != account.id || record.calendarId != cal.id) return false
        if (!TodoListPolicy.allowsUse(cal, newTask = false)) return false
        if (!cal.isVisible || cal.isReadonly || cal.remoteMissing) return false
        if (!cal.todosEnabled) return false
        return true
    }

    private fun buildCalendarChoices(candidates: List<Calendar>, original: Calendar?): List<Calendar> {
        if (original == null) return candidates
        if (candidates.any { it.id == original.id }) return candidates
        return listOf(original) + candidates
    }

    private fun currentAccountGenerationMatches(account: Account): Boolean =
        currentAccountGeneration == null || currentAccountGeneration == account.accountGeneration

    private fun applyRestoredSnapshot(
        base: TodoEditorUiState,
        snapshot: TodoEditorDraftSnapshot?,
        currentGeneration: Int?,
    ): TodoEditorUiState {
        if (snapshot == null) return base
        val sameGeneration = snapshot.accountGeneration != null &&
            snapshot.accountGeneration == currentGeneration
        val merged = snapshot.applyTo(base, currentGeneration)
        val effectiveGeneration = if (sameGeneration) merged.accountGeneration else null
        val locked = if (merged.parentUid.isNullOrBlank()) null else (merged.lockedParentCalendarId ?: merged.calendarId)
        return merged.copy(
            accountGeneration = effectiveGeneration,
            lockedParentCalendarId = locked,
            targetValid = false,
        )
    }

    private fun updateState(transform: (TodoEditorUiState) -> TodoEditorUiState) {
        _state.update(transform)
        persist()
    }

    private fun readSnapshot(): TodoEditorDraftSnapshot? {
        val map = buildMap {
            TODO_EDITOR_DRAFT_KEYS.forEach { key ->
                savedStateHandle.get<String>(KEY_TODO_EDITOR_STATE_PREFIX + key)?.let { put(key, it) }
            }
        }
        if (map.isEmpty()) return null
        return todoEditorDraftFromPersistMap(map)
    }

    private fun persist() {
        val snapshot = _state.value.toDraftSnapshot().toPersistMap()
        snapshot.forEach { (key, value) ->
            savedStateHandle[KEY_TODO_EDITOR_STATE_PREFIX + key] = value
        }
    }

    private fun solveLockedParent(rec: TodoRecord): String? =
        if (rec.parentUid.isNullOrBlank()) null else rec.calendarId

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

    private data class LoadedTargets(
        val account: Account?,
        val settings: AppSettings,
        val allCalendars: List<Calendar>,
        val candidates: List<Calendar>,
        val existing: TodoRecord?,
        val relation: Boolean,
        val activeOp: Boolean,
        val parentCandidates: List<ParentCandidate>,
        val zone: ZoneId,
    )

    private data class LoadedSelection(
        val account: Account?,
        val settings: AppSettings,
        val allCalendars: List<Calendar>,
        val candidates: List<Calendar>,
        val existing: TodoRecord?,
        val allowed: Boolean,
        val relation: Boolean,
        val activeOp: Boolean,
        val parentCandidates: List<ParentCandidate>,
        val zone: ZoneId,
    )

    private sealed interface InitResult {
        data object Failure : InitResult
        data object Missing : InitResult
        data class Create(
            val account: Account?,
            val settings: AppSettings,
            val allCalendars: List<Calendar>,
            val candidates: List<Calendar>,
            val now: ZonedDateTime,
        ) : InitResult

        data class Edit(
            val account: Account?,
            val settings: AppSettings,
            val allCalendars: List<Calendar>,
            val candidates: List<Calendar>,
            val record: TodoRecord,
            val calendar: Calendar?,
            val hasActiveRelation: Boolean,
            val hasActiveRecurrenceOp: Boolean,
            val parentCandidates: List<ParentCandidate>,
            val parsedDtStart: VTodoTime?,
            val parsedDue: VTodoTime?,
        ) : InitResult
    }

    private sealed interface SaveResult {
        data object Success : SaveResult
        data object Unchanged : SaveResult
        data class Failed(val message: String, val refreshTargets: Boolean = false) : SaveResult
    }

    private companion object {
        const val TAG = "CalWidgetTodoEditor"
        const val TARGET_UNAVAILABLE_MESSAGE = "所选清单已不可用，请重新选择"
    }
}

/** 生产保存草稿构造（供 [TodoEditorViewModel.save] 与单测共用）：未改截止时置 [VTodoDraft.preserveOriginalTemporal]，未改优先级时保留原 RFC 数值。 */
internal fun buildTodoSaveDraft(
    s: TodoEditorUiState,
    trimmedTitle: String,
    rruleText: String?,
): VTodoDraft {
    val zone = s.zone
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

    val reminders: List<VTodoReminder> = if (s.isNew) {
        val due = when (s.dueMode) {
            TodoDueMode.NONE -> null
            TodoDueMode.ALL_DAY -> TodoDraftDue(s.dueDate, null)
            TodoDueMode.DATE_TIME -> TodoDraftDue(s.dueDate, s.dueTime)
        }
        newTodoReminders(
            due = due,
            preset = s.reminderPreset,
            overridden = s.reminderOverridden,
            minutesBeforeDue = s.reminder.minutesBeforeDue,
        )
    } else if (s.dueMode == TodoDueMode.NONE) {
        emptyList()
    } else {
        s.reminder.minutesBeforeDue?.let { mins ->
            if (s.dueMode == TodoDueMode.ALL_DAY && mins == 0) {
                listOf(VTodoReminder.AllDayAt(0, LocalTime.of(9, 0)))
            } else {
                listOf(VTodoReminder.BeforeDue(mins))
            }
        }.orEmpty()
    }

    return VTodoDraft(
        summary = trimmedTitle,
        description = s.description.takeIf { it.isNotEmpty() },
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
