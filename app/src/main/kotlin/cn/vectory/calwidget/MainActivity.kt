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
import androidx.navigation.NavHostController
import androidx.navigation.compose.rememberNavController
import cn.vectory.calwidget.core.model.AppSettings
import cn.vectory.calwidget.core.model.ThemeMode
import cn.vectory.calwidget.data.settings.SettingsRepository
import cn.vectory.calwidget.di.AppGraph
import cn.vectory.calwidget.ui.navigation.CalWidgetNavHost
import cn.vectory.calwidget.ui.navigation.DeepLink
import cn.vectory.calwidget.ui.navigation.Routes
import cn.vectory.calwidget.ui.theme.CalWidgetTheme
import cn.vectory.calwidget.widget.WidgetUpdater
import dagger.hilt.android.AndroidEntryPoint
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

    /** 待处理的外部路由；由 Compose 侧消费后清空。 */
    private var pendingRoute by mutableStateOf<String?>(null)

    /** Android 13+ 运行时通知权限（提醒通知）；拒绝不打断使用，设置页自检卡可再次引导。 */
    private val requestNotifications =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    override fun onCreate(savedInstanceState: Bundle?) {
        installSplashScreen()
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        pendingRoute = if (savedInstanceState == null) consumeDeepLink(intent) else savedInstanceState.getString(DeepLink.EXTRA_ROUTE)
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
            val route = pendingRoute
            LaunchedEffect(route) {
                if (route != null) {
                    navController.navigateFromOutside(route)
                    pendingRoute = null
                }
            }

            CalWidgetTheme(darkTheme = darkTheme, dynamicColor = settings.dynamicColor) {
                Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                    CalWidgetNavHost(navController = navController)
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        // 打开应用即刷新挂件（REQUIREMENTS §5：打开应用时立即刷新）
        WidgetUpdater.update(this)
        AppGraph.setForeground(true)
    }

    override fun onPause() {
        AppGraph.setForeground(false)
        super.onPause()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        pendingRoute = consumeDeepLink(intent)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(DeepLink.EXTRA_ROUTE, pendingRoute)
    }

    private fun consumeDeepLink(intent: Intent?): String? =
        intent?.getStringExtra(DeepLink.EXTRA_ROUTE)?.takeIf { it.isNotBlank() }
            ?.also { intent.removeExtra(DeepLink.EXTRA_ROUTE) }
}

/** 外部路由：回到日历页时清掉其上的页面栈，其它页面直接叠加。 */
private fun NavHostController.navigateFromOutside(route: String) {
    if (route == Routes.CALENDAR) {
        popBackStack(route = Routes.CALENDAR, inclusive = false)
    } else {
        navigate(route)
    }
}
