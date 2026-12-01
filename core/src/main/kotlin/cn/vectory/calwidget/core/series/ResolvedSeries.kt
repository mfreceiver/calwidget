package cn.vectory.calwidget.core.series

import cn.vectory.calwidget.core.model.Event
import java.time.LocalDate
import java.time.ZoneId
import java.util.Collections

data class CompiledExclusions(val slots: Set<RecurrenceSlot>, val days: Set<LocalDate>) {
    fun excludes(slot: RecurrenceSlot, masterZone: ZoneId): Boolean =
        slot in slots || (days.isNotEmpty() && when (slot) {
            is RecurrenceSlot.CivilDate -> slot.date in days
            is RecurrenceSlot.ExactInstant -> slot.at.atZone(masterZone).toLocalDate() in days
            is RecurrenceSlot.FloatingWall -> slot.wall.toLocalDate() in days
        })
}

data class ResolvedSeries(
    val key: SeriesKey,
    val systemZone: ZoneId,
    val master: ComponentSpec?,
    val rdates: Set<RecurrenceSlot>,
    val exclusions: CompiledExclusions,
    val overrides: Map<RecurrenceSlot, ComponentSpec>,
    val cancelledSlots: Set<RecurrenceSlot>,
    val components: List<ComponentSpec>,
    val recurring: Boolean,
)

data class ResolvedOccurrence(
    val id: OccurrenceId,
    val span: TimeSpan,
    val effective: EffectiveEvent,
    val owner: ComponentRef,
    val master: ComponentRef?,
) {
    init {
        require(when (span) {
            is DateRange -> span.start < span.endExcl
            is InstantRange -> span.start < span.endExcl
        })
    }

    val ownerEvent: Event get() = owner.event
    val seriesMasterEvent: Event? get() = master?.event
    val isOverride: Boolean get() = owner != master
    val isRecurringSeries: Boolean get() = id is OccurrenceId.Recurring
}

// 设计条款 B 的解释：保留 data class 签名；公开构造和 copy 的调用方须传入不可变快照。
internal fun <T> snapshotList(values: Collection<T>): List<T> = Collections.unmodifiableList(ArrayList(values))
internal fun <T> snapshotSet(values: Collection<T>): Set<T> = Collections.unmodifiableSet(LinkedHashSet(values))
internal fun <K, V> snapshotMap(values: Map<K, V>): Map<K, V> = Collections.unmodifiableMap(LinkedHashMap(values))
