package org.avanevis.mobile

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Build
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.PI
import kotlin.math.roundToInt
import kotlin.math.sin

internal object MobileColors {
    fun surface(color: Int) = (color and 0x00ffffff) or 0xda000000.toInt()
    val background get() = if (UiPrefs.light) 0xffeaf1f5.toInt() else 0xff081a23.toInt()
    val panel get() = if (UiPrefs.light) 0xffffffff.toInt() else 0xff102934.toInt()
    val raised get() = if (UiPrefs.light) 0xffe1eff1.toInt() else 0xff15343e.toInt()
    val border get() = if (UiPrefs.light) 0xffacc4cc.toInt() else 0xff31505a.toInt()
    val text get() = if (UiPrefs.light) 0xff102f3c.toInt() else 0xfff0f0ea.toInt()
    val muted get() = if (UiPrefs.light) 0xff405d69.toInt() else 0xffb8cec6.toInt()
    val mint get() = if (UiPrefs.light) 0xff00685f.toInt() else 0xff8ad9cb.toInt()
    val green get() = if (UiPrefs.light) 0xffc4e9e2.toInt() else 0xff0e4d55.toInt()
    val deepGreen get() = if (UiPrefs.light) 0xffd0f0ea.toInt() else 0xff07363c.toInt()
    val warning get() = if (UiPrefs.light) 0xff963817.toInt() else 0xffffce9e.toInt()
}

internal enum class ButtonStyle { PRIMARY, SECONDARY, PLAIN, WARNING }

internal enum class MobileIcon {
    ADD, FILE, MIC, SPEAKER, QUEUE, HISTORY, SETTINGS, PLAY, PAUSE, STOP, UP, DOWN, DELETE, BACK, FORWARD, COPY, SHARE, EDIT, SEARCH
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
        layoutDirection = UiPrefs.direction
    }

    fun row(): LinearLayout = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        layoutDirection = UiPrefs.direction
    }

    /** Keep two or three actions side by side only while each word fits at the user's font size. */
    fun buttonRow(): LinearLayout = object : LinearLayout(context) {
        private val rows = mutableMapOf<View, LayoutParams>()
        private val columns = mutableMapOf<View, LayoutParams>()
        private var stackedWidth = 0

        init {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutDirection = UiPrefs.direction
            isBaselineAligned = false
        }

        override fun onViewAdded(child: View) {
            super.onViewAdded(child)
            rows[child] = child.layoutParams as LayoutParams
            columns[child] = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)
            stackedWidth = 0
        }

        override fun onViewRemoved(child: View) {
            rows.remove(child)
            columns.remove(child)
            stackedWidth = 0
            super.onViewRemoved(child)
        }

        private fun wordWouldSplit(button: Button): Boolean {
            val space = button.measuredWidth - button.compoundPaddingLeft - button.compoundPaddingRight
            if (space <= 0) return true
            val label = button.text
            var start = 0
            for (end in 0..label.length) {
                if (end < label.length && !label[end].isWhitespace()) continue
                if (end > start && button.paint.measureText(label, start, end) > space + 1) return true
                start = end + 1
            }
            return false
        }

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val width = MeasureSpec.getSize(widthMeasureSpec)
            if (orientation == VERTICAL && width > stackedWidth) {
                orientation = HORIZONTAL
                for (i in 0 until childCount) {
                    val child = getChildAt(i)
                    child.layoutParams = rows.getValue(child)
                }
            }
            super.onMeasure(widthMeasureSpec, heightMeasureSpec)
            if (orientation == VERTICAL || childCount < 2 || width == 0) return
            if ((0 until childCount).none { i ->
                val child = getChildAt(i)
                child is Button && wordWouldSplit(child)
            }) return
            stackedWidth = width
            orientation = VERTICAL
            for (index in 0 until childCount) {
                val child = getChildAt(index)
                val params = columns.getValue(child)
                params.topMargin = if (index > 0) dp(6) else 0
                child.layoutParams = params
            }
            super.onMeasure(widthMeasureSpec, heightMeasureSpec)
        }
    }

    fun shape(color: Int, radius: Int, outline: Int? = null): GradientDrawable = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(radius).toFloat()
        outline?.let { setStroke(dp(1), it) }
    }

    fun touch(color: Int, radius: Int, outline: Int? = null): Drawable = RippleDrawable(
        ColorStateList.valueOf(0x33b8cec6), shape(color, radius, outline), shape(Color.WHITE, radius)
    )

    fun text(value: CharSequence, size: Int, color: Int = MobileColors.text, emphasis: Boolean = false,
             literal: Boolean = false): TextView =
        TextView(context).apply {
            text = if (!literal && value is String) tr(value) else value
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
            ButtonStyle.WARNING -> MobileColors.warning
        }
        val ink = if (style == ButtonStyle.PRIMARY || style == ButtonStyle.WARNING) MobileColors.background else MobileColors.text
        return Button(context).apply {
            text = tr(label)
            textDirection = if (UiPrefs.language == "en") View.TEXT_DIRECTION_LTR else View.TEXT_DIRECTION_RTL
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

    fun editor(value: String = "", placeholder: String = "", lines: Int = 1): EditText =
        EditText(context).apply {
            if (lines == 1) setSingleLine()
            else {
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
                minLines = lines
                maxLines = (lines + 6).coerceAtMost(12)
            }
            typeface = face()
            textDirection = View.TEXT_DIRECTION_FIRST_STRONG
            gravity = Gravity.START or if (lines == 1) Gravity.CENTER_VERTICAL else Gravity.TOP
            setTextColor(MobileColors.text)
            setHintTextColor(MobileColors.muted)
            textSize = 15f
            setText(value)
            hint = tr(placeholder)
            background = shape(MobileColors.raised, 13, MobileColors.border)
            minHeight = dp(48)
            setPaddingRelative(dp(12), dp(10), dp(12), dp(10))
        }

    fun iconButton(icon: MobileIcon, label: String, enabled: Boolean = true, onClick: () -> Unit): Button =
        button("", ButtonStyle.PLAIN, enabled = enabled, onClick = onClick).apply {
            contentDescription = tr(label)
            setCompoundDrawablesRelativeWithIntrinsicBounds(glyph(icon, MobileColors.muted), null, null, null)
            setPaddingRelative(dp(14), 0, dp(14), 0)
            layoutParams = LinearLayout.LayoutParams(dp(48), dp(48))
        }

    fun card(outerColor: Int = MobileColors.panel): LinearLayout = column().apply {
        background = shape(MobileColors.surface(outerColor), 22, MobileColors.border)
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
            MobileIcon.SEARCH -> {
                canvas.drawCircle(10f, 10f, 6.5f, paint)
                line(15f, 15f, 21f, 21f)
            }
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
            MobileIcon.SPEAKER -> {
                poly(3f, 9f, 7f, 9f, 12f, 5f, 12f, 19f, 7f, 15f, 3f, 15f, 3f, 9f)
                canvas.drawArc(9f, 7f, 18f, 17f, -55f, 110f, false, paint)
                canvas.drawArc(6f, 4f, 22f, 20f, -50f, 100f, false, paint)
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
            MobileIcon.PAUSE -> { line(8f, 5f, 8f, 19f); line(16f, 5f, 16f, 19f) }
            MobileIcon.PLAY -> poly(8f, 5f, 19f, 12f, 8f, 19f, 8f, 5f)
            MobileIcon.STOP -> rect(6f, 6f, 18f, 18f, 2f)
            MobileIcon.UP -> poly(6f, 14f, 12f, 8f, 18f, 14f)
            MobileIcon.DOWN -> poly(6f, 10f, 12f, 16f, 18f, 10f)
            MobileIcon.DELETE -> {
                line(4f, 6f, 20f, 6f); poly(9f, 6f, 9f, 4f, 15f, 4f, 15f, 6f)
                poly(6f, 6f, 7f, 20f, 17f, 20f, 18f, 6f)
                line(10f, 10f, 10f, 16f); line(14f, 10f, 14f, 16f)
            }
            MobileIcon.BACK, MobileIcon.FORWARD -> if ((UiPrefs.language == "en") == (icon == MobileIcon.BACK)) poly(15f, 5f, 8f, 12f, 15f, 19f) else poly(9f, 5f, 16f, 12f, 9f, 19f)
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

internal class AvaWave(context: Context) : View(context) {
    private val path = Path()
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = context.resources.displayMetrics.density
    }

    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    override fun onDraw(canvas: Canvas) {
        val baseline = height * .59f
        for (index in 0..6) {
            val spacing = height * (.073f + index * .011f)
            paint.color = when {
                UiPrefs.light && index == 0 -> 0xb100685f.toInt()
                UiPrefs.light -> 0x4800685f
                index == 0 -> 0xc28ad9cb.toInt()
                index <= 2 -> 0x785fa69b
                else -> 0x455fa69b
            }
            path.rewind()
            for (segment in 0..48) {
                val fraction = segment / 48.0
                val envelope = sin(fraction * PI).coerceAtLeast(.12)
                val rhythm = sin(fraction * 12.5 + index * .43) * 1.7 +
                    sin(fraction * 22 + index * .20) * .55
                val x = fraction.toFloat() * width
                val y = baseline + (spacing * envelope * rhythm).toFloat() + (index - 2) * height * .027f
                if (segment == 0) path.moveTo(x, y) else path.lineTo(x, y)
            }
            canvas.drawPath(path, paint)
        }
    }

}

internal class RecordingMeter(context: Context, private val level: () -> Int) : View(context) {
    private val values = FloatArray(34)
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = MobileColors.mint }
    private val sample = object : Runnable {
        override fun run() {
            values.copyInto(values, 0, 1)
            values[values.lastIndex] = kotlin.math.sqrt(level().coerceIn(0, 32767) / 32767f)
            invalidate()
            postDelayed(this, 75)
        }
    }

    init { importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        post(sample)
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(sample)
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        val step = width.toFloat() / values.size
        val center = height / 2f
        for ((index, value) in values.withIndex()) {
            val length = (height * value * .44f).coerceAtLeast(1f)
            val x = index * step
            canvas.drawRoundRect(x, center - length, x + step * .58f, center + length, step / 3, step / 3, paint)
        }
    }
}
