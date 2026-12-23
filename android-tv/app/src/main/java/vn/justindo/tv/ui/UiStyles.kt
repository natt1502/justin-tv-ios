package vn.justindo.tv.ui

import android.app.Dialog
import android.content.Context
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.res.ResourcesCompat
import vn.justindo.tv.R
import vn.justindo.tv.core.GpuProfile

object UiColors {
    val BG_CANVAS = Color.parseColor("#0B0B0D")
    val BG_SURFACE = Color.parseColor("#16161B")
    val BG_ELEVATED = Color.parseColor("#22222A")
    val ACCENT_RED = Color.parseColor("#E50914")
    val TEXT_PRIMARY = Color.parseColor("#FFFFFF")
    val TEXT_SECONDARY = Color.parseColor("#B3B3BE")
    val IMDB_GOLD = Color.parseColor("#F5C518")
    val BORDER_SUBTLE = Color.argb(22, 255, 255, 255)
}

fun Context.dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

/**
 * Top-biased full-bleed banner ImageView so character heads/faces are never cropped off.
 */
class TopBiasImageView(
    context: Context,
    private val verticalBias: Float = 0.14f
) : ImageView(context) {
    init {
        scaleType = ScaleType.MATRIX
    }

    override fun setFrame(l: Int, t: Int, r: Int, b: Int): Boolean {
        val changed = super.setFrame(l, t, r, b)
        applyTopBiasMatrix()
        return changed
    }

    override fun setImageDrawable(drawable: Drawable?) {
        super.setImageDrawable(drawable)
        applyTopBiasMatrix()
    }

    private fun applyTopBiasMatrix() {
        val d = drawable ?: return
        val dw = d.intrinsicWidth.toFloat()
        val dh = d.intrinsicHeight.toFloat()
        val vw = (width - paddingLeft - paddingRight).toFloat()
        val vh = (height - paddingTop - paddingBottom).toFloat()
        if (dw <= 0f || dh <= 0f || vw <= 0f || vh <= 0f) return

        val scale = maxOf(vw / dw, vh / dh)
        val dx = (vw - dw * scale) * 0.5f
        val dy = (vh - dh * scale) * verticalBias
        imageMatrix = Matrix().apply {
            setScale(scale, scale)
            postTranslate(dx, dy)
        }
    }
}

object UiStyles {
    @Volatile
    private var cachedBebas: Typeface? = null

    fun bebasFont(context: Context): Typeface {
        cachedBebas?.let { return it }
        val loaded = runCatching { ResourcesCompat.getFont(context, R.font.bebas_neue) }.getOrNull()
            ?: Typeface.DEFAULT_BOLD
        cachedBebas = loaded
        return loaded
    }

    fun cardBackground(context: Context, focused: Boolean, radiusDp: Int = 8): LayerDrawable {
        val radius = context.dp(radiusDp).toFloat()
        val outer = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radius
            setColor(UiColors.BG_SURFACE)
            setStroke(
                if (focused) context.dp(3) else context.dp(1),
                if (focused) UiColors.TEXT_PRIMARY else UiColors.BORDER_SUBTLE
            )
        }
        val inner = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = (radius - context.dp(2)).coerceAtLeast(2f)
            setColor(Color.TRANSPARENT)
            setStroke(
                if (focused) context.dp(2) else 0,
                if (focused) Color.BLACK else Color.TRANSPARENT
            )
        }
        val layers = LayerDrawable(arrayOf(outer, inner))
        val pad = if (focused) context.dp(3) else 0
        layers.setLayerInset(1, pad, pad, pad, pad)
        return layers
    }

    fun attachCardFocus(
        view: View,
        radiusDp: Int = 8,
        onFocusChanged: ((Boolean) -> Unit)? = null
    ) {
        view.isFocusable = true
        view.isFocusableInTouchMode = false
        val unfocusedBg = cardBackground(view.context, focused = false, radiusDp = radiusDp)
        val focusedBg = cardBackground(view.context, focused = true, radiusDp = radiusDp)
        view.background = unfocusedBg
        view.setOnFocusChangeListener { v, hasFocus ->
            v.background = if (hasFocus) focusedBg else unfocusedBg
            if (!GpuProfile.lowGpu) {
                val target = if (hasFocus) 1.04f else 1.0f
                v.animate().scaleX(target).scaleY(target).setDuration(120L).start()
            } else {
                v.scaleX = 1.0f
                v.scaleY = 1.0f
            }
            onFocusChanged?.invoke(hasFocus)
        }
    }

    fun pillDrawable(context: Context, fill: Int, strokeColor: Int, strokeDp: Int = 1, radiusDp: Int = 8): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = context.dp(radiusDp).toFloat()
            setColor(fill)
            if (strokeDp > 0) setStroke(context.dp(strokeDp), strokeColor)
        }

    fun createActionButton(
        context: Context,
        label: String,
        primary: Boolean,
        onClick: () -> Unit
    ): TextView = TextView(context).apply {
        text = label
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
        typeface = Typeface.DEFAULT_BOLD
        gravity = Gravity.CENTER
        val padH = context.dp(20)
        val padV = context.dp(10)
        setPadding(padH, padV, padH, padV)
        isFocusable = true
        isFocusableInTouchMode = false
        minHeight = context.dp(42)

        fun applyVisual(hasFocus: Boolean) {
            if (primary) {
                setBackground(
                    pillDrawable(
                        context,
                        fill = if (hasFocus) UiColors.ACCENT_RED else UiColors.TEXT_PRIMARY,
                        strokeColor = if (hasFocus) UiColors.TEXT_PRIMARY else Color.TRANSPARENT,
                        strokeDp = if (hasFocus) 2 else 0,
                        radiusDp = 6
                    )
                )
                setTextColor(if (hasFocus) UiColors.TEXT_PRIMARY else Color.BLACK)
            } else {
                setBackground(
                    pillDrawable(
                        context,
                        fill = if (hasFocus) UiColors.TEXT_PRIMARY else UiColors.BG_ELEVATED,
                        strokeColor = if (hasFocus) UiColors.TEXT_PRIMARY else UiColors.BORDER_SUBTLE,
                        strokeDp = if (hasFocus) 2 else 1,
                        radiusDp = 6
                    )
                )
                setTextColor(if (hasFocus) Color.BLACK else UiColors.TEXT_PRIMARY)
            }
        }
        applyVisual(false)
        setOnFocusChangeListener { _, hasFocus -> applyVisual(hasFocus) }
        setOnClickListener { onClick() }
    }

    fun createChipButton(
        context: Context,
        label: String,
        selected: Boolean = false,
        onClick: () -> Unit
    ): TextView = TextView(context).apply {
        text = label
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
        typeface = if (selected) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
        gravity = Gravity.CENTER
        setPadding(context.dp(14), context.dp(7), context.dp(14), context.dp(7))
        isFocusable = true
        isFocusableInTouchMode = false
        tag = selected

        fun paintChip(hasFocus: Boolean) {
            val isSel = tag as? Boolean ?: false
            val fill = when {
                hasFocus -> UiColors.TEXT_PRIMARY
                isSel -> UiColors.ACCENT_RED
                else -> UiColors.BG_SURFACE
            }
            val border = when {
                hasFocus -> UiColors.TEXT_PRIMARY
                isSel -> UiColors.ACCENT_RED
                else -> UiColors.BORDER_SUBTLE
            }
            background = pillDrawable(context, fill, border, strokeDp = 1, radiusDp = 18)
            setTextColor(if (hasFocus) Color.BLACK else UiColors.TEXT_PRIMARY)
        }
        paintChip(false)
        setOnFocusChangeListener { _, hasFocus -> paintChip(hasFocus) }
        setOnClickListener { onClick() }
    }

    fun createTvInput(
        context: Context,
        hintText: String,
        isPassword: Boolean = false,
        onSubmit: (() -> Unit)? = null
    ): EditText = EditText(context).apply {
        hint = hintText
        setHintTextColor(UiColors.TEXT_SECONDARY)
        setTextColor(UiColors.TEXT_PRIMARY)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
        setPadding(context.dp(16), context.dp(12), context.dp(16), context.dp(12))
        isSingleLine = true
        inputType = if (isPassword) {
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        } else {
            InputType.TYPE_CLASS_TEXT
        }
        imeOptions = if (onSubmit != null) EditorInfo.IME_ACTION_DONE else EditorInfo.IME_ACTION_NEXT
        isFocusable = true
        isFocusableInTouchMode = false
        showSoftInputOnFocus = false

        fun paintBorder(focused: Boolean) {
            background = pillDrawable(
                context,
                fill = UiColors.BG_SURFACE,
                strokeColor = if (focused) UiColors.TEXT_PRIMARY else UiColors.BORDER_SUBTLE,
                strokeDp = if (focused) 2 else 1,
                radiusDp = 8
            )
        }
        paintBorder(false)
        setOnFocusChangeListener { _, hasFocus ->
            paintBorder(hasFocus)
            if (!hasFocus) {
                isFocusableInTouchMode = false
            }
        }

        fun openKeyboard() {
            isFocusableInTouchMode = true
            requestFocus()
            val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            imm?.showSoftInput(this, InputMethodManager.SHOW_IMPLICIT)
        }

        setOnClickListener { openKeyboard() }
        setOnKeyListener { _, keyCode, event ->
            if (event.action == KeyEvent.ACTION_DOWN &&
                (keyCode == KeyEvent.KEYCODE_DPAD_CENTER || keyCode == KeyEvent.KEYCODE_ENTER)
            ) {
                openKeyboard()
                return@setOnKeyListener true
            }
            false
        }
        setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_DONE || actionId == EditorInfo.IME_ACTION_SEARCH) {
                onSubmit?.invoke()
                true
            } else {
                false
            }
        }
    }

    fun showActionMenuDialog(
        context: Context,
        title: String,
        items: List<String>,
        onSelect: (Int) -> Unit
    ) {
        if (items.isEmpty()) return
        val dialog = Dialog(context)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dialog.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))

        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(context.dp(24), context.dp(20), context.dp(24), context.dp(20))
            background = pillDrawable(context, UiColors.BG_SURFACE, UiColors.BORDER_SUBTLE, 1, 14)
        }
        val titleView = TextView(context).apply {
            text = title
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(UiColors.TEXT_PRIMARY)
        }
        root.addView(titleView, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = context.dp(14)
        })

        val buttons = ArrayList<TextView>(items.size)
        items.forEachIndexed { idx, label ->
            val btn = createActionButton(context, label, primary = false) {
                dialog.dismiss()
                onSelect(idx)
            }.apply {
                gravity = Gravity.START or Gravity.CENTER_VERTICAL
                setOnKeyListener { _, keyCode, event ->
                    if (event.action == KeyEvent.ACTION_DOWN) {
                        if (idx == 0 && keyCode == KeyEvent.KEYCODE_DPAD_UP) return@setOnKeyListener true
                        if (idx == items.lastIndex && keyCode == KeyEvent.KEYCODE_DPAD_DOWN) return@setOnKeyListener true
                    }
                    false
                }
            }
            buttons.add(btn)
            root.addView(btn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                if (idx < items.lastIndex) bottomMargin = context.dp(8)
            })
        }

        dialog.setContentView(root)
        val width = (context.resources.displayMetrics.widthPixels * 0.42f).toInt()
            .coerceIn(context.dp(340), context.dp(500))
        dialog.window?.setLayout(width, ViewGroup.LayoutParams.WRAP_CONTENT)
        dialog.show()
        buttons.firstOrNull()?.post { buttons.first().requestFocus() }
    }
}
