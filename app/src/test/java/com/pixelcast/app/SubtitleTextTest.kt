package com.pixelcast.app

import java.nio.charset.Charset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SubtitleTextTest {
    private fun srt(bytes: ByteArray) = String(SubtitleText.toSrt(bytes), Charsets.UTF_8)
    private val sample = "1\n00:00:01,000 --> 00:00:02,000\nDéjà vu à l'île\n"

    @Test fun acceptsSrtAndVttNames() {
        assertTrue(SubtitleText.supported("Movie.SRT"))
        assertTrue(SubtitleText.supported("movie.en.vtt"))
        assertFalse(SubtitleText.supported("movie.ass"))
    }

    @Test fun everyCommonEncodingBecomesUtf8() {
        assertEquals(sample, srt(sample.toByteArray(Charsets.UTF_8)))
        assertEquals(sample, srt(("\uFEFF" + sample).toByteArray(Charsets.UTF_8)))
        assertEquals(sample, srt(sample.toByteArray(Charset.forName("windows-1252"))))
        assertEquals(sample, srt(byteArrayOf(0xFF.toByte(), 0xFE.toByte()) + sample.toByteArray(Charsets.UTF_16LE)))
        assertEquals(sample, srt(sample.replace("\n", "\r\n").toByteArray(Charsets.UTF_8)))
    }

    @Test fun webVttBecomesSrt() {
        val vtt = "WEBVTT - title\n\nNOTE made by hand\n\nSTYLE\n::cue { color: red }\n\nintro\n00:01.500 --> 00:03.000 align:start\n" +
            "<v Anna>Hello <i>there</i>\n\n01:02:03.004 --> 01:02:05.006\n<c.loud>Two</c>\nlines\n"
        assertEquals(
            "1\n00:00:01,500 --> 00:00:03,000\nHello <i>there</i>\n\n" +
                "2\n01:02:03,004 --> 01:02:05,006\nTwo\nlines\n\n",
            srt(vtt.toByteArray()),
        )
    }
}
