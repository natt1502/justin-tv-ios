package vn.justindo.tv.player

import android.graphics.Color
import android.os.Handler
import android.os.Looper
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.text.style.RelativeSizeSpan
import android.util.Log
import android.util.LruCache
import androidx.annotation.OptIn
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.text.Cue
import androidx.media3.common.text.CueGroup
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.text.TextOutput
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import vn.justindo.tv.core.JustinCore
import vn.justindo.tv.core.SubtitleStylePrefs
import java.util.concurrent.atomic.AtomicLong

/**
 * Bộ dịch phụ đề AI thời gian thực gắn trực tiếp vào luồng TextOutput của ExoPlayer:
 * - Dịch được CẢ phụ đề nhúng trong file MKV/MP4 (SRT/ASS/WebVTT) lẫn phụ đề rời .srt.
 * - Giữ nguyên mốc thời gian 0ms của phụ đề gốc, không cần tải lại luồng video.
 * - Chống nháy tiếng gốc 350ms + chống ghi đè lệch nhịp bằng bộ đếm generation đơn điệu.
 */
@OptIn(UnstableApi::class)
class LiveSubtitleTranslator(
    private val downstream: TextOutput,
    private val scope: CoroutineScope,
    private val targetLangProvider: () -> String,
    private val sourceLangProvider: () -> String? = { null },
    private val offlineEnabledProvider: () -> Boolean = { false },
    private val offlineTranslator: OfflineSubtitleTranslator? = null,
    private val styleProvider: () -> SubtitleStylePrefs = { SubtitleStylePrefs.DEFAULT },
    private val onFirstTranslated: (() -> Unit)? = null,
    private val onFinalCues: ((CueGroup) -> Unit)? = null,
    private val positionProvider: (() -> Long)? = null,
    private val aiConfigProvider: () -> JustinCore.AiSubConfig? = { null }
) : TextOutput {

    @Volatile
    var enabled: Boolean = false
        private set

    @Volatile
    var bilingual: Boolean = false
        private set

    @Volatile
    private var previewActive: Boolean = false
    @Volatile
    private var previewTranslated: String = ""
    @Volatile
    private var previewOriginal: String = ""

    private val mainHandler = Handler(Looper.getMainLooper())
    private val generation = AtomicLong(0L)
    private val memCache = LruCache<String, String>(4096)
    private var activeJob: Job? = null
    private var batchPrefetchJob: Job? = null
    private val batchPrefetchMutex = Mutex()
    private var externalTickerJob: Job? = null
    @Volatile private var externalBilingualCues: List<TimedDubCue> = emptyList()
    private var lastExternalCueKey: String = ""
    @Volatile private var timelineCues: List<TimedDubCue> = emptyList()
    @Volatile private var playing: Boolean = true
    private var lastOriginal: CueGroup? = null
    private var notifiedFirst = false

    fun setEnabled(on: Boolean) {
        if (enabled == on) return
        enabled = on
        if (on) {
            startBatchPrefetchLoop()
            if (externalBilingualCues.isNotEmpty() && playing) startExternalTicker()
        } else {
            batchPrefetchJob?.cancel()
            batchPrefetchJob = null
            externalTickerJob?.cancel()
            externalTickerJob = null
        }
        refreshCurrentCues()
    }

    fun setTimeline(cues: List<TimedDubCue>) {
        timelineCues = cues
        if (enabled && playing && cues.isNotEmpty()) {
            startBatchPrefetchLoop()
        } else {
            batchPrefetchJob?.cancel()
            batchPrefetchJob = null
        }
    }

    fun onPlaybackStateChanged(isPlaying: Boolean) {
        playing = isPlaying
        if (!isPlaying) {
            batchPrefetchJob?.cancel()
            batchPrefetchJob = null
            externalTickerJob?.cancel()
            externalTickerJob = null
        } else if (enabled) {
            if (timelineCues.isNotEmpty()) startBatchPrefetchLoop()
            if (externalBilingualCues.isNotEmpty()) startExternalTicker()
        }
    }

    fun onSeek() {
        if (enabled && playing && timelineCues.isNotEmpty()) {
            startBatchPrefetchLoop()
        }
        if (externalBilingualCues.isNotEmpty()) {
            lastExternalCueKey = "__seek__"
            if (enabled && playing) startExternalTicker()
        }
    }

    fun setBilingual(on: Boolean) {
        if (bilingual == on) return
        bilingual = on
        if (!on && externalBilingualCues.isNotEmpty()) {
            clearExternalBilingualCues()
        }
        refreshCurrentCues()
    }

    fun setExternalBilingualCues(cues: List<TimedDubCue>) {
        externalBilingualCues = cues
        lastExternalCueKey = ""
        setTimeline(cues)
        if (cues.isEmpty()) {
            externalTickerJob?.cancel()
            externalTickerJob = null
            mainHandler.post { downstream.onCues(CueGroup(emptyList(), 0L)) }
            return
        }
        if (enabled && playing) {
            startExternalTicker()
        }
    }

    fun clearExternalBilingualCues() {
        val had = externalBilingualCues.isNotEmpty()
        externalBilingualCues = emptyList()
        lastExternalCueKey = ""
        externalTickerJob?.cancel()
        externalTickerJob = null
        if (had) {
            mainHandler.post { downstream.onCues(CueGroup(emptyList(), 0L)) }
        }
    }

    private fun startExternalTicker() {
        externalTickerJob?.cancel()
        val posFn = positionProvider ?: return
        externalTickerJob = scope.launch(Dispatchers.Main) {
            while (enabled && externalBilingualCues.isNotEmpty()) {
                val posMs = posFn.invoke()
                if (posMs >= 0L) {
                    val active = externalBilingualCues.filter { posMs >= it.startMs && posMs <= it.endMs }
                    val joined = active.joinToString("\n") { it.text.trim() }.trim()
                    if (joined != lastExternalCueKey) {
                        lastExternalCueKey = joined
                        if (joined.isEmpty()) {
                            renderCueGroup(CueGroup(emptyList(), posMs * 1000L))
                        } else {
                            renderCueGroup(
                                CueGroup(
                                    listOf(Cue.Builder().setText(joined).build()),
                                    posMs * 1000L
                                )
                            )
                        }
                    }
                }
                delay(120L)
            }
        }
    }

    fun setPreviewMode(active: Boolean, sampleTranslated: String = "", sampleOriginal: String = "") {
        previewActive = active
        if (sampleTranslated.isNotBlank()) previewTranslated = sampleTranslated
        if (sampleOriginal.isNotBlank()) previewOriginal = sampleOriginal
        mainHandler.post {
            val orig = lastOriginal
            val hasRealCues = orig != null && orig.cues.any { !it.text.isNullOrBlank() }
            if (active) {
                if (hasRealCues) {
                    onCues(orig!!)
                } else {
                    emitGhostPreview()
                }
            } else {
                if (hasRealCues) {
                    onCues(orig!!)
                } else {
                    downstream.onCues(CueGroup(emptyList(), 0L))
                }
            }
        }
    }

    fun refreshCurrentCues() {
        mainHandler.post {
            val orig = lastOriginal
            val hasRealCues = orig != null && orig.cues.any { !it.text.isNullOrBlank() }
            if (hasRealCues) {
                onCues(orig!!)
            } else if (previewActive) {
                emitGhostPreview()
            }
        }
    }

    private fun emitGhostPreview() {
        val sampleVi = previewTranslated.ifBlank { return }
        val style = styleProvider()
        val txt = formatDisplayText(sampleVi, previewOriginal, bilingual, style)
        val baseCue = Cue.Builder().setText(txt).build()
        val anchored = applyPositionAnchor(baseCue, style)
        downstream.onCues(CueGroup(listOf(anchored), 0L))
    }

    fun release() {
        enabled = false
        externalBilingualCues = emptyList()
        externalTickerJob?.cancel()
        externalTickerJob = null
        batchPrefetchJob?.cancel()
        batchPrefetchJob = null
        activeJob?.cancel()
        activeJob = null
        generation.incrementAndGet()
        mainHandler.removeCallbacksAndMessages(null)
        offlineTranslator?.close()
        memCache.evictAll()
    }

    suspend fun prefetchBatchForCues(
        cues: List<TimedDubCue>,
        targetLang: String = targetLangProvider()
    ) {
        if (cues.isEmpty()) return
        batchPrefetchMutex.withLock {
            val seen = HashSet<String>(16)
            val candidates = ArrayList<String>(12)
            for (cue in cues) {
                val raw = stripAssTags(cue.text).trim()
                if (raw.isEmpty() || !seen.add(raw)) continue
                if (memCache.get("$targetLang|$raw") != null) continue
                candidates.add(raw)
                if (candidates.size >= 12) break
            }
            if (candidates.isEmpty()) return

            val missing = ArrayList<String>(candidates.size)
            val useOffline = offlineEnabledProvider() &&
                offlineTranslator != null &&
                OfflineSubtitleTranslator.normalizeLangCode(sourceLangProvider()) != null
            for (raw in candidates) {
                if (memCache.get("$targetLang|$raw") != null) continue
                if (useOffline) {
                    val offlineText = offlineTranslator?.translate(raw, sourceLangProvider(), targetLang)
                    if (!offlineText.isNullOrBlank()) {
                        memCache.put("$targetLang|$raw", offlineText)
                        continue
                    }
                }
                missing.add(raw)
            }
            if (missing.isEmpty()) return

            val results = withTimeoutOrNull(BATCH_TIMEOUT_MS) {
                try {
                    JustinCore.translateCueBatch(missing, targetLang, aiConfigProvider())
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Throwable) {
                    null
                }
            } ?: return

            for ((idx, pair) in results.withIndex()) {
                if (idx >= missing.size) break
                val tr = pair.first.trim()
                if (tr.isNotEmpty()) {
                    memCache.put("$targetLang|${missing[idx]}", tr)
                }
            }
        }
    }

    private fun startBatchPrefetchLoop() {
        batchPrefetchJob?.cancel()
        val posFn = positionProvider
        if (!enabled || !playing || timelineCues.isEmpty() || posFn == null) {
            batchPrefetchJob = null
            return
        }
        batchPrefetchJob = scope.launch(Dispatchers.IO) {
            while (enabled && playing) {
                val cues = timelineCues
                if (cues.isEmpty()) break
                val posMs = withContext(Dispatchers.Main) { posFn.invoke() }
                if (posMs >= 0L) {
                    val upcoming = DubSubtitleTimeline.findUpcomingCues(
                        cues = cues,
                        positionMs = posMs,
                        lookaheadMs = 60_000L,
                        maxCount = 16
                    )
                    if (upcoming.isNotEmpty()) {
                        prefetchBatchForCues(upcoming)
                    }
                }
                delay(600L)
            }
        }
    }

    suspend fun translateLineForLookahead(
        rawText: String,
        targetLang: String = targetLangProvider()
    ): String? {
        val raw = stripAssTags(rawText).trim()
        if (raw.isEmpty()) return null
        val cacheKey = "$targetLang|$raw"
        memCache.get(cacheKey)?.let { return it }
        val offlineText = if (offlineEnabledProvider() && offlineTranslator != null) {
            offlineTranslator.translate(raw, sourceLangProvider(), targetLang)
        } else null
        if (!offlineText.isNullOrBlank()) {
            memCache.put(cacheKey, offlineText)
            return offlineText
        }
        val tr = withTimeoutOrNull(CUE_TIMEOUT_MS) {
            try {
                JustinCore.translateCue(raw, targetLang).first
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                null
            }
        }
        if (!tr.isNullOrBlank()) {
            memCache.put(cacheKey, tr)
            return tr
        }
        return null
    }

    override fun onCues(cueGroup: CueGroup) {
        if (externalBilingualCues.isNotEmpty()) {
            return
        }
        renderCueGroup(cueGroup)
    }

    private fun renderCueGroup(cueGroup: CueGroup) {
        lastOriginal = cueGroup
        val gen = generation.incrementAndGet()
        activeJob?.cancel()

        val hasText = cueGroup.cues.any { !it.text.isNullOrBlank() }
        if (cueGroup.cues.isEmpty() || !hasText) {
            if (previewActive && previewTranslated.isNotBlank()) {
                emitGhostPreview()
            } else {
                downstream.onCues(cueGroup)
            }
            onFinalCues?.invoke(cueGroup)
            return
        }

        val style = styleProvider()
        if (!enabled) {
            val anchored = cueGroup.cues.map { applyPositionAnchor(it, style) }
            downstream.onCues(CueGroup(anchored, cueGroup.presentationTimeUs))
            onFinalCues?.invoke(cueGroup)
            return
        }

        val targetLang = targetLangProvider()
        val showBilingual = bilingual
        val cachedPair = tryBuildFromCache(cueGroup.cues, targetLang, showBilingual, style)
        if (cachedPair != null) {
            val outGroup = CueGroup(cachedPair.first, cueGroup.presentationTimeUs)
            val speechGroup = CueGroup(cachedPair.second, cueGroup.presentationTimeUs)
            downstream.onCues(outGroup)
            onFinalCues?.invoke(speechGroup)
            return
        }

        activeJob = scope.launch {
            val fallbackJob = launch {
                delay(HOLD_BEFORE_ORIGINAL_MS)
                if (generation.get() == gen && enabled) {
                    val anchoredOrig = cueGroup.cues.map { applyPositionAnchor(it, styleProvider()) }
                    downstream.onCues(CueGroup(anchoredOrig, cueGroup.presentationTimeUs))
                }
            }

            var anyChanged = false
            var logSample: Pair<String, String>? = null
            val curStyle = styleProvider()
            val translatedItems = coroutineScope {
                cueGroup.cues.map { cue ->
                    async {
                        val raw = stripAssTags(cue.text?.toString().orEmpty()).trim()
                        if (raw.isEmpty()) {
                            val anc = applyPositionAnchor(cue, curStyle)
                            return@async Triple(anc to cue, false, null as Pair<String, String>?)
                        }
                        val cacheKey = "$targetLang|$raw"
                        val cached = memCache.get(cacheKey)
                        if (cached != null) {
                            val changed = cached != raw
                            val disp = applyPositionAnchor(
                                cue.buildUpon().setText(formatDisplayText(cached, raw, showBilingual, curStyle)).build(),
                                curStyle
                            )
                            val spk = cue.buildUpon().setText(cached).build()
                            return@async Triple(
                                disp to spk,
                                changed,
                                if (changed) raw to cached else null
                            )
                        }
                        val offlineText = if (offlineEnabledProvider() && offlineTranslator != null) {
                            offlineTranslator.translate(raw, sourceLangProvider(), targetLang)
                        } else null
                        if (offlineText != null) {
                            memCache.put(cacheKey, offlineText)
                            val changed = offlineText != raw
                            val disp = applyPositionAnchor(
                                cue.buildUpon().setText(formatDisplayText(offlineText, raw, showBilingual, curStyle)).build(),
                                curStyle
                            )
                            val spk = cue.buildUpon().setText(offlineText).build()
                            return@async Triple(
                                disp to spk,
                                changed,
                                if (changed) raw to offlineText else null
                            )
                        }
                        val tr = withTimeoutOrNull(CUE_TIMEOUT_MS) {
                            try {
                                JustinCore.translateCue(raw, targetLang)
                            } catch (ce: CancellationException) {
                                throw ce
                            } catch (_: Throwable) {
                                null
                            }
                        }
                        if (tr != null && tr.first.isNotBlank()) {
                            memCache.put(cacheKey, tr.first)
                            val disp = applyPositionAnchor(
                                cue.buildUpon().setText(formatDisplayText(tr.first, raw, showBilingual, curStyle)).build(),
                                curStyle
                            )
                            val spk = cue.buildUpon().setText(tr.first).build()
                            Triple(
                                disp to spk,
                                tr.second,
                                if (tr.second) raw to tr.first else null
                            )
                        } else {
                            val speechFallback = cue.buildUpon().setText("").build()
                            Triple(applyPositionAnchor(cue, curStyle) to speechFallback, false, null)
                        }
                    }
                }.awaitAll()
            }
            val outCues = ArrayList<Cue>(translatedItems.size)
            val speechCues = ArrayList<Cue>(translatedItems.size)
            for ((cuePair, changed, sample) in translatedItems) {
                outCues.add(cuePair.first)
                speechCues.add(cuePair.second)
                if (changed) {
                    anyChanged = true
                    if (logSample == null && sample != null) logSample = sample
                }
            }

            fallbackJob.cancel()
            if (generation.get() == gen && enabled) {
                val outGroup = CueGroup(outCues, cueGroup.presentationTimeUs)
                val speechGroup = CueGroup(speechCues, cueGroup.presentationTimeUs)
                downstream.onCues(outGroup)
                onFinalCues?.invoke(speechGroup)
                if (anyChanged && !notifiedFirst) {
                    notifiedFirst = true
                    logSample?.let { (src, dst) ->
                        Log.i(TAG, "Live AI sub active ($targetLang): \"$src\" -> \"$dst\"")
                    }
                    onFirstTranslated?.invoke()
                }
            }
        }
    }

    private fun tryBuildFromCache(
        cues: List<Cue>,
        targetLang: String,
        showBilingual: Boolean,
        style: SubtitleStylePrefs
    ): Pair<List<Cue>, List<Cue>>? {
        val displayOut = ArrayList<Cue>(cues.size)
        val speechOut = ArrayList<Cue>(cues.size)
        for (cue in cues) {
            val raw = stripAssTags(cue.text?.toString().orEmpty()).trim()
            if (raw.isEmpty()) {
                displayOut.add(applyPositionAnchor(cue, style))
                speechOut.add(cue)
                continue
            }
            val cached = memCache.get("$targetLang|$raw") ?: return null
            val disp = applyPositionAnchor(
                cue.buildUpon().setText(formatDisplayText(cached, raw, showBilingual, style)).build(),
                style
            )
            displayOut.add(disp)
            speechOut.add(cue.buildUpon().setText(cached).build())
        }
        return displayOut to speechOut
    }

    private fun formatDisplayText(
        translated: String,
        original: String,
        showBilingual: Boolean,
        style: SubtitleStylePrefs
    ): CharSequence {
        if (!showBilingual) return translated
        val plain = buildBilingualPlain(translated, original, style.bilingualOrder)
        val bounds = computeBilingualSecondarySpan(translated, original, style.bilingualOrder)
            ?: return plain
        val (secStart, secEnd) = bounds
        val scale = (style.bilingualScalePercent.coerceIn(50, 120)) / 100f
        val baseSecColor = runCatching { Color.parseColor(style.bilingualColorHex) }
            .getOrDefault(Color.parseColor("#D6DCE5"))
        val opacity = style.textOpacityPercent.coerceIn(40, 100) / 100f
        val secColor = Color.argb(
            (Color.alpha(baseSecColor) * opacity).toInt().coerceIn(0, 255),
            Color.red(baseSecColor),
            Color.green(baseSecColor),
            Color.blue(baseSecColor)
        )
        return SpannableStringBuilder(plain).apply {
            setSpan(RelativeSizeSpan(scale), secStart, secEnd, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            setSpan(ForegroundColorSpan(secColor), secStart, secEnd, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
    }

    private fun applyPositionAnchor(cue: Cue, style: SubtitleStylePrefs): Cue {
        return if (style.positionAnchor == "top") {
            val topLine = (style.offsetPercent.coerceIn(0, 35) + 4) / 100f
            cue.buildUpon()
                .setLine(topLine, Cue.LINE_TYPE_FRACTION)
                .setLineAnchor(Cue.ANCHOR_TYPE_START)
                .build()
        } else {
            cue
        }
    }

    companion object {
        private const val TAG = "dxbi-aisub"
        private const val HOLD_BEFORE_ORIGINAL_MS = 700L
        private const val CUE_TIMEOUT_MS = 3500L
        private const val BATCH_TIMEOUT_MS = 6000L
        private val RE_ASS_INLINE = Regex("\\{\\\\[^}]*\\}")
        private val RE_HTML_INLINE = Regex("<[^>]+>")

        private fun stripAssTags(raw: String): String =
            RE_HTML_INLINE.replace(RE_ASS_INLINE.replace(raw, ""), "")

        internal fun computeBilingualSecondarySpan(
            translated: String,
            original: String,
            order: String = "translated_top"
        ): Pair<Int, Int>? {
            val tr = translated.trim()
            val orig = original.trim()
            if (orig.isEmpty() || tr.equals(orig, ignoreCase = true)) return null
            val totalLen = tr.length + 1 + orig.length
            return if (order == "original_top") {
                0 to orig.length
            } else {
                (tr.length + 1) to totalLen
            }
        }

        internal fun buildBilingualPlain(
            translated: String,
            original: String,
            order: String = "translated_top"
        ): String {
            val tr = translated.trim()
            val orig = original.trim()
            if (orig.isEmpty() || tr.equals(orig, ignoreCase = true)) return tr
            return if (order == "original_top") "$orig\n$tr" else "$tr\n$orig"
        }

        /** Bỏ qua các định dạng phụ đề dạng ảnh bitmap (PGS/VobSub/DVB) vì không có chuỗi văn bản để dịch */
        fun isTranslatableMime(sampleMime: String?, codecs: String?): Boolean {
            val m = sampleMime?.lowercase().orEmpty()
            val c = codecs?.lowercase().orEmpty()
            val bitmapMimes = setOf(
                MimeTypes.APPLICATION_PGS,
                MimeTypes.APPLICATION_VOBSUB,
                MimeTypes.APPLICATION_DVBSUBS
            )
            if (m in bitmapMimes || c in bitmapMimes) return false
            if ("pgs" in m || "vobsub" in m || "dvbsub" in m) return false
            if ("pgs" in c || "vobsub" in c || "dvbsub" in c) return false
            return true
        }

        fun isTranslatableFormat(fmt: Format): Boolean =
            isTranslatableMime(fmt.sampleMimeType, fmt.codecs)
    }
}
