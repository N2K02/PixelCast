package com.pixelcast.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.VolumeProvider
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/**
 * Owns one cast session: serves the file (and subtitles) to the TV, sends it DLNA commands,
 * polls the TV for position and volume, and shows the media notification
 * (play/pause, seek bar, back/forward 10 s, stop). While casting, the phone's volume
 * buttons change the TV's volume. Several files play one after another, and long videos
 * continue from where they were left.
 */
class CastService : Service() {

    /** Snapshot of the cast for the UI. */
    data class Status(
        val active: Boolean = false,
        val tvName: String = "",
        val title: String = "",
        val playing: Boolean = false,
        val positionMs: Long = 0,
        val durationMs: Long = 0,
        val message: String = "Not casting",
        /** TV volume 0–100, or -1 if the TV doesn't let us change it. */
        val volume: Int = -1,
        val muted: Boolean = false,
        val hasPrevious: Boolean = false,
        val hasNext: Boolean = false,
        /** "2 of 5" when several files were picked, otherwise empty. */
        val queueLabel: String = "",
    )

    companion object {
        private const val TAG = "CastService"

        const val ACTION_CAST = "com.pixelcast.CAST"
        const val ACTION_PLAY = "com.pixelcast.PLAY"
        const val ACTION_PAUSE = "com.pixelcast.PAUSE"
        const val ACTION_TOGGLE = "com.pixelcast.TOGGLE"
        const val ACTION_REWIND = "com.pixelcast.REWIND"
        const val ACTION_FORWARD = "com.pixelcast.FORWARD"
        const val ACTION_SEEK = "com.pixelcast.SEEK"
        const val ACTION_STOP = "com.pixelcast.STOP"
        const val ACTION_VOLUME = "com.pixelcast.VOLUME"
        const val ACTION_MUTE = "com.pixelcast.MUTE"

        const val ACTION_NEXT = "com.pixelcast.NEXT"
        const val ACTION_PREVIOUS = "com.pixelcast.PREVIOUS"

        // The queue: four lists of the same length, one entry per file ("" = no subtitles).
        private const val EXTRA_URIS = "uris"
        private const val EXTRA_MIMES = "mimes"
        private const val EXTRA_TITLES = "titles"
        private const val EXTRA_SUBTITLE_URIS = "subtitleUris"
        const val EXTRA_CONTROL_URL = "controlUrl"
        const val EXTRA_TV_NAME = "tvName"
        const val EXTRA_POSITION = "position"
        const val EXTRA_RENDERING_URL = "renderingUrl"
        const val EXTRA_VOLUME = "volume"

        private const val CHANNEL_ID = "cast"
        private const val NOTIFICATION_ID = 1
        private const val ENDED_NOTIFICATION_ID = 2
        private const val SKIP_MS = 10_000L
        private const val VOLUME_STEP = 2
        private const val VOLUME_POLL_EVERY = 5 // playing polls; paused polls run every 5s
        private const val REFUSAL_SHOWN_MS = 5_000L

        // Nothing is playing: give up the foreground service instead of staying forever.
        private const val STOP_AFTER_FAILURE_MIN = 10L
        private const val STOP_AFTER_FINISH_MIN = 30L
        private const val SAVE_POSITION_EVERY = 10 // playing polls
        private const val RESUME_ATTEMPTS = 4

        fun Intent.putQueue(items: List<CastItem>): Intent = this
            .putStringArrayListExtra(EXTRA_URIS, ArrayList(items.map { it.uri }))
            .putStringArrayListExtra(EXTRA_MIMES, ArrayList(items.map { it.mime }))
            .putStringArrayListExtra(EXTRA_TITLES, ArrayList(items.map { it.title }))
            .putStringArrayListExtra(EXTRA_SUBTITLE_URIS, ArrayList(items.map { it.subtitleUri.orEmpty() }))

        private fun Intent.queue(): List<CastItem> {
            val mimes = getStringArrayListExtra(EXTRA_MIMES).orEmpty()
            val titles = getStringArrayListExtra(EXTRA_TITLES).orEmpty()
            val subtitles = getStringArrayListExtra(EXTRA_SUBTITLE_URIS).orEmpty()
            return getStringArrayListExtra(EXTRA_URIS).orEmpty().mapIndexed { i, uri ->
                CastItem(uri, mimes.getOrNull(i) ?: "video/mp4", titles.getOrNull(i) ?: "Video",
                    subtitles.getOrNull(i)?.takeIf { it.isNotEmpty() })
            }
        }

        private val mainHandler = Handler(Looper.getMainLooper())

        @Volatile
        var status = Status()
            private set

        /** Set by the activity while it's visible; always called on the main thread. */
        var listener: ((Status) -> Unit)? = null

        private fun publish(s: Status) {
            status = s
            mainHandler.post { listener?.invoke(s) }
        }
    }

    private lateinit var session: MediaSession
    private lateinit var notificationManager: NotificationManager
    private val server by lazy { MediaHttpServer(this, ::tvReadsTheFile) }

    // Every DLNA call and every state change happens on this one thread, so no locking is needed.
    private val io = Executors.newSingleThreadScheduledExecutor()
    private var pollTask: ScheduledFuture<*>? = null

    /** Counts cast requests (main thread), so a Stop can't tear down a cast started right after it. */
    @Volatile private var castRequests = 0

    private val memory by lazy { PlaybackMemory(getSharedPreferences("pixelcast", MODE_PRIVATE)) }
    private var queue = CastQueue()
    private var needsLoad = false        // the TV never got (or refused) the current file
    private var continueAt = 0L          // jump here once the TV is really playing; 0 = nowhere
    private var continueAttempts = 0
    private var idleStop: ScheduledFuture<*>? = null

    private var transport: AvTransport? = null
    private var tvName = ""
    private var title = ""
    private var playing = false
    private var positionMs = 0L
    private var positionAt = 0L
    private var durationMs = 0L
    private var started = false      // TV has reported PLAYING at least once
    private var ended = false        // TV stopped, at the end of the file or from its own remote
    private var holdPollUntil = 0L   // ignore stale poll results right after a command
    private var failures = 0
    private var message = ""
    private var refusalUntil = 0L
    private var error = false

    // TV volume (RenderingControl). volume = -1 means the TV doesn't support it.
    private var rendering: RenderingControl? = null
    private var renderingUrl: String? = null
    private var volumeProvider: VolumeProvider? = null
    private var volume = -1
    private var muted = false
    private var volumeDirty = false   // a new volume is waiting to be sent
    private var holdVolumeUntil = 0L  // ignore stale volume reads right after a change
    private var polls = 0
    private var loggedCastReducer = false
    private var loggedRestReducer = false
    private var loggedSoapNative = false

    private var shownMeta: Triple<String, String, Long>? = null
    private var shownNotification: List<Any>? = null

    private val rest = PausedRest()
    private var foregroundType = ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    private var serviceTicket: OperationGate.Ticket? = null
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        serviceTicket = SessionAdmission.beginWork("cast-service")
        if (serviceTicket == null) return
        AppLog.init(applicationContext)
        notificationManager = getSystemService(NotificationManager::class.java)
        notificationManager.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "Casting", NotificationManager.IMPORTANCE_LOW).apply {
                description = "Controls for the video or song playing on your TV"
                setShowBadge(false)
            }
        )
        session = MediaSession(this, "PixelCast").apply {
            setCallback(sessionCallback, mainHandler)
            setSessionActivity(openAppIntent())
            isActive = true
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        SessionAdmission.consume(intent)
        if (serviceTicket == null) { stopSelf(); return START_NOT_STICKY }
        when (intent?.action) {
            ACTION_CAST -> {
                // Must go foreground right away when started with startForegroundService().
                val notification = buildNotification()
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    startForeground(
                        NOTIFICATION_ID, notification,
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK,
                    )
                } else {
                    startForeground(NOTIFICATION_ID, notification)
                }
                foregroundType = ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
                notificationManager.cancel(ENDED_NOTIFICATION_ID)
                val items = intent.queue()
                val controlUrl = intent.getStringExtra(EXTRA_CONTROL_URL)
                if (items.isEmpty() || controlUrl == null) {
                    stopIfIdle()
                    return START_NOT_STICKY
                }
                val newTv = intent.getStringExtra(EXTRA_TV_NAME) ?: "TV"
                val renderingUrl = intent.getStringExtra(EXTRA_RENDERING_URL)
                castRequests++
                io.execute { load(CastQueue(items), controlUrl, newTv, renderingUrl) }
            }
            ACTION_PLAY -> { io.execute { play() }; stopIfIdle() }
            ACTION_PAUSE -> { io.execute { pause() }; stopIfIdle() }
            ACTION_TOGGLE -> { io.execute { if (playing) pause() else play() }; stopIfIdle() }
            ACTION_REWIND -> { io.execute { seekTo(currentPosition() - SKIP_MS) }; stopIfIdle() }
            ACTION_FORWARD -> { io.execute { seekTo(currentPosition() + SKIP_MS) }; stopIfIdle() }
            ACTION_NEXT -> { io.execute { skipTo(queue.index + 1) }; stopIfIdle() }
            ACTION_PREVIOUS -> { io.execute { skipTo(queue.index - 1) }; stopIfIdle() }
            ACTION_SEEK -> {
                val target = intent.getLongExtra(EXTRA_POSITION, 0)
                io.execute { seekTo(target) }
                stopIfIdle()
            }
            ACTION_STOP -> stopCasting()
            ACTION_VOLUME -> {
                val target = intent.getIntExtra(EXTRA_VOLUME, -1)
                io.execute { if (target >= 0) changeVolume(target) }
                stopIfIdle()
            }
            ACTION_MUTE -> {
                io.execute { setMuted(!muted) }
                stopIfIdle()
            }
            else -> stopIfIdle()
        }
        return START_NOT_STICKY
    }

    /** Started only to deliver a command, with nothing casting: don't linger. */
    private fun stopIfIdle() {
        val seen = castRequests
        io.execute {
            if (transport == null) mainHandler.post {
                if (seen == castRequests) {
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                }
            }
        }
    }

    /** Called by the system media controls (notification, lock screen, Bluetooth buttons). */
    private val sessionCallback = object : MediaSession.Callback() {
        override fun onPlay() { io.execute { play() } }
        override fun onPause() { io.execute { pause() } }
        override fun onStop() { stopCasting() }
        override fun onSeekTo(pos: Long) { io.execute { seekTo(pos) } }
        override fun onRewind() { io.execute { seekTo(currentPosition() - SKIP_MS) } }
        override fun onFastForward() { io.execute { seekTo(currentPosition() + SKIP_MS) } }
        override fun onSkipToNext() { io.execute { skipTo(queue.index + 1) } }
        override fun onSkipToPrevious() { io.execute { skipTo(queue.index - 1) } }
        override fun onCustomAction(action: String, extras: Bundle?) {
            when (action) {
                ACTION_REWIND -> io.execute { seekTo(currentPosition() - SKIP_MS) }
                ACTION_FORWARD -> io.execute { seekTo(currentPosition() + SKIP_MS) }
                ACTION_STOP -> stopCasting()
            }
        }
    }

    // ---------------------------------------------------------------- DLNA (io thread only)

    private fun load(newQueue: CastQueue, controlUrl: String, newTv: String, newRenderingUrl: String?) {
        rememberPosition()
        transport?.let { old -> runCatching { old.stop() } }
        transport = AvTransport(controlUrl)
        queue = newQueue
        tvName = newTv
        renderingUrl = newRenderingUrl
        rendering = null
        volume = -1
        loadCurrent()
    }

    /** Sends the queue's current file to the TV and starts it, at [from] or else where it was left before. */
    private fun loadCurrent(from: Long? = null) {
        val t = transport ?: return
        val item = queue.current ?: return
        cancelIdleStop()
        rest.reset()
        title = item.title
        playing = false
        started = false
        ended = false
        failures = 0
        error = false
        needsLoad = false
        durationMs = 0
        markPosition(0)
        continueAt = from ?: memory.positionOf(item.uri)
        continueAttempts = 0
        AppLog.add("CAST", "CAST_START_REQUESTED")
        update("Connecting to $tvName…")
        try {
            acquireLocks()
            val urls = server.serve(Uri.parse(item.uri), item.mime, t.host, item.subtitleUri?.let(Uri::parse))
            Log.i(TAG, "Casting ${urls.media}")
            t.setUri(urls.media, title, item.mime, urls.subtitle)
            // Some TVs need a moment after SetAVTransportURI before they accept Play.
            retry(times = 4, delayMs = 700) { t.play() }
            playing = true
            markPosition(0)
            holdPolling(3000)
            startPolling()
            if (rendering == null) setUpVolume()
            AppLog.add("CAST", "CAST_PLAYING")
            update("Playing on $tvName")
        } catch (e: Exception) {
            AppLog.add("CAST", "CAST_START_FAILED")
            Log.w(TAG, "Cast failed", e)
            needsLoad = true
            rendering = null
            volume = -1
            useLocalVolume()
            fail("Couldn't play on $tvName: ${e.message}")
            releaseLocks()
            stopLater(STOP_AFTER_FAILURE_MIN)
        }
    }

    private fun skipTo(position: Int) {
        val target = queue.skipTo(position)
        if (transport == null || target.index == queue.index) return
        rememberPosition()
        queue = target
        loadCurrent()
    }

    private fun play() {
        val t = transport ?: return
        if (needsLoad) {
            loadCurrent(continueAt)
            return
        }
        val rested = rest.resting
        var lost = false
        if (rested) {
            // Much can have happened while the phone slept: the TV went off, stopped, or already plays on.
            acquireLocks()
            holdPollUntil = 0L
            val before = failures
            poll()
            if (playing || needsLoad) {
                pollSoon()
                return
            }
            lost = failures > before || server.moved(t.host)
        }
        val again = ended
        val place = PausedRest.placeToGoOn(again, continueAt, currentPosition())
        if (again) acquireLocks()
        if (!lost && command("play") { t.play() }) {
            rest.reset()
            cancelIdleStop()
            playing = true
            // After the video finished, Play starts it again from the beginning. The TV may still
            // say STOPPED for a moment, so wait for it to really play before believing that again.
            markPosition(if (again) 0 else positionMs)
            if (again) started = false
            ended = false
            pollSoon()
            update("Playing on $tvName")
        } else if (rested || again) {
            // The TV let go of the file in the meantime: send it again and go on from the same place.
            loadCurrent(place)
        }
    }

    private fun pause() {
        val t = transport ?: return
        val pos = currentPosition()
        if (command("pause") { t.pause() }) {
            playing = false
            markPosition(pos)
            rememberPosition()
            update(PausedRest.PAUSED)
        }
    }

    private fun seekTo(target: Long) {
        val t = transport ?: return
        val pos = SeekLimits.clamp(target, durationMs)
        if (command("seek") { t.seek(pos) }) {
            continueAt = 0
            markPosition(pos)
            update(null)
        }
    }

    /** Keeps the place in a long video for next time (or forgets it once it's watched). */
    private fun rememberPosition() {
        val item = queue.current ?: return
        // Not known yet, or the TV hasn't reached the saved place: leave what was saved alone.
        if (transport == null || durationMs <= 0 || !started || continueAt > 0) return
        memory.save(item.uri, currentPosition(), durationMs)
    }

    /** Goes back to the saved place, once the TV is really playing (seeking earlier is refused). */
    private fun continueFromSavedPlace(t: AvTransport): String? {
        val target = continueAt
        return try {
            t.seek(target)
            continueAt = 0
            holdPolling(1500)
            markPosition(target)
            "Continuing from ${formatTime(target)}"
        } catch (e: Exception) {
            Log.w(TAG, "resume failed", e)
            if (++continueAttempts >= RESUME_ATTEMPTS) continueAt = 0
            null
        }
    }

    private fun stopLater(minutes: Long) {
        cancelIdleStop()
        idleStop = runCatching { io.schedule({ stopCasting() }, minutes, TimeUnit.MINUTES) }.getOrNull()
    }

    private fun cancelIdleStop() {
        idleStop?.cancel(false)
        idleStop = null
    }

    // ---------------------------------------------------------------- TV volume (io thread only)

    /** Reads the TV's volume and, if it has one, hands the phone's volume buttons to the TV. */
    private fun setUpVolume() {
        val r = renderingUrl?.let(::RenderingControl)
        val current = r?.let { runCatching { it.volume() }.getOrNull() }
        if (r == null || current == null) {
            rendering = null
            volume = -1
            useLocalVolume()
            return
        }
        rendering = r
        volume = current
        muted = runCatching { r.muted() }.getOrNull() ?: false
        if (volumeProvider == null) {
            val provider = object : VolumeProvider(
                VOLUME_CONTROL_ABSOLUTE, RenderingControl.MAX_VOLUME, current,
            ) {
                override fun onSetVolumeTo(volume: Int) {
                    io.execute { changeVolume(volume) }
                }

                override fun onAdjustVolume(direction: Int) {
                    io.execute {
                        when (direction) {
                            AudioManager.ADJUST_RAISE -> changeVolume(volume + VOLUME_STEP)
                            AudioManager.ADJUST_LOWER -> changeVolume(volume - VOLUME_STEP)
                            AudioManager.ADJUST_MUTE -> setMuted(true)
                            AudioManager.ADJUST_UNMUTE -> setMuted(false)
                            AudioManager.ADJUST_TOGGLE_MUTE -> setMuted(!muted)
                        }
                    }
                }
            }
            volumeProvider = provider
            session.setPlaybackToRemote(provider)
        } else {
            volumeProvider?.currentVolume = current
        }
    }

    private fun useLocalVolume() {
        if (volumeProvider == null) return
        volumeProvider = null
        session.setPlaybackToLocal(
            AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                .build()
        )
    }

    /**
     * Shows the new volume straight away and sends it to the TV once the queue is clear,
     * so holding a volume button doesn't pile up one TV request per step.
     */
    private fun changeVolume(target: Int) {
        if (rendering == null) return
        volume = target.coerceIn(0, RenderingControl.MAX_VOLUME)
        volumeProvider?.currentVolume = volume
        holdVolumeUntil = SystemClock.elapsedRealtime() + 3000
        update(null)
        if (!volumeDirty) {
            volumeDirty = true
            io.execute { sendVolume() }
        }
    }

    private fun sendVolume() {
        volumeDirty = false
        val r = rendering ?: return
        try {
            r.setVolume(volume)
            // Turning the volume up or down also turns mute off, like the TV remote.
            if (muted) {
                r.setMuted(false)
                muted = false
                update(null)
            }
        } catch (e: Exception) {
            Log.w(TAG, "volume failed", e)
            refused("TV didn't accept the volume change")
        }
    }

    private fun setMuted(mute: Boolean) {
        val r = rendering ?: return
        try {
            r.setMuted(mute)
            muted = mute
            holdVolumeUntil = SystemClock.elapsedRealtime() + 3000
            update(null)
        } catch (e: Exception) {
            Log.w(TAG, "mute failed", e)
            refused("TV didn't accept mute")
        }
    }

    /** Picks up volume changes made with the TV remote. */
    private fun pollVolume() {
        val r = rendering ?: return
        if (volumeDirty || SystemClock.elapsedRealtime() < holdVolumeUntil) return
        runCatching {
            r.volume()?.let { v ->
                volume = v
                volumeProvider?.currentVolume = v
            }
            r.muted()?.let { muted = it }
        }
    }

    /** Stays on screen long enough to read; the next look at the TV would replace it within a second. */
    private fun refused(text: String) {
        refusalUntil = SystemClock.elapsedRealtime() + REFUSAL_SHOWN_MS
        update(text)
    }

    /** Runs one TV command. True when the TV accepted it; otherwise the screen says it didn't. */
    private fun command(name: String, block: () -> Unit): Boolean =
        try {
            block()
            holdPolling(1500)
            refusalUntil = 0L
            error = false
            failures = 0
            true
        } catch (e: Exception) {
            Log.w(TAG, "$name failed", e)
            refused("TV didn't accept $name: ${e.message}")
            false
        }

    private fun poll() {
        val t = transport ?: return
        if (needsLoad || SystemClock.elapsedRealtime() < holdPollUntil) return
        try {
            val (state, pos, dur) = TvMoment.read(t::positionInfo, t::transportState)
            val reached = currentPosition()
            if (!loggedSoapNative && CastNative.soapUsed) {
                loggedSoapNative = true
                Log.i("CastNative", "Rust UPnP response parser used")
            }
            failures = 0
            if (error) {
                error = false
                cancelIdleStop()
            }
            if (dur != null && dur > 0) durationMs = dur
            var newMessage: String? = null
            val action = CastNative.poll(state, started, ended, queue.hasNext, reached, durationMs, pos != null)
            if (!loggedCastReducer && CastNative.pollUsed) {
                loggedCastReducer = true
                Log.i("CastNative", "Rust TV session reducer used")
            }
            when (action) {
                CastNative.PLAYING -> {
                    // Also started again with the TV remote, after a stop or a long pause.
                    if (ended) cancelIdleStop()
                    holdLocks()
                    playing = true; started = true; ended = false
                    if (pos != null) markPosition(pos)
                    newMessage = if (continueAt > 0) continueFromSavedPlace(t) else null
                    if (newMessage == null) newMessage = "Playing on $tvName"
                }
                CastNative.PAUSED -> {
                    playing = false; newMessage = PausedRest.PAUSED
                    if (pos != null) markPosition(pos)
                }
                CastNative.STOPPED, CastNative.NEXT, CastNative.FINISHED -> {
                    markPosition(reached)
                    rememberPosition()
                    playing = false
                    if (action == CastNative.STOPPED) {
                        // Someone pressed Stop on the TV remote: Play goes on from there.
                        continueAt = reached
                        continueAttempts = 0
                        newMessage = "Stopped on the TV"
                    } else if (action == CastNative.NEXT) {
                        queue = queue.skipTo(queue.index + 1)
                        loadCurrent()
                        return
                    } else {
                        newMessage = "Finished — press play to watch again"
                    }
                    ended = true
                    rest.restNow { releaseLocks() }
                    stopLater(STOP_AFTER_FINISH_MIN)
                }
                CastNative.POSITION_ONLY -> if (pos != null) markPosition(pos)
                else -> Unit
            }
            // Preserve TV volume sync even while transport polling is slowed.
            if (++polls % VOLUME_POLL_EVERY == 0 || !playing) pollVolume()
            if (playing && polls % SAVE_POSITION_EVERY == 0) rememberPosition()
            update(newMessage.takeIf { ended || SystemClock.elapsedRealtime() >= refusalUntil })
        } catch (e: Exception) {
            failures++
            if (CastNative.policy(8, failures.toLong())?.let { it == 1L } ?: (failures == 5)) {
                fail("Lost connection to $tvName")
                stopLater(STOP_AFTER_FAILURE_MIN)
            }
        }
    }

    private fun startPolling() {
        if (pollTask == null) scheduleNextPoll(1L)
    }

    /** Doesn't wait for the next look, which can be half a minute away after a long pause. */
    private fun pollSoon() {
        pollTask?.cancel(false)
        scheduleNextPoll(1L)
    }

    /** A paused cast doesn't keep the phone awake for hours; see [PausedRest]. */
    private fun restIfPaused() {
        if (transport == null) return
        val rests = rest.look(playing, SystemClock.elapsedRealtime()) {
            rememberPosition()
            releaseLocks()
        }
        if (!rests) return
        if (!loggedRestReducer && CastNative.restUsed) {
            loggedRestReducer = true
            Log.i("CastNative", "Rust paused rest reducer used")
        }
        AppLog.add("CAST", "CAST_RESTING")
        update(null)
    }

    /**
     * Android takes a media service that has been paused for 10 minutes off the foreground and ends it soon
     * after. A resting cast isn't playing media, it keeps a connection to the TV, so it says exactly that.
     */
    private fun showWhatWeDo() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q || transport == null) return
        val type = when {
            playing -> ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
            rest.resting -> ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
            else -> foregroundType
        }
        if (type == foregroundType) return
        runCatching { startForeground(NOTIFICATION_ID, buildNotification(), type) }
            .onSuccess { foregroundType = type }
            .onFailure { Log.w(TAG, "foreground type", it) }
    }

    /** On a thread of the file server: the TV plays on (or fills its buffer), so the phone has to stay awake. */
    private fun tvReadsTheFile() {
        if (!rest.wakeForTv(SystemClock.elapsedRealtime()) { acquireLocks() }) return
        runCatching { io.execute { if (transport != null) pollSoon() } }
    }

    /** One scheduled task at a time; paused/finished TV sessions do not need 1Hz UPnP traffic. */
    private fun scheduleNextPoll(delaySeconds: Long) {
        pollTask = runCatching {
            io.schedule({
                try {
                    poll()
                    restIfPaused()
                } finally {
                    val next = CastPollingPolicy.delaySeconds(
                        active = transport != null, playing = playing, resting = rest.resting, watched = listener != null)
                    if (next != null && !io.isShutdown) scheduleNextPoll(next)
                    else pollTask = null
                }
            }, delaySeconds, TimeUnit.SECONDS)
        }.getOrNull()
    }

    private fun holdPolling(ms: Long) {
        holdPollUntil = SystemClock.elapsedRealtime() + ms
    }

    private fun markPosition(ms: Long) {
        positionMs = ms
        positionAt = SystemClock.elapsedRealtime()
    }

    private fun currentPosition(): Long {
        val pos = if (playing) positionMs + (SystemClock.elapsedRealtime() - positionAt) else positionMs
        return if (durationMs > 0) pos.coerceAtMost(durationMs) else pos
    }

    private fun fail(msg: String) {
        AppLog.add("CAST", "CAST_ERROR")
        error = true
        playing = false
        update(msg)
    }

    private inline fun retry(times: Int, delayMs: Long, block: () -> Unit) {
        var last: Exception? = null
        repeat(times) {
            try {
                block(); return
            } catch (e: Exception) {
                last = e
                Thread.sleep(delayMs)
            }
        }
        throw last ?: IllegalStateException("retry failed")
    }

    // ---------------------------------------------------------------- stop & cleanup

    private fun stopCasting() {
        AppLog.add("CAST", "CAST_STOP_REQUESTED")
        val seen = castRequests
        io.execute {
            rememberPosition()
            cancelIdleStop()
            pollTask?.cancel(false)
            pollTask = null
            transport?.let { t -> runCatching { t.stop() } }
            transport = null
            queue = CastQueue()
            needsLoad = false
            rendering = null
            volume = -1
            useLocalVolume()
            playing = false
            rest.reset()
            server.shutdown()
            releaseLocks()
            publish(Status())
            mainHandler.post {
                // A new cast may have been requested while the TV was still answering Stop.
                if (seen == castRequests) {
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                }
            }
        }
    }

    override fun onDestroy() {
        val ticket = serviceTicket
        serviceTicket = null
        if (ticket == null) {
            io.shutdown()
        } else {
            // Keep admission until every already queued cast command has returned.
            // Do not cancel an active cast to obtain an updater reservation.
            try {
                AppLog.add("CAST", "CAST_SERVICE_RELEASED")
                pollTask?.cancel(false)
                idleStop?.cancel(false)
                io.shutdown()
                rest.reset()
                server.shutdown()
                releaseLocks()
                session.isActive = false
                session.release()
                if (transport != null) sayItEnded()
            } finally {
                // No timer or worker while idle. This one-shot waiter only exists
                // during teardown and fails closed if a cast command cannot finish.
                Thread({
                    try {
                        if (io.awaitTermination(Long.MAX_VALUE, TimeUnit.NANOSECONDS)) ticket.close()
                    } catch (_: InterruptedException) { Thread.currentThread().interrupt() }
                }, "cast-admission-teardown").start()
            }
        }
        super.onDestroy()
    }

    /** Android ended the cast, not the user: no dead Play button in the app, and a word on how to go on. */
    private fun sayItEnded() {
        AppLog.add("CAST", "CAST_ENDED_BY_SYSTEM")
        val text = PausedRest.endedText(title, queue.current?.let { memory.positionOf(it.uri) } ?: 0L)
        transport = null
        publish(Status())
        notificationManager.notify(
            ENDED_NOTIFICATION_ID,
            Notification.Builder(this, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_cast)
                .setContentTitle("The cast to $tvName has ended")
                .setContentText(text)
                .setContentIntent(openAppIntent())
                .setAutoCancel(true)
                .build()
        )
    }

    @Synchronized
    private fun holdLocks() { if (wakeLock == null) acquireLocks() }

    @Synchronized
    @Suppress("DEPRECATION") // FULL_HIGH_PERF still keeps Wi-Fi awake for a foreground service.
    private fun acquireLocks() {
        if (wakeLock == null) {
            wakeLock = getSystemService(PowerManager::class.java)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "PixelCast:cast")
                .apply { setReferenceCounted(false) }
        }
        // Not reference counted: a further file in the queue simply restarts the 6 hours.
        wakeLock?.acquire(6 * 60 * 60 * 1000L)
        if (wifiLock == null) {
            wifiLock = applicationContext.getSystemService(WifiManager::class.java)
                .createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "PixelCast:cast")
                .apply { setReferenceCounted(false); acquire() }
        }
    }

    @Synchronized
    private fun releaseLocks() {
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
        wifiLock?.let { if (it.isHeld) it.release() }
        wifiLock = null
    }

    // ---------------------------------------------------------------- session + notification

    private fun update(newMessage: String?) {
        if (newMessage != null) message = newMessage
        val position = currentPosition()

        val meta = Triple(title, tvName, durationMs)
        if (meta != shownMeta) {
            session.setMetadata(
                MediaMetadata.Builder()
                    .putString(MediaMetadata.METADATA_KEY_TITLE, title)
                    .putString(MediaMetadata.METADATA_KEY_ARTIST, "on $tvName")
                    .putLong(MediaMetadata.METADATA_KEY_DURATION, durationMs)
                    .build()
            )
            shownMeta = meta
        }

        val state = when {
            error -> PlaybackState.STATE_ERROR
            transport == null -> PlaybackState.STATE_NONE
            playing -> PlaybackState.STATE_PLAYING
            else -> PlaybackState.STATE_PAUSED
        }
        session.setPlaybackState(
            PlaybackState.Builder()
                .setActions(
                    PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE or
                        PlaybackState.ACTION_PLAY_PAUSE or PlaybackState.ACTION_SEEK_TO or
                        PlaybackState.ACTION_STOP or PlaybackState.ACTION_FAST_FORWARD or
                        PlaybackState.ACTION_REWIND or
                        (if (queue.hasNext) PlaybackState.ACTION_SKIP_TO_NEXT else 0L) or
                        (if (queue.hasPrevious) PlaybackState.ACTION_SKIP_TO_PREVIOUS else 0L)
                )
                // With no previous/next actions, Android puts the first two custom
                // actions in those slots: back 10 s on the left, forward 10 s on the right.
                .addCustomAction(customAction(ACTION_REWIND, "Back 10s", R.drawable.ic_rewind))
                .addCustomAction(customAction(ACTION_FORWARD, "Forward 10s", R.drawable.ic_forward))
                .addCustomAction(customAction(ACTION_STOP, "Stop casting", R.drawable.ic_stop))
                .setState(state, position, if (playing) 1f else 0f, SystemClock.elapsedRealtime())
                .apply { if (error) setErrorMessage(message) }
                .build()
        )

        val shown = listOf(playing, title, tvName, if (waiting) message else "")
        if (shown != shownNotification) {
            notificationManager.notify(NOTIFICATION_ID, buildNotification())
            shownNotification = shown
        }
        showWhatWeDo()

        publish(
            Status(
                active = transport != null,
                tvName = tvName,
                title = title,
                playing = playing,
                positionMs = position,
                durationMs = durationMs,
                message = message,
                volume = if (transport != null) volume else -1,
                muted = muted,
                hasPrevious = transport != null && queue.hasPrevious,
                hasNext = transport != null && queue.hasNext,
                queueLabel = queue.label,
            )
        )
    }

    private fun customAction(action: String, label: String, icon: Int) =
        PlaybackState.CustomAction.Builder(action, label, icon).build()

    /** Resting, or not playing again yet since. */
    private val waiting: Boolean
        get() = transport != null && !playing &&
            (rest.resting || foregroundType == ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)

    /**
     * Android takes the media controls of something paused away after 10 minutes, and with them the only sign of
     * this cast outside the app. So a waiting cast shows an ordinary notification, which stays.
     */
    private fun waitingNotification(): Notification =
        Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_cast)
            .setContentTitle(title.ifEmpty { "PixelCast" })
            .setContentText(PausedRest.waitingText(message, tvName))
            .setContentIntent(openAppIntent())
            .setOngoing(true)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .addAction(notificationAction(R.drawable.ic_play, "Play", ACTION_PLAY))
            .addAction(notificationAction(R.drawable.ic_stop, "Stop", ACTION_STOP))
            .build()

    private fun buildNotification(): Notification {
        if (waiting) return waitingNotification()
        val playPause = if (playing) {
            notificationAction(R.drawable.ic_pause, "Pause", ACTION_PAUSE)
        } else {
            notificationAction(R.drawable.ic_play, "Play", ACTION_PLAY)
        }
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_cast)
            .setContentTitle(title.ifEmpty { "PixelCast" })
            .setContentText(if (tvName.isEmpty()) "Connecting…" else "on $tvName")
            .setContentIntent(openAppIntent())
            .setOngoing(true)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setCategory(Notification.CATEGORY_TRANSPORT)
            // Android 12 and older use these buttons; Android 13+ builds them from the session.
            .addAction(notificationAction(R.drawable.ic_rewind, "Back 10s", ACTION_REWIND))
            .addAction(playPause)
            .addAction(notificationAction(R.drawable.ic_forward, "Forward 10s", ACTION_FORWARD))
            .addAction(notificationAction(R.drawable.ic_stop, "Stop", ACTION_STOP))
            .setStyle(
                Notification.MediaStyle()
                    .setMediaSession(session.sessionToken)
                    .setShowActionsInCompactView(0, 1, 2)
            )
            .build()
    }

    private fun notificationAction(icon: Int, label: String, action: String): Notification.Action {
        val intent = Intent(this, CastService::class.java).setAction(action)
        val pending = PendingIntent.getService(
            this, action.hashCode(), intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return Notification.Action.Builder(Icon.createWithResource(this, icon), label, pending).build()
    }

    private fun openAppIntent(): PendingIntent = PendingIntent.getActivity(
        this, 0,
        Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )
}
