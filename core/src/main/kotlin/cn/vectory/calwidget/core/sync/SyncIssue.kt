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
    DISCOVERY_PATH, UNSAFE_REDIRECT, NO_CALENDARS, AUTH, PERMISSION, CERTIFICATE, NETWORK, SERVER, PROTOCOL, STORAGE, CONFLICT, INVALID_TARGET, SERIES_REMOVAL_BLOCKED, UNCONFIRMED_RESIDUE, MEMBER_REDIRECT,
    /** 服务器以 202 Accepted 回应了一次写入：请求已接受但尚未处理，结果未知，须退避后按读取结算，不能当作成功也不能当作拒绝。 */
    ACCEPTED_PENDING,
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
    val retryable: Boolean = severity == SyncSeverity.PROBLEM &&
        (kind == SyncIssueKind.NETWORK || kind == SyncIssueKind.SERVER || kind == SyncIssueKind.MEMBER_REDIRECT || kind == SyncIssueKind.ACCEPTED_PENDING),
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
            SyncIssueKind.UNCONFIRMED_RESIDUE -> "服务器上留有一份未能确认归属的本事件副本，未删除，待人工核对"
            SyncIssueKind.MEMBER_REDIRECT -> "服务器把本次读取重定向到了其它路径，未据此判定，稍后重试"
            SyncIssueKind.ACCEPTED_PENDING -> "服务器已接受这次写入但尚未处理完成，稍后核实结果"
        }
        return reason + (httpStatus?.takeIf { it in 100..599 }?.let { "（HTTP $it）" } ?: "")
    }
}

internal class SyncHttpException(val status: Int) : Exception()
internal class SyncProtocolException : Exception()

/** 单成员 GET 被重定向到其它字面路径：读到的正文与标签不属于请求的资源，调用方须按「目标状态未知」处理。 */
internal class SyncMemberRedirectException(val requestedUrl: String, val landedUrl: String?) : Exception()

internal fun httpIssue(phase: SyncPhase, code: Int): SyncIssue = SyncIssue(
    phase,
    when (code) {
        401, 407 -> SyncIssueKind.AUTH
        403 -> SyncIssueKind.PERMISSION
        // 202：已接受未处理，写入结果未知（不是「无法处理的响应」那种永久性协议错误——重试会得到定论）
        202 -> SyncIssueKind.ACCEPTED_PENDING
        // 408 / 423 / 429 / 5xx：稍后重试可能成功；423 Locked 与 424 Failed Dependency（207 成员状态）都是暂时性的
        408, 423, 424, 429, in 500..599 -> SyncIssueKind.SERVER
        else -> SyncIssueKind.PROTOCOL
    },
    httpStatus = code.takeIf { it in 100..599 },
)

internal fun syncIssue(phase: SyncPhase, error: Exception): SyncIssue {
    if (error is CancellationException) throw error
    if (error is SyncHttpException) return httpIssue(phase, error.status)
    if (error is SyncMemberRedirectException) return SyncIssue(phase, SyncIssueKind.MEMBER_REDIRECT)
    val causes = generateSequence<Throwable>(error) { it.cause }.take(16).toList()
    val kind = when {
        causes.any { it is SSLException } -> SyncIssueKind.CERTIFICATE
        causes.any { it is ProtocolException } -> SyncIssueKind.PROTOCOL
        causes.any { it is IOException } || error is CalDavException && error.kind == CalDavFailure.NETWORK -> SyncIssueKind.NETWORK
        error is CalDavException && error.kind == CalDavFailure.REDIRECT -> SyncIssueKind.MEMBER_REDIRECT
        error is CalDavException || error is SyncProtocolException -> SyncIssueKind.PROTOCOL
        else -> SyncIssueKind.STORAGE
    }
    return SyncIssue(phase, kind)
}

private val SAFE_PUSH_REASONS = SyncIssueKind.entries.map { SyncIssue(SyncPhase.PUSH, it).message }.toSet() + setOf(
    "无法确定目标路径", "目标路径不在服务器源内", "无法确定远端路径", "远端路径不在服务器源内",
    "原路径不在服务器源内", "无法确定要删除的远端路径", "远端同路径资源 UID 不一致/不可读",
    "远端日历不存在", "原日历资源无法删除", "原日历资源已被修改，请在冲突面板处理",
    "上次删除源副本的结果未能确认，此后源副本已被重建（ETag 已变）：为避免误删重建的副本，源副本未删除，请核对两个日历中的副本",
    "远端已被修改，请选择强制删除或恢复",
    // Round 30：迁移 / 清理门禁的固定拒绝文案（均只含固定原因，不含 URL / 凭据）
    "目标路径上已有本事件的其它版本",
    "迁入路径上已有本事件的其它版本",
    "迁入路径上资源的实例身份无法确认（时区无法解析）",
    "迁入路径上的资源与本行确认过的版本正文相同，但已不是本行确认的那一版（ETag 已变）：未覆盖、未删除源副本，请核对两个日历中的副本",
    "远端同路径资源的实例身份无法确认（时区无法解析）",
    "源副本删除后目标副本已被改动，请核对目标日历中的副本",
    "目标副本的实例身份无法确认，未确认迁移",
    "目标副本的实例身份无法确认，源副本未删除",
    "目标副本在源副本删除前已被改动，源副本未删除",
    "原日历资源的实例身份无法确认，源副本未删除",
    "迁移清理缺少获确认的目标版本，源副本未删除，请核对两个日历中的副本",
    "同批迁移的兄弟成员的目标副本已变化，源副本未删除",
    "原日历资源未提供强 ETag（协议缺失），无法带条件删除源副本；两个日历中的副本内容相同。服务器提供强 ETag 或手动删除源副本后，可点「清除错误并重试」完成清理",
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
