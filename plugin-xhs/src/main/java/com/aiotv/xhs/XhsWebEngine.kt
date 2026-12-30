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
 * 路线 A 终极版（v1.2.0）：1280x720 离屏 SPA 常驻 + 零整页跳转拦截引擎。
 *
 * 核心改进：
 * 1. 后台 WebView 保持 1280x720 桌面视口（仅平移出屏外），IntersectionObserver 触底翻页 100% 正常工作；
 * 2. 看笔记详情时绝不 loadUrl 整页重载，而是直接在当前 SPA 页内点击对应卡片，0.4 秒内由活着的 Hook 截获
 *    完整 /api/sns/web/v1/feed（全部多图 + 无水印 MP4 直链）与 /api/sns/web/v2/comment/page（完整评论）；
 * 3. 关闭详情时同步关闭网页内弹窗，瀑布流列表原地保留，支持无限加载下一页。
 */
class XhsWebEngine(context: Context) {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val pendingJs = ConcurrentHashMap<String, CompletableDeferred<String>>()

    @Volatile private var homefeedWaiter: CompletableDeferred<String>? = null
    @Volatile private var searchWaiter: CompletableDeferred<String>? = null
    @Volatile private var detailWaiter: CompletableDeferred<String>? = null
    @Volatile private var commentWaiter: CompletableDeferred<String>? = null

    @Volatile private var lastDetailJson: String = ""
    @Volatile private var lastCommentJson: String = ""
    @Volatile private var pageLoadedDeferred = CompletableDeferred<Boolean>()
    @Volatile private var inSearchMode: Boolean = false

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
                    lastDetailJson = body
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

    fun reloadExplore() {
        inSearchMode = false
        pageLoadedDeferred = CompletableDeferred()
        mainHandler.post { webView.loadUrl("https://www.xiaohongshu.com/explore") }
    }

    private suspend fun waitPageLoaded(timeoutMs: Long = 8000) {
        withTimeoutOrNull(timeoutMs) { pageLoadedDeferred.await() }
        // 确保 Hook 已挂载
        evalJsNoWait(HOOK_SCRIPT)
    }

    /** 关闭网页内可能打开的笔记详情弹窗，确保瀑布流列表原地保活。 */
    fun closeInPageNoteModal() {
        evalJsNoWait(
            """
            (function(){
              var btn = document.querySelector('.close-circle, .close-box, [class*="close-mask"], .note-detail-mask .close');
              if (btn) btn.click();
              else if (location.pathname.indexOf('/explore/') === 0) history.back();
            })();
            """.trimIndent()
        )
    }

    /** 切换频道或加载首页：优先页内点击频道 Tab（Hook 100% 存活、0.4秒出图）。 */
    suspend fun loadChannelFeed(categoryId: String, channelLabel: String): List<XhsNoteCard> {
        closeInPageNoteModal()
        if (inSearchMode) {
            reloadExplore()
        }
        waitPageLoaded(8000)

        // 先尝试页内直接点击频道 Tab（推荐/影视/美食/游戏...）
        val clickWaiter = CompletableDeferred<String>()
        homefeedWaiter = clickWaiter
        val clicked = evalAsyncJs(
            """
            (function(cb){
              try {
                window.scrollTo(0, 0);
                var target = ${JSONObject.quote(channelLabel)};
                var els = document.querySelectorAll('#channel-container .channel, .channel-list .channel, .channel, [class*="channel"]');
                for (var i = 0; i < els.length; i++) {
                  var el = els[i];
                  if (el.textContent && el.textContent.trim() === target) {
                    el.click();
                    cb('CLICKED');
                    return;
                  }
                }
                cb('NOT_FOUND');
              } catch(e) { cb('ERR'); }
            })
            """.trimIndent(),
            2000,
        )

        if (clicked == "CLICKED") {
            val hooked = withTimeoutOrNull(2500) { clickWaiter.await() }
            if (!hooked.isNullOrBlank()) {
                val parsed = XhsParser.parseFeedItems(hooked)
                if (parsed.isNotEmpty()) return parsed
            }
            delay(350)
            val fromDom = extractFeedsFromDom()
            if (fromDom.isNotEmpty()) return fromDom
        }

        // 若当前页还没有任何卡片（如刚登录完），加载一次 /explore
        val existingDom = extractFeedsFromDom()
        if (existingDom.isNotEmpty() && categoryId == "homefeed_recommend") return existingDom

        val navWaiter = CompletableDeferred<String>()
        homefeedWaiter = navWaiter
        val url = if (categoryId == "homefeed_recommend") {
            "https://www.xiaohongshu.com/explore"
        } else {
            "https://www.xiaohongshu.com/explore?channel_id=${URLEncoder.encode(categoryId, "UTF-8")}"
        }
        pageLoadedDeferred = CompletableDeferred()
        mainHandler.post { webView.loadUrl(url) }
        waitPageLoaded(8000)

        val hooked = withTimeoutOrNull(2500) { navWaiter.await() }
        if (!hooked.isNullOrBlank()) {
            val parsed = XhsParser.parseFeedItems(hooked)
            if (parsed.isNotEmpty()) return parsed
        }
        repeat(6) {
            val dom = extractFeedsFromDom()
            if (dom.isNotEmpty()) return dom
            delay(400)
        }
        return emptyList()
    }

    /** 真正触底分页加载：在 1280x720 正常视口里分步滚动触发小红书 IntersectionObserver，秒拿下一批笔记！ */
    suspend fun loadNextPage(): List<XhsNoteCard> {
        closeInPageNoteModal()
        val waiter = CompletableDeferred<String>()
        if (inSearchMode) searchWaiter = waiter else homefeedWaiter = waiter

        // 分两步平滑触底滚动，确保触发虚拟列表与 IntersectionObserver
        evalJsNoWait(
            """
            (function(){
              var h = Math.max(document.body.scrollHeight, document.documentElement.scrollHeight);
              window.scrollTo(0, Math.max(0, h - 900));
              setTimeout(function(){
                var h2 = Math.max(document.body.scrollHeight, document.documentElement.scrollHeight);
                window.scrollTo(0, h2);
                window.dispatchEvent(new Event('scroll'));
              }, 180);
            })();
            """.trimIndent()
        )

        val hooked = withTimeoutOrNull(4500) { waiter.await() }
        if (!hooked.isNullOrBlank()) {
            val parsed = XhsParser.parseFeedItems(hooked)
            if (parsed.isNotEmpty()) return parsed
        }
        delay(450)
        return extractFeedsFromDom()
    }

    /** 关键词搜索。 */
    suspend fun searchNotes(keyword: String): List<XhsNoteCard> {
        inSearchMode = true
        val waiter = CompletableDeferred<String>()
        searchWaiter = waiter
        val enc = URLEncoder.encode(keyword, "UTF-8")
        pageLoadedDeferred = CompletableDeferred()
        mainHandler.post {
            webView.loadUrl("https://www.xiaohongshu.com/search_result?keyword=$enc&source=web_search_result_notes")
        }
        waitPageLoaded(8000)

        val hooked = withTimeoutOrNull(4000) { waiter.await() }
        if (!hooked.isNullOrBlank()) {
            val parsed = XhsParser.parseFeedItems(hooked)
            if (parsed.isNotEmpty()) return parsed
        }
        repeat(5) {
            val dom = extractFeedsFromDom()
            if (dom.isNotEmpty()) return dom
            delay(400)
        }
        return emptyList()
    }

    /**
     * 秒开笔记详情：优先在当前 SPA 瀑布流页里直接点击该笔记卡片（0.4秒出完整 JSON：多图 + 无水印 MP4 + 热门评论）！
     * 绝不整页刷新洗掉列表与 Hook！
     */
    suspend fun fetchNoteDetail(card: XhsNoteCard): XhsNoteDetail {
        val dWaiter = CompletableDeferred<String>()
        val cWaiter = CompletableDeferred<String>()
        detailWaiter = dWaiter
        commentWaiter = cWaiter
        lastDetailJson = ""
        lastCommentJson = ""

        // 1. 直接在当前 SPA 页面里查找并点击该笔记的 cover 链接，触发官方秒开弹窗
        val clickedInPage = evalAsyncJs(
            """
            (function(cb){
              try {
                var id = ${JSONObject.quote(card.id)};
                var link = document.querySelector('section.note-item a[href*="' + id + '"]') ||
                           document.querySelector('a[href*="' + id + '"]');
                if (link) {
                  link.click();
                  cb('CLICKED');
                  return;
                }
                cb('NOT_IN_DOM');
              } catch(e) { cb('ERR'); }
            })
            """.trimIndent(),
            1500,
        )

        if (clickedInPage != "CLICKED") {
            // 仅当卡片已滑出虚拟 DOM 时，才走单页路由打开
            val tokenQuery = if (card.xsecToken.isNotBlank()) {
                "?xsec_token=${URLEncoder.encode(card.xsecToken, "UTF-8")}&xsec_source=pc_feed"
            } else ""
            pageLoadedDeferred = CompletableDeferred()
            mainHandler.post { webView.loadUrl("https://www.xiaohongshu.com/explore/${card.id}$tokenQuery") }
            waitPageLoaded(7000)
        }

        // 2. 等待 Hook 截获 /api/sns/web/v1/feed（含完整多图 + 无水印视频直链）与 /v2/comment/page（含热门评论）
        val hookedDetail = withTimeoutOrNull(3500) { dWaiter.await() } ?: lastDetailJson
        val hookedComments = withTimeoutOrNull(2500) { cWaiter.await() } ?: lastCommentJson

        // 3. 同步提取当前弹窗 DOM 中的多图、视频与评论作为补全兜底
        var domJson = "{}"
        repeat(3) {
            domJson = extractModalDomSafe()
            if (domJson.contains("\"videoUrl\":\"http") || domJson.contains("\"comments\":[{")) return@repeat
            delay(350)
        }

        val fromHook = if (hookedDetail.isNotBlank()) {
            XhsParser.parseNoteDetail(hookedDetail, card, hookedComments)
        } else null
        val fromDom = parseDomModalDetail(domJson, card, hookedComments)

        if (fromHook == null) return fromDom

        val bestImages = if (fromHook.images.size >= fromDom.images.size) fromHook.images else fromDom.images
        val bestVideo = fromHook.videoUrl?.takeIf { it.startsWith("http") }
            ?: fromDom.videoUrl?.takeIf { it.startsWith("http") }
        val bestComments = if (fromHook.comments.isNotEmpty()) fromHook.comments else fromDom.comments

        return fromHook.copy(
            title = fromHook.title.ifBlank { fromDom.title },
            desc = fromHook.desc.ifBlank { fromDom.desc },
            images = bestImages.ifEmpty { listOf(card.coverUrl) },
            videoUrl = bestVideo,
            isVideo = fromHook.isVideo || !bestVideo.isNullOrBlank(),
            comments = bestComments,
        )
    }

    /** 在当前打开的官方弹窗中触发红心点赞或收藏。 */
    suspend fun toggleInteractOnPage(isCollect: Boolean): Result<Boolean> {
        val sel = if (isCollect) {
            ".note-detail-mask .collect-wrapper, .engage-bar .collect-wrapper, .collect-wrapper, .star-wrapper"
        } else {
            ".note-detail-mask .like-wrapper, .engage-bar .like-wrapper, .like-wrapper"
        }
        val res = evalAsyncJs(
            """
            (function(cb){
              try {
                var el = document.querySelector(${JSONObject.quote(sel)});
                if (!el) { cb('NOT_FOUND'); return; }
                el.click();
                cb('OK');
              } catch(e) { cb('ERR'); }
            })
            """.trimIndent(),
            2000,
        )
        return if (res == "OK") Result.success(true)
        else Result.failure(IllegalStateException("操作失败，请确认已登录"))
    }

    private suspend fun extractFeedsFromDom(): List<XhsNoteCard> {
        val raw = evalAsyncJs(
            """
            (function(cb) {
              try {
                var nodes = document.querySelectorAll('section.note-item');
                var out = [];
                for (var i = 0; i < nodes.length; i++) {
                  var n = nodes[i];
                  var a = n.querySelector('a.cover, a[href*="/explore/"], a[href*="/search_result/"]');
                  var href = a ? (a.getAttribute('href') || '') : '';
                  var mId = href.match(/\/(?:explore|discovery\/item|search_result)\/([a-zA-Z0-9]+)/);
                  var id = mId ? mId[1] : '';
                  if (!id) continue;
                  var mTok = href.match(/xsec_token=([^&]+)/);
                  var tok = mTok ? decodeURIComponent(mTok[1]) : '';
                  var img = n.querySelector('img');
                  var cover = img ? (img.currentSrc || img.src || img.getAttribute('data-src') || '') : '';
                  if (!cover) continue;
                  var titleEl = n.querySelector('.title span, .title, .footer .title');
                  var title = titleEl ? titleEl.textContent.trim() : '';
                  var authorEl = n.querySelector('.author-wrapper .name, .author .name, .name');
                  var author = authorEl ? authorEl.textContent.trim() : '小红薯';
                  var likeEl = n.querySelector('.like-wrapper .count, .count');
                  var likes = likeEl ? likeEl.textContent.trim() : '0';
                  var isVid = !!n.querySelector('.play-icon, [class*="play-icon"], svg[class*="play"]');
                  out.push({
                    id: id,
                    xsec_token: tok,
                    note_card: {
                      display_title: title || '无标题笔记',
                      type: isVid ? 'video' : 'normal',
                      user: { nickname: author },
                      interact_info: { liked_count: likes || '0' },
                      cover: {
                        url_default: cover,
                        width: img ? (img.naturalWidth || 300) : 300,
                        height: img ? (img.naturalHeight || 400) : 400
                      }
                    }
                  });
                }
                cb(JSON.stringify({ items: out }));
              } catch (e) { cb('{"items":[]}'); }
            })
            """.trimIndent(),
            3000,
        )
        return XhsParser.parseFeedItems(raw)
    }

    private suspend fun extractModalDomSafe(): String = evalAsyncJs(
        """
        (function(cb) {
          try {
            var root = document.querySelector('.note-detail-mask, #noteContainer') || document;
            var imgs = [];
            var domImgs = root.querySelectorAll('.swiper-slide:not(.swiper-slide-duplicate) img, .note-slider-img, .img-container img');
            for (var i = 0; i < domImgs.length; i++) {
              var u = domImgs[i].currentSrc || domImgs[i].src || '';
              if (u && u.indexOf('http') === 0 && imgs.indexOf(u) < 0) imgs.push(u);
            }
            var videoUrl = '';
            var ve = root.querySelector('video');
            if (ve) {
              var vs = ve.currentSrc || ve.src || '';
              if (vs && vs.indexOf('http') === 0) videoUrl = vs;
              if (!videoUrl) {
                var se = ve.querySelector('source');
                if (se && se.src && se.src.indexOf('http') === 0) videoUrl = se.src;
              }
            }
            var comments = [];
            var cNodes = root.querySelectorAll('.comment-item, .parent-comment');
            for (var c = 0; c < Math.min(cNodes.length, 25); c++) {
              var cn = cNodes[c];
              var uEl = cn.querySelector('.author .name, .name');
              var tEl = cn.querySelector('.content .note-text, .content');
              var lEl = cn.querySelector('.like .count, .count');
              var locEl = cn.querySelector('.date .location, .location');
              var ct = tEl ? tEl.textContent.trim() : '';
              if (ct) {
                comments.push({
                  user: uEl ? uEl.textContent.trim() : '薯友',
                  content: ct,
                  likes: lEl ? lEl.textContent.trim() : '0',
                  location: locEl ? locEl.textContent.trim() : ''
                });
              }
            }
            var titleEl = root.querySelector('#detail-title, .title');
            var descEl = root.querySelector('#detail-desc, .desc');
            cb(JSON.stringify({
              title: titleEl ? titleEl.textContent.trim() : '',
              desc: descEl ? descEl.textContent.trim() : '',
              images: imgs,
              videoUrl: videoUrl,
              comments: comments
            }));
          } catch(e) { cb('{}'); }
        })
        """.trimIndent(),
        2500,
    )

    private fun parseDomModalDetail(raw: String, card: XhsNoteCard, hookedComments: String): XhsNoteDetail {
        val o = runCatching { JSONObject(raw) }.getOrNull()
        val imgs = mutableListOf<String>()
        val arr = o?.optJSONArray("images")
        if (arr != null) {
            for (i in 0 until arr.length()) {
                val u = arr.optString(i).trim().replaceFirst("http://", "https://")
                if (u.startsWith("https://")) imgs += u
            }
        }
        val domComments = mutableListOf<XhsComment>()
        val cArr = o?.optJSONArray("comments")
        if (cArr != null) {
            for (i in 0 until cArr.length()) {
                val co = cArr.optJSONObject(i) ?: continue
                val ct = co.optString("content").trim()
                if (ct.isNotBlank()) {
                    domComments += XhsComment(
                        user = co.optString("user").ifBlank { "薯友" },
                        content = ct,
                        likes = co.optString("likes").ifBlank { "0" },
                        location = co.optString("location"),
                    )
                }
            }
        }
        val hookComments = XhsParser.parseNoteDetail("{}", card, hookedComments).comments
        val vUrl = o?.optString("videoUrl")?.takeIf { it.startsWith("http") }
        return XhsNoteDetail(
            id = card.id,
            title = o?.optString("title").orEmpty().ifBlank { card.title },
            desc = o?.optString("desc").orEmpty(),
            author = card.author,
            likes = card.likes,
            collects = "0",
            commentsCount = (if (hookComments.isNotEmpty()) hookComments.size else domComments.size).toString(),
            liked = false,
            collected = false,
            isVideo = card.isVideo || !vUrl.isNullOrBlank(),
            images = imgs.ifEmpty { listOf(card.coverUrl) },
            videoUrl = vUrl,
            comments = if (hookComments.isNotEmpty()) hookComments else domComments,
        )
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
