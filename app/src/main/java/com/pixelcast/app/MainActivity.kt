package com.pixelcast.app

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
import android.provider.Settings
import android.widget.Toast
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.pixelcast.app.CastService.Companion.putQueue
import kotlin.concurrent.thread
import org.json.JSONArray
import org.json.JSONObject

class MainActivity : AdmittedActivity() {
    private companion object { const val MADE_HERE = "Subtitles made on this phone" }

    private val prefs by lazy { getSharedPreferences("pixelcast", MODE_PRIVATE) }

    private val memory by lazy { PlaybackMemory(prefs) }
    private var resumeEnabled by mutableStateOf(true)

    /** The picked files, in playing order. Subtitles apply when there is just one. */
    private val media = mutableStateListOf<CastItem>()
    private val mediaUri: Uri? get() = media.singleOrNull()?.uri?.let(Uri::parse)
    private var continuesAt by mutableStateOf(0L)
    private var subtitleUri: Uri? = null
    private var subtitleName by mutableStateOf<String?>(null)

    private val models by lazy { SpeechModels(this) }
    private val made by lazy { MadeSubtitles(this) }
    private var readyLanguages by mutableStateOf(emptySet<SpeechLanguage>())
    private var autoSubtitles by mutableStateOf(false)
    private var suggestedLanguage by mutableStateOf(SpeechLanguage.ENGLISH)

    private val tvs = mutableStateListOf<Renderer>()
    private var selected by mutableStateOf<Renderer?>(null)
    private var searching by mutableStateOf(false)
    private var searchHint by mutableStateOf("")
    private var castStatus by mutableStateOf(CastService.status)

    private val pickMedia = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty()) {
            // Keep access after the app restarts, so the last files are still there.
            uris.forEach { uri ->
                runCatching {
                    contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
            }
            setMedia(uris, remember = true)
        }
    }

    private val pickSubtitle = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) setSubtitle(uri)
    }

    private var localNetworkBlocked by mutableStateOf(false)
    private var afterLocalNetwork: (() -> Unit)? = null
    private var openSettingsIfRefused = false
    private val permissions =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
            localNetworkBlocked = LocalNetworkAccess.needed(this)
            val next = afterLocalNetwork
            afterLocalNetwork = null
            if (!localNetworkBlocked) next?.invoke()
            // Android stops asking after two refusals; its settings page is then the only way.
            else if (openSettingsIfRefused && !shouldShowRequestPermissionRationale(LocalNetworkAccess.PERMISSION)) {
                openAppSettings()
            }
            openSettingsIfRefused = false
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        if (!sessionAdmitted) return
        LiveUpdater.init(this)
        restoreLast()
        handleShare(intent)
        if (savedInstanceState == null) {
            // One request for both: Android drops a second one made while the first is showing.
            val wanted = buildList {
                if (LocalNetworkAccess.needed(this@MainActivity)) add(LocalNetworkAccess.PERMISSION)
                if (Build.VERSION.SDK_INT >= 33 &&
                    checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
                ) add(Manifest.permission.POST_NOTIFICATIONS)
            }
            if (LocalNetworkAccess.PERMISSION in wanted) afterLocalNetwork = ::findTvs else findTvs()
            if (wanted.isNotEmpty()) permissions.launch(wanted.toTypedArray())
        } else {
            localNetworkBlocked = LocalNetworkAccess.needed(this)
        }

        val actions = UiActions(
            pickMedia = { pickMedia.launch(arrayOf("video/*", "audio/*")) },
            // .srt files have no reliable MIME type, so show everything and check the name.
            pickSubtitle = { pickSubtitle.launch(arrayOf("*/*")) },
            allowLocalNetwork = {
                openSettingsIfRefused = true
                askLocalNetwork(::findTvs)
            },
            setResume = {
                memory.enabled = it
                resumeEnabled = it
                refreshContinuesAt()
            },
            next = { send(CastService.ACTION_NEXT) },
            previous = { send(CastService.ACTION_PREVIOUS) },
            clearSubtitle = {
                if (subtitleName == MADE_HERE) media.singleOrNull()?.let { made.decline(it.uri) }
                clearSubtitle()
            },
            makeSubtitles = ::makeSubtitles,
            cancelSubtitles = { SubtitleService.cancel(this) },
            setAutoSubtitles = {
                autoSubtitles = it
                prefs.edit().putBoolean("autoSubtitles", it).apply()
                considerSubtitles()
            },
            removeLanguage = {
                models.remove(it)
                refreshLanguages()
            },
            findTvs = ::findTvs,
            selectTv = { selected = it },
            cast = ::cast,
            togglePlay = { send(CastService.ACTION_TOGGLE) },
            rewind = { send(CastService.ACTION_REWIND) },
            forward = { send(CastService.ACTION_FORWARD) },
            stop = { send(CastService.ACTION_STOP) },
            quit = {
                send(CastService.ACTION_STOP)
                finishAndRemoveTask()
            },
            seekTo = { send(CastService.ACTION_SEEK, it) },
            setVolume = { volume ->
                if (!SessionAdmission.dispatch(this,
                        Intent(this, CastService::class.java)
                            .setAction(CastService.ACTION_VOLUME)
                            .putExtra(CastService.EXTRA_VOLUME, volume),
                        foreground = false)) SessionAdmission.notifyBusy(this)
            },
            toggleMute = { send(CastService.ACTION_MUTE) },
        )
        setContent {
            val work by SubtitleService.work.collectAsState()
            LaunchedEffect(work.phase) { onSubtitleWork(work) }
            PixelCastTheme {
                CastScreen(
                    UiState(
                        media = media.toList(),
                        continuesAtMs = continuesAt,
                        resumeEnabled = resumeEnabled,
                        localNetworkBlocked = localNetworkBlocked,
                        subtitleName = subtitleName,
                        subtitleWork = work,
                        readyLanguages = readyLanguages,
                        suggestedLanguage = suggestedLanguage,
                        autoSubtitles = autoSubtitles,
                        tvs = tvs.toList(),
                        selected = selected,
                        searching = searching,
                        searchHint = searchHint,
                        status = castStatus,
                    ),
                    actions,
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (!sessionAdmitted) return
        handleShare(intent)
    }

    override fun onResume() {
        super.onResume()
        if (!sessionAdmitted) return
        LiveUpdater.onResume(this)
        CastService.listener = {
            // The saved place changes when a cast pauses, stops or moves on.
            if (it.playing != castStatus.playing || it.active != castStatus.active) refreshContinuesAt()
            castStatus = it
        }
        castStatus = CastService.status
        refreshContinuesAt()
        // Allowed in Android's settings meanwhile?
        if (localNetworkBlocked && !LocalNetworkAccess.needed(this)) {
            localNetworkBlocked = false
            findTvs()
        }
    }

    override fun onPause() {
        if (!sessionAdmitted) { super.onPause(); return }
        CastService.listener = null
        super.onPause()
    }

    // ---------------------------------------------------------------- media

    @Suppress("DEPRECATION")
    private fun handleShare(intent: Intent?) {
        val uris: List<Uri> = when (intent?.action) {
            Intent.ACTION_SEND -> listOfNotNull(
                if (Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
                else intent.getParcelableExtra(Intent.EXTRA_STREAM)
            )
            Intent.ACTION_SEND_MULTIPLE ->
                if (Build.VERSION.SDK_INT >= 33) intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java).orEmpty()
                else intent.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM).orEmpty()
            else -> return
        }
        // Shared files are only readable for this session, so don't remember them.
        if (uris.isNotEmpty()) setMedia(uris, remember = false)
    }

    private fun setMedia(uris: List<Uri>, remember: Boolean) {
        // Subtitles belong to one video. A shared (not remembered) video leaves the
        // remembered video's subtitles saved for next time.
        if (uris.singleOrNull() != mediaUri || uris.size > 1) clearSubtitle(forget = remember)
        media.clear()
        media += uris.distinct().map { uri ->
            CastItem(uri.toString(), runCatching { contentResolver.getType(uri) }.getOrNull() ?: "video/mp4", displayName(uri))
        }
        refreshContinuesAt()
        if (remember) {
            val saved = JSONArray()
            media.forEach { saved.put(JSONObject().put("uri", it.uri).put("mime", it.mime).put("title", it.title)) }
            prefs.edit().putString("media", saved.toString())
                // Written by versions that kept a single file.
                .remove("mediaUri").remove("mediaMime").remove("mediaTitle")
                .apply()
        }
        considerSubtitles()
    }

    // ---------------------------------------------------------------- subtitles made on this phone

    private fun refreshLanguages() {
        readyLanguages = SpeechLanguage.entries.filter(models::ready).toSet()
        autoSubtitles = prefs.getBoolean("autoSubtitles", false) && readyLanguages.isNotEmpty()
    }

    /** Uses subtitles made earlier for this video, or makes them if the user wants that for every video. */
    private fun considerSubtitles() {
        val item = media.singleOrNull() ?: return
        if (item.mime.startsWith("audio") || subtitleUri != null) return
        useMade(item)
        val ticket = SessionAdmission.beginWork("media-language") ?: return
        thread(name = "language") {
            try {
                // The file may name its language; otherwise the last one used is the best guess.
                val spoken = SpeechLanguage.of(SubtitleMaker(this).spokenLanguage(Uri.parse(item.uri)))
                    ?: SpeechLanguage.named(prefs.getString("speechLanguage", null)) ?: SpeechLanguage.ENGLISH
                runOnUiThread {
                    if (isDestroyed || media.singleOrNull() != item) return@runOnUiThread
                    suggestedLanguage = spoken
                    if (AutoSubtitles.shouldStart(this, autoSubtitles, item.mime, subtitleUri != null || made.declined(item.uri),
                            models.ready(spoken), SubtitleService.work.value.busy)) SubtitleService.start(this, item, spoken)
                }
            } finally { ticket.close() }
        }
    }

    private fun useMade(item: CastItem) {
        val file = made.of(item.uri) ?: return
        subtitleUri = Uri.fromFile(file)
        subtitleName = MADE_HERE
    }

    private fun makeSubtitles(language: SpeechLanguage) {
        val item = media.singleOrNull() ?: return
        prefs.edit().putString("speechLanguage", language.name).apply()
        SubtitleService.seen()
        SubtitleService.start(this, item, language)
    }

    private fun onSubtitleWork(work: SubtitleWork) {
        refreshLanguages()
        if (work.phase == SubtitleWork.Phase.DONE) {
            media.singleOrNull()?.takeIf { it.uri == work.video && subtitleUri == null }?.let(::useMade)
            SubtitleService.seen()
        }
    }

    private fun rememberedMedia(): List<CastItem> {
        val saved = prefs.getString("media", null)
        if (saved != null) return runCatching {
            val list = JSONArray(saved)
            List(list.length()) { list.getJSONObject(it) }
                .map { CastItem(it.getString("uri"), it.getString("mime"), it.getString("title")) }
        }.getOrDefault(emptyList())
        val old = prefs.getString("mediaUri", null) ?: return emptyList()
        return listOf(CastItem(old, prefs.getString("mediaMime", null) ?: "video/mp4", prefs.getString("mediaTitle", null) ?: "Video"))
    }

    private fun refreshContinuesAt() {
        continuesAt = media.singleOrNull()?.let { memory.positionOf(it.uri) } ?: 0L
    }

    private fun setSubtitle(uri: Uri) {
        val name = displayName(uri)
        if (!SubtitleText.supported(name)) {
            Toast.makeText(this, "Choose an .srt or .vtt subtitle file", Toast.LENGTH_LONG).show()
            return
        }
        subtitleUri = uri
        subtitleName = name
        // Remember subtitles only for the remembered video (not for one shared in).
        val rememberedVideo = mediaUri != null && rememberedMedia().singleOrNull()?.uri == mediaUri.toString()
        if (rememberedVideo && runCatching {
                contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }.isSuccess
        ) {
            prefs.getString("subtitleUri", null)?.takeIf { it != uri.toString() }?.let { old ->
                runCatching {
                    contentResolver.releasePersistableUriPermission(
                        Uri.parse(old), Intent.FLAG_GRANT_READ_URI_PERMISSION,
                    )
                }
            }
            prefs.edit()
                .putString("subtitleUri", uri.toString())
                .putString("subtitleName", name)
                .putString("subtitleFor", mediaUri?.toString())
                .apply()
        }
    }

    private fun clearSubtitle(forget: Boolean = true) {
        if (forget) {
            prefs.getString("subtitleUri", null)?.let { old ->
                runCatching {
                    contentResolver.releasePersistableUriPermission(
                        Uri.parse(old), Intent.FLAG_GRANT_READ_URI_PERMISSION,
                    )
                }
            }
            prefs.edit().remove("subtitleUri").remove("subtitleName").remove("subtitleFor").apply()
        }
        subtitleUri = null
        subtitleName = null
    }

    private fun displayName(uri: Uri): String =
        runCatching {
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
                if (it.moveToFirst()) it.getString(0) else null
            }
        }.getOrNull() ?: uri.lastPathSegment ?: "Video"

    // ---------------------------------------------------------------- TVs

    private fun askLocalNetwork(next: () -> Unit) {
        afterLocalNetwork = next
        permissions.launch(arrayOf(LocalNetworkAccess.PERMISSION))
    }

    private fun openAppSettings() {
        runCatching {
            startActivity(
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null))
            )
        }
    }

    private fun findTvs() {
        if (LocalNetworkAccess.needed(this)) {
            askLocalNetwork(::findTvs)
            return
        }
        if (searching) return
        val ticket = SessionAdmission.beginWork("tv-discovery") ?: return
        searching = true
        searchHint = "Looking for TVs on your Wi-Fi…"
        thread(name = "ssdp") {
            try {
                val found = runCatching { SsdpDiscovery.discover(this) }.getOrDefault(emptyList())
                runOnUiThread {
                    if (isDestroyed) return@runOnUiThread
                    searching = false
                    found.forEach { r ->
                        // Replace a remembered TV with the fresh answer (it may have new details).
                        val i = tvs.indexOfFirst { it.controlUrl == r.controlUrl }
                        if (i >= 0) tvs[i] = r else tvs += r
                        if (selected?.controlUrl == r.controlUrl) selected = r
                    }
                    if (selected == null && tvs.size == 1) selected = tvs.first()
                    searchHint = when {
                        found.isNotEmpty() -> "Found ${found.size} TV(s)"
                        tvs.isNotEmpty() -> "No new TVs answered. Your last TV is still listed."
                        else -> "No TVs found. Check the TV is on and on the same Wi-Fi, then try again."
                    }
                }
            } finally { ticket.close() }
        }
    }

    // ---------------------------------------------------------------- casting

    private fun cast() {
        if (media.isEmpty()) return
        val tv = selected ?: return
        if (LocalNetworkAccess.needed(this)) {
            askLocalNetwork(::cast)
            return
        }
        prefs.edit()
            .putString("tvName", tv.name)
            .putString("tvControl", tv.controlUrl)
            .putString("tvRendering", tv.renderingUrl)
            .apply()
        if (!SessionAdmission.dispatch(this,
            Intent(this, CastService::class.java)
                .setAction(CastService.ACTION_CAST)
                .putQueue(media.map { it.copy(subtitleUri = subtitleUri?.toString().takeIf { _ -> media.size == 1 }) })
                .putExtra(CastService.EXTRA_CONTROL_URL, tv.controlUrl)
                .putExtra(CastService.EXTRA_TV_NAME, tv.name)
                .putExtra(CastService.EXTRA_RENDERING_URL, tv.renderingUrl),
            foreground = true,
        )) SessionAdmission.notifyBusy(this)
    }

    private fun send(action: String, position: Long? = null) {
        val intent = Intent(this, CastService::class.java).setAction(action)
        position?.let { intent.putExtra(CastService.EXTRA_POSITION, it) }
        if (!SessionAdmission.dispatch(this, intent, foreground = false)) SessionAdmission.notifyBusy(this)
    }

    private fun restoreLast() {
        resumeEnabled = memory.enabled
        refreshLanguages()
        val readable = contentResolver.persistedUriPermissions.filter { it.isReadPermission }.map { it.uri.toString() }.toSet()
        media += rememberedMedia().filter { it.uri in readable }
        media.singleOrNull()?.let { restoreSubtitle(it.uri) }
        considerSubtitles()
        refreshContinuesAt()
        val name = prefs.getString("tvName", null)
        val control = prefs.getString("tvControl", null)
        if (name != null && control != null) {
            val last = Renderer(name, control, prefs.getString("tvRendering", null))
            tvs += last
            selected = last
        }
    }

    private fun restoreSubtitle(forMedia: String) {
        if (prefs.getString("subtitleFor", null) != forMedia) return
        val saved = prefs.getString("subtitleUri", null) ?: return
        val uri = Uri.parse(saved)
        if (contentResolver.persistedUriPermissions.any { it.uri == uri && it.isReadPermission }) {
            subtitleUri = uri
            subtitleName = prefs.getString("subtitleName", null) ?: "Subtitles"
        }
    }
}
