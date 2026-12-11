package org.avanevis.mobile

import android.content.Context
import android.view.MotionEvent
import android.widget.ScrollView
import android.widget.TextView

internal class LiveTranscriptView(context: Context, style: MobileStyle) : ScrollView(context) {
    private val transcript: TextView = style.text("", 17).apply {
        setPadding(style.dp(13), style.dp(11), style.dp(17), style.dp(12))
        setLineSpacing(style.dp(5).toFloat(), 1f)
        setTextIsSelectable(true)
    }
    private var touching = false
    // A null position means the reader is following the end of the transcript.
    private var pendingPosition: Int? = null
    private var pendingLayout = false

    init {
        id = R.id.live_transcript_scroll
        isFillViewport = true
        isScrollbarFadingEnabled = false
        background = style.shape(MobileColors.raised, 14, MobileColors.border)
        addView(transcript, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
    }

    fun readerPosition(): Int? = when {
        pendingLayout -> pendingPosition
        touching || canScrollVertically(1) -> scrollY
        else -> null
    }

    fun showText(value: String, restore: Boolean = false, position: Int? = null) {
        if (!restore && transcript.text.toString() == value) return
        val nextPosition = if (restore) position else readerPosition()
        transcript.text = value
        pendingPosition = nextPosition
        pendingLayout = true
        requestLayout()
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        super.onLayout(changed, left, top, right, bottom)
        if (pendingLayout) {
            if (!touching) scrollTo(0, pendingPosition ?: transcript.height)
            pendingLayout = false
        }
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> {
                touching = true
                parent.requestDisallowInterceptTouchEvent(true)
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                touching = false
                parent.requestDisallowInterceptTouchEvent(false)
            }
        }
        return super.dispatchTouchEvent(event)
    }
}
