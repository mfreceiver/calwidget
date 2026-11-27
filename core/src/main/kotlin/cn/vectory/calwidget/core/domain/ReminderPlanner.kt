package cn.vectory.calwidget.core.domain

import cn.vectory.calwidget.core.ical.Occurrence
import cn.vectory.calwidget.core.model.ReminderSpec
import java.time.Duration
import java.time.Instant
import java.time.ZoneId

/** 提醒触发器：相对实例开始（或全天某时刻）的规格，或 ICS 中的绝对触发时刻。 */
sealed interface ReminderTrigger {
    data class Relative(val spec: ReminderSpec) : ReminderTrigger

    /** VALARM TRIGGER 为 DATE-TIME 时。 */
    data class Absolute(val instant: Instant) : ReminderTrigger
}

/** 一个待触发的提醒。 */
data class PlannedReminder(
    /** `"<eventId>|<occurrenceStartIso>|<triggerMin>"`，与 `fired_reminders.reminder_key` 一致。 */
    val key: String,
    val eventId: String,
    val occurrenceStart: Instant,
    val triggerAt: Instant,
    /** 相对实例开始的分钟数（可负）；绝对触发为 null。 */
    val triggerMinutes: Int?,
)

/** 提醒候选：某事件实例 + 其 ICS 中解析出的触发器列表。 */
data class ReminderCandidate(val eventId: String, val occurrence: Occurrence, val triggers: List<ReminderTrigger>)

/**
 * 纯逻辑提醒计划器（docs/DESIGN.md §9）：只针对可见日历、未来 [WINDOW_DAYS] 天内实例；过滤已触发（fired）与已严重超时的项；
 * 输出按触发时刻升序。
 */
object ReminderPlanner {
    const val WINDOW_DAYS = 14L

    /** 触发时刻已过去超过该阈值的提醒视为过期，不再补发（实例已开始的同样跳过）。 */
    val LATE_GRACE: Duration = Duration.ofMinutes(60)

    fun plan(
        now: Instant,
        zone: ZoneId,
        candidates: List<ReminderCandidate>,
        firedKeys: Set<String>,
        windowDays: Long = WINDOW_DAYS,
    ): List<PlannedReminder> {
        val windowEnd = now.plus(Duration.ofDays(windowDays))
        val out = ArrayList<PlannedReminder>()
        for (c in candidates) {
            val occ = c.occurrence
            if (occ.start >= windowEnd) continue
            for (trigger in c.triggers) {
                val resolved = resolve(trigger, occ, zone) ?: continue
                val (triggerAt, minutes) = resolved
                if (triggerAt >= windowEnd) continue
                if (triggerAt < now && (now.isAfter(occ.end) || triggerAt < now.minus(LATE_GRACE))) continue
                val key = key(c.eventId, occ, minutes)
                if (key in firedKeys) continue
                out += PlannedReminder(key, c.eventId, occ.start, triggerAt, minutes)
            }
        }
        return out.sortedWith(compareBy({ it.triggerAt }, { it.key }))
    }

    /** 下一次需要触发/重算链的时刻；列表为空 → null。 */
    fun nextTriggerAt(plan: List<PlannedReminder>): Instant? = plan.firstOrNull()?.triggerAt

    fun key(eventId: String, occ: Occurrence, minutes: Int?): String = "$eventId|${occ.start}|${minutes ?: "abs"}"

    /** 解析触发器为绝对时刻；返回 (triggerAt, 相对分钟数或 null)。 */
    fun resolve(trigger: ReminderTrigger, occ: Occurrence, zone: ZoneId): Pair<Instant, Int?>? = when (trigger) {
        is ReminderTrigger.Absolute -> trigger.instant to null
        is ReminderTrigger.Relative -> when (val spec = trigger.spec) {
            is ReminderSpec.BeforeStart -> {
                val base = if (occ.allDay) occ.allDayStart!!.atStartOfDay(zone).toInstant() else occ.start
                base.minus(Duration.ofMinutes(spec.minutes.toLong())) to spec.minutes
            }
            is ReminderSpec.AllDayAt -> {
                if (!occ.allDay) return null
                val midnight = occ.allDayStart!!.atStartOfDay(zone)
                val at = occ.allDayStart!!.plusDays(spec.dayOffset.toLong()).atTime(spec.time).atZone(zone)
                val minutes = Duration.between(midnight.toInstant(), at.toInstant()).toMinutes().toInt()
                at.toInstant() to minutes
            }
        }
    }
}
