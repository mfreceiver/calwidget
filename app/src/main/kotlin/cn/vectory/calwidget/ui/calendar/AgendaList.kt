package cn.vectory.calwidget.ui.calendar

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.EventAvailable
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import cn.vectory.calwidget.core.domain.AgendaGroup
import cn.vectory.calwidget.core.domain.CalendarProjection
import cn.vectory.calwidget.core.domain.DateWindow
import cn.vectory.calwidget.core.domain.DayEntry
import cn.vectory.calwidget.core.domain.agendaGroups
import cn.vectory.calwidget.core.model.SyncStatus
import cn.vectory.calwidget.ui.common.CalendarColors
import cn.vectory.calwidget.ui.common.EventText
import cn.vectory.calwidget.ui.theme.CalSectionCard
import cn.vectory.calwidget.ui.theme.CalWidgetColors
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import java.time.LocalDate
import java.time.ZoneId
import kotlin.math.abs

internal class AgendaCallbacks(
    val onOpenDetail: (eventId: String, occurrenceStart: Long?) -> Unit,
    /** 可见日期范围回报（首个与末个可见的日程条目所属日期）：阅读位置决定 FAB 与视图切换的目标日期，也决定「今」是否显示。 */
    val onVisibleRange: (first: LocalDate, last: LocalDate) -> Unit,
    /** 滚动到列表边缘：向对应方向扩展加载窗口。 */
    val onReachEdge: (towardPast: Boolean, towardFuture: Boolean) -> Unit,
    /** 「今」/ 外部跳转：以该日期为中心重新定位（超出已加载窗口时重建窗口）。 */
    val onJumpTo: (LocalDate) -> Unit,
)

/** 列表条目。日期用于定位与可见首日计算。 */
internal sealed interface AgendaItem {
    val date: LocalDate

    data class Heading(override val date: LocalDate, val count: Int) : AgendaItem
    data class Row(val entry: DayEntry) : AgendaItem {
        override val date: LocalDate get() = entry.day
    }

    /** 显式定位到的日期没有日程时的一行提示，保证有处可落。 */
    data class Hint(override val date: LocalDate) : AgendaItem

    /** 该方向已探明没有日程：由用户决定是否继续向外查看。 */
    data class More(val towardFuture: Boolean, override val date: LocalDate) : AgendaItem
    data class Empty(override val date: LocalDate) : AgendaItem
}

private const val EDGE_ITEMS = 5

/** 目标与当前位置相隔不超过这么多项时才用滚动过渡；更远时直接落位（见 [Pending]）。 */
private const val NEAR_JUMP_ITEMS = 8

/**
 * 待定位的日期：[animate] 为 true 时是用户主动跳转（「今」、外部跳转），否则直接落位（进入列表）。
 * 即使是主动跳转，也只在目标与当前位置相隔不超过 [NEAR_JUMP_ITEMS] 项、且加载窗口没有为此重建时才滚动过渡——
 * `animateScrollToItem` 对远处目标会先瞬移到目标附近再补一小段动画，看起来像方向不对的跳动，不如直接落位。
 */
private class Pending(val date: LocalDate, val animate: Boolean, val window: DateWindow? = null)

/** 组装列表条目：日期组头与行、定位日没有日程时的一行提示、两端「查看更早 / 更晚」入口；既没有日程也没有定位目标时只有一条空态。 */
internal fun agendaItems(
    groups: List<AgendaGroup>,
    target: LocalDate?,
    startReached: Boolean,
    endReached: Boolean,
    window: DateWindow,
): List<AgendaItem> {
    val out = ArrayList<AgendaItem>()
    if (startReached) out += AgendaItem.More(towardFuture = false, date = window.start)
    val hint = target?.takeIf { t -> groups.none { it.date == t } }
    if (groups.isEmpty()) {
        out += if (hint != null) AgendaItem.Hint(hint) else AgendaItem.Empty(window.start)
    } else {
        var pending = hint
        for (group in groups) {
            if (pending != null && pending < group.date) {
                out += AgendaItem.Hint(pending)
                pending = null
            }
            out += AgendaItem.Heading(group.date, group.entries.size)
            group.entries.forEach { out += AgendaItem.Row(it) }
        }
        pending?.let { out += AgendaItem.Hint(it) }
    }
    if (endReached) out += AgendaItem.More(towardFuture = true, date = window.end)
    return out
}

private fun AgendaItem.key(): String = when (this) {
    is AgendaItem.Heading -> "day-$date"
    is AgendaItem.Row -> "row-${entry.day}-${entry.key.eventId}-${entry.key.originalStart}"
    is AgendaItem.Hint -> "hint-$date"
    is AgendaItem.More -> "more-${if (towardFuture) "end" else "start"}"
    is AgendaItem.Empty -> "empty"
}

/**
 * 列表视图：只显示事件清单。按日分组、自定位目标向前后双向加载；没有横向翻页。
 * 阅读位置（首个可见日期）回报给 ViewModel 作为选中日。
 */
@Composable
internal fun AgendaList(
    state: CalendarUiState,
    zone: ZoneId,
    today: LocalDate,
    jump: LocalDate?,
    onJumpConsumed: () -> Unit,
    callbacks: AgendaCallbacks,
    modifier: Modifier = Modifier,
) {
    val window = remember(state.windowStart, state.windowEnd) {
        if (state.windowEnd.isBefore(state.windowStart)) null else DateWindow(state.windowStart, state.windowEnd)
    }
    val entries = remember(state.items, window, zone) {
        window?.let { CalendarProjection.dayEntries(state.items, it, zone) } ?: emptyList()
    }
    val groups = remember(entries) { agendaGroups(entries) }
    val items = remember(groups, state.agendaTarget, state.agendaStartReached, state.agendaEndReached, window) {
        window?.let { agendaItems(groups, state.agendaTarget, state.agendaStartReached, state.agendaEndReached, it) } ?: emptyList()
    }
    val listState = rememberLazyListState()
    // 待定位的日期：进入列表、「今」、外部跳转时记下，等窗口覆盖它且加载完成后滚到它的组头（或提示行）。
    var pending by remember { mutableStateOf(state.agendaTarget?.let { Pending(it, animate = false) }) }
    LaunchedEffect(jump) {
        val date = jump ?: return@LaunchedEffect
        callbacks.onJumpTo(date)
        pending = Pending(date, animate = true, window = window)
        onJumpConsumed()
    }
    LaunchedEffect(pending, items, state.loading, window) {
        val request = pending ?: return@LaunchedEffect
        val target = request.date
        if (state.loading || window == null || target !in window) return@LaunchedEffect
        val index = items.indexOfFirst { it.date >= target }
        if (index >= 0) {
            // 进入列表时直接落位；主动跳转只在目标附近、加载窗口未重建（复用窗口）时滚动过渡，否则直接落位。
            val delta = index - listState.firstVisibleItemIndex
            val animate = request.animate && request.window != null && request.window === window && abs(delta) in 1..NEAR_JUMP_ITEMS
            try {
                if (animate) listState.animateScrollToItem(index) else listState.scrollToItem(index)
            } finally {
                // 手势抢占会取消滚动过渡：无论怎样都要结束这次定位，否则 pending 残留会一直压住可见日期的上报。
                // 只清理仍是本次的请求：效果因新请求重启时，不能把新请求清掉。
                if (pending === request) pending = null
            }
        }
    }
    // 可见日期范围：定位完成前不回报（首帧还在窗口顶部，不是目标日期）。只统计日程条目（组头、行、提示），
    // 两端的「查看更早 / 更晚」入口与空态不算；没有任何日程条目可见时保留上一次的范围。
    LaunchedEffect(listState, items) {
        snapshotFlow {
            if (pending != null) {
                null
            } else {
                val dates = listState.layoutInfo.visibleItemsInfo.mapNotNull { v ->
                    items.getOrNull(v.index)?.takeIf { it is AgendaItem.Heading || it is AgendaItem.Row || it is AgendaItem.Hint }?.date
                }
                dates.minOrNull()?.let { it to dates.maxOrNull()!! }
            }
        }
            .filterNotNull()
            .distinctUntilChanged()
            .collect { (first, last) -> callbacks.onVisibleRange(first, last) }
    }
    val nearStart by remember(listState, items) {
        derivedStateOf {
            val first = listState.layoutInfo.visibleItemsInfo.firstOrNull()?.index ?: return@derivedStateOf items.isNotEmpty()
            items.size <= EDGE_ITEMS * 2 || first <= EDGE_ITEMS
        }
    }
    val nearEnd by remember(listState, items) {
        derivedStateOf {
            val last = listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: return@derivedStateOf items.isNotEmpty()
            items.size <= EDGE_ITEMS * 2 || last >= items.size - 1 - EDGE_ITEMS
        }
    }
    // 滚动到边缘时自动扩展；该方向已探明没有日程时停止，由「查看更早 / 更晚」入口接管。
    // 定位进行中不扩展：扩窗会重建加载窗口，正在滚动过渡的近距离跳转就会被改成直接落位（落位后再按位置扩展）。
    LaunchedEffect(nearStart, nearEnd, state.loading, items.size, state.agendaStartReached, state.agendaEndReached, pending) {
        if (state.loading || window == null || pending != null) return@LaunchedEffect
        val towardPast = nearStart && !state.agendaStartReached
        val towardFuture = nearEnd && !state.agendaEndReached
        if (towardPast || towardFuture) callbacks.onReachEdge(towardPast, towardFuture)
    }

    LazyColumn(
        state = listState,
        modifier = modifier.fillMaxSize().testTag("列表"),
        contentPadding = PaddingValues(bottom = 96.dp),
    ) {
        items(items, key = { it.key() }) { item ->
            when (item) {
                is AgendaItem.Heading -> AgendaHeading(item.date, today, state.showLunar, zone)
                is AgendaItem.Row -> AgendaRow(
                    entry = item.entry,
                    day = item.date,
                    zone = zone,
                    color = CalendarColors.parse(state.calendarById(item.entry.item.event.calendarId)?.effectiveColor),
                    calendarName = state.calendarById(item.entry.item.event.calendarId)?.displayName.orEmpty(),
                ) {
                    callbacks.onOpenDetail(item.entry.item.event.id, item.entry.item.occurrence.start.toEpochMilli())
                }
                is AgendaItem.Hint -> HintRow(item.date)
                is AgendaItem.More -> MoreRow(item.towardFuture) { callbacks.onReachEdge(!item.towardFuture, item.towardFuture) }
                is AgendaItem.Empty -> EmptyRow()
            }
        }
    }
}

/** 日期组头：「11月30日 · 周一」+ 农历。不加「今天 / 昨天 / 明天」之类的文字标注，今天靠样式区分（主色文字 + 淡主色底条）。 */
@Composable
private fun AgendaHeading(date: LocalDate, today: LocalDate, showLunar: Boolean, zone: ZoneId) {
    val scheme = MaterialTheme.colorScheme
    val isToday = date == today
    Row(
        Modifier.fillMaxWidth().testTag("列表日期-$date")
            .background(if (isToday) scheme.primary.copy(alpha = 0.10f) else Color.Transparent)
            .padding(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            listOf(EventText.monthDayInYear(date, today), EventText.weekday(date)).joinToString(" · "),
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.SemiBold,
            color = when {
                isToday -> scheme.primary
                date.dayOfWeek.value >= 6 -> CalWidgetColors.weekendTint
                else -> scheme.onSurface
            },
            modifier = Modifier.weight(1f),
        )
        if (showLunar) {
            Text(Lunar.monthDayLabel(date, zone), style = MaterialTheme.typography.labelMedium,
                color = if (isToday) scheme.primary else scheme.onSurfaceVariant)
        }
    }
}

/** 列表行：日历色条 + 标题 + 时间段与日历名 + 同步状态角标。 */
@Composable
private fun AgendaRow(entry: DayEntry, day: LocalDate, zone: ZoneId, color: Color, calendarName: String, onClick: () -> Unit) {
    val event = entry.item.event
    CalSectionCard(
        shape = RoundedCornerShape(14.dp),
        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
        onClick = onClick,
        modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp).testTag("列表行-$day"),
    ) {
        Row(
            Modifier.fillMaxWidth().height(IntrinsicSize.Min),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Box(Modifier.width(4.dp).fillMaxHeight().background(color, RoundedCornerShape(2.dp)))
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    event.summary.ifBlank { "(无标题)" },
                    style = MaterialTheme.typography.bodyLarge,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                val time = EventText.shortRange(entry.item.occurrence, day, zone)
                Text(
                    if (calendarName.isBlank()) time else "$time · $calendarName",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (event.syncStatus != SyncStatus.CLEAN) EventSyncBadge(event.syncStatus)
            }
        }
    }
}

@Composable
internal fun EventSyncBadge(status: SyncStatus) {
    val colors = MaterialTheme.colorScheme
    val hasProblem = status == SyncStatus.ERROR || status == SyncStatus.CONFLICT
    val label = when (status) {
        SyncStatus.NEW_LOCAL, SyncStatus.MODIFIED_LOCAL -> "待上传"
        SyncStatus.DELETED_LOCAL -> "待删除"
        SyncStatus.CONFLICT -> "冲突"
        SyncStatus.ERROR -> "同步错误"
        SyncStatus.CLEAN -> return
    }
    Surface(
        shape = CircleShape,
        color = if (hasProblem) colors.errorContainer else colors.tertiaryContainer,
        contentColor = if (hasProblem) colors.onErrorContainer else colors.onTertiaryContainer,
    ) {
        Text(label, style = MaterialTheme.typography.labelSmall, modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp))
    }
}

@Composable
private fun HintRow(date: LocalDate) {
    Text(
        "${EventText.monthDay(date)} ${EventText.weekday(date)} 当日暂无日程",
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.fillMaxWidth().testTag("列表提示-$date").padding(horizontal = 16.dp, vertical = 12.dp),
    )
}

@Composable
private fun MoreRow(towardFuture: Boolean, onClick: () -> Unit) {
    Box(Modifier.fillMaxWidth().padding(vertical = 4.dp), contentAlignment = Alignment.Center) {
        TextButton(onClick = onClick) {
            Text(if (towardFuture) "查看更晚的 28 天" else "查看更早的 28 天")
        }
    }
}

@Composable
private fun EmptyRow() {
    Column(
        Modifier.fillMaxWidth().padding(vertical = 48.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Icon(
            Icons.Outlined.EventAvailable,
            contentDescription = null,
            modifier = Modifier.size(32.dp),
            tint = MaterialTheme.colorScheme.primary,
        )
        Text("此时段暂无日程", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}
