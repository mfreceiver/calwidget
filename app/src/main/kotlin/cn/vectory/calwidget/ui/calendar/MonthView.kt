package cn.vectory.calwidget.ui.calendar

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import cn.vectory.calwidget.core.domain.MonthGrid
import cn.vectory.calwidget.core.ical.EventSchedule
import cn.vectory.calwidget.core.ical.Occurrence
import cn.vectory.calwidget.ui.common.CalendarColors
import cn.vectory.calwidget.ui.common.EventText
import kotlinx.coroutines.flow.drop
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId

internal class MonthCallbacks(
    val onSelect: (LocalDate) -> Unit,
    val onOpenDetail: (eventId: String, occurrenceStart: Long?) -> Unit,
    val onCreateOn: (date: LocalDate) -> Unit,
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
    val initialPage = remember { PagerEpoch.pageForMonth(state.anchorDate.withDayOfMonth(1)) }
    val pagerState = rememberPagerState(initialPage = initialPage, pageCount = { PagerEpoch.MONTH_PAGES })
    LaunchedEffect(pagerState) {
        snapshotFlow { pagerState.settledPage }.drop(1).collect { onSettled(PagerEpoch.monthFor(it)) }
    }
    LaunchedEffect(jump) {
        if (jump != null && YearMonth.from(jump) != YearMonth.from(PagerEpoch.monthFor(pagerState.currentPage))) {
            pagerState.scrollToPage(PagerEpoch.pageForMonth(jump))
        }
        if (jump != null) onJumpConsumed()
    }
    HorizontalPager(state = pagerState, beyondViewportPageCount = 1, key = { it }, modifier = modifier) { page ->
        val month = PagerEpoch.monthFor(page)
        // 月视图实际显示 5–6 周，首尾含相邻月份日期：按整张网格范围取日程，使前后月的日程也显示圆点。
        val weeks = MonthGrid.cells(YearMonth.from(month), state.weekStartDay())
        val gridStart = weeks.first().first()
        val gridEnd = weeks.last().last().plusDays(1)
        val visible = state.items.filter { it.inRange(gridStart, gridEnd, zone) }
        MonthView(
            month = month,
            gridStart = gridStart,
            gridEnd = gridEnd,
            weekStart = state.weekStartDay(),
            showLunar = state.showLunar,
            selectedDate = state.selectedDate,
            items = visible,
            zone = zone,
            colorOf = { id -> state.calendarById(id)?.effectiveColor ?: CalendarColors.DEFAULT_HEX_TEXT },
            callbacks = callbacks,
            modifier = Modifier.fillMaxSize(),
        )
    }
}

/** 日程与 [start, end) 这段日期范围有交集。 */
private fun EventSchedule.Scheduled.inRange(start: LocalDate, end: LocalDate, zone: ZoneId): Boolean = occurrence.inRange(start, end, zone)

private fun Occurrence.inRange(start: LocalDate, end: LocalDate, zone: ZoneId): Boolean {
    val o = this
    return if (o.allDay) o.allDayStart!!.isBefore(end) && o.allDayEndExcl!!.isAfter(start)
    else o.start < end.atStartOfDay(zone).toInstant() && o.end > start.atStartOfDay(zone).toInstant()
}

@Composable
internal fun MonthView(
    month: LocalDate,
    weekStart: DayOfWeek,
    modifier: Modifier = Modifier,
    gridStart: LocalDate = month.withDayOfMonth(1),
    gridEnd: LocalDate = month.withDayOfMonth(1).plusMonths(1),
    showLunar: Boolean,
    selectedDate: LocalDate,
    items: List<EventSchedule.Scheduled>,
    zone: ZoneId,
    colorOf: (calendarId: String) -> String,
    callbacks: MonthCallbacks,
) {
    val today = LocalDate.now(zone)
    val zoneForLunar = zone
    val byDate = remember(items, month, gridStart, gridEnd, zone) {
        items.flatMap { s -> s.datesIn(gridStart, gridEnd, zone).map { d -> d to s } }.groupBy({ it.first }, { it.second })
    }
    val dayItems = byDate[selectedDate].orEmpty().sortedWith(compareBy({ it.occurrence.allDay }, { it.occurrence.allDay }, { it.occurrence.start }))
    Column(modifier) {
        WeekdayHeader(weekStart)
        val weeks = MonthGrid.cells(YearMonth.from(month), weekStart)
        weeks.forEach { week ->
            Row(Modifier.fillMaxWidth().weight(1f)) {
                week.forEach { date ->
                    MonthCell(
                        date = date,
                        inMonth = YearMonth.from(date) == YearMonth.from(month),
                        isToday = date == today,
                        isSelected = date == selectedDate,
                        lunar = if (showLunar) Lunar.label(date, zoneForLunar) else null,
                        items = byDate[date].orEmpty(),
                        colorOf = colorOf,
                        onClick = { callbacks.onSelect(date) },
                        modifier = Modifier.weight(1f).fillMaxSize(),
                    )
                }
            }
        }
        HorizontalDivider()
        // 选中日列表：全天在前，其余按开始时间
        Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(
                if (selectedDate == today) "今天 · ${EventText.monthDay(selectedDate)} ${EventText.weekday(selectedDate)}" else "${EventText.monthDay(selectedDate)} ${EventText.weekday(selectedDate)}",
                style = MaterialTheme.typography.titleSmall,
                modifier = Modifier.weight(1f),
            )
            Text("新建", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary, modifier = Modifier.clickable { callbacks.onCreateOn(selectedDate) }.padding(4.dp))
        }
        if (dayItems.isEmpty()) {
            Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
                Text("没有日程", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        } else {
            LazyColumn(Modifier.fillMaxWidth().weight(1f), contentPadding = PaddingValues(bottom = 16.dp)) {
                items(dayItems, key = { it.event.id + "|" + it.occurrence.start }) { s ->
                    MonthListRow(s, selectedDate, zone, CalendarColors.parse(colorOf(s.event.calendarId))) {
                        callbacks.onOpenDetail(s.event.id, s.occurrence.start.toEpochMilli())
                    }
                }
            }
        }
    }
}

private fun EventSchedule.Scheduled.datesIn(start: LocalDate, end: LocalDate, zone: ZoneId): List<LocalDate> {
    val o = occurrence
    val from = maxOf(start, if (o.allDay) o.allDayStart!! else o.start.atZone(zone).toLocalDate())
    val to = minOf(end.minusDays(1), if (o.allDay) o.allDayEndExcl!!.minusDays(1) else o.end.minusSeconds(1).atZone(zone).toLocalDate())
    return if (to.isBefore(from)) emptyList() else generateSequence(from) { it.plusDays(1) }.takeWhile { !it.isAfter(to) }.toList()
}

@Composable
private fun HorizontalDivider() {
    Box(Modifier.fillMaxWidth().height(1.dp).background(MaterialTheme.colorScheme.outlineVariant))
}

@Composable
private fun WeekdayHeader(weekStart: DayOfWeek) {
    val labels = EventText.WEEKDAYS
    val startIdx = weekStart.value - 1
    Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp)) {
        repeat(7) { i ->
            val idx = (startIdx + i) % 7
            val label = if (idx == 6) "周日" else labels[idx]
            Text(
                label,
                style = MaterialTheme.typography.labelMedium,
                color = if (idx == 5 || idx == 6) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.weight(1f).padding(vertical = 6.dp),
                textAlign = androidx.compose.ui.text.style.TextAlign.Center,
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
    val colors = remember(items) { items.map { colorOf(it.event.calendarId) }.distinct() }
    Column(modifier.clickable(onClick = onClick).padding(top = 2.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Box(
            Modifier
                .size(30.dp)
                .clip(CircleShape)
                .background(when {
                    isSelected -> MaterialTheme.colorScheme.primary.copy(alpha = if (isToday) 1f else 0.16f)
                    else -> Color.Transparent
                })
                .then(if (isToday && !isSelected) Modifier.border(1.5.dp, MaterialTheme.colorScheme.primary, CircleShape) else Modifier),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                date.dayOfMonth.toString(),
                style = MaterialTheme.typography.bodyMedium,
                color = when {
                    isSelected && isToday -> MaterialTheme.colorScheme.onPrimary
                    inMonth -> MaterialTheme.colorScheme.onSurface
                    else -> MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f)
                },
            )
        }
        if (lunar != null) {
            Text(
                lunar,
                style = MaterialTheme.typography.labelSmall,
                color = if (lunar.length <= 2 && lunar !in setOf("初一") && Lunar.isMonthName(lunar)) MaterialTheme.colorScheme.primary.copy(alpha = 0.8f) else MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Spacer(Modifier.height(2.dp))
        DotRow(colors, items.size)
    }
}

/** 最多 3 个彩色圆点（按日历去重），更多时显示 `+N`。 */
@Composable
private fun DotRow(colorsHex: List<String>, total: Int) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(2.dp)) {
        val dots = colorsHex.take(3)
        dots.forEach { hex -> Box(Modifier.size(5.dp).clip(CircleShape).background(CalendarColors.parse(hex))) }
        val extra = total - dots.size
        if (extra > 0) Text("+$extra", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
    }
}

@Composable
private fun MonthListRow(s: EventSchedule.Scheduled, day: LocalDate, zone: ZoneId, color: Color, onClick: () -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.width(4.dp).height(36.dp).clip(RoundedCornerShape(2.dp)).background(color))
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(s.event.summary.ifBlank { "(无标题)" }, style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
            val label = buildString {
                append(EventText.shortStart(s.occurrence, day, zone))
                val cal = s.event.calendarId
                if (s.event.syncStatus != cn.vectory.calwidget.core.model.SyncStatus.CLEAN) append(" · ").append(EventText.syncStatusText(s.event))
            }
            Text(label, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}
