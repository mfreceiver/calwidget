package cn.vectory.calwidget.ui.navigation

import android.os.Bundle
import androidx.compose.animation.AnimatedContentTransitionScope
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.lifecycle.ViewModelProvider
import androidx.compose.ui.Modifier
import androidx.navigation.NavBackStackEntry
import androidx.navigation.NavHostController
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.navArgument
import cn.vectory.calwidget.core.series.OccurrenceId
import cn.vectory.calwidget.ui.calendar.CalendarActions
import cn.vectory.calwidget.ui.calendar.CalendarScreen
import cn.vectory.calwidget.ui.detail.EventDetailScreen
import cn.vectory.calwidget.ui.editor.DraftHandoff
import cn.vectory.calwidget.ui.editor.FullEditorScreen
import cn.vectory.calwidget.ui.quickcreate.QuickCreateHost
import cn.vectory.calwidget.ui.quickcreate.QuickCreateRequest
import cn.vectory.calwidget.ui.settings.AccountSettingsScreen
import cn.vectory.calwidget.ui.settings.CalendarManagementScreen
import cn.vectory.calwidget.ui.settings.DefaultsSettingsScreen
import cn.vectory.calwidget.ui.settings.SettingsHomeScreen
import cn.vectory.calwidget.ui.settings.SyncSettingsScreen
import cn.vectory.calwidget.ui.settings.ViewSettingsScreen

/**
 * 应用导航图：日历（起点）→ 详情 / 快速创建 / 设置；详情 → 完整编辑器；快速创建 → 完整编辑器（草稿经
 * `DraftHandoff` 附在目标导航项上，快速创建抽屉由宿主关闭）。设置各子页使用横向滑入 / 滑出过渡，返回统一 popBackStack。
 */
@Composable
fun CalWidgetNavHost(navController: NavHostController, modifier: Modifier = Modifier) {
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
                onOpenCalendars = { navController.navigate(Routes.SETTINGS_CALENDARS) },
                onOpenDefaults = { navController.navigate(Routes.SETTINGS_DEFAULTS) },
                onOpenView = { navController.navigate(Routes.SETTINGS_VIEW) },
                onOpenSync = { navController.navigate(Routes.SETTINGS_SYNC) },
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
            )
        }

        composable(Routes.SETTINGS_DEFAULTS, enterTransition = SlideIn, exitTransition = SlideOut, popEnterTransition = PopSlideIn, popExitTransition = PopSlideOut) {
            DefaultsSettingsScreen(onBack = { navController.popBackStack() })
        }

        composable(Routes.SETTINGS_VIEW, enterTransition = SlideIn, exitTransition = SlideOut, popEnterTransition = PopSlideIn, popExitTransition = PopSlideOut) {
            ViewSettingsScreen(onBack = { navController.popBackStack() })
        }

        composable(Routes.SETTINGS_SYNC, enterTransition = SlideIn, exitTransition = SlideOut, popEnterTransition = PopSlideIn, popExitTransition = PopSlideOut) {
            SyncSettingsScreen(
                onBack = { navController.popBackStack() },
                onOpenConflicts = { eventId -> navController.navigate(Routes.recovery(eventId)) },
                onOpenAccount = { navController.navigate(Routes.SETTINGS_ACCOUNT) },
            )
        }
    }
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
