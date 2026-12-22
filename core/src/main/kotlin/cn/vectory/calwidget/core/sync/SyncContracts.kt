package cn.vectory.calwidget.core.sync

import java.time.Duration
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** 账户凭据别名（定义已下沉至 `core.caldav` 以解除 `core.caldav -> core.sync` 反向依赖环）。 */
typealias CalDavCredentials = cn.vectory.calwidget.core.caldav.CalDavCredentials

/** 同步类别（日历事件 / 待办 / 通讯录）。 */
enum class SyncCategory {
    EVENTS,
    TODOS,
    CONTACTS;

    companion object {
        val ALL: Set<SyncCategory> = entries.toSet()
    }
}

/** 单一同步类别的执行结果摘要。 */
data class SyncCategoryResult(
    val attempted: Boolean = false,
    val skipped: Boolean = false,
    val pulled: Int = 0,
    val issues: List<SyncIssue> = emptyList(),
)

/** 一轮同步的结果摘要（供 UI 状态条与诊断页展示）。 */
data class SyncReport(
    /** 阶段 A：远端发现到的日历数、其中新入库的数量。 */
    val calendarsDiscovered: Int = 0,
    val calendarsAdded: Int = 0,
    /** 阶段 B：成功推送的 outbox 条数 / 进入退避重试的条数 / 转为冲突的条数 / 进入 ERROR 的条数。 */
    val pushed: Int = 0,
    val pushRetrying: Int = 0,
    val pushConflicts: Int = 0,
    val pushErrors: Int = 0,
    /** 阶段 C：实际拉取的日历数、被 ctag 短路跳过的日历数、插入/更新/远端删除/标记冲突的事件数。 */
    val pulledCalendars: Int = 0,
    val skippedByCtag: Int = 0,
    val pulledInserted: Int = 0,
    val pulledUpdated: Int = 0,
    val pulledDeleted: Int = 0,
    val pulledConflicts: Int = 0,
    /** 非致命错误（按日历/事件隔离，格式 `"<上下文>: <消息>"`）。 */
    val errors: List<String> = emptyList(),
    val startedAtMs: Long = 0,
    val finishedAtMs: Long = 0,
    val issues: List<SyncIssue> = emptyList(),
    /** 按同步类别拆分的结果摘要（未请求类别可省略或标为 `skipped = true`）。 */
    val categoryResults: Map<SyncCategory, SyncCategoryResult> = emptyMap(),
) {
    val duration: Duration get() = Duration.ofMillis((finishedAtMs - startedAtMs).coerceAtLeast(0))
    val hasConflicts: Boolean get() = pushConflicts + pulledConflicts > 0

    /** 存在处于退避重试中的条目或整体性错误（网络不可达等），下一轮应继续尝试。 */
    val hasRetryableFailures: Boolean get() =
        if (issues.isEmpty()) pushRetrying > 0 || errors.isNotEmpty() else issues.any { it.retryable }

    /** 需要用户关注（冲突/永久错误/重试中）。 */
    val hasProblems: Boolean get() =
        hasConflicts || pushErrors > 0 ||
            (if (issues.isEmpty()) hasRetryableFailures else issues.any { it.severity == SyncSeverity.PROBLEM })
}

/** 单轮同步引擎：阶段 A 刷新/发现日历 → 阶段 B 推送 outbox → 阶段 C 逐日历拉取。 */
interface SyncEngine {
    /**
     * 执行一轮同步。[forceFullPull] 为 true 时跳过 ctag 与现有 sync-token，以便全量核对。
     * 单个日历或事件的失败以 [SyncReport.issues] 返回。
     */
    suspend fun sync(credentials: CalDavCredentials, forceFullPull: Boolean = false): SyncReport

    /**
     * 按完整 [SyncRequest] 执行一轮同步（携带 [SyncRequest.categories] 与触发来源 [SyncRequest.source]）。
     * 默认实现转发至双参 [sync] 以兼容既有简化替身。
     */
    suspend fun sync(request: SyncRequest): SyncReport = sync(request.credentials, request.forceFullPull || request.reset)
}

enum class SyncRunState { IDLE, SYNCING, RESETTING }
enum class SyncSource { MANUAL, FOREGROUND, HOURLY, LOCAL_CHANGE, RESET }

data class SyncRequest(
    val credentials: CalDavCredentials,
    val forceFullPull: Boolean = false,
    val reset: Boolean = false,
    val source: SyncSource = SyncSource.LOCAL_CHANGE,
    val categories: Set<SyncCategory> = SyncCategory.ALL,
    /**
     * 套件级「本应用 ↔ 服务器」类别开关快照（由上层按全局设置填写，默认视为全部开启）。
     * 只影响新发现 / 未分类集合的默认通道推导：类别关闭时对应通道不默认开启，
     * 避免「集合通道开、类别关」让引擎扣住共享游标每轮全量重拉；与本次请求的 [categories] 无关
     * （单类别请求不得改写集合分类）。
     */
    val suiteCategories: Set<SyncCategory> = SyncCategory.ALL,
)

/** 同一临界区管理排队、升级与退出；排他锁同时保护账户切换和每轮同步。 */
class SyncCoordinator(
    private val engine: SyncEngine,
    private val scope: CoroutineScope,
    private val prepare: suspend (SyncRequest) -> SyncRequest? = { it },
    private val onRunReport: suspend (SyncRequest, SyncReport) -> Unit = { _, _ -> },
    private val onReport: (SyncReport) -> Unit = {},
) {
    private class Batch(var request: SyncRequest, val generation: Long, val result: CompletableDeferred<SyncReport> = CompletableDeferred())

    private val guard = Any()
    private val exclusive = Mutex()
    private val queue = ArrayDeque<Batch>()
    private var accountGeneration = 0L
    private val _state = MutableStateFlow(SyncRunState.IDLE)
    val state = _state.asStateFlow()
    val isRunning: Boolean get() = state.value != SyncRunState.IDLE

    suspend fun changeAccount(block: suspend () -> Unit) = exclusive.withLock {
        synchronized(guard) { accountGeneration++ }
        block()
    }

    /**
     * 在与账户切换及常规同步相同的排他锁内执行跨库任务（供同进程 `ContactsSyncAdapterService` 与清单管理复用）。
     *
     * 锁内登记的清单变更（如删除冻结后的刷新）在异常 / 取消时也要在锁外送达：本轮在**锁内**摘取自己的通知批次
     * （只含本调用持锁期间登记的条目，不会排出另一调用刚登记的通知），解锁后无论正常 / 异常 / 取消都派发；
     * 派发在不可取消上下文中执行，操作的**原异常 / 取消优先向上传播**，回调异常只记诊断、不替换原异常。
     */
    suspend fun runExclusive(block: suspend () -> Unit) {
        val posted = mutableListOf<ListChange>()
        var primary: Throwable? = null
        try {
            exclusive.withLock {
                try {
                    block()
                } finally {
                    takeListChanges(posted)
                }
            }
        } catch (t: Throwable) {
            primary = t
            throw t
        } finally {
            dispatchListChanges(posted, primary)
        }
    }

    // ---- 清单管理的「列表已变化」通知（docs/DESIGN.md §14.4 / §14.5）----
    // 清单管理在锁内登记，锁释放后（排他任务结束或每个同步轮次结束）在锁外按登记顺序发给 [listEffects]；
    // 回调里请求的首拉走普通排队，绝不在持锁期间等待同步。

    private val listChanges = ArrayDeque<ListChange>()
    // 独立的启动恢复和手动核对不改变同步状态。每批提交仅触发一次列表重读，不对外暴露清单标识。
    private val _listRevision = MutableStateFlow(0L)
    val listRevision = _listRevision.asStateFlow()

    /** 仅通知界面重新读取本地清单状态，不触发挂件、提醒或同步。 */
    fun notifyListReviewChanged() {
        _listRevision.update { it + 1 }
    }

    /** 清单管理回调（由 DI 在组合根设置，避免协调器与清单管理器的构造环）；未设置时登记的通知在冲刷时丢弃。 */
    @Volatile
    var listEffects: TodoListEffects? = null

    /** 最近一次清单变更通知失败的异常（仅诊断；core 不依赖日志库）。 */
    @Volatile
    var lastListChangeError: Exception? = null
    private set

    /** 在锁内登记一次清单变更；同一清单多次登记合并为「需要首拉」优先。 */
    fun postListChange(calendarId: String, requestInitialSync: Boolean) {
        synchronized(guard) {
            val existing = listChanges.indexOfFirst { it.calendarId == calendarId }
            if (existing >= 0) {
                if (requestInitialSync) listChanges[existing] = ListChange(calendarId, true)
                return
            }
            listChanges.addLast(ListChange(calendarId, requestInitialSync))
        }
    }

    /** 把队列里现存的全部清单变更取出后在锁外发送给 [listEffects]（供不在排他锁内的调用方收尾）；回调异常只丢弃该条，取消上抛。 */
    suspend fun flushListChanges() {
        val posted = mutableListOf<ListChange>()
        takeListChanges(posted)
        dispatchListChanges(posted, null)
    }

    /** 锁内摘取：把队列中已登记的变更移入 [into]（调用方持锁时执行，保证批次只含本轮登记的条目）。 */
    private fun takeListChanges(into: MutableList<ListChange>) {
        synchronized(guard) {
            into += listChanges
            listChanges.clear()
        }
    }

    /**
     * 锁外派发一批清单变更（不可取消上下文）。回调异常只记诊断并继续下一条；
     * 回调抛出的 [CancellationException] 在没有操作原异常（[primary]）时向上传播，否则同样只记诊断——
     * 操作先抛异常 / 取消时，不被回调的异常替换，也不中断剩余通知的排空。
     */
    private suspend fun dispatchListChanges(batch: List<ListChange>, primary: Throwable?) {
        if (batch.isEmpty()) return
        _listRevision.update { it + 1 }
        withContext(NonCancellable) {
            for (next in batch) {
                val effects = listEffects ?: return@withContext
                try {
                    effects.onListsChanged(next.calendarId, next.requestInitialSync)
                } catch (e: CancellationException) {
                    lastListChangeError = e
                    if (primary == null) throw e
                    return@withContext
                } catch (e: Exception) {
                    // 通知失败不改变已完成的清单操作结果
                    lastListChangeError = e
                }
            }
        }
    }

    private data class ListChange(val calendarId: String, val requestInitialSync: Boolean)

    suspend fun syncNow(
        credentials: CalDavCredentials,
        forceFullPull: Boolean = false,
        source: SyncSource = SyncSource.MANUAL,
        reset: Boolean = false,
        categories: Set<SyncCategory> = SyncCategory.ALL,
    ): SyncReport = enqueue(SyncRequest(credentials, forceFullPull, reset, source, categories)).await()

    fun requestSync(
        credentials: CalDavCredentials,
        forceFullPull: Boolean = false,
        source: SyncSource = SyncSource.LOCAL_CHANGE,
        reset: Boolean = false,
        onlyIfIdle: Boolean = false,
        categories: Set<SyncCategory> = SyncCategory.ALL,
    ) {
        enqueue(SyncRequest(credentials, forceFullPull, reset, source, categories), onlyIfIdle)
    }

    private fun enqueue(request: SyncRequest, onlyIfIdle: Boolean = false): CompletableDeferred<SyncReport> {
        val (batch, start) = synchronized(guard) {
            if (onlyIfIdle && isRunning) return CompletableDeferred(SyncReport())
            val existing = queue.lastOrNull()?.takeIf { it.generation == accountGeneration && it.request.credentials == request.credentials }
            if (existing != null) {
                val previous = existing.request
                existing.request = request.copy(
                    forceFullPull = previous.forceFullPull || request.forceFullPull,
                    reset = previous.reset || request.reset,
                    source = when {
                        previous.reset || request.reset -> SyncSource.RESET
                        previous.source == SyncSource.MANUAL -> SyncSource.MANUAL
                        else -> request.source
                    },
                    categories = previous.categories + request.categories,
                )
                return existing.result
            }
            val next = Batch(request, accountGeneration)
            queue.addLast(next)
            val idle = !isRunning
            if (idle) _state.value = if (request.reset) SyncRunState.RESETTING else SyncRunState.SYNCING
            next to idle
        }
        if (start) {
            scope.launch { drain() }.invokeOnCompletion { cause ->
                if (cause != null) synchronized(guard) {
                    while (queue.isNotEmpty()) queue.removeFirst().result.completeExceptionally(cause)
                    _state.value = SyncRunState.IDLE
                }
            }
        }
        return batch.result
    }

    private suspend fun drain() {
        while (true) {
            val batch = synchronized(guard) {
                queue.removeFirstOrNull()?.also {
                    _state.value = if (it.request.reset) SyncRunState.RESETTING else SyncRunState.SYNCING
                } ?: run {
                    _state.value = SyncRunState.IDLE
                    return
                }
            }
            // 清单管理在本轮同步内（持锁）登记的变更通知：锁内摘取本轮批次，锁外派发——成功、失败与取消路径都冲刷
            val posted = mutableListOf<ListChange>()
            try {
                val result = exclusive.withLock {
                    try {
                        // 被跳过的轮次（账户已更换、prepare 返回 null）直接返回空报告，不走 onRunReport / onReport：
                        // 否则空报告会被记成一次成功，覆盖真实的失败状态。
                        if (synchronized(guard) { batch.generation != accountGeneration }) return@withLock SyncReport()
                        var request = batch.request
                        val report = try {
                            request = prepare(request) ?: return@withLock SyncReport()
                            if (request.reset) _state.value = SyncRunState.RESETTING
                            engine.sync(request.copy(forceFullPull = request.forceFullPull || request.reset))
                        } catch (e: Exception) {
                            val issue = syncIssue(SyncPhase.SYNC, e)
                            SyncReport(errors = listOf(issue.message), issues = listOf(issue))
                        }
                        onRunReport(request, report)
                        onReport(report)
                        report
                    } finally {
                        takeListChanges(posted)
                    }
                }
                batch.result.complete(result)
            } catch (e: CancellationException) {
                batch.result.cancel(e)
                throw e
            } catch (e: Exception) {
                val issue = syncIssue(SyncPhase.SYNC, e)
                batch.result.complete(SyncReport(errors = listOf(issue.message), issues = listOf(issue)))
            } finally {
                dispatchListChanges(posted, null)
            }
        }
    }
}
