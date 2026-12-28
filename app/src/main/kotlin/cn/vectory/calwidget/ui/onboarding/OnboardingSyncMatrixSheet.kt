package cn.vectory.calwidget.ui.onboarding

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.SheetValue
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import cn.vectory.calwidget.core.model.AppSettings

/** 首次引导同步矩阵的完成标记（SharedPreferences）。 */
object OnboardingPrefs {
    const val PREFS_NAME = "calwidget_onboarding"
    const val KEY_SYNC_MATRIX_DONE = "onboarding_sync_matrix_done"

    fun isSyncMatrixDone(context: Context): Boolean =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_SYNC_MATRIX_DONE, false)

    fun markSyncMatrixDone(context: Context) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit { putBoolean(KEY_SYNC_MATRIX_DONE, true) }
    }
}

/** 通讯录运行时权限检查：读写均需授予。 */
internal fun hasContactsPermissions(context: Context): Boolean =
    ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CONTACTS) == PackageManager.PERMISSION_GRANTED &&
        ContextCompat.checkSelfPermission(context, Manifest.permission.WRITE_CONTACTS) == PackageManager.PERMISSION_GRANTED

/**
 * 首次使用「同步类别与系统接管」矩阵底部抽屉（docs/REQUIREMENTS.md §9.2）。
 * - 日历（VEVENT）：服务器同步默认开；系统接管固定不接入（私有 SQLite，不申请日历权限）。
 * - 通讯录（vCard）：双层开关，关闭服务器同步自动联动关闭并禁用系统同步；开启系统同步时按需申请联系人权限。
 * - 任务（VTODO）：服务器同步可选；系统接管固定置灰并附原因。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun OnboardingSyncMatrixSheet(
    settings: AppSettings,
    onUpdateSettings: ((AppSettings) -> AppSettings) -> Unit,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    val context = LocalContext.current
    val sheetState = rememberBottomSheetState(
        initialValue = SheetValue.Hidden,
        enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded),
    )
    var permissionHint by remember { mutableStateOf<String?>(null) }

    val contactsPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions(),
    ) { grants ->
        val granted = grants[Manifest.permission.READ_CONTACTS] == true &&
            grants[Manifest.permission.WRITE_CONTACTS] == true
        if (granted) {
            permissionHint = null
            onUpdateSettings { current ->
                current.copy(
                    contactsSystemSyncEnabled = current.contactsServerSyncEnabled,
                )
            }
        } else {
            permissionHint = "未授予通讯录读写权限，已保持「同步到系统」关闭。"
            onUpdateSettings { it.copy(contactsSystemSyncEnabled = false) }
        }
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp)
                .padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                text = "同步类别与系统接管",
                style = MaterialTheme.typography.headlineSmall,
            )
            Text(
                text = "选择本机需要同步的数据类别。可随时在「设置 → 同步」中调整。",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            // 1. 日历（VEVENT）
            MatrixCategoryCard(title = "日历（VEVENT）") {
                MatrixSwitchRow(
                    title = "本应用 ↔ 服务器",
                    subtitle = "双向同步日历日程",
                    checked = settings.calendarServerSyncEnabled,
                    onCheckedChange = { enabled ->
                        onUpdateSettings { it.copy(calendarServerSyncEnabled = enabled) }
                    },
                )
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f))
                MatrixFixedRow(
                    title = "同步到系统日历",
                    reason = "不接入（私有 SQLite，不申请日历权限）",
                )
            }

            // 2. 通讯录（vCard）
            MatrixCategoryCard(title = "通讯录（vCard）") {
                MatrixSwitchRow(
                    title = "本应用 ↔ 服务器",
                    subtitle = if (settings.contactsServerSyncEnabled && !settings.effectiveContactsSystemSyncEnabled) {
                        "已开启：应用内提供通讯录列表与基础编辑"
                    } else {
                        "双向同步 CardDAV 通讯录"
                    },
                    checked = settings.contactsServerSyncEnabled,
                    onCheckedChange = { enabled ->
                        permissionHint = null
                        onUpdateSettings {
                            it.copy(
                                contactsServerSyncEnabled = enabled,
                                contactsSystemSyncEnabled = if (enabled) it.contactsSystemSyncEnabled else false,
                            )
                        }
                    },
                )
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f))
                MatrixSwitchRow(
                    title = "同步到系统 ContactsContract",
                    subtitle = when {
                        !settings.contactsServerSyncEnabled -> "请先开启上方「本应用 ↔ 服务器」"
                        settings.effectiveContactsSystemSyncEnabled -> "系统优先：增删改查交由系统联系人 / 电话应用"
                        else -> "开启后将按需请求通讯录读写权限"
                    },
                    checked = settings.effectiveContactsSystemSyncEnabled,
                    enabled = settings.contactsServerSyncEnabled,
                    onCheckedChange = { enabled ->
                        if (!enabled) {
                            permissionHint = null
                            onUpdateSettings { it.copy(contactsSystemSyncEnabled = false) }
                        } else if (hasContactsPermissions(context)) {
                            permissionHint = null
                            onUpdateSettings { it.copy(contactsSystemSyncEnabled = true) }
                        } else {
                            contactsPermissionLauncher.launch(
                                arrayOf(
                                    Manifest.permission.READ_CONTACTS,
                                    Manifest.permission.WRITE_CONTACTS,
                                ),
                            )
                        }
                    },
                )
                if (permissionHint != null) {
                    Text(
                        text = permissionHint.orEmpty(),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.padding(top = 4.dp),
                    )
                }
            }

            // 3. 任务（VTODO）
            MatrixCategoryCard(title = "任务（VTODO）") {
                MatrixSwitchRow(
                    title = "本应用 ↔ 服务器",
                    subtitle = "同步待办清单与提醒（独立集合优先，兼容混合集合）",
                    checked = settings.todosServerSyncEnabled,
                    onCheckedChange = { enabled ->
                        onUpdateSettings { it.copy(todosServerSyncEnabled = enabled) }
                    },
                )
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f))
                MatrixFixedRow(
                    title = "同步到系统任务",
                    reason = "Android 无公开标准任务提供方",
                    showDisabledSwitch = true,
                )
            }

            Spacer(Modifier.height(4.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TextButton(onClick = onDismiss) {
                    Text("稍后设置")
                }
                Spacer(Modifier.width(8.dp))
                Button(onClick = onConfirm) {
                    Text("完成配置")
                }
            }
        }
    }
}

@Composable
private fun MatrixCategoryCard(
    title: String,
    content: @Composable () -> Unit,
) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.primary,
            )
            content()
        }
    }
}

@Composable
private fun MatrixSwitchRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    enabled: Boolean = true,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .toggleable(
                value = checked,
                enabled = enabled,
                role = Role.Switch,
                onValueChange = onCheckedChange,
            )
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyLarge,
                color = if (enabled) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f),
            )
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = if (enabled) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f),
            )
        }
        Spacer(Modifier.width(12.dp))
        Switch(checked = checked, onCheckedChange = null, enabled = enabled)
    }
}

@Composable
private fun MatrixFixedRow(
    title: String,
    reason: String,
    showDisabledSwitch: Boolean = false,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.55f),
            )
            Text(
                text = reason,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (showDisabledSwitch) {
            Spacer(Modifier.width(12.dp))
            Switch(checked = false, onCheckedChange = null, enabled = false)
        }
    }
}
