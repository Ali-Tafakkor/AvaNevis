package org.avanevis.mobile

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.os.Bundle
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Button
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.roundToInt

/** Rows are in physical order, including for Persian. Each reusable key is a real
 * accessibility target. The parent owns touch tracking, so gaps accept taps too. */
@SuppressLint("ViewConstructor") // Created only by the input service, never inflated.
internal class KeyboardGrid(context: Context, private val press: (String) -> Unit) : ViewGroup(context) {
    var highContrast = false
    var languagePreview: ((Int) -> String)? = null
    var glideEnabled = false
    var onGlide: ((KeyboardGlideTrace) -> Unit)? = null
    var onGlidePreview: ((KeyboardGlideTrace?) -> Unit)? = null

    private val dp = resources.displayMetrics.density
    private val slop = ViewConfiguration.get(context).scaledTouchSlop
    // Let Android resolve the installed Arabic face, including OEM Naskh variants.
    // Matching the Persian script locale is important even when the phone UI is English.
    private val persian = java.util.Locale.forLanguageTag("fa")
    private val arabic = java.util.Locale.forLanguageTag("ar")
    private val scriptFace = Typeface.SERIF
    private val face = Typeface.SANS_SERIF
    private val inkBounds = android.graphics.Rect()
    private var lettersLeft = 0f
    private var lettersTop = 0f
    private var keyWidth = 1f
    private var keyHeight = 1f
    private var calculator = false
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER }
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val shape = Path()
    private var rows: List<List<TypingKey>> = emptyList()
    private var google = true
    private var displayLocale = ""
    private var mirrorArrows = false
    private var palette = googleLight
    private var rowHeight = 0
    private var vibrate = false
    private var preview = false
    private val bubble = KeyBubble()

    init {
        layoutDirection = LAYOUT_DIRECTION_LTR
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        isMotionEventSplittingEnabled = false
        setBackgroundColor(palette.surface)
    }

    fun display(rows: List<List<TypingKey>>, skin: KeyboardSkin, dark: Boolean, rowHeightDp: Int,
                vibrate: Boolean, preview: Boolean) {
        val sameHaptics = this.vibrate == vibrate
        this.vibrate = vibrate
        this.preview = preview
        val sameSkin = google == (skin == KeyboardSkin.GOOGLE)
        google = skin == KeyboardSkin.GOOGLE
        val colors = when {
            highContrast -> contrast
            google -> if (dark) googleDark else googleLight
            dark -> samsungDark
            else -> samsungLight
        }
        val height = (rowHeightDp * dp).roundToInt()
        if (sameSkin && sameHaptics && this.rows == rows && palette === colors && rowHeight == height &&
            displayLocale == UiPrefs.language) return
        displayLocale = UiPrefs.language
        // Auto-capitalisation may change during continuous deletion or cursor movement.
        val continuous = held?.takeIf { it.repeats() || draggingSpace }?.key?.code
        if (continuous == null) cancelTouches()
        this.rows = rows
        calculator = rows.firstOrNull()?.firstOrNull()?.operatorIndex == 0
        text.textLocale = if (rows.any { row -> row.any { it.code == "ي" } }) arabic else persian
        mirrorArrows = google && rows.lastOrNull()?.any { it.code == "#space" && it.label != "English" } == true
        rowHeight = height
        palette = colors
        setBackgroundColor(colors.surface)
        var index = 0
        for (row in rows) for (key in row) {
            val cell = if (index < childCount) getChildAt(index) as Cell else Cell().also { addView(it) }
            cell.bind(key)
            index++
        }
        if (childCount > index) removeViews(index, childCount - index)
        if (continuous != null && (held?.key?.code != continuous || held?.parent !== this)) cancelTouches()
        requestLayout()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val width = resolveSize(resources.displayMetrics.widthPixels, widthMeasureSpec)
        val height = resolveSize(rows.size * rowHeight, heightMeasureSpec)
        setMeasuredDimension(width, height)
        var index = 0
        val margin = min(width / 30, ((if (google) 2f else 5f) * dp).roundToInt())
        // A shorter fifth number row leaves the other keys room for their hints.
        val discount = if (!google && rows.size == 5) height / 40 else 0
        fun boundary(row: Int) = if (row == 0) 0 else row * (height + discount) / rows.size - discount
        for ((r, row) in rows.withIndex()) {
            val total = row.sumOf { if (it.operatorIndex == 3) 0.0 else it.weight.toDouble() }.coerceAtLeast(.01)
            val top = boundary(r)
            val bottom = boundary(r + 1)
            if (r == rows.size - 4) {
                keyWidth = ((width - 2 * margin) / total).toFloat().coerceAtLeast(1f)
                keyHeight = (bottom - top).coerceAtLeast(1).toFloat()
                lettersLeft = margin + keyWidth * .5f
                lettersTop = top + keyHeight * .5f
            }
            var weight = 0.0
            var left = margin
            for (key in row) {
                if (key.operatorIndex != 3) weight += key.weight
                val right = margin + ((width - 2 * margin) * weight / total).roundToInt()
                val cell = getChildAt(index++) as Cell
                val op = key.operatorIndex
                cell.xStart = if (op < 0) left else margin
                cell.yStart = if (op < 0) top else op * boundary(3) / 4
                val end = if (op < 0) bottom else (op + 1) * boundary(3) / 4
                cell.measure(MeasureSpec.makeMeasureSpec(right - cell.xStart, MeasureSpec.EXACTLY),
                    MeasureSpec.makeMeasureSpec(end - cell.yStart, MeasureSpec.EXACTLY))
                left = right
            }
        }
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        for (i in 0 until childCount) {
            val c = getChildAt(i) as Cell
            c.layout(c.xStart, c.yStart, c.xStart + c.measuredWidth, c.yStart + c.measuredHeight)
        }
    }

    private fun hit(x: Float, y: Float): Cell? {
        if (x < -slop || x > width + slop || y < -slop || y > height + slop) return null
        val yy = y.coerceIn(0f, (height - 1).coerceAtLeast(0).toFloat())
        var last: Cell? = null
        for (i in 0 until childCount) {
            val c = getChildAt(i) as Cell
            if (yy < c.top || yy >= c.bottom || c.key.code == "#spacer") continue
            // The four operators span three digit rows. The next operator may
            // start above the next digit row, so don't give its taps to a digit.
            if (calculator && c.key.operatorIndex == -1 && x < c.left && c.left > getChildAt(0).left) continue
            if (x < c.right) return c
            last = c
        }
        return last
    }

    private inner class Cell : View(this@KeyboardGrid.context) {
        lateinit var key: TypingKey
        var xStart = 0
        var yStart = 0
        var down = false
            set(value) {
                if (field == value) return
                field = value
                invalidate()
            }

        init {
            isSoundEffectsEnabled = false
            setOnClickListener { press(key.code) }
            setOnLongClickListener {
                val command = key.holdCommand ?: return@setOnLongClickListener false
                press(command)
                true
            }
        }

        fun bind(next: TypingKey) {
            key = next
            val spacer = next.code == "#spacer"
            isClickable = !spacer
            isLongClickable = next.holdCommand != null
            isHapticFeedbackEnabled = vibrate
            importantForAccessibility = if (spacer) IMPORTANT_FOR_ACCESSIBILITY_NO else IMPORTANT_FOR_ACCESSIBILITY_YES
            contentDescription = when {
                spacer -> null
                next.code == "#back" && UiPrefs.language == "en" -> "Backspace"
                else -> tr(next.description)
            }
            isSelected = next.active
            invalidate()
        }

        fun repeats() = when (key.code) {
            "#back", "#delete", "#left", "#right", "#up", "#down" -> true
            else -> false
        }

        override fun getAccessibilityClassName(): CharSequence = Button::class.java.name

        override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
            super.onInitializeAccessibilityNodeInfo(info)
            when (key.code) {
                "#space" -> {
                    info.addAction(AccessibilityNodeInfo.AccessibilityAction(ALT_ACTION, tr("انتخاب زبان")))
                    if (!google) {
                        info.addAction(AccessibilityNodeInfo.AccessibilityAction(ALT_ACTION + 1, tr("زبان بعدی")))
                        info.addAction(AccessibilityNodeInfo.AccessibilityAction(ALT_ACTION + 2, tr("زبان قبلی")))
                    }
                }
                "#language" -> info.addAction(AccessibilityNodeInfo.AccessibilityAction(ALT_ACTION, tr("انتخاب صفحه‌کلید")))
                else -> key.alternatives.forEachIndexed { index, value ->
                    info.addAction(AccessibilityNodeInfo.AccessibilityAction(ALT_ACTION + index, tr(when (value) {
                        "#emoji" -> "شکلک‌ها"
                        "#numbers" -> "صفحهٔ اعداد"
                        "#options" -> "تنظیمات"
                        "#sideRight" -> "حالت تک‌دستی"
                        else -> value
                    })))
                }
            }
            val shortcut = when (key.holdCommand) {
                "#numbers" -> "صفحهٔ اعداد"
                "#all" -> "انتخاب همه"
                "#copyAll" -> "کپی کل متن"
                "#paste" -> "چسباندن"
                else -> return
            }
            info.addAction(AccessibilityNodeInfo.AccessibilityAction(AccessibilityNodeInfo.ACTION_LONG_CLICK, tr(shortcut)))
        }

        override fun performAccessibilityAction(action: Int, arguments: Bundle?): Boolean {
            if (action < ALT_ACTION) return super.performAccessibilityAction(action, arguments)
            val code = when {
                action == ALT_ACTION && key.code == "#space" -> "#languages"
                !google && action == ALT_ACTION + 1 && key.code == "#space" -> "#language"
                !google && action == ALT_ACTION + 2 && key.code == "#space" -> "#prevLanguage"
                action == ALT_ACTION && key.code == "#language" -> "#picker"
                else -> key.alternatives.getOrNull(action - ALT_ACTION)
            } ?: return super.performAccessibilityAction(action, arguments)
            press(code)
            return true
        }

        override fun onDraw(canvas: Canvas) {
            val code = key.code
            if (code == "#spacer") return
            val space = code == "#space"
            val function = code.isCommand() && !space
            val action = key.active && google
            val inset = min(width * .078f, (if (google) 2f else 2.5f) * dp)
            val gap = min(height * .113f, (if (calculator) 2.5f else if (google) 4f else 5f) * dp)
            val depth = if (google) 0f else dp
            val capsule = google && (code == "#symbols" || code == "#letters" || code == "#enter")
            val radius = if (capsule) (height - 2 * gap) / 2f else 5.2f * dp
            if (!google) {
                fill.color = palette.edge
                canvas.drawRoundRect(inset, gap + depth, width - inset, height - gap, radius, radius, fill)
            }
            val pressY = if (down) depth else 0f
            val highlighted = function && code != "#language" && code != "#numbers" || google &&
                (key.hint == "☺" || key.hint == "◌ً" || code == "." || calculator && !code.first().isDigit())
            fill.color = when {
                down -> palette.pressed
                action -> palette.accent
                highlighted -> palette.function
                else -> palette.cap
            }
            if (key.operatorIndex >= 0) {
                val top = if (key.operatorIndex == 0) gap else -radius
                val bottom = if (key.operatorIndex == 3) height - gap else height + radius
                canvas.drawRoundRect(inset, top, width - inset, bottom, radius, radius, fill)
            } else canvas.drawRoundRect(inset, gap + pressY, width - inset, height - gap - depth + pressY, radius, radius, fill)

            val ink = when {
                down -> palette.ink
                action -> palette.onAccent
                key.active -> palette.accent
                highContrast && highlighted -> 0xff000000.toInt()
                space -> palette.secondary
                else -> palette.ink
            }
            val cx = width / 2f
            val cy = (height - depth) / 2f + pressY
            val maxWidth = width - 2 * inset - dp * 3f
            val h = height - 2 * gap
            val size = min(23f * dp, min(maxWidth, h * .7f))
            if ((function || code == ZWNJ) && icon(canvas, key, cx, cy, size, ink)) return
            val hint = key.hint
            key.holdCommand?.let { command ->
                // Offset the digit gently away from the hint. Keep the two distinct
                // on a narrow phone, in one-handed mode and on a short landscape row.
                val side = minOf(dp * 12f, maxWidth * .45f, h * .42f)
                val iconX = cx + (maxWidth - side) * .49f
                val iconY = cy - (h - side) * .43f
                drawShortcut(canvas, command, iconX, iconY, side, palette.secondary)
                caption(canvas, key.label, cx - side * .25f, cy + side * .28f,
                    min(19.5f * dp, h * .6f), maxWidth * .59f, ink)
                return
            }
            // Telephone digits have a whole group of letters instead of one corner hint.
            if (hint.isNotEmpty() && code.length == 1 && code[0].isDigit() && maxWidth > dp * 48f) {
                caption(canvas, key.label, cx, cy - h * .14f, min(20f * dp, h * .54f), maxWidth, ink)
                caption(canvas, hint, cx, cy + h * .25f, min(10f * dp, h * .29f), maxWidth, palette.secondary)
                return
            }
            val showHint = hint.isNotEmpty() && h >= 26f * dp
            val centered = google && (hint == "☺" || hint == "◌ً")
            if (showHint) {
                val hx = when {
                    centered -> cx
                    !google && hint[0].code in 0x0600..0x06ff -> inset + 7f * dp
                    else -> width - inset - 6f * dp
                }
                caption(canvas, if (hint == "☺") "☺︎" else hint, hx, gap + dp * 7f, dp * (if (centered) 13f else 10f), maxWidth * .6f,
                    if (centered && highContrast && !down) 0xff000000.toInt() else palette.secondary)
            }
            val textSize = when {
                calculator && code.length == 1 && code[0].isDigit() -> 29f
                space -> 13.5f
                function -> 14.5f
                code.length == 1 && code[0].isDigit() -> 19.5f
                code.length == 1 && code[0] in '\u0600'..'\u06ff' -> if (google) 24f else 25f
                else -> 22f
            }
            val arrows = space && !google && maxWidth >= 78f * dp
            if (arrows) {
                caption(canvas, "‹", inset + 12 * dp, cy, 17 * dp, 12 * dp, ink)
                caption(canvas, "›", width - inset - 12 * dp, cy, 17 * dp, 12 * dp, ink)
            }
            caption(canvas, if (function) tr(key.label) else key.label, cx, cy + if (showHint) dp * (if (centered) 5f else 1.8f) else 0f,
                min(textSize * dp, h * if (showHint) .65f else .74f),
                maxWidth - if (arrows) 36f * dp else 0f, ink)
        }
    }

    private fun caption(canvas: Canvas, value: String, x: Float, y: Float, size: Float, maxWidth: Float, color: Int) {
        if (value.isEmpty() || maxWidth <= 0f) return
        val script = value[0] in '\u0600'..'\u06ff' || value[0] == '﷼'
        text.typeface = if (script) scriptFace else face
        text.textSize = size
        text.color = color
        val measured = text.measureText(value)
        if (measured > maxWidth) text.textSize = size * maxWidth / measured
        if (script) {
            // Fallback fonts have a different baseline from Latin. Center the real glyph
            // bounds, including the descent in ح and the overshoot of the dots in ش.
            text.getTextBounds(value, 0, value.length, inkBounds)
            canvas.drawText(value, x, y - inkBounds.exactCenterY(), text)
        } else canvas.drawText(value, x, y - (text.ascent() + text.descent()) * .5f, text)
    }

    private fun drawShortcut(canvas: Canvas, command: String, x: Float, y: Float, size: Float, color: Int) {
        if (size <= 0f) return
        canvas.save()
        canvas.translate(x - size / 2, y - size / 2)
        canvas.scale(size / 24f, size / 24f)
        line.color = color
        fill.color = color
        line.strokeWidth = 2.2f
        when (command) {
            "#numbers" -> for (i in 5..19 step 7) for (j in 5..19 step 7)
                canvas.drawCircle(i.toFloat(), j.toFloat(), 2.2f, fill)
            "#all" -> {
                repeat(4) {
                    canvas.drawLine(3f, 3f, 8f, 3f, line)
                    canvas.drawLine(3f, 3f, 3f, 8f, line)
                    canvas.rotate(90f, 12f, 12f)
                }
                canvas.drawRect(7f, 7f, 17f, 17f, fill)
            }
            "#copyAll" -> {
                canvas.drawRoundRect(8f, 7f, 21f, 22f, 2f, 2f, line)
                canvas.drawLine(3f, 17f, 3f, 3f, line)
                canvas.drawLine(3f, 3f, 15f, 3f, line)
            }
            "#paste" -> {
                canvas.drawRoundRect(4f, 5f, 20f, 22f, 2f, 2f, line)
                canvas.drawRoundRect(8f, 1f, 16f, 8f, 2f, 2f, fill)
                canvas.drawLine(8f, 12f, 16f, 12f, line)
                canvas.drawLine(8f, 16f, 14f, 16f, line)
            }
        }
        canvas.restore()
    }

    private fun icon(canvas: Canvas, key: TypingKey, x: Float, y: Float, size: Float, ink: Int): Boolean {
        val code = key.code
        if (size <= 0 || code == "#enter" && key.label != "↵") return false
        canvas.save()
        canvas.translate(x - size / 2, y - size / 2)
        canvas.scale(size / 24f, size / 24f)
        line.color = ink
        line.strokeWidth = 1.7f
        fill.color = ink
        shape.rewind()
        when (code) {
            "#numbers" -> {
                caption(canvas, "1 2", 12f, 6f, 11f, 22f, ink)
                caption(canvas, "3 4", 12f, 18f, 11f, 22f, ink)
            }
            "#shift" -> {
                shape.moveTo(2f, 13f); shape.lineTo(12f, 3f); shape.lineTo(22f, 13f)
                shape.lineTo(17f, 13f); shape.lineTo(17f, 19f); shape.lineTo(7f, 19f)
                shape.lineTo(7f, 13f); shape.close()
                canvas.drawPath(shape, if (key.active) fill else line)
                if (key.label == "⇪") canvas.drawLine(7f, 22f, 17f, 22f, line)
            }
            "#back", "#delete" -> {
                if ((code == "#delete") != mirrorArrows) canvas.scale(-1f, 1f, 12f, 12f)
                shape.moveTo(2f, 12f); shape.lineTo(8f, 4.5f); shape.lineTo(20f, 4.5f)
                shape.quadTo(22f, 4.5f, 22f, 6.5f); shape.lineTo(22f, 17.5f)
                shape.quadTo(22f, 19.5f, 20f, 19.5f); shape.lineTo(8f, 19.5f); shape.close()
                canvas.drawPath(shape, line)
                canvas.drawLine(11f, 9f, 17f, 15f, line); canvas.drawLine(17f, 9f, 11f, 15f, line)
            }
            "#enter" -> if (mirrorArrows) {
                shape.moveTo(3f, 12f); shape.lineTo(21f, 12f)
                shape.moveTo(14f, 5f); shape.lineTo(21f, 12f); shape.lineTo(14f, 19f)
                canvas.drawPath(shape, line)
            } else {
                shape.moveTo(20f, 5f); shape.lineTo(20f, 14f); shape.lineTo(4f, 14f)
                shape.moveTo(9f, 9f); shape.lineTo(4f, 14f); shape.lineTo(9f, 19f)
                canvas.drawPath(shape, line)
            }
            "#language" -> {
                canvas.drawCircle(12f, 12f, 9.4f, line)
                canvas.drawOval(8f, 2.6f, 16f, 21.4f, line)
                canvas.drawLine(3.2f, 9f, 20.8f, 9f, line)
                canvas.drawLine(3.2f, 15f, 20.8f, 15f, line)
            }
            "#emoji" -> {
                canvas.drawCircle(12f, 12f, 9.3f, line)
                canvas.drawCircle(8.7f, 9f, 1.1f, fill); canvas.drawCircle(15.3f, 9f, 1.1f, fill)
                canvas.drawArc(7f, 7f, 17f, 17f, 26f, 128f, false, line)
            }
            "#mic" -> {
                canvas.drawRoundRect(9f, 2f, 15f, 14f, 3f, 3f, line)
                canvas.drawArc(5f, 4f, 19f, 18f, 0f, 180f, false, line)
                canvas.drawLine(12f, 18f, 12f, 22f, line)
            }
            "#hide" -> {
                shape.moveTo(5f, 9f); shape.lineTo(12f, 16f); shape.lineTo(19f, 9f)
                canvas.drawPath(shape, line)
            }
            "#left", "#right", "#up", "#down" -> {
                val angle = when (code) { "#up" -> -90f; "#down" -> 90f; "#left" -> 180f; else -> 0f }
                canvas.rotate(angle, 12f, 12f)
                shape.moveTo(4f, 12f); shape.lineTo(20f, 12f)
                shape.moveTo(13f, 5f); shape.lineTo(20f, 12f); shape.lineTo(13f, 19f)
                canvas.drawPath(shape, line)
            }
            ZWNJ -> {
                for (y0 in 2..20 step 6) canvas.drawLine(12f, y0.toFloat(), 12f, y0 + 2f, line)
                shape.moveTo(2f, 12f); shape.lineTo(7f, 7f); shape.lineTo(7f, 17f); shape.close()
                shape.moveTo(22f, 12f); shape.lineTo(17f, 7f); shape.lineTo(17f, 17f); shape.close()
                canvas.drawPath(shape, fill)
            }
            else -> { canvas.restore(); return false }
        }
        canvas.restore()
        return true
    }

    private fun String.isCommand() = length > 1 && this[0] == '#'

    private var held: Cell? = null
    private var pointer = -1
    private var downX = 0f
    private var downY = 0f
    private var cursorX = 0f
    private var draggingSpace = false
    private var languageDirection = 0
    private var cursorMode = false
    private var cursorY = 0f
    private var repeats = 0
    private var moved = false

    private val hold = object : Runnable {
        override fun run() {
            val cell = held ?: return
            if (!isShown || !cell.down) return
            val key = cell.key
            when {
                cell.repeats() -> {
                    repeats++
                    // An input callback may replace or hide the layout.
                    press(key.code)
                    if (cell === held) postDelayed(this, if (repeats < 8) 74L else 46L)
                }
                key.code == "#space" && !google -> {
                    cursorMode = true
                    draggingSpace = true
                    cursorY = downY
                    buzz()
                    invalidate()
                }
                key.code == "#space" || key.code == "#language" -> {
                    cancelTouches()
                    buzz()
                    press(if (key.code == "#space") "#languages" else "#picker")
                }
                key.holdCommand != null -> {
                    // Finish the gesture first so lifting does not type a digit into the new selection.
                    cancelTouches()
                    cell.performLongClick()
                }
                key.alternatives.isNotEmpty() -> {
                    bubble.show(cell, key.alternatives)
                    buzz()
                }
            }
        }
    }

    private fun buzz() {
        if (vibrate) performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
    }

    override fun onInterceptTouchEvent(ev: MotionEvent) = true

    // TalkBack clicks individual cells and has a separate action for each long-press option.
    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        val i = event.actionIndex
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> {
                // Commit an overlapping thumb first, even if its up event arrives second.
                if (event.actionMasked == MotionEvent.ACTION_DOWN) cancelTouches() else endTouch()
                if (isShown && isEnabled) beginTouch(event.getPointerId(i), event.getX(i), event.getY(i))
            }
            MotionEvent.ACTION_MOVE -> {
                val index = event.findPointerIndex(pointer)
                if (index >= 0) {
                    if (trace.size > 0) for (n in 0 until event.historySize) {
                        moveTouch(event.getHistoricalX(index, n), event.getHistoricalY(index, n))
                    }
                    moveTouch(event.getX(index), event.getY(index))
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP -> if (event.getPointerId(i) == pointer) {
                moveTouch(event.getX(i), event.getY(i))
                endTouch()
            }
            MotionEvent.ACTION_CANCEL -> cancelTouches()
        }
        return true
    }

    private fun beginTouch(id: Int, x: Float, y: Float) {
        val cell = hit(x, y) ?: return
        pointer = id
        held = cell
        cell.down = true
        downX = x
        cursorX = x
        downY = y
        buzz()
        val key = cell.key
        if (glideEnabled && onGlide != null && key.isLetter()) {
            trace.add((x - lettersLeft) / keyWidth, (y - lettersTop) / keyHeight)
        }
        if (preview && !key.code.isCommand() && key.code != ZWNJ) bubble.show(cell)
        if (cell.repeats() || key.holdCommand != null || key.alternatives.isNotEmpty() || key.code == "#language" || key.code == "#space") {
            postDelayed(hold, if (cell.repeats()) 380L else ViewConfiguration.getLongPressTimeout().toLong())
        }
        if (cell.repeats()) press(key.code)
    }

    private fun moveTouch(x: Float, y: Float) {
        val cell = held ?: return
        if (bubble.choosing) {
            if (y > cell.bottom + 28 * dp) cancelTouches() else bubble.select(x, y)
            return
        }
        if (cell.key.code == "#space") {
            if (!google && !cursorMode) {
                if (abs(y - downY) > cell.height) {
                    cancelTouches()
                    return
                }
                val dx = x - downX
                val direction = when {
                    dx >= dp * 22f -> -1
                    dx <= -dp * 22f -> 1
                    else -> 0
                }
                if (direction != languageDirection) {
                    draggingSpace = true
                    removeCallbacks(hold)
                    languageDirection = direction
                    if (direction == 0) bubble.hide()
                    else {
                        bubble.show(cell, language = languagePreview?.invoke(direction) ?: cell.key.label)
                        buzz()
                    }
                }
                return
            }
            if (cursorMode) {
                val steps = ((y - cursorY) / (dp * 25f)).toInt().coerceIn(-8, 8)
                cursorY += steps * dp * 25f
                repeat(abs(steps)) {
                    if (held !== cell) return
                    press(if (steps > 0) "#down" else "#up")
                }
            }
            val step = dp * 12f
            if (abs(x - cursorX) >= step) {
                draggingSpace = true
                removeCallbacks(hold)
                val count = ((x - cursorX) / step).toInt().coerceIn(-16, 16)
                cursorX += count * step
                repeat(abs(count)) {
                    if (held !== cell) return
                    press(if (count > 0) "#right" else "#left")
                }
            } else if (!draggingSpace && abs(y - downY) > cell.height) cancelTouches()
            return
        }
        if (!moved && abs(x - downX) <= slop && abs(y - downY) <= slop) return
        moved = true
        if (cell.key.code.isCommand()) {
            if (x < cell.left - slop || x >= cell.right + slop || y < cell.top - slop || y >= cell.bottom + slop)
                cancelTouches()
            return
        }
        removeCallbacks(hold)
        val next = hit(x, y)
        if (trace.size > 0) {
            if (next != null && next !== cell && next.key.isLetter()) crossedLetter = true
            trace.add((x - lettersLeft) / keyWidth, (y - lettersTop) / keyHeight)
            if (gliding()) {
                bubble.hide()
                if (!queued && onGlidePreview != null) {
                    queued = true
                    postDelayed(showGlide, 70)
                }
                invalidate()
            }
        }
        if (next == null && !gliding()) {
            cancelTouches()
        } else if (next != null && next !== cell && !next.key.code.isCommand()) {
            cell.down = false
            held = next
            next.down = true
            if (preview && !gliding() && next.key.code != ZWNJ) bubble.show(next) else bubble.hide()
        }
    }

    private fun endTouch() {
        val cell = held ?: return
        val alternate = bubble.selected()
        val glide = if (gliding()) trace.copy() else null
        val skip = cell.repeats() || draggingSpace
        val direction = languageDirection
        cancelTouches()
        when {
            direction != 0 -> press(if (direction > 0) "#language" else "#prevLanguage")
            skip -> return
            alternate != null -> press(alternate)
            glide != null -> onGlide?.invoke(glide)
            else -> cell.performClick()
        }
    }

    fun cancelTouches() {
        removeCallbacks(hold)
        held?.down = false
        held = null
        pointer = -1
        draggingSpace = false
        languageDirection = 0
        if (cursorMode) invalidate()
        cursorMode = false
        moved = false
        repeats = 0
        bubble.hide()
        if (trace.size > 0) {
            crossedLetter = false
            trace.clear()
            if (queued) removeCallbacks(showGlide)
            queued = false
            if (previewed) {
                previewed = false
                onGlidePreview?.invoke(null)
            }
            invalidate()
        }
    }

    override fun onDetachedFromWindow() {
        cancelTouches()
        super.onDetachedFromWindow()
    }

    private var crossedLetter = false
    private val trace = KeyboardGlideTrace()
    private var queued = false
    private var previewed = false
    private val showGlide = Runnable {
        queued = false
        if (isShown && glideEnabled && gliding()) {
            previewed = true
            onGlidePreview?.invoke(trace)
        }
    }
    private fun TypingKey.isLetter() = code.length == 1 && code[0].isLetter()
    // Adjacent keys form valid short words too. Normal tap drift never crosses a full key.
    private fun gliding() = crossedLetter && trace.distance >= .93f

    override fun dispatchDraw(canvas: Canvas) {
        super.dispatchDraw(canvas)
        if (cursorMode) {
            canvas.drawColor(0xc0000000.toInt())
            caption(canvas, tr("↔  حرکت مکان‌نما  ↕"), width / 2f, height / 2f, 17f * dp, width * .88f, 0xffffffff.toInt())
        }
        if (gliding()) {
            // Taper the tail instead of obscuring every letter in a long swipe.
            line.color = if (google && palette === googleDark) 0xffb1c6ff.toInt() else 0xff447edb.toInt()
            val span = min(width * .86f, 290f * dp)
            var x = lettersLeft + trace.x[trace.size - 1] * keyWidth
            var y = lettersTop + trace.y[trace.size - 1] * keyHeight
            var drawn = 0f
            for (i in trace.size - 2 downTo 0) {
                val a = lettersLeft + trace.x[i] * keyWidth
                val b = lettersTop + trace.y[i] * keyHeight
                if (drawn >= span) break
                val fade = 1f - drawn / span
                line.alpha = (fade * 207).toInt()
                line.strokeWidth = dp * (1f + 8.5f * fade)
                canvas.drawLine(x, y, a, b, line)
                drawn += hypot(a - x, b - y)
                x = a
                y = b
            }
            line.alpha = 255
        }
    }

    /** Draw in the IME's own root (including its toolbar). No extra windows,
     * layout passes or focus changes while either preview or chooser is visible. */
    private inner class KeyBubble : Drawable() {
        private val offset = IntArray(2)
        private var host: View? = null
        private var choices: List<String> = emptyList()
        private var label = ""
        private var step = 0f
        private var leftEdge = 0f
        private var start = 0
        private var column = 0
        private var columns = 1
        private var lines = 1
        private var upperRowLimit = 0f
        private var languagePreviewShown = false
        val choosing get() = choices.isNotEmpty()

        fun show(cell: Cell, options: List<String> = emptyList(), language: String? = null) {
            val root = rootView
            if (root.width == 0 || !isAttachedToWindow) return
            root.getLocationInWindow(offset)
            val rootX = offset[0]
            val rootY = offset[1]
            getLocationInWindow(offset)
            val gridX = offset[0] - rootX
            val gridY = offset[1] - rootY
            label = language ?: cell.key.label
            languagePreviewShown = language != null
            choices = options
            val count = options.size.coerceAtLeast(1)
            lines = if (count > 6 && gridY + cell.top >= 54 * dp) 2 else 1
            columns = (count + lines - 1) / lines
            val limit = if (language != null) 174f else 43f
            step = min(limit * dp, (width - 4f * dp).coerceAtLeast(1f) / columns)
            val w = step * columns
            val h = min(44f * dp * lines, (gridY + cell.top).toFloat().coerceAtLeast(32f * dp))
            val center = (cell.left + cell.right) * .5f
            // Keep the first alternate directly above the key, even at screen edges.
            start = when {
                options.firstOrNull() == "#emoji" -> 1
                center < width * .5f -> 0
                else -> columns - 1
            }
            leftEdge = (center - (start + .5f) * step).coerceIn(0f, (width - w).coerceAtLeast(0f))
            start = ((center - leftEdge) / step).toInt().coerceIn(0, columns - 1)
            column = start
            val x = gridX + leftEdge.roundToInt()
            val y = (gridY + cell.top - h - dp).roundToInt().coerceAtLeast(0)
            upperRowLimit = y - gridY + h / lines
            setBounds(x, y, x + w.roundToInt(), y + h.roundToInt())
            if (host == null) {
                host = root
                root.overlay.add(this)
            }
            invalidateSelf()
        }

        // Leading option stays under the finger, followed by its neighbours.
        private fun index(slot: Int): Int {
            val base = (slot / columns) * columns
            val size = min(columns, choices.size - base)
            val first = min(start, size - 1)
            val position = slot - base
            return base + if (first == size - 1) first - position else (position - first + size) % size
        }

        fun selected() = if (choosing) choices[index(column)] else null

        fun select(x: Float, y: Float) {
            val base = if (lines == 2 && y < upperRowLimit) columns else 0
            val offset = if (abs(x - downX) <= slop) start else ((x - leftEdge) / step).toInt()
            val slot = base + offset.coerceIn(0, min(columns, choices.size - base) - 1)
            if (slot != column) {
                column = slot
                invalidateSelf()
            }
        }

        fun hide() {
            host?.overlay?.remove(this)
            host = null
            choices = emptyList()
            label = ""
        }

        override fun draw(canvas: Canvas) {
            val w = bounds.width().toFloat()
            val h = bounds.height().toFloat()
            val radius = dp * if (google) 10f else 6f
            canvas.save()
            canvas.translate(bounds.left.toFloat(), bounds.top.toFloat())
            fill.color = palette.edge
            canvas.drawRoundRect(0f, 0f, w, h, radius, radius, fill)
            fill.color = palette.cap
            canvas.drawRoundRect(.7f * dp, .7f * dp, w - .7f * dp, h - 1.5f * dp, radius, radius, fill)
            if (choosing) {
                val lineHeight = h / lines
                val x = (column % columns) * step
                val y = h - (column / columns + 1) * lineHeight
                fill.color = palette.accent
                canvas.drawRoundRect(x + 2 * dp, y + 2 * dp, x + step - 2 * dp,
                    y + lineHeight - 3 * dp, radius, radius, fill)
                for (i in choices.indices) {
                    val value = choices[index(i)]
                    val shown = when {
                        value == "#emoji" -> "☺"
                        value == "#sideRight" -> "◧"
                        value == "#options" -> "⚙︎"
                        value == "#numbers" -> "123"
                        value.length == 1 && value[0].category == CharCategory.NON_SPACING_MARK -> "◌$value"
                        else -> value
                    }
                    caption(canvas, shown, (i % columns + .5f) * step, h - (i / columns + .5f) * lineHeight,
                        min(23 * dp, lineHeight * .65f), step - 5 * dp,
                        if (i == column) palette.onAccent else palette.ink)
                }
            } else if (languagePreviewShown) {
                caption(canvas, "‹", dp * 13, h / 2f, dp * 20, w * .1f, palette.ink)
                caption(canvas, label, w / 2f, h / 2f, min(18 * dp, h * .6f), w - 42 * dp, palette.ink)
                caption(canvas, "›", w - dp * 13, h / 2f, dp * 20, w * .1f, palette.ink)
            } else caption(canvas, label, w / 2f, h / 2f, min(29 * dp, h * .7f), w - 5 * dp, palette.ink)
            canvas.restore()
        }

        override fun setAlpha(alpha: Int) = Unit
        override fun setColorFilter(colorFilter: ColorFilter?) = Unit
        @Suppress("OVERRIDE_DEPRECATION")
        override fun getOpacity() = PixelFormat.TRANSLUCENT
    }

    private class Palette(
        val surface: Int, val cap: Int, val function: Int, val pressed: Int,
        val ink: Int, val secondary: Int, val accent: Int, val onAccent: Int, val edge: Int,
    )

    private companion object {
        const val ZWNJ = "\u200c"
        const val ALT_ACTION = 0x7f0f0000
        val googleLight = Palette(
            0xffe9eef6.toInt(), 0xffffffff.toInt(), 0xffd5e0f0.toInt(), 0xffb7d1f6.toInt(),
            0xff1a2028.toInt(), 0xff485768.toInt(), 0xffadceff.toInt(), 0xff07325e.toInt(), 0xff95a2b3.toInt())
        val googleDark = Palette(
            0xff1d2025.toInt(), 0xff36393e.toInt(), 0xff3f475b.toInt(), 0xff556882.toInt(),
            0xfff1f3f8.toInt(), 0xffc2cbd8.toInt(), 0xffa4c9ff.toInt(), 0xff07325e.toInt(), 0xff13171e.toInt())
        val samsungLight = Palette(
            0xffe7e8ed.toInt(), 0xffffffff.toInt(), 0xffd1d4dc.toInt(), 0xffc1d8fc.toInt(),
            0xff121317.toInt(), 0xff515560.toInt(), 0xff145ac8.toInt(), 0xffffffff.toInt(), 0xffb9bcc5.toInt())
        val samsungDark = Palette(
            0xff000000.toInt(), 0xff3a3a3c.toInt(), 0xff18181a.toInt(), 0xff545c71.toInt(),
            0xfffafafa.toInt(), 0xffbababc.toInt(), 0xff76a1ff.toInt(), 0xff08152b.toInt(), 0xff0f1013.toInt())
        val contrast = Palette(
            0xff000000.toInt(), 0xff282828.toInt(), 0xffffe100.toInt(), 0xff1649a0.toInt(),
            0xffffffff.toInt(), 0xffffffff.toInt(), 0xff2370cb.toInt(), 0xffffffff.toInt(), 0xff000000.toInt())
    }
}
