package org.avanevis.mobile

/** Duration of captured audio, measured on the monotonic clock even across device sleep. */
internal class RecordingClock(private val began: Long) {
    private var pausedAt: Long? = null
    private var excluded = 0L

    val paused get() = pausedAt != null

    fun elapsed(now: Long): Long = ((pausedAt ?: now) - began - excluded).coerceAtLeast(0)

    fun pause(now: Long) {
        if (!paused) pausedAt = now
    }

    fun resume(now: Long) {
        val start = pausedAt ?: return
        excluded += (now - start).coerceAtLeast(0)
        pausedAt = null
    }
}
