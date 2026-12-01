package cn.vectory.calwidget.core.model

/**
 * 日历集合（远端 CalDAV collection 的本地镜像 + 本地覆盖项）。
 * 颜色字符串统一为 `#AARRGGBB` 或 `#RRGGBB`；[effectiveColor] 依次取有效的本地覆盖、远端色、默认色。
 */
data class Calendar(
    val id: String,
    val accountId: String,
    val remoteUrl: String,
    val displayName: String,
    val remoteColor: String?,
    val localColor: String?,
    val isVisible: Boolean,
    val isLocalReadonly: Boolean,
    val remoteReadonly: Boolean,
    val supportsSyncToken: Boolean,
    val ctag: String?,
    val syncToken: String?,
    val sortOrder: Int,
    val updatedAtMs: Long,
) {
    /** 只读：本地标记只读，或远端不支持写。 */
    val isReadonly: Boolean get() = isLocalReadonly || remoteReadonly

    /** 可编辑：可见且非只读（快捷创建/完整编辑的候选日历判定）。 */
    val isEditable: Boolean get() = isVisible && !isReadonly

    val effectiveColor: String get() = CalendarColor.effectiveHex(localColor, remoteColor)

    companion object {
        const val DEFAULT_COLOR = CalendarColor.DEFAULT_HEX
    }
}
