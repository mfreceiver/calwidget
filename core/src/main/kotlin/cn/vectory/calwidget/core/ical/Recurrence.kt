package cn.vectory.calwidget.core.ical

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/**
 * 展开后的一个事件实例（纯数据）。
 *
 * - 定时：[start]/[end] 为绝对时刻（end exclusive），[zone] 为所属时区（供墙上时间显示）。
 * - 全天：[allDayStart]/[allDayEndExcl] 为权威日期，[start]/[end] 为 [zone] 下对应 00:00（仅排序用）。
 * - [masterStart]：重复实例在主 VEVENT 上的「原起始时刻」（RECURRENCE-ID 语义；RDATE 为其自身起始）；非重复为 null。
 */
data class Occurrence(
    val start: Instant,
    val end: Instant,
    val allDay: Boolean,
    val allDayStart: LocalDate?,
    val allDayEndExcl: LocalDate?,
    val zone: ZoneId,
    val masterStart: Instant? = null,
) {
    init {
        require(end.isAfter(start)) { "实例结束必须晚于开始: $this" }
        require(allDay == (allDayStart != null && allDayEndExcl != null)) { "全天实例必须带日期区间: $this" }
    }

    val allDayDayCount: Long get() = if (allDay) allDayStart!!.datesUntil(allDayEndExcl).count() else 0
}

/**
 * 重复规则展开器契约（RFC 5545 RRULE/RDATE/EXDATE/RECURRENCE-ID，docs/DESIGN.md §5.4）。
 * 实现必须纯函数、无 Android 依赖，并对单 UID 展开设置硬上限（最大迭代 100_000 步 + CPU 超时）。
 */
interface RecurrenceExpander {
    /**
     * 展开主组件 [master] 在 [windowStart, windowEnd) 内的实例（按与窗口的交集判定，包含跨窗口边界的实例）。
     *
     * @param exceptions 同 UID 的分离例外（RECURRENCE-ID 组件），用于替换同 [Occurrence.masterStart] 的实例；
     *        例外自身的实例以 `isOverride` 语义直接出现，被其覆盖的原实例不再出现。
     * @param zoneOfTzid TZID → ZoneId 解析回调（由 TimezoneResolver 提供）。
     */
    fun expand(
        master: ParsedVEvent,
        exceptions: List<ParsedVEvent> = emptyList(),
        windowStart: Instant,
        windowEnd: Instant,
        systemZone: ZoneId,
        zoneOfTzid: (String) -> ZoneId? = { null },
    ): List<Occurrence>

    /** 便利：非重复事件的单实例（含 DURATION 推导）。 */
    fun single(event: ParsedVEvent, systemZone: ZoneId, zoneOfTzid: (String) -> ZoneId? = { null }): Occurrence?

    /** 计算重复实例总数（无 COUNT/UNTIL 限制时返回 null），用于「N 次」等设置校验。 */
    fun countInstances(master: ParsedVEvent, systemZone: ZoneId, zoneOfTzid: (String) -> ZoneId? = { null }, cap: Int = 100_000): Int?
}
