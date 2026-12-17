package vn.justindo.tv.player

import android.content.ContentUris
import android.content.Context
import android.net.Uri
import android.util.Log
import androidx.tvprovider.media.tv.Channel
import androidx.tvprovider.media.tv.PreviewProgram
import androidx.tvprovider.media.tv.TvContractCompat
import vn.justindo.tv.core.I18n
import vn.justindo.tv.core.MetaCard
import java.util.concurrent.Executors

data class DeepLinkTarget(
    val type: String,
    val id: String,
    val videoId: String = ""
)

/**
 * Đồng bộ kênh "Justin TV · TOP 10 Hôm Nay" lên màn hình chính Google TV / Android TV
 * thông qua TvContractCompat. Mọi lệnh đều bọc runCatching an toàn trên mọi launcher.
 */
object TvChannelSync {
    private const val TAG = "dxbi-tvchannel"
    private const val PREF_FILE = "tv_channel_prefs"
    private const val KEY_CHANNEL_ID = "top10_channel_id"
    private const val KEY_LAST_SYNC_MS = "top10_last_sync_ms"
    private const val KEY_LAST_SIG = "top10_last_sig"
    private const val SYNC_COOLDOWN_MS = 30 * 60 * 1000L

    private val SAFE_ID_REGEX = Regex("^[a-zA-Z0-9:_-]{2,80}$")
    private val SAFE_VID_REGEX = Regex("^[a-zA-Z0-9:_-]{2,96}$")
    private val worker = Executors.newSingleThreadExecutor()

    fun parseDeepLink(uri: Uri?): DeepLinkTarget? {
        if (uri == null) return null
        return parseDeepLinkParts(uri.scheme, uri.host, uri.pathSegments.orEmpty())
    }

    fun parseDeepLinkParts(
        scheme: String?,
        host: String?,
        segments: List<String>
    ): DeepLinkTarget? {
        if (!scheme.equals("justintv", ignoreCase = true)) return null
        val (type, id, videoId) = when {
            host.equals("detail", ignoreCase = true) && segments.size >= 2 -> {
                Triple(segments[0], segments[1], segments.getOrNull(2).orEmpty())
            }
            segments.size >= 3 && segments[0].equals("detail", ignoreCase = true) -> {
                Triple(segments[1], segments[2], segments.getOrNull(3).orEmpty())
            }
            else -> return null
        }
        if (type != "movie" && type != "series") return null
        if (!SAFE_ID_REGEX.matches(id)) return null
        val safeVid = if (videoId.isNotBlank() && SAFE_VID_REGEX.matches(videoId)) videoId else ""
        return DeepLinkTarget(type = type, id = id, videoId = safeVid)
    }

    fun buildDetailUri(type: String, id: String): Uri =
        Uri.parse("justintv://detail/$type/$id")

    fun syncTop10(context: Context, items: List<MetaCard>) {
        val top = items.filter { it.id.isNotBlank() && SAFE_ID_REGEX.matches(it.id) }.take(10)
        if (top.isEmpty()) return

        val app = context.applicationContext
        val title = I18n.tvChannelTitle
        val sig = "$title|" + top.joinToString(",") { "${it.type}:${it.id}:${it.name}" }
        val prefs = app.getSharedPreferences(PREF_FILE, Context.MODE_PRIVATE)
        val now = System.currentTimeMillis()
        val lastSync = prefs.getLong(KEY_LAST_SYNC_MS, 0L)
        val lastSig = prefs.getString(KEY_LAST_SIG, "")
        if (sig == lastSig && (now - lastSync) < SYNC_COOLDOWN_MS) return

        worker.execute {
            runCatching {
                val resolver = app.contentResolver
                var channelId = prefs.getLong(KEY_CHANNEL_ID, -1L)
                val channelValues = Channel.Builder()
                    .setType(TvContractCompat.Channels.TYPE_PREVIEW)
                    .setDisplayName(title)
                    .setAppLinkIntentUri(Uri.parse("justintv://home"))
                    .setInternalProviderId("justin_top10")
                    .build()
                    .toContentValues()

                if (channelId > 0L) {
                    val uri = TvContractCompat.buildChannelUri(channelId)
                    val updated = runCatching { resolver.update(uri, channelValues, null, null) }.getOrDefault(0)
                    if (updated <= 0) channelId = -1L
                }
                if (channelId <= 0L) {
                    val inserted = resolver.insert(TvContractCompat.Channels.CONTENT_URI, channelValues)
                        ?: return@runCatching
                    channelId = ContentUris.parseId(inserted)
                    if (channelId <= 0L) return@runCatching
                    prefs.edit().putLong(KEY_CHANNEL_ID, channelId).apply()
                    runCatching { TvContractCompat.requestChannelBrowsable(app, channelId) }
                }

                // Xóa chương trình cũ thuộc kênh này trước khi đẩy danh sách TOP 10 mới
                runCatching {
                    resolver.delete(
                        TvContractCompat.PreviewPrograms.CONTENT_URI,
                        "${TvContractCompat.PreviewPrograms.COLUMN_CHANNEL_ID} = ?",
                        arrayOf(channelId.toString())
                    )
                }

                for ((idx, card) in top.withIndex()) {
                    val art = card.poster ?: card.background
                    val builder = PreviewProgram.Builder()
                        .setChannelId(channelId)
                        .setType(
                            if (card.type == "series") TvContractCompat.PreviewPrograms.TYPE_TV_SERIES
                            else TvContractCompat.PreviewPrograms.TYPE_MOVIE
                        )
                        .setTitle(card.name)
                        .setDescription(card.description.orEmpty())
                        .setIntentUri(buildDetailUri(card.type, card.id))
                        .setInternalProviderId("${card.type}:${card.id}")
                        .setWeight(10 - idx)
                        .setPosterArtAspectRatio(TvContractCompat.PreviewPrograms.ASPECT_RATIO_2_3)
                    if (!art.isNullOrBlank() && art.startsWith("http")) {
                        builder.setPosterArtUri(Uri.parse(art))
                    }
                    runCatching {
                        resolver.insert(TvContractCompat.PreviewPrograms.CONTENT_URI, builder.build().toContentValues())
                    }
                }

                prefs.edit()
                    .putLong(KEY_LAST_SYNC_MS, now)
                    .putString(KEY_LAST_SIG, sig)
                    .apply()
            }.onFailure { err ->
                Log.d(TAG, "TV channel sync skipped: ${err.message}")
            }
        }
    }
}
