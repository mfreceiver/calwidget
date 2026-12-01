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
import kotlinx.coroutines.runBlocking

/**
 * 挂件列表的数据服务：桌面（AppWidgetHost）绑定后向 `ListView` 逐行提供 `RemoteViews`。
 * manifest 中声明 `BIND_REMOTEVIEWS`，只允许系统绑定。数据取自 [WidgetAgendaLoader.RowCache] 里最近一次发布的行
 * （避免重复投影）；进程重建后没有缓存时才经 `loadAgenda` 自行投影（不读凭据）。宿主的回调运行在应用进程里，
 * 任何未捕获异常都会让进程退出，所以取数失败只记日志并降级为空列表。
 */
class AgendaListService : RemoteViewsService() {
    override fun onGetViewFactory(intent: Intent): RemoteViewsFactory = AgendaListFactory(applicationContext, intent)
}

private const val TAG = "CalWidget"

private class AgendaListFactory(private val context: Context, intent: Intent) : RemoteViewsService.RemoteViewsFactory {
    private val variant = AgendaVariant.entries.firstOrNull { it.name == intent.getStringExtra(AgendaWidgetRenderer.EXTRA_VARIANT) }
        ?: AgendaVariant.SMALL

    /** 一次 `onDataSetChanged` 发布一份不可变快照；`getCount / getItemId / getViewAt` 是宿主分开的调用，期间只读同一份。 */
    private val rowIds = AgendaRowIds()
    private val dots = LruCache<Pair<Int, Long>, Bitmap>(32)
    @Volatile
    private var snapshot: List<AgendaSnapshotRow> = emptyList()

    override fun onCreate() = Unit

    /** 在桌面的后台线程回调：同步取数（缓存缺失时投影走 IO 线程）。 */
    @Synchronized
    override fun onDataSetChanged() {
        val agenda = runCatching {
            WidgetAgendaLoader.RowCache.peek() ?: runBlocking { WidgetAgendaLoader.loadAgenda() }
        }.onFailure { Log.w(TAG, "挂件列表取数失败", it) }.getOrNull() ?: return
        snapshot = rowIds.snapshot(agenda.rows, variant)
    }

    @Synchronized
    override fun onDestroy() {
        snapshot = emptyList()
        rowIds.clear()
        dots.evictAll()
    }

    override fun getCount(): Int = snapshot.size

    override fun getItemId(position: Int): Long = snapshot.getOrNull(position)?.itemId ?: -1L

    override fun hasStableIds(): Boolean = true

    override fun getViewTypeCount(): Int = 1

    /** 与行等高的空白占位：部分桌面（含小米）在 getLoadingView 返回 null 时空指针。 */
    override fun getLoadingView(): RemoteViews = RemoteViews(context.packageName, R.layout.widget_agenda_item_loading)

    /**
     * 宿主可能拿着旧位置的请求来取行（数据集已缩短）：越界位置返回**同一行布局**的空白行，绝不抛异常，
     * 也不引入第二种行布局——宿主按 getViewAt 返回的布局分配视图类型，超出 getViewTypeCount 的行会被拒绝。
     * 正常行和空白行复用同一套绑定，每次写入全部内容与显隐，避免宿主原地重应用时残留旧值。
     */
    override fun getViewAt(position: Int): RemoteViews {
        val row = snapshot.getOrNull(position) ?: return blankRow()
        return renderRow(row)
    }

    private fun blankRow(): RemoteViews = renderRow(null)

    private fun renderRow(row: AgendaSnapshotRow?): RemoteViews =
        RemoteViews(context.packageName, R.layout.widget_agenda_item).apply {
            val wide = variant == AgendaVariant.WIDE
            setViewLayoutWidthDimen(
                R.id.widget_row_date_column,
                if (wide) R.dimen.widget_date_width_wide else R.dimen.widget_date_width_small,
            )
            setViewLayoutMarginDimen(
                R.id.widget_row_date_column, RemoteViews.MARGIN_END,
                if (wide) R.dimen.widget_column_gap_wide else R.dimen.widget_column_gap_small,
            )
            setViewLayoutMarginDimen(
                R.id.widget_row_title, RemoteViews.MARGIN_START,
                if (wide) R.dimen.widget_title_margin_start_wide else R.dimen.widget_title_margin_start_small,
            )
            setViewLayoutMarginDimen(
                R.id.widget_row_title, RemoteViews.MARGIN_END,
                if (wide) R.dimen.widget_title_margin_end_wide else R.dimen.widget_title_margin_end_small,
            )

            val display = row?.display
            // 进行中的标题加粗：RemoteViews 没有 setTypeface，但 CharSequence 的 span 可以跨进程
            setTextViewText(R.id.widget_row_title, display?.title?.boldIf(display.ongoing) ?: "")
            setViewVisibility(R.id.widget_row_dot, if (display != null) View.VISIBLE else View.GONE)
            setImageViewBitmap(R.id.widget_row_dot, display?.let { dotBitmap(it.dotArgb) })
            bindAgendaLabels(display) { id, text ->
                setTextViewText(id, text.orEmpty())
                setViewVisibility(id, if (text == null) View.GONE else View.VISIBLE)
            }
            setOnClickFillInIntent(
                R.id.widget_row,
                row?.let { Intent().putExtra(WidgetEventDetailActivity.EXTRA_TOKEN, it.token) },
            )
        }

    @Synchronized
    private fun dotBitmap(argb: Long): Bitmap {
        val px = context.resources.getDimensionPixelSize(R.dimen.widget_dot_size)
        val key = px to argb
        dots.get(key)?.let { return it }
        val bitmap = createBitmap(px, px, Bitmap.Config.ARGB_8888)
        val radius = px / 2f
        Canvas(bitmap).drawCircle(radius, radius, radius, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = argb.toInt() })
        dots.put(key, bitmap)
        return bitmap
    }
}

/** 每次都发送所有标签；null 会清除上一次绑定的内容和可见性。 */
internal fun bindAgendaLabels(display: AgendaRowDisplay?, bind: (Int, String?) -> Unit) {
    bind(R.id.widget_row_badge, display?.dateText?.takeIf { display.dateStyle == AgendaDateStyle.BADGE })
    bind(R.id.widget_row_capsule_today, display?.dateText?.takeIf { display.dateStyle == AgendaDateStyle.TODAY })
    bind(R.id.widget_row_capsule_day, display?.dateText?.takeIf { display.dateStyle == AgendaDateStyle.DAY })
    bind(R.id.widget_row_time, display?.timeText?.takeUnless { display.ongoing })
    bind(R.id.widget_row_time_ongoing, display?.timeText?.takeIf { display.ongoing })
}

private fun String.boldIf(bold: Boolean): CharSequence =
    if (!bold) this else SpannableString(this).apply { setSpan(StyleSpan(Typeface.BOLD), 0, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE) }
