package cn.vectory.calwidget.core.series

import cn.vectory.calwidget.core.ical.Rrule
import java.time.ZoneId
import java.time.ZoneOffset

internal data class BaseSeries(
    val master: ComponentSpec,
    val systemZone: ZoneId,
    val rdates: Set<RecurrenceSlot>,
    val rule: Rrule?,
) {
    val startSlot: RecurrenceSlot = master.checkedStartSlot(systemZone)
}

internal sealed interface BaseMembership {
    data object Present : BaseMembership
    data object Absent : BaseMembership
    data class Indeterminate(val reason: StopReason) : BaseMembership
}

/** Proves base-set membership with the surrounding query's allowance. */
internal class SlotMembership(private val guard: BudgetGuard) {
    fun contains(base: BaseSeries, slot: RecurrenceSlot): BaseMembership =
        evaluate({ BaseMembership.Indeterminate(it) }) {
            guard.spend()
            val present = slot in base.rdates || ruleContains(base, slot)
            guard.spend(0)
            if (present) BaseMembership.Present else BaseMembership.Absent
        }

    private fun ruleContains(base: BaseSeries, slot: RecurrenceSlot): Boolean {
        val rule = base.rule ?: return slot == base.startSlot
        val generator = RruleGenerator(base, rule)
        if (slot == base.startSlot) return generator.includesStart
        val wall = generator.wallOf(slot) ?: return false
        var found = false
        generator.walk(wall, wall.plusNanos(1), guard) { candidate ->
            found = candidate == slot
            !found
        }
        return found
    }
}

internal fun ComponentSpec.checkedStartSlot(systemZone: ZoneId): RecurrenceSlot {
    val source = parsed?.dtStart ?: throw EvaluationStopped(StopReason.INVALID_DATA)
    try {
        val date = source.localDate
        checkSlotYear(date.year)
        if (source.isDateOnly) return RecurrenceSlot.CivilDate(date)
        val wall = source.localDateTime
        return if (source.isFloating) {
            RecurrenceSlot.FloatingWall(wall)
        } else {
            val at = source.toInstant(zones, systemZone)
            checkSlotYear(at.atOffset(ZoneOffset.UTC).year)
            RecurrenceSlot.ExactInstant(at)
        }
    } catch (_: IndexOutOfBoundsException) {
        throw EvaluationStopped(StopReason.INVALID_DATA)
    }
}

internal fun checkSlotYear(year: Int) {
    if (year !in 1..9999) throw EvaluationStopped(StopReason.INVALID_DATA)
}
