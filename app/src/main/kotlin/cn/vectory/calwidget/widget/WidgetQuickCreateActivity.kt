package cn.vectory.calwidget.widget

import android.os.Bundle
import androidx.activity.compose.setContent
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.unit.dp
import cn.vectory.calwidget.ui.editor.DraftHandoff
import cn.vectory.calwidget.ui.navigation.DeepLink
import cn.vectory.calwidget.ui.navigation.Routes
import cn.vectory.calwidget.ui.quickcreate.QuickCreateScreen
import cn.vectory.calwidget.ui.theme.CalWidgetTheme
import dagger.hilt.android.AndroidEntryPoint

/**
 * 挂件「+」/空白 → 快捷创建悬浮卡片（透明 Activity + 底部卡片），自动聚焦标题拉起 IME。
 * 保存/取消后 finish()；「完整模式」携带草稿跳转主应用完整编辑器。
 * 路由参数通过 Intent extras 传入（Hilt ViewModel 的 SavedStateHandle 从 Activity intent extras 读取默认值）。
 */
@AndroidEntryPoint
class WidgetQuickCreateActivity : AppCompatActivity() {
    companion object {
        const val EXTRA_DATE = "date"
        const val EXTRA_TIME = "time"
        const val EXTRA_CALENDAR_ID = "calendarId"
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val date = intent.getStringExtra(EXTRA_DATE)
        val time = intent.getStringExtra(EXTRA_TIME)
        val calendarId = intent.getStringExtra(EXTRA_CALENDAR_ID)
        setContent {
            CalWidgetTheme {
                Box(Modifier.fillMaxSize().imePadding(), contentAlignment = Alignment.BottomCenter) {
                    Surface(
                        modifier = Modifier.fillMaxWidth().navigationBarsPadding(),
                        shape = RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp),
                        color = MaterialTheme.colorScheme.surface,
                        tonalElevation = 2.dp,
                        shadowElevation = 8.dp,
                    ) {
                        QuickCreateScreen(
                            date = date,
                            time = time,
                            calendarId = calendarId,
                            onOpenFullEditor = { draft, calId ->
                                DraftHandoff.put(draft, draft.summary, calId, null, null)
                                startActivity(DeepLink.intent(this@WidgetQuickCreateActivity, Routes.editor(Routes.NEW_EVENT_ID)))
                                finish()
                            },
                            onSaved = { finish() },
                            onCancelled = { finish() },
                        )
                    }
                }
            }
        }
    }
}
