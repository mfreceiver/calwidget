package cn.vectory.calwidget.widget

import cn.vectory.calwidget.core.domain.DayEntryV2
import cn.vectory.calwidget.core.domain.WidgetAgendaProjector
import cn.vectory.calwidget.core.model.CalendarColor
import cn.vectory.calwidget.core.series.DateRange
import cn.vectory.calwidget.core.series.InstantRange
import cn.vectory.calwidget.core.series.OccurrenceId
import cn.vectory.calwidget.core.series.DefaultOccurrenceIdCodec
import cn.vectory.calwidget.core.series.OccurrenceIdOrder
import cn.vectory.calwidget.ui.common.EventText
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.temporal.ChronoUnit
import java.util.Collections

enum class AgendaVariant { SMALL, WIDE }

internal data class AgendaRow(
    val id: OccurrenceId,
    val title: String,
    val dotArgb: Long,
    val timeText: String,
    val ongoing: Boolean,
    val dayOffsetDays: Int,
    val dateText: String,
    val timedEnd: Instant?,
) {
    companion object {
        fun from(entry: DayEntryV2, now: Instant, today: LocalDate, zone: ZoneId): AgendaRow {
            val span = entry.occurrence.span
            val timed = span as? InstantRange
            val dayOffset = ChronoUnit.DAYS.between(today, entry.day).toInt()
            val time = when (span) {
                is DateRange -> "全天"
                is InstantRange -> if (span.start.atZone(zone).toLocalDate() < today) "进行中" else EventText.time(span.start, zone)
            }
            val ongoing = when (span) {
                is DateRange -> span.start < today && today < span.endExcl
                is InstantRange -> span.start < now && now < span.endExcl
            }
            return AgendaRow(
                entry.occurrence.id, entry.occurrence.effective.summary, CalendarColor.parseArgb(entry.calendar.effectiveColor),
                time, ongoing, dayOffset, WidgetAgendaProjector.wideDateLabel(dayOffset, entry.day), timed?.endExcl,
            )
        }
    }
}

internal data class AgendaSnapshotRow(val token: String, val itemId: Long, val display: AgendaRowDisplay)

/** 在同一工厂生命期内保留已分配的滚动锚点，包括暂时移出窗口的 token。 */
internal class AgendaRowIds(private val hash: (String) -> Long = ::fnv1a64) {
    private val ids = HashMap<String, Long>()
    private val tokens = HashMap<Long, String>()

    fun snapshot(rows: List<AgendaRow>, variant: AgendaVariant): List<AgendaSnapshotRow> {
        val encoded = rows.map { it to DefaultOccurrenceIdCodec.encode(it.id) }
        encoded.filter { (_, token) -> token !in ids }
            .sortedWith { a, b -> OccurrenceIdOrder.compare(a.first.id, b.first.id) }
            .forEach { (_, token) -> ids.getOrPut(token) { allocate(token) } }
        return Collections.unmodifiableList(encoded.map { (row, token) ->
            AgendaSnapshotRow(token, ids.getValue(token), variant.display(row))
        })
    }

    private fun allocate(token: String): Long {
        var id = hash(token) and Long.MAX_VALUE
        while (id in tokens) id = (id + 1) and Long.MAX_VALUE
        tokens[id] = token
        return id
    }

    fun clear() {
        ids.clear()
        tokens.clear()
    }
}

private fun fnv1a64(token: String): Long {
    var hash = -3750763034362895579L
    for (byte in token.toByteArray(Charsets.UTF_8)) {
        hash = (hash xor (byte.toLong() and 0xFF)) * 1099511628211L
    }
    return hash
}

/** 一行的展示数据（纯 Kotlin，RemoteViews 的应用见 [AgendaListService]）。 */
data class AgendaRowDisplay(
    val title: String,
    val timeText: String,
    /** `0xAARRGGBB`，色点着色用。 */
    val dotArgb: Long,
    /** 正在进行中：标题加粗、时间用主色强调。 */
    val ongoing: Boolean,
    val dateText: String?,
    val dateStyle: AgendaDateStyle,
)

enum class AgendaDateStyle { NONE, BADGE, TODAY, DAY }

/** 把投影行按规格折算成展示数据。 */
internal fun AgendaVariant.display(row: AgendaRow): AgendaRowDisplay {
    val offsetLabel = "+${row.dayOffsetDays}"
    val dateStyle = when (this) {
        AgendaVariant.SMALL -> if (row.dayOffsetDays > 0) AgendaDateStyle.BADGE else AgendaDateStyle.NONE
        AgendaVariant.WIDE -> if (row.dayOffsetDays == 0) AgendaDateStyle.TODAY else AgendaDateStyle.DAY
    }
    return AgendaRowDisplay(
        title = row.title.ifBlank { "(无标题)" },
        timeText = row.timeText,
        dotArgb = row.dotArgb,
        ongoing = row.ongoing,
        dateText = when (dateStyle) {
            AgendaDateStyle.NONE -> null
            AgendaDateStyle.BADGE -> offsetLabel
            AgendaDateStyle.TODAY -> row.dateText.ifBlank { "今天" }
            AgendaDateStyle.DAY -> row.dateText.ifBlank { offsetLabel }
        },
        dateStyle = dateStyle,
    )
}
