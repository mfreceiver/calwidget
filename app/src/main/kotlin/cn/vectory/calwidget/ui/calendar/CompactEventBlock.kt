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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import cn.vectory.calwidget.core.domain.DayEntryV2
import cn.vectory.calwidget.core.domain.WeekBlockV2
import cn.vectory.calwidget.core.series.DateRange
import cn.vectory.calwidget.core.series.InstantRange
import cn.vectory.calwidget.ui.common.EventText
import cn.vectory.calwidget.ui.theme.CalTypography
import java.time.ZoneId

/** 色块上的深色文字（日历色很浅时替代白字）。 */
private val INK = Color(0xFF14171C)

/** 周 / 月视图色块的统一高度：单行、紧贴文字，月视图的窄列与周视图的通栏色块同高。 */
internal val CalendarChipHeight = 20.dp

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

internal fun monthChipText(block: WeekBlockV2): String {
    val title = block.entry.occurrence.effective.summary.ifBlank { "(无标题)" }
    return if (block.continuesBefore) "续·$title" else title
}

internal fun entryText(entry: DayEntryV2, zone: ZoneId): String {
    val title = entry.occurrence.effective.summary.ifBlank { "(无标题)" }
    val timed = entry.occurrence.span as? InstantRange ?: return title
    return if (entry.day == timed.start.atZone(zone).toLocalDate()) {
        "${EventText.time(timed.start, zone)} $title"
    } else {
        "续 · $title"
    }
}

internal fun chipDescription(entry: DayEntryV2, zone: ZoneId, calendarName: String): String {
    val span = entry.occurrence.span
    val title = entry.occurrence.effective.summary.ifBlank { "(无标题)" }
    val continued = span is InstantRange && entry.day != span.start.atZone(zone).toLocalDate()
    val time = if (span is DateRange) {
        val last = span.endExcl.minusDays(1)
        if (last == span.start) "全天" else "全天，${EventText.monthDay(span.start)}至${EventText.monthDay(last)}"
    } else {
        EventText.shortRange(span, entry.day, zone)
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
    style: TextStyle,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    description: String = text,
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
            style = style,
            color = contrastingTextColor(background),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/** 「+N」：该日期还有 [count] 项日程因空间不足未显示，点击查看列表。 */
@Composable
internal fun OverflowBlock(count: Int, style: TextStyle, onClick: () -> Unit, modifier: Modifier = Modifier) {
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
            style = CalTypography.chipOverflow,
            color = scheme.onSurface,
            maxLines = 1,
        )
    }
}
