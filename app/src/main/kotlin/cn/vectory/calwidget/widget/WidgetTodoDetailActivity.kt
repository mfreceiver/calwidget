package cn.vectory.calwidget.widget

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.util.Log
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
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
import androidx.compose.material.icons.automirrored.outlined.Notes
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.Flag
import androidx.compose.material.icons.outlined.Notifications
import androidx.compose.material.icons.outlined.RadioButtonUnchecked
import androidx.compose.material.icons.outlined.Repeat
import androidx.compose.material.icons.outlined.Schedule
import androidx.compose.material.icons.outlined.TaskAlt
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Shapes
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import cn.vectory.calwidget.core.ical.RruleSummaryFormatter
import cn.vectory.calwidget.core.ical.VTodoEditor
import cn.vectory.calwidget.core.model.AppSettings
import cn.vectory.calwidget.core.model.Calendar
import cn.vectory.calwidget.core.model.CalendarColor
import cn.vectory.calwidget.core.model.ThemeMode
import cn.vectory.calwidget.core.storage.CalendarRepository
import cn.vectory.calwidget.core.storage.ResourceSyncStatus
import cn.vectory.calwidget.core.storage.SqlDatabase
import cn.vectory.calwidget.core.storage.TodoOutboxRepository
import cn.vectory.calwidget.core.storage.TodoRecurrenceOpRepository
import cn.vectory.calwidget.core.storage.TodoRecord
import cn.vectory.calwidget.core.storage.TodoRepository
import cn.vectory.calwidget.core.sync.CompleteRecurringResult
import cn.vectory.calwidget.core.sync.VTodoRecurrenceAdvancer
import cn.vectory.calwidget.core.sync.safeStoredPushError
import cn.vectory.calwidget.core.sync.toTodoFields
import cn.vectory.calwidget.data.settings.SettingsRepository
import cn.vectory.calwidget.di.SuiteMutationDispatcher
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import javax.inject.Inject

/**
 * 桌面挂件待办行点击 → 只读悬浮详情卡片（docs/REQUIREMENTS.md §9.5）。
 *
 * 透明 Dialog 风格 Activity，不强制拉起主应用全屏页；提供「完成 / 取消完成」「编辑」「删除」操作。
 * 为避免增加 `app.widget -> app.ui` 或 `app.widget -> app.root` 遗留依赖边，本页直接复用
 * `:core` / `:app.data` / `:app.di` 能力，并以同源 Intent 协议跳转主应用待办编辑器。
 */
@AndroidEntryPoint
class WidgetTodoDetailActivity : AppCompatActivity() {

    @Inject lateinit var db: SqlDatabase
    @Inject lateinit var settingsRepository: SettingsRepository
    @Inject lateinit var mutationDispatcher: SuiteMutationDispatcher

    private var targetTodoId by mutableStateOf<String?>(null)

    companion object {
        const val EXTRA_TODO_ID = "todoId"

        fun contentIntent(context: Context, todoId: String): Intent =
            Intent(context, WidgetTodoDetailActivity::class.java)
                .putExtra(EXTRA_TODO_ID, todoId)

        private const val TAG = "WidgetTodoDetail"
        private const val MAIN_ACTIVITY_CLASS = "cn.vectory.calwidget.MainActivity"
        private const val EXTRA_ROUTE = "cn.vectory.calwidget.extra.ROUTE"
        private const val TODO_EDITOR_ROUTE_PREFIX = "todo-editor/"
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        window.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
        targetTodoId = savedInstanceState?.getString(EXTRA_TODO_ID)
            ?.takeIf(String::isNotBlank)
            ?: intent?.getStringExtra(EXTRA_TODO_ID)?.takeIf(String::isNotBlank)

        val calendars = CalendarRepository(db)
        val todos = TodoRepository(db)
        val outbox = TodoOutboxRepository(db)
        val recurrenceOps = TodoRecurrenceOpRepository(db)
        val advancer = VTodoRecurrenceAdvancer(db, calendars, todos, outbox, recurrenceOps)
        val editor = VTodoEditor()

        setContent {
            val settings by settingsRepository.settings.collectAsStateWithLifecycle(initialValue = AppSettings.DEFAULT)
            val darkTheme = when (settings.themeMode) {
                ThemeMode.SYSTEM -> isSystemInDarkTheme()
                ThemeMode.LIGHT -> false
                ThemeMode.DARK -> true
            }
            val scope = rememberCoroutineScope()
            var uiState by remember { mutableStateOf<TodoCardLoadState>(TodoCardLoadState.Loading) }
            var busy by remember { mutableStateOf(false) }
            var showDeleteDialog by remember { mutableStateOf(false) }
            val currentId = targetTodoId

            LaunchedEffect(currentId) {
                showDeleteDialog = false
                if (currentId.isNullOrBlank()) {
                    uiState = TodoCardLoadState.Missing
                    return@LaunchedEffect
                }
                uiState = TodoCardLoadState.Loading
                uiState = withContext(Dispatchers.IO) {
                    val record = todos.get(currentId)
                    if (record == null || record.isDeleted) {
                        TodoCardLoadState.Missing
                    } else {
                        TodoCardLoadState.Loaded(
                            todo = record,
                            calendar = calendars.get(record.calendarId),
                            hasActiveRecurrenceOp = recurrenceOps.hasActiveOp(record.id),
                            nowMs = System.currentTimeMillis(),
                            zone = ZoneId.systemDefault(),
                        )
                    }
                }
            }

            TodoFloatingCardTheme(darkTheme = darkTheme, dynamicColor = settings.dynamicColor) {
                TodoFloatingCardScaffold(onDismiss = { finish() }) {
                    when (val state = uiState) {
                        TodoCardLoadState.Loading -> {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(vertical = 40.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                CircularProgressIndicator()
                            }
                        }

                        TodoCardLoadState.Missing -> {
                            TodoMissingCard(onClose = { finish() })
                        }

                        is TodoCardLoadState.Loaded -> {
                            TodoDetailCardContent(
                                state = state,
                                busy = busy,
                                onClose = { finish() },
                                onToggleComplete = {
                                    if (busy) return@TodoDetailCardContent
                                    busy = true
                                    scope.launch {
                                        val result = withContext(Dispatchers.IO) {
                                            executeToggleComplete(
                                                todoId = state.todo.id,
                                                todos = todos,
                                                calendars = calendars,
                                                advancer = advancer,
                                                editor = editor,
                                            )
                                        }
                                        busy = false
                                        Toast.makeText(
                                            this@WidgetTodoDetailActivity,
                                            result.message,
                                            Toast.LENGTH_SHORT,
                                        ).show()
                                        if (result.mutated) {
                                            mutationDispatcher.notifyChanged()
                                            finish()
                                        } else if (result.missing) {
                                            uiState = TodoCardLoadState.Missing
                                        }
                                    }
                                },
                                onEdit = {
                                    if (busy) return@TodoDetailCardContent
                                    startActivity(openTodoEditorIntent(state.todo.id))
                                    finish()
                                },
                                onRequestDelete = {
                                    if (busy) return@TodoDetailCardContent
                                    showDeleteDialog = true
                                },
                            )

                            if (showDeleteDialog) {
                                val title = state.todo.summary.ifBlank { "(无标题)" }
                                AlertDialog(
                                    onDismissRequest = { if (!busy) showDeleteDialog = false },
                                    title = { Text("删除待办") },
                                    text = { Text("确定删除「$title」吗？") },
                                    confirmButton = {
                                        TextButton(
                                            enabled = !busy,
                                            onClick = {
                                                showDeleteDialog = false
                                                busy = true
                                                scope.launch {
                                                    val result = withContext(Dispatchers.IO) {
                                                        executeDelete(state.todo.id, todos, calendars)
                                                    }
                                                    busy = false
                                                    Toast.makeText(
                                                        this@WidgetTodoDetailActivity,
                                                        result.message,
                                                        Toast.LENGTH_SHORT,
                                                    ).show()
                                                    if (result.mutated) {
                                                        mutationDispatcher.notifyChanged()
                                                                    finish()
                                                    } else if (result.missing) {
                                                        uiState = TodoCardLoadState.Missing
                                                    }
                                                }
                                            },
                                        ) {
                                            Text("删除", color = MaterialTheme.colorScheme.error)
                                        }
                                    },
                                    dismissButton = {
                                        TextButton(
                                            enabled = !busy,
                                            onClick = { showDeleteDialog = false },
                                        ) {
                                            Text("取消")
                                        }
                                    },
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        targetTodoId = intent.getStringExtra(EXTRA_TODO_ID)?.takeIf(String::isNotBlank)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        targetTodoId?.let { outState.putString(EXTRA_TODO_ID, it) }
        super.onSaveInstanceState(outState)
    }

    private fun openTodoEditorIntent(todoId: String): Intent =
        Intent()
            .setComponent(ComponentName(applicationContext, MAIN_ACTIVITY_CLASS))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            .putExtra(EXTRA_ROUTE, "$TODO_EDITOR_ROUTE_PREFIX$todoId")

    private fun executeToggleComplete(
        todoId: String,
        todos: TodoRepository,
        calendars: CalendarRepository,
        advancer: VTodoRecurrenceAdvancer,
        editor: VTodoEditor,
    ): MutationOutcome {
        val current = todos.get(todoId)
        if (current == null || current.isDeleted) {
            return MutationOutcome(message = "待办已不存在", mutated = false, missing = true)
        }
        val calendar = calendars.get(current.calendarId)
        if (calendar?.isReadonly == true) {
            return MutationOutcome(message = "所属清单为只读，无法修改状态", mutated = false)
        }
        if (current.isQuarantined) {
            return MutationOutcome(
                message = formatQuarantineReason(current.quarantineReason.orEmpty()),
                mutated = false,
            )
        }
        val now = Instant.now()
        val zone = ZoneId.systemDefault()
        val currentlyCompleted = current.isCompletedOrCancelled()
        return try {
            if (!currentlyCompleted && !current.rrule.isNullOrBlank()) {
                when (val result = advancer.completeRecurring(current.id, now, zone)) {
                    is CompleteRecurringResult.Advanced -> MutationOutcome("已完成本期并推进至下一期", mutated = true)
                    is CompleteRecurringResult.Finalized -> MutationOutcome("已完成最后一期", mutated = true)
                    is CompleteRecurringResult.Rejected -> MutationOutcome(result.message, mutated = false)
                }
            } else {
                val updatedIcs = if (currentlyCompleted) {
                    editor.reopen(current.icalendarData, current.uid, now, zone)
                } else {
                    editor.completeNonRecurring(current.icalendarData, current.uid, now, zone)
                }
                val index = editor.index(updatedIcs, current.uid, zone)
                todos.updateLocal(
                    id = current.id,
                    icalendarData = updatedIcs,
                    fields = index.toTodoFields(),
                )
                val msg = if (currentlyCompleted) "已重新打开待办" else "已完成待办"
                MutationOutcome(msg, mutated = true)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: IllegalStateException) {
            Log.w(TAG, "更新待办完成状态被拒绝", e)
            MutationOutcome(e.message ?: "无法修改待办状态", mutated = false)
        } catch (e: IllegalArgumentException) {
            Log.w(TAG, "待办参数无效", e)
            MutationOutcome(e.message ?: "待办数据异常", mutated = false)
        } catch (e: NoSuchElementException) {
            Log.w(TAG, "待办已不存在", e)
            MutationOutcome("待办已不存在", mutated = false, missing = true)
        }
    }

    private fun executeDelete(
        todoId: String,
        todos: TodoRepository,
        calendars: CalendarRepository,
    ): MutationOutcome {
        val current = todos.get(todoId)
        if (current == null || current.isDeleted) {
            return MutationOutcome(message = "待办已不存在", mutated = false, missing = true)
        }
        val calendar = calendars.get(current.calendarId)
        if (calendar?.isReadonly == true) {
            return MutationOutcome(message = "所属清单为只读，无法删除", mutated = false)
        }
        return try {
            val deleted = todos.markDeletedLocal(current.id)
            if (deleted == null) {
                MutationOutcome("待办已不存在", mutated = false, missing = true)
            } else {
                MutationOutcome("已删除待办", mutated = true)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: IllegalStateException) {
            Log.w(TAG, "删除待办被阻止", e)
            MutationOutcome(e.message ?: "当前状态不允许删除该待办", mutated = false)
        }
    }
}

private sealed interface TodoCardLoadState {
    data object Loading : TodoCardLoadState
    data object Missing : TodoCardLoadState
    data class Loaded(
        val todo: TodoRecord,
        val calendar: Calendar?,
        val hasActiveRecurrenceOp: Boolean,
        val nowMs: Long,
        val zone: ZoneId,
    ) : TodoCardLoadState
}

private data class MutationOutcome(
    val message: String,
    val mutated: Boolean,
    val missing: Boolean = false,
)

@Composable
private fun TodoFloatingCardScaffold(
    onDismiss: () -> Unit,
    content: @Composable () -> Unit,
) {
    val scrimInteraction = remember { MutableInteractionSource() }
    val cardInteraction = remember { MutableInteractionSource() }
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black.copy(alpha = 0.42f))
            .clickable(
                interactionSource = scrimInteraction,
                indication = null,
                onClick = onDismiss,
            )
            .safeDrawingPadding(),
        contentAlignment = Alignment.Center,
    ) {
        Surface(
            shape = RoundedCornerShape(28.dp),
            color = MaterialTheme.colorScheme.surfaceContainerLowest,
            tonalElevation = 6.dp,
            shadowElevation = 10.dp,
            modifier = Modifier
                .fillMaxWidth()
                .widthIn(max = 460.dp)
                .padding(horizontal = 20.dp, vertical = 24.dp)
                .clickable(
                    interactionSource = cardInteraction,
                    indication = null,
                    onClick = {},
                ),
        ) {
            content()
        }
    }
}

@Composable
private fun TodoMissingCard(onClose: () -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.End,
        ) {
            IconButton(onClick = onClose, modifier = Modifier.size(36.dp)) {
                Icon(Icons.Outlined.Close, contentDescription = "关闭")
            }
        }
        Icon(
            imageVector = Icons.Outlined.ErrorOutline,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(36.dp),
        )
        Text(
            text = "待办已不存在",
            style = MaterialTheme.typography.titleLarge,
            color = MaterialTheme.colorScheme.onSurface,
        )
        Text(
            text = "该待办可能已被删除或同步移除。",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(4.dp))
        Button(onClick = onClose, modifier = Modifier.fillMaxWidth()) {
            Text("关闭")
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun TodoDetailCardContent(
    state: TodoCardLoadState.Loaded,
    busy: Boolean,
    onClose: () -> Unit,
    onToggleComplete: () -> Unit,
    onEdit: () -> Unit,
    onRequestDelete: () -> Unit,
) {
    val todo = state.todo
    val calendar = state.calendar
    val isReadonly = calendar?.isReadonly == true
    val isQuarantined = todo.isQuarantined
    val isCompleted = todo.isCompletedOrCancelled()
    val isRecurring = !todo.rrule.isNullOrBlank()
    val isOverdue = !isCompleted && isTodoOverdue(todo, state.nowMs, state.zone)
    val canMutate = !isReadonly && !isQuarantined && !busy
    val canDelete = !isReadonly && !state.hasActiveRecurrenceOp && !busy
    val accent = Color(CalendarColor.parseArgb(calendar?.effectiveColor))
    val hasDue = todo.effectiveDueEpochMs != null || !todo.dueDate.isNullOrBlank()

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .padding(start = 20.dp, end = 20.dp, top = 16.dp, bottom = 20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        // 顶栏：清单色点 + 名称 + 状态徽章 + 关闭按钮
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(10.dp)
                    .clip(CircleShape)
                    .background(accent),
            )
            Text(
                text = calendar?.displayName ?: "未知清单",
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            IconButton(onClick = onClose, modifier = Modifier.size(36.dp)) {
                Icon(Icons.Outlined.Close, contentDescription = "关闭")
            }
        }

        // 徽章行：只读 / 隔离 / 冲突 / 同步异常 / 重复
        val syncBadge = formatTodoSyncBadge(todo)
        if (isReadonly || isQuarantined || syncBadge != null || isRecurring) {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                if (isReadonly) {
                    TodoBadge(
                        text = "只读",
                        container = MaterialTheme.colorScheme.surfaceContainerHighest,
                        content = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (isQuarantined) {
                    TodoBadge(
                        text = "隔离",
                        container = MaterialTheme.colorScheme.errorContainer,
                        content = MaterialTheme.colorScheme.onErrorContainer,
                    )
                }
                if (syncBadge != null) {
                    val isErrorLike =
                        todo.syncStatus == ResourceSyncStatus.CONFLICT || todo.syncStatus == ResourceSyncStatus.ERROR
                    TodoBadge(
                        text = syncBadge,
                        container = if (isErrorLike) {
                            MaterialTheme.colorScheme.errorContainer
                        } else {
                            MaterialTheme.colorScheme.secondaryContainer
                        },
                        content = if (isErrorLike) {
                            MaterialTheme.colorScheme.onErrorContainer
                        } else {
                            MaterialTheme.colorScheme.onSecondaryContainer
                        },
                    )
                }
                if (isRecurring) {
                    TodoBadge(
                        text = "重复",
                        container = MaterialTheme.colorScheme.primaryContainer,
                        content = MaterialTheme.colorScheme.onPrimaryContainer,
                    )
                }
            }
        }

        // 标题
        Text(
            text = todo.summary.ifBlank { "(无标题)" },
            style = MaterialTheme.typography.headlineSmall,
            color = MaterialTheme.colorScheme.onSurface,
        )

        // 隔离 / 冲突 / 同步失败 / 活跃重复推进警告
        if (isQuarantined) {
            TodoWarningBanner(formatQuarantineReason(todo.quarantineReason.orEmpty()))
        } else if (todo.syncStatus == ResourceSyncStatus.CONFLICT) {
            val msg = if (todo.conflictRemoteDeleted) {
                "同步冲突：远端已删除该待办，请在同步设置中处理。"
            } else {
                "同步冲突：远端已修改该待办，请在同步设置中处理。"
            }
            TodoWarningBanner(msg)
        } else if (todo.syncStatus == ResourceSyncStatus.ERROR) {
            TodoWarningBanner("同步失败：${safeStoredPushError(todo.lastError)}")
        }
        if (state.hasActiveRecurrenceOp) {
            TodoWarningBanner("存在未收敛的重复推进操作，请等待同步完成后再修改重复规则或删除。")
        }

        // 详情卡片
        Surface(
            shape = RoundedCornerShape(20.dp),
            color = MaterialTheme.colorScheme.surfaceContainerLow,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                TodoDetailRow(
                    icon = Icons.Outlined.TaskAlt,
                    label = "状态",
                    value = formatTodoStatus(todo.status),
                )
                TodoDetailRow(
                    icon = Icons.Outlined.Schedule,
                    label = "截止时间",
                    value = formatTodoDueFull(todo, state.zone),
                    valueColor = if (isOverdue) {
                        MaterialTheme.colorScheme.error
                    } else {
                        MaterialTheme.colorScheme.onSurface
                    },
                )
                val priorityLabel = formatPriorityLabel(todo.priority)
                TodoDetailRow(
                    icon = Icons.Outlined.Flag,
                    label = "优先级",
                    value = priorityLabel,
                    valueColor = priorityColor(todo.priority),
                )
                if (isRecurring) {
                    TodoDetailRow(
                        icon = Icons.Outlined.Repeat,
                        label = "重复",
                        value = RruleSummaryFormatter.summarize(todo.rrule.orEmpty(), todo.dueIsAllDay, state.zone),
                    )
                }
                TodoDetailRow(
                    icon = Icons.Outlined.Notifications,
                    label = "提醒",
                    value = formatTodoReminderSummary(todo.reminderMinutes, hasDue, todo.dueIsAllDay),
                )
                if (!todo.description.isNullOrBlank()) {
                    TodoDetailRow(
                        icon = Icons.AutoMirrored.Outlined.Notes,
                        label = "备注",
                        value = todo.description.orEmpty(),
                    )
                }
            }
        }

        Spacer(Modifier.height(2.dp))

        // 操作按钮：完成/取消完成 · 编辑 · 删除
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Button(
                onClick = onToggleComplete,
                enabled = canMutate,
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
                modifier = Modifier.weight(1.35f),
            ) {
                Icon(
                    imageVector = if (isCompleted) Icons.Outlined.RadioButtonUnchecked else Icons.Outlined.CheckCircle,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                )
                Spacer(Modifier.width(5.dp))
                Text(
                    text = if (isCompleted) "取消完成" else "完成",
                    maxLines = 1,
                )
            }
            FilledTonalButton(
                onClick = onEdit,
                enabled = canMutate,
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 10.dp),
                modifier = Modifier.weight(0.95f),
            ) {
                Icon(Icons.Outlined.Edit, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(4.dp))
                Text("编辑", maxLines = 1)
            }
            OutlinedButton(
                onClick = onRequestDelete,
                enabled = canDelete,
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 10.dp),
                modifier = Modifier.weight(0.95f),
                border = BorderStroke(
                    1.dp,
                    if (canDelete) MaterialTheme.colorScheme.error.copy(alpha = 0.6f)
                    else MaterialTheme.colorScheme.outlineVariant,
                ),
            ) {
                Icon(
                    imageVector = Icons.Outlined.DeleteOutline,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                    tint = if (canDelete) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.width(4.dp))
                Text(
                    text = "删除",
                    maxLines = 1,
                    color = if (canDelete) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun TodoBadge(text: String, container: Color, content: Color) {
    Surface(
        shape = RoundedCornerShape(6.dp),
        color = container,
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelSmall,
            color = content,
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
        )
    }
}

@Composable
private fun TodoWarningBanner(message: String) {
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.65f),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Icon(
                imageVector = Icons.Outlined.ErrorOutline,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.error,
                modifier = Modifier.size(18.dp),
            )
            Text(
                text = message,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onErrorContainer,
            )
        }
    }
}

@Composable
private fun TodoDetailRow(
    icon: ImageVector,
    label: String,
    value: String,
    valueColor: Color = MaterialTheme.colorScheme.onSurface,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.Top,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier
                .padding(top = 2.dp)
                .size(18.dp),
        )
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                text = value,
                style = MaterialTheme.typography.bodyMedium,
                color = valueColor,
            )
        }
    }
}

@Composable
private fun priorityColor(priority: Int): Color = when (priority) {
    in 1..4 -> MaterialTheme.colorScheme.error
    5 -> Color(0xFFE07A00)
    in 6..9 -> MaterialTheme.colorScheme.primary
    else -> MaterialTheme.colorScheme.onSurfaceVariant
}

private fun TodoRecord.isCompletedOrCancelled(): Boolean {
    val normalized = status.trim().uppercase()
    return normalized == "COMPLETED" || normalized == "CANCELLED"
}

private fun isTodoOverdue(todo: TodoRecord, nowMs: Long, zone: ZoneId): Boolean {
    val today = Instant.ofEpochMilli(nowMs).atZone(zone).toLocalDate()
    if (todo.dueIsAllDay) {
        val dueDate = parseLocalDateSafely(todo.dueDate)
            ?: todo.effectiveDueEpochMs?.let { Instant.ofEpochMilli(it).atZone(zone).toLocalDate() }
            ?: return false
        return dueDate.isBefore(today)
    }
    val dueEpochMs = todo.effectiveDueEpochMs ?: return false
    return nowMs >= dueEpochMs
}

private val FULL_DATE_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy年M月d日")
private val TIME_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm")

private fun parseLocalDateSafely(dateText: String?): LocalDate? {
    if (dateText.isNullOrBlank()) return null
    return try {
        LocalDate.parse(dateText.trim())
    } catch (_: DateTimeParseException) {
        null
    }
}

private fun formatTodoDueFull(todo: TodoRecord, zone: ZoneId): String {
    if (todo.dueIsAllDay) {
        val date = parseLocalDateSafely(todo.dueDate)
            ?: todo.effectiveDueEpochMs?.let { Instant.ofEpochMilli(it).atZone(zone).toLocalDate() }
            ?: return "无截止日期"
        return "${FULL_DATE_FORMAT.format(date)}（全天）"
    }
    val epochMs = todo.effectiveDueEpochMs ?: return "无截止日期"
    val zdt = Instant.ofEpochMilli(epochMs).atZone(zone)
    val suffix = if (!todo.durationSpec.isNullOrBlank()) "（由开始时间 + 持续时长推导）" else ""
    return "${FULL_DATE_FORMAT.format(zdt)} ${TIME_FORMAT.format(zdt)}$suffix"
}

private fun formatPriorityLabel(priority: Int): String = when (priority) {
    in 1..4 -> "高"
    5 -> "中"
    in 6..9 -> "低"
    else -> "无"
}

private fun formatTodoStatus(status: String): String = when (status.trim().uppercase()) {
    "COMPLETED" -> "已完成"
    "CANCELLED" -> "已取消"
    "IN-PROCESS" -> "进行中"
    else -> "待办"
}

private fun formatTodoReminderSummary(
    reminderMinutes: Int?,
    hasDue: Boolean,
    isAllDay: Boolean,
): String {
    if (!hasDue) return "无截止日期（不触发到期提醒）"
    if (reminderMinutes == null) return "不提醒"
    if (reminderMinutes == 0) return "准时提醒"
    if (isAllDay && reminderMinutes == -540) return "当天 09:00"
    if (isAllDay && reminderMinutes == 180) return "前一天 21:00"
    return when {
        reminderMinutes > 0 && reminderMinutes % 1440 == 0 -> "提前 ${reminderMinutes / 1440} 天"
        reminderMinutes > 0 && reminderMinutes % 60 == 0 -> "提前 ${reminderMinutes / 60} 小时"
        reminderMinutes > 0 -> "提前 $reminderMinutes 分钟"
        else -> "截止后 ${-reminderMinutes} 分钟"
    }
}

private fun formatQuarantineReason(reason: String): String = when (reason) {
    "MIXED_COMPONENTS" -> "资源混合了日程与待办，已只读隔离"
    "MULTIPLE_UIDS" -> "资源包含多个不同 UID，已只读隔离"
    "MISSING_UID" -> "资源缺少 UID，已只读隔离"
    "INVALID_RRULE_COUNT" -> "重复规则 COUNT 非法（如 COUNT=0），已只读隔离"
    "MALFORMED_ICS" -> "ICS 内容异常，无法安全解析，已只读隔离"
    "HAS_RECURRENCE_OVERRIDES" -> "包含单次例外实例（RECURRENCE-ID），暂只读保护"
    else -> "该待办已只读隔离（$reason）"
}

private fun formatTodoSyncBadge(todo: TodoRecord): String? = when (todo.syncStatus) {
    ResourceSyncStatus.CLEAN -> null
    ResourceSyncStatus.NEW_LOCAL -> "待上传"
    ResourceSyncStatus.MODIFIED_LOCAL -> "待上传"
    ResourceSyncStatus.DELETED_LOCAL -> "待删除"
    ResourceSyncStatus.CONFLICT -> "冲突"
    ResourceSyncStatus.ERROR -> "同步失败"
}

/** 轻量独立 M3 主题（色阶对齐 `CalWidgetTheme`，避免 `app.widget -> app.ui` 新增遗留边）。 */
@Composable
private fun TodoFloatingCardTheme(
    darkTheme: Boolean,
    dynamicColor: Boolean,
    content: @Composable () -> Unit,
) {
    val context = LocalContext.current
    val colorScheme = when {
        dynamicColor -> if (darkTheme) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
        darkTheme -> TodoDarkColorScheme
        else -> TodoLightColorScheme
    }
    MaterialTheme(
        colorScheme = colorScheme,
        typography = TodoTypography,
        shapes = TodoShapes,
        content = content,
    )
}

private val TodoBrandPrimary = Color(0xFF2F6BFF)
private val TodoBrandPrimaryLight = Color(0xFFA9C5FF)

private val TodoLightColorScheme = lightColorScheme(
    primary = TodoBrandPrimary,
    onPrimary = Color.White,
    primaryContainer = Color(0xFFDCE7FF),
    onPrimaryContainer = Color(0xFF001B4D),
    secondary = Color(0xFF4F5E78),
    onSecondary = Color.White,
    secondaryContainer = Color(0xFFDCE5F7),
    onSecondaryContainer = Color(0xFF101D32),
    surface = Color(0xFFF6F8FC),
    onSurface = Color(0xFF161B26),
    surfaceVariant = Color(0xFFE6ECF6),
    onSurfaceVariant = Color(0xFF4B5568),
    surfaceContainerLowest = Color(0xFFFFFFFF),
    surfaceContainerLow = Color(0xFFF0F4FA),
    surfaceContainer = Color(0xFFE9EFF8),
    surfaceContainerHigh = Color(0xFFE1E8F4),
    surfaceContainerHighest = Color(0xFFD8E1F0),
    outline = Color(0xFF7B8599),
    outlineVariant = Color(0xFFD6DEEC),
    error = Color(0xFFBA1A1A),
    onError = Color.White,
    errorContainer = Color(0xFFFFDAD6),
    onErrorContainer = Color(0xFF410002),
)

private val TodoDarkColorScheme = darkColorScheme(
    primary = TodoBrandPrimaryLight,
    onPrimary = Color(0xFF002D7A),
    primaryContainer = Color(0xFF19439E),
    onPrimaryContainer = Color(0xFFDCE7FF),
    secondary = Color(0xFFBBC7DF),
    onSecondary = Color(0xFF243044),
    secondaryContainer = Color(0xFF39465E),
    onSecondaryContainer = Color(0xFFDCE5F7),
    surface = Color(0xFF0F131A),
    onSurface = Color(0xFFE5EAF3),
    surfaceVariant = Color(0xFF252D3D),
    onSurfaceVariant = Color(0xFFAAB4C8),
    surfaceContainerLowest = Color(0xFF0B0E14),
    surfaceContainerLow = Color(0xFF151A24),
    surfaceContainer = Color(0xFF1B2230),
    surfaceContainerHigh = Color(0xFF232C3D),
    surfaceContainerHighest = Color(0xFF2C364A),
    outline = Color(0xFF7C879C),
    outlineVariant = Color(0xFF2E384B),
    error = Color(0xFFFFB4AB),
    onError = Color(0xFF690005),
    errorContainer = Color(0xFF93000A),
    onErrorContainer = Color(0xFFFFDAD6),
)

private val TodoTypography = Typography(
    headlineSmall = TextStyle(
        fontSize = 22.sp,
        lineHeight = 28.sp,
        fontWeight = FontWeight.SemiBold,
        fontFeatureSettings = "tnum",
    ),
    titleLarge = TextStyle(
        fontSize = 20.sp,
        lineHeight = 26.sp,
        fontWeight = FontWeight.SemiBold,
        fontFeatureSettings = "tnum",
    ),
    labelLarge = TextStyle(
        fontSize = 14.sp,
        lineHeight = 20.sp,
        fontWeight = FontWeight.Medium,
        fontFeatureSettings = "tnum",
    ),
    labelSmall = TextStyle(
        fontSize = 11.sp,
        lineHeight = 14.sp,
        fontWeight = FontWeight.Medium,
        fontFeatureSettings = "tnum",
    ),
    bodyMedium = TextStyle(
        fontSize = 14.sp,
        lineHeight = 20.sp,
        fontWeight = FontWeight.Normal,
        fontFeatureSettings = "tnum",
    ),
    bodySmall = TextStyle(
        fontSize = 12.sp,
        lineHeight = 16.sp,
        fontWeight = FontWeight.Normal,
        fontFeatureSettings = "tnum",
    ),
)

private val TodoShapes = Shapes(
    extraSmall = RoundedCornerShape(6.dp),
    small = RoundedCornerShape(10.dp),
    medium = RoundedCornerShape(14.dp),
    large = RoundedCornerShape(20.dp),
    extraLarge = RoundedCornerShape(28.dp),
)
