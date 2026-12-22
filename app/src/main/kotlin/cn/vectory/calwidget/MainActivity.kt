package cn.vectory.calwidget

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color as AndroidColor
import android.os.Bundle
import kotlinx.coroutines.flow.first
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.core.content.ContextCompat
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import androidx.navigation.compose.rememberNavController
import cn.vectory.calwidget.core.model.AppSettings
import cn.vectory.calwidget.core.model.ThemeMode
import cn.vectory.calwidget.core.storage.CalendarRepository
import cn.vectory.calwidget.data.credential.CredentialStore
import cn.vectory.calwidget.data.settings.SettingsRepository
import cn.vectory.calwidget.di.AppGraph
import cn.vectory.calwidget.syncadapter.SyncToggleCoordinator
import cn.vectory.calwidget.ui.editor.DraftHandoff
import cn.vectory.calwidget.ui.navigation.CalWidgetSuiteRoot
import cn.vectory.calwidget.ui.navigation.DeepLink
import cn.vectory.calwidget.ui.navigation.Routes
import cn.vectory.calwidget.ui.navigation.navigateWithHandoff
import cn.vectory.calwidget.ui.theme.CalWidgetTheme
import cn.vectory.calwidget.widget.WidgetUpdater
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.inject.Inject

/**
 * 唯一 Activity：承载 [CalWidgetNavHost]。
 *
 * - 主题模式（跟随系统 / 浅色 / 深色）来自 [SettingsRepository]：Compose 侧按设置直接选择配色；AppCompat 夜间模式
 *   （values-night 等资源）由进程启动时的 `applyAppCompatNightModeOnce` 与设置页修改主题时同步，这里不再调用
 *   `setDefaultNightMode`（组合阶段调用会因设置流首帧占位值与真实值交替而无限重建 Activity）。
 * - 外部入口（挂件 / 通知）通过 [DeepLink.EXTRA_ROUTE] 传入目标路由（见 [DeepLink]），在 onCreate / onNewIntent 读取并导航。
 */
@AndroidEntryPoint
class MainActivity : AppCompatActivity() {

    @Inject
    lateinit var settingsRepository: SettingsRepository

    @Inject
    lateinit var credentialStore: CredentialStore

    @Inject
    lateinit var calendarRepository: CalendarRepository

    private val syncToggleCoordinator by lazy { SyncToggleCoordinator(applicationContext) }

    /** 待处理的外部路由；由 Compose 侧消费后清空。 */
    private var pendingRequest by mutableStateOf<NavigationRequest?>(null)

    /** Android 13+ 运行时通知权限（提醒通知）；拒绝不打断使用，设置页自检卡可再次引导。 */
    private val requestNotifications =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    override fun onCreate(savedInstanceState: Bundle?) {
        installSplashScreen()
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        pendingRequest = if (savedInstanceState == null) consumeDeepLink(intent) else savedInstanceState.toNavigationRequest()
        if (savedInstanceState == null &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            requestNotifications.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
        setContent {
            val settings by settingsRepository.settings.collectAsStateWithLifecycle(initialValue = AppSettings.DEFAULT)
            val darkTheme = when (settings.themeMode) {
                ThemeMode.SYSTEM -> isSystemInDarkTheme()
                ThemeMode.LIGHT -> false
                ThemeMode.DARK -> true
            }
            // AppCompat 夜间模式已由进程启动时的 applyAppCompatNightModeOnce 同步为持久化的主题模式，
            // Activity 自身配置（isSystemInDarkTheme）即与之一致；这里只按配色切换系统栏样式。
            LaunchedEffect(darkTheme) {
                enableEdgeToEdge(
                    statusBarStyle = if (darkTheme) {
                        SystemBarStyle.dark(AndroidColor.TRANSPARENT)
                    } else {
                        SystemBarStyle.light(AndroidColor.TRANSPARENT, AndroidColor.TRANSPARENT)
                    },
                    navigationBarStyle = if (darkTheme) {
                        SystemBarStyle.dark(AndroidColor.TRANSPARENT)
                    } else {
                        SystemBarStyle.light(AndroidColor.TRANSPARENT, AndroidColor.TRANSPARENT)
                    },
                )
            }

            val navController = rememberNavController()
            val request = pendingRequest
            LaunchedEffect(request) {
                if (request != null) {
                    navController.currentBackStackEntryFlow.first()
                    if (request.route == Routes.CALENDAR) {
                        navController.popBackStack(route = Routes.CALENDAR, inclusive = false)
                    } else {
                        try {
                            navController.navigateWithHandoff(request.route, request.handoff)
                            request.todoHandoff?.let { bundle ->
                                navController.currentBackStackEntry?.savedStateHandle?.set(
                                    DraftHandoff.EXTRA_TODO, bundle,
                                )
                            }
                        } catch (e: IllegalArgumentException) {
                            if (!Routes.isDetailRoute(request.route)) throw e
                            navController.navigate(Routes.EXPIRED_DETAIL)
                        }
                    }
                    pendingRequest = null
                }
            }

            CalWidgetTheme(darkTheme = darkTheme, dynamicColor = settings.dynamicColor) {
                Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                    CalWidgetSuiteRoot(
                        navController = navController,
                        settings = settings,
                        isAccountConfigured = { withContext(Dispatchers.IO) { credentialStore.isAvailable } },
                        onUpdateSuiteSettings = ::updateSuiteSettings,
                    )
                }
            }
        }
    }

    private fun updateSuiteSettings(transform: (AppSettings) -> AppSettings) {
        lifecycleScope.launch {
            val before = settingsRepository.current()
            settingsRepository.update(transform)
            val updated = settingsRepository.current()
            withContext(Dispatchers.IO) {
                // 「日历 ↔ 服务器」或「任务 ↔ 服务器」类别开关变化：此前已入库但尚未分类的集合按服务器宣告能力
                // 与当前启用的类别重算默认通道（独立待办集合 / 混合集合开待办；类别关闭则不默认开启对应通道），
                // 否则待办页会一直停在「未开启待办清单」，或「通道开、类别关」让同步引擎每轮全量重拉。
                if (updated.calendarServerSyncEnabled != before.calendarServerSyncEnabled ||
                    updated.todosServerSyncEnabled != before.todosServerSyncEnabled
                ) {
                    calendarRepository.applyDeclaredChannelDefaultsToUnclassified(
                        eventsEnabled = updated.calendarServerSyncEnabled,
                        todosEnabled = updated.todosServerSyncEnabled,
                    )
                }
                val accountName = credentialStore.get()?.username?.takeIf { it.isNotBlank() }
                if (accountName != null && updated.contactsServerSyncEnabled) {
                    if (updated.contactsSystemSyncEnabled) {
                        syncToggleCoordinator.ensureAccount(accountName)
                        syncToggleCoordinator.setContactsSystemSyncEnabled(accountName, true)
                    } else {
                        syncToggleCoordinator.setContactsSystemSyncEnabled(accountName, false)
                    }
                }
                syncToggleCoordinator.refresh(
                    serverSyncEnabled = updated.contactsServerSyncEnabled,
                    systemSyncRequested = updated.contactsSystemSyncEnabled,
                    expectedAccountName = accountName,
                )
            }
            // 任一「本应用 ↔ 服务器」类别从关闭变为开启：立即同步一次，让新开启的数据无需等待下一次触发即可出现；
            // 通讯录新开启（服务器同步或系统接管任一从关到开）时还须加急请求系统 SyncAdapter——接管开启后主引擎请求会裁掉通讯录类别
            val contactsNewlyActive = updated.newlyActivatedContacts(before)
            if (updated.newlyEnabledServerCategory(before) || contactsNewlyActive) {
                AppGraph.requestSyncIfConfigured(systemContacts = contactsNewlyActive)
            }
        }
    }

    override fun onResume() {
        super.onResume()
        // 打开应用即刷新挂件（REQUIREMENTS §5：打开应用时立即刷新）
        WidgetUpdater.update(this)
        setGraphForeground(true)
        lifecycleScope.launch(Dispatchers.IO) {
            val current = settingsRepository.current()
            val accountName = credentialStore.get()?.username?.takeIf { it.isNotBlank() }
            syncToggleCoordinator.refresh(
                serverSyncEnabled = current.contactsServerSyncEnabled,
                systemSyncRequested = current.contactsSystemSyncEnabled,
                expectedAccountName = accountName,
            )
        }
    }

    override fun onPause() {
        setGraphForeground(false)
        super.onPause()
    }

    private fun setGraphForeground(foreground: Boolean) = AppGraph.setForeground(foreground)

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        pendingRequest = consumeDeepLink(intent)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(DeepLink.EXTRA_ROUTE, pendingRequest?.route)
        outState.putBundle(DraftHandoff.EXTRA_HANDOFF, pendingRequest?.handoff?.toBundle())
        outState.putBundle(DraftHandoff.EXTRA_TODO, pendingRequest?.todoHandoff)
    }

    private fun consumeDeepLink(intent: Intent?): NavigationRequest? {
        val request = intent?.extras?.toNavigationRequest()
        intent?.removeExtra(DeepLink.EXTRA_ROUTE)
        intent?.removeExtra(DraftHandoff.EXTRA_HANDOFF)
        intent?.removeExtra(DraftHandoff.EXTRA_TODO)
        return request
    }

    private fun Bundle.toNavigationRequest(): NavigationRequest? {
        val route = getString(DeepLink.EXTRA_ROUTE)?.takeIf { it.isNotBlank() } ?: return null
        val handoff = if (route == Routes.editor(Routes.NEW_EVENT_ID)) {
            runCatching { getBundle(DraftHandoff.EXTRA_HANDOFF)?.let(DraftHandoff::fromBundle) }.getOrNull()
        } else null
        return NavigationRequest(route, handoff, if (route == Routes.todoEditor()) getBundle(DraftHandoff.EXTRA_TODO) else null)
    }

    private data class NavigationRequest(val route: String, val handoff: DraftHandoff.Pending?, val todoHandoff: Bundle?)
}
