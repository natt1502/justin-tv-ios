package vn.justindo.tv.ui

import android.app.Dialog
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import vn.justindo.tv.core.AddonSummary
import vn.justindo.tv.core.I18n
import vn.justindo.tv.core.JustinCore
import vn.justindo.tv.core.runCatchingCancellable

object AddonsDialog {

    private val PRESET_ADDONS = listOf(
        "Justin VN (Phim Việt)" to "https://justin-vn-streams.docaophuc2004.workers.dev/manifest.json",
        "OpenSubtitles PRO" to "https://opensubtitlesv3-pro.dexter21767.com/eyJsYW5ncyI6WyJ2aWV0bmFtZXNlIiwiZW5nbGlzaCJdLCJzb3VyY2UiOiJhbGwiLCJhaVRyYW5zbGF0ZWQiOnRydWUsImF1dG9BZGp1c3RtZW50IjpmYWxzZX0=/manifest.json",
        "Torrentio" to "https://torrentio.strem.fun/manifest.json",
        "TorrentsDB" to "https://torrentsdb.com/manifest.json",
        "Peerflix" to "https://peerflix.mov/manifest.json",
        "TOP Streaming VN" to "https://top-streaming.stream/manifest.json",
        "OpenSubtitles v3" to "https://opensubtitles-v3.strem.io/manifest.json",
        "Anime Kitsu" to "https://anime-kitsu.strem.fun/manifest.json",
        "Cinemeta" to "https://v3-cinemeta.strem.io/manifest.json"
    )

    fun show(
        context: Context,
        scope: CoroutineScope,
        onChanged: () -> Unit
    ) {
        val dialog = Dialog(context)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dialog.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        val dialogJob = SupervisorJob(scope.coroutineContext[Job])
        val dialogScope = CoroutineScope(scope.coroutineContext + dialogJob)
        dialog.setOnDismissListener { dialogJob.cancel() }

        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(context.dp(26), context.dp(22), context.dp(26), context.dp(22))
            background = UiStyles.pillDrawable(context, UiColors.BG_SURFACE, UiColors.BORDER_SUBTLE, 1, 14)
        }

        val headerRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val title = TextView(context).apply {
            text = I18n.addonsTitle
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(UiColors.TEXT_PRIMARY)
        }
        val closeBtn = UiStyles.createActionButton(context, I18n.close, primary = true) { dialog.dismiss() }
        headerRow.addView(title, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        headerRow.addView(closeBtn)

        val urlRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val urlInput = UiStyles.createTvInput(context, I18n.addonsUrlHint)
        lateinit var installBtn: TextView
        val presetChips = mutableListOf<TextView>()
        var isBusy = false
        val spinner = ProgressBar(context).apply { visibility = View.GONE }
        val listBox = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }

        fun setBusy(busy: Boolean) {
            isBusy = busy
            spinner.visibility = if (busy) View.VISIBLE else View.GONE
            installBtn.isEnabled = !busy
            presetChips.forEach { it.isEnabled = !busy }
        }

        fun renderList(addons: List<AddonSummary>, focusRowIdx: Int = -1) {
            listBox.removeAllViews()
            if (addons.isEmpty()) {
                val empty = TextView(context).apply {
                    text = I18n.addonsEmpty
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                    setTextColor(UiColors.TEXT_SECONDARY)
                    setPadding(0, context.dp(12), 0, context.dp(12))
                }
                listBox.addView(empty)
                if (focusRowIdx >= 0) urlInput.post { urlInput.requestFocus() }
                return
            }
            val removeBtns = ArrayList<TextView>(addons.size)
            for ((idx, ad) in addons.withIndex()) {
                val row = LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(context.dp(12), context.dp(8), context.dp(12), context.dp(8))
                    background = UiStyles.pillDrawable(context, UiColors.BG_ELEVATED, UiColors.BORDER_SUBTLE, 1, 8)
                }
                val info = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
                val nameTv = TextView(context).apply {
                    val cleanVer = ad.version.trim().removePrefix("v").removePrefix("V")
                    val ver = if (cleanVer.isNotBlank()) " v$cleanVer" else ""
                    text = "${ad.name}$ver"
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
                    typeface = Typeface.DEFAULT_BOLD
                    setTextColor(UiColors.TEXT_PRIMARY)
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                }
                val descTv = TextView(context).apply {
                    text = ad.description.ifBlank { ad.transportUrl }
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                    setTextColor(UiColors.TEXT_SECONDARY)
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                }
                info.addView(nameTv)
                info.addView(descTv)

                val isCore = ad.id.contains("cinemeta", ignoreCase = true)
                val removeBtn = UiStyles.createChipButton(
                    context,
                    if (isCore) I18n.addonsDefaultTag else I18n.addonsRemoveBtn,
                    selected = false
                ) {
                    if (isCore) {
                        Toast.makeText(context, I18n.addonsCoreWarn, Toast.LENGTH_SHORT).show()
                        return@createChipButton
                    }
                    if (isBusy) return@createChipButton
                    setBusy(true)
                    dialogScope.launch {
                        val res = runCatchingCancellable { JustinCore.removeAddon(ad.transportUrl) }
                        if (!dialog.isShowing) return@launch
                        setBusy(false)
                        res.onSuccess { updated ->
                            Toast.makeText(context, I18n.addonsRemovedToast(ad.name), Toast.LENGTH_SHORT).show()
                            renderList(updated, focusRowIdx = idx)
                            onChanged()
                        }.onFailure { err ->
                            Toast.makeText(context, err.message ?: I18n.addonsLoadError, Toast.LENGTH_LONG).show()
                        }
                    }
                }
                removeBtns.add(removeBtn)
                row.addView(info, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = context.dp(10)
                })
                row.addView(removeBtn)
                listBox.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    bottomMargin = context.dp(8)
                })
            }
            if (focusRowIdx >= 0 && removeBtns.isNotEmpty()) {
                val targetBtn = removeBtns[focusRowIdx.coerceIn(0, removeBtns.lastIndex)]
                targetBtn.post { targetBtn.requestFocus() }
            }
        }

        fun doInstall(manifestUrl: String) {
            if (isBusy) return
            val trimmed = manifestUrl.trim()
            if (trimmed.isEmpty()) {
                Toast.makeText(context, I18n.addonsUrlHint, Toast.LENGTH_SHORT).show()
                return
            }
            setBusy(true)
            dialogScope.launch {
                val res = runCatchingCancellable { JustinCore.installAddon(trimmed) }
                if (!dialog.isShowing) return@launch
                setBusy(false)
                res.onSuccess { updated ->
                    urlInput.setText("")
                    Toast.makeText(context, I18n.addonsInstalledToast(updated.size), Toast.LENGTH_SHORT).show()
                    renderList(updated)
                    onChanged()
                }.onFailure { err ->
                    Toast.makeText(context, err.message ?: I18n.addonsLoadError, Toast.LENGTH_LONG).show()
                }
            }
        }

        installBtn = UiStyles.createActionButton(context, I18n.addonsInstallBtn, primary = false) {
            doInstall(urlInput.text?.toString().orEmpty())
        }
        urlRow.addView(urlInput, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
            marginEnd = context.dp(8)
        })
        urlRow.addView(installBtn)

        val presetLabel = TextView(context).apply {
            text = I18n.addonsPresetsLabel
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            setTextColor(UiColors.TEXT_SECONDARY)
        }
        val presetRow = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        for ((name, url) in PRESET_ADDONS) {
            val chip = UiStyles.createChipButton(context, "+ $name", false) { doInstall(url) }
            presetChips.add(chip)
            presetRow.addView(chip, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginEnd = context.dp(8)
            })
        }
        val presetScroll = HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            addView(presetRow)
        }

        val installedTitle = TextView(context).apply {
            text = I18n.addonsInstalledLabel
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(UiColors.TEXT_PRIMARY)
        }
        val scroll = ScrollView(context).apply { addView(listBox) }

        root.addView(headerRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = context.dp(12)
        })
        root.addView(urlRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = context.dp(10)
        })
        root.addView(presetLabel, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = context.dp(4)
        })
        root.addView(presetScroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = context.dp(12)
        })
        root.addView(installedTitle, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = context.dp(6)
        })
        root.addView(spinner, LinearLayout.LayoutParams(context.dp(28), context.dp(28)).apply {
            gravity = Gravity.CENTER_HORIZONTAL
            bottomMargin = context.dp(6)
        })
        root.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, context.dp(250)))

        dialog.setContentView(root)
        dialog.window?.setLayout(context.dp(660), ViewGroup.LayoutParams.WRAP_CONTENT)
        dialog.window?.setGravity(Gravity.CENTER)
        dialog.show()
        closeBtn.post { closeBtn.requestFocus() }

        spinner.visibility = View.VISIBLE
        dialogScope.launch {
            val res = runCatchingCancellable { JustinCore.listAddons() }
            if (!dialog.isShowing) return@launch
            spinner.visibility = View.GONE
            res.onSuccess { renderList(it) }
                .onFailure { Toast.makeText(context, it.message ?: I18n.addonsLoadError, Toast.LENGTH_SHORT).show() }
        }
    }
}
