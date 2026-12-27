package cn.vectory.calwidget.ui.calendar

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutLinearInEasing
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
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
import androidx.compose.foundation.lazy.LazyListLayoutInfo
import androidx.compose.foundation.lazy.LazyListState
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
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import cn.vectory.calwidget.core.domain.AgendaGroupV2
import cn.vectory.calwidget.core.series.Completeness
import cn.vectory.calwidget.core.series.DefaultOccurrenceIdCodec
import cn.vectory.calwidget.core.series.OccurrenceId
import cn.vectory.calwidget.core.series.DateRange
import cn.vectory.calwidget.core.domain.CalendarProjection
import cn.vectory.calwidget.core.domain.DateWindow
import cn.vectory.calwidget.core.domain.DayEntryV2
import cn.vectory.calwidget.core.domain.agendaGroups
import cn.vectory.calwidget.core.model.SyncStatus
import cn.vectory.calwidget.ui.common.CalendarColors
import cn.vectory.calwidget.ui.common.EventText
import cn.vectory.calwidget.ui.theme.CalSectionCard
import cn.vectory.calwidget.ui.theme.CalWidgetColors
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import java.time.LocalDate
import java.time.ZoneId
import kotlin.coroutines.coroutineContext
import kotlin.math.min
import kotlin.math.abs

internal class AgendaCallbacks(
    val onOpenDetail: (OccurrenceId) -> Unit,
    /** 可见日期范围回报（首个与末个可见的日程条目所属日期）：阅读位置决定 FAB 与视图切换的目标日期，也决定「今」是否显示。 */
    val onVisibleRange: (first: LocalDate, last: LocalDate) -> Unit,
    /** 滚动到列表边缘：向对应方向扩展加载窗口。 */
    val onReachEdge: (towardPast: Boolean, towardFuture: Boolean) -> Unit,
    val prepareJump: suspend (AgendaJumpRequest) -> PreparedAgendaJump?,
    val commitJump: (PreparedAgendaJump) -> Long?,
    val finishJump: (AgendaJumpRequest) -> Unit,
    val onMore: (towardPast: Boolean, towardFuture: Boolean) -> Unit = onReachEdge,
)

/** 列表条目。日期用于定位与可见首日计算。 */
internal sealed interface AgendaItem {
    val date: LocalDate

    data class Heading(override val date: LocalDate, val count: Int) : AgendaItem
    data class Row(val entry: DayEntryV2) : AgendaItem {
        override val date: LocalDate get() = entry.day
    }

    /** 显式定位到的日期没有日程时的一行提示，保证有处可落。 */
    data class Hint(override val date: LocalDate) : AgendaItem

    /** 该方向已探明没有日程：由用户决定是否继续向外查看。 */
    data class More(val towardFuture: Boolean, override val date: LocalDate) : AgendaItem
    data class Empty(override val date: LocalDate) : AgendaItem
}

private const val EDGE_ITEMS = 5

/** 组装列表条目：日期组头与行、定位日没有日程时的一行提示、两端「查看更早 / 更晚」入口；既没有日程也没有定位目标时只有一条空态。 */
internal fun agendaItems(
    groups: List<AgendaGroupV2>,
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

internal fun AgendaItem.key(): String = when (this) {
    is AgendaItem.Heading -> "day-$date"
    is AgendaItem.Row -> "row-${entry.day}-${DefaultOccurrenceIdCodec.encode(entry.occurrence.id)}"
    is AgendaItem.Hint -> "hint-$date"
    is AgendaItem.More -> "more-${if (towardFuture) "end" else "start"}"
    is AgendaItem.Empty -> "empty"
}

internal fun targetIndex(items: List<AgendaItem>, date: LocalDate): Int =
    items.indexOfFirst { it.date == date && (it is AgendaItem.Heading || it is AgendaItem.Hint) }

private fun LazyListLayoutInfo.visibleKeys(): List<Any> = visibleItemsInfo
    .filter { it.offset < viewportEndOffset && it.offset + it.size > viewportStartOffset }
    .map { it.key }

private fun visibleDates(layout: LazyListLayoutInfo, datesByKey: Map<String, LocalDate>): ClosedRange<LocalDate>? {
    val dates = layout.visibleKeys().mapNotNull { datesByKey[it] }
    return dates.minOrNull()?.let { it..dates.maxOrNull()!! }
}

private class AgendaLayout(
    val state: CalendarUiState,
    val window: DateWindow?,
    val items: List<AgendaItem>,
) {
    fun targetKey(date: LocalDate): String? = items.getOrNull(targetIndex(items, date))?.key()

    fun coversTarget(date: LocalDate): Boolean = window?.contains(date) == true &&
        window.start == state.agendaStart && window.end == state.agendaEnd && targetKey(date) != null
}

private class AgendaTransition(val request: AgendaJumpRequest, val animate: Boolean) {
    val progress = Animatable(0f)
    var entering by mutableStateOf(false)
    var handingOff by mutableStateOf(false)
    var interrupted by mutableStateOf(false)
}

// 接管时只保留画面尚未恢复的比例，不再持有定位请求或改变列表滚动位置。
private class AgendaRecovery(motion: AgendaTransition) {
    val direction = if (motion.entering) motion.request.direction else -motion.request.direction
    val remaining = Animatable(if (motion.entering) 1f - motion.progress.value else motion.progress.value)
}

/** 透明时按最新的目标键落位。换测量期间若同步把组头改成提示行，继续按新键查找。 */
private suspend fun placeAgendaTarget(
    listState: LazyListState,
    date: LocalDate,
    currentLayout: () -> AgendaLayout,
    handoff: AgendaTransition?,
): Boolean {
    val placement = currentLayout().state.agendaPlacementRevision
    while (true) {
        val layout = currentLayout()
        if (layout.state.agendaTarget != date || layout.window?.contains(date) != true) return false
        val index = targetIndex(layout.items, date)
        val key = layout.items.getOrNull(index)?.key() ?: return false
        val beforeScroll = listState.layoutInfo
        if (handoff?.interrupted == true && listState.isScrollInProgress) {
            // 手势已到达新数据首帧，先建立一次有效起点，再把后续输入交还列表。
            listState.requestScrollToItem(index)
        } else {
            listState.scrollToItem(index)
        }
        val settled = snapshotFlow {
            val latest = currentLayout()
            val measured = listState.layoutInfo
            when {
                latest.state.agendaPlacementRevision != placement || latest.state.agendaTarget != date ||
                    latest.window?.contains(date) != true || latest.targetKey(date) != key -> false
                key in measured.visibleKeys() -> true
                // 测量已经更新，拖动也可能让目标移出视口。交还后不再补一次定位。
                handoff?.interrupted == true && measured !== beforeScroll -> false
                else -> null
            }
        }.filterNotNull().first()
        if (settled || handoff?.interrupted == true) return settled
    }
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
    restoringPosition: Boolean = false,
) {
    val window = remember(state.windowStart, state.windowEnd) {
        if (state.windowEnd.isBefore(state.windowStart)) null else DateWindow(state.windowStart, state.windowEnd)
    }
    val entries = remember(state.read, window, zone) {
        window?.let { CalendarProjection.dayEntries(state.read, DateRange(it.start, it.end.plusDays(1)), zone) } ?: emptyList()
    }
    val groups = remember(entries) { agendaGroups(entries) }
    val partial = state.read.occurrences.completeness is Completeness.Partial
    val items = remember(groups, partial, state.agendaTarget, state.agendaStartReached, state.agendaEndReached, window) {
        window?.let { agendaItems(groups, state.agendaTarget, partial || state.agendaStartReached, partial || state.agendaEndReached, it) }
            ?.filterNot { partial && it is AgendaItem.Empty } ?: emptyList()
    }
    val listState = rememberLazyListState()
    val layout by rememberUpdatedState(remember(state, window, items) { AgendaLayout(state, window, items) })
    val latestCallbacks by rememberUpdatedState(callbacks)
    val datesByKey = remember(items) {
        items.filter { it is AgendaItem.Heading || it is AgendaItem.Row || it is AgendaItem.Hint }
            .associate { it.key() to it.date }
    }
    val latestDatesByKey by rememberUpdatedState(datesByKey)
    var lastVisible by remember { mutableStateOf<ClosedRange<LocalDate>?>(null) }
    var pending by remember {
        mutableStateOf(agendaEnterJump(state.agendaTarget, restoringPosition))
    }
    var transition by remember { mutableStateOf<AgendaTransition?>(null) }

    var recovery by remember { mutableStateOf<AgendaRecovery?>(null) }
    LaunchedEffect(recovery) {
        val active = recovery ?: return@LaunchedEffect
        active.remaining.animateTo(0f, tween(100, easing = LinearOutSlowInEasing))
        if (recovery === active) recovery = null
    }

    LaunchedEffect(jump) {
        val target = jump?.coerceIn(pageableRange(CalendarViewMode.LIST, state.weekStartDay())) ?: return@LaunchedEffect
        if (pending?.date != target) {
            val visible = visibleDates(listState.layoutInfo, latestDatesByKey) ?: lastVisible
            pending = AgendaJumpRequest(
                date = target,
                source = AgendaJumpSource.ACTIVE,
                visible = visible,
                departureWindow = window,
                direction = jumpDirection(target, visible, state.selectedDate),
                departurePlacement = state.agendaPlacementRevision,
            )
        }
        onJumpConsumed()
    }
    LaunchedEffect(pending) {
        val request = pending ?: return@LaunchedEffect
        val date = request.date
        try {
            if (request.source == AgendaJumpSource.ENTER) {
                val ready = snapshotFlow { layout }.first {
                    it.state.agendaTarget != date || it.coversTarget(date) || !it.state.loading
                }
                if (ready.state.agendaTarget == date && ready.coversTarget(date)) {
                    placeAgendaTarget(listState, date, { layout }, null)
                }
                return@LaunchedEffect
            }

            val animate = coroutineContext[MotionDurationScale]?.scaleFactor != 0f
            val motion = AgendaTransition(request, animate)
            while (pending === request) {
                val prepared = latestCallbacks.prepareJump(request) ?: return@LaunchedEffect
                if (pending !== request) return@LaunchedEffect
                recovery = null
                transition = motion
                if (animate) {
                    motion.progress.animateTo(1f, tween(100, easing = FastOutLinearInEasing))
                }
                if (pending !== request) return@LaunchedEffect
                val placement = latestCallbacks.commitJump(prepared)
                if (placement == null) {
                    // 准备与出口之间可能完成同步刷新，恢复原页后用最新数据重试。
                    transition = null
                    motion.progress.snapTo(0f)
                    continue
                }
                motion.handingOff = true
                val ready = snapshotFlow { layout }.first { it.state.agendaPlacementRevision >= placement }
                if (ready.state.agendaPlacementRevision != placement || ready.state.agendaTarget != date || !ready.coversTarget(date)) {
                    return@LaunchedEffect
                }
                val settled = placeAgendaTarget(listState, date, { layout }, motion)
                if (animate && settled && !motion.interrupted && pending === request && layout.state.agendaPlacementRevision == placement) {
                    motion.progress.snapTo(0f)
                    motion.entering = true
                    motion.handingOff = false
                    motion.progress.animateTo(1f, tween(180, easing = LinearOutSlowInEasing))
                }
                return@LaunchedEffect
            }
        } finally {
            if (pending === request) pending = null
            if (transition?.request === request) transition = null
            if (request.source == AgendaJumpSource.ACTIVE) latestCallbacks.finishJump(request)
        }
    }

    val onReadingInput by rememberUpdatedState {
        val request = pending
        if (request?.source == AgendaJumpSource.ACTIVE) {
            val motion = transition?.takeIf { it.request === request }
            if (motion?.handingOff == true) {
                motion.interrupted = true
            } else {
                if (motion?.animate == true) recovery = AgendaRecovery(motion)
                pending = null
            }
        }
    }
    val readingScroll = remember {
        object : NestedScrollConnection {
            override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
                if (source == NestedScrollSource.UserInput && available.y != 0f) onReadingInput()
                return Offset.Zero
            }
        }
    }
    // 定位结束后启动新收集，立即回报实际视口，即使范围与跳前相同。
    LaunchedEffect(listState, pending) {
        if (pending != null) return@LaunchedEffect
        snapshotFlow { visibleDates(listState.layoutInfo, latestDatesByKey) }
            .filterNotNull()
            .distinctUntilChanged()
            .collect { range ->
                if (pending == null) {
                    lastVisible = range
                    latestCallbacks.onVisibleRange(range.start, range.endInclusive)
                }
            }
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
    // 定位进行中保留当前窗口，落位后再按位置扩展。
    LaunchedEffect(nearStart, nearEnd, state.loading, items.size, state.agendaStartReached, state.agendaEndReached, pending, partial) {
        if (partial) return@LaunchedEffect
        if (state.loading || window == null || pending != null) return@LaunchedEffect
        val towardPast = nearStart && !state.agendaStartReached
        val towardFuture = nearEnd && !state.agendaEndReached
        if (towardPast || towardFuture) callbacks.onReachEdge(towardPast, towardFuture)
    }

    Box(
        modifier.fillMaxSize().clipToBounds().background(MaterialTheme.colorScheme.background)
            .nestedScroll(readingScroll)
            .pointerInput(Unit) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                    while (true) {
                        val event = awaitPointerEvent(PointerEventPass.Initial)
                        val change = event.changes.firstOrNull { it.id == down.id } ?: break
                        if (!change.pressed) break
                        val delta = change.position - down.position
                        if (abs(delta.y) > viewConfiguration.touchSlop && abs(delta.y) > abs(delta.x)) {
                            onReadingInput()
                            break
                        }
                    }
                }
            },
    ) {
        LazyColumn(
            state = listState,
            modifier = Modifier.fillMaxSize().graphicsLayer {
                val motion = transition?.takeIf { it.animate && it.request === pending }
                val distance = min(size.height * 0.12f, 48.dp.toPx())
                val restoring = recovery
                if (restoring != null) {
                    val remaining = restoring.remaining.value
                    alpha = 1f - remaining
                    translationY = restoring.direction * distance * remaining
                    return@graphicsLayer
                }
                val progress = motion?.progress?.value ?: 0f
                val entering = motion?.entering == true
                alpha = when {
                    motion == null -> 1f
                    motion.handingOff -> 0f
                    entering -> progress
                    else -> 1f - progress
                }
                translationY = agendaJumpOffset(motion?.request?.direction ?: 0, distance, progress, entering)
            }.testTag("列表"),
            contentPadding = PaddingValues(bottom = 96.dp),
        ) {
            items(items, key = { it.key() }) { item ->
                when (item) {
                    is AgendaItem.Heading -> AgendaHeading(item.date, today, state.showLunar, zone)
                    is AgendaItem.Row -> AgendaRow(
                        entry = item.entry,
                        day = item.date,
                        zone = zone,
                        color = CalendarColors.parse(item.entry.calendar.effectiveColor),
                        calendarName = item.entry.calendar.displayName,
                    ) {
                        callbacks.onOpenDetail(item.entry.occurrence.id)
                    }
                    is AgendaItem.Hint -> HintRow(item.date, partial)
                    is AgendaItem.More -> MoreRow(item.towardFuture) {
                        if (pending == null) callbacks.onMore(!item.towardFuture, item.towardFuture)
                    }
                    is AgendaItem.Empty -> EmptyRow()
                }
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
private fun AgendaRow(entry: DayEntryV2, day: LocalDate, zone: ZoneId, color: Color, calendarName: String, onClick: () -> Unit) {
    val event = entry.occurrence.ownerEvent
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
                    entry.occurrence.effective.summary.ifBlank { "(无标题)" },
                    style = MaterialTheme.typography.bodyLarge,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                val time = EventText.shortRange(entry.occurrence.span, day, zone)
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
private fun HintRow(date: LocalDate, partial: Boolean) {
    Text(
        "${EventText.monthDay(date)} ${EventText.weekday(date)} ${if (partial) "部分日程尚未载入" else "当日暂无日程"}",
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
