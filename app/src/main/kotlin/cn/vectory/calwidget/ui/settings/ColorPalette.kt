package cn.vectory.calwidget.ui.settings

import cn.vectory.calwidget.core.model.Calendar
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

/**
 * 日历调色板（docs/REQUIREMENTS.md §7「12 种以上高对比颜色」）与颜色解析。
 *
 * 纯 Kotlin，不依赖 `android.graphics.Color`（JVM 单测不可用）：颜色以 `0xAARRGGBB` 的 [Long] 表示，
 * 同时兼容 CalDAV `calendar-color` 的 `#RRGGBB` / `#RRGGBBAA` 两种写法。
 */
object ColorPalette {
    /** 与 [Calendar.DEFAULT_COLOR] 一致，始终排在调色板首位。 */
    const val DEFAULT_HEX = Calendar.DEFAULT_COLOR

    /** 「高对比」判定：对浅色与深色主题背景的 WCAG 对比度均不低于该值。 */
    const val MIN_CONTRAST = 3.0

    val LIGHT_BACKGROUND: Long = 0xFFFFFFFFL
    val DARK_BACKGROUND: Long = 0xFF101418L

    /** 14 种颜色，按色环排列，在浅色/深色背景下均满足 [MIN_CONTRAST]。 */
    val HEXES: List<String> = listOf(
        "#2F6BFF", "#5B6EE1", "#6E56CF", "#8E4EC6",
        "#D6409F", "#E93D82", "#E5484D", "#D9480F",
        "#B8860B", "#3E9A4F", "#0E8A72", "#0091B5",
        "#AD7F58", "#7E8B93",
    )

    /**
     * 解析 `#RRGGBB` 或 `#RRGGBBAA`（`#` 可省略，大小写不敏感）为 `0xAARRGGBB`；无法解析返回 null。
     * 8 位写法按 RFC 7986 `calendar-color` 解释为 RRGGBBAA（alpha 在末尾）。
     */
    fun parseColor(text: String?): Long? {
        if (text == null) return null
        val hex = text.trim().removePrefix("#")
        if (hex.length != 6 && hex.length != 8) return null
        if (hex.any { it.digitToIntOrNull(16) == null }) return null
        return when (hex.length) {
            6 -> 0xFF000000L or hex.toLong(16)
            else -> {
                val rgba = hex.toLong(16)
                val alpha = rgba and 0xFFL
                (alpha shl 24) or (rgba ushr 8)
            }
        }
    }

    /** `0xAARRGGBB` → `#RRGGBB`（大写）。 */
    fun formatHex(argb: Long): String = "#" + (argb and 0xFFFFFFL).toString(16).uppercase().padStart(6, '0')

    /** 是否为调色板中的颜色（忽略 alpha）。 */
    fun isPaletteColor(argb: Long): Boolean = HEXES.any { parseColor(it) == (argb or 0xFF000000L) }

    /** WCAG 相对亮度。 */
    fun relativeLuminance(argb: Long): Double {
        fun channel(value: Long): Double {
            val c = (value and 0xFFL).toDouble() / 255.0
            return if (c <= 0.03928) c / 12.92 else ((c + 0.055) / 1.055).pow(2.4)
        }
        return 0.2126 * channel(argb shr 16) + 0.7152 * channel(argb shr 8) + 0.0722 * channel(argb)
    }

    /** WCAG 对比度（1.0–21.0）。 */
    fun contrastRatio(a: Long, b: Long): Double {
        val la = relativeLuminance(a)
        val lb = relativeLuminance(b)
        return (max(la, lb) + 0.05) / (min(la, lb) + 0.05)
    }

    /** 在浅色与深色主题背景下都清晰可辨。 */
    fun isHighContrast(argb: Long): Boolean =
        contrastRatio(argb, LIGHT_BACKGROUND) >= MIN_CONTRAST && contrastRatio(argb, DARK_BACKGROUND) >= MIN_CONTRAST

    /** 叠在该颜色上的文字应使用白色还是黑色（取对比度更高者）。 */
    fun foregroundOn(argb: Long): Long =
        if (contrastRatio(argb, 0xFFFFFFFFL) >= contrastRatio(argb, 0xFF000000L)) 0xFFFFFFFFL else 0xFF000000L
}
