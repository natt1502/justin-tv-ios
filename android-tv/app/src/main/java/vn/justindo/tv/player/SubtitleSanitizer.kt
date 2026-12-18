package vn.justindo.tv.player

import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.ResponseBody.Companion.toResponseBody

/**
 * Converts MicroDVD frame-based `.sub` subtitle payloads (`{start}{end}text`) into valid SubRip
 * (`.srt`) on the fly so ExoPlayer's `SubripParser` never drops external subtitles silently.
 */
object SubtitleSanitizer {
    private const val MAX_SUB_BYTES = 2L * 1024L * 1024L
    private val MICRODVD_LINE = Regex("""^\{(\d+)\}\{(\d+)\}(.*)$""")
    private val MICRODVD_TAG = Regex("""\{[^}:]+:[^}]*\}""")

    internal fun convertMicroDvdToSrt(raw: String, defaultFps: Double = 23.976): String? {
        val clean = raw.trimStart('\uFEFF').replace("\r\n", "\n").replace('\r', '\n')
        val lines = clean.lines()
        val firstLine = lines.firstOrNull { it.isNotBlank() }?.trim() ?: return null
        if (!MICRODVD_LINE.matches(firstLine)) return null

        var fps = defaultFps.coerceIn(15.0, 60.0)
        val out = StringBuilder(clean.length + 256)
        var cueIdx = 0

        for (rawLine in lines) {
            val line = rawLine.trim()
            if (line.isEmpty()) continue
            val m = MICRODVD_LINE.matchEntire(line) ?: continue
            val startFrame = m.groupValues[1].toLongOrNull() ?: continue
            val endFrame = m.groupValues[2].toLongOrNull() ?: continue
            val rawText = m.groupValues[3].trim()

            if (startFrame <= 1L && endFrame <= 1L) {
                val parsedFps = rawText.toDoubleOrNull()
                if (parsedFps != null && parsedFps in 15.0..60.0) {
                    fps = parsedFps
                    continue
                }
            }

            val text = MICRODVD_TAG.replace(rawText, "")
                .replace("|", "\n")
                .trim()
            if (text.isEmpty()) continue

            val startMs = ((startFrame * 1000.0) / fps).toLong().coerceAtLeast(0L)
            val endMs = ((endFrame * 1000.0) / fps).toLong().coerceAtLeast(startMs + 500L)
            cueIdx++
            out.append(cueIdx).append('\n')
                .append(formatSrtMs(startMs)).append(" --> ").append(formatSrtMs(endMs)).append('\n')
                .append(text).append("\n\n")
        }
        return if (cueIdx > 0) out.toString() else null
    }

    private fun formatSrtMs(ms: Long): String {
        val h = ms / 3_600_000L
        val m = (ms / 60_000L) % 60L
        val s = (ms / 1_000L) % 60L
        val rem = ms % 1_000L
        return "%02d:%02d:%02d,%03d".format(h, m, s, rem)
    }

    private fun looksLikeSubtitleRequest(url: String, contentType: String): Boolean {
        if (contentType.startsWith("video/") ||
            contentType.startsWith("audio/") ||
            contentType.startsWith("image/") ||
            contentType.contains("mpegurl") ||
            contentType.contains("zip") ||
            contentType.contains("octet-stream") && ".zip" in url.lowercase()
        ) return false
        if (contentType.startsWith("text/") || contentType.contains("subrip") || contentType.contains("vtt")) return true
        val low = url.lowercase()
        return ".sub" in low || ".srt" in low || ".vtt" in low || ".txt" in low ||
            "/subtitles/" in low || "opensubtitles" in low ||
            "subdl" in low || "subsource" in low || "subsense" in low
    }

    fun interceptor(onSubtitlePayload: ((String, String) -> Unit)? = null): Interceptor = Interceptor { chain ->
        val req = chain.request()
        val urlStr = req.url.toString()
        val res = chain.proceed(req)
        if (!res.isSuccessful) return@Interceptor res

        val ct = res.header("Content-Type")?.lowercase().orEmpty()
        if (!looksLikeSubtitleRequest(urlStr, ct)) return@Interceptor res

        val body = res.body ?: return@Interceptor res
        val source = body.source()
        source.request(MAX_SUB_BYTES + 1L)
        if (source.buffer.size > MAX_SUB_BYTES) return@Interceptor res
        if (source.buffer.size >= 4L) {
            val head = source.buffer.clone().readByteArray(4L)
            if (head[0] == 'P'.code.toByte() && head[1] == 'K'.code.toByte() &&
                head[2] == 0x03.toByte() && head[3] == 0x04.toByte()
            ) {
                return@Interceptor res
            }
        }

        val raw = body.string()
        val converted = convertMicroDvdToSrt(raw)
        val payload = converted ?: raw
        onSubtitlePayload?.invoke(urlStr, payload)
        val mediaType = if (converted != null) {
            "application/x-subrip; charset=utf-8".toMediaTypeOrNull()
        } else {
            res.header("Content-Type")?.toMediaTypeOrNull()
        }
        res.newBuilder()
            .body(payload.toResponseBody(mediaType))
            .removeHeader("Content-Length")
            .build()
    }
}
