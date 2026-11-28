package cn.vectory.calwidget.ui.common

import androidx.compose.ui.graphics.Color

/** 颜色工具：日历颜色以 `#RRGGBB` 文本存储（与 CalDAV `calendar-color` 一致）。 */
object CalendarColors {
    private const val DEFAULT_HEX = "#2F6BFF"

    /** 解析 `#RRGGBB` / `#RRGGBBAA`，非法输入回落到品牌蓝。 */
    fun parse(hex: String?): Color {
        val text = hex?.trim()?.removePrefix("#") ?: return Color(DEFAULT_ARGB)
        val argb = when (text.length) {
            6 -> 0xFF000000L or (text.toLongOrNull(16) ?: return Color(DEFAULT_ARGB))
            8 -> text.toLongOrNull(16) ?: return Color(DEFAULT_ARGB)
            else -> return Color(DEFAULT_ARGB)
        }
        return Color(argb.toInt())
    }

    /** 与 [parse] 相同的规则，但返回 ARGB Long（非 Compose 场景 / 单元测试用）。 */
    fun parseArgb(hex: String?): Long {
        val text = hex?.trim()?.removePrefix("#") ?: return DEFAULT_ARGB
        return when (text.length) {
            6 -> 0xFF000000L or (text.toLongOrNull(16) ?: (DEFAULT_ARGB and 0xFFFFFFL))
            8 -> text.toLongOrNull(16) ?: DEFAULT_ARGB
            else -> DEFAULT_ARGB
        }
    }

    const val DEFAULT_ARGB: Long = 0xFF2F6BFFL
    const val DEFAULT_HEX_TEXT: String = DEFAULT_HEX
}
