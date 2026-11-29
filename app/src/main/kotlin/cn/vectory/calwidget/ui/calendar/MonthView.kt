package cn.vectory.calwidget.ui.calendar

import androidx.compose.foundation.background
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.wrapContentHeight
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
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.Measurable
import androidx.compose.ui.layout.Placeable
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import cn.vectory.calwidget.core.domain.CalendarProjection
import cn.vectory.calwidget.core.domain.DateWindow
import cn.vectory.calwidget.core.domain.MonthGrid
import cn.vectory.calwidget.core.domain.WeekBlock
import cn.vectory.calwidget.core.domain.WeekFit
import cn.vectory.calwidget.core.domain.allocateRowHeights
import cn.vectory.calwidget.core.domain.fitWeekBlocks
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
import kotlin.math.min
import kotlin.math.roundToInt

internal class MonthCallbacks(
    val onSelect: (LocalDate) -> Unit,
    val onCreateAt: (LocalDate) -> Unit,
    val onOpenDetail: (eventId: String, occurrenceStart: Long?) -> Unit,
    val onOverflow: (LocalDate) -> Unit,
)

// 网格尺寸（docs/REQUIREMENTS.md §3.2）：周数槽、日期带、色块内距与间距、「+N」高度、星期表头、悬浮按钮留白、周行保底高度。
private val GUTTER = 24.dp
private val BAND_HEIGHT = 20.dp
private val CHIP_PAD_H = 3.dp
private val CHIP_PAD_V = 2.dp
private val CHIP_GAP = 2.dp
private val OVERFLOW_HEIGHT = 16.dp
private val HEADER_HEIGHT = 24.dp
private val FAB_CLEARANCE = 72.dp
/** 周行保底高度：放得下日期带和一条两行色块；没有日程的周也保留这一条的高度，不塌成细线。 */
private val ROW_FLOOR = 64.dp
private const val CHIP_MAX_LINES = 2
/** 一行模式下能放下「时间 + 标题」的最小列宽；更窄的列只显示时间。 */
private val WIDE_COLUMN = 96.dp

private val DayNumberStyle = TextStyle(fontSize = 14.sp, lineHeight = 18.sp, fontWeight = FontWeight.Medium, fontFeatureSettings = "tnum")
private val LunarStyle = TextStyle(fontSize = 9.sp, lineHeight = 11.sp, fontFeatureSettings = "tnum")
private val WeekNumberStyle = TextStyle(fontSize = 11.sp, lineHeight = 14.sp, fontWeight = FontWeight.Medium, fontFeatureSettings = "tnum")

/** 一周行的排布结果（像素）：色块位置、各列隐藏数与行高。[singleLine] 为一行色块的紧凑模式（默认两行）。 */
private class MonthRowPlan(val blocks: List<WeekBlock>, val fit: WeekFit, val height: Float, val singleLine: Boolean)

/** 月视图：横向翻月，每页一个月（周数槽 + 七列网格，色块直接显示日程），严格一屏、不纵向滚动。 */
@Composable
internal fun MonthPager(
    state: CalendarUiState,
    zone: ZoneId,
    today: LocalDate,
    jump: LocalDate?,
    onJumpConsumed: () -> Unit,
    /** 落页回调：[LocalDate] 是落定月的首日；第二个参数是这次滚动由「今」发起时的目标日期（只随该次滚动的落页带回一次）。 */
    onSettled: (LocalDate, LocalDate?) -> Unit,
    callbacks: MonthCallbacks,
    modifier: Modifier = Modifier,
) {
    val initialPage = remember { PagerEpoch.pageForMonth(state.anchorDate) }
    val pagerState = rememberPagerState(initialPage = initialPage, pageCount = { PagerEpoch.MONTH_PAGES })
    // 「今」的目标只属于本 Pager 实例和它发起的那一次滚动：用户开始拖动页面（含接管「今」动画）即丢弃，之后的落页按普通翻页处理；
    // 本 Pager 离开组合（切换视图 / 改周首日 / 界面重建）目标随之消失，不会影响下一个 Pager。
    val landing = remember { mutableStateOf<LocalDate?>(null) }
    LaunchedEffect(pagerState) {
        pagerState.interactionSource.interactions.collect { if (it is DragInteraction.Start) landing.value = null }
    }
    // rememberSaveable 恢复的是离开前保存的页码与偏移，锚点可能在离开期间已变（改周首日后重新定位、切换视图、进程重建）：
    // 以锚点为准在首次测量前校正，翻页中途的偏移也不恢复，首帧不会闪现过期的页或露出相邻页的格子。
    // 只在首次组合时判定一次；之后用户翻页不会再触发。
    val restoredOffAnchor = remember { pagerState.currentPage != initialPage || pagerState.currentPageOffsetFraction != 0f }
    if (restoredOffAnchor) {
        DisposableEffect(pagerState) {
            if (!pagerState.isScrollInProgress) pagerState.requestScrollToPage(initialPage)
            onDispose { }
        }
    }
    LaunchedEffect(pagerState) {
        // 每次滚动结束（动画或手势）都上报落页，页码没变也上报：选中日由 ViewModel 按最终落页与「今」目标决定
        // （落页正是「今」要翻到的那一页且网格内有目标就选中它）。目标只随之后第一次被观察到的落稳带回一次并随即清除：
        // 动画被手势接管后落在别的月按普通翻页处理，之后的无障碍翻页等普通滚动也不会再被当成「今」落页。
        // snapshotFlow 只采样滚动状态，连续交接的短暂落稳可能被合并——因此跨页动画正常结束时由跳转协程直接上报落页，不依赖这里。
        snapshotFlow { pagerState.isScrollInProgress }.drop(1).filter { !it }.collect {
            val target = landing.value
            landing.value = null
            onSettled(PagerEpoch.monthFor(pagerState.settledPage), target)
        }
    }
    ApplyPagerJump(
        pagerState = pagerState,
        jump = jump,
        pageFor = PagerEpoch::pageForMonth,
        landing = landing,
        onSamePage = callbacks.onSelect,
        onPageSettled = { page, target -> onSettled(PagerEpoch.monthFor(page), target) },
        onJumpConsumed = onJumpConsumed,
    )
    val weekStart = state.weekStartDay()
    HorizontalPager(state = pagerState, beyondViewportPageCount = 1, key = { it }, modifier = modifier) { page ->
        val month = YearMonth.from(PagerEpoch.monthFor(page))
        val weeks = remember(month, weekStart) { MonthGrid.cells(month, weekStart) }
        MonthView(
            month = month,
            weeks = weeks,
            today = today,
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
    today: LocalDate,
    selectedDate: LocalDate,
    items: List<EventSchedule.Scheduled>,
    zone: ZoneId,
    colorOf: (calendarId: String) -> String,
    calendarNameOf: (calendarId: String) -> String,
    callbacks: MonthCallbacks,
    modifier: Modifier = Modifier,
) {
    val weekStarts = weeks.map { it.first() }
    val grid = DateWindow(weekStarts.first(), weekStarts.last().plusDays(6))
    val entries = remember(items, grid, zone) { CalendarProjection.dayEntries(items, grid, zone) }
    val blocksByWeek = remember(entries, weekStarts, zone) { weekStarts.map { CalendarProjection.weekBlocks(entries, it, zone) } }
    BoxWithConstraints(modifier) {
        val density = LocalDensity.current
        val measurer = rememberTextMeasurer()
        val gutterPx = with(density) { GUTTER.toPx() }
        val bandPx = with(density) { BAND_HEIGHT.toPx() }
        val padHPx = with(density) { CHIP_PAD_H.toPx() }
        val padVPx = with(density) { CHIP_PAD_V.toPx() }
        val gapPx = with(density) { CHIP_GAP.toPx() }
        val overflowPx = with(density) { OVERFLOW_HEIGHT.toPx() }
        val headerPx = with(density) { HEADER_HEIGHT.toPx() }
        val clearancePx = with(density) { FAB_CLEARANCE.toPx() }
        val colWidth = (constraints.maxWidth - gutterPx) / 7f
        // 严格一屏：网格恰好用完「可用高度 − 星期表头 − 悬浮按钮留白」，不滚动。周行保底高度不超过等分高度。
        val available = (constraints.maxHeight - headerPx - clearancePx).coerceAtLeast(0f)
        val floor = min(with(density) { ROW_FLOOR.toPx() }, available / weeks.size)
        val wide = colWidth >= with(density) { WIDE_COLUMN.toPx() }
        val plan = remember(blocksByWeek, colWidth, density, zone, available, wide) {
            planMonthRows(blocksByWeek, zone, measurer, colWidth, padHPx, padVPx, bandPx, gapPx, overflowPx, available, floor, wide)
        }
        Column(Modifier.fillMaxSize()) {
            WeekdayHeader(weekStarts.first().dayOfWeek)
            plan.forEachIndexed { index, row ->
                MonthWeekRow(
                    weekStart = weekStarts[index],
                    plan = row,
                    rowHeight = with(density) { row.height.toDp() },
                    singleLine = row.singleLine,
                    wide = wide,
                    today = today,
                    selectedDate = selectedDate,
                    showLunar = showLunar,
                    zone = zone,
                    colorOf = colorOf,
                    calendarNameOf = calendarNameOf,
                    callbacks = callbacks,
                )
            }
            HorizontalDivider(thickness = 0.5.dp, color = CalWidgetColors.gridLine)
            // 悬浮按钮留白：各行高度按像素分配后在此吸收取整误差。
            Spacer(Modifier.weight(1f))
        }
    }
}

/**
 * 各周行的排布：先按两行色块预测量每行的需求高度并分配行高（见 [allocateRowHeights]）。默认用两行色块（时间 + 标题），放不下的日程
 * 折算成「+N」；只有两行色块连一个都放不下时，这一行才改用一行色块（[singleLine] 文案，见 [weekBlockText]）再排一次。
 */
private fun planMonthRows(
    blocksByWeek: List<List<WeekBlock>>,
    zone: ZoneId,
    measurer: androidx.compose.ui.text.TextMeasurer,
    colWidth: Float,
    padHPx: Float,
    padVPx: Float,
    bandPx: Float,
    gapPx: Float,
    overflowPx: Float,
    available: Float,
    floor: Float,
    wide: Boolean,
): List<MonthRowPlan> {
    fun heights(lines: Int, singleLine: Boolean): List<List<Float>> = blocksByWeek.map { blocks ->
        blocks.map { block ->
            // 预测量的宽度比实际窄 1px：得到的高度只会偏大，不会出现放不下的行。
            val textWidth = (block.span * colWidth - 2 * padHPx).roundToInt().minus(1).coerceAtLeast(1)
            measurer.measure(
                AnnotatedString(weekBlockText(block, zone, singleLine = singleLine)),
                MonthChipStyle,
                overflow = TextOverflow.Ellipsis,
                maxLines = lines,
                constraints = Constraints(maxWidth = textWidth),
            ).size.height + 2 * padVPx
        }
    }
    val twoLines = heights(CHIP_MAX_LINES, singleLine = false)
    val oneLine = heights(1, singleLine = !wide)
    val unbounded = Float.MAX_VALUE / 8
    val needs = blocksByWeek.indices.map { i ->
        bandPx + fitWeekBlocks(blocksByWeek[i], twoLines[i], unbounded, gapPx, overflowPx).chipAreaHeight
    }
    val allocated = allocateRowHeights(needs, available, floor)
    return blocksByWeek.mapIndexed { i, blocks ->
        val chipArea = allocated[i] - bandPx
        val roomy = fitWeekBlocks(blocks, twoLines[i], chipArea, gapPx, overflowPx)
        if (roomy.placed.isNotEmpty() || blocks.isEmpty()) {
            MonthRowPlan(blocks, roomy, allocated[i], singleLine = false)
        } else {
            MonthRowPlan(blocks, fitWeekBlocks(blocks, oneLine[i], chipArea, gapPx, overflowPx), allocated[i], singleLine = true)
        }
    }
}

@Composable
private fun WeekdayHeader(weekStart: DayOfWeek) {
    Row(Modifier.fillMaxWidth().height(HEADER_HEIGHT)) {
        Spacer(Modifier.width(GUTTER))
        MonthGrid.fullWeekdayHeaders(weekStart).forEachIndexed { index, name ->
            Text(
                name,
                style = MaterialTheme.typography.labelMedium,
                color = if (weekStart.plus(index.toLong()).value >= 6) CalWidgetColors.weekendTint else MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
                maxLines = 1,
                modifier = Modifier.weight(1f).wrapContentHeight(Alignment.CenterVertically),
            )
        }
    }
}

/** 一周一行：周数槽 + 七个日期格。色块按列紧贴堆叠，跨日色块横跨多列；纵线画在色块下方，跨列处没有断线。 */
@Composable
private fun MonthWeekRow(
    weekStart: LocalDate,
    plan: MonthRowPlan,
    rowHeight: Dp,
    singleLine: Boolean,
    wide: Boolean,
    today: LocalDate,
    selectedDate: LocalDate,
    showLunar: Boolean,
    zone: ZoneId,
    colorOf: (calendarId: String) -> String,
    calendarNameOf: (calendarId: String) -> String,
    callbacks: MonthCallbacks,
) {
    val density = LocalDensity.current
    val dates = remember(weekStart) { weekDates(weekStart) }
    val gutterPx = with(density) { GUTTER.toPx() }
    val bandPx = with(density) { BAND_HEIGHT.toPx() }
    val padHPx = with(density) { CHIP_PAD_H.toPx() }
    val overflowPx = with(density) { OVERFLOW_HEIGHT.toPx() }
    val gridLine = CalWidgetColors.gridLine
    val rowMonth = remember(weekStart) { YearMonth.from(rowThursday(weekStart)) }
    val weekNumber = remember(weekStart) { EventText.isoWeekOfYear(rowThursday(weekStart)).toString() }
    Layout(
        content = {
            // 日期格点击区（最底层）：点空白处 = 选中该日并新建日程。色块在上层自行消费点击。
            dates.forEach { date ->
                Box(
                    Modifier
                        .testTag("日期格-$date")
                        .selectable(selected = date == selectedDate, role = Role.Button) {
                            callbacks.onSelect(date)
                            callbacks.onCreateAt(date)
                        }
                        .semantics { contentDescription = "${EventText.monthDay(date)} ${EventText.weekday(date)}" },
                )
            }
            Box(Modifier.clearAndSetSemantics { }) { Text(weekNumber, style = WeekNumberStyle, color = MaterialTheme.colorScheme.onSurfaceVariant) }
            dates.forEach { date ->
                DayBand(
                    date = date,
                    isToday = date == today,
                    isSelected = date == selectedDate,
                    inMonth = YearMonth.from(date) == rowMonth,
                    lunar = if (showLunar) Lunar.label(date, zone) else null,
                )
            }
            plan.fit.placed.forEach { placed ->
                val block = placed.block
                CompactEventBlock(
                    text = weekBlockText(block, zone, singleLine = singleLine && !wide),
                    color = CalendarColors.parse(colorOf(block.item.event.calendarId)),
                    singleLine = false,
                    maxLines = if (singleLine) 1 else CHIP_MAX_LINES,
                    onClick = { callbacks.onOpenDetail(block.item.event.id, block.item.occurrence.start.toEpochMilli()) },
                    description = chipDescription(block.entry, zone, calendarNameOf(block.item.event.calendarId)),
                )
            }
            plan.fit.hiddenByColumn.forEachIndexed { col, hidden ->
                if (hidden > 0) {
                    OverflowBlock(
                        count = hidden,
                        singleLine = false,
                        onClick = { callbacks.onOverflow(dates[col]) },
                        modifier = Modifier.testTag("月溢出-${dates[col]}"),
                    )
                }
            }
        },
        modifier = Modifier
            .fillMaxWidth()
            .height(rowHeight)
            .clipToBounds()
            .drawBehind {
                val line = 0.5.dp.toPx()
                val colWidth = (size.width - gutterPx) / 7f
                drawLine(gridLine, Offset(0f, line / 2), Offset(size.width, line / 2), line)
                for (col in 0..7) {
                    val x = gutterPx + col * colWidth
                    drawLine(gridLine.copy(alpha = 0.6f), Offset(x, 0f), Offset(x, size.height), line)
                }
            },
    ) { measurables, constraints ->
        val width = constraints.maxWidth
        val height = constraints.maxHeight
        val colWidth = (width - gutterPx) / 7f
        fun edge(col: Int) = (gutterPx + col * colWidth).roundToInt()
        val placements = ArrayList<Pair<Placeable, Offset>>(measurables.size)
        var index = 0
        fun place(measurable: Measurable, x: Int, y: Int, w: Int, h: Int) {
            placements += measurable.measure(Constraints.fixed(w, h)) to Offset(x.toFloat(), y.toFloat())
            index++
        }
        for (col in 0 until 7) place(measurables[index], edge(col), 0, edge(col + 1) - edge(col), height)
        place(measurables[index], 0, 0, gutterPx.roundToInt(), height)
        for (col in 0 until 7) place(measurables[index], edge(col), 0, edge(col + 1) - edge(col), bandPx.roundToInt())
        for (placed in plan.fit.placed) {
            val block = placed.block
            val left = (gutterPx + block.firstCol * colWidth + padHPx).roundToInt()
            val right = (gutterPx + block.endColExclusive * colWidth - padHPx).roundToInt()
            place(measurables[index], left, (bandPx + placed.top).roundToInt(), right - left, placed.height.roundToInt())
        }
        plan.fit.hiddenByColumn.forEachIndexed { col, hidden ->
            val top = plan.fit.overflowTops[col]
            if (hidden > 0 && top != null) {
                val left = (gutterPx + col * colWidth + padHPx).roundToInt()
                val right = (gutterPx + (col + 1) * colWidth - padHPx).roundToInt()
                place(measurables[index], left, (bandPx + top).roundToInt(), right - left, overflowPx.roundToInt())
            }
        }
        check(index == measurables.size) { "周行子项数量不符: $index / ${measurables.size}" }
        layout(width, height) {
            placements.forEach { (placeable, at) -> placeable.placeRelative(at.x.roundToInt(), at.y.roundToInt()) }
        }
    }
}

/** 日期带：日号（今天红字加粗，选中加下划线）+ 内联农历。语义由外层日期格提供，这里的文字对读屏隐藏。 */
@Composable
private fun DayBand(date: LocalDate, isToday: Boolean, isSelected: Boolean, inMonth: Boolean, lunar: String?) {
    val scheme = MaterialTheme.colorScheme
    val numberColor = when {
        isToday -> CalWidgetColors.weekendTint
        inMonth -> scheme.onSurface
        else -> scheme.onSurface.copy(alpha = 0.38f)
    }
    Row(
        Modifier.clearAndSetSemantics { }.padding(horizontal = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Box {
            Text(
                date.dayOfMonth.toString(),
                style = DayNumberStyle,
                fontWeight = if (isToday || isSelected) FontWeight.Bold else FontWeight.Normal,
                color = numberColor,
                maxLines = 1,
            )
            if (isSelected) {
                Box(
                    Modifier
                        .align(Alignment.BottomStart)
                        .offset(y = 1.dp)
                        .width(14.dp)
                        .height(2.dp)
                        .background(scheme.primary, RoundedCornerShape(1.dp)),
                )
            }
        }
        if (lunar != null) {
            Text(
                lunar,
                style = LunarStyle,
                color = if (inMonth) scheme.onSurfaceVariant else scheme.onSurfaceVariant.copy(alpha = 0.5f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false),
            )
        }
    }
}

/** 行内周四的日期：ISO 周数与行的归属月份都取它（周日起始的行里周四在下标 4，周一起始在下标 3）。 */
internal fun rowThursday(weekStart: LocalDate): LocalDate =
    weekStart.plusDays((DayOfWeek.THURSDAY.value - weekStart.dayOfWeek.value + 7) % 7L)
