package com.pixelcast.app

import android.util.Log
import dev.n2k02.networkcore.lan.ServerRange
import java.util.concurrent.atomic.AtomicBoolean

/** Optional verified shared LAN parser; app-owned RangeParser/HttpRange retains the
 * original Kotlin fallback and HTTP/auth/permission semantics. No media bytes cross JNI. */
internal object RustHttpRange {
    private val reported = AtomicBoolean()
    val available: Boolean get() = ServerRange.isAvailable()

    data class Result(val status: Int, val start: Long, val end: Long)

    fun parse(header: String, size: Long): Result? {
        val result = ServerRange.parse(header, size, ServerRange.Policy.DLNA_COMPAT) ?: return null
        if (result.status !in -1..1 || (result.status == 1 &&
            (result.start < 0 || result.endInclusive < result.start || result.endInclusive >= size))) return null
        if (reported.compareAndSet(false, true)) {
            // Host tests use the actual shared JNI fixture; Android Log is a stub there.
            try { Log.i("RustHttpRange", "native range parser used") } catch (_: RuntimeException) { }
        }
        return Result(result.status, result.start, result.endInclusive)
    }
}
