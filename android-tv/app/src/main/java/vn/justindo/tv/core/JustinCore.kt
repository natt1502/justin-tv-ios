package vn.justindo.tv.core

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

object JustinCore {
    init {
        System.loadLibrary("justin_core")
    }

    @Volatile
    private var initialized = false

    external fun nativeInit(dataDir: String, isLowGpu: Boolean): String

    external fun nativeCall(requestJson: String): String

    fun ensureInit(dataDir: String, isLowGpu: Boolean) {
        if (initialized) return
        synchronized(this) {
            if (!initialized) {
                nativeInit(dataDir, isLowGpu)
                initialized = true
            }
        }
    }

    suspend fun call(cmd: String, payload: JSONObject = JSONObject()): JSONObject = withContext(Dispatchers.IO) {
        val req = JSONObject().put("cmd", cmd).put("payload", payload)
        val raw = nativeCall(req.toString())
        val obj = runCatching { JSONObject(raw) }.getOrNull()
            ?: throw CoreException("PARSE", "Lỗi đọc JSON từ lõi Rust")
        if (!obj.optBoolean("ok", false)) {
            val err = obj.optJSONObject("error")
            throw CoreException(
                err?.optString("code", "ERR") ?: "ERR",
                err?.optString("message", "Lỗi không xác định") ?: "Lỗi không xác định"
            )
        }
        obj.optJSONObject("data") ?: JSONObject()
    }

    fun setLanguageSync(langCode: String) {
        runCatching {
            val req = JSONObject()
                .put("cmd", "set_language")
                .put("payload", JSONObject().put("lang", langCode))
            nativeCall(req.toString())
        }
    }

    suspend fun setLanguage(langCode: String) {
        call("set_language", JSONObject().put("lang", langCode))
    }

    suspend fun authStatus(): AuthStatus {
        val d = call("auth_status")
        return AuthStatus(
            loggedIn = d.optBoolean("loggedIn", false),
            email = d.optNullableString("email"),
            avatar = d.optNullableString("avatar")
        )
    }

    suspend fun login(email: String, password: String): AuthStatus {
        val d = call("auth_login", JSONObject().put("email", email).put("password", password))
        return AuthStatus(
            loggedIn = d.optBoolean("loggedIn", false),
            email = d.optNullableString("email"),
            avatar = d.optNullableString("avatar")
        )
    }

    suspend fun logout() {
        call("auth_logout")
    }

    suspend fun refreshAddons(): Int = call("addons_refresh").optInt("count", 0)

    suspend fun listAddons(): List<AddonSummary> =
        AddonSummary.listFrom(call("addons_list").optJSONArray("addons"))

    suspend fun installAddon(manifestUrl: String): List<AddonSummary> =
        AddonSummary.listFrom(
            call("addons_install", JSONObject().put("manifestUrl", manifestUrl)).optJSONArray("addons")
        )

    suspend fun removeAddon(transportUrl: String): List<AddonSummary> =
        AddonSummary.listFrom(
            call("addons_remove", JSONObject().put("transportUrl", transportUrl)).optJSONArray("addons")
        )

    suspend fun toggleLibrary(
        itemId: String,
        type: String,
        name: String,
        poster: String,
        year: String
    ): Boolean = call(
        "library_toggle",
        JSONObject()
            .put("itemId", itemId)
            .put("type", type)
            .put("name", name)
            .put("poster", poster)
            .put("year", year)
    ).optBoolean("inLibrary", false)

    suspend fun dismissContinueWatching(itemId: String): Boolean =
        call("library_dismiss_continue", JSONObject().put("itemId", itemId))
            .optBoolean("dismissed", false)

    suspend fun markWatched(itemId: String, type: String, name: String): Boolean =
        call(
            "library_mark_watched",
            JSONObject().put("itemId", itemId).put("type", type).put("name", name)
        ).optBoolean("watched", false)

    suspend fun loadSimilar(type: String, genres: List<String>, excludeId: String): List<MetaCard> {
        val arr = JSONArray()
        genres.forEach { arr.put(it) }
        val d = call(
            "similar_load",
            JSONObject().put("type", type).put("genres", arr).put("excludeId", excludeId)
        )
        val items = d.optJSONArray("items") ?: return emptyList()
        return buildList {
            for (i in 0 until items.length()) {
                items.optJSONObject(i)?.let { add(MetaCard.fromJson(it)) }
            }
        }
    }

    data class BootstrapData(
        val auth: AuthStatus,
        val homeCached: Pair<HomeData, Boolean>?,
        val addonsCount: Int
    )

    suspend fun appBootstrap(langCode: String): BootstrapData {
        val d = call("app_bootstrap", JSONObject().put("lang", langCode))
        val authObj = d.optJSONObject("auth") ?: JSONObject()
        val auth = AuthStatus(
            loggedIn = authObj.optBoolean("loggedIn", false),
            email = authObj.optNullableString("email"),
            avatar = authObj.optNullableString("avatar")
        )
        val cachedHome = if (d.optBoolean("cached", false)) {
            d.optJSONObject("home")?.let { HomeData.fromJson(it) to d.optBoolean("stale", true) }
        } else {
            null
        }
        val addonsCount = d.optJSONArray("addons")?.length() ?: 0
        return BootstrapData(auth = auth, homeCached = cachedHome, addonsCount = addonsCount)
    }

    suspend fun loadHomeCached(): Pair<HomeData, Boolean>? {
        val d = call("home_cached")
        if (!d.optBoolean("cached", false)) return null
        val h = d.optJSONObject("home") ?: return null
        return HomeData.fromJson(h) to d.optBoolean("stale", true)
    }

    suspend fun loadHome(): HomeData = HomeData.fromJson(call("home_load"))

    suspend fun loadDetail(type: String, id: String, force: Boolean = false): MetaDetail {
        val p = JSONObject().put("type", type).put("id", id)
        if (force) p.put("force", true)
        return MetaDetail.fromJson(call("detail_load", p))
    }

    suspend fun prefetchDetail(type: String, id: String): Boolean =
        call("detail_prefetch", JSONObject().put("type", type).put("id", id))
            .optBoolean("prefetched", false)

    suspend fun loadSkipSegments(videoId: String, imdbId: String? = null): JSONArray {
        val p = JSONObject().put("videoId", videoId)
        if (!imdbId.isNullOrBlank()) p.put("imdbId", imdbId)
        return call("skip_segments_load", p).optJSONArray("skips") ?: JSONArray()
    }

    suspend fun loadStreams(
        type: String,
        id: String,
        videoId: String,
        title: String,
        tmdbId: String? = null,
        imdbId: String? = null,
        preferredGroup: String? = null,
        forceRefresh: Boolean = false
    ): StreamsResult {
        val p = JSONObject()
            .put("type", type)
            .put("id", id)
            .put("videoId", videoId)
            .put("title", title)
        if (!tmdbId.isNullOrBlank()) p.put("tmdbId", tmdbId)
        if (!imdbId.isNullOrBlank()) p.put("imdbId", imdbId)
        if (!preferredGroup.isNullOrBlank()) p.put("preferredGroup", preferredGroup)
        if (forceRefresh) p.put("forceRefresh", true)
        return StreamsResult.fromJson(call("streams_load", p))
    }

    fun cleanHlsSync(playlist: String, url: String): HlsCleanResult {
        val req = JSONObject()
            .put("cmd", "hls_clean")
            .put("payload", JSONObject().put("playlist", playlist).put("url", url))
        val raw = nativeCall(req.toString())
        val obj = runCatching { JSONObject(raw) }.getOrNull()
        val data = obj?.optJSONObject("data")
        return if (obj?.optBoolean("ok", false) == true && data != null) {
            HlsCleanResult(
                playlist = data.optString("playlist", playlist),
                removedSegments = data.optInt("removedSegments", 0),
                removedSeconds = data.optDouble("removedSeconds", 0.0)
            )
        } else {
            HlsCleanResult(playlist, 0, 0.0)
        }
    }

    suspend fun loadSubtitles(
        type: String,
        videoId: String,
        imdbId: String? = null,
        streamSubs: JSONArray = JSONArray(),
        filename: String? = null,
        videoSize: Long? = null,
        videoHash: String? = null,
        preferredSubLang: String? = null,
        suppressAutoSub: Boolean = false
    ): List<SubtitleItem> {
        val payload = JSONObject()
            .put("type", type)
            .put("videoId", videoId)
            .put("streamSubs", streamSubs)
            .put("suppressAutoSub", suppressAutoSub)
        if (!imdbId.isNullOrBlank()) payload.put("imdbId", imdbId)
        if (!filename.isNullOrBlank()) payload.put("filename", filename)
        if (videoSize != null && videoSize > 0) payload.put("videoSize", videoSize)
        if (!videoHash.isNullOrBlank()) payload.put("videoHash", videoHash)
        if (!preferredSubLang.isNullOrBlank()) payload.put("preferredSubLang", preferredSubLang)
        val d = call("subtitles_load", payload)
        return SubtitleItem.listFrom(d.optJSONArray("subtitles"))
    }

    suspend fun autoSyncSubtitle(
        currentUrl: String,
        currentLang: String,
        playheadSec: Double,
        filename: String? = null,
        videoFps: Double? = null,
        outPath: String? = null,
        candidates: List<JSONObject> = emptyList(),
        mediaType: String? = null,
        videoId: String? = null,
        imdbId: String? = null
    ): SubAutoSyncResult {
        val payload = JSONObject()
            .put("currentUrl", currentUrl)
            .put("currentLang", currentLang)
            .put("playheadSec", playheadSec)
        if (!filename.isNullOrBlank()) payload.put("filename", filename)
        if (videoFps != null && videoFps > 0.0) payload.put("videoFps", videoFps)
        if (!outPath.isNullOrBlank()) payload.put("outPath", outPath)
        if (candidates.isNotEmpty()) payload.put("candidates", JSONArray(candidates))
        if (!mediaType.isNullOrBlank()) payload.put("type", mediaType)
        if (!videoId.isNullOrBlank()) payload.put("videoId", videoId)
        if (!imdbId.isNullOrBlank()) payload.put("imdbId", imdbId)
        return SubAutoSyncResult.fromJson(call("sub_auto_sync", payload))
    }

    data class AiSubConfig(
        val provider: String = "off",
        val apiKey: String = "",
        val model: String = "",
        val baseUrl: String = "",
        val mediaTitle: String = "",
        val mediaType: String = "movie",
        val styleHint: String = "natural"
    )

    suspend fun translateSubtitle(
        url: String,
        targetLang: String,
        outPath: String,
        aiConfig: AiSubConfig? = null
    ): String {
        val payload = JSONObject()
            .put("url", url)
            .put("targetLang", targetLang)
            .put("outPath", outPath)
        if (aiConfig != null && aiConfig.provider != "off" && aiConfig.apiKey.isNotBlank()) {
            payload.put("aiProvider", aiConfig.provider)
            payload.put("aiApiKey", aiConfig.apiKey)
            if (aiConfig.model.isNotBlank()) payload.put("aiModel", aiConfig.model)
            if (aiConfig.baseUrl.isNotBlank()) payload.put("aiBaseUrl", aiConfig.baseUrl)
            if (aiConfig.mediaTitle.isNotBlank()) payload.put("mediaTitle", aiConfig.mediaTitle)
            if (aiConfig.mediaType.isNotBlank()) payload.put("mediaType", aiConfig.mediaType)
            if (aiConfig.styleHint.isNotBlank()) payload.put("styleHint", aiConfig.styleHint)
        }
        val d = call("sub_translate", payload)
        return d.optSafeString("path", outPath)
    }

    suspend fun testAiSubtitle(
        provider: String,
        apiKey: String,
        model: String = "",
        baseUrl: String = "",
        targetLang: String = "vi",
        styleHint: String = "natural"
    ): String {
        val payload = JSONObject()
            .put("aiProvider", provider)
            .put("aiApiKey", apiKey)
            .put("targetLang", targetLang)
            .put("styleHint", styleHint)
        if (model.isNotBlank()) payload.put("aiModel", model)
        if (baseUrl.isNotBlank()) payload.put("aiBaseUrl", baseUrl)
        val d = call("ai_sub_test", payload)
        return d.optSafeString("sample", d.optSafeString("translated", "OK"))
    }

    suspend fun translateCue(text: String, targetLang: String): Pair<String, Boolean> {
        val payload = JSONObject()
            .put("text", text)
            .put("targetLang", targetLang)
        val d = call("translate_cue", payload)
        return d.optSafeString("translated", text) to d.optBoolean("changed", false)
    }

    suspend fun translateCueBatch(
        texts: List<String>,
        targetLang: String,
        aiConfig: AiSubConfig? = null
    ): List<Pair<String, Boolean>> {
        if (texts.isEmpty()) return emptyList()
        val payload = JSONObject()
            .put("texts", JSONArray(texts))
            .put("targetLang", targetLang)
        if (aiConfig != null && aiConfig.provider != "off" && aiConfig.apiKey.isNotBlank()) {
            payload.put("aiProvider", aiConfig.provider)
            payload.put("aiApiKey", aiConfig.apiKey)
            if (aiConfig.model.isNotBlank()) payload.put("aiModel", aiConfig.model)
            if (aiConfig.baseUrl.isNotBlank()) payload.put("aiBaseUrl", aiConfig.baseUrl)
            if (aiConfig.mediaTitle.isNotBlank()) payload.put("mediaTitle", aiConfig.mediaTitle)
            if (aiConfig.mediaType.isNotBlank()) payload.put("mediaType", aiConfig.mediaType)
            if (aiConfig.styleHint.isNotBlank()) payload.put("styleHint", aiConfig.styleHint)
        }
        val d = call("translate_cue_batch", payload)
        val arr = d.optJSONArray("items") ?: return texts.map { it to false }
        return List(texts.size) { idx ->
            val obj = arr.optJSONObject(idx)
            if (obj != null) {
                obj.optSafeString("translated", texts[idx]) to obj.optBoolean("changed", false)
            } else {
                texts[idx] to false
            }
        }
    }

    suspend fun search(query: String): SearchResult {
        val d = call("search_query", JSONObject().put("query", query))
        return SearchResult(
            movies = MetaCard.listFrom(d.optJSONArray("movies")),
            series = MetaCard.listFrom(d.optJSONArray("series"))
        )
    }

    suspend fun loadDiscover(catalogIdx: Int, genre: String?, skip: Int): DiscoverResult {
        val p = JSONObject()
            .put("catalogIdx", catalogIdx)
            .put("skip", skip)
        if (!genre.isNullOrBlank()) p.put("genre", genre)
        val d = call("discover_load", p)
        return DiscoverResult(
            catalogs = DiscoverCatalog.listFrom(d.optJSONArray("catalogs")),
            items = MetaCard.listFrom(d.optJSONArray("items"))
        )
    }

    suspend fun loadLibrary(type: String = ""): List<MetaCard> {
        val d = call("library_load", JSONObject().put("type", type))
        val arr = d.optJSONArray("items") ?: return emptyList()
        return buildList {
            for (i in 0 until arr.length()) {
                val it = arr.optJSONObject(i) ?: continue
                val st = it.optJSONObject("state") ?: JSONObject()
                val dur = st.optLong("duration", 0L)
                val off = st.optLong("timeOffset", 0L)
                val ratio = if (dur > 0) (off.toDouble() / dur).coerceIn(0.0, 1.0) else 0.0
                add(
                    MetaCard(
                        id = it.optSafeString("_id"),
                        type = it.optSafeString("type", "movie"),
                        name = it.optSafeString("name"),
                        poster = it.optNullableString("poster"),
                        background = null,
                        description = null,
                        imdbRating = null,
                        releaseInfo = it.optNullableString("year"),
                        runtime = null,
                        genres = emptyList(),
                        rank = null,
                        videoId = st.optNullableString("videoId"),
                        episodeLabel = null,
                        progressRatio = if (ratio > 0.0) ratio else null,
                        timeOffsetMs = off.takeIf { it > 0 },
                        durationMs = dur.takeIf { it > 0 }
                    )
                )
            }
        }
    }

    suspend fun saveProgress(
        itemId: String,
        type: String,
        name: String,
        poster: String,
        videoId: String,
        timeOffsetMs: Long,
        durationMs: Long,
        ended: Boolean
    ): Boolean {
        val d = call(
            "library_save_progress",
            JSONObject()
                .put("itemId", itemId)
                .put("type", type)
                .put("name", name)
                .put("poster", poster)
                .put("videoId", videoId)
                .put("timeOffset", timeOffsetMs)
                .put("duration", durationMs)
                .put("ended", ended)
        )
        return d.optBoolean("synced", false)
    }

    data class RemoteHubInfo(
        val running: Boolean,
        val port: Int,
        val url: String,
        val qrMatrix: List<String>
    )

    suspend fun startRemoteHub(port: Int = 8787): RemoteHubInfo {
        val d = call("remote_hub_start", JSONObject().put("port", port))
        return parseRemoteHubInfo(d)
    }

    suspend fun remoteHubInfo(): RemoteHubInfo = parseRemoteHubInfo(call("remote_hub_info"))

    private fun parseRemoteHubInfo(d: JSONObject): RemoteHubInfo {
        val arr = d.optJSONArray("qrMatrix")
        val rows = buildList {
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    add(arr.optString(i, ""))
                }
            }
        }
        return RemoteHubInfo(
            running = d.optBoolean("running", false),
            port = d.optInt("port", 8787),
            url = d.optSafeString("url"),
            qrMatrix = rows
        )
    }
}

class CoreException(val code: String, override val message: String) : Exception(message)
