package cn.vectory.calwidget.ui.todos

import android.view.inputmethod.InputConnectionWrapper
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.platform.InterceptPlatformTextInput
import androidx.compose.ui.platform.PlatformTextInputInterceptor
import androidx.compose.ui.platform.PlatformTextInputMethodRequest
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.DragHandle
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.*
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.unit.dp
import cn.vectory.calwidget.core.domain.TodoChecklist

@Composable
internal fun TodoBodyEditor(value: String, onValueChange: (String) -> Unit, modifier: Modifier = Modifier) {
    var checklist by rememberSaveable { mutableStateOf(TodoChecklist.isPureChecklist(value)) }
    var lastWritten by rememberSaveable { mutableStateOf(value) }
    var pendingFocus by remember { mutableIntStateOf(-1) }
    val addFocus = remember { FocusRequester() }
    LaunchedEffect(value) {
        if (value != lastWritten) checklist = TodoChecklist.isPureChecklist(value)
        lastWritten = value
    }
    fun write(text: String) {
        lastWritten = text
        onValueChange(text)
    }
    Column(modifier) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("备注", modifier = Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
            TextButton(onClick = {
                if (checklist) {
                    // DESCRIPTION already contains the Markdown; switching views must not alter it.
                    checklist = false
                } else {
                    val converted = TodoChecklist.toChecklist(value)
                    if (converted.isEmpty()) {
                        pendingFocus = 0
                        write(TodoChecklist.add(""))
                    } else write(converted)
                    checklist = true
                }
            }) { Text(if (checklist) "转为文本" else "转为清单") }
        }
        if (!checklist) {
            OutlinedTextField(value = value, onValueChange = ::write, label = { Text("备注") }, minLines = 3, maxLines = 6, modifier = Modifier.fillMaxWidth())
        } else {
            val items = TodoChecklist.items(value)
            val latestValue by rememberUpdatedState(value)
            val latestWrite by rememberUpdatedState<(String) -> Unit>(::write)
            items.forEachIndexed { index, entry ->
                val requester = remember(index) { FocusRequester() }
                var rowHeight by remember(index) { mutableIntStateOf(1) }
                LaunchedEffect(pendingFocus, items.size) {
                    if (pendingFocus == index) {
                        requester.requestFocus()
                        pendingFocus = -1
                    }
                }
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.onSizeChanged { rowHeight = it.height.coerceAtLeast(1) }) {
                    val currentHeight by rememberUpdatedState(rowHeight)
                    Icon(Icons.Outlined.DragHandle, contentDescription = "长按拖动排序", modifier = Modifier.size(36.dp).pointerInput(Unit) {
                        var drag = 0f
                        var position = index
                        var working = ""
                        detectDragGesturesAfterLongPress(
                            onDragStart = { drag = 0f; position = index; working = latestValue },
                            onDragEnd = { drag = 0f },
                            onDragCancel = { drag = 0f },
                        ) { change, amount ->
                            change.consume()
                            drag += amount.y
                            while (kotlin.math.abs(drag) >= currentHeight && TodoChecklist.items(working).isNotEmpty()) {
                                val direction = if (drag > 0) 1 else -1
                                val target = (position + direction).coerceIn(0, TodoChecklist.items(working).lastIndex)
                                if (target == position) { drag = 0f; break }
                                working = TodoChecklist.move(working, position, target)
                                position = target
                                drag -= direction * currentHeight
                                latestWrite(working)
                            }
                        }
                    })
                    Checkbox(checked = entry.checked, onCheckedChange = { write(TodoChecklist.toggle(value, index)) })
                    fun removeRow() {
                        pendingFocus = if (items.size == 1) -2 else (index - 1).coerceAtLeast(0)
                        write(TodoChecklist.remove(value, index))
                    }
                    ChecklistInput(onBackspace = {
                        if (entry.text.isEmpty()) {
                            removeRow()
                            true
                        } else false
                    }) {
                        OutlinedTextField(
                            value = entry.text,
                            onValueChange = { edited ->
                                val newLines = edited.count { it == '\n' }
                                if (newLines > 0) pendingFocus = index + newLines
                                write(TodoChecklist.edit(value, index, edited))
                            },
                            modifier = Modifier.weight(1f).focusRequester(requester).onPreviewKeyEvent { event ->
                                if (event.type == KeyEventType.KeyDown && event.key == Key.Backspace && entry.text.isEmpty()) {
                                    removeRow()
                                    true
                                } else false
                            },
                            placeholder = { Text("清单项") },
                        )
                    }
                    IconButton(onClick = ::removeRow) {
                        Icon(Icons.Outlined.Delete, contentDescription = "删除清单项")
                    }
                }
            }
            LaunchedEffect(pendingFocus, items.size) {
                if (pendingFocus == -2 && items.isEmpty()) {
                    addFocus.requestFocus()
                    pendingFocus = -1
                }
            }
            TextButton(modifier = Modifier.focusRequester(addFocus), onClick = {
                pendingFocus = items.size
                write(TodoChecklist.add(value))
            }) { Text("添加清单项") }
        }
    }
}

// 部分软键盘只发送删除指令，空输入框不会产生 onValueChange。
@OptIn(ExperimentalComposeUiApi::class)
@Composable
private fun ChecklistInput(onBackspace: () -> Boolean, content: @Composable () -> Unit) {
    val handleBackspace by rememberUpdatedState(onBackspace)
    val interceptor = remember {
        PlatformTextInputInterceptor { request, next ->
            next.startInputMethod(PlatformTextInputMethodRequest { info ->
                object : InputConnectionWrapper(request.createInputConnection(info), false) {
                    override fun deleteSurroundingText(beforeLength: Int, afterLength: Int): Boolean =
                        (beforeLength == 1 && afterLength == 0 && handleBackspace()) ||
                            super.deleteSurroundingText(beforeLength, afterLength)

                    override fun deleteSurroundingTextInCodePoints(beforeLength: Int, afterLength: Int): Boolean =
                        (beforeLength == 1 && afterLength == 0 && handleBackspace()) ||
                            super.deleteSurroundingTextInCodePoints(beforeLength, afterLength)
                }
            })
        }
    }
    InterceptPlatformTextInput(interceptor, content)
}
