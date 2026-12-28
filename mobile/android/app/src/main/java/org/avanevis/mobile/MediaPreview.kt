package org.avanevis.mobile

import android.content.Context
import android.content.res.ColorStateList
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaPlayer
import android.net.Uri
import android.view.Gravity
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import java.util.Locale

internal class MediaPreview(
    context: Context,
    private val source: Uri,
    private val style: MobileStyle,
    private val audioName: String,
) : LinearLayout(context), SurfaceHolder.Callback {
    private val audio = context.getSystemService(AudioManager::class.java)
    private val attributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_MEDIA)
        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
        .build()
    private val focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
        .setAudioAttributes(attributes)
        .setOnAudioFocusChangeListener { change ->
            if (change < 0) post { pausePlayback() }
        }
        .build()
    private val playerStatus: TextView = style.text("", 13, MobileColors.muted)
    private val video = SurfaceView(context)
    private val videoFrame = FrameLayout(context).apply {
        visibility = View.GONE
        setBackgroundColor(MobileColors.background)
        addView(video, FrameLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT, Gravity.CENTER))
        minimumHeight = style.dp(150)
    }
    private val play: Button = style.button("", ButtonStyle.SECONDARY) { toggle() }.apply {
        setPadding(0, 0, 0, 0)
    }
    private fun playbackAction(label: String, playing: Boolean = false) {
        play.contentDescription = tr(label)
        play.background = android.graphics.drawable.RippleDrawable(
            ColorStateList.valueOf(0x33b8cec6),
            android.graphics.drawable.LayerDrawable(arrayOf(
                style.shape(MobileColors.deepGreen, 15, MobileColors.border),
                style.glyph(if (playing) MobileIcon.PAUSE else MobileIcon.PLAY, MobileColors.mint, 23)
            )).apply { setLayerGravity(1, Gravity.CENTER) }, style.shape(android.graphics.Color.WHITE, 15)
        )
    }
    private val timeline = SeekBar(context).apply {
        visibility = View.GONE
        contentDescription = tr("موقعیت پخش")
        layoutDirection = View.LAYOUT_DIRECTION_LTR
        progressTintList = ColorStateList.valueOf(MobileColors.mint)
        thumbTintList = ColorStateList.valueOf(MobileColors.mint)
        setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(view: SeekBar, position: Int, fromUser: Boolean) {
                if (fromUser && replaying) pausePlayback()
                if (fromUser && ready && !scrubbing) runCatching { player?.seekTo(position) }
                if (ready) showTime(position, view.max)
            }
            override fun onStartTrackingTouch(view: SeekBar) {
                scrubbing = true
            }
            override fun onStopTrackingTouch(view: SeekBar) {
                scrubbing = false
                if (ready) runCatching { player?.seekTo(view.progress) }
            }
        })
    }
    private var player: MediaPlayer? = null
    private var ready = false
    private var scrubbing = false
    private data class Excerpt(val start: Long, val end: Long, val onStopped: () -> Unit)
    private var excerpt: Excerpt? = null
    private var playWhenReady = false
    val replaying get() = excerpt != null
    private val tick = object : Runnable {
        override fun run() {
            val current = player ?: return
            if (ready && current.isPlaying) {
                val position = current.currentPosition
                if (!scrubbing) timeline.progress = position
                val remaining = excerpt?.let { it.end - position }
                if (remaining != null && remaining <= 0) pausePlayback()
                else postDelayed(this, remaining?.coerceIn(16L, 120L) ?: 350L)
            }
        }
    }

    init {
        orientation = VERTICAL
        layoutDirection = UiPrefs.direction
        background = style.shape(MobileColors.panel, 22, MobileColors.border)
        setPadding(style.dp(13), style.dp(10), style.dp(13), style.dp(10))
        video.holder.addCallback(this)
        addView(videoFrame, LayoutParams(LayoutParams.MATCH_PARENT, style.dp(180)))
        val row = style.row()
        playbackAction("پخش فایل اصلی")
        row.addView(play, LayoutParams(style.dp(54), style.dp(48)))
        row.addView(style.text(audioName, 14, emphasis = true, literal = true).apply {
            maxLines = 2
            ellipsize = android.text.TextUtils.TruncateAt.END
            textAlignment = View.TEXT_ALIGNMENT_VIEW_START
        }, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = style.dp(12) })
        addView(row, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        addView(timeline, LayoutParams(LayoutParams.MATCH_PARENT, style.dp(42)))
        addView(playerStatus, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        playerStatus.visibility = View.GONE
    }

    private fun toggle() {
        val current = player
        when {
            current == null -> load()
            !ready -> Unit
            replaying -> pausePlayback()
            current.isPlaying -> pausePlayback()
            else -> startPlayback(current)
        }
    }

    private fun load() {
        playWhenReady = true
        play.isEnabled = false
        playbackAction("در حال آماده‌سازی پخش")
        try {
            val next = MediaPlayer()
            player = next
            next.setAudioAttributes(attributes)
            next.setOnPreparedListener { current ->
                if (current !== player) return@setOnPreparedListener
                ready = true
                play.isEnabled = true
                val duration = current.duration.coerceAtLeast(0)
                timeline.max = duration
                timeline.visibility = if (duration > 0) View.VISIBLE else View.GONE
                timeline.progress = 0
                showTime(0, duration)
                if (current.videoWidth > 0 && current.videoHeight > 0) configureVideo(current)
                val segment = excerpt
                when {
                    !playWhenReady || !hasWindowFocus() -> pausePlayback()
                    segment != null -> seekToExcerpt(current, segment)
                    else -> startPlayback(current)
                }
            }
            next.setOnCompletionListener {
                pausePlayback()
                it.seekTo(0)
                timeline.progress = 0
            }
            next.setOnErrorListener { _, _, _ ->
                showError()
                true
            }
            next.setDataSource(context, source)
            next.prepareAsync()
        } catch (_: Exception) {
            showError()
        }
    }

    private fun configureVideo(current: MediaPlayer) {
        videoFrame.visibility = View.VISIBLE
        val maxHeight = style.dp(225)
        val available = (width - paddingLeft - paddingRight).coerceAtLeast(style.dp(100))
        val scaledHeight = (available.toLong() * current.videoHeight / current.videoWidth).toInt().coerceIn(1, maxHeight)
        val scaledWidth = (scaledHeight.toLong() * current.videoWidth / current.videoHeight).toInt().coerceIn(1, available)
        videoFrame.layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, scaledHeight)
        video.layoutParams = FrameLayout.LayoutParams(scaledWidth, scaledHeight, Gravity.CENTER)
        if (video.holder.surface.isValid) current.setDisplay(video.holder)
    }

    private fun startPlayback(current: MediaPlayer) {
        if (audio.requestAudioFocus(focus) != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
            pausePlayback()
            playerStatus.text = tr("صدا فعلاً در دسترس نیست.")
            playerStatus.visibility = View.VISIBLE
            playbackAction("پخش فایل اصلی")
            return
        }
        val started = runCatching { current.start() }.isSuccess
        if (!started) {
            showError()
            return
        }
        playbackAction("مکث پخش", true)
        removeCallbacks(tick)
        post(tick)
    }

    fun replay(row: Conversation.Row, onStopped: () -> Unit) {
        pausePlayback()
        val start = (row.start * 1000).toLong().coerceAtLeast(0)
        val end = (row.end * 1000).toLong()
        if (end <= start) return onStopped()
        val segment = Excerpt(start, end, onStopped)
        excerpt = segment
        playWhenReady = true
        val current = player
        if (current == null) load() else if (ready) seekToExcerpt(current, segment)
    }

    // A previous position can be beyond the new segment. Wait for the asynchronous
    // seek to finish before starting playback or checking the end time.
    private fun seekToExcerpt(current: MediaPlayer, segment: Excerpt) {
        if (segment.start >= current.duration) return pausePlayback()
        current.setOnSeekCompleteListener {
            if (it === player && excerpt === segment) {
                it.setOnSeekCompleteListener(null)
                if (hasWindowFocus()) startPlayback(it) else pausePlayback()
            }
        }
        runCatching { current.seekTo(segment.start, MediaPlayer.SEEK_CLOSEST) }.onFailure { showError(); return }
        timeline.progress = segment.start.toInt()
    }

    fun pausePlayback() {
        playWhenReady = false
        val segment = excerpt
        excerpt = null
        player?.setOnSeekCompleteListener(null)
        if (ready) {
            runCatching { player?.let { if (it.isPlaying) it.pause() } }
            playbackAction("پخش فایل اصلی")
        }
        removeCallbacks(tick)
        audio.abandonAudioFocusRequest(focus)
        segment?.onStopped?.invoke()
    }

    private fun showTime(position: Int, duration: Int) {
        if (duration <= 0) return
        playerStatus.visibility = View.VISIBLE
        playerStatus.text = String.format(Locale.ROOT, "%s / %s", time(position), time(duration))
        playerStatus.textDirection = View.TEXT_DIRECTION_LTR
    }

    private fun time(value: Int): String {
        val seconds = value / 1000
        val raw = String.format(Locale.ROOT, "%d:%02d", seconds / 60, seconds % 60)
        return uiNumber(raw)
    }

    private fun showError() {
        releasePlayer()
        videoFrame.visibility = View.GONE
        timeline.visibility = View.GONE
        play.isEnabled = true
        playbackAction("تلاش دوباره برای پخش")
        playerStatus.textDirection = View.TEXT_DIRECTION_RTL
        playerStatus.visibility = View.VISIBLE
        playerStatus.text = tr("پخش فایل اصلی در دسترس نیست.")
    }

    private fun releasePlayer() {
        pausePlayback()
        ready = false
        player?.release()
        player = null
    }

    override fun onDetachedFromWindow() {
        releasePlayer()
        super.onDetachedFromWindow()
    }

    override fun surfaceCreated(holder: SurfaceHolder) { player?.setDisplay(holder) }
    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) = Unit
    override fun surfaceDestroyed(holder: SurfaceHolder) { player?.setDisplay(null) }
}
