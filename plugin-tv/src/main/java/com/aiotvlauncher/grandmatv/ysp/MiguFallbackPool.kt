package com.aiotvlauncher.grandmatv.ysp

import okhttp3.Request
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * CCTV11 / 12 / 14 / 15 / 17 专用多路自动兜底池（仅在咪咕原生 720P/540P 接口失效时按需激活）。
 *
 * 严格与央视频原生频道隔离，绝不影响央视频 46 个原生台的任何逻辑。
 * 当咪咕原生返回 401/风控/断流时，按顺序从高频自动维护的多镜像公开 IPv4 源拉取对应频道候选链接，
 * 逐条做真实探活（支持 HLS M3U8 清单与直连 HTTP/MPEG-TS 流），命中即秒切顶上并缓存 20 分钟。
 */
object MiguFallbackPool {

    private const val CACHE_TTL_MS = 20 * 60_000L
    private const val UA = "okhttp/4.12.0"

    /** 按优先级排列的多路国内可直连兜底清单（每组支持多镜像回退）。 */
    private val FEED_GROUPS: List<Pair<String, List<String>>> = listOf(
        "咪咕云端镜像" to listOf(
            "https://gcore.jsdelivr.net/gh/ioptu/migu-video@main/cctv.migu.m3u",
            "https://gh-proxy.com/https://raw.githubusercontent.com/ioptu/migu-video/main/cctv.migu.m3u",
            "https://gh-proxy.org/https://raw.githubusercontent.com/ioptu/migu-video/main/cctv.migu.m3u",
        ),
        "IPTV-IPv4-A" to listOf(
            "https://gh-proxy.com/https://raw.githubusercontent.com/Guovin/iptv-api/gd/output/ipv4/result.m3u",
            "https://gh-proxy.org/https://raw.githubusercontent.com/Guovin/iptv-api/gd/output/ipv4/result.m3u",
            "https://gcore.jsdelivr.net/gh/Guovin/iptv-api@gd/output/ipv4/result.m3u",
        ),
        "IPTV-IPv4-B" to listOf(
            "https://gh-proxy.com/https://raw.githubusercontent.com/suxuang/myIPTV/refs/heads/main/ipv4.m3u",
            "https://gh-proxy.org/https://raw.githubusercontent.com/suxuang/myIPTV/refs/heads/main/ipv4.m3u",
        ),
        "IPTV-IPv4-C" to listOf(
            "https://gh-proxy.com/https://raw.githubusercontent.com/BurningC4/Chinese-IPTV/master/TV-IPV4.m3u",
            "https://gh-proxy.org/https://raw.githubusercontent.com/BurningC4/Chinese-IPTV/master/TV-IPV4.m3u",
            "https://live.zbds.top/tv/iptv4.txt",
        ),
    )

    private data class CachedPool(
        val fetchedAtMs: Long,
        val byChannelKey: Map<String, List<Pair<String, String>>>, // channelKey("CCTV11") -> list of (sourceTag, url)
    )

    @Volatile
    private var poolCache: CachedPool? = null
    private val lastGoodUrl = ConcurrentHashMap<String, Pair<Long, ProbeResult>>()

    internal data class ProbeResult(
        val url: String,
        val isHls: Boolean,
        val sourceTag: String,
    )

    /**
     * 为指定咪咕补充频道解析一条真实探活通过的兜底流。
     * @param rawName 例如 `CCTV11` / `CCTV12` / `CCTV14` / `CCTV15` / `CCTV17`
     */
    fun resolveFallback(
        pid: String,
        streamId: String,
        rawName: String,
        requestedDef: String,
        bypassCache: Boolean = false,
    ): YangshipinNativeClient.YspStreamState? {
        val channelKey = normalizeCctvKey(rawName) ?: return null
        val now = System.currentTimeMillis()

        // 5 分钟内已验证可用的兜底节点直接秒返（不再同步探活阻塞切台），5–15 分钟内做一次快速复测
        if (!bypassCache) {
            lastGoodUrl[channelKey]?.let { (at, cached) ->
                val age = now - at
                if (age in 0L until 5 * 60_000L) {
                    return toStreamState(pid, streamId, requestedDef, cached, now)
                }
                if (age in 5 * 60_000L until 15 * 60_000L) {
                    val rechecked = probeCandidate(cached.url, cached.sourceTag)
                    if (rechecked != null) {
                        lastGoodUrl[channelKey] = now to rechecked
                        return toStreamState(pid, streamId, requestedDef, rechecked, now)
                    }
                }
            }
        } else {
            lastGoodUrl.remove(channelKey)
        }

        // 若本地已有缓存池，直接并发竞速探测前 8 条候选
        val existing = poolCache
        if (existing != null && now - existing.fetchedAtMs < CACHE_TTL_MS) {
            val cachedCandidates = existing.byChannelKey[channelKey].orEmpty()
            if (cachedCandidates.isNotEmpty()) {
                probeCandidatesParallel(cachedCandidates.take(8))?.let { hit ->
                    lastGoodUrl[channelKey] = now to hit
                    return toStreamState(pid, streamId, requestedDef, hit, now)
                }
            }
        }

        // 按组增量拉取：每拉完一组若命中该台候选立即并发竞速，找到即秒返，不傻等 4 组全拉完
        val merged = LinkedHashMap<String, MutableList<Pair<String, String>>>()
        val seenUrls = HashSet<String>()
        for ((tag, mirrors) in FEED_GROUPS) {
            val text = fetchFirstMirror(mirrors) ?: continue
            val parsed = parseFeedText(text)
            val batchForChannel = ArrayList<Pair<String, String>>()
            for ((k, urls) in parsed) {
                val bucket = merged.getOrPut(k) { ArrayList() }
                for (u in urls) {
                    if (seenUrls.add("$k|$u")) {
                        val pair = tag to u
                        bucket.add(pair)
                        if (k == channelKey) batchForChannel.add(pair)
                    }
                }
            }
            if (batchForChannel.isNotEmpty()) {
                val hit = probeCandidatesParallel(batchForChannel.take(8))
                if (hit != null) {
                    if (merged.isNotEmpty()) poolCache = CachedPool(now, merged)
                    lastGoodUrl[channelKey] = now to hit
                    return toStreamState(pid, streamId, requestedDef, hit, now)
                }
            }
        }
        if (merged.isNotEmpty()) {
            poolCache = CachedPool(now, merged)
        }
        return null
    }

    /** 并发竞速探测多条候选流：首个验证可播的节点立刻胜出返回，彻底消除串行超时等待。 */
    private fun probeCandidatesParallel(candidates: List<Pair<String, String>>): ProbeResult? {
        if (candidates.isEmpty()) return null
        if (candidates.size == 1) return probeCandidate(candidates[0].second, candidates[0].first)
        val winner = java.util.concurrent.atomic.AtomicReference<ProbeResult?>(null)
        val latch = java.util.concurrent.CountDownLatch(1)
        val remaining = java.util.concurrent.atomic.AtomicInteger(candidates.size)
        val pool = java.util.concurrent.Executors.newFixedThreadPool(minOf(4, candidates.size))
        try {
            for ((tag, url) in candidates) {
                pool.execute {
                    try {
                        if (winner.get() != null) return@execute
                        val ok = probeCandidate(url, tag)
                        if (ok != null && winner.compareAndSet(null, ok)) {
                            latch.countDown()
                        }
                    } finally {
                        if (remaining.decrementAndGet() == 0) latch.countDown()
                    }
                }
            }
            latch.await(4_500L, TimeUnit.MILLISECONDS)
            return winner.get()
        } finally {
            pool.shutdownNow()
        }
    }

    private fun toStreamState(
        pid: String,
        streamId: String,
        requestedDef: String,
        hit: ProbeResult,
        now: Long,
    ): YangshipinNativeClient.YspStreamState {
        val headers = LinkedHashMap<String, String>()
        headers["User-Agent"] = UA
        if (!hit.isHls) {
            // 标记为直连非 HLS 连续流（如 HTTP/TS），让本地代理直通交由 ExoPlayer 自动嗅探解码
            headers[DIRECT_STREAM_MARKER] = "1"
        }
        return YangshipinNativeClient.YspStreamState(
            pid = pid,
            streamId = streamId,
            requestedDef = requestedDef,
            actualDef = "shd",
            rateLabel = "备用线路",
            urls = listOf(hit.url),
            headers = headers,
            createdAtMs = now,
            renewAtMs = now + 20 * 60_000L,
        )
    }

    private fun collectCandidates(channelKey: String): List<Pair<String, String>> {
        val now = System.currentTimeMillis()
        val existing = poolCache
        if (existing != null && now - existing.fetchedAtMs < CACHE_TTL_MS) {
            return existing.byChannelKey[channelKey].orEmpty()
        }
        val merged = LinkedHashMap<String, MutableList<Pair<String, String>>>()
        val seenUrls = HashSet<String>()
        for ((tag, mirrors) in FEED_GROUPS) {
            val text = fetchFirstMirror(mirrors) ?: continue
            val parsed = parseFeedText(text)
            for ((k, urls) in parsed) {
                val bucket = merged.getOrPut(k) { ArrayList() }
                for (u in urls) {
                    if (seenUrls.add("$k|$u")) {
                        bucket.add(tag to u)
                    }
                }
            }
        }
        if (merged.isNotEmpty()) {
            poolCache = CachedPool(now, merged)
        }
        return merged[channelKey].orEmpty()
    }

    private fun fetchFirstMirror(mirrors: List<String>): String? {
        val client = YangshipinNativeClient.httpClient().newBuilder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(7, TimeUnit.SECONDS)
            .callTimeout(9, TimeUnit.SECONDS)
            .build()
        for (url in mirrors) {
            val text = runCatching {
                val req = Request.Builder().url(url).header("User-Agent", UA).get().build()
                client.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return@use null
                    val body = resp.body?.string().orEmpty()
                    if (body.length < 32) null else body
                }
            }.getOrNull()
            if (!text.isNullOrBlank()) return text
        }
        return null
    }

    /** 探测单条候选流是否真正可播（区分 HLS M3U8 清单与直连 MPEG-TS/FLV 流，拒绝 HTML/403/404/加密清单）。 */
    private fun probeCandidate(url: String, sourceTag: String): ProbeResult? {
        val probeClient = YangshipinNativeClient.httpClient().newBuilder()
            .connectTimeout(3, TimeUnit.SECONDS)
            .readTimeout(4, TimeUnit.SECONDS)
            .callTimeout(5, TimeUnit.SECONDS)
            .build()
        return runCatching {
            val req = Request.Builder()
                .url(url)
                .header("User-Agent", UA)
                .get()
                .build()
            probeClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use null
                val ct = resp.header("Content-Type").orEmpty().lowercase()
                if (ct.contains("text/html") || ct.contains("application/json")) return@use null
                val finalUrl = resp.request.url.toString()
                val looksM3u8 = ct.contains("mpegurl") || ct.contains("m3u8") ||
                    finalUrl.substringBefore('?').endsWith(".m3u8", ignoreCase = true)
                val stream = resp.body?.byteStream() ?: return@use null
                val buf = ByteArray(4096)
                val n = stream.read(buf)
                if (n <= 0) return@use null
                val headText = String(buf, 0, minOf(n, 2048), Charsets.UTF_8).trimStart()
                if (headText.startsWith("#EXTM3U")) {
                    // 拒绝带真实密钥的加密清单
                    val hasRealKey = headText.lineSequence().any { l ->
                        val t = l.trim()
                        t.startsWith("#EXT-X-KEY:", true) && !t.contains("METHOD=NONE", true)
                    }
                    if (hasRealKey) return@use null
                    return@use ProbeResult(url = finalUrl, isHls = true, sourceTag = sourceTag)
                }
                if (looksM3u8) return@use null
                // 非 M3U8 连续流：校验 MPEG-TS (0x47) 或 FLV ("FLV") 魔数或视频 Content-Type
                val isTs = buf[0] == 0x47.toByte()
                val isFlv = n >= 3 && buf[0] == 'F'.code.toByte() && buf[1] == 'L'.code.toByte() && buf[2] == 'V'.code.toByte()
                val isVideoMime = ct.startsWith("video/") || ct.contains("octet-stream")
                if (isTs || isFlv || isVideoMime) {
                    ProbeResult(url = finalUrl, isHls = false, sourceTag = sourceTag)
                } else {
                    null
                }
            }
        }.getOrNull()
    }

    /** 解析标准 M3U 与 TXT 直播清单，仅保留 CCTV11/12/14/15/17 的纯 IPv4 HTTP(S) 链接。 */
    internal fun parseFeedText(text: String): Map<String, List<String>> {
        val result = LinkedHashMap<String, LinkedHashSet<String>>()
        val lines = text.lineSequence().map { it.trim() }.toList()
        var i = 0
        while (i < lines.size) {
            val line = lines[i]
            if (line.isEmpty()) {
                i++
                continue
            }
            if (line.startsWith("#EXTINF", ignoreCase = true)) {
                val name = line.substringAfterLast(',').trim()
                val nextUrl = lines.getOrNull(i + 1)?.trim().orEmpty()
                addIfMatch(result, name, nextUrl)
                i += 2
                continue
            }
            if (!line.startsWith("#") && line.contains(",http", ignoreCase = true)) {
                val idx = line.indexOf(',')
                if (idx > 0) {
                    val name = line.substring(0, idx).trim()
                    val url = line.substring(idx + 1).trim()
                    addIfMatch(result, name, url)
                }
            }
            i++
        }
        return result.mapValues { it.value.toList() }
    }

    private fun addIfMatch(out: MutableMap<String, LinkedHashSet<String>>, rawName: String, url: String) {
        val key = normalizeCctvKey(rawName) ?: return
        if (!isValidIpv4HttpUrl(url)) return
        out.getOrPut(key) { LinkedHashSet() }.add(url)
    }

    internal fun normalizeCctvKey(rawName: String): String? {
        val m = Regex("""^CCTV[- ]?(11|12|14|15|17)(?:\D|$)""", RegexOption.IGNORE_CASE)
            .find(rawName.trim()) ?: return null
        return "CCTV${m.groupValues[1]}"
    }

    internal fun isValidIpv4HttpUrl(url: String): Boolean {
        val u = url.trim()
        if (!u.startsWith("http://", true) && !u.startsWith("https://", true)) return false
        if (u.contains(' ') || u.contains('\r') || u.contains('\n')) return false
        // 跳过 IPv6 字面量地址（老 Android 5.1 电视或老路由器多为纯 IPv4 环境）
        val hostPart = u.substringAfter("://").substringBefore('/')
        if (hostPart.contains('[')) return false
        return true
    }

    internal const val DIRECT_STREAM_MARKER = "X-Grandma-Direct-Stream"

    fun isDirectStream(state: YangshipinNativeClient.YspStreamState): Boolean =
        state.headers[DIRECT_STREAM_MARKER] == "1"
}
