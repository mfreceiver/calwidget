package cn.vectory.calwidget.ui.calendar

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import cn.vectory.calwidget.ui.common.EventText
import cn.vectory.calwidget.ui.detail.EventDetailSheet
import cn.vectory.calwidget.ui.theme.CalWidgetColors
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
 * 日历主界面：顶栏、可翻页的四种日历视图与快捷新建入口。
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
    val today = LocalDate.now(zone)
    val (title, subtitle) = topBarTitle(state.mode, dates, showLunar = state.showLunar, zone = zone)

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
        )
    }
    val topBar = TopBarCallbacks(
        onMode = vm::setMode,
        onSyncTap = {
            val first = sync.firstConflictId
            if (first != null) detail = first to null else vm.requestSync()
        },
        onSettings = actions.onOpenSettings,
    )
    val showReturnToToday = shouldShowReturnToToday(
        mode = state.mode,
        anchorDate = state.anchorDate,
        selectedDate = state.selectedDate,
        dates = dates,
        today = today,
    )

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
                AnimatedVisibility(
                    visible = showReturnToToday,
                    enter = fadeIn() + scaleIn(initialScale = 0.8f),
                    exit = fadeOut() + scaleOut(targetScale = 0.8f),
                ) {
                    val primary = MaterialTheme.colorScheme.primary
                    val frame = RoundedCornerShape(5.dp)
                    SmallFloatingActionButton(
                        onClick = {
                            val target = LocalDate.now(zone)
                            if (state.mode == CalendarViewMode.MONTH) vm.selectDate(target)
                            jump = target
                        },
                        shape = RoundedCornerShape(14.dp),
                        containerColor = CalWidgetColors.cardContainer,
                        contentColor = primary,
                        elevation = FloatingActionButtonDefaults.elevation(defaultElevation = 3.dp),
                        modifier = Modifier.semantics { contentDescription = "回到今天，${EventText.monthDay(today)}" },
                    ) {
                        Box(
                            Modifier.size(22.dp).clip(frame).border(1.25.dp, primary, frame).clearAndSetSemantics { },
                            contentAlignment = Alignment.Center,
                        ) {
                            Box(Modifier.align(Alignment.TopCenter).padding(top = 4.dp).width(12.dp).height(1.dp).background(primary))
                            Text(
                                today.dayOfMonth.toString(),
                                modifier = Modifier.padding(top = 3.dp),
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.SemiBold,
                                color = primary,
                                maxLines = 1,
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
                        actions.onOpenQuickCreate(date, null)
                    },
                    shape = RoundedCornerShape(16.dp),
                    containerColor = MaterialTheme.colorScheme.primaryContainer,
                    contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                ) {
                    Icon(Icons.Outlined.Add, contentDescription = "新建日程")
                }
            }
        },
    ) { padding ->
        Box(Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding)) {
            key(state.mode, state.weekStart) {
                if (state.mode == CalendarViewMode.MONTH) {
                    MonthPager(
                        state = state, zone = zone, jump = jump, onJumpConsumed = { jump = null },
                        onSettled = vm::onPageSettled, callbacks = monthCallbacks,
                    )
                } else {
                    TimelinePager(
                        state = state, zone = zone, jump = jump, onJumpConsumed = { jump = null },
                        onSettled = vm::onPageSettled, callbacks = timelineCallbacks, showLunar = state.showLunar,
                    )
                }
            }
            if (state.loading && state.items.isEmpty()) {
                Text("加载中…", Modifier.align(Alignment.Center))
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
