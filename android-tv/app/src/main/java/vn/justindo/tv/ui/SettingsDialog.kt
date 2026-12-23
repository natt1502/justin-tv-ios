package vn.justindo.tv.ui

import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.text.SpannableString
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.text.style.RelativeSizeSpan
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import vn.justindo.tv.BuildConfig
import vn.justindo.tv.core.AppLang
import vn.justindo.tv.core.AppUpdater
import vn.justindo.tv.core.GpuProfile
import vn.justindo.tv.core.I18n
import vn.justindo.tv.core.JustinCore
import vn.justindo.tv.core.SubtitleStylePrefs
import vn.justindo.tv.core.runCatchingCancellable
import vn.justindo.tv.player.DubVoiceCatalog
import vn.justindo.tv.player.LiveVoiceDubber
import vn.justindo.tv.player.OfflineSubtitleTranslator
import vn.justindo.tv.player.SubtitleStyleController
import java.net.HttpURLConnection
import java.net.URL

object SettingsDialog {

    fun show(
        context: Context,
        scope: CoroutineScope,
        email: String?,
        onAddonsRefreshed: () -> Unit,
        onLanguageChanged: () -> Unit,
        onLoggedOut: () -> Unit
    ) {
        val dialog = Dialog(context)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dialog.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))

        val outer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(context.dp(26), context.dp(22), context.dp(26), context.dp(22))
            background = UiStyles.pillDrawable(context, UiColors.BG_SURFACE, UiColors.BORDER_SUBTLE, 1, 14)
        }
        val root = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }

        val title = TextView(context).apply {
            text = I18n.settingsTitle
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(UiColors.TEXT_PRIMARY)
        }
        val metaInfo = TextView(context).apply {
            text = "${I18n.settingsVersionLine(BuildConfig.VERSION_NAME)}\n${I18n.settingsAccount(email)}\n${I18n.settingsHardware(GpuProfile.lowGpu)}"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTextColor(UiColors.TEXT_SECONDARY)
            setLineSpacing(0f, 1.28f)
        }

        root.addView(title)
        root.addView(metaInfo, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = context.dp(6)
            bottomMargin = context.dp(14)
        })

        // Nhóm Ngôn ngữ giao diện
        val langHeading = TextView(context).apply {
            text = I18n.settingsLangSection
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(UiColors.ACCENT_RED)
            letterSpacing = 0.06f
        }
        lateinit var langBtn: TextView
        langBtn = UiStyles.createActionButton(context, I18n.settingsLangRow(I18n.current.nativeName), primary = false) {
            showLanguagePicker(context) { chosen ->
                if (chosen != I18n.current) {
                    I18n.set(context, chosen)
                    JustinCore.setLanguageSync(chosen.code)
                    dialog.dismiss()
                    onLanguageChanged()
                }
            }
        }

        // Nhóm tùy chỉnh Phụ đề
        val justinPrefs = context.getSharedPreferences("justin_prefs", Context.MODE_PRIVATE)
        var subPrefs = SubtitleStylePrefs.load(context)
        var bilingualSubOn = justinPrefs.getBoolean("bilingual_sub", false)

        val subHeading = TextView(context).apply {
            text = I18n.settingsSubSection
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(UiColors.ACCENT_RED)
            letterSpacing = 0.06f
        }

        val previewBox = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(context.dp(14), context.dp(10), context.dp(14), context.dp(12))
            background = UiStyles.pillDrawable(context, Color.parseColor("#08080A"), UiColors.BORDER_SUBTLE, 1, 8)
        }
        val positionBadge = TextView(context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            setTextColor(UiColors.TEXT_SECONDARY)
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, context.dp(6))
        }
        val previewText = TextView(context).apply {
            gravity = Gravity.CENTER
            setLineSpacing(0f, 1.18f)
        }
        previewBox.addView(positionBadge)
        previewBox.addView(previewText)

        fun updatePreview() {
            positionBadge.text = "${I18n.subAnchorName(subPrefs.positionAnchor)} · ${I18n.subOffsetName(subPrefs.offsetPercent)}"
            val scale = subPrefs.sizePercent / 100f
            previewText.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f * scale)
            previewText.typeface = if (subPrefs.bold) Typeface.DEFAULT_BOLD else Typeface.DEFAULT

            val opacity = subPrefs.textOpacityPercent.coerceIn(40, 100) / 100f
            val basePrimary = runCatching { Color.parseColor(subPrefs.textColorHex) }.getOrDefault(Color.WHITE)
            val primaryColor = Color.argb(
                (Color.alpha(basePrimary) * opacity).toInt().coerceIn(0, 255),
                Color.red(basePrimary),
                Color.green(basePrimary),
                Color.blue(basePrimary)
            )
            previewText.setTextColor(primaryColor)

            if (!bilingualSubOn) {
                previewText.text = I18n.subPreviewSample
            } else {
                val mainLine = I18n.subPreviewSample
                val origLine = I18n.subPreviewSampleOrig
                val joined = if (subPrefs.bilingualOrder == "original_top") "$origLine\n$mainLine" else "$mainLine\n$origLine"
                val splitIdx = joined.indexOf('\n')
                val (secStart, secEnd) = if (subPrefs.bilingualOrder == "original_top") (0 to splitIdx) else ((splitIdx + 1) to joined.length)
                val baseSec = runCatching { Color.parseColor(subPrefs.bilingualColorHex) }.getOrDefault(Color.parseColor("#D6DCE5"))
                val secColor = Color.argb(
                    (Color.alpha(baseSec) * opacity).toInt().coerceIn(0, 255),
                    Color.red(baseSec),
                    Color.green(baseSec),
                    Color.blue(baseSec)
                )
                val secScale = subPrefs.bilingualScalePercent.coerceIn(50, 120) / 100f
                previewText.text = SpannableStringBuilder(joined).apply {
                    setSpan(RelativeSizeSpan(secScale), secStart, secEnd, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    setSpan(ForegroundColorSpan(secColor), secStart, secEnd, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
            }

            when (subPrefs.styleMode) {
                "box" -> {
                    val boxAlpha = ((255 * subPrefs.boxOpacityPercent.coerceIn(20, 100) + 50) / 100).coerceIn(0, 255)
                    previewText.setBackgroundColor(Color.argb(boxAlpha, 0, 0, 0))
                    previewText.setPadding(context.dp(8), context.dp(3), context.dp(8), context.dp(3))
                    previewText.setShadowLayer(0f, 0f, 0f, Color.TRANSPARENT)
                }
                "shadow" -> {
                    previewText.setBackgroundColor(Color.TRANSPARENT)
                    previewText.setPadding(0, 0, 0, 0)
                    previewText.setShadowLayer(5f, 2f, 2f, Color.BLACK)
                }
                else -> {
                    previewText.setBackgroundColor(Color.TRANSPARENT)
                    previewText.setPadding(0, 0, 0, 0)
                    previewText.setShadowLayer(3f, 0f, 0f, Color.BLACK)
                }
            }
        }
        updatePreview()

        lateinit var defaultSubBtn: TextView
        defaultSubBtn = UiStyles.createActionButton(context, I18n.subDefaultRow(I18n.effectiveSubDisplay(context)), primary = false) {
            showDefaultSubPicker(context) { chosenCode ->
                I18n.setPreferredSubSetting(context, chosenCode)
                defaultSubBtn.text = I18n.subDefaultRow(I18n.effectiveSubDisplay(context))
            }
        }

        lateinit var anchorBtn: TextView
        lateinit var offsetBtn: TextView
        lateinit var sizeBtn: TextView
        lateinit var colorBtn: TextView
        lateinit var opacityBtn: TextView
        lateinit var modeBtn: TextView
        lateinit var boxOpacityBtn: TextView
        lateinit var boldBtn: TextView
        lateinit var bilingualSubBtn: TextView
        lateinit var biOrderBtn: TextView
        lateinit var biScaleBtn: TextView
        lateinit var biColorBtn: TextView
        lateinit var resetSubBtn: TextView

        fun refreshAllSubButtonLabels() {
            anchorBtn.text = "${I18n.subAnchorRow(subPrefs.positionAnchor)} ▸"
            offsetBtn.text = "${I18n.subOffsetRow(subPrefs.offsetPercent)} ▸"
            sizeBtn.text = "${I18n.subSizeRow(subPrefs.sizePercent)} ▸"
            colorBtn.text = "${I18n.subColorRow(subPrefs.textColorHex)} ▸"
            opacityBtn.text = "${I18n.subTextOpacityRow(subPrefs.textOpacityPercent)} ▸"
            modeBtn.text = "${I18n.subModeRow(subPrefs.styleMode)} ▸"
            boxOpacityBtn.text = "${I18n.subBoxOpacityRow(subPrefs.boxOpacityPercent)} ▸"
            boldBtn.text = I18n.subBoldRow(subPrefs.bold)
            bilingualSubBtn.text = I18n.bilingualSubRow(bilingualSubOn)
            biOrderBtn.text = "${I18n.bilingualOrderRow(subPrefs.bilingualOrder)} ▸"
            biScaleBtn.text = "${I18n.bilingualScaleRow(subPrefs.bilingualScalePercent)} ▸"
            biColorBtn.text = "${I18n.bilingualColorRow(subPrefs.bilingualColorHex)} ▸"
            updatePreview()
        }

        anchorBtn = UiStyles.createActionButton(context, "", primary = false) {
            val opts = SubtitleStyleController.ANCHORS.map { it to I18n.subAnchorName(it) }
            showOptionPicker(context, I18n.subAnchorPickerTitle, opts, subPrefs.positionAnchor) { chosen ->
                subPrefs = subPrefs.copy(positionAnchor = chosen)
                SubtitleStylePrefs.save(context, subPrefs)
                refreshAllSubButtonLabels()
            }
        }
        offsetBtn = UiStyles.createActionButton(context, "", primary = false) {
            val offsets = (SubtitleStyleController.SETTINGS_OFFSETS + subPrefs.offsetPercent).distinct().sorted()
            val opts = offsets.map { it.toString() to I18n.subOffsetName(it) }
            showOptionPicker(context, I18n.subOffsetPickerTitle, opts, subPrefs.offsetPercent.toString()) { chosen ->
                subPrefs = subPrefs.copy(offsetPercent = chosen.toIntOrNull() ?: 5)
                SubtitleStylePrefs.save(context, subPrefs)
                refreshAllSubButtonLabels()
            }
        }
        sizeBtn = UiStyles.createActionButton(context, "", primary = false) {
            val sizes = (SubtitleStyleController.SIZES + subPrefs.sizePercent).distinct().sorted()
            val opts = sizes.map { it.toString() to I18n.subSizeName(it) }
            showOptionPicker(context, I18n.subSizePickerTitle, opts, subPrefs.sizePercent.toString()) { chosen ->
                subPrefs = subPrefs.copy(sizePercent = chosen.toIntOrNull() ?: 100)
                SubtitleStylePrefs.save(context, subPrefs)
                refreshAllSubButtonLabels()
            }
        }
        colorBtn = UiStyles.createActionButton(context, "", primary = false) {
            val opts = SubtitleStyleController.COLORS.map { it to I18n.subColorName(it) }
            showOptionPicker(context, I18n.subColorPickerTitle, opts, subPrefs.textColorHex.uppercase()) { chosen ->
                subPrefs = subPrefs.copy(textColorHex = chosen)
                SubtitleStylePrefs.save(context, subPrefs)
                refreshAllSubButtonLabels()
            }
        }
        opacityBtn = UiStyles.createActionButton(context, "", primary = false) {
            val opts = SubtitleStyleController.TEXT_OPACITIES.map { it.toString() to I18n.subTextOpacityName(it) }
            showOptionPicker(context, I18n.subOpacityPickerTitle, opts, subPrefs.textOpacityPercent.toString()) { chosen ->
                subPrefs = subPrefs.copy(textOpacityPercent = chosen.toIntOrNull() ?: 100)
                SubtitleStylePrefs.save(context, subPrefs)
                refreshAllSubButtonLabels()
            }
        }
        modeBtn = UiStyles.createActionButton(context, "", primary = false) {
            val opts = SubtitleStyleController.MODES.map { it to I18n.subModeName(it) }
            showOptionPicker(context, I18n.subModePickerTitle, opts, subPrefs.styleMode) { chosen ->
                subPrefs = subPrefs.copy(styleMode = chosen)
                SubtitleStylePrefs.save(context, subPrefs)
                refreshAllSubButtonLabels()
            }
        }
        boxOpacityBtn = UiStyles.createActionButton(context, "", primary = false) {
            val opts = SubtitleStyleController.BOX_OPACITIES.map { it.toString() to I18n.subBoxOpacityName(it) }
            showOptionPicker(context, I18n.subBoxOpacityPickerTitle, opts, subPrefs.boxOpacityPercent.toString()) { chosen ->
                subPrefs = subPrefs.copy(boxOpacityPercent = chosen.toIntOrNull() ?: 72)
                SubtitleStylePrefs.save(context, subPrefs)
                refreshAllSubButtonLabels()
            }
        }
        boldBtn = UiStyles.createActionButton(context, "", primary = false) {
            subPrefs = subPrefs.copy(bold = !subPrefs.bold)
            SubtitleStylePrefs.save(context, subPrefs)
            refreshAllSubButtonLabels()
        }
        bilingualSubBtn = UiStyles.createActionButton(context, "", primary = false) {
            bilingualSubOn = !bilingualSubOn
            justinPrefs.edit().putBoolean("bilingual_sub", bilingualSubOn).apply()
            refreshAllSubButtonLabels()
        }
        biOrderBtn = UiStyles.createActionButton(context, "", primary = false) {
            val opts = SubtitleStyleController.BILINGUAL_ORDERS.map { it to I18n.bilingualOrderName(it) }
            showOptionPicker(context, I18n.bilingualOrderPickerTitle, opts, subPrefs.bilingualOrder) { chosen ->
                subPrefs = subPrefs.copy(bilingualOrder = chosen)
                SubtitleStylePrefs.save(context, subPrefs)
                refreshAllSubButtonLabels()
            }
        }
        biScaleBtn = UiStyles.createActionButton(context, "", primary = false) {
            val opts = SubtitleStyleController.BILINGUAL_SCALES.map { it.toString() to "$it%" }
            showOptionPicker(context, I18n.bilingualScalePickerTitle, opts, subPrefs.bilingualScalePercent.toString()) { chosen ->
                subPrefs = subPrefs.copy(bilingualScalePercent = chosen.toIntOrNull() ?: 80)
                SubtitleStylePrefs.save(context, subPrefs)
                refreshAllSubButtonLabels()
            }
        }
        biColorBtn = UiStyles.createActionButton(context, "", primary = false) {
            val opts = SubtitleStyleController.BILINGUAL_COLORS.map { it to I18n.subColorName(it) }
            showOptionPicker(context, I18n.bilingualColorPickerTitle, opts, subPrefs.bilingualColorHex.uppercase()) { chosen ->
                subPrefs = subPrefs.copy(bilingualColorHex = chosen)
                SubtitleStylePrefs.save(context, subPrefs)
                refreshAllSubButtonLabels()
            }
        }
        resetSubBtn = UiStyles.createActionButton(context, I18n.subResetDefaultRow, primary = false) {
            subPrefs = SubtitleStylePrefs.DEFAULT
            SubtitleStylePrefs.save(context, subPrefs)
            refreshAllSubButtonLabels()
            Toast.makeText(context, I18n.subResetDoneToast, Toast.LENGTH_SHORT).show()
        }
        refreshAllSubButtonLabels()

        // Nhóm Trình phát & Rạp chiếu
        val cinemaHeading = TextView(context).apply {
            text = I18n.settingsCinemaSection
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(UiColors.ACCENT_RED)
            letterSpacing = 0.06f
        }
        val skipModes = listOf("off", "intro", "all")
        var autoSkipMode = justinPrefs.getString("autoSkip", "off") ?: "off"
        lateinit var autoSkipBtn: TextView
        autoSkipBtn = UiStyles.createActionButton(context, I18n.autoSkipRow(autoSkipMode), primary = false) {
            val idx = skipModes.indexOf(autoSkipMode).let { if (it < 0) 0 else (it + 1) % skipModes.size }
            autoSkipMode = skipModes[idx]
            justinPrefs.edit().putString("autoSkip", autoSkipMode).apply()
            autoSkipBtn.text = I18n.autoSkipRow(autoSkipMode)
        }

        var autoFrameRateOn = justinPrefs.getBoolean("autoFrameRate", false)
        lateinit var autoFrameRateBtn: TextView
        autoFrameRateBtn = UiStyles.createActionButton(context, I18n.autoFrameRateRow(autoFrameRateOn), primary = false) {
            autoFrameRateOn = !autoFrameRateOn
            justinPrefs.edit().putBoolean("autoFrameRate", autoFrameRateOn).apply()
            autoFrameRateBtn.text = I18n.autoFrameRateRow(autoFrameRateOn)
        }

        var hdmiPassthroughOn = justinPrefs.getBoolean("hdmiPassthrough", false)
        lateinit var hdmiPassthroughBtn: TextView
        hdmiPassthroughBtn = UiStyles.createActionButton(context, I18n.hdmiPassthroughRow(hdmiPassthroughOn), primary = false) {
            hdmiPassthroughOn = !hdmiPassthroughOn
            justinPrefs.edit().putBoolean("hdmiPassthrough", hdmiPassthroughOn).apply()
            hdmiPassthroughBtn.text = I18n.hdmiPassthroughRow(hdmiPassthroughOn)
        }

        var offlineAiSubOn = justinPrefs.getBoolean("offline_ai_sub", false)
        lateinit var offlineAiSubBtn: TextView
        offlineAiSubBtn = UiStyles.createActionButton(
            context,
            I18n.offlineAiSubRow(offlineAiSubOn),
            primary = false
        ) {
            offlineAiSubOn = !offlineAiSubOn
            justinPrefs.edit().putBoolean("offline_ai_sub", offlineAiSubOn).apply()
            offlineAiSubBtn.text = I18n.offlineAiSubRow(offlineAiSubOn)
            if (offlineAiSubOn) {
                val targetIso = I18n.effectiveSubIso(context).takeUnless { it == "off" } ?: I18n.current.code
                OfflineSubtitleTranslator.prefetchInBackground("en", targetIso)
                Toast.makeText(context, I18n.offlineAiSubDesc, Toast.LENGTH_LONG).show()
            }
        }

        lateinit var clearOfflineBtn: TextView
        clearOfflineBtn = UiStyles.createActionButton(context, I18n.offlineAiSubClearBtn, primary = false) {
            clearOfflineBtn.isEnabled = false
            scope.launch {
                val deleted = OfflineSubtitleTranslator.clearDownloadedModels()
                if (!dialog.isShowing) return@launch
                clearOfflineBtn.isEnabled = true
                Toast.makeText(context, I18n.offlineAiSubClearedToast(deleted), Toast.LENGTH_SHORT).show()
            }
        }

        var aiDubOn = justinPrefs.getBoolean(LiveVoiceDubber.KEY_ENABLED, false)
        lateinit var aiDubBtn: TextView
        aiDubBtn = UiStyles.createActionButton(context, I18n.aiDubRow(aiDubOn), primary = false) {
            aiDubOn = !aiDubOn
            justinPrefs.edit().putBoolean(LiveVoiceDubber.KEY_ENABLED, aiDubOn).apply()
            aiDubBtn.text = I18n.aiDubRow(aiDubOn)
        }

        var aiDubVoice = DubVoiceCatalog.resolveVoice(justinPrefs.getString(LiveVoiceDubber.KEY_VOICE, LiveVoiceDubber.DEFAULT_VOICE)).id
        lateinit var aiDubVoiceBtn: TextView
        aiDubVoiceBtn = UiStyles.createActionButton(
            context,
            I18n.aiDubVoiceRow(DubVoiceCatalog.resolveVoice(aiDubVoice).shortName),
            primary = false
        ) {
            val opts = DubVoiceCatalog.VOICES.map { it.id to it.displayLabel() }
            showOptionPicker(context, I18n.aiDubVoicePickerTitle, opts, aiDubVoice) { chosen ->
                aiDubVoice = chosen
                justinPrefs.edit().putString(LiveVoiceDubber.KEY_VOICE, chosen).apply()
                aiDubVoiceBtn.text = I18n.aiDubVoiceRow(DubVoiceCatalog.resolveVoice(chosen).shortName)
            }
        }

        var aiDubStyle = DubVoiceCatalog.resolveStyle(justinPrefs.getString(LiveVoiceDubber.KEY_STYLE, LiveVoiceDubber.DEFAULT_STYLE)).id
        lateinit var aiDubStyleBtn: TextView
        aiDubStyleBtn = UiStyles.createActionButton(
            context,
            I18n.aiDubStyleRow(I18n.dubStyleLabel(aiDubStyle)),
            primary = false
        ) {
            val opts = DubVoiceCatalog.STYLES.map { it.id to I18n.dubStyleLabel(it.id) }
            showOptionPicker(context, I18n.aiDubStylePickerTitle, opts, aiDubStyle) { chosen ->
                aiDubStyle = chosen
                justinPrefs.edit().putString(LiveVoiceDubber.KEY_STYLE, chosen).apply()
                aiDubStyleBtn.text = I18n.aiDubStyleRow(I18n.dubStyleLabel(chosen))
            }
        }

        var previewDubber: LiveVoiceDubber? = null
        lateinit var aiDubPreviewBtn: TextView
        aiDubPreviewBtn = UiStyles.createActionButton(context, I18n.aiDubPreviewBtn, primary = false) {
            val dub = previewDubber ?: LiveVoiceDubber(context, scope, { null }).also { previewDubber = it }
            aiDubPreviewBtn.text = I18n.aiDubPreviewLoading
            dub.previewVoice(aiDubVoice, aiDubStyle, I18n.aiDubPreviewSample) { ok ->
                if (!dialog.isShowing) return@previewVoice
                aiDubPreviewBtn.text = I18n.aiDubPreviewBtn
                if (!ok) Toast.makeText(context, I18n.aiDubPreviewError, Toast.LENGTH_SHORT).show()
            }
        }

        val duckSteps = listOf(20, 35, 50)
        var aiDubDuck = justinPrefs.getInt(LiveVoiceDubber.KEY_DUCK_PCT, LiveVoiceDubber.DEFAULT_DUCK_PCT)
        lateinit var aiDubDuckBtn: TextView
        aiDubDuckBtn = UiStyles.createActionButton(context, I18n.aiDubDuckRow(aiDubDuck), primary = false) {
            val idx = duckSteps.indexOf(aiDubDuck).let { if (it < 0) 1 else (it + 1) % duckSteps.size }
            aiDubDuck = duckSteps[idx]
            justinPrefs.edit().putInt(LiveVoiceDubber.KEY_DUCK_PCT, aiDubDuck).apply()
            aiDubDuckBtn.text = I18n.aiDubDuckRow(aiDubDuck)
        }

        var aiDubServerUrl = justinPrefs.getString(LiveVoiceDubber.KEY_SERVER_URL, "")?.trim().orEmpty()
        lateinit var aiDubServerBtn: TextView
        aiDubServerBtn = UiStyles.createActionButton(context, I18n.aiDubServerRow(aiDubServerUrl), primary = false) {
            showDubServerDialog(context, scope, aiDubServerUrl) { updatedUrl ->
                aiDubServerUrl = updatedUrl
                justinPrefs.edit().putString(LiveVoiceDubber.KEY_SERVER_URL, updatedUrl).apply()
                aiDubServerBtn.text = I18n.aiDubServerRow(updatedUrl)
            }
        }

        var aiSubProvider = justinPrefs.getString("aiSubProvider", "off")?.trim().orEmpty()
        var aiSubApiKey = justinPrefs.getString("aiSubApiKey", "")?.trim().orEmpty()
        fun aiSubLabel(): String = when (aiSubProvider) {
            "gemini" -> "Gemini"
            "groq" -> "Groq"
            "openrouter" -> "OpenRouter"
            else -> "Tắt (Google miễn phí)"
        }
        lateinit var aiSubBtn: TextView
        aiSubBtn = UiStyles.createActionButton(context, "🧠 Dịch AI Ngữ Cảnh: ${aiSubLabel()}", primary = false) {
            val opts = listOf(
                "off" to "Tắt (Google miễn phí)",
                "gemini" to "Gemini (Free Tier — xưng hô chuẩn)",
                "groq" to "Groq (Llama 3.3 — siêu nhanh)",
                "openrouter" to "OpenRouter"
            )
            showOptionPicker(context, "Dịch AI Ngữ Cảnh (xưng hô chuẩn phim)", opts, aiSubProvider) { chosen ->
                aiSubProvider = chosen
                justinPrefs.edit().putString("aiSubProvider", chosen).apply()
                aiSubBtn.text = "🧠 Dịch AI Ngữ Cảnh: ${aiSubLabel()}"
            }
        }
        lateinit var aiSubKeyBtn: TextView
        aiSubKeyBtn = UiStyles.createActionButton(
            context,
            if (aiSubApiKey.isBlank()) "🔑 API Key Dịch AI: Chưa nhập" else "🔑 API Key Dịch AI: Đã lưu (${aiSubApiKey.take(6)}…)",
            primary = false
        ) {
            val input = android.widget.EditText(context).apply {
                setText(aiSubApiKey)
                hint = "Dán API Key (Gemini / Groq / OpenRouter)"
                setSingleLine(true)
            }
            android.app.AlertDialog.Builder(context)
                .setTitle("API Key Dịch AI Ngữ Cảnh")
                .setView(input)
                .setPositiveButton("Lưu & Thử dịch") { _, _ ->
                    val key = input.text?.toString()?.trim().orEmpty()
                    aiSubApiKey = key
                    justinPrefs.edit().putString("aiSubApiKey", key).apply()
                    aiSubKeyBtn.text = if (key.isBlank()) "🔑 API Key Dịch AI: Chưa nhập" else "🔑 API Key Dịch AI: Đã lưu (${key.take(6)}…)"
                    if (key.isNotBlank() && aiSubProvider != "off") {
                        scope.launch {
                            val res = runCatching { JustinCore.testAiSubtitle(aiSubProvider, key) }
                            res.onSuccess { sample ->
                                Toast.makeText(context, "OK: ${sample.take(80)}", Toast.LENGTH_LONG).show()
                            }.onFailure { err ->
                                Toast.makeText(context, err.message ?: "Lỗi kiểm tra API Key", Toast.LENGTH_LONG).show()
                            }
                        }
                    }
                }
                .setNegativeButton("Đóng", null)
                .show()
        }

        // Nhóm Hệ thống & Add-on
        val sysHeading = TextView(context).apply {
            text = I18n.settingsSysSection
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(UiColors.ACCENT_RED)
            letterSpacing = 0.06f
        }

        var adBlockOn = justinPrefs.getBoolean("hlsAdBlock", true)
        lateinit var adBlockBtn: TextView
        adBlockBtn = UiStyles.createActionButton(context, I18n.adBlockRow(adBlockOn), primary = false) {
            adBlockOn = !adBlockOn
            justinPrefs.edit().putBoolean("hlsAdBlock", adBlockOn).apply()
            adBlockBtn.text = I18n.adBlockRow(adBlockOn)
        }

        val pluginPrefs = context.getSharedPreferences("plugin-settings", Context.MODE_PRIVATE)
        val dxbiJson = runCatching { JSONObject(pluginPrefs.getString("dxbi", "{}") ?: "{}") }.getOrDefault(JSONObject())
        var splashOn = dxbiJson.optBoolean("splash", true)
        lateinit var splashBtn: TextView
        splashBtn = UiStyles.createActionButton(context, I18n.introRow(splashOn), primary = false) {
            splashOn = !splashOn
            dxbiJson.put("splash", splashOn)
            pluginPrefs.edit().putString("dxbi", dxbiJson.toString()).apply()
            splashBtn.text = I18n.introRow(splashOn)
        }

        val manageAddonsBtn = UiStyles.createActionButton(context, I18n.manageAddonsBtn, primary = false) {
            dialog.dismiss()
            AddonsDialog.show(context, scope, onAddonsRefreshed)
        }
        val iphoneRemoteBtn = UiStyles.createActionButton(context, I18n.iphoneRemoteRow, primary = false) {
            showIphoneRemoteQrDialog(context, scope)
        }

        lateinit var refreshBtn: TextView
        refreshBtn = UiStyles.createActionButton(context, I18n.syncAddonsBtn, primary = false) {
            refreshBtn.isEnabled = false
            refreshBtn.text = I18n.syncingAddons
            scope.launch {
                val res = runCatchingCancellable { JustinCore.refreshAddons() }
                refreshBtn.isEnabled = true
                refreshBtn.text = I18n.syncAddonsBtn
                res.onSuccess { count ->
                    Toast.makeText(context, I18n.syncedAddonsToast(count), Toast.LENGTH_SHORT).show()
                    onAddonsRefreshed()
                    dialog.dismiss()
                }.onFailure { err ->
                    Toast.makeText(context, err.message ?: I18n.addonSyncError, Toast.LENGTH_LONG).show()
                }
            }
        }

        lateinit var otaBtn: TextView
        otaBtn = UiStyles.createActionButton(context, "⬆ ${I18n.otaCheckTitle}", primary = false) {
            otaBtn.isEnabled = false
            otaBtn.text = I18n.otaChecking
            scope.launch {
                val res = runCatchingCancellable { AppUpdater.checkForUpdate(BuildConfig.VERSION_NAME, context) }
                val act = context as? Activity
                if (act != null && (act.isFinishing || act.isDestroyed)) return@launch
                if (dialog.isShowing) {
                    otaBtn.isEnabled = true
                    otaBtn.text = "⬆ ${I18n.otaCheckTitle}"
                }
                res.onSuccess { info ->
                    if (info != null) {
                        AppUpdater.showUpdateDialog(context, scope, info)
                    } else {
                        Toast.makeText(context, I18n.otaUpToDate(BuildConfig.VERSION_NAME), Toast.LENGTH_SHORT).show()
                    }
                }.onFailure {
                    Toast.makeText(context, I18n.otaError, Toast.LENGTH_SHORT).show()
                }
            }
        }

        val logoutBtn = UiStyles.createActionButton(context, I18n.logoutBtn, primary = false) {
            scope.launch {
                runCatching { JustinCore.logout() }
                dialog.dismiss()
                onLoggedOut()
            }
        }

        val closeBtn = UiStyles.createActionButton(context, I18n.close, primary = true) {
            dialog.dismiss()
        }

        val lp = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = context.dp(8)
        }
        val headLp = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = context.dp(4)
            bottomMargin = context.dp(6)
        }

        root.addView(langHeading, headLp)
        root.addView(langBtn, lp)

        root.addView(subHeading, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = context.dp(8)
            bottomMargin = context.dp(6)
        })
        root.addView(previewBox, lp)
        root.addView(defaultSubBtn, lp)
        root.addView(anchorBtn, lp)
        root.addView(offsetBtn, lp)
        root.addView(sizeBtn, lp)
        root.addView(colorBtn, lp)
        root.addView(opacityBtn, lp)
        root.addView(modeBtn, lp)
        root.addView(boxOpacityBtn, lp)
        root.addView(boldBtn, lp)
        root.addView(bilingualSubBtn, lp)
        root.addView(biOrderBtn, lp)
        root.addView(biScaleBtn, lp)
        root.addView(biColorBtn, lp)
        root.addView(resetSubBtn, lp)

        root.addView(cinemaHeading, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = context.dp(10)
            bottomMargin = context.dp(6)
        })
        root.addView(autoSkipBtn, lp)
        root.addView(autoFrameRateBtn, lp)
        root.addView(hdmiPassthroughBtn, lp)
        root.addView(offlineAiSubBtn, lp)
        root.addView(clearOfflineBtn, lp)
        root.addView(aiDubBtn, lp)
        root.addView(aiDubVoiceBtn, lp)
        root.addView(aiDubStyleBtn, lp)
        root.addView(aiDubPreviewBtn, lp)
        root.addView(aiDubDuckBtn, lp)
        root.addView(aiDubServerBtn, lp)
        root.addView(aiSubBtn, lp)
        root.addView(aiSubKeyBtn, lp)

        root.addView(sysHeading, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = context.dp(10)
            bottomMargin = context.dp(6)
        })
        root.addView(manageAddonsBtn, lp)
        root.addView(iphoneRemoteBtn, lp)
        root.addView(adBlockBtn, lp)
        root.addView(splashBtn, lp)
        root.addView(refreshBtn, lp)
        root.addView(otaBtn, lp)
        root.addView(logoutBtn, lp)
        root.addView(closeBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = context.dp(6)
        })

        val scroll = ScrollView(context).apply {
            isVerticalScrollBarEnabled = false
            addView(root)
        }
        langBtn.setOnKeyListener { _, keyCode, event ->
            if (event.action == KeyEvent.ACTION_DOWN && keyCode == KeyEvent.KEYCODE_DPAD_UP) {
                scroll.smoothScrollTo(0, 0)
                return@setOnKeyListener true
            }
            false
        }
        closeBtn.setOnKeyListener { _, keyCode, event ->
            if (event.action == KeyEvent.ACTION_DOWN && keyCode == KeyEvent.KEYCODE_DPAD_DOWN) {
                return@setOnKeyListener true
            }
            false
        }
        outer.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        dialog.setContentView(outer)
        val maxH = (context.resources.displayMetrics.heightPixels * 0.86f).toInt()
        dialog.window?.setLayout(context.dp(560), maxH)
        dialog.window?.setGravity(Gravity.CENTER)
        dialog.setOnDismissListener { previewDubber?.release() }
        dialog.show()
        langBtn.post { langBtn.requestFocus() }
    }

    private fun showLanguagePicker(context: Context, onPicked: (AppLang) -> Unit) {
        val options = AppLang.entries.map { it.code to it.nativeName }
        showOptionPicker(context, I18n.langPickerTitle, options, I18n.current.code) { code ->
            onPicked(AppLang.fromCode(code))
        }
    }

    private fun showDefaultSubPicker(context: Context, onPicked: (String) -> Unit) {
        val current = I18n.getPreferredSubSetting(context)
        val options = buildList {
            add("auto" to I18n.subAutoAppLang(I18n.current.nativeName))
            for (lang in AppLang.entries) add(lang.code to lang.nativeName)
            add("off" to I18n.subDefaultOff)
        }
        showOptionPicker(context, I18n.subPickerTitle, options, current, onPicked)
    }

    private fun showOptionPicker(
        context: Context,
        titleText: String,
        options: List<Pair<String, String>>,
        selectedKey: String,
        onPicked: (String) -> Unit
    ) {
        val picker = Dialog(context)
        picker.requestWindowFeature(Window.FEATURE_NO_TITLE)
        picker.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))

        val box = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(context.dp(24), context.dp(20), context.dp(24), context.dp(20))
            background = UiStyles.pillDrawable(context, UiColors.BG_SURFACE, UiColors.BORDER_SUBTLE, 1, 14)
        }

        val title = TextView(context).apply {
            text = titleText
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18.5f)
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(UiColors.TEXT_PRIMARY)
        }
        box.addView(title, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = context.dp(12)
        })

        var activeView: View? = null
        val rowViews = mutableListOf<TextView>()
        for ((idx, pair) in options.withIndex()) {
            val (key, label) = pair
            val isSel = key == selectedKey
            val display = if (isSel) {
                SpannableString("✓  $label").apply {
                    setSpan(ForegroundColorSpan(UiColors.ACCENT_RED), 0, 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
            } else {
                label
            }
            val btn = UiStyles.createActionButton(context, "", primary = false) {
                picker.dismiss()
                onPicked(key)
            }.apply {
                text = display
                gravity = Gravity.START or Gravity.CENTER_VERTICAL
            }
            btn.setOnKeyListener { _, keyCode, event ->
                if (event.action == KeyEvent.ACTION_DOWN) {
                    if (idx == 0 && keyCode == KeyEvent.KEYCODE_DPAD_UP) return@setOnKeyListener true
                    if (idx == options.size - 1 && keyCode == KeyEvent.KEYCODE_DPAD_DOWN) return@setOnKeyListener true
                }
                false
            }
            if (isSel) activeView = btn
            rowViews += btn
            box.addView(btn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = context.dp(8)
            })
        }

        val closeBtn = UiStyles.createActionButton(context, I18n.close, primary = true) { picker.dismiss() }
        closeBtn.setOnKeyListener { _, keyCode, event ->
            if (event.action == KeyEvent.ACTION_DOWN && keyCode == KeyEvent.KEYCODE_DPAD_DOWN) true else false
        }
        rowViews.lastOrNull()?.setOnKeyListener(null)
        box.addView(closeBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = context.dp(4)
        })

        val scroll = ScrollView(context).apply {
            isVerticalScrollBarEnabled = false
            addView(box)
        }
        picker.setContentView(scroll)
        val maxH = (context.resources.displayMetrics.heightPixels * 0.80f).toInt()
        picker.window?.setLayout(context.dp(440), ViewGroup.LayoutParams.WRAP_CONTENT.coerceAtMost(maxH).let {
            if (options.size > 6) maxH else ViewGroup.LayoutParams.WRAP_CONTENT
        })
        picker.window?.setGravity(Gravity.CENTER)
        picker.show()
        (activeView ?: rowViews.firstOrNull())?.post { (activeView ?: rowViews.firstOrNull())?.requestFocus() }
    }

    private fun showDubServerDialog(
        context: Context,
        scope: CoroutineScope,
        currentUrl: String,
        onSaved: (String) -> Unit
    ) {
        val dlg = Dialog(context)
        dlg.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dlg.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))

        val box = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(context.dp(24), context.dp(20), context.dp(24), context.dp(20))
            background = UiStyles.pillDrawable(context, UiColors.BG_SURFACE, UiColors.BORDER_SUBTLE, 1, 14)
        }
        val title = TextView(context).apply {
            text = I18n.aiDubServerDialogTitle
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18.5f)
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(UiColors.TEXT_PRIMARY)
        }
        val input = UiStyles.createTvInput(context, I18n.aiDubServerHint).apply {
            setText(currentUrl)
        }
        val statusTv = TextView(context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTextColor(UiColors.TEXT_SECONDARY)
            visibility = View.GONE
        }
        val testBtn = UiStyles.createActionButton(context, I18n.aiDubTestBtn, primary = false) {
            statusTv.visibility = View.VISIBLE
            statusTv.setTextColor(UiColors.TEXT_SECONDARY)
            statusTv.text = I18n.otaChecking
            scope.launch {
                val manual = input.text?.toString()?.trim().orEmpty().trimEnd('/')
                val result = runCatchingCancellable {
                    withContext(Dispatchers.IO) {
                        val target = manual.ifBlank { LiveVoiceDubber.discoverLanServer(900) }
                            ?: return@withContext null
                        val conn = (URL("$target/health").openConnection() as HttpURLConnection).apply {
                            connectTimeout = 1800
                            readTimeout = 2500
                        }
                        try {
                            val code = conn.responseCode
                            val body = if (code == 200) conn.inputStream.bufferedReader().readText() else ""
                            if (code == 200 && body.contains("\"ok\":true")) target to body else null
                        } finally {
                            conn.disconnect()
                        }
                    }
                }.getOrNull()
                if (!dlg.isShowing) return@launch
                if (result != null) {
                    if (manual.isBlank()) input.setText(result.first)
                    statusTv.setTextColor(Color.parseColor("#4ADE80"))
                    statusTv.text = "${I18n.aiDubTestOk}\n${result.first}"
                } else {
                    statusTv.setTextColor(Color.parseColor("#F87171"))
                    statusTv.text = I18n.aiDubTestFail
                }
            }
        }
        val saveBtn = UiStyles.createActionButton(context, I18n.aiDubSaveBtn, primary = true) {
            onSaved(input.text?.toString()?.trim().orEmpty().trimEnd('/'))
            dlg.dismiss()
        }
        val closeBtn = UiStyles.createActionButton(context, I18n.close, primary = false) { dlg.dismiss() }

        val lp = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = context.dp(10)
        }
        box.addView(title, lp)
        box.addView(input, lp)
        box.addView(statusTv, lp)
        box.addView(testBtn, lp)
        box.addView(saveBtn, lp)
        box.addView(closeBtn)

        dlg.setContentView(box)
        dlg.window?.setLayout(context.dp(520), ViewGroup.LayoutParams.WRAP_CONTENT)
        dlg.window?.setGravity(Gravity.CENTER)
        dlg.show()
        testBtn.post { testBtn.requestFocus() }
    }

    private fun showIphoneRemoteQrDialog(context: Context, scope: CoroutineScope) {
        val dlg = Dialog(context)
        dlg.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dlg.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(context.dp(24), context.dp(22), context.dp(24), context.dp(20))
            background = UiStyles.pillDrawable(context, UiColors.BG_SURFACE, UiColors.BORDER_SUBTLE, 1, 16)
        }
        val title = TextView(context).apply {
            text = I18n.iphoneRemoteTitle
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(UiColors.TEXT_PRIMARY)
        }
        val hint = TextView(context).apply {
            text = I18n.iphoneRemoteHint
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTextColor(UiColors.TEXT_SECONDARY)
            gravity = Gravity.CENTER
            setPadding(0, context.dp(8), 0, context.dp(12))
        }
        val qrView = android.widget.ImageView(context).apply {
            layoutParams = LinearLayout.LayoutParams(context.dp(210), context.dp(210)).apply {
                bottomMargin = context.dp(10)
            }
        }
        val urlText = TextView(context).apply {
            text = "…"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            typeface = Typeface.MONOSPACE
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, context.dp(14))
        }
        val close = UiStyles.createActionButton(context, I18n.close, primary = true) { dlg.dismiss() }
        root.addView(title)
        root.addView(hint)
        root.addView(qrView)
        root.addView(urlText)
        root.addView(close)
        val scroll = ScrollView(context).apply {
            isFillViewport = true
            addView(root, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        dlg.setContentView(scroll)
        dlg.window?.setLayout(context.dp(460), ViewGroup.LayoutParams.WRAP_CONTENT)
        dlg.show()
        close.post { close.requestFocus() }

        scope.launch {
            val info = runCatchingCancellable {
                val cur = JustinCore.remoteHubInfo()
                if (cur.running && cur.url.isNotBlank()) cur else JustinCore.startRemoteHub(8787)
            }.getOrNull()
            if (!dlg.isShowing) return@launch
            if (info == null || info.url.isBlank()) {
                urlText.text = I18n.librarySyncError
                urlText.setTextColor(Color.parseColor("#F87171"))
                return@launch
            }
            urlText.text = info.url
            renderQrBitmap(info.qrMatrix)?.let { qrView.setImageBitmap(it) }
        }
    }

    private fun renderQrBitmap(rows: List<String>): Bitmap? {
        val n = rows.size
        if (n <= 0) return null
        val scale = 8
        val quiet = 2
        val size = (n + quiet * 2) * scale
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        canvas.drawColor(Color.WHITE)
        val paint = Paint().apply { color = Color.BLACK; style = Paint.Style.FILL }
        for (y in 0 until n) {
            val row = rows[y]
            for (x in 0 until minOf(n, row.length)) {
                if (row[x] == '1') {
                    val left = ((x + quiet) * scale).toFloat()
                    val top = ((y + quiet) * scale).toFloat()
                    canvas.drawRect(left, top, left + scale, top + scale, paint)
                }
            }
        }
        return bmp
    }
}
