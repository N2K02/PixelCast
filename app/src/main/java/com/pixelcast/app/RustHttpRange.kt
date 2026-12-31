package com.pixelcast.app

import android.util.Log
import java.util.concurrent.atomic.AtomicBoolean

/** Small JNI boundary. Only bounded ASCII Range headers cross it; the original parser remains
 *  available if the ABI, native library, or input encoding isn't supported. No media bytes cross JNI. */
internal object RustHttpRange {
    private val loaded by lazy {
        try { System.loadLibrary("n2k02_http_range"); true }
        catch (_: LinkageError) { false }
        catch (_: SecurityException) { false }
    }
    private val reported = AtomicBoolean()
    @Volatile private var usable = true
    val available: Boolean get() = loaded && usable

    data class Result(val status: Int, val start: Long, val end: Long)

    fun parse(header: String, size: Long): Result? {
        if (header.length > 4096 || !available) return null
        val bounds = LongArray(2)
        val status = try { parseNative(header, size, bounds) }
        catch (_: LinkageError) { usable = false; return null }
        // The native API is small and checked again on the Kotlin side before serving a file.
        if (status !in -1..1 || (status == 1 &&
            (bounds[0] < 0 || bounds[1] < bounds[0] || bounds[1] >= size))) return null
        if (reported.compareAndSet(false, true)) {
            // Host unit tests have no Android logger; do not let the stub make parsing fail.
            try { Log.i("RustHttpRange", "native range parser used") } catch (_: RuntimeException) { }
        }
        return Result(status, bounds[0], bounds[1])
    }

    private external fun parseNative(header: String, size: Long, bounds: LongArray): Int
}
