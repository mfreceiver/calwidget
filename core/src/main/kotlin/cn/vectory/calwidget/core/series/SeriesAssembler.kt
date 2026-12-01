package cn.vectory.calwidget.core.series

import cn.vectory.calwidget.core.ical.IcsDateTime
import cn.vectory.calwidget.core.ical.ResolvedDateTime
import cn.vectory.calwidget.core.ical.Rrule
import cn.vectory.calwidget.core.ical.RruleValidationException
import cn.vectory.calwidget.core.model.Event
import java.time.DateTimeException
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset

sealed interface SeriesAssembly {
    data class Ready(
        val series: ResolvedSeries,
        /** 所有已翻译的 RID，包括落选副本，供事务按来源序位清理。 */
        val originalSlots: Map<ComponentRef, RecurrenceSlot>,
    ) : SeriesAssembly

    data class Unavailable(val reason: StopReason) : SeriesAssembly
}

class SeriesAssembler {
    private val normalizer = ResourceNormalizer()

    /**
     * 从快照内的完整资源组按原文 UID 分桶。调用方负责从可见存活的行采集快照。
     */
    fun assemble(
        events: Collection<Event>,
        systemZone: ZoneId,
    ): Map<SeriesKey, SeriesAssembly> {
        val groups = events.groupBy { it.id }.values.flatMap { versions ->
            val rows = versions.distinct()
            val sources = rows.flatMap(normalizer::read)
            if (rows.size == 1) sources else sources.map { it.copy(ambiguousIdentity = true) }
        }.groupBy { it.key }
        val ordered = groups.keys.sortedWith { a, b ->
            OccurrenceIdOrder.compare(OccurrenceId.Single(a), OccurrenceId.Single(b))
        }
        return snapshotMap(ordered.associateWith { key ->
            try {
                assembleGroup(key, groups.getValue(key), systemZone)
            } catch (stop: AssemblyStopped) {
                SeriesAssembly.Unavailable(stop.reason)
            } catch (error: RruleValidationException) {
                SeriesAssembly.Unavailable(error.reason)
            } catch (_: IllegalArgumentException) {
                SeriesAssembly.Unavailable(StopReason.INVALID_DATA)
            } catch (_: DateTimeException) {
                SeriesAssembly.Unavailable(StopReason.INVALID_DATA)
            } catch (_: ArithmeticException) {
                SeriesAssembly.Unavailable(StopReason.INVALID_DATA)
            }
        })
    }

    private fun assembleGroup(
        key: SeriesKey,
        sources: List<SourceComponent>,
        systemZone: ZoneId,
    ): SeriesAssembly.Ready {
        if (sources.any { it.ridRange != null }) throw AssemblyStopped(StopReason.UNSUPPORTED)
        if (sources.any { it.ambiguousIdentity }) throw AssemblyStopped(StopReason.INVALID_DATA)
        val masters = sources.filterNot { it.hasRid }
        val masterResources = masters.map { it.ref.event.id }.toSet()
        val masterSource = masters.maxWithOrNull(masterVersionOrder)
        val uniqueMasterZones = masterSource?.zones?.takeIf { masterResources.size == 1 }
        val components = sources.sortedWith(sourceOrder).associateWith { source ->
            val inherited = uniqueMasterZones?.takeIf { source.hasRid && source.ref.event.id !in masterResources }
            normalizer.bind(source, systemZone, inherited)
        }
        val master = masterSource?.let(components::getValue)
        val start = master?.parsed?.dtStart
        val masterZone = master?.startZone(ZoneOffset.UTC) ?: ZoneOffset.UTC
        val hasRecurrence = sources.any { it.hasRid } ||
            masterSource?.node?.let { it.prop("RRULE") != null || it.prop("RDATE") != null } == true

        if (masterSource != null && master != null && !master.cancelled) {
            validateStart(masterSource, master, systemZone)
            masterSource.ruleProblem()?.let { throw AssemblyStopped(it) }
            val parsed = checkNotNull(master.parsed)
            parsed.rrule?.let { Rrule.parseForSeries(it, parsed.dtStart.isDateOnly) }
            if (masterSource.hasInvalidBaseLists()) throw AssemblyStopped(StopReason.INVALID_DATA)
        }

        val versionOrder = versionOrder(masterResources)
        val winners = mutableMapOf<RecurrenceSlot, SourceComponent>()
        val originalSlots = mutableMapOf<ComponentRef, RecurrenceSlot>()
        for ((source, component) in components) {
            val rid = source.rid ?: continue
            val slot = compileReference(rid, start, component.zones, masterZone)
            originalSlots[source.ref] = slot
            val previous = winners[slot]
            if (previous == null || versionOrder.compare(source, previous) > 0) winners[slot] = source
        }

        val overrides = linkedMapOf<RecurrenceSlot, ComponentSpec>()
        val cancelledSlots = linkedSetOf<RecurrenceSlot>()
        for (slot in winners.keys.sortedWith(RecurrenceSlotOrder)) {
            val source = winners.getValue(slot)
            val winner = components.getValue(source)
            if (winner.cancelled) {
                cancelledSlots += slot
            } else {
                validateStart(source, winner, systemZone)
                overrides[slot] = winner
            }
        }

        val activeMaster = master?.takeUnless { it.cancelled }
        val rdates = activeMaster?.let {
            val parsed = checkNotNull(it.parsed)
            parsed.rdates.map { date -> compileReference(date, parsed.dtStart, it.zones, masterZone) }
                .sortedWith(RecurrenceSlotOrder)
        }.orEmpty()
        val exclusions = activeMaster?.let {
            val parsed = checkNotNull(it.parsed)
            compile(ExclusionInput(parsed.dtStart, parsed.exdates, it.zones), masterZone)
        } ?: CompiledExclusions(emptySet(), emptySet())
        return SeriesAssembly.Ready(
            ResolvedSeries(
                key, systemZone, master, snapshotSet(rdates), exclusions, snapshotMap(overrides),
                snapshotSet(cancelledSlots), snapshotList(components.values), hasRecurrence,
            ),
            snapshotMap(originalSlots),
        )
    }

    private fun validateStart(source: SourceComponent, component: ComponentSpec, systemZone: ZoneId) {
        if (component.parsed == null || source.hasInvalidStart()) throw AssemblyStopped(StopReason.INVALID_DATA)
        component.startSlot(systemZone) // 验证源槽的年域（绝对时间取 UTC 年）。
        component.span(systemZone)
    }

    private companion object {
        val sourceOrder = Comparator<SourceComponent> { a, b ->
            val resource = compareResource(a.ref.event, b.ref.event)
            if (resource != 0) resource else a.ref.index.compareTo(b.ref.index)
        }
        val masterVersionOrder = versionOrder(emptySet())

        fun versionOrder(masterResources: Set<String>) = Comparator<SourceComponent> { a, b ->
            val version = compareValuesBy(a, b, { it.sequence }, { it.stamp }, {
                it.hasRid && it.ref.event.id !in masterResources
            })
            if (version != 0) version else sourceOrder.compare(a, b)
        }

        fun compareResource(a: Event, b: Event): Int {
            val first = a.remoteHref
            val second = b.remoteHref
            // 设计条款 C（唯一胜者）的解释：href 由仓储规范化；未上传的 id 位于独立的较低键域。
            return when {
                first == null && second == null -> compareUtf8(a.id, b.id)
                first == null -> -1
                second == null -> 1
                else -> compareUtf8(first, second)
            }
        }
    }
}

internal data class ExclusionInput(
    val start: IcsDateTime,
    val values: List<IcsDateTime>,
    val zones: ResourceZoneResolver,
)

internal fun compile(input: ExclusionInput, masterZone: ZoneId): CompiledExclusions {
    val slots = mutableSetOf<RecurrenceSlot>()
    val days = mutableSetOf<LocalDate>()
    for (value in input.values) {
        if (value.isDateOnly && !input.start.isDateOnly) {
            days += value.localDate
        } else {
            slots += compileReference(value, input.start, input.zones, masterZone)
        }
    }
    return CompiledExclusions(snapshotSet(slots.sortedWith(RecurrenceSlotOrder)), snapshotSet(days.sorted()))
}

private fun compileReference(
    value: IcsDateTime,
    start: IcsDateTime?,
    zones: ResourceZoneResolver,
    masterZone: ZoneId,
): RecurrenceSlot {
    if (start == null) return value.toSourceSlot(zones)
    if (start.isDateOnly) {
        val date = if (value.tzid != null && !value.isUtc && !value.isDateOnly) {
            val resolved = zones.resolve(value, ZoneOffset.UTC) as ResolvedDateTime.AtInstant
            resolved.instant.atZone(resolved.zone).toLocalDate()
        } else {
            value.localDate
        }
        return RecurrenceSlot.CivilDate(date)
    }
    if (!value.isDateOnly && !value.isFloating) return value.toSourceSlot(zones)

    val wall = if (value.isDateOnly) value.localDate.atTime(start.localDateTime.toLocalTime()) else value.localDateTime
    return if (start.isFloating) {
        RecurrenceSlot.FloatingWall(wall)
    } else {
        RecurrenceSlot.ExactInstant(wall.atZone(masterZone).toInstant())
    }
}

private class AssemblyStopped(val reason: StopReason) : RuntimeException()
