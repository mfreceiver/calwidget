package cn.vectory.calwidget.widget

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.util.Log
import android.util.LruCache
import android.view.View
import android.widget.RemoteViews
import android.widget.RemoteViewsService
import androidx.core.graphics.createBitmap
import cn.vectory.calwidget.R
import cn.vectory.calwidget.core.domain.WidgetTodoRow
import cn.vectory.calwidget.core.domain.WidgetTodoSection
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import java.util.Collections

/**
 * 专用待办桌面挂件列表服务（原生 `RemoteViewsService`，仅允许系统绑定）。
 * 不提供直接勾选完成框：点击单行打开 [WidgetTodoDetailActivity] 只读浮窗执行完成/编辑/删除。
 */
class TodoListService : RemoteViewsService() {
    override fun onGetViewFactory(intent: Intent): RemoteViewsFactory =
        TodoListFactory(applicationContext, intent)
}

private const val TODO_LIST_TAG = "CalWidget"

private data class TodoSnapshotRow(
    val row: WidgetTodoRow,
    val itemId: Long,
)

private class TodoListFactory(
    private val context: Context,
    intent: Intent,
) : RemoteViewsService.RemoteViewsFactory {
    private val variant = AgendaVariant.entries.firstOrNull {
        it.name == intent.getStringExtra(TodoWidgetRenderer.EXTRA_VARIANT)
    } ?: AgendaVariant.SMALL

    private val rowIds = StableRowIds()
    private val markers = LruCache<MarkerKey, Bitmap>(32)

    @Volatile
    private var snapshot: List<TodoSnapshotRow> = emptyList()

    override fun onCreate() = Unit

    @Synchronized
    override fun onDataSetChanged() {
        val projection = try {
            WidgetTodoLoader.TodoRowCache.peek() ?: runBlocking { WidgetTodoLoader.loadTodoProjection(context) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TODO_LIST_TAG, "待办挂件列表取数失败", e)
            null
        } ?: return
        val keys = projection.rows.map { it.stableKey }
        rowIds.ensure(keys)
        snapshot = Collections.unmodifiableList(
            projection.rows.map { row -> TodoSnapshotRow(row, rowIds.idFor(row.stableKey)) },
        )
    }

    @Synchronized
    override fun onDestroy() {
        snapshot = emptyList()
        rowIds.clear()
        markers.evictAll()
    }

    override fun getCount(): Int = snapshot.size

    override fun getItemId(position: Int): Long = snapshot.getOrNull(position)?.itemId ?: -1L

    override fun hasStableIds(): Boolean = true

    override fun getViewTypeCount(): Int = 1

    /** 复用同一行布局作为占位，确保 HyperOS 不拒绝第二种视图类型。 */
    override fun getLoadingView(): RemoteViews = renderRow(null)

    override fun getViewAt(position: Int): RemoteViews = renderRow(snapshot.getOrNull(position))

    private fun renderRow(item: TodoSnapshotRow?): RemoteViews =
        RemoteViews(context.packageName, R.layout.widget_todo_item).apply {
            val row = item?.row
            val wide = variant == AgendaVariant.WIDE
            val indentUnitPx = (context.resources.displayMetrics.density * if (wide) 12f else 9f).toInt()
            val startPadding = if (row != null) row.indentLevel.coerceIn(0, 2) * indentUnitPx else 0
            setViewPadding(R.id.todo_row, startPadding, 0, 0, 0)

            setTextViewText(R.id.todo_row_title, row?.title.orEmpty())

            if (row != null) {
                val highPriority = row.priority in 1..4
                setViewVisibility(R.id.todo_row_marker, View.VISIBLE)
                setImageViewBitmap(R.id.todo_row_marker, hollowCircleBitmap(row.calendarColorArgb, highPriority))
            } else {
                setViewVisibility(R.id.todo_row_marker, View.GONE)
            }

            val depthHint = row?.depthHint
            setTextViewText(R.id.todo_row_depth_hint, depthHint.orEmpty())
            setViewVisibility(R.id.todo_row_depth_hint, if (depthHint.isNullOrBlank()) View.GONE else View.VISIBLE)

            val isOverdue = row?.section == WidgetTodoSection.OVERDUE
            val capsule = if (wide && row != null && !isOverdue && row.dateCapsuleLabel.isNotBlank() && row.dateCapsuleLabel != row.compactDueLabel) {
                row.dateCapsuleLabel
            } else {
                null
            }
            setTextViewText(R.id.todo_row_capsule, capsule.orEmpty())
            setViewVisibility(R.id.todo_row_capsule, if (capsule == null) View.GONE else View.VISIBLE)

            val dueLabel = row?.compactDueLabel?.takeIf { it.isNotBlank() }
            setTextViewText(R.id.todo_row_due, if (isOverdue) "" else dueLabel.orEmpty())
            setViewVisibility(R.id.todo_row_due, if (dueLabel != null && !isOverdue) View.VISIBLE else View.GONE)
            setTextViewText(R.id.todo_row_due_overdue, if (isOverdue) dueLabel.orEmpty() else "")
            setViewVisibility(R.id.todo_row_due_overdue, if (dueLabel != null && isOverdue) View.VISIBLE else View.GONE)

            setOnClickFillInIntent(
                R.id.todo_row,
                row?.let { Intent().putExtra(WidgetTodoDetailActivity.EXTRA_TODO_ID, it.todoId) },
            )
        }

    @Synchronized
    private fun hollowCircleBitmap(argb: Long, emphasized: Boolean): Bitmap {
        val density = context.resources.displayMetrics.density
        val px = (10f * density).toInt().coerceAtLeast(10)
        val key = MarkerKey(px, argb, emphasized, hollow = true)
        markers.get(key)?.let { return it }
        val bitmap = createBitmap(px, px, Bitmap.Config.ARGB_8888)
        val strokeWidth = (if (emphasized) 2.2f else 1.5f) * density
        val radius = (px - strokeWidth) / 2f
        val center = px / 2f
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = argb.toInt()
            style = Paint.Style.STROKE
            this.strokeWidth = strokeWidth
        }
        Canvas(bitmap).drawCircle(center, center, radius, paint)
        markers.put(key, bitmap)
        return bitmap
    }
}

internal data class MarkerKey(
    val px: Int,
    val argb: Long,
    val emphasized: Boolean,
    val hollow: Boolean,
)
