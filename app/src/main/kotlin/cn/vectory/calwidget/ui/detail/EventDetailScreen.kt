package cn.vectory.calwidget.ui.detail

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.SheetValue
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.DisposableEffect
import cn.vectory.calwidget.core.series.OccurrenceId
import cn.vectory.calwidget.di.DetailEntryPoint
import cn.vectory.calwidget.ui.theme.CalWidgetColors
import dagger.hilt.android.EntryPointAccessors

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun EventDetailScreen(
    onOpenEditor: (eventId: String, occurrence: OccurrenceId?) -> Unit,
    onOpenRecovery: (eventId: String) -> Unit,
    onClosed: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val viewModel: RoutedEventDetailViewModel = hiltViewModel()
    Box(modifier.fillMaxSize()) {
        EventDetailSheet(
            viewModel = viewModel,
            onEdit = onOpenEditor,
            onRecover = onOpenRecovery,
            onDismiss = onClosed,
        )
    }
}

/**
 * 叠加在日历页上的事件详情 sheet；不走路由，保持日历页组合状态（翻页位置、滚动位置）。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun EventDetailSheet(
    target: DetailTarget,
    onEdit: (eventId: String, occurrence: OccurrenceId?) -> Unit,
    onRecover: (eventId: String) -> Unit,
    onDismiss: () -> Unit,
    fromWidget: Boolean = false,
    onOpenApp: (OccurrenceId) -> Unit = {},
    onResolved: (OccurrenceId) -> Unit = {},
) {
    val context = LocalContext.current.applicationContext
    val entry = remember { EntryPointAccessors.fromApplication(context, DetailEntryPoint::class.java) }
    val store = remember(target) { ViewModelStore() }
    DisposableEffect(store) { onDispose { store.clear() } }
    val viewModel = remember(target) {
        ViewModelProvider(
            store,
            object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T = EventDetailViewModel(
                    entry.events(), entry.calendars(), entry.icsEditor(), entry.series(), target,
                ) as T
            },
        )[EventDetailViewModel::class.java]
    }
    EventDetailSheet(viewModel, onEdit, onRecover, onDismiss, fromWidget, onOpenApp, onResolved)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun EventDetailSheet(
    viewModel: EventDetailViewModel,
    onEdit: (String, OccurrenceId?) -> Unit,
    onRecover: (String) -> Unit,
    onDismiss: () -> Unit,
    fromWidget: Boolean = false,
    onOpenApp: (OccurrenceId) -> Unit = {},
    onResolved: (OccurrenceId) -> Unit = {},
) {
    val sheetState = rememberBottomSheetState(
        initialValue = SheetValue.Hidden,
        enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded),
    )
    val state by viewModel.state.collectAsStateWithLifecycle()
    val changed by viewModel.changed.collectAsStateWithLifecycle()
    val actions = EventDetailActions(
        onEdit = { id -> onEdit(id, state.occurrence?.id) },
        onClose = onDismiss,
        onOpenApp = { state.occurrence?.id?.let(onOpenApp) },
        onRecover = onRecover,
    )
    LaunchedEffect(changed) { if (changed) actions.onDeleted() }
    val occurrenceId = state.occurrence?.id
    LaunchedEffect(occurrenceId) { occurrenceId?.let(onResolved) }
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = CalWidgetColors.cardContainer,
        shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
    ) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())) {
            EventDetailContent(
                state = state,
                actions = actions,
                zone = state.zone,
                viewModel = viewModel,
                fromWidget = fromWidget,
            )
        }
    }
}
