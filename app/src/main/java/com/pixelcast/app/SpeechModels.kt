package com.pixelcast.app

import android.content.Context
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.zip.ZipInputStream

/** A language the phone can listen to. Small Vosk models, all under the Apache 2.0 licence. */
enum class SpeechLanguage(val label: String, val iso3: List<String>, val model: String, val megabytes: Int) {
    ENGLISH("English", listOf("eng", "en"), "vosk-model-small-en-us-0.15", 40),
    FRENCH("French", listOf("fra", "fre", "fr"), "vosk-model-small-fr-0.22", 41),
    HINDI("Hindi", listOf("hin", "hi"), "vosk-model-small-hi-0.22", 42),
    SPANISH("Spanish", listOf("spa", "es"), "vosk-model-small-es-0.42", 39),
    GERMAN("German", listOf("deu", "ger", "de"), "vosk-model-small-de-0.15", 45),
    ITALIAN("Italian", listOf("ita", "it"), "vosk-model-small-it-0.22", 48),
    DUTCH("Dutch", listOf("nld", "dut", "nl"), "vosk-model-small-nl-0.22", 39),
    POLISH("Polish", listOf("pol", "pl"), "vosk-model-small-pl-0.22", 50),
    RUSSIAN("Russian", listOf("rus", "ru"), "vosk-model-small-ru-0.22", 45);

    val url: String get() = "https://alphacephei.com/vosk/models/$model.zip"

    companion object {
        /** From the language written in the video file, when it names one we know. */
        fun of(code: String?): SpeechLanguage? {
            val wanted = code?.lowercase()?.substringBefore('-')?.takeIf { it.isNotBlank() } ?: return null
            return entries.firstOrNull { wanted in it.iso3 }
        }

        fun named(name: String?): SpeechLanguage? = entries.firstOrNull { it.name == name }
    }
}

/** The downloaded languages. This download is the only time subtitles need the internet. */
internal class SpeechModels(private val root: File) {
    constructor(context: Context) : this(File(context.filesDir, "speech"))

    fun folder(language: SpeechLanguage) = File(root, language.model)

    /** Written last, so a download that was cut off never looks complete. */
    private fun mark(language: SpeechLanguage) = File(folder(language), READY)

    fun ready(language: SpeechLanguage): Boolean = mark(language).isFile

    fun remove(language: SpeechLanguage) { folder(language).deleteRecursively() }

    fun download(language: SpeechLanguage, cancelled: () -> Boolean, progress: (Float) -> Unit) {
        root.mkdirs()
        val connection = URL(language.url).openConnection() as HttpURLConnection
        connection.connectTimeout = 15_000
        connection.readTimeout = 30_000
        try {
            if (connection.responseCode != 200) throw IOException("The server answered ${connection.responseCode}")
            val size = connection.contentLengthLong
            var read = 0L
            install(language, object : java.io.FilterInputStream(connection.inputStream) {
                override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                    if (cancelled()) throw InterruptedException()
                    return super.read(buffer, offset, length).also {
                        if (it > 0) { read += it; if (size > 0) progress(read.toFloat() / size) }
                    }
                }
            })
        } finally {
            connection.disconnect()
        }
    }

    internal fun install(language: SpeechLanguage, zip: InputStream) {
        val target = folder(language)
        target.deleteRecursively()
        try {
            unpack(zip, target)
            if (!File(target, "am/final.mdl").isFile) throw IOException("The language download is incomplete")
            mark(language).writeText(language.model)
        } catch (error: Exception) {
            target.deleteRecursively()
            throw error
        }
    }

    /** The files sit in one folder inside the zip; that folder is left out. */
    private fun unpack(zip: InputStream, target: File) {
        val base = target.canonicalPath + File.separator
        ZipInputStream(zip.buffered(1 shl 16)).use { input ->
            var total = 0L
            while (true) {
                val entry = input.nextEntry ?: break
                val name = entry.name.substringAfter('/', "")
                if (name.isEmpty() || entry.isDirectory) continue
                val file = File(target, name)
                if (!file.canonicalPath.startsWith(base)) throw IOException("Unexpected file in the language download")
                file.parentFile?.mkdirs()
                file.outputStream().use { out ->
                    val buffer = ByteArray(1 shl 16)
                    while (true) {
                        val n = input.read(buffer)
                        if (n < 0) break
                        total += n
                        if (total > MAX_BYTES) throw IOException("The language download is too large")
                        out.write(buffer, 0, n)
                    }
                }
            }
        }
    }

    private companion object {
        const val READY = ".ready"
        const val MAX_BYTES = 400L * 1024 * 1024
    }
}

/** Subtitles made on this phone, one file per video. */
internal class MadeSubtitles(private val root: File) {
    constructor(context: Context) : this(File(context.filesDir, "subtitles"))

    private fun file(video: String): File {
        val digest = java.security.MessageDigest.getInstance("SHA-256").digest(video.toByteArray())
        return File(root, digest.take(16).joinToString("") { "%02x".format(it) } + ".srt")
    }

    fun of(video: String): File? = file(video).takeIf { it.isFile && it.length() > 0 }

    fun save(video: String, srt: String): File {
        root.mkdirs()
        val target = file(video)
        val part = File(root, target.name + ".part")
        part.writeText(srt)
        if (!part.renameTo(target)) { target.writeText(srt); part.delete() }
        // The oldest go first; one is only a few dozen kilobytes.
        root.listFiles { f -> f.name.endsWith(".srt") }.orEmpty().sortedByDescending { it.lastModified() }.drop(KEPT).forEach { it.delete() }
        return target
    }

    /** The user threw them away, or nobody speaks: an empty file means don't make them again by itself. */
    fun decline(video: String) { save(video, "") }

    fun declined(video: String): Boolean = file(video).let { it.isFile && it.length() == 0L }

    private companion object { const val KEPT = 200 }
}
