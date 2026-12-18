package vn.justindo.tv.player

import android.app.Activity
import vn.justindo.tv.R

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.Shader
import android.graphics.Typeface
import android.media.MediaPlayer
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Choreographer
import android.view.View
import android.widget.FrameLayout
import androidx.core.content.res.ResourcesCompat
import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.sin

/**
 * Zero-allocation 60 FPS Netflix-style vertical light-ribbon ("Dãy Đèn") cinema intro.
 * Act 1: 3D Crimson "J" Monogram
 * Act 2: Zoom-in burst into 38 vertical spectrum light ribbons across the screen
 * Act 3: Spectrum parts to reveal "JUSTIN TV" with diagonal specular glint
 * Act 4: Seamless zoom-through cross-fade into Home
 */
class Intro(private val activity: Activity, private val parent: FrameLayout, private val isContentReady: () -> Boolean, private val onReveal: () -> Unit) {

    private val main = Handler(Looper.getMainLooper())
    private val choreographer = Choreographer.getInstance()
    private var player: MediaPlayer? = null
    private var overlay: FrameLayout? = null
    private var canvasView: IntroCanvasView? = null
    private var introFrameCallback: Choreographer.FrameCallback? = null
    private var fadeFrameCallback: Choreographer.FrameCallback? = null
    private var done = false
    private var revealing = false
    private var webShown = false

    val showing get() = overlay != null && !done

    fun start() {
        val settings = try {
            JSONObject(activity.getSharedPreferences("plugin-settings", Context.MODE_PRIVATE).getString("dxbi", "{}") ?: "{}")
        } catch (_: Exception) { JSONObject() }
        if (!settings.optBoolean("splash", true)) return

        val accentColor = ACCENTS[settings.optString("accent", "red")] ?: ACCENTS.getValue("red")
        val box = FrameLayout(activity).apply { setBackgroundColor(Color.BLACK) }
        val view = IntroCanvasView(activity, accentColor)
        canvasView = view
        box.addView(view, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        parent.addView(box, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        overlay = box

        val volume = if (!settings.optBoolean("introSound", true)) 0f
        else when (settings.optString("soundVolume", "subtle")) { "loud" -> 1f; "normal" -> 0.75f; else -> 0.45f }

        if (volume > 0f) {
            try {
                MediaPlayer.create(activity, R.raw.intro_sound)?.let { mp ->
                    player = mp
                    mp.setVolume(volume, volume)
                    mp.setOnCompletionListener { releaseAudio() }
                    mp.setOnErrorListener { _, _, _ -> releaseAudio(); true }
                    mp.start()
                }
            } catch (_: Exception) {
                releaseAudio()
            }
        }

        val startMs = SystemClock.uptimeMillis()
        val cb = object : Choreographer.FrameCallback {
            override fun doFrame(frameTimeNanos: Long) {
                if (done) {
                    introFrameCallback = null
                    return
                }
                val elapsed = SystemClock.uptimeMillis() - startMs
                val p = computeProgress(elapsed, INTRO_DURATION_MS)
                if (p >= 0.65f && !webShown) {
                    webShown = true
                    onReveal()
                }
                view.progress = p
                view.invalidate()
                if (elapsed < INTRO_DURATION_MS) {
                    choreographer.postFrameCallback(this)
                } else {
                    introFrameCallback = null
                    if (!done) finish()
                }
            }
        }
        introFrameCallback = cb
        choreographer.postFrameCallback(cb)
        main.postDelayed({ finish() }, 7500L) // safety net
    }

    /** OK, Back or a click skips it */
    fun skip() = finish(immediate = true)

    fun release() {
        done = true
        revealing = true
        main.removeCallbacksAndMessages(null)
        introFrameCallback?.let { choreographer.removeFrameCallback(it) }
        introFrameCallback = null
        fadeFrameCallback?.let { choreographer.removeFrameCallback(it) }
        fadeFrameCallback = null
        canvasView?.stopShimmer()
        releaseAudio()
        overlay?.let { box ->
            runCatching { parent.removeView(box) }
        }
        overlay = null
        canvasView = null
    }

    private fun releaseAudio() {
        player?.let { mp ->
            try { if (mp.isPlaying) mp.stop() } catch (_: Exception) {}
            try { mp.release() } catch (_: Exception) {}
        }
        player = null
    }

    private fun finish(immediate: Boolean = false) {
        if (!webShown) {
            webShown = true
            onReveal()
        }
        if (done) return
        done = true
        introFrameCallback?.let { choreographer.removeFrameCallback(it) }
        introFrameCallback = null
        if (immediate) {
            releaseAudio()
            reveal()
            return
        }
        val view = canvasView
        view?.waitingForPage = true
        view?.startShimmer()

        val since = System.currentTimeMillis()
        val check = object : Runnable {
            override fun run() {
                if (revealing) return
                if (isContentReady() || System.currentTimeMillis() - since > 4500) reveal()
                else main.postDelayed(this, 120)
            }
        }
        check.run()
    }

    private fun reveal() {
        if (revealing) return
        revealing = true
        if (!webShown) {
            webShown = true
            onReveal()
        }
        canvasView?.stopShimmer()
        val box = overlay ?: return
        fadeFrameCallback?.let { choreographer.removeFrameCallback(it) }
        val fadeStart = SystemClock.uptimeMillis()
        val cb = object : Choreographer.FrameCallback {
            override fun doFrame(frameTimeNanos: Long) {
                if (overlay == null) {
                    fadeFrameCallback = null
                    return
                }
                val elapsed = SystemClock.uptimeMillis() - fadeStart
                box.alpha = computeFadeAlpha(elapsed, FADE_DURATION_MS)
                if (elapsed < FADE_DURATION_MS) {
                    choreographer.postFrameCallback(this)
                } else {
                    fadeFrameCallback = null
                    releaseAudio()
                    runCatching { parent.removeView(box) }
                    overlay = null
                    canvasView = null
                }
            }
        }
        fadeFrameCallback = cb
        choreographer.postFrameCallback(cb)
    }

    private class IntroCanvasView(context: Context, private val accent: Int) : View(context) {
        var progress = 0f
        var waitingForPage = false
        private var shimmerPhase = 0f
        private var shimmerRunning = false
        private var shimmerStartMs = 0L
        private val shimmerTicker = object : Runnable {
            override fun run() {
                if (!shimmerRunning) return
                shimmerPhase = ((SystemClock.uptimeMillis() - shimmerStartMs) % 900L) / 900f
                invalidate()
                postOnAnimation(this)
            }
        }

        private val bebas: Typeface = try {
            ResourcesCompat.getFont(context, R.font.bebas_neue) ?: Typeface.DEFAULT_BOLD
        } catch (_: Exception) {
            Typeface.DEFAULT_BOLD
        }

        private val accentBright = blend(accent, Color.WHITE, 0.28f)
        private val accentDeep = blend(accent, Color.BLACK, 0.45f)

        // Pre-allocated 38 Netflix spectrum light bars (zero allocations in onDraw)
        private val barCount = 38
        private val barOffset = FloatArray(barCount)
        private val barWidth = FloatArray(barCount)
        private val barDepth = FloatArray(barCount)
        private val barColor = IntArray(barCount)
        private val barCore = BooleanArray(barCount)

        init {
            val palette = intArrayOf(
                accent,
                0xFFB81D24.toInt(),
                0xFFFF1E2D.toInt(),
                0xFFFF5722.toInt(),
                0xFFFF9100.toInt(),
                0xFFFFD54F.toInt(),
                0xFFE040FB.toInt(),
                0xFF7C4DFF.toInt(),
                0xFF00E5FF.toInt(),
                0xFF2979FF.toInt(),
            )
            var seed = 1337
            fun nextRand(): Float {
                seed = (seed * 1103515245 + 12345) and 0x7fffffff
                return (seed % 10000) / 10000f
            }
            for (i in 0 until barCount) {
                val frac = (i / (barCount - 1f)) * 2f - 1f // -1..1
                barOffset[i] = frac * 0.48f + (nextRand() - 0.5f) * 0.03f
                barWidth[i] = 0.008f + nextRand() * 0.034f
                barDepth[i] = 1.2f + nextRand() * 2.4f
                // Keep center crimson-dominant, outer edges rich multi-spectrum
                val dist = abs(frac)
                barColor[i] = if (dist < 0.25f) {
                    if (i % 3 == 0) accentBright else accent
                } else {
                    palette[(nextRand() * palette.size).toInt().coerceIn(0, palette.size - 1)]
                }
                barCore[i] = i % 3 == 0
            }
        }

        private val auraPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val barPaint = Paint()
        private val corePaint = Paint()
        private val vignettePaint = Paint()
        private val jPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply {
            typeface = bebas
            textAlign = Paint.Align.CENTER
        }
        private val jShadowPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply {
            typeface = bebas
            textAlign = Paint.Align.CENTER
            color = Color.argb(170, 0, 0, 0)
        }
        private val wordPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply {
            typeface = bebas
            textAlign = Paint.Align.CENTER
            letterSpacing = 0.08f
        }
        private val wordShadowPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply {
            typeface = bebas
            textAlign = Paint.Align.CENTER
            letterSpacing = 0.08f
            color = Color.argb(185, 0, 0, 0)
        }
        private val glintPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply {
            typeface = bebas
            textAlign = Paint.Align.CENTER
            letterSpacing = 0.08f
        }
        private val barTrackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(55, 255, 255, 255)
        }
        private val shimmerBarPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = accent
        }

        private var auraShader: RadialGradient? = null
        private var vignetteShader: LinearGradient? = null
        private var jShader: LinearGradient? = null
        private var wordShader: LinearGradient? = null
        private var glintShader: LinearGradient? = null
        private val glintMatrix = Matrix()

        fun startShimmer() {
            if (shimmerRunning) return
            shimmerRunning = true
            shimmerStartMs = SystemClock.uptimeMillis()
            postOnAnimation(shimmerTicker)
        }

        fun stopShimmer() {
            shimmerRunning = false
            removeCallbacks(shimmerTicker)
        }

        override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
            super.onSizeChanged(w, h, oldw, oldh)
            if (w <= 0 || h <= 0) return
            val cx = w * 0.5f
            val cy = h * 0.5f

            auraShader = RadialGradient(
                cx, cy, maxOf(w, h) * 0.48f,
                intArrayOf(withAlpha(accent, 115), withAlpha(accentDeep, 35), Color.TRANSPARENT),
                floatArrayOf(0f, 0.45f, 1f),
                Shader.TileMode.CLAMP,
            )

            // Single screen-height vertical vignette drawn once over all 38 spectrum bars
            vignetteShader = LinearGradient(
                0f, 0f, 0f, h.toFloat(),
                intArrayOf(Color.BLACK, Color.argb(40, 0, 0, 0), Color.TRANSPARENT, Color.argb(40, 0, 0, 0), Color.BLACK),
                floatArrayOf(0f, 0.16f, 0.5f, 0.84f, 1f),
                Shader.TileMode.CLAMP,
            )
            vignettePaint.shader = vignetteShader

            val jSize = h * 0.42f
            jPaint.textSize = jSize
            jShadowPaint.textSize = jSize
            jShader = LinearGradient(
                0f, cy - jSize * 0.45f, 0f, cy + jSize * 0.45f,
                intArrayOf(accentBright, accent, accentDeep),
                floatArrayOf(0f, 0.52f, 1f),
                Shader.TileMode.CLAMP,
            )

            val wordSize = minOf(w * 0.145f, h * 0.24f)
            wordPaint.textSize = wordSize
            wordShadowPaint.textSize = wordSize
            glintPaint.textSize = wordSize
            wordShader = LinearGradient(
                0f, cy - wordSize * 0.5f, 0f, cy + wordSize * 0.4f,
                intArrayOf(accentBright, accent, accentDeep),
                floatArrayOf(0f, 0.52f, 1f),
                Shader.TileMode.CLAMP,
            )
            glintShader = LinearGradient(
                -w * 0.22f, 0f, w * 0.22f, h * 0.14f,
                intArrayOf(Color.TRANSPARENT, Color.argb(200, 255, 255, 255), Color.TRANSPARENT),
                floatArrayOf(0f, 0.5f, 1f),
                Shader.TileMode.CLAMP,
            )
        }

        override fun onDraw(canvas: Canvas) {
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 0f || h <= 0f) return
            val cx = w * 0.5f
            val cy = h * 0.5f
            val p = progress.coerceIn(0f, 1f)

            // 1. Ambient radial cinema aura
            val auraAlpha = when {
                p < 0.20f -> p / 0.20f
                p < 0.85f -> 1f
                else -> 1f - (p - 0.85f) / 0.15f * 0.35f
            }.coerceIn(0f, 1f)
            auraPaint.shader = auraShader
            auraPaint.alpha = (255 * auraAlpha).toInt()
            canvas.drawRect(0f, 0f, w, h, auraPaint)

            // 2. Act 1 & start of Act 2 (0.00..0.45): Iconic 3D Crimson "J" Monogram
            if (p <= 0.45f) {
                val jAlpha: Float
                val jScale: Float
                if (p < 0.28f) {
                    val t = (p / 0.18f).coerceIn(0f, 1f)
                    val e = easeOut(t)
                    jAlpha = e
                    jScale = 0.86f + 0.14f * e
                } else {
                    val t = ((p - 0.28f) / 0.17f).coerceIn(0f, 1f)
                    jAlpha = 1f - t * t
                    jScale = 1.0f + 4.2f * t * t
                }
                if (jAlpha > 0.01f) {
                    val jBase = cy - (jPaint.descent() + jPaint.ascent()) * 0.5f
                    canvas.save()
                    canvas.scale(jScale, jScale, cx, cy)
                    jShadowPaint.alpha = (jAlpha * 170).toInt()
                    canvas.drawText("J", cx + w * 0.006f, jBase + h * 0.012f, jShadowPaint)
                    jPaint.shader = jShader
                    jPaint.alpha = (jAlpha * 255).toInt()
                    canvas.drawText("J", cx, jBase, jPaint)
                    canvas.restore()
                }
            }

            // 3. Act 2 (0.28..0.76): 38 Full-Height Vertical Netflix Light Bars ("Dãy Đèn") + 1 Vignette
            if (p in 0.28f..0.76f) {
                val st = ((p - 0.28f) / 0.48f).coerceIn(0f, 1f)
                val fadeIn = (st / 0.14f).coerceIn(0f, 1f)
                val fadeOut = if (st > 0.65f) 1f - ((st - 0.65f) / 0.35f) else 1f
                val masterAlpha = (fadeIn * fadeOut).coerceIn(0f, 1f)
                val spread = easeOut(st)

                for (i in 0 until barCount) {
                    val perspective = 0.12f + spread * barDepth[i]
                    val x = cx + barOffset[i] * w * perspective
                    val bw = barWidth[i] * w * (0.4f + perspective * 0.9f)
                    if (x + bw * 0.5f < 0f || x - bw * 0.5f > w) continue
                    barPaint.color = barColor[i]
                    barPaint.alpha = (masterAlpha * 215).toInt()
                    canvas.drawRect(x - bw * 0.5f, 0f, x + bw * 0.5f, h, barPaint)
                    if (barCore[i]) {
                        val cw = bw * 0.22f
                        corePaint.color = Color.WHITE
                        corePaint.alpha = (masterAlpha * 115).toInt()
                        canvas.drawRect(x - cw * 0.5f, 0f, x + cw * 0.5f, h, corePaint)
                    }
                }
                // One shared vertical vignette rect for smooth cinema projection fade top/bottom
                canvas.drawRect(0f, 0f, w, h, vignettePaint)
            }

            // 4. Act 3 & 4 (0.60..1.00): "JUSTIN TV" Wordmark + Diagonal Specular Glint
            if (p >= 0.60f) {
                val appear = ((p - 0.60f) / 0.16f).coerceIn(0f, 1f)
                val scale = when {
                    p < 0.76f -> 0.92f + 0.06f * easeOut(appear)
                    p < 0.90f -> 0.98f + 0.06f * ((p - 0.76f) / 0.14f)
                    else -> 1.04f + 0.08f * easeOut((p - 0.90f) / 0.10f)
                }
                val textAlpha = (easeOut(appear) * 255f).toInt().coerceIn(0, 255)
                val baseline = cy - (wordPaint.descent() + wordPaint.ascent()) * 0.5f

                canvas.save()
                canvas.scale(scale, scale, cx, cy)

                wordShadowPaint.alpha = (textAlpha * 0.72f).toInt()
                canvas.drawText(BRAND_TEXT, cx, baseline + h * 0.008f, wordShadowPaint)

                wordPaint.shader = wordShader
                wordPaint.alpha = textAlpha
                canvas.drawText(BRAND_TEXT, cx, baseline, wordPaint)

                if (p in 0.68f..0.90f) {
                    val gt = ((p - 0.68f) / 0.22f).coerceIn(0f, 1f)
                    val gx = cx - w * 0.45f + w * 0.90f * gt
                    glintMatrix.setTranslate(gx, 0f)
                    glintShader?.setLocalMatrix(glintMatrix)
                    glintPaint.shader = glintShader
                    glintPaint.alpha = (sin(gt * Math.PI) * 215).toInt()
                    canvas.drawText(BRAND_TEXT, cx, baseline, glintPaint)
                }
                canvas.restore()
            }

            // 5. Sleek shimmer loading bar if WebView is still finishing initial render
            if (waitingForPage) {
                val barW = w * 0.18f
                val barH = h * 0.005f
                val bx = cx - barW * 0.5f
                val by = cy + h * 0.15f
                canvas.drawRoundRect(bx, by, bx + barW, by + barH, barH, barH, barTrackPaint)
                val segW = barW * 0.38f
                val sx = bx + (barW - segW) * shimmerPhase
                canvas.drawRoundRect(sx, by, sx + segW, by + barH, barH, barH, shimmerBarPaint)
            }
        }
    }

    companion object {
        private const val BRAND_TEXT = "JUSTIN TV"
        internal const val INTRO_DURATION_MS = 2850L
        internal const val FADE_DURATION_MS = 350L

        internal fun computeProgress(elapsedMs: Long, durationMs: Long = INTRO_DURATION_MS): Float =
            if (durationMs <= 0L) 1f else (elapsedMs.toFloat() / durationMs.toFloat()).coerceIn(0f, 1f)

        internal fun computeFadeAlpha(elapsedMs: Long, durationMs: Long = FADE_DURATION_MS): Float {
            val t = computeProgress(elapsedMs, durationMs)
            val eased = 1f - (1f - t) * (1f - t)
            return (1f - eased).coerceIn(0f, 1f)
        }

        private val ACCENTS = mapOf(
            "red" to 0xFFE50914.toInt(),
            "crimson" to 0xFFD81F3C.toInt(),
            "blue" to 0xFF2F80FF.toInt(),
            "purple" to 0xFF8B5CF6.toInt(),
            "green" to 0xFF1DB954.toInt(),
            "amber" to 0xFFF5A524.toInt(),
            "pink" to 0xFFEC4899.toInt(),
            "white" to 0xFFE5E5E5.toInt(),
        )

        private fun easeOut(t: Float): Float {
            val inv = 1f - t.coerceIn(0f, 1f)
            return 1f - inv * inv * inv
        }

        private fun withAlpha(color: Int, alpha: Int): Int =
            Color.argb(alpha.coerceIn(0, 255), Color.red(color), Color.green(color), Color.blue(color))

        private fun blend(c1: Int, c2: Int, ratio: Float): Int {
            val r = ratio.coerceIn(0f, 1f)
            val inv = 1f - r
            return Color.rgb(
                (Color.red(c1) * inv + Color.red(c2) * r).toInt(),
                (Color.green(c1) * inv + Color.green(c2) * r).toInt(),
                (Color.blue(c1) * inv + Color.blue(c2) * r).toInt(),
            )
        }
    }
}
