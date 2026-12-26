package com.pixelcast.app

/**
 * Cast position stays accurate via elapsedRealtime interpolation.
 * Poll a playing TV every second for prompt state changes; paused or stopped
 * sessions only require a five-second remote-state/volume refresh.
 */
internal object CastPollingPolicy {
    fun delaySeconds(active: Boolean, playing: Boolean): Long? = when {
        !active -> null
        playing -> 1L
        else -> 5L
    }
}

/** What the TV is doing. It takes two questions, and the video can end between them. */
internal data class TvMoment(val state: String, val positionMs: Long?, val durationMs: Long?) {
    companion object {
        /**
         * The place is asked first. The other way round, a video that ends in between looks like it
         * plays at 0:00, and its end is then taken for someone pressing Stop at the beginning.
         */
        fun read(place: () -> Pair<Long?, Long?>, state: () -> String): TvMoment {
            val (position, duration) = place()
            return TvMoment(state(), position, duration)
        }
    }
}
