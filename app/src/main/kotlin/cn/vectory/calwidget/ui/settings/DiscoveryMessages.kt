package cn.vectory.calwidget.ui.settings

import cn.vectory.calwidget.core.caldav.CalendarDiscovery
import cn.vectory.calwidget.core.caldav.DiscoveryFailure
import cn.vectory.calwidget.core.caldav.DiscoveryOutcome
import cn.vectory.calwidget.core.caldav.DiscoveryResult
import kotlinx.coroutines.CancellationException

/**
 * 「测试连接并发现日历」结果 → 中文诊断文案（docs/REQUIREMENTS.md §2：连通 / 鉴权 / 证书 / 路径四类诊断）。
 * 诊断只使用失败类别及结构化的 HTTP 状态码。
 */
object DiscoveryMessages {
    fun describe(failure: DiscoveryFailure, @Suppress("UNUSED_PARAMETER") detail: String): String = when (failure) {
        DiscoveryFailure.NETWORK -> "无法连接服务器"
        DiscoveryFailure.TLS -> "证书或 TLS 握手失败"
        DiscoveryFailure.AUTH -> "服务器拒绝验证账户"
        DiscoveryFailure.NOT_FOUND -> "路径不存在，请检查服务器地址"
        DiscoveryFailure.PATH -> "服务器上未找到 CalDAV 日历集合"
        DiscoveryFailure.PARSE -> "服务器响应无法解析"
        DiscoveryFailure.NO_CALENDARS -> "账户下没有可用的日历"
    }

    fun describe(failure: DiscoveryOutcome.Failure): String =
        if (failure.unsafeRedirect) "服务器的跨源或降级重定向已被拒绝"
        else describe(failure.failure, "") + (failure.httpStatus?.takeIf { it in 100..599 }?.let { "（HTTP $it）" } ?: "")

    /** 「已连接，服务器上还没有日历/清单」：鉴权与路径都正确，只是家目录里没有集合；账户可以保存。 */
    const val CONNECTED_NO_LISTS = "连接成功，服务器上还没有日历或清单"

    fun describe(outcome: DiscoveryOutcome): String = when (outcome) {
        is DiscoveryOutcome.Failure -> describe(outcome)
        is DiscoveryOutcome.Connected -> CONNECTED_NO_LISTS
        is DiscoveryOutcome.Success -> "连接成功，发现 ${outcome.result.calendars.size} 个日历"
    }

    /** 发现成功（含「已连接尚无清单」）时可供保存的发现结果；失败或尚未发现为 null。 */
    fun resultOf(outcome: DiscoveryOutcome?): DiscoveryResult? = when (outcome) {
        is DiscoveryOutcome.Connected -> outcome.result
        is DiscoveryOutcome.Success -> outcome.result
        is DiscoveryOutcome.Failure, null -> null
    }
}

/**
 * 设置页共用的发现入口：实现内部已把网络/协议错误映射为 [DiscoveryOutcome.Failure]，
 * 这里兜底捕获意外异常（视为路径类诊断），并保持协程取消语义。
 */
internal suspend fun CalendarDiscovery.discoverSafely(serverUrl: String, username: String, password: String): DiscoveryOutcome = try {
    discover(serverUrl, username, password)
} catch (e: CancellationException) {
    throw e
} catch (e: Exception) {
    DiscoveryOutcome.Failure(DiscoveryFailure.PATH, "发现日历时发生内部错误")
}
