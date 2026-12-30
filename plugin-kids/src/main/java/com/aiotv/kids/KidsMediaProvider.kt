package com.aiotv.kids

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.util.concurrent.TimeUnit
import kotlin.coroutines.Continuation
import kotlin.coroutines.intrinsics.COROUTINE_SUSPENDED
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

enum class AgeGroup(val label: String, val tag: String) {
    AGE_0_3("0-3岁 萌宝", "0-3"),
    AGE_3_6("3-6岁 探索", "3-6"),
    AGE_6_12("6-12岁 成长", "6-12"),
}

data class KidsTopic(val title: String, val keyword: String, val color: Int)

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
    val cartoonTopics = listOf(
        KidsTopic("热门推荐", "热门 儿童动画 益智 全集", 0xFFFF6B6B.toInt()),
        KidsTopic("儿歌童谣", "宝宝巴士 贝瓦 儿歌 合集", 0xFFFF9F43.toInt()),
        KidsTopic("热门动画", "小猪佩奇 汪汪队 海底小纵队 中文", 0xFF1DD1A1.toInt()),
        KidsTopic("绘本故事", "儿童 绘本故事 动画 睡前", 0xFF54A0FF.toInt()),
        KidsTopic("早教启蒙", "幼儿 早教 认字 颜色 认知 动画", 0xFF5F27CD.toInt()),
        KidsTopic("恐龙宇宙", "儿童 恐龙 宇宙 太空 科普动画", 0xFF00D2D3.toInt()),
        KidsTopic("自然科普", "十万个为什么 百科 动物 科普动画", 0xFF10AC84.toInt()),
        KidsTopic("英语启蒙", "少儿 英语启蒙 自然拼读 动画", 0xFFFF9FF3.toInt()),
        KidsTopic("古诗国学", "小学生 古诗词 成语故事 动画", 0xFFFECA57.toInt()),
        KidsTopic("益智玩具", "乐高 积木 儿童 益智玩具 拆箱", 0xFFFF6348.toInt()),
        KidsTopic("手工绘画", "儿童 简笔画 手工折纸 教程", 0xFF48DBFB.toInt()),
        KidsTopic("睡前故事", "宝宝 睡前故事 晚安 轻音乐", 0xFF9B59B6.toInt()),
    )

    val movieTopics = listOf(
        KidsTopic("高分动画电影", "高分 动画电影 完整版 合家欢", 0xFFFF6B6B.toInt()),
        KidsTopic("宫崎骏精选", "宫崎骏 龙猫 千与千寻 动画", 0xFF1DD1A1.toInt()),
        KidsTopic("迪士尼/皮克斯", "疯狂动物城 寻梦环游记 冰雪奇缘 动画", 0xFF54A0FF.toInt()),
        KidsTopic("新锐国漫大片", "哪吒之魔童降世 长安三万里 熊出没 大电影", 0xFFFF9F43.toInt()),
        KidsTopic("奥特曼/机甲", "奥特曼 剧场版 机甲 英雄 动画", 0xFF5F27CD.toInt()),
        KidsTopic("哆啦A梦剧场", "哆啦A梦 剧场版 大电影 中文", 0xFF00D2D3.toInt()),
        KidsTopic("爆笑冒险", "猫和老鼠 蜡笔小新 搞笑 动画合集", 0xFFFECA57.toInt()),
        KidsTopic("自然纪录片", "少儿 动物世界 海洋 纪录片 高清", 0xFF10AC84.toInt()),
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
        val maxKb = if (isLowEnd) 8 * 1024 else 22 * 1024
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

    suspend fun searchVideos(keyword: String, page: Int = 1): Result<List<KidsVideoCard>> = withContext(Dispatchers.IO) {
        runCatching {
            val ck = ensureBuvidCookie()
            val enc = URLEncoder.encode(keyword, "UTF-8")
            val url = "https://api.bilibili.com/x/web-interface/search/type?search_type=video&keyword=$enc&order=totalrank&page=$page&pagesize=24"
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
                        author = o.optString("author").ifBlank { "少儿频道" },
                        duration = o.optString("duration"),
                        coverUrl = pic,
                        playCount = playText,
                    )
                }
                out
            }
        }
    }

    /** 优先走公开免鉴权的 player/pagelist 接口，失败再回退 web-interface/view，100% 拿全部分集。 */
    suspend fun fetchEpisodes(bvid: String): List<KidsEpisode> = withContext(Dispatchers.IO) {
        val ck = ensureBuvidCookie()
        // 通道 1：/x/player/pagelist（免 WBI、极速稳定）
        val fromPagelist = runCatching {
            val rb = Request.Builder()
                .url("https://api.bilibili.com/x/player/pagelist?bvid=$bvid&jsonp=jsonp")
                .header("User-Agent", UA)
                .header("Referer", BILI_REFERER)
            if (ck.isNotBlank()) rb.header("Cookie", ck)
            client.newCall(rb.build()).execute().use { resp ->
                val arr = JSONObject(resp.body.string()).optJSONArray("data") ?: return@use emptyList()
                val out = ArrayList<KidsEpisode>(arr.length())
                for (i in 0 until arr.length()) {
                    val p = arr.optJSONObject(i) ?: continue
                    val cid = p.optLong("cid", 0L)
                    val num = p.optInt("page", i + 1)
                    val part = p.optString("part").ifBlank { "第${num}集" }
                    if (cid > 0L) out += KidsEpisode(cid, part, num)
                }
                out
            }
        }.getOrDefault(emptyList())
        if (fromPagelist.isNotEmpty()) return@withContext fromPagelist

        // 通道 2：/x/web-interface/view 兜底
        runCatching {
            val rb = Request.Builder()
                .url("https://api.bilibili.com/x/web-interface/view?bvid=$bvid")
                .header("User-Agent", UA)
                .header("Referer", BILI_REFERER)
            if (ck.isNotBlank()) rb.header("Cookie", ck)
            client.newCall(rb.build()).execute().use { resp ->
                val data = JSONObject(resp.body.string()).optJSONObject("data") ?: return@use emptyList()
                val pages = data.optJSONArray("pages")
                if (pages != null && pages.length() > 0) {
                    (0 until pages.length()).mapNotNull { i ->
                        val p = pages.optJSONObject(i) ?: return@mapNotNull null
                        val cid = p.optLong("cid", 0L)
                        if (cid > 0L) KidsEpisode(cid, p.optString("part").ifBlank { "第${i + 1}集" }, p.optInt("page", i + 1)) else null
                    }
                } else {
                    val cid = data.optLong("cid", 0L)
                    if (cid > 0L) listOf(KidsEpisode(cid, "正片", 1)) else emptyList()
                }
            }
        }.getOrDefault(emptyList())
    }

    /** 优先反射复用宿主 BiliApi.resolveStream（带完整 WBI 签名与登录态），再走 html5/durl 双兜底。 */
    suspend fun resolveMp4Url(bvid: String, cid: Long): Result<String> = withContext(Dispatchers.IO) {
        // 通道 1：反射调用宿主 com.aiotvlauncher.data.bili.BiliApi.resolveStream(bvid, cid, qn)
        val fromHost = runCatching {
            val clz = Class.forName("com.aiotvlauncher.data.bili.BiliApi")
            val inst = clz.getField("INSTANCE").get(null) ?: return@runCatching null
            val m3 = clz.methods.firstOrNull {
                it.name == "resolveStream" && it.parameterTypes.size == 4 &&
                    Continuation::class.java.isAssignableFrom(it.parameterTypes.last())
            }
            val m2 = clz.methods.firstOrNull {
                it.name == "resolveStream" && it.parameterTypes.size == 3 &&
                    Continuation::class.java.isAssignableFrom(it.parameterTypes.last())
            }
            val resObj = when {
                m3 != null -> invokeSuspend(inst, m3, bvid, cid, 64)
                m2 != null -> invokeSuspend(inst, m2, bvid, cid)
                else -> null
            } ?: return@runCatching null
            // 提取返回对象的 url 属性（兼容 BiliStream.url 或 String）
            when (resObj) {
                is String -> resObj
                else -> runCatching { resObj.javaClass.getMethod("getUrl").invoke(resObj)?.toString() }.getOrNull()
            }
        }.getOrNull()
        if (!fromHost.isNullOrBlank() && fromHost.startsWith("http")) {
            return@withContext Result.success(fromHost)
        }

        // 通道 2 & 3：公开 playurl 接口（html5 mp4 -> 标准 durl）
        val ck = ensureBuvidCookie()
        val urls = listOf(
            "https://api.bilibili.com/x/player/playurl?bvid=$bvid&cid=$cid&qn=64&fnval=1&platform=html5&high_quality=1",
            "https://api.bilibili.com/x/player/playurl?bvid=$bvid&cid=$cid&qn=64&fnval=0",
        )
        var lastErr = "未获取到直连流"
        for (u in urls) {
            val found = runCatching {
                val rb = Request.Builder().url(u).header("User-Agent", UA).header("Referer", BILI_REFERER)
                if (ck.isNotBlank()) rb.header("Cookie", ck)
                client.newCall(rb.build()).execute().use { resp ->
                    if (!resp.isSuccessful) error("HTTP ${resp.code}")
                    val durl = JSONObject(resp.body.string()).optJSONObject("data")?.optJSONArray("durl")
                    val mp4 = durl?.optJSONObject(0)?.optString("url").orEmpty()
                    if (mp4.startsWith("http")) mp4 else null
                }
            }.onFailure { lastErr = it.message ?: lastErr }.getOrNull()
            if (!found.isNullOrBlank()) return@withContext Result.success(found)
        }
        Result.failure(IllegalStateException(lastErr))
    }

    private suspend fun invokeSuspend(instance: Any, method: java.lang.reflect.Method, vararg args: Any?): Any? =
        suspendCancellableCoroutine { cont ->
            try {
                val all = arrayOfNulls<Any?>(args.size + 1)
                for (i in args.indices) all[i] = args[i]
                all[args.size] = cont
                val r = method.invoke(instance, *all)
                if (r !== COROUTINE_SUSPENDED && cont.isActive) cont.resume(r)
            } catch (e: Throwable) {
                val cause = (e as? java.lang.reflect.InvocationTargetException)?.targetException ?: e
                if (cont.isActive) cont.resumeWithException(cause)
            }
        }

    suspend fun loadCover(url: String, maxDim: Int = 380): Bitmap? = withContext(Dispatchers.IO) {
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
