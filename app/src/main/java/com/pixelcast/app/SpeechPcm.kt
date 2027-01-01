package com.pixelcast.app

import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Optional bounded integer-ratio PCM optimization; no native handles or model state. */
internal object SpeechPcm {
    data class Block(val output: ShortArray, val carry: FloatArray)
    @Volatile private var available = try {
        System.loadLibrary("n2k02_speech_pcm")
        true
    } catch (_: LinkageError) { false }
      catch (_: SecurityException) { false }

    @JvmStatic private external fun convertNative(
        samples: ShortArray, count: Int, channels: Int, ratio: Int,
        carry: FloatArray, output: ShortArray, next: FloatArray
    ): Boolean

    data class FractionalBlock(val output: ShortArray, val carry: FloatArray, val phase: Double)
    @Volatile private var fractionalAvailable = available

    @JvmStatic private external fun fractionalNative(samples: ShortArray, count: Int, channels: Int,
        sourceRate: Int, phase: Double, carry: FloatArray, output: ShortArray, next: FloatArray, state: LongArray): Boolean

    /** Bounded general rates; publish the new phase/carry only on a checked result. */
    fun fractional(samples: ShortArray, count: Int, channels: Int, sourceRate: Int,
                   phase: Double, carry: FloatArray): FractionalBlock? {
        if (!fractionalAvailable || channels !in 1..8 || sourceRate !in 8000..192000 ||
            samples.size > 262144 || count !in 0..samples.size || count % channels != 0 ||
            carry.size > 16 || !phase.isFinite() || phase < 0.0 || phase >= 1.0) return null
        val total = carry.size + count / channels
        val output = ShortArray((total / (sourceRate.toDouble() / 16000)).toInt() + 1)
        val next = FloatArray(16)
        val state = LongArray(3)
        return try {
            if (!fractionalNative(samples, count, channels, sourceRate, phase, carry, output, next, state)) null
            else {
                val position = Double.fromBits(state[2])
                if (state[0] !in 0L..output.size.toLong() || state[1] !in 0L..next.size.toLong() ||
                    !position.isFinite() || position < 0.0 || position >= 1.0) null
                else FractionalBlock(output.copyOf(state[0].toInt()), next.copyOf(state[1].toInt()), position)
            }
        } catch (_: LinkageError) {
            fractionalAvailable = false
            null
        }
    }

    @Volatile private var directAvailable = available
    @JvmStatic private external fun directNative(data: ByteBuffer, offset: Int, bytes: Int, float: Boolean,
        channels: Int, sourceRate: Int, phase: Double, carry: FloatArray,
        output: ShortArray, next: FloatArray, state: LongArray): Boolean

    /** Borrow the decoder's direct bytes; do not allocate an input ShortArray or retain the buffer. */
    fun direct(data: ByteBuffer, float: Boolean, channels: Int, sourceRate: Int,
               phase: Double, carry: FloatArray): FractionalBlock? {
        val width = if (float) 4 else 2
        val bytes = data.remaining()
        if (!directAvailable || !data.isDirect || data.order() != ByteOrder.nativeOrder() ||
            bytes % width != 0 || bytes / width > 262144 || channels !in 1..8 ||
            bytes / width % channels != 0 || sourceRate !in 8000..192000 ||
            carry.size > 16 || !phase.isFinite() || phase < 0.0 || phase >= 1.0) return null
        val total = carry.size + bytes / width / channels
        val output = ShortArray((total / (sourceRate.toDouble() / 16000)).toInt() + 1)
        val next = FloatArray(16)
        val state = LongArray(3)
        return try {
            if (!directNative(data, data.position(), bytes, float, channels, sourceRate, phase, carry, output, next, state)) null
            else {
                val pos = Double.fromBits(state[2])
                if (state[0] !in 0L..output.size.toLong() || state[1] !in 0L..next.size.toLong() ||
                    !pos.isFinite() || pos < 0.0 || pos >= 1.0) null
                else FractionalBlock(output.copyOf(state[0].toInt()), next.copyOf(state[1].toInt()), pos)
            }
        } catch (_: LinkageError) {
            directAvailable = false
            null
        }
    }

    @JvmStatic private external fun groupNative(words: LongArray, out: IntArray): Int

    /** Sorted numeric metadata, no recognized text or native handles. */
    fun group(words: List<SpokenWord>): IntArray? {
        if (!available || words.size !in 1..100_000) return null
        val metadata = LongArray(words.size * 4)
        words.forEachIndexed { i, word ->
            val at = i * 4
            metadata[at] = word.startMs
            metadata[at + 1] = word.endMs
            metadata[at + 2] = word.text.length.toLong()
            metadata[at + 3] = word.confidence.toRawBits().toLong() and 0xffffffffL
        }
        val result = IntArray(words.size * 2)
        return try {
            val count = groupNative(metadata, result)
            if (count !in 0..words.size) null else {
                var previous = 0
                for (i in 0 until count) {
                    val start = result[2 * i]
                    val end = result[2 * i + 1]
                    if (start < previous || end <= start || end > words.size) return null
                    previous = end
                }
                result.copyOf(count * 2)
            }
        } catch (_: LinkageError) {
            // The PCM entry point may still be usable in an older native library.
            null
        }
    }

    fun convert(samples: ShortArray, count: Int, channels: Int, ratio: Int, carry: FloatArray): Block? {
        if (!available || channels !in 1..8 || ratio !in 1..6 ||
            samples.size > 262144 || count !in 0..samples.size || count % channels != 0 || carry.size > ratio) return null
        val total = carry.size + count / channels
        val outputCount = (total - 1).coerceAtLeast(0) / ratio
        val output = ShortArray(outputCount)
        val next = FloatArray(total - outputCount * ratio)
        return try {
            if (convertNative(samples, count, channels, ratio, carry, output, next)) Block(output, next) else null
        } catch (_: LinkageError) {
            available = false
            null
        }
    }
}
