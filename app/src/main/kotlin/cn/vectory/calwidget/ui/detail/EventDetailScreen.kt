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
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.DisposableEffect
import cn.vectory.calwidget.di.DetailEntryPoint
import cn.vectory.calwidget.ui.theme.CalWidgetColors
import dagger.hilt.android.EntryPointAccessors

/**
 * 路由版本：以 ModalBottomSheet 呈现查看模式 / 冲突消解。
 * [occurrenceStart] 为重复事件被点击实例的开始时刻（epoch 毫秒），由 [cn.vectory.calwidget.ui.navigation.Routes.detail] 传入。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun EventDetailScreen(
    eventId: String,
    conflict: Boolean,
    onOpenEditor: (eventId: String) -> Unit,
    onClosed: () -> Unit,
    modifier: Modifier = Modifier,
    occurrenceStart: Long? = null,
) {
    val viewModel: RoutedEventDetailViewModel = hiltViewModel()
    Box(modifier.fillMaxSize()) {
        EventDetailSheet(
            viewModel = viewModel,
            onEdit = onOpenEditor,
            onDismiss = onClosed,
        )
    }
}

/**
 * 叠加在日历页上的事件详情 sheet；不走路由，保持日历页组合状态（翻页位置、滚动位置）。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun EventDetailSheet(
    eventId: String,
    occurrenceStart: Long?,
    onEdit: (eventId: String) -> Unit,
    onDismiss: () -> Unit,
    fromWidget: Boolean = false,
    onOpenApp: () -> Unit = onDismiss,
) {
    val context = LocalContext.current.applicationContext
    val entry = remember { EntryPointAccessors.fromApplication(context, DetailEntryPoint::class.java) }
    val store = remember(eventId, occurrenceStart) { ViewModelStore() }
    DisposableEffect(store) { onDispose { store.clear() } }
    val viewModel = remember(eventId, occurrenceStart) {
        ViewModelProvider(
            store,
            object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T = EventDetailViewModel(
                    entry.events(), entry.calendars(), entry.icsEditor(), entry.syncCoordinator(), entry.credentialStore(), eventId, occurrenceStart,
                ) as T
            },
        )[EventDetailViewModel::class.java]
    }
    EventDetailSheet(viewModel, onEdit, onDismiss, fromWidget, onOpenApp)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun EventDetailSheet(
    viewModel: EventDetailViewModel,
    onEdit: (String) -> Unit,
    onDismiss: () -> Unit,
    fromWidget: Boolean = false,
    onOpenApp: () -> Unit = onDismiss,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val state by viewModel.state.collectAsStateWithLifecycle()
    val changed by viewModel.changed.collectAsStateWithLifecycle()
    val actions = EventDetailActions(onEdit = onEdit, onClose = onDismiss, onOpenApp = onOpenApp)
    LaunchedEffect(changed) { if (changed) actions.onDeleted() }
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
                zone = java.time.ZoneId.systemDefault(),
                viewModel = viewModel,
                fromWidget = fromWidget,
            )
        }
    }
}
