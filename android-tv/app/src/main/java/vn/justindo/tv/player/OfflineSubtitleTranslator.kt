package vn.justindo.tv.player

import android.util.Log
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.common.model.RemoteModelManager
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.TranslateRemoteModel
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.Translator
import com.google.mlkit.nl.translate.TranslatorOptions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Offline on-device subtitle cue translator powered by ML Kit Translate (0-quota, <20ms).
 * Models are downloaded asynchronously in the background; while downloading, cues return null
 * immediately so LiveSubtitleTranslator falls back to Rust Cloud without stalling playback.
 */
class OfflineSubtitleTranslator {

    private val translators = ConcurrentHashMap<String, Translator>()
    private val readyModels = ConcurrentHashMap<String, Boolean>()
    private val downloadingModels = ConcurrentHashMap.newKeySet<String>()
    @Volatile
    private var closed = false

    fun prefetch(sourceLang: String?, targetLang: String, onComplete: (() -> Unit)? = null) {
        if (closed) {
            onComplete?.invoke()
            return
        }
        val dst = normalizeLangCode(targetLang) ?: run { onComplete?.invoke(); return }
        val src = normalizeLangCode(sourceLang) ?: TranslateLanguage.ENGLISH
        if (src == dst) {
            onComplete?.invoke()
            return
        }
        val key = "$src->$dst"
        if (readyModels[key] == true) {
            onComplete?.invoke()
            return
        }
        if (!downloadingModels.add(key)) {
            onComplete?.invoke()
            return
        }
        val translator = getOrCreateTranslator(key, src, dst)
        if (closed) {
            downloadingModels.remove(key)
            runCatching { translator.close() }
            onComplete?.invoke()
            return
        }
        translator.downloadModelIfNeeded(DownloadConditions.Builder().build())
            .addOnSuccessListener {
                downloadingModels.remove(key)
                if (closed) {
                    runCatching { translator.close() }
                } else {
                    readyModels[key] = true
                    Log.i(TAG, "ML Kit model ready: $key")
                }
                onComplete?.invoke()
            }
            .addOnFailureListener { err ->
                downloadingModels.remove(key)
                if (closed) runCatching { translator.close() }
                Log.d(TAG, "ML Kit model download failed ($key): ${err.message}")
                onComplete?.invoke()
            }
    }

    suspend fun translate(text: String, sourceLang: String?, targetLang: String): String? =
        withContext(Dispatchers.IO) {
            if (closed) return@withContext null
            val trimmed = text.trim()
            if (trimmed.isEmpty()) return@withContext null

            val dst = normalizeLangCode(targetLang) ?: return@withContext null
            val parsedSrc = normalizeLangCode(sourceLang) ?: return@withContext null
            if (parsedSrc == TranslateLanguage.ENGLISH && containsNonLatinScript(trimmed)) {
                return@withContext null
            }
            val src = parsedSrc
            if (src == dst) return@withContext null

            val key = "$src->$dst"
            if (readyModels[key] != true) {
                prefetch(src, dst)
                return@withContext null
            }
            if (closed) return@withContext null

            val translator = getOrCreateTranslator(key, src, dst)
            if (closed) return@withContext null
            runCatching {
                Tasks.await(translator.translate(trimmed), CUE_TRANSLATE_TIMEOUT_MS, TimeUnit.MILLISECONDS)
                    ?.trim()
                    ?.takeIf { it.isNotEmpty() }
            }.onFailure { err ->
                Log.d(TAG, "ML Kit translate fallback ($key): ${err.message}")
            }.getOrNull()
        }

    private fun getOrCreateTranslator(key: String, src: String, dst: String): Translator =
        translators.getOrPut(key) {
            Translation.getClient(
                TranslatorOptions.Builder()
                    .setSourceLanguage(src)
                    .setTargetLanguage(dst)
                    .build()
            )
        }

    fun close() {
        closed = true
        for (t in translators.values) {
            runCatching { t.close() }
        }
        translators.clear()
        readyModels.clear()
        downloadingModels.clear()
    }

    companion object {
        private const val TAG = "dxbi-mlkit-sub"
        private const val CUE_TRANSLATE_TIMEOUT_MS = 1_500L

        fun prefetchInBackground(sourceLang: String?, targetLang: String) {
            val tmp = OfflineSubtitleTranslator()
            tmp.prefetch(sourceLang, targetLang) {
                tmp.close()
            }
        }

        suspend fun clearDownloadedModels(): Int = withContext(Dispatchers.IO) {
            runCatching {
                val manager = RemoteModelManager.getInstance()
                val models = Tasks.await(
                    manager.getDownloadedModels(TranslateRemoteModel::class.java),
                    10L,
                    TimeUnit.SECONDS
                )
                var count = 0
                for (model in models) {
                    runCatching {
                        Tasks.await(manager.deleteDownloadedModel(model), 10L, TimeUnit.SECONDS)
                        count++
                    }
                }
                count
            }.getOrDefault(0)
        }

        fun containsNonLatinScript(text: String): Boolean = text.any { ch ->
            ch.code > 0x024F && (
                ch in '\u0370'..'\u03FF' || // Greek
                    ch in '\u0400'..'\u04FF' || // Cyrillic
                    ch in '\u0530'..'\u058F' || // Armenian
                    ch in '\u0590'..'\u05FF' || // Hebrew
                    ch in '\u0600'..'\u06FF' || // Arabic
                    ch in '\u0900'..'\u097F' || // Devanagari
                    ch in '\u0E00'..'\u0E7F' || // Thai
                    ch in '\u0E80'..'\u0EFF' || // Lao
                    ch in '\u1000'..'\u109F' || // Myanmar
                    ch in '\u10A0'..'\u10FF' || // Georgian
                    ch in '\u1780'..'\u17FF' || // Khmer
                    ch in '\u3040'..'\u30FF' || // Hiragana & Katakana
                    ch in '\u4E00'..'\u9FFF' || // CJK
                    ch in '\uAC00'..'\uD7AF'    // Hangul
                )
        }

        fun normalizeLangCode(raw: String?): String? {
            val trimmed = raw?.trim()?.lowercase()?.replace('_', '-') ?: return null
            val norm = trimmed
                .substringBefore('·')
                .substringBefore('(')
                .substringBefore('[')
                .substringBefore(',')
                .trim()
            if (norm.isEmpty() || norm == "und" || norm == "unknown" || norm == "auto") return null

            return when (norm) {
                "vi", "vie", "vietnamese", "tiếng việt" -> TranslateLanguage.VIETNAMESE
                "en", "eng", "english", "tiếng anh" -> TranslateLanguage.ENGLISH
                "ko", "kor", "korean", "한국어", "tiếng hàn" -> TranslateLanguage.KOREAN
                "ja", "jpn", "japanese", "日本語", "tiếng nhật" -> TranslateLanguage.JAPANESE
                "zh", "zho", "chi", "cmn", "chinese", "中文", "tiếng trung" -> TranslateLanguage.CHINESE
                "fr", "fra", "fre", "french", "tiếng pháp" -> TranslateLanguage.FRENCH
                "es", "spa", "spanish", "tiếng tây ban nha" -> TranslateLanguage.SPANISH
                "de", "deu", "ger", "german", "tiếng đức" -> TranslateLanguage.GERMAN
                "th", "tha", "thai", "tiếng thái" -> TranslateLanguage.THAI
                "id", "ind", "indonesian" -> TranslateLanguage.INDONESIAN
                "ru", "rus", "russian", "tiếng nga" -> TranslateLanguage.RUSSIAN
                "pt", "por", "portuguese" -> TranslateLanguage.PORTUGUESE
                "it", "ita", "italian" -> TranslateLanguage.ITALIAN
                "ar", "ara", "arabic" -> TranslateLanguage.ARABIC
                else -> {
                    val base = norm.substringBefore('-')
                    when (base) {
                        "vi", "vie" -> TranslateLanguage.VIETNAMESE
                        "en", "eng" -> TranslateLanguage.ENGLISH
                        "ko", "kor" -> TranslateLanguage.KOREAN
                        "ja", "jpn" -> TranslateLanguage.JAPANESE
                        "zh", "zho", "chi", "cmn" -> TranslateLanguage.CHINESE
                        "fr", "fra", "fre" -> TranslateLanguage.FRENCH
                        "es", "spa" -> TranslateLanguage.SPANISH
                        "de", "deu", "ger" -> TranslateLanguage.GERMAN
                        "th", "tha" -> TranslateLanguage.THAI
                        "id", "ind" -> TranslateLanguage.INDONESIAN
                        "ru", "rus" -> TranslateLanguage.RUSSIAN
                        "pt", "por" -> TranslateLanguage.PORTUGUESE
                        "it", "ita" -> TranslateLanguage.ITALIAN
                        "ar", "ara" -> TranslateLanguage.ARABIC
                        else -> TranslateLanguage.fromLanguageTag(base)
                    }
                }
            }
        }
    }
}
