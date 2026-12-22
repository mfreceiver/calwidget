package cn.vectory.calwidget.widget

import android.app.Activity
import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.util.Log
import android.view.View
import android.widget.RemoteViews
import cn.vectory.calwidget.R
import cn.vectory.calwidget.core.domain.WidgetAgendaProjector
import cn.vectory.calwidget.core.series.DefaultOccurrenceIdCodec
import cn.vectory.calwidget.core.storage.TodoRepository
import dagger.hilt.android.EntryPointAccessors

/**
 * 融合桌面挂件（4×2，可拉伸至 4×4）渲染器。
 * 顶栏仅保留单个 `+` 按钮，打开 `SWITCHABLE` 模式快捷创建浮窗（支持「日程 / 待办」切换，保留标题、隔离草稿）。
 * 列表行点击通过 [WidgetItemRouterActivity] 做类型化内部路由（Android 14+ BAL 合规）。
 */
internal object FusionWidgetRenderer {
    const val EXTRA_ITEM_TYPE = "cn.vectory.calwidget.extra.FUSION_ITEM_TYPE"
    const val ITEM_TYPE_EVENT = "EVENT"
    const val ITEM_TYPE_TODO = "TODO"

    fun build(context: Context, appWidgetId: Int, loaded: FusionSuiteLoaded): RemoteViews {
        val ctx = context.applicationContext
        val horizontal = ctx.resources.getDimensionPixelSize(R.dimen.widget_padding_horizontal)
        val vertical = ctx.resources.getDimensionPixelSize(R.dimen.widget_padding_vertical)

        val addPending = PendingIntent.getActivity(
            ctx,
            widgetAddRequestCode(appWidgetId, WidgetQuickCreateActivity.MODE_SWITCHABLE),
            switchableQuickCreateIntent(ctx, appWidgetId),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val headerPending = PendingIntent.getActivity(
            ctx,
            widgetChannelRequestCode(appWidgetId, "fusion-header"),
            Intent(loaded.openMainIntent).setData(Uri.parse("calwidget://widget-header/$appWidgetId/fusion")),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        if (loaded.noAccount) {
            return RemoteViews(ctx.packageName, R.layout.widget_agenda_no_account).apply {
                setViewPadding(R.id.widget_content, horizontal, vertical, horizontal, vertical)
                setTextViewText(R.id.widget_title, ctx.getString(R.string.fusion_widget_title))
                setViewVisibility(R.id.widget_conflict, View.GONE)
                setOnClickPendingIntent(R.id.widget_header, headerPending)
                setOnClickPendingIntent(R.id.widget_add, addPending)
                setTextViewText(R.id.widget_message, WidgetAgendaProjector.NO_ACCOUNT_TEXT)
                setOnClickPendingIntent(
                    R.id.widget_message,
                    PendingIntent.getActivity(
                        ctx,
                        widgetChannelRequestCode(appWidgetId, "fusion-no-account"),
                        Intent(loaded.openMainIntent).setData(Uri.parse("calwidget://widget-empty/$appWidgetId/fusion-no-account")),
                        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                    ),
                )
            }
        }

        val overdue = loaded.projection.overdueCount
        val emptyPending = PendingIntent.getActivity(
            ctx,
            widgetChannelRequestCode(appWidgetId, "fusion-empty"),
            switchableQuickCreateIntent(ctx, appWidgetId, channelSuffix = "empty"),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val serviceIntent = Intent(ctx, FusionListService::class.java)
            .putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, appWidgetId)
            .apply { data = Uri.parse(toUri(Intent.URI_INTENT_SCHEME)) }

        val templateIntent = Intent(ctx, WidgetItemRouterActivity::class.java)
            .setData(Uri.parse("calwidget://widget-fusion-row/$appWidgetId"))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)

        return RemoteViews(ctx.packageName, R.layout.widget_fusion_frame).apply {
            setViewPadding(R.id.widget_content, horizontal, vertical, horizontal, vertical)
            setTextViewText(R.id.widget_title, ctx.getString(R.string.fusion_widget_title))
            setTextViewText(R.id.widget_overdue_badge, if (overdue > 0) "逾期 $overdue" else "")
            setViewVisibility(R.id.widget_overdue_badge, if (overdue > 0) View.VISIBLE else View.GONE)
            setViewVisibility(R.id.widget_conflict, if (loaded.hasConflicts) View.VISIBLE else View.GONE)
            setOnClickPendingIntent(R.id.widget_header, headerPending)
            setOnClickPendingIntent(R.id.widget_add, addPending)
            setOnClickPendingIntent(R.id.widget_fusion_message, emptyPending)
            setEmptyView(R.id.fusion_list, R.id.widget_fusion_message)
            setRemoteAdapter(R.id.fusion_list, serviceIntent)
            setPendingIntentTemplate(
                R.id.fusion_list,
                PendingIntent.getActivity(
                    ctx,
                    widgetChannelRequestCode(appWidgetId, "fusion-row-template"),
                    templateIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE,
                ),
            )
        }
    }

    private fun switchableQuickCreateIntent(ctx: Context, appWidgetId: Int, channelSuffix: String = "add"): Intent =
        Intent(ctx, WidgetQuickCreateActivity::class.java)
            .setData(Uri.parse(widgetAddDataString(appWidgetId, "${WidgetQuickCreateActivity.MODE_SWITCHABLE}-$channelSuffix")))
            .putExtra(WidgetQuickCreateActivity.EXTRA_MODE, WidgetQuickCreateActivity.MODE_SWITCHABLE)
            .putExtra(WidgetQuickCreateActivity.EXTRA_WIDGET_ID, appWidgetId)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS)
}

/**
 * 融合挂件列表项点击路由器（Android 14+ BAL 合规的轻量 `Theme.NoDisplay` 内部 Activity）。
 * 严格校验 `EXTRA_ITEM_TYPE` 与目标稳定身份（日程经 `DefaultOccurrenceIdCodec.decode` 校验，待办核验格式与本地存在性）
 * 后分发至对应只读查看浮窗并立即 `finish()`。
 */
class WidgetItemRouterActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val itemType = intent?.getStringExtra(FusionWidgetRenderer.EXTRA_ITEM_TYPE)
        val token = intent?.getStringExtra(WidgetEventDetailActivity.EXTRA_TOKEN)
        val todoId = intent?.getStringExtra(WidgetTodoDetailActivity.EXTRA_TODO_ID)
        val target = resolveFusionRouterIntent(
            context = this,
            itemType = itemType,
            token = token,
            todoId = todoId,
            todoExists = { id ->
                try {
                    val ep = EntryPointAccessors.fromApplication(applicationContext, WidgetSuiteEntryPoint::class.java)
                    TodoRepository(ep.db()).get(id) != null
                } catch (e: RuntimeException) {
                    Log.w(TAG, "校验融合待办路由身份失败: $id", e)
                    false
                }
            },
        )
        if (target != null) {
            try {
                startActivity(target)
            } catch (e: RuntimeException) {
                Log.w(TAG, "融合挂件路由跳转失败: $itemType", e)
            }
        }
        finish()
    }

    private companion object {
        const val TAG = "CalWidget"
    }
}

/** 融合挂件路由身份校验纯函数（便于 JVM 单测直接覆盖）。 */
internal fun resolveFusionRouterIntent(
    context: Context,
    itemType: String?,
    token: String?,
    todoId: String?,
    todoExists: (String) -> Boolean,
): Intent? = when (itemType) {
    FusionWidgetRenderer.ITEM_TYPE_EVENT -> {
        val validToken = token?.takeIf { it.isNotBlank() && DefaultOccurrenceIdCodec.decode(it) != null }
        validToken?.let {
            Intent(context, WidgetEventDetailActivity::class.java)
                .setData(Uri.Builder().scheme("calwidget").authority("detail-v1").appendPath(it).build())
                .putExtra(WidgetEventDetailActivity.EXTRA_TOKEN, it)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }
    }
    FusionWidgetRenderer.ITEM_TYPE_TODO -> {
        val validTodoId = todoId?.takeIf { id ->
            id.isNotBlank() &&
                id.length <= 256 &&
                id.none { it.isISOControl() || it == '/' } &&
                todoExists(id)
        }
        validTodoId?.let { WidgetTodoDetailActivity.contentIntent(context, it) }
    }
    else -> null
}
