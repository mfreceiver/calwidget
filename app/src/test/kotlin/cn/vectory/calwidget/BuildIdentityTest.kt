package cn.vectory.calwidget

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 构建产物的身份信息（包名后缀、版本）与 AGENTS.md §1 及发版规则一致。 */
class BuildIdentityTest {

    @Test
    fun `debug 构建包名带 debug 后缀`() {
        assertEquals("cn.vectory.calwidget.debug", BuildConfig.APPLICATION_ID)
        assertEquals("debug", BuildConfig.BUILD_TYPE)
    }

    @Test
    fun `版本号为严格语义化版本且 versionCode 等于公式值`() {
        val match = Regex("""^(\d+)\.(\d+)\.(\d+)$""").matchEntire(BuildConfig.VERSION_NAME)
        assertTrue(
            "versionName 应为严格 X.Y.Z 语义化版本，实际为 ${BuildConfig.VERSION_NAME}",
            match != null,
        )
        val (major, minor, patch) = match!!.destructured
        // 发版脚本不镜像公式，产物 manifest 即真值；这里用测试侧独立复算校验接线是否正确。
        val expectedCode = major.toInt() * 10_000 + minor.toInt() * 100 + patch.toInt()
        assertEquals(expectedCode, BuildConfig.VERSION_CODE)
    }

    @Test
    fun `debug 构建标记为可调试`() {
        assertTrue(BuildConfig.DEBUG)
    }
}
