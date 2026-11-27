package cn.vectory.calwidget.ui.common

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.PowerManager
import android.annotation.SuppressLint
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Error
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.Card
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.core.net.toUri

/** 提醒与后台权限状态（纯查询，可单测）。 */
data class PermissionStatus(
    val notifications: Boolean,
    val exactAlarms: Boolean,
    val batteryWhitelist: Boolean,
    val miui: Boolean,
) {
    val allCritical: Boolean get() = notifications && exactAlarms

    companion object {
        fun check(context: Context): PermissionStatus {
            val pm = context.packageManager
            val notifications = ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
            val am = context.getSystemService(Context.ALARM_SERVICE) as android.app.AlarmManager
            val exact = am.canScheduleExactAlarms()
            val pwr = context.getSystemService(Context.POWER_SERVICE) as PowerManager
            val whitelist = pwr.isIgnoringBatteryOptimizations(context.packageName)
            val miui = runCatching { pm.hasSystemFeature("miui.optimization") || Build.MANUFACTURER.equals("xiaomi", true) }.getOrDefault(false)
            return PermissionStatus(notifications, exact, whitelist, miui)
        }
    }
}

object PermissionIntents {
    fun exactAlarmSettings(context: Context): Intent =
        Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, "package:${context.packageName}".toUri())

    /** 仅用于「提醒与后台权限自检卡」引导用户手动放行（REQUIREMENTS §6），不自动申请、不用于 Play 分发。 */
    @SuppressLint("BatteryLife")
    fun ignoreBatteryOptimizations(context: Context): Intent =
        Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, "package:${context.packageName}".toUri())

    fun miuiAutostart(context: Context): Intent? {
        val c = ComponentName("com.miui.securitycenter", "com.miui.permcenter.autostart.AutoStartManagementActivity")
        val ok = runCatching { context.packageManager.getActivityInfo(c, 0); true }.getOrDefault(false)
        return if (ok) Intent().setComponent(c).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) else null
    }

    fun appDetails(context: Context): Intent =
        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, "package:${context.packageName}".toUri())
}

/** 「提醒与后台权限自检卡」：POST_NOTIFICATIONS / 精确闹钟 / 电池白名单 / HyperOS 自启动。 */
@Composable
fun HyperOsPermissionCard(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    var tick by remember { mutableIntStateOf(0) }
    val status = remember(tick) { PermissionStatus.check(context) }
    val notifLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { tick++ }
    LifecycleResumeEffectCompat { tick++ }
    Card(modifier = modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("提醒与后台权限自检", style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                TextButton(onClick = { tick++ }) { Icon(Icons.Default.Refresh, contentDescription = null, modifier = Modifier.size(18.dp)); Text(" 重新检测") }
            }
            StatusRow("通知权限", status.notifications, "接收日程提醒") {
                notifLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
            StatusRow("精确闹钟", status.exactAlarms, "准时触发提醒（HyperOS 需允许「闹钟」权限）") {
                open(context, PermissionIntents.exactAlarmSettings(context))
            }
            StatusRow("电池无限制", status.batteryWhitelist, "避免后台同步与提醒被杀") {
                open(context, PermissionIntents.ignoreBatteryOptimizations(context))
            }
            if (status.miui) {
                StatusRow("自启动", status.batteryWhitelist, "开机后恢复提醒链") {
                    open(context, PermissionIntents.miuiAutostart(context) ?: PermissionIntents.appDetails(context))
                }
            }
        }
    }
}

@Composable
private fun StatusRow(label: String, ok: Boolean, hint: String, onRequest: () -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
        Icon(
            if (ok) Icons.Default.CheckCircle else Icons.Default.Error,
            contentDescription = null,
            tint = if (ok) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,
            modifier = Modifier.size(20.dp),
        )
        Column(Modifier.weight(1f).padding(start = 12.dp)) {
            Text(label, style = MaterialTheme.typography.bodyLarge)
            Text(hint, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (!ok) TextButton(onClick = onRequest) { Text("去设置") }
    }
}

private fun open(context: Context, intent: Intent) {
    runCatching { context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
}

@Composable
private fun LifecycleResumeEffectCompat(onResume: () -> Unit) {
    val callback = remember {
        object : androidx.lifecycle.LifecycleEventObserver {
            override fun onStateChanged(source: androidx.lifecycle.LifecycleOwner, event: androidx.lifecycle.Lifecycle.Event) {
                if (event == androidx.lifecycle.Lifecycle.Event.ON_RESUME) onResume()
            }
        }
    }
    val owner = androidx.lifecycle.compose.LocalLifecycleOwner.current
    androidx.compose.runtime.DisposableEffect(owner, callback) {
        owner.lifecycle.addObserver(callback)
        onDispose { owner.lifecycle.removeObserver(callback) }
    }
}
