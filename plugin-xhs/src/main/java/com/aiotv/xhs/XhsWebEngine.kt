package com.aiotv.xhs

import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * 路线 A 核心引擎：隐藏 WebView + 小红书官方 JS 实时签名桥。
 *
 * 优势：
 * 1. 无需手动维护易失效的逆向 x-s 签名算法，直接借壳调用网页端官方 window._webmsxyw；
 * 2. 首屏直接读取 SSR window.__INITIAL_STATE__，零延迟出图；
 * 3. 登录态持久化在系统 CookieManager，支持随时把该 WebView 切到前台扫码登录或过滑块验证。
 */
class XhsWebEngine(context: Context) {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val pendingCalls = ConcurrentHashMap<String, CompletableDeferred<String>>()

    @Volatile
    var isPageReady: Boolean = false
        private set

    private var readyDeferred = CompletableDeferred<Boolean>()

    val webView: WebView = createWebView(context)

    @SuppressLint("SetJavaScriptEnabled")
    private fun createWebView(context: Context): WebView {
        val wv = WebView(context)
        val cm = CookieManager.getInstance()
        cm.setAcceptCookie(true)
        runCatching { cm.setAcceptThirdPartyCookies(wv, true) }

        wv.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            useWideViewPort = true
            loadWithOverviewMode = true
            mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
            userAgentString = XhsImageLoader.UA
            mediaPlaybackRequiresUserGesture = true
        }
        wv.addJavascriptInterface(JsBridge(), "AioXhsBridge")
        wv.webChromeClient = WebChromeClient()
        wv.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                if (url != null && url.contains("xiaohongshu.com")) {
                    isPageReady = true
                    if (!readyDeferred.isCompleted) readyDeferred.complete(true)
                }
            }
        }
        wv.loadUrl("https://www.xiaohongshu.com/explore")
        return wv
    }

    private inner class JsBridge {
        @JavascriptInterface
        fun onResult(callId: String, payload: String) {
            pendingCalls.remove(callId)?.complete(payload)
        }
    }

    fun hasLoginCookie(): Boolean {
        val ck = runCatching { CookieManager.getInstance().getCookie("https://www.xiaohongshu.com") }.getOrNull().orEmpty()
        return ck.contains("web_session=")
    }

    fun reloadExplore() {
        mainHandler.post {
            isPageReady = false
            readyDeferred = CompletableDeferred()
            webView.loadUrl("https://www.xiaohongshu.com/explore")
        }
    }

    suspend fun waitUntilReady(timeoutMs: Long = 12_000): Boolean {
        if (isPageReady) return true
        return withTimeoutOrNull(timeoutMs) { readyDeferred.await() } ?: false
    }

    /** 直接读取当前页面 SSR 注入的首屏瀑布流（最快、最稳，免签名）。 */
    suspend fun readInitialFeeds(): List<XhsNoteCard> {
        waitUntilReady()
        val raw = evalAsyncJs(
            """
            (function(cb) {
              try {
                var st = window.__INITIAL_STATE__;
                if (st && st.feed && st.feed.feeds) {
                  var raw = st.feed.feeds._rawValue || st.feed.feeds._value || st.feed.feeds;
                  if (Array.isArray(raw) && raw.length > 0) {
                    cb(JSON.stringify({ items: raw }));
                    return;
                  }
                }
                cb('{"items":[]}');
              } catch (e) {
                cb('{"items":[],"error":"' + String(e) + '"}');
              }
            })
            """.trimIndent(),
            timeoutMs = 6000,
        )
        return XhsParser.parseFeedItems(raw)
    }

    /** 借壳调用官方 window._webmsxyw 实时签名并请求任意小红书 Web API。 */
    suspend fun signedPost(apiPath: String, payload: JSONObject): String {
        waitUntilReady()
        val bodyStr = payload.toString()
        val escapedPath = JSONObject.quote(apiPath)
        val escapedBody = JSONObject.quote(bodyStr)
        return evalAsyncJs(
            """
            (function(cb) {
              (async function() {
                try {
                  var apiPath = $escapedPath;
                  var bodyObj = JSON.parse($escapedBody);
                  var headers = {
                    'Content-Type': 'application/json;charset=UTF-8',
                    'Accept': 'application/json, text/plain, */*'
                  };
                  if (typeof window._webmsxyw === 'function') {
                    var sig = window._webmsxyw(apiPath, bodyObj);
                    if (sig) {
                      if (sig['X-s']) headers['x-s'] = sig['X-s'];
                      if (sig['x-s']) headers['x-s'] = sig['x-s'];
                      if (sig['X-t']) headers['x-t'] = String(sig['X-t']);
                      if (sig['x-t']) headers['x-t'] = String(sig['x-t']);
                    }
                  }
                  var resp = await fetch('https://edith.xiaohongshu.com' + apiPath, {
                    method: 'POST',
                    credentials: 'include',
                    headers: headers,
                    body: JSON.stringify(bodyObj)
                  });
                  var txt = await resp.text();
                  cb(txt);
                } catch (e) {
                  cb(JSON.stringify({ success: false, msg: String(e) }));
                }
              })();
            })
            """.trimIndent(),
            timeoutMs = 15_000,
        )
    }

    suspend fun signedGet(apiPathWithQuery: String): String {
        waitUntilReady()
        val escapedPath = JSONObject.quote(apiPathWithQuery)
        return evalAsyncJs(
            """
            (function(cb) {
              (async function() {
                try {
                  var apiPath = $escapedPath;
                  var headers = { 'Accept': 'application/json, text/plain, */*' };
                  if (typeof window._webmsxyw === 'function') {
                    var sig = window._webmsxyw(apiPath, undefined);
                    if (sig) {
                      if (sig['X-s']) headers['x-s'] = sig['X-s'];
                      if (sig['x-s']) headers['x-s'] = sig['x-s'];
                      if (sig['X-t']) headers['x-t'] = String(sig['X-t']);
                      if (sig['x-t']) headers['x-t'] = String(sig['x-t']);
                    }
                  }
                  var resp = await fetch('https://edith.xiaohongshu.com' + apiPath, {
                    method: 'GET',
                    credentials: 'include',
                    headers: headers
                  });
                  var txt = await resp.text();
                  cb(txt);
                } catch (e) {
                  cb(JSON.stringify({ success: false, msg: String(e) }));
                }
              })();
            })
            """.trimIndent(),
            timeoutMs = 15_000,
        )
    }

    suspend fun fetchHomeFeed(category: String, cursorScore: String, num: Int = 24): Pair<List<XhsNoteCard>, String> {
        val payload = JSONObject().apply {
            put("cursor_score", cursorScore)
            put("num", num)
            put("refresh_type", if (cursorScore.isBlank()) 1 else 3)
            put("note_index", 0)
            put("unread_begin_note_id", "")
            put("unread_end_note_id", "")
            put("unread_note_count", 0)
            put("category", category)
            put("search_key", "")
            put("need_num", num)
            put("image_formats", org.json.JSONArray().put("jpg").put("webp").put("avif"))
            put("need_filter_image", false)
        }
        val raw = signedPost("/api/sns/web/v1/homefeed", payload)
        val cards = XhsParser.parseFeedItems(raw)
        val nextCursor = runCatching {
            JSONObject(raw).optJSONObject("data")?.optString("cursor_score").orEmpty()
        }.getOrDefault("")
        return cards to nextCursor
    }

    suspend fun searchNotes(keyword: String, page: Int = 1): List<XhsNoteCard> {
        val payload = JSONObject().apply {
            put("keyword", keyword)
            put("page", page)
            put("page_size", 20)
            put("search_id", UUID.randomUUID().toString().replace("-", "").take(21))
            put("sort", "general")
            put("note_type", 0)
            put("ext_flags", org.json.JSONArray())
            put("image_formats", org.json.JSONArray().put("jpg").put("webp").put("avif"))
        }
        val raw = signedPost("/api/sns/web/v1/search/notes", payload)
        return XhsParser.parseFeedItems(raw)
    }

    suspend fun fetchNoteDetail(card: XhsNoteCard): XhsNoteDetail {
        val payload = JSONObject().apply {
            put("source_note_id", card.id)
            put("image_formats", org.json.JSONArray().put("jpg").put("webp").put("avif"))
            put("extra", JSONObject().put("need_body_topic", "1"))
            put("xsec_source", "pc_feed")
            if (card.xsecToken.isNotBlank()) put("xsec_token", card.xsecToken)
        }
        val detailRaw = signedPost("/api/sns/web/v1/feed", payload)
        val commentPath = "/api/sns/web/v2/comment/page?note_id=${card.id}&cursor=&top_comment_id=&image_formats=jpg,webp,avif" +
            if (card.xsecToken.isNotBlank()) "&xsec_token=${java.net.URLEncoder.encode(card.xsecToken, "UTF-8")}&xsec_source=pc_feed" else ""
        val commentsRaw = runCatching { signedGet(commentPath) }.getOrNull()
        return XhsParser.parseNoteDetail(detailRaw, card, commentsRaw)
    }

    private suspend fun evalAsyncJs(fnBody: String, timeoutMs: Long): String {
        val callId = UUID.randomUUID().toString().replace("-", "")
        val def = CompletableDeferred<String>()
        pendingCalls[callId] = def
        val script = "($fnBody)(function(res){ window.AioXhsBridge.onResult('$callId', String(res)); });"
        mainHandler.post {
            runCatching { webView.evaluateJavascript(script, null) }
                .onFailure {
                    pendingCalls.remove(callId)?.complete("{\"error\":\"${it.message}\"}")
                }
        }
        return withTimeoutOrNull(timeoutMs) { def.await() }
            ?: run {
                pendingCalls.remove(callId)
                "{\"error\":\"timeout\"}"
            }
    }

    fun destroy() {
        pendingCalls.values.forEach { it.cancel() }
        pendingCalls.clear()
        mainHandler.post {
            runCatching {
                webView.stopLoading()
                webView.removeJavascriptInterface("AioXhsBridge")
                webView.destroy()
            }
        }
    }
}
