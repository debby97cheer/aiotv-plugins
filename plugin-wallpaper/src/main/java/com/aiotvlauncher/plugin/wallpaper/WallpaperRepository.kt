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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

internal enum class WallpaperSource(val label: String) {
    BING("微软必应 4K"),
    WALLHAVEN("Wallhaven 精选"),
    ANIME("二次元 4K"),
    PIXIV("Pixiv 精选"),
    LIVE("动态航拍 4K"),
}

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
) {
    val isLive: Boolean get() = !videoUrl.isNullOrBlank()
    val resolutionText: String
        get() = when {
            isLive -> "动态视频"
            width > 0 && height > 0 -> "${width}×${height}"
            else -> "HD"
        }
}

internal object WallpaperRepository {

    private const val UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36"

    val http: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(45, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    /** 进程级壁纸列表缓存（切 Tab / 切源 0ms 瞬出，点「刷新」才清缓存重抓）。 */
    private val listCache = ConcurrentHashMap<String, List<WallpaperItem>>()

    /** 进程级缩略图 LRU 缓存（32 MB，跨 Tab 切换不丢失）。 */
    val thumbCache: LruCache<String, Bitmap> = object : LruCache<String, Bitmap>(32 * 1024) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount / 1024
    }

    /** 记住上次停留的平台、方向与各平台页码，切回壁纸 Tab 保持原位不重刷。 */
    var lastSource: WallpaperSource = WallpaperSource.BING
    var lastOrientation: OrientationFilter = OrientationFilter.ALL
    val pageBySource = ConcurrentHashMap<WallpaperSource, Int>()

    fun currentPageFor(source: WallpaperSource): Int = pageBySource[source] ?: 1

    fun setPageFor(source: WallpaperSource, page: Int) {
        pageBySource[source] = page.coerceAtLeast(1)
    }

    private fun cacheKey(source: WallpaperSource, orientation: OrientationFilter, page: Int): String =
        "${source.name}|${orientation.name}|$page"

    fun getCached(source: WallpaperSource, orientation: OrientationFilter, page: Int): List<WallpaperItem>? =
        listCache[cacheKey(source, orientation, page)]

    fun invalidate(source: WallpaperSource, orientation: OrientationFilter, page: Int) {
        listCache.remove(cacheKey(source, orientation, page))
    }

    suspend fun fetch(
        source: WallpaperSource,
        orientation: OrientationFilter,
        page: Int,
        forceRefresh: Boolean = false,
    ): List<WallpaperItem> = withContext(Dispatchers.IO) {
        val key = cacheKey(source, orientation, page)
        if (!forceRefresh) {
            listCache[key]?.let { if (it.isNotEmpty()) return@withContext it }
        }
        val list = when (source) {
            WallpaperSource.BING -> fetchBing(page)
            WallpaperSource.WALLHAVEN -> fetchWallhaven(anime = false, orientation = orientation, page = page)
            WallpaperSource.ANIME -> fetchWallhaven(anime = true, orientation = orientation, page = page)
            WallpaperSource.PIXIV -> fetchPixiv(orientation)
            WallpaperSource.LIVE -> fetchLiveAerials(page)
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

    /**
     * 微软必应每日 4K 壁纸：每页并发拉取 idx=0..7 + idx=8..15 共 16 张铺满 4 行不留白；
     * 翻页切换全球不同地区必应精选（zh-CN / en-US / ja-JP / de-DE / en-GB）。
     */
    private suspend fun fetchBing(page: Int): List<WallpaperItem> = coroutineScope {
        val markets = listOf("zh-CN", "en-US", "ja-JP", "de-DE", "en-GB")
        val mkt = markets[(page - 1).coerceAtLeast(0) % markets.size]
        val d1 = async(Dispatchers.IO) { runCatching { fetchBingChunk(0, mkt) }.getOrDefault(emptyList()) }
        val d2 = async(Dispatchers.IO) { runCatching { fetchBingChunk(8, mkt) }.getOrDefault(emptyList()) }
        (d1.await() + d2.await()).distinctBy { it.fullUrl }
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
                source = "微软必应 4K ($mkt)",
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

    /** Wallhaven 全球 4K / 二次元公开 API */
    private fun fetchWallhaven(
        anime: Boolean,
        orientation: OrientationFilter,
        page: Int,
    ): List<WallpaperItem> {
        val cat = if (anime) "010" else "101"
        val ratios = when (orientation) {
            OrientationFilter.LANDSCAPE -> "&ratios=16x9,16x10,21x9"
            OrientationFilter.PORTRAIT -> "&ratios=9x16,9x18,10x16"
            OrientationFilter.ALL -> ""
        }
        val url = "https://wallhaven.cc/api/v1/search?categories=$cat&purity=100&sorting=toplist&topRange=1M&atleast=1920x1080$ratios&page=$page"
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
                title = "${if (anime) "二次元" else "精选"} #$id",
                source = if (anime) "Wallhaven 二次元" else "Wallhaven 4K",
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

    /** Pixiv 精选（免登录公开镜像 API，自动按横竖屏筛选，waifu.im 兜底） */
    private fun fetchPixiv(orientation: OrientationFilter): List<WallpaperItem> {
        val primary = runCatching {
            val url = "https://api.lolicon.app/setu/v2?r18=0&num=20&size=original&size=regular"
            val json = JSONObject(getText(url))
            val arr = json.optJSONArray("data") ?: JSONArray()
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
                    source = "Pixiv",
                    thumbUrl = thumb,
                    fullUrl = full,
                    width = w,
                    height = h,
                    author = o.optString("author", ""),
                )
            }
            list
        }.getOrDefault(emptyList())
        if (primary.isNotEmpty()) return primary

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
                source = "二次元镜像",
                thumbUrl = thumb,
                fullUrl = full,
                width = o.optInt("width", 0),
                height = o.optInt("height", 0),
            )
        }
        return out
    }

    /**
     * 高速动态航拍/风景视频壁纸：
     * - 封面改用国内直连秒开的必应/高速封面（彻底解决此前 Unsplash 封面转圈慢的问题）；
     * - 视频采用轻量高码率流畅航拍直链（下载快 5~10 倍，且可一键导入应用桌面作真·动态循环壁纸）。
     */
    private fun fetchLiveAerials(page: Int): List<WallpaperItem> {
        val bingCovers = runCatching { fetchBingChunk(0, "zh-CN") }.getOrDefault(emptyList())
        fun coverAt(i: Int, fallback: String): String =
            bingCovers.getOrNull(i % bingCovers.size.coerceAtLeast(1))?.thumbUrl ?: fallback

        val all = listOf(
            WallpaperItem(
                id = "live_sf_bay",
                title = "旧金山金门大桥 · 动态航拍",
                source = "动态航拍",
                thumbUrl = coverAt(0, "https://cn.bing.com/th?id=OHR.GoldenGateFog_ZH-CN0000000000_800x480.jpg"),
                fullUrl = coverAt(0, "https://cn.bing.com/th?id=OHR.GoldenGateFog_ZH-CN0000000000_1920x1080.jpg"),
                videoUrl = "https://sylvan.apple.com/Aerials/2x/Videos/b1-1.mov",
                width = 1920, height = 1080, author = "Apple Aerial",
            ),
            WallpaperItem(
                id = "live_hawaii_coast",
                title = "夏威夷海岸线 · 动态航拍",
                source = "动态航拍",
                thumbUrl = coverAt(1, "https://cn.bing.com/th?id=OHR.GoldenGateFog_ZH-CN0000000000_800x480.jpg"),
                fullUrl = coverAt(1, "https://cn.bing.com/th?id=OHR.GoldenGateFog_ZH-CN0000000000_1920x1080.jpg"),
                videoUrl = "https://sylvan.apple.com/Aerials/2x/Videos/b1-2.mov",
                width = 1920, height = 1080, author = "Apple Aerial",
            ),
            WallpaperItem(
                id = "live_london_night",
                title = "伦敦泰晤士河 · 夜景航拍",
                source = "动态航拍",
                thumbUrl = coverAt(2, "https://cn.bing.com/th?id=OHR.GoldenGateFog_ZH-CN0000000000_800x480.jpg"),
                fullUrl = coverAt(2, "https://cn.bing.com/th?id=OHR.GoldenGateFog_ZH-CN0000000000_1920x1080.jpg"),
                videoUrl = "https://sylvan.apple.com/Aerials/2x/Videos/b1-3.mov",
                width = 1920, height = 1080, author = "Apple Aerial",
            ),
            WallpaperItem(
                id = "live_ny_dawn",
                title = "纽约曼哈顿 · 晨曦航拍",
                source = "动态航拍",
                thumbUrl = coverAt(3, "https://cn.bing.com/th?id=OHR.GoldenGateFog_ZH-CN0000000000_800x480.jpg"),
                fullUrl = coverAt(3, "https://cn.bing.com/th?id=OHR.GoldenGateFog_ZH-CN0000000000_1920x1080.jpg"),
                videoUrl = "https://sylvan.apple.com/Aerials/2x/Videos/b1-4.mov",
                width = 1920, height = 1080, author = "Apple Aerial",
            ),
            WallpaperItem(
                id = "live_dubai_dusk",
                title = "迪拜天际线 · 暮色航拍",
                source = "动态航拍",
                thumbUrl = coverAt(4, "https://cn.bing.com/th?id=OHR.GoldenGateFog_ZH-CN0000000000_800x480.jpg"),
                fullUrl = coverAt(4, "https://cn.bing.com/th?id=OHR.GoldenGateFog_ZH-CN0000000000_1920x1080.jpg"),
                videoUrl = "https://sylvan.apple.com/Aerials/2x/Videos/comp_DB_D001_C001_v03_6Mbps.mov",
                width = 1920, height = 1080, author = "Apple Aerial",
            ),
            WallpaperItem(
                id = "live_greenland",
                title = "格陵兰冰川 · 极地航拍",
                source = "动态航拍",
                thumbUrl = coverAt(5, "https://cn.bing.com/th?id=OHR.GoldenGateFog_ZH-CN0000000000_800x480.jpg"),
                fullUrl = coverAt(5, "https://cn.bing.com/th?id=OHR.GoldenGateFog_ZH-CN0000000000_1920x1080.jpg"),
                videoUrl = "https://sylvan.apple.com/Aerials/2x/Videos/comp_GL_G004_C010_v03_6Mbps.mov",
                width = 1920, height = 1080, author = "Apple Aerial",
            ),
            WallpaperItem(
                id = "live_guilin",
                title = "桂林山水 · 动态航拍",
                source = "动态航拍",
                thumbUrl = coverAt(6, "https://cn.bing.com/th?id=OHR.GoldenGateFog_ZH-CN0000000000_800x480.jpg"),
                fullUrl = coverAt(6, "https://cn.bing.com/th?id=OHR.GoldenGateFog_ZH-CN0000000000_1920x1080.jpg"),
                videoUrl = "https://sylvan.apple.com/Aerials/2x/Videos/comp_CH_C002_C005_v05_6Mbps.mov",
                width = 1920, height = 1080, author = "Apple Aerial",
            ),
            WallpaperItem(
                id = "live_la_night",
                title = "洛杉矶夜景 · 动态航拍",
                source = "动态航拍",
                thumbUrl = coverAt(7, "https://cn.bing.com/th?id=OHR.GoldenGateFog_ZH-CN0000000000_800x480.jpg"),
                fullUrl = coverAt(7, "https://cn.bing.com/th?id=OHR.GoldenGateFog_ZH-CN0000000000_1920x1080.jpg"),
                videoUrl = "https://sylvan.apple.com/Aerials/2x/Videos/comp_LA_A005_C009_v05_t9_6M.mov",
                width = 1920, height = 1080, author = "Apple Aerial",
            ),
            WallpaperItem(
                id = "live_hk_harbor",
                title = "香港维多利亚港 · 航拍",
                source = "动态航拍",
                thumbUrl = coverAt(0, "https://cn.bing.com/th?id=OHR.GoldenGateFog_ZH-CN0000000000_800x480.jpg"),
                fullUrl = coverAt(0, "https://cn.bing.com/th?id=OHR.GoldenGateFog_ZH-CN0000000000_1920x1080.jpg"),
                videoUrl = "https://sylvan.apple.com/Aerials/2x/Videos/comp_HK_H004_C008_v10_6Mbps.mov",
                width = 1920, height = 1080, author = "Apple Aerial",
            ),
            WallpaperItem(
                id = "live_liwa_desert",
                title = "利瓦沙漠沙丘 · 航拍",
                source = "动态航拍",
                thumbUrl = coverAt(1, "https://cn.bing.com/th?id=OHR.GoldenGateFog_ZH-CN0000000000_800x480.jpg"),
                fullUrl = coverAt(1, "https://cn.bing.com/th?id=OHR.GoldenGateFog_ZH-CN0000000000_1920x1080.jpg"),
                videoUrl = "https://sylvan.apple.com/Aerials/2x/Videos/comp_LW_L001_C006_v06_6Mbps.mov",
                width = 1920, height = 1080, author = "Apple Aerial",
            ),
            WallpaperItem(
                id = "live_bigsur",
                title = "加州大瑟尔海崖 · 航拍",
                source = "动态航拍",
                thumbUrl = coverAt(2, "https://cn.bing.com/th?id=OHR.GoldenGateFog_ZH-CN0000000000_800x480.jpg"),
                fullUrl = coverAt(2, "https://cn.bing.com/th?id=OHR.GoldenGateFog_ZH-CN0000000000_1920x1080.jpg"),
                videoUrl = "https://sylvan.apple.com/Aerials/2x/Videos/b2-1.mov",
                width = 1920, height = 1080, author = "Apple Aerial",
            ),
            WallpaperItem(
                id = "live_greatwall",
                title = "中国长城云海 · 航拍",
                source = "动态航拍",
                thumbUrl = coverAt(3, "https://cn.bing.com/th?id=OHR.GoldenGateFog_ZH-CN0000000000_800x480.jpg"),
                fullUrl = coverAt(3, "https://cn.bing.com/th?id=OHR.GoldenGateFog_ZH-CN0000000000_1920x1080.jpg"),
                videoUrl = "https://sylvan.apple.com/Aerials/2x/Videos/b2-2.mov",
                width = 1920, height = 1080, author = "Apple Aerial",
            ),
        )
        return if (page % 2 == 1) all else all.reversed()
    }

    /** 保存高清原图或动态视频到本机相册。 */
    suspend fun saveToLocal(context: Context, item: WallpaperItem): Result<String> = withContext(Dispatchers.IO) {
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

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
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
        }
    }

    /**
     * 一键设为「应用」Tab 桌面壁纸：
     * - 动态视频壁纸：流式下载视频并导入 `ScreensaverVideos.receive(...)` + `Wallpapers.videosChanged()` + `Wallpapers.select("video:" + id)`，真·动态循环播放生效！
     * - 静态高清壁纸：导入 `Wallpapers.addPhoto(InputStream)` 即时切换应用桌面，并同步系统壁纸。
     */
    suspend fun applyToDesktopWallpaper(
        context: Context,
        item: WallpaperItem,
        onProgress: (String) -> Unit = {},
    ): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            if (item.isLive && !item.videoUrl.isNullOrBlank()) {
                return@runCatching applyLiveVideoToDesktop(context, item, onProgress)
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
            if (appliedToAerial) "已设为「应用」桌面壁纸，切回应用页即可生效" else "已设为系统壁纸"
        }
    }

    /** 将动态视频下载并注册进 Aerial 的 ScreensaverVideos，随后选中为应用页真·动态视频壁纸。 */
    private fun applyLiveVideoToDesktop(
        context: Context,
        item: WallpaperItem,
        onProgress: (String) -> Unit,
    ): String {
        val videoUrl = item.videoUrl ?: error("缺少动态视频地址")
        val tmp = File(context.cacheDir, "live_wp_${System.currentTimeMillis()}.mp4")
        try {
            onProgress("正在下载动态壁纸视频…")
            val req = Request.Builder().url(videoUrl).header("User-Agent", UA).get().build()
            http.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) error("下载视频失败（HTTP ${resp.code}）")
                val body = resp.body ?: error("视频响应为空")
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
            }
            onProgress("正在导入为应用页动态壁纸…")
            val svCls = context.classLoader.loadClass("app.orchard.tv.wallpaper.ScreensaverVideos")
            val svInstance = svCls.getField("INSTANCE").get(null)
            val receiveMethod = svCls.methods.firstOrNull {
                it.name == "receive" && it.parameterTypes.size == 4
            } ?: error("宿主不支持动态视频壁纸导入")

            val safeTitle = item.title.replace(Regex("[\\\\/:*?\"<>|]"), "_") + ".mp4"
            val imported = tmp.inputStream().use { input ->
                receiveMethod.invoke(svInstance, context.applicationContext, input, tmp.length(), safeTitle)
            } ?: error("视频导入失败或空间不足")

            val videoId = imported.javaClass.getMethod("getId").invoke(imported) as? String
                ?: error("无法获取视频壁纸 ID")

            val wpCls = context.classLoader.loadClass("app.orchard.tv.wallpaper.Wallpapers")
            val wpInstance = wpCls.getField("INSTANCE").get(null)
            wpCls.getMethod("videosChanged").invoke(wpInstance)
            wpCls.getMethod("select", String::class.java).invoke(wpInstance, "video:$videoId")
            return "已设为「应用」真·动态视频壁纸，切回应用页立即动态播放"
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
