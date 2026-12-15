package cn.vectory.calwidget.core.series

import cn.vectory.calwidget.core.ical.DefaultTimezoneResolver
import cn.vectory.calwidget.core.ical.IcsDateTime
import cn.vectory.calwidget.core.ical.IcsDuration
import cn.vectory.calwidget.core.ical.ParsedVEvent
import cn.vectory.calwidget.core.ical.Rrule
import cn.vectory.calwidget.core.model.Event
import java.time.DateTimeException
import java.time.Duration
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit
import java.time.zone.ZoneRules

data class ComponentRef(val event: Event, val index: Int) {
    init { require(index >= 0) }
}

sealed interface AlarmSpec {
    data class Relative(val offset: Duration) : AlarmSpec
    data class Absolute(val fireAt: Instant) : AlarmSpec
}

data class DisplayAlarm(val index: Int, val trigger: AlarmSpec) {
    init { require(index >= 0) }
}

data class EffectiveEvent(
    val summary: String,
    val location: String?,
    val description: String?,
    val alarms: List<DisplayAlarm>,
)

data class ComponentSpec(
    val ref: ComponentRef,
    val rid: IcsDateTime?,
    val sequence: Int,
    val stamp: Instant?,
    val cancelled: Boolean,
    val parsed: ParsedVEvent?,
    val zones: ResourceZoneResolver,
    val effective: EffectiveEvent,
    val ridRange: String? = null,
) {
    @Suppress("UNUSED_PARAMETER")
    fun startSlot(systemZone: ZoneId): RecurrenceSlot? = parsed?.dtStart?.toSourceSlot(zones)

    fun startZone(systemZone: ZoneId): ZoneId {
        val start = parsed?.dtStart ?: return systemZone
        return when {
            start.isUtc -> DefaultTimezoneResolver.utc
            start.tzid != null && !start.isDateOnly -> zones.resolve(start.tzid)
            else -> systemZone
        }
    }

    /** 该组件自身的区间。重复基槽重用主区间的天数或 Duration。 */
    fun span(systemZone: ZoneId): TimeSpan? = parsed?.componentSpan(systemZone, zones::resolve)
}

internal fun ParsedVEvent.componentSpan(systemZone: ZoneId, zoneOfTzid: (String) -> ZoneId): TimeSpan {
    val duration = duration?.let { runCatching { IcsDuration.parse(it) }.getOrNull() }
    if (dtStart.isDateOnly) {
        val date = dtStart.localDate
        val days = if (hasExplicitEnd) {
            dtEnd?.takeIf { it.isDateOnly }?.let { ChronoUnit.DAYS.between(date, it.localDate) }
        } else {
            duration?.toDays()
        }
        return DateRange(date, date.plusDays(days?.takeIf { it > 0 } ?: 1L))
    }

    // 上面已排除全天值，定时值总能落成绝对时刻
    val at = checkNotNull(dtStart.instantIn(systemZone, zoneOfTzid))
    val length = if (hasExplicitEnd) {
        dtEnd?.instantIn(systemZone, zoneOfTzid)?.let { Duration.between(at, it) }
    } else {
        duration
    }
    val positive = length?.takeUnless { it.isZero || it.isNegative } ?: Duration.ofSeconds(1)
    return InstantRange(at, at.plus(positive))
}

/** 不对应任何行的组件：只用于对一段原文做排期推演（如 [endComparisonKey] 逐实例核对结束时刻），不参与展示与提醒。 */
internal fun standaloneComponent(parsed: ParsedVEvent, zones: ResourceZoneResolver): ComponentSpec = ComponentSpec(
    ref = ComponentRef(Event.PLACEHOLDER, 0),
    rid = parsed.recurrenceId,
    sequence = parsed.sequence ?: 0,
    stamp = null,
    cancelled = false,
    parsed = parsed,
    zones = zones,
    effective = EffectiveEvent(parsed.summary, parsed.location, parsed.description, emptyList()),
)

internal fun IcsDateTime.toSourceSlot(zones: ResourceZoneResolver): RecurrenceSlot = when {
    isDateOnly -> RecurrenceSlot.CivilDate(localDate)
    isFloating -> RecurrenceSlot.FloatingWall(localDateTime)
    else -> RecurrenceSlot.ExactInstant(toInstant(zones, ZoneOffset.UTC))
}

internal val IcsDateTime.isFloating: Boolean get() = !isDateOnly && !isUtc && tzid == null

private const val END_NONE = "N"
private const val END_TIMED_PREFIX = "T"
private const val END_ALLDAY_PREFIX = "D"

/** [endComparisonKey] 逐实例证明的预算（每个组件）：实例数、生成步数与线程 CPU 时间，任一触顶即按原行比较。 */
internal const val END_PROOF_MAX_INSTANCES = 4_096L
internal const val END_PROOF_MAX_STEPS = 100_000L
internal const val END_PROOF_MAX_CPU_MILLIS = 50L

/**
 * VEVENT 结束属性的规范比较键：`DTEND` 与 `DURATION` 对本事件的每个实例都表达同一结束时刻时，两种写法得到相同的键；
 * 返回 null 表示证明不了，二者必须按原行比较。
 *
 * RFC 5545 §3.8.5.3：重复事件的 `DTEND` 给出首实例起止的瞬时之差，后续实例沿用同一**精确时长**；`DURATION` 则对每个实例
 * 重新施加同一**名义时长**——周、日按日历推进，再加时、分、秒（§3.3.6：周、日是名义分量，时、分、秒是精确分量）。所以：
 * - `DTEND` ⇔ 只含时、分、秒的 `DURATION`：纯精确时长与开始时刻无关，对任意规则（含无界规则）都成立；
 * - 含周、日分量的 `DURATION` ⇔ `DTEND`：只有每个实例的精确时长都相同才成立。有界规则逐个实例核对，实例集合 = DTSTART + RRULE 的
 *   全部实例 + RDATE，再按 EXDATE 排除；无界规则无法逐实例证明，仅当该时区首实例之后再无换时才成立（规则实例都不早于首实例），
 *   其中 RDATE 实例可能落在首实例之前的换时时期，仍逐个核对。
 *
 * 证明成立时两种写法都归一化为首实例的精确时长（秒）。以下情况一律证明不了：开始时刻是浮动时间或 TZID 无法严格解释；
 * `DTEND` 与 `DURATION` 并存；`DTEND` 的值类型或时区绑定与 `DTSTART` 不同；墙钟落在换时的缺口或回拨歧义段；负时长；
 * `RDATE;VALUE=PERIOD` 自带时长；带名义分量的 `DURATION` 遇到同 UID 下有不带结束属性的例外（例外继承的时长随主组件写法而变）；
 * 展开超出预算。[rdatePeriod] 表示原文含 `RDATE;VALUE=PERIOD`；[exceptionInheritsEnd] 表示同 UID 下存在不带结束属性的例外。
 * 全天事件按日历日计，两种写法恒等价，键为不含结束日期。
 */
internal fun endComparisonKey(
    parsed: ParsedVEvent,
    zones: ResourceZoneResolver,
    systemZone: ZoneId,
    rdatePeriod: Boolean,
    exceptionInheritsEnd: Boolean,
): String? = try {
    val start = parsed.dtStart
    if (start.isDateOnly) return allDayEndKey(parsed)
    // 两种结束属性并存（RFC 5545 §3.8.2.2 不允许）；RDATE;VALUE=PERIOD 为单个实例自带时长
    if ((parsed.hasExplicitEnd && parsed.hasDuration) || rdatePeriod) return null
    val rules = strictRules(start, zones) ?: return null
    val first = unambiguousInstant(start.localDateTime, rules) ?: return null
    val nominal: IcsDuration.Parts?
    val exact: Duration
    if (parsed.hasExplicitEnd) {
        val end = parsed.dtEnd ?: return null
        // 结束的值类型与时区绑定必须与开始相同，否则 DTEND − DTSTART 的读法因设备而异
        if (end.isDateOnly || end.isUtc != start.isUtc || end.tzid != start.tzid) return null
        exact = Duration.between(first, unambiguousInstant(end.localDateTime, rules) ?: return null)
        nominal = null
    } else {
        val text = parsed.duration ?: return END_NONE
        val parts = IcsDuration.parseParts(text)
        if (parts.negative) return null
        exact = Duration.between(first, nominalEnd(first, parts, rules) ?: return null)
        nominal = parts
    }
    if (exact.isNegative) return null
    // DTEND ⇔ 只含时、分、秒的 DURATION：纯精确时长对任何开始时刻都成立，无须展开
    if (nominal == null || nominal.nominalDays == 0L) return END_TIMED_PREFIX + exact.seconds
    // 带名义分量的 DURATION：例外若继承主组件的时长，它的开始时刻不在主组件的实例集合里，无法证明
    if (exceptionInheritsEnd) return null
    val rule = parsed.rrule?.let { Rrule.parseForSeries(it, allDay = false) }
    val unbounded = rule != null && rule.count == null && rule.until == null
    if (unbounded) {
        // 无界规则无法逐实例证明：只在该时区首实例之后再无换时才可能成立——规则实例都不早于首实例，此后偏移不变，
        // 每个规则实例的名义时长都等于首实例的精确时长；首实例之后仍有换时 ⇒ 证明失败
        if (rules.nextTransition(first) != null) return null
        if (parsed.rdates.isEmpty()) return END_TIMED_PREFIX + exact.seconds
        // RDATE 可以落在首实例之前（历史上的换时期），仍逐个核对
    }
    var counted = 1L
    val excluded = parsed.exdates.mapTo(HashSet()) { boundInstant(it, zones) ?: return null }
    // 记录一个候选实例（被 EXDATE 排除的也计入预算）并核对它的精确时长；返回 false 表示证明失败
    fun accept(candidate: Instant?): Boolean {
        if (++counted > END_PROOF_MAX_INSTANCES || candidate == null) return false
        if (candidate in excluded) return true
        return Duration.between(candidate, nominalEnd(candidate, nominal, rules) ?: return false) == exact
    }
    var proven = true
    if (rule != null && !unbounded) {
        val generator = RruleGenerator(BaseSeries(standaloneComponent(parsed, zones), systemZone, emptySet(), rule), rule)
        val guard = BudgetGuard(ExpansionBudget(END_PROOF_MAX_STEPS, END_PROOF_MAX_CPU_MILLIS))
        generator.walk(start.localDateTime, LocalDateTime.MAX, guard) { slot ->
            accept((slot as? RecurrenceSlot.ExactInstant)?.at).also { if (!it) proven = false }
        }
    }
    for (rdate in parsed.rdates) {
        if (!accept(boundInstant(rdate, zones) ?: return null)) return null
    }
    if (proven) END_TIMED_PREFIX + exact.seconds else null
} catch (_: EvaluationStopped) {
    // 展开超出预算：证明不了，按原行比较
    null
} catch (_: IllegalArgumentException) {
    // 非法的 DURATION / RRULE 等值：按原行比较
    null
} catch (_: DateTimeException) {
    // 墙钟或瞬时越界：按原行比较
    null
} catch (_: ArithmeticException) {
    // 名义天数的周、日分量相乘溢出：按原行比较
    null
}

/** 全天事件的结束键：不含结束日期。`DTEND` 与 `DURATION` 都按日历日计，缺省占一天（RFC 5545 §3.8.2.2 要求 DTEND 晚于 DTSTART）。 */
private fun allDayEndKey(parsed: ParsedVEvent): String? {
    if (parsed.hasExplicitEnd && parsed.hasDuration) return null
    val days = when {
        parsed.hasExplicitEnd -> {
            val end = parsed.dtEnd ?: return null
            if (!end.isDateOnly) return null
            ChronoUnit.DAYS.between(parsed.dtStart.localDate, end.localDate)
        }
        parsed.hasDuration -> IcsDuration.parseParts(parsed.duration ?: return null).let {
            if (it.negative || !it.clock.isZero) return null
            it.nominalDays
        }
        else -> 1L
    }
    return if (days > 0) END_ALLDAY_PREFIX + parsed.dtStart.localDate.plusDays(days) else null
}

/** 定时值所属时区的规则：UTC，或能严格解释的 TZID（[ResourceZoneResolver.bind]）；浮动时间与全天值为 null。 */
private fun strictRules(value: IcsDateTime, zones: ResourceZoneResolver): ZoneRules? = when {
    value.isDateOnly -> null
    value.isUtc -> DefaultTimezoneResolver.utc.rules
    value.tzid != null -> (zones.bind(value.tzid) as? ResourceZoneResolver.ZoneBinding.Known)?.zone?.rules
    else -> null
}

/** 定时值按自己的绑定落成的瞬时；绑定不可靠或墙钟落在换时的缺口、回拨歧义段时为 null。 */
private fun boundInstant(value: IcsDateTime, zones: ResourceZoneResolver): Instant? {
    val rules = strictRules(value, zones) ?: return null
    return unambiguousInstant(value.localDateTime, rules)
}

private fun unambiguousInstant(wall: LocalDateTime, rules: ZoneRules): Instant? {
    val offsets = rules.getValidOffsets(wall)
    return if (offsets.size == 1) wall.toInstant(offsets[0]) else null
}

/** 从 [at] 起施加名义时长：周、日按该时区的日历推进，再加时、分、秒；落点有歧义时为 null。 */
private fun nominalEnd(at: Instant, parts: IcsDuration.Parts, rules: ZoneRules): Instant? {
    val wall = at.atOffset(rules.getOffset(at)).toLocalDateTime()
    return unambiguousInstant(wall.plusDays(parts.nominalDays), rules)?.plus(parts.clock)
}
