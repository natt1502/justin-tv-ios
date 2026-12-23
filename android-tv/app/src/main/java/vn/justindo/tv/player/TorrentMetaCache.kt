package vn.justindo.tv.player

import okhttp3.OkHttpClient
import okhttp3.Request
import org.libtorrent4j.TorrentInfo
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Fetches and verifies `.torrent` metadata over HTTP (itorrents.org) in ~200-500 ms so playback
 * skips the slow 3-8s DHT fetchMagnet phase whenever possible.
 */
object TorrentMetaCache {
    private const val MAX_TORRENT_BYTES = 2 * 1024 * 1024
    private const val MAX_CACHED_FILES = 40
    private val HEX40 = Regex("^[0-9a-fA-F]{40}$")
    private val inFlight = ConcurrentHashMap.newKeySet<String>()

    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(1500L, TimeUnit.MILLISECONDS)
            .readTimeout(1500L, TimeUnit.MILLISECONDS)
            .callTimeout(2500L, TimeUnit.MILLISECONDS)
            .followRedirects(true)
            .dns(DohOkHttpDns.shared)
            .build()
    }

    internal fun buildItorrentsUrl(infoHash: String): String? {
        val clean = infoHash.trim()
        if (!HEX40.matches(clean)) return null
        return "https://itorrents.org/torrent/${clean.uppercase()}.torrent"
    }

    internal fun isValidTorrentBytes(bytes: ByteArray, expectedHash: String): Boolean {
        if (bytes.size !in 32..MAX_TORRENT_BYTES) return false
        if (bytes[0] != 'd'.code.toByte()) return false
        return runCatching {
            val info = TorrentInfo.bdecode(bytes)
            info.infoHash().toHex().equals(expectedHash.trim(), ignoreCase = true)
        }.getOrDefault(false)
    }

    fun fetchAndCache(metaDir: File, hash: String): ByteArray? {
        val lower = hash.trim().lowercase()
        val url = buildItorrentsUrl(lower) ?: return null
        val cached = File(metaDir, "$lower.torrent")
        if (cached.exists() && cached.length() > 32L) {
            runCatching { cached.readBytes() }.getOrNull()?.let { return it }
        }
        if (!inFlight.add(lower)) return null
        return try {
            val req = Request.Builder()
                .url(url)
                .header("User-Agent", "Mozilla/5.0")
                .build()
            val bytes = client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use null
                val len = resp.body?.contentLength() ?: -1L
                if (len > MAX_TORRENT_BYTES) return@use null
                resp.body?.bytes()
            } ?: return null

            if (!isValidTorrentBytes(bytes, lower)) return null
            runCatching {
                metaDir.mkdirs()
                val tmp = File(metaDir, "$lower.torrent.tmp.${System.nanoTime()}")
                tmp.writeBytes(bytes)
                if (!tmp.renameTo(cached)) {
                    cached.writeBytes(bytes)
                    tmp.delete()
                }
                metaDir.listFiles { f -> f.isFile && f.name.endsWith(".torrent") }
                    ?.sortedByDescending { it.lastModified() }
                    ?.drop(MAX_CACHED_FILES)
                    ?.forEach { it.delete() }
            }
            bytes
        } catch (_: Throwable) {
            null
        } finally {
            inFlight.remove(lower)
        }
    }
}
