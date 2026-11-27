package cn.vectory.calwidget.ui.calendar

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import cn.vectory.calwidget.core.ical.EventSchedule
import cn.vectory.calwidget.core.ical.Occurrence
import cn.vectory.calwidget.ui.common.CalendarColors
import cn.vectory.calwidget.ui.common.EventText
import kotlinx.coroutines.flow.drop
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.temporal.ChronoUnit
import kotlin.math.roundToInt

/** 翻页基准日期：页码 = 与基准日期的天数差（时间线视图）/ 月数差（月视图）。 */
internal object PagerEpoch {
    val DATE: LocalDate = LocalDate.of(2024, 1, 1)
    const val TIMELINE_PAGES = 366 * 40
    const val MONTH_PAGES = 12 * 40

    fun pageFor(date: LocalDate): Int = ChronoUnit.DAYS.between(DATE, date).toInt().coerceIn(0, TIMELINE_PAGES - 1)
    fun dateFor(page: Int): LocalDate = DATE.plusDays(page.toLong())
    fun pageForMonth(firstDay: LocalDate): Int = ChronoUnit.MONTHS.between(DATE.withDayOfMonth(1), firstDay.withDayOfMonth(1)).toInt().coerceIn(0, MONTH_PAGES - 1)
    fun monthFor(page: Int): LocalDate = DATE.withDayOfMonth(1).plusMonths(page.toLong())
}

/** 时间线视图的数据回调。 */
internal class TimelineCallbacks(
    val onOpenDetail: (eventId: String, occurrenceStart: Long?) -> Unit,
    val onCreateAt: (date: LocalDate, time: LocalTime) -> Unit,
)

/**
 * 单日 / 三天 / 周：横向翻页，每页 [CalendarViewMode.days] 天。
 */
@Composable
internal fun TimelinePager(
    state: CalendarUiState,
    zone: ZoneId,
    jump: LocalDate?,
    onJumpConsumed: () -> Unit,
    onSettled: (LocalDate) -> Unit,
    callbacks: TimelineCallbacks,
    modifier: Modifier = Modifier,
) {
    val start = remember { state.anchorDate }
    val initialPage = remember { PagerEpoch.pageFor(start) }
    val pagerState = rememberPagerState(initialPage = initialPage, pageCount = { PagerEpoch.TIMELINE_PAGES })
    LaunchedEffect(pagerState) {
        snapshotFlow { pagerState.settledPage }.drop(1).collect { onSettled(PagerEpoch.dateFor(it)) }
    }
    LaunchedEffect(jump) {
        if (jump != null && jump != PagerEpoch.dateFor(pagerState.currentPage)) {
            pagerState.scrollToPage(PagerEpoch.pageFor(jump))
        }
        if (jump != null) onJumpConsumed()
    }
    HorizontalPager(state = pagerState, beyondViewportPageCount = 1, key = { it }, modifier = modifier) { page ->
        val pageDate = PagerEpoch.dateFor(page)
        val dates = datesFor(pageDate, state.mode, state.weekStartDay())
        TimelineView(dates = dates, items = state.items, zone = zone, callbacks = callbacks, colorOf = { id -> state.calendarById(id)?.effectiveColor ?: CalendarColors.DEFAULT_HEX_TEXT }, modifier = Modifier.fillMaxSize())
    }
}

internal fun datesFor(pageDate: LocalDate, mode: CalendarViewMode, weekStart: DayOfWeek): List<LocalDate> {
    val start = if (mode == CalendarViewMode.WEEK) pageDate.with(java.time.temporal.TemporalAdjusters.previousOrSame(weekStart)) else pageDate
    return List(mode.days.coerceAtLeast(1)) { start.plusDays(it.toLong()) }
}

private val HOUR_HEIGHT = 56.dp
private val GUTTER_WIDTH = 44.dp
private const val MINUTES_PER_DAY = 24 * 60

/** 一天内的事件分段（跨午夜拆分后的可见段）。 */
private data class Segment(val item: EventSchedule.Scheduled, val startMin: Int, val endMin: Int)

@Composable
internal fun TimelineView(
    dates: List<LocalDate>,
    items: List<EventSchedule.Scheduled>,
    zone: ZoneId,
    callbacks: TimelineCallbacks,
    colorOf: (calendarId: String) -> String,
    modifier: Modifier = Modifier,
) {
    val today = LocalDate.now(zone)
    val now = remember { mutableStateOf(Instant.now()) }
    LaunchedEffect(dates) {
        while (true) {
            now.value = Instant.now()
            kotlinx.coroutines.delay(60_000)
        }
    }
    val scroll = rememberScrollState()
    val density = LocalDensity.current
    LaunchedEffect(dates, density) {
        val nowMin = if (today in dates) minutesOfDay(now.value, zone) else 8 * 60
        val targetMin = (nowMin - 60).coerceAtLeast(0)
        scroll.scrollTo(with(density) { (HOUR_HEIGHT * (targetMin.toFloat() / 60f)).toPx() }.roundToInt())
    }
    val perDay = dates.associateWith { d -> items.filter { it.occurrence.coversDate(d, zone) } }
    val allDayRows = perDay.values.maxOfOrNull { list -> list.count { it.occurrence.allDay } }?.coerceAtMost(3) ?: 0
    val hourHeightPx = with(density) { HOUR_HEIGHT.toPx() }

    Column(modifier) {
        // 固定头部：日期 + 全天区
        Row(Modifier.fillMaxWidth()) {
            Spacer(Modifier.width(GUTTER_WIDTH))
            dates.forEach { d ->
                Column(Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally) {
                    DayHeader(d, d == today)
                    val allDay = perDay[d]!!.filter { it.occurrence.allDay }
                    allDay.take(3).forEach { s ->
                        val color = CalendarColors.parse(colorOf(s.event.calendarId))
                        AllDayChip(color, s.event.summary, Modifier.padding(horizontal = 2.dp, vertical = 1.dp).fillMaxWidth()) {
                            callbacks.onOpenDetail(s.event.id, s.occurrence.start.toEpochMilli())
                        }
                    }
                    if (allDay.size > 3) Text("+${allDay.size - 3}", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    repeat(allDayRows - allDay.take(3).size.coerceAtMost(3)) { Spacer(Modifier.height(22.dp)) }
                }
            }
        }
        // 可滚动时间线
        Box(Modifier.fillMaxWidth().weight(1f).verticalScroll(scroll)) {
            Row(Modifier.fillMaxWidth().height(HOUR_HEIGHT * 24)) {
                TimeGutter()
                dates.forEach { d ->
                    DayColumn(
                        date = d,
                        segments = segmentsFor(perDay[d]!!, d, zone),
                        isToday = d == today,
                        nowMinute = if (d == today) minutesOfDay(now.value, zone) else null,
                        hourHeightPx = hourHeightPx,
                        colorOf = colorOf,
                        onEmptyTap = { min -> callbacks.onCreateAt(d, LocalTime.of(min / 60, min % 60)) },
                        onOpenDetail = callbacks.onOpenDetail,
                        modifier = Modifier.weight(1f).fillMaxSize(),
                    )
                }
            }
        }
    }
}

private fun segmentsFor(list: List<EventSchedule.Scheduled>, day: LocalDate, zone: ZoneId): List<Segment> {
    val dayStart = day.atStartOfDay(zone)
    val dayEnd = day.plusDays(1).atStartOfDay(zone)
    return list.filter { !it.occurrence.allDay }.mapNotNull { s ->
        val start = maxOf(s.occurrence.start, dayStart.toInstant())
        val end = minOf(s.occurrence.end, dayEnd.toInstant())
        if (end <= start) return@mapNotNull null
        val startMin = java.time.Duration.between(dayStart.toInstant(), start).toMinutes().toInt()
        val endMin = java.time.Duration.between(dayStart.toInstant(), end).toMinutes().toInt().coerceAtLeast(startMin + 15)
        Segment(s, startMin, endMin.coerceAtMost(MINUTES_PER_DAY))
    }
}

internal fun minutesOfDay(instant: Instant, zone: ZoneId): Int {
    val t = instant.atZone(zone)
    return t.hour * 60 + t.minute
}

internal fun Occurrence.coversDate(date: LocalDate, zone: ZoneId): Boolean {
    if (allDay) return !allDayStart!!.isAfter(date) && allDayEndExcl!!.isAfter(date)
    val dayStart = date.atStartOfDay(zone).toInstant()
    val dayEnd = date.plusDays(1).atStartOfDay(zone).toInstant()
    return start < dayEnd && end > dayStart
}

@Composable
private fun DayHeader(date: LocalDate, isToday: Boolean) {
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 4.dp, bottom = 2.dp)) {
        Box(
            Modifier.size(28.dp).clip(CircleShape).background(if (isToday) MaterialTheme.colorScheme.primary else androidx.compose.ui.graphics.Color.Transparent),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                date.dayOfMonth.toString(),
                style = MaterialTheme.typography.titleSmall,
                color = if (isToday) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurface,
            )
        }
        Spacer(Modifier.width(4.dp))
        Text(EventText.weekday(date), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun AllDayChip(color: androidx.compose.ui.graphics.Color, title: String, modifier: Modifier, onClick: () -> Unit) {
    Box(
        modifier
            .height(20.dp)
            .clip(RoundedCornerShape(4.dp))
            .background(color.copy(alpha = 0.22f))
            .clickable(onClick = onClick)
            .padding(horizontal = 6.dp),
        contentAlignment = Alignment.CenterStart,
    ) {
        Text(title.ifBlank { "(无标题)" }, style = MaterialTheme.typography.labelSmall, color = color, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun TimeGutter() {
    Column(Modifier.width(GUTTER_WIDTH).height(HOUR_HEIGHT * 24)) {
        repeat(24) { h ->
            Box(Modifier.fillMaxWidth().height(HOUR_HEIGHT), contentAlignment = Alignment.TopCenter) {
                if (h > 0) Text("%02d".format(h), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.offset(y = (-8).dp))
            }
        }
    }
}

@Composable
private fun DayColumn(
    date: LocalDate,
    segments: List<Segment>,
    isToday: Boolean,
    nowMinute: Int?,
    hourHeightPx: Float,
    colorOf: (calendarId: String) -> String,
    onEmptyTap: (Int) -> Unit,
    onOpenDetail: (String, Long?) -> Unit,
    modifier: Modifier = Modifier,
) {
    val density = LocalDensity.current
    val layout = remember(segments) {
        val intervals = segments.map { s ->
            val dayStart = date.atStartOfDay(java.time.ZoneId.systemDefault()).toInstant()
            dayStart.plusSeconds(s.startMin * 60L) to dayStart.plusSeconds(s.endMin * 60L)
        }
        cn.vectory.calwidget.core.domain.OverlapLayout.assign(intervals)
    }
    BoxWithConstraints(modifier) {
        val dayWidth = maxWidth
        val maxColumns = layout.maxOfOrNull { it.columns } ?: 1
        val colWidth = dayWidth / maxColumns
        // 空白点击：放在最底层，事件块在上层自行消费点击
        Box(
            Modifier
                .fillMaxSize()
                .pointerInput(date) {
                    detectTapGestures { offset: Offset ->
                        val min = (offset.y / hourHeightPx * 60f).toInt().coerceIn(0, MINUTES_PER_DAY - 1)
                        onEmptyTap(min / 30 * 30)
                    }
                },
        )
        // 小时线
        repeat(25) { h ->
            Box(
                Modifier
                    .fillMaxWidth()
                    .height(1.dp)
                    .offset(y = with(density) { (hourHeightPx * h).toDp() })
                    .background(MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)),
            )
        }
        Box(
            Modifier
                .fillMaxWidth()
                .height(1.dp)
                .background(MaterialTheme.colorScheme.outlineVariant)
                .offset(y = with(density) { hourHeightPx.toDp() }),
        )
        // 事件块
        segments.forEachIndexed { index, s ->
            val slot = layout[index]
            // 分钟 → 像素：hourHeightPx 对应 60 分钟（曾误用 /1440 导致事件块贴顶）
            val topDp = with(density) { (hourHeightPx * s.startMin / 60f).toDp() }
            val heightDp = with(density) { (hourHeightPx * (s.endMin - s.startMin) / 60f).toDp() }.coerceAtLeast(22.dp)
            val color = CalendarColors.parse(colorOf(s.item.event.calendarId))
            // colWidth 已按簇的最大列数均分；这里不再除以 columns（曾误除导致列宽变成 1/9）
            val offX = with(density) { (colWidth.toPx() * slot.column).toDp() }
            val widthDp = with(density) { (colWidth.toPx() * slot.span.coerceAtLeast(1)).toDp() } - 2.dp
            Box(
                Modifier
                    .offset(x = offX + 1.dp, y = topDp)
                    .width(widthDp)
                    .height(heightDp)
                    .clip(RoundedCornerShape(6.dp))
                    .background(color)
                    .clickable { onOpenDetail(s.item.event.id, s.item.occurrence.start.toEpochMilli()) }
                    .padding(horizontal = 4.dp, vertical = 2.dp),
            ) {
                // 窄列（周视图）不显示时间、标题小字号多行；宽列（单日/三天）显示时间 + 标题
                val narrow = dayWidth < 80.dp
                Column {
                    if (heightDp > 36.dp && !narrow) {
                        Text(EventText.time(s.item.occurrence.start.atZone(ZoneId.systemDefault()).toLocalTime()), style = MaterialTheme.typography.labelSmall, color = androidx.compose.ui.graphics.Color.White.copy(alpha = 0.9f), maxLines = 1)
                    }
                    Text(
                        s.item.event.summary.ifBlank { "(无标题)" },
                        style = if (narrow) MaterialTheme.typography.labelSmall else MaterialTheme.typography.labelMedium,
                        color = androidx.compose.ui.graphics.Color.White,
                        maxLines = when {
                            narrow -> if (heightDp > 36.dp) 3 else 2
                            heightDp > 36.dp -> 2
                            else -> 1
                        },
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
        // 当前时间线
        if (isToday && nowMinute != null) {
            val yDp = with(density) { (hourHeightPx * nowMinute / 60f).toDp() }
            Box(Modifier.fillMaxWidth().height(2.dp).offset(y = yDp).background(MaterialTheme.colorScheme.error))
            Box(Modifier.offset(x = (-3).dp, y = yDp - 3.dp).size(8.dp).clip(CircleShape).background(MaterialTheme.colorScheme.error))
        }
    }
}

