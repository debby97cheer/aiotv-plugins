package com.aiotvlauncher.plugin.wallpaper

import android.app.WallpaperManager
import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream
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
            isLive -> "4K 动态"
            width > 0 && height > 0 -> "${width}×${height}"
            else -> "HD"
        }
}

internal object WallpaperRepository {

    private const val UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36"

    val http: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    suspend fun fetch(
        source: WallpaperSource,
        orientation: OrientationFilter,
        page: Int,
    ): List<WallpaperItem> = withContext(Dispatchers.IO) {
        when (source) {
            WallpaperSource.BING -> fetchBing(page)
            WallpaperSource.WALLHAVEN -> fetchWallhaven(anime = false, orientation = orientation, page = page)
            WallpaperSource.ANIME -> fetchWallhaven(anime = true, orientation = orientation, page = page)
            WallpaperSource.PIXIV -> fetchPixiv(orientation)
            WallpaperSource.LIVE -> fetchLiveAerials()
        }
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

    /** 微软必应每日 4K 壁纸（国内直连） */
    private fun fetchBing(page: Int): List<WallpaperItem> {
        val idx = ((page - 1) * 8).coerceIn(0, 8)
        val url = "https://cn.bing.com/HPImageArchive.aspx?format=js&idx=$idx&n=8&uhd=1&uhdwidth=3840&uhdheight=2160&mkt=zh-CN"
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
                id = "bing_${o.optString("hsh", "$idx-$i")}",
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

        // 兜底：waifu.im 公开二次元高清图库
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

    /** 4K 动态航拍视频壁纸（内置精选 Apple Aerial 4K 直链 + 高清预览封面） */
    private fun fetchLiveAerials(): List<WallpaperItem> = listOf(
        WallpaperItem(
            id = "aerial_sf_bridge",
            title = "旧金山金门大桥 · 航拍",
            source = "4K 动态航拍",
            thumbUrl = "https://cn.bing.com/th?id=OHR.GoldenGateFog_ZH-CN0000000000_800x480.jpg",
            fullUrl = "https://sylvan.apple.com/Aerials/2x/Videos/b1-1.mov",
            videoUrl = "https://sylvan.apple.com/Aerials/2x/Videos/b1-1.mov",
            width = 3840,
            height = 2160,
            author = "Apple Aerial",
        ),
        WallpaperItem(
            id = "aerial_hawaii",
            title = "夏威夷海岸线 · 航拍",
            source = "4K 动态航拍",
            thumbUrl = "https://images.unsplash.com/photo-1507525428034-b723cf961d3e?w=800&q=80",
            fullUrl = "https://images.unsplash.com/photo-1507525428034-b723cf961d3e?w=3840&q=90",
            videoUrl = "https://sylvan.apple.com/Aerials/2x/Videos/b1-2.mov",
            width = 3840,
            height = 2160,
            author = "Apple Aerial",
        ),
        WallpaperItem(
            id = "aerial_london",
            title = "伦敦泰晤士河 · 夜景航拍",
            source = "4K 动态航拍",
            thumbUrl = "https://images.unsplash.com/photo-1513635269975-59663e0ac1ad?w=800&q=80",
            fullUrl = "https://images.unsplash.com/photo-1513635269975-59663e0ac1ad?w=3840&q=90",
            videoUrl = "https://sylvan.apple.com/Aerials/2x/Videos/b1-3.mov",
            width = 3840,
            height = 2160,
            author = "Apple Aerial",
        ),
        WallpaperItem(
            id = "aerial_ny",
            title = "纽约曼哈顿 · 晨曦航拍",
            source = "4K 动态航拍",
            thumbUrl = "https://images.unsplash.com/photo-1496442226666-8d4d0e62e6e9?w=800&q=80",
            fullUrl = "https://images.unsplash.com/photo-1496442226666-8d4d0e62e6e9?w=3840&q=90",
            videoUrl = "https://sylvan.apple.com/Aerials/2x/Videos/b1-4.mov",
            width = 3840,
            height = 2160,
            author = "Apple Aerial",
        ),
        WallpaperItem(
            id = "aerial_dubai",
            title = "迪拜天际线 · 暮色航拍",
            source = "4K 动态航拍",
            thumbUrl = "https://images.unsplash.com/photo-1512453979798-5ea266f8880c?w=800&q=80",
            fullUrl = "https://images.unsplash.com/photo-1512453979798-5ea266f8880c?w=3840&q=90",
            videoUrl = "https://sylvan.apple.com/Aerials/2x/Videos/comp_DB_D001_C001_v03_6Mbps.mov",
            width = 3840,
            height = 2160,
            author = "Apple Aerial",
        ),
        WallpaperItem(
            id = "aerial_greenland",
            title = "格陵兰冰川 · 极地航拍",
            source = "4K 动态航拍",
            thumbUrl = "https://images.unsplash.com/photo-1517483000871-1dbf64a6e1c6?w=800&q=80",
            fullUrl = "https://images.unsplash.com/photo-1517483000871-1dbf64a6e1c6?w=3840&q=90",
            videoUrl = "https://sylvan.apple.com/Aerials/2x/Videos/comp_GL_G004_C010_v03_6Mbps.mov",
            width = 3840,
            height = 2160,
            author = "Apple Aerial",
        ),
        WallpaperItem(
            id = "aerial_china",
            title = "桂林山水 · 航拍",
            source = "4K 动态航拍",
            thumbUrl = "https://images.unsplash.com/photo-1537531383496-f4749b8032cf?w=800&q=80",
            fullUrl = "https://images.unsplash.com/photo-1537531383496-f4749b8032cf?w=3840&q=90",
            videoUrl = "https://sylvan.apple.com/Aerials/2x/Videos/comp_CH_C002_C005_v05_6Mbps.mov",
            width = 3840,
            height = 2160,
            author = "Apple Aerial",
        ),
        WallpaperItem(
            id = "aerial_la",
            title = "洛杉矶夜景 · 航拍",
            source = "4K 动态航拍",
            thumbUrl = "https://images.unsplash.com/photo-1534190760961-74e8c1c5c3da?w=800&q=80",
            fullUrl = "https://images.unsplash.com/photo-1534190760961-74e8c1c5c3da?w=3840&q=90",
            videoUrl = "https://sylvan.apple.com/Aerials/2x/Videos/comp_LA_A005_C009_v05_t9_6M.mov",
            width = 3840,
            height = 2160,
            author = "Apple Aerial",
        ),
    )

    /**
     * 保存高清原图（或动态 4K 视频）到本机相册 / Pictures/AioTVWallpapers。
     */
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
     * 1. 通过反射调用宿主 Aerial 桌面的 `Wallpapers.addPhoto(InputStream)`，自动写入应用桌面图库并即时切换生效；
     * 2. 同时尝试同步系统壁纸（WallpaperManager）作为兜底。
     */
    suspend fun applyToDesktopWallpaper(context: Context, item: WallpaperItem): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val imgUrl = if (item.isLive && item.fullUrl.endsWith(".mov", true)) item.thumbUrl else item.fullUrl
            val bytes = fetchBytes(imgUrl, item.referer)
            var appliedToAerial = false

            // 1. 反射调用 app.orchard.tv.wallpaper.Wallpapers.addPhoto(InputStream, Continuation)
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

            // 2. 同步更新系统壁纸（用于系统壁纸透底模式或作为兜底）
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

            if (appliedToAerial) {
                "已设为「应用」桌面壁纸，切回应用页即可生效"
            } else {
                "已设为系统壁纸"
            }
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
