# CalWidget 0.7.0 实例身份、重复展开与发布验收

**适用范围**　本文件是 0.7.0 minor 变更的唯一实施设计基线，供 sol 分工、Neon 逐项核对。产品范围沿用 [需求规格](REQUIREMENTS.md)，未涉及的同步、编辑器、界面与构建约定沿用 [总体设计](DESIGN.md) 和 [发布流程](RELEASE.md)。本文冻结目标接口；工作树已有实现和测试的保留项与返工点见 G/H；0.6.7 候选只作回归样本。

**实施状态（2026-12-01）**　Stage 0–5 全部完成并通过 Neon 复审（设计三轮 PASS；Stage 0、Stage 1/2/3a、Stage 3b/4/5a、Stage 5b 清理及覆盖补齐返修后 PASS）。旧 `EventSchedule`/`DefaultRecurrenceExpander`/`Recurrence.kt`/`EventRepository` 旧入口与 V1 投影重载已删除；最终门禁 core 583 + app 183 + build-logic 2 = 768 tests、lint 0/0（证据 `/tmp/opencode/calwidget-stage5b-rework/`）。待用户 HyperOS 真机验收与授权后发 0.7.0。

## A. 交付边界

同一 SQLite 快照、同一解释时区内，从月、周、列表、两种挂件或提醒点击同一实例，应看到同一胜出组件的时间、标题和提醒。仅删本次后，重读本地和同步往返都只能少掉原始槽位指向的那一项。查询未算完要能与实例确实不存在区分。

保留包名 `cn.vectory.calwidget`、单账户多日历 Radicale、本地优先 SQLite、行保留式 ICS、原生 RemoteViews/RemoteViewsService 和链式 AlarmManager。可读远端单次改期/改类型；v1 写操作仅普通事件、整系列编辑/删除及仅删本次。不提供单次实例编辑、拆分「本次及以后」、多账户、CalendarProvider、Glance 或新的生产依赖。远端 `RANGE=THISANDFUTURE` 原文保真；组内任一 RID 带非空 RANGE 即标记整组不可用，不当作已支持的普通单次覆盖。

## B. 冻结的 Kotlin 契约

下列为声明草图（省略 import、构造校验及函数体）。新值类型位于 `core/src/main/kotlin/cn/vectory/calwidget/core/series/`。全部公开集合均是不可变快照。签名中只有带问号的位置可空。

```kotlin
data class SeriesKey(val calendarId: String, val uid: String)
sealed interface RecurrenceSlot {
    data class CivilDate(val date: LocalDate) : RecurrenceSlot
    data class ExactInstant(val at: Instant) : RecurrenceSlot
    data class FloatingWall(val wall: LocalDateTime) : RecurrenceSlot
}
sealed interface OccurrenceId {
    val seriesKey: SeriesKey
    data class Single(override val seriesKey: SeriesKey) : OccurrenceId
    data class Recurring(override val seriesKey: SeriesKey, val originalSlot: RecurrenceSlot) : OccurrenceId
}
interface OccurrenceIdCodec {
    fun encode(id: OccurrenceId): String
    fun decode(encoded: String): OccurrenceId?
}
sealed interface TimeSpan
data class DateRange(val start: LocalDate, val endExcl: LocalDate) : TimeSpan
data class InstantRange(val start: Instant, val endExcl: Instant) : TimeSpan
data class QueryWindow(val dates: DateRange, val instants: InstantRange)
```

- `calendarId` 为本地日历稳定主键，`uid` 为展开、反转义后的大小写敏感 UID，均非空且非空串。不同日历的同 UID 不合并。跨日历 MOVE 改变 SeriesKey，旧身份自然过期。普通事件改期后仍是同一个 Single。
- `date` 保留民用日，`at` 保留 UTC/TZID 所指瞬时，`wall` 保留无 TZID、无 Z 的墙钟年月日时分秒。ICS 精度为秒；三种 slot 的构造、解码和 EXDATE 写回统一限制年域 0001–9999（ExactInstant 取 UTC 年），拒绝非零纳秒。回拨的两个绝对时刻可以共享墙钟文本。设备换区不会改写 floating 源槽的 wall。所有 id 均与 row UUID、href、组件版本、最终区间、显示时区无关。
- `start/endExcl` 是各自域内的半开端点，要求 start ≤ endExcl；实际 occurrence 要求严格小于。窗口两个域独立可空集，但字段均非 null。日期页工厂 `forDates(dates, zone)` 用两个日期边界的 atStartOfDay 生成**定时查询边界**，原 dates 原样保留。纯定时查询显式传空日期区间，反之亦然。外层旧 DateWindow 的 inclusive end 仅在适配入口加一天。
- 值相等按分支及全部字段结构相等。唯一身份的比较顺序为 calendarId、uid（无符号 UTF-8 字节字典序）、Single 先、slot 类型 CivilDate/ExactInstant/FloatingWall、该类型的时间自然序。确定性返回序以此为准；呈现序另见 E。不同域区间不定义相互早晚。
- 编码文法冻结为 `o1.<C>.<U>.s` 或 `o1.<C>.<U>.<d|i|w>.<V>`。C/U 为严格 UTF-8 的无补位 base64url，d 为有符号 epochDay 十进制，i 为有符号 epochSecond，w 为四位年基本格式 yyyyMMddTHHmmss（ICS 年域 0001–9999）。例如 calendarId=c、uid=u、1970-01-01 全天槽为 `o1.Yw.dQ.d.0`。解码检查分段数、文本、日期域、符号与溢出，要求重编码逐字节相同；拒绝前导零、-0、额外转义、未知版本、畸形 Unicode。decode 的 null 专指非法编码。有效编码已是 URI 单段安全字符。

```kotlin
data class ComponentRef(val event: Event, val index: Int)
sealed interface AlarmSpec {
    data class Relative(val offset: Duration) : AlarmSpec
    data class Absolute(val fireAt: Instant) : AlarmSpec
}
data class DisplayAlarm(val index: Int, val trigger: AlarmSpec)
data class EffectiveEvent(val summary: String, val location: String?,
                         val description: String?, val alarms: List<DisplayAlarm>)
data class ComponentSpec(val ref: ComponentRef, val rid: IcsDateTime?,
                         val sequence: Int, val stamp: Instant?, val cancelled: Boolean,
                         val parsed: ParsedVEvent?, val zones: ResourceZoneResolver,
                         val effective: EffectiveEvent, val ridRange: String? = null)
data class CompiledExclusions(val slots: Set<RecurrenceSlot>, val days: Set<LocalDate>)
data class ResolvedSeries(val key: SeriesKey, val systemZone: ZoneId,
                          val master: ComponentSpec?, val rdates: Set<RecurrenceSlot>,
                          val exclusions: CompiledExclusions,
                          val overrides: Map<RecurrenceSlot, ComponentSpec>,
                          val cancelledSlots: Set<RecurrenceSlot>,
                          val components: List<ComponentSpec>, val recurring: Boolean)
data class ResolvedOccurrence(val id: OccurrenceId, val span: TimeSpan,
                             val effective: EffectiveEvent, val owner: ComponentRef,
                             val master: ComponentRef?) {
    val ownerEvent: Event get() = owner.event
    val seriesMasterEvent: Event? get() = master?.event
    val isOverride: Boolean get() = owner != master
    val isRecurringSeries: Boolean get() = id is OccurrenceId.Recurring
}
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
data class ExpansionBudget(val maxSteps: Long, val maxCpuMillis: Long)
sealed interface CountResult {
    data class Exact(val n: Long) : CountResult
    data class AtLeast(val n: Long) : CountResult
    data object Unbounded : CountResult
    data class Unknown(val reason: StopReason) : CountResult
}
interface SeriesExpander {
    fun expand(series: ResolvedSeries, window: QueryWindow, budget: ExpansionBudget): ExpansionResult<ResolvedOccurrence>
    fun resolve(series: ResolvedSeries, id: OccurrenceId, budget: ExpansionBudget): ResolveResult
    fun count(series: ResolvedSeries, cap: Long, budget: ExpansionBudget): CountResult
}
sealed interface SeriesAssembly {
    data class Ready(val series: ResolvedSeries,
                     val originalSlots: Map<ComponentRef, RecurrenceSlot>) : SeriesAssembly
    data class Unavailable(val reason: StopReason) : SeriesAssembly
}
// SeriesAssembler().assemble(events: Collection<Event>, systemZone: ZoneId): Map<SeriesKey, SeriesAssembly>
// DefaultSeriesExpander() 实现 SeriesExpander，固定保留无参构造。
```

`originalSlots` 包含每个有 RID 的来源（包括落选副本），供事务内按原组件序位清理。Unavailable 限于 INVALID_DATA / UNSUPPORTED；仓储分别映射为空 items + Partial(setOf(reason))、Indeterminate(reason)、Unknown(reason)。每次聚合取所有未决原因的集合并集。单组 resolve/count 的未决分支保留一个具体证明失败原因。单组公开入口沿用 ExpansionBudget。仓储批量 query 使用 sol 2 的 core.series 内部重载 `DefaultSeriesExpander.expand(series: ResolvedSeries, window: QueryWindow, guard: BudgetGuard)`，每次操作只建一个 guard，逐组共享；测试和普通单组调用继续用公开签名。组装接口没有 charge 回调。

**跨模块声明（等价 Kotlin 签名）。** `core.ical.IcsEditor` 保留旧签名；Stage 0 新增下列成员。组件 index 总是指传入原文中的 VEVENT 序位。DefaultIcsEditor 实现全部 V2 方法；新生产路径调用显式 zone/now 重载。接口默认体供既有 FakeIcsEditor 编译，旧 fake 误入新写路径须显式失败；新写测试使用真实实现。

```kotlin
fun parse(ics: String, systemZone: ZoneId): ParsedCalendar = parse(ics)
fun create(draft: EventDraft, uid: String, now: Instant, systemZone: ZoneId): String =
    create(draft, uid, now)
fun addExdate(ics: String, masterIndex: Int, slot: RecurrenceSlot, now: Instant,
              systemZone: ZoneId): String = throw UnsupportedOperationException()
fun removeComponents(ics: String, indices: Set<Int>, now: Instant,
                     systemZone: ZoneId): String? = throw UnsupportedOperationException()
// null 表示最后一个 VEVENT 已移除；一次删除所有指定原序位，余下组件及未知行保真。
// EventIndex 尾部增加 hasRdate: Boolean = false；Event 新增镜像字段也带默认值。
// IcsSemantic.equal(icsA: String, icsB: String, uid: String, systemZone: ZoneId): Boolean
```

`addExdate` 先按 masterIndex 所指组件自身的已编译排除集检查 slot（含宽日期谓词）。已排除时原样返回输入 ics，SEQUENCE 和 DTSTAMP 均保持原值。
`removeComponents` 按原序位一次移除指定组件，保留组件的全部属性、时间戳和未知行保持原样。

下列仓储声明在 `core.storage`，提醒身份和投影在 `core.domain`。方法为同步 JVM 调用，由 Android 在 IO 调度器调用。ExpectedRows 用完整、不可变 Event 快照作版本预期（键为 row id，值含 ICS、href、ETag、更新时间、同步及冲突/删除状态）。比较键集合及各行内容，可发现新增或消失的落选副本。

```kotlin
typealias ExpectedRows = Map<String, Event>
data class AgendaRead(val calendars: Map<String, Calendar>,
                     val occurrences: ExpansionResult<ResolvedOccurrence>,
                     val firedAtMs: Map<String, Long> = emptyMap(),
                     val verifiedLegacyFired: Set<String> = emptySet())
data class DetailRead(val calendar: Calendar?, val result: ResolveResult,
                      val expectedRows: ExpectedRows, val masterRrule: String?,
                      val firedAtMs: Map<String, Long> = emptyMap(), val verifiedLegacyFired: Set<String> = emptySet())
data class LegacyOccurrenceRef(val eventId: String, val occurrenceStartMs: Long? = null,
                               val allDayEpochDay: Long? = null, val targetStartMs: Long? = null,
                               val targetEpochDay: Long? = null)
sealed interface LegacyResolveResult {
    data class Found(val detail: DetailRead) : LegacyResolveResult
    data class SeriesSummary(val calendar: Calendar, val event: Event,
                             val masterRrule: String?) : LegacyResolveResult
    data object Expired : LegacyResolveResult
    data class Indeterminate(val reason: StopReason) : LegacyResolveResult
}
sealed interface MutationResult {
    data object Applied : MutationResult
    data object AlreadyAbsent : MutationResult
    data object RefreshRequired : MutationResult
    data object ReadOnly : MutationResult
    data class Undetermined(val reason: StopReason) : MutationResult
}
interface SeriesRepository {
    fun query(window: QueryWindow, zone: ZoneId, budget: ExpansionBudget): AgendaRead
    fun lookup(id: OccurrenceId, zone: ZoneId, budget: ExpansionBudget): DetailRead
    fun resolveLegacy(ref: LegacyOccurrenceRef, zone: ZoneId, budget: ExpansionBudget): LegacyResolveResult
    fun deleteSingle(id: OccurrenceId.Single, expected: ExpectedRows, zone: ZoneId, now: Instant): MutationResult
    fun deleteThis(id: OccurrenceId.Recurring, expected: ExpectedRows, zone: ZoneId, now: Instant): MutationResult
    fun deleteSeries(key: SeriesKey, expected: ExpectedRows, zone: ZoneId, now: Instant): MutationResult
}
data class AlarmId(val occurrenceId: OccurrenceId, val index: Int, val trigger: AlarmSpec)
object AlarmIdCodec { fun encode(id: AlarmId): String; fun decode(token: String): AlarmId? }
object FiredKeyCodec { fun encode(id: AlarmId, expected: Instant): String
                       fun decode(token: String): Pair<AlarmId, Instant>? }
data class Snooze(val calendarId: String, val alarmKey: String, val expectedAtS: Long, val dueAtMs: Long)
interface SnoozeRepository {
    fun replace(row: Snooze, legacyAction: Boolean = false): Snooze?                  // 原子 upsert，旧动作同时记录 E 的凭证，返回旧值
    fun get(alarmKey: String): Snooze?
    fun removeIfCurrent(row: Snooze): Boolean          // 完整元组 CAS
    fun list(): List<Snooze>
    fun removeCalendar(calendarId: String): List<Snooze> // 原子取出并删除
}
```

read.firedAtMs 为本次规划或触发重验快照所需的新旧 fired 键及投递毫秒。旧 fired 的唯一性要在同一快照整组证明（含窗外候选）。仓储将 E 中通过旧代校验的键投影为本次到期对应的新 f1，放入该次 read.verifiedLegacyFired；纯计划器只合并已证明的键，禁止在裁剪后行列表内推断唯一。Found 的 expectedRows 覆盖整组参与资源，masterRrule 取胜出主原文 RRULE；无主或无规则为 null。隐藏/缺组对普通 lookup 返回 Absent、空预期及空摘要。写权限始终在写事务内重新判断。

E 的五字段按声明顺序构造 LegacyOccurrenceRef。resolveLegacy 在同一读快照取得该行当下可见的组、组内组件及 fired 记录，检查分离行自身 RID，按 E 合并原槽与同组最终起点候选并核对 target。仅在证明并集按身份去重后恰有一项时返回 Found，其 detail.result 为 ResolveResult.Found。仅 eventId 指向可见系列主行时返回 SeriesSummary（日历、对应主行和胜出主规则），供只读概要使用。行缺失、隐藏、已证实无解或有歧义返回 Expired。组不可用或预算不足以证明结果返回 Indeterminate(reason)。旧 ACTION_FIRE、ACTION_SNOOZE_FIRE 均消费该入口 Found.detail 的 firedAtMs / verifiedLegacyFired，再按 E 判定各自动作；不二次读库拼接证据。

下列签名在既有投影器及 CalendarProjection.kt 中增量提供。直到 Stage 5，旧 List<DayEntry>、List<WeekBlock> 重载及返回类型与 V2 共存，保证 MonthView、AgendaList 和 AgendaJumpTest 可各自编译。V2 通过 AgendaRead、TimeSpan 或 Collection 与旧参数区分 JVM 描述符。

```kotlin
data class DayEntryV2(val day: LocalDate, val occurrence: ResolvedOccurrence, val calendar: Calendar)
data class WeekBlockV2(val entry: DayEntryV2, val firstCol: Int, val endColExclusive: Int,
                       val continuesBefore: Boolean, val continuesAfter: Boolean)
data class PlacedBlockV2(val block: WeekBlockV2, val height: Float, val top: Float)
data class WeekFitV2(val placed: List<PlacedBlockV2>, val hiddenByColumn: List<Int>,
                     val chipAreaHeight: Float, val overflowTops: List<Float?>)
data class AgendaGroupV2(val date: LocalDate, val entries: List<DayEntryV2>)
data class WidgetAgendaV2(val rows: List<DayEntryV2>, val completeness: Completeness,
                          val overflowCount: Int = 0)
data class PlannedAlarm(val id: AlarmId, val occurrence: ResolvedOccurrence, val triggerAt: Instant)
// CalendarProjection
fun dayEntries(read: AgendaRead, window: DateRange, zone: ZoneId): List<DayEntryV2>
fun weekBlocks(entries: Collection<DayEntryV2>, weekStart: LocalDate, zone: ZoneId): List<WeekBlockV2>
fun coveredDays(span: TimeSpan, zone: ZoneId): DateRange
// CalendarProjection.kt 顶层函数，沿用旧调用位置。heights 对应 blocks 的迭代顺序。
fun fitWeekBlocks(blocks: Collection<WeekBlockV2>, heights: List<Float>, maxChipArea: Float,
                  gap: Float, overflowHeight: Float): WeekFitV2
fun agendaGroups(entries: Collection<DayEntryV2>): List<AgendaGroupV2>
// WidgetAgendaProjector（每个 id 一行，day 是显示日）
fun projectAll(now: Instant, zone: ZoneId, read: AgendaRead): WidgetAgendaV2
fun project(now: Instant, zone: ZoneId, read: AgendaRead, maxItems: Int): WidgetAgendaV2
// ReminderPlanner（旧键按 E 比对，完整性从 read 传到调度决策）
fun triggerAt(occurrence: ResolvedOccurrence, alarm: DisplayAlarm, zone: ZoneId): Instant?
fun plan(now: Instant, zone: ZoneId, read: AgendaRead, windowDays: Long = 14): List<PlannedAlarm>
```

SeriesRepository 生成 verifiedLegacyFired 的 f1 键、ReminderPlanner.plan 排期、ReminderReceiver 触发及 Snooze 重验均调用 ReminderPlanner.triggerAt，并传入本次操作的同一 zone。返回 null 表示无法得到受支持的到期时刻，该闹钟不生成 f1 或新预约。旧代分钟及时间守卫按 E 单独核验。

`ref.event` 是读事务物化的完整本地行，`index` 是该 VCALENDAR 中 VEVENT 的零基源顺序，足以定位内嵌和同版本组件。`parsed` 保存活动组件的排期、RRULE 与原属性；缺 DTSTART 时为空。先从无损树读取 rid（主组件为空）、sequence（默认 0）、stamp（缺失为空）、cancelled（STATUS:CANCELLED），再尝试构造 ParsedVEvent，保证无 DTSTART 的撤销或坏行也能参加选版。仅撤销组件可在缺 DTSTART 时正常生效；`zones` 是该组件绑定的解析环境。`effective` 仅取该组件：summary 缺失为空串，location/description 缺失为 null，alarms 缺失为空列表；UI 自行渲染「(无标题)」。DISPLAY 支持范围沿用 E；index 是组件所有直接 VALARM 子节点的原始零基序号，过滤前编号；offset 是带符号相对 START 时长，fireAt 是绝对触发时刻。

`key/systemZone` 界定组和本次解释上下文；master 在只有分离例外时为空。rdates 是规范化后的显式基集补充；exclusions.slots 为按 C 编好的精确键，days 为作用在原槽民用日上的宽匹配（值集合，非读取 out 的闭包）；overrides 保存存活的 RID 胜者，cancelledSlots 只保存取消的 RID 胜者；components 保存所有版本及来源，供写事务清理落选副本。recurring 由胜出主存在 RRULE、RDATE 或同组 RID 决定，与 COUNT=1、窗口内条数无关。单独 EXDATE 不足以让普通事件弹系列选择。owner 永远指最终供值组件；内嵌覆盖可能与 master 共用 event，却有不同 index。无主例外 owner 非空、master 为空。

结构比较只用于同快照的内容相等检查；跨快照跟踪用 id，不能拿 Event.equals 或 ResolvedOccurrence.equals 作去重。组件定位用 (event.id,index)，版本序用 C。ResolvedSeries 是执行输入，无业务排序；集合按值、映射按键值比较，输出快照比较时对 components 按稳定来源键排序；解析器上下文按绑定时区数据比较，不能比较服务对象地址。结果分支按类型及载荷相等；预算只限制执行，非负，0 表示该资源额度为零。items 只含已证实的结果；Partial 的缺项不表达否定。count 中 n 为**不同存活身份数**或已证明下界，cap ≥ 1，达到上限但不能证明结束时返回 AtLeast(cap)；Unbounded 表示数学规则可无限延拓，当且仅当无 COUNT、无 UNTIL 且已证明在有限排除/覆盖之后仍有可无限重复的非空合法周期。证明在数学日历上进行，不生成越过 9999 年的身份；永空周期只计有限显式槽，证据或预算不足返回已证下界 AtLeast(cap) 或 Unknown(reason)。

## C. 归一化、成员判定与展开

一次操作采样 `zoneProvider: () -> ZoneId` 一次。解析器先展开折行、按 VCALENDAR 保留 TZID 声明和组件原始顺序，再为每个资源绑定 `ResourceZoneResolver(ownVtimezones, fallback=UTC)`。先按不依赖时间的来源/版本选 master，随后只给缺少该 TZID 定义的例外开放唯一主资源的只读声明；有两个以上不同资源各含同 UID 非 RID 组件即禁用二跳（即使全序有唯一胜者）。沿用 DefaultTimezoneResolver 的 Windows/偏移/IANA/前缀匹配及自定义 VTIMEZONE 固定偏移兜底；对自定义 ID，本地声明先于主资源，声明存在但损坏时记诊断并走 UTC。禁止从兄弟例外取定义。UTC 后缀独立解释，floating 实例的最终显示区间用本次设备时区，源引用编译按下表。索引、EventDrafts、IcsSemantic、写 EXDATE、绝对 VALARM 和非重复读取走同一入口；业务层不持有永久 systemDefault 或自行 ZoneId.of。

| 输入或冲突 | 在裁窗前做出的决定 |
|---|---|
| 时间词法 | 各 date-time 字段（含 RID、UNTIL、DTSTAMP、绝对触发）统一把秒 60 钳为 59。保留源行以便无损写回。RDATE;VALUE=PERIOD 取斜杠前起点，按主时长；不采用 period 的 end/duration。 |
| DTSTART、DTEND、DURATION | 全天时长以日数加法计算，缺合法正值默认 1 日；定时优先两端解析后的正 Duration，其次在无 DTEND 时使用 DURATION，兜底 1 秒。重复使用主时长，覆盖用自身区间。显式跳时内墙钟按缺口前偏移解释（前移一个 gap），RRULE 后续仍锚定原墙钟。规则生成的无效日期/缺口时刻跳过，不计 COUNT；回拨取较早瞬时。 |
| DTSTART 和规则槽 | DATE 生成 CivilDate（跳过整天的地区也保留民用日）。UTC/TZID 生成 ExactInstant；floating 生成 FloatingWall。规则在主组件墙钟域按频率/INTERVAL 分周期，应用 BYMONTH、BYWEEKNO/WKST、BYYEARDAY、BYMONTHDAY、BYDAY（含正负序数），再从合法去重有序候选应用 BYSETPOS。支持定时事件从 SECONDLY 到 YEARLY 的七种频率；非法组合及字段按表后白名单处理。 |
| 全天主的 RDATE / EXDATE / RID | DATE → CivilDate。跨型 DATE-TIME 取自身日期：Z 取 UTC 日，TZID 取来源 resolver 所解时区的当地日，无区取字面日。同一规则适用于跨型 UNTIL。 |
| 绝对主（Z/TZID） | 显式 Z/TZID 引用由其来源 resolver 解为 ExactInstant。无区 RDATE、EXDATE、RID 一律按 masterZone 墙钟取较早偏移对应的瞬时；缺口用缺口前偏移解释。DATE RDATE/RID 拼主墙钟时分秒后同法取瞬时。DATE EXDATE 将日期放入 days，对原槽 at 在 masterZone 的日期匹配。 |
| 浮动主 | 无区 RDATE/EXDATE/RID 指 FloatingWall；DATE RDATE/RID 拼主墙钟时分秒。所有 Z/TZID 引用严格保留 ExactInstant。FloatingWall 与 ExactInstant 即便同刻也各有身份。DATE EXDATE 把字面日期放入 days：FloatingWall 检查 wall 的日期；ExactInstant 检查 at 在本次 systemZone 的日期。该日谓词可随显示区改变命中，编译值与身份保持稳定。 |
| 无主 RID | 按 RID 自身值型：DATE → CivilDate，Z/TZID → ExactInstant，无区 → FloatingWall；例外 DTSTART 只决定最终 span。 |
| 唯一胜者 | 主候选和每一规范 RID 桶各取字典序最大 (SEQUENCE, DTSTAMP, isDetached, resourceHref, componentIndex)。缺 SEQUENCE 取 0，缺合法 UTC DTSTAMP 排在任何合法值之前；同一 VCALENDAR 含同 UID 非 RID 组件时 isDetached=0，否则为 1；href 使用规范 origin-relative 字节，未上传用不可与路径相等的带种类本地 UUID 键（本地键排在 href 前，同类按无符号 UTF-8 字节序）；同 href 由库唯一约束保证，重复输入同一行先按 id 去重。index 以原文为准，不能用遍历桶的次序。master 候选 isDetached=0。 |
| 胜者状态 | 组先通过下述 RANGE 检查。master 与各规范 RID 桶均先按全序选唯一胜者，再判状态。取消的主令组为空；取消的 RID 胜者写入 cancelledSlots，可缺 DTSTART。低版取消不阻止高版重开。非取消胜者缺合法 DTSTART 一律 INVALID_DATA，不能因 EXDATE 或低版取消而跳过验证。存活覆盖可引入当前规则以外的原槽，无主组仅展示存活例外。 |
| 损坏、超范围 | 未知无关 X 属性保留；无害重复值去重。损坏的关键时间、规则、模糊 UID/越界计算若妨碍证明，不输出受影响实例，报 INVALID_DATA/UNSUPPORTED，禁止跳过损坏胜者转取低版。需在 assemble 返回不可用组时将该原因传给查询/反查，不能用空列表遮盖。 |

**排除编译。** `compile(E, masterZone): CompiledExclusions` 是纯函数。E 为带主值型、主墙钟时间及已按来源绑定 TZID 的 EXDATE 输入，masterZone 对绝对主有意义。对每项按上表生成精确 slot 或宽匹配日，再做集合并集。单项翻译不读基集、systemZone、窗口、预算或其他引用；RID 只按翻译后的键分桶。例：纽约主 09:00、设备 UTC、有 09:00Z RDATE 时，3 月 2 日浮动 09:00 EXDATE 仍只排纽约 09:00（14:00Z）；浮动 RID 同理。移除 RDATE 或切换设备时区不改变结果键。远期 EXDATE 配 COUNT=2000000 也无需证明其成员资格。

**规则支持边界。** SeriesAssembler 在组装期对非取消的胜出主调用 Rrule.kt 的同一校验器，按原始规则行检查原键，仅支持 FREQ、INTERVAL、COUNT、UNTIL、WKST、BYMONTH、BYWEEKNO、BYYEARDAY、BYMONTHDAY、BYDAY、BYSETPOS。BYHOUR/BYMINUTE/BYSECOND、任何未知键（含 RRULE 内 X-*）、未知频率、多条不同 RRULE（相同规则行去重）、全天配子日频率均 UNSUPPORTED。禁止组合也返回 UNSUPPORTED：COUNT 与 UNTIL 并用；BYWEEKNO 配非 YEARLY；BYYEARDAY 配 DAILY/WEEKLY/MONTHLY；BYMONTHDAY 配 WEEKLY；序数 BYDAY 配 DAILY/WEEKLY/子日或 YEARLY+BYWEEKNO；BYSETPOS 无其他 BY 项；重复规则键。保留上表明列的跨型日期容错。缺 FREQ、词法错误、不允许的零值或越界数值为 INVALID_DATA；BYDAY 的可选序数只接受 −53..−1 或 1..53。校验失败返回整组 SeriesAssembly.Unavailable(reason)，expand 返回空 items + Partial(setOf(reason))，resolve/lookup 返回 Indeterminate(reason)，count 返回 Unknown(reason)。DTSTART、RDATE 和覆盖均不发射。DefaultSeriesExpander 的 expand、resolve、count 入口对手工构造的 ResolvedSeries 同样先校验非取消主，再执行空窗、原槽命中、计数下界等任何捷径。未能依据窗口/UNTIL/COUNT 证明终止而需生成域外槽时 expand 返回 Partial({INVALID_DATA})、resolve/count 返回对应未决，禁止截成年内值。

**RANGE 整组检查。** 组装先保留原参数并扫描组内全部 RID 组件。任一组件带非空 ridRange（含 RANGE=THISANDFUTURE），立即返回整组 SeriesAssembly.Unavailable(UNSUPPORTED)。检查在判主取消与 RID 桶选版之前，即使同槽还有更高版无 RANGE 的活动覆盖也生效。expand 返回空 items + Partial(setOf(UNSUPPORTED))，lookup 返回 Indeterminate(UNSUPPORTED)，不得投影为普通单次覆盖。

**集合语义与证明顺序**

1. DTSTART 是规则首候选，即便不合 BY 条件。规则在主的原始墙钟域先排掉早于 DTSTART 的候选，再解时区、跳无效日期/缺口并按 slot 去重；显式缺口 DTSTART 按缺口前偏移解释。例如纽约春跳 02:30 的后续 03:00 按墙钟可入选，即使其瞬时早于解析后的 DTSTART。COUNT 只数限制后的 DTSTART ∪ R。UNTIL 两端相等可取；DATE 比民用日，无区 DATE-TIME 比主墙钟，带区定时上界比瞬时，全天跨型取上表自身日期。DTSTART 超过 UNTIL 时规则部分为空（包括 DTSTART）；独立 RDATE 仍可超 UNTIL，排除不补 COUNT。
2. `B = limitedRuleWithStart ∪ rdates`。无 RRULE 时 limitedRuleWithStart 仅含合法 DTSTART（无主则为空）。逻辑全集遍历 `B.keys ∪ O.keys`，先按**原始槽**排除 E/CANCELLED，再选胜者；其最终 span 决定窗口相交。例：A→B，B→A，排 A 槽只删 A 的覆盖，B 的覆盖仍显示在 A；不能在一边插入覆盖时一边按最终起点删项。
3. 实际 expand 只枚举**可能相交的基槽**并独立遍历所有 O（或已证明是超集的最终区间索引）。基槽扫描可按主时长向前回看，跨日按日数，定时按 Duration；DST、超长、COUNT 序号或快进边界无法证明时从锚点算。先查桶再取 span，最后裁剪和按 id 去重；跨窗口保留完整 span。W 的对应域须非空且 `span.start < W.endExcl && W.start < span.endExcl`。Apia 2011-12-30 日期页的定时域为空，日期域仍能展示所有覆盖该日的全天事件，包括前一天开始的多日事件。已通过整组校验时，两域都空则 Complete(empty)。
4. 同一快照/时区下，两个完整结果满足 `expand(S,W) = clip(model(S),W)`（model 是数学集合，无需实现无限展开），故窄窗等于裁剪任意包含它的宽窗；窗口并集按域逐段求交、以 id 合并，非连续窗口不能取凸包。不同 id 即使最终 span 完全相同也均应保留。
5. resolve 直接按组和 id 分支判断，先查原槽的排除/撤销与 override，再检查 DTSTART、RDATE 或规则周期成员资格及其 COUNT 序号；不调用 expand 探窗。Single 仅匹配非系列；单独 EXDATE 命中其 DTSTART 仍排除，expand 为空且 resolve(Single)=Absent、count=Exact(0)。哈希表命中均摊 O(1)，含 COUNT/BYSETPOS 的成员证明可扫描前缀，不能承诺任意 RRULE 常数时间；可复用同快照规则序号检查点。count 用同一集合代数，不合计各来源行数；不能把无 UNTIL 的空生成器直接判无限。
6. 候选生成器是惰性无预算序列（周期、候选、成员证明均可分步）。执行器在每次周期推进、BY 候选组合、排名/排除证明、显式日期及覆盖扫描都扣步；嵌套证明共用一个余额，内层不能另起预算。批量排序前按规模预扣并分批检查。默认每次查询共 1,000,000 步、500 ms 线程 CPU（注入 CPU clock，测试用假钟）；先碰 STEPS，再 CPU，零额度不做需收费的操作。定期及返回前检查 CPU。用序列穷尽/时间界、COUNT、UNTIL 或可靠下界越窗证明结束才 Complete。Partial 不进入完整缓存，跨系列合并时收集全部已知原因，共享额度耗尽后仍合并已知组装错误，不泄漏尚待更高版本/排除证明的行。重试扩大预算或后台续算，稳定原因 UNSUPPORTED/INVALID_DATA 只在数据变化后重试。

## D. 资源、快照和模块边界

| 层与落点 | 输入 → 输出 | 责任及边界 |
|---|---|---|
| `storage/SeriesRepository.kt` | 请求范围/身份 → 不可变的日历、资源、必要的 fired 行 | 一次 `db.transaction { tx -> … }` 内读取可见性、颜色、读写权、候选组及组内所有行；按身份查询同样校验可见性。排除 DELETED_LOCAL 和带 deletedAtMs 的失败删除行。冲突中心通过显式资源查询查看待恢复行。退出事务后只操作快照值，无活 Cursor、懒 DAO、跨线程挂起事务。 |
| `ical/IcsEditor.kt`、`series/ResourceNormalizer.kt` | 原文、行、组件序位、资源内 VTIMEZONE → ComponentSpec | 行保留树负责定位和写回；解释数据是索引/组装的共同来源。分离资源单独同步时若尚不知主定义，组装时再绑定二跳。 |
| `series/SeriesAssembler.kt` | 同 key 的完整资源集合、zone → 有序候选、ResolvedSeries 或带原因的不可用组 | 人工选窗不影响选版，按每个 VEVENT 的 UID 分桶，保留无主及同资源例外。组装为纯值变换，失败显式返回 SeriesAssembly.Unavailable；成员证明只发生在后续展开器。 |
| `series/SeriesExpander.kt`、`series/RruleGenerator.kt` | 冻结系列、QueryWindow/id/cap → ExpansionResult / ResolveResult / CountResult | 纯 JVM。先裁候选搜索空间，最后才裁最终输出；仓储汇总可见系列的值和完备性，再同快照附上日历元数据。 |
| `domain/{CalendarProjection,WidgetAgendaProjector,ReminderPlanner}.kt` | 已解析实例、元数据、now/zone → 日栏/挂件行/计划 | 纯投影；排序、跨日拆条和格式化可各异，实例 id、owner 和 effective 一致。消费端只交查询和命令，不再接收解析器或拼 SQL。 |

仓储读写接口与返回值按 B。zone 须由当前操作采样后构造 window 并原样传入。读取时区/数据版本改变废弃在途结果，刷新挂件和提醒；缓存键至少含资源内容版本、可见日历集合、zone 和窗口。完整投影物化后一次发布，不把旧列表与新可见性拼接。隐藏后的缓存须立即失效。

**SQL 超集。** 正确性参照是同事务全扫所有可见存活资源。优化以系列为单位先收集 key，再取组内所有行；每一条在全扫有结果的组必须被选中。候选取并集：DATE 日列相交；可靠绝对 start/end 毫秒相交；全部 floating、RRULE、has_rdate、RID；全部含内嵌其他 VEVENT、无可靠索引、跨资源时区不确定的资源。不能只用 `start_epoch_ms < windowEnd` 限制重复主行。0.7 首版查询和 lookup 均全扫可见存活行（按全部 VEVENT 分组），不启用上述 SQL 负筛；未来启用前须单独证明超集；严禁用 `LIKE '%RDATE:%'` 或只相信主行索引作负判。一个资源含多个 UID、表只索引其中一个时，必须通过全扫并按全部组件分桶；按 id 反查同理。remote upsert 先按日历/href，UID/RID 仅用于已证明对应的本地未绑定资源；两个已绑定不同 href 不能因 RID 相等而覆盖同一 SQLite 行。

**Schema v1→v2。** `storage/Schema.kt` 保留 V1_DDL，新增 Migration(1,2)，同事务增加 `events.has_rdate INTEGER NOT NULL DEFAULT 1`（保守未知），遍历全部原文用折行/参数兼容解析器检查**任一 VEVENT**，明确无值写 0，存在或不可判写 1；同一事务建 `snoozes(alarm_key TEXT PRIMARY KEY, calendar_id TEXT NOT NULL REFERENCES calendars(id) ON DELETE CASCADE, expected_at_s INTEGER NOT NULL, due_at_ms INTEGER NOT NULL)`，v1 既有 fired 原样保留，snoozes 初始为空；创建 `events(calendar_id,uid) WHERE has_rdate=1` 部分索引。新库走同一 0→1→2 链。EventIndex 增加 hasRdate，EventIndex/DefaultIcsEditor/EventDrafts 与展开器共用定时 1 秒兜底（即使查询从 start+500ms 开始仍相交）；insert、applyIndex、同步覆盖、冲突恢复/副本、编辑和导入均在保存原文的事务内计算。迁移异常回滚 DDL、回填和 user_version，保留库再重试；不能清库或降版本。与时区绑定的老索引只有在重算证明可靠后才参与负筛；首版全扫无需阻塞迁移重建其余索引。

## E. 消费及变更契约

| 入口 | 读取、写入及失败语义 |
|---|---|
| CalendarViewModel、CalendarProjection | 月/周/列表共用 AgendaRead；按民用显示日、全天在先、同域 start 升序、同起点 end 降序、最后按 B 的 id 规范序。保留现有同起点跨度长者优先，变更末级稳定键后同步校验 CalendarProjectionTest。定时按 zone 拆显示日，end 落零点不占次日；多日行键是 (day,id)，打开详情仍只传 id。Partial 可展示已证实的行并显示「部分日程尚未载入」，不得据此封死列表翻页或显示无日程。 |
| WidgetAgendaLoader、AgendaRow、AgendaListService | 两个规格从同一七天查询读 effective，全天以 today 对比 endExcl，定时以 now 对比 endExcl。按显示日（进行中的跨日实例取 today）升序、全天在先、同域 start 升序、同域 end 升序排列，最后按 B 的 OccurrenceId 规范序。禁止跨 DateRange/InstantRange 域直接比较端点。行与点击数据在 onDataSetChanged 一起替换为不可变快照，过期位置返回原布局空白并清除点击。模板 fill-in 传完整编码，表头与加号保留既有入口。Partial 不宣称七天空；显示已证实条目及部分加载提示；仅 Partial.retryable 时安排一次 60 秒重试，永久原因等待数据变更。 |
| 稳定行号 | 以 UTF-8 编码的完整 token 取 FNV-1a 64 并清符号位，仅供 ListView 恢复位置。63 位整数不能对所有 id 单射（超过 2⁶³ 个 id 必撞）；要求的是**同一宿主工厂生命期内**稳定且单射的已分配行号。工厂保留 token↔Long 双向表，首次出现的一批 token 按对应 OccurrenceId 的 B 节规范序注册，碰撞从初值 +1 环绕探测未用值，行移出窗口也保留分配直到 onDestroy。恢复工厂后重新分配，碰撞时至多丢滚动锚点；路由始终可逆。不能把行号当反查数据库的键。 |
| Routes、CalWidgetNavHost、WidgetEventDetailActivity | 新详情路由 `detail-v1/{token}`，新 Intent 带 token；保存状态也是同一编码。先 decode 后 lookup。Found 只读展示 effective、span、owner 日历/同步状态；Absent 显示「该日程实例已不存在」，非法/歧义旧链接显示「链接已过期」，Indeterminate 显示暂不能确认、保留重试。行冲突/错误恢复入口用资源 id（含旧 conflict=true），不能假造普通实例。 |
| EventDetailViewModel、EventDetailContent | 移除 findBySeriesIdentity、探窗、parsed.rrule/seriesStart 推断。可写的 Single 显示普通删除二次确认，Recurring 有主显示「仅删除本次／删除整个系列」。无主的例外说明无主系列，允许仅删除可定位的该槽组件，禁整系列编辑；普通编辑只对明确的主行开放，覆盖实例的编辑按钮传 master.event.id，系列编辑注明作用范围。只读/隐藏/冲突/未决按既有权限或恢复路径处理。 |
| ReminderScheduler、ReminderReceiver | 触发窗为未来 14 天并保留 60 分钟迟到宽限。候选实例窗须覆盖提前量，全天 dayOffset=-1 时 dates.endExcl 至少 today+15；最终用 triggerAt 裁剪，不能再按实例起点截回 14 天；取同批可见行与 fired，DISPLAY 的绝对触发或相对 START（定时非正，全天带符号墙钟偏移），其他原样保留。全天相对触发先按日偏移与当日钟点求当地时刻，才转 Instant；此转换专用于闹钟。按 triggerAt、完整提醒键排序，单链只预约最近一次；相同时刻各自可触发。 |

**提醒身份。** `AlarmId(occurrenceId: OccurrenceId, index: Int, trigger: AlarmSpec)`，键为 `a1.<base64url(ASCII occurrenceToken)>.<index>.<a|r>.<seconds>`，绝对值为 epochSecond，相对值为有符号偏移秒；同文法规范整数。完整键既区分两个相同偏移的 VALARM，也区分两个不同绝对时刻。预约另带 `expectedTriggerAt`，以便改期、换区时重验。Single 改期而触发规格未变时，已发过的旧计划不能压掉新到期的计划，故实际 fired 的唯一主键为 `f1.<base64url(alarmKey)>.<expectedEpochSecond>`。通知使用 tag=alarmKey、固定整数 id；同一触发器的正常通知与稍后提醒复用 tag，不同触发器可并存。内容 Intent 的 data 带完整 occurrenceToken，动作 Intent 的不同 action/data 带完整 alarmKey、原到期秒；snooze-fire 另带本次稍后到期时间。extras 不参与 PendingIntent 等价，不能只在那里区分。固定 REQ_NEXT 仅标识链头，更新时替换载荷。

通知前在同次读快照 lookup，检查日历可见、有效组件仍含同一 index/规格、重算 triggerAt 等于原预约、确已到期、宽限及 fired。Snooze 入口也重验，记录已约的 10 分钟到期，触发时重验原闹钟规格、原到期、稍后预约及当前到期；新版预约以原 fired 为前提，旧动作迁入的预约使用下段专属凭证，不能阻止这次合法 Snooze。稍后投递以 (alarmKey, 原到期, 稍后到期) 去重；重复点击相同通知替换旧预约。SnoozeRepository.replace 返回旧元组，按旧 dueAtMs 构造原 PendingIntent 并取消，再按新元组设闹钟；延迟到达的旧广播须与库内完整元组匹配。BootAndTimeReceiver 经 ReminderScheduler 重排链头及所有有效 snoozes，过期或失效的记录逐条核验清理。旧广播缺稍后记录按下段兼容。接收、写 fired、续链串行，通知用同 tag 幂等替换；notify 成功后记 fired，崩溃重投只更新该通知。过早或计划改变则重排；Absent 只跳过该项；Indeterminate(STEPS/CPU) 或 Partial.retryable 才安排 60 秒重试，纯永久原因等数据变更再算，不删除 fired，不据空表取消整条链。隐藏立即取消该日历可识别的稍后预约与通知。精确闹钟受限沿用尽力而为降级。

**旧入口的只读适配。** Routes.detail、挂件/提醒 extras 的五个旧字段依次是 eventId、occurrenceStart（毫秒）、allDayDate（epochDay）、targetStart、targetDate。统一交给 B 的 resolveLegacy(ref, zone, budget)。先按旧 row id 定位**当下可见**的组；DATE 身份优先于旧的冗余午夜毫秒；定时按原始瞬时生成 ExactInstant/可证明的 FloatingWall 候选，分离行还可从自身 RID 生成。两个 target 字段仅用于校验/缩窄旧候选。对历史 occurrenceStart 同时取原槽候选及同组最终起点精确匹配候选，验证 owner，再按 id 去重；并集恰一才可打开实例，预算不足不得当作唯一。Single 可由仅 eventId 确认。仅 eventId 的系列主行打开只读资源概要，不默认指向首例。不得用最近时间、同标题、宽窗中的第一行猜测；来源丢失、旧 floating 缺原时区且映射有歧义则过期。预算不足返回暂不能确认。每个新生成的链接/通知/Intent 只写新版；旧适配器不批量改写数据库。

**旧 fired 与广播（只读）。** 从该行对应的可见组解释旧五字段；旧起点可指原槽或最终起点，先分别找候选再取**并集**（跳日午夜枚举所有相符民用日）。按已有目标字段核验，从两代可能的解释产生所有合法的 (OccurrenceId, DisplayAlarm) 对，去重后基数恰为 1 才认定旧键已投递。相同起点的多实例、相同分钟的多 VALARM、未知旧时区或证明未完成均不得压掉新提醒。最终起点单独命中也是有效候选。

| 旧数据或动作 | 读兼容及升级行为 |
|---|---|
| 0.6.6 已发布 fired | `eventId\|Instant.toString()\|minutes或abs` 的瞬时按上述并集匹配。全天 BeforeStart 的分钟为 `-offset.toMinutes()`，正数表示午夜前；旧到期为当地午夜瞬时减固定分钟（PT9H → −540）。 |
| 0.6.7 候选 fired | `eventId\|LocalDate或Instant.toString()\|minutes或abs` 仅按原槽编码匹配。全天 AllDayAt 先以 dayOffset 和当地钟点算 localAt，再取午夜到 localAt 的实际经过分钟；正数表示午夜后（普通日 09:00 → +540，跨 DST 按当地日历计算）。键形重叠时两代均尝试，不能由正负号猜版本。 |
| 旧键时间守卫 | 比对旧算法推得的到期与 fired_at_ms；相对键须在该代可能的投递宽限内。旧 `\|abs` 缺少触发时刻，即使只有一个绝对 VALARM，也必须满足 `fired_at_ms >= expectedTriggerAt.toEpochMilli() - 60_000L` 且在迟到宽限内才可命中。旧 08:00 已发、新触发改为 08:50 的记录不得压制新计划。 |
| ACTION_FIRE | 从 resolveLegacy 的 Found.detail 取得实例和同快照 fired 证据，校验可见性、唯一实例/触发器、携带的 EXTRA_KEY/EXTRA_MINUTES 和到期，再按新版 fired 处理；不明则重排。升级接管 REQ_NEXT，历史 fired 按原保留期清理。 |
| ACTION_SNOOZE | 旧载荷无 EXTRA_KEY、EXTRA_MINUTES 或预期到期；解五字段、要求唯一 Found 且可见。当前恰一条 DISPLAY 触发器时由其重建 AlarmId 和当前原到期，写入 10 分钟预约并撤旧通知（此旧动作以独立迁移凭证代替原 fired：同事务写入 fired 表 `legacy-snooze.<base64url(alarmKey)>.<expectedAtS>.<dueAtMs>`，仅供对应预约重启重验，不压制正常提醒）。多触发器只撤能确认的旧通知，提示以新通知为准。 |
| ACTION_SNOOZE_FIRE | 即使没有 snoozes 行，旧广播亦从 resolveLegacy 的 Found.detail 获取实例与同快照 fired 证据，唯一 Found、可见且当前仍有 DISPLAY 时，用当前 effective 和新版内容 Intent 补发一次，不选择或标记某一 VALARM 已发。用旧广播 action、身份及在途载荷的独立兼容投递键在 fired 表去重，重投同 tag；无法定位或已失效则跳过并重排。 |
| 撤旧通知 | 已发布通知按可确认的旧整数 id；候选通知同时用旧 tag（eventId 加 day:epochDay 或原毫秒）和旧 id。仅 E 所述历史比较可将全天转旧当地午夜。 |

**写事务和 outbox。** 命令为 `deleteSingle(Single)`、`deleteThis(Recurring)`、`deleteSeries(SeriesKey)`，携带详情快照的版本预期（参与资源的 row id、内容/ETag、删除/冲突状态）。事务内重查日历显隐/可写、组内全量当前行、原 slot、胜者和权限；版本/归属已变则提示刷新再确认。已证实该槽不存在时重试 deleteThis 返回 AlreadyAbsent，无任何新写入；Indeterminate 返回可重试/无法处理，整笔无副作用。不得用最终跨度推导 EXDATE。

| 目标 | 同一事务的资源操作 |
|---|---|
| Single / 整系列 | deleteSingle 清除全组该 UID 所有非 RID 主版本（含落选副本），防止重新当选；整系列处理该组所有主与分离版本。只删除资源内目标组件，若尚有其他 VEVENT 则 UPDATE 原资源，最后一项移除才 DELETE。若原 events.uid 已无组件，以剩余源序首个合法 VEVENT 的 UID 重选 events.uid，并据剩余原文重算全部 EventIndex（含 hasRdate）；无可合法索引者整笔拒绝。保留未知属性和其他 UID。 |
| 有主的 Recurring | 在胜出主组件外科追加已规范化 EXDATE：CivilDate 写 VALUE=DATE，FloatingWall 写无 Z 无 TZID 墙钟，ExactInstant 写 UTC 秒（含回拨第二次）。先按编译谓词查重；同一资源内移除目标 RID 所有版本，包括落选副本。对每个其他含此槽的可写资源也逐组件清理，无剩余 VEVENT 时走资源删除。组中存在重复主版本时，同样保证任何可能重新当选的主均抑制该槽。 |
| 无主或不可写 | 无主仅移除准确命中 RID 的全部版本，不造主或 EXDATE。任一必改资源只读、冲突、版本不明、原槽不能无损表达则整笔拒绝；不产生部分删除。 |
| 事务提交和网络 | 每个变更资源只合并一条原有 CREATE/UPDATE/MOVE/DELETE outbox；NEW_LOCAL 的最后组件未上传则撤销 CREATE；有 href 时按原 href/ETag 条件请求，保留 MOVE 双步与 412 冲突恢复。不同资源的 HTTP 请求无法跨资源原子提交，主 EXDATE 的推送优先于分离删除；中途失败保留未确认 outbox，重试按 ETag/现存资源幂等对账。所有本地原文、索引、outbox 一起提交后再通知投影与重排。 |

`DefaultSyncEngine.pushOutbox` 对已到期操作按 (是否 DELETE、created_at_ms、id) 升序，CREATE/UPDATE/MOVE 先于 DELETE。合并操作保留的旧 created_at_ms 只在同级内排序。发分离 DELETE 前重新读取同 (calendarId,uid) 全组主资源及其 outbox（含未到期行）；主 EXDATE 的 PUT/MOVE 尚未确认、主行退避、冲突或错误 UPDATE 均阻塞该 DELETE，保留队列，独立组可继续。判组用待删资源保留的原 ICS 各 UID 及全组主组件，不能只看 events.uid、due 列表或一次加载的成功状态。多 UID 资源对所有受影响组都满足条件后才可删。主 PUT 503/412 的本轮、重启及下轮均重验；仅删本次且存在主资源时，须确认远端主已抑制原槽（冲突恢复后也须验证）再放行。无主删除没有主依赖；整组删除需先确认同组主资源的移除，再发分离 DELETE，同为 DELETE 时优先主资源。

## F. Neon 验证矩阵

测试从原始 ICS 或 sqlite-jdbc 行经生产入口取结果。断言按 id 对齐 `(id,span,owner.id/index,master.id/index,effective 含有序 alarms,completeness)`，不只比较条数或时间。下表均为固定套件名，每套至少一个实际执行的用例，F1–F9 对应评审九条不变量。

| 项 | 套件（除注明外均在 :core） | 可复核断言 |
|---|---|---|
| F1 双域 | TemporalDomainTest | Apia 12-29 连续三全天给出 29/30/31 三个 id；30 日页含跨过 30 日的多日事件、定时域为空；普通双空窗无结果，结束日恰等于窗起时不重叠。 另验 São Paulo 2018-11-04 午夜跳至 01:00、午夜回拨有两个 00:00（以 America/Havana 选有双偏移的日期）；仅日期域或仅瞬时域非空时只返回相应类型。 |
| F2 身份 | OccurrenceIdCodecTest、OccurrenceConsumerTest（:app） | 任意合法 id 往返相等、不同分支/分隔符/中文 UID 无碰撞；非法别名拒绝。主和改型例外共用原 id；Single 从月/列表/两个挂件、旧链接及通知打开都弹普通删除。强制摘要恒为零验证同一工厂重排/移出再加入后行号稳定、全 token 能点中正确目标。 跨日历同 UID 同槽同 span 各自可点、删除隔离；拒绝 `o1.Yx.dQ.s` 的非零尾位、0000/10000 年和非零纳秒；折行及转义 UID 往返。仅 eventId 的系列主行打开只读概要，Apia 无日期的歧义午夜过期，耗尽预算显示未决。 |
| F3 裁剪 | ExpansionPropertyTest | 在两个包含关系窗口和两段不连续窗口比较完整结果与数学裁剪；两个槽互换/移到同一时刻、原槽距目标超过 400 天、跨窗长时长、窗口外浮动排除都命中正确 owner。 反向查 EXDATE、胜出取消、规则缺口、超 COUNT/UNTIL、Single/Recurring 错分支均 Absent，窗外存活覆盖 Found。任一 RID 带非空 ridRange 即整组未决。以低版 RANGE=THISANDFUTURE 和同槽更高版无 RANGE 覆盖为反例，断言 expand 空 items + Partial(setOf(UNSUPPORTED))，lookup 为 Indeterminate(UNSUPPORTED)。 |
| F4 集合 | OracleDifferentialTest、RecurrenceGoldenTest | 独立解出 COUNT、UNTIL 等号、BYSETPOS、RDATE 增项和同位去重、取消与高版覆盖。洗牌资源/列表和 EXDATE/RDATE 次序，不改组件的源 index，序列化结果逐字节相同。对真正重排原文组件且完全同分的测试按新 index 重新定胜者。 五级决胜键分别固定其他高位只改变一层：缺 SEQUENCE、非法/缺 DTSTAMP、分离优先、href/本地 UUID 字节序、同资源组件 index。高版取消/重开和坏胜者各验；DTSTART 晚于 UNTIL、跳时墙钟排序、单独 EXDATE 对 Single、规则白名单各禁项与越年各验。纽约浮动 EXDATE/RID 与同字面 Z 增项只影响主时区槽。 |
| F5 时区 | ResourceZoneResolverTest | 两个资源的自定义 X/T 分别为 +02、−05，索引、Single、RID、VALARM 均用自己解析结果；只缺声明者可从唯一主回退，第三个例外不能污染，未知 UTC。切设备区 floating id 相同而 span 改变；闰秒 :60 与 :59 规范值相同。 本地损坏声明阻断二跳且 UTC 兜底、两资源各含主则禁二跳。复用同一 repository/discovery/sync 实例运行中换 zoneProvider，检查下次操作采新值；绝对主、全天主跨型、浮动主绝对引用的 id 不漂移，浮动主的日排除按两种槽分别验证。 |
| F6 预算 | ExpansionBudgetTest | 对同一输入用无限实用额度和阶梯 maxSteps/假 CPU 钟比较；complete=true 完全相同，Partial 是正确子集。强制在成员检查、空周期、BY 候选和覆盖扫描中耗尽，lookup 不报已删除、count 不给 Exact，UI/提醒不误取消。 分别令 maxSteps=0 或 maxCpuMillis=0，有效组的空窗 Complete，其余需收费的查询返回相应原因；双零优先 STEPS。覆盖扫描未完成不得泄漏其遮盖的基槽。UNSUPPORTED 与 STEPS 聚合为两原因，安排一次 60 秒重试，剩下永久原因后停止。 |
| F7 归属 | EffectiveOccurrenceTest、ReminderIdentityTest（:app） | 同 RID 两份同起点、不同 summary/description/location/alarms/DTSTAMP 的资源，所有入口四字段均来自同一胜者；两个绝对触发、两个相同偏移的 VALARM 的通知/稍后/去重键各异；预算充足时每条 expand 结果等于 resolve(id).Found。 Single 改期复用同一闹钟规格仍以新到期投递；全天跨 DST/前一日 09:00、14 天末端边界；回放 −540/+540、08:00 已发后改 08:50 的 abs、原槽/最终起点两解的歧义。旧 Snooze 两动作无键无分钟；双击替换旧闹钟、重启恢复预约、隐藏清通知及 Snooze。 |
| F8 写入 | OccurrenceMutationStateTest | 任一选中实例删除后，全模型恰差此 id；重复命令原文、SEQUENCE、outbox 不再变化；EXDATE/CANCELLED 反查为 Absent。部分资源写入后注入异常，全库回到原状态；插入同步换版或只读后旧命令无写入。 多 UID 删索引主得 UPDATE、重选 uid，其他组仍可投影；重复主版本 deleteSingle/deleteThis 不复活；无主仅移除槽。先入队的分离 UPDATE 合并 DELETE，主 EXDATE PUT 成功前无 DELETE；主 503/412、退避与重启继续阻塞，成功后再删。 |
| F9 快照 | SchemaMigrationTest、SeriesSnapshotTest | 真 v1 库包含 folded RDATE、分离/内嵌、floating、坏行和待推操作；v2 回填及索引正确，升级中断重开可重试。两连接在读取主行与例外之间提交改版/隐藏，只能看见完整旧或完整新视图。 v2 snoozes 空表、外键级联、迁移失败重开回滚，旧 fired 原样；不同 href 同 RID 的 remote upsert 不互覆，隐藏立即失效。首版直接核对折行、多 UID、坏行的回填和索引定义，逐组与预置期望比对；日后启用 SQL 粗筛须再做与全扫的独立差分。 |

**独立 oracle。** `core/src/test/kotlin/cn/vectory/calwidget/core/series/oracle/` 维护小型朴素解释器（枚举核心约 120 行，夹具、解析和断言另计）。以独立带类型测试输入生成 ICS 喂生产解析器；oracle 直接消费原输入，在有界时间线上 DAILY/WEEKLY/MONTHLY/YEARLY 按日枚举；仅子日频率在短视界按秒/分/小时步进，逐周期收齐候选后按集合规则排名，再对整个小宇宙加 RDATE、覆盖、排除，最后裁窗。不得调用生产 normalizer、slot 转换、RRULE、成员判定或裁剪代码。每个样本显式界定可穷尽的起止和例外原/终位置；超界无穷规则用有证明的测试边界，不能把 oracle 截断当作全集。固定种子至少 5,000 组性质组合，其中至少 2,000 组逐元组差分；秒级集中于小周期，另设多年黄金向量。失败打印种子、最小 ICS、zone 和窗口。

**黄金语料。** `core/src/test/resources/recurrence/0.7/` 签入 ICS + JSON（明确期望 slot/span/owner/alarm/complete）、生成器来源与版本。常用 RFC 规则可在开发机离线用 dateutil 独立生成并人工核对；CalWidget 兼容策略用人工列举的显式向量（不让 dateutil 决定浮动引用的域、闰秒、取消和跳日策略）。构建和测试无 Python 包依赖。含 WKST 跨年、负序数 BYDAY、BYWEEKNO、回拨两个瞬时、跳分/跳日、无主、混合 PERIOD/跨型及旧键。

**端到端状态机。** sol 3 在 OccurrenceMutationStateTest 使用 sqlite-jdbc、假时钟和 MockWebServer 验证以下顺序：建库/拉取 → 月、周、列表及挂件模型获取 token → 点击详情 → 计划/到期 → Snooze → 仅删本次 → outbox 条件请求 → 重读服务器 ICS 并重新同步。每步检查 F1–F9 中相关断言；操作生成器交错隐藏/恢复、换区、升级、调序覆盖、412、重复广播与重试。按种子复现并用删除操作段、缩小时间差和组件数缩减失败串。sol 4 的 App 单测用相同向量驱动真实路由/Intent 适配与详情确认选择，core oracle 不依赖 Android。旧测试保留等效覆盖；仅对已在本设计明确更改的契约更新期望并附反例。

## G. 合并顺序与回退

下表按依赖顺序合并，以每一阶段整组为验证单位。每行除专项命令外均执行 `./gradlew :core:test :app:testDebugUnitTest :app:assembleDebug :app:lintDebug :app:compileDebugAndroidTestKotlin` 并记录 `git status --porcelain`。保持 0.6.7 未提交候选原样作只读对照（APK SHA-256 `5b99f47b5ac50519fe2c1fbae7234dec398fb6c2bf57cdbf666840efaaa64abb`、当时 666 tests）；包含未跟踪文件，不能仅以 HEAD 代替该样本。变更在独立实施副本推进；差分以 oracle 判正确，候选不作真值。

| 阶段 | 交付与兼容 | 风险、回退点、专项验收命令 |
|---|---|---|
| Stage 0 契约冻结与骨架 | sol 1 交 B 的 series/ical 增量接口、Rrule 解析校验和无查询组装签名；sol 3 交 B 的 storage/domain 声明。sol 2 保留无参展开入口并同步适配既有算法草稿；sol 5 同步迁移已有夹具到新签名。Stage 0 可在隔离实施副本只合入骨架；对已放在同一源码集的草稿，破坏签名的切换与实现、夹具和对应新期望一次合入，禁止以禁用测试来制造阶段绿灯。测试用默认体不得连接生产 V2 写路径。 | Neon 核对 B/C 后再重启已暂停的 sol 2/3/4 实现；先完成 Stage 0 接口交接，再分别开发。骨架仅做增量接入，旧 app 调用可编译，开发门禁含 androidTest 编译。 |
| 1 值模型与组件 | sol 1 完成纯组装、codec、资源归一化与组件级写原文。sol 5 并行保留并修订 oracle/黄金与脚本失败夹具。 | 时区/序位误绑可撤新入口；`./gradlew :core:test --tests '*OccurrenceIdCodecTest' --tests '*ResourceZoneResolverTest'`。 |
| 2 纯算法与独立参照 | sol 2 交展开、反查、计数及预算，sol 5 用独立 oracle 交叉证伪，接通性质、差分与黄金三套测试；暂不接 Android。 | 快进和预算失败先退无快进实现，保留显式 Partial；`./gradlew :core:test --tests '*Expansion*Test' --tests '*OracleDifferentialTest' --tests '*RecurrenceGoldenTest'`。 |
| 3 仓储与写入 | sol 3 实现 v2、快照、写/outbox 和投影器 V2 重载，保留各旧签名；sol 4 以 Stage 0 接口/测试假仓储并行开发。 | 回退读路径使用兼容 v2 的上一接口，已升级设备不降 schema；`./gradlew :core:test --tests '*SchemaMigrationTest' --tests '*SeriesSnapshotTest' --tests '*OccurrenceMutationStateTest'`。 |
| 4 一次切换消费者 | sol 4 迁移 app/src/androidTest（尤其 AgendaJumpTest、CalendarInteractionsTest），同一候选中切月周列表、两个挂件、详情/删除、提醒、路由及包升级接管；旧格式只读。 | 混合 id 风险由 adapter 测试拦截；若回退用仍懂 v2 token/表的前向修复包并重排，不覆盖安装旧数据库程序；`./gradlew :app:testDebugUnitTest --tests '*OccurrenceConsumerTest' --tests '*ReminderIdentityTest'`。 |
| 5 清理和门禁 | sol 3 先迁移 ProjectionsTest/FakeIcsEditor 并移除已无调用的旧仓储/投影重载；sol 2 再清除旧 EventSchedule/重复展开器，迁移其测试到公开入口。先核对 main/test/androidTest 全部引用；同批跑 androidTest 编译；保留旧解码器/冲突资源入口。sol 5 启用固定套件校验，完成 I。 | 门禁抽离可独立回退到原脚本并保留固定套件检查；I.5 的非零用例 Python 自测、`./gradlew -p build-logic test`，再执行 I 的候选流程。 |

## H. 五个 sol 的写权限与交接

文件根简写 `core/`、`app/` 在本表分别指对应模块的 `src/main/kotlin/cn/vectory/calwidget/core/`、`src/main/kotlin/cn/vectory/calwidget/`。测试镜像同一包路径，由套件所有者独占。共同入口只由表中所有者修改，下游以测试向量提出变更。

| 所有者 | 独占文件、产物 | 依赖、冻结点和验收 |
|---|---|---|
| sol 1 值与解释 | core/series 下 TemporalDomain、OccurrenceIdCodec、ComponentSpec、ResourceNormalizer、SeriesAssembler、ResolvedSeries 和公开引擎契约；core/ical 下 IcsDateTime、IcsEditor、DefaultIcsEditor、IcsSemantic、Rrule.kt（含 UNTIL 闰秒/规则校验）、解析模型与时区文件。 | 先交 B 的签名与 source-index/缺主 fixture，并冻结 codec 样例。独立交付 compile(E, masterZone) 及无参组装器；F1、F2 的 core 部分、F5、F7 core。 |
| sol 2 递推与反查 | core/series 下 RruleGenerator、DefaultSeriesExpander、SlotMembership、BudgetGuard；core/ical 的旧 Recurrence/DefaultRecurrenceExpander/EventSchedule 的最终移除及原展开器测试迁移。 | Stage 0 接收 Rrule 校验和 B 签名；成员查询/生成/计步均只属执行器，阶段 2 对接 assembler；独占 ExpansionBudgetTest 和稀疏 COUNT/快进回归。 |
| sol 3 持久化与纯投影 | core/storage、必要的 core/model、core/sync 资源操作、core/domain 三个投影器，core/caldav/DefaultCalendarDiscovery、app/data/db（如需）；数据库迁移、删除/outbox、SeriesRepository、core/domain/AlarmIdCodec、FiredKeyCodec 与 core/storage/SnoozeRepository、fired/snooze 存取。 | Stage 0 先冻结读写/codec/投影接口。EventRepository、EventDrafts、DefaultSyncEngine、DefaultCalendarDiscovery 逐操作采样 zoneProvider 或从上游透传 zone；进入阶段 3 前可先测 v1→v2；按 D/E 冻结查询、写命令、投影输出与提醒键；阶段 3 接 sol 2。持有 SchemaMigrationTest、SeriesSnapshotTest、OccurrenceMutationStateTest（含 sqlite-jdbc/MockWebServer E2E 状态机）。 |
| sol 4 Android 消费 | app 除 app/data/db 的相关源文件、资源与 app 单测及 androidTest，包括 DI、Routes/NavHost、日历/详情、AgendaRow/ListService、Scheduler/Receiver 和旧适配器。 | AppModule 提供动态 zoneProvider；FullEditorViewModel、QuickCreateViewModel、WidgetReceivers 每次操作采样，BootAndTimeReceiver 重排，CalendarManagementViewModel 隐藏时使挂件/缓存/通知/snooze 失效。使用 D/E 固定返回值作假仓储先写消费者测试，待 sol 3 交接口后一次切换所有正常入口；F2/F7 app 套件和旧广播回放。 |
| sol 5 独立验证与发版门禁 | core 测试下独立 oracle 包、ExpansionPropertyTest、OracleDifferentialTest、RecurrenceGoldenTest、黄金资源，scripts/verify_release_gate.py、test_verify_release_gate.py、release_build.sh 校验调用点。 | 从 A–C 独立编期望，阶段 2 与 sol 2 差分；阶段 1 即可造门禁失败夹具，阶段 5 启用固定套件清单。不得因差分失败自行改生产算法或放宽预期。 |

**Stage 0 返工清单。** 以下三方同步迁移已有实现、样本和断言，在本阶段交接时核对，阶段 2 再执行生产差分。

sol 1 已交旧版 `SeriesAssembler(baseSlotQuery: BaseSlotQuery)`，需返工：移除构造依赖、assemble/assembleGroup 的 charge/spend 及 SlotTranslation 的成员探查；按 C 共用无设备区引用转换、区分两种日排除；仅把存活 RID 胜者写入 overrides，取消胜者只写 cancelledSlots；在选版前扫描所有 ridRange，补坏胜者和年域检查。ResourceNormalizer 将单组件的多条不同 RRULE 归为 UNSUPPORTED，保留其来源；SeriesAssembler 选出非取消胜出主后接入 C 的统一校验，落选主的规则错误不使整组失败。Completeness.Partial 改为 Partial(val reasons: Set<StopReason>)，补 Partial.retryable 和 ExpansionResult.reasons，按 B 汇总非空原因集。DefaultIcsEditor 计算 EventIndex 时补定时 1 秒兜底及 hasRdate（整份资源，见 D）。移除公开 StopReason.CAP，sol 2 将内部 count 触顶控制直接转 AtLeast，按 B 区分数学无界与域溢出。保留 ComponentRef/source index、Ready.originalSlots、资源级 resolver、codec 和显式 zone 重载。BaseSeries/BaseMembership 如仍供执行使用，Stage 0 由 sol 2 接入其内部文件；从组装层删除 BaseSlotQuery 时同步移除 SlotMembership 的 implements 及已有 fixture 回调，不留双向依赖。各 sol 的 core.series 辅助夹具分别用 SeriesAssemblyFixtures、ExpanderFixtures、OracleFixtures 前缀。

sol 2 在 DefaultSeriesExpander 三入口接入同一 RRULE 校验，包括手工构造系列；修订 SlotMembershipTest 的 BYHOUR、COUNT+UNTIL，断言 UNSUPPORTED 且不能命中 DTSTART/RDATE；修订 RecurrenceFastForwardTest 的 DTSTART>UNTIL，规则部分连 DTSTART 一并为空，独立 RDATE 仍按 C 处理。

sol 5 已写 ExpansionPropertyTest、OracleDifferentialTest、RecurrenceGoldenTest 及独立 oracle。保留 `DefaultSeriesExpander()`、expand/resolve/count、测试规模、种子和逐元组比较。Stage 0 把共享 TestSeries 的组装改为 `SeriesAssembler().assemble(events, zone)`，去掉构造裸系列反查的回调，改用 `Partial(setOf(reason))`；黄金比较 `actual.reasons` 与完整期望集合（单原因旧 JSON 映为单元素，Complete 映空集）。OracleSamples.kt 保持 SAMPLE_SEED 和 5,000 组性质／2,000 组差分规模，互斥生成 COUNT 与 UNTIL，仅在专门的 UNSUPPORTED 反例测试中保留并用的输入。部分样本让同槽取消组件的 SEQUENCE 高于活动覆盖，另保留低版取消以验重开。EnumerationOracle 对 DTSTART 同样应用 withinUntil，桶内先按 C 的完整全序选胜者，再判断 cancelled。修订性质测试“所有取消均 Absent”的旧断言，仅胜出取消/EXDATE 可作此断言。手列替换 floating-exdate-system-candidate、tombstone-suppresses-higher-sequence、count-until-exdate-rdate 的旧预期，保留原输入，并增加独立 COUNT、UNTIL 正例；旧展开器纽约浮动 14:00 与浮动主配绝对 RID 的旧期望同样附反例迁移。不得从生产输出抄录真值。

**实现阶段必须证明**

- sol 2 用 F4/F6 覆盖预算计步和年域的边界。BudgetGuard 及调用方在构造越界值、换算步数溢出前显式抛 EvaluationStopped(INVALID_DATA)，由执行入口转为未决结果，不能让 IllegalArgumentException 穿透。
- sol 1 对 Rrule.kt 逐项核对 BYDAY 序数 ±1..53、零和越界为 INVALID_DATA，未知键（含 X-*）、重复键和未知 FREQ 为 UNSUPPORTED。sol 2 以切换设备时区的同一全天向量证明 RruleGenerator 解释跨型 UNTIL 只取 C 定义的来源日期，不使用 systemZone。
- sol 3 以 F8 回放主 PUT 收到 412 后用户选择「保留远端」。重新读取远端主，若未能证明它抑制原槽，保留分离 DELETE 的阻塞和 outbox，并给出可追踪的组、原槽及阻塞原因诊断。重启后同样重验，只有证实抑制才放行，其他独立组可继续。
- sol 5 给 verify_release_gate.py 增加非目标任务行 FAILED 的失败夹具，两份日志分别校验。以 I.2–I.8 核对 release_build.sh 的两个 Gradle 调用均带 --no-configuration-cache、构建前清空 apk/release/、自测要求 testsRun >= 1 且成功、--allow-dirty 的无秘密构建输入清单，以及 --publish-only 对待推 release-version-history.txt 与 tag/manifest 的复核；各缺失或不一致情形须有失败证据。

sol 2/3/4 已暂停；现存草稿不代表阶段验收通过。Stage 0 前不以旧 B 章继续实现。sol 3/4 用各自测试目录 fixture，不新增同名生产 stub。Stage 4 全部入口与 androidTest 迁移后才按 G5 清理旧 API；旧格式解码器保留。

## I. 发布门禁与真机验收

**威胁模型。** 防范受信本机、受信源码下的工程失误：拿到旧 XML、Gradle 从缓存取结果或任务被跳过、漏跑 included build、用例失败/全跳过、lint Error/Fatal、阻断清单损坏、fallback 版本及拿错 APK。校验器不承担抵抗恶意构建作者、伪造任务日志/XML、失陷 keystore 或被篡改工具链的证明责任。候选哈希绑定被验收的字节；签名证书、版本、ABI、来源树和发布授权仍各自校验。

1. `scripts/release_build.sh` 保持唯一入口，负责 main/干净树、互斥模式、版本单调性、CHANGELOG、pass/keytool 指纹钉定、独立源码检出、Gradle 调度、APK 断言、hash、归档/tag 和发布事务。不得手工发 tag、上传或写版本历史。保留所有模式的阻断清单检查，以及 publish 时对待推提交的再次检查。
2. 抽取 `python3 scripts/verify_release_gate.py blockers <file>` 与 `… reports --root <build-root> --main-log <log> --included-log <log> --summary <file>`。仅用 Python 标准库，成功返回 0，失败非零并指出任务/文件/套件。blockers 接收活动树或从待推提交取出的原始内容文件；缺失、非 UTF-8、NUL、除空行/注释外任一行都 fail-closed。shell 预清三组测试结果、lint XML 和 app/build/outputs/apk/release/ 全目录，按执行分别保存本次日志与退出码；任一构建非零立即失败。正式校验器从固定相对目录取证，不递归混入别的构建。
3. 主调用固定 `./gradlew --no-configuration-cache --no-build-cache --rerun-tasks --console=plain :core:test :app:testDebugUnitTest :app:assembleRelease :app:lintDebug`，另起 `./gradlew --no-configuration-cache --no-build-cache --rerun-tasks --console=plain -p build-logic test`。按各自日志核对四个完整任务路径与 included build 的 `:test` 均实际执行，拒绝 UP-TO-DATE、FROM-CACHE、NO-SOURCE、SKIPPED；主、included 两份日志各自必须含 BUILD SUCCESSFUL，任一 BUILD FAILED 或 FAILED 任务行即失败，不能跨日志借 :test。开发阶段另验 :app:assembleDebug 与 :app:compileDebugAndroidTestKotlin。
4. 解析 `core/build/test-results/test`、`app/build/test-results/testDebugUnitTest`、`build-logic/build/test-results/test` JUnit XML 与 `app/build/reports/lint-results-debug.xml`，保留现有结构、计数一致、非空、失败/错误/整套跳过及 lint severity 审计；Fatal/Error 阻断，Warning 计入摘要。模块内按固定完整类名校验 F 表列出的每套真实非跳过用例（TemporalDomain/OccurrenceIdCodec/ExpansionProperty/OracleDifferential/RecurrenceGolden/ResourceZoneResolver/ExpansionBudget/EffectiveOccurrence 在 core.series 包，存储三套在 core.storage，OccurrenceConsumer 在 app 的 ui.detail，ReminderIdentity 在 reminder；包均接项目既有前缀），included build 的 CalwJvmLibraryConventionTest 同样必需。按表命名含 Test 后缀。测试总数仅作证据。
5. `scripts/test_verify_release_gate.py` 用临时目录实跑命令，覆盖三模块全绿、缺报告、错构建日志、仅有旧文件而无执行记录、任务各跳过态、业务套件漏跑/全跳过、错误 XML/计数、lint 各级、阻断清单缺失/有效行/NUL/编码错误与注释。脚本在候选构建前用 unittest loader 发现 test_verify_release_gate.py 并执行 TextTestRunner，须 result.testsRun >= 1 且 result.wasSuccessful()，否则非零退出（含命名错误、零用例）；加入双日志失败/缺结束标记、零发现、旧 APK 残留的失败夹具，APK 步骤仍从实际 manifest 校验请求版本、包、证书与 arm64-v8a；禁止 fallback 0.1.0/100。摘要记录模块实际/跳过数、lint、源码标识及 APK SHA-256，不含凭据。
6. Neon 按 F1–F9、D/E 写读路径与脚本失败夹具逐项给 PASS 或附最小反例。先整理 0.7.0 CHANGELOG；从实施树经 `scripts/release_build.sh 0.7.0 --allow-dirty` 生成候选，仅验证。release_build.sh 在 --allow-dirty 构建前按实际构建输入自动生成相对路径、内容 SHA-256 及增删状态清单（含未跟踪源码），写入 `$EVIDENCE_DIR`；枚举时排除任意层 `local.properties`、`*.keystore`、`*.jks`、`.signing/` 以及凭据、构建产物和证据目录自身，不复制文件内容。清单与候选 SHA-256、门禁摘要一同留存；发布复审沿用现有独立 A/B/C 流程并要求 Neon 对该候选整体通过。任何实现变化或验收失败均重建、登记新哈希、重审重验。
7. 用户在已确认序列号的 HyperOS 4 手机上验收同一 hash：从旧版保留数据升级，验证两个规格可滚动、刷新不串行及点击同一改期例外；月/周/列表、详情、通知及 Snooze 标题/原槽一致；普通单次的二次确认、RDATE-only 仅删本次、内嵌与分离例外经真实 Radicale 同步后不复活；隐藏/只读、重启/换区、旧链接/通知、精确提醒和受限降级均按 E；既有界面与拨盘按 [验收待办](TODO.md) 保留。记录候选 hash、设备/系统版本和各项结果。模拟器仅 emulator-5554；不得枚举设备、探测电视或用全局命令。
8. 真机通过且用户明确授权提交后，从干净 main 运行 `scripts/release_build.sh 0.7.0` 归档并产生来源 tag。--publish-only 同时复核待推 `$TX_COMMIT:scripts/release-version-history.txt`，要求 tag 对应的历史基线无删改、当前版本的唯一 (versionCode, versionName) 与归档 manifest/tag 一致，缺失/重复/冲突均终止。逐字节 SHA-256 等于验收候选才可按既有发布授权 `--publish-only`；不等则必须以归档 hash 重新真机验收、核对来源与审阅覆盖。归档包失败则保留归档/tag 审计记录，停止该版本发布，修复后用下一版本重新走流程。阻断项只随解除原因的同一提交移除。

## J. 需人工签收的决定

本轮第二版修订须再次送 Neon 设计复审；取得明确 PASS 前保持 sol 2/3/4 暂停。Neon 需逐项确认 B/E 旧五字段及同快照 fired 证据、V2 重载并存和 triggerAt 签名、C/F3 的落选 RANGE 反例、组装与手工系列两处 RRULE 校验及返回值、H 的 Stage 0 样本与 oracle 迁移、组件写入幂等及挂件末级排序，再确认 H 风险各有实现阶段的证明责任。

设计通过后，Neon 先签 Stage 0 的 B/D/E 类型和 G/H 编译交接，再按 F1–F9 以最小 ICS / 旧广播 / SQLite 与 HTTP 记录复审。重点签收纽约浮动引用与同刻双域、浮动主宽日期排除、胜者取消/坏数据、UNTIL/年域与无界证明、混合 Partial 重试；旧 fired 的两代分钟/DST/绝对时刻守卫、旧 Snooze 与身份并集唯一；多 UID 删除及主 PUT 失败阻塞分离 DELETE；最后以 I 的正反门禁证据签收具体候选哈希。设计复审通过只解除实施交接阻塞，不能代替实现或发布验收。

用户签收同刻不同域可见两条、旧歧义链接过期/提醒保留新投递、覆盖编辑作用于主系列等用户可见行为，并按 I 确认手机序列号、具体 SHA-256 的真机升级结果，另行明确提交及发布授权。
