package cn.vectory.calwidget.core.model

/**
 * 日历颜色的唯一解析入口（docs/DESIGN.md §11）。
 *
 * - **存储约定**：`#RRGGBB`（不透明）或 `#AARRGGBB`（Android 顺序，alpha 在前）。`calendars.remote_color / local_color`
 *   一律按此保存，所有读取（月 / 周网格、列表、编辑器、提醒通知、桌面挂件、设置页）都只按 [parseArgb] 解释。
 * - **CalDAV `calendar-color`**（RFC 7986）写作 `#RRGGBB` 或 `#RRGGBBAA`（alpha 在末尾），在发现链路经 [fromCalDav] 归一化为
 *   不透明的大写 `#RRGGBB`（日历颜色一律不透明，远端 alpha 一律丢弃）；发现导入与同步引擎阶段 A 入库前再经过它一次（幂等），
 *   之后所有读取只按 [parseArgb] 解释，不再区分来源。
 */
object CalendarColor {
    const val DEFAULT_HEX = "#2F6BFF"
    const val DEFAULT_ARGB = 0xFF2F6BFFL

    /** 存储格式 → `0xAARRGGBB`：6 位补全不透明 alpha；空值、长度或字符非法一律回落到 [DEFAULT_ARGB]。 */
    fun parseArgb(hex: String?): Long {
        val text = hex?.trim()?.removePrefix("#") ?: return DEFAULT_ARGB
        return when (text.length) {
            6 -> 0xFF000000L or (text.toLongOrNull(16) ?: (DEFAULT_ARGB and 0xFFFFFFL))
            8 -> text.toLongOrNull(16) ?: DEFAULT_ARGB
            else -> DEFAULT_ARGB
        }
    }

    /**
     * CalDAV `calendar-color` → 存储格式的大写 `#RRGGBB`；无法解析返回 null。
     * 接受 `#RRGGBB`、`#RRGGBBAA`（丢弃 alpha）、无 `#`、3 位缩写（`#F0A` → `#FF00AA`）与 4 位缩写；大小写不敏感。
     */
    fun fromCalDav(text: String?): String? {
        val hex = text?.trim()?.removePrefix("#") ?: return null
        if (hex.isEmpty() || hex.length > 8 || !hex.all { it.isDigit() || it.lowercaseChar() in 'a'..'f' }) return null
        val rrggbb = when (hex.length) {
            3 -> hex.map { "$it$it" }.joinToString("")
            4 -> hex.take(3).map { "$it$it" }.joinToString("")
            6 -> hex
            8 -> hex.take(6)
            else -> return null
        }
        return formatHex(rrggbb.toLong(16))
    }

    /** `0xAARRGGBB` → `#RRGGBB`（大写，丢弃 alpha）。 */
    fun formatHex(argb: Long): String = "#" + (argb and 0xFFFFFFL).toString(16).uppercase().padStart(6, '0')
}
