package cn.vectory.calwidget.widget

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import android.text.SpannableString
import android.text.Spanned
import android.text.style.StyleSpan
import android.util.Log
import android.util.LruCache
import android.view.View
import android.widget.RemoteViews
import android.widget.RemoteViewsService
import androidx.core.graphics.createBitmap
import cn.vectory.calwidget.R
import cn.vectory.calwidget.core.domain.WidgetFusionItem
import cn.vectory.calwidget.core.domain.WidgetTodoSection
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import java.util.Collections

/**
 * 融合桌面挂件（日程 + 待办）列表服务。
 *
 * 严格约束：`getViewTypeCount()` 返回 **2**，精确对应 `getViewAt()` 可能返回的两个布局：
 * - 类型 0：`R.layout.widget_fusion_header`（分组头，可带逾期总数角标）
 * - 类型 1：`R.layout.widget_fusion_item`（兼容日程实心圆点、待办空心圆圈与加载/越界空白占位行）
 */
class FusionListService : RemoteViewsService() {
    override fun onGetViewFactory(intent: Intent): RemoteViewsFactory =
        FusionListFactory(applicationContext)
}

private const val FUSION_LIST_TAG = "CalWidget"

private data class FusionSnapshotItem(
    val item: WidgetFusionItem,
    val itemId: Long,
)

private class FusionListFactory(
    private val context: Context,
) : RemoteViewsService.RemoteViewsFactory {
    private val rowIds = StableRowIds()
    private val markers = LruCache<MarkerKey, Bitmap>(48)

    @Volatile
    private var snapshot: List<FusionSnapshotItem> = emptyList()

    override fun onCreate() = Unit

    @Synchronized
    override fun onDataSetChanged() {
        val projection = try {
            WidgetTodoLoader.FusionRowCache.peek() ?: runBlocking { WidgetTodoLoader.loadFusionProjection(context) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(FUSION_LIST_TAG, "融合挂件列表取数失败", e)
            null
        } ?: return
        val keys = projection.items.map { it.stableKey }
        rowIds.ensure(keys)
        snapshot = Collections.unmodifiableList(
            projection.items.map { item -> FusionSnapshotItem(item, rowIds.idFor(item.stableKey)) },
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

    /** 精确对应 `widget_fusion_header` + `widget_fusion_item` 两种布局（严禁返回第三种布局）。 */
    override fun getViewTypeCount(): Int = 2

    override fun getLoadingView(): RemoteViews = renderBlankItem()

    override fun getViewAt(position: Int): RemoteViews {
        val entry = snapshot.getOrNull(position) ?: return renderBlankItem()
        return when (val item = entry.item) {
            is WidgetFusionItem.Header -> renderHeader(item)
            is WidgetFusionItem.EventItem -> renderEvent(item)
            is WidgetFusionItem.TodoItem -> renderTodo(item)
        }
    }

    private fun renderHeader(header: WidgetFusionItem.Header): RemoteViews =
        RemoteViews(context.packageName, R.layout.widget_fusion_header).apply {
            setTextViewText(R.id.fusion_header_title, header.title)
            val badge = header.badgeCount?.takeIf { it > 0 }?.let { "$it" }
            setTextViewText(R.id.fusion_header_badge, badge.orEmpty())
            setViewVisibility(R.id.fusion_header_badge, if (badge == null) View.GONE else View.VISIBLE)
        }

    private fun renderEvent(event: WidgetFusionItem.EventItem): RemoteViews =
        RemoteViews(context.packageName, R.layout.widget_fusion_item).apply {
            setViewPadding(R.id.fusion_row, 0, 0, 0, 0)
            setViewVisibility(R.id.fusion_row_marker, View.VISIBLE)
            setImageViewBitmap(R.id.fusion_row_marker, markerBitmap(event.dotArgb, emphasized = false, hollow = false))
            setTextViewText(R.id.fusion_row_depth_hint, "")
            setViewVisibility(R.id.fusion_row_depth_hint, View.GONE)
            setTextViewText(R.id.fusion_row_title, event.title.boldIf(event.ongoing))

            setTextViewText(R.id.fusion_row_time, if (event.ongoing) "" else event.timeText)
            setViewVisibility(R.id.fusion_row_time, if (event.ongoing) View.GONE else View.VISIBLE)
            setTextViewText(R.id.fusion_row_time_accent, if (event.ongoing) event.timeText else "")
            setViewVisibility(R.id.fusion_row_time_accent, if (event.ongoing) View.VISIBLE else View.GONE)
            setTextViewText(R.id.fusion_row_time_overdue, "")
            setViewVisibility(R.id.fusion_row_time_overdue, View.GONE)

            setOnClickFillInIntent(
                R.id.fusion_row,
                Intent()
                    .putExtra(FusionWidgetRenderer.EXTRA_ITEM_TYPE, FusionWidgetRenderer.ITEM_TYPE_EVENT)
                    .putExtra(WidgetEventDetailActivity.EXTRA_TOKEN, event.token),
            )
        }

    private fun renderTodo(item: WidgetFusionItem.TodoItem): RemoteViews {
        val row = item.row
        val indentUnitPx = (context.resources.displayMetrics.density * 12f).toInt()
        val startPadding = row.indentLevel.coerceIn(0, 2) * indentUnitPx
        val isOverdue = row.section == WidgetTodoSection.OVERDUE
        val highPriority = row.priority in 1..4
        val dueLabel = row.compactDueLabel.takeIf { it.isNotBlank() }

        return RemoteViews(context.packageName, R.layout.widget_fusion_item).apply {
            setViewPadding(R.id.fusion_row, startPadding, 0, 0, 0)
            setViewVisibility(R.id.fusion_row_marker, View.VISIBLE)
            setImageViewBitmap(R.id.fusion_row_marker, markerBitmap(row.calendarColorArgb, highPriority, hollow = true))

            val depthHint = row.depthHint
            setTextViewText(R.id.fusion_row_depth_hint, depthHint.orEmpty())
            setViewVisibility(R.id.fusion_row_depth_hint, if (depthHint.isNullOrBlank()) View.GONE else View.VISIBLE)

            setTextViewText(R.id.fusion_row_title, row.title)

            setTextViewText(R.id.fusion_row_time, if (!isOverdue) dueLabel.orEmpty() else "")
            setViewVisibility(R.id.fusion_row_time, if (!isOverdue && dueLabel != null) View.VISIBLE else View.GONE)
            setTextViewText(R.id.fusion_row_time_accent, "")
            setViewVisibility(R.id.fusion_row_time_accent, View.GONE)
            setTextViewText(R.id.fusion_row_time_overdue, if (isOverdue) dueLabel.orEmpty() else "")
            setViewVisibility(R.id.fusion_row_time_overdue, if (isOverdue && dueLabel != null) View.VISIBLE else View.GONE)

            setOnClickFillInIntent(
                R.id.fusion_row,
                Intent()
                    .putExtra(FusionWidgetRenderer.EXTRA_ITEM_TYPE, FusionWidgetRenderer.ITEM_TYPE_TODO)
                    .putExtra(WidgetTodoDetailActivity.EXTRA_TODO_ID, row.todoId),
            )
        }
    }

    private fun renderBlankItem(): RemoteViews =
        RemoteViews(context.packageName, R.layout.widget_fusion_item).apply {
            setViewPadding(R.id.fusion_row, 0, 0, 0, 0)
            setViewVisibility(R.id.fusion_row_marker, View.GONE)
            setTextViewText(R.id.fusion_row_depth_hint, "")
            setViewVisibility(R.id.fusion_row_depth_hint, View.GONE)
            setTextViewText(R.id.fusion_row_title, "")
            setTextViewText(R.id.fusion_row_time, "")
            setViewVisibility(R.id.fusion_row_time, View.GONE)
            setTextViewText(R.id.fusion_row_time_accent, "")
            setViewVisibility(R.id.fusion_row_time_accent, View.GONE)
            setTextViewText(R.id.fusion_row_time_overdue, "")
            setViewVisibility(R.id.fusion_row_time_overdue, View.GONE)
        }

    @Synchronized
    private fun markerBitmap(argb: Long, emphasized: Boolean, hollow: Boolean): Bitmap {
        val density = context.resources.displayMetrics.density
        val px = (10f * density).toInt().coerceAtLeast(10)
        val key = MarkerKey(px, argb, emphasized, hollow)
        markers.get(key)?.let { return it }
        val bitmap = createBitmap(px, px, Bitmap.Config.ARGB_8888)
        val center = px / 2f
        val canvas = Canvas(bitmap)
        if (hollow) {
            val strokeWidth = (if (emphasized) 2.2f else 1.5f) * density
            val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = argb.toInt()
                style = Paint.Style.STROKE
                this.strokeWidth = strokeWidth
            }
            canvas.drawCircle(center, center, (px - strokeWidth) / 2f, paint)
        } else {
            val radius = (3.5f * density).coerceAtMost(px / 2f)
            val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = argb.toInt()
                style = Paint.Style.FILL
            }
            canvas.drawCircle(center, center, radius, paint)
        }
        markers.put(key, bitmap)
        return bitmap
    }

    private fun String.boldIf(bold: Boolean): CharSequence =
        if (!bold) this else SpannableString(this).apply {
            setSpan(StyleSpan(Typeface.BOLD), 0, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
}
