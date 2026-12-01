package cn.vectory.calwidget.core.storage

import cn.vectory.calwidget.core.model.Event
import cn.vectory.calwidget.core.series.BudgetGuard
import cn.vectory.calwidget.core.series.DateRange
import cn.vectory.calwidget.core.series.DefaultSeriesExpander
import cn.vectory.calwidget.core.series.InstantRange
import cn.vectory.calwidget.core.series.OccurrenceId
import cn.vectory.calwidget.core.series.QueryWindow
import cn.vectory.calwidget.core.series.RecurrenceSlot
import cn.vectory.calwidget.core.series.ResolveResult
import cn.vectory.calwidget.core.series.ResolvedOccurrence
import cn.vectory.calwidget.core.series.ResolvedSeries
import cn.vectory.calwidget.core.series.ResourceNormalizer
import cn.vectory.calwidget.core.series.SeriesAssembly
import cn.vectory.calwidget.core.series.SeriesKey
import cn.vectory.calwidget.core.series.StopReason
import java.time.DateTimeException
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset

internal data class LegacyMatches(
    val items: List<ResolvedOccurrence> = emptyList(),
    val reason: StopReason? = null,
)

internal data class LegacyOccurrenceTimes(
    val sourceDay: LocalDate?,
    val sourceInstant: Instant?,
    val targetDay: LocalDate?,
    val targetInstant: Instant?,
) {
    val hasSource: Boolean get() = sourceDay != null || sourceInstant != null
    val historicalStart: Instant? get() = if (hasSource) sourceInstant else targetInstant
}

internal fun parseLegacyOccurrenceTimes(ref: LegacyOccurrenceRef, zone: ZoneId): LegacyOccurrenceTimes? {
    val sourceDay = ref.allDayEpochDay?.let { legacyDate(it) ?: return null }
    // 全天 token 里的午夜毫秒为冗余信息。
    val sourceInstant = ref.occurrenceStartMs?.takeIf { sourceDay == null }?.let {
        legacyInstant(it, zone) ?: return null
    }
    val targetDay = ref.targetEpochDay?.let { legacyDate(it) ?: return null }
    val targetInstant = ref.targetStartMs?.takeIf { targetDay == null }?.let {
        legacyInstant(it, zone) ?: return null
    }
    return LegacyOccurrenceTimes(sourceDay, sourceInstant, targetDay, targetInstant)
}

internal enum class LegacyMatchMode { LINK, PUBLISHED_FIRED, CANDIDATE_FIRED }

internal class LegacySeriesGroups(private val assemblies: Map<SeriesKey, SeriesAssembly>) {
    private val normalizer = ResourceNormalizer()
    private val keysByEventId = mutableMapOf<String, Set<SeriesKey>>()

    fun forResource(event: Event): List<SeriesAssembly> {
        // 不可用组没有组件快照。从原文重建归属，且只解析旧键实际引用的资源。
        val keys = keysByEventId.getOrPut(event.id) {
            normalizer.read(event).mapTo(linkedSetOf()) { it.key }
        }
        return keys.map(assemblies::getValue)
    }
}

/** 先证明原槽和最终起点的候选并集，再按来源和 target 校验。 */
internal fun findLegacyOccurrences(
    assembly: SeriesAssembly.Ready,
    ref: LegacyOccurrenceRef,
    expander: DefaultSeriesExpander,
    guard: BudgetGuard,
    mode: LegacyMatchMode = LegacyMatchMode.LINK,
): LegacyMatches {
    val series = assembly.series
    val zone = series.systemZone
    val sources = series.components.filter { it.ref.event.id == ref.eventId }
    if (sources.isEmpty()) return LegacyMatches()
    val detached = sources.all { it.rid != null }
    val detachedSlots = if (detached) sources.mapNotNull { assembly.originalSlots[it.ref] }.toSet() else emptySet()
    val times = parseLegacyOccurrenceTimes(ref, zone) ?: return LegacyMatches()
    val (sourceDay, sourceInstant, targetDay, targetInstant) = times
    val hasSource = times.hasSource
    val candidateFired = mode == LegacyMatchMode.CANDIDATE_FIRED
    val sourceDays = sourceDay?.let(::listOf)
        ?: sourceInstant?.takeUnless { candidateFired && series.recurring }?.let { midnightDates(it, zone) }.orEmpty()
    val matches = linkedMapOf<OccurrenceId, ResolvedOccurrence>()

    fun consider(occurrence: ResolvedOccurrence) {
        if (!occurrence.matchesOwner(ref.eventId, mode == LegacyMatchMode.LINK && !detached)) return
        if (targetDay != null || targetInstant != null) {
            if (!matchesStart(occurrence, targetDay?.let(::listOf) ?: midnightDates(targetInstant!!, zone), targetInstant)) return
        }
        matches[occurrence.id] = occurrence
    }

    val originalCandidates = if (series.recurring) {
        val slots = if (detached) {
            detachedSlots.filter { !hasSource || matchesSlot(it, sourceDays, sourceInstant, zone) }
        } else {
            buildSet {
                for (day in sourceDays) add(RecurrenceSlot.CivilDate(day))
                if (sourceInstant != null && sourceInstant.nano == 0) {
                    validSlot { RecurrenceSlot.ExactInstant(sourceInstant) }?.let(::add)
                    for (wall in wallsAt(sourceInstant, zone)) {
                        validSlot { RecurrenceSlot.FloatingWall(wall) }?.let(::add)
                    }
                }
            }.filter { slot ->
                // 反查一个不属于主槽值域的键仅在它是显式补充或分离例外时有意义。
                val start = series.master?.startSlot(zone)
                slot in series.overrides || slot in series.rdates || start?.let { it::class == slot::class } == true
            }
        }
        slots.map { OccurrenceId.Recurring(series.key, it) }
    } else {
        listOf(OccurrenceId.Single(series.key))
    }
    for (id in originalCandidates) {
        when (val result = expander.resolve(series, id, guard)) {
            is ResolveResult.Indeterminate -> return LegacyMatches(reason = result.reason)
            ResolveResult.Absent -> Unit
            is ResolveResult.Found -> {
                if (id is OccurrenceId.Recurring || !hasSource || matchesStart(result.occurrence, sourceDays, sourceInstant)) {
                    consider(result.occurrence)
                }
            }
        }
    }

    // 带旧起点时以它搜索最终起点，再用 target 缩窄，否则直接从 target 搜索。
    // 分离行只能代表自身的 RID，不需要展开整个组以寻找不属于该行的基槽。
    if (series.recurring && !candidateFired && !detached) {
        val finalInstant = if (hasSource) sourceInstant else targetInstant
        val finalDays = if (hasSource) sourceDays else targetDay?.let(::listOf) ?: midnightDates(finalInstant, zone)
        if (finalInstant != null || finalDays.isNotEmpty()) {
            val empty = LocalDate.EPOCH
            val dates = if (finalDays.isEmpty()) DateRange(empty, empty) else DateRange(finalDays.first(), finalDays.last().plusDays(1))
            val at = finalInstant ?: Instant.EPOCH
            val instants = InstantRange(at, if (finalInstant == null) at else at.plusMillis(1))
            val result = expander.expand(series, QueryWindow(dates, instants), guard)
            if (!result.complete) return LegacyMatches(reason = result.reasons.first())
            result.items.filter { matchesStart(it, finalDays, finalInstant) }.forEach(::consider)
        }
    } else if (detached && !candidateFired && hasSource) {
        for (slot in detachedSlots) {
            val id = OccurrenceId.Recurring(series.key, slot)
            if (id in originalCandidates) continue
            when (val result = expander.resolve(series, id, guard)) {
                is ResolveResult.Indeterminate -> return LegacyMatches(reason = result.reason)
                ResolveResult.Absent -> Unit
                is ResolveResult.Found -> if (matchesStart(result.occurrence, sourceDays, sourceInstant)) {
                    consider(result.occurrence)
                }
            }
        }
    }

    return LegacyMatches(matches.values.toList())
}

/** 验证该组内是否有其他实例能在历史设备时区解释同一个链接。 */
internal fun floatingLegacyResolutionFailure(
    assembly: SeriesAssembly.Ready,
    eventId: String,
    times: LegacyOccurrenceTimes,
    historicalStart: Instant,
    selectedId: OccurrenceId,
    expander: DefaultSeriesExpander,
    guard: BudgetGuard,
): LegacyResolveResult? {
    val series = assembly.series
    val zone = series.systemZone
    val includeMaster = series.components.any { it.ref.event.id == eventId && it.rid == null }
    val (_, _, targetDay, targetInstant) = times
    val envelope = Duration.ofHours(36)
    val window = QueryWindow(
        DateRange(LocalDate.EPOCH, LocalDate.EPOCH),
        InstantRange(historicalStart.minus(envelope), historicalStart.plus(envelope).plusNanos(1)),
    )
    val expanded = expander.expand(series, window, guard)
    if (!expanded.complete) return LegacyResolveResult.Indeterminate(expanded.reasons.first())
    val subjects = expanded.items.associateByTo(linkedMapOf()) { it.id }

    // 改期可能把真正起点移出宽窗，原浮动槽仍能匹配旧瞬时。
    if (times.hasSource) {
        for (slot in series.overrides.keys) {
            guard.charge(1)?.let { return LegacyResolveResult.Indeterminate(it) }
            if (slot !is RecurrenceSlot.FloatingWall || !mayBeOldWall(slot.wall, historicalStart)) continue
            val id = OccurrenceId.Recurring(series.key, slot)
            if (id == selectedId || id in subjects) continue
            when (val result = expander.resolve(series, id, guard)) {
                is ResolveResult.Indeterminate -> return LegacyResolveResult.Indeterminate(result.reason)
                ResolveResult.Absent -> Unit
                is ResolveResult.Found -> subjects[id] = result.occurrence
            }
        }
    }
    for (other in subjects.values) {
        if (other.id == selectedId || !other.matchesOwner(eventId, includeMaster)) continue
        val slot = (other.id as? OccurrenceId.Recurring)?.originalSlot
        val wall = series.floatingStart(other)
        val originalCouldMatch = times.hasSource && slot is RecurrenceSlot.FloatingWall &&
            mayBeOldWall(slot.wall, historicalStart)
        val finalCouldMatch = wall != null && mayBeOldWall(wall, historicalStart)
        if (!originalCouldMatch && !finalCouldMatch) continue
        if (targetDay != null && !matchesStart(other, listOf(targetDay), null)) continue
        if (targetInstant != null &&
            !matchesStart(other, midnightDates(targetInstant, zone), targetInstant) &&
            (wall == null || !mayBeOldWall(wall, targetInstant))) continue
        return LegacyResolveResult.Expired
    }
    return null
}

private fun ResolvedOccurrence.matchesOwner(eventId: String, includeMaster: Boolean): Boolean =
    ownerEvent.id == eventId || (includeMaster && seriesMasterEvent?.id == eventId)

internal fun ResolvedSeries.hasFloatingComponents(): Boolean = components.any {
    val start = it.parsed?.dtStart
    val rid = it.rid
    (start != null && !start.isDateOnly && !start.isUtc && start.tzid == null) ||
        (rid != null && !rid.isDateOnly && !rid.isUtc && rid.tzid == null)
}

private fun ResolvedSeries.floatingStart(occurrence: ResolvedOccurrence): LocalDateTime? {
    val id = occurrence.id
    if (id is OccurrenceId.Recurring && !occurrence.isOverride) {
        return (id.originalSlot as? RecurrenceSlot.FloatingWall)?.wall
    }
    val start = components.firstOrNull { it.ref == occurrence.owner }?.startSlot(systemZone)
    return (start as? RecurrenceSlot.FloatingWall)?.wall
}

private fun mayBeOldWall(wall: LocalDateTime, oldAt: Instant): Boolean =
    Duration.between(wall.toInstant(ZoneOffset.UTC), oldAt).abs() <= Duration.ofHours(18)

private fun matchesSlot(slot: RecurrenceSlot, dates: List<LocalDate>, at: Instant?, zone: ZoneId): Boolean = when (slot) {
    is RecurrenceSlot.CivilDate -> slot.date in dates
    is RecurrenceSlot.ExactInstant -> slot.at == at
    is RecurrenceSlot.FloatingWall -> at != null && slot.wall.atZone(zone).toInstant() == at
}

private fun matchesStart(occurrence: ResolvedOccurrence, dates: List<LocalDate>, at: Instant?): Boolean =
    when (val span = occurrence.span) {
        is DateRange -> span.start in dates
        is InstantRange -> span.start == at
    }

private fun legacyDate(epochDay: Long): LocalDate? = try {
    LocalDate.ofEpochDay(epochDay).takeIf { it.year in 1..9999 }
} catch (_: DateTimeException) {
    null
}

private fun legacyInstant(epochMillis: Long, zone: ZoneId): Instant? =
    Instant.ofEpochMilli(epochMillis).takeIf {
        // 绝对槽取 UTC 年，浮动槽在解释区内可能跨 UTC 年界。
        it.atZone(ZoneOffset.UTC).year in 1..9999 || it.atZone(zone).year in 1..9999
    }

/** 日期跳变可让前一民用日的午夜与当前日的午夜重合。 */
private fun midnightDates(at: Instant?, zone: ZoneId): List<LocalDate> {
    if (at == null) return emptyList()
    val day = at.atZone(zone).toLocalDate()
    return (2L downTo 0L).map { day.minusDays(it) }
        .filter { it.year in 1..9999 && it.atStartOfDay(zone).toInstant() == at }
}

private fun wallsAt(at: Instant, zone: ZoneId) = buildList {
    val wall = at.atZone(zone).toLocalDateTime()
    if (wall.atZone(zone).toInstant() == at) add(wall)
    val transition = zone.rules.previousTransition(at.plusNanos(1))
    if (transition != null && transition.isGap && at < transition.instant.plus(transition.duration)) {
        add(wall.minus(transition.duration))
    }
}

private inline fun validSlot(block: () -> RecurrenceSlot): RecurrenceSlot? = try {
    block()
} catch (_: IllegalArgumentException) {
    null
}
