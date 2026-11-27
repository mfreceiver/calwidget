package cn.vectory.calwidget.core.ical

import java.time.DateTimeException
import java.time.DayOfWeek
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.YearMonth
import java.time.ZoneId
import java.time.temporal.TemporalAdjusters.nextOrSame
import java.time.temporal.TemporalAdjusters.previousOrSame
import java.util.TreeSet

/**
 * RFC 5545 RRULE / RDATE / EXDATE / RECURRENCE-ID 展开器（docs/DESIGN.md §5.4）。
 *
 * 管线与 python-dateutil / ical4j 一致：FREQ+INTERVAL 定位周期 → 周期内按 BYxxx 展开/限制（RFC 5545 §3.3.10 表格）→ BYSETPOS
 * → DTSTART / UNTIL / COUNT 过滤 → 与窗口求交。
 * - 全天规则在 [LocalDate] 上展开：UNTIL 为 DATE 时按日期比较；DATE-TIME 形态按 dayZone（= systemZone）当日 23:59:59 比较。
 * - 定时规则在事件时区（[ResolvedDateTime.AtInstant.zone]）的墙上时间展开，再经 `atZone` 换算为绝对时刻，
 *   因此 `FREQ=DAILY` 跨夏令时切换时保持墙上时间不变（间隔为 23h/25h）。浮动事件以解析时所用 systemZone 作为事件时区，行为相同。
 * - DTSTART 始终作为第一个实例（即使不匹配规则，RFC 5545 §3.8.5.11 "DTSTART defines the first instance"），仅 EXDATE / 例外可移除；
 *   COUNT 计入 DTSTART 且仅约束 RRULE 生成的实例（RDATE 另计）；UNTIL 含边界。
 * - 同一起始的 RRULE 与 RDATE 实例去重；EXDATE 与 RECURRENCE-ID 按主事件 DTSTART 的值类型语义比较（见 [keyOf]）。
 * - 硬上限：周期数 [maxPeriods]、连续空周期数 [MAX_EMPTY_PERIODS]、CPU 时间 [maxCpuMillis]（超出抛 [IllegalStateException]）。
 * - 宽容处理：全天 DTSTART 配 HOURLY/MINUTELY/SECONDLY（RFC 不允许）按 DAILY 展开；BYHOUR/BYMINUTE/BYSECOND 忽略；
 *   全天事件与 DATE-TIME 型 DTEND（或反之）类型不匹配时分别回落为 1 天 / 1 秒；定时事件无 DTEND/DURATION 时时长 1 秒（RFC 零时长，为保证 `end > start`）。
 */
class DefaultRecurrenceExpander(
    private val maxPeriods: Int = 100_000,
    private val maxCpuMillis: Long = 2_000,
) : RecurrenceExpander {

    private data class Limits(val maxPeriods: Int, val maxEmptyPeriods: Int, val maxCpuMillis: Long, val maxResults: Int?)

    private class Expansion(val occurrences: List<Occurrence>, val truncated: Boolean)

    /** 主组件（或例外组件）自身的时间上下文：全天用 [dayCount]，定时用精确 [duration]。 */
    private class Ctx(val allDay: Boolean, val zone: ZoneId, val startLocal: LocalDateTime, val dayCount: Long, val duration: Duration) {
        /** 名义时长（快进时的保守余量基准）。 */
        val nominal: Duration get() = if (allDay) Duration.ofDays(dayCount) else duration
    }

    /** 实例起始的比较键：与主事件 DTSTART 同值类型语义。 */
    private sealed interface StartKey {
        data class OnDate(val date: LocalDate) : StartKey

        /** [wall] 非空表示浮动值：除绝对时刻（按 systemZone 解释）外，还按事件时区墙上时间比较。 */
        data class AtInstant(val instant: Instant, val wall: LocalDateTime?) : StartKey
    }

    override fun expand(
        master: ParsedVEvent,
        exceptions: List<ParsedVEvent>,
        windowStart: Instant,
        windowEnd: Instant,
        systemZone: ZoneId,
        zoneOfTzid: (String) -> ZoneId?,
    ): List<Occurrence> {
        if (!windowEnd.isAfter(windowStart)) return emptyList()
        val r = expandInternal(master, exceptions, windowStart, windowEnd, systemZone, zoneOfTzid, Limits(maxPeriods, MAX_EMPTY_PERIODS, maxCpuMillis, null))
        return r.occurrences.sortedWith(OCC_ORDER)
    }

    override fun single(event: ParsedVEvent, systemZone: ZoneId, zoneOfTzid: (String) -> ZoneId?): Occurrence? {
        if (event.rrule != null || event.rdates.isNotEmpty()) return null
        val ctx = buildCtx(event, systemZone, zoneOfTzid)
        return toOccurrence(ctx, ctx.startLocal, null)
    }

    override fun countInstances(master: ParsedVEvent, systemZone: ZoneId, zoneOfTzid: (String) -> ZoneId?, cap: Int): Int? {
        val rule = master.rrule?.let { Rrule.parse(it) } ?: return null
        if (!rule.isBounded) return null
        return try {
            val r = expandInternal(master, emptyList(), null, null, systemZone, zoneOfTzid, Limits(maxPeriods, MAX_EMPTY_PERIODS, maxCpuMillis, cap + 1 + master.exdates.size))
            if (r.truncated || r.occurrences.size > cap) null else r.occurrences.size
        } catch (e: IllegalStateException) {
            null
        }
    }

    // ------------------------------------------------------------------ 核心

    private fun expandInternal(
        master: ParsedVEvent,
        exceptions: List<ParsedVEvent>,
        windowStart: Instant?,
        windowEnd: Instant?,
        systemZone: ZoneId,
        zoneOfTzid: (String) -> ZoneId?,
        limits: Limits,
    ): Expansion {
        val ctx = buildCtx(master, systemZone, zoneOfTzid)
        val out = ArrayList<Occurrence>()
        var truncated = false
        val rule = master.rrule?.let { text -> Rrule.parse(text) }?.let { if (ctx.allDay && it.freq.isSubDaily) it.copy(freq = RruleFreq.DAILY) else it }
        if (rule == null && master.rdates.isEmpty()) {
            val occ = toOccurrence(ctx, ctx.startLocal, null)
            if (inWindow(occ, windowStart, windowEnd)) out += occ
        } else {
            // 规则实例起始集合（RRULE ∪ DTSTART），用于 RDATE 去重
            val ruleStarts = HashSet<LocalDateTime>()
            if (rule != null) {
                val res = expandRule(ctx, rule, windowStart, windowEnd, limits, ruleStarts)
                out += res.occurrences
                truncated = res.truncated
            } else {
                ruleStarts += ctx.startLocal
                val occ = toOccurrence(ctx, ctx.startLocal, ctx.startLocal.atZone(ctx.zone).toInstant())
                if (inWindow(occ, windowStart, windowEnd)) out += occ
            }
            for (rdate in master.rdates) {
                val s = rdateStart(ctx, rdate, systemZone, zoneOfTzid) ?: continue
                if (!ruleStarts.add(s)) continue
                val occ = toOccurrence(ctx, s, s.atZone(ctx.zone).toInstant())
                if (inWindow(occ, windowStart, windowEnd)) {
                    if (limits.maxResults != null && out.size >= limits.maxResults) { truncated = true; break }
                    out += occ
                }
            }
            if (master.exdates.isNotEmpty()) {
                val keys = master.exdates.mapNotNull { keyOf(ctx, it, systemZone, zoneOfTzid) }
                out.removeAll { occ -> keys.any { matches(ctx, occ, it) } }
            }
        }
        applyExceptions(out, ctx, exceptions, windowStart, windowEnd, systemZone, zoneOfTzid)
        return Expansion(out, truncated)
    }

    /** 按 FREQ+INTERVAL 逐周期展开 RRULE；无 COUNT 时可快进到窗口附近（所有被跳过周期内不可能有实例与窗口相交）。 */
    private fun expandRule(
        ctx: Ctx,
        rule: Rrule,
        windowStart: Instant?,
        windowEnd: Instant?,
        limits: Limits,
        ruleStarts: MutableSet<LocalDateTime>,
    ): Expansion {
        val out = ArrayList<Occurrence>()
        var truncated = false
        var done = false
        val startNanos = System.nanoTime()
        val budgetNanos = limits.maxCpuMillis * 1_000_000
        val anchor = periodAnchor(rule, ctx.startLocal)
        val kStart = if (rule.count != null || windowStart == null) 0L else firstPeriodIndex(rule, anchor, windowStart, ctx)
        val early = earlyMargin(rule)
        var k = kStart
        var periods = 0L
        var emptyStreak = 0
        var emitted = 0
        var dtstartEmitted = false

        fun emit(c: LocalDateTime) {
            ruleStarts += c
            emitted++
            val occ = toOccurrence(ctx, c, c.atZone(ctx.zone).toInstant())
            if (inWindow(occ, windowStart, windowEnd)) {
                if (limits.maxResults != null && out.size >= limits.maxResults) { truncated = true; done = true } else out += occ
            }
        }

        /** DTSTART 不由规则生成时强制补为首实例（受 UNTIL 约束，计入 COUNT）。 */
        fun forceDtstart() {
            dtstartEmitted = true
            if (passesUntil(ctx, rule, ctx.startLocal)) {
                emit(ctx.startLocal)
                if (rule.count != null && emitted >= rule.count) done = true
            }
        }

        while (!done) {
            if (++periods > limits.maxPeriods) { truncated = true; break }
            if ((periods and 0xFFL) == 0L && System.nanoTime() - startNanos > budgetNanos) throw IllegalStateException(TIMEOUT_MESSAGE)
            val periodStart = periodAt(rule, anchor, k)
            // 周期内所有候选 ≥ 周期起点（仅 YEARLY+BYWEEKNO 的第 1 周可提前至上一年 12 月），故周期起点越过窗口终点即可停止
            if (windowEnd != null && periodStart.atZone(ctx.zone).toInstant().minus(early) >= windowEnd) break
            val cands = candidates(ctx, rule, periodStart)
            if (cands.isEmpty()) {
                if (++emptyStreak > limits.maxEmptyPeriods) { truncated = true; break }
            } else {
                emptyStreak = 0
            }
            if (k == 0L && !dtstartEmitted && cands.none { it == ctx.startLocal }) forceDtstart()
            for (c in cands) {
                if (!passesUntil(ctx, rule, c)) { done = true; break }
                if (c < ctx.startLocal) continue
                if (c == ctx.startLocal) {
                    // 已作为首实例强制生成过（如 BYWEEKNO=1 跨年时规则本身再次生成 DTSTART）则不重复
                    if (dtstartEmitted) continue
                    dtstartEmitted = true
                }
                emit(c)
                if (rule.count != null && emitted >= rule.count) { done = true; break }
            }
            k++
        }
        return Expansion(out, truncated)
    }

    // ------------------------------------------------------------------ 周期与候选

    /** 周期 0 的起点（截断到 FREQ 单位；WEEKLY 为 DTSTART 所在周的 WKST 日；MONTHLY/YEARLY 固定取 1 日，保证 plusMonths/plusYears 稳定）。 */
    private fun periodAnchor(rule: Rrule, start: LocalDateTime): LocalDateTime = when (rule.freq) {
        RruleFreq.SECONDLY, RruleFreq.MINUTELY, RruleFreq.HOURLY -> start.truncatedTo(rule.freq.unit)
        RruleFreq.DAILY -> start.toLocalDate().atStartOfDay()
        RruleFreq.WEEKLY -> start.toLocalDate().with(previousOrSame(rule.wkst)).atStartOfDay()
        RruleFreq.MONTHLY -> start.toLocalDate().withDayOfMonth(1).atStartOfDay()
        RruleFreq.YEARLY -> LocalDate.of(start.year, 1, 1).atStartOfDay()
    }

    private fun periodAt(rule: Rrule, anchor: LocalDateTime, k: Long): LocalDateTime = anchor.plus(k * rule.interval, rule.freq.unit)

    /** YEARLY+BYWEEKNO 的候选可早于周期起点（上一年 12 月的最后几天属于本年第 1 周）。 */
    private fun earlyMargin(rule: Rrule): Duration =
        if (rule.freq == RruleFreq.YEARLY && rule.byWeekNo.isNotEmpty()) Duration.ofDays(3) else Duration.ZERO

    /** 快进余量：覆盖 DST 造成的本地/绝对换算偏差与全天实例的 ±1h 日长差异。 */
    private fun skipMargin(rule: Rrule): Duration =
        (if (rule.freq.isSubDaily) Duration.ofHours(1) else Duration.ofDays(1)).plus(earlyMargin(rule))

    /** 第一个可能含窗口内实例的周期序号：更早的周期满足 周期终点 + 名义时长 + 余量 ≤ windowStart，必然与窗口无交集。 */
    private fun firstPeriodIndex(rule: Rrule, anchor: LocalDateTime, windowStart: Instant, ctx: Ctx): Long {
        val target = runCatching { windowStart.minus(ctx.nominal).minus(skipMargin(rule)).atZone(ctx.zone).toLocalDateTime() }.getOrNull() ?: return 0L
        if (target <= anchor) return 0L
        var k = Math.floorDiv(rule.freq.unit.between(anchor, target), rule.interval.toLong())
        if (k <= 0) return 0L
        var guard = 0
        while (periodAt(rule, anchor, k + 1) <= target && guard++ < 4) k++
        return k
    }

    /** 周期内全部候选（已排序、已应用 BYSETPOS）。 */
    private fun candidates(ctx: Ctx, rule: Rrule, periodStart: LocalDateTime): List<LocalDateTime> {
        val time = ctx.startLocal.toLocalTime()
        val list: List<LocalDateTime> = when (rule.freq) {
            RruleFreq.SECONDLY, RruleFreq.MINUTELY, RruleFreq.HOURLY -> {
                val c = periodStart.plus(subDailyOffset(rule.freq, ctx.startLocal))
                if (limitDay(rule, c.toLocalDate(), subDaily = true)) listOf(c) else emptyList()
            }
            RruleFreq.DAILY -> {
                val d = periodStart.toLocalDate()
                if (limitDay(rule, d, subDaily = false)) listOf(d.atTime(time)) else emptyList()
            }
            RruleFreq.WEEKLY -> {
                val weekStart = periodStart.toLocalDate()
                val days = (if (rule.byDay.isEmpty()) listOf(ctx.startLocal.dayOfWeek) else rule.byDay.map { it.day }).distinct()
                days.map { weekStart.with(nextOrSame(it)) }
                    .filter { rule.byMonth.isEmpty() || it.monthValue in rule.byMonth }
                    .map { it.atTime(time) }
                    .sorted()
            }
            RruleFreq.MONTHLY -> {
                val ym = YearMonth.from(periodStart)
                if (rule.byMonth.isNotEmpty() && ym.monthValue !in rule.byMonth) emptyList()
                else monthDays(ctx, rule, ym).map { it.atTime(time) }
            }
            RruleFreq.YEARLY -> yearDays(ctx, rule, periodStart.year).map { it.atTime(time) }
        }
        return applySetPos(list, rule.bySetPos)
    }

    /** 子日频率的固定时刻偏移（HOURLY 取 DTSTART 的分:秒，MINUTELY 取秒，SECONDLY 无）。 */
    private fun subDailyOffset(freq: RruleFreq, start: LocalDateTime): Duration = when (freq) {
        RruleFreq.HOURLY -> Duration.ofSeconds(start.second + 60L * start.minute)
        RruleFreq.MINUTELY -> Duration.ofSeconds(start.second.toLong())
        else -> Duration.ZERO
    }

    /** 子日频率 / DAILY 下对某日的限制项：BYMONTH、BYMONTHDAY、BYDAY（仅周几）、BYYEARDAY（仅子日频率）。 */
    private fun limitDay(rule: Rrule, date: LocalDate, subDaily: Boolean): Boolean {
        if (rule.byMonth.isNotEmpty() && date.monthValue !in rule.byMonth) return false
        if (rule.byMonthDay.isNotEmpty() && rule.byMonthDay.none { it == date.dayOfMonth || it == date.dayOfMonth - date.lengthOfMonth() - 1 }) return false
        if (rule.byDay.isNotEmpty() && rule.byDay.none { it.day == date.dayOfWeek }) return false
        if (subDaily && rule.byYearDay.isNotEmpty() && rule.byYearDay.none { it == date.dayOfYear || it == date.dayOfYear - date.lengthOfYear() - 1 }) return false
        return true
    }

    private fun monthDays(ctx: Ctx, rule: Rrule, ym: YearMonth): List<LocalDate> {
        val len = ym.lengthOfMonth()
        val out = TreeSet<LocalDate>()
        when {
            rule.byMonthDay.isNotEmpty() -> for (v in rule.byMonthDay) {
                val dom = if (v < 0) len + 1 + v else v
                if (dom in 1..len) {
                    val d = ym.atDay(dom)
                    if (rule.byDay.isEmpty() || rule.byDay.any { it.day == d.dayOfWeek }) out += d
                }
            }
            rule.byDay.isNotEmpty() -> for (e in rule.byDay) {
                if (e.ordinal == 0) out += weekdaysIn(ym, e.day) else nthWeekdayOfMonth(ym, e.ordinal, e.day)?.let { out += it }
            }
            else -> {
                val dom = ctx.startLocal.dayOfMonth
                if (dom <= len) out += ym.atDay(dom)
            }
        }
        return out.toList()
    }

    private fun yearDays(ctx: Ctx, rule: Rrule, year: Int): List<LocalDate> {
        val jan1 = LocalDate.of(year, 1, 1)
        val yearLen = jan1.lengthOfYear()
        fun monthOk(d: LocalDate) = rule.byMonth.isEmpty() || d.monthValue in rule.byMonth
        fun monthDayOk(d: LocalDate) = rule.byMonthDay.isEmpty() || rule.byMonthDay.any { it == d.dayOfMonth || it == d.dayOfMonth - d.lengthOfMonth() - 1 }
        fun yearDayOk(d: LocalDate) = rule.byYearDay.isEmpty() || rule.byYearDay.any { it == d.dayOfYear || it == d.dayOfYear - yearLen - 1 }
        fun dayOk(d: LocalDate) = rule.byDay.isEmpty() || rule.byDay.any { it.day == d.dayOfWeek }
        val out = TreeSet<LocalDate>()
        when {
            rule.byWeekNo.isNotEmpty() -> {
                val w1 = week1Start(year, rule.wkst)
                val num = weeksInYear(year, rule.wkst)
                for (n0 in rule.byWeekNo) {
                    val n = if (n0 < 0) num + 1 + n0 else n0
                    if (n in 1..num) {
                        val ws = w1.plusWeeks((n - 1).toLong())
                        for (i in 0..6) {
                            val d = ws.plusDays(i.toLong())
                            if (monthOk(d) && monthDayOk(d) && yearDayOk(d) && dayOk(d)) out += d
                        }
                    }
                }
            }
            rule.byYearDay.isNotEmpty() -> for (v in rule.byYearDay) {
                val doy = if (v < 0) yearLen + 1 + v else v
                if (doy in 1..yearLen) {
                    val d = jan1.plusDays((doy - 1).toLong())
                    if (monthOk(d) && monthDayOk(d) && dayOk(d)) out += d
                }
            }
            rule.byMonthDay.isNotEmpty() -> for (m in rule.byMonth.ifEmpty { 1..12 }) {
                val ym = YearMonth.of(year, m)
                for (v in rule.byMonthDay) {
                    val dom = if (v < 0) ym.lengthOfMonth() + 1 + v else v
                    if (dom in 1..ym.lengthOfMonth()) {
                        val d = ym.atDay(dom)
                        if (dayOk(d)) out += d
                    }
                }
            }
            rule.byDay.isNotEmpty() -> {
                // 有 BYMONTH：序数相对月份；否则相对全年
                if (rule.byMonth.isNotEmpty()) {
                    for (m in rule.byMonth) {
                        val ym = YearMonth.of(year, m)
                        for (e in rule.byDay) {
                            if (e.ordinal == 0) out += weekdaysIn(ym, e.day) else nthWeekdayOfMonth(ym, e.ordinal, e.day)?.let { out += it }
                        }
                    }
                } else {
                    for (e in rule.byDay) {
                        if (e.ordinal == 0) {
                            var d = jan1.with(nextOrSame(e.day))
                            while (d.year == year) { out += d; d = d.plusWeeks(1) }
                        } else {
                            nthWeekdayOfYear(year, e.ordinal, e.day)?.let { out += it }
                        }
                    }
                }
            }
            else -> {
                val dom = ctx.startLocal.dayOfMonth
                for (m in rule.byMonth.ifEmpty { listOf(ctx.startLocal.monthValue) }) {
                    val ym = YearMonth.of(year, m)
                    if (dom <= ym.lengthOfMonth()) out += ym.atDay(dom)
                }
            }
        }
        return out.toList()
    }

    private fun applySetPos(list: List<LocalDateTime>, bySetPos: List<Int>): List<LocalDateTime> {
        if (bySetPos.isEmpty() || list.isEmpty()) return list
        val picked = TreeSet<LocalDateTime>()
        for (p in bySetPos) {
            val idx = if (p < 0) list.size + p else p - 1
            if (idx in list.indices) picked += list[idx]
        }
        return picked.toList()
    }

    private fun weekdaysIn(ym: YearMonth, dow: DayOfWeek): Sequence<LocalDate> =
        generateSequence(ym.atDay(1).with(nextOrSame(dow))) { it.plusWeeks(1) }.takeWhile { it.monthValue == ym.monthValue }

    /** 第 n 个（n<0 为倒数第 |n| 个）周几；越界返回 null。 */
    private fun nthWeekdayOfMonth(ym: YearMonth, n: Int, dow: DayOfWeek): LocalDate? {
        val len = ym.lengthOfMonth()
        val d = if (n > 0) ym.atDay(1).with(nextOrSame(dow)).plusWeeks((n - 1).toLong())
        else ym.atDay(len).with(previousOrSame(dow)).minusWeeks((-n - 1).toLong())
        return d.takeIf { it.monthValue == ym.monthValue }
    }

    private fun nthWeekdayOfYear(year: Int, n: Int, dow: DayOfWeek): LocalDate? {
        val jan1 = LocalDate.of(year, 1, 1)
        val d = if (n > 0) jan1.with(nextOrSame(dow)).plusWeeks((n - 1).toLong())
        else jan1.with(previousOrSame(dow)).plusYears(1).minusDays(1).with(previousOrSame(dow)).minusWeeks((-n - 1).toLong())
        return d.takeIf { it.year == year }
    }

    /** ISO 8601 风格周编号但以 WKST 为周起点：第 1 周是含当年 1 月 4 日的一周（即至少含当年 4 天的第一周）。 */
    private fun week1Start(year: Int, wkst: DayOfWeek): LocalDate = LocalDate.of(year, 1, 4).with(previousOrSame(wkst))

    private fun weeksInYear(year: Int, wkst: DayOfWeek): Int =
        java.time.temporal.ChronoUnit.WEEKS.between(week1Start(year, wkst), week1Start(year + 1, wkst)).toInt()

    // ------------------------------------------------------------------ UNTIL / 窗口 / 实例构造

    /** UNTIL 含边界：DATE 形态按民用日期（全天与定时规则均含当日全部时刻）；DATE-TIME 形态全天规则按 dayZone 当日 23:59:59 比较，定时规则按绝对时刻比较。 */
    private fun passesUntil(ctx: Ctx, rule: Rrule, c: LocalDateTime): Boolean = when (val u = rule.until) {
        null -> true
        is RruleUntil.OnDate -> c.toLocalDate() <= u.date
        is RruleUntil.AtTime -> {
            val until = u.toInstant(ctx.zone)
            if (ctx.allDay) c.toLocalDate().atTime(23, 59, 59).atZone(ctx.zone).toInstant() <= until
            else c.atZone(ctx.zone).toInstant() <= until
        }
    }

    private fun inWindow(occ: Occurrence, windowStart: Instant?, windowEnd: Instant?): Boolean =
        (windowStart == null || occ.end.isAfter(windowStart)) && (windowEnd == null || occ.start.isBefore(windowEnd))

    private fun toOccurrence(ctx: Ctx, start: LocalDateTime, masterStart: Instant?): Occurrence {
        if (ctx.allDay) {
            val d = start.toLocalDate()
            val endD = d.plusDays(ctx.dayCount)
            return Occurrence(d.atStartOfDay(ctx.zone).toInstant(), endD.atStartOfDay(ctx.zone).toInstant(), true, d, endD, ctx.zone, masterStart)
        }
        val s = start.atZone(ctx.zone).toInstant()
        return Occurrence(s, s.plus(ctx.duration), false, null, null, ctx.zone, masterStart)
    }

    /** 解析组件自身时间：全天 → 日期跨度；定时 → 精确时长（DTEND 优先于 DURATION；非法/缺失时回落默认值）。 */
    private fun buildCtx(event: ParsedVEvent, systemZone: ZoneId, zoneOfTzid: (String) -> ZoneId?): Ctx =
        when (val ds = normalize(event.dtStart).resolve(systemZone, systemZone, zoneOfTzid)) {
            is ResolvedDateTime.DateOnly -> {
                var days = 1L
                val end = event.dtEnd
                if (end != null && end.isDateOnly) {
                    val n = ds.date.datesUntil(end.localDate).count()
                    if (n >= 1) days = n
                } else if (end == null) {
                    val d = event.duration?.let { parseDuration(it) }
                    if (d != null && !d.isZero && !d.isNegative) days = (d.toSeconds() + 86_399) / 86_400
                }
                Ctx(true, ds.dayZone, ds.date.atStartOfDay(), days, Duration.ofDays(days))
            }
            is ResolvedDateTime.AtInstant -> {
                var dur: Duration? = null
                val end = event.dtEnd
                if (end != null && !end.isDateOnly) {
                    val e = normalize(end).resolve(systemZone, systemZone, zoneOfTzid)
                    if (e is ResolvedDateTime.AtInstant) dur = Duration.between(ds.instant, e.instant)
                } else if (end == null) {
                    dur = event.duration?.let { parseDuration(it) }
                }
                if (dur == null || dur.isZero || dur.isNegative) dur = Duration.ofSeconds(1)
                Ctx(false, ds.zone, ds.instant.atZone(ds.zone).toLocalDateTime(), 0, dur)
            }
        }

    /** RDATE（PERIOD 形态仅取起始）在主事件时间语义下的本地起始。类型不匹配时宽容处理：DATE 用于定时事件取 DTSTART 时刻，DATE-TIME 用于全天事件取事件时区下的日期。 */
    private fun rdateStart(ctx: Ctx, value: IcsDateTime, systemZone: ZoneId, zoneOfTzid: (String) -> ZoneId?): LocalDateTime? {
        val v = normalize(value)
        return runCatching {
            if (v.isDateOnly) return@runCatching if (ctx.allDay) v.localDate.atStartOfDay() else v.localDate.atTime(ctx.startLocal.toLocalTime())
            val r = v.resolve(systemZone, systemZone, zoneOfTzid) as? ResolvedDateTime.AtInstant ?: return@runCatching null
            if (ctx.allDay) r.instant.atZone(ctx.zone).toLocalDate().atStartOfDay() else r.instant.atZone(ctx.zone).toLocalDateTime()
        }.getOrNull()
    }

    /** EXDATE / RECURRENCE-ID 值 → 比较键（遵循主事件 DTSTART 的值类型语义；无法解析的值返回 null 即忽略）。 */
    private fun keyOf(ctx: Ctx, value: IcsDateTime, systemZone: ZoneId, zoneOfTzid: (String) -> ZoneId?): StartKey? {
        val v = normalize(value)
        return runCatching {
            if (v.isDateOnly) return@runCatching StartKey.OnDate(v.localDate)
            val r = v.resolve(systemZone, systemZone, zoneOfTzid) as? ResolvedDateTime.AtInstant ?: return@runCatching null
            if (ctx.allDay) StartKey.OnDate(r.instant.atZone(r.zone).toLocalDate())
            else StartKey.AtInstant(r.instant, if (v.tzid == null && !v.isUtc) r.instant.atZone(r.zone).toLocalDateTime() else null)
        }.getOrNull()
    }

    private fun matches(ctx: Ctx, occ: Occurrence, key: StartKey): Boolean = when (key) {
        is StartKey.OnDate -> if (ctx.allDay) occ.allDayStart == key.date else !occ.allDay && occ.start.atZone(ctx.zone).toLocalDate() == key.date
        is StartKey.AtInstant -> !ctx.allDay && !occ.allDay &&
            (occ.start == key.instant || (key.wall != null && occ.start.atZone(ctx.zone).toLocalDateTime() == key.wall))
    }

    /** 分离例外替换主实例：同键的主实例移除，例外以自身 DTSTART/DTEND/DURATION 成为实例，[Occurrence.masterStart] 指向被替换的原起始。 */
    private fun applyExceptions(
        out: MutableList<Occurrence>,
        masterCtx: Ctx,
        exceptions: List<ParsedVEvent>,
        windowStart: Instant?,
        windowEnd: Instant?,
        systemZone: ZoneId,
        zoneOfTzid: (String) -> ZoneId?,
    ) {
        if (exceptions.isEmpty()) return
        val byKey = LinkedHashMap<StartKey, ParsedVEvent>()
        for (ex in exceptions.sortedBy { it.sequence ?: 0 }) {
            val rid = ex.recurrenceId ?: continue
            val key = keyOf(masterCtx, rid, systemZone, zoneOfTzid) ?: continue
            byKey[key] = ex
        }
        for ((key, ex) in byKey) {
            val replaced = out.filter { matches(masterCtx, it, key) }
            out.removeAll(replaced)
            val exCtx = buildCtx(ex, systemZone, zoneOfTzid)
            val masterStart = replaced.firstOrNull()?.masterStart ?: when (key) {
                is StartKey.OnDate -> key.date.atStartOfDay(masterCtx.zone).toInstant()
                is StartKey.AtInstant -> key.instant
            }
            val occ = toOccurrence(exCtx, exCtx.startLocal, masterStart)
            if (inWindow(occ, windowStart, windowEnd)) out += occ
        }
    }

    /** 规整 [IcsDateTime]：PERIOD 形态（`start/end`）仅保留起始；原文以 `Z` 结尾却未标记 UTC 时纠正为 UTC。 */
    private fun normalize(v: IcsDateTime): IcsDateTime {
        if (v.isDateOnly) return v
        var r = v
        if ('/' in r.raw) r = r.copy(raw = r.raw.substringBefore('/'))
        if (!r.isUtc && r.raw.endsWith("Z", ignoreCase = true)) r = r.copy(isUtc = true)
        return r
    }

    /** RFC 5545 `dur-daytime`：`P[nW]` / `P[nD][T[nH][nM][nS]]`（允许符号）；不支持年/月形态，返回 null。 */
    private fun parseDuration(text: String): Duration? {
        val m = DURATION_PATTERN.matchEntire(text.trim()) ?: return null
        var total = 0L
        for ((group, unitSeconds) in listOf(2 to 604_800L, 3 to 86_400L, 4 to 3_600L, 5 to 60L, 6 to 1L)) {
            val g = m.groupValues[group]
            if (g.isEmpty()) continue
            val n = g.toLongOrNull() ?: return null
            total = Math.addExact(total, n * unitSeconds)
        }
        return if (m.groupValues[1] == "-") Duration.ofSeconds(-total) else Duration.ofSeconds(total)
    }

    companion object {
        const val TIMEOUT_MESSAGE = "重复规则展开超时"

        /** 连续无实例周期数上限（防御永不匹配的规则，如 `FREQ=YEARLY;BYMONTH=2;BYMONTHDAY=30`）。 */
        const val MAX_EMPTY_PERIODS = 10_000

        private val OCC_ORDER = compareBy<Occurrence> { it.start }.thenBy { it.end }.thenBy { it.allDay }

        private val DURATION_PATTERN = Regex("^([+-])?P(?:(\\d+)W)?(?:(\\d+)D)?(?:T(?:(\\d+)H)?(?:(\\d+)M)?(?:(\\d+)S)?)?$", RegexOption.IGNORE_CASE)
    }
}
