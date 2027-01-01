package com.pixelcast.app

/** When a stop counts as "finished", and which positions are worth going back to. */
internal object ResumePolicy {
    private const val MIN_POSITION_MS = 60_000L
    private const val MIN_DURATION_MS = 5 * 60_000L
    private const val END_MARGIN_MS = 60_000L

    /** Seconds of slack: TVs report whole seconds, and some stop a little before the very end. */
    private const val FINISH_SLACK_MS = 15_000L

    /** Songs and short clips simply start over; so does something watched to the credits. */
    fun worthKeeping(positionMs: Long, durationMs: Long): Boolean =
        CastNative.policy(2, positionMs, durationMs)?.let { it == 1L } ?:
        (durationMs >= MIN_DURATION_MS && positionMs >= MIN_POSITION_MS && positionMs < durationMs - END_MARGIN_MS)

    /** The TV stopped by itself at the end, as opposed to someone pressing Stop on the TV remote. */
    fun finished(lastPositionMs: Long, durationMs: Long, nativeEnabled: Boolean = true): Boolean =
        CastNative.policy(3, lastPositionMs, durationMs, nativeEnabled = nativeEnabled)?.let { it == 1L } ?:
        (durationMs > 0 && lastPositionMs >= durationMs - minOf(FINISH_SLACK_MS, durationMs / 2))
}

