package cn.vectory.calwidget.core.caldav

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** href 规范化：相对 / 绝对同源 / 未编码中文 → origin-relative 已编码路径；跨源与带查询串的一律拒绝。 */
class HrefNormalizerTest {

    private val server = "http://dav.local:5232/user/"

    @Test
    fun `绝对路径保持原样`() {
        assertEquals("/user/calendars/work/", HrefNormalizer.canonicalize("/user/calendars/work/", server))
    }

    @Test
    fun `相对路径按服务器 URL 解析`() {
        assertEquals("/user/calendars/", HrefNormalizer.canonicalize("calendars/", server))
        assertEquals("/user/calendars/work/", HrefNormalizer.canonicalize("calendars/work/", server))
        assertEquals("/other/", HrefNormalizer.canonicalize("/../other/", server))
    }

    @Test
    fun `绝对同源 URL 退化为路径`() {
        assertEquals("/user/calendars/", HrefNormalizer.canonicalize("http://dav.local:5232/user/calendars/", server))
        assertEquals("/x/", HrefNormalizer.canonicalize("http://DAV.LOCAL:5232/x/", server))
    }

    @Test
    fun `默认端口与大小写不影响同源判断`() {
        assertEquals("/a/", HrefNormalizer.canonicalize("http://dav.local/a/", "http://dav.local:80/"))
        assertEquals("/a/", HrefNormalizer.canonicalize("https://dav.local/a/", "https://dav.local:443/"))
    }

    @Test
    fun `跨源绝对 URL 返回 null`() {
        assertNull(HrefNormalizer.canonicalize("http://other.local/user/", server))
        assertNull(HrefNormalizer.canonicalize("http://dav.local:80/user/", server))
        assertNull(HrefNormalizer.canonicalize("https://dav.local:5232/user/", server))
        assertNull(HrefNormalizer.canonicalize("//other.local/user/", server))
    }

    @Test
    fun `带查询串或片段返回 null`() {
        assertNull(HrefNormalizer.canonicalize("/user/calendars/?depth=1", server))
        assertNull(HrefNormalizer.canonicalize("/user/#cal", server))
    }

    @Test
    fun `未编码中文被百分号编码`() {
        assertEquals("/user/calendars/%E5%B7%A5%E4%BD%9C/", HrefNormalizer.canonicalize("/user/calendars/工作/", server))
        assertEquals(
            "/cal/%E5%B7%A5%E4%BD%9C/a.ics",
            HrefNormalizer.canonicalize("http://dav.local:5232/cal/工作/a.ics", server),
        )
    }

    @Test
    fun `已编码的 href 保持编码形式`() {
        assertEquals("/cal/%E5%B7%A5%E4%BD%9C/", HrefNormalizer.canonicalize("/cal/%E5%B7%A5%E4%BD%9C/", server))
    }

    @Test
    fun `点段被规范化`() {
        assertEquals("/b/", HrefNormalizer.canonicalize("/a/../b/", server))
        assertEquals("/a/b/", HrefNormalizer.canonicalize("/a/./b/", server))
        assertEquals("/b", HrefNormalizer.canonicalize("/../b", server))
        assertEquals("/a/b/", HrefNormalizer.canonicalize("../b/", "http://dav.local/a/c/"))
    }

    @Test
    fun `首尾空白被裁剪`() {
        assertEquals("/user/", HrefNormalizer.canonicalize("  /user/\n", server))
    }

    @Test
    fun `非法输入返回 null`() {
        assertNull(HrefNormalizer.canonicalize(null, server))
        assertNull(HrefNormalizer.canonicalize("", server))
        assertNull(HrefNormalizer.canonicalize("   ", server))
        assertNull(HrefNormalizer.canonicalize("/user/", "not a url"))
    }

    @Test
    fun `decoded 解码百分号且不把加号当作空格`() {
        assertEquals("/user/calendars/工作/", HrefNormalizer.decoded("/user/calendars/%E5%B7%A5%E4%BD%9C/"))
        assertEquals("/a+b/", HrefNormalizer.decoded("/a+b/"))
        assertEquals("/%zz/", HrefNormalizer.decoded("/%zz/"))
    }

    @Test
    fun `toUrl 以服务器 URL 为基准拼接`() {
        assertEquals("http://dav.local:5232/user/calendars/", HrefNormalizer.toUrl(server, "/user/calendars/"))
        assertEquals("http://dav.local:5232/x/", HrefNormalizer.toUrl("http://dav.local:5232/a/", "/x/"))
        assertNull(HrefNormalizer.toUrl("bad", "/x/"))
    }

    @Test
    fun `same 仅在两者相等且非空时为真`() {
        assertTrue(HrefNormalizer.same("/a/", "/a/"))
        assertFalse(HrefNormalizer.same("/a/", "/a"))
        assertFalse(HrefNormalizer.same(null, null))
        assertFalse(HrefNormalizer.same("/a/", null))
    }

    @Test
    fun `集合地址不能当服务器 URL 解析`() {
        // 回归：持久化的 remoteUrl 是相对路径，曾把它误传给 canonicalize 当 serverUrl → 必然 null → 「所属清单路径无效」
        assertNull(HrefNormalizer.canonicalize("/tester/mixed/", "/tester/mixed/"))
        assertNull(HrefNormalizer.canonicalizeSegmentPath("/tester/mixed/", "/tester/mixed/", "uid.ics"))
    }

    @Test
    fun `collectionResourcePath 直接以集合目录拼接单段文件名`() {
        assertEquals("/tester/mixed/uid.ics", HrefNormalizer.collectionResourcePath("/tester/mixed/", "uid.ics"))
        assertEquals("/tester/mixed/uid.ics", HrefNormalizer.collectionResourcePath("/tester/mixed", "uid.ics"))
        assertEquals("/tester/mixed/uid.ics", HrefNormalizer.collectionResourcePath("  /tester/mixed/  ", "uid.ics"))
    }

    @Test
    fun `collectionResourcePath 对文件名做 RFC 3986 编码并保持集合目录原样`() {
        assertEquals(
            "/cal/%E5%B7%A5%E4%BD%9C/a%20b%3Fc.ics",
            HrefNormalizer.collectionResourcePath("/cal/%E5%B7%A5%E4%BD%9C/", "a b?c.ics"),
        )
        assertEquals("/cal/x.ics", HrefNormalizer.collectionResourcePath("/cal/../cal/", "x.ics"))
    }

    @Test
    fun `collectionResourcePath 拒绝空目录与非根相对路径`() {
        assertNull(HrefNormalizer.collectionResourcePath("", "uid.ics"))
        assertNull(HrefNormalizer.collectionResourcePath("   ", "uid.ics"))
        assertNull(HrefNormalizer.collectionResourcePath("tester/mixed/", "uid.ics"))
    }
}
