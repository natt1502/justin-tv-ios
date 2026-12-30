package vn.justindo.tv.player

import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import vn.justindo.tv.JustinApp
import vn.justindo.tv.R
import vn.justindo.tv.core.AppLang
import vn.justindo.tv.core.I18n
import vn.justindo.tv.core.JustinCore
import vn.justindo.tv.core.PlayerCompanionCallbacks
import vn.justindo.tv.core.RemoteCompanionBridge
import vn.justindo.tv.core.SubtitleStylePrefs
import vn.justindo.tv.core.optNullableString
import vn.justindo.tv.core.optSafeString

import android.content.res.Configuration
import coil.load
import android.graphics.Color
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.annotation.OptIn
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Tracks
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.text.TextOutput
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.CaptionStyleCompat
import androidx.media3.ui.PlayerView
import androidx.media3.ui.SubtitleView
import okhttp3.OkHttpClient
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * The native player: plays the stream Stremio picked (MKV, HEVC, HDR and surround sound included,
 * as far as the TV's hardware can), with the addons' subtitles. Reports its position back so the
 * watch progress is kept.
 */
@OptIn(UnstableApi::class)
class PlayerActivity : AppCompatActivity() {

    private lateinit var playerView: PlayerView
    private lateinit var controls: Controls
    private lateinit var streamPayload: JSONObject
    private var lastCloudSyncMs = 0L
    // the subtitles' size (Stremio's setting), put back after the phone app's small window's bigger one
    private var subtitleSize = SubtitleView.DEFAULT_TEXT_SIZE_FRACTION
    private lateinit var zoom: PictureZoom
    private var party = false
    private val partyTick = object : Runnable {
        override fun run() {
            val exo = player ?: return
            val duration = exo.duration.takeIf { it != C.TIME_UNSET } ?: 0L
            PlaybackBus.listener?.onPartyTick(exo.currentPosition, duration, !exo.playWhenReady, exo.playbackState == Player.STATE_BUFFERING, exo.playbackParameters.speed)
            handler.postDelayed(this, 500)
        }
    }
    private val hideToast = Runnable { seekFlash.visibility = View.GONE }

    /** The page's watch party: plays, pauses and seeks with everyone, and says what's happening */
    fun control(json: String) {
        val exo = player ?: return
        val c = JSONObject(json)
        when (c.optString("cmd")) {
            "play" -> exo.play()
            "pause" -> exo.pause()
            "seek" -> exo.seekTo(c.optLong("ms"))
            "rate" -> exo.setPlaybackSpeed(c.optDouble("rate", 1.0).toFloat())
            "close" -> finishWith()
            "party" -> {
                val on = c.optBoolean("on")
                if (on != party) {
                    party = on
                    handler.removeCallbacks(partyTick)
                    if (on) handler.post(partyTick)
                }
                controls.party(on, c.optString("code"), c.optJSONArray("people")?.let { list -> (0 until list.length()).map { list.optString(it) } } ?: emptyList())
            }
            "toast" -> {
                torrentBannerVisible = false
                seekFlash.text = c.optString("text")
                seekFlash.visibility = View.VISIBLE
                handler.removeCallbacks(hideToast)
                handler.postDelayed(hideToast, 3500)
            }
            "skips" -> {
                segments = parseSegments(c.optJSONArray("skips"))
            }
        }
    }
    private val sound = SoundMode()
    private var hdmiPassthrough = false
    private lateinit var frameRateMatcher: DisplayFrameRate
    private lateinit var loadingSplash: PlayerLoadingSplash
    private var liveTranslator: LiveSubtitleTranslator? = null
    private var voiceDubber: LiveVoiceDubber? = null
    private var companionCallbacks: PlayerCompanionCallbacks? = null
    private var activeTextSourceLang: String? = null
    private val offlineTranslator by lazy { OfflineSubtitleTranslator() }
    private val parsedSubTimelines = java.util.concurrent.ConcurrentHashMap<String, List<TimedDubCue>>()
    @Volatile private var subtitleDelayMs = 0L
    @Volatile private var subSyncRunning = false
    @Volatile private var firstFrameRendered = false
    @Volatile private var currentSubStyle: SubtitleStylePrefs = SubtitleStylePrefs.DEFAULT
    private var subLayoutListener: View.OnLayoutChangeListener? = null
    private var subViewportRefresh: (() -> Unit)? = null
    private val refreshSubtitles = Runnable { player?.let { it.seekTo(it.currentPosition) } }
    // Up next: what's after this episode, how long the card counts down (0: never), the card's state
    private var nextTitle = ""
    private var nextArt = ""
    private var watchMetaType = "movie"
    private var watchMetaId = ""
    private var watchVideoId = ""
    private var watchTitle = ""
    private var watchSubtitle = ""
    private var watchArt = ""
    private var upNextSeconds = 0
    private var upNextLeft = 0
    private var upNextDismissed = false
    private lateinit var upNextCard: View
    private val upNextCount = object : Runnable {
        override fun run() {
            val exo = player ?: return
            if (upNextCard.visibility != View.VISIBLE) return
            if (exo.isPlaying) upNextLeft--
            findViewById<TextView>(R.id.up_next_count).text = upNextLeft.coerceAtLeast(0).toString()
            if (upNextLeft <= 0) finishWith(next = true) else handler.postDelayed(this, 1000)
        }
    }

    private inner class Renderers : DefaultRenderersFactory(this) {
        override fun buildTextRenderers(context: android.content.Context, output: TextOutput, outputLooper: Looper, extensionRendererMode: Int, out: ArrayList<Renderer>) {
            val own = ArrayList<Renderer>()
            val translator = LiveSubtitleTranslator(
                downstream = output,
                scope = lifecycleScope,
                targetLangProvider = { effectiveLiveTranslateLang().code },
                sourceLangProvider = { activeTextSourceLang },
                offlineEnabledProvider = { getSharedPreferences("justin_prefs", MODE_PRIVATE).getBoolean("offline_ai_sub", false) },
                offlineTranslator = offlineTranslator,
                styleProvider = { currentSubStyle },
                onFinalCues = { cues -> voiceDubber?.onCues(cues) },
                positionProvider = { player?.currentPosition ?: -1L },
                aiConfigProvider = { readAiSubConfig() }
            ).also {
                val bilingualSaved = !defaultSubtitlesOff &&
                    getSharedPreferences("justin_prefs", MODE_PRIVATE).getBoolean("bilingual_sub", false)
                it.setBilingual(bilingualSaved)
            }
            liveTranslator = translator
            super.buildTextRenderers(context, translator, outputLooper, extensionRendererMode, own)
            own.mapTo(out) { DelayedText(it) { subtitleDelayMs * 1000 } }
        }

        override fun buildAudioSink(context: android.content.Context, enableFloatOutput: Boolean, enableAudioTrackPlaybackParams: Boolean): AudioSink {
            return DefaultAudioSink.Builder(context)
                .setEnableFloatOutput(false)
                .setEnableAudioTrackPlaybackParams(enableAudioTrackPlaybackParams)
                .setAudioProcessors(arrayOf(sound))
                .build()
        }
    }

    private lateinit var clock: TextView
    private var showClock = true
    private lateinit var seekFlash: TextView
    private var player: ExoPlayer? = null
    private val handler = Handler(Looper.getMainLooper())
    private var closed = false
    private var lastError: String? = null
    // when the connection last dropped and was picked up again (see onPlayerError)
    private val retries = ArrayDeque<Long>()
    private var lastText: List<Triple<String?, String?, String?>> = emptyList()
    private var torrentBannerVisible = false
    private var pendingSeekTargetMs: Long? = null
    private var pendingSeekDeltaMs: Long = 0L
    private var bufferingSinceMs: Long = 0L
    private val commitPendingSeek = Runnable {
        val target = pendingSeekTargetMs ?: return@Runnable
        pendingSeekTargetMs = null
        pendingSeekDeltaMs = 0L
        if (!closed) player?.seekTo(target)
    }
    private data class SubSourceMeta(
        val id: String,
        val url: String,
        val lang: String,
        val label: String,
        val source: String,
        val isHashMatch: Boolean,
        val releaseHint: String?
    )
    private val externalSubIds = HashSet<String>()
    private val externalSubMeta = HashMap<String, Pair<Int, Boolean>>()
    private val externalSubById = LinkedHashMap<String, SubSourceMeta>()
    private var bestExternalSubId: String? = null
    private var fullSubTranslationStarted = false
    private var appliedAutoSubTier = 0
    private var userPickedTextTrack = false
    private var defaultSubtitlesOff = false
    private var hashLookupStarted = false
    private var streamMediaUrl = ""
    private var hlsAdBlockEnabled = true
    private var activeSourceLabel = ""
    private var torrentStatusText: String? = null
    @Volatile private var torrentStatusFetching = false
    private val loadedSubConfigs = mutableListOf<MediaItem.SubtitleConfiguration>()
    private val subtitleSourcesMeta = mutableListOf<Triple<String, String, String>>() // url, lang, label

    private val reportProgress = object : Runnable {
        override fun run() {
            report()
            handler.postDelayed(this, PROGRESS_INTERVAL_MS)
        }
    }
    private val hideFlash = Runnable { seekFlash.visibility = View.GONE }

    // Skip intro / recap / credits: the episode's times (seconds; end -1 = to the end), whether dx.bi
    // skips by itself ("intro": intros and recaps, "all": credits too), and which were skipped already
    private class Segment(val type: String, val start: Double, val end: Double)
    private var segments: List<Segment> = emptyList()
    private var autoSkip = "off"
    private val autoSkipped = mutableSetOf<Segment>()
    private var showing: Segment? = null
    private lateinit var skipButton: TextView
    // A torrent played on the TV itself: how it's going, while the picture waits for it
    private var torrent = false
    private val torrentStatus = object : Runnable {
        override fun run() {
            val exo = player
            val waiting = exo == null || exo.playbackState == Player.STATE_BUFFERING || exo.playbackState == Player.STATE_IDLE
            if (torrent && waiting && !torrentStatusFetching) {
                torrentStatusFetching = true
                lifecycleScope.launch(kotlinx.coroutines.Dispatchers.IO) {
                    val status = runCatching { TorrentEngine.status() }.getOrNull()
                    kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                        torrentStatusText = status
                        torrentStatusFetching = false
                    }
                }
            }
            val text = if (torrent && waiting) torrentStatusText else null
            if (::loadingSplash.isInitialized && loadingSplash.isVisible) {
                loadingSplash.updateStatus(text)
                if (torrentBannerVisible) {
                    torrentBannerVisible = false
                    seekFlash.visibility = View.GONE
                }
            } else if (pendingSeekTargetMs != null) {
                // Keep cumulative seek readout visible while user is scrubbing
            } else if (text != null && bufferingSinceMs > 0L && (SystemClock.elapsedRealtime() - bufferingSinceMs) >= 900L) {
                torrentBannerVisible = true
                seekFlash.text = text
                seekFlash.visibility = View.VISIBLE
            } else if (torrentBannerVisible) {
                torrentBannerVisible = false
                seekFlash.visibility = View.GONE
            }
            handler.postDelayed(this, 700)
        }
    }
    private val updateClock = object : Runnable {
        override fun run() {
            val exo = player
            if (exo != null) {
                val format = android.text.format.DateFormat.getTimeFormat(this@PlayerActivity)
                val left = if (exo.duration > 0) ((exo.duration - exo.currentPosition) / exo.playbackParameters.speed).toLong() else 0L
                val now = System.currentTimeMillis()
                clock.text = format.format(now) + if (left > 0) I18n.playerEndsAt(format.format(now + left)) else ""
            }
            handler.postDelayed(this, 1000)
        }
    }
    private val checkSkip = object : Runnable {
        override fun run() {
            updateSkip()
            updateUpNext()
            handler.postDelayed(this, 500)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Phones play full screen sideways, like Netflix (either way round), unless the viewer chose
        // dx.bi settings → Player → Turn with my phone; TVs stay landscape
        
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
        setContentView(R.layout.activity_player)
        playerView = findViewById(R.id.player_view)
        clock = findViewById(R.id.clock)
        seekFlash = findViewById(R.id.seek_flash)
        skipButton = findViewById(R.id.skip_button)
        skipButton.setOnClickListener { doSkip() }

        val stream = JSONObject(intent.getStringExtra(EXTRA_STREAM) ?: PlaybackBus.activePlayback ?: "{}")
        streamPayload = stream
        // dx.bi for phones: its controls, gestures, small window and downloads (none in dx.bi TV)
        
        segments = parseSegments(stream.optJSONArray("skips"))
        autoSkip = stream.optString("autoSkip", "off")
        hdmiPassthrough = stream.optBoolean("hdmiPassthrough", false)
        frameRateMatcher = DisplayFrameRate(this, stream.optBoolean("autoFrameRate", false))
        showClock = stream.optBoolean("clock", true)
        torrent = stream.optBoolean("torrent", false)
        watchMetaType = stream.optSafeString("metaType", "movie")
        watchMetaId = stream.optSafeString("metaId")
        watchVideoId = stream.optSafeString("videoId")
        watchTitle = stream.optSafeString("title")
        watchSubtitle = stream.optSafeString("subtitle")
        watchArt = stream.optNullableString("background") ?: stream.optSafeString("poster")
        findViewById<TextView>(R.id.title).text = watchTitle
        findViewById<TextView>(R.id.subtitle).apply {
            text = watchSubtitle
            visibility = if (text.isNullOrEmpty()) View.GONE else View.VISIBLE
        }

        currentSubStyle = runCatching { SubtitleStylePrefs.load(this) }.getOrElse {
            stream.optJSONObject("subtitleStyle")?.let { SubtitleStylePrefs.fromPlayerJson(it) } ?: SubtitleStylePrefs.DEFAULT
        }
        applySubtitleStyleLive(currentSubStyle, persist = false)
        if (getSharedPreferences("justin_prefs", MODE_PRIVATE).getBoolean("bilingual_sub", false)) {
            playerView.subtitleView?.setApplyEmbeddedFontSizes(true)
        }

        val url = stream.optSafeString("url")
        if (url.isEmpty()) {
            finishWith(error = "no stream address")
            return
        }
        streamMediaUrl = url
        defaultSubtitlesOff = stream.optBoolean("defaultSubtitlesOff", false)

        // Addons can ask for headers on their links (Stremio's proxyHeaders)
        val headers = mutableMapOf<String, String>()
        stream.optJSONObject("headers")?.let { h -> h.keys().forEach { k -> headers[k] = h.optString(k) } }
        val hlsAdBlock = stream.optBoolean("hlsAdBlock", true)
        hlsAdBlockEnabled = hlsAdBlock
        activeSourceLabel = stream.optSafeString("sourceLabel")
        val http = sharedHttpClient.newBuilder()
            // a torrent's first bytes wait for its details and first pieces to come from peers
            .readTimeout(if (torrent) 150L else 30L, TimeUnit.SECONDS)
            .addInterceptor { chain ->
                val req = chain.request()
                val host = req.url.host
                val isLocal = host == "127.0.0.1" || host == "localhost"
                val adjusted = when {
                    torrent && !isLocal -> chain
                        .withConnectTimeout(6, TimeUnit.SECONDS)
                        .withReadTimeout(8, TimeUnit.SECONDS)
                    torrent && isLocal -> chain
                        .withConnectTimeout(5, TimeUnit.SECONDS)
                        .withReadTimeout(150, TimeUnit.SECONDS)
                    else -> chain
                }
                adjusted.proceed(req)
            }
            .addInterceptor(HlsAdFilter.interceptor { hlsAdBlockEnabled })
            .addInterceptor(
                SubtitleSanitizer.interceptor { url, payload ->
                    val cues = DubSubtitleTimeline.parseSrtOrVtt(payload)
                    if (cues.isNotEmpty()) {
                        parsedSubTimelines[url] = cues
                        handler.post { syncActiveDubTimeline() }
                    }
                }
            )
            .build()
        // (an addon's own User-Agent replaces ours: Media3 would send both)
        val ownAgent = headers.keys.any { it.equals("User-Agent", ignoreCase = true) }
        val online = OkHttpDataSource.Factory(http)
            .setUserAgent(if (ownAgent) null else "dxbi-tv/3.5.2")
            .setDefaultRequestProperties(headers)
        val dataSource = online

        // Let Media3 pick sync queueing on API <= 30 (avoids Realtek/OEM OMX async flush deadlocks)
        // and async queueing automatically on API 31+.
        val renderers = Renderers()
            .setEnableDecoderFallback(true)
            .setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON)

        val targetBufferBytes = if (vn.justindo.tv.core.GpuProfile.lowGpu) 28 * 1024 * 1024 else 48 * 1024 * 1024
        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(12_000, 30_000, 800, 1_500)
            .setTargetBufferBytes(targetBufferBytes)
            .setPrioritizeTimeOverSizeThresholds(false)
            .build()

        val exo = ExoPlayer.Builder(this, renderers)
            .setLoadControl(loadControl)
            .setMediaSourceFactory(DefaultMediaSourceFactory(dataSource))
            .setAudioAttributes(AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MOVIE).build(), true)
            .setHandleAudioBecomingNoisy(true)
            .setSeekBackIncrementMs(SEEK_STEP_MS)
            .setSeekForwardIncrementMs(SEEK_STEP_MS)
            .build()
        player = exo
        playerView.player = exo
        loadingSplash = PlayerLoadingSplash(
            root = findViewById(R.id.loading_splash),
            backdrop = findViewById(R.id.loading_backdrop),
            logoView = findViewById(R.id.loading_logo),
            titleView = findViewById(R.id.loading_title),
            statusView = findViewById(R.id.loading_status)
        )
        playerView.setShowBuffering(PlayerView.SHOW_BUFFERING_NEVER)
        loadingSplash.show(
            backdropUrl = stream.optNullableString("background"),
            posterUrl = stream.optNullableString("poster"),
            logoUrl = stream.optNullableString("logo"),
            imdbId = stream.optNullableString("imdbId"),
            title = watchTitle,
            initialStatus = if (torrent) I18n.torrentConnecting else null
        )
        val accent = try { Color.parseColor(stream.optString("accent")) } catch (_: Exception) { Color.parseColor("#E50914") }
        zoom = PictureZoom(playerView)
        subtitlesOnScreen()
        val next = stream.optJSONObject("next")
        nextTitle = next?.optString("title").orEmpty()
        nextArt = next?.optString("thumbnail").orEmpty()
        upNextSeconds = if (next == null) 0 else stream.optString("upNext", "10").toIntOrNull() ?: 0
        upNextCard = findViewById(R.id.up_next)
        val episodes = PlaybackBus.parseEpisodes(stream.optJSONArray("episodes"))
        val sourceLabel = stream.optString("sourceLabel", "")
        voiceDubber = LiveVoiceDubber(
            context = this,
            scope = lifecycleScope,
            exoProvider = { player },
            onStatusMessage = { msg -> showFlashBanner(msg, 3500L) },
            lookaheadTranslator = { raw -> liveTranslator?.translateLineForLookahead(raw) },
            lookaheadBatchTranslator = { cues -> liveTranslator?.prefetchBatchForCues(cues) }
        )
        controls = PlayerControls(
            this, playerView, exo, sound, zoom, ::shiftSubtitles, accent, clock.takeIf { showClock },
            next != null, episodes, watchVideoId, sourceLabel, ::seek,
            { PlaybackBus.listener?.onPartyLeave() },
            { id -> finishWith(pickVideoId = id) },
            onManualSubtitlePicked = { pickedFmt ->
                userPickedTextTrack = true
                subtitleDelayMs = 0L
                liveTranslator?.clearExternalBilingualCues()
                val bilingualPref = getSharedPreferences("justin_prefs", MODE_PRIVATE).getBoolean("bilingual_sub", false)
                val keepBilingual = pickedFmt != null &&
                    bilingualPref &&
                    LiveSubtitleTranslator.isTranslatableFormat(pickedFmt) &&
                    !matchesSubtitleLanguage(pickedFmt.language, pickedFmt.label, targetSubAppLang().subIso)
                liveTranslator?.setBilingual(keepBilingual)
                liveTranslator?.setEnabled(keepBilingual)
                applySubtitleStyleLive(currentSubStyle, persist = false)
            },
            aiTranslateSubLabel = { aiTranslatePromptLabel() },
            aiTranslateSubActive = { liveTranslator?.enabled == true },
            onAiTranslateSub = { toggleLiveAiSubtitles() },
            bilingualSubActive = { liveTranslator?.enabled == true && liveTranslator?.bilingual == true },
            onToggleBilingualSub = { toggleBilingualSubtitles() },
            aiDubVoice = { voiceDubber?.voice ?: LiveVoiceDubber.DEFAULT_VOICE },
            aiDubActive = { voiceDubber?.enabled == true },
            onToggleAiDub = {
                val cur = voiceDubber?.enabled == true
                toggleOrEnableVoiceDubbing(forceEnable = !cur)
            },
            onPickAiDubVoice = { chosen ->
                toggleOrEnableVoiceDubbing(forceEnable = true, voice = chosen)
            },
            aiDubStyle = { voiceDubber?.style ?: DubVoiceCatalog.DEFAULT_STYLE_ID },
            onPickAiDubStyle = { chosenStyle ->
                voiceDubber?.setStyle(chosenStyle)
                showFlashBanner("🎭 ${I18n.dubStyleLabel(chosenStyle)}", 2500L)
            },
            subStyleProvider = { currentSubStyle },
            onUpdateSubStyle = { updated ->
                applySubtitleStyleLive(updated, persist = true)
            },
            onSubStylePreviewMode = { open ->
                liveTranslator?.setPreviewMode(open, I18n.subGhostPreviewVi, I18n.subGhostPreviewOrig)
            },
            onOpenSources = { cb -> loadSourcesForPanel(forceRefresh = false, cb = cb) },
            onRefreshSources = { cb -> loadSourcesForPanel(forceRefresh = true, cb = cb) },
            onSwitchSource = { picked -> switchStreamInPlace(picked) },
            currentSourceLabel = { activeSourceLabel },
            onAutoSyncSub = { autoSyncActiveSubtitle() },
        ) { go -> finishWith(next = go) }
        PlaybackBus.player = this
        fitControls()
        findViewById<View>(R.id.up_next_play).setOnClickListener { finishWith(next = true) }
        findViewById<View>(R.id.up_next_cancel).setOnClickListener {
            upNextDismissed = true
            hideUpNext()
        }

        // Subtitles start in Stremio's subtitle language (Settings → Player) when dx.bi's "Subtitles when
        // a video starts" is on: the page sends that language, and marks the subtitle file to start
        // with. Off (dx.bi's default, like Netflix): pick one from the subtitles button.
        // Files with several audio tracks (dual-audio releases) start in Stremio's audio language
        // (Settings → Player), when they have it
        val audioLanguage = stream.optNullableString("audioLanguage")
        val subtitleLanguage = stream.optNullableString("subtitleLanguage")
        exo.trackSelectionParameters = exo.trackSelectionParameters.buildUpon()
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, defaultSubtitlesOff)
            .setPreferredTextLanguage(if (defaultSubtitlesOff) null else subtitleLanguage)
            .setSelectUndeterminedTextLanguage(false)
            .apply { if (audioLanguage != null) setPreferredAudioLanguage(audioLanguage) }
            .build()

        loadedSubConfigs.clear()
        subtitleSourcesMeta.clear()
        externalSubMeta.clear()
        externalSubById.clear()
        stream.optJSONArray("subtitles")?.let { list ->
            for (i in 0 until list.length()) {
                val s = list.optJSONObject(i) ?: continue
                val subUrl = s.optString("url").takeIf { it.isNotEmpty() } ?: continue
                val subLang = s.optString("lang").ifEmpty { "vie" }
                val subLabel = s.optString("label").ifEmpty { subLang }
                val subSource = s.optString("source", "addon")
                val subId = "$subSource:$i"
                val subScore = s.optInt("score", 0)
                val subHashMatch = s.optBoolean("hashMatch", false) || s.optBoolean("isHashMatch", false)
                val subRelHint = s.optNullableString("releaseHint")
                externalSubIds.add(subId)
                externalSubMeta[subId] = subScore to subHashMatch
                externalSubById[subId] = SubSourceMeta(subId, subUrl, subLang, subLabel, subSource, subHashMatch, subRelHint)
                subtitleSourcesMeta += Triple(subUrl, subLang, subLabel)
                if (!defaultSubtitlesOff && s.optBoolean("start") && bestExternalSubId == null) {
                    bestExternalSubId = subId
                }
                loadedSubConfigs += MediaItem.SubtitleConfiguration.Builder(Uri.parse(subUrl))
                    .setId(subId)
                    .setRoleFlags(ROLE_FLAG_EXTERNAL_SUB)
                    .setMimeType(subtitleMime(subUrl))
                    .setLanguage(subLang)
                    .setLabel(subLabel)
                    .setSelectionFlags(0)
                    .build()
            }
        }

        val item = MediaItem.Builder()
            .setUri(Uri.parse(url))
            .apply { inferMediaMimeType(url)?.let { setMimeType(it) } }
            .setSubtitleConfigurations(loadedSubConfigs)
            .build()
        val startAt = stream.optLong("startMs", stream.optLong("resumeMs", 0L)).coerceAtLeast(0L)
        exo.setMediaItem(item, startAt)
        exo.addListener(object : Player.Listener {
            override fun onVideoSizeChanged(videoSize: VideoSize) {
                val fps = exo.videoFormat?.frameRate ?: 0f
                val surf = (playerView.videoSurfaceView as? android.view.SurfaceView)?.holder?.surface
                if (::frameRateMatcher.isInitialized) {
                    frameRateMatcher.applyForVideo(fps, surf)
                }
            }

            override fun onIsPlayingChanged(isPlaying: Boolean) {
                liveTranslator?.onPlaybackStateChanged(isPlaying)
                voiceDubber?.onPlaybackStateChanged(isPlaying)
            }

            override fun onPositionDiscontinuity(
                oldPosition: Player.PositionInfo,
                newPosition: Player.PositionInfo,
                reason: Int
            ) {
                if (reason == Player.DISCONTINUITY_REASON_SEEK || reason == Player.DISCONTINUITY_REASON_SEEK_ADJUSTMENT) {
                    liveTranslator?.onSeek()
                    voiceDubber?.onSeek()
                }
            }

            override fun onRenderedFirstFrame() {
                firstFrameRendered = true
                if (::loadingSplash.isInitialized) {
                    loadingSplash.dismiss {
                        playerView.setShowBuffering(PlayerView.SHOW_BUFFERING_WHEN_PLAYING)
                    }
                }
            }

            override fun onPlaybackStateChanged(state: Int) {
                bufferingSinceMs = if (state == Player.STATE_BUFFERING) SystemClock.elapsedRealtime() else 0L
                if (state == Player.STATE_READY && exo.videoFormat == null && ::loadingSplash.isInitialized) {
                    firstFrameRendered = true
                    loadingSplash.dismiss {
                        playerView.setShowBuffering(PlayerView.SHOW_BUFFERING_WHEN_PLAYING)
                    }
                }
                if (state == Player.STATE_ENDED) finishWith(ended = true, next = upNextSeconds > 0 && !upNextDismissed)
                if (state == Player.STATE_READY && torrent && !hashLookupStarted && !defaultSubtitlesOff && !userPickedTextTrack && appliedAutoSubTier < 45) {
                    hashLookupStarted = true
                    startLiveTorrentHashLookup(subtitleLanguage)
                }
            }

            // A subtitle switched on mid-line only shows from its next line: a seek to where we are
            // brings the current one up straight away
            override fun onTracksChanged(tracks: Tracks) {
                val bilingualPref = getSharedPreferences("justin_prefs", MODE_PRIVATE).getBoolean("bilingual_sub", false)
                if (!userPickedTextTrack && !defaultSubtitlesOff && subtitleLanguage != null) {
                    var bestTier = 0
                    var bestGroup: Tracks.Group? = null
                    var bestIdx = -1
                    var bestNeedsLiveAi = false

                    for (g in tracks.groups) {
                        if (g.type != C.TRACK_TYPE_TEXT) continue
                        for (idx in 0 until g.length) {
                            if (!g.isTrackSupported(idx)) continue
                            val fmt = g.getTrackFormat(idx)
                            val isExt = isExternalFormat(fmt) || (fmt.id != null && fmt.id in externalSubIds)
                            val isForced = (fmt.selectionFlags and C.SELECTION_FLAG_FORCED) != 0 ||
                                fmt.label?.contains("forced", ignoreCase = true) == true ||
                                fmt.label?.contains("signs", ignoreCase = true) == true
                            val isTextMime = LiveSubtitleTranslator.isTranslatableFormat(fmt)
                            val isEnglish = matchesSubtitleLanguage(fmt.language, fmt.label, "eng")
                            val isTarget = matchesSubtitleLanguage(fmt.language, fmt.label, subtitleLanguage)
                            val (extScore, extHashMatch) = fmt.id?.let { externalSubMeta[it] } ?: (0 to false)

                            val (rankedTier, needsAi) = if (bilingualPref && !isTarget && isTextMime) {
                                when {
                                    !isExt && !isForced && isEnglish -> 60 to true
                                    !isExt && !isForced -> 56 to true
                                    isExt && isEnglish && (extHashMatch || extScore >= 1200) -> 54 to true
                                    isExt && isEnglish -> 52 to true
                                    else -> 48 to true
                                }
                            } else {
                                rankSubtitleTrack(
                                    isExternal = isExt,
                                    isStreamSource = fmt.id?.startsWith("stream:") == true,
                                    isTargetLang = isTarget,
                                    isForced = isForced,
                                    isTranslatableText = isTextMime,
                                    isEnglish = isEnglish,
                                    extScore = extScore,
                                    extHashMatch = extHashMatch
                                )
                            }
                            if (rankedTier > bestTier) {
                                bestTier = rankedTier
                                bestGroup = g
                                bestIdx = idx
                                bestNeedsLiveAi = needsAi
                            }
                        }
                    }

                    if (bestGroup != null && bestTier > appliedAutoSubTier) {
                        appliedAutoSubTier = bestTier
                        liveTranslator?.setEnabled(bestNeedsLiveAi)
                        if (bestNeedsLiveAi) {
                            val target = targetSubAppLang()
                            showFlashBanner(
                                if (bilingualPref) I18n.bilingualSubOnToast else I18n.liveAiSubActiveToast(target.nativeName),
                                4000L
                            )
                            val selFmt = bestGroup.getTrackFormat(bestIdx)
                            val extId = selFmt.id
                            val (extScore, extHash) = extId?.let { externalSubMeta[it] } ?: (0 to false)
                            if (!bilingualPref && (extHash || extScore >= 1200) && !fullSubTranslationStarted && extId != null) {
                                val subIdx = extId.substringAfterLast(':', "").toIntOrNull()
                                val subUrl = subIdx?.let { subtitleSourcesMeta.getOrNull(it)?.first }
                                if (!subUrl.isNullOrBlank()) {
                                    fullSubTranslationStarted = true
                                    startFullSubtitleBackgroundTranslate(subUrl, target.code, extId)
                                }
                            }
                        }
                        if (!bestGroup.isTrackSelected(bestIdx)) {
                            exo.trackSelectionParameters = exo.trackSelectionParameters.buildUpon()
                                .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
                                .setOverrideForType(TrackSelectionOverride(bestGroup.mediaTrackGroup, bestIdx))
                                .build()
                            return
                        }
                    }
                }
                val selectedTextFormats = tracks.groups
                    .filter { it.type == C.TRACK_TYPE_TEXT }
                    .flatMap { g -> (0 until g.length).filter { g.isTrackSelected(it) }.map { i -> g.getTrackFormat(i) } }
                activeTextSourceLang = selectedTextFormats.firstOrNull()?.let { f ->
                    f.language?.takeUnless { it.isBlank() || it.equals("und", ignoreCase = true) } ?: f.label
                }
                val text = selectedTextFormats.map { Triple(it.id, it.language, it.label) }
                if (shouldSeekForSubtitleChange(text, lastText, userPickedTextTrack) && (!exo.isCurrentMediaItemLive || exo.isCurrentMediaItemSeekable)) {
                    exo.seekTo(exo.currentPosition)
                }
                lastText = text
                syncActiveDubTimeline()
            }

            override fun onPlayerError(error: PlaybackException) {
                // A file host that drops the connection part way (pixeldrain did, 50 s before the end):
                // carry on from the same place, a few times
                if (!torrent && dropped(error)) {
                    val now = SystemClock.elapsedRealtime()
                    while (retries.isNotEmpty() && now - retries.first() > 120_000) retries.removeFirst()
                    val at = exo.currentPosition
                    if (retries.size < 3) {
                        retries.addLast(now)
                        handler.postDelayed({
                            if (!closed) player?.let { p -> p.seekTo(at); p.prepare(); p.playWhenReady = true }
                        }, 1000L * retries.size)
                        return
                    }
                    // still failing in the end credits: that's the end of the episode, not an error
                    val length = exo.duration
                    if (length > 600_000 && at >= length - 90_000) {
                        finishWith(ended = true, next = upNextSeconds > 0 && !upNextDismissed, positionMs = length, durationMs = length)
                        return
                    }
                }
                lastError = (if (torrent) TorrentEngine.failed() else null) ?: describe(error)
                // A phone: a format this player can't handle may play in another app. Handed on, it
                // closes without an error (the page would otherwise move on to another stream)
                
                finishWith(error = lastError)
            }

            
            
        })
        exo.prepare()
        exo.playWhenReady = true
        handler.postDelayed(reportProgress, PROGRESS_INTERVAL_MS)
        if (showClock) handler.post(updateClock)
        handler.postDelayed(checkSkip, 500)
        if (torrent) handler.post(torrentStatus)
        if (stream.optBoolean("deferSubLoad", false)) {
            loadDeferredMetadataForPlayer(stream, subtitleLanguage)
        }

        val cb = object : PlayerCompanionCallbacks {
            override fun getStatus(): org.json.JSONObject {
                val p = player
                val subLabel = p?.currentTracks?.groups
                    ?.filter { it.type == C.TRACK_TYPE_TEXT }
                    ?.flatMap { g -> (0 until g.length).filter { g.isTrackSelected(it) }.map { i -> g.getTrackFormat(i) } }
                    ?.firstOrNull()
                    ?.let { it.language ?: it.label }
                return org.json.JSONObject()
                    .put("active", !closed && p != null)
                    .put("title", watchTitle)
                    .put("positionMs", p?.currentPosition ?: 0L)
                    .put("durationMs", p?.duration?.coerceAtLeast(0L) ?: 0L)
                    .put("isPlaying", p?.isPlaying == true)
                    .put("activeSub", subLabel)
                    .put("aiSubActive", liveTranslator?.enabled == true)
                    .put("bilingualSub", liveTranslator?.bilingual == true)
                    .put("subOffset", currentSubStyle.offsetPercent)
                    .put("subAnchor", currentSubStyle.positionAnchor)
                    .put("subSize", currentSubStyle.sizePercent)
                    .put("dubEnabled", voiceDubber?.enabled == true)
                    .put("dubVoice", voiceDubber?.voice ?: LiveVoiceDubber.DEFAULT_VOICE)
            }
            override fun togglePlayPause() {
                val p = player ?: return
                p.playWhenReady = !p.playWhenReady
            }
            override fun seekDeltaMs(deltaMs: Long) {
                val p = player ?: return
                val dur = p.duration.takeIf { it > 0 } ?: Long.MAX_VALUE
                p.seekTo((p.currentPosition + deltaMs).coerceIn(0L, dur))
                liveTranslator?.onSeek()
                voiceDubber?.onSeek()
            }
            override fun cycleSubtitle() {
                val p = player ?: return
                val tracks = mutableListOf<Pair<Tracks.Group, Int>>()
                var curFlatIdx = -1
                for (g in p.currentTracks.groups) {
                    if (g.type != C.TRACK_TYPE_TEXT) continue
                    for (idx in 0 until g.length) {
                        if (!g.isTrackSupported(idx)) continue
                        if (g.isTrackSelected(idx) && curFlatIdx < 0) {
                            curFlatIdx = tracks.size
                        }
                        tracks += g to idx
                    }
                }
                if (tracks.isEmpty()) return
                userPickedTextTrack = true
                liveTranslator?.setBilingual(false)
                liveTranslator?.setEnabled(false)
                val nextIdx = curFlatIdx + 1
                val builder = p.trackSelectionParameters.buildUpon()
                    .clearOverridesOfType(C.TRACK_TYPE_TEXT)
                if (nextIdx >= tracks.size) {
                    builder.setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
                } else {
                    val (grp, trkIdx) = tracks[nextIdx]
                    builder.setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
                    builder.setOverrideForType(TrackSelectionOverride(grp.mediaTrackGroup, trkIdx))
                }
                p.trackSelectionParameters = builder.build()
            }
            override fun toggleAiSub() {
                toggleLiveAiSubtitles()
            }
            override fun toggleDub() {
                val cur = voiceDubber?.enabled == true
                toggleOrEnableVoiceDubbing(forceEnable = !cur)
            }
            override fun setDubVoice(voice: String) {
                toggleOrEnableVoiceDubbing(forceEnable = true, voice = voice)
            }
            override fun toggleBilingualSub() {
                toggleBilingualSubtitles()
            }
            override fun adjustSubtitleOffset(deltaPct: Int) {
                if (deltaPct == 0) return
                val dir = if (deltaPct > 0) 1 else -1
                val step = kotlin.math.abs(deltaPct).coerceIn(1, 15)
                applySubtitleStyleLive(SubtitleStyleController.stepOffset(currentSubStyle, dir, step), persist = true)
            }
        }
        companionCallbacks = cb
        RemoteCompanionBridge.attachPlayer(cb)

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            // Back leaves the player straight away, like Netflix (the position is kept)
            override fun handleOnBackPressed() {
                if (controls.closePanel()) return
                if (controls.visible) { controls.hide(); return }
                finishWith()
            }
        })
    }

    /**
     * With the controls hidden, the remote works like Netflix's: left/right skip 10 seconds, OK
     * pauses or plays. With the controls showing, the arrows move between them as usual.
     */
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val exo = player ?: return super.dispatchKeyEvent(event)
        if (event.action == KeyEvent.ACTION_DOWN) {
            when (event.keyCode) {
                KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_SPACE -> {
                    exo.playWhenReady = !exo.playWhenReady
                    if (upNextCard.visibility != View.VISIBLE) controls.show()
                    return true
                }
                KeyEvent.KEYCODE_MEDIA_PLAY -> { exo.play(); return true }
                KeyEvent.KEYCODE_MEDIA_PAUSE -> {
                    exo.pause()
                    if (upNextCard.visibility != View.VISIBLE) controls.show()
                    return true
                }
                KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> { seek(+1); return true }
                KeyEvent.KEYCODE_MEDIA_REWIND -> { seek(-1); return true }
            }
            // OK presses Skip while it's up (and the controls aren't)
            if (showing != null && !controls.visible && (event.keyCode == KeyEvent.KEYCODE_DPAD_CENTER || event.keyCode == KeyEvent.KEYCODE_ENTER)) {
                doSkip()
                return true
            }
            if (controls.panelKey(event.keyCode)) return true
            if (controls.visible) controls.poke()
            // The up next card's buttons take the remote
            if (upNextCard.visibility == View.VISIBLE) return super.dispatchKeyEvent(event)
            if (!controls.visible) {
                when (event.keyCode) {
                    KeyEvent.KEYCODE_DPAD_LEFT -> { seek(-1); return true }
                    KeyEvent.KEYCODE_DPAD_RIGHT -> { seek(+1); return true }
                    KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> {
                        exo.playWhenReady = !exo.playWhenReady
                        controls.show()
                        return true
                    }
                    KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN -> { controls.show(); return true }
                }
            }
        }
        return super.dispatchKeyEvent(event)
    }

    private fun segmentEnd(s: Segment, durationMs: Long): Long =
        if (s.end < 0) durationMs else (s.end * 1000).toLong()

    private fun updateSkip() {
        val exo = player ?: return
        val duration = exo.duration.takeIf { it != C.TIME_UNSET } ?: return
        val now = exo.currentPosition
        // (not the last second of a part: pressing then would skip nothing)
        // (the up next card takes over from Skip credits)
        val seg = segments.firstOrNull { now >= (it.start * 1000).toLong() && now < segmentEnd(it, duration) - 1000 && !(it.type == "credits" && upNextSeconds > 0) }
        val auto = seg != null && (autoSkip == "all" || (autoSkip == "intro" && seg.type != "credits"))
        if (seg != null && auto && seg !in autoSkipped) {
            autoSkipped += seg
            doSkip(seg)
            return
        }
        if (seg == showing) return
        showing = seg
        if (seg == null) {
            skipButton.visibility = View.GONE
            return
        }
        skipButton.text = when (seg.type) {
            "intro" -> I18n.skipIntro
            "recap" -> I18n.skipRecap
            else -> I18n.skipCredits
        }
        skipButton.visibility = View.VISIBLE
        if (!controls.visible) skipButton.requestFocus()
    }

    private fun updateUpNext() {
        val exo = player ?: return
        if (upNextSeconds <= 0 || exo.duration == C.TIME_UNSET || exo.duration < 120_000) return
        val duration = exo.duration
        val credits = segments.firstOrNull { it.type == "credits" }?.let { (it.start * 1000).toLong() }?.takeIf { it > duration / 2 && it < duration }
        val at = credits ?: (duration - 30_000)
        if (exo.currentPosition < at - 2000) {
            upNextDismissed = false
            hideUpNext()
        } else if (exo.currentPosition >= at && !upNextDismissed && upNextCard.visibility != View.VISIBLE) {
            showUpNext()
        }
    }

    private fun showUpNext() {
        if (controls.visible) controls.hide()
        upNextLeft = upNextSeconds
        findViewById<TextView>(R.id.up_next_label)?.text = I18n.upNextHeading
        findViewById<TextView>(R.id.up_next_play).text = I18n.upNextPlayNow
        findViewById<TextView>(R.id.up_next_cancel).text = I18n.upNextKeepCredits
        findViewById<TextView>(R.id.up_next_title).text = nextTitle
        findViewById<TextView>(R.id.up_next_count).text = upNextLeft.toString()
        upNextCard.visibility = View.VISIBLE
        findViewById<View>(R.id.up_next_play).requestFocus()
        handler.postDelayed(upNextCount, 1000)
        if (nextArt.startsWith("https://")) {
            findViewById<ImageView>(R.id.up_next_art)?.load(nextArt) { crossfade(150) }
        }
    }

    private fun hideUpNext() {
        if (upNextCard.visibility != View.VISIBLE) return
        upNextCard.visibility = View.GONE
        handler.removeCallbacks(upNextCount)
        playerView.requestFocus()
    }

    /** Moves the subtitles by [byMs] and returns where they are now */
    private fun shiftSubtitles(byMs: Long): Long {
        if (byMs != 0L) {
            subtitleDelayMs += byMs
            // lines already passed only come back from a seek; once, after the last press
            handler.removeCallbacks(refreshSubtitles)
            handler.postDelayed(refreshSubtitles, 600)
        }
        return subtitleDelayMs
    }

    fun refit() = fitControls()

    private fun fitControls() {
        val config = resources.configuration
        controls.fit(config.screenWidthDp, config.orientation == Configuration.ORIENTATION_PORTRAIT)
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (::controls.isInitialized) fitControls()
    }

    private fun doSkip(seg: Segment? = showing) {
        val exo = player ?: return
        val s = seg ?: return
        val duration = exo.duration.takeIf { it != C.TIME_UNSET } ?: return
        exo.seekTo(segmentEnd(s, duration).coerceAtMost(duration))
        showing = null
        skipButton.visibility = View.GONE
        playerView.requestFocus()
    }

    private fun seek(direction: Int) {
        val exo = player ?: return
        val dur = exo.duration.takeIf { it != C.TIME_UNSET && it > 0L } ?: Long.MAX_VALUE
        val base = pendingSeekTargetMs ?: exo.currentPosition
        val step = if (direction > 0) SEEK_STEP_MS else -SEEK_STEP_MS
        val target = (base + step).coerceIn(0L, dur)
        pendingSeekTargetMs = target
        pendingSeekDeltaMs += step
        val sec = pendingSeekDeltaMs / 1000L
        val sign = if (sec >= 0) "+" else "−"
        torrentBannerVisible = false
        seekFlash.text = "$sign${kotlin.math.abs(sec)} s   ${clock(target)}"
        seekFlash.visibility = View.VISIBLE
        handler.removeCallbacks(hideFlash)
        handler.postDelayed(hideFlash, 1100)
        handler.removeCallbacks(commitPendingSeek)
        handler.postDelayed(commitPendingSeek, 280)
    }

    private fun report() {
        val exo = player ?: return
        val duration = exo.duration.takeIf { it != C.TIME_UNSET } ?: 0L
        PlaybackBus.listener?.onProgress(exo.currentPosition, duration, !exo.isPlaying)
        syncProgressToCloud(exo.currentPosition, duration, !exo.isPlaying, false)
    }

    private fun syncProgressToCloud(positionMs: Long, durationMs: Long, force: Boolean, ended: Boolean) {
        if (watchMetaId.isBlank() || durationMs <= 0L) return
        val now = SystemClock.elapsedRealtime()
        if (!force && now - lastCloudSyncMs < 25_000L) return
        lastCloudSyncMs = now
        val appScope = (application as? JustinApp)?.appScope ?: return
        val itemId = watchMetaId
        val mType = watchMetaType
        val mTitle = watchTitle
        val mArt = watchArt
        val vid = watchVideoId.ifBlank { watchMetaId }
        appScope.launch {
            runCatching {
                JustinCore.saveProgress(itemId, mType, mTitle, mArt, vid, positionMs, durationMs, ended)
            }
        }
    }

    private fun findNextEpisodeId(): String? {
        if (!::streamPayload.isInitialized) return null
        val eps = PlaybackBus.parseEpisodes(streamPayload.optJSONArray("episodes"))
        val idx = eps.indexOfFirst { it.id == watchVideoId }
        if (idx >= 0 && idx + 1 < eps.size) return eps[idx + 1].id
        return streamPayload.optJSONObject("next")?.optString("id")?.ifBlank { null }
    }

    /** Closes the player and says how it went ([positionMs]/[durationMs]: where another app left it, instead of this one) */
    private fun finishWith(ended: Boolean = false, error: String? = null, next: Boolean = false, positionMs: Long? = null, durationMs: Long? = null, pickVideoId: String? = null) {
        if (closed) return
        closed = true
        pendingSeekTargetMs = null
        pendingSeekDeltaMs = 0L
        handler.removeCallbacksAndMessages(null)
        if (::controls.isInitialized) controls.release()
        val exo = player
        val duration = durationMs?.takeIf { it > 0 } ?: exo?.duration?.takeIf { it != C.TIME_UNSET } ?: 0L
        val position = if (ended) duration else positionMs ?: exo?.currentPosition ?: 0L
        PlaybackBus.closed(position, duration, ended, error, next, pickVideoId)
        syncProgressToCloud(position, duration, true, ended)
        if (!error.isNullOrBlank()) handler.post { Toast.makeText(applicationContext, error, Toast.LENGTH_LONG).show() }
        val targetEp = pickVideoId ?: if (next) findNextEpisodeId() else null
        WatchNext.update(this, watchMetaType, watchMetaId, watchVideoId, watchTitle, watchSubtitle, watchArt, position, duration, ended)
        if (torrent) TorrentEngine.closeAsync()
        if (!targetEp.isNullOrBlank() && watchMetaId.isNotBlank() && ::streamPayload.isInitialized) {
            val appCtx = applicationContext
            val prefGroup = streamPayload.optNullableString("preferredGroup")
            val tmdbId = streamPayload.optNullableString("tmdbId")
            val imdbId = streamPayload.optNullableString("imdbId")
            (application as? JustinApp)?.appScope?.launch {
                val res = PlayerLauncher.launchNextEpisode(
                    context = appCtx,
                    metaType = watchMetaType,
                    metaId = watchMetaId,
                    targetVideoId = targetEp,
                    title = watchTitle,
                    tmdbId = tmdbId,
                    imdbId = imdbId,
                    preferredGroup = prefGroup
                )
                res.onFailure { err ->
                    Handler(Looper.getMainLooper()).post {
                        Toast.makeText(appCtx, err.message ?: "Không mở được tập tiếp theo", Toast.LENGTH_LONG).show()
                    }
                }
            }
        }
        finish()
    }

    override fun onPause() {
        super.onPause()
        // Leaving the app (Home button) pauses, unless it carries on in the phone app's small window;
        // the progress so far is kept
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N || !isInPictureInPictureMode) player?.pause()
        report()
        val exo = player
        val duration = exo?.duration?.takeIf { it != C.TIME_UNSET } ?: 0L
        if (duration > 0L) {
            WatchNext.update(this, watchMetaType, watchMetaId, watchVideoId, watchTitle, watchSubtitle, watchArt, exo?.currentPosition ?: 0L, duration, false)
        }
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        
    }

    /** The phone app's small window (dx.bi TV never opens one): just the picture in it, a little bigger subtitles */
    override fun onPictureInPictureModeChanged(inPip: Boolean, newConfig: Configuration) {
        super.onPictureInPictureModeChanged(inPip, newConfig)
        if (inPip) {
            if (::controls.isInitialized) controls.hide()
            skipButton.visibility = View.GONE
            seekFlash.visibility = View.GONE
            if (::upNextCard.isInitialized) upNextCard.visibility = View.GONE
            playerView.subtitleView?.setFractionalTextSize(subtitleSize * 1.6f)
        } else {
            playerView.subtitleView?.setFractionalTextSize(subtitleSize)
            // The small window was closed (not opened back up): the video's over
            if (lifecycle.currentState == Lifecycle.State.CREATED) finishWith()
        }
    }

    /**
     * Media3 draws subtitles inside the picture's frame, so zooming in (or Fill, or removing black
     * bars) scaled them with the picture and pushed them off the screen. They're drawn over the
     * player instead, over the part of the picture that's on screen: under the video as before,
     * and never past the screen's edges whatever the zoom. Re-measured only when the frame moves.
     */
    private fun subtitlesOnScreen() {
        val subs = playerView.subtitleView ?: return
        val overlay = playerView.overlayFrameLayout ?: return
        val frame = playerView.findViewById<View>(androidx.media3.ui.R.id.exo_content_frame) ?: return
        if (subs.parent !== overlay) {
            (subs.parent as? android.view.ViewGroup)?.removeView(subs)
            overlay.addView(subs, android.widget.FrameLayout.LayoutParams(0, 0))
        }
        var lastVp = SubViewport(0, 0, 0, 0)
        var lastAnchor = ""
        fun syncViewport(): Boolean {
            if (playerView.width <= 0 || playerView.height <= 0) return true
            val cx = frame.left + frame.width / 2f + frame.translationX
            val cy = frame.top + frame.height / 2f + frame.translationY
            val hw = frame.width * frame.scaleX / 2f
            val hh = frame.height * frame.scaleY / 2f
            val anchor = currentSubStyle.positionAnchor
            val vp = SubtitleStyleController.computeSubtitleViewport(
                playerW = playerView.width,
                playerH = playerView.height,
                videoLeft = (cx - hw).toInt(),
                videoTop = (cy - hh).toInt(),
                videoRight = (cx + hw).toInt(),
                videoBottom = (cy + hh).toInt(),
                positionAnchor = anchor
            )
            if (vp.width <= 0 || vp.height <= 0 || (vp == lastVp && anchor == lastAnchor)) return true
            lastVp = vp
            lastAnchor = anchor
            subs.layoutParams = (subs.layoutParams as android.widget.FrameLayout.LayoutParams).apply {
                width = vp.width
                height = vp.height
                leftMargin = vp.left
                topMargin = vp.top
            }
            return false
        }
        subViewportRefresh = {
            lastAnchor = ""
            syncViewport()
        }
        playerView.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> syncViewport() }
    }

    override fun onDestroy() {
        companionCallbacks?.let { RemoteCompanionBridge.detachPlayer(it) }
        companionCallbacks = null
        if (!closed) finishWith()
        handler.removeCallbacksAndMessages(null)
        if (PlaybackBus.player === this) PlaybackBus.player = null
        if (::controls.isInitialized) controls.release()
        if (::zoom.isInitialized) zoom.release()
        if (::loadingSplash.isInitialized) loadingSplash.release()
        if (::frameRateMatcher.isInitialized) {
            val surf = (playerView.videoSurfaceView as? android.view.SurfaceView)?.holder?.surface
            frameRateMatcher.release(surf)
        }
        voiceDubber?.release()
        voiceDubber = null
        liveTranslator?.release()
        liveTranslator = null
        
        player?.release()
        player = null
        super.onDestroy()
    }

    /**
     * Stremio's subtitle settings (size, colours, outline, position) instead of the player's white
     * text on black boxes. Colours come as #RRGGBB or #RRGGBBAA.
     */
    private fun applySubtitleStyleLive(prefs: SubtitleStylePrefs, persist: Boolean = true) {
        currentSubStyle = prefs
        if (persist) {
            SubtitleStylePrefs.save(this, prefs)
        }
        val view = playerView.subtitleView ?: return
        val baseTextColor = runCatching { Color.parseColor(prefs.textColorHex) }.getOrDefault(Color.WHITE)
        val opacity = (prefs.textOpacityPercent.coerceIn(40, 100) / 100.0).coerceIn(0.0, 1.0)
        val textColor = Color.argb(
            (Color.alpha(baseTextColor) * opacity).toInt().coerceIn(0, 255),
            Color.red(baseTextColor),
            Color.green(baseTextColor),
            Color.blue(baseTextColor)
        )
        val boxAlpha = ((255 * prefs.boxOpacityPercent.coerceIn(20, 100) + 50) / 100).coerceIn(0, 255)
        val bgColor = if (prefs.styleMode == "box") Color.argb(boxAlpha, 0, 0, 0) else Color.TRANSPARENT
        val hasOutline = prefs.styleMode == "outline"
        val typeface = if (prefs.bold) Typeface.DEFAULT_BOLD else Typeface.DEFAULT

        view.setStyle(
            CaptionStyleCompat(
                textColor,
                bgColor,
                Color.TRANSPARENT,
                if (hasOutline) CaptionStyleCompat.EDGE_TYPE_OUTLINE else CaptionStyleCompat.EDGE_TYPE_DROP_SHADOW,
                if (hasOutline) Color.BLACK else Color.argb(204, 0, 0, 0),
                typeface
            )
        )
        view.setApplyEmbeddedStyles(liveTranslator?.bilingual == true)
        view.setApplyEmbeddedFontSizes(liveTranslator?.bilingual == true)

        val sizeScale = prefs.sizePercent.coerceIn(50, 300) / 100.0
        subtitleSize = (SubtitleView.DEFAULT_TEXT_SIZE_FRACTION * sizeScale).toFloat()
        view.setFractionalTextSize(subtitleSize)

        subViewportRefresh?.invoke()
        view.setBottomPaddingFraction(0f)

        subLayoutListener?.let { view.removeOnLayoutChangeListener(it) }
        val listener = View.OnLayoutChangeListener { v, _, top, _, bottom, _, _, _, _ ->
            val pad = SubtitleStyleController.computeBottomPaddingPx(
                viewportHeight = bottom - top,
                playerH = playerView.height,
                offsetPercent = currentSubStyle.offsetPercent,
                positionAnchor = currentSubStyle.positionAnchor
            )
            if (v.paddingBottom != pad) v.post { v.setPadding(0, 0, 0, pad) }
        }
        subLayoutListener = listener
        view.addOnLayoutChangeListener(listener)

        if (view.height > 0) {
            val pad = SubtitleStyleController.computeBottomPaddingPx(
                viewportHeight = view.height,
                playerH = playerView.height,
                offsetPercent = prefs.offsetPercent,
                positionAnchor = prefs.positionAnchor
            )
            if (view.paddingBottom != pad) view.setPadding(0, 0, 0, pad)
        }
        liveTranslator?.refreshCurrentCues()
    }

    private fun matchesSubtitleLanguage(lang: String?, label: String?, prefIso: String): Boolean {
        val l = lang?.lowercase().orEmpty()
        val lbl = label?.lowercase().orEmpty()
        return when (prefIso.lowercase()) {
            "vi", "vie" -> l == "vi" || l == "vie" || l.startsWith("vi-") || "tiếng việt" in lbl || "vietnamese" in lbl
            "en", "eng" -> l == "en" || l == "eng" || l.startsWith("en-") || "english" in lbl || "tiếng anh" in lbl
            "ko", "kor" -> l == "ko" || l == "kor" || l.startsWith("ko-") || "korean" in lbl || "한국어" in lbl || "tiếng hàn" in lbl
            "ja", "jpn" -> l == "ja" || l == "jpn" || l.startsWith("ja-") || "japanese" in lbl || "日本語" in lbl || "tiếng nhật" in lbl
            "zh", "zho", "chi", "cmn" -> l == "zh" || l == "zho" || l == "chi" || l == "cmn" || l.startsWith("zh-") || "chinese" in lbl || "中文" in lbl || "tiếng trung" in lbl
            else -> l == prefIso.lowercase()
        }
    }

    private fun targetSubAppLang(): vn.justindo.tv.core.AppLang {
        val raw = if (::streamPayload.isInitialized) streamPayload.optNullableString("subtitleLanguage") else null
        return when (raw?.lowercase()) {
            "vi", "vie" -> vn.justindo.tv.core.AppLang.VI
            "en", "eng" -> vn.justindo.tv.core.AppLang.EN
            "ko", "kor" -> vn.justindo.tv.core.AppLang.KO
            "ja", "jpn" -> vn.justindo.tv.core.AppLang.JA
            "zh", "zho", "chi" -> vn.justindo.tv.core.AppLang.ZH
            else -> I18n.current
        }
    }

    private fun effectiveLiveTranslateLang(): AppLang =
        if (voiceDubber?.enabled == true && I18n.current == AppLang.VI) AppLang.VI else targetSubAppLang()

    private fun showFlashBanner(msg: String, durationMs: Long = 3500L) {
        torrentBannerVisible = false
        seekFlash.text = msg
        seekFlash.visibility = View.VISIBLE
        handler.removeCallbacks(hideFlash)
        handler.postDelayed(hideFlash, durationMs)
    }

    private fun hasAnyTranslatableTextTrack(): Boolean {
        val exo = player ?: return false
        for (g in exo.currentTracks.groups) {
            if (g.type != C.TRACK_TYPE_TEXT) continue
            for (idx in 0 until g.length) {
                if (g.isTrackSupported(idx) && LiveSubtitleTranslator.isTranslatableFormat(g.getTrackFormat(idx))) {
                    return true
                }
            }
        }
        return false
    }

    private fun aiTranslatePromptLabel(): String? {
        if (!hasAnyTranslatableTextTrack()) return null
        val target = targetSubAppLang()
        return I18n.liveAiSubToggle(target.nativeName, liveTranslator?.enabled == true)
    }

    private fun toggleOrEnableVoiceDubbing(forceEnable: Boolean = false, voice: String? = null) {
        val dub = voiceDubber ?: return
        val exo = player ?: return
        if (!forceEnable && dub.enabled) {
            dub.setEnabled(false)
            return
        }
        if (voice != null && dub.enabled) {
            dub.setVoice(voice)
            return
        }
        if (!hasAnyTranslatableTextTrack()) {
            dub.setEnabled(false)
            showFlashBanner(I18n.aiDubNoTextSubToast, 3500L)
            return
        }
        var selectedFmt: androidx.media3.common.Format? = null
        for (g in exo.currentTracks.groups) {
            if (g.type != C.TRACK_TYPE_TEXT) continue
            for (idx in 0 until g.length) {
                if (g.isTrackSelected(idx)) {
                    val fmt = g.getTrackFormat(idx)
                    if (LiveSubtitleTranslator.isTranslatableFormat(fmt)) {
                        selectedFmt = fmt
                        break
                    }
                }
            }
            if (selectedFmt != null) break
        }
        var trackSwitched = false
        if (selectedFmt == null) {
            var bestScore = -1
            var bestGroup: Tracks.Group? = null
            var bestIdx = -1
            for (g in exo.currentTracks.groups) {
                if (g.type != C.TRACK_TYPE_TEXT) continue
                for (idx in 0 until g.length) {
                    if (!g.isTrackSupported(idx)) continue
                    val fmt = g.getTrackFormat(idx)
                    if (!LiveSubtitleTranslator.isTranslatableFormat(fmt)) continue
                    val isExt = isExternalFormat(fmt) || (fmt.id != null && fmt.id in externalSubIds)
                    val isVi = matchesSubtitleLanguage(fmt.language, fmt.label, "vie")
                    val isEng = matchesSubtitleLanguage(fmt.language, fmt.label, "eng")
                    val sc = when {
                        !isExt && isVi -> 60
                        isExt && isVi -> 50
                        !isExt && isEng -> 40
                        !isExt -> 30
                        isEng -> 20
                        else -> 10
                    }
                    if (sc > bestScore) {
                        bestScore = sc
                        bestGroup = g
                        bestIdx = idx
                        selectedFmt = fmt
                    }
                }
            }
            if (bestGroup != null) {
                userPickedTextTrack = true
                exo.trackSelectionParameters = exo.trackSelectionParameters.buildUpon()
                    .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
                    .setOverrideForType(TrackSelectionOverride(bestGroup.mediaTrackGroup, bestIdx))
                    .build()
                trackSwitched = true
            }
        }
        val dubTarget = if (I18n.current == AppLang.VI) AppLang.VI else targetSubAppLang()
        val needsViTranslate = selectedFmt != null && !matchesSubtitleLanguage(selectedFmt.language, selectedFmt.label, dubTarget.subIso)
        if (voice != null) dub.setVoice(voice)
        dub.resetLanBackoff()
        dub.setEnabled(true)
        if (needsViTranslate) {
            liveTranslator?.setEnabled(true)
        }
        syncActiveDubTimeline()
        if (trackSwitched || needsViTranslate) {
            exo.seekTo(exo.currentPosition)
        }
    }

    private fun syncActiveDubTimeline() {
        val dub = voiceDubber
        val translator = liveTranslator
        if (dub == null && translator == null) return
        val exo = player ?: return
        val selectedFmt = exo.currentTracks.groups
            .asSequence()
            .filter { it.type == C.TRACK_TYPE_TEXT }
            .flatMap { g -> (0 until g.length).asSequence().filter { g.isTrackSelected(it) }.map { g.getTrackFormat(it) } }
            .firstOrNull()
        val uriStr = if (selectedFmt != null && isExternalFormat(selectedFmt)) {
            selectedFmt.id?.let { id ->
                loadedSubConfigs.firstOrNull { it.id == id }?.uri?.toString()
            }
        } else {
            null
        }

        val needsTr = translator?.enabled == true
        if (uriStr.isNullOrBlank()) {
            translator?.setTimeline(emptyList())
            dub?.setTimeline(emptyList(), needsTr)
            return
        }
        val cached = parsedSubTimelines[uriStr]
        if (cached != null) {
            translator?.setTimeline(cached)
            dub?.setTimeline(cached, needsTr)
            return
        }
        if (uriStr.startsWith("file:")) {
            lifecycleScope.launch(kotlinx.coroutines.Dispatchers.IO) {
                val rawText = runCatching { java.io.File(Uri.parse(uriStr).path ?: return@runCatching "").readText() }.getOrNull().orEmpty()
                val parsed = DubSubtitleTimeline.parseSrtOrVtt(rawText)
                if (parsed.isNotEmpty()) {
                    parsedSubTimelines[uriStr] = parsed
                    withContext(kotlinx.coroutines.Dispatchers.Main) {
                        if (!closed) {
                            liveTranslator?.setTimeline(parsed)
                            voiceDubber?.setTimeline(parsed, liveTranslator?.enabled == true)
                        }
                    }
                }
            }
        } else if (uriStr.startsWith("http://") || uriStr.startsWith("https://")) {
            lifecycleScope.launch(kotlinx.coroutines.Dispatchers.IO) {
                val rawText = downloadSubtitleText(uriStr)
                if (rawText.isNullOrBlank()) return@launch
                val parsed = DubSubtitleTimeline.parseSrtOrVtt(rawText)
                if (parsed.isNotEmpty()) {
                    parsedSubTimelines[uriStr] = parsed
                    withContext(kotlinx.coroutines.Dispatchers.Main) {
                        if (!closed) {
                            liveTranslator?.setTimeline(parsed)
                            voiceDubber?.setTimeline(parsed, liveTranslator?.enabled == true)
                        }
                    }
                }
            }
        } else {
            translator?.setTimeline(emptyList())
            dub?.setTimeline(emptyList(), needsTr)
        }
    }

    private fun readAiSubConfig(): JustinCore.AiSubConfig? {
        val prefs = getSharedPreferences("justin_prefs", MODE_PRIVATE)
        val provider = prefs.getString("aiSubProvider", "off")?.trim().orEmpty()
        val apiKey = prefs.getString("aiSubApiKey", "")?.trim().orEmpty()
        if (provider.isEmpty() || provider == "off" || apiKey.isEmpty()) return null
        return JustinCore.AiSubConfig(
            provider = provider,
            apiKey = apiKey,
            model = prefs.getString("aiSubModel", "")?.trim().orEmpty(),
            baseUrl = prefs.getString("aiSubBaseUrl", "")?.trim().orEmpty(),
            mediaTitle = watchTitle,
            mediaType = watchMetaType,
            styleHint = "natural"
        )
    }

    private fun downloadSubtitleText(url: String): String? = runCatching {
        val client = sharedHttpClient.newBuilder()
            .callTimeout(8, TimeUnit.SECONDS)
            .readTimeout(8, TimeUnit.SECONDS)
            .build()
        val req = okhttp3.Request.Builder().url(url).build()
        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return@use null
            resp.body?.string()
        }
    }.getOrNull()

    private fun startFullSubtitleBackgroundTranslate(subUrl: String, targetLang: String, sourceTrackId: String) {
        lifecycleScope.launch {
            val dir = java.io.File(cacheDir, "translated_subs").apply { mkdirs() }
            val prefs = getSharedPreferences("justin_prefs", MODE_PRIVATE)
            val aiProvider = prefs.getString("aiSubProvider", "off")?.trim().orEmpty()
            val aiApiKey = prefs.getString("aiSubApiKey", "")?.trim().orEmpty()
            val aiCfg = if (aiProvider != "off" && aiApiKey.isNotBlank()) {
                JustinCore.AiSubConfig(
                    provider = aiProvider,
                    apiKey = aiApiKey,
                    mediaTitle = watchTitle,
                    mediaType = watchMetaType
                )
            } else {
                null
            }
            val cacheTag = if (aiCfg != null) "llm" else "gtx"
            val outFile = java.io.File(dir, "${subUrl.hashCode()}_${targetLang}_$cacheTag.srt")
            val path = runCatching {
                JustinCore.translateSubtitle(subUrl, targetLang, outFile.absolutePath, aiCfg)
            }.getOrNull() ?: return@launch
            runCatching {
                val parsed = DubSubtitleTimeline.parseSrtOrVtt(java.io.File(path).readText())
                if (parsed.isNotEmpty()) {
                    parsedSubTimelines[java.io.File(path).toURI().toString()] = parsed
                }
            }
            if (closed || userPickedTextTrack || appliedAutoSubTier >= 40 || liveTranslator?.bilingual == true) return@launch
            val currentTextId = player?.currentTracks?.groups
                ?.filter { it.type == C.TRACK_TYPE_TEXT }
                ?.flatMap { g -> (0 until g.length).filter { g.isTrackSelected(it) }.map { i -> g.getTrackFormat(i).id } }
                ?.firstOrNull()
            if (currentTextId != sourceTrackId) return@launch
            liveTranslator?.setEnabled(false)
            val langLabel = AppLang.fromCode(targetLang).nativeName
            hotReloadSubtitle(
                subUrl = java.io.File(path).toURI().toString(),
                subLang = targetLang,
                subLabel = "✨ $langLabel (AI 0ms)",
                toastMsg = I18n.liveAiSubActiveToast(langLabel),
                targetTier = 46
            )
        }
    }

    private fun toggleBilingualSubtitles() {
        val exo = player ?: return
        val tr = liveTranslator ?: return
        val target = targetSubAppLang()
        val prefs = getSharedPreferences("justin_prefs", MODE_PRIVATE)
        if (tr.bilingual) {
            tr.clearExternalBilingualCues()
            tr.setBilingual(false)
            prefs.edit().putBoolean("bilingual_sub", false).apply()
            applySubtitleStyleLive(currentSubStyle, persist = false)
            showFlashBanner(I18n.bilingualSubOffToast, 2500L)
            return
        }

        var selectedForeignOk = false
        for (g in exo.currentTracks.groups) {
            if (g.type != C.TRACK_TYPE_TEXT) continue
            for (idx in 0 until g.length) {
                if (g.isTrackSelected(idx)) {
                    val fmt = g.getTrackFormat(idx)
                    if (LiveSubtitleTranslator.isTranslatableFormat(fmt) &&
                        !SubtitleStyleController.isSyntheticAiTranslatedTrack(fmt.id, fmt.label) &&
                        !matchesSubtitleLanguage(fmt.language, fmt.label, target.subIso)
                    ) {
                        selectedForeignOk = true
                    }
                }
            }
        }
        if (selectedForeignOk) {
            tr.clearExternalBilingualCues()
            prefs.edit().putBoolean("bilingual_sub", true).apply()
            tr.setBilingual(true)
            tr.setEnabled(true)
            applySubtitleStyleLive(currentSubStyle, persist = false)
            tr.refreshCurrentCues()
            showFlashBanner(I18n.bilingualSubOnToast, 3000L)
            return
        }

        var bestScore = 0
        var bestGroup: Tracks.Group? = null
        var bestIdx = -1
        for (g in exo.currentTracks.groups) {
            if (g.type != C.TRACK_TYPE_TEXT) continue
            for (idx in 0 until g.length) {
                if (!g.isTrackSupported(idx)) continue
                val fmt = g.getTrackFormat(idx)
                if (!LiveSubtitleTranslator.isTranslatableFormat(fmt)) continue
                if (SubtitleStyleController.isSyntheticAiTranslatedTrack(fmt.id, fmt.label)) continue
                if (matchesSubtitleLanguage(fmt.language, fmt.label, target.subIso)) continue
                val isExt = isExternalFormat(fmt) || (fmt.id != null && fmt.id in externalSubIds)
                val isEng = matchesSubtitleLanguage(fmt.language, fmt.label, "eng")
                val sc = when {
                    !isExt && isEng -> 50
                    !isExt -> 40
                    isEng -> 30
                    else -> 20
                }
                if (sc > bestScore) {
                    bestScore = sc
                    bestGroup = g
                    bestIdx = idx
                }
            }
        }
        if (bestGroup != null) {
            tr.clearExternalBilingualCues()
            val pickedFmt = bestGroup.getTrackFormat(bestIdx)
            lastText = listOf(Triple(pickedFmt.id, pickedFmt.language, pickedFmt.label))
            userPickedTextTrack = true
            exo.trackSelectionParameters = exo.trackSelectionParameters.buildUpon()
                .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
                .setOverrideForType(TrackSelectionOverride(bestGroup.mediaTrackGroup, bestIdx))
                .build()
            prefs.edit().putBoolean("bilingual_sub", true).apply()
            tr.setBilingual(true)
            tr.setEnabled(true)
            applySubtitleStyleLive(currentSubStyle, persist = false)
            showFlashBanner(I18n.bilingualSubOnToast, 3000L)
            if (!torrent) {
                exo.seekTo(exo.currentPosition)
            }
            return
        }

        fetchForeignSubForBilingual(target)
    }

    private fun fetchForeignSubForBilingual(target: vn.justindo.tv.core.AppLang) {
        showFlashBanner("⏳ Đang tìm phụ đề ngoại ngữ để ghép song ngữ…", 3500L)
        val curVid = watchVideoId.ifBlank { watchMetaId }
        val imdbId = if (::streamPayload.isInitialized) streamPayload.optNullableString("imdbId") else null
        val filename = if (::streamPayload.isInitialized) streamPayload.optNullableString("filename") else null
        val videoSize = if (::streamPayload.isInitialized) streamPayload.optLong("videoSize", 0L).takeIf { it > 0L } else null
        val existing = subtitleSourcesMeta.toList()
        lifecycleScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            val candidates = ArrayList<Triple<String, String, String>>()
            for (item in existing) {
                if (!matchesSubtitleLanguage(item.second, item.third, target.subIso)) {
                    candidates.add(item)
                }
            }
            if (candidates.isEmpty()) {
                val loaded = runCatching {
                    JustinCore.loadSubtitles(
                        type = watchMetaType,
                        videoId = curVid,
                        imdbId = imdbId,
                        filename = filename,
                        videoSize = videoSize,
                        preferredSubLang = "eng",
                        suppressAutoSub = false
                    )
                }.getOrDefault(emptyList())
                for (s in loaded) {
                    if (!matchesSubtitleLanguage(s.lang, s.label, target.subIso)) {
                        candidates.add(Triple(s.url, s.lang, s.label))
                    }
                }
            }
            val ranked = candidates.sortedByDescending { (_, lang, label) ->
                when {
                    matchesSubtitleLanguage(lang, label, "eng") -> 30
                    matchesSubtitleLanguage(lang, label, "kor") ||
                        matchesSubtitleLanguage(lang, label, "jpn") ||
                        matchesSubtitleLanguage(lang, label, "zho") -> 20
                    else -> 10
                }
            }
            var parsed: List<TimedDubCue> = emptyList()
            for ((url, _, _) in ranked.take(4)) {
                val rawText = downloadSubtitleText(url) ?: continue
                val cues = DubSubtitleTimeline.parseSrtOrVtt(rawText)
                if (cues.isNotEmpty()) {
                    parsed = cues
                    break
                }
            }
            withContext(kotlinx.coroutines.Dispatchers.Main) {
                if (closed) return@withContext
                val exo = player ?: return@withContext
                val tr = liveTranslator ?: return@withContext
                if (parsed.isEmpty()) {
                    showFlashBanner(I18n.bilingualNoForeignSubToast, 3200L)
                    return@withContext
                }
                userPickedTextTrack = true
                exo.trackSelectionParameters = exo.trackSelectionParameters.buildUpon()
                    .clearOverridesOfType(C.TRACK_TYPE_TEXT)
                    .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
                    .build()
                getSharedPreferences("justin_prefs", MODE_PRIVATE)
                    .edit().putBoolean("bilingual_sub", true).apply()
                tr.setBilingual(true)
                tr.setEnabled(true)
                tr.setExternalBilingualCues(parsed)
                applySubtitleStyleLive(currentSubStyle, persist = false)
                showFlashBanner(I18n.bilingualSubOnToast, 3000L)
            }
        }
    }

    private fun toggleLiveAiSubtitles() {
        val exo = player ?: return
        val tr = liveTranslator ?: return
        val target = targetSubAppLang()
        userPickedTextTrack = true
        if (tr.enabled) {
            tr.setBilingual(false)
            tr.setEnabled(false)
            showFlashBanner(I18n.liveAiSubOffToast, 2800L)
            return
        }

        // Kiểm tra xem track đang bật có phải văn bản dịch được không; nếu đang tắt hoặc là track bản địa thì tự chọn nguồn Anh/MKV tốt nhất
        var selectedTextOk = false
        for (g in exo.currentTracks.groups) {
            if (g.type != C.TRACK_TYPE_TEXT) continue
            for (idx in 0 until g.length) {
                if (g.isTrackSelected(idx)) {
                    val fmt = g.getTrackFormat(idx)
                    if (LiveSubtitleTranslator.isTranslatableFormat(fmt) &&
                        !matchesSubtitleLanguage(fmt.language, fmt.label, target.subIso)
                    ) {
                        selectedTextOk = true
                    }
                }
            }
        }

        if (!selectedTextOk) {
            var bestScore = 0
            var bestGroup: Tracks.Group? = null
            var bestIdx = -1
            for (g in exo.currentTracks.groups) {
                if (g.type != C.TRACK_TYPE_TEXT) continue
                for (idx in 0 until g.length) {
                    if (!g.isTrackSupported(idx)) continue
                    val fmt = g.getTrackFormat(idx)
                    if (!LiveSubtitleTranslator.isTranslatableFormat(fmt)) continue
                    val isExt = isExternalFormat(fmt) || (fmt.id != null && fmt.id in externalSubIds)
                    val isSameTarget = matchesSubtitleLanguage(fmt.language, fmt.label, target.subIso)
                    val isEng = matchesSubtitleLanguage(fmt.language, fmt.label, "eng")
                    val sc = when {
                        !isExt && !isSameTarget && isEng -> 50
                        !isExt && !isSameTarget -> 40
                        isExt && !isSameTarget && isEng -> 30
                        isExt && !isSameTarget -> 20
                        else -> 10
                    }
                    if (sc > bestScore) {
                        bestScore = sc
                        bestGroup = g
                        bestIdx = idx
                    }
                }
            }
            if (bestGroup != null) {
                exo.trackSelectionParameters = exo.trackSelectionParameters.buildUpon()
                    .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
                    .setOverrideForType(TrackSelectionOverride(bestGroup.mediaTrackGroup, bestIdx))
                    .build()
            }
        }

        tr.setEnabled(true)
        showFlashBanner(I18n.liveAiSubActiveToast(target.nativeName), 4000L)
        exo.seekTo(exo.currentPosition)
    }

    private fun loadDeferredMetadataForPlayer(stream: JSONObject, subtitleLanguage: String?) {
        val curVid = watchVideoId.ifBlank { watchMetaId }
        if (curVid.isBlank()) return
        val imdbId = stream.optNullableString("imdbId")
        val filename = stream.optNullableString("filename")
        val videoSize = stream.optLong("videoSize", 0L).takeIf { it > 0L }
        val effectiveSubLang = subtitleLanguage ?: I18n.current.subIso

        lifecycleScope.launch {
            val (deferredSubs, deferredSkips) = coroutineScope {
                val subsTask = async {
                    if (loadedSubConfigs.isNotEmpty() || defaultSubtitlesOff) emptyList()
                    else runCatching {
                        JustinCore.loadSubtitles(
                            type = watchMetaType,
                            videoId = curVid,
                            imdbId = imdbId,
                            filename = filename,
                            videoSize = videoSize,
                            preferredSubLang = effectiveSubLang,
                            suppressAutoSub = false
                        )
                    }.getOrDefault(emptyList())
                }
                val skipsTask = async {
                    if (segments.isNotEmpty()) null
                    else runCatching {
                        JustinCore.loadSkipSegments(curVid, imdbId)
                    }.getOrNull()
                }
                subsTask.await() to skipsTask.await()
            }
            if (closed) return@launch
            if (segments.isEmpty() && deferredSkips != null && deferredSkips.length() > 0) {
                segments = parseSegments(deferredSkips)
            }
            if (deferredSubs.isNotEmpty() && loadedSubConfigs.isEmpty()) {
                for ((i, s) in deferredSubs.withIndex()) {
                    val subSource = s.source.ifBlank { "addon" }
                    val subId = "$subSource:$i"
                    externalSubIds.add(subId)
                    externalSubMeta[subId] = s.score to s.isHashMatch
                    externalSubById[subId] = SubSourceMeta(subId, s.url, s.lang, s.label, subSource, s.isHashMatch, s.releaseHint)
                    subtitleSourcesMeta += Triple(s.url, s.lang, s.label)
                    loadedSubConfigs += MediaItem.SubtitleConfiguration.Builder(Uri.parse(s.url))
                        .setId(subId)
                        .setRoleFlags(ROLE_FLAG_EXTERNAL_SUB)
                        .setMimeType(subtitleMime(s.url))
                        .setLanguage(s.lang)
                        .setLabel(s.label)
                        .setSelectionFlags(0)
                        .build()
                }
                val best = deferredSubs.firstOrNull { !defaultSubtitlesOff && it.start }
                if (best != null && !userPickedTextTrack) {
                    if (torrent && !firstFrameRendered) {
                        repeat(180) {
                            if (closed || firstFrameRendered) return@repeat
                            delay(500L)
                        }
                    }
                    if (!closed && firstFrameRendered) {
                        delay(300L)
                    }
                    val candidateTier = deferredSubtitleCandidateTier(best.isHashMatch, best.source, best.score)
                    val ready = player?.playbackState == Player.STATE_READY
                    if (!closed && !userPickedTextTrack && shouldHotReloadDeferredSub(torrent, firstFrameRendered, ready, candidateTier, appliedAutoSubTier)) {
                        hotReloadSubtitle(
                            subUrl = best.url,
                            subLang = best.lang,
                            subLabel = best.label,
                            toastMsg = "",
                            targetTier = candidateTier
                        )
                    }
                }
            }
        }
    }

    private fun startLiveTorrentHashLookup(subtitleLanguage: String?) {
        val subLang = subtitleLanguage ?: return
        lifecycleScope.launch {
            for (attempt in 0 until 3) {
                if (closed || userPickedTextTrack || appliedAutoSubTier >= 50) return@launch
                val info = withContext(Dispatchers.IO) { TorrentEngine.videoHashInfo() }
                if (info != null) {
                    val subs = runCatching {
                        JustinCore.loadSubtitles(
                            type = watchMetaType,
                            videoId = watchVideoId.ifBlank { watchMetaId },
                            imdbId = streamPayload.optNullableString("imdbId"),
                            filename = info.fileName,
                            videoSize = info.size,
                            videoHash = info.hash,
                            preferredSubLang = subLang,
                            suppressAutoSub = false
                        )
                    }.getOrNull().orEmpty()
                    val exact = subs.firstOrNull { it.isHashMatch && matchesSubtitleLanguage(it.lang, it.label, subLang) }
                    if (exact != null && subtitleSourcesMeta.none { it.first == exact.url } && !userPickedTextTrack && !closed) {
                        liveTranslator?.setEnabled(false)
                        hotReloadSubtitle(
                            subUrl = exact.url,
                            subLang = exact.lang,
                            subLabel = exact.label,
                            toastMsg = I18n.hashMatchedToast,
                            targetTier = 52
                        )
                    }
                    return@launch
                }
                delay(1200L)
            }
        }
    }

    private fun hotReloadSubtitle(
        subUrl: String,
        subLang: String,
        subLabel: String,
        toastMsg: String,
        targetTier: Int = 46
    ) {
        val exo = player ?: return
        if (closed || streamMediaUrl.isBlank()) return
        val newId = "addon:hot_${loadedSubConfigs.size}"
        externalSubIds.add(newId)
        externalSubMeta[newId] = 2000 to true
        externalSubById[newId] = SubSourceMeta(newId, subUrl, subLang, subLabel, "addon", true, null)
        subtitleSourcesMeta += Triple(subUrl, subLang, subLabel)
        bestExternalSubId = newId
        appliedAutoSubTier = maxOf(appliedAutoSubTier, targetTier)
        subtitleDelayMs = 0L
        loadedSubConfigs.add(
            0,
            MediaItem.SubtitleConfiguration.Builder(Uri.parse(subUrl))
                .setId(newId)
                .setRoleFlags(ROLE_FLAG_EXTERNAL_SUB)
                .setMimeType(subtitleMime(subUrl))
                .setLanguage(subLang)
                .setLabel(subLabel)
                .setSelectionFlags(C.SELECTION_FLAG_DEFAULT)
                .build()
        )
        val pos = exo.currentPosition.coerceAtLeast(0L)
        val wasPlaying = exo.playWhenReady
        val newItem = MediaItem.Builder()
            .setUri(Uri.parse(streamMediaUrl))
            .apply { inferMediaMimeType(streamMediaUrl)?.let { setMimeType(it) } }
            .setSubtitleConfigurations(loadedSubConfigs)
            .build()
        exo.trackSelectionParameters = exo.trackSelectionParameters.buildUpon()
            .clearOverridesOfType(C.TRACK_TYPE_TEXT)
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
            .setPreferredTextLanguage(subLang)
            .build()
        exo.setMediaItem(newItem, pos)
        exo.prepare()
        exo.playWhenReady = wasPlaying
        torrentBannerVisible = false
        if (toastMsg.isNotBlank()) {
            seekFlash.text = toastMsg
            seekFlash.visibility = View.VISIBLE
            handler.removeCallbacks(hideFlash)
            handler.postDelayed(hideFlash, 3000L)
        }
    }

    private fun autoSyncActiveSubtitle() {
        val exo = player ?: return
        if (subSyncRunning) {
            showFlashBanner(I18n.subAutoSyncRunning, 2000L)
            return
        }
        val selectedFmt = exo.currentTracks.groups
            .asSequence()
            .filter { it.type == C.TRACK_TYPE_TEXT }
            .flatMap { g -> (0 until g.length).asSequence().filter { g.isTrackSelected(it) }.map { g.getTrackFormat(it) } }
            .firstOrNull()
        if (selectedFmt == null) {
            showFlashBanner(I18n.subAutoSyncNoRef, 2500L)
            return
        }
        if (!isExternalFormat(selectedFmt)) {
            showFlashBanner(I18n.subAutoSyncEmbedded, 2800L)
            return
        }
        val activeMeta = selectedFmt.id?.let { externalSubById[it] }
            ?: externalSubById.values.firstOrNull {
                it.label == selectedFmt.label || (selectedFmt.language != null && it.lang.equals(selectedFmt.language, ignoreCase = true))
            }
        if (activeMeta == null) {
            showFlashBanner(I18n.subAutoSyncNoRef, 2500L)
            return
        }

        val candidates = externalSubById.values
            .filter { it.url != activeMeta.url }
            .map { meta ->
                JSONObject()
                    .put("url", meta.url)
                    .put("lang", meta.lang)
                    .put("source", meta.source)
                    .put("isHashMatch", meta.isHashMatch)
                    .put("label", meta.label)
                    .apply { if (!meta.releaseHint.isNullOrBlank()) put("releaseHint", meta.releaseHint) }
            }
        val playheadSec = (exo.currentPosition.coerceAtLeast(0L)) / 1000.0
        val filename = if (::streamPayload.isInitialized) streamPayload.optNullableString("filename") else null
        val imdbId = if (::streamPayload.isInitialized) streamPayload.optNullableString("imdbId") else null
        val videoFps = exo.videoFormat?.frameRate?.toDouble()?.takeIf { it > 10.0 }
        val outPath = java.io.File(cacheDir, "subsync_${System.currentTimeMillis()}.srt").absolutePath

        subSyncRunning = true
        showFlashBanner(I18n.subAutoSyncRunning, 6000L)
        lifecycleScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            val res = runCatching {
                JustinCore.autoSyncSubtitle(
                    currentUrl = activeMeta.url,
                    currentLang = activeMeta.lang,
                    playheadSec = playheadSec,
                    filename = filename,
                    videoFps = videoFps,
                    outPath = outPath,
                    candidates = candidates,
                    mediaType = watchMetaType,
                    videoId = watchVideoId.ifBlank { watchMetaId },
                    imdbId = imdbId
                )
            }
            withContext(kotlinx.coroutines.Dispatchers.Main) {
                subSyncRunning = false
                if (closed || isFinishing || isDestroyed) return@withContext
                val p = player ?: return@withContext
                val sync = res.getOrNull()
                if (sync == null) {
                    showFlashBanner(I18n.subAutoSyncFailed, 3000L)
                    return@withContext
                }
                when (sync.status) {
                    "ok" -> {
                        if (sync.speedAdjusted && !sync.syncedPath.isNullOrBlank()) {
                            hotReloadSubtitle(
                                subUrl = java.io.File(sync.syncedPath).toURI().toString(),
                                subLang = activeMeta.lang,
                                subLabel = "${activeMeta.label} · Sync",
                                toastMsg = I18n.subAutoSyncOk(sync.delaySec, true),
                                targetTier = 54
                            )
                        } else {
                            subtitleDelayMs = Math.round(sync.delaySec * 1000.0)
                            p.seekTo(p.currentPosition)
                            showFlashBanner(I18n.subAutoSyncOk(sync.delaySec, false), 3500L)
                        }
                    }
                    "no_ref" -> showFlashBanner(I18n.subAutoSyncNoRef, 3000L)
                    "unsure" -> showFlashBanner(I18n.subAutoSyncUnsure, 3500L)
                    else -> showFlashBanner(I18n.subAutoSyncFailed, 3000L)
                }
            }
        }
    }

    private fun subtitleMime(url: String): String {
        val path = Uri.parse(url).lastPathSegment?.lowercase() ?: ""
        return when {
            path.endsWith(".vtt") -> MimeTypes.TEXT_VTT
            path.endsWith(".ass") || path.endsWith(".ssa") -> MimeTypes.TEXT_SSA
            path.endsWith(".ttml") || path.endsWith(".dfxp") -> MimeTypes.APPLICATION_TTML
            else -> MimeTypes.APPLICATION_SUBRIP
        }
    }

    /** The connection broke or the server went quiet: the same stream may well carry on */
    private fun dropped(error: PlaybackException): Boolean = error.errorCode in setOf(
        PlaybackException.ERROR_CODE_IO_UNSPECIFIED,
        PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
        PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT,
        PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE,
        PlaybackException.ERROR_CODE_TIMEOUT,
    )

    /** Errors about the file itself (its format or codecs), not the connection: another player may manage */
    private fun cantHandle(error: PlaybackException): Boolean = error.errorCode in setOf(
        PlaybackException.ERROR_CODE_DECODER_INIT_FAILED,
        PlaybackException.ERROR_CODE_DECODER_QUERY_FAILED,
        PlaybackException.ERROR_CODE_DECODING_FAILED,
        PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED,
        PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES,
        PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED,
        PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED,
        PlaybackException.ERROR_CODE_PARSING_MANIFEST_UNSUPPORTED,
        PlaybackException.ERROR_CODE_AUDIO_TRACK_INIT_FAILED,
    )

    private fun describe(error: PlaybackException): String = when (error.errorCode) {
        PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS -> I18n.errBadHttp
        PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
        PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT -> I18n.errNetwork
        PlaybackException.ERROR_CODE_DECODER_INIT_FAILED,
        PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED,
        PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES -> I18n.errCodec
        PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED -> I18n.errContainer
        else -> error.errorCodeName.removePrefix("ERROR_CODE_").lowercase().replace('_', ' ')
    }

    private fun clock(ms: Long): String {
        val s = ms / 1000
        return if (s >= 3600) "%d:%02d:%02d".format(s / 3600, s / 60 % 60, s % 60) else "%d:%02d".format(s / 60, s % 60)
    }

    private fun parseSegments(list: org.json.JSONArray?): List<Segment> = list?.let { arr ->
        (0 until arr.length()).mapNotNull { i ->
            val o = arr.optJSONObject(i) ?: return@mapNotNull null
            val type = o.optString("type")
            if (type !in setOf("intro", "recap", "credits")) return@mapNotNull null
            Segment(type, o.optDouble("start", 0.0), if (o.isNull("end")) -1.0 else o.optDouble("end", -1.0))
        }
    } ?: emptyList()

    companion object {
        const val EXTRA_STREAM = "stream"
        const val ROLE_FLAG_EXTERNAL_SUB = 1 shl 20
        internal fun shouldSeekForSubtitleChange(
            newText: List<Triple<String?, String?, String?>>,
            lastText: List<Triple<String?, String?, String?>>,
            userPicked: Boolean
        ): Boolean = newText.isNotEmpty() && newText != lastText && (lastText.isNotEmpty() || userPicked)

        internal fun deferredSubtitleCandidateTier(
            isHashMatch: Boolean,
            source: String,
            score: Int
        ): Int = when {
            isHashMatch -> 45
            source.equals("stream", ignoreCase = true) -> 44
            score >= 1200 -> 40
            score > -1500 -> 20
            else -> 0
        }

        internal fun shouldHotReloadDeferredSub(
            isTorrent: Boolean,
            firstFrameRendered: Boolean,
            playbackStateReady: Boolean,
            candidateTier: Int,
            appliedAutoSubTier: Int
        ): Boolean {
            if (candidateTier <= appliedAutoSubTier) return false
            if (isTorrent && (!firstFrameRendered || !playbackStateReady)) return false
            return true
        }

        internal fun rankSubtitleTrack(
            isExternal: Boolean,
            isStreamSource: Boolean,
            isTargetLang: Boolean,
            isForced: Boolean,
            isTranslatableText: Boolean,
            isEnglish: Boolean,
            extScore: Int,
            extHashMatch: Boolean
        ): Pair<Int, Boolean> = when {
            !isExternal && isTargetLang && !isForced -> 50 to false
            isExternal && isTargetLang && extHashMatch -> 45 to false
            isExternal && isStreamSource && isTargetLang -> 44 to false
            !isExternal && isTargetLang && isForced -> 42 to false
            isExternal && isTargetLang && extScore >= 1200 -> 40 to false
            !isExternal && isTranslatableText && !isForced && isEnglish -> 35 to true
            !isExternal && isTranslatableText && !isForced -> 32 to true
            isExternal && isTargetLang && extScore > -1500 -> 20 to false
            isExternal && isTranslatableText && isEnglish && (extHashMatch || extScore >= 1200) -> 18 to true
            isExternal && isTranslatableText && isEnglish -> 14 to true
            isExternal && isTranslatableText -> 10 to true
            else -> 0 to false
        }
        internal fun inferMediaMimeType(url: String): String? {
            val path = url.substringBefore('?').substringBefore('#').lowercase()
            return when {
                path.endsWith(".m3u8") || path.endsWith("/m3u8") -> MimeTypes.APPLICATION_M3U8
                else -> null
            }
        }

        fun isExternalFormat(fmt: androidx.media3.common.Format): Boolean =
            (fmt.roleFlags and ROLE_FLAG_EXTERNAL_SUB) != 0 ||
            fmt.id?.let { it.startsWith("ext-sub:") || it.startsWith("addon:") || it.startsWith("stream:") } == true
        private const val PROGRESS_INTERVAL_MS = 5000L
        private const val SEEK_STEP_MS = 10_000L
        private val sharedHttpClient: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .connectTimeout(15, TimeUnit.SECONDS)
                .followRedirects(true)
                .dns(DohOkHttpDns.shared)
                .build()
        }
    }

    private fun loadSourcesForPanel(
        forceRefresh: Boolean,
        cb: (List<vn.justindo.tv.core.StreamItem>, String?) -> Unit
    ) {
        if (!::streamPayload.isInitialized || watchMetaId.isBlank()) {
            cb(emptyList(), "Không có thông tin phim")
            return
        }
        val curVid = watchVideoId.ifBlank { watchMetaId }
        val tmdbId = streamPayload.optNullableString("tmdbId")
        val imdbId = streamPayload.optNullableString("imdbId")
        lifecycleScope.launch {
            val res = runCatching {
                JustinCore.loadStreams(
                    type = watchMetaType,
                    id = watchMetaId,
                    videoId = curVid,
                    title = watchTitle,
                    tmdbId = tmdbId,
                    imdbId = imdbId,
                    forceRefresh = forceRefresh
                )
            }
            if (closed || isFinishing || isDestroyed) return@launch
            res.onSuccess { sr -> cb(sr.streams, null) }
                .onFailure { err -> cb(emptyList(), err.message ?: "Lỗi tải nguồn phát") }
        }
    }

    private fun switchStreamInPlace(newStream: vn.justindo.tv.core.StreamItem) {
        val exo = player ?: return
        val resumePos = exo.currentPosition.coerceAtLeast(0L)
        showFlashBanner("Đang đổi sang ${newStream.provider} · ${newStream.quality}…", 4000L)
        lifecycleScope.launch {
            val wasTorrent = torrent
            val nextUrlPair = runCatching {
                if (wasTorrent) TorrentEngine.closeAsync()
                if (newStream.isTorrent && newStream.url.isNullOrBlank()) {
                    val local = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                        TorrentEngine.open(
                            this@PlayerActivity,
                            newStream.infoHash.orEmpty(),
                            newStream.fileIdx ?: -1,
                            newStream.trackers,
                            newStream.filename.orEmpty()
                        )
                    }
                    if (local.isBlank()) error(I18n.torrentInitError)
                    local to true
                } else {
                    val u = newStream.url.orEmpty()
                    if (u.isBlank()) error(I18n.streamNoUrl)
                    u to false
                }
            }.getOrElse { err ->
                showFlashBanner(err.message ?: "Không thể mở nguồn này", 3000L)
                return@launch
            }
            if (closed || isFinishing || isDestroyed) return@launch

            streamMediaUrl = nextUrlPair.first
            torrent = nextUrlPair.second
            torrentStatusText = null
            activeSourceLabel = "${newStream.provider} · ${newStream.quality}"
            hlsAdBlockEnabled = getSharedPreferences("justin_prefs", MODE_PRIVATE).getBoolean("hlsAdBlock", true)

            val prefSubIso = I18n.effectiveSubIso(this@PlayerActivity)
            val turnOffSubs = newStream.suppressAutoSub || prefSubIso == "off"
            defaultSubtitlesOff = turnOffSubs
            userPickedTextTrack = false
            appliedAutoSubTier = 0
            fullSubTranslationStarted = false
            liveTranslator?.setEnabled(false)
            if (turnOffSubs) {
                exo.trackSelectionParameters = exo.trackSelectionParameters.buildUpon()
                    .clearOverridesOfType(C.TRACK_TYPE_TEXT)
                    .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
                    .build()
                loadedSubConfigs.clear()
                subtitleSourcesMeta.clear()
                externalSubIds.clear()
                externalSubMeta.clear()
                externalSubById.clear()
            } else {
                exo.trackSelectionParameters = exo.trackSelectionParameters.buildUpon()
                    .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
                    .build()
            }

            val item = MediaItem.Builder()
                .setUri(streamMediaUrl)
                .apply {
                    inferMediaMimeType(streamMediaUrl)?.let { setMimeType(it) }
                    if (!turnOffSubs && loadedSubConfigs.isNotEmpty()) {
                        setSubtitleConfigurations(loadedSubConfigs)
                    }
                }
                .build()
            handler.removeCallbacks(torrentStatus)
            if (torrent) handler.post(torrentStatus)
            exo.setMediaItem(item, resumePos)
            exo.prepare()
            exo.playWhenReady = true
            showFlashBanner("Đã chuyển sang $activeSourceLabel", 2500L)
            if (!turnOffSubs && loadedSubConfigs.isEmpty() && ::streamPayload.isInitialized) {
                loadDeferredMetadataForPlayer(streamPayload, prefSubIso)
            }
        }
    }
}
