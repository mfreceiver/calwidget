package cn.vectory.calwidget.widget

import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 挂件列表：7 天内全部展示、挂件内滚动（REQUIREMENTS §5）；行 id 稳定，刷新后不串行。 */
class AgendaWidgetTest {
    /** 分钟对齐的时间戳：1_700_000_040_000 ms = 28333334 分钟整。 */
    private val minuteAligned = 1_700_000_040_000L

    @Test
    fun `同一实例的行 id 稳定且非负`() {
        val id = rowItemId("evt-1", minuteAligned + 123L)
        assertEquals(id, rowItemId("evt-1", minuteAligned + 123L))
        assertTrue(id >= 0)
        // 同一分钟内视为同一实例
        assertEquals(id, rowItemId("evt-1", minuteAligned + 59_999L))
    }

    @Test
    fun `不同事件或不同实例的行 id 不同`() {
        val base = minuteAligned
        assertTrue(rowItemId("evt-1", base) != rowItemId("evt-2", base))
        assertTrue(rowItemId("evt-1", base) != rowItemId("evt-1", base + 60_000L))
        // 负哈希（"aaaaaa".hashCode() == -1425372064）也不会把符号位带进 id
        assertTrue(rowItemId("aaaaaa", base) >= 0)
    }

    @Test
    fun `行距紧凑且不小于表头下方的单行文字所需高度`() {
        assertTrue(ROW_HEIGHT < 26.dp)
        assertTrue(ROW_HEIGHT >= 20.dp)
        assertTrue(HEADER_GAP < 6.dp)
    }

    @Test
    fun `投影上限只是 RemoteViews 包体护栏，远高于 7 天内的正常日程数`() {
        assertTrue(WidgetAgendaLoader.MAX_ROWS >= 100)
        assertEquals(7L, WidgetAgendaLoader.WINDOW_DAYS)
    }

    @Test
    fun `挂件提供 2x2 与 4x2 两个独立实例`() {
        assertNotNull(AgendaWidget.SMALL)
        assertNotNull(AgendaWidget.WIDE)
        assertEquals(listOf(AgendaWidget.Variant.SMALL, AgendaWidget.Variant.WIDE), AgendaWidget.Variant.entries)
    }
}
