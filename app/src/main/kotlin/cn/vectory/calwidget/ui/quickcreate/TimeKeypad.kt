package cn.vectory.calwidget.ui.quickcreate

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Backspace
import androidx.compose.material.icons.outlined.Clear
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import cn.vectory.calwidget.core.domain.QuickTimeInputParser
import cn.vectory.calwidget.ui.theme.CalTypography
import cn.vectory.calwidget.ui.theme.CalWidgetColors
import java.time.LocalTime

private val keypadRows = listOf("123", "456", "789")

/**
 * 内嵌数字拨盘：1–9 三行，末行在 [showClear] 时是「清空 / 0 / 退格」，否则是两格宽的 0 与退格
 * （快捷创建不设「清空」键：在结束时间上退格就清空开始时间，由 [onBackspace] 单独通知）。
 * [onBackspace] 非空时退格键不再走 [onChange]——调用方需要区分「退格按在空缓冲上」与「非法数字被忽略」，两者都表现为解析器状态不变。
 */
@Composable
fun EmbeddedTimeKeypad(
    parser: QuickTimeInputParser,
    onChange: (QuickTimeInputParser) -> Unit,
    modifier: Modifier = Modifier,
    compact: Boolean = false,
    keyHeight: Dp = 48.dp,
    rowSpacing: Dp = 6.dp,
    showClear: Boolean = true,
    onBackspace: (() -> Unit)? = null,
) {
    val haptics = LocalHapticFeedback.current
    @Composable
    fun Key(key: Char, modifier: Modifier) {
        Surface(
            onClick = {
                haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                when {
                    key == '⌫' && onBackspace != null -> onBackspace()
                    key == 'C' -> onChange(parser.onClear())
                    key == '⌫' -> onChange(parser.onBackspace())
                    else -> onChange(parser.onDigitKey(key))
                }
            },
            shape = RoundedCornerShape(14.dp),
            color = if (key.isDigit()) CalWidgetColors.controlContainer else MaterialTheme.colorScheme.surfaceContainer,
            modifier = modifier.heightIn(min = keyHeight),
        ) {
            BoxWithConstraints(contentAlignment = Alignment.Center) {
                when (key) {
                    'C' -> {
                        val style = MaterialTheme.typography.labelLarge
                        val textWidth = with(LocalDensity.current) {
                            rememberTextMeasurer().measure("清空", style, maxLines = 1).size.width.toDp()
                        }
                        if (compact && textWidth > maxWidth - 4.dp) Icon(Icons.Outlined.Clear, contentDescription = "清空")
                        else Text("清空", style = style, softWrap = false, maxLines = 1)
                    }
                    '⌫' -> Icon(Icons.AutoMirrored.Outlined.Backspace, contentDescription = "退格")
                    else -> Text(key.toString(), style = CalTypography.keypadDigit)
                }
            }
        }
    }
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(rowSpacing)) {
        val spacing = if (compact) 6.dp else 8.dp
        keypadRows.forEach { row ->
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(spacing)) {
                row.forEach { key -> Key(key, Modifier.weight(1f)) }
            }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(spacing)) {
            if (showClear) {
                Key('C', Modifier.weight(1f))
                Key('0', Modifier.weight(1f))
            } else {
                Key('0', Modifier.weight(2f))
            }
            Key('⌫', Modifier.weight(1f))
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TimeKeypadSheet(
    parser: QuickTimeInputParser,
    onChange: (QuickTimeInputParser) -> Unit,
    onConfirm: (LocalTime) -> Unit,
    onError: (String) -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var error by remember(parser) { mutableStateOf<String?>(null) }
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        modifier = modifier,
        containerColor = CalWidgetColors.cardContainer,
    ) {
        Column(
            Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(parser.displayText, style = MaterialTheme.typography.displaySmall, fontFamily = FontFamily.Monospace)
            Text(
                error ?: QuickTimeInputParser.INCOMPLETE_MESSAGE,
                style = MaterialTheme.typography.bodySmall,
                color = if (error == null) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.error,
            )
            EmbeddedTimeKeypad(parser, onChange)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(onClick = onDismiss, modifier = Modifier.weight(1f)) { Text("取消") }
                Button(
                    onClick = {
                        when (val result = parser.confirm()) {
                            is QuickTimeInputParser.Confirm.Ok -> onConfirm(result.time)
                            is QuickTimeInputParser.Confirm.Incomplete -> {
                                error = result.message
                                onError(result.message)
                            }
                        }
                    },
                    modifier = Modifier.weight(1f),
                ) { Text("确定") }
            }
        }
    }
}
