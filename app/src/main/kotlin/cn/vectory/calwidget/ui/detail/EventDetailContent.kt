package cn.vectory.calwidget.ui.detail

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Notes
import androidx.compose.material.icons.automirrored.outlined.OpenInNew
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.Event
import androidx.compose.material.icons.outlined.LocationOn
import androidx.compose.material.icons.outlined.Notifications
import androidx.compose.material.icons.outlined.Repeat
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import cn.vectory.calwidget.core.model.SyncStatus
import cn.vectory.calwidget.core.series.DateRange
import cn.vectory.calwidget.ui.common.CalendarColors
import cn.vectory.calwidget.core.sync.safeStoredPushError
import cn.vectory.calwidget.ui.common.EventText
import cn.vectory.calwidget.ui.theme.CalSectionCard
import kotlinx.coroutines.launch
import java.time.ZoneId

/** 详情页动作回调；`fromWidget = true` 时在右上角提供「进入主应用」。 */
class EventDetailActions(
    val onEdit: (eventId: String) -> Unit,
    val onClose: () -> Unit,
    val onOpenApp: () -> Unit,
    val onRecover: (String) -> Unit,
    val onDeleted: () -> Unit = onClose,
)

/**
 * 查看模式内容（先看后改）：日历名 + 精简状态标签 + 右上角操作图标、标题、时间、重复/提醒摘要、位置（可复制）、备注；
 * 冲突/错误态显示对应消解动作面板。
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
            Text(state.failure ?: "事件不存在或已被删除", style = MaterialTheme.typography.titleMedium)
            state.mutationMessage?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }
            Spacer(Modifier.height(12.dp))
            if (state.retryable) Button(onClick = viewModel::load) { Text("重试") }
            TextButton(onClick = actions.onClose) { Text("关闭") }
        }
        return
    }
    val calendar = state.calendar
    val color = CalendarColors.parse(calendar?.effectiveColor)
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    var showDeleteDialog by remember(state.detail) { mutableStateOf(false) }

    Column(Modifier.fillMaxWidth().padding(start = 20.dp, end = 20.dp, top = 8.dp, bottom = 20.dp)) {
        // 顶行：日历色点 + 名称 + 只读/待同步徽章（左侧）+ 编辑/删除/进入主应用图标（右侧）
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                Modifier.weight(1f),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Box(Modifier.size(10.dp).clip(CircleShape).background(color))
                Text(
                    calendar?.displayName ?: "未知日历",
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                if (state.readonly) {
                    DetailBadge("只读", MaterialTheme.colorScheme.secondaryContainer, MaterialTheme.colorScheme.onSecondaryContainer)
                }
                if (event.syncStatus == SyncStatus.CLEAN || event.syncStatus == SyncStatus.NEW_LOCAL ||
                    event.syncStatus == SyncStatus.MODIFIED_LOCAL ||
                    event.syncStatus == SyncStatus.DELETED_LOCAL
                ) {
                    SyncStatusChip(event.syncStatus, EventText.syncStatusText(event))
                }
            }
            if (!state.resourceRecovery) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (fromWidget && state.occurrence != null) {
                        IconButton(onClick = actions.onOpenApp, modifier = Modifier.size(40.dp)) {
                            Icon(Icons.AutoMirrored.Outlined.OpenInNew, contentDescription = "进入主应用")
                        }
                    }
                    state.editId?.let { id ->
                        IconButton(onClick = { actions.onEdit(id) }, modifier = Modifier.size(40.dp)) {
                            Icon(Icons.Outlined.Edit, contentDescription = if (state.recurring) "编辑整个系列" else "编辑")
                        }
                    }
                    if (state.canDelete) {
                        IconButton(onClick = { showDeleteDialog = true }, modifier = Modifier.size(40.dp)) {
                            Icon(
                                Icons.Outlined.DeleteOutline,
                                contentDescription = "删除",
                                tint = MaterialTheme.colorScheme.error,
                            )
                        }
                    }
                }
            }
        }
        Spacer(Modifier.height(10.dp))
        Text(state.title, style = MaterialTheme.typography.headlineSmall)
        if (state.orphan) Text("此例外没有主系列，仅可删除本次", style = MaterialTheme.typography.bodyMedium)
        if (state.seriesSummary) Text("系列概要", style = MaterialTheme.typography.bodyMedium)
        state.mutationMessage?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        Spacer(Modifier.height(12.dp))
        CalSectionCard(
            containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp),
        ) {
            state.span?.let { DetailLine(Icons.Outlined.Event, EventText.rangeText(it, zone)) }
            val repeatText = EventText.rruleSummary(state.masterRrule, state.span is DateRange, zone)
            if (repeatText.isNotEmpty()) DetailLine(Icons.Outlined.Repeat, repeatText)
            val alarms = state.occurrence?.effective?.alarms?.map { EventText.alarmSummary(it.trigger, zone) }
                ?: state.parsed?.let { EventText.alarmSummaries(it, zone) }.orEmpty()
            if (alarms.isEmpty()) DetailLine(Icons.Outlined.Notifications, "不提醒")
            else alarms.forEach { DetailLine(Icons.Outlined.Notifications, it) }
            val location = state.occurrence?.effective?.location ?: state.parsed?.location
            if (!location.isNullOrBlank()) {
                DetailLine(
                    icon = Icons.Outlined.LocationOn,
                    text = location,
                    modifier = Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .clickable(onClickLabel = "复制地点") {
                            scope.launch {
                                clipboard.setClipEntry(ClipEntry(android.content.ClipData.newPlainText("地点", location)))
                                android.widget.Toast.makeText(context, "已复制地点", android.widget.Toast.LENGTH_SHORT).show()
                            }
                        },
                )
            }
            val notes = state.occurrence?.effective?.description ?: state.parsed?.description
            if (!notes.isNullOrBlank()) DetailLine(Icons.AutoMirrored.Outlined.Notes, notes, iconDescription = "备注")
        }

        when {
            state.isConflict && state.resourceRecovery -> ConflictSection(state, actions, viewModel, zone)
            state.isError && state.resourceRecovery -> ErrorSection(state, actions, viewModel)
            state.isConflict || state.isError -> {
                SyncStatusChip(event.syncStatus, EventText.syncStatusText(event))
                TextButton(onClick = { actions.onRecover(event.id) }) { Text("处理同步问题") }
            }
            state.isDeletedPending -> {
                Spacer(Modifier.height(12.dp))
                Text(
                    "本地已删除，等待同步到服务器",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }

    if (showDeleteDialog && state.canDelete) {
        val hasSeries = state.recurring && !state.orphan
        AlertDialog(
            onDismissRequest = { showDeleteDialog = false },
            title = { Text(if (state.recurring) "删除重复事件" else "删除事件") },
            text = {
                Text(when {
                    hasSeries -> "要仅删除这一次，还是删除整个系列？"
                    state.orphan -> "确定删除这一次无主例外？"
                    else -> "确定删除「${state.title}」？"
                })
            },
            confirmButton = {
                TextButton(onClick = {
                    showDeleteDialog = false
                    if (hasSeries) viewModel.deleteSeries() else viewModel.deleteThisOccurrence()
                }) { Text(if (hasSeries) "删除整个系列" else if (state.orphan) "仅删除本次" else "删除") }
            },
            dismissButton = {
                Row {
                    TextButton(onClick = { showDeleteDialog = false }) { Text("取消") }
                    if (hasSeries) {
                        TextButton(onClick = {
                            showDeleteDialog = false
                            viewModel.deleteThisOccurrence()
                        }) { Text("仅删除本次") }
                    }
                }
            },
        )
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
        VersionCard("本地版本", event.summary.ifBlank { "(无标题)" }, state.span?.let { EventText.rangeText(it, zone) }.orEmpty())
        if (event.conflictRemoteDeleted) {
            VersionCard("远端版本", "（已删除）", "")
        } else {
            VersionCard(
                "远端版本",
                state.remoteParsed?.summary?.ifBlank { "(无标题)" } ?: "（无法解析）",
                state.remoteSpan?.let { EventText.rangeText(it, zone) }.orEmpty(),
            )
        }
        Button(enabled = state.writable, onClick = { viewModel.resolveConflict(ConflictChoice.KEEP_LOCAL) }, colors = primaryColors, modifier = Modifier.fillMaxWidth()) {
            Text("保留本地，覆盖远端")
        }
        FilledTonalButton(enabled = state.writable, onClick = { viewModel.resolveConflict(ConflictChoice.TAKE_REMOTE) }, colors = tonalColors, modifier = Modifier.fillMaxWidth()) {
            Text("采用远端，覆盖本地")
        }
        OutlinedButton(enabled = state.writable, onClick = { viewModel.resolveConflict(ConflictChoice.SAVE_COPY) }, colors = outlinedColors, border = outlinedBorder, modifier = Modifier.fillMaxWidth()) {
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
        Text(safeStoredPushError(event.lastError), style = MaterialTheme.typography.bodyMedium)
        if (state.isDeletedPending) {
            if (state.canRestoreRemote) {
                Button(enabled = state.writable, onClick = { viewModel.resolveConflict(ConflictChoice.KEEP_LOCAL) }, colors = primaryColors, modifier = Modifier.fillMaxWidth()) {
                    Text("强制删除远端")
                }
                OutlinedButton(enabled = state.writable, onClick = viewModel::restoreDeletedFromRemote, colors = outlinedColors, border = outlinedBorder, modifier = Modifier.fillMaxWidth()) {
                    Text("放弃删除，恢复事件")
                }
            } else if (state.canRetryDeleteError) {
                Button(enabled = state.writable, onClick = viewModel::retryError, colors = primaryColors, modifier = Modifier.fillMaxWidth()) {
                    Text("重试删除")
                }
            }
        } else {
            if (state.editableWithError) {
                Button(onClick = { actions.onEdit(event.id) }, colors = primaryColors, modifier = Modifier.fillMaxWidth()) { Text("编辑后重试") }
            }
            if (state.canRetryError) {
                if (state.editableWithError) {
                    OutlinedButton(onClick = viewModel::retryError, colors = outlinedColors, border = outlinedBorder, modifier = Modifier.fillMaxWidth()) {
                        Text("清除错误并重试")
                    }
                } else {
                    Button(onClick = viewModel::retryError, colors = primaryColors, modifier = Modifier.fillMaxWidth()) {
                        Text("清除错误并重试")
                    }
                }
            }
            if (state.canRestoreRemote) {
                OutlinedButton(enabled = state.writable, onClick = viewModel::restoreRemote, colors = outlinedColors, border = outlinedBorder, modifier = Modifier.fillMaxWidth()) {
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
    Row(modifier.fillMaxWidth().padding(vertical = 5.dp), verticalAlignment = Alignment.Top) {
        Icon(
            icon,
            contentDescription = iconDescription,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(top = 1.dp).size(19.dp),
        )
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
