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
    /** 未决操作世代：同一行改派（换操作 / 换目标日历 / 换目标路径）即划代；同路径上的编辑、退避、重启不划代。 */
    val generation: Long = 0,
    /** MOVE 步骤 1 获确认的事实（仅清理态有值）：目标字面路径、获确认的整份正文、目标自己的标签（无标签服务端为 null）。 */
    val confirmedTargetHref: String? = null,
    val confirmedTargetIcs: String? = null,
    val confirmedTargetEtag: String? = null,
    /**
     * MOVE 步骤 2 的源 `DELETE` 已获成功确认（2xx / 404 / 410）。置位后续跑只复核目标副本、完成步骤 2，
     * 不再对 [oldRemoteHref] 发出任何 `DELETE`：他端可能在原路径重建了资源，而它的标签 / 正文与本行无关。
     */
    val sourceDeleted: Boolean = false,
    /**
     * MOVE 步骤 2 对源路径最近一次 `DELETE` 请求所用的 `If-Match` 强标签（发包前落库）。它只在这次请求结果未知
     * （网络失败 / 5xx / 202 / 进程消失）时保留：续跑只有在该标签仍是源副本当前标签时才会重发；标签已变即视为他端删除后
     * 重建的副本，不再删。请求获明确结果（成功 / 412 / 永久拒绝）后清空。随 MOVE→DELETE 合并带到墓碑上。
     */
    val sourceDeleteEtag: String? = null,
) {
    /** 仅 MOVE 的补偿清理态：目标已写入成功，只剩对 oldRemoteHref 的 DELETE。 */
    val isMoveCleanupOnly: Boolean get() = opKind == OutboxOpKind.MOVE && targetHref == null
}
