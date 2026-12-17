package vn.justindo.tv.ui

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import vn.justindo.tv.core.GpuProfile
import vn.justindo.tv.core.I18n
import vn.justindo.tv.core.JustinCore
import vn.justindo.tv.core.MetaCard

/**
 * Dự đoán và nạp trước chi tiết phim khi người dùng dừng con trỏ D-pad trên một thẻ quá 650ms.
 * Tự động tắt trên thiết bị Ultra-Lite (RAM/GPU thấp) để bảo toàn tài nguyên.
 */
class DetailPrefetcher(
    private val scope: CoroutineScope,
    private val dwellMs: Long = 650L
) {
    private var pendingJob: Job? = null
    private val doneKeys = LinkedHashSet<String>()

    fun schedule(card: MetaCard) {
        if (GpuProfile.lowGpu) return
        if (card.id.isBlank()) return
        val key = "${I18n.current.code}:${card.type}:${card.id}"
        if (key in doneKeys) return

        pendingJob?.cancel()
        pendingJob = scope.launch {
            delay(dwellMs)
            val ok = runCatching { JustinCore.prefetchDetail(card.type, card.id) }.getOrDefault(false)
            if (ok) {
                if (doneKeys.size >= MAX_SESSION_KEYS) {
                    val first = doneKeys.firstOrNull()
                    if (first != null) doneKeys.remove(first)
                }
                doneKeys.add(key)
            }
        }
    }

    fun cancel() {
        pendingJob?.cancel()
        pendingJob = null
    }

    fun clearSession() {
        cancel()
        doneKeys.clear()
    }

    companion object {
        private const val MAX_SESSION_KEYS = 64
    }
}
