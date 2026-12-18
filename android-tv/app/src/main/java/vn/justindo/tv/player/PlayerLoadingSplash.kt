package vn.justindo.tv.player

import android.os.SystemClock
import android.view.Choreographer
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import coil.dispose
import coil.load
import kotlin.math.PI
import kotlin.math.cos

/**
 * Stremio-style full-screen backdrop + centered pulsing movie logo shown while the player buffers
 * initial video frames. Uses wall-clock Choreographer frames so animation never skips on TVs with
 * animator_duration_scale = 0.
 */
class PlayerLoadingSplash(
    private val root: FrameLayout,
    private val backdrop: ImageView,
    private val logoView: ImageView,
    private val titleView: TextView,
    private val statusView: TextView
) {
    @Volatile
    var isVisible: Boolean = false
        private set

    private var dismissing = false
    private var animStartMs = 0L
    private var fadeStartMs = 0L
    private var activePulseTarget: View? = null
    private var pendingOnHidden: (() -> Unit)? = null
    private var frameScheduled = false

    private val frameCallback = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            frameScheduled = false
            if (!isVisible) return
            val now = SystemClock.uptimeMillis()
            if (dismissing) {
                val alpha = computeDismissAlpha(now - fadeStartMs)
                root.alpha = alpha
                if (alpha <= 0f) {
                    finishDismiss()
                } else {
                    scheduleFrame()
                }
                return
            }
            val elapsed = now - animStartMs
            activePulseTarget?.let { target ->
                val s = computeBreathScale(elapsed)
                target.scaleX = s
                target.scaleY = s
                target.alpha = computeBreathAlpha(elapsed)
            }
            scheduleFrame()
        }
    }

    fun show(
        backdropUrl: String?,
        posterUrl: String?,
        logoUrl: String?,
        imdbId: String?,
        title: String,
        initialStatus: String?
    ) {
        dismissing = false
        pendingOnHidden = null
        val bgUrl = resolveBackdropUrl(backdropUrl, posterUrl, imdbId)
        val resolvedLogo = resolveLogoUrl(logoUrl, imdbId)

        if (bgUrl != null) {
            backdrop.load(bgUrl) { crossfade(false) }
        } else {
            backdrop.dispose()
            backdrop.setImageDrawable(null)
        }

        titleView.text = title
        titleView.alpha = 1f
        titleView.scaleX = 1f
        titleView.scaleY = 1f
        logoView.alpha = 1f
        logoView.scaleX = 1f
        logoView.scaleY = 1f

        if (resolvedLogo != null) {
            titleView.visibility = View.GONE
            logoView.visibility = View.VISIBLE
            activePulseTarget = logoView
            logoView.load(resolvedLogo) {
                crossfade(false)
                listener(
                    onSuccess = { _, _ ->
                        if (isVisible) {
                            titleView.visibility = View.GONE
                            logoView.visibility = View.VISIBLE
                            activePulseTarget = logoView
                        }
                    },
                    onError = { _, _ ->
                        if (isVisible) {
                            logoView.visibility = View.GONE
                            titleView.visibility = View.VISIBLE
                            activePulseTarget = titleView
                        }
                    }
                )
            }
        } else {
            logoView.dispose()
            logoView.setImageDrawable(null)
            logoView.visibility = View.GONE
            titleView.visibility = View.VISIBLE
            activePulseTarget = titleView
        }

        updateStatus(initialStatus)
        root.alpha = 1f
        root.visibility = View.VISIBLE
        isVisible = true
        animStartMs = SystemClock.uptimeMillis()
        scheduleFrame()
    }

    fun updateStatus(text: String?) {
        if (!isVisible || dismissing) return
        if (text.isNullOrBlank()) {
            statusView.visibility = View.GONE
        } else {
            statusView.text = text
            statusView.visibility = View.VISIBLE
        }
    }

    fun dismiss(onHidden: (() -> Unit)? = null) {
        if (!isVisible || dismissing) return
        dismissing = true
        pendingOnHidden = onHidden
        fadeStartMs = SystemClock.uptimeMillis()
        scheduleFrame()
    }

    fun release() {
        isVisible = false
        dismissing = false
        pendingOnHidden = null
        activePulseTarget = null
        cancelFrame()
        backdrop.dispose()
        logoView.dispose()
    }

    private fun finishDismiss() {
        isVisible = false
        dismissing = false
        activePulseTarget = null
        cancelFrame()
        root.visibility = View.GONE
        root.alpha = 1f
        backdrop.dispose()
        logoView.dispose()
        val cb = pendingOnHidden
        pendingOnHidden = null
        cb?.invoke()
    }

    private fun scheduleFrame() {
        if (!frameScheduled) {
            frameScheduled = true
            Choreographer.getInstance().postFrameCallback(frameCallback)
        }
    }

    private fun cancelFrame() {
        if (frameScheduled) {
            frameScheduled = false
            Choreographer.getInstance().removeFrameCallback(frameCallback)
        }
    }

    companion object {
        private const val BREATH_PERIOD_MS = 2200.0
        private const val DISMISS_DURATION_MS = 320.0

        internal fun resolveBackdropUrl(
            backdropUrl: String?,
            posterUrl: String?,
            imdbId: String?
        ): String? =
            backdropUrl?.trim()?.takeIf { it.isNotEmpty() }
                ?: posterUrl?.trim()?.takeIf { it.isNotEmpty() }
                ?: imdbId?.trim()?.takeIf { it.startsWith("tt") }
                    ?.let { "https://images.metahub.space/background/medium/$it/img" }

        internal fun resolveLogoUrl(
            logoUrl: String?,
            imdbId: String?
        ): String? =
            logoUrl?.trim()?.takeIf { it.isNotEmpty() }
                ?: imdbId?.trim()?.takeIf { it.startsWith("tt") }
                    ?.let { "https://images.metahub.space/logo/medium/$it/img" }

        internal fun computeBreathAlpha(elapsedMs: Long): Float {
            val phase = (elapsedMs.coerceAtLeast(0L) % BREATH_PERIOD_MS.toLong()) / BREATH_PERIOD_MS
            val wave = (1.0 - cos(phase * 2.0 * PI)) * 0.5
            return (0.86 + 0.14 * wave).toFloat()
        }

        internal fun computeBreathScale(elapsedMs: Long): Float {
            val phase = (elapsedMs.coerceAtLeast(0L) % BREATH_PERIOD_MS.toLong()) / BREATH_PERIOD_MS
            val wave = (1.0 - cos(phase * 2.0 * PI)) * 0.5
            return (0.985 + 0.040 * wave).toFloat()
        }

        internal fun computeDismissAlpha(elapsedMs: Long): Float {
            val t = (elapsedMs.coerceAtLeast(0L) / DISMISS_DURATION_MS).coerceIn(0.0, 1.0)
            return (1.0 - t).toFloat()
        }
    }
}
