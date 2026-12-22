package cn.vectory.calwidget.core.storage

import cn.vectory.calwidget.core.model.Calendar
import cn.vectory.calwidget.core.model.Event
import cn.vectory.calwidget.core.series.DisplayAlarm
import cn.vectory.calwidget.core.series.ExpansionBudget
import cn.vectory.calwidget.core.series.ExpansionResult
import cn.vectory.calwidget.core.series.OccurrenceId
import cn.vectory.calwidget.core.series.QueryWindow
import cn.vectory.calwidget.core.series.ResolveResult
import cn.vectory.calwidget.core.series.ResolvedOccurrence
import cn.vectory.calwidget.core.series.SeriesKey
import cn.vectory.calwidget.core.series.StopReason
import java.time.Instant
import java.time.ZoneId

/** 同一系列的完整版本预期，包含落选资源，以本地行 ID 为键。 */
typealias ExpectedRows = Map<String, Event>

/** 可见日历、实例和 fired 证据来自同一读快照。 */
data class AgendaRead(
    val calendars: Map<String, Calendar>,
    val occurrences: ExpansionResult<ResolvedOccurrence>,
    val firedAtMs: Map<String, Long> = emptyMap(),
    val verifiedLegacyFired: Set<String> = emptySet(),
)

data class ReminderCandidate(val occurrence: ResolvedOccurrence, val alarm: DisplayAlarm, val triggerAt: Instant)

/** 触发候选及 fired 证据来自同一次可见日历读快照。 */
data class ReminderRead(
    val calendars: Map<String, Calendar>,
    val candidates: ExpansionResult<ReminderCandidate>,
    val firedAtMs: Map<String, Long> = emptyMap(),
    val verifiedLegacyFired: Set<String> = emptySet(),
)

/** verifiedLegacyFired 保存同快照内已证实的旧投递所对应的新版 fired 键。 */
data class DetailRead(
    val calendar: Calendar?,
    val result: ResolveResult,
    val expectedRows: ExpectedRows,
    val masterRrule: String?,
    val firedAtMs: Map<String, Long> = emptyMap(),
    val verifiedLegacyFired: Set<String> = emptySet(),
)

data class LegacyOccurrenceRef(
    val eventId: String,
    val occurrenceStartMs: Long? = null,
    val allDayEpochDay: Long? = null,
    val targetStartMs: Long? = null,
    val targetEpochDay: Long? = null,
)

sealed interface LegacyResolveResult {
    data class Found(val detail: DetailRead) : LegacyResolveResult
    data class SeriesSummary(
        val calendar: Calendar,
        val event: Event,
        val masterRrule: String?,
    ) : LegacyResolveResult
    data object Expired : LegacyResolveResult
    data class Indeterminate(val reason: StopReason) : LegacyResolveResult
}

sealed interface MutationResult {
    data object Applied : MutationResult
    data object AlreadyAbsent : MutationResult
    data object RefreshRequired : MutationResult
    data object ReadOnly : MutationResult

    /** 原槽未能判定。步数或 CPU 预算耗尽时可以重试。 */
    data class Undetermined(val reason: StopReason) : MutationResult
}

/** 同步接口。读取返回不可变快照，删除在写事务内重新验证版本和权限。 */
interface SeriesRepository {
    fun query(window: QueryWindow, zone: ZoneId, budget: ExpansionBudget): AgendaRead
    /** [triggerFrom] 含端点，[triggerTo] 不含端点。按触发时刻选出候选。 */
    /** 仅用于展示，不加载投递历史。 */
    fun queryDisplay(window: QueryWindow, zone: ZoneId, budget: ExpansionBudget): AgendaRead = query(window, zone, budget)
    fun queryReminderCandidates(triggerFrom: Instant, triggerTo: Instant, zone: ZoneId, budget: ExpansionBudget): ReminderRead
    fun lookup(id: OccurrenceId, zone: ZoneId, budget: ExpansionBudget): DetailRead
    fun resolveLegacy(ref: LegacyOccurrenceRef, zone: ZoneId, budget: ExpansionBudget): LegacyResolveResult

    fun deleteSingle(id: OccurrenceId.Single, expected: ExpectedRows, zone: ZoneId, now: Instant): MutationResult
    fun deleteThis(id: OccurrenceId.Recurring, expected: ExpectedRows, zone: ZoneId, now: Instant): MutationResult
    fun deleteSeries(key: SeriesKey, expected: ExpectedRows, zone: ZoneId, now: Instant): MutationResult
}
