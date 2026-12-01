package cn.vectory.calwidget.reminder

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import kotlinx.coroutines.launch
import cn.vectory.calwidget.di.AppGraph
import cn.vectory.calwidget.widget.WidgetUpdater

/**
 * 开机 / 时间或时区变化 / 应用更新 → 重算提醒链并重绘挂件。
 * 整条链路在 `goAsync()` 内完成后再放行：否则进程可能在提交前被回收，挂件外框停在旧状态。
 */
class BootAndTimeReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_LOCKED_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED,
            Intent.ACTION_TIME_CHANGED, Intent.ACTION_TIMEZONE_CHANGED,
            -> {
                if (intent.action == Intent.ACTION_TIME_CHANGED || intent.action == Intent.ACTION_TIMEZONE_CHANGED) {
                    AppGraph.onClockChanged()
                }
                val pending = goAsync()
                WidgetUpdater.scope.launch {
                    try {
                        runCatching { ReminderScheduler.rescheduleNow(context) }
                            .onFailure { Log.w("CalWidget", "开机 / 时间变化后重排提醒失败", it) }
                        runCatching { WidgetUpdater.refreshAll(context) }
                            .onFailure { Log.w("CalWidget", "开机 / 时间变化后刷新挂件失败", it) }
                    } finally {
                        pending.finish()
                    }
                }
            }
        }
    }
}
