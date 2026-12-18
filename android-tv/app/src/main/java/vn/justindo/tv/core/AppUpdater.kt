package vn.justindo.tv.core

import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.util.Log
import android.util.TypedValue
import android.view.KeyEvent
import android.view.ViewGroup
import android.view.Window
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.FileProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import vn.justindo.tv.JustinApp
import vn.justindo.tv.player.DohOkHttpDns
import vn.justindo.tv.ui.UiColors
import vn.justindo.tv.ui.UiStyles
import vn.justindo.tv.ui.dp
import java.io.File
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
    private const val CHECK_INTERVAL_MS = 15L * 60 * 1_000L
    private const val PREF_LAST_CHECK = "ota_last_check_ms"
    private const val PREF_PENDING_APK = "ota_pending_apk_path"
    private const val PREF_DISMISSED_VERSION = "ota_dismissed_version"

    @Volatile
    var latestAvailable: UpdateInfo? = null
        private set

    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(45, TimeUnit.SECONDS)
            .followRedirects(true)
            .dns(DohOkHttpDns())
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
        val clean = raw.trim().removePrefix("v").removePrefix("V").substringBefore('-')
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

    fun parseLatestRustRelease(releasesJson: String, currentVersion: String): UpdateInfo? {
        val arr = runCatching { JSONArray(releasesJson) }.getOrNull() ?: return null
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
            if (!isNewer(tag, currentVersion)) return null

            val cleanVer = tag.removePrefix("v").removePrefix("V")
            val notes = rel.optString("body", "").trim()
            return UpdateInfo(
                version = cleanVer,
                notes = notes,
                downloadUrl = matchedUrl,
                sizeBytes = matchedSize
            )
        }
        return null
    }

    fun cleanupOldApks(context: Context) {
        runCatching {
            val dir = File(context.cacheDir, "updates")
            if (dir.exists()) {
                dir.listFiles()?.forEach { it.deleteRecursively() }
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

    suspend fun checkForUpdate(currentVersion: String): UpdateInfo? = withContext(Dispatchers.IO) {
        val req = Request.Builder()
            .url(GITHUB_RELEASES_API)
            .header("Accept", "application/vnd.github+json")
            .header("User-Agent", "justin-tv/$currentVersion")
            .build()
        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) {
                throw IllegalStateException("HTTP ${resp.code}")
            }
            val body = resp.body?.string().orEmpty()
            val found = parseLatestRustRelease(body, currentVersion)
            latestAvailable = found
            Log.i(TAG, "OTA check complete: current=$currentVersion, found=${found?.version ?: "up-to-date"}")
            found
        }
    }

    fun showUpdateDialog(context: Context, scope: CoroutineScope, info: UpdateInfo) {
        val act = context as? Activity
        if (act != null && (act.isFinishing || act.isDestroyed)) return
        val sizeMb = if (info.sizeBytes > 0L) " (${"%.1f".format(info.sizeBytes / 1_048_576.0)} MB)" else ""
        val message = buildString {
            append("Justin TV v").append(info.version).append(sizeMb)
            if (info.notes.isNotBlank()) {
                append("\n\n").append(info.notes.take(600))
            }
        }
        val dialog = Dialog(context)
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
        val installBtn = UiStyles.createActionButton(context, I18n.otaDownloadInstall, primary = true) {
            dialog.dismiss()
            downloadAndInstall(context, scope, info)
        }
        val laterBtn = UiStyles.createActionButton(context, I18n.otaLater, primary = false) {
            markDismissedVersion(context, info.version)
            dialog.dismiss()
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
            bottomMargin = context.dp(18)
            height = minOf(maxMsgHeight, ViewGroup.LayoutParams.WRAP_CONTENT).let {
                ViewGroup.LayoutParams.WRAP_CONTENT
            }
        })
        msgView.post {
            if (msgScroll.height > maxMsgHeight) {
                msgScroll.layoutParams = (msgScroll.layoutParams as LinearLayout.LayoutParams).apply { height = maxMsgHeight }
            }
        }
        root.addView(installBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = context.dp(8)
        })
        root.addView(laterBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        dialog.setContentView(root)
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
        if (file.exists() && file.length() > 1_000_000L) {
            installApk(appCtx, file)
        }
    }

    private fun downloadAndInstall(context: Context, scope: CoroutineScope, info: UpdateInfo) {
        val appCtx = context.applicationContext
        val runScope = (appCtx as? JustinApp)?.appScope ?: scope
        Toast.makeText(appCtx, I18n.otaDownloading, Toast.LENGTH_LONG).show()
        runScope.launch {
            val fileRes = try {
                val downloaded = withContext(Dispatchers.IO) {
                    val dir = File(appCtx.cacheDir, "updates").apply { mkdirs() }
                    val part = File(dir, "$PRIMARY_ASSET_NAME.part")
                    val target = File(dir, PRIMARY_ASSET_NAME)
                    val req = Request.Builder()
                        .url(info.downloadUrl)
                        .header("User-Agent", "justin-tv/ota")
                        .build()
                    client.newCall(req).execute().use { resp ->
                        if (!resp.isSuccessful) throw IllegalStateException("HTTP ${resp.code}")
                        val body = resp.body ?: throw IllegalStateException("Empty body")
                        body.byteStream().use { input ->
                            part.outputStream().use { output ->
                                input.copyTo(output)
                            }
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
                throw ce
            } catch (t: Throwable) {
                Result.failure(t)
            }
            withContext(Dispatchers.Main) {
                fileRes.onSuccess { apkFile ->
                    installApk(appCtx, apkFile)
                }.onFailure { err ->
                    Log.w(TAG, "OTA download failed", err)
                    Toast.makeText(appCtx, I18n.otaError, Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun installApk(context: Context, apkFile: File) {
        val appCtx = context.applicationContext
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !appCtx.packageManager.canRequestPackageInstalls()) {
            appCtx.getSharedPreferences("justin_prefs", Context.MODE_PRIVATE)
                .edit()
                .putString(PREF_PENDING_APK, apkFile.absolutePath)
                .apply()
            Toast.makeText(appCtx, I18n.otaNeedInstallPerm, Toast.LENGTH_LONG).show()
            val opened = runCatching {
                val permIntent = Intent(
                    Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:${appCtx.packageName}")
                ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                appCtx.startActivity(permIntent)
                true
            }.getOrDefault(false)
            if (!opened) {
                runCatching {
                    val detailsIntent = Intent(
                        Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.parse("package:${appCtx.packageName}")
                    ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    appCtx.startActivity(detailsIntent)
                }
            }
            return
        }
        val uri = FileProvider.getUriForFile(appCtx, "${appCtx.packageName}.fileprovider", apkFile)
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        runCatching {
            appCtx.startActivity(intent)
        }.onFailure { err ->
            Log.w(TAG, "OTA install intent failed", err)
            Toast.makeText(appCtx, I18n.otaError, Toast.LENGTH_LONG).show()
        }
    }
}
