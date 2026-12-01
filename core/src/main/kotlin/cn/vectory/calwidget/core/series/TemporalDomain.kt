package cn.vectory.calwidget.core.series

import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset

data class SeriesKey(val calendarId: String, val uid: String) {
    init {
        require(calendarId.isNotEmpty() && uid.isNotEmpty())
        // 设计条款 B 的解释：标识的文本域是 UTF-8 可表示的 Unicode 标量序列。
        strictUtf8(calendarId)
        strictUtf8(uid)
    }
}

sealed interface RecurrenceSlot {
    data class CivilDate(val date: LocalDate) : RecurrenceSlot {
        init { require(date.year in 1..9999) }
    }
    data class ExactInstant(val at: Instant) : RecurrenceSlot {
        init { require(at.nano == 0 && at >= FIRST_ICS_INSTANT && at < AFTER_LAST_ICS_INSTANT) }
    }
    data class FloatingWall(val wall: LocalDateTime) : RecurrenceSlot {
        init { require(wall.nano == 0 && wall.year in 1..9999) }
    }
}

sealed interface OccurrenceId {
    val seriesKey: SeriesKey
    data class Single(override val seriesKey: SeriesKey) : OccurrenceId
    data class Recurring(override val seriesKey: SeriesKey, val originalSlot: RecurrenceSlot) : OccurrenceId
}

sealed interface TimeSpan
data class DateRange(val start: LocalDate, val endExcl: LocalDate) : TimeSpan {
    init { require(start <= endExcl) }

    fun intersects(other: DateRange): Boolean =
        start < endExcl && other.start < other.endExcl && start < other.endExcl && other.start < endExcl
}

data class InstantRange(val start: Instant, val endExcl: Instant) : TimeSpan {
    init { require(start <= endExcl) }

    fun intersects(other: InstantRange): Boolean =
        start < endExcl && other.start < other.endExcl && start < other.endExcl && other.start < endExcl
}

data class QueryWindow(val dates: DateRange, val instants: InstantRange) {
    fun intersects(span: TimeSpan): Boolean = when (span) {
        is DateRange -> dates.intersects(span)
        is InstantRange -> instants.intersects(span)
    }

    companion object {
        fun forDates(dates: DateRange, zone: ZoneId): QueryWindow = QueryWindow(
            dates,
            InstantRange(dates.start.atStartOfDay(zone).toInstant(), dates.endExcl.atStartOfDay(zone).toInstant()),
        )
    }
}
private val FIRST_ICS_INSTANT = LocalDate.of(1, 1, 1).atStartOfDay().toInstant(ZoneOffset.UTC)
private val AFTER_LAST_ICS_INSTANT = LocalDate.of(10000, 1, 1).atStartOfDay().toInstant(ZoneOffset.UTC)
