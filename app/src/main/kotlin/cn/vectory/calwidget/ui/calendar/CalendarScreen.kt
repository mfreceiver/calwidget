package cn.vectory.calwidget.ui.calendar

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.hideFromAccessibility
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import cn.vectory.calwidget.ui.common.EventText
import cn.vectory.calwidget.ui.detail.EventDetailSheet
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.lifecycle.viewmodel.compose.viewModel
import cn.vectory.calwidget.ui.quickcreate.QuickCreateHost
import cn.vectory.calwidget.ui.quickcreate.QuickCreateRequest
import cn.vectory.calwidget.ui.editor.DraftHandoff
import cn.vectory.calwidget.ui.quickcreate.QuickCreateSheet
import cn.vectory.calwidget.ui.settings.SyncReportSummary
import kotlinx.coroutines.delay
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime

/** 顶栏 / 空白格动作回调。`onOpenDetail` 供路由方式打开详情（当前日历页内部使用叠加 sheet，保持翻页状态）。 */
class CalendarActions(
    val onOpenSettings: () -> Unit,
    val onOpenAccount: () -> Unit,
    val onOpenSyncSettings: () -> Unit,
    val onOpenFullEditor: (DraftHandoff.Pending) -> Unit,
    val onOpenDetail: (eventId: String, conflict: Boolean) -> Unit,
    val onOpenEditor: (eventId: String) -> Unit = {},
)

/**
 * 日历主界面：顶栏、可翻页的四种日历视图与快捷新建入口。
 * 点击事件 → 叠加的查看模式 sheet；点击空白格 → 快捷创建（预填日期与半小时时刻）。
 */
@Composable
fun CalendarScreen(actions: CalendarActions, modifier: Modifier = Modifier) {
    val vm: CalendarViewModel = hiltViewModel()
    val quickCreate: QuickCreateHost = viewModel()
    val quickRequest by quickCreate.request.collectAsStateWithLifecycle()
    var showSyncFailure by rememberSaveable { mutableStateOf(false) }
    val state by vm.state.collectAsStateWithLifecycle()
    val sync by vm.syncStatus.collectAsStateWithLifecycle()
    val zone = ZoneId.systemDefault()
    // 「今」的跳转请求属于发起它的那一代 Pager：切换视图 / 改周首日（含同帧内改回原值）后新 Pager 不会读到旧请求。
    var jump by remember(state.mode, state.weekStart, state.pagerGeneration) { mutableStateOf<LocalDate?>(null) }
    var detail by remember { mutableStateOf<Pair<String, Long?>?>(null) }

    // 首次组合（含界面重建后）Pager 回到落定页、没有待完成的滑动：丢弃残留的「今」目标；之后每次回到前台只刷新数据，不打断进行中的滑动。
    var firstResume = remember { true }
    LifecycleResumeEffect(Unit) {
        if (firstResume) {
            firstResume = false
            vm.onPagerRecreated()
        }
        vm.refresh()
        onPauseOrDispose { }
    }
    val dates = remember(state.mode, state.anchorDate, state.weekStart) { state.timelineDates() }
    // 今天随状态变化重新取值，并在午夜刷新一次：页面长时间停在今天所在月时「今」按钮的显隐不会停留在前一天。
    var dayTick by remember { mutableIntStateOf(0) }
    LaunchedEffect(zone) {
        while (true) {
            val now = ZonedDateTime.now(zone)
            delay(java.time.Duration.between(now, now.toLocalDate().plusDays(1).atStartOfDay(zone)).toMillis())
            dayTick++
        }
    }
    val today = remember(dayTick, state) { LocalDate.now(zone) }
    val (title, subtitle) = topBarTitle(state.mode, dates, showLunar = state.showLunar, zone = zone)

    val timelineCallbacks = remember(actions) {
        TimelineCallbacks(
            onOpenDetail = { id, occ -> detail = id to occ },
            onCreateAt = { date, time -> quickCreate.open(QuickCreateRequest(date.toString(), time.toString(), null)) },
        )
    }
    val openDetail: (String, Long?) -> Unit = remember(actions) { { id, occ -> detail = id to occ } }
    val topBar = TopBarCallbacks(
        onMode = vm::setMode,
        onSyncTap = {
            val first = sync.firstConflictId
            when {
                !sync.hasAccount -> actions.onOpenAccount()
                first != null -> actions.onOpenDetail(first, true)
                sync.isSyncing -> Unit
                sync.lastSyncHadProblems -> showSyncFailure = true
                else -> vm.requestSync()
            }
        },
        onSettings = actions.onOpenSettings,
    )
    val showReturnToToday = shouldShowReturnToToday(
        mode = state.mode,
        anchorDate = state.anchorDate,
        selectedDate = state.selectedDate,
        dates = dates,
        today = today,
    ) && state.canPageTo(today)

    Scaffold(
        modifier = modifier,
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
                                if (showReturnToToday && jump == null) jump = vm.requestReturnToToday()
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
                    onClick = {
                        val date = when (state.mode) {
                            CalendarViewMode.MONTH -> state.selectedDate
                            CalendarViewMode.WEEK, CalendarViewMode.THREE_DAY -> if (today in dates) today else dates.first()
                            CalendarViewMode.DAY -> state.anchorDate
                        }
                        quickCreate.open(QuickCreateRequest(date.toString(), null, null))
                    },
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
            key(state.mode, state.weekStart, state.pagerGeneration) {
                // 落页与选中回调带上 Pager 的身份：切换视图 / 改周首日的同一帧内，旧 Pager 仍可能落页或补选。
                val pager = PagerIdentity(state.mode, state.weekStart, state.pagerGeneration)
                val monthCallbacks = remember(openDetail, pager) {
                    MonthCallbacks(onSelect = { date -> vm.selectMonthDate(pager, date) }, onOpenDetail = openDetail)
                }
                if (state.mode == CalendarViewMode.MONTH) {
                    MonthPager(
                        state = state, zone = zone, today = today, jump = jump, onJumpConsumed = { jump = null },
                        onSettled = { date -> vm.onPageSettled(pager, date) }, onUserDrag = vm::cancelTodayLanding, onJumpAbandoned = vm::cancelTodayLanding, callbacks = monthCallbacks,
                    )
                } else {
                    TimelinePager(
                        state = state, zone = zone, jump = jump, onJumpConsumed = { jump = null },
                        onSettled = { date -> vm.onPageSettled(pager, date) }, callbacks = timelineCallbacks, showLunar = state.showLunar,
                    )
                }
            }
            if (state.loading && state.items.isEmpty()) {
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

    detail?.let { (id, occ) ->
        EventDetailSheet(
            eventId = id,
            occurrenceStart = occ,
            onEdit = { eventId -> detail = null; actions.onOpenEditor(eventId) },
            onDismiss = { detail = null; vm.refresh() },
        )
    }
}
