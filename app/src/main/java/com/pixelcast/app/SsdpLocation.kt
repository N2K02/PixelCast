package com.pixelcast.app

/** Parse only the received datagram; decode only the selected header on the Rust path. */
internal object SsdpLocation {
    fun parse(bytes: ByteArray, length: Int, nativeEnabled: Boolean = true): String? {
        if (length !in 0..bytes.size) return null
        if (nativeEnabled) CastNative.location(bytes, length)?.let { result ->
            if (result == -1L) return null
            val start = (result ushr 32).toInt()
            val end = result.toInt()
            return String(bytes, start, end - start, Charsets.ISO_8859_1)
        }
        return String(bytes, 0, length, Charsets.ISO_8859_1).lineSequence()
            .firstOrNull { it.startsWith("LOCATION:", ignoreCase = true) }
            ?.substringAfter(':')
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
    }
}
