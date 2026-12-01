package cn.vectory.calwidget.widget

import cn.vectory.calwidget.core.domain.WidgetAgendaProjector
import cn.vectory.calwidget.core.series.DateRange
import cn.vectory.calwidget.core.series.DefaultOccurrenceIdCodec
import cn.vectory.calwidget.core.series.InstantRange
import cn.vectory.calwidget.core.series.OccurrenceId
import cn.vectory.calwidget.core.series.RecurrenceSlot
import cn.vectory.calwidget.core.series.SeriesKey
import cn.vectory.calwidget.fixtures.agenda
import cn.vectory.calwidget.fixtures.occurrence
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/** 挂件行的纯展示逻辑：稳定且唯一的行 id；2×2 角标 / 4×2 胶囊按规格折算（REQUIREMENTS §5）。 */
class AgendaWidgetTest {
    private val start = Instant.parse("2026-03-01T11:00:00Z")

    private fun row(
        uid: String = "evt-1",
        slot: RecurrenceSlot = RecurrenceSlot.ExactInstant(start),
        title: String = "周会",
        color: String = "#2F6BFF",
        ongoing: Boolean = false,
        dayOffset: Int = 0,
        timeText: String = "14:00",
        dateText: String = "",
    ) = AgendaRow(
        OccurrenceId.Recurring(SeriesKey("cal", uid), slot), title, color, timeText,
        ongoing, dayOffset, dateText, start.plusSeconds(3600),
    )

    @Test
    fun `同一宿主工厂刷新换序保留实例的稳定行号`() {
        val ids = AgendaRowIds()
        val a = row("a")
        val b = row("b")
        val alone = ids.snapshot(listOf(a), AgendaVariant.SMALL).single()
        val batch = ids.snapshot(listOf(a, b), AgendaVariant.SMALL)
        val reversed = ids.snapshot(listOf(b, a), AgendaVariant.SMALL)
        assertEquals(alone, batch[0])
        assertEquals(batch.reversed(), reversed)
        assertNotEquals(batch[0].itemId, batch[1].itemId)
    }

    @Test
    fun `跳日里的相邻全天实例以民用日期区分 id`() {
        val date = LocalDate.of(2011, 12, 30)
        val a = row(slot = RecurrenceSlot.CivilDate(date))
        val b = row(slot = RecurrenceSlot.CivilDate(date.plusDays(1)))
        val timed = row(slot = RecurrenceSlot.ExactInstant(Instant.ofEpochSecond(date.toEpochDay())))
        val snapshot = AgendaRowIds().snapshot(listOf(a, b, timed), AgendaVariant.SMALL)
        assertEquals(3, snapshot.map { it.itemId }.toSet().size)
        assertEquals(listOf(a.id, b.id, timed.id), snapshot.map { DefaultOccurrenceIdCodec.decode(it.token) })
    }

    @Test
    fun `两个实例改到同一最终时刻时行 id 仍按原始身份区分`() {
        val rdate = row()
        val moved = row(slot = RecurrenceSlot.ExactInstant(start.minusSeconds(3600)))
        val rows = AgendaRowIds().snapshot(listOf(rdate, moved), AgendaVariant.SMALL)
        assertNotEquals(rows[0].itemId, rows[1].itemId)
    }

    @Test
    fun `String hashCode 碰撞的两个事件同起点时行号仍不同`() {
        assertEquals("Aa".hashCode(), "BB".hashCode())
        val rows = AgendaRowIds().snapshot(listOf(row("Aa"), row("BB")), AgendaVariant.SMALL)
        assertNotEquals(rows[0].itemId, rows[1].itemId)
    }

    @Test
    fun `分配冲突环绕且移出窗口后仍保留`() {
        val ids = AgendaRowIds { Long.MAX_VALUE }
        val aa = row("Aa")
        val bb = row("BB")
        val pair = ids.snapshot(listOf(bb, aa), AgendaVariant.SMALL)
        assertEquals(listOf(0L, Long.MAX_VALUE), pair.map { it.itemId })
        assertEquals(pair[1], ids.snapshot(listOf(aa), AgendaVariant.SMALL).single())
        assertEquals(pair.reversed(), ids.snapshot(listOf(aa, bb), AgendaVariant.SMALL))
        ids.clear()
        assertEquals(Long.MAX_VALUE, ids.snapshot(listOf(bb), AgendaVariant.SMALL).single().itemId)
    }

    @Test
    fun `同一事件的秒级实例使用各自的行号`() {
        val rows = AgendaRowIds().snapshot(listOf(row(), row(slot = RecurrenceSlot.ExactInstant(start.plusSeconds(1)))), AgendaVariant.SMALL)
        assertNotEquals(rows[0].itemId, rows[1].itemId)
    }

    @Test
    fun `挂件投影生成进行中和未来日程的时间与日期标签`() {
        val zone = ZoneId.of("Asia/Taipei")
        val today = LocalDate.of(2026, 12, 31)
        val yesterday = today.minusDays(1)
        val tomorrow = today.plusDays(1)
        val later = today.plusDays(2)
        fun at(day: LocalDate, hour: Int, minute: Int = 0) = day.atTime(hour, minute).atZone(zone).toInstant()
        val now = at(today, 10)
        val read = agenda(listOf(
            occurrence("当日定时", InstantRange(at(today, 9, 30), at(today, 11))),
            occurrence("跨夜定时", InstantRange(at(yesterday, 22), at(today, 11))),
            occurrence("跨日全天", DateRange(yesterday, later)),
            occurrence("未来全天", DateRange(tomorrow, later)),
            occurrence("未来定时", InstantRange(at(later, 14, 30), at(later, 15))),
        ))

        val rows = WidgetAgendaProjector.projectAll(now, zone, read).rows
            .map { AgendaRow.from(it, now, today, zone) }
        assertEquals(5, rows.size)
        val byTitle = rows.associateBy { it.title }

        fun assertRow(title: String, timeText: String, ongoing: Boolean, dayOffset: Int, dateText: String) {
            val row = byTitle.getValue(title)
            assertEquals(title, timeText, row.timeText)
            assertEquals(title, ongoing, row.ongoing)
            assertEquals(title, dayOffset, row.dayOffsetDays)
            assertEquals(title, dateText, row.dateText)
            for (variant in AgendaVariant.entries) {
                val display = variant.display(row)
                assertEquals("$title $variant", timeText, display.timeText)
                assertEquals("$title $variant", ongoing, display.ongoing)
            }
        }

        assertRow("当日定时", "09:30", true, 0, "今天")
        assertRow("跨夜定时", "进行中", true, 0, "今天")
        assertRow("跨日全天", "全天", true, 0, "今天")
        assertRow("未来全天", "全天", false, 1, "明天")
        assertRow("未来定时", "14:30", false, 2, "1月2日")
    }

    @Test
    fun `2x2 只给未来日期加角标，今天没有`() {
        assertNull(AgendaVariant.SMALL.display(row(dayOffset = 0)).badge)
        assertEquals("+1", AgendaVariant.SMALL.display(row(dayOffset = 1)).badge)
        assertEquals("+6", AgendaVariant.SMALL.display(row(dayOffset = 6)).badge)
        assertNull(AgendaVariant.SMALL.display(row(dayOffset = 2)).capsule)
    }

    @Test
    fun `4x2 每行都有日期胶囊，今天用今天配色`() {
        val today = AgendaVariant.WIDE.display(row(dayOffset = 0))
        assertEquals("今天", today.capsule)
        assertTrue(today.capsuleToday)
        assertNull(today.badge)

        val later = AgendaVariant.WIDE.display(row(dayOffset = 3, dateText = "12月4日"))
        assertEquals("12月4日", later.capsule)
        assertFalse(later.capsuleToday)
        assertNull(later.badge)
    }

    @Test
    fun `宽卡日期文案缺失时回退到 今天 或 +N`() {
        assertEquals("今天", AgendaVariant.WIDE.display(row(dayOffset = 0, dateText = "")).capsule)
        assertEquals("+3", AgendaVariant.WIDE.display(row(dayOffset = 3, dateText = "")).capsule)
    }

    @Test
    fun `标题、色点颜色与时间按约定折算`() {
        val d = AgendaVariant.SMALL.display(row(title = "  ", color = "#D93025", ongoing = true))
        assertEquals("(无标题)", d.title)
        assertEquals(0xFFD93025L, d.dotArgb)
        assertTrue(d.ongoing)
        assertEquals("14:00", d.timeText)
    }
}

/** 资源基线：行距 / 表头间距的紧凑度是需求的一部分，XML 迁移后用资源断言保留原覆盖。 */
class WidgetDimensTest {
    @Test
    fun `挂件尺寸资源保持紧凑基线`() {
        val xml = java.io.File("src/main/res/values/dimens.xml").readText()
        fun dimen(name: String) = Regex("name=\"$name\">([0-9.]+)dp<").find(xml)!!.groupValues[1]
        assertEquals("21", dimen("widget_row_height"))
        assertEquals("4", dimen("widget_header_gap"))
        assertEquals("26", dimen("widget_header_height"))
    }
}
