package com.pixelcast.app

import org.json.JSONObject
import kotlin.math.roundToInt

/** One recognized word and where it was said. */
data class SpokenWord(val startMs: Long, val endMs: Long, val text: String, val confidence: Float = 1f)

data class SubtitleCue(val startMs: Long, val endMs: Long, val text: String)

/** Turns recognized words into subtitles that can be read from the sofa. */
internal object SpokenSubtitles {
    const val LINE = 42
    private const val MAX_CHARS = LINE * 2
    private const val PAUSE_MS = 700L
    private const val MAX_MS = 6_000L
    private const val MIN_MS = 1_200L
    /** Music and noise come back as unlikely words; showing them would only distract. */
    private const val MIN_CONFIDENCE = 0.5f

    /** The recognizer's answer for one stretch of speech. */
    fun words(json: String): List<SpokenWord> {
        val list = runCatching { JSONObject(json).optJSONArray("result") }.getOrNull() ?: return emptyList()
        return (0 until list.length()).mapNotNull { i ->
            val word = list.optJSONObject(i) ?: return@mapNotNull null
            val text = word.optString("word").trim()
            val start = word.optDouble("start", -1.0)
            val end = word.optDouble("end", -1.0)
            if (text.isEmpty() || text.startsWith("[") || text.startsWith("<") || start < 0 || end < start) null
            else SpokenWord((start * 1000).toLong(), (end * 1000).toLong(), text, word.optDouble("conf", 1.0).toFloat())
        }
    }

    fun cues(words: List<SpokenWord>): List<SubtitleCue> {
        val groups = mutableListOf<MutableList<SpokenWord>>()
        for (word in words.sortedBy { it.startMs }) {
            val group = groups.lastOrNull()
            val previous = group?.lastOrNull()
            val starts = previous == null || word.startMs - previous.endMs >= PAUSE_MS ||
                word.endMs - group.first().startMs > MAX_MS ||
                group.sumOf { it.text.length + 1 } + word.text.length > MAX_CHARS
            if (starts) groups += mutableListOf(word) else group!! += word
        }
        val spoken = groups.filter { g -> g.map { it.confidence }.average() >= MIN_CONFIDENCE }
        return spoken.mapIndexed { i, group ->
            val start = group.first().startMs
            val next = spoken.getOrNull(i + 1)?.first()?.startMs ?: Long.MAX_VALUE
            // Stay long enough to be read, but never into the next one.
            SubtitleCue(start, maxOf(group.last().endMs, start + MIN_MS).coerceAtMost(next), wrap(group.joinToString(" ") { it.text }))
        }
    }

    /** Two lines of similar length are easier to read than one long and one short. */
    private fun wrap(text: String): String {
        val shown = text.replaceFirstChar { it.uppercase() }
        if (shown.length <= LINE) return shown
        val middle = shown.length / 2
        val cut = shown.indices.filter { shown[it] == ' ' }.minByOrNull { kotlin.math.abs(it - middle) } ?: return shown
        return shown.substring(0, cut) + "\n" + shown.substring(cut + 1)
    }

    fun srt(cues: List<SubtitleCue>): String = buildString {
        cues.forEachIndexed { i, cue ->
            append(i + 1).append('\n').append(time(cue.startMs)).append(" --> ").append(time(cue.endMs)).append('\n')
            append(cue.text).append("\n\n")
        }
    }

    private fun time(ms: Long): String =
        "%02d:%02d:%02d,%03d".format(java.util.Locale.ROOT, ms / 3_600_000, ms / 60_000 % 60, ms / 1_000 % 60, ms % 1_000)
}

/** Any film sound becomes what the recognizer listens to: one channel, 16,000 samples a second. */
internal class SpeechAudio(sourceRate: Int, private val channels: Int) {
    init { require(sourceRate > 0 && channels > 0) }
    private val step = sourceRate.toDouble() / RATE
    /** Source frames not used up yet, and where in them the next output sample starts. */
    private var waiting = FloatArray(0)
    private var position = 0.0

    /** [samples] holds whole frames, the channels interleaved. */
    fun convert(samples: ShortArray, count: Int = samples.size): ShortArray {
        val frames = count / channels
        val source = waiting.copyOf(waiting.size + frames)
        for (f in 0 until frames) {
            var sum = 0f
            for (c in 0 until channels) sum += samples[f * channels + c]
            source[waiting.size + f] = sum / channels
        }
        val out = ShortArray((source.size / step).toInt() + 1)
        var n = 0
        // Each output sample is the average of the source it covers: skipping some would add noise.
        while (position + maxOf(step, 1.0) + 1 <= source.size) {
            out[n++] = average(source, position, position + step).roundToInt()
                .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
            position += step
        }
        val used = position.toInt().coerceAtMost(source.size)
        waiting = source.copyOfRange(used, source.size)
        position -= used
        return out.copyOf(n)
    }

    private fun average(source: FloatArray, from: Double, to: Double): Double {
        if (step < 1.0) { // Fewer source samples than needed: draw a line between them.
            val i = from.toInt()
            return source[i] + (source[i + 1] - source[i]) * (from - i)
        }
        var sum = 0.0
        var i = from.toInt()
        while (i < to) {
            sum += source[i] * (minOf(to, i + 1.0) - maxOf(from, i.toDouble()))
            i++
        }
        return sum / (to - from)
    }

    companion object { const val RATE = 16_000 }
}

/** Keeps the recognizer's clock on the film's clock when the sound starts late or has holes. */
internal class SpeechClock {
    private var fed = 0L

    /** @return how many silent samples belong before sound that starts at [startMs]. */
    fun silenceBefore(startMs: Long): Int {
        val missing = startMs * SpeechAudio.RATE / 1_000 - fed
        return if (missing > SpeechAudio.RATE / 20) missing.coerceAtMost(Int.MAX_VALUE.toLong()).toInt() else 0
    }

    fun add(samples: Int) { fed += samples }
}
