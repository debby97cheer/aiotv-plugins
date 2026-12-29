package com.aiotvlauncher.grandmatv.ysp

import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.math.BigInteger
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * 央视频原生 Android 协议纯 Kotlin 引擎（零 JS / 零 WebView / 兼容 Android 6+）。
 *
 * 完整实现：
 * 1. QMF + JCE 二进制网关（`https://jacc.ysp.cctv.cn/`）：
 *    - `cmd=25328` 获取 CCTV + 全部省级卫视目录、streamId、封面、当前节目与加密标记；
 *    - `cmd=24897` 获取频道过去 7 天 + 未来 2 天 EPG 节目单。
 * 2. 服务端校时（`checktime`）+ 16 轮 QQ-TEA `aGuard` / `aCkey` 4.2 原生签名。
 * 3. `liveinfo.ysp.cctv.cn` 取流 + 40 位 SHA-256 响应验签 + `chanll` 四层挑战解算（`revoi`）
 *    + 游客清晰度降级回退（`fhd` -> `shd` -> `hd`）。
 */
object YangshipinNativeClient {

    private const val UA = "qqlive"
    private const val JACC_URL = "https://jacc.ysp.cctv.cn/"
    private const val CHECKTIME_URL = "https://playvv.ysp.cctv.cn/checktime"
    private const val LIVEINFO_URL = "https://liveinfo.ysp.cctv.cn/"

    private const val PACKET_TEMPLATE_B64 =
        "AekAAABCAAAAA21pbmcAQhM/T0b/DwAAAAAABGZjZ28AAAAPVjguMjYuMTAzNC4wMTcxAAoAAAAAAAAAAAAAACAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAcAAAAAAAAAAAAAAAAAIGNvbS5jY3R2LnlhbmdzaGlwaW4uYXBwLmFuZHJvaWRwACBjb20uY2N0di55YW5nc2hpcGluLmFwcC5hbmRyb2lkcAAIQzA3NjRCNUEACDEzNDEzNjhGAAhDMDc2NEI1QQAIMTM0MTM2OEYAPmNvbS50ZW5jZW50LnZpZGVvbGl0ZS5hbmRyb2lkLmFwcGxpY2F0aW9uLlZpZGVvTGl0ZUFwcGxpY2F0aW9uACBjb20uY2N0di55YW5nc2hpcGluLmFwcC5hbmRyb2lkcAAHMTAxMTAxMAACMjIACDAwOURGMEE3AAxja2V5LjQuMi4yLjUAIGNvbS5jY3R2LnlhbmdzaGlwaW4uYXBwLmFuZHJvaWRwAAc0MzMwMzAzAAAAWAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA="
    private const val OFF_TIMESTAMP = 22
    private const val OFF_STREAM = 53
    private const val OFF_GUID = 65
    private const val OFF_GUARD = 403

    private val GUARD_TEA_KEY = unhex("110dbec10c23e7d2e56a1cad6914ef1b")
    private val GUARD_XOR_MASK = unhex("b3c953a06913ad4d")
    private val CKEY_TEA_KEY = unhex("05037514a136fbb2a10b494499d549db")
    private val CKEY_XOR_MASK = unhex("842eed08f066e6ea48b4caa991ed6ff3")

    private const val CUSTOM_B64_ALPHABET =
        "ABnuvwxCD+FGHIopqrstJKLRSTUlmyz012VWXYZaMNOPQbcdefghijk3456789E/"
    private const val STD_B64_ALPHABET =
        "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"

    private val CHALL_XOR_MASK = unhex("51c6fd7d379dbecacfef67e9a36d2c81")
    private val CHALL_AES_KEY = unhex("ed38026198279da3b2cc9e692c6ee37a")
    private val CHALL_AES_IV = unhex("980106708a49238daee1cbbdc281c7b1")
    private val CHALL_RC4_SEED = unhex("264f39213e365829")
    private val CHALL_RC4_PREFIX = unhex("6124286554372a40")
    private val RSA_N = BigInteger(
        "93f661a3ff0861b984c560a4ff43d96ca30081477a78bc1832535f11df0725941cebe98d67d6dc726d43f08e70b162b77dfb07e70edf18cd63b924f9e5145f6b900bc27048fc2d1847c0f5d5dc59a15c8c3667b073f7fe1491fc4b8397794e9c501886d9abcb3a5d6d3508053e857978d3246a054dc439420ae8d765533d8eed2c0ab97171d40433e8fd4a1fded9184adf09d8c9de5142ccf49c20ab47d3ebc621253a691ceeb1763321ee085c48e35476be7701968ff2d3c0b3729db1c621de3501ae2ebc15352dba3c8351fc9058a889ef71e3a1755679ea2811e23ee3fe6efa59c0526cd51dc7e657b59db23e244f9db68609d39d6682d419a722574bc049",
        16,
    )
    private val RSA_E = BigInteger.valueOf(65537L)
    private val SIG_SALTS = arrayOf(
        "cMbWTPMwGJZGr94aj7C2",
        "6TZ9cBxKHVVzx1eRtlu5",
        "jvMIfXZlGNT1ti8gg5BP",
        "5bWPiRLzD8DLJh0n4rsU",
        "kXabq9rInSfz1WwGi9OG",
        "GqeZb3n24yddBjSnUTra",
        "fs1rf2mqM8oNIyYBTBqT",
        "gtxqoPDcwnr3cmGfvHc2",
        "NrSvVwZDeWrJSAiyCQI2",
        "3zxThf5hO5Rh5spmsx80",
    )

    private val GUEST_QUALITY_FALLBACK = setOf("600099655", "600099658", "600099620")
    private val LUA_CONTRACT = Regex(
        """^\s*function\s+arithmetic\(\)\s*return\s+(-?\d{1,16})\s*\.\.\s*""\s*end\s*function\s+getParamSize\(\)\s*return\s+2\s*\.\.\s*""\s*end\s*function\s+getParam\(\)\s*return\s*"([\w.-]{1,32})"\s*,\s*1\s*\.\.\s*""\s*end\s*$"""
    )

    private val CCTV_NAMES = mapOf(
        1 to "综合", 2 to "财经", 3 to "综艺", 4 to "中文国际", 5 to "体育",
        6 to "电影", 7 to "国防军事", 8 to "电视剧", 9 to "纪录", 10 to "科教",
        11 to "戏曲", 12 to "社会与法", 13 to "新闻", 14 to "少儿", 15 to "音乐",
        16 to "奥林匹克", 17 to "农业农村",
    )

    data class Identity(val guid: String, val estid: String)

    data class YspChannel(
        val pid: String,
        val streamId: String,
        val name: String,
        val rawName: String,
        val group: String, // "CCTV" | "卫视"
        val logo: String?,
        val currentProgram: String = "",
        val encrypt: Int = 0,
    )

    data class YspProgram(
        val id: String,
        val title: String,
        val startSec: Long,
        val endSec: Long,
        val catchup: Boolean,
    )

    data class YspStreamState(
        val pid: String,
        val streamId: String,
        val requestedDef: String,
        val actualDef: String,
        val rateLabel: String,
        val urls: List<String>,
        val headers: Map<String, String>,
        val createdAtMs: Long,
        val renewAtMs: Long,
    )

    data class YspManifest(
        val manifest: String,
        val baseUrl: String,
    )

    private val rng = SecureRandom()
    private val rpcSeq = AtomicInteger(0)
    private val identityRef = AtomicReference<Identity?>(null)
    private val clockRef = AtomicReference<Pair<Long, Long>?>(null) // serverSec to localMs
    private val channelsCacheRef = AtomicReference<Pair<Long, List<YspChannel>>?>(null)

    @Volatile
    private var customClient: OkHttpClient? = null

    private val defaultClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(14, TimeUnit.SECONDS)
            .callTimeout(18, TimeUnit.SECONDS)
            .followRedirects(true)
            .build()
    }

    /** 允许宿主注入自定义 OkHttpClient（如 Android 6 TLS 兼容客户端或 DNS 配置）。 */
    fun setHttpClient(client: OkHttpClient) {
        customClient = client
    }

    internal fun httpClient(): OkHttpClient = customClient ?: defaultClient

    /** 持久化或恢复设备身份（32 位 hex guid + UUID estid）。 */
    fun ensureIdentity(guid: String? = null, estid: String? = null): Identity {
        identityRef.get()?.let { return it }
        val g = guid?.takeIf { it.matches(Regex("^[0-9a-fA-F]{32}$")) }
            ?: ByteArray(16).also { rng.nextBytes(it) }.toHexLower()
        val e = estid?.takeIf { it.isNotBlank() } ?: UUID.randomUUID().toString()
        val id = Identity(g, e)
        identityRef.compareAndSet(null, id)
        return identityRef.get()!!
    }

    /** 拉取央视频原生全部 CCTV + 省级卫视目录，并由咪咕官方无 DRM 通道无缝补齐 CCTV11/12/14/15/17（缓存 30 分钟）。 */
    fun fetchChannels(forceRefresh: Boolean = false): List<YspChannel> {
        val now = System.currentTimeMillis()
        val cached = channelsCacheRef.get()
        if (!forceRefresh && cached != null && cached.second.isNotEmpty() && now - cached.first < 30 * 60_000L) {
            return cached.second
        }
        val root = callJce(25328) { w -> w.str("1", 0) }
        val out = ArrayList<YspChannel>(96)
        parseChannelList(root[0], "CCTV", out)
        parseChannelList(root[1], "卫视", out)
        if (out.isEmpty()) {
            if (cached != null && cached.second.isNotEmpty()) return cached.second
            throw IllegalStateException("央视频频道目录返回为空")
        }
        val merged = MiguLiveClient.mergeMissingCctv(out)
        channelsCacheRef.set(now to merged)
        return merged
    }

    /** 拉取单频道官方 7 天回看 + 未来 2 天 EPG 节目单（cmd=24897）。 */
    fun fetchPrograms(pid: String): List<YspProgram> {
        val root = callJce(24897) { w -> w.str(pid, 0) }
        val errCode = (root[0] as? Number)?.toInt() ?: 0
        if (errCode != 0) return emptyList()
        val channelTimeShift = (root[3] as? Number)?.toInt() == 1
        @Suppress("UNCHECKED_CAST")
        val list = root[2] as? List<Map<Int, Any?>> ?: return emptyList()
        val now = System.currentTimeMillis() / 1000L
        return list.mapNotNull { item ->
            val name = (item[3] as? String)?.trim().orEmpty()
            val start = (item[1] as? Number)?.toLong() ?: return@mapNotNull null
            val dur = (item[6] as? Number)?.toLong() ?: return@mapNotNull null
            if (name.isEmpty() || dur <= 0L || dur > 86400L) return@mapNotNull null
            if (start < now - 8 * 86400L || start > now + 2 * 86400L) return@mapNotNull null
            val copyRight = (item[4] as? Number)?.toInt() == 1
            val tsFlag = (item[5] as? Number)?.toInt() == 1
            YspProgram(
                id = (item[0] as? String)?.ifBlank { start.toString() } ?: start.toString(),
                title = name,
                startSec = start,
                endSec = start + dur,
                catchup = channelTimeShift && tsFlag && copyRight,
            )
        }.sortedBy { it.startSec }
    }

    /**
     * 解析指定频道的实时可播流状态（自动做游客清晰度回退：fhd -> shd -> hd）。
     *
     * @param definition `fhd`（1080P）/ `shd`（720P）/ `hd`（540P）
     */
    fun resolveStream(
        pid: String,
        streamId: String,
        definition: String = "fhd",
        fallbackLower: Boolean = true,
    ): YspStreamState {
        if (MiguLiveClient.isMiguPid(pid)) {
            return MiguLiveClient.resolveStream(pid, streamId, definition)
        }
        try {
            return resolveStreamOnce(pid, streamId, definition)
        } catch (firstErr: UpstreamCodeException) {
            // code=12（老电视时钟偏移/签名或档位校验被拒）：先清空时钟缓存强刷服务器时间再重试原档位
            if (firstErr.code == 12) {
                clockRef.set(null)
                try {
                    return resolveStreamOnce(pid, streamId, definition)
                } catch (_: UpstreamCodeException) {
                    // 继续走下方多清晰度兜底
                }
            }
            // code=25（清晰度受限）/ 57（能力受限）/ 12（单档位异常）：自动尝试其他可用清晰度档位兜底
            if (!fallbackLower || (firstErr.code != 25 && firstErr.code != 57 && firstErr.code != 12)) {
                throw firstErr
            }
            val alternatives = when (definition) {
                "fhd" -> listOf("shd", "hd")
                "shd" -> if (firstErr.code == 12) listOf("fhd", "hd") else listOf("hd")
                "hd" -> if (firstErr.code == 12) listOf("fhd", "shd") else emptyList()
                else -> listOf("fhd", "shd", "hd")
            }
            var last: Throwable = firstErr
            for (alt in alternatives) {
                try {
                    return resolveStreamOnce(pid, streamId, alt).copy(requestedDef = definition)
                } catch (e: UpstreamCodeException) {
                    if (e.code != 25 && e.code != 57 && e.code != 12) throw e
                    last = e
                }
            }
            // 央视频原生通道全档位均受限时，按台名自动回退咪咕直播脚本通道做冗余兜底
            val chName = channelsCacheRef.get()?.second?.firstOrNull { it.pid == pid }?.let { it.rawName.ifBlank { it.name } }
            if (!chName.isNullOrBlank()) {
                MiguLiveClient.resolveByChannelName(pid, chName, definition)?.let { return it }
            }
            throw last
        } catch (otherErr: Throwable) {
            val chName = channelsCacheRef.get()?.second?.firstOrNull { it.pid == pid }?.let { it.rawName.ifBlank { it.name } }
            if (!chName.isNullOrBlank()) {
                MiguLiveClient.resolveByChannelName(pid, chName, definition)?.let { return it }
            }
            throw otherErr
        }
    }

    /** 拉取一条已鉴权流的真实 M3U8 清单文本。 */
    fun fetchManifest(state: YspStreamState): YspManifest {
        if (MiguLiveClient.isMiguPid(state.pid) || MiguLiveClient.isMiguStream(state)) {
            return MiguLiveClient.fetchManifest(state)
        }
        var lastCode = 0
        var lastErr: String? = null
        for (url in state.urls) {
            try {
                val rb = Request.Builder().url(url).get()
                state.headers.forEach { (k, v) -> rb.header(k, v) }
                httpClient().newCall(rb.build()).execute().use { resp ->
                    lastCode = resp.code
                    if (!resp.isSuccessful) return@use
                    val text = resp.body?.string().orEmpty()
                    if (!text.trimStart().startsWith("#EXTM3U")) return@use
                    val hasRealKey = text.lineSequence().any { line ->
                        val t = line.trim()
                        (t.startsWith("#EXT-X-KEY:") || t.startsWith("#EXT-X-SESSION-KEY:")) &&
                            !t.contains("METHOD=NONE")
                    }
                    if (hasRealKey) {
                        lastErr = "加密清单暂不支持"
                        return@use
                    }
                    return YspManifest(manifest = text, baseUrl = resp.request.url.toString())
                }
            } catch (e: Exception) {
                lastErr = e.message
            }
        }
        throw IllegalStateException("央视频取流清单失败（HTTP=$lastCode ${lastErr.orEmpty()}）".trim())
    }

    // ───────────────────── 核心取流与挑战解算 ─────────────────────

    class UpstreamCodeException(val code: Int, message: String) : IllegalStateException(message)

    private fun resolveStreamOnce(pid: String, streamId: String, definition: String): YspStreamState {
        val id = ensureIdentity()
        val ts = serverTimestamp(id.guid)
        val cKey = buildCkey(streamId, ts, id.guid)

        val urlBuilder = LIVEINFO_URL.toHttpUrl().newBuilder()
            .addQueryParameter("cmd", "2")
            .addQueryParameter("otype", "json")
            .addQueryParameter("flowid", "${UUID.randomUUID()}_4330303")
            .addQueryParameter("cnlid", streamId)
            .addQueryParameter("livepid", pid)
            .addQueryParameter("stream", "2")
            .addQueryParameter("defn", definition)
            .addQueryParameter("platform", "4330303")
            .addQueryParameter("sdtfrom", "v5028")
            .addQueryParameter("appVer", "V8.26.1034.0171")
            .addQueryParameter("guid", id.guid)
            .addQueryParameter("randnum", Math.random().toString())
            .addQueryParameter("qq", "")
            .addQueryParameter("wxopenid", "")
            .addQueryParameter("newnettype", "1")
            .addQueryParameter("encryptVer", "4.2")
            .addQueryParameter("vip_status", "0")
            .addQueryParameter("fntick", ts.toString())
            .addQueryParameter("estid", id.estid)
            .addQueryParameter("spvcode", stdBase64Encode("1(30:1080)".toByteArray(Charsets.UTF_8)))
            .addQueryParameter("spacode", "1")
            .addQueryParameter("spdemuxer", "2")
            .addQueryParameter("spdynamicrange", "1")
            .addQueryParameter("spdrm", "0")
            .addQueryParameter("sphttps", "1")
            .addQueryParameter("uhd_flag", "0")
            .addQueryParameter("app_version", "305080")
            .addQueryParameter("cKey", cKey)

        val req = Request.Builder()
            .url(urlBuilder.build())
            .header("User-Agent", UA)
            .get()
            .build()
        val text = httpClient().newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw IllegalStateException("liveinfo HTTP ${resp.code}")
            resp.body?.string().orEmpty()
        }
        val data = parseJsonp(text)
        val retCode = data.optInt("iretcode", -1)
        if (retCode != 0) {
            throw UpstreamCodeException(retCode, "央视频取流被拒绝（code=$retCode, defn=$definition）")
        }
        val actualDef = data.optString("defn").ifBlank { definition }
        val formats = data.optJSONArray("formats")
        var selectedEncrypt = 0
        var rateLabel = defLabel(actualDef)
        if (formats != null) {
            for (i in 0 until formats.length()) {
                val f = formats.optJSONObject(i) ?: continue
                if (f.optString("fn") == actualDef) {
                    selectedEncrypt = f.optInt("encrypt", f.optInt("drm", 0))
                    val r = f.optString("defnrate").trim()
                    if (r.isNotBlank()) rateLabel = r
                    break
                }
            }
        }
        val encFlag = data.optInt("encrypt", 0).takeIf { it != 0 } ?: selectedEncrypt
        if (encFlag != 0 || data.optString("encrypt_info").isNotBlank()) {
            throw IllegalStateException("该频道启用加密保护（encrypt=$encFlag）")
        }
        if (data.optInt("stream", 0) != 2) {
            throw IllegalStateException("服务端未返回 HLS 流")
        }
        val chanll = data.opt("chanll")
        val revoi = if (chanll != null && chanll !== JSONObject.NULL) {
            solveRevoi(chanll)
        } else ""

        val rawUrls = LinkedHashSet<String>()
        val primary = data.optString("playurl").ifBlank { data.optString("play_url") }
        if (isYspMediaUrl(primary)) rawUrls.add(appendRevoi(primary, revoi))
        val backups = data.optJSONArray("backurl_list")
        if (backups != null) {
            for (i in 0 until backups.length()) {
                val u = backups.optJSONObject(i)?.optString("url").orEmpty()
                if (isYspMediaUrl(u)) rawUrls.add(appendRevoi(u, revoi))
            }
        }
        if (rawUrls.isEmpty()) throw IllegalStateException("未返回有效央视频流地址")

        val headers = LinkedHashMap<String, String>()
        headers["User-Agent"] = UA
        val httpHeader = data.optJSONObject("http_header")
        if (httpHeader != null) {
            val keys = httpHeader.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                val v = httpHeader.optString(k)
                if (k.isNotBlank() && v.isNotBlank() && !v.contains('\r') && !v.contains('\n')) {
                    headers[k] = v
                }
            }
        }
        val renewSec = data.optInt("vkey_renew_interval", 1800).let {
            if (it in 60..86400) it else 1800
        }
        val now = System.currentTimeMillis()
        return YspStreamState(
            pid = pid,
            streamId = streamId,
            requestedDef = definition,
            actualDef = actualDef,
            rateLabel = rateLabel,
            urls = rawUrls.toList(),
            headers = headers,
            createdAtMs = now,
            renewAtMs = now + renewSec * 800L,
        )
    }

    private fun defLabel(def: String): String = when (def.lowercase()) {
        "fhd" -> "1080P 超清"
        "shd" -> "720P 高清"
        "hd" -> "540P 标清"
        else -> def.uppercase()
    }

    /**
     * 校验合法播放地址：兼容 `.ysp.cctv.cn` 带端口、运营商边缘缓存 IP 节点与其他合法 HTTPS/HTTP CDN，
     * 避免某些地区运营商返回带 `:443` 或边缘节点地址被误杀导致「无有效流地址」死循环。
     */
    private fun isYspMediaUrl(url: String): Boolean {
        val u = url.trim()
        if (u.isEmpty() || u.contains('\r') || u.contains('\n')) return false
        return u.startsWith("http://", ignoreCase = true) || u.startsWith("https://", ignoreCase = true)
    }

    private fun appendRevoi(url: String, revoi: String): String {
        if (revoi.isBlank()) return url
        return if (url.contains('?')) "$url&revoi=$revoi" else "$url?revoi=$revoi"
    }

    private fun serverTimestamp(guid: String): Long {
        val cached = clockRef.get()
        val now = System.currentTimeMillis()
        if (cached != null && now - cached.second in 0L until 600_000L) {
            return cached.first + (now - cached.second) / 1000L
        }
        val url = CHECKTIME_URL.toHttpUrl().newBuilder()
            .addQueryParameter("otype", "ojson")
            .addQueryParameter("guid", guid)
            .addQueryParameter("randnum", Math.random().toString())
            .build()
        val req = Request.Builder().url(url).header("User-Agent", UA).get().build()
        val serverSec = runCatching {
            httpClient().newCall(req).execute().use { resp ->
                val body = resp.body?.string().orEmpty()
                val fromBody = runCatching { parseJsonp(body).optLong("t", 0L) }.getOrDefault(0L)
                    .takeIf { it > 1_000_000_000L }
                    ?: Regex("<t>(\\d+)</t>").find(body)?.groupValues?.get(1)?.toLongOrNull()
                    ?: 0L
                if (fromBody > 1_000_000_000L) {
                    fromBody
                } else {
                    // 老 Android 5.1 电视断电后系统时钟常漂移导致 code=12：回退读 HTTP Date 响应头校准
                    val dateHdr = resp.header("Date").orEmpty().trim()
                    runCatching {
                        val fmt = java.text.SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss zzz", java.util.Locale.US)
                        (fmt.parse(dateHdr)?.time ?: 0L) / 1000L
                    }.getOrDefault(0L)
                }
            }
        }.getOrDefault(0L)
        if (serverSec > 1_000_000_000L) {
            clockRef.set(serverSec to System.currentTimeMillis())
            return serverSec
        }
        return now / 1000L
    }

    // ───────────────────── 密码学原语（TEA / cKey / chanll / RSA / 3DES）─────────────────────

    internal fun buildGuard(timestampSec: Long, randomBytes: (Int) -> ByteArray = ::secureRandomBytes): String {
        val plain = lp(
            concat(
                u32(timestampSec),
                lp(ByteArray(0)),
                lp("roidp".toByteArray(Charsets.UTF_8)),
                lp("roidp".toByteArray(Charsets.UTF_8)),
                lp("-1".toByteArray(Charsets.UTF_8)),
            )
        )
        val enc = concat(teaPacket(plain, GUARD_TEA_KEY, randomBytes), u32(checksum(plain)))
        val masked = ByteArray(enc.size) { i -> (enc[i].toInt() xor GUARD_XOR_MASK[i % 8].toInt()).toByte() }
        return masked.toHexUpper()
    }

    internal fun buildCkey(
        streamId: String,
        timestampSec: Long,
        guid: String,
        randomBytes: (Int) -> ByteArray = ::secureRandomBytes,
        guardOverride: String = "",
    ): String {
        require(streamId.matches(Regex("^\\d{10}$"))) { "streamId 格式无效: $streamId" }
        require(guid.matches(Regex("^[0-9a-fA-F]{32}$"))) { "guid 格式无效" }
        val packet = stdBase64Decode(PACKET_TEMPLATE_B64)
        val guard = guardOverride.ifBlank { buildGuard(timestampSec, randomBytes) }
        require(guard.length == 88) { "guard 长度异常: ${guard.length}" }
        u32(timestampSec).copyInto(packet, OFF_TIMESTAMP)
        streamId.toByteArray(Charsets.US_ASCII).copyInto(packet, OFF_STREAM)
        guid.toByteArray(Charsets.US_ASCII).copyInto(packet, OFF_GUID)
        guard.toByteArray(Charsets.US_ASCII).copyInto(packet, OFF_GUARD)
        val enc = concat(teaPacket(packet, CKEY_TEA_KEY, randomBytes), u32(checksum(packet)))
        val masked = ByteArray(enc.size) { i -> (enc[i].toInt() xor CKEY_XOR_MASK[i % 16].toInt()).toByte() }
        val b64 = stdBase64Encode(masked).replace('+', '_').replace('/', '-').trimEnd('=')
        return "--01$b64"
    }

    internal fun solveRevoi(challenge: Any): String {
        val node = when (challenge) {
            is JSONObject -> challenge
            is String -> JSONObject(challenge)
            else -> throw IllegalArgumentException("chanll 类型异常")
        }
        val code = node.optString("code")
        require(code.isNotEmpty() && code.length <= 65536) { "原生挑战结构异常" }
        var b = customBase64Decode(code)
        for (i in b.indices) b[i] = (b[i].toInt() xor CHALL_XOR_MASK[i % 16].toInt()).toByte()
        val wrapped = JSONObject(String(aesCbcDecrypt(b, CHALL_AES_KEY, CHALL_AES_IV), Charsets.UTF_8))
        b = customBase64Decode(wrapped.getString("txt"))
        require(b.size >= 25) { "原生挑战数据不完整" }
        val part2 = ByteArray(8) { i -> (b[i].toInt() xor CHALL_RC4_SEED[i].toInt()).toByte() }
        val material = concat(CHALL_RC4_PREFIX, part2)
        val rc4Key = concat(material.copyOfRange(material.size - 2, material.size), material.copyOfRange(0, material.size - 2))
        val plain = rc4(b.copyOfRange(24, b.size), rc4Key)
        val expectedMd5 = b.copyOfRange(8, 24).toHexLower()
        if (hashHex("MD5", plain) != expectedMd5) throw IllegalStateException("原生挑战 MD5 校验失败")
        val envelope = JSONObject(String(plain, Charsets.UTF_8))
        if (envelope.optInt("tt") != 1 || !verifyRsaPkcs1Sha256(envelope.getString("cd"), envelope.getString("sg"))) {
            throw IllegalStateException("原生挑战 RSA 验签失败")
        }
        val luaBytes = stdBase64Decode(envelope.getString("cd"))
        val luaAesKey = unhex(hashHex("SHA-256", "abcdefghijklmop".toByteArray(Charsets.UTF_8)).substring(0, 32))
        val luaIv = luaBytes.copyOfRange(0, 16)
        val luaText = String(aesCbcDecrypt(luaBytes.copyOfRange(16, luaBytes.size), luaAesKey, luaIv), Charsets.UTF_8)
        val m = LUA_CONTRACT.matchEntire(luaText)
            ?: throw IllegalStateException("原生签名挑战格式已更新，未匹配固定算术契约")
        val rs = BigInteger(m.groupValues[1]).toString()
        val vr = m.groupValues[2]
        val dk = stdBase64Decode(envelope.getString("dk"))
        val di = stdBase64Decode(envelope.getString("di"))
        require(dk.size <= 64 && di.size == 8) { "原生挑战 3DES 参数异常" }
        val desKey = ByteArray(24)
        dk.copyInto(desKey, 0, 0, minOf(dk.size, 24))
        val payload = "{\"rs\":\"$rs\",\"vr\":\"$vr\"}\n".toByteArray(Charsets.UTF_8)
        return tripleDesCbcEncrypt(payload, desKey, di).toHexUpper()
    }

    private fun verifyResponseSig(rawText: String, data: JSONObject): Boolean {
        val sig = data.optString("sig")
        if (!sig.matches(Regex("^[0-9a-fA-F]{40}$"))) return false
        val tick = data.optJSONObject("playback")?.optLong("svrtick", 0L) ?: 0L
        val salt = SIG_SALTS[((tick % 10L) + 10L).toInt() % 10]
        val replaced = rawText.replace(sig, salt)
        return hashHex("SHA-256", replaced.toByteArray(Charsets.UTF_8)).substring(0, 40) == sig.lowercase()
    }

    private fun verifyRsaPkcs1Sha256(text: String, sigB64: String): Boolean {
        val sigBytes = stdBase64Decode(sigB64)
        val x = BigInteger(1, sigBytes)
        if (x >= RSA_N) return false
        val len = (RSA_N.bitLength() + 7) / 8
        val em = x.modPow(RSA_E, RSA_N).toString(16).padStart(len * 2, '0')
        val digest = "3031300d060960864801650304020105000420" + hashHex("SHA-256", text.toByteArray(Charsets.UTF_8))
        val padLen = len - 3 - digest.length / 2
        if (padLen < 8) return false
        val expected = "0001" + "ff".repeat(padLen) + "00" + digest
        return em.equals(expected, ignoreCase = true)
    }

    private fun teaBlock(block: ByteArray, key: ByteArray): ByteArray {
        var y = readU32(block, 0)
        var z = readU32(block, 4)
        var sum = 0L
        val k0 = readU32(key, 0)
        val k1 = readU32(key, 4)
        val k2 = readU32(key, 8)
        val k3 = readU32(key, 12)
        for (i in 0 until 16) {
            sum = (sum + 0x9e3779b9L) and 0xffffffffL
            val a = ((z shl 4) + k0) and 0xffffffffL
            val b = (z + sum) and 0xffffffffL
            val c = ((z ushr 5) + k1) and 0xffffffffL
            y = (y + (a xor b xor c)) and 0xffffffffL
            val d = ((y shl 4) + k2) and 0xffffffffL
            val e = (y + sum) and 0xffffffffL
            val f = ((y ushr 5) + k3) and 0xffffffffL
            z = (z + (d xor e xor f)) and 0xffffffffL
        }
        return concat(u32(y), u32(z))
    }

    private fun teaPacket(data: ByteArray, key: ByteArray, randomBytes: (Int) -> ByteArray): ByteArray {
        val pad = (8 - (data.size + 10) % 8) % 8
        val head = byteArrayOf(((randomBytes(1)[0].toInt() and 248) or pad).toByte())
        val plain = concat(head, randomBytes(pad + 2), data, ByteArray(7))
        val out = ByteArray(plain.size)
        var prevPlain = ByteArray(8)
        var prevCipher = ByteArray(8)
        var pos = 0
        while (pos < plain.size) {
            val m = ByteArray(8) { i -> (plain[pos + i].toInt() xor prevCipher[i].toInt()).toByte() }
            val enc = teaBlock(m, key)
            val t = ByteArray(8) { i -> (enc[i].toInt() xor prevPlain[i].toInt()).toByte() }
            t.copyInto(out, pos)
            prevPlain = m
            prevCipher = t
            pos += 8
        }
        return out
    }

    private fun checksum(b: ByteArray): Long {
        var v = 0
        for (x in b) v = (v * 131 + (x.toInt() and 0xff)) and 0x7fffffff
        return v.toLong()
    }

    private fun aesCbcDecrypt(input: ByteArray, key: ByteArray, iv: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
        return cipher.doFinal(input)
    }

    private fun tripleDesCbcEncrypt(input: ByteArray, key: ByteArray, iv: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("DESede/CBC/PKCS5Padding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "DESede"), IvParameterSpec(iv))
        return cipher.doFinal(input)
    }

    private fun rc4(input: ByteArray, key: ByteArray): ByteArray {
        val s = IntArray(256) { it }
        var j = 0
        for (i in 0 until 256) {
            j = (j + s[i] + (key[i % key.size].toInt() and 0xff)) and 0xff
            val tmp = s[i]; s[i] = s[j]; s[j] = tmp
        }
        val out = ByteArray(input.size)
        var i = 0
        j = 0
        for (n in input.indices) {
            i = (i + 1) and 0xff
            j = (j + s[i]) and 0xff
            val tmp = s[i]; s[i] = s[j]; s[j] = tmp
            val k = s[(s[i] + s[j]) and 0xff]
            out[n] = ((input[n].toInt() and 0xff) xor k).toByte()
        }
        return out
    }

    // ───────────────────── QMF + JCE 二进制读写 ─────────────────────

    private fun callJce(cmd: Int, writeBody: (JceWriter) -> Unit): Map<Int, Any?> {
        val id = ensureIdentity()
        val rid = ((System.currentTimeMillis() and 0x7fffffffL).toInt() + rpcSeq.getAndIncrement()) and 0x7fffffff
        val body = JceWriter().also(writeBody)
        val payload = JceWriter().apply {
            struct(0) { w ->
                w.intVal(rid.toLong(), 0)
                w.intVal(cmd.toLong(), 1)
                w.struct(2) { q ->
                    q.str("3.5.8.26120", 0)
                    q.str("305080", 1)
                    q.intVal(1080, 2)
                    q.intVal(2340, 3)
                    q.intVal(3, 4)
                    q.str("13", 5)
                    q.intVal(1, 6)
                    q.intVal(1, 7)
                    q.intVal(480, 8)
                    q.str("10070", 9)
                    q.str("Android", 21)
                }
                w.str("1200013", 3)
                w.str(id.guid, 4)
            }
            blob(body.toBytes(), 1)
        }
        val payloadBytes = payload.toBytes()
        val inner = concat(
            byteArrayOf(38),
            u32((payloadBytes.size + 17).toLong()),
            byteArrayOf(1),
            ByteArray(10),
            payloadBytes,
            byteArrayOf(40),
        )
        val head = concat(
            byteArrayOf(19),
            ByteArray(4),
            byteArrayOf(0, 2, 0xff.toByte(), 1, ((cmd ushr 8) and 0xff).toByte(), (cmd and 0xff).toByte(), 0, 0),
            u64(rid.toLong()),
            u32(531),
            u32(10012),
            u64(System.currentTimeMillis()),
            id.guid.toByteArray(Charsets.US_ASCII),
            byteArrayOf(1),
            u32(305080),
            ByteArray(11),
            u32(inner.size.toLong()),
        )
        val zipped = gzipCompress(inner)
        val frame = concat(head, zipped, byteArrayOf(3))
        u32(frame.size.toLong()).copyInto(frame, 1)

        val req = Request.Builder()
            .url(JACC_URL)
            .header("User-Agent", UA)
            .post(frame.toRequestBody("application/octet-stream".toMediaType()))
            .build()
        val respBytes = httpClient().newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw IllegalStateException("央视频网关 HTTP ${resp.code}")
            resp.body?.bytes() ?: ByteArray(0)
        }
        if (respBytes.size < 90 || respBytes[0] != 19.toByte() || respBytes.last() != 3.toByte() ||
            readU32(respBytes, 1).toInt() != respBytes.size ||
            respBytes[7] != 0xff.toByte() || respBytes[8] != 1.toByte() ||
            respBytes[11] != 0.toByte() || respBytes[12] != 0.toByte()
        ) {
            throw IllegalStateException("央视频 QMF 响应帧异常")
        }
        var at = 81
        repeat(2) {
            if (at + 2 > respBytes.size) throw IllegalStateException("QMF 扩展头截断")
            val extLen = ((respBytes[at].toInt() and 0xff) shl 8) or (respBytes[at + 1].toInt() and 0xff)
            at += 2 + extLen
        }
        val expected = readU32(respBytes, at).toInt()
        at += 4
        if (expected <= 0 || expected > 2 * 1024 * 1024) throw IllegalStateException("QMF 响应正文超限: $expected")
        val slice = respBytes.copyOfRange(at, respBytes.size - 1)
        val data = if ((readU32(respBytes, 21) and 2L) != 0L) gzipDecompress(slice) else slice
        if (data.size != expected || data[0] != 38.toByte() || data.last() != 40.toByte()) {
            throw IllegalStateException("QMF 内包校验失败")
        }
        val command = JceReader(data.copyOfRange(16, data.size - 1)).readObject()
        @Suppress("UNCHECKED_CAST")
        val headerObj = command[0] as? Map<Int, Any?>
        val bizErr = (headerObj?.get(2) as? Number)?.toInt() ?: 0
        if (bizErr != 0) throw IllegalStateException("央视频 JCE 业务拒绝（err=$bizErr）")
        val bizBody = command[1] as? ByteArray ?: throw IllegalStateException("JCE 缺少业务正文")
        return JceReader(bizBody).readObject()
    }

    private fun parseChannelList(raw: Any?, group: String, out: MutableList<YspChannel>) {
        @Suppress("UNCHECKED_CAST")
        val list = raw as? List<Map<Int, Any?>> ?: return
        for (c in list) {
            val pid = (c[0] as? String)?.trim().orEmpty()
            val rawName = (c[17] as? String)?.trim().orEmpty()
            @Suppress("UNCHECKED_CAST")
            val streamInfo = c[4] as? Map<Int, Any?>
            val streamId = (streamInfo?.get(0) as? String)?.trim().orEmpty()
            val encrypt = (streamInfo?.get(8) as? Number)?.toInt() ?: 0
            if (pid.isBlank() || !pid.all { it.isDigit() } || rawName.isBlank() || !streamId.matches(Regex("^\\d{10}$"))) {
                continue
            }
            // 仅露出明文可播频道（过滤 ChinaDRM 加密频道）
            if (encrypt != 0) continue
            val logo = extractPoster(c[2]) ?: (c[23] as? String)?.takeIf { it.startsWith("http") }
            val prog = extractCurrentProgram(c[16])
            out += YspChannel(
                pid = pid,
                streamId = streamId,
                name = formatChannelName(rawName),
                rawName = rawName,
                group = group,
                logo = logo,
                currentProgram = prog,
                encrypt = encrypt,
            )
        }
    }

    private fun extractPoster(node: Any?, depth: Int = 0): String? {
        if (node == null || depth > 5) return null
        if (node is String) return node.takeIf { it.startsWith("http://") || it.startsWith("https://") }
        if (node is Map<*, *>) {
            for (v in node.values) {
                val found = extractPoster(v, depth + 1)
                if (found != null) return found
            }
        } else if (node is List<*>) {
            for (v in node) {
                val found = extractPoster(v, depth + 1)
                if (found != null) return found
            }
        }
        return null
    }

    private fun extractCurrentProgram(node: Any?): String {
        @Suppress("UNCHECKED_CAST")
        val first = when (node) {
            is List<*> -> node.firstOrNull() as? Map<Int, Any?>
            is Map<*, *> -> node as? Map<Int, Any?>
            else -> null
        } ?: return ""
        @Suppress("UNCHECKED_CAST")
        val titleInfo = first[1] as? Map<Int, Any?>
        return (titleInfo?.get(0) as? String)?.trim().orEmpty()
    }

    internal fun formatChannelName(name: String): String {
        val m = Regex("""^CCTV[- ]?(\d+)(\+)?$""", RegexOption.IGNORE_CASE).matchEntire(name.trim())
            ?: return name.trim()
        val num = m.groupValues[1].toIntOrNull()
        val plus = m.groupValues[2].isNotEmpty()
        val suffix = if (plus) "体育赛事" else CCTV_NAMES[num].orEmpty()
        return if (suffix.isNotEmpty()) "${name.trim()} $suffix" else name.trim()
    }

    private class JceWriter {
        private val out = ByteArrayOutputStream(256)

        private fun head(type: Int, tag: Int) {
            if (tag < 15) {
                out.write((tag shl 4) or type)
            } else {
                out.write(0xf0 or type)
                out.write(tag)
            }
        }

        fun intVal(v: Long, tag: Int) {
            if (v == 0L) {
                head(12, tag)
                return
            }
            when {
                v in Byte.MIN_VALUE..Byte.MAX_VALUE -> {
                    head(0, tag)
                    out.write(v.toInt() and 0xff)
                }
                v in Short.MIN_VALUE..Short.MAX_VALUE -> {
                    head(1, tag)
                    out.write(((v shr 8) and 0xff).toInt())
                    out.write((v and 0xff).toInt())
                }
                v in Int.MIN_VALUE..Int.MAX_VALUE -> {
                    head(2, tag)
                    for (shift in 24 downTo 0 step 8) out.write(((v shr shift) and 0xff).toInt())
                }
                else -> {
                    head(3, tag)
                    for (shift in 56 downTo 0 step 8) out.write(((v shr shift) and 0xff).toInt())
                }
            }
        }

        fun str(v: String, tag: Int) {
            val b = v.toByteArray(Charsets.UTF_8)
            if (b.size < 256) {
                head(6, tag)
                out.write(b.size)
            } else {
                head(7, tag)
                out.write(u32(b.size.toLong()))
            }
            out.write(b)
        }

        fun blob(b: ByteArray, tag: Int) {
            head(13, tag)
            head(0, 0)
            intVal(b.size.toLong(), 0)
            out.write(b)
        }

        fun struct(tag: Int, fn: (JceWriter) -> Unit) {
            head(10, tag)
            fn(this)
            head(11, 0)
        }

        fun toBytes(): ByteArray = out.toByteArray()
    }

    private class JceReader(private val buf: ByteArray) {
        private var pos = 0
        private var count = 0

        private fun take(n: Int): ByteArray {
            if (n < 0 || pos + n > buf.size) throw IllegalStateException("JCE 数据截断")
            val res = buf.copyOfRange(pos, pos + n)
            pos += n
            return res
        }

        private fun takeByte(): Int {
            if (pos >= buf.size) throw IllegalStateException("JCE 数据截断")
            return buf[pos++].toInt() and 0xff
        }

        private fun readField(depth: Int = 0): Pair<Int?, Any?> {
            if (depth > 64 || ++count > 300_000) throw IllegalStateException("JCE 字段超限")
            val h = takeByte()
            var tag = h ushr 4
            val type = h and 0x0f
            if (tag == 15) tag = takeByte()
            val value: Any? = when (type) {
                0 -> take(1)[0].toLong()
                1 -> ByteBuffer.wrap(take(2)).short.toLong()
                2 -> ByteBuffer.wrap(take(4)).int.toLong()
                3 -> ByteBuffer.wrap(take(8)).long
                4 -> ByteBuffer.wrap(take(4)).float.toDouble()
                5 -> ByteBuffer.wrap(take(8)).double
                6 -> String(take(takeByte()), Charsets.UTF_8)
                7 -> String(take(readU32(take(4), 0).toInt()), Charsets.UTF_8)
                8 -> {
                    val n = (readField(depth + 1).second as Number).toInt()
                    if (n < 0 || n > 100_000) throw IllegalStateException("JCE Map 长度异常: $n")
                    val map = LinkedHashMap<String, Any?>(n)
                    repeat(n) {
                        val k = readField(depth + 1).second.toString()
                        map[k] = readField(depth + 1).second
                    }
                    map
                }
                9 -> {
                    val n = (readField(depth + 1).second as Number).toInt()
                    if (n < 0 || n > 100_000) throw IllegalStateException("JCE List 长度异常: $n")
                    val list = ArrayList<Any?>(n)
                    repeat(n) { list.add(readField(depth + 1).second) }
                    list
                }
                10 -> {
                    val obj = LinkedHashMap<Int, Any?>()
                    while (true) {
                        val (k, v) = readField(depth + 1)
                        if (k == null) break
                        obj[k] = v
                    }
                    obj
                }
                11 -> return null to null
                12 -> 0L
                13 -> {
                    if (takeByte() != 0) throw IllegalStateException("JCE SimpleList 元素类型异常")
                    val len = (readField(depth + 1).second as Number).toInt()
                    take(len)
                }
                else -> throw IllegalStateException("未知 JCE 类型: $type")
            }
            return tag to value
        }

        fun readObject(): Map<Int, Any?> {
            val map = LinkedHashMap<Int, Any?>()
            while (pos < buf.size) {
                val (k, v) = readField(0)
                if (k == null) break
                map[k] = v
            }
            return map
        }
    }

    // ───────────────────── 字节与编码工具（100% 兼容 Android 6 / JVM）─────────────────────

    private fun parseJsonp(raw: String): JSONObject {
        var s = raw.trim()
            .replace(Regex("""^QZOutputJson\s*=\s*"""), "")
            .removeSuffix(";")
            .trim()
        if (s.startsWith("(") && s.endsWith(")")) s = s.substring(1, s.length - 1).trim()
        return JSONObject(s)
    }

    private fun secureRandomBytes(n: Int): ByteArray = ByteArray(n).also { rng.nextBytes(it) }

    private fun hashHex(alg: String, bytes: ByteArray): String =
        MessageDigest.getInstance(alg).digest(bytes).toHexLower()

    private fun gzipCompress(data: ByteArray): ByteArray {
        val out = ByteArrayOutputStream(data.size)
        GZIPOutputStream(out).use { it.write(data) }
        return out.toByteArray()
    }

    private fun gzipDecompress(data: ByteArray): ByteArray =
        GZIPInputStream(ByteArrayInputStream(data)).use { it.readBytes() }

    private fun lp(b: ByteArray): ByteArray =
        concat(byteArrayOf(((b.size ushr 8) and 0xff).toByte(), (b.size and 0xff).toByte()), b)

    private fun u32(v: Long): ByteArray = byteArrayOf(
        ((v ushr 24) and 0xff).toByte(),
        ((v ushr 16) and 0xff).toByte(),
        ((v ushr 8) and 0xff).toByte(),
        (v and 0xff).toByte(),
    )

    private fun u64(v: Long): ByteArray = concat(u32(v ushr 32), u32(v and 0xffffffffL))

    private fun readU32(b: ByteArray, off: Int): Long =
        (((b[off].toLong() and 0xff) shl 24) or
            ((b[off + 1].toLong() and 0xff) shl 16) or
            ((b[off + 2].toLong() and 0xff) shl 8) or
            (b[off + 3].toLong() and 0xff))

    private fun concat(vararg parts: ByteArray): ByteArray {
        val total = parts.sumOf { it.size }
        val out = ByteArray(total)
        var at = 0
        for (p in parts) {
            p.copyInto(out, at)
            at += p.size
        }
        return out
    }

    private fun unhex(s: String): ByteArray {
        val len = s.length / 2
        return ByteArray(len) { i -> s.substring(i * 2, i * 2 + 2).toInt(16).toByte() }
    }

    private fun ByteArray.toHexLower(): String {
        val chars = "0123456789abcdef"
        val sb = StringBuilder(size * 2)
        for (b in this) {
            val v = b.toInt() and 0xff
            sb.append(chars[v ushr 4]).append(chars[v and 0x0f])
        }
        return sb.toString()
    }

    private fun ByteArray.toHexUpper(): String = toHexLower().uppercase()

    /** 纯 Kotlin 标准 Base64 编解码（不依赖 java.util.Base64，确保 Android 6 API 23 完美运行）。 */
    internal fun stdBase64Encode(data: ByteArray): String {
        val sb = StringBuilder((data.size + 2) / 3 * 4)
        var i = 0
        while (i < data.size) {
            val b0 = data[i++].toInt() and 0xff
            val b1 = if (i < data.size) data[i++].toInt() and 0xff else -1
            val b2 = if (i < data.size) data[i++].toInt() and 0xff else -1
            sb.append(STD_B64_ALPHABET[b0 ushr 2])
            sb.append(STD_B64_ALPHABET[((b0 and 0x03) shl 4) or (if (b1 >= 0) b1 ushr 4 else 0)])
            sb.append(if (b1 >= 0) STD_B64_ALPHABET[((b1 and 0x0f) shl 2) or (if (b2 >= 0) b2 ushr 6 else 0)] else '=')
            sb.append(if (b2 >= 0) STD_B64_ALPHABET[b2 and 0x3f] else '=')
        }
        return sb.toString()
    }

    internal fun stdBase64Decode(s: String): ByteArray {
        val clean = s.trim()
        val rev = IntArray(128) { -1 }
        for (idx in STD_B64_ALPHABET.indices) rev[STD_B64_ALPHABET[idx].code] = idx
        val out = ByteArrayOutputStream(clean.length * 3 / 4)
        var acc = 0
        var bits = 0
        for (ch in clean) {
            if (ch == '=') break
            val code = ch.code
            if (code >= 128) continue
            val v = rev[code]
            if (v < 0) continue
            acc = (acc shl 6) or v
            bits += 6
            if (bits >= 8) {
                bits -= 8
                out.write((acc ushr bits) and 0xff)
            }
        }
        return out.toByteArray()
    }

    internal fun customBase64Decode(s: String): ByteArray {
        val mapped = StringBuilder(s.length)
        for (ch in s) {
            if (ch == '=') {
                mapped.append('=')
            } else {
                val idx = CUSTOM_B64_ALPHABET.indexOf(ch)
                if (idx >= 0) mapped.append(STD_B64_ALPHABET[idx])
            }
        }
        return stdBase64Decode(mapped.toString())
    }
}
