package com.aiotvlauncher.grandmatv.ysp

import okhttp3.Request
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 央视频原生直播 24 小时自动续租本地代理（`http://127.0.0.1:<port>/ysp/<sid>/live.m3u8`）。
 *
 * - 到期前自动续签新流与请求头，保留最近 3 代 URL -> Header 映射，跨过期无缝播放；
 * - 全链路吞掉客户端快速换台导致的 Broken pipe / Connection reset，绝不向工作线程抛未捕获异常；
 * - TS 分片流式转发（32KB 块），客户端断连立即取消上游 HTTP 请求，避免堆积旧连接与内存。
 */
object YangshipinLiveProxy {

    private const val MAX_SESSIONS = 16
    private const val SESSION_TTL_MS = 12 * 3600_000L
    private const val WARM_CACHE_TTL_MS = 10 * 60_000L
    private const val PREFETCH_MANIFEST_TTL_MS = 6_000L
    private const val SEG_CACHE_TTL_MS = 20_000L
    private const val SEG_CACHE_MAX_BYTES = 4 * 1024 * 1024
    private const val SEG_CACHE_MAX_ENTRIES = 3

    private data class CachedSeg(
        val data: ByteArray,
        val mime: String,
        val fetchedAtMs: Long,
    )

    private data class WarmEntry(
        val proxyUrl: String,
        val state: YangshipinNativeClient.YspStreamState,
        val createdAtMs: Long,
        val sessionId: String?,
    )

    private val warmCache = ConcurrentHashMap<String, WarmEntry>()
    private val segCache = ConcurrentHashMap<String, CachedSeg>()
    private val prewarmingKeys = java.util.Collections.newSetFromMap(ConcurrentHashMap<String, Boolean>())

    private class HeaderGeneration(
        val signature: String,
        val headers: Map<String, String>,
        val urls: LinkedHashSet<String> = LinkedHashSet(),
    )

    private class LiveSession(
        val id: String,
        val pid: String,
        val streamId: String,
        val definition: String,
        @Volatile var state: YangshipinNativeClient.YspStreamState,
        @Volatile var prefetched: YangshipinNativeClient.YspManifest?,
        @Volatile var prefetchedAtMs: Long,
        @Volatile var lastUsedMs: Long = System.currentTimeMillis(),
        @Volatile var preferredUrlIndex: Int = 0,
        @Volatile var resolvedSubManifestUrl: String? = null,
    ) {
        val lock = Any()
        val owners = ArrayList<HeaderGeneration>(4)
        val renewing = AtomicBoolean(false)
    }

    private val sessions = ConcurrentHashMap<String, LiveSession>()
    private val running = AtomicBoolean(false)
    @Volatile private var server: ServerSocket? = null
    @Volatile private var port: Int = 0

    private val pool = Executors.newCachedThreadPool { r ->
        Thread(r, "ysp-live-proxy").apply { isDaemon = true }
    }

    fun openChannel(
        pid: String,
        streamId: String,
        definition: String = "fhd",
        bypassCache: Boolean = false,
    ): Pair<String, YangshipinNativeClient.YspStreamState> {
        val cacheKey = "$pid|$definition"
        val now = System.currentTimeMillis()
        if (!bypassCache) {
            warmCache[cacheKey]?.let { hit ->
                val validSession = hit.sessionId == null || sessions.containsKey(hit.sessionId)
                if (validSession && now - hit.createdAtMs in 0L until WARM_CACHE_TTL_MS && now < hit.state.renewAtMs) {
                    // 命中相邻台预热或近期热会话：0ms 立即起播，不再重复签名取流
                    hit.sessionId?.let { sid ->
                        sessions[sid]?.let { s ->
                            s.lastUsedMs = now
                            // 若首清单已超过 2.5s，由 live.m3u8 自动拉最新清单即可；未超期则直接复用
                        }
                    }
                    return hit.proxyUrl to hit.state
                }
            }
        } else {
            warmCache.remove(cacheKey)
        }

        val state = YangshipinNativeClient.resolveStream(pid, streamId, definition)
        // 若兜底源命中直连非 HLS 连续流（如 HTTP MPEG-TS/FLV），直接交由 ExoPlayer 原生播放
        if (MiguFallbackPool.isDirectStream(state)) {
            val directUrl = state.urls.firstOrNull()
                ?: throw IllegalStateException("备用直连流地址为空")
            putWarmCache(cacheKey, WarmEntry(directUrl, state, System.currentTimeMillis(), null))
            return directUrl to state
        }
        val firstManifest = try {
            YangshipinNativeClient.fetchManifest(state)
        } catch (e: Throwable) {
            // 咪咕频道在拉清单阶段失败（如 661）且兜底池命中直连 TS 流时，无缝转为直连播放
            if (MiguLiveClient.isMiguPid(pid)) {
                val rawName = MiguLiveClient.cctvSupplements
                    .firstOrNull { it.pid == pid || it.streamId == streamId }?.rawName.orEmpty()
                val fb = if (rawName.isNotBlank()) {
                    MiguFallbackPool.resolveFallback(pid, streamId, rawName, definition, bypassCache = bypassCache)
                } else null
                if (fb != null) {
                    if (MiguFallbackPool.isDirectStream(fb)) {
                        val directUrl = fb.urls.first()
                        putWarmCache(cacheKey, WarmEntry(directUrl, fb, System.currentTimeMillis(), null))
                        return directUrl to fb
                    }
                    val fbManifest = YangshipinNativeClient.fetchManifest(fb)
                    return registerProxySession(pid, streamId, fb, fbManifest, cacheKey)
                }
            }
            throw e
        }
        return registerProxySession(pid, streamId, state, firstManifest, cacheKey)
    }

    /**
     * 后台静默预热频道（不阻塞当前播放）：
     * - `prefetchSegment = true`（用于相邻的上一台/下一台）：连同起播首片 TS 一起拉进本机内存，
     *   切过去时 127.0.0.1 回环 10ms 吐出 2.5MB 首片，实现与央视原生一致的秒切体验；
     * - `prefetchSegment = false`（用于开机预热 5 个咪咕台）：只预解析并缓存最终子 `01.m3u8` 直链，零额外流量。
     */
    fun prewarmChannel(
        pid: String,
        streamId: String,
        definition: String = "fhd",
        prefetchSegment: Boolean = false,
    ) {
        val cacheKey = "$pid|$definition"
        val now = System.currentTimeMillis()
        val existingHit = warmCache[cacheKey]?.takeIf { hit ->
            val validSession = hit.sessionId == null || sessions.containsKey(hit.sessionId)
            validSession && now - hit.createdAtMs in 0L until (WARM_CACHE_TTL_MS - 30_000L)
        }
        if (existingHit != null && !prefetchSegment) return
        if (!prewarmingKeys.add("$cacheKey|$prefetchSegment")) return
        runCatching {
            pool.execute {
                try {
                    val (_, _) = openChannel(pid, streamId, definition, bypassCache = false)
                    if (prefetchSegment) {
                        val sid = warmCache[cacheKey]?.sessionId
                        val session = if (sid != null) sessions[sid] else null
                        if (session != null) {
                            prefetchStartupSegment(session)
                        }
                    }
                } catch (_: Throwable) {
                    // 静默预热失败不影响主播放
                } finally {
                    prewarmingKeys.remove("$cacheKey|$prefetchSegment")
                }
            }
        }.onFailure {
            prewarmingKeys.remove("$cacheKey|$prefetchSegment")
        }
    }

    /** 刷新当前会话最新清单并将即将播放的起播分片（倒数第 2 片）预取到本机内存缓存。 */
    private fun prefetchStartupSegment(session: LiveSession) {
        val manifest = fetchOrRenewManifest(session)
        // 重新写入 prefetched 供紧接着的切台 0ms 复用
        synchronized(session.lock) {
            session.prefetched = manifest
            session.prefetchedAtMs = System.currentTimeMillis()
        }
        val segUrls = manifest.manifest.lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("#") }
            .map { resolveUrl(manifest.baseUrl, it) }
            .toList()
        if (segUrls.isEmpty()) return
        // ExoPlayer 在 LiveConfiguration(targetOffset=10s) 下通常从倒数第 2 个分片开始拉取
        val targetIdx = if (segUrls.size >= 2) segUrls.size - 2 else 0
        val targetUrl = segUrls[targetIdx]
        val now = System.currentTimeMillis()
        segCache[targetUrl]?.let { cached ->
            if (now - cached.fetchedAtMs in 0L until SEG_CACHE_TTL_MS) return
        }
        val headers = synchronized(session.lock) {
            session.owners.asReversed().firstOrNull { targetUrl in it.urls }?.headers
                ?: session.state.headers
        }
        val rb = Request.Builder().url(targetUrl).get()
        headers.forEach { (k, v) ->
            if (!k.equals("Host", true) && !k.equals("Content-Length", true)) {
                rb.header(k, v)
            }
        }
        val client = YangshipinNativeClient.httpClient().newBuilder()
            .connectTimeout(3, java.util.concurrent.TimeUnit.SECONDS)
            .readTimeout(5, java.util.concurrent.TimeUnit.SECONDS)
            .callTimeout(6, java.util.concurrent.TimeUnit.SECONDS)
            .build()
        runCatching {
            client.newCall(rb.build()).execute().use { resp ->
                if (!resp.isSuccessful) return@use
                val body = resp.body ?: return@use
                if (body.contentLength() > SEG_CACHE_MAX_BYTES) return@use
                val bytes = body.bytes()
                if (bytes.isEmpty() || bytes.size > SEG_CACHE_MAX_BYTES) return@use
                val mime = resp.header("Content-Type")?.substringBefore(';')?.trim()
                    ?.ifBlank { "video/mp2t" } ?: "video/mp2t"
                putSegCache(targetUrl, CachedSeg(bytes, mime, System.currentTimeMillis()))
            }
        }
    }

    private fun putSegCache(url: String, seg: CachedSeg) {
        val now = System.currentTimeMillis()
        val it = segCache.entries.iterator()
        while (it.hasNext()) {
            val e = it.next()
            if (now - e.value.fetchedAtMs > SEG_CACHE_TTL_MS) it.remove()
        }
        while (segCache.size >= SEG_CACHE_MAX_ENTRIES) {
            val oldest = segCache.entries.minByOrNull { it.value.fetchedAtMs }?.key ?: break
            segCache.remove(oldest)
        }
        segCache[url] = seg
    }

    private fun putWarmCache(key: String, entry: WarmEntry) {
        warmCache[key] = entry
        if (warmCache.size > 10) {
            val oldest = warmCache.entries.minByOrNull { it.value.createdAtMs }?.key
            if (oldest != null && oldest != key) warmCache.remove(oldest)
        }
    }

    private fun registerProxySession(
        pid: String,
        streamId: String,
        state: YangshipinNativeClient.YspStreamState,
        firstManifest: YangshipinNativeClient.YspManifest,
        cacheKey: String,
    ): Pair<String, YangshipinNativeClient.YspStreamState> {
        val p = ensureServer()
        cleanup()
        val sid = UUID.randomUUID().toString().replace("-", "").take(16)
        val session = LiveSession(
            id = sid,
            pid = pid,
            streamId = streamId,
            definition = state.actualDef,
            state = state,
            prefetched = firstManifest,
            prefetchedAtMs = System.currentTimeMillis(),
            resolvedSubManifestUrl = if (MiguLiveClient.isMiguPid(pid)) firstManifest.baseUrl else null,
        )
        rememberManifestUrls(session, state.headers, firstManifest)
        sessions[sid] = session
        val url = "http://127.0.0.1:$p/ysp/$sid/live.m3u8"
        putWarmCache(cacheKey, WarmEntry(url, state, System.currentTimeMillis(), sid))
        return url to state
    }

    private fun ensureServer(): Int {
        server?.let { return port }
        synchronized(this) {
            server?.let { return port }
            val s = ServerSocket(0, 32, InetAddress.getByName("127.0.0.1"))
            server = s
            port = s.localPort
            running.set(true)
            Thread({
                while (running.get() && !s.isClosed) {
                    val sock = runCatching { s.accept() }.getOrNull() ?: break
                    runCatching {
                        pool.execute { handleClientSafe(sock) }
                    }.onFailure {
                        runCatching { sock.close() }
                    }
                }
            }, "ysp-live-proxy-accept").apply {
                isDaemon = true
                start()
            }
            return port
        }
    }

    /** 严格吞掉一切 socket/IO 断连异常，杜绝快速换台时 Broken pipe 击垮工作线程。 */
    private fun handleClientSafe(socket: Socket) {
        runCatching {
            socket.use { sock ->
                sock.soTimeout = 20_000
                val reader = sock.getInputStream().bufferedReader()
                val reqLine = reader.readLine() ?: return
                while (true) {
                    val h = reader.readLine() ?: break
                    if (h.isEmpty()) break
                }
                val out = sock.getOutputStream()
                if (!reqLine.startsWith("GET ")) {
                    writeResponseSafe(out, 405, "text/plain", "Method Not Allowed".toByteArray())
                    return
                }
                val rawPath = reqLine.substringAfter("GET ").substringBefore(" HTTP/")
                val route = rawPath.substringBefore('?')
                val parts = route.split('/').filter { it.isNotEmpty() }
                if (parts.size != 3 || parts[0] != "ysp") {
                    writeResponseSafe(out, 404, "text/plain", "Not Found".toByteArray())
                    return
                }
                val session = sessions[parts[1]] ?: run {
                    writeResponseSafe(out, 404, "text/plain", "Session Expired".toByteArray())
                    return
                }
                session.lastUsedMs = System.currentTimeMillis()
                try {
                    when (parts[2]) {
                        "live.m3u8" -> {
                            val m = fetchOrRenewManifest(session)
                            val rewritten = rewriteManifest(m.manifest, m.baseUrl, session.id)
                            writeResponseSafe(
                                out,
                                200,
                                "application/vnd.apple.mpegurl",
                                rewritten.toByteArray(Charsets.UTF_8),
                            )
                        }
                        "seg" -> {
                            val target = parseQuery(rawPath.substringAfter('?', ""))["u"].orEmpty()
                            if (!target.startsWith("http", ignoreCase = true)) {
                                writeResponseSafe(out, 400, "text/plain", "Missing url".toByteArray())
                                return
                            }
                            proxySegment(session, target, out)
                        }
                        else -> writeResponseSafe(out, 404, "text/plain", "Not Found".toByteArray())
                    }
                } catch (e: Throwable) {
                    // 客户端已断开时直接结束，不再向坏 socket 写 502
                    if (!sock.isClosed) {
                        writeResponseSafe(out, 502, "text/plain", (e.message ?: "Upstream Error").toByteArray(Charsets.UTF_8))
                    }
                }
            }
        }
    }

    private fun fetchOrRenewManifest(session: LiveSession): YangshipinNativeClient.YspManifest {
        val now = System.currentTimeMillis()
        synchronized(session.lock) {
            val pre = session.prefetched
            if (pre != null && now - session.prefetchedAtMs in 0L until PREFETCH_MANIFEST_TTL_MS) {
                session.prefetched = null
                return pre
            }
            if (now >= session.state.renewAtMs || now < session.state.createdAtMs) {
                session.state = YangshipinNativeClient.resolveStream(
                    session.pid, session.streamId, session.definition
                )
                session.resolvedSubManifestUrl = null
            } else if (now >= session.state.renewAtMs - 120_000L && session.renewing.compareAndSet(false, true)) {
                // 距离令牌到期不足 2 分钟时在后台静默提前续签，避免播放中拉 live.m3u8 时同步阻塞卡顿
                runCatching {
                    pool.execute {
                        try {
                            val fresh = YangshipinNativeClient.resolveStream(
                                session.pid, session.streamId, session.definition
                            )
                            synchronized(session.lock) {
                                session.state = fresh
                                session.preferredUrlIndex = 0
                                session.resolvedSubManifestUrl = null
                            }
                        } catch (_: Throwable) {
                            // 后台预续签失败不影响当前仍有效的流，到期时会走同步兜底
                        } finally {
                            session.renewing.set(false)
                        }
                    }
                }.onFailure {
                    session.renewing.set(false)
                }
            }
            val currentState = session.state
            // 咪咕频道优先直连已缓存的子 01.m3u8 地址，跳过 GSLB Master 二次跳转（从 ~250ms 降至 ~55ms）
            val directSub = session.resolvedSubManifestUrl
            if (MiguLiveClient.isMiguPid(session.pid) && !directSub.isNullOrBlank()) {
                val fast = runCatching {
                    MiguLiveClient.fetchDirectSubManifest(directSub, currentState.headers)
                }.getOrNull()
                if (fast != null) {
                    rememberManifestUrls(session, currentState.headers, fast)
                    return fast
                }
                session.resolvedSubManifestUrl = null
            }
            val ordered = reorderUrls(currentState, session.preferredUrlIndex)
            return try {
                fetchManifestAndRememberIndex(session, ordered).also {
                    if (MiguLiveClient.isMiguPid(session.pid)) session.resolvedSubManifestUrl = it.baseUrl
                    rememberManifestUrls(session, currentState.headers, it)
                }
            } catch (_: Exception) {
                val renewed = YangshipinNativeClient.resolveStream(
                    session.pid, session.streamId, session.definition
                )
                session.state = renewed
                session.preferredUrlIndex = 0
                session.resolvedSubManifestUrl = null
                fetchManifestAndRememberIndex(session, renewed).also {
                    if (MiguLiveClient.isMiguPid(session.pid)) session.resolvedSubManifestUrl = it.baseUrl
                    rememberManifestUrls(session, renewed.headers, it)
                }
            }
        }
    }

    private fun reorderUrls(
        state: YangshipinNativeClient.YspStreamState,
        preferredIdx: Int,
    ): YangshipinNativeClient.YspStreamState {
        if (preferredIdx <= 0 || preferredIdx >= state.urls.size) return state
        val reordered = ArrayList<String>(state.urls.size)
        reordered.add(state.urls[preferredIdx])
        for (i in state.urls.indices) {
            if (i != preferredIdx) reordered.add(state.urls[i])
        }
        return state.copy(urls = reordered)
    }

    private fun fetchManifestAndRememberIndex(
        session: LiveSession,
        state: YangshipinNativeClient.YspStreamState,
    ): YangshipinNativeClient.YspManifest {
        val manifest = YangshipinNativeClient.fetchManifest(state)
        val matched = session.state.urls.indexOfFirst { u ->
            manifest.baseUrl.startsWith(u.substringBefore('?'), ignoreCase = true)
        }
        if (matched >= 0) session.preferredUrlIndex = matched
        return manifest
    }

    private fun proxySegment(session: LiveSession, targetUrl: String, out: OutputStream) {
        // 优先命中相邻台预取到内存的起播分片（127.0.0.1 回环 10ms 吐出 2.5MB 首片，消费即释放）
        segCache.remove(targetUrl)?.let { hit ->
            if (System.currentTimeMillis() - hit.fetchedAtMs in 0L until SEG_CACHE_TTL_MS) {
                writeResponseSafe(out, 200, hit.mime, hit.data)
                return
            }
        }
        val headers = synchronized(session.lock) {
            session.owners.asReversed().firstOrNull { targetUrl in it.urls }?.headers
                ?: session.state.headers
        }
        var lastError: Throwable? = null
        // 单个 TS 分片遇偶发网络抖动或 5xx 时内部自动重试一次，避免直接抛 502 打断播放器
        for (attempt in 0..1) {
            val rb = Request.Builder().url(targetUrl).get()
            headers.forEach { (k, v) ->
                if (!k.equals("Host", true) && !k.equals("Content-Length", true)) {
                    rb.header(k, v)
                }
            }
            val call = YangshipinNativeClient.httpClient().newCall(rb.build())
            try {
                call.execute().use { resp ->
                    if (!resp.isSuccessful) {
                        if (resp.code >= 500 && attempt == 0) {
                            return@use
                        }
                        writeResponseSafe(out, resp.code, "text/plain", "HTTP ${resp.code}".toByteArray())
                        return
                    }
                    val mime = resp.header("Content-Type")?.substringBefore(';')?.trim()
                        ?.ifBlank { "video/mp2t" } ?: "video/mp2t"
                    val isM3u8 = mime.contains("mpegurl", true) || mime.contains("m3u8", true) ||
                        targetUrl.substringBefore('?').endsWith(".m3u8", ignoreCase = true)
                    if (isM3u8) {
                        val body = resp.body?.bytes() ?: ByteArray(0)
                        val rewritten = rewriteManifest(String(body, Charsets.UTF_8), resp.request.url.toString(), session.id)
                        writeResponseSafe(out, 200, "application/vnd.apple.mpegurl", rewritten.toByteArray(Charsets.UTF_8))
                        return
                    }
                    // TS 媒体分片采用流式边读边写：客户端换台断开时立刻捕获 IO 异常并 cancel 上游请求
                    val body = resp.body ?: return
                    val contentLen = body.contentLength()
                    val head = buildString {
                        append("HTTP/1.1 200 OK\r\n")
                        append("Content-Type: ").append(mime).append("\r\n")
                        if (contentLen >= 0L) append("Content-Length: ").append(contentLen).append("\r\n")
                        append("Cache-Control: no-cache\r\n")
                        append("Connection: close\r\n\r\n")
                    }
                    try {
                        out.write(head.toByteArray(Charsets.US_ASCII))
                        val buf = ByteArray(32 * 1024)
                        body.byteStream().use { ins ->
                            while (true) {
                                val n = ins.read(buf)
                                if (n <= 0) break
                                out.write(buf, 0, n)
                            }
                        }
                        out.flush()
                    } catch (_: Throwable) {
                        runCatching { call.cancel() }
                    }
                    return
                }
            } catch (e: Throwable) {
                lastError = e
                runCatching { call.cancel() }
                if (attempt == 1) {
                    writeResponseSafe(out, 502, "text/plain", (e.message ?: "Upstream Error").toByteArray(Charsets.UTF_8))
                    return
                }
            }
        }
        if (lastError != null) {
            writeResponseSafe(out, 502, "text/plain", (lastError.message ?: "Upstream Error").toByteArray(Charsets.UTF_8))
        }
    }

    private val uriAttr = Regex("""URI="([^"]+)"""", RegexOption.IGNORE_CASE)

    private fun rememberManifestUrls(
        session: LiveSession,
        headers: Map<String, String>,
        m: YangshipinNativeClient.YspManifest,
    ) {
        val sig = headers.entries.sortedBy { it.key }.joinToString("|") { "${it.key}=${it.value}" }
        val gen = session.owners.firstOrNull { it.signature == sig }
            ?: HeaderGeneration(sig, headers).also { session.owners.add(it) }
        for (line in m.manifest.lineSequence()) {
            val t = line.trim()
            if (t.isEmpty()) continue
            if (!t.startsWith("#")) {
                gen.urls.add(resolveUrl(m.baseUrl, t))
            } else if (uriAttr.containsMatchIn(t)) {
                uriAttr.findAll(t).forEach { match ->
                    gen.urls.add(resolveUrl(m.baseUrl, match.groupValues[1]))
                }
            }
        }
        while (gen.urls.size > 160) {
            val it = gen.urls.iterator()
            if (it.hasNext()) { it.next(); it.remove() } else break
        }
        while (session.owners.size > 3) session.owners.removeAt(0)
    }

    private fun rewriteManifest(manifest: String, baseUrl: String, sid: String): String =
        manifest.lineSequence().joinToString("\n") { line ->
            val t = line.trim()
            when {
                t.isEmpty() -> line
                t.startsWith("#") && uriAttr.containsMatchIn(t) -> uriAttr.replace(t) { m ->
                    val abs = resolveUrl(baseUrl, m.groupValues[1])
                    "URI=\"${proxyUrl(sid, abs)}\""
                }
                t.startsWith("#") -> line
                else -> proxyUrl(sid, resolveUrl(baseUrl, t))
            }
        }

    private fun proxyUrl(sid: String, target: String): String {
        if (!target.startsWith("http", ignoreCase = true)) return target
        return "http://127.0.0.1:$port/ysp/$sid/seg?u=${URLEncoder.encode(target, "UTF-8")}"
    }

    private fun resolveUrl(base: String, ref: String): String {
        if (ref.startsWith("http://", true) || ref.startsWith("https://", true)) return ref
        return runCatching { URI(base).resolve(ref).toString() }.getOrDefault(ref)
    }

    private fun parseQuery(query: String): Map<String, String> =
        query.split('&').mapNotNull { kv ->
            val p = kv.split('=', limit = 2)
            if (p.size == 2) p[0] to runCatching { URLDecoder.decode(p[1], "UTF-8") }.getOrDefault(p[1]) else null
        }.toMap()

    private fun writeResponseSafe(out: OutputStream, code: Int, type: String, body: ByteArray) {
        runCatching {
            val reason = if (code == 200) "OK" else "ERROR"
            val head = "HTTP/1.1 $code $reason\r\n" +
                "Content-Type: $type\r\n" +
                "Content-Length: ${body.size}\r\n" +
                "Cache-Control: no-cache\r\n" +
                "Connection: close\r\n\r\n"
            out.write(head.toByteArray(Charsets.US_ASCII))
            out.write(body)
            out.flush()
        }
    }

    internal fun cleanup(now: Long = System.currentTimeMillis()) {
        // 严禁使用 Collection.removeIf（Android 7.0 API 24 新增，在 Android 6.0 API 23 上会触发 NoClassDefFoundError）
        val it = sessions.entries.iterator()
        while (it.hasNext()) {
            val e = it.next()
            if (now - e.value.lastUsedMs > SESSION_TTL_MS) {
                it.remove()
            }
        }
        if (sessions.size > MAX_SESSIONS) {
            val stale = sessions.entries
                .sortedBy { it.value.lastUsedMs }
                .take(sessions.size - MAX_SESSIONS)
            for (e in stale) {
                sessions.remove(e.key)
            }
        }
    }
}
