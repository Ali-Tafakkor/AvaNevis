package org.avanevis.mobile

import android.content.res.Resources
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.ComposeShader
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.PorterDuff
import android.graphics.Rect
import android.graphics.Shader
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable

/** One backdrop for the whole window. The cards scroll independently of the artwork. */
internal class GardenBackground(resources: Resources, light: Boolean) : Drawable() {
    private val art = (resources.getDrawable(
        if (light) R.drawable.garden_light else R.drawable.garden_dark, null
    ) as BitmapDrawable).bitmap
    private val start = Paint(Paint.FILTER_BITMAP_FLAG)
    private val end = Paint(Paint.FILTER_BITMAP_FLAG)
    private val veil = Paint().apply { color = if (light) 0x46effafa else 0x31081a23 }
    private val header = Paint().apply {
        val tint = if (light) 0xc3e8fafa.toInt() else 0x88081a23.toInt()
        shader = LinearGradient(0f, 0f, 0f, 108f * resources.displayMetrics.density,
            tint, tint and 0xffffff, Shader.TileMode.CLAMP)
    }
    private var width = 0f
    private var height = 0f

    override fun onBoundsChange(bounds: Rect) {
        width = minOf(bounds.width(), bounds.height()).toFloat()
        height = maxOf(bounds.width(), bounds.height()).toFloat()
        if (width <= 0f) return
        val scale = maxOf(width / art.width, height / art.height)
        val overflow = (art.height * scale - height).coerceAtLeast(0f)
        val left = (width - art.width * scale) / 2f
        fun image(top: Float) = BitmapShader(art, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP).apply {
            setLocalMatrix(Matrix().apply {
                setScale(scale, scale)
                postTranslate(left, top)
            })
        }
        // A centre crop on a tablet would discard both corner blossoms. Keep the
        // ends at natural proportions and blend only across the quiet middle.
        val trim = minOf(overflow / 2f, height * .045f)
        start.shader = image(-trim)
        end.shader = if (overflow <= 2f * trim) null else ComposeShader(
            image(trim - overflow),
            LinearGradient(0f, .34f * height, 0f, .66f * height,
                Color.TRANSPARENT, Color.BLACK, Shader.TileMode.CLAMP),
            PorterDuff.Mode.DST_IN
        )
    }

    override fun draw(canvas: Canvas) {
        if (width <= 0f) return
        val save = canvas.save()
        canvas.translate(bounds.left.toFloat(), bounds.top.toFloat())
        if (bounds.width() > bounds.height()) {
            canvas.translate(height, 0f)
            canvas.rotate(90f)
        }
        canvas.drawRect(0f, 0f, width, height, start)
        if (end.shader != null) canvas.drawRect(0f, 0f, width, height, end)
        canvas.drawRect(0f, 0f, width, height, veil)
        canvas.restoreToCount(save)
        canvas.drawRect(bounds, header)
    }

    override fun setAlpha(alpha: Int) {
        start.alpha = alpha
        end.alpha = alpha
        header.alpha = alpha
        veil.alpha = initialAlpha * alpha / 255
        invalidateSelf()
    }

    private val initialAlpha = veil.alpha
    override fun setColorFilter(filter: ColorFilter?) {
        start.colorFilter = filter
        end.colorFilter = filter
        invalidateSelf()
    }

    @Deprecated("Deprecated in Android")
    override fun getOpacity() = PixelFormat.TRANSLUCENT
}
