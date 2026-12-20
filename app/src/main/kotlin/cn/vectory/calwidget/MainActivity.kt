package cn.vectory.calwidget

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color as AndroidColor
import android.os.Bundle
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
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
 * - 主题模式（跟随系统 / 浅色 / 深色）来自 [SettingsRepository]：Compose 侧按设置直接选择配色，
 *   同时调用 [AppCompatDelegate.setDefaultNightMode] 让 Android 资源（values-night 等）保持一致。
 * - 外部入口（挂件 / 通知）通过 [DeepLink.EXTRA_ROUTE] 传入目标路由（见 [DeepLink]），在 onCreate / onNewIntent 读取并导航。
 */
@AndroidEntryPoint
class MainActivity : AppCompatActivity() {

    @Inject
    lateinit var settingsRepository: SettingsRepository

    @Inject
    lateinit var credentialStore: CredentialStore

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
            LaunchedEffect(settings.themeMode, darkTheme) {
                AppCompatDelegate.setDefaultNightMode(
                    when (settings.themeMode) {
                        ThemeMode.SYSTEM -> AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM
                        ThemeMode.LIGHT -> AppCompatDelegate.MODE_NIGHT_NO
                        ThemeMode.DARK -> AppCompatDelegate.MODE_NIGHT_YES
                    },
                )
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
                    if (request.route == Routes.CALENDAR) {
                        navController.popBackStack(route = Routes.CALENDAR, inclusive = false)
                    } else {
                        try {
                            navController.navigateWithHandoff(request.route, request.handoff)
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
            settingsRepository.update(transform)
            val updated = settingsRepository.current()
            withContext(Dispatchers.IO) {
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
        }
    }

    override fun onResume() {
        super.onResume()
        // 打开应用即刷新挂件（REQUIREMENTS §5：打开应用时立即刷新）
        WidgetUpdater.update(this)
        AppGraph.setForeground(true)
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
        AppGraph.setForeground(false)
        super.onPause()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        pendingRequest = consumeDeepLink(intent)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(DeepLink.EXTRA_ROUTE, pendingRequest?.route)
        outState.putBundle(DraftHandoff.EXTRA_HANDOFF, pendingRequest?.handoff?.toBundle())
    }

    private fun consumeDeepLink(intent: Intent?): NavigationRequest? {
        val request = intent?.extras?.toNavigationRequest()
        intent?.removeExtra(DeepLink.EXTRA_ROUTE)
        intent?.removeExtra(DraftHandoff.EXTRA_HANDOFF)
        return request
    }

    private fun Bundle.toNavigationRequest(): NavigationRequest? {
        val route = getString(DeepLink.EXTRA_ROUTE)?.takeIf { it.isNotBlank() } ?: return null
        val handoff = if (route == Routes.editor(Routes.NEW_EVENT_ID)) {
            runCatching { getBundle(DraftHandoff.EXTRA_HANDOFF)?.let(DraftHandoff::fromBundle) }.getOrNull()
        } else null
        return NavigationRequest(route, handoff)
    }

    private data class NavigationRequest(val route: String, val handoff: DraftHandoff.Pending?)
}
