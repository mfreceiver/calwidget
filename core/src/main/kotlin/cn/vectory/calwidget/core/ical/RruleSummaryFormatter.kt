package cn.vectory.calwidget.core.ical

import cn.vectory.calwidget.core.model.RecurrencePreset
import java.time.DayOfWeek
import java.time.ZoneId

/**
 * RRULE 中文摘要（详情页展示用）。
 *
 * - 仅能被 UI 预设表达的规则（[RecurrencePreset.fromRruleText] 非空）生成可读摘要：每天 / 每 N 天 / 每周（周一、周三）/ 每 N 周 … / 每月 / 每 N 月 / 每年 / 每 N 年；
 * - 后缀：`，共 N 次`（COUNT）、`，直到 2026年12月31日`（UNTIL 为 DATE 或按 systemZone 取 DATE-TIME 的日期）；
 * - 其余（解析失败、含预设不支持的部分）返回 `自定义（保留原规则）`。
 */
object RruleSummaryFormatter {

    const val CUSTOM_TEXT = "自定义（保留原规则）"

    private val DAY_NAMES = mapOf(
        DayOfWeek.MONDAY to "周一",
        DayOfWeek.TUESDAY to "周二",
        DayOfWeek.WEDNESDAY to "周三",
        DayOfWeek.THURSDAY to "周四",
        DayOfWeek.FRIDAY to "周五",
        DayOfWeek.SATURDAY to "周六",
        DayOfWeek.SUNDAY to "周日",
    )

    fun summarize(rruleText: String, allDay: Boolean, systemZone: ZoneId): String {
        val text = rruleText.trim()
        if (text.isEmpty()) return ""
        val preset = RecurrencePreset.fromRruleText(text) ?: return CUSTOM_TEXT
        val rule = runCatching { Rrule.parse(text) }.getOrNull() ?: return CUSTOM_TEXT
        val n = rule.interval
        val base = when (preset.freq) {
            RecurrencePreset.Freq.DAILY -> if (n == 1) "每天" else "每 $n 天"
            RecurrencePreset.Freq.WEEKLY -> {
                val prefix = if (n == 1) "每周" else "每 $n 周"
                val days = preset.byDay.joinToString("、") { DAY_NAMES.getValue(it) }
                "$prefix（$days）"
            }
            RecurrencePreset.Freq.MONTHLY -> if (n == 1) "每月" else "每 $n 月"
            RecurrencePreset.Freq.YEARLY -> if (n == 1) "每年" else "每 $n 年"
        }
        val suffix = when (val u = rule.until) {
            null -> rule.count?.let { "，共 $it 次" } ?: ""
            is RruleUntil.OnDate -> "，直到 ${formatDate(u.date)}"
            is RruleUntil.AtTime -> "，直到 ${formatDate(u.toInstant(systemZone).atZone(systemZone).toLocalDate())}"
        }
        return base + suffix
    }

    /** `2026年12月31日`（不补零，与系统日历风格一致）。 */
    private fun formatDate(d: java.time.LocalDate): String = "${d.year}年${d.monthValue}月${d.dayOfMonth}日"
}
