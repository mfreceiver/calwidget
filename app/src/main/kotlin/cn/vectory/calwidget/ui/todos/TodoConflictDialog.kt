package cn.vectory.calwidget.ui.todos

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import cn.vectory.calwidget.core.ical.VTodoEditor
import cn.vectory.calwidget.core.ical.VTodoIndex
import cn.vectory.calwidget.core.model.Calendar
import cn.vectory.calwidget.core.storage.TodoRecord
import cn.vectory.calwidget.core.sync.TodoActions.Resolution
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.ZoneId

@Composable
internal fun TodoConflictDialog(todo: TodoRecord, calendar: Calendar?, onDismiss: () -> Unit, onResolve: (Resolution) -> Unit, activeRecurrence: Boolean = false) {
    key(todo) {
        var choice by remember { mutableStateOf<Resolution?>(null) }
        val remote by produceState<VTodoIndex?>(null, todo) {
            value = withContext(Dispatchers.Default) {
                try {
                    todo.conflictRemoteIcs?.let { VTodoEditor().index(it, todo.uid) }
                        ?.takeIf { !it.isQuarantined && it.uid == todo.uid }
                } catch (_: IllegalArgumentException) {
                    null
                }
            }
        }
        fun version(title: String, status: String?, date: String?, ms: Long?, body: String?): String {
            val due = date ?: ms?.let { Instant.ofEpochMilli(it).atZone(ZoneId.systemDefault()).toLocalDateTime().toString() } ?: "无日期"
            val progress = when (status) {
                "COMPLETED" -> "已完成"
                "CANCELLED" -> "已取消"
                "IN-PROCESS" -> "进行中"
                else -> "未完成"
            }
            return "$title\n$due · $progress\n${body.orEmpty()}"
        }
        val deleted = todo.conflictRemoteDeleted
        val tombstone = todo.deletedAtMs != null
        val writable = !activeRecurrence && calendar?.canWriteTodo(newTask = false) == true && !todo.isQuarantined && (deleted || remote != null)
        val actions = mapOf(
            Resolution.LOCAL to if (tombstone) "继续删除服务器版本" else if (deleted) "重新上传本地版本" else "保留本地并覆盖服务器版本",
            Resolution.REMOTE to if (deleted) "接受删除并移除本地待办" else if (tombstone) "取消删除并采用服务器版本" else "采用服务器版本并放弃本地修改",
            Resolution.COPY to "采用服务器版本，并将本地另存一份",
        )
        AlertDialog(
            onDismissRequest = onDismiss,
            title = { Text("比较待办版本") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    SelectionContainer {
                        Column {
                            Text(if (tombstone) "本地（已请求删除）" else "本地", style = MaterialTheme.typography.titleMedium)
                            Text(version(todo.summary, todo.status, todo.dueDate, todo.effectiveDueEpochMs, todo.description))
                            HorizontalDivider()
                            Text("服务器", style = MaterialTheme.typography.titleMedium)
                            Text(if (deleted) "服务器已删除这条待办" else remote?.let {
                                version(it.summary, it.status, it.dueDate, it.effectiveDueEpochMs, it.description)
                            } ?: "暂无可用版本，请重新同步")
                        }
                    }
                    if (activeRecurrence) Text("重复待办仍在推进，请完成同步后再处理")
                    if (calendar?.isReadonly == true) Text("清单只读，暂时无法处理")
                    if (writable) actions.forEach { (action, label) ->
                        if (!(tombstone && (action == Resolution.COPY || deleted && action == Resolution.LOCAL)) &&
                            (action != Resolution.COPY || (!deleted && calendar?.canWriteTodo(newTask = true) == true))) {
                            TextButton(onClick = { choice = action }) { Text(if (choice == action) "✓ $label" else label) }
                        }
                    }
                }
            },
            confirmButton = { TextButton(enabled = choice != null && writable, onClick = { choice?.let(onResolve) }) { Text("确认处理") } },
            dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
        )
    }
}
