package com.aiotv.fnnas

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
import java.net.URL

data class DiscoveredFnDevice(
    val ip: String,
    val port: Int,
    val scheme: String,
    val name: String,
    val hasMedia: Boolean,
    val hasWebDav: Boolean,
    val webDavPort: Int,
    val latencyMs: Long,
) {
    val baseUrl: String get() = "$scheme://$ip:$port"
}

/**
 * 局域网飞牛 fnOS 设备高并发自动扫描器。
 * 并发探测局域网内 5666(fnOS HTTP) / 5667(HTTPS) / 8005(飞牛影视) / 5005(WebDAV) 端口并校验飞牛指纹。
 */
object FnLanScanner {

    fun getLocalIpv4(): String {
        val list = mutableListOf<String>()
        runCatching {
            val ifaces = NetworkInterface.getNetworkInterfaces() ?: return@runCatching
            while (ifaces.hasMoreElements()) {
                val nif = ifaces.nextElement()
                if (!nif.isUp || nif.isLoopback) continue
                val addrs = nif.inetAddresses
                while (addrs.hasMoreElements()) {
                    val a = addrs.nextElement()
                    if (a is Inet4Address && !a.isLoopbackAddress) {
                        val ip = a.hostAddress ?: continue
                        if (ip.startsWith("192.168.") || ip.startsWith("10.") || ip.startsWith("172.")) {
                            list.add(0, ip)
                        } else {
                            list.add(ip)
                        }
                    }
                }
            }
        }
        return list.firstOrNull() ?: "127.0.0.1"
    }

    suspend fun scanLan(onProgress: ((Int, Int) -> Unit)? = null): List<DiscoveredFnDevice> =
        withContext(Dispatchers.IO) {
            val localIp = getLocalIpv4()
            val parts = localIp.split('.')
            if (parts.size != 4 || localIp.startsWith("127.")) return@withContext emptyList()
            val prefix = "${parts[0]}.${parts[1]}.${parts[2]}"
            val sem = Semaphore(64)
            var done = 0
            val found = coroutineScope {
                (1..254).map { host ->
                    async {
                        sem.withPermit {
                            val ip = "$prefix.$host"
                            val res = probeHost(ip)
                            done++
                            if (done % 16 == 0 || done == 254) onProgress?.invoke(done, 254)
                            res
                        }
                    }
                }.awaitAll().filterNotNull()
            }
            found.sortedBy { it.latencyMs }
        }

    private fun isPortOpen(ip: String, port: Int, timeoutMs: Int = 260): Long? {
        val start = System.currentTimeMillis()
        return runCatching {
            Socket().use { s ->
                s.connect(InetSocketAddress(ip, port), timeoutMs)
            }
            (System.currentTimeMillis() - start).coerceAtLeast(1L)
        }.getOrNull()
    }

    private fun probeHost(ip: String): DiscoveredFnDevice? {
        val t5666 = isPortOpen(ip, 5666)
        val t8005 = if (t5666 == null) isPortOpen(ip, 8005) else null
        val t5667 = if (t5666 == null && t8005 == null) isPortOpen(ip, 5667) else null

        val port: Int
        val scheme: String
        val latency: Long
        when {
            t5666 != null -> { port = 5666; scheme = "http"; latency = t5666 }
            t8005 != null -> { port = 8005; scheme = "http"; latency = t8005 }
            t5667 != null -> { port = 5667; scheme = "https"; latency = t5667 }
            else -> return null
        }

        val dav5005 = isPortOpen(ip, 5005, 220) != null
        val dav5006 = !dav5005 && isPortOpen(ip, 5006, 220) != null
        val webDavPort = when {
            dav5005 -> 5005
            dav5006 -> 5006
            else -> 5005
        }

        // 校验飞牛特征（HTTP 根路径标题或 /v/ 入口）
        var name = "飞牛 fnOS ($ip)"
        var hasMedia = port == 8005
        if (scheme == "http") {
            val head = fetchSnippet("http://$ip:$port/")
            val title = Regex("""<title[^>]*>(.*?)</title>""", RegexOption.IGNORE_CASE)
                .find(head)?.groupValues?.getOrNull(1)?.trim().orEmpty()
            val looksFn = head.contains("fnOS", true) ||
                head.contains("飞牛", true) ||
                head.contains("trim", true) ||
                title.contains("fnOS", true) ||
                title.contains("飞牛", true)
            val mediaHead = fetchSnippet("http://$ip:$port/v/")
            if (mediaHead.isNotBlank() && (mediaHead.contains("trim", true) || mediaHead.contains("飞牛") || mediaHead.contains("html", true))) {
                hasMedia = true
            }
            if (!looksFn && !hasMedia && !dav5005 && !dav5006) {
                // 5666 端口极少被非 fnOS 占用，仍保留为候选设备
                name = title.ifBlank { "NAS 设备 ($ip:$port)" }
            } else if (title.isNotBlank()) {
                name = "$title ($ip)"
            }
        }

        return DiscoveredFnDevice(
            ip = ip,
            port = port,
            scheme = scheme,
            name = name,
            hasMedia = hasMedia,
            hasWebDav = dav5005 || dav5006,
            webDavPort = webDavPort,
            latencyMs = latency,
        )
    }

    private fun fetchSnippet(urlStr: String): String = runCatching {
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            connectTimeout = 450
            readTimeout = 450
            instanceFollowRedirects = true
            requestMethod = "GET"
        }
        val code = conn.responseCode
        val stream = if (code in 200..399) conn.inputStream else conn.errorStream
        val text = stream?.bufferedReader()?.use { br ->
            val buf = CharArray(2048)
            val n = br.read(buf)
            if (n > 0) String(buf, 0, n) else ""
        }.orEmpty()
        conn.disconnect()
        text
    }.getOrDefault("")
}
