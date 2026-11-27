package cn.vectory.calwidget.ui.settings

import cn.vectory.calwidget.core.caldav.CalendarDiscovery
import cn.vectory.calwidget.core.caldav.DiscoveredCalendar
import cn.vectory.calwidget.core.caldav.DiscoveryFailure
import cn.vectory.calwidget.core.caldav.DiscoveryOutcome
import kotlinx.coroutines.CancellationException

/**
 * 「测试连接并发现日历」结果 → 中文诊断文案（docs/REQUIREMENTS.md §2：连通 / 鉴权 / 证书 / 路径四类诊断）。
 * 纯 Kotlin；[detail] 由 core 产生，不含凭据。
 */
object DiscoveryMessages {
    fun describe(failure: DiscoveryFailure, detail: String): String = when (failure) {
        DiscoveryFailure.NETWORK -> "无法连接服务器：$detail"
        DiscoveryFailure.TLS -> "证书或 TLS 握手失败：$detail"
        DiscoveryFailure.AUTH -> "用户名或密码错误（HTTP 401/403）"
        DiscoveryFailure.NOT_FOUND -> "路径不存在：请检查服务器地址" + detail.takeIf { it.isNotBlank() }?.let { "（$it）" }.orEmpty()
        DiscoveryFailure.PATH -> "服务器上未找到 CalDAV 日历集合：$detail"
        DiscoveryFailure.PARSE -> "服务器响应无法解析：$detail"
        DiscoveryFailure.NO_CALENDARS -> "账户下没有可用的日历"
    }

    fun describe(outcome: DiscoveryOutcome): String = when (outcome) {
        is DiscoveryOutcome.Failure -> describe(outcome.failure, outcome.detail)
        is DiscoveryOutcome.Success -> "连接成功，发现 ${outcome.result.calendars.size} 个日历"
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
    DiscoveryOutcome.Failure(DiscoveryFailure.PATH, "发现日历时发生内部错误：${e.message ?: e.javaClass.simpleName}")
}
