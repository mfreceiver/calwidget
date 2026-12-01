package cn.vectory.calwidget.widget

import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.text.SpannableString
import android.text.Spanned
import android.text.style.StyleSpan
import android.util.Log
import android.view.View
import android.widget.RemoteViews
import android.widget.RemoteViewsService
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
     * 宿主会原地重应用 RemoteViews，所以空白行必须把每个可选控件都写成 GONE 并把点击 fill-in 清空（null），
     * 否则会残留被复用那一行的角标 / 胶囊和旧日程的点击；正常行则要把色点写回 VISIBLE。
     */
    override fun getViewAt(position: Int): RemoteViews {
        val row = snapshot.getOrNull(position) ?: return blankRow()
        val display = row.display
        val fillIn = Intent().putExtra(WidgetEventDetailActivity.EXTRA_TOKEN, row.token)
        return RemoteViews(context.packageName, R.layout.widget_agenda_item).apply {
            // 进行中的标题加粗：RemoteViews 没有 setTypeface，但 CharSequence 的 span 可以跨进程
            setTextViewText(R.id.widget_row_title, display.title.boldIf(display.ongoing))
            setViewVisibility(R.id.widget_row_dot, View.VISIBLE)
            setColorStateList(R.id.widget_row_dot, "setImageTintList", ColorStateList.valueOf(display.dotArgb.toInt()))
            // 2×2 角标 / 4×2 胶囊：同一行里二选一，另一组保持 GONE
            setViewVisibility(R.id.widget_row_badge, if (display.badge != null) View.VISIBLE else View.GONE)
            display.badge?.let { setTextViewText(R.id.widget_row_badge, it) }
            val capsule = display.capsule
            setViewVisibility(R.id.widget_row_capsule_today, if (capsule != null && display.capsuleToday) View.VISIBLE else View.GONE)
            setViewVisibility(R.id.widget_row_capsule_day, if (capsule != null && !display.capsuleToday) View.VISIBLE else View.GONE)
            if (capsule != null) {
                setTextViewText(if (display.capsuleToday) R.id.widget_row_capsule_today else R.id.widget_row_capsule_day, capsule)
            }
            // 时间：普通 / 进行中 两套 xml 配色，二选一
            setViewVisibility(R.id.widget_row_time, if (display.ongoing) View.GONE else View.VISIBLE)
            setViewVisibility(R.id.widget_row_time_ongoing, if (display.ongoing) View.VISIBLE else View.GONE)
            setTextViewText(if (display.ongoing) R.id.widget_row_time_ongoing else R.id.widget_row_time, display.timeText)
            setOnClickFillInIntent(R.id.widget_row, fillIn)
        }
    }

    /** 空白行：清掉全部可见内容；fill-in 传 null 直接清除点击响应（空 Intent 仍会触发模板拉起 Activity）。 */
    private fun blankRow(): RemoteViews = RemoteViews(context.packageName, R.layout.widget_agenda_item).apply {
        setViewVisibility(R.id.widget_row_dot, View.GONE)
        setTextViewText(R.id.widget_row_title, "")
        setViewVisibility(R.id.widget_row_badge, View.GONE)
        setViewVisibility(R.id.widget_row_capsule_today, View.GONE)
        setViewVisibility(R.id.widget_row_capsule_day, View.GONE)
        setViewVisibility(R.id.widget_row_time, View.GONE)
        setViewVisibility(R.id.widget_row_time_ongoing, View.GONE)
        setOnClickFillInIntent(R.id.widget_row, null)
    }
}

private fun String.boldIf(bold: Boolean): CharSequence =
    if (!bold) this else SpannableString(this).apply { setSpan(StyleSpan(Typeface.BOLD), 0, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE) }
