package com.pixelcast.app

/**
 * Decides when a cast that isn't playing stops keeping the phone awake. The cast itself stays:
 * Play goes on from the same place, and the TV reading the file wakes the phone again.
 * Used by the cast thread and by the threads that send the file.
 */
internal class PausedRest {
    private var restAt: Long? = null

    /** The phone may sleep: nothing is held for this cast. */
    @Volatile var resting = false
        private set

    /** After every look at the TV. True exactly once per pause: let go of the phone now. */
    @Synchronized
    fun look(playing: Boolean, now: Long): Boolean {
        if (playing) {
            reset()
            return false
        }
        if (resting) return false
        val due = restAt ?: (now + AFTER_MS).also { restAt = it }
        if (now < due) return false
        resting = true
        return true
    }

    /** The TV stopped: nothing left to wait for. */
    @Synchronized
    fun restNow() { resting = true }

    /** The TV reads the file. True once per rest: hold the phone awake to see whether it plays again. */
    @Synchronized
    fun wakeForTv(now: Long): Boolean {
        if (!resting) return false
        resting = false
        restAt = now + GRACE_MS
        return true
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

        /** Where Play goes on: the place the TV was stopped at, the start once finished, else where it paused. */
        fun placeToGoOn(ended: Boolean, continueAt: Long, position: Long): Long = when {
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
