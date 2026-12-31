package com.pixelcast.app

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
