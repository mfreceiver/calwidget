package cn.vectory.calwidget.syncadapter

import cn.vectory.calwidget.core.sync.SyncIssue
import cn.vectory.calwidget.core.sync.SyncIssueKind
import cn.vectory.calwidget.core.sync.SyncPhase
import java.io.IOException
import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.TimeoutException
import kotlin.coroutines.cancellation.CancellationException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class SyncStatsMapperTest {

    private fun issue(kind: SyncIssueKind, count: Int = 1) = SyncIssue(SyncPhase.SYNC, kind, count = count)

    @Test
    fun cancellationIsRethrownVerbatimAndNeverCounted() {
        val cancel = CancellationException("cancel")
        try {
            SyncStatsMapper.mapThrowable(cancel)
            fail("CancellationException 必须原样重抛")
        } catch (e: CancellationException) {
            assertSame(cancel, e)
        }
    }

    @Test
    fun ioAndTimeoutThrowablesCountAsIoExceptions() {
        val throwables = listOf(
            IOException("io"),
            SocketTimeoutException("timeout"),
            InterruptedIOException("interrupted"),
            ConnectException("refused"),
            UnknownHostException("dns"),
            TimeoutException("future"),
        )
        for (t in throwables) {
            assertEquals(t.toString(), MappedSyncStats(numIoExceptions = 1), SyncStatsMapper.mapThrowable(t))
        }
    }

    @Test
    fun unknownThrowableFallsBackToRetryableIo() {
        assertEquals(MappedSyncStats(numIoExceptions = 1), SyncStatsMapper.mapThrowable(IllegalStateException("bug")))
        assertEquals(MappedSyncStats(numIoExceptions = 1), SyncStatsMapper.mapThrowable(RuntimeException("wrapped", IOException("cause"))))
    }

    @Test
    fun emptyIssuesYieldZeroStats() {
        val stats = SyncStatsMapper.mapIssues(emptyList())
        assertEquals(MappedSyncStats(), stats)
        assertFalse(stats.hasErrors)
    }

    @Test
    fun authProtocolConflictAndNetworkIssuesMapToTheirOwnCounter() {
        assertEquals(MappedSyncStats(numAuthExceptions = 1), SyncStatsMapper.mapIssues(listOf(issue(SyncIssueKind.AUTH))))
        assertEquals(MappedSyncStats(numParseExceptions = 1), SyncStatsMapper.mapIssues(listOf(issue(SyncIssueKind.PROTOCOL))))
        assertEquals(MappedSyncStats(numConflictDetectedExceptions = 1), SyncStatsMapper.mapIssues(listOf(issue(SyncIssueKind.CONFLICT))))
        assertEquals(MappedSyncStats(numIoExceptions = 1), SyncStatsMapper.mapIssues(listOf(issue(SyncIssueKind.NETWORK))))
    }

    @Test
    fun mixedIssuesAccumulatePerCounter() {
        val stats = SyncStatsMapper.mapIssues(
            listOf(
                issue(SyncIssueKind.AUTH),
                issue(SyncIssueKind.AUTH),
                issue(SyncIssueKind.NETWORK),
                issue(SyncIssueKind.SERVER),
                issue(SyncIssueKind.CERTIFICATE),
                issue(SyncIssueKind.PROTOCOL),
                issue(SyncIssueKind.CONFLICT),
                issue(SyncIssueKind.UNCONFIRMED_RESIDUE),
            ),
        )
        assertEquals(
            MappedSyncStats(numIoExceptions = 3, numAuthExceptions = 2, numParseExceptions = 1, numConflictDetectedExceptions = 2),
            stats,
        )
        assertTrue(stats.hasErrors)
    }

    @Test
    fun issueCountIsSummedNotJustCountedOnce() {
        val stats = SyncStatsMapper.mapIssues(
            listOf(
                issue(SyncIssueKind.CONFLICT, count = 5),
                issue(SyncIssueKind.NETWORK, count = 0),
            ),
        )
        assertEquals(MappedSyncStats(numIoExceptions = 1, numConflictDetectedExceptions = 5), stats)
    }

    @Test
    fun everyIssueKindMapsToExactlyOneDocumentedCounter() {
        val expected = mapOf(
            SyncIssueKind.AUTH to MappedSyncStats(numAuthExceptions = 1),
            SyncIssueKind.PERMISSION to MappedSyncStats(numAuthExceptions = 1),
            SyncIssueKind.NETWORK to MappedSyncStats(numIoExceptions = 1),
            SyncIssueKind.SERVER to MappedSyncStats(numIoExceptions = 1),
            SyncIssueKind.CERTIFICATE to MappedSyncStats(numIoExceptions = 1),
            SyncIssueKind.UNSAFE_REDIRECT to MappedSyncStats(numIoExceptions = 1),
            SyncIssueKind.MEMBER_REDIRECT to MappedSyncStats(numIoExceptions = 1),
            SyncIssueKind.ACCEPTED_PENDING to MappedSyncStats(numIoExceptions = 1),
            SyncIssueKind.PROTOCOL to MappedSyncStats(numParseExceptions = 1),
            SyncIssueKind.STORAGE to MappedSyncStats(numParseExceptions = 1),
            SyncIssueKind.INVALID_TARGET to MappedSyncStats(numParseExceptions = 1),
            SyncIssueKind.DISCOVERY_PATH to MappedSyncStats(numParseExceptions = 1),
            SyncIssueKind.NO_CALENDARS to MappedSyncStats(numParseExceptions = 1),
            SyncIssueKind.CONFLICT to MappedSyncStats(numConflictDetectedExceptions = 1),
            SyncIssueKind.UNCONFIRMED_RESIDUE to MappedSyncStats(numConflictDetectedExceptions = 1),
            SyncIssueKind.SERIES_REMOVAL_BLOCKED to MappedSyncStats(numConflictDetectedExceptions = 1),
        )
        // 表必须覆盖全部 issue 类别：新增 SyncIssueKind 时此处先失败，提醒补映射
        assertEquals(SyncIssueKind.entries.size, expected.size)
        for (kind in SyncIssueKind.entries) {
            val stats = SyncStatsMapper.mapIssues(listOf(issue(kind)))
            assertEquals(kind.name, expected.getValue(kind), stats)
            assertTrue(kind.name, stats.hasErrors)
        }
    }
}
