package cn.vectory.calwidget.reminder

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import cn.vectory.calwidget.widget.WidgetRerenderScheduler
import cn.vectory.calwidget.widget.WidgetUpdater

/** 开机 / 时间或时区变化 / 精确闹钟权限变化 / 应用更新 → 重算提醒链并重绘挂件。 */
class BootAndTimeReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_LOCKED_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED,
            Intent.ACTION_TIME_CHANGED, Intent.ACTION_TIMEZONE_CHANGED,
            "android.app.action.SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED",
            -> {
                ReminderScheduler.rescheduleAll(context)
                WidgetUpdater.update(context)
                WidgetRerenderScheduler.scheduleFromEvents(context)
            }
        }
    }
}
