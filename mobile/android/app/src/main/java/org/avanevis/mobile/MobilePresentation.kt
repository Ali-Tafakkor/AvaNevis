package org.avanevis.mobile

import android.animation.ValueAnimator
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Build
import android.os.SystemClock
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.PI
import kotlin.math.roundToInt
import kotlin.math.sin

internal object MobileColors {
    val background = 0xff081a23.toInt()
    val panel = 0xff102934.toInt()
    val raised = 0xff15343e.toInt()
    val border = 0xff31505a.toInt()
    val text = 0xfff0f0ea.toInt()
    val muted = 0xffb8cec6.toInt()
    val mint = 0xff8ad9cb.toInt()
    val green = 0xff0e4d55.toInt()
    val deepGreen = 0xff07363c.toInt()
    val warning = 0xffffce9e.toInt()
}

internal enum class ButtonStyle { PRIMARY, SECONDARY, PLAIN }

internal enum class MobileIcon {
    ADD, FILE, MIC, QUEUE, HISTORY, SETTINGS, PLAY, STOP, UP, DOWN, DELETE, BACK, COPY, SHARE, EDIT
}

internal class MobileStyle(private val context: Context) {
    private val regular = context.resources.getFont(R.font.vazirmatn)
    private val bold = if (Build.VERSION.SDK_INT >= 28) {
        Typeface.create(regular, 700, false)
    } else {
        Typeface.create(regular, Typeface.BOLD)
    }

    fun dp(value: Int): Int = (value * context.resources.displayMetrics.density).roundToInt()

    fun face(emphasis: Boolean = false): Typeface = if (emphasis) bold else regular

    fun column(): LinearLayout = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        layoutDirection = View.LAYOUT_DIRECTION_RTL
    }

    fun row(): LinearLayout = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        layoutDirection = View.LAYOUT_DIRECTION_RTL
    }

    fun shape(color: Int, radius: Int, outline: Int? = null): GradientDrawable = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(radius).toFloat()
        outline?.let { setStroke(dp(1), it) }
    }

    fun touch(color: Int, radius: Int, outline: Int? = null): Drawable = RippleDrawable(
        ColorStateList.valueOf(0x33b8cec6), shape(color, radius, outline), shape(Color.WHITE, radius)
    )

    fun text(value: CharSequence, size: Int, color: Int = MobileColors.text, emphasis: Boolean = false): TextView =
        TextView(context).apply {
            text = value
            textSize = size.toFloat()
            setTextColor(color)
            typeface = face(emphasis)
            gravity = Gravity.START or Gravity.CENTER_VERTICAL
            textDirection = View.TEXT_DIRECTION_FIRST_STRONG
            setLineSpacing(dp(2).toFloat(), 1f)
        }

    fun button(
        label: String,
        style: ButtonStyle = ButtonStyle.SECONDARY,
        icon: MobileIcon? = null,
        enabled: Boolean = true,
        onClick: () -> Unit
    ): Button {
        val color = when (style) {
            ButtonStyle.PRIMARY -> MobileColors.mint
            ButtonStyle.SECONDARY -> MobileColors.raised
            ButtonStyle.PLAIN -> Color.TRANSPARENT
        }
        val ink = if (style == ButtonStyle.PRIMARY) MobileColors.background else MobileColors.text
        return Button(context).apply {
            text = label
            setAllCaps(false)
            textSize = 14f
            setTextColor(ink)
            typeface = face(true)
            gravity = Gravity.CENTER
            minimumWidth = 0
            minWidth = 0
            minimumHeight = dp(48)
            minHeight = dp(48)
            setPaddingRelative(dp(12), dp(7), dp(12), dp(7))
            background = touch(color, 15, if (style == ButtonStyle.SECONDARY) MobileColors.border else null)
            stateListAnimator = null
            icon?.let {
                setCompoundDrawablesRelativeWithIntrinsicBounds(glyph(it, ink), null, null, null)
                compoundDrawablePadding = dp(7)
            }
            isEnabled = enabled
            alpha = if (enabled) 1f else .48f
            setOnClickListener { onClick() }
        }
    }

    fun glyph(icon: MobileIcon, color: Int, size: Int = 20): Drawable = LineIcon(icon, color, dp(size))

    fun iconButton(icon: MobileIcon, label: String, enabled: Boolean = true, onClick: () -> Unit): Button =
        button("", ButtonStyle.PLAIN, enabled = enabled, onClick = onClick).apply {
            contentDescription = label
            setCompoundDrawablesRelativeWithIntrinsicBounds(glyph(icon, MobileColors.muted), null, null, null)
            setPaddingRelative(dp(14), 0, dp(14), 0)
            layoutParams = LinearLayout.LayoutParams(dp(48), dp(48))
        }

    fun card(outerColor: Int = MobileColors.panel): LinearLayout = column().apply {
        background = shape(outerColor, 22, MobileColors.border)
        setPadding(dp(16), dp(14), dp(16), dp(14))
    }

    fun status(label: String, color: Int = MobileColors.mint): TextView = text(label, 12, color, true).apply {
        selfCenter()
        background = shape(MobileColors.deepGreen, 14)
    }

    private fun TextView.selfCenter() {
        gravity = Gravity.CENTER
        setPadding(dp(9), dp(2), dp(9), dp(2))
    }

    fun LinearLayout.space(height: Int) = addView(View(context), LinearLayout.LayoutParams(1, dp(height)))
}

private class LineIcon(private val icon: MobileIcon, color: Int, private val size: Int) : Drawable() {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        this.color = color
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        strokeWidth = 1.7f
        style = Paint.Style.STROKE
    }
    private val path = Path()

    override fun draw(canvas: Canvas) {
        canvas.save()
        canvas.translate(bounds.left.toFloat(), bounds.top.toFloat())
        canvas.scale(bounds.width() / 24f, bounds.height() / 24f)
        fun line(x1: Float, y1: Float, x2: Float, y2: Float) = canvas.drawLine(x1, y1, x2, y2, paint)
        fun poly(vararg points: Float) {
            path.rewind()
            path.moveTo(points[0], points[1])
            for (index in 2 until points.size step 2) path.lineTo(points[index], points[index + 1])
            canvas.drawPath(path, paint)
        }
        fun rect(left: Float, top: Float, right: Float, bottom: Float, radius: Float = 2f) =
            canvas.drawRoundRect(left, top, right, bottom, radius, radius, paint)
        when (icon) {
            MobileIcon.ADD -> {
                line(5f, 12f, 19f, 12f); line(12f, 5f, 12f, 19f)
            }
            MobileIcon.FILE -> {
                poly(5f, 5f, 5f, 20f, 19f, 20f, 19f, 9f, 15f, 4f, 5f, 4f, 5f, 5f)
                poly(15f, 4f, 15f, 9f, 19f, 9f); line(8f, 13f, 16f, 13f); line(8f, 16.5f, 14f, 16.5f)
            }
            MobileIcon.MIC -> {
                rect(9f, 3f, 15f, 14f, 3f)
                canvas.drawArc(6f, 6f, 18f, 17f, 0f, 180f, false, paint)
                line(12f, 17f, 12f, 21f); line(9f, 21f, 15f, 21f)
            }
            MobileIcon.QUEUE -> {
                line(4f, 6f, 20f, 6f); line(4f, 12f, 20f, 12f); line(4f, 18f, 15f, 18f)
            }
            MobileIcon.HISTORY -> {
                canvas.drawArc(4f, 4f, 20f, 20f, 196f, 316f, false, paint)
                poly(4f, 5f, 4f, 11f, 9f, 11f); poly(12f, 8f, 12f, 12f, 15f, 14f)
            }
            MobileIcon.SETTINGS -> {
                line(5f, 6f, 12f, 6f); line(16f, 6f, 19f, 6f); canvas.drawCircle(14f, 6f, 2f, paint)
                line(5f, 12f, 7f, 12f); line(11f, 12f, 19f, 12f); canvas.drawCircle(9f, 12f, 2f, paint)
                line(5f, 18f, 13f, 18f); line(17f, 18f, 19f, 18f); canvas.drawCircle(15f, 18f, 2f, paint)
            }
            MobileIcon.PLAY -> poly(8f, 5f, 19f, 12f, 8f, 19f, 8f, 5f)
            MobileIcon.STOP -> rect(6f, 6f, 18f, 18f, 2f)
            MobileIcon.UP -> poly(6f, 14f, 12f, 8f, 18f, 14f)
            MobileIcon.DOWN -> poly(6f, 10f, 12f, 16f, 18f, 10f)
            MobileIcon.DELETE -> {
                line(4f, 6f, 20f, 6f); poly(9f, 6f, 9f, 4f, 15f, 4f, 15f, 6f)
                poly(6f, 6f, 7f, 20f, 17f, 20f, 18f, 6f)
                line(10f, 10f, 10f, 16f); line(14f, 10f, 14f, 16f)
            }
            MobileIcon.BACK -> poly(9f, 5f, 16f, 12f, 9f, 19f)
            MobileIcon.COPY -> {
                rect(8f, 8f, 19f, 20f); poly(5f, 16f, 5f, 4f, 16f, 4f)
            }
            MobileIcon.SHARE -> {
                canvas.drawCircle(6f, 12f, 2.2f, paint); canvas.drawCircle(17f, 5f, 2.2f, paint)
                canvas.drawCircle(17f, 19f, 2.2f, paint); line(8f, 11f, 15f, 6f); line(8f, 13f, 15f, 18f)
            }
            MobileIcon.EDIT -> poly(4f, 20f, 8f, 19f, 20f, 7f, 17f, 4f, 5f, 16f, 4f, 20f)
        }
        canvas.restore()
    }

    override fun getIntrinsicWidth(): Int = size
    override fun getIntrinsicHeight(): Int = size
    override fun setAlpha(alpha: Int) { paint.alpha = alpha }
    override fun setColorFilter(colorFilter: ColorFilter?) { paint.colorFilter = colorFilter }

    @Suppress("DEPRECATION")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}

internal class AvaWave(context: Context, private val enabled: Boolean, private val onSlow: () -> Unit) : View(context) {
    private val path = Path()
    private val visible = Rect()
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = context.resources.displayMetrics.density
    }
    private var speed = 1f
    private var phase = 0.0
    private var lastFrame = 0L
    private var delayedFrames = 0
    private var slow = false
    private val power = context.getSystemService(android.os.PowerManager::class.java)
    var processing = false

    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    override fun onDraw(canvas: Canvas) {
        val animate = enabled && !slow && !power.isPowerSaveMode && ValueAnimator.areAnimatorsEnabled() && isShown && windowVisibility == VISIBLE &&
            hasWindowFocus() && getGlobalVisibleRect(visible)
        if (animate) {
            val now = SystemClock.uptimeMillis()
            if (lastFrame != 0L && now - lastFrame > 70L) delayedFrames++ else delayedFrames = 0
            if (delayedFrames >= 10) {
                slow = true
                onSlow()
            }
            val elapsed = if (lastFrame == 0L) 0f else (now - lastFrame).coerceAtMost(80L) / 1000f
            val target = if (processing) 3.7f else 1f
            val rate = if (processing) 2.7f else 1.35f
            speed = if (target > speed) (speed + rate * elapsed).coerceAtMost(target)
                else (speed - rate * elapsed).coerceAtLeast(target)
            phase = (phase + elapsed * speed * .72) % (2 * PI)
            lastFrame = now
            postInvalidateDelayed(32)
        } else {
            lastFrame = 0L
        }

        val baseline = height * .59f
        for (index in 0..6) {
            val spacing = height * (.073f + index * .011f)
            paint.color = when {
                index == 0 -> 0xc28ad9cb.toInt()
                index <= 2 -> 0x785fa69b
                else -> 0x455fa69b
            }
            path.rewind()
            for (segment in 0..48) {
                val fraction = segment / 48.0
                val envelope = sin(fraction * PI).coerceAtLeast(.12)
                val rhythm = sin(fraction * 12.5 + phase + index * .43) * 1.7 +
                    sin(fraction * 22 + phase * .72 + index * .20) * .55
                val x = fraction.toFloat() * width
                val y = baseline + (spacing * envelope * rhythm).toFloat() + (index - 2) * height * .027f
                if (segment == 0) path.moveTo(x, y) else path.lineTo(x, y)
            }
            canvas.drawPath(path, paint)
        }
    }

    override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
        super.onWindowFocusChanged(hasWindowFocus)
        if (hasWindowFocus) invalidate()
    }
}
