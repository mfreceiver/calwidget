package cn.vectory.calwidget.core.carddav

import java.io.StringReader
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import org.xml.sax.InputSource

/**
 * CardDAV 请求体构造与 REPORT 响应解析：XML 转义、三种请求体、`address-data` 原文保留（不 `trim()`）、
 * 404 / propsFailed / 畸形状态语义、multiget 分批（条数、字节预算、单条超大不死循环）。
 */
class CardDavXmlTest {

    // ---- 请求体 ----

    @Test
    fun `addressbook-query 请求体只请求 getetag`() {
        assertEquals("urn:ietf:params:xml:ns:carddav", NS_CARDDAV)
        val body = CardDavXml.addressBookQueryHrefEtagBody()
        assertEquals(
            """<?xml version="1.0" encoding="utf-8"?><d:addressbook-query xmlns:d="DAV:" xmlns:card="urn:ietf:params:xml:ns:carddav"><d:prop><d:getetag/></d:prop></d:addressbook-query>""",
            body,
        )
        val root = parseDocument(body)
        assertEquals("DAV:", root.namespaceURI)
        assertEquals("addressbook-query", root.localName)
        assertEquals(listOf("prop"), root.childElements().map { it.localName })
        assertEquals(1, root.find("DAV:", "getetag").size)
        assertTrue(root.find(NS_CARDDAV, "address-data").isEmpty())
    }

    @Test
    fun `multiget 请求体按顺序列出 href 并请求 getetag 与 address-data`() {
        val body = CardDavXml.addressBookMultigetBody(listOf("/ab/a.vcf", "/ab/b.vcf"))
        assertEquals(
            """<?xml version="1.0" encoding="utf-8"?><d:addressbook-multiget xmlns:d="DAV:" xmlns:card="urn:ietf:params:xml:ns:carddav"><d:prop><d:getetag/><card:address-data/></d:prop><d:href>/ab/a.vcf</d:href><d:href>/ab/b.vcf</d:href></d:addressbook-multiget>""",
            body,
        )
        val root = parseDocument(body)
        assertEquals("DAV:", root.namespaceURI)
        assertEquals("addressbook-multiget", root.localName)
        assertEquals(listOf("/ab/a.vcf", "/ab/b.vcf"), root.find("DAV:", "href").map { it.textContent })
        assertEquals(1, root.find("DAV:", "getetag").size)
        assertEquals(listOf(NS_CARDDAV), root.find(NS_CARDDAV, "address-data").map { it.namespaceURI })
    }

    @Test
    fun `multiget 请求体可省略 address-data 空列表不产生 href`() {
        val withoutData = CardDavXml.addressBookMultigetBody(listOf("/ab/a.vcf"), includeAddressData = false)
        assertEquals(
            """<?xml version="1.0" encoding="utf-8"?><d:addressbook-multiget xmlns:d="DAV:" xmlns:card="urn:ietf:params:xml:ns:carddav"><d:prop><d:getetag/></d:prop><d:href>/ab/a.vcf</d:href></d:addressbook-multiget>""",
            withoutData,
        )
        assertTrue(parseDocument(withoutData).find(NS_CARDDAV, "address-data").isEmpty())
        assertEquals(1, parseDocument(withoutData).find("DAV:", "getetag").size)

        val empty = CardDavXml.addressBookMultigetBody(emptyList())
        assertEquals(
            """<?xml version="1.0" encoding="utf-8"?><d:addressbook-multiget xmlns:d="DAV:" xmlns:card="urn:ietf:params:xml:ns:carddav"><d:prop><d:getetag/><card:address-data/></d:prop></d:addressbook-multiget>""",
            empty,
        )
        assertTrue(parseDocument(empty).find("DAV:", "href").isEmpty())
    }

    @Test
    fun `multiget 请求体对 href 做 XML 转义`() {
        val href = """/ab/Tom & "Jerry" <jr>'s?a=1&b=2.vcf"""
        val cjk = "/ab/张三.vcf"
        val body = CardDavXml.addressBookMultigetBody(listOf(href, cjk))
        assertTrue(body.contains("""<d:href>/ab/Tom &amp; &quot;Jerry&quot; &lt;jr&gt;&apos;s?a=1&amp;b=2.vcf</d:href>"""))
        assertTrue(body.contains("""<d:href>/ab/张三.vcf</d:href>"""))
        // 转义后仍是合法 XML，解析回来的文本与输入逐字相同
        assertEquals(listOf(href, cjk), parseDocument(body).find("DAV:", "href").map { it.textContent })
    }

    @Test
    fun `sync-collection 请求体携带 token 与 sync-level 并请求 getetag 与 address-data`() {
        val token = "http://radicale.example.com/ns/sync/42?x=1&y=2"
        val body = CardDavXml.syncCollectionBody(token)
        assertEquals(
            """<?xml version="1.0" encoding="utf-8"?><d:sync-collection xmlns:d="DAV:" xmlns:card="urn:ietf:params:xml:ns:carddav"><d:sync-token>http://radicale.example.com/ns/sync/42?x=1&amp;y=2</d:sync-token><d:sync-level>1</d:sync-level><d:prop><d:getetag/><card:address-data/></d:prop></d:sync-collection>""",
            body,
        )
        val root = parseDocument(body)
        assertEquals("DAV:", root.namespaceURI)
        assertEquals("sync-collection", root.localName)
        assertEquals(listOf(token), root.find("DAV:", "sync-token").map { it.textContent })
        assertEquals(listOf("1"), root.find("DAV:", "sync-level").map { it.textContent })
        assertEquals(1, root.find("DAV:", "getetag").size)
        assertEquals(listOf(NS_CARDDAV), root.find(NS_CARDDAV, "address-data").map { it.namespaceURI })
    }

    @Test
    fun `sync-collection 请求体在 token 为空时写出空 sync-token 元素`() {
        val expected = """<?xml version="1.0" encoding="utf-8"?><d:sync-collection xmlns:d="DAV:" xmlns:card="urn:ietf:params:xml:ns:carddav"><d:sync-token/><d:sync-level>1</d:sync-level><d:prop><d:getetag/><card:address-data/></d:prop></d:sync-collection>"""
        assertEquals(expected, CardDavXml.syncCollectionBody(null))
        assertEquals(expected, CardDavXml.syncCollectionBody(""))
        assertEquals(expected, CardDavXml.syncCollectionBody("   "))
        assertEquals(listOf(""), parseDocument(expected).find("DAV:", "sync-token").map { it.textContent })
    }

    // ---- 响应解析 ----

    private val multigetResponse = """<?xml version="1.0" encoding="utf-8"?>
<d:multistatus xmlns:d="DAV:" xmlns:card="urn:ietf:params:xml:ns:carddav">
  <d:response>
    <d:href>/ab/a.vcf</d:href>
    <d:propstat>
      <d:prop><d:getetag>"etag-a"</d:getetag><card:address-data>BEGIN:VCARD
VERSION:3.0
UID:a
END:VCARD
</card:address-data></d:prop>
      <d:status>HTTP/1.1 200 OK</d:status>
    </d:propstat>
    <d:propstat>
      <d:prop><d:getcontenttype/></d:prop>
      <d:status>HTTP/1.1 404 Not Found</d:status>
    </d:propstat>
  </d:response>
  <d:response>
    <d:href>/ab/b.vcf</d:href>
    <d:propstat>
      <d:prop><d:getetag>W/"etag-b"</d:getetag></d:prop>
      <d:status>HTTP/1.1 200 OK</d:status>
    </d:propstat>
  </d:response>
  <d:response>
    <d:href>/ab/missing.vcf</d:href>
    <d:status>HTTP/1.1 404 Not Found</d:status>
  </d:response>
</d:multistatus>"""

    @Test
    fun `multiget 响应逐条映射 href etag address-data 与状态`() {
        val report = CardDavXml.parseReport(multigetResponse)
        assertTrue(report.valid)
        assertNull(report.syncToken)
        assertEquals(3, report.items.size)

        val a = report.items[0]
        assertEquals("/ab/a.vcf", a.href)
        assertEquals("\"etag-a\"", a.etag) // 原文，未去引号
        assertEquals("BEGIN:VCARD\nVERSION:3.0\nUID:a\nEND:VCARD\n", a.rawAddressData)
        assertNull(a.statusCode)
        assertFalse(a.propsFailed)
        assertFalse(a.statusMalformed)

        val b = report.items[1] // addressbook-query 风格：只有 etag
        assertEquals("/ab/b.vcf", b.href)
        assertEquals("W/\"etag-b\"", b.etag) // 弱标签前缀原样保留
        assertNull(b.rawAddressData)
        assertFalse(b.propsFailed)

        val missing = report.items[2] // 成员级 404：资源状态，无 propstat
        assertEquals("/ab/missing.vcf", missing.href)
        assertEquals(404, missing.statusCode)
        assertNull(missing.etag)
        assertNull(missing.rawAddressData)
        assertFalse(missing.propsFailed)
        assertFalse(missing.statusMalformed)
    }

    @Test
    fun `address-data 保留前导空格与尾随换行 不做 trim`() {
        val xml = """<?xml version="1.0" encoding="utf-8"?>
<d:multistatus xmlns:d="DAV:" xmlns:card="urn:ietf:params:xml:ns:carddav"><d:response><d:href>/ab/a.vcf</d:href><d:propstat><d:prop><d:getetag>"e"</d:getetag><card:address-data>  BEGIN:VCARD
VERSION:3.0
FN:  Lead
END:VCARD
</card:address-data></d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response></d:multistatus>"""
        val raw = CardDavXml.parseReport(xml).items.single().rawAddressData
        assertNotNull(raw)
        assertEquals("  BEGIN:VCARD\nVERSION:3.0\nFN:  Lead\nEND:VCARD\n", raw)
        assertTrue(raw!!.startsWith("  BEGIN")) // 前导空格保留
        assertTrue(raw.endsWith("\n")) // 尾随换行保留
        assertNotEquals(raw.trim(), raw)
    }

    @Test
    fun `只含空白的 address-data 原样返回而非 null`() {
        val xml = "<?xml version=\"1.0\" encoding=\"utf-8\"?><d:multistatus xmlns:d=\"DAV:\" xmlns:card=\"urn:ietf:params:xml:ns:carddav\"><d:response><d:href>/ab/a.vcf</d:href><d:propstat><d:prop><card:address-data>   \n</card:address-data></d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response></d:multistatus>"
        assertEquals("   \n", CardDavXml.parseReport(xml).items.single().rawAddressData)
    }

    @Test
    fun `CDATA 与文本节点混排的 address-data 原样拼接`() {
        val xml = """<?xml version="1.0" encoding="utf-8"?><d:multistatus xmlns:d="DAV:" xmlns:card="urn:ietf:params:xml:ns:carddav"><d:response><d:href>/ab/a.vcf</d:href><d:propstat><d:prop><card:address-data>BEGIN:VCARD&#10;<![CDATA[END:VCARD
]]>  </card:address-data></d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response></d:multistatus>"""
        assertEquals("BEGIN:VCARD\nEND:VCARD\n  ", CardDavXml.parseReport(xml).items.single().rawAddressData)
    }

    @Test
    fun `address-data 中的 XML 实体被解码 但空白不变`() {
        val xml = """<?xml version="1.0" encoding="utf-8"?><d:multistatus xmlns:d="DAV:" xmlns:card="urn:ietf:params:xml:ns:carddav"><d:response><d:href>/ab/a.vcf</d:href><d:propstat><d:prop><card:address-data>  NOTE:a &lt; b &amp; c &gt; d &quot;e&quot;
</card:address-data></d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response></d:multistatus>"""
        assertEquals("  NOTE:a < b & c > d \"e\"\n", CardDavXml.parseReport(xml).items.single().rawAddressData)
    }

    @Test
    fun `address-data 的回车以字符引用给出时原样保留`() {
        val xml = """<?xml version="1.0" encoding="utf-8"?><d:multistatus xmlns:d="DAV:" xmlns:card="urn:ietf:params:xml:ns:carddav"><d:response><d:href>/ab/a.vcf</d:href><d:propstat><d:prop><card:address-data>BEGIN:VCARD&#13;&#10;END:VCARD&#13;&#10;</card:address-data></d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response></d:multistatus>"""
        assertEquals("BEGIN:VCARD\r\nEND:VCARD\r\n", CardDavXml.parseReport(xml).items.single().rawAddressData)
    }

    @Test
    fun `address-data 中的字面 CRLF 由 XML 处理器归一为 LF 换行归一须由 vCard 层完成`() {
        val xml = "<?xml version=\"1.0\" encoding=\"utf-8\"?><d:multistatus xmlns:d=\"DAV:\" xmlns:card=\"urn:ietf:params:xml:ns:carddav\"><d:response><d:href>/ab/a.vcf</d:href><d:propstat><d:prop><card:address-data>BEGIN:VCARD\r\nEND:VCARD\r\n</card:address-data></d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response></d:multistatus>"
        assertEquals("BEGIN:VCARD\nEND:VCARD\n", CardDavXml.parseReport(xml).items.single().rawAddressData)
    }

    @Test
    fun `address-data 无命名空间时也可读取 命名空间不符则视为缺失`() {
        val noNamespace = """<?xml version="1.0" encoding="utf-8"?><d:multistatus xmlns:d="DAV:" xmlns:card="urn:ietf:params:xml:ns:carddav"><d:response><d:href>/ab/a.vcf</d:href><d:propstat><d:prop><d:getetag>"e"</d:getetag><address-data>BEGIN:VCARD
END:VCARD
</address-data></d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response></d:multistatus>"""
        assertEquals("BEGIN:VCARD\nEND:VCARD\n", CardDavXml.parseReport(noNamespace).items.single().rawAddressData)

        val foreignNamespace = """<?xml version="1.0" encoding="utf-8"?><d:multistatus xmlns:d="DAV:" xmlns:x="http://example.com/ns/other"><d:response><d:href>/ab/a.vcf</d:href><d:propstat><d:prop><d:getetag>"e"</d:getetag><x:address-data>BEGIN:VCARD
</x:address-data></d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response></d:multistatus>"""
        val item = CardDavXml.parseReport(foreignNamespace).items.single()
        assertEquals("\"e\"", item.etag)
        assertNull(item.rawAddressData)
        assertFalse(item.propsFailed)
    }

    @Test
    fun `address-data 的 local name 大小写不敏感`() {
        val xml = """<?xml version="1.0" encoding="utf-8"?><d:multistatus xmlns:d="DAV:" xmlns:card="urn:ietf:params:xml:ns:carddav"><d:response><d:href>/ab/a.vcf</d:href><d:propstat><d:prop><card:Address-Data>BEGIN:VCARD
</card:Address-Data></d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response></d:multistatus>"""
        assertEquals("BEGIN:VCARD\n", CardDavXml.parseReport(xml).items.single().rawAddressData)
    }

    @Test
    fun `前缀未声明时退化为非命名空间解析 仍能读取 address-data`() {
        val xml = """<?xml version="1.0" encoding="utf-8"?><D:multistatus><D:response><D:href>/ab/a.vcf</D:href><D:propstat><D:prop><D:getetag>"e"</D:getetag><CR:address-data>BEGIN:VCARD
END:VCARD
</CR:address-data></D:prop><D:status>HTTP/1.1 200 OK</D:status></D:propstat></D:response></D:multistatus>"""
        val report = CardDavXml.parseReport(xml)
        assertTrue(report.valid)
        val item = report.items.single()
        assertEquals("/ab/a.vcf", item.href)
        assertEquals("\"e\"", item.etag)
        assertEquals("BEGIN:VCARD\nEND:VCARD\n", item.rawAddressData)
    }

    @Test
    fun `404 propstat 中的占位属性视为缺失 并标记 propsFailed`() {
        val xml = """<?xml version="1.0" encoding="utf-8"?><d:multistatus xmlns:d="DAV:" xmlns:card="urn:ietf:params:xml:ns:carddav"><d:response><d:href>/ab/a.vcf</d:href><d:propstat><d:prop><d:getetag/><card:address-data/></d:prop><d:status>HTTP/1.1 404 Not Found</d:status></d:propstat></d:response></d:multistatus>"""
        val item = CardDavXml.parseReport(xml).items.single()
        assertTrue(item.propsFailed)
        assertNull(item.etag)
        assertNull(item.rawAddressData)
        assertNull(item.statusCode)
        assertFalse(item.statusMalformed)
    }

    @Test
    fun `资源级状态行畸形时标记 statusMalformed`() {
        val xml = """<?xml version="1.0" encoding="utf-8"?><d:multistatus xmlns:d="DAV:" xmlns:card="urn:ietf:params:xml:ns:carddav"><d:response><d:href>/ab/a.vcf</d:href><d:status>HTTP/1.1 abc</d:status></d:response></d:multistatus>"""
        val item = CardDavXml.parseReport(xml).items.single()
        assertTrue(item.statusMalformed)
        assertNull(item.statusCode)
        assertNull(item.etag)
        assertNull(item.rawAddressData)
    }

    @Test
    fun `成功的 2xx propstat 中 address-data 为空元素时返回 null`() {
        val xml = """<?xml version="1.0" encoding="utf-8"?><d:multistatus xmlns:d="DAV:" xmlns:card="urn:ietf:params:xml:ns:carddav"><d:response><d:href>/ab/a.vcf</d:href><d:propstat><d:prop><d:getetag>"e"</d:getetag><card:address-data></card:address-data></d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response></d:multistatus>"""
        val item = CardDavXml.parseReport(xml).items.single()
        assertEquals("\"e\"", item.etag)
        assertNull(item.rawAddressData)
        assertFalse(item.propsFailed)
    }

    @Test
    fun `sync-collection 响应读取顶层 sync-token 与被删除条目`() {
        val xml = """<?xml version="1.0" encoding="utf-8"?>
<d:multistatus xmlns:d="DAV:" xmlns:card="urn:ietf:params:xml:ns:carddav">
  <d:response><d:href>/ab/a.vcf</d:href><d:propstat><d:prop><d:getetag>"e1"</d:getetag><card:address-data>BEGIN:VCARD
END:VCARD
</card:address-data></d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response>
  <d:response><d:href>/ab/gone.vcf</d:href><d:status>HTTP/1.1 404 Not Found</d:status></d:response>
  <d:sync-token>http://radicale.example.com/ns/sync/43</d:sync-token>
</d:multistatus>"""
        val report = CardDavXml.parseReport(xml)
        assertTrue(report.valid)
        assertEquals("http://radicale.example.com/ns/sync/43", report.syncToken)
        assertEquals(listOf("/ab/a.vcf", "/ab/gone.vcf"), report.items.map { it.href })
        assertEquals("BEGIN:VCARD\nEND:VCARD\n", report.items[0].rawAddressData)
        assertEquals(404, report.items[1].statusCode)
        assertNull(report.items[1].rawAddressData)
    }

    @Test
    fun `sync-token 写在 response 属性里时也能读到`() {
        val xml = """<?xml version="1.0" encoding="utf-8"?><d:multistatus xmlns:d="DAV:" xmlns:card="urn:ietf:params:xml:ns:carddav"><d:response><d:href>/ab/</d:href><d:propstat><d:prop><d:sync-token>  tok-in-prop  </d:sync-token></d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response></d:multistatus>"""
        assertEquals("tok-in-prop", CardDavXml.parseReport(xml).syncToken)
    }

    @Test
    fun `畸形与非 XML 输入返回 invalid 且不抛异常`() {
        val badInputs = listOf("", "   ", "not xml at all", "<html><body>oops</body></html>", """<d:multistatus xmlns:d="DAV:">""")
        for (bad in badInputs) {
            val report = CardDavXml.parseReport(bad)
            assertFalse(report.valid)
            assertTrue(report.items.isEmpty())
            assertNull(report.syncToken)
        }
    }

    @Test
    fun `缺少 href 的 response 被跳过 整体标记 invalid 且不采信 token`() {
        val xml = """<?xml version="1.0" encoding="utf-8"?><d:multistatus xmlns:d="DAV:" xmlns:card="urn:ietf:params:xml:ns:carddav"><d:response><d:href>/ab/a.vcf</d:href><d:propstat><d:prop><d:getetag>"e"</d:getetag></d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response><d:response><d:propstat><d:prop><d:getetag>"x"</d:getetag></d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response><d:sync-token>tok</d:sync-token></d:multistatus>"""
        val report = CardDavXml.parseReport(xml)
        assertFalse(report.valid)
        assertEquals(listOf("/ab/a.vcf"), report.items.map { it.href })
        assertNull(report.syncToken)
    }

    // ---- multiget 分批 ----

    @Test
    fun `splitMultigetBatches 按条数上限切分并保持顺序`() {
        val hrefs = (1..150).map { "/ab/$it.vcf" }
        val batches = CardDavXml.splitMultigetBatches(hrefs, maxItems = 60)
        assertEquals(listOf(60, 60, 30), batches.map { it.size })
        assertEquals(hrefs, batches.flatten())
        assertEquals(hrefs.take(60), batches[0])
        assertEquals(hrefs.drop(120), batches[2])
    }

    @Test
    fun `splitMultigetBatches 按预估字节预算切分`() {
        // 每条默认预估 2048 字节：512 KiB 预算恰好容纳 256 条，放宽条数上限后由字节预算决定批次
        val hrefs = (1..300).map { "/ab/$it.vcf" }
        val batches = CardDavXml.splitMultigetBatches(hrefs, maxItems = 1000)
        assertEquals(listOf(256, 44), batches.map { it.size })
        assertEquals(hrefs, batches.flatten())
    }

    @Test
    fun `splitMultigetBatches 默认参数下条数上限先生效`() {
        val hrefs = (1..100).map { "/ab/$it.vcf" }
        assertEquals(listOf(60, 40), CardDavXml.splitMultigetBatches(hrefs).map { it.size })
    }

    @Test
    fun `splitMultigetBatches 以自定义预估大小装满到预算边界`() {
        val sizes = mapOf("/a" to 60, "/b" to 40, "/c" to 1)
        val batches = CardDavXml.splitMultigetBatches(listOf("/a", "/b", "/c"), maxItems = 10, maxEstimatedBytes = 100, estimatedSizeByHref = { sizes.getValue(it) })
        assertEquals(listOf(listOf("/a", "/b"), listOf("/c")), batches)
    }

    @Test(timeout = 5_000)
    fun `splitMultigetBatches 单条超过预算时单独成批 不死循环`() {
        val sizes = mapOf("/small-1" to 30, "/huge" to 500, "/small-2" to 30, "/small-3" to 30)
        val batches = CardDavXml.splitMultigetBatches(listOf("/small-1", "/huge", "/small-2", "/small-3"), maxItems = 10, maxEstimatedBytes = 100, estimatedSizeByHref = { sizes.getValue(it) })
        assertEquals(listOf(listOf("/small-1"), listOf("/huge"), listOf("/small-2", "/small-3")), batches)
    }

    @Test(timeout = 5_000)
    fun `splitMultigetBatches 超大条目在开头或全部超大时同样各自成批`() {
        val batches = CardDavXml.splitMultigetBatches(listOf("/huge-1", "/small", "/huge-2"), maxItems = 10, maxEstimatedBytes = 100, estimatedSizeByHref = { if (it.startsWith("/huge")) 500 else 30 })
        assertEquals(listOf(listOf("/huge-1"), listOf("/small"), listOf("/huge-2")), batches)
        val allHuge = listOf("/h1", "/h2", "/h3")
        assertEquals(allHuge.map { listOf(it) }, CardDavXml.splitMultigetBatches(allHuge, maxItems = 10, maxEstimatedBytes = 100, estimatedSizeByHref = { 500 }))
    }

    @Test
    fun `splitMultigetBatches 预估大小不会因整数溢出而误并批`() {
        val batches = CardDavXml.splitMultigetBatches(listOf("/a", "/b", "/c"), maxItems = 10, maxEstimatedBytes = 100, estimatedSizeByHref = { if (it == "/c") 10 else Int.MAX_VALUE })
        assertEquals(listOf(listOf("/a"), listOf("/b"), listOf("/c")), batches)
    }

    @Test
    fun `splitMultigetBatches 处理空列表 单条与退化上限`() {
        assertEquals(emptyList<List<String>>(), CardDavXml.splitMultigetBatches(emptyList()))
        assertEquals(listOf(listOf("/only")), CardDavXml.splitMultigetBatches(listOf("/only")))
        val hrefs = listOf("/a", "/b", "/c")
        assertEquals(hrefs.map { listOf(it) }, CardDavXml.splitMultigetBatches(hrefs, maxItems = 0))
        assertEquals(hrefs.map { listOf(it) }, CardDavXml.splitMultigetBatches(hrefs, maxEstimatedBytes = 0))
        // 负的预估大小按 0 计：不丢弃、不崩，也不因负数缩小已累计的字节
        assertEquals(listOf(hrefs), CardDavXml.splitMultigetBatches(hrefs, maxEstimatedBytes = 0, estimatedSizeByHref = { -5 }))
    }

    @Test
    fun `splitMultigetBatches 对每个 href 恰好预估一次`() {
        val hrefs = (1..200).map { "/ab/$it.vcf" }
        var calls = 0
        val batches = CardDavXml.splitMultigetBatches(hrefs, estimatedSizeByHref = { calls++; 2048 })
        assertEquals(hrefs.size, calls)
        assertEquals(hrefs, batches.flatten())
    }

    // ---- DOM 辅助 ----

    private fun parseDocument(xml: String): Element =
        DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }.newDocumentBuilder().parse(InputSource(StringReader(xml))).documentElement

    private fun Element.childElements(): List<Element> {
        val result = ArrayList<Element>()
        for (i in 0 until childNodes.length) (childNodes.item(i) as? Element)?.let(result::add)
        return result
    }

    /** 全部后代（不含自身）中命名空间与 local name 精确匹配的元素，文档顺序。 */
    private fun Element.find(namespace: String, localName: String): List<Element> {
        val result = ArrayList<Element>()
        for (child in childElements()) {
            if (child.namespaceURI == namespace && child.localName == localName) result += child
            result += child.find(namespace, localName)
        }
        return result
    }
}
