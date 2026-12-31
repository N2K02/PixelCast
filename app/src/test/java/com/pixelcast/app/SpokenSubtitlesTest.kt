package com.pixelcast.app

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SpokenSubtitlesTest {
    @get:Rule val folder = TemporaryFolder()

    private fun said(text: String, from: Long, each: Long = 300, confidence: Float = 1f) =
        text.split(" ").mapIndexed { i, w -> SpokenWord(from + i * each, from + i * each + each - 50, w, confidence) }

    @Test fun malformedRecognizedTimesDoNotCreateCues() {
        val result = """{"result":[{"word":"valid","start":1,"end":1.2,"conf":0.8},{"word":"bad","start":"NaN","end":2},{"word":"infinite","start":1,"end":"Infinity"},{"word":"huge","start":1,"end":1e100},{"word":"confidence","start":1,"end":2,"conf":"NaN"}]}"""
        assertEquals(listOf("valid"), SpokenSubtitles.words(result).map { it.text })
    }

    @Test fun recognizerAnswersAreRead() {
        val words = SpokenSubtitles.words(
            """{"result":[{"conf":0.9,"start":1.02,"end":1.5,"word":"hello"},{"conf":1,"start":1.5,"end":1.8,"word":"[unk]"},{"word":"broken"}],"text":"hello"}""")
        assertEquals(listOf(SpokenWord(1020, 1500, "hello", 0.9f)), words)
        assertTrue(SpokenSubtitles.words("""{"text":""}""").isEmpty())
        assertTrue(SpokenSubtitles.words("not json").isEmpty())
    }

    @Test fun aPauseStartsANewSubtitle() {
        val cues = SpokenSubtitles.cues(said("come here", 1_000) + said("no", 5_000))
        assertEquals(listOf("Come here", "No"), cues.map { it.text })
        assertEquals("long enough to read", 6_200L, cues[1].endMs)
    }

    @Test fun longSpeechIsSplitIntoReadablePieces() {
        val speech = List(60) { "word$it" }.joinToString(" ")
        val cues = SpokenSubtitles.cues(said(speech, 0, each = 250))
        assertTrue(cues.size >= 5)
        assertEquals("nothing is lost", 60, cues.sumOf { it.text.split(Regex("\\s")).size })
        cues.forEach { cue ->
            assertTrue(cue.text, cue.text.lines().size <= 2 && cue.text.lines().all { it.length <= SpokenSubtitles.LINE + 8 })
            assertTrue(cue.endMs - cue.startMs <= 6_000)
        }
        cues.zipWithNext { a, b -> assertTrue("never two at once", a.endMs <= b.startMs) }
    }

    @Test fun musicTakenForSpeechIsLeftOut() {
        val cues = SpokenSubtitles.cues(said("la da hmm", 0, confidence = 0.3f) + said("good evening", 9_000, confidence = 0.8f))
        assertEquals(listOf("Good evening"), cues.map { it.text })
    }

    @Test fun theFileIsAValidSubtitleFile() {
        val srt = SpokenSubtitles.srt(listOf(SubtitleCue(3_723_004, 3_724_500, "Hi")))
        assertEquals("1\n01:02:03,004 --> 01:02:04,500\nHi\n\n", srt)
    }

    /** The same tone must come out whatever the source and however the pieces are cut. */
    @Test fun soundIsConvertedWithoutLosingTime() {
        for (rate in listOf(8_000, 16_000, 22_050, 44_100, 48_000)) for (channels in 1..6) {
            val seconds = 2
            val input = ShortArray(rate * seconds * channels) { i -> (10_000 * sin(2 * PI * 300 * (i / channels) / rate)).toInt().toShort() }
            val audio = SpeechAudio(rate, channels)
            val out = mutableListOf<Short>()
            input.asList().chunked(1_017 * channels).forEach { out += audio.convert(it.toShortArray()).asList() }
            assertTrue("$rate Hz: ${out.size}", abs(out.size - 16_000 * seconds) <= 4)
            // Compare with the tone itself, half an averaging window later.
            val shift = if (rate > 16_000) 0.5 * (1 - 16_000.0 / rate) / 16_000 else 0.0
            val worst = (100 until out.size - 100).maxOf { i ->
                abs(out[i] - 10_000 * sin(2 * PI * 300 * (i / 16_000.0 + shift))) }
            assertTrue("$rate Hz x$channels differs by $worst", worst < 900)
        }
    }

    @Test fun holesInTheSoundKeepSubtitlesOnTime() {
        val clock = SpeechClock()
        assertEquals("starts late", 8_000, clock.silenceBefore(500))
        clock.add(8_000); clock.add(16_000)
        assertEquals("rounding is not a hole", 0, clock.silenceBefore(1_510))
        assertEquals(16_000, clock.silenceBefore(2_500))
    }

    private fun zip(vararg names: String): ByteArray = ByteArrayOutputStream().also { bytes ->
        ZipOutputStream(bytes).use { zip -> names.forEach { zip.putNextEntry(ZipEntry(it)); zip.write(1); zip.closeEntry() } }
    }.toByteArray()

    @Test fun onlyACompleteLanguageCounts() {
        val models = SpeechModels(folder.root)
        models.install(SpeechLanguage.FRENCH, zip("vosk/am/final.mdl", "vosk/conf/model.conf").inputStream())
        assertTrue(models.ready(SpeechLanguage.FRENCH))
        assertFalse(models.ready(SpeechLanguage.ENGLISH))
        assertThrows(IOException::class.java) { models.install(SpeechLanguage.FRENCH, zip("vosk/README").inputStream()) }
        assertFalse("a broken download leaves nothing behind", models.folder(SpeechLanguage.FRENCH).exists())
        assertThrows(IOException::class.java) { models.install(SpeechLanguage.ENGLISH, zip("vosk/../../evil").inputStream()) }
        assertFalse(java.io.File(folder.root.parentFile, "evil").exists())
    }

    @Test fun theLanguageInTheFileIsUsed() {
        assertEquals(SpeechLanguage.FRENCH, SpeechLanguage.of("fre"))
        assertEquals(SpeechLanguage.ENGLISH, SpeechLanguage.of("en-US"))
        assertNull(SpeechLanguage.of("und"))
        assertNull(SpeechLanguage.of(null))
        assertTrue(SpeechLanguage.entries.all { it.url.startsWith("https://") })
    }

    @Test fun madeSubtitlesBelongToOneVideo() {
        val made = MadeSubtitles(folder.root)
        made.save("content://a", "one"); made.save("content://a", "two"); made.save("content://b", "three")
        assertEquals("two", made.of("content://a")!!.readText())
        made.decline("content://a")
        assertNull(made.of("content://a"))
        assertTrue("not made again by itself", made.declined("content://a") && !made.declined("content://b"))
        assertEquals("three", made.of("content://b")!!.readText())
    }
}

class AutoSubtitlesTest {
    private fun start(enabled: Boolean = true, mime: String = "video/mp4", has: Boolean = false, ready: Boolean = true,
        busy: Boolean = false, charging: Boolean = false, battery: Int = 80) =
        AutoSubtitles.shouldStart(enabled, mime, has, ready, busy, charging, battery)

    @Test fun onlyWhenItHelpsAndTheBatteryAllowsIt() {
        assertTrue(start())
        assertFalse("switched off", start(enabled = false))
        assertFalse("a song", start(mime = "audio/mpeg"))
        assertFalse("already has some", start(has = true))
        assertFalse("nothing is downloaded without asking", start(ready = false))
        assertFalse(start(busy = true))
        assertFalse(start(battery = 29))
        assertTrue("on the charger", start(battery = 5, charging = true))
    }
}
