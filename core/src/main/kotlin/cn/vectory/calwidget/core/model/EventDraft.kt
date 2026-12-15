package cn.vectory.calwidget.core.model

import java.util.Locale
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime

/**
 * 用户可编辑的事件内容（快捷创建 / 完整编辑器 / IcsEditor 共用的草稿 DTO）。
 * 不含 uid、日历归属、同步状态等元数据。
 */
data class EventDraft(
    val summary: String,
    val timing: EventTiming,
    val description: String? = null,
    val location: String? = null,
    val recurrence: RruleEdit = RruleEdit.None,
    val reminders: List<ReminderSpec> = emptyList(),
    /**
     * 「保持原提醒」意图（仅编辑既有 VEVENT 时有意义，新建事件忽略）：
     * 为 `true` 时 [cn.vectory.calwidget.core.ical.IcsEditor.update] 跳过 DISPLAY VALARM 的草稿重写，
     * 原封不动保留目标 VEVENT 中的全部既有 VALARM 块——多条提醒、VALARM 之间的顺序、相同触发器（如双 `-PT15M`）、
     * `UID`、`X-WR-ALARMUID`、`ACKNOWLEDGED`、`X-APPLE-DEFAULT-ALARM` 等客户端私有属性以及未修改行的物理折行全部逐字节保留；
     * 此时 [reminders] 不参与写入。缺省 `false` 保持既有语义：DISPLAY 提醒按 [reminders] 整体替换。
     */
    val preserveOriginalAlarms: Boolean = false,
) {
    init {
        require(timing.isValid) { "结束必须晚于开始: $timing" }
        require(summary.isNotBlank()) { "标题不能为空" }
    }
}

sealed interface EventTiming {
    val isValid: Boolean

    /** 全天：[startDate, endDateExcl) 至少 1 天。 */
    data class AllDay(val startDate: LocalDate, val endDateExcl: LocalDate) : EventTiming {
        override val isValid: Boolean get() = endDateExcl.isAfter(startDate)
        val dayCount: Long get() = startDate.datesUntil(endDateExcl).count()
    }

    /**
     * 定时：绝对时刻。新建时 IcsEditor 写 UTC（`Z`）；[floating]=true 表示按设备时区墙上时间写浮动值（仅用于保留既有浮动事件形态）。
     */
    data class Timed(val start: Instant, val end: Instant, val floating: Boolean = false) : EventTiming {
        override val isValid: Boolean get() = end.isAfter(start)
        val duration: java.time.Duration get() = java.time.Duration.between(start, end)
    }
}

/** 重复规则编辑意图。 */
sealed interface RruleEdit {
    /** 用户明确选择「不重复」→ 删除 RRULE。 */
    data object None : RruleEdit

    /** 用户在预设中选择了规则 → 以预设串重写 RRULE。 */
    data class Preset(val preset: RecurrencePreset) : RruleEdit

    /** 远端为预设之外的复杂规则，UI 显示「自定义（保留原规则）」→ 原封不动保留原 RRULE。 */
    data object KeepOriginal : RruleEdit
}

/** v1 预设规则：每天 / 每周（选周几）/ 每月（按起始日的日号）/ 每年 + 永不 / N 次 / 截止日期。 */
data class RecurrencePreset(
    val freq: Freq,
    val interval: Int = 1,
    val byDay: List<DayOfWeek> = emptyList(),
    val count: Int? = null,
    val until: LocalDate? = null,
) {
    enum class Freq(val keyword: String) { DAILY("DAILY"), WEEKLY("WEEKLY"), MONTHLY("MONTHLY"), YEARLY("YEARLY") }

    init {
        require(interval >= 1) { "interval 必须 ≥ 1" }
        require(count == null || count >= 1) { "count 必须 ≥ 1" }
        require(count == null || until == null) { "COUNT 与 UNTIL 互斥" }
        require(freq != Freq.WEEKLY || byDay.isNotEmpty()) { "每周规则必须选择至少一个周几" }
        require(freq == Freq.WEEKLY || byDay.isEmpty()) { "仅每周规则支持选周几" }
    }

    /**
     * 生成 RRULE 文本。`UNTIL` 类型与 DTSTART 匹配（RFC 5545 §3.3.10）：全天=DATE，定时=UTC DATE-TIME 当天末。
     * 每周规则按 RFC 要求写出 `WKST=MO`，使跨周展开与 UI 周起始（周一）一致。
     */
    fun toRruleText(allDay: Boolean): String {
        val parts = mutableListOf("FREQ=${freq.keyword}")
        if (freq == Freq.WEEKLY) parts += "WKST=MO"
        if (interval != 1) parts += "INTERVAL=$interval"
        if (byDay.isNotEmpty()) parts += "BYDAY=" + byDay.sortedBy { it.value }.joinToString(",") { RRULE_DAY.getValue(it) }
        count?.let { parts += "COUNT=$it" }
        until?.let {
            parts += if (allDay) String.format(Locale.ROOT, "UNTIL=%04d%02d%02d", it.year, it.monthValue, it.dayOfMonth)
            else String.format(Locale.ROOT, "UNTIL=%04d%02d%02dT235959Z", it.year, it.monthValue, it.dayOfMonth)
        }
        return parts.joinToString(";")
    }

    companion object {
        val RRULE_DAY: Map<DayOfWeek, String> = mapOf(
            DayOfWeek.MONDAY to "MO", DayOfWeek.TUESDAY to "TU", DayOfWeek.WEDNESDAY to "WE",
            DayOfWeek.THURSDAY to "TH", DayOfWeek.FRIDAY to "FR", DayOfWeek.SATURDAY to "SA", DayOfWeek.SUNDAY to "SU",
        )

        /** 解析 RRULE 文本为预设（大小写不敏感、允许任意 part 顺序）；非预设规则返回 null。 */
        fun fromRruleText(text: String): RecurrencePreset? {
            val parts = text.trim().uppercase().split(";").filter { it.isNotBlank() }.associate { p ->
                p.split("=", limit = 2).let { it[0].trim() to it.getOrElse(1) { "" }.trim() }
            }
            if (parts.keys.any { it !in setOf("FREQ", "INTERVAL", "BYDAY", "COUNT", "UNTIL", "WKST") }) return null
            val freq = Freq.entries.firstOrNull { it.keyword == parts["FREQ"] } ?: return null
            val interval = parts["INTERVAL"]?.toIntOrNull() ?: 1
            val byDay = parts["BYDAY"]?.takeIf { it.isNotEmpty() }?.split(",")?.map { d -> RRULE_DAY.entries.firstOrNull { it.value == d.trim() }?.key ?: return null }?.sortedBy { it.value } ?: emptyList()
            val count = parts["COUNT"]?.toIntOrNull()
            val until = parts["UNTIL"]?.let { u -> runCatching { parseUntil(u) }.getOrNull() }
            if ("WKST" in parts && parts["WKST"] != "MO") return null
            if (freq == Freq.WEEKLY && byDay.isEmpty()) return null
            if (freq != Freq.WEEKLY && byDay.isNotEmpty()) return null
            if (interval < 1 || (count != null && count < 1) || (count != null && until != null)) return null
            if (parts.containsKey("COUNT") && count == null) return null
            if (parts.containsKey("UNTIL") && until == null) return null
            return RecurrencePreset(freq, interval, byDay, count, until)
        }

        private fun parseUntil(u: String): LocalDate = when {
            u.length == 8 -> LocalDate.of(u.substring(0, 4).toInt(), u.substring(4, 6).toInt(), u.substring(6, 8).toInt())
            u.length >= 15 && u[8] == 'T' -> LocalDate.of(u.substring(0, 4).toInt(), u.substring(4, 6).toInt(), u.substring(6, 8).toInt())
            else -> error("bad UNTIL $u")
        }
    }
}

/** 提醒规格。定时事件用 [BeforeStart]；全天事件可用 [AllDayAt]（当天 09:00 / 前一天 21:00 等）。 */
sealed interface ReminderSpec {
    data class BeforeStart(val minutes: Int) : ReminderSpec {
        init { require(minutes >= 0) }
    }

    /** [dayOffset]=0 当天、-1 前一天；[time] 为墙上时间（按事件所属时区/设备时区换算）。 */
    data class AllDayAt(val dayOffset: Int, val time: LocalTime) : ReminderSpec

    val isBeforeStart: Boolean get() = this is BeforeStart
}

/** 提醒选项常量（设置项与编辑器共用）。 */
object ReminderOptions {
    val TIMED_CHOICES_MINUTES: List<Int> = listOf(0, 5, 10, 15, 30, 60)
    val DEFAULT_TIMED_MINUTES = 15
    val ALL_DAY_DEFAULT_CHOICES: List<ReminderSpec> = listOf(ReminderSpec.AllDayAt(0, LocalTime.of(9, 0)), ReminderSpec.AllDayAt(-1, LocalTime.of(21, 0)))
    const val DEFAULT_ALL_DAY_NONE = true
    val SNOOZE_MINUTES = 10
}
