package cn.vectory.calwidget.ui.calendar

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import cn.vectory.calwidget.core.domain.CalendarProjection
import cn.vectory.calwidget.core.domain.DayEntry
import cn.vectory.calwidget.core.domain.WeekBlock
import cn.vectory.calwidget.core.ical.EventSchedule
import cn.vectory.calwidget.ui.common.EventText
import java.time.ZoneId

/** 色块上的深色文字（日历色很浅时替代白字）。 */
private val INK = Color(0xFF14171C)

/** 月视图色块文字：11sp / 14sp，最多两行；与预测量共用同一个样式对象，保证行高与实际渲染一致。 */
internal val MonthChipStyle = TextStyle(fontSize = 11.sp, lineHeight = 14.sp, fontWeight = FontWeight.Medium, fontFeatureSettings = "tnum")

/** 周视图色块文字：12sp / 16sp，单行。 */
internal val WeekChipStyle = TextStyle(fontSize = 12.sp, lineHeight = 16.sp, fontWeight = FontWeight.Medium, fontFeatureSettings = "tnum")

/**
 * 色块文字色：白色在彩色底上是用户熟悉的观感，只要白字对比度达到 3.0（WCAG 大字号下限）就用白字；
 * 更浅的底色（黄、近白）才换成深墨字。
 */
internal fun contrastingTextColor(background: Color): Color {
    val l = background.luminance()
    val white = 1.05f / (l + 0.05f)
    if (white >= 3f) return Color.White
    val ink = (l + 0.05f) / (INK.luminance() + 0.05f)
    return if (ink > white) INK else Color.White
}

/** 日历色（可能带透明度）合成到页面底色上，得到色块的实心底色。 */
internal fun solidBlockColor(color: Color, surface: Color): Color = color.compositeOver(surface)

/**
 * 色块文案：全天只显示标题；定时事件以真实起点开始的那一段带 `HH:mm`，延续段以「续 ·」开头。
 * [continued] 表示这一段不是实例的真实起点。
 */
internal fun blockText(item: EventSchedule.Scheduled, continued: Boolean, zone: ZoneId): String {
    val title = item.event.summary.ifBlank { "(无标题)" }
    return when {
        item.occurrence.allDay -> title
        continued -> "续 · $title"
        else -> "${EventText.time(item.occurrence.start, zone)} $title"
    }
}

/**
 * 周 / 月行色块文案。[singleLine] 为月视图的紧凑一行模式：窄列放不下「时间 + 标题」时，定时事件只显示时间、全天只显示标题
 * （延续段仍标「续」），不再带一个只剩省略号的标题。
 */
internal fun weekBlockText(block: WeekBlock, zone: ZoneId, singleLine: Boolean = false): String {
    val item = block.item
    if (!singleLine) return blockText(item, block.continuesBefore, zone)
    val title = item.event.summary.ifBlank { "(无标题)" }
    return when {
        item.occurrence.allDay -> title
        block.continuesBefore -> "续"
        else -> EventText.time(item.occurrence.start, zone)
    }
}

/** 周视图按日列出的条目：定时事件在首个覆盖日之后的每一天都标「续」。 */
internal fun entryText(entry: DayEntry, zone: ZoneId): String {
    val days = CalendarProjection.coveredDays(entry.item.occurrence, zone)
    return blockText(entry.item, continued = !entry.item.occurrence.allDay && entry.day != days.start, zone = zone)
}

/** 色块的无障碍描述：日期、时间、标题、日历名。 */
internal fun chipDescription(entry: DayEntry, zone: ZoneId, calendarName: String): String {
    val o = entry.item.occurrence
    val title = entry.item.event.summary.ifBlank { "(无标题)" }
    val continued = !o.allDay && entry.day != CalendarProjection.coveredDays(o, zone).start
    val time = when {
        o.allDay -> if (o.allDayDayCount > 1) "全天，${EventText.monthDay(o.allDayStart!!)}至${EventText.monthDay(o.allDayEndExcl!!.minusDays(1))}" else "全天"
        else -> EventText.shortRange(o, entry.day, zone)
    }
    return listOfNotNull(
        "${EventText.monthDay(entry.day)} ${EventText.weekday(entry.day)}",
        time,
        if (continued) "$title（续）" else title,
        calendarName.takeIf { it.isNotBlank() },
    ).joinToString("，")
}

/**
 * 实心日程色块（月、周视图）：日历色实心底 + 按对比度选出的文字色。
 * 尺寸由父布局给定；[singleLine] 为周视图的单行样式，否则为月视图的多行样式。
 */
@Composable
internal fun CompactEventBlock(
    text: String,
    color: Color,
    singleLine: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    description: String = text,
    /** 多行样式下的最大行数（月视图按行的宽松程度取 2 或 1）。 */
    maxLines: Int = 3,
) {
    val background = solidBlockColor(color, MaterialTheme.colorScheme.background)
    Box(
        modifier
            .clip(RoundedCornerShape(5.dp))
            .background(background)
            .clickable(onClick = onClick)
            .semantics { contentDescription = description }
            .padding(horizontal = 3.dp, vertical = 2.dp),
        contentAlignment = Alignment.CenterStart,
    ) {
        Text(
            text,
            style = if (singleLine) WeekChipStyle else MonthChipStyle,
            color = contrastingTextColor(background),
            maxLines = if (singleLine) 1 else maxLines,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/** 「+N」：该日期还有 [count] 项日程因空间不足未显示，点击查看列表。 */
@Composable
internal fun OverflowBlock(count: Int, singleLine: Boolean, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val scheme = MaterialTheme.colorScheme
    Box(
        modifier
            .clip(RoundedCornerShape(5.dp))
            .background(scheme.surfaceContainerHigh)
            .clickable(onClick = onClick)
            .semantics { contentDescription = "还有 $count 项日程未显示，点击查看列表" }
            .padding(horizontal = 3.dp),
        contentAlignment = Alignment.CenterStart,
    ) {
        Text(
            "+$count",
            style = if (singleLine) WeekChipStyle else MonthChipStyle.copy(fontSize = 10.sp, lineHeight = 12.sp),
            color = scheme.onSurface,
            maxLines = 1,
        )
    }
}
