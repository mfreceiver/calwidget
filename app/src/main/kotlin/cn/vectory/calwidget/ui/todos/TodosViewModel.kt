package cn.vectory.calwidget.ui.todos

import cn.vectory.calwidget.ui.common.mapFailure

import android.util.Log
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import cn.vectory.calwidget.core.ical.VTodoEditor
import cn.vectory.calwidget.core.domain.TodoChecklist
import cn.vectory.calwidget.core.model.AppSettings
import cn.vectory.calwidget.core.model.Calendar
import cn.vectory.calwidget.core.model.TodoListPolicy
import cn.vectory.calwidget.core.model.TodoSortMode
import cn.vectory.calwidget.core.storage.AccountRepository
import cn.vectory.calwidget.core.storage.CalendarRepository
import cn.vectory.calwidget.core.storage.SqlDatabase
import cn.vectory.calwidget.core.storage.TodoOutboxRepository
import cn.vectory.calwidget.core.storage.TodoRecurrenceOpRepository
import cn.vectory.calwidget.core.storage.TodoRecord
import cn.vectory.calwidget.core.storage.TodoRepository
import cn.vectory.calwidget.core.sync.CompleteRecurringResult
import cn.vectory.calwidget.core.sync.SyncCoordinator
import cn.vectory.calwidget.core.sync.SyncRunState
import cn.vectory.calwidget.core.sync.VTodoRecurrenceAdvancer
import cn.vectory.calwidget.core.sync.toTodoFields
import cn.vectory.calwidget.data.settings.SettingsRepository
import cn.vectory.calwidget.data.settings.visibleTodoCalendars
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
import java.time.Instant
import java.time.ZoneId
import javax.inject.Inject

/** 待办主列表界面状态。 */
data class TodosUiState(
    val loading: Boolean = true,
    val projection: TodoListProjection = TodoListProjection(emptyList(), emptyList(), 0, 0),
    val allCalendars: List<Calendar> = emptyList(),
    val hasVisibleTodoList: Boolean = false,
    val collapsedIds: Set<String> = emptySet(),
    val completedExpanded: Boolean = false,
    val collapsedGroups: Set<TodoDueGroup> = emptySet(),
    val selectedTodoId: String? = null,
    val checklistSaving: Boolean = false,
    val checklistCompletionPrompt: TodoRecord? = null,
    val pendingDeleteTodo: TodoRecord? = null,
    val isSyncing: Boolean = false,
    val message: String? = null,
    val nowMs: Long = System.currentTimeMillis(),
    val zone: ZoneId = ZoneId.systemDefault(),
    val canCreateTodo: Boolean = false,
    val sort: TodoSortMode = TodoSortMode.DUE,
    val expansionInitialized: Boolean = false,
) {
    /** 当前正在查看详情的待办条目（自动反映最新列表数据）。 */
    val selectedItem: TodoTreeItem?
        get() {
            val id = selectedTodoId ?: return null
            for (section in projection.sections) {
                section.items.firstOrNull { it.todo.id == id }?.let { return it }
            }
            return projection.completed.firstOrNull { it.todo.id == id }
        }

    /** 全部未删除待办的 ID -> 标题映射（用于详情卡片解析父任务名称）。 */
    val todoByKey: Map<Pair<String, String>, TodoRecord>
        get() = buildMap {
            for (section in projection.sections) {
                for (item in section.items) {
                    val uid = item.todo.uid ?: continue
                    put(item.todo.calendarId to uid, item.todo)
                }
            }
            for (item in projection.completed) {
                val uid = item.todo.uid ?: continue
                put(item.todo.calendarId to uid, item.todo)
            }
        }

    /** 按 `(calendarId, parentUid)` 统计未删除子任务数量（用于详情卡片提示）。 */
    val childCountByParentKey: Map<Pair<String, String>, Int>
        get() = buildMap {
            val all = projection.sections.flatMap { it.items } + projection.completed
            for (item in all) {
                val parentUid = item.todo.parentUid?.takeIf { it.isNotBlank() } ?: continue
                val key = item.todo.calendarId to parentUid
                put(key, (get(key) ?: 0) + 1)
            }
        }
}

@HiltViewModel
class TodosViewModel @Inject constructor(
    private val db: SqlDatabase,
    private val accountRepository: AccountRepository,
    private val savedStateHandle: SavedStateHandle,
    @Suppress("unused") private val settingsRepository: SettingsRepository,
    private val syncCoordinator: SyncCoordinator,
    private val mutationDispatcher: SuiteMutationDispatcher,
) : ViewModel() {

    private val calendars = CalendarRepository(db)
    private val todos = TodoRepository(db)
    private val outbox = TodoOutboxRepository(db)
    private val recurrenceOps = TodoRecurrenceOpRepository(db)
    private val advancer = VTodoRecurrenceAdvancer(db, calendars, todos, outbox, recurrenceOps)
    private val editor = VTodoEditor()

    private val _state = MutableStateFlow(TodosUiState())
    val state: StateFlow<TodosUiState> = _state.asStateFlow()

    @Volatile
    private var lastRawTodos: List<TodoRecord> = emptyList()

    @Volatile
    private var lastCalendars: List<Calendar> = emptyList()

    @Volatile
    private var lastActiveRecurrenceIds: Set<String> = emptySet()

    @Volatile
    private var latestSettings: AppSettings = AppSettings.DEFAULT

    private var refreshSequence = 0

    init {
        viewModelScope.launch {
            syncCoordinator.state.collect { runState ->
                val syncing = runState != SyncRunState.IDLE
                val wasSyncing = _state.value.isSyncing
                _state.update { it.copy(isSyncing = syncing) }
                if (wasSyncing && !syncing) {
                    refresh()
                }
            }
        }
        viewModelScope.launch {
            settingsRepository.settings.collect { settings ->
                latestSettings = settings
                val restoredExpanded = savedStateHandle.get<Boolean>(KEY_COMPLETED_EXPANDED)
                val alreadyInitialized = _state.value.expansionInitialized || restoredExpanded != null
                _state.update { current ->
                    val expanded = if (current.expansionInitialized) {
                        current.completedExpanded
                    } else if (restoredExpanded != null) {
                        restoredExpanded
                    } else {
                        settings.todoCompletedExpanded
                    }
                    val sortChanged = current.sort != settings.todoSort
                    val nextProjection = if (sortChanged) {
                        buildTodoListProjection(
                            todos = lastRawTodos,
                            calendars = lastCalendars,
                            collapsedIds = current.collapsedIds,
                            activeRecurrenceMasterIds = lastActiveRecurrenceIds,
                            nowMs = current.nowMs,
                            zone = current.zone,
                            sort = settings.todoSort,
                        )
                    } else {
                        current.projection
                    }
                    current.copy(
                        completedExpanded = expanded,
                        expansionInitialized = true,
                        sort = settings.todoSort,
                        projection = nextProjection,
                    )
                }
                if (!alreadyInitialized) {
                    savedStateHandle[KEY_COMPLETED_EXPANDED] = _state.value.completedExpanded
                    savedStateHandle[KEY_EXPANSION_INITIALIZED] = true
                }
            }
        }
        refresh()
    }

    /** 重新从本地 SQLite 加载可见待办清单与全部待办记录。 */
    fun refresh() {
        val sequence = ++refreshSequence
        viewModelScope.launch {
            val nowMs = System.currentTimeMillis()
            val zone = ZoneId.systemDefault()
            val loaded = withContext(Dispatchers.IO) {
                val settings = try { settingsRepository.current() } catch (failure: Exception) { mapFailure(failure) { latestSettings } }
                val account = accountRepository.get()
                val allCalendars = calendars.list()
                val visibleTodoCals = visibleTodoCalendars(account?.id, allCalendars)
                val rawTodos = visibleTodoCals.flatMap { todos.listByCalendar(it.id, includeDeleted = false) }
                val activeOpMasterIds = recurrenceOps.listActive().mapTo(HashSet()) { it.masterTodoId }
                val canCreate = TodoListPolicy.candidates(settings, account?.id.orEmpty(), allCalendars).isNotEmpty()
                LoadedTodos(settings, allCalendars, visibleTodoCals.isNotEmpty(), rawTodos, activeOpMasterIds, canCreate)
            }
            if (sequence != refreshSequence) return@launch
            latestSettings = loaded.settings
            lastCalendars = loaded.allCalendars
            lastRawTodos = loaded.rawTodos
            lastActiveRecurrenceIds = loaded.activeOpMasterIds
            _state.update { current ->
                val sort = loaded.settings.todoSort
                val projection = buildTodoListProjection(
                    todos = loaded.rawTodos,
                    calendars = loaded.allCalendars,
                    collapsedIds = current.collapsedIds,
                    activeRecurrenceMasterIds = loaded.activeOpMasterIds,
                    nowMs = nowMs,
                    zone = zone,
                    sort = sort,
                )
                current.copy(
                    loading = false,
                    projection = projection,
                    allCalendars = loaded.allCalendars,
                    hasVisibleTodoList = loaded.hasVisibleTodoList,
                    canCreateTodo = loaded.canCreateTodo,
                    sort = sort,
                    nowMs = nowMs,
                    zone = zone,
                )
            }
        }
    }

    private data class LoadedTodos(
        val settings: AppSettings,
        val allCalendars: List<Calendar>,
        val hasVisibleTodoList: Boolean,
        val rawTodos: List<TodoRecord>,
        val activeOpMasterIds: Set<String>,
        val canCreateTodo: Boolean,
    )

    /** 切换父任务的折叠/展开状态。 */
    fun toggleCollapse(todoId: String) {
        _state.update { current ->
            val nextCollapsed = if (todoId in current.collapsedIds) {
                current.collapsedIds - todoId
            } else {
                current.collapsedIds + todoId
            }
            current.copy(
                collapsedIds = nextCollapsed,
                projection = buildTodoListProjection(
                    todos = lastRawTodos,
                    calendars = lastCalendars,
                    collapsedIds = nextCollapsed,
                    activeRecurrenceMasterIds = lastActiveRecurrenceIds,
                    nowMs = current.nowMs,
                    zone = current.zone,
                    sort = current.sort,
                ),
            )
        }
    }

    /** 切换底部「已完成」折叠区；本导航项内记住用户选择。 */
    fun toggleCompletedExpanded() {
        val next = !_state.value.completedExpanded
        savedStateHandle[KEY_COMPLETED_EXPANDED] = next
        savedStateHandle[KEY_EXPANSION_INITIALIZED] = true
        _state.update { it.copy(completedExpanded = next, expansionInitialized = true) }
    }

    /** 切换主分组（逾期/今日/未来到期/无截止日期）折叠状态。 */
    fun toggleGroupCollapsed(group: TodoDueGroup) {
        _state.update { current ->
            val next = if (group in current.collapsedGroups) {
                current.collapsedGroups - group
            } else {
                current.collapsedGroups + group
            }
            current.copy(collapsedGroups = next)
        }
    }

    fun openDetail(todoId: String) {
        _state.update { it.copy(selectedTodoId = todoId) }
    }

    fun closeDetail() {
        _state.update { it.copy(selectedTodoId = null, checklistCompletionPrompt = null) }
    }

    fun dismissChecklistCompletionPrompt() {
        _state.update { it.copy(checklistCompletionPrompt = null) }
    }

    fun confirmChecklistCompletion() {
        val snapshot = _state.value.checklistCompletionPrompt ?: return
        dismissChecklistCompletionPrompt()
        if (!snapshot.isCompletedOrCancelled()) toggleComplete(snapshot)
    }

    fun toggleChecklistItem(todo: TodoRecord, index: Int) {
        if (_state.value.checklistSaving) return
        if (lastCalendars.firstOrNull { it.id == todo.calendarId }?.isReadonly != false || todo.isQuarantined) return
        val original = todo.description ?: return
        val updated = TodoChecklist.toggle(original, index)
        if (updated == original) return
        _state.update { it.copy(checklistSaving = true) }
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                try {
                    val zone = ZoneId.systemDefault()
                    val ics = editor.updateDescription(todo.icalendarData, todo.uid, updated, Instant.now(), zone)
                    todos.updateLocal(todo.id, ics, editor.index(ics, todo.uid, zone).toTodoFields(), expectedIcalendarData = todo.icalendarData) to null
                } catch (e: CancellationException) {
                    throw e
                } catch (e: IllegalStateException) {
                    null to (e.message ?: "无法修改清单")
                } catch (e: IllegalArgumentException) {
                    null to (e.message ?: "待办数据异常")
                } catch (e: NoSuchElementException) {
                    null to "待办已不存在"
                }
            }
            val (saved, error) = result
            if (saved != null) {
                mutationDispatcher.notifyChanged()
                lastRawTodos = lastRawTodos.map { if (it.id == saved.id) saved else it }
            }
            val progress = TodoChecklist.progress(updated)
            _state.update { current -> current.copy(checklistSaving = false, message = error,
                projection = if (saved == null) current.projection else buildTodoListProjection(lastRawTodos, lastCalendars, current.collapsedIds, lastActiveRecurrenceIds, current.nowMs, current.zone, current.sort),
                checklistCompletionPrompt = saved?.takeIf { current.selectedTodoId == it.id && !it.isCompletedOrCancelled() && progress != null && progress.completed == progress.total }) }
            refresh()
        }
    }

    fun requestDelete(todo: TodoRecord) {
        if (_state.value.checklistSaving) return
        _state.update { it.copy(pendingDeleteTodo = todo) }
    }

    fun dismissDeleteDialog() {
        _state.update { it.copy(pendingDeleteTodo = null) }
    }

    fun clearMessage() {
        _state.update { it.copy(message = null) }
    }

    /**
     * 勾选 / 取消勾选完成状态：
     * - 重复待办首次完成走 [VTodoRecurrenceAdvancer.completeRecurring]；
     * - 普通待办或重新打开已完成待办走 [VTodoEditor] + [TodoRepository.updateLocal]。
     */
    fun toggleComplete(todo: TodoRecord) {
        if (_state.value.checklistSaving) return
        val calendar = lastCalendars.firstOrNull { it.id == todo.calendarId }
        if (calendar?.isReadonly == true) {
            _state.update { it.copy(message = "所属清单为只读，无法修改状态") }
            return
        }
        if (todo.isQuarantined) {
            _state.update { it.copy(message = formatQuarantineReason(todo.quarantineReason.orEmpty())) }
            return
        }
        viewModelScope.launch {
            val feedback = withContext(Dispatchers.IO) {
                val now = Instant.now()
                val zone = ZoneId.systemDefault()
                try {
                    val currentlyCompleted = todo.isCompletedOrCancelled()
                    if (!currentlyCompleted && !todo.rrule.isNullOrBlank()) {
                        when (val result = advancer.completeRecurring(todo.id, now, zone, expectedIcalendarData = todo.icalendarData)) {
                            is CompleteRecurringResult.Advanced -> "已完成本期并推进至下一期" to true
                            is CompleteRecurringResult.Finalized -> "已完成最后一期" to true
                            is CompleteRecurringResult.Rejected -> result.message to false
                        }
                    } else {
                        val updatedIcs = if (currentlyCompleted) {
                            editor.reopen(todo.icalendarData, todo.uid, now, zone)
                        } else {
                            editor.completeNonRecurring(todo.icalendarData, todo.uid, now, zone)
                        }
                        val index = editor.index(updatedIcs, todo.uid, zone)
                        todos.updateLocal(
                            id = todo.id,
                            icalendarData = updatedIcs,
                            fields = index.toTodoFields(),
                            expectedIcalendarData = todo.icalendarData,
                        )
                        val text = if (currentlyCompleted) "已重新打开待办" else "已完成待办"
                        text to true
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: IllegalStateException) {
                    Log.w(TAG, "更新待办完成状态被拒绝", e)
                    (e.message ?: "无法修改待办状态") to false
                } catch (e: IllegalArgumentException) {
                    Log.w(TAG, "待办参数无效", e)
                    (e.message ?: "待办数据异常") to false
                } catch (e: NoSuchElementException) {
                    Log.w(TAG, "待办已不存在", e)
                    "待办已不存在" to true
                }
            }
            val (message, mutated) = feedback
            if (mutated) {
                mutationDispatcher.notifyChanged()
                _state.update { current ->
                    current.copy(
                        selectedTodoId = if (current.selectedTodoId == todo.id) null else current.selectedTodoId,
                        message = message,
                    )
                }
            } else {
                _state.update { it.copy(message = message) }
            }
            refresh()
        }
    }

    /** 确认删除待办（若存在活跃重复推进操作会被仓储拦截并提示）。 */
    fun confirmDelete() {
        val target = _state.value.pendingDeleteTodo ?: return
        _state.update { it.copy(pendingDeleteTodo = null) }
        val calendar = lastCalendars.firstOrNull { it.id == target.calendarId }
        if (calendar?.isReadonly == true) {
            _state.update { it.copy(message = "所属清单为只读，无法删除") }
            return
        }
        viewModelScope.launch {
            val feedback = withContext(Dispatchers.IO) {
                try {
                    todos.markDeletedLocal(target.id)
                    "已删除待办" to true
                } catch (e: CancellationException) {
                    throw e
                } catch (e: IllegalStateException) {
                    Log.w(TAG, "删除待办被阻止", e)
                    (e.message ?: "当前状态不允许删除该待办") to false
                }
            }
            val (message, mutated) = feedback
            if (mutated) {
                mutationDispatcher.notifyChanged()
                _state.update { current ->
                    current.copy(
                        selectedTodoId = if (current.selectedTodoId == target.id) null else current.selectedTodoId,
                        message = message,
                    )
                }
            } else {
                _state.update { it.copy(message = message) }
            }
            refresh()
        }
    }

    private companion object {
        const val TAG = "CalWidgetTodos"
        const val KEY_COMPLETED_EXPANDED = "todos_completed_expanded"
        const val KEY_EXPANSION_INITIALIZED = "todos_expansion_initialized"
    }
}
