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
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.Locale
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

data class FnAccountConfig(
    val hostUrl: String = "",
    val username: String = "",
    val password: String = "",
    val webDavUrl: String = "",
    val token: String = "",
    val cookie: String = "",
) {
    val isConfigured: Boolean get() = hostUrl.isNotBlank() && username.isNotBlank()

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

data class FnMediaLib(val guid: String, val name: String, val category: String)

data class FnMediaItem(
    val guid: String,
    val title: String,
    val subtitle: String,
    val type: String, // Movie / TV / Episode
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
 * 飞牛 fnOS 统一网络客户端：飞牛影视（/v/api/v1）+ 飞牛相册（/p/api/v1 + WebDAV兜底）+ 飞牛文件（WebDAV）。
 */
object FnApiClient {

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
            .followRedirects(true)
            .build()
    }

    private var imgCache: LruCache<String, Bitmap>? = null

    fun ensureImageCache(isLowEnd: Boolean) {
        if (imgCache != null) return
        val maxKb = if (isLowEnd) 8 * 1024 else 24 * 1024
        imgCache = object : LruCache<String, Bitmap>(maxKb) {
            override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount / 1024
        }
    }

    fun clearImageCache() {
        imgCache?.evictAll()
    }

    fun authHeaders(cfg: FnAccountConfig): Map<String, String> {
        val map = LinkedHashMap<String, String>()
        map["User-Agent"] = "AioTV-FnNAS/1.0"
        if (cfg.token.isNotBlank()) {
            map["Authorization"] = cfg.token
            map["Authx"] = cfg.token
        }
        if (cfg.cookie.isNotBlank()) {
            map["Cookie"] = cfg.cookie
        }
        return map
    }

    fun webDavAuthHeaders(cfg: FnAccountConfig): Map<String, String> {
        val map = LinkedHashMap<String, String>()
        map["User-Agent"] = "AioTV-FnNAS/1.0"
        if (cfg.username.isNotBlank()) {
            val raw = "${cfg.username}:${cfg.password}"
            val b64 = Base64.encodeToString(raw.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
            map["Authorization"] = "Basic $b64"
        }
        return map
    }

    // ──────────────────────── 1. 登录鉴权 ────────────────────────
    suspend fun login(cfg: FnAccountConfig): Result<FnAccountConfig> = withContext(Dispatchers.IO) {
        runCatching {
            val base = normalizeBaseUrl(cfg.hostUrl)
            require(base.isNotBlank()) { "飞牛服务器地址不能为空" }
            val payload = JSONObject().apply {
                put("app_name", "trimemedia-web")
                put("username", cfg.username)
                put("password", cfg.password)
            }.toString()

            val endpoints = listOf("$base/v/api/v1/login", "$base/api/v1/login")
            var token = cfg.token
            var cookie = cfg.cookie
            var mediaOk = false
            var lastErr = ""

            for (ep in endpoints) {
                val req = Request.Builder()
                    .url(ep)
                    .post(payload.toRequestBody(jsonMediaType))
                    .header("User-Agent", "Mozilla/5.0 (Linux; Android TV) AioTV-FnNAS/1.0")
                    .header("Content-Type", "application/json")
                    .build()
                runCatching {
                    client.newCall(req).execute().use { resp ->
                        val body = resp.body.string()
                        val setCookies = resp.headers("Set-Cookie")
                            .map { it.substringBefore(';').trim() }
                            .filter { it.isNotBlank() }
                        if (setCookies.isNotEmpty()) cookie = setCookies.joinToString("; ")
                        val j = runCatching { JSONObject(body) }.getOrNull()
                        val data = j?.optJSONObject("data") ?: j
                        val t = data?.optString("token").orEmpty()
                            .ifBlank { data?.optString("access_token").orEmpty() }
                            .ifBlank { data?.optString("authx").orEmpty() }
                        if (resp.isSuccessful && (t.isNotBlank() || j?.optInt("code", -1) == 0 || cookie.isNotBlank())) {
                            if (t.isNotBlank()) token = t
                            mediaOk = true
                        } else {
                            lastErr = j?.optString("msg").orEmpty()
                                .ifBlank { j?.optString("message").orEmpty() }
                                .ifBlank { "HTTP ${resp.code}" }
                        }
                    }
                }.onFailure { lastErr = it.message ?: "连接失败" }
                if (mediaOk) break
            }

            val updated = cfg.copy(hostUrl = base, token = token, cookie = cookie)
            if (mediaOk) return@runCatching updated

            // 若飞牛影视端口未开启或鉴权不同，测试 WebDAV 是否可直连
            val davTest = listWebDavDir(updated, "/")
            if (davTest.isSuccess) {
                return@runCatching updated
            }
            error("登录失败：$lastErr（如仅使用文件服务，请确认飞牛已开启 WebDAV）")
        }
    }

    // ──────────────────────── 2. 飞牛影视 API ────────────────────────
    suspend fun fetchMediaLibs(cfg: FnAccountConfig): Result<List<FnMediaLib>> = withContext(Dispatchers.IO) {
        runCatching {
            val base = normalizeBaseUrl(cfg.hostUrl)
            val body = apiGet("$base/v/api/v1/mdb/list", authHeaders(cfg))
            val j = JSONObject(body)
            val arr = j.optJSONArray("data")
                ?: j.optJSONObject("data")?.optJSONArray("list")
                ?: JSONArray()
            val out = mutableListOf(FnMediaLib("", "全部影视", "ALL"))
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val guid = o.optString("guid").ifBlank { o.optString("id") }
                val name = o.optString("name").ifBlank { o.optString("title").ifBlank { "媒体库 ${i + 1}" } }
                val cat = o.optString("category").ifBlank { o.optString("type") }
                if (guid.isNotBlank()) out += FnMediaLib(guid, name, cat)
            }
            out
        }
    }

    suspend fun fetchMediaItems(cfg: FnAccountConfig, libGuid: String = "", page: Int = 1, pageSize: Int = 48): Result<List<FnMediaItem>> =
        withContext(Dispatchers.IO) {
            runCatching {
                val base = normalizeBaseUrl(cfg.hostUrl)
                val q = buildString {
                    append("$base/v/api/v1/item/list?page=$page&page_size=$pageSize")
                    if (libGuid.isNotBlank()) append("&ancestor_guid=${URLEncoder.encode(libGuid, "UTF-8")}")
                }
                val body = runCatching { apiGet(q, authHeaders(cfg)) }.getOrElse {
                    // 兼容 POST 形式的 /v/api/v1/item/list
                    val reqJson = JSONObject().apply {
                        put("page", page)
                        put("page_size", pageSize)
                        if (libGuid.isNotBlank()) put("ancestor_guid", libGuid)
                    }.toString()
                    apiPost("$base/v/api/v1/item/list", reqJson, authHeaders(cfg))
                }
                val j = JSONObject(body)
                val arr = j.optJSONObject("data")?.optJSONArray("list")
                    ?: j.optJSONObject("data")?.optJSONArray("items")
                    ?: j.optJSONArray("data")
                    ?: JSONArray()
                val out = ArrayList<FnMediaItem>(arr.length())
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val guid = o.optString("guid").ifBlank { o.optString("id") }
                    val title = o.optString("title").ifBlank { o.optString("name").ifBlank { "未命名影片" } }
                    val type = o.optString("type").ifBlank { "Movie" }
                    val posterRaw = o.optString("poster").ifBlank { o.optString("cover") }
                    val backdropRaw = o.optString("backdrop").ifBlank { posterRaw }
                    val year = o.optString("release_date").take(4).ifBlank { o.optString("year") }
                    val rating = o.optString("vote_average").ifBlank { o.optString("rating") }
                    out += FnMediaItem(
                        guid = guid,
                        title = title,
                        subtitle = listOfNotNull(
                            year.takeIf { it.isNotBlank() },
                            rating.takeIf { it.isNotBlank() && it != "0" }?.let { "★$it" },
                            if (type.equals("TV", true)) "剧集" else "电影",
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
                out
            }
        }

    suspend fun fetchEpisodes(cfg: FnAccountConfig, item: FnMediaItem): List<FnEpisodeItem> = withContext(Dispatchers.IO) {
        val base = normalizeBaseUrl(cfg.hostUrl)
        val out = mutableListOf<FnEpisodeItem>()
        runCatching {
            // 先拉季列表，再拉每季分集
            val seasonBody = apiGet("$base/v/api/v1/season/list/${item.guid}", authHeaders(cfg))
            val sj = JSONObject(seasonBody)
            val seasons = sj.optJSONArray("data") ?: sj.optJSONObject("data")?.optJSONArray("list") ?: JSONArray()
            for (s in 0 until seasons.length()) {
                val so = seasons.optJSONObject(s) ?: continue
                val sGuid = so.optString("guid")
                val sNum = so.optInt("season_number", s + 1)
                if (sGuid.isBlank()) continue
                val epBody = apiGet("$base/v/api/v1/episode/list/$sGuid", authHeaders(cfg))
                val ej = JSONObject(epBody)
                val eps = ej.optJSONArray("data") ?: ej.optJSONObject("data")?.optJSONArray("list") ?: JSONArray()
                for (e in 0 until eps.length()) {
                    val eo = eps.optJSONObject(e) ?: continue
                    val eNum = eo.optInt("episode_number", e + 1)
                    val epTitle = eo.optString("title").ifBlank { "第${eNum}集" }
                    out += FnEpisodeItem(
                        guid = eo.optString("guid"),
                        mediaGuid = eo.optString("media_guid").ifBlank { eo.optString("guid") },
                        name = if (seasons.length() > 1) "S${sNum}E${eNum} $epTitle" else "第${eNum}集 $epTitle",
                        seasonNumber = sNum,
                        episodeNumber = eNum,
                    )
                }
            }
        }
        out
    }

    suspend fun resolveMediaStreamUrl(cfg: FnAccountConfig, itemGuid: String, mediaGuid: String = ""): Result<String> =
        withContext(Dispatchers.IO) {
            runCatching {
                val base = normalizeBaseUrl(cfg.hostUrl)
                // 优先调用 /v/api/v1/play/info 获取播放直链或 media_guid
                val infoRes = runCatching {
                    val reqJson = JSONObject().put("item_guid", itemGuid).toString()
                    val body = apiPost("$base/v/api/v1/play/info", reqJson, authHeaders(cfg))
                    val data = JSONObject(body).optJSONObject("data")
                    val direct = data?.optString("play_url").orEmpty()
                        .ifBlank { data?.optString("url").orEmpty() }
                    val mg = data?.optString("media_guid").orEmpty()
                        .ifBlank { data?.optJSONObject("media")?.optString("guid").orEmpty() }
                    direct to mg
                }.getOrNull()

                val directUrl = infoRes?.first.orEmpty()
                if (directUrl.startsWith("http")) return@runCatching directUrl
                if (directUrl.startsWith("/")) return@runCatching "$base$directUrl"

                val finalMediaGuid = infoRes?.second?.takeIf { it.isNotBlank() }
                    ?: mediaGuid.takeIf { it.isNotBlank() }
                    ?: itemGuid
                "$base/v/api/v1/media/range/$finalMediaGuid"
            }
        }

    // ──────────────────────── 3. 飞牛相册 API（含 WebDAV 兜底） ────────────────────────
    suspend fun fetchAlbums(cfg: FnAccountConfig): Result<List<FnAlbum>> = withContext(Dispatchers.IO) {
        val base = normalizeBaseUrl(cfg.hostUrl)
        // 优先尝试飞牛相册原生 API /p/api/v1/album/list
        val native = runCatching {
            val body = apiGet("$base/p/api/v1/album/list", authHeaders(cfg))
            val j = JSONObject(body)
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
                if (id.isNotBlank()) {
                    out += FnAlbum(id, name, count, resolveFnImageUrl(base, cover))
                }
            }
            out
        }.getOrNull()

        if (!native.isNullOrEmpty()) return@withContext Result.success(native)

        // 兜底：通过飞牛 WebDAV 发现照片目录（Photos / 相册 / 根目录）
        val davRoot = listWebDavDir(cfg, "/")
        if (davRoot.isSuccess) {
            val dirs = davRoot.getOrDefault(emptyList()).filter { it.isDir }
            val photoDirs = dirs.sortedByDescending {
                val n = it.name.lowercase(Locale.ROOT)
                n.contains("photo") || n.contains("相册") || n.contains("dcim") || n.contains("pic") || n.contains("图")
            }
            val albums = photoDirs.map { d ->
                FnAlbum(
                    id = "dav:${d.href}",
                    name = "${d.name}（WebDAV）",
                    count = 0,
                    coverUrl = "",
                    isWebDavFallback = true,
                    davPath = d.href,
                )
            }
            return@withContext Result.success(albums)
        }
        Result.failure(IllegalStateException("无法连接飞牛相册（请确认已登录飞牛账号或已开启 WebDAV）"))
    }

    suspend fun fetchAlbumPhotos(cfg: FnAccountConfig, album: FnAlbum): Result<List<FnPhotoItem>> = withContext(Dispatchers.IO) {
        if (album.isWebDavFallback) {
            return@withContext listWebDavDir(cfg, album.davPath).map { entries ->
                entries.filter { it.isImage || it.isVideo }.map { e ->
                    FnPhotoItem(
                        id = e.href,
                        name = e.name,
                        thumbUrl = e.fullUrl,
                        fullUrl = e.fullUrl,
                        isVideo = e.isVideo,
                        dateLabel = e.lastModified,
                    )
                }
            }
        }
        runCatching {
            val base = normalizeBaseUrl(cfg.hostUrl)
            val body = apiGet("$base/p/api/v1/album/photos?album_id=${URLEncoder.encode(album.id, "UTF-8")}&page=1&page_size=60", authHeaders(cfg))
            val j = JSONObject(body)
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
            val reqBuilder = Request.Builder()
                .url(targetUrl)
                .method("PROPFIND", propBody.toRequestBody(xmlMediaType))
                .header("Depth", "1")
            webDavAuthHeaders(cfg).forEach { (k, v) -> reqBuilder.header(k, v) }

            client.newCall(reqBuilder.build()).execute().use { resp ->
                if (resp.code == 401 || resp.code == 403) error("WebDAV 鉴权失败（请检查飞牛用户名密码与 WebDAV 权限）")
                if (resp.code !in 200..299 && resp.code != 207) error("WebDAV 请求失败（HTTP ${resp.code}）")
                val xml = resp.body.string()
                parseWebDavResponses(davBase, cleanPath, xml)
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
            val hrefPath = runCatching {
                if (rawHref.startsWith("http")) URI(rawHref).rawPath else rawHref
            }.getOrDefault(rawHref)
            val decoded = runCatching { URLDecoder.decode(hrefPath, "UTF-8") }.getOrDefault(hrefPath)
            val normHref = decoded.trimEnd('/').ifBlank { "/" }
            if (normHref == normCur) continue // 跳过目录自身

            val isDir = isDirRegex.containsMatchIn(block) || rawHref.endsWith("/")
            val name = normHref.substringAfterLast('/').ifBlank { normHref }
            val size = sizeRegex.find(block)?.groupValues?.getOrNull(1)?.toLongOrNull() ?: 0L
            val mod = modRegex.find(block)?.groupValues?.getOrNull(1)?.trim().orEmpty()
            val fullUrl = if (rawHref.startsWith("http")) rawHref else davBase + hrefPath

            out += FnFileEntry(
                name = name,
                href = decoded,
                fullUrl = fullUrl,
                isDir = isDir,
                sizeBytes = size,
                lastModified = mod,
            )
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
                    val decOpts = BitmapFactory.Options().apply { inSampleSize = sample }
                    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, decOpts)?.also { bmp ->
                        imgCache?.put(cacheKey, bmp)
                    }
                }
            }.getOrNull()
        }

    private fun apiGet(url: String, headers: Map<String, String>): String {
        val rb = Request.Builder().url(url).get()
        headers.forEach { (k, v) -> rb.header(k, v) }
        client.newCall(rb.build()).execute().use { resp ->
            if (!resp.isSuccessful) error("HTTP ${resp.code}")
            return resp.body.string()
        }
    }

    private fun apiPost(url: String, jsonBody: String, headers: Map<String, String>): String {
        val rb = Request.Builder().url(url).post(jsonBody.toRequestBody(jsonMediaType))
        headers.forEach { (k, v) -> rb.header(k, v) }
        client.newCall(rb.build()).execute().use { resp ->
            if (!resp.isSuccessful) error("HTTP ${resp.code}")
            return resp.body.string()
        }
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
        return if (t.startsWith("/")) "$base$t" else "$base/v/api/v1/sys/img$t"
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
