package cn.vectory.calwidget.core.series

import cn.vectory.calwidget.core.ical.DefaultTimezoneResolver
import cn.vectory.calwidget.core.ical.IcsDateTime
import cn.vectory.calwidget.core.ical.IcsDuration
import cn.vectory.calwidget.core.ical.ParsedVEvent
import cn.vectory.calwidget.core.ical.ResolvedDateTime
import cn.vectory.calwidget.core.model.Event
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit

data class ComponentRef(val event: Event, val index: Int) {
    init { require(index >= 0) }
}

sealed interface AlarmSpec {
    data class Relative(val offset: Duration) : AlarmSpec
    data class Absolute(val fireAt: Instant) : AlarmSpec
}

data class DisplayAlarm(val index: Int, val trigger: AlarmSpec) {
    init { require(index >= 0) }
}

data class EffectiveEvent(
    val summary: String,
    val location: String?,
    val description: String?,
    val alarms: List<DisplayAlarm>,
)

data class ComponentSpec(
    val ref: ComponentRef,
    val rid: IcsDateTime?,
    val sequence: Int,
    val stamp: Instant?,
    val cancelled: Boolean,
    val parsed: ParsedVEvent?,
    val zones: ResourceZoneResolver,
    val effective: EffectiveEvent,
    val ridRange: String? = null,
) {
    @Suppress("UNUSED_PARAMETER")
    fun startSlot(systemZone: ZoneId): RecurrenceSlot? = parsed?.dtStart?.toSourceSlot(zones)

    fun startZone(systemZone: ZoneId): ZoneId {
        val start = parsed?.dtStart ?: return systemZone
        return when {
            start.isUtc -> DefaultTimezoneResolver.utc
            start.tzid != null && !start.isDateOnly -> zones.resolve(start.tzid)
            else -> systemZone
        }
    }

    /** 该组件自身的区间。重复基槽重用主区间的天数或 Duration。 */
    fun span(systemZone: ZoneId): TimeSpan? = parsed?.componentSpan(systemZone, zones::resolve)
}

internal fun ParsedVEvent.componentSpan(systemZone: ZoneId, zoneOfTzid: (String) -> ZoneId): TimeSpan {
    val duration = duration?.let { runCatching { IcsDuration.parse(it) }.getOrNull() }
    if (dtStart.isDateOnly) {
        val date = dtStart.localDate
        val days = if (hasExplicitEnd) {
            dtEnd?.takeIf { it.isDateOnly }?.let { ChronoUnit.DAYS.between(date, it.localDate) }
        } else {
            duration?.toDays()
        }
        return DateRange(date, date.plusDays(days?.takeIf { it > 0 } ?: 1L))
    }

    val at = (dtStart.resolve(systemZone, zoneOfTzid = zoneOfTzid) as ResolvedDateTime.AtInstant).instant
    val length = if (hasExplicitEnd) {
        val end = dtEnd?.resolve(systemZone, zoneOfTzid = zoneOfTzid) as? ResolvedDateTime.AtInstant
        end?.let { Duration.between(at, it.instant) }
    } else {
        duration
    }
    val positive = length?.takeUnless { it.isZero || it.isNegative } ?: Duration.ofSeconds(1)
    return InstantRange(at, at.plus(positive))
}

internal fun IcsDateTime.toSourceSlot(zones: ResourceZoneResolver): RecurrenceSlot = when {
    isDateOnly -> RecurrenceSlot.CivilDate(localDate)
    isFloating -> RecurrenceSlot.FloatingWall(localDateTime)
    else -> RecurrenceSlot.ExactInstant(toInstant(zones, ZoneOffset.UTC))
}

internal fun IcsDateTime.toInstant(zones: ResourceZoneResolver, systemZone: ZoneId): Instant =
    (zones.resolve(this, systemZone) as ResolvedDateTime.AtInstant).instant

internal val IcsDateTime.isFloating: Boolean get() = !isDateOnly && !isUtc && tzid == null
