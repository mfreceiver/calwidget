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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.CalendarViewMonth
import androidx.compose.material.icons.outlined.CalendarViewWeek
import androidx.compose.material.icons.outlined.Cloud
import androidx.compose.material.icons.outlined.CloudDone
import androidx.compose.material.icons.outlined.CloudOff
import androidx.compose.material.icons.outlined.CloudUpload
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.SyncProblem
import androidx.compose.material.icons.outlined.ViewAgenda
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.LocalContentColor

import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import cn.vectory.calwidget.ui.common.EventText
import cn.vectory.calwidget.ui.theme.CalTypography
import java.time.LocalDate

/** 顶栏动作由日历页处理。 */
internal class TopBarCallbacks(
    val onMode: (CalendarViewMode) -> Unit,
    val onSyncTap: () -> Unit,
    val onSettings: () -> Unit,
    val onOpenYearPicker: () -> Unit = {},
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
            val modeWidth = 48.dp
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
                    HeaderTitle(title, subtitle, callbacks.onOpenYearPicker, Modifier.padding(top = 6.dp))
                    TopBarActions(mode, sync, label, status.description, capsuleHeight, callbacks, Modifier.align(Alignment.End))
                }
            } else {
                Row(Modifier.fillMaxWidth().heightIn(min = 56.dp), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    HeaderTitle(title, subtitle, callbacks.onOpenYearPicker, Modifier.weight(1f))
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
private fun HeaderTitle(title: String, subtitle: String, onClick: () -> Unit, modifier: Modifier) {
    Column(
        modifier
            .sizeIn(minWidth = 48.dp, minHeight = 48.dp)
            .clickable(role = Role.Button, onClick = onClick)
            .semantics(mergeDescendants = true) {
                contentDescription = listOf(title, subtitle, "选择年份和月份").filter(String::isNotEmpty).joinToString("，")
            },
        verticalArrangement = Arrangement.Center,
    ) {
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
        ViewModeButton(mode, height) { callbacks.onMode(mode.next) }
        IconButton(onClick = callbacks.onSettings, modifier = Modifier.size(48.dp)) {
            Icon(Icons.Outlined.Settings, contentDescription = "设置", modifier = Modifier.size(24.dp))
        }
    }
}

/**
 * 顶栏标题与副标题，由锚点日期得出：月视图（锚点为当月 1 日）与列表视图（锚点为阅读日期）为 `YYYY年M月`；
 * 周视图（锚点为周首日）取本周周四所在月 + ISO `第W周`（跨月、跨年口径与周数一致）。
 */
internal fun topBarTitle(mode: CalendarViewMode, anchorDate: LocalDate): Pair<String, String> {
    val ref = titleReferenceDate(mode, anchorDate)
    val title = "${ref.year}年${ref.monthValue}月"
    return if (mode == CalendarViewMode.WEEK) title to "第${EventText.isoWeekOfYear(ref)}周" else title to ""
}

internal fun titleReferenceDate(mode: CalendarViewMode, anchorDate: LocalDate): LocalDate =
    if (mode == CalendarViewMode.WEEK) anchorDate.plusDays(3) else anchorDate

private val capsuleStyle: TextStyle get() = CalTypography.topBarAction

/** 胶囊点击后切到的下一个视图的图标：不标注当前模式（当前是什么视图从内容一眼可辨），只提示点击会切到哪。 */
internal fun CalendarViewMode.nextIcon(): ImageVector = when (next) {
    CalendarViewMode.WEEK -> Icons.Outlined.CalendarViewWeek
    CalendarViewMode.LIST -> Icons.Outlined.ViewAgenda
    CalendarViewMode.MONTH -> Icons.Outlined.CalendarViewMonth
}

/** 图标按钮的无障碍描述。 */
internal fun CalendarViewMode.switchDescription(): String = "切换到${next.label}视图"

/** 视图胶囊：显示下一个视图的图标，点击循环切换（月 → 周 → 列表 → 月）。 */
@Composable
private fun ViewModeButton(mode: CalendarViewMode, height: Dp, onMode: () -> Unit) {
    StatusCapsule(
        label = null,
        description = mode.switchDescription(),
        height = height,
        content = MaterialTheme.colorScheme.onSurface,
        onClick = onMode,
    ) { Icon(mode.nextIcon(), contentDescription = null, modifier = Modifier.size(20.dp)) }
}

/** 「今」按钮的显隐：今天不在当前可视范围内时才显示。月、周视图传入当前页覆盖的日期范围，列表传入可见的日期范围。 */
internal fun shouldShowReturnToToday(visible: ClosedRange<LocalDate>, today: LocalDate): Boolean = today !in visible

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
    // 无底色：正常态用次要色，出问题时用错误色图标。
    StatusCapsule(
        label, description, height,
        if (problem) colors.error else colors.onSurfaceVariant,
        onClick = onClick,
    ) {
        if (sync.isSyncing) {
            CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp, color = colors.onSurfaceVariant)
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

/**
 * 顶栏的动作胶囊：只有图标（或图标 + 文字），没有底色。按下时的反馈裁成胶囊形——与内容轮廓一致，
 * 不再是 48dp 点击区的矩形；点击区仍保证至少 48dp。
 */
@Composable
private fun StatusCapsule(
    label: String?,
    description: String,
    height: Dp,
    content: Color,
    iconAfterLabel: Boolean = false,
    onClick: () -> Unit,
    icon: @Composable () -> Unit,
) {
    Box(
        Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp)
            .clip(RoundedCornerShape(50))
            .clickable(role = Role.Button, onClick = onClick)
            .semantics { contentDescription = description },
        contentAlignment = Alignment.Center,
    ) {
        CompositionLocalProvider(LocalContentColor provides content) {
            Row(
                Modifier.widthIn(min = height).heightIn(min = height).padding(horizontal = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (!iconAfterLabel) icon()
                if (label != null) Text(label, style = capsuleStyle, color = content, maxLines = 1, softWrap = false, overflow = TextOverflow.Clip)
                if (iconAfterLabel) icon()
            }
        }
    }
}
