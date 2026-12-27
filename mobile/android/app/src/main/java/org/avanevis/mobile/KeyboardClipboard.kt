package org.avanevis.mobile

import android.annotation.SuppressLint
import android.app.KeyguardManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.os.PowerManager
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

/** Immutable plain strings only. Never resolve a clipboard URI, intent, or styled span. */
internal fun safeClipText(clip: ClipData?): String? {
    if (clip == null || clip.itemCount == 0 ||
        clip.description.extras?.getBoolean("android.content.extra.IS_SENSITIVE", false) == true) return null
    val item = clip.getItemAt(0)
    if (item.uri != null || item.intent != null) return null
    return plainClipText(item.text)
}

private fun plainClipText(text: CharSequence?) = text?.takeIf { it.isNotBlank() }?.toString()

@SuppressLint("ViewConstructor") // Created directly by the input service.
internal class KeyboardClipboard(
    context: Context, private val style: MobileStyle, private val press: (String) -> Unit,
    private val insert: (String) -> Unit,
) : LinearLayout(context) {
    var selectedText: (() -> CharSequence?)? = null
    private enum class Mode { BROWSE, EDIT, PIN, DELETE, CONSENT }
    private enum class Icon { KEYBOARD, BACK, PIN, ADD, DELETE, EDIT, HISTORY, CHECK, ERASE, CLOSE, COPY }
    private var store = ClipPage()
    private var page = 0
    private var request = 0L
    private val clipboard by lazy { context.getSystemService(ClipboardManager::class.java) }
    private val preferences = KeyboardOptions(context)
    private val history get() = preferences.flag(CLIP_HISTORY)
    private var allowed = false
    private var current: String? = null
    private var currentStamp = 0L
    private val selected = linkedSetOf<String>()
    private var mode = Mode.BROWSE
    private var google = false
    private var dark = false
    private var ink = 0
    private var card = 0
    private var accent = 0
    private var shade = 0
    private val header = LinearLayout(context)
    private val scroll = ScrollView(context)
    private val content = LinearLayout(context)
    private val body = FrameLayout(context)
    private fun dp(value: Int) = style.dp(value)

    init {
        orientation = VERTICAL
        layoutDirection = LAYOUT_DIRECTION_LTR
        visibility = GONE
        isSaveEnabled = false
        importantForAutofill = IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
        header.gravity = Gravity.CENTER_VERTICAL
        content.orientation = VERTICAL
        scroll.addView(content, FrameLayout.LayoutParams(-1, -2))
        body.addView(scroll, FrameLayout.LayoutParams(-1, -1))
        addView(header, LayoutParams(-1, dp(if (resources.configuration.screenHeightDp < 420) 38 else 45)))
        addView(body, LayoutParams(-1, 0, 1f))
    }

    private fun canRead(): Boolean = allowed && isAttachedToWindow && windowVisibility == VISIBLE &&
        (parent as? View)?.isShown == true &&
        context.getSystemService(PowerManager::class.java).isInteractive &&
        !context.getSystemService(KeyguardManager::class.java).isDeviceLocked

    fun observe(on: Boolean) {
        allowed = on
        if (!on) hide()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (visibility == VISIBLE) post { reload() }
    }

    override fun onDetachedFromWindow() {
        clearSession()
        super.onDetachedFromWindow()
    }

    fun clearSession() {
        observe(false)
    }

    fun show(skin: KeyboardSkin, dark: Boolean) {
        if (!allowed) return
        google = skin == KeyboardSkin.GOOGLE
        this.dark = dark
        ink = if (dark) 0xffeff2f4.toInt() else 0xff232c35.toInt()
        card = if (dark) (if (google) 0xff323b40 else 0xff1e1e21).toInt() else 0xffffffff.toInt()
        accent = if (dark) 0xff96cfff.toInt() else 0xff125dab.toInt()
        shade = if (dark) 0xff35495e.toInt() else 0xffd5e8ff.toInt()
        setBackgroundColor(if (dark) (if (google) 0xff1b2227 else 0xff0f0f11).toInt()
            else (if (google) 0xffe9eef6 else 0xffe7e8ed).toInt())
        if (visibility != VISIBLE) {
            visibility = VISIBLE
            mode = Mode.BROWSE
            page = 0
            reload()
            scroll.scrollTo(0, 0)
        }
        render()
    }

    fun hide() {
        if (visibility == GONE) return
        visibility = GONE
        request++
        store = ClipPage()
        selected.clear()
        current = null
        currentStamp = 0L
        header.removeAllViews()
        content.removeAllViews()
    }

    fun clipboardChanged() {
        if (visibility == VISIBLE) {
            page = 0
            reload()
        }
    }

    private fun primary() = if (canRead()) newEnough(runCatching { clipboard.primaryClip }.getOrNull()) else null

    private fun reload(edit: (KeyboardClipStore) -> Boolean = { true }) {
        if (visibility != VISIBLE || !canRead()) return
        val ticket = ++request
        val clip = primary()
        val stamp = clip?.description?.timestamp ?: 0L
        val text = safeClipText(clip)
        val enabled = history
        val index = page
        KeyboardClipHistory.run(context, failed = {
            post { if (request == ticket && canRead()) hint("دسترسی به تاریخچه ممکن نشد.") }
        }) { db ->
            val applied = edit(db)
            val shown = text?.takeUnless { db.dismissed(stamp) }
            if (enabled && shown != null) db.remember(shown, stamp)
            var cursor = index
            var data = db.page(cursor)
            while (cursor > 0 && data.recent.isEmpty()) data = db.page(--cursor)
            post {
                if (ticket != request || !canRead() || visibility != VISIBLE) return@post
                if (!applied) hint("حداکثر ۱۲ سنجاق در دسترس است.")
                page = cursor
                store = data
                current = shown
                currentStamp = stamp
                render()
            }
        }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (visibility == VISIBLE) post { if (visibility == VISIBLE) render() }
    }

    private fun changeMode(next: Mode) {
        mode = next
        selected.clear()
        render()
    }

    private fun toggleHistory(enable: Boolean) {
        preferences.setFlag(CLIP_HISTORY, enable)
        changeMode(Mode.BROWSE)
        clipboardChanged()
    }

    private fun hint(value: String) = Toast.makeText(context, tr(value), Toast.LENGTH_SHORT).show()

    private fun addPin() {
        if (!canRead()) return
        val text = plainClipText(selectedText?.invoke()) ?: safeClipText(primary())
            ?: return hint("در کادر مقصد متنی انتخاب کنید یا یک متن کوتاه و غیرحساس کپی کنید.")
        changeMode(Mode.BROWSE)
        page = 0
        reload { it.pin(setOf(text)) }
        scroll.scrollTo(0, 0)
    }

    private fun applyChanges(delete: Boolean) {
        if (selected.isEmpty() || !canRead()) return
        val values = selected.toSet()
        val stamp = currentStamp.takeIf { current in values }
        val unpin = values.all { it in store.pinned }
        changeMode(Mode.BROWSE)
        reload { db ->
            when {
                delete -> { db.delete(values, stamp); true }
                unpin -> { db.unpin(values); true }
                else -> db.pin(values)
            }
        }
    }

    private fun render() {
        if (visibility != VISIBLE) return
        layoutDirection = UiPrefs.direction
        val pinned = store.pinned
        val others = (listOfNotNull(current.takeIf { page == 0 }) + store.recent).distinct().filterNot { it in store.pinned }
        selected.retainAll((pinned + others).toSet())
        header.removeAllViews()
        content.removeAllViews()
        if (body.childCount > 1) body.removeViewAt(1)
        val browsing = mode == Mode.BROWSE
        val consent = mode == Mode.CONSENT
        val selecting = !browsing && !consent
        val count = selected.size
        val title = when (mode) {
            Mode.BROWSE -> "کلیپ‌بورد"
            Mode.CONSENT -> "تاریخچهٔ کلیپ‌بورد"
            Mode.PIN -> if (count > 0) trf("سنجاق ({0})", uiNumber(count)) else "متن را انتخاب کنید"
            Mode.DELETE -> if (count > 0) trf("حذف ({0})", uiNumber(count)) else "متن را انتخاب کنید"
            Mode.EDIT -> if (count > 0) trf("{0} انتخاب شد", uiNumber(count)) else "مدیریت"
        }
        fun tool(icon: Icon, label: String, active: Boolean = false, click: () -> Unit) {
            val size = if (width in 1 until dp(310)) 36 else 42
            header.addView(Control(icon, label, active, click), LayoutParams(dp(size), -1))
        }
        if (browsing) tool(if (google) Icon.BACK else Icon.KEYBOARD, "بازگشت به کیبورد") { press("#keys") }
        else tool(Icon.CLOSE, "انصراف") { changeMode(Mode.BROWSE) }
        header.addView(style.text(title, 14, ink, true).apply {
            isSingleLine = true
            ellipsize = TextUtils.TruncateAt.END
            gravity = Gravity.CENTER_VERTICAL or Gravity.START
            setPadding(dp(3), 0, dp(3), 0)
        }, LayoutParams(0, -1, 1f))
        when {
            browsing -> {
                tool(Icon.HISTORY, if (history) "خاموش کردن تاریخچه" else "روشن کردن تاریخچه", history) {
                    if (history) toggleHistory(false) else changeMode(Mode.CONSENT)
                }
                if (google) tool(Icon.EDIT, "مدیریت متن‌ها") { changeMode(Mode.EDIT) }
                else {
                    tool(Icon.PIN, "سنجاق متن") { changeMode(Mode.PIN) }
                    tool(Icon.DELETE, "حذف متن‌ها از کیبورد") { changeMode(Mode.DELETE) }
                }
            }
            selecting -> {
                if (count == 0 && mode != Mode.DELETE) tool(Icon.ADD, "سنجاق متن انتخابی یا کپی‌شده", click = ::addPin)
                if (count > 0 && mode != Mode.DELETE) {
                    val unpin = selected.all { it in store.pinned }
                    tool(Icon.PIN, if (unpin) "برداشتن سنجاق" else "سنجاق کردن", true) { applyChanges(false) }
                }
                if (count > 0 && mode != Mode.PIN) tool(Icon.DELETE, "حذف موارد انتخابی از کیبورد", true) { applyChanges(true) }
                if (mode == Mode.DELETE && others.isNotEmpty()) {
                    tool(Icon.CHECK, "انتخاب متن‌های این صفحه", selected.containsAll(others)) {
                        if (selected.containsAll(others)) selected.removeAll(others.toSet()) else selected.addAll(others)
                        render()
                    }
                }
            }
        }
        content.setPadding(dp(5), 0, dp(5), dp(if (browsing) 42 else 5))
        if (consent) {
            message(CLIP_NOTICE)
            content.addView(style.text("روشن کردن تاریخچه", 14, accent, true).apply {
                background = style.touch(shade, 15)
                gravity = Gravity.CENTER
                setOnClickListener { toggleHistory(true) }
            }, LayoutParams(-1, dp(44)))
            scroll.scrollTo(0, 0)
            return
        }
        val empty = others.isEmpty() && pinned.isEmpty()
        if (empty || selecting && count == 0 && mode != Mode.DELETE) {
            message(when {
                selecting && mode != Mode.DELETE -> "برای سنجاق متن انتخاب‌شده یا کپی‌شده، + را بزنید."
                empty && !history -> "برای نمایش متن‌های اخیر، تاریخچه را روشن کنید. فقط متن‌های غیرحساس در دسترس‌اند."
                else -> "هنوز متنی در کلیپ‌بورد نیست."
            })
        }
        if (empty && browsing) {
            content.addView(style.text("افزودن متن انتخابی یا کپی‌شده", 13, accent, true).apply {
                gravity = Gravity.CENTER
                background = style.touch(shade, 14)
                setOnClickListener { addPin() }
            }, LayoutParams(-1, dp(44)))
        }
        val span = width.takeIf { it > 0 } ?: resources.displayMetrics.widthPixels
        val columns = if (google) (span / dp(146)).coerceIn(2, 4) else (span / dp(98)).coerceIn(2, 6)
        val compact = height in 1 until dp(205)
        val height = dp(if (compact) 68 else if (google) 90 else 108)
        for (row in (pinned + others).chunked(columns)) {
            val line = LinearLayout(context)
            for (value in row) {
                val marked = value in selected
                val fixed = value in store.pinned
                val group = FrameLayout(context).apply {
                    isSelected = marked
                    background = style.touch(if (marked) shade else card, if (google) 12 else 10, if (marked) accent else null)
                    setOnClickListener {
                        if (!canRead()) return@setOnClickListener
                        if (mode == Mode.BROWSE) insert(value)
                        else {
                            if (!selected.add(value)) selected.remove(value)
                            render()
                        }
                    }
                    setOnLongClickListener {
                        if (mode == Mode.BROWSE) mode = Mode.EDIT
                        selected.add(value)
                        render()
                        true
                    }
                }
                val icon = when {
                    marked -> Icon.CHECK
                    fixed -> Icon.PIN
                    google -> Icon.COPY
                    else -> null
                }
                val text = style.text(value.take(320), 13, ink, literal = true).apply {
                    textAlignment = TEXT_ALIGNMENT_TEXT_START
                    gravity = Gravity.TOP or Gravity.START
                    maxLines = if (compact) 2 else 4
                    ellipsize = TextUtils.TruncateAt.END
                    setPadding(dp(8), dp(if (icon != null) 23 else 7), dp(8), dp(5))
                }
                group.addView(text, FrameLayout.LayoutParams(-1, -1))
                if (icon != null) group.addView(Control(icon, when {
                    marked -> "انتخاب‌شده"
                    fixed -> "سنجاق‌شده"
                    else -> "متن کپی‌شده"
                }, true, null), FrameLayout.LayoutParams(dp(26), dp(22), Gravity.TOP or Gravity.START))
                line.addView(group, LayoutParams(0, height, 1f).apply { setMargins(dp(3), dp(3), dp(3), dp(3)) })
            }
            repeat(columns - row.size) { line.addView(View(context), LayoutParams(0, 0, 1f).apply {
                setMargins(dp(3), 0, dp(3), 0)
            }) }
            content.addView(line, LayoutParams(-1, -2))
        }
        if (browsing && (page > 0 || store.more)) {
            val pages = style.row()
            fun link(label: String, delta: Int) {
                pages.addView(style.text(label, 14, accent, true).apply {
                    background = style.touch(shade, 15)
                    gravity = Gravity.CENTER
                    setOnClickListener {
                        page = (page + delta).coerceAtLeast(0)
                        reload()
                        scroll.scrollTo(0, 0)
                    }
                }, LayoutParams(0, dp(44), 1f).apply { setMargins(dp(3), dp(4), dp(3), 0) })
            }
            if (page > 0) link("متن‌های جدیدتر", -1)
            if (store.more) link("متن‌های قدیمی‌تر", 1)
            content.addView(pages)
        }
        if (browsing && !history) {
            content.addView(style.text("روشن کردن تاریخچه", 14, accent, true).apply {
                gravity = Gravity.CENTER
                background = style.touch(shade, 15)
                setOnClickListener { changeMode(Mode.CONSENT) }
            }, LayoutParams(-1, dp(44)).apply { topMargin = dp(6) })
        }
        if (browsing) {
            val erase = Control(Icon.ERASE, "پاک کردن حرف", false) { press("#back") }
            erase.background = style.touch(if (dark) 0xff36383c.toInt() else 0xffd7e2ee.toInt(), 21)
            body.addView(erase, FrameLayout.LayoutParams(dp(40), dp(40), Gravity.BOTTOM or Gravity.END).apply {
                marginEnd = dp(7)
                bottomMargin = dp(3)
            })
        }
    }

    private fun message(value: String) {
        content.addView(style.text(value, 13, ink).apply {
            gravity = Gravity.CENTER
            setPadding(dp(12), dp(7), dp(12), dp(8))
        }, LayoutParams(-1, -2))
    }

    private inner class Control(private val icon: Icon, label: String, private val active: Boolean,
                                action: (() -> Unit)?) : View(this@KeyboardClipboard.context) {
        private val pen = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
            strokeWidth = 1.8f
            color = if (active) accent else ink
        }
        private val path = Path()
        private val image = when (icon) {
            Icon.ADD -> MobileIcon.ADD
            Icon.DELETE -> MobileIcon.DELETE
            Icon.EDIT -> MobileIcon.EDIT
            else -> null
        }?.let { style.glyph(it, ink) }

        init {
            contentDescription = tr(label)
            if (action != null) {
                background = style.touch(0, 20)
                setOnClickListener { action() }
            }
        }

        override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
            super.onInitializeAccessibilityNodeInfo(info)
            if (isClickable) info.className = Button::class.java.name
            if (icon == Icon.HISTORY) {
                info.isCheckable = true
                info.isChecked = active
            }
        }

        override fun onDraw(canvas: Canvas) {
            val scale = minOf(resources.displayMetrics.density, width / 32f, height / 32f)
            canvas.save()
            canvas.translate(width / 2f, height / 2f)
            canvas.scale(scale, scale)
            fun line(x1: Float, y1: Float, x2: Float, y2: Float) = canvas.drawLine(x1, y1, x2, y2, pen)
            if (image != null) {
                image.setBounds(-11, -11, 11, 11)
                image.draw(canvas)
            } else when (icon) {
                Icon.KEYBOARD -> {
                    canvas.drawRoundRect(-10f, -7f, 10f, 7f, 2f, 2f, pen)
                    for (x in -6..6 step 4) for (y in -3..0 step 3) canvas.drawPoint(x.toFloat(), y.toFloat(), pen)
                    line(-4f, 4f, 4f, 4f)
                }
                Icon.BACK -> {
                    line(-7f, 0f, 7f, 0f)
                    line(-7f, 0f, -1f, 6f)
                    line(-7f, 0f, -1f, -6f)
                }
                Icon.PIN -> {
                    canvas.rotate(42f)
                    line(-5f, -8f, 5f, -8f)
                    line(-4f, -8f, -4f, -2f)
                    line(4f, -8f, 4f, -2f)
                    line(-4f, -2f, -7f, 2f)
                    line(4f, -2f, 7f, 2f)
                    line(-7f, 2f, 7f, 2f)
                    line(0f, 2f, 0f, 10f)
                }
                Icon.ERASE -> {
                    path.rewind()
                    path.moveTo(-10f, 0f)
                    path.lineTo(-4f, -7f)
                    path.lineTo(10f, -7f)
                    path.lineTo(10f, 7f)
                    path.lineTo(-4f, 7f)
                    path.close()
                    canvas.drawPath(path, pen)
                    line(0f, -3f, 6f, 3f)
                    line(0f, 3f, 6f, -3f)
                }
                Icon.HISTORY -> {
                    canvas.drawRoundRect(-11f, -6f, 11f, 6f, 6f, 6f, pen)
                    pen.style = Paint.Style.FILL
                    canvas.drawCircle(if (active) 5f else -5f, 0f, 3f, pen)
                    pen.style = Paint.Style.STROKE
                }
                Icon.CHECK -> {
                    line(-7f, 0f, -2f, 5f)
                    line(-2f, 5f, 7f, -5f)
                }
                Icon.CLOSE -> {
                    line(-6f, -6f, 6f, 6f)
                    line(-6f, 6f, 6f, -6f)
                }
                Icon.COPY -> {
                    canvas.drawRoundRect(-7f, -7f, 7f, 9f, 2f, 2f, pen)
                    canvas.drawRoundRect(-3f, -10f, 3f, -4f, 1f, 1f, pen)
                }
                else -> Unit
            }
            canvas.restore()
        }
    }
}
