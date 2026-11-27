package cn.vectory.calwidget.ui.calendar

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import cn.vectory.calwidget.ui.detail.EventDetailSheet
import kotlinx.coroutines.delay
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId

/** 顶栏 / 空白格动作回调。`onOpenDetail` 供路由方式打开详情（当前日历页内部使用叠加 sheet，保持翻页状态）。 */
class CalendarActions(
    val onOpenSettings: () -> Unit,
    val onOpenQuickCreate: (date: LocalDate?, time: LocalTime?) -> Unit,
    val onOpenDetail: (eventId: String, conflict: Boolean) -> Unit,
    val onOpenEditor: (eventId: String) -> Unit = {},
)

/**
 * 日历主界面：顶栏（年月标题 / 单日·三天·周·月切换 / 今天 / 同步状态 / 新建 / 设置）+ 可翻页的日历视图。
 * 点击事件 → 叠加的查看模式 sheet；点击空白格 → 快捷创建（预填日期与半小时时刻）。
 */
@Composable
fun CalendarScreen(actions: CalendarActions, modifier: Modifier = Modifier) {
    val vm: CalendarViewModel = hiltViewModel()
    val state by vm.state.collectAsStateWithLifecycle()
    val sync by vm.syncStatus.collectAsStateWithLifecycle()
    val zone = ZoneId.systemDefault()
    var jump by remember { mutableStateOf<LocalDate?>(null) }
    var detail by remember { mutableStateOf<Pair<String, Long?>?>(null) }

    LifecycleResumeEffect(Unit) {
        vm.refresh()
        onPauseOrDispose { }
    }
    LaunchedEffect(Unit) {
        while (true) {
            vm.pollSyncStatus()
            delay(2_000)
        }
    }

    val dates = remember(state.mode, state.anchorDate, state.weekStart) { state.timelineDates() }
    val (title, subtitle) = topBarTitle(state.mode, if (state.mode == CalendarViewMode.MONTH) listOf(state.anchorDate.withDayOfMonth(1)) else dates)

    val timelineCallbacks = remember(actions) {
        TimelineCallbacks(
            onOpenDetail = { id, occ -> detail = id to occ },
            onCreateAt = { date, time -> actions.onOpenQuickCreate(date, time) },
        )
    }
    val monthCallbacks = remember(actions) {
        MonthCallbacks(
            onSelect = vm::selectDate,
            onOpenDetail = { id, occ -> detail = id to occ },
            onCreateOn = { date -> actions.onOpenQuickCreate(date, null) },
        )
    }
    val topBar = TopBarCallbacks(
        onMode = vm::setMode,
        onToday = { jump = LocalDate.now(zone); vm.selectDate(LocalDate.now(zone)) },
        onPrev = { jump = step(state, -1) },
        onNext = { jump = step(state, +1) },
        onSyncTap = {
            val first = sync.firstConflictId
            if (first != null) detail = first to null else vm.requestSync()
        },
        onAdd = {
            val date = if (state.mode == CalendarViewMode.MONTH) state.selectedDate else state.anchorDate
            actions.onOpenQuickCreate(date, null)
        },
        onSettings = actions.onOpenSettings,
    )

    Scaffold(
        modifier = modifier,
        topBar = { CalendarTopBar(title = title, subtitle = subtitle, mode = state.mode, sync = sync, callbacks = topBar) },
    ) { padding ->
        androidx.compose.foundation.layout.Box(Modifier.fillMaxSize().padding(padding)) {
            androidx.compose.runtime.key(state.mode) {
                if (state.mode == CalendarViewMode.MONTH) {
                    MonthPager(
                        state = state, zone = zone, jump = jump, onJumpConsumed = { jump = null },
                        onSettled = vm::onPageSettled, callbacks = monthCallbacks,
                    )
                } else {
                    TimelinePager(
                        state = state, zone = zone, jump = jump, onJumpConsumed = { jump = null },
                        onSettled = vm::onPageSettled, callbacks = timelineCallbacks,
                    )
                }
            }
            if (state.loading && state.items.isEmpty()) {
                Text("加载中…", Modifier.align(androidx.compose.ui.Alignment.Center))
            }
        }
    }

    detail?.let { (id, occ) ->
        EventDetailSheet(
            eventId = id,
            occurrenceStart = occ,
            onEdit = { eventId -> detail = null; actions.onOpenEditor(eventId) },
            onDismiss = { detail = null },
        )
    }
}

private fun step(state: CalendarUiState, direction: Int): LocalDate = when (state.mode) {
    CalendarViewMode.MONTH -> state.anchorDate.withDayOfMonth(1).plusMonths(direction.toLong())
    CalendarViewMode.WEEK -> state.anchorDate.plusWeeks(direction.toLong())
    else -> state.anchorDate.plusDays(direction.toLong() * state.mode.days)
}
