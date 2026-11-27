package cn.vectory.calwidget.ui.calendar

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowRight
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.CloudDone
import androidx.compose.material.icons.outlined.CloudUpload
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.SyncProblem
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import cn.vectory.calwidget.ui.common.EventText
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId

/** 顶栏同步状态点击：有冲突 → 查看冲突；否则 → 立即同步。 */
internal class TopBarCallbacks(
    val onMode: (CalendarViewMode) -> Unit,
    val onToday: () -> Unit,
    val onPrev: () -> Unit,
    val onNext: () -> Unit,
    val onSyncTap: () -> Unit,
    val onAdd: () -> Unit,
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
    Column(modifier.fillMaxWidth()) {
        Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(title, style = MaterialTheme.typography.titleLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (subtitle.isNotEmpty()) Text(subtitle, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            SyncIndicator(sync, callbacks.onSyncTap)
            IconButton(onClick = callbacks.onAdd) { Icon(Icons.Outlined.Add, contentDescription = "新建日程") }
            IconButton(onClick = callbacks.onSettings) { Icon(Icons.Outlined.Settings, contentDescription = "设置") }
        }
        Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            SingleChoiceSegmentedButtonRow(Modifier.weight(1f)) {
                CalendarViewMode.entries.forEachIndexed { index, m ->
                    SegmentedButton(
                        selected = m == mode,
                        onClick = { callbacks.onMode(m) },
                        shape = SegmentedButtonDefaults.itemShape(index = index, count = CalendarViewMode.entries.size),
                        label = { Text(m.label) },
                    )
                }
            }
            IconButton(onClick = callbacks.onPrev) { Icon(Icons.AutoMirrored.Outlined.KeyboardArrowLeft, contentDescription = "上一个") }
            IconButton(onClick = callbacks.onNext) { Icon(Icons.AutoMirrored.Outlined.KeyboardArrowRight, contentDescription = "下一个") }
            TextButton(onClick = callbacks.onToday) { Text("今天") }
        }
    }
}

/** 标题：月视图「2026年1月」；周/三天「1月5日 – 1月11日」；单日「2026年1月5日」。 */
internal fun topBarTitle(mode: CalendarViewMode, dates: List<LocalDate>): Pair<String, String> {
    val zone = ZoneId.systemDefault()
    val today = LocalDate.now(zone)
    return when (mode) {
        CalendarViewMode.MONTH -> {
            val ym = YearMonth.from(dates.first())
            "${ym.year}年${ym.monthValue}月" to ""
        }
        CalendarViewMode.DAY -> "${dates[0].year}年${dates[0].monthValue}月${dates[0].dayOfMonth}日" to EventText.weekday(dates[0])
        else -> {
            val first = dates.first()
            val last = dates.last()
            val sameYear = first.year == last.year
            val sameMonth = sameYear && first.month == last.month
            val text = if (sameMonth) "${first.monthValue}月${first.dayOfMonth}日 – ${last.dayOfMonth}日"
            else if (sameYear) "${first.monthValue}月${first.dayOfMonth}日 – ${last.monthValue}月${last.dayOfMonth}日"
            else "${first.year}年${first.monthValue}月${first.dayOfMonth}日 – ${last.year}年${last.monthValue}月${last.dayOfMonth}日"
            val label = if (mode == CalendarViewMode.THREE_DAY) "三天" else "本周"
            text to (if (today in dates) label else "")
        }
    }
}

@Composable
private fun SyncIndicator(sync: SyncStatusUi, onClick: () -> Unit) {
    val nowMs = System.currentTimeMillis()
    Row(
        Modifier
            .widthIn(max = 150.dp)
            .clip(androidx.compose.foundation.shape.RoundedCornerShape(16.dp))
            .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f))
            .padding(horizontal = 10.dp, vertical = 6.dp)
            .clickable(onClick = onClick),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        when {
            sync.isSyncing -> CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp)
            sync.showConflictDot -> Icon(Icons.Outlined.SyncProblem, contentDescription = "冲突", tint = MaterialTheme.colorScheme.error, modifier = Modifier.size(18.dp))
            sync.pendingCount > 0 -> Box {
                Icon(Icons.Outlined.CloudUpload, contentDescription = "待上传", tint = MaterialTheme.colorScheme.tertiary, modifier = Modifier.size(18.dp))
                Text(
                    sync.pendingCount.coerceAtMost(99).toString(),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onTertiary,
                    modifier = Modifier.align(Alignment.TopEnd).size(14.dp).clip(CircleShape).background(MaterialTheme.colorScheme.tertiary).padding(0.dp),
                )
            }
            else -> Icon(Icons.Outlined.CloudDone, contentDescription = "已同步", tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(18.dp))
        }
        Text(
            when {
                sync.isSyncing -> "同步中"
                sync.showConflictDot -> "${sync.conflictCount} 个冲突"
                sync.pendingCount > 0 -> "${sync.pendingCount} 项待上传"
                sync.lastSyncHadProblems -> "同步有问题"
                else -> sync.lastSyncAtMs?.let { EventText.lastSyncText(it, ZoneId.systemDefault(), nowMs).removePrefix("上次同步 ") } ?: "尚未同步"
            },
            style = MaterialTheme.typography.labelMedium,
            color = if (sync.showConflictDot || sync.lastSyncHadProblems) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}
