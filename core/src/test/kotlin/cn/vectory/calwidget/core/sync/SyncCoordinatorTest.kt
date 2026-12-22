package cn.vectory.calwidget.core.sync

import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.ExperimentalCoroutinesApi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SyncCoordinatorTest {
    private val credentials = CalDavCredentials("https://example.invalid/", "test", "test")

    @Test
    fun reviewSignalChangesRevisionWithoutRunningListEffects() = runTest {
        val engine = object : SyncEngine {
            override suspend fun sync(credentials: CalDavCredentials, forceFullPull: Boolean) = SyncReport()
        }
        val coordinator = SyncCoordinator(engine, backgroundScope)
        var effects = 0
        coordinator.listEffects = TodoListEffects { _, _ -> effects++ }
        coordinator.runExclusive { coordinator.notifyListReviewChanged() }
        assertEquals(1L, coordinator.listRevision.value)
        assertEquals(0, effects)
    }

    @Test
    fun pendingResetAndFullPullAreMergedAndWaitersGetTheirOwnRound() = runTest {
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val full = mutableListOf<Boolean>()
        val reports = mutableListOf<Pair<SyncSource, SyncReport>>()
        val engine = object : SyncEngine {
            override suspend fun sync(credentials: CalDavCredentials, forceFullPull: Boolean): SyncReport {
                full += forceFullPull
                if (full.size == 1) {
                    started.complete(Unit)
                    release.await()
                }
                return SyncReport(pulledCalendars = full.size)
            }
        }
        val coordinator = SyncCoordinator(engine, backgroundScope, onRunReport = { request, report ->
            reports += request.source to report
        })
        val first = async { coordinator.syncNow(credentials) }
        started.await()
        coordinator.requestSync(credentials, forceFullPull = true)
        val second = async { coordinator.syncNow(credentials, source = SyncSource.RESET, reset = true) }
        runCurrent()
        coordinator.requestSync(credentials)
        release.complete(Unit)
        runCurrent()

        assertEquals(1, first.await().pulledCalendars)
        assertEquals(2, second.await().pulledCalendars)
        assertEquals(listOf(false, true), full)
        assertEquals(listOf(SyncSource.MANUAL, SyncSource.RESET), reports.map { it.first })
        assertEquals(SyncRunState.IDLE, coordinator.state.value)
    }

    @Test
    fun newRequestDuringFinalReportIsDrainedAndIdleObserverCanStartAnotherRun() = runTest {
        var rounds = 0
        val engine = object : SyncEngine {
            override suspend fun sync(credentials: CalDavCredentials, forceFullPull: Boolean): SyncReport = SyncReport(pulledCalendars = ++rounds)
        }
        lateinit var coordinator: SyncCoordinator
        coordinator = SyncCoordinator(engine, backgroundScope, onRunReport = { _, report ->
            if (report.pulledCalendars == 1) coordinator.requestSync(credentials)
        })
        coordinator.requestSync(credentials)
        runCurrent()
        assertEquals(2, rounds)
        assertEquals(SyncRunState.IDLE, coordinator.state.value)
        coordinator.requestSync(credentials)
        runCurrent()
        assertEquals(3, rounds)
    }

    @Test
    fun accountChangeSerializesAfterCurrentReportAndInvalidatesOldQueuedResults() = runTest {
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val actions = mutableListOf<String>()
        val coordinator = SyncCoordinator(object : SyncEngine {
            override suspend fun sync(credentials: CalDavCredentials, forceFullPull: Boolean): SyncReport {
                started.complete(Unit)
                release.await()
                actions += "sync"
                return SyncReport()
            }
        }, backgroundScope, onRunReport = { _, _ -> actions += "report" })
        coordinator.requestSync(credentials)
        started.await()
        val change = launch { coordinator.changeAccount { actions += "account" } }
        runCurrent()
        coordinator.requestSync(credentials)
        release.complete(Unit)
        runCurrent()
        change.join()
        assertEquals(listOf("sync", "report", "account"), actions)
    }

    @Test
    fun fallbackSanitizesExceptionsAndPreservesCancellation() = runTest {
        val secret = "https://user:private@example.invalid/?token=test Authorization TEST ICS SUMMARY"
        val coordinator = SyncCoordinator(object : SyncEngine {
            override suspend fun sync(credentials: CalDavCredentials, forceFullPull: Boolean): SyncReport {
                if (forceFullPull) throw CancellationException()
                throw IOException(secret)
            }
        }, backgroundScope)
        val first = async { coordinator.syncNow(credentials) }
        runCurrent()
        val report = first.await()
        assertTrue(report.hasRetryableFailures)
        assertEquals(SyncIssueKind.NETWORK, report.issues.single().kind)
        assertFalse(report.errors.joinToString().contains(secret))
        val cancelled = async { coordinator.syncNow(credentials, forceFullPull = true) }
        runCurrent()
        assertTrue(cancelled.isCancelled)
        assertEquals(SyncRunState.IDLE, coordinator.state.value)
    }

    @Test
    fun legacyEventDiagnosticsOnlyDisplayApprovedReasons() {
        assertEquals("上传修改失败", safeStoredPushError("目标路径不在服务器源内: https://test:secret@example.invalid/?token=private"))
        assertEquals("服务器拒绝访问（HTTP 403）", safeStoredPushError("HTTP 403"))
        assertEquals("原日历资源无法删除（HTTP 403）", safeStoredPushError("原日历资源无法删除（HTTP 403）"))
    }

    @Test
    fun reportSeparatesUserAttentionFromAutomaticRetry() {
        assertTrue(SyncReport(errors = listOf("旧错误")).hasRetryableFailures)
        assertTrue(SyncReport(errors = listOf("旧错误")).hasProblems)
        for (kind in listOf(SyncIssueKind.AUTH, SyncIssueKind.CERTIFICATE, SyncIssueKind.CONFLICT)) {
            val report = SyncReport(issues = listOf(SyncIssue(SyncPhase.PUSH, kind)))
            assertTrue(report.hasProblems)
            assertFalse(report.hasRetryableFailures)
        }
        val notice = SyncReport(issues = listOf(SyncIssue(SyncPhase.DISCOVERY, SyncIssueKind.DISCOVERY_PATH, SyncSeverity.NOTICE)))
        assertFalse(notice.hasProblems)
        assertFalse(notice.hasRetryableFailures)
    }

    @Test
    fun skippedRoundsAreNotReportedSoTheyCannotOverwriteRecordedFailures() = runTest {
        var rounds = 0
        val published = mutableListOf<SyncReport>()
        val coordinator = SyncCoordinator(
            engine = object : SyncEngine {
                override suspend fun sync(credentials: CalDavCredentials, forceFullPull: Boolean): SyncReport =
                    SyncReport(pulledCalendars = ++rounds)
            },
            scope = backgroundScope,
            prepare = { request -> request.takeIf { it.forceFullPull } },
            onRunReport = { _, report -> published += report },
            onReport = { published += it },
        )

        val skipped = coordinator.syncNow(credentials)
        val executed = coordinator.syncNow(credentials, forceFullPull = true)
        runCurrent()

        assertEquals(0, skipped.pulledCalendars)
        assertFalse(skipped.hasProblems)
        assertEquals(1, executed.pulledCalendars)
        assertEquals(1, rounds)
        assertEquals(2, published.size)
        assertEquals(SyncRunState.IDLE, coordinator.state.value)
    }

    @Test
    fun prepareFailureIsReportedAsRetryableNetworkIssueWithoutLeakingDetails() = runTest {
        var engineRounds = 0
        val reports = mutableListOf<SyncReport>()
        val coordinator = SyncCoordinator(
            engine = object : SyncEngine {
                override suspend fun sync(credentials: CalDavCredentials, forceFullPull: Boolean): SyncReport =
                    SyncReport(pulledCalendars = ++engineRounds)
            },
            scope = backgroundScope,
            prepare = { throw IOException("offline detail must not leak") },
            onReport = { reports += it },
        )

        val report = coordinator.syncNow(credentials)
        runCurrent()

        assertEquals(0, engineRounds)
        assertTrue(report.hasRetryableFailures)
        val issue = report.issues.single()
        assertEquals(SyncIssueKind.NETWORK, issue.kind)
        assertEquals(SyncPhase.SYNC, issue.phase)
        assertFalse(report.errors.single().contains("offline detail"))
        assertEquals(listOf(report), reports)
        assertEquals(SyncRunState.IDLE, coordinator.state.value)
    }
}
