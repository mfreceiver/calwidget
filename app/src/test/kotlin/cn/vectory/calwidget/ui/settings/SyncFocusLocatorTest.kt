package cn.vectory.calwidget.ui.settings

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import cn.vectory.calwidget.ui.navigation.Routes

/** 同步页定位只消耗一次，且要等状态已加载、目标完成布局（契约 §6；sol 第 2 轮 P2-7）。 */
class SyncFocusLocatorTest {

    @Test
    fun `仅通讯录诊断深链默认展开诊断`() {
        assertTrue(shouldExpandContactDiagnostics(Routes.FOCUS_CONTACT_DIAGNOSTICS))
        assertFalse(shouldExpandContactDiagnostics(Routes.FOCUS_CONTACTS))
        assertFalse(shouldExpandContactDiagnostics(null))
    }

    @Test
    fun `未带定位参数进入时永不定位`() {
        val locator = SyncFocusLocator(requested = false)
        assertFalse(locator.isPending)
        assertFalse(locator.consume(stateLoaded = true, targetLaidOut = true))
        assertFalse(locator.consume(stateLoaded = true, targetLaidOut = true))
    }

    @Test
    fun `状态未加载时不得消耗定位请求`() {
        val locator = SyncFocusLocator(requested = true)
        // 首帧：本地同步状态还没读到，冲突数未知，目标行可能尚未挂载
        assertFalse(locator.consume(stateLoaded = false, targetLaidOut = true))
        assertTrue(locator.isPending)
        // 状态到达、目标已布局 → 定位并消耗
        assertTrue(locator.consume(stateLoaded = true, targetLaidOut = true))
        assertFalse(locator.isPending)
        // 从子页返回 / 重组：不再滚动
        assertFalse(locator.consume(stateLoaded = true, targetLaidOut = true))
    }

    @Test
    fun `目标尚未完成布局时不得消耗定位请求`() {
        val locator = SyncFocusLocator(requested = true)
        assertTrue(locator.consume(stateLoaded = true, targetLaidOut = false).not())
        assertTrue(locator.isPending)
        assertTrue(locator.consume(stateLoaded = true, targetLaidOut = true))
        assertEquals(false, locator.consume(stateLoaded = true, targetLaidOut = true))
    }

    @Test
    fun `每个 focus 实例独立定位一次`() {
        val first = SyncFocusLocator(requested = true)
        val second = SyncFocusLocator(requested = true)
        assertTrue(first.consume(stateLoaded = true, targetLaidOut = true))
        assertTrue(second.consume(stateLoaded = true, targetLaidOut = true))
        assertFalse(first.consume(stateLoaded = true, targetLaidOut = true))
        assertFalse(second.consume(stateLoaded = true, targetLaidOut = true))
    }
}
