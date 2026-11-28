package cn.vectory.calwidget.ui.settings

import cn.vectory.calwidget.core.sync.SyncReport
import cn.vectory.calwidget.data.settings.SyncDiagnostics
import java.time.Instant
import java.time.ZoneId

/** 「同步」页状态文案：上次同步时间与最近一次 [SyncReport] 摘要。纯 Kotlin。 */
object SyncReportSummary {

    /** 「HH:mm」；非当天（相对当前时间）则「M月d日 HH:mm」。 */
    fun formatSyncTime(atMs: Long, zone: ZoneId): String = formatSyncTime(atMs, System.currentTimeMillis(), zone)

    fun formatSyncTime(atMs: Long, nowMs: Long, zone: ZoneId): String {
        val time = Instant.ofEpochMilli(atMs).atZone(zone)
        val hhmm = "${time.hour.toString().padStart(2, '0')}:${time.minute.toString().padStart(2, '0')}"
        val sameDay = time.toLocalDate() == Instant.ofEpochMilli(nowMs).atZone(zone).toLocalDate()
        return if (sameDay) hhmm else "${time.monthValue}月${time.dayOfMonth}日 $hhmm"
    }

    fun reasons(diagnostics: SyncDiagnostics): List<String> = when {
        diagnostics.legacyFailure -> listOf("上次同步未完成，重试后可查看原因")
        diagnostics.issues.isEmpty() && diagnostics.hasProblems -> listOf("上次同步未完成")
        else -> diagnostics.issues.map { issue ->
            val count = if (issue.count > 1) "（${issue.count} 项）" else ""
            "${issue.phase.label} · ${issue.message}$count"
        }
    }

    /** 摘要一行：无变化时为「同步完成，没有变化」。 */
    fun format(report: SyncReport): String {
        val parts = mutableListOf<String>()
        if (report.pushed > 0) parts += "推送 ${report.pushed} 项"
        if (report.pushRetrying > 0) parts += "${report.pushRetrying} 项等待重试"
        if (report.pushConflicts > 0) parts += "${report.pushConflicts} 项推送冲突"
        if (report.pushErrors > 0) parts += "${report.pushErrors} 项推送失败"
        if (report.calendarsAdded > 0) parts += "新增 ${report.calendarsAdded} 个日历"
        if (report.pulledCalendars > 0) {
            parts += "拉取 ${report.pulledCalendars} 个日历（新增 ${report.pulledInserted}、更新 ${report.pulledUpdated}、删除 ${report.pulledDeleted}）"
        }
        if (report.pulledConflicts > 0) parts += "${report.pulledConflicts} 项拉取冲突"
        if (report.skippedByCtag > 0) parts += "跳过 ${report.skippedByCtag} 个未变化日历"
        if (report.errors.isNotEmpty()) parts += "${report.errors.size} 个错误"
        return if (parts.isEmpty()) "同步完成，没有变化" else "同步完成：" + parts.joinToString("，")
    }
}
