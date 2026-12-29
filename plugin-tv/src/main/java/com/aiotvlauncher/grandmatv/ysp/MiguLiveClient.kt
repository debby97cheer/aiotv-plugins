package com.aiotvlauncher.grandmatv.ysp

import okhttp3.Request
import org.json.JSONObject
import java.net.URI
import java.security.MessageDigest
import java.security.SecureRandom
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * 咪咕视频官方免登录 720P H.264 直播通道（零 WebView / 零 DRM / 兼容 Android 5.0+）。
 *
 * 专门用于无缝补齐央视频原生端开启 ChinaDRM（encrypt=2, iretcode=57）导致普通电视无法播放的
 * CCTV11 戏曲、CCTV12 社会与法、CCTV14 少儿、CCTV15 音乐、CCTV17 农业农村等央视主力频道。
 */
object MiguLiveClient {

    private const val APP_VERSION = "2600034600"
    private const val CHANNEL_ID = "2600034600-99000-201600010010028"
    private const val SD_APP_VERSION = "2600037000"
    private const val SD_CHANNEL_ID = "2600037000-99000-200300220100002"
    private const val SD_SALT = "1230024"
    private const val SD_SUFFIX = "3ce941cc3cbc40528bfd1c64f9fdf6c0migu0123"
    private const val PLAY_URL = "https://play.miguvideo.com/playurl/v1/play/playurl"
    private const val API_V2 = "https://program-sc.miguvideo.com/live/v2/"
    private const val ROOT_VOMS_ID = "1ff892f2b5ab4a79be6e25b69d2f5d05"
    private const val UA = "okhttp/4.12.0"
    private const val SCRIPT_UA =
        "Mozilla/5.0 (Linux; Android 11; Pixel 5) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36"
    private const val DD_KEYS = "cdabyzwxkl"
    private const val PID_PREFIX = "migu:"
    private const val DIR_CACHE_TTL_MS = 10 * 60_000L
    internal const val MIGU_STREAM_MARKER = "X-Grandma-Migu-Stream"

    @Volatile
    private var dynamicDirAtMs: Long = 0L

    @Volatile
    private var dynamicNameToPid: Map<String, String> = emptyMap()

    private val rng = SecureRandom()
    private val clientId: String by lazy {
        md5("${System.currentTimeMillis()}_${rng.nextInt(1_000_000)}")
    }

    /** 央视频原生端因 ChinaDRM 缺失的央视主力频道补充清单（全实测 720P H.264 明文可播）。 */
    val cctvSupplements: List<YangshipinNativeClient.YspChannel> = listOf(
        YangshipinNativeClient.YspChannel(
            pid = "${PID_PREFIX}667987558",
            streamId = "667987558",
            name = "CCTV11 戏曲",
            rawName = "CCTV11",
            group = "CCTV",
            logo = null,
        ),
        YangshipinNativeClient.YspChannel(
            pid = "${PID_PREFIX}673168185",
            streamId = "673168185",
            name = "CCTV12 社会与法",
            rawName = "CCTV12",
            group = "CCTV",
            logo = null,
        ),
        YangshipinNativeClient.YspChannel(
            pid = "${PID_PREFIX}624878440",
            streamId = "624878440",
            name = "CCTV14 少儿",
            rawName = "CCTV14",
            group = "CCTV",
            logo = null,
        ),
        YangshipinNativeClient.YspChannel(
            pid = "${PID_PREFIX}673168223",
            streamId = "673168223",
            name = "CCTV15 音乐",
            rawName = "CCTV15",
            group = "CCTV",
            logo = null,
        ),
        YangshipinNativeClient.YspChannel(
            pid = "${PID_PREFIX}673168256",
            streamId = "673168256",
            name = "CCTV17 农业农村",
            rawName = "CCTV17",
            group = "CCTV",
            logo = null,
        ),
    )

    fun isMiguPid(pid: String): Boolean = pid.startsWith(PID_PREFIX)

    fun isMiguStream(state: YangshipinNativeClient.YspStreamState): Boolean =
        state.headers[MIGU_STREAM_MARKER] == "1"

    /**
     * 移植自 `咪咕直播.webox.js` 的动态目录同步：
     * 实时拉取咪咕官方 `tv-data` 频道列表（含央视及各主要卫视分组），建立「标准台名 → 最新 pID」映射，
     * 缓存 10 分钟，避免写死 pID 失效，同时供央视频原生台异常时按台名做冗余兜底。
     */
    internal fun lookupDynamicPid(channelName: String): String? {
        val key = normalizeChannelKey(channelName)
        if (key.isEmpty()) return null
        val now = System.currentTimeMillis()
        var table = dynamicNameToPid
        if (table.isEmpty() || now - dynamicDirAtMs >= DIR_CACHE_TTL_MS) {
            table = fetchDynamicDirectory().ifEmpty { table }
            if (table.isNotEmpty()) {
                dynamicNameToPid = table
                dynamicDirAtMs = now
            }
        }
        return table[key]
    }

    private fun fetchDynamicDirectory(): Map<String, String> {
        val map = LinkedHashMap<String, String>()
        val client = YangshipinNativeClient.httpClient().newBuilder()
            .connectTimeout(3, java.util.concurrent.TimeUnit.SECONDS)
            .readTimeout(4, java.util.concurrent.TimeUnit.SECONDS)
            .callTimeout(6, java.util.concurrent.TimeUnit.SECONDS)
            .build()
        fun parseRows(arr: org.json.JSONArray?) {
            if (arr == null) return
            for (i in 0 until arr.length()) {
                val row = arr.optJSONObject(i) ?: continue
                val pid = row.optString("pID").trim()
                val name = row.optString("name").trim()
                if (!Regex("""^\d{6,24}$""").matches(pid) || name.isEmpty()) continue
                val key = normalizeChannelKey(name)
                if (key.isNotEmpty() && !map.containsKey(key)) {
                    map[key] = pid
                }
            }
        }
        val rootJson = runCatching {
            val req = Request.Builder().url("${API_V2}tv-data/$ROOT_VOMS_ID")
                .header("User-Agent", SCRIPT_UA).get().build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) null else JSONObject(resp.body?.string().orEmpty())
            }
        }.getOrNull() ?: return map
        val body = rootJson.optJSONObject("body") ?: return map
        parseRows(body.optJSONArray("dataList"))
        val liveList = body.optJSONArray("liveList")
        if (liveList != null) {
            for (i in 0 until liveList.length()) {
                val g = liveList.optJSONObject(i) ?: continue
                val gName = g.optString("name").trim()
                val vomsId = g.optString("vomsID").trim()
                if (vomsId.isEmpty() || vomsId == ROOT_VOMS_ID) continue
                // 优先同步卫视与央视相关分组，避免拉太多冷门分组拖慢首播
                if (gName.contains("卫视") || gName.contains("央视")) {
                    val sub = runCatching {
                        val req = Request.Builder().url("${API_V2}tv-data/$vomsId")
                            .header("User-Agent", SCRIPT_UA).get().build()
                        client.newCall(req).execute().use { resp ->
                            if (!resp.isSuccessful) null else JSONObject(resp.body?.string().orEmpty())
                        }
                    }.getOrNull()
                    parseRows(sub?.optJSONObject("body")?.optJSONArray("dataList"))
                }
            }
        }
        return map
    }

    internal fun normalizeChannelKey(raw: String): String {
        val clean = raw.trim().uppercase(Locale.US)
            .replace(" ", "")
            .replace("-", "")
            .replace("_", "")
        val cctv = Regex("""^CCTV(\d+\+?)""").find(clean)
        if (cctv != null) return "CCTV${cctv.groupValues[1]}"
        return clean.replace("高清", "").replace("超清", "").replace("4K", "")
    }

    /** 供央视频原生频道取流失败时按频道名自动切咪咕直播脚本冗余兜底。 */
    fun resolveByChannelName(
        originalPid: String,
        channelName: String,
        requestedDef: String = "shd",
    ): YangshipinNativeClient.YspStreamState? {
        val miguContId = lookupDynamicPid(channelName) ?: return null
        return runCatching { resolveStream(originalPid, miguContId, requestedDef) }.getOrNull()
    }

    /**
     * 将咪咕补充的 CCTV11/12/14/15/17 无缝合入央视频目录：
     * - 仅补充央视频当前缺失的台（若未来央视频取消某台 ChinaDRM，则不重复插入）；
     * - 央视组按 CCTV1..CCTV17 自然台号排序，保证 CCTV11 戏曲与 CCTV12 社会与法紧跟 CCTV10。
     */
    fun mergeMissingCctv(yspChannels: List<YangshipinNativeClient.YspChannel>): List<YangshipinNativeClient.YspChannel> {
        val existingNums = HashSet<Int>()
        for (c in yspChannels) {
            if (c.group == "CCTV") {
                cctvSortNumber(c.rawName)?.let { existingNums.add(it) }
            }
        }
        val missing = cctvSupplements.filter { sup ->
            val num = cctvSortNumber(sup.rawName)
            num == null || num !in existingNums
        }
        if (missing.isEmpty()) return yspChannels

        val cctvList = ArrayList<YangshipinNativeClient.YspChannel>()
        val otherList = ArrayList<YangshipinNativeClient.YspChannel>()
        for (c in yspChannels) {
            if (c.group == "CCTV") cctvList.add(c) else otherList.add(c)
        }
        cctvList.addAll(missing)
        cctvList.sortWith(compareBy<YangshipinNativeClient.YspChannel> { cctvOrderKey(it.rawName) })
        return cctvList + otherList
    }

    private fun cctvSortNumber(rawName: String): Int? {
        val m = Regex("""^CCTV[- ]?(\d+)(\+)?$""", RegexOption.IGNORE_CASE).matchEntire(rawName.trim())
            ?: return null
        if (m.groupValues[2].isNotEmpty()) return null // CCTV5+ 单独排在 CCTV5 之后
        return m.groupValues[1].toIntOrNull()
    }

    private fun cctvOrderKey(rawName: String): Int {
        val t = rawName.trim()
        val m = Regex("""^CCTV[- ]?(\d+)(\+)?$""", RegexOption.IGNORE_CASE).matchEntire(t)
        if (m != null) {
            val n = m.groupValues[1].toIntOrNull() ?: 99
            val plus = if (m.groupValues[2].isNotEmpty()) 1 else 0
            return n * 10 + plus
        }
        return 1000
    }

    /**
     * 三层冗余取流：
     * 1. 通道 A（咪咕直播 WeBox 脚本协议：动态 pID + 真实浏览器 UA + 游客高清 2600034600 / 独立标清 2600037000 双档）；
     * 2. 通道 B（原有 MiguLiveClient 经典协议保留兜底）；
     * 3. 通道 C（原有 MiguFallbackPool 多路国内 IPv4 兜底池并发竞速）。
     */
    fun resolveStream(
        pid: String,
        streamId: String,
        requestedDef: String = "shd",
    ): YangshipinNativeClient.YspStreamState {
        val fallbackContId = streamId.trim().ifBlank { pid.removePrefix(PID_PREFIX) }
        val rawName = cctvSupplements.firstOrNull { it.pid == pid || it.streamId == fallbackContId }?.rawName.orEmpty()
        // 若动态目录查到该台最新 pID，优先加入候选清单，同时保留写死的经典 pID 作冗余
        val dynamicContId = if (rawName.isNotBlank()) runCatching { lookupDynamicPid(rawName) }.getOrNull() else null
        val contIds = listOfNotNull(dynamicContId, fallbackContId).distinct()
        val rates = when (requestedDef.lowercase()) {
            "hd" -> listOf(2, 3)
            else -> listOf(3, 2)
        }
        var lastErr: Throwable? = null
        // 通道 A：咪咕直播脚本协议（优先高清 rate=3，失败切脚本专用 2600037000 标清通道 rate=2）
        for (cid in contIds) {
            for (rate in rates) {
                try {
                    return resolveViaScriptProtocol(pid, cid, requestedDef, rate)
                } catch (e: Throwable) {
                    lastErr = e
                }
            }
        }
        // 通道 B：保留原有 MiguLiveClient 经典通道冗余兜底
        for (rate in rates) {
            try {
                return resolveOnce(pid, fallbackContId, requestedDef, rate)
            } catch (e: Throwable) {
                lastErr = e
            }
        }
        // 通道 C：咪咕官方两套协议均失效时，无缝切换至多路国内 IPv4 兜底源
        if (rawName.isNotBlank()) {
            MiguFallbackPool.resolveFallback(pid, fallbackContId, rawName, requestedDef)?.let { return it }
        }
        throw IllegalStateException("直播取流失败：${lastErr?.message ?: "网络异常"}")
    }

    /** 通道 A：完整移植 `咪咕直播.webox.js` 协议（含 rate=3 游客高清与 rate=2 2600037000 专用标清双档）。 */
    private fun resolveViaScriptProtocol(
        pid: String,
        contId: String,
        requestedDef: String,
        rateType: Int,
    ): YangshipinNativeClient.YspStreamState {
        val guest = rateType >= 3
        val ts = System.currentTimeMillis().toString()
        val version = if (guest) APP_VERSION else SD_APP_VERSION
        val channelHeader = if (guest) CHANNEL_ID else SD_CHANNEL_ID
        val salt = if (guest) String.format(Locale.US, "%06d25", rng.nextInt(1_000_000)) else SD_SALT
        val suffix = if (guest) {
            "2cac4f2c6c3346a5b34e085725ef7e33migu" + salt.substring(0, 4)
        } else {
            SD_SUFFIX
        }
        val sign = md5(md5(ts + contId + version.substring(0, 8)) + suffix)
        val reqUrl = "$PLAY_URL?sign=$sign&rateType=$rateType&contId=$contId&timestamp=$ts&salt=$salt&flvEnable=true&super4k=true"
        val rb = Request.Builder()
            .url(reqUrl)
            .header("User-Agent", SCRIPT_UA)
            .header("AppVersion", version)
            .header("TerminalId", "android")
            .header("X-UP-CLIENT-CHANNEL-ID", channelHeader)
        if (guest) {
            rb.header("ClientId", md5("webox-migu-$ts"))
        }
        val miguClient = YangshipinNativeClient.httpClient().newBuilder()
            .connectTimeout(3, java.util.concurrent.TimeUnit.SECONDS)
            .readTimeout(4, java.util.concurrent.TimeUnit.SECONDS)
            .callTimeout(5, java.util.concurrent.TimeUnit.SECONDS)
            .build()
        val bodyText = miguClient.newCall(rb.get().build()).execute().use { resp ->
            if (!resp.isSuccessful) throw IllegalStateException("咪咕脚本接口 HTTP ${resp.code}")
            resp.body?.string().orEmpty()
        }
        val root = JSONObject(bodyText)
        val body = root.optJSONObject("body")
        val urlInfo = body?.optJSONObject("urlInfo")
        val rawUrl = urlInfo?.optString("url").orEmpty().trim()
        if (!rawUrl.startsWith("http", ignoreCase = true)) {
            val rid = root.optString("rid").ifBlank { root.optString("code") }
            throw IllegalStateException("咪咕脚本未返回流地址($rid)")
        }
        val actualContId = body?.optJSONObject("content")?.optString("contId")?.ifBlank { contId } ?: contId
        val signedUrl = signMiguUrl(rawUrl, actualContId, guest = guest)
        val actualRateType = urlInfo?.optString("rateType")?.toIntOrNull() ?: rateType
        val actualDef = if (actualRateType >= 3) "shd" else "hd"
        val rateLabel = urlInfo?.optString("rateDesc")?.trim()?.ifBlank {
            if (actualRateType >= 3) "高清" else "标清"
        } ?: if (actualRateType >= 3) "高清" else "标清"
        val now = System.currentTimeMillis()
        return YangshipinNativeClient.YspStreamState(
            pid = pid,
            streamId = actualContId,
            requestedDef = requestedDef,
            actualDef = actualDef,
            rateLabel = "咪咕·$rateLabel",
            urls = listOf(signedUrl),
            headers = mapOf("User-Agent" to SCRIPT_UA, MIGU_STREAM_MARKER to "1"),
            createdAtMs = now,
            renewAtMs = now + 15 * 60_000L,
        )
    }

    private fun resolveOnce(
        pid: String,
        contId: String,
        requestedDef: String,
        rateType: Int,
    ): YangshipinNativeClient.YspStreamState {
        val ts = System.currentTimeMillis().toString()
        val salt = String.format(Locale.US, "%06d25", rng.nextInt(1_000_000))
        val sign = buildPlaySign(ts, contId, salt)
        // 不传 h265N=true，强制下发 H.264 编码以确保 Android 5.1 老电视 100% 硬件解码流畅播放
        val reqUrl = "$PLAY_URL?sign=$sign&rateType=$rateType&contId=$contId&timestamp=$ts&salt=$salt&flvEnable=true"
        // 注意：刻意不附带 appCode 请求头（附带会触发 401 BLACK_APP_OR_TERMINAL）
        val req = Request.Builder()
            .url(reqUrl)
            .header("AppVersion", APP_VERSION)
            .header("TerminalId", "android")
            .header("X-UP-CLIENT-CHANNEL-ID", CHANNEL_ID)
            .header("ClientId", clientId)
            .header("User-Agent", UA)
            .get()
            .build()

        val miguClient = YangshipinNativeClient.httpClient().newBuilder()
            .connectTimeout(3, java.util.concurrent.TimeUnit.SECONDS)
            .readTimeout(4, java.util.concurrent.TimeUnit.SECONDS)
            .callTimeout(5, java.util.concurrent.TimeUnit.SECONDS)
            .build()
        val bodyText = miguClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw IllegalStateException("咪咕接口 HTTP ${resp.code}")
            resp.body?.string().orEmpty()
        }
        val root = JSONObject(bodyText)
        val body = root.optJSONObject("body")
        val urlInfo = body?.optJSONObject("urlInfo")
        val rawUrl = urlInfo?.optString("url").orEmpty().trim()
        if (!rawUrl.startsWith("http", ignoreCase = true)) {
            val rid = root.optString("rid").ifBlank { root.optString("code") }
            throw IllegalStateException("咪咕未返回流地址($rid)")
        }
        val actualContId = body?.optJSONObject("content")?.optString("contId")?.ifBlank { contId } ?: contId
        val signedUrl = signMiguUrl(rawUrl, actualContId)
        val actualRateType = urlInfo?.optString("rateType")?.toIntOrNull() ?: rateType
        val actualDef = if (actualRateType >= 3) "shd" else "hd"
        val rateLabel = urlInfo?.optString("rateDesc")?.trim()?.ifBlank {
            if (actualRateType >= 3) "720P 高清" else "540P 标清"
        } ?: if (actualRateType >= 3) "720P 高清" else "540P 标清"
        val now = System.currentTimeMillis()
        return YangshipinNativeClient.YspStreamState(
            pid = pid,
            streamId = actualContId,
            requestedDef = requestedDef,
            actualDef = actualDef,
            rateLabel = rateLabel,
            urls = listOf(signedUrl),
            headers = mapOf("User-Agent" to UA, MIGU_STREAM_MARKER to "1"),
            createdAtMs = now,
            // 咪咕签发链有效期短于央视频，每 15 分钟自动无感续签新链接
            renewAtMs = now + 15 * 60_000L,
        )
    }

    /**
     * 拉取咪咕最终可播 Media M3U8 清单：
     * 咪咕 GSLB 返回的是单轨道 Master Playlist（含 1 条子 `01.m3u8`），这里直接展开一级，
     * 交给 [YangshipinLiveProxy] 统一重写 TS 分片代理，实现与央视频一致的断线重试与无缝续租。
     */
    fun fetchManifest(state: YangshipinNativeClient.YspStreamState): YangshipinNativeClient.YspManifest {
        val url = state.urls.firstOrNull() ?: throw IllegalStateException("咪咕流地址为空")
        val first = try {
            httpGetM3u8(url, state.headers)
        } catch (e: Throwable) {
            // 咪咕签发清单阶段失效（如 661 ddCalcu 变动）时，也立刻自动切换多路 IPv4 兜底
            if (state.rateLabel != "备用线路") {
                val rawName = cctvSupplements.firstOrNull { it.pid == state.pid || it.streamId == state.streamId }?.rawName.orEmpty()
                val alt = if (rawName.isNotBlank()) {
                    MiguFallbackPool.resolveFallback(state.pid, state.streamId, rawName, state.requestedDef)
                } else null
                if (alt != null && !MiguFallbackPool.isDirectStream(alt)) {
                    val altUrl = alt.urls.firstOrNull()
                    if (altUrl != null) return httpGetM3u8(altUrl, alt.headers)
                }
            }
            throw e
        }
        val lines = first.manifest.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
        val isMaster = lines.any { it.startsWith("#EXT-X-STREAM-INF", ignoreCase = true) }
        if (!isMaster) return first

        val subRef = lines.firstOrNull { !it.startsWith("#") }
            ?: throw IllegalStateException("咪咕主清单缺少子轨道")
        val subUrl = resolveUrl(first.baseUrl, subRef)
        return httpGetM3u8(subUrl, state.headers)
    }

    /** 供本地代理直接拉取已展开的咪咕子 `01.m3u8` 清单（跳过 GSLB Master 二次跳转）。 */
    internal fun fetchDirectSubManifest(
        subUrl: String,
        headers: Map<String, String>,
    ): YangshipinNativeClient.YspManifest = httpGetM3u8(subUrl, headers)

    private fun httpGetM3u8(url: String, headers: Map<String, String>): YangshipinNativeClient.YspManifest {
        val rb = Request.Builder().url(url).get()
        headers.forEach { (k, v) -> rb.header(k, v) }
        val m3uClient = YangshipinNativeClient.httpClient().newBuilder()
            .connectTimeout(3, java.util.concurrent.TimeUnit.SECONDS)
            .readTimeout(5, java.util.concurrent.TimeUnit.SECONDS)
            .callTimeout(6, java.util.concurrent.TimeUnit.SECONDS)
            .build()
        m3uClient.newCall(rb.build()).execute().use { resp ->
            if (!resp.isSuccessful) throw IllegalStateException("咪咕清单 HTTP ${resp.code}")
            val text = resp.body?.string().orEmpty()
            if (!text.trimStart().startsWith("#EXTM3U")) {
                throw IllegalStateException("咪咕响应非 M3U8 清单")
            }
            return YangshipinNativeClient.YspManifest(
                manifest = text,
                baseUrl = resp.request.url.toString(),
            )
        }
    }

    internal fun buildPlaySign(timestamp: String, contId: String, salt: String): String {
        val inner = md5(timestamp + contId + APP_VERSION.substring(0, 8))
        val suffix = "2cac4f2c6c3346a5b34e085725ef7e33migu" + salt.substring(0, 4)
        return md5(inner + suffix)
    }

    internal fun signMiguUrl(
        rawUrl: String,
        programId: String,
        ymd: String = todayYmdCst(),
        guest: Boolean = true,
    ): String {
        if (rawUrl.contains("ddCalcu=")) return rawUrl
        val idx = rawUrl.indexOf("puData=")
        if (idx < 0) return rawUrl
        val puData = rawUrl.substring(idx + 7).substringBefore('&')
        if (puData.isEmpty()) return rawUrl
        val ddCalcu = buildDdCalcu720p(puData, programId, ymd, guest)
        return "$rawUrl&ddCalcu=$ddCalcu&sv=10004&ct=android"
    }

    internal fun buildDdCalcu720p(
        puData: String,
        programId: String,
        ymd: String,
        guest: Boolean = true,
    ): String {
        val dateDigit = ymd.getOrNull(if (guest) 2 else 0)?.digitToIntOrNull() ?: 0
        val progDigit = programId.getOrNull(6)?.digitToIntOrNull() ?: 0
        val sb = StringBuilder(puData.length + 4)
        val half = puData.length / 2
        for (i in 0 until half) {
            sb.append(puData[puData.length - i - 1])
            sb.append(puData[i])
            when (i) {
                1 -> sb.append('v')
                2 -> sb.append(DD_KEYS[dateDigit % DD_KEYS.length])
                3 -> sb.append(DD_KEYS[progDigit % DD_KEYS.length])
                4 -> sb.append('a')
            }
        }
        return sb.toString()
    }

    private fun todayYmdCst(): String {
        val fmt = SimpleDateFormat("yyyyMMdd", Locale.US)
        fmt.timeZone = TimeZone.getTimeZone("GMT+8")
        return fmt.format(Date())
    }

    private fun resolveUrl(base: String, ref: String): String {
        if (ref.startsWith("http://", true) || ref.startsWith("https://", true)) return ref
        return runCatching { URI(base).resolve(ref).toString() }.getOrDefault(ref)
    }

    private fun md5(text: String): String {
        val bytes = MessageDigest.getInstance("MD5").digest(text.toByteArray(Charsets.UTF_8))
        val chars = "0123456789abcdef"
        val sb = StringBuilder(bytes.size * 2)
        for (b in bytes) {
            val v = b.toInt() and 0xff
            sb.append(chars[v ushr 4]).append(chars[v and 0x0f])
        }
        return sb.toString()
    }
}
