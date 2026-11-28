package cn.vectory.calwidget.ui.calendar

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.Cloud
import androidx.compose.material.icons.outlined.CloudDone
import androidx.compose.material.icons.outlined.CloudOff
import androidx.compose.material.icons.outlined.CloudUpload
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.SyncProblem
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import cn.vectory.calwidget.ui.common.EventText
import cn.vectory.calwidget.ui.theme.CalWidgetColors
import java.time.LocalDate
import java.time.ZoneId

/** 顶栏动作由日历页处理。 */
internal class TopBarCallbacks(
    val onMode: (CalendarViewMode) -> Unit,
    val onSyncTap: () -> Unit,
    val onSettings: () -> Unit,
)

@Composable
internal fun CalendarTopBar(
    title: String,
    subtitle: String,
    mode: CalendarViewMode,
    sync: SyncStatusUi,
    callbacks: TopBarCallbacks,
    modifier: Modifier = Modifier,
) {
    val typography = MaterialTheme.typography
    val textMeasurer = rememberTextMeasurer()
    val density = LocalDensity.current
    val status = syncLabels(sync)
    val labelStyle = capsuleStyle
    fun width(text: String, style: TextStyle): Dp =
        with(density) { textMeasurer.measure(text, style, maxLines = 1).size.width.toDp() }

    Surface(modifier = modifier.fillMaxWidth(), color = MaterialTheme.colorScheme.surface) {
        BoxWithConstraints(
            Modifier.windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal))
                .padding(start = 16.dp, end = 8.dp),
        ) {
            val titleWidth = maxOf(width(title, typography.titleLarge), width(subtitle, typography.labelMedium))
            val modeWidth = maxOf(48.dp, 36.dp + width(modeLabel(mode), labelStyle))
            val fixedActions = modeWidth + 48.dp + 8.dp
            val fullWidth = status.full?.let { maxOf(48.dp, 36.dp + width(it, labelStyle)) } ?: 48.dp
            val shortWidth = status.short?.let { maxOf(48.dp, 36.dp + width(it, labelStyle)) } ?: 48.dp
            val fit = chooseTopBarFit(maxWidth.value, (titleWidth + 8.dp).value, fixedActions.value, fullWidth.value, shortWidth.value)
            val label = when (fit.label) {
                SyncLabelFit.FULL -> status.full
                SyncLabelFit.SHORT -> status.short
                SyncLabelFit.ICON -> null
            }
            val capsuleHeight = maxOf(32.dp, with(density) { textMeasurer.measure("同步", labelStyle).size.height.toDp() })
            if (fit.stacked) {
                Column(Modifier.fillMaxWidth()) {
                    HeaderTitle(title, subtitle, Modifier.padding(top = 6.dp))
                    TopBarActions(mode, sync, label, status.description, capsuleHeight, callbacks, Modifier.align(Alignment.End))
                }
            } else {
                Row(Modifier.fillMaxWidth().heightIn(min = 56.dp), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    HeaderTitle(title, subtitle, Modifier.weight(1f))
                    TopBarActions(mode, sync, label, status.description, capsuleHeight, callbacks)
                }
            }
        }
    }
}

internal enum class SyncLabelFit { FULL, SHORT, ICON }
internal data class TopBarFit(val stacked: Boolean, val label: SyncLabelFit)

internal fun chooseTopBarFit(width: Float, title: Float, fixed: Float, full: Float, short: Float): TopBarFit {
    val stacked = width - title - fixed < 48f
    val remaining = width - fixed - if (stacked) 0f else title
    val label = when {
        remaining >= full -> SyncLabelFit.FULL
        remaining >= short -> SyncLabelFit.SHORT
        else -> SyncLabelFit.ICON
    }
    return TopBarFit(stacked, label)
}

@Composable
private fun HeaderTitle(title: String, subtitle: String, modifier: Modifier) {
    Column(modifier) {
        Text(title, style = MaterialTheme.typography.titleLarge)
        if (subtitle.isNotEmpty()) {
            Text(subtitle, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun TopBarActions(
    mode: CalendarViewMode, sync: SyncStatusUi, label: String?, description: String,
    height: Dp, callbacks: TopBarCallbacks, modifier: Modifier = Modifier,
) {
    Row(modifier, horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
        SyncIndicator(sync, label, description, height, callbacks.onSyncTap)
        ViewModeMenu(mode, height, callbacks.onMode)
        IconButton(onClick = callbacks.onSettings, modifier = Modifier.size(48.dp)) {
            Icon(Icons.Outlined.Settings, contentDescription = "设置", modifier = Modifier.size(24.dp))
        }
    }
}

internal fun shouldShowReturnToToday(
    mode: CalendarViewMode,
    anchorDate: LocalDate,
    selectedDate: LocalDate,
    dates: List<LocalDate>,
    today: LocalDate,
): Boolean = when (mode) {
    // 月视图按可翻到的月页比较：末页网格里能显示并选中下一年度（翻不到）的今天时，无需再显示「今」。
    CalendarViewMode.MONTH -> selectedDate != today || PagerEpoch.pageForMonth(anchorDate) != PagerEpoch.pageForMonth(today)
    CalendarViewMode.WEEK, CalendarViewMode.THREE_DAY, CalendarViewMode.DAY -> today !in dates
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
        EventText.fullDate(date) to if (showLunar) "$weekday · 农历${Lunar.monthDayLabel(date, zone)}" else weekday
    }
}

private val capsuleStyle: TextStyle
    @Composable get() = MaterialTheme.typography.labelLarge.copy(fontSize = 14.sp, lineHeight = 20.sp, fontWeight = FontWeight.Medium)

private fun modeLabel(mode: CalendarViewMode): String = when (mode) {
    CalendarViewMode.DAY -> "日"
    CalendarViewMode.THREE_DAY -> "3日"
    CalendarViewMode.WEEK, CalendarViewMode.MONTH -> mode.label
}

@Composable
private fun ViewModeMenu(mode: CalendarViewMode, height: Dp, onMode: (CalendarViewMode) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        StatusCapsule(
            label = modeLabel(mode),
            description = "切换视图，当前${mode.label}",
            height = height,
            container = CalWidgetColors.controlContainer,
            content = MaterialTheme.colorScheme.onSurface,
            iconAfterLabel = true,
            onClick = { expanded = true },
        ) { Icon(Icons.Filled.ArrowDropDown, null, Modifier.size(16.dp)) }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            CalendarViewMode.entries.forEach { option ->
                val isSelected = option == mode
                DropdownMenuItem(
                    text = { Text(option.label) },
                    leadingIcon = {
                        if (isSelected) Icon(Icons.Outlined.Check, null) else Box(Modifier.size(24.dp))
                    },
                    onClick = { expanded = false; onMode(option) },
                    modifier = Modifier.semantics { selected = isSelected },
                )
            }
        }
    }
}

private data class SyncLabels(val full: String?, val short: String?, val description: String)

private fun syncLabels(sync: SyncStatusUi): SyncLabels = when {
    sync.resetting -> SyncLabels("正在重置同步", "重置中", "正在重置同步状态")
    sync.isSyncing -> SyncLabels("同步中", "同步中", "正在同步")
    !sync.hasAccount -> SyncLabels(null, null, "未配置同步账户，打开账户设置")
    sync.showConflictDot -> SyncLabels("${sync.conflictCount} 个冲突", "冲突", "${sync.conflictCount} 个冲突，查看详情")
    sync.lastSyncHadProblems -> SyncLabels("同步失败", "失败", "同步失败，查看原因")
    sync.diagnostics.resetPending -> SyncLabels("等待联网", "待联网", "重置同步状态，等待联网")
    sync.pendingCount > 0 -> SyncLabels("${sync.pendingCount} 项待上传", "待上传", "${sync.pendingCount} 项待上传，立即同步")
    sync.lastSyncAtMs == null -> SyncLabels(null, null, "尚未同步，立即同步")
    else -> SyncLabels(null, null, "已同步，立即同步")
}

@Composable
private fun SyncIndicator(sync: SyncStatusUi, label: String?, description: String, height: Dp, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val problem = sync.hasAccount && !sync.isSyncing && (sync.showConflictDot || sync.lastSyncHadProblems)
    StatusCapsule(
        label, description, height,
        if (problem) colors.errorContainer else colors.secondaryContainer,
        if (problem) colors.onErrorContainer else colors.onSecondaryContainer,
        onClick = onClick,
    ) {
        if (sync.isSyncing) {
            CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp, color = colors.onSecondaryContainer)
        } else {
            val icon = when {
                problem -> Icons.Outlined.SyncProblem
                !sync.hasAccount || sync.diagnostics.resetPending -> Icons.Outlined.CloudOff
                sync.pendingCount > 0 -> Icons.Outlined.CloudUpload
                sync.lastSyncAtMs == null -> Icons.Outlined.Cloud
                else -> Icons.Outlined.CloudDone
            }
            Icon(icon, null, Modifier.size(16.dp))
        }
    }
}

@Composable
private fun StatusCapsule(
    label: String?,
    description: String,
    height: Dp,
    container: Color,
    content: Color,
    iconAfterLabel: Boolean = false,
    onClick: () -> Unit,
    icon: @Composable () -> Unit,
) {
    Box(
        Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp)
            .clickable(role = Role.Button, onClick = onClick)
            .semantics { contentDescription = description },
        contentAlignment = Alignment.Center,
    ) {
        Surface(shape = CircleShape, color = container, contentColor = content, modifier = Modifier.clearAndSetSemantics { }) {
            Row(
                Modifier.widthIn(min = height).heightIn(min = height).padding(horizontal = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (!iconAfterLabel) icon()
                if (label != null) Text(label, style = capsuleStyle, maxLines = 1, softWrap = false, overflow = TextOverflow.Clip)
                if (iconAfterLabel) icon()
            }
        }
    }
}
