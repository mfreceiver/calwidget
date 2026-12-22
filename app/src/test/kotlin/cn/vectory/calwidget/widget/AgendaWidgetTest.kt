package cn.vectory.calwidget.widget

import cn.vectory.calwidget.R
import cn.vectory.calwidget.core.domain.WidgetAgendaProjector
import cn.vectory.calwidget.core.model.CalendarColor
import cn.vectory.calwidget.core.series.Completeness
import cn.vectory.calwidget.core.series.DateRange
import cn.vectory.calwidget.core.series.DefaultOccurrenceIdCodec
import cn.vectory.calwidget.core.series.InstantRange
import cn.vectory.calwidget.core.series.OccurrenceId
import cn.vectory.calwidget.core.series.RecurrenceSlot
import cn.vectory.calwidget.core.series.SeriesKey
import cn.vectory.calwidget.core.series.StopReason
import cn.vectory.calwidget.core.storage.AgendaRead
import cn.vectory.calwidget.fixtures.agenda
import cn.vectory.calwidget.fixtures.occurrence
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import javax.xml.parsers.DocumentBuilderFactory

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
        OccurrenceId.Recurring(SeriesKey("cal", uid), slot), title, CalendarColor.parseArgb(color), timeText,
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
        val lastDay = today.plusDays(6)
        fun at(day: LocalDate, hour: Int, minute: Int = 0) = day.atTime(hour, minute).atZone(zone).toInstant()
        val now = at(today, 10)
        val read = agenda(listOf(
            occurrence("当日定时", InstantRange(at(today, 9, 30), at(today, 11))),
            occurrence("今天稍后", InstantRange(at(today, 14), at(today, 15))),
            occurrence("跨夜定时", InstantRange(at(yesterday, 22), at(today, 11))),
            occurrence("跨日全天", DateRange(yesterday, later)),
            occurrence("单日全天", DateRange(today, tomorrow)),
            occurrence("明天定时", InstantRange(at(tomorrow, 14, 30), at(tomorrow, 15))),
            occurrence("未来全天", DateRange(tomorrow, later)),
            occurrence("未来定时", InstantRange(at(later, 14, 30), at(later, 15))),
            occurrence("第六天全天", DateRange(lastDay, lastDay.plusDays(1))),
            occurrence("窗口结束", InstantRange(at(lastDay.plusDays(1), 0), at(lastDay.plusDays(1), 1))),
            occurrence("已结束", InstantRange(at(today, 9), now)),
        ))

        val rows = WidgetAgendaProjector.projectAll(now, zone, read).rows
            .map { AgendaRow.from(it, now, today, zone) }
        assertEquals(9, rows.size)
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
                assertEquals("$title $variant", 0xFFE8552FL, display.dotArgb)
                val expectedDate = if (variant == AgendaVariant.WIDE) dateText else "+$dayOffset".takeIf { dayOffset > 0 }
                val expectedStyle = when (variant) {
                    AgendaVariant.SMALL -> if (dayOffset == 0) AgendaDateStyle.NONE else AgendaDateStyle.BADGE
                    AgendaVariant.WIDE -> if (dayOffset == 0) AgendaDateStyle.TODAY else AgendaDateStyle.DAY
                }
                assertEquals("$title $variant", expectedDate, display.dateText)
                assertEquals("$title $variant", expectedStyle, display.dateStyle)
            }
        }

        assertRow("当日定时", "09:30", true, 0, "今天")
        assertRow("今天稍后", "14:00", false, 0, "今天")
        assertRow("跨夜定时", "进行中", true, 0, "今天")
        assertRow("跨日全天", "全天", true, 0, "今天")
        assertRow("单日全天", "全天", false, 0, "今天")
        assertRow("明天定时", "14:30", false, 1, "明天")
        assertRow("未来全天", "全天", false, 1, "明天")
        assertRow("未来定时", "14:30", false, 2, "1月2日")
        assertRow("第六天全天", "全天", false, 6, "1月6日")
    }

    @Test
    fun `2x2 只给未来日期加角标，今天没有`() {
        assertNull(AgendaVariant.SMALL.display(row(dayOffset = 0)).dateText)
        assertEquals(AgendaDateStyle.NONE, AgendaVariant.SMALL.display(row(dayOffset = 0)).dateStyle)
        for (day in 1..6) {
            val display = AgendaVariant.SMALL.display(row(dayOffset = day))
            assertEquals("+$day", display.dateText)
            assertEquals(AgendaDateStyle.BADGE, display.dateStyle)
        }
    }

    @Test
    fun `4x2 每行都有日期胶囊，今天用今天配色`() {
        val today = AgendaVariant.WIDE.display(row(dayOffset = 0))
        assertEquals("今天", today.dateText)
        assertEquals(AgendaDateStyle.TODAY, today.dateStyle)

        val later = AgendaVariant.WIDE.display(row(dayOffset = 3, dateText = "12月4日"))
        assertEquals("12月4日", later.dateText)
        assertEquals(AgendaDateStyle.DAY, later.dateStyle)
    }

    @Test
    fun `宽卡日期文案缺失时回退到 今天 或 +N`() {
        assertEquals("今天", AgendaVariant.WIDE.display(row(dayOffset = 0, dateText = "")).dateText)
        assertEquals("+3", AgendaVariant.WIDE.display(row(dayOffset = 3, dateText = "")).dateText)
    }

    @Test
    fun `标题、色点颜色与时间按约定折算`() {
        val d = AgendaVariant.SMALL.display(row(title = "  ", color = "#D93025", ongoing = true))
        assertEquals("(无标题)", d.title)
        assertEquals(0xFFD93025L, d.dotArgb)
        assertTrue(d.ongoing)
        assertEquals("14:00", d.timeText)
    }

    @Test
    fun `同名跨日历行按实例绑定色点与点击 token 换序改色仍保留行号`() {
        val zone = ZoneId.of("UTC")
        val today = LocalDate.of(2026, 3, 1)
        val span = InstantRange(start, start.plusSeconds(3600))
        fun id(calendarId: String) = OccurrenceId.Single(SeriesKey(calendarId, "same-uid"))
        val occurrences = listOf("work", "home", "hidden").map { calendarId ->
            occurrence(calendarId, span, title = "同名日程", id = id(calendarId))
        }
        val read = agenda(occurrences).let {
            it.copy(calendars = mapOf(
                "work" to it.calendars.getValue("work").copy(remoteColor = "#FF0000"),
                "home" to it.calendars.getValue("home").copy(remoteColor = "#18A45C", localColor = "无效"),
                "hidden" to it.calendars.getValue("hidden").copy(isVisible = false),
            ))
        }
        fun rows(input: AgendaRead) =
            WidgetAgendaProjector.projectAll(start, zone, input).rows.map { AgendaRow.from(it, start, today, zone) }
        val ids = AgendaRowIds()
        val first = ids.snapshot(rows(read), AgendaVariant.SMALL)
        assertEquals(2, first.size)
        val firstById = first.associateBy { DefaultOccurrenceIdCodec.decode(it.token) }
        assertEquals(0xFFFF0000L, firstById.getValue(id("work")).display.dotArgb)
        assertEquals(0xFF18A45CL, firstById.getValue(id("home")).display.dotArgb)
        val changed = read.copy(calendars = read.calendars +
            ("work" to read.calendars.getValue("work").copy(localColor = "#808E4EC6")))
        val next = ids.snapshot(rows(changed).reversed(), AgendaVariant.SMALL)
        assertEquals(first.map { it.itemId }.reversed(), next.map { it.itemId })
        assertEquals(first.map { it.token }.reversed(), next.map { it.token })
        assertEquals(0x808E4EC6L, next.single { DefaultOccurrenceIdCodec.decode(it.token) == id("work") }.display.dotArgb)
        assertEquals(0xFF18A45CL, next.single { DefaultOccurrenceIdCodec.decode(it.token) == id("home") }.display.dotArgb)
        assertEquals(0xFFFF0000L, firstById.getValue(id("work")).display.dotArgb)
    }

    @Test
    fun `部分结果保留已投影行且无行时不会变成七天空态`() {
        val zone = ZoneId.of("UTC")
        val partial = Completeness.Partial(setOf(StopReason.STEPS))
        val empty = WidgetAgendaProjector.projectAll(start, zone, agenda())
        val pending = WidgetAgendaProjector.projectAll(start, zone, agenda(completeness = partial))
        val withRow = WidgetAgendaProjector.projectAll(start, zone,
            agenda(listOf(occurrence("已加载", InstantRange(start, start.plusSeconds(60)))), partial))
        assertTrue(empty.isEmpty)
        assertEquals(WidgetAgendaProjector.EMPTY_TEXT, empty.statusText)
        assertFalse(pending.isEmpty)
        assertEquals(WidgetAgendaProjector.PARTIAL_TEXT, pending.statusText)
        assertEquals(WidgetAgendaProjector.PARTIAL_TEXT, withRow.statusText)
        assertEquals("已加载", withRow.rows.single().occurrence.effective.summary)
    }

    @Test
    fun `复用行切换样式及越界空行时覆盖全部标签`() {
        val labels = mutableMapOf<Int, String?>()
        val ids = AgendaRowIds()
        fun bind(snapshot: List<AgendaSnapshotRow>, position: Int) {
            bindAgendaLabels(snapshot.getOrNull(position)?.display) { id, text -> labels[id] = text }
            assertEquals(5, labels.size)
        }
        val today = row(ongoing = true, timeText = "进行中")
        val future = row(uid = "future", dayOffset = 6, dateText = "12月31日", timeText = "全天")
        val wide = ids.snapshot(listOf(today, future), AgendaVariant.WIDE)
        bind(wide, 0)
        assertEquals(mapOf(R.id.widget_row_capsule_today to "今天", R.id.widget_row_time_ongoing to "进行中"),
            labels.filterValues { it != null })
        bind(wide, 1)
        assertEquals(mapOf(R.id.widget_row_capsule_day to "12月31日", R.id.widget_row_time to "全天"),
            labels.filterValues { it != null })
        val small = ids.snapshot(listOf(future, today), AgendaVariant.SMALL)
        bind(small, 0)
        assertEquals(mapOf(R.id.widget_row_badge to "+6", R.id.widget_row_time to "全天"),
            labels.filterValues { it != null })
        bind(small, 2)
        assertTrue(labels.values.all { it == null })
        bind(small, 1)
        assertEquals(mapOf(R.id.widget_row_time_ongoing to "进行中"), labels.filterValues { it != null })
    }
}

/** 资源基线：行距 / 表头间距的紧凑度是需求的一部分，XML 迁移后用资源断言保留原覆盖。 */
class WidgetDimensTest {
    private val res = File("src/main/res")

    @Test
    fun `挂件尺寸资源保持紧凑基线`() {
        val sizes = xml("values/dimens.xml").children.associate { it.getAttribute("name") to it.textContent }
        fun dp(name: String) = sizes.getValue("widget_$name").removeSuffix("dp").toInt()
        assertEquals(21, dp("row_height"))
        assertEquals(4, dp("header_gap"))
        assertEquals(26, dp("header_height"))
        assertEquals(40, dp("time_width"))
        assertEquals(7, dp("dot_size"))
        assertEquals("9dp", sizes["widget_label_min_text_size"])
        assertEquals("11sp", sizes["widget_date_text_size"])
        assertEquals("12sp", sizes["widget_time_text_size"])
        assertEquals(22, dp("date_width_small"))
        assertEquals(66, dp("date_width_wide"))
        assertEquals(2, dp("column_gap_small"))
        assertEquals(4, dp("column_gap_wide"))
        for ((variant, minWidth, padding) in listOf(Triple("small", 110, 6), Triple("wide", 180, 14))) {
            val paddingName = "padding_horizontal" + if (variant == "small") "_small" else ""
            assertEquals(padding, dp(paddingName))
            val reserved = 2 * dp(paddingName) + dp("dot_size") + dp("title_margin_start_$variant") +
                dp("title_margin_end_$variant") + dp("date_width_$variant") + dp("column_gap_$variant") + dp("time_width")
            assertEquals(22, minWidth - reserved)
        }
        assertEquals("@dimen/widget_row_height", xml("layout/widget_agenda_item_loading.xml").attr("layout_height"))
        val header = xml("layout/widget_agenda_header.xml")
        assertEquals("wrap_content", header.attr("layout_height"))
        assertEquals("@dimen/widget_header_height", header.attr("minHeight"))
        for (name in listOf("todo", "fusion")) {
            val item = xml("layout/widget_${name}_item.xml")
            assertEquals("wrap_content", item.attr("layout_height"))
            assertEquals("@dimen/widget_row_height", item.attr("minHeight"))
        }
    }

    @Test
    fun `运行时与静态预览共用固定栏宽对齐和字号资源`() {
        val runtime = xml("layout/widget_agenda_item.xml")
        verifyRow(runtime, "small")
        val (dot, _, date, time) = runtime.children
        assertEquals("", dot.attr("src"))
        assertEquals("", dot.attr("tint"))
        assertEquals("fitCenter", dot.attr("scaleType"))
        assertEquals("@+id/widget_row_date_column", date.attr("id"))
        assertEquals("@+id/widget_row_time_column", time.attr("id"))
        assertEquals(3, date.children.size)
        assertEquals(2, time.children.size)
        assertTrue((date.children + time.children).all { it.attr("visibility") == "gone" })

        for (variant in listOf("small", "wide")) {
            val preview = xml("layout/widget_preview_$variant.xml")
            val content = preview.children.single()
            val padding = "@dimen/widget_padding_horizontal" + if (variant == "small") "_small" else ""
            assertEquals(padding, content.attr("paddingStart"))
            assertEquals(padding, content.attr("paddingEnd"))
            val samples = content.children.last().children
            assertEquals(3, samples.size)
            samples.forEach { verifyRow(it, variant) }
            val dates = samples.flatMap { it.children[2].children }.map { it.attr("text") }
            assertEquals(if (variant == "small") listOf("+1") else listOf("今天", "明天", "12月31日"), dates)
            val times = samples.map { it.children[3].children.single().attr("text") }
            assertTrue(times.containsAll(listOf("全天", "10:30", "进行中")))
        }
    }

    @Test
    fun `主题文字和胶囊引用日夜两套颜色资源`() {
        val usedColors = mutableSetOf("widget_background")
        for (layout in listOf("agenda_item", "preview_small", "preview_wide")) {
            fun collect(view: Element) {
                view.attr("textColor").takeIf { it.startsWith("@color/") }?.let { usedColors += it.substringAfter('/') }
                val background = view.attr("background")
                if (background in listOf("@drawable/widget_badge", "@drawable/widget_capsule", "@drawable/widget_capsule_today")) {
                    val solid = xml(background.replace("@", "") + ".xml").children.single { it.tagName == "solid" }
                    usedColors += solid.attr("color").substringAfter("@color/")
                }
                view.children.forEach(::collect)
            }
            collect(xml("layout/widget_$layout.xml"))
        }
        for (folder in listOf("values", "values-night")) {
            val palette = xml("$folder/colors.xml").children.map { it.getAttribute("name") }.toSet()
            assertTrue("$folder 缺少 ${usedColors - palette}", palette.containsAll(usedColors))
        }
    }

    private fun verifyRow(row: Element, variant: String) {
        assertEquals("LinearLayout", row.tagName)
        assertEquals("horizontal", row.attr("orientation"))
        assertEquals("wrap_content", row.attr("layout_height"))
        assertEquals("@dimen/widget_row_height", row.attr("minHeight"))
        assertEquals(listOf("ImageView", "TextView", "FrameLayout", "FrameLayout"), row.children.map { it.tagName })
        val (dot, title, date, time) = row.children
        assertEquals("@dimen/widget_dot_size", dot.attr("layout_width"))
        assertEquals("@dimen/widget_dot_size", dot.attr("layout_height"))
        assertEquals("0dp", title.attr("layout_width"))
        assertEquals("1", title.attr("layout_weight"))
        assertEquals("1", title.attr("maxLines"))
        assertEquals("end", title.attr("ellipsize"))
        assertEquals("@dimen/widget_title_margin_start_$variant", title.attr("layout_marginStart"))
        assertEquals("@dimen/widget_title_margin_end_$variant", title.attr("layout_marginEnd"))
        assertEquals("@dimen/widget_date_width_$variant", date.attr("layout_width"))
        assertEquals("@dimen/widget_column_gap_$variant", date.attr("layout_marginEnd"))
        assertEquals("@dimen/widget_time_width", time.attr("layout_width"))
        assertEquals("match_parent", date.attr("layout_height"))
        assertEquals("match_parent", time.attr("layout_height"))
        for (label in date.children) {
            assertEquals("wrap_content", label.attr("layout_width"))
            assertEquals("end|center_vertical", label.attr("layout_gravity"))
            verifyLabel(label, "date")
        }
        for (label in time.children) {
            assertEquals("match_parent", label.attr("layout_width"))
            assertEquals("end|center_vertical", label.attr("gravity"))
            assertEquals("@dimen/widget_time_padding_horizontal", label.attr("paddingStart"))
            assertEquals("@dimen/widget_time_padding_horizontal", label.attr("paddingEnd"))
            verifyLabel(label, "time")
        }
    }

    private fun verifyLabel(label: Element, kind: String) {
        assertEquals("TextView", label.tagName)
        assertEquals("uniform", label.attr("autoSizeTextType"))
        assertEquals("@dimen/widget_${kind}_text_size", label.attr("autoSizeMaxTextSize"))
        assertEquals("@dimen/widget_label_min_text_size", label.attr("autoSizeMinTextSize"))
        assertEquals("false", label.attr("includeFontPadding"))
        assertEquals("1", label.attr("maxLines"))
        assertEquals("tnum", label.attr("fontFeatureSettings"))
    }

    private fun xml(path: String): Element =
        DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(File(res, path)).documentElement

    private fun Element.attr(name: String) = getAttribute("android:$name")

    private val Element.children: List<Element>
        get() = (0 until childNodes.length).mapNotNull { childNodes.item(it) as? Element }
}
