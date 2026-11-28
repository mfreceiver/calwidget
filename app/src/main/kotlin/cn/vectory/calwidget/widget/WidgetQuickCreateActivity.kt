package cn.vectory.calwidget.widget

import android.content.Intent
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import cn.vectory.calwidget.core.model.AppSettings
import cn.vectory.calwidget.core.model.ThemeMode
import cn.vectory.calwidget.data.settings.SettingsRepository
import cn.vectory.calwidget.ui.editor.DraftHandoff
import cn.vectory.calwidget.ui.navigation.DeepLink
import cn.vectory.calwidget.ui.navigation.Routes
import cn.vectory.calwidget.ui.quickcreate.QuickCreateHost
import cn.vectory.calwidget.ui.quickcreate.QuickCreateRequest
import cn.vectory.calwidget.ui.quickcreate.QuickCreateSheet
import cn.vectory.calwidget.ui.theme.CalWidgetTheme
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject

@AndroidEntryPoint
class WidgetQuickCreateActivity : AppCompatActivity() {
    @Inject lateinit var settingsRepository: SettingsRepository
    private val quickCreate: QuickCreateHost by viewModels()

    companion object {
        const val EXTRA_DATE = "date"
        const val EXTRA_TIME = "time"
        const val EXTRA_CALENDAR_ID = "calendarId"
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        window.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
        if (savedInstanceState == null) open(intent)
        setContent {
            val settings by settingsRepository.settings.collectAsStateWithLifecycle(initialValue = AppSettings.DEFAULT)
            val request by quickCreate.request.collectAsStateWithLifecycle()
            val darkTheme = when (settings.themeMode) {
                ThemeMode.SYSTEM -> isSystemInDarkTheme()
                ThemeMode.LIGHT -> false
                ThemeMode.DARK -> true
            }
            CalWidgetTheme(darkTheme = darkTheme, dynamicColor = settings.dynamicColor) {
                request?.let { session ->
                    key(session.sessionId) {
                        QuickCreateSheet(
                            vm = quickCreate.editor(session),
                            onOpenFullEditor = { pending ->
                                if (quickCreate.close(session.sessionId)) {
                                    startActivity(
                                        DeepLink.intent(this, Routes.editor(Routes.NEW_EVENT_ID))
                                            .putExtra(DraftHandoff.EXTRA_HANDOFF, pending.toBundle()),
                                    )
                                    finish()
                                }
                            },
                            onSaved = { if (quickCreate.close(session.sessionId, saved = true)) finish() },
                            onCancelled = { if (quickCreate.close(session.sessionId)) finish() },
                        )
                    }
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        open(intent)
    }

    private fun open(intent: Intent) {
        quickCreate.open(QuickCreateRequest(
            intent.getStringExtra(EXTRA_DATE), intent.getStringExtra(EXTRA_TIME), intent.getStringExtra(EXTRA_CALENDAR_ID),
        ))
    }
}
