package cn.vectory.calwidget.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.view.View
import android.widget.RemoteViews
import cn.vectory.calwidget.R
import cn.vectory.calwidget.core.domain.WidgetAgendaProjector

/**
 * 专用待办桌面挂件渲染器（2×2 与 4×2）。
 * 每个挂件实例的 `+` / 表头 / 空态 / 行模板均使用独立 `(widgetId, mode)` requestCode 与 data URI。
 */
internal object TodoWidgetRenderer {
    const val EXTRA_VARIANT = "cn.vectory.calwidget.extra.TODO_VARIANT"

    fun build(
        context: Context,
        appWidgetId: Int,
        variant: AgendaVariant,
        loaded: TodoSuiteLoaded,
    ): RemoteViews {
        val ctx = context.applicationContext
        val horizontal = ctx.resources.getDimensionPixelSize(
            if (variant == AgendaVariant.WIDE) R.dimen.widget_padding_horizontal else R.dimen.widget_padding_horizontal_small,
        )
        val vertical = ctx.resources.getDimensionPixelSize(R.dimen.widget_padding_vertical)

        val quickAddIntent = todoQuickCreateIntent(ctx, appWidgetId)
        val addPending = PendingIntent.getActivity(
            ctx,
            widgetAddRequestCode(appWidgetId, WidgetQuickCreateActivity.MODE_TODO),
            quickAddIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val headerPending = PendingIntent.getActivity(
            ctx,
            widgetChannelRequestCode(appWidgetId, "todo-header"),
            Intent(loaded.openMainIntent).setData(Uri.parse("calwidget://widget-header/$appWidgetId/todo")),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        if (loaded.noAccount) {
            return RemoteViews(ctx.packageName, R.layout.widget_agenda_no_account).apply {
                setViewPadding(R.id.widget_content, horizontal, vertical, horizontal, vertical)
                setTextViewText(R.id.widget_title, ctx.getString(R.string.todo_widget_title))
                setViewVisibility(R.id.widget_conflict, View.GONE)
                setOnClickPendingIntent(R.id.widget_header, headerPending)
                setOnClickPendingIntent(R.id.widget_add, addPending)
                setTextViewText(R.id.widget_message, WidgetAgendaProjector.NO_ACCOUNT_TEXT)
                setOnClickPendingIntent(
                    R.id.widget_message,
                    PendingIntent.getActivity(
                        ctx,
                        widgetChannelRequestCode(appWidgetId, "todo-no-account"),
                        Intent(loaded.openMainIntent).setData(Uri.parse("calwidget://widget-empty/$appWidgetId/todo-no-account")),
                        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                    ),
                )
            }
        }

        val overdue = loaded.projection.overdueCount
        val emptyPending = PendingIntent.getActivity(
            ctx,
            widgetChannelRequestCode(appWidgetId, "todo-empty"),
            todoQuickCreateIntent(ctx, appWidgetId, channelSuffix = "empty"),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val serviceIntent = Intent(ctx, TodoListService::class.java)
            .putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, appWidgetId)
            .putExtra(EXTRA_VARIANT, variant.name)
            .apply { data = Uri.parse(toUri(Intent.URI_INTENT_SCHEME)) }

        val templateIntent = Intent(ctx, WidgetTodoDetailActivity::class.java)
            .setData(Uri.parse("calwidget://widget-todo-row/$appWidgetId"))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)

        return RemoteViews(ctx.packageName, R.layout.widget_todo_frame).apply {
            setViewPadding(R.id.widget_content, horizontal, vertical, horizontal, vertical)
            setTextViewText(R.id.widget_title, ctx.getString(R.string.todo_widget_title))
            setTextViewText(R.id.widget_overdue_badge, if (overdue > 0) "逾期 $overdue" else "")
            setViewVisibility(R.id.widget_overdue_badge, if (overdue > 0) View.VISIBLE else View.GONE)
            setViewVisibility(R.id.widget_conflict, if (loaded.hasConflicts) View.VISIBLE else View.GONE)
            setOnClickPendingIntent(R.id.widget_header, headerPending)
            setOnClickPendingIntent(R.id.widget_add, addPending)
            setOnClickPendingIntent(R.id.widget_todo_message, emptyPending)
            setEmptyView(R.id.todo_list, R.id.widget_todo_message)
            setRemoteAdapter(R.id.todo_list, serviceIntent)
            setPendingIntentTemplate(
                R.id.todo_list,
                PendingIntent.getActivity(
                    ctx,
                    widgetChannelRequestCode(appWidgetId, "todo-row-template"),
                    templateIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE,
                ),
            )
        }
    }

    private fun todoQuickCreateIntent(ctx: Context, appWidgetId: Int, channelSuffix: String = "add"): Intent =
        Intent(ctx, WidgetQuickCreateActivity::class.java)
            .setData(Uri.parse(widgetAddDataString(appWidgetId, "${WidgetQuickCreateActivity.MODE_TODO}-$channelSuffix")))
            .putExtra(WidgetQuickCreateActivity.EXTRA_MODE, WidgetQuickCreateActivity.MODE_TODO)
            .putExtra(WidgetQuickCreateActivity.EXTRA_WIDGET_ID, appWidgetId)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS)
}
