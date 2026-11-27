package cn.vectory.calwidget.core.model

/** `sync_outbox` 表行镜像：每条事件最多一条合并后的待推送操作（合并规则见 docs/DESIGN.md §4.2）。 */
data class OutboxEntry(
    val id: Long,
    val eventId: String,
    val opKind: OutboxOpKind,
    val targetCalendarId: String,
    val targetHref: String?,
    val oldCalendarId: String?,
    val oldRemoteHref: String?,
    val oldEtag: String?,
    val attemptCount: Int,
    val lastError: String?,
    val nextAttemptAtMs: Long?,
    val createdAtMs: Long,
) {
    /** 仅 MOVE 的补偿清理态：目标已写入成功，只剩对 oldRemoteHref 的 DELETE。 */
    val isMoveCleanupOnly: Boolean get() = opKind == OutboxOpKind.MOVE && targetHref == null
}
