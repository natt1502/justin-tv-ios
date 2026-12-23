package vn.justindo.tv.core

import android.app.Activity
import android.app.Dialog
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import android.util.TypedValue
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.FileProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import vn.justindo.tv.BuildConfig
import vn.justindo.tv.JustinApp
import vn.justindo.tv.player.DohOkHttpDns
import vn.justindo.tv.ui.UiColors
import vn.justindo.tv.ui.UiStyles
import vn.justindo.tv.ui.dp
import java.io.File
import java.util.Locale
import java.util.concurrent.TimeUnit

data class UpdateInfo(
    val version: String,
    val notes: String,
    val downloadUrl: String,
    val sizeBytes: Long
)

object AppUpdater {
    private const val TAG = "dxbi-ota"
    private const val GITHUB_RELEASES_API =
        "https://api.github.com/repos/natt1502/justin-tv/releases?per_page=10"
    private const val PRIMARY_ASSET_NAME = "justin-tv.apk"
    private const val LEGACY_ASSET_NAME = "justin-tv-rust.apk"
    private const val CHECK_INTERVAL_MS = 2L * 60 * 1_000L
    private const val PREF_LAST_CHECK = "ota_last_check_ms"
    private const val PREF_PENDING_APK = "ota_pending_apk_path"
    private const val PREF_DISMISSED_VERSION = "ota_dismissed_version"
    private const val PREF_RELEASES_ETAG = "ota_releases_etag"
    private const val PREF_RELEASES_CACHE = "ota_releases_cache_json"
    private const val MIN_VALID_APK_BYTES = 1_000_000L
    private const val PROGRESS_UI_INTERVAL_MS = 120L

    @Volatile
    var latestAvailable: UpdateInfo? = null
        private set

    @Volatile
    private var activeDownloadJob: Job? = null

    @Volatile
    private var activeDialog: Dialog? = null

    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(45, TimeUnit.SECONDS)
            .followRedirects(true)
            .dns(DohOkHttpDns.shared)
            .build()
    }

    private val downloadClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .retryOnConnectionFailure(true)
            .dns(DohOkHttpDns.shared)
            .build()
    }

    fun isNewer(remote: String, current: String): Boolean {
        val r = parseSemver(remote) ?: return false
        val c = parseSemver(current) ?: return false
        for (i in 0..2) {
            if (r[i] != c[i]) return r[i] > c[i]
        }
        return false
    }

    private fun parseSemver(raw: String): IntArray? {
        val clean = raw.trim().removePrefix("v").removePrefix("V")
            .substringBefore('+')
            .substringBefore('-')
        if (clean.isEmpty()) return null
        val parts = clean.split('.')
        if (parts.isEmpty()) return null
        val out = IntArray(3)
        for (i in 0 until minOf(3, parts.size)) {
            val num = parts[i].toIntOrNull() ?: return null
            out[i] = num
        }
        return out
    }

    fun apkFileNameForVersion(version: String): String {
        val clean = version.trim().removePrefix("v").removePrefix("V")
            .replace(Regex("""[^0-9A-Za-z._-]"""), "_")
            .ifBlank { "latest" }
        return "justin-tv-$clean.apk"
    }

    fun computeDownloadPercent(downloadedBytes: Long, totalBytes: Long): Int {
        if (totalBytes <= 0L) return -1
        return ((downloadedBytes * 100L) / totalBytes).toInt().coerceIn(0, 100)
    }

    fun isValidDownloadedApk(lengthBytes: Long, expectedSizeBytes: Long): Boolean {
        if (lengthBytes < MIN_VALID_APK_BYTES) return false
        return expectedSizeBytes <= 0L || lengthBytes == expectedSizeBytes
    }

    fun shouldPreservePendingApk(fileName: String, pendingPath: String?): Boolean {
        if (pendingPath.isNullOrBlank()) return false
        return File(pendingPath).name == fileName
    }

    fun parseLatestRustRelease(releasesJson: String, currentVersion: String): UpdateInfo? {
        val arr = runCatching { JSONArray(releasesJson) }.getOrNull() ?: return null
        var best: UpdateInfo? = null
        for (i in 0 until arr.length()) {
            val rel = arr.optJSONObject(i) ?: continue
            if (rel.optBoolean("draft", false) || rel.optBoolean("prerelease", false)) continue
            val tag = rel.optString("tag_name", "").trim()
            if (tag.isEmpty()) continue

            val ver = parseSemver(tag) ?: continue

            val assets = rel.optJSONArray("assets") ?: continue
            var primaryUrl: String? = null
            var primarySize = 0L
            var legacyUrl: String? = null
            var legacySize = 0L
            for (j in 0 until assets.length()) {
                val asset = assets.optJSONObject(j) ?: continue
                val name = asset.optString("name", "")
                val url = asset.optString("browser_download_url", "").takeIf { it.startsWith("https://") }
                    ?: continue
                val size = asset.optLong("size", 0L)
                if (name == PRIMARY_ASSET_NAME && ver[0] >= 3) {
                    primaryUrl = url
                    primarySize = size
                } else if (name == LEGACY_ASSET_NAME) {
                    legacyUrl = url
                    legacySize = size
                }
            }
            val matchedUrl = primaryUrl ?: legacyUrl ?: continue
            val matchedSize = if (primaryUrl != null) primarySize else legacySize
            if (!isNewer(tag, currentVersion)) continue

            val cleanVer = tag.removePrefix("v").removePrefix("V")
            if (best != null && !isNewer(cleanVer, best.version)) continue
            val notes = rel.optString("body", "").trim()
            best = UpdateInfo(
                version = cleanVer,
                notes = notes,
                downloadUrl = matchedUrl,
                sizeBytes = matchedSize
            )
        }
        return best
    }

    fun cleanupOldApks(context: Context) {
        runCatching {
            val appCtx = context.applicationContext
            val prefs = appCtx.getSharedPreferences("justin_prefs", Context.MODE_PRIVATE)
            val pendingPath = prefs.getString(PREF_PENDING_APK, null)
            val pendingFile = pendingPath?.let { File(it) }
            val pendingVer = pendingFile?.name?.removePrefix("justin-tv-")?.removeSuffix(".apk")
            val validPending = pendingFile != null &&
                pendingVer != null &&
                pendingVer != "justin-tv" &&
                isNewer(pendingVer, BuildConfig.VERSION_NAME)
            if (!validPending && pendingPath != null) {
                prefs.edit().remove(PREF_PENDING_APK).apply()
            }
            val keepPath = if (validPending) pendingPath else null
            val dir = File(appCtx.cacheDir, "updates")
            if (dir.exists()) {
                dir.listFiles()?.forEach { child ->
                    if (!shouldPreservePendingApk(child.name, keepPath)) {
                        child.deleteRecursively()
                    }
                }
            }
        }
    }

    fun shouldRunSilentCheck(context: Context): Boolean {
        val prefs = context.getSharedPreferences("justin_prefs", Context.MODE_PRIVATE)
        val last = prefs.getLong(PREF_LAST_CHECK, 0L)
        return System.currentTimeMillis() - last >= CHECK_INTERVAL_MS
    }

    fun markCheckedNow(context: Context) {
        context.getSharedPreferences("justin_prefs", Context.MODE_PRIVATE)
            .edit()
            .putLong(PREF_LAST_CHECK, System.currentTimeMillis())
            .apply()
    }

    fun shouldAutoPrompt(version: String, dismissedVersion: String?): Boolean {
        val clean = version.trim().removePrefix("v").removePrefix("V")
        val dis = dismissedVersion?.trim()?.removePrefix("v")?.removePrefix("V")
        return clean.isNotEmpty() && clean != dis
    }

    fun shouldAutoPrompt(context: Context, version: String): Boolean {
        val dismissed = context.getSharedPreferences("justin_prefs", Context.MODE_PRIVATE)
            .getString(PREF_DISMISSED_VERSION, null)
        return shouldAutoPrompt(version, dismissed)
    }

    fun markDismissedVersion(context: Context, version: String) {
        val clean = version.trim().removePrefix("v").removePrefix("V")
        context.getSharedPreferences("justin_prefs", Context.MODE_PRIVATE)
            .edit()
            .putString(PREF_DISMISSED_VERSION, clean)
            .apply()
    }

    suspend fun checkForUpdate(currentVersion: String, context: Context? = null): UpdateInfo? =
        withContext(Dispatchers.IO) {
            val prefs = context?.applicationContext
                ?.getSharedPreferences("justin_prefs", Context.MODE_PRIVATE)
            val cachedEtag = prefs?.getString(PREF_RELEASES_ETAG, null)?.trim()?.takeIf { it.isNotEmpty() }
            val cachedJson = prefs?.getString(PREF_RELEASES_CACHE, null)?.takeIf { it.isNotBlank() }

            val reqBuilder = Request.Builder()
                .url(GITHUB_RELEASES_API)
                .header("Accept", "application/vnd.github+json")
                .header("User-Agent", "justin-tv/$currentVersion")
            if (cachedEtag != null && cachedJson != null) {
                reqBuilder.header("If-None-Match", cachedEtag)
            }

            client.newCall(reqBuilder.build()).execute().use { resp ->
                if (resp.code == 304 && cachedJson != null) {
                    val found = parseLatestRustRelease(cachedJson, currentVersion)
                    latestAvailable = found
                    Log.i(TAG, "OTA check 304 cached: current=$currentVersion, found=${found?.version ?: "up-to-date"}")
                    return@withContext found
                }
                if (!resp.isSuccessful) {
                    throw IllegalStateException("HTTP ${resp.code}")
                }
                val body = resp.body?.string().orEmpty()
                if (prefs != null && body.isNotBlank()) {
                    val newEtag = resp.header("ETag")?.trim()
                    prefs.edit().apply {
                        if (!newEtag.isNullOrEmpty()) putString(PREF_RELEASES_ETAG, newEtag) else remove(PREF_RELEASES_ETAG)
                        putString(PREF_RELEASES_CACHE, body)
                    }.apply()
                }
                val found = parseLatestRustRelease(body, currentVersion)
                latestAvailable = found
                Log.i(TAG, "OTA check complete: current=$currentVersion, found=${found?.version ?: "up-to-date"}")
                found
            }
        }

    fun showUpdateDialog(context: Context, scope: CoroutineScope, info: UpdateInfo) {
        val act = context as? Activity
        if (act != null && (act.isFinishing || act.isDestroyed)) return
        runCatching { activeDialog?.dismiss() }
        val sizeMb = if (info.sizeBytes > 0L) " (${formatMb(info.sizeBytes)} MB)" else ""
        val message = buildString {
            append("Justin TV v").append(info.version).append(sizeMb)
            if (info.notes.isNotBlank()) {
                append("\n\n").append(info.notes.take(600))
            }
        }
        val dialog = Dialog(context)
        activeDialog = dialog
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dialog.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))

        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(context.dp(26), context.dp(22), context.dp(26), context.dp(22))
            background = UiStyles.pillDrawable(context, UiColors.BG_SURFACE, UiColors.BORDER_SUBTLE, 1, 14)
        }
        val titleView = TextView(context).apply {
            text = I18n.otaPromptTitle(info.version)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 19f)
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(UiColors.TEXT_PRIMARY)
        }
        val msgView = TextView(context).apply {
            text = message
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTextColor(UiColors.TEXT_SECONDARY)
            setLineSpacing(0f, 1.3f)
        }
        val msgScroll = ScrollView(context).apply {
            addView(msgView, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        val progressBox = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
        }
        val statusView = TextView(context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTextColor(UiColors.TEXT_PRIMARY)
            setLineSpacing(0f, 1.25f)
        }
        val progressBar = ProgressBar(context, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progressTintList = ColorStateList.valueOf(UiColors.ACCENT_RED)
            progressBackgroundTintList = ColorStateList.valueOf(UiColors.BG_ELEVATED)
        }
        progressBox.addView(statusView, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = context.dp(6)
        })
        progressBox.addView(progressBar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, context.dp(8)))

        var downloadedFile: File? = null
        var waitingForPerm = false
        var cancelledByUser = false
        lateinit var installBtn: TextView
        lateinit var laterBtn: TextView

        fun isUiAlive(): Boolean {
            if (act != null && (act.isFinishing || act.isDestroyed)) return false
            return dialog.isShowing
        }

        fun tryInstallInDialog(file: File) {
            installApk(
                context = context,
                apkFile = file,
                onNeedPermission = {
                    if (!isUiAlive()) return@installApk
                    waitingForPerm = true
                    progressBox.visibility = View.VISIBLE
                    progressBar.visibility = View.GONE
                    statusView.setTextColor(UiColors.TEXT_PRIMARY)
                    statusView.text = I18n.otaNeedInstallPerm
                    installBtn.isEnabled = true
                    installBtn.alpha = 1f
                    installBtn.text = I18n.otaOpenPermSettings
                    laterBtn.text = I18n.otaLater
                    installBtn.requestFocus()
                },
                onError = { reason ->
                    if (!isUiAlive()) return@installApk
                    waitingForPerm = false
                    progressBox.visibility = View.VISIBLE
                    progressBar.visibility = View.GONE
                    statusView.setTextColor(UiColors.ACCENT_RED)
                    statusView.text = I18n.otaInstallFailed(reason)
                    installBtn.isEnabled = true
                    installBtn.alpha = 1f
                    installBtn.text = I18n.otaOpenInstaller
                    laterBtn.text = I18n.otaLater
                    installBtn.requestFocus()
                }
            )
        }

        fun startDownloadInDialog() {
            val appCtx = context.applicationContext
            val dir = File(appCtx.cacheDir, "updates").apply { mkdirs() }
            val versionedName = apkFileNameForVersion(info.version)
            val target = File(dir, versionedName)
            val part = File(dir, "$versionedName.part")

            if (target.exists() && isValidDownloadedApk(target.length(), info.sizeBytes)) {
                downloadedFile = target
                waitingForPerm = false
                progressBox.visibility = View.VISIBLE
                progressBar.visibility = View.VISIBLE
                progressBar.isIndeterminate = false
                progressBar.progress = 100
                statusView.setTextColor(UiColors.TEXT_PRIMARY)
                statusView.text = I18n.otaInstalling
                installBtn.isEnabled = true
                installBtn.alpha = 1f
                installBtn.text = I18n.otaOpenInstaller
                laterBtn.text = I18n.otaLater
                tryInstallInDialog(target)
                return
            }

            activeDownloadJob?.cancel()
            cancelledByUser = false
            waitingForPerm = false
            downloadedFile = null

            dialog.setCancelable(false)
            progressBox.visibility = View.VISIBLE
            progressBar.visibility = View.VISIBLE
            progressBar.isIndeterminate = info.sizeBytes <= 0L
            progressBar.progress = 0
            statusView.setTextColor(UiColors.TEXT_PRIMARY)
            statusView.text = I18n.otaDownloading
            installBtn.isEnabled = false
            installBtn.alpha = 0.55f
            laterBtn.text = I18n.otaCancel
            laterBtn.requestFocus()

            val runScope = (appCtx as? JustinApp)?.appScope ?: scope
            activeDownloadJob = runScope.launch {
                val fileRes = try {
                    val downloaded = withContext(Dispatchers.IO) {
                        if (part.exists()) part.delete()
                        val req = Request.Builder()
                            .url(info.downloadUrl)
                            .header("User-Agent", "justin-tv/ota")
                            .build()
                        downloadClient.newCall(req).execute().use { resp ->
                            if (!resp.isSuccessful) throw IllegalStateException("HTTP ${resp.code}")
                            val body = resp.body ?: throw IllegalStateException("Empty body")
                            val contentLength = body.contentLength()
                            val expectedTotal = if (info.sizeBytes > 0L) info.sizeBytes else contentLength.coerceAtLeast(0L)
                            val buf = ByteArray(8192)
                            var readTotal = 0L
                            val startedMs = SystemClock.elapsedRealtime()
                            var lastUiMs = 0L
                            body.byteStream().use { input ->
                                part.outputStream().use { output ->
                                    while (true) {
                                        ensureActive()
                                        val n = input.read(buf)
                                        if (n < 0) break
                                        output.write(buf, 0, n)
                                        readTotal += n
                                        val nowMs = SystemClock.elapsedRealtime()
                                        if (nowMs - lastUiMs >= PROGRESS_UI_INTERVAL_MS) {
                                            lastUiMs = nowMs
                                            val elapsedSec = ((nowMs - startedMs).coerceAtLeast(200L)) / 1000.0
                                            val speedStr = formatMbPerSec(readTotal / elapsedSec)
                                            val pct = computeDownloadPercent(readTotal, expectedTotal)
                                            val dlStr = formatMb(readTotal)
                                            val totalStr = if (expectedTotal > 0L) formatMb(expectedTotal) else "?"
                                            statusView.post {
                                                if (!isUiAlive()) return@post
                                                if (pct >= 0) {
                                                    progressBar.isIndeterminate = false
                                                    progressBar.progress = pct
                                                    statusView.text = I18n.otaDownloadProgress(pct, dlStr, totalStr, speedStr)
                                                } else {
                                                    progressBar.isIndeterminate = true
                                                    statusView.text = I18n.otaDownloadProgressIndeterminate(dlStr, speedStr)
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                            if (!isValidDownloadedApk(part.length(), expectedTotal)) {
                                part.delete()
                                throw IllegalStateException("Incomplete APK (${part.length()} / $expectedTotal B)")
                            }
                        }
                        if (target.exists()) target.delete()
                        if (!part.renameTo(target)) {
                            part.copyTo(target, overwrite = true)
                            part.delete()
                        }
                        target
                    }
                    Result.success(downloaded)
                } catch (ce: CancellationException) {
                    runCatching { part.delete() }
                    withContext(Dispatchers.Main) {
                        if (isUiAlive()) {
                            dialog.setCancelable(true)
                            progressBox.visibility = View.GONE
                            installBtn.isEnabled = true
                            installBtn.alpha = 1f
                            installBtn.text = I18n.otaDownloadInstall
                            laterBtn.text = I18n.otaLater
                            if (cancelledByUser) dialog.dismiss()
                        }
                    }
                    throw ce
                } catch (t: Throwable) {
                    runCatching { part.delete() }
                    Result.failure(t)
                }

                withContext(Dispatchers.Main) {
                    if (!isUiAlive()) return@withContext
                    dialog.setCancelable(true)
                    fileRes.onSuccess { apkFile ->
                        downloadedFile = apkFile
                        progressBox.visibility = View.VISIBLE
                        progressBar.visibility = View.VISIBLE
                        progressBar.isIndeterminate = false
                        progressBar.progress = 100
                        statusView.setTextColor(UiColors.TEXT_PRIMARY)
                        statusView.text = I18n.otaInstalling
                        installBtn.isEnabled = true
                        installBtn.alpha = 1f
                        installBtn.text = I18n.otaOpenInstaller
                        laterBtn.text = I18n.otaLater
                        installBtn.requestFocus()
                        tryInstallInDialog(apkFile)
                    }.onFailure { err ->
                        Log.w(TAG, "OTA download failed", err)
                        progressBox.visibility = View.VISIBLE
                        progressBar.visibility = View.GONE
                        statusView.setTextColor(UiColors.ACCENT_RED)
                        statusView.text = I18n.otaDownloadFailed(err.message ?: err.javaClass.simpleName)
                        installBtn.isEnabled = true
                        installBtn.alpha = 1f
                        installBtn.text = I18n.otaRetry
                        laterBtn.text = I18n.otaLater
                        installBtn.requestFocus()
                    }
                }
            }
        }

        installBtn = UiStyles.createActionButton(context, I18n.otaDownloadInstall, primary = true) {
            val ready = downloadedFile
            val hasPerm = Build.VERSION.SDK_INT < Build.VERSION_CODES.O ||
                context.applicationContext.packageManager.canRequestPackageInstalls()
            when {
                waitingForPerm && !hasPerm && ready != null -> {
                    if (!openInstallPermissionSettings(context, ready)) {
                        progressBox.visibility = View.VISIBLE
                        progressBar.visibility = View.GONE
                        statusView.setTextColor(UiColors.ACCENT_RED)
                        statusView.text = I18n.otaInstallFailed("Settings unavailable")
                    }
                }
                ready != null && ready.exists() && isValidDownloadedApk(ready.length(), info.sizeBytes) -> {
                    waitingForPerm = false
                    tryInstallInDialog(ready)
                }
                else -> startDownloadInDialog()
            }
        }
        laterBtn = UiStyles.createActionButton(context, I18n.otaLater, primary = false) {
            val job = activeDownloadJob
            if (job != null && job.isActive) {
                cancelledByUser = true
                job.cancel()
                dialog.dismiss()
            } else {
                markDismissedVersion(context, info.version)
                dialog.dismiss()
            }
        }
        dialog.setOnDismissListener {
            if (activeDialog === dialog) activeDialog = null
            val job = activeDownloadJob
            if (job != null && job.isActive) {
                job.cancel()
            }
        }
        installBtn.setOnKeyListener { _, keyCode, event ->
            if (event.action == KeyEvent.ACTION_DOWN && keyCode == KeyEvent.KEYCODE_DPAD_UP) return@setOnKeyListener true
            false
        }
        laterBtn.setOnKeyListener { _, keyCode, event ->
            if (event.action == KeyEvent.ACTION_DOWN && keyCode == KeyEvent.KEYCODE_DPAD_DOWN) return@setOnKeyListener true
            false
        }

        val maxMsgHeight = (context.resources.displayMetrics.heightPixels * 0.36f).toInt().coerceAtLeast(context.dp(120))
        root.addView(titleView, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = context.dp(10)
        })
        root.addView(msgScroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = context.dp(14)
        })
        msgView.post {
            if (msgScroll.height > maxMsgHeight) {
                msgScroll.layoutParams = (msgScroll.layoutParams as LinearLayout.LayoutParams).apply { height = maxMsgHeight }
            }
        }
        root.addView(progressBox, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = context.dp(14)
        })
        root.addView(installBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = context.dp(8)
        })
        root.addView(laterBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        val outerScroll = ScrollView(context).apply {
            isFillViewport = true
            addView(root, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        dialog.setContentView(outerScroll)
        val width = (context.resources.displayMetrics.widthPixels * 0.48f).toInt()
            .coerceIn(context.dp(380), context.dp(560))
        dialog.window?.setLayout(width, ViewGroup.LayoutParams.WRAP_CONTENT)
        dialog.show()
        installBtn.post { installBtn.requestFocus() }
    }

    fun resumePendingInstallIfReady(context: Context) {
        val appCtx = context.applicationContext
        val prefs = appCtx.getSharedPreferences("justin_prefs", Context.MODE_PRIVATE)
        val pendingPath = prefs.getString(PREF_PENDING_APK, null) ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !appCtx.packageManager.canRequestPackageInstalls()) {
            return
        }
        prefs.edit().remove(PREF_PENDING_APK).apply()
        val file = File(pendingPath)
        if (file.exists() && isValidDownloadedApk(file.length(), 0L)) {
            installApk(context, file)
        }
    }

    private fun openInstallPermissionSettings(context: Context, apkFile: File? = null): Boolean {
        val appCtx = context.applicationContext
        if (apkFile != null) {
            appCtx.getSharedPreferences("justin_prefs", Context.MODE_PRIVATE)
                .edit()
                .putString(PREF_PENDING_APK, apkFile.absolutePath)
                .apply()
        }
        val act = (context as? Activity)?.takeIf { !it.isFinishing && !it.isDestroyed }
        val starter: Context = act ?: appCtx
        val pkgUri = Uri.parse("package:${appCtx.packageName}")
        val intents = listOf(
            Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, pkgUri),
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, pkgUri),
            Intent(Settings.ACTION_SECURITY_SETTINGS)
        )
        for (intent in intents) {
            if (act == null) intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            val launched = runCatching {
                starter.startActivity(intent)
                true
            }.getOrDefault(false)
            if (launched) return true
        }
        return false
    }

    @Suppress("DEPRECATION")
    private fun installApk(
        context: Context,
        apkFile: File,
        onNeedPermission: (() -> Unit)? = null,
        onError: ((String) -> Unit)? = null
    ): Boolean {
        val appCtx = context.applicationContext
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !appCtx.packageManager.canRequestPackageInstalls()) {
            appCtx.getSharedPreferences("justin_prefs", Context.MODE_PRIVATE)
                .edit()
                .putString(PREF_PENDING_APK, apkFile.absolutePath)
                .apply()
            if (onNeedPermission != null) {
                onNeedPermission()
            } else {
                Toast.makeText(appCtx, I18n.otaNeedInstallPerm, Toast.LENGTH_LONG).show()
            }
            openInstallPermissionSettings(context, apkFile)
            return false
        }

        val act = (context as? Activity)?.takeIf { !it.isFinishing && !it.isDestroyed }
        val starter: Context = act ?: appCtx
        val uri = FileProvider.getUriForFile(appCtx, "${appCtx.packageName}.fileprovider", apkFile)

        fun buildViewIntent(): Intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            clipData = ClipData.newRawUri(PRIMARY_ASSET_NAME, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            if (act == null) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }

        fun buildFallbackInstallIntent(): Intent = Intent(Intent.ACTION_INSTALL_PACKAGE).apply {
            data = uri
            clipData = ClipData.newRawUri(PRIMARY_ASSET_NAME, uri)
            putExtra(Intent.EXTRA_NOT_UNKNOWN_SOURCE, true)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            if (act == null) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }

        fun grantMatchingPackages(intent: Intent) {
            runCatching {
                val matches = appCtx.packageManager.queryIntentActivities(intent, 0)
                for (ri in matches) {
                    val pkg = ri.activityInfo?.packageName ?: continue
                    appCtx.grantUriPermission(pkg, uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
            }
        }

        val primaryIntent = buildViewIntent()
        grantMatchingPackages(primaryIntent)
        val primaryErr = runCatching {
            starter.startActivity(primaryIntent)
            return true
        }.exceptionOrNull()

        val fallbackIntent = buildFallbackInstallIntent()
        grantMatchingPackages(fallbackIntent)
        val fallbackErr = runCatching {
            starter.startActivity(fallbackIntent)
            return true
        }.exceptionOrNull()

        val finalErr = fallbackErr ?: primaryErr
        Log.w(TAG, "OTA install intent failed", finalErr)
        val reason = finalErr?.message ?: finalErr?.javaClass?.simpleName ?: "Unknown error"
        if (onError != null) {
            onError(reason)
        } else {
            Toast.makeText(appCtx, I18n.otaInstallFailed(reason), Toast.LENGTH_LONG).show()
        }
        return false
    }

    private fun formatMb(bytes: Long): String = String.format(Locale.US, "%.1f", bytes / 1_048_576.0)
    private fun formatMbPerSec(bytesPerSec: Double): String = String.format(Locale.US, "%.1f", bytesPerSec / 1_048_576.0)
}
