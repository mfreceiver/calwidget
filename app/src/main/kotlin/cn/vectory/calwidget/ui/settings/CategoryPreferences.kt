package cn.vectory.calwidget.ui.settings

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Sync
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp

@Composable
internal fun CategoryManagement(
    icon: ImageVector,
    title: String,
    details: String,
    syncEnabled: Boolean,
    onManage: () -> Unit,
    onSync: () -> Unit,
) {
    SettingsCardGroup {
        SettingsNavRow(icon, title, onManage, supporting = details)
        SettingsDivider(Modifier.padding(start = 68.dp))
        SettingsNavRow(Icons.Filled.Sync, "同步设置", onSync,
            supporting = if (syncEnabled) "已开启" else "已关闭")
    }
}

/** 直接展示当前值，点开后单选即保存。null 也是合法选项（自动选择、不提醒）。 */
@Composable
internal fun <T> PreferenceChoice(
    title: String,
    choices: List<Choice<T>>,
    selected: T,
    onSelect: (T) -> Unit,
    enabled: Boolean = true,
    unavailable: String = "请重新选择",
) {
    var open by rememberSaveable { mutableStateOf(false) }
    val interactive = enabled && choices.isNotEmpty()
    SettingsListItem(
        headline = title,
        supporting = choices.firstOrNull { it.value == selected }?.label ?: unavailable,
        trailing = {
            if (interactive) Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant)
        },
        enabled = interactive,
        onClick = { open = true },
    )
    if (open && interactive) {
        AlertDialog(
            onDismissRequest = { open = false },
            title = { Text(title) },
            text = {
                Column(Modifier.heightIn(max = 400.dp).verticalScroll(rememberScrollState()).selectableGroup()) {
                    choices.forEach { option ->
                        RadioRow(option.label, option.value == selected, {
                            open = false
                            if (option.value != selected) onSelect(option.value)
                        })
                    }
                }
            },
            confirmButton = { TextButton(onClick = { open = false }) { Text("取消") } },
        )
    }
}

@Composable
internal fun ListAppearance(
    prefix: String,
    id: String,
    name: String,
    visible: Boolean,
    localReadonly: Boolean,
    remoteReadonly: Boolean,
    customColor: Boolean,
    enabled: Boolean = true,
    onVisible: (Boolean) -> Unit,
    onReadonly: (Boolean) -> Unit,
    onColor: () -> Unit,
) {
    SwitchRow("显示", visible, onVisible, enabled = enabled,
        modifier = Modifier.testTag("$prefix-visible-$id").semantics { contentDescription = "显示 $name" })
    SwitchRow(if (remoteReadonly) "服务器只读" else "本地只读", remoteReadonly || localReadonly, onReadonly,
        enabled = enabled && !remoteReadonly,
        modifier = Modifier.testTag("$prefix-readonly-$id").semantics { contentDescription = "只读保护 $name" })
    SettingsButtonRow {
        OutlinedButton(onClick = onColor, enabled = enabled,
            modifier = Modifier.testTag("$prefix-color-$id").semantics {
                contentDescription = "选择颜色 $name"
                selected = customColor
            }) { Text("选择颜色") }
    }
}
