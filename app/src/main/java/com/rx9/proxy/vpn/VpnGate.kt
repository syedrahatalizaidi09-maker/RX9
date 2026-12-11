package com.rx9.proxy.vpn

import com.rx9.proxy.data.Countries
import com.rx9.proxy.vpn.sstp.SstpClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.Base64
import java.util.concurrent.atomic.AtomicInteger

/** One VPN Gate volunteer server (University of Tsukuba, Japan – www.vpngate.net). */
data class VgServer(
    val ip: String,
    val host: String,
    val cc: String,
    val country: String,
    val score: Long,
    val ping: Int,
    val speed: Long,
    val sessions: Int,
    val tcpPort: Int?,          // OpenVPN TCP port, if the server uses TCP
)

/** A server that answered our SSTP probe. */
data class VgCandidate(val server: VgServer, val port: Int, val latencyMs: Long)

data class VgCountry(val code: String, val name: String, val count: Int)

object VpnGate {
    private val SOURCES = listOf(
        "https://www.vpngate.net/api/iphone/",
        "http://www.vpngate.net/api/iphone/",
    )
    private const val CACHE_FILE = "vpngate.csv"
    private const val MAX_AGE_MS = 30 * 60 * 1000L

    @Volatile private var cache: List<VgServer> = emptyList()
    @Volatile private var cacheTime = 0L

    private fun httpGet(url: String): String? = try {
        @Suppress("DEPRECATION")
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 12_000
        c.readTimeout = 30_000
        c.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android) RX9/1.1")
        try {
            if (c.responseCode in 200..299) c.inputStream.bufferedReader().use { it.readText() } else null
        } finally {
            c.disconnect()
        }
    } catch (e: Exception) {
        null
    }

    /** Parses the official VPN Gate CSV (columns located by header name). */
    fun parse(text: String): List<VgServer> {
        val lines = text.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
        val header = lines.firstOrNull { it.startsWith("#HostName", ignoreCase = true) }
            ?.removePrefix("#")?.split(",")?.map { it.trim().lowercase() }
            ?: listOf("hostname", "ip", "score", "ping", "speed", "countrylong", "countryshort",
                "numvpnsessions", "uptime", "totalusers", "totaltraffic", "logtype", "operator",
                "message", "openvpn_configdata_base64")
        fun idx(name: String) = header.indexOf(name)
        val iHost = idx("hostname"); val iIp = idx("ip"); val iScore = idx("score")
        val iPing = idx("ping"); val iSpeed = idx("speed"); val iLong = idx("countrylong")
        val iShort = idx("countryshort"); val iSess = idx("numvpnsessions")

        return lines.asSequence()
            .filter { !it.startsWith("*") && !it.startsWith("#") }
            .mapNotNull { line ->
                val f = line.split(",")
                if (f.size < 8) return@mapNotNull null
                val ip = f.getOrNull(iIp)?.trim().orEmpty()
                if (!Regex("""^\d{1,3}(\.\d{1,3}){3}$""").matches(ip)) return@mapNotNull null
                var tcpPort: Int? = null
                try {
                    val cfg = String(Base64.getMimeDecoder().decode(f.last()))
                    val proto = Regex("""(?m)^proto\s+(\w+)""").find(cfg)?.groupValues?.get(1)
                    val port = Regex("""(?m)^remote\s+\S+\s+(\d+)""").find(cfg)?.groupValues?.get(1)?.toIntOrNull()
                    if (proto == "tcp") tcpPort = port
                } catch (_: Exception) {
                }
                VgServer(
                    ip = ip,
                    host = f.getOrNull(iHost).orEmpty(),
                    cc = f.getOrNull(iShort).orEmpty().uppercase(),
                    country = f.getOrNull(iLong).orEmpty(),
                    score = f.getOrNull(iScore)?.toLongOrNull() ?: 0,
                    ping = f.getOrNull(iPing)?.toIntOrNull() ?: 9999,
                    speed = f.getOrNull(iSpeed)?.toLongOrNull() ?: 0,
                    sessions = f.getOrNull(iSess)?.toIntOrNull() ?: 0,
                    tcpPort = tcpPort,
                )
            }
            .filter { it.cc.length == 2 }
            .toList()
    }

    /** Server list: memory cache -> fresh download -> file cache. */
    suspend fun load(cacheDir: File, force: Boolean = false): List<VgServer> = coroutineScope {
        val now = System.currentTimeMillis()
        if (!force && cache.isNotEmpty() && now - cacheTime < MAX_AGE_MS) return@coroutineScope cache

        val texts = SOURCES.map { url -> async(Dispatchers.IO) { httpGet(url) } }.awaitAll()
        val fresh = texts.filterNotNull().map { parse(it) }.maxByOrNull { it.size }.orEmpty()
        val file = File(cacheDir, CACHE_FILE)
        if (fresh.isNotEmpty()) {
            cache = fresh
            cacheTime = now
            try { file.writeText(texts.filterNotNull().maxByOrNull { it.length }.orEmpty()) } catch (_: Exception) {}
            return@coroutineScope fresh
        }
        if (cache.isNotEmpty()) return@coroutineScope cache
        // offline fallback: last saved list
        val old = try { if (file.exists()) parse(file.readText()) else emptyList() } catch (_: Exception) { emptyList() }
        if (old.isNotEmpty()) { cache = old; cacheTime = now - MAX_AGE_MS + 60_000 }
        old
    }

    fun countries(list: List<VgServer>): List<VgCountry> =
        list.groupBy { it.cc }
            .map { (cc, s) -> VgCountry(cc, Countries.nameOf(cc).ifBlank { s.first().country }, s.size) }
            .sortedByDescending { it.count }

    /**
     * Probes the best servers of a country (TLS + SSTP) in parallel and returns the
     * reachable ones, fastest first.
     * @param onProgress (tested, total, ok)
     */
    suspend fun findWorking(
        cc: String,
        cacheDir: File,
        onProgress: (Int, Int, Int) -> Unit = { _, _, _ -> },
    ): List<VgCandidate> = coroutineScope {
        val all = load(cacheDir)
        val pool = (if (cc == Countries.AUTO) all else all.filter { it.cc == cc })
            .sortedByDescending { it.score }
            .take(16)
        val tasks = pool.flatMap { s ->
            val ports = listOfNotNull(s.tcpPort, 443, 992, 1194, 5555).distinct().take(3)
            ports.map { p -> s to p }
        }
        val done = AtomicInteger(0)
        val okCount = AtomicInteger(0)
        onProgress(0, tasks.size, 0)
        val results = tasks.map { (s, p) ->
            async(Dispatchers.IO) {
                val ms = SstpClient.probe(s.ip, p, 6_000)
                if (ms > 0) okCount.incrementAndGet()
                onProgress(done.incrementAndGet(), tasks.size, okCount.get())
                if (ms > 0) VgCandidate(s, p, ms) else null
            }
        }.awaitAll().filterNotNull()
        // one entry per server (its fastest port), fastest first
        results.groupBy { it.server.ip }
            .map { (_, v) -> v.minBy { it.latencyMs } }
            .sortedBy { it.latencyMs }
    }
}
