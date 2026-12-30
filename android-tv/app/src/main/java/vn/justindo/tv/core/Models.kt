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
    val bold: Boolean = true,
    val boxOpacityPercent: Int = 72, // 45 | 72 | 90 (72% -> 0xB8)
    val textOpacityPercent: Int = 100, // 100 | 85 | 70
    val positionAnchor: String = "bottom", // "bottom" | "letterbox" | "top"
    val bilingualOrder: String = "translated_top", // "translated_top" | "original_top"
    val bilingualScalePercent: Int = 80, // 65 | 75 | 80 | 90 | 100
    val bilingualColorHex: String = "#D6DCE5" // "#D6DCE5" | "#FFE082" | "#80DEEA" | "#FFFFFF"
) {
    fun toPlayerJson(): JSONObject {
        val boxAlpha = ((255 * boxOpacityPercent.coerceIn(20, 100) + 50) / 100).coerceIn(0, 255)
        val bg = if (styleMode == "box") String.format("#%02X000000", boxAlpha) else "#00000000"
        val outline = if (styleMode == "outline") "#FF000000" else "#00000000"
        return JSONObject()
            .put("size", sizePercent)
            .put("text", textColorHex)
            .put("background", bg)
            .put("outline", outline)
            .put("bold", bold)
            .put("opacity", textOpacityPercent)
            .put("offset", offsetPercent)
            .put("boxOpacity", boxOpacityPercent)
            .put("positionAnchor", positionAnchor)
            .put("bilingualOrder", bilingualOrder)
            .put("bilingualScale", bilingualScalePercent)
            .put("bilingualColor", bilingualColorHex)
    }

    companion object {
        val DEFAULT = SubtitleStylePrefs()

        fun fromPlayerJson(obj: JSONObject): SubtitleStylePrefs {
            val bg = obj.optString("background", "#00000000")
            val outline = obj.optString("outline", "#FF000000")
            val inferredMode = when {
                bg.length >= 9 && bg.substring(1, 3) != "00" -> "box"
                outline.length >= 9 && outline.substring(1, 3) != "00" -> "outline"
                else -> "shadow"
            }
            return SubtitleStylePrefs(
                sizePercent = obj.optInt("size", 100).coerceIn(50, 300),
                textColorHex = obj.optString("text", "#FFFFFF").ifBlank { "#FFFFFF" },
                styleMode = inferredMode,
                offsetPercent = obj.optInt("offset", 5).coerceIn(0, 35),
                bold = obj.optBoolean("bold", true),
                boxOpacityPercent = obj.optInt("boxOpacity", 72).coerceIn(20, 100),
                textOpacityPercent = obj.optInt("opacity", 100).coerceIn(40, 100),
                positionAnchor = obj.optString("positionAnchor", "bottom").ifBlank { "bottom" },
                bilingualOrder = obj.optString("bilingualOrder", "translated_top").ifBlank { "translated_top" },
                bilingualScalePercent = obj.optInt("bilingualScale", 80).coerceIn(50, 120),
                bilingualColorHex = obj.optString("bilingualColor", "#D6DCE5").ifBlank { "#D6DCE5" }
            )
        }

        fun load(context: android.content.Context): SubtitleStylePrefs {
            val p = context.getSharedPreferences("justin_prefs", android.content.Context.MODE_PRIVATE)
            return SubtitleStylePrefs(
                sizePercent = p.getInt("sub_size", 100).coerceIn(50, 300),
                textColorHex = p.getString("sub_color", "#FFFFFF") ?: "#FFFFFF",
                styleMode = p.getString("sub_mode", "outline") ?: "outline",
                offsetPercent = p.getInt("sub_offset", 5).coerceIn(0, 35),
                bold = p.getBoolean("sub_bold", true),
                boxOpacityPercent = p.getInt("sub_box_opacity", 72).coerceIn(20, 100),
                textOpacityPercent = p.getInt("sub_text_opacity", 100).coerceIn(40, 100),
                positionAnchor = p.getString("sub_anchor", "bottom") ?: "bottom",
                bilingualOrder = p.getString("sub_bi_order", "translated_top") ?: "translated_top",
                bilingualScalePercent = p.getInt("sub_bi_scale", 80).coerceIn(50, 120),
                bilingualColorHex = p.getString("sub_bi_color", "#D6DCE5") ?: "#D6DCE5"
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
                .putInt("sub_box_opacity", prefs.boxOpacityPercent)
                .putInt("sub_text_opacity", prefs.textOpacityPercent)
                .putString("sub_anchor", prefs.positionAnchor)
                .putString("sub_bi_order", prefs.bilingualOrder)
                .putInt("sub_bi_scale", prefs.bilingualScalePercent)
                .putString("sub_bi_color", prefs.bilingualColorHex)
                .apply()
        }
    }
}

data class SubAutoSyncResult(
    val status: String,
    val delaySec: Double,
    val scale: Double,
    val score: Double,
    val byWords: Boolean,
    val speedAdjusted: Boolean,
    val referenceLabel: String?,
    val syncedPath: String?
) {
    companion object {
        fun fromJson(o: JSONObject): SubAutoSyncResult = SubAutoSyncResult(
            status = o.optSafeString("status", "unsure"),
            delaySec = o.optDouble("delaySec", 0.0),
            scale = o.optDouble("scale", 1.0),
            score = o.optDouble("score", 0.0),
            byWords = o.optBoolean("byWords", false),
            speedAdjusted = o.optBoolean("speedAdjusted", false),
            referenceLabel = o.optNullableString("referenceLabel"),
            syncedPath = o.optNullableString("syncedPath")
        )
    }
}
