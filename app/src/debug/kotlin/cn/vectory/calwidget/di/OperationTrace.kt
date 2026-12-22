package cn.vectory.calwidget.di

import android.util.Log
import cn.vectory.calwidget.core.model.PendingTodoListCreate
import cn.vectory.calwidget.core.storage.TodoListOperation
import cn.vectory.calwidget.core.sync.FrozenReview
import cn.vectory.calwidget.core.sync.ListResult
import cn.vectory.calwidget.core.sync.ListTarget
import cn.vectory.calwidget.core.sync.SyncCategory
import cn.vectory.calwidget.core.sync.SyncReport
import cn.vectory.calwidget.core.sync.SyncSource
import cn.vectory.calwidget.core.sync.TodoListManager
import kotlinx.coroutines.CancellationException

/** 仅输出枚举和计数。不要拼接请求、结果对象、异常或用户输入。 */
internal object OperationTrace {
    fun lists(manager: TodoListManager): TodoListManager = TracedLists(manager) { Log.d("CalWidgetLists", it) }

    fun sync(source: SyncSource, categories: Set<SyncCategory>, report: SyncReport) {
        Log.d("CalWidgetSync", summary(source, categories, report))
    }

    fun summary(source: SyncSource, categories: Set<SyncCategory>, report: SyncReport): String = buildString {
        append("source=$source categories=${categories.joinToString(",") { it.name }}")
        append(" elapsedMs=${report.duration.toMillis()} problems=${report.hasProblems}")
        append(" pushed=${report.pushed} retry=${report.pushRetrying} conflicts=${report.pushConflicts + report.pulledConflicts}")
        append(" errors=${report.errors.size} pushErrors=${report.pushErrors}")
        for ((category, result) in report.categoryResults) {
            append(" $category=")
            append(when {
                result.skipped -> "skipped"
                !result.attempted -> "idle"
                else -> "pulled:${result.pulled}"
            })
        }
        report.issues.take(5).forEach {
            append(" issue=${it.phase}/${it.kind}/${it.count}")
            it.httpStatus?.let { code -> append("/$code") }
        }
    }
}

internal class TracedLists(
    private val manager: TodoListManager,
    private val emit: (String) -> Unit,
) : TodoListManager {
    override suspend fun createList(name: String, retry: Boolean) =
        trace(if (retry) "retryCreate" else "create") { manager.createList(name, retry) }

    override suspend fun renameList(target: ListTarget, newName: String) =
        trace("rename") { manager.renameList(target, newName) }

    override suspend fun deleteList(confirmed: ListTarget) =
        trace("delete") { manager.deleteList(confirmed) }

    override suspend fun reviewFrozen(target: ListTarget) =
        trace("reviewFrozen") { manager.reviewFrozen(target) }

    override suspend fun dismissRename(target: ListTarget, expected: TodoListOperation) =
        trace("dismissRename") { manager.dismissRename(target, expected) }

    override suspend fun removeExternalCopy(target: ListTarget, taskCount: Long) =
        trace("removeExternalCopy") { manager.removeExternalCopy(target, taskCount) }

    override suspend fun detectExternalRemovalsLocked() =
        trace("detectExternalRemovals") { manager.detectExternalRemovalsLocked() }

    override suspend fun recoverPendingCreate() =
        trace("recover") { manager.recoverPendingCreate() }

    override suspend fun recoverPendingCreateLocked() =
        trace("recoverLocked") { manager.recoverPendingCreateLocked() }

    override suspend fun abandonPendingCreate(expectedAccountId: String, expected: PendingTodoListCreate) =
        trace("abandon") { manager.abandonPendingCreate(expectedAccountId, expected) }

    private suspend inline fun <T> trace(operation: String, block: () -> T): T {
        val start = System.nanoTime()
        var outcome = "exception"
        try {
            val result = block()
            outcome = when (result) {
                is FrozenReview -> result.name
                is ListResult.Failure -> result.reason.name
                is ListResult.NeedsReview -> "needsReview"
                is ListResult.Success -> "success"
                ListResult.CreateAbandoned -> "abandoned"
                Unit -> "success"
                else -> "noResult"
            }
            return result
        } catch (e: CancellationException) {
            outcome = "cancelled"
            throw e
        } finally {
            emit("operation=$operation result=$outcome elapsedMs=${(System.nanoTime() - start) / 1_000_000}")
        }
    }
}
