package cn.vectory.calwidget.core.model

/**
 * 日历颜色的唯一解析入口（docs/DESIGN.md §11）。
 *
 * - **存储约定**：`#RRGGBB`（不透明）或 `#AARRGGBB`（Android 顺序，alpha 在前）。`calendars.remote_color / local_color`
 *   一律按此保存，所有读取（月 / 周网格、列表、编辑器、提醒通知、桌面挂件、设置页）都只按 [parseArgb] 解释。
 * - **CalDAV 集合属性 `calendar-color`** 接受十六进制和 CSS3 具名 RGB。发现链路经 [fromCalDav] 归一化为
 *   不透明的大写 `#RRGGBB`（远端尾部 alpha 一律丢弃）；发现导入与同步引擎阶段 A 入库前再经过它一次（幂等），
 *   之后所有读取只按 [parseArgb] 解释，不再区分来源。
 */
object CalendarColor {
    const val DEFAULT_HEX = "#2F6BFF"
    const val DEFAULT_ARGB = 0xFF2F6BFFL

    /** 存储格式 → `0xAARRGGBB`：6 位补全不透明 alpha，8 位保留 alpha。 */
    fun parseStoredArgbOrNull(hex: String?): Long? {
        val text = hex?.trim()?.removePrefix("#") ?: return null
        if ((text.length != 6 && text.length != 8) || !text.isAsciiHex()) return null
        val argb = text.toLong(16)
        return if (text.length == 6) 0xFF000000L or argb else argb
    }

    fun parseArgb(hex: String?): Long = parseStoredArgbOrNull(hex) ?: DEFAULT_ARGB

    /** 保留首个合法存储值的原文，包括已有的 alpha。 */
    fun effectiveHex(local: String?, remote: String?): String = when {
        local != null && parseStoredArgbOrNull(local) != null -> local
        remote != null && parseStoredArgbOrNull(remote) != null -> remote
        else -> DEFAULT_HEX
    }

    /**
     * CalDAV `calendar-color` → 存储格式的大写 `#RRGGBB`；无法解析返回 null。
     * 接受 CSS3 色名和有无 `#` 的 3/4/6/8 位十六进制；大小写不敏感，尾部 alpha 丢弃。
     */
    fun fromCalDav(text: String?): String? {
        val value = text?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        if (value.all { it in 'a'..'z' || it in 'A'..'Z' }) {
            css3NamedColors[value.lowercase()]?.let { return it }
        }
        val hex = value.removePrefix("#")
        if (hex.length !in 3..8 || !hex.isAsciiHex()) return null
        val rrggbb = when (hex.length) {
            3, 4 -> hex.take(3).map { "$it$it" }.joinToString("")
            6 -> hex
            8 -> hex.take(6)
            else -> return null
        }
        return formatHex(rrggbb.toLong(16))
    }

    /** `0xAARRGGBB` → `#RRGGBB`（大写，丢弃 alpha）。 */
    fun formatHex(argb: Long): String = "#" + (argb and 0xFFFFFFL).toString(16).uppercase().padStart(6, '0')

    private fun String.isAsciiHex(): Boolean = all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }
}
