package cn.vectory.calwidget.ui.settings

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import cn.vectory.calwidget.core.caldav.DiscoveryOutcome
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * 账户页（docs/REQUIREMENTS.md §2）：服务器地址 / 用户名 / 密码，测试连接并发现日历，保存；
 * 已保存时额外提供「重新发现日历」与「清除账户」。
 */
@Composable
fun AccountSettingsScreen(
    onBack: () -> Unit,
    onSaved: () -> Unit,
    modifier: Modifier = Modifier,
    viewModel: AccountSettingsViewModel = hiltViewModel(),
) {
    val state by viewModel.ui.collectAsStateWithLifecycle()
    val snackbarHostState = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    var passwordVisible by rememberSaveable { mutableStateOf(false) }
    var confirmClear by rememberSaveable { mutableStateOf(false) }

    LaunchedEffect(state.password.isEmpty()) {
        if (state.password.isEmpty()) passwordVisible = false
    }
    LaunchedEffect(state.message) {
        val message = state.message ?: return@LaunchedEffect
        snackbarHostState.showSnackbar(message)
        viewModel.messageShown()
    }
    LaunchedEffect(state.saved) {
        if (!state.saved) return@LaunchedEffect
        scope.launch { snackbarHostState.showSnackbar("已保存") }
        delay(800)
        onSaved()
    }

    SettingsScaffold(title = "账户", onBack = onBack, modifier = modifier, snackbarHostState = snackbarHostState) {
        SettingsCardGroup(contentPadding = PaddingValues(vertical = 12.dp)) {
            SettingsHint(
                if (state.hasSavedAccount) "账户已保存。修改后请重新测试连接再保存。" else "填写 CalDAV 服务器信息，先测试连接再保存。",
            )
            OutlinedTextField(
                value = state.serverUrl,
                onValueChange = viewModel::updateServerUrl,
                label = { Text("服务器地址") },
                placeholder = { Text("https://dav.example.com/") },
                singleLine = true,
                enabled = state.loaded,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Next),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 4.dp),
            )
            OutlinedTextField(
                value = state.username,
                onValueChange = viewModel::updateUsername,
                label = { Text("用户名") },
                singleLine = true,
                enabled = state.loaded,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Text, imeAction = ImeAction.Next),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 4.dp),
            )
            OutlinedTextField(
                value = state.password,
                onValueChange = viewModel::updatePassword,
                label = { Text("密码") },
                placeholder = if (state.hasSavedAccount) { { Text("留空则不修改") } } else null,
                supportingText = if (state.hasSavedAccount) { { Text("如需修改请填写，留空则不修改") } } else null,
                singleLine = true,
                enabled = state.loaded,
                visualTransformation = if (passwordVisible) VisualTransformation.None else PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Done),
                trailingIcon = if (state.password.isNotEmpty()) {
                    {
                        IconButton(onClick = { passwordVisible = !passwordVisible }) {
                            Icon(
                                imageVector = if (passwordVisible) Icons.Filled.VisibilityOff else Icons.Filled.Visibility,
                                contentDescription = if (passwordVisible) "隐藏密码" else "显示密码",
                            )
                        }
                    }
                } else null,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 4.dp),
            )

            SettingsButtonRow {
                OutlinedButton(
                    onClick = viewModel::testConnection,
                    enabled = state.canTest,
                ) { Text("测试连接并发现日历") }
                Button(onClick = viewModel::save, enabled = state.canSave) { Text("保存") }
            }
            if (state.isTesting) {
                SettingsProgress(visible = true)
                SettingsHint("正在连接服务器并发现日历…")
            }
            if (!state.canSave && state.form.isCompleteAllowingSavedPassword(state.hasSavedAccount) && state.outcome !is DiscoveryOutcome.Failure && !state.isTesting) {
                SettingsHint("请先测试连接")
            }
        }
        DiscoveryResultPanel(state = state)

        if (state.hasSavedAccount) {
            SettingsCardGroup(contentPadding = PaddingValues(bottom = 12.dp)) {
                SettingsSectionHeader("已保存的账户")
                SettingsButtonRow {
                    OutlinedButton(onClick = viewModel::rediscover, enabled = !state.isTesting && !state.isSaving) { Text("重新发现日历") }
                    TextButton(
                        onClick = { confirmClear = true },
                        enabled = !state.isTesting && !state.isSaving,
                        colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
                    ) { Text("清除账户") }
                }
                SettingsHint("重新发现只会补充服务器上新增的日历，不改动已有日历的显示、只读与颜色设置。")
            }
        }
    }

    if (confirmClear) {
        AlertDialog(
            onDismissRequest = { confirmClear = false },
            title = { Text("清除账户") },
            text = { Text("将删除已保存的凭据与账户，并级联删除本地日历、事件、待办与待上传队列；同步到系统通讯录的本应用账户及其本地副本也会一并移除，不影响服务器上的数据。此操作不可撤销。") },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirmClear = false
                        viewModel.clearAccount()
                    },
                    colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
                ) { Text("清除") }
            },
            dismissButton = { TextButton(onClick = { confirmClear = false }) { Text("取消") } },
        )
    }
}

/** 发现结果面板：失败 → 诊断文案；已连接但服务器上还没有日历或清单 → 明确提示（不是错误，可保存）；成功 → 日历列表（色点、名称、只读标签）与 principal / 日历集合地址。 */
@Composable
private fun DiscoveryResultPanel(state: AccountUiState) {
    when (val outcome = state.outcome) {
        null -> Unit
        is DiscoveryOutcome.Failure -> SettingsCardGroup(
            containerColor = MaterialTheme.colorScheme.errorContainer,
            contentPadding = PaddingValues(16.dp),
        ) {
            Text(
                text = DiscoveryMessages.describe(outcome),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onErrorContainer,
            )
        }
        is DiscoveryOutcome.Connected -> SettingsCardGroup(contentPadding = PaddingValues(16.dp)) {
            SettingsSectionHeader(DiscoveryMessages.CONNECTED_NO_LISTS)
            val detail = listOfNotNull(
                outcome.result.principalUrl?.let { "用户地址：$it" },
                outcome.result.homeSetUrl?.let { "日历集合：$it" },
            ).joinToString("\n")
            if (detail.isNotEmpty()) SettingsHint(detail)
            SettingsHint("鉴权与路径都已验证，账户可以保存；服务器上出现日历或清单后在「日历管理」里重新发现即可导入")
        }
        is DiscoveryOutcome.Success -> SettingsCardGroup(contentPadding = PaddingValues(bottom = 4.dp)) {
            val calendars = outcome.result.calendars
            val title = if (state.addedCount != null) "已发现 ${calendars.size} 个日历，新增 ${state.addedCount} 个" else "连接成功，发现 ${calendars.size} 个日历"
            SettingsSectionHeader(title)
            val detail = listOfNotNull(
                outcome.result.principalUrl?.let { "用户地址：$it" },
                outcome.result.homeSetUrl?.let { "日历集合：$it" },
            ).joinToString("\n")
            if (detail.isNotEmpty()) SettingsHint(detail)
            calendars.forEachIndexed { index, calendar ->
                if (index > 0) SettingsDivider()
                SettingsListItem(
                    headline = CalendarImport.displayNameOf(calendar),
                    supporting = calendar.href,
                    leading = { ColorDot(calendarColor(calendar.color)) },
                    trailing = if (calendar.remoteWritable) null else { { TagBadge("只读") } },
                )
            }
        }
    }
}
