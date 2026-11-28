package cn.vectory.calwidget.ui.calendar

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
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
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import cn.vectory.calwidget.core.domain.OverlapLayout
import cn.vectory.calwidget.core.ical.EventSchedule
import cn.vectory.calwidget.core.ical.Occurrence
import cn.vectory.calwidget.ui.common.CalendarColors
import cn.vectory.calwidget.ui.common.EventText
import cn.vectory.calwidget.ui.theme.CalInsetDivider
import cn.vectory.calwidget.ui.theme.CalWidgetColors
import cn.vectory.calwidget.ui.theme.calEventTonalStyle
import kotlinx.coroutines.flow.drop
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.temporal.ChronoUnit
import java.time.temporal.TemporalAdjusters
import kotlin.math.roundToInt

/** 翻页基准日期：时间线按视图天数翻页，月视图每次翻一个月。 */
internal object PagerEpoch {
    val DATE: LocalDate = LocalDate.of(2024, 1, 1)
    const val TIMELINE_PAGES = 366 * 40
    const val MONTH_PAGES = 12 * 40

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
    showLunar: Boolean = state.showLunar,
) {
    val pageDays = state.mode.days.coerceAtLeast(1)
    val weekStart = state.weekStartDay()
    val epoch = remember(state.mode, weekStart) {
        when (state.mode) {
            CalendarViewMode.WEEK -> PagerEpoch.DATE.with(TemporalAdjusters.previousOrSame(weekStart))
            CalendarViewMode.THREE_DAY -> {
                val offset = ChronoUnit.DAYS.between(PagerEpoch.DATE, state.anchorDate)
                PagerEpoch.DATE.plusDays(Math.floorMod(offset, pageDays.toLong()))
            }
            else -> PagerEpoch.DATE
        }
    }
    val pageCount = (PagerEpoch.TIMELINE_PAGES + pageDays - 1) / pageDays
    fun pageFor(date: LocalDate): Int =
        Math.floorDiv(ChronoUnit.DAYS.between(epoch, date), pageDays.toLong())
            .coerceIn(0L, pageCount.toLong() - 1)
            .toInt()
    fun dateFor(page: Int): LocalDate = epoch.plusDays(page.toLong() * pageDays)

    val pagerState = rememberPagerState(initialPage = pageFor(state.anchorDate), pageCount = { pageCount })
    LaunchedEffect(pagerState) {
        snapshotFlow { pagerState.settledPage }.drop(1).collect { onSettled(dateFor(it)) }
    }
    LaunchedEffect(jump) {
        if (jump != null) {
            val page = pageFor(jump)
            if (page != pagerState.settledPage) pagerState.scrollToPage(page)
            onJumpConsumed()
        }
    }
    HorizontalPager(state = pagerState, beyondViewportPageCount = 1, key = { it }, modifier = modifier) { page ->
        TimelineView(
            dates = datesFor(dateFor(page), state.mode, weekStart),
            items = state.items,
            zone = zone,
            callbacks = callbacks,
            colorOf = { id -> state.calendarById(id)?.effectiveColor ?: CalendarColors.DEFAULT_HEX_TEXT },
            modifier = Modifier.fillMaxSize(),
            showLunar = showLunar,
        )
    }
}

internal fun datesFor(pageDate: LocalDate, mode: CalendarViewMode, weekStart: DayOfWeek): List<LocalDate> {
    val start = if (mode == CalendarViewMode.WEEK) pageDate.with(TemporalAdjusters.previousOrSame(weekStart)) else pageDate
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
    showLunar: Boolean = true,
) {
    val now = remember { mutableStateOf(Instant.now()) }
    LaunchedEffect(dates) {
        while (true) {
            now.value = Instant.now()
            kotlinx.coroutines.delay(60_000)
        }
    }
    val today = now.value.atZone(zone).toLocalDate()
    val scroll = rememberScrollState()
    val density = LocalDensity.current
    LaunchedEffect(dates, density) {
        val nowMin = if (today in dates) minutesOfDay(now.value, zone) else 8 * 60
        val targetMin = (nowMin - 75).coerceAtLeast(0)
        scroll.scrollTo(with(density) { (HOUR_HEIGHT * (targetMin.toFloat() / 60f)).toPx() }.roundToInt())
    }
    val perDay = remember(dates, items, zone) {
        dates.associateWith { day -> items.filter { it.occurrence.coversDate(day, zone) } }
    }
    val hourHeightPx = with(density) { HOUR_HEIGHT.toPx() }

    Column(modifier) {
        TimelineHeader(dates, perDay, today, showLunar, zone, colorOf, callbacks.onOpenDetail)
        Column(Modifier.fillMaxWidth().weight(1f).verticalScroll(scroll)) {
            Spacer(Modifier.height(10.dp))
            Row(Modifier.fillMaxWidth().height(HOUR_HEIGHT * 24)) {
                TimeGutter()
                dates.forEach { d ->
                    DayColumn(
                        date = d,
                        segments = segmentsFor(perDay.getValue(d), d, zone),
                        isToday = d == today,
                        nowMinute = if (d == today) minutesOfDay(now.value, zone) else null,
                        hourHeightPx = hourHeightPx,
                        zone = zone,
                        colorOf = colorOf,
                        onEmptyTap = { min -> callbacks.onCreateAt(d, LocalTime.of(min / 60, min % 60)) },
                        onOpenDetail = callbacks.onOpenDetail,
                        modifier = Modifier.weight(1f).fillMaxSize(),
                    )
                }
            }
            Spacer(Modifier.height(140.dp))
        }
    }
}

private fun segmentsFor(list: List<EventSchedule.Scheduled>, day: LocalDate, zone: ZoneId): List<Segment> {
    val dayStart = day.atStartOfDay(zone).toInstant()
    val dayEnd = day.plusDays(1).atStartOfDay(zone).toInstant()
    return list.filter { !it.occurrence.allDay }.mapNotNull { s ->
        val start = maxOf(s.occurrence.start, dayStart)
        val end = minOf(s.occurrence.end, dayEnd)
        if (end <= start) return@mapNotNull null
        val startMin = minutesOfDay(start, zone)
        val endMin = if (end == dayEnd) MINUTES_PER_DAY else minutesOfDay(end, zone).coerceAtLeast(startMin + 15)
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
private fun TimelineHeader(
    dates: List<LocalDate>,
    perDay: Map<LocalDate, List<EventSchedule.Scheduled>>,
    today: LocalDate,
    showLunar: Boolean,
    zone: ZoneId,
    colorOf: (calendarId: String) -> String,
    onOpenDetail: (String, Long?) -> Unit,
) {
    val allDayByDate = remember(perDay) {
        perDay.mapValues { (_, items) -> items.filter { it.occurrence.allDay } }
    }
    val maxAllDay = allDayByDate.values.maxOfOrNull { it.size } ?: 0
    if (dates.size == 1 && maxAllDay == 0) {
        CalInsetDivider()
        return
    }
    Column(Modifier.fillMaxWidth().background(CalWidgetColors.cardContainer)) {
        when (dates.size) {
            1 -> Unit // 顶栏已完整展示当日日期、星期与农历，不再重复占高
            3 -> Row(Modifier.fillMaxWidth()) {
                Spacer(Modifier.width(GUTTER_WIDTH))
                dates.forEach { date ->
                    ThreeDayHeader(
                        date = date,
                        isToday = date == today,
                        lunar = if (showLunar) Lunar.label(date, zone) else null,
                        modifier = Modifier.weight(1f),
                    )
                }
            }
            else -> Row(Modifier.fillMaxWidth()) {
                Spacer(Modifier.width(GUTTER_WIDTH))
                dates.forEach { date ->
                    DayHeader(
                        date = date,
                        isToday = date == today,
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }
        if (maxAllDay > 0) {
            Column(Modifier.padding(vertical = 3.dp)) {
                repeat(maxAllDay.coerceAtMost(3)) { index ->
                    Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min)) {
                        if (index == 0) {
                            Box(Modifier.width(GUTTER_WIDTH).fillMaxHeight(), contentAlignment = Alignment.Center) {
                                Text("全天", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        } else {
                            Spacer(Modifier.width(GUTTER_WIDTH))
                        }
                        dates.forEach { date ->
                            val scheduled = allDayByDate.getValue(date).getOrNull(index)
                            Box(Modifier.weight(1f).fillMaxHeight().padding(horizontal = 2.dp, vertical = 1.dp)) {
                                if (scheduled != null) {
                                    TimelineEventCard(
                                        color = CalendarColors.parse(colorOf(scheduled.event.calendarId)),
                                        title = scheduled.event.summary,
                                        subtitle = null,
                                        compact = true,
                                        titleLines = 1,
                                        modifier = Modifier.fillMaxSize().heightIn(min = 22.dp),
                                        onClick = { onOpenDetail(scheduled.event.id, scheduled.occurrence.start.toEpochMilli()) },
                                    )
                                }
                            }
                        }
                    }
                }
                if (maxAllDay > 3) {
                    Row(Modifier.fillMaxWidth()) {
                        Spacer(Modifier.width(GUTTER_WIDTH))
                        dates.forEach { date ->
                            Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
                                val extra = allDayByDate.getValue(date).size - 3
                                if (extra > 0) {
                                    Text("+$extra", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                            }
                        }
                    }
                }
            }
        }
        CalInsetDivider()
    }
}

@Composable
private fun ThreeDayHeader(date: LocalDate, isToday: Boolean, lunar: String?, modifier: Modifier = Modifier) {
    val colors = MaterialTheme.colorScheme
    Row(
        modifier.padding(vertical = 6.dp, horizontal = 2.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp, Alignment.CenterHorizontally),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            EventText.weekdayShort(date),
            style = MaterialTheme.typography.labelSmall,
            fontWeight = if (isToday) FontWeight.Bold else FontWeight.Medium,
            color = when {
                isToday -> colors.primary
                date.dayOfWeek.value >= 6 -> CalWidgetColors.weekendTint
                else -> colors.onSurfaceVariant
            },
            maxLines = 1,
        )
        Box(
            Modifier.size(24.dp).background(if (isToday) colors.primary else Color.Transparent, CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                date.dayOfMonth.toString(),
                style = MaterialTheme.typography.labelLarge,
                fontWeight = if (isToday) FontWeight.SemiBold else FontWeight.Medium,
                color = if (isToday) colors.onPrimary else colors.onSurface,
                maxLines = 1,
            )
        }
        if (lunar != null) {
            Text(
                lunar,
                style = MaterialTheme.typography.labelSmall,
                fontSize = 10.sp,
                color = colors.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun DayHeader(date: LocalDate, isToday: Boolean, modifier: Modifier = Modifier) {
    val colors = MaterialTheme.colorScheme
    Column(
        modifier.padding(vertical = 3.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(1.dp),
    ) {
        Text(
            EventText.weekdayShort(date),
            style = MaterialTheme.typography.labelSmall,
            fontWeight = if (isToday) FontWeight.Bold else FontWeight.Medium,
            color = when {
                isToday -> colors.primary
                date.dayOfWeek.value >= 6 -> CalWidgetColors.weekendTint
                else -> colors.onSurfaceVariant
            },
            maxLines = 1,
        )
        Box(
            Modifier.size(24.dp).background(if (isToday) colors.primary else Color.Transparent, CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                date.dayOfMonth.toString(),
                style = MaterialTheme.typography.labelLarge,
                fontWeight = if (isToday) FontWeight.SemiBold else FontWeight.Medium,
                color = if (isToday) colors.onPrimary else colors.onSurface,
                maxLines = 1,
            )
        }
    }
}

@Composable
private fun TimelineEventCard(
    color: Color,
    title: String,
    subtitle: String?,
    compact: Boolean,
    titleLines: Int,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val style = calEventTonalStyle(color)
    Column(
        modifier
            .clip(RoundedCornerShape(8.dp))
            .background(style.container)
            .drawBehind { drawRect(style.accentBar, size = Size(3.dp.toPx(), size.height)) }
            .clickable(onClick = onClick)
            .padding(start = 6.dp, end = 3.dp, top = 2.dp, bottom = 2.dp),
        verticalArrangement = Arrangement.Center,
    ) {
        Text(
            title.ifBlank { "(无标题)" },
            style = if (compact) MaterialTheme.typography.labelSmall else MaterialTheme.typography.labelMedium,
            color = style.titleColor,
            maxLines = titleLines,
            overflow = TextOverflow.Ellipsis,
        )
        if (subtitle != null) {
            Text(
                subtitle,
                style = MaterialTheme.typography.labelSmall,
                color = style.subtitleColor,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun TimeGutter() {
    Box(Modifier.width(GUTTER_WIDTH).height(HOUR_HEIGHT * 24)) {
        for (hour in 1..23) {
            Text(
                hour.toString().padStart(2, '0'),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.align(Alignment.TopCenter).offset(y = HOUR_HEIGHT * hour - 8.dp),
            )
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
    zone: ZoneId,
    colorOf: (calendarId: String) -> String,
    onEmptyTap: (Int) -> Unit,
    onOpenDetail: (String, Long?) -> Unit,
    modifier: Modifier = Modifier,
) {
    val gridLine = CalWidgetColors.gridLine
    val background = if (isToday) CalWidgetColors.todayColumnTint else Color.Transparent
    val layout = remember(segments, date, zone) {
        val dayStart = date.atStartOfDay(zone).toInstant()
        val intervals = segments.map { s ->
            dayStart.plusSeconds(s.startMin * 60L) to dayStart.plusSeconds(s.endMin * 60L)
        }
        OverlapLayout.assign(intervals)
    }
    BoxWithConstraints(
        modifier.background(background).drawBehind {
            val dividerWidth = 0.5.dp.toPx()
            drawLine(gridLine.copy(alpha = 0.5f), Offset(dividerWidth / 2, 0f), Offset(dividerWidth / 2, size.height), dividerWidth)
            for (hour in 1..24) {
                val y = minOf(hour * hourHeightPx, size.height - dividerWidth / 2)
                drawLine(gridLine, Offset(0f, y), Offset(size.width, y), dividerWidth)
            }
        },
    ) {
        val dayWidth = maxWidth
        // 空白点击：放在最底层，事件块在上层自行消费点击
        Box(
            Modifier
                .fillMaxSize()
                .pointerInput(date, hourHeightPx, onEmptyTap) {
                    detectTapGestures { offset: Offset ->
                        val min = (offset.y / hourHeightPx * 60f).toInt().coerceIn(0, MINUTES_PER_DAY - 1)
                        onEmptyTap(min / 30 * 30)
                    }
                },
        )
        segments.forEachIndexed { index, segment ->
            val slot = layout[index]
            val colWidth = dayWidth / slot.columns
            val top = HOUR_HEIGHT * (segment.startMin / 60f)
            val segmentHeight = HOUR_HEIGHT * ((segment.endMin - segment.startMin) / 60f)
            val height = segmentHeight.coerceAtLeast(22.dp).coerceAtMost(HOUR_HEIGHT * 24 - top)
            val width = (colWidth * slot.span - 2.dp).coerceAtLeast(0.dp)
            val compact = width < 64.dp
            TimelineEventCard(
                color = CalendarColors.parse(colorOf(segment.item.event.calendarId)),
                title = segment.item.event.summary,
                subtitle = if (!compact && height >= 36.dp) EventText.time(segment.item.occurrence.start, zone) else null,
                compact = compact,
                titleLines = when {
                    height < 36.dp || (!compact && height < 54.dp) -> 1
                    compact && height >= 52.dp -> 3
                    else -> 2
                },
                modifier = Modifier
                    .offset(x = colWidth * slot.column + 1.dp, y = top)
                    .width(width)
                    .height(height),
                onClick = { onOpenDetail(segment.item.event.id, segment.item.occurrence.start.toEpochMilli()) },
            )
        }
        // 当前时间线
        if (isToday && nowMinute != null) {
            val yDp = HOUR_HEIGHT * (nowMinute / 60f)
            Box(Modifier.fillMaxWidth().height(2.dp).offset(y = yDp).background(MaterialTheme.colorScheme.error))
            Box(Modifier.offset(x = (-3).dp, y = yDp - 3.dp).size(8.dp).clip(CircleShape).background(MaterialTheme.colorScheme.error))
        }
    }
}

