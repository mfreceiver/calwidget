package cn.vectory.calwidget.ui.navigation

import android.content.Intent
import android.os.Bundle
import androidx.compose.animation.AnimatedContentTransitionScope
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CalendarMonth
import androidx.compose.material.icons.filled.CheckBox
import androidx.compose.material.icons.filled.Contacts
import androidx.compose.material.icons.outlined.CalendarMonth
import androidx.compose.material.icons.outlined.CheckBox
import androidx.compose.material.icons.outlined.Contacts
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.ViewModelProvider
import androidx.navigation.NavBackStackEntry
import androidx.navigation.NavHostController
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.navArgument
import cn.vectory.calwidget.core.model.AppSettings
import cn.vectory.calwidget.core.series.OccurrenceId
import cn.vectory.calwidget.ui.calendar.CalendarActions
import cn.vectory.calwidget.ui.calendar.CalendarScreen
import cn.vectory.calwidget.ui.contacts.ContactEditorScreen
import cn.vectory.calwidget.ui.contacts.ContactsScreen
import cn.vectory.calwidget.ui.detail.EventDetailScreen
import cn.vectory.calwidget.ui.editor.DraftHandoff
import cn.vectory.calwidget.ui.editor.FullEditorScreen
import cn.vectory.calwidget.ui.onboarding.OnboardingPrefs
import cn.vectory.calwidget.ui.onboarding.OnboardingSyncMatrixSheet
import cn.vectory.calwidget.ui.quickcreate.QuickCreateHost
import cn.vectory.calwidget.ui.quickcreate.QuickCreateRequest
import cn.vectory.calwidget.ui.settings.AccountSettingsScreen
import cn.vectory.calwidget.ui.settings.CalendarManagementScreen
import cn.vectory.calwidget.ui.settings.ContactSettingsScreen
import cn.vectory.calwidget.ui.settings.DefaultsSettingsScreen
import cn.vectory.calwidget.ui.settings.SettingsHomeScreen
import cn.vectory.calwidget.ui.settings.SyncSettingsScreen
import cn.vectory.calwidget.ui.settings.TodoListsScreen
import cn.vectory.calwidget.ui.settings.TodoSettingsScreen
import cn.vectory.calwidget.ui.settings.ViewSettingsScreen
import cn.vectory.calwidget.ui.todos.TodoEditorScreen
import cn.vectory.calwidget.ui.todos.TodosScreen
import cn.vectory.calwidget.ui.quickcreate.QuickCreateActivity

/**
 * 应用顶层套件外壳：按 [SuiteNavigationPolicy] 动态展示底栏（默认仅日历时完全隐藏），
 * 处理当前标签被隐藏时的平滑回退，并在首次配置账户后弹出一次 [OnboardingSyncMatrixSheet]。
 */
@Composable
fun CalWidgetSuiteRoot(
    navController: NavHostController,
    settings: AppSettings,
    isAccountConfigured: suspend () -> Boolean,
    onUpdateSuiteSettings: ((AppSettings) -> AppSettings) -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val backStackEntry by navController.currentBackStackEntryAsState()
    val currentRoute = backStackEntry?.destination?.route
    val visibleTabs = SuiteNavigationPolicy.visibleTabs(settings)
    val showBottomBar = SuiteNavigationPolicy.shouldShowBottomBar(currentRoute, settings)
    var showOnboarding by remember { mutableStateOf(false) }

    LaunchedEffect(currentRoute, settings.todosServerSyncEnabled, settings.contactsServerSyncEnabled, settings.contactsSystemSyncEnabled) {
        val fallback = SuiteNavigationPolicy.fallbackRouteIfHidden(currentRoute, settings)
        if (fallback != null) {
            navController.popBackStack(route = fallback, inclusive = false)
        }
    }

    LaunchedEffect(currentRoute) {
        if (currentRoute == Routes.CALENDAR && !OnboardingPrefs.isSyncMatrixDone(context)) {
            if (isAccountConfigured()) showOnboarding = true
        }
    }

    Scaffold(
        modifier = modifier,
        containerColor = MaterialTheme.colorScheme.background,
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        bottomBar = {
            if (showBottomBar) {
                NavigationBar {
                    visibleTabs.forEach { tab ->
                        val selected = currentRoute == tab.route
                        NavigationBarItem(
                            selected = selected,
                            onClick = { if (!selected) navController.navigateToTopLevel(tab.route) },
                            icon = {
                                Icon(
                                    imageVector = when (tab) {
                                        SuiteTab.CALENDAR -> if (selected) Icons.Filled.CalendarMonth else Icons.Outlined.CalendarMonth
                                        SuiteTab.TODOS -> if (selected) Icons.Filled.CheckBox else Icons.Outlined.CheckBox
                                        SuiteTab.CONTACTS -> if (selected) Icons.Filled.Contacts else Icons.Outlined.Contacts
                                    },
                                    contentDescription = tab.label,
                                )
                            },
                            label = { Text(tab.label) },
                        )
                    }
                }
            }
        },
    ) { innerPadding ->
        CalWidgetNavHost(
            navController = navController,
            modifier = Modifier
                .padding(bottom = innerPadding.calculateBottomPadding())
                .consumeWindowInsets(innerPadding),
        )
    }

    if (showOnboarding) {
        OnboardingSyncMatrixSheet(
            settings = settings,
            onUpdateSettings = onUpdateSuiteSettings,
            onDismiss = {
                OnboardingPrefs.markSyncMatrixDone(context)
                showOnboarding = false
            },
            onConfirm = {
                OnboardingPrefs.markSyncMatrixDone(context)
                showOnboarding = false
            },
        )
    }
}

/**
 * 应用导航图：日历（起点）→ 详情 / 快速创建 / 设置；详情 → 完整编辑器；快速创建 → 完整编辑器（草稿经
 * `DraftHandoff` 附在目标导航项上，快速创建抽屉由宿主关闭）。设置各子页使用横向滑入 / 滑出过渡，返回统一 popBackStack。
 */
@Composable
fun CalWidgetNavHost(navController: NavHostController, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    NavHost(navController = navController, startDestination = Routes.CALENDAR, modifier = modifier) {
        composable(Routes.CALENDAR) {
            CalendarScreen(
                CalendarActions(
                    onOpenSettings = { navController.navigate(Routes.SETTINGS) },
                    onOpenAccount = { navController.navigate(Routes.SETTINGS_ACCOUNT) },
                    onOpenSyncSettings = { navController.navigate(Routes.SETTINGS_SYNC) },
                    onOpenFullEditor = { pending ->
                        navController.navigateWithHandoff(Routes.editor(Routes.NEW_EVENT_ID), pending)
                    },
                    onOpenRecovery = { id -> navController.navigate(Routes.recovery(id)) },
                    onOpenEditor = { id, occurrence -> navController.openEditor(id, occurrence) },
                ),
            )
        }

        composable(Routes.TODO_OPEN) { entry ->
            TodosScreen(
                initialTodoId = entry.arguments?.getString("todoId"),
                onOpenSettings = { navController.navigate(Routes.SETTINGS) },
                onOpenEditor = { navController.navigate(Routes.todoEditor(it)) },
                onCreateTodo = { navController.navigate(Routes.todoEditor()) },
                onFinishRequest = { navController.popBackStack() },
            )
        }

        composable(Routes.TODOS) {
            TodosScreen(
                onOpenSettings = { navController.navigate(Routes.SETTINGS) },
                onOpenEditor = { todoId -> navController.navigate(Routes.todoEditor(todoId)) },
                onCreateTodo = {
                    val intent = Intent(context, QuickCreateActivity::class.java)
                        .putExtra(QuickCreateActivity.EXTRA_MODE, QuickCreateActivity.MODE_TODO)
                    context.startActivity(intent)
                },
                onOpenTodoLists = { navController.openSettings(Routes.SETTINGS_TODO_LISTS) },
                onOpenTodoSync = { navController.openSettings(Routes.settingsSync(Routes.FOCUS_TODOS), syncFocus = Routes.FOCUS_TODOS) },
            )
        }

        composable(
            route = Routes.TODO_EDITOR,
            arguments = listOf(navArgument(Routes.ARG_TODO_ID) { type = NavType.StringType }),
        ) { entry ->
            val rawId = entry.arguments?.getString(Routes.ARG_TODO_ID)
            val todoId = rawId?.takeIf { it.isNotBlank() && it != Routes.NEW_TODO_ID }
            TodoEditorScreen(
                todoId = todoId,
                handoff = entry.savedStateHandle.get<Bundle>(DraftHandoff.EXTRA_TODO)
                    ?.let { bundle -> bundle.keySet().associateWith { bundle.getString(it).orEmpty() } },
                onSaved = { navController.popBackStack() },
                onCancelled = { navController.popBackStack() },
                onOpenTodoLists = { navController.openSettings(Routes.SETTINGS_TODO_LISTS) },
                onOpenTodoSync = { navController.openSettings(Routes.settingsSync(Routes.FOCUS_TODOS), syncFocus = Routes.FOCUS_TODOS) },
            )
        }

        composable(Routes.CONTACTS) {
            ContactsScreen(
                onOpenSettings = { navController.navigate(Routes.SETTINGS) },
                onOpenEditor = { contactId -> navController.navigate(Routes.contactEditor(contactId)) },
                onCreateContact = { navController.navigate(Routes.contactEditor(null)) },
            )
        }

        composable(
            route = Routes.CONTACT_EDITOR,
            arguments = listOf(navArgument(Routes.ARG_CONTACT_ID) { type = NavType.StringType }),
        ) { entry ->
            val rawId = entry.arguments?.getString(Routes.ARG_CONTACT_ID)
            val contactId = rawId?.takeIf { it.isNotBlank() && it != Routes.NEW_CONTACT_ID }
            ContactEditorScreen(
                contactId = contactId,
                onSaved = { navController.popBackStack() },
                onCancelled = { navController.popBackStack() },
            )
        }

        composable(Routes.DETAIL, listOf(navArgument(Routes.ARG_TOKEN) { type = NavType.StringType })) {
            RoutedDetail(navController)
        }
        composable(Routes.RESOURCE_RECOVERY, listOf(navArgument(Routes.ARG_RESOURCE_ID) { type = NavType.StringType })) {
            RoutedDetail(navController)
        }
        composable(
            route = Routes.LEGACY_DETAIL,
            arguments = listOf(
                navArgument(Routes.ARG_EVENT_ID) { type = NavType.StringType },
                navArgument(Routes.ARG_CONFLICT) { type = NavType.BoolType; defaultValue = false },
                navArgument(Routes.ARG_OCCURRENCE_START) { type = NavType.StringType; defaultValue = "" },
                navArgument(Routes.ARG_ALL_DAY_DATE) { type = NavType.StringType; defaultValue = "" },
                navArgument(Routes.ARG_TARGET_START) { type = NavType.StringType; defaultValue = "" },
                navArgument(Routes.ARG_TARGET_DATE) { type = NavType.StringType; defaultValue = "" },
            ),
        ) {
            RoutedDetail(navController)
        }

        composable(
            route = Routes.QUICK_CREATE,
            arguments = Routes.optionalQueryArguments(),
        ) { entry ->
            LaunchedEffect(entry) {
                val calendar = navController.getBackStackEntry(Routes.CALENDAR)
                ViewModelProvider(calendar)[QuickCreateHost::class.java].open(
                    QuickCreateRequest(entry.optionalString(Routes.ARG_DATE), entry.optionalString(Routes.ARG_TIME),
                        entry.optionalString(Routes.ARG_CALENDAR_ID)),
                )
                navController.popBackStack(Routes.CALENDAR, inclusive = false)
            }
        }

        composable(
            route = Routes.EDITOR,
            arguments = listOf(navArgument(Routes.ARG_EVENT_ID) { type = NavType.StringType }) + Routes.optionalQueryArguments(),
        ) { entry ->
            val handoff = entry.savedStateHandle.get<Bundle>(DraftHandoff.KEY_HANDOFF)?.let(DraftHandoff::fromBundle)
            FullEditorScreen(
                handoff = handoff,
                onSaved = { navController.popBackStack() },
                onCancelled = { navController.popBackStack() },
            )
        }

        composable(
            route = Routes.OCCURRENCE_EDITOR,
            arguments = listOf(navArgument(Routes.ARG_EVENT_ID) { type = NavType.StringType },
                navArgument(Routes.ARG_TOKEN) { type = NavType.StringType }),
        ) {
            FullEditorScreen(
                handoff = null,
                onSaved = { navController.popBackStack() },
                onCancelled = { navController.popBackStack() },
            )
        }

        composable(Routes.SETTINGS, enterTransition = SlideIn, exitTransition = SlideOut, popEnterTransition = PopSlideIn, popExitTransition = PopSlideOut) {
            SettingsHomeScreen(
                onBack = { navController.popBackStack() },
                onOpenAccount = { navController.navigate(Routes.SETTINGS_ACCOUNT) },
                onOpenDefaults = { navController.navigate(Routes.SETTINGS_DEFAULTS) },
                onOpenView = { navController.navigate(Routes.SETTINGS_VIEW) },
                onOpenSync = { navController.openSettings(Routes.SETTINGS_SYNC) },
                onOpenTodos = { navController.openSettings(Routes.SETTINGS_TODOS) },
                onOpenContacts = { navController.navigate(Routes.SETTINGS_CONTACTS) },
            )
        }

        composable(Routes.SETTINGS_ACCOUNT, enterTransition = SlideIn, exitTransition = SlideOut, popEnterTransition = PopSlideIn, popExitTransition = PopSlideOut) {
            AccountSettingsScreen(
                onBack = { navController.popBackStack() },
                onSaved = { navController.popBackStack() },
            )
        }

        composable(Routes.SETTINGS_CALENDARS, enterTransition = SlideIn, exitTransition = SlideOut, popEnterTransition = PopSlideIn, popExitTransition = PopSlideOut) {
            CalendarManagementScreen(
                onBack = { navController.popBackStack() },
                onOpenAccount = { navController.navigate(Routes.SETTINGS_ACCOUNT) },
                onOpenTodoLists = { navController.openSettings(Routes.SETTINGS_TODO_LISTS) },
            )
        }

        composable(
            Routes.SETTINGS_CALENDARS_PATTERN,
            arguments = listOf(navArgument(Routes.ARG_CALENDAR_ID) {
                type = NavType.StringType
                nullable = true
                defaultValue = null
            }),
            enterTransition = SlideIn, exitTransition = SlideOut,
            popEnterTransition = PopSlideIn, popExitTransition = PopSlideOut,
        ) { entry ->
            CalendarManagementScreen(
                onBack = { navController.popBackStack() },
                onOpenAccount = { navController.navigate(Routes.SETTINGS_ACCOUNT) },
                focusCalendarId = entry.optionalString(Routes.ARG_CALENDAR_ID),
                onOpenTodoLists = { navController.openSettings(Routes.SETTINGS_TODO_LISTS) },
            )
        }

        composable(Routes.SETTINGS_DEFAULTS, enterTransition = SlideIn, exitTransition = SlideOut, popEnterTransition = PopSlideIn, popExitTransition = PopSlideOut) {
            DefaultsSettingsScreen(
                onBack = { navController.popBackStack() },
                onOpenCalendars = { navController.openSettings(Routes.SETTINGS_CALENDARS) },
                onOpenSync = { navController.openSettings(Routes.SETTINGS_SYNC) },
            )
        }

        composable(Routes.SETTINGS_VIEW, enterTransition = SlideIn, exitTransition = SlideOut, popEnterTransition = PopSlideIn, popExitTransition = PopSlideOut) {
            ViewSettingsScreen(onBack = { navController.popBackStack() })
        }

        composable(Routes.SETTINGS_SYNC, enterTransition = SlideIn, exitTransition = SlideOut, popEnterTransition = PopSlideIn, popExitTransition = PopSlideOut) {
            RoutedSyncSettings(navController)
        }

        // 契约 §6：带定位参数的同步页（`settings/sync?focus=…`），参数可空，未知值由页面忽略。
        composable(
            Routes.SETTINGS_SYNC_PATTERN,
            arguments = listOf(navArgument(Routes.ARG_SYNC_FOCUS) { type = NavType.StringType; nullable = true; defaultValue = null }),
            enterTransition = SlideIn,
            exitTransition = SlideOut,
            popEnterTransition = PopSlideIn,
            popExitTransition = PopSlideOut,
        ) { entry ->
            RoutedSyncSettings(navController, focus = entry.optionalString(Routes.ARG_SYNC_FOCUS))
        }

        composable(Routes.SETTINGS_TODOS, enterTransition = SlideIn, exitTransition = SlideOut, popEnterTransition = PopSlideIn, popExitTransition = PopSlideOut) {
            TodoSettingsScreen(
                onBack = { navController.popBackStack() },
                onOpenLists = { navController.openSettings(Routes.SETTINGS_TODO_LISTS) },
                onOpenSync = { navController.openSettings(Routes.settingsSync(Routes.FOCUS_TODOS), syncFocus = Routes.FOCUS_TODOS) },
            )
        }

        composable(Routes.SETTINGS_TODO_LISTS, enterTransition = SlideIn, exitTransition = SlideOut, popEnterTransition = PopSlideIn, popExitTransition = PopSlideOut) {
            TodoListsScreen(
                onBack = { navController.popBackStack() },
                onOpenSync = { navController.openSettings(Routes.settingsSync(Routes.FOCUS_TODOS), syncFocus = Routes.FOCUS_TODOS) },
                onOpenCalendar = { id -> navController.openCalendar(id) },
            )
        }

        composable(Routes.SETTINGS_CONTACTS, enterTransition = SlideIn, exitTransition = SlideOut, popEnterTransition = PopSlideIn, popExitTransition = PopSlideOut) {
            ContactSettingsScreen(
                onBack = { navController.popBackStack() },
                onOpenSync = { focus -> navController.navigate(Routes.settingsSync(focus)) },
            )
        }
    }
}

@Composable
private fun RoutedSyncSettings(navController: NavHostController, focus: String? = null) {
    SyncSettingsScreen(
        onBack = { navController.popBackStack() },
        onOpenConflicts = { eventId -> navController.navigate(Routes.recovery(eventId)) },
        onOpenAccount = { navController.navigate(Routes.SETTINGS_ACCOUNT) },
        onOpenTodos = { navController.navigate(Routes.TODO_CONFLICTS) },
        onOpenContacts = { navController.navigateToTopLevel(Routes.CONTACTS) },
        focus = focus,
        onOpenTodoSettings = { navController.openSettings(Routes.SETTINGS_TODOS) },
    )
}

/** 站内跳转：若上一项正是目标且定位一致则返回，避免来回堆叠；否则 launchSingleTop。 */
private fun NavHostController.openSettings(route: String, syncFocus: String? = null) {
    val prev = previousBackStackEntry
    val same = prev != null && (
        prev.destination.route == route ||
            (syncFocus != null && prev.destination.route == Routes.SETTINGS_SYNC_PATTERN &&
                prev.arguments?.getString(Routes.ARG_SYNC_FOCUS) == syncFocus)
        )
    if (same) popBackStack() else navigate(route) { launchSingleTop = true }
}

private fun NavHostController.openCalendar(id: String) {
    val prev = previousBackStackEntry
    val same = prev != null && prev.destination.route == Routes.SETTINGS_CALENDARS_PATTERN &&
        prev.arguments?.getString(Routes.ARG_CALENDAR_ID) == id
    if (same) popBackStack() else navigate(Routes.settingsCalendars(id)) { launchSingleTop = true }
}

private fun NavHostController.openEditor(id: String, occurrence: OccurrenceId?) {
    navigate(if (occurrence == null) Routes.editor(id) else Routes.editor(id, occurrence))
}

@Composable
private fun RoutedDetail(navController: NavHostController) {
    EventDetailScreen(
        onOpenEditor = { id, occurrence -> navController.openEditor(id, occurrence) },
        onOpenRecovery = { navController.navigate(Routes.recovery(it)) },
        onClosed = { navController.popBackStack() },
    )
}

/** 前进：新页面从右侧滑入。 */
private val SlideIn: AnimatedContentTransitionScope<NavBackStackEntry>.() -> EnterTransition = {
    slideInHorizontally(initialOffsetX = { it }) + fadeIn()
}

/** 前进：旧页面向左轻移并淡出。 */
private val SlideOut: AnimatedContentTransitionScope<NavBackStackEntry>.() -> ExitTransition = {
    slideOutHorizontally(targetOffsetX = { -it / 3 }) + fadeOut()
}

/** 返回：上层页面从左侧滑回。 */
private val PopSlideIn: AnimatedContentTransitionScope<NavBackStackEntry>.() -> EnterTransition = {
    slideInHorizontally(initialOffsetX = { -it / 3 }) + fadeIn()
}

/** 返回：当前页面向右滑出。 */
private val PopSlideOut: AnimatedContentTransitionScope<NavBackStackEntry>.() -> ExitTransition = {
    slideOutHorizontally(targetOffsetX = { it }) + fadeOut()
}

/** `Routes.quickCreate(...)` / `Routes.editor(...)` 的三个可空查询参数（缺省为空串）。 */
private fun Routes.optionalQueryArguments() = listOf(
    navArgument(ARG_DATE) { type = NavType.StringType; defaultValue = "" },
    navArgument(ARG_TIME) { type = NavType.StringType; defaultValue = "" },
    navArgument(ARG_CALENDAR_ID) { type = NavType.StringType; defaultValue = "" },
)

/** 空串视为未提供（`Routes.quickCreate(null, …)` 会生成 `date=` 这类空参数）。 */
private fun NavBackStackEntry.optionalString(name: String): String? = arguments?.getString(name)?.takeIf { it.isNotBlank() }

internal fun NavHostController.navigateWithHandoff(route: String, handoff: DraftHandoff.Pending?) {
    navigate(route)
    if (handoff != null) {
        currentBackStackEntry?.savedStateHandle?.set(DraftHandoff.KEY_HANDOFF, handoff.toBundle())
    }
}

/** 切换到顶层套件标签：以 [Routes.CALENDAR] 为锚点保存/恢复各自导航状态。 */
internal fun NavHostController.navigateToTopLevel(route: String) {
    navigate(route) {
        popUpTo(Routes.CALENDAR) { saveState = true }
        launchSingleTop = true
        restoreState = true
    }
}
