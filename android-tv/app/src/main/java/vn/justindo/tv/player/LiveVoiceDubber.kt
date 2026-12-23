package vn.justindo.tv.player

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.MediaDataSource
import android.media.MediaPlayer
import android.media.PlaybackParams
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Log
import android.util.LruCache
import androidx.media3.common.text.CueGroup
import androidx.media3.exoplayer.ExoPlayer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import vn.justindo.tv.core.I18n
import java.io.File
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.URLEncoder
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.resume

class LiveVoiceDubber(
    private val context: Context,
    private val scope: CoroutineScope,
    private val exoProvider: () -> ExoPlayer?,
    private val onStatusMessage: (String) -> Unit = {},
    private val lookaheadTranslator: (suspend (String) -> String?)? = null,
    private val lookaheadBatchTranslator: (suspend (List<TimedDubCue>) -> Unit)? = null
) {
    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val generation = AtomicLong(0L)
    private val client = OkHttpClient.Builder()
        .connectTimeout(2000L, TimeUnit.MILLISECONDS)
        .readTimeout(4500L, TimeUnit.MILLISECONDS)
        .writeTimeout(2000L, TimeUnit.MILLISECONDS)
        .dns(DohOkHttpDns.shared)
        .build()

    @Volatile var enabled: Boolean = prefs.getBoolean(KEY_ENABLED, false)
        private set
    @Volatile var voice: String = DubVoiceCatalog.resolveVoice(prefs.getString(KEY_VOICE, DEFAULT_VOICE)).id
        private set
    @Volatile var style: String = DubVoiceCatalog.resolveStyle(prefs.getString(KEY_STYLE, DEFAULT_STYLE)).id
        private set
    @Volatile var duckPct: Int = prefs.getInt(KEY_DUCK_PCT, DEFAULT_DUCK_PCT).coerceIn(10, 90)
        private set

    private val edgeTts = EdgeNeuralTts(client)
    private val prefetchWorkers: List<EdgeNeuralTts> = List(PREFETCH_WORKER_COUNT) { EdgeNeuralTts(client) }
    private val neuralVoiceBackoffUntil = ConcurrentHashMap<String, Long>()
    private val neuralFailStreak = ConcurrentHashMap<String, Int>()
    private val prefetchInFlight = ConcurrentHashMap<String, Boolean>()
    private val prefetchVoiceBackoffUntil = ConcurrentHashMap<String, Long>()
    private val prefetchFailStreak = ConcurrentHashMap<String, Int>()
    @Volatile private var closed = false
    @Volatile private var playing = true
    @Volatile private var discoveredBaseUrl: String? = null
    @Volatile private var lanOfflineUntilMs: Long = 0L
    @Volatile private var cloudOfflineUntilMs: Long = 0L
    @Volatile private var activeCall: Call? = null
    @Volatile private var activeTrack: AudioTrack? = null
    @Volatile private var activeMediaPlayer: MediaPlayer? = null
    @Volatile private var timelineCues: List<TimedDubCue> = emptyList()
    @Volatile private var timelineNeedsTranslate: Boolean = false
    private val cloudMp3Cache = LruCache<String, ByteArray>(384)
    private var activeJob: Job? = null
    private var lookaheadJob: Job? = null
    private var lanProbeJob: Job? = null
    private var warmupJob: Job? = null
    private var lastSpokenText = ""
    private var lastSpokenAtMs = 0L
    private var modeNotified = ""

    @Volatile private var androidTts: TextToSpeech? = null
    @Volatile private var androidTtsReady = false
    @Volatile private var ttsInitializing = false
    @Volatile private var pendingTtsAction: ((TextToSpeech) -> Unit)? = null

    init {
        if (enabled) {
            startBackgroundPrep()
        }
    }

    fun resetLanBackoff() {
        lanOfflineUntilMs = 0L
        discoveredBaseUrl = null
        modeNotified = ""
        if (enabled && !closed) {
            startBackgroundPrep()
        }
    }

    fun setTimeline(cues: List<TimedDubCue>, needsTranslate: Boolean) {
        timelineCues = cues
        timelineNeedsTranslate = needsTranslate
        if (enabled && playing && !closed) {
            startLookaheadLoop()
        }
    }

    fun setEnabled(on: Boolean) {
        if (enabled == on) return
        enabled = on
        prefs.edit().putBoolean(KEY_ENABLED, on).apply()
        if (!on) {
            lookaheadJob?.cancel()
            lookaheadJob = null
            stopCurrentSpeech()
        } else {
            modeNotified = ""
            onStatusMessage(I18n.aiDubActiveToast(DubVoiceCatalog.resolveVoice(voice).shortName))
            startBackgroundPrep()
        }
    }

    fun setVoice(newVoice: String) {
        val resolved = DubVoiceCatalog.resolveVoice(newVoice)
        voice = resolved.id
        prefs.edit().putString(KEY_VOICE, resolved.id).apply()
        neuralVoiceBackoffUntil.clear()
        neuralFailStreak.clear()
        prefetchVoiceBackoffUntil.clear()
        prefetchFailStreak.clear()
        modeNotified = ""
        if (enabled) {
            cancelPrefetchWorkers()
            stopCurrentSpeech()
            onStatusMessage(I18n.aiDubActiveToast(resolved.shortName))
            startBackgroundPrep()
        }
    }

    fun setStyle(newStyle: String) {
        val resolved = DubVoiceCatalog.resolveStyle(newStyle)
        style = resolved.id
        prefs.edit().putString(KEY_STYLE, resolved.id).apply()
        modeNotified = ""
        if (enabled) {
            cancelPrefetchWorkers()
            stopCurrentSpeech()
            startLookaheadLoop()
        }
    }

    fun previewVoice(voiceId: String, styleId: String, sampleText: String, onDone: (Boolean) -> Unit = {}) {
        val profile = DubVoiceCatalog.resolveVoice(voiceId)
        val styleObj = DubVoiceCatalog.resolveStyle(styleId)
        val clean = cleanForSpeech(sampleText).ifBlank { sampleText.trim() }
        if (clean.isEmpty() || closed) {
            onDone(false)
            return
        }
        val gen = generation.incrementAndGet()
        activeJob?.cancel()
        activeCall?.cancel()
        edgeTts.cancelActiveTurn()
        stopAudioTrackOnly()
        stopMediaPlayerOnly()

        activeJob = scope.launch {
            var ok = false
            try {
                val prosody = DubVoiceCatalog.computeProsody(profile, styleObj, clean)
                val bytes = synthesizeEdgeWithFallback(profile, prosody, clean, tts = edgeTts, liveMode = true)
                    ?: fetchCloudTtsMp3(clean)
                if (bytes != null && generation.get() == gen && !closed) {
                    ok = true
                    playMp3Bytes(
                        bytes = bytes,
                        textLen = clean.length,
                        slotBudgetMs = 0L,
                        elapsedFetchMs = 0L,
                        gen = gen,
                        ignoreEnabledFlag = true
                    )
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                Log.w(TAG, "Voice preview failed: ${t.message}")
            } finally {
                mainHandler.post { onDone(ok) }
            }
        }
    }

    fun onPlaybackStateChanged(isPlaying: Boolean) {
        playing = isPlaying
        if (!isPlaying) {
            cancelPrefetchWorkers()
            stopCurrentSpeech()
        } else if (enabled && !closed) {
            startLookaheadLoop()
        }
    }

    fun onSeek() {
        lastSpokenText = ""
        cancelPrefetchWorkers()
        stopCurrentSpeech()
        if (enabled && playing && !closed) {
            startLookaheadLoop()
        }
    }

    private fun cancelPrefetchWorkers() {
        lookaheadJob?.cancel()
        lookaheadJob = null
        prefetchWorkers.forEach { it.cancelActiveTurn() }
        prefetchInFlight.clear()
    }

    private fun customServerUrl(): String =
        prefs.getString(KEY_SERVER_URL, "")?.trim()?.trimEnd('/').orEmpty()

    private fun startBackgroundPrep() {
        if (closed || !enabled) return
        val now = System.currentTimeMillis()
        if (lanProbeJob?.isActive != true &&
            customServerUrl().isEmpty() &&
            discoveredBaseUrl == null &&
            now >= lanOfflineUntilMs
        ) {
            lanProbeJob = scope.launch(Dispatchers.IO) {
                val found = discoverLanServer(550)
                if (found != null) {
                    discoveredBaseUrl = found
                } else {
                    lanOfflineUntilMs = System.currentTimeMillis() + LAN_OFFLINE_BACKOFF_MS
                }
            }
        }

        warmupJob?.cancel()
        warmupJob = scope.launch(Dispatchers.IO) {
            launch { edgeTts.warmup(2500L) }
            for (worker in prefetchWorkers) {
                launch { worker.warmup(3000L) }
            }
        }
        startLookaheadLoop()
    }

    private data class PrefetchTask(
        val cue: TimedDubCue,
        val text: String,
        val profile: DubVoiceProfile,
        val prosody: ProsodyParams,
        val primaryKey: String
    )

    private fun startLookaheadLoop() {
        cancelPrefetchWorkers()
        if (!enabled || !playing || closed || timelineCues.isEmpty()) {
            return
        }
        lookaheadJob = scope.launch(Dispatchers.IO) {
            val taskChannel = Channel<PrefetchTask>(capacity = 16)
            repeat(PREFETCH_WORKER_COUNT) { workerIdx ->
                launch {
                    val worker = prefetchWorkers[workerIdx]
                    worker.warmup(3000L)
                    for (task in taskChannel) {
                        if (!enabled || !playing || closed) break
                        try {
                            if (lookupCachedEdgeMp3(task.profile, task.prosody, task.text) != null) continue
                            val curPosMs = withContext(Dispatchers.Main) { exoProvider()?.currentPosition ?: -1L }
                            val leadTimeMs = if (curPosMs >= 0L) (task.cue.startMs - curPosMs) else 10_000L
                            val now = System.currentTimeMillis()
                            val backedOff = now < (prefetchVoiceBackoffUntil[task.profile.edgeVoice] ?: 0L)
                            val plan = choosePrefetchVoicePlan(task.profile, leadTimeMs, backedOff)
                            val planKey = edgeCacheKey(plan.edgeVoice, task.prosody, task.text)
                            if (cloudMp3Cache.get(planKey) != null) continue

                            val audio = worker.synthesize(
                                shortVoiceName = plan.edgeVoice,
                                prosody = task.prosody,
                                text = task.text,
                                timeoutMs = plan.timeoutMs,
                                allowRetry = false
                            )
                            if (audio != null && audio.isNotEmpty()) {
                                prefetchFailStreak.remove(plan.edgeVoice)
                                cloudMp3Cache.put(planKey, audio)
                            } else if (plan.edgeVoice == task.profile.edgeVoice &&
                                plan.allowNativeFallback &&
                                task.profile.fallbackEdgeVoice != task.profile.edgeVoice
                            ) {
                                val streak = (prefetchFailStreak[task.profile.edgeVoice] ?: 0) + 1
                                prefetchFailStreak[task.profile.edgeVoice] = streak
                                if (streak >= 3) {
                                    prefetchVoiceBackoffUntil[task.profile.edgeVoice] =
                                        System.currentTimeMillis() + PREFETCH_NATIVE_BACKOFF_MS
                                }
                                val fbKey = edgeCacheKey(task.profile.fallbackEdgeVoice, task.prosody, task.text)
                                if (cloudMp3Cache.get(fbKey) == null) {
                                    val fbAudio = worker.synthesize(
                                        shortVoiceName = task.profile.fallbackEdgeVoice,
                                        prosody = task.prosody,
                                        text = task.text,
                                        timeoutMs = 4_000L,
                                        allowRetry = false
                                    )
                                    if (fbAudio != null && fbAudio.isNotEmpty()) {
                                        cloudMp3Cache.put(fbKey, fbAudio)
                                    }
                                }
                            }
                        } catch (ce: CancellationException) {
                            throw ce
                        } catch (_: Throwable) {
                        } finally {
                            prefetchInFlight.remove(task.primaryKey)
                        }
                    }
                }
            }

            try {
                while (enabled && playing && !closed) {
                    val cues = timelineCues
                    if (cues.isEmpty()) break
                    val posMs = withContext(Dispatchers.Main) { exoProvider()?.currentPosition ?: -1L }
                    if (posMs >= 0L) {
                        val upcoming = DubSubtitleTimeline.findUpcomingCues(
                            cues = cues,
                            positionMs = posMs,
                            lookaheadMs = 60_000L,
                            maxCount = 16
                        )
                        if (upcoming.isNotEmpty() && timelineNeedsTranslate && lookaheadBatchTranslator != null) {
                            lookaheadBatchTranslator.invoke(upcoming)
                        }
                        val profile = DubVoiceCatalog.resolveVoice(voice)
                        val styleObj = DubVoiceCatalog.resolveStyle(style)
                        for (cue in upcoming) {
                            if (!enabled || !playing || closed) break
                            val spoken = if (timelineNeedsTranslate && lookaheadTranslator != null) {
                                lookaheadTranslator.invoke(cue.text) ?: continue
                            } else {
                                cue.text
                            }
                            val clean = cleanForSpeech(spoken)
                            if (clean.isBlank()) continue
                            val prosody = DubVoiceCatalog.computeProsody(profile, styleObj, clean)
                            if (lookupCachedEdgeMp3(profile, prosody, clean) != null) continue
                            val inFlightKey = edgeCacheKey(profile.edgeVoice, prosody, clean)
                            if (prefetchInFlight.putIfAbsent(inFlightKey, true) != null) continue
                            val task = PrefetchTask(cue, clean, profile, prosody, inFlightKey)
                            if (!taskChannel.trySend(task).isSuccess) {
                                prefetchInFlight.remove(inFlightKey)
                            }
                        }
                    }
                    delay(450L)
                }
            } finally {
                taskChannel.close()
                prefetchInFlight.clear()
            }
        }
    }

    fun onCues(cueGroup: CueGroup) {
        if (!enabled || closed || !playing || cueGroup.cues.isEmpty()) return
        val raw = cueGroup.cues.mapNotNull { it.text?.toString() }.joinToString("\n")
        val text = cleanForSpeech(raw)
        if (text.isBlank()) return

        val now = System.currentTimeMillis()
        if (text == lastSpokenText && (now - lastSpokenAtMs) < 3500L) return
        lastSpokenText = text
        lastSpokenAtMs = now

        val cueStartMs = SystemClock.elapsedRealtime()
        val gen = generation.incrementAndGet()
        activeJob?.cancel()
        activeCall?.cancel()
        edgeTts.cancelActiveTurn()
        stopAudioTrackOnly()

        activeJob = scope.launch {
            try {
                try {
                    val cuesSnapshot = timelineCues
                    val slotBudgetMs = if (cuesSnapshot.isNotEmpty()) {
                        val pos = if (Looper.myLooper() == Looper.getMainLooper()) {
                            exoProvider()?.currentPosition ?: -1L
                        } else {
                            withContext(Dispatchers.Main) { exoProvider()?.currentPosition ?: -1L }
                        }
                        if (pos >= 0L) DubSubtitleTimeline.slotBudgetMsFor(cuesSnapshot, pos) else 0L
                    } else 0L

                    val profile = DubVoiceCatalog.resolveVoice(voice)
                    val styleObj = DubVoiceCatalog.resolveStyle(style)
                    val prosody = DubVoiceCatalog.computeProsody(profile, styleObj, text)

                    // Fast 0 ms cache-hit path: play immediately from RAM without hitting LAN/network
                    val cachedMp3 = lookupCachedEdgeMp3(profile, prosody, text)
                    if (cachedMp3 != null) {
                        if (generation.get() != gen || closed || !enabled || !playing) return@launch
                        notifyNeuralModeIfNeeded(profile)
                        setExoVolume(duckPct / 100f)
                        playMp3Bytes(
                            bytes = cachedMp3,
                            textLen = text.length,
                            slotBudgetMs = slotBudgetMs,
                            elapsedFetchMs = 0L,
                            gen = gen
                        )
                        return@launch
                    }

                    // Tier 1: VieNeu-TTS LAN (only when already configured/discovered asynchronously — 0 ms probe delay)
                    val lanBaseUrl = customServerUrl().ifEmpty { discoveredBaseUrl.orEmpty() }
                    if (lanBaseUrl.isNotEmpty()) {
                        val pcm = fetchLanWav(lanBaseUrl, text, profile.vieneuVoice)
                        if (pcm != null) {
                            if (generation.get() != gen || closed || !enabled || !playing) return@launch
                            val fetchMs = SystemClock.elapsedRealtime() - cueStartMs
                            if (fetchMs > LIVE_STALE_CUE_MS && slotBudgetMs in 1L..2500L) return@launch
                            playPcmWithDucking(pcm, text.length, slotBudgetMs, fetchMs, gen)
                            return@launch
                        } else if (generation.get() == gen) {
                            discoveredBaseUrl = null
                            lanOfflineUntilMs = System.currentTimeMillis() + LAN_OFFLINE_BACKOFF_MS
                        }
                    }

                    if (generation.get() != gen || closed || !enabled || !playing) return@launch

                    // Tier 2: Microsoft Edge Neural TTS (24kHz expressive SSML MP3, single fast timeout + instant fallback)
                    if (speakWithEdgeNeuralTts(profile, styleObj, prosody, text, slotBudgetMs, cueStartMs, gen)) {
                        return@launch
                    }

                    // Tier 3: Fast Cloud TTS MP3 safety valve (~230 ms) when cue is still fresh
                    val elapsedAfterEdge = SystemClock.elapsedRealtime() - cueStartMs
                    if (elapsedAfterEdge < LIVE_STALE_CUE_MS && System.currentTimeMillis() >= cloudOfflineUntilMs) {
                        if (speakWithCloudTts(text, slotBudgetMs, cueStartMs, gen)) return@launch
                    }

                    // Tier 4: Android TextToSpeech fallback
                    val elapsedBeforeAndroid = SystemClock.elapsedRealtime() - cueStartMs
                    if (elapsedBeforeAndroid < LIVE_STALE_CUE_MS &&
                        generation.get() == gen && !closed && enabled && playing
                    ) {
                        speakWithAndroidFallback(text, gen)
                    }
                } finally {
                    restoreVolumeIfLatest(gen)
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                Log.w(TAG, "Dubbing failed: ${t.message}")
            }
        }
    }

    fun release() {
        closed = true
        enabled = false
        cancelPrefetchWorkers()
        lanProbeJob?.cancel()
        lanProbeJob = null
        warmupJob?.cancel()
        warmupJob = null
        stopCurrentSpeech()
        edgeTts.close()
        prefetchWorkers.forEach { it.close() }
        mainHandler.removeCallbacksAndMessages(null)
        runCatching {
            androidTts?.stop()
            androidTts?.shutdown()
        }
        androidTts = null
        androidTtsReady = false
        cloudMp3Cache.evictAll()
        runCatching { client.connectionPool.evictAll() }
    }

    private fun stopCurrentSpeech() {
        generation.incrementAndGet()
        activeJob?.cancel()
        activeJob = null
        activeCall?.cancel()
        activeCall = null
        edgeTts.cancelActiveTurn()
        stopAudioTrackOnly()
        stopMediaPlayerOnly()
        runCatching { androidTts?.stop() }
        setExoVolume(1.0f)
    }

    private fun stopMediaPlayerOnly() {
        val mp = activeMediaPlayer
        activeMediaPlayer = null
        if (mp != null) {
            runCatching {
                if (mp.isPlaying) mp.stop()
                mp.reset()
                mp.release()
            }
        }
    }

    private fun stopAudioTrackOnly() {
        val tr = activeTrack
        activeTrack = null
        if (tr != null) {
            runCatching {
                tr.pause()
                tr.flush()
                tr.stop()
                tr.release()
            }
        }
    }

    private fun setExoVolume(vol: Float) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            runCatching { exoProvider()?.volume = vol }
        } else {
            mainHandler.post { runCatching { exoProvider()?.volume = vol } }
        }
    }

    private fun restoreVolumeIfLatest(gen: Long) {
        if (generation.get() == gen || !enabled || !playing || closed) {
            setExoVolume(1.0f)
        }
    }

    private fun notifyNeuralModeIfNeeded(profile: DubVoiceProfile) {
        val modeKey = "neural:${profile.id}"
        if (modeNotified != modeKey) {
            modeNotified = modeKey
            onStatusMessage(I18n.aiDubNeuralToast(profile.shortName))
        }
    }

    private suspend fun fetchLanWav(baseUrl: String, text: String, chosenVoice: String): WavPcm? =
        withContext(Dispatchers.IO) {
            val payload = JSONObject()
                .put("text", text)
                .put("voice", chosenVoice)
                .toString()
            val req = Request.Builder()
                .url("$baseUrl/tts")
                .post(payload.toRequestBody("application/json; charset=utf-8".toMediaType()))
                .build()
            val call = client.newCall(req)
            activeCall = call
            try {
                call.execute().use { resp ->
                    if (!resp.isSuccessful) return@withContext null
                    val bytes = resp.body?.bytes() ?: return@withContext null
                    parseWavPcm(bytes)
                }
            } catch (_: Throwable) {
                null
            } finally {
                if (activeCall === call) activeCall = null
            }
        }

    private suspend fun playPcmWithDucking(
        wav: WavPcm,
        textLen: Int,
        slotBudgetMs: Long,
        elapsedFetchMs: Long,
        gen: Long
    ) {
        if (wav.bitsPerSample != 16 || wav.dataLength <= 0) return
        val audioDurationMs = ((wav.dataLength.toLong() * 1000L) /
            (wav.sampleRate.toLong() * wav.channels.coerceAtLeast(1) * 2L)).toInt()
        val speed = DubSubtitleTimeline.computeAutoFitSpeed(audioDurationMs, slotBudgetMs, elapsedFetchMs, textLen)
        val channelMask = if (wav.channels >= 2) AudioFormat.CHANNEL_OUT_STEREO else AudioFormat.CHANNEL_OUT_MONO
        val minBuf = AudioTrack.getMinBufferSize(wav.sampleRate, channelMask, AudioFormat.ENCODING_PCM_16BIT)
            .coerceAtLeast(16_384)

        setExoVolume(duckPct / 100f)
        withContext(Dispatchers.IO) {
            val attrs = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_ASSISTANCE_ACCESSIBILITY)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build()
            val fmt = AudioFormat.Builder()
                .setSampleRate(wav.sampleRate)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setChannelMask(channelMask)
                .build()
            val track = AudioTrack.Builder()
                .setAudioAttributes(attrs)
                .setAudioFormat(fmt)
                .setBufferSizeInBytes(minBuf)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
            if (track.state != AudioTrack.STATE_INITIALIZED) {
                runCatching { track.release() }
                return@withContext
            }
            activeTrack = track
            runCatching { track.playbackParams = PlaybackParams().setSpeed(speed) }
            track.play()
            var offset = wav.dataOffset
            val end = wav.dataOffset + wav.dataLength
            val chunkSize = 8192
            while (offset < end && generation.get() == gen && !closed && enabled && playing) {
                val len = minOf(chunkSize, end - offset)
                val wrote = track.write(wav.bytes, offset, len)
                if (wrote <= 0) break
                offset += wrote
            }
            if (generation.get() == gen && !closed && enabled && playing) {
                val tailMs = ((minBuf.toLong() * 1000L) /
                    (wav.sampleRate.toLong() * wav.channels.coerceAtLeast(1) * 2L)).coerceIn(80L, 450L)
                delay(tailMs)
            }
            if (activeTrack === track) {
                activeTrack = null
                runCatching {
                    track.stop()
                    track.release()
                }
            }
        }
        restoreVolumeIfLatest(gen)
    }

    private fun edgeCacheKey(edgeVoice: String, prosody: ProsodyParams, text: String): String =
        "edge:$edgeVoice:${prosody.rate}:${prosody.pitch}:${prosody.volume}:$text"

    private fun lookupCachedEdgeMp3(
        profile: DubVoiceProfile,
        prosody: ProsodyParams,
        text: String
    ): ByteArray? {
        val primaryKey = edgeCacheKey(profile.edgeVoice, prosody, text)
        cloudMp3Cache.get(primaryKey)?.let { return it }
        if (profile.fallbackEdgeVoice != profile.edgeVoice) {
            val fbKey = edgeCacheKey(profile.fallbackEdgeVoice, prosody, text)
            cloudMp3Cache.get(fbKey)?.let { return it }
        }
        return null
    }

    private suspend fun synthesizeEdgeWithFallback(
        profile: DubVoiceProfile,
        prosody: ProsodyParams,
        text: String,
        tts: EdgeNeuralTts = edgeTts,
        liveMode: Boolean = true
    ): ByteArray? {
        val now = System.currentTimeMillis()
        val primaryBackoff = neuralVoiceBackoffUntil[profile.edgeVoice] ?: 0L
        val useFallbackFirst = now < primaryBackoff
        val chosenVoice = if (useFallbackFirst) profile.fallbackEdgeVoice else profile.edgeVoice
        val cacheKey = edgeCacheKey(chosenVoice, prosody, text)
        cloudMp3Cache.get(cacheKey)?.let { return it }

        val timeoutMs = when {
            !liveMode -> 3000L
            DubVoiceCatalog.isSlowRegionalVoice(chosenVoice) -> 1800L
            else -> 1650L
        }
        val firstAudio = tts.synthesize(
            shortVoiceName = chosenVoice,
            prosody = prosody,
            text = text,
            timeoutMs = timeoutMs,
            allowRetry = !liveMode
        )
        if (firstAudio != null && firstAudio.isNotEmpty()) {
            neuralFailStreak.remove(chosenVoice)
            cloudMp3Cache.put(cacheKey, firstAudio)
            return firstAudio
        }

        if (!useFallbackFirst && profile.fallbackEdgeVoice != profile.edgeVoice) {
            val streak = (neuralFailStreak[profile.edgeVoice] ?: 0) + 1
            neuralFailStreak[profile.edgeVoice] = streak
            if (streak >= 3) {
                neuralVoiceBackoffUntil[profile.edgeVoice] = System.currentTimeMillis() + NEURAL_BACKOFF_MS
            }
            val fbKey = edgeCacheKey(profile.fallbackEdgeVoice, prosody, text)
            cloudMp3Cache.get(fbKey)?.let { return it }
            val fbAudio = tts.synthesize(
                shortVoiceName = profile.fallbackEdgeVoice,
                prosody = prosody,
                text = text,
                timeoutMs = if (liveMode) 1500L else 2800L,
                allowRetry = !liveMode
            )
            if (fbAudio != null && fbAudio.isNotEmpty()) {
                cloudMp3Cache.put(fbKey, fbAudio)
                return fbAudio
            }
        }
        return null
    }

    private suspend fun speakWithEdgeNeuralTts(
        profile: DubVoiceProfile,
        @Suppress("UNUSED_PARAMETER") styleObj: DubEmotionStyle,
        prosody: ProsodyParams,
        text: String,
        slotBudgetMs: Long,
        cueStartMs: Long,
        gen: Long
    ): Boolean {
        val bytes = synthesizeEdgeWithFallback(profile, prosody, text, tts = edgeTts, liveMode = true) ?: return false
        if (generation.get() != gen || closed || !enabled || !playing) return true

        val elapsedFetchMs = SystemClock.elapsedRealtime() - cueStartMs
        if (elapsedFetchMs > LIVE_STALE_CUE_MS && slotBudgetMs in 1L..2500L) return true

        notifyNeuralModeIfNeeded(profile)
        setExoVolume(duckPct / 100f)
        try {
            playMp3Bytes(bytes, text.length, slotBudgetMs, elapsedFetchMs, gen)
        } finally {
            restoreVolumeIfLatest(gen)
        }
        return true
    }

    private suspend fun fetchCloudTtsMp3(chunk: String): ByteArray? = withContext(Dispatchers.IO) {
        val gttsKey = "gtts:$chunk"
        cloudMp3Cache.get(gttsKey)?.let { return@withContext it }
        val encoded = URLEncoder.encode(chunk, "UTF-8")
        val req = Request.Builder()
            .url("https://translate.google.com/translate_tts?ie=UTF-8&client=tw-ob&tl=vi&q=$encoded")
            .header("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36")
            .build()
        val call = client.newCall(req)
        activeCall = call
        try {
            call.execute().use { resp ->
                if (!resp.isSuccessful) return@withContext null
                val bytes = resp.body?.bytes() ?: return@withContext null
                if (bytes.size <= 256) return@withContext null
                cloudMp3Cache.put(gttsKey, bytes)
                bytes
            }
        } catch (_: Throwable) {
            null
        } finally {
            if (activeCall === call) activeCall = null
        }
    }

    private suspend fun speakWithCloudTts(
        text: String,
        slotBudgetMs: Long,
        cueStartMs: Long,
        gen: Long
    ): Boolean {
        val chunks = splitForCloudTts(text, 180)
        if (chunks.isEmpty()) return false
        val mp3Payloads = ArrayList<ByteArray>(chunks.size)
        for (chunk in chunks) {
            if (generation.get() != gen || closed || !enabled || !playing) return true
            val bytes = fetchCloudTtsMp3(chunk)
            if (bytes == null) {
                cloudOfflineUntilMs = System.currentTimeMillis() + 30_000L
                return false
            }
            mp3Payloads.add(bytes)
        }
        val elapsedFetchMs = SystemClock.elapsedRealtime() - cueStartMs
        if (elapsedFetchMs > LIVE_STALE_CUE_MS && slotBudgetMs in 1L..2500L) return true

        if (modeNotified != "cloud") {
            modeNotified = "cloud"
            onStatusMessage(I18n.aiDubCloudToast)
        }
        setExoVolume(duckPct / 100f)
        try {
            val perChunkBudget = if (slotBudgetMs > 0L) (slotBudgetMs / mp3Payloads.size).coerceAtLeast(1_000L) else 0L
            for ((idx, payload) in mp3Payloads.withIndex()) {
                if (generation.get() != gen || closed || !enabled || !playing) break
                val fetchDelay = if (idx == 0) elapsedFetchMs else 0L
                playMp3Bytes(payload, text.length, perChunkBudget, fetchDelay, gen)
            }
        } finally {
            restoreVolumeIfLatest(gen)
        }
        return true
    }

    private class ByteArrayMediaDataSource(private val data: ByteArray) : MediaDataSource() {
        override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
            if (position < 0L || position >= data.size) return -1
            val pos = position.toInt()
            val count = minOf(size, data.size - pos)
            System.arraycopy(data, pos, buffer, offset, count)
            return count
        }

        override fun getSize(): Long = data.size.toLong()
        override fun close() {}
    }

    private suspend fun playMp3Bytes(
        bytes: ByteArray,
        textLen: Int,
        slotBudgetMs: Long,
        elapsedFetchMs: Long,
        gen: Long,
        ignoreEnabledFlag: Boolean = false
    ) {
        var fallbackTempFile: File? = null
        try {
            suspendCancellableCoroutine<Unit> { cont ->
                mainHandler.post {
                    val activeOk = ignoreEnabledFlag || (enabled && playing)
                    if (generation.get() != gen || closed || !activeOk) {
                        if (cont.isActive) cont.resume(Unit)
                        return@post
                    }
                    stopMediaPlayerOnly()
                    val mp = MediaPlayer()
                    activeMediaPlayer = mp
                    try {
                        mp.setAudioAttributes(
                            AudioAttributes.Builder()
                                .setUsage(AudioAttributes.USAGE_ASSISTANCE_ACCESSIBILITY)
                                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                                .build()
                        )
                        val inMemoryOk = runCatching {
                            mp.setDataSource(ByteArrayMediaDataSource(bytes))
                        }.isSuccess
                        if (!inMemoryOk) {
                            val dir = File(context.cacheDir, "dub_tts").apply { mkdirs() }
                            val tmp = File(dir, "fallback_$gen.mp3")
                            tmp.writeBytes(bytes)
                            fallbackTempFile = tmp
                            mp.setDataSource(tmp.absolutePath)
                        }
                        mp.setOnPreparedListener { ready ->
                            val stillActive = ignoreEnabledFlag || (enabled && playing)
                            if (generation.get() != gen || closed || !stillActive) {
                                stopMediaPlayerOnly()
                                if (cont.isActive) cont.resume(Unit)
                                return@setOnPreparedListener
                            }
                            val fitSpeed = if (ignoreEnabledFlag) {
                                1.0f
                            } else {
                                DubSubtitleTimeline.computeAutoFitSpeed(
                                    audioDurationMs = ready.duration,
                                    slotBudgetMs = slotBudgetMs,
                                    elapsedFetchMs = elapsedFetchMs,
                                    textLength = textLen
                                )
                            }
                            if (kotlin.math.abs(fitSpeed - 1.0f) > 0.02f) {
                                runCatching { ready.playbackParams = PlaybackParams().setSpeed(fitSpeed) }
                            }
                            ready.start()
                        }
                        mp.setOnCompletionListener {
                            if (activeMediaPlayer === mp) stopMediaPlayerOnly()
                            if (cont.isActive) cont.resume(Unit)
                        }
                        mp.setOnErrorListener { _, _, _ ->
                            if (activeMediaPlayer === mp) stopMediaPlayerOnly()
                            if (cont.isActive) cont.resume(Unit)
                            true
                        }
                        mp.prepareAsync()
                    } catch (_: Throwable) {
                        stopMediaPlayerOnly()
                        if (cont.isActive) cont.resume(Unit)
                    }
                    cont.invokeOnCancellation {
                        mainHandler.post { stopMediaPlayerOnly() }
                    }
                }
            }
        } finally {
            fallbackTempFile?.let { runCatching { it.delete() } }
        }
    }

    private fun speakWithAndroidFallback(text: String, gen: Long) {
        if (modeNotified != "android") {
            modeNotified = "android"
            val msg = if (customServerUrl().isNotEmpty()) I18n.aiDubFallbackToast else I18n.aiDubTvOfflineToast
            onStatusMessage(msg)
        }
        ensureAndroidTts { tts ->
            if (generation.get() != gen || closed || !enabled || !playing) return@ensureAndroidTts
            setExoVolume(duckPct / 100f)
            tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(utteranceId: String?) {}
                override fun onDone(utteranceId: String?) = restoreVolumeIfLatest(gen)
                @Deprecated("Deprecated in Java")
                override fun onError(utteranceId: String?) = restoreVolumeIfLatest(gen)
            })
            val rate = if (text.length > 80) 1.24f else 1.12f
            tts.setSpeechRate(rate)
            tts.speak(text, TextToSpeech.QUEUE_FLUSH, null, "dub_$gen")
        }
    }

    private fun ensureAndroidTts(onReady: (TextToSpeech) -> Unit) {
        val existing = androidTts
        if (existing != null && androidTtsReady) {
            onReady(existing)
            return
        }
        pendingTtsAction = onReady
        if (ttsInitializing) return
        ttsInitializing = true
        mainHandler.post {
            if (closed) {
                ttsInitializing = false
                return@post
            }
            var created: TextToSpeech? = null
            created = TextToSpeech(context.applicationContext) { status ->
                ttsInitializing = false
                val inst = created
                val avail = if (status == TextToSpeech.SUCCESS && inst != null) {
                    inst.isLanguageAvailable(Locale("vi", "VN"))
                } else {
                    TextToSpeech.LANG_NOT_SUPPORTED
                }
                if (status == TextToSpeech.SUCCESS && inst != null && avail >= TextToSpeech.LANG_AVAILABLE && !closed) {
                    inst.language = Locale("vi", "VN")
                    androidTtsReady = true
                    val action = pendingTtsAction
                    pendingTtsAction = null
                    action?.invoke(inst)
                } else {
                    runCatching { inst?.shutdown() }
                    androidTts = null
                    androidTtsReady = false
                }
            }
            androidTts = created
        }
    }

    data class WavPcm(
        val bytes: ByteArray,
        val dataOffset: Int,
        val dataLength: Int,
        val sampleRate: Int,
        val channels: Int,
        val bitsPerSample: Int
    )

    companion object {
        private const val TAG = "dxbi-dub"
        const val PREFS_NAME = "justin_prefs"
        const val KEY_ENABLED = "ai_dub_enabled"
        const val KEY_VOICE = "ai_dub_voice"
        const val KEY_STYLE = "ai_dub_style"
        const val KEY_DUCK_PCT = "ai_dub_duck_pct"
        const val KEY_SERVER_URL = "ai_dub_server_url"
        const val DEFAULT_VOICE = DubVoiceCatalog.DEFAULT_VOICE_ID
        const val DEFAULT_STYLE = DubVoiceCatalog.DEFAULT_STYLE_ID
        const val DEFAULT_DUCK_PCT = 35
        private const val LAN_OFFLINE_BACKOFF_MS = 10L * 60 * 1_000L
        private const val NEURAL_BACKOFF_MS = 10L * 60 * 1_000L
        private const val PREFETCH_WORKER_COUNT = 4
        private const val NATIVE_PREFETCH_MIN_LEAD_MS = 6_000L
        private const val PREFETCH_NATIVE_BACKOFF_MS = 3L * 60 * 1_000L
        private const val LIVE_STALE_CUE_MS = 2_100L
        private const val UDP_DISCOVER_PORT = 8766

        data class PrefetchVoicePlan(
            val edgeVoice: String,
            val timeoutMs: Long,
            val allowNativeFallback: Boolean
        )

        fun choosePrefetchVoicePlan(
            profile: DubVoiceProfile,
            leadTimeMs: Long,
            nativePrefetchBackedOff: Boolean
        ): PrefetchVoicePlan {
            if (!DubVoiceCatalog.isSlowRegionalVoice(profile.edgeVoice)) {
                return PrefetchVoicePlan(profile.edgeVoice, 6_000L, allowNativeFallback = true)
            }
            return if (leadTimeMs >= NATIVE_PREFETCH_MIN_LEAD_MS && !nativePrefetchBackedOff) {
                PrefetchVoicePlan(profile.edgeVoice, 14_500L, allowNativeFallback = true)
            } else {
                PrefetchVoicePlan(profile.fallbackEdgeVoice, 3_500L, allowNativeFallback = false)
            }
        }

        fun splitForCloudTts(text: String, maxChars: Int = 180): List<String> {
            val clean = text.trim()
            if (clean.isEmpty()) return emptyList()
            if (clean.length <= maxChars) return listOf(clean)
            val out = ArrayList<String>()
            var pos = 0
            while (pos < clean.length) {
                val rem = clean.length - pos
                if (rem <= maxChars) {
                    out.add(clean.substring(pos).trim())
                    break
                }
                val end = pos + maxChars
                val slice = clean.substring(pos, end)
                val splitAt = listOf(
                    slice.lastIndexOf('.'),
                    slice.lastIndexOf('!'),
                    slice.lastIndexOf('?'),
                    slice.lastIndexOf('…'),
                    slice.lastIndexOf(','),
                    slice.lastIndexOf(' ')
                ).firstOrNull { it >= maxChars / 3 }
                val cut = if (splitAt != null) pos + splitAt + 1 else end
                val part = clean.substring(pos, cut).trim()
                if (part.isNotEmpty()) out.add(part)
                pos = cut
                while (pos < clean.length && clean[pos].isWhitespace()) pos++
            }
            return out
        }

        val CURATED_VOICES = listOf(
            "Hải Đăng",
            "Mai Anh",
            "Thiện Minh",
            "Thùy Dung",
            "Ngọc Huyền",
            "Quang Sơn",
            "Ngọc Trân",
            "Thái Sơn",
            "Mỹ Duyên",
            "Adam"
        )

        fun cleanForSpeech(raw: String): String {
            var s = raw
                .replace(Regex("\\{\\\\[^}]*\\}"), " ")
                .replace(Regex("<[^>]+>"), " ")
                .replace(Regex("\\[[^\\]]{1,40}\\]"), " ")
                .replace(Regex("\\([^)]{1,40}\\)"), " ")
                .replace(Regex("(?m)^\\s*[-–—]\\s*"), " ")
                .replace(Regex("\\s+"), " ")
                .trim()
            if (s.none { it.isLetterOrDigit() }) return ""
            return s
        }

        fun parseWavPcm(bytes: ByteArray): WavPcm? {
            if (bytes.size < 44) return null
            if (bytes[0] != 'R'.code.toByte() || bytes[1] != 'I'.code.toByte() ||
                bytes[2] != 'F'.code.toByte() || bytes[3] != 'F'.code.toByte()
            ) return null
            if (bytes[8] != 'W'.code.toByte() || bytes[9] != 'A'.code.toByte() ||
                bytes[10] != 'V'.code.toByte() || bytes[11] != 'E'.code.toByte()
            ) return null

            val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            var pos = 12
            var channels = 0
            var sampleRate = 0
            var bitsPerSample = 0
            var dataOffset = -1
            var dataLength = 0

            while (pos + 8 <= bytes.size) {
                val id0 = bytes[pos].toInt().toChar()
                val id1 = bytes[pos + 1].toInt().toChar()
                val id2 = bytes[pos + 2].toInt().toChar()
                val id3 = bytes[pos + 3].toInt().toChar()
                val chunkId = "$id0$id1$id2$id3"
                val chunkSize = buf.getInt(pos + 4)
                val bodyPos = pos + 8
                if (chunkSize < 0 || bodyPos > bytes.size) break
                val safeSize = chunkSize.coerceAtMost(bytes.size - bodyPos)

                if (chunkId == "fmt " && safeSize >= 16) {
                    channels = buf.getShort(bodyPos + 2).toInt() and 0xFFFF
                    sampleRate = buf.getInt(bodyPos + 4)
                    bitsPerSample = buf.getShort(bodyPos + 14).toInt() and 0xFFFF
                } else if (chunkId == "data") {
                    dataOffset = bodyPos
                    dataLength = safeSize
                    break
                }
                val padded = chunkSize + (chunkSize and 1)
                pos = bodyPos + padded
            }
            if (channels <= 0 || sampleRate <= 0 || bitsPerSample <= 0 || dataOffset < 0 || dataLength <= 0) {
                return null
            }
            return WavPcm(bytes, dataOffset, dataLength, sampleRate, channels, bitsPerSample)
        }

        fun discoverLanServer(timeoutMs: Int = 700): String? {
            var socket: DatagramSocket? = null
            return try {
                socket = DatagramSocket()
                socket.broadcast = true
                socket.soTimeout = timeoutMs
                val reqBytes = "JUSTIN_VIENEU_DISCOVER".toByteArray(Charsets.UTF_8)
                val packet = DatagramPacket(
                    reqBytes,
                    reqBytes.size,
                    InetAddress.getByName("255.255.255.255"),
                    UDP_DISCOVER_PORT
                )
                socket.send(packet)
                val buf = ByteArray(256)
                val resp = DatagramPacket(buf, buf.size)
                socket.receive(resp)
                val msg = String(resp.data, 0, resp.length, Charsets.UTF_8)
                if (!msg.startsWith("JUSTIN_VIENEU_OK|")) return null
                val port = msg.split("|").getOrNull(1)?.toIntOrNull() ?: return null
                val ip = resp.address?.hostAddress ?: return null
                "http://$ip:$port"
            } catch (_: Throwable) {
                null
            } finally {
                runCatching { socket?.close() }
            }
        }
    }
}
