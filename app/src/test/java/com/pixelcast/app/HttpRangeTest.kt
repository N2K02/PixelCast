package com.pixelcast.app

import org.junit.Assert.assertEquals
import org.junit.Test

class HttpRangeTest {
    private fun parse(header: String?, total: Long = 1000) = HttpRange.parse(header, total)

    @Test fun ordinaryRanges() {
        assertEquals(HttpRange.Full, parse(null))
        assertEquals(HttpRange.Part(0, 999), parse("bytes=0-"))
        assertEquals(HttpRange.Part(200, 299), parse("bytes=200-299"))
        assertEquals(HttpRange.Part(200, 999), parse("bytes=200-5000"))
        assertEquals(HttpRange.Part(500, 999), parse("bytes=-500"))
        assertEquals(HttpRange.Part(0, 999), parse("bytes=-5000"))
        assertEquals(100L, HttpRange.Part(200, 299).length)
    }

    @Test fun impossibleRangesAreRefused() {
        assertEquals(HttpRange.Unsatisfiable, parse("bytes=1000-"))
        assertEquals(HttpRange.Unsatisfiable, parse("bytes=300-200"))
        assertEquals(HttpRange.Unsatisfiable, parse("bytes=-0"))
        assertEquals(HttpRange.Unsatisfiable, parse("bytes=0-", total = 0))
        assertEquals(HttpRange.Unsatisfiable, parse(null, total = -1))
    }

    /** These used to throw on the connection thread and close the whole app. */
    @Test fun hugeOrMalformedNumbersNeverThrow() {
        assertEquals(HttpRange.Unsatisfiable, parse("bytes=99999999999999999999999-"))
        assertEquals(HttpRange.Part(0, 999), parse("bytes=0-99999999999999999999999"))
        assertEquals(HttpRange.Part(0, 999), parse("bytes=-99999999999999999999999"))
        listOf("", "bytes=", "bytes=-", "items=0-5", "bytes=a-b", "bytes=0-1,5-6").forEach {
            assertEquals(it, HttpRange.Full, parse(it))
        }
    }
}
