package com.aiotvlauncher.feature.ltx

import android.content.Context
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

internal const val LTX_ORIGIN = "https://ltxlib.dpdns.org"
internal const val LTX_HOME_URL = "$LTX_ORIGIN/"

internal enum class LtxSortMode(
    val field: String,
    val label: String,
    val trendWindow: String? = null,
) {
    LATEST_ADDED("added", "最新入库"),
    TRENDING("trending", "近期热门", "7d"),
    HIGH_SCORE("score", "高分精选"),
    RELEASE_DATE("date", "发行日期"),
}

internal data class LtxItem(
    val code: String,
    val title: String,
    val titleZh: String,
    val cover: String,
    val actors: List<String>,
    val date: String,
    val maker: String,
    val genres: List<String>,
    val score: Double,
    val votes: Int,
) {
    val displayTitle: String get() = titleZh.ifBlank { title }.ifBlank { code }
    val compactCode: String get() = code.replace("-", "").replace(" ", "").trim()
}

internal data class LtxActorEntry(
    val name: String,
    val count: Int,
    val avatar: String = "",
)

internal data class LtxCatalogPage(
    val items: List<LtxItem>,
    val actors: List<LtxActorEntry>,
    val total: Int,
    val offset: Int,
    val limit: Int,
    val snapshot: String,
)

/**
 * 资源库目录内存 + 磁盘离线持久化缓存：
 * - 切 Tab 返回：直接命中内存缓存（0ms 秒开，不再重复 loading）；
 * - 重启应用 / 断网时：立即从应用私有目录 `filesDir/ltx_cache/` 回放最近一次完整目录与女优列表，
 *   并在后台等 WebView 会话就绪且缓存超 15 分钟后再静默刷新（也可点顶部「刷新」随时拉新）。
 */
internal object LtxCatalogCache {

    data class Entry(
        val page: LtxCatalogPage,
        val savedAtMs: Long,
    )

    private const val DIR_NAME = "ltx_cache"
    private const val ACTORS_FILE = "actors_v1.json"
    private const val MAX_DISK_FILES = 80
    internal const val FRESH_MS = 15L * 60L * 1000L

    private val mem = ConcurrentHashMap<String, Entry>()
    @Volatile private var memActors: List<LtxActorEntry> = emptyList()

    private fun keyOf(sort: LtxSortMode, actor: String?, offset: Int): String =
        "${sort.field}|${actor.orEmpty().trim()}|${offset.coerceAtLeast(0)}"

    private fun fileNameOf(key: String): String {
        val md = MessageDigest.getInstance("MD5").digest(key.toByteArray(Charsets.UTF_8))
        return "page_" + md.joinToString("") { "%02x".format(it) } + ".json"
    }

    fun isFresh(entry: Entry): Boolean =
        System.currentTimeMillis() - entry.savedAtMs < FRESH_MS

    fun load(context: Context, sort: LtxSortMode, actor: String?, offset: Int): Entry? {
        val key = keyOf(sort, actor, offset)
        mem[key]?.let { cached ->
            val withActors = if (cached.page.actors.isEmpty() && memActors.isNotEmpty()) {
                cached.copy(page = cached.page.copy(actors = memActors))
            } else cached
            return withActors
        }
        val dir = File(context.filesDir, DIR_NAME)
        val file = File(dir, fileNameOf(key))
        if (!file.isFile) return null
        val json = runCatching { file.readText(Charsets.UTF_8) }.getOrNull() ?: return null
        val parsed = parseLtxPageJson(json) ?: return null
        if (parsed.items.isEmpty()) return null
        val actors = parsed.actors.ifEmpty { loadSavedActors(dir) }
        if (actors.isNotEmpty()) memActors = actors
        val merged = if (parsed.actors.isEmpty() && actors.isNotEmpty()) parsed.copy(actors = actors) else parsed
        val entry = Entry(page = merged, savedAtMs = file.lastModified().takeIf { it > 0L } ?: System.currentTimeMillis())
        mem[key] = entry
        return entry
    }

    fun save(
        context: Context,
        sort: LtxSortMode,
        actor: String?,
        offset: Int,
        rawJson: String,
        parsed: LtxCatalogPage,
    ) {
        if (parsed.items.isEmpty()) return
        val key = keyOf(sort, actor, offset)
        val now = System.currentTimeMillis()
        if (parsed.actors.isNotEmpty()) memActors = parsed.actors
        val merged = if (parsed.actors.isEmpty() && memActors.isNotEmpty()) parsed.copy(actors = memActors) else parsed
        mem[key] = Entry(page = merged, savedAtMs = now)
        val appCtx = context.applicationContext
        Thread({
            runCatching {
                val dir = File(appCtx.filesDir, DIR_NAME).apply { mkdirs() }
                File(dir, fileNameOf(key)).writeText(rawJson, Charsets.UTF_8)
                if (parsed.actors.isNotEmpty()) {
                    File(dir, ACTORS_FILE).writeText(rawJson, Charsets.UTF_8)
                }
                val pageFiles = dir.listFiles { f -> f.isFile && f.name.startsWith("page_") }?.toList().orEmpty()
                if (pageFiles.size > MAX_DISK_FILES) {
                    pageFiles.sortedBy { it.lastModified() }
                        .take(pageFiles.size - MAX_DISK_FILES)
                        .forEach { runCatching { it.delete() } }
                }
            }
        }, "ltx-cache-save").apply {
            isDaemon = true
            start()
        }
    }

    private fun loadSavedActors(dir: File): List<LtxActorEntry> {
        if (memActors.isNotEmpty()) return memActors
        val f = File(dir, ACTORS_FILE)
        if (!f.isFile) return emptyList()
        val json = runCatching { f.readText(Charsets.UTF_8) }.getOrNull() ?: return emptyList()
        return parseLtxPageJson(json)?.actors.orEmpty().also { if (it.isNotEmpty()) memActors = it }
    }
}

internal fun resolveLtxUrl(raw: String): String {
    val s = raw.trim()
    if (s.isBlank()) return ""
    return when {
        s.startsWith("http://", true) || s.startsWith("https://", true) -> s
        s.startsWith("//") -> "https:$s"
        s.startsWith("/") -> "$LTX_ORIGIN$s"
        else -> "$LTX_ORIGIN/$s"
    }
}

/**
 * 判定一条扩展源/采集站结果是否精准命中目标番号（支持标题或条目 id/URL 兜底）。
 *
 * 相比旧版纯子串 `.contains()`：
 * - 严格校验字母数字边界：避免 `SSIS-12` 误命中 `SSIS-123` 或 `ASSIS-12`；
 * - 兼容前导零与分隔符差异：`SSIS-573` 可命中 `SSIS573` / `SSIS-00573` / `ssis_573`；
 * - 兼容 `FC2-PPV-1234567` / `FC2-1234567` / `FC2PPV1234567` 等常见变体；
 * - 彻底过滤掉无匹配时站点返回的首页热门/无关标题。
 */
internal fun matchesLtxCode(title: String, code: String, extraText: String = ""): Boolean {
    val rawCode = code.trim()
    if (rawCode.length < 3) return false
    val haystack = if (extraText.isBlank()) title else "$title $extraText"
    if (haystack.isBlank()) return false

    // 1) FC2 番号（FC2-PPV-1234567 / FC2-1234567 / FC2PPV-1234567）
    val fc2 = Regex("""^fc2[-_\s]*(?:ppv[-_\s]*)?0*(\d{5,8})$""", RegexOption.IGNORE_CASE).matchEntire(rawCode)
    if (fc2 != null) {
        val num = fc2.groupValues[1]
        val pat = Regex("""(?<![A-Za-z0-9])fc2[-_\s]*(?:ppv[-_\s]*)?0*$num(?![0-9])""", RegexOption.IGNORE_CASE)
        return pat.containsMatchIn(haystack)
    }

    // 2) 标准字母前缀+数字番号（SSIS-573 / ABP-008 / 300MIUM-999 / T28-555 / MIDE-008A）
    val std = Regex("""^([A-Za-z0-9]*[A-Za-z]{2,10})[-_\s]*0*(\d{2,6})([A-Za-z]?)$""").matchEntire(rawCode)
    if (std != null) {
        val prefix = Regex.escape(std.groupValues[1])
        val num = Regex.escape(std.groupValues[2])
        val suffix = std.groupValues[3]
        val suffixPat = if (suffix.isEmpty()) "(?![0-9])" else "${Regex.escape(suffix)}(?![A-Za-z0-9])"
        val pat = Regex("""(?<![A-Za-z0-9])$prefix[-_\s]?0*$num$suffixPat""", RegexOption.IGNORE_CASE)
        return pat.containsMatchIn(haystack)
    }

    // 3) 其它分隔番号（如 010224-001 / 123123_001）
    val parts = rawCode.split(Regex("""[-_\s]+""")).filter { it.isNotBlank() }
    if (parts.isEmpty()) return false
    val joined = parts.joinToString("""[-_\s]?""") { Regex.escape(it) }
    val pat = Regex("""(?<![A-Za-z0-9])$joined(?![A-Za-z0-9])""", RegexOption.IGNORE_CASE)
    return pat.containsMatchIn(haystack)
}

/** 解析 `ltxlib.dpdns.org` `/api/items` 或 `/api/items/query` 返回的 JSON。 */
internal fun parseLtxPageJson(json: String): LtxCatalogPage? {
    val root = runCatching { JsonParser.parseString(json).asJsonObject }.getOrNull() ?: return null
    fun JsonObject.str(k: String): String =
        get(k)?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()
    fun JsonObject.intVal(k: String, def: Int = 0): Int =
        get(k)?.takeIf { it.isJsonPrimitive }?.runCatching { asInt }?.getOrNull() ?: def
    fun JsonObject.dblVal(k: String, def: Double = 0.0): Double =
        get(k)?.takeIf { it.isJsonPrimitive }?.runCatching { asDouble }?.getOrNull() ?: def
    fun JsonObject.strList(k: String): List<String> {
        val arr = get(k)?.takeIf { it.isJsonArray }?.asJsonArray ?: return emptyList()
        return arr.mapNotNull { el -> el.takeIf { it.isJsonPrimitive }?.asString?.trim()?.takeIf { it.isNotBlank() } }
    }

    val snapshot = root.str("snapshot")
    val offset = root.intVal("offset", 0)
    val limit = root.intVal("limit", 36)
    val total = root.intVal("total", 0)

    val avatarsMap = HashMap<String, String>()
    root.get("avatars")?.takeIf { it.isJsonObject }?.asJsonObject?.entrySet()?.forEach { (k, v) ->
        if (v.isJsonPrimitive) {
            val url = resolveLtxUrl(v.asString)
            if (url.isNotBlank()) avatarsMap[k] = url
        }
    }

    val actorsOut = ArrayList<LtxActorEntry>()
    val actorTotals = root.get("actorTotals")?.takeIf { it.isJsonArray }?.asJsonArray
    if (actorTotals != null && actorTotals.size() > 0) {
        for (el in actorTotals) {
            if (!el.isJsonArray) continue
            val pair = el.asJsonArray
            if (pair.size() < 2) continue
            val name = pair[0]?.takeIf { it.isJsonPrimitive }?.asString?.trim().orEmpty()
            val cnt = pair[1]?.takeIf { it.isJsonPrimitive }?.runCatching { asInt }?.getOrNull() ?: 0
            if (name.isNotBlank()) {
                actorsOut += LtxActorEntry(name = name, count = cnt, avatar = avatarsMap[name].orEmpty())
            }
        }
        actorsOut.sortByDescending { it.count }
    } else {
        root.strList("actors").forEach { name ->
            actorsOut += LtxActorEntry(name = name, count = 0, avatar = avatarsMap[name].orEmpty())
        }
    }

    val itemsArr = root.get("items")?.takeIf { it.isJsonArray }?.asJsonArray
    val itemsOut = ArrayList<LtxItem>(itemsArr?.size() ?: 0)
    if (itemsArr != null) {
        for (el in itemsArr) {
            if (!el.isJsonObject) continue
            val o = el.asJsonObject
            val code = o.str("code").trim()
            if (code.isBlank()) continue
            val itemActors = o.strList("actors").ifEmpty {
                o.str("actor").takeIf { it.isNotBlank() }?.let { listOf(it) } ?: emptyList()
            }
            itemsOut += LtxItem(
                code = code,
                title = o.str("title"),
                titleZh = o.str("title_zh"),
                cover = resolveLtxUrl(o.str("cover")),
                actors = itemActors,
                date = o.str("date"),
                maker = o.str("maker"),
                genres = o.strList("genres"),
                score = o.dblVal("rawScore").takeIf { it > 0.0 } ?: o.dblVal("score"),
                votes = o.intVal("votes"),
            )
        }
    }

    return LtxCatalogPage(
        items = itemsOut,
        actors = actorsOut,
        total = if (total > 0) total else itemsOut.size,
        offset = offset,
        limit = limit,
        snapshot = snapshot,
    )
}

/**
 * 注入到真实 WebView（`https://ltxlib.dpdns.org/`）的会话桥接脚本：
 * - 不绕过 Cloudflare Turnstile：需要验证时立即通知原生界面展示可见 WebView；
 * - 监听用户在网页内完成 `/api/verify` 后自动切入零卡顿原生 Compose 电视界面；
 * - 在已通过验证的真实浏览器会话内利用 `window.crypto.subtle` 拉取 `/api/items` 与 `/api/items/query`。
 */
internal val LTX_BRIDGE_JS = """
(function(){
  if (window.__nextTvLtxReady) return;
  window.__nextTvLtxReady = true;

  var origFetch = window.fetch.bind(window);
  window.fetch = function(input, init) {
    var p = origFetch(input, init);
    try {
      var u = typeof input === 'string' ? input : (input && input.url ? input.url : '');
      if (u && u.indexOf('/api/verify') !== -1) {
        p.then(function(resp) {
          if (resp && resp.ok && window.NextTvLtx && window.NextTvLtx.onVerified) {
            setTimeout(function() { window.NextTvLtx.onVerified(); }, 350);
          }
        }).catch(function(){});
      }
    } catch (e) {}
    return p;
  };

  var enc = new TextEncoder();
  var dec = new TextDecoder('utf-8', { fatal: true });
  var VER = 'ltx-api-response-v1';
  var cachedSession = null;

  function toB64Url(bytes) {
    var s = '';
    for (var i = 0; i < bytes.length; i++) s += String.fromCharCode(bytes[i]);
    return btoa(s).replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/, '');
  }
  function fromB64Url(str) {
    var b64 = str.replace(/-/g, '+').replace(/_/g, '/') + '='.repeat((4 - str.length % 4) % 4);
    var bin = atob(b64);
    var out = new Uint8Array(bin.length);
    for (var i = 0; i < bin.length; i++) out[i] = bin.charCodeAt(i);
    return out;
  }

  async function ensureCryptoSession() {
    if (cachedSession && cachedSession.expiresAt > Date.now() + 5000) return cachedSession;
    var kp = await crypto.subtle.generateKey({ name: 'ECDH', namedCurve: 'P-256' }, false, ['deriveBits']);
    var rawPub = new Uint8Array(await crypto.subtle.exportKey('raw', kp.publicKey));
    var resp = await origFetch('/api/crypto/session', {
      method: 'POST',
      credentials: 'include',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ v: 1, publicKey: toB64Url(rawPub) })
    });
    if (!resp.ok) {
      var errBody = await resp.json().catch(function(){ return {}; });
      var err = new Error('HTTP ' + resp.status);
      err.status = resp.status;
      err.reason = errBody.reason || '';
      throw err;
    }
    var data = await resp.json();
    var srvPub = await crypto.subtle.importKey('raw', fromB64Url(data.publicKey), { name: 'ECDH', namedCurve: 'P-256' }, false, []);
    var bits = await crypto.subtle.deriveBits({ name: 'ECDH', public: srvPub }, kp.privateKey, 256);
    var hkdfKey = await crypto.subtle.importKey('raw', bits, 'HKDF', false, ['deriveKey']);
    var aesKey = await crypto.subtle.deriveKey(
      { name: 'HKDF', hash: 'SHA-256', salt: fromB64Url(data.salt), info: enc.encode(VER + ':' + data.sid) },
      hkdfKey,
      { name: 'AES-GCM', length: 256 },
      false,
      ['decrypt']
    );
    cachedSession = { sid: data.sid, key: aesKey, expiresAt: data.expiresAt };
    return cachedSession;
  }

  async function encryptedApi(path, method, bodyObj) {
    for (var attempt = 0; attempt < 2; attempt++) {
      var sess = await ensureCryptoSession();
      var rid = toB64Url(crypto.getRandomValues(new Uint8Array(16)));
      var headers = { 'X-LTX-Session': sess.sid, 'X-LTX-Request': rid };
      var opts = { method: method, credentials: 'include', headers: headers };
      if (bodyObj != null) {
        headers['Content-Type'] = 'application/json';
        opts.body = JSON.stringify(bodyObj);
      }
      var resp = await origFetch(path, opts);
      var ct = (resp.headers.get('content-type') || '').split(';', 1)[0].trim().toLowerCase();
      if (resp.status === 428 && attempt === 0) {
        cachedSession = null;
        continue;
      }
      if (ct === 'application/vnd.ltx.encrypted+json') {
        var env = await resp.json();
        var aad = enc.encode(JSON.stringify([VER, sess.sid, rid, method.toUpperCase(), path, resp.status, env.encoding]));
        var plain = await crypto.subtle.decrypt(
          { name: 'AES-GCM', iv: fromB64Url(env.iv), additionalData: aad },
          sess.key,
          fromB64Url(env.body)
        );
        if (env.encoding === 'gzip') {
          var ds = new Blob([plain]).stream().pipeThrough(new DecompressionStream('gzip'));
          plain = await new Response(ds).arrayBuffer();
        }
        var text = dec.decode(plain);
        if (!resp.ok) {
          var eObj = {};
          try { eObj = JSON.parse(text); } catch(e){}
          var e2 = new Error(eObj.error || eObj.message || ('HTTP ' + resp.status));
          e2.status = resp.status;
          e2.reason = eObj.reason || '';
          throw e2;
        }
        return text;
      }
      var rawText = await resp.text();
      if (!resp.ok) {
        var eObj2 = {};
        try { eObj2 = JSON.parse(rawText); } catch(e){}
        var e3 = new Error(eObj2.error || eObj2.message || ('HTTP ' + resp.status));
        e3.status = resp.status;
        e3.reason = eObj2.reason || '';
        throw e3;
      }
      return rawText;
    }
    throw new Error('session retry exhausted');
  }

  window.__nextTvLtx = {
    query: function(reqId, initial, payloadJson) {
      (async function() {
        try {
          var txt;
          if (initial) {
            txt = await encryptedApi('/api/items', 'GET', null);
          } else {
            var body = JSON.parse(payloadJson || '{}');
            try {
              txt = await encryptedApi('/api/items/query', 'POST', body);
            } catch (qErr) {
              // 快照过期返回 409 时去掉旧 snapshot 自动重查一次
              if (qErr && qErr.status === 409 && body.snapshot) {
                delete body.snapshot;
                txt = await encryptedApi('/api/items/query', 'POST', body);
              } else {
                throw qErr;
              }
            }
          }
          if (window.NextTvLtx && window.NextTvLtx.onPageData) {
            window.NextTvLtx.onPageData(reqId, txt);
          }
        } catch (err) {
          var reason = (err && err.reason) ? String(err.reason) : '';
          var status = (err && err.status) ? Number(err.status) : 0;
          if (reason === 'verify' || status === 403) {
            if (window.NextTvLtx && window.NextTvLtx.onNeedVerify) {
              window.NextTvLtx.onNeedVerify(reqId, reason || ('HTTP ' + status));
            }
          } else if (window.NextTvLtx && window.NextTvLtx.onError) {
            window.NextTvLtx.onError(reqId, String(err && err.message ? err.message : err));
          }
        }
      })();
    }
  };
})();
""".trimIndent()
