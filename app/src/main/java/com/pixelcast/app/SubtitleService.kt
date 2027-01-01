package com.pixelcast.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import android.util.Log
import kotlin.concurrent.thread
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** What the subtitle maker is doing, for the screen. */
data class SubtitleWork(
    val video: String = "",
    val phase: Phase = Phase.IDLE,
    val language: SpeechLanguage = SpeechLanguage.ENGLISH,
    val progress: Float = 0f,
    val problem: String = "",
) {
    enum class Phase { IDLE, DOWNLOADING, LISTENING, DONE, FAILED }
    val busy: Boolean get() = phase == Phase.DOWNLOADING || phase == Phase.LISTENING
}

/** When subtitles may be made without asking: never at the cost of an empty battery. */
internal object AutoSubtitles {
    const val MIN_BATTERY = 30

    fun shouldStart(
        enabled: Boolean, mime: String, hasSubtitles: Boolean, languageReady: Boolean,
        busy: Boolean, charging: Boolean, batteryPercent: Int,
    ): Boolean = enabled && !mime.startsWith("audio") && !hasSubtitles && languageReady && !busy &&
        (charging || batteryPercent >= MIN_BATTERY)

    fun shouldStart(context: Context, enabled: Boolean, mime: String, hasSubtitles: Boolean, languageReady: Boolean, busy: Boolean): Boolean {
        val battery = context.getSystemService(BatteryManager::class.java)
        return shouldStart(enabled, mime, hasSubtitles, languageReady, busy, battery.isCharging,
            battery.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY))
    }
}

/** Makes subtitles in the background, so the phone can be put away meanwhile. */
class SubtitleService : Service() {
    companion object {
        private const val TAG = "SubtitleService"
        private const val CHANNEL_ID = "subtitles"
        private const val NOTIFICATION_ID = 2
        private const val ACTION_CANCEL = "com.pixelcast.CANCEL_SUBTITLES"
        private const val EXTRA_TITLE = "title"
        private const val EXTRA_LANGUAGE = "language"
        private const val LONGEST_MS = 4 * 60 * 60 * 1000L

        private val _work = MutableStateFlow(SubtitleWork())
        val work: StateFlow<SubtitleWork> = _work

        fun start(context: Context, item: CastItem, language: SpeechLanguage) {
            if (_work.value.busy) return
            val intent = Intent(context, SubtitleService::class.java).setData(Uri.parse(item.uri))
                .putExtra(EXTRA_TITLE, item.title).putExtra(EXTRA_LANGUAGE, language.name)
            // Android refuses this when the app has just left the screen; the next time will do.
            if (!SessionAdmission.dispatch(context, intent, foreground = true)) Log.w(TAG, "Not started")
        }

        fun cancel(context: Context) {
            if (_work.value.busy) SessionAdmission.dispatch(context,
                Intent(context, SubtitleService::class.java).setAction(ACTION_CANCEL), foreground = false)
        }

        /** The screen has shown the outcome. */
        fun seen() { if (!_work.value.busy) _work.value = SubtitleWork() }
    }

    @Volatile private var cancelled = false
    private var running = false
    private var title = ""
    private var shownPercent = -1

    private var serviceTicket: OperationGate.Ticket? = null
    override fun onCreate() {
        super.onCreate()
        serviceTicket = SessionAdmission.beginWork("subtitle-service")
    }
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        SessionAdmission.consume(intent)
        if (serviceTicket == null) { stopSelf(); return START_NOT_STICKY }
        val video = intent?.data
        if (intent?.action == ACTION_CANCEL || video == null) {
            cancelled = true
            if (!running) stopSelf()
            return START_NOT_STICKY
        }
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "Making subtitles", NotificationManager.IMPORTANCE_LOW).apply { setShowBadge(false) })
        if (!running) title = intent.getStringExtra(EXTRA_TITLE).orEmpty()
        val notification = notification("Starting…", null)
        when {
            Build.VERSION.SDK_INT >= 35 -> startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING)
            Build.VERSION.SDK_INT >= 29 -> startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
            else -> startForeground(NOTIFICATION_ID, notification)
        }
        if (running) return START_NOT_STICKY
        running = true
        val language = SpeechLanguage.named(intent.getStringExtra(EXTRA_LANGUAGE)) ?: SpeechLanguage.ENGLISH
        _work.value = SubtitleWork(video.toString(), SubtitleWork.Phase.LISTENING, language)
        val ticket = SessionAdmission.beginWork("subtitle-worker") ?: run { stopSelf(); return START_NOT_STICKY }
        try {
            thread(name = "subtitles") { try { make(video, language) } finally { ticket.close() } }
        } catch (t: RuntimeException) { ticket.close(); throw t }
        return START_NOT_STICKY
    }

    private fun make(video: Uri, language: SpeechLanguage) {
        Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
        val lock = getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "pixelcast:subtitles")
        lock.acquire(LONGEST_MS)
        val outcome = try {
            val models = SpeechModels(this)
            if (!models.ready(language)) {
                show(SubtitleWork.Phase.DOWNLOADING, 0f)
                models.download(language, { cancelled }) { show(SubtitleWork.Phase.DOWNLOADING, it) }
            }
            show(SubtitleWork.Phase.LISTENING, 0f)
            val began = SystemClock.elapsedRealtime()
            val cues = SubtitleMaker(this).listen(video, models.folder(language), { cancelled }) { show(SubtitleWork.Phase.LISTENING, it) }
            if (cues.isEmpty()) {
                MadeSubtitles(this).decline(video.toString())
                _work.value.copy(phase = SubtitleWork.Phase.FAILED, problem = "Nobody seems to speak ${language.label} in this video.")
            } else {
                MadeSubtitles(this).save(video.toString(), SpokenSubtitles.srt(cues))
                val seconds = (SystemClock.elapsedRealtime() - began) / 1_000.0
                AppLog.add("SUBTITLES", "SUBTITLES_MADE cues=${cues.size} videoSeconds=${cues.last().endMs / 1_000} tookSeconds=$seconds")
                Log.i(TAG, "SUBTITLES_MADE cues=${cues.size} videoSeconds=${cues.last().endMs / 1_000} tookSeconds=$seconds")
                _work.value.copy(phase = SubtitleWork.Phase.DONE, progress = 1f)
            }
        } catch (_: InterruptedException) {
            SubtitleWork()
        } catch (error: Throwable) { // Also a missing or unsupported native library: the app itself must go on.
            Log.w(TAG, "Subtitles failed", error)
            AppLog.add("SUBTITLES", "SUBTITLES_FAILED ${error.javaClass.simpleName}")
            _work.value.copy(phase = SubtitleWork.Phase.FAILED,
                problem = if (_work.value.phase == SubtitleWork.Phase.DOWNLOADING) "The language could not be downloaded. Check your internet connection."
                else error.message?.takeIf { error is java.io.IOException } ?: "The sound of this video can't be read.")
        } finally {
            if (lock.isHeld) lock.release()
        }
        _work.value = outcome
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun show(phase: SubtitleWork.Phase, progress: Float) {
        val percent = (progress * 100).toInt()
        if (phase == _work.value.phase && percent == shownPercent) return
        shownPercent = percent
        _work.value = _work.value.copy(phase = phase, progress = progress)
        getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID,
            notification(if (phase == SubtitleWork.Phase.DOWNLOADING) "Downloading ${_work.value.language.label}" else "Listening to the video", percent))
    }

    private fun notification(text: String, percent: Int?): Notification {
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP), PendingIntent.FLAG_IMMUTABLE)
        val cancel = PendingIntent.getService(this, 1, Intent(this, SubtitleService::class.java).setAction(ACTION_CANCEL), PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_subtitles)
            .setContentTitle(if (title.isEmpty()) "Making subtitles" else "Subtitles for $title")
            .setContentText(text)
            .setProgress(100, percent ?: 0, percent == null)
            .setContentIntent(open)
            .addAction(Notification.Action.Builder(null, "Cancel", cancel).build())
            .setOngoing(true).setOnlyAlertOnce(true)
            .build()
    }

    /** Android limits how long this kind of work may take per day. */
    override fun onTimeout(startId: Int, fgsType: Int) { cancelled = true; stopSelf() }

    override fun onDestroy() {
        cancelled = true
        try { super.onDestroy() } finally { serviceTicket?.close(); serviceTicket = null }
    }
}
