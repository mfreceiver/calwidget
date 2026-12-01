package cn.vectory.calwidget.widget

import android.content.Intent
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import cn.vectory.calwidget.core.model.AppSettings
import cn.vectory.calwidget.core.model.ThemeMode
import cn.vectory.calwidget.data.settings.SettingsRepository
import android.net.Uri
import cn.vectory.calwidget.core.series.OccurrenceId
import cn.vectory.calwidget.core.series.DefaultOccurrenceIdCodec
import cn.vectory.calwidget.core.storage.LegacyOccurrenceRef
import cn.vectory.calwidget.ui.detail.DetailTarget
import cn.vectory.calwidget.ui.detail.EventDetailSheet
import cn.vectory.calwidget.ui.navigation.DeepLink
import cn.vectory.calwidget.ui.navigation.Routes
import cn.vectory.calwidget.ui.theme.CalWidgetTheme
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject

/**
 * 挂件点行 / 通知点击 → 悬浮查看卡片（只读查看模式；可编辑时「编辑」跳转主应用完整编辑器；「进入主应用」跳转主应用查看模式）。
 * 透明 Dialog 风格 Activity，操作完成后 finish()，不拉起主界面全屏页（对齐 miwidget DetailActivity）。
 *
 * 挂件行点击使用 NEW_TASK + CLEAR_TOP：同一任务已有本 Activity 时不会重新走 onCreate，
 * 因此目标实例保存在 Compose 状态里，并在 onNewIntent 中重读——否则先点 30 日、再点 31 日会继续显示 30 日。
 */
@AndroidEntryPoint
class WidgetEventDetailActivity : AppCompatActivity() {
    @Inject lateinit var settingsRepository: SettingsRepository

    private var target by mutableStateOf<DetailTarget>(DetailTarget.Expired)
    private var resolvedToken: String? = null

    companion object {
        const val EXTRA_TOKEN = "token"
        const val EXTRA_EVENT_ID = "eventId"
        const val EXTRA_OCCURRENCE_START = "occurrenceStart"
        /** 全天实例的权威民用日期（epochDay）；与毫秒同时传入，跳时日靠它区分相邻日期。 */
        const val EXTRA_ALL_DAY_DATE = "allDayDate"
        /** 最终显示起点（毫秒）/ 日期（epochDay）：改期例外可能已不在原始系列起点。 */
        const val EXTRA_TARGET_START = "targetStart"
        const val EXTRA_TARGET_DATE = "targetDate"
        internal fun contentIntent(context: android.content.Context, id: OccurrenceId): Intent {
            val token = DefaultOccurrenceIdCodec.encode(id)
            return Intent(context, WidgetEventDetailActivity::class.java)
                .setData(Uri.Builder().scheme("calwidget").authority("detail-v1").appendPath(token).build())
                .putExtra(EXTRA_TOKEN, token)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        window.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
        target = savedInstanceState?.getString(EXTRA_TOKEN)?.let { DetailTarget.Token(it) } ?: readTarget(intent)
        setContent {
            val settings by settingsRepository.settings.collectAsStateWithLifecycle(initialValue = AppSettings.DEFAULT)
            val darkTheme = when (settings.themeMode) {
                ThemeMode.SYSTEM -> isSystemInDarkTheme()
                ThemeMode.LIGHT -> false
                ThemeMode.DARK -> true
            }
            CalWidgetTheme(darkTheme = darkTheme, dynamicColor = settings.dynamicColor) {
                val shownTarget = target
                EventDetailSheet(
                    target = shownTarget,
                    onRecover = { id ->
                        startActivity(DeepLink.intent(this, Routes.recovery(id)))
                        finish()
                    },
                    onEdit = { id, occurrence ->
                        val route = if (occurrence == null) Routes.editor(id) else Routes.editor(id, occurrence)
                        startActivity(DeepLink.intent(this, route))
                        finish()
                    },
                    onDismiss = { finish() },
                    fromWidget = true,
                    onResolved = { id ->
                        if (target == shownTarget) resolvedToken = DefaultOccurrenceIdCodec.encode(id)
                    },
                    onOpenApp = { id ->
                        startActivity(DeepLink.intent(this, Routes.detail(id)))
                        finish()
                    },
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        resolvedToken = null
        target = readTarget(intent)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        val token = (target as? DetailTarget.Token)?.value ?: resolvedToken
        token?.let { outState.putString(EXTRA_TOKEN, it) }
        super.onSaveInstanceState(outState)
    }

    private fun readTarget(intent: Intent?): DetailTarget {
        if (intent == null) return DetailTarget.Expired
        if (intent.hasExtra(EXTRA_TOKEN)) return DetailTarget.Token(intent.getStringExtra(EXTRA_TOKEN).orEmpty())
        if (intent.getBooleanExtra(Routes.ARG_CONFLICT, false)) {
            return intent.getStringExtra(EXTRA_EVENT_ID)?.takeIf(String::isNotBlank)?.let(DetailTarget::Resource)
                ?: DetailTarget.Expired
        }
        return intent.legacyOccurrenceRef()?.let(DetailTarget::Legacy) ?: DetailTarget.Expired
    }
}

internal fun Intent.legacyOccurrenceRef(): LegacyOccurrenceRef? {
    val eventId = getStringExtra(WidgetEventDetailActivity.EXTRA_EVENT_ID)?.takeIf(String::isNotBlank) ?: return null
    val fields = listOf(
        WidgetEventDetailActivity.EXTRA_OCCURRENCE_START, WidgetEventDetailActivity.EXTRA_ALL_DAY_DATE,
        WidgetEventDetailActivity.EXTRA_TARGET_START, WidgetEventDetailActivity.EXTRA_TARGET_DATE,
    )
    @Suppress("DEPRECATION")
    val values = fields.map { key -> if (hasExtra(key)) extras?.get(key) as? Long ?: return null else null }
    return LegacyOccurrenceRef(eventId, values[0], values[1], values[2], values[3])
}
