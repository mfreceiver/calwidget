package cn.vectory.calwidget.core.series.oracle

import java.time.DayOfWeek
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

internal sealed interface SourceTime {
    val wall: LocalDateTime
    data class Date(val day: LocalDate) : SourceTime {
        override val wall: LocalDateTime get() = day.atStartOfDay()
    }
    data class Floating(override val wall: LocalDateTime) : SourceTime
    data class Zoned(override val wall: LocalDateTime, val zone: ZoneId) : SourceTime
}

internal enum class Frequency { SECONDLY, MINUTELY, HOURLY, DAILY, WEEKLY, MONTHLY, YEARLY }
internal data class Rule(
    val frequency: Frequency,
    val interval: Int,
    val count: Int? = null,
    val until: SourceTime? = null,
    val weekdays: Set<DayOfWeek> = emptySet(),
    val monthDays: Set<Int> = emptySet(),
    val positions: List<Int> = emptyList(),
    val weekStart: DayOfWeek = DayOfWeek.MONDAY,
    val weekNumbers: Set<Int> = emptySet(),
)

internal data class OracleWindow(val dates: ClosedOpen<LocalDate>, val instants: ClosedOpen<Instant>)
internal data class ClosedOpen<T : Comparable<T>>(val start: T, val end: T) {
    fun overlaps(other: ClosedOpen<T>): Boolean =
        start < end && other.start < other.end && start < other.end && other.start < end
}

internal data class Fields(
    val summary: String,
    val location: String? = null,
    val description: String? = null,
    val alarms: List<String> = emptyList(),
)

internal data class ExpectedOccurrence(
    val slot: String,
    val start: String,
    val end: String,
    val owner: String,
    val master: String?,
    val fields: Fields,
) {
    fun intersects(window: OracleWindow): Boolean =
        if (start.length == 10) ClosedOpen(LocalDate.parse(start), LocalDate.parse(end)).overlaps(window.dates)
        else ClosedOpen(Instant.parse(start), Instant.parse(end)).overlaps(window.instants)
}

internal data class Component(
    val start: SourceTime?,
    val length: Duration,
    val fields: Fields,
    val rid: SourceTime? = null,
    val sequence: Int = 0,
    val stamp: Instant = Instant.parse("2024-01-01T00:00:00Z"),
    val cancelled: Boolean = false,
    val ridRange: String? = null,
)

internal data class Resource(val id: String, val components: List<Component>)

internal fun fixtureHref(id: String): String = "/calendar/$id.ics"

internal data class Sample(
    val resources: List<Resource>,
    val zone: ZoneId,
    val rule: Rule?,
    val dates: List<SourceTime>,
    val exclusions: List<SourceTime>,
    // Exclusive upper bound on the enumerated master wall timeline. Each rule has
    // an earlier inclusive UNTIL or enough independently enumerated slots for COUNT.
    val horizon: LocalDateTime,
    val wide: OracleWindow,
    val left: OracleWindow,
    val right: OracleWindow,
)

private val dateText = DateTimeFormatter.BASIC_ISO_DATE
private val wallText = DateTimeFormatter.ofPattern("uuuuMMdd'T'HHmmss")
private fun SourceTime.ics(name: String): String = when (this) {
    is SourceTime.Date -> "$name;VALUE=DATE:${dateText.format(day)}"
    is SourceTime.Floating -> "$name:${wallText.format(wall)}"
    is SourceTime.Zoned -> if (zone == ZoneOffset.UTC) "$name:${wallText.format(wall)}Z"
        else "$name;TZID=${zone.id}:${wallText.format(wall)}"
}

private fun Rule.ics(): String = buildString {
    append("RRULE:FREQ=$frequency;INTERVAL=$interval")
    count?.let { append(";COUNT=$it") }
    until?.let { append(";UNTIL=${it.ics("UNTIL").substringAfter(':')}") }
    if (weekNumbers.isNotEmpty()) append(";BYWEEKNO=${weekNumbers.joinToString(",")}")
    if (weekdays.isNotEmpty()) append(";BYDAY=${weekdays.joinToString(",") { it.name.take(2) }}")
    if (monthDays.isNotEmpty()) append(";BYMONTHDAY=${monthDays.joinToString(",")}")
    if (positions.isNotEmpty()) append(";BYSETPOS=${positions.joinToString(",")}")
    if (frequency == Frequency.WEEKLY || weekNumbers.isNotEmpty() && weekStart != DayOfWeek.MONDAY) {
        append(";WKST=${weekStart.name.take(2)}")
    }
}

internal fun Resource.ics(sample: Sample): String = buildList {
    add("BEGIN:VCALENDAR")
    add("VERSION:2.0")
    add("PRODID:-//CalWidget//Oracle fixture//EN")
    for (component in components) {
        add("BEGIN:VEVENT")
        add("UID:oracle")
        add("DTSTAMP:${wallText.withZone(ZoneOffset.UTC).format(component.stamp)}Z")
        add("SEQUENCE:${component.sequence}")
        component.rid?.let {
            val name = component.ridRange?.let { range -> "RECURRENCE-ID;RANGE=$range" } ?: "RECURRENCE-ID"
            add(it.ics(name))
        }
        component.start?.let {
            add(it.ics("DTSTART"))
            val duration = if (it is SourceTime.Date) "P${component.length.toDays()}D" else component.length.toString()
            add("DURATION:$duration")
        }
        if (component.cancelled) add("STATUS:CANCELLED")
        if (component.rid == null) {
            sample.rule?.let { add(it.ics()) }
            sample.dates.forEach { add(it.ics("RDATE")) }
            sample.exclusions.forEach { add(it.ics("EXDATE")) }
        }
        add("SUMMARY:${component.fields.summary}")
        component.fields.location?.let { add("LOCATION:$it") }
        component.fields.description?.let { add("DESCRIPTION:$it") }
        component.fields.alarms.forEach { trigger ->
            add("BEGIN:VALARM")
            add("ACTION:DISPLAY")
            add("DESCRIPTION:fixture")
            if (trigger.startsWith("P") || trigger.startsWith("-P")) {
                add("TRIGGER:${trigger.replace("PT-", "-PT")}")
            } else {
                val at = Instant.parse(trigger)
                add("TRIGGER;VALUE=DATE-TIME:${wallText.withZone(ZoneOffset.UTC).format(at)}Z")
            }
            add("END:VALARM")
        }
        add("END:VEVENT")
    }
    add("END:VCALENDAR")
}.joinToString("\r\n", postfix = "\r\n")
