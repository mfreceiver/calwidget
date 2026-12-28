package cn.vectory.calwidget.ui.calendar

import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.wrapContentSize
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.TextButton
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.FloatingActionButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SmallFloatingActionButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.hideFromAccessibility
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import cn.vectory.calwidget.ui.common.EventText
import cn.vectory.calwidget.ui.detail.EventDetailSheet
import cn.vectory.calwidget.ui.detail.DetailTarget
import cn.vectory.calwidget.core.series.Completeness
import cn.vectory.calwidget.core.series.OccurrenceId
import cn.vectory.calwidget.core.series.DefaultOccurrenceIdCodec
import cn.vectory.calwidget.data.PARTIAL_AGENDA_TEXT
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.lifecycle.viewmodel.compose.viewModel
import cn.vectory.calwidget.ui.quickcreate.QuickCreateHost
import cn.vectory.calwidget.ui.quickcreate.QuickCreateRequest
import cn.vectory.calwidget.ui.editor.DraftHandoff
import cn.vectory.calwidget.ui.quickcreate.QuickCreateSheet
import cn.vectory.calwidget.ui.settings.SyncReportSummary
import kotlinx.coroutines.delay
import java.time.LocalDate
import java.time.ZonedDateTime

/** 顶栏 / 空白格动作回调。`onOpenDetail` 供路由方式打开详情（当前日历页内部使用叠加 sheet，保持翻页状态）。 */
class CalendarActions(
    val onOpenSettings: () -> Unit,
    val onOpenAccount: () -> Unit,
    val onOpenSyncSettings: () -> Unit,
    val onOpenFullEditor: (DraftHandoff.Pending) -> Unit,
    val onOpenRecovery: (eventId: String) -> Unit,
    val onOpenEditor: (eventId: String, occurrence: OccurrenceId?) -> Unit = { _, _ -> },
)

/**
 * 日历主界面：顶栏、三种视图（月 / 周 / 列表，胶囊循环切换）与快捷新建入口。
 * 点击色块 → 叠加的查看模式 sheet；点击月 / 周网格的空白处 → 快捷创建（预填该日期）。
 */
@Composable
fun CalendarScreen(actions: CalendarActions, modifier: Modifier = Modifier) {
    val vm: CalendarViewModel = hiltViewModel()
    val quickCreate: QuickCreateHost = viewModel()
    val quickRequest by quickCreate.request.collectAsStateWithLifecycle()
    var showSyncFailure by rememberSaveable { mutableStateOf(false) }
    val state by vm.state.collectAsStateWithLifecycle()
    val positions = rememberSaveableStateHolder()
    var suspendedPosition by rememberSaveable { mutableStateOf<Int?>(null) }
    var previousPosition by rememberSaveable { mutableIntStateOf(state.positionGeneration) }
    SideEffect {
        if (previousPosition != state.positionGeneration) {
            positions.removeState(previousPosition)
            previousPosition = state.positionGeneration
        }
    }
    // 「今」的跳转请求属于发起它的那一代 Pager：切换视图 / 改周首日（含同帧内改回原值）后新 Pager 不会读到旧请求。
    var jump by remember(state.mode, state.weekStart, state.pagerGeneration) { mutableStateOf<LocalDate?>(null) }
    var detail by rememberSaveable { mutableStateOf<String?>(null) }
    var listVisible by remember(state.positionGeneration) { mutableStateOf<ClosedRange<LocalDate>?>(null) }

    LifecycleResumeEffect(Unit) {
        vm.refresh()
        onPauseOrDispose { }
    }

    val year = state.yearPickerYear
    if (year != null) {
        val session = state.pagerGeneration
        val close = { vm.dismissYearPicker(session) }
        BackHandler(onBack = close)
        key(session) {
            YearPicker(
                year = year,
                bounds = pageableMonths,
                onSettle = { vm.settleYearPicker(session, it) },
                onSelect = { vm.selectYearMonth(session, it) },
                onClose = close,
                modifier = modifier.calendarContentFade(),
            )
        }
        return
    }

    val sync by vm.syncStatus.collectAsStateWithLifecycle()
    val zone = state.zone
    val returningFromYearPicker = remember { suspendedPosition != null }
    val restoringAgendaPosition = state.restoresAgendaPosition(suspendedPosition)
    val waitForAgendaRead = restoringAgendaPosition && state.loading && !state.hasRead
    if (!waitForAgendaRead) SideEffect { suspendedPosition = null }
    // 今天随状态变化重新取值，并在午夜刷新一次：页面长时间停在今天所在月时「今」按钮的显隐不会停留在前一天。
    var dayTick by remember { mutableIntStateOf(0) }
    LaunchedEffect(zone) {
        while (true) {
            val now = ZonedDateTime.now(zone)
            delay(java.time.Duration.between(now, now.toLocalDate().plusDays(1).atStartOfDay(zone)).toMillis().coerceAtLeast(1L))
            dayTick++
        }
    }
    val today = remember(dayTick, state) { LocalDate.now(zone) }
    val (title, subtitle) = topBarTitle(state.mode, state.anchorDate)

    val openDetail: (OccurrenceId) -> Unit = remember { { id -> detail = DefaultOccurrenceIdCodec.encode(id) } }
    // 月 / 周网格点空白处：以该日期新建日程（不预填时间，由快捷创建按今天 / 其他日期的规则给出默认时间）。
    val createAt: (LocalDate) -> Unit = remember(actions) { { date -> quickCreate.open(QuickCreateRequest(date.toString(), null, null)) } }
    val topBar = TopBarCallbacks(
        onMode = { vm.cycleMode() },
        onSyncTap = {
            val first = sync.firstConflictId
            when {
                !sync.hasAccount -> actions.onOpenAccount()
                first != null -> actions.onOpenRecovery(first)
                sync.isSyncing -> Unit
                sync.lastSyncHadProblems -> showSyncFailure = true
                else -> vm.requestSync()
            }
        },
        onSettings = actions.onOpenSettings,
        onOpenYearPicker = {
            if (quickRequest == null && !showSyncFailure && detail == null && vm.openYearPicker()) {
                suspendedPosition = state.positionGeneration
                jump = null
            }
        },
    )
    val visibleRange = when (state.mode) {
        CalendarViewMode.MONTH -> monthGridRange(state.anchorDate, state.weekStartDay())
        CalendarViewMode.WEEK -> state.anchorDate..state.anchorDate.plusDays(6)
        CalendarViewMode.LIST -> listVisible ?: (state.selectedDate..state.selectedDate)
    }
    val showReturnToToday = shouldShowReturnToToday(visibleRange, today) && state.canPageTo(today)

    Scaffold(
        modifier = if (returningFromYearPicker) modifier.calendarContentFade() else modifier,
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            CalendarTopBar(
                title = title,
                subtitle = subtitle,
                mode = state.mode,
                sync = sync,
                callbacks = topBar,
            )
        },
        floatingActionButton = {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                val returnButtonSize = 44.dp
                val shadowPadding = 16.dp
                AnimatedVisibility(
                    visible = showReturnToToday,
                    modifier = Modifier
                        .size(returnButtonSize)
                        .wrapContentSize(align = Alignment.Center, unbounded = true),
                    enter = fadeIn() + scaleIn(initialScale = 0.8f),
                    exit = fadeOut() + scaleOut(targetScale = 0.8f),
                ) {
                    // 阴影随按钮一起淡化，留白只扩展动画层。
                    Box(Modifier.padding(shadowPadding)) {
                        SmallFloatingActionButton(
                            onClick = {
                                // 目标日期由 ViewModel 在点击时现取（回调可能跨过午夜才触发），并记为落页目标。
                                if (showReturnToToday && jump == null) jump = vm.today()
                            },
                            shape = CircleShape,
                            containerColor = MaterialTheme.colorScheme.secondaryContainer,
                            contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                            elevation = FloatingActionButtonDefaults.elevation(defaultElevation = 3.dp),
                            modifier = Modifier
                                .size(returnButtonSize)
                                .semantics {
                                    if (showReturnToToday) {
                                        contentDescription = "回到今天，${EventText.monthDay(today)}"
                                    } else {
                                        hideFromAccessibility()
                                    }
                                },
                        ) {
                            Text(
                                "今",
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.SemiBold,
                                modifier = Modifier.clearAndSetSemantics { },
                            )
                        }
                    }
                }
                FloatingActionButton(
                    onClick = { quickCreate.open(QuickCreateRequest(state.selectedDate.toString(), null, null)) },
                    shape = CircleShape,
                    containerColor = MaterialTheme.colorScheme.primaryContainer,
                    contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                ) {
                    Icon(Icons.Outlined.Add, contentDescription = "新建日程")
                }
            }
        },
    ) { padding ->
        Box(Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding)) {
            if (!waitForAgendaRead) positions.SaveableStateProvider(state.positionGeneration) {
                // 落页与选中回调带上 Pager 的身份：切换视图 / 改周首日的同一帧内，旧 Pager 仍可能落页或补选。
                val pager = PagerIdentity(state.mode, state.weekStart, state.pagerGeneration)
                val latestPager by rememberUpdatedState(pager)
                val select: (LocalDate) -> Unit = remember { { date -> vm.selectPageDate(latestPager, date) } }
                val onSettled: (LocalDate, LocalDate?) -> Unit = remember { { date, landing -> vm.onPageSettled(latestPager, date, landing) } }
                when (state.mode) {
                    CalendarViewMode.MONTH -> MonthPager(
                        state = state, zone = zone, today = today, jump = jump, onJumpConsumed = { jump = null },
                        onSettled = onSettled,
                        callbacks = MonthCallbacks(
                            onSelect = select,
                            onCreateAt = createAt,
                            onOpenDetail = openDetail,
                            onOverflow = { date -> vm.openDateIn(pager, CalendarViewMode.LIST, date) },
                        ),
                    )
                    CalendarViewMode.WEEK -> WeekPager(
                        state = state, zone = zone, today = today, jump = jump, onJumpConsumed = { jump = null },
                        onSettled = onSettled,
                        callbacks = WeekCallbacks(
                            onSelect = select,
                            onCreateAt = createAt,
                            onOpenDetail = openDetail,
                            onOverflow = { date -> vm.openDateIn(pager, CalendarViewMode.LIST, date) },
                            onJump = { date -> if (jump == null) jump = date },
                            onOpenMonth = { date -> vm.openDateIn(pager, CalendarViewMode.MONTH, date) },
                        ),
                    )
                    CalendarViewMode.LIST -> AgendaList(
                        state = state, zone = zone, today = today, jump = jump, onJumpConsumed = { jump = null },
                        restoringPosition = restoringAgendaPosition,
                        callbacks = AgendaCallbacks(
                            onOpenDetail = openDetail,
                            onVisibleRange = { first, last ->
                                listVisible = first..last
                                vm.onAgendaVisibleDay(pager, first)
                            },
                            onReachEdge = { towardPast, towardFuture -> vm.extendAgenda(pager, towardPast, towardFuture) },
                            onMore = { towardPast, towardFuture -> vm.extendAgenda(pager, towardPast, towardFuture, force = true) },
                            prepareJump = { request -> vm.prepareAgendaJump(pager, request) },
                            commitJump = vm::commitAgendaJump,
                            finishJump = vm::finishAgendaJump,
                        ),
                    )
                }
            }
            if (state.read.occurrences.completeness is Completeness.Partial) {
                Text(PARTIAL_AGENDA_TEXT, modifier = Modifier.align(Alignment.TopCenter)
                    .background(MaterialTheme.colorScheme.surface).padding(horizontal = 8.dp, vertical = 4.dp),
                    style = MaterialTheme.typography.labelMedium)
            }
            if (state.loading && state.read.occurrences.items.isEmpty()) {
                Text("加载中…", Modifier.align(Alignment.Center))
            }
        }
    }

    quickRequest?.let { request ->
        key(request.sessionId) {
            QuickCreateSheet(
                vm = quickCreate.editor(request),
                onCancelled = { quickCreate.close(request.sessionId) },
                onOpenFullEditor = { pending ->
                    if (quickCreate.close(request.sessionId)) actions.onOpenFullEditor(pending)
                },
                onSaved = {
                    vm.refreshAfterQuickCreate()
                    quickCreate.close(request.sessionId, saved = true)
                },
            )
        }
    }

    if (showSyncFailure) {
        // 鉴权 / 证书问题原地重试只会再次失败：主按钮直达账户设置
        val needsCredentials = sync.diagnostics.requiresCredentials
        AlertDialog(
            onDismissRequest = { showSyncFailure = false },
            title = { Text("同步失败") },
            text = {
                Column(
                    Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(sync.diagnostics.attemptMs?.let { "上次尝试 ${SyncReportSummary.formatSyncTime(it, zone)}" }
                        ?: "上次尝试时间未知")
                    SyncReportSummary.reasons(sync.diagnostics).forEach { Text(it) }
                }
            },
            confirmButton = {
                if (needsCredentials) {
                    TextButton(onClick = { showSyncFailure = false; actions.onOpenAccount() }) { Text("去账户设置") }
                } else {
                    TextButton(onClick = { showSyncFailure = false; vm.requestSync() }) { Text("立即重试") }
                }
            },
            dismissButton = {
                if (needsCredentials) {
                    TextButton(onClick = { showSyncFailure = false }) { Text("关闭") }
                } else {
                    TextButton(onClick = { showSyncFailure = false; actions.onOpenSyncSettings() }) { Text("同步设置") }
                }
            },
        )
    }

    detail?.let { target ->
        EventDetailSheet(
            target = DetailTarget.Token(target),
            onRecover = { id -> detail = null; actions.onOpenRecovery(id) },
            onEdit = { eventId, occurrence ->
                detail = null
                actions.onOpenEditor(eventId, occurrence)
            },
            onDismiss = { detail = null; vm.refresh() },
        )
    }
}

@Composable
private fun Modifier.calendarContentFade(): Modifier {
    val alpha = remember { Animatable(0f) }
    LaunchedEffect(alpha) { alpha.animateTo(1f, tween(150)) }
    return graphicsLayer { this.alpha = alpha.value }
}
