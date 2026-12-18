package vn.justindo.tv.core

import android.os.Handler
import android.os.Looper
import org.json.JSONObject
import java.lang.ref.WeakReference
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

interface PlayerCompanionCallbacks {
    fun getStatus(): JSONObject
    fun togglePlayPause()
    fun seekDeltaMs(deltaMs: Long)
    fun cycleSubtitle()
    fun toggleAiSub()
    fun toggleDub()
    fun setDubVoice(voice: String)
    fun toggleBilingualSub() {}
    fun adjustSubtitleOffset(deltaPct: Int) {}
}

object RemoteCompanionBridge {
    private val mainHandler: Handler? by lazy {
        runCatching { Looper.getMainLooper() }.getOrNull()?.let { Handler(it) }
    }
    @Volatile private var mainSearchHandler: WeakReference<(String) -> Unit>? = null
    @Volatile private var playerCallbacks: WeakReference<PlayerCompanionCallbacks>? = null

    fun attachMain(onSearch: (String) -> Unit) {
        mainSearchHandler = WeakReference(onSearch)
    }

    fun detachMain() {
        mainSearchHandler = null
    }

    fun attachPlayer(callbacks: PlayerCompanionCallbacks) {
        playerCallbacks = WeakReference(callbacks)
    }

    fun detachPlayer(callbacks: PlayerCompanionCallbacks) {
        if (playerCallbacks?.get() === callbacks) {
            playerCallbacks = null
        }
    }

    fun hasAttachedMain(): Boolean = mainSearchHandler?.get() != null

    fun dispatchSearch(query: String): Boolean {
        val fn = mainSearchHandler?.get() ?: return false
        val h = mainHandler ?: return false
        h.post { runCatching { fn(query) } }
        return true
    }

    fun getStatus(): JSONObject {
        val cb = playerCallbacks?.get() ?: return JSONObject().put("active", false)
        val h = mainHandler ?: return JSONObject().put("active", false)
        if (runCatching { Looper.myLooper() == Looper.getMainLooper() }.getOrDefault(false)) {
            return runCatching { cb.getStatus() }.getOrElse { JSONObject().put("active", false) }
        }
        val ref = AtomicReference(JSONObject().put("active", false))
        val latch = CountDownLatch(1)
        h.post {
            runCatching { ref.set(cb.getStatus()) }
            latch.countDown()
        }
        latch.await(500, TimeUnit.MILLISECONDS)
        return ref.get()
    }

    fun dispatchPlayer(action: String, deltaMs: Long = 0L, voice: String = "", deltaPct: Int = 0): Boolean {
        val cb = playerCallbacks?.get() ?: return false
        val h = mainHandler ?: return false
        h.post {
            runCatching {
                when (action) {
                    "play_pause" -> cb.togglePlayPause()
                    "seek_delta" -> cb.seekDeltaMs(deltaMs)
                    "cycle_subtitle" -> cb.cycleSubtitle()
                    "toggle_ai_sub" -> cb.toggleAiSub()
                    "toggle_dub" -> cb.toggleDub()
                    "set_dub_voice" -> if (voice.isNotBlank()) cb.setDubVoice(voice)
                    "toggle_bilingual" -> cb.toggleBilingualSub()
                    "sub_offset_delta" -> cb.adjustSubtitleOffset(deltaPct)
                }
            }
        }
        return true
    }
}
