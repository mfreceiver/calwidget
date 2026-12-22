package cn.vectory.calwidget.core.storage

import cn.vectory.calwidget.core.model.Calendar
import cn.vectory.calwidget.core.model.Event
import cn.vectory.calwidget.core.series.BudgetGuard
import cn.vectory.calwidget.core.series.Completeness
import cn.vectory.calwidget.core.series.DefaultSeriesExpander
import cn.vectory.calwidget.core.series.ExpansionBudget
import cn.vectory.calwidget.core.series.ExpansionResult
import cn.vectory.calwidget.core.series.InstantRange
import cn.vectory.calwidget.core.series.OccurrenceId
import cn.vectory.calwidget.core.series.QueryWindow
import cn.vectory.calwidget.core.series.ResolveResult
import cn.vectory.calwidget.core.series.ResolvedOccurrence
import cn.vectory.calwidget.core.series.SeriesAssembler
import cn.vectory.calwidget.core.series.SeriesAssembly
import cn.vectory.calwidget.core.series.SeriesKey
import cn.vectory.calwidget.core.series.StopReason
import cn.vectory.calwidget.core.series.snapshotList
import cn.vectory.calwidget.core.series.snapshotMap
import cn.vectory.calwidget.core.series.snapshotSet
import java.time.Instant
import java.time.ZoneId

class DefaultSeriesRepository(private val db: SqlDatabase) : SeriesRepository {
    private val assembler = SeriesAssembler()
    private val expander = DefaultSeriesExpander()
    private val mutations = SeriesMutations(db, assembler, expander)

    override fun query(window: QueryWindow, zone: ZoneId, budget: ExpansionBudget) =
        queryAgenda(window, zone, budget, includeFired = true)

    override fun queryDisplay(window: QueryWindow, zone: ZoneId, budget: ExpansionBudget) =
        queryAgenda(window, zone, budget, includeFired = false)

    private fun queryAgenda(window: QueryWindow, zone: ZoneId, budget: ExpansionBudget, includeFired: Boolean): AgendaRead {
        val snapshot = read(includeFired = includeFired)
        val assemblies = assembler.assemble(snapshot.rows, zone)
        val guard = BudgetGuard(budget)
        val occurrences = ArrayList<ResolvedOccurrence>()
        val reasons = linkedSetOf<StopReason>()
        for (assembly in assemblies.values) {
            when (assembly) {
                is SeriesAssembly.Unavailable -> reasons += assembly.reason
                is SeriesAssembly.Ready -> {
                    val result = expander.expand(assembly.series, window, guard)
                    occurrences += result.items
                    reasons += result.reasons
                }
            }
        }
        val completeness = if (reasons.isEmpty()) Completeness.Complete else Completeness.Partial(snapshotSet(reasons))
        return AgendaRead(
            snapshot.calendars, ExpansionResult(snapshotList(occurrences), completeness), snapshot.firedAtMs,
            if (includeFired) verifyLegacyFired(LegacySeriesGroups(assemblies), occurrences, snapshot.firedAtMs, expander, guard) else emptySet(),
        )
    }

    override fun queryReminderCandidates(
        triggerFrom: Instant, triggerTo: Instant, zone: ZoneId, budget: ExpansionBudget,
    ): ReminderRead {
        val window = InstantRange(triggerFrom, triggerTo)
        val snapshot = read()
        if (triggerFrom == triggerTo) {
            return ReminderRead(snapshot.calendars, ExpansionResult(emptyList(), Completeness.Complete), snapshot.firedAtMs)
        }
        val assemblies = assembler.assemble(snapshot.rows, zone)
        val guard = BudgetGuard(budget)
        val result = findReminderCandidates(assemblies.values, expander, window, guard)
        val occurrences = result.items.map { it.occurrence }.distinctBy { it.id }
        return ReminderRead(
            snapshot.calendars, result, snapshot.firedAtMs,
            verifyLegacyFired(LegacySeriesGroups(assemblies), occurrences, snapshot.firedAtMs, expander, guard),
        )
    }

    override fun lookup(id: OccurrenceId, zone: ZoneId, budget: ExpansionBudget): DetailRead {
        val snapshot = read(calendarId = id.seriesKey.calendarId)
        val calendar = snapshot.calendars[id.seriesKey.calendarId] ?: return absent()
        val assemblies = assembler.assemble(snapshot.rows, zone)
        val guard = BudgetGuard(budget)
        return when (val assembly = assemblies[id.seriesKey]) {
            null -> absent()
            is SeriesAssembly.Unavailable -> DetailRead(
                calendar, ResolveResult.Indeterminate(assembly.reason), snapshotMap(seriesRows(snapshot.rows, id.seriesKey)), null,
            )
            is SeriesAssembly.Ready -> detail(
                snapshot, calendar, assembly, expander.resolve(assembly.series, id, guard),
                LegacySeriesGroups(assemblies), guard,
            )
        }
    }

    override fun resolveLegacy(ref: LegacyOccurrenceRef, zone: ZoneId, budget: ExpansionBudget): LegacyResolveResult {
        val snapshot = read(eventId = ref.eventId)
        val row = snapshot.rows.firstOrNull { it.id == ref.eventId } ?: return LegacyResolveResult.Expired
        val calendar = snapshot.calendars.getValue(row.calendarId)
        val assemblies = assembler.assemble(snapshot.rows, zone)
        val groups = LegacySeriesGroups(assemblies)
        val resourceGroups = groups.forResource(row)
        val times = parseLegacyOccurrenceTimes(ref, zone)
        val historicalStart = times?.historicalStart
        val readyGroups = ArrayList<SeriesAssembly.Ready>(resourceGroups.size)
        val floatingGroups = ArrayList<SeriesAssembly.Ready>()
        // 先收集组装结果与浮动组，再用共享预算展开。
        for (assembly in resourceGroups) {
            when (assembly) {
                is SeriesAssembly.Unavailable -> return LegacyResolveResult.Indeterminate(assembly.reason)
                is SeriesAssembly.Ready -> {
                    readyGroups += assembly
                    if (historicalStart != null && assembly.series.hasFloatingComponents()) floatingGroups += assembly
                }
            }
        }
        if (times == null) return LegacyResolveResult.Expired

        val guard = BudgetGuard(budget)
        val hasSelector = ref.occurrenceStartMs != null || ref.allDayEpochDay != null ||
            ref.targetStartMs != null || ref.targetEpochDay != null
        val summaries = ArrayList<LegacyResolveResult.SeriesSummary>()
        val candidates = linkedMapOf<OccurrenceId, ResolvedOccurrence>()
        for (assembly in readyGroups) {
            val master = assembly.series.master
            if (!hasSelector && assembly.series.recurring && master?.ref?.event?.id == row.id && !master.cancelled) {
                summaries += LegacyResolveResult.SeriesSummary(calendar, row, master.parsed?.rrule)
            }
            val matches = findLegacyOccurrences(assembly, ref, expander, guard)
            matches.reason?.let { return LegacyResolveResult.Indeterminate(it) }
            for (occurrence in matches.items) candidates[occurrence.id] = occurrence
        }
        if (summaries.isNotEmpty()) {
            // 概要只来自无时间选择器的链接，此时也没有历史瞬时歧义。
            return summaries.singleOrNull()?.takeIf { candidates.isEmpty() } ?: LegacyResolveResult.Expired
        }
        val occurrence = candidates.values.singleOrNull() ?: return LegacyResolveResult.Expired
        if (historicalStart != null) {
            for (group in floatingGroups) {
                floatingLegacyResolutionFailure(group, ref.eventId, times, historicalStart, occurrence.id, expander, guard)
                    ?.let { return it }
            }
        }
        val assembly = assemblies.getValue(occurrence.id.seriesKey) as SeriesAssembly.Ready
        return LegacyResolveResult.Found(
            detail(snapshot, calendar, assembly, ResolveResult.Found(occurrence), groups, guard),
        )
    }

    private fun detail(
        snapshot: ReadSnapshot,
        calendar: Calendar,
        assembly: SeriesAssembly.Ready,
        result: ResolveResult,
        groups: LegacySeriesGroups,
        guard: BudgetGuard,
    ): DetailRead {
        val rows = assembly.series.components.associate { it.ref.event.id to it.ref.event }
        val occurrence = (result as? ResolveResult.Found)?.occurrence
        return DetailRead(
            calendar, result, snapshotMap(rows), assembly.series.master?.takeUnless { it.cancelled }?.parsed?.rrule,
            snapshot.firedAtMs,
            if (occurrence == null) emptySet()
            else verifyLegacyFired(groups, listOf(occurrence), snapshot.firedAtMs, expander, guard),
        )
    }

    private fun read(calendarId: String? = null, eventId: String? = null, includeFired: Boolean = true): ReadSnapshot = db.transaction { tx ->
        val legacyRow = eventId?.let {
            tx.selectEvent("id = ? AND $LIVE_EVENT", it) ?: return@transaction ReadSnapshot()
        }
        val requestedCalendar = legacyRow?.calendarId ?: calendarId
        val calendars = if (requestedCalendar == null) {
            tx.query("$SELECT_CALENDAR WHERE is_visible = 1 ORDER BY sort_order, id") { it.toCalendar() }
        } else {
            listOfNotNull(tx.selectCalendarById(requestedCalendar)?.takeIf { it.isVisible })
        }
        if (calendars.isEmpty()) return@transaction ReadSnapshot()
        // start_epoch_ms、events.uid 等行级索引不覆盖同资源的所有组件。
        val rows = if (requestedCalendar == null) {
            tx.selectEvents("$LIVE_EVENT AND calendar_id IN (SELECT id FROM calendars WHERE is_visible = 1)", orderBy = "id")
        } else {
            tx.selectEvents("$LIVE_EVENT AND calendar_id = ?", arrayOf(requestedCalendar), orderBy = "id")
        }
        val fired = if (!includeFired) emptyMap() else tx.query("SELECT reminder_key, fired_at_ms FROM fired_reminders") { it.string(0) to it.long(1) }.toMap()
        ReadSnapshot(snapshotMap(calendars.associateBy { it.id }), snapshotList(rows), snapshotMap(fired))
    }

    override fun deleteSingle(id: OccurrenceId.Single, expected: ExpectedRows, zone: ZoneId, now: Instant): MutationResult =
        mutations.delete(id.seriesKey, id, expected, zone, now)

    override fun deleteThis(id: OccurrenceId.Recurring, expected: ExpectedRows, zone: ZoneId, now: Instant): MutationResult =
        mutations.delete(id.seriesKey, id, expected, zone, now)

    override fun deleteSeries(key: SeriesKey, expected: ExpectedRows, zone: ZoneId, now: Instant): MutationResult =
        mutations.delete(key, null, expected, zone, now)
}

internal const val LIVE_EVENT = "sync_status != 'DELETED_LOCAL' AND deleted_at_ms IS NULL"

private data class ReadSnapshot(
    val calendars: Map<String, Calendar> = emptyMap(),
    val rows: List<Event> = emptyList(),
    val firedAtMs: Map<String, Long> = emptyMap(),
)

private fun absent() = DetailRead(null, ResolveResult.Absent, emptyMap(), null)
