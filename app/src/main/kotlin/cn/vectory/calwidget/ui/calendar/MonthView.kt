package cn.vectory.calwidget.ui.calendar

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.EventAvailable
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import cn.vectory.calwidget.core.domain.MonthGrid
import cn.vectory.calwidget.core.ical.EventSchedule
import cn.vectory.calwidget.core.ical.Occurrence
import cn.vectory.calwidget.core.model.SyncStatus
import cn.vectory.calwidget.ui.common.CalendarColors
import cn.vectory.calwidget.ui.common.EventText
import cn.vectory.calwidget.ui.theme.CalSectionCard
import cn.vectory.calwidget.ui.theme.CalWidgetColors
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filter
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId

internal class MonthCallbacks(
    val onSelect: (LocalDate) -> Unit,
    val onOpenDetail: (eventId: String, occurrenceStart: Long?) -> Unit,
)

/** 月视图：横向翻月，每页一个月（7 列网格 + 选中日列表）。 */
@Composable
internal fun MonthPager(
    state: CalendarUiState,
    zone: ZoneId,
    jump: LocalDate?,
    onJumpConsumed: () -> Unit,
    onSettled: (LocalDate) -> Unit,
    callbacks: MonthCallbacks,
    modifier: Modifier = Modifier,
) {
    val initialPage = remember { PagerEpoch.pageForMonth(state.anchorDate) }
    val pagerState = rememberPagerState(initialPage = initialPage, pageCount = { PagerEpoch.MONTH_PAGES })
    // rememberSaveable 恢复的是离开前保存的页码，锚点可能在离开期间已变（改周首日后重新定位、切换视图、进程重建）：
    // 以锚点为准在首次测量前校正，首帧不会闪现过期的页。只在首次组合时判定一次；之后用户翻页不会再触发。
    val restoredOffAnchor = remember { pagerState.currentPage != initialPage }
    if (restoredOffAnchor) {
        DisposableEffect(pagerState) {
            if (!pagerState.isScrollInProgress) pagerState.requestScrollToPage(initialPage)
            onDispose { }
        }
    }
    val weekStart = state.weekStartDay()
    // 「今」动画被手势打断时留下的待选中日期：等滚动落定，落在它所在月才选中，落回原月则丢弃。
    var pendingSelect by remember { mutableStateOf<LocalDate?>(null) }
    LaunchedEffect(pagerState) {
        // 每次滚动结束（动画或手势）都上报落页，页码没变也上报：被打断的「今」才能按最终落页纠正选中日。
        snapshotFlow { pagerState.isScrollInProgress }.drop(1).filter { !it }.collect {
            val page = pagerState.settledPage
            pendingSelect?.let { date ->
                pendingSelect = null
                if (PagerEpoch.pageForMonth(date) == page) callbacks.onSelect(date)
            }
            onSettled(PagerEpoch.monthFor(page))
        }
    }
    LaunchedEffect(jump) {
        val date = jump ?: return@LaunchedEffect
        val page = PagerEpoch.pageForMonth(date)
        try {
            if (pagerState.currentPage != page || pagerState.currentPageOffsetFraction != 0f || pagerState.isScrollInProgress) {
                pagerState.animateScrollToPage(page, animationSpec = tween(260, easing = FastOutSlowInEasing))
            }
            if (!pagerState.isScrollInProgress && pagerState.settledPage == page) {
                callbacks.onSelect(date)
            }
        } catch (e: CancellationException) {
            // 手势打断时若已越过目标页中线，只记下今天；滚动落定在目标月才由落页监听选中，落回原月则丢弃。
            if (pagerState.currentPage == page) pendingSelect = date
            throw e
        } finally {
            onJumpConsumed()
        }
    }
    HorizontalPager(state = pagerState, beyondViewportPageCount = 1, key = { it }, modifier = modifier) { page ->
        val month = YearMonth.from(PagerEpoch.monthFor(page))
        val weeks = remember(month, weekStart) { MonthGrid.cells(month, weekStart) }
        MonthView(
            month = month,
            weeks = weeks,
            showLunar = state.showLunar,
            selectedDate = state.selectedDate,
            items = state.items,
            zone = zone,
            colorOf = { id -> state.calendarById(id)?.effectiveColor ?: CalendarColors.DEFAULT_HEX_TEXT },
            calendarNameOf = { id -> state.calendarById(id)?.displayName.orEmpty() },
            callbacks = callbacks,
            modifier = Modifier.fillMaxSize().testTag("月历页-$month"),
        )
    }
}

@Composable
internal fun MonthView(
    month: YearMonth,
    weeks: List<List<LocalDate>>,
    showLunar: Boolean,
    selectedDate: LocalDate,
    items: List<EventSchedule.Scheduled>,
    zone: ZoneId,
    colorOf: (calendarId: String) -> String,
    calendarNameOf: (calendarId: String) -> String,
    callbacks: MonthCallbacks,
    modifier: Modifier = Modifier,
) {
    val today = LocalDate.now(zone)
    val gridStart = weeks.first().first()
    val gridEnd = weeks.last().last().plusDays(1)
    val byDate = remember(items, gridStart, gridEnd, zone) {
        items.flatMap { scheduled ->
            scheduled.datesIn(gridStart, gridEnd, zone).map { date -> date to scheduled }
        }.groupBy({ it.first }, { it.second })
    }
    val dayItems = remember(byDate, selectedDate) {
        byDate[selectedDate].orEmpty().sortedWith(
            compareByDescending<EventSchedule.Scheduled> { it.occurrence.allDay }
                .thenBy { it.occurrence.start }
                .thenBy { it.event.summary }
                .thenBy { it.event.id },
        )
    }
    val rowHeight = if (showLunar) 48.dp else 38.dp
    Column(modifier) {
        CalSectionCard(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp),
            contentPadding = PaddingValues(horizontal = 6.dp, vertical = 6.dp),
        ) {
            WeekdayHeader(weeks.first())
            Spacer(Modifier.height(4.dp))
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                weeks.forEach { week ->
                    Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min).heightIn(min = rowHeight)) {
                        week.forEach { date ->
                            MonthCell(
                                date = date,
                                inMonth = YearMonth.from(date) == month,
                                isToday = date == today,
                                isSelected = date == selectedDate,
                                lunar = if (showLunar) Lunar.label(date, zone) else null,
                                items = byDate[date].orEmpty(),
                                colorOf = colorOf,
                                onClick = { callbacks.onSelect(date) },
                                modifier = Modifier.weight(1f).fillMaxHeight(),
                            )
                        }
                    }
                }
            }
        }
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            val label = "${EventText.monthDay(selectedDate)} ${EventText.weekday(selectedDate)}"
            Text(
                if (selectedDate == today) "今天 · $label" else label,
                style = MaterialTheme.typography.titleSmall,
                modifier = Modifier.weight(1f),
            )
            if (dayItems.isNotEmpty()) {
                Surface(shape = CircleShape, color = MaterialTheme.colorScheme.secondaryContainer) {
                    Text(
                        "${dayItems.size} 项",
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                        style = MaterialTheme.typography.labelSmall,
                    )
                }
            }
        }

        if (dayItems.isEmpty()) {
            Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Icon(
                        Icons.Outlined.EventAvailable,
                        contentDescription = null,
                        modifier = Modifier.size(32.dp),
                        tint = MaterialTheme.colorScheme.primary,
                    )
                    Text("当日暂无日程", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        } else {
            LazyColumn(
                Modifier.fillMaxWidth().weight(1f),
                contentPadding = PaddingValues(start = 12.dp, end = 12.dp, top = 4.dp, bottom = 140.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                items(dayItems, key = { it.event.id + "|" + it.occurrence.start }) { scheduled ->
                    val calendarId = scheduled.event.calendarId
                    MonthListRow(
                        scheduled = scheduled,
                        day = selectedDate,
                        zone = zone,
                        color = CalendarColors.parse(colorOf(calendarId)),
                        calendarName = calendarNameOf(calendarId),
                    ) {
                        callbacks.onOpenDetail(scheduled.event.id, scheduled.occurrence.start.toEpochMilli())
                    }
                }
            }
        }
    }
}

private fun EventSchedule.Scheduled.datesIn(start: LocalDate, end: LocalDate, zone: ZoneId): List<LocalDate> {
    val o = occurrence
    if (!o.coversDateRange(start, end, zone)) return emptyList()
    val from = maxOf(start, if (o.allDay) o.allDayStart!! else o.start.atZone(zone).toLocalDate())
    val to = minOf(end.minusDays(1), if (o.allDay) o.allDayEndExcl!!.minusDays(1) else o.end.minusNanos(1).atZone(zone).toLocalDate())
    return generateSequence(from) { it.plusDays(1) }.takeWhile { !it.isAfter(to) }.toList()
}

private fun Occurrence.coversDateRange(start: LocalDate, end: LocalDate, zone: ZoneId): Boolean =
    if (allDay) allDayStart!!.isBefore(end) && allDayEndExcl!!.isAfter(start)
    else this.start < end.atStartOfDay(zone).toInstant() && this.end > start.atStartOfDay(zone).toInstant()

@Composable
private fun WeekdayHeader(dates: List<LocalDate>) {
    Row(Modifier.fillMaxWidth()) {
        dates.forEach { date ->
            Text(
                EventText.weekdayShort(date),
                style = MaterialTheme.typography.labelMedium,
                color = if (date.dayOfWeek.value >= 6) CalWidgetColors.weekendTint else MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.weight(1f).padding(vertical = 4.dp),
                textAlign = TextAlign.Center,
            )
        }
    }
}

@Composable
private fun MonthCell(
    date: LocalDate,
    inMonth: Boolean,
    isToday: Boolean,
    isSelected: Boolean,
    lunar: String?,
    items: List<EventSchedule.Scheduled>,
    colorOf: (calendarId: String) -> String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = items.map { colorOf(it.event.calendarId) }.distinct()
    val scheme = MaterialTheme.colorScheme
    val cellShape = RoundedCornerShape(10.dp)
    val cellBackground by animateColorAsState(when {
        isSelected && isToday -> scheme.primary
        isSelected -> scheme.primaryContainer
        isToday -> scheme.primary.copy(alpha = 0.10f)
        else -> Color.Transparent
    }, tween(160))
    val cellForeground by animateColorAsState(when {
        isSelected && isToday -> scheme.onPrimary
        isSelected -> scheme.onPrimaryContainer
        isToday -> scheme.primary
        inMonth -> scheme.onSurface
        else -> scheme.onSurfaceVariant.copy(alpha = 0.5f)
    }, tween(160))
    val cellBorder = when {
        isSelected && !isToday -> Modifier.border(1.dp, scheme.primary.copy(alpha = 0.45f), cellShape)
        !isSelected && isToday -> Modifier.border(1.25.dp, scheme.primary, cellShape)
        else -> Modifier
    }
    Column(
        modifier
            .padding(horizontal = 2.dp)
            .clip(cellShape)
            .background(cellBackground, cellShape)
            .then(cellBorder)
            .testTag("日期格-$date")
            .selectable(selected = isSelected, role = Role.Button, onClick = onClick)
            .padding(vertical = 3.dp, horizontal = 2.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(0.dp),
        ) {
            Text(
                date.dayOfMonth.toString(),
                style = MaterialTheme.typography.bodyMedium,
                fontSize = 15.sp,
                lineHeight = 17.sp,
                fontWeight = if (isSelected || isToday) FontWeight.Bold else FontWeight.Normal,
                color = cellForeground,
                maxLines = 1,
            )
            if (lunar != null) {
                val lunarColor by animateColorAsState(when {
                    isSelected && isToday -> scheme.onPrimary.copy(alpha = 0.88f)
                    isSelected -> if (Lunar.isMonthName(lunar)) scheme.primary else scheme.onPrimaryContainer.copy(alpha = 0.80f)
                    !inMonth -> (if (Lunar.isMonthName(lunar)) scheme.primary else scheme.onSurfaceVariant).copy(alpha = 0.5f)
                    Lunar.isMonthName(lunar) -> scheme.primary
                    else -> scheme.onSurfaceVariant
                }, tween(160))
                Text(
                    lunar,
                    style = MaterialTheme.typography.labelSmall,
                    fontSize = 10.sp,
                    lineHeight = 12.sp,
                    color = lunarColor,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        Spacer(Modifier.height(2.dp))
        DotRow(colors, items.size, isSelected = isSelected, isToday = isToday)
    }
}

/** 最多 3 个颜色各异的圆点，其余日程显示数量。 */
@Composable
private fun DotRow(colorsHex: List<String>, total: Int, isSelected: Boolean, isToday: Boolean) {
    val scheme = MaterialTheme.colorScheme
    val onSolidPrimary = isSelected && isToday
    val extraColor = when {
        onSolidPrimary -> scheme.onPrimary.copy(alpha = 0.88f)
        isSelected -> scheme.onPrimaryContainer.copy(alpha = 0.78f)
        else -> scheme.onSurfaceVariant
    }
    Row(
        Modifier.height(8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        val dots = colorsHex.take(3)
        dots.forEach { hex ->
            Box(
                Modifier
                    .size(4.dp)
                    .background(CalendarColors.parse(hex), CircleShape)
                    .then(
                        if (onSolidPrimary) Modifier.border(0.5.dp, scheme.onPrimary.copy(alpha = 0.7f), CircleShape)
                        else Modifier,
                    ),
            )
        }
        val extra = total - dots.size
        if (extra > 0) {
            Text(
                "+$extra",
                style = MaterialTheme.typography.labelSmall,
                fontSize = 8.sp,
                lineHeight = 8.sp,
                color = extraColor,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun MonthListRow(
    scheduled: EventSchedule.Scheduled,
    day: LocalDate,
    zone: ZoneId,
    color: Color,
    calendarName: String,
    onClick: () -> Unit,
) {
    CalSectionCard(
        shape = RoundedCornerShape(14.dp),
        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
        onClick = onClick,
    ) {
        Row(
            Modifier.fillMaxWidth().height(IntrinsicSize.Min),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Box(Modifier.width(4.dp).fillMaxHeight().background(color, RoundedCornerShape(2.dp)))
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    scheduled.event.summary.ifBlank { "(无标题)" },
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                val time = EventText.shortRange(scheduled.occurrence, day, zone)
                Text(
                    if (calendarName.isBlank()) time else "$time · $calendarName",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (scheduled.event.syncStatus != SyncStatus.CLEAN) {
                    EventSyncBadge(scheduled.event.syncStatus)
                }
            }
        }
    }
}

@Composable
private fun EventSyncBadge(status: SyncStatus) {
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
