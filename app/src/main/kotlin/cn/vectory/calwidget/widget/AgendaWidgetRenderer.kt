package cn.vectory.calwidget.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.view.View
import android.widget.RemoteViews
import cn.vectory.calwidget.R
import cn.vectory.calwidget.core.series.Completeness
import cn.vectory.calwidget.data.PARTIAL_AGENDA_TEXT

/**
 * 挂件框架的 RemoteViews。已配置账户 → `widget_agenda.xml`（表头 + `ListView`，空态文案以 `setEmptyView` 绑定）；
 * 未配置账户 → **独立布局** `widget_agenda_no_account.xml`：宿主会整棵重新 inflate，旧适配器与空态关联不会残留，
 * 旧回调也不能再改写显隐。
 *
 * 为什么是原生 `RemoteViews` + `RemoteViewsService` 而不是 Glance `LazyColumn`：Glance 1.1.1 在 API > 31 固定走平台
 * `RemoteCollectionItems` 适配器（`GlanceRemoteViewsServiceKt.setRemoteAdapter`，无法关闭），HyperOS 4 桌面不渲染这条路
 * （表头正常、列表整块空白，Pixel 桌面正常）。`setRemoteAdapter(viewId, Intent)` + `RemoteViewsService` 是自 Android 3.0
 * 起的集合挂件链路，小米《小部件适配常见问题》明确支持；但 Android 15/16 的 `remote_adapter_conversion` 可能把服务行
 * 重新打包成 `RemoteCollectionItems`（并按 Parcel 预算截断），目标固件的实际表现必须以 HyperOS 真机验证为准（docs/TODO.md）。
 *
 * 主题色沿用 XML 的 values / values-night，日历点使用所属日历的有效色。
 */
internal object AgendaWidgetRenderer {
    const val EXTRA_VARIANT = "cn.vectory.calwidget.extra.AGENDA_VARIANT"

    private const val REQ_HEADER = 7201
    private const val REQ_ADD = 7202
    private const val REQ_MESSAGE = 7203
    private const val REQ_ROW_TEMPLATE = 7204

    fun build(context: Context, appWidgetId: Int, variant: AgendaVariant, loaded: WidgetAgendaLoader.Loaded): RemoteViews {
        val ctx = context.applicationContext
        val layout = if (loaded.noAccount) R.layout.widget_agenda_no_account else R.layout.widget_agenda
        val horizontal = ctx.resources.getDimensionPixelSize(
            if (variant == AgendaVariant.WIDE) R.dimen.widget_padding_horizontal else R.dimen.widget_padding_horizontal_small,
        )
        val vertical = ctx.resources.getDimensionPixelSize(R.dimen.widget_padding_vertical)
        val views = RemoteViews(ctx.packageName, layout).apply {
            setViewPadding(R.id.widget_content, horizontal, vertical, horizontal, vertical)
            applyHeader(ctx, loaded)
        }
        if (loaded.noAccount) {
            return views.apply {
                setTextViewText(R.id.widget_message, WidgetAgendaLoader.NO_ACCOUNT_TEXT)
                setOnClickPendingIntent(R.id.widget_message, fixed(ctx, REQ_MESSAGE, loaded.openMainIntent))
            }
        }
        return views.apply {
            // 空态文案与点击随外框下发，显隐完全交给 setEmptyView 按适配器的实际行数切换：
            // 这里不再碰 ListView / 文案的可见性，避免外框与适配器两个写入者互相覆盖
            val partial = loaded.agenda.completeness is Completeness.Partial
            setViewVisibility(R.id.widget_partial, if (partial && loaded.agenda.rows.isNotEmpty()) View.VISIBLE else View.GONE)
            setTextViewText(R.id.widget_message, if (partial) PARTIAL_AGENDA_TEXT else WidgetAgendaLoader.EMPTY_TEXT)
            val messageIntent = if (partial) loaded.openMainIntent else loaded.quickCreateIntent
            setOnClickPendingIntent(R.id.widget_message, fixed(ctx, REQ_MESSAGE, messageIntent))
            setEmptyView(R.id.agenda_list, R.id.widget_message)
            applyList(ctx, appWidgetId, variant)
        }
    }

    /** 标题来自共用布局的 `@string/widget_title`（与 `WidgetAgendaProjector.TITLE` 同文），不在运行时覆盖。 */
    private fun RemoteViews.applyHeader(ctx: Context, loaded: WidgetAgendaLoader.Loaded) {
        setViewVisibility(R.id.widget_conflict, if (loaded.hasConflicts) View.VISIBLE else View.GONE)
        setOnClickPendingIntent(R.id.widget_header, fixed(ctx, REQ_HEADER, loaded.openMainIntent))
        setOnClickPendingIntent(R.id.widget_add, fixed(ctx, REQ_ADD, loaded.quickCreateIntent))
    }

    private fun RemoteViews.applyList(ctx: Context, appWidgetId: Int, variant: AgendaVariant) {
        // 适配器 Intent 以自身 URI 为 data：不同实例 / 规格各自一条连接
        val serviceIntent = Intent(ctx, AgendaListService::class.java)
            .putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, appWidgetId)
            .putExtra(EXTRA_VARIANT, variant.name)
            .apply { data = Uri.parse(toUri(Intent.URI_INTENT_SCHEME)) }
        // 行点击模板：组件、NEW_TASK/CLEAR_TOP 来自模板，fill-in 补完整实例 token；模板必须可变
        val template = Intent(ctx, WidgetEventDetailActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        setRemoteAdapter(R.id.agenda_list, serviceIntent)
        setPendingIntentTemplate(
            R.id.agenda_list,
            PendingIntent.getActivity(ctx, REQ_ROW_TEMPLATE, template, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE),
        )
    }

    private fun fixed(ctx: Context, requestCode: Int, intent: Intent): PendingIntent =
        PendingIntent.getActivity(ctx, requestCode, Intent(intent), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
}
