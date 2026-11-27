package cn.vectory.calwidget.core.caldav

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Radicale 风格 multistatus（`D:`/`C:`/`CS:` 前缀）的解析：属性合并、状态行、缺失属性、畸形输入。 */
class DavXmlTest {

    private val radicaleListing = """<?xml version="1.0" encoding="utf-8"?>
<d:multistatus xmlns:d="DAV:" xmlns:c="urn:ietf:params:xml:ns:caldav" xmlns:cs="http://calendarserver.org/ns/" xmlns:ical="http://apple.com/ns/ical/">
  <d:response>
    <d:href>/user/calendars/</d:href>
    <d:propstat>
      <d:prop>
        <d:resourcetype><d:collection/></d:resourcetype>
        <d:displayname>user</d:displayname>
      </d:prop>
      <d:status>HTTP/1.1 200 OK</d:status>
    </d:propstat>
    <d:propstat>
      <d:prop><c:calendar-color/><cs:getctag/><d:sync-token/></d:prop>
      <d:status>HTTP/1.1 404 Not Found</d:status>
    </d:propstat>
  </d:response>
  <d:response>
    <d:href>/user/calendars/private/</d:href>
    <d:propstat>
      <d:prop>
        <d:resourcetype><d:collection/><c:calendar/></d:resourcetype>
        <d:displayname>  私人日程  </d:displayname>
        <c:calendar-color>#7fa7ffff</c:calendar-color>
        <cs:getctag>"ctag-1"</cs:getctag>
        <d:current-user-privilege-set>
          <d:privilege><d:read/><d:write/><d:write-content/><d:bind/><d:unbind/><d:all/></d:privilege>
        </d:current-user-privilege-set>
      </d:prop>
      <d:status>HTTP/1.1 200 OK</d:status>
    </d:propstat>
    <d:propstat>
      <d:prop><d:sync-token/><ical:calendar-color/></d:prop>
      <d:status>HTTP/1.1 404 Not Found</d:status>
    </d:propstat>
  </d:response>
  <d:response>
    <d:href>/user/calendars/shared/</d:href>
    <d:propstat>
      <d:prop>
        <d:resourcetype><d:collection/><c:calendar/></d:resourcetype>
        <d:displayname>共享</d:displayname>
        <ical:calendar-color>#FF8800</ical:calendar-color>
        <cs:getctag>http://radicale.example.com/ns/abc</cs:getctag>
        <d:sync-token>http://radicale.example.com/sync/42</d:sync-token>
        <d:current-user-privilege-set><d:privilege><d:read/><d:read-acl/></d:privilege></d:current-user-privilege-set>
      </d:prop>
      <d:status>HTTP/1.1 200 OK</d:status>
    </d:propstat>
  </d:response>
</d:multistatus>"""

    @Test
    fun `按文档顺序解析出全部 response`() {
        val ms = DavXml.parseMultistatus(radicaleListing)
        assertEquals(listOf("/user/calendars/", "/user/calendars/private/", "/user/calendars/shared/"), ms.responses.map { it.href })
    }

    @Test
    fun `first 精确匹配并容忍末尾斜杠差异`() {
        val ms = DavXml.parseMultistatus(radicaleListing)
        assertEquals("/user/calendars/private/", ms.first("/user/calendars/private/")?.href)
        assertEquals("/user/calendars/private/", ms.first("/user/calendars/private")?.href)
        assertNull(ms.first("/nope/"))
    }

    @Test
    fun `prop 按小写 local name 取属性且文本去空白`() {
        val ms = DavXml.parseMultistatus(radicaleListing)
        val private = ms.prop("/user/calendars/private/", "DisplayName")!!
        assertEquals("私人日程", private.text())
        assertEquals("displayname", private.name)
        assertEquals(DavXml.NS_DAV, private.namespace)
    }

    @Test
    fun `resourcetype 通过后代元素识别日历`() {
        val ms = DavXml.parseMultistatus(radicaleListing)
        assertFalse(ms.prop("/user/calendars/", "resourcetype")!!.hasDescendant(DavXml.NS_CALDAV, "calendar"))
        assertTrue(ms.prop("/user/calendars/private/", "resourcetype")!!.hasDescendant("calendar"))
        assertTrue(ms.prop("/user/calendars/shared/", "resourcetype")!!.hasDescendant("Collection"))
    }

    @Test
    fun `404 propstat 中的占位属性视为缺失`() {
        val ms = DavXml.parseMultistatus(radicaleListing)
        assertNull(ms.prop("/user/calendars/", "calendar-color"))
        assertNull(ms.prop("/user/calendars/", "getctag"))
        assertNull(ms.prop("/user/calendars/private/", "sync-token"))
        assertNull(ms.prop("/user/calendars/private/", "no-such-prop"))
        // 非 2xx propstat 仍保留在 propstats 中，可供调用方区分“缺失”与“无权限”
        assertEquals(listOf(200, 404), ms.first("/user/calendars/private/")!!.propstats.map { it.status })
    }

    @Test
    fun `颜色与 ctag 在任意已知命名空间下都可读取`() {
        val ms = DavXml.parseMultistatus(radicaleListing)
        assertEquals("#7fa7ffff", ms.prop("/user/calendars/private/", "calendar-color")!!.text())
        val apple = ms.prop("/user/calendars/shared/", "calendar-color")!!
        assertEquals("#FF8800", apple.text())
        assertEquals(DavXml.NS_APPLE_ICAL, apple.namespace)
        assertEquals("http://radicale.example.com/sync/42", ms.prop("/user/calendars/shared/", "sync-token")!!.text())
    }

    @Test
    fun `权限集合中的可写权限可被识别`() {
        val ms = DavXml.parseMultistatus(radicaleListing)
        val writable = ms.prop("/user/calendars/private/", "current-user-privilege-set")!!
        assertTrue(writable.hasDescendant("write"))
        assertTrue(writable.hasDescendant("write-content"))
        assertTrue(writable.hasDescendant("all"))
        val readOnly = ms.prop("/user/calendars/shared/", "current-user-privilege-set")!!
        assertFalse(readOnly.hasDescendant("write"))
        assertFalse(readOnly.hasDescendant("write-content"))
        assertFalse(readOnly.hasDescendant("all"))
        assertTrue(readOnly.hasDescendant("read"))
    }

    @Test
    fun `childText 读取嵌套 href`() {
        val xml = """<?xml version="1.0"?>
<d:multistatus xmlns:d="DAV:" xmlns:c="urn:ietf:params:xml:ns:caldav">
  <d:response>
    <d:href>/user/</d:href>
    <d:propstat>
      <d:prop>
        <d:current-user-principal><d:href> /user/ </d:href></d:current-user-principal>
        <c:calendar-home-set><d:href>/user/calendars/</d:href><d:href>/extra/calendars/</d:href></c:calendar-home-set>
      </d:prop>
      <d:status>HTTP/1.1 200 OK</d:status>
    </d:propstat>
  </d:response>
</d:multistatus>"""
        val response = DavXml.parseMultistatus(xml).first("/user/")!!
        assertEquals("/user/", response.prop("current-user-principal")!!.childText("href"))
        assertEquals("/user/calendars/", response.prop("calendar-home-set")!!.childText("href"))
        assertEquals(listOf("/user/calendars/", "/extra/calendars/"), response.prop("calendar-home-set")!!.childTexts("href"))
        assertNull(response.prop("current-user-principal")!!.childText("nope"))
    }

    @Test
    fun `resource 级 status 与 propstat 级 status 都能解析`() {
        val xml = """<?xml version="1.0"?>
<d:multistatus xmlns:d="DAV:">
  <d:response>
    <d:href>/cal/deleted.ics</d:href>
    <d:status>HTTP/1.1 404 Not Found</d:status>
  </d:response>
  <d:response>
    <d:href>/cal/</d:href>
    <d:propstat><d:prop><d:displayname>x</d:displayname></d:prop><d:status>HTTP/2 200</d:status></d:propstat>
  </d:response>
</d:multistatus>"""
        val ms = DavXml.parseMultistatus(xml)
        assertEquals(404, ms.first("/cal/deleted.ics")!!.status)
        assertNull(ms.first("/cal/")!!.status)
        assertEquals(200, ms.first("/cal/")!!.propstats.single().status)
    }

    @Test
    fun `statusFromLine 解析 HTTP 状态行`() {
        assertEquals(200, DavXml.statusFromLine("HTTP/1.1 200 OK"))
        assertEquals(404, DavXml.statusFromLine("HTTP/1.1 404 Not Found"))
        assertEquals(207, DavXml.statusFromLine("HTTP/2 207 Multi-Status"))
        assertEquals(403, DavXml.statusFromLine("403"))
        assertNull(DavXml.statusFromLine("garbage"))
        assertNull(DavXml.statusFromLine(null))
    }

    @Test
    fun `未知命名空间按 local name 容忍匹配`() {
        val xml = """<?xml version="1.0"?>
<x:multistatus xmlns:x="urn:example:dav-like" xmlns:cal="http://example.com/cal">
  <x:response>
    <x:href>/cal/</x:href>
    <x:propstat>
      <x:prop><x:resourcetype><cal:calendar/></x:resourcetype><cal:calendar-color>#123456</cal:calendar-color></x:prop>
      <x:status>HTTP/1.1 200 OK</x:status>
    </x:propstat>
  </x:response>
</x:multistatus>"""
        val response = DavXml.parseMultistatus(xml).first("/cal/")!!
        assertTrue(response.prop("resourcetype")!!.hasDescendant(DavXml.NS_CALDAV, "calendar"))
        assertEquals("#123456", response.prop("calendar-color")!!.text())
        // 命名空间已知但不同（CS 命名空间下的 calendar）不应被误判为 CalDAV calendar
        val mismatch = """<d:multistatus xmlns:d="DAV:" xmlns:cs="http://calendarserver.org/ns/"><d:response><d:href>/a/</d:href>
            <d:propstat><d:prop><d:resourcetype><cs:calendar/></d:resourcetype></d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat>
            </d:response></d:multistatus>"""
        assertFalse(DavXml.parseMultistatus(mismatch).first("/a/")!!.prop("resourcetype")!!.hasDescendant(DavXml.NS_CALDAV, "calendar"))
        assertTrue(DavXml.parseMultistatus(mismatch).first("/a/")!!.prop("resourcetype")!!.hasDescendant("calendar"))
    }

    @Test
    fun `前缀未声明时退化为非命名空间解析`() {
        // `C:` 前缀没有 xmlns 声明：命名空间感知解析会失败，必须退化为按 nodeName 取 local name
        val xml = """<?xml version="1.0"?>
<D:multistatus xmlns:D="DAV:">
  <D:response>
    <D:href>/cal/</D:href>
    <D:propstat><D:prop><D:resourcetype><D:collection/><C:calendar/></D:resourcetype></D:prop><D:status>HTTP/1.1 200 OK</D:status></D:propstat>
    <D:propstat><D:prop><C:calendar-color>#ABC</C:calendar-color></D:prop><D:status>HTTP/1.1 200 OK</D:status></D:propstat>
  </D:response>
</D:multistatus>"""
        val response = DavXml.parseMultistatus(xml).first("/cal/")!!
        assertTrue(response.prop("resourcetype")!!.hasDescendant("calendar"))
        assertEquals("#ABC", response.prop("calendar-color")!!.text())
    }

    @Test
    fun `同名属性以首个非空者为准`() {
        val xml = """<?xml version="1.0"?>
<d:multistatus xmlns:d="DAV:" xmlns:c="urn:ietf:params:xml:ns:caldav" xmlns:ical="http://apple.com/ns/ical/">
  <d:response>
    <d:href>/cal/</d:href>
    <d:propstat><d:prop><c:calendar-color/><d:displayname>  </d:displayname></d:prop><d:status>HTTP/1.1 404 Not Found</d:status></d:propstat>
    <d:propstat><d:prop><ical:calendar-color>#010203</ical:calendar-color></d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat>
  </d:response>
</d:multistatus>"""
        val response = DavXml.parseMultistatus(xml).first("/cal/")!!
        assertEquals("#010203", response.prop("calendar-color")!!.text())
        assertNull(response.prop("displayname"))
    }

    @Test
    fun `畸形与非 XML 输入返回空而不抛异常`() {
        assertTrue(DavXml.parseMultistatus("").responses.isEmpty())
        assertTrue(DavXml.parseMultistatus("   ").responses.isEmpty())
        assertTrue(DavXml.parseMultistatus("<html><body>login</body></html>").responses.isEmpty())
        assertTrue(DavXml.parseMultistatus("<d:multistatus xmlns:d=\"DAV:\"><d:response><d:href>/a/").responses.isEmpty())
        assertTrue(DavXml.parseMultistatus("not xml at all").responses.isEmpty())
    }

    @Test
    fun `缺少 href 的 response 被跳过 其余保留`() {
        val xml = """<?xml version="1.0"?>
<d:multistatus xmlns:d="DAV:">
  <d:response><d:propstat><d:prop><d:displayname>x</d:displayname></d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response>
  <d:response><d:href>/keep/</d:href><d:propstat><d:prop><d:displayname>y</d:displayname></d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response>
</d:multistatus>"""
        val ms = DavXml.parseMultistatus(xml)
        assertEquals(listOf("/keep/"), ms.responses.map { it.href })
        assertNotNull(ms.prop("/keep/", "displayname"))
    }

    @Test
    fun `propstat 缺少 status 时按 200 处理`() {
        val xml = """<d:multistatus xmlns:d="DAV:"><d:response><d:href>/a/</d:href>
            <d:propstat><d:prop><d:displayname>no status</d:displayname></d:prop></d:propstat></d:response></d:multistatus>"""
        val response = DavXml.parseMultistatus(xml).first("/a/")!!
        assertEquals(200, response.propstats.single().status)
        assertEquals("no status", response.prop("displayname")!!.text())
    }

    @Test
    fun `外部实体不会被展开`() {
        val xml = """<?xml version="1.0"?>
<!DOCTYPE d:multistatus [<!ENTITY xxe SYSTEM "file:///etc/passwd">]>
<d:multistatus xmlns:d="DAV:">
  <d:response><d:href>/a/</d:href>
    <d:propstat><d:prop><d:displayname>&xxe;</d:displayname></d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat>
  </d:response>
</d:multistatus>"""
        val ms = DavXml.parseMultistatus(xml)
        val name = ms.prop("/a/", "displayname")?.text()
        assertFalse(name?.contains("root:") == true)
    }

    @Test
    fun `BOM 与 CDATA 文本`() {
        val xml = "\uFEFF<?xml version=\"1.0\"?><d:multistatus xmlns:d=\"DAV:\"><d:response><d:href>/a/</d:href>" +
            "<d:propstat><d:prop><d:displayname><![CDATA[日历 <b>&</b>]]></d:displayname></d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response></d:multistatus>"
        assertEquals("日历 <b>&</b>", DavXml.parseMultistatus(xml).prop("/a/", "displayname")?.text())
    }
}
