package cn.vectory.calwidget.ui.theme

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.unit.dp

/**
 * 全局设计系统语义色（兼容固定冷灰蓝主题与 Material You 动态取色）。
 */
object CalWidgetColors {
    /** 分组圆角卡片底色：浅色为最净白层浮起在冷灰蓝画布上，深色为低 elevation 深灰蓝层。 */
    val cardContainer: Color
        @Composable get() = if (LocalCalDarkTheme.current) {
            MaterialTheme.colorScheme.surfaceContainerLow
        } else {
            MaterialTheme.colorScheme.surfaceContainerLowest
        }

    /** 次级交互底色（如数字拨盘键帽、时间胶囊）。 */
    val controlContainer: Color
        @Composable get() = MaterialTheme.colorScheme.surfaceContainerHigh

    /** 周末日期/星期柔和高亮色，避免纯红刺眼。 */
    val weekendTint: Color
        @Composable get() = if (LocalCalDarkTheme.current) Color(0xFFFF8A80) else Color(0xFFC2413B)

    /** 时间轴今日列的极淡底色强调。 */
    val todayColumnTint: Color
        @Composable get() = MaterialTheme.colorScheme.primary.copy(
            alpha = if (LocalCalDarkTheme.current) 0.06f else 0.035f,
        )

    /** 时间轴网格线颜色。 */
    val gridLine: Color
        @Composable get() = MaterialTheme.colorScheme.outlineVariant.copy(
            alpha = if (LocalCalDarkTheme.current) 0.45f else 0.55f,
        )
}

/**
 * 日程块 Material 3 Tonal 配色结果：柔和浅/深底色 + 左侧高饱和色条 + 高对比文字。
 */
data class CalEventTonalStyle(
    val container: Color,
    val accentBar: Color,
    val titleColor: Color,
    val subtitleColor: Color,
)

/**
 * 根据日历主色计算 M3 Tonal 日程配色，兼顾浅色/深色主题高可读性。
 */
@Composable
fun calEventTonalStyle(accent: Color, isDark: Boolean = LocalCalDarkTheme.current): CalEventTonalStyle {
    val baseSurface = if (isDark) {
        MaterialTheme.colorScheme.surfaceContainerLow
    } else {
        MaterialTheme.colorScheme.surfaceContainerLowest
    }
    return if (isDark) {
        CalEventTonalStyle(
            container = lerp(baseSurface, accent, 0.24f),
            accentBar = lerp(accent, Color.White, 0.20f),
            titleColor = lerp(accent, Color(0xFFF4F7FF), 0.78f),
            subtitleColor = lerp(accent, Color(0xFFD5E0F5), 0.65f),
        )
    } else {
        CalEventTonalStyle(
            container = lerp(baseSurface, accent, 0.14f),
            accentBar = accent,
            titleColor = lerp(accent, Color(0xFF0E1726), 0.56f),
            subtitleColor = lerp(accent, Color(0xFF2B3648), 0.42f),
        )
    }
}

/**
 * 统一 Material 3 分组圆角卡片：无厚重阴影，依靠表面色阶与 0.5dp 极细描边建立干净层次。
 */
@Composable
fun CalSectionCard(
    modifier: Modifier = Modifier,
    shape: Shape = RoundedCornerShape(18.dp),
    containerColor: Color = CalWidgetColors.cardContainer,
    contentPadding: PaddingValues = PaddingValues(0.dp),
    onClick: (() -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    val border = BorderStroke(0.5.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f))
    if (onClick != null) {
        Surface(
            onClick = onClick,
            modifier = modifier.fillMaxWidth(),
            shape = shape,
            color = containerColor,
            border = border,
        ) {
            Column(modifier = Modifier.padding(contentPadding), content = content)
        }
    } else {
        Surface(
            modifier = modifier.fillMaxWidth(),
            shape = shape,
            color = containerColor,
            border = border,
        ) {
            Column(modifier = Modifier.padding(contentPadding), content = content)
        }
    }
}

/**
 * 柔和内缩分隔线，替代全宽硬分割线。
 */
@Composable
fun CalInsetDivider(modifier: Modifier = Modifier) {
    HorizontalDivider(
        modifier = modifier,
        thickness = 0.5.dp,
        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f),
    )
}
