package com.pixelcast.app
import org.junit.Assert.*
import org.junit.Test
import kotlin.random.Random
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.roundToInt

class SpeechPcmHostTest {
    @Test fun directDecoderBuffersMatchManagedAcrossRatesOffsetAndFloat() {
        val random = Random(2814)
        val required = System.getProperty("speech.native", "true").toBoolean()
        for (float in listOf(false, true)) for (rate in listOf(8000, 16000, 24000, 44100, 48000, 96000, 192000))
            for (channels in listOf(1, 2, 3, 6, 8)) {
                val candidate = SpeechAudio(rate, channels)
                val fallback = SpeechAudio(rate, channels, nativeEnabled = false)
                repeat(35) { block ->
                    val width = if (float) 4 else 2
                    val count = random.nextInt(1, 500) * channels
                    val offset = listOf(0,3,8)[block % 3]
                    val data = ByteBuffer.allocateDirect(offset + count * width + 11).order(ByteOrder.nativeOrder())
                    data.position(offset)
                    repeat(count) { i ->
                        if (float) data.putFloat(when(i % 19) {
                            0 -> Float.NaN; 1 -> Float.POSITIVE_INFINITY; 2 -> Float.NEGATIVE_INFINITY
                            else -> random.nextFloat() * 4f - 2f
                        }) else data.putShort(random.nextInt(-32768,32768).toShort())
                    }
                    data.limit(data.position()); data.position(offset)
                    val expected = fallback.convert(data, float)
                    val found = candidate.convert(data, float)
                    assertArrayEquals("rate=$rate channels=$channels float=$float block=$block", expected, found)
                    assertEquals(offset, data.position()); assertEquals(offset + count * width, data.limit())
                }
                assertEquals(required, candidate.usedDirectNative)
                assertFalse(fallback.usedDirectNative)
            }
    }

    @Test fun malformedDirectAndHeapFallback() {
        val direct = ByteBuffer.allocateDirect(10).order(ByteOrder.nativeOrder())
        val heap = ByteBuffer.allocate(10).order(ByteOrder.nativeOrder())
        val old = SpeechAudio(44100, 1, nativeEnabled = false)
        val candidate = SpeechAudio(44100, 1)
        for (buffer in listOf(heap, direct.order(ByteOrder.nativeOrder().let { if (it==ByteOrder.BIG_ENDIAN) ByteOrder.LITTLE_ENDIAN else ByteOrder.BIG_ENDIAN }))) {
            assertArrayEquals(old.convert(buffer, false), candidate.convert(buffer, false))
            assertFalse(candidate.usedDirectNative)
        }
        if (!System.getProperty("speech.native", "true").toBoolean()) return
        val method = SpeechPcm::class.java.getDeclaredMethod("directNative", ByteBuffer::class.java,
            Int::class.javaPrimitiveType, Int::class.javaPrimitiveType, Boolean::class.javaPrimitiveType,
            Int::class.javaPrimitiveType, Int::class.javaPrimitiveType, Double::class.javaPrimitiveType,
            FloatArray::class.java, ShortArray::class.java, FloatArray::class.java, LongArray::class.java)
            .apply { isAccessible = true }
        val output = ShortArray(9) { 77 }
        val next = FloatArray(16)
        val state = longArrayOf(9, 9, 9)
        fun call(data: ByteBuffer=direct, offset: Int=0, len: Int=8) =
            method.invoke(null, data, offset, len, false, 1, 8000, 0.0, floatArrayOf(), output, next, state) as Boolean
        assertFalse(call(heap))
        assertFalse(call(offset=-1))
        assertFalse(call(offset=3))
        assertFalse(call(len=7))
        assertFalse(call(len=Int.MAX_VALUE))
        assertArrayEquals(ShortArray(9) {77}, output)
        assertArrayEquals(longArrayOf(9,9,9),state)
        assertTrue(call())
    }

    @Test fun exactIntegerRatiosAcrossChunkBoundaries() {
        val random = Random(13514)
        val expectedNative = System.getProperty("speech.native", "true").toBoolean()
        for (ratio in 1..6) for (channels in 1..8) {
            val old = OriginalSpeechAudio(16000 * ratio, channels)
            val candidate = SpeechAudio(16000 * ratio, channels)
            val managed = SpeechAudio(16000 * ratio, channels, nativeEnabled = false)
            repeat(120) {
                val count = random.nextInt(0, 257) * channels
                val input = ShortArray(count + channels) { random.nextInt(-32768, 32768).toShort() }
                val expected = old.convert(input, count)
                assertArrayEquals("ratio=$ratio channels=$channels chunk=$it", expected, candidate.convert(input, count))
                assertArrayEquals("forced managed fallback", expected, managed.convert(input, count))
            }
            assertEquals(expectedNative, candidate.usedNative)
            assertFalse(managed.usedNative)
        }
    }

    @Test fun unsupportedUsesIdenticalManagedPath() {
        val input = ShortArray(4096) { (it * 771).toShort() }
        for ((rate,channels) in listOf(4000 to 1, 200000 to 2, 48000 to 9)) {
            val old = OriginalSpeechAudio(rate, channels)
            val candidate = SpeechAudio(rate, channels)
            repeat(10) { assertArrayEquals(old.convert(input), candidate.convert(input)) }
            assertFalse(candidate.usedNative)
        }
    }

    @Test fun fractionalRatesMatchOriginalAcrossRandomChunksAndPhase() {
        val random = Random(71825)
        val required = System.getProperty("speech.native", "true").toBoolean()
        for (rate in listOf(8000, 11025, 22050, 24000, 44100, 88200, 112000, 176400, 192000)) {
            for (channels in listOf(1,2,6,8)) {
                val old = OriginalSpeechAudio(rate, channels)
                val native = SpeechAudio(rate, channels)
                val managed = SpeechAudio(rate, channels, nativeEnabled = false)
                repeat(140) {
                    val count = random.nextInt(0, 401) * channels
                    val input = ShortArray(count + channels) { random.nextInt(-32768,32768).toShort() }
                    val expected = old.convert(input,count)
                    assertArrayEquals("rate="+rate+" channels="+channels+" chunk="+it,expected,native.convert(input,count))
                    assertArrayEquals(expected,managed.convert(input,count))
                }
                assertEquals(required,native.usedFractionalNative)
                assertFalse(managed.usedFractionalNative)
            }
        }
    }

    @Test fun malformedFractionalMetadataAndAliasesAreRejected() {
        if (!System.getProperty("speech.native", "true").toBoolean()) return
        val method = SpeechPcm::class.java.getDeclaredMethod("fractionalNative", ShortArray::class.java,
            Int::class.javaPrimitiveType, Int::class.javaPrimitiveType, Int::class.javaPrimitiveType,
            Double::class.javaPrimitiveType, FloatArray::class.java, ShortArray::class.java,
            FloatArray::class.java, LongArray::class.java).apply { isAccessible = true }
        val input = shortArrayOf(0,100,200,300)
        val out = ShortArray(9) { 77 }
        val next = FloatArray(16) { 88f }
        val state = longArrayOf(9,9,9)
        fun call(rate:Int=8000,phase:Double=0.0,carry:FloatArray=floatArrayOf(),output:ShortArray=out) =
            method.invoke(null,input,4,1,rate,phase,carry,output,next,state) as Boolean
        assertFalse(call(7999))
        assertFalse(call(phase=Double.NaN))
        assertFalse(call(phase=1.0))
        assertFalse(call(carry=floatArrayOf(Float.NaN)))
        assertFalse(call(output=input))
        assertArrayEquals(ShortArray(9) {77},out)
        assertArrayEquals(longArrayOf(9,9,9),state)
        assertTrue(call())
        assertArrayEquals(shortArrayOf(0,50,100,150,200),out.copyOf(5))
        assertEquals(5L,state[0])
        assertEquals(2L,state[1])
        assertEquals(0.5,Double.fromBits(state[2]),0.0)
    }

    @Test fun cancellationDuringGapAndOverflowFailCleanly() {
        val clock = SpeechClock()
        var calls = 0
        var buffer: ShortArray? = null
        assertThrows(InterruptedException::class.java) {
            clock.feedSilenceBefore(60_000, { calls >= 3 }) { silence, count ->
                if (buffer == null) buffer = silence else assertSame(buffer, silence)
                assertEquals(16000, count)
                assertTrue(silence.all { it == 0.toShort() })
                clock.add(count)
                calls++
            }
        }
        assertEquals(3, calls)
        assertEquals(16000, clock.silenceBefore(4000))
        assertThrows(ArithmeticException::class.java) { clock.silenceBefore(Long.MAX_VALUE) }
        assertThrows(IllegalArgumentException::class.java) { clock.silenceBefore(3_000_000_000L) }
    }

    @Test fun rawJniRejectsWrongShapesAndAliasing() {
        if (!System.getProperty("speech.native", "true").toBoolean()) return
        val method = SpeechPcm::class.java.getDeclaredMethod("convertNative", ShortArray::class.java,
            Int::class.javaPrimitiveType, Int::class.javaPrimitiveType, Int::class.javaPrimitiveType,
            FloatArray::class.java, ShortArray::class.java, FloatArray::class.java).apply { isAccessible = true }
        fun call(input: ShortArray?, count: Int, ch: Int, ratio: Int, carry: FloatArray, out: ShortArray, next: FloatArray) =
            method.invoke(null, input, count, ch, ratio, carry, out, next) as Boolean
        val input = shortArrayOf(1,2,3,4)
        val out = shortArrayOf(77)
        val next = floatArrayOf(88f,99f)
        assertFalse(call(null,4,1,2,floatArrayOf(),out,next))
        assertFalse(call(input,5,1,2,floatArrayOf(),out,next))
        assertFalse(call(ShortArray(262145),4,1,2,floatArrayOf(),out,next))
        assertFalse(call(input,4,0,2,floatArrayOf(),out,next))
        assertFalse(call(input,4,1,7,floatArrayOf(),out,next))
        assertFalse(call(input,4,1,2,floatArrayOf(),input,next))
        assertFalse(call(input,3,1,2,floatArrayOf(Float.NaN),out,next))
        assertArrayEquals(shortArrayOf(77),out)
        assertArrayEquals(floatArrayOf(88f,99f),next,0f)
        assertTrue(call(input,4,1,2,floatArrayOf(),out,next))
        assertArrayEquals(shortArrayOf(2),out)
        assertArrayEquals(floatArrayOf(3f,4f),next,0f)
    }
}

/** Exact previous implementation for differential parity across decoder chunks. */
private class OriginalSpeechAudio(sourceRate: Int, private val channels: Int) {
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

