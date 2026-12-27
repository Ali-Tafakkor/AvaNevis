package org.avanevis.mobile

import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.sqrt

/** Screen-independent pen positions in key units. (0, 0) is the centre of the first letter.
 * Keep just one bounded stroke. Nothing here is written to the dictionary or sent off-device. */
internal class KeyboardGlideTrace(private val capacity: Int = 192) {
    val x = FloatArray(capacity)
    val y = FloatArray(capacity)
    private val travel = FloatArray(capacity)
    var size = 0
        private set
    val distance get() = if (size == 0) 0f else travel[size - 1]

    fun clear() { size = 0 }

    fun add(a: Float, b: Float) {
        if (size > 0) {
            val dx = a - x[size - 1]
            val dy = b - y[size - 1]
            if (dx * dx + dy * dy < .009f) return
        }
        if (size == capacity) {
            // Decimate old samples rather than losing the end of a long word.
            val keep = size / 2
            size = 0
            for (i in 0 until keep) append(x[i * 2], y[i * 2])
        }
        append(a, b)
    }

    private fun append(a: Float, b: Float) {
        x[size] = a
        y[size] = b
        if (size > 0) {
            val dx = a - x[size - 1]
            val dy = b - y[size - 1]
            travel[size] = travel[size - 1] + sqrt(dx * dx + dy * dy)
        }
        size++
    }

    fun copy(): KeyboardGlideTrace = KeyboardGlideTrace().also {
        for (i in 0 until size) it.append(x[i], y[i])
    }

    /** Equal travel, independent of sampling rate and finger speed. */
    fun sample(px: FloatArray, py: FloatArray) {
        var next = 1
        val step = distance / px.lastIndex
        for (j in px.indices) {
            val target = step * j
            while (next < size - 1 && travel[next] < target) next++
            val before = next - 1
            val span = travel[next] - travel[before]
            val mix = if (span < .001f) 0f else ((target - travel[before]) / span).coerceIn(0f, 1f)
            px[j] = x[before] + mix * (x[next] - x[before])
            py[j] = y[before] + mix * (y[next] - y[before])
        }
    }
}

/** Compare a stroke with dictionary letter paths, not a string of every key it crossed.
 * Endpoint neighbourhoods bound the search. Scratch space is reused for every word. */
internal class KeyboardGlideDecoder(private val trace: KeyboardGlideTrace, private val layout: IntArray) {
    private val sx = FloatArray(25)
    private val sy = FloatArray(sx.size)
    private val tx = FloatArray(sx.size)
    private val ty = FloatArray(sx.size)
    private val template = KeyboardGlideTrace(48)
    private val best = IntArray(3)
    private val costs = FloatArray(3) { 1.55f }
    private var count = 0

    init { trace.sample(sx, sy) }

    fun nearby(start: Boolean): CharArray {
        val n = if (start) 0 else sx.lastIndex
        val chars = CharArray(20)
        var used = 0
        for (c in layout.indices) {
            val p = layout[c]
            if (p < 0) continue
            val dx = (p and 255) * .5f - sx[n]
            val dy = (p shr 8) * .5f - sy[n]
            if (dx * dx + dy * dy < 1.1f && used < chars.size) chars[used++] = c.toChar()
        }
        return chars.copyOf(used)
    }

    fun consider(index: Int, chars: CharArray, at: Int, length: Int) {
        if (length !in 2..36) return
        template.clear()
        for (i in at until at + length) {
            val p = layout.getOrElse(chars[i].code) { -1 }
            if (p == -1) return
            template.add((p and 255) * .5f, (p shr 8) * .5f)
        }
        if (template.size < 2) return
        val delta = abs(template.distance - trace.distance)
        if (delta > 1.7f + .38f * trace.distance) return
        // A little endpoint drift is common, particularly at finger-up.
        val ends = error(0, 0) + error(sx.lastIndex, template.size - 1)
        var cost = ends * .52f + delta * delta / (3f + trace.distance) * .20f
        if (cost >= costs.last()) return
        template.sample(tx, ty)
        // Neighbouring sample offsets let a curved turn arrive a little early or late.
        // Match both directions to penalise spurious loops and skipped corners.
        var shape = 0f
        for (j in 1 until sx.lastIndex) {
            val centre = square(sx[j] - tx[j], sy[j] - ty[j])
            val from = minOf(centre, square(sx[j] - tx[j - 1], sy[j] - ty[j - 1]) + .055f,
                square(sx[j] - tx[j + 1], sy[j] - ty[j + 1]) + .055f)
            val to = minOf(centre, square(tx[j] - sx[j - 1], ty[j] - sy[j - 1]) + .055f,
                square(tx[j] - sx[j + 1], ty[j] - sy[j + 1]) + .055f)
            shape += from + to
        }
        cost += shape / (sx.size - 2)
        // Frequency breaks geometric ties. Explicitly added personal words have priority.
        cost += if (index < 0) 0f else .015f * ln(index + 2f)
        if (cost >= costs.last()) return
        var position = 2
        while (position > 0 && cost < costs[position - 1]) {
            costs[position] = costs[position - 1]
            best[position] = best[position - 1]
            position--
        }
        costs[position] = cost
        best[position] = index
        if (count < best.size) count++
    }

    private fun square(dx: Float, dy: Float) = dx * dx + dy * dy
    private fun error(i: Int, j: Int) = square(sx[i] - template.x[j], sy[i] - template.y[j])

    fun results() = best.copyOf(count)
}
