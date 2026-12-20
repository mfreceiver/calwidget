package cn.vectory.calwidget.ui.todos

import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import cn.vectory.calwidget.core.ical.VTodoEditor
import cn.vectory.calwidget.core.model.Calendar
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
    val pendingDeleteTodo: TodoRecord? = null,
    val isSyncing: Boolean = false,
    val message: String? = null,
    val nowMs: Long = System.currentTimeMillis(),
    val zone: ZoneId = ZoneId.systemDefault(),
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
        refresh()
    }

    /** 重新从本地 SQLite 加载可见待办清单与全部待办记录。 */
    fun refresh() {
        viewModelScope.launch {
            val nowMs = System.currentTimeMillis()
            val zone = ZoneId.systemDefault()
            val loaded = withContext(Dispatchers.IO) {
                val allCalendars = calendars.list()
                val visibleTodoCals = allCalendars.filter { it.isVisible && it.todosEnabled }
                val rawTodos = visibleTodoCals.flatMap { todos.listByCalendar(it.id, includeDeleted = false) }
                val activeOpMasterIds = recurrenceOps.listActive().mapTo(HashSet()) { it.masterTodoId }
                Triple(allCalendars, rawTodos, activeOpMasterIds)
            }
            val (allCalendars, rawTodos, activeOpMasterIds) = loaded
            lastCalendars = allCalendars
            lastRawTodos = rawTodos
            lastActiveRecurrenceIds = activeOpMasterIds
            _state.update { current ->
                val projection = buildTodoListProjection(
                    todos = rawTodos,
                    calendars = allCalendars,
                    collapsedIds = current.collapsedIds,
                    activeRecurrenceMasterIds = activeOpMasterIds,
                    nowMs = nowMs,
                    zone = zone,
                )
                current.copy(
                    loading = false,
                    projection = projection,
                    allCalendars = allCalendars,
                    hasVisibleTodoList = allCalendars.any { it.isVisible && it.todosEnabled },
                    nowMs = nowMs,
                    zone = zone,
                )
            }
        }
    }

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
                ),
            )
        }
    }

    /** 切换底部「已完成」折叠区。 */
    fun toggleCompletedExpanded() {
        _state.update { it.copy(completedExpanded = !it.completedExpanded) }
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
        _state.update { it.copy(selectedTodoId = null) }
    }

    fun requestDelete(todo: TodoRecord) {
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
                val currentlyCompleted = todo.isCompletedOrCancelled()
                try {
                    if (!currentlyCompleted && !todo.rrule.isNullOrBlank()) {
                        when (val result = advancer.completeRecurring(todo.id, now, zone)) {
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
    }
}
