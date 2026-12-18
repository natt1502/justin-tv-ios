package vn.justindo.tv.player

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.SecureRandom
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID

class EdgeNeuralTts(private val client: OkHttpClient) {
    private val turnMutex = Mutex()
    private val connectMutex = Mutex()
    private val wsLock = Any()
    @Volatile private var activeWs: WebSocket? = null
    @Volatile private var activeTurn: PendingTurn? = null

    private class PendingTurn(
        val requestId: String,
        val audio: ByteArrayOutputStream = ByteArrayOutputStream(),
        val done: CompletableDeferred<ByteArray?> = CompletableDeferred(),
        @Volatile var cancelled: Boolean = false
    )

    suspend fun warmup(timeoutMs: Long = 2200L): Boolean {
        return ensureSocket(timeoutMs) != null
    }

    suspend fun synthesize(
        shortVoiceName: String,
        prosody: ProsodyParams,
        text: String,
        timeoutMs: Long = 3600L,
        allowRetry: Boolean = true
    ): ByteArray? {
        if (text.isBlank()) return null
        return turnMutex.withLock {
            val t0 = System.currentTimeMillis()
            val (first, wasCancelled) = executeTurn(shortVoiceName, prosody, text, timeoutMs)
            if (first != null && first.isNotEmpty()) return@withLock first
            if (wasCancelled) return@withLock null
            val elapsed = System.currentTimeMillis() - t0
            if (!allowRetry && elapsed >= 400L) return@withLock null
            closeSocket()
            executeTurn(shortVoiceName, prosody, text, timeoutMs).first
        }
    }

    fun cancelActiveTurn() {
        val t = activeTurn
        activeTurn = null
        if (t != null) {
            t.cancelled = true
            t.done.complete(null)
        }
    }

    fun close() {
        cancelActiveTurn()
        closeSocket()
    }

    private fun closeSocket() {
        val ws = synchronized(wsLock) {
            val cur = activeWs
            activeWs = null
            cur
        }
        runCatching { ws?.close(1000, "reset") }
    }

    private suspend fun executeTurn(
        shortVoiceName: String,
        prosody: ProsodyParams,
        text: String,
        timeoutMs: Long
    ): Pair<ByteArray?, Boolean> {
        val ws = ensureSocket(timeoutMs) ?: return null to false
        val reqId = UUID.randomUUID().toString().replace("-", "")
        val turn = PendingTurn(reqId)
        activeTurn = turn

        val ssml = buildSsml(shortVoiceName, prosody, text)
        val payload = buildString {
            append("X-RequestId:").append(reqId).append("\r\n")
            append("Content-Type:application/ssml+xml\r\n")
            append("X-Timestamp:").append(edgeTimestamp()).append("Z\r\n")
            append("Path:ssml\r\n\r\n")
            append(ssml)
        }
        if (!ws.send(payload)) {
            if (activeTurn === turn) activeTurn = null
            return null to turn.cancelled
        }

        val result = withTimeoutOrNull(timeoutMs) { turn.done.await() }
        if (activeTurn === turn) activeTurn = null
        return result?.takeIf { it.isNotEmpty() } to turn.cancelled
    }

    private suspend fun ensureSocket(timeoutMs: Long): WebSocket? = connectMutex.withLock {
        synchronized(wsLock) {
            activeWs?.let { return@withLock it }
        }
        val openDeferred = CompletableDeferred<WebSocket?>()
        val connId = UUID.randomUUID().toString().replace("-", "")
        val url = "$WSS_BASE_URL&ConnectionId=$connId&Sec-MS-GEC=${generateSecMsGecV2()}&Sec-MS-GEC-Version=$SEC_MS_GEC_VERSION"
        val req = Request.Builder()
            .url(url)
            .header("Pragma", "no-cache")
            .header("Cache-Control", "no-cache")
            .header("Origin", ORIGIN_HEADER)
            .header("User-Agent", USER_AGENT)
            .header("Accept-Language", "en-US,en;q=0.9")
            .header("Cookie", "muid=${randomMuid()};")
            .build()

        val ws = client.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                val cfg = buildString {
                    append("X-Timestamp:").append(edgeTimestamp()).append("\r\n")
                    append("Content-Type:application/json; charset=utf-8\r\n")
                    append("Path:speech.config\r\n\r\n")
                    append("{\"context\":{\"synthesis\":{\"audio\":{\"metadataoptions\":{")
                    append("\"sentenceBoundaryEnabled\":\"true\",\"wordBoundaryEnabled\":\"false\"")
                    append("},\"outputFormat\":\"audio-24khz-48kbitrate-mono-mp3\"}}}}\r\n")
                }
                webSocket.send(cfg)
                synchronized(wsLock) { activeWs = webSocket }
                openDeferred.complete(webSocket)
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                val turn = activeTurn ?: return
                val arr = bytes.toByteArray()
                if (arr.size <= 2) return
                val hlen = ((arr[0].toInt() and 0xFF) shl 8) or (arr[1].toInt() and 0xFF)
                val audioStart = 2 + hlen
                if (audioStart >= arr.size) return
                if (hlen > 0) {
                    val headerText = String(arr, 2, hlen, Charsets.UTF_8)
                    if (!headerText.contains(turn.requestId)) return
                }
                turn.audio.write(arr, audioStart, arr.size - audioStart)
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                val turn = activeTurn ?: return
                if (text.contains("Path:turn.end") && text.contains(turn.requestId)) {
                    turn.done.complete(turn.audio.toByteArray())
                }
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                synchronized(wsLock) { if (activeWs === webSocket) activeWs = null }
                activeTurn?.done?.complete(null)
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                response?.header("Date")?.let { adjustSkewFromHttpDate(it) }
                synchronized(wsLock) { if (activeWs === webSocket) activeWs = null }
                openDeferred.complete(null)
                activeTurn?.done?.complete(null)
            }
        })

        val opened = withTimeoutOrNull(timeoutMs.coerceAtMost(3500L)) { openDeferred.await() }
        if (opened == null) {
            runCatching { ws.cancel() }
        }
        return@withLock opened
    }

    companion object {
        const val TRUSTED_CLIENT_TOKEN = "6A5AA1D4EAFF4E9FB37E23D68491D6F4"
        const val SEC_MS_GEC_VERSION = "2-143.0.3650.75"
        private const val WSS_BASE_URL =
            "wss://speech.platform.bing.com/consumer/speech/synthesize/readaloud/edge/v1?TrustedClientToken=$TRUSTED_CLIENT_TOKEN"
        private const val ORIGIN_HEADER = "chrome-extension://jdiccldimpdaibmpdkjnbmckianbfold"
        private const val USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/143.0.0.0 Safari/537.36 Edg/143.0.0.0"

        private const val WIN_EPOCH = 11644473600.0
        private const val S_TO_NS_DIV_100 = 10_000_000.0
        private val rng = SecureRandom()

        @Volatile var clockSkewSeconds: Double = 0.0
            private set

        fun toFullVoiceName(shortName: String): String {
            val match = Regex("^([a-z]{2,3}-[A-Z]{2})-(.+)$").matchEntire(shortName.trim())
            return if (match != null) {
                "Microsoft Server Speech Text to Speech Voice (${match.groupValues[1]}, ${match.groupValues[2]})"
            } else {
                shortName
            }
        }

        fun buildSsml(shortVoiceName: String, prosody: ProsodyParams, text: String): String {
            val fullVoice = toFullVoiceName(shortVoiceName)
            val escaped = escapeXml(text)
            return "<speak version='1.0' xmlns='http://www.w3.org/2001/10/synthesis' xml:lang='en-US'>" +
                "<voice name='$fullVoice'>" +
                "<prosody pitch='${prosody.pitch}' rate='${prosody.rate}' volume='${prosody.volume}'>" +
                escaped +
                "</prosody></voice></speak>"
        }

        private fun escapeXml(s: String): String = buildString(s.length + 16) {
            for (ch in s) {
                when (ch) {
                    '&' -> append("&amp;")
                    '<' -> append("&lt;")
                    '>' -> append("&gt;")
                    '\'' -> append("&apos;")
                    '"' -> append("&quot;")
                    else -> append(ch)
                }
            }
        }

        private fun edgeTimestamp(): String {
            val fmt = SimpleDateFormat("EEE MMM dd yyyy HH:mm:ss 'GMT+0000 (Coordinated Universal Time)'", Locale.US)
            fmt.timeZone = TimeZone.getTimeZone("UTC")
            return fmt.format(Date())
        }

        private fun randomMuid(): String {
            val bytes = ByteArray(16)
            rng.nextBytes(bytes)
            return bytes.joinToString("") { "%02X".format(it) }
        }

        private fun adjustSkewFromHttpDate(dateHeader: String) {
            val fmt = SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss zzz", Locale.US).apply {
                timeZone = TimeZone.getTimeZone("GMT")
            }
            val parsed = runCatching { fmt.parse(dateHeader)?.time }.getOrNull() ?: return
            val serverSec = parsed / 1000.0
            val localSec = System.currentTimeMillis() / 1000.0 + clockSkewSeconds
            clockSkewSeconds += (serverSec - localSec)
        }

        // Ported bit-exact from edge_tts/drm.py (generate_sec_ms_gec_v2)
        fun generateSecMsGecV2(unixTimestampSeconds: Double? = null): String {
            var ticks = unixTimestampSeconds ?: (System.currentTimeMillis() / 1000.0 + clockSkewSeconds)
            ticks += WIN_EPOCH
            ticks -= ticks % 300.0
            ticks *= S_TO_NS_DIV_100
            val raw = String.format(Locale.US, "%.0f%s", ticks, TRUSTED_CLIENT_TOKEN).toByteArray(Charsets.US_ASCII)
            val digest = sha256Digest(raw)
            val (c0, c1) = cs64Digest(raw, digest)
            val cs64Bytes = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN)
                .putInt(c0.toInt()).putInt(c1.toInt()).array()
            val cs64Hex = cs64Bytes.joinToString("") { "%02X".format(it) }
            val shaHex = digest.joinToString("") { "%02X".format(it) }
            return "$cs64Hex-$shaHex"
        }

        private val SHA256_INITIAL = uintArrayOf(
            0x6A09E667u, 0xBB67AE85u, 0x3C6EF372u, 0xA54FF53Au,
            0x510E527Fu, 0x9B05688Cu, 0x1F83D9ABu, 0x5BE0CD19u
        )
        private val SHA256_STATE = uintArrayOf(
            0xFD9FBEA2u, 0x91243CE7u, 0xBE499094u, 0xCD2E1E0Au,
            0x6C006F49u, 0x04BD35ABu, 0xFEB0A7E4u, 0x03EFFBD2u
        )
        private val SHA256_SCHEDULE = uintArrayOf(
            0xEB24BF9Eu, 0x1558691Fu, 0xA0C09EE2u, 0x0CFA32BAu,
            0xA622EE8Cu, 0xD1DD9491u, 0xC0DD25A0u, 0xF9E70AB6u,
            0xF0C31573u, 0x7058CE4Eu, 0x7188E606u, 0x00E5AB33u,
            0xD258B060u, 0x72766564u
        )
        private val SHA256_K = uintArrayOf(
            0x428A2F98u, 0x71374491u, 0xB5C0FBCFu, 0xE9B5DBA5u, 0x3956C25Bu, 0x59F111F1u, 0x923F82A4u, 0xAB1C5ED5u,
            0xD807AA98u, 0x12835B01u, 0x243185BEu, 0x550C7DC3u, 0x72BE5D74u, 0x80DEB1FEu, 0x9BDC06A7u, 0xC19BF174u,
            0xE49B69C1u, 0xEFBE4786u, 0x0FC19DC6u, 0x240CA1CCu, 0x2DE92C6Fu, 0x4A7484AAu, 0x5CB0A9DCu, 0x76F988DAu,
            0x983E5152u, 0xA831C66Du, 0xB00327C8u, 0xBF597FC7u, 0xC6E00BF3u, 0xD5A79147u, 0x06CA6351u, 0x14292967u,
            0x27B70A85u, 0x2E1B2138u, 0x4D2C6DFCu, 0x53380D13u, 0x650A7354u, 0x766A0ABBu, 0x81C2C92Eu, 0x92722C85u,
            0xA2BFE8A1u, 0xA81A664Bu, 0xC24B8B70u, 0xC76C51A3u, 0xD192E819u, 0xD6990624u, 0xF40E3585u, 0x106AA070u,
            0x19A4C116u, 0x1E376C08u, 0x2748774Cu, 0x34B0BCB5u, 0x391C0CB3u, 0x4ED8AA4Au, 0x5B9CCA4Fu, 0x682E6FF3u,
            0x748F82EEu, 0x78A5636Fu, 0x84C87814u, 0x8CC70208u, 0x90BEFFFAu, 0xA4506CEBu, 0xBEF9A3F7u, 0xC67178F2u
        )
        private const val SHA256_ADJ = 0xC9DC06A7u
        private const val SHA256_SIGMA0_ADJ = 0x059C0B80u
        private const val SHA256_SIGMA1_ADJ = 0x000B92C0u
        private val CS64_COEFFS = arrayOf(
            0xE82E91B1u to 0xB32700D0u, 0x44DE24C6u to 0x88DFF51Du,
            0x3BEB65BCu to 0x29514038u, 0xC89C5933u to 0xB328CBDFu,
            0x8D1EC211u to 0xD405B4D5u, 0x314EF5D5u to 0x26E55F3Cu,
            0xE92491B1u to 0x607801C6u, 0xF0A5B9D5u to 0x82B2C1FBu,
            0x06064CF3u to 0xFA51A3DAu, 0xDA79FA60u to 0x207CC464u,
            0xBED20560u to 0x3C3C74F3u, 0x89F9C9F8u to 0xD2D14B61u,
            0x35FA38C6u to 0xBB04A2C1u, 0xCB49E3C6u to 0xC5626167u
        )
        private const val CS64_FACTOR = 0x82893933u
        private const val CS64_ADJ0 = 0xF2F90B1Au
        private const val CS64_ADJ1 = 0x0B1A0000u

        private fun rotr(x: UInt, n: Int): UInt = (x shr n) or (x shl (32 - n))
        private fun rol16(x: UInt): UInt = (x shl 16) or (x shr 16)
        private fun sigma0(x: UInt): UInt = rotr(x, 7) xor rotr(x, 18) xor (x shr 3)
        private fun sigma1(x: UInt): UInt = rotr(x, 17) xor rotr(x, 19) xor (x shr 10)

        private fun sha256Rounds(state: UIntArray, w: UIntArray, firstRound: Int): UIntArray {
            var a = state[0]; var b = state[1]; var c = state[2]; var d = state[3]
            var e = state[4]; var f = state[5]; var g = state[6]; var h = state[7]
            for (i in firstRound until 64) {
                val k = if (firstRound == 14 && i == 14) SHA256_ADJ else SHA256_K[i]
                val s1 = rotr(e, 6) xor rotr(e, 11) xor rotr(e, 25)
                val ch = (e and f) xor (e.inv() and g)
                val t1 = h + s1 + ch + k + w[i]
                val s0 = rotr(a, 2) xor rotr(a, 13) xor rotr(a, 22)
                val maj = (a and b) xor (a and c) xor (b and c)
                val t2 = s0 + maj
                h = g; g = f; f = e; e = d + t1; d = c; c = b; b = a; a = t1 + t2
            }
            return uintArrayOf(a, b, c, d, e, f, g, h)
        }

        private fun sha256Init(head7: ByteArray): UIntArray {
            val w = UIntArray(64)
            w[14] = (((head7[0].toInt() and 0xFF) shl 16) or
                ((head7[1].toInt() and 0xFF) shl 8) or
                (head7[2].toInt() and 0xFF)).toUInt()
            w[15] = (((head7[3].toInt() and 0xFF) shl 24) or
                ((head7[4].toInt() and 0xFF) shl 16) or
                ((head7[5].toInt() and 0xFF) shl 8) or
                (head7[6].toInt() and 0xFF)).toUInt()
            for (i in 16 until 30) {
                var v = SHA256_SCHEDULE[i - 16]
                if (i - 2 >= 14) v += if (i == 16) (sigma1(w[i - 2]) xor SHA256_SIGMA1_ADJ) else sigma1(w[i - 2])
                if (i - 7 >= 14) v += w[i - 7]
                if (i - 15 >= 14) v += if (i == 29) (sigma0(w[i - 15]) xor SHA256_SIGMA0_ADJ) else sigma0(w[i - 15])
                w[i] = v
            }
            w[30] = sigma1(w[28]) + w[23] + sigma0(w[15]) + w[14] + SHA256_ADJ - SHA256_K[14]
            for (i in 31 until 64) w[i] = sigma1(w[i - 2]) + w[i - 7] + sigma0(w[i - 15]) + w[i - 16]
            val working = sha256Rounds(SHA256_STATE, w, 14)
            return UIntArray(8) { idx -> SHA256_INITIAL[idx] + working[idx] }
        }

        private fun sha256Digest(data: ByteArray): ByteArray {
            require(data.size >= 7)
            val length = 57 + data.size
            val padZeros = ((55 - length) % 64 + 64) % 64
            val tailLen = (data.size - 7) + 1 + padZeros + 8
            val padded = ByteArray(tailLen)
            System.arraycopy(data, 7, padded, 0, data.size - 7)
            padded[data.size - 7] = 0x80.toByte()
            val bitLen = length.toLong() * 8L
            ByteBuffer.wrap(padded, tailLen - 8, 8).order(ByteOrder.BIG_ENDIAN).putLong(bitLen)

            val state = sha256Init(data)
            val w = UIntArray(64)
            var off = 0
            while (off < padded.size) {
                val bb = ByteBuffer.wrap(padded, off, 64).order(ByteOrder.BIG_ENDIAN)
                for (i in 0 until 16) w[i] = bb.int.toUInt()
                for (i in 16 until 64) w[i] = sigma1(w[i - 2]) + w[i - 7] + sigma0(w[i - 15]) + w[i - 16]
                val working = sha256Rounds(state, w, 0)
                for (i in 0 until 8) state[i] += working[i]
                off += 64
            }
            val out = ByteBuffer.allocate(32).order(ByteOrder.BIG_ENDIAN)
            for (i in 0 until 8) out.putInt(state[i].toInt())
            return out.array()
        }

        private fun cs64Digest(data: ByteArray, digest: ByteArray): Pair<UInt, UInt> {
            val bb = ByteBuffer.wrap(digest).order(ByteOrder.LITTLE_ENDIAN)
            val keyA = bb.int.toUInt() or 1u
            val keyB = bb.int.toUInt() or 1u
            val factorA = keyA * CS64_FACTOR
            val factorB = keyB * CS64_FACTOR

            val terms = ArrayList<UInt>(CS64_COEFFS.size + (data.size + 8) / 4)
            val offsets = ArrayList<UInt>(CS64_COEFFS.size + (data.size + 8) / 4)
            for ((idx, pair) in CS64_COEFFS.withIndex()) {
                terms.add(pair.first * if (idx % 2 == 0) factorA else factorB)
                offsets.add(pair.second)
            }

            val prefixed = ByteArray(1 + data.size)
            System.arraycopy(data, 0, prefixed, 1, data.size)
            val rem = (-prefixed.size % 4 + 4) % 4
            val padded = if (rem == 0) prefixed else prefixed + ByteArray(rem)
            var wordCount = padded.size / 4
            val wbb = ByteBuffer.wrap(padded).order(ByteOrder.LITTLE_ENDIAN)
            val words = ArrayList<UInt>(wordCount + 1)
            for (i in 0 until wordCount) words.add(wbb.int.toUInt())
            if (words.size % 2 != 0) words.add(0u)

            for ((idx, word) in words.withIndex()) {
                var term = word * if (idx % 2 == 0) keyA else keyB
                var offset = rol16(word) * if (idx % 2 == 0) 0xEF0569FBu else 0xC31713DBu
                if (idx == 0) {
                    term += CS64_ADJ0 * factorA
                    offset += CS64_ADJ1
                }
                terms.add(term)
                offsets.add(offset)
            }

            var swapAcc = 0u; var swapLast = 0u; var state = 0u; var acc = 0u
            var i = 0
            while (i < terms.size) {
                val x = terms[i]; val y = terms[i + 1]
                var t = rol16(offsets[i] + x)
                var q = t * 0x76F50F34u
                swapAcc += rol16(q) * 0xC3EFEA97u + q
                t = rol16(offsets[i + 1] + y)
                q = t * 0x1881CE3Cu
                swapLast = rol16(q) * 0x35BD1EC9u + q
                swapAcc += swapLast

                state = state * keyA + x
                state = rol16(state) * 0xCF98B111u
                state = rol16(state) * 0x87085B9Fu
                state = rol16(state) * 0x12CEB96Du
                state = rol16(state) * 0x257E1D83u
                acc += state
                t = state * keyB + y
                t = rol16(t) * 0xA27416F5u
                t = rol16(t) * 0xD38396FFu
                state = rol16(rol16(t) * 0x7C932B89u) * 0xBFA49F69u
                acc += state
                i += 2
            }
            return (swapLast xor state) to (swapAcc xor acc)
        }
    }
}
