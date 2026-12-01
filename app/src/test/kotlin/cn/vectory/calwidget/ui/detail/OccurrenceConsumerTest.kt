package cn.vectory.calwidget.ui.detail

import cn.vectory.calwidget.core.domain.CalendarProjection
import cn.vectory.calwidget.core.domain.WidgetAgendaProjector
import cn.vectory.calwidget.core.series.Completeness
import cn.vectory.calwidget.core.series.DateRange
import cn.vectory.calwidget.core.series.DefaultOccurrenceIdCodec
import cn.vectory.calwidget.core.series.OccurrenceId
import cn.vectory.calwidget.core.series.QueryWindow
import cn.vectory.calwidget.core.series.ResolveResult
import cn.vectory.calwidget.core.series.StopReason
import cn.vectory.calwidget.core.storage.LegacyResolveResult
import cn.vectory.calwidget.data.OCCURRENCE_READ_BUDGET
import cn.vectory.calwidget.fixtures.OccurrenceStore
import cn.vectory.calwidget.fixtures.agenda
import cn.vectory.calwidget.fixtures.calendar
import cn.vectory.calwidget.fixtures.vevent
import cn.vectory.calwidget.ui.calendar.AgendaItem
import cn.vectory.calwidget.ui.calendar.CalendarUiState
import cn.vectory.calwidget.ui.calendar.CalendarViewMode
import cn.vectory.calwidget.ui.calendar.key
import cn.vectory.calwidget.ui.navigation.Routes
import cn.vectory.calwidget.widget.AgendaRow
import cn.vectory.calwidget.widget.AgendaRowIds
import cn.vectory.calwidget.widget.AgendaVariant
import org.junit.Assert.*
import org.junit.Test
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset

class OccurrenceConsumerTest {
    private val utc = ZoneOffset.UTC
    private val day = LocalDate.parse("2026-03-02")

    @Test
    fun dayRowsAndBothWidgetsUseTheSameSingleRouteAndDeletionChoices() = OccurrenceStore().use { store ->
        val uid = "会议|é@本机"
        val row = store.insert(uid, vevent(uid, ":20260302T230000Z", "DTEND:20260304T000000Z", "SUMMARY:同一会议"))
        val dates = DateRange(day, day.plusDays(3))
        val read = store.series.query(QueryWindow.forDates(dates, utc), utc, OCCURRENCE_READ_BUDGET)
        val rows = CalendarProjection.dayEntries(read, dates, utc)
        assertEquals(listOf(day, day.plusDays(1)), rows.map { it.day })
        val id = rows.first().occurrence.id
        assertTrue(id is OccurrenceId.Single)
        assertEquals(setOf(id), rows.map { it.occurrence.id }.toSet())
        assertEquals(2, rows.map { AgendaItem.Row(it).key() }.toSet().size)
        assertEquals(id, CalendarProjection.weekBlocks(rows, day, utc).single().entry.occurrence.id)

        val now = day.atStartOfDay(utc).toInstant()
        val widgetRows = WidgetAgendaProjector.projectAll(now, utc, read).rows.map { AgendaRow.from(it, now, day, utc) }
        val routeToken = Routes.detail(id).removePrefix("detail-v1/")
        assertEquals(id, DefaultOccurrenceIdCodec.decode(routeToken))
        for (variant in AgendaVariant.entries) {
            assertEquals(routeToken, AgendaRowIds().snapshot(widgetRows, variant).single().token)
        }
        val latest = readOccurrenceDetail(store.series, DetailTarget.Token(routeToken), utc) as LegacyResolveResult.Found
        val old = readOccurrenceDetail(store.series, legacyDetailTarget(row.id, false, null, null, null, null), utc)
        assertEquals(latest, old)
        val found = (latest.detail.result as ResolveResult.Found).occurrence
        val detail = EventDetailUiState(false, found.ownerEvent, latest.detail.calendar, found, latest.detail)
        assertTrue(detail.canDelete)
        assertFalse(detail.recurring)
        assertEquals(row.id, detail.editId)
    }

    @Test
    fun forcedHashCollisionAndIdenticalSpansStillOpenDistinctCalendars() = OccurrenceStore().use { store ->
        store.calendars.upsert(calendar("other"))
        val vevent = vevent("同 UID", ";VALUE=DATE:20260302", "RRULE:FREQ=DAILY;COUNT=1")
        store.insert("同 UID", vevent)
        store.insert("同 UID", vevent, calendarId = "other")
        val dates = DateRange(day, day.plusDays(7))
        val read = store.series.query(QueryWindow.forDates(dates, utc), utc, OCCURRENCE_READ_BUDGET)
        val now = day.atStartOfDay(utc).toInstant()
        val widget = WidgetAgendaProjector.projectAll(now, utc, read).rows.map { AgendaRow.from(it, now, day, utc) }
        val ids = AgendaRowIds { 0L }
        val reversed = ids.snapshot(widget.reversed(), AgendaVariant.WIDE)
        assertEquals(listOf(1L, 0L), reversed.map { it.itemId })
        assertEquals(reversed.last().itemId, ids.snapshot(widget.take(1), AgendaVariant.SMALL).single().itemId)
        assertEquals(reversed.reversed(), ids.snapshot(widget, AgendaVariant.WIDE))
        val results = reversed.map {
            val result = readOccurrenceDetail(store.series, DetailTarget.Token(it.token), utc) as LegacyResolveResult.Found
            result.detail
        }
        assertEquals(listOf("other", "cal"), results.map { it.calendar?.id })
        val first = results.first()
        val occurrence = (first.result as ResolveResult.Found).occurrence
        assertEquals(cn.vectory.calwidget.core.storage.MutationResult.Applied,
            store.series.deleteThis(occurrence.id as OccurrenceId.Recurring, first.expectedRows, utc, now))
        assertTrue((readOccurrenceDetail(store.series, DetailTarget.Token(reversed[1].token), utc) as LegacyResolveResult.Found)
            .detail.result is ResolveResult.Found)
    }

    @Test
    fun legacySummarySkipsFirstOccurrenceAndAmbiguousMidnightExpires() = OccurrenceStore().use { store ->
        val row = store.insert("apia", vevent("apia", ";VALUE=DATE:20111230", "RRULE:FREQ=DAILY;COUNT=2"))
        val apia = ZoneId.of("Pacific/Apia")
        fun read(start: String?, date: String? = null) =
            readOccurrenceDetail(store.series, legacyDetailTarget(row.id, false, start, date, null, null), apia)
        val midnight = Instant.parse("2011-12-30T10:00:00Z").toEpochMilli().toString()
        assertTrue(read(null) is LegacyResolveResult.SeriesSummary)
        assertEquals(LegacyResolveResult.Expired, read(midnight))
        assertTrue(read(midnight, LocalDate.parse("2011-12-30").toEpochDay().toString()) is LegacyResolveResult.Found)
        assertEquals(LegacyResolveResult.Expired, readOccurrenceDetail(store.series, DetailTarget.Token("o1.Yx.dQ.s"), utc))
        assertEquals(DetailTarget.Resource(row.id), legacyDetailTarget(row.id, true, null, null, null, null))
    }

    @Test
    fun partialReadKeepsBothAgendaDirectionsReachable() {
        val state = CalendarUiState().anchoredOn(CalendarViewMode.LIST, day)
            .copy(read = agenda(completeness = Completeness.Partial(setOf(StopReason.STEPS))),
                agendaStartReached = true, agendaEndReached = true)
            .agendaProbed()
        assertFalse(state.agendaStartReached)
        assertFalse(state.agendaEndReached)
        assertNotNull(state.agendaExtended(towardPast = true, towardFuture = true))
    }
}
