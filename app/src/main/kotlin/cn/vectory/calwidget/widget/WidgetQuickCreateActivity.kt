package cn.vectory.calwidget.widget

import android.app.DatePickerDialog
import android.content.Intent
import android.os.Bundle
import android.util.Log
import android.view.WindowManager
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ArrowDropDown
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.SheetValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import cn.vectory.calwidget.ui.todos.KEY_TODO_QUICK_HANDOFF
import cn.vectory.calwidget.ui.todos.TodoBodyEditor
import cn.vectory.calwidget.ui.todos.TodoEditorDraftSnapshot
import cn.vectory.calwidget.ui.todos.TodoDueMode
import cn.vectory.calwidget.ui.todos.TodoPriorityLevel
import cn.vectory.calwidget.ui.todos.TodoReminderOption
import cn.vectory.calwidget.ui.todos.toPersistMap
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import cn.vectory.calwidget.core.caldav.HrefNormalizer
import cn.vectory.calwidget.core.ical.VTodoDraft
import cn.vectory.calwidget.core.ical.VTodoEditor
import cn.vectory.calwidget.core.ical.VTodoTime
import cn.vectory.calwidget.core.model.Account
import cn.vectory.calwidget.core.model.AppSettings
import cn.vectory.calwidget.core.model.Calendar
import cn.vectory.calwidget.core.model.CalendarColor
import cn.vectory.calwidget.core.model.ThemeMode
import cn.vectory.calwidget.core.model.TodoDefaultReminder
import cn.vectory.calwidget.core.model.TodoListPolicy
import cn.vectory.calwidget.core.storage.AccountRepository
import cn.vectory.calwidget.core.storage.CalendarRepository
import cn.vectory.calwidget.core.storage.SqlDatabase
import cn.vectory.calwidget.core.storage.TodoRepository
import cn.vectory.calwidget.core.sync.SyncCoordinator
import cn.vectory.calwidget.core.sync.toTodoFields
import cn.vectory.calwidget.data.settings.SettingsRepository
import cn.vectory.calwidget.data.settings.todoFallbackMessage
import cn.vectory.calwidget.di.SuiteMutationDispatcher
import cn.vectory.calwidget.ui.editor.DraftHandoff
import cn.vectory.calwidget.ui.navigation.DeepLink
import cn.vectory.calwidget.ui.navigation.Routes
import cn.vectory.calwidget.ui.quickcreate.QuickCreateHost
import cn.vectory.calwidget.ui.quickcreate.QuickCreateRequest
import cn.vectory.calwidget.ui.quickcreate.QuickCreateSheet
import cn.vectory.calwidget.ui.theme.CalWidgetTheme
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.UUID
import javax.inject.Inject

@AndroidEntryPoint
class WidgetQuickCreateActivity : AppCompatActivity() {
    @Inject lateinit var settingsRepository: SettingsRepository
    @Inject lateinit var db: SqlDatabase
    @Inject lateinit var calendars: CalendarRepository
    @Inject lateinit var accounts: AccountRepository
    @Inject lateinit var todos: TodoRepository
    @Inject lateinit var syncCoordinator: SyncCoordinator
    @Inject lateinit var mutationDispatcher: SuiteMutationDispatcher

    private val quickCreate: QuickCreateHost by viewModels()
    private val todoEditor by lazy { VTodoEditor() }

    private var switchableDraft by mutableStateOf(SwitchableQuickCreateDraft())
    private var currentWidgetId: Int = 0
    private var readActiveEventTitle: (() -> String)? = null

    /** 已初始化/刷新后的可写待办清单候选（按 TodoListPolicy 排序）。 */
    private var todoLists by mutableStateOf<List<Calendar>>(emptyList())
    private var todoListsLoaded by mutableStateOf(false)
    private var todoSaving by mutableStateOf(false)
    private var todoError by mutableStateOf<String?>(null)
    private var todoFallbackMessage by mutableStateOf<String?>(null)

    companion object {
        const val EXTRA_DATE = "date"
        const val EXTRA_TIME = "time"
        const val EXTRA_CALENDAR_ID = "calendarId"
        const val EXTRA_MODE = "mode"
        const val EXTRA_WIDGET_ID = "widgetId"

        const val MODE_EVENT = "event"
        const val MODE_TODO = "todo"
        const val MODE_SWITCHABLE = "switchable"

        private const val STATE_DRAFT = "calw_switchable_draft"
        private const val STATE_WIDGET_ID = "calw_widget_id"
        private const val TAG = "CalWidget"
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        window.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
        if (savedInstanceState == null) {
            open(intent)
        } else {
            currentWidgetId = savedInstanceState.getInt(STATE_WIDGET_ID, 0)
            savedInstanceState.getBundle(STATE_DRAFT)?.let { bundle ->
                val map = HashMap<String, String>()
                for (key in bundle.keySet()) {
                    bundle.getString(key)?.let { map[key] = it }
                }
                switchableDraft = SwitchableQuickCreateDraft.fromPersistence(map)
            }
        }
        setContent {
            val settings by settingsRepository.settings.collectAsStateWithLifecycle(initialValue = AppSettings.DEFAULT)
            val request by quickCreate.request.collectAsStateWithLifecycle()
            val darkTheme = when (settings.themeMode) {
                ThemeMode.SYSTEM -> isSystemInDarkTheme()
                ThemeMode.LIGHT -> false
                ThemeMode.DARK -> true
            }
            val sessionId = request?.sessionId
            val draft = switchableDraft
            val scope = rememberCoroutineScope()
            var resumeTick by remember { mutableIntStateOf(0) }
            val lifecycleOwner = LocalLifecycleOwner.current
            DisposableEffect(lifecycleOwner, sessionId) {
                val observer = LifecycleEventObserver { _, event ->
                    if (event == Lifecycle.Event.ON_RESUME) resumeTick++
                }
                lifecycleOwner.lifecycle.addObserver(observer)
                onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
            }

            // TODO 模式首次进入或切换回来时加载/刷新资格；只做一次预填，不因返回重复预填。
            LaunchedEffect(
                sessionId,
                draft.activeMode,
                draft.isSwitchable,
                resumeTick,
                settings.todosServerSyncEnabled,
                settings.defaultTodoCalendarId,
            ) {
                if (sessionId == null || draft.activeMode != QuickCreateMode.TODO) return@LaunchedEffect
                val loaded = withContext(Dispatchers.IO) {
                    try {
                        loadQuickTodo()
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Log.w(TAG, "加载待办快捷创建清单失败", e)
                        null
                    }
                }
                if (quickCreate.request.value?.sessionId != sessionId) return@LaunchedEffect
                if (loaded == null) {
                    todoLists = emptyList()
                    todoListsLoaded = true
                    todoError = "加载待办清单失败，请重试"
                    return@LaunchedEffect
                }
                todoLists = loaded.candidates
                todoListsLoaded = true
                todoError = null
                val current = switchableDraft.todoDraft
                if (!current.initialized) {
                    if (loaded.account == null) {
                        // 无账户时禁保存且不初始化目标；账户恢复后再首次初始化。
                        todoFallbackMessage = null
                        return@LaunchedEffect
                    }
                    val now = ZonedDateTime.now(ZoneId.systemDefault())
                    val initialized = initializeTodoQuickDraft(
                        draft = current,
                        settings = loaded.settings,
                        accountId = loaded.account.id,
                        accountGeneration = loaded.account.accountGeneration,
                        rows = loaded.candidates,
                        now = now,
                    ).copy(anchorDate = now.toLocalDate())
                    val resolution = TodoListPolicy.resolve(loaded.settings, loaded.candidates)
                    val fallback = if (initialized.fallbackConsumed) {
                        null
                    } else {
                        todoFallbackMessage(resolution, loaded.candidates)
                    }
                    todoFallbackMessage = fallback
                    switchableDraft = switchableDraft.updateTodoDraft {
                        initialized.copy(fallbackConsumed = true)
                    }
                } else {
                    var next = current
                    if (next.anchorDate == null) next = next.copy(anchorDate = LocalDate.now())
                    val account = loaded.account
                    if (account == null) {
                        // 身份不可用：旧目标不可自动沿用，待账户恢复后重新选择。
                        next = next.copy(calendarId = null, accountGeneration = null)
                    } else if (next.accountGeneration != account.accountGeneration) {
                        // 账户换代：清目标并要求重新确认，保留用户其余输入与已有初始化标记。
                        next = next.copy(
                            calendarId = null,
                            accountGeneration = account.accountGeneration,
                        )
                    }
                    if (next != current) {
                        switchableDraft = switchableDraft.updateTodoDraft { next }
                    }
                }
            }

            CalWidgetTheme(darkTheme = darkTheme, dynamicColor = settings.dynamicColor) {
                val currentDraft = switchableDraft
                if (currentDraft.activeMode == QuickCreateMode.TODO) {
                    val todoDraft = currentDraft.todoDraft
                    val selected = todoLists.firstOrNull { it.id == todoDraft.calendarId }
                    val noCandidates = todoListsLoaded && todoLists.isEmpty()
                    TodoQuickCreateSheet(
                        draft = currentDraft,
                        todoLists = todoLists,
                        listsLoaded = todoListsLoaded,
                        noCandidates = noCandidates,
                        selectedList = selected,
                        saving = todoSaving,
                        error = todoError,
                        fallbackMessage = todoFallbackMessage,
                        onTitleChange = { title ->
                            todoError = null
                            switchableDraft = switchableDraft.updateTitle(title)
                        },
                        onDescriptionChange = { value ->
                            if (!todoSaving) switchableDraft = switchableDraft.updateTodoDraft { it.copy(description = value) }
                        },
                        onSwitchToEvent = {
                            if (currentDraft.isSwitchable) {
                                todoError = null
                                val currentTitle = switchableDraft.sharedTitle
                                request?.let { session ->
                                    quickCreate.editor(session).onTitleChange(currentTitle)
                                }
                                switchableDraft = switchableDraft.switchTo(QuickCreateMode.EVENT, currentTitle)
                            }
                        },
                        onDuePresetChange = { preset ->
                            todoError = null
                            val today = LocalDate.now()
                            switchableDraft = switchableDraft.updateTodoDraft {
                                it.selectDue(preset, date = null, today = today)
                            }
                        },
                        onCustomDateChange = { date ->
                            todoError = null
                            val today = LocalDate.now()
                            switchableDraft = switchableDraft.updateTodoDraft {
                                it.selectDue(TodoDuePreset.CUSTOM, date = date, today = today)
                            }
                        },
                        onPriorityChange = { priority ->
                            todoError = null
                            switchableDraft = switchableDraft.updateTodoDraft { it.copy(priority = priority) }
                        },
                        onReminderChange = { active ->
                            todoError = null
                            switchableDraft = switchableDraft.updateTodoDraft {
                                it.copy(reminderPreset = TodoDefaultReminder.AT_DUE, reminderCancelled = !active)
                            }
                        },
                        onCalendarChange = { calendarId ->
                            todoError = null
                            val generation = accountGenerationForSelection()
                            switchableDraft = switchableDraft.updateTodoDraft {
                                it.copy(
                                    calendarId = calendarId,
                                    accountGeneration = generation ?: it.accountGeneration,
                                )
                            }
                        },
                        onFullEditor = {
                            val td = switchableDraft.todoDraft
                            val due = td.resolveDueDate(LocalDate.now())
                            val snapshot = TodoEditorDraftSnapshot(
                                initialized = true, accountGeneration = td.accountGeneration, calendarId = td.calendarId,
                                title = switchableDraft.sharedTitle, description = td.description,
                                dueMode = if (due == null) TodoDueMode.NONE else TodoDueMode.ALL_DAY, dueDate = due,
                                priority = TodoPriorityLevel.fromRfc(td.priority.rfcValue),
                                priorityModified = true, dueModified = true,
                                reminder = if (td.reminders().isNotEmpty()) TodoReminderOption.AT_TIME else TodoReminderOption.NONE,
                                reminderPreset = td.reminderPreset, reminderOverridden = td.reminderCancelled,
                            )
                            val bundle = Bundle().apply { snapshot.toPersistMap().forEach { (key, value) -> putString(key, value) } }
                            startActivity(DeepLink.intent(this@WidgetQuickCreateActivity, Routes.todoEditor()).putExtra(KEY_TODO_QUICK_HANDOFF, bundle))
                            finish()
                        },
                        onSave = {
                            if (todoSaving) return@TodoQuickCreateSheet
                            val title = switchableDraft.sharedTitle.trim()
                            val snapshot = switchableDraft.todoDraft
                            if (title.isEmpty()) {
                                todoError = "请输入待办标题"
                                return@TodoQuickCreateSheet
                            }
                            if (!snapshot.initialized) {
                                todoError = "当前没有可用的待办清单"
                                return@TodoQuickCreateSheet
                            }
                            if (selected == null) {
                                todoError = "所选清单已不可用，请重新选择"
                                return@TodoQuickCreateSheet
                            }
                            val activeSessionId = quickCreate.request.value?.sessionId
                            todoSaving = true
                            todoError = null
                            scope.launch {
                                val outcome = saveTodo(title = title, draft = snapshot)
                                if (quickCreate.request.value?.sessionId != activeSessionId) {
                                    return@launch
                                }
                                todoSaving = false
                                if (outcome.saved) {
                                    request?.let { quickCreate.close(it.sessionId, saved = true) }
                                    finish()
                                } else {
                                    todoError = outcome.message
                                    outcome.updatedLists?.let { todoLists = it }
                                    if (outcome.resetTarget) {
                                        switchableDraft = switchableDraft.updateTodoDraft { td ->
                                            td.copy(
                                                calendarId = null,
                                                accountGeneration = outcome.accountGeneration,
                                            )
                                        }
                                    }
                                }
                            }
                        },
                        onOpenTodoLists = {
                            startActivity(DeepLink.intent(this@WidgetQuickCreateActivity, Routes.SETTINGS_TODO_LISTS))
                            finish()
                        },
                        onOpenTodoSync = {
                            startActivity(
                                DeepLink.intent(
                                    this@WidgetQuickCreateActivity,
                                    Routes.settingsSync(Routes.FOCUS_TODOS),
                                ),
                            )
                            finish()
                        },
                        onCancel = {
                            request?.let { quickCreate.close(it.sessionId) }
                            finish()
                        },
                    )
                } else {
                    request?.let { session ->
                        val eventVm = quickCreate.editor(session)
                        readActiveEventTitle = { eventVm.state.value.title }
                        key(session.sessionId) {
                            QuickCreateSheet(
                                vm = eventVm,
                                onOpenFullEditor = { pending ->
                                    if (quickCreate.close(session.sessionId)) {
                                        startActivity(
                                            DeepLink.intent(this@WidgetQuickCreateActivity, Routes.editor(Routes.NEW_EVENT_ID))
                                                .putExtra(DraftHandoff.EXTRA_HANDOFF, pending.toBundle()),
                                        )
                                        finish()
                                    }
                                },
                                onSaved = { if (quickCreate.close(session.sessionId, saved = true)) finish() },
                                onCancelled = { if (quickCreate.close(session.sessionId)) finish() },
                                headerContent = if (currentDraft.isSwitchable) {
                                    {
                                        Row(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .padding(horizontal = 20.dp, vertical = 4.dp),
                                            horizontalArrangement = Arrangement.Center,
                                        ) {
                                            QuickCreateModeSwitcher(
                                                activeMode = QuickCreateMode.EVENT,
                                                onSelect = { targetMode ->
                                                    if (targetMode == QuickCreateMode.TODO) {
                                                        val title = eventVm.state.value.title
                                                        switchableDraft = switchableDraft.switchTo(QuickCreateMode.TODO, title)
                                                    }
                                                },
                                            )
                                        }
                                    }
                                } else null,
                            )
                        }
                    }
                }
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putInt(STATE_WIDGET_ID, currentWidgetId)
        val bundle = Bundle()
        for ((k, v) in switchableDraft.snapshotForPersistence()) {
            bundle.putString(k, v)
        }
        outState.putBundle(STATE_DRAFT, bundle)
        super.onSaveInstanceState(outState)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        open(intent)
    }

    private fun open(intent: Intent) {
        val rawMode = intent.getStringExtra(EXTRA_MODE)?.trim()?.lowercase()
        val isSwitchable = rawMode == MODE_SWITCHABLE
        val initialMode = when (rawMode) {
            MODE_TODO -> QuickCreateMode.TODO
            else -> QuickCreateMode.EVENT
        }
        val incomingWidgetId = intent.getIntExtra(EXTRA_WIDGET_ID, 0)
        // 先同步当前活动模式的已输入标题，防止 onNewIntent 丢失日程表单里尚未同步的标题
        val currentActiveTitle = if (switchableDraft.activeMode == QuickCreateMode.EVENT) {
            readActiveEventTitle?.invoke() ?: switchableDraft.sharedTitle
        } else {
            switchableDraft.sharedTitle
        }
        val sameWidget = incomingWidgetId != 0 && incomingWidgetId == currentWidgetId
        val sameMode = isSwitchable == switchableDraft.isSwitchable &&
            (isSwitchable || initialMode == switchableDraft.activeMode)
        val sameActiveSession = sameWidget && sameMode &&
            quickCreate.request.value != null
        if (sameActiveSession) {
            // 同一挂件同一会话重复点击：保留双草稿与现有日程编辑器，仅同步标题，绝不清空用户已输入内容
            switchableDraft = switchableDraft.updateTitle(currentActiveTitle)
            return
        }
        val preservedTitle = if (isSwitchable && sameWidget) {
            currentActiveTitle
        } else {
            ""
        }
        currentWidgetId = incomingWidgetId
        lastLoadedAccountGeneration = null
        todoLists = emptyList()
        todoListsLoaded = false
        todoSaving = false
        todoError = null
        todoFallbackMessage = null
        switchableDraft = SwitchableQuickCreateDraft(
            activeMode = initialMode,
            isSwitchable = isSwitchable,
            sharedTitle = preservedTitle,
        )
        quickCreate.open(
            QuickCreateRequest(
                intent.getStringExtra(EXTRA_DATE),
                intent.getStringExtra(EXTRA_TIME),
                intent.getStringExtra(EXTRA_CALENDAR_ID),
            ),
        )
    }

    private fun accountGenerationForSelection(): Int? = lastLoadedAccountGeneration

    private var lastLoadedAccountGeneration: Int? = null

    private data class QuickTodoLoad(
        val account: Account?,
        val settings: AppSettings,
        val candidates: List<Calendar>,
    )

    private suspend fun loadQuickTodo(): QuickTodoLoad {
        val account = accounts.get()
        val settings = settingsRepository.current()
        val rows = calendars.list()
        val candidates = if (account == null) {
            emptyList()
        } else {
            TodoListPolicy.candidates(settings, account.id, rows)
        }
        lastLoadedAccountGeneration = account?.accountGeneration
        return QuickTodoLoad(account, settings, candidates)
    }

    private data class TodoSaveOutcome(
        val saved: Boolean,
        val message: String? = null,
        val updatedLists: List<Calendar>? = null,
        val resetTarget: Boolean = false,
        val accountGeneration: Int? = null,
    )

    private suspend fun saveTodo(
        title: String,
        draft: TodoQuickDraft,
    ): TodoSaveOutcome = withContext(Dispatchers.IO) {
        try {
            var outcome: TodoSaveOutcome? = null
            syncCoordinator.runExclusive {
                val account = accounts.get()
                val settings = settingsRepository.current()
                val rows = calendars.list()
                val candidates = if (account == null) {
                    emptyList()
                } else {
                    TodoListPolicy.candidates(settings, account.id, rows)
                }
                val generation = account?.accountGeneration
                if (account == null || draft.accountGeneration == null || draft.accountGeneration != generation) {
                    outcome = TodoSaveOutcome(
                        saved = false,
                        message = "所选清单已不可用，请重新选择",
                        updatedLists = candidates,
                        resetTarget = true,
                        accountGeneration = generation,
                    )
                    return@runExclusive
                }
                val selectedId = draft.calendarId
                val selected = selectedId?.let { id -> candidates.firstOrNull { it.id == id } }
                if (selected == null) {
                    outcome = TodoSaveOutcome(
                        saved = false,
                        message = "所选清单已不可用，请重新选择",
                        updatedLists = candidates,
                        accountGeneration = generation,
                    )
                    return@runExclusive
                }
                val now = Instant.now()
                val zone = ZoneId.systemDefault()
                val today = now.atZone(zone).toLocalDate()
                val effectiveDraft = if (draft.anchorDate == null) draft.copy(anchorDate = today) else draft
                val dueDate = effectiveDraft.resolveDueDate(today)
                val reminders = effectiveDraft.reminders()
                val uid = UUID.randomUUID().toString()
                val targetHref = HrefNormalizer.collectionResourcePath(selected.remoteUrl, "$uid.ics")
                    ?: run {
                        outcome = TodoSaveOutcome(
                            saved = false,
                            message = "所属清单路径无效",
                            updatedLists = candidates,
                            accountGeneration = generation,
                        )
                        return@runExclusive
                    }
                val vtodoDraft = VTodoDraft(
                    summary = title,
                    description = effectiveDraft.description.takeIf { it.isNotEmpty() },
                    status = "NEEDS-ACTION",
                    priority = effectiveDraft.priority.rfcValue,
                    due = dueDate?.let { VTodoTime.AllDay(it) },
                    reminders = reminders,
                )
                val ics = todoEditor.create(vtodoDraft, uid, now, zone)
                val index = todoEditor.index(ics, uid, zone)
                todos.insertLocal(
                    calendarId = selected.id,
                    uid = uid,
                    targetHref = targetHref,
                    icalendarData = ics,
                    fields = index.toTodoFields(),
                )
                // 提交后立即派发，界面销毁或切换会话不会跳过同步和提醒刷新。
                mutationDispatcher.notifyChanged()
                outcome = TodoSaveOutcome(saved = true)
            }
            outcome ?: TodoSaveOutcome(saved = false, message = "保存待办失败，请重试")
        } catch (e: CancellationException) {
            throw e
        } catch (e: IllegalStateException) {
            Log.w(TAG, "快捷创建待办状态错误", e)
            TodoSaveOutcome(saved = false, message = e.message ?: "当前状态不允许保存待办")
        } catch (e: IllegalArgumentException) {
            Log.w(TAG, "快捷创建待办参数错误", e)
            TodoSaveOutcome(saved = false, message = e.message ?: "待办内容无效，请检查后重试")
        } catch (e: Exception) {
            Log.w(TAG, "快捷创建待办失败", e)
            TodoSaveOutcome(saved = false, message = "保存待办失败，请重试")
        }
    }
}

@Composable
private fun QuickCreateModeSwitcher(
    activeMode: QuickCreateMode,
    onSelect: (QuickCreateMode) -> Unit,
    modifier: Modifier = Modifier,
) {
    SingleChoiceSegmentedButtonRow(modifier = modifier.fillMaxWidth()) {
        SegmentedButton(
            selected = activeMode == QuickCreateMode.EVENT,
            onClick = { onSelect(QuickCreateMode.EVENT) },
            shape = SegmentedButtonDefaults.itemShape(index = 0, count = 2),
            label = { Text("日程") },
        )
        SegmentedButton(
            selected = activeMode == QuickCreateMode.TODO,
            onClick = { onSelect(QuickCreateMode.TODO) },
            shape = SegmentedButtonDefaults.itemShape(index = 1, count = 2),
            label = { Text("待办") },
        )
    }
}

@OptIn(ExperimentalLayoutApi::class, ExperimentalMaterial3Api::class)
@Composable
private fun TodoQuickCreateSheet(
    draft: SwitchableQuickCreateDraft,
    todoLists: List<Calendar>,
    listsLoaded: Boolean,
    noCandidates: Boolean,
    selectedList: Calendar?,
    saving: Boolean,
    error: String?,
    fallbackMessage: String?,
    onTitleChange: (String) -> Unit,
    onDescriptionChange: (String) -> Unit,
    onSwitchToEvent: () -> Unit,
    onDuePresetChange: (TodoDuePreset) -> Unit,
    onCustomDateChange: (LocalDate) -> Unit,
    onPriorityChange: (TodoQuickPriority) -> Unit,
    onReminderChange: (Boolean) -> Unit,
    onCalendarChange: (String) -> Unit,
    onSave: () -> Unit,
    onFullEditor: () -> Unit,
    onOpenTodoLists: () -> Unit,
    onOpenTodoSync: () -> Unit,
    onCancel: () -> Unit,
) {
    val context = LocalContext.current
    val today = LocalDate.now()
    val todoDraft = draft.todoDraft
    val anchor = todoDraft.anchorDate ?: today
    var menuExpanded by remember { mutableStateOf(false) }
    var bodyExpanded by remember { mutableStateOf(todoDraft.description.isNotEmpty()) }
    val titleFocus = remember { FocusRequester() }
    val savingNow by rememberUpdatedState(saving)
    val sheetState = rememberModalBottomSheetState(
        skipPartiallyExpanded = true,
        confirmValueChange = { it != SheetValue.Hidden || !savingNow },
    )
    val dateFmt = remember { DateTimeFormatter.ofPattern("M月d日") }
    val customSeed = todoDraft.customDate ?: today
    val currentDueDate = todoDraft.resolveDueDate(today)
    val reminderActive = todoDraft.reminderPreset == TodoDefaultReminder.AT_DUE &&
        !todoDraft.reminderCancelled && currentDueDate != null
    val invalidSelection = listsLoaded && !noCandidates &&
        todoDraft.calendarId != null && selectedList == null

    ModalBottomSheet(
        onDismissRequest = { if (!savingNow) onCancel() },
        sheetState = sheetState,
    ) {
        LaunchedEffect(sheetState.isVisible) {
            if (sheetState.isVisible) titleFocus.requestFocus()
        }
        Column(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier
                    .weight(1f, fill = false)
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 18.dp, vertical = 14.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "新建待办",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.weight(1f),
                    )
                    IconButton(onClick = onCancel, enabled = !saving) {
                        Icon(Icons.Outlined.Close, contentDescription = "关闭")
                    }
                }

                if (draft.isSwitchable) {
                    QuickCreateModeSwitcher(
                        activeMode = QuickCreateMode.TODO,
                        onSelect = { mode ->
                            if (!saving && mode == QuickCreateMode.EVENT) onSwitchToEvent()
                        },
                    )
                }

                OutlinedTextField(
                    value = draft.sharedTitle,
                    onValueChange = onTitleChange,
                    label = { Text("待办标题") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth().focusRequester(titleFocus),
                    enabled = !saving,
                )
                TextButton(onClick = { bodyExpanded = !bodyExpanded }) { Text(if (bodyExpanded) "收起正文" else "添加正文") }
                if (bodyExpanded) { TodoBodyEditor(value = todoDraft.description, onValueChange = onDescriptionChange, modifier = Modifier.fillMaxWidth()) }

                if (fallbackMessage != null) {
                    Text(
                        text = fallbackMessage,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }

                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        text = "截止日期",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        TodoDuePreset.entries.forEach { preset ->
                            val label = when (preset) {
                                TodoDuePreset.NONE -> preset.label
                                TodoDuePreset.TODAY -> "今天 ${dateFmt.format(anchor)}"
                                TodoDuePreset.TOMORROW -> "明天 ${dateFmt.format(anchor.plusDays(1))}"
                                TodoDuePreset.CUSTOM -> if (todoDraft.duePreset == TodoDuePreset.CUSTOM) {
                                    dateFmt.format(todoDraft.customDate ?: today)
                                } else {
                                    preset.label
                                }
                            }
                            FilterChip(
                                selected = todoDraft.duePreset == preset,
                                enabled = !saving,
                                onClick = {
                                    if (preset == TodoDuePreset.CUSTOM) {
                                        DatePickerDialog(
                                            context,
                                            { _, year, month, day ->
                                                onCustomDateChange(LocalDate.of(year, month + 1, day))
                                            },
                                            customSeed.year,
                                            customSeed.monthValue - 1,
                                            customSeed.dayOfMonth,
                                        ).show()
                                    } else {
                                        onDuePresetChange(preset)
                                    }
                                },
                                label = { Text(label) },
                            )
                        }
                    }
                }

                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        text = "提醒",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        val reminderText = when {
                            currentDueDate == null -> "无截止日期（不提醒）"
                            reminderActive -> "当天 09:00"
                            else -> "不提醒"
                        }
                        if (reminderActive) {
                            TodoQuickReminderSummary(
                                text = reminderText,
                                onCancel = { if (!saving) onReminderChange(false) },
                            )
                        } else if (currentDueDate != null) {
                            TextButton(onClick = { onReminderChange(true) }, enabled = !saving) {
                                Text("开启当天 09:00 提醒")
                            }
                        } else {
                            Text(
                                text = reminderText,
                                style = MaterialTheme.typography.bodyMedium,
                            )
                        }
                    }
                }

                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        text = "优先级",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        TodoQuickPriority.entries.forEach { level ->
                            FilterChip(
                                selected = todoDraft.priority == level,
                                enabled = !saving,
                                onClick = { onPriorityChange(level) },
                                label = { Text(level.label) },
                            )
                        }
                    }
                }

                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        text = "所属清单",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    if (!listsLoaded) {
                        CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
                    } else if (todoLists.isEmpty()) {
                        Text(
                            text = "当前没有可用的待办清单",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(
                                onClick = onOpenTodoLists,
                                enabled = !saving,
                                modifier = Modifier.weight(1f),
                            ) {
                                Text("前往清单管理")
                            }
                            OutlinedButton(
                                onClick = onOpenTodoSync,
                                enabled = !saving,
                                modifier = Modifier.weight(1f),
                            ) {
                                Text("前往同步设置")
                            }
                        }
                    } else {
                        Box {
                            OutlinedButton(
                                onClick = { menuExpanded = true },
                                enabled = !saving,
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                val dotColor = selectedList?.let { Color(CalendarColor.parseArgb(it.effectiveColor)) }
                                    ?: MaterialTheme.colorScheme.outline
                                Box(
                                    modifier = Modifier
                                        .size(10.dp)
                                        .clip(CircleShape)
                                        .background(dotColor),
                                )
                                Spacer(Modifier.width(8.dp))
                                Text(
                                    text = selectedList?.displayName ?: "选择待办清单",
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f),
                                )
                                Icon(Icons.Outlined.ArrowDropDown, contentDescription = null)
                            }
                            DropdownMenu(
                                expanded = menuExpanded,
                                onDismissRequest = { menuExpanded = false },
                            ) {
                                todoLists.forEach { cal ->
                                    val dotColor = Color(CalendarColor.parseArgb(cal.effectiveColor))
                                    DropdownMenuItem(
                                        text = {
                                            Row(verticalAlignment = Alignment.CenterVertically) {
                                                Box(
                                                    modifier = Modifier
                                                        .size(10.dp)
                                                        .clip(CircleShape)
                                                        .background(dotColor),
                                                )
                                                Spacer(Modifier.width(8.dp))
                                                Text(cal.displayName, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                            }
                                        },
                                        onClick = {
                                            menuExpanded = false
                                            onCalendarChange(cal.id)
                                        },
                                    )
                                }
                            }
                        }
                        if (invalidSelection) {
                            Text(
                                text = "所选清单已不可用，请重新选择",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error,
                            )
                        }
                    }
                }

                if (!error.isNullOrBlank()) {
                    Text(
                        text = error,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }

            }
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.End,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TextButton(onClick = onFullEditor, enabled = !saving && todoDraft.initialized) { Text("完整编辑") }
                TextButton(onClick = onCancel, enabled = !saving) {
                    Text("取消")
                }
                Spacer(Modifier.width(8.dp))
                Button(
                    onClick = onSave,
                    enabled = !saving && selectedList != null && !noCandidates,
                ) {
                    if (saving) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(16.dp),
                            strokeWidth = 2.dp,
                            color = MaterialTheme.colorScheme.onPrimary,
                        )
                        Spacer(Modifier.width(6.dp))
                    }
                    Text("保存待办")
                }
            }
        }
    }
}

@Composable
internal fun TodoQuickReminderSummary(text: String, onCancel: () -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(text, modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
        TextButton(onClick = onCancel) { Text("取消提醒") }
    }
}
