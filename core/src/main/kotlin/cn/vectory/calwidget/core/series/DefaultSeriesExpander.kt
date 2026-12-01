package cn.vectory.calwidget.core.series

import cn.vectory.calwidget.core.ical.Rrule
import cn.vectory.calwidget.core.ical.RruleValidationException
import java.time.Duration
import java.time.LocalDateTime
import java.time.temporal.ChronoUnit
import java.util.TreeMap

class DefaultSeriesExpander(
    private val cpuTimeNanos: () -> Long = ThreadCpuClock.read,
) : SeriesExpander {

    override fun expand(series: ResolvedSeries, window: QueryWindow, budget: ExpansionBudget) =
        expand(series, window, BudgetGuard(budget, cpuTimeNanos))

    override fun resolve(series: ResolvedSeries, id: OccurrenceId, budget: ExpansionBudget) =
        resolve(series, id, BudgetGuard(budget, cpuTimeNanos))

    override fun count(series: ResolvedSeries, cap: Long, budget: ExpansionBudget) =
        count(series, cap, BudgetGuard(budget, cpuTimeNanos))

    /** Debits the allowance shared across all series in one query. */
    internal fun expand(series: ResolvedSeries, window: QueryWindow, guard: BudgetGuard): ExpansionResult<ResolvedOccurrence> {
        // All ids are for one key. Keep results ordered as they are proved, including on early stop.
        val items = TreeMap<OccurrenceId, ResolvedOccurrence> { a, b ->
            if (a is OccurrenceId.Recurring && b is OccurrenceId.Recurring) {
                RecurrenceSlotOrder.compare(a.originalSlot, b.originalSlot)
            } else {
                OccurrenceIdOrder.compare(a, b)
            }
        }
        return evaluate({ ExpansionResult(snapshotList(items.values), Completeness.Partial(setOf(it))) }) {
            val model = series.validatedModel()
            val rule = model.base?.rule
            if (window.dates.start == window.dates.endExcl && window.instants.start == window.instants.endExcl ||
                series.proveEmpty(guard)
            ) {
                return@evaluate ExpansionResult(emptyList(), Completeness.Complete)
            }
            series.chargeRule(rule, guard)

            fun add(occurrence: ResolvedOccurrence) {
                if (!window.intersects(occurrence.span)) return
                guard.spend(1L + Int.SIZE_BITS - items.size.countLeadingZeroBits())
                items[occurrence.id] = occurrence
            }

            if (series.recurring) {
                guard.spend()
                for ((slot, component) in series.overrides) {
                    guard.spend()
                    if (!model.excludes(slot)) add(model.override(slot, component))
                }
                val base = model.base
                if (base != null) {
                    val span = model.masterSpan()
                    if (span is DateRange && window.dates.start < window.dates.endExcl ||
                        span is InstantRange && window.instants.start < window.instants.endExcl
                    ) {
                        fun addBase(slot: RecurrenceSlot) {
                            guard.spend()
                            if (model.baseVisible(slot)) add(model.baseOccurrence(slot, span))
                        }
                        val generator = rule?.let { RruleGenerator(base, it) }
                        if (generator?.includesStart != false && base.startSlot !in base.rdates) addBase(base.startSlot)
                        for (slot in base.rdates) addBase(slot)
                        if (generator != null) {
                            val (from, to) = model.wallBounds(span, window)
                            generator.walk(from, to, guard) { slot ->
                                if (slot !in series.rdates) addBase(slot)
                                true
                            }
                        }
                    }
                }
            } else {
                guard.spend()
                model.single()?.let(::add)
            }
            val result = snapshotList(items.values)
            guard.spend(0)
            ExpansionResult(result, Completeness.Complete)
        }
    }

    internal fun resolve(series: ResolvedSeries, id: OccurrenceId, guard: BudgetGuard): ResolveResult =
        evaluate({ ResolveResult.Indeterminate(it) }) {
            val model = series.validatedModel()
            if (id.seriesKey != series.key || (id is OccurrenceId.Recurring) != series.recurring ||
                series.proveEmpty(guard)
            ) return@evaluate ResolveResult.Absent

            series.chargeRule(model.base?.rule, guard)
            guard.spend()
            val occurrence = when (id) {
                is OccurrenceId.Single -> model.single()
                is OccurrenceId.Recurring -> {
                    val slot = id.originalSlot
                    val override = series.overrides[slot]
                    when {
                        model.excludes(slot) -> null
                        override != null -> model.override(slot, override)
                        model.base == null -> null
                        else -> when (val membership = SlotMembership(guard).contains(model.base, slot)) {
                            BaseMembership.Absent -> null
                            BaseMembership.Present -> model.baseOccurrence(slot, model.masterSpan())
                            is BaseMembership.Indeterminate -> throw EvaluationStopped(membership.reason)
                        }
                    }
                }
            }
            guard.spend(0)
            if (occurrence == null) ResolveResult.Absent else ResolveResult.Found(occurrence)
        }

    internal fun count(series: ResolvedSeries, cap: Long, guard: BudgetGuard): CountResult {
        require(cap >= 1)
        var found = 0L
        return evaluate({ if (found >= cap) CountResult.AtLeast(cap) else CountResult.Unknown(it) }) {
            val model = series.validatedModel()
            val rule = model.base?.rule
            if (series.proveEmpty(guard)) return@evaluate CountResult.Exact(0)
            series.chargeRule(rule, guard)
            if (!series.recurring) {
                guard.spend()
                val single = model.single()
                guard.spend(0)
                return@evaluate CountResult.Exact(if (single != null) 1 else 0)
            }

            // Preserve Exact(cap) when traversal proves there is no further visible identity.
            fun record(): Boolean {
                if (found == cap) return false
                found++
                return true
            }
            val base = model.base
            val span = base?.let { model.masterSpan() }
            val generator = rule?.let { RruleGenerator(checkNotNull(base), it) }

            fun recordBase(slot: RecurrenceSlot): Boolean {
                if (!model.baseVisible(slot)) return true
                model.baseSpan(slot, checkNotNull(span))
                return record()
            }

            fun recordExplicit(): Boolean {
                for ((slot, component) in series.overrides) {
                    guard.spend()
                    if (!model.excludes(slot)) {
                        model.override(slot, component)
                        if (!record()) return false
                    }
                }
                if (base == null) return true
                if (generator?.includesStart != false && base.startSlot !in base.rdates) {
                    guard.spend()
                    if (!recordBase(base.startSlot)) return false
                }
                for (slot in base.rdates) {
                    guard.spend()
                    if (!recordBase(slot)) return false
                }
                return true
            }

            // Keep the explicit evidence available if the budget runs out during the proof.
            val explicitExhausted = recordExplicit()
            val end = if (generator != null && !rule.isBounded) {
                val periodicStart = generator.periodicStart()
                if (generator.hasPeriodicCandidate(periodicStart, guard)) {
                    guard.spend(0)
                    return@evaluate CountResult.Unbounded
                }
                periodicStart
            } else LocalDateTime.MAX

            if (!explicitExhausted) return@evaluate CountResult.AtLeast(cap)
            if (generator != null) {
                var moreThanCap = false
                generator.walk(LocalDateTime.MIN, end, guard) { slot ->
                    moreThanCap = slot !in series.rdates && !recordBase(slot)
                    !moreThanCap
                }
                if (moreThanCap) return@evaluate CountResult.AtLeast(cap)
            }
            guard.spend(0)
            CountResult.Exact(found)
        }
    }
}

private fun ResolvedSeries.proveEmpty(guard: BudgetGuard): Boolean {
    val empty = master?.cancelled == true || (master == null && overrides.isEmpty())
    if (empty) guard.spend()
    return empty
}

private fun ResolvedSeries.validatedModel(): OccurrenceModel {
    // RANGE applies to the whole input, including components that lost version selection.
    if (!master?.ridRange.isNullOrEmpty() || components.any { !it.ridRange.isNullOrEmpty() } ||
        overrides.values.any { !it.ridRange.isNullOrEmpty() }
    ) throw EvaluationStopped(StopReason.UNSUPPORTED)
    for (component in overrides.values) {
        if (!component.cancelled) component.checkedStartSlot(systemZone)
    }
    return OccurrenceModel(this, validatedRule())
}

internal fun ResolvedSeries.validatedRule(): Rrule? {
    val component = master?.takeUnless { it.cancelled } ?: return null
    val parsed = component.parsed ?: throw EvaluationStopped(StopReason.INVALID_DATA)
    val raw = parsed.rrule ?: return null
    return try {
        Rrule.parseForSeries(raw, parsed.dtStart.isDateOnly)
    } catch (error: RruleValidationException) {
        throw EvaluationStopped(error.reason)
    }
}

private fun ResolvedSeries.chargeRule(rule: Rrule?, guard: BudgetGuard) {
    if (rule != null) guard.spend(checkNotNull(master?.parsed?.rrule).length.toLong())
}

/** Window-independent ownership and span rules shared by all entry points. */
private class OccurrenceModel(private val series: ResolvedSeries, rule: Rrule?) {
    val base = series.master?.takeUnless { it.cancelled }?.let {
        BaseSeries(it, series.systemZone, series.rdates, rule)
    }
    private val masterZone = base?.master?.startZone(series.systemZone) ?: series.systemZone

    fun masterSpan(): TimeSpan = spanOf(checkNotNull(base).master)

    fun excludes(slot: RecurrenceSlot): Boolean =
        slot in series.cancelledSlots || series.exclusions.excludes(slot, masterZone) ||
            series.overrides[slot]?.cancelled == true

    fun baseVisible(slot: RecurrenceSlot): Boolean = !excludes(slot) && slot !in series.overrides

    fun single(): ResolvedOccurrence? = series.master?.let { master ->
        if (excludes(checkNotNull(base).startSlot)) null
        else ResolvedOccurrence(OccurrenceId.Single(series.key), masterSpan(), master.effective, master.ref, master.ref)
    }

    fun override(slot: RecurrenceSlot, component: ComponentSpec): ResolvedOccurrence =
        occurrence(slot, spanOf(component), component)

    fun baseOccurrence(slot: RecurrenceSlot, span: TimeSpan): ResolvedOccurrence =
        occurrence(slot, baseSpan(slot, span), checkNotNull(series.master))

    private fun occurrence(slot: RecurrenceSlot, span: TimeSpan, component: ComponentSpec): ResolvedOccurrence =
        ResolvedOccurrence(OccurrenceId.Recurring(series.key, slot), span, component.effective, component.ref, series.master?.ref)

    fun baseSpan(slot: RecurrenceSlot, template: TimeSpan): TimeSpan = when (template) {
        is DateRange -> {
            val date = (slot as? RecurrenceSlot.CivilDate)?.date ?: throw EvaluationStopped(StopReason.INVALID_DATA)
            DateRange(date, date.plusDays(ChronoUnit.DAYS.between(template.start, template.endExcl)))
        }
        is InstantRange -> {
            val start = when (slot) {
                is RecurrenceSlot.ExactInstant -> slot.at
                is RecurrenceSlot.FloatingWall -> slot.wall.atZone(series.systemZone).toInstant()
                is RecurrenceSlot.CivilDate -> throw EvaluationStopped(StopReason.INVALID_DATA)
            }
            InstantRange(start, start.plus(Duration.between(template.start, template.endExcl)))
        }
    }

    fun wallBounds(span: TimeSpan, window: QueryWindow): Pair<LocalDateTime, LocalDateTime> = when (span) {
        is DateRange -> {
            val days = ChronoUnit.DAYS.between(span.start, span.endExcl)
            val lookback = window.dates.start.minusDays(minOf(days, window.dates.start.toEpochDay() - java.time.LocalDate.MIN.toEpochDay()))
            lookback.atStartOfDay() to window.dates.endExcl.atStartOfDay()
        }
        is InstantRange -> {
            val duration = Duration.between(span.start, span.endExcl)
            val lookback = window.instants.start.minus(minOf(duration, Duration.between(java.time.Instant.MIN, window.instants.start)))
            wallCutoff(lookback, masterZone) to wallCutoff(window.instants.endExcl, masterZone)
        }
    }

    private fun spanOf(component: ComponentSpec): TimeSpan =
        component.span(series.systemZone) ?: throw EvaluationStopped(StopReason.INVALID_DATA)
}
