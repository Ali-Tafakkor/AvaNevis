package org.avanevis.mobile

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView

internal enum class KeyboardPanel { KEYS, TOOLS, EDIT, LANGUAGES, EMOJI, CLIPS, VOICE }

/** Reuse the suggestion buttons while typing. The top strip is never part of a candidate's text. */
@android.annotation.SuppressLint("ViewConstructor") // Created only by the input service, never inflated.
internal class KeyboardBar(context: Context, private val style: MobileStyle, private val press: (String) -> Unit) :
    LinearLayout(context) {
    private var google = true
    private var ink = 0
    private var bubble = 0
    private var accent = 0
    private var candidateViews: List<TextView> = emptyList()
    var microphone: View? = null
        private set

    init {
        gravity = Gravity.CENTER
        layoutDirection = LAYOUT_DIRECTION_LTR
        orientation = HORIZONTAL
        setPadding(style.dp(3), 0, style.dp(3), 0)
    }

    private fun tool(code: String, description: String, glyph: MobileIcon? = null, filled: Boolean = false) {
        val foreground = if (filled) 0xff062f56.toInt() else ink
        val circle = if (filled) accent else if (google) 0 else bubble
        val icon = object : View(context) {
            val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                strokeWidth = 1.8f
                strokeCap = Paint.Cap.ROUND
                strokeJoin = Paint.Join.ROUND
            }
            val image = glyph?.let { style.glyph(it, foreground) }
            override fun onDraw(canvas: Canvas) {
                val d = resources.displayMetrics.density
                val scale = minOf(d, width / 38f, height / 38f)
                canvas.save()
                canvas.translate(width / 2f, height / 2f)
                canvas.scale(scale, scale)
                paint.color = circle
                paint.style = Paint.Style.FILL
                canvas.drawCircle(0f, 0f, 16.5f, paint)
                paint.color = foreground
                if (image != null) {
                    image.setBounds(-11, -11, 11, 11)
                    image.draw(canvas)
                } else when (code) {
                    "#tools" -> if (google) {
                        for (x in -8..2 step 10) for (y in -8..2 step 10) {
                            canvas.drawRoundRect(x.toFloat(), y.toFloat(), x + 6f, y + 6f, 1.8f, 1.8f, paint)
                        }
                    } else for (x in -6..6 step 6) canvas.drawCircle(x.toFloat(), 0f, 1.6f, paint)
                    "#gif" -> {
                        paint.textAlign = Paint.Align.CENTER
                        paint.textSize = 12f
                        paint.isFakeBoldText = true
                        canvas.drawText("GIF", 0f, 4f, paint)
                    }
                    "#emoji" -> {
                        paint.style = Paint.Style.STROKE
                        canvas.drawCircle(0f, 0f, 8.6f, paint)
                        canvas.drawArc(-5f, -4f, 5f, 5f, 30f, 120f, false, paint)
                        paint.style = Paint.Style.FILL
                        canvas.drawCircle(-3f, -2f, 1.1f, paint)
                        canvas.drawCircle(3f, -2f, 1.1f, paint)
                    }
                    "#clips" -> {
                        paint.style = Paint.Style.STROKE
                        canvas.drawRoundRect(-7f, -7.5f, 7f, 9f, 2f, 2f, paint)
                        canvas.drawRoundRect(-3f, -9f, 3f, -5f, 1f, 1f, paint)
                        canvas.drawLine(-3f, 0f, 3f, 0f, paint)
                        canvas.drawLine(-3f, 4f, 1f, 4f, paint)
                    }
                    "#picker" -> {
                        paint.style = Paint.Style.STROKE
                        canvas.drawRoundRect(-10f, -7f, 10f, 7f, 2f, 2f, paint)
                        canvas.drawLine(-4f, 4f, 4f, 4f, paint)
                        for (x in -6..6 step 4) {
                            canvas.drawPoint(x.toFloat(), -3f, paint)
                            canvas.drawPoint(x.toFloat(), 0f, paint)
                        }
                    }
                }
                canvas.restore()
            }
        }
        if (code == "#mic") microphone = icon
        icon.contentDescription = tr(description)
        icon.background = style.touch(0, 20)
        icon.setOnClickListener { press(code) }
        addView(icon, LayoutParams(0, -1, 1f))
    }

    private fun caption(size: Int = 15) = style.text("", size, ink).apply {
        gravity = Gravity.CENTER
        isSingleLine = true
        ellipsize = TextUtils.TruncateAt.END
        textDirection = TEXT_DIRECTION_FIRST_STRONG
    }

    private fun screenshot(item: ScreenshotOffer, language: Language, choose: (Boolean) -> Unit) {
        val (paste, dismiss) = when (language) {
            Language.ENGLISH -> "Paste" to "Dismiss screenshot"
            Language.ARABIC -> "لصق" to "تجاهل لقطة الشاشة"
            Language.PERSIAN -> "جاگذاری" to "رد اسکرین‌شات"
        }
        val close = caption(22).apply {
            text = "×"
            contentDescription = dismiss
            background = style.touch(0, 20)
            setOnClickListener { choose(false) }
        }
        addView(close, LayoutParams(0, -1, 1f))
        val center = LinearLayout(context).apply {
            gravity = Gravity.CENTER
            isBaselineAligned = false
        }
        val chip = LinearLayout(context).apply {
            gravity = Gravity.CENTER
            layoutDirection = LAYOUT_DIRECTION_LTR
            setPadding(style.dp(7), 0, style.dp(11), 0)
            background = style.touch(bubble, 20, accent)
            contentDescription = paste
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES
            setOnClickListener { choose(true) }
            addView(ImageView(context).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                setImageBitmap(item.preview)
                importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
            }, LayoutParams(style.dp(21), style.dp(26)))
            addView(caption(14).apply {
                text = paste
                importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
            }, LayoutParams(-2, -1).apply { marginStart = style.dp(7) })
        }
        center.addView(chip, LayoutParams(-2, -1).apply { setMargins(0, style.dp(3), 0, style.dp(3)) })
        addView(center, LayoutParams(0, -1, 3.6f))
    }

    fun render(skin: KeyboardSkin, dark: Boolean, panel: KeyboardPanel, field: KeyboardField, candidates: Boolean,
               message: String, shot: ScreenshotOffer? = null, language: Language = Language.PERSIAN,
               chooseShot: (Boolean) -> Unit = {}) {
        removeAllViews()
        microphone = null
        candidateViews = emptyList()
        google = skin == KeyboardSkin.GOOGLE
        ink = if (dark) 0xffe6ebf0.toInt() else 0xff303942.toInt()
        bubble = if (dark) 0xff39393e.toInt() else 0xfff7f7fa.toInt()
        accent = if (google) 0xffadcfff.toInt() else 0xffb6d6ff.toInt()
        fun mic() {
            if (field.voice) tool("#mic", "شروع گفتار", MobileIcon.MIC, true)
            else tool("#hide", "بستن کیبورد", MobileIcon.DOWN)
        }
        fun info(weight: Float) {
            val notice = caption(14).apply {
                text = tr(message)
                accessibilityLiveRegion = ACCESSIBILITY_LIVE_REGION_POLITE
                if (message == GIF_CONTINUE && !field.privateEditor && field.page == KeyPage.LETTERS) {
                    background = style.touch(bubble, 14)
                    setOnClickListener { press("#continueGif") }
                }
            }
            addView(notice, LayoutParams(0, -1, weight))
        }
        when {
            shot != null && !field.privateEditor && message.isEmpty() &&
                    (panel == KeyboardPanel.KEYS || panel == KeyboardPanel.VOICE) -> {
                screenshot(shot, language, chooseShot)
                tool("#clips", "کلیپ‌بورد")
                if (panel == KeyboardPanel.VOICE) tool("#keys", "بازگشت به حروف", MobileIcon.BACK)
                else mic()
            }
            panel == KeyboardPanel.VOICE -> {
                tool("#previous", "کیبورد قبلی", MobileIcon.BACK)
                info(4.5f)
                tool("#picker", "انتخاب کیبورد")
            }
            panel != KeyboardPanel.KEYS || message.isNotEmpty() -> {
                tool("#keys", "بازگشت به حروف", MobileIcon.BACK)
                info(5f)
                mic()
            }
            candidates -> {
                tool("#tools", "ابزارها", filled = google)
                candidateViews = List(3) { index ->
                    if (index > 0) addView(android.view.View(context).apply {
                        setBackgroundColor(if (dark) 0x55788291 else 0x448894a2)
                    }, LayoutParams(style.dp(1), style.dp(20)).apply { gravity = Gravity.CENTER_VERTICAL })
                    caption().also {
                        it.typeface = android.graphics.Typeface.SERIF
                        it.textLocale = java.util.Locale.forLanguageTag("fa")
                        it.background = style.touch(0, 14)
                        it.setOnClickListener { press("#suggest$index") }
                        if (index == 0) it.setOnLongClickListener { press("#learn"); true }
                        addView(it, LayoutParams(0, -1, 1.85f))
                    }
                }
                tool("#picker", "انتخاب کیبورد")
                mic()
            }
            else -> {
                if (google) tool("#tools", "ابزارها", filled = true)
                if (field.page == KeyPage.LETTERS && !field.secret) tool("#emoji", "شکلک‌ها")
                if (!field.privateEditor) tool("#clips", "کلیپ‌بورد")
                if (!google && !field.secret) tool("#edit", "ویرایش متن", MobileIcon.EDIT)
                // The input picker stays immediately to the left of the microphone.
                if (google && field.page == KeyPage.LETTERS && !field.privateEditor) tool("#gif", "درج فایل GIF")
                tool("#options", "تنظیمات کیبورد", MobileIcon.SETTINGS)
                if (!google) tool("#tools", "ابزارها")
                tool("#picker", "انتخاب کیبورد")
                mic()
            }
        }
    }

    fun showWords(values: List<String>) {
        candidateViews.forEachIndexed { index, view ->
            val word = values.getOrNull(index).orEmpty()
            view.text = word
            view.isEnabled = word.isNotEmpty()
        }
    }
}
