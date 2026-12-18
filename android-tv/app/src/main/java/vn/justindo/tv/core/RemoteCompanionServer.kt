package vn.justindo.tv.core

import android.content.Context
import android.content.Intent
import android.net.Uri
import org.json.JSONObject
import vn.justindo.tv.ui.MainActivity
import java.io.BufferedInputStream
import java.io.OutputStream
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

object RemoteCompanionServer {
    private val running = AtomicBoolean(false)
    @Volatile private var serverSocket: ServerSocket? = null
    @Volatile private var executor: ExecutorService? = null
    @Volatile private var appContext: Context? = null

    fun isPrivateLanAddress(addr: InetAddress?): Boolean {
        if (addr == null) return false
        if (addr.isLoopbackAddress || addr.isLinkLocalAddress || addr.isSiteLocalAddress) {
            return true
        }
        return when (addr) {
            is Inet4Address -> {
                val b = addr.address
                val b0 = b[0].toInt() and 0xFF
                val b1 = b[1].toInt() and 0xFF
                b0 == 10 || b0 == 127 || (b0 == 172 && b1 in 16..31) || (b0 == 192 && b1 == 168)
            }
            is Inet6Address -> {
                val b = addr.address
                val first = ((b[0].toInt() and 0xFF) shl 8) or (b[1].toInt() and 0xFF)
                (first and 0xfe00) == 0xfc00 || (first and 0xffc0) == 0xfe80
            }
            else -> false
        }
    }

    fun start(context: Context?, port: Int = 8788): Int {
        appContext = context?.applicationContext
        if (running.get()) return serverSocket?.localPort ?: port
        return synchronized(this) {
            if (running.get()) return@synchronized serverSocket?.localPort ?: port
            val ss = ServerSocket()
            ss.reuseAddress = true
            ss.bind(InetSocketAddress("0.0.0.0", port))
            serverSocket = ss
            val pool = Executors.newFixedThreadPool(4)
            executor = pool
            running.set(true)
            Thread({
                while (running.get()) {
                    val client = runCatching { ss.accept() }.getOrNull() ?: break
                    pool.execute { handleClient(client) }
                }
            }, "JustinCompanion").apply { isDaemon = true }.start()
            ss.localPort
        }
    }

    fun stop() {
        running.set(false)
        runCatching { serverSocket?.close() }
        serverSocket = null
        executor?.shutdownNow()
        executor = null
    }

    private fun handleClient(socket: Socket) {
        socket.use { s ->
            runCatching {
                s.soTimeout = 1500
                if (!isPrivateLanAddress(s.inetAddress)) {
                    writeResponse(s.getOutputStream(), 403, """{"error":"LAN only"}""")
                    return
                }
                val input = BufferedInputStream(s.getInputStream())
                val req = readHttpRequest(input) ?: return
                when {
                    req.method == "GET" && req.path == "/status" -> {
                        val st = RemoteCompanionBridge.getStatus()
                        writeResponse(s.getOutputStream(), 200, st.toString())
                    }
                    req.method == "POST" && req.path == "/cmd" -> {
                        val obj = runCatching { JSONObject(req.body) }.getOrNull()
                        if (obj == null) {
                            writeResponse(s.getOutputStream(), 400, """{"error":"Invalid JSON"}""")
                            return
                        }
                        val ok = routeCommand(obj)
                        val status = if (ok) 200 else 409
                        writeResponse(s.getOutputStream(), status, JSONObject().put("ok", ok).toString())
                    }
                    else -> writeResponse(s.getOutputStream(), 404, """{"error":"Not found"}""")
                }
            }
        }
    }

    private fun routeCommand(obj: JSONObject): Boolean {
        val action = obj.optString("action", "")
        if (action == "search") {
            val q = obj.optString("query", "").trim()
            if (q.isEmpty()) return false
            if (RemoteCompanionBridge.dispatchSearch(q)) return true
            val ctx = appContext ?: return false
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse("justintv://search?q=${Uri.encode(q)}")).apply {
                setClass(ctx, MainActivity::class.java)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            }
            ctx.startActivity(intent)
            return true
        }
        val delta = obj.optLong("deltaMs", 0L)
        val voice = obj.optString("voice", "")
        val deltaPct = obj.optInt("deltaPct", 0)
        return RemoteCompanionBridge.dispatchPlayer(action, delta, voice, deltaPct)
    }

    private data class HttpReq(val method: String, val path: String, val body: String)

    private fun readHttpRequest(input: BufferedInputStream): HttpReq? {
        val headerBuf = StringBuilder()
        var prev4 = 0
        while (headerBuf.length < 8192) {
            val b = input.read()
            if (b < 0) break
            headerBuf.append(b.toChar())
            prev4 = (prev4 shl 8) or (b and 0xFF)
            if (prev4 == 0x0D0A0D0A) break
        }
        val lines = headerBuf.toString().split("\r\n")
        val reqLine = lines.firstOrNull()?.split(" ") ?: return null
        if (reqLine.size < 2) return null
        val method = reqLine[0].uppercase()
        val path = reqLine[1].substringBefore('?')
        var contentLen = 0
        for (line in lines.drop(1)) {
            if (line.startsWith("Content-Length:", ignoreCase = true)) {
                contentLen = line.substringAfter(':').trim().toIntOrNull()?.coerceIn(0, 65536) ?: 0
            }
        }
        val bodyBytes = ByteArray(contentLen)
        var read = 0
        while (read < contentLen) {
            val n = input.read(bodyBytes, read, contentLen - read)
            if (n <= 0) break
            read += n
        }
        return HttpReq(method, path, String(bodyBytes, 0, read, StandardCharsets.UTF_8))
    }

    private fun writeResponse(out: OutputStream, code: Int, jsonBody: String) {
        val bytes = jsonBody.toByteArray(StandardCharsets.UTF_8)
        val reason = when (code) {
            200 -> "OK"
            400 -> "Bad Request"
            403 -> "Forbidden"
            404 -> "Not Found"
            else -> "Conflict"
        }
        val hdr = "HTTP/1.1 $code $reason\r\nContent-Type: application/json; charset=utf-8\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n"
        out.write(hdr.toByteArray(StandardCharsets.US_ASCII))
        out.write(bytes)
        out.flush()
    }
}
