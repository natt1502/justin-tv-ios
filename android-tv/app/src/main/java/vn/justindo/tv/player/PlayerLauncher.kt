package vn.justindo.tv.player

import android.content.Context
import android.content.Intent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import vn.justindo.tv.core.EpisodeInfo
import vn.justindo.tv.core.I18n
import vn.justindo.tv.core.JustinCore
import vn.justindo.tv.core.MetaDetail
import vn.justindo.tv.core.StreamItem
import vn.justindo.tv.core.SubtitleItem
import vn.justindo.tv.core.SubtitleStylePrefs

object PlayerLauncher {

    fun buildEpisodesArray(episodes: List<EpisodeInfo>): JSONArray {
        val arr = JSONArray()
        for (ep in episodes) {
            arr.put(
                JSONObject()
                    .put("id", ep.id)
                    .put("s", ep.season)
                    .put("e", ep.episode)
                    .put("t", ep.title)
            )
        }
        return arr
    }

    suspend fun launch(
        context: Context,
        detail: MetaDetail,
        stream: StreamItem,
        videoId: String,
        subtitleText: String,
        resumeMs: Long,
        episodes: List<EpisodeInfo>
    ): Result<Unit> = runCatching {
        val prefs = context.getSharedPreferences("justin_prefs", Context.MODE_PRIVATE)
        val hlsAdBlock = prefs.getBoolean("hlsAdBlock", true)
        val autoSkip = prefs.getString("autoSkip", "off") ?: "off"
        val autoFrameRate = prefs.getBoolean("autoFrameRate", false)
        val hdmiPassthrough = prefs.getBoolean("hdmiPassthrough", false)

        val (resolvedUrl, isTorrent) = if (stream.isTorrent && stream.url.isNullOrBlank()) {
            val hash = stream.infoHash.orEmpty()
            val idx = stream.fileIdx ?: -1
            val trackers = stream.trackers
            val nameHint = stream.filename.orEmpty()
            val localUrl = withContext(Dispatchers.IO) {
                TorrentEngine.open(context, hash, idx, trackers, nameHint)
            }
            if (localUrl.isBlank()) throw IllegalStateException(I18n.torrentInitError)
            localUrl to true
        } else {
            val u = stream.url.orEmpty()
            if (u.isBlank()) throw IllegalStateException(I18n.streamNoUrl)
            u to false
        }

        val prefSubIso = I18n.effectiveSubIso(context)
        val defaultSubOff = stream.suppressAutoSub || prefSubIso == "off"
        val effectiveSubLang = if (prefSubIso == "off") I18n.current.subIso else prefSubIso
        val curVid = videoId.ifBlank { detail.id }

        val metaTimeoutMs = if (isTorrent) 400L else 1_500L
        val fastMeta = withTimeoutOrNull(metaTimeoutMs) {
            coroutineScope {
                val subsDeferred = async {
                    if (defaultSubOff) {
                        emptyList()
                    } else {
                        runCatching {
                            JustinCore.loadSubtitles(
                                type = detail.type,
                                videoId = curVid,
                                imdbId = detail.imdbId,
                                streamSubs = stream.streamSubs,
                                filename = stream.filename ?: stream.title,
                                videoSize = stream.videoSize,
                                preferredSubLang = effectiveSubLang,
                                suppressAutoSub = false
                            )
                        }.getOrDefault(emptyList())
                    }
                }
                val skipsDeferred = async {
                    runCatching {
                        JustinCore.loadSkipSegments(curVid, detail.imdbId)
                    }.getOrDefault(JSONArray())
                }
                subsDeferred.await() to skipsDeferred.await()
            }
        }
        val subs = fastMeta?.first ?: emptyList()
        val skipsArr = fastMeta?.second ?: JSONArray()
        val deferSubLoad = fastMeta == null && !defaultSubOff

        val subsArr = JSONArray()
        for (s in subs) {
            subsArr.put(
                JSONObject()
                    .put("url", s.url)
                    .put("lang", s.lang)
                    .put("label", s.label)
                    .put("source", s.source)
                    .put("start", s.start)
                    .put("score", s.score)
                    .put("hashMatch", s.isHashMatch)
            )
        }

        val sortedEps = episodes.sortedWith(compareBy({ it.season }, { it.episode }))
        val curIdx = sortedEps.indexOfFirst { it.id == curVid }
        val nextEp = if (curIdx >= 0 && curIdx + 1 < sortedEps.size) sortedEps[curIdx + 1] else null

        val payload = JSONObject()
            .put("url", resolvedUrl)
            .put("torrent", isTorrent)
            .put("hlsAdBlock", hlsAdBlock)
            .put("autoSkip", autoSkip)
            .put("autoFrameRate", autoFrameRate)
            .put("hdmiPassthrough", hdmiPassthrough)
            .put("skips", skipsArr)
            .put("metaType", detail.type)
            .put("metaId", detail.id)
            .put("videoId", curVid)
            .put("title", detail.name)
            .put("subtitle", subtitleText)
            .put("poster", detail.poster.orEmpty())
            .put("background", detail.background.orEmpty())
            .put("logo", detail.logo.orEmpty())
            .put("startMs", resumeMs)
            .put("resumeMs", resumeMs)
            .put("subtitleLanguage", effectiveSubLang)
            .put("defaultSubtitlesOff", defaultSubOff)
            .put("filename", stream.filename ?: stream.title)
            .put("videoSize", stream.videoSize ?: 0L)
            .put("subtitleStyle", SubtitleStylePrefs.load(context).toPlayerJson())
            .put("headers", stream.headers)
            .put("subtitles", subsArr)
            .put("episodes", buildEpisodesArray(sortedEps))
            .put("sourceLabel", "${stream.provider} · ${stream.quality}")
            .put("preferredGroup", stream.bingeGroup ?: stream.provider)
            .put("tmdbId", detail.tmdbId.orEmpty())
            .put("imdbId", detail.imdbId.orEmpty())
            .put("deferSubLoad", deferSubLoad)
            .put("clock", true)

        if (nextEp != null) {
            payload.put(
                "next",
                JSONObject()
                    .put("id", nextEp.id)
                    .put("title", I18n.seasonEpFull(nextEp.season, nextEp.episode, nextEp.title))
                    .put("thumbnail", nextEp.thumbnail.orEmpty())
            )
            payload.put("upNext", "10")
        }

        PlaybackBus.started(payload.toString())

        withContext(Dispatchers.Main) {
            val intent = Intent(context, PlayerActivity::class.java)
                .putExtra(PlayerActivity.EXTRA_STREAM, payload.toString())
            if (context !is android.app.Activity) {
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
        }
    }

    suspend fun launchNextEpisode(
        context: Context,
        metaType: String,
        metaId: String,
        targetVideoId: String,
        title: String,
        tmdbId: String?,
        imdbId: String? = null,
        preferredGroup: String?
    ): Result<Unit> = runCatching {
        coroutineScope {
            val detailDeferred = async { JustinCore.loadDetail(metaType, metaId) }
            val streamsDeferred = async {
                JustinCore.loadStreams(
                    type = metaType,
                    id = metaId,
                    videoId = targetVideoId,
                    title = title,
                    tmdbId = tmdbId,
                    imdbId = imdbId,
                    preferredGroup = preferredGroup
                )
            }
            val detail = detailDeferred.await()
            val streams = streamsDeferred.await()
            val picked = streams.quickPick ?: streams.streams.firstOrNull()
                ?: throw IllegalStateException(I18n.nextEpisodeUnavailable)
            val ep = detail.episodes.find { it.id == targetVideoId }
            val sub = if (ep != null) I18n.seasonEpFull(ep.season, ep.episode, ep.title) else ""
            launch(context, detail, picked, targetVideoId, sub, 0L, detail.episodes).getOrThrow()
        }
    }.onFailure { err ->
        if (err is CancellationException) throw err
    }
}
