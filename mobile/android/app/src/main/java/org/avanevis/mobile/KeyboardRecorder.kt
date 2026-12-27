package org.avanevis.mobile

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.os.SystemClock
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.widget.LinearLayout
import kotlin.math.min
import kotlin.math.sqrt

/** The parent owns a mic gesture even when the first touch replaces the toolbar. */
@SuppressLint("ViewConstructor") // Created by the IME with a gesture callback, never inflated.
internal class KeyboardSurface(context: Context, private val press: (String) -> Unit) : LinearLayout(context) {
    var microphone: View? = null
    var directStart = false
    private var pointer = -1
    private var originX = 0f
    private var started = 0L
    private var resolved = false
    private val bounds = Rect()

    fun resetGesture() { pointer = -1 }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            pointer = -1
            val mic = microphone
            if (directStart && mic != null && mic.isShown && mic.getGlobalVisibleRect(bounds)) {
                val position = IntArray(2)
                mic.getLocationOnScreen(position)
                if (event.rawX >= position[0] && event.rawX < position[0] + mic.width &&
                    event.rawY >= position[1] && event.rawY < position[1] + mic.height) {
                    pointer = event.getPointerId(0)
                    originX = event.rawX
                    started = event.eventTime
                    resolved = false
                    mic.performClick()
                    return true
                }
            }
        }
        if (pointer == -1) return super.dispatchTouchEvent(event)
        if (event.actionMasked == MotionEvent.ACTION_CANCEL) {
            pointer = -1
            if (!resolved) press("#close")
            return true
        }
        val index = event.findPointerIndex(pointer)
        if (!resolved && index >= 0) {
            val dx = (originX - (event.rawX + event.getX(index) - event.x)) / resources.displayMetrics.density
            if (dx >= 68f) {
                resolved = true
                press("#cancel")
            }
        }
        when (event.actionMasked) {
            MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP -> if (event.actionIndex == index) {
                if (!resolved && event.eventTime - started >= 450L) press("#stop")
                pointer = -1
            }
        }
        return true
    }
}

/** Fixed-height strip. Clock and waveform are driven by frames actually read, excluding pauses. */
@SuppressLint("ViewConstructor")
internal class KeyboardRecorder(
    context: Context, private val style: MobileStyle, private val press: (String) -> Unit
) : LinearLayout(context) {
    private var job: LiveCapture? = null
    private var dark = false
    private var ink = 0
    private var base = 0
    private var accent = 0
    private var previousSamples = 0L
    private var action: LiveCapture.Action? = null
    private val samples = FloatArray(72)
    private val playTriangle = android.graphics.Path().apply {
        moveTo(-4.5f, -7f)
        lineTo(7f, 0f)
        lineTo(-4.5f, 7f)
        close()
    }
    private var head = 0
    private val meter = Meter()
    private val close = Action("#close")
    private val cancel = Action("#cancel")
    private val pause = Action("#pause")
    private val stop = Action("#stop")

    init {
        gravity = Gravity.CENTER
        orientation = HORIZONTAL
        layoutDirection = LAYOUT_DIRECTION_LTR
        visibility = GONE
        for (child in listOf(close, meter, cancel, pause, stop)) {
            addView(child, LayoutParams(0, -1, if (child === meter) 3.45f else 1f))
        }
    }

    private val tick = object : Runnable {
        override fun run() {
            val active = job ?: return
            if (active.action != action) refresh()
            val n = active.samplesRead
            if (n != previousSamples || action == LiveCapture.Action.RECORD) {
                head = (head + 1) % samples.size
                samples[head] = if (n == previousSamples) 0f else sqrt(active.peak / 32768f).coerceIn(0f, 1f)
                previousSamples = n
            }
            meter.invalidate()
            if (action == LiveCapture.Action.RECORD || action == LiveCapture.Action.SAVE) postDelayed(this, 90)
        }
    }

    fun show(capture: LiveCapture, night: Boolean) {
        removeCallbacks(tick)
        if (job !== capture) {
            samples.fill(0f)
            head = 0
            previousSamples = 0L
        }
        job = capture
        dark = night
        ink = if (dark) 0xffeff2f5.toInt() else 0xff222a31.toInt()
        base = if (dark) 0xff2e3439.toInt() else 0xffdce4ed.toInt()
        accent = if (dark) 0xff60e3bd.toInt() else 0xff007958.toInt()
        visibility = VISIBLE
        refresh()
        tick.run()
    }

    fun hide() {
        removeCallbacks(tick)
        visibility = GONE
        job = null
    }

    private fun refresh() {
        action = job?.action
        val paused = action == LiveCapture.Action.PAUSE
        val saving = action == LiveCapture.Action.SAVE
        close.bind(if (job?.keyboard?.archive == true) "بستن و ذخیره در تاریخچه" else "بستن", !saving)
        cancel.bind("حذف گفتار با تأیید", !saving)
        pause.bind(if (paused) "ادامهٔ گفتار" else "مکث", !saving)
        stop.bind("پایان گفتار و درج متن", !saving)
        meter.contentDescription = tr(when {
            saving -> "در حال تکمیل متن"
            paused -> "مکث"
            else -> "دریافت صدا"
        })
    }

    private inner class Action(private val code: String) : View(this@KeyboardRecorder.context) {
        val pen = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
            strokeWidth = 1.8f
        }
        init {
            background = style.touch(0, 20)
            setOnClickListener { press(code) }
        }
        fun bind(name: String, enabled: Boolean) {
            contentDescription = tr(name)
            isEnabled = enabled
            alpha = if (enabled) 1f else .38f
            invalidate()
        }
        override fun getAccessibilityClassName() = android.widget.Button::class.java.name
        override fun onDraw(canvas: Canvas) {
            val d = min(resources.displayMetrics.density, min(width, height) / 38f)
            val chosen = code == "#stop"
            canvas.save()
            canvas.translate(width / 2f, height / 2f)
            canvas.scale(d, d)
            pen.style = Paint.Style.FILL
            pen.color = if (chosen) accent else base
            canvas.drawCircle(0f, 0f, if (code == "#stop") 17f else 15f, pen)
            pen.color = when {
                chosen -> if (dark) 0xff003c2f.toInt() else 0xffffffff.toInt()
                code == "#cancel" -> if (dark) 0xffff969b.toInt() else 0xffb12233.toInt()
                else -> ink
            }
            pen.style = Paint.Style.STROKE
            when (code) {
                "#close" -> {
                    canvas.drawLine(-5f, -5f, 5f, 5f, pen)
                    canvas.drawLine(-5f, 5f, 5f, -5f, pen)
                }
                "#cancel" -> {
                    canvas.drawLine(-7f, -5f, 7f, -5f, pen)
                    canvas.drawLine(-2f, -8f, 2f, -8f, pen)
                    canvas.drawRoundRect(-5f, -5f, 5f, 8f, 2f, 2f, pen)
                    canvas.drawLine(-1.6f, -1.5f, -1.6f, 4f, pen)
                    canvas.drawLine(1.6f, -1.5f, 1.6f, 4f, pen)
                }
                "#pause" -> {
                    pen.style = Paint.Style.FILL
                    if (action == LiveCapture.Action.PAUSE) {
                        canvas.drawPath(playTriangle, pen)
                    } else {
                        canvas.drawRoundRect(-5f, -6.5f, -1.4f, 6.5f, 1f, 1f, pen)
                        canvas.drawRoundRect(1.4f, -6.5f, 5f, 6.5f, 1f, 1f, pen)
                    }
                }
                "#stop" -> {
                    pen.style = Paint.Style.FILL
                    canvas.drawRoundRect(-6f, -6f, 6f, 6f, 2f, 2f, pen)
                }
            }
            canvas.restore()
        }
    }

    private inner class Meter : View(this@KeyboardRecorder.context) {
        private val pen = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = android.graphics.Typeface.MONOSPACE
            strokeCap = Paint.Cap.ROUND
        }
        private var seconds = -1L
        private var label = ""
        override fun onDraw(canvas: Canvas) {
            val active = job ?: return
            val current = active.samplesRead / AudioDecoder.SAMPLE_RATE
            if (seconds != current) {
                seconds = current
                label = (seconds / 60).toString().padStart(2, '0') + ":" + (seconds % 60).toString().padStart(2, '0')
            }
            val d = min(resources.displayMetrics.density, height / 34f)
            val y = height / 2f
            val saving = action == LiveCapture.Action.SAVE
            pen.color = when {
                saving || active.samplesRead == 0L -> accent
                action == LiveCapture.Action.PAUSE -> 0xffecad44.toInt()
                else -> 0xfff34860.toInt()
            }
            if (saving || active.samplesRead == 0L) {
                pen.style = Paint.Style.STROKE
                pen.strokeWidth = d * 1.8f
                canvas.drawArc(2*d, y-4*d, 10*d, y+4*d, (SystemClock.uptimeMillis() % 960) * .375f, 256f, false, pen)
            } else {
                pen.style = Paint.Style.FILL
                canvas.drawCircle(6*d, y, d*3.4f, pen)
            }
            pen.style = Paint.Style.FILL
            pen.textSize = min(14f * d, (width - 15*d).coerceAtLeast(1f) / (.63f * label.length))
            pen.color = ink
            canvas.drawText(label, 14*d, y - (pen.ascent() + pen.descent()) / 2, pen)
            val x = 20*d + pen.measureText(label)
            val count = ((width - x - d) / (3.4f * d)).toInt().coerceIn(0, samples.size)
            pen.strokeWidth = 2*d
            pen.color = accent
            for (i in 0 until count) {
                val h = d * (1f + 10 * samples[(head + samples.size - i) % samples.size])
                val at = x + (count - 1 - i) * 3.4f * d
                canvas.drawLine(at, y-h, at, y+h, pen)
            }
        }
    }
}
