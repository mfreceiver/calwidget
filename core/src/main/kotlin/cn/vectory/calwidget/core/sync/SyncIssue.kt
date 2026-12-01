package cn.vectory.calwidget.core.sync

import cn.vectory.calwidget.core.caldav.CalDavException
import cn.vectory.calwidget.core.caldav.CalDavFailure
import cn.vectory.calwidget.core.series.DefaultOccurrenceIdCodec
import cn.vectory.calwidget.core.series.OccurrenceId
import cn.vectory.calwidget.core.series.SeriesKey
import java.io.IOException
import java.net.ProtocolException
import javax.net.ssl.SSLException
import kotlinx.coroutines.CancellationException

enum class SyncPhase(val label: String) { DISCOVERY("发现日历"), PUSH("上传修改"), PULL("拉取日历"), SYNC("同步") }
enum class SyncSeverity { NOTICE, PROBLEM }
enum class SyncIssueKind {
    DISCOVERY_PATH, UNSAFE_REDIRECT, NO_CALENDARS, AUTH, PERMISSION, CERTIFICATE, NETWORK, SERVER, PROTOCOL, STORAGE, CONFLICT, INVALID_TARGET, SERIES_REMOVAL_BLOCKED,
}

enum class SeriesRemovalBlockReason {
    INVALID_GUARD,
    MASTER_STILL_IN_OUTBOX,
    MASTER_CONFLICT,
    MASTER_ERROR,
    MASTER_REMOVAL_UNCONFIRMED,
    MASTER_NOT_EXCLUDED_REMOTELY,
    MASTER_PATH_UNAVAILABLE,
    MASTER_GONE,
    MASTER_CHANGED_REMOTELY,
}

data class SeriesRemovalBlock(
    val seriesKey: SeriesKey?,
    // Recurring 标识原槽，Single 标识移除整组，旧队列可能缺少意图。
    val intent: OccurrenceId?,
    val reason: SeriesRemovalBlockReason,
) {
    internal fun storedError(): String = buildString {
        append("SERIES_REMOVAL_BLOCKED reason=").append(reason.name)
        if (intent != null) {
            append(" intent=").append(DefaultOccurrenceIdCodec.encode(intent))
        } else if (seriesKey != null) {
            append(" series=").append(DefaultOccurrenceIdCodec.encode(OccurrenceId.Single(seriesKey)))
        }
    }
}

data class SyncIssue(
    val phase: SyncPhase,
    val kind: SyncIssueKind,
    val severity: SyncSeverity = SyncSeverity.PROBLEM,
    val retryable: Boolean = severity == SyncSeverity.PROBLEM && (kind == SyncIssueKind.NETWORK || kind == SyncIssueKind.SERVER),
    val httpStatus: Int? = null,
    val count: Int = 1,
    val detail: SeriesRemovalBlock? = null,
) {
    val message: String get() {
        if (severity == SyncSeverity.NOTICE && phase == SyncPhase.DISCOVERY) return "已有日历已同步，未能检查新增日历"
        val reason = when (kind) {
            SyncIssueKind.DISCOVERY_PATH -> "未找到可用的日历发现路径"
            SyncIssueKind.UNSAFE_REDIRECT -> "服务器的跨源或降级重定向已被拒绝"
            SyncIssueKind.NO_CALENDARS -> "未发现可同步日历"
            SyncIssueKind.AUTH -> "服务器拒绝验证账户"
            SyncIssueKind.PERMISSION -> "服务器拒绝访问"
            SyncIssueKind.CERTIFICATE -> "服务器证书校验失败"
            SyncIssueKind.NETWORK -> "${phase.label}时网络中断"
            SyncIssueKind.SERVER -> "远端服务暂时不可用"
            SyncIssueKind.PROTOCOL -> "服务器返回了无法处理的响应"
            SyncIssueKind.STORAGE -> "无法读写本地同步数据"
            SyncIssueKind.CONFLICT -> "远端与本地修改冲突"
            SyncIssueKind.INVALID_TARGET -> "日历同步地址无效"
            SyncIssueKind.SERIES_REMOVAL_BLOCKED -> "系列主资源尚未确认删除该实例，已暂缓同步分离资源"
        }
        return reason + (httpStatus?.takeIf { it in 100..599 }?.let { "（HTTP $it）" } ?: "")
    }
}

internal class SyncHttpException(val status: Int) : Exception()
internal class SyncProtocolException : Exception()

internal fun httpIssue(phase: SyncPhase, code: Int): SyncIssue = SyncIssue(
    phase,
    when (code) {
        401, 407 -> SyncIssueKind.AUTH
        403 -> SyncIssueKind.PERMISSION
        408, 429, in 500..599 -> SyncIssueKind.SERVER
        else -> SyncIssueKind.PROTOCOL
    },
    httpStatus = code.takeIf { it in 100..599 },
)

internal fun syncIssue(phase: SyncPhase, error: Exception): SyncIssue {
    if (error is CancellationException) throw error
    if (error is SyncHttpException) return httpIssue(phase, error.status)
    val causes = generateSequence<Throwable>(error) { it.cause }.take(16).toList()
    val kind = when {
        causes.any { it is SSLException } -> SyncIssueKind.CERTIFICATE
        causes.any { it is ProtocolException } -> SyncIssueKind.PROTOCOL
        causes.any { it is IOException } || error is CalDavException && error.kind == CalDavFailure.NETWORK -> SyncIssueKind.NETWORK
        error is CalDavException || error is SyncProtocolException -> SyncIssueKind.PROTOCOL
        else -> SyncIssueKind.STORAGE
    }
    return SyncIssue(phase, kind)
}

private val SAFE_PUSH_REASONS = SyncIssueKind.entries.map { SyncIssue(SyncPhase.PUSH, it).message }.toSet() + setOf(
    "无法确定目标路径", "目标路径不在服务器源内", "无法确定远端路径", "远端路径不在服务器源内",
    "原路径不在服务器源内", "无法确定要删除的远端路径", "远端同路径资源 UID 不一致/不可读",
    "远端日历不存在", "原日历资源无法删除", "原日历资源已被修改，请在冲突面板处理",
    "远端已被修改，请选择强制删除或恢复",
)
private val HTTP_REASON_SUFFIX = Regex("""（HTTP [1-5][0-9]{2}）$""")
private val LEGACY_HTTP_REASON = Regex("""HTTP ([1-5][0-9]{2})""")

/** 旧库中的事件错误可能含请求信息，详情页只使用已知的固定文案或状态码。 */
fun safeStoredPushError(value: String?): String {
    if (value == null) return "上传修改失败"
    val status = LEGACY_HTTP_REASON.matchEntire(value)?.groupValues?.get(1)?.toInt()
    if (status != null) return httpIssue(SyncPhase.PUSH, status).message
    return value.takeIf { it.replace(HTTP_REASON_SUFFIX, "") in SAFE_PUSH_REASONS } ?: "上传修改失败"
}
