package cn.vectory.calwidget.ui.quickcreate

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowRightAlt
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.OpenInFull
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DatePicker
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalMinimumInteractiveComponentSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.material3.rememberDatePickerState
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import cn.vectory.calwidget.core.domain.AllDayDurationOption
import cn.vectory.calwidget.core.domain.QuickTimeInputParser
import cn.vectory.calwidget.core.model.Calendar
import cn.vectory.calwidget.core.model.ReminderOptions
import cn.vectory.calwidget.core.model.ReminderSpec
import cn.vectory.calwidget.ui.common.CalendarColors
import cn.vectory.calwidget.ui.common.EventText
import cn.vectory.calwidget.ui.editor.DraftHandoff
import cn.vectory.calwidget.ui.theme.CalTypography
import cn.vectory.calwidget.ui.theme.CalWidgetColors
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset

@OptIn(ExperimentalLayoutApi::class, ExperimentalMaterial3Api::class)
@Composable
internal fun QuickCreateSheet(
    vm: QuickCreateViewModel,
    onOpenFullEditor: (DraftHandoff.Pending) -> Unit,
    onSaved: suspend () -> Unit,
    onCancelled: () -> Unit,
    headerContent: (@Composable ColumnScope.() -> Unit)? = null,
) {
    val state by vm.state.collectAsStateWithLifecycle()
    val saved by vm.saved.collectAsStateWithLifecycle()
    val canDismiss = !state.saving && saved == null
    val dismissAllowed by rememberUpdatedState(canDismiss)
    // 抽屉状态经 rememberSaveable 恢复：配置变化（旋转 / 字体 / 主题、进程重建）后新 Activity 会恢复成「已展开」，
    // 但新实例的锚点尚未建立，Material3 不会重新展开，抽屉会停在屏幕外。按 Activity 实例换存储槽，
    // 重建时以全新的隐藏状态重新展开一次（与首次打开一致）。
    val sheet = key(LocalView.current) {
        rememberBottomSheetState(
            initialValue = SheetValue.Hidden,
            enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded),
            confirmValueChange = { it != SheetValue.Hidden || dismissAllowed },
        )
    }
    val savedCallback by rememberUpdatedState(onSaved)
    LaunchedEffect(saved) { if (saved != null) savedCallback() }

    ModalBottomSheet(
        onDismissRequest = { if (dismissAllowed) onCancelled() },
        sheetState = sheet,
        sheetGesturesEnabled = canDismiss,
        containerColor = CalWidgetColors.cardContainer,
        shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
    ) {
        headerContent?.invoke(this)
        QuickCreateSheetContent(state, vm, canDismiss, onOpenFullEditor, onCancelled)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ColumnScope.QuickCreateSheetContent(
    state: QuickCreateUiState,
    vm: QuickCreateViewModel,
    canDismiss: Boolean,
    onOpenFullEditor: (DraftHandoff.Pending) -> Unit,
    onCancelled: () -> Unit,
) {
    val focus = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    val titleFocus = remember { FocusRequester() }
    val imeVisible = WindowInsets.isImeVisible
    var titleFocused by remember { mutableStateOf(false) }
    var titleImeWasVisible by remember { mutableStateOf(false) }
    var showDatePicker by remember { mutableStateOf(false) }

    fun showKeypad() {
        focus.clearFocus()
        keyboard?.hide()
        vm.setKeypadActive(true)
    }

    val initialErrorSeq = remember { state.errorSeq }
    // 配置变更后组合重建：保留下来的 ViewModel 可能仍处于标题输入态（输入法已随界面销毁），
    // 首帧回到拨盘；进程重建的草稿恢复已在 ViewModel 内置为拨盘。
    LaunchedEffect(Unit) { vm.setKeypadActive(true) }
    LaunchedEffect(imeVisible, titleFocused) {
        if (imeVisible && titleFocused) titleImeWasVisible = true
        if (!imeVisible && titleImeWasVisible) {
            titleImeWasVisible = false
            showKeypad()
        }
    }
    LaunchedEffect(state.error, state.errorSeq) {
        when (state.error) {
            QuickTimeInputParser.INCOMPLETE_MESSAGE -> showKeypad()
            "请输入标题" -> if (state.errorSeq != initialErrorSeq) {
                titleFocus.requestFocus()
                keyboard?.show()
            }
        }
    }

    if (showDatePicker) {
        QuickDatePicker(state.date, onSelect = vm::onDateChange, onDismiss = { showDatePicker = false })
    }

    val titleStyle = CalTypography.sheetTitle
    val keypadVisible = !state.allDay && state.keypadActive && !titleFocused && !imeVisible
    val onTitleFocused: (Boolean) -> Unit = { focused ->
        titleFocused = focused
        if (focused) vm.setKeypadActive(false)
    }

    fun openFullMode() {
        val pending = vm.switchToFullMode() ?: return
        keyboard?.hide()
        onOpenFullEditor(pending)
    }

    // 高度受限与否看窗口容器高度，不看抽屉内容区的约束高度：内容区已被抽屉按输入法与导航栏压缩，临界高度下
    //（分屏、带底部导航栏的自由窗口）把输入法高度加回来会随输入法动画越过阈值来回切换布局，重建标题输入节点而丢失焦点。
    // 容器高度不含输入法，横屏手机约 410dp、竖屏与平板 800dp 以上，阈值两侧余量都超过 70dp。
    val windowHeight = with(LocalDensity.current) { LocalWindowInfo.current.containerSize.height.toDp() }
    // 窗口高度首帧可能还是 0（尚未测量 / 重建中）：按竖屏常规布局处理，避免先排一次紧凑布局再切回来——
    // 抽屉内容高度这样跳变会让 SheetState 停在旧锚点上（状态已展开、内容却在屏幕外）。
    val compact = windowHeight > 0.dp && windowHeight < CompactHeightThreshold
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        if (compact) {
            CompactSheetBody(
                state = state, vm = vm, canDismiss = canDismiss, keypadVisible = keypadVisible,
                titleStyle = titleStyle, titleFocus = titleFocus, onTitleFocused = onTitleFocused,
                onEditTime = ::showKeypad, onOpenFullMode = ::openFullMode, onCancelled = onCancelled,
                onShowDatePicker = { showDatePicker = true }, availableHeight = maxHeight,
            )
        } else {
            RegularSheetBody(
                state = state, vm = vm, canDismiss = canDismiss, keypadVisible = keypadVisible,
                titleStyle = titleStyle, titleFocus = titleFocus, onTitleFocused = onTitleFocused,
                onEditTime = ::showKeypad, onOpenFullMode = ::openFullMode, onCancelled = onCancelled,
                onShowDatePicker = { showDatePicker = true },
            )
        }
    }
}

/** 窗口容器高度（`LocalWindowInfo.containerSize`，不含输入法）低于该值时切换为紧凑布局：横屏手机约 410dp，扣掉拖动条后内容区约 315dp；
 * 竖屏手机、平板与折叠屏展开态都在 600dp 以上。按键高度预算仍按内容区的实际高度计算。
 */
private val CompactHeightThreshold = 480.dp
private val CompactTitleRowHeight = 58.dp
private val CompactTimeRowHeight = 48.dp
private val CompactSpacing = 4.dp
private val CompactVerticalPadding = 4.dp
private val CompactFullKeyHeight = 44.dp
private val CompactReducedKeyHeight = 40.dp
/** 紧凑标题行里日历芯片滚动视口的最小宽度阈值：算出的同行上限达到 72dp 就留在标题行（横向滚动；临界宽度下可先露出部分芯片或下拉锚点，
 * 四本以上的下拉锚点最宽 112dp，可能只露出左半部分），低于 72dp（窄窗 / 大字体，实际窗口宽度随标题测量结果变化）就把芯片放到标题下方整行。 */
private val CompactInlinePickerMinWidth = 72.dp
/** 标题行右端「完整模式」「关闭」两个 `IconButton`（各 48dp 触控尺寸）及其之间由标题行 `spacedBy` 产生的 8dp 间距；计算同行可用宽度时预留。 */
private val CompactActionsWidth = 104.dp

/**
 * 紧凑布局按键高度：可用高度放得下 44dp 按键时用 44dp，否则降到 40dp。
 * 预算 = 标题行（M3 单行输入框自然高度）+ 时间行 + 7 个 4dp（行间 2 个、拨盘行间 3 个、上下内边距 2 个）+ 四行按键。
 */
internal fun compactKeyHeight(availableHeight: Dp): Dp {
    fun budget(keyHeight: Dp): Dp = CompactTitleRowHeight + CompactTimeRowHeight +
        CompactSpacing * 5 + CompactVerticalPadding * 2 + keyHeight * 4
    return if (availableHeight >= budget(CompactFullKeyHeight)) CompactFullKeyHeight else CompactReducedKeyHeight
}

/** 紧凑布局拨盘区（四行按键 + 三个行距）的高度，左列「保存日程」以此贴底。 */
internal fun compactKeypadHeight(keyHeight: Dp, rowSpacing: Dp): Dp = keyHeight * 4 + rowSpacing * 3

/** 抽屉正文需要单独显示的错误信息；「当前没有可编辑的日历」固定显示在标题下方，不重复。 */
private fun QuickCreateUiState.visibleError(): String? = error?.takeUnless { it == "当前没有可编辑的日历" }

/** 常规（竖屏）布局：标题行 + 可滚动正文 + 底部固定的「保存日程」。 */
@Composable
private fun RegularSheetBody(
    state: QuickCreateUiState,
    vm: QuickCreateViewModel,
    canDismiss: Boolean,
    keypadVisible: Boolean,
    titleStyle: TextStyle,
    titleFocus: FocusRequester,
    onTitleFocused: (Boolean) -> Unit,
    onEditTime: () -> Unit,
    onOpenFullMode: () -> Unit,
    onCancelled: () -> Unit,
    onShowDatePicker: () -> Unit,
) {
    Column(Modifier.fillMaxWidth()) {
        Row(
            Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(horizontal = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text("新建日程", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
            SheetActions(state.loading, canDismiss, onOpenFullMode, onCancelled)
        }
        if (state.loading) {
            CircularProgressIndicator(Modifier.align(Alignment.CenterHorizontally).padding(12.dp))
        } else {
            // 回到拨盘态（输入法收起、界面重建）时正文回到顶部：时间预览与「开始 / 时长 / 全天」+ 拨盘从头可见，
            // 不保留标题输入态下被输入法挤出的滚动偏移。
            val bodyScroll = rememberScrollState()
            LaunchedEffect(keypadVisible) { if (keypadVisible) bodyScroll.scrollTo(0) }
            Column(
                Modifier.weight(1f, fill = false).fillMaxWidth().verticalScroll(bodyScroll)
                    .padding(horizontal = 12.dp, vertical = 4.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                TitleField(state, vm, titleStyle, titleFocus, canDismiss, onTitleFocused, onEditTime, Modifier.fillMaxWidth(), outlined = true)
                if (state.candidates.isEmpty()) QuickError("当前没有可编辑的日历")
                TimeRow(state, vm, keypadVisible, Modifier.fillMaxWidth(), onEditTime, withToggle = false, trailing = { CalendarDropdown(state, vm) })
                if (keypadVisible) {
                    // 拨盘态的出错信息显示在左列「全天」之下（拨盘第四行的高度），与「开始 / 时长 / 全天」同列。
                    KeypadWorkspace(state, vm, listOfNotNull(state.visibleError()), onDatePicker = onShowDatePicker)
                } else {
                    FlowSettings(state, vm, onDatePicker = onShowDatePicker)
                    state.visibleError()?.let { message -> QuickError(message) }
                }
            }
            SaveButton(state, vm, canDismiss, Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp))
        }
    }
}

/**
 * 紧凑（横屏等高度受限）布局：去掉独立的「新建日程」标题行，操作图标并入标题行右端；
 * 拨盘态由「标题行 → 时间行 → 左列（开始 / 时长 / 出错信息 / 保存）+ 右列拨盘」组成，一屏放得下时不需滚动，
 * 放不下（出错信息、日历换行、字体放大等）时整列滚动而不裁切。
 */
@Composable
private fun CompactSheetBody(
    state: QuickCreateUiState,
    vm: QuickCreateViewModel,
    canDismiss: Boolean,
    keypadVisible: Boolean,
    titleStyle: TextStyle,
    titleFocus: FocusRequester,
    onTitleFocused: (Boolean) -> Unit,
    onEditTime: () -> Unit,
    onOpenFullMode: () -> Unit,
    onCancelled: () -> Unit,
    onShowDatePicker: () -> Unit,
    availableHeight: Dp,
) {
    if (state.loading) {
        Box(Modifier.fillMaxWidth().fillMaxHeight(), contentAlignment = Alignment.Center) {
            CircularProgressIndicator(Modifier.padding(12.dp))
        }
        return
    }
    val keyHeight = compactKeyHeight(availableHeight)
    // 内容不足一屏时在抽屉内垂直居中；超出时整列滚动。
    Column(Modifier.fillMaxWidth().fillMaxHeight().verticalScroll(rememberScrollState())) {
        Box(Modifier.fillMaxWidth().heightIn(min = availableHeight), contentAlignment = Alignment.Center) {
            Column(
                Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = CompactVerticalPadding),
                verticalArrangement = Arrangement.spacedBy(CompactSpacing),
            ) {
                // 操作图标放在标题行内部：日历芯片换到标题下方时，图标仍与标题同行居中。
                TitleCalendarRow(
                    state, titleStyle, vm::onCalendarChange, Modifier.fillMaxWidth(), inlineOnly = true,
                    trailingWidth = CompactActionsWidth,
                    actions = { SheetActions(state.loading, canDismiss, onOpenFullMode, onCancelled) },
                ) { modifier ->
                    TitleField(state, vm, titleStyle, titleFocus, canDismiss, onTitleFocused, onEditTime, modifier)
                }
                // 「当前没有可编辑的日历」在紧凑布局里不额外占用标题下方的一行，与其它错误一起显示在左侧槽位；
                // 两条可以同时出现（无可写日历时跳转完整模式被拦截的原因也要可见）。
                val compactErrors = buildList {
                    if (state.candidates.isEmpty()) add("当前没有可编辑的日历")
                    state.visibleError()?.let { add(it) }
                }
                TimeRow(state, vm, keypadVisible, Modifier.fillMaxWidth(), onEditTime)
                if (keypadVisible) {
                    CompactKeypadWorkspace(state, vm, canDismiss, keyHeight, compactErrors, onShowDatePicker)
                } else {
                    FlowSettings(state, vm, allDayToggle = false, inlineReminder = true, onDatePicker = onShowDatePicker)
                    compactErrors.forEach { QuickError(it, Modifier.fillMaxWidth()) }
                    SaveButton(state, vm, canDismiss, Modifier.fillMaxWidth())
                }
            }
        }
    }
}

@Composable
private fun SheetActions(loading: Boolean, canDismiss: Boolean, onOpenFullMode: () -> Unit, onClose: () -> Unit) {
    IconButton(enabled = canDismiss && !loading, onClick = onOpenFullMode) {
        Icon(Icons.Outlined.OpenInFull, contentDescription = "完整模式")
    }
    IconButton(onClick = onClose, enabled = canDismiss) { Icon(Icons.Outlined.Close, contentDescription = "关闭") }
}

@Composable
private fun TitleField(
    state: QuickCreateUiState,
    vm: QuickCreateViewModel,
    titleStyle: TextStyle,
    titleFocus: FocusRequester,
    canDismiss: Boolean,
    onTitleFocused: (Boolean) -> Unit,
    onEditTime: () -> Unit,
    modifier: Modifier,
    outlined: Boolean = false,
) {
    EditorTitleField(
        title = state.title,
        onTitleChange = vm::onTitleChange,
        modifier = modifier.heightIn(min = 48.dp).focusRequester(titleFocus).onFocusChanged { onTitleFocused(it.isFocused) },
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next),
        keyboardActions = KeyboardActions(onNext = { onEditTime() }, onDone = { onEditTime() }),
        textStyle = titleStyle,
        enabled = canDismiss,
        outlined = outlined,
    )
}

@Composable
private fun TimeRow(
    state: QuickCreateUiState,
    vm: QuickCreateViewModel,
    keypadVisible: Boolean,
    modifier: Modifier,
    onEditTime: () -> Unit,
    /** 紧凑布局把「全天」开关放在时间行右端；竖屏布局把它放进左列，时间行右端放 [trailing]（日历下拉）。 */
    withToggle: Boolean = true,
    trailing: (@Composable () -> Unit)? = null,
) {
    if (!withToggle) {
        // 右端的日历下拉最多占行宽的 45%：日历名再长（或系统字号再大）也以省略号截断，保证左侧时间预览始终有可见宽度。
        BoxWithConstraints(modifier) {
            val trailingMax = maxWidth * 0.45f
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                TimePreview(state, vm, keypadVisible, Modifier.weight(1f), onEditTime)
                Box(Modifier.widthIn(max = trailingMax)) { trailing?.invoke() }
            }
        }
        return
    }
    Row(
        modifier,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        TimePreview(state, vm, keypadVisible, Modifier.weight(1f), onEditTime)
        AllDayToggle(state.allDay, vm::onAllDayChange)
    }
}

@Composable
private fun SaveButton(state: QuickCreateUiState, vm: QuickCreateViewModel, canDismiss: Boolean, modifier: Modifier) {
    Button(
        onClick = vm::save,
        enabled = state.canSave && canDismiss,
        modifier = modifier.heightIn(min = 48.dp),
        shape = CircleShape,
    ) {
        if (state.saving) CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
        else Text("保存日程")
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun TitleCalendarRow(
    state: QuickCreateUiState,
    titleStyle: TextStyle,
    onCalendarChange: (String) -> Unit,
    modifier: Modifier = Modifier,
    /** 紧凑布局：日历芯片留在标题行（放不下时横向滚动）；只有同行可用宽度连首个芯片的可点击区域都放不下（窄窗 / 大字体）时才换到标题下方占一整行。 */
    inlineOnly: Boolean = false,
    /** 与标题同一行右端的操作图标；芯片换行时图标不跟随芯片下移。 */
    actions: @Composable () -> Unit = {},
    /** [actions] 的宽度（同行可用宽度与 48% 上限都按扣除它之后的宽度计算）。 */
    trailingWidth: Dp = 0.dp,
    title: @Composable (Modifier) -> Unit,
) {
    val calendars = state.candidates
    BoxWithConstraints(modifier.fillMaxWidth()) {
        // 标题、芯片、操作图标两两间隔 8dp：扣除操作图标（含两个图标之间的间距）与芯片到图标的一段间距后，才是标题与芯片可用的行宽。
        val rowWidth = maxWidth - trailingWidth - if (trailingWidth > 0.dp) 8.dp else 0.dp
        val measurer = rememberTextMeasurer()
        val density = LocalDensity.current
        val chipStyle = MaterialTheme.typography.labelLarge
        val titleWidth = with(density) { measurer.measure("日程标题", titleStyle).size.width.toDp() } + 32.dp
        val inlineLimit = minOf(rowWidth * 0.48f, rowWidth - maxOf(144.dp, titleWidth) - 8.dp)
        val groupWidth = if (calendars.size <= 3) {
            calendars.fold(4.dp * (calendars.size - 1)) { width, calendar ->
                val labelWidth = with(density) { measurer.measure(calendar.displayName, chipStyle).size.width.toDp() }
                width + (labelWidth + 26.dp).coerceIn(48.dp, 112.dp)
            }
        } else {
            val labelWidth = with(density) {
                measurer.measure(state.selectedCalendar?.displayName ?: "选择日历", chipStyle).size.width.toDp()
            }
            (labelWidth + 38.dp).coerceIn(80.dp, 112.dp)
        }

        // 保留同一个标题输入节点，避免窗口宽度变化时丢失输入焦点。
        val inline = calendars.isNotEmpty() &&
            (if (inlineOnly) inlineLimit >= CompactInlinePickerMinWidth else groupWidth <= inlineLimit)
        Column(horizontalAlignment = Alignment.End) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                title(Modifier.weight(1f))
                if (inline) {
                    val picker = if (inlineOnly) {
                        // 单行排放，超出同行上限的部分横向滚动（标准横屏约 246dp 至少露出两本，名称过长时省略号）。
                        Modifier.widthIn(max = inlineLimit).horizontalScroll(rememberScrollState())
                    } else {
                        Modifier.widthIn(max = inlineLimit)
                    }
                    EditorCalendarPicker(calendars, state.selectedCalendar, onCalendarChange, picker, singleLine = inlineOnly)
                }
                actions()
            }
            if (calendars.isNotEmpty() && !inline) EditorCalendarPicker(calendars, state.selectedCalendar, onCalendarChange)
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
/** 时间行右端的日历下拉：不论几本日历都用下拉（竖屏布局）。 */
@Composable
private fun CalendarDropdown(state: QuickCreateUiState, vm: QuickCreateViewModel) {
    val selected = state.selectedCalendar
    QuickMenu(
        selected?.displayName ?: "选择日历", "选择日历",
        leading = { selected?.let { CalendarDot(it) } },
    ) { close ->
        state.candidates.forEach { calendar ->
            val isCurrent = calendar.id == selected?.id
            DropdownMenuItem(
                text = { Text(calendar.displayName) },
                leadingIcon = { CalendarDot(calendar) },
                trailingIcon = { if (isCurrent) Icon(Icons.Filled.Check, null) },
                modifier = Modifier.semantics { this.selected = isCurrent },
                onClick = { vm.onCalendarChange(calendar.id); close() },
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun TimePreview(state: QuickCreateUiState, vm: QuickCreateViewModel, keypadVisible: Boolean, modifier: Modifier, onEdit: () -> Unit) {
    if (state.allDay) {
        val end = state.date.plusDays(state.allDayDuration.days - 1)
        val summary = if (end == state.date) {
            "${EventText.monthDay(state.date)} · 全天"
        } else if (end.year != state.date.year) {
            "${EventText.monthDayInYear(state.date, end)} – ${EventText.monthDayInYear(end, state.date)}"
        } else {
            "${EventText.monthDay(state.date)} – ${EventText.monthDay(end)}"
        }
        val style = if (end.year == state.date.year) MaterialTheme.typography.titleMedium else MaterialTheme.typography.bodyMedium
        Text(summary, modifier.padding(horizontal = 8.dp), style = style)
        return
    }
    val endConfirm = state.endParser.confirm()
    // 控件用定宽掩码文本：未输入的数位显示为「-」，宽度与 HH:mm 相同，逐位输入时不撑开。
    val endText = state.endParser.maskText
    // 「次日」只在起止都已确认且跨午夜时成立；清空后残留的旧开始时间不能让占位的结束字段缩小字号。
    val nextDay = state.timeParser.confirm() is QuickTimeInputParser.Confirm.Ok && endConfirm is QuickTimeInputParser.Confirm.Ok &&
        state.endDateTime.toLocalDate() == state.date.plusDays(1)
    // 开始 → 结束：放得下时同行；行宽不足（大字号、日历下拉占了右端）时结束时间换到下一行，而不是被裁掉。
    FlowRow(
        modifier.heightIn(min = 48.dp).padding(horizontal = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        itemVerticalAlignment = Alignment.CenterVertically,
    ) {
        TimeField(state.timeParser.maskText, active = keypadVisible && !state.editingEnd, "开始时间") {
            onEdit(); vm.onEditStart()
        }
        // 起止之间用一枚细线箭头图标（文字「→」在等宽时间字之间显得突兀），用辅助色弱化。
        Icon(
            Icons.AutoMirrored.Outlined.ArrowRightAlt, contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(22.dp).testTag("时间箭头"),
        )
        TimeField(if (nextDay) "次日 $endText" else endText,
            active = keypadVisible && state.editingEnd, "结束时间", small = nextDay) {
            onEdit(); vm.onEditEnd()
        }
    }
}

/**
 * 开始 / 结束时间：拨盘正在编辑的字段以主色和浅底标出。未输入的数位显示为弱化的「-」占位，与数字同字体同字号，
 * 因此行高、宽度在输入过程中都不变。完全未输入（`--:--`）时无障碍描述仍读作「待补全」。
 */
@Composable
private fun TimeField(text: String, active: Boolean, label: String, small: Boolean = false, onClick: () -> Unit) {
    val clickLabel = "输入$label"
    val scheme = MaterialTheme.colorScheme
    val textColor = if (active) scheme.primary else scheme.onSurface
    val placeholderColor = if (active) scheme.primary.copy(alpha = 0.45f) else scheme.onSurface.copy(alpha = 0.40f)
    val styled = remember(text, textColor, placeholderColor) {
        // 还有未输入的数位时，占位「-」连同它两侧的冒号一起弱化（冒号若保持深色，在「- - : - -」里会显得突兀）。
        val hasPlaceholder = text.contains('-')
        buildAnnotatedString {
            for (ch in text) {
                if (hasPlaceholder && (ch == '-' || ch == ':')) withStyle(SpanStyle(color = placeholderColor)) { append(ch) } else append(ch)
            }
        }
    }
    val description = if (text == "--:--") "待补全" else text
    Text(
        styled, style = if (small) CalTypography.timeFieldSmall else CalTypography.timeField, softWrap = false,
        color = textColor,
        modifier = Modifier
            .clip(RoundedCornerShape(8.dp))
            .background(if (active) scheme.primary.copy(alpha = 0.12f) else Color.Transparent, RoundedCornerShape(8.dp))
            .clickable(role = Role.Button, onClickLabel = clickLabel, onClick = onClick)
            .padding(horizontal = 4.dp, vertical = 4.dp)
            .semantics { contentDescription = "$label $description" },
    )
}

/**
 * 竖屏拨盘工作区：左列是「开始 / 时长 / 全天」三个设置块，与右侧拨盘按键同高（48dp）、同间距（6dp）、同圆角，
 * 读起来是一张完整的键盘；出错信息接在左列第四格（拨盘「清空 / 0 / 退格」那一行的高度）。
 */
@Composable
private fun KeypadWorkspace(
    state: QuickCreateUiState,
    vm: QuickCreateViewModel,
    errors: List<String>,
    onDatePicker: () -> Unit,
) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Column(Modifier.weight(0.38f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            StartDateMenu(state, vm, onDatePicker, block = true)
            AllDayBlock(state.allDay, vm::onAllDayChange)
            ReminderMenu(state, vm, block = true)
            errors.forEach { QuickError(it, Modifier.padding(horizontal = 6.dp, vertical = 4.dp)) }
        }
        // 快捷创建没有「清空」键：退格经 onBackspace 单独通知，在结束时间上退格即清空开始时间。
        EmbeddedTimeKeypad(
            state.activeParser, vm::onKeypadChange, Modifier.weight(0.62f), compact = true,
            showClear = false, onBackspace = vm::onKeypadBackspace,
        )
    }
}

/**
 * 紧凑布局拨盘态：左列以拨盘高度为最小高度，「开始」「时长」在上（出错信息逐条紧随其后），「保存日程」贴底；
 * 出错信息把左列撑高时整行随之增高而不是裁切。按键高度受 [LocalMinimumInteractiveComponentSize] 约束，
 * 这里把最小触控尺寸设为 44dp，按键才能从默认的 48dp 收到 44dp。
 */
@Composable
private fun CompactKeypadWorkspace(
    state: QuickCreateUiState,
    vm: QuickCreateViewModel,
    canDismiss: Boolean,
    keyHeight: Dp,
    errors: List<String>,
    onDatePicker: () -> Unit,
) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Column(
            Modifier.weight(0.38f).heightIn(min = compactKeypadHeight(keyHeight, CompactSpacing)),
            verticalArrangement = Arrangement.SpaceBetween,
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(CompactSpacing)) {
                StartDateMenu(state, vm, onDatePicker, Modifier.fillMaxWidth(), alignEnd = true)
                ReminderMenu(state, vm, Modifier.fillMaxWidth(), alignEnd = true)
                errors.forEach { QuickError(it) }
            }
            SaveButton(state, vm, canDismiss, Modifier.fillMaxWidth().padding(top = CompactSpacing))
        }
        CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides keyHeight) {
            EmbeddedTimeKeypad(
                state.activeParser, vm::onKeypadChange, Modifier.weight(0.62f),
                compact = true, keyHeight = keyHeight, rowSpacing = CompactSpacing,
                showClear = false, onBackspace = vm::onKeypadBackspace,
            )
        }
    }
}

/** 开始日期菜单；[block] 为竖屏拨盘态的设置块样式（与拨盘按键同高同圆角的底色块）。 */
@Composable
private fun StartDateMenu(
    state: QuickCreateUiState,
    vm: QuickCreateViewModel,
    onDatePicker: () -> Unit,
    modifier: Modifier = Modifier,
    block: Boolean = false,
    alignEnd: Boolean = false,
) {
    QuickMenu(EventText.monthDayInYear(state.date, LocalDate.now()), "开始日期", modifier, caption = "开始", block = block, alignEnd = block || alignEnd) { close ->
        DateOptions(vm::onDateChange, onDatePicker, close)
    }
}

/** 提醒控件：定时事件为 不提醒 / 准时 / 5、10、15、30、60 分钟（提前量），全天事件为 不提醒 / 当天 09:00 / 前一天 21:00。 */
@Composable
private fun ReminderMenu(
    state: QuickCreateUiState,
    vm: QuickCreateViewModel,
    modifier: Modifier = Modifier,
    block: Boolean = false,
    alignEnd: Boolean = false,
) {
    val current = state.reminder
    val label = reminderLabel(current, state.allDay)
    QuickMenu(label, "提醒", modifier, caption = "提醒", block = block, alignEnd = block || alignEnd) { close ->
        DropdownMenuItem(text = { Text("不提醒") }, onClick = { vm.onReminderChange(null); close() })
        if (state.allDay) {
            ALL_DAY_REMINDERS.forEach { spec ->
                DropdownMenuItem(text = { Text(reminderLabel(spec, allDay = true)) }, onClick = { vm.onReminderChange(spec); close() })
            }
        } else {
            ReminderOptions.TIMED_CHOICES_MINUTES.forEach { minutes ->
                DropdownMenuItem(text = { Text(reminderLabel(ReminderSpec.BeforeStart(minutes), allDay = false)) }, onClick = {
                    vm.onReminderChange(ReminderSpec.BeforeStart(minutes)); close()
                })
            }
        }
    }
}

private val ALL_DAY_REMINDERS = ReminderOptions.ALL_DAY_DEFAULT_CHOICES

/**
 * 提醒的简短文案（菜单锚点与选项共用）。定时提醒必然早于开始时间，文案只写提前量、不再重复「提前」
 * （「提醒 15 分钟」），与全天提醒的「当天 09:00」同为「提醒 + 时间」的读法。
 */
internal fun reminderLabel(spec: ReminderSpec?, allDay: Boolean): String = when {
    spec == null -> "不提醒"
    allDay && spec is ReminderSpec.AllDayAt -> when {
        spec.dayOffset == 0 -> "当天 ${spec.hourText()}"
        spec.dayOffset == -1 -> "前一天 ${spec.hourText()}"
        else -> "${if (spec.dayOffset < 0) "前" else "后"}${kotlin.math.abs(spec.dayOffset)} 天 ${spec.hourText()}"
    }
    spec is ReminderSpec.BeforeStart -> when {
        spec.minutes == 0 -> "准时"
        spec.minutes < 60 -> "${spec.minutes} 分钟"
        else -> "${spec.minutes / 60} 小时"
    }
    else -> "不提醒"
}

private fun ReminderSpec.AllDayAt.hourText() = "%02d:%02d".format(time.hour, time.minute)

/**
 * 非拨盘态（全天、标题输入中）的流式选项：开始 / 时长 两组胶囊；竖屏布局末尾再放一枚「全天」开关（与拨盘态左列顺序一致），
 * 紧凑布局的开关已在时间行右端，不再重复（[allDayToggle] 为 false）。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun FlowSettings(
    state: QuickCreateUiState,
    vm: QuickCreateViewModel,
    allDayToggle: Boolean = true,
    onDatePicker: () -> Unit,
    /** 紧凑布局：高度有限，「提醒」并入最后一个流式行（放不下才换行），不单独占一行。 */
    inlineReminder: Boolean = false,
) {
    val today = LocalDate.now()
    val dates = quickDates(today)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), itemVerticalAlignment = Alignment.CenterVertically) {
        OptionCaption("开始")
        dates.forEach { (date, label) ->
            FilterChip(state.date == date, { vm.onDateChange(date) }, label = { Text(label) }, shape = CircleShape)
        }
        val custom = dates.none { it.first == state.date }
        FilterChip(
            custom, onDatePicker,
            label = { Text(if (custom) EventText.monthDayInYear(state.date, today) else "选日期") },
            shape = CircleShape,
        )
        if (inlineReminder && !state.allDay) ReminderMenu(state, vm)
    }
    if (state.allDay) {
        // 定时事件的时长由结束时间决定（时间行可直接输入），只有全天事件在这里选天数。
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), itemVerticalAlignment = Alignment.CenterVertically) {
            OptionCaption("时长")
            AllDayDurationOption.entries.forEach { option ->
                FilterChip(state.allDayDuration == option, { vm.onAllDayDurationChange(option) },
                    label = { Text("${option.days}天") }, shape = CircleShape)
            }
            if (inlineReminder) ReminderMenu(state, vm)
        }
    }
    if (allDayToggle) {
        // 「全天」开关同样放在「时长」之下，与拨盘态左列的顺序一致；说明文字与「开始」「时长」同一样式。
        Row(
            Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(state.allDay, role = Role.Switch, onValueChange = vm::onAllDayChange),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text("全天", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Switch(checked = state.allDay, onCheckedChange = null)
        }
    }
    if (!inlineReminder) ReminderMenu(state, vm)
}

@Composable
private fun AllDayToggle(checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        Modifier.heightIn(min = 48.dp).toggleable(checked, role = Role.Switch, onValueChange = onChange),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text("全天", style = MaterialTheme.typography.labelLarge)
        Switch(checked = checked, onCheckedChange = null)
    }
}

/**
 * 竖屏拨盘态的「全天」设置块：与「开始 / 时长」同一样式，位于「时长」之下；右侧是开关。
 */
@Composable
private fun AllDayBlock(checked: Boolean, onChange: (Boolean) -> Unit) {
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.surfaceContainer,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            Modifier.heightIn(min = 48.dp).toggleable(checked, role = Role.Switch, onValueChange = onChange).padding(start = 10.dp, end = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text("全天", Modifier.weight(1f), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Switch(checked = checked, onCheckedChange = null)
        }
    }
}

@Composable
private fun OptionCaption(text: String, modifier: Modifier = Modifier) {
    Text(text, modifier, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
private fun QuickMenu(
    label: String,
    action: String,
    modifier: Modifier = Modifier,
    caption: String? = null,
    leading: (@Composable () -> Unit)? = null,
    /** 设置块样式：带底色的圆角块，占满可用宽度（竖屏拨盘态左列）。 */
    block: Boolean = false,
    /** 带说明文字时取值与箭头靠右对齐（说明文字占满剩余宽度），让同一列里各块的箭头对齐。 */
    alignEnd: Boolean = false,
    options: @Composable (() -> Unit) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    val valueStyle = MaterialTheme.typography.labelLarge
    val captionStyle = MaterialTheme.typography.labelMedium
    val arrow: @Composable () -> Unit = { Icon(Icons.Filled.ArrowDropDown, null, Modifier.size(16.dp)) }
    val value: @Composable (Modifier, Int) -> Unit = { textModifier, maxLines ->
        Text(
            label,
            modifier = textModifier.clearAndSetSemantics {},
            style = valueStyle,
            maxLines = maxLines,
            overflow = TextOverflow.Ellipsis,
        )
    }
    // 「说明 + 取值 + 箭头」一行放得下就并排；放不下（窄屏、大字号）时说明与箭头在上、取值换到下一行。
    val captioned: @Composable (Modifier) -> Unit = { anchor ->
        BoxWithConstraints(anchor, contentAlignment = Alignment.CenterStart) {
            val measurer = rememberTextMeasurer()
            val inlineWidth = with(LocalDensity.current) {
                (measurer.measure(caption!!, captionStyle).size.width +
                    measurer.measure(label, valueStyle).size.width).toDp()
            } + 24.dp
            if (inlineWidth <= maxWidth) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    OptionCaption(caption!!, (if (alignEnd) Modifier.weight(1f) else Modifier).clearAndSetSemantics {})
                    value(if (alignEnd) Modifier else Modifier.weight(1f, fill = false), 1)
                    arrow()
                }
            } else {
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        OptionCaption(caption!!, Modifier.clearAndSetSemantics {})
                        arrow()
                    }
                    value(Modifier, Int.MAX_VALUE)
                }
            }
        }
    }
    Box(modifier) {
        val anchor = Modifier.heightIn(min = 48.dp)
            .clickable(role = Role.Button, onClickLabel = action) { expanded = true }
            .semantics { contentDescription = "$action，$label" }
        if (block) {
            Surface(
                shape = RoundedCornerShape(14.dp),
                color = MaterialTheme.colorScheme.surfaceContainer,
                modifier = Modifier.fillMaxWidth(),
            ) { captioned(anchor.padding(start = 10.dp, end = 6.dp)) }
        } else if (caption == null) {
            val plain = anchor.padding(horizontal = 4.dp)
            Row(
                Modifier.clip(CircleShape).then(plain),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                leading?.invoke()
                value(Modifier.weight(1f, fill = false), 1)
                arrow()
            }
        } else {
            captioned(anchor.padding(horizontal = 4.dp))
        }
        DropdownMenu(expanded, onDismissRequest = { expanded = false }) { options { expanded = false } }
    }
}

private fun quickDates(today: LocalDate): List<Pair<LocalDate, String>> =
    listOf(today to "今天", today.plusDays(1) to "明天", today.plusDays(2) to "后天")

@Composable
private fun DateOptions(onDate: (LocalDate) -> Unit, onDatePicker: () -> Unit, close: () -> Unit) {
    quickDates(LocalDate.now()).forEach { (date, label) ->
        DropdownMenuItem(text = { Text(label) }, onClick = { onDate(date); close() })
    }
    DropdownMenuItem(text = { Text("选日期") }, onClick = { close(); onDatePicker() })
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun QuickDatePicker(date: LocalDate, onSelect: (LocalDate) -> Unit, onDismiss: () -> Unit) {
    val picker = rememberDatePickerState(initialSelectedDateMillis = date.atStartOfDay().toInstant(ZoneOffset.UTC).toEpochMilli())
    DatePickerDialog(
        onDismissRequest = onDismiss,
        confirmButton = {
            TextButton(onClick = {
                picker.selectedDateMillis?.let { onSelect(Instant.ofEpochMilli(it).atOffset(ZoneOffset.UTC).toLocalDate()) }
                onDismiss()
            }) { Text("确定") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
    ) { DatePicker(state = picker) }
}

@Composable
private fun QuickError(message: String, modifier: Modifier = Modifier) {
    Text(message, modifier, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
}

@Composable
internal fun EditorTitleField(
    title: String,
    onTitleChange: (String) -> Unit,
    modifier: Modifier = Modifier,
    keyboardOptions: KeyboardOptions = KeyboardOptions.Default,
    keyboardActions: KeyboardActions = KeyboardActions.Default,
    textStyle: TextStyle = MaterialTheme.typography.headlineSmall,
    enabled: Boolean = true,
    /** 带圆角描边的输入框（快捷创建）：提示这里需要输入。 */
    outlined: Boolean = false,
) {
    val focused = remember { mutableStateOf(false) }
    val borderColor = if (focused.value) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline
    // 带边框时文字离左缘更近：M3 TextField 自带 16dp 内容内距（此版本不可配置），外框只再留 2dp，
    // 文字距边框 18dp；外框内距若再大，文字就显得偏右。
    val box = if (outlined) {
        Modifier
            .onFocusChanged { focused.value = it.isFocused }
            .border(1.dp, borderColor, RoundedCornerShape(12.dp))
            .padding(horizontal = 2.dp, vertical = 2.dp)
    } else {
        Modifier
    }
    TextField(
        value = title,
        onValueChange = onTitleChange,
        placeholder = { Text("日程标题", style = textStyle) },
        singleLine = true,
        enabled = enabled,
        textStyle = textStyle,
        modifier = modifier.then(box).semantics { contentDescription = "日程标题" },
        keyboardOptions = keyboardOptions,
        keyboardActions = keyboardActions,
        colors = TextFieldDefaults.colors(
            focusedContainerColor = Color.Transparent,
            unfocusedContainerColor = Color.Transparent,
            focusedIndicatorColor = Color.Transparent,
            unfocusedIndicatorColor = Color.Transparent,
            disabledContainerColor = Color.Transparent,
            disabledIndicatorColor = Color.Transparent,
        ),
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun EditorCalendarPicker(
    candidates: List<Calendar>,
    selected: Calendar?,
    onSelect: (String) -> Unit,
    modifier: Modifier = Modifier,
    /** 三本以内也单行排放、不换行（配合横向滚动），用于紧凑布局的标题行。 */
    singleLine: Boolean = false,
) {
    if (candidates.size <= 3) {
        val chips: @Composable () -> Unit = {
            candidates.forEach { calendar ->
                val checked = calendar.id == selected?.id
                val colors = MaterialTheme.colorScheme
                Surface(
                    selected = checked,
                    onClick = { onSelect(calendar.id) },
                    modifier = Modifier.widthIn(max = 112.dp).semantics {
                        contentDescription = calendar.displayName
                        role = Role.RadioButton
                    },
                    shape = CircleShape,
                    color = if (checked) colors.secondaryContainer else Color.Transparent,
                    contentColor = if (checked) colors.onSecondaryContainer else colors.onSurfaceVariant,
                    border = if (checked) null else BorderStroke(1.dp, colors.outlineVariant),
                ) {
                    Row(
                        Modifier.heightIn(min = 32.dp).padding(horizontal = 6.dp, vertical = 4.dp),
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        CalendarDot(calendar)
                        Text(
                            calendar.displayName, Modifier.clearAndSetSemantics {},
                            style = MaterialTheme.typography.labelLarge,
                            maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
        if (singleLine) {
            Row(modifier, horizontalArrangement = Arrangement.spacedBy(4.dp, Alignment.End), verticalAlignment = Alignment.CenterVertically) { chips() }
        } else {
            FlowRow(modifier, horizontalArrangement = Arrangement.spacedBy(4.dp, Alignment.End)) { chips() }
        }
    } else {
        QuickMenu(
            selected?.displayName ?: "选择日历", "选择日历",
            modifier = modifier.widthIn(max = 112.dp),
            leading = { selected?.let { CalendarDot(it) } },
        ) { close ->
            candidates.forEach { calendar ->
                val isCurrent = calendar.id == selected?.id
                DropdownMenuItem(
                    text = { Text(calendar.displayName) },
                    leadingIcon = { CalendarDot(calendar) },
                    trailingIcon = { if (isCurrent) Icon(Icons.Filled.Check, null) },
                    modifier = Modifier.semantics { this.selected = isCurrent },
                    onClick = { onSelect(calendar.id); close() },
                )
            }
        }
    }
}

@Composable
private fun CalendarDot(calendar: Calendar) {
    Box(Modifier.size(10.dp).background(CalendarColors.parse(calendar.effectiveColor), CircleShape))
}
