package cn.vectory.calwidget.ui.editor

import androidx.activity.compose.BackHandler
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable

@Composable
internal fun editorExit(dirty: Boolean, busy: Boolean, leave: () -> Unit): () -> Unit {
    var confirm by rememberSaveable { mutableStateOf(false) }
    val request: () -> Unit = {
        if (!busy) {
            if (dirty) confirm = true else leave()
        }
    }
    BackHandler(enabled = busy || dirty, onBack = request)
    if (confirm && !busy) AlertDialog(
        onDismissRequest = { confirm = false },
        title = { Text("放弃未保存的修改？") },
        text = { Text("退出后将丢失本次输入。") },
        confirmButton = { TextButton(onClick = { confirm = false; leave() }) { Text("放弃修改") } },
        dismissButton = { TextButton(onClick = { confirm = false }) { Text("继续编辑") } },
    )
    return request
}
