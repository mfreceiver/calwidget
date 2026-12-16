package cn.vectory.calwidget.core.ical

import cn.vectory.calwidget.core.model.EventDraft
import cn.vectory.calwidget.core.model.ReminderSpec
import cn.vectory.calwidget.core.series.RecurrenceSlot
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/** `events` 表索引列（由 icalendar_data 派生，规则见 docs/DESIGN.md §4.1 注释）。 */
data class EventIndex(
    val summary: String,
    val description: String?,
    val location: String?,
    val isAllDay: Boolean,
    /** 定时=精确 UTC 毫秒；全天=本地 00:00 对应毫秒（[dayZone]）。 */
    val startEpochMs: Long,
    val endEpochMs: Long,
    val allDayStartDate: LocalDate?,
    val allDayEndDateExcl: LocalDate?,
    /** IANA TZID；UTC / 浮动 / 全天为 null。 */
    val timezoneId: String?,
    val isFloating: Boolean,
    val rrule: String?,
    /** RECURRENCE-ID 原始值文本（如 `20260101T090000Z`）。 */
    val recurrenceId: String?,
    /** 最早触发的 DISPLAY 提醒相对 DTSTART 的分钟数（可负）；无显示提醒为 null。 */
    val reminderMinutes: Int?,
    val hasRdate: Boolean = false,
)

/**
 * 无损 ICS 编辑器契约（实现见 IcsEditorImpl / 行保留式外科编辑，docs/DESIGN.md §5.2）。
 *
 * 所有方法都是纯函数：不读系统状态，时区一律显式传入。
 */
interface IcsEditor {
    /** 解析 VCALENDAR 原文（展开续行、反转义文本），未知行保留在实现内部的结构里。 */
    fun parse(ics: String): ParsedCalendar

    /** 显式解释时区。旧实现可继续沿用单参数入口。 */
    fun parse(ics: String, systemZone: ZoneId): ParsedCalendar = parse(ics)

    /** 判断 [ics] 中是否真实存在与 ([uid], [recurrenceId]) 精确匹配的 VEVENT 槽位（不回退分离例外或文件名）。 */
    fun containsEventSlot(ics: String, uid: String, recurrenceId: String?, systemZone: ZoneId): Boolean {
        val parsed = parse(ics, systemZone)
        return if (recurrenceId == null) {
            parsed.events.any { it.uid == uid && it.recurrenceId == null }
        } else {
            IcsDocument.parse(ics).findComponents("VEVENT").any { comp ->
                comp.prop("UID")?.value?.trim() == uid &&
                    comp.prop("RECURRENCE-ID")?.value?.trim() == recurrenceId
            }
        }
    }

    /** 从原文派生 events 表索引列（按 [uid] 定位主 VEVENT，缺省取主 VEVENT）。 */
    fun index(ics: String, uid: String?, systemZone: ZoneId): EventIndex

    /**
     * 整份 iCalendar 表示的明确指纹（规则见 [IcsDocument.representationFingerprint]）：折行 / 行尾 / BOM 等传输差异不改变它，
     * 任何内容行的增删改都会；文本解析不出来时为 `null`——调用方必须按「没有指纹、不得当作匹配」处理。
     * 存储层只经由本接口取得指纹，不直接依赖 IcsDocument 的解析器。
     */
    fun representationFingerprint(ics: String): String? = IcsDocument.representationFingerprint(ics)

    /** 两段 ICS 中 [uid] 的全部 VEVENT（主事件与例外实例）是否语义相同；任一方无法解析视为不同。 */
    fun sameContent(icsA: String, icsB: String, uid: String, systemZone: ZoneId): Boolean =
        IcsSemantic.equal(icsA, icsB, uid, systemZone)

    /**
     * 本地原文 [icsA] 中 ([uid], [recurrenceId]) 的 VEVENT 在 [icsB] 里是否有指向同一个实例的 VEVENT：主事件按 UID；分离例外先在
     * [icsA] 按字面值定位并解析出**实际槽位**，再在 [icsB] 里认这个槽位（字面值相同的组件优先，其次取解析后槽位相同的例外；
     * `RECURRENCE-ID` 字面相同而 `TZID` / 日期 / 浮动时间类型不同的是另一个实例，见 [RecurrenceSlots]）。
     * 任一方无法解析、找不到组件或时区无法确定时视为不同。
     */
    fun sameRecurrenceSlot(icsA: String, icsB: String, uid: String, recurrenceId: String?, systemZone: ZoneId): Boolean =
        RecurrenceSlots.same(icsA, icsB, uid, recurrenceId, systemZone)

    /**
     * [sameRecurrenceSlot] 的三态形式：两段原文里带 `RECURRENCE-ID` 的例外是否同一个实例。[SlotVerdict.Unknown] 表示无法定论，
     * 调用方按各自的保守动作处理；主事件（`recurrenceId == null`）恒为 [SlotVerdict.Same]。
     */
    fun slotVerdict(icsA: String, icsB: String, uid: String, recurrenceId: String?, systemZone: ZoneId): SlotVerdict =
        RecurrenceSlots.compare(icsA, icsB, uid, recurrenceId, systemZone)

    /**
     * [sameRecurrenceSlot] 无法定论：任一方解析失败、时区无法严格确定（未知的 `TZID` 只有季节性声明或没有声明）。
     * 此时既不能把另一段原文当成本事件的副本，也不能把它当成另一个实例——调用方按各自的保守动作处理。
     */
    fun slotUncertain(icsA: String, icsB: String, uid: String, recurrenceId: String?, systemZone: ZoneId): Boolean =
        RecurrenceSlots.compare(icsA, icsB, uid, recurrenceId, systemZone) == SlotVerdict.Unknown

    /** 新建规范 VCALENDAR（PRODID `-//CalWidget//Android Calendar//ZH`），定时事件写 UTC `Z`（floating 除外）。 */
    fun create(draft: EventDraft, uid: String, now: Instant): String

    fun create(draft: EventDraft, uid: String, now: Instant, systemZone: ZoneId): String =
        create(draft, uid, now)

    /**
     * 外科编辑：按 [uid] 定位主 VEVENT，只改语义发生变化的属性行；RRULE 按 [EventDraft.recurrence] 处理；
     * 写 DTEND 必删 DURATION；DISPLAY VALARM 整体替换为 [EventDraft.reminders]，其它 VALARM 原样保留；
     * 递增 SEQUENCE、刷新 DTSTAMP/LAST-MODIFIED；保留 CREATED 与一切未知行/参数。
     *
     * [EventDraft.preserveOriginalAlarms] 为 `true` 时跳过 DISPLAY VALARM 的替换：目标 VEVENT 内全部既有 VALARM 块
     * （多条、顺序、相同触发器、`UID` / `X-WR-ALARMUID` / `ACKNOWLEDGED` / `X-APPLE-DEFAULT-ALARM` 等私有属性、
     * 未修改行的物理折行）逐字节保留，[EventDraft.reminders] 不参与写入；SUMMARY / DESCRIPTION / LOCATION /
     * DTSTART / DTEND / RRULE 与修订戳仍按上述规范外科更新，且不得触碰任何 VALARM 子组件。
     */
    fun update(ics: String, uid: String?, draft: EventDraft, now: Instant, systemZone: ZoneId): String

    /** 删除单次重复实例：向主 VEVENT 追加 EXDATE（值类型与 DTSTART 一致）。[occurrenceStart] 为该实例绝对起始。 */
    /**
     * 追加一条 EXDATE。全天事件以 [allDayDate] 为权威日期（缺省时按 [occurrenceStart] 在系统时区的民用日期）；
     * 时区整天被跳过时，相邻日期的午夜会解析成同一时刻，必须显式传入日期才能删除正确的实例。
     */
    fun addExdate(ics: String, uid: String?, occurrenceStart: Instant, systemZone: ZoneId, allDayDate: LocalDate? = null): String

    /** 按原文 VEVENT 序位定位主组件，并按原始槽位写入 EXDATE。 */
    fun addExdate(ics: String, masterIndex: Int, slot: RecurrenceSlot, now: Instant, systemZone: ZoneId): String =
        throw UnsupportedOperationException()

    /** 一次删除指定的原文 VEVENT 序位，资源已无 VEVENT 时返回 null。 */
    fun removeComponents(ics: String, indices: Set<Int>, now: Instant, systemZone: ZoneId): String? =
        throw UnsupportedOperationException()

    /** 把 [ReminderSpec] 列表写入指定 VEVENT 的 DISPLAY VALARM（用于设置默认提醒变化后仅刷新提醒块）。 */
    fun replaceDisplayAlarms(ics: String, uid: String?, reminders: List<ReminderSpec>, allDay: Boolean, now: Instant, systemZone: ZoneId): String
}

/** 三层时区解析（docs/DESIGN.md §5.3）。实现必须无 Android 依赖。 */
interface TimezoneResolver {
    /** 系统 ZoneId → 剥离 `/domain/build/` 前缀 → Legacy 映射（如 `China Standard Time` → Asia/Shanghai）→ 内嵌 VTIMEZONE 固定偏移兜底。 */
    fun resolve(tzid: String, vtimezoneIcs: String?, systemZone: ZoneId): ZoneId

    /** 生成嵌入 VCALENDAR 的标准 VTIMEZONE（仅当写 TZID 时间时需要；v1 新建事件写 UTC，故默认实现可不支持）。 */
    fun vtimezoneFor(zoneId: ZoneId): String? = null
}
