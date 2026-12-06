package com.lynx.proxyvpn.network

import com.lynx.proxyvpn.model.ProxyServer
import com.lynx.proxyvpn.model.ProxyType
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket
import java.net.URL
import java.util.concurrent.ConcurrentHashMap

object ProxyFetcher {

    private val plainSources = listOf(
        "https://api.proxyscrape.com/v2/?request=displayproxies&protocol=socks5&timeout=4000&country=all" to ProxyType.SOCKS5,
        "https://api.proxyscrape.com/v2/?request=displayproxies&protocol=socks4&timeout=4000&country=all" to ProxyType.SOCKS4,
        "https://api.proxyscrape.com/v2/?request=displayproxies&protocol=http&timeout=4000&country=all" to ProxyType.HTTP,
        "https://raw.githubusercontent.com/TheSpeedX/PROXY-List/master/socks5.txt" to ProxyType.SOCKS5,
        "https://raw.githubusercontent.com/TheSpeedX/PROXY-List/master/socks4.txt" to ProxyType.SOCKS4,
        "https://raw.githubusercontent.com/TheSpeedX/PROXY-List/master/http.txt" to ProxyType.HTTP,
        "https://raw.githubusercontent.com/monosans/proxy-list/main/proxies/socks5.txt" to ProxyType.SOCKS5,
        "https://raw.githubusercontent.com/monosans/proxy-list/main/proxies/socks4.txt" to ProxyType.SOCKS4,
        "https://raw.githubusercontent.com/monosans/proxy-list/main/proxies/http.txt" to ProxyType.HTTP,
        "https://raw.githubusercontent.com/hookzof/socks5_list/master/proxy.txt" to ProxyType.SOCKS5,
        "https://raw.githubusercontent.com/Zaeem20/FREE_PROXIES_LIST/master/https.txt" to ProxyType.HTTPS,
        "https://raw.githubusercontent.com/ercindedeoglu/proxies/main/proxies/https.txt" to ProxyType.HTTPS
    )

    private const val GEONODE_URL =
        "https://proxylist.geonode.com/api/proxy-list?limit=100&page=1&sort_by=lastChecked&sort_type=desc"

    suspend fun fetchAndTestLiveProxies(maxCandidates: Int = 150): List<ProxyServer> =
        withContext(Dispatchers.IO) {
            val candidates = ConcurrentHashMap<String, ProxyServer>()

            coroutineScope {
                val plainJobs = plainSources.map { (urlStr, type) ->
                    async { fetchPlainList(urlStr, type, candidates, maxCandidates) }
                }
                val geonodeJob = async { fetchGeonode(candidates, maxCandidates) }
                plainJobs.awaitAll()
                geonodeJob.await()
            }

            val pool = candidates.values.take(maxCandidates)
            val semaphore = Semaphore(30)
            val tested = coroutineScope {
                pool.map { proxy ->
                    async { semaphore.withPermit { testProxy(proxy) } }
                }.awaitAll()
            }

            val alive = tested.filterNotNull().sortedBy { it.latencyMs }
            enrichCountries(alive)
        }

    suspend fun fetchFromCustomUrl(urlStr: String, defaultType: ProxyType): List<ProxyServer> =
        withContext(Dispatchers.IO) {
            val candidates = ConcurrentHashMap<String, ProxyServer>()
            fetchPlainList(urlStr, defaultType, candidates, 100)
            val semaphore = Semaphore(25)
            coroutineScope {
                candidates.values.map { proxy ->
                    async { semaphore.withPermit { testProxy(proxy) } }
                }.awaitAll()
            }.filterNotNull().sortedBy { it.latencyMs }
        }

    private fun fetchPlainList(
        urlStr: String,
        type: ProxyType,
        out: ConcurrentHashMap<String, ProxyServer>,
        limit: Int
    ) {
        try {
            val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                connectTimeout = 4500
                readTimeout = 4500
                requestMethod = "GET"
            }
            if (conn.responseCode == 200) {
                BufferedReader(InputStreamReader(conn.inputStream)).use { reader ->
                    var line: String?
                    var perSource = 0
                    while (reader.readLine().also { line = it } != null) {
                        val trimmed = line?.trim() ?: continue
                        val parts = trimmed.split(":")
                        if (parts.size == 2) {
                            val host = parts[0].trim()
                            val port = parts[1].trim().toIntOrNull()
                            if (host.isNotEmpty() && port != null && port in 1..65535) {
                                val p = ProxyServer(host, port, type)
                                out.putIfAbsent(p.uniqueKey, p)
                                perSource++
                            }
                        }
                        if (perSource >= 20 || out.size >= limit * 2) break
                    }
                }
            }
            conn.disconnect()
        } catch (_: Exception) {
        }
    }

    private fun fetchGeonode(out: ConcurrentHashMap<String, ProxyServer>, limit: Int) {
        try {
            val conn = (URL(GEONODE_URL).openConnection() as HttpURLConnection).apply {
                connectTimeout = 5000
                readTimeout = 5000
                requestMethod = "GET"
            }
            if (conn.responseCode == 200) {
                val body = conn.inputStream.bufferedReader().readText()
                val arr = JSONObject(body).optJSONArray("data") ?: return
                for (i in 0 until arr.length()) {
                    val obj = arr.getJSONObject(i)
                    val ip = obj.optString("ip")
                    val port = obj.optString("port").toIntOrNull() ?: continue
                    val country = obj.optString("country", "GL")
                    val anon = obj.optString("anonymityLevel", "elite").replaceFirstChar { it.uppercase() }
                    val protos = obj.optJSONArray("protocols")
                    val pStr = protos?.optString(0)?.uppercase() ?: "HTTP"
                    val type = when (pStr) {
                        "SOCKS5" -> ProxyType.SOCKS5
                        "SOCKS4" -> ProxyType.SOCKS4
                        "HTTPS" -> ProxyType.HTTPS
                        else -> ProxyType.HTTP
                    }
                    if (ip.isNotEmpty() && port in 1..65535) {
                        val p = ProxyServer(ip, port, type, country = country, anonymity = anon)
                        out.putIfAbsent(p.uniqueKey, p)
                    }
                    if (out.size >= limit * 2) break
                }
            }
            conn.disconnect()
        } catch (_: Exception) {
        }
    }

    private fun enrichCountries(proxies: List<ProxyServer>): List<ProxyServer> {
        val needLookup = proxies.filter { it.country == "GL" }.map { it.host }.distinct().take(100)
        if (needLookup.isEmpty()) return proxies
        val map = HashMap<String, String>()
        try {
            val conn = (URL("http://ip-api.com/batch?fields=query,countryCode").openConnection() as HttpURLConnection).apply {
                connectTimeout = 4000
                readTimeout = 4000
                requestMethod = "POST"
                doOutput = true
                setRequestProperty("Content-Type", "application/json")
            }
            val payload = JSONArray(needLookup).toString()
            conn.outputStream.use { it.write(payload.toByteArray(Charsets.UTF_8)) }
            if (conn.responseCode == 200) {
                val arr = JSONArray(conn.inputStream.bufferedReader().readText())
                for (i in 0 until arr.length()) {
                    val obj = arr.getJSONObject(i)
                    val q = obj.optString("query")
                    val cc = obj.optString("countryCode")
                    if (q.isNotEmpty() && cc.length == 2) {
                        map[q] = cc
                    }
                }
            }
            conn.disconnect()
        } catch (_: Exception) {
        }
        return proxies.map { p ->
            val cc = map[p.host]
            if (cc != null) p.copy(country = cc) else p
        }
    }

    fun testProxy(proxy: ProxyServer): ProxyServer? {
        val start = System.currentTimeMillis()
        return try {
            Socket().use { socket ->
                socket.connect(InetSocketAddress(proxy.host, proxy.port), 2500)
                socket.soTimeout = 2500
                val out = socket.getOutputStream()
                val inp = socket.getInputStream()

                val verified = when (proxy.type) {
                    ProxyType.SOCKS5 -> {
                        out.write(byteArrayOf(0x05, 0x01, 0x00))
                        out.flush()
                        val greet = ByteArray(2)
                        if (inp.read(greet) != 2 || greet[0].toInt() != 0x05) false
                        else {
                            out.write(byteArrayOf(0x05, 0x01, 0x00, 0x01, 1, 1, 1, 1, 0x01, 0xBB.toByte()))
                            out.flush()
                            val resp = ByteArray(10)
                            val r = inp.read(resp)
                            r >= 2 && resp[1].toInt() == 0x00
                        }
                    }
                    ProxyType.SOCKS4, ProxyType.SOCKS4A -> {
                        out.write(byteArrayOf(0x04, 0x01, 0x01, 0xBB.toByte(), 1, 1, 1, 1, 0x00))
                        out.flush()
                        val resp = ByteArray(8)
                        val r = inp.read(resp)
                        r >= 2 && resp[1].toInt() == 0x5A
                    }
                    ProxyType.SSL_TUNNEL -> {
                        val sslSock = (javax.net.ssl.SSLSocketFactory.getDefault() as javax.net.ssl.SSLSocketFactory)
                            .createSocket(socket, proxy.host, proxy.port, true) as javax.net.ssl.SSLSocket
                        sslSock.startHandshake()
                        val sOut = sslSock.getOutputStream()
                        val sIn = sslSock.getInputStream()
                        val req = "CONNECT 1.1.1.1:443 HTTP/1.1\r\nHost: 1.1.1.1:443\r\n\r\n"
                        sOut.write(req.toByteArray(Charsets.US_ASCII))
                        sOut.flush()
                        val buf = ByteArray(512)
                        val r = sIn.read(buf)
                        r > 0 && String(buf, 0, r, Charsets.US_ASCII).contains("200")
                    }
                    ProxyType.HTTP, ProxyType.HTTPS -> {
                        val req = "CONNECT 1.1.1.1:443 HTTP/1.1\r\nHost: 1.1.1.1:443\r\n\r\n"
                        out.write(req.toByteArray(Charsets.US_ASCII))
                        out.flush()
                        val buf = ByteArray(512)
                        val r = inp.read(buf)
                        r > 0 && String(buf, 0, r, Charsets.US_ASCII).contains("200")
                    }
                }
                if (!verified) return null
                val latency = (System.currentTimeMillis() - start).coerceAtLeast(1L)
                proxy.copy(latencyMs = latency)
            }
        } catch (_: Exception) {
            null
        }
    }

    suspend fun runSpeedTest(activeProxy: ProxyServer?): String = withContext(Dispatchers.IO) {
        val start = System.currentTimeMillis()
        try {
            val url = URL("https://speed.cloudflare.com/__down?bytes=200000")
            val conn = if (activeProxy != null && (activeProxy.type == ProxyType.HTTP || activeProxy.type == ProxyType.HTTPS)) {
                url.openConnection(Proxy(Proxy.Type.HTTP, InetSocketAddress(activeProxy.host, activeProxy.port))) as HttpURLConnection
            } else if (activeProxy != null && activeProxy.type == ProxyType.SOCKS5) {
                url.openConnection(Proxy(Proxy.Type.SOCKS, InetSocketAddress(activeProxy.host, activeProxy.port))) as HttpURLConnection
            } else {
                url.openConnection() as HttpURLConnection
            }
            conn.connectTimeout = 6000
            conn.readTimeout = 8000
            val bytes = conn.inputStream.readBytes().size
            conn.disconnect()
            val elapsedSec = ((System.currentTimeMillis() - start).coerceAtLeast(1L)) / 1000.0
            val kbps = (bytes / 1024.0) / elapsedSec
            String.format("سرعة التحميل الفعلية: %.1f KB/s (%.2f Mbps)", kbps, (kbps * 8.0) / 1024.0)
        } catch (e: Exception) {
            "فشل اختبار السرعة: ${e.message ?: "انتهت المهلة"}"
        }
    }

    suspend fun checkPublicIp(activeProxy: ProxyServer?): String = withContext(Dispatchers.IO) {
        try {
            val url = URL("http://ip-api.com/json/?fields=status,country,isp,query")
            val conn = if (activeProxy != null && (activeProxy.type == ProxyType.HTTP || activeProxy.type == ProxyType.HTTPS)) {
                val p = Proxy(Proxy.Type.HTTP, InetSocketAddress(activeProxy.host, activeProxy.port))
                url.openConnection(p) as HttpURLConnection
            } else if (activeProxy != null && activeProxy.type == ProxyType.SOCKS5) {
                val p = Proxy(Proxy.Type.SOCKS, InetSocketAddress(activeProxy.host, activeProxy.port))
                url.openConnection(p) as HttpURLConnection
            } else {
                url.openConnection() as HttpURLConnection
            }
            conn.connectTimeout = 5000
            conn.readTimeout = 5000
            val text = conn.inputStream.bufferedReader().readText()
            conn.disconnect()
            val json = JSONObject(text)
            val ip = json.optString("query", "غير معروف")
            val country = json.optString("country", "-")
            val isp = json.optString("isp", "-")
            "IP: $ip | الدولة: $country | المزود: $isp"
        } catch (e: Exception) {
            "تعذر فحص الـ IP: ${e.message ?: "تحقق من الاتصال"}"
        }
    }
}
