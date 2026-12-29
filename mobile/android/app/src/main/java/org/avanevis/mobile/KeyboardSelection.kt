package org.avanevis.mobile

import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputBinding
import android.view.inputmethod.InputConnection

/** Tracks editor coordinates only. Selected text is queried on an explicit share/translate tap. */
internal class KeyboardSelection {
    private var start = -1
    private var end = -1
    private var generation = 0L
    private var waiting: Restart? = null

    // Android may replace the remote connection on invalidateInput. Never transfer
    // an action to an anonymous editor, a new input session, or a different range.
    class Restart(
        private val token: IBinder, private val uid: Int, private val pid: Int,
        private val owner: String, private val fieldId: Int, private val fieldName: String?,
        private val type: Int, private val options: Int, private val start: Int, private val end: Int,
        private val since: Long, val translate: Boolean,
    ) {
        fun matches(binding: InputBinding?, info: EditorInfo?, restarting: Boolean) =
            restarting && binding != null && info != null && token === binding.connectionToken &&
                uid == binding.uid && pid == binding.pid && owner == info.packageName &&
                fieldId == info.fieldId && fieldName == info.fieldName &&
                type == info.inputType && options == info.imeOptions &&
                start == minOf(info.initialSelStart, info.initialSelEnd) &&
                end == maxOf(info.initialSelStart, info.initialSelEnd) &&
                SystemClock.elapsedRealtime() - since in 0..350L
    }

    fun remember(binding: InputBinding?, info: EditorInfo, translate: Boolean) {
        val token = binding?.connectionToken ?: return
        val owner = info.packageName?.takeIf { it.isNotBlank() } ?: return
        if (info.fieldId <= 0 || start < 0 || end <= start ||
            KeyboardField(info.inputType, info.imeOptions, false).privateEditor) return
        waiting = Restart(token, binding.uid, binding.pid, owner, info.fieldId, info.fieldName,
            info.inputType, info.imeOptions, start, end, SystemClock.elapsedRealtime(), translate)
    }

    fun restart(binding: InputBinding?, info: EditorInfo?, restarting: Boolean) =
        waiting?.takeIf { it.matches(binding, info, restarting) }

    fun cancel() {
        generation++
        waiting = null
    }

    fun update(first: Int, last: Int) {
        val left = minOf(first, last)
        val right = maxOf(first, last)
        if (start != left || end != right) cancel()
        start = left
        end = right
    }

    fun request(
        input: InputConnection, field: KeyboardField, current: () -> InputConnection?,
        defer: (Runnable) -> Unit, retryAllowed: Boolean = true, deliver: (String?) -> Unit,
    ) {
        cancel()
        val id = generation
        if (field.privateEditor || field.page != KeyPage.LETTERS) return
        val expected = if (start >= 0 && end > start) end - start else null
        fun valid() = id == generation && current() === input
        fun read() = runCatching { input.getSelectedText(0)?.toString() }.getOrNull()
        fun complete(text: String?) {
            if (!valid()) return
            cancel()
            deliver(text?.takeIf { expected == null || it.length == expected })
        }
        if (!valid()) return
        val began = SystemClock.elapsedRealtime()
        val first = read()
        // Never stack another blocking IPC after a slow reply or full platform timeout.
        if (!first.isNullOrEmpty() || expected == null || !retryAllowed ||
            SystemClock.elapsedRealtime() - began > 250) return complete(first)

        // A restart can leave the selection intact but temporarily invalidate the IPC
        // request. Give the editor one turn, then recheck the session and range.
        defer(Runnable {
            if (!valid()) return@Runnable
            if (SystemClock.elapsedRealtime() - began > 350) return@Runnable complete(null)
            val retry = read()
            if (!retry.isNullOrEmpty() || Build.VERSION.SDK_INT < 31 ||
                SystemClock.elapsedRealtime() - began > 350 || !valid()) {
                return@Runnable complete(retry)
            }
            // Some editors support the newer protocol only. Ask for zero characters
            // on both sides. Reject a stale, truncated or out-of-range response.
            val selected = runCatching {
                val part = input.getSurroundingText(0, 0, 0) ?: return@runCatching null
                val left = minOf(part.selectionStart, part.selectionEnd)
                val right = maxOf(part.selectionStart, part.selectionEnd)
                if (left < 0 || right > part.text.length || right - left != expected ||
                    (part.offset >= 0 && part.offset.toLong() + left != start.toLong())) return@runCatching null
                part.text.subSequence(left, right).toString()
            }.getOrNull()
            complete(selected)
        })
    }
}
