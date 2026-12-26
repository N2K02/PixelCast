package com.pixelcast.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaybackMemoryTest {
    private val hour = 3_600_000L

    @Test fun onlyARealPlaceInALongVideoIsKept() {
        assertTrue(ResumePolicy.worthKeeping(20 * 60_000L, hour))
        assertFalse("just started", ResumePolicy.worthKeeping(30_000L, hour))
        assertFalse("credits", ResumePolicy.worthKeeping(hour - 30_000L, hour))
        assertFalse("song", ResumePolicy.worthKeeping(120_000L, 200_000L))
        assertFalse("unknown length", ResumePolicy.worthKeeping(20 * 60_000L, 0L))
    }

    @Test fun stoppingOnTheTvRemoteIsNotTheEndOfTheVideo() {
        assertTrue(ResumePolicy.finished(hour, hour))
        assertTrue(ResumePolicy.finished(hour - 5_000L, hour))
        assertFalse(ResumePolicy.finished(hour / 2, hour))
        assertFalse("a short clip stopped at once", ResumePolicy.finished(1_000L, 10_000L))
        assertFalse(ResumePolicy.finished(10_000L, 0L))
    }

    @Test fun newestFirstNoDuplicatesAndLimited() {
        var saved = emptyList<Pair<String, Long>>()
        repeat(60) { saved = PlaybackMemory.updated(saved, "content://v/$it", 100L + it) }
        assertEquals(PlaybackMemory.LIMIT, saved.size)
        assertEquals("content://v/59" to 159L, saved.first())
        saved = PlaybackMemory.updated(saved, "content://v/30", 7L)
        assertEquals("content://v/30" to 7L, saved.first())
        assertEquals(1, saved.count { it.first == "content://v/30" })
        assertTrue(PlaybackMemory.updated(saved, "content://v/30", null).none { it.first == "content://v/30" })
    }

    @Test fun savedTextRoundTripsAndIgnoresDamage() {
        val saved = listOf("content://a%20b/1" to 5L, "file:///x" to 99L)
        assertEquals(saved, PlaybackMemory.decode(PlaybackMemory.encode(saved)))
        assertEquals(emptyList<Pair<String, Long>>(), PlaybackMemory.decode(null))
        assertEquals(listOf("u" to 3L), PlaybackMemory.decode("garbage\n\nx y\n3 u\n4"))
    }
}
