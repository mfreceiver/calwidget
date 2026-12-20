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
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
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
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import cn.vectory.calwidget.core.caldav.HrefNormalizer
import cn.vectory.calwidget.core.ical.VTodoDraft
import cn.vectory.calwidget.core.ical.VTodoEditor
import cn.vectory.calwidget.core.ical.VTodoTime
import cn.vectory.calwidget.core.model.AppSettings
import cn.vectory.calwidget.core.model.Calendar
import cn.vectory.calwidget.core.model.CalendarColor
import cn.vectory.calwidget.core.model.ThemeMode
import cn.vectory.calwidget.core.storage.CalendarRepository
import cn.vectory.calwidget.core.storage.SqlDatabase
import cn.vectory.calwidget.core.storage.TodoRepository
import cn.vectory.calwidget.core.sync.SyncSource
import cn.vectory.calwidget.core.sync.toTodoFields
import cn.vectory.calwidget.data.settings.SettingsRepository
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
import java.time.format.DateTimeFormatter
import java.util.UUID
import javax.inject.Inject

@AndroidEntryPoint
class WidgetQuickCreateActivity : AppCompatActivity() {
    @Inject lateinit var settingsRepository: SettingsRepository
    @Inject lateinit var db: SqlDatabase
    @Inject lateinit var calendars: CalendarRepository
    @Inject lateinit var mutationDispatcher: SuiteMutationDispatcher

    private val quickCreate: QuickCreateHost by viewModels()
    private val todoRepo by lazy { TodoRepository(db) }
    private val todoEditor by lazy { VTodoEditor() }

    private var switchableDraft by mutableStateOf(SwitchableQuickCreateDraft())
    private var currentWidgetId: Int = 0
    private var readActiveEventTitle: (() -> String)? = null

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
            val draft = switchableDraft
            val scope = rememberCoroutineScope()

            var writableTodoLists by remember { mutableStateOf<List<Calendar>>(emptyList()) }
            var listsLoaded by remember { mutableStateOf(false) }
            var savingTodo by remember { mutableStateOf(false) }
            var todoError by remember { mutableStateOf<String?>(null) }

            LaunchedEffect(draft.activeMode, draft.isSwitchable, currentWidgetId) {
                if (draft.activeMode == QuickCreateMode.TODO || draft.isSwitchable) {
                    val loaded = withContext(Dispatchers.IO) {
                        try {
                            calendars.list().filter { it.isTodoEditable }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            Log.w(TAG, "加载可写待办清单失败", e)
                            emptyList()
                        }
                    }
                    writableTodoLists = loaded
                    listsLoaded = true
                    if (switchableDraft.todoDraft.calendarId == null && loaded.isNotEmpty()) {
                        // 默认清单：优先独立 VTODO 集合，其次混合 / 未声明集合（保持排序）
                        val preferred = Calendar.preferIndependentTodoLists(loaded)
                        val defaultList = settings.defaultCalendarId?.takeIf { id -> loaded.any { it.id == id } }
                            ?: preferred.first().id
                        switchableDraft = switchableDraft.updateTodoDraft { it.copy(calendarId = defaultList) }
                    }
                }
            }

            CalWidgetTheme(darkTheme = darkTheme, dynamicColor = settings.dynamicColor) {
                if (draft.activeMode == QuickCreateMode.TODO) {
                    TodoQuickCreateCard(
                        draft = draft,
                        todoLists = writableTodoLists,
                        listsLoaded = listsLoaded,
                        saving = savingTodo,
                        error = todoError,
                        onTitleChange = { title ->
                            todoError = null
                            switchableDraft = switchableDraft.updateTitle(title)
                        },
                        onSwitchToEvent = {
                            if (draft.isSwitchable) {
                                todoError = null
                                val currentTitle = switchableDraft.sharedTitle
                                request?.let { session ->
                                    quickCreate.editor(session).onTitleChange(currentTitle)
                                }
                                switchableDraft = switchableDraft.switchTo(QuickCreateMode.EVENT, currentTitle)
                            }
                        },
                        onDuePresetChange = { preset ->
                            switchableDraft = switchableDraft.updateTodoDraft { it.copy(duePreset = preset) }
                        },
                        onCustomDateChange = { date ->
                            switchableDraft = switchableDraft.updateTodoDraft {
                                it.copy(duePreset = TodoDuePreset.CUSTOM, customDate = date)
                            }
                        },
                        onPriorityChange = { priority ->
                            switchableDraft = switchableDraft.updateTodoDraft { it.copy(priority = priority) }
                        },
                        onCalendarChange = { calendarId ->
                            todoError = null
                            switchableDraft = switchableDraft.updateTodoDraft { it.copy(calendarId = calendarId) }
                        },
                        onSave = {
                            val title = switchableDraft.sharedTitle.trim()
                            val selectedCalendarId = switchableDraft.todoDraft.calendarId
                            if (title.isEmpty()) {
                                todoError = "请输入待办标题"
                                return@TodoQuickCreateCard
                            }
                            if (selectedCalendarId == null) {
                                todoError = "当前没有可编辑的待办清单"
                                return@TodoQuickCreateCard
                            }
                            if (savingTodo) return@TodoQuickCreateCard
                            savingTodo = true
                            todoError = null
                            scope.launch {
                                val result = saveTodo(
                                    title = title,
                                    calendarId = selectedCalendarId,
                                    todoDraft = switchableDraft.todoDraft,
                                )
                                savingTodo = false
                                if (result == null) {
                                    mutationDispatcher.notifyChanged()
                                    request?.let { quickCreate.close(it.sessionId, saved = true) }
                                    finish()
                                } else {
                                    todoError = result
                                }
                            }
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
                                headerContent = if (draft.isSwitchable) {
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
        val sameActiveSession = incomingWidgetId == currentWidgetId &&
            isSwitchable == switchableDraft.isSwitchable &&
            (isSwitchable || initialMode == switchableDraft.activeMode) &&
            quickCreate.request.value != null
        if (sameActiveSession) {
            // 同一挂件重复点击：保留双草稿与现有日程编辑器，仅同步标题，绝不清空用户已输入内容
            switchableDraft = switchableDraft.updateTitle(currentActiveTitle)
            return
        }
        val preservedTitle = if (isSwitchable && incomingWidgetId == currentWidgetId) {
            currentActiveTitle
        } else {
            ""
        }
        currentWidgetId = incomingWidgetId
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

    private suspend fun saveTodo(
        title: String,
        calendarId: String,
        todoDraft: TodoQuickDraft,
    ): String? = withContext(Dispatchers.IO) {
        try {
            val cal = calendars.get(calendarId) ?: return@withContext "所选待办清单不存在"
            if (!cal.isTodoEditable) return@withContext "所选待办清单当前不可写"
            val zone = ZoneId.systemDefault()
            val today = LocalDate.now(zone)
            val now = Instant.now()
            val dueDate = todoDraft.resolveDueDate(today)
            val uid = UUID.randomUUID().toString()
            val targetHref = HrefNormalizer.collectionResourcePath(cal.remoteUrl, "$uid.ics")
                ?: return@withContext "所属清单路径无效"
            val vtodoDraft = VTodoDraft(
                summary = title,
                status = "NEEDS-ACTION",
                priority = todoDraft.priority.rfcValue,
                due = dueDate?.let { VTodoTime.AllDay(it) },
            )
            val ics = todoEditor.create(vtodoDraft, uid, now, zone)
            val index = todoEditor.index(ics, uid, zone)
            todoRepo.insertLocal(
                calendarId = cal.id,
                uid = uid,
                targetHref = targetHref,
                icalendarData = ics,
                fields = index.toTodoFields(),
            )
            null
        } catch (e: CancellationException) {
            throw e
        } catch (e: IllegalStateException) {
            Log.w(TAG, "快捷创建待办状态错误", e)
            e.message ?: "当前状态不允许保存待办"
        } catch (e: IllegalArgumentException) {
            Log.w(TAG, "快捷创建待办参数错误", e)
            e.message ?: "待办内容无效，请检查后重试"
        } catch (e: Exception) {
            Log.w(TAG, "快捷创建待办失败", e)
            "保存待办失败，请重试"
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

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun TodoQuickCreateCard(
    draft: SwitchableQuickCreateDraft,
    todoLists: List<Calendar>,
    listsLoaded: Boolean,
    saving: Boolean,
    error: String?,
    onTitleChange: (String) -> Unit,
    onSwitchToEvent: () -> Unit,
    onDuePresetChange: (TodoDuePreset) -> Unit,
    onCustomDateChange: (LocalDate) -> Unit,
    onPriorityChange: (TodoQuickPriority) -> Unit,
    onCalendarChange: (String) -> Unit,
    onSave: () -> Unit,
    onCancel: () -> Unit,
) {
    val context = LocalContext.current
    val today = remember { LocalDate.now() }
    var menuExpanded by remember { mutableStateOf(false) }
    val selectedList = todoLists.firstOrNull { it.id == draft.todoDraft.calendarId }
    val dateFmt = remember { DateTimeFormatter.ofPattern("M月d日") }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black.copy(alpha = 0.28f))
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = onCancel,
            ),
        contentAlignment = Alignment.Center,
    ) {
        Surface(
            modifier = Modifier
                .safeDrawingPadding()
                .padding(horizontal = 20.dp, vertical = 16.dp)
                .fillMaxWidth()
                .widthIn(max = 420.dp)
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = {},
                ),
            shape = RoundedCornerShape(24.dp),
            tonalElevation = 6.dp,
            shadowElevation = 8.dp,
        ) {
            Column(
                modifier = Modifier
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
                    IconButton(onClick = onCancel) {
                        Icon(Icons.Outlined.Close, contentDescription = "关闭")
                    }
                }

                if (draft.isSwitchable) {
                    QuickCreateModeSwitcher(
                        activeMode = QuickCreateMode.TODO,
                        onSelect = { mode ->
                            if (mode == QuickCreateMode.EVENT) onSwitchToEvent()
                        },
                    )
                }

                OutlinedTextField(
                    value = draft.sharedTitle,
                    onValueChange = onTitleChange,
                    label = { Text("待办标题") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                    enabled = !saving,
                )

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
                            val label = if (preset == TodoDuePreset.CUSTOM && draft.todoDraft.duePreset == TodoDuePreset.CUSTOM) {
                                (draft.todoDraft.customDate ?: today).format(dateFmt)
                            } else {
                                preset.label
                            }
                            FilterChip(
                                selected = draft.todoDraft.duePreset == preset,
                                onClick = {
                                    if (preset == TodoDuePreset.CUSTOM) {
                                        val seed = draft.todoDraft.customDate ?: today
                                        DatePickerDialog(
                                            context,
                                            { _, year, month, day ->
                                                onCustomDateChange(LocalDate.of(year, month + 1, day))
                                            },
                                            seed.year,
                                            seed.monthValue - 1,
                                            seed.dayOfMonth,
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
                        text = "优先级",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        TodoQuickPriority.entries.forEach { level ->
                            FilterChip(
                                selected = draft.todoDraft.priority == level,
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
                            text = "当前没有可编辑的待办清单",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                    } else {
                        Box {
                            OutlinedButton(
                                onClick = { menuExpanded = true },
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                val dotColor = selectedList?.let { Color(CalendarColor.parseArgb(it.effectiveColor).toInt()) }
                                    ?: MaterialTheme.colorScheme.primary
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
                                    val dotColor = Color(CalendarColor.parseArgb(cal.effectiveColor).toInt())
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
                    }
                }

                if (!error.isNullOrBlank()) {
                    Text(
                        text = error,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }

                Spacer(Modifier.height(2.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    TextButton(onClick = onCancel, enabled = !saving) {
                        Text("取消")
                    }
                    Spacer(Modifier.width(8.dp))
                    Button(
                        onClick = onSave,
                        enabled = !saving && todoLists.isNotEmpty(),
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
}
