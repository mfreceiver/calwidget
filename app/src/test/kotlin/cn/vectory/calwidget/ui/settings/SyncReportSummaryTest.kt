package cn.vectory.calwidget.ui.settings

import cn.vectory.calwidget.core.sync.SyncIssue
import cn.vectory.calwidget.core.sync.SyncIssueKind
import cn.vectory.calwidget.core.sync.SyncPhase
import cn.vectory.calwidget.core.sync.SyncReport
import cn.vectory.calwidget.data.settings.SyncDiagnostics
import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.LocalDateTime
import java.time.ZoneId

class SyncReportSummaryTest {

    private val zone: ZoneId = ZoneId.of("Asia/Shanghai")

    private fun ms(time: LocalDateTime): Long = time.atZone(zone).toInstant().toEpochMilli()

    @Test
    fun `当天只显示时分 非当天显示月日`() {
        val now = ms(LocalDateTime.of(2026, 11, 28, 12, 0))
        assertEquals("09:05", SyncReportSummary.formatSyncTime(ms(LocalDateTime.of(2026, 11, 28, 9, 5)), now, zone))
        assertEquals("11月27日 23:59", SyncReportSummary.formatSyncTime(ms(LocalDateTime.of(2026, 11, 27, 23, 59)), now, zone))
        assertEquals("1月2日 00:00", SyncReportSummary.formatSyncTime(ms(LocalDateTime.of(2027, 1, 2, 0, 0)), now, zone))
    }

    @Test
    fun `空报告为没有变化`() {
        assertEquals("同步完成，没有变化", SyncReportSummary.format(SyncReport(startedAtMs = 1, finishedAtMs = 2)))
    }

    @Test
    fun `报告各部分按顺序拼接`() {
        val text = SyncReportSummary.format(
            SyncReport(
                pushed = 2,
                pushRetrying = 1,
                pushConflicts = 1,
                pushErrors = 3,
                calendarsAdded = 1,
                pulledCalendars = 2,
                skippedByCtag = 1,
                pulledInserted = 4,
                pulledUpdated = 5,
                pulledDeleted = 6,
                pulledConflicts = 1,
                errors = listOf("a", "b"),
            ),
        )
        assertEquals(
            "同步完成：推送 2 项，1 项等待重试，1 项推送冲突，3 项推送失败，新增 1 个日历，" +
                "拉取 2 个日历（新增 4、更新 5、删除 6），1 项拉取冲突，跳过 1 个未变化日历，2 个错误",
            text,
        )
    }

    @Test
    fun `仅拉取且无变化时仍显示拉取部分`() {
        val text = SyncReportSummary.format(SyncReport(pulledCalendars = 1))
        assertEquals("同步完成：拉取 1 个日历（新增 0、更新 0、删除 0）", text)
    }

    @Test
    fun `最近一次同步从结构化状态生成安全中文`() {
        assertEquals(listOf("上次同步未完成，重试后可查看原因"), SyncReportSummary.reasons(SyncDiagnostics(legacyFailure = true)))
        val issue = SyncIssue(SyncPhase.PULL, SyncIssueKind.AUTH, httpStatus = 401, count = 2)
        assertEquals(listOf("拉取日历 · 服务器拒绝验证账户（HTTP 401）（2 项）"),
            SyncReportSummary.reasons(SyncDiagnostics(issues = listOf(issue))))
    }
}
