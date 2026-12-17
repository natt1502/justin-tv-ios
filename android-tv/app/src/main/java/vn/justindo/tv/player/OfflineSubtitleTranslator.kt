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

    fun prefetch(sourceLang: String?, targetLang: String, onComplete: (() -> Unit)? = null) {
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
        translator.downloadModelIfNeeded(DownloadConditions.Builder().build())
            .addOnSuccessListener {
                readyModels[key] = true
                downloadingModels.remove(key)
                Log.i(TAG, "ML Kit model ready: $key")
                onComplete?.invoke()
            }
            .addOnFailureListener { err ->
                downloadingModels.remove(key)
                Log.d(TAG, "ML Kit model download failed ($key): ${err.message}")
                onComplete?.invoke()
            }
    }

    suspend fun translate(text: String, sourceLang: String?, targetLang: String): String? =
        withContext(Dispatchers.IO) {
            val trimmed = text.trim()
            if (trimmed.isEmpty()) return@withContext null

            val dst = normalizeLangCode(targetLang) ?: return@withContext null
            val src = normalizeLangCode(sourceLang) ?: TranslateLanguage.ENGLISH
            if (src == dst) return@withContext null

            val key = "$src->$dst"
            if (readyModels[key] != true) {
                prefetch(src, dst)
                return@withContext null
            }

            val translator = getOrCreateTranslator(key, src, dst)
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

        fun normalizeLangCode(raw: String?): String? {
            val norm = raw?.trim()?.lowercase()?.replace('_', '-') ?: return null
            if (norm.isEmpty() || norm == "und" || norm == "unknown") return null

            val base = norm.substringBefore('-')
            return when (base) {
                "vi", "vie", "vietnamese" -> TranslateLanguage.VIETNAMESE
                "en", "eng", "english" -> TranslateLanguage.ENGLISH
                "ko", "kor", "korean" -> TranslateLanguage.KOREAN
                "ja", "jpn", "japanese" -> TranslateLanguage.JAPANESE
                "zh", "zho", "chi", "cmn", "chinese" -> TranslateLanguage.CHINESE
                "fr", "fra", "fre", "french" -> TranslateLanguage.FRENCH
                "es", "spa", "spanish" -> TranslateLanguage.SPANISH
                "de", "deu", "ger", "german" -> TranslateLanguage.GERMAN
                "th", "tha", "thai" -> TranslateLanguage.THAI
                "id", "ind", "indonesian" -> TranslateLanguage.INDONESIAN
                "ru", "rus", "russian" -> TranslateLanguage.RUSSIAN
                "pt", "por", "portuguese" -> TranslateLanguage.PORTUGUESE
                "it", "ita", "italian" -> TranslateLanguage.ITALIAN
                "ar", "ara", "arabic" -> TranslateLanguage.ARABIC
                else -> TranslateLanguage.fromLanguageTag(base)
            }
        }
    }
}
