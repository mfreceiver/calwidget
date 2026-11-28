package cn.vectory.calwidget.data.sync

import cn.vectory.calwidget.core.sync.SyncIssue
import cn.vectory.calwidget.core.sync.SyncIssueKind
import cn.vectory.calwidget.core.sync.SyncPhase
import cn.vectory.calwidget.data.settings.SyncDiagnostics
import cn.vectory.calwidget.data.settings.SyncOutcome
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ForegroundSyncPolicyTest {
    private var now = 1_000_000L
    private var elapsed = 5_000L
    private val policy = ForegroundSyncPolicy({ now }, { elapsed })

    @Test
    fun skipsAccountlessOfflineAndRunningWithoutConsumingFirstTrigger() {
        val diagnostics = SyncDiagnostics()
        assertFalse(policy.shouldSync(false, true, false, diagnostics))
        assertFalse(policy.shouldSync(true, false, false, diagnostics))
        assertFalse(policy.shouldSync(true, true, true, diagnostics))
        assertTrue(policy.shouldSync(true, true, false, diagnostics))
        now += 86_400_000
        assertFalse(policy.shouldSync(true, true, false, diagnostics))
        elapsed += 60_000
        assertTrue(policy.shouldSync(true, true, false, diagnostics))
    }

    @Test
    fun waitsFifteenMinutesAfterSuccessAndSixtySecondsAfterTransientFailure() {
        val success = SyncDiagnostics(successMs = now, outcome = SyncOutcome.SUCCESS)
        now += 899_999
        assertFalse(policy.shouldSync(true, true, false, success))
        now++
        assertTrue(policy.shouldSync(true, true, false, success))

        val transient = SyncDiagnostics(attemptMs = now, successMs = now - 30_000, outcome = SyncOutcome.RETRYABLE_FAILURE)
        now += 59_999
        elapsed += 60_000
        assertFalse(policy.shouldSync(true, true, false, transient))
        now++
        assertTrue(policy.shouldSync(true, true, false, transient))
    }

    @Test
    fun confirmedOfflineResetResumesOnReconnectWithinTheNormalCooldown() {
        assertTrue(policy.shouldSync(true, true, false, SyncDiagnostics()))
        elapsed += 5_000
        val waiting = SyncDiagnostics(resetPending = true, successMs = now)
        assertFalse(policy.shouldSync(true, false, false, waiting))
        assertTrue(policy.shouldSync(true, true, false, waiting))
    }

    @Test
    fun authenticationAndCertificateFailuresWaitForManualActionOrAccountChange() {
        for (kind in listOf(SyncIssueKind.AUTH, SyncIssueKind.CERTIFICATE)) {
            val diagnostics = SyncDiagnostics(
                attemptMs = 1,
                outcome = SyncOutcome.ACTION_REQUIRED,
                issues = listOf(SyncIssue(SyncPhase.DISCOVERY, kind)),
            )
            assertFalse(policy.shouldSync(true, true, false, diagnostics))
        }
        val resetWaiting = SyncDiagnostics(resetPending = true, successMs = now)
        assertTrue(policy.shouldSync(true, true, false, resetWaiting))
        assertFalse(policy.shouldSync(true, true, false, SyncDiagnostics()))
        policy.accountChanged()
        assertTrue(policy.shouldSync(true, true, false, SyncDiagnostics()))
    }

    @Test
    fun nonCredentialActionRequiredFailuresWaitForTheUserEvenWhenNothingEverSucceeded() {
        val kinds = listOf(
            SyncIssueKind.PERMISSION, SyncIssueKind.NO_CALENDARS, SyncIssueKind.UNSAFE_REDIRECT,
            SyncIssueKind.DISCOVERY_PATH, SyncIssueKind.PROTOCOL, SyncIssueKind.INVALID_TARGET,
        )
        for (kind in kinds) {
            val diagnostics = SyncDiagnostics(
                attemptMs = 1,
                outcome = SyncOutcome.ACTION_REQUIRED,
                issues = listOf(SyncIssue(SyncPhase.DISCOVERY, kind)),
            )
            assertFalse(kind.name, policy.shouldSync(true, true, false, diagnostics))
            now += 86_400_000
            elapsed += 86_400_000
            assertFalse(kind.name, policy.shouldSync(true, true, false, diagnostics))
        }
    }

    @Test
    fun conflictOnlyFailureKeepsTheRegularRefreshCadence() {
        val conflicts = SyncDiagnostics(
            attemptMs = now,
            outcome = SyncOutcome.ACTION_REQUIRED,
            issues = listOf(SyncIssue(SyncPhase.PULL, SyncIssueKind.CONFLICT)),
        )
        assertFalse(policy.shouldSync(true, true, false, conflicts))
        now += 899_999
        elapsed += 60_000
        assertFalse(policy.shouldSync(true, true, false, conflicts))
        now++
        assertTrue(policy.shouldSync(true, true, false, conflicts))
    }

    @Test
    fun pendingResetIsDebouncedWhenConnectivityFlaps() {
        val waiting = SyncDiagnostics(resetPending = true, successMs = now)
        assertTrue(policy.shouldSync(true, true, false, waiting))
        assertFalse(policy.shouldSync(true, true, false, waiting))
        elapsed += 2_999
        assertFalse(policy.shouldSync(true, true, false, waiting))
        elapsed++
        assertTrue(policy.shouldSync(true, true, false, waiting))
    }
}
