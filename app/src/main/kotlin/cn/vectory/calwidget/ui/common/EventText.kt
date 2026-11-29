package cn.vectory.calwidget.ui.common

import cn.vectory.calwidget.core.ical.AlarmTrigger
import cn.vectory.calwidget.core.ical.Occurrence
import cn.vectory.calwidget.core.ical.ParsedVEvent
import cn.vectory.calwidget.core.ical.ParsedValarm
import cn.vectory.calwidget.core.ical.RruleSummaryFormatter
import cn.vectory.calwidget.core.model.Event
import cn.vectory.calwidget.core.model.SyncStatus
import cn.vectory.calwidget.core.sync.safeStoredPushError
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.temporal.IsoFields
import java.util.Locale

/**
 * 界面文案格式化（纯 Kotlin，可单元测试）。全部中文，24 小时制。
 */
object EventText {
    private val HH_MM: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm")
    private val TIME: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm")
    private val MONTH_DAY: DateTimeFormatter = DateTimeFormatter.ofPattern("M月d日")
    private val FULL_DATE: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy年M月d日")

    val WEEKDAYS: List<String> = listOf("周一", "周二", "周三", "周四", "周五", "周六", "周日")
    val WEEKDAYS_SHORT: List<String> = listOf("一", "二", "三", "四", "五", "六", "日")

    fun weekday(date: LocalDate): String = WEEKDAYS[date.dayOfWeek.value - 1]
    fun weekdayShort(date: LocalDate): String = WEEKDAYS_SHORT[date.dayOfWeek.value - 1]

    /** 完整星期名（星期一…星期日），周视图日期头用。 */
    fun weekdayFull(date: LocalDate): String = "星期" + WEEKDAYS_SHORT[date.dayOfWeek.value - 1]

    /** 全年 ISO 周数（Q2=B：按 ISO-8601 第 W 周）。 */
    fun isoWeekOfYear(date: LocalDate): Int = date.get(IsoFields.WEEK_OF_WEEK_BASED_YEAR)

    fun time(instant: Instant, zone: ZoneId): String = TIME.format(instant.atZone(zone))
    fun time(time: LocalTime): String = TIME.format(time)

    fun monthDay(date: LocalDate): String = MONTH_DAY.format(date)

    fun fullDate(date: LocalDate): String = FULL_DATE.format(date)

    /** 跨年时带年份，否则只显示月日。 */
    fun monthDayInYear(date: LocalDate, reference: LocalDate): String =
        if (date.year == reference.year) MONTH_DAY.format(date) else FULL_DATE.format(date)

    fun dateTime(instant: Instant, zone: ZoneId): String {
        val zdt = instant.atZone(zone)
        return "${FULL_DATE.format(zdt)} ${TIME.format(zdt)}"
    }

    /** 详情页的时间范围：全天显示日期 + 天数；定时显示开始 – 结束（同日省略结束日期）。 */
    fun rangeText(occurrence: Occurrence, zone: ZoneId): String {
        if (occurrence.allDay) {
            val start = occurrence.allDayStart!!
            val endInclusive = occurrence.allDayEndExcl!!.minusDays(1)
            val days = occurrence.allDayDayCount
            return if (days <= 1) "${fullDate(start)} · 全天" else "${fullDate(start)} – ${monthDayInYear(endInclusive, start)} · ${days} 天"
        }
        val start = occurrence.start.atZone(zone)
        val end = occurrence.end.atZone(zone)
        val sameDay = start.toLocalDate() == end.toLocalDate()
        val startText = "${fullDate(start.toLocalDate())} ${TIME.format(start)}"
        val endText = if (sameDay) TIME.format(end) else "${monthDayInYear(end.toLocalDate(), start.toLocalDate())} ${TIME.format(end)}"
        return "$startText – $endText"
    }

    /** 列表/挂件用的一天内的简短时间：`14:30`、`全天`、`明 09:30`、`1月5日 全天`。 */
    fun shortStart(occurrence: Occurrence, day: LocalDate, zone: ZoneId): String {
        if (occurrence.allDay) {
            val start = occurrence.allDayStart!!
            return if (start == day) "全天" else "${monthDayInYear(start, day)} 全天"
        }
        val start = occurrence.start.atZone(zone)
        val timeText = TIME.format(start)
        return if (start.toLocalDate() == day) timeText else "${monthDayInYear(start.toLocalDate(), day)} $timeText"
    }

    /** 列表用简短起止时间段：同日定时返回 `08:00 – 09:00`，跨日带日期前缀，全天返回 `全天` 或多日范围。 */
    fun shortRange(occurrence: Occurrence, day: LocalDate, zone: ZoneId): String {
        if (occurrence.allDay) {
            val start = occurrence.allDayStart!!
            val endIncl = occurrence.allDayEndExcl!!.minusDays(1)
            return when {
                start == endIncl -> "全天"
                start == day -> "全天 · 至${monthDayInYear(endIncl, day)}"
                else -> "全天 · ${monthDayInYear(start, day)}–${monthDayInYear(endIncl, day)}"
            }
        }
        val start = occurrence.start.atZone(zone)
        val end = occurrence.end.atZone(zone)
        val sDate = start.toLocalDate()
        val eDate = end.toLocalDate()
        return when {
            sDate == day && eDate == day -> "${TIME.format(start)} – ${TIME.format(end)}"
            sDate == day -> "${TIME.format(start)} – ${monthDayInYear(eDate, day)} ${TIME.format(end)}"
            eDate == day -> "${monthDayInYear(sDate, day)} ${TIME.format(start)} – ${TIME.format(end)}"
            else -> "${monthDayInYear(sDate, day)} ${TIME.format(start)} – ${monthDayInYear(eDate, day)} ${TIME.format(end)}"
        }
    }

    fun rruleSummary(rrule: String?, allDay: Boolean, zone: ZoneId): String {
        if (rrule.isNullOrBlank()) return ""
        return RruleSummaryFormatter.summarize(rrule, allDay, zone)
    }

    /** 单个 VALARM 的中文摘要；非 DISPLAY 类型返回 null（不展示）。 */
    fun alarmSummary(alarm: ParsedValarm, zone: ZoneId): String? {
        if (!alarm.isDisplay) return null
        val trigger = alarm.trigger ?: return null
        return when (trigger) {
            is AlarmTrigger.Relative -> relativeTriggerText(trigger.duration, trigger.relatedStart)
            is AlarmTrigger.Absolute -> "于 ${dateTime(trigger.instant, zone)}"
        }
    }

    fun relativeTriggerText(duration: Duration, relatedStart: Boolean): String {
        val minutes = duration.seconds / 60
        val abs = kotlin.math.abs(minutes)
        val amount = when {
            abs == 0L -> return "准时提醒"
            abs % 1440 == 0L && abs >= 1440 -> "${abs / 1440} 天"
            abs % 60 == 0L && abs >= 60 -> "${abs / 60} 小时"
            else -> "$abs 分钟"
        }
        return if (!relatedStart) {
            if (minutes < 0) "结束前 $amount" else "结束后 $amount"
        } else {
            if (minutes < 0) "提前 $amount" else "开始后 $amount"
        }
    }

    /** 提醒摘要列表：全部 DISPLAY VALARM；没有则为「不提醒」。 */
    fun alarmSummaries(event: ParsedVEvent, zone: ZoneId): List<String> =
        event.alarms.mapNotNull { alarmSummary(it, zone) }

    /** 本地同步状态文案（详情页 / 列表角标）。 */
    fun syncStatusText(event: Event): String = when (event.syncStatus) {
        SyncStatus.CLEAN -> "已同步"
        SyncStatus.NEW_LOCAL -> "待上传（新建）"
        SyncStatus.MODIFIED_LOCAL -> "待上传（已修改）"
        SyncStatus.DELETED_LOCAL -> "待删除"
        SyncStatus.CONFLICT -> if (event.conflictRemoteDeleted) "冲突（远端已删除）" else "冲突（远端已修改）"
        SyncStatus.ERROR -> "错误：${safeStoredPushError(event.lastError)}"
    }

    fun pendingCountText(pending: Int): String = when {
        pending <= 0 -> ""
        pending == 1 -> "1 项待上传"
        else -> "$pending 项待上传"
    }

    fun lastSyncText(lastSyncAtMs: Long?, zone: ZoneId, nowMs: Long): String {
        if (lastSyncAtMs == null) return "尚未同步"
        val at = Instant.ofEpochMilli(lastSyncAtMs).atZone(zone)
        val today = Instant.ofEpochMilli(nowMs).atZone(zone).toLocalDate()
        return when (at.toLocalDate()) {
            today -> "上次同步 ${TIME.format(at)}"
            today.minusDays(1) -> "昨天 ${TIME.format(at)} 同步"
            else -> "${MONTH_DAY.format(at)} ${TIME.format(at)} 同步"
        }
    }

    fun durationLabel(minutes: Long): String {
        val abs = kotlin.math.abs(minutes)
        return when {
            abs % 60 == 0L -> "${abs / 60} 小时"
            abs >= 60 -> "${abs / 60} 小时 ${abs % 60} 分钟"
            else -> "$abs 分钟"
        }
    }

    /** 时长（分钟）→ 「30分钟」/「1.5小时」等紧凑写法（默认值设置页）。 */
    fun compactDurationLabel(minutes: Int): String {
        val hours = minutes / 60.0
        return if (minutes % 60 == 0) "${minutes / 60}小时" else if (hours == hours.toInt().toDouble()) "${hours.toInt()}小时" else "${hours}小时"
    }

    fun hexColorLabel(hex: String?): String = hex?.trim()?.uppercase(Locale.ROOT)?.removePrefix("#")?.let { "#$it" } ?: "默认"
}
