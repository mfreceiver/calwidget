package cn.vectory.calwidget.widget

import android.app.Activity
import android.appwidget.AppWidgetHost
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProviderInfo
import android.content.ComponentName
import android.os.Bundle
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import cn.vectory.calwidget.R

/**
 * 仅 debug 构建的挂件画廊：用平台 [AppWidgetHost]（与桌面启动器相同的绑定与渲染通道）把 5 个挂件同屏渲染，
 * 供模拟器回归 RemoteViews 的渲染、列表填充与点击跳转，无需在启动器里手工拖拽。
 *
 * 启动前先授权绑定：`adb -s emulator-5554 shell appwidget grantbind --package cn.vectory.calwidget.debug`。
 */
class WidgetGalleryActivity : Activity() {

    private companion object {
        const val HOST_ID = 4202

        /** 挂件提供者 → 列表控件 id（无列表的头部区域不通知）。 */
        val PROVIDERS = listOf(
            Widget2x2Receiver::class.java,
            Widget4x2Receiver::class.java,
            TodoWidget2x2Receiver::class.java,
            TodoWidget4x2Receiver::class.java,
            FusionWidget4x2Receiver::class.java,
        )
    }

    private lateinit var host: AppWidgetHost
    private lateinit var manager: AppWidgetManager
    private lateinit var gallery: LinearLayout
    private val widgetIds = mutableListOf<Int>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        manager = AppWidgetManager.getInstance(this)
        host = AppWidgetHost(this, HOST_ID)
        host.startListening()
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(
            Button(this).apply {
                text = "重新绑定并刷新全部挂件"
                setOnClickListener { rebuild() }
            },
        )
        gallery = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(
            ScrollView(this).apply { addView(gallery) },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f),
        )
        setContentView(root)
        rebuild()
    }

    override fun onDestroy() {
        host.stopListening()
        super.onDestroy()
    }

    private fun rebuild() {
        gallery.removeAllViews()
        widgetIds.forEach { host.deleteAppWidgetId(it) }
        widgetIds.clear()
        PROVIDERS.forEachIndexed { index, provider ->
            val component = ComponentName(this, provider)
            val providerInfo: AppWidgetProviderInfo = manager.installedProviders.firstOrNull { it.provider == component } ?: return@forEachIndexed
            val id = host.allocateAppWidgetId()
            val bound = manager.bindAppWidgetIdIfAllowed(id, component)
            widgetIds += id
            gallery.addView(
                TextView(this).apply {
                    text = getString(
                        R.string.widget_gallery_info,
                        index + 1, providerInfo.loadLabel(packageManager), id, bound,
                        providerInfo.minWidth, providerInfo.minHeight, providerInfo.resizeMode, providerInfo.initialLayout,
                    )
                    textSize = 12f
                    setPadding(4, 16, 4, 4)
                },
            )
            val view = host.createView(this, id, providerInfo)
            view.setPadding(0, 0, 0, 0)
            gallery.addView(
                view,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, providerInfo.minHeight.coerceAtLeast(1)),
            )
        }
    }
}
