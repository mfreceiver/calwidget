package cn.vectory.calwidget.ui.calendar

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import cn.vectory.calwidget.core.domain.CalendarProjection
import cn.vectory.calwidget.core.domain.DateWindow
import cn.vectory.calwidget.core.domain.DayEntry
import cn.vectory.calwidget.core.domain.MonthGrid
import cn.vectory.calwidget.core.ical.EventSchedule
import cn.vectory.calwidget.ui.common.CalendarColors
import cn.vectory.calwidget.ui.common.EventText
import cn.vectory.calwidget.ui.theme.CalWidgetColors
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filter
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId
import kotlin.math.floor

internal class WeekCallbacks(
    val onSelect: (LocalDate) -> Unit,
    val onCreateAt: (LocalDate) -> Unit,
    val onOpenDetail: (eventId: String, occurrenceStart: Long?) -> Unit,
    val onOverflow: (LocalDate) -> Unit,
    /** 小月历点日：在本视图内翻到那一周。 */
    val onJump: (LocalDate) -> Unit,
    /** 小月历放不下逐日点击目标时，整格作为入口：在月视图打开该月。 */
    val onOpenMonth: (LocalDate) -> Unit,
)

// 周视图尺寸（docs/REQUIREMENTS.md §3.4）
private val CELL_HEADER_HEIGHT = 24.dp
private val WEEK_CHIP_HEIGHT = 20.dp
private val WEEK_CHIP_GAP = 2.dp
private val WEEK_OVERFLOW_HEIGHT = 18.dp
/** 右下角悬浮按钮占用的宽度：56dp 按钮 + 16dp 边距；「今」与它同轴。 */
private val FAB_STRIP = 72.dp
private val MINI_MIN_WIDTH = 98.dp
private val MINI_MIN_HEIGHT = 110.dp
/** 逐日可点的最小目标宽度；更小时整格退化为「打开本月」。 */
private val MINI_DAY_TAP = 20.dp
private val MINI_ROW_HEIGHT = 17.dp

private val WeekHeaderNumberStyle = TextStyle(fontSize = 14.sp, lineHeight = 18.sp, fontWeight = FontWeight.Medium, fontFeatureSettings = "tnum")
private val WeekHeaderNameStyle = TextStyle(fontSize = 12.sp, lineHeight = 16.sp, fontWeight = FontWeight.Medium, fontFeatureSettings = "tnum")
private val MiniTitleStyle = TextStyle(fontSize = 12.sp, lineHeight = 16.sp, fontWeight = FontWeight.SemiBold, fontFeatureSettings = "tnum")
private val MiniTextStyle = TextStyle(fontSize = 10.sp, lineHeight = 13.sp, fontFeatureSettings = "tnum")

/** 周视图：横向翻周，每页一周（两列四行，七个日期格 + 小月历）。 */
@Composable
internal fun WeekPager(
    state: CalendarUiState,
    zone: ZoneId,
    today: LocalDate,
    jump: LocalDate?,
    onJumpConsumed: () -> Unit,
    /** 落页回调：[LocalDate] 是落定周的周首日；第二个参数是这次滚动由「今」发起时的目标日期（只随该次滚动的落页带回一次）。 */
    onSettled: (LocalDate, LocalDate?) -> Unit,
    callbacks: WeekCallbacks,
    modifier: Modifier = Modifier,
) {
    val weekStartDay = state.weekStartDay()
    // 分页边界只在重建 Pager（切换视图 / 改周首日）时确定；周始终对齐周首日，与锚点无关。
    val paging = remember(weekStartDay) { WeekPaging.of(weekStartDay) }
    val anchorPage = remember { paging.pageFor(state.anchorDate) }
    val pagerState = rememberPagerState(initialPage = anchorPage, pageCount = { paging.pageCount })
    val landing = remember { mutableStateOf<LocalDate?>(null) }
    LaunchedEffect(pagerState) {
        pagerState.interactionSource.interactions.collect { if (it is DragInteraction.Start) landing.value = null }
    }
    // rememberSaveable 恢复的是离开前保存的页码与偏移，锚点可能在离开期间已变（切换视图、进程重建）：
    // 以锚点为准在首次测量前校正，翻页中途的偏移也不恢复。只在首次组合时判定一次；之后用户翻页不会再触发。
    val restoredOffAnchor = remember { pagerState.currentPage != anchorPage || pagerState.currentPageOffsetFraction != 0f }
    if (restoredOffAnchor) {
        DisposableEffect(pagerState) {
            if (!pagerState.isScrollInProgress) pagerState.requestScrollToPage(anchorPage)
            onDispose { }
        }
    }
    LaunchedEffect(pagerState) {
        snapshotFlow { pagerState.isScrollInProgress }.drop(1).filter { !it }.collect {
            val target = landing.value
            landing.value = null
            onSettled(paging.dateFor(pagerState.settledPage), target)
        }
    }
    ApplyPagerJump(
        pagerState = pagerState,
        jump = jump,
        pageFor = paging::pageFor,
        landing = landing,
        onSamePage = callbacks.onSelect,
        onPageSettled = { page, target -> onSettled(paging.dateFor(page), target) },
        onJumpConsumed = onJumpConsumed,
    )
    HorizontalPager(state = pagerState, beyondViewportPageCount = 1, key = { it }, modifier = modifier) { page ->
        val weekStart = paging.dateFor(page)
        WeekView(
            weekStart = weekStart,
            today = today,
            selectedDate = state.selectedDate,
            showLunar = state.showLunar,
            items = state.items,
            zone = zone,
            colorOf = { id -> state.calendarById(id)?.effectiveColor ?: CalendarColors.DEFAULT_HEX_TEXT },
            calendarNameOf = { id -> state.calendarById(id)?.displayName.orEmpty() },
            callbacks = callbacks,
            modifier = Modifier.fillMaxSize().testTag("周历页-$weekStart"),
        )
    }
}

@Composable
internal fun WeekView(
    weekStart: LocalDate,
    today: LocalDate,
    selectedDate: LocalDate,
    showLunar: Boolean,
    items: List<EventSchedule.Scheduled>,
    zone: ZoneId,
    colorOf: (calendarId: String) -> String,
    calendarNameOf: (calendarId: String) -> String,
    callbacks: WeekCallbacks,
    modifier: Modifier = Modifier,
) {
    val dates = remember(weekStart) { weekDates(weekStart) }
    val window = DateWindow(weekStart, weekStart.plusDays(6))
    val byDay = remember(items, window, zone) { CalendarProjection.dayEntries(items, window, zone).groupBy { it.day } }
    val line = CalWidgetColors.gridLine
    Column(modifier) {
        for (row in 0 until 4) {
            if (row > 0) HorizontalDivider(thickness = 0.5.dp, color = line)
            Row(Modifier.weight(1f).fillMaxWidth()) {
                for (col in 0 until 2) {
                    val index = row * 2 + col
                    if (col > 0) Box(Modifier.fillMaxHeight().width(0.5.dp).background(line))
                    val cell = Modifier.weight(1f).fillMaxHeight()
                    if (index < 7) {
                        WeekDayCell(
                            date = dates[index],
                            entries = byDay[dates[index]].orEmpty(),
                            isToday = dates[index] == today,
                            isSelected = dates[index] == selectedDate,
                            showLunar = showLunar,
                            zone = zone,
                            colorOf = colorOf,
                            calendarNameOf = calendarNameOf,
                            callbacks = callbacks,
                            modifier = cell,
                        )
                    } else {
                        MiniMonth(
                            month = YearMonth.from(rowThursday(weekStart)),
                            weekStartDay = weekStart.dayOfWeek,
                            today = today,
                            currentWeek = dates,
                            callbacks = callbacks,
                            modifier = cell,
                        )
                    }
                }
            }
        }
    }
}

/** 一个日期格：日期头 + 单行通栏色块；放不下的日程折算成「+N」。点空白处 = 选中该日并新建日程。 */
@Composable
private fun WeekDayCell(
    date: LocalDate,
    entries: List<DayEntry>,
    isToday: Boolean,
    isSelected: Boolean,
    showLunar: Boolean,
    zone: ZoneId,
    colorOf: (calendarId: String) -> String,
    calendarNameOf: (calendarId: String) -> String,
    callbacks: WeekCallbacks,
    modifier: Modifier = Modifier,
) {
    BoxWithConstraints(modifier) {
        // n 个色块需要 n×高 + (n−1)×间距 ≤ 内容区高度
        val capacity = floor((maxHeight - CELL_HEADER_HEIGHT + WEEK_CHIP_GAP) / (WEEK_CHIP_HEIGHT + WEEK_CHIP_GAP)).toInt().coerceAtLeast(0)
        val fit = CalendarProjection.visibleAndHidden(entries.size, capacity)
        val scheme = MaterialTheme.colorScheme
        Column(
            Modifier
                .fillMaxSize()
                .testTag("周格-$date")
                .background(if (isSelected) scheme.primary.copy(alpha = 0.06f) else Color.Transparent)
                .selectable(
                    selected = isSelected,
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    role = Role.Button,
                ) {
                    callbacks.onSelect(date)
                    callbacks.onCreateAt(date)
                }
                .semantics { contentDescription = "${EventText.monthDay(date)} ${EventText.weekday(date)}" },
        ) {
            Row(
                Modifier.fillMaxWidth().heightIn(min = CELL_HEADER_HEIGHT).padding(start = 4.dp, end = 4.dp, top = 3.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(
                    date.dayOfMonth.toString(),
                    style = WeekHeaderNumberStyle,
                    fontWeight = if (isToday || isSelected) FontWeight.Bold else FontWeight.Medium,
                    color = if (isToday) CalWidgetColors.weekendTint else scheme.onSurface,
                )
                Text(
                    EventText.weekdayFull(date),
                    style = WeekHeaderNameStyle,
                    color = if (isToday) CalWidgetColors.weekendTint else scheme.onSurfaceVariant,
                )
                if (showLunar) {
                    Text(
                        Lunar.label(date, zone),
                        style = TextStyle(fontSize = 9.sp, lineHeight = 12.sp, fontFeatureSettings = "tnum"),
                        color = scheme.onSurfaceVariant,
                        maxLines = 1,
                    )
                }
            }
            Column(Modifier.padding(horizontal = 3.dp), verticalArrangement = Arrangement.spacedBy(WEEK_CHIP_GAP)) {
                entries.take(fit.visible).forEach { entry ->
                    CompactEventBlock(
                        text = entryText(entry, zone),
                        color = CalendarColors.parse(colorOf(entry.item.event.calendarId)),
                        singleLine = true,
                        onClick = { callbacks.onOpenDetail(entry.item.event.id, entry.item.occurrence.start.toEpochMilli()) },
                        modifier = Modifier.fillMaxWidth().height(WEEK_CHIP_HEIGHT),
                        description = chipDescription(entry, zone, calendarNameOf(entry.item.event.calendarId)),
                    )
                }
                if (fit.hidden > 0) {
                    OverflowBlock(
                        count = fit.hidden,
                        singleLine = true,
                        onClick = { callbacks.onOverflow(date) },
                        modifier = Modifier.fillMaxWidth().height(WEEK_OVERFLOW_HEIGHT).testTag("周溢出-$date"),
                    )
                }
            }
        }
    }
}

/** 「十一月」…「十二月」。 */
internal fun chineseMonth(value: Int): String {
    val digits = listOf("一", "二", "三", "四", "五", "六", "七", "八", "九")
    return when {
        value < 10 -> digits[value - 1]
        value == 10 -> "十"
        else -> "十" + digits[value - 11]
    } + "月"
}

/**
 * 末格小月历：与顶栏同月（本周周四所在月），六行含相邻月，当前周轻底色，今天红字。
 * 右下角被悬浮按钮占住，只画在按钮左侧；放不下六行七列时整格退化为「打开本月」入口，日期目标不足 20dp 宽时同样不逐日响应。
 */
@Composable
private fun MiniMonth(
    month: YearMonth,
    weekStartDay: DayOfWeek,
    today: LocalDate,
    currentWeek: List<LocalDate>,
    callbacks: WeekCallbacks,
    modifier: Modifier = Modifier,
) {
    val weeks = remember(month, weekStartDay) { MonthGrid.cells(month, weekStartDay) }
    val headerChars = remember(weekStartDay) { (0 until 7).map { i -> "一二三四五六日"[weekStartDay.plus(i.toLong()).value - 1].toString() } }
    val scheme = MaterialTheme.colorScheme
    val todayColor = CalWidgetColors.weekendTint
    val currentWeekBackground = scheme.secondaryContainer.copy(alpha = 0.55f)
    BoxWithConstraints(modifier) {
        // 右下角被悬浮按钮占住：小月历只画在按钮左侧的区域里。左右各留 4dp 内边距，七列平分其余宽度。
        val padH = 4.dp
        val miniWidth = minOf(maxWidth, (maxWidth - FAB_STRIP).coerceAtLeast(0.dp))
        val colWidth = (miniWidth - padH * 2) / 7
        val fits = miniWidth >= MINI_MIN_WIDTH && maxHeight >= MINI_MIN_HEIGHT
        val perDay = fits && colWidth >= MINI_DAY_TAP
        val openMonth: () -> Unit = { callbacks.onOpenMonth(month.atDay(1)) }
        if (!fits) {
            Column(
                Modifier.fillMaxSize().clickable(onClick = openMonth).padding(12.dp)
                    .semantics { contentDescription = "打开${chineseMonth(month.monthValue)}" },
            ) {
                Text(chineseMonth(month.monthValue), style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                Text("打开本月", style = MaterialTheme.typography.labelMedium, color = scheme.onSurfaceVariant)
            }
        } else {
            Column(
                Modifier
                    .width(miniWidth)
                    .then(if (perDay) Modifier else Modifier.clickable(onClick = openMonth))
                    .padding(horizontal = padH, vertical = 6.dp),
            ) {                Text(chineseMonth(month.monthValue), style = MiniTitleStyle, color = scheme.onSurface)
                Row(Modifier.padding(top = 2.dp)) {
                    headerChars.forEach { name ->
                        Box(Modifier.width(colWidth), contentAlignment = Alignment.Center) {
                            Text(name, style = MiniTextStyle, color = scheme.onSurfaceVariant)
                        }
                    }
                }
                weeks.forEach { week ->
                    Row {
                        week.forEach { date ->
                            val isToday = date == today
                            val inMonth = YearMonth.from(date) == month
                            val inCurrentWeek = date in currentWeek
                            Box(
                                Modifier
                                    .width(colWidth)
                                    .height(MINI_ROW_HEIGHT)
                                    .padding(0.5.dp)
                                    .background(if (inCurrentWeek) currentWeekBackground else Color.Transparent, RoundedCornerShape(4.dp))
                                    .then(
                                        if (perDay) {
                                            Modifier.clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) { callbacks.onJump(date) }
                                        } else {
                                            Modifier
                                        },
                                    )
                                    .semantics { if (perDay) contentDescription = "${EventText.monthDay(date)}，翻到该周" },
                                contentAlignment = Alignment.Center,
                            ) {
                                Text(
                                    date.dayOfMonth.toString(),
                                    style = MiniTextStyle,
                                    fontWeight = if (isToday) FontWeight.Bold else FontWeight.Normal,
                                    color = when {
                                        isToday -> todayColor
                                        inMonth -> scheme.onSurface
                                        else -> scheme.onSurfaceVariant.copy(alpha = 0.5f)
                                    },
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}
