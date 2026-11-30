package cn.vectory.calwidget.widget

import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 行槽位数按高度与行距整除（REQUIREMENTS §5：2×2 / 4×2 默认 3–4 条，纵向拉伸可扩展至 6–7 条）。 */
class AgendaWidgetTest {
    /** `SizeMode.Responsive` 里出现过的全部高度档位。 */
    private val bucketHeights = listOf(110.dp, 140.dp, 150.dp, 180.dp, 250.dp)

    @Test
    fun `最小档位至少 3 行`() {
        assertEquals(3, maxItemsFor(0.dp))
        assertEquals(3, maxItemsFor(110.dp))
    }

    @Test
    fun `默认高度 140–150dp 展示 4 行`() {
        assertEquals(4, maxItemsFor(140.dp))
        assertEquals(4, maxItemsFor(150.dp))
    }

    @Test
    fun `拉伸到 180dp 展示 6 行，220dp 起封顶 7 行`() {
        assertEquals(6, maxItemsFor(181.dp))
        assertEquals(7, maxItemsFor(220.dp))
        assertEquals(7, maxItemsFor(400.dp))
        assertEquals(AgendaWidget.MAX_ITEMS, 7)
    }

    @Test
    fun `各档位的内容高度不超过挂件高度（最小档位允许 3 行的下限溢出）`() {
        bucketHeights.forEach { height ->
            val slots = maxItemsFor(height)
            val content = VERTICAL_PAD * 2 + HEADER_HEIGHT + HEADER_GAP + ROW_HEIGHT * slots
            assertTrue("$height → $slots 行共 $content", content <= height || slots == 3)
        }
    }

    @Test
    fun `行距比此前紧凑且不小于表头下方的单行文字所需高度`() {
        assertTrue(ROW_HEIGHT < 26.dp)
        assertTrue(ROW_HEIGHT >= 20.dp)
        assertTrue(HEADER_GAP < 6.dp)
    }

    @Test
    fun `挂件提供 2x2 与 4x2 两个独立实例`() {
        assertNotNull(AgendaWidget.SMALL)
        assertNotNull(AgendaWidget.WIDE)
        assertEquals(listOf(AgendaWidget.Variant.SMALL, AgendaWidget.Variant.WIDE), AgendaWidget.Variant.entries)
    }
}
