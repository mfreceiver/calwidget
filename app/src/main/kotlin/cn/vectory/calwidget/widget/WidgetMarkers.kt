package cn.vectory.calwidget.widget

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.util.LruCache
import androidx.core.graphics.createBitmap

/** Shared decorative markers; interaction remains on the entire row. */
internal class WidgetMarkers(private val context: Context) {
    private data class Key(val px: Int, val color: Long, val todo: Boolean, val emphasized: Boolean)
    private val cache = LruCache<Key, Bitmap>(48)

    @Synchronized
    fun bitmap(color: Long, todo: Boolean, emphasized: Boolean = false): Bitmap {
        val density = context.resources.displayMetrics.density
        val px = (12f * density).toInt().coerceAtLeast(12)
        val key = Key(px, color, todo, emphasized)
        cache.get(key)?.let { return it }
        val bitmap = createBitmap(px, px, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { this.color = color.toInt() }
        if (todo) {
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = (if (emphasized) 2f else 1.4f) * density
            val inset = paint.strokeWidth / 2f + density
            canvas.drawRoundRect(inset, inset, px - inset, px - inset, density, density, paint)
        } else {
            paint.style = Paint.Style.FILL
            canvas.drawCircle(px / 2f, px / 2f, 3.5f * density, paint)
        }
        cache.put(key, bitmap)
        return bitmap
    }

    fun clear() = cache.evictAll()
}
