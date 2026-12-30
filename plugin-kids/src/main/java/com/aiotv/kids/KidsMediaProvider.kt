package com.aiotv.kids

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

enum class AgeGroup(val label: String, val tag: String) {
    AGE_0_3("0-3岁 启蒙", "0-3"),
    AGE_3_6("3-6岁 动画", "3-6"),
    AGE_6_12("6-12岁 科普", "6-12"),
}

data class KidsTopic(val title: String, val keyword: String)

data class KidsVideoCard(
    val bvid: String,
    val title: String,
    val author: String,
    val duration: String,
    val coverUrl: String,
    val playCount: String,
)

data class KidsEpisode(
    val cid: Long,
    val title: String,
    val page: Int,
)

object KidsCatalog {
    val topicsByAge = mapOf(
        AgeGroup.AGE_0_3 to listOf(
            KidsTopic("宝宝巴士儿歌", "宝宝巴士 儿歌 合集"),
            KidsTopic("贝瓦儿歌", "贝瓦儿歌 经典合集"),
            KidsTopic("超级宝贝JoJo", "超级宝贝JoJo 中文"),
            KidsTopic("小猪佩奇", "小猪佩奇 中文版 动画"),
            KidsTopic("巧虎早教", "巧虎 早教 动画"),
            KidsTopic("睡前故事", "儿童 睡前故事 绘本动画"),
        ),
        AgeGroup.AGE_3_6 to listOf(
            KidsTopic("汪汪队", "汪汪队立大功 中文 动画"),
            KidsTopic("海底小纵队", "海底小纵队 中文 动画"),
            KidsTopic("熊出没", "熊出没 经典 动画"),
            KidsTopic("超级飞侠", "超级飞侠 动画 中文"),
            KidsTopic("葫芦兄弟", "葫芦兄弟 动画 全集"),
            KidsTopic("哆啦A梦", "哆啦A梦 中文配音 动画"),
        ),
        AgeGroup.AGE_6_12 to listOf(
            KidsTopic("十万个为什么", "十万个为什么 科普 动画"),
            KidsTopic("古诗词动画", "小学生 必背古诗词 动画"),
            KidsTopic("自然拼读英语", "儿童 自然拼读 英语启蒙"),
            KidsTopic("趣味数学", "小学 数学思维 动画 启蒙"),
            KidsTopic("恐龙与宇宙", "儿童 恐龙 宇宙 科普"),
            KidsTopic("黑猫警长", "黑猫警长 国产经典 动画"),
        ),
    )

    val movieTopics = listOf(
        KidsTopic("经典国漫电影", "上海美术电影制片厂 经典动画 完整版"),
        KidsTopic("大闹天宫", "大闹天宫 动画电影"),
        KidsTopic("哪吒闹海", "哪吒闹海 动画电影"),
        KidsTopic("天书奇谭", "天书奇谭 动画电影"),
        KidsTopic("熊出没大电影", "熊出没 大电影 动画"),
        KidsTopic("合家欢动画片", "合家欢 经典动画电影 儿童"),
    )
}

object KidsMediaProvider {
    private const val UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36"
    const val BILI_REFERER = "https://www.bilibili.com/"

    val playHeaders = mapOf(
        "User-Agent" to UA,
        "Referer" to BILI_REFERER,
    )

    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .followRedirects(true)
            .build()
    }

    @Volatile
    private var cachedCookie: String = ""
    private var imgCache: LruCache<String, Bitmap>? = null

    fun initCache(isLowEnd: Boolean) {
        if (imgCache != null) return
        val maxKb = if (isLowEnd) 8 * 1024 else 20 * 1024
        imgCache = object : LruCache<String, Bitmap>(maxKb) {
            override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount / 1024
        }
    }

    fun clearCache() {
        imgCache?.evictAll()
    }

    private fun ensureBuvidCookie(): String {
        if (cachedCookie.isNotBlank()) return cachedCookie
        runCatching {
            val req = Request.Builder()
                .url("https://api.bilibili.com/x/frontend/finger/spi")
                .header("User-Agent", UA)
                .header("Referer", BILI_REFERER)
                .build()
            client.newCall(req).execute().use { resp ->
                val data = JSONObject(resp.body.string()).optJSONObject("data")
                val b3 = data?.optString("b_3").orEmpty()
                val b4 = data?.optString("b_4").orEmpty()
                if (b3.isNotBlank()) cachedCookie = "buvid3=$b3; buvid4=$b4"
            }
        }
        return cachedCookie
    }

    suspend fun searchVideos(keyword: String): Result<List<KidsVideoCard>> = withContext(Dispatchers.IO) {
        runCatching {
            val ck = ensureBuvidCookie()
            val enc = URLEncoder.encode(keyword, "UTF-8")
            val url = "https://api.bilibili.com/x/web-interface/search/type?search_type=video&keyword=$enc&order=totalrank&page=1&pagesize=24"
            val rb = Request.Builder().url(url).header("User-Agent", UA).header("Referer", BILI_REFERER)
            if (ck.isNotBlank()) rb.header("Cookie", ck)
            client.newCall(rb.build()).execute().use { resp ->
                if (!resp.isSuccessful) error("HTTP ${resp.code}")
                val arr = JSONObject(resp.body.string()).optJSONObject("data")?.optJSONArray("result") ?: JSONArray()
                val out = ArrayList<KidsVideoCard>(arr.length())
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val bvid = o.optString("bvid").trim()
                    if (bvid.isBlank()) continue
                    val rawTitle = o.optString("title").replace(Regex("<[^>]+>"), "").trim()
                    val pic = o.optString("pic").trim().let {
                        when {
                            it.startsWith("//") -> "https:$it"
                            it.startsWith("http://") -> it.replaceFirst("http://", "https://")
                            else -> it
                        }
                    }
                    val playNum = o.optLong("play", 0L)
                    val playText = if (playNum >= 10000) "${playNum / 10000}万播放" else "${playNum}播放"
                    out += KidsVideoCard(
                        bvid = bvid,
                        title = rawTitle.ifBlank { "少儿视频" },
                        author = o.optString("author").ifBlank { "官方频道" },
                        duration = o.optString("duration"),
                        coverUrl = pic,
                        playCount = playText,
                    )
                }
                out
            }
        }
    }

    suspend fun fetchEpisodes(bvid: String): List<KidsEpisode> = withContext(Dispatchers.IO) {
        runCatching {
            val ck = ensureBuvidCookie()
            val rb = Request.Builder()
                .url("https://api.bilibili.com/x/web-interface/view?bvid=$bvid")
                .header("User-Agent", UA)
                .header("Referer", BILI_REFERER)
            if (ck.isNotBlank()) rb.header("Cookie", ck)
            client.newCall(rb.build()).execute().use { resp ->
                val data = JSONObject(resp.body.string()).optJSONObject("data") ?: return@use emptyList()
                val pages = data.optJSONArray("pages") ?: return@use emptyList()
                val out = ArrayList<KidsEpisode>(pages.length())
                for (i in 0 until pages.length()) {
                    val p = pages.optJSONObject(i) ?: continue
                    val cid = p.optLong("cid", 0L)
                    val num = p.optInt("page", i + 1)
                    val part = p.optString("part").ifBlank { "第${num}集" }
                    if (cid > 0L) out += KidsEpisode(cid, part, num)
                }
                out
            }
        }.getOrDefault(emptyList())
    }

    suspend fun resolveMp4Url(bvid: String, cid: Long): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val ck = ensureBuvidCookie()
            val url = "https://api.bilibili.com/x/player/playurl?bvid=$bvid&cid=$cid&qn=64&fnval=1&platform=html5&high_quality=1"
            val rb = Request.Builder().url(url).header("User-Agent", UA).header("Referer", BILI_REFERER)
            if (ck.isNotBlank()) rb.header("Cookie", ck)
            client.newCall(rb.build()).execute().use { resp ->
                if (!resp.isSuccessful) error("HTTP ${resp.code}")
                val durl = JSONObject(resp.body.string()).optJSONObject("data")?.optJSONArray("durl")
                val mp4 = durl?.optJSONObject(0)?.optString("url").orEmpty()
                if (mp4.startsWith("http")) mp4 else error("未获取到可直连的视频流")
            }
        }
    }

    suspend fun loadCover(url: String, maxDim: Int = 360): Bitmap? = withContext(Dispatchers.IO) {
        if (url.isBlank()) return@withContext null
        val key = "$url@$maxDim"
        imgCache?.get(key)?.let { return@withContext it }
        runCatching {
            val req = Request.Builder().url(url).header("User-Agent", UA).header("Referer", BILI_REFERER).build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use null
                val bytes = resp.body.bytes()
                val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
                var sample = 1
                while (opts.outWidth / sample > maxDim || opts.outHeight / sample > maxDim) sample *= 2
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample })
                    ?.also { imgCache?.put(key, it) }
            }
        }.getOrNull()
    }
}
