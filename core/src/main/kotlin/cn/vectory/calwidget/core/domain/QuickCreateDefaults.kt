package cn.vectory.calwidget.core.domain

import java.util.Locale
import java.time.DayOfWeek
import java.time.Duration
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZonedDateTime

/** 快捷创建「定时」持续时间固定 5 档（docs/REQUIREMENTS.md §4）。 */
enum class QuickDurationOption(val label: String, val duration: Duration) {
    MIN_30("30分钟", Duration.ofMinutes(30)),
    MIN_45("45分钟", Duration.ofMinutes(45)),
    HOUR_1("1小时", Duration.ofHours(1)),
    HOUR_1_5("1.5小时", Duration.ofMinutes(90)),
    HOUR_2("2小时", Duration.ofHours(2));

    companion object {
        val DEFAULT = HOUR_1
        fun fromMinutes(minutes: Long): QuickDurationOption = entries.firstOrNull { it.duration == Duration.ofMinutes(minutes) } ?: DEFAULT
    }
}

/** 快捷创建「全天」持续天数固定 3 档。 */
enum class AllDayDurationOption(val label: String, val days: Long) {
    DAY_1("1天（当天）", 1),
    DAY_2("2天", 2),
    DAY_3("3天", 3);

    companion object {
        val DEFAULT = DAY_1
    }
}

/** 快捷创建默认起始时间规则（docs/REQUIREMENTS.md §4）。 */
object QuickCreateDefaults {
    val AFTER_HOURS_START: LocalTime = LocalTime.of(9, 0)

    /**
     * 从顶栏 `+` 进入：下一个半点（14:12 → 14:30，14:40 → 15:00；恰好在半点保持不变）；
     * 23:30 及之后 → 次日 09:00。
     */
    fun nextStartTime(now: ZonedDateTime): ZonedDateTime {
        val base = now.withNano(0).withSecond(0)
        if (base.toLocalTime() >= LocalTime.of(23, 30)) {
            return base.toLocalDate().plusDays(1).atTime(AFTER_HOURS_START).atZone(base.zone)
        }
        val minutesIntoHour = base.minute
        val aligned = if (minutesIntoHour == 0 || minutesIntoHour == 30) base else base.withMinute(if (minutesIntoHour < 30) 30 else 0).plusHours(if (minutesIntoHour < 30) 0 else 1)
        return if (aligned.toLocalTime() >= LocalTime.of(23, 30)) aligned.toLocalDate().plusDays(1).atTime(AFTER_HOURS_START).atZone(aligned.zone) else aligned
    }

    /** 从空白格进入：所点击的半点。 */
    fun fromCell(date: LocalDate, time: LocalTime, zone: java.time.ZoneId): ZonedDateTime = date.atTime(time).atZone(zone)

    /** 跨午夜提示：结束日期晚于起始日期时显示「次日 HH:mm 结束」。 */
    fun crossingMidnightLabel(start: ZonedDateTime, end: ZonedDateTime): String? {
        if (end.toLocalDate() == start.toLocalDate()) return null
        val prefix = if (end.toLocalDate() == start.toLocalDate().plusDays(1)) "次日" else "${end.monthValue}月${end.dayOfMonth}日"
        return String.format(Locale.ROOT, "${prefix} %02d:%02d 结束", end.hour, end.minute)
    }

    /** 周一到周日的中文短名。 */
    fun weekdayLabel(day: DayOfWeek): String = when (day) {
        DayOfWeek.MONDAY -> "周一"
        DayOfWeek.TUESDAY -> "周二"
        DayOfWeek.WEDNESDAY -> "周三"
        DayOfWeek.THURSDAY -> "周四"
        DayOfWeek.FRIDAY -> "周五"
        DayOfWeek.SATURDAY -> "周六"
        DayOfWeek.SUNDAY -> "周日"
    }
}
