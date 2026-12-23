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
    private val negativeCache = ConcurrentHashMap<String, Long>()

    fun resolveIpv4OrNull(hostname: String): String? {
        val host = hostname.trim()
        if (host.isEmpty()) return null
        if (IPV4_REGEX.matches(host)) return host
        val now = System.currentTimeMillis()
        negativeCache[host]?.let { exp ->
            if (exp > now) return null else negativeCache.remove(host)
        }
        cache[host]?.takeIf { it.expiresAtMs > now }?.ips
            ?.firstOrNull { it is Inet4Address }?.hostAddress?.let { return it }

        val systemIp = runCatching {
            Dns.SYSTEM.lookup(host).firstOrNull { it is Inet4Address }?.hostAddress
        }.getOrNull()
        if (systemIp != null) return systemIp

        val dohIps = queryDoh(host)
        if (dohIps.isNotEmpty()) {
            cache[host] = CachedEntry(dohIps, now + CACHE_TTL_MS)
            return dohIps.firstOrNull { it is Inet4Address }?.hostAddress
        }
        negativeCache[host] = now + NEGATIVE_CACHE_TTL_MS
        return null
    }

    override fun lookup(hostname: String): List<InetAddress> {
        val host = hostname.trim()
        if (host.isEmpty()) throw UnknownHostException("Empty host")

        val now = System.currentTimeMillis()
        negativeCache[host]?.let { exp ->
            if (exp > now) throw UnknownHostException("DNS & DoH negative cache for $host")
            else negativeCache.remove(host)
        }
        cache[host]?.takeIf { it.expiresAtMs > now && it.ips.isNotEmpty() }?.let {
            return it.ips
        }

        val systemIps = runCatching {
            Dns.SYSTEM.lookup(host).sortedBy { if (it is Inet4Address) 0 else 1 }
        }.getOrNull()?.takeIf { it.isNotEmpty() }
        if (systemIps != null) {
            cache[host] = CachedEntry(systemIps, now + CACHE_TTL_MS)
            return systemIps
        }

        val dohIps = queryDoh(host)
        if (dohIps.isNotEmpty()) {
            cache[host] = CachedEntry(dohIps, now + CACHE_TTL_MS)
            return dohIps
        }

        negativeCache[host] = now + NEGATIVE_CACHE_TTL_MS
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
        val shared: DohOkHttpDns = DohOkHttpDns()
        private const val CACHE_TTL_MS = 10 * 60 * 1_000L
        private const val NEGATIVE_CACHE_TTL_MS = 30_000L
        private val IPV4_REGEX = Regex("""^\d{1,3}(\.\d{1,3}){3}$""")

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
