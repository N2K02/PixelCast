package com.pixelcast.app

/**
 * Decides when a cast that isn't playing stops keeping the phone awake. The cast itself stays:
 * Play goes on from the same place, and the TV reading the file wakes the phone again.
 * Used by the cast thread and by the threads that send the file. Letting go and taking hold happen
 * under one lock with the decision: otherwise the TV could wake the phone between "it may sleep"
 * and the release, and the release would then take away what the TV just asked for.
 */
internal class PausedRest(private val nativeEnabled: Boolean = true) {
    private var restAt: Long? = null
    @Volatile private var readAt: Long? = null

    /** The phone may sleep: nothing is held for this cast. */
    @Volatile var resting = false
        private set

    /** After every look at the TV. True exactly once per pause, after [letGo] let go of the phone. */
    @Synchronized
    fun look(playing: Boolean, now: Long, letGo: () -> Unit): Boolean {
        if (playing) {
            reset()
            return false
        }
        if (resting) return false
        val decision = CastNative.policy(4, now, restAt ?: -1L, nativeEnabled = nativeEnabled)
        if (decision != null) {
            if (decision >= 0L) { restAt = decision; return false }
            if (decision != -4L) return false
        } else {
            val due = restAt ?: (now + AFTER_MS).also { restAt = it }
            if (now < due) return false
        }
        // First resting, then the last read: the TV does it the other way round, so one of the two notices.
        resting = true
        // Keep the original volatile ordering: publish resting before reading
        // the last access, so a concurrent TV read either delays rest or waits on this lock.
        val lastRead = readAt
        val nativeGrace = CastNative.policy(5, now, lastRead ?: -1L, nativeEnabled = nativeEnabled)
        val grace = nativeGrace?.takeIf { it >= 0L }
            ?: if (nativeGrace == null && lastRead != null && now - lastRead < JUST_READ_MS) now + GRACE_MS else null
        if (grace != null) {
            resting = false
            restAt = grace
            return false
        }
        letGo()
        return true
    }

    /** The TV stopped: nothing left to wait for. */
    @Synchronized
    fun restNow(letGo: () -> Unit) {
        resting = true
        letGo()
    }

    /** The TV reads the file. True once per rest, after [hold] held the phone awake to see whether it plays again. */
    fun wakeForTv(now: Long, hold: () -> Unit): Boolean {
        readAt = now
        if (!resting) return false // The usual case, for every piece of the file.
        synchronized(this) {
            if (!resting) return false
            resting = false
            restAt = CastNative.policy(6, now, nativeEnabled = nativeEnabled) ?: (now + GRACE_MS)
            hold()
            return true
        }
    }

    @Synchronized
    fun reset() {
        resting = false
        restAt = null
    }

    companion object {
        /** Long enough for a phone call or the door, without the TV or the phone noticing anything. */
        const val AFTER_MS = 5 * 60_000L

        /** A TV that only tops up its buffer goes back to waiting. */
        const val GRACE_MS = 60_000L

        /** A paused TV that read this recently isn't left alone yet. */
        const val JUST_READ_MS = 10_000L

        /** Where Play goes on: the place the TV was stopped at, the start once finished, else where it paused. */
        fun placeToGoOn(ended: Boolean, continueAt: Long, position: Long): Long =
            CastNative.policy(7, continueAt, position, if (ended) 1 else 0) ?: when {
            continueAt > 0 -> continueAt
            ended -> 0L
            else -> position
        }

        /** What a waiting cast says in its notification. */
        fun waitingText(message: String, tvName: String): String =
            if (message == PAUSED) "Paused on $tvName" else message

        const val PAUSED = "Paused"

        /** Shown when Android ended the cast by itself. [place] is what the next cast goes on from. */
        fun endedText(title: String, place: Long): String =
            if (place > 0) "Cast $title again to go on from ${formatTime(place)}." else "Cast $title again to go on."
    }
}
