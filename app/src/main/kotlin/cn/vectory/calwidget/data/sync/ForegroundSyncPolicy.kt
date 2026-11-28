package cn.vectory.calwidget.data.sync

import cn.vectory.calwidget.core.sync.SyncIssueKind
import cn.vectory.calwidget.data.settings.SyncDiagnostics
import cn.vectory.calwidget.data.settings.SyncOutcome

/** 墙钟用于已持久化结果，单调时钟合并同一进程内连续的前台触发。 */
internal class ForegroundSyncPolicy(
    private val wallClock: () -> Long,
    private val monotonicClock: () -> Long,
) {
    private var lastTrigger: Long? = null

    @Synchronized
    fun shouldSync(hasAccount: Boolean, online: Boolean, running: Boolean, diagnostics: SyncDiagnostics): Boolean {
        if (!hasAccount || !online || running || diagnostics.requiresCredentials) return false
        val now = wallClock()
        val waitingForReset = diagnostics.resetPending && diagnostics.attemptMs == null
        val due = when {
            waitingForReset -> true
            diagnostics.outcome == SyncOutcome.RETRYABLE_FAILURE ->
                diagnostics.attemptMs?.let { now - it >= RETRY_INTERVAL || now < it } ?: false
            // 鉴权、证书之外的问题（权限、路径、协议、跨源重定向……）不会自愈：等待账户变更或手动重试；
            // 只剩冲突时按例行节奏刷新，不因每次回到前台而重跑
            diagnostics.outcome == SyncOutcome.ACTION_REQUIRED ->
                diagnostics.issues.all { it.kind == SyncIssueKind.CONFLICT } &&
                    (diagnostics.attemptMs?.let { now - it >= SUCCESS_INTERVAL || now < it } ?: false)
            // 成功过：距上次成功 ≥15 分钟；尚无记录（含升级前的旧状态）：立即同步
            else -> diagnostics.successMs?.let { now - it >= SUCCESS_INTERVAL || now < it } ?: true
        }
        if (!due) return false
        val elapsed = monotonicClock()
        val cooldown = if (waitingForReset) RESET_DEBOUNCE else RETRY_INTERVAL
        if (lastTrigger?.let { elapsed - it < cooldown } == true) return false
        lastTrigger = elapsed
        return true
    }

    @Synchronized
    fun accountChanged() { lastTrigger = null }

    private companion object {
        const val RETRY_INTERVAL = 60_000L
        const val SUCCESS_INTERVAL = 15 * 60_000L
        /** 待处理重置不受 60 秒冷却限制，但仍保留短防抖，避免连通性抖动时前台监听高频重入。 */
        const val RESET_DEBOUNCE = 3_000L
    }
}
