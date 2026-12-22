package cn.vectory.calwidget.ui.calendar

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import cn.vectory.calwidget.core.domain.AgendaWindow
import cn.vectory.calwidget.core.domain.CalendarProjection
import cn.vectory.calwidget.core.domain.DateWindow
import cn.vectory.calwidget.core.model.AppSettings
import cn.vectory.calwidget.core.series.Completeness
import cn.vectory.calwidget.core.series.DateRange
import cn.vectory.calwidget.core.series.ExpansionResult
import cn.vectory.calwidget.core.series.QueryWindow
import cn.vectory.calwidget.core.storage.AgendaRead
import cn.vectory.calwidget.core.storage.SeriesRepository
import cn.vectory.calwidget.data.OCCURRENCE_READ_BUDGET
import cn.vectory.calwidget.core.model.WeekStart
import cn.vectory.calwidget.core.storage.EventRepository
import cn.vectory.calwidget.core.storage.OutboxRepository
import cn.vectory.calwidget.core.sync.SyncCoordinator
import cn.vectory.calwidget.core.sync.SyncRunState
import cn.vectory.calwidget.core.sync.SyncSource
import cn.vectory.calwidget.data.settings.SyncDiagnostics
import cn.vectory.calwidget.data.credential.CredentialStore
import cn.vectory.calwidget.di.AppGraph
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import cn.vectory.calwidget.data.settings.SettingsRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId
import javax.inject.Inject

/**
 * 视图模式：月 / 周 / 列表。顶栏胶囊每点一次切到 [next]（月 → 周 → 列表 → 月），不使用下拉菜单（docs/REQUIREMENTS.md §3.1）。
 */
enum class CalendarViewMode(val label: String) {
    MONTH("月"),
    WEEK("周"),
    LIST("列表"),
    ;

    val next: CalendarViewMode get() = entries[(ordinal + 1) % entries.size]
}

/**
 * 发出翻页 / 选中回调的 Pager 的身份：建立时的视图、周首日与代次。ViewModel 在同一临界区内核对，
 * 切换视图、改周首日（含同帧内改回原值）后旧 Pager 仍可能到达的回调一律丢弃。
 */
internal data class PagerIdentity(val mode: CalendarViewMode, val weekStart: WeekStart, val generation: Int)

/** 列表视图向某一方向扩展加载后待核对的区间：加载完成时若其中没有日程，标记该方向已探明，停止自动扩展。 */
data class AgendaProbe(val towardFuture: Boolean, val added: DateWindow)

/** 冷启动的初始状态：月视图落在包含 [today] 的页；[today] 超出可翻页范围时与切换视图一样夹到范围内最近的日期（周首日决定首末月网格能否容纳它）。
 * 设置里的周首日到达前先用默认周首日；到货时状态仍是冷启动原样则按真实周首日重建（见 [isInitial]）。 */
internal fun initialCalendarState(today: LocalDate, weekStart: WeekStart = WeekStart.MONDAY): CalendarUiState =
    CalendarUiState(anchorDate = today, selectedDate = today, weekStart = weekStart, windowStart = today, windowEnd = today)
        .anchoredOn(CalendarViewMode.MONTH, today)

/** 状态是否仍是冷启动原样：用户尚未翻页、选中或切换视图（加载的数据不参与比较）。 */
internal fun CalendarUiState.isInitial(initial: CalendarUiState): Boolean =
    mode == initial.mode && pagerGeneration == initial.pagerGeneration && anchorDate == initial.anchorDate && selectedDate == initial.selectedDate

/**
 * 设置到达后的状态：周首日首次到达时若用户尚未操作且状态仍是冷启动原样，按真实周首日重建初始状态并开启新的一代 Pager
 * （默认周首日的首末月网格可能装不下今天，夹取结果不能留）；其余情况按 [withWeekStart] 处理，不动用户的翻页与选中。
 * [untouched] 由 ViewModel 维护：任何用户操作（点选、切换视图、翻页）之后为 false，不再重建。
 */
internal fun CalendarUiState.withSettings(
    weekStart: WeekStart,
    showLunar: Boolean,
    today: LocalDate,
    initial: CalendarUiState,
    untouched: Boolean,
): CalendarUiState {
    val rebuilt = if (untouched && this.weekStart != weekStart && isInitial(initial)) initialCalendarState(today, weekStart) else null
    val anchored = if (rebuilt != null) {
        copy(
            mode = rebuilt.mode, anchorDate = rebuilt.anchorDate, selectedDate = rebuilt.selectedDate,
            weekStart = weekStart, pagerGeneration = pagerGeneration + 1, positionGeneration = positionGeneration + 1,
        )
    } else {
        withWeekStart(weekStart)
    }
    return anchored.copy(showLunar = showLunar)
}

private val EMPTY_AGENDA_READ = AgendaRead(emptyMap(), ExpansionResult(emptyList(), Completeness.Complete))

/**
 * 日历页数据状态。[windowStart]…[windowEnd] 为当前已加载的日期区间（含翻页余量），[read] 为该区间内的读取快照。
 * 列表视图另有自己的加载窗口 [agendaStart]…[agendaEnd]（随滚动扩展），与月 / 周视图按锚点计算的窗口无关。
 */
data class CalendarUiState(
    val mode: CalendarViewMode = CalendarViewMode.MONTH,
    /** 当前页的首日：月视图为当月 1 日，周视图为周首日；列表视图即当前阅读日期。 */
    val anchorDate: LocalDate = LocalDate.now(),
    val selectedDate: LocalDate = LocalDate.now(),
    val weekStart: WeekStart = WeekStart.MONDAY,
    /** 回调代次。进入年页时作废普通 Pager 的回调，并用同一代次标识年页会话。 */
    val pagerGeneration: Int = 0,
    val showLunar: Boolean = true,
    val read: AgendaRead = EMPTY_AGENDA_READ,
    val zone: ZoneId = ZoneId.systemDefault(),
    val windowStart: LocalDate = LocalDate.now(),
    val windowEnd: LocalDate = LocalDate.now(),
    val loading: Boolean = false,
    /** 列表视图的加载窗口（含两端）；其余视图忽略。 */
    val agendaStart: LocalDate = anchorDate,
    val agendaEnd: LocalDate = anchorDate,
    /** 列表视图的显式定位目标（进入列表、「今」、外部跳转）：该日没有日程时显示一行提示，保证有处可落。 */
    val agendaTarget: LocalDate? = null,
    /** 透明交接时，列表据此区分已提交的窗口与上一轮组合。 */
    internal val agendaPlacementRevision: Long = 0,
    /** 该方向扩展后仍没有日程：停止自动扩展，改为显示「查看更早 / 更晚」入口。 */
    val agendaStartReached: Boolean = false,
    val agendaEndReached: Boolean = false,
    /** 待核对的扩展区间（见 [AgendaProbe]）。 */
    internal val agendaProbes: List<AgendaProbe> = emptyList(),
    val yearPickerYear: Int? = null,
    /** 定位改变时换保存键；仅打开或返回年页时复用原键。 */
    internal val positionGeneration: Int = 0,
) {
    fun weekStartDay(): DayOfWeek = weekStart.dayOfWeek()
    internal val hasRead: Boolean get() = read !== EMPTY_AGENDA_READ

    /** 回调是否来自当前组合中的那一代 Pager。 */
    internal fun acceptsCallbacksFrom(page: PagerIdentity): Boolean =
        yearPickerYear == null && page.mode == mode && page.weekStart == weekStart && page.generation == pagerGeneration

    internal fun openingYearPicker(): CalendarUiState {
        if (yearPickerYear != null) return this
        val year = titleReferenceDate(mode, anchorDate).year
        return copy(yearPickerYear = year.clampToPageableYears(), pagerGeneration = pagerGeneration + 1, loading = false)
    }

    internal fun settlingYear(session: Int, year: Int): CalendarUiState =
        if (acceptsYearPickerSession(session) && year == year.clampToPageableYears()) copy(yearPickerYear = year) else this

    internal fun dismissingYearPicker(session: Int): CalendarUiState =
        if (acceptsYearPickerSession(session)) copy(yearPickerYear = null) else this

    internal fun selectingYearMonth(session: Int, month: YearMonth): CalendarUiState {
        if (!acceptsYearPickerSession(session) || month.year != yearPickerYear || month !in pageableMonths) return this
        return anchoredOn(CalendarViewMode.MONTH, month.atDay(1)).copy(
            yearPickerYear = null,
            pagerGeneration = pagerGeneration + 1,
            positionGeneration = positionGeneration + 1,
            read = EMPTY_AGENDA_READ,
            agendaProbes = emptyList(),
        )
    }

    private fun acceptsYearPickerSession(session: Int): Boolean = yearPickerYear != null && session == pagerGeneration

    /** 当前页覆盖的日期：月视图为网格里的全部日期（含相邻月溢出格），周视图为一周七天，列表为当前阅读日期。 */
    fun pageDates(): List<LocalDate> = pageDatesFor(anchorDate, mode, weekStartDay())

    /**
     * 当前视图下能否定位到 [date]：月视图为可翻页月份的全部网格（末页网格之后的日期翻不到），周视图与列表为同一日期范围。
     * 「今」按钮此时无从定位，不应显示。
     */
    fun canPageTo(date: LocalDate): Boolean = date in pageableRange(mode, weekStartDay())

    /** 切换到 [mode]：以选中日为锚点落到包含它的页。模式不变时不动（状态原样返回）。 */
    fun switchedTo(mode: CalendarViewMode): CalendarUiState =
        if (mode == this.mode) this else anchoredOn(mode, selectedDate).withNewPosition()

    internal fun withNewPosition(): CalendarUiState =
        copy(pagerGeneration = pagerGeneration + 1, positionGeneration = positionGeneration + 1)

    /** 定位到 [date] 并选中它（外部跳转入口）：锚点取它所在页的首日，超出可翻页范围时同样夹到范围内最近的日期。 */
    fun showingDate(date: LocalDate): CalendarUiState = anchoredOn(mode, date)

    /**
     * 列表「今」与外部跳转：月、周视图同 [showingDate]；列表视图若 [date] 已在当前加载窗口内则**复用窗口**，只更新定位目标
     * 与选中日（目标日没有日程时按定位目标插入提示行），否则以它为中心重建窗口。
     */
    fun jumpToDate(date: LocalDate): CalendarUiState {
        if (mode != CalendarViewMode.LIST || date !in agendaStart..agendaEnd) return showingDate(date)
        val clamped = date.coerceIn(pageableRange(mode, weekStartDay()))
        return copy(selectedDate = clamped, anchorDate = clamped, agendaTarget = clamped)
    }

    /**
     * 切到 [mode] 并定位到含 [date] 的页：月视图锚点为 [date] 所在月（夹到可翻页月份）并选中其网格内最近的日期，
     * 周视图锚点为它所在周（夹到可翻页范围）的周首日，列表视图以它为阅读起点并重建加载窗口。
     */
    internal fun anchoredOn(mode: CalendarViewMode, date: LocalDate): CalendarUiState {
        val weekStart = weekStartDay()
        val anchor: LocalDate
        val selected: LocalDate
        if (mode == CalendarViewMode.MONTH) {
            val months = pageableMonths.start.atDay(1)..pageableMonths.endInclusive.atEndOfMonth()
            anchor = pageStartFor(CalendarViewMode.MONTH, date.coerceIn(months), weekStart)
            selected = date.coerceIn(monthGridRange(anchor, weekStart))
        } else {
            val clamped = date.coerceIn(pageableRange(mode, weekStart))
            anchor = pageStartFor(mode, clamped, weekStart)
            selected = clamped
        }
        val base = copy(mode = mode, anchorDate = anchor, selectedDate = selected)
        return if (mode == CalendarViewMode.LIST) base.withAgendaWindow(selected) else base
    }

    /**
     * 周首日改为 [weekStart]：Pager 随之重建。按新周首日重排后选中日仍在当前页（月视图为当前网格）时停留原页，
     * 否则以选中日重新定位，避免选中日被挤出可见页；列表视图不依赖周首日，日期不变。
     */
    fun withWeekStart(weekStart: WeekStart): CalendarUiState {
        if (weekStart == this.weekStart) return this
        val next = copy(
            weekStart = weekStart,
            pagerGeneration = if (yearPickerYear == null) pagerGeneration + 1 else pagerGeneration,
            positionGeneration = if (mode == CalendarViewMode.LIST && yearPickerYear != null) positionGeneration else positionGeneration + 1,
        )
        val day = next.weekStartDay()
        val page: ClosedRange<LocalDate>? = when (mode) {
            CalendarViewMode.MONTH -> monthGridRange(next.anchorDate, day)
            CalendarViewMode.WEEK -> {
                // 与重建后的 Pager 同一套规则：按新周首日重排后实际显示的页（页码已夹到有效范围）。
                val paging = WeekPaging.of(day)
                val start = paging.dateFor(paging.pageFor(next.anchorDate))
                start..start.plusDays(6)
            }
            CalendarViewMode.LIST -> null
        }
        if (page != null && selectedDate !in page) return next.anchoredOn(mode, next.selectedDate)
        return if (mode == CalendarViewMode.WEEK) next.copy(anchorDate = page!!.start) else next
    }

    /**
     * 日期点选：只接受当前代次 Pager、且仍在当前页内的日期（月视图为锚点月网格，周视图为锚点周；翻页中途露出的相邻页格子不属于当前页，不选）。
     * 列表视图的选中日由可见首日回报（[agendaShowing]），这里只接受加载窗口内的日期。
     */
    internal fun selectPageDate(page: PagerIdentity, date: LocalDate): CalendarUiState {
        if (!acceptsCallbacksFrom(page)) return this
        val range: ClosedRange<LocalDate> = when (mode) {
            CalendarViewMode.MONTH -> monthGridRange(anchorDate, weekStartDay())
            CalendarViewMode.WEEK -> anchorDate..anchorDate.plusDays(6)
            CalendarViewMode.LIST -> agendaStart..agendaEnd
        }
        if (date !in range) return this
        return if (mode == CalendarViewMode.LIST) copy(selectedDate = date, anchorDate = date) else copy(selectedDate = date)
    }

    /**
     * 翻页落定在首日为 [pageStart] 的页面。月视图保留仍在新网格内的选中日，否则选中新月首日；[landing] 是「今」点击时记下的
     * 目标日期，落页正是「今」要翻到的那一页（`PagerEpoch.pageForMonth(目标)`，末页网格能容纳下一年初的今天）且网格内有它时选中它
     * （跨页动画正常落到今天所在月，或已有滚动恰好停在今天所在月；动画 / 滚动被手势带到别的月份——即使那个月的网格溢出格里也有今天——
     * 都按普通翻页处理）。周视图：有效的「今」目标优先，否则保留仍在本周的选中日，否则选中今天，否则周首日。列表视图没有翻页。
     */
    fun settledOn(pageStart: LocalDate, today: LocalDate, landing: LocalDate? = null): CalendarUiState {
        val selected = when (mode) {
            CalendarViewMode.MONTH -> {
                val grid = monthGridRange(pageStart, weekStartDay())
                landing?.takeIf { it in grid && PagerEpoch.pageForMonth(it) == PagerEpoch.pageForMonth(pageStart) }
                    ?: selectedDate.takeIf { it in grid } ?: pageStart
            }
            CalendarViewMode.WEEK -> {
                val dates = weekDates(pageStart)
                landing?.takeIf { it in dates } ?: selectedDate.takeIf { it in dates } ?: today.takeIf { it in dates } ?: pageStart
            }
            CalendarViewMode.LIST -> selectedDate
        }
        return copy(anchorDate = pageStart, selectedDate = selected)
    }

    /** 列表视图：加载窗口以 [target] 为中心重建，它就是显式定位目标。 */
    private fun withAgendaWindow(target: LocalDate): CalendarUiState {
        val range = pageableRange(CalendarViewMode.LIST, weekStartDay())
        val window = AgendaWindow.initial(target, DateWindow(range.start, range.endInclusive))
        return copy(
            agendaStart = window.start,
            agendaEnd = window.end,
            agendaTarget = target,
            agendaStartReached = false,
            agendaEndReached = false,
            agendaProbes = emptyList(),
        )
    }

    /** 列表可见首日回报：阅读位置即选中日（FAB 与视图切换以它为准），不触发重新加载。 */
    internal fun agendaShowing(date: LocalDate): CalendarUiState = copy(selectedDate = date, anchorDate = date)

    /**
     * 列表滚动到边缘：向对应方向扩展加载窗口。已到边界，或该方向已探明没有日程（[force] 为「查看更早 / 更晚」入口，不受此限）时返回 null。
     */
    internal fun agendaExtended(towardPast: Boolean, towardFuture: Boolean, force: Boolean = false): CalendarUiState? {
        if (mode != CalendarViewMode.LIST || loading) return null
        if (!force && (!towardPast || agendaStartReached) && (!towardFuture || agendaEndReached)) return null
        val range = pageableRange(CalendarViewMode.LIST, weekStartDay())
        val bounds = DateWindow(range.start, range.endInclusive)
        var window = DateWindow(agendaStart, agendaEnd)
        val probes = ArrayList<AgendaProbe>(2)
        if (towardFuture && (force || !agendaEndReached)) {
            val next = AgendaWindow.shift(window, towardFuture = true, bounds)
            if (next != window) {
                probes += AgendaProbe(towardFuture = true, added = DateWindow(window.end.plusDays(1), next.end))
                window = next
            }
        }
        if (towardPast && (force || !agendaStartReached)) {
            val next = AgendaWindow.shift(window, towardFuture = false, bounds)
            if (next != window) {
                probes += AgendaProbe(towardFuture = false, added = DateWindow(next.start, window.start.minusDays(1)))
                window = next
            }
        }
        if (probes.isEmpty()) return null
        return copy(
            agendaStart = window.start,
            agendaEnd = window.end,
            agendaProbes = probes,
            agendaStartReached = if (probes.any { !it.towardFuture }) false else agendaStartReached,
            agendaEndReached = if (probes.any { it.towardFuture }) false else agendaEndReached,
        )
    }

    /** 扩展加载完成：新增区间里没有日程则标记该方向已探明，之后不再自动扩展。 */
    internal fun agendaProbed(): CalendarUiState {
        if (read.occurrences.completeness is Completeness.Partial) {
            return copy(agendaProbes = emptyList(), agendaStartReached = false, agendaEndReached = false)
        }
        val probes = agendaProbes
        if (probes.isEmpty()) return this
        fun found(probe: AgendaProbe): Boolean = CalendarProjection.dayEntries(
            read, DateRange(probe.added.start, probe.added.end.plusDays(1)), zone,
        ).isNotEmpty()
        return copy(
            agendaProbes = emptyList(),
            agendaStartReached = probes.any { !it.towardFuture && !found(it) } || agendaStartReached,
            agendaEndReached = probes.any { it.towardFuture && !found(it) } || agendaEndReached,
        )
    }
}

private fun Int.clampToPageableYears(): Int = coerceIn(pageableMonths.start.year, pageableMonths.endInclusive.year)

internal const val CALENDAR_POSITION_KEY = "calendar_position"
private const val NO_DATE = Long.MIN_VALUE
private const val NO_YEAR = Long.MIN_VALUE

/** 仅保存日历定位。列表的像素偏移和页码由 Compose 各自保存。 */
internal fun CalendarUiState.savedCalendarPosition(): LongArray = longArrayOf(
    mode.ordinal.toLong(), weekStart.ordinal.toLong(), anchorDate.toEpochDay(), selectedDate.toEpochDay(),
    agendaStart.toEpochDay(), agendaEnd.toEpochDay(), agendaTarget?.toEpochDay() ?: NO_DATE,
    if (agendaStartReached) 1L else 0L, if (agendaEndReached) 1L else 0L,
    pagerGeneration.toLong(), positionGeneration.toLong(), yearPickerYear?.toLong() ?: NO_YEAR,
)

internal fun CalendarUiState.restoringCalendarPosition(saved: LongArray?): CalendarUiState {
    if (saved == null || saved.size != 12) return this
    val mode = CalendarViewMode.entries.getOrNull(saved[0].toInt()) ?: return this
    val weekStart = WeekStart.entries.getOrNull(saved[1].toInt()) ?: return this
    val day = weekStart.dayOfWeek()
    val range = pageableRange(mode, day)
    fun dateAt(index: Int): LocalDate =
        LocalDate.ofEpochDay(saved[index].coerceIn(range.start.toEpochDay(), range.endInclusive.toEpochDay()))
    val base = copy(weekStart = weekStart).anchoredOn(mode, dateAt(2))
    val selection = dateAt(3).coerceIn(base.pageDates().let { it.first()..it.last() })
    val restored = base.copy(
        selectedDate = selection,
        pagerGeneration = saved[9].toInt(),
        positionGeneration = saved[10].toInt(),
        yearPickerYear = saved[11].takeUnless { it == NO_YEAR }
            ?.coerceIn(Int.MIN_VALUE.toLong(), Int.MAX_VALUE.toLong())?.toInt()?.clampToPageableYears(),
    )
    if (mode != CalendarViewMode.LIST) return restored
    return restored.copy(
        agendaStart = minOf(dateAt(4), restored.anchorDate),
        agendaEnd = maxOf(dateAt(5), restored.anchorDate),
        agendaTarget = if (saved[6] == NO_DATE) null else dateAt(6),
        agendaStartReached = saved[7] == 1L,
        agendaEndReached = saved[8] == 1L,
    )
}

/** 当前页覆盖的日期（与 [CalendarUiState.pageDates] 同一规则，供标题与「今」的显隐判断使用）。 */
internal fun pageDatesFor(anchorDate: LocalDate, mode: CalendarViewMode, weekStart: DayOfWeek): List<LocalDate> = when (mode) {
    CalendarViewMode.MONTH -> monthGridRange(anchorDate, weekStart).let { grid ->
        generateSequence(grid.start) { d -> d.plusDays(1) }.takeWhile { d -> d <= grid.endInclusive }.toList()
    }
    CalendarViewMode.WEEK -> weekDates(anchorDate)
    CalendarViewMode.LIST -> listOf(anchorDate)
}

/** 顶栏同步指示器的状态。 */
data class SyncStatusUi(
    val isSyncing: Boolean = false,
    val lastSyncAtMs: Long? = null,
    val lastSyncHadProblems: Boolean = false,
    val pendingCount: Int = 0,
    val conflictCount: Int = 0,
    val firstConflictId: String? = null,
    val hasAccount: Boolean = false,
    val diagnostics: SyncDiagnostics = SyncDiagnostics(),
    val resetting: Boolean = false,
) {
    val showConflictDot: Boolean get() = conflictCount > 0
}

internal data class SyncCounts(
    val pendingCount: Int,
    val conflictCount: Int,
    val firstConflictId: String?,
    val hasAccount: Boolean,
)

@HiltViewModel
class CalendarViewModel internal constructor(
    settings: Flow<AppSettings>,
    diagnostics: Flow<SyncDiagnostics>,
    syncState: Flow<SyncRunState>,
    clockChanges: Flow<Long>,
    private val savedState: SavedStateHandle,
    private val queryWindow: suspend (DateWindow, ZoneId) -> AgendaRead,
    private val querySyncCounts: suspend () -> SyncCounts,
    private val zoneProvider: () -> ZoneId,
    private val manualSync: () -> Unit,
) : ViewModel() {

    @Inject
    constructor(
        events: EventRepository,
        outbox: OutboxRepository,
        settings: SettingsRepository,
        syncCoordinator: SyncCoordinator,
        series: SeriesRepository,
        credentialStore: CredentialStore,
        savedState: SavedStateHandle,
    ) : this(
        settings = settings.settings,
        diagnostics = settings.syncDiagnostics,
        syncState = syncCoordinator.state,
        clockChanges = AppGraph.clockChanges,
        savedState = savedState,
        queryWindow = { window, zone ->
            withContext(Dispatchers.IO) {
                series.queryDisplay(QueryWindow.forDates(DateRange(window.start, window.end.plusDays(1)), zone), zone, OCCURRENCE_READ_BUDGET)
            }
        },
        querySyncCounts = {
            withContext(Dispatchers.IO) {
                val pending = outbox.listAll().size
                ensureActive()
                val conflicts = events.listRecoveryItems()
                ensureActive()
                SyncCounts(pending, conflicts.size, conflicts.firstOrNull()?.id, credentialStore.isAvailable)
            }
        },
        zoneProvider = ZoneId::systemDefault,
        manualSync = { AppGraph.requestSyncIfConfigured(SyncSource.MANUAL) },
    )

    private val zone: ZoneId get() = zoneProvider()

    // 冷启动与切换到月视图用同一套边界规则：今天超出可翻页月份（末页网格之后）时锚点落在末页，标题与网格一致。
    /** 今天按需取当前日期：ViewModel 跨午夜保留时，「今」与落页规则仍用真实的今天。 */
    private val today: LocalDate get() = LocalDate.now(zone)
    private val initialState = initialCalendarState(today)
    private val savedPosition = savedState.get<LongArray>(CALENDAR_POSITION_KEY)
    private val _state = MutableStateFlow(initialState.restoringCalendarPosition(savedPosition))
    private var settingsApplied = false
    private var userTouched = savedPosition != null

    val state: StateFlow<CalendarUiState> = _state.asStateFlow()

    private val _syncStatus = MutableStateFlow(SyncStatusUi())
    val syncStatus: StateFlow<SyncStatusUi> = _syncStatus.asStateFlow()

    /** 数据版本号：任何本地写入（详情页删除、编辑器保存、同步完成）后 +1 触发重载。 */
    private var dataVersion = 0L

    private var reloadJob: Job? = null
    private var reloadRevision = 0L
    private var loadedRevision: AgendaDataRevision? = null
    private var syncCountsJob: Job? = null
    private var syncCountsRevision = 0L
    private var syncCountsLoaded = false
    private var reloadAfterYearPicker = false
    private var syncCountsAfterYearPicker = false
    private fun agendaRevision() = AgendaDataRevision(reloadRevision, dataVersion)
    private val agendaJumps = AgendaJumpPreparation(
        state = state,
        revision = ::agendaRevision,
        loadedRevision = { loadedRevision },
        awaitReload = { reloadJob?.join() },
        query = queryWindow,
        zoneProvider = { zone },
    )

    init {
        viewModelScope.launch {
            state.map { it.savedCalendarPosition() }.distinctUntilChanged(LongArray::contentEquals).collect {
                savedState[CALENDAR_POSITION_KEY] = it
            }
        }
        viewModelScope.launch {
            combine(settings, clockChanges) { settings, _ -> settings }.collect { s ->
                val loadsData = _state.value.mode == CalendarViewMode.MONTH && _state.value.read.occurrences.items.isEmpty()
                val untouched = !settingsApplied && !userTouched
                settingsApplied = true
                _state.update { it.withSettings(s.weekStart, s.showLunar, today, initialState, untouched) }
                reload()
                if (loadsData) refreshSyncCounts()
            }
        }
        viewModelScope.launch {
            diagnostics.collect { diagnostics ->
                _syncStatus.update {
                    it.copy(diagnostics = diagnostics, lastSyncAtMs = diagnostics.successMs, lastSyncHadProblems = diagnostics.hasProblems)
                }
                reload()
                refreshSyncCounts()
            }
        }
        viewModelScope.launch {
            syncState.collect { run ->
                _syncStatus.update { it.copy(isSyncing = run != SyncRunState.IDLE, resetting = run == SyncRunState.RESETTING) }
                if (run == SyncRunState.IDLE) refreshSyncCounts()
            }
        }
    }

    fun refresh() {
        dataVersion++
        reload()
        refreshSyncCounts()
    }

    internal fun openYearPicker(): Boolean {
        val before = _state.value
        val next = before.openingYearPicker()
        if (next === before) return false
        userTouched = true
        reloadAfterYearPicker = before.loading || loadedRevision != agendaRevision() || before.zone != zone
        syncCountsAfterYearPicker = syncCountsJob?.isActive == true || !syncCountsLoaded
        reloadRevision++
        if (!reloadAfterYearPicker) loadedRevision = agendaRevision()
        syncCountsRevision++
        _state.value = next
        agendaJumps.cancel()
        reloadJob?.cancel()
        reloadJob = null
        syncCountsJob?.cancel()
        syncCountsJob = null
        return true
    }

    internal fun settleYearPicker(session: Int, year: Int) {
        _state.update { it.settlingYear(session, year) }
    }

    internal fun dismissYearPicker(session: Int) {
        val before = _state.value
        val next = before.dismissingYearPicker(session)
        if (next === before) return
        _state.value = next
        finishYearPicker()
    }

    internal fun selectYearMonth(session: Int, month: YearMonth) {
        val before = _state.value
        val next = before.selectingYearMonth(session, month)
        if (next === before) return
        _state.value = next
        finishYearPicker(selectedMonth = true)
    }

    private fun finishYearPicker(selectedMonth: Boolean = false) {
        val needsReload = reloadAfterYearPicker || loadedRevision == null || _state.value.zone != zone
        val needsCounts = syncCountsAfterYearPicker || !syncCountsLoaded
        reloadAfterYearPicker = false
        syncCountsAfterYearPicker = false
        if (selectedMonth || needsReload) reload(onlyCurrentMonth = selectedMonth)
        if (needsCounts) refreshSyncCounts()
    }

    /** 「今」被点击时现取今天（ViewModel 跨午夜保留时仍正确）；目标日期由发起它的 Pager 自己持有并随落页回调带回。 */
    fun today(): LocalDate = LocalDate.now(zone)

    /** 顶栏胶囊：切到下一个视图。 */
    fun cycleMode() = setMode(_state.value.mode.next)

    /** 切换视图：以当前选中日为锚点，[mode] 与 [CalendarUiState.anchorDate] 同一次更新写入，首帧即落在含选中日的页。 */
    fun setMode(mode: CalendarViewMode) {
        if (_state.value.mode == mode || _state.value.yearPickerYear != null) return
        userTouched = true
        _state.update { it.switchedTo(mode) }
        reload()
    }

    /** 在 [mode] 中打开 [date]（周视图小月历的整格入口）。已是该视图时只更新锚点与选中日，由界面驱动滚动到它。 */
    internal fun openDateIn(page: PagerIdentity, mode: CalendarViewMode, date: LocalDate) {
        if (!_state.value.acceptsCallbacksFrom(page)) return
        if (mode == _state.value.mode) {
            showDate(date)
            return
        }
        userTouched = true
        _state.update { it.anchoredOn(mode, date).withNewPosition() }
        reload()
    }

    /** 跳转到指定日期（外部 deep link）：列表视图在目标已加载时复用窗口，否则以它为中心重建。 */
    fun showDate(date: LocalDate) {
        if (_state.value.yearPickerYear != null) return
        userTouched = true
        _state.update {
            val next = it.jumpToDate(date)
            if (it.mode == CalendarViewMode.LIST) next.copy(agendaPlacementRevision = it.agendaPlacementRevision + 1) else next
        }
        reload()
    }

    internal suspend fun prepareAgendaJump(page: PagerIdentity, request: AgendaJumpRequest): PreparedAgendaJump? =
        agendaJumps.prepare(page, request)

    internal fun commitAgendaJump(prepared: PreparedAgendaJump): Long? {
        val destination = agendaJumps.commit(prepared) ?: return null
        userTouched = true
        reloadRevision++
        loadedRevision = agendaRevision()
        val placement = destination.agendaPlacementRevision + 1
        _state.value = destination.copy(agendaPlacementRevision = placement)
        return placement
    }

    internal fun finishAgendaJump(request: AgendaJumpRequest) = agendaJumps.finish(request)

    fun requestSync() {
        if (_state.value.yearPickerYear == null) manualSync()
    }

    suspend fun refreshAfterQuickCreate() {
        var reload = reload()
        while (reload != null) {
            reload.join()
            val latest = reloadJob
            if (latest == null || latest === reload) break
            reload = latest
        }
        refreshSyncCounts()?.join()
    }

    private fun refreshSyncCounts(): Job? {
        if (_state.value.yearPickerYear != null) {
            syncCountsAfterYearPicker = true
            return null
        }
        syncCountsJob?.cancel()
        val revision = ++syncCountsRevision
        return viewModelScope.launch {
            val counts = querySyncCounts()
            if (revision != syncCountsRevision) return@launch
            syncCountsLoaded = true
            _syncStatus.update {
                it.copy(
                    pendingCount = counts.pendingCount,
                    conflictCount = counts.conflictCount,
                    firstConflictId = counts.firstConflictId,
                    hasAccount = counts.hasAccount,
                )
            }
        }.also { syncCountsJob = it }
    }

    private fun reload(onlyCurrentMonth: Boolean = false): Job? {
        val s = _state.value
        if (s.yearPickerYear != null) {
            reloadAfterYearPicker = true
            return null
        }
        // 月：前一个月到后一个月（Pager 预组合相邻页，横向滑动时相邻月直接有数据）；周：前两周到后三周（快速连滑也有数据）；
        // 列表：当前加载窗口。
        val (start, end) = when (s.mode) {
            CalendarViewMode.MONTH -> if (onlyCurrentMonth) {
                monthGridRange(s.anchorDate, s.weekStartDay()).let { it.start to it.endInclusive }
            } else {
                s.anchorDate.withDayOfMonth(1).minusMonths(1).minusDays(7) to
                    s.anchorDate.withDayOfMonth(1).plusMonths(2).plusDays(6)
            }
            CalendarViewMode.WEEK -> s.anchorDate.minusDays(14) to s.anchorDate.plusDays(21)
            CalendarViewMode.LIST -> s.agendaStart to s.agendaEnd
        }
        reloadJob?.cancel()
        reloadRevision++
        val revision = agendaRevision()
        val readZone = zone
        _state.value = s.copy(loading = true)
        return viewModelScope.launch {
            val read = try {
                queryWindow(DateWindow(start, end), readZone)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                if (reloadRevision == revision.reload) _state.update { it.copy(loading = false) }
                return@launch
            }
            if (reloadRevision != revision.reload) return@launch
            if (zone != readZone) {
                reload(onlyCurrentMonth)
                return@launch
            }
            loadedRevision = revision
            _state.update { it.copy(read = read, zone = readZone, windowStart = start, windowEnd = end, loading = false).agendaProbed() }
        }.also { reloadJob = it }
    }

    /** 翻页落定：新的窗口首日。[page] 是发出回调的 Pager 建立时的身份；切换视图 / 改周首日（含同帧内改回原值）后旧 Pager 的过期回调丢弃。
     * [landing] 是该 Pager 自己持有的「今」目标（只随「今」发起的那次滚动的落页回调带回一次，之后为空）。 */
    internal fun onPageSettled(page: PagerIdentity, date: LocalDate, landing: LocalDate? = null) {
        val before = _state.value
        _state.update { current -> if (current.acceptsCallbacksFrom(page)) current.settledOn(date, today, landing) else current }
        val after = _state.value
        if (!after.acceptsCallbacksFrom(page)) return
        // 当前代次 Pager 的任何滚动结束（含拖动后回弹到原页）都算用户操作过。
        userTouched = true
        // 只看锚点与选中日是否变化（落回原页时状态不变，不重复加载同一窗口）；后台加载写入 loading 不算用户翻页。
        if (before.anchorDate != after.anchorDate || before.selectedDate != after.selectedDate) reload()
    }

    /** 月 / 周网格里点选日期（含「今」已在今天所在页时的直接选中）；只接受仍挂载的那一代 Pager 的回调，迟到的回调丢弃。 */
    internal fun selectPageDate(page: PagerIdentity, date: LocalDate) {
        val current = _state.value
        if (current.acceptsCallbacksFrom(page)) userTouched = true
        _state.update { it.selectPageDate(page, date) }
    }

    /** 列表可见首日回报：阅读位置决定 FAB 与视图切换的目标日期。 */
    internal fun onAgendaVisibleDay(page: PagerIdentity, date: LocalDate) {
        val current = _state.value
        if (!current.acceptsCallbacksFrom(page) || current.mode != CalendarViewMode.LIST || current.selectedDate == date) return
        _state.update { it.agendaShowing(date) }
    }

    /** 列表滚动到边缘（或点击「查看更早 / 更晚」）：扩展加载窗口并重新加载。 */
    internal fun extendAgenda(page: PagerIdentity, towardPast: Boolean, towardFuture: Boolean, force: Boolean = false) {
        val current = _state.value
        if (!current.acceptsCallbacksFrom(page) || current.mode != CalendarViewMode.LIST) return
        var extended = false
        _state.update { it.agendaExtended(towardPast, towardFuture, force)?.also { extended = true } ?: it }
        if (extended) reload()
    }
}

private fun WeekStart.dayOfWeek(): DayOfWeek = when (this) {
    WeekStart.MONDAY -> DayOfWeek.MONDAY
    WeekStart.SUNDAY -> DayOfWeek.SUNDAY
}
