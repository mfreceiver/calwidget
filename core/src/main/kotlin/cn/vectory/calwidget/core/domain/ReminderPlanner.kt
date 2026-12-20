package cn.vectory.calwidget.core.domain

import cn.vectory.calwidget.core.series.AlarmSpec
import cn.vectory.calwidget.core.series.DateRange
import cn.vectory.calwidget.core.series.DisplayAlarm
import cn.vectory.calwidget.core.series.InstantRange
import cn.vectory.calwidget.core.series.ResolvedOccurrence
import cn.vectory.calwidget.core.series.TimeSpan
import cn.vectory.calwidget.core.series.snapshotList
import cn.vectory.calwidget.core.storage.AgendaRead
import cn.vectory.calwidget.core.storage.ReminderCandidate
import cn.vectory.calwidget.core.storage.ReminderRead
import java.time.DateTimeException
import java.time.Duration
import java.time.Instant
import java.time.ZoneId

data class PlannedAlarm(val id: AlarmId, val occurrence: ResolvedOccurrence, val triggerAt: Instant)

/**
 * 待办提醒候选（纯数据，零 `core.storage.TodoRepository` / `core.ical` 依赖）：
 * [effectiveDueEpochMs] 为 `DTSTART`+`DURATION` / `DUE` 统一后的有效截止毫秒，`null` 即无提醒口径（即便带有 [triggerAt]）。
 */
data class TodoReminderCandidate(
    val todoId: String,
    val calendarId: String,
    val slotKey: String,
    val alarmKey: String,
    val triggerAt: Instant,
    val effectiveDueEpochMs: Long?,
    val status: String,
    val isQuarantined: Boolean = false,
    val isDeleted: Boolean = false,
)

/** 已计划的待办提醒；[firedKey] 为 `tf1.` 投递键，携带 [identity] 与该次预约的原触发时刻。 */
data class PlannedTodoAlarm(
    val identity: AlarmIdentity.TodoAlarm,
    val todoId: String,
    val calendarId: String,
    val triggerAt: Instant,
    val firedKey: String,
)

/**
 * 纯逻辑提醒计划器（docs/DESIGN.md §9）：只针对可见日历、未来 [WINDOW_DAYS] 天内实例；过滤已触发（fired）与已严重超时的项；
 * 输出按触发时刻升序。
 */
object ReminderPlanner {
    const val WINDOW_DAYS = 14L

    /** 触发时刻已过去超过该阈值的提醒视为过期，不再补发（实例已开始的同样跳过）。 */
    val LATE_GRACE: Duration = Duration.ofMinutes(60)

    fun triggerAt(occurrence: ResolvedOccurrence, alarm: DisplayAlarm, zone: ZoneId): Instant? =
        triggerAt(occurrence.span, alarm, zone)

    internal fun triggerAt(span: TimeSpan, alarm: DisplayAlarm, zone: ZoneId): Instant? = try {
        when (val trigger = alarm.trigger) {
            is AlarmSpec.Absolute -> trigger.fireAt.takeIf { it.nano == 0 }
            is AlarmSpec.Relative -> {
                if (trigger.offset.nano != 0) null else when (span) {
                    is DateRange -> span.start.atStartOfDay().plus(trigger.offset).atZone(zone).toInstant()
                    is InstantRange -> if (trigger.offset > Duration.ZERO) null else span.start.plus(trigger.offset)
                }?.takeIf { it.nano == 0 }
            }
        }
    } catch (_: DateTimeException) {
        null
    } catch (_: ArithmeticException) {
        null
    }

    fun plan(now: Instant, zone: ZoneId, read: AgendaRead, windowDays: Long = WINDOW_DAYS): List<PlannedAlarm> {
        val candidates = read.occurrences.items.asSequence().distinctBy { it.id }.flatMap { occurrence ->
            occurrence.effective.alarms.asSequence().mapNotNull { alarm ->
                triggerAt(occurrence, alarm, zone)?.let { ReminderCandidate(occurrence, alarm, it) }
            }
        }
        return planCandidates(now, zone, windowDays, candidates,
            isVisible = { read.calendars[it]?.isVisible == true },
            wasFired = { it in read.firedAtMs || it in read.verifiedLegacyFired },
        )
    }

    fun plan(now: Instant, zone: ZoneId, read: ReminderRead, windowDays: Long = WINDOW_DAYS): List<PlannedAlarm> =
        planCandidates(now, zone, windowDays, read.candidates.items.asSequence().distinctBy {
            AlarmId(it.occurrence.id, it.alarm.index, it.alarm.trigger)
        },
            isVisible = { read.calendars[it]?.isVisible == true },
            wasFired = { it in read.firedAtMs || it in read.verifiedLegacyFired },
        )

    private fun planCandidates(
        now: Instant, zone: ZoneId, windowDays: Long, candidates: Sequence<ReminderCandidate>,
        isVisible: (String) -> Boolean, wasFired: (String) -> Boolean,
    ): List<PlannedAlarm> {
        val windowEnd = now.plus(Duration.ofDays(windowDays))
        val graceStart = now.minus(LATE_GRACE)
        val today = now.atZone(zone).toLocalDate()
        val out = ArrayList<PlannedAlarm>()
        for ((occurrence, alarm, at) in candidates) {
            if (!isVisible(occurrence.id.seriesKey.calendarId)) continue
            if (at >= windowEnd || at < graceStart) continue
            if (alarm.trigger is AlarmSpec.Relative && at < now && when (val span = occurrence.span) {
                    is DateRange -> today >= span.endExcl
                    is InstantRange -> now >= span.endExcl
                }) continue
            val id = AlarmId(occurrence.id, alarm.index, alarm.trigger)
            val fired = FiredKeyCodec.encode(id, at)
            if (!wasFired(fired)) out += PlannedAlarm(id, occurrence, at)
        }
        return snapshotList(out.sortedWith(compareBy({ it.triggerAt }, { AlarmIdCodec.encode(it.id) })))
    }

    /**
     * 待办提醒计划（docs/DESIGN.md §13.2 / §13.3）：只针对可见日历、未来 [windowDays] 天内且未超出 [LATE_GRACE] 的候选。
     * 严格跳过：`effectiveDueEpochMs == null`（即使候选带有 `triggerAt`）、`status` 为 `COMPLETED` / `CANCELLED`（忽略大小写）、
     * 隔离或已删除、日历不可见、`triggerAt` 带纳秒 / 超出窗口 / 早于宽限起点、以及 `tf1.` 投递键已被 [wasFired] 记录的项；
     * 输出按 `(triggerAt, AlarmIdCodec.encodeIdentity(identity))` 确定性排序。
     *
     * [emitSnoozes] 缺省为 `false`：S2 刻意**不**生成待办 snooze（直至 S4 完成 `ReminderDelivery` / `ReminderReceiver` /
     * `ReminderScheduler` 全链投递改造后才放行）。缺省路径绝不因此抛异常，仅不产生 snooze 条目；S2 阶段传入 `true` 直接拒绝。
     */
    fun planTodos(
        now: Instant,
        candidates: Iterable<TodoReminderCandidate>,
        isCalendarVisible: (String) -> Boolean,
        wasFired: (String) -> Boolean,
        windowDays: Long = WINDOW_DAYS,
        emitSnoozes: Boolean = false,
    ): List<PlannedTodoAlarm> {
        require(!emitSnoozes) { "待办 snooze 自 S4 起放行，S2 禁止生成" }
        val windowEnd = now.plus(Duration.ofDays(windowDays))
        val graceStart = now.minus(LATE_GRACE)
        val out = ArrayList<PlannedTodoAlarm>()
        for (candidate in candidates) {
            if (candidate.effectiveDueEpochMs == null) continue
            if (candidate.isQuarantined || candidate.isDeleted) continue
            val status = candidate.status
            if (status.equals("COMPLETED", ignoreCase = true) || status.equals("CANCELLED", ignoreCase = true)) continue
            if (!isCalendarVisible(candidate.calendarId)) continue
            val at = candidate.triggerAt
            if (at.nano != 0 || at >= windowEnd || at < graceStart) continue
            val identity = AlarmIdentity.TodoAlarm(candidate.todoId, candidate.slotKey, candidate.alarmKey)
            val firedKey = FiredKeyCodec.encodeIdentity(identity, at)
            if (wasFired(firedKey)) continue
            out += PlannedTodoAlarm(identity, candidate.todoId, candidate.calendarId, at, firedKey)
        }
        return snapshotList(out.sortedWith(compareBy({ it.triggerAt }, { AlarmIdCodec.encodeIdentity(it.identity) })))
    }
}
