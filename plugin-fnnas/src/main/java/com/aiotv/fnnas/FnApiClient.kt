package com.aiotv.fnnas

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Base64
import android.util.LruCache
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.Locale
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager
import kotlin.random.Random

data class FnAccountConfig(
    val hostUrl: String = "",
    val username: String = "",
    val password: String = "",
    val webDavUrl: String = "",
    val token: String = "",
    val cookie: String = "",
) {
    val isConfigured: Boolean get() = hostUrl.isNotBlank() && (username.isNotBlank() || token.isNotBlank())

    fun effectiveWebDavUrl(): String {
        if (webDavUrl.isNotBlank()) return webDavUrl.trimEnd('/')
        val uri = runCatching { URI(hostUrl) }.getOrNull() ?: return ""
        val host = uri.host ?: return ""
        val scheme = if (uri.scheme.equals("https", true)) "https" else "http"
        val port = if (scheme == "https") 5006 else 5005
        return "$scheme://$host:$port"
    }

    fun toJson(): String = JSONObject().apply {
        put("hostUrl", hostUrl)
        put("username", username)
        put("password", password)
        put("webDavUrl", webDavUrl)
        put("token", token)
        put("cookie", cookie)
    }.toString()

    companion object {
        fun fromJson(raw: String): FnAccountConfig {
            if (raw.isBlank()) return FnAccountConfig()
            val o = runCatching { JSONObject(raw) }.getOrNull() ?: return FnAccountConfig()
            return FnAccountConfig(
                hostUrl = o.optString("hostUrl").trim(),
                username = o.optString("username").trim(),
                password = o.optString("password"),
                webDavUrl = o.optString("webDavUrl").trim(),
                token = o.optString("token").trim(),
                cookie = o.optString("cookie").trim(),
            )
        }
    }
}

data class FnQrLoginSession(
    val qrKey: String,
    val qrContent: String,
    val pollEndpoint: String,
    val isOAuthWeb: Boolean = false,
)

data class FnMediaLib(val guid: String, val name: String, val category: String)

data class FnMediaItem(
    val guid: String,
    val title: String,
    val subtitle: String,
    val type: String,
    val posterUrl: String,
    val backdropUrl: String,
    val rating: String,
    val year: String,
    val overview: String,
    val mediaGuid: String = "",
)

data class FnEpisodeItem(
    val guid: String,
    val mediaGuid: String,
    val name: String,
    val seasonNumber: Int,
    val episodeNumber: Int,
)

data class FnAlbum(
    val id: String,
    val name: String,
    val count: Int,
    val coverUrl: String,
    val isWebDavFallback: Boolean = false,
    val davPath: String = "",
)

data class FnPhotoItem(
    val id: String,
    val name: String,
    val thumbUrl: String,
    val fullUrl: String,
    val isVideo: Boolean,
    val dateLabel: String,
)

data class FnFileEntry(
    val name: String,
    val href: String,
    val fullUrl: String,
    val isDir: Boolean,
    val sizeBytes: Long,
    val lastModified: String,
) {
    val ext: String get() = name.substringAfterLast('.', "").lowercase(Locale.ROOT)
    val isVideo: Boolean get() = !isDir && ext in setOf("mp4", "mkv", "avi", "mov", "wmv", "flv", "ts", "m2ts", "webm", "rmvb", "iso")
    val isAudio: Boolean get() = !isDir && ext in setOf("mp3", "flac", "wav", "m4a", "aac", "ogg", "opus")
    val isImage: Boolean get() = !isDir && ext in setOf("jpg", "jpeg", "png", "webp", "bmp", "gif", "heic")
}

/**
 * 飞牛 fnOS 统一网络客户端（v1.1.0）：
 * - 完整实现飞牛官方 Authx 动态签名算法（NDzZTVxnRKP8Z0jXg1VAMonaG8akvh / 16CCEB3D-...）；
 * - 支持账号密码登录 + 官方 App 扫码登录探测与轮询；
 * - 飞牛影视（/v/api/v1/mdb/list + POST /v/api/v1/item/list + /v/api/v1/play/info）；
 * - 飞牛相册（原生 /p/api/v1/ + WebDAV 2 层图片目录自动发现兜底）；
 * - 飞牛文件（WebDAV PROPFIND + 带鉴权缩略图缓存）。
 */
object FnApiClient {

    private const val FN_API_KEY = "NDzZTVxnRKP8Z0jXg1VAMonaG8akvh"
    private const val FN_API_SECRET = "16CCEB3D-AB42-077D-36A1-F355324E4237"

    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()
    private val xmlMediaType = "application/xml; charset=utf-8".toMediaType()

    private val client: OkHttpClient by lazy {
        val trustAll = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) = Unit
            override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) = Unit
            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        }
        val ssl = SSLContext.getInstance("TLS").apply {
            init(null, arrayOf<TrustManager>(trustAll), SecureRandom())
        }
        OkHttpClient.Builder()
            .sslSocketFactory(ssl.socketFactory, trustAll)
            .hostnameVerifier { _, _ -> true }
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .build()
    }

    private var imgCache: LruCache<String, Bitmap>? = null

    fun ensureImageCache(isLowEnd: Boolean) {
        if (imgCache != null) return
        val maxKb = if (isLowEnd) 8 * 1024 else 28 * 1024
        imgCache = object : LruCache<String, Bitmap>(maxKb) {
            override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount / 1024
        }
    }

    fun clearImageCache() {
        imgCache?.evictAll()
    }

    private fun md5Hex(text: String): String {
        val d = MessageDigest.getInstance("MD5").digest(text.toByteArray(Charsets.UTF_8))
        return d.joinToString("") { "%02x".format(it) }
    }

    private fun randomNonce(): String = Random.nextInt(0, 1_000_000).toString().padStart(6, '0')

    /**
     * 飞牛影视官方 Authx 签名算法（与宿主 FnOsProvider / fntv-electron 100% 对齐）：
     * - signPath 必须剥离 `?query`；
     * - bodyMd5 对实际发送的 UTF-8 字节求 MD5（GET 为空串）。
     */
    private fun genFnAuthx(urlPath: String, bodyJson: String = ""): String {
        val signPath = urlPath.substringBefore('?')
        val nonce = randomNonce()
        val ts = System.currentTimeMillis()
        val bodyMd5 = md5Hex(bodyJson)
        val signStr = "${FN_API_KEY}_${signPath}_${nonce}_${ts}_${bodyMd5}_${FN_API_SECRET}"
        return "nonce=$nonce&timestamp=$ts&sign=${md5Hex(signStr)}"
    }

    @Volatile
    var onTokenRefreshed: ((FnAccountConfig) -> Unit)? = null

    private fun buildFnCookie(cfg: FnAccountConfig): String {
        val parts = LinkedHashMap<String, String>()
        parts["mode"] = "relay"
        if (cfg.token.isNotBlank()) parts["Trim-MC-token"] = cfg.token
        for (seg in cfg.cookie.split(';')) {
            val s = seg.trim()
            if (!s.contains('=')) continue
            val k = s.substringBefore('=').trim()
            val v = s.substringAfter('=').trim()
            if (k.isBlank() || v.isBlank()) continue
            if (k.equals("mode", true) || (k.equals("Trim-MC-token", true) && cfg.token.isNotBlank())) continue
            parts[k] = v
        }
        return parts.entries.joinToString("; ") { "${it.key}=${it.value}" }
    }

    private fun extractCookieToken(setCookie: String): String {
        for (seg in setCookie.split(';')) {
            val s = seg.trim()
            if (s.startsWith("Trim-MC-token=", ignoreCase = true)) {
                return s.substringAfter('=').trim()
            }
        }
        return ""
    }

    private fun signedHeaders(cfg: FnAccountConfig, curBase: String, urlPath: String, bodyJson: String = ""): Map<String, String> {
        val map = LinkedHashMap<String, String>()
        map["User-Agent"] = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36"
        map["Content-Type"] = "application/json"
        map["Accept"] = "application/json, text/plain, */*"
        map["authx"] = genFnAuthx(urlPath, bodyJson)
        if (curBase.isNotBlank()) {
            map["Referer"] = "$curBase/v"
            map["Origin"] = curBase
        }
        if (cfg.token.isNotBlank()) map["Authorization"] = cfg.token
        val cookies = buildFnCookie(cfg)
        if (cookies.isNotBlank()) map["Cookie"] = cookies
        return map
    }

    fun authHeaders(cfg: FnAccountConfig): Map<String, String> {
        val map = LinkedHashMap<String, String>()
        map["User-Agent"] = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36"
        val base = normalizeBaseUrl(cfg.hostUrl)
        if (base.isNotBlank()) {
            map["Referer"] = "$base/v"
            map["Origin"] = base
        }
        if (cfg.token.isNotBlank()) map["Authorization"] = cfg.token
        val cookies = buildFnCookie(cfg)
        if (cookies.isNotBlank()) map["Cookie"] = cookies
        return map
    }

    fun webDavAuthHeaders(cfg: FnAccountConfig): Map<String, String> {
        val map = LinkedHashMap<String, String>()
        map["User-Agent"] = "AioTV-FnNAS/1.1"
        if (cfg.username.isNotBlank()) {
            val raw = "${cfg.username}:${cfg.password}"
            val b64 = Base64.encodeToString(raw.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
            map["Authorization"] = "Basic $b64"
        }
        return map
    }

    private fun resolveRedirectBaseAndPath(currentBase: String, location: String): Pair<String, String> {
        val loc = location.trim()
        return if (loc.startsWith("http://", true) || loc.startsWith("https://", true)) {
            val u = URI(loc)
            val portPart = if (u.port > 0) ":${u.port}" else ""
            val newBase = "${u.scheme}://${u.host}$portPart"
            val q = if (!u.rawQuery.isNullOrBlank()) "?${u.rawQuery}" else ""
            newBase to (u.rawPath.ifBlank { "/" } + q)
        } else {
            currentBase to (if (loc.startsWith("/")) loc else "/$loc")
        }
    }

    private fun ensureSignedLoginSync(cfg: FnAccountConfig): FnAccountConfig {
        if (cfg.username.isBlank() || cfg.password.isBlank()) return cfg
        val base = normalizeBaseUrl(cfg.hostUrl)
        if (base.isBlank()) return cfg
        val payload = JSONObject().apply {
            put("app_name", "trimemedia-web")
            put("username", cfg.username)
            put("password", cfg.password)
        }
        val uri = runCatching { URI(base) }.getOrNull()
        val host = uri?.host.orEmpty()
        val candidates = buildList {
            add(base)
            if (host.isNotBlank()) {
                val h5666 = "http://$host:5666"
                val h5667 = "https://$host:5667"
                val h8005 = "http://$host:8005"
                if (h5666 != base) add(h5666)
                if (h5667 != base) add(h5667)
                if (h8005 != base) add(h8005)
            }
        }
        for (candBase in candidates) {
            val res = runCatching {
                val (j, setCookie, finalBase) = fnPostRaw(cfg.copy(hostUrl = candBase, token = ""), "/v/api/v1/login", payload)
                val data = j.optJSONObject("data") ?: j
                val t = data.optString("token")
                    .ifBlank { data.optString("access_token") }
                    .ifBlank { extractCookieToken(setCookie) }
                if (t.isNotBlank()) {
                    val updated = cfg.copy(
                        hostUrl = finalBase,
                        token = t,
                        cookie = setCookie.ifBlank { cfg.cookie },
                    )
                    onTokenRefreshed?.invoke(updated)
                    updated
                } else null
            }.getOrNull()
            if (res != null) return res
        }
        return cfg
    }

    private fun fnGetRaw(cfg: FnAccountConfig, path: String, maxRedirect: Int = 3): JSONObject {
        var curBase = normalizeBaseUrl(cfg.hostUrl)
        var curPath = path
        for (hop in 0..maxRedirect) {
            val rb = Request.Builder().url("$curBase$curPath").get()
            signedHeaders(cfg, curBase, curPath, "").forEach { (k, v) -> rb.header(k, v) }
            client.newCall(rb.build()).execute().use { resp ->
                if (resp.code in setOf(301, 302, 307, 308)) {
                    val loc = resp.header("Location").orEmpty()
                    if (loc.isNotBlank() && hop < maxRedirect) {
                        val (nb, np) = resolveRedirectBaseAndPath(curBase, loc)
                        curBase = nb
                        curPath = np
                        continue
                    }
                }
                val raw = resp.body.string()
                if (!resp.isSuccessful) error("HTTP ${resp.code}")
                val j = JSONObject(raw)
                val code = j.optInt("code", 0)
                if (code != 0) error(j.optString("msg").ifBlank { "接口错误 code=$code" })
                return j
            }
        }
        error("重定向次数过多")
    }

    private fun fnPostRaw(
        cfg: FnAccountConfig,
        path: String,
        payloadObj: JSONObject = JSONObject(),
        maxRedirect: Int = 3,
    ): Triple<JSONObject, String, String> {
        var curBase = normalizeBaseUrl(cfg.hostUrl)
        var curPath = path
        for (hop in 0..maxRedirect) {
            val bodyStr = payloadObj.toString()
            val rb = Request.Builder().url("$curBase$curPath").post(bodyStr.toRequestBody(jsonMediaType))
            signedHeaders(cfg, curBase, curPath, bodyStr).forEach { (k, v) -> rb.header(k, v) }
            client.newCall(rb.build()).execute().use { resp ->
                if (resp.code in setOf(301, 302, 307, 308)) {
                    val loc = resp.header("Location").orEmpty()
                    if (loc.isNotBlank() && hop < maxRedirect) {
                        val (nb, np) = resolveRedirectBaseAndPath(curBase, loc)
                        curBase = nb
                        curPath = np
                        continue
                    }
                }
                val raw = resp.body.string()
                val cookies = resp.headers("Set-Cookie")
                    .map { it.substringBefore(';').trim() }
                    .filter { it.isNotBlank() }
                    .joinToString("; ")
                if (!resp.isSuccessful) error("HTTP ${resp.code}")
                val j = JSONObject(raw)
                val code = j.optInt("code", 0)
                if (code != 0) error(j.optString("msg").ifBlank { "接口错误 code=$code" })
                return Triple(j, cookies, curBase)
            }
        }
        error("重定向次数过多")
    }

    private fun fnGet(cfg: FnAccountConfig, path: String): JSONObject {
        val cur = if (cfg.token.isBlank()) ensureSignedLoginSync(cfg) else cfg
        return runCatching { fnGetRaw(cur, path) }.getOrElse { err ->
            val msg = err.message.orEmpty()
            if ((msg.contains("Auth", true) || msg.contains("401") || msg.contains("token", true)) &&
                cur.username.isNotBlank() && cur.password.isNotBlank()
            ) {
                val refreshed = ensureSignedLoginSync(cur)
                if (refreshed.token.isNotBlank()) return fnGetRaw(refreshed, path)
            }
            throw err
        }
    }

    private fun fnPost(cfg: FnAccountConfig, path: String, payloadObj: JSONObject = JSONObject()): Pair<JSONObject, String> {
        val cur = if (cfg.token.isBlank() && path != "/v/api/v1/login") ensureSignedLoginSync(cfg) else cfg
        return runCatching {
            val (j, ck, _) = fnPostRaw(cur, path, payloadObj)
            j to ck
        }.getOrElse { err ->
            val msg = err.message.orEmpty()
            if (path != "/v/api/v1/login" &&
                (msg.contains("Auth", true) || msg.contains("401") || msg.contains("token", true)) &&
                cur.username.isNotBlank() && cur.password.isNotBlank()
            ) {
                val refreshed = ensureSignedLoginSync(cur)
                if (refreshed.token.isNotBlank()) {
                    val (j2, ck2, _) = fnPostRaw(refreshed, path, payloadObj)
                    return j2 to ck2
                }
            }
            throw err
        }
    }

    // ──────────────────────── 1. 登录鉴权（账号密码 + 多端口/重定向自动适配） ────────────────────────
    suspend fun login(cfg: FnAccountConfig): Result<FnAccountConfig> = withContext(Dispatchers.IO) {
        runCatching {
            val base = normalizeBaseUrl(cfg.hostUrl)
            require(base.isNotBlank()) { "飞牛服务器地址不能为空" }
            val payload = JSONObject().apply {
                put("app_name", "trimemedia-web")
                put("username", cfg.username)
                put("password", cfg.password)
            }
            val uri = runCatching { URI(base) }.getOrNull()
            val host = uri?.host.orEmpty()
            val candidates = buildList {
                add(base)
                if (host.isNotBlank()) {
                    listOf("http://$host:5666", "https://$host:5667", "http://$host:8005").forEach { c ->
                        if (c != base) add(c)
                    }
                }
            }

            var token = cfg.token
            var cookie = cfg.cookie
            var finalBase = base
            var mediaOk = false
            var lastErr = ""

            for (cand in candidates) {
                runCatching {
                    val (j, setCookie, resolvedBase) = fnPostRaw(cfg.copy(hostUrl = cand, token = ""), "/v/api/v1/login", payload)
                    if (setCookie.isNotBlank()) cookie = setCookie
                    val data = j.optJSONObject("data") ?: j
                    val t = data.optString("token")
                        .ifBlank { data.optString("access_token") }
                        .ifBlank { extractCookieToken(setCookie) }
                    if (t.isNotBlank()) {
                        token = t
                        finalBase = resolvedBase
                        mediaOk = true
                    }
                }.onFailure { lastErr = it.message ?: "连接失败" }
                if (mediaOk) break
            }

            val updated = cfg.copy(hostUrl = finalBase, token = token, cookie = cookie)
            if (mediaOk) return@runCatching updated

            // 兜底检查 WebDAV
            if (listWebDavDir(updated, "/").isSuccess) return@runCatching updated
            error("登录失败：$lastErr（请核对飞牛账号密码，或确认飞牛影视服务端口 5666/5667/8005 已启动）")
        }
    }

    /**
     * 请求飞牛官方 App 扫码登录二维码（依次探测 TV 扫码端点与 /v/api/v1/sys/config OAuth 入口）。
     */
    suspend fun requestOfficialQrLogin(hostUrl: String): Result<FnQrLoginSession> = withContext(Dispatchers.IO) {
        runCatching {
            val base = normalizeBaseUrl(hostUrl)
            require(base.isNotBlank()) { "请先选择一台飞牛设备或输入主机地址" }
            val tmpCfg = FnAccountConfig(hostUrl = base)

            // 1. 尝试官方 TV 扫码登录端点
            val qrEndpoints = listOf(
                "/v/api/v1/auth/qrcode/generate" to "/v/api/v1/auth/qrcode/poll",
                "/v/api/v1/login/qrcode" to "/v/api/v1/login/qrcode/status",
                "/v/api/v1/user/qrcode" to "/v/api/v1/user/qrcode/poll",
            )
            for ((genPath, pollPath) in qrEndpoints) {
                val session = runCatching {
                    val (j, _) = fnPost(tmpCfg, genPath, JSONObject().put("app_name", "trimemedia-tv"))
                    val data = j.optJSONObject("data") ?: j
                    val key = data.optString("key").ifBlank { data.optString("qrcode_key") }.ifBlank { data.optString("uuid") }
                    val content = data.optString("url").ifBlank { data.optString("qrcode_url") }.ifBlank { data.optString("qr_content") }.ifBlank { key }
                    if (content.isNotBlank() && key.isNotBlank()) {
                        FnQrLoginSession(key, content, pollPath, isOAuthWeb = false)
                    } else null
                }.getOrNull()
                if (session != null) return@runCatching session
            }

            // 2. 尝试读取 /v/api/v1/sys/config 中的官方 nas_oauth 配置
            val oauthSession = runCatching {
                val j = fnGet(tmpCfg, "/v/api/v1/sys/config")
                val oauth = j.optJSONObject("data")?.optJSONObject("nas_oauth")
                val oauthUrl = oauth?.optString("url").orEmpty()
                val appId = oauth?.optString("app_id").orEmpty()
                if (oauthUrl.isNotBlank()) {
                    val full = if (oauthUrl.startsWith("http")) oauthUrl else "$base$oauthUrl"
                    FnQrLoginSession(appId.ifBlank { "oauth" }, full, "", isOAuthWeb = true)
                } else null
            }.getOrNull()
            if (oauthSession != null) return@runCatching oauthSession

            error("当前飞牛版本未开放免密 TV 扫码接口，请使用右侧「手机扫码极速登录」或账号密码登录")
        }
    }

    suspend fun pollOfficialQrLogin(hostUrl: String, session: FnQrLoginSession): Result<FnAccountConfig?> =
        withContext(Dispatchers.IO) {
            runCatching {
                if (session.isOAuthWeb || session.pollEndpoint.isBlank()) return@runCatching null
                val base = normalizeBaseUrl(hostUrl)
                val tmpCfg = FnAccountConfig(hostUrl = base)
                val qPath = "${session.pollEndpoint}?key=${URLEncoder.encode(session.qrKey, "UTF-8")}"
                val j = fnGet(tmpCfg, qPath)
                val data = j.optJSONObject("data") ?: return@runCatching null
                val token = data.optString("token").ifBlank { data.optString("access_token") }
                if (token.isNotBlank()) {
                    FnAccountConfig(
                        hostUrl = base,
                        username = data.optString("username").ifBlank { "飞牛扫码用户" },
                        token = token,
                    )
                } else null
            }
        }

    // ──────────────────────── 2. 飞牛影视 API（完整 Authx 签名） ────────────────────────
    suspend fun fetchMediaLibs(cfg: FnAccountConfig): Result<List<FnMediaLib>> = withContext(Dispatchers.IO) {
        runCatching {
            val out = mutableListOf(FnMediaLib("", "全部影视", "ALL"))
            val paths = listOf("/v/api/v1/mediadb/list", "/v/api/v1/mdb/list", "/v/api/v1/media/db/list")
            for (p in paths) {
                val ok = runCatching {
                    val j = fnGet(cfg, p)
                    val arr = j.optJSONArray("data")
                        ?: j.optJSONObject("data")?.optJSONArray("list")
                        ?: JSONArray()
                    for (i in 0 until arr.length()) {
                        val o = arr.optJSONObject(i) ?: continue
                        val guid = o.optString("guid").ifBlank { o.optString("id") }
                        val name = o.optString("name").ifBlank { o.optString("title").ifBlank { "媒体库 ${i + 1}" } }
                        val cat = o.optString("category").ifBlank { o.optString("type") }
                        if (guid.isNotBlank()) out += FnMediaLib(guid, name, cat)
                    }
                    arr.length() > 0
                }.getOrDefault(false)
                if (ok) break
            }
            out
        }
    }

    suspend fun fetchMediaItems(
        cfg: FnAccountConfig,
        libGuid: String = "",
        page: Int = 1,
        pageSize: Int = 60,
        fallbackLibGuids: List<String> = emptyList(),
    ): Result<List<FnMediaItem>> =
        withContext(Dispatchers.IO) {
            runCatching {
                val base = normalizeBaseUrl(cfg.hostUrl)
                fun parseItemsFrom(j: JSONObject): List<FnMediaItem> {
                    val arr = j.optJSONObject("data")?.optJSONArray("list")
                        ?: j.optJSONObject("data")?.optJSONArray("items")
                        ?: j.optJSONArray("data")
                        ?: JSONArray()
                    val out = ArrayList<FnMediaItem>(arr.length())
                    for (i in 0 until arr.length()) {
                        val o = arr.optJSONObject(i) ?: continue
                        val guid = o.optString("guid").ifBlank { o.optString("id") }
                        val title = o.optString("title").ifBlank { o.optString("tv_title") }.ifBlank { o.optString("name") }.ifBlank { "未命名影片" }
                        val type = o.optString("type").ifBlank { "Movie" }
                        val posterRaw = o.optString("poster").ifBlank { o.optString("posters") }.ifBlank { o.optString("cover") }
                        val backdropRaw = o.optString("backdrop").ifBlank { o.optString("still_path") }.ifBlank { posterRaw }
                        val year = o.optString("release_date").ifBlank { o.optString("air_date") }.take(4).ifBlank { o.optString("year") }
                        val rating = o.optString("vote_average").ifBlank { o.optString("rating") }
                        out += FnMediaItem(
                            guid = guid,
                            title = title,
                            subtitle = listOfNotNull(
                                year.takeIf { it.isNotBlank() },
                                rating.takeIf { it.isNotBlank() && it != "0" && it != "0.0" }?.let { "★$it" },
                                if (type.equals("TV", true) || type.equals("Season", true)) "剧集" else "电影",
                            ).joinToString(" · "),
                            type = type,
                            posterUrl = resolveFnImageUrl(base, posterRaw),
                            backdropUrl = resolveFnImageUrl(base, backdropRaw),
                            rating = rating,
                            year = year,
                            overview = o.optString("overview").ifBlank { o.optString("description") },
                            mediaGuid = o.optString("media_guid"),
                        )
                    }
                    return out
                }

                // 若选择“全部影视”且已有媒体库列表，则依次拉取各媒体库并聚合（部分 fnOS 要求必传 parent_guid）
                if (libGuid.isBlank() && fallbackLibGuids.isNotEmpty()) {
                    val merged = mutableListOf<FnMediaItem>()
                    var lastErr: Throwable? = null
                    for (g in fallbackLibGuids.take(5)) {
                        runCatching {
                            val req = JSONObject().apply {
                                put("parent_guid", g)
                                put("ancestor_guid", g)
                                put("exclude_folder", 1)
                                put("sort_column", "sort_title")
                                put("sort_type", "ASC")
                                put("page", 1)
                                put("page_size", 30)
                            }
                            val (j, _) = fnPost(cfg, "/v/api/v1/item/list", req)
                            merged += parseItemsFrom(j)
                        }.onFailure { lastErr = it }
                    }
                    if (merged.isNotEmpty()) return@runCatching merged.distinctBy { it.guid }
                    if (lastErr != null) throw lastErr!!
                }

                val req = JSONObject().apply {
                    put("exclude_folder", 1)
                    put("sort_column", "sort_title")
                    put("sort_type", "ASC")
                    put("page", page)
                    put("page_size", pageSize)
                    if (libGuid.isNotBlank()) {
                        put("parent_guid", libGuid)
                        put("ancestor_guid", libGuid)
                    }
                }
                val (j, _) = fnPost(cfg, "/v/api/v1/item/list", req)
                parseItemsFrom(j)
            }
        }

    suspend fun fetchEpisodes(cfg: FnAccountConfig, item: FnMediaItem): List<FnEpisodeItem> = withContext(Dispatchers.IO) {
        val out = mutableListOf<FnEpisodeItem>()
        // 优先直接查 /v/api/v1/episode/list/{guid}（fntv-electron 真实调用）
        runCatching {
            val j = fnGet(cfg, "/v/api/v1/episode/list/${item.guid}")
            val arr = j.optJSONArray("data") ?: j.optJSONObject("data")?.optJSONArray("list") ?: JSONArray()
            for (e in 0 until arr.length()) {
                val eo = arr.optJSONObject(e) ?: continue
                val sNum = eo.optInt("season_number", 1)
                val eNum = eo.optInt("episode_number", e + 1)
                val epTitle = eo.optString("title").ifBlank { "第${eNum}集" }
                out += FnEpisodeItem(
                    guid = eo.optString("guid"),
                    mediaGuid = eo.optString("media_guid").ifBlank { eo.optString("guid") },
                    name = "第${eNum}集 $epTitle",
                    seasonNumber = sNum,
                    episodeNumber = eNum,
                )
            }
        }
        if (out.isNotEmpty()) return@withContext out

        // 回退：通过 item/list 拉取 parent_guid 子项（季 -> 集）
        runCatching {
            val req = JSONObject().put("parent_guid", item.guid).put("exclude_folder", 1).put("sort_column", "sort_title").put("sort_type", "ASC")
            val (sj, _) = fnPost(cfg, "/v/api/v1/item/list", req)
            val seasons = sj.optJSONObject("data")?.optJSONArray("list") ?: JSONArray()
            for (s in 0 until seasons.length()) {
                val so = seasons.optJSONObject(s) ?: continue
                val sGuid = so.optString("guid")
                val sType = so.optString("type")
                if (sType.equals("Episode", true)) {
                    val eNum = so.optInt("episode_number", s + 1)
                    out += FnEpisodeItem(sGuid, so.optString("media_guid").ifBlank { sGuid }, "第${eNum}集 ${so.optString("title")}", 1, eNum)
                } else if (sGuid.isNotBlank()) {
                    val ej = fnGet(cfg, "/v/api/v1/episode/list/$sGuid")
                    val eps = ej.optJSONArray("data") ?: ej.optJSONObject("data")?.optJSONArray("list") ?: JSONArray()
                    for (e in 0 until eps.length()) {
                        val eo = eps.optJSONObject(e) ?: continue
                        val eNum = eo.optInt("episode_number", e + 1)
                        out += FnEpisodeItem(
                            guid = eo.optString("guid"),
                            mediaGuid = eo.optString("media_guid").ifBlank { eo.optString("guid") },
                            name = "S${s + 1}E${eNum} ${eo.optString("title")}",
                            seasonNumber = s + 1,
                            episodeNumber = eNum,
                        )
                    }
                }
            }
        }
        out
    }

    suspend fun resolveMediaStreamUrl(cfg: FnAccountConfig, itemGuid: String, mediaGuid: String = ""): Result<String> =
        withContext(Dispatchers.IO) {
            runCatching {
                val base = normalizeBaseUrl(cfg.hostUrl)
                val infoRes = runCatching {
                    val (j, _) = fnPost(cfg, "/v/api/v1/play/info", JSONObject().put("item_guid", itemGuid))
                    val data = j.optJSONObject("data")
                    data?.optString("media_guid").orEmpty()
                }.getOrNull().orEmpty()
                val finalMediaGuid = infoRes.ifBlank { mediaGuid }.ifBlank { itemGuid }
                "$base/v/api/v1/media/range/$finalMediaGuid"
            }
        }

    // ──────────────────────── 3. 飞牛相册（原生 API + WebDAV 秒开兜底，不做阻塞深层遍历） ────────────────────────
    suspend fun fetchAlbums(cfg: FnAccountConfig): Result<List<FnAlbum>> = withContext(Dispatchers.IO) {
        val base = normalizeBaseUrl(cfg.hostUrl)
        // 1. 快速尝试飞牛相册原生 API
        val native = runCatching {
            val j = fnGetRaw(cfg, "/p/api/v1/album/list")
            val arr = j.optJSONArray("data")
                ?: j.optJSONObject("data")?.optJSONArray("list")
                ?: JSONArray()
            val out = ArrayList<FnAlbum>(arr.length())
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val id = o.optString("id").ifBlank { o.optString("album_id") }
                val name = o.optString("name").ifBlank { o.optString("title").ifBlank { "相册 ${i + 1}" } }
                val count = o.optInt("count", o.optInt("photo_count", 0))
                val cover = o.optString("cover").ifBlank { o.optString("cover_url") }
                if (id.isNotBlank()) out += FnAlbum(id, name, count, resolveFnImageUrl(base, cover))
            }
            out
        }.getOrNull()
        if (!native.isNullOrEmpty()) return@withContext Result.success(native)

        // 2. WebDAV 秒开兜底：仅请求 1 次根目录 PROPFIND，优先把 Photos/相册/DCIM 排在最前
        val davRoot = listWebDavDir(cfg, "/")
        if (davRoot.isSuccess) {
            val rootEntries = davRoot.getOrDefault(emptyList())
            val foundAlbums = mutableListOf<FnAlbum>()
            val topDirs = rootEntries.filter { it.isDir }.sortedByDescending {
                val n = it.name.lowercase(Locale.ROOT)
                n.contains("photo") || n.contains("相册") || n.contains("dcim") || n.contains("pic") || n.contains("图")
            }
            topDirs.forEach { d ->
                foundAlbums += FnAlbum("dav:${d.href}", d.name, 0, "", true, d.href)
            }
            if (rootEntries.any { it.isImage || it.isVideo } || foundAlbums.isEmpty()) {
                foundAlbums.add(0, FnAlbum("dav:/", "全部照片(根目录)", rootEntries.count { it.isImage || it.isVideo }, "", true, "/"))
            }
            return@withContext Result.success(foundAlbums)
        }
        Result.failure(IllegalStateException("相册读取失败：${davRoot.exceptionOrNull()?.message ?: "请检查飞牛 WebDAV 是否开启"}"))
    }

    suspend fun fetchAlbumPhotos(cfg: FnAccountConfig, album: FnAlbum): Result<List<FnPhotoItem>> = withContext(Dispatchers.IO) {
        if (album.isWebDavFallback) {
            return@withContext listWebDavDir(cfg, album.davPath).map { entries ->
                entries.filter { it.isImage || it.isVideo }.map { e ->
                    FnPhotoItem(e.href, e.name, e.fullUrl, e.fullUrl, e.isVideo, e.lastModified)
                }
            }
        }
        runCatching {
            val base = normalizeBaseUrl(cfg.hostUrl)
            val j = fnGet(cfg, "/p/api/v1/album/photos?album_id=${URLEncoder.encode(album.id, "UTF-8")}&page=1&page_size=80")
            val arr = j.optJSONObject("data")?.optJSONArray("list")
                ?: j.optJSONArray("data")
                ?: JSONArray()
            val out = ArrayList<FnPhotoItem>(arr.length())
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val id = o.optString("id").ifBlank { o.optString("photo_id") }
                val sign = o.optString("sign")
                val name = o.optString("name").ifBlank { o.optString("filename").ifBlank { "照片_${i + 1}" } }
                val thumb = o.optString("thumb_url").ifBlank { o.optString("thumbnail") }
                val full = o.optString("original_url").ifBlank {
                    if (id.isNotBlank() && sign.isNotBlank()) "$base/api/v1/stream/p/t/$id/o/$sign" else thumb
                }
                val isVid = o.optString("type").contains("video", true) || name.lowercase().endsWith(".mp4")
                out += FnPhotoItem(
                    id = id.ifBlank { name },
                    name = name,
                    thumbUrl = resolveFnImageUrl(base, thumb.ifBlank { full }),
                    fullUrl = resolveFnImageUrl(base, full),
                    isVideo = isVid,
                    dateLabel = o.optString("taken_at").ifBlank { o.optString("date") },
                )
            }
            out
        }
    }

    // ──────────────────────── 4. 飞牛本地文件（WebDAV PROPFIND） ────────────────────────
    suspend fun listWebDavDir(cfg: FnAccountConfig, path: String): Result<List<FnFileEntry>> = withContext(Dispatchers.IO) {
        runCatching {
            val davBase = cfg.effectiveWebDavUrl()
            require(davBase.isNotBlank()) { "未配置 WebDAV 地址" }
            val cleanPath = if (path.startsWith("/")) path else "/$path"
            val targetUrl = if (cleanPath.startsWith("http")) cleanPath else davBase + encodeDavPath(cleanPath)
            val propBody = """<?xml version="1.0" encoding="utf-8"?><d:propfind xmlns:d="DAV:"><d:prop><d:resourcetype/><d:getcontentlength/><d:getlastmodified/><d:displayname/></d:prop></d:propfind>"""
            val rb = Request.Builder()
                .url(targetUrl)
                .method("PROPFIND", propBody.toRequestBody(xmlMediaType))
                .header("Depth", "1")
            webDavAuthHeaders(cfg).forEach { (k, v) -> rb.header(k, v) }

            client.newCall(rb.build()).execute().use { resp ->
                if (resp.code == 401 || resp.code == 403) error("WebDAV 鉴权失败（请检查飞牛用户名密码与 WebDAV 权限）")
                if (resp.code !in 200..299 && resp.code != 207) error("WebDAV 请求失败（HTTP ${resp.code}）")
                parseWebDavResponses(davBase, cleanPath, resp.body.string())
            }
        }
    }

    private fun parseWebDavResponses(davBase: String, currentPath: String, xml: String): List<FnFileEntry> {
        val out = mutableListOf<FnFileEntry>()
        val respRegex = Regex("""<(?:[a-zA-Z0-9_-]+:)?response\b[^>]*>(.*?)</(?:[a-zA-Z0-9_-]+:)?response>""", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE))
        val hrefRegex = Regex("""<(?:[a-zA-Z0-9_-]+:)?href\b[^>]*>(.*?)</(?:[a-zA-Z0-9_-]+:)?href>""", RegexOption.IGNORE_CASE)
        val sizeRegex = Regex("""<(?:[a-zA-Z0-9_-]+:)?getcontentlength\b[^>]*>(\d+)</""", RegexOption.IGNORE_CASE)
        val modRegex = Regex("""<(?:[a-zA-Z0-9_-]+:)?getlastmodified\b[^>]*>(.*?)</""", RegexOption.IGNORE_CASE)
        val isDirRegex = Regex("""<(?:[a-zA-Z0-9_-]+:)?collection\s*/?>""", RegexOption.IGNORE_CASE)

        val normCur = currentPath.trimEnd('/').ifBlank { "/" }
        for (m in respRegex.findAll(xml)) {
            val block = m.groupValues[1]
            val rawHref = hrefRegex.find(block)?.groupValues?.getOrNull(1)?.trim() ?: continue
            val hrefPath = runCatching { if (rawHref.startsWith("http")) URI(rawHref).rawPath else rawHref }.getOrDefault(rawHref)
            val decoded = runCatching { URLDecoder.decode(hrefPath, "UTF-8") }.getOrDefault(hrefPath)
            val normHref = decoded.trimEnd('/').ifBlank { "/" }
            if (normHref == normCur) continue

            val isDir = isDirRegex.containsMatchIn(block) || rawHref.endsWith("/")
            val name = normHref.substringAfterLast('/').ifBlank { normHref }
            val size = sizeRegex.find(block)?.groupValues?.getOrNull(1)?.toLongOrNull() ?: 0L
            val mod = modRegex.find(block)?.groupValues?.getOrNull(1)?.trim().orEmpty()
            val fullUrl = if (rawHref.startsWith("http")) rawHref else davBase + hrefPath

            out += FnFileEntry(name, decoded, fullUrl, isDir, size, mod)
        }
        return out.sortedWith(compareByDescending<FnFileEntry> { it.isDir }.thenBy { it.name.lowercase(Locale.ROOT) })
    }

    // ──────────────────────── 5. 带鉴权的异步图片加载 ────────────────────────
    suspend fun loadBitmap(url: String, headers: Map<String, String>, maxDim: Int = 420): Bitmap? =
        withContext(Dispatchers.IO) {
            if (url.isBlank()) return@withContext null
            val cacheKey = "$url@$maxDim"
            imgCache?.get(cacheKey)?.let { return@withContext it }
            runCatching {
                val rb = Request.Builder().url(url)
                headers.forEach { (k, v) -> rb.header(k, v) }
                client.newCall(rb.build()).execute().use { resp ->
                    if (!resp.isSuccessful) return@use null
                    val bytes = resp.body.bytes()
                    val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
                    var sample = 1
                    while (opts.outWidth / sample > maxDim || opts.outHeight / sample > maxDim) sample *= 2
                    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample })
                        ?.also { imgCache?.put(cacheKey, it) }
                }
            }.getOrNull()
        }

    private fun normalizeBaseUrl(raw: String): String {
        val t = raw.trim().trimEnd('/')
        if (t.isBlank()) return ""
        return if (t.startsWith("http://", true) || t.startsWith("https://", true)) t else "http://$t"
    }

    private fun resolveFnImageUrl(base: String, raw: String): String {
        val t = raw.trim()
        if (t.isBlank()) return ""
        if (t.startsWith("http://", true) || t.startsWith("https://", true)) return t
        return if (t.startsWith("/v/")) "$base$t"
        else if (t.startsWith("/")) "$base/v/api/v1/sys/img$t"
        else "$base/v/api/v1/sys/img/$t"
    }

    private fun encodeDavPath(path: String): String =
        path.split('/').joinToString("/") { seg ->
            if (seg.isEmpty()) "" else URLEncoder.encode(seg, "UTF-8").replace("+", "%20")
        }

    fun formatBytes(bytes: Long): String {
        val b = bytes.coerceAtLeast(0L).toDouble()
        return when {
            b >= 1024.0 * 1024 * 1024 -> String.format(Locale.ROOT, "%.2f GB", b / (1024.0 * 1024 * 1024))
            b >= 1024.0 * 1024 -> String.format(Locale.ROOT, "%.1f MB", b / (1024.0 * 1024))
            b >= 1024.0 -> String.format(Locale.ROOT, "%.1f KB", b / 1024.0)
            else -> "$bytes B"
        }
    }
}
