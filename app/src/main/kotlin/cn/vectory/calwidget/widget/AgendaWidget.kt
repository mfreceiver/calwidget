package cn.vectory.calwidget.widget

import android.content.Intent
import androidx.compose.runtime.Composable
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.core.graphics.toColorInt
import androidx.compose.ui.unit.sp
import androidx.glance.GlanceId
import androidx.glance.GlanceModifier
import androidx.glance.GlanceTheme
import androidx.glance.LocalSize
import androidx.glance.action.clickable
import androidx.glance.appwidget.GlanceAppWidget
import androidx.glance.appwidget.SizeMode
import androidx.glance.appwidget.action.actionStartActivity
import androidx.glance.appwidget.appWidgetBackground
import androidx.glance.appwidget.cornerRadius
import androidx.glance.appwidget.provideContent
import androidx.glance.background
import androidx.glance.unit.ColorProvider
import androidx.glance.color.ColorProvider as DayNight
import androidx.glance.layout.Alignment
import androidx.glance.layout.Box
import androidx.glance.layout.Column
import androidx.glance.layout.Row
import androidx.glance.layout.Spacer
import androidx.glance.layout.fillMaxSize
import androidx.glance.layout.fillMaxWidth
import androidx.glance.layout.height
import androidx.glance.layout.padding
import androidx.glance.layout.size
import androidx.glance.layout.width
import androidx.glance.text.FontWeight
import androidx.glance.text.Text
import androidx.glance.text.TextStyle
import androidx.compose.ui.graphics.Color
import android.content.Context

/**
 * 桌面挂件（REQUIREMENTS §5，DESIGN §8）：Glance 1.1.1，`SizeMode.Responsive` + `LocalSize` 决定固定条数
 * （2×2：3–4，2×3：6–7）。窗口 [今天, 今天+6]，隐藏已结束（进行中强调）。
 * 内容 = 表头（日期标签 + 「+」 + 冲突红点）+ 行（色点 + 开始时间 + 单行标题）+ 「+K」。
 * 行点击 → WidgetEventDetailActivity；「+」 → WidgetQuickCreateActivity；表头/空白 → MainActivity。
 */
class AgendaWidget private constructor(private val variant: Variant) : GlanceAppWidget() {

    enum class Variant { SMALL, LARGE }

    /** 候选尺寸：覆盖 2×2 / 2×3 的常见格子与拉伸尺寸，LocalSize 取最接近的一档决定条数。 */
    override val sizeMode: SizeMode = SizeMode.Responsive(
        setOf(
            DpSize(110.dp, 110.dp), DpSize(140.dp, 140.dp), DpSize(180.dp, 150.dp),
            DpSize(110.dp, 180.dp), DpSize(180.dp, 180.dp), DpSize(250.dp, 180.dp), DpSize(300.dp, 250.dp),
        ),
    )

    override suspend fun provideGlance(context: Context, id: GlanceId) {
        val loaded = WidgetAgendaLoader.load(context.applicationContext)
        provideContent { GlanceTheme { AgendaContent(loaded, variant) } }
    }

    companion object {
        /** 设计上限：任何尺寸最多展示 7 行（2×3 拉满）。 */
        const val MAX_ITEMS = 7
        val SMALL: AgendaWidget = AgendaWidget(Variant.SMALL)
        val LARGE: AgendaWidget = AgendaWidget(Variant.LARGE)
    }
}

/** 按挂件高度决定固定条数：2×2 → 3–4，2×3 → 6–7。 */
internal fun maxItemsFor(height: Dp): Int = when {
    height <= 140.dp -> 3
    height <= 180.dp -> 4
    height <= 220.dp -> 6
    else -> 7
}

private val CONFLICT_RED = DayNight(day = Color(0xFFD93025), night = Color(0xFFFF6B60))

private fun fs(base: Float): TextUnit = base.sp

private fun colorOf(hex: String): ColorProvider {
    val parsed = runCatching { hex.toColorInt() }.getOrDefault(0xFF2F6BFF.toInt())
    return DayNight(day = Color(parsed), night = Color(parsed))
}

private fun action(intent: Intent): androidx.glance.action.Action =
    actionStartActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP))

@Composable
private fun AgendaContent(loaded: WidgetAgendaLoader.Loaded, variant: AgendaWidget.Variant) {
    val colors = GlanceTheme.colors
    val maxItems = maxItemsFor(LocalSize.current.height)
    val rows = loaded.agenda.rows.take(maxItems)
    val overflow = (loaded.totalCount - rows.size).coerceAtLeast(0)
    val openMain = action(Intent(loaded.openMainIntent))
    Column(
        GlanceModifier.fillMaxSize()
            .appWidgetBackground()
            .cornerRadius(android.R.dimen.system_app_widget_background_radius)
            .background(colors.widgetBackground)
            .padding(10.dp),
    ) {
        // 表头：日期标签 | 冲突红点 | 「+」
        Row(
            GlanceModifier.fillMaxWidth().height(26.dp).clickable(openMain),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                loaded.agenda.dateLabel,
                modifier = GlanceModifier.defaultWeight(),
                style = TextStyle(color = colors.onSurface, fontWeight = FontWeight.Medium, fontSize = fs(14f)),
                maxLines = 1,
            )
            if (loaded.hasConflicts) {
                Box(GlanceModifier.size(8.dp).background(CONFLICT_RED).cornerRadius(4.dp)) {}
                Spacer(GlanceModifier.width(8.dp))
            }
            Box(
                GlanceModifier.size(26.dp).background(colors.secondaryContainer).cornerRadius(13.dp)
                    .clickable(action(Intent(loaded.quickCreateIntent))),
                contentAlignment = Alignment.Center,
            ) {
                Text("+", style = TextStyle(color = colors.onSecondaryContainer, fontWeight = FontWeight.Bold, fontSize = fs(16f)))
            }
        }
        Spacer(GlanceModifier.height(6.dp))
        when {
            loaded.noAccount -> Centered(loaded.openMainIntent, WidgetAgendaLoader.NO_ACCOUNT_TEXT, colors.onSurfaceVariant)
            loaded.agenda.rows.isEmpty() -> Centered(loaded.createTodayIntent, WidgetAgendaLoader.EMPTY_TEXT, colors.onSurfaceVariant)
            else -> Column(GlanceModifier.fillMaxWidth().defaultWeight()) {
                rows.forEach { row ->
                    Row(
                        GlanceModifier.fillMaxWidth().height(26.dp)
                            .clickable(action(loaded.detailIntent(row.eventId, row.occurrenceStart))),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Box(GlanceModifier.size(8.dp).background(colorOf(row.color)).cornerRadius(4.dp)) {}
                        Spacer(GlanceModifier.width(6.dp))
                        Text(
                            row.timeLabel,
                            modifier = GlanceModifier.width(62.dp),
                            style = TextStyle(color = if (row.ongoing) colors.primary else colors.onSurfaceVariant, fontSize = fs(12f)),
                            maxLines = 1,
                        )
                        Spacer(GlanceModifier.width(4.dp))
                        Text(
                            row.title.ifBlank { "(无标题)" },
                            modifier = GlanceModifier.defaultWeight(),
                            style = TextStyle(
                                color = colors.onSurface,
                                fontSize = fs(13f),
                                fontWeight = if (row.ongoing) FontWeight.Bold else FontWeight.Normal,
                            ),
                            maxLines = 1,
                        )
                    }
                }
                if (overflow > 0) {
                    Spacer(GlanceModifier.height(4.dp))
                    Text("+$overflow", modifier = GlanceModifier.padding(start = 14.dp), style = TextStyle(color = colors.onSurfaceVariant, fontSize = fs(12f)))
                }
                if (variant == AgendaWidget.Variant.LARGE) Spacer(GlanceModifier.defaultWeight())
            }
        }
    }
}

@Composable
private fun Centered(intent: Intent, text: String, color: ColorProvider) {
    Column(
        GlanceModifier.fillMaxSize().clickable(action(Intent(intent))),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(text, style = TextStyle(color = color, fontSize = fs(13f)))
    }
}
