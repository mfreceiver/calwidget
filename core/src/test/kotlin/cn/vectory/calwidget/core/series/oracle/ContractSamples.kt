package cn.vectory.calwidget.core.series.oracle

import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset

private val newYork = ZoneId.of("America/New_York")

private fun date(day: String) = SourceTime.Date(LocalDate.parse(day))
private fun wall(time: String) = SourceTime.Floating(LocalDateTime.parse(time))
private fun zoned(time: String, zone: ZoneId) = SourceTime.Zoned(LocalDateTime.parse(time), zone)

private fun component(start: SourceTime?, summary: String, rid: SourceTime? = null) =
    Component(start, if (start is SourceTime.Date) Duration.ofDays(1) else Duration.ofHours(1), Fields(summary), rid)

private fun window(start: String, end: String): OracleWindow = OracleWindow(
    ClosedOpen(LocalDate.parse(start), LocalDate.parse(end)),
    ClosedOpen(Instant.parse("${start}T00:00:00Z"), Instant.parse("${end}T00:00:00Z")),
)

private fun contractSample(
    master: Component,
    dates: List<SourceTime>,
    vararg overrides: Component,
    start: String = "2011-12-28",
    split: String = "2024-06-01",
    end: String = "2024-12-03",
): Sample = Sample(
    resources = listOf(Resource("master", listOf(master, *overrides))),
    zone = ZoneOffset.UTC,
    rule = null,
    dates = dates,
    exclusions = emptyList(),
    horizon = LocalDate.parse(end).atStartOfDay(),
    wide = window(start, end),
    left = window(start, split),
    right = window(split, end),
)

internal val allDayMixedReferences = run {
    val ny = zoned("2024-06-01T23:30:00", newYork)
    val apia = zoned("2011-12-30T00:30:00", ZoneId.of("Pacific/Apia"))
    val floating = wall("2024-06-02T23:30:00")
    contractSample(
        component(date("2011-12-29"), "master"),
        listOf(ny, apia, floating),
        component(date("2024-06-03"), "New York override", ny),
        component(date("2024-06-03"), "Apia override", apia),
        component(date("2024-06-03"), "Floating override", floating),
    )
}

internal val absoluteDateFold = absoluteDateReference("01:30:45", "2024-11-03")
internal val absoluteDateGap = absoluteDateReference("02:30:45", "2024-03-10")

private fun absoluteDateReference(time: String, referenceDay: String): Sample {
    val reference = date(referenceDay)
    return contractSample(
        component(zoned("2024-01-01T$time", newYork), "master"),
        listOf(reference),
        component(zoned("2024-12-01T12:00:00", ZoneOffset.UTC), "DATE override", reference),
    )
}

internal val floatingDateReference = run {
    val reference = date("2024-03-10")
    contractSample(
        component(wall("2024-03-09T02:30:45"), "master"),
        listOf(reference),
        component(wall("2024-03-10T04:00:00"), "DATE override", reference),
    )
}

internal fun Sample.masterOnly(): Sample =
    copy(resources = listOf(Resource("master", listOf(resources.first().components.first()))))

internal val losingRange = contractSample(
    component(date("2024-06-01"), "master"),
    listOf(date("2024-06-02")),
    component(date("2024-06-03"), "Lower RANGE version", date("2024-06-02"))
        .copy(sequence = 1, ridRange = "THISANDFUTURE"),
).let { sample ->
    val active = component(date("2024-06-04"), "Higher active version", date("2024-06-02")).copy(sequence = 2)
    sample.copy(resources = sample.resources + Resource("active", listOf(active)))
}

internal val interruptedOverrides = contractSample(
    component(date("2024-06-01"), "master"),
    listOf(date("2024-06-02"), date("2024-06-03"), date("2024-06-04")),
    component(date("2024-06-04"), "Confirmed override", date("2024-06-01")),
    component(date("2024-06-06"), "Moved out", date("2024-06-02")),
    component(null, "Cancelled", date("2024-06-03")).copy(cancelled = true),
    component(date("2024-06-07"), "Also moved out", date("2024-06-04")),
    component(date("2024-06-13"), "Later override", date("2024-06-09")),
    component(date("2024-06-14"), "Later override", date("2024-06-10")),
    component(date("2024-06-15"), "Later override", date("2024-06-11")),
    component(date("2024-06-16"), "Later override", date("2024-06-12")),
    start = "2024-06-01",
    split = "2024-06-03",
    end = "2024-06-05",
)
