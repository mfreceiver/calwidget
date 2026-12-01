package cn.vectory.calwidget.core.series

import cn.vectory.calwidget.core.ical.Rrule
import cn.vectory.calwidget.core.ical.RruleFreq
import cn.vectory.calwidget.core.ical.RruleUntil
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit
import java.time.temporal.TemporalAdjusters.previousOrSame
import java.util.TreeSet

/** Arithmetic and candidate selection in the master's wall domain. */
internal class RruleGenerator(base: BaseSeries, private val rule: Rrule) {
    private val startSlot = base.startSlot
    private val source = checkNotNull(base.master.parsed).dtStart
    private val allDay = source.isDateOnly
    private val zone = base.master.startZone(base.systemZone)
    private val zoneRules = zone.rules
    private val start = if (allDay) source.localDate.atStartOfDay() else source.localDateTime
    private val absoluteStart = startSlot as? RecurrenceSlot.ExactInstant
    private val repeatedStartWall = absoluteStart?.at?.atZone(zone)?.toLocalDateTime()
    private val unit = rule.freq.unit
    private val interval = rule.interval.toLong()
    private val weekYear = rule.freq == RruleFreq.YEARLY && rule.byWeekNo.isNotEmpty()
    private val anchor = when (rule.freq) {
        RruleFreq.SECONDLY, RruleFreq.MINUTELY, RruleFreq.HOURLY -> start.truncatedTo(unit)
        RruleFreq.DAILY -> start.toLocalDate().atStartOfDay()
        RruleFreq.WEEKLY -> start.toLocalDate().with(previousOrSame(rule.wkst)).atStartOfDay()
        RruleFreq.MONTHLY -> start.toLocalDate().withDayOfMonth(1).atStartOfDay()
        RruleFreq.YEARLY -> LocalDate.of(start.year, 1, 1).atStartOfDay()
    }
    private val untilEnd: LocalDateTime = when (val until = rule.until) {
        null -> LocalDateTime.MAX
        is RruleUntil.OnDate -> until.date.plusDays(1).atStartOfDay()
        is RruleUntil.AtTime -> when {
            allDay -> until.localDateTime.toLocalDate().plusDays(1).atStartOfDay()
            until.zone == null -> until.localDateTime.plusNanos(1)
            else -> wallCutoff(until.toInstant(zone).plusNanos(1), zone)
        }
    }

    val includesStart: Boolean = when (val until = rule.until) {
        is RruleUntil.AtTime -> if (!allDay && until.zone != null) {
            (absoluteStart?.at ?: start.atZone(zone).toInstant()) <= until.toInstant(zone)
        } else {
            start < untilEnd
        }
        else -> start < untilEnd
    }

    private val byMonth = rule.byMonth.toSet()
    private val byMonthDay = rule.byMonthDay.toSet()
    private val byYearDay = rule.byYearDay.toSet()
    private val byWeekNo = rule.byWeekNo.toSet()
    private val byDay = rule.byDay.distinct()
    private val bySetPos = rule.bySetPos.toSet()

    /** Returns the rule wall for a matching identity type, including validation of fold choice. */
    fun wallOf(slot: RecurrenceSlot): LocalDateTime? = when (startSlot) {
        is RecurrenceSlot.CivilDate -> (slot as? RecurrenceSlot.CivilDate)?.date?.atStartOfDay()
        is RecurrenceSlot.FloatingWall -> (slot as? RecurrenceSlot.FloatingWall)?.wall
        is RecurrenceSlot.ExactInstant -> (slot as? RecurrenceSlot.ExactInstant)?.let { exact ->
            exact.at.atZone(zone).toLocalDateTime().takeIf { it.atZone(zone).toInstant() == exact.at }
        }
    }

    /**
     * Traverses only later rule slots. The explicit DTSTART has already consumed ordinal 1.
     * [emit] returns false when the caller has enough evidence. Bounds select output in the
     * wall domain; with COUNT, earlier valid slots still consume their ordinals.
     */
    fun walk(
        from: LocalDateTime,
        to: LocalDateTime,
        guard: BudgetGuard,
        emit: (RecurrenceSlot) -> Boolean,
    ) = walkWalls(from, to, interval, guard) { emit(slotAt(it)) }

    private fun walkWalls(
        from: LocalDateTime,
        to: LocalDateTime,
        step: Long,
        guard: BudgetGuard,
        emit: (LocalDateTime) -> Boolean,
    ) {
        val end = minOf(to, untilEnd)
        if (!includesStart || end <= maxOf(start, from) || rule.count == 1) return
        if (rule.freq.isSubDaily) {
            walkSubDaily(from, end, step, guard, emit)
            return
        }

        val limit = rule.count?.toLong() ?: Long.MAX_VALUE
        var ordinal = 1L
        var index = if (rule.count == null) periodIndex(from, step) else 0
        val lastIndex = if (end == LocalDateTime.MAX) Long.MAX_VALUE else periodIndex(end, step)
        val maxOffset = unit.between(anchor, LocalDateTime.MAX)
        while (index <= lastIndex) {
            val offset = checkedStepProduct(index, step)
            if (offset > maxOffset) throw EvaluationStopped(StopReason.INVALID_DATA)
            val period = anchor.plus(offset, unit)
            val bounds = datesInPeriod(period.toLocalDate())
            if (bounds.first.atStartOfDay() >= end) return
            guard.spend()
            val weekCount = if (weekYear) ChronoUnit.WEEKS.between(bounds.first, bounds.second).toInt() else 0
            val candidates = ArrayList<LocalDateTime>()
            var day = bounds.first
            while (day < bounds.second) {
                guard.spend()
                val wall = day.atTime(start.toLocalTime())
                if (matchesDate(day, period.year, weekCount, bounds.first, guard) &&
                    (allDay || zoneRules.getValidOffsets(wall).isNotEmpty())
                ) candidates += wall
                day = day.plusDays(1)
            }
            for (wall in selected(candidates, guard)) {
                if (wall >= end) return
                if (wall < start || wall == repeatedStartWall || wall == start) continue
                ordinal++
                if (wall >= from) {
                    guard.spend()
                    if (!emit(wall)) return
                }
                if (ordinal == limit) return
            }
            index++
        }
    }

    private fun periodIndex(wall: LocalDateTime, step: Long): Long {
        if (wall <= anchor) return 0L
        val date = wall.toLocalDate()
        val target = when (rule.freq) {
            RruleFreq.WEEKLY -> date.with(previousOrSame(rule.wkst)).atStartOfDay()
            RruleFreq.MONTHLY -> date.withDayOfMonth(1).atStartOfDay()
            RruleFreq.YEARLY -> {
                val year = if (!weekYear) date.year else when {
                    date < weekOne(date.year) -> date.year - 1
                    date >= weekOne(date.year + 1) -> date.year + 1
                    else -> date.year
                }
                LocalDate.of(year, 1, 1).atStartOfDay()
            }
            else -> date.atStartOfDay()
        }
        return maxOf(0L, unit.between(anchor, target) / step)
    }

    private fun datesInPeriod(day: LocalDate): Pair<LocalDate, LocalDate> = when (rule.freq) {
        RruleFreq.DAILY -> day to day.plusDays(1)
        RruleFreq.WEEKLY -> day to day.plusWeeks(1)
        RruleFreq.MONTHLY -> day to day.plusMonths(1)
        RruleFreq.YEARLY -> if (weekYear) weekOne(day.year) to weekOne(day.year + 1) else day to day.plusYears(1)
        else -> error("Sub-daily periods use a wall grid")
    }

    private fun weekOne(year: Int): LocalDate = LocalDate.of(year, 1, 4).with(previousOrSame(rule.wkst))

    private fun matchesDate(day: LocalDate, year: Int, weeks: Int, first: LocalDate, guard: BudgetGuard): Boolean {
        guard.spend()
        if (byMonth.isNotEmpty() && day.monthValue !in byMonth) return false
        if (!matchesNumber(byMonthDay, day.dayOfMonth, day.lengthOfMonth())) return false
        if (rule.freq == RruleFreq.YEARLY && byMonthDay.isNotEmpty() && byMonth.isEmpty() &&
            byYearDay.isEmpty() && !weekYear && day.month != start.month
        ) return false
        if (weeks > 0) {
            val week = (ChronoUnit.DAYS.between(first, day) / 7 + 1).toInt()
            if (!matchesNumber(byWeekNo, week, weeks)) return false
        }
        if (rule.freq == RruleFreq.YEARLY || rule.freq.isSubDaily) {
            if (!matchesNumber(byYearDay, day.dayOfYear, day.lengthOfYear())) return false
        }
        if (byDay.isNotEmpty()) return byDay.any { entry ->
            guard.spend()
            if (entry.day != day.dayOfWeek) return@any false
            if (entry.ordinal == 0 || weekYear) return@any true
            val monthOrdinal = rule.freq == RruleFreq.MONTHLY ||
                rule.freq == RruleFreq.YEARLY && byMonth.isNotEmpty()
            if (!monthOrdinal && rule.freq != RruleFreq.YEARLY) return@any true
            val position = if (monthOrdinal) day.dayOfMonth else day.dayOfYear
            val length = if (monthOrdinal) day.lengthOfMonth() else day.lengthOfYear()
            entry.ordinal == (position - 1) / 7 + 1 || entry.ordinal == -((length - position) / 7 + 1)
        }

        return when (rule.freq) {
            RruleFreq.WEEKLY -> day.dayOfWeek == start.dayOfWeek
            RruleFreq.MONTHLY -> byMonthDay.isNotEmpty() || day.dayOfMonth == start.dayOfMonth
            RruleFreq.YEARLY -> when {
                byYearDay.isNotEmpty() || byMonthDay.isNotEmpty() -> true
                weekYear -> day.dayOfWeek == start.dayOfWeek
                else -> day.dayOfMonth == start.dayOfMonth &&
                    (byMonth.isNotEmpty() || day.month == start.month) && day.year == year
            }
            else -> true
        }
    }

    private fun matchesNumber(values: Set<Int>, position: Int, length: Int): Boolean =
        values.isEmpty() || position in values || position - length - 1 in values

    private fun selected(candidates: List<LocalDateTime>, guard: BudgetGuard): Iterable<LocalDateTime> {
        if (candidates.isEmpty() || bySetPos.isEmpty()) return candidates
        val selected = TreeSet<LocalDateTime>()
        for (position in bySetPos) {
            guard.spend()
            candidates.getOrNull(if (position > 0) position - 1 else candidates.size + position)?.let(selected::add)
        }
        return selected
    }

    private fun slotAt(wall: LocalDateTime): RecurrenceSlot = when (startSlot) {
        is RecurrenceSlot.CivilDate -> {
            checkSlotYear(wall.year)
            RecurrenceSlot.CivilDate(wall.toLocalDate())
        }
        is RecurrenceSlot.ExactInstant -> {
            val at = wall.atZone(zone).toInstant()
            checkSlotYear(at.atOffset(ZoneOffset.UTC).year)
            RecurrenceSlot.ExactInstant(at)
        }
        is RecurrenceSlot.FloatingWall -> {
            checkSlotYear(wall.year)
            RecurrenceSlot.FloatingWall(wall)
        }
    }

    private fun walkSubDaily(
        from: LocalDateTime,
        to: LocalDateTime,
        step: Long,
        guard: BudgetGuard,
        emit: (LocalDateTime) -> Boolean,
    ) {
        // With no BYHOUR/BYMINUTE/BYSECOND each sub-daily period has at most one candidate.
        guard.spend()
        if (bySetPos.isNotEmpty() && 1 !in bySetPos && -1 !in bySetPos) return
        val stride = checkedStepProduct(step, unit.duration.seconds)
        val origin = start.toEpochSecond(ZoneOffset.UTC)
        fun grid(wall: LocalDateTime): Long {
            val delta = wall.toEpochSecond(ZoneOffset.UTC) - origin + if (wall.nano == 0) 0 else 1
            return -Math.floorDiv(-delta, stride)
        }
        fun wall(index: Long): LocalDateTime {
            val offset = checkedStepProduct(index, stride)
            if (offset !in (MIN_WALL_SECOND - origin)..(MAX_WALL_SECOND - origin)) {
                throw EvaluationStopped(StopReason.INVALID_DATA)
            }
            return LocalDateTime.ofEpochSecond(origin + offset, 0, ZoneOffset.UTC)
        }

        val lower = grid(from)
        val upper = grid(to)
        val duplicate = repeatedStartWall?.takeIf { it > start && wall(grid(it)) == it }?.let(::grid)
        var remaining = rule.count?.minus(1)?.toLong() ?: Long.MAX_VALUE

        fun visit(first: Long, end: Long): Boolean {
            if (first >= end) return true
            guard.spend()
            val stop = minOf(end, first + minOf(remaining, end - first))
            // The interval is fully proved, so its prefix can consume COUNT without emitting.
            remaining -= stop - first
            for (index in maxOf(first, lower) until stop) {
                guard.spend()
                if (!emit(wall(index))) return false
            }
            return remaining > 0
        }

        fun visitWithoutStart(first: Long, end: Long): Boolean =
            if (duplicate != null && duplicate in first until end) visit(first, duplicate) && visit(duplicate + 1, end)
            else visit(first, end)

        var index = if (rule.count == null) maxOf(1L, lower) else 1L
        if (zoneRules.isFixedOffset && byMonth.isEmpty() && byMonthDay.isEmpty() &&
            byDay.isEmpty() && byYearDay.isEmpty()
        ) {
            visitWithoutStart(index, upper)
            return
        }

        while (index < upper) {
            guard.spend()
            val date = wall(index).toLocalDate()
            val midnight = date.atStartOfDay()
            val nextDay = date.plusDays(1).atStartOfDay()
            val end = minOf(upper, grid(nextDay))
            if (matchesDate(date, date.year, 0, date, guard)) {
                // UTC bounds include every transition whose gap intersects the wall date.
                val earliestTransition = midnight.toInstant(ZoneOffset.MAX).minusNanos(1)
                val latestTransition = nextDay.toInstant(ZoneOffset.MIN)
                var transition = zoneRules.nextTransition(earliestTransition)
                var segment = index
                while (transition != null && transition.instant < latestTransition && segment < end) {
                    guard.spend()
                    if (transition.isGap) {
                        if (!visitWithoutStart(segment, minOf(end, grid(transition.dateTimeBefore)))) return
                        segment = maxOf(segment, grid(transition.dateTimeAfter))
                    }
                    transition = zoneRules.nextTransition(transition.instant)
                }
                if (!visitWithoutStart(segment, end)) return
            }
            index = end
        }
    }

    /** Explicit transitions finish before this point. Future ZoneRules repeat every 400 years. */
    fun periodicStart(): LocalDateTime {
        val lastTransition = if (allDay) null else zoneRules.transitions.lastOrNull()
        val stable = lastTransition?.let {
            LocalDate.of(maxOf(it.dateTimeBefore.year, it.dateTimeAfter.year) + 2, 1, 1).atStartOfDay()
        }
        return maxOf(maxOf(start, repeatedStartWall ?: start).plusSeconds(1), stable ?: start)
    }

    /** The reachable interval phases modulo the Gregorian cycle have stride gcd(interval, cycle). */
    fun hasPeriodicCandidate(from: LocalDateTime, guard: BudgetGuard): Boolean {
        val gregorianDays = 146_097L
        val periods = when (rule.freq) {
            RruleFreq.YEARLY -> 400L
            RruleFreq.MONTHLY -> 4_800L
            RruleFreq.WEEKLY -> gregorianDays / 7
            RruleFreq.DAILY -> gregorianDays
            else -> gregorianDays * (86_400 / unit.duration.seconds)
        }
        var a = interval
        var b = periods % interval
        while (b != 0L) {
            val remainder = a % b
            a = b
            b = remainder
        }
        var found = false
        walkWalls(from, from.plusYears(400), a, guard) {
            found = true
            false
        }
        return found
    }
}

private val MIN_WALL_SECOND = LocalDateTime.MIN.toEpochSecond(ZoneOffset.UTC)
private val MAX_WALL_SECOND = LocalDateTime.MAX.toEpochSecond(ZoneOffset.UTC)

/**
 * Inverts the monotone mapping of valid walls to their earlier instant. During
 * the second pass of a fold all ambiguous walls map before the supplied bound.
 */
internal fun wallCutoff(at: Instant, zone: ZoneId): LocalDateTime {
    val wall = try {
        at.atZone(zone).toLocalDateTime()
    } catch (error: java.time.DateTimeException) {
        return if (at < Instant.EPOCH) LocalDateTime.MIN else LocalDateTime.MAX
    }
    val transition = zone.rules.getTransition(wall)
    return if (transition != null && transition.isOverlap && at >= transition.instant) transition.dateTimeBefore else wall
}
