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
import java.net.URI
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import kotlin.math.abs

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
    private const val READ_AHEAD_PIECES = 5
    private const val DEADLINE_STEP_MS = 350
    private const val SEEK_JUMP_THRESHOLD = 6
    private const val FIRST_PIECE_WAIT_MS = 35_000L
    private const val PIECE_WAIT_MS = 60_000L
    private const val REANNOUNCE_INTERVAL_MS = 25_000L
    private const val SEEK_REANNOUNCE_COOLDOWN_MS = 15_000L
    private const val MIN_HEALTHY_PEERS = 15
    const val SCHEME = "dxbi-torrent"

    // Đã lọc bỏ các tracker chết/timeout từ thực tế đo trên mạng VN; chỉ giữ tracker sống ổn định
    private val OPEN_TRACKERS = listOf(
        "udp://tracker.opentrackr.org:1337/announce",
        "http://tracker.opentrackr.org:1337/announce",
        "udp://open.stealth.si:80/announce",
        "udp://tracker.torrent.eu.org:451/announce",
        "udp://open.demonii.com:1337/announce",
        "udp://tracker.dler.org:6969/announce",
        "udp://explodie.org:6969/announce",
        "https://tracker.renfei.net:443/announce",
        "https://tracker.gbitt.info:443/announce",
        "http://tracker.openbittorrent.com:80/announce",
        "udp://tracker.bittor.pw:1337/announce",
        "udp://tracker.tiny-vps.com:6969/announce",
        "udp://tracker.qu.ax:6969/announce",
        "udp://tracker-udp.gbitt.info:80/announce",
        "udp://exodus.desync.com:6969/announce",
        "udp://p4p.arenabg.com:1337/announce",
        "https://tracker.tamersunion.org:443/announce",
        "http://tracker.bt4g.com:2095/announce",
    )

    private var session: SessionManager? = null
    private var server: Server? = null
    private lateinit var dir: File
    private lateinit var metaDir: File
    private val worker = Executors.newSingleThreadExecutor()
    private val fetchExecutor = Executors.newFixedThreadPool(2)
    private val prefetchExecutor = Executors.newFixedThreadPool(2)
    private val trackerDnsExecutor = Executors.newFixedThreadPool(8)
    private val peerMonitorScheduler = Executors.newSingleThreadScheduledExecutor()
    private val trackerDns = DohOkHttpDns.shared
    private var peerMonitorFuture: ScheduledFuture<*>? = null
    private val stateLock = Any()
    @Volatile private var lastDhtSavedAtMs = 0L

    /** The torrent being played */
    private class Active(
        val hash: String,
        val handle: TorrentHandle,
        val info: TorrentInfo,
        val file: Int,
        val path: File,
        val sessionDir: File
    ) {
        val offset: Long = info.files().fileOffset(file)
        val size: Long = info.files().fileSize(file)
        val pieceLength: Int = info.pieceLength()
        val startedAtMs: Long = System.currentTimeMillis()
        val firstPiece: Int = (offset / pieceLength.coerceAtLeast(1)).toInt()
        val lastPiece: Int = ((offset + size - 1).coerceAtLeast(offset) / pieceLength.coerceAtLeast(1)).toInt()
        val totalPieces: Int = info.numPieces().coerceAtLeast(lastPiece + 1)
        val windowPieces: Int = ((64L * 1024L * 1024L) / pieceLength.coerceAtLeast(1)).toInt().coerceIn(20, 96)
        val keepAlivePieces: Int = ((256L * 1024L * 1024L) / pieceLength.coerceAtLeast(1)).toInt().coerceIn(64, 320)
        private val unlocked = BooleanArray((lastPiece - firstPiece + 1).coerceAtLeast(1))
        val mainStreamGen = java.util.concurrent.atomic.AtomicLong(0L)
        @Volatile private var activeMainStream: PieceStream? = null
        @Volatile var waitingSinceMs: Long = 0L
        @Volatile var lastSeekReannounceMs: Long = 0L
        private var seekFocusPiece: Int = -1
        private var lastWindowPiece: Int = -1
        private var streamingPhaseStarted: Boolean = false
        @Volatile var firstPieceLogged: Boolean = false
        @Volatile var closed = false

        @Synchronized
        fun createMainStream(start: Long, end: Long): PieceStream {
            activeMainStream?.cancelStream()
            val gen = mainStreamGen.incrementAndGet()
            val stream = PieceStream(this, start, end, isProbe = false, streamGen = gen)
            activeMainStream = stream
            return stream
        }

        @Synchronized
        fun boostProbePieces(startPiece: Int, endPiece: Int) {
            if (closed) return
            val lo = startPiece.coerceIn(firstPiece, lastPiece)
            val hi = minOf(lastPiece, minOf(endPiece.coerceIn(lo, lastPiece), lo + 5))
            for (p in lo..hi) {
                if (!handle.havePiece(p)) {
                    handle.piecePriority(p, Priority.TOP_PRIORITY)
                    handle.setPieceDeadline(p, (p - lo) * 80)
                }
            }
        }

        @Synchronized
        fun markTailUnlocked() {
            if (closed) return
            val tailStart = maxOf(firstPiece, lastPiece - 2)
            for (p in tailStart..lastPiece) {
                val idx = p - firstPiece
                if (idx in unlocked.indices) unlocked[idx] = true
            }
        }

        @Synchronized
        fun enterBootstrapPhase() {
            if (closed) return
            streamingPhaseStarted = false
            lastWindowPiece = -1
            handle.prioritizePieces(buildBootstrapPiecePriorities(totalPieces, firstPiece, lastPiece, keepAlivePieces))
            handle.setPieceDeadline(firstPiece, 0)
            if (firstPiece + 1 <= lastPiece) handle.setPieceDeadline(firstPiece + 1, 200)
            if (lastPiece > firstPiece + 1) {
                handle.setPieceDeadline(lastPiece, 250)
                if (lastPiece - 1 > firstPiece + 1) handle.setPieceDeadline(lastPiece - 1, 500)
            }
            for (p in (firstPiece + 2)..minOf(lastPiece, firstPiece + 4)) {
                handle.setPieceDeadline(p, 550 + (p - firstPiece - 2) * DEADLINE_STEP_MS)
            }
        }

        @Synchronized
        fun onPieceArrived(piece: Int, expectedGen: Long) {
            if (closed || expectedGen != mainStreamGen.get()) return
            if (!streamingPhaseStarted && piece <= firstPiece + 1 && handle.havePiece(firstPiece)) {
                unlockWindow(piece, expectedGen)
            }
        }

        @Synchronized
        fun unlockWindow(fromPiece: Int, expectedGen: Long) {
            if (closed || expectedGen != mainStreamGen.get()) return
            val safeFrom = fromPiece.coerceIn(firstPiece, lastPiece)
            val tailGuard = (lastPiece - 1).coerceAtLeast(firstPiece)
            if (!streamingPhaseStarted) {
                // Pha 1 (Bootstrap): chỉ giữ đúng firstPiece/firstPiece+1/lastPiece để đua xong header thật nhanh
                if (safeFrom <= firstPiece && !handle.havePiece(firstPiece)) {
                    handle.setPieceDeadline(firstPiece, 0)
                    return
                }
                streamingPhaseStarted = true
                if (safeFrom > firstPiece + 1 && !handle.havePiece(safeFrom)) {
                    val oldFrom = lastWindowPiece
                    handle.clearPieceDeadlines()
                    seekFocusPiece = safeFrom
                    lastWindowPiece = safeFrom
                    handle.prioritizePieces(
                        buildSeekFocusPriorities(totalPieces, firstPiece, lastPiece, safeFrom, windowPieces, keepAlivePieces)
                    )
                    handle.setPieceDeadline(safeFrom, 0)
                    if (safeFrom + 1 <= lastPiece) handle.setPieceDeadline(safeFrom + 1, 250)
                    if (safeFrom + 2 <= lastPiece) handle.setPieceDeadline(safeFrom + 2, 600)
                    if (safeFrom + 3 <= lastPiece) handle.setPieceDeadline(safeFrom + 3, 1000)
                    if (safeFrom + 4 <= lastPiece) handle.setPieceDeadline(safeFrom + 4, 1400)
                    if (safeFrom + 5 <= lastPiece) handle.setPieceDeadline(safeFrom + 5, 1800)
                    Log.i(TAG, "seek_focus piece=$safeFrom (from=$oldFrom)")
                    return
                }
                lastWindowPiece = safeFrom
                handle.prioritizePieces(
                    buildSlidingWindowPriorities(totalPieces, firstPiece, lastPiece, safeFrom, windowPieces, keepAlivePieces)
                )
                val deadlineEnd = minOf(lastPiece, safeFrom + READ_AHEAD_PIECES)
                for (p in safeFrom..deadlineEnd) {
                    handle.setPieceDeadline(p, (p - safeFrom) * DEADLINE_STEP_MS)
                }
                return
            }
            if (seekFocusPiece >= 0) {
                if (safeFrom == seekFocusPiece && !handle.havePiece(safeFrom)) {
                    handle.setPieceDeadline(safeFrom, 0)
                    if (safeFrom + 1 <= lastPiece) handle.setPieceDeadline(safeFrom + 1, 250)
                    if (safeFrom + 2 <= lastPiece) handle.setPieceDeadline(safeFrom + 2, 600)
                    return
                }
                if (abs(safeFrom - seekFocusPiece) <= 2 && handle.havePiece(seekFocusPiece)) {
                    seekFocusPiece = -1
                    lastWindowPiece = safeFrom
                    handle.prioritizePieces(
                        buildSlidingWindowPriorities(totalPieces, firstPiece, lastPiece, safeFrom, windowPieces, keepAlivePieces)
                    )
                    val deadlineEnd = minOf(lastPiece, safeFrom + READ_AHEAD_PIECES)
                    for (p in safeFrom..deadlineEnd) {
                        handle.setPieceDeadline(p, (p - safeFrom) * DEADLINE_STEP_MS)
                    }
                    return
                }
            }
            if (safeFrom == lastWindowPiece && seekFocusPiece < 0) return
            val jump = abs(safeFrom - lastWindowPiece)
            val refocusSeek = seekFocusPiece >= 0 && abs(safeFrom - seekFocusPiece) > 2
            if (jump >= SEEK_JUMP_THRESHOLD || refocusSeek) {
                if (!handle.havePiece(safeFrom)) {
                    val oldFrom = lastWindowPiece
                    handle.clearPieceDeadlines()
                    seekFocusPiece = safeFrom
                    lastWindowPiece = safeFrom
                    handle.prioritizePieces(
                        buildSeekFocusPriorities(totalPieces, firstPiece, lastPiece, safeFrom, windowPieces, keepAlivePieces)
                    )
                    handle.setPieceDeadline(safeFrom, 0)
                    if (safeFrom + 1 <= lastPiece) handle.setPieceDeadline(safeFrom + 1, 250)
                    if (safeFrom + 2 <= lastPiece) handle.setPieceDeadline(safeFrom + 2, 600)
                    if (safeFrom + 3 <= lastPiece) handle.setPieceDeadline(safeFrom + 3, 1000)
                    if (safeFrom + 4 <= lastPiece) handle.setPieceDeadline(safeFrom + 4, 1400)
                    if (safeFrom + 5 <= lastPiece) handle.setPieceDeadline(safeFrom + 5, 1800)
                    Log.i(TAG, "seek_focus piece=$safeFrom (from=$oldFrom)")
                    return
                } else {
                    seekFocusPiece = -1
                    if (jump >= 8) {
                        handle.clearPieceDeadlines()
                        handle.prioritizePieces(
                            buildSlidingWindowPriorities(totalPieces, firstPiece, lastPiece, safeFrom, windowPieces, keepAlivePieces)
                        )
                    }
                    lastWindowPiece = safeFrom
                    val deadlineEnd = minOf(lastPiece, safeFrom + READ_AHEAD_PIECES)
                    for (p in safeFrom..deadlineEnd) {
                        handle.setPieceDeadline(p, (p - safeFrom) * DEADLINE_STEP_MS)
                    }
                    return
                }
            } else {
                // Trượt tuần tự: xóa mảnh vừa đi qua (trừ đầu/cuối), mở dần biên trước
                for (p in lastWindowPiece until safeFrom) {
                    if (p != firstPiece && p != lastPiece && p != tailGuard) {
                        handle.piecePriority(p, Priority.IGNORE)
                    }
                }
                val oldEnd = minOf(lastPiece, lastWindowPiece + windowPieces)
                val newEnd = minOf(lastPiece, safeFrom + windowPieces)
                for (p in (oldEnd + 1)..newEnd) {
                    handle.piecePriority(p, Priority.DEFAULT)
                }
                val oldKeepEnd = minOf(lastPiece, lastWindowPiece + windowPieces + keepAlivePieces)
                val newKeepEnd = minOf(lastPiece, safeFrom + windowPieces + keepAlivePieces)
                for (p in (oldKeepEnd + 1)..newKeepEnd) {
                    handle.piecePriority(p, Priority.LOW)
                }
                handle.piecePriority(safeFrom, Priority.TOP_PRIORITY)
                for (p in (safeFrom + 1)..minOf(lastPiece, safeFrom + 3)) {
                    handle.piecePriority(p, Priority.SIX)
                }
            }
            lastWindowPiece = safeFrom
            val deadlineEnd = minOf(lastPiece, safeFrom + READ_AHEAD_PIECES)
            for (p in safeFrom..deadlineEnd) {
                handle.setPieceDeadline(p, (p - safeFrom) * DEADLINE_STEP_MS)
            }
        }
    }

    internal fun rewriteUdpTrackerWithIp(trackerUrl: String, resolvedIp: String?): String? {
        val trimmed = trackerUrl.trim()
        if (!trimmed.startsWith("udp://", ignoreCase = true)) return trimmed
        val ip = resolvedIp?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val uri = runCatching { URI(trimmed) }.getOrNull() ?: return null
        val host = uri.host ?: return null
        if (host == ip) return trimmed
        val portPart = if (uri.port > 0) ":${uri.port}" else ""
        val path = uri.rawPath.orEmpty()
        val query = uri.rawQuery?.let { "?$it" }.orEmpty()
        return "udp://$ip$portPart$path$query"
    }

    internal fun buildBootstrapPiecePriorities(
        totalPieces: Int,
        firstPiece: Int,
        lastPiece: Int,
        keepAlivePieces: Int = 64
    ): Array<Priority> {
        if (totalPieces <= 0) return emptyArray()
        val f = firstPiece.coerceIn(0, totalPieces - 1)
        val l = lastPiece.coerceIn(f, totalPieces - 1)
        val arr = Array(totalPieces) { Priority.IGNORE }
        // Keep a wide LOW-priority horizon so peers stay INTERESTED during bootstrap
        val keepEnd = minOf(l, f + 15 + keepAlivePieces.coerceAtLeast(0))
        for (p in (f + 16)..keepEnd) {
            arr[p] = Priority.LOW
        }
        for (p in (f + 5)..minOf(l, f + 15)) {
            arr[p] = Priority.DEFAULT
        }
        for (p in (f + 2)..minOf(l, f + 4)) {
            arr[p] = Priority.SIX
        }
        arr[(l - 1).coerceAtLeast(f)] = Priority.SIX
        arr[l] = Priority.TOP_PRIORITY
        arr[f] = Priority.TOP_PRIORITY
        arr[(f + 1).coerceAtMost(l)] = Priority.TOP_PRIORITY
        return arr
    }

    internal fun buildSeekFocusPriorities(
        totalPieces: Int,
        firstPiece: Int,
        lastPiece: Int,
        targetPiece: Int,
        windowPieces: Int = 24,
        keepAlivePieces: Int = 128
    ): Array<Priority> {
        if (totalPieces <= 0) return emptyArray()
        val f = firstPiece.coerceIn(0, totalPieces - 1)
        val l = lastPiece.coerceIn(f, totalPieces - 1)
        val t = targetPiece.coerceIn(f, l)
        val arr = Array(totalPieces) { Priority.IGNORE }
        // Keep-alive LOW tail ahead so libtorrent never marks NOT_INTERESTED and drops peers on seek
        val winEnd = minOf(l, t + windowPieces.coerceAtLeast(15))
        val keepEnd = minOf(l, winEnd + keepAlivePieces.coerceAtLeast(0))
        for (p in (winEnd + 1)..keepEnd) {
            arr[p] = Priority.LOW
        }
        for (p in (t + 6)..winEnd) {
            arr[p] = Priority.DEFAULT
        }
        for (p in (t + 2)..minOf(l, t + 5)) {
            arr[p] = Priority.SIX
        }
        arr[t] = Priority.TOP_PRIORITY
        arr[(t + 1).coerceAtMost(l)] = Priority.TOP_PRIORITY
        arr[f] = Priority.SIX
        arr[(l - 1).coerceAtLeast(f)] = Priority.SIX
        arr[l] = Priority.SIX
        return arr
    }

    internal fun isMetadataProbeRange(
        ranged: Boolean,
        hasExplicitEnd: Boolean,
        start: Long,
        end: Long,
        totalSize: Long
    ): Boolean {
        if (!ranged || totalSize <= 16L * 1024L * 1024L) return false
        val len = (end - start + 1L).coerceAtLeast(0L)
        if (hasExplicitEnd && len <= 4L * 1024L * 1024L) return true
        val tailWindow = if (totalSize > 256L * 1024L * 1024L) 8L * 1024L * 1024L else 4L * 1024L * 1024L
        if (!hasExplicitEnd && totalSize > 32L * 1024L * 1024L && (totalSize - start) <= tailWindow) return true
        return false
    }

    internal fun isWeakTorrentStatus(
        elapsedSinceStartMs: Long,
        waitElapsedMs: Long,
        peers: Int,
        rateMb: Double,
        totalPayloadBytes: Long
    ): Boolean {
        if (waitElapsedMs >= 10_000L && rateMb < 0.15) return true
        if (totalPayloadBytes < 2L * 1024L * 1024L && elapsedSinceStartMs >= 15_000L && rateMb < 0.15 && peers <= 5) return true
        return false
    }

    internal fun buildSlidingWindowPriorities(
        totalPieces: Int,
        firstPiece: Int,
        lastPiece: Int,
        fromPiece: Int,
        windowPieces: Int,
        keepAlivePieces: Int = 128
    ): Array<Priority> {
        if (totalPieces <= 0) return emptyArray()
        val f = firstPiece.coerceIn(0, totalPieces - 1)
        val l = lastPiece.coerceIn(f, totalPieces - 1)
        val safeFrom = fromPiece.coerceIn(f, l)
        val winEnd = minOf(l, safeFrom + windowPieces.coerceAtLeast(1))
        val keepEnd = minOf(l, winEnd + keepAlivePieces.coerceAtLeast(0))
        val arr = Array(totalPieces) { Priority.IGNORE }
        for (p in (winEnd + 1)..keepEnd) {
            arr[p] = Priority.LOW
        }
        for (p in safeFrom..winEnd) {
            arr[p] = Priority.DEFAULT
        }
        arr[f] = Priority.SIX
        arr[(l - 1).coerceAtLeast(f)] = Priority.SIX
        arr[l] = Priority.SIX
        arr[safeFrom] = Priority.TOP_PRIORITY
        for (p in (safeFrom + 1)..minOf(l, safeFrom + 3)) {
            arr[p] = Priority.SIX
        }
        return arr
    }

    internal fun collectPiecesToUnlock(
        firstPiece: Int,
        lastPiece: Int,
        windowPieces: Int,
        fromPiece: Int,
        unlocked: BooleanArray
    ): List<Int> {
        val safeFrom = fromPiece.coerceIn(firstPiece, lastPiece)
        val targetEnd = minOf(lastPiece, safeFrom + windowPieces)
        val newlyUnlocked = ArrayList<Int>()
        for (p in safeFrom..targetEnd) {
            val idx = p - firstPiece
            if (idx in unlocked.indices && !unlocked[idx]) {
                unlocked[idx] = true
                newlyUnlocked.add(p)
            }
        }
        return newlyUnlocked
    }

    @Volatile private var active: Active? = null
    @Volatile private var opening: String? = null
    @Volatile private var openingToken: Long = 0L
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
            listenInterfaces("0.0.0.0:0")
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
            setString(settings_pack.string_types.peer_fingerprint.swigValue(), "-qB4600-")
            setString(settings_pack.string_types.user_agent.swigValue(), "qBittorrent/4.6.0")
            setBoolean(settings_pack.bool_types.allow_multiple_connections_per_ip.swigValue(), true)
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
            setBoolean(settings_pack.bool_types.strict_end_game_mode.swigValue(), false)
            setInteger(settings_pack.int_types.out_enc_policy.swigValue(), 1)
            setInteger(settings_pack.int_types.in_enc_policy.swigValue(), 1)
            setInteger(settings_pack.int_types.mixed_mode_algorithm.swigValue(), settings_pack.bandwidth_mixed_algo_t.prefer_tcp.swigValue())
            setInteger(settings_pack.int_types.connection_speed.swigValue(), 80)
            setInteger(settings_pack.int_types.peer_connect_timeout.swigValue(), 5)
            setInteger(settings_pack.int_types.request_timeout.swigValue(), 10)
            setInteger(settings_pack.int_types.piece_timeout.swigValue(), 15)
            setInteger(settings_pack.int_types.whole_pieces_threshold.swigValue(), 10)
            setInteger(settings_pack.int_types.max_queued_disk_bytes.swigValue(), 16 * 1024 * 1024)
            setInteger(settings_pack.int_types.aio_threads.swigValue(), 4)
            setInteger(settings_pack.int_types.tracker_receive_timeout.swigValue(), 10)
            setInteger(settings_pack.int_types.num_want.swigValue(), 120)
            setInteger(settings_pack.int_types.file_pool_size.swigValue(), 16)
            setInteger(settings_pack.int_types.max_out_request_queue.swigValue(), 200)
        }
        val s = SessionManager(false)
        val stateFile = File(metaDir, "dht_session.state")
        val params = if (stateFile.exists() && stateFile.length() in 64L..524_288L) {
            runCatching {
                SessionParams(stateFile.readBytes()).apply { setSettings(settings) }
            }.getOrElse { SessionParams(settings) }
        } else {
            SessionParams(settings)
        }
        s.start(params)
        if (!s.isDhtRunning) s.startDht()
        session = s
        server = Server().also { it.start(NanoHTTPD.SOCKET_READ_TIMEOUT, true) }
        Log.i(TAG, "engine up, web server on ${server!!.listeningPort}, dhtRunning=${s.isDhtRunning}, dhtNodes=${s.dhtNodes()}")
        val prewarmHosts = OPEN_TRACKERS.asSequence()
            .filter { it.startsWith("udp://", ignoreCase = true) }
            .mapNotNull { runCatching { URI(it).host }.getOrNull() }
            .distinct()
            .toList()
        for (h in prewarmHosts) {
            trackerDnsExecutor.execute { runCatching { trackerDns.resolveIpv4OrNull(h) } }
        }
    }

    private fun persistDhtStateIfReady(force: Boolean = false) {
        val s = session ?: return
        val mDir = if (::metaDir.isInitialized) metaDir else return
        val now = System.currentTimeMillis()
        if (!force && now - lastDhtSavedAtMs < 5L * 60_000L) return
        if (s.dhtNodes() < 20) return
        lastDhtSavedAtMs = now
        worker.execute {
            runCatching {
                val bytes = s.saveState()
                if (bytes.size in 64..524_288) {
                    val dst = File(mDir, "dht_session.state")
                    val tmp = File(mDir, "dht_session.state.tmp.${System.nanoTime()}")
                    tmp.writeBytes(bytes)
                    if (!tmp.renameTo(dst)) {
                        dst.writeBytes(bytes)
                        tmp.delete()
                    }
                }
            }
        }
    }

    fun prefetchMetadata(context: Context, hashes: List<String>) {
        val mDir = File(context.applicationContext.cacheDir, "torrent-meta").apply { mkdirs() }
        val targets = hashes.asSequence()
            .map { it.trim().lowercase() }
            .filter { it.length == 40 }
            .distinct()
            .take(2)
            .toList()
        for (h in targets) {
            prefetchExecutor.execute {
                runCatching { TorrentMetaCache.fetchAndCache(mDir, h) }
            }
        }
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
            .take(25)
            .toList() + OPEN_TRACKERS).distinct().take(40)

    private fun resolveTrackersFast(rawTrackers: List<String>, timeoutMs: Long = 1000L): List<String> {
        val udpHosts = rawTrackers.asSequence()
            .filter { it.startsWith("udp://", ignoreCase = true) }
            .mapNotNull { runCatching { URI(it).host }.getOrNull() }
            .distinct()
            .toList()
        val resolvedMap = ConcurrentHashMap<String, String>()
        val completedHosts = ConcurrentHashMap.newKeySet<String>()
        if (udpHosts.isNotEmpty()) {
            val latch = CountDownLatch(udpHosts.size)
            for (h in udpHosts) {
                trackerDnsExecutor.execute {
                    try {
                        trackerDns.resolveIpv4OrNull(h)?.let { ip -> resolvedMap[h] = ip }
                    } finally {
                        completedHosts.add(h)
                        latch.countDown()
                    }
                }
            }
            runCatching { latch.await(timeoutMs, TimeUnit.MILLISECONDS) }
        }
        val openSet = OPEN_TRACKERS.toSet()
        return rawTrackers.mapNotNull { tr ->
            if (tr.startsWith("udp://", ignoreCase = true)) {
                val h = runCatching { URI(tr).host }.getOrNull()
                val ip = h?.let { resolvedMap[it] }
                when {
                    ip != null -> rewriteUdpTrackerWithIp(tr, ip)
                    h == null || h !in completedHosts -> tr
                    tr in openSet && resolvedMap.isEmpty() -> tr
                    else -> null
                }
            } else {
                tr
            }
        }.distinct()
    }

    /**
     * Starts fetching [infoHash] (file [fileIdx], or the biggest video in it when -1) and returns the
     * address the player reads it from. Getting the torrent's details from peers happens in the
     * background: the address answers once they're in.
     */
    fun open(context: Context, infoHash: String, fileIdx: Int, trackers: List<String>, nameHint: String): String {
        ensure(context)
        val hash = infoHash.lowercase()
        val needsStart = synchronized(stateLock) {
            val current = active
            if (current != null && current.hash == hash && !current.closed) {
                false
            } else {
                true
            }
        }
        if (needsStart) {
            close()
            val token = synchronized(stateLock) {
                openingToken++
                opening = hash
                failure = null
                openingToken
            }
            fetchExecutor.execute { start(hash, fileIdx, trackers, nameHint, token) }
        }
        return "http://127.0.0.1:${server!!.listeningPort}/t/$hash"
    }

    private fun start(hash: String, fileIdx: Int, trackers: List<String>, nameHint: String, token: Long) {
        val s = session ?: return
        val tOpenMs = System.currentTimeMillis()
        try {
            if (synchronized(stateLock) { openingToken != token }) return
            val allTrackers = sanitizeTrackers(trackers)
            val preResolvedTrackers = resolveTrackersFast(allTrackers, timeoutMs = 1000L)
            val magnet = buildString {
                append("magnet:?xt=urn:btih:").append(hash)
                for (t in preResolvedTrackers) append("&tr=").append(java.net.URLEncoder.encode(t, "UTF-8"))
            }
            // the torrent's file list and pieces: disk cache -> HTTP itorrents.org (~250ms) -> DHT fetchMagnet
            val cachedMeta = File(metaDir, "$hash.torrent")
            val bytes = (if (cachedMeta.length() > 32L) {
                runCatching { cachedMeta.readBytes() }.getOrNull()
            } else {
                null
            }) ?: TorrentMetaCache.fetchAndCache(metaDir, hash)
                ?: s.fetchMagnet(magnet, METADATA_TIMEOUT_S, dir)?.also { data ->
                    runCatching {
                        cachedMeta.writeBytes(data)
                        val old = metaDir.listFiles { f -> f.isFile && f.name.endsWith(".torrent") }
                            ?.sortedByDescending { it.lastModified() }?.drop(40)
                        old?.forEach { it.delete() }
                    }
                }
            if (synchronized(stateLock) { openingToken != token }) return
            if (bytes == null) {
                synchronized(stateLock) {
                    if (openingToken == token) failure = I18n.torrentNoSeeders
                }
                return
            }
            val tMetaMs = System.currentTimeMillis() - tOpenMs
            val info = TorrentInfo.bdecode(bytes)
            val files = info.files()
            val pick = if (fileIdx in 0 until files.numFiles()) fileIdx else chooseFile(info, nameHint)
            val avail = runCatching { android.os.StatFs(dir.path).availableBytes }.getOrDefault(Long.MAX_VALUE)
            val needed = minOf(files.fileSize(pick), 512L * 1024L * 1024L) + 180L * 1024L * 1024L
            if (avail < needed) {
                synchronized(stateLock) {
                    if (openingToken == token) failure = I18n.torrentLowStorage(needed / 1048576)
                }
                return
            }
            if (synchronized(stateLock) { openingToken != token }) return
            // only the file being watched is downloaded into an isolated session directory
            val saveDir = File(dir, "${hash}_${System.nanoTime()}").apply { mkdirs() }
            val priorities = Array(files.numFiles()) { if (it == pick) Priority.DEFAULT else Priority.IGNORE }
            s.download(info, saveDir, null, priorities, null, org.libtorrent4j.swig.torrent_flags_t())
            val handle = s.find(Sha1Hash.parseHex(hash)) ?: run {
                runCatching { saveDir.deleteRecursively() }
                synchronized(stateLock) { if (openingToken == token) failure = I18n.torrentInitError }
                return
            }
            // Giữ lại tracker nhúng sẵn trong file .torrent (đọc TRƯỚC khi replaceTrackers)
            val embeddedTrackers = runCatching { handle.trackers().map { it.url() } }.getOrDefault(emptyList())
            val a = Active(hash, handle, info, pick, File(saveDir, files.filePath(pick)), saveDir)
            a.enterBootstrapPhase()
            runCatching { handle.replaceTrackers(preResolvedTrackers.map { AnnounceEntry(it) }) }
            handle.forceReannounce(0, -1, TorrentHandle.IGNORE_MIN_INTERVAL)
            handle.forceDHTAnnounce()
            val accepted = synchronized(stateLock) {
                if (openingToken != token) {
                    false
                } else {
                    active = a
                    true
                }
            }
            if (!accepted) {
                a.closed = true
                try { s.remove(handle, SessionHandle.DELETE_FILES) } catch (_: Exception) { }
                runCatching { saveDir.deleteRecursively() }
                return
            }
            val extraEmbedded = embeddedTrackers.filterNot { it in allTrackers }.take(20)
            if (extraEmbedded.isNotEmpty()) {
                trackerDnsExecutor.execute {
                    if (a.closed || active !== a) return@execute
                    val extraResolved = resolveTrackersFast(extraEmbedded, timeoutMs = 1500L)
                    if (a.closed || active !== a || extraResolved.isEmpty()) return@execute
                    runCatching {
                        for (tr in extraResolved) {
                            if (a.closed || active !== a) return@runCatching
                            a.handle.addTracker(AnnounceEntry(tr))
                        }
                        a.handle.forceReannounce(0, -1, TorrentHandle.IGNORE_MIN_INTERVAL)
                    }
                }
            }
            schedulePeerMonitor(a)
            Log.i(TAG, "t_meta=${tMetaMs}ms trackers=${preResolvedTrackers.size}+${extraEmbedded.size} playing ${files.filePath(pick)} (${a.size / 1048576} MB), dhtNodes=${s.dhtNodes()}")
            persistDhtStateIfReady(force = false)
        } catch (e: Exception) {
            Log.w(TAG, "couldn't open $hash", e)
            synchronized(stateLock) {
                if (openingToken == token) failure = I18n.torrentOpenError
            }
        }
    }

    private fun schedulePeerMonitor(a: Active) {
        peerMonitorFuture?.cancel(false)
        peerMonitorFuture = peerMonitorScheduler.scheduleWithFixedDelay({
            if (a.closed || active !== a) {
                peerMonitorFuture?.cancel(false)
                return@scheduleWithFixedDelay
            }
            runCatching {
                val st = a.handle.status()
                val peers = st.numPeers()
                if (!a.firstPieceLogged && a.handle.havePiece(a.firstPiece)) {
                    a.firstPieceLogged = true
                    val tFirst = System.currentTimeMillis() - a.startedAtMs
                    val rateMb = st.downloadPayloadRate() / 1048576.0
                    Log.i(TAG, "t_first_piece=${tFirst}ms peers=$peers seeds=${st.numSeeds()} rate=${"%.2f".format(rateMb)} MB/s")
                }
                if (peers < MIN_HEALTHY_PEERS) {
                    a.handle.forceReannounce(0, -1, TorrentHandle.IGNORE_MIN_INTERVAL)
                    a.handle.forceDHTAnnounce()
                }
            }
        }, 5L, REANNOUNCE_INTERVAL_MS / 1000L, TimeUnit.SECONDS)
    }

    // Stremio sends the file to play; when it doesn't, the biggest non-sample video file is the film/episode
    private fun chooseFile(info: TorrentInfo, nameHint: String): Int {
        val files = info.files()
        val videos = (0 until files.numFiles()).filter { Regex("""\.(mkv|mp4|m4v|avi|mov|webm|ts|m2ts|wmv|flv)$""", RegexOption.IGNORE_CASE).containsMatchIn(files.fileName(it)) }
        val nonSampleVideos = videos.filter {
            !Regex("""(^|[/\\._ -])sample([/\\._ -]|$)""", RegexOption.IGNORE_CASE).containsMatchIn(files.fileName(it))
        }
        val pool = nonSampleVideos.ifEmpty { videos }.ifEmpty { (0 until files.numFiles()).toList() }
        val hinted = if (nameHint.isNotBlank()) pool.filter { files.fileName(it).contains(nameHint, ignoreCase = true) } else emptyList()
        return (hinted.ifEmpty { pool }).maxByOrNull { files.fileSize(it) } ?: 0
    }

    /** Immediately marks the active torrent as closing (safe on Main thread) and cleans up on IO */
    fun closeAsync() {
        peerMonitorFuture?.cancel(false)
        peerMonitorFuture = null
        val a = synchronized(stateLock) {
            openingToken++
            opening = null
            val prev = active
            active = null
            prev?.closed = true
            prev
        } ?: return
        worker.execute {
            try { session?.remove(a.handle, SessionHandle.DELETE_FILES) } catch (_: Exception) { }
            persistDhtStateIfReady(force = true)
            runCatching { Thread.sleep(250L) }
            runCatching { a.sessionDir.deleteRecursively() }
            val idle = synchronized(stateLock) { active == null && opening == null }
            if (idle) {
                runCatching { dir.listFiles()?.forEach { it.deleteRecursively() } }
            }
            Log.i(TAG, "closed ${a.hash}")
        }
    }

    /** Stops the download and deletes only its isolated session directory */
    fun close() {
        peerMonitorFuture?.cancel(false)
        peerMonitorFuture = null
        val a = synchronized(stateLock) {
            openingToken++
            opening = null
            val prev = active
            active = null
            prev?.closed = true
            prev
        } ?: return
        try { session?.remove(a.handle, SessionHandle.DELETE_FILES) } catch (_: Exception) { }
        persistDhtStateIfReady(force = true)
        worker.execute {
            runCatching { Thread.sleep(250L) }
            runCatching { a.sessionDir.deleteRecursively() }
            val idle = synchronized(stateLock) { active == null && opening == null }
            if (idle) {
                runCatching { dir.listFiles()?.forEach { it.deleteRecursively() } }
            }
        }
        Log.i(TAG, "closed ${a.hash}")
    }

    /** For the player's status line: "Finding peers…", "12 peers · 2.4 MB/s", or why it failed */
    fun status(): String? {
        failure?.let { return it }
        val a = active ?: return if (opening != null) I18n.torrentConnecting else null
        return try {
            val st = a.handle.status()
            val peers = st.numPeers()
            val rate = st.downloadPayloadRate() / 1048576.0
            val now = System.currentTimeMillis()
            val elapsed = now - a.startedAtMs
            val waitElapsed = a.waitingSinceMs.let { if (it > 0L) (now - it).coerceAtLeast(0L) else 0L }
            val weak = isWeakTorrentStatus(elapsed, waitElapsed, peers, rate, st.totalPayloadDownload())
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
        val pLen = a.pieceLength.toLong().coerceAtLeast(1L)
        val headStartPiece = (a.offset / pLen).toInt()
        val headEndPiece = ((a.offset + 65_536L - 1L) / pLen).toInt()
        val tailStartPiece = ((a.offset + a.size - 65_536L) / pLen).toInt()
        val tailEndPiece = ((a.offset + a.size - 1L) / pLen).toInt()
        for (p in headStartPiece..headEndPiece) {
            if (!a.handle.havePiece(p)) return null
        }
        for (p in tailStartPiece..tailEndPiece) {
            if (!a.handle.havePiece(p)) return null
        }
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
    private fun awaitPiece(
        a: Active,
        piece: Int,
        isProbe: Boolean,
        streamGen: Long,
        isCancelled: () -> Boolean = { false }
    ): Boolean {
        if (a.handle.havePiece(piece)) {
            if (!isProbe) {
                a.waitingSinceMs = 0L
                if (!a.firstPieceLogged && piece == a.firstPiece) {
                    a.firstPieceLogged = true
                    val st = runCatching { a.handle.status() }.getOrNull()
                    Log.i(TAG, "t_first_piece=${System.currentTimeMillis() - a.startedAtMs}ms peers=${st?.numPeers() ?: 0} seeds=${st?.numSeeds() ?: 0}")
                }
            }
            return true
        }
        val waitStart = System.currentTimeMillis()
        if (!isProbe) {
            a.waitingSinceMs = waitStart
        }
        val lastPiece = a.lastPiece
        if (isProbe) {
            a.handle.piecePriority(piece, Priority.TOP_PRIORITY)
            a.handle.setPieceDeadline(piece, 0)
        } else {
            for (p in piece..minOf(lastPiece, piece + READ_AHEAD_PIECES)) {
                a.handle.setPieceDeadline(p, (p - piece) * DEADLINE_STEP_MS)
            }
        }
        val hasPayload = runCatching { a.handle.status().totalPayloadDownload() > 0L }.getOrDefault(false)
        val waitMs = if (!hasPayload) FIRST_PIECE_WAIT_MS else PIECE_WAIT_MS
        val until = waitStart + waitMs
        try {
            while (!a.closed && !isCancelled() && System.currentTimeMillis() < until) {
                if (!isProbe && streamGen != a.mainStreamGen.get()) return false
                if (a.handle.havePiece(piece)) {
                    val now = System.currentTimeMillis()
                    if (!isProbe) {
                        a.waitingSinceMs = 0L
                        val waited = now - waitStart
                        if (waited >= 200L) {
                            val st = runCatching { a.handle.status() }.getOrNull()
                            Log.i(TAG, "t_piece=${waited}ms piece=$piece peers=${st?.numPeers() ?: 0} seeds=${st?.numSeeds() ?: 0}")
                        }
                        if (piece == a.firstPiece && !a.firstPieceLogged) {
                            a.firstPieceLogged = true
                            val st = runCatching { a.handle.status() }.getOrNull()
                            Log.i(TAG, "t_first_piece=${now - a.startedAtMs}ms peers=${st?.numPeers() ?: 0} seeds=${st?.numSeeds() ?: 0}")
                        }
                    }
                    return true
                }
                val now = System.currentTimeMillis()
                if (!isProbe && (now - waitStart) >= 4_000L && (now - a.lastSeekReannounceMs) >= SEEK_REANNOUNCE_COOLDOWN_MS) {
                    a.lastSeekReannounceMs = now
                    runCatching {
                        val peers = a.handle.status().numPeers()
                        if (peers < MIN_HEALTHY_PEERS) {
                            a.handle.forceReannounce(0, -1, TorrentHandle.IGNORE_MIN_INTERVAL)
                            a.handle.forceDHTAnnounce()
                        }
                    }
                }
                Thread.sleep(50)
            }
            return false
        } finally {
            if (!isProbe && a.waitingSinceMs == waitStart) {
                a.waitingSinceMs = 0L
            }
        }
    }

    /** The file from [start], handed over piece by piece as each one arrives */
    private class PieceStream(
        private val a: Active,
        start: Long,
        private val end: Long,
        private val isProbe: Boolean,
        private val streamGen: Long
    ) : InputStream() {
        private var pos = start
        private var raf: RandomAccessFile? = null
        private var lastPieceRequested = -1
        @Volatile private var cancelled = false

        fun cancelStream() {
            cancelled = true
        }

        override fun read(): Int {
            val one = ByteArray(1)
            return if (read(one, 0, 1) == 1) one[0].toInt() and 0xff else -1
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (pos > end || a.closed || cancelled) return -1
            if (!isProbe && streamGen != a.mainStreamGen.get()) return -1
            val piece = ((a.offset + pos) / a.pieceLength).toInt()
            if (piece != lastPieceRequested) {
                lastPieceRequested = piece
                if (isProbe) {
                    a.boostProbePieces(piece, piece)
                } else {
                    a.unlockWindow(piece, streamGen)
                }
            }
            if (!awaitPiece(a, piece, isProbe, streamGen) { cancelled || (!isProbe && streamGen != a.mainStreamGen.get()) }) return -1
            if (!isProbe) {
                a.onPieceArrived(piece, streamGen)
            }
            // as far as the end of this piece (the next may not be here yet)
            val pieceEnd = (piece.toLong() + 1) * a.pieceLength - a.offset
            val n = minOf(len.toLong(), end - pos + 1, pieceEnd - pos).toInt()
            var waitFile = 0
            while (!a.path.exists() && !a.closed && !cancelled && waitFile < 80) {
                if (!isProbe && streamGen != a.mainStreamGen.get()) return -1
                waitFile++
                Thread.sleep(25)
            }
            if (!a.path.exists()) return -1
            val file = raf ?: RandomAccessFile(a.path, "r").also { raf = it }
            file.seek(pos)
            var got = file.read(b, off, n)
            var retries = 0
            while (got <= 0 && !a.closed && !cancelled && pos <= end && retries < 40) {
                if (!isProbe && streamGen != a.mainStreamGen.get()) return -1
                retries++
                Thread.sleep(50)
                file.seek(pos)
                got = file.read(b, off, n)
            }
            if (got > 0) pos += got
            return got
        }

        override fun close() {
            cancelled = true
            try { raf?.close() } catch (_: Exception) { }
        }
    }

    private class Server : NanoHTTPD("127.0.0.1", 0) {
        override fun serve(session: IHTTPSession): Response {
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
            val size = a.size
            var start = 0L
            var end = size - 1
            val range = session.headers["range"]
            val ranged = range != null && range.startsWith("bytes=")
            var hasExplicitEnd = false
            if (ranged) {
                val parts = range!!.removePrefix("bytes=").split("-")
                start = parts[0].toLongOrNull() ?: 0L
                val endPart = parts.getOrNull(1)?.trim()
                if (!endPart.isNullOrEmpty()) {
                    hasExplicitEnd = true
                    end = endPart.toLongOrNull()?.coerceAtMost(size - 1) ?: (size - 1)
                }
                if (start >= size) {
                    return newFixedLengthResponse(Response.Status.RANGE_NOT_SATISFIABLE, MIME_PLAINTEXT, "").apply { addHeader("Content-Range", "bytes */$size") }
                }
            }
            val length = end - start + 1
            val isProbe = isMetadataProbeRange(ranged, hasExplicitEnd, start, end, size)
            val stream = if (isProbe) {
                val pLen = a.pieceLength.coerceAtLeast(1).toLong()
                val sp = ((a.offset + start) / pLen).toInt()
                val ep = ((a.offset + end) / pLen).toInt()
                a.boostProbePieces(sp, ep)
                PieceStream(a, start, end, isProbe = true, streamGen = 0L)
            } else {
                a.createMainStream(start, end)
            }
            val response = newFixedLengthResponse(if (ranged) Response.Status.PARTIAL_CONTENT else Response.Status.OK, mime(a.path.name), stream, length)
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
