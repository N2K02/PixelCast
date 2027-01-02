package com.pixelcast.app

import org.junit.Assert.*
import org.junit.Test
import kotlin.random.Random

class SsdpLocationTest {
    @Test fun actualNativeAndMalformedBoundary() {
        if (!System.getProperty("speech.native", "true").toBoolean()) return
        assertTrue("Host parity must execute the built Rust library", CastNative.available)
        val method = CastNative::class.java.getDeclaredMethod("locationNative", ByteArray::class.java, Int::class.javaPrimitiveType)
        method.isAccessible = true
        fun call(bytes: ByteArray?, length: Int) = method.invoke(null, bytes, length) as Long
        val valid = "LOCATION:http://tv/a.xml".toByteArray()
        assertEquals(-2L, call(null, 0))
        assertEquals(-2L, call(valid, -1))
        assertEquals(-2L, call(valid, valid.size + 1))
        assertEquals(-2L, call(ByteArray(8193), 8193))
        assertEquals(-1L, call(ByteArray(8192), 8192))
        assertEquals(-1L, call(valid, 8))
        assertEquals((9L shl 32) or valid.size.toLong(), call(valid, valid.size))
    }

    @Test fun receivedPrefixAndHeaderSemantics() {
        val packets = listOf(
            "HTTP/1.1 200 OK\r\nLoCaTiOn:\t\u00a0http://tv/é.xml\u00a0 \rLOCATION:second",
            "LOCATION: \r\nLOCATION:second", " LOCATION:no\nLOCATION:yes",
            "LOCATION:\u0085", "LOCATION:yes", "X-LOCATION:no\rLOCATIONX:no", ""
        )
        for (packet in packets) {
            val bytes = packet.toByteArray(Charsets.ISO_8859_1)
            for (length in 0..bytes.size) {
                assertEquals("prefix=$length", SsdpLocation.parse(bytes, length, false),
                    SsdpLocation.parse(bytes, length))
                if (CastNative.available) assertNotNull(CastNative.location(bytes, length))
            }
        }
        val backing = ByteArray(8192) { 0x41 }
        val prefix = "LOCATION:http://tv/description.xml\r\n".toByteArray()
        prefix.copyInto(backing)
        assertEquals("http://tv/description.xml", SsdpLocation.parse(backing, prefix.size))
        assertNull(SsdpLocation.parse(backing, -1))
        assertNull(SsdpLocation.parse(backing, backing.size + 1))
        assertNull(CastNative.location(ByteArray(8193), 8193))
    }

    @Test fun latin1AndMalformedDatagramsMatchManaged() {
        for (c in 0..255) {
            val packet = byteArrayOf(*"LOCATION:".toByteArray(), c.toByte(), 88, c.toByte())
            assertEquals("byte=$c", SsdpLocation.parse(packet, packet.size, false), SsdpLocation.parse(packet, packet.size))
        }
        val random = Random(191)
        val pieces = listOf("LOCATION:", "LoCaTiOn:", "X-LOCATION:", "a", " ", "://", "\r", "\n", "\r\n", "\u001c", "\u00a0", "é")
        repeat(4_000) {
            val packet = buildString { repeat(random.nextInt(1, 90)) { append(pieces.random(random)) } }
                .toByteArray(Charsets.ISO_8859_1)
            val length = random.nextInt(packet.size + 1)
            assertEquals(SsdpLocation.parse(packet, length, false), SsdpLocation.parse(packet, length))
        }
    }
}
