package cn.vectory.calwidget.core.storage

import cn.vectory.calwidget.core.domain.ReminderPlanner
import cn.vectory.calwidget.core.series.AlarmSpec
import cn.vectory.calwidget.core.series.BudgetGuard
import cn.vectory.calwidget.core.series.Completeness
import cn.vectory.calwidget.core.series.ComponentSpec
import cn.vectory.calwidget.core.series.DateRange
import cn.vectory.calwidget.core.series.DefaultSeriesExpander
import cn.vectory.calwidget.core.series.ExpansionResult
import cn.vectory.calwidget.core.series.InstantRange
import cn.vectory.calwidget.core.series.OccurrenceId
import cn.vectory.calwidget.core.series.QueryWindow
import cn.vectory.calwidget.core.series.ResolveResult
import cn.vectory.calwidget.core.series.ResolvedOccurrence
import cn.vectory.calwidget.core.series.SeriesAssembly
import cn.vectory.calwidget.core.series.StopReason
import cn.vectory.calwidget.core.series.evaluate
import cn.vectory.calwidget.core.series.snapshotList
import cn.vectory.calwidget.core.series.snapshotSet
import java.time.DateTimeException
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset

internal fun findReminderCandidates(
    groups: Collection<SeriesAssembly>, expander: DefaultSeriesExpander, triggerWindow: InstantRange, guard: BudgetGuard,
): ExpansionResult<ReminderCandidate> {
    val items = mutableListOf<ReminderCandidate>()
    val reasons = linkedSetOf<StopReason>()
    // 全值域扫描可能耗尽共享预算，先处理有限查询窗口内的提醒。
    val (fullRange, bounded) = groups.partition { group ->
        group is SeriesAssembly.Ready && group.series.recurring &&
            group.series.master?.let {
                !it.cancelled && it.effective.alarms.any { alarm -> alarm.trigger.isAbsoluteIn(triggerWindow) }
            } == true
    }
    for (group in bounded + fullRange) {
        if (group is SeriesAssembly.Unavailable) {
            reasons += group.reason
            continue
        }
        val series = (group as SeriesAssembly.Ready).series
        val zone = series.systemZone
        val seen = hashSetOf<OccurrenceId>()
        fun collect(occurrence: ResolvedOccurrence) {
            if (!seen.add(occurrence.id)) return
            for (alarm in occurrence.effective.alarms) {
                val at = ReminderPlanner.triggerAt(occurrence, alarm, zone) ?: continue
                if (at in triggerWindow) items += ReminderCandidate(occurrence, alarm, at)
            }
        }

        evaluate<Unit>({ reasons += it }) {
            if (series.master?.cancelled == true) return@evaluate
            // 胜出的分离版本使用最终起点计算提醒，并以原槽反查其可见性。
            for ((slot, component) in series.overrides) {
                guard.spend(1L + component.effective.alarms.size)
                if (component.effective.alarms.isEmpty()) continue
                val span = component.span(zone) ?: continue
                if (component.effective.alarms.none { alarm ->
                        ReminderPlanner.triggerAt(span, alarm, zone)?.let { it in triggerWindow } == true
                    }) continue
                when (val resolved = expander.resolve(series, OccurrenceId.Recurring(series.key, slot), guard)) {
                    is ResolveResult.Found -> collect(resolved.occurrence)
                    ResolveResult.Absent -> Unit
                    is ResolveResult.Indeterminate -> reasons += resolved.reason
                }
            }

            val master = series.master ?: return@evaluate
            val baseWindow = baseReminderWindow(master, triggerWindow, guard) ?: return@evaluate
            val expanded = expander.expand(series, baseWindow, guard)
            reasons += expanded.reasons
            expanded.items.forEach(::collect)
            guard.spend(0)
        }
    }
    val complete = if (reasons.isEmpty()) Completeness.Complete else Completeness.Partial(snapshotSet(reasons))
    return ExpansionResult(snapshotList(items), complete)
}

/** 只从主组件的触发器构造基槽窗口；分离组件通过 lookup 独立处理。 */
private fun baseReminderWindow(master: ComponentSpec, triggers: InstantRange, guard: BudgetGuard): QueryWindow? {
    val allDay = master.parsed?.dtStart?.isDateOnly ?: return null
    val alarms = master.effective.alarms
    if (alarms.isEmpty()) return null
    guard.spend(alarms.size.toLong())
    if (alarms.any { it.trigger.isAbsoluteIn(triggers) }) {
        // 绝对提醒与 DTSTART 无关。每个有效实例拥有独立身份，按共享预算扫描完整值域。
        return if (allDay) QueryWindow(FULL_DATES, EMPTY_TIMES) else QueryWindow(EMPTY_DATES, FULL_TIMES)
    }

    val offsets = alarms.mapNotNull { (it.trigger as? AlarmSpec.Relative)?.offset }
        .filter { it.nano == 0 && (allDay || it <= Duration.ZERO) }
    val earliest = offsets.minOrNull() ?: return null
    val latest = offsets.max()
    var start = triggers.start.minusSaturating(latest)
    var end = triggers.endExcl.minusSaturating(earliest)
    if (!allDay) {
        start = start.coerceIn(FULL_TIMES.start, FULL_TIMES.endExcl)
        end = end.coerceIn(FULL_TIMES.start, FULL_TIMES.endExcl)
        return QueryWindow(EMPTY_DATES, InstantRange(start, end))
    }

    // 全天触发先按墙钟加偏移。DST 缺口使用变更前偏移，所有合法偏移仍在 ±18 小时。
    val bound = Duration.ofHours(18)
    val dayStart = start.minusSaturating(bound).utcDate()
    val dayEnd = end.minusSaturating(bound.negated()).utcDate().plusDays(1).coerceAtMost(FULL_DATES.endExcl)
    return QueryWindow(DateRange(dayStart, dayEnd), EMPTY_TIMES)
}

private fun AlarmSpec.isAbsoluteIn(window: InstantRange): Boolean =
    this is AlarmSpec.Absolute && fireAt.nano == 0 && fireAt in window

private operator fun InstantRange.contains(at: Instant): Boolean = at >= start && at < endExcl

private fun Instant.minusSaturating(duration: Duration): Instant = try {
    minus(duration)
} catch (_: DateTimeException) {
    if (duration.isNegative) Instant.MAX else Instant.MIN
} catch (_: ArithmeticException) {
    if (duration.isNegative) Instant.MAX else Instant.MIN
}

private fun Instant.utcDate(): LocalDate =
    coerceIn(FULL_DATES.start.atStartOfDay().toInstant(ZoneOffset.UTC), FULL_DATES.endExcl.atStartOfDay().toInstant(ZoneOffset.UTC))
        .atOffset(ZoneOffset.UTC).toLocalDate()

private val FULL_DATES = DateRange(LocalDate.of(1, 1, 1), LocalDate.of(10_000, 1, 1))
private val FULL_TIMES = InstantRange(
    FULL_DATES.start.atStartOfDay().toInstant(ZoneOffset.MAX),
    FULL_DATES.endExcl.atStartOfDay().toInstant(ZoneOffset.MIN),
)
private val EMPTY_DATES = DateRange(FULL_DATES.start, FULL_DATES.start)
private val EMPTY_TIMES = InstantRange(Instant.EPOCH, Instant.EPOCH)
