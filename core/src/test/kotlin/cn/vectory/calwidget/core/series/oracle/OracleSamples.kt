package cn.vectory.calwidget.core.series.oracle

import java.time.DayOfWeek
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import kotlin.random.Random

internal const val SAMPLE_SEED = 0xC417070

internal val yearlyWeekNumberSample = yearlyDateSample(
    LocalDate.of(2024, 1, 3), Rule(Frequency.YEARLY, interval = 1, count = 2, weekNumbers = setOf(1)),
)

internal val yearlyMonthDaySample = yearlyDateSample(
    LocalDate.of(2024, 3, 15), Rule(Frequency.YEARLY, interval = 1, count = 2, monthDays = setOf(15)),
)

private fun yearlyDateSample(anchor: LocalDate, rule: Rule): Sample {
    val split = LocalDate.of(2025, 1, 1)
    val horizon = LocalDate.of(2026, 1, 5).atStartOfDay()
    val instants = ClosedOpen(Instant.EPOCH, Instant.EPOCH)
    val master = Component(SourceTime.Date(anchor), Duration.ofDays(1), Fields("master"))
    return Sample(
        resources = listOf(Resource("master", listOf(master))),
        zone = ZoneOffset.UTC,
        rule = rule,
        dates = emptyList(),
        exclusions = emptyList(),
        horizon = horizon,
        wide = OracleWindow(ClosedOpen(anchor, horizon.toLocalDate()), instants),
        left = OracleWindow(ClosedOpen(anchor, split), instants),
        right = OracleWindow(ClosedOpen(split, horizon.toLocalDate()), instants),
    )
}

internal fun samples(count: Int): Sequence<Sample> = sequence {
    val random = Random(SAMPLE_SEED)
    val newYork = ZoneId.of("America/New_York")
    repeat(count) { index ->
        val frequency = Frequency.entries[index % Frequency.entries.size]
        val hourly = frequency == Frequency.HOURLY
        val subday = frequency in setOf(Frequency.SECONDLY, Frequency.MINUTELY, Frequency.HOURLY)
        val interval = random.nextInt(1, 4)
        val countBound = random.nextInt(2, 6)
        val day = random.nextInt(1, 28)
        val anchor = if (index % 10 == 0) LocalDateTime.of(2024, 3, 9, 2, 30)
            else LocalDateTime.of(2024, 1, day, 9, 0)
        val zone = if (index % 3 == 0) newYork else ZoneOffset.UTC
        val domain = if (subday) 1 + random.nextInt(2) else random.nextInt(3)
        val eventZone = if (random.nextBoolean()) newYork else ZoneOffset.UTC
        fun time(wall: LocalDateTime): SourceTime = when (domain) {
            0 -> SourceTime.Date(wall.toLocalDate())
            1 -> SourceTime.Floating(wall)
            else -> SourceTime.Zoned(wall, eventZone)
        }
        fun advance(n: Long) = when (frequency) {
            Frequency.SECONDLY -> anchor.plusSeconds(n)
            Frequency.MINUTELY -> anchor.plusMinutes(n)
            Frequency.HOURLY -> anchor.plusHours(n)
            Frequency.DAILY -> anchor.plusDays(n)
            Frequency.WEEKLY -> anchor.plusWeeks(n)
            Frequency.MONTHLY -> anchor.plusMonths(n)
            Frequency.YEARLY -> anchor.plusYears(n)
        }
        val until = advance(3L * interval)
        val upper = if (domain == 2) SourceTime.Zoned(
            until.atZone(eventZone).withZoneSameInstant(ZoneOffset.UTC).toLocalDateTime(), ZoneOffset.UTC,
        ) else time(until)
        val byPosition = frequency == Frequency.MONTHLY && random.nextBoolean()
        val useCount = index % 2 == 0
        val rule = if (index % 17 == 0) null else Rule(
            frequency, interval, countBound.takeIf { useCount }, upper.takeUnless { useCount },
            weekdays = when {
                byPosition -> setOf(DayOfWeek.MONDAY, DayOfWeek.WEDNESDAY, DayOfWeek.FRIDAY)
                frequency == Frequency.WEEKLY -> setOf(anchor.dayOfWeek, anchor.dayOfWeek.plus(2))
                else -> emptySet()
            },
            monthDays = if (frequency == Frequency.MONTHLY && !byPosition && random.nextBoolean())
                setOf(1, -1) else emptySet(),
            positions = if (byPosition) listOf(1, -1) else emptyList(),
            weekStart = if (index % 2 == 0) DayOfWeek.SUNDAY else DayOfWeek.MONDAY,
        )

        val length = when {
            domain == 0 -> Duration.ofDays(random.nextLong(1, 4))
            subday -> Duration.ofSeconds(random.nextLong(1, 6))
            else -> Duration.ofHours(random.nextLong(1, 63))
        }
        val originalA = time(advance(interval.toLong()))
        val originalB = time(advance(2L * interval))
        val far = time(anchor.minusDays(450))
        val explicit = time(advance(5L * interval))
        val rdates = if (index % 8 == 0) emptyList() else listOf(originalA, explicit, originalB, originalA)
        val exclusions = when (index % 5) {
            0 -> listOf(originalA, explicit)
            1 -> listOf(originalB)
            else -> emptyList()
        }
        val moved = if (domain == 0) SourceTime.Zoned(anchor.plusHours(2), ZoneOffset.UTC)
            else SourceTime.Date(anchor.toLocalDate().plusDays(1))
        val master = Component(time(anchor), length, Fields("master", "A", "main", listOf("PT-5M")))
        fun exception(rid: SourceTime, start: SourceTime, seq: Int, title: String): Component {
            val duration = if (start is SourceTime.Date) Duration.ofDays(1)
                else if (domain == 0) Duration.ofHours(2) else length
            return Component(start, duration,
                Fields(title, "B", "override", listOf("PT-15M", "2024-01-01T01:00:00Z")),
                rid, seq)
        }
        val embedded = exception(originalA, originalB, 2, "embedded")
        val detached = exception(originalA, originalB, 2, "detached")
        val opposite = exception(originalB, if (index % 3 == 0) originalA else originalB, 3, "opposite")
        val remote = exception(far, moved, 1, "moved from far away")
        val cancellationSequence = if (index / 7 % 4 < 2) 4 else 0
        val tombstone = exception(originalB, originalA, cancellationSequence, "tombstone")
            .copy(start = null, cancelled = true)
        val resources = if (index % 11 == 0) listOf(Resource("master", listOf(master))) else buildList {
            add(Resource("master", listOf(master, embedded)))
            add(Resource("a-copy", listOf(detached)))
            add(Resource("b-copy", listOf(detached.copy(fields = detached.fields.copy(summary = "winning href")))))
            add(Resource("opposite", listOf(opposite)))
            add(Resource("far", listOf(remote)))
            if (index % 7 == 0) add(Resource("cancel", listOf(tombstone)))
        }

        // Two separate windows inside a containing window. Keep instant and date endpoints
        // independent, including queries with an empty domain.
        val localStart = anchor.toLocalDate()
        val instantStart = anchor.atZone(eventZone).toInstant()
        val instantMid = advance(2L * interval).atZone(eventZone).toInstant()
        val instantEnd = advance(5L * interval).atZone(eventZone).toInstant()
        val emptyDate = ClosedOpen(localStart, localStart)
        val emptyInstant = ClosedOpen(instantMid, instantMid)
        val left = OracleWindow(ClosedOpen(localStart, localStart.plusDays(1)),
            ClosedOpen(instantStart.minusSeconds(1), instantMid))
        val right = OracleWindow(if (index % 6 == 0) emptyDate else ClosedOpen(
            localStart.plusDays(2), advance(6L * interval).toLocalDate().plusDays(3),
        ), if (index % 9 == 0) emptyInstant else ClosedOpen(
            instantMid.plusSeconds(1), instantEnd.plusSeconds(1),
        ))
        val wide = OracleWindow(
            ClosedOpen(localStart.minusDays(5), advance(7L * interval).toLocalDate().plusDays(10)),
            ClosedOpen(instantStart.minusSeconds(3 * 86400), instantEnd.plusSeconds(5 * 86400)),
        )
        val bound = if (rule?.until == null) advance(6L * interval) else until
        val horizon = when {
            frequency == Frequency.YEARLY -> bound.plusYears(1).withDayOfYear(1).toLocalDate().atStartOfDay()
            frequency == Frequency.MONTHLY -> bound.plusMonths(1).withDayOfMonth(1).toLocalDate().atStartOfDay()
            frequency == Frequency.WEEKLY -> bound.plusWeeks(2)
            hourly -> bound.plusHours(2)
            subday -> bound.plusMinutes(2)
            else -> bound.plusDays(2)
        }
        yield(Sample(resources, zone, rule, rdates, exclusions, horizon, wide, left, right))
    }
}
