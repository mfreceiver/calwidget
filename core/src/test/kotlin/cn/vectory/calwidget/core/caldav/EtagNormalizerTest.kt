package cn.vectory.calwidget.core.caldav

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** ETag 三种书写形式（`"abc"`、`W/"abc"`、`abc`）统一归一化，弱校验前缀不参与比较。 */
class EtagNormalizerTest {

    @Test
    fun `强 ETag 去掉引号`() {
        assertEquals("abc", EtagNormalizer.normalize("\"abc\""))
    }

    @Test
    fun `弱 ETag 去掉 W 前缀与引号`() {
        assertEquals("abc", EtagNormalizer.normalize("W/\"abc\""))
        assertEquals("abc", EtagNormalizer.normalize("w/\"abc\""))
    }

    @Test
    fun `无引号与首尾空白`() {
        assertEquals("abc", EtagNormalizer.normalize("  abc\t"))
        assertEquals("a b", EtagNormalizer.normalize("\"a b\""))
    }

    @Test
    fun `空值返回 null`() {
        assertNull(EtagNormalizer.normalize(null))
        assertNull(EtagNormalizer.normalize(""))
        assertNull(EtagNormalizer.normalize("   "))
        assertNull(EtagNormalizer.normalize("\"\""))
        assertNull(EtagNormalizer.normalize("W/\"\""))
    }

    @Test
    fun `isWeak 只识别 W 前缀`() {
        assertTrue(EtagNormalizer.isWeak("W/\"abc\""))
        assertTrue(EtagNormalizer.isWeak(" w/\"abc\""))
        assertFalse(EtagNormalizer.isWeak("\"abc\""))
        assertFalse(EtagNormalizer.isWeak(null))
        assertFalse(EtagNormalizer.isWeak("abc"))
    }

    @Test
    fun `If-Match 头始终使用带引号的强形式`() {
        // 弱 ETag 不能用于 If-Match（Round 27 P2 / Round 28）：只声称「语义等价」，拿不到强标签就不得条件写入
        assertNull(EtagNormalizer.ifMatchHeader("W/\"abc\""))
        // 强 ETag 的不透明值本身以 W/ 开头：只要不是 W/"…" 这种弱写法，就是强标签
        assertEquals("\"W/x\"", EtagNormalizer.ifMatchHeader("W/x"))
        assertEquals("\"W/x\"", EtagNormalizer.ifMatchHeader("\"W/x\""))
        assertEquals("W/x", EtagNormalizer.forStorage("\"W/x\""))
        assertNull(EtagNormalizer.ifMatchHeader("W/\"W/x\""))
        assertEquals("\"abc\"", EtagNormalizer.ifMatchHeader("abc"))
        assertEquals("\"a-b_c\"", EtagNormalizer.ifMatchHeader("\"a-b_c\""))
        assertNull(EtagNormalizer.ifMatchHeader(null))
        assertNull(EtagNormalizer.ifMatchHeader(""))
    }

    @Test
    fun `same 比较归一化后的令牌`() {
        assertTrue(EtagNormalizer.same("W/\"abc\"", "\"abc\""))
        assertTrue(EtagNormalizer.same("abc", "W/\"abc\""))
        assertFalse(EtagNormalizer.same("\"abc\"", "\"abd\""))
        assertFalse(EtagNormalizer.same(null, "\"abc\""))
        assertFalse(EtagNormalizer.same("\"abc\"", null))
    }

    @Test
    fun `包含 W 斜杠前缀的强 ETag 归一化严格幂等`() {
        val normalized = EtagNormalizer.normalize("\"W/W/\"")
        assertEquals("W/W/", normalized)
        assertEquals("W/W/", EtagNormalizer.normalize(normalized))
        assertEquals("\"W/W/\"", EtagNormalizer.ifMatchHeader(normalized))
        assertEquals("\"W/\"", EtagNormalizer.ifMatchHeader("\"W/\""))
        assertFalse(EtagNormalizer.isWeak("\"W/W/\""))
    }
}
