package cn.vectory.calwidget.core.series

/** One operation's allowance, shared by all series in a query on the calling thread. */
class BudgetGuard(
    budget: ExpansionBudget,
    private val cpuTimeNanos: () -> Long = ThreadCpuClock.read,
) {
    private var remaining = budget.maxSteps
    private val maxCpuMillis = budget.maxCpuMillis
    private val started = cpuTimeNanos()
    private var stopped: StopReason? = null

    /** Zero steps checkpoints CPU without debiting the step allowance. */
    fun charge(steps: Long): StopReason? {
        if (steps < 0) throw EvaluationStopped(StopReason.INVALID_DATA)
        stopped?.let { return it }
        stopped = when {
            steps > remaining -> StopReason.STEPS
            (cpuTimeNanos() - started) / 1_000_000L >= maxCpuMillis -> StopReason.CPU
            else -> null
        }
        if (stopped == null) remaining -= steps
        return stopped
    }

    internal fun spend(steps: Long = 1) {
        charge(steps)?.let { throw EvaluationStopped(it) }
    }
}

internal class EvaluationStopped(val reason: StopReason) : RuntimeException(null, null, false, false)

internal object ThreadCpuClock {
    // Core runs on both Android and desktop JVMs. Neither platform exposes both APIs.
    val read: () -> Long = androidClock() ?: jvmClock() ?: System::nanoTime

    private fun androidClock(): (() -> Long)? = runCatching {
        val method = Class.forName("android.os.Debug").getMethod("threadCpuTimeNanos")
        val clock = { method.invoke(null) as Long }
        clock.takeIf { it() >= 0 }
    }.getOrNull()

    private fun jvmClock(): (() -> Long)? = runCatching {
        val factory = Class.forName("java.lang.management.ManagementFactory")
        val bean = factory.getMethod("getThreadMXBean").invoke(null)
        val type = Class.forName("java.lang.management.ThreadMXBean")
        val method = type.getMethod("getCurrentThreadCpuTime")
        val clock = { method.invoke(bean) as Long }
        clock.takeIf { it() >= 0 }
    }.getOrNull()
}

internal inline fun <T> evaluate(onStop: (StopReason) -> T, block: () -> T): T = try {
    block()
} catch (stop: EvaluationStopped) {
    onStop(stop.reason)
} catch (_: IllegalArgumentException) {
    onStop(StopReason.INVALID_DATA)
} catch (_: java.time.DateTimeException) {
    onStop(StopReason.INVALID_DATA)
} catch (_: ArithmeticException) {
    onStop(StopReason.INVALID_DATA)
}

internal fun checkedStepProduct(count: Long, stride: Long): Long {
    if (stride <= 0 || count > Long.MAX_VALUE / stride || count < Long.MIN_VALUE / stride) {
        throw EvaluationStopped(StopReason.INVALID_DATA)
    }
    return count * stride
}
