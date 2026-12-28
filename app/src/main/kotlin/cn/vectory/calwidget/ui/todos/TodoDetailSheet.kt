package cn.vectory.calwidget.ui.todos

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Notes
import androidx.compose.material.icons.outlined.AccountTree
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.Flag
import androidx.compose.material.icons.outlined.Notifications
import androidx.compose.material.icons.outlined.RadioButtonUnchecked
import androidx.compose.material.icons.outlined.Repeat
import androidx.compose.material.icons.outlined.Schedule
import androidx.compose.material.icons.outlined.TaskAlt
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.SheetValue
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.ui.semantics.Role
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import cn.vectory.calwidget.core.storage.ResourceSyncStatus
import cn.vectory.calwidget.core.domain.TodoChecklist
import cn.vectory.calwidget.core.storage.TodoRecord
import cn.vectory.calwidget.core.sync.safeStoredPushError
import cn.vectory.calwidget.ui.common.CalendarColors
import cn.vectory.calwidget.ui.theme.CalSectionCard
import java.time.ZoneId

/**
 * 待办只读详情底部抽屉（「先看后改」）。
 * 展示标题、所属清单、截止日期/时间、优先级、状态、重复规则、提醒、父子关系与备注，
 * 并提供「完成/取消完成」「编辑」「删除」操作按钮。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TodoDetailSheet(
    item: TodoTreeItem,
    parentTodo: TodoRecord?,
    childCount: Int,
    zone: ZoneId,
    onDismiss: () -> Unit,
    onToggleComplete: () -> Unit,
    onToggleChecklistItem: (Int) -> Unit,
    checklistSaving: Boolean,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
    onCompare: () -> Unit = {},
) {
    val sheetState = rememberBottomSheetState(
        initialValue = SheetValue.Hidden,
        enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded),
    )
    val todo = item.todo
    val calendar = item.calendar
    val isReadonly = calendar?.isReadonly == true
    val isQuarantined = todo.isQuarantined
    val isCompleted = todo.isCompletedOrCancelled()
    val canMutate = todo.syncStatus != ResourceSyncStatus.CONFLICT && !isReadonly && !isQuarantined && !checklistSaving
    val canDelete = todo.syncStatus != ResourceSyncStatus.CONFLICT && !isReadonly && !item.hasActiveRecurrenceOp && !checklistSaving
    val accent = CalendarColors.parse(calendar?.effectiveColor)
    val priority = TodoPriorityLevel.fromRfc(todo.priority)
    val syncBadge = formatTodoSyncBadge(todo)
    val hasDue = todo.effectiveDueEpochMs != null || !todo.dueDate.isNullOrBlank()

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(start = 20.dp, end = 20.dp, bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            // 顶行：清单色点 + 清单名称 + 只读/同步状态徽章
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Box(
                    Modifier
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
                    modifier = Modifier.weight(1f, fill = false),
                )
                if (isReadonly) {
                    DetailTag("只读", MaterialTheme.colorScheme.surfaceContainerHighest, MaterialTheme.colorScheme.onSurfaceVariant)
                }
                if (isQuarantined) {
                    DetailTag("已隔离", MaterialTheme.colorScheme.errorContainer, MaterialTheme.colorScheme.onErrorContainer)
                } else if (syncBadge != null) {
                    val isErrorLike = todo.syncStatus == ResourceSyncStatus.CONFLICT || todo.syncStatus == ResourceSyncStatus.ERROR
                    DetailTag(
                        syncBadge,
                        if (isErrorLike) MaterialTheme.colorScheme.errorContainer else MaterialTheme.colorScheme.secondaryContainer,
                        if (isErrorLike) MaterialTheme.colorScheme.onErrorContainer else MaterialTheme.colorScheme.onSecondaryContainer,
                    )
                }
            }

            // 标题
            Text(
                text = todo.summary.ifBlank { "(无标题)" },
                style = MaterialTheme.typography.headlineSmall.copy(fontWeight = FontWeight.SemiBold),
                color = MaterialTheme.colorScheme.onSurface,
            )

            // 隔离 / 冲突 / 活跃重复操作警告卡片
            if (isQuarantined) {
                WarningBanner(formatQuarantineReason(todo.quarantineReason.orEmpty()))
            } else if (todo.syncStatus == ResourceSyncStatus.CONFLICT) {
                val msg = if (todo.conflictRemoteDeleted) {
                    "同步冲突：远端已删除该待办。"
                } else {
                    "同步冲突：远端已修改该待办。"
                }
                WarningBanner(msg)
                TextButton(onClick = onCompare) { Text("比较版本") }
            } else if (todo.syncStatus == ResourceSyncStatus.ERROR) {
                WarningBanner("同步失败：${safeStoredPushError(todo.lastError)}")
            }
            if (item.hasActiveRecurrenceOp) {
                WarningBanner("存在未收敛的重复推进操作，请等待同步完成后再修改重复规则或删除。")
            }

            // 详情属性卡片
            CalSectionCard(contentPadding = PaddingValues(16.dp)) {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    DetailRow(
                        icon = Icons.Outlined.TaskAlt,
                        label = "状态",
                        value = formatTodoStatus(todo.status),
                    )
                    DetailRow(
                        icon = Icons.Outlined.Schedule,
                        label = "截止时间",
                        value = formatTodoDueFull(todo, zone),
                        valueColor = if (!isCompleted && item.dueGroup == TodoDueGroup.OVERDUE) {
                            MaterialTheme.colorScheme.error
                        } else {
                            MaterialTheme.colorScheme.onSurface
                        },
                    )
                    DetailRow(
                        icon = Icons.Outlined.Flag,
                        label = "优先级",
                        value = priority.label,
                        valueColor = priorityColor(priority),
                    )
                    if (!todo.rrule.isNullOrBlank()) {
                        DetailRow(
                            icon = Icons.Outlined.Repeat,
                            label = "重复",
                            value = formatTodoRecurrenceSummary(todo.rrule, todo.dueIsAllDay, zone),
                        )
                    }
                    DetailRow(
                        icon = Icons.Outlined.Notifications,
                        label = "提醒",
                        value = formatTodoReminderSummary(todo.reminderMinutes, hasDue, todo.dueIsAllDay),
                    )
                    val relationText = buildRelationHint(todo, parentTodo, item.isOrphan, childCount)
                    if (relationText != null) {
                        DetailRow(
                            icon = Icons.Outlined.AccountTree,
                            label = "层级关联",
                            value = relationText,
                        )
                    }
                    val checklistItems = todo.description?.let(TodoChecklist::items).orEmpty()
                    if (checklistItems.isNotEmpty()) {
                        Text("清单", style = MaterialTheme.typography.labelSmall)
                        checklistItems.forEachIndexed { index, checklistItem ->
                            Row(
                                modifier = Modifier.fillMaxWidth().toggleable(
                                    value = checklistItem.checked, enabled = canMutate, role = Role.Checkbox,
                                    onValueChange = { onToggleChecklistItem(index) },
                                ).padding(vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Checkbox(
                                    checked = checklistItem.checked,
                                    onCheckedChange = null,
                                    enabled = canMutate && !checklistSaving,
                                )
                                Text(checklistItem.text, style = MaterialTheme.typography.bodyMedium)
                            }
                        }
                    } else if (!todo.description.isNullOrBlank()) {
                        DetailRow(
                            icon = Icons.AutoMirrored.Outlined.Notes,
                            label = "备注",
                            value = todo.description.orEmpty(),
                        )
                    }
                }
            }

            Spacer(Modifier.height(4.dp))

            // 底部操作按钮：完成/取消完成 · 编辑 · 删除
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Button(
                    onClick = onToggleComplete,
                    enabled = canMutate,
                    modifier = Modifier.weight(1.3f),
                ) {
                    Icon(
                        imageVector = if (isCompleted) Icons.Outlined.RadioButtonUnchecked else Icons.Outlined.CheckCircle,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(if (isCompleted) "取消完成" else "完成")
                }
                FilledTonalButton(
                    onClick = onEdit,
                    enabled = canMutate,
                    modifier = Modifier.weight(1f),
                ) {
                    Icon(Icons.Outlined.Edit, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("编辑")
                }
                OutlinedButton(
                    onClick = onDelete,
                    enabled = canDelete,
                    modifier = Modifier.weight(1f),
                    border = BorderStroke(
                        1.dp,
                        if (canDelete) MaterialTheme.colorScheme.error.copy(alpha = 0.6f)
                        else MaterialTheme.colorScheme.outlineVariant,
                    ),
                ) {
                    Icon(
                        Icons.Outlined.DeleteOutline,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                        tint = if (canDelete) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.width(4.dp))
                    Text(
                        "删除",
                        color = if (canDelete) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

private fun buildRelationHint(
    todo: TodoRecord,
    parentTodo: TodoRecord?,
    isOrphan: Boolean,
    childCount: Int,
): String? {
    val parts = ArrayList<String>()
    when {
        parentTodo != null -> parts += "父任务：${parentTodo.summary.ifBlank { "(无标题)" }}"
        isOrphan || !todo.parentUid.isNullOrBlank() -> parts += "原父任务缺失（已按根任务展示）"
    }
    if (childCount > 0) parts += "包含 $childCount 项子任务"
    return parts.takeIf { it.isNotEmpty() }?.joinToString("；")
}

@Composable
private fun DetailTag(text: String, container: Color, content: Color) {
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
private fun WarningBanner(message: String) {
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
                Icons.Outlined.ErrorOutline,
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
private fun DetailRow(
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
            modifier = Modifier.padding(top = 2.dp).size(18.dp),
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
internal fun priorityColor(level: TodoPriorityLevel): Color = when (level) {
    TodoPriorityLevel.HIGH -> MaterialTheme.colorScheme.error
    TodoPriorityLevel.MEDIUM -> Color(0xFFE07A00)
    TodoPriorityLevel.LOW -> MaterialTheme.colorScheme.primary
    TodoPriorityLevel.NONE -> MaterialTheme.colorScheme.onSurfaceVariant
}
