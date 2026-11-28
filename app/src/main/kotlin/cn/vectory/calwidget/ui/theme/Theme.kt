package cn.vectory.calwidget.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** 品牌主色，与 res/values/colors.xml 的 brand_primary 保持一致。 */
val BrandPrimary = Color(0xFF2F6BFF)
val BrandPrimaryLight = Color(0xFFA9C5FF)

/** 当前主题是否处于深色模式（供卡片底色与日程 tonal 配色读取，兼容动态取色）。 */
val LocalCalDarkTheme = staticCompositionLocalOf { false }

private val LightColorScheme = lightColorScheme(
    primary = BrandPrimary,
    onPrimary = Color.White,
    primaryContainer = Color(0xFFDCE7FF),
    onPrimaryContainer = Color(0xFF001B4D),
    secondary = Color(0xFF4F5E78),
    onSecondary = Color.White,
    secondaryContainer = Color(0xFFDCE5F7),
    onSecondaryContainer = Color(0xFF101D32),
    tertiary = Color(0xFF0E7C66),
    onTertiary = Color.White,
    tertiaryContainer = Color(0xFFC8F3E8),
    onTertiaryContainer = Color(0xFF002119),
    background = Color(0xFFF6F8FC),
    onBackground = Color(0xFF161B26),
    surface = Color(0xFFF6F8FC),
    onSurface = Color(0xFF161B26),
    surfaceVariant = Color(0xFFE6ECF6),
    onSurfaceVariant = Color(0xFF4B5568),
    surfaceContainerLowest = Color(0xFFFFFFFF),
    surfaceContainerLow = Color(0xFFF0F4FA),
    surfaceContainer = Color(0xFFE9EFF8),
    surfaceContainerHigh = Color(0xFFE1E8F4),
    surfaceContainerHighest = Color(0xFFD8E1F0),
    surfaceTint = BrandPrimary,
    outline = Color(0xFF7B8599),
    outlineVariant = Color(0xFFD6DEEC),
    error = Color(0xFFBA1A1A),
    onError = Color.White,
    errorContainer = Color(0xFFFFDAD6),
    onErrorContainer = Color(0xFF410002),
)

private val DarkColorScheme = darkColorScheme(
    primary = BrandPrimaryLight,
    onPrimary = Color(0xFF002D7A),
    primaryContainer = Color(0xFF19439E),
    onPrimaryContainer = Color(0xFFDCE7FF),
    secondary = Color(0xFFBBC7DF),
    onSecondary = Color(0xFF243044),
    secondaryContainer = Color(0xFF39465E),
    onSecondaryContainer = Color(0xFFDCE5F7),
    tertiary = Color(0xFF7AD9C1),
    onTertiary = Color(0xFF00382C),
    tertiaryContainer = Color(0xFF005141),
    onTertiaryContainer = Color(0xFFC8F3E8),
    background = Color(0xFF0F131A),
    onBackground = Color(0xFFE5EAF3),
    surface = Color(0xFF0F131A),
    onSurface = Color(0xFFE5EAF3),
    surfaceVariant = Color(0xFF252D3D),
    onSurfaceVariant = Color(0xFFAAB4C8),
    surfaceContainerLowest = Color(0xFF0B0E14),
    surfaceContainerLow = Color(0xFF151A24),
    surfaceContainer = Color(0xFF1B2230),
    surfaceContainerHigh = Color(0xFF232C3D),
    surfaceContainerHighest = Color(0xFF2C364A),
    surfaceTint = BrandPrimaryLight,
    outline = Color(0xFF7C879C),
    outlineVariant = Color(0xFF2E384B),
    error = Color(0xFFFFB4AB),
    onError = Color(0xFF690005),
    errorContainer = Color(0xFF93000A),
    onErrorContainer = Color(0xFFFFDAD6),
)

val CalWidgetTypography = Typography(
    displaySmall = TextStyle(
        fontSize = 34.sp,
        lineHeight = 40.sp,
        fontWeight = FontWeight.SemiBold,
        letterSpacing = (-0.5).sp,
        fontFeatureSettings = "tnum",
    ),
    headlineMedium = TextStyle(
        fontSize = 26.sp,
        lineHeight = 32.sp,
        fontWeight = FontWeight.SemiBold,
        fontFeatureSettings = "tnum",
    ),
    headlineSmall = TextStyle(
        fontSize = 22.sp,
        lineHeight = 28.sp,
        fontWeight = FontWeight.SemiBold,
        fontFeatureSettings = "tnum",
    ),
    titleLarge = TextStyle(
        fontSize = 20.sp,
        lineHeight = 26.sp,
        fontWeight = FontWeight.SemiBold,
        fontFeatureSettings = "tnum",
    ),
    titleMedium = TextStyle(
        fontSize = 16.sp,
        lineHeight = 22.sp,
        fontWeight = FontWeight.SemiBold,
        fontFeatureSettings = "tnum",
    ),
    titleSmall = TextStyle(
        fontSize = 14.sp,
        lineHeight = 20.sp,
        fontWeight = FontWeight.Medium,
        fontFeatureSettings = "tnum",
    ),
    bodyLarge = TextStyle(
        fontSize = 15.sp,
        lineHeight = 22.sp,
        fontWeight = FontWeight.Normal,
        fontFeatureSettings = "tnum",
    ),
    bodyMedium = TextStyle(
        fontSize = 14.sp,
        lineHeight = 20.sp,
        fontWeight = FontWeight.Normal,
        fontFeatureSettings = "tnum",
    ),
    bodySmall = TextStyle(
        fontSize = 12.sp,
        lineHeight = 16.sp,
        fontWeight = FontWeight.Normal,
        fontFeatureSettings = "tnum",
    ),
    labelLarge = TextStyle(
        fontSize = 14.sp,
        lineHeight = 20.sp,
        fontWeight = FontWeight.Medium,
        fontFeatureSettings = "tnum",
    ),
    labelMedium = TextStyle(
        fontSize = 12.sp,
        lineHeight = 16.sp,
        fontWeight = FontWeight.Medium,
        fontFeatureSettings = "tnum",
    ),
    labelSmall = TextStyle(
        fontSize = 11.sp,
        lineHeight = 14.sp,
        fontWeight = FontWeight.Medium,
        fontFeatureSettings = "tnum",
    ),
)

val CalWidgetShapes = Shapes(
    extraSmall = RoundedCornerShape(6.dp),
    small = RoundedCornerShape(10.dp),
    medium = RoundedCornerShape(14.dp),
    large = RoundedCornerShape(20.dp),
    extraLarge = RoundedCornerShape(28.dp),
)

/**
 * 全局 Material 3 主题：默认使用调优冷灰蓝品牌色板，可选开启 Android 14+ 动态取色（Material You）。
 * 日历事件自身颜色通过 [calEventTonalStyle] 与表面融合，不受主题主色影响。
 */
@Composable
fun CalWidgetTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    dynamicColor: Boolean = false,
    content: @Composable () -> Unit,
) {
    val context = LocalContext.current
    val colorScheme = when {
        dynamicColor -> {
            if (darkTheme) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
        }
        darkTheme -> DarkColorScheme
        else -> LightColorScheme
    }
    CompositionLocalProvider(LocalCalDarkTheme provides darkTheme) {
        MaterialTheme(
            colorScheme = colorScheme,
            typography = CalWidgetTypography,
            shapes = CalWidgetShapes,
            content = content,
        )
    }
}
