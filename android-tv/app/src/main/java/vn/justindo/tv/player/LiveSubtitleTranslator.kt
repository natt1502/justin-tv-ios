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
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import vn.justindo.tv.core.JustinCore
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
    private val onFirstTranslated: (() -> Unit)? = null,
    private val onFinalCues: ((CueGroup) -> Unit)? = null
) : TextOutput {

    @Volatile
    var enabled: Boolean = false
        private set

    @Volatile
    var bilingual: Boolean = false
        private set

    private val mainHandler = Handler(Looper.getMainLooper())
    private val generation = AtomicLong(0L)
    private val memCache = LruCache<String, String>(2048)
    private var activeJob: Job? = null
    private var lastOriginal: CueGroup? = null
    private var notifiedFirst = false

    fun setEnabled(on: Boolean) {
        if (enabled == on) return
        enabled = on
        val orig = lastOriginal ?: return
        mainHandler.post { onCues(orig) }
    }

    fun setBilingual(on: Boolean) {
        if (bilingual == on) return
        bilingual = on
        val orig = lastOriginal ?: return
        mainHandler.post { onCues(orig) }
    }

    fun release() {
        enabled = false
        activeJob?.cancel()
        activeJob = null
        generation.incrementAndGet()
        mainHandler.removeCallbacksAndMessages(null)
        offlineTranslator?.close()
    }

    override fun onCues(cueGroup: CueGroup) {
        lastOriginal = cueGroup
        val gen = generation.incrementAndGet()
        activeJob?.cancel()

        if (!enabled || cueGroup.cues.isEmpty()) {
            downstream.onCues(cueGroup)
            onFinalCues?.invoke(cueGroup)
            return
        }

        val hasText = cueGroup.cues.any { !it.text.isNullOrBlank() }
        if (!hasText) {
            downstream.onCues(cueGroup)
            onFinalCues?.invoke(cueGroup)
            return
        }

        val targetLang = targetLangProvider()
        val showBilingual = bilingual
        val cachedPair = tryBuildFromCache(cueGroup.cues, targetLang, showBilingual)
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
                    downstream.onCues(cueGroup)
                }
            }

            var anyChanged = false
            var logSample: Pair<String, String>? = null
            val translatedItems = coroutineScope {
                cueGroup.cues.map { cue ->
                    async {
                        val raw = stripAssTags(cue.text?.toString().orEmpty()).trim()
                        if (raw.isEmpty()) {
                            return@async Triple(cue to cue, false, null as Pair<String, String>?)
                        }
                        val cacheKey = "$targetLang|$raw"
                        val cached = memCache.get(cacheKey)
                        if (cached != null) {
                            val changed = cached != raw
                            val disp = cue.buildUpon().setText(formatDisplayText(cached, raw, showBilingual)).build()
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
                            val disp = cue.buildUpon().setText(formatDisplayText(offlineText, raw, showBilingual)).build()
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
                            val disp = cue.buildUpon().setText(formatDisplayText(tr.first, raw, showBilingual)).build()
                            val spk = cue.buildUpon().setText(tr.first).build()
                            Triple(
                                disp to spk,
                                tr.second,
                                if (tr.second) raw to tr.first else null
                            )
                        } else {
                            Triple(cue to cue, false, null)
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

    private fun tryBuildFromCache(cues: List<Cue>, targetLang: String, showBilingual: Boolean): Pair<List<Cue>, List<Cue>>? {
        val displayOut = ArrayList<Cue>(cues.size)
        val speechOut = ArrayList<Cue>(cues.size)
        for (cue in cues) {
            val raw = stripAssTags(cue.text?.toString().orEmpty()).trim()
            if (raw.isEmpty()) {
                displayOut.add(cue)
                speechOut.add(cue)
                continue
            }
            val cached = memCache.get("$targetLang|$raw") ?: return null
            displayOut.add(cue.buildUpon().setText(formatDisplayText(cached, raw, showBilingual)).build())
            speechOut.add(cue.buildUpon().setText(cached).build())
        }
        return displayOut to speechOut
    }

    private fun formatDisplayText(translated: String, original: String, showBilingual: Boolean): CharSequence {
        if (!showBilingual) return translated
        val plain = buildBilingualPlain(translated, original)
        val splitIdx = plain.indexOf('\n')
        if (splitIdx < 0) return plain
        return SpannableStringBuilder(plain).apply {
            setSpan(RelativeSizeSpan(0.80f), splitIdx + 1, plain.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            setSpan(ForegroundColorSpan(Color.parseColor("#D6DCE5")), splitIdx + 1, plain.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
    }

    companion object {
        private const val TAG = "dxbi-aisub"
        private const val HOLD_BEFORE_ORIGINAL_MS = 850L
        private const val CUE_TIMEOUT_MS = 2200L
        private val RE_ASS_INLINE = Regex("\\{\\\\[^}]*\\}")

        private fun stripAssTags(raw: String): String = RE_ASS_INLINE.replace(raw, "")

        internal fun buildBilingualPlain(translated: String, original: String): String {
            val tr = translated.trim()
            val orig = original.trim()
            if (orig.isEmpty() || tr.equals(orig, ignoreCase = true)) return tr
            return "$tr\n$orig"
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
