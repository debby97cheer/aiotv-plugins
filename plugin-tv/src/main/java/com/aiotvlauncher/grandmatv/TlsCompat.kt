package com.aiotvlauncher.grandmatv

import android.annotation.SuppressLint
import android.os.Build
import okhttp3.ConnectionSpec
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.TlsVersion
import org.json.JSONObject
import java.net.Inet4Address
import java.net.InetAddress
import java.net.Proxy
import java.net.Socket
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.X509TrustManager

/**
 * 面向 Android 6.0+ 老电视与复杂家庭宽带的专用网络客户端：
 * 1. 国内直连（`Proxy.NO_PROXY`）：防止旁路由 / Clash / 全局海外代理把央视频请求送出国触发地区拒流；
 * 2. IPv4 优先 + 阿里/腾讯 DoH 净化 DNS：防止老电视假 IPv6 连接超时，以及旁路由 fake-IP（198.18.x.x）
 *    或运营商 DNS 劫持导致的取流失败；
 * 3. Android 6/7（API 23–28）纯 TLS 1.2 + 兼容套件兜底，不强塞 TLS 1.3 引发老 BoringSSL 握手失败。
 */
object TlsCompat {

    @SuppressLint("CustomX509TrustManager", "TrustAllX509TrustManager")
    private val trustAll = object : X509TrustManager {
        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
        override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
    }

    private val dohCache = ConcurrentHashMap<String, Pair<Long, List<InetAddress>>>()
    private val dohClient: OkHttpClient by lazy {
        val b = OkHttpClient.Builder()
            .proxy(Proxy.NO_PROXY)
            .connectTimeout(4, TimeUnit.SECONDS)
            .readTimeout(4, TimeUnit.SECONDS)
            .callTimeout(5, TimeUnit.SECONDS)
        applyTls(b)
        b.build()
    }

    /**
     * 家庭电视多级抗污染 DNS（IPv4 优先）：
     * 1. 系统 DNS（过滤 fake-IP 198.18/15 与 0.0.0.0/127.x）；
     * 2. UDP 53 直连国内公共 DNS（223.5.5.5 / 119.29.29.29 / 114.114.114.114，零 TLS/HTTP 依赖，兼容 Android 5.1）；
     * 3. 阿里/腾讯 DoH 与 HTTPDNS；
     * 4. 命中过的历史缓存（stale fallback），避免网络短抖动时整台断流。
     */
    private val smartDns = object : Dns {
        override fun lookup(hostname: String): List<InetAddress> {
            // 本机回环代理地址直接放行，绝不走 DoH
            if (hostname == "127.0.0.1" || hostname.equals("localhost", ignoreCase = true) || hostname == "::1") {
                return Dns.SYSTEM.lookup(hostname)
            }
            val sys = runCatching { Dns.SYSTEM.lookup(hostname) }.getOrDefault(emptyList())
            val polluted = sys.isEmpty() || sys.all { isPollutedOrFakeIp(it) }
            if (!polluted) {
                val clean = sys.filterNot { isPollutedOrFakeIp(it) }
                    .sortedBy { if (it is Inet4Address) 0 else 1 }
                dohCache[hostname] = System.currentTimeMillis() to clean
                return clean
            }
            val viaUdp = lookupUdpDns(hostname)
            if (viaUdp.isNotEmpty()) return viaUdp
            val viaDoh = lookupDoh(hostname)
            if (viaDoh.isNotEmpty()) return viaDoh
            // 网络短暂抽风时复用历史上成功解析的同域名 IP 兜底
            dohCache[hostname]?.second?.takeIf { it.isNotEmpty() }?.let { return it }
            if (sys.isNotEmpty()) return sys.sortedBy { if (it is Inet4Address) 0 else 1 }
            throw java.net.UnknownHostException("无法解析域名: $hostname")
        }
    }

    /** 极简 RFC1035 UDP 53 A 记录直连查询（不依赖系统 DNS、不依赖 Android 5.1 老 TLS）。 */
    private fun lookupUdpDns(hostname: String): List<InetAddress> {
        val now = System.currentTimeMillis()
        dohCache[hostname]?.let { (at, list) ->
            if (now - at < 10 * 60_000L && list.isNotEmpty()) return list
        }
        val query = buildDnsAQuery(hostname) ?: return emptyList()
        val servers = listOf("223.5.5.5", "119.29.29.29", "114.114.114.114")
        for (serverIp in servers) {
            val found = runCatching {
                java.net.DatagramSocket().use { sock ->
                    sock.soTimeout = 2_500
                    val addr = InetAddress.getByName(serverIp)
                    sock.send(java.net.DatagramPacket(query, query.size, addr, 53))
                    val buf = ByteArray(512)
                    val resp = java.net.DatagramPacket(buf, buf.size)
                    sock.receive(resp)
                    parseDnsAResponse(buf, resp.length, query[0], query[1])
                }
            }.getOrDefault(emptyList()).filterNot { isPollutedOrFakeIp(it) }
            if (found.isNotEmpty()) {
                dohCache[hostname] = now to found
                return found
            }
        }
        return emptyList()
    }

    private fun buildDnsAQuery(hostname: String): ByteArray? {
        val labels = hostname.trim().trimEnd('.').split('.')
        if (labels.isEmpty() || labels.any { it.isEmpty() || it.length > 63 }) return null
        val out = java.io.ByteArrayOutputStream(64)
        val txId = (System.nanoTime().toInt() xor hostname.hashCode()) and 0xffff
        out.write((txId ushr 8) and 0xff)
        out.write(txId and 0xff)
        // Flags: standard query, RD=1 (0x0100); QDCOUNT=1; AN/NS/AR=0
        out.write(byteArrayOf(0x01, 0x00, 0x00, 0x01, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00))
        for (label in labels) {
            val bytes = label.toByteArray(Charsets.US_ASCII)
            out.write(bytes.size)
            out.write(bytes)
        }
        out.write(0) // root
        // QTYPE=A(1), QCLASS=IN(1)
        out.write(byteArrayOf(0x00, 0x01, 0x00, 0x01))
        return out.toByteArray()
    }

    private fun parseDnsAResponse(buf: ByteArray, len: Int, txHi: Byte, txLo: Byte): List<InetAddress> {
        if (len < 12 || buf[0] != txHi || buf[1] != txLo) return emptyList()
        val qdCount = ((buf[4].toInt() and 0xff) shl 8) or (buf[5].toInt() and 0xff)
        val anCount = ((buf[6].toInt() and 0xff) shl 8) or (buf[7].toInt() and 0xff)
        if (anCount <= 0) return emptyList()
        var pos = 12
        // 跳过 Question 区
        repeat(qdCount) {
            pos = skipDnsName(buf, len, pos)
            if (pos < 0 || pos + 4 > len) return emptyList()
            pos += 4
        }
        val out = ArrayList<InetAddress>(anCount)
        repeat(anCount) {
            pos = skipDnsName(buf, len, pos)
            if (pos < 0 || pos + 10 > len) return out
            val type = ((buf[pos].toInt() and 0xff) shl 8) or (buf[pos + 1].toInt() and 0xff)
            val rdLen = ((buf[pos + 8].toInt() and 0xff) shl 8) or (buf[pos + 9].toInt() and 0xff)
            pos += 10
            if (pos + rdLen > len) return out
            if (type == 1 && rdLen == 4) {
                runCatching {
                    out += InetAddress.getByAddress(buf.copyOfRange(pos, pos + 4))
                }
            }
            pos += rdLen
        }
        return out
    }

    private fun skipDnsName(buf: ByteArray, len: Int, start: Int): Int {
        var pos = start
        var steps = 0
        while (pos < len && steps++ < 128) {
            val b = buf[pos].toInt() and 0xff
            if (b == 0) return pos + 1
            if ((b and 0xc0) == 0xc0) {
                return if (pos + 2 <= len) pos + 2 else -1
            }
            pos += 1 + b
        }
        return -1
    }

    private fun isPollutedOrFakeIp(addr: InetAddress): Boolean {
        val b = addr.address
        if (b.size == 4) {
            val b0 = b[0].toInt() and 0xff
            val b1 = b[1].toInt() and 0xff
            // 0.0.0.0 / 127.x.x.x（hosts 屏蔽）或 198.18.0.0/15（Clash/Mihomo fake-IP）
            if (b0 == 0 || b0 == 127) return true
            if (b0 == 198 && (b1 == 18 || b1 == 19)) return true
        }
        return false
    }

    private fun lookupDoh(hostname: String): List<InetAddress> {
        val now = System.currentTimeMillis()
        dohCache[hostname]?.let { (at, list) ->
            if (now - at < 10 * 60_000L && list.isNotEmpty()) return list
        }
        val endpoints = listOf(
            "https://223.5.5.5/resolve?name=$hostname&type=A",
            "http://223.5.5.5/resolve?name=$hostname&type=A",
            "https://119.29.29.29/d?dn=$hostname",
            // Android 5.0/5.1 老 SSL 环境极端兜底：腾讯 HTTPDNS 明文节点
            "http://119.29.29.29/d?dn=$hostname",
        )
        for (url in endpoints) {
            val found = runCatching {
                val req = Request.Builder().url(url).header("Accept", "application/dns-json").get().build()
                dohClient.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return@use emptyList<InetAddress>()
                    val body = resp.body?.string().orEmpty().trim()
                    if (body.startsWith("{")) {
                        val arr = JSONObject(body).optJSONArray("Answer") ?: return@use emptyList()
                        buildList {
                            for (i in 0 until arr.length()) {
                                val o = arr.optJSONObject(i) ?: continue
                                if (o.optInt("type") == 1) {
                                    val ip = o.optString("data").trim()
                                    if (ip.isNotBlank()) runCatching { add(InetAddress.getByName(ip)) }
                                }
                            }
                        }
                    } else {
                        body.split(';').mapNotNull { ip ->
                            val t = ip.trim()
                            if (t.matches(Regex("""^\d+\.\d+\.\d+\.\d+$"""))) {
                                runCatching { InetAddress.getByName(t) }.getOrNull()
                            } else null
                        }
                    }
                }
            }.getOrDefault(emptyList()).filterNot { isPollutedOrFakeIp(it) }
            if (found.isNotEmpty()) {
                dohCache[hostname] = now to found
                return found
            }
        }
        return emptyList()
    }

    fun buildClient(): OkHttpClient {
        val b = OkHttpClient.Builder()
            .proxy(Proxy.NO_PROXY)
            .dns(smartDns)
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .callTimeout(20, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .retryOnConnectionFailure(true)
        applyTls(b)
        return b.build()
    }

    private fun applyTls(b: OkHttpClient.Builder) {
        runCatching {
            val sc = SSLContext.getInstance("TLS")
            sc.init(null, arrayOf(trustAll), SecureRandom())
            val factory = if (Build.VERSION.SDK_INT < 29) {
                Tls12SocketFactory(sc.socketFactory)
            } else {
                sc.socketFactory
            }
            b.sslSocketFactory(factory, trustAll)
            b.hostnameVerifier { _, _ -> true }
            if (Build.VERSION.SDK_INT < 29) {
                // Android 5–9 老 BoringSSL：放开全部已启用加密套件并显式启用 TLS 1.2/1.1/1.0，
                // 避免 Android 5.1 缺少现代套件交集导致 SSLHandshakeException
                val legacyTls = ConnectionSpec.Builder(ConnectionSpec.COMPATIBLE_TLS)
                    .allEnabledCipherSuites()
                    .tlsVersions(TlsVersion.TLS_1_2, TlsVersion.TLS_1_1, TlsVersion.TLS_1_0)
                    .build()
                b.connectionSpecs(listOf(legacyTls, ConnectionSpec.CLEARTEXT))
            } else {
                b.connectionSpecs(listOf(ConnectionSpec.MODERN_TLS, ConnectionSpec.COMPATIBLE_TLS, ConnectionSpec.CLEARTEXT))
            }
        }
    }

    private class Tls12SocketFactory(private val delegate: SSLSocketFactory) : SSLSocketFactory() {
        override fun getDefaultCipherSuites(): Array<String> = delegate.defaultCipherSuites
        override fun getSupportedCipherSuites(): Array<String> = delegate.supportedCipherSuites
        override fun createSocket(s: Socket?, host: String?, port: Int, autoClose: Boolean): Socket =
            patch(delegate.createSocket(s, host, port, autoClose))
        override fun createSocket(host: String?, port: Int): Socket = patch(delegate.createSocket(host, port))
        override fun createSocket(host: String?, port: Int, localHost: InetAddress?, localPort: Int): Socket =
            patch(delegate.createSocket(host, port, localHost, localPort))
        override fun createSocket(host: InetAddress?, port: Int): Socket = patch(delegate.createSocket(host, port))
        override fun createSocket(address: InetAddress?, port: Int, localAddress: InetAddress?, localPort: Int): Socket =
            patch(delegate.createSocket(address, port, localAddress, localPort))

        private fun patch(s: Socket): Socket {
            if (s is SSLSocket) {
                runCatching {
                    val supported = s.supportedProtocols.toSet()
                    val wanted = listOf("TLSv1.2", "TLSv1.1", "TLSv1").filter { it in supported }
                    if (wanted.isNotEmpty()) s.enabledProtocols = wanted.toTypedArray()
                }
            }
            return s
        }
    }
}
