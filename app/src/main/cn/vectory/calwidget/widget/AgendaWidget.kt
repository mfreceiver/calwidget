package cn.vectory.calwidget.widget

import android.content.Context
import android.content.Intent
import androidx.compose.runtime.Composable
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.glance.ColorFilter
import androidx.glance.GlanceId
import androidx.glance.GlanceModifier
import androidx.glance.GlanceTheme
import androidx.glance.LocalSize
import androidx.glance.action.Action
import androidx.glance.action.clickable
import androidx.glance.action.startActivity
import androidx.glance.appwidget.GlanceAppWidget
import androidx.glance.appwidget.SizeMode
import androidx.glance.appwidget.appWidgetBackground
import androidx.glance.appwidget.cornerRadius
import androidx.glance.background
import androidx.glance.color.ColorProvider
import androidx.glance.layout.Alignment
import androidx.glance.layout.Box
import androidx.glance.layout.Column
import androidx.glance.layout.ColumnScope
import androidx.glance.layout.Row
import androidx.glance.layout.RowScope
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
import androidx.glance.unit.Color

/**
 * 桌面挂件（Glance 1.1.1）：`SizeMode.Responsive` + `LocalSize` 决定固定条数（2×2：3–4，2×3：6–7）。
 * 内容 = 表头（日期标签 + 「+」 + 冲突红点）+ 行（色点 + 开始时间 + 单行标题）+ 「+K」。
 * 行点击 → WidgetEventDetailActivity；「+」 → WidgetQuickCreateActivity；表头/空白 → MainActivity。
 */
class AgendaWidget private constructor(private val variant: Variant) : GlanceAppWidget() {

    enum class Variant { SMALL, LARGE }

    override val sizeMode: SizeMode = SizeMode.Responsive

    override suspend fun provideGlance(context: Context, id: GlanceId) {
        val agenda = WidgetAgendaLoader.load(context.applicationContext)
        provideContent { GlanceTheme { AgendaContent(agenda) } }
    }

    companion object {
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

private val ROW_HEIGHT = 26.dp
private val DOT = 8.dp
private val DOT_RADIUS = 4.dp

@Composable
private fun AgendaContent(loaded: WidgetAgendaLoader.Loaded) {
    val colors = GlanceTheme.colors
    val agenda = loaded.agenda
    val maxItems = maxItemsFor(LocalSize.current.height)
    val rows = agenda.rows.take(maxItems)
    val overflow = (agenda.totalCount - rows.size).coerceAtLeast(0)
    val openMain = action(loaded.openMainIntent)
    Column(
        GlanceModifier.fillMaxSize()
            .appWidgetBackground()
            .cornerRadius()
            .background(colors.widgetBackground)
            .padding(10.dp),
    ) {
        // 表头：日期标签 | 冲突红点 | 「+」
        Row(GlanceModifier.fillMaxWidth().height(26.dp).clickable(openMain), verticalAlignment = Alignment.CenterVertically) {
            Text(
                agenda.dateLabel,
                modifier = GlanceModifier.defaultWeight(),
                style = TextStyle(color = colors.onSurface, fontWeight = FontWeight.Medium, fontSize = 14.sp),
                maxLines = 1,
            )
            if (loaded.hasConflicts) {
                Box(GlanceModifier.size(DOT).background(CONFLICT_RED).cornerRadius(DOT_RADIUS)) {}
                Spacer(GlanceModifier.width(8.dp))
            }
            Box(
                GlanceModifier.size(26.dp).background(colors.secondaryContainer).cornerRadius(13.dp)
                    .clickable(action(loaded.quickCreateIntent)),
                contentAlignment = Alignment.Center,
            ) {
                Text("+", style = TextStyle(color = colors.onSecondaryContainer, fontWeight = FontWeight.Bold, fontSize = 16.sp))
            }
        }
        Spacer(GlanceModifier.height(6.dp))
        when {
            loaded.noAccount -> EmptyBody(WidgetAgendaLoader.NO_ACCOUNT_TEXT, openMain)
            agenda.isEmpty -> EmptyBody(WidgetAgendaLoader.EMPTY_TEXT, action(loaded.createTodayIntent()))
            else -> {
                rows.forEach { row ->
                    Row(
                        GlanceModifier.fillMaxWidth().height(ROW_HEIGHT)
                            .clickable(action(loaded.detailIntent(row.eventId, row.occurrenceStart))),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Box(GlanceModifier.size(DOT).background(colorOf(row.color)).cornerRadius(DOT_RADIUS)) {}
                        Spacer(GlanceModifier.width(6.dp))
                        Text(
                            row.timeLabel,
                            modifier = GlanceModifier.width(62.dp),
                            style = TextStyle(color = if (row.ongoing) colors.primary else colors.onSurfaceVariant, fontSize = 12.sp),
                            maxLines = 1,
                        )
                        Spacer(GlanceModifier.width(4.dp))
                        Text(
                            row.title.ifBlank { "(无标题)" },
                            modifier = GlanceModifier.defaultWeight(),
                            style = TextStyle(
                                color = colors.onSurface,
                                fontSize = 13.sp,
                                fontWeight = if (row.ongoing) FontWeight.Bold else FontWeight.Normal,
                            ),
                            maxLines = 1,
                        )
                    }
                }
                if (overflow > 0) {
                    Spacer(GlanceModifier.height(4.dp))
                    Text("+$overflow", modifier = GlanceModifier.padding(start = 14.dp), style = TextStyle(color = colors.onSurfaceVariant, fontSize = 12.sp))
                }
            }
        }
    }
}

private val CONFLICT_RED = ColorProvider(Color(0xFFD32F2F))

@Composable
private fun ColumnScope.EmptyBody(text: String, onClick: Action) {
    Column(
        GlanceModifier.fillMaxWidth().defaultWeight().clickable(onClick),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(text, style = TextStyle(color = GlanceTheme.colors.onSurfaceVariant, fontSize = 13.sp))
    }
}

private fun action(intent: Intent): Action = startActivity(intent.apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) })

private fun colorOf(hex: String): ColorProvider = ColorProvider(Color(android.graphics.Color.parseColor(hex)))

private fun RowScope.defaultWeight(): GlanceModifier = GlanceModifier.defaultWeight()
