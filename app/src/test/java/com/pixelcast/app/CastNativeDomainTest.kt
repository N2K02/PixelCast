package com.pixelcast.app

import org.junit.Assert.*
import org.junit.Test
import kotlin.random.Random
import java.util.concurrent.atomic.AtomicInteger

class CastNativeDomainTest {
    @Test fun allTvPollActionsMatchManaged() {
        val random = Random(714)
        val states = listOf("PLAYING", "PAUSED_PLAYBACK", "STOPPED", "NO_MEDIA_PRESENT", "TRANSITIONING", "UNKNOWN")
        repeat(10000) {
            val state = states.random(random)
            val started = random.nextBoolean()
            val ended = random.nextBoolean()
            val next = random.nextBoolean()
            val pos = random.nextLong(-10,100000)
            val dur = random.nextLong(0,100000)
            val hasPosition = random.nextBoolean()
            assertEquals(CastNative.poll(state,started,ended,next,pos,dur,hasPosition,false),
                CastNative.poll(state,started,ended,next,pos,dur,hasPosition,true))
        }
        assertEquals(CastNative.available,CastNative.pollUsed)
    }

    @Test fun restWakeTransitionTraceMatchesManaged() {
        val random = Random(739)
        val a = PausedRest(); val b = PausedRest(false)
        val countA = AtomicInteger(); val countB = AtomicInteger()
        var now = 0L
        repeat(5000) {
            now += random.nextLong(0,100000)
            when(random.nextInt(7)) {
                0,1,2 -> { val playing = random.nextBoolean()
                    assertEquals(b.look(playing,now){countB.incrementAndGet()},a.look(playing,now){countA.incrementAndGet()}) }
                3,4 -> assertEquals(b.wakeForTv(now){countB.incrementAndGet()},a.wakeForTv(now){countA.incrementAndGet()})
                5 -> {a.restNow{countA.incrementAndGet()};b.restNow{countB.incrementAndGet()}}
                else -> {a.reset();b.reset()}
            }
            assertEquals(b.resting,a.resting)
            assertEquals(countB.get(),countA.get())
        }
        assertEquals(CastNative.available,CastNative.restUsed)
    }

    @Test fun xmlTagScansMatchOriginalRegexIncludingMalformedAndUnicode() {
        val samples = listOf("<X>value</X>", "<p:X> ١\n😃 </q:X><X>second</X>",
            "<X attr='1'>ignored</X>", "<X>incomplete", "<X></X>", "<X>nested<X>value</X></X>",
            "<not-X>bad</not-X><X>good</X>", "<X>\r\n</X>", "<X>\u00a0a\u00a0</X>")
        for (xml in samples) for (name in listOf("X","p", "X.*", "")) {
            assertEquals("xml=$xml name=$name", AvTransport.tag(xml,name,false),AvTransport.tag(xml,name))
        }
        val random = Random(664)
        val pieces = listOf("<X>","</X>","<x:X>","</a:X>","<XX>","abc","☃","\n","<X a='1'>","<X:>")
        repeat(3000) {
            val xml = buildString { repeat(random.nextInt(0,20)) { append(pieces.random(random)) } }
            assertEquals(AvTransport.tag(xml,"X",false), AvTransport.tag(xml,"X"))
        }
        assertEquals(CastNative.available,CastNative.soapUsed)
    }
}
