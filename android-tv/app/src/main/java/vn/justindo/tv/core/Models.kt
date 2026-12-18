package vn.justindo.tv.core

import org.json.JSONArray
import org.json.JSONObject

/**
 * Android AOSP's JSONObject.optString(key) returns the literal 4-char string "null"
 * when a JSON property has value `null` (JSONObject.NULL). Always guard with isNull().
 */
fun JSONObject.optNullableString(key: String): String? {
    if (!has(key) || isNull(key)) return null
    val v = optString(key, "").trim()
    return if (v.isEmpty() || v.equals("null", ignoreCase = true)) null else v
}

fun JSONObject.optSafeString(key: String, fallback: String = ""): String =
    optNullableString(key) ?: fallback

data class AuthStatus(
    val loggedIn: Boolean,
    val email: String?,
    val avatar: String?
)

data class MetaCard(
    val id: String,
    val type: String,
    val name: String,
    val poster: String?,
    val background: String?,
    val description: String?,
    val imdbRating: String?,
    val releaseInfo: String?,
    val runtime: String?,
    val genres: List<String>,
    val rank: Int?,
    val videoId: String?,
    val episodeLabel: String?,
    val progressRatio: Double?,
    val timeOffsetMs: Long?,
    val durationMs: Long?
) {
    companion object {
        fun fromJson(o: JSONObject): MetaCard {
            val genres = buildList {
                val g = o.optJSONArray("genres")
                if (g != null) {
                    for (i in 0 until g.length()) {
                        val s = g.optString(i)
                        if (s.isNotBlank()) add(s)
                    }
                }
            }
            return MetaCard(
                id = o.optSafeString("id"),
                type = o.optSafeString("type", "movie"),
                name = o.optSafeString("name"),
                poster = o.optNullableString("poster"),
                background = o.optNullableString("background"),
                description = o.optNullableString("description"),
                imdbRating = o.optNullableString("imdbRating"),
                releaseInfo = o.optNullableString("releaseInfo")?.trimEnd('-', '–', '—', ' ')?.ifBlank { null },
                runtime = o.optNullableString("runtime"),
                genres = genres,
                rank = if (o.has("rank") && !o.isNull("rank")) o.optInt("rank") else null,
                videoId = o.optNullableString("videoId"),
                episodeLabel = o.optNullableString("episodeLabel"),
                progressRatio = if (o.has("progressRatio") && !o.isNull("progressRatio")) o.optDouble("progressRatio") else null,
                timeOffsetMs = if (o.has("timeOffsetMs") && !o.isNull("timeOffsetMs")) o.optLong("timeOffsetMs") else null,
                durationMs = if (o.has("durationMs") && !o.isNull("durationMs")) o.optLong("durationMs") else null
            )
        }

        fun listFrom(arr: JSONArray?): List<MetaCard> {
            if (arr == null) return emptyList()
            return buildList(arr.length()) {
                for (i in 0 until arr.length()) {
                    arr.optJSONObject(i)?.let { add(fromJson(it)) }
                }
            }
        }
    }
}

data class CatalogRow(
    val id: String,
    val title: String,
    val kind: String,
    val items: List<MetaCard>
)

data class HomeData(
    val spotlight: List<MetaCard>,
    val continueWatching: List<MetaCard>,
    val myList: List<MetaCard>,
    val top10Movies: List<MetaCard>,
    val top10Series: List<MetaCard>,
    val rows: List<CatalogRow>
) {
    companion object {
        fun fromJson(o: JSONObject): HomeData {
            val rowsArr = o.optJSONArray("rows")
            val rows = buildList {
                if (rowsArr != null) {
                    for (i in 0 until rowsArr.length()) {
                        val r = rowsArr.optJSONObject(i) ?: continue
                        val items = MetaCard.listFrom(r.optJSONArray("items"))
                        if (items.isNotEmpty()) {
                            add(CatalogRow(r.optSafeString("id"), r.optSafeString("title"), r.optSafeString("kind"), items))
                        }
                    }
                }
            }
            return HomeData(
                spotlight = MetaCard.listFrom(o.optJSONArray("spotlight")),
                continueWatching = MetaCard.listFrom(o.optJSONArray("continueWatching")),
                myList = MetaCard.listFrom(o.optJSONArray("myList")),
                top10Movies = MetaCard.listFrom(o.optJSONArray("top10Movies")),
                top10Series = MetaCard.listFrom(o.optJSONArray("top10Series")),
                rows = rows
            )
        }
    }
}

data class EpisodeInfo(
    val id: String,
    val season: Int,
    val episode: Int,
    val title: String,
    val thumbnail: String?,
    val overview: String?,
    val released: String?,
    val progressRatio: Double,
    val watched: Boolean
)

data class ResumeState(
    val videoId: String,
    val timeOffset: Long,
    val duration: Long
)

data class MetaDetail(
    val id: String,
    val type: String,
    val name: String,
    val poster: String?,
    val background: String?,
    val logo: String? = null,
    val description: String,
    val imdbRating: String?,
    val releaseInfo: String?,
    val runtime: String?,
    val runtimeMinutes: Int?,
    val genres: List<String>,
    val cast: List<String>,
    val tmdbId: String?,
    val imdbId: String?,
    val trailerYtId: String? = null,
    val episodes: List<EpisodeInfo>,
    val resume: ResumeState?,
    val inLibrary: Boolean = false
) {
    companion object {
        fun fromJson(o: JSONObject): MetaDetail {
            val epArr = o.optJSONArray("episodes")
            val eps = buildList {
                if (epArr != null) {
                    for (i in 0 until epArr.length()) {
                        val e = epArr.optJSONObject(i) ?: continue
                        add(
                            EpisodeInfo(
                                id = e.optSafeString("id"),
                                season = e.optInt("season", 1),
                                episode = e.optInt("episode", 1),
                                title = e.optSafeString("title"),
                                thumbnail = e.optNullableString("thumbnail"),
                                overview = e.optNullableString("overview"),
                                released = e.optNullableString("released"),
                                progressRatio = e.optDouble("progressRatio", 0.0),
                                watched = e.optBoolean("watched", false)
                            )
                        )
                    }
                }
            }
            val resObj = o.optJSONObject("resume")
            val resume = resObj?.let {
                ResumeState(
                    videoId = it.optString("videoId"),
                    timeOffset = it.optLong("timeOffset", 0L),
                    duration = it.optLong("duration", 0L)
                )
            }
            return MetaDetail(
                id = o.optSafeString("id"),
                type = o.optSafeString("type", "movie"),
                name = o.optSafeString("name"),
                poster = o.optNullableString("poster"),
                background = o.optNullableString("background"),
                logo = o.optNullableString("logo"),
                description = o.optSafeString("description"),
                imdbRating = o.optNullableString("imdbRating"),
                releaseInfo = o.optNullableString("releaseInfo")?.trimEnd('-', '–', '—', ' ')?.ifBlank { null },
                runtime = o.optNullableString("runtime"),
                runtimeMinutes = if (o.has("runtimeMinutes") && !o.isNull("runtimeMinutes")) o.optInt("runtimeMinutes") else null,
                genres = buildList {
                    val g = o.optJSONArray("genres")
                    if (g != null) for (i in 0 until g.length()) {
                        val s = g.optString(i).trim()
                        if (s.isNotEmpty() && !s.equals("null", ignoreCase = true)) add(s)
                    }
                },
                cast = buildList {
                    val c = o.optJSONArray("cast")
                    if (c != null) for (i in 0 until c.length()) {
                        val s = c.optString(i).trim()
                        if (s.isNotEmpty() && !s.equals("null", ignoreCase = true)) add(s)
                    }
                },
                tmdbId = o.optNullableString("tmdbId"),
                imdbId = o.optNullableString("imdbId"),
                trailerYtId = o.optNullableString("trailerYtId"),
                episodes = eps,
                resume = resume,
                inLibrary = o.optBoolean("inLibrary", false)
            )
        }
    }
}

data class StreamItem(
    val id: String,
    val provider: String,
    val title: String,
    val subtitle: String,
    val quality: String,
    val resolutionPx: Int,
    val url: String?,
    val infoHash: String?,
    val fileIdx: Int?,
    val trackers: List<String>,
    val filename: String?,
    val videoSize: Long? = null,
    val sizeLabel: String? = null,
    val detailLine: String? = null,
    val hdrTags: String? = null,
    val hasEmbeddedSubHint: Boolean = false,
    val suppressAutoSub: Boolean = false,
    val headers: JSONObject,
    val isDirectCdn: Boolean,
    val isTorrent: Boolean,
    val seeds: Int,
    val bingeGroup: String?,
    val badge: String?,
    val streamSubs: JSONArray
) {
    companion object {
        fun fromJson(o: JSONObject): StreamItem {
            val trArr = o.optJSONArray("trackers")
            val trackers = buildList {
                if (trArr != null) for (i in 0 until trArr.length()) add(trArr.optString(i))
            }
            return StreamItem(
                id = o.optSafeString("id"),
                provider = o.optSafeString("provider"),
                title = o.optSafeString("title"),
                subtitle = o.optSafeString("subtitle"),
                quality = o.optSafeString("quality", "HD"),
                resolutionPx = o.optInt("resolutionPx", 720),
                url = o.optNullableString("url"),
                infoHash = o.optNullableString("infoHash"),
                fileIdx = if (o.has("fileIdx") && !o.isNull("fileIdx")) o.optInt("fileIdx") else null,
                trackers = trackers,
                filename = o.optNullableString("filename"),
                videoSize = if (o.has("videoSize") && !o.isNull("videoSize")) o.optLong("videoSize").takeIf { it > 0 } else null,
                sizeLabel = o.optNullableString("sizeLabel"),
                detailLine = o.optNullableString("detailLine"),
                hdrTags = o.optNullableString("hdrTags"),
                hasEmbeddedSubHint = o.optBoolean("hasEmbeddedSubHint", false),
                suppressAutoSub = o.optBoolean("suppressAutoSub", false),
                headers = o.optJSONObject("headers") ?: JSONObject(),
                isDirectCdn = o.optBoolean("isDirectCdn", false),
                isTorrent = o.optBoolean("isTorrent", false),
                seeds = o.optInt("seeds", 0),
                bingeGroup = o.optNullableString("bingeGroup"),
                badge = o.optNullableString("badge"),
                streamSubs = o.optJSONArray("streamSubs") ?: JSONArray()
            )
        }
    }
}

data class StreamsResult(
    val quickPick: StreamItem?,
    val streams: List<StreamItem>
) {
    companion object {
        fun fromJson(o: JSONObject): StreamsResult {
            val qp = o.optJSONObject("quickPick")?.let { StreamItem.fromJson(it) }
            val arr = o.optJSONArray("streams")
            val list = buildList {
                if (arr != null) {
                    for (i in 0 until arr.length()) {
                        arr.optJSONObject(i)?.let { add(StreamItem.fromJson(it)) }
                    }
                }
            }
            return StreamsResult(qp, list)
        }
    }
}

data class SubtitleItem(
    val url: String,
    val lang: String,
    val label: String,
    val source: String,
    val start: Boolean,
    val score: Int = 0,
    val isHashMatch: Boolean = false,
    val releaseHint: String? = null
) {
    companion object {
        fun listFrom(arr: JSONArray?): List<SubtitleItem> {
            if (arr == null) return emptyList()
            return buildList(arr.length()) {
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    add(
                        SubtitleItem(
                            url = o.optSafeString("url"),
                            lang = o.optSafeString("lang", "vie"),
                            label = o.optSafeString("label"),
                            source = o.optSafeString("source", "addon"),
                            start = o.optBoolean("start", false),
                            score = o.optInt("score", 0),
                            isHashMatch = o.optBoolean("isHashMatch", false),
                            releaseHint = o.optNullableString("releaseHint")
                        )
                    )
                }
            }
        }
    }
}

data class HlsCleanResult(
    val playlist: String,
    val removedSegments: Int,
    val removedSeconds: Double
)

data class SearchResult(
    val movies: List<MetaCard>,
    val series: List<MetaCard>
)

data class DiscoverCatalog(
    val index: Int,
    val title: String,
    val type: String,
    val genres: List<String>,
    val genreLabels: List<String> = genres
) {
    companion object {
        fun listFrom(arr: JSONArray?): List<DiscoverCatalog> {
            if (arr == null) return emptyList()
            return buildList(arr.length()) {
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val gArr = o.optJSONArray("genres")
                    val genres = buildList {
                        if (gArr != null) for (j in 0 until gArr.length()) add(gArr.optString(j))
                    }
                    val lArr = o.optJSONArray("genreLabels")
                    val labels = if (lArr != null && lArr.length() == genres.size) {
                        buildList { for (j in 0 until lArr.length()) add(lArr.optString(j)) }
                    } else {
                        genres
                    }
                    add(DiscoverCatalog(o.optInt("index"), o.optSafeString("title"), o.optSafeString("type"), genres, labels))
                }
            }
        }
    }
}

data class DiscoverResult(
    val catalogs: List<DiscoverCatalog>,
    val items: List<MetaCard>
)

data class AddonSummary(
    val id: String,
    val name: String,
    val version: String,
    val transportUrl: String,
    val description: String,
    val types: List<String>
) {
    companion object {
        fun listFrom(arr: JSONArray?): List<AddonSummary> {
            if (arr == null) return emptyList()
            return buildList(arr.length()) {
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val tArr = o.optJSONArray("types")
                    val types = buildList {
                        if (tArr != null) for (j in 0 until tArr.length()) {
                            val s = tArr.optString(j).trim()
                            if (s.isNotEmpty() && !s.equals("null", ignoreCase = true)) add(s)
                        }
                    }
                    add(
                        AddonSummary(
                            id = o.optSafeString("id"),
                            name = o.optSafeString("name"),
                            version = o.optSafeString("version"),
                            transportUrl = o.optSafeString("transportUrl"),
                            description = o.optSafeString("description"),
                            types = types
                        )
                    )
                }
            }
        }
    }
}

data class SubtitleStylePrefs(
    val sizePercent: Int = 100,
    val textColorHex: String = "#FFFFFF",
    val styleMode: String = "outline", // "outline" | "box" | "shadow"
    val offsetPercent: Int = 5,
    val bold: Boolean = true
) {
    fun toPlayerJson(): JSONObject {
        val bg = if (styleMode == "box") "#B8000000" else "#00000000"
        val outline = if (styleMode == "outline") "#FF000000" else "#00000000"
        return JSONObject()
            .put("size", sizePercent)
            .put("text", textColorHex)
            .put("background", bg)
            .put("outline", outline)
            .put("bold", bold)
            .put("opacity", 100)
            .put("offset", offsetPercent)
    }

    companion object {
        fun load(context: android.content.Context): SubtitleStylePrefs {
            val p = context.getSharedPreferences("justin_prefs", android.content.Context.MODE_PRIVATE)
            return SubtitleStylePrefs(
                sizePercent = p.getInt("sub_size", 100),
                textColorHex = p.getString("sub_color", "#FFFFFF") ?: "#FFFFFF",
                styleMode = p.getString("sub_mode", "outline") ?: "outline",
                offsetPercent = p.getInt("sub_offset", 5),
                bold = p.getBoolean("sub_bold", true)
            )
        }

        fun save(context: android.content.Context, prefs: SubtitleStylePrefs) {
            context.getSharedPreferences("justin_prefs", android.content.Context.MODE_PRIVATE)
                .edit()
                .putInt("sub_size", prefs.sizePercent)
                .putString("sub_color", prefs.textColorHex)
                .putString("sub_mode", prefs.styleMode)
                .putInt("sub_offset", prefs.offsetPercent)
                .putBoolean("sub_bold", prefs.bold)
                .apply()
        }
    }
}
