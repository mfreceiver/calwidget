package cn.vectory.calwidget.ui.detail

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Event
import androidx.compose.material.icons.outlined.LocationOn
import androidx.compose.material.icons.outlined.Notifications
import androidx.compose.material.icons.outlined.Repeat
import androidx.compose.material.icons.automirrored.outlined.Notes
import androidx.compose.material.icons.outlined.ErrorOutline
import cn.vectory.calwidget.core.model.SyncStatus
import cn.vectory.calwidget.ui.common.CalendarColors
import cn.vectory.calwidget.ui.common.EventText
import cn.vectory.calwidget.ui.theme.CalSectionCard
import java.time.ZoneId
import kotlinx.coroutines.launch

/** 详情页动作回调；`fromWidget = true` 时显示「进入主应用」。 */
class EventDetailActions(
    val onEdit: (eventId: String) -> Unit,
    val onClose: () -> Unit,
    val onOpenApp: () -> Unit,
    val onDeleted: () -> Unit = onClose,
)

/**
 * 查看模式内容（先看后改）：日历名 + 只读标签 + 同步状态、标题、时间、重复/提醒摘要、位置（可复制）、备注；
 * 可编辑时显示「编辑」「删除」，只读时仅「关闭」。冲突/错误态显示对应消解动作。
 */
@Composable
fun EventDetailContent(
    state: EventDetailUiState,
    actions: EventDetailActions,
    zone: ZoneId,
    viewModel: EventDetailViewModel,
    fromWidget: Boolean = false,
) {
    val event = state.event
    if (state.loading) {
        Box(Modifier.fillMaxWidth().padding(48.dp), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
        return
    }
    if (event == null) {
        Column(Modifier.fillMaxWidth().padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Text("事件不存在或已被删除", style = MaterialTheme.typography.bodyMedium)
            Spacer(Modifier.height(12.dp))
            Button(onClick = actions.onClose) { Text("关闭") }
        }
        return
    }
    val calendar = state.calendar
    val color = CalendarColors.parse(calendar?.effectiveColor)
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    var showDeleteDialog by remember { mutableStateOf(false) }

    Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 12.dp)) {
        // 顶行：日历色条 + 名称 + 只读标签 + 同步状态
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(12.dp).clip(CircleShape).background(color))
            Spacer(Modifier.width(8.dp))
            Text(calendar?.displayName ?: "未知日历", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
            if (state.readonly) {
                Spacer(Modifier.width(6.dp))
                DetailBadge("只读", MaterialTheme.colorScheme.secondaryContainer, MaterialTheme.colorScheme.onSecondaryContainer)
            }
            Spacer(Modifier.weight(1f).width(6.dp))
            SyncStatusChip(event.syncStatus, EventText.syncStatusText(event))
        }
        Spacer(Modifier.height(12.dp))
        Text(event.summary.ifBlank { "(无标题)" }, style = MaterialTheme.typography.headlineSmall)
        Spacer(Modifier.height(12.dp))
        CalSectionCard(
            containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
            contentPadding = PaddingValues(12.dp),
        ) {
            state.occurrence?.let { DetailLine(Icons.Outlined.Event, EventText.rangeText(it, zone)) }
            val repeatText = EventText.rruleSummary(state.parsed?.rrule, state.occurrence?.allDay == true, zone)
            if (repeatText.isNotEmpty()) DetailLine(Icons.Outlined.Repeat, "重复：$repeatText")
            val alarms = state.parsed?.let { EventText.alarmSummaries(it, zone) }.orEmpty()
            if (alarms.isEmpty()) DetailLine(Icons.Outlined.Notifications, "不提醒")
            else alarms.forEach { DetailLine(Icons.Outlined.Notifications, it) }
            val location = state.parsed?.location
            if (!location.isNullOrBlank()) {
                DetailLine(
                    icon = Icons.Outlined.LocationOn,
                    text = location,
                    modifier = Modifier
                        .heightIn(min = 44.dp)
                        .clickable(onClickLabel = "复制地点") {
                            scope.launch {
                                clipboard.setClipEntry(ClipEntry(android.content.ClipData.newPlainText("地点", location)))
                                android.widget.Toast.makeText(context, "已复制地点", android.widget.Toast.LENGTH_SHORT).show()
                            }
                        },
                )
            }
            val notes = state.parsed?.description
            if (!notes.isNullOrBlank()) DetailLine(Icons.AutoMirrored.Outlined.Notes, notes, iconDescription = "备注")
        }

        when {
            state.isConflict -> ConflictSection(state, actions, viewModel, zone)
            state.isError -> ErrorSection(state, actions, viewModel)
            else -> NormalSection(state, actions, fromWidget, onDelete = { showDeleteDialog = true })
        }
    }

    if (showDeleteDialog) {
        val isInstance = state.occurrence?.masterStart != null || state.parsed?.rrule != null || state.parsed?.rdates?.isNotEmpty() == true
        if (isInstance) {
            AlertDialog(
                onDismissRequest = { showDeleteDialog = false },
                title = { Text("删除重复事件") },
                text = { Text("这是重复事件。要仅删除这一次，还是删除整个系列？") },
                confirmButton = { TextButton(onClick = { showDeleteDialog = false; viewModel.deleteSeries() }) { Text("删除整个系列") } },
                dismissButton = {
                    Row {
                        TextButton(onClick = { showDeleteDialog = false }) { Text("取消") }
                        TextButton(onClick = { showDeleteDialog = false; viewModel.deleteThisOccurrence() }) { Text("仅删除本次") }
                    }
                },
            )
        } else {
            AlertDialog(
                onDismissRequest = { showDeleteDialog = false },
                title = { Text("删除事件") },
                text = { Text("确定删除「${event.summary.ifBlank { "(无标题)" }}」？") },
                confirmButton = { TextButton(onClick = { showDeleteDialog = false; viewModel.deleteSeries() }) { Text("删除") } },
                dismissButton = { TextButton(onClick = { showDeleteDialog = false }) { Text("取消") } },
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun NormalSection(state: EventDetailUiState, actions: EventDetailActions, fromWidget: Boolean, onDelete: () -> Unit) {
    Spacer(Modifier.height(20.dp))
    if (state.isDeletedPending) {
        Text("本地已删除，等待同步到服务器", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.height(8.dp))
    }
    FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)) {
        if (fromWidget) {
            OutlinedButton(onClick = actions.onOpenApp) { Text("进入主应用") }
        }
        if (state.editable) {
            OutlinedButton(onClick = onDelete) { Text("删除") }
            Button(onClick = { actions.onEdit(state.event!!.id) }) { Text("编辑") }
        } else {
            FilledTonalButton(onClick = actions.onClose) { Text("关闭") }
        }
    }
}

@Composable
private fun ConflictSection(state: EventDetailUiState, actions: EventDetailActions, viewModel: EventDetailViewModel, zone: ZoneId) {
    val event = state.event ?: return
    val colors = MaterialTheme.colorScheme
    val primaryColors = ButtonDefaults.buttonColors(containerColor = colors.error, contentColor = colors.onError)
    val tonalColors = ButtonDefaults.filledTonalButtonColors(containerColor = colors.surfaceContainerLow, contentColor = colors.onSurface)
    val outlinedColors = ButtonDefaults.outlinedButtonColors(contentColor = colors.onErrorContainer)
    val outlinedBorder = BorderStroke(1.dp, colors.onErrorContainer.copy(alpha = 0.5f))
    val textColors = ButtonDefaults.textButtonColors(contentColor = colors.onErrorContainer)
    DetailErrorPanel("同步冲突") {
        Text(
            if (event.conflictRemoteDeleted) "远端已删除此事件，而本地有修改。请选择保留方式。" else "本地与远端都修改了此事件。请选择要保留的版本。",
            style = MaterialTheme.typography.bodyMedium,
        )
        VersionCard("本地版本", event.summary.ifBlank { "(无标题)" }, state.occurrence?.let { EventText.rangeText(it, zone) }.orEmpty())
        if (event.conflictRemoteDeleted) {
            VersionCard("远端版本", "（已删除）", "")
        } else {
            VersionCard(
                "远端版本",
                state.remoteParsed?.summary?.ifBlank { "(无标题)" } ?: "（无法解析）",
                state.remoteOccurrence?.let { EventText.rangeText(it, zone) }.orEmpty(),
            )
        }
        Button(onClick = { viewModel.resolveConflict(ConflictChoice.KEEP_LOCAL) }, colors = primaryColors, modifier = Modifier.fillMaxWidth()) {
            Text("保留本地，覆盖远端")
        }
        FilledTonalButton(onClick = { viewModel.resolveConflict(ConflictChoice.TAKE_REMOTE) }, colors = tonalColors, modifier = Modifier.fillMaxWidth()) {
            Text("采用远端，覆盖本地")
        }
        OutlinedButton(onClick = { viewModel.resolveConflict(ConflictChoice.SAVE_COPY) }, colors = outlinedColors, border = outlinedBorder, modifier = Modifier.fillMaxWidth()) {
            Text("另存为副本")
        }
        TextButton(onClick = actions.onClose, colors = textColors, modifier = Modifier.fillMaxWidth()) { Text("稍后处理") }
    }
}

@Composable
private fun ErrorSection(state: EventDetailUiState, actions: EventDetailActions, viewModel: EventDetailViewModel) {
    val event = state.event ?: return
    val colors = MaterialTheme.colorScheme
    val primaryColors = ButtonDefaults.buttonColors(containerColor = colors.error, contentColor = colors.onError)
    val outlinedColors = ButtonDefaults.outlinedButtonColors(contentColor = colors.onErrorContainer)
    val outlinedBorder = BorderStroke(1.dp, colors.onErrorContainer.copy(alpha = 0.5f))
    val textColors = ButtonDefaults.textButtonColors(contentColor = colors.onErrorContainer)
    DetailErrorPanel("同步出错") {
        Text(event.lastError ?: "未知错误", style = MaterialTheme.typography.bodyMedium)
        if (state.isDeletedPending) {
            if (state.canRestoreRemote) {
                Button(onClick = { viewModel.resolveConflict(ConflictChoice.KEEP_LOCAL) }, colors = primaryColors, modifier = Modifier.fillMaxWidth()) {
                    Text("强制删除远端")
                }
                OutlinedButton(onClick = viewModel::restoreDeletedFromRemote, colors = outlinedColors, border = outlinedBorder, modifier = Modifier.fillMaxWidth()) {
                    Text("放弃删除，恢复事件")
                }
            }
        } else {
            if (state.editableWithError) {
                Button(onClick = { actions.onEdit(event.id) }, colors = primaryColors, modifier = Modifier.fillMaxWidth()) { Text("编辑后重试") }
            }
            if (state.canRestoreRemote) {
                OutlinedButton(onClick = viewModel::restoreRemote, colors = outlinedColors, border = outlinedBorder, modifier = Modifier.fillMaxWidth()) {
                    Text("放弃本地修改，还原远端版本")
                }
            }
        }
        TextButton(onClick = actions.onClose, colors = textColors, modifier = Modifier.fillMaxWidth()) { Text("关闭") }
    }
}

@Composable
private fun DetailErrorPanel(title: String, content: @Composable ColumnScope.() -> Unit) {
    val colors = MaterialTheme.colorScheme
    Surface(
        modifier = Modifier.fillMaxWidth().padding(top = 16.dp),
        shape = MaterialTheme.shapes.large,
        color = colors.errorContainer,
        contentColor = colors.onErrorContainer,
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Icon(Icons.Outlined.ErrorOutline, contentDescription = null, modifier = Modifier.size(20.dp))
                Text(title, style = MaterialTheme.typography.titleMedium)
            }
            content()
        }
    }
}

@Composable
private fun VersionCard(label: String, title: String, time: String) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        contentColor = MaterialTheme.colorScheme.onSurface,
    ) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(label, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(title, style = MaterialTheme.typography.bodyLarge, maxLines = 2, overflow = TextOverflow.Ellipsis)
            if (time.isNotEmpty()) Text(time, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun DetailLine(icon: ImageVector, text: String, modifier: Modifier = Modifier, iconDescription: String? = null) {
    Row(modifier.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = Alignment.Top) {
        Icon(icon, contentDescription = iconDescription, tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(20.dp))
        Spacer(Modifier.width(12.dp))
        Text(text, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
    }
}

@Composable
fun SyncStatusChip(status: SyncStatus, text: String) {
    val colors = MaterialTheme.colorScheme
    when (status) {
        SyncStatus.CLEAN -> DetailBadge(text, colors.surfaceContainerHigh, colors.onSurfaceVariant)
        SyncStatus.NEW_LOCAL, SyncStatus.MODIFIED_LOCAL, SyncStatus.DELETED_LOCAL ->
            DetailBadge(text, colors.tertiaryContainer, colors.onTertiaryContainer)
        SyncStatus.CONFLICT, SyncStatus.ERROR -> DetailBadge(text, colors.errorContainer, colors.onErrorContainer)
    }
}

@Composable
private fun DetailBadge(text: String, container: Color, contentColor: Color) {
    Surface(shape = CircleShape, color = container, contentColor = contentColor) {
        Text(
            text,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
            style = MaterialTheme.typography.labelSmall,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}
