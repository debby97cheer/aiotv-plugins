package com.aiotvlauncher.feature.bili

import com.aiotvlauncher.data.bili.BiliApi
import com.aiotvlauncher.data.bili.BiliVideo
import com.aiotvlauncher.data.tvbox.Http
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.URLEncoder
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TreeMap

/** UP 主名片信息。 */
data class BiliUpInfo(
    val mid: Long,
    val name: String,
    val face: String?,
    val sign: String,
    val fans: Long,
    val archiveCount: Int,
)

/**
 * 格式化稿件投稿时间（Unix 秒时间戳）：
 * - 1 小时内：`X分钟前`
 * - 今天：`今天 HH:mm`
 * - 7 天内：`X天前`
 * - 同年：`MM-dd`
 * - 往年：`yyyy-MM-dd`
 */
internal fun formatPubDate(pubDateSec: Long): String {
    if (pubDateSec <= 0L) return ""
    val nowMs = System.currentTimeMillis()
    val tsMs = pubDateSec * 1000L
    val diffSec = (nowMs - tsMs) / 1000L
    if (diffSec in 0..3599) {
        val m = (diffSec / 60).coerceAtLeast(1)
        return "${m}分钟前"
    }
    val nowCal = Calendar.getInstance()
    val tsCal = Calendar.getInstance().apply { timeInMillis = tsMs }
    val sameYear = nowCal.get(Calendar.YEAR) == tsCal.get(Calendar.YEAR)
    val sameDay = sameYear && nowCal.get(Calendar.DAY_OF_YEAR) == tsCal.get(Calendar.DAY_OF_YEAR)
    if (sameDay) {
        return "今天 " + SimpleDateFormat("HH:mm", Locale.CHINA).format(Date(tsMs))
    }
    if (diffSec in 0..(7L * 86400L)) {
        val days = (diffSec / 86400L).coerceAtLeast(1)
        return "${days}天前"
    }
    val pattern = if (sameYear) "MM-dd" else "yyyy-MM-dd"
    return SimpleDateFormat(pattern, Locale.CHINA).format(Date(tsMs))
}

/**
 * UP 主主页与投稿列表接口（自带 WBI 签名 + 免签/动态三重兜底，不依赖宿主新增 API）。
 */
internal object BiliUpSpaceApi {

    private const val API = "https://api.bilibili.com"
    private val MIXIN_KEY_ENC_TAB = intArrayOf(
        46, 47, 18, 2, 53, 8, 23, 32, 15, 50, 10, 31, 58, 3, 45, 35,
        27, 43, 5, 49, 33, 9, 42, 19, 29, 28, 14, 39, 12, 38, 41, 13,
        37, 48, 7, 16, 24, 55, 40, 61, 26, 17, 0, 1, 60, 51, 30, 4,
        22, 25, 54, 21, 56, 59, 6, 63, 57, 62, 11, 36, 20, 34, 44, 52,
    )

    @Volatile private var cachedMixinKey: String = ""
    @Volatile private var cachedMixinAt: Long = 0L

    /** 根据 bvid 查询该稿件 UP 主的 mid/昵称/头像。 */
    suspend fun resolveUpByBvid(bvid: String): BiliUpInfo? = withContext(Dispatchers.IO) {
        val text = runCatching {
            Http.getText("$API/x/web-interface/view?bvid=${URLEncoder.encode(bvid, "UTF-8")}", headers = BiliApi.apiHeaders(), timeoutMs = 10_000)
        }.getOrNull() ?: return@withContext null
        val d = runCatching { JSONObject(text).optJSONObject("data") }.getOrNull() ?: return@withContext null
        val owner = d.optJSONObject("owner") ?: return@withContext null
        val mid = owner.optLong("mid")
        if (mid <= 0L) return@withContext null
        val base = BiliUpInfo(
            mid = mid,
            name = owner.optString("name").ifBlank { "UP主" },
            face = BiliApi.normalizeImage(owner.optString("face")),
            sign = "",
            fans = 0L,
            archiveCount = 0,
        )
        fetchUpCard(mid) ?: base
    }

    /** 拉取 UP 主详细名片（粉丝数、签名、投稿总数）。 */
    suspend fun fetchUpCard(mid: Long): BiliUpInfo? = withContext(Dispatchers.IO) {
        val text = runCatching {
            Http.getText("$API/x/web-interface/card?mid=$mid", headers = BiliApi.apiHeaders(), timeoutMs = 10_000)
        }.getOrNull() ?: return@withContext null
        val data = runCatching { JSONObject(text).optJSONObject("data") }.getOrNull() ?: return@withContext null
        val card = data.optJSONObject("card") ?: return@withContext null
        BiliUpInfo(
            mid = mid,
            name = card.optString("name").ifBlank { "UP主" },
            face = BiliApi.normalizeImage(card.optString("face")),
            sign = card.optString("sign").trim(),
            fans = data.optLong("follower", card.optLong("fans")),
            archiveCount = data.optInt("archive_count", 0),
        )
    }

    /**
     * 拉取 UP 主投稿视频列表：
     * 1. 优先 WBI 签名 `/x/space/wbi/arc/search`（支持 `pubdate` 最新发布 / `click` 最多播放与真分页）；
     * 2. 失败兜底 `/x/polymer/web-dynamic/v1/feed/space?host_mid=$mid` 提取视频动态。
     */
    suspend fun fetchUpVideos(
        mid: Long,
        page: Int = 1,
        pageSize: Int = 24,
        order: String = "pubdate",
    ): List<BiliVideo> = withContext(Dispatchers.IO) {
        val hdrs = BiliApi.apiHeaders() + mapOf("Referer" to "https://space.bilibili.com/$mid/video")
        // 路径 1：WBI 签名投稿接口
        val mixin = ensureMixinKey()
        if (mixin.isNotBlank()) {
            val signedQuery = signWbi(
                mapOf(
                    "mid" to mid.toString(),
                    "ps" to pageSize.toString(),
                    "tid" to "0",
                    "pn" to page.toString(),
                    "keyword" to "",
                    "order" to order,
                    "platform" to "web",
                    "web_location" to "1550101",
                ),
                mixin,
            )
            val wbiList = runCatching {
                val txt = Http.getText("$API/x/space/wbi/arc/search?$signedQuery", headers = hdrs, timeoutMs = 12_000)
                parseArcSearch(txt)
            }.getOrDefault(emptyList())
            if (wbiList.isNotEmpty()) return@withContext wbiList
        }

        // 路径 2：旧版投稿接口兜底
        val legacyList = runCatching {
            val txt = Http.getText(
                "$API/x/space/arc/search?mid=$mid&ps=$pageSize&tid=0&pn=$page&order=$order",
                headers = hdrs,
                timeoutMs = 12_000,
            )
            parseArcSearch(txt)
        }.getOrDefault(emptyList())
        if (legacyList.isNotEmpty()) return@withContext legacyList

        // 路径 3：空间视频动态兜底（仅第 1 页）
        if (page == 1) {
            return@withContext runCatching {
                val txt = Http.getText(
                    "$API/x/polymer/web-dynamic/v1/feed/space?host_mid=$mid&features=itemOpusStyle",
                    headers = hdrs,
                    timeoutMs = 12_000,
                )
                parseSpaceDynamics(txt)
            }.getOrDefault(emptyList())
        }
        emptyList()
    }

    private fun parseArcSearch(text: String): List<BiliVideo> {
        val root = JSONObject(text)
        if (root.optInt("code", -1) != 0) return emptyList()
        val vlist = root.optJSONObject("data")?.optJSONObject("list")?.optJSONArray("vlist") ?: return emptyList()
        return (0 until vlist.length()).mapNotNull { i ->
            val o = vlist.optJSONObject(i) ?: return@mapNotNull null
            val bvid = o.optString("bvid").ifBlank { return@mapNotNull null }
            BiliVideo(
                bvid = bvid,
                aid = o.optLong("aid"),
                title = o.optString("title").trim(),
                cover = BiliApi.normalizeImage(o.optString("pic")),
                up = o.optString("author").ifBlank { null },
                face = null,
                durationSec = parseDurationText(o.optString("length")),
                views = o.optLong("play"),
                danmaku = o.optLong("video_review"),
                likes = 0L,
                desc = o.optString("description").ifBlank { null },
                pubDate = o.optLong("created"),
                region = null,
                cid = 0L,
            )
        }
    }

    private fun parseSpaceDynamics(text: String): List<BiliVideo> {
        val root = JSONObject(text)
        if (root.optInt("code", -1) != 0) return emptyList()
        val items = root.optJSONObject("data")?.optJSONArray("items") ?: return emptyList()
        val out = ArrayList<BiliVideo>()
        for (i in 0 until items.length()) {
            val item = items.optJSONObject(i) ?: continue
            val modules = item.optJSONObject("modules") ?: continue
            val author = modules.optJSONObject("module_author")
            val archive = modules.optJSONObject("module_dynamic")?.optJSONObject("major")?.optJSONObject("archive") ?: continue
            val bvid = archive.optString("bvid").ifBlank { continue }
            out += BiliVideo(
                bvid = bvid,
                aid = archive.optString("aid").toLongOrNull() ?: 0L,
                title = archive.optString("title").trim(),
                cover = BiliApi.normalizeImage(archive.optString("cover")),
                up = author?.optString("name")?.ifBlank { null },
                face = BiliApi.normalizeImage(author?.optString("face").orEmpty()),
                durationSec = parseDurationText(archive.optString("duration_text")),
                views = parseStatText(archive.optJSONObject("stat")?.optString("play").orEmpty()),
                danmaku = parseStatText(archive.optJSONObject("stat")?.optString("danmaku").orEmpty()),
                likes = 0L,
                desc = archive.optString("desc").ifBlank { null },
                pubDate = author?.optLong("pub_ts") ?: 0L,
                region = null,
                cid = 0L,
            )
        }
        return out.distinctBy { it.bvid }
    }

    private fun parseDurationText(raw: String): Long {
        val parts = raw.trim().split(':')
        return when (parts.size) {
            2 -> (parts[0].toLongOrNull() ?: 0L) * 60L + (parts[1].toLongOrNull() ?: 0L)
            3 -> (parts[0].toLongOrNull() ?: 0L) * 3600L + (parts[1].toLongOrNull() ?: 0L) * 60L + (parts[2].toLongOrNull() ?: 0L)
            else -> raw.toLongOrNull() ?: 0L
        }
    }

    private fun parseStatText(raw: String): Long {
        val s = raw.trim()
        if (s.endsWith("万")) {
            return ((s.removeSuffix("万").toDoubleOrNull() ?: 0.0) * 10_000).toLong()
        }
        return s.toLongOrNull() ?: 0L
    }

    private suspend fun ensureMixinKey(): String {
        val now = System.currentTimeMillis()
        if (cachedMixinKey.isNotBlank() && now - cachedMixinAt < 30 * 60_000L) return cachedMixinKey
        val txt = runCatching {
            Http.getText("$API/x/web-interface/nav", headers = BiliApi.apiHeaders(), timeoutMs = 8_000)
        }.getOrNull() ?: return cachedMixinKey
        val wbi = runCatching { JSONObject(txt).optJSONObject("data")?.optJSONObject("wbi_img") }.getOrNull()
            ?: return cachedMixinKey
        val imgKey = wbi.optString("img_url").substringAfterLast('/').substringBefore('.')
        val subKey = wbi.optString("sub_url").substringAfterLast('/').substringBefore('.')
        val raw = imgKey + subKey
        if (raw.length < 64) return cachedMixinKey
        val mixed = buildString(32) {
            for (i in 0 until 32) append(raw[MIXIN_KEY_ENC_TAB[i]])
        }
        cachedMixinKey = mixed
        cachedMixinAt = now
        return mixed
    }

    private fun signWbi(params: Map<String, String>, mixinKey: String): String {
        val sorted = TreeMap<String, String>()
        params.forEach { (k, v) -> sorted[k] = v.filterNot { it in "!'()*" } }
        sorted["wts"] = (System.currentTimeMillis() / 1000L).toString()
        val query = sorted.entries.joinToString("&") { (k, v) ->
            "${URLEncoder.encode(k, "UTF-8").replace("+", "%20")}=${URLEncoder.encode(v, "UTF-8").replace("+", "%20")}"
        }
        val md5 = MessageDigest.getInstance("MD5").digest((query + mixinKey).toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        return "$query&w_rid=$md5"
    }
}
