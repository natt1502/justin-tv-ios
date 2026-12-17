package vn.justindo.tv.player

import android.app.Activity
import android.os.Build
import android.util.Log
import android.view.Display
import android.view.Surface
import kotlin.math.abs

/**
 * Khớp tần số quét màn hình TV (23.976/24/25/50/59.94/60 Hz) theo khung hình gốc của phim
 * để loại bỏ hiện tượng giật nhịp 3:2 pulldown. Mặc định TẮT để tránh nháy đen trên TV cũ.
 */
class DisplayFrameRate(
    private val activity: Activity,
    private val enabled: Boolean
) {
    private var originalModeId: Int = 0
    private var appliedFps: Float = 0f
    private var appliedSurfaceHash: Int = 0

    fun applyForVideo(frameRate: Float, surface: Surface?) {
        if (!enabled) return
        if (frameRate <= 1f || frameRate > 125f) return
        val surfValid = surface != null && surface.isValid
        val surfHash = if (surfValid) System.identityHashCode(surface) else 0
        if (abs(frameRate - appliedFps) < 0.05f && (!surfValid || surfHash == appliedSurfaceHash)) return

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && surfValid && surface != null) {
            runCatching {
                surface.setFrameRate(frameRate, Surface.FRAME_RATE_COMPATIBILITY_FIXED_SOURCE)
                appliedSurfaceHash = surfHash
            }.onFailure { err ->
                Log.d(TAG, "setFrameRate skipped: ${err.message}")
            }
        }
        appliedFps = frameRate

        runCatching {
            val display = currentDisplay() ?: return@runCatching
            val curMode = display.mode ?: return@runCatching
            val best = pickBestDisplayMode(curMode, display.supportedModes, frameRate) ?: return@runCatching
            if (best.modeId != curMode.modeId) {
                if (originalModeId == 0) originalModeId = curMode.modeId
                val lp = activity.window.attributes
                lp.preferredDisplayModeId = best.modeId
                activity.window.attributes = lp
                Log.i(TAG, "Switched display mode ${curMode.refreshRate}Hz -> ${best.refreshRate}Hz for ${frameRate}fps")
            }
        }.onFailure { err ->
            Log.d(TAG, "preferredDisplayModeId skipped: ${err.message}")
        }
    }

    fun release(surface: Surface?) {
        if (!enabled) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && surface != null && surface.isValid) {
            runCatching {
                surface.setFrameRate(0f, Surface.FRAME_RATE_COMPATIBILITY_DEFAULT)
            }
        }
        if (originalModeId != 0) {
            runCatching {
                val lp = activity.window.attributes
                lp.preferredDisplayModeId = originalModeId
                activity.window.attributes = lp
            }
            originalModeId = 0
        }
    }

    @Suppress("DEPRECATION")
    private fun currentDisplay(): Display? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            activity.display
        } else {
            activity.windowManager.defaultDisplay
        }

    companion object {
        private const val TAG = "dxbi-afr"

        fun pickBestRate(availableRates: List<Float>, videoFps: Float): Float? {
            if (videoFps <= 1f || availableRates.isEmpty()) return null
            var bestRate: Float? = null
            var bestDiff = Float.MAX_VALUE
            for (hz in availableRates) {
                val diff1x = abs(hz - videoFps)
                val diff2x = abs(hz - videoFps * 2f)
                val diff = minOf(diff1x, diff2x)
                if (diff < bestDiff) {
                    bestDiff = diff
                    bestRate = hz
                }
            }
            return if (bestDiff <= 0.35f) bestRate else null
        }

        private fun pickBestDisplayMode(
            current: Display.Mode,
            supported: Array<Display.Mode>,
            videoFps: Float
        ): Display.Mode? {
            val sameRes = supported.filter {
                it.physicalWidth == current.physicalWidth && it.physicalHeight == current.physicalHeight
            }
            val targetHz = pickBestRate(sameRes.map { it.refreshRate }, videoFps) ?: return null
            return sameRes.minByOrNull { abs(it.refreshRate - targetHz) }
        }
    }
}
