package com.pixelcast.app

import org.junit.Assert.*
import org.junit.Test
import kotlin.random.Random

class RustCueGroupingTest {
    @Test fun randomizedExactParityAndNativeExecution() {
        val random = Random(4217)
        val requireNative = System.getProperty("speech.native", "true").toBoolean()
        repeat(200) {
            var start = 0L
            val words = List(random.nextInt(1, 800)) { index ->
                start += random.nextLong(0, 1000)
                val candidate = when(index % 7) {
                    0 -> "a".repeat(random.nextInt(1, 100))
                    1 -> "世界"
                    2 -> "é".repeat(20)
                    3 -> "😀"
                    else -> "synthetic-$index"
                }
                SpokenWord(start, start + random.nextLong(0, 800), candidate,
                    listOf(0f, 0.49f, 0.5f, 0.51f, 0.8f, 1f)[random.nextInt(6)])
            }.shuffled(random)
            var used = false
            val expected = SpokenSubtitles.cues(words, nativeEnabled = false)
            val actual = SpokenSubtitles.cues(words, onNative = { used = true })
            assertEquals(expected, actual)
            assertEquals(requireNative, used)
        }
    }
    @Test fun invalidNativeInputFallsBackPrecisely() {
        val words = listOf(SpokenWord(-1, 2, "synthetic"), SpokenWord(4, 5, "noise", Float.NaN))
        var native = false
        assertEquals(SpokenSubtitles.cues(words, nativeEnabled = false),
            SpokenSubtitles.cues(words, onNative = { native = true }))
        assertFalse(native)
    }
    @Test fun rawJniRejectsMalformedShapeAndNonfiniteConfidence() {
        if (!System.getProperty("speech.native", "true").toBoolean()) return
        val method = SpeechPcm::class.java.getDeclaredMethod("groupNative", LongArray::class.java,
            IntArray::class.java).apply { isAccessible = true }
        val actual = intArrayOf(77,88)
        val nan = Float.NaN.toRawBits().toLong() and 0xffffffffL
        assertEquals(-1, method.invoke(null, longArrayOf(0L,1L,1L,nan), actual))
        assertArrayEquals(intArrayOf(77,88), actual)
        assertEquals(-1, method.invoke(null, longArrayOf(0L,1L,1L), actual))
        assertEquals(-1, method.invoke(null, longArrayOf(0L,1L,1L,0L), intArrayOf(1)))
        assertEquals(-1, method.invoke(null, null, actual))
        val bits = 1f.toRawBits().toLong() and 0xffffffffL
        assertEquals(1, method.invoke(null, longArrayOf(0L,1L,1L,bits), actual))
        assertArrayEquals(intArrayOf(0,1), actual)
    }
}
