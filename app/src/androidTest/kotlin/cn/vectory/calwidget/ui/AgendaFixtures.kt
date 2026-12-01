package cn.vectory.calwidget.ui

import cn.vectory.calwidget.core.model.Calendar
import cn.vectory.calwidget.core.model.Event
import cn.vectory.calwidget.core.series.Completeness
import cn.vectory.calwidget.core.series.ComponentRef
import cn.vectory.calwidget.core.series.EffectiveEvent
import cn.vectory.calwidget.core.series.ExpansionResult
import cn.vectory.calwidget.core.series.InstantRange
import cn.vectory.calwidget.core.series.OccurrenceId
import cn.vectory.calwidget.core.series.ResolvedOccurrence
import cn.vectory.calwidget.core.series.SeriesKey
import cn.vectory.calwidget.core.storage.AgendaRead
import java.time.Instant

internal fun testAgenda(rows: List<ResolvedOccurrence>) = AgendaRead(
    rows.associate { row ->
        val id = row.id.seriesKey.calendarId
        id to Calendar(id, "account", "https://example.test/cal", "工作", "#E8552F", null,
            true, false, false, false, null, null, 0, 0)
    },
    ExpansionResult(rows, Completeness.Complete),
)

internal fun timedOccurrence(event: Event, start: Instant, end: Instant): ResolvedOccurrence {
    val component = ComponentRef(event, 0)
    return ResolvedOccurrence(OccurrenceId.Single(SeriesKey(event.calendarId, event.uid)), InstantRange(start, end),
        EffectiveEvent(event.summary, event.location, event.description, emptyList()), component, component)
}
