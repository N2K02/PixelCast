package com.pixelcast.app

/** Native bounded cast-session decisions; the service retains actual state/side effects. */
internal object CastNative {
    val available = try { System.loadLibrary("n2k02_speech_pcm"); true }
        catch (_: LinkageError) { false } catch (_: SecurityException) { false }
    @JvmStatic private external fun pollNative(state: Int, flags: Int, reached: Long, duration: Long): Int
    @JvmStatic private external fun locationNative(bytes: ByteArray, length: Int): Long
    @JvmStatic private external fun tagNative(xml: String, name: String): Long
    @JvmStatic private external fun policyNative(op: Int, a: Long, b: Long, flags: Int): Long

    @Volatile var pollUsed = false
        private set
    @Volatile var soapUsed = false
        private set
    @Volatile var restUsed = false
        private set

    const val IGNORE = 0
    const val PLAYING = 1
    const val PAUSED = 2
    const val STOPPED = 3
    const val NEXT = 4
    const val FINISHED = 5
    const val POSITION_ONLY = 6

    fun poll(state: String, started: Boolean, ended: Boolean, next: Boolean,
             reached: Long, duration: Long, position: Boolean, nativeEnabled: Boolean = true): Int {
        if (nativeEnabled && available) {
            val stateId = when (state) {
                "PLAYING" -> 0; "PAUSED_PLAYBACK" -> 1
                "STOPPED", "NO_MEDIA_PRESENT" -> 2; else -> 3
            }
            val flags = (if (started) 1 else 0) or (if (ended) 2 else 0) or
                (if (next) 4 else 0) or (if (position) 8 else 0)
            val result = try { pollNative(stateId, flags, reached, duration) } catch (_: LinkageError) { -1 }
            if (result in IGNORE..POSITION_ONLY) { pollUsed = true; return result }
        }
        return when (state) {
            "PLAYING" -> PLAYING
            "PAUSED_PLAYBACK" -> PAUSED
            "STOPPED", "NO_MEDIA_PRESENT" -> if (!started || ended) IGNORE else
                if (!ResumePolicy.finished(reached, duration, nativeEnabled = false)) STOPPED
                else if (next) NEXT else FINISHED
            else -> if (position && !ended) POSITION_ONLY else IGNORE
        }
    }

    /** null means unsupported; -1 intentionally no tag. */
    fun tag(xml: String, name: String): Long? {
        if (!available || xml.length > 262144 || name.length !in 1..64) return null
        val result = try { tagNative(xml, name) } catch (_: LinkageError) { -2L }
        if (result == -2L) return null
        soapUsed = true
        return result
    }

    /** -1 is a verified no-header result; null means use the managed parser. */
    fun location(bytes: ByteArray, length: Int): Long? {
        if (!available || length !in 0..8192 || length > bytes.size) return null
        val result = try { locationNative(bytes, length) } catch (_: LinkageError) { -2L }
        if (result == -1L) return result
        if (result < 0) return null
        val start = (result ushr 32).toInt()
        val end = result.toInt()
        return result.takeIf { start in 0 until end && end <= length }
    }

    fun policy(op: Int, a: Long = 0, b: Long = 0, flags: Int = 0, nativeEnabled: Boolean = true): Long? {
        if (!available || !nativeEnabled) return null
        val result = try { policyNative(op, a, b, flags) } catch (_: LinkageError) { Long.MIN_VALUE }
        if (result == Long.MIN_VALUE) return null
        if (op in 4..6) restUsed = true
        return result
    }
}
