package vn.justindo.tv.player

import vn.justindo.tv.R
import vn.justindo.tv.core.I18n

import android.content.Context
import android.net.Uri
import android.util.Log
import fi.iki.elonen.NanoHTTPD
import org.libtorrent4j.AnnounceEntry
import org.libtorrent4j.Priority
import org.libtorrent4j.SessionHandle
import org.libtorrent4j.SessionManager
import org.libtorrent4j.SessionParams
import org.libtorrent4j.SettingsPack
import org.libtorrent4j.Sha1Hash
import org.libtorrent4j.TorrentFlags
import org.libtorrent4j.TorrentHandle
import org.libtorrent4j.TorrentInfo
import org.libtorrent4j.swig.settings_pack
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/**
 * Torrents played on the TV itself, with no streaming server anywhere: libtorrent fetches the file
 * in order (the part being watched first), and a small web server on 127.0.0.1 hands it to the
 * player as if it were any other link, waiting for pieces that haven't arrived yet.
 *
 * One torrent at a time; its download is deleted when playback stops (and at the next start, in
 * case the app was closed mid-way).
 *
 * Phones also save torrents to watch offline (Downloads.kt): those are "kept" torrents, any number
 * at once, in a folder that survives restarts. Media3's downloader copies the file from the same
 * web server (/k/<hash>) as it arrives, and the torrent's own copy is deleted once that's done.
 */
object TorrentEngine {
    private const val TAG = "dxbi-torrent"
    private const val METADATA_TIMEOUT_S = 30
    private const val READ_AHEAD_PIECES = 16
    private const val FIRST_PIECE_WAIT_MS = 35_000L
    private const val PIECE_WAIT_MS = 60_000L
    // (a download's reader gives up a little sooner than its HTTP client would, then asks again from
    // where it got to: Media3 retries, and only fails after several waits with nothing new)
    private const val KEPT_PIECE_WAIT_MS = 45_000L
    const val SCHEME = "dxbi-torrent"

    // Well-known open trackers (HTTPS/HTTP on 443/80 + live UDP to bypass ISP UDP throttling)
    private val OPEN_TRACKERS = listOf(
        "https://tracker.tamersunion.org:443/announce",
        "https://tracker.renfei.net:443/announce",
        "https://tracker.gbitt.info:443/announce",
        "http://tracker.opentrackr.org:1337/announce",
        "http://tracker.openbittorrent.com:80/announce",
        "udp://tracker.opentrackr.org:1337/announce",
        "udp://open.stealth.si:80/announce",
        "udp://tracker.torrent.eu.org:451/announce",
        "udp://exodus.desync.com:6969/announce",
        "udp://open.demonii.com:1337/announce",
        "udp://tracker.dler.org:6969/announce",
        "udp://movies.zsw.ca:6969/announce",
        "udp://explodie.org:6969/announce",
        "udp://p4p.arenabg.com:1337/announce",
    )

    private var session: SessionManager? = null
    private var server: Server? = null
    private lateinit var dir: File
    private lateinit var metaDir: File
    private val worker = Executors.newSingleThreadExecutor()

    /** The torrent being played */
    private class Active(val hash: String, val handle: TorrentHandle, val info: TorrentInfo, val file: Int, val path: File) {
        val offset: Long = info.files().fileOffset(file)
        val size: Long = info.files().fileSize(file)
        val pieceLength: Int = info.pieceLength()
        val startedAtMs: Long = System.currentTimeMillis()
        val firstPiece: Int = (offset / pieceLength.coerceAtLeast(1)).toInt()
        val lastPiece: Int = ((offset + size - 1).coerceAtLeast(offset) / pieceLength.coerceAtLeast(1)).toInt()
        val windowPieces: Int = ((96L * 1024L * 1024L) / pieceLength.coerceAtLeast(1)).toInt().coerceIn(24, 160)
        @Volatile var unlockedUntil: Int = -1
        @Volatile var closed = false
        // a download's: playback stopping leaves it be
        @Volatile var kept = false
        @Volatile var paused = false

        @Synchronized
        fun unlockWindow(fromPiece: Int) {
            if (closed) return
            val safeFrom = fromPiece.coerceIn(firstPiece, lastPiece)
            val targetEnd = minOf(lastPiece, safeFrom + windowPieces)
            if (targetEnd > unlockedUntil) {
                val startUnlock = maxOf(safeFrom, unlockedUntil + 1)
                for (p in startUnlock..targetEnd) {
                    handle.piecePriority(p, Priority.DEFAULT)
                }
                unlockedUntil = targetEnd
            }
            handle.piecePriority(safeFrom, Priority.TOP_PRIORITY)
            for (p in (safeFrom + 1)..minOf(lastPiece, safeFrom + 3)) {
                handle.piecePriority(p, Priority.SIX)
            }
            val deadlineEnd = minOf(lastPiece, safeFrom + READ_AHEAD_PIECES)
            for (p in safeFrom..deadlineEnd) {
                handle.setPieceDeadline(p, 150 + (p - safeFrom) * 120)
            }
        }
    }

    /** Torrents being saved for offline, by hash */
    private val kept = ConcurrentHashMap<String, Active>()
    private val keptLocks = ConcurrentHashMap<String, Any>()

    @Volatile private var active: Active? = null
    @Volatile private var opening: String? = null
    @Volatile private var failure: String? = null

    /** Set up once: the download folder (emptied) and the session */
    @Synchronized
    private fun ensure(context: Context) {
        if (session != null) return
        dir = File(context.cacheDir, "torrents")
        dir.deleteRecursively()
        dir.mkdirs()
        metaDir = File(context.cacheDir, "torrent-meta").apply { mkdirs() }
        val settings = SettingsPack().apply {
            listenInterfaces("0.0.0.0:0,[::]:0")
            connectionsLimit(250)
            activeDownloads(10)
            maxPeerlistSize(1000)
            setEnableDht(true)
            setEnableLsd(true)
            setDhtBootstrapNodes(
                "router.bittorrent.com:6881," +
                    "router.utorrent.com:6881," +
                    "dht.transmissionbt.com:6881," +
                    "dht.aelitis.com:6881," +
                    "dht.libtorrent.org:25401"
            )
            setBoolean(settings_pack.bool_types.enable_upnp.swigValue(), true)
            setBoolean(settings_pack.bool_types.enable_natpmp.swigValue(), true)
            setBoolean(settings_pack.bool_types.use_dht_as_fallback.swigValue(), false)
            setBoolean(settings_pack.bool_types.announce_to_all_trackers.swigValue(), true)
            setBoolean(settings_pack.bool_types.announce_to_all_tiers.swigValue(), true)
            setBoolean(settings_pack.bool_types.dht_aggressive_lookups.swigValue(), true)
            setBoolean(settings_pack.bool_types.enable_outgoing_utp.swigValue(), true)
            setBoolean(settings_pack.bool_types.enable_incoming_utp.swigValue(), true)
            setBoolean(settings_pack.bool_types.enable_outgoing_tcp.swigValue(), true)
            setBoolean(settings_pack.bool_types.enable_incoming_tcp.swigValue(), true)
            setBoolean(settings_pack.bool_types.prioritize_partial_pieces.swigValue(), true)
            setInteger(settings_pack.int_types.connection_speed.swigValue(), 60)
            setInteger(settings_pack.int_types.peer_connect_timeout.swigValue(), 7)
            setInteger(settings_pack.int_types.request_timeout.swigValue(), 15)
            setInteger(settings_pack.int_types.tracker_receive_timeout.swigValue(), 10)
            setInteger(settings_pack.int_types.num_want.swigValue(), 120)
            setInteger(settings_pack.int_types.file_pool_size.swigValue(), 16)
            setInteger(settings_pack.int_types.max_out_request_queue.swigValue(), 200)
        }
        val s = SessionManager(false)
        s.start(SessionParams(settings))
        if (!s.isDhtRunning) s.startDht()
        session = s
        server = Server().also { it.start(NanoHTTPD.SOCKET_READ_TIMEOUT, true) }
        Log.i(TAG, "engine up, web server on ${server!!.listeningPort}, dhtRunning=${s.isDhtRunning}, dhtNodes=${s.dhtNodes()}")
    }

    fun warmup(context: Context) {
        val appCtx = context.applicationContext
        worker.execute { runCatching { ensure(appCtx) } }
    }

    private fun sanitizeTrackers(raw: List<String>): List<String> =
        (raw.asSequence()
            .map { it.removePrefix("tracker:").trim() }
            .filter {
                it.startsWith("http://") ||
                    it.startsWith("https://") ||
                    it.startsWith("udp://") ||
                    it.startsWith("wss://")
            }
            .take(30)
            .toList() + OPEN_TRACKERS).distinct()

    /**
     * Starts fetching [infoHash] (file [fileIdx], or the biggest video in it when -1) and returns the
     * address the player reads it from. Getting the torrent's details from peers happens in the
     * background: the address answers once they're in.
     */
    fun open(context: Context, infoHash: String, fileIdx: Int, trackers: List<String>, nameHint: String): String {
        ensure(context)
        val hash = infoHash.lowercase()
        val current = active
        if (current == null || current.hash != hash) {
            close()
            opening = hash
            failure = null
            worker.execute { start(hash, fileIdx, trackers, nameHint) }
        }
        return "http://127.0.0.1:${server!!.listeningPort}/t/$hash"
    }

    private fun start(hash: String, fileIdx: Int, trackers: List<String>, nameHint: String) {
        val s = session ?: return
        // being downloaded already: played from that copy (which stays when playback stops)
        kept[hash]?.let { k ->
            if (k.paused) { k.handle.resume(); k.paused = false }
            if (opening == hash) active = k
            return
        }
        try {
            val allTrackers = sanitizeTrackers(trackers)
            val magnet = buildString {
                append("magnet:?xt=urn:btih:").append(hash)
                for (t in allTrackers) append("&tr=").append(java.net.URLEncoder.encode(t, "UTF-8"))
            }
            // the torrent's file list and pieces, from cached metadata or peers (DHT and trackers)
            val cachedMeta = File(metaDir, "$hash.torrent")
            val bytes = if (cachedMeta.length() > 0) {
                runCatching { cachedMeta.readBytes() }.getOrNull()
            } else null
                ?: s.fetchMagnet(magnet, METADATA_TIMEOUT_S, dir)?.also { data ->
                    runCatching {
                        cachedMeta.writeBytes(data)
                        val old = metaDir.listFiles()?.sortedByDescending { it.lastModified() }?.drop(30)
                        old?.forEach { it.delete() }
                    }
                }
            if (opening != hash) return
            if (bytes == null) {
                failure = I18n.torrentNoSeeders
                return
            }
            val info = TorrentInfo.bdecode(bytes)
            val files = info.files()
            val pick = if (fileIdx in 0 until files.numFiles()) fileIdx else chooseFile(info, nameHint)
            val avail = runCatching { android.os.StatFs(dir.path).availableBytes }.getOrDefault(Long.MAX_VALUE)
            val needed = minOf(files.fileSize(pick), 512L * 1024L * 1024L) + 180L * 1024L * 1024L
            if (avail < needed) {
                failure = I18n.torrentLowStorage(needed / 1048576)
                return
            }
            // only the file being watched is downloaded
            val priorities = Array(files.numFiles()) { if (it == pick) Priority.DEFAULT else Priority.IGNORE }
            s.download(info, dir, null, priorities, null, TorrentFlags.SEQUENTIAL_DOWNLOAD)
            val handle = s.find(Sha1Hash.parseHex(hash)) ?: run { failure = I18n.torrentInitError; return }
            handle.setFlags(TorrentFlags.SEQUENTIAL_DOWNLOAD)
            // the torrent's details don't carry the trackers: give them back, and ask them for peers now
            for (t in allTrackers) handle.addTracker(AnnounceEntry(t))
            handle.forceReannounce()
            handle.forceDHTAnnounce()
            val a = Active(hash, handle, info, pick, File(dir, files.filePath(pick)))
            val farStart = a.firstPiece + a.windowPieces + 1
            val farEnd = a.lastPiece - 3
            if (farStart <= farEnd) {
                for (p in farStart..farEnd) handle.piecePriority(p, Priority.IGNORE)
            }
            for (p in a.firstPiece..minOf(a.lastPiece, a.firstPiece + 4)) {
                handle.piecePriority(p, Priority.TOP_PRIORITY)
            }
            for (p in maxOf(a.firstPiece, a.lastPiece - 2)..a.lastPiece) {
                handle.piecePriority(p, Priority.TOP_PRIORITY)
                handle.setPieceDeadline(p, 400)
            }
            a.unlockWindow(a.firstPiece)
            if (opening != hash) { s.remove(handle, SessionHandle.DELETE_FILES); return }
            active = a
            Log.i(TAG, "playing ${files.filePath(pick)} (${a.size / 1048576} MB), dhtNodes=${s.dhtNodes()}")
        } catch (e: Exception) {
            Log.w(TAG, "couldn't open $hash", e)
            failure = I18n.torrentOpenError
        }
    }

    // Stremio sends the file to play; when it doesn't, the biggest video file is the film/episode
    private fun chooseFile(info: TorrentInfo, nameHint: String): Int {
        val files = info.files()
        val videos = (0 until files.numFiles()).filter { Regex("""\.(mkv|mp4|m4v|avi|mov|webm|ts|m2ts|wmv|flv)$""", RegexOption.IGNORE_CASE).containsMatchIn(files.fileName(it)) }
        val pool = videos.ifEmpty { (0 until files.numFiles()).toList() }
        val hinted = if (nameHint.isNotBlank()) pool.filter { files.fileName(it).contains(nameHint, ignoreCase = true) } else emptyList()
        return (hinted.ifEmpty { pool }).maxByOrNull { files.fileSize(it) } ?: 0
    }

    /** Stops the download and deletes it (unless it's also being saved for offline) */
    fun close() {
        opening = null
        val a = active ?: return
        active = null
        if (a.kept) return
        a.closed = true
        try { session?.remove(a.handle, SessionHandle.DELETE_FILES) } catch (_: Exception) { }
        worker.execute { if (active == null) runCatching { dir.listFiles()?.forEach { it.deleteRecursively() } } }
        Log.i(TAG, "closed ${a.hash}")
    }

    // ---- Downloads (phones) ----

    /** The address a download of [infoHash] is saved under: the same every time, whatever port the web server gets */
    fun downloadUri(infoHash: String, fileIdx: Int, trackers: List<String>, nameHint: String): String =
        Uri.Builder().scheme(SCHEME).authority(infoHash.lowercase())
            .appendQueryParameter("f", fileIdx.toString())
            .appendQueryParameter("n", nameHint)
            .apply { trackers.take(30).forEach { appendQueryParameter("tr", it) } }
            .build().toString()

    fun hashOf(uri: String): String? = Uri.parse(uri).takeIf { it.scheme == SCHEME }?.authority?.lowercase()

    /**
     * Where the downloader reads a [downloadUri] from right now: starts (or carries on) fetching it into
     * [dir], first getting the torrent's details from peers when they aren't saved yet. Blocks; throws
     * when it can't, and the downloader tries again.
     */
    fun resolveDownload(context: Context, uri: Uri, dir: File): Uri {
        ensure(context)
        val hash = uri.authority?.lowercase()?.takeIf { it.matches(Regex("[0-9a-f]{40}")) } ?: throw IOException("Not a torrent")
        val address = Uri.parse("http://127.0.0.1:${server!!.listeningPort}/k/$hash")
        synchronized(keptLocks.getOrPut(hash) { Any() }) {
            kept[hash]?.let { k ->
                if (k.paused) { k.handle.resume(); k.paused = false }
                return address
            }
            val s = session ?: throw IOException("The torrent engine isn't running")
            // playing it right now: that copy carries on as the download
            active?.takeIf { it.hash == hash }?.let { a ->
                a.kept = true
                kept[hash] = a
                return address
            }
            val trackers = uri.getQueryParameters("tr").filter { it.isNotEmpty() }
            val allTrackers = (trackers + OPEN_TRACKERS).distinct()
            dir.mkdirs()
            // the torrent's details, from the last time or from peers (DHT and the stream's trackers)
            val saved = File(dir, "$hash.torrent")
            val bytes = saved.takeIf { it.length() > 0 }?.readBytes() ?: run {
                val magnet = buildString {
                    append("magnet:?xt=urn:btih:").append(hash)
                    for (t in allTrackers) append("&tr=").append(java.net.URLEncoder.encode(t, "UTF-8"))
                }
                s.fetchMagnet(magnet, METADATA_TIMEOUT_S, dir)?.also { runCatching { saved.writeBytes(it) } }
            } ?: throw IOException("No peers answered for this torrent")
            val info = TorrentInfo.bdecode(bytes)
            val files = info.files()
            val fileIdx = uri.getQueryParameter("f")?.toIntOrNull() ?: -1
            val pick = if (fileIdx in 0 until files.numFiles()) fileIdx else chooseFile(info, uri.getQueryParameter("n").orEmpty())
            val priorities = Array(files.numFiles()) { if (it == pick) Priority.DEFAULT else Priority.IGNORE }
            val data = File(dir, hash)
            // (what's already in the folder from before is checked and kept)
            s.download(info, data, null, priorities, null, TorrentFlags.SEQUENTIAL_DOWNLOAD)
            val handle = s.find(Sha1Hash.parseHex(hash)) ?: throw IOException("Couldn't start the torrent")
            handle.unsetFlags(TorrentFlags.AUTO_MANAGED)
            handle.setFlags(TorrentFlags.SEQUENTIAL_DOWNLOAD)
            handle.resume()
            for (t in allTrackers) handle.addTracker(AnnounceEntry(t))
            handle.forceReannounce()
            handle.forceDHTAnnounce()
            val a = Active(hash, handle, info, pick, File(data, files.filePath(pick))).apply { this.kept = true }
            kept[hash] = a
            Log.i(TAG, "downloading ${files.filePath(pick)} (${a.size / 1048576} MB)")
            return address
        }
    }

    /**
     * Downloads that aren't running (paused, waiting for Wi-Fi, queued) stop fetching too: only
     * [running] carry on, and they start again when the downloader next reads them.
     */
    fun keepRunning(running: Set<String>) {
        for ((hash, a) in kept) {
            if (hash in running || a.paused || active === a) continue
            runCatching { a.handle.pause() }
            a.paused = true
        }
    }

    /** A download that's finished or been deleted: the torrent's own copy goes */
    fun drop(context: Context, hash: String, dir: File) {
        worker.execute {
            synchronized(keptLocks.getOrPut(hash) { Any() }) {
                val a = kept.remove(hash)
                if (a != null) {
                    a.kept = false
                    if (active !== a) {
                        a.closed = true
                        runCatching { session?.remove(a.handle, SessionHandle.DELETE_FILES) }
                    }
                }
                File(dir, hash).deleteRecursively()
                File(dir, "$hash.torrent").delete()
            }
        }
        Log.i(TAG, "dropped download $hash")
    }

    /** Clears out torrents left in [dir] by downloads that are no longer there ([wanted]: the ones that are) */
    fun tidy(dir: File, wanted: Set<String>) {
        worker.execute {
            dir.listFiles()?.forEach { f ->
                val hash = f.name.removeSuffix(".torrent")
                if (hash.matches(Regex("[0-9a-f]{40}")) && hash !in wanted && !kept.containsKey(hash)) f.deleteRecursively()
            }
        }
    }

    /** For the player's status line: "Finding peers…", "12 peers · 2.4 MB/s", or why it failed */
    fun status(): String? {
        failure?.let { return it }
        val a = active ?: return if (opening != null) I18n.torrentConnecting else null
        return try {
            val st = a.handle.status()
            val peers = st.numPeers()
            val rate = st.downloadPayloadRate() / 1048576.0
            val elapsed = System.currentTimeMillis() - a.startedAtMs
            val weak = elapsed >= 12_000L && peers in 0..3 && rate < 0.35 && st.totalPayloadDownload() < 4L * 1024L * 1024L
            I18n.torrentPeers(peers, rate, weak)
        } catch (_: Exception) { null }
    }

    fun failed(): String? = failure

    data class VideoHashInfo(val hash: String, val size: Long, val fileName: String)

    fun computeOpenSubtitlesHash(first64k: ByteArray, last64k: ByteArray, fileSize: Long): String {
        var sum = fileSize
        fun addChunk(buf: ByteArray) {
            val len = buf.size - (buf.size % 8)
            var i = 0
            while (i < len) {
                var v = 0L
                for (b in 0 until 8) {
                    v = v or ((buf[i + b].toLong() and 0xFFL) shl (b * 8))
                }
                sum += v
                i += 8
            }
        }
        addChunk(first64k)
        addChunk(last64k)
        return "%016x".format(sum)
    }

    fun videoHashInfo(): VideoHashInfo? {
        val a = active ?: return null
        if (a.closed || a.size < 131_072L || !a.path.exists()) return null
        val firstPiece = (a.offset / a.pieceLength).toInt()
        val lastPiece = ((a.offset + a.size - 1) / a.pieceLength).toInt()
        if (!a.handle.havePiece(firstPiece) || !a.handle.havePiece(lastPiece)) return null
        return runCatching {
            val head = ByteArray(65_536)
            val tail = ByteArray(65_536)
            RandomAccessFile(a.path, "r").use { raf ->
                raf.seek(0L)
                raf.readFully(head)
                raf.seek(a.size - 65_536L)
                raf.readFully(tail)
            }
            VideoHashInfo(
                hash = computeOpenSubtitlesHash(head, tail, a.size),
                size = a.size,
                fileName = a.path.name
            )
        }.getOrNull()
    }

    // ---- Reading the file as it arrives ----

    /** Waits until [piece] is downloaded (asking for it, and the next few, urgently) */
    private fun await(a: Active, piece: Int): Boolean {
        a.unlockWindow(piece)
        if (a.handle.havePiece(piece)) return true
        val lastPiece = ((a.offset + a.size - 1) / a.pieceLength).toInt()
        for (p in piece..minOf(lastPiece, piece + READ_AHEAD_PIECES)) a.handle.setPieceDeadline(p, (p - piece) * 200)
        val hasPayload = runCatching { a.handle.status().totalPayloadDownload() > 0L }.getOrDefault(false)
        val waitMs = if (a.kept && active !== a) KEPT_PIECE_WAIT_MS else if (!hasPayload) FIRST_PIECE_WAIT_MS else PIECE_WAIT_MS
        val until = System.currentTimeMillis() + waitMs
        while (!a.closed && System.currentTimeMillis() < until) {
            if (a.handle.havePiece(piece)) return true
            Thread.sleep(60)
        }
        return false
    }

    /** The file from [start], handed over piece by piece as each one arrives */
    private class PieceStream(private val a: Active, start: Long, private val end: Long) : InputStream() {
        private var pos = start
        private var raf: RandomAccessFile? = null

        override fun read(): Int {
            val one = ByteArray(1)
            return if (read(one, 0, 1) == 1) one[0].toInt() and 0xff else -1
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (pos > end || a.closed) return -1
            val piece = ((a.offset + pos) / a.pieceLength).toInt()
            if (!await(a, piece)) return -1
            // as far as the end of this piece (the next may not be here yet)
            val pieceEnd = (piece.toLong() + 1) * a.pieceLength - a.offset
            val n = minOf(len.toLong(), end - pos + 1, pieceEnd - pos).toInt()
            val file = raf ?: RandomAccessFile(a.path, "r").also { raf = it }
            file.seek(pos)
            val got = file.read(b, off, n)
            if (got > 0) pos += got
            return got
        }

        override fun close() {
            try { raf?.close() } catch (_: Exception) { }
        }
    }

    private class Server : NanoHTTPD("127.0.0.1", 0) {
        override fun serve(session: IHTTPSession): Response {
            if (session.uri.startsWith("/k/")) {
                val a = kept[session.uri.removePrefix("/k/").lowercase()] ?: return newFixedLengthResponse(Response.Status.NOT_FOUND, MIME_PLAINTEXT, "not downloading")
                return send(a, session)
            }
            val hash = session.uri.removePrefix("/t/").lowercase()
            // the torrent's details can take a while to arrive from peers: the player's first request waits
            val until = System.currentTimeMillis() + (METADATA_TIMEOUT_S + 5) * 1000L
            var a = active
            while ((a == null || a.hash != hash) && failure == null && opening == hash && System.currentTimeMillis() < until) {
                Thread.sleep(100)
                a = active
            }
            if (a == null || a.hash != hash) return newFixedLengthResponse(Response.Status.NOT_FOUND, MIME_PLAINTEXT, failure ?: "not playing")
            return send(a, session)
        }

        private fun send(a: Active, session: IHTTPSession): Response {
            // the file is created as soon as the download starts; wait for it to exist
            for (i in 0 until 50) { if (a.path.exists()) break; Thread.sleep(100) }

            val size = a.size
            var start = 0L
            var end = size - 1
            val range = session.headers["range"]
            val ranged = range != null && range.startsWith("bytes=")
            if (ranged) {
                val parts = range!!.removePrefix("bytes=").split("-")
                start = parts[0].toLongOrNull() ?: 0L
                end = parts.getOrNull(1)?.toLongOrNull()?.coerceAtMost(size - 1) ?: (size - 1)
                if (start >= size) {
                    return newFixedLengthResponse(Response.Status.RANGE_NOT_SATISFIABLE, MIME_PLAINTEXT, "").apply { addHeader("Content-Range", "bytes */$size") }
                }
            }
            val length = end - start + 1
            val response = newFixedLengthResponse(if (ranged) Response.Status.PARTIAL_CONTENT else Response.Status.OK, mime(a.path.name), PieceStream(a, start, end), length)
            response.addHeader("Accept-Ranges", "bytes")
            if (ranged) response.addHeader("Content-Range", "bytes $start-$end/$size")
            return response
        }

        private fun mime(name: String): String = when (name.substringAfterLast('.').lowercase()) {
            "mp4", "m4v" -> "video/mp4"
            "webm" -> "video/webm"
            "avi" -> "video/x-msvideo"
            "ts", "m2ts" -> "video/mp2t"
            "mov" -> "video/quicktime"
            else -> "video/x-matroska"
        }
    }
}
