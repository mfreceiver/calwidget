package cn.vectory.calwidget.core.sync

import java.time.Duration
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex

/** 账户凭据（仅内存传递，禁止落日志）。 */
data class CalDavCredentials(
    val serverUrl: String,
    val username: String,
    val password: String,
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
) {
    val duration: Duration get() = Duration.ofMillis((finishedAtMs - startedAtMs).coerceAtLeast(0))
    val hasConflicts: Boolean get() = pushConflicts + pulledConflicts > 0

    /** 存在处于退避重试中的条目或整体性错误（网络不可达等），下一轮应继续尝试。 */
    val hasRetryableFailures: Boolean get() = pushRetrying > 0 || errors.isNotEmpty()

    /** 需要用户关注（冲突/永久错误/重试中）。 */
    val hasProblems: Boolean get() = hasConflicts || pushErrors > 0 || hasRetryableFailures
}

/** 单轮同步引擎：阶段 A 刷新/发现日历 → 阶段 B 推送 outbox → 阶段 C 逐日历拉取。 */
interface SyncEngine {
    /**
     * 执行一轮同步。[forceFullPull] 为 true 时忽略 ctag 短路并清空 sync-token 做全量对账（用户触发「全量重同步」）。
     * 单个日历/事件的错误不得中断其它日历；网络不可达等全局失败以 [errors] 返回，不抛异常。
     */
    suspend fun sync(credentials: CalDavCredentials, forceFullPull: Boolean = false): SyncReport
}

/**
 * 同步协调器：协程 [Mutex] + [pendingResync] 合并标志。任何来源触发同步时若已有运行中的同步，
 * 仅置 `pendingResync = true`，当前轮结束后立即续跑一轮，绝不丢失触发；绝不并发运行两轮。
 */
class SyncCoordinator(
    private val engine: SyncEngine,
    private val scope: CoroutineScope,
    private val onReport: (SyncReport) -> Unit = {},
) {
    val pendingResync = AtomicBoolean(false)
    private val pendingForceFull = AtomicBoolean(false)
    private val mutex = Mutex()

    /** 是否有同步正在运行。 */
    val isRunning: Boolean get() = mutex.isLocked

    /**
     * 执行一次同步并等待其结束（供 WorkManager / 前台「立即同步」使用）。若已有同步在运行则等待其结束后续跑一轮；
     * 等待期间到达的 [requestSync] 触发同样被合并。绝不并发运行两轮。
     */
    suspend fun syncNow(credentials: CalDavCredentials, forceFullPull: Boolean = false): SyncReport {
        pendingForceFull.set(pendingForceFull.get() || forceFullPull)
        mutex.lock()
        try {
            var last: SyncReport? = null
            do {
                val full = pendingForceFull.getAndSet(false)
                pendingResync.set(false)
                val report = runCatching { engine.sync(credentials, forceFullPull = full) }
                    .getOrElse { e -> SyncReport(errors = listOf("同步失败: ${e.message ?: e.javaClass.simpleName}")) }
                onReport(report)
                last = report
            } while (pendingResync.getAndSet(false))
            return checkNotNull(last)
        } finally {
            mutex.unlock()
        }
    }

    /** 触发一次同步（非阻塞）。[forceFullPull] 会被合并到续跑的一轮。 */
    fun requestSync(credentials: CalDavCredentials, forceFullPull: Boolean = false) {
        pendingForceFull.set(pendingForceFull.get() || forceFullPull)
        if (!mutex.tryLock()) {
            pendingResync.set(true)
            return
        }
        scope.launch {
            try {
                do {
                    val full = pendingForceFull.getAndSet(false)
                    pendingResync.set(false)
                    val report = runCatching { engine.sync(credentials, forceFullPull = full) }
                        .getOrElse { e ->
                            SyncReport(errors = listOf("同步失败: ${e.message ?: e.javaClass.simpleName}"))
                        }
                    onReport(report)
                } while (pendingResync.getAndSet(false))
            } finally {
                mutex.unlock()
            }
        }
    }
}
