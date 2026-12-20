package cn.vectory.calwidget.syncadapter

import cn.vectory.calwidget.core.sync.SyncIssue
import cn.vectory.calwidget.core.sync.SyncIssueKind
import java.io.IOException
import java.util.concurrent.CancellationException
import java.util.concurrent.TimeoutException

/**
 * 映射到 Android `SyncResult.stats` 的四个错误计数（纯 JVM，不依赖 `android.*`，单测直接覆盖）。
 * Android `SyncStats` 没有取消 / 超时的专用计数器：取消不计数，超时并入 [numIoExceptions]（docs/DESIGN.md §13.6.5）。
 */
data class MappedSyncStats(
    val numIoExceptions: Long = 0,
    val numAuthExceptions: Long = 0,
    val numParseExceptions: Long = 0,
    val numConflictDetectedExceptions: Long = 0,
) {
    val hasErrors: Boolean
        get() = numIoExceptions != 0L || numAuthExceptions != 0L || numParseExceptions != 0L || numConflictDetectedExceptions != 0L
}

/**
 * 同步异常 → 系统 `SyncStats` 错误计数的映射（docs/DESIGN.md §13.6.5）。
 *
 * Android 只区分「软错误」（`numIoExceptions`：系统按退避自动重试）与「硬错误」（鉴权 / 解析 / 冲突：不自动重试），
 * 这里沿用应用自身 [SyncIssue.retryable] 的口径：
 * - 可重试的传输 / 服务端问题 → `numIoExceptions`（含证书校验失败与被拒绝的重定向：均为连接层问题）；
 * - 服务端拒绝本账户（401 AUTH / 403 PERMISSION）→ `numAuthExceptions`；
 * - 冲突类 → `numConflictDetectedExceptions`；
 * - 其余不可自动重试的协议 / 本地 / 配置错误 → `numParseExceptions`：Android 没有本地或配置类硬错误的专用计数器
 *   （`databaseError` 亦不在四计数之内），统一归入「硬错误」桶，避免系统对一个需要用户处理的问题徒劳重试。
 */
object SyncStatsMapper {

    /**
     * 单个未归类的异常。协程取消严格重抛、不累加任何计数；网络 / 超时与其它未知异常都按可重试的 IO 错误上报
     * （安全兜底：系统按退避重试，既不会卡死，也不会误报鉴权失败而触发账户交互）。
     */
    fun mapThrowable(t: Throwable): MappedSyncStats = when {
        t is CancellationException -> throw t
        // SocketTimeoutException / ConnectException / InterruptedIOException 都是 IOException；j.u.c.TimeoutException 不是
        t is IOException || t is TimeoutException -> MappedSyncStats(numIoExceptions = 1)
        else -> MappedSyncStats(numIoExceptions = 1)
    }

    /** 一轮同步的全部问题按类别累加；每条 issue 按其 [SyncIssue.count]（≥ 1）计入对应的计数器。 */
    fun mapIssues(issues: List<SyncIssue>): MappedSyncStats {
        var io = 0L
        var auth = 0L
        var parse = 0L
        var conflict = 0L
        for (issue in issues) {
            val times = issue.count.coerceAtLeast(1).toLong()
            when (issue.kind) {
                SyncIssueKind.AUTH, SyncIssueKind.PERMISSION -> auth += times
                SyncIssueKind.NETWORK, SyncIssueKind.SERVER, SyncIssueKind.CERTIFICATE, SyncIssueKind.UNSAFE_REDIRECT,
                SyncIssueKind.MEMBER_REDIRECT, SyncIssueKind.ACCEPTED_PENDING -> io += times

                SyncIssueKind.PROTOCOL, SyncIssueKind.STORAGE, SyncIssueKind.INVALID_TARGET, SyncIssueKind.DISCOVERY_PATH,
                SyncIssueKind.NO_CALENDARS -> parse += times

                SyncIssueKind.CONFLICT, SyncIssueKind.UNCONFIRMED_RESIDUE, SyncIssueKind.SERIES_REMOVAL_BLOCKED -> conflict += times
            }
        }
        return MappedSyncStats(
            numIoExceptions = io,
            numAuthExceptions = auth,
            numParseExceptions = parse,
            numConflictDetectedExceptions = conflict,
        )
    }
}
