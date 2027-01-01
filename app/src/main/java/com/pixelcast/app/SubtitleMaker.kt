package com.pixelcast.app

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import org.vosk.LibVosk
import org.vosk.LogLevel
import org.vosk.Model
import org.vosk.Recognizer
import java.io.File
import java.io.IOException
import java.nio.ByteOrder

/** Listens to a video on the phone itself and writes down what is said. Nothing is uploaded. */
internal class SubtitleMaker(private val context: Context) {

    /** @return the subtitles, or an empty list when nobody speaks. */
    fun listen(video: Uri, model: File, cancelled: () -> Boolean, progress: (Float) -> Unit): List<SubtitleCue> {
        LibVosk.setLogLevel(LogLevel.WARNINGS)
        if (cancelled()) throw InterruptedException()
        val words = mutableListOf<SpokenWord>()
        Model(model.path).use { loaded ->
            Recognizer(loaded, SpeechAudio.RATE.toFloat()).use { recognizer ->
                recognizer.setWords(true)
                val clock = SpeechClock()
                fun feed(samples: ShortArray, count: Int) {
                    clock.add(count)
                    if (count > 0 && recognizer.acceptWaveForm(samples, count)) words += SpokenSubtitles.words(recognizer.result)
                }
                readAudio(video, cancelled, progress) { startMs, samples ->
                    clock.feedSilenceBefore(startMs, cancelled, ::feed)
                    feed(samples, samples.size)
                }
                words += SpokenSubtitles.words(recognizer.finalResult)
            }
        }
        return SpokenSubtitles.cues(words, onNative = { android.util.Log.i("SpeechPcm", "actual Rust subtitle segmentation used") })
    }

    /** Decodes the first sound track and hands it on in small pieces. */
    private fun readAudio(video: Uri, cancelled: () -> Boolean, progress: (Float) -> Unit, use: (Long, ShortArray) -> Unit) {
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        try {
            extractor.setDataSource(context, video, null)
            val track = soundTrack(extractor) ?: throw IOException("This video has no sound")
            extractor.selectTrack(track)
            val format = extractor.getTrackFormat(track)
            val durationUs = if (format.containsKey(MediaFormat.KEY_DURATION)) format.getLong(MediaFormat.KEY_DURATION) else 0L
            val decoder = MediaCodec.createDecoderByType(format.getString(MediaFormat.KEY_MIME)!!)
            codec = decoder
            decoder.configure(format, null, null, 0)
            decoder.start()

            val info = MediaCodec.BufferInfo()
            var audio: SpeechAudio? = null
            var loggedNative = false
            var loggedFractional = false
            var float = false
            var channels = 1
            var sent = false
            while (true) {
                if (cancelled()) throw InterruptedException()
                if (!sent) {
                    val slot = decoder.dequeueInputBuffer(5_000)
                    if (slot >= 0) {
                        val size = extractor.readSampleData(decoder.getInputBuffer(slot)!!, 0)
                        if (size < 0) {
                            decoder.queueInputBuffer(slot, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            sent = true
                        } else {
                            decoder.queueInputBuffer(slot, 0, size, extractor.sampleTime.coerceAtLeast(0), 0)
                            extractor.advance()
                        }
                    }
                }
                val ready = decoder.dequeueOutputBuffer(info, 5_000)
                if (ready == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED || (ready >= 0 && audio == null)) {
                    // What comes out can differ from what the file says, for example with HE-AAC.
                    val out = decoder.outputFormat
                    channels = out.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                    float = out.containsKey(MediaFormat.KEY_PCM_ENCODING) &&
                        out.getInteger(MediaFormat.KEY_PCM_ENCODING) == AudioFormat.ENCODING_PCM_FLOAT
                    audio = SpeechAudio(out.getInteger(MediaFormat.KEY_SAMPLE_RATE), channels)
                }
                if (ready >= 0) {
                    if (info.size > 0) {
                        val data = decoder.getOutputBuffer(ready)!!.order(ByteOrder.nativeOrder())
                        data.position(info.offset).limit(info.offset + info.size)
                        val samples = if (float) {
                            val f = data.asFloatBuffer()
                            ShortArray(f.remaining()) { (f.get() * 32_767f).coerceIn(-32_768f, 32_767f).toInt().toShort() }
                        } else ShortArray(info.size / 2).also { data.asShortBuffer().get(it) }
                        val converted = audio!!.convert(samples)
                        if (!loggedNative && audio.usedNative) {
                            loggedNative = true
                            android.util.Log.i("SpeechPcm", "actual Rust integer PCM resampler used")
                        }
                        if (!loggedFractional && audio.usedFractionalNative) {
                            loggedFractional = true
                            android.util.Log.i("SpeechPcm", "actual Rust fractional PCM resampler used")
                        }
                        use(info.presentationTimeUs / 1_000, converted)
                        if (durationUs > 0) progress((info.presentationTimeUs.toFloat() / durationUs).coerceIn(0f, 1f))
                    }
                    decoder.releaseOutputBuffer(ready, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return
                }
            }
        } finally {
            runCatching { codec?.stop() }
            codec?.release()
            extractor.release()
        }
    }

    /** The language the file gives for its sound, such as "eng", if any. */
    fun spokenLanguage(video: Uri): String? = runCatching {
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(context, video, null)
            soundTrack(extractor)?.let { extractor.getTrackFormat(it).getString(MediaFormat.KEY_LANGUAGE) }
        } finally { extractor.release() }
    }.getOrNull()

    private fun soundTrack(extractor: MediaExtractor): Int? = (0 until extractor.trackCount).firstOrNull {
        extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME).orEmpty().startsWith("audio/")
    }
}
