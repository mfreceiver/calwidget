package cn.vectory.calwidget.ui.common

import androidx.compose.ui.graphics.Color
import cn.vectory.calwidget.core.model.CalendarColor

/**
 * 颜色工具（Compose 侧薄封装）：解析规则只在 [CalendarColor] 一处——存储格式 `#RRGGBB` / `#AARRGGBB`，
 * CalDAV 的 `#RRGGBBAA` 写法在入库前已转换，这里不再区分来源。
 */
object CalendarColors {
    /** 解析存储格式为 Compose 颜色；非法输入回落到品牌蓝。 */
    fun parse(hex: String?): Color = Color(parseArgb(hex))

    /** 与 [parse] 相同的规则，但返回 ARGB Long（非 Compose 场景 / 单元测试用）。 */
    fun parseArgb(hex: String?): Long = CalendarColor.parseArgb(hex)

    const val DEFAULT_ARGB: Long = CalendarColor.DEFAULT_ARGB
    const val DEFAULT_HEX_TEXT: String = CalendarColor.DEFAULT_HEX
}
