package cn.vectory.calwidget.widget

import android.os.Bundle
import androidx.activity.compose.setContent
import androidx.appcompat.app.AppCompatActivity
import cn.vectory.calwidget.di.AppGraph
import cn.vectory.calwidget.ui.detail.EventDetailSheet
import cn.vectory.calwidget.ui.navigation.DeepLink
import cn.vectory.calwidget.ui.navigation.Routes
import cn.vectory.calwidget.ui.theme.CalWidgetTheme
import dagger.hilt.android.AndroidEntryPoint

/**
 * 挂件点行 / 通知点击 → 悬浮查看卡片（只读查看模式；可编辑时「编辑」跳转主应用完整编辑器；「进入主应用」跳转主应用查看模式）。
 * 透明 Dialog 风格 Activity，操作完成后 finish()，不拉起主界面全屏页（对齐 miwidget DetailActivity）。
 */
@AndroidEntryPoint
class WidgetEventDetailActivity : AppCompatActivity() {
    companion object {
        const val EXTRA_EVENT_ID = "eventId"
        const val EXTRA_OCCURRENCE_START = "occurrenceStart"
        const val EXTRA_FROM_NOTIFICATION = "fromNotification"
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val eventId = intent.getStringExtra(EXTRA_EVENT_ID)
        val occurrenceStart = intent.getLongExtra(EXTRA_OCCURRENCE_START, -1L).takeIf { it >= 0 }
        if (eventId == null) {
            finish()
            return
        }
        // 事件已被删除/不存在 → 直接进主界面（避免空白卡片）。
        val exists = runCatching { AppGraph.events.get(eventId) != null }.getOrDefault(false)
        if (!exists) {
            startActivity(DeepLink.intent(this, Routes.CALENDAR))
            finish()
            return
        }
        setContent {
            CalWidgetTheme {
                EventDetailSheet(
                    eventId = eventId,
                    occurrenceStart = occurrenceStart,
                    onEdit = { id ->
                        startActivity(DeepLink.intent(this, Routes.editor(id)))
                        finish()
                    },
                    onDismiss = { finish() },
                    fromWidget = true,
                    onOpenApp = {
                        startActivity(DeepLink.intent(this, Routes.detail(eventId, conflict = false, occurrenceStart = occurrenceStart)))
                        finish()
                    },
                )
            }
        }
    }
}
