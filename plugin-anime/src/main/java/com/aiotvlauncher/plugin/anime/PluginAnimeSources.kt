package com.aiotvlauncher.plugin.anime

import android.content.Context
import com.aiotvlauncher.data.anime.AnimeSettings
import com.aiotvlauncher.data.anime.AnimeSourceEngine
import com.aiotvlauncher.data.anime.BangumiApi
import com.aiotvlauncher.data.diag.LogFacade as Log
import com.aiotvlauncher.data.net.TlsCompat
import com.aiotvlauncher.data.prefs.DevicePerf
import com.aiotvlauncher.data.tvbox.CmsApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.Jsoup
import java.net.URI
import java.net.URLEncoder
import java.util.Collections
import java.util.concurrent.TimeUnit

/**
 * 动漫插件自有源聚合引擎（不污染主壳空壳，同时与用户导入的 TVBox/CMS/扩展源并发合并、零冲突）：
 * 1. 内置 `GrahamZen/izuko-tv` 13 个 Kazumi 动漫直连规则源（含 7sefun 等，`assets/anime/kazumi-sources.json`）；
 * 2. 内置 `girigiri愛動漫` API v2 直连源；
 * 3. 与宿主 `AnimeSourceEngine.resolveLines`（用户自行导入的苹果CMS/金鹰/红牛/TVBox/扩展源）三路并发流式合并去重。
 */
internal object PluginAnimeSources {

    private const val TAG = "PluginAnimeSources"
    private const val ASSET_PATH = "anime/kazumi-sources.json"
    private const val GIRIGIRI_SEARCH = "https://m3u8.girigirilove.com/api.php/Vod/get_list"
    private const val GIRIGIRI_DETAIL = "https://m3u8.girigirilove.com/api.php/Vod/get_detail"
    private const val UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36"

    data class KazumiRule(
        val name: String,
        val baseUrl: String,
        val searchUrl: String,
        val subjectFormatId: String,
        val selectLists: String,
        val selectNames: String,
        val selectLinks: String,
        val selectEpisodes: String,
    )

    @Volatile
    private var rules: List<KazumiRule> = emptyList()

    private val client: OkHttpClient by lazy {
        TlsCompat.builder()
            .connectTimeout(4, TimeUnit.SECONDS)
            .readTimeout(6, TimeUnit.SECONDS)
            .callTimeout(8, TimeUnit.SECONDS)
            .followRedirects(true)
            .build()
    }

    fun init(context: Context) {
        if (rules.isNotEmpty()) return
        synchronized(this) {
            if (rules.isNotEmpty()) return
            val raw = runCatching {
                context.assets.open(ASSET_PATH).use { it.readBytes().toString(Charsets.UTF_8) }
            }.getOrNull() ?: return
            rules = parseRules(raw)
            Log.i(TAG, "动漫插件已加载 izuko-tv 内置 Kazumi 源 ${rules.size} 个")
        }
    }

    private fun parseRules(jsonText: String): List<KazumiRule> {
        val arr = runCatching { JSONArray(jsonText) }.getOrNull() ?: return emptyList()
        val out = ArrayList<KazumiRule>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val args = o.optJSONObject("arguments") ?: continue
            val cfg = args.optJSONObject("searchConfig") ?: continue
            val name = args.optString("name").trim().ifBlank { continue }
            val baseUrl = cfg.optString("rawBaseUrl").trim().trimEnd('/')
            val searchUrl = cfg.optString("searchUrl").trim()
            if (baseUrl.isEmpty() || searchUrl.isEmpty()) continue
            val fmt = cfg.optString("subjectFormatId").trim()
            val fmtA = cfg.optJSONObject("selectorSubjectFormatA")
            val fmtIdx = cfg.optJSONObject("selectorSubjectFormatIndexed")
            val chNo = cfg.optJSONObject("selectorChannelFormatNoChannel")
            out += KazumiRule(
                name = name.removePrefix("K:"),
                baseUrl = baseUrl,
                searchUrl = searchUrl,
                subjectFormatId = fmt,
                selectLists = fmtA?.optString("selectLists").orEmpty().trim(),
                selectNames = fmtIdx?.optString("selectNames").orEmpty().trim(),
                selectLinks = fmtIdx?.optString("selectLinks").orEmpty().trim(),
                selectEpisodes = chNo?.optString("selectEpisodes").orEmpty().trim(),
            )
        }
        return out
    }

    /**
     * 三路并发流式解析：
     * - 路线 A：宿主 `AnimeSourceEngine.resolveLines`（用户导入的所有 TVBox / 金鹰 / 红牛 / 扩展源）；
     * - 路线 B：插件内置 13 个 `izuko-tv` Kazumi 源（7sefun 等）；
     * - 路线 C：插件内置 `girigiri` 源（若开启）。
     */
    suspend fun resolveAllLines(
        context: Context,
        subject: BangumiApi.AnimeSubject,
        onLines: (List<AnimeSourceEngine.AnimePlayLine>) -> Unit = {},
    ): List<AnimeSourceEngine.AnimePlayLine> = withContext(Dispatchers.IO) {
        init(context)
        val queries = listOf(subject.displayTitle, subject.name)
            .map { it.trim() }
            .distinct()
            .filter { it.isNotBlank() }
        if (queries.isEmpty()) return@withContext emptyList()

        val collected = Collections.synchronizedList(ArrayList<AnimeSourceEngine.AnimePlayLine>())
        val seenKeys = Collections.synchronizedSet(HashSet<String>())

        suspend fun emitNew(lines: List<AnimeSourceEngine.AnimePlayLine>) {
            var added = false
            for (line in lines) {
                if (line.episodes.isEmpty()) continue
                val key = "${line.sourceName}|${line.lineName}|${line.episodes.size}"
                if (seenKeys.add(key)) {
                    collected += line
                    added = true
                }
            }
            if (added) {
                val snap = synchronized(collected) { collected.toList() }
                withContext(Dispatchers.Main) { onLines(snap) }
            }
        }

        withTimeoutOrNull(12_000L) {
            coroutineScope {
                val jobs = mutableListOf<kotlinx.coroutines.Deferred<Unit>>()

                // 1. 宿主已导入的全部影视/TVBox/CMS/扩展源（保留原样，绝不冲突）
                jobs += async {
                    withTimeoutOrNull(10_500L) {
                        runCatching {
                            AnimeSourceEngine.resolveLines(subject) { hostPartial ->
                                var added = false
                                for (line in hostPartial) {
                                    if (line.episodes.isEmpty()) continue
                                    val key = "${line.sourceName}|${line.lineName}|${line.episodes.size}"
                                    if (seenKeys.add(key)) {
                                        collected += line
                                        added = true
                                    }
                                }
                                if (added) {
                                    val snap = synchronized(collected) { collected.toList() }
                                    onLines(snap)
                                }
                            }
                        }
                    }
                    Unit
                }

                // 2. 插件内置 izuko-tv 13 个 Kazumi 规则源（含 7sefun 等）
                if (rules.isNotEmpty()) {
                    val primaryQuery = queries.first()
                    jobs += async {
                        withTimeoutOrNull(9_500L) {
                            runCatching {
                                searchIzukoLines(primaryQuery) { line ->
                                    emitNew(listOf(line))
                                }
                            }
                        }
                        Unit
                    }
                }

                // 3. 插件内置 girigiri 直连源
                if (AnimeSettings.useGirigiri) {
                    jobs += async {
                        withTimeoutOrNull(7_000L) {
                            for (q in queries.take(2)) {
                                val lines = runCatching { searchGirigiri(q) }.getOrDefault(emptyList())
                                if (lines.isNotEmpty()) {
                                    emitNew(lines)
                                    break
                                }
                            }
                        }
                        Unit
                    }
                }

                jobs.awaitAll()
            }
        }
        synchronized(collected) { collected.toList() }
    }

    private suspend fun searchIzukoLines(
        keyword: String,
        onLine: suspend (AnimeSourceEngine.AnimePlayLine) -> Unit,
    ) = coroutineScope {
        val activeRules = rules
        if (activeRules.isEmpty()) return@coroutineScope
        val gate = Semaphore(if (DevicePerf.isLowEndCached()) 3 else 6)
        activeRules.map { rule ->
            async(Dispatchers.IO) {
                val line = gate.withPermit {
                    withTimeoutOrNull(7_500L) {
                        runCatching { searchOneRule(rule, keyword) }.getOrNull()
                    }
                }
                if (line != null && line.episodes.isNotEmpty()) {
                    onLine(line)
                }
            }
        }.awaitAll()
    }

    private fun searchOneRule(rule: KazumiRule, keyword: String): AnimeSourceEngine.AnimePlayLine? {
        val encoded = URLEncoder.encode(keyword, "UTF-8")
        val targetUrl = rule.searchUrl.replace("{keyword}", encoded)
        val html = fetchText(targetUrl, rule.baseUrl) ?: return null
        val doc = Jsoup.parse(html, targetUrl)
        val candidates = ArrayList<Pair<String, String>>()
        if (rule.subjectFormatId == "a" && rule.selectLists.isNotBlank()) {
            runCatching { doc.select(rule.selectLists) }.getOrNull()?.forEach { el ->
                val title = el.text().trim().ifBlank { el.attr("title").trim() }
                val href = el.absUrl("href").ifBlank { resolveUrl(rule.baseUrl, el.attr("href")) }
                if (title.isNotEmpty() && href.startsWith("http", true)) {
                    candidates += title to href
                }
            }
        } else if (rule.selectNames.isNotBlank() && rule.selectLinks.isNotBlank()) {
            val names = runCatching { doc.select(rule.selectNames) }.getOrNull().orEmpty()
            val links = runCatching { doc.select(rule.selectLinks) }.getOrNull().orEmpty()
            val n = minOf(names.size, links.size)
            for (i in 0 until n) {
                val title = names[i].text().trim()
                val href = links[i].absUrl("href").ifBlank { resolveUrl(rule.baseUrl, links[i].attr("href")) }
                if (title.isNotEmpty() && href.startsWith("http", true)) {
                    candidates += title to href
                }
            }
        }
        if (candidates.isEmpty()) {
            val cleanKw = keyword.lowercase().replace(" ", "")
            doc.select("a[href]").forEach { a ->
                val t = a.text().trim().ifBlank { a.attr("title").trim() }
                val h = a.absUrl("href")
                if (t.length in 2..60 && h.startsWith("http", true) &&
                    t.lowercase().replace(" ", "").contains(cleanKw.take(4))
                ) {
                    candidates += t to h
                }
            }
        }
        val best = pickBestMatch(candidates, keyword) ?: return null
        val detailHtml = fetchText(best.second, rule.baseUrl) ?: return null
        val detailDoc = Jsoup.parse(detailHtml, best.second)
        val epEls = if (rule.selectEpisodes.isNotBlank()) {
            runCatching { detailDoc.select(rule.selectEpisodes) }.getOrNull().orEmpty()
        } else emptyList()
        val episodes = ArrayList<CmsApi.Episode>()
        val seen = HashSet<String>()
        for (el in epEls) {
            val epTitle = el.text().trim().ifBlank { "第 ${episodes.size + 1} 集" }
            val epUrl = el.absUrl("href").ifBlank { resolveUrl(rule.baseUrl, el.attr("href")) }
            if (epUrl.startsWith("http", true) && seen.add(epUrl)) {
                episodes += CmsApi.Episode(name = epTitle, url = epUrl)
            }
        }
        if (episodes.isEmpty()) return null
        return AnimeSourceEngine.AnimePlayLine(
            sourceName = "Izuko · ${rule.name}",
            lineName = "${rule.name}（${episodes.size}集）",
            episodes = episodes,
            headers = mapOf("Referer" to "${rule.baseUrl}/", "User-Agent" to UA),
        )
    }

    private fun searchGirigiri(keyword: String): List<AnimeSourceEngine.AnimePlayLine> {
        val enc = URLEncoder.encode(keyword, "UTF-8")
        val listJson = fetchText("$GIRIGIRI_SEARCH?vod_name=$enc&offset=0&limit=10", "https://m3u8.girigirilove.com")
            ?: return emptyList()
        val arr = runCatching { JSONObject(listJson).optJSONArray("list") }.getOrNull() ?: return emptyList()
        if (arr.length() == 0) return emptyList()
        val first = arr.optJSONObject(0) ?: return emptyList()
        val vodId = first.opt("vod_id")?.toString()?.trim().orEmpty()
        if (vodId.isEmpty()) return emptyList()
        val detailJson = fetchText("$GIRIGIRI_DETAIL?vod_id=$vodId", "https://m3u8.girigirilove.com")
            ?: return emptyList()
        val vod = runCatching {
            val root = JSONObject(detailJson)
            root.optJSONObject("data") ?: root.optJSONArray("list")?.optJSONObject(0) ?: root
        }.getOrNull() ?: return emptyList()
        val fromStr = vod.optString("vod_play_from")
        val urlStr = vod.optString("vod_play_url")
        if (urlStr.isBlank()) return emptyList()
        val froms = fromStr.split("$$$")
        val groups = urlStr.split("$$$")
        val out = ArrayList<AnimeSourceEngine.AnimePlayLine>()
        groups.forEachIndexed { idx, group ->
            val eps = group.split("#").mapNotNull { seg ->
                val p = seg.split("$", limit = 2)
                val epName = if (p.size == 2) p[0].trim() else "正片"
                val epUrl = if (p.size == 2) p[1].trim() else p[0].trim()
                if (epUrl.startsWith("http", true)) CmsApi.Episode(name = epName.ifBlank { "正片" }, url = epUrl) else null
            }
            if (eps.isNotEmpty()) {
                val ln = froms.getOrNull(idx)?.trim().orEmpty().ifBlank { "线路${idx + 1}" }
                out += AnimeSourceEngine.AnimePlayLine(
                    sourceName = "girigiri愛動漫",
                    lineName = ln,
                    episodes = eps,
                )
            }
        }
        return out
    }

    private fun pickBestMatch(candidates: List<Pair<String, String>>, keyword: String): Pair<String, String>? {
        if (candidates.isEmpty()) return null
        val normKw = keyword.lowercase().replace(Regex("[\\s·:：\\-—（）()【】\\[\\]]"), "")
        return candidates.minByOrNull { (title, _) ->
            val normT = title.lowercase().replace(Regex("[\\s·:：\\-—（）()【】\\[\\]]"), "")
            when {
                normT == normKw -> 0
                normT.contains(normKw) -> 10 + kotlin.math.abs(normT.length - normKw.length)
                normKw.contains(normT) && normT.length >= 2 -> 50 + kotlin.math.abs(normT.length - normKw.length)
                else -> 200 + title.length
            }
        }
    }

    private fun fetchText(url: String, referer: String): String? {
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", UA)
            .header("Referer", "$referer/")
            .header("Accept-Language", "zh-CN,zh;q=0.9")
            .get()
            .build()
        return client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) null else resp.body?.string()
        }
    }

    private fun resolveUrl(base: String, href: String): String {
        val t = href.trim()
        if (t.isEmpty()) return ""
        if (t.startsWith("http://", true) || t.startsWith("https://", true)) return t
        return runCatching { URI("$base/").resolve(t).toString() }.getOrDefault("")
    }
}
