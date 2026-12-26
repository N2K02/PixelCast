package com.pixelcast.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CastQueueTest {
    private val items = List(3) { CastItem("content://v/$it", "video/mp4", "Video $it") }

    @Test fun walksForwardAndBackAndStopsAtTheEnds() {
        val first = CastQueue(items)
        assertEquals(items[0], first.current)
        assertFalse(first.hasPrevious)
        val last = first.skipTo(1).skipTo(2)
        assertEquals(items[2], last.current)
        assertFalse(last.hasNext)
        assertTrue(last.hasPrevious)
        assertEquals(last, last.skipTo(3))
        assertEquals(first, first.skipTo(-1))
    }

    @Test fun seeksStayInsideTheVideo() {
        assertEquals(0L, SeekLimits.clamp(-10_000L, 60_000L))
        assertEquals(59_000L, SeekLimits.clamp(70_000L, 60_000L))
        assertEquals(0L, SeekLimits.clamp(5_000L, 400L)) // shorter than the end gap: used to throw
        assertEquals(70_000L, SeekLimits.clamp(70_000L, 0L)) // length not known yet
    }

    @Test fun labelOnlyForMoreThanOne() {
        assertEquals("2 of 3", CastQueue(items, 1).label)
        assertEquals("", CastQueue(items.take(1)).label)
        assertNull(CastQueue().current)
    }
}
