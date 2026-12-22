package cn.vectory.calwidget.widget

import android.graphics.Color
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.RemoteViews
import android.widget.TextView
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cn.vectory.calwidget.R
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class WidgetLayoutTest {
    @Test fun sharedHeaderCentersAddIconAcrossWidths() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        instrumentation.runOnMainSync {
            val density = context.resources.displayMetrics.density
            val frames = listOf(R.layout.widget_agenda, R.layout.widget_todo_frame,
                R.layout.widget_fusion_frame, R.layout.widget_agenda_no_account)
            for (dp in listOf(148, 324)) {
                val centers = frames.map { layout ->
                    val root = RemoteViews(context.packageName, layout).apply {
                        setTextViewText(R.id.widget_title, "待办事项")
                        setViewVisibility(R.id.widget_overdue_badge, View.VISIBLE)
                        setTextViewText(R.id.widget_overdue_badge, "逾期 3")
                    }.apply(context, FrameLayout(context))
                    fun exact(value: Int) = View.MeasureSpec.makeMeasureSpec((value * density).toInt(), View.MeasureSpec.EXACTLY)
                    root.measure(exact(dp), exact(146))
                    root.layout(0, 0, root.measuredWidth, root.measuredHeight)
                    val title = root.findViewById<TextView>(R.id.widget_title)
                    val add = root.findViewById<FrameLayout>(R.id.widget_add)
                    val icon = add.getChildAt(0) as ImageView
                    assertNotNull(icon.drawable)
                    assertTrue(title.width > 0)
                    assertTrue(add.width >= (26 * density).toInt())
                    val center = add.top + icon.top + icon.height / 2f
                    assertEquals(title.top + title.height / 2f, center, 1f)
                    add.right to center
                }
                assertEquals(1, centers.distinct().size)
            }
        }
    }

    @Test fun todoHasHollowSquareAndEventHasSolidDot() {
        val markers = WidgetMarkers(InstrumentationRegistry.getInstrumentation().targetContext)
        val event = markers.bitmap(0xff3366ffL, false)
        val center = event.width / 2
        assertEquals(255, Color.alpha(event.getPixel(center, center)))
        for (priority in listOf(false, true)) {
            val todo = markers.bitmap(0xff3366ffL, true, priority)
            assertEquals(0, Color.alpha(todo.getPixel(center, center)))
            val edge = todo.width / 7
            assertTrue(Color.alpha(todo.getPixel(edge, edge)) > 0)
            assertEquals(0, Color.alpha(event.getPixel(edge, edge)))
        }
    }
}
