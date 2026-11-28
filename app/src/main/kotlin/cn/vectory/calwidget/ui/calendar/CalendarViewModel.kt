package cn.vectory.calwidget.ui.calendar

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import cn.vectory.calwidget.core.domain.MonthGrid
import cn.vectory.calwidget.core.ical.EventSchedule
import cn.vectory.calwidget.core.ical.Occurrence
import cn.vectory.calwidget.core.ical.IcsEditor
import cn.vectory.calwidget.core.model.Calendar
import cn.vectory.calwidget.core.model.WeekStart
import cn.vectory.calwidget.core.storage.CalendarRepository
import cn.vectory.calwidget.core.storage.EventRepository
import cn.vectory.calwidget.core.storage.OutboxRepository
import cn.vectory.calwidget.core.sync.SyncCoordinator
import cn.vectory.calwidget.core.sync.SyncRunState
import cn.vectory.calwidget.core.sync.SyncSource
import cn.vectory.calwidget.data.settings.SyncDiagnostics
import cn.vectory.calwidget.di.AppGraph
import kotlinx.coroutines.Job
import cn.vectory.calwidget.data.settings.SettingsRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId
import java.time.temporal.TemporalAdjusters
import javax.inject.Inject

/** 视图模式：单日 / 三天 / 周 / 月。 */
enum class CalendarViewMode(val label: String, val days: Int) {
    DAY("单日", 1),
    THREE_DAY("三天", 3),
    WEEK("周", 7),
    MONTH("月", 0),
}

/**
 * 发出翻页 / 选中回调的 Pager 的身份：建立时的视图、周首日与代次。ViewModel 在同一临界区内核对，
 * 切换视图、改周首日（含同帧内改回原值）后旧 Pager 仍可能到达的回调一律丢弃。
 */
internal data class PagerIdentity(val mode: CalendarViewMode, val weekStart: WeekStart, val generation: Int)

/** 「今」点击时记下的目标：点击时现取的今天，以及发起它的 Pager 代次（切换视图 / 改周首日后旧目标作废）。 */
internal data class TodayLanding(val date: LocalDate, val generation: Int)

/** 第 [generation] 代 Pager 落页时应当选中的目标日期；目标属于其他代次（Pager 已被替换）则为空。 */
internal fun TodayLanding?.dateFor(generation: Int): LocalDate? = this?.takeIf { it.generation == generation }?.date

/** 落页 / 直接选中后的剩余目标：已选中目标日期（请求完成）或目标属于其他代次（Pager 已被替换）时清空，否则保留。 */
internal fun TodayLanding?.afterLanding(generation: Int, selected: LocalDate): TodayLanding? =
    this?.takeIf { it.generation == generation && it.date != selected }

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
        copy(mode = rebuilt.mode, anchorDate = rebuilt.anchorDate, selectedDate = rebuilt.selectedDate, weekStart = weekStart, pagerGeneration = pagerGeneration + 1)
    } else {
        withWeekStart(weekStart)
    }
    return anchored.copy(showLunar = showLunar)
}

/** 日历页数据状态。[window] 为当前已加载的日期区间（含翻页余量），[items] 为该区间内的实例。 */
data class CalendarUiState(
    val mode: CalendarViewMode = CalendarViewMode.MONTH,
    /** 当前可见窗口的首日（月视图为当月 1 日）。 */
    val anchorDate: LocalDate = LocalDate.now(),
    val selectedDate: LocalDate = LocalDate.now(),
    val weekStart: WeekStart = WeekStart.MONDAY,
    /** Pager 代次：每次实际切换视图或改周首日加一。参与 Pager 的组合键与回调校验。 */
    val pagerGeneration: Int = 0,
    val showLunar: Boolean = true,
    val calendars: List<Calendar> = emptyList(),
    val items: List<EventSchedule.Scheduled> = emptyList(),
    val windowStart: LocalDate = LocalDate.now(),
    val windowEnd: LocalDate = LocalDate.now(),
    val loading: Boolean = false,
) {
    val visibleCalendars: List<Calendar> get() = calendars.filter { it.isVisible }

    fun calendarById(id: String): Calendar? = calendars.firstOrNull { it.id == id }

    fun weekStartDay(): DayOfWeek = weekStart.dayOfWeek()

    /** 回调是否来自当前组合中的那一代 Pager。 */
    internal fun acceptsCallbacksFrom(page: PagerIdentity): Boolean =
        page.mode == mode && page.weekStart == weekStart && page.generation == pagerGeneration

    /** 当前视图所覆盖的日期（时间线视图）；月视图为当月 1 日。 */
    fun timelineDates(): List<LocalDate> = datesFor(anchorDate, mode, weekStartDay())

    /**
     * 当前分页下能否翻到 [date] 所在页。三日视图的分页起点由锚点决定，纪元附近比首页更早的日期不在任何页内；
     * 月视图的可翻页月份有限，末页网格之后的日期同样翻不到。「今」按钮此时无从定位，不应显示。
     */
    fun canPageTo(date: LocalDate): Boolean {
        if (mode == CalendarViewMode.MONTH) {
            val first = MonthGrid.cells(YearMonth.from(PagerEpoch.DATE), weekStartDay()).first().first()
            val last = MonthGrid.cells(YearMonth.from(PagerEpoch.monthFor(PagerEpoch.MONTH_PAGES - 1)), weekStartDay()).last().last()
            return date in first..last
        }
        val paging = TimelinePaging.of(mode, anchorDate, weekStartDay())
        return date in datesFor(paging.dateFor(paging.pageFor(date)), mode, weekStartDay())
    }

    /**
     * 切换到 [mode]：新视图以选中日为锚点，首屏页包含选中日；
     * 选中日超出 [mode] 的可翻页范围时夹到范围内最近的日期，保证标题与首屏一致。
     */
    /** 切换到 [mode]：以选中日为锚点落到包含它的页面。模式不变时不动（重选当前视图不重新定位）。 */
    fun switchedTo(mode: CalendarViewMode): CalendarUiState =
        if (mode == this.mode) this else anchoredOn(mode, selectedDate).copy(pagerGeneration = pagerGeneration + 1)

    /** 定位到 [date] 并选中它（外部跳转入口）：锚点取它所在页的首日，超出可翻页范围时同样夹到范围内最近的日期。 */
    fun showingDate(date: LocalDate): CalendarUiState = anchoredOn(mode, date)

    /**
     * 切到 [mode] 并定位到含 [date] 的页：月视图锚点为 [date] 所在月（夹到可翻页月份）并保留其网格内的选中日，
     * 否则夹到网格内最近的日期；时间轴视图锚点为含 [date]（夹到可翻页范围）的页首日。
     */
    internal fun anchoredOn(mode: CalendarViewMode, date: LocalDate): CalendarUiState {
        val weekStart = weekStartDay()
        val anchor = pageStartFor(mode, date.coerceIn(pageableRange(mode, weekStart)), weekStart)
        val target = if (mode == CalendarViewMode.MONTH) {
            val weeks = MonthGrid.cells(YearMonth.from(anchor), weekStart)
            date.coerceIn(weeks.first().first(), weeks.last().last())
        } else {
            // 夹到新视图首屏内最近的日期：三日视图的页纪元随锚点偏移，末页可能比固定纪元的范围多出一两天，
            // 夹取后的原日期仍在首屏内就保留它，超出末页则取末页最后一天。
            val dates = datesFor(anchor, mode, weekStart)
            when {
                date in dates -> date
                date > dates.last() -> dates.last()
                else -> dates.first()
            }
        }
        return copy(mode = mode, anchorDate = anchor, selectedDate = target)
    }

    /**
     * 周首日改为 [weekStart]：Pager 随之重建。按新周首日重排后选中日仍在当前页（月视图为当前网格）时停留原页，
     * 否则以选中日重新定位，避免选中日被挤出可见页。
     */
    fun withWeekStart(weekStart: WeekStart): CalendarUiState {
        if (weekStart == this.weekStart) return this
        val next = copy(weekStart = weekStart, pagerGeneration = pagerGeneration + 1)
        val page = if (mode == CalendarViewMode.MONTH) {
            val weeks = MonthGrid.cells(YearMonth.from(anchorDate), next.weekStartDay())
            listOf(weeks.first().first(), weeks.last().last())
        } else {
            // 与重建后的 Pager 同一套规则：按新周首日重排后实际显示的页（页码已夹到有效范围）。
            val paging = TimelinePaging.of(mode, anchorDate, next.weekStartDay())
            datesFor(paging.dateFor(paging.pageFor(anchorDate)), mode, next.weekStartDay())
        }
        return when {
            selectedDate !in page.first()..page.last() -> next.anchoredOn(mode, next.selectedDate)
            mode == CalendarViewMode.MONTH -> next
            else -> next.copy(anchorDate = page.first())
        }
    }

    /** 月历格点选：只接受当前代次 Pager、且仍在锚点月网格内的日期；翻页中途露出的相邻页格子不属于当前页，不选。 */
    internal fun selectMonthDate(page: PagerIdentity, date: LocalDate): CalendarUiState {
        if (!acceptsCallbacksFrom(page) || mode != CalendarViewMode.MONTH) return this
        val weeks = MonthGrid.cells(YearMonth.from(anchorDate), weekStartDay())
        return if (date in weeks.first().first()..weeks.last().last()) copy(selectedDate = date) else this
    }

    /**
     * 翻页落定在首日为 [pageStart] 的页面。月视图保留仍在新网格内的选中日，否则选中新月首日；[landing] 是「今」点击时记下的
     * 目标日期，落页网格内有它就选中它（跨页动画正常落到今天所在月；动画被手势接管后 [landing] 已被清除，按普通翻页处理）；
     * 时间轴视图没有可见的选中态：页内有今天时选中今天，否则选中页首日。
     */
    fun settledOn(pageStart: LocalDate, today: LocalDate, landing: LocalDate? = null): CalendarUiState {
        val selected = if (mode == CalendarViewMode.MONTH) {
            val weeks = MonthGrid.cells(YearMonth.from(pageStart), weekStartDay())
            val grid = weeks.first().first()..weeks.last().last()
            landing?.takeIf { it in grid } ?: selectedDate.takeIf { it in grid } ?: pageStart
        } else {
            datesFor(pageStart, mode, weekStartDay()).firstOrNull { it == today } ?: pageStart
        }
        return copy(anchorDate = pageStart, selectedDate = selected)
    }

    fun itemsOn(date: LocalDate, zone: ZoneId): List<EventSchedule.Scheduled> = items.filter { it.occurrence.covers(date, zone) }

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

@HiltViewModel
class CalendarViewModel @Inject constructor(
    private val events: EventRepository,
    private val calendars: CalendarRepository,
    private val outbox: OutboxRepository,
    private val settings: SettingsRepository,
    private val syncCoordinator: SyncCoordinator,
    icsEditor: IcsEditor,
    private val credentialStore: cn.vectory.calwidget.data.credential.CredentialStore,
) : ViewModel() {

    private val zone: ZoneId = ZoneId.systemDefault()
    private val schedule = EventSchedule(icsEditor, cn.vectory.calwidget.core.ical.DefaultRecurrenceExpander())

    // 冷启动与切换到月视图用同一套边界规则：今天超出可翻页月份（末页网格之后）时锚点落在末页，标题与网格一致。
    /** 今天按需取当前日期：ViewModel 跨午夜保留时，「今」与落页规则仍用真实的今天。 */
    private val today: LocalDate get() = LocalDate.now(zone)
    private val initialState = initialCalendarState(today)
    private val _state = MutableStateFlow(initialState)
    private var settingsApplied = false
    private var userTouched = false

    /** 「今」跨页动画的目标（日期 + 发起它的 Pager 代次）：动画正常落到含它的月页（或同月直接选中）时消费；用户开始拖动、
     * 动画被取消、切换视图 / 改周首日或界面重建时作废。数据刷新（onResume、详情关闭）不打断进行中的滑动。 */
    private var todayLanding: TodayLanding? = null
    val state: StateFlow<CalendarUiState> = _state.asStateFlow()

    private val _syncStatus = MutableStateFlow(SyncStatusUi())
    val syncStatus: StateFlow<SyncStatusUi> = _syncStatus.asStateFlow()

    /** 数据版本号：任何本地写入（详情页删除、编辑器保存、同步完成）后 +1 触发重载。 */
    private val dataVersion = MutableStateFlow(0L)

    init {
        viewModelScope.launch {
            combine(settings.settings, dataVersion) { s, v -> s to v }.collect { (s, _) ->
                val loadsData = _state.value.mode == CalendarViewMode.MONTH && _state.value.items.isEmpty()
                val untouched = !settingsApplied && !userTouched
                settingsApplied = true
                _state.update { it.withSettings(s.weekStart, s.showLunar, today, initialState, untouched) }
                // 周首日重建了 Pager（代次变化）：残留的「今」目标随之作废。
                if (todayLanding != null && todayLanding?.generation != _state.value.pagerGeneration) todayLanding = null
                loadCalendars()
                reload()
                if (loadsData) refreshSyncCounts()
            }
        }
        viewModelScope.launch {
            settings.syncDiagnostics.collect { diagnostics ->
                _syncStatus.update {
                    it.copy(diagnostics = diagnostics, lastSyncAtMs = diagnostics.successMs, lastSyncHadProblems = diagnostics.hasProblems)
                }
                loadCalendars()
                refreshSyncCounts()
            }
        }
        viewModelScope.launch {
            syncCoordinator.state.collect { run ->
                _syncStatus.update { it.copy(isSyncing = run != SyncRunState.IDLE, resetting = run == SyncRunState.RESETTING) }
                if (run == SyncRunState.IDLE) refreshSyncCounts()
            }
        }
    }

    fun refresh() {
        dataVersion.update { it + 1 }
        viewModelScope.launch { refreshSyncCounts() }
    }

    /** 「今」被点击：记下目标日期（点击时现取今天）与发起它的 Pager 代次，返回给 Pager 作为滑动目标。 */
    fun requestReturnToToday(): LocalDate = LocalDate.now(zone).also { todayLanding = TodayLanding(it, _state.value.pagerGeneration) }

    /** 「今」的滑动没能完成（用户拖动接管、切换视图 / 改周首日使 Pager 被替换、动画被取消）：丢弃目标，落页按普通翻页处理。 */
    fun cancelTodayLanding() {
        todayLanding = null
    }

    /** 界面重建后 Pager 回到落定页、不再有待完成的滑动（跳转请求本身不随重建保留）：丢弃残留的「今」目标。 */
    fun onPagerRecreated() {
        todayLanding = null
    }

    /** 切换视图：以当前选中日为锚点，[mode] 与 [CalendarUiState.anchorDate] 同一次更新写入，首帧即落在含选中日的页。 */
    fun setMode(mode: CalendarViewMode) {
        if (_state.value.mode == mode) return
        userTouched = true
        todayLanding = null
        _state.update { it.switchedTo(mode) }
        reload()
    }

    fun goToToday() = showDate(LocalDate.now(zone))

    /** 翻页落定：新的窗口首日。[page] 是发出回调的 Pager 建立时的身份；切换视图 / 改周首日（含同帧内改回原值）后旧 Pager 的过期回调丢弃。 */
    internal fun onPageSettled(page: PagerIdentity, date: LocalDate) {
        val before = _state.value
        // 只有发起「今」的那一代 Pager 的落页才消费目标；旧代次残留的目标直接作废。
        val landing = todayLanding.dateFor(page.generation)
        _state.update { current -> if (current.acceptsCallbacksFrom(page)) current.settledOn(date, today, landing) else current }
        val after = _state.value
        if (!after.acceptsCallbacksFrom(page)) return
        // 当前代次 Pager 的任何滚动结束（含拖动后回弹到原页）都算用户操作过。
        userTouched = true
        todayLanding = todayLanding.afterLanding(page.generation, after.selectedDate)
        // 只看锚点与选中日是否变化（落回原页时状态不变，不重复加载同一窗口）；后台加载写入 loading 不算用户翻页。
        if (before.anchorDate != after.anchorDate || before.selectedDate != after.selectedDate) reload()
    }

    /** 月历格选中（含「今」已在今天所在月时的直接选中）；只接受仍挂载的那一代月 Pager 的回调，迟到的回调丢弃。 */
    internal fun selectMonthDate(page: PagerIdentity, date: LocalDate) {
        val current = _state.value
        if (current.acceptsCallbacksFrom(page) && current.mode == CalendarViewMode.MONTH) userTouched = true
        _state.update { it.selectMonthDate(page, date) }
        // 同月点「今」没有落页回调：选中即消费目标，之后的普通翻页不会再被当成「今」落页。
        todayLanding = todayLanding.afterLanding(page.generation, date)
    }

    /** 跳转到指定日期（例如从「今天」或外部 deep link）。 */
    fun showDate(date: LocalDate) {
        _state.update { it.showingDate(date) }
        reload()
    }

    fun requestSync() = AppGraph.requestSyncIfConfigured(SyncSource.MANUAL)

    suspend fun refreshAfterQuickCreate() {
        var reload = reload()
        do {
            reload.join()
            val latest = reloadJob
            if (latest == null || latest === reload) break
            reload = latest
        } while (true)
        refreshSyncCounts()
    }

    private suspend fun refreshSyncCounts() = withContext(Dispatchers.IO) {
        val pending = outbox.listAll().size
        val conflicts = events.listConflicts()
        val hasAccount = credentialStore.isAvailable
        _syncStatus.update {
            it.copy(
                pendingCount = pending,
                conflictCount = conflicts.size,
                firstConflictId = conflicts.firstOrNull()?.id,
                hasAccount = hasAccount,
            )
        }
    }

    private fun loadCalendars() {
        viewModelScope.launch {
            val list = withContext(Dispatchers.IO) { calendars.list() }
            _state.update { it.copy(calendars = list) }
            reload()
        }
    }

    private var reloadJob: Job? = null

    private fun reload(): Job {
        val s = _state.value
        val (start, end) = windowFor(s.mode, s.anchorDate, s.weekStart)
        reloadJob?.cancel()
        return viewModelScope.launch(Dispatchers.IO) {
            _state.update { it.copy(loading = true) }
            val visibleIds = _state.value.visibleCalendars.map { it.id }
            val rows = if (visibleIds.isEmpty()) emptyList() else {
                val startMs = start.atStartOfDay(zone).toInstant().toEpochMilli()
                val endMs = end.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
                events.listInRange(startMs, endMs, visibleIds) + events.listRecurringMasters().filter { it.calendarId in visibleIds }
            }
            val items = schedule.occurrences(rows, start.atStartOfDay(zone).toInstant(), end.plusDays(1).atStartOfDay(zone).toInstant(), zone)
            withContext(Dispatchers.Main.immediate) {
                _state.update { it.copy(items = items, windowStart = start, windowEnd = end, loading = false) }
            }
        }.also { reloadJob = it }
    }

    private fun windowFor(mode: CalendarViewMode, anchor: LocalDate, weekStart: WeekStart): Pair<LocalDate, LocalDate> = when (mode) {
        CalendarViewMode.MONTH -> anchor.withDayOfMonth(1).minusDays(7) to anchor.withDayOfMonth(1).plusMonths(1).plusDays(7)
        CalendarViewMode.WEEK -> {
            val start = anchor.with(TemporalAdjusters.previousOrSame(weekStart.dayOfWeek()))
            start.minusDays(7) to start.plusDays(14)
        }
        else -> anchor.minusDays(3) to anchor.plusDays(mode.days + 3L)
    }
}

private fun Occurrence.covers(date: LocalDate, zone: ZoneId): Boolean {
    val o = this
    if (o.allDay) return !o.allDayStart!!.isAfter(date) && o.allDayEndExcl!!.isAfter(date)
    val dayStart = date.atStartOfDay(zone).toInstant()
    val dayEnd = date.plusDays(1).atStartOfDay(zone).toInstant()
    return o.start < dayEnd && o.end > dayStart
}

private fun WeekStart.dayOfWeek(): DayOfWeek = when (this) {
    WeekStart.MONDAY -> DayOfWeek.MONDAY
    WeekStart.SUNDAY -> DayOfWeek.SUNDAY
}
