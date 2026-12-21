package cn.vectory.calwidget.di

import cn.vectory.calwidget.core.sync.SyncCategory
import cn.vectory.calwidget.core.sync.SyncReport
import cn.vectory.calwidget.core.sync.SyncSource
import cn.vectory.calwidget.core.sync.TodoListManager

/** 正式版不包装清单管理器，也不构造调试消息。 */
internal object OperationTrace {
    fun lists(manager: TodoListManager): TodoListManager = manager
    fun sync(source: SyncSource, categories: Set<SyncCategory>, report: SyncReport) = Unit
}
