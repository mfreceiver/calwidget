package cn.vectory.calwidget.core.storage

import cn.vectory.calwidget.core.domain.AlarmId
import cn.vectory.calwidget.core.domain.PersistedReminderKeys
import cn.vectory.calwidget.core.domain.ReminderPlanner
import cn.vectory.calwidget.core.series.AlarmSpec
import cn.vectory.calwidget.core.series.BudgetGuard
import cn.vectory.calwidget.core.series.DateRange
import cn.vectory.calwidget.core.series.DefaultSeriesExpander
import cn.vectory.calwidget.core.series.DisplayAlarm
import cn.vectory.calwidget.core.series.InstantRange
import cn.vectory.calwidget.core.series.OccurrenceId
import cn.vectory.calwidget.core.series.RecurrenceSlot
import cn.vectory.calwidget.core.series.ResolvedOccurrence
import cn.vectory.calwidget.core.series.SeriesAssembly
import cn.vectory.calwidget.core.series.snapshotSet
import java.time.DateTimeException
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

internal fun verifyLegacyFired(
    groups: LegacySeriesGroups,
    occurrences: List<ResolvedOccurrence>,
    firedAtMs: Map<String, Long>,
    expander: DefaultSeriesExpander,
    guard: BudgetGuard,
): Set<String> {
    val requested = occurrences.filter { it.effective.alarms.isNotEmpty() }.associateBy { it.id }
    if (requested.isEmpty() || firedAtMs.isEmpty()) return emptySet()
    val owners = requested.values.associate { it.ownerEvent.id to it.ownerEvent }
    val verified = linkedSetOf<String>()
    firedKeys@ for ((key, firedMs) in firedAtMs) {
        val fields = key.split('|', limit = 4)
        if (fields.size != 3) continue
        val owner = owners[fields[0]] ?: continue
        val minutes = fields[2].toIntOrNull()
        if (minutes?.toString() != fields[2] && fields[2] != "abs") continue

        val sourceDate = parseDate(fields[1])
        val sourceAt = if (sourceDate == null) parseInstant(fields[1]) ?: continue else null
        val ref = LegacyOccurrenceRef(owner.id, sourceAt?.toEpochMilli(), sourceDate?.toEpochDay())
        val modes = if (sourceDate == null) listOf(LegacyMatchMode.PUBLISHED_FIRED, LegacyMatchMode.CANDIDATE_FIRED)
        else listOf(LegacyMatchMode.CANDIDATE_FIRED)
        val fired = Instant.ofEpochMilli(firedMs)
        val matches = linkedSetOf<Pair<AlarmId, Instant>>()
        for (group in groups.forResource(owner)) {
            val assembly = group as? SeriesAssembly.Ready ?: continue@firedKeys
            // 旧瞬时键不能证明浮动时间使用过哪个设备时区。
            if (sourceAt != null && assembly.series.hasFloatingComponents()) continue@firedKeys
            val zone = assembly.series.systemZone
            for (mode in modes) {
                val evidence = findLegacyOccurrences(assembly, ref, expander, guard, mode)
                if (evidence.reason != null) continue@firedKeys
                for (occurrence in evidence.items) {
                    if ((occurrence.id as? OccurrenceId.Recurring)?.originalSlot is RecurrenceSlot.FloatingWall ||
                        assembly.series.components.any { it.ref == occurrence.owner && it.startSlot(zone) is RecurrenceSlot.FloatingWall }
                    ) continue@firedKeys
                    for (alarm in occurrence.effective.alarms) {
                        val currentAt = ReminderPlanner.triggerAt(occurrence, alarm, zone) ?: continue
                        val oldAt = legacyTriggerAt(occurrence, alarm, currentAt, zone, minutes, mode) ?: continue
                        val earliest = if (minutes == null) oldAt.minusSeconds(60) else oldAt
                        if (fired < earliest || fired > oldAt.plus(ReminderPlanner.LATE_GRACE)) continue
                        matches += AlarmId(occurrence.id, alarm.index, alarm.trigger) to currentAt
                    }
                }
            }
        }
        val (id, expectedAt) = matches.singleOrNull() ?: continue
        if (id.occurrenceId in requested) {
            verified += PersistedReminderKeys.legacyFired(id, expectedAt)
        }
    }
    return snapshotSet(verified)
}

private fun legacyTriggerAt(
    occurrence: ResolvedOccurrence,
    alarm: DisplayAlarm,
    currentAt: Instant,
    zone: ZoneId,
    minutes: Int?,
    mode: LegacyMatchMode,
): Instant? = try {
    when (val spec = alarm.trigger) {
        is AlarmSpec.Absolute -> currentAt.takeIf { minutes == null }
        is AlarmSpec.Relative -> {
            val offsetMinutes = spec.offset.toMinutes()
            val (oldMinutes, oldAt) = when (val span = occurrence.span) {
                is InstantRange -> -offsetMinutes to span.start.plusSeconds(Math.multiplyExact(offsetMinutes, 60L))
                is DateRange -> {
                    val midnight = span.start.atStartOfDay(zone).toInstant()
                    if (mode == LegacyMatchMode.PUBLISHED_FIRED) {
                        -offsetMinutes to midnight.plusSeconds(Math.multiplyExact(offsetMinutes, 60L))
                    } else {
                        val at = span.start.atStartOfDay().plusMinutes(offsetMinutes).atZone(zone).toInstant()
                        Duration.between(midnight, at).toMinutes() to at
                    }
                }
            }
            oldAt.takeIf { oldMinutes == minutes?.toLong() }
        }
    }
} catch (_: DateTimeException) {
    null
} catch (_: ArithmeticException) {
    null
}

private fun parseDate(text: String): LocalDate? = try {
    LocalDate.parse(text).takeIf { it.year in 1..9999 && it.toString() == text }
} catch (_: DateTimeException) {
    null
}

private fun parseInstant(text: String): Instant? = try {
    Instant.parse(text).takeIf { it.nano == 0 && it.atZone(java.time.ZoneOffset.UTC).year in 1..9999 && it.toString() == text }
} catch (_: DateTimeException) {
    null
}

internal fun snoozeTodoId(key: String): String? = PersistedReminderKeys.snoozeTodoId(key)
internal fun firedTodoId(key: String): String? = PersistedReminderKeys.firedTodoId(key)
internal fun moveSnoozeTodoKey(key: String, fromId: String, toId: String): String? = PersistedReminderKeys.moveSnooze(key, fromId, toId)
internal fun moveFiredTodoKey(key: String, fromId: String, toId: String): String? = PersistedReminderKeys.moveFired(key, fromId, toId)
