package com.pixelcast.app

import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction

/** Turns a subtitle file into the UTF-8 .srt text TVs understand. */
internal object SubtitleText {
    private val EXTENSIONS = listOf(".srt", ".vtt")
    private const val BOM = '\uFEFF'
    private val VTT_TIME = Regex("(?:(\\d{1,3}):)?(\\d{2}):(\\d{2})\\.(\\d{3})\\s+-->\\s+(?:(\\d{1,3}):)?(\\d{2}):(\\d{2})\\.(\\d{3}).*")

    fun supported(fileName: String): Boolean = EXTENSIONS.any { fileName.endsWith(it, ignoreCase = true) }

    fun toSrt(bytes: ByteArray): ByteArray {
        val text = decode(bytes).replace("\r\n", "\n").replace('\r', '\n')
        val srt = if (text.startsWith("WEBVTT")) vttToSrt(text) else text
        return srt.toByteArray(Charsets.UTF_8)
    }

    /** UTF-8 or UTF-16 when the file says or proves so, otherwise the usual Western Windows encoding. */
    fun decode(bytes: ByteArray): String {
        val text = when {
            starts(bytes, 0xFF, 0xFE) || starts(bytes, 0xFE, 0xFF) -> String(bytes, Charsets.UTF_16)
            else -> try {
                Charsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes)).toString()
            } catch (_: CharacterCodingException) {
                String(bytes, Charset.forName("windows-1252"))
            }
        }
        return text.trimStart(BOM)
    }

    private fun starts(bytes: ByteArray, vararg prefix: Int): Boolean =
        bytes.size >= prefix.size && prefix.indices.all { bytes[it].toInt() and 0xFF == prefix[it] }

    private fun vttToSrt(text: String): String {
        val out = StringBuilder()
        var number = 0
        text.split(Regex("\n{2,}")).forEach { block ->
            val lines = block.lines()
            val at = lines.indexOfFirst { VTT_TIME.matches(it.trim()) }
            if (at < 0) return@forEach // header, NOTE and STYLE blocks
            val g = VTT_TIME.matchEntire(lines[at].trim())!!.groupValues
            val cue = lines.drop(at + 1).joinToString("\n") { it.replace(Regex("</?(?:c|v|lang|ruby|rt)[^>]*>|<[\\d:.]+>"), "") }.trim()
            if (cue.isEmpty()) return@forEach
            fun time(h: String, m: String, s: String, ms: String) = "${h.ifEmpty { "0" }.padStart(2, '0')}:$m:$s,$ms"
            out.append(++number).append('\n')
                .append(time(g[1], g[2], g[3], g[4])).append(" --> ").append(time(g[5], g[6], g[7], g[8])).append('\n')
                .append(cue).append("\n\n")
        }
        return out.toString()
    }
}
