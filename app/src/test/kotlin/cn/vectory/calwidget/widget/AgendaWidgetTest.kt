package cn.vectory.calwidget.widget

import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test

/** 固定条数按高度分档（REQUIREMENTS §5：2×2 / 4×2 默认 3–4 条，纵向拉伸可扩展至 6–7 条）。 */
class AgendaWidgetTest {
    @Test
    fun `2x2 与 4x2 默认高度展示 3 行`() {
        assertEquals(3, maxItemsFor(110.dp))
        assertEquals(3, maxItemsFor(140.dp))
    }

    @Test
    fun `拉伸到 150–180dp 展示 4 行`() {
        assertEquals(4, maxItemsFor(150.dp))
        assertEquals(4, maxItemsFor(180.dp))
    }

    @Test
    fun `继续拉高可扩展至 6–7 行`() {
        assertEquals(6, maxItemsFor(181.dp))
        assertEquals(6, maxItemsFor(220.dp))
        assertEquals(7, maxItemsFor(221.dp))
        assertEquals(7, maxItemsFor(400.dp))
        assertEquals(AgendaWidget.MAX_ITEMS, 7)
    }

    @Test
    fun `挂件提供 2x2 与 4x2 两个独立实例`() {
        assertNotNull(AgendaWidget.SMALL)
        assertNotNull(AgendaWidget.WIDE)
        assertEquals(listOf(AgendaWidget.Variant.SMALL, AgendaWidget.Variant.WIDE), AgendaWidget.Variant.entries)
    }
}
