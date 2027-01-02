package com.pixelcast.app

import org.junit.Assert.*
import dev.n2k02.networkcore.lan.ServerRange
import org.junit.Test
import java.lang.management.ManagementFactory
import kotlin.random.Random

class RustHttpRangeTest {
    private fun managed(header: String?, size: Long) = HttpRange.parseKotlin(header, size)
    private fun active(header: String?, size: Long) = HttpRange.parse(header, size)
    private val ordinary = listOf(
        null, "", " ", "bytes=0-9", "bytes=10-", "bytes=-5", "bytes=4-4",
        "bytes=0-9223372036854775807", "bytes=0-9223372036854775808",
        "bytes=-9223372036854775808", "bytes=9223372036854775808-",
        "bytes=000000000000000000001-3", "bytes=30-20", "bytes=-0",
        "bytes=0-1,3-4", "BYTES = 0 - 9", " bytes=3-5 ", "bytes=1 - 5",
        "bytes=-", "bytes=1-2\u0000", "bytes=１-２", "\u00a0bytes=0-5\u00a0",
        "bytes=" + "0".repeat(4096) + "1-2",
    )

    @Test fun actualNativeLibraryMustLoadAndReturnAllResultKinds() {
        assertTrue("Host test must execute the built Rust JNI library", RustHttpRange.available)
        val valid = RustHttpRange.parse("bytes=3-8", 20)!!
        assertEquals(RustHttpRange.Result(1, 3L, 8L), valid)
        assertEquals(-1, RustHttpRange.parse("bytes=20-", 20)!!.status)
        assertEquals(0, RustHttpRange.parse("invalid", 20)!!.status)
        assertEquals(null, RustHttpRange.parse("bytes=é-3", 20))
        assertEquals(null, RustHttpRange.parse("0".repeat(4097), 20))
    }

    @Test fun privateJniBoundaryRejectsNullOversizeAndShortResultWithoutCrashing() {
        val method = ServerRange::class.java.getDeclaredMethod(
            "parseNative", String::class.java, java.lang.Long.TYPE, java.lang.Integer.TYPE, LongArray::class.java)
        method.isAccessible = true
        fun call(header: String?, result: LongArray?): Int =
            method.invoke(null, header, 10L, 1, result) as Int
        assertEquals(-2, method.invoke(null, "bytes=1-2", 10L, 99, LongArray(2)) as Int)
        assertEquals(-2, call(null, LongArray(2)))
        assertEquals(-2, call("bytes=1-2", null))
        assertEquals(-2, call("bytes=1-2", LongArray(1)))
        assertEquals(-2, call("0".repeat(4097), LongArray(2)))
        assertEquals(-2, call("bytes=😃-2", LongArray(2)))
        val out = LongArray(2)
        assertEquals(1, call("bytes=1-2", out))
        assertArrayEquals(longArrayOf(1, 2), out)
    }

    @Test fun nativeAndFallbackAreEquivalentOnBoundaryAndAdversarialHeaders() {
        assertTrue("Host test must execute Rust", RustHttpRange.available)
        val rng = Random(844)
        val headers = ordinary.toMutableList()
        val chars = "bytesBYTES=,-+0 123456789\t\r\n\u000b\u000c\u001cxy"
        repeat(6000) {
            headers += buildString {
                if (rng.nextBoolean()) append("bytes=")
                repeat(rng.nextInt(1, 50)) { append(chars[rng.nextInt(chars.length)]) }
            }
            val start = rng.nextLong(0, Long.MAX_VALUE)
            val end = rng.nextLong(0, Long.MAX_VALUE)
            headers += "bytes=$start-$end"
            headers += "bytes=-$end"
        }
        for (size in listOf(-1L, 0L, 1L, 100L, Long.MAX_VALUE)) {
            for (header in headers) {
                assertEquals("total=$size, header=$header", managed(header, size), active(header, size))
            }
        }
    }

    @Test fun measureNativeAndManagedParserWithTheSameRequests() {
        assertTrue(RustHttpRange.available)
        // Typical seeks plus malformed inputs and very large suffix numbers. Keep generation
        // outside the measured section. Use actual production entry points with native JNI overhead.
        val requests = List(4096) { i ->
            when (i % 7) {
                0 -> "bytes=$i-"
                1 -> "bytes=$i-" + (i + 32767)
                2 -> "bytes=-" + (i + 1)
                3 -> "bytes=$i-" + Long.MAX_VALUE
                4 -> "bytes=$i-" + (i - 1)
                5 -> "bytes=$i-" + (i + 1) + ",2-3"
                else -> "bytes=-9223372036854775808"
            }
        }
        val cpu = ManagementFactory.getThreadMXBean()
        data class Sample(val ns: Double, val cpuNs: Double, val checksum: Long)
        fun sample(native: Boolean, iterations: Int): Sample {
            var checksum = 0L
            val cpuStart = cpu.currentThreadCpuTime
            val start = System.nanoTime()
            repeat(iterations) {
                val header = requests[it and 4095]
                val result = if (native) active(header, 5_000_000) else managed(header, 5_000_000)
                checksum += when (result) { is HttpRange.Part -> result.length; HttpRange.Full -> 5_000_000L; HttpRange.Unsatisfiable -> -1L }
            }
            val elapsed = System.nanoTime() - start
            val cpuElapsed = if (cpuStart >= 0) cpu.currentThreadCpuTime - cpuStart else -1L
            return Sample(elapsed.toDouble() / iterations, cpuElapsed.toDouble() / iterations, checksum)
        }
        repeat(3) {
            assertEquals(sample(false, 50_000).checksum, sample(true, 50_000).checksum)
        }
        val native = mutableListOf<Sample>()
        val kotlin = mutableListOf<Sample>()
        repeat(5) { round ->
            if (round % 2 == 0) {
                kotlin += sample(false, 100_000)
                native += sample(true, 100_000)
            } else {
                native += sample(true, 100_000)
                kotlin += sample(false, 100_000)
            }
            assertEquals(kotlin.last().checksum, native.last().checksum)
        }
        // Observational benchmark, not a flaky timing threshold. File/socket I/O and hardware
        // dominate end-to-end streaming; this only measures request parsing on the desktop JVM.
        println("Range parser benchmark JVM wall ns/request Kotlin=" + kotlin.map { it.ns }.sorted()[2] +
            " Rust+JNI=" + native.map { it.ns }.sorted()[2] + " CPU ns/request Kotlin=" +
            kotlin.map { it.cpuNs }.sorted()[2] + " Rust+JNI=" + native.map { it.cpuNs }.sorted()[2])
    }
}
