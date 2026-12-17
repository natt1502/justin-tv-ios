package vn.justindo.tv.player

import vn.justindo.tv.R

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.util.Log
import vn.justindo.tv.ui.DetailActivity
import java.util.concurrent.Executors

/**
 * Syncs in-progress movies and series episodes to Android TV's home-screen "Watch Next" channel
 * using the standard AOSP TvContract WatchNextPrograms ContentProvider URI.
 */
object WatchNext {
    private const val TAG = "dxbi-watchnext"
    private val WATCH_NEXT_URI: Uri = Uri.parse("content://android.media.tv/watch_next_program")
    private val worker = Executors.newSingleThreadExecutor()

    fun update(
        context: Context,
        metaType: String,
        metaId: String,
        videoId: String,
        title: String,
        subtitle: String,
        artUrl: String,
        positionMs: Long,
        durationMs: Long,
        ended: Boolean,
    ) {
        if (metaId.isBlank() || durationMs <= 60_000L) return
        val app = context.applicationContext
        val key = "$metaType:$metaId"
        worker.execute {
            runCatching {
                val prefs = app.getSharedPreferences("watch-next", Context.MODE_PRIVATE)
                val savedId = prefs.getLong(key, -1L)
                val finished = ended || positionMs >= (durationMs * 92L / 100L)
                if (finished) {
                    if (savedId > 0L) {
                        app.contentResolver.delete(ContentUris.withAppendedId(WATCH_NEXT_URI, savedId), null, null)
                        prefs.edit().remove(key).apply()
                    }
                    return@runCatching
                }
                if (positionMs < (durationMs * 2L / 100L)) return@runCatching

                val targetId = videoId.ifBlank { metaId }
                val values = ContentValues().apply {
                    put("type", if (metaType == "series") 4 else 0)
                    put("watch_next_type", 0)
                    put("last_engagement_time_utc_millis", System.currentTimeMillis())
                    put("title", title.ifBlank { "Justin TV" })
                    if (subtitle.isNotBlank()) put("short_description", subtitle)
                    if (artUrl.startsWith("http")) {
                        put("poster_art_uri", artUrl)
                        put("poster_art_aspect_ratio", 0)
                    }
                    val launchIntent = Intent(app, DetailActivity::class.java)
                        .putExtra("type", metaType)
                        .putExtra("id", metaId)
                        .putExtra("videoId", targetId)
                    put("intent_uri", launchIntent.toUri(Intent.URI_INTENT_SCHEME))
                    put("internal_provider_id", key)
                    put("internal_provider_data", key.toByteArray())
                    put("duration_millis", durationMs.toInt())
                    put("last_playback_position_millis", positionMs.toInt())
                }

                if (savedId > 0L) {
                    val itemUri = ContentUris.withAppendedId(WATCH_NEXT_URI, savedId)
                    val updated = runCatching { app.contentResolver.update(itemUri, values, null, null) }.getOrDefault(0)
                    if (updated > 0) return@runCatching
                }
                val inserted = app.contentResolver.insert(WATCH_NEXT_URI, values)
                val newId = inserted?.let { runCatching { ContentUris.parseId(it) }.getOrDefault(-1L) } ?: -1L
                if (newId > 0L) prefs.edit().putLong(key, newId).apply()
            }.onFailure { err ->
                Log.d(TAG, "watch next skipped: ${err.message}")
            }
        }
    }

    fun remove(context: Context, metaId: String) {
        val app = context.applicationContext
        val raw = metaId.trim()
        if (raw.isEmpty()) return
        val keys = listOf("movie:$raw", "series:$raw", raw).distinct()
        worker.execute {
            runCatching {
                val prefs = app.getSharedPreferences("watch-next", Context.MODE_PRIVATE)
                val editor = prefs.edit()
                var changed = false
                for (k in keys) {
                    val savedId = prefs.getLong(k, -1L)
                    if (savedId > 0L) {
                        app.contentResolver.delete(ContentUris.withAppendedId(WATCH_NEXT_URI, savedId), null, null)
                        editor.remove(k)
                        changed = true
                    }
                }
                if (changed) editor.apply()
            }.onFailure { err ->
                Log.d(TAG, "watch next remove skipped: ${err.message}")
            }
        }
    }
}
