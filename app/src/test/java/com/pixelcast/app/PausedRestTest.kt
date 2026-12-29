package com.pixelcast.app

import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import org.junit.Assert.*
import org.junit.Test

class PausedRestTest {
    private val minute = 60_000L

    @Test fun aShortPauseChangesNothing() {
        val rest = PausedRest()
        assertFalse(rest.look(playing = true, now = 0) { })
        for (second in 1..299 step 5) assertFalse(rest.look(playing = false, now = second * 1000L) { })
        assertFalse(rest.resting)
        assertFalse(rest.look(playing = true, now = 300_000) { })
        // The next pause gets its own five minutes.
        assertFalse(rest.look(playing = false, now = 301_000) { })
        assertFalse(rest.look(playing = false, now = 301_000 + 5 * minute - 1) { })
        assertTrue(rest.look(playing = false, now = 301_000 + 5 * minute) { })
    }

    @Test fun aLongPauseLetsGoOnceAfterFiveMinutes() {
        val rest = PausedRest()
        rest.look(playing = false, now = 1000) { }
        assertTrue(rest.look(playing = false, now = 1000 + 5 * minute) { })
        assertTrue(rest.resting)
        assertFalse(rest.look(playing = false, now = 6 * 60 * minute) { })
        assertTrue(rest.resting)
        rest.look(playing = true, now = 6 * 60 * minute + 1) { }
        assertFalse(rest.resting)
    }

    @Test fun theTvReadingTheFileWakesThePhoneForAMinute() {
        val rest = PausedRest()
        assertFalse("not while awake", rest.wakeForTv(0) { })
        rest.look(playing = false, now = 0) { }
        rest.look(playing = false, now = 5 * minute) { }
        assertTrue(rest.wakeForTv(8 * minute) { })
        assertFalse("only the first of many reads", rest.wakeForTv(8 * minute + 1) { })
        // It only filled its buffer: back to rest.
        assertFalse(rest.look(playing = false, now = 9 * minute - 1) { })
        assertTrue(rest.look(playing = false, now = 9 * minute) { })
        // It plays again: awake for good.
        assertTrue(rest.wakeForTv(20 * minute) { })
        assertFalse(rest.look(playing = true, now = 20 * minute + 1000) { })
        assertFalse(rest.look(playing = false, now = 24 * minute) { })
    }

    @Test fun aStopOnTheTvRestsAtOnceAndANewCastStartsFresh() {
        val rest = PausedRest()
        rest.restNow { }
        assertTrue(rest.resting)
        assertFalse(rest.look(playing = false, now = 1000) { })
        rest.reset()
        assertFalse(rest.resting)
        assertFalse("nothing to wake once the cast is over", rest.wakeForTv(2000) { })
        assertFalse(rest.look(playing = false, now = 10 * minute) { })
    }

    /** Runs [tvReads] on a thread of the file server while [letGo] is under way, as in CastService. */
    private fun tvReadsDuring(rest: PausedRest, now: Long, letGo: (() -> Unit) -> Unit): Boolean {
        val held = AtomicBoolean(true)
        val reader = AtomicReference<Thread>()
        letGo {
            reader.set(thread { rest.wakeForTv(now) { held.set(true) } })
            // Long enough for the TV's thread to run into this one.
            Thread.sleep(100)
            held.set(false)
        }
        reader.get().join(5_000)
        return held.get()
    }

    @Test fun aTvThatPlaysOnWhileThePhoneLetsGoKeepsItAwake() {
        val rest = PausedRest()
        rest.look(playing = false, now = 0) { }
        assertTrue("the release must not come after the TV took hold",
            tvReadsDuring(rest, 5 * minute) { letGo -> assertTrue(rest.look(playing = false, now = 5 * minute, letGo = letGo)) })
        assertFalse(rest.resting)
    }

    @Test fun aTvStartedAgainRightAfterItsStopKeepsThePhoneAwake() {
        val rest = PausedRest()
        assertTrue(tvReadsDuring(rest, 1000) { letGo -> rest.restNow(letGo) })
        assertFalse(rest.resting)
    }

    @Test fun aTvThatJustReadIsNotLeftAlone() {
        val rest = PausedRest()
        rest.look(playing = false, now = 0) { }
        // Started again with the remote, just after this look had asked what the TV does.
        assertFalse(rest.wakeForTv(5 * minute - 200) { fail("nothing to take hold of yet") })
        assertFalse(rest.look(playing = false, now = 5 * minute) { fail("the TV reads the file") })
        assertFalse(rest.resting)
        // It only topped up its buffer.
        assertTrue(rest.look(playing = false, now = 6 * minute) { })
    }

    @Test fun readsFromBeforeThePauseDoNotCount() {
        val rest = PausedRest()
        rest.wakeForTv(0) { }
        rest.look(playing = true, now = 500) { }
        rest.look(playing = false, now = 1000) { }
        assertTrue(rest.look(playing = false, now = 1000 + 5 * minute) { })
    }

    @Test fun playGoesOnFromTheRightPlace() {
        assertEquals(1_200_000, PausedRest.placeToGoOn(ended = false, continueAt = 0, position = 1_200_000))
        assertEquals(900_000, PausedRest.placeToGoOn(ended = true, continueAt = 900_000, position = 0))
        assertEquals("watched to the end: from the start", 0, PausedRest.placeToGoOn(ended = true, continueAt = 0, position = 3_600_000))
        assertEquals("not there yet when it was paused", 900_000, PausedRest.placeToGoOn(ended = false, continueAt = 900_000, position = 4_000))
    }

    @Test fun aWaitingCastSaysWhere() {
        assertEquals("Paused on Living room", PausedRest.waitingText(PausedRest.PAUSED, "Living room"))
        assertEquals("Stopped on the TV", PausedRest.waitingText("Stopped on the TV", "Living room"))
    }

    @Test fun aCastEndedByAndroidSaysHowToGoOn() {
        assertEquals("Cast Film again to go on from 40:18.", PausedRest.endedText("Film", 2_418_000))
        assertEquals("Cast Clip again to go on.", PausedRest.endedText("Clip", 0))
    }

    @Test fun theServiceLetsGoAndTakesHoldAgain() {
        val src = listOf(
            File("src/main/java/com/pixelcast/app/CastService.kt"),
            File("app/src/main/java/com/pixelcast/app/CastService.kt")
        ).first { it.exists() }.readText()
        // Inside the braces: decided and done under one lock.
        assertTrue(Regex("""rest\.look\([^{]*\{\s*rememberPosition\(\)\s*releaseLocks\(\)\s*\}""").containsMatchIn(src))
        assertTrue(src.contains("rest.restNow { releaseLocks() }"))
        assertTrue(src.contains("rest.wakeForTv(SystemClock.elapsedRealtime()) { acquireLocks() }"))
        assertTrue(src.substringAfter("\"PLAYING\" -> {").substringBefore("\"PAUSED_PLAYBACK\"").contains("holdLocks()"))
        assertTrue(src.substringAfter("private fun stopCasting()").substringBefore("releaseLocks()").contains("rest.reset()"))
        // Only a cast that wasn't stopped says it was ended; Stop forgets the TV first.
        assertTrue(src.substringAfter("override fun onDestroy()").substringBefore("super.onDestroy()").contains("if (transport != null) sayItEnded()"))
    }
}
