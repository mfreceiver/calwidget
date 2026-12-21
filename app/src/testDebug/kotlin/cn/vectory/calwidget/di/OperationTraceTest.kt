package cn.vectory.calwidget.di

import cn.vectory.calwidget.core.model.PendingTodoListCreate
import cn.vectory.calwidget.core.sync.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class OperationTraceTest {
    @Test fun reportUsesOnlyCodesAndCounts() {
        val report = SyncReport(
            errors = listOf("private-message"),
            startedAtMs = 10, finishedAtMs = 28,
            categoryResults = mapOf(SyncCategory.TODOS to SyncCategoryResult(attempted = true, pulled = 4)),
            issues = listOf(SyncIssue(SyncPhase.PULL, SyncIssueKind.SERVER, httpStatus = 503)),
        )
        val line = OperationTrace.summary(SyncSource.MANUAL, setOf(SyncCategory.TODOS), report)
        assertFalse(line.contains("private-message"))
        assertTrue(line.contains("TODOS=pulled:4"))
        assertTrue(line.contains("issue=PULL/SERVER/1/503"))
        assertTrue(line.contains("elapsedMs=18"))
    }

    @Test fun listTraceExcludesNamesPathsAndExceptionMessages() = runTest {
        val lines = mutableListOf<String>()
        val target = ListTarget("private-account", 1, "private-id", "/private-path/", "private-name", false)
        val cancel = CancellationException("private-cancel")
        val delegate = object : TodoListManager {
            override suspend fun createList(name: String, retry: Boolean) = ListResult.Success("private-id")
            override suspend fun renameList(target: ListTarget, newName: String) = throw cancel
            override suspend fun deleteList(confirmed: ListTarget) = ListResult.NeedsReview(message = "private-message")
            override suspend fun reviewFrozen(target: ListTarget) = FrozenReview.ABSENT_UNCONFIRMED
            override suspend fun recoverPendingCreate() = throw IllegalStateException("private-failure")
            override suspend fun recoverPendingCreateLocked() = null
            override suspend fun abandonPendingCreate(expectedAccountId: String, expected: PendingTodoListCreate) =
                ListResult.Failure(ListFailure.CHANGED)
        }
        val manager = TracedLists(delegate) { lines += it }
        assertEquals(ListResult.Success("private-id"), manager.createList("private-input", true))
        assertTrue(manager.deleteList(target) is ListResult.NeedsReview)
        assertEquals(FrozenReview.ABSENT_UNCONFIRMED, manager.reviewFrozen(target))
        try { manager.renameList(target, "private-new"); fail() } catch (e: CancellationException) { assertSame(cancel, e) }
        try { manager.recoverPendingCreate(); fail() } catch (e: IllegalStateException) { assertEquals("private-failure", e.message) }
        assertEquals(listOf("success", "needsReview", "ABSENT_UNCONFIRMED", "cancelled", "exception"),
            lines.map { it.substringAfter("result=").substringBefore(' ') })
        assertTrue(lines.none { "private" in it })
    }
}
