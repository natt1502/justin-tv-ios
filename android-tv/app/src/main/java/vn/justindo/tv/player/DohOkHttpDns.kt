package vn.justindo.tv.player

import okhttp3.Dns
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.InetAddress
import java.net.URL
import java.net.UnknownHostException
import java.util.concurrent.ConcurrentHashMap

/**
 * OkHttp Dns implementation with IPv4-first system lookup and
 * DNS-over-HTTPS (1.1.1.1 / 8.8.8.8) fallback cached for 10 minutes.
 */
class DohOkHttpDns : Dns {

    private data class CachedEntry(val ips: List<InetAddress>, val expiresAtMs: Long)

    private val cache = ConcurrentHashMap<String, CachedEntry>()

    override fun lookup(hostname: String): List<InetAddress> {
        val host = hostname.trim()
        if (host.isEmpty()) throw UnknownHostException("Empty host")

        val systemIps = runCatching {
            Dns.SYSTEM.lookup(host).sortedBy { if (it is Inet4Address) 0 else 1 }
        }.getOrNull()?.takeIf { it.isNotEmpty() }
        if (systemIps != null) return systemIps

        val now = System.currentTimeMillis()
        cache[host]?.takeIf { it.expiresAtMs > now && it.ips.isNotEmpty() }?.let {
            return it.ips
        }

        val dohIps = queryDoh(host)
        if (dohIps.isNotEmpty()) {
            cache[host] = CachedEntry(dohIps, now + CACHE_TTL_MS)
            return dohIps
        }

        throw UnknownHostException("DNS & DoH failed for $host")
    }

    private fun queryDoh(host: String): List<InetAddress> {
        val encoded = java.net.URLEncoder.encode(host, "UTF-8")
        val urls = listOf(
            "https://1.1.1.1/dns-query?name=$encoded&type=A",
            "https://8.8.8.8/resolve?name=$encoded&type=A"
        )
        for (endpoint in urls) {
            val parsed = runCatching {
                val conn = (URL(endpoint).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 2_500
                    readTimeout = 2_500
                    setRequestProperty("Accept", "application/dns-json")
                }
                try {
                    if (conn.responseCode in 200..299) {
                        val body = conn.inputStream.bufferedReader().use { it.readText() }
                        parseDohJsonIps(body)
                    } else {
                        emptyList()
                    }
                } finally {
                    conn.disconnect()
                }
            }.getOrNull().orEmpty()
            if (parsed.isNotEmpty()) return parsed
        }
        return emptyList()
    }

    companion object {
        private const val CACHE_TTL_MS = 10 * 60 * 1_000L

        fun parseDohJsonIps(json: String): List<InetAddress> {
            val root = runCatching { JSONObject(json) }.getOrNull() ?: return emptyList()
            val answers = root.optJSONArray("Answer") ?: return emptyList()
            val result = ArrayList<InetAddress>(answers.length())
            for (i in 0 until answers.length()) {
                val item = answers.optJSONObject(i) ?: continue
                if (item.optInt("type", -1) != 1) continue
                val data = item.optString("data", "").trim()
                if (data.isEmpty()) continue
                runCatching { InetAddress.getByName(data) }.getOrNull()?.let { result.add(it) }
            }
            return result
        }
    }
}
