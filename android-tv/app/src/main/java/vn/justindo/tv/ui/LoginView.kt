package vn.justindo.tv.ui

import android.content.Context
import android.graphics.Typeface
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import vn.justindo.tv.core.I18n
import vn.justindo.tv.core.JustinCore

class LoginView(
    context: Context,
    private val scope: CoroutineScope,
    private val onLoginSuccess: () -> Unit
) : FrameLayout(context) {

    private val emailInput = UiStyles.createTvInput(context, I18n.loginEmailHint)
    private val passInput = UiStyles.createTvInput(context, I18n.loginPassHint, isPassword = true) { submit() }
    private val statusText = TextView(context).apply {
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
        setTextColor(UiColors.ACCENT_RED)
        visibility = View.GONE
    }
    private val spinner = ProgressBar(context).apply {
        visibility = View.GONE
    }
    private lateinit var loginBtn: TextView

    init {
        setBackgroundColor(UiColors.BG_CANVAS)

        val card = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(context.dp(32), context.dp(28), context.dp(32), context.dp(28))
            background = UiStyles.pillDrawable(context, UiColors.BG_SURFACE, UiColors.BORDER_SUBTLE, 1, 14)
        }

        val brand = TextView(context).apply {
            text = "JUSTIN DO"
            typeface = UiStyles.bebasFont(context)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 40f)
            setTextColor(UiColors.ACCENT_RED)
            letterSpacing = 0.08f
        }
        val subtitle = TextView(context).apply {
            text = I18n.loginSubtitle
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTextColor(UiColors.TEXT_SECONDARY)
            gravity = Gravity.CENTER
        }

        loginBtn = UiStyles.createActionButton(context, I18n.loginSubmit, primary = true) {
            submit()
        }

        val space12 = context.dp(12)
        val space16 = context.dp(16)

        card.addView(brand, LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
        card.addView(subtitle, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
            topMargin = context.dp(6)
            bottomMargin = context.dp(20)
        })
        card.addView(emailInput, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = space12
        })
        card.addView(passInput, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = space16
        })
        card.addView(statusText, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = space12
        })

        val btnRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        btnRow.addView(loginBtn, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        card.addView(btnRow, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        card.addView(spinner, LinearLayout.LayoutParams(context.dp(32), context.dp(32)).apply {
            topMargin = space12
        })

        val hint = TextView(context).apply {
            text = I18n.loginTip
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            setTextColor(UiColors.TEXT_SECONDARY)
            typeface = Typeface.DEFAULT
            gravity = Gravity.CENTER
        }
        card.addView(hint, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
            topMargin = context.dp(14)
        })

        addView(
            card,
            LayoutParams(context.dp(460), LayoutParams.WRAP_CONTENT, Gravity.CENTER)
        )
    }

    fun focusDefault() {
        emailInput.post { emailInput.requestFocus() }
    }

    fun reset() {
        emailInput.setText("")
        passInput.setText("")
        setLoading(false)
        statusText.text = ""
        statusText.visibility = View.GONE
    }

    private fun submit() {
        if (!loginBtn.isEnabled) return
        val email = emailInput.text?.toString()?.trim().orEmpty()
        val pass = passInput.text?.toString().orEmpty()
        if (email.isEmpty() || pass.isEmpty()) {
            showError(I18n.loginEmptyError)
            return
        }
        setLoading(true)
        scope.launch {
            val res = runCatching { JustinCore.login(email, pass) }
            setLoading(false)
            res.onSuccess { st ->
                if (st.loggedIn) {
                    onLoginSuccess()
                } else {
                    showError(I18n.loginSessionError)
                }
            }.onFailure { err ->
                showError(err.message ?: I18n.loginFailedError)
            }
        }
    }

    private fun setLoading(loading: Boolean) {
        loginBtn.isEnabled = !loading
        spinner.visibility = if (loading) View.VISIBLE else View.GONE
        if (loading) statusText.visibility = View.GONE
    }

    private fun showError(msg: String) {
        statusText.text = msg
        statusText.visibility = View.VISIBLE
    }
}
