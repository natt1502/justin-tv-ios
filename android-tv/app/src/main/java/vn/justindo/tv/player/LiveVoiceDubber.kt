package vn.justindo.tv.player

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.MediaPlayer
import android.media.PlaybackParams
import android.os.Handler
import android.os.Looper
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
    private val onStatusMessage: (String) -> Unit = {}
) {
    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val generation = AtomicLong(0L)
    private val client = OkHttpClient.Builder()
        .connectTimeout(2000L, TimeUnit.MILLISECONDS)
        .readTimeout(4500L, TimeUnit.MILLISECONDS)
        .writeTimeout(2000L, TimeUnit.MILLISECONDS)
        .dns(DohOkHttpDns())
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
    private val neuralVoiceBackoffUntil = ConcurrentHashMap<String, Long>()
    private val neuralFailStreak = ConcurrentHashMap<String, Int>()
    @Volatile private var closed = false
    @Volatile private var playing = true
    @Volatile private var discoveredBaseUrl: String? = null
    @Volatile private var lanOfflineUntilMs: Long = 0L
    @Volatile private var cloudOfflineUntilMs: Long = 0L
    @Volatile private var activeCall: Call? = null
    @Volatile private var activeTrack: AudioTrack? = null
    @Volatile private var activeMediaPlayer: MediaPlayer? = null
    private val cloudMp3Cache = LruCache<String, ByteArray>(128)
    private var activeJob: Job? = null
    private var lastSpokenText = ""
    private var lastSpokenAtMs = 0L
    private var modeNotified = ""

    @Volatile private var androidTts: TextToSpeech? = null
    @Volatile private var androidTtsReady = false
    @Volatile private var ttsInitializing = false
    @Volatile private var pendingTtsAction: ((TextToSpeech) -> Unit)? = null

    fun resetLanBackoff() {
        lanOfflineUntilMs = 0L
        discoveredBaseUrl = null
        modeNotified = ""
    }

    fun setEnabled(on: Boolean) {
        if (enabled == on) return
        enabled = on
        prefs.edit().putBoolean(KEY_ENABLED, on).apply()
        if (!on) {
            stopCurrentSpeech()
        } else {
            modeNotified = ""
            onStatusMessage(I18n.aiDubActiveToast(DubVoiceCatalog.resolveVoice(voice).shortName))
        }
    }

    fun setVoice(newVoice: String) {
        val resolved = DubVoiceCatalog.resolveVoice(newVoice)
        voice = resolved.id
        prefs.edit().putString(KEY_VOICE, resolved.id).apply()
        neuralVoiceBackoffUntil.clear()
        neuralFailStreak.clear()
        modeNotified = ""
        if (enabled) {
            stopCurrentSpeech()
            onStatusMessage(I18n.aiDubActiveToast(resolved.shortName))
        }
    }

    fun setStyle(newStyle: String) {
        val resolved = DubVoiceCatalog.resolveStyle(newStyle)
        style = resolved.id
        prefs.edit().putString(KEY_STYLE, resolved.id).apply()
        modeNotified = ""
        if (enabled) {
            stopCurrentSpeech()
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
                val bytes = synthesizeEdgeWithFallback(profile, prosody, clean)
                    ?: fetchCloudTtsMp3(clean)
                if (bytes != null && generation.get() == gen && !closed) {
                    val cacheDir = File(context.cacheDir, "dub_tts").apply { mkdirs() }
                    val tmp = File(cacheDir, "preview_$gen.mp3")
                    if (runCatching { tmp.writeBytes(bytes) }.isSuccess) {
                        ok = true
                        try {
                            playMp3File(tmp, speed = 1.0f, gen = gen, ignoreEnabledFlag = true)
                        } finally {
                            runCatching { tmp.delete() }
                        }
                    }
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
        if (!isPlaying) stopCurrentSpeech()
    }

    fun onSeek() {
        lastSpokenText = ""
        stopCurrentSpeech()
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

        val gen = generation.incrementAndGet()
        activeJob?.cancel()
        activeCall?.cancel()
        stopAudioTrackOnly()

        activeJob = scope.launch {
            try {
                // Tier 1: VieNeu-TTS LAN (when configured or discovered on LAN)
                val profile = DubVoiceCatalog.resolveVoice(voice)
                val baseUrl = if (System.currentTimeMillis() >= lanOfflineUntilMs) resolveServerUrl() else null
                val pcm = if (baseUrl != null) {
                    val fetched = fetchLanWav(baseUrl, text, profile.vieneuVoice)
                    if (fetched == null && generation.get() == gen) {
                        lanOfflineUntilMs = System.currentTimeMillis() + LAN_OFFLINE_BACKOFF_MS
                    }
                    fetched
                } else {
                    if (baseUrl == null && System.currentTimeMillis() >= lanOfflineUntilMs) {
                        lanOfflineUntilMs = System.currentTimeMillis() + LAN_OFFLINE_BACKOFF_MS
                    }
                    null
                }

                if (generation.get() != gen || closed || !enabled || !playing) return@launch
                if (pcm != null) {
                    playPcmWithDucking(pcm, text.length, gen)
                    return@launch
                }

                // Tier 2: Microsoft Edge Neural TTS (24kHz expressive SSML MP3 on TV)
                if (speakWithEdgeNeuralTts(profile, text, gen)) return@launch

                // Tier 3: Emergency Cloud TTS MP3 fallback
                if (System.currentTimeMillis() >= cloudOfflineUntilMs) {
                    if (speakWithCloudTts(text, gen)) return@launch
                }

                // Tier 3: Android TextToSpeech fallback
                if (generation.get() == gen && !closed && enabled && playing) {
                    speakWithAndroidFallback(text, gen)
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                Log.w(TAG, "Dubbing failed: ${t.message}")
                restoreVolumeIfLatest(gen)
            }
        }
    }

    fun release() {
        closed = true
        enabled = false
        stopCurrentSpeech()
        edgeTts.close()
        mainHandler.removeCallbacksAndMessages(null)
        runCatching {
            androidTts?.stop()
            androidTts?.shutdown()
        }
        androidTts = null
        androidTtsReady = false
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

    private suspend fun resolveServerUrl(): String? {
        val custom = prefs.getString(KEY_SERVER_URL, "")?.trim().orEmpty()
        if (custom.isNotEmpty()) return custom.trimEnd('/')
        discoveredBaseUrl?.let { return it }
        val found = withContext(Dispatchers.IO) { discoverLanServer(550) }
        if (found != null) {
            discoveredBaseUrl = found
            return found
        }
        return null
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

    private suspend fun playPcmWithDucking(wav: WavPcm, textLen: Int, gen: Long) {
        if (wav.bitsPerSample != 16 || wav.dataLength <= 0) return
        val speed = when {
            textLen > 110 -> 1.25f
            textLen > 65 -> 1.18f
            else -> 1.05f
        }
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

    private suspend fun synthesizeEdgeWithFallback(
        profile: DubVoiceProfile,
        prosody: ProsodyParams,
        text: String
    ): ByteArray? {
        val now = System.currentTimeMillis()
        val primaryBackoff = neuralVoiceBackoffUntil[profile.edgeVoice] ?: 0L
        val useFallbackFirst = now < primaryBackoff
        val chosenVoice = if (useFallbackFirst) profile.fallbackEdgeVoice else profile.edgeVoice
        val cacheKey = "edge:$chosenVoice:${prosody.rate}:${prosody.pitch}:${prosody.volume}:$text"
        cloudMp3Cache.get(cacheKey)?.let { return it }

        val firstAudio = edgeTts.synthesize(chosenVoice, prosody, text)
        if (firstAudio != null && firstAudio.isNotEmpty()) {
            neuralFailStreak.remove(chosenVoice)
            cloudMp3Cache.put(cacheKey, firstAudio)
            return firstAudio
        }

        if (!useFallbackFirst && profile.fallbackEdgeVoice != profile.edgeVoice) {
            val streak = (neuralFailStreak[profile.edgeVoice] ?: 0) + 1
            neuralFailStreak[profile.edgeVoice] = streak
            if (streak >= 2) {
                neuralVoiceBackoffUntil[profile.edgeVoice] = System.currentTimeMillis() + 45_000L
            }
            val fbKey = "edge:${profile.fallbackEdgeVoice}:${prosody.rate}:${prosody.pitch}:${prosody.volume}:$text"
            cloudMp3Cache.get(fbKey)?.let { return it }
            val fbAudio = edgeTts.synthesize(profile.fallbackEdgeVoice, prosody, text)
            if (fbAudio != null && fbAudio.isNotEmpty()) {
                cloudMp3Cache.put(fbKey, fbAudio)
                return fbAudio
            }
        }
        return null
    }

    private suspend fun speakWithEdgeNeuralTts(profile: DubVoiceProfile, text: String, gen: Long): Boolean {
        val styleObj = DubVoiceCatalog.resolveStyle(style)
        val prosody = DubVoiceCatalog.computeProsody(profile, styleObj, text)
        val bytes = synthesizeEdgeWithFallback(profile, prosody, text) ?: return false
        if (generation.get() != gen || closed || !enabled || !playing) return true

        val cacheDir = File(context.cacheDir, "dub_tts").apply { mkdirs() }
        val tmp = File(cacheDir, "edge_$gen.mp3")
        if (runCatching { tmp.writeBytes(bytes) }.isFailure) return false

        val modeKey = "neural:${profile.id}"
        if (modeNotified != modeKey) {
            modeNotified = modeKey
            onStatusMessage(I18n.aiDubNeuralToast(profile.shortName))
        }
        setExoVolume(duckPct / 100f)
        try {
            playMp3File(tmp, speed = 1.0f, gen = gen)
        } finally {
            runCatching { tmp.delete() }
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
                cloudMp3Cache.put("gtts:$chunk", bytes)
                bytes
            }
        } catch (_: Throwable) {
            null
        } finally {
            if (activeCall === call) activeCall = null
        }
    }

    private suspend fun speakWithCloudTts(text: String, gen: Long): Boolean {
        val chunks = splitForCloudTts(text, 180)
        if (chunks.isEmpty()) return false
        val speed = when {
            text.length > 110 -> 1.24f
            text.length > 65 -> 1.16f
            else -> 1.08f
        }
        val mp3Files = ArrayList<File>(chunks.size)
        val cacheDir = File(context.cacheDir, "dub_tts").apply { mkdirs() }
        for ((idx, chunk) in chunks.withIndex()) {
            if (generation.get() != gen || closed || !enabled || !playing) return true
            val bytes = fetchCloudTtsMp3(chunk)
            if (bytes == null) {
                cloudOfflineUntilMs = System.currentTimeMillis() + 30_000L
                return false
            }
            val tmp = File(cacheDir, "c_${gen}_$idx.mp3")
            runCatching { tmp.writeBytes(bytes) }.onFailure { return false }
            mp3Files.add(tmp)
        }
        if (modeNotified != "cloud") {
            modeNotified = "cloud"
            onStatusMessage(I18n.aiDubCloudToast)
        }
        setExoVolume(duckPct / 100f)
        try {
            for (file in mp3Files) {
                if (generation.get() != gen || closed || !enabled || !playing) break
                playMp3File(file, speed, gen)
            }
        } finally {
            mp3Files.forEach { runCatching { it.delete() } }
            restoreVolumeIfLatest(gen)
        }
        return true
    }

    private suspend fun playMp3File(
        file: File,
        speed: Float,
        gen: Long,
        ignoreEnabledFlag: Boolean = false
    ) =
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
                    mp.setDataSource(file.absolutePath)
                    mp.setOnPreparedListener { ready ->
                        val stillActive = ignoreEnabledFlag || (enabled && playing)
                        if (generation.get() != gen || closed || !stillActive) {
                            stopMediaPlayerOnly()
                            if (cont.isActive) cont.resume(Unit)
                            return@setOnPreparedListener
                        }
                        if (kotlin.math.abs(speed - 1.0f) > 0.02f) {
                            runCatching { ready.playbackParams = PlaybackParams().setSpeed(speed) }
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

    private fun speakWithAndroidFallback(text: String, gen: Long) {
        if (modeNotified != "android") {
            modeNotified = "android"
            onStatusMessage(I18n.aiDubFallbackToast)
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
            val rate = if (text.length > 80) 1.18f else 1.05f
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
        private const val LAN_OFFLINE_BACKOFF_MS = 60_000L
        private const val UDP_DISCOVER_PORT = 8766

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
