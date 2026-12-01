package cn.vectory.calwidget.core.series

enum class StopReason { STEPS, CPU, UNSUPPORTED, INVALID_DATA }

sealed interface Completeness {
    data object Complete : Completeness
    data class Partial(val reasons: Set<StopReason>) : Completeness {
        init { require(reasons.isNotEmpty()) }

        val retryable: Boolean get() = StopReason.STEPS in reasons || StopReason.CPU in reasons
    }
}

data class ExpansionResult<T>(val items: List<T>, val completeness: Completeness) {
    val complete: Boolean get() = completeness == Completeness.Complete
    val reasons: Set<StopReason> get() = (completeness as? Completeness.Partial)?.reasons.orEmpty()
}

sealed interface ResolveResult {
    data class Found(val occurrence: ResolvedOccurrence) : ResolveResult
    data object Absent : ResolveResult
    data class Indeterminate(val reason: StopReason) : ResolveResult
}

data class ExpansionBudget(val maxSteps: Long, val maxCpuMillis: Long) {
    init { require(maxSteps >= 0 && maxCpuMillis >= 0) }
}

sealed interface CountResult {
    data class Exact(val n: Long) : CountResult {
        init { require(n >= 0) }
    }
    data class AtLeast(val n: Long) : CountResult {
        init { require(n >= 0) }
    }
    data object Unbounded : CountResult
    data class Unknown(val reason: StopReason) : CountResult
}

interface SeriesExpander {
    fun expand(series: ResolvedSeries, window: QueryWindow, budget: ExpansionBudget): ExpansionResult<ResolvedOccurrence>
    fun resolve(series: ResolvedSeries, id: OccurrenceId, budget: ExpansionBudget): ResolveResult
    fun count(series: ResolvedSeries, cap: Long, budget: ExpansionBudget): CountResult
}
