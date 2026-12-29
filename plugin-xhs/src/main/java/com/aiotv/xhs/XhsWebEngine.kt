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
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.net.URLEncoder
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * 路线 A 升级版（v1.1.0）：官方页面驱动 + 全局 XHR/Fetch 响应 Hook 拦截引擎。
 *
 * 原理：
 * 1. 所有页面加载完成后立即注入全局 XMLHttpRequest / fetch 响应拦截器，截获小红书官方前端
 *    带着完整最新 x-s / x-s-common / x-b3-traceid 发出的 homefeed / search / feed / comment 响应；
 * 2. 切换分区、翻页、搜索、打开详情页、点赞与收藏，均驱动官方页面自身发出请求，100% 不被拒签；
 * 3. 登录态通过 CookieManager 实时感知，扫码确认后 1 秒内自动回调关闭登录浮层。
 */
class XhsWebEngine(context: Context) {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val pendingJs = ConcurrentHashMap<String, CompletableDeferred<String>>()

    @Volatile private var homefeedWaiter: CompletableDeferred<String>? = null
    @Volatile private var searchWaiter: CompletableDeferred<String>? = null
    @Volatile private var detailWaiter: CompletableDeferred<String>? = null
    @Volatile private var commentWaiter: CompletableDeferred<String>? = null

    @Volatile private var lastCommentJson: String = ""
    @Volatile private var pageLoadedDeferred = CompletableDeferred<Boolean>()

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
            useWideViewPort = true
            loadWithOverviewMode = true
            mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
            userAgentString = XhsImageLoader.UA
            mediaPlaybackRequiresUserGesture = true
        }
        wv.addJavascriptInterface(JsBridge(), "AioXhsBridge")
        wv.webChromeClient = WebChromeClient()
        wv.webViewClient = object : WebViewClient() {
            override fun onPageStarted(view: WebView?, url: String?, favicon: android.graphics.Bitmap?) {
                super.onPageStarted(view, url, favicon)
                view?.evaluateJavascript(HOOK_SCRIPT, null)
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                view?.evaluateJavascript(HOOK_SCRIPT, null)
                if (!pageLoadedDeferred.isCompleted) {
                    pageLoadedDeferred.complete(true)
                }
            }
        }
        wv.loadUrl("https://www.xiaohongshu.com/explore")
        return wv
    }

    private inner class JsBridge {
        @JavascriptInterface
        fun onResult(callId: String, payload: String) {
            pendingJs.remove(callId)?.complete(payload)
        }

        @JavascriptInterface
        fun onApiResponse(url: String, body: String) {
            if (body.isBlank()) return
            when {
                url.contains("/api/sns/web/v1/homefeed") -> {
                    homefeedWaiter?.let { if (!it.isCompleted) it.complete(body) }
                }
                url.contains("/api/sns/web/v1/search/notes") -> {
                    searchWaiter?.let { if (!it.isCompleted) it.complete(body) }
                }
                url.contains("/api/sns/web/v1/feed") -> {
                    detailWaiter?.let { if (!it.isCompleted) it.complete(body) }
                }
                url.contains("/api/sns/web/v2/comment/page") -> {
                    lastCommentJson = body
                    commentWaiter?.let { if (!it.isCompleted) it.complete(body) }
                }
            }
        }
    }

    fun hasLoginCookie(): Boolean {
        val ck = runCatching {
            CookieManager.getInstance().flush()
            CookieManager.getInstance().getCookie("https://www.xiaohongshu.com")
        }.getOrNull().orEmpty()
        return ck.contains("web_session=") && !ck.contains("web_session=;")
    }

    fun loadUrlOnMain(url: String) {
        pageLoadedDeferred = CompletableDeferred()
        mainHandler.post { webView.loadUrl(url) }
    }

    private suspend fun waitPageLoaded(timeoutMs: Long = 10_000) {
        withTimeoutOrNull(timeoutMs) { pageLoadedDeferred.await() }
    }

    /** 加载指定频道（首页推荐或任意分区）：通过官方页面 URL + Hook 截获完整 JSON，100% 携带最新签名。 */
    suspend fun loadChannelFeed(categoryId: String, channelLabel: String): List<XhsNoteCard> {
        val waiter = CompletableDeferred<String>()
        homefeedWaiter = waiter

        val targetUrl = if (categoryId == "homefeed_recommend") {
            "https://www.xiaohongshu.com/explore"
        } else {
            "https://www.xiaohongshu.com/explore?channel_id=${URLEncoder.encode(categoryId, "UTF-8")}"
        }
        loadUrlOnMain(targetUrl)
        waitPageLoaded(9000)

        // 1. 优先等待 Hook 截获的官方 homefeed XHR 响应
        val hooked = withTimeoutOrNull(3500) { waiter.await() }
        if (!hooked.isNullOrBlank()) {
            val parsed = XhsParser.parseFeedItems(hooked)
            if (parsed.isNotEmpty()) return parsed
        }

        // 2. 尝试在页面内点击对应中文频道按钮触发官方 XHR
        if (categoryId != "homefeed_recommend") {
            val clickWaiter = CompletableDeferred<String>()
            homefeedWaiter = clickWaiter
            evalJsNoWait(
                """
                (function(){
                  var els = document.querySelectorAll('.channel, [class*="channel"], a, span, div');
                  for (var i = 0; i < els.length; i++) {
                    if (els[i].childElementCount === 0 && els[i].textContent && els[i].textContent.trim() === ${JSONObject.quote(channelLabel)}) {
                      els[i].click();
                      break;
                    }
                  }
                })();
                """.trimIndent()
            )
            val clickedRaw = withTimeoutOrNull(4500) { clickWaiter.await() }
            if (!clickedRaw.isNullOrBlank()) {
                val parsed = XhsParser.parseFeedItems(clickedRaw)
                if (parsed.isNotEmpty()) return parsed
            }
        }

        // 3. 回退读取 SSR window.__INITIAL_STATE__.feed.feeds
        return readInitialFeeds()
    }

    /** 滚动隐藏 WebView 触发官方前端加载下一页瀑布流，通过 Hook 截获新一批笔记。 */
    suspend fun loadNextPage(): List<XhsNoteCard> {
        val waiter = CompletableDeferred<String>()
        homefeedWaiter = waiter
        evalJsNoWait("window.scrollTo(0, document.body.scrollHeight); window.dispatchEvent(new Event('scroll'));")
        val hooked = withTimeoutOrNull(6000) { waiter.await() }
        return if (!hooked.isNullOrBlank()) XhsParser.parseFeedItems(hooked) else emptyList()
    }

    /** 关键词搜索：直接打开官方搜索结果页并截获 search/notes XHR 或 SSR 状态。 */
    suspend fun searchNotes(keyword: String): List<XhsNoteCard> {
        val waiter = CompletableDeferred<String>()
        searchWaiter = waiter
        val enc = URLEncoder.encode(keyword, "UTF-8")
        loadUrlOnMain("https://www.xiaohongshu.com/search_result?keyword=$enc&source=web_search_result_notes")
        waitPageLoaded(9000)

        val hooked = withTimeoutOrNull(5000) { waiter.await() }
        if (!hooked.isNullOrBlank()) {
            val parsed = XhsParser.parseFeedItems(hooked)
            if (parsed.isNotEmpty()) return parsed
        }
        val ssrRaw = evalAsyncJs(
            """
            (function(cb){
              try {
                var st = window.__INITIAL_STATE__;
                var feeds = st && st.search && (st.search.feeds && (st.search.feeds._rawValue || st.search.feeds._value || st.search.feeds));
                cb(JSON.stringify({ items: Array.isArray(feeds) ? feeds : [] }));
              } catch(e) { cb('{"items":[]}'); }
            })
            """.trimIndent(),
            4000,
        )
        return XhsParser.parseFeedItems(ssrRaw)
    }

    /** 读取笔记完整详情（全部高清多图 + 无水印 MP4 视频直链 + 完整文案 + 热门评论）。 */
    suspend fun fetchNoteDetail(card: XhsNoteCard): XhsNoteDetail {
        val dWaiter = CompletableDeferred<String>()
        val cWaiter = CompletableDeferred<String>()
        detailWaiter = dWaiter
        commentWaiter = cWaiter
        lastCommentJson = ""

        val tokenQuery = if (card.xsecToken.isNotBlank()) {
            "?xsec_token=${URLEncoder.encode(card.xsecToken, "UTF-8")}&xsec_source=pc_feed"
        } else ""
        loadUrlOnMain("https://www.xiaohongshu.com/explore/${card.id}$tokenQuery")
        waitPageLoaded(9000)

        // 给页面 1.5s 拉取评论 XHR
        val commentJson = withTimeoutOrNull(2500) { cWaiter.await() } ?: lastCommentJson

        // 优先从页面 SSR window.__INITIAL_STATE__.note.noteDetailMap 提取完整多图、无水印视频流与点赞/收藏状态
        val ssrDetailRaw = evalAsyncJs(
            """
            (function(cb){
              try {
                var st = window.__INITIAL_STATE__;
                var map = st && st.note && (st.note.noteDetailMap || (st.note.note && st.note.note._rawValue));
                var entry = map && (map[${JSONObject.quote(card.id)}] || map[Object.keys(map || {})[0]]);
                var note = entry && (entry.note || entry);
                var videoEl = document.querySelector('video');
                var domVideoUrl = videoEl ? (videoEl.currentSrc || videoEl.src || '') : '';
                if (note) {
                  cb(JSON.stringify({ note: note, domVideoUrl: domVideoUrl }));
                  return;
                }
                cb(JSON.stringify({ domVideoUrl: domVideoUrl }));
              } catch(e) { cb('{}'); }
            })
            """.trimIndent(),
            5000,
        )

        val hookedDetail = withTimeoutOrNull(1200) { dWaiter.await() }
        val chosen = if (ssrDetailRaw.contains("\"imageList\"") || ssrDetailRaw.contains("\"image_list\"") || ssrDetailRaw.contains("\"video\"")) {
            ssrDetailRaw
        } else if (!hookedDetail.isNullOrBlank()) {
            hookedDetail
        } else {
            ssrDetailRaw
        }
        return XhsParser.parseNoteDetail(chosen, card, commentJson.ifBlank { lastCommentJson })
    }

    /** 触发官方页面上的点赞（红心）或收藏按钮，直接复用登录态与官方签名。 */
    suspend fun toggleInteractOnPage(isCollect: Boolean): Result<Boolean> {
        val sel = if (isCollect) {
            ".collect-wrapper, [class*='collect-wrapper'], .star-wrapper"
        } else {
            ".like-wrapper, [class*='like-wrapper']"
        }
        val res = evalAsyncJs(
            """
            (function(cb){
              try {
                var el = document.querySelector(${JSONObject.quote(sel)});
                if (!el) { cb('NOT_FOUND'); return; }
                el.click();
                setTimeout(function(){
                  var active = el.className.indexOf('active') >= 0 || el.className.indexOf('liked') >= 0 || el.className.indexOf('collected') >= 0;
                  cb(active ? 'ACTIVE' : 'TOGGLED');
                }, 400);
              } catch(e) { cb('ERR:' + e); }
            })
            """.trimIndent(),
            3000,
        )
        return when {
            res == "ACTIVE" -> Result.success(true)
            res == "TOGGLED" -> Result.success(true)
            else -> Result.failure(IllegalStateException("未找到页面交互按钮（请确认已登录）"))
        }
    }

    suspend fun readInitialFeeds(): List<XhsNoteCard> {
        waitPageLoaded(8000)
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
              } catch (e) { cb('{"items":[]}'); }
            })
            """.trimIndent(),
            5000,
        )
        return XhsParser.parseFeedItems(raw)
    }

    private fun evalJsNoWait(js: String) {
        mainHandler.post { runCatching { webView.evaluateJavascript(js, null) } }
    }

    private suspend fun evalAsyncJs(fnBody: String, timeoutMs: Long): String {
        val callId = UUID.randomUUID().toString().replace("-", "")
        val def = CompletableDeferred<String>()
        pendingJs[callId] = def
        val script = "($fnBody)(function(res){ window.AioXhsBridge.onResult('$callId', String(res)); });"
        mainHandler.post {
            runCatching { webView.evaluateJavascript(script, null) }
                .onFailure { pendingJs.remove(callId)?.complete("{}") }
        }
        return withTimeoutOrNull(timeoutMs) { def.await() } ?: "{}"
    }

    fun destroy() {
        pendingJs.values.forEach { it.cancel() }
        pendingJs.clear()
        mainHandler.post {
            runCatching {
                webView.stopLoading()
                webView.removeJavascriptInterface("AioXhsBridge")
                webView.destroy()
            }
        }
    }

    companion object {
        private val HOOK_SCRIPT = """
            (function(){
              if (window.__aioXhsHooked) return;
              window.__aioXhsHooked = true;
              var origOpen = XMLHttpRequest.prototype.open;
              var origSend = XMLHttpRequest.prototype.send;
              XMLHttpRequest.prototype.open = function(method, url) {
                this.__aioUrl = String(url || '');
                return origOpen.apply(this, arguments);
              };
              XMLHttpRequest.prototype.send = function() {
                this.addEventListener('load', function() {
                  try {
                    var u = this.__aioUrl || '';
                    if (u.indexOf('/api/sns/web/') >= 0 && this.responseText) {
                      window.AioXhsBridge.onApiResponse(u, this.responseText);
                    }
                  } catch(e) {}
                });
                return origSend.apply(this, arguments);
              };
              if (window.fetch) {
                var origFetch = window.fetch;
                window.fetch = function(input, init) {
                  var url = (typeof input === 'string') ? input : (input && input.url ? input.url : '');
                  return origFetch.apply(this, arguments).then(function(resp) {
                    try {
                      if (url.indexOf('/api/sns/web/') >= 0) {
                        resp.clone().text().then(function(txt){
                          window.AioXhsBridge.onApiResponse(url, txt);
                        }).catch(function(){});
                      }
                    } catch(e) {}
                    return resp;
                  });
                };
              }
            })();
        """.trimIndent()
    }
}
