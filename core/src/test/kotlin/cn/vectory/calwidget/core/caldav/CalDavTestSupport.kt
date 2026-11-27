package cn.vectory.calwidget.core.caldav

import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate

/** CalDAV 测试共用：自签名 HTTPS MockWebServer 与 multistatus 片段构造器。 */

/** 自签名 HTTPS MockWebServer（SAN：localhost / 127.0.0.1 / ::1），可 [use] 自动关闭。 */
class SecureMockWebServer private constructor(
    val server: MockWebServer,
    private val clientCertificates: HandshakeCertificates,
) : AutoCloseable {

    fun url(path: String): String = server.url(path).toString()

    /** 信任该证书且允许自动重定向的客户端（用于验证 [OkHttpCalDavClient] 会强制关闭自动重定向）。 */
    fun trustingHttpClient(): OkHttpClient = OkHttpClient.Builder()
        .sslSocketFactory(clientCertificates.sslSocketFactory(), clientCertificates.trustManager)
        .followRedirects(true)
        .build()

    override fun close() = server.shutdown()

    companion object {
        fun start(): SecureMockWebServer {
            val certificate = HeldCertificate.Builder()
                .addSubjectAlternativeName("localhost")
                .addSubjectAlternativeName("127.0.0.1")
                .addSubjectAlternativeName("::1")
                .build()
            val serverCertificates = HandshakeCertificates.Builder().heldCertificate(certificate).build()
            val clientCertificates = HandshakeCertificates.Builder().addTrustedCertificate(certificate.certificate).build()
            val server = MockWebServer()
            server.useHttps(serverCertificates.sslSocketFactory(), false)
            server.start()
            return SecureMockWebServer(server, clientCertificates)
        }
    }
}

internal fun davMultistatus(vararg responses: String): String = """<?xml version="1.0" encoding="utf-8"?>
<d:multistatus xmlns:d="DAV:" xmlns:c="urn:ietf:params:xml:ns:caldav" xmlns:cs="http://calendarserver.org/ns/" xmlns:ical="http://apple.com/ns/ical/">
${responses.joinToString("\n")}
</d:multistatus>"""

/** 一个全部属性 200 的 `D:response`；[props] 为 `D:prop` 的原始内容。 */
internal fun davResponse(href: String, vararg props: String): String =
    """<d:response><d:href>$href</d:href><d:propstat><d:prop>${props.joinToString("")}</d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response>"""

/** 普通集合（非日历）。 */
internal fun davCollection(href: String, displayName: String? = null): String =
    davResponse(href, "<d:resourcetype><d:collection/></d:resourcetype>", displayName?.let { "<d:displayname>$it</d:displayname>" } ?: "")

/** 日历集合；[colorNs] 可为 `c`（CalDAV）或 `ical`（Apple）。 */
internal fun davCalendar(
    href: String,
    displayName: String? = null,
    color: String? = null,
    colorNs: String = "c",
    writable: Boolean = true,
    ctag: String? = null,
    syncToken: String? = null,
): String = davResponse(
    href,
    "<d:resourcetype><d:collection/><c:calendar/></d:resourcetype>",
    displayName?.let { "<d:displayname>$it</d:displayname>" } ?: "",
    color?.let { "<$colorNs:calendar-color>$it</$colorNs:calendar-color>" } ?: "",
    ctag?.let { "<cs:getctag>$it</cs:getctag>" } ?: "",
    syncToken?.let { "<d:sync-token>$it</d:sync-token>" } ?: "",
    if (writable) {
        "<d:current-user-privilege-set><d:privilege><d:read/><d:write/><d:write-content/><d:bind/><d:unbind/></d:privilege></d:current-user-privilege-set>"
    } else {
        "<d:current-user-privilege-set><d:privilege><d:read/><d:read-acl/></d:privilege></d:current-user-privilege-set>"
    },
)

internal fun mockXml(status: Int = 207, body: String): MockResponse = MockResponse().setResponseCode(status).setBody(body)
