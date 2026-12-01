package cn.vectory.calwidget.core.series.oracle

import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.temporal.ChronoUnit
import java.time.temporal.TemporalAdjusters.previousOrSame
import java.time.temporal.WeekFields
import java.util.Arrays

private data class Ref(val resource: String, val index: Int, val component: Component, val detached: Boolean) {
    val label: String get() = "$resource:$index"
    val hrefBytes = fixtureHref(resource).toByteArray(Charsets.UTF_8)
}

private val versionOrder = compareBy<Ref>({ it.component.sequence }, { it.component.stamp }, { it.detached })
    .thenComparator { a, b -> Arrays.compareUnsigned(a.hrefBytes, b.hrefBytes) }
    .thenBy { it.index }

private fun Sample.refs(): List<Ref> = resources.flatMap { row ->
    val detached = row.components.all { it.rid != null }
    row.components.mapIndexed { index, component -> Ref(row.id, index, component, detached) }
}

private fun List<Ref>.winningMaster(): Ref? =
    filter { it.component.rid == null }.maxWithOrNull(versionOrder)

private fun List<Ref>.winningOverrides(start: SourceTime?, zone: ZoneId): Map<String, Ref> =
    mapNotNull { ref -> ref.component.rid?.let { it.inDomainOf(start).slot(zone) to ref } }
        .groupBy({ it.first }, { it.second })
        .mapValues { (_, bucket) -> bucket.maxWith(versionOrder) }

internal fun Sample.winningCancelledSlots(): Set<String> {
    val refs = refs()
    return refs.winningOverrides(refs.winningMaster()?.component?.start, zone)
        .filterValues { it.component.cancelled }.keys
}

internal fun Sample.hasUnsupportedRange(): Boolean =
    resources.any { row -> row.components.any { it.rid != null && !it.ridRange.isNullOrEmpty() } }

// Normalize references into the master's identity domain before forming the mathematical set.
private fun SourceTime.inDomainOf(start: SourceTime?): SourceTime = when {
    start is SourceTime.Date -> SourceTime.Date(
        if (this is SourceTime.Zoned) wall.atZone(zone).toLocalDate() else wall.toLocalDate(),
    )
    this is SourceTime.Zoned || start == null -> this
    this is SourceTime.Date -> start.at(day.atTime(start.wall.toLocalTime()))
    start is SourceTime.Zoned -> SourceTime.Zoned(wall, start.zone)
    else -> this
}

private fun SourceTime.at(wall: LocalDateTime): SourceTime = when (this) {
    is SourceTime.Date -> SourceTime.Date(wall.toLocalDate())
    is SourceTime.Floating -> SourceTime.Floating(wall)
    is SourceTime.Zoned -> copy(wall = wall)
}

private fun SourceTime.instant(system: ZoneId): Instant =
    wall.atZone((this as? SourceTime.Zoned)?.zone ?: system).toInstant()

internal fun SourceTime.slot(system: ZoneId): String = when (this) {
    is SourceTime.Date -> "d:$day"
    is SourceTime.Floating -> "w:$wall"
    is SourceTime.Zoned -> "i:${instant(system)}"
}

private fun week(wall: LocalDateTime, rule: Rule) = wall.toLocalDate().with(previousOrSame(rule.weekStart))

// RFC 5545 §3.3.10 defines week one by WKST and at least four days in the year.
private fun Rule.weekFields() = WeekFields.of(weekStart, 4)

private fun period(anchor: LocalDateTime, wall: LocalDateTime, rule: Rule): Long = when (rule.frequency) {
    Frequency.SECONDLY -> ChronoUnit.SECONDS.between(anchor, wall)
    Frequency.MINUTELY -> ChronoUnit.MINUTES.between(anchor.truncatedTo(ChronoUnit.MINUTES), wall)
    Frequency.HOURLY -> ChronoUnit.HOURS.between(anchor.truncatedTo(ChronoUnit.HOURS), wall)
    Frequency.DAILY -> ChronoUnit.DAYS.between(anchor.toLocalDate(), wall.toLocalDate())
    Frequency.WEEKLY -> ChronoUnit.WEEKS.between(week(anchor, rule), week(wall, rule))
    Frequency.MONTHLY -> (wall.year - anchor.year) * 12L + wall.monthValue - anchor.monthValue
    Frequency.YEARLY -> if (rule.weekNumbers.isEmpty()) (wall.year - anchor.year).toLong()
        else rule.weekFields().weekBasedYear().let { (wall.get(it) - anchor.get(it)).toLong() }
}

private fun matches(anchor: LocalDateTime, wall: LocalDateTime, rule: Rule): Boolean {
    if (rule.weekdays.isNotEmpty() && wall.dayOfWeek !in rule.weekdays) return false
    if (rule.weekNumbers.isNotEmpty()) {
        val fields = rule.weekFields()
        val week = wall.get(fields.weekOfWeekBasedYear())
        val year = wall.get(fields.weekBasedYear())
        val lastWeek = LocalDate.of(year, 12, 28).get(fields.weekOfWeekBasedYear())
        if (week !in rule.weekNumbers && week - lastWeek - 1 !in rule.weekNumbers) return false
        if (rule.weekdays.isEmpty() && wall.dayOfWeek != anchor.dayOfWeek) return false
    }
    val negativeDay = wall.dayOfMonth - wall.toLocalDate().lengthOfMonth() - 1
    if (rule.monthDays.isNotEmpty() && wall.dayOfMonth !in rule.monthDays && negativeDay !in rule.monthDays) return false
    if (rule.frequency == Frequency.WEEKLY && rule.weekdays.isEmpty() && wall.dayOfWeek != anchor.dayOfWeek) return false
    if ((rule.frequency == Frequency.MONTHLY || rule.frequency == Frequency.YEARLY && rule.weekNumbers.isEmpty()) &&
        rule.weekdays.isEmpty() && rule.monthDays.isEmpty() && wall.dayOfMonth != anchor.dayOfMonth
    ) return false
    // A week or weekday selection can span months. A month-day alone needs DTSTART's month.
    return rule.frequency != Frequency.YEARLY || rule.weekNumbers.isNotEmpty() ||
        rule.weekdays.isNotEmpty() || wall.month == anchor.month
}

private fun withinUntil(candidate: SourceTime, until: SourceTime?, zone: ZoneId): Boolean = when (until) {
    null -> true
    is SourceTime.Date -> candidate.wall.toLocalDate() <= until.day
    is SourceTime.Floating -> candidate.wall <= until.wall
    is SourceTime.Zoned -> candidate.instant(zone) <= until.instant(zone)
}

private fun ruleStarts(start: SourceTime, sample: Sample): List<SourceTime> {
    val rule = sample.rule ?: return listOf(start)
    val anchor = start.wall
    val subday = rule.frequency in listOf(Frequency.SECONDLY, Frequency.MINUTELY, Frequency.HOURLY)
    val zone = (start as? SourceTime.Zoned)?.zone ?: sample.zone
    // Include dates before DTSTART in its first bucket. BYSETPOS ranks the whole bucket.
    val seed = if (subday) anchor.truncatedTo(ChronoUnit.HOURS)
        else anchor.toLocalDate().minusDays(366).atTime(anchor.toLocalTime())
    val timeline = generateSequence(seed) { if (subday) it.plusSeconds(1) else it.plusDays(1) }
        .takeWhile { it < sample.horizon }
    val lastCompletePeriod = period(anchor, sample.horizon, rule) - 1
    val buckets = timeline.filter { wall ->
        val position = period(anchor, wall, rule)
        val timeMatches = when (rule.frequency) {
            Frequency.MINUTELY -> wall.second == anchor.second
            Frequency.HOURLY -> wall.minute == anchor.minute && wall.second == anchor.second
            else -> true
        }
        position in 0..lastCompletePeriod && position % rule.interval == 0L && timeMatches &&
            matches(anchor, wall, rule) && (start is SourceTime.Date || zone.rules.getValidOffsets(wall).isNotEmpty())
    }.groupBy { period(anchor, it, rule) }

    val starts = (sequenceOf(start) + buckets.values.asSequence().flatMap { bucket ->
        val selected = if (rule.positions.isEmpty()) bucket else rule.positions.mapNotNull { pos ->
            bucket.getOrNull(if (pos > 0) pos - 1 else bucket.size + pos)
        }.distinct().sorted()
        selected.asSequence().filter { it >= anchor }.map { start.at(it) }
    }).filter { withinUntil(it, rule.until, sample.zone) }
        .distinctBy { it.slot(sample.zone) }.take(rule.count ?: Int.MAX_VALUE).toList()

    val untilWall = (rule.until as? SourceTime.Zoned)?.instant(sample.zone)?.atZone(zone)?.toLocalDateTime()
        ?: rule.until?.wall
    // The generator fixtures include the final ranking bucket, even with inclusive UNTIL.
    check(untilWall != null && period(anchor, untilWall, rule) <= lastCompletePeriod || starts.size == rule.count) {
        "Unproven oracle horizon: ${sample.horizon}, rule=$rule, starts=$starts"
    }
    return starts
}

internal fun enumerate(sample: Sample): List<ExpectedOccurrence> {
    require(!sample.hasUnsupportedRange()) { "RANGE cannot be enumerated as a single-slot override" }
    val refs = sample.refs()
    val master = refs.winningMaster()
    if (master?.component?.cancelled == true) return emptyList()
    val start = master?.component?.start
    val base = (start?.let { ruleStarts(it, sample) }.orEmpty() + sample.dates.map { it.inDomainOf(start) })
        .associateBy { it.slot(sample.zone) }
    val overrides = refs.winningOverrides(start, sample.zone)
    val (dayExclusions, slotExclusions) = sample.exclusions.partition {
        it is SourceTime.Date && start != null && start !is SourceTime.Date
    }
    val excludedDays = dayExclusions.map { it.wall.toLocalDate() }.toSet()
    val excluded = slotExclusions.map { it.inDomainOf(start).slot(sample.zone) }.toSet()
    val dayZone = (start as? SourceTime.Zoned)?.zone ?: sample.zone
    val single = sample.rule == null && sample.dates.isEmpty() && overrides.isEmpty()
    return (base.keys + overrides.keys).mapNotNull { slot ->
        val winner = overrides[slot] ?: checkNotNull(master)
        if (slot in excluded || winner.component.cancelled) return@mapNotNull null
        if (excludedDays.isNotEmpty()) {
            val day = if (slot.startsWith("i:")) Instant.parse(slot.substring(2)).atZone(dayZone).toLocalDate()
                else LocalDate.parse(slot.substring(2).take(10))
            if (day in excludedDays) return@mapNotNull null
        }
        val time = if (winner == master) base.getValue(slot) else checkNotNull(winner.component.start)
        val length = winner.component.length
        val endpoints = if (time is SourceTime.Date) time.day.toString() to time.day.plusDays(length.toDays()).toString()
        else time.instant(sample.zone).let { it.toString() to it.plus(length).toString() }
        val fields = winner.component.fields
        ExpectedOccurrence(if (single) "s" else slot, endpoints.first, endpoints.second, winner.label,
            master?.label, fields.copy(alarms = fields.alarms.mapIndexed { i, alarm -> "$i:$alarm" }))
    }
}
