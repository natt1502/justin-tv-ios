package vn.justindo.tv.player

import android.util.Log
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.ResponseBody.Companion.toResponseBody
import vn.justindo.tv.core.JustinCore

object HlsAdFilter {
    private const val MAX_PLAYLIST_BYTES = 1536L * 1024L

    fun interceptor(enabled: () -> Boolean): Interceptor = Interceptor { chain ->
        val req = chain.request()
        val urlStr = req.url.toString()
        val res = chain.proceed(req)
        if (!enabled() || !res.isSuccessful) return@Interceptor res

        val ct = res.header("Content-Type")?.lowercase().orEmpty()
        val looksLikeM3u8 = ct.contains("mpegurl") ||
            urlStr.substringBefore('?').endsWith(".m3u8", ignoreCase = true)
        if (!looksLikeM3u8) return@Interceptor res

        val body = res.body ?: return@Interceptor res
        val source = body.source()
        source.request(MAX_PLAYLIST_BYTES + 1)
        if (source.buffer.size > MAX_PLAYLIST_BYTES) return@Interceptor res

        val raw = body.string()
        val cleaned = JustinCore.cleanHlsSync(raw, urlStr)
        if (cleaned.removedSegments > 0) {
            Log.i(
                "justin-hls",
                "Rust stripped ${cleaned.removedSegments} ad segments (${String.format("%.1f", cleaned.removedSeconds)}s) from $urlStr"
            )
            val mediaType = res.header("Content-Type")?.toMediaTypeOrNull()
                ?: "application/vnd.apple.mpegurl".toMediaTypeOrNull()
            return@Interceptor res.newBuilder()
                .body(cleaned.playlist.toResponseBody(mediaType))
                .removeHeader("Content-Length")
                .build()
        }
        val mediaType = res.header("Content-Type")?.toMediaTypeOrNull()
        res.newBuilder()
            .body(raw.toResponseBody(mediaType))
            .removeHeader("Content-Length")
            .build()
    }
}
