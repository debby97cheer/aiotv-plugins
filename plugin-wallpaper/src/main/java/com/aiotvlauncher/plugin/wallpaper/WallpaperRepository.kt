package com.aiotvlauncher.plugin.wallpaper

import android.app.WallpaperManager
import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.LruCache
import com.aiotvlauncher.plugin.sdk.AioHostContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream
import java.net.InetAddress
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

internal enum class WallpaperSource(val label: String) {
    CN4K("国内4K"),
    BING("必应4K"),
    WALLHAVEN("Wallhaven"),
    PIXIV("Pixiv"),
    LIVE("动态壁纸"),
    MINE("我的★"),
}

internal data class SubCategory(val key: String, val label: String)

internal enum class OrientationFilter(val label: String) {
    ALL("全部"),
    LANDSCAPE("横屏"),
    PORTRAIT("竖屏"),
}

internal data class WallpaperItem(
    val id: String,
    val title: String,
    val source: String,
    val thumbUrl: String,
    val fullUrl: String,
    val videoUrl: String? = null,
    val width: Int = 0,
    val height: Int = 0,
    val author: String = "",
    val referer: String? = null,
    val downloaded: Boolean = false,
) {
    val isLive: Boolean get() = !videoUrl.isNullOrBlank()
    val resolutionText: String
        get() = when {
            isLive -> "动态 HD"
            width > 0 && height > 0 -> "${width}×${height}"
            else -> "4K"
        }

    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("title", title)
        put("source", source)
        put("thumbUrl", thumbUrl)
        put("fullUrl", fullUrl)
        if (!videoUrl.isNullOrBlank()) put("videoUrl", videoUrl)
        put("width", width)
        put("height", height)
        put("author", author)
        if (!referer.isNullOrBlank()) put("referer", referer)
        put("downloaded", downloaded)
    }

    companion object {
        fun fromJson(o: JSONObject): WallpaperItem? {
            val id = o.optString("id").trim()
            val thumb = o.optString("thumbUrl").trim()
            val full = o.optString("fullUrl").trim()
            if (id.isEmpty() || thumb.isEmpty() || full.isEmpty()) return null
            return WallpaperItem(
                id = id,
                title = o.optString("title", "壁纸"),
                source = o.optString("source", ""),
                thumbUrl = thumb,
                fullUrl = full,
                videoUrl = o.optString("videoUrl").takeIf { it.isNotBlank() },
                width = o.optInt("width", 0),
                height = o.optInt("height", 0),
                author = o.optString("author", ""),
                referer = o.optString("referer").takeIf { it.isNotBlank() },
                downloaded = o.optBoolean("downloaded", false),
            )
        }
    }
}

/**
 * 阿里 DoH 防 DNS 污染解析器：解决国内直连 wallhaven.cc / lolicon / mixkit 等域名时
 * 运营商返回 31.13.x.x 等污染假 IP 导致 12 秒超时的问题。
 */
private object DohCompatDns : Dns {
    private val dohClient = OkHttpClient.Builder()
        .connectTimeout(4, TimeUnit.SECONDS)
        .readTimeout(4, TimeUnit.SECONDS)
        .build()
    private val cache = ConcurrentHashMap<String, List<InetAddress>>()

    override fun lookup(hostname: String): List<InetAddress> {
        val sys = runCatching { Dns.SYSTEM.lookup(hostname) }.getOrNull().orEmpty()
        // 挂 Clash/Mihomo 透明代理时系统返回 198.18.x.x fake-IP，必须原样放行给代理，绝不能用 DoH 覆盖！
        val isProxyFakeIp = sys.any { it.hostAddress.orEmpty().startsWith("198.18.") }
        if (isProxyFakeIp) return sys
        // 检测是否命中常见运营商 DNS 污染段（31.13.x.x / 69.171.x.x / 157.240.x.x 等）
        val looksPoisoned = sys.any { addr ->
            val ip = addr.hostAddress.orEmpty()
            ip.startsWith("31.13.") || ip.startsWith("69.171.") || ip.startsWith("157.240.")
        }
        if (sys.isNotEmpty() && !looksPoisoned) return sys

        cache[hostname]?.let { if (it.isNotEmpty()) return it }
        val resolved = queryAliDoh(hostname)
        if (resolved.isNotEmpty()) {
            cache[hostname] = resolved
            return resolved
        }
        return if (sys.isNotEmpty()) sys else Dns.SYSTEM.lookup(hostname)
    }

    private fun queryAliDoh(host: String): List<InetAddress> = runCatching {
        val url = "https://223.5.5.5/resolve?name=${URLEncoder.encode(host, "UTF-8")}&type=A"
        val req = Request.Builder().url(url).get().build()
        dohClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return@use emptyList()
            val arr = JSONObject(resp.body?.string().orEmpty()).optJSONArray("Answer") ?: return@use emptyList()
            val out = ArrayList<InetAddress>()
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                if (o.optInt("type") == 1) {
                    val ip = o.optString("data").trim()
                    if (ip.isNotEmpty()) runCatching { out += InetAddress.getByName(ip) }
                }
            }
            out
        }
    }.getOrDefault(emptyList())
}

internal object WallpaperRepository {

    private const val UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36"
    private const val PREF_FAVS = "wallpaper_favorites_v1"
    private const val PREF_DOWNLOADS = "wallpaper_downloads_v1"

    /** 优先复用宿主 TlsCompat.builder()（自动跟随 App 设置的代理与 TLS 兼容），并拉高单域名并发与连接复用池，解决 16 宫格排队慢的问题。 */
    val http: OkHttpClient by lazy {
        val builder = runCatching {
            val cls = Class.forName("com.aiotvlauncher.data.net.TlsCompat")
            val inst = cls.getField("INSTANCE").get(null)
            cls.getMethod("builder").invoke(inst) as? OkHttpClient.Builder
        }.getOrNull() ?: OkHttpClient.Builder()
        val dispatcher = Dispatcher().apply {
            maxRequests = 64
            maxRequestsPerHost = 16
        }
        builder
            .dns(DohCompatDns)
            .dispatcher(dispatcher)
            .connectionPool(ConnectionPool(20, 5, TimeUnit.MINUTES))
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(25, TimeUnit.SECONDS)
            .followRedirects(true)
            .build()
    }

    /** 磁盘缩略图缓存（最多保留约 120 张压缩图，切换 Tab / 翻回旧页直接 0ms 读盘秒显）。 */
    fun loadThumbnailBitmap(context: Context, url: String, referer: String?, maxSide: Int): Bitmap? {
        thumbCache.get(url)?.takeIf { !it.isRecycled }?.let { return it }
        val cacheDir = File(context.cacheDir, "wallpaper_thumbs").apply { mkdirs() }
        val diskFile = File(cacheDir, "${url.hashCode().toUInt().toString(16)}_${maxSide}.jpg")
        if (diskFile.isFile && diskFile.length() > 512L) {
            val fromDisk = runCatching {
                BitmapFactory.decodeFile(
                    diskFile.absolutePath,
                    BitmapFactory.Options().apply { inPreferredConfig = Bitmap.Config.RGB_565 },
                )
            }.getOrNull()
            if (fromDisk != null) {
                thumbCache.put(url, fromDisk)
                return fromDisk
            }
        }
        val bytes = fetchBytes(url, referer)
        val bmp = decodeScaledBitmap(bytes, maxSide) ?: return null
        thumbCache.put(url, bmp)
        runCatching {
            diskFile.outputStream().use { out ->
                bmp.compress(Bitmap.CompressFormat.JPEG, 82, out)
            }
            val files = cacheDir.listFiles()
            if (files != null && files.size > 140) {
                files.sortedBy { it.lastModified() }.take(files.size - 110).forEach { runCatching { it.delete() } }
            }
        }
        return bmp
    }

    /** 各平台专属细分分类 */
    fun subCategoriesFor(source: WallpaperSource): List<SubCategory> = when (source) {
        WallpaperSource.CN4K -> listOf(
            SubCategory("36", "4K专区"),
            SubCategory("9", "风景大片"),
            SubCategory("26", "动漫卡通"),
            SubCategory("5", "游戏壁纸"),
            SubCategory("15", "小清新"),
            SubCategory("12", "汽车天下"),
            SubCategory("10", "炫酷时尚"),
            SubCategory("14", "萌宠动物"),
            SubCategory("7", "影视剧照"),
            SubCategory("6", "美女模特"),
        )
        WallpaperSource.BING -> listOf(
            SubCategory("latest", "最新精选"),
            SubCategory("archive", "历史4K存档"),
        )
        WallpaperSource.WALLHAVEN -> listOf(
            SubCategory("general", "综合4K"),
            SubCategory("anime", "二次元"),
            SubCategory("people", "人物写真"),
            SubCategory("random", "随机发现"),
        )
        WallpaperSource.PIXIV -> listOf(
            SubCategory("", "热门精选"),
            SubCategory("风景", "风景插画"),
            SubCategory("少女", "二次元少女"),
            SubCategory("星空", "星空夜景"),
            SubCategory("赛博朋克", "赛博朋克"),
            SubCategory("白发", "纯白唯美"),
        )
        WallpaperSource.LIVE -> listOf(
            SubCategory("nature", "自然风景"),
            SubCategory("sky", "云海天空"),
            SubCategory("sea", "海洋浪花"),
            SubCategory("city", "城市光影"),
            SubCategory("mountain", "雪山群峰"),
        )
        WallpaperSource.MINE -> listOf(
            SubCategory("all", "全部"),
            SubCategory("fav", "已收藏 ★"),
            SubCategory("dl", "已下载"),
        )
    }

    private val listCache = ConcurrentHashMap<String, List<WallpaperItem>>()

    val thumbCache: LruCache<String, Bitmap> = object : LruCache<String, Bitmap>(32 * 1024) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount / 1024
    }

    @Volatile
    private var bingArchiveCache: List<WallpaperItem>? = null

    private val favItems = LinkedHashMap<String, WallpaperItem>()
    private val downloadItems = LinkedHashMap<String, WallpaperItem>()
    @Volatile
    private var prefsLoaded = false

    /** 默认进入国内直连秒开的「国内4K」源，避免未挂代理的用户一进页就遇到海外源超时。 */
    var lastSource: WallpaperSource = WallpaperSource.CN4K
    var lastOrientation: OrientationFilter = OrientationFilter.ALL
    val subCatBySource = ConcurrentHashMap<WallpaperSource, String>()
    val pageBySource = ConcurrentHashMap<WallpaperSource, Int>()

    fun currentSubCatFor(source: WallpaperSource): String =
        subCatBySource[source] ?: subCategoriesFor(source).first().key

    fun setSubCatFor(source: WallpaperSource, key: String) {
        subCatBySource[source] = key
    }

    fun currentPageFor(source: WallpaperSource): Int = pageBySource[source] ?: 1

    fun setPageFor(source: WallpaperSource, page: Int) {
        pageBySource[source] = page.coerceAtLeast(1)
    }

    fun ensurePrefsLoaded(host: AioHostContext) {
        if (prefsLoaded) return
        synchronized(this) {
            if (prefsLoaded) return
            parseItemList(host.getPreference(PREF_FAVS, "")).forEach { favItems[it.id] = it }
            parseItemList(host.getPreference(PREF_DOWNLOADS, "")).forEach { downloadItems[it.id] = it.copy(downloaded = true) }
            prefsLoaded = true
        }
    }

    fun isFavorite(id: String): Boolean = synchronized(this) { favItems.containsKey(id) }
    fun isDownloaded(id: String): Boolean = synchronized(this) { downloadItems.containsKey(id) }

    fun toggleFavorite(host: AioHostContext, item: WallpaperItem): Boolean {
        ensurePrefsLoaded(host)
        val added: Boolean
        synchronized(this) {
            if (favItems.containsKey(item.id)) {
                favItems.remove(item.id)
                added = false
            } else {
                val copy = LinkedHashMap<String, WallpaperItem>()
                copy[item.id] = item
                copy.putAll(favItems)
                favItems.clear()
                favItems.putAll(copy)
                added = true
            }
            host.putPreference(PREF_FAVS, serializeItemList(favItems.values))
        }
        return added
    }

    fun recordDownloaded(host: AioHostContext, item: WallpaperItem) {
        ensurePrefsLoaded(host)
        synchronized(this) {
            val copy = LinkedHashMap<String, WallpaperItem>()
            copy[item.id] = item.copy(downloaded = true)
            copy.putAll(downloadItems)
            downloadItems.clear()
            downloadItems.putAll(copy)
            host.putPreference(PREF_DOWNLOADS, serializeItemList(downloadItems.values))
        }
    }

    fun getMineItems(host: AioHostContext, subCat: String, orientation: OrientationFilter): List<WallpaperItem> {
        ensurePrefsLoaded(host)
        val merged = LinkedHashMap<String, WallpaperItem>()
        synchronized(this) {
            if (subCat != "dl") {
                favItems.values.forEach { merged[it.id] = it.copy(downloaded = downloadItems.containsKey(it.id)) }
            }
            if (subCat != "fav") {
                downloadItems.values.forEach { item ->
                    if (!merged.containsKey(item.id)) merged[item.id] = item.copy(downloaded = true)
                }
            }
        }
        return merged.values.filter { matchesOrientation(it, orientation) }
    }

    private fun parseItemList(raw: String): List<WallpaperItem> {
        if (raw.isBlank()) return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            (0 until arr.length()).mapNotNull { i ->
                arr.optJSONObject(i)?.let { WallpaperItem.fromJson(it) }
            }
        }.getOrDefault(emptyList())
    }

    private fun serializeItemList(items: Collection<WallpaperItem>): String {
        val arr = JSONArray()
        items.take(200).forEach { arr.put(it.toJson()) }
        return arr.toString()
    }

    private fun matchesOrientation(item: WallpaperItem, orientation: OrientationFilter): Boolean = when (orientation) {
        OrientationFilter.ALL -> true
        OrientationFilter.LANDSCAPE -> item.width == 0 || item.height == 0 || item.width >= item.height
        OrientationFilter.PORTRAIT -> item.width > 0 && item.height > 0 && item.height > item.width
    }

    private fun cacheKey(source: WallpaperSource, subCat: String, orientation: OrientationFilter, page: Int): String =
        "${source.name}|$subCat|${orientation.name}|$page"

    fun getCached(source: WallpaperSource, subCat: String, orientation: OrientationFilter, page: Int): List<WallpaperItem>? {
        if (source == WallpaperSource.MINE) return null
        return listCache[cacheKey(source, subCat, orientation, page)]
    }

    fun invalidate(source: WallpaperSource, subCat: String, orientation: OrientationFilter, page: Int) {
        listCache.remove(cacheKey(source, subCat, orientation, page))
        if (source == WallpaperSource.BING) bingArchiveCache = null
    }

    suspend fun fetch(
        host: AioHostContext,
        source: WallpaperSource,
        subCat: String,
        orientation: OrientationFilter,
        page: Int,
        forceRefresh: Boolean = false,
    ): List<WallpaperItem> = withContext(Dispatchers.IO) {
        if (source == WallpaperSource.MINE) {
            return@withContext getMineItems(host, subCat, orientation)
        }
        val key = cacheKey(source, subCat, orientation, page)
        if (!forceRefresh) {
            listCache[key]?.let { if (it.isNotEmpty()) return@withContext it }
        }
        val list = when (source) {
            WallpaperSource.CN4K -> fetchCn360(subCat, page)
            WallpaperSource.BING -> fetchBingPaged(subCat, page)
            WallpaperSource.WALLHAVEN -> fetchWallhaven(subCat, orientation, page)
            WallpaperSource.PIXIV -> fetchPixivFullPage(subCat, orientation)
            WallpaperSource.LIVE -> fetchMixkitLiveVideos(subCat, page)
            WallpaperSource.MINE -> getMineItems(host, subCat, orientation)
        }
        if (list.isNotEmpty()) {
            listCache[key] = list
        }
        list
    }

    private fun getText(url: String, referer: String? = null): String {
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", UA)
            .apply { if (!referer.isNullOrBlank()) header("Referer", referer) }
            .get()
            .build()
        http.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) error("HTTP ${resp.code}")
            return resp.body?.string().orEmpty()
        }
    }

    fun fetchBytes(url: String, referer: String? = null): ByteArray {
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", UA)
            .apply { if (!referer.isNullOrBlank()) header("Referer", referer) }
            .get()
            .build()
        http.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) error("HTTP ${resp.code}")
            return resp.body?.bytes() ?: error("空响应")
        }
    }

    /** 国内直连 360 官方 4K 高清壁纸 CDN（毫秒级出图，支持 10 大细分分类与无限翻页） */
    private fun fetchCn360(cid: String, page: Int): List<WallpaperItem> {
        val start = ((page - 1) * 16).coerceAtLeast(0)
        val url = "http://wallpaper.apc.360.cn/index.php?c=WallPaper&a=getAppsByCategory&cid=$cid&start=$start&count=16&from=360chrome"
        val json = JSONObject(getText(url))
        val arr = json.optJSONArray("data") ?: return emptyList()
        val catLabel = subCategoriesFor(WallpaperSource.CN4K).firstOrNull { it.key == cid }?.label ?: "国内4K"
        val out = ArrayList<WallpaperItem>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val id = o.optString("id").ifBlank { "${cid}_${start}_$i" }
            val full = o.optString("url").trim()
            if (full.isBlank()) continue
            val thumb = o.optString("img_1024_768")
                .ifBlank { o.optString("url_thumb") }
                .ifBlank { o.optString("url_mid") }
                .ifBlank { full }
            val res = o.optString("resolution").split("x", "X", "×")
            val w = res.getOrNull(0)?.trim()?.toIntOrNull() ?: 1920
            val h = res.getOrNull(1)?.trim()?.toIntOrNull() ?: 1080
            val rawTag = o.optString("utag").trim()
            val title = rawTag.ifBlank { "$catLabel #$id" }
            out += WallpaperItem(
                id = "cn360_$id",
                title = title,
                source = "国内4K · $catLabel",
                thumbUrl = thumb,
                fullUrl = full,
                width = w,
                height = h,
            )
        }
        return out
    }

    private suspend fun fetchBingPaged(subCat: String, page: Int): List<WallpaperItem> = coroutineScope {
        val pageSize = 16
        if (subCat == "latest" && page == 1) {
            val d1 = async(Dispatchers.IO) { runCatching { fetchBingChunk(0, "zh-CN") }.getOrDefault(emptyList()) }
            val d2 = async(Dispatchers.IO) { runCatching { fetchBingChunk(8, "zh-CN") }.getOrDefault(emptyList()) }
            val official = (d1.await() + d2.await()).distinctBy { it.fullUrl }
            if (official.size >= pageSize) return@coroutineScope official.take(pageSize)
            val archive = loadBingArchive()
            return@coroutineScope (official + archive).distinctBy { it.fullUrl }.take(pageSize)
        }
        val archive = loadBingArchive()
        if (archive.isEmpty()) return@coroutineScope emptyList()
        val start = ((page - 1) * pageSize).coerceAtMost((archive.size - 1).coerceAtLeast(0))
        archive.drop(start).take(pageSize)
    }

    private fun loadBingArchive(): List<WallpaperItem> {
        bingArchiveCache?.let { if (it.isNotEmpty()) return it }
        val rawPath = "https://raw.githubusercontent.com/niumoo/bing-wallpaper/main/bing-wallpaper.md"
        val candidates = listOf(
            "https://gh-proxy.com/$rawPath",
            "https://ghfast.top/$rawPath",
            rawPath,
        )
        var text = ""
        for (u in candidates) {
            val got = runCatching { getText(u) }.getOrNull()
            if (!got.isNullOrBlank() && got.contains("cn.bing.com/th?id=")) {
                text = got
                break
            }
        }
        if (text.isBlank()) return emptyList()
        val regex = Regex("""^(\d{4}-\d{2}-\d{2})\s*\|\s*\[([^\]]+)\]\((https://cn\.bing\.com/th\?id=[^)\s]+)\)""")
        val out = ArrayList<WallpaperItem>(1200)
        text.lineSequence().forEach { line ->
            val m = regex.find(line.trim()) ?: return@forEach
            val date = m.groupValues[1]
            val rawTitle = m.groupValues[2]
            val fullUrl = m.groupValues[3]
            val title = rawTitle.substringBefore("(").trim().ifBlank { "必应历史壁纸 $date" }
            val author = rawTitle.substringAfter("(", "").substringBefore(")")
            val thumbUrl = fullUrl
                .replace("_UHD.jpg", "_800x480.jpg")
                .replace("w=3840&h=2160", "w=800&h=480")
            out += WallpaperItem(
                id = "bing_hist_${date}_${fullUrl.hashCode()}",
                title = "$title ($date)",
                source = "微软必应 4K",
                thumbUrl = thumbUrl,
                fullUrl = fullUrl,
                width = 3840,
                height = 2160,
                author = author,
                referer = "https://cn.bing.com/",
            )
        }
        if (out.isNotEmpty()) bingArchiveCache = out
        return out
    }

    private fun fetchBingChunk(idx: Int, mkt: String): List<WallpaperItem> {
        val url = "https://cn.bing.com/HPImageArchive.aspx?format=js&idx=$idx&n=8&uhd=1&uhdwidth=3840&uhdheight=2160&mkt=$mkt"
        val json = JSONObject(getText(url, "https://cn.bing.com/"))
        val arr = json.optJSONArray("images") ?: return emptyList()
        val out = ArrayList<WallpaperItem>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val urlBase = o.optString("urlbase")
            val rawUrl = o.optString("url")
            val full = if (urlBase.isNotBlank()) {
                "https://cn.bing.com${urlBase}_UHD.jpg"
            } else if (rawUrl.startsWith("http")) rawUrl else "https://cn.bing.com$rawUrl"
            val thumb = if (urlBase.isNotBlank()) {
                "https://cn.bing.com${urlBase}_800x480.jpg"
            } else full
            val title = o.optString("title").ifBlank {
                o.optString("copyright").substringBefore("(").trim().ifBlank { "必应每日壁纸" }
            }
            val author = o.optString("copyright").substringAfter("(", "").substringBefore(")")
            out += WallpaperItem(
                id = "bing_${mkt}_${o.optString("hsh", "$idx-$i")}",
                title = title,
                source = "微软必应 4K",
                thumbUrl = thumb,
                fullUrl = full,
                width = 3840,
                height = 2160,
                author = author,
                referer = "https://cn.bing.com/",
            )
        }
        return out
    }

    private fun fetchWallhaven(
        subCat: String,
        orientation: OrientationFilter,
        page: Int,
    ): List<WallpaperItem> {
        val cat = when (subCat) {
            "anime" -> "010"
            "people" -> "001"
            else -> "100"
        }
        val sort = if (subCat == "random") "random" else "toplist&topRange=1M"
        val ratios = when (orientation) {
            OrientationFilter.LANDSCAPE -> "&ratios=16x9,16x10,21x9"
            OrientationFilter.PORTRAIT -> "&ratios=9x16,9x18,10x16"
            OrientationFilter.ALL -> ""
        }
        val url = "https://wallhaven.cc/api/v1/search?categories=$cat&purity=100&sorting=$sort&atleast=1920x1080$ratios&page=$page"
        val json = JSONObject(getText(url, "https://wallhaven.cc/"))
        val arr = json.optJSONArray("data") ?: return emptyList()
        val out = ArrayList<WallpaperItem>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val id = o.optString("id")
            val full = o.optString("path")
            val thumbs = o.optJSONObject("thumbs")
            val thumb = thumbs?.optString("large").orEmpty().ifBlank { thumbs?.optString("original").orEmpty() }.ifBlank { full }
            if (full.isBlank()) continue
            val w = o.optInt("dimension_x", 0)
            val h = o.optInt("dimension_y", 0)
            out += WallpaperItem(
                id = "wh_$id",
                title = "Wallhaven #$id",
                source = "Wallhaven 4K",
                thumbUrl = thumb,
                fullUrl = full,
                width = w,
                height = h,
                author = o.optString("category", ""),
                referer = "https://wallhaven.cc/",
            )
        }
        return out
    }

    private suspend fun fetchPixivFullPage(tag: String, orientation: OrientationFilter): List<WallpaperItem> = coroutineScope {
        val batchCount = if (orientation == OrientationFilter.ALL) 1 else 3
        val loliconJobs = (0 until batchCount).map {
            async(Dispatchers.IO) { runCatching { fetchLoliconBatch(tag, orientation) }.getOrDefault(emptyList()) }
        }
        val waifuJob = async(Dispatchers.IO) {
            if (orientation == OrientationFilter.ALL && tag.isNotBlank()) emptyList()
            else runCatching { fetchWaifuBatch(orientation) }.getOrDefault(emptyList())
        }
        val combined = (loliconJobs.awaitAll().flatten() + waifuJob.await())
            .distinctBy { it.id }
            .take(16)
        if (combined.isNotEmpty()) return@coroutineScope combined
        runCatching { fetchWaifuBatch(orientation) }.getOrDefault(emptyList())
    }

    private fun fetchLoliconBatch(tag: String, orientation: OrientationFilter): List<WallpaperItem> {
        val tagParam = if (tag.isNotBlank()) "&tag=${URLEncoder.encode(tag, "UTF-8")}" else ""
        val url = "https://api.lolicon.app/setu/v2?r18=0&num=20&size=original&size=regular$tagParam"
        val json = JSONObject(getText(url))
        val arr = json.optJSONArray("data") ?: return emptyList()
        val list = ArrayList<WallpaperItem>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val urls = o.optJSONObject("urls") ?: continue
            val full = urls.optString("original").ifBlank { urls.optString("regular") }
            val thumb = urls.optString("regular").ifBlank { full }
            if (full.isBlank()) continue
            val w = o.optInt("width", 0)
            val h = o.optInt("height", 0)
            if (orientation == OrientationFilter.LANDSCAPE && w > 0 && h > 0 && w < h) continue
            if (orientation == OrientationFilter.PORTRAIT && w > 0 && h > 0 && h < w) continue
            list += WallpaperItem(
                id = "pixiv_${o.optLong("pid", i.toLong())}_${o.optInt("p", 0)}",
                title = o.optString("title", "Pixiv 作品"),
                source = if (tag.isNotBlank()) "Pixiv · $tag" else "Pixiv",
                thumbUrl = thumb,
                fullUrl = full,
                width = w,
                height = h,
                author = o.optString("author", ""),
            )
        }
        return list
    }

    private fun fetchWaifuBatch(orientation: OrientationFilter): List<WallpaperItem> {
        val orientParam = when (orientation) {
            OrientationFilter.LANDSCAPE -> "&orientation=LANDSCAPE"
            OrientationFilter.PORTRAIT -> "&orientation=PORTRAIT"
            OrientationFilter.ALL -> ""
        }
        val json = JSONObject(getText("https://api.waifu.im/search?many=true&is_nsfw=false$orientParam"))
        val arr = json.optJSONArray("images") ?: return emptyList()
        val out = ArrayList<WallpaperItem>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val full = o.optString("url")
            if (full.isBlank()) continue
            val thumb = o.optString("preview_url").ifBlank { full }
            out += WallpaperItem(
                id = "waifu_${o.optString("image_id", "$i")}",
                title = o.optJSONArray("tags")?.optJSONObject(0)?.optString("name").orEmpty().ifBlank { "二次元精选" },
                source = "Pixiv / 二次元",
                thumbUrl = thumb,
                fullUrl = full,
                width = o.optInt("width", 0),
                height = o.optInt("height", 0),
            )
        }
        return out
    }

    private fun fetchMixkitLiveVideos(slug: String, page: Int): List<WallpaperItem> {
        val cnCat = subCategoriesFor(WallpaperSource.LIVE).firstOrNull { it.key == slug }?.label ?: "自然风景"
        val pageUrl = if (page <= 1) {
            "https://mixkit.co/free-stock-video/$slug/"
        } else {
            "https://mixkit.co/free-stock-video/$slug/?page=$page"
        }
        val scraped = runCatching {
            val html = getText(pageUrl, "https://mixkit.co/")
            val idMatches = Regex("""assets\.mixkit\.co/videos/(\d+)/\1-(?:thumb-\d+-\d+\.jpg|\d+\.mp4)""")
                .findAll(html)
                .map { it.groupValues[1] }
                .distinct()
                .take(16)
                .toList()
            val titleById = HashMap<String, String>()
            val cardRegex = Regex("""href="/free-stock-video/([^"/]+)-(\d+)/"[^>]*>""")
            cardRegex.findAll(html).forEach { m ->
                val rawSlug = m.groupValues[1]
                val vidId = m.groupValues[2]
                if (!titleById.containsKey(vidId)) {
                    titleById[vidId] = rawSlug.replace('-', ' ').replaceFirstChar { it.uppercaseChar() }
                }
            }
            idMatches.mapIndexed { idx, vidId ->
                val title = titleById[vidId] ?: "$cnCat 动态 #${idx + 1}"
                WallpaperItem(
                    id = "live_mk_$vidId",
                    title = title,
                    source = "Mixkit $cnCat",
                    thumbUrl = "https://assets.mixkit.co/videos/$vidId/$vidId-thumb-720-0.jpg",
                    fullUrl = "https://assets.mixkit.co/videos/$vidId/$vidId-thumb-720-0.jpg",
                    videoUrl = "https://assets.mixkit.co/videos/$vidId/$vidId-720.mp4",
                    width = 1280,
                    height = 720,
                    author = "Mixkit HD",
                )
            }
        }.getOrDefault(emptyList())
        if (scraped.isNotEmpty()) return scraped

        fun mk(id: String, title: String) = WallpaperItem(
            id = "live_mk_$id",
            title = title,
            source = "Mixkit 风景",
            thumbUrl = "https://assets.mixkit.co/videos/$id/$id-thumb-720-0.jpg",
            fullUrl = "https://assets.mixkit.co/videos/$id/$id-thumb-720-0.jpg",
            videoUrl = "https://assets.mixkit.co/videos/$id/$id-720.mp4",
            width = 1280,
            height = 720,
            author = "Mixkit HD",
        )
        return listOf(
            mk("2213", "山涧瀑布流水"),
            mk("4078", "金色海滩浪花"),
            mk("1918", "草原云海延时"),
            mk("41573", "绿林风吹树梢"),
            mk("2457", "傍晚城市天空"),
            mk("4056", "晴空橙色热气球"),
            mk("32960", "科幻蓝光通道"),
            mk("4075", "自然山谷风貌"),
        )
    }

    suspend fun saveToLocal(
        context: Context,
        host: AioHostContext,
        item: WallpaperItem,
    ): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val isVid = item.isLive && !item.videoUrl.isNullOrBlank()
            val targetUrl = if (isVid) item.videoUrl!! else item.fullUrl
            val bytes = fetchBytes(targetUrl, item.referer)
            val ext = when {
                isVid -> "mp4"
                targetUrl.contains(".png", true) -> "png"
                targetUrl.contains(".webp", true) -> "webp"
                else -> "jpg"
            }
            val mime = when (ext) {
                "mp4" -> "video/mp4"
                "png" -> "image/png"
                "webp" -> "image/webp"
                else -> "image/jpeg"
            }
            val safeName = "AioTV_${item.id.replace(Regex("[^a-zA-Z0-9_-]"), "_")}_${System.currentTimeMillis() % 10000}.$ext"

            val savedPath = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val collection = if (isVid) {
                    MediaStore.Video.Media.EXTERNAL_CONTENT_URI
                } else {
                    MediaStore.Images.Media.EXTERNAL_CONTENT_URI
                }
                val relDir = if (isVid) {
                    Environment.DIRECTORY_MOVIES + "/AioTVWallpapers"
                } else {
                    Environment.DIRECTORY_PICTURES + "/AioTVWallpapers"
                }
                val values = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, safeName)
                    put(MediaStore.MediaColumns.MIME_TYPE, mime)
                    put(MediaStore.MediaColumns.RELATIVE_PATH, relDir)
                }
                val uri = context.contentResolver.insert(collection, values)
                    ?: error("无法写入系统媒体库")
                context.contentResolver.openOutputStream(uri)?.use { it.write(bytes) }
                    ?: error("无法打开输出流")
                "$relDir/$safeName"
            } else {
                @Suppress("DEPRECATION")
                val baseDir = Environment.getExternalStoragePublicDirectory(
                    if (isVid) Environment.DIRECTORY_MOVIES else Environment.DIRECTORY_PICTURES,
                )
                val dir = File(baseDir, "AioTVWallpapers").apply { mkdirs() }
                val outFile = File(dir, safeName)
                outFile.writeBytes(bytes)
                outFile.absolutePath
            }
            recordDownloaded(host, item)
            savedPath
        }
    }

    suspend fun applyToDesktopWallpaper(
        context: Context,
        host: AioHostContext,
        item: WallpaperItem,
        onProgress: (String) -> Unit = {},
    ): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            if (item.isLive && !item.videoUrl.isNullOrBlank()) {
                val msg = applyLiveVideoToDesktop(context, item, onProgress)
                recordDownloaded(host, item)
                return@runCatching msg
            }
            onProgress("正在下载高清原图…")
            val bytes = fetchBytes(item.fullUrl, item.referer)
            var appliedToAerial = false
            runCatching {
                val cls = context.classLoader.loadClass("app.orchard.tv.wallpaper.Wallpapers")
                val instance = cls.getField("INSTANCE").get(null)
                val addPhoto = cls.methods.firstOrNull {
                    it.name == "addPhoto" && it.parameterTypes.size == 2 &&
                        InputStream::class.java.isAssignableFrom(it.parameterTypes[0])
                }
                if (addPhoto != null) {
                    val result = kotlin.coroutines.suspendCoroutine<Any?> { cont ->
                        val ret = addPhoto.invoke(instance, ByteArrayInputStream(bytes), cont)
                        if (ret != kotlin.coroutines.intrinsics.COROUTINE_SUSPENDED) {
                            cont.resumeWith(Result.success(ret))
                        }
                    }
                    if (result != null) appliedToAerial = true
                }
            }
            runCatching {
                val bmp = decodeScaledBitmap(bytes, 2560)
                if (bmp != null) {
                    val wm = WallpaperManager.getInstance(context.applicationContext)
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                        wm.setBitmap(bmp, null, true, WallpaperManager.FLAG_SYSTEM)
                    } else {
                        wm.setBitmap(bmp)
                    }
                    bmp.recycle()
                }
            }
            recordDownloaded(host, item)
            if (appliedToAerial) "已设为「应用」桌面壁纸，切回应用页即可生效" else "已设为系统壁纸"
        }
    }

    suspend fun fetchPreviewVideoFile(context: Context, item: WallpaperItem): File? = withContext(Dispatchers.IO) {
        val rawUrl = item.videoUrl ?: return@withContext null
        val previewDir = File(context.cacheDir, "wp_vid_preview").apply { mkdirs() }
        val cached = File(previewDir, "${item.id.replace(Regex("[^a-zA-Z0-9_-]"), "_")}.mp4")
        if (cached.isFile && cached.length() > 10_000L) return@withContext cached

        val fastUrl = rawUrl.replace("-720.mp4", "-360.mp4").replace("-1080.mp4", "-360.mp4")
        val candidates = listOf(fastUrl, rawUrl).distinct()
        val tmp = File(previewDir, "tmp_${System.currentTimeMillis()}.mp4")
        try {
            for (u in candidates) {
                val ok = runCatching {
                    val req = Request.Builder().url(u).header("User-Agent", UA).get().build()
                    http.newCall(req).execute().use { resp ->
                        if (!resp.isSuccessful) return@use false
                        val body = resp.body ?: return@use false
                        body.byteStream().use { input ->
                            tmp.outputStream().use { out -> input.copyTo(out) }
                        }
                        tmp.length() > 10_000L
                    }
                }.getOrDefault(false)
                if (ok) {
                    tmp.copyTo(cached, overwrite = true)
                    return@withContext cached
                }
            }
            null
        } finally {
            runCatching { tmp.delete() }
        }
    }

    private suspend fun applyLiveVideoToDesktop(
        context: Context,
        item: WallpaperItem,
        onProgress: (String) -> Unit,
    ): String {
        val primaryUrl = item.videoUrl ?: error("缺少动态视频地址")
        val fallbackUrl = primaryUrl.replace("-720.mp4", "-360.mp4").replace("-1080.mp4", "-720.mp4")
        val urls = listOf(primaryUrl, fallbackUrl).distinct()

        val tmp = File(context.cacheDir, "live_wp_${System.currentTimeMillis()}.mp4")
        try {
            var downloadedOk = false
            var lastErr = "下载失败"
            for (u in urls) {
                try {
                    onProgress("正在下载动态壁纸视频…")
                    val req = Request.Builder().url(u).header("User-Agent", UA).get().build()
                    http.newCall(req).execute().use { resp ->
                        if (!resp.isSuccessful) {
                            lastErr = "HTTP ${resp.code}"
                            return@use
                        }
                        val body = resp.body ?: return@use
                        val total = body.contentLength()
                        var downloaded = 0L
                        var lastPct = -1
                        body.byteStream().use { input ->
                            tmp.outputStream().use { out ->
                                val buf = ByteArray(32 * 1024)
                                while (true) {
                                    val n = input.read(buf)
                                    if (n < 0) break
                                    out.write(buf, 0, n)
                                    downloaded += n
                                    if (total > 0) {
                                        val pct = ((downloaded * 100L) / total).toInt().coerceIn(0, 100)
                                        if (pct != lastPct && (pct % 10 == 0 || pct == 100)) {
                                            lastPct = pct
                                            onProgress("正在下载动态壁纸 $pct% (${downloaded / 1024 / 1024}MB)…")
                                        }
                                    }
                                }
                            }
                        }
                        if (tmp.length() > 10_000L) downloadedOk = true
                    }
                    if (downloadedOk) break
                } catch (t: Throwable) {
                    lastErr = t.message ?: t.javaClass.simpleName
                }
            }
            if (!downloadedOk) error("下载视频失败：$lastErr")

            onProgress("正在导入并激活应用页动态壁纸…")
            val svCls = context.classLoader.loadClass("app.orchard.tv.wallpaper.ScreensaverVideos")
            val svInstance = svCls.getField("INSTANCE").get(null)
            val receiveMethod = svCls.methods.firstOrNull {
                it.name == "receive" && it.parameterTypes.size == 4
            } ?: error("宿主不支持动态视频壁纸导入")

            val safeTitle = item.title.replace(Regex("[\\\\/:*?\"<>|]"), "_").take(40) + ".mp4"
            val imported = tmp.inputStream().use { input ->
                receiveMethod.invoke(svInstance, context.applicationContext, input, tmp.length(), safeTitle)
            } ?: error("视频导入失败或存储空间不足")

            val videoId = imported.javaClass.getMethod("getId").invoke(imported) as? String
                ?: error("无法获取视频壁纸 ID")

            withContext(Dispatchers.Main) {
                runCatching {
                    val settingsCls = context.classLoader.loadClass("app.orchard.tv.settings.AerialSettings")
                    val settingsInst = settingsCls.getField("INSTANCE").get(null)
                    settingsCls.getMethod("chooseWallpaperAlwaysMoves", Boolean::class.javaPrimitiveType)
                        .invoke(settingsInst, true)
                }
                val wpCls = context.classLoader.loadClass("app.orchard.tv.wallpaper.Wallpapers")
                val wpInstance = wpCls.getField("INSTANCE").get(null)
                wpCls.getMethod("videosChanged").invoke(wpInstance)
                wpCls.getMethod("select", String::class.java).invoke(wpInstance, "video:$videoId")
            }
            return "已设为「应用」真·动态视频壁纸并开启始终流畅播放，切回应用页即刻动起来"
        } finally {
            runCatching { tmp.delete() }
        }
    }

    fun decodeScaledBitmap(bytes: ByteArray, maxSide: Int): Bitmap? {
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
        if (opts.outWidth <= 0 || opts.outHeight <= 0) return null
        var sample = 1
        val longest = maxOf(opts.outWidth, opts.outHeight)
        while (longest / (sample * 2) >= maxSide) sample *= 2
        val decodeOpts = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.RGB_565
        }
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, decodeOpts)
    }
}
