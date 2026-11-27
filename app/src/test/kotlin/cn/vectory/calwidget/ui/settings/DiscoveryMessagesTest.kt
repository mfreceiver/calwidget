package cn.vectory.calwidget.ui.settings

import cn.vectory.calwidget.core.caldav.DiscoveredCalendar
import cn.vectory.calwidget.core.caldav.DiscoveryFailure
import cn.vectory.calwidget.core.caldav.DiscoveryOutcome
import cn.vectory.calwidget.core.caldav.DiscoveryResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DiscoveryMessagesTest {

    private fun failure(failure: DiscoveryFailure, detail: String = "") = DiscoveryOutcome.Failure(failure, detail)

    @Test
    fun `网络错误附带 detail`() {
        assertEquals("无法连接服务器：UnknownHost", DiscoveryMessages.describe(failure(DiscoveryFailure.NETWORK, "UnknownHost")))
    }

    @Test
    fun `TLS 错误附带 detail`() {
        assertEquals("证书或 TLS 握手失败：SSLHandshakeException", DiscoveryMessages.describe(failure(DiscoveryFailure.TLS, "SSLHandshakeException")))
    }

    @Test
    fun `鉴权错误不暴露 detail`() {
        assertEquals("用户名或密码错误（HTTP 401/403）", DiscoveryMessages.describe(failure(DiscoveryFailure.AUTH, "HTTP 401")))
    }

    @Test
    fun `404 提示检查地址并在有 detail 时附带`() {
        assertEquals("路径不存在：请检查服务器地址", DiscoveryMessages.describe(failure(DiscoveryFailure.NOT_FOUND, "")))
        assertEquals("路径不存在：请检查服务器地址（HTTP 404）", DiscoveryMessages.describe(failure(DiscoveryFailure.NOT_FOUND, "HTTP 404")))
    }

    @Test
    fun `路径 解析 无日历三类诊断`() {
        assertEquals("服务器上未找到 CalDAV 日历集合：depth 1", DiscoveryMessages.describe(failure(DiscoveryFailure.PATH, "depth 1")))
        assertEquals("服务器响应无法解析：XML", DiscoveryMessages.describe(failure(DiscoveryFailure.PARSE, "XML")))
        assertEquals("账户下没有可用的日历", DiscoveryMessages.describe(failure(DiscoveryFailure.NO_CALENDARS, "ignored")))
    }

    @Test
    fun `成功结果给出日历数量`() {
        val result = DiscoveryResult(null, "/home/", listOf(calendar("/a/"), calendar("/b/")), DiscoveryResult.Route.WELL_KNOWN_CHAIN)
        assertEquals("连接成功，发现 2 个日历", DiscoveryMessages.describe(DiscoveryOutcome.Success(result)))
    }

    @Test
    fun `每类失败都有非空中文文案`() {
        DiscoveryFailure.entries.forEach { failureType ->
            val text = DiscoveryMessages.describe(failure(failureType, "x"))
            assertTrue(failureType.name, text.isNotBlank())
        }
    }

    private fun calendar(href: String) = DiscoveredCalendar(href, "日历", null, null, null, true)
}
