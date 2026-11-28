package cn.vectory.calwidget.ui.calendar

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.CloudDone
import androidx.compose.material.icons.outlined.CloudOff
import androidx.compose.material.icons.outlined.CloudUpload
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.SyncProblem
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import cn.vectory.calwidget.ui.common.EventText
import cn.vectory.calwidget.ui.theme.CalWidgetColors
import java.time.LocalDate
import java.time.ZoneId

/** 有同步冲突时打开详情，其余情况立即同步。 */
internal class TopBarCallbacks(
    val onMode: (CalendarViewMode) -> Unit,
    val onToday: () -> Unit,
    val onSyncTap: () -> Unit,
    val onSettings: () -> Unit,
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun CalendarTopBar(
    title: String,
    subtitle: String,
    mode: CalendarViewMode,
    sync: SyncStatusUi,
    today: LocalDate,
    highlightToday: Boolean,
    callbacks: TopBarCallbacks,
    modifier: Modifier = Modifier,
) {
    BoxWithConstraints(modifier) {
        // 单日标题含日期，窄屏或放大字体下优先为标题留位置，同步状态仍以图标及无障碍描述呈现。
        val syncLabelMinWidth = if (mode == CalendarViewMode.DAY) 430.dp else 380.dp
        val showSyncLabel = maxWidth >= syncLabelMinWidth
        TopAppBar(
            title = {
                Column {
                    Text(title, style = MaterialTheme.typography.titleLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    if (subtitle.isNotEmpty()) {
                        Text(
                            subtitle,
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            },
            actions = {
                SyncIndicator(sync, showLabel = showSyncLabel, onClick = callbacks.onSyncTap)
                TodayButton(today, highlightToday, callbacks.onToday)
                ViewModeMenu(mode, callbacks.onMode)
                IconButton(onClick = callbacks.onSettings, modifier = Modifier.size(44.dp)) {
                    Icon(Icons.Outlined.Settings, contentDescription = "设置")
                }
            },
            colors = TopAppBarDefaults.topAppBarColors(
                containerColor = MaterialTheme.colorScheme.surface,
                scrolledContainerColor = MaterialTheme.colorScheme.surface,
            ),
        )
    }
}

internal fun topBarTitle(
    mode: CalendarViewMode,
    dates: List<LocalDate>,
    showLunar: Boolean = false,
    zone: ZoneId = ZoneId.systemDefault(),
): Pair<String, String> = when (mode) {
    CalendarViewMode.MONTH -> {
        val date = dates.first()
        "${date.year}年${date.monthValue}月" to ""
    }
    CalendarViewMode.WEEK, CalendarViewMode.THREE_DAY -> {
        val ref = if (mode == CalendarViewMode.WEEK) dates[dates.size / 2] else dates.first()
        "${ref.year}年${ref.monthValue}月" to "第${EventText.isoWeekOfYear(ref)}周"
    }
    CalendarViewMode.DAY -> {
        val date = dates.first()
        val weekday = EventText.weekday(date)
        EventText.fullDate(date) to if (showLunar) "$weekday · ${Lunar.label(date, zone)}" else weekday
    }
}

@Composable
private fun TodayButton(today: LocalDate, highlighted: Boolean, onClick: () -> Unit) {
    val color = if (highlighted) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
    val frame = RoundedCornerShape(5.dp)
    IconButton(
        onClick = onClick,
        modifier = Modifier.size(44.dp).semantics { contentDescription = "回到今天，${EventText.monthDay(today)}" },
    ) {
        Box(
            Modifier.size(22.dp).clip(frame).border(1.dp, color, frame).clearAndSetSemantics { },
            contentAlignment = Alignment.Center,
        ) {
            Box(Modifier.align(Alignment.TopCenter).padding(top = 4.dp).width(12.dp).height(1.dp).background(color))
            Text(
                today.dayOfMonth.toString(),
                modifier = Modifier.padding(top = 3.dp),
                style = MaterialTheme.typography.labelSmall,
                fontWeight = FontWeight.SemiBold,
                color = color,
                maxLines = 1,
            )
        }
    }
}

@Composable
private fun ViewModeMenu(mode: CalendarViewMode, onMode: (CalendarViewMode) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    val shortLabel = when (mode) {
        CalendarViewMode.DAY -> "日"
        CalendarViewMode.THREE_DAY -> "3日"
        CalendarViewMode.WEEK, CalendarViewMode.MONTH -> mode.label
    }
    Box {
        Surface(
            onClick = { expanded = true },
            modifier = Modifier.semantics { contentDescription = "切换视图，当前${mode.label}" },
            color = CalWidgetColors.controlContainer,
            shape = CircleShape,
        ) {
            Row(
                Modifier.heightIn(min = 32.dp).padding(start = 8.dp, end = 4.dp).clearAndSetSemantics { },
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(shortLabel, style = MaterialTheme.typography.labelLarge, maxLines = 1)
                Icon(Icons.Filled.ArrowDropDown, contentDescription = null, modifier = Modifier.size(16.dp))
            }
        }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            CalendarViewMode.entries.forEach { option ->
                val isSelected = option == mode
                DropdownMenuItem(
                    text = { Text(option.label) },
                    leadingIcon = {
                        if (isSelected) {
                            Icon(Icons.Outlined.Check, contentDescription = null, tint = MaterialTheme.colorScheme.onPrimaryContainer)
                        } else {
                            Box(Modifier.size(24.dp))
                        }
                    },
                    onClick = {
                        expanded = false
                        onMode(option)
                    },
                    modifier = Modifier
                        .then(if (isSelected) Modifier.background(MaterialTheme.colorScheme.primaryContainer) else Modifier)
                        .semantics { selected = isSelected },
                )
            }
        }
    }
}

@Composable
private fun SyncIndicator(sync: SyncStatusUi, showLabel: Boolean, onClick: () -> Unit) {
    val status = when {
        sync.isSyncing -> "同步中"
        sync.showConflictDot -> "${sync.conflictCount} 个冲突"
        sync.lastSyncHadProblems -> "同步失败"
        sync.pendingCount > 0 -> "${sync.pendingCount} 项待上传"
        else -> null
    }
    if (status == null) {
        val description = when {
            !sync.hasAccount -> "未配置同步账户"
            sync.lastSyncAtMs == null -> "尚未同步，点击立即同步"
            else -> "已同步，点击立即同步"
        }
        IconButton(onClick = onClick, modifier = Modifier.size(44.dp)) {
            Icon(
                if (sync.hasAccount) Icons.Outlined.CloudDone else Icons.Outlined.CloudOff,
                contentDescription = description,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier
                    .clip(RoundedCornerShape(6.dp))
                    .background(MaterialTheme.colorScheme.surfaceContainerLow)
                    .padding(3.dp)
                    .size(16.dp),
            )
        }
        return
    }

    val hasProblem = !sync.isSyncing && (sync.showConflictDot || sync.lastSyncHadProblems)
    val colors = MaterialTheme.colorScheme
    Surface(
        onClick = onClick,
        modifier = Modifier.semantics { contentDescription = status },
        shape = CircleShape,
        color = when {
            hasProblem -> colors.errorContainer
            sync.isSyncing -> colors.secondaryContainer
            else -> colors.tertiaryContainer
        },
        contentColor = when {
            hasProblem -> colors.onErrorContainer
            sync.isSyncing -> colors.onSecondaryContainer
            else -> colors.onTertiaryContainer
        },
    ) {
        Row(
            Modifier.heightIn(min = 28.dp).padding(horizontal = 8.dp).clearAndSetSemantics { },
            horizontalArrangement = Arrangement.spacedBy(3.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (sync.isSyncing) {
                CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp, color = colors.onSecondaryContainer)
            } else {
                Icon(
                    if (hasProblem) Icons.Outlined.SyncProblem else Icons.Outlined.CloudUpload,
                    contentDescription = null,
                    modifier = Modifier.size(14.dp),
                )
            }
            if (showLabel) {
                Text(
                    status,
                    style = MaterialTheme.typography.labelSmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.widthIn(max = 92.dp),
                )
            }
        }
    }
}
