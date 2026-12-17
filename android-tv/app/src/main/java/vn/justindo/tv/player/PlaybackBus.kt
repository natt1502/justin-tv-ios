package vn.justindo.tv.player

import vn.justindo.tv.R

import android.content.Context
import android.content.pm.PackageManager
import org.json.JSONObject
import vn.justindo.tv.core.I18n

/**
 * The player tells the main screen where it is, so Stremio keeps the watch progress.
 *
 * The stream being played and how it closed are kept here rather than in the page or the main
 * screen: Android can restart the page (and MainActivity recreates itself) while a video plays,
 * and the restarted page picks them up from here.
 */
object PlaybackBus {
    interface Listener {
        fun onProgress(positionMs: Long, durationMs: Long, paused: Boolean)
        fun onClosed()
        fun onPartyTick(positionMs: Long, durationMs: Long, paused: Boolean, buffering: Boolean, rate: Float)
        fun onPartyLeave()
    }

    /** The open player, for what the page's watch party asks of it */
    @Volatile
    var player: PlayerActivity? = null

    @Volatile
    var listener: Listener? = null

    /** What the page handed to the player (its route and video included), while it plays */
    @Volatile
    var activePlayback: String? = null
        private set

    @Volatile
    private var pendingClose: String? = null

    data class EpisodeItem(val id: String, val season: Int, val episode: Int, val title: String)

    fun parseEpisodes(arr: org.json.JSONArray?): List<EpisodeItem> {
        if (arr == null || arr.length() == 0) return emptyList()
        val out = ArrayList<EpisodeItem>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val id = o.optString("id")
            if (id.isEmpty()) continue
            val season = if (o.has("s")) o.optInt("s", 1) else o.optInt("season", 1)
            val episode = if (o.has("e")) o.optInt("e", 1) else o.optInt("episode", 1)
            val title = if (o.has("t")) o.optString("t") else o.optString("title")
            out += EpisodeItem(id, season, episode, title)
        }
        return out
    }

    fun formatEpisodeLabel(ep: EpisodeItem): String {
        val t = ep.title.trim()
        val redundant = t.isEmpty() ||
            t.equals("Episode ${ep.episode}", ignoreCase = true) ||
            t.equals("Tập ${ep.episode}", ignoreCase = true) ||
            t.equals("Tập 0${ep.episode}", ignoreCase = true)
        return if (redundant) I18n.episodeShort(ep.episode) else "${I18n.episodeShort(ep.episode)} · $t"
    }

    fun started(json: String) {
        activePlayback = json
        pendingClose = null
    }

    fun closed(positionMs: Long, durationMs: Long, ended: Boolean, error: String?, next: Boolean = false, pickVideoId: String? = null) {
        val stream = try { JSONObject(activePlayback ?: "{}") } catch (_: Exception) { JSONObject() }
        pendingClose = JSONObject()
            .put("timeMs", positionMs)
            .put("durationMs", durationMs)
            .put("ended", ended)
            .put("next", next)
            .put("pickVideoId", pickVideoId ?: JSONObject.NULL)
            .put("error", error ?: JSONObject.NULL)
            .put("hash", stream.optString("hash"))
            .put("videoId", stream.optString("videoId"))
            .toString()
        activePlayback = null
        listener?.onClosed()
    }

    @Synchronized
    fun takePendingClose(): String? = pendingClose.also { pendingClose = null }
}

object BuildConfigVersion {
    fun name(context: Context): String = try {
        context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: "0"
    } catch (_: PackageManager.NameNotFoundException) {
        "0"
    }
}
