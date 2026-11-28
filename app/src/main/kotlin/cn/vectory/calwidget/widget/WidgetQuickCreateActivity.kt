package cn.vectory.calwidget.widget

import android.content.Intent
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.slideInVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Surface
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import cn.vectory.calwidget.core.model.AppSettings
import cn.vectory.calwidget.core.model.ThemeMode
import cn.vectory.calwidget.data.settings.SettingsRepository
import cn.vectory.calwidget.ui.navigation.DeepLink
import cn.vectory.calwidget.ui.navigation.Routes
import cn.vectory.calwidget.ui.quickcreate.QuickCreateScreen
import cn.vectory.calwidget.ui.theme.CalWidgetColors
import cn.vectory.calwidget.ui.theme.CalWidgetTheme
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject

/**
 * 挂件「+」/空白 → 快捷创建悬浮卡片（透明 Activity + 底部卡片），按入口决定初始焦点。
 * 保存/取消后 finish()；「完整模式」携带草稿跳转主应用完整编辑器。
 * 路由参数通过 Intent extras 传入（Hilt ViewModel 的 SavedStateHandle 从 Activity intent extras 读取默认值）。
 */
@AndroidEntryPoint
class WidgetQuickCreateActivity : AppCompatActivity() {
    @Inject lateinit var settingsRepository: SettingsRepository

    companion object {
        const val EXTRA_DATE = "date"
        const val EXTRA_TIME = "time"
        const val EXTRA_CALENDAR_ID = "calendarId"
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        window.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
        val date = intent.getStringExtra(EXTRA_DATE)
        val time = intent.getStringExtra(EXTRA_TIME)
        val calendarId = intent.getStringExtra(EXTRA_CALENDAR_ID)
        setContent {
            val settings by settingsRepository.settings.collectAsStateWithLifecycle(initialValue = AppSettings.DEFAULT)
            val darkTheme = when (settings.themeMode) {
                ThemeMode.SYSTEM -> isSystemInDarkTheme()
                ThemeMode.LIGHT -> false
                ThemeMode.DARK -> true
            }
            CalWidgetTheme(darkTheme = darkTheme, dynamicColor = settings.dynamicColor) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
                    Box(
                        Modifier.matchParentSize().background(Color.Black.copy(alpha = 0.32f))
                            .clickable(
                                interactionSource = remember { MutableInteractionSource() },
                                indication = null,
                                onClickLabel = "关闭快捷新建",
                            ) { finish() },
                    )
                    var visible by remember { mutableStateOf(false) }
                    LaunchedEffect(Unit) { visible = true }
                    AnimatedVisibility(visible, enter = slideInVertically { it }) {
                        Surface(
                            modifier = Modifier.fillMaxWidth().fillMaxHeight(0.9f),
                            shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
                            color = CalWidgetColors.cardContainer,
                            shadowElevation = 8.dp,
                        ) {
                            QuickCreateScreen(
                                date = date,
                                time = time,
                                calendarId = calendarId,
                                onOpenFullEditor = { _, _ ->
                                    startActivity(DeepLink.intent(this@WidgetQuickCreateActivity, Routes.editor(Routes.NEW_EVENT_ID)))
                                    finish()
                                },
                                onSaved = { finish() },
                                onCancelled = { finish() },
                                inFloatingCard = true,
                            )
                        }
                    }
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        recreate()
    }
}
