package com.rx9.proxy.vpn

import android.os.SystemClock
import com.rx9.proxy.data.Countries
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.Socket
import java.net.URL
import java.util.Collections
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/**
 * Collects free public proxies for a country from several open lists,
 * then tests them in parallel and returns the working ones, fastest first.
 */
object ProxyFinder {
    private const val TEST_HOST = "www.google.com"
    private const val MAX_TO_TEST = 150
    private const val BATCH = 30
    private const val ENOUGH = 5

    private fun httpGet(url: String, timeoutMs: Int = 12_000): String? = try {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = timeoutMs
        c.readTimeout = timeoutMs
        c.setRequestProperty("User-Agent", "RX9/1.0 (Android)")
        try {
            if (c.responseCode in 200..299) c.inputStream.bufferedReader().use { it.readText() } else null
        } finally {
            c.disconnect()
        }
    } catch (e: Exception) {
        null
    }

    private fun listUrls(country: String): List<String> {
        if (country == Countries.AUTO) {
            return listOf(
                "https://cdn.jsdelivr.net/gh/proxifly/free-proxy-list@main/proxies/protocols/socks5/data.txt",
                "https://cdn.jsdelivr.net/gh/proxifly/free-proxy-list@main/proxies/protocols/http/data.txt",
                "https://api.proxyscrape.com/v4/free-proxy-list/get?request=display_proxies&protocol=socks5,http&proxy_format=protocolipport&format=text",
            )
        }
        val cc = country.uppercase(Locale.ROOT)
        return listOf(
            "https://cdn.jsdelivr.net/gh/proxifly/free-proxy-list@main/proxies/countries/$cc/data.txt",
            "https://raw.githubusercontent.com/proxifly/free-proxy-list/main/proxies/countries/$cc/data.txt",
            "https://api.proxyscrape.com/v4/free-proxy-list/get?request=display_proxies&country=${cc.lowercase(Locale.ROOT)}&protocol=socks5,http&proxy_format=protocolipport&format=text",
        )
    }

    private fun geonode(country: String): List<ProxyServer> {
        val cc = if (country == Countries.AUTO) "" else "&country=${country.uppercase(Locale.ROOT)}"
        val txt = httpGet(
            "https://proxylist.geonode.com/api/proxy-list?limit=100&page=1&sort_by=lastChecked&sort_type=desc&protocols=socks5%2Chttp$cc"
        ) ?: return emptyList()
        return try {
            val arr = JSONObject(txt).getJSONArray("data")
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.getJSONObject(i)
                val protos = o.optJSONArray("protocols")
                val proto = if (protos != null && (0 until protos.length()).any { protos.optString(it) == "socks5" }) "socks5" else "http"
                ProxyServer.parse("$proto://${o.optString("ip")}:${o.optString("port")}")
            }
        } catch (e: Exception) {
            emptyList()
        }
    }

    suspend fun candidates(country: String): List<ProxyServer> = coroutineScope {
        val lists = listUrls(country).map { url -> async(Dispatchers.IO) { httpGet(url) } }
        val geo = async(Dispatchers.IO) { geonode(country) }
        val parsed = lists.awaitAll().filterNotNull().flatMap { text ->
            text.lineSequence()
                .map { it.trim() }
                .filter { it.startsWith("socks5://") || it.startsWith("http://") || it.startsWith("https://") }
                .mapNotNull { ProxyServer.parse(it) }
                .toList()
        } + geo.await()
        parsed.distinctBy { it.key }
    }

    /** Returns latency in ms if the proxy can open a real, verified TLS connection; -1 otherwise. */
    fun test(p: ProxyServer, timeoutMs: Int = 6_000): Long {
        val t0 = SystemClock.elapsedRealtime()
        var raw: Socket? = null
        return try {
            raw = Upstream.open(p, TEST_HOST, 443, timeoutMs)
            val ssl = (SSLSocketFactory.getDefault() as SSLSocketFactory)
                .createSocket(raw, TEST_HOST, 443, true) as SSLSocket
            ssl.soTimeout = timeoutMs
            ssl.startHandshake()
            // Reject proxies that tamper with HTTPS (man-in-the-middle)
            val ok = HttpsURLConnection.getDefaultHostnameVerifier().verify(TEST_HOST, ssl.session)
            try { ssl.close() } catch (_: Exception) {}
            if (ok) SystemClock.elapsedRealtime() - t0 else -1
        } catch (e: Exception) {
            -1
        } finally {
            try { raw?.close() } catch (_: Exception) {}
        }
    }

    /**
     * @param onProgress (tested, total, working)
     */
    suspend fun findWorking(
        country: String,
        onProgress: (Int, Int, Int) -> Unit = { _, _, _ -> },
    ): List<ProxyServer> = coroutineScope {
        val all = candidates(country)
        // SOCKS5 first (works for everything), then HTTP CONNECT proxies
        val ordered = all.filter { it.type == ProxyType.SOCKS5 }.shuffled() +
            all.filter { it.type == ProxyType.HTTP }.shuffled()
        val pool = ordered.take(MAX_TO_TEST)
        val found = Collections.synchronizedList(mutableListOf<ProxyServer>())
        val tested = AtomicInteger(0)
        onProgress(0, pool.size, 0)

        for (batch in pool.chunked(BATCH)) {
            ensureActive()
            batch.map { p ->
                async(Dispatchers.IO) {
                    val ms = test(p)
                    if (ms > 0) found.add(p.copy(latencyMs = ms))
                    onProgress(tested.incrementAndGet(), pool.size, found.size)
                }
            }.awaitAll()
            if (found.size >= ENOUGH) break
        }
        synchronized(found) { found.sortedBy { it.latencyMs } }
    }
}
