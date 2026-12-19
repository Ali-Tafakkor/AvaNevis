package org.avanevis.mobile

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.nio.LongBuffer
import kotlin.math.*

internal class SpeakerEngine(
    private val nemotron: File,
    private val eres2net: File,
    private val threads: Int,
    private val cancelled: () -> Boolean,
) {
    private val environment by lazy { OrtEnvironment.getEnvironment() }

    fun analyze(file: File, words: List<TimedWord>, progress: (String, Int) -> Unit): Conversation {
        RandomAccessFile(file, "r").use { pcm ->
            val samples = pcm.length() / 4
            val frames = (samples / 160).toInt()
            require(frames > 0)
            val logits = speakerSession(nemotron, threads).use { infer(it, pcm, samples, frames, progress) }
            val active = decode(pcm, frames, logits)
            progress("مقایسهٔ صدای گویندگان", 88)
            speakerSession(eres2net, threads).use { mergeSimilar(it, pcm, active, logits) }
            checkCancelled(cancelled)
            progress("تطبیق گوینده و کلمه", 96)
            return conversation(active, logits, words)
        }
    }

    private fun infer(session: OrtSession, pcm: RandomAccessFile, samples: Long, frames: Int,
                      progress: (String, Int) -> Unit): FloatArray {
        val step = 7200
        val result = FloatArray(Math.multiplyExact(frames, 8))
        val frontend = SpeakerFeatures(embedding = false)
        var cache = FloatArray(0)
        var history = FloatArray(0)
        for (start in 0 until frames step step) {
            checkCancelled(cancelled)
            val end = min(frames, start + step + 320)
            val first = max(0, start - 2)
            val part = end - start
            val padded = (part + 7) / 8 * 8
            val count = min(samples - first * 160L, (end + 2L - first) * 160).toInt()
            val features = frontend.compute(read(pcm, first * 160L, count), part, padded, start - first, cancelled)
            val cached = cache.size / 512
            val tokens = cached + padded / 8
            val mask = LongArray(tokens) { 1L }
            floatTensor(features, padded, 128).use { input ->
                floatTensor(cache, cached, 512).use { memory ->
                    OnnxTensor.createTensor(environment, LongBuffer.wrap(mask), longArrayOf(1, tokens.toLong())).use { attention ->
                        session.run(mapOf("input_features" to input, "cached_embeds" to memory, "attention_mask" to attention)).use { output ->
                            val scores = (output[0] as OnnxTensor).floatBuffer
                            check(scores.remaining() == tokens * 8 * 8)
                            val stop = min(start + step, frames)
                            scores.position(cached * 8 * 8)
                            scores.get(result, start * 8, (stop - start) * 8)
                            progress("تشخیص نوبت‌های گفت‌وگو", stop * 85 / frames)
                            if (stop < frames) {
                                val embeddings = (output[1] as OnnxTensor).floatBuffer
                                embeddings.position(embeddings.limit() - padded / 8 * 512)
                                val previous = cache.copyOf(cache.size + step / 8 * 512)
                                embeddings.get(previous, cache.size, step / 8 * 512)
                                scores.rewind()
                                val probabilities = FloatArray(tokens * 8)
                                for (t in 0 until tokens) for (frame in 0 until 8) for (id in 0 until 8) {
                                    probabilities[t * 8 + id] += (sigmoid(scores.get()) / 8).toFloat()
                                }
                                history.copyInto(probabilities)
                                val silence = FloatArray(512)
                                (output[2] as OnnxTensor).floatBuffer.get(silence)
                                val compressed = compress(previous, probabilities, silence)
                                cache = compressed.first
                                history = compressed.second
                            }
                        }
                    }
                }
            }
        }
        return result
    }

    // Keep 264 ranked speaker memories and the 40 most recent embeddings across windows.
    private fun compress(previous: FloatArray, probabilities: FloatArray, silence: FloatArray): Pair<FloatArray, FloatArray> {
        val cutoff = previous.size / 512 - 40
        val width = cutoff + 1
        val scores = DoubleArray(width * 8)
        val logTwo = ln(2.0)
        for (frame in 0 until cutoff) {
            val offset = frame * 8
            var otherSpeakers = 0.0
            for (id in 0 until 8) otherSpeakers += ln(max(1f - probabilities[offset + id], .25f).toDouble())
            for (id in 0 until 8) {
                val p = probabilities[offset + id]
                scores[id * width + frame] = if (p <= .5f) Double.NEGATIVE_INFINITY else
                    ln(p.toDouble()) - ln(max(1f - p, .25f).toDouble()) + otherSpeakers + logTwo
            }
        }
        for (id in 0 until 8) {
            val start = id * width
            val keepClean = (0 until cutoff).count { scores[start + it] > 0 } >= 16
            for (frame in 0 until cutoff) {
                val i = start + frame
                if (keepClean && scores[i] <= 0) scores[i] = Double.NEGATIVE_INFINITY
                if (frame >= 264) scores[i] += .05
            }
            for ((count, bonus) in listOf(24 to 2, 48 to 1)) {
                (start until start + cutoff).sortedByDescending { scores[it] }.take(count)
                    .forEach { scores[it] += bonus * logTwo }
            }
            scores[start + cutoff] = Double.POSITIVE_INFINITY
        }
        val chosen = scores.indices.sortedByDescending { scores[it] }.take(264).sorted()
            .filter { scores[it] > Double.NEGATIVE_INFINITY }.map { it % width }
        val next = FloatArray(304 * 512)
        val history = FloatArray(264 * 8)
        for (index in 0 until 264) {
            val frame = chosen.getOrNull(index) ?: cutoff
            if (frame == cutoff) silence.copyInto(next, index * 512)
            else {
                previous.copyInto(next, index * 512, frame * 512, (frame + 1) * 512)
                probabilities.copyInto(history, index * 8, frame * 8, (frame + 1) * 8)
            }
        }
        previous.copyInto(next, 264 * 512, cutoff * 512)
        return next to history
    }

    private fun floatTensor(data: FloatArray, frames: Int, bands: Int) =
        OnnxTensor.createTensor(environment, FloatBuffer.wrap(data), longArrayOf(1, frames.toLong(), bands.toLong()))

    private fun decode(pcm: RandomAccessFile, frames: Int, logits: FloatArray): ByteArray {
        val energy = FloatArray(frames)
        for (start in 0 until frames step 4096) {
            checkCancelled(cancelled)
            val block = read(pcm, start * 160L, min(frames - start, 4096) * 160)
            for (i in block.indices) energy[start + i / 160] += block[i] * block[i]
        }
        energy.sort()
        fun percentile(q: Double): Double {
            val index = q * (frames - 1)
            val lo = index.toInt()
            return (energy[lo] + (energy[ceil(index).toInt()] - energy[lo]) * (index - lo)) / 160
        }
        val threshold = if (percentile(.1) > max(.003 * percentile(.9), 1e-8)) -.50f else -.15f
        val active = ByteArray(frames)
        val winning = ByteArray(frames)
        for (t in 0 until frames) {
            var best = 0
            for (id in 0 until 8) {
                if (logits[t * 8 + id] > threshold) active[t] = (active[t].toInt() or (1 shl id)).toByte()
                if (logits[t * 8 + id] > logits[t * 8 + best]) best = id
            }
            winning[t] = best.toByte()
        }
        val near = ByteArray(frames)
        for (id in 0 until 8) {
            val mask = 1 shl id
            var last = -32
            for (t in -15 until frames + 15) {
                if (t in active.indices && active[t].toInt() and mask != 0) last = t
                val center = t - 15
                if (center in active.indices && last >= center - 15 && winning[center].toInt() == id &&
                    logits[center * 8 + id] > -3.4f) near[center] = mask.toByte()
            }
        }
        for (t in 0 until frames) active[t] = (active[t].toInt() or near[t].toInt()).toByte()
        for (t in frames - 1 downTo 1) {
            val source = max(0, t - 3)
            active[t] = active[source]
            logits.copyInto(logits, t * 8, source * 8, source * 8 + 8)
        }
        return active
    }

    private fun mergeSimilar(session: OrtSession, pcm: RandomAccessFile, active: ByteArray, logits: FloatArray) {
        val features = SpeakerFeatures(embedding = true)
        val counts = IntArray(8)
        val overlaps = Array(8) { BooleanArray(8) }
        val profiles = arrayOfNulls<FloatArray>(8)
        for (mask in active) {
            for (id in 0 until 8) if (mask.toInt() and (1 shl id) != 0) {
                counts[id]++
                for (other in id + 1 until 8) if (mask.toInt() and (1 shl other) != 0) overlaps[id][other] = true
            }
        }
        for (id in 0 until 8) {
            checkCancelled(cancelled)
            if (counts[id] < 55) continue
            val mask = 1 shl id
            val isolated = spans(active.size) { active[it].toInt() and 255 == mask }
                .sortedByDescending { it.last - it.first }.take(4)
            val samples = FloatArray(64000)
            var used = 0
            for (span in isolated) {
                if (span.last + 1 - span.first < 55 || used == samples.size) break
                val count = min(samples.size - used, (span.last + 1 - span.first - 10) * 160)
                read(pcm, (span.first + 5L) * 160, count).copyInto(samples, used)
                used += count
            }
            if (used < 12000) continue
            val frames = (used + 80) / 160
            val fbank = features.compute(samples.copyOf(used), frames, cancelled = cancelled)
            floatTensor(fbank, frames, 80).use { input ->
                session.run(mapOf("x" to input)).use { result ->
                    val buffer = (result[0] as OnnxTensor).floatBuffer
                    val vector = FloatArray(buffer.remaining())
                    buffer.get(vector)
                    val norm = sqrt(vector.sumOf { (it * it).toDouble() })
                    if (norm.isFinite() && norm > 1e-6) profiles[id] = FloatArray(vector.size) { (vector[it] / norm).toFloat() }
                }
            }
        }
        data class Link(val first: Int, val second: Int, val similarity: Double)
        val links = buildList {
            for (i in 0 until 8) for (j in i + 1 until 8) {
                val a = profiles[i] ?: continue
                val b = profiles[j] ?: continue
                add(Link(i, j, a.indices.sumOf { (a[it] * b[it]).toDouble() }))
            }
        }
        val merged = mutableSetOf<Int>()
        for (link in links.sortedByDescending { it.similarity }) {
            val (i, j, similarity) = link
            if (similarity < .55 || overlaps[i][j] || i in merged || j in merged || min(counts[i], counts[j]) < 150) continue
            val alternative = links.filter { it != link && (it.first == i || it.second == i || it.first == j || it.second == j) }
                .maxOfOrNull { it.similarity } ?: 0.0
            if (similarity - alternative < .12) continue
            merged.addAll(listOf(i, j))
            for (t in active.indices) {
                val mask = active[t].toInt()
                if (mask and (1 shl j) != 0) active[t] = ((mask or (1 shl i)) and (1 shl j).inv()).toByte()
                logits[t * 8 + i] = max(logits[t * 8 + i], logits[t * 8 + j])
            }
        }
    }

    private fun conversation(active: ByteArray, logits: FloatArray, words: List<TimedWord>): Conversation {
        val speakers = linkedMapOf<Int, String>()
        val turns = buildList {
            for (id in 0 until 8) {
                val spans = spans(active.size) { active[it].toInt() and (1 shl id) != 0 }
                if (spans.isNotEmpty()) speakers[id] = "گویندهٔ ${('۱' + id)}"
                for (span in spans) add(Conversation.Turn(span.first / 100.0, (span.last + 1) / 100.0, id))
            }
        }.sortedWith(compareBy(Conversation.Turn::start, Conversation.Turn::end, Conversation.Turn::speaker))
        val rows = mutableListOf<Conversation.Row>()
        var current: Conversation.Row? = null
        val text = StringBuilder()
        for ((index, word) in words.withIndex()) {
            if (index % 256 == 0) checkCancelled(cancelled)
            val start = round(word.start * 100).toInt().coerceAtLeast(0)
            val end = max(start + 1, round(word.end * 100).toInt())
            val sums = DoubleArray(8)
            val counts = IntArray(8)
            var flags = 0
            for (frame in start until min(end, active.size)) {
                val mask = active[frame].toInt() and 255
                if (Integer.bitCount(mask) > 1) flags = flags or 1
                for (id in 0 until 8) if (mask and (1 shl id) != 0) {
                    sums[id] += sigmoid(logits[frame * 8 + id])
                    counts[id]++
                }
            }
            val best = sums.indices.maxBy { sums[it] }
            val speaker = best.takeIf { counts[it] > 0 }
            if (speaker == null) flags = 8 else {
                if (sums.indices.any { it != best && sums[it] >= .55 * sums[best] }) flags = flags or 2
                if (2 * counts[best] < end - start || sums[best] < .5 * counts[best]) flags = flags or 4
            }
            val prior = current
            if (prior == null || prior.speaker != speaker || word.start - prior.end > .85 ||
                word.end - prior.start > 12 || (prior.flags == 0) != (flags == 0)) {
                if (prior != null) rows.add(prior.copy(text = text.toString()))
                text.clear()
                current = Conversation.Row(index, word.start, word.end, "", speaker, word.join, flags)
            } else {
                if (!word.join) text.append(' ')
                current = prior.copy(end = word.end, flags = prior.flags or flags)
            }
            text.append(word.text)
        }
        current?.let { rows.add(it.copy(text = text.toString())) }
        return Conversation(speakers, turns, rows)
    }

    private fun spans(size: Int, matches: (Int) -> Boolean): List<IntRange> = buildList {
        var start = -1
        for (i in 0 until size) {
            if (matches(i)) {
                if (start < 0) start = i
            } else if (start >= 0) {
                add(start until i)
                start = -1
            }
        }
        if (start >= 0) add(start until size)
    }

    private fun read(pcm: RandomAccessFile, first: Long, count: Int): FloatArray {
        val bytes = ByteArray(count * 4)
        pcm.seek(first * 4)
        pcm.readFully(bytes)
        return FloatArray(count).also { ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer().get(it) }
    }

    private fun sigmoid(logit: Float) = 1 / (1 + exp(-logit.coerceIn(-30f, 30f).toDouble()))
}
