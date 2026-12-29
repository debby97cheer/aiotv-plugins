package com.aiotv.xhs

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

data class XhsChannel(val id: String, val label: String)

data class XhsNoteCard(
    val id: String,
    val xsecToken: String,
    val title: String,
    val author: String,
    val likes: String,
    val coverUrl: String,
    val coverWidth: Int,
    val coverHeight: Int,
    val isVideo: Boolean,
) {
    /** 封面宽高比（限制在 0.6 ~ 1.45 之间，防止极端细长图拉爆瀑布流列高）。 */
    val aspectRatio: Float
        get() {
            if (coverWidth <= 0 || coverHeight <= 0) return 0.78f
            return (coverWidth.toFloat() / coverHeight.toFloat()).coerceIn(0.62f, 1.45f)
        }
}

data class XhsComment(
    val user: String,
    val content: String,
    val likes: String,
    val location: String,
)

data class XhsNoteDetail(
    val id: String,
    val title: String,
    val desc: String,
    val author: String,
    val likes: String,
    val collects: String,
    val commentsCount: String,
    val liked: Boolean,
    val collected: Boolean,
    val isVideo: Boolean,
    val images: List<String>,
    val videoUrl: String?,
    val comments: List<XhsComment>,
)

object XhsChannels {
    val ALL = listOf(
        XhsChannel("homefeed_recommend", "推荐"),
        XhsChannel("homefeed.movie_and_tv_v3", "影视"),
        XhsChannel("homefeed.food_v3", "美食"),
        XhsChannel("homefeed.gaming_v3", "游戏"),
        XhsChannel("homefeed.travel_v3", "旅行"),
        XhsChannel("homefeed.tech_v3", "科技"),
        XhsChannel("homefeed.fashion_v3", "穿搭"),
        XhsChannel("homefeed.household_product_v3", "家居"),
        XhsChannel("homefeed.fitness_v3", "健身"),
        XhsChannel("homefeed.career_v3", "职场"),
    )
}

object XhsParser {

    fun parseFeedItems(jsonStr: String): List<XhsNoteCard> {
        val out = mutableListOf<XhsNoteCard>()
        val root = runCatching { JSONObject(jsonStr) }.getOrNull() ?: return out
        val data = root.optJSONObject("data") ?: root
        val arr = data.optJSONArray("items")
            ?: root.optJSONArray("items")
            ?: return out

        for (i in 0 until arr.length()) {
            val item = arr.optJSONObject(i) ?: continue
            val noteCard = item.optJSONObject("note_card")
                ?: item.optJSONObject("noteCard")
                ?: continue
            val id = item.optString("id").ifBlank { noteCard.optString("note_id") }
            if (id.isBlank()) continue
            val xsecToken = item.optString("xsec_token").ifBlank { item.optString("xsecToken") }
            val title = noteCard.optString("display_title")
                .ifBlank { noteCard.optString("displayTitle") }
                .ifBlank { noteCard.optString("title") }
                .ifBlank { "无标题笔记" }
            val user = noteCard.optJSONObject("user")
            val author = user?.optString("nickname").orEmpty().ifBlank { user?.optString("nick_name").orEmpty() }
            val interact = noteCard.optJSONObject("interact_info") ?: noteCard.optJSONObject("interactInfo")
            val likes = interact?.optString("liked_count").orEmpty()
                .ifBlank { interact?.optString("likedCount").orEmpty() }
                .ifBlank { "0" }
            val cover = noteCard.optJSONObject("cover")
            val coverUrl = normalizeImg(
                cover?.optString("url_default").orEmpty()
                    .ifBlank { cover?.optString("urlDefault").orEmpty() }
                    .ifBlank { cover?.optString("url_pre").orEmpty() }
                    .ifBlank { cover?.optString("urlPre").orEmpty() }
                    .ifBlank { cover?.optString("url").orEmpty() }
            )
            if (coverUrl.isBlank()) continue
            val cw = cover?.optInt("width", 0) ?: 0
            val ch = cover?.optInt("height", 0) ?: 0
            val type = noteCard.optString("type")
            val isVideo = type.equals("video", ignoreCase = true)

            out += XhsNoteCard(
                id = id,
                xsecToken = xsecToken,
                title = title,
                author = author.ifBlank { "小红薯" },
                likes = likes,
                coverUrl = coverUrl,
                coverWidth = cw,
                coverHeight = ch,
                isVideo = isVideo,
            )
        }
        return out
    }

    fun parseNoteDetail(jsonStr: String, fallbackCard: XhsNoteCard, commentsJson: String? = null): XhsNoteDetail {
        val root = runCatching { JSONObject(jsonStr) }.getOrNull()
        val items = root?.optJSONObject("data")?.optJSONArray("items")
        val note = items?.optJSONObject(0)?.optJSONObject("note_card")
            ?: root?.optJSONObject("note")
            ?: root?.optJSONObject("note_card")

        val title = note?.optString("title").orEmpty().ifBlank { fallbackCard.title }
        val desc = note?.optString("desc").orEmpty()
        val user = note?.optJSONObject("user")
        val author = user?.optString("nickname").orEmpty().ifBlank { fallbackCard.author }
        val interact = note?.optJSONObject("interact_info") ?: note?.optJSONObject("interactInfo")
        val likes = interact?.optString("liked_count").orEmpty()
            .ifBlank { interact?.optString("likedCount").orEmpty() }
            .ifBlank { fallbackCard.likes }
        val collects = interact?.optString("collected_count").orEmpty()
            .ifBlank { interact?.optString("collectedCount").orEmpty() }
            .ifBlank { "0" }
        val commCnt = interact?.optString("comment_count").orEmpty()
            .ifBlank { interact?.optString("commentCount").orEmpty() }
            .ifBlank { "0" }
        val liked = interact?.optBoolean("liked", false) ?: false
        val collected = interact?.optBoolean("collected", false) ?: false

        val images = mutableListOf<String>()
        val imgArr = note?.optJSONArray("image_list") ?: note?.optJSONArray("imageList")
        if (imgArr != null) {
            for (i in 0 until imgArr.length()) {
                val imgObj = imgArr.optJSONObject(i) ?: continue
                val infoList = imgObj.optJSONArray("info_list") ?: imgObj.optJSONArray("infoList")
                val fromInfo = infoList?.let { il ->
                    var best = ""
                    for (k in 0 until il.length()) {
                        val candidate = il.optJSONObject(k)?.optString("url").orEmpty()
                        if (candidate.isNotBlank()) best = candidate
                    }
                    best
                }.orEmpty()
                val u = normalizeImg(
                    imgObj.optString("url_default")
                        .ifBlank { imgObj.optString("urlDefault") }
                        .ifBlank { imgObj.optString("url_pre") }
                        .ifBlank { imgObj.optString("urlPre") }
                        .ifBlank { fromInfo }
                        .ifBlank { imgObj.optString("url") }
                )
                if (u.isNotBlank()) images += u
            }
        }
        if (images.isEmpty() && fallbackCard.coverUrl.isNotBlank()) {
            images += fallbackCard.coverUrl
        }

        // 提取无水印视频流 URL（优先 h264 -> h265 -> origin_video_key -> DOM <video> src）
        var videoUrl: String? = null
        val videoObj = note?.optJSONObject("video")
        if (videoObj != null) {
            val stream = videoObj.optJSONObject("media")?.optJSONObject("stream")
            val h264 = stream?.optJSONArray("h264")
            val h265 = stream?.optJSONArray("h265")
            videoUrl = extractStreamUrl(h264) ?: extractStreamUrl(h265)
            if (videoUrl.isNullOrBlank()) {
                val consumer = videoObj.optJSONObject("consumer")
                val originKey = consumer?.optString("origin_video_key").orEmpty()
                    .ifBlank { consumer?.optString("originVideoKey").orEmpty() }
                if (originKey.isNotBlank()) {
                    videoUrl = "https://sns-video-bd.xhscdn.com/$originKey"
                }
            }
        }
        if (videoUrl.isNullOrBlank()) {
            val domUrl = root?.optString("domVideoUrl").orEmpty().trim()
            if (domUrl.startsWith("http")) videoUrl = domUrl
        }

        val isVideo = fallbackCard.isVideo || !videoUrl.isNullOrBlank() ||
            note?.optString("type").equals("video", ignoreCase = true)

        val comments = parseComments(commentsJson)
        return XhsNoteDetail(
            id = fallbackCard.id,
            title = title,
            desc = desc,
            author = author,
            likes = likes,
            collects = collects,
            commentsCount = commCnt,
            liked = liked,
            collected = collected,
            isVideo = isVideo,
            images = images,
            videoUrl = videoUrl,
            comments = comments,
        )
    }

    private fun extractStreamUrl(arr: JSONArray?): String? {
        if (arr == null || arr.length() == 0) return null
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val master = o.optString("master_url").ifBlank { o.optString("masterUrl") }
            if (master.startsWith("http")) return master
            val backups = o.optJSONArray("backup_urls") ?: o.optJSONArray("backupUrls")
            if (backups != null && backups.length() > 0) {
                val b = backups.optString(0)
                if (b.startsWith("http")) return b
            }
        }
        return null
    }

    private fun parseComments(raw: String?): List<XhsComment> {
        if (raw.isNullOrBlank()) return emptyList()
        val out = mutableListOf<XhsComment>()
        val root = runCatching { JSONObject(raw) }.getOrNull() ?: return out
        val arr = root.optJSONObject("data")?.optJSONArray("comments") ?: return out
        for (i in 0 until minOf(arr.length(), 25)) {
            val c = arr.optJSONObject(i) ?: continue
            val user = c.optJSONObject("user_info")?.optString("nickname").orEmpty().ifBlank { "薯友" }
            val content = c.optString("content").trim()
            if (content.isBlank()) continue
            val likes = c.optString("like_count").ifBlank { "0" }
            val loc = c.optString("ip_location")
            out += XhsComment(user, content, likes, loc)
        }
        return out
    }

    private fun normalizeImg(url: String): String {
        val t = url.trim()
        return when {
            t.startsWith("https://") -> t
            t.startsWith("http://") -> t.replaceFirst("http://", "https://")
            t.startsWith("//") -> "https:$t"
            else -> t
        }
    }
}

object XhsImageLoader {
    const val UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36"
    const val REFERER = "https://www.xiaohongshu.com/"

    val mediaHeaders = mapOf(
        "User-Agent" to UA,
        "Referer" to REFERER,
    )

    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .followRedirects(true)
            .build()
    }

    private var cache: LruCache<String, Bitmap>? = null

    fun init(isLowEnd: Boolean) {
        if (cache != null) return
        val maxKb = if (isLowEnd) 8 * 1024 else 24 * 1024
        cache = object : LruCache<String, Bitmap>(maxKb) {
            override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount / 1024
        }
    }

    fun clear() {
        cache?.evictAll()
    }

    suspend fun load(url: String, maxDim: Int = 480): Bitmap? = withContext(Dispatchers.IO) {
        if (url.isBlank()) return@withContext null
        val key = "$url@$maxDim"
        cache?.get(key)?.let { return@withContext it }
        runCatching {
            val req = Request.Builder()
                .url(url)
                .header("User-Agent", UA)
                .header("Referer", REFERER)
                .build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use null
                val bytes = resp.body.bytes()
                val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
                var sample = 1
                while (opts.outWidth / sample > maxDim || opts.outHeight / sample > maxDim) sample *= 2
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample })
                    ?.also { cache?.put(key, it) }
            }
        }.getOrNull()
    }
}
