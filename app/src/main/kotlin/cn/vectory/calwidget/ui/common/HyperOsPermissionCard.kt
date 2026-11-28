package cn.vectory.calwidget.ui.common

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.core.net.toUri
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import cn.vectory.calwidget.reminder.ReminderReceiver
import cn.vectory.calwidget.ui.theme.CalInsetDivider
import cn.vectory.calwidget.ui.theme.CalSectionCard

data class PermissionStatus(
    val notifications: Boolean,
    val batteryWhitelist: Boolean,
    val miui: Boolean,
) {
    internal val batteryOptimizationSummary: String
        get() = if (batteryWhitelist) "已放宽省电限制" else "默认尽力准时触发；若息屏延迟可放宽省电限制"

    companion object {
        fun check(context: Context): PermissionStatus {
            val notificationManager = NotificationManagerCompat.from(context)
            val reminderChannel = notificationManager.getNotificationChannel(ReminderReceiver.CHANNEL_ID)
            val notifications = notificationManager.areNotificationsEnabled() &&
                reminderChannel?.importance != NotificationManager.IMPORTANCE_NONE
            val whitelist = context.getSystemService(PowerManager::class.java)
                ?.isIgnoringBatteryOptimizations(context.packageName) == true
            val miui = context.packageManager.hasSystemFeature("miui.optimization") ||
                Build.MANUFACTURER.equals("xiaomi", ignoreCase = true)
            return PermissionStatus(notifications, whitelist, miui)
        }
    }
}

object PermissionIntents {
    fun notificationSettings(context: Context): Intent =
        Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)

    /** 用户可在提醒延迟时主动放宽系统省电限制。 */
    @SuppressLint("BatteryLife")
    fun ignoreBatteryOptimizations(context: Context): Intent =
        Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, "package:${context.packageName}".toUri())

    fun miuiAutostart(): Intent = Intent().setComponent(
        ComponentName("com.miui.securitycenter", "com.miui.permcenter.autostart.AutoStartManagementActivity"),
    )

    fun appDetails(context: Context): Intent =
        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, "package:${context.packageName}".toUri())
}

@Composable
fun HyperOsPermissionCard(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val activity = remember(context) {
        generateSequence(context) { (it as? ContextWrapper)?.baseContext }.filterIsInstance<Activity>().firstOrNull()
    }
    var status by remember(context) { mutableStateOf(PermissionStatus.check(context)) }
    var notificationRequested by rememberSaveable { mutableStateOf(false) }
    var expanded by rememberSaveable { mutableStateOf(false) }
    val notificationLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        notificationRequested = true
        status = PermissionStatus.check(context)
    }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        status = PermissionStatus.check(context)
    }

    Column(modifier = modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        if (!status.notifications) {
            CalSectionCard(containerColor = MaterialTheme.colorScheme.secondaryContainer) {
                PermissionRow(
                    title = "日程提醒需要通知权限",
                    description = "开启后可在通知栏接收日程提醒。",
                    descriptionColor = LocalContentColor.current.copy(alpha = 0.85f),
                    action = "开启通知",
                    onAction = {
                        val permission = Manifest.permission.POST_NOTIFICATIONS
                        val granted = ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED
                        val canRequest = !notificationRequested || activity?.shouldShowRequestPermissionRationale(permission) == true
                        if (!granted && canRequest) {
                            notificationLauncher.launch(permission)
                        } else {
                            openSettings(context, PermissionIntents.notificationSettings(context))
                        }
                    },
                )
            }
        }

        CalSectionCard {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .semantics { stateDescription = if (expanded) "已展开" else "已收起" }
                    .clickable(role = Role.Button) { expanded = !expanded }
                    .padding(16.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text("提醒延迟优化", style = MaterialTheme.typography.titleMedium)
                    Text(
                        status.batteryOptimizationSummary,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Icon(
                    if (expanded) Icons.Filled.ExpandLess else Icons.Filled.ExpandMore,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (expanded) {
                CalInsetDivider(Modifier.padding(horizontal = 16.dp))
                PermissionRow(
                    title = "电池策略",
                    description = if (status.batteryWhitelist) "已无限制 ✓" else "当前受系统省电管控",
                    action = if (status.batteryWhitelist) null else "去调整",
                    onAction = { openSettings(context, PermissionIntents.ignoreBatteryOptimizations(context)) },
                )
                if (status.miui) {
                    CalInsetDivider(Modifier.padding(horizontal = 16.dp))
                    PermissionRow(
                        title = "HyperOS 自启动设置",
                        description = "若进程被清理后收不到提醒，可手动开启自启动。",
                        action = "前往设置",
                        onAction = { openSettings(context, PermissionIntents.miuiAutostart()) },
                    )
                }
            }
        }
    }
}

@Composable
private fun PermissionRow(
    title: String,
    description: String,
    action: String?,
    descriptionColor: androidx.compose.ui.graphics.Color = MaterialTheme.colorScheme.onSurfaceVariant,
    onAction: () -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            Text(description, style = MaterialTheme.typography.bodyMedium, color = descriptionColor)
        }
        if (action != null) TextButton(onClick = onAction) { Text(action) }
    }
}

private fun openSettings(context: Context, intent: Intent) {
    runCatching { context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
        .onFailure {
            runCatching {
                context.startActivity(PermissionIntents.appDetails(context).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }
        }
}
