package cn.vectory.calwidget.widget

import android.content.Context
import android.content.Intent
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.graphics.toColorInt
import androidx.glance.GlanceId
import androidx.glance.GlanceModifier
import androidx.glance.LocalSize
import androidx.glance.action.clickable
import androidx.glance.appwidget.GlanceAppWidget
import androidx.glance.appwidget.SizeMode
import androidx.glance.appwidget.action.actionStartActivity
import androidx.glance.appwidget.appWidgetBackground
import androidx.glance.appwidget.cornerRadius
import androidx.glance.appwidget.provideContent
import androidx.glance.background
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
import androidx.glance.unit.ColorProvider

/**
 * 桌面挂件（REQUIREMENTS §5，DESIGN §8）：Glance 1.1.1，`SizeMode.Responsive` + `LocalSize` 决定固定条数
 * （2×2 / 4×2 默认 3–4 条，纵向拉伸可扩展至 6–7 条）。窗口 [今天, 今天+6]，隐藏已结束（进行中强调）。
 * 统一纯净白色浅色卡片 / 深灰蓝深色卡片，无壁纸取色染色；
 * 内容 = 表头（日期标签 + 「+」 + 冲突红点）+ 行（色点 + 单行标题 + 右对齐日期/偏移与紧凑时间）+ 「+K」。
 * 4×2 宽卡显示完整日期标签（「今天」「明天」及后续 `M月d日`）；2×2 保留紧凑 `+N` 角标。
 * 行点击 → WidgetEventDetailActivity；「+」 → WidgetQuickCreateActivity；表头/空白 → MainActivity。
 */
class AgendaWidget private constructor(private val variant: Variant) : GlanceAppWidget() {

    enum class Variant { SMALL, WIDE }

    /** 候选尺寸：覆盖 2×2 与 4×2 的默认格子及纵向拉伸尺寸，LocalSize 取最接近的一档决定条数。 */
    override val sizeMode: SizeMode = SizeMode.Responsive(
        setOf(
            DpSize(110.dp, 110.dp), DpSize(140.dp, 140.dp), DpSize(180.dp, 150.dp),
            DpSize(110.dp, 180.dp), DpSize(180.dp, 180.dp),
            DpSize(250.dp, 110.dp), DpSize(300.dp, 140.dp), DpSize(320.dp, 180.dp),
            DpSize(250.dp, 180.dp), DpSize(300.dp, 250.dp),
        ),
    )

    override suspend fun provideGlance(context: Context, id: GlanceId) {
        val loaded = WidgetAgendaLoader.load(context.applicationContext)
        provideContent { AgendaContent(loaded, variant) }
    }

    companion object {
        /** 设计上限：任意尺寸最多展示 7 行（纵向拉满）。 */
        const val MAX_ITEMS = 7
        val SMALL: AgendaWidget = AgendaWidget(Variant.SMALL)
        val WIDE: AgendaWidget = AgendaWidget(Variant.WIDE)
    }
}

/** 按挂件高度决定固定条数：2×2 / 4×2 默认 3–4 条，纵向拉伸可扩展至 6–7 条。 */
internal fun maxItemsFor(height: Dp): Int = when {
    height <= 140.dp -> 3
    height <= 180.dp -> 4
    height <= 220.dp -> 6
    else -> 7
}

private val WIDGET_BG = DayNight(day = Color(0xFFFFFFFF), night = Color(0xFF151A24))
private val TEXT_PRIMARY = DayNight(day = Color(0xFF161B26), night = Color(0xFFE5EAF3))
private val TEXT_SECONDARY = DayNight(day = Color(0xFF5B6475), night = Color(0xFFAAB4C8))
private val ACCENT_PRIMARY = DayNight(day = Color(0xFF2F6BFF), night = Color(0xFFA9C5FF))
private val ADD_BUTTON_BG = DayNight(day = Color(0xFFEEF3FC), night = Color(0xFF232C3D))
private val TODAY_BADGE_BG = DayNight(day = Color(0xFFEAF1FF), night = Color(0xFF1E3259))
private val BADGE_BG = DayNight(day = Color(0xFFF0F4FA), night = Color(0xFF252D3D))
private val BADGE_TEXT = DayNight(day = Color(0xFF4B5568), night = Color(0xFFC2CCE0))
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
    val size = LocalSize.current
    val maxItems = maxItemsFor(size.height)
    val horizontalPad = if (size.width >= 220.dp) 14.dp else 12.dp
    val rows = loaded.agenda.rows.take(maxItems)
    val overflow = (loaded.totalCount - rows.size).coerceAtLeast(0)
    val openMain = action(Intent(loaded.openMainIntent))
    val isWide = variant == AgendaWidget.Variant.WIDE
    Column(
        GlanceModifier.fillMaxSize()
            .appWidgetBackground()
            .cornerRadius(android.R.dimen.system_app_widget_background_radius)
            .background(WIDGET_BG)
            .padding(horizontal = horizontalPad, vertical = 10.dp),
    ) {
        // 表头：日期标签 | 冲突红点 | 「+」
        Row(
            GlanceModifier.fillMaxWidth().height(26.dp).clickable(openMain),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                loaded.agenda.dateLabel,
                modifier = GlanceModifier.defaultWeight(),
                style = TextStyle(color = TEXT_PRIMARY, fontWeight = FontWeight.Medium, fontSize = fs(14f)),
                maxLines = 1,
            )
            if (loaded.hasConflicts) {
                Box(GlanceModifier.size(8.dp).background(CONFLICT_RED).cornerRadius(4.dp)) {}
                Spacer(GlanceModifier.width(8.dp))
            }
            Box(
                GlanceModifier.size(26.dp).background(ADD_BUTTON_BG).cornerRadius(13.dp)
                    .clickable(action(Intent(loaded.quickCreateIntent))),
                contentAlignment = Alignment.Center,
            ) {
                Text("+", style = TextStyle(color = ACCENT_PRIMARY, fontWeight = FontWeight.Bold, fontSize = fs(16f)))
            }
        }
        Spacer(GlanceModifier.height(6.dp))
        when {
            loaded.noAccount -> Centered(loaded.openMainIntent, WidgetAgendaLoader.NO_ACCOUNT_TEXT, TEXT_SECONDARY)
            loaded.agenda.rows.isEmpty() -> Centered(loaded.createTodayIntent, WidgetAgendaLoader.EMPTY_TEXT, TEXT_SECONDARY)
            else -> Column(GlanceModifier.fillMaxWidth().defaultWeight()) {
                rows.forEach { row ->
                    Row(
                        GlanceModifier.fillMaxWidth().height(26.dp)
                            .clickable(action(loaded.detailIntent(row.eventId, row.occurrenceStart))),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Box(GlanceModifier.size(7.dp).background(colorOf(row.color)).cornerRadius(4.dp)) {}
                        Spacer(GlanceModifier.width(7.dp))
                        Text(
                            row.title.ifBlank { "(无标题)" },
                            modifier = GlanceModifier.defaultWeight(),
                            style = TextStyle(
                                color = TEXT_PRIMARY,
                                fontSize = fs(13f),
                                fontWeight = if (row.ongoing) FontWeight.Bold else FontWeight.Normal,
                            ),
                            maxLines = 1,
                        )
                        Spacer(GlanceModifier.width(6.dp))
                        if (isWide) {
                            val dateLabel = row.dateText.ifBlank {
                                if (row.dayOffsetDays == 0) "今天" else "+${row.dayOffsetDays}"
                            }
                            val isTodayRow = row.dayOffsetDays == 0
                            Box(
                                GlanceModifier
                                    .background(if (isTodayRow) TODAY_BADGE_BG else BADGE_BG)
                                    .cornerRadius(8.dp)
                                    .padding(horizontal = 6.dp, vertical = 2.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                Text(
                                    dateLabel,
                                    style = TextStyle(
                                        color = if (isTodayRow) ACCENT_PRIMARY else BADGE_TEXT,
                                        fontSize = fs(11f),
                                        fontWeight = FontWeight.Medium,
                                    ),
                                    maxLines = 1,
                                )
                            }
                            Spacer(GlanceModifier.width(5.dp))
                        } else if (row.dayOffsetDays > 0) {
                            Box(
                                GlanceModifier
                                    .background(BADGE_BG)
                                    .cornerRadius(10.dp)
                                    .padding(horizontal = 4.dp, vertical = 1.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                Text(
                                    "+${row.dayOffsetDays}",
                                    style = TextStyle(color = BADGE_TEXT, fontSize = fs(10f), fontWeight = FontWeight.Medium),
                                    maxLines = 1,
                                )
                            }
                            Spacer(GlanceModifier.width(3.dp))
                        }
                        Text(
                            row.timeText,
                            style = TextStyle(
                                color = if (row.ongoing) ACCENT_PRIMARY else TEXT_SECONDARY,
                                fontSize = fs(12f),
                                fontWeight = if (row.ongoing) FontWeight.Medium else FontWeight.Normal,
                            ),
                            maxLines = 1,
                        )
                    }
                }
                if (overflow > 0) {
                    Spacer(GlanceModifier.height(4.dp))
                    Text("+$overflow", modifier = GlanceModifier.padding(start = 14.dp), style = TextStyle(color = TEXT_SECONDARY, fontSize = fs(12f)))
                }
                if (variant != AgendaWidget.Variant.SMALL) Spacer(GlanceModifier.defaultWeight())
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
