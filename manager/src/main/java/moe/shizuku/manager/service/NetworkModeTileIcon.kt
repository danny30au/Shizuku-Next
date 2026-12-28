package moe.shizuku.manager.service

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.drawable.Icon
import android.util.LruCache

/**
 * A simple text icon for the network mode tile.
 *
 * The tile shows a short mode tag ("4G", "5G", "P5G") so the shade says the mode even when the
 * label is cut short. The target SIM is in the tile subtitle rather than in the icon. The idea of
 * a text icon comes from NetToggle by Dhangofa (https://github.com/Dhangofa/NetToggle); this
 * drawing code is a separate implementation for Shizuku Next.
 */
object NetworkModeTileIcon {

    private const val MAX_CACHE_ENTRIES = 8
    private val cacheDelegate = lazy { LruCache<String, Icon>(MAX_CACHE_ENTRIES) }
    private val cache: LruCache<String, Icon>
        get() = cacheDelegate.value
    private const val CANVAS_SIZE = 192
    private const val MAX_TEXT_WIDTH = 156f
    private const val START_TEXT_SIZE = 104f

    private val mediumTypeface by lazy { Typeface.create("sans-serif-medium", Typeface.NORMAL) }
    private val underlinePaint by lazy {
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            strokeWidth = 10f
            strokeCap = Paint.Cap.ROUND
        }
    }

    fun get(text: String): Icon = cache.get(text) ?: create(text).also { cache.put(text, it) }

    fun clearCache() {
        if (cacheDelegate.isInitialized()) {
            cacheDelegate.value.evictAll()
        }
    }

    private fun create(text: String): Icon {
        val bitmap = Bitmap.createBitmap(CANVAS_SIZE, CANVAS_SIZE, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)

        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            typeface = mediumTypeface
            textAlign = Paint.Align.CENTER
            textSize = START_TEXT_SIZE
        }
        val measured = paint.measureText(text)
        if (measured > MAX_TEXT_WIDTH) {
            paint.textSize = START_TEXT_SIZE * (MAX_TEXT_WIDTH / measured)
        }
        val metrics = paint.fontMetrics
        val baseline = CANVAS_SIZE / 2f - (metrics.ascent + metrics.descent) / 2f
        canvas.drawText(text, CANVAS_SIZE / 2f, baseline, paint)

        val halfBar = 34f
        val barY = CANVAS_SIZE * 0.84f
        canvas.drawLine(
            CANVAS_SIZE / 2f - halfBar,
            barY,
            CANVAS_SIZE / 2f + halfBar,
            barY,
            underlinePaint
        )
        bitmap.prepareToDraw()
        return Icon.createWithBitmap(bitmap)
    }
}
