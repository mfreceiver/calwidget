package cn.vectory.calwidget.core.ical

import cn.vectory.calwidget.core.model.Event
import java.time.Duration
import java.time.Instant
import java.time.ZoneId

/**
 * 事件行 → 窗口内实例的投影 glue：按 (calendar_id, uid) 分组，主组件（recurrence_id 为空）用 [RecurrenceExpander] 展开并吸收
 * 同 UID 的分离例外（RECURRENCE-ID 行），无主组件的例外行作为独立实例出现。输出按开始时间排序。
 */
class EventSchedule(
    private val icsEditor: IcsEditor,
    private val expander: RecurrenceExpander,
    private val zoneOfTzid: (String) -> ZoneId? = { null },
) {
    data class Scheduled(val event: Event, val occurrence: Occurrence)

    fun occurrences(events: List<Event>, windowStart: Instant, windowEnd: Instant, zone: ZoneId): List<Scheduled> {
        val out = ArrayList<Scheduled>()
        val byKey = events.filter { it.syncStatus != cn.vectory.calwidget.core.model.SyncStatus.DELETED_LOCAL }
            .groupBy { it.calendarId to it.uid }
        for ((_, group) in byKey) {
            val master = group.firstOrNull { !it.isDetachedException }
            val exceptions = group.filter { it.isDetachedException }
            if (master == null) {
                for (ex in exceptions) {
                    val s = singleOf(ex, zone) ?: continue
                    out += s
                }
                continue
            }
            val parsed = icsEditor.parse(master.icalendarData).mainEvent(master.uid)
            if (parsed == null) {
                singleOf(master, zone)?.let { out += it }
                continue
            }
            val parsedExceptions = exceptions.mapNotNull { icsEditor.parse(it.icalendarData).events.firstOrNull { e -> e.recurrenceId != null } }
            val occurrences = if (parsed.rrule != null || parsed.rdates.isNotEmpty()) {
                expander.expand(parsed, parsedExceptions, windowStart, windowEnd, zone, zoneOfTzid)
            } else {
                listOfNotNull(expander.single(parsed, zone, zoneOfTzid))
            }
            for (occ in occurrences) {
                if (occ.end <= windowStart || occ.start >= windowEnd) continue
                // 例外实例归属到例外行（便于进入只读查看/编辑），其余归属主行
                val owner = if (occ.masterStart != null) exceptions.firstOrNull { ex -> sameInstant(exRecurrenceId(ex, zone), occ.masterStart) } ?: master else master
                out += Scheduled(owner, occ)
            }
        }
        return out.sortedWith(compareBy({ it.occurrence.start }, { it.occurrence.end }))
    }

    private fun exRecurrenceId(ex: Event, zone: ZoneId): Instant? =
        icsEditor.parse(ex.icalendarData).events.firstOrNull { it.recurrenceId != null }?.recurrenceId
            ?.resolve(zone, zone, zoneOfTzid)?.let { r -> (r as? ResolvedDateTime.AtInstant)?.instant }

    private fun sameInstant(a: Instant?, b: Instant?): Boolean = a != null && b != null && Duration.between(a, b).abs() < Duration.ofSeconds(1)

    private fun singleOf(event: Event, zone: ZoneId): Scheduled? {
        val parsed = icsEditor.parse(event.icalendarData).events.firstOrNull() ?: return null
        val occ = expander.single(parsed, zone, zoneOfTzid) ?: return null
        return Scheduled(event, occ)
    }
}
