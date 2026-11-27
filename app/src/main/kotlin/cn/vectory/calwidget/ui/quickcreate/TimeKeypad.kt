package cn.vectory.calwidget.ui.quickcreate

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Backspace
import androidx.compose.material.icons.outlined.KeyboardArrowDown
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import cn.vectory.calwidget.core.domain.QuickTimeInputParser

/**
 * 内置数字键盘：`1 2 3 / 4 5 6 / 7 8 9 / 清空 0 ⌫`，顶部显示缓冲区，底部「收起 / 确定」。
 * 调用方负责隐藏 IME 并传入当前 [QuickTimeInputParser]。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TimeKeypadSheet(
    parser: QuickTimeInputParser,
    onChange: (QuickTimeInputParser) -> Unit,
    onConfirm: (java.time.LocalTime) -> Unit,
    onError: (String) -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    ModalBottomSheet(onDismissRequest = onDismiss, modifier = modifier) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp).verticalScroll(rememberScrollState())) {
            Text(
                parser.displayText,
                style = MaterialTheme.typography.headlineMedium,
                fontFamily = FontFamily.Monospace,
                textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp),
            )
            Text("输入 4 位时间，如 0930", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.fillMaxWidth(), textAlign = TextAlign.Center)
            val rows = listOf(listOf("1", "2", "3"), listOf("4", "5", "6"), listOf("7", "8", "9"), listOf("清空", "0", "⌫"))
            rows.forEach { row ->
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    row.forEach { key ->
                        Box(Modifier.weight(1f).heightIn(min = 56.dp), contentAlignment = Alignment.Center) {
                            when (key) {
                                "清空" -> TextButton(onClick = { onChange(parser.onClear()) }, modifier = Modifier.fillMaxWidth()) { Text("清空") }
                                "⌫" -> TextButton(onClick = { onChange(parser.onBackspace()) }, modifier = Modifier.fillMaxWidth()) {
                                    Icon(Icons.AutoMirrored.Outlined.Backspace, contentDescription = "退格")
                                }
                                else -> Surface(
                                    onClick = { onChange(parser.onDigitKey(key[0])) },
                                    shape = MaterialTheme.shapes.medium,
                                    tonalElevation = 2.dp,
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Box(Modifier.fillMaxWidth().padding(vertical = 14.dp), contentAlignment = Alignment.Center) {
                                        Text(key, style = MaterialTheme.typography.titleLarge)
                                    }
                                }
                            }
                        }
                    }
                }
            }
            Row(Modifier.fillMaxWidth().padding(top = 8.dp, bottom = 24.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(onClick = onDismiss, modifier = Modifier.weight(1f)) { Icon(Icons.Outlined.KeyboardArrowDown, contentDescription = null); Text("收起") }
                androidx.compose.material3.Button(
                    onClick = {
                        when (val c = parser.confirm()) {
                            is QuickTimeInputParser.Confirm.Ok -> onConfirm(c.time)
                            is QuickTimeInputParser.Confirm.Incomplete -> onError(c.message)
                        }
                    },
                    modifier = Modifier.weight(1f).height(48.dp),
                ) { Text("确定") }
            }
        }
    }
}
